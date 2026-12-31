(ns nex.confirm
  "Running what Z3 suggests, for `nex verify` (docs/proposals/
   static-contracts.md, Results). When Z3 finds values that break an
   obligation, they may be ones no real call reaches: a loop's invariant
   may say too little, or a callee's postcondition. So the routine is run
   with them, on the interpreter, as `nex check --interpret` runs a call,
   and the obligation is failed only when the run breaks it at the very
   place it is about: the operation that overflows, the clause that does
   not hold, the loop whose variant does not decrease, the call whose
   precondition is not met. The interpreter tells which, through its
   :on-failure hook, by the node: an equal node, which holds its line and
   column, is the same expression in the same place. (Not an identical one:
   preparing a file may rebuild its AST, and the type checker, which
   nex.prove follows, and the interpreter then hold copies.) A node that a
   rewrite has changed matches nothing, and leaves the obligation unknown.

   Only a free function of the program is run, and only one that cannot
   reach outside the program (nex.check.model/effects), as `nex check`
   decides it: a method needs an object, which Z3's values do not give."
  (:require [clojure.string :as str]
            [nex.check.gen :as gen]
            [nex.check.model :as model]
            [nex.check.run :as run]
            [nex.interpreter :as interp]
            [nex.parser :as parser]
            [nex.prove :as prove]))

(def timeout-ms
  "How long a run may take. Z3's values can make a loop run for ever."
  2000)

(defn runner
  "What running needs, from PREPARED (nex.eval/prepare-file) and ROUTINES
   (nex.typechecker/record-routine!): a fresh interpreter context for each
   run, why a function may reach outside the program, and the parameters
   of each free function. Runs are kept, so that one asked twice runs
   once."
  [{:keys [source-id ast module-ast]} routines]
  (let [class-map (into {} (map (juxt :name identity)) (:classes module-ast))
        decls (run/declarations ast)]
    {:load #(run/load-context source-id decls)
     :effects (into {} (keep (fn [[[cls n] why]] (when (nil? cls) [n why])))
                    (model/effects class-map (:functions module-ast)))
     :params (into {} (keep (fn [r] (when (= :function (:kind r)) [(:name r) (:params r)])))
                   routines)
     :runs (atom {})}))

(defn- argument
  "The value of a parameter of KIND, V being Z3's (nil when it gave none:
   any value does then), as nex.check.gen renders it; nil for one it
   cannot render, as a Char outside the Basic Multilingual Plane."
  [kind v]
  (case kind
    :int {:t :int :v (long (if (integer? v) v 0))}
    :bool {:t :bool :v (boolean v)}
    :real {:t :real :v (if (double? v) v 0.0)}
    :str {:t :str :v (if (string? v) v "")}
    ;; the library's Big_Integer (nex.prove), made from its digits
    :big {:t :fn :text (str "create Big_Integer.from_string(\"" (if (integer? v) v 0) "\")")}
    :char (let [cp (if (and (string? v) (= 1 (.codePointCount ^String v 0 (count v))))
                     (.codePointAt ^String v 0)
                     (int \a))]
            (when (<= cp 0xFFFF) {:t :char :v (char cp)}))
    nil))

(defn- array-argument
  "The array parameter P, of element kind K, as Z3's VALUES give it
   (nex.prove/query): {:value v}, or {:why w} when it cannot be run."
  [p k values]
  (let [len (get values (prove/array-value-name p nil) 0)]
    (if (and (integer? len) (<= 0 len prove/shown-elements))
      (let [items (mapv #(argument k (get values (prove/array-value-name p %))) (range len))]
        (if (some nil? items)
          {:why (str p " holds a value nex verify does not run")}
          {:value {:t :array :items items}}))
      {:why (str "Z3's " p " is too long to run")})))

(defn- chain [^Throwable t]
  (take-while some? (iterate #(.getCause ^Throwable %) t)))

(defn- violation-data
  "The ex-data, in T's cause chain, that says what failed."
  [t]
  (some (fn [c] (let [d (ex-data c)]
                  (when (or (:contract-type d) (:builtin-kind d)) d)))
        (chain t)))

(defn- run-text
  "Run the Nex call TEXT, of the function NAME, in a fresh context of
   RUNNER: {:text :outcome :data :notes}, OUTCOME as nex.check.run/classify
   gives it (:status :ok when it returns), DATA the ex-data of what failed,
   NOTES what the interpreter's :on-failure saw of the failure, innermost
   first."
  [runner name text]
  (let [ctx ((:load runner))
        notes (atom [])
        entered (atom false)
        run-ctx (assoc ctx
                       :on-failure (fn [what node extra t]
                                     (swap! notes conj {:what what :node node :extra extra :thrown t}))
                       :on-routine-entered (fn [c] (when (= 1 (:debug-depth c)) (reset! entered true))))
        r (run/run-with-timeout
           (fn []
             (binding [*out* (java.io.StringWriter.)]
               (interp/with-value-semantics* run-ctx
                 (fn []
                   (doseq [s (:statements (parser/ast text))]
                     (interp/eval-node run-ctx s))))))
           timeout-ms)
        thrown (:thrown r)
        ;; Only what the failure that ended the run passed through: one a
        ;; `rescue` caught on the way is not it.
        causes (chain thrown)
        seen (when thrown
               (filterv (fn [n] (some #(identical? % (:thrown n)) causes)) @notes))]
    {:text text
     :outcome (cond
                (:timeout? r) {:status :fail :kind :hang}
                thrown (run/classify thrown {:routine-name name :refinements #{}} @entered)
                :else {:status :ok})
     :data (when thrown (violation-data thrown))
     :notes (mapv #(dissoc % :thrown) seen)}))

(defn run-function
  "Run the free function NAME of RUNNER with VALUES ({param value}, Z3's):
   see run-text; or {:skipped why} when it is not run."
  [runner name values]
  (let [params (get-in runner [:params name])
        args (mapv (fn [{:keys [kind] :as p}]
                     (if-let [k (and (vector? kind) (= :array (first kind)) (second kind))]
                       (array-argument (:name p) k values)
                       (when-let [v (argument kind (get values (:name p)))] {:value v})))
                   params)]
    (cond
      (nil? params) {:skipped "it is not a function of the program"}
      (some :why args) {:skipped (:why (first (filter :why args)))}
      (some nil? args) {:skipped (str name " has a parameter of a type nex verify does not run")}
      (get-in runner [:effects name]) {:skipped (str name " is not run, since it "
                                                     (get-in runner [:effects name]))}
      :else
      (let [;; Array parameters Z3 made one array are given one array.
            refs (mapv (fn [p a] (when (= :array (:t (:value a))) (get values (:name p)))) params args)
            shared (into {} (keep (fn [[ref is]]
                                    (when (and (some? ref) (< 1 (count is)))
                                      [ref (:name (get params (first is)))])))
                         (group-by refs (range (count params))))
            lets (distinct (for [[i ref] (map-indexed vector refs)
                                 :when (contains? shared ref)]
                             [(get shared ref) (gen/render (:value (get args i)))]))
            call (str name "(" (str/join ", " (map-indexed (fn [i a] (or (get shared (get refs i))
                                                                           (gen/render (:value a))))
                                                           args))
                      ")")
            text (str/join "\n" (concat (for [[n v] lets] (str "let " n " := " v)) [call]))
            shown (if (seq lets)
                    (str call " where " (str/join " and " (for [[n v] lets] (str n " is " v))))
                    call)]
        (or (get @(:runs runner) text)
            (let [r (assoc (run-text runner name text) :shown shown)]
              (swap! (:runs runner) assoc text r)
              r))))))

(defn- first-note [notes what]
  (first (filter #(= what (:what %)) notes)))

(defn- same-node?
  "Whether A and B are the same node of the program's text (see the
   namespace's docstring). A call that is another's target has no line of
   its own, only where its name is, kept as metadata (:nex/name-pos): so
   two such calls written alike, as the two `n.abs` in `n.abs.to_string =
   n.abs.to_string`, are told apart by that."
  [a b]
  (and (some? a) (= a b)
       (= (:nex/name-pos (meta a)) (:nex/name-pos (meta b)))))

(defn- big-feature-of
  "The feature of Big_Integer whose precondition the obligation O is: the
   one its node calls, or the one its operator or `create` stands for."
  [{:keys [node]}]
  (case (:type node)
    :binary ({"/" "quotient" "%" "remainder" "^" "power"} (:operator node))
    :create (:constructor node)
    (:method node)))

(defn breaks?
  "Whether RUN (run-function) breaks O, an obligation of a routine
   (nex.prove/obligations), at the place it is about."
  [{:keys [kind node loop] :as o} {:keys [outcome data notes]}]
  (let [operation (:node (first-note notes :operation))
        a-loop (first-note notes :loop)
        contract (:contract-type data)
        clause? #(and (= % contract) (same-node? node (:condition data)))
        ;; the innermost call in the text the failure passed through
        innermost-call? (fn []
                          (let [calls (filter #(= :call (:what %)) notes)]
                            (or (same-node? node (:node (first (filter #(:dbg/line (:node %)) calls))))
                                ;; a call that is another's target has no line
                                (same-node? node (:node (first calls))))))
        variant? (fn [decreases?]
                   (and (= "Variant_Violation" (:builtin-kind data))
                        (= decreases? (contains? data :previous-variant))
                        (= :variant (:extra a-loop))
                        (same-node? loop (:node a-loop))))]
    (boolean
     (and (= :fail (:status outcome))
          (if-let [labels (:requires o)]
            ;; a feature of the library's Big_Integer, whose precondition
            ;; it is (nex.prove/big-feature): broken where the call, or the
            ;; operator that stands for it, fails it
            (and (= "Precondition" contract)
                 (contains? labels (:label data))
                 (str/ends-with? (str (:routine data)) (str "Big_Integer." (big-feature-of o)))
                 (or (innermost-call?) (same-node? node operation)))
          (case kind
            ;; an operator, or `abs` of the least Integer, a call: one where
            ;; no operator raised
            :overflow (and (= "Arithmetic_Overflow" (:class outcome))
                           (if (= :call (:type node))
                             (and (nil? operation) (innermost-call?))
                             (same-node? node operation)))
            ;; `char_at` or `substring` given a position outside the string.
            ;; An array's `slice` whose start is after its end fails in
            ;; Java's own words.
            :index (and (or (= "Index_Out_Of_Bounds" (:class outcome))
                            (and (= "slice" (:method node)) (= "Host_Exception" (:class outcome))))
                        (innermost-call?))
            ;; a Real's `round`, `floor`, `ceiling` or `truncate`
            :conversion (and (re-find #"has no Integer value" (str (:message outcome)))
                             (innermost-call?))
            ;; a map's `get` of a key it lacks
            :key (and (= "Map.get" (:routine data)) (innermost-call?))
            :division (and (#{"Division_by_Zero" "Arithmetic_Overflow"} (:class outcome))
                           (same-node? node operation))
            ;; `^` raises only for this and for overflow
            :power (and (not= "Arithmetic_Overflow" (:class outcome))
                        (same-node? node operation))
            :ensure (clause? "Postcondition")
            :assert (clause? "Assertion")
            :invariant-entry (and (clause? "Loop invariant") (= :entry (:extra a-loop)))
            :invariant-kept (and (clause? "Loop invariant") (= :kept (:extra a-loop)))
            :variant-bound (variant? false)
            :variant-decreases (variant? true)
            ;; a `match` none of whose clauses was taken
            :match (and (= "No_Matching_Clause" (:builtin-kind data))
                        (same-node? node (:match data)))
            ;; a call in a cycle whose callee's variant is not smaller
            :recursion (and (= "Variant_Violation" (:builtin-kind data))
                            (:recursion? data)
                            (innermost-call?))
            false))))))

(defn breaks-call?
  "Whether RUN (run-function) breaks the precondition clause CONDITION at
   the call NODE: the innermost call in the program's text that the failure
   passed through. A call the interpreter makes up as it goes, as the
   `call2` that runs a function, has no place in the text."
  [{:keys [node condition written]} {:keys [outcome data notes]}]
  (boolean
   (and (= :callee-precondition (:kind outcome))
        (same-node? (or written condition) (:condition data))
        (same-node? node (:node (first (filter #(and (= :call (:what %)) (:dbg/line (:node %)))
                                               notes)))))))

(defn summary
  "What RUN (run-function) did, for a report: {:result r :text t} with R
   :failed when BROKE?, else :ok (it returned), :other (it failed some other
   way, with :message), :invalid (its own precondition did not hold), :hang;
   or {:result :skipped :why w}."
  [run broke?]
  (if (:skipped run)
    {:result :skipped :why (:skipped run)}
    (let [{:keys [status kind message]} (:outcome run)]
      (cond-> {:text (or (:shown run) (:text run))
               :result (cond
                         broke? :failed
                         (= :ok status) :ok
                         (= :invalid status) :invalid
                         (= :hang kind) :hang
                         :else :other)}
        (and (not broke?) message) (assoc :message message)))))
