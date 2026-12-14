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
;; Proving

(defn- known-values
  "{condition-key value} of the conditions in KNOWN whose functions are all
   pure? (by PURE?)."
  [known pure?]
  (into {} (keep (fn [[k {:keys [value functions]}]]
                   (when (every? pure? functions) [k value])))
        known))

(defn- answer-in-caller-terms
  "What the obligation's clause, read in the caller's terms, gives with
   the conditions known there whose functions pass PURE?."
  [{:keys [in-caller-terms known]} pure?]
  (if in-caller-terms
    (binding [ranges/*known* (known-values known pure?)]
      (ranges/answer (:ranges in-caller-terms) (:condition in-caller-terms)))
    :unknown))

(defn prove
  "OBLIGATION with its :result, and for one not proved its :reason: either
   {:why :unsupported :part node}, a part of the condition nex.ranges cannot
   follow, {:why :too-wide}, when the arguments' ranges are too wide to
   decide it, or {:why :impure :function f :because r}, when a known
   condition would prove it but calls a function F that is not pure. A call
   no state reaches is proved, with {:why :unreached}. A method call that
   can never meet the declared class's precondition is unknown,
   {:why :only-an-override}: the object's class may accept more.

   The clause is tried in the callee's terms, with the ranges of the
   arguments, and in the caller's, with the conditions known there.
   PURITY is the type checker's notes on free functions."
  ([obligation] (prove obligation {}))
  ([{:keys [reached? arguments condition] :as obligation} purity]
   (if-not reached?
     (assoc obligation :result :proved :reason {:why :unreached})
     (let [env (update-vals arguments :range)
           impurity (impurity purity)
           pure? (partial pure? purity impurity)
           by-ranges (ranges/answer env condition)
           by-known (answer-in-caller-terms obligation pure?)]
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
                :reason (let [functions (:functions (:in-caller-terms obligation))
                              impure (first (sort (remove pure? functions)))]
                          (cond
                            impure
                            {:why :impure :function impure :because (get impurity impure "is not known")
                             :checked? (= :true (answer-in-caller-terms obligation (constantly true)))}
                            ;; A value condition of pure functions that
                            ;; nothing here shows.
                            (seq functions)
                            {:why :not-shown :condition (:condition (:in-caller-terms obligation))}
                            :else
                            (if-let [part (ranges/unsupported-part (set (keys env)) condition)]
                              {:why :unsupported :part part}
                              {:why :too-wide})))))))))

(def ^:private severity {:proved 0 :unknown 1 :failed 2})

(defn- site-key [o] [(:line o) (:column o) (:callee o)])

(defn results
  "The proved OBLIGATIONS, one for each clause of each call. The type
   checker may check one call more than once (a `fn` literal's body, for
   one): a clause is then only as good as its worst result. PURITY is the
   type checker's notes on free functions."
  [obligations purity]
  (->> obligations
       (map #(prove % purity))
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
  (or (= r ranges/any-integer) (= r ranges/any-boolean)))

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
   each obligation proved, with PURITY the type checker's notes on free
   functions."
  ([call-sites] (verify-call-sites call-sites {}))
  ([call-sites purity]
   (calls (results (obligations call-sites) (or purity {})))))

(defn verify-file
  "Verify the calls in the Nex file at PATH, print the report, and return
   the calls (calls). Throws when the file does not parse or type-check.
   OPTS: :display-path, the name to show; :all?, list proved calls too."
  [path opts]
  (let [{:keys [call-sites purity]} (nex-eval/prepare-file path {:call-sites? true})
        calls (verify-call-sites call-sites purity)]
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
