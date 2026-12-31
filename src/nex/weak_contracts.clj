(ns nex.weak-contracts
  "`nex weak FILE`: is each contract strong enough to say what its routine
   does (docs/proposals/verified-repair.md, Is the contract worth proving?)

   For each routine that `nex verify` proves with no gap, its body is
   changed in small ways (nex.body-changes). A changed body that does
   something else when run, and that is proved too, is one the contract
   allows: either the difference does not matter, or a clause is missing.

   A changed body is first run, beside the routine's own, with calls made as
   `nex check` makes them (nex.check/samples). That is quick, and drops
   those that do the same and those that break a contract, so Z3 is asked
   about few. Finding nothing therefore shows nothing: another change, or
   another input, might have."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [nex.ast-walk :as ast-walk]
            [nex.body-changes :as body-changes]
            [nex.check :as check]
            [nex.check.gen :as gen]
            [nex.check.model :as model]
            [nex.check.run :as run]
            [nex.eval :as nex-eval]
            [nex.interpreter :as interp]
            [nex.lemmas :as lemmas]
            [nex.parser :as parser]
            [nex.refinements :as refs]
            [nex.verify :as verify]
            [nex.z3 :as z3])
  (:import [java.util Collection Map]))

(def default-options {:seconds 60 :seed 1})

(def ^:private sample-options {:sequences 60 :steps 15 :timeout 1000})

(def ^:private samples-each "How many calls a changed body is run with." 40)

;; ---------------------------------------------------------------------------
;; The file's routines

(defn- fields-of
  "{name type}: the fields of class CLS of CLASS-MAP and its ancestors, those
   for which WANTED? holds of the section's visibility."
  [class-map cls wanted?]
  (into {} (for [c (cons cls (model/ancestors-of class-map cls))
                 section (:body (get class-map c))
                 :when (and (= :feature-section (:type section)) (wanted? (-> section :visibility :type)))
                 m (:members section)
                 :when (= :field (:type m))]
             [(:name m) (:field-type m)])))

(defn- own-routines
  "The routines with a body, if an empty one, that AST declares, in order:
   {:key k (nex.verify/routine-key) :node n :class c :private? p}."
  [ast]
  (->> (concat
        (for [f (:functions ast) :when (and (:body f) (not (:lemma? f)))]
          ;; its contract is on the method of the class it is made
          {:key [:function (:class-name f) (:name f)]
           :node (merge f (select-keys (-> f :class-def :body first :members first) [:require :ensure]))})
        (for [c (:classes ast)
              :when (not (model/synthetic-class? (:name c)))
              section (:body c)
              [kind n] (case (:type section)
                         :feature-section (for [m (:members section) :when (= :method (:type m))] [:method m])
                         :constructors (for [m (:constructors section)] [:constructor m])
                         nil)
              :when (:body n)]
          {:key [kind (:name c) (:name n)] :node n :class (:name c)
           :private? (= :private (-> section :visibility :type))}))
       (sort-by #(or (:dbg/line (:node %)) 0))
       vec))

(defn- read-by-contracts
  "The names of the free functions of AST that a contract calls, other than
   their own, or that such a function calls: what their bodies do is part of
   what the contract says."
  [ast]
  (let [functions (into {} (map (juxt :name identity)) (:functions ast))
        called (fn [x] (set (for [n (ast-walk/maps x)
                                  :when (and (= :call (:type n)) (nil? (:target n)) (functions (:method n)))]
                              (:method n))))
        contracts (concat (for [{:keys [node]} (own-routines ast)]
                            (disj (called [(:require node) (:ensure node)]) (:name node)))
                          (for [f (:functions ast) :when (:lemma? f)] (called [(:require f) (:ensure f)]))
                          (for [c (:classes ast)] (called (:invariant c)))
                          (for [a (:type-aliases ast)] (called (:refinement a))))]
    (loop [found #{} todo (vec (distinct (apply concat contracts)))]
      (if-let [n (peek todo)]
        (recur (conj found n)
               (into (pop todo) (remove (conj found n)) (called (:body (functions n)))))
        found))))

(defn- title [{:keys [class node]}]
  (if class (str class "." (:name node)) (:name node)))

(defn- names-of
  "{name kind} for the parameters and variables of ROUTINE and the fields it
   can read (nex.body-changes/changes); RECORDED is what the type checker
   noted of it."
  [{:keys [class node]} class-map recorded]
  (let [kinds (fn [types] (into {} (keep (fn [[n t]] (when-let [k (body-changes/kind-of-type t)] [n k]))) types))]
    (merge (when class (kinds (fields-of class-map class (constantly true))))
           (into {} (filter val) (:locals recorded))
           (kinds (map (juxt :name :type) (:params node)))
           (when-let [t (:return-type node)] (kinds {"result" t})))))

(defn- with-body
  "AST with the body of NODE, found by identity, since a function's is also
   that of a class of its own, replaced by BODY."
  [ast node body]
  (let [old (:body node)]
    (letfn [(walk [x]
              (cond
                (identical? x old) body
                (map? x) (reduce-kv (fn [m k v] (let [v' (walk v)] (if (identical? v v') m (assoc m k v')))) x x)
                (vector? x) (reduce-kv (fn [m i v] (let [v' (walk v)] (if (identical? v v') m (assoc m i v')))) x x)
                (seq? x) (with-meta (apply list (map walk x)) (meta x))
                :else x))]
      (walk ast))))

;; ---------------------------------------------------------------------------
;; Running a call, and what it did

(defn- calls?
  "Whether STEP calls the routine R (own-routines)."
  [{[kind cls n] :key node :node} {:keys [op ctor routine]}]
  (and (= (count (:params node)) (count (:params routine)))
       (case kind
         :function (and (= :call op) (:function? routine) (= n (:name routine)))
         :method (and (= :call op) (= cls (:declared-in routine)) (= n (:name routine)))
         :constructor (and (= :create op) (= n ctor) (= cls (:declared-in routine))))))

(defn- needed
  "Of STEPS, the last and those before it that touch what it uses."
  [steps]
  (loop [i (- (count steps) 2) vars (run/step-uses (peek steps)) out (list (peek steps))]
    (if (neg? i)
      (vec out)
      (let [s (nth steps i) touched (into (run/step-uses s) (run/step-defines s))]
        (if (some vars touched)
          (recur (dec i) (into vars touched) (cons s out))
          (recur (dec i) vars out))))))

(defn- samples-of
  "Calls of R among SEQUENCES, each with the steps it needs, shortest first."
  [r sequences]
  (->> (for [steps sequences
             i (range (count steps))
             :when (calls? r (nth steps i))]
         (needed (subvec steps 0 (inc i))))
       distinct
       (sort-by count)
       (take samples-each)
       vec))

(def ^:private containers #{:array :set :map})

(defn- named-containers
  "STEP, a call, with each array, set and map it is given named first, so
   that what the call does to one can be seen: [lets step], each let with
   the :parameter it is for."
  [step]
  (let [found (for [[i a] (map-indexed vector (:args step)) :when (containers (:t a))] [i a])]
    [(vec (for [[i a] found]
            {:op :let :var (str "given" i) :value a :parameter (:name (nth (:params (:routine step)) i))}))
     (reduce (fn [s [i _]] (assoc-in s [:args i] {:t :ref :var (str "given" i)})) step found)]))

(defn- seen
  "The value V as data to compare: of an object, its class and the fields
   SHOWN-FIELDS gives for it ({class names}, or nil for all of them)."
  ([shown-fields v] (seen shown-fields v 0))
  ([shown-fields v depth]
   (cond
     (> depth 5) :deep
     (interp/nex-object? v)
     (let [cls (name (:class-name v)) shown (when shown-fields (get shown-fields cls #{}))]
       [:object cls (into (sorted-map)
                          (for [[k x] (:fields v)
                                :when (or (nil? shown) (contains? shown (name k)))]
                            [(name k) (seen shown-fields x (inc depth))]))])
     (instance? Map v) [:map (into {} (for [[k x] v] [(seen shown-fields k (inc depth)) (seen shown-fields x (inc depth))]))]
     (instance? java.util.Set v) [:set (into #{} (map #(seen shown-fields % (inc depth))) v)]
     (instance? Collection v) [:array (mapv #(seen shown-fields % (inc depth)) v)]
     (or (nil? v) (number? v) (string? v) (char? v) (boolean? v)) [:value v]
     ;; a function, a task, a Java object: not compared
     :else [:other])))

(defn- seen-text
  "What `seen` gave, as text."
  [[t a b]]
  (case t
    :value (cond (string? a) (gen/render {:t :str :v a})
                 (char? a) (gen/render {:t :char :v a})
                 :else (interp/nex-format-value a))
    :array (str "[" (str/join ", " (map seen-text a)) "]")
    :set (str "#{" (str/join ", " (sort (map seen-text a))) "}")
    :map (str "{" (str/join ", " (sort (map (fn [[k v]] (str (seen-text k) ": " (seen-text v))) a))) "}")
    :object (str a "(" (str/join ", " (map (fn [[k v]] (str k ": " (seen-text v))) b)) ")")
    "..."))

(defn- look
  "What there is to see after STEP, a call that went well in CTX: [[what
   data] ...], for its result, each container it was given (LETS), and the
   object it is of, through its public fields and QUERIES, an atom of
   {class routines}. A query found to change its object is taken out of
   QUERIES, and :again is given."
  [{:keys [engine shown-fields queries]} ctx step value lets]
  (let [at #((:lookup engine) ctx %)
        object (case (:op step) :create (:var step) :call (:target step))
        fields (when object (let [[_ _ fields] (seen shown-fields (at object))] fields))
        cls (when object (some-> (at object) :class-name name))]
    (loop [out (vec (concat
                     (when (:bind step) [[[:result] (seen shown-fields value)]])
                     (for [{:keys [var parameter]} lets] [[:argument parameter] (seen shown-fields (at var))])
                     (for [[f v] fields] [[:field f] v])))
           todo (when object (get @queries cls))]
      (if-let [[q & more] (seq todo)]
        (let [before (seen nil (at object))
              r (run/run-step ctx {:op :call :target object :routine q :args [] :bind "seen_after"}
                              (:timeout sample-options))]
          (if (not= before (seen nil (at object)))
            (do (swap! queries update cls (fn [qs] (vec (remove #(= (:name q) (:name %)) qs))))
                :again)
            (recur (conj out [[:query (:name q)]
                              (if (= :ok (:status r)) (seen shown-fields (:value r)) [:fails])])
                   more)))
        out))))

(defn- outcome
  "What the last of STEPS, a call, does in LAB: {:seen (look)}; {:broken
   true} when a contract does not hold in it, or it does not end; nil when
   it cannot be told, as when an earlier step fails."
  [{:keys [engine] :as lab} steps]
  (let [ctx ((:load engine))
        [lets step] (named-containers (peek steps))
        go #(run/run-step ctx % (:timeout sample-options))]
    (when (every? #(#{:ok :raised} (:status (go %))) (concat (pop steps) lets))
      (let [r (go step)]
        (case (:status r)
          :ok (let [seen (look lab ctx step (:value r) lets)]
                (if (= :again seen) (recur lab steps) {:seen seen}))
          :fail {:broken true}
          nil)))))

(defn- difference
  "[what theirs own] for the first thing of outcome THEIRS that is not as in
   OWN, or nil."
  [own theirs]
  (when (and (:seen own) (:seen theirs))
    (let [own (into {} (:seen own))]
      (first (for [[what v] (:seen theirs)
                   :let [o (get own what)]
                   :when (and o (not= o v))]
               [what v o])))))

(defn- simpler-steps
  "Ways to make STEPS, whose last is the call looked at, simpler."
  [steps]
  (concat (for [i (range (dec (count steps)))
                :let [s (check/without steps #{i})]
                :when (= (peek s) (peek steps))]
            s)
          (for [i (range (count steps)) j (range (count (:args (nth steps i))))
                v (gen/simpler (get-in steps [i :args j]))]
            (assoc-in steps [i :args j] v))))

(defn- simplest
  "STEPS, with which the bodies of OWN and THEIRS, two labs, differ, as short
   and simple as is soon found: {:steps s :difference d}."
  [own theirs steps deadline]
  (let [tries (atom 0)
        differ (fn [s]
                 (when (and (< (swap! tries inc) 250) (< (System/currentTimeMillis) deadline))
                   (when-let [d (difference (outcome own s) (outcome theirs s))] {:steps s :difference d})))]
    (loop [best {:steps steps :difference (difference (outcome own steps) (outcome theirs steps))}]
      (if-let [better (some differ (simpler-steps (:steps best)))]
        (recur better)
        best))))

;; ---------------------------------------------------------------------------
;; One routine

(defn- quietly
  "What F gives, or nil when it throws; its warnings are not shown."
  [f]
  (binding [*err* (java.io.StringWriter.)]
    (try (f) (catch Exception _ nil))))

(defn- lab
  "What running the program PREPARED needs, LIKE being another's."
  [{:keys [source-id ast]} like]
  (assoc like :engine (run/interpreter-engine source-id (run/declarations ast))))

(defn- try-change
  "The change C to the body of R as a finding, {:change c :steps s
   :difference d :does what it did in each run}; :same when no run told it
   from R's own, or from one of FOUND, :not-proved when it breaks a contract
   or is not proved, :not-nex when it does not type-check."
  [{:keys [path ast z3-path own deadline]} {:keys [node key]} runs found c]
  (if-let [prepared (quietly #(nex-eval/prepare-file path {:call-sites? true
                                                           :ast (with-body ast node (:body c))}))]
    (let [theirs (lab prepared own)
          does (reduce (fn [out [steps _]]
                         (let [after (outcome theirs steps)]
                           (if (:broken after) (reduced :broken) (conj out after))))
                       [] runs)
          differs (when (vector? does)
                    (first (for [[[steps before] after] (map vector runs does) :when (difference before after)] steps)))]
      (cond
        (= :broken does) :not-proved
        (or (nil? differs) (some #(= does (:does %)) found)) :same
        (not (quietly #(verify/routine-proved? prepared key z3-path))) :not-proved
        :else (assoc (simplest own theirs differs deadline) :change c :does does)))
    :not-nex))

(def ^:private findings-each "How many changed bodies are shown for a routine." 3)

(defn- repeats?
  "Whether the change C says little beside FOUND: a second whole body, a
   second change of one line, or the same statement in another place."
  [found c]
  (some (fn [{f :change}]
          (or (and (:whole? c) (:whole? f))
              (and (:line c) (= (:line f) (:line c)))
              (and (:now c) (= (:now f) (:now c)))))
        found))

(defn- examine
  "What `nex weak` says of the routine R: {:routine r :state s :found
   findings :tried n}, S being :weak, :none, :no-ensure, :read-by-contracts,
   :not-proved, :not-run or :no-time."
  [{:keys [prepared z3-path own sequences deadline class-map read-by-contracts] :as job} {:keys [node key private?] :as r}]
  (let [say (fn [state] {:routine r :state state :found [] :tried 0})
        late? #(>= (System/currentTimeMillis) deadline)
        recorded (first (filter #(= key (verify/routine-key %)) (:routines prepared)))]
    (cond
      (empty? (:ensure recorded)) (say :no-ensure)
      (and (= :function (first key)) (contains? read-by-contracts (:name node))) (say :read-by-contracts)
      (late?) (say :no-time)
      private? (say :not-run)
      (not (verify/routine-proved? prepared key z3-path)) (say :not-proved)
      :else
      (let [samples (samples-of r @sequences)
            ;; once to find which queries change their object, and again
            _ (doseq [s samples] (outcome own s))
            runs (vec (for [s samples :let [o (outcome own s)] :when (:seen o)] [s o]))]
        (if (empty? runs)
          (say :not-run)
          (loop [[c & more :as todo] (body-changes/changes node (names-of r class-map recorded)) found [] tried 0]
            (cond
              (or (empty? todo) (= findings-each (count found)) (late?))
              {:routine r :found found :tried tried
               :state (cond (seq found) :weak (seq todo) :no-time :else :none)}
              (repeats? found c) (recur more found tried)
              :else
              (let [t (try-change job r runs found c)]
                (recur more (if (map? t) (conj found t) found) (if (= :not-nex t) tried (inc tried)))))))))))

(defn weak-data
  "What `nex weak` finds in the Nex file at PATH: {:routines (examine)}, or
   {:no-z3? true}. OPTS: default-options, and :routines, the only ones to
   look at, each as `name` or `Class.name`. Throws when the file does not parse or
   type-check, or lacks one of them."
  [path opts]
  (let [{:keys [seconds seed routines]} (merge default-options opts)
        ast (parser/ast (slurp path))
        {:keys [source-id module-ast] :as prepared} (nex-eval/prepare-file path {:call-sites? true :ast ast})
        own (own-routines ast)
        named? (fn [n r] (or (= n (title r)) (= n (:name (:node r)))))
        wanted (if (seq routines) (filter (fn [r] (some #(named? % r) routines)) own) own)
        z3-path (:path (z3/find-z3))]
    (doseq [n routines :when (not-any? #(named? n %) own)]
      (throw (ex-info (str "no routine `" n "` with a body in the file") {})))
    (if-not (and z3-path (z3/version z3-path))
      {:no-z3? true}
      (binding [run/*alone?* true
                lemmas/*checked?* true]
        (let [deadline (+ (System/currentTimeMillis) (* 1000 seconds))
              class-map (into {} (map (juxt :name identity)) (:classes module-ast))
              sampled (delay (check/samples prepared (assoc sample-options :seed seed
                                                            :deadline (+ (System/currentTimeMillis) (* 250 seconds)))))
              queries (delay (into {} (for [u (:units @sampled) :when (:class u)]
                                        [(:class u) (filterv #(and (empty? (:params %)) (:return-type %) (not (:skip %)))
                                                             (:routines u))])))
              shown (into {} (for [c (keys class-map)]
                               [c (set (keys (fields-of class-map c #(not= :private %))))]))
              job (delay {:path path :ast ast :prepared prepared :z3-path z3-path :deadline deadline
                          :class-map class-map
                          :read-by-contracts (read-by-contracts ast)
                          :sequences (delay (:sequences @sampled))
                          :own (lab prepared {:shown-fields shown :queries (atom @queries)})})]
          {:source-id source-id
           :routines (mapv #(examine @job %) wanted)})))))

;; ---------------------------------------------------------------------------
;; The reports

(defn- plural [n word] (str n " " word (when (not= 1 n) "s")))

(defn- line-of [{:keys [node]}] (or (:dbg/line node) (some :dbg/line (:body node))))

(defn- change-text [{:keys [whole? line was now]}]
  (cond
    (and whole? now) (str "its whole body can be `" now "`")
    whole? "its body can be left empty"
    now (str "line " line " can be `" now "` in place of `" was "`")
    :else (str "line " line ", `" was "`, can be left out")))

(defn- example
  "The FINDING's example: {:before [text] :call text :what w :theirs t :own o
   :text t}, W being :result, or [:argument n], [:field n] or [:query n]."
  [{:keys [steps difference]}]
  (let [[what theirs own] difference
        steps (vec (check/renumber steps))
        text (fn [d] (if (= [:fails] d) "an error" (seen-text d)))
        before (mapv run/step-text (pop steps))
        call (run/step-text (dissoc (peek steps) :bind))
        [kind n] what
        theirs (text theirs)
        own (text own)]
    {:before before
     :call call
     :what (if n (str (name kind) " " n) (name kind))
     :theirs theirs
     :own own
     :text (str (when (seq before) (str "after " (str/join "; " before) ", "))
                (case kind
                  :result (str call " returns " theirs ", and yours returns " own)
                  :argument (str call " leaves `" n "` as " theirs ", and yours as " own)
                  :field (str call " leaves the field `" n "` as " theirs ", and yours as " own)
                  :query (str call " makes `" n "` return " theirs ", and yours " own)))}))

(defn- names [rs] (str/join ", " (map (comp title :routine) rs)))

(defn print-report
  "Print DATA (weak-data) of the file shown as SHOWN."
  [shown {:keys [routines no-z3?]}]
  (if no-z3?
    (println (str shown ": nothing can be proved without Z3 (`nex verify --install-z3`)"))
    (let [by (group-by :state routines)
          weak (:weak by)
          looked (+ (count weak) (count (:none by)))]
      (println (str shown ": " (plural looked "contract") " tested, "
                    (if (seq weak)
                      (str (count weak) " met by a body that does something else")
                      "and no other body found that meets one")))
      (doseq [{:keys [routine found]} weak]
        (println)
        (println (str "  " (title routine) (when-let [l (line-of routine)] (str ", line " l))))
        (doseq [f found]
          (println (str "    " (change-text (:change f))))
          (println (str "      " (:text (example f))))))
      (when (seq weak)
        (println)
        (println "Each of these is proved too. Either the difference does not matter, or the")
        (println "contract lacks a clause that says so."))
      (let [notes (for [[state text] [[:no-ensure "promise nothing, having no `ensure`"]
                                      [:read-by-contracts "not tested, since contracts call them, so what they do is part of those"]
                                      [:not-proved "not tested, not being proved with no gap (`nex verify`)"]
                                      [:not-run "not tested, since they are private or no call of them could be made"]
                                      [:no-time "not all tested in the time given (--seconds)"]]
                        :when (seq (get by state))]
                    (str "  " text ": " (names (get by state))))]
        (when (seq notes)
          (println)
          (run! println notes))))))

(def format-version 1)

(defn report-json
  "DATA of the file shown as SHOWN, as the JSON object `nex weak --json`
   writes."
  [shown {:keys [routines no-z3?]}]
  (array-map
   "format" "nex-weak"
   "version" format-version
   "file" shown
   "status" (cond no-z3? "no-prover" (some #(= :weak (:state %)) routines) "weak" :else "none-found")
   "routines" (vec (for [{:keys [routine state found tried]} routines]
                     (array-map
                      "id" (title routine)
                      "line" (line-of routine)
                      "state" (name state)
                      "tried" tried
                      "bodies" (vec (for [{:keys [change] :as f} found
                                          :let [{:keys [before call what theirs own text]} (example f)]]
                                      (array-map
                                       "line" (:line change)
                                       "whole" (boolean (:whole? change))
                                       "was" (:was change)
                                       "now" (:now change)
                                       "text" (change-text change)
                                       "example" (array-map "before" before "call" call "what" what
                                                            "changed" theirs "own" own "text" text)))))))))

(defn error-json [message shown]
  (array-map "format" "nex-weak" "version" format-version "file" shown
             "status" "error" "errors" [{"message" message}]))

(defn- written
  "X with each made-up name in its text as the program wrote it."
  [x]
  (cond (string? x) (refs/written-names x)
        (map? x) (apply array-map (mapcat (fn [[k v]] [k (written v)]) x))
        (sequential? x) (mapv written x)
        :else x))

(defn write [json] (json/write-str (written json) :indent true :escape-slash false))

(defn exit-status
  "1 when DATA has a contract another body meets, 2 when there is no Z3."
  [{:keys [routines no-z3?]}]
  (cond no-z3? 2 (some #(= :weak (:state %)) routines) 1 :else 0))

(def usage
  "Usage: nex weak <file.nex> [options]

Looks for contracts that say too little. The body of each routine that
`nex verify` proves is changed in small ways. A changed body that is proved
too, and that does something else when run, is shown with a call that tells
the two apart. Either the difference does not matter, or the contract lacks
a clause.

Finding none does not show that a contract says enough. Private routines,
those with no `ensure`, those not proved, and functions that contracts call
are not tested. The routines are run, but none that may use files, the
network, the clock, threads or Java.

Exits with 0 when none is found, 1 when one is, and 2 when the file cannot
be tested.

Options:
  --routine NAME  Test only this routine, as `name` or `Class.name`;
                  give it again for each other one
  --seconds N     Time limit for the whole run (default 60)
  --seed N        Seed for the calls that are made (default 1)
  --json          Write the report as JSON, for a program to read")

(defn parse-args
  "[path opts] from the command line, or throws with a message."
  [args]
  (loop [[a & more] args path nil opts {}]
    (let [number (fn [k]
                   (let [n (some-> (first more) parse-long)]
                     (when-not (and n (or (pos? n) (= :seed k)))
                       (throw (ex-info (str a " needs a number") {:usage true})))
                     (assoc opts k n)))]
      (cond
        (nil? a) (if path [path opts] (throw (ex-info "No file given" {:usage true})))
        (= a "--json") (recur more path (assoc opts :json? true))
        (= a "--seconds") (recur (rest more) path (number :seconds))
        (= a "--seed") (recur (rest more) path (number :seed))
        (= a "--routine") (if (first more)
                            (recur (rest more) path (update opts :routines (fnil conj []) (first more)))
                            (throw (ex-info "--routine needs a name" {:usage true})))
        (str/starts-with? a "--") (throw (ex-info (str "Unknown option " a) {:usage true}))
        path (throw (ex-info (str "Only one file can be tested at a time, not " a) {:usage true}))
        :else (recur more a opts)))))
