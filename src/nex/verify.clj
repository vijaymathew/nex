(ns nex.verify
  "`nex verify`: show which calls meet their callee's precondition for every
   input (docs/proposals/static-contracts.md, step 3).

   The type checker records each call, in the file being verified, of a
   routine with a precondition, together with what the facts it holds there
   say of each argument (nex.typechecker/record-call-site!). Each clause of
   that precondition becomes an *obligation*: a condition, written in the
   callee's terms, and the ranges of the arguments it reads. A prover then
   gives each obligation one of three results:

     :proved   true for every value the arguments may have here
     :failed   false for every one of them
     :unknown  neither, with the reason

   The only prover so far is nex.ranges. A proof is sound because ranges
   are: an argument's range holds every value it may have, never fewer.

   A function's or constructor's call that always fails is a type error
   already, so a file that has one does not get this far. A method call is
   never an error, since an override may accept more, but it can be proved:
   it is checked against the contract of the class it is called through."
  (:require [clojure.string :as str]
            [nex.eval :as nex-eval]
            [nex.fmt :as fmt]
            [nex.ranges :as ranges]
            [nex.static-contracts :as sc]))

;; ---------------------------------------------------------------------------
;; Obligations

(defn obligations
  "One obligation for each clause of the precondition of each of CALL-SITES
   (nex.typechecker/record-call-site!): the site, with the clause's :label
   and :condition and its :clause index."
  [call-sites]
  (vec (for [site call-sites
             [i {:keys [label condition]}] (map-indexed vector (:assertions site))
             :when condition]
         (-> site
             (dissoc :assertions)
             (assoc :label label :condition condition :clause i
                    :in-caller-terms (get (:in-caller-terms site) i))))))

;; ---------------------------------------------------------------------------
;; Purity
;;
;; The type checker notes, for each free function, what in its body may make
;; it give a different answer for the same values, and which free functions
;; it calls (nex.typechecker, *purity*). A function is pure when it has no
;; such note and calls only pure functions.

(defn impurity
  "{function name reason} for each function of PURITY (the type checker's
   notes) that is not pure: what its own body does, or `calls f, which ...`."
  [purity]
  (loop [why (into {} (keep (fn [[f {:keys [impure]}]] (when (seq impure) [f (first (sort impure))])))
                   purity)]
    (let [more (into {}
                     (keep (fn [[f {:keys [calls]}]]
                             (when-not (contains? why f)
                               (when-let [g (first (filter #(or (contains? why %) (not (contains? purity %)))
                                                           (sort calls)))]
                                 [f (if (contains? purity g)
                                      (str "calls " g ", which " (get why g))
                                      (str "calls " g))]))))
                     purity)]
      (if (empty? more) why (recur (merge why more))))))

(defn pure?
  "Whether free function F is pure, given IMPURITY (impurity) and PURITY."
  [purity impurity f]
  (and (contains? purity f) (not (contains? impurity f))))

;; ---------------------------------------------------------------------------
;; Effects
;;
;; A state condition (docs/proposals/static-contracts.md, Known conditions)
;; stops holding wherever something may change. The type checker logs, in
;; order, each call, `create` and assignment to a field or a top-level
;; variable, with its effect, and notes for each routine what its body does
;; (nex.typechecker, *effects*). Here they are settled: a routine may change
;; something when its body does, or a routine it calls may, or one nex
;; verify cannot see.

(defn- routine-name
  [[kind cls m]]
  (case kind
    :heap-comparators "a Min_Heap's comparator"
    :function cls
    :method (str cls "." m)
    :constructor (str "create " cls "." m)
    (str cls)))

(defn- settle
  "{routine reason} for each routine of NOTES whose own body has a reason
   under K (:changes or :outside), or calls one that has, or one NOTES does
   not hold."
  [notes k]
  (loop [why (into {} (keep (fn [[r n]] (when (seq (get n k)) [r (first (sort (get n k)))])))
                   notes)]
    (let [more (into {}
                     (keep (fn [[r {:keys [calls]}]]
                             (when-not (contains? why r)
                               (when-let [g (first (filter #(or (contains? why %) (not (contains? notes %)))
                                                           (sort-by str calls)))]
                                 [r (str "calls " (routine-name g) ", which "
                                         (get why g "nex verify does not follow"))]))))
                     notes)]
      (if (empty? more) why (recur (merge why more))))))

(defn- effect-reason
  "Why EFFECT may do K (:changes or :outside), given SETTLED (settle for
   K) and NOTES; nil if it does not."
  [effect k settled notes]
  (or (first (sort (get effect k)))
      (some (fn [r]
              (cond
                (contains? settled r) (str "calls " (routine-name r) ", which " (get settled r))
                (not (contains? notes r)) (str "calls " (routine-name r) ", which nex verify does not follow")))
            (sort-by str (:calls effect)))))

(defn- span-ends
  "{span id [start end]} of the log's spans: where code that may run again
   starts and ends. A span not closed runs to the end of the log."
  [log]
  (let [starts (into {} (keep-indexed (fn [i e] (when-let [id (:span-start e)] [id i]))) log)
        ends (into {} (keep-indexed (fn [i e] (when-let [id (:span-end e)] [id i]))) log)]
    (into {} (map (fn [[id s]] [id [s (get ends id (count log))]])) starts)))

(defn- context
  "What prove needs, worked out once for a file: from PURITY, the type
   checker's notes on free functions, and EFFECTS, its log and notes on what
   may change."
  [purity effects]
  (let [impurity (impurity purity)
        notes (:notes effects)
        log (vec (:log effects))]
    (let [changes (settle notes :changes)]
      {:purity purity
       :impurity impurity
       :pure? (partial pure? purity impurity)
       :effects (some? effects)
       :spawn? (:spawn? effects)
       ;; The built-in collections, print and `+` call these by
       ;; themselves, where no call shows: nex verify relies on their
       ;; changing nothing.
       :implicit (first (sort-by str (for [[[kind _ m :as r] _] notes
                                           :when (and (= :method kind)
                                                      (#{"equals" "hash" "compare" "to_string"} m)
                                                      (contains? changes r))]
                                       r)))
       :notes notes
       :log log
       :spans (vals (span-ends log))
       :changes changes
       :outside (settle notes :outside)})))

(defn- what-changed
  "Where something may change between a state condition learned at SINCE
   and a call at POSITION, in the log: the first such event, as {:line
   :because}, or nil. A loop or a block that can retry, started after SINCE
   and still running at POSITION, may run its later code before POSITION
   again, so all of it counts."
  [{:keys [log spans changes notes]} since position]
  (let [end (reduce (fn [end [s e]]
                      (if (and (<= since s) (< s position) (< position e)) (max end e) end))
                    position spans)]
    (some (fn [i]
            (let [{:keys [effect line]} (nth log i)]
              (when effect
                (when-let [r (effect-reason effect :changes changes notes)]
                  {:line line :because r}))))
          (range since (min end (count log))))))

(defn- why-not-kept
  "Why state condition C, known in the obligation's caller, cannot be used
   at the call: nil when it can."
  [{:keys [spawn? changes outside notes] :as ctx} {:keys [effect since]} position]
  (cond
    (not (:effects ctx)) {:why :no-effects}
    spawn? {:why :tasks}
    (:implicit ctx) {:why :implicit :routine (routine-name (:implicit ctx))
                     :because (get (:changes ctx) (:implicit ctx))}
    :else
    (or (when-let [r (effect-reason effect :changes changes notes)]
          {:why :changing-query :because r})
        (when-let [r (effect-reason effect :outside outside notes)]
          {:why :outside-query :because r})
        (when-let [w (what-changed ctx since position)]
          (assoc w :why :changed)))))

;; ---------------------------------------------------------------------------
;; Proving

(defn- known-values
  "{condition-key value} of the conditions in KNOWN that hold at the call
   at POSITION: a value condition whose functions are all pure, a state
   condition that nothing may have changed. With ALL?, every one of them."
  [ctx known position all?]
  (into {} (keep (fn [[k {:keys [value functions state?] :as c}]]
                   (when (or all?
                             (if state?
                               (nil? (why-not-kept ctx c position))
                               (every? (:pure? ctx) functions)))
                     [k value])))
        known))

(defn- answer-in-caller-terms
  "What the obligation's clause, read in the caller's terms, gives with
   the conditions known there that hold (known-values)."
  ([obligation ctx] (answer-in-caller-terms obligation ctx false))
  ([{:keys [in-caller-terms known position]} ctx all?]
   (if in-caller-terms
     (binding [ranges/*known* (known-values ctx known (or position 0) all?)]
       (ranges/answer (:ranges in-caller-terms) (:condition in-caller-terms)))
     :unknown)))

(defn- why-not-proved-by-known
  "Why the conditions known at the call do not prove the obligation, when
   all of them together would: a function that is not pure, or a state
   condition something may have changed. nil otherwise."
  [{:keys [known position in-caller-terms] :as obligation} {:keys [pure? impurity] :as ctx}]
  (when (= :true (answer-in-caller-terms obligation ctx true))
    (let [dropped (remove (fn [[_ c]] (if (:state? c)
                                        (nil? (why-not-kept ctx c (or position 0)))
                                        (every? pure? (:functions c))))
                          known)
          [k c] (first (sort-by (comp str key) dropped))]
      (when c
        (if (:state? c)
          (assoc (why-not-kept ctx c (or position 0)) :condition k)
          (let [f (first (sort (remove pure? (:functions c))))]
            {:why :impure :function f :because (get impurity f "is not known") :checked? true}))))))

(defn- has-call?
  "Whether NODE calls something: a query the caller could check first. The
   `length` of a String the ranges follow is no such query: its range says
   all there is."
  [node strings]
  (cond
    (map? node) (or (and (= :call (:type node)) (nil? (ranges/bound-name node))
                         (not (some-> (ranges/length-target node) ranges/bound-name strings)))
                    (some #(has-call? % strings) (vals node)))
    (sequential? node) (some #(has-call? % strings) node)
    :else false))

(defn prove
  "OBLIGATION with its :result, and for one not proved its :reason: either
   {:why :unsupported :part node}, a part of the condition nex.ranges cannot
   follow, {:why :too-wide}, when the arguments' ranges are too wide to
   decide it, {:why :impure :function f :because r}, when a known condition
   would prove it but calls a function F that is not pure, {:why :not-shown
   :condition c}, a condition the caller could check and does not, or one
   of why-not-kept's, when a state condition would prove it but may no
   longer hold. A call no state reaches is proved, with {:why :unreached}. A
   method call that can never meet the declared class's precondition is
   unknown, {:why :only-an-override}: the object's class may accept more.

   The clause is tried in the callee's terms, with the ranges of the
   arguments, and in the caller's, with the conditions known there. CTX is
   context's, from the type checker's notes on free functions and on what
   may change."
  ([obligation] (prove obligation (context {} nil)))
  ([{:keys [reached? arguments condition] :as obligation} ctx]
   (if-not reached?
     (assoc obligation :result :proved :reason {:why :unreached})
     (let [env (update-vals arguments :range)
           {:keys [pure? impurity]} ctx
           by-ranges (ranges/answer env condition)
           by-known (answer-in-caller-terms obligation ctx)]
       (cond
         (or (= :true by-ranges) (= :true by-known))
         (assoc obligation :result :proved)
         ;; A method's override may accept what the declared class does not.
         (or (= :false by-ranges) (= :false by-known))
         (let [known (when-not (= :false by-ranges)
                       {:known-false (:condition (:in-caller-terms obligation))})]
           (if (= :method (:kind obligation))
             (assoc obligation :result :unknown :reason (merge {:why :only-an-override} known))
             (assoc obligation :result :failed :reason (merge {:why :never-holds} known))))
         :else
         (assoc obligation :result :unknown
                :reason (let [{:keys [functions state] c :condition caller-ranges :ranges} (:in-caller-terms obligation)
                              impure (first (sort (remove pure? functions)))]
                          (cond
                            impure
                            {:why :impure :function impure :because (get impurity impure "is not known")
                             :checked? (= :true (answer-in-caller-terms obligation ctx true))}
                            :else
                            (or (why-not-proved-by-known obligation ctx)
                                ;; A condition the caller could check, and
                                ;; nothing here shows.
                                (when (and (or (seq functions) (= "Boolean" (:type state)))
                                           (has-call? c (set (keep (fn [[n r]] (when (= :str (:kind r)) n))
                                                                   caller-ranges))))
                                  {:why :not-shown :condition c})
                                (if-let [part (ranges/unsupported-part (set (keys env)) condition)]
                                  {:why :unsupported :part part}
                                  {:why :too-wide}))))))))))

(def ^:private severity {:proved 0 :unknown 1 :failed 2})

(defn- site-key [o] [(:line o) (:column o) (:callee o)])

(defn results
  "The proved OBLIGATIONS, one for each clause of each call. The type
   checker may check one call more than once (a `fn` literal's body, for
   one): a clause is then only as good as its worst result. CTX is
   context's."
  [obligations ctx]
  (->> obligations
       (map #(prove % ctx))
       (group-by (juxt site-key :clause))
       vals
       (map #(apply max-key (comp severity :result) (reverse %)))
       (sort-by (juxt :line :column :clause))
       vec))

(defn calls
  "RESULTS grouped by call, in the order of the file: {:result r :clauses
   results}, R being the worst result of its clauses."
  [results]
  (->> results
       (partition-by site-key)
       (mapv (fn [clauses]
               {:result (:result (apply max-key (comp severity :result) (reverse clauses)))
                :clauses (vec clauses)}))))

;; ---------------------------------------------------------------------------
;; The report

(defn- source
  [node]
  (when node
    (try (fmt/format-expression node) (catch Exception _ nil))))

(defn- call-text
  [{:keys [node callee]}]
  (let [text (or (source node) (str callee "(...)"))]
    (if (> (count text) 40)
      (str (subs text 0 37) "...")
      text)))

(defn- clause-text
  [{:keys [label condition]}]
  (let [text (or (source condition) "...")]
    (if label (str label ": " text) text)))

(defn- full-range?
  [r]
  (or (= r ranges/any-integer) (= r ranges/any-boolean) (= r ranges/any-string)))

(defn- describe-argument
  "`n can be any Integer here`, `whole is count, which is 0 or less here`."
  [param {:keys [range node]}]
  (let [text (source node)
        values (if (full-range? range)
                 (str "can be " (sc/describe-range range))
                 (str "is " (sc/describe-range range)))]
    (cond
      (empty? (sc/names-read node)) (str param " is " (sc/describe-range range))
      (or (nil? text) (= text param)) (str param " " values " here")
      :else (str param " is " text ", which " values " here"))))

(defn- describe-part
  "Why nex verify cannot follow PART of a condition of a call to a routine
   with PARAMS."
  [part params]
  (let [name (ranges/bound-name part)
        param (when name (some #(when (= name (:name %)) %) params))]
    (if param
      (str name " is " (if (string? (:type param))
                         (let [t (:type param)]
                           (str (if (re-find #"^[AEIOU]" t) "an " "a ") t))
                         "of a type")
           ", which nex verify does not follow yet")
      (str "not a condition nex verify understands: `" (or (source part) "...") "`"))))

(defn reason-text
  "Why RESULT, an obligation not proved, or proved without being reached,
   is so, in words."
  [{:keys [reason arguments condition params]}]
  (let [read (filter #(contains? arguments %) (sc/names-read condition))
        values (str/join "; " (map #(describe-argument % (get arguments %)) read))]
    (case (:why reason)
      :unreached "this call is never reached"
      :never-holds (cond
                     (:known-false reason)
                     (str "it can never hold: " (or (source (:known-false reason)) "it")
                          " was checked and is false here")
                     (seq read) (str "it can never hold: " values)
                     :else "it can never hold")
      :only-an-override (str "it never holds here"
                             (cond
                               (:known-false reason)
                               (str " (" (or (source (:known-false reason)) "it")
                                    " was checked and is false)")
                               (seq read) (str " (" values ")"))
                             ", so the call works only if the object's class accepts more")
      :unsupported (describe-part (:part reason) params)
      :impure (str (if (:checked? reason) "it was checked here, but " "")
                   (:function reason) " may not give the same answer twice: it "
                   (:because reason))
      :changed (str "it was checked, but "
                    (when (:line reason) (str "line " (:line reason) " "))
                    "may have changed it since: it " (:because reason))
      :tasks (str "it was checked, but the program starts tasks, which may change"
                  " an object at any time, so nex verify keeps no conditions on objects")
      :implicit (str "it was checked, but " (:routine reason) " may change something ("
                     (:because reason) "), and collections, print and + call it where no"
                     " call shows, so nex verify keeps no conditions on objects")
      :changing-query (str "it was checked, but checking it may change something: it "
                           (:because reason))
      :outside-query (str "it was checked, but it may not give the same answer twice: it "
                          (:because reason))
      :no-effects "it was checked, but nex verify was not told what may change it"
      :not-shown (str "nothing here shows that " (or (source (:condition reason)) "it")
                      " holds; an `if` or a `require` that checks it would prove the call")
      :too-wide (if (seq read) values "the values here are not enough to decide it")
      nil)))

(defn- plural [n word] (str n " " word (when (not= 1 n) "s")))

(defn print-report
  "Print the report on CALLS (calls) in the file shown as SHOWN: the counts,
   then each call not proved, with each clause not proved and why. With
   ALL?, the proved calls too."
  [shown calls all?]
  (let [counts (frequencies (map :result calls))
        listed (filter #(or all? (not= :proved (:result %))) calls)
        width (min 32 (reduce max 0 (map (comp count call-text first :clauses) listed)))
        pad #(str % (apply str (repeat (- width (count %)) " ")))]
    (println (str shown ": " (plural (count calls) "call") " with preconditions"))
    (doseq [r [:proved :failed :unknown]
            :let [n (get counts r 0)]
            :when (or (pos? n) (= r :proved))]
      (println (format "  %-8s %d" (name r) n)))
    (doseq [{:keys [clauses result]} listed
            :let [first-clause (first clauses)
                  shown-clauses (if (= :proved result)
                                  clauses
                                  (remove #(= :proved (:result %)) clauses))
                  ;; No state reaches it: said once, for the whole call.
                  unreached? (not (:reached? first-clause))]]
      (println)
      (doseq [[i c] (map-indexed vector shown-clauses)
              :let [lead (if (zero? i)
                           (str "  " (format "line %-4d" (or (:line first-clause) 0)) " "
                                (pad (call-text first-clause)) "  ")
                           (apply str (repeat (+ 14 width) " ")))
                    why (reason-text c)]]
        (println (str lead (when (= :failed (:result c)) "FAILED  ") (clause-text c)))
        (when (and why (not unreached?))
          (println (str (apply str (repeat 12 " ")) why))))
      (when unreached?
        (println (str (apply str (repeat 12 " ")) "this call is never reached"))))
    (when (pos? (get counts :proved 0))
      (println)
      (println "A proof assumes that the routine making the call was itself called with")
      (println "its precondition met. That is checked when the program runs, but not")
      (println "under --skip-contracts."))))

;; ---------------------------------------------------------------------------
;; The command

(defn verify-call-sites
  "The calls (calls) of CALL-SITES (nex.typechecker/record-call-site!),
   each obligation proved, with PURITY and EFFECTS the type checker's notes
   on free functions and on what may change."
  ([call-sites] (verify-call-sites call-sites {} nil))
  ([call-sites purity] (verify-call-sites call-sites purity nil))
  ([call-sites purity effects]
   (calls (results (obligations call-sites) (context (or purity {}) effects)))))

(defn verify-file
  "Verify the calls in the Nex file at PATH, print the report, and return
   the calls (calls). Throws when the file does not parse or type-check.
   OPTS: :display-path, the name to show; :all?, list proved calls too."
  [path opts]
  (let [{:keys [call-sites purity effects]} (nex-eval/prepare-file path {:call-sites? true})
        calls (verify-call-sites call-sites purity effects)]
    (print-report (or (:display-path opts) path) calls (:all? opts))
    calls))

(def usage
  "Usage: nex verify <file.nex> [options]

Shows which calls in the file meet their callee's precondition for every
input, without running the program. Experimental: so far it follows only
Integer and Boolean arguments, using what `require` and `if` say of them.

Each call is proved, unknown (with the reason), or failed: it can never
meet its precondition.

Options:
  --all       List the proved calls too
  --strict    Exit with status 1 when a call is not proved")

(defn parse-args
  "[path opts] from the command line, or throws with a message."
  [args]
  (loop [[a & more] args path nil opts {}]
    (cond
      (nil? a) (if path
                 [path opts]
                 (throw (ex-info "No file given" {:usage true})))
      (= a "--all") (recur more path (assoc opts :all? true))
      (= a "--strict") (recur more path (assoc opts :strict? true))
      (str/starts-with? a "--") (throw (ex-info (str "Unknown option " a) {:usage true}))
      path (throw (ex-info (str "Only one file can be verified at a time, not " a) {:usage true}))
      :else (recur more a opts))))

(defn exit-status
  "0 when CALLS are all proved; 1 when one failed, or, under STRICT?, is
   unknown."
  [calls strict?]
  (let [results (set (map :result calls))]
    (if (or (results :failed) (and strict? (results :unknown))) 1 0)))
