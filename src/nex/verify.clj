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

   The first prover is nex.ranges, with the conditions known at the call. A
   proof is sound because ranges are: an argument's range holds every value
   it may have, never fewer. What they leave unknown is then asked of Z3,
   when there is one (nex.z3), with the same ranges and known conditions as
   facts (nex.smt): Z3 can relate one variable to another, which ranges
   cannot. When Z3 finds values that break a clause, the routine the call is
   in is run with them (nex.confirm), and the call has failed when that run
   breaks the clause at this very call.

   A function's or constructor's call that always fails is a type error
   already, so a file that has one does not get this far. A method call is
   never an error, since an override may accept more, but it can be proved:
   it is checked against the contract of the class it is called through."
  (:require [clojure.string :as str]
            [nex.confirm :as confirm]
            [nex.eval :as nex-eval]
            [nex.fmt :as fmt]
            [nex.prove :as prove]
            [nex.ranges :as ranges]
            [nex.refinements :as refs]
            [nex.smt :as smt]
            [nex.static-contracts :as sc]
            [nex.types.runtime :as rt]
            [nex.z3 :as z3]
            [nex.z3-install :as z3-install]))

;; ---------------------------------------------------------------------------
;; Obligations

(defn obligations
  "One obligation for each clause of the precondition of each of CALL-SITES
   (nex.typechecker/record-call-site!): the site, with the clause's :label
   and :condition, the clause as :written, and its :clause index."
  [call-sites]
  (vec (for [site call-sites
             [i {:keys [label condition written]}] (map-indexed vector (:assertions site))
             :when condition]
         (-> site
             (dissoc :assertions)
             (assoc :label label :condition condition :written (or written condition) :clause i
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
       :described (:described effects)
       :log log
       :spans (vals (span-ends log))
       :changes changes
       :outside (settle notes :outside)
       :closures (:closures effects)})))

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

(defn- with-arguments
  "CONDITION, in the callee's terms, with each parameter replaced by its
   argument in ARGUMENTS ({param {:node n}}). Any other name it reads, a
   field or a top-level variable, means something else in the caller, so
   it is made a part nothing can translate."
  [condition arguments]
  (letfn [(sub [node]
            (cond
              (map? node)
              (if-let [n (ranges/bound-name node)]
                (or (get-in arguments [n :node]) {:type ::not-translated})
                (let [walked (into {} (map (fn [[k v]] [k (sub v)])) node)]
                  ;; A target named bare, as `s` in `s.length`. The argument
                  ;; put in its place is in the caller's terms already, so
                  ;; it is not walked again.
                  (if (and (= :call (:type node)) (string? (:target node)))
                    (assoc walked :target (or (get-in arguments [(:target node) :node])
                                              {:type ::not-translated}))
                    walked)))
              (sequential? node) (mapv sub node)
              :else node))]
    (sub condition)))

(declare source)

(defn- with-texts
  "KINDS (nex.typechecker/call-kinds), each with its :text, as written."
  [kinds]
  (into {} (map (fn [[k info]] [k (assoc info :text (source k))])) kinds))

(defn- goal-calls
  "Of KINDS (nex.typechecker/call-kinds), those of a clause to prove at a
   call at POSITION, whose target and arguments began to be evaluated at
   SINCE in the log, that Z3 may take as values it does not know
   (docs/proposals/calls-in-conditions.md): each must give one value, so
   change nothing and read nothing outside the program, or, for a free
   function, be pure. None when nothing is known of what may change, when
   something may change at any time, or when the target or an argument
   may have changed what the clause reads: it reads it again, after
   them."
  [ctx kinds since position]
  (when (and (seq kinds) (:effects ctx) since position
             (not (:spawn? ctx)) (not (:implicit ctx))
             (nil? (what-changed ctx since position)))
    (let [{:keys [changes outside notes]} ctx]
      (into {} (filter (fn [[_ {:keys [how effect name]}]]
                         (case how
                           (:name :field :builtin :get :literal) true
                           :routine (and (nil? (effect-reason effect :changes changes notes))
                                         (nil? (effect-reason effect :outside outside notes)))
                           :function (boolean ((:pure? ctx) name))
                           false)))
            kinds))))

(defn- evaluated-calls
  "The condition-keys of the calls known condition KEY surely evaluated,
   when it gave its value: not those of the side of an `and`, `or` or
   `implies`, or of a branch of a `when`, that may not have run."
  [key]
  (letfn [(walk [n]
            (cond
              (map? n)
              (case (:type n)
                :binary (if (#{"and" "or" "implies"} (:operator n)) (walk (:left n)) (concat (walk (:left n)) (walk (:right n))))
                :when (walk (:condition n))
                :quantifier nil
                :call (cons (ranges/condition-key n) (mapcat walk (cons (:target n) (:args n))))
                (mapcat walk (vals n)))
              (sequential? n) (mapcat walk n)
              :else nil))]
    (set (walk key))))

(defn z3-query
  "PROVED, an obligation prove left unknown, as a query for Z3
   (nex.smt/query), with the ranges of the caller's names and the
   conditions known there that hold as facts. The clause is read in the
   caller's terms (in-caller-terms), or else with each parameter replaced
   by its argument: as the type checker read it (:with-arguments), or else
   a value's, or one of argument-nodes; failing all, in the callee's terms,
   with the ranges of the arguments. A call it does not follow otherwise is
   a value Z3 does not know (nex.smt/unknown-value), in a fact as in the
   clause read the type checker's way, as goal-calls allows. nil when it
   cannot be translated."
  [{:keys [in-caller-terms known position arguments argument-nodes condition arguments-since]} ctx]
  (let [kept (known-values ctx known (or position 0) false)
        fact-calls (with-texts (apply merge (keep #(:kinds (get known %)) (keys kept))))
        calls (with-texts (goal-calls ctx (:kinds in-caller-terms) arguments-since position))
        returned (into #{} (mapcat evaluated-calls) (keys kept))
        in-caller (fn [goal calls]
                    (when (and in-caller-terms goal)
                      (smt/query {:ranges (or (:fact-ranges in-caller-terms) (:ranges in-caller-terms))
                                  :goal goal
                                  :facts kept
                                  :known kept
                                  :calls calls
                                  :fact-calls fact-calls
                                  :returned returned})))]
    (or (in-caller (:condition in-caller-terms) calls)
        (in-caller (:with-arguments in-caller-terms) calls)
        ;; a parameter of any type whose argument is a constant or a
        ;; name has it, beside the values' own
        (in-caller (with-arguments condition (merge (update-vals argument-nodes (fn [n] {:node n}))
                                                    arguments))
                   nil)
        (smt/query {:ranges (update-vals arguments :range) :goal condition}))))

(defn- asked-of-z3?
  "Whether Z3 may prove RESULT: unknown, and not because the declared
   class's precondition never holds."
  [{:keys [result reason]}]
  (and (= :unknown result) (not= :only-an-override (:why reason))))

(defn prove-with-z3
  "RESULTS (prove's) with those left unknown asked of Z3 at Z3-PATH: one Z3
   proves is :proved, with {:why :z3}; for one it does not, the values it
   found that break it, if any, are kept: as :values, all of them, and as
   :model, those of the names the clause reads. RESULTS unchanged when there
   is no Z3, or it cannot be run."
  [results ctx z3-path]
  (let [asked (when z3-path
                (keep-indexed (fn [i r]
                              (when (asked-of-z3? r)
                                (when-let [q (z3-query r ctx)] [i q])))
                            results))
        answers (when (and z3-path (seq asked)) (z3/check z3-path (map second asked)))]
    (if (nil? answers)
      results
      (reduce (fn [results [[i q] {:keys [status model]}]]
                (case status
                  :unsat (update results i assoc :result :proved :reason {:why :z3})
                  :sat (cond-> results
                         (seq model) (update i assoc :model (select-keys model (:shown q)) :values model
                                             :query q))
                  results))
              (vec results)
              (map vector asked answers)))))

(def ^:private small
  "How far from 0 an Integer is first looked for, for a run: a loop given
   a value much larger may not end in the time a run has."
  1000)

(defn- with-small-values
  "Query Q (nex.smt/query, nex.prove/query) with each Integer among NAMES
   kept to -small..small, each String to a few characters, and what Q's
   :small says (an array's length and elements) holding."
  [q names]
  (let [of-sort (fn [sort] (filter #(str/includes? (:script q) (str "(declare-const " (smt/symbol-for %) " " sort ")"))
                                   names))]
    (update q :script str "\n; small values first\n"
            (str/join "\n" (concat
                            (for [n (of-sort "Int")]
                              (str "(assert (<= (- " small ") " (smt/symbol-for n) " " small "))"))
                            (for [n (of-sort "String")]
                              (str "(assert (<= (str.len " (smt/symbol-for n) ") 8))"))
                            (for [f (:small q)] (str "(assert " f ")")))))))

(defn- smaller-values
  "For each of ASKED, [key query names], the values Z3 at Z3-PATH finds
   break the query with NAMES kept small: {key model}, without those it
   finds none for."
  [z3-path asked]
  (let [answers (when (and z3-path (seq asked))
                  (z3/check z3-path (map (fn [[_ q names]] (with-small-values q names)) asked)))]
    (into {} (keep (fn [[[k] {:keys [status model]}]]
                     (when (and (= :sat status) (seq model)) [k model])))
          (map vector asked answers))))

(defn confirm-calls
  "RESULTS with each that Z3 found values for, in a free function of the
   program, checked by running that function with them (nex.confirm), when
   RUNNER (nex.confirm/runner) is given: failed when the run breaks the
   clause at this call, else unknown still. Either way the run is kept as
   :run (nex.confirm/summary)."
  [results runner z3-path]
  (if-not runner
    results
    (let [run? (fn [{:keys [result values caller]}]
                 (and (= :unknown result) (seq values) (= :function (first caller))))
          small (smaller-values z3-path (keep-indexed (fn [i r] (when (run? r) [i (:query r) (:names (:query r))]))
                                                      results))]
      (vec (map-indexed
            (fn [i {:keys [caller query] :as r}]
              (if (run? r)
                (let [values (get small i (:values r))
                      r (cond-> r (contains? small i) (assoc :values values
                                                             :model (select-keys values (:shown query))))
                      run (confirm/run-function runner (second caller) values)
                      broke? (and (not (:skipped run)) (confirm/breaks-call? r run))]
                  (cond-> (assoc r :run (confirm/summary run broke?))
                    broke? (assoc :result :failed)))
                r))
            results)))))

(def ^:private severity {:proved 0 :unknown 1 :failed 2})

;; ---------------------------------------------------------------------------
;; Routines

(defn- runnable?
  "Whether the routine R can be run with values Z3 finds: a free function
   whose parameters are values, not objects. Not a lemma: a run never runs
   one (nex.lemmas)."
  [r]
  (and (= :function (:kind r))
       (not (:lemma? r))
       ;; nothing can be made of a type parameter's sort
       (not-any? prove/generic? (cons (:result r) (map :kind (:params r))))
       (not-any? #(and (vector? (:kind %)) (= :ref (first (:kind %)))) (:params r))))

(defn- confirm-obligation
  "Obligation O of the routine R, which Z3 found the values MODEL break,
   checked by running R with them when it is a free function and RUNNER
   (nex.confirm/runner) is given: failed when the run breaks O, else
   unknown still, with the run as :run in its reason."
  [o r model runner]
  (if (and runner (runnable? r) (not (:ghost? o)) (not= :call-require (:kind o)))
    (let [run (confirm/run-function runner (:name r) model)
          broke? (and (not (:skipped run)) (confirm/breaks? o run))]
      (cond-> (assoc-in o [:reason :run] (confirm/summary run broke?))
        broke? (assoc :result :failed)))
    o))

(defn prove-options
  "What nex.prove/obligations needs to know of what may change, from CTX
   (context): which calls may change something, and whether anything may
   change at any time. With no CTX, or no effects in it, every call may."
  [ctx]
  (if-not (:effects ctx)
    {}
    (let [{:keys [described]} ctx
          {:keys [changes notes]} ctx]
      {:pure? (:pure? ctx)
       :chaotic? (boolean (:spawn? ctx))
       ;; what the type checker found a call or `create` does itself
       :effect-of (fn [node] (when described (.get ^java.util.IdentityHashMap described node)))
       :implicit? (boolean (:implicit ctx))
       :changes? (if (:implicit ctx)
                   (constantly true)
                   (fn [node]
                     (let [effect (when described (.get ^java.util.IdentityHashMap described node))]
                       (or (nil? effect) (some? (effect-reason effect :changes changes notes))))))})))

(defn- ask-z3
  "PROOFS (nex.prove/obligations, each with its :routine), each obligation
   asked of Z3 at Z3-PATH, and with RUNNER, a function run with the values
   Z3 found (confirm-obligation)."
  [proofs z3-path runner]
  (let [asked (vec (for [[i p] (map-indexed vector proofs)
                         [j o] (map-indexed vector (:obligations p))]
                     [[i j] (prove/query p o)]))
        answers (z3/check z3-path (map second asked))
        by-place (into {} (map (fn [[place _] a] [place a]) asked (or answers (repeat nil))))
        ;; Values a run of a function can finish with, where there are.
        small (when runner
                (smaller-values z3-path
                                (for [[[i j :as place] q] asked
                                      :let [r (:routine (get proofs i))]
                                      :when (and (runnable? r)
                                                 (not= :call-require (:kind (get-in proofs [i :obligations j])))
                                                 (= :sat (:status (get by-place place))))]
                                  [place q (map :name (:params r))])))]
    (vec (for [[i p] (map-indexed vector proofs)]
           (update p :obligations
                   (fn [os]
                     (vec (for [[j o] (map-indexed vector os)
                                :let [{:keys [status model crashed?]} (get by-place [i j])
                                      model (get small [i j] model)]]
                            (cond
                              (= :unsat status) (assoc o :result :proved)
                              (= :sat status) (confirm-obligation
                                               (assoc o :result :unknown :reason {:why :z3 :model model})
                                               (:routine p) model runner)
                              :else (assoc o :result :unknown
                                           :reason {:why (if crashed? :crashed :undecided)}))))))))))

(def ^:private value-kinds #{:int :bool :str :char :real})

(defn- value-array?
  "Whether KIND is an array of values."
  [kind]
  (and (vector? kind) (= :array (first kind)) (contains? value-kinds (second kind))))

(def ^:private definition-passes
  "How many times routines are proved again with the definitions the
   last proofs allow: a function may be proved, and so used as a
   definition, only with another's definition."
  4)

(defn routine-key [r] [(:kind r) (:class r) (:name r)])

(defn- called-functions
  "The names of the free functions of CONTRACTS that routine R calls, in
   its body or its contract."
  [r contracts]
  (set (for [n (tree-seq coll? seq [(:require r) (:body r) (:ensure r)])
             :when (and (map? n) (= :call (:type n)) (nil? (:target n))
                        (contains? contracts (:method n)))]
         (:method n))))

(defn- reaching
  "{name names}: the free functions each free function reaches by its
   calls, from CALLS, {name names called}."
  [calls]
  (into {} (for [n (keys calls)]
             [n (loop [todo (vec (get calls n)) seen #{}]
                  (if-let [[m & more] (seq todo)]
                    (if (seen m) (recur (vec more) seen) (recur (into (vec more) (get calls m)) (conj seen m)))
                    seen))])))

(defn- lemma-failures
  "{name reason}: each lemma of LEMMAS that is not proved, and why
   (docs/proposals/static-contracts.md, Lemmas). What it ensures is assumed
   where it is called, but a run never runs it: so it must end, raise
   nothing and change nothing, as well as have every obligation proved;
   and a lemma whose proof assumes one that is not proved is not proved
   either, but within its own cycle of calls, which is induction. BY-KEY
   gives each routine's proof, PURE? which functions are pure, REACHES the
   free functions each reaches by its calls, and OWN-OF a routine's cycle
   of calls."
  [lemmas by-key pure? reaches own-of]
  (let [own (into {} (for [r lemmas
                           :let [p (get by-key (routine-key r))
                                 n (:name r)
                                 why (cond
                                       (nil? p) "nex verify does not prove it"
                                       (not (and pure? (pure? n))) "it is not pure"
                                       (seq (:unfollowed p)) "nex verify does not follow all of its body"
                                       (some #(not (:ends? %)) (:loops p)) "a loop in it has no variant"
                                       (and (contains? (get reaches n) n) (not (:cycle r)))
                                       "it calls itself, and has no variant"
                                       (:changes? p) "it may change something"
                                       (not-every? #(= :proved (:result %)) (:obligations p))
                                       "not every obligation in it is proved")]
                           :when why]
                       [n why]))]
    (loop [failing own]
      (let [more (into {} (for [r lemmas
                                :let [n (:name r)]
                                :when (not (contains? failing n))
                                :let [bad (first (sort (filter failing (remove (own-of r) (:lemmas-used (get by-key (routine-key r)))))))]
                                :when bad]
                            [n (str "it assumes the lemma `" bad "`, which is not proved")]))]
        (if (seq more) (recur (merge failing more)) failing)))))

(defn- ghost-failure
  "Why the ghost code of the routine proved as P is not proved, or nil
   (docs/proposals/static-contracts.md, Ghost code). A run never runs it,
   so what it gives a proof is checked by no run: it must end, raise
   nothing and change nothing, and every obligation in it must be proved."
  [p]
  (let [line #(or (:dbg/line (:node %)) 0)]
    (cond
      (seq (:ghost-changes p))
      (str "the ghost code at line " (first (sort (:ghost-changes p))) " may change something")
      (some #(and (:ghost? %) (not (:ends? %))) (:loops p))
      (str "the ghost loop at line " (line (first (filter #(and (:ghost? %) (not (:ends? %))) (:loops p))))
           " has no variant")
      (some #(and (:ghost? %) (not= :proved (:result %))) (:obligations p))
      (str "not every obligation in it is proved, as at line "
           (or (:line (first (filter #(and (:ghost? %) (not= :proved (:result %))) (:obligations p)))) 0)))))

(defn- not-a-definition
  "Why the function R, proved as PROOF, cannot be used as a definition,
   by the conditions nex.prove/definition-of does not check; nil when it
   meets them. PURE? says which functions are pure; UNPROVED, which lemmas
   are not proved (lemma-failures)."
  [r proof pure? unproved]
  (cond
    (some prove/generic? (cons (:result r) (map :kind (:params r))))
    "it is generic: a call of it is followed with the types its arguments give, where it can be"
    (not (and (value-kinds (:result r))
              (every? #(or (value-kinds (:kind %)) (value-array? (:kind %))) (:params r))))
    "a parameter or its result is not an Integer, a Boolean, a Char or a String, or a parameter an array of them"
    (not (and pure? (pure? (:name r)))) "it is not pure"
    (some #(and (map? %) (= :loop (:type %))) (tree-seq coll? seq (:body r))) "it has a loop"
    (not (prove/in-scope? r)) "nex verify does not prove it"
    (not-every? #(= :proved (:result %)) (:obligations proof)) "not every obligation in it is proved"
    (seq (:unfollowed proof)) "nex verify does not follow all of its body"
    (ghost-failure proof) (str "it relies on ghost code that is not proved: " (ghost-failure proof))
    (some unproved (:lemmas-used proof))
    (str "it assumes the lemma `" (first (sort (filter unproved (:lemmas-used proof))))
         "`, which is not proved")))

(defn- ask-unreached
  "PROOFS, proved, each with :unreached: :never-called when nothing meets
   what is known where the routine starts, its precondition first of all,
   else :never-ends when nothing gets to the end of its body, else nil. Z3
   says so only when it shows there is no such state: not knowing is no
   gap. A postcondition it found values against was asked where the body
   ends, so those get there, and that proof is not asked about."
  [proofs z3-path]
  (let [proofs (vec proofs)
        ends-seen? (fn [p] (some #(and (= :ensure (:kind %)) (= :z3 (:why (:reason %)))) (:obligations p)))
        ask (fn [k is]
              (let [is (vec is)
                    answers (z3/check z3-path (mapv #(prove/query (get proofs %) (get-in proofs [% k])) is))]
                (zipmap is (map :status (or answers (repeat nil))))))
        ends (ask :ends (keep-indexed (fn [i p] (when (and (:ends p) (not (ends-seen? p))) i)) proofs))
        ;; where one can start, and nothing shows it can end
        starts (ask :starts (for [[i status] (sort-by key ends) :when (not= :sat status)] i))]
    (vec (map-indexed (fn [i p]
                        (assoc p :unreached (cond (= :unsat (get starts i)) :never-called
                                                  (= :unsat (get ends i)) :never-ends)))
                      proofs))))

(defn- without-call-requires
  "PROOF (ask-z3's) with the obligations that ask whether a call meets its
   callee's precondition (nex.prove/ask-precondition!) apart, as
   :call-requires: they settle calls, and are none of the routine's own."
  [proof]
  (let [{asked true own false} (group-by #(= :call-require (:kind %)) (:obligations proof))]
    (assoc proof :obligations (vec own) :call-requires (vec asked))))

(defn- caller-of
  "The routine R as a call site names its :caller."
  [{:keys [kind class name]}]
  (if (= :function kind) [:function name] [kind class name]))

(defn- settled-calls
  "Of PROOFS (prove-routines'), the clauses of calls they show hold: a set of
   [caller node condition]. Each place a routine's proof reaches the call
   asks it, so all of them must be proved. One resting on ghost code or a
   lemma that is not itself proved, which no run checks, shows nothing."
  [proofs]
  (into #{}
        (for [{:keys [routine call-requires ghost-unproved lemma-notes lemma-unproved]} proofs
              :when (and (:entry? routine) (not ghost-unproved) (empty? lemma-notes) (not lemma-unproved))
              [[node clause] asked] (group-by (juxt :node :clause) call-requires)
              :when (every? #(= :proved (:result %)) asked)]
          [(caller-of routine) node clause])))

(defn prove-routines
  "Each routine of ROUTINES (nex.typechecker/record-routine!) that
   nex.prove can prove, with its obligations proved by Z3 at Z3-PATH:
   [{:routine r :obligations [o ...] :unfollowed [...]}], each obligation
   with :result :proved or :unknown, and for one not proved a :reason:
   {:why :z3 :model m} when Z3 found values that break it, {:why :undecided}
   when it could not tell, {:why :crashed} when it crashed on it
   twice. With RUNNER (nex.confirm/runner), a function is run with the values
   Z3 found, and an obligation the run breaks is :failed
   (confirm-obligation). CTX (context) says what calls may change.

   A function that meets the conditions of docs/proposals/static-contracts.md
   (Functions as definitions) once proved is then used as a definition, and
   the routines that may use it are proved again; each proof has
   :defs-used, and :definition-notes, which says why a function it calls
   is not used so. Without Z3, nil. A CTX with :only, a set of routine-keys,
   proves those routines, and the functions whose definitions their proofs
   may use. With :unsettled, a set of [node condition], the clauses of calls
   (unsettled-clauses) to ask of the routines they are in, those found to
   hold are the result's metadata, :settled (settled-calls)."
  ([routines z3-path] (prove-routines routines z3-path nil nil))
  ([routines z3-path runner] (prove-routines routines z3-path runner nil))
  ([routines z3-path runner ctx]
  (when z3-path
    (let [contracts (into {} (keep (fn [r] (when (= :function (:kind r)) [(:name r) r]))) routines)
          opts (assoc (prove-options ctx)
                      :unsettled (:unsettled ctx)
                      ;; the routines of the program's classes, by kind, class and name
                      :routines (reduce (fn [m r]
                                          (if (#{:method :constructor} (:kind r))
                                            (assoc-in m [(:kind r) (:class r) (:name r)] r)
                                            m))
                                        {} routines)
                      :by-name (group-by :name routines))
          ;; what each routine may change, worked out once for the file
          ;; the `fn` literals, whose calls a call of a function value may make
          opts (assoc opts :closures (:closures ctx))
          opts (assoc opts :summaries (prove/summaries (into (vec routines) (:closures opts))
                                                       (assoc opts :classes (or (:classes (first routines)) {}))))
          ;; where Nex checks invariants: which routines are called how
          opts (assoc opts :call-names (prove/call-names routines (or (:classes (first routines)) {})))
          ;; each cycle of calls with variants, its routines
          cycles (group-by :cycle (filter :cycle routines))
          own-of (fn [r] (if-let [c (:cycle r)] (set (map :name (get cycles c))) #{(:name r)}))
          reaches (reaching (into {} (for [[n r] contracts] [n (called-functions r contracts)])))
          reaches-of (fn [r] (let [direct (called-functions r contracts)]
                               (into direct (mapcat reaches direct))))
          wanted? (if-let [only (:only ctx)]
                    (let [reached (into #{} (mapcat reaches-of) (filter #(contains? only (routine-key %)) routines))]
                      (fn [r] (or (contains? only (routine-key r))
                                  (and (= :function (:kind r)) (contains? reached (:name r))))))
                    (constantly true))
          prove-some (fn [rs defs]
                       (mapv without-call-requires (ask-z3 (vec (for [r rs :when (and (prove/in-scope? r) (wanted? r))]
                                      (assoc (prove/obligations r contracts (assoc opts :definitions defs :own (own-of r)))
                                             :routine r)))
                               z3-path runner)))
          pure? (:pure? opts)]
      (loop [proofs (prove-some routines {}) defs {} why {} pass 1]
        (let [by-key (into {} (map (fn [p] [(routine-key (:routine p)) p]) proofs))
              lemmas (filter :lemma? (vals contracts))
              unproved (lemma-failures lemmas by-key pure? reaches own-of)
              candidates (for [[n r] contracts :when (not (contains? defs n))] r)
              reasons (into {} (for [r candidates
                                     :let [w (not-a-definition r (get by-key (routine-key r)) pure? unproved)]
                                     :when w]
                                 [(:name r) w]))
              ;; a cycle of calls is used as definitions only as a whole
              groups (distinct (for [r candidates :when (not (contains? reasons (:name r)))] (own-of r)))
              made (for [g groups
                         :let [members (map #(get (:by-name opts) %) g)
                               rs (map #(first (filter (fn [r] (= :function (:kind r))) %)) members)
                               odd (or (some nil? rs) (some #(> (count %) 1) members)
                                       (some #(contains? reasons %) g))]]
                     (if odd
                       {:group g :not "a routine in its cycle of calls cannot be used as a definition"}
                       (let [;; the calls of its own cycle are terms only where
                             ;; its variant shows the recursion ends: else a
                             ;; definition could say f(x) = not f(x)
                             shapes (if (every? :cycle rs)
                                      (into {} (map (fn [r] [(:name r) {:result (:result r)}]) rs))
                                      {})
                             ds (map #(prove/definition-of % contracts opts defs shapes) rs)]
                         (if-let [bad (first (filter :not ds))]
                           {:group g :not (:not bad)}
                           {:group g :defs ds}))))
              new-defs (into {} (for [{:keys [group defs]} made :when defs, d defs]
                                  [(:name d) (assoc d :group group :order pass)]))
              why (merge why reasons
                         (into {} (for [{:keys [group not]} made :when not, n group] [n not]))
                         (into {} (for [n (keys new-defs)] [n nil])))
              defs (merge defs new-defs)
              again (when (and (seq new-defs) (< pass definition-passes))
                      (filter (fn [r] (seq (remove (own-of r) (filter new-defs (reaches-of r)))))
                              routines))]
          (if (seq again)
            (let [redone (into {} (map (fn [p] [(routine-key (:routine p)) p]) (prove-some again defs)))]
              (recur (mapv #(get redone (routine-key (:routine %)) %) proofs) defs why (inc pass)))
            (let [noted
                  (for [p (ask-unreached proofs z3-path)]
                   (assoc p :definition-notes
                          (vec (for [n (sort (:called p))
                                     :when (and (not ((own-of (:routine p)) n))
                                                (:result (get contracts n))
                                                (not (contains? (:defs-used p) n))
                                                (get why n))]
                                 [n (get why n)]))
                          ;; the lemmas it assumes that are not proved, and,
                          ;; for a lemma, why it is not
                          :lemma-notes
                          (vec (for [n (sort (:lemmas-used p))
                                     :when (and (not ((own-of (:routine p)) n)) (get unproved n))]
                                 [n (get unproved n)]))
                          :lemma-unproved (when (:lemma? (:routine p))
                                            (get unproved (:name (:routine p))))
                          ;; a lemma's ghost code is part of its own proof
                          :ghost-unproved (when-not (:lemma? (:routine p)) (ghost-failure p))))]
              (with-meta
                (vec (for [p noted
                           :when (or (seq (:obligations p)) (seq (:unfollowed p)) (seq (:loops p)) (:unreached p))]
                       (dissoc p :call-requires)))
                {:settled (settled-calls noted)})))))))))

(defn- site-key [o] [(:line o) (:column o) (:callee o)])

(defn results
  "The proved OBLIGATIONS, one for each clause of each call. The type
   checker may check one call more than once (a `fn` literal's body, for
   one): a clause is then only as good as its worst result. CTX is
   context's; Z3-PATH, the Z3 to ask what the ranges leave unknown, or nil;
   RUNNER, to run what Z3 finds (confirm-calls), or nil."
  ([obligations ctx] (results obligations ctx nil))
  ([obligations ctx z3-path] (results obligations ctx z3-path nil))
  ([obligations ctx z3-path runner]
  (->> (confirm-calls (prove-with-z3 (mapv #(prove % ctx) obligations) ctx z3-path) runner z3-path)
       (group-by (juxt site-key :clause))
       vals
       (map #(apply max-key (comp severity :result) (reverse %)))
       (sort-by (juxt :line :column :clause))
       vec)))

(defn- as-call
  "CLAUSES, the results of one call's, as a call: with the worst of them."
  [clauses]
  {:result (:result (apply max-key (comp severity :result) (reverse clauses)))
   :clauses (vec clauses)})

(defn calls
  "RESULTS grouped by call, in the order of the file: {:result r :clauses
   results}, R being the worst result of its clauses."
  [results]
  (->> results
       (partition-by site-key)
       (mapv as-call)))

;; ---------------------------------------------------------------------------
;; The report

(defn source
  [node]
  (when node
    (try (refs/written-names (fmt/format-expression node)) (catch Exception _ nil))))

(defn- say
  "Print TEXT, a line of the report that may name a variable."
  [text]
  (println (refs/written-names text)))

(defn- call-text
  [{:keys [node callee]}]
  (let [text (or (source node) (str callee "(...)"))]
    (if (> (count text) 40)
      (str (subs text 0 37) "...")
      text)))

(defn- clause-text
  [{:keys [label condition written]}]
  (let [text (or (source (or written condition)) "...")]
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

(defn- value-text [v]
  (cond
    (string? v) (pr-str v)
    (vector? v) (str "[" (str/join ", " (map value-text v)) "]")
    :else (str v)))

(defn with-arrays
  "MODEL with each array parameter's length and elements (nex.prove/query)
   made one value, a vector, when it is short enough to show; array
   parameters that are one array, one entry, named `xs and ys`."
  [model]
  (let [lengths (keep (fn [[n v]] (when-let [[_ p] (re-matches #"(.+)#length" n)] [p v])) model)
        groups (vals (group-by #(get model (first %)) (sort-by first lengths)))]
    (reduce (fn [m group]
              (let [[p len] (first group)
                    parts (for [[q _] group
                                part (concat [q (prove/array-value-name q nil)]
                                             (map #(prove/array-value-name q %) (range prove/shown-elements)))]
                            part)
                    m (apply dissoc m parts)
                    names (str/join " and " (map first group))]
                (if (and (integer? len) (<= 0 len prove/shown-elements))
                  (assoc m names (mapv #(get model (prove/array-value-name p %)) (range len)))
                  (assoc m (str names " length") len))))
            model groups)))

(defn- model-text
  "Values Z3 found, MODEL, in words: `low is 5, high is 3`, `xs and ys
   are one array, [1]`."
  [model]
  (str/join ", " (for [[n v] (sort-by key (with-arrays model))
                       ;; of objects, only that one is nil, or two are the same
                       :when (not (and (or (str/ends-with? n " = nil") (str/includes? n " == "))
                                       (not= true v)))]
                   (cond
                     (str/ends-with? n " = nil") (str (subs n 0 (- (count n) 6)) " is nil")
                     (str/includes? n " == ") (str (str/replace n " == " " and ") " are the same object")
                     (str/includes? n " and ") (str n " are one array, " (value-text v))
                     (str/ends-with? n " length") (str (subs n 0 (- (count n) 7)) " has "
                                                       v " elements")
                     :else (str n " is " (value-text v))))))

(defn- run-text
  "What RUN (nex.confirm/summary), a run with the values Z3 found, did, as
   the end of a reason that names those values: nil when it was not run.
   A run that breaks the obligation is said on its own (failed-text)."
  [run]
  (case (:result run)
    :ok (str ", but " (:text run) " does not break it")
    :other (str "; " (:text run) " stops first on another failure: " (:message run))
    :invalid (str "; " (:text run) " does not meet its own precondition")
    :hang (str "; " (:text run) " did not finish within "
               (quot confirm/timeout-ms 1000) " seconds")
    :skipped (str "; " (:why run))
    nil))

(defn- failed-text
  "The reason for an obligation that RUN (nex.confirm/summary) broke."
  [run]
  (str (:text run) " breaks it"))

(defn reason-text
  "Why RESULT, an obligation not proved, or proved without being reached
   or by Z3, is so, in words."
  [{:keys [reason arguments condition params model run]}]
  (let [read (filter #(contains? arguments %) (sc/names-read condition))
        values (str/join "; " (map #(describe-argument % (get arguments %)) read))
        ;; The values Z3 found that break it, and what a run with them did.
        found (when (seq model)
                (str "; Z3 finds it fails when " (model-text model)
                     (if (= :failed (:result run))
                       (str ", and " (failed-text run))
                       (run-text run))))
        base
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
      ;; Z3 found values, so it followed the condition: the part ranges
      ;; could not is no reason
      :unsupported (if (seq model)
                     (if (seq read) values "the values here are not enough to decide it")
                     (describe-part (:part reason) params))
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
      :z3 "proved by Z3"
      nil)]
    (when base (str base found))))

(defn- plural [n word] (str n " " word (when (not= 1 n) "s")))

(defn- phase-text
  "When an invariant's own operation is checked, from PHASE."
  [phase]
  (case phase
    :invariant-entry ", when the loop starts"
    :invariant-kept ", after each pass"
    ""))

(declare obligation-text*)

(defn obligation-text
  "What obligation O of a routine asks, in words, and the class whose
   postcondition it is of when the routine inherits that."
  [o]
  (str (obligation-text* o) (when (:from o) (str " (inherited from " (:from o) ")"))))

(defn- obligation-text*
  [{:keys [kind node label phase] :as o}]
  (let [text (or (source node) "...")]
    (case kind
      :ensure (if label (str label ": " text) (str "ensure " text))
      :assert (if label (str "assert " label ": " text) (str "assert " text))
      :invariant-entry (str (if label (str label ": ") "invariant ") text ", when the loop starts")
      :invariant-kept (str (if label (str label ": ") "invariant ") text ", after each pass")
      :class-invariant (str (if label (str "invariant " label ": ") "invariant ") text ", where it ends")
      :call-invariant (str (if label (str "invariant " label ": ") "invariant ") (or (source (:clause o)) "...")
                           ", before `" text "`")
      :variant-bound (str "variant `" text "` is not negative")
      :variant-decreases (str "each pass makes variant `" text "` smaller")
      :recursion (str "the recursion ends: `" text "` makes the variant of " (:called o)
                      " smaller, and not below 0")
      :overflow (if (:limit? o)
                  (str "`" text "` has at most " rt/exact-power-bits " bits" (phase-text phase))
                  (str "`" text "` fits in an Integer" (phase-text phase)))
      :power (str "`" text "` has an exponent that is not negative" (phase-text phase))
      :conversion (str "`" text "` has an Integer value: not NaN, not infinite, and in range"
                       (phase-text phase))
      :division (str "`" text "` divides by a number other than 0"
                     (when (and (= "/" (:operator node)) (not (:exact? o))) ", and is not MIN / -1")
                     (phase-text phase))
      :index (str "`" text "` is within the " (if (= :array (:in o)) "array" "string")
                  (phase-text phase))
      :key (str "`" text "` gets a key the map holds" (phase-text phase))
      (:lemma-require :callee-require)
      (str "`" text "` meets the precondition of " (:called o) ", "
           (when label (str label ": ")) (or (:clause-text o) (source (:clause o)) "..."))
      :match (str "a clause of `match " (or (source (:expr node)) "...") "` is taken: it has no `else`")
      :returns (str "`" text "` returns: a lemma must raise nothing")
      :raises (str (if (= :raise (:type node)) "this `raise`" (str "`" text "`"))
                   " is not reached: a lemma must raise nothing")
      text)))

(defn line-of [node] (or (:dbg/line node) 0))

(defn- held-by
  "What the heap variable NAME says what they hold of: arrays, or maps and
   sets."
  [name]
  (if (and (string? name) (re-find #"^#(keys|vals|size):" name)) "maps and sets" "arrays"))

(defn origin-text
  "Where a value nothing is known of came from (nex.prove/fresh!), in
   words."
  [{:keys [opaque unfollowed call element changed captured] :as origin}]
  (cond
    (:replaced? origin) (str "what " call " returns, where a class takes its " call
                             " from another parent, which need not keep this one's postcondition")
    call (str "what " call " returns, beyond what its postcondition says")
    captured (str "`" captured "`, which a `fn` written here assigns, and so may change whenever it is called")
    (and changed (prove/field-name (:name origin)) (:one? origin))
    (str "the field `" (prove/field-name (:name origin)) "` of the object that `"
         (or (source changed) "...") "` may change")
    (and changed (prove/field-name (:name origin)))
    (str "the field `" (prove/field-name (:name origin)) "` of every object after `"
         (or (source changed) "...") "`, which may change it")
    changed (str "what the " (held-by (:name origin)) " hold after `" (or (source changed) "...") "`, which may change them")
    (prove/field-name (:name origin)) (str "the field `" (prove/field-name (:name origin))
                                           "` of every object after some passes of the loop at line "
                                           (line-of (:loop origin)))
    (prove/heap-name? (:name origin)) (str "what the " (held-by (:name origin)) " hold after some passes of the loop at line "
                                           (line-of (:loop origin)))
    element (str "`" element "`, an element of what the loop goes over")
    (:loop origin) (str "`" (:name origin) "` after some passes of the loop at line "
                        (line-of (:loop origin)))
    unfollowed (str "what the " (if (= :loop (:type unfollowed)) "loop" "statement")
                    " at line " (or (:dbg/line unfollowed) 0) " does")
    :else (str "`" (or (source opaque) "...") "`")))

(defn loop-model
  "The values Z3 found, in MODEL, for a loop's variables, LOOP-VALUES
   (nex.prove): [[at {name value}] ...], AT being :pass, where a pass
   starts, or :after, after the loop."
  [model loop-values]
  (for [at [:pass :after]
        :let [vs (into {} (for [[sym {:keys [name] :as lv}] loop-values
                                :let [shown (if (= "__repeat_i__" name)
                                              "the count of passes"
                                              (when-not (str/starts-with? name "__") name))]
                                :when (and shown (= at (:at lv)) (contains? model sym))]
                            [shown (get model sym)]))]
        :when (seq vs)]
    [at vs]))

(defn- loop-model-text
  "loop-model in words: `; where a pass starts, i is 2 and result is 7`."
  [model loop-values]
  (str/join (for [[at vs] (loop-model model loop-values)]
              (str "; " (case at :pass "where a pass starts" :after "after the loop")
                   ", " (model-text vs)))))

(defn obligation-reason
  "Why obligation O of a routine is not proved, in words. When it depends
   on a value nothing is known of, that is the reason, not the values Z3
   found."
  [{:keys [reason origins loop-values ghost?]}]
  (let [;; A value a loop with an invariant leaves is what the invariant
        ;; allows: Z3's values may be ones no pass reaches.
        {loops true others false} (group-by #(boolean (and (:loop %) (:invariant? %))) origins)
        no-invariant (first (filter :loop others))
        depends (cond
                  no-invariant
                  (str "it depends on " (origin-text no-invariant)
                       ", which has no invariant: add one that says what each pass keeps true")
                  (seq others)
                  (str "it depends on " (str/join " and " (map origin-text (take 2 others)))
                       (when (some #(or (:opaque %) (:unfollowed %) (:element %)) (take 2 others))
                         ", which nex verify does not follow yet")))
        caution (when-let [l (first loops)]
                  (str ", unless the invariant of the loop at line " (line-of (:loop l))
                       " says too little"))]
    (case (:why reason)
      :z3 (let [run (:run reason)
                model (:model reason)
                params (apply dissoc model (keys loop-values))
                found (if (seq model)
                        (str "Z3 finds it fails when "
                             (if (seq params) (model-text params) "")
                             (cond-> (loop-model-text model loop-values)
                               (empty? params) (subs 2)))
                        "Z3 finds it may fail")]
            (cond
              (= :failed (:result run)) (failed-text run)
              depends depends
              ;; a run never runs ghost code (confirm-obligation)
              ghost? (str found ": it is ghost code, which no run runs to confirm it")
              ;; A run with these values that does not break it: what Z3
              ;; found is a state no pass reaches.
              (and (= :ok (:result run)) (seq loops))
              (str found (run-text run) ": the invariant of the loop at line "
                   (line-of (:loop (first loops))) " may say too little")
              (= :ok (:result run)) (str found (run-text run))
              :else (str found caution (run-text run))))
      :undecided (str "Z3 could not decide it within its limit"
                      (when depends (str "; " depends)))
      :crashed (str "Z3 crashed on it, twice, and gave no answer"
                    (when depends (str "; " depends)))
      nil)))

(defn- loop-kind
  "What the loop NODE was written as: :from, :repeat or :across."
  [{:keys [init]}]
  (cond
    (some #(= "__repeat_i__" (:name %)) init) :repeat
    (some :synthetic init) :across
    :else :from))

(defn- loop-remarks
  "What the report says of the loops of a routine's proof P, as routine-gaps
   gives a gap: a loop with no invariant, so nothing but its `until` is known
   after it of what it assigns, and a `from` loop with no variant, so
   nothing shows it ends. Only the second is a gap: what is proved with
   less known is still proved."
  [p]
  (vec (for [{:keys [node names invariant? variant?]} (:loops p)
             [kind text] [(when (and (not invariant?) (seq names))
                            [:no-invariant
                             (str "this loop has no invariant, so after it nothing is"
                                  " known of " (str/join ", " names) " but that `until` holds")])
                          (when (and (not variant?) (= :from (loop-kind node)))
                            [:no-variant "this loop has no variant, so nothing shows it ends"])]
             :when kind]
         {:kind kind :line (line-of node) :text text})))

(defn loop-notes
  "The notes on the loops of a routine's proof P, in words (loop-remarks)."
  [p]
  (mapv #(str "line " (:line %) ": " (:text %)) (loop-remarks p)))

(defn- unfollowed-text
  [{:keys [node forgotten]}]
  (str "this " (case (:type node)
                 :loop "loop"
                 :scoped-block "block with a rescue"
                 "statement")
       " is not followed yet, so what it asks is not checked"
       (when (seq forgotten)
         (str ", and nothing is known of " (str/join ", " forgotten) " after it"))))

(defn- unreached-gaps
  "The gap in a routine's proof P when no state gets to its start or to its
   end (ask-unreached): what must hold at the end is then proved of nothing."
  [{:keys [unreached routine]}]
  (case unreached
    :never-called [{:kind :never-called
                    :text (if (seq (:require routine))
                            "its precondition can never hold, so it can never be called, and what is proved of it says nothing"
                            "what it relies on where it starts can never hold, so what is proved of it says nothing")}]
    :never-ends [{:kind :never-ends
                  :text (str "no call of it gets to the end of its body"
                             (when (seq (:ensure routine)) ", so its postcondition is proved of nothing"))}]
    []))

(defn- own-lemmas
  "The lemmas the proof P assumes that are its own routine, or not proved."
  [p]
  (conj (set (map first (:lemma-notes p))) (:name (:routine p))))

(defn- lemma-gaps
  "The gaps lemmas leave in the routine's proof P: that it is a lemma that is
   not proved, and each lemma it assumes that is not."
  [p]
  (cond-> []
    (:lemma-unproved p)
    (conj {:kind :unproved-lemma :text (str "is not proved as a lemma: " (:lemma-unproved p))})
    true (into (for [[n reason] (:lemma-notes p)]
                 {:kind :unproved-lemma
                  :text (str "assumes the lemma `" n "`, which is not proved: " reason)}))))

(defn- other-gaps
  "The gaps the ghost code of a routine's proof P leaves, and the clauses it
   does not check before a call."
  [p]
  (cond-> []
    (:ghost-unproved p)
    (conj {:kind :unproved-ghost
           :text (str "relies on its ghost code, which a run never runs, and which is not proved: "
                      (:ghost-unproved p))})
    true (into (for [[c clauses] (group-by first (:unchecked-clauses p))]
                 {:kind :unchecked-clause
                  :text (str "does not check `" c "`'s "
                             (str/join " and " (map second clauses))
                             " before its calls: nex verify does not follow a part of "
                             (if (= 1 (count clauses)) "it" "them"))}))))

(defn routine-gaps
  "What keeps a routine's proof P from showing all it seems to, even where
   every obligation is proved (docs/proposals/verified-repair.md, Gaps and
   assumptions): [{:kind k :line l :text t}], L being nil when the gap is the
   whole routine's."
  [p]
  (-> (mapv (fn [u] {:kind :not-followed :line (line-of (:node u)) :text (unfollowed-text u)})
            (:unfollowed p))
      (into (filter #(= :no-variant (:kind %))) (loop-remarks p))
      (into (unreached-gaps p))
      (into (lemma-gaps p))
      (into (other-gaps p))))

(defn unchecked-routines
  "Those of ROUTINES (nex.typechecker/record-routine!) that are the file's
   own and that nex.prove cannot prove, so nothing in their body is checked:
   [{:routine r :gap g}], G as routine-gaps gives one."
  [routines]
  (vec (for [{:keys [name params rescue entry?] :as r} routines
             :when (and entry? (not (prove/in-scope? r)) (not (str/starts-with? (str name) "__")))
             :let [unknown (remove :kind params)]]
         {:routine r
          :gap {:kind :not-checked
                :text (str "is not checked against its contract: "
                           (if (seq unknown)
                             (str "nex verify does not follow the type of "
                                  (str/join " and " (map #(str "`" (:name %) "`") unknown)) " yet")
                             (when (seq rescue) "nex verify does not follow a routine with a rescue yet")))}})))

(defn- routine-title [routine]
  (str "  " (:name routine)
       (case (:kind routine)
         :method (str " (" (:class routine) ")")
         :constructor (str " (constructor of " (:class routine) ")")
         nil)
       ", line " (or (:line routine) 0)))

(defn print-unchecked
  "Print the routines nothing in was checked, UNCHECKED (unchecked-routines)."
  [unchecked]
  (doseq [{:keys [routine gap]} (sort-by #(or (:line (:routine %)) 0) unchecked)]
    (println)
    (say (routine-title routine))
    (say (str "    " (:text gap)))))

(defn print-routines
  "Print the report on PROOFS (prove-routines) in the file shown as SHOWN.
   With ALL?, the proved obligations too."
  [shown proofs all?]
  (let [os (mapcat :obligations proofs)
        counts (frequencies (map :result os))
        unfollowed (count (mapcat :unfollowed proofs))]
    (println)
    (println (str shown ": " (plural (count proofs) "routine") ", "
                  (plural (count os) "obligation")))
    (doseq [r [:proved :failed :unknown]
            :let [n (get counts r 0)]
            :when (or (pos? n) (= r :proved))]
      (println (format "  %-8s %d" (name r) n)))
    (when (pos? unfollowed)
      (println (str "  and " (plural unfollowed "statement") " not followed yet")))
    (doseq [{:keys [routine obligations] :as p} (sort-by #(or (:line (:routine %)) 0) proofs)
            :let [shown-os (filter #(or all? (not= :proved (:result %))) obligations)
                  notes (cond-> (into (mapv :text (unreached-gaps p)) (loop-notes p))
                          (seq (:assumed-invariants p))
                          (conj (str "assumes the invariants of "
                                     (str/join " and " (map #(str "`" % "`") (:assumed-invariants p)))
                                     ", as passed in"))
                          (seq (:defs-used p))
                          (conj (str "uses " (str/join " and " (map #(str "`" % "`") (sort (:defs-used p))))
                                     " as " (if (= 1 (count (:defs-used p))) "a definition" "definitions")))
                          true (into (for [[n reason] (:definition-notes p)]
                                       (str "judges calls of `" n "` by its contract only: " reason)))
                          (seq (remove (own-lemmas p) (:lemmas-used p)))
                          (conj (let [ls (sort (remove (own-lemmas p) (:lemmas-used p)))]
                                  (str "uses the " (if (= 1 (count ls)) "lemma " "lemmas ")
                                       (str/join " and " (map #(str "`" % "`") ls)))))
                          true (into (map :text) (lemma-gaps p))
                          true (into (map :text) (other-gaps p)))]
            :when (or (seq shown-os) (seq (loop-remarks p)) (seq (routine-gaps p)))]
      (println)
      (println (routine-title routine))
      (doseq [o shown-os]
        (say (str "    line " (format "%-4d" (or (:line o) (:dbg/line (:node o)) 0)) " "
                  (when (= :failed (:result o)) "FAILED  ") (obligation-text o)))
        (say (str "              " (or (when (not= :proved (:result o)) (:because o))
                                       (obligation-reason o) "proved by Z3"))))
      (doseq [u (:unfollowed p)]
        (say (str "    line " (line-of (:node u)) ": " (unfollowed-text u))))
      (doseq [n notes]
        (say (str "    " n))))))

(defn- z3-note
  "A line on Z3 for the report, or nil: Z3-STATUS is :off, :missing or
   :failed when Z3 was not asked."
  [z3-status]
  (case z3-status
    :missing "Z3 was not found, so only ranges were used. Set NEX_Z3 to its path,\nor put z3 on the PATH, to prove more."
    :failed "Z3 could not be run, so only ranges were used."
    nil))

(defn print-report
  "Print the report on CALLS (calls) in the file shown as SHOWN: the counts,
   then each call not proved, with each clause not proved and why. With
   ALL?, the proved calls too. Z3-STATUS: see z3-note."
  ([shown calls all?] (print-report shown calls all? nil))
  ([shown calls all? z3-status]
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
        (say (str lead (when (= :failed (:result c)) "FAILED  ") (clause-text c)))
        (when (and why (not unreached?))
          (say (str (apply str (repeat 12 " ")) why))))
      (when unreached?
        (println (str (apply str (repeat 12 " ")) "this call is never reached"))))
    (when (pos? (get counts :proved 0))
      (println)
      (println "A proof assumes that the routine making the call was itself called with")
      (println "its precondition met, and that a routine a precondition calls meets its")
      (println "postcondition. Both are checked when the program runs, but not under")
      (println "--skip-contracts."))
    (when-let [note (and (pos? (get counts :unknown 0)) (z3-note z3-status))]
      (println)
      (println note)))))

;; ---------------------------------------------------------------------------
;; The command

(defn verify-call-sites
  "The calls (calls) of CALL-SITES (nex.typechecker/record-call-site!),
   each obligation proved, with PURITY and EFFECTS the type checker's notes
   on free functions and on what may change, Z3-PATH the Z3 to ask, or nil,
   and RUNNER (nex.confirm/runner) to run what Z3 finds, or nil."
  ([call-sites] (verify-call-sites call-sites {} nil nil))
  ([call-sites purity] (verify-call-sites call-sites purity nil nil))
  ([call-sites purity effects] (verify-call-sites call-sites purity effects nil))
  ([call-sites purity effects z3-path] (verify-call-sites call-sites purity effects z3-path nil))
  ([call-sites purity effects z3-path runner]
   (calls (results (obligations call-sites) (context (or purity {}) effects) z3-path runner))))

(defn- unsettled-clauses
  "The clauses of CALLS (calls) left unknown, in a routine, as prove-routines
   takes them: a set of [node condition]. Not a call with no line of its
   own, which cannot be told from another written the same."
  [calls]
  (into #{} (for [{:keys [clauses]} calls
                  {:keys [result caller node written]} clauses
                  :when (and (= :unknown result) caller (:dbg/line node))]
              [node written])))

(defn- settle-calls
  "CALLS with each clause left unknown that PROOFS (prove-routines, given
   unsettled-clauses) show holds, proved by Z3."
  [calls proofs]
  (let [settled (:settled (meta proofs))
        settle (fn [{:keys [result caller node written] :as c}]
                 (if (and (= :unknown result) (contains? settled [caller node written]))
                   (-> c (assoc :result :proved :reason {:why :z3}) (dissoc :model :values :query :run))
                   c))]
    (if (empty? settled)
      calls
      (mapv (fn [{:keys [clauses]}] (as-call (mapv settle clauses))) calls))))

(defn- calls-and-proofs
  "[calls proofs]: the calls of CALL-SITES (verify-call-sites) and the proofs
   of ROUTINES (prove-routines, which CTX is for), each with its runner. A call is checked by itself
   first, with what the type checker knows at it; what that leaves unknown
   is asked again where the proof of the routine it is in reaches it, which
   knows more: the routine's `require`, its objects' invariants, and what
   the statements before the call did."
  [call-sites routines purity effects z3-path {:keys [calls-runner runner]} ctx]
  (let [calls (verify-call-sites call-sites purity effects z3-path calls-runner)
        proofs (prove-routines routines z3-path runner
                               (assoc ctx :unsettled (unsettled-clauses calls)))]
    [(settle-calls calls proofs) proofs]))

(defn verify-data
  "Verify the calls and the routines in the Nex file at PATH, and print
   nothing: {:calls (calls) :routines (prove-routines) :unchecked
   (unchecked-routines), empty without Z3, when no routine is checked,
   :has-routines? whether the file has routines of its own, :z3 {:state s
   :version v :path p}}, S being :used, :off, :missing or :failed. Throws
   when the file does not parse or type-check. OPTS: :no-z3?, use ranges
   only, and prove no routine."
  [path opts]
  (let [{:keys [call-sites routines purity effects] :as prepared}
        (nex-eval/prepare-file path {:call-sites? true})
        z3 (when-not (:no-z3? opts) (z3/find-z3))
        z3-version (when z3 (z3/version (:path z3)))
        z3-path (when z3-version (:path z3))
        runner (when z3-path (confirm/runner prepared routines))
        [calls proofs] (calls-and-proofs call-sites routines purity effects z3-path {:calls-runner runner :runner runner}
                                         (context (or purity {}) effects))]
    {:calls calls
     :routines proofs
     :unchecked (if z3-path (unchecked-routines routines) [])
     :has-routines? (boolean (some #(and (:entry? %) (not (str/starts-with? (str (:name %)) "__"))) routines))
     :z3 {:state (cond (:no-z3? opts) :off
                       (nil? z3) :missing
                       (nil? z3-path) :failed
                       :else :used)
          :version z3-version
          :path (:path z3)}}))

(defn prove-only
  "What Z3 at Z3-PATH says of the routines with KEYS (routine-key) of
   PREPARED (nex.eval/prepare-file, with :call-sites?), and of no other:
   {key {:proved? whether all there is to prove of it is proved, its contract
   and each call in it, with no gap, :obligations [o ...], :gaps the kinds of
   gap, :shown? :proved?, but for the gaps}}. With RUNNER
   (nex.confirm/runner), an obligation that a run breaks is :failed."
  [{:keys [call-sites routines purity effects]} keys z3-path runner]
  (let [caller-of (fn [[kind _ n :as key]] (if (= :function kind) [:function n] key))
        keys (set keys)
        callers (set (map caller-of keys))
        [calls proofs] (calls-and-proofs (filter #(callers (:caller %)) call-sites) routines purity effects z3-path {:runner runner}
                                         (assoc (context (or purity {}) effects) :only keys))
        calls (group-by #(:caller (first (:clauses %))) calls)
        proofs (group-by #(routine-key (:routine %)) proofs)]
    (into {}
          (for [r routines
                :let [key (routine-key r)
                      ps (get proofs key)
                      proved? #(= :proved (:result %))
                      gaps (set (map :kind (mapcat routine-gaps ps)))
                      shown? (boolean (and (prove/in-scope? r)
                                           (every? proved? (get calls (caller-of key)))
                                           (every? proved? (mapcat :obligations ps))))]
                :when (keys key)]
            [key {:obligations (vec (mapcat :obligations ps))
                  :gaps gaps
                  :shown? shown?
                  :proved? (and shown? (empty? gaps))}]))))

(defn routine-proved?
  "Whether all there is to prove of the routine with KEY is proved
   (prove-only)."
  [prepared key z3-path]
  (boolean (:proved? (get (prove-only prepared [key] z3-path nil) key))))

(defn no-prover?
  "Whether DATA (verify-data) is of a file with routines, none of which was
   checked since Z3 could not be used, though it was not turned off."
  [{:keys [has-routines? z3]}]
  (boolean (and has-routines? (#{:missing :failed} (:state z3)))))

(defn verify-file
  "Verify the Nex file at PATH, print the report, and return what
   verify-data gives. OPTS: :display-path, the name to show; :all?, list
   proved calls and obligations too; and verify-data's."
  [path opts]
  (let [{:keys [calls routines unchecked z3] :as data} (verify-data path opts)
        shown (or (:display-path opts) path)]
    (print-report shown calls (:all? opts) (when-not (= :used (:state z3)) (:state z3)))
    (when (seq routines)
      (print-routines shown routines (:all? opts)))
    (print-unchecked unchecked)
    (when (no-prover? data)
      (println)
      (println (str "No routine was checked against its contract: that needs Z3, which "
                    (if (= :missing (:state z3)) "was not found." "could not be run."))))
    (when (and (:version z3) (not= (:version z3) z3-install/version))
      (println)
      (println (str "This used Z3 " (:version z3) ", at " (:path z3) ". Nex is tested with Z3 "
                    z3-install/version ",\nand another version may prove more or less.")))
    data))

(def usage
  "Usage: nex verify <file.nex> [options]

Shows which calls in the file meet their callee's precondition for every
input, without running the program. Experimental. It follows Integer,
Boolean, String and Real arguments, using what `require` and `if` say of
them. What it cannot prove that way it asks Z3, when Z3 is found: in
NEX_Z3, in Nex's own folder, or on the PATH. Z3 also reasons about the
calls a precondition makes, such as `b.size` or `s.length`, with what the
code checked of them. With Z3, it also checks the body of each routine
against its contract.

Each call, and each obligation of a routine, is proved, unknown (with the
reason), or failed: a call can never meet its precondition, or running the
routine with values Z3 found breaks it.

The first time it runs, it downloads Z3 into Nex's own folder, unless
NEX_Z3 names a Z3 to use.

Options:
  --all         List the proved calls too
  --strict      Exit with status 1 when a call or an obligation of a
                routine is not proved, or the proof of a routine has a
                gap, such as a loop with no variant, or Z3 was not
                found (without --no-z3)
  --json        Write the report as JSON, for a program to read, with the
                proved calls and obligations too
  --no-z3       Do not use Z3, and do not download it
  --install-z3  Only download Z3 into Nex's own folder (the installers
                run this)")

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
      (= a "--json") (recur more path (assoc opts :json? true))
      (= a "--no-z3") (recur more path (assoc opts :no-z3? true))
      (str/starts-with? a "--") (throw (ex-info (str "Unknown option " a) {:usage true}))
      path (throw (ex-info (str "Only one file can be verified at a time, not " a) {:usage true}))
      :else (recur more a opts))))

(defn exit-status
  "0 when CALLS are all proved; 1 when one failed, or, under STRICT?, is
   unknown, or an obligation of PROOFS (prove-routines) is not proved, or one
   of PROOFS has a gap (routine-gaps), or a routine is in UNCHECKED
   (unchecked-routines)."
  ([calls strict?] (exit-status calls nil strict?))
  ([calls proofs strict?] (exit-status calls proofs nil strict?))
  ([calls proofs unchecked strict?]
   (let [results (into (set (map :result calls)) (map :result (mapcat :obligations proofs)))]
     (if (or (results :failed)
             (and strict? (or (results :unknown) (seq (mapcat routine-gaps proofs)) (seq unchecked))))
       1
       0))))

(defn data-exit-status
  "exit-status for DATA (verify-data); under STRICT?, 1 too when no routine
   was checked for want of Z3 (no-prover?)."
  [{:keys [calls routines unchecked] :as data} strict?]
  (if (and strict? (no-prover? data))
    1
    (exit-status calls routines unchecked strict?)))
