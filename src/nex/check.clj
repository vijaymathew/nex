(ns nex.check
  "`nex check FILE`: test a program's classes against their own contracts.

   For each class the file declares, the checker makes objects and calls
   their public routines in random sequences, with arguments that it
   generates. Contracts decide each outcome. A call whose own precondition
   does not hold is the checker's mistake and is dropped. Once the
   precondition has held, any broken contract (a postcondition, an
   invariant, a precondition of something the routine calls, an `assert`, a
   loop's invariant or variant) is a failure, and so is a crash or a call
   that does not return. An exception the routine raises itself is how it
   reports an error, and is noted, not counted, unless --strict asks for it.
   Each failure is then shrunk to
   a short sequence of Nex statements that shows it, which is saved in
   .nex-check/ beside the file and tried again first on the next run.

   It runs the program compiled, as `nex FILE` does (nex.check.compiled),
   or on the interpreter with --interpret (nex.check.run). Routines that may
   reach outside the program (files, the network, the clock, threads, Java)
   are not called."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [nex.check.compiled :as compiled]
            [nex.check.gen :as gen]
            [nex.check.model :as model]
            [nex.check.run :as run]
            [nex.eval :as nex-eval]
            [nex.lemmas :as lemmas]))

;;
;; What to test
;;

(defn- refinements-of
  "The refinement types among ROUTINE's parameter types."
  [model routine]
  (set (keep #(second (model/resolve-alias model (:type %))) (:params routine))))

(defn- skip-reason
  "Why ROUTINE cannot be called, or nil."
  [model routine opts]
  (or (when (and (:effect routine) (not (:allow-effects? opts)))
        (str "not called: it " (:effect routine)))
      (some (fn [{:keys [type]}]
              (when-not (gen/supported-type? model type)
                (let [text (model/type-text type)]
                  (str "not called: no way to make "
                       (if (re-find #"^\??[AEIOU]" text) "an " "a ") text))))
            (:params routine))))

(defn- prepare-routine
  "ROUTINE as a step carries it: what classifying its outcome needs."
  [model routine opts]
  (-> routine
      (select-keys [:name :routine-name :function? :params :return-type :require? :ensure?
                    :declared-in])
      (assoc :refinements (refinements-of model routine)
             :skip (skip-reason model routine opts))))

(defn- units
  "What to test, one unit per class (and one for the file's free
   functions): {:name :type :class :constructors :routines}."
  [model opts]
  (let [wanted-class (:class opts)
        wanted-routine (:routine opts)
        keep-routine (fn [rs] (if wanted-routine (filter #(= wanted-routine (:name %)) rs) rs))
        prep (fn [rs] (mapv #(prepare-routine model % opts) rs))
        ;; A routine called on an object knows the type it is called as.
        owned (fn [c rs] (mapv #(assoc % :owner (model/type-text (:type c))) (prep rs)))]
    (vec
     (concat
      (for [c (:classes model)
            :when (or (nil? wanted-class) (= wanted-class (:name c)))]
        {:name (model/type-text (:type c))
         :class (:name c)
         :type (:type c)
         :invariant? (:invariant? c)
         :constructors (prep (:constructors c))
         :routines (owned c (keep-routine (:routines c)))})
      (when (and (seq (:functions model)) (nil? wanted-class))
        [{:name "functions"
          :functions? true
          :routines (prep (keep-routine (:functions model)))}])))))

;;
;; Sequences
;;

(defn- field-hints
  "Integers worth trying as arguments to a routine of object V: each
   Integer field and each collection field's size, with its neighbours.
   ENGINE reads the fields."
  [engine v]
  (when-let [fields (seq ((:field-values engine) v))]
    (into #{}
          (mapcat (fn [x]
                    (let [n (cond
                              (integer? x) x
                              (instance? java.util.Collection x) (.size ^java.util.Collection x)
                              (instance? java.util.Map x) (.size ^java.util.Map x)
                              (counted? x) (count x)
                              :else nil)]
                      ;; Not by (Math/abs (long n)): a field holding a Java
                      ;; BigInteger is `integer?` and past a long, and the
                      ;; least long is its own Math/abs.
                      (when (and n (< -1000000 n 1000000))
                        [(dec n) n (inc n)]))))
          fields)))

(defn- program-class-type?
  "Is T a type of the program's classes (so a value of it joins the pool)?"
  [model t]
  (let [t (model/attached (first (model/resolve-alias model t)))]
    (contains? (:class-map model) (model/type-base t))))

(defn- strictly
  "OUTCOME, with an exception the routine raised itself counted as a failure
   when OPTS ask for it (--strict)."
  [outcome opts]
  (if (and (= :raised (:status outcome)) (:strict? opts))
    (assoc outcome :status :fail)
    outcome))

(defn- bump! [stats routine-name k]
  (when routine-name
    (swap! stats update-in [routine-name k] (fnil inc 0))))

(defn- run-sequence
  "One random sequence of calls on UNIT. {:trace the steps that ran, ending
   with the failing one if any; :failure its outcome; :calls how many steps
   ran; :incidental the failures of steps that only made an argument, each
   {:steps :outcome}, after which the sequence went on without that
   argument}."
  [{:keys [model engine]} unit ^java.util.Random rng stats opts]
  (let [ctx ((:load engine))
        counter (atom 0)
        pool (atom [])
        trace (atom [])
        failure (atom nil)
        incidental (atom [])
        calls (atom 0)
        fresh-var (fn [prefix] (str prefix (swap! counter inc)))
        gen-state (fn [hints] {:model model :rng rng :pool @pool :hints hints :fresh-var fresh-var})
        exec! (fn [step main?]
                ;; One step: :ok, :invalid or :fail. MAIN? when it is the
                ;; call the plan was made for, not one making an argument.
                (let [routine-name (some-> step :routine :routine-name)
                      outcome (strictly ((:run-step engine) ctx step (:timeout opts)) opts)]
                  (swap! calls inc)
                  (bump! stats routine-name :attempts)
                  (case (:status outcome)
                    :invalid (do (bump! stats routine-name :invalid)
                                 (when (:would-wait? outcome)
                                   (bump! stats routine-name :would-wait))
                                 :invalid)
                    ;; Ran, and reported an error: the sequence goes on
                    ;; without its result.
                    :raised (do (bump! stats routine-name :valid)
                                (bump! stats routine-name :raised)
                                (swap! trace conj step)
                                :raised)
                    :ok (do
                          (bump! stats routine-name :valid)
                          (swap! trace conj step)
                          (case (:op step)
                            :create (swap! pool conj {:var (:var step) :type (:type step) :class (:class step)})
                            :call (let [v (:value outcome)
                                        rt (some-> step :routine :return-type)]
                                    (when (and (:bind step) ((:object? engine) v) rt
                                               (program-class-type? model rt))
                                      (let [t (model/attached (first (model/resolve-alias model rt)))]
                                        (swap! pool conj {:var (:bind step)
                                                          :type t
                                                          :class (model/type-base t)})))))
                          :ok)
                    :fail (do
                            (bump! stats routine-name :valid)
                            (if main?
                              (do (swap! trace conj step)
                                  (reset! failure outcome))
                              ;; Kept apart: the step left no object behind,
                              ;; so the sequence can go on without it.
                              (swap! incidental conj {:steps (conj @trace step) :outcome outcome}))
                            :fail))))
        ;; Run a plan's steps in order, stopping at the first that does not
        ;; succeed: true when all did.
        run-plan! (fn [steps]
                    (let [last-i (dec (count steps))]
                      (loop [i 0]
                        (if (> i last-i)
                          true
                          (let [main? (= i last-i)
                                r (exec! (nth steps i) main?)]
                            ;; A step that made an argument must have made it.
                            (when (or (= :ok r) (and main? (= :raised r)))
                              (recur (inc i))))))))
        unit-objects (fn [] (filterv #(= (:class unit) (:class %)) @pool))
        testable (filterv (complement :skip) (:routines unit))
        creators (filterv (complement :skip) (:constructors unit))
        make-unit-object! (fn []
                            (let [ctor (when (seq creators) (nth creators (.nextInt rng (count creators))))
                                  ctor-less? (empty? (:constructors unit))]
                              (when (or ctor ctor-less?)
                                (let [args (mapv #(gen/gen-value (gen-state nil) (:type %)) (:params ctor))]
                                  (when (every? some? args)
                                    (run-plan! (conj (vec (mapcat :steps args))
                                                     {:op :create
                                                      :var (fresh-var "o")
                                                      :type (:type unit)
                                                      :class (:class unit)
                                                      :ctor (:name ctor)
                                                      :routine ctor
                                                      :args (mapv :value args)})))))))
        pick-routine (fn []
                       (when (seq testable)
                         ;; Fewer calls so far, more likely next. A call that
                         ;; would wait on a channel counts: it never runs, and
                         ;; would otherwise be tried again and again.
                         (let [weights (mapv #(/ 1.0 (+ 1
                                                        (get-in @stats [(:routine-name %) :valid] 0)
                                                        (get-in @stats [(:routine-name %) :would-wait] 0)))
                                             testable)
                               total (reduce + weights)
                               r (* total (.nextDouble rng))]
                           (loop [i 0 acc 0.0]
                             (let [acc (+ acc (nth weights i))]
                               (if (or (< r acc) (= i (dec (count testable))))
                                 (nth testable i)
                                 (recur (inc i) acc)))))))
        call! (fn []
                (when-let [routine (pick-routine)]
                  (let [targets (when-not (:functions? unit) (unit-objects))]
                    (when (or (:functions? unit) (seq targets))
                      (let [target (when (seq targets) (nth targets (.nextInt rng (count targets))))
                            hints (when target (field-hints engine ((:lookup engine) ctx (:var target))))
                            args (mapv #(gen/gen-value (gen-state hints) (:type %)) (:params routine))]
                        (when (every? some? args)
                          (run-plan! (conj (vec (mapcat :steps args))
                                           {:op :call
                                            :target (:var target)
                                            :routine routine
                                            :args (mapv :value args)
                                            :bind (when (:return-type routine) (fresh-var "r"))}))))))))]
    (loop [attempts 0]
      (when (and (nil? @failure) (< @calls (:steps opts)) (< attempts (* 4 (:steps opts))))
        (cond
          (:functions? unit) (call!)
          (or (empty? (unit-objects)) (< (.nextDouble rng) 0.1)) (make-unit-object!)
          :else (call!))
        (recur (inc attempts))))
    {:trace @trace :failure @failure :calls @calls :incidental @incidental}))

;;
;; Replaying and shrinking
;;

(defn samples
  "Calls to try the routines of PREPARED (nex.eval/prepare-file) with:
   {:model m :engine e :units us :sequences [steps ...]}, each sequence made
   and run as `nex check` does (run-sequence), on the interpreter, up to its
   first failure. OPTS: :seed, :sequences, :steps, :timeout, and :deadline,
   when to stop making more, in milliseconds."
  [{:keys [source-id ast module-ast]} {:keys [seed sequences deadline] :as opts}]
  (let [model (model/build ast module-ast)
        units (units model opts)
        engine (run/interpreter-engine source-id (run/declarations ast))
        rng (java.util.Random. seed)
        stats (atom {})]
    {:model model
     :engine engine
     :units units
     :sequences (vec (for [unit units
                           _ (range sequences)
                           :while (< (System/currentTimeMillis) deadline)
                           :let [{:keys [trace failure]} (run-sequence {:model model :engine engine} unit rng stats opts)]]
                       (if failure (pop trace) trace)))}))

(defn- replay
  "Run STEPS from a fresh context: the first failure, {:index :outcome}, or
   nil. A step that is now invalid is passed over."
  [{:keys [engine opts]} steps timeout]
  (let [ctx ((:load engine))]
    (loop [i 0]
      (when (< i (count steps))
        (let [outcome (strictly ((:run-step engine) ctx (nth steps i) timeout) opts)]
          (if (= :fail (:status outcome))
            {:index i :outcome outcome}
            (recur (inc i))))))))

(defn- reproduces
  "STEPS, cut after the failure, when replaying them fails with signature
   SIG; else nil."
  [prep steps sig timeout]
  (when-let [{:keys [index outcome]} (replay prep steps timeout)]
    (when (= sig (run/signature (:routine (nth steps index)) outcome))
      (subvec (vec steps) 0 (inc index)))))

(defn without
  "STEPS without those at INDICES and every later step that reads a variable
   one of them made."
  [steps indices]
  (loop [i 0 dropped-vars #{} out []]
    (if (= i (count steps))
      out
      (let [s (nth steps i)
            drop? (or (contains? indices i)
                      (some dropped-vars (run/step-uses s)))]
        (if drop?
          (recur (inc i) (into dropped-vars (run/step-defines s)) out)
          (recur (inc i) dropped-vars (conj out s)))))))

(defn- shrink
  "STEPS, failing with signature SIG, made as short and simple as can be
   found within the time limit."
  [prep steps sig opts]
  (let [deadline (+ (System/currentTimeMillis) (* 1000 (:shrink-seconds opts)))
        timeout (:timeout opts)
        time-left? #(< (System/currentTimeMillis) deadline)
        try-steps (fn [candidate] (when (time-left?) (reproduces prep candidate sig timeout)))
        ;; Remove chunks of steps, halving the chunk size.
        remove-steps (fn [steps]
                       (loop [steps steps size (max 1 (quot (count steps) 2))]
                         (let [[steps changed?]
                               (loop [start 0 steps steps changed? false]
                                 (if (or (>= start (count steps)) (not (time-left?)))
                                   [steps changed?]
                                   (let [indices (set (range start (min (count steps) (+ start size))))
                                         candidate (without steps indices)]
                                     (if-let [shorter (and (< (count candidate) (count steps))
                                                           (try-steps candidate))]
                                       (recur start shorter true)
                                       (recur (+ start size) steps changed?)))))]
                           (cond
                             (and (= 1 size) (not changed?)) steps
                             (= 1 size) (recur steps 1)
                             :else (recur steps (max 1 (quot size 2)))))))
        ;; Replace each argument by a simpler value, while the failure stays.
        simplify (fn [steps]
                   (reduce (fn [steps [i j]]
                             (loop [steps steps]
                               (let [v (get-in steps [i :args j])
                                     better (some (fn [s] (try-steps (assoc-in steps [i :args j] s)))
                                                  (gen/simpler v))]
                                 (if (and better (time-left?)) (recur better) steps))))
                           steps
                           (for [i (range (count steps))
                                 j (range (count (:args (nth steps i))))]
                             [i j])))]
    (loop [steps (vec steps) rounds 0]
      (let [steps' (-> steps remove-steps simplify)]
        (if (or (= steps' steps) (not (time-left?)) (> rounds 5))
          steps'
          (recur steps' (inc rounds)))))))

;;
;; Saved failures
;;

(defn- saved-file
  "Where the failures found in SOURCE-ID are kept: .nex-check/<name>.edn
   beside it."
  ^java.io.File [source-id]
  (let [f (io/file source-id)
        stem (str/replace (.getName f) #"\.nex$" "")]
    (io/file (.getParentFile f) ".nex-check" (str stem ".edn"))))

(defn- storable-step
  "STEP without what cannot be written as EDN: its routine's definition."
  [step]
  (update step :routine #(some-> % (select-keys [:name :routine-name :function? :refinements
                                                  :return-type :declared-in :owner]))))

(defn- load-saved [source-id]
  (let [f (saved-file source-id)]
    (when (.exists f)
      (try (:failures (edn/read-string (slurp f)))
           (catch Exception _ nil)))))

(defn- save! [source-id failures]
  (let [f (saved-file source-id)]
    (if (seq failures)
      (do (io/make-parents f)
          (spit f (pr-str {:failures (mapv (fn [{:keys [unit signature steps]}]
                                             {:unit unit
                                              :signature signature
                                              :steps (mapv storable-step steps)})
                                           failures)})))
      (when (.exists f)
        (.delete f)
        ;; The folder too, once nothing is left in it.
        (let [dir (.getParentFile f)]
          (when (empty? (.list dir)) (.delete dir)))))))

;;
;; Describing failures
;;

(defn- describe
  "One line saying what failed."
  [routine outcome opts]
  (let [{:keys [kind label violated message]} outcome
        tested (:routine-name routine)
        named (fn [what] (str what (when label (str " `" label "`"))))]
    (case kind
      :postcondition (str (named "Postcondition") " of " violated " does not hold")
      :invariant (str (named "Class invariant") " does not hold after " violated)
      :invariant-on-entry (str (named "Class invariant") " is already broken on entry to " violated
                               ": the object was changed since its last check")
      :callee-precondition (str (named "Precondition") " of " violated
                                " is broken by a call made while running " tested)
      :contract-error (str (named "Precondition") " of " violated
                           " is broken while checking the call to " tested)
      :loop-invariant (str (named "Loop invariant") " fails in " violated)
      :loop-variant (str "Loop variant fails in " (or violated tested) ": " message)
      :assertion (str (named "Assertion") " fails in " violated)
      :contract (str message)
      :refinement (str "Refinement " label " is broken in " tested)
      :raised (str tested " raised an exception: " message)
      :crash (str (:class outcome) " in " tested ": " message)
      :error (str "Could not call " tested ": " message)
      :hang (str tested " did not return within " (:timeout opts) " ms"))))

(defn- failure-comment [outcome opts]
  (case (:kind outcome)
    :hang (str "-- does not return within " (:timeout opts) " ms")
    (str "-- " (first (str/split-lines (or (:message outcome) (name (:kind outcome))))))))

(defn- print-steps [steps outcome opts]
  (let [last-i (dec (count steps))]
    (doseq [[i s] (map-indexed vector steps)]
      (println (str "        " (run/step-text s)
                    (when (= i last-i) (str "    " (failure-comment outcome opts))))))))

(defn- plural [n word] (str n " " word (when (not= 1 n) "s")))

;;
;; Running
;;

(defn- add-failure
  "FOUND (signature -> failure) with the failure STEPS show, ending in a step
   with OUTCOME, kept if it is the first or shortest of its kind. Each keeps
   :via, the routines called when it was met."
  [found steps outcome]
  (let [routine (:routine (peek steps))
        sig (run/signature routine outcome)
        via (conj (get-in found [sig :via] #{}) (:routine-name routine))]
    (if (or (not (contains? found sig))
            (< (count steps) (count (:steps (found sig)))))
      (assoc found sig {:signature sig :steps steps :outcome outcome :via via})
      (assoc-in found [sig :via] via))))

(defn- check-unit
  "Run the sequences for UNIT, adding the failures they meet to FOUND
   (signature -> the shortest failure). {:found :calls :sequences}."
  [prep unit ^java.util.Random rng stats opts deadline found]
  (let [callable? (some (complement :skip) (:routines unit))
        sequences (cond
                    callable? (:sequences opts)
                    ;; Nothing to call at all.
                    (:functions? unit) 0
                    ;; Nothing but creation procedures: a few sequences do.
                    :else (min 10 (:sequences opts)))]
    (loop [i 0 found found calls 0]
      (if (or (>= i sequences) (> (System/currentTimeMillis) deadline))
        {:found found :calls calls :sequences i}
        (let [{:keys [trace failure incidental] n :calls} (run-sequence prep unit rng stats opts)
              found (reduce (fn [found {:keys [steps outcome]}] (add-failure found steps outcome))
                            found incidental)
              found (if failure (add-failure found trace failure) found)]
          (recur (inc i) found (+ calls n)))))))

(defn renumber
  "STEPS with their variables renamed in the order they are made: o1, o2,
   ... for objects created, r1, r2, ... for results."
  [steps]
  (let [renames (loop [[s & more] steps counts {} renames {}]
                  (if (nil? s)
                    renames
                    (let [made (sort (run/step-defines s))
                          [counts renames]
                          (reduce (fn [[counts renames] v]
                                    (let [prefix (subs v 0 1)
                                          n (inc (get counts prefix 0))]
                                      [(assoc counts prefix n) (assoc renames v (str prefix n))]))
                                  [counts renames]
                                  made)]
                      (recur more counts renames))))
        rename (fn [v] (get renames v v))
        rename-value (fn rename-value [v]
                       (case (:t v)
                         :ref (update v :var rename)
                         (:array :set) (update v :items #(mapv rename-value %))
                         :map (update v :entries #(mapv (fn [[k x]] [(rename-value k) (rename-value x)]) %))
                         v))]
    (mapv (fn [s]
            (cond-> s
              (:var s) (update :var rename)
              (:bind s) (update :bind rename)
              (:target s) (update :target rename)
              true (update :args #(mapv rename-value %))))
          steps)))

(defn- finish-failure
  "FAILURE shrunk (unless opts say not to), renumbered, with the outcome of
   its last step as it now fails."
  [prep {:keys [signature steps outcome] :as failure} opts]
  (let [steps (if (:shrink? opts) (shrink prep steps signature opts) steps)
        steps (renumber steps)
        outcome (or (:outcome (replay prep steps (:timeout opts))) outcome)]
    (assoc failure :steps steps :outcome outcome)))

(defn- print-failure [{:keys [steps outcome saved? via]} opts]
  (println (str "  FAIL  " (describe (:routine (peek steps)) outcome opts)))
  (let [others (sort (disj (set via) (:routine-name (:routine (peek steps)))))]
    (when (seq others)
      (println (str "        also met calling " (str/join ", " others)))))
  (println (str "        " (cond saved? "example saved by an earlier run"
                                (:shrink? opts) "shortest example found"
                                :else "example found, not shortened")
                " (" (plural (count steps) "step") "):"))
  (print-steps steps outcome opts))

(defn- unit-routine-names [unit]
  (set (map :routine-name (concat (:constructors unit) (:routines unit)))))

(defn- print-unit
  "Print UNIT's results: its numbers, FAILURES, and what could not be
   tested."
  [unit {:keys [calls sequences]} failures stats opts]
  (let [routines (concat (:constructors unit) (:routines unit))
        total (fn [k] (reduce + (map #(get-in stats [(:routine-name %) k] 0) routines)))
        would-wait (total :would-wait)
        rejected (- (total :invalid) would-wait)
        untested (cond-> []
                   (pos? rejected) (conj (str rejected " rejected by preconditions"))
                   (pos? would-wait) (conj (str would-wait " would wait for ever on a channel")))]
    (println)
    (println (str (if (:functions? unit) "Free functions" (str "class " (:name unit))) ": "
                  (if (zero? calls)
                    "nothing could be called"
                    (str (plural sequences "sequence") ", " (plural calls "call")
                         (when (seq untested) (str " (" (str/join ", " untested) ")"))))))
    (doseq [f failures]
      (print-failure f opts))
    (when (and (empty? failures) (pos? calls))
      (println "  no failures"))
    (let [skipped (filter :skip routines)
          never (filter #(and (not (:skip %))
                              (pos? (get-in stats [(:routine-name %) :attempts] 0))
                              (zero? (get-in stats [(:routine-name %) :valid] 0)))
                        routines)
          untried (filter #(and (not (:skip %))
                                (zero? (get-in stats [(:routine-name %) :attempts] 0)))
                          routines)
          no-ensure (filter #(and (not (:skip %)) (not (:ensure? %))) (:routines unit))
          raising (filter #(pos? (get-in stats [(:routine-name %) :raised] 0)) routines)]
      (doseq [r skipped]
        (println (str "  note  " (:name r) ": " (:skip r))))
      (doseq [r never
              :let [attempts (get-in stats [(:routine-name r) :attempts])]]
        (println (str "  note  " (:name r) ": "
                      (if (= attempts (get-in stats [(:routine-name r) :would-wait] 0))
                        (str "it would have waited for ever on a channel in "
                             (plural attempts "attempt") " (nothing else can send or receive"
                             " during a check), so it was not tested")
                        (str "its precondition never held in " (plural attempts "attempt")
                             ", so it was not tested")))))
      (doseq [r untried]
        (println (str "  note  " (:name r) ": not tested (it was never reached)")))
      (when (seq raising)
        (println (str "  note  raised an exception for some inputs (not counted as failures;"
                      " --strict counts them): " (str/join ", " (map :name raising)))))
      (when (seq no-ensure)
        (println (str "  note  no postcondition, so only crashes"
                      (when (:invariant? unit) " and broken invariants")
                      " can be found in: "
                      (str/join ", " (map :name no-ensure))))))))

(defn- check-saved
  "Replay the failures saved from earlier runs: those still failing the same
   way, marked :saved?. Prints the ones that no longer do."
  [prep source-id opts]
  (vec
   (keep (fn [{:keys [unit signature steps]}]
           (let [again (try (reproduces prep steps signature (:timeout opts))
                            (catch Exception _ nil))
                 outcome (when again (:outcome (replay prep again (:timeout opts))))]
             (if again
               {:unit unit :signature signature :steps again :outcome outcome :saved? true}
               (do (println (str "  fixed  " (or (:routine-name (:routine (peek steps))) unit)
                                 ": the example saved by an earlier run no longer fails this way"))
                   nil))))
         (load-saved source-id))))

(def default-options
  {:seed nil
   :sequences 100
   :steps 30
   :seconds 60
   :timeout 2000
   :shrink? true
   :shrink-seconds 10
   :save? true
   :allow-effects? false
   :strict? false
   :interpret? false
   :class nil
   :routine nil})

(declare check-file*)

(defn check-file
  "Check the Nex file at PATH with OPTS (see default-options). Prints a
   report; returns the number of failures."
  [path opts]
  (let [opts (merge default-options opts)]
    ;; Only with effects allowed may a routine called start a task that uses
    ;; a channel; otherwise a call runs alone (nex.check.run/run-with-timeout).
    ;; A lemma is called with its contract, as a test of what it states:
    ;; so is every call of one (nex.lemmas).
    (binding [run/*alone?* (not (:allow-effects? opts))
              lemmas/*checked?* true]
      (check-file* path opts))))

(defn- check-file*
  "check-file, with OPTS complete."
  [path opts]
  (let [shown (or (:display-path opts) path)
        seed (or (:seed opts) (rand-int Integer/MAX_VALUE))
        {:keys [source-id ast module-ast]} (nex-eval/prepare-file path {})
        model (model/build ast module-ast)
        units (units model opts)
        engine (if (:interpret? opts)
                 (run/interpreter-engine source-id (run/declarations ast))
                 (compiled/engine path model units))
        prep {:model model :engine engine :opts opts}
        rng (java.util.Random. seed)
        stats (atom {})
        ;; The compile is not part of the time the checking takes.
        deadline (+ (System/currentTimeMillis) (* 1000 (:seconds opts)))
        repeat-command (str "nex check " shown " --seed " seed (when (:interpret? opts) " --interpret"))]
    (println (str "Checking " shown " (seed " seed ", " (:name engine) ")"))
    (let [saved (if (:save? opts) (check-saved prep source-id opts) [])
          saved-sigs (set (map :signature saved))
          ;; Run every unit, each with its share of the time left.
          [results found]
          (reduce (fn [[results found] [i unit]]
                    (let [now (System/currentTimeMillis)
                          share (quot (- deadline now) (- (count units) i))
                          r (check-unit prep unit rng stats opts (+ now share) found)]
                      [(assoc results (:name unit) r) (:found r)]))
                  [{} {}]
                  (map-indexed vector units))
          ;; A failure found again this run is reported once, as saved.
          failures (->> (vals found)
                        (remove #(contains? saved-sigs (:signature %)))
                        (sort-by #(count (:steps %)))
                        (mapv #(finish-failure prep % opts)))
          owner (fn [failure]
                  (let [rn (:routine-name (:routine (peek (:steps failure))))]
                    (:name (first (filter #(contains? (unit-routine-names %) rn) units)))))
          all (mapv #(assoc % :unit (owner %)) (into saved failures))
          by-unit (group-by :unit all)]
      (doseq [unit units]
        (print-unit unit (get results (:name unit)) (get by-unit (:name unit)) @stats opts))
      (when-let [others (seq (get by-unit nil))]
        (println)
        (println "Other classes, met while making arguments:")
        (doseq [f others] (print-failure f opts)))
      (when (empty? units)
        (println "No classes or functions to check."))
      (when (:save? opts)
        (save! source-id all))
      (println)
      (println (if (seq all)
                 (str (plural (count all) "failure") " found."
                      (when (:save? opts)
                        (str " The examples are saved in " (.getPath (saved-file source-id))
                             " and tried first next time.")))
                 "No failures found."))
      (when (pos? @(or (:misses engine) (atom 0)))
        (println (str "Note: " (plural @(:misses engine) "step") " could not be run compiled,"
                      " a mistake in nex check itself; --interpret runs them.")))
      (println (str "To repeat this run: " repeat-command))
      (count all))))

;;
;; Command line
;;

(def usage
  "Usage: nex check <file.nex> [options]

Tests the classes and functions in the file against their contracts, by
calling their routines in random sequences with generated arguments.

Options:
  --seed N             Random seed, to repeat a run (default: random)
  --sequences N        Sequences of calls per class (default 100)
  --steps N            Calls per sequence (default 30)
  --seconds N          Time limit for the whole run (default 60)
  --timeout MS         Time limit for one call (default 2000)
  --class NAME         Check only this class
  --routine NAME       Call only routines with this name
  --allow-effects      Also call routines that may use files, the network,
                       the clock, threads or Java
  --interpret          Run the program on the tree-walking interpreter, not
                       compiled
  --no-shrink          Report failures as found, without shortening them
  --strict             Count an exception a routine raises itself (with
                       `raise`) as a failure
  --no-save            Do not read or write .nex-check/")

(def ^:private number-options
  {"--seed" :seed "--sequences" :sequences "--steps" :steps
   "--seconds" :seconds "--timeout" :timeout})

(def ^:private name-options
  {"--class" [:class "a class name"] "--routine" [:routine "a routine name"]})

(def ^:private flag-options
  {"--allow-effects" [:allow-effects? true]
   "--no-shrink" [:shrink? false]
   "--interpret" [:interpret? true]
   "--no-save" [:save? false]
   "--strict" [:strict? true]})

(defn parse-args
  "[path opts] from the command line, or throws with a message."
  [args]
  (loop [[a & more] args path nil opts {}]
    (cond
      (nil? a)
      (if path
        [path opts]
        (throw (ex-info "No file given" {:usage true})))

      (number-options a)
      (let [v (first more)]
        (when-not (and v (re-matches #"\d+" v))
          (throw (ex-info (str a " needs a number") {:usage true})))
        (recur (rest more) path (assoc opts (number-options a) (parse-long v))))

      (name-options a)
      (let [[k what] (name-options a)]
        (when-not (first more)
          (throw (ex-info (str a " needs " what) {:usage true})))
        (recur (rest more) path (assoc opts k (first more))))

      (flag-options a)
      (let [[k v] (flag-options a)]
        (recur more path (assoc opts k v)))

      (str/starts-with? a "--")
      (throw (ex-info (str "Unknown option " a) {:usage true}))

      path
      (throw (ex-info (str "Only one file can be checked at a time, not " a) {:usage true}))

      :else
      (recur more a opts))))
