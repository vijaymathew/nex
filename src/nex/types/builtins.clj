(ns nex.types.builtins
  "The builtin method library of Nex values (`builtin-type-methods` and
   `call-builtin-method`), plus the value-level helpers it is built from:
   ordering, structural hashing, membership, sorting, heaps, atomics, and the
   contract-violation raiser. Extracted from nex.interpreter (backend-alignment
   Stage D) so the compiled backends can use the library without the tree
   walker; engine-specific behaviour is injected via set-engine-hooks!."
  (:require [clojure.string :as str]
            [nex.types.runtime :as rt]
            [nex.types.value :as value]
            [nex.types.typeinfo :as typeinfo]
            [nex.types.json :as json-types]
            [nex.types.datetime :as dt]
            [nex.types.regex :as regex-types]
            [nex.types.http :as http]
            [nex.types.concurrency :as conc]
            [nex.types.reflect :as reflect])
  (:import [java.nio.charset StandardCharsets]
           [java.util.concurrent CompletableFuture ExecutionException TimeUnit
            TimeoutException CancellationException]
           [java.util.concurrent.atomic AtomicBoolean AtomicInteger AtomicLong AtomicReference]))

(declare nex-format-value)
(declare call-builtin-method)
(declare nex-ordering-compare)

(def channel-timeout-signal conc/channel-timeout-signal)
(def task-timeout-signal conc/task-timeout-signal)
(def current-time-ms conc/current-time-ms)
(def timeout-ms conc/timeout-ms)
(def channel-closed-signal conc/channel-closed-signal)
(def queue-empty conc/queue-empty)
(def queue-conj conc/queue-conj)
(def queue-pop conc/queue-pop)
(def make-task conc/make-task)
(def make-channel conc/make-channel)
(def task-await conc/task-await)
(def task-done? conc/task-done?)
(def await-all-tasks conc/await-all-tasks)
(def await-any-task conc/await-any-task)
(def task-cancel conc/task-cancel)
(def task-cancelled? conc/task-cancelled?)
(def queue-remove-first conc/queue-remove-first)
(def channel-send conc/channel-send)
(def channel-try-send conc/channel-try-send)
(def channel-receive conc/channel-receive)
(def channel-try-receive conc/channel-try-receive)
(def channel-close conc/channel-close)

(def nex-array rt/nex-array)
(def nex-array-from rt/nex-array-from)
(def nex-array? rt/nex-array?)
(def nex-array-get rt/nex-array-get)
(def nex-array-add rt/nex-array-add)
(def nex-array-add-at rt/nex-array-add-at)
(def nex-array-set rt/nex-array-set)
(def nex-array-size rt/nex-array-size)
(def nex-array-empty? rt/nex-array-empty?)
(def nex-array-contains rt/nex-array-contains)
(def nex-array-index-of rt/nex-array-index-of)
(def nex-array-remove rt/nex-array-remove)
(def nex-array-reverse rt/nex-array-reverse)
(def nex-array-sort rt/nex-array-sort)
(def nex-array-slice rt/nex-array-slice)
(def nex-array-take rt/nex-array-take)
(def nex-array-drop rt/nex-array-drop)
(def nex-array-take-last rt/nex-array-take-last)
(def nex-array-drop-last rt/nex-array-drop-last)
(def nex-array-concat rt/nex-array-concat)
(defn nex-array-str [arr] (rt/nex-array-str nex-format-value arr))
(def nex-map rt/nex-map)
(def nex-map-from rt/nex-map-from)
(def nex-map? rt/nex-map?)
(def nex-map-get rt/nex-map-get)
(def nex-map-put rt/nex-map-put)
(def nex-map-size rt/nex-map-size)
(def nex-map-empty? rt/nex-map-empty?)
(def nex-map-contains-key rt/nex-map-contains-key)
(def nex-map-keys rt/nex-map-keys)
(def nex-map-values rt/nex-map-values)
(def nex-map-entries rt/nex-map-entries)
(def nex-map-remove rt/nex-map-remove)
(defn nex-map-str [m] (rt/nex-map-str nex-format-value m))
(def nex-set rt/nex-set)
(def nex-set-from rt/nex-set-from)
(def nex-set? rt/nex-set?)
(def nex-set-contains rt/nex-set-contains)
(def nex-set-size rt/nex-set-size)
(def nex-set-empty? rt/nex-set-empty?)
(def nex-set-union rt/nex-set-union)
(def nex-set-difference rt/nex-set-difference)
(def nex-set-intersection rt/nex-set-intersection)
(def nex-set-symmetric-difference rt/nex-set-symmetric-difference)
(def nex-set-to-array rt/nex-set-to-array)
(def nex-set-seq rt/nex-set-seq)
(def nex-set-add! rt/nex-set-add!)
(def nex-set-remove! rt/nex-set-remove!)
(defn nex-set-str [s] (rt/nex-set-str nex-format-value s))
(def nex-bitwise-left-shift rt/nex-bitwise-left-shift)
(def nex-bitwise-right-shift rt/nex-bitwise-right-shift)
(def nex-bitwise-logical-right-shift rt/nex-bitwise-logical-right-shift)
(def nex-bitwise-rotate-left rt/nex-bitwise-rotate-left)
(def nex-bitwise-rotate-right rt/nex-bitwise-rotate-right)
(def nex-bitwise-and rt/nex-bitwise-and)
(def nex-bitwise-or rt/nex-bitwise-or)
(def nex-bitwise-xor rt/nex-bitwise-xor)
(def nex-bitwise-not rt/nex-bitwise-not)
(def nex-bitwise-is-set rt/nex-bitwise-is-set)
(def nex-bitwise-set rt/nex-bitwise-set)
(def nex-bitwise-unset rt/nex-bitwise-unset)
(def nex-abs rt/nex-abs)
(def nex-round rt/nex-round)
(def nex-int-pow rt/nex-int-pow)
(def nex-integer? rt/nex-integer?)
(def ->nex-integer rt/->nex-integer)
(def nex-int->number rt/nex-int->number)
(def ->nex-real rt/->nex-real)
(def nex-numeric? rt/nex-numeric?)
(def nex-int-add rt/nex-int-add)
(def nex-int-sub rt/nex-int-sub)
(def nex-int-mul rt/nex-int-mul)
(def nex-int-neg rt/nex-int-neg)
(def nex-int-quot rt/nex-int-quot)
(def nex-int-div rt/nex-int-div)
(def nex-int-mod rt/nex-int-mod)
(def nex-real-rem rt/nex-real-rem)
(def nex-int-zero? rt/nex-int-zero?)
(def nex-numeric-compare rt/nex-numeric-compare)
(def nex-numeric-equals? rt/nex-numeric-equals?)
(def nex-numeric-lt rt/nex-numeric-lt)
(def nex-numeric-lte rt/nex-numeric-lte)
(def nex-numeric-gt rt/nex-numeric-gt)
(def nex-numeric-gte rt/nex-numeric-gte)
(def nex-console-print rt/nex-console-print)
(def nex-console-println rt/nex-console-println)
(def nex-console-error rt/nex-console-error)
(def nex-console-newline rt/nex-console-newline)
(def nex-console-flush rt/nex-console-flush)
(def nex-console-read-line rt/nex-console-read-line)
(def nex-parse-integer64-string rt/nex-parse-integer64-string)
(def nex-parse-integer rt/nex-parse-integer)
(def nex-parse-real rt/nex-parse-real)
(def nex-process-getenv rt/nex-process-getenv)
(def nex-process-setenv rt/nex-process-setenv)
(def nex-process-command-line rt/nex-process-command-line)
(def nex-process-is-self rt/nex-process-is-self)
(def nex-process-is-child rt/nex-process-is-child)
(def nex-process-set-working-directory rt/nex-process-set-working-directory)
(def nex-process-set-redirect-error-to-output rt/nex-process-set-redirect-error-to-output)
(def nex-process-start rt/nex-process-start)
(def nex-process-is-started rt/nex-process-is-started)
(def nex-process-is-alive rt/nex-process-is-alive)
(def nex-process-pid rt/nex-process-pid)
(def nex-process-wait rt/nex-process-wait)
(def nex-process-wait-timeout rt/nex-process-wait-timeout)
(def nex-process-exit-code rt/nex-process-exit-code)
(def nex-process-terminate rt/nex-process-terminate)
(def nex-process-kill rt/nex-process-kill)
(def nex-process-write rt/nex-process-write)
(def nex-process-write-line rt/nex-process-write-line)
(def nex-process-close-stdin rt/nex-process-close-stdin)
(def nex-process-read-line rt/nex-process-read-line)
(def nex-process-read-all rt/nex-process-read-all)
(def nex-process-read-error-line rt/nex-process-read-error-line)
(def nex-process-read-error-all rt/nex-process-read-error-all)
(def nex-process-to-string rt/nex-process-to-string)

;; ---------------------------------------------------------------------------
;; Engine hooks. The builtin library is engine-neutral; the pieces that need
;; an evaluator (invoking a user compare/equals/to_string or a Function value)
;; are injected here, following the *value-equals*/*value-hash* precedent in
;; nex.types.runtime. The interpreter registers its eval-node-backed versions
;; at load; defaults are inert so pure value code keeps working.
;; ---------------------------------------------------------------------------

(defonce ^:private engine-hooks
  (atom {:nex-object? (fn [_] false)
         :make-object (fn [class-name field-values & _]
                        {:class-name class-name :fields field-values})
         :object-equals-override (fn [_ _ _] nil)
         :call-object-method (fn [_ _ method _]
                               (throw (ex-info (str "No engine registered to invoke method: " method)
                                               {:method method})))
         :user-to-string (fn [_ _] nil)
         :add-output (fn [_ line] (rt/nex-console-println line))
         :is-parent? (fn [_ _ _] false)}))

(defn set-engine-hooks!
  "Register engine capabilities. Keys: :nex-object? :make-object
   :object-equals-override :call-object-method :user-to-string."
  [m]
  (swap! engine-hooks merge m)
  nil)

(defn- hook
  "Engine hook K for a call made with CTX. A context may carry its own
   `:engine-hooks` map, which wins over the globally registered set: more than
   one engine can live in a process (the REPL runs compiled cells, and its
   debugger runs the tree-walker), so the compiled runtime passes its hooks
   on the context it calls the library with (see
   nex.compiler.jvm.runtime/builtin-ctx) instead of registering them
   globally. The ctx-free hooks (:nex-object?, :make-object) stay global."
  [ctx k]
  (or (when (map? ctx) (get (:engine-hooks ctx) k))
      (get @engine-hooks k)))

(defn nex-object? [v] ((:nex-object? @engine-hooks) v))
(defn make-object
  ([class-name field-values] (make-object class-name field-values nil))
  ([class-name field-values closure-env]
   ((:make-object @engine-hooks) class-name field-values closure-env)))
(defn object-equals-override [ctx a b] ((hook ctx :object-equals-override) ctx a b))
(defn- eval-call [ctx obj method args] ((hook ctx :call-object-method) ctx obj method args))
(defn- user-to-string [ctx value] ((hook ctx :user-to-string) ctx value))

(declare nex-format-value)
(declare call-builtin-method)
(declare format-value-with-ctx)

(def Precondition "Precondition")
(def Postcondition "Postcondition")
(def Loop-invariant "Loop invariant")
(def Class-invariant "Class invariant")
(def Assertion "Assertion")

(def ^ThreadLocal invariant-check-state
  "Per thread, a three-slot array for invariant checking: slot 0 is true while
   the compiled runtime checks an invariant (calls the invariant makes then
   check none themselves); slot 1 holds the routine (\"Class.name\") whose
   invariant check on entry is running, or nil; slot 2 holds the routine whose
   invariant check is running, on entry or on exit, or nil when no routine
   asked for it (an object made by `create C` with no constructor). A class
   invariant that fails on entry was already broken before the call, by a
   callback into an object mid-update or a change made behind its back, and
   both backends tag the violation with :on-entry-of. One ThreadLocal holding
   a mutable array, since every check sets and restores these: `binding`, or
   a ThreadLocal per value, costs far more."
  (ThreadLocal/withInitial (reify java.util.function.Supplier
                             (get [_] (object-array 3)))))

;; A recursion's variant (docs/proposals/static-contracts.md, Termination).
;; Per thread, the variant in force for each cycle of routines that call one
;; another: {cycle value}. A routine with a variant, on entry, checks its own
;; against the one its cycle has in force, if any, and puts its own in force
;; for the calls it makes; on exit it puts back what was there. Both backends
;; call these. An exception that leaves a routine skips its exit, so a
;; `rescue` puts back what was in force where it was entered (variant-mark).

(def ^ThreadLocal recursion-variants (ThreadLocal.))

(defn variant-enter!
  "On entry to ROUTINE (its name), in CYCLE, with variant VALUE: check it
   against the variant CYCLE has in force, and put VALUE in force instead.
   Returns what was in force, for variant-exit!."
  [cycle value routine]
  (let [prev (.get recursion-variants)
        outer (get prev cycle)
        v (long value)]
    (when (some? outer)
      (when (neg? v)
        (throw (ex-info (str "Recursion variant must be non-negative: " routine
                             " was called with variant " v)
                        {:builtin-kind "Variant_Violation"
                         :recursion? true
                         :routine routine
                         :current-variant v})))
      (when-not (< v (long outer))
        (throw (ex-info (str "Recursion variant must decrease: " routine
                             " was called with variant " v ", from a call whose variant was " outer)
                        {:builtin-kind "Variant_Violation"
                         :recursion? true
                         :routine routine
                         :previous-variant outer
                         :current-variant v}))))
    (.set recursion-variants (assoc prev cycle v))
    prev))

(defn variant-exit!
  "On exit from a routine variant-enter! entered: put PREV back in force."
  [prev]
  (.set recursion-variants prev)
  nil)

(defn variant-reset!
  "No variant in force: where a program, or an input of the REPL, starts.
   One that ended in an exception may have left its own."
  []
  (.set recursion-variants nil))

(defn variant-mark
  "The variants in force, for a `rescue` to put back (variant-exit!)."
  []
  (.get recursion-variants))

(defn on-entry-data
  "DATA, tagged with the routines an invariant check is running for when
   CONTRACT-TYPE is a class invariant (see invariant-check-state): :routine,
   the routine on whose entry or exit it was checked, and :on-entry-of when it
   was its entry. A class invariant's own clauses are not in any routine, so
   this :routine replaces any DATA has."
  [data contract-type]
  (if (= contract-type "Class invariant")
    (let [^objects st (.get invariant-check-state)
          entry (aget st 1)
          routine (aget st 2)]
      (cond-> (dissoc data :routine)
        routine (assoc :routine routine)
        entry (assoc :on-entry-of entry)))
    data))

(defn report-contract-violation
  "Throw a contract violation. Every clause names its assertion, so `label` is
   normally present; a bare `assert expr` has none, and reports its source line
   instead. ROUTINE (\"Class.name\") is the routine the clause belongs to: the
   one whose precondition or postcondition it is, or whose body holds the loop
   or the `assert`; nil for code outside any routine. Both backends record it
   as :routine, so a tool driving calls can tell a precondition of the routine
   it called from one that routine broke further in."
  ([contract-type label condition]
   (report-contract-violation contract-type label condition nil nil))
  ([contract-type label condition line]
   (report-contract-violation contract-type label condition line nil))
  ([contract-type label condition line routine]
   (throw (ex-info (cond
                     label (str contract-type " violation: " label)
                     line  (str contract-type " violation (line " line ")")
                     :else (str contract-type " violation"))
                   (on-entry-data (cond-> {:contract-type contract-type
                                           :label label
                                           :condition condition}
                                    routine (assoc :routine routine))
                                  contract-type)))))

(defn nex-format-value [value]
  (value/nex-format-value nex-object? nex-map-str nex-array-str nex-set-str value))

(defn report-missing-map-key
  "Map.get of a key the map lacks: its `key_must_exist` precondition, worded to
   name the key and the two ways to avoid the failure. Shared by both backends."
  [key]
  (throw (ex-info (str "Precondition violation: the map has no key " (nex-format-value key)
                       "; check with contains_key first, or use try_get with a default")
                  {:contract-type Precondition
                   :routine "Map.get"
                   :label "key_must_exist"
                   :condition "contains_key(key)"})))

(defn nex-clone-value [value]
  (value/nex-clone-value nex-object? make-object value))

(defn nex-map-entry-match? [m2 k1 v1]
  (value/nex-map-entry-match? nex-object? k1 v1 m2))

(defn nex-deep-equals? [a b]
  (value/nex-deep-equals? nex-object? a b))

(defn nex-structural-hash
  "A structural hash that agrees with the structural `equals` default
   (nex-deep-equals?): values that compare equal hash equal. This is the default
   `hash` an object inherits from `Any`. Object and Array hashing is order-
   sensitive over fields/elements; Set and Map hashing is order-insensitive,
   mirroring how those collections compare."
  [v]
  (cond
    (nex-object? v)
    (hash (into [(:class-name v)]
                (map (fn [k] [k (nex-structural-hash (get (:fields v) k))])
                     (sort (keys (:fields v))))))

    (nex-array? v)
    (hash (mapv nex-structural-hash
                (seq v)))

    (nex-set? v)
    (reduce + 0 (map nex-structural-hash (nex-set-seq v)))

    (nex-map? v)
    (reduce + 0 (map (fn [[k val]]
                       (hash [(nex-structural-hash k) (nex-structural-hash val)]))
                     (nex-map-entries v)))

    :else (rt/nex-hash-code v)))

(defn builtin-scalar-value?
  [v]
  (or (nil? v)
      (rt/nex-string? v)
      (nex-numeric? v)
      (boolean? v)
      (rt/nex-char? v)))

(defn membership-equals?
  "Element equality for linear-scan membership (Array contains/index_of). With a
   context, a user-defined `equals` override on the element's class is honoured;
   otherwise comparison is structural — the same rule the `=` operator uses."
  ([a b] (membership-equals? nil a b))
  ([ctx a b]
   (cond
     (and (builtin-scalar-value? a) (builtin-scalar-value? b)) (= a b)
     :else (let [overridden (object-equals-override ctx a b)]
             (if (some? overridden) overridden (nex-deep-equals? a b))))))

(defn nex-array-contains-value?
  ([arr elem] (nex-array-contains-value? nil arr elem))
  ([ctx arr elem]
   (boolean
    (some #(membership-equals? ctx % elem)
          (seq arr)))))

(defn nex-array-index-of-value
  ([arr elem] (nex-array-index-of-value nil arr elem))
  ([ctx arr elem]
   (loop [idx 0
          values (seq arr)]
     (cond
       (nil? values) -1
       (membership-equals? ctx (first values) elem) idx
       :else (recur (inc idx) (next values))))))

(defn nex-map-contains-key-value?
  [m key]
  ;; The map's own key lookup already uses Nex equality (structural by default,
  ;; honouring an `equals` override when the interpreter has bound it).
  (nex-map-contains-key m key))

(defn nex-set-contains-value?
  [s value]
  ;; The set's own membership already uses Nex equality (structural by default,
  ;; honouring an `equals` override when the interpreter has bound it).
  (nex-set-contains s value))

(defn sortable-builtin-scalar-value?
  [v]
  (or (rt/nex-string? v)
      (number? v)
      (boolean? v)
      (rt/nex-char? v)
      ;; Integer16 / Integer32 wrappers are Comparable (see rt/nex-int16?).
      (rt/nex-int16? v)
      (rt/nex-int32? v)))

(defn nex-value-compare
  [ctx a b]
  (cond
    (and (sortable-builtin-scalar-value? a)
         (sortable-builtin-scalar-value? b))
    (nex-ordering-compare a b)

    (nex-object? a)
    (let [result (eval-call ctx a "compare" [b])]
      (if (number? result)
        result
        (throw (ex-info "Comparable.compare must return Integer"
                        {:left a :right b :result result}))))

    :else
    (throw (ex-info "Array.sort requires Comparable elements"
                    {:left a :right b}))))

(defn nex-array-sort-with-ctx
  ([ctx arr]
   (let [out (java.util.ArrayList. arr)]
     (.sort out (reify java.util.Comparator
                  (compare [_ a b]
                    (int (nex-value-compare ctx a b)))))
     out))
  ([ctx arr comparator]
   (let [compare-fn (fn [a b]
                      (let [result (if (fn? comparator)
                                     (comparator a b)
                                     (eval-call ctx comparator "call2" [a b]))]
                        (if (integer? result)
                          result
                          (throw (ex-info "Array.sort comparator must return Integer"
                                          {:left a :right b :result result})))))]
     (let [out (java.util.ArrayList. arr)]
       (.sort out (reify java.util.Comparator
                    (compare [_ a b]
                      (compare-fn a b))))
       out))))

(defn make-min-heap
  [comparator]
  {:nex-builtin-type :MinHeap
   :data (atom [])
   :comparator comparator})

(defn make-map-entry
  "A `Map_Entry[K, V]`: the immutable key/value pair a Map cursor yields."
  [k v]
  {:nex-builtin-type :Map_Entry :key k :value v})

(defn make-atomic-integer
  [initial]
  ;; 64-bit, matching Nex Integer (Int64). Previously AtomicInteger, which
  ;; silently truncated values above 2^31 (see NUMERIC_TOWER.md).
  {:nex-builtin-type :AtomicInteger
   :state (AtomicLong. (long initial))})

(defn make-atomic-integer64
  [initial]
  {:nex-builtin-type :AtomicInteger64
   :state (AtomicLong. (long initial))})

(defn make-atomic-boolean
  [initial]
  {:nex-builtin-type :AtomicBoolean
   :state (AtomicBoolean. (boolean initial))})

(defn make-atomic-reference
  [initial]
  {:nex-builtin-type :AtomicReference
   :state (AtomicReference. initial)})

(defn deep-equals-runtime?
  [a b]
  (value/nex-deep-equals? nex-object? a b))

(defn atomic-reference-cas!
  [atomic expected update]
  (loop []
    (let [^AtomicReference state (:state atomic)
          current (.get state)]
      (if (deep-equals-runtime? current expected)
        (if (.compareAndSet state current update)
          true
          (recur))
        false))))

(defn heap-compare
  [ctx heap left right]
  (let [comparator (:comparator heap)]
    (if comparator
      (let [result (if (fn? comparator)
                     (comparator left right)
                     (eval-call ctx comparator "call2" [left right]))]
        (if (integer? result)
          result
          (throw (ex-info "Min_Heap comparator must return Integer"
                          {:left left :right right :result result}))))
      (nex-value-compare ctx left right))))

(defn heap-sift-up
  [ctx heap values idx]
  (loop [items values
         child idx]
    (if (zero? child)
      items
      (let [parent (quot (dec child) 2)
            child-value (nth items child)
            parent-value (nth items parent)]
        (if (neg? (heap-compare ctx heap child-value parent-value))
          (recur (-> items
                     (assoc child parent-value)
                     (assoc parent child-value))
                 parent)
          items)))))

(defn heap-sift-down
  [ctx heap values idx]
  (let [n (count values)]
    (loop [items values
           parent idx]
      (let [left (+ (* 2 parent) 1)
            right (+ left 1)]
        (if (>= left n)
          items
          (let [smallest-child (if (and (< right n)
                                        (neg? (heap-compare ctx
                                                            heap
                                                            (nth items right)
                                                            (nth items left))))
                                 right
                                 left)
                parent-value (nth items parent)
                child-value (nth items smallest-child)]
            (if (neg? (heap-compare ctx heap child-value parent-value))
              (recur (-> items
                         (assoc parent child-value)
                         (assoc smallest-child parent-value))
                     smallest-child)
              items)))))))

(defn heap-insert!
  [ctx heap value]
  (swap! (:data heap)
         (fn [items]
           (let [expanded (conj items value)]
             (heap-sift-up ctx heap expanded (dec (count expanded))))))
  nil)

(defn heap-peek
  [heap]
  (let [items @(:data heap)]
    (when (seq items)
      (first items))))

(defn heap-extract-min!
  [ctx heap]
  (let [items @(:data heap)]
    (when (seq items)
      (let [minimum (first items)
            last-value (peek items)
            remaining-count (dec (count items))
            replacement (if (zero? remaining-count)
                          []
                          (heap-sift-down ctx heap (assoc (pop items) 0 last-value) 0))]
        (reset! (:data heap) replacement)
        minimum))))

(defn nex-display-value [value]
  (value/nex-display-value nex-object? nex-format-value value))

(defn nex-ordering-compare [x y]
  (cond
    ;; Numbers first: Clojure `compare` throws on BigInt (JS Integer), and the
    ;; string fallback below would misorder them ("10" < "9"). nex-numeric-compare
    ;; handles Integer/Real in both representations.
    (and (nex-numeric? x) (nex-numeric? y)) (nex-numeric-compare x y)
    ;; Either form of String against either.
    (and (rt/nex-string? x) (rt/nex-string? y)) (Long/signum (rt/str-compare x y))
    (= x y) 0
    :else
    (try
      (let [c (compare x y)]
        (cond
          (neg? c) -1
          (pos? c) 1
          :else 0))
      (catch Exception _
        (let [sx (str x)
              sy (str y)]
          (cond
            (= sx sy) 0
            (neg? (compare sx sy)) -1
            :else 1))))))

(defn concat-string-value
  "Convert a runtime value to the string form used by String concatenation.
   If a Nex object implements to_string (resolved through the engine hook),
   use it; otherwise the built-in Any/to_string formatting path."
  [ctx value]
  (cond
    (rt/nex-string? value) value
    (or (nex-array? value) (nex-map? value) (nex-set? value)) (rt/->nex-string (format-value-with-ctx ctx value))
    :else (rt/->nex-string
           (or (user-to-string ctx value)
               (call-builtin-method nil nil value "to_string" [])))))

(defn- nex-compare
  [x y]
  (nex-ordering-compare x y))

(def any-type-methods
  {"to_string"   ^{:returns "String" :signatures [{:params [] :return-type "String"}]}
   (fn [v & _] (nex-format-value v))
   ;; Default equality is structural (deep, field-by-field). A class may
   ;; override `equals` to change this; the `=`/`/=` operators then honour the
   ;; override. Identity comparison remains available through `==`/`!=`.
   "equals"      ^{:returns "Boolean" :signatures [{:params [{:name "other" :type "Any"}]
                                                    :return-type "Boolean"}]}
   (fn [v other & _] (nex-deep-equals? v other))
   ;; Default hash is structural and consistent with the structural `equals`
   ;; above. A class that overrides `equals` should override `hash` too.
   "hash"        ^{:returns "Integer" :signatures [{:params [] :return-type "Integer"}]}
   (fn [v & _] (->nex-integer (nex-structural-hash v)))
   "clone"       ^{:returns "Any" :signatures [{:params [] :return-type "Any"}]}
   (fn [v & _] (nex-clone-value v))})

;; ---------------------------------------------------------------------------
;; The functional methods every built-in Iterable has: map, filter, fold,
;; reduce, any, all, count and find. One implementation serves both
;; backends; each passes CALL, its own way of applying a Nex function value
;; to a vector of arguments (the interpreter through its engine hook, the
;; compiled backend through invoke-function-object).
;; ---------------------------------------------------------------------------

(def functional-method-names
  #{"map" "filter" "fold" "reduce" "any" "all" "count" "find"})

(defn- functional-elements
  "The elements of an Array, Set, String (Chars) or Map (Map_Entry values),
   in iteration order, as a vector."
  [coll]
  (cond
    (rt/nex-array? coll) (vec coll)
    (rt/nex-string? coll) (rt/str-chars coll)
    (rt/nex-set? coll) (vec (rt/nex-set-seq coll))
    (rt/nex-map? coll) (mapv (fn [[k v]] (make-map-entry k v)) (rt/nex-map-entries coll))
    :else (throw (ex-info "Not a collection" {:value coll}))))

(defn- functional-rebuild
  "A new collection of COLL's own kind and representation holding ELEMS
   (for filter, which keeps the receiver's type)."
  [coll elems]
  (cond
    (rt/nex-array? coll) (rt/nex-array-from elems)
    (rt/nex-string? coll) (rt/->nex-string (apply str elems))
    (instance? java.util.LinkedHashSet coll) (rt/nex-host-set-from elems)
    (rt/nex-set? coll) (rt/nex-set-from elems)
    (instance? java.util.Map coll) (rt/nex-host-map-from (map (juxt :key :value) elems))
    :else (rt/nex-map-from (map (juxt :key :value) elems))))

(defn- functional-kind-name
  [coll]
  (cond (rt/nex-array? coll) "Array" (rt/nex-string? coll) "String"
        (rt/nex-set? coll) "Set" :else "Map"))

(defn functional-call
  "Run functional method METHOD of a built-in collection COLL with ARGS (the
   Nex arguments, the function last). CALL applies a Nex function value to
   a vector of arguments."
  [call coll method args]
  (let [elems (functional-elements coll)
        f (last args)
        test (fn [x] (true? (call f [x])))]
    (case method
      "map" (rt/nex-array-from (mapv #(call f [%]) elems))
      "filter" (functional-rebuild coll (filterv test elems))
      "fold" (reduce (fn [acc x] (call f [acc x])) (first args) elems)
      "reduce" (if (empty? elems)
                 (throw (ex-info (str "reduce on an empty " (functional-kind-name coll)
                                      ": it needs at least one element (use fold with a starting value)")
                                 {:method "reduce"}))
                 (reduce (fn [acc x] (call f [acc x])) elems))
      "any" (boolean (some test elems))
      "all" (every? test elems)
      "count" (->nex-integer (count (filter test elems)))
      "find" (loop [xs elems]
               (cond (empty? xs) nil
                     (test (first xs)) (first xs)
                     :else (recur (rest xs)))))))

(defn- interpreter-function-caller
  [ctx]
  (fn [f args]
    (if (fn? f)
      (apply f args)
      (eval-call ctx f (str "call" (count args)) args))))

(defn- functional-methods
  "The functional methods for a collection whose elements have type ELEM,
   with signatures, as a method table to merge into the type's own. The
   interpreter appends its context as the last argument (see
   call-builtin-method)."
  [elem self-type]
  (let [fn-type (fn [params ret] {:base-type "Function" :param-types params :return-type ret})
        x [{:name "x" :type elem}]
        impl (fn [method]
               (fn [coll & args]
                 (functional-call (interpreter-function-caller (last args))
                                  coll method (vec (butlast args)))))]
    {"map" (with-meta (impl "map")
               {:returns :array-of-fn-result
                :signatures [{:params [{:name "f" :type (fn-type x "U")}]
                              :return-type {:base-type "Array" :type-params ["U"]}
                              :generic-params ["U"]}]})
     "filter" (with-meta (impl "filter")
               {:returns :self
                :signatures [{:params [{:name "f" :type (fn-type x "Boolean")}]
                              :return-type self-type}]})
     "fold" (with-meta (impl "fold")
               {:returns :type-of-first-arg
                :signatures [{:params [{:name "init" :type "A"}
                                       {:name "f" :type (fn-type [{:name "acc" :type "A"} {:name "x" :type elem}] "A")}]
                              :return-type "A"
                              :generic-params ["A"]}]})
     "reduce" (with-meta (impl "reduce")
               {:returns :iterated-element
                :signatures [{:params [{:name "f" :type (fn-type [{:name "acc" :type elem} {:name "x" :type elem}] elem)}]
                              :return-type elem}]})
     "any" (with-meta (impl "any")
               {:returns "Boolean"
                :signatures [{:params [{:name "f" :type (fn-type x "Boolean")}] :return-type "Boolean"}]})
     "all" (with-meta (impl "all")
               {:returns "Boolean"
                :signatures [{:params [{:name "f" :type (fn-type x "Boolean")}] :return-type "Boolean"}]})
     "count" (with-meta (impl "count")
               {:returns "Integer"
                :signatures [{:params [{:name "f" :type (fn-type x "Boolean")}] :return-type "Integer"}]})
     "find" (with-meta (impl "find")
               {:returns :detachable-iterated-element
                :signatures [{:params [{:name "f" :type (fn-type x "Boolean")}]
                              :return-type (if (map? elem)
                                             (assoc elem :detachable true)
                                             {:base-type elem :detachable true})}]})}))

(defn- plain-or-normalized
  "RESULT, a java.lang.String computed from the host text of INPUTS (Nex
   Strings or Chars), as a Nex String: left plain without a scan when every
   input is plain text (no surrogate in, none out), else ->nex-string."
  [^String result & inputs]
  (if (every? string? inputs) result (rt/->nex-string result)))

(defn- string-index-check
  [s ^long i]
  (let [n (rt/str-length s)]
    (when-not (and (<= 0 i) (< i n))
      (throw (ex-info (str "Index " i " out of bounds for length " n)
                      {:builtin-kind "Index_Out_Of_Bounds"})))))

;; A String's receiver S (and any String argument) may be either runtime form
;; (see nex.types.runtime "Strings"); lengths and positions are in characters
;; (code points). rt/host-string is the text as a java.lang.String, for the
;; host's own string functions.
(def string-type-methods
  {"length"      ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [s & _] (rt/str-length s))
   ;; The text itself (Definition B.1: to_string is the user-facing
   ;; rendering). Without its own entry a String fell back to Any's, which
   ;; formats a value as print shows it inside a collection -- quoted -- so
   ;; `"x: " + s.to_string` read `x: "abc"`.
   "to_string"   ^{:signatures [{:params [] :return-type "String"}]}
   (fn [s & _] s)
   "index_of"    ^{:signatures [{:params [{:name "substr" :type "String"}] :return-type "Integer"}]}
   (fn [s ch & _]
     (let [off (.indexOf (rt/host-string s) (str ch))]
       (if (neg? off) -1 (rt/str-index-of-offset s off))))
   "substring"   ^{:signatures [{:params [{:name "start" :type "Integer"}
                                          {:name "end" :type "Integer"}]
                                 :return-type "String"}]}
   (fn [s start end & _]
     (let [start (long start) end (long end) n (rt/str-length s)]
       (when-not (<= 0 start end n)
         (throw (StringIndexOutOfBoundsException.
                 (str "begin " start ", end " end ", length " n))))
       (rt/str-substring s start end)))
   "to_upper"    ^{:signatures [{:params [] :return-type "String"}]}
   (fn [s & _] (plain-or-normalized (str/upper-case (rt/host-string s)) s))
   "to_lower"    ^{:signatures [{:params [] :return-type "String"}]}
   (fn [s & _] (plain-or-normalized (str/lower-case (rt/host-string s)) s))
   "to_integer"  ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [s & _] (nex-parse-integer (rt/host-string s)))
   "to_integer64" ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [s & _] (nex-parse-integer64-string (rt/host-string s)))
   "to_real"     ^{:signatures [{:params [] :return-type "Real"}]}
   (fn [s & _] (Double/parseDouble (str/trim (rt/host-string s))))
   "contains"    ^{:signatures [{:params [{:name "substr" :type "String"}] :return-type "Boolean"}]}
   (fn [s substr & _] (str/includes? (rt/host-string s) (str substr)))
   "starts_with" ^{:signatures [{:params [{:name "prefix" :type "String"}] :return-type "Boolean"}]}
   (fn [s prefix & _] (str/starts-with? (rt/host-string s) (str prefix)))
   "ends_with"   ^{:signatures [{:params [{:name "suffix" :type "String"}] :return-type "Boolean"}]}
   (fn [s suffix & _] (str/ends-with? (rt/host-string s) (str suffix)))
   "trim"        ^{:signatures [{:params [] :return-type "String"}]}
   (fn [s & _] (plain-or-normalized (str/trim (rt/host-string s)) s))
   "replace"     ^{:signatures [{:params [{:name "old" :type "String"} {:name "new" :type "String"}]
                                 :return-type "String"}]}
   (fn [s old new & _]
     (plain-or-normalized (str/replace (rt/host-string s) (str old) (str new)) s old new))
   "pad_end"     ^{:signatures [{:params [{:name "pad" :type "String"}
                                          {:name "count" :type "Integer"}]
                                 :return-type "String"}]}
   (fn [s pad len & _]
     (let [len (long len) n (rt/str-length s)]
       (if (>= n len) s (plain-or-normalized (str (rt/host-string s) (apply str (repeat (- len n) (str pad)))) s pad))))
   "pad_start"   ^{:signatures [{:params [{:name "pad" :type "String"}
                                          {:name "count" :type "Integer"}]
                                 :return-type "String"}]}
   (fn [s pad len & _]
     (let [len (long len) n (rt/str-length s)]
       (if (>= n len) s (plain-or-normalized (str (apply str (repeat (- len n) (str pad))) (rt/host-string s)) s pad))))
   "replicate"   ^{:signatures [{:params [{:name "n" :type "Integer"}] :return-type "String"}]}
   (fn [s n & _] (plain-or-normalized (apply str (repeat (nex-int->number n) (rt/host-string s))) s))
   "char_at"     ^{:signatures [{:params [{:name "index" :type "Integer"}] :return-type "Char"}]}
   (fn [s idx & _]
     (let [i (long idx)]
       ;; Out of range is an error, as for an Array, not a nil Char.
       (string-index-check s i)
       (rt/str-char-at s i)))
   "chars"       ^{:signatures [{:params []
                                 :return-type {:base-type "Array" :type-params ["Char"]}}]}
   (fn [s & _] (nex-array-from (rt/str-chars s)))
   "to_bytes"    ^{:signatures [{:params []
                                 :return-type {:base-type "Array" :type-params ["Byte"]}}]}
   (fn [s & _]
     (rt/bytes->byte-array (rt/utf8-encode-strict (rt/host-string s))))
   "split"       ^{:signatures [{:params [{:name "delimiter" :type "String"}]
                                 :return-type {:base-type "Array" :type-params ["String"]}}]}
   (fn [s delim & _]
     (let [parts (str/split (rt/host-string s) (re-pattern (str delim)))]
       (nex-array-from (if (string? s) parts (map rt/->nex-string parts)))))
   "join"        ^{:signatures [{:params [{:name "parts" :type {:base-type "Array" :type-params ["String"]}}]
                                 :return-type "String"}]}
   (fn [s arr & _]
     (let [parts (seq arr)]
       (apply plain-or-normalized (str/join (rt/host-string s) (map str parts)) s parts)))
   ;; String operator methods
   "plus"        (fn [s other & [ctx]]
                   (rt/str-concat s (if ctx
                                      (concat-string-value ctx other)
                                      (rt/->nex-string (nex-format-value other)))))
   "equals"      (fn [s other & _] (= s other))
   "not_equals"  (fn [s other & _] (not= s other))
   "less_than"   (fn [s other & _] (neg? (rt/str-compare s other)))
   "less_than_or_equal" (fn [s other & _] (<= (rt/str-compare s other) 0))
   "greater_than" (fn [s other & _] (pos? (rt/str-compare s other)))
   "greater_than_or_equal" (fn [s other & _] (>= (rt/str-compare s other) 0))
   "compare"     (fn [s other & _] (nex-compare s other))
   "hash"        (fn [s & _] (hash s))
   ;; A String iterates over its Chars, exactly as Array/Map/Set iterate over
   ;; their elements — see register-string-methods! for why this is declared
   ;; explicitly rather than through the universal "Any" fallback. The cursor
   ;; keeps the UTF-16 offset of its character, so each step is O(1) in
   ;; either form.
   "cursor"      ^{:signatures [{:params [] :return-type {:base-type "Cursor" :type-params ["Char"]}}]}
   (fn [s & _]
     {:nex-builtin-type :StringCursor
      :source (rt/host-string s)
      :index (atom 0)})})

(defn- int-can-add?
  "True when A + B is within the Integer range. The wrapped sum overflowed
   exactly when it differs in sign from both operands."
  [a b]
  (let [a (long a) b (long b) r (unchecked-add a b)]
    (not (neg? (bit-and (bit-xor a r) (bit-xor b r))))))

(defn- int-can-subtract?
  "True when A - B is within the Integer range. The wrapped difference
   overflowed exactly when the operands differ in sign and it differs in sign
   from A."
  [a b]
  (let [a (long a) b (long b) r (unchecked-subtract a b)]
    (not (neg? (bit-and (bit-xor a b) (bit-xor a r))))))

(defn- int-can-multiply?
  "True when A * B is within the Integer range: the high 64 bits of the
   128-bit product are just the sign of its low 64."
  [a b]
  (let [a (long a) b (long b)]
    (== (Math/multiplyHigh a b) (bit-shift-right (unchecked-multiply a b) 63))))

(def integer-type-methods
  {"to_string"         ^{:signatures [{:params [] :return-type "String"}
                                       {:params [{:name "base" :type "Integer"}] :return-type "String"}]}
   (fn [n & [base]]
     (if (some? base)
       (if (contains? #{2 8 10 16} base)
         (Long/toString (long n) (int base))
         (throw (ex-info (str "Integer.to_string: base must be 2, 8, 10, or 16, got " base)
                         {:base base})))
       (str n)))
   ;; The typechecker has always accepted these three (they're registered
   ;; alongside every other Integer method), but the runtime table never
   ;; defined them — n.to_real() and kin failed with "Method not found",
   ;; not a type error. to_integer/to_integer64 are identity: an Integer is
   ;; already the language's one 64-bit integer type.
   "to_integer"        ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [n & _] n)
   "to_integer64"      ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [n & _] n)
   "to_real"           ^{:signatures [{:params [] :return-type "Real"}]}
   (fn [n & _] (->nex-real n))
   "abs"               ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [n & _] (if (neg? n) (nex-int-neg n) n))
   "min"               ^{:signatures [{:params [{:name "other" :type "Integer"}]
                                       :return-type "Integer"}]}
   (fn [n other & _] (if (pos? (nex-numeric-compare n other)) other n))
   "max"               ^{:signatures [{:params [{:name "other" :type "Integer"}]
                                       :return-type "Integer"}]}
   (fn [n other & _] (if (neg? (nex-numeric-compare n other)) other n))
   "pick"              ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [n & _] (->nex-integer (rand-int (nex-int->number n))))
   ;; Whether the operator would succeed: `a.can_add(b)` is true exactly when
   ;; `a + b` does not raise Arithmetic_Overflow, so a precondition can say
   ;; so without writing the bound out (and without overflowing itself).
   "can_add"           ^{:signatures [{:params [{:name "other" :type "Integer"}]
                                       :return-type "Boolean"}]}
   (fn [n other & _] (int-can-add? n other))
   "can_subtract"      ^{:signatures [{:params [{:name "other" :type "Integer"}]
                                       :return-type "Boolean"}]}
   (fn [n other & _] (int-can-subtract? n other))
   "can_multiply"      ^{:signatures [{:params [{:name "other" :type "Integer"}]
                                       :return-type "Boolean"}]}
   (fn [n other & _] (int-can-multiply? n other))
   "bitwise_left_shift" ^{:signatures [{:params [{:name "n" :type "Integer"}]
                                        :return-type "Integer"}]}
   (fn [n shift & _] (nex-bitwise-left-shift n shift))
   "bitwise_right_shift" ^{:signatures [{:params [{:name "n" :type "Integer"}]
                                         :return-type "Integer"}]}
   (fn [n shift & _] (nex-bitwise-right-shift n shift))
   "bitwise_logical_right_shift" ^{:signatures [{:params [{:name "n" :type "Integer"}]
                                                 :return-type "Integer"}]}
   (fn [n shift & _] (nex-bitwise-logical-right-shift n shift))
   "bitwise_rotate_left" ^{:signatures [{:params [{:name "n" :type "Integer"}]
                                         :return-type "Integer"}]}
   (fn [n shift & _] (nex-bitwise-rotate-left n shift))
   "bitwise_rotate_right" ^{:signatures [{:params [{:name "n" :type "Integer"}]
                                          :return-type "Integer"}]}
   (fn [n shift & _] (nex-bitwise-rotate-right n shift))
   "bitwise_is_set"    ^{:signatures [{:params [{:name "n" :type "Integer"}]
                                       :return-type "Boolean"}]}
   (fn [n idx & _] (nex-bitwise-is-set n idx))
   "bitwise_set"       ^{:signatures [{:params [{:name "n" :type "Integer"}]
                                       :return-type "Integer"}]}
   (fn [n idx & _] (nex-bitwise-set n idx))
   "bitwise_unset"     ^{:signatures [{:params [{:name "n" :type "Integer"}]
                                       :return-type "Integer"}]}
   (fn [n idx & _] (nex-bitwise-unset n idx))
   "bitwise_and"       ^{:signatures [{:params [{:name "x" :type "Integer"}]
                                       :return-type "Integer"}]}
   (fn [n other & _] (nex-bitwise-and n other))
   "bitwise_or"        ^{:signatures [{:params [{:name "x" :type "Integer"}]
                                       :return-type "Integer"}]}
   (fn [n other & _] (nex-bitwise-or n other))
   "bitwise_xor"       ^{:signatures [{:params [{:name "x" :type "Integer"}]
                                       :return-type "Integer"}]}
   (fn [n other & _] (nex-bitwise-xor n other))
   "bitwise_not"       ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [n & _] (nex-bitwise-not n))
   ;; Arithmetic operator methods (64-bit checked, matching the operators)
   "plus"              ^{:signatures [{:params [{:name "other" :type "Integer"}]
                                       :return-type "Integer"}]}
   (fn [n other & _] (nex-int-add n other))
   "minus"             ^{:signatures [{:params [{:name "other" :type "Integer"}]
                                       :return-type "Integer"}]}
   (fn [n other & _] (nex-int-sub n other))
   "times"             ^{:signatures [{:params [{:name "other" :type "Integer"}]
                                       :return-type "Integer"}]}
   (fn [n other & _] (nex-int-mul n other))
   ;; divided_by is typed to return Real, so it is real division on both hosts.
   "divided_by"        ^{:signatures [{:params [{:name "other" :type "Integer"}]
                                       :return-type "Real"}]}
   (fn [n other & _] (/ (double n) (double other)))
   ;; Comparison operator methods
   "equals"            ^{:signatures [{:params [{:name "other" :type "Any"}]
                                       :return-type "Boolean"}]}
   (fn [n other & _] (nex-numeric-equals? n other))
   "not_equals"        ^{:signatures [{:params [{:name "other" :type "Any"}]
                                       :return-type "Boolean"}]}
   (fn [n other & _] (not (nex-numeric-equals? n other)))
   "less_than"         ^{:signatures [{:params [{:name "other" :type "Any"}]
                                       :return-type "Boolean"}]}
   (fn [n other & _] (neg? (nex-numeric-compare n other)))
   "less_than_or_equal" ^{:signatures [{:params [{:name "other" :type "Any"}]
                                        :return-type "Boolean"}]}
   (fn [n other & _] (not (pos? (nex-numeric-compare n other))))
   "greater_than"      ^{:signatures [{:params [{:name "other" :type "Any"}]
                                       :return-type "Boolean"}]}
   (fn [n other & _] (pos? (nex-numeric-compare n other)))
   "greater_than_or_equal" ^{:signatures [{:params [{:name "other" :type "Any"}]
                                           :return-type "Boolean"}]}
   (fn [n other & _] (not (neg? (nex-numeric-compare n other))))
   "to_char"           ^{:signatures [{:params [] :return-type "Char"}]}
   (fn [n & _] (rt/->nex-char n))
   "to_byte"           ^{:signatures [{:params [] :return-type "Byte"}]}
   (fn [n & _] (rt/->nex-byte n))
   "to_integer16"      ^{:signatures [{:params [] :return-type "Integer16"}]}
   (fn [n & _] (rt/->nex-int16 n))
   "to_integer32"      ^{:signatures [{:params [] :return-type "Integer32"}]}
   (fn [n & _] (rt/->nex-int32 n))
   "compare"           (fn [n other & _] (nex-compare n other))
   "hash"              (fn [n & _] (hash n))})

;; Byte is an unsigned 8-bit value (0..255) boxed as a java.lang.Short (see
;; rt/nex-byte?). Bitwise methods work on 8 bits and return a Byte, unlike
;; Integer's 32-bit bitwise semantics. Arithmetic operators are not methods
;; here: `+ - * / % ^` on a Byte promote to Integer, like Integer/Real mixing.
(defn- byte-bits [b] (bit-and (long b) 0xFF))

(defn- byte-shift-count [n]
  (let [n (long n)]
    (when (neg? n)
      (throw (ex-info (str "Byte shift count must be non-negative, got " n) {:count n})))
    ;; Anything >= 8 already shifts every bit out; clamping also keeps the host's
    ;; own shift (which masks the count mod 64) from wrapping a huge count.
    (min n 8)))

(defn- byte-bit-index [n]
  (let [n (long n)]
    (when-not (<= 0 n 7)
      (throw (ex-info (str "Byte bit index must be in range 0..7, got " n) {:index n})))
    n))

(defn- byte-result [n] (rt/->nex-byte (bit-and (long n) 0xFF)))

(def byte-type-methods
  {"to_string"         ^{:signatures [{:params [] :return-type "String"}
                                      {:params [{:name "base" :type "Integer"}] :return-type "String"}]}
   (fn [b & [base]]
     (if (some? base)
       (if (contains? #{2 8 10 16} base)
         (Long/toString (byte-bits b) (int base))
         (throw (ex-info (str "Byte.to_string: base must be 2, 8, 10, or 16, got " base)
                         {:base base})))
       (str (byte-bits b))))
   "to_integer"        ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [b & _] (->nex-integer (byte-bits b)))
   "to_char"           ^{:signatures [{:params [] :return-type "Char"}]}
   (fn [b & _] (rt/make-char (byte-bits b)))
   "to_hex"            ^{:signatures [{:params [] :return-type "String"}]}
   (fn [b & _] (format "%02x" (byte-bits b)))
   "to_integer16"      ^{:signatures [{:params [] :return-type "Integer16"}]}
   (fn [b & _] (rt/->nex-int16 (byte-bits b)))
   "to_integer32"      ^{:signatures [{:params [] :return-type "Integer32"}]}
   (fn [b & _] (rt/->nex-int32 (byte-bits b)))
   "min"               ^{:signatures [{:params [{:name "other" :type "Byte"}] :return-type "Byte"}]}
   (fn [b other & _] (byte-result (min (byte-bits b) (byte-bits other))))
   "max"               ^{:signatures [{:params [{:name "other" :type "Byte"}] :return-type "Byte"}]}
   (fn [b other & _] (byte-result (max (byte-bits b) (byte-bits other))))
   ;; Whether the result of the operator, an Integer, fits back in a Byte:
   ;; true exactly when `(a + b).to_byte` would not raise.
   "can_add"           ^{:signatures [{:params [{:name "other" :type "Byte"}] :return-type "Boolean"}]}
   (fn [b other & _] (<= (+ (byte-bits b) (byte-bits other)) 255))
   "can_subtract"      ^{:signatures [{:params [{:name "other" :type "Byte"}] :return-type "Boolean"}]}
   (fn [b other & _] (>= (byte-bits b) (byte-bits other)))
   "can_multiply"      ^{:signatures [{:params [{:name "other" :type "Byte"}] :return-type "Boolean"}]}
   (fn [b other & _] (<= (* (byte-bits b) (byte-bits other)) 255))
   "bitwise_left_shift" ^{:signatures [{:params [{:name "n" :type "Integer"}] :return-type "Byte"}]}
   (fn [b n & _] (byte-result (bit-shift-left (byte-bits b) (byte-shift-count n))))
   ;; A Byte is never negative, so the arithmetic and logical right shifts agree.
   "bitwise_right_shift" ^{:signatures [{:params [{:name "n" :type "Integer"}] :return-type "Byte"}]}
   (fn [b n & _] (byte-result (bit-shift-right (byte-bits b) (byte-shift-count n))))
   "bitwise_logical_right_shift" ^{:signatures [{:params [{:name "n" :type "Integer"}] :return-type "Byte"}]}
   (fn [b n & _] (byte-result (bit-shift-right (byte-bits b) (byte-shift-count n))))
   "bitwise_rotate_left" ^{:signatures [{:params [{:name "n" :type "Integer"}] :return-type "Byte"}]}
   (fn [b n & _]
     (let [v (byte-bits b)
           k (mod (long n) 8)]
       (byte-result (bit-or (bit-shift-left v k) (bit-shift-right v (- 8 k))))))
   "bitwise_rotate_right" ^{:signatures [{:params [{:name "n" :type "Integer"}] :return-type "Byte"}]}
   (fn [b n & _]
     (let [v (byte-bits b)
           k (mod (long n) 8)]
       (byte-result (bit-or (bit-shift-right v k) (bit-shift-left v (- 8 k))))))
   "bitwise_is_set"    ^{:signatures [{:params [{:name "n" :type "Integer"}] :return-type "Boolean"}]}
   (fn [b n & _] (not (zero? (bit-and (byte-bits b) (bit-shift-left 1 (byte-bit-index n))))))
   "bitwise_set"       ^{:signatures [{:params [{:name "n" :type "Integer"}] :return-type "Byte"}]}
   (fn [b n & _] (byte-result (bit-or (byte-bits b) (bit-shift-left 1 (byte-bit-index n)))))
   "bitwise_unset"     ^{:signatures [{:params [{:name "n" :type "Integer"}] :return-type "Byte"}]}
   (fn [b n & _] (byte-result (bit-and (byte-bits b) (bit-not (bit-shift-left 1 (byte-bit-index n))))))
   "bitwise_and"       ^{:signatures [{:params [{:name "x" :type "Byte"}] :return-type "Byte"}]}
   (fn [b other & _] (byte-result (bit-and (byte-bits b) (byte-bits other))))
   "bitwise_or"        ^{:signatures [{:params [{:name "x" :type "Byte"}] :return-type "Byte"}]}
   (fn [b other & _] (byte-result (bit-or (byte-bits b) (byte-bits other))))
   "bitwise_xor"       ^{:signatures [{:params [{:name "x" :type "Byte"}] :return-type "Byte"}]}
   (fn [b other & _] (byte-result (bit-xor (byte-bits b) (byte-bits other))))
   "bitwise_not"       ^{:signatures [{:params [] :return-type "Byte"}]}
   (fn [b & _] (byte-result (- 255 (byte-bits b))))
   ;; A Byte equals only another Byte of the same value; an Integer 65 is not
   ;; the Byte 65, matching the operator `=`, which rejects mixing the two.
   "equals"            ^{:signatures [{:params [{:name "other" :type "Any"}] :return-type "Boolean"}]}
   (fn [b other & _] (and (rt/nex-byte? other) (= (byte-bits b) (byte-bits other))))
   "not_equals"        ^{:signatures [{:params [{:name "other" :type "Any"}] :return-type "Boolean"}]}
   (fn [b other & _] (not (and (rt/nex-byte? other) (= (byte-bits b) (byte-bits other)))))
   "compare"           (fn [b other & _] (nex-compare (byte-bits b) (byte-bits other)))
   "hash"              (fn [b & _] (hash (byte-bits b)))})

;; Integer16 / Integer32: signed fixed-width integers (see rt/nex-int16?). Like
;; Byte, arithmetic operators on them promote to Integer, so these tables hold
;; only conversions, bitwise operations (which work on, and wrap to, the type's
;; own width) and comparison.
(defn- sized-int-methods
  "Method table for a signed BITS-wide integer type. TYPE-NAME is its Nex name,
   WRAP builds a value of it from a long already known to be in range, and
   IS-TYPE? recognizes one."
  [type-name bits wrap is-type?]
  (let [mask (dec (bit-shift-left 1 bits))
        sign-bit (bit-shift-left 1 (dec bits))
        ;; The signed value of the low BITS bits of x.
        signed (fn [x] (let [u (bit-and (long x) mask)]
                         (if (zero? (bit-and u sign-bit)) u (- u (bit-shift-left 1 bits)))))
        val (fn [x] (long (rt/sized->long x)))
        bits-of (fn [x] (bit-and (val x) mask))
        result (fn [x] (wrap (signed x)))
        shift-count (fn [n]
                      (let [n (long n)]
                        (when (neg? n)
                          (throw (ex-info (str type-name " shift count must be non-negative, got " n)
                                          {:count n})))
                        (min n bits)))
        bit-index (fn [n]
                    (let [n (long n)]
                      (when-not (<= 0 n (dec bits))
                        (throw (ex-info (str type-name " bit index must be in range 0.." (dec bits) ", got " n)
                                        {:index n})))
                      n))
        min-value (- sign-bit)
        max-value (dec sign-bit)]
    {"to_string"         ^{:signatures [{:params [] :return-type "String"}
                                        {:params [{:name "base" :type "Integer"}] :return-type "String"}]}
     (fn [x & [base]]
       (if (some? base)
         (if (contains? #{2 8 10 16} base)
           (Long/toString (val x) (int base))
           (throw (ex-info (str type-name ".to_string: base must be 2, 8, 10, or 16, got " base)
                           {:base base})))
         (str (val x))))
     "to_integer"        ^{:signatures [{:params [] :return-type "Integer"}]}
     (fn [x & _] (->nex-integer (val x)))
     "to_byte"           ^{:signatures [{:params [] :return-type "Byte"}]}
     (fn [x & _] (rt/->nex-byte (val x)))
     "to_integer16"      ^{:signatures [{:params [] :return-type "Integer16"}]}
     (fn [x & _] (rt/->nex-int16 (val x)))
     "to_integer32"      ^{:signatures [{:params [] :return-type "Integer32"}]}
     (fn [x & _] (rt/->nex-int32 (val x)))
     "abs"               ^{:signatures [{:params [] :return-type type-name}]}
     (fn [x & _]
       (let [v (val x)]
         (when (= v min-value)
           (throw (ex-info (str type-name ".abs: " v " has no positive counterpart") {:value v :builtin-kind "Arithmetic_Overflow"})))
         (wrap (Math/abs (long v)))))
     "min"               ^{:signatures [{:params [{:name "other" :type type-name}] :return-type type-name}]}
     (fn [x other & _] (wrap (min (val x) (val other))))
     "max"               ^{:signatures [{:params [{:name "other" :type type-name}] :return-type type-name}]}
     (fn [x other & _] (wrap (max (val x) (val other))))
     ;; Whether the result of the operator, an Integer (exact: both operands
     ;; are at most 32 bits), fits back in this type: true exactly when
     ;; converting it back (`to_integer16`/`to_integer32`) would not raise.
     "can_add"           ^{:signatures [{:params [{:name "other" :type type-name}] :return-type "Boolean"}]}
     (fn [x other & _] (<= min-value (+ (val x) (val other)) max-value))
     "can_subtract"      ^{:signatures [{:params [{:name "other" :type type-name}] :return-type "Boolean"}]}
     (fn [x other & _] (<= min-value (- (val x) (val other)) max-value))
     "can_multiply"      ^{:signatures [{:params [{:name "other" :type type-name}] :return-type "Boolean"}]}
     (fn [x other & _] (<= min-value (* (val x) (val other)) max-value))
     "bitwise_left_shift" ^{:signatures [{:params [{:name "n" :type "Integer"}] :return-type type-name}]}
     (fn [x n & _] (result (bit-shift-left (bits-of x) (shift-count n))))
     ;; Arithmetic: the sign bit is copied in.
     "bitwise_right_shift" ^{:signatures [{:params [{:name "n" :type "Integer"}] :return-type type-name}]}
     (fn [x n & _] (wrap (bit-shift-right (val x) (shift-count n))))
     ;; Logical: zeros are shifted in.
     "bitwise_logical_right_shift" ^{:signatures [{:params [{:name "n" :type "Integer"}] :return-type type-name}]}
     (fn [x n & _] (result (bit-shift-right (bits-of x) (shift-count n))))
     "bitwise_rotate_left" ^{:signatures [{:params [{:name "n" :type "Integer"}] :return-type type-name}]}
     (fn [x n & _]
       (let [u (bits-of x) k (mod (long n) bits)]
         (result (bit-or (bit-shift-left u k) (bit-shift-right u (- bits k))))))
     "bitwise_rotate_right" ^{:signatures [{:params [{:name "n" :type "Integer"}] :return-type type-name}]}
     (fn [x n & _]
       (let [u (bits-of x) k (mod (long n) bits)]
         (result (bit-or (bit-shift-right u k) (bit-shift-left u (- bits k))))))
     "bitwise_is_set"    ^{:signatures [{:params [{:name "n" :type "Integer"}] :return-type "Boolean"}]}
     (fn [x n & _] (not (zero? (bit-and (bits-of x) (bit-shift-left 1 (bit-index n))))))
     "bitwise_set"       ^{:signatures [{:params [{:name "n" :type "Integer"}] :return-type type-name}]}
     (fn [x n & _] (result (bit-or (bits-of x) (bit-shift-left 1 (bit-index n)))))
     "bitwise_unset"     ^{:signatures [{:params [{:name "n" :type "Integer"}] :return-type type-name}]}
     (fn [x n & _] (result (bit-and (bits-of x) (bit-not (bit-shift-left 1 (bit-index n))))))
     "bitwise_and"       ^{:signatures [{:params [{:name "x" :type type-name}] :return-type type-name}]}
     (fn [x other & _] (result (bit-and (bits-of x) (bits-of other))))
     "bitwise_or"        ^{:signatures [{:params [{:name "x" :type type-name}] :return-type type-name}]}
     (fn [x other & _] (result (bit-or (bits-of x) (bits-of other))))
     "bitwise_xor"       ^{:signatures [{:params [{:name "x" :type type-name}] :return-type type-name}]}
     (fn [x other & _] (result (bit-xor (bits-of x) (bits-of other))))
     "bitwise_not"       ^{:signatures [{:params [] :return-type type-name}]}
     (fn [x & _] (result (bit-not (val x))))
     ;; Equal only to its own type and value, like the operator `=`.
     "equals"            ^{:signatures [{:params [{:name "other" :type "Any"}] :return-type "Boolean"}]}
     (fn [x other & _] (and (is-type? other) (= (val x) (val other))))
     "not_equals"        ^{:signatures [{:params [{:name "other" :type "Any"}] :return-type "Boolean"}]}
     (fn [x other & _] (not (and (is-type? other) (= (val x) (val other)))))
     "compare"           (fn [x other & _] (nex-compare (val x) (val other)))
     "hash"              (fn [x & _] (hash (val x)))}))

(def integer16-type-methods
  (sized-int-methods "Integer16" 16 #(rt/->nex-int16 %) rt/nex-int16?))

(def integer32-type-methods
  (sized-int-methods "Integer32" 32 #(rt/->nex-int32 %) rt/nex-int32?))

(defn- real->integer-checked
  "D (already rounded by OP) as an Integer, raising where there is none: NaN,
   an infinity, or a value outside the Integer range."
  [op d]
  (let [d (double d)]
    (when-not (and (>= d -9.223372036854775808E18) (< d 9.223372036854775808E18))
      (throw (ex-info (str "Real." op ": " d " has no Integer value")
                      {:op op :value d})))
    (->nex-integer (long d))))

(defn- real-log2
  "log2 exact on powers of two (log(8)/log(2) is not quite 3)."
  [d]
  (let [r (/ (Math/log d) (Math/log 2.0))
        k (Math/rint r)]
    (if (and (Double/isFinite k) (== d (Math/pow 2.0 k))) k r)))

(defmacro ^:private real-fn
  "A no-argument Real -> Real method backed by F. The signature goes on the
   `fn` form, as the reader's ^{...} does for the other methods, so the
   function carries it itself: `with-meta` on a function wraps it in one
   that calls it through `applyTo`, which made every call build a seq."
  [f]
  (with-meta `(fn [n# & _#] (~f (double n#)))
    {:signatures [{:params [] :return-type "Real"}]}))

(def real-type-methods
  {"to_string"         ^{:signatures [{:params [] :return-type "String"}]}
   (fn [n & _] (str n))
   "abs"               ^{:signatures [{:params [] :return-type "Real"}]}
   (fn [n & _] (nex-abs n))
   "min"               ^{:signatures [{:params [{:name "other" :type "Real"}] :return-type "Real"}]}
   (fn [n other & _] (min (->nex-real n) (->nex-real other)))
   "max"               ^{:signatures [{:params [{:name "other" :type "Real"}] :return-type "Real"}]}
   (fn [n other & _] (max (->nex-real n) (->nex-real other)))
   ;; Rounding to an Integer raises when there is no Integer to give: NaN, an
   ;; infinity, or a value out of range. (`round` used to be Java's bare
   ;; Math.round, which makes NaN 0 and saturates.) Halves round up, as
   ;; Math.round does: 2.5 -> 3, -2.5 -> -2. The range check runs on the
   ;; unrounded value; Math.round is exact for every double inside it.
   "round"             ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [n & _] (let [d (double n)]
                 (real->integer-checked "round" d)
                 (->nex-integer (nex-round d))))
   "floor"             ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [n & _] (real->integer-checked "floor" (Math/floor (double n))))
   "ceiling"           ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [n & _] (real->integer-checked "ceiling" (Math/ceil (double n))))
   "truncate"          ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [n & _] (let [d (double n)]
                 (real->integer-checked "truncate" (if (neg? d) (Math/ceil d) (Math/floor d)))))
   ;; Powers, logarithms and trigonometry. All follow IEEE-754 like Real
   ;; division: an input outside the domain gives NaN or an infinity
   ;; ((-1.0).sqrt is NaN, 0.0.log is -Infinity), never an exception.
   "sqrt"              (real-fn Math/sqrt)
   "cbrt"              (real-fn Math/cbrt)
   "exp"               (real-fn Math/exp)
   "log"               (real-fn Math/log)
   "log10"             (real-fn Math/log10)
   "log2"              (real-fn real-log2)
   "power"             ^{:signatures [{:params [{:name "exponent" :type "Real"}] :return-type "Real"}]}
   (fn [n exponent & _] (Math/pow (double n) (double exponent)))
   "sin"               (real-fn Math/sin)
   "sinh"              (real-fn Math/sinh)
   "cosh"              (real-fn Math/cosh)
   "tanh"              (real-fn Math/tanh)
   "cos"               (real-fn Math/cos)
   "tan"               (real-fn Math/tan)
   "asin"              (real-fn Math/asin)
   "acos"              (real-fn Math/acos)
   "atan"              (real-fn Math/atan)
   ;; y.atan2(x): the angle of the point (x, y), in -PI..PI.
   "atan2"             ^{:signatures [{:params [{:name "x" :type "Real"}] :return-type "Real"}]}
   (fn [y x & _] (Math/atan2 (double y) (double x)))
   "to_radians"        (real-fn Math/toRadians)
   "to_degrees"        (real-fn Math/toDegrees)
   ;; -1.0, 0.0 or 1.0 (keeping -0.0 and NaN as they are).
   "sign"              (real-fn Math/signum)
   "clamp"             ^{:signatures [{:params [{:name "low" :type "Real"} {:name "high" :type "Real"}]
                                       :return-type "Real"}]}
   (fn [n low high & _]
     (let [low (double low) high (double high)]
       (when-not (<= low high)
         (throw (ex-info (str "Real.clamp: low " low " is not <= high " high)
                         {:low low :high high})))
       (Math/min high (Math/max low (double n)))))
   ;; sqrt(this^2 + other^2) without intermediate overflow.
   "hypot"             ^{:signatures [{:params [{:name "other" :type "Real"}] :return-type "Real"}]}
   (fn [n other & _] (Math/hypot (double n) (double other)))
   "to_fixed"          ^{:signatures [{:params [{:name "places" :type "Integer"}]
                                       :return-type "Real"}]}
   (fn [n places & _]
     (let [places (nex-int->number places)]
       (double (.setScale (bigdec n) (int places) java.math.RoundingMode/HALF_UP))))
   ;; The value as text with exactly `places` digits after the point, rounded
   ;; half-up like to_fixed, and never in E notation: 2.5.format(3) is "2.500".
   "format"            ^{:signatures [{:params [{:name "places" :type "Integer"}]
                                       :return-type "String"}]}
   (fn [n places & _]
     (let [places (nex-int->number places)
           d (double n)]
       (when (neg? places)
         (throw (ex-info (str "Real.format: places must be >= 0, got " places)
                         {:places places})))
       (cond
         (Double/isNaN d) "NaN"
         (Double/isInfinite d) (if (pos? d) "Infinity" "-Infinity")
         :else (.toPlainString (.setScale (bigdec d) (int places)
                                          java.math.RoundingMode/HALF_UP)))))
   ;; IEEE-754 inspection: with Real division now honestly IEEE, these let
   ;; callers detect the special values it can produce (see NUMERIC_TOWER.md).
   "is_nan"            ^{:signatures [{:params [] :return-type "Boolean"}]}
   (fn [n & _] (Double/isNaN (double n)))
   "is_infinite"       ^{:signatures [{:params [] :return-type "Boolean"}]}
   (fn [n & _] (Double/isInfinite (double n)))
   "is_finite"         ^{:signatures [{:params [] :return-type "Boolean"}]}
   (fn [n & _] (and (not (Double/isNaN (double n)))
                    (not (Double/isInfinite (double n)))))
   ;; Arithmetic operator methods
   "plus"              ^{:signatures [{:params [{:name "other" :type "Real"}] :return-type "Real"}]}
   (fn [n other & _] (+ n other))
   "minus"             ^{:signatures [{:params [{:name "other" :type "Real"}] :return-type "Real"}]}
   (fn [n other & _] (- n other))
   "times"             ^{:signatures [{:params [{:name "other" :type "Real"}] :return-type "Real"}]}
   (fn [n other & _] (* n other))
   ;; IEEE division (see the boxed-double note on the "/" operator).
   "divided_by"        ^{:signatures [{:params [{:name "other" :type "Real"}] :return-type "Real"}]}
   (fn [n other & _] (/ (double n) (double other)))
   ;; Comparison operator methods
   "equals"            ^{:signatures [{:params [{:name "other" :type "Any"}]
                                       :return-type "Boolean"}]}
   (fn [n other & _] (= n other))
   "not_equals"        ^{:signatures [{:params [{:name "other" :type "Any"}]
                                       :return-type "Boolean"}]}
   (fn [n other & _] (not= n other))
   "less_than"         ^{:signatures [{:params [{:name "other" :type "Any"}]
                                       :return-type "Boolean"}]}
   (fn [n other & _] (< n other))
   "less_than_or_equal" ^{:signatures [{:params [{:name "other" :type "Any"}]
                                        :return-type "Boolean"}]}
   (fn [n other & _] (<= n other))
   "greater_than"      ^{:signatures [{:params [{:name "other" :type "Any"}]
                                       :return-type "Boolean"}]}
   (fn [n other & _] (> n other))
   "greater_than_or_equal" ^{:signatures [{:params [{:name "other" :type "Any"}]
                                           :return-type "Boolean"}]}
   (fn [n other & _] (>= n other))
   "compare"           (fn [n other & _] (nex-compare n other))
   "hash"              (fn [n & _] (hash n))})

(def char-type-methods
  {"to_string"   ^{:signatures [{:params [] :return-type "String"}]}
   (fn [c & _] (str c))
   "to_upper"    ^{:signatures [{:params [] :return-type "String"}]}
   (fn [c & _] (str/upper-case (str c)))
   "to_lower"    ^{:signatures [{:params [] :return-type "String"}]}
   (fn [c & _] (str/lower-case (str c)))
   "to_integer"  ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [c & _] (rt/char-code c))
   "is_whitespace" ^{:signatures [{:params [] :return-type "Boolean"}]}
   (fn [c & _] (Character/isWhitespace (int (rt/char-code c))))
   "compare"     (fn [c other & _] (nex-compare c other))
   "hash"        (fn [c & _] (hash c))})

(def boolean-type-methods
  {"to_string"   (fn [b & _] (str b))
   ;; Boolean operator methods
   "and"         (fn [b other & _] (and b other))
   "or"          (fn [b other & _] (or b other))
   "not"         (fn [b & _] (not b))
   "equals"      (fn [b other & _] (= b other))
   "not_equals"  (fn [b other & _] (not= b other))
   "compare"     (fn [b other & _] (nex-compare b other))
   "hash"        (fn [b & _] (hash b))})

(def array-type-methods
  {"get"         ^{:returns :element :signatures [{:params [{:name "index" :type "Integer"}]
                                                   :return-type "T"}]}
   (fn [arr index & _] (nex-array-get arr index))
   "add"         ^{:returns "Void" :signatures [{:params [{:name "value" :type "T"}]
                                                 :return-type "Void"}]}
   (fn [arr value & _] (nex-array-add arr value))
   "add_at"      ^{:returns "Void"
                   :signatures [{:params [{:name "index" :type "Integer"}
                                          {:name "value" :type "T"}]
                                 :return-type "Void"}]}
   (fn [arr index value & _] (nex-array-add-at arr index value))
   "put"         ^{:returns "Void"} (fn [arr index value & _] (nex-array-set arr index value))
   "set"         ^{:returns "Void"
                   :signatures [{:params [{:name "index" :type "Integer"}
                                          {:name "value" :type "T"}]
                                 :return-type "Void"}]}
   (fn [arr index value & _] (nex-array-set arr index value))
   "length"      ^{:returns "Integer" :signatures [{:params [] :return-type "Integer"}]}
   (fn [arr & _] (->nex-integer (nex-array-size arr)))
   "is_empty"    ^{:returns "Boolean" :signatures [{:params [] :return-type "Boolean"}]}
   (fn [arr & _] (nex-array-empty? arr))
   ;; A trailing ctx is supplied by call-builtin-method so element membership
   ;; can honour a user-defined `equals` override (see object-equals-override).
   "contains"    ^{:returns "Boolean" :signatures [{:params [{:name "elem" :type "T"}]
                                                    :return-type "Boolean"}]}
   (fn [arr elem & rest] (nex-array-contains-value? (first rest) arr elem))
   "index_of"    ^{:returns "Integer" :signatures [{:params [{:name "elem" :type "T"}]
                                                    :return-type "Integer"}]}
   (fn [arr elem & rest]
     (let [idx (nex-array-index-of-value (first rest) arr elem)]
       (->nex-integer (if (>= idx 0) idx -1))))
   "remove"      ^{:returns "Void" :signatures [{:params [{:name "index" :type "Integer"}]
                                                 :return-type "Void"}]}
   (fn [arr idx & _] (nex-array-remove arr idx))
   "reverse"     ^{:returns :self :signatures [{:params []
                                                :return-type {:base-type "Array" :type-params ["T"]}}]}
   (fn [arr & _] (nex-array-reverse arr))
   "sort"        ^{:returns :self
                   :signatures [{:params [] :return-type {:base-type "Array" :type-params ["T"]}}
                                {:params [{:name "compareFn" :type "Function"}]
                                 :return-type {:base-type "Array" :type-params ["T"]}}]}
   (fn [arr & args]
     (let [ctx (last args)
           method-args (butlast args)]
       (case (count method-args)
         0 (nex-array-sort-with-ctx ctx arr)
         1 (nex-array-sort-with-ctx ctx arr (first method-args))
         (throw (ex-info "Method sort expects 0 or 1 arguments"
                         {:target arr :method "sort" :actual (count method-args)})))))
   "slice"       ^{:returns :self
                   :signatures [{:params [{:name "start" :type "Integer"}
                                          {:name "end" :type "Integer"}]
                                 :return-type {:base-type "Array" :type-params ["T"]}}]}
   (fn [arr start end & _] (nex-array-slice arr start end))
   "take"        ^{:returns :self
                   :signatures [{:params [{:name "n" :type "Integer"}]
                                 :return-type {:base-type "Array" :type-params ["T"]}}]}
   (fn [arr n & _] (nex-array-take arr n))
   "drop"        ^{:returns :self
                   :signatures [{:params [{:name "n" :type "Integer"}]
                                 :return-type {:base-type "Array" :type-params ["T"]}}]}
   (fn [arr n & _] (nex-array-drop arr n))
   "take_last"   ^{:returns :self
                   :signatures [{:params [{:name "n" :type "Integer"}]
                                 :return-type {:base-type "Array" :type-params ["T"]}}]}
   (fn [arr n & _] (nex-array-take-last arr n))
   "drop_last"   ^{:returns :self
                   :signatures [{:params [{:name "n" :type "Integer"}]
                                 :return-type {:base-type "Array" :type-params ["T"]}}]}
   (fn [arr n & _] (nex-array-drop-last arr n))
   "concat"      ^{:returns :self
                   :signatures [{:params [{:name "other" :type {:base-type "Array" :type-params ["T"]}}]
                                 :return-type {:base-type "Array" :type-params ["T"]}}]}
   (fn [arr other & _] (nex-array-concat arr other))
   "to_string"   ^{:returns "String" :signatures [{:params [] :return-type "String"}]}
   (fn [arr & rest] (if-let [ctx (first rest)] (format-value-with-ctx ctx arr) (nex-array-str arr)))
   "equals"      ^{:returns "Boolean"
                   :signatures [{:params [{:name "other" :type {:base-type "Array" :type-params ["T"]}}]
                                 :return-type "Boolean"}]}
   (fn [arr other & _] (nex-deep-equals? arr other))
   "hash"        ^{:returns "Integer" :signatures [{:params [] :return-type "Integer"}]}
   (fn [arr & _] (->nex-integer (nex-structural-hash arr)))
   "clone"       ^{:returns :self :signatures [{:params []
                                                :return-type {:base-type "Array" :type-params ["T"]}}]}
   (fn [arr & _] (nex-clone-value arr))
   "cursor"      ^{:returns "Cursor" :signatures [{:params [] :return-type {:base-type "Cursor" :type-params ["T"]}}]}
   (fn [arr & _]
     {:nex-builtin-type :ArrayCursor
      :source arr
      :index (atom 0)})})

(def map-type-methods
  {"get"         ^{:returns :value :signatures [{:params [{:name "key" :type "K"}]
                                                 :return-type "V"}]}
                 ;; A stored value can legitimately be nil (e.g. a Map[String,
                 ;; Any] round-tripped from JSON, where a `null` becomes a
                 ;; present key with a nil value) — checking `(nil? v)` alone
                 ;; can't tell that apart from an absent key, so it's the
                 ;; presence check itself (`nex-map-contains-key`) that
                 ;; decides, not the retrieved value.
   (fn [m key & _]
     (if (nex-map-contains-key m key)
       (nex-map-get m key)
       (report-missing-map-key key)))
   "try_get"      ^{:returns :value
                    :signatures [{:params [{:name "key" :type "K"}
                                           {:name "default" :type "V"}]
                                  :return-type "V"}]}
   (fn [m key default & _]
     (if (nex-map-contains-key m key)
       (nex-map-get m key)
       default))
   "put"          ^{:returns "Void"
                    :signatures [{:params [{:name "key" :type "K"}
                                           {:name "value" :type "V"}]
                                  :return-type "Void"}]}
   (fn [m key val & _] (nex-map-put m key val))
   "set"          ^{:returns "Void"
                    :signatures [{:params [{:name "key" :type "K"}
                                           {:name "value" :type "V"}]
                                  :return-type "Void"}]}
   (fn [m key val & _] (nex-map-put m key val))
   "size"         ^{:returns "Integer" :signatures [{:params [] :return-type "Integer"}]}
   (fn [m & _] (->nex-integer (nex-map-size m)))
   "is_empty"     ^{:returns "Boolean" :signatures [{:params [] :return-type "Boolean"}]}
   (fn [m & _] (nex-map-empty? m))
   "contains_key" ^{:returns "Boolean" :signatures [{:params [{:name "key" :type "K"}]
                                                     :return-type "Boolean"}]}
   (fn [m key & _] (nex-map-contains-key-value? m key))
   "keys"         ^{:returns :array-of-element
                    :signatures [{:params [] :return-type {:base-type "Array" :type-params ["K"]}}]}
   (fn [m & _] (nex-map-keys m))
   "values"       ^{:returns :array-of-value
                    :signatures [{:params [] :return-type {:base-type "Array" :type-params ["V"]}}]}
   (fn [m & _] (nex-map-values m))
   "remove"       ^{:returns "Void" :signatures [{:params [{:name "key" :type "K"}]
                                                  :return-type "Void"}]}
   (fn [m key & _] (nex-map-remove m key))
   "to_string"    ^{:returns "String" :signatures [{:params [] :return-type "String"}]}
   (fn [m & rest] (if-let [ctx (first rest)] (format-value-with-ctx ctx m) (nex-map-str m)))
   "equals"       ^{:returns "Boolean"
                    :signatures [{:params [{:name "other" :type {:base-type "Map" :type-params ["K" "V"]}}]
                                  :return-type "Boolean"}]}
   (fn [m other & _] (nex-deep-equals? m other))
   "hash"         ^{:returns "Integer" :signatures [{:params [] :return-type "Integer"}]}
   (fn [m & _] (->nex-integer (nex-structural-hash m)))
   "clone"        ^{:returns :self :signatures [{:params []
                                                 :return-type {:base-type "Map" :type-params ["K" "V"]}}]}
   (fn [m & _] (nex-clone-value m))
   "cursor"       ^{:returns "Cursor" :signatures [{:params []
                                                  :return-type {:base-type "Cursor"
                                                                :type-params [{:base-type "Map_Entry"
                                                                               :type-params ["K" "V"]}]}}]}
   (fn [m & _]
     {:nex-builtin-type :MapCursor
      :source m
      :keys (atom (nex-map-keys m))
      :index (atom 0)})})

(def set-type-methods
  {"contains"             ^{:returns "Boolean"
                            :signatures [{:params [{:name "value" :type "T"}]
                                          :return-type "Boolean"}]}
   (fn [s value & _] (nex-set-contains-value? s value))
   "add"                  ^{:returns "Void" :signatures [{:params [{:name "value" :type "T"}]
                                                          :return-type "Void"}]}
   (fn [s value & _] (nex-set-add! s value))
   "remove"               ^{:returns "Void" :signatures [{:params [{:name "value" :type "T"}]
                                                          :return-type "Void"}]}
   (fn [s value & _] (nex-set-remove! s value))
   "union"                ^{:returns :self
                            :signatures [{:params [{:name "other" :type {:base-type "Set" :type-params ["T"]}}]
                                          :return-type {:base-type "Set" :type-params ["T"]}}]}
   (fn [s other & _] (nex-set-union s other))
   "difference"           ^{:returns :self
                            :signatures [{:params [{:name "other" :type {:base-type "Set" :type-params ["T"]}}]
                                          :return-type {:base-type "Set" :type-params ["T"]}}]}
   (fn [s other & _] (nex-set-difference s other))
   "intersection"         ^{:returns :self
                            :signatures [{:params [{:name "other" :type {:base-type "Set" :type-params ["T"]}}]
                                          :return-type {:base-type "Set" :type-params ["T"]}}]}
   (fn [s other & _] (nex-set-intersection s other))
   "symmetric_difference" ^{:returns :self
                            :signatures [{:params [{:name "other" :type {:base-type "Set" :type-params ["T"]}}]
                                          :return-type {:base-type "Set" :type-params ["T"]}}]}
   (fn [s other & _] (nex-set-symmetric-difference s other))
   "size"                 ^{:returns "Integer" :signatures [{:params [] :return-type "Integer"}]}
   (fn [s & _] (->nex-integer (nex-set-size s)))
   "is_empty"             ^{:returns "Boolean" :signatures [{:params [] :return-type "Boolean"}]}
   (fn [s & _] (nex-set-empty? s))
   "to_array"             ^{:returns :array-of-element
                            :signatures [{:params []
                                          :return-type {:base-type "Array" :type-params ["T"]}}]}
   (fn [s & _] (nex-set-to-array s))
   "to_string"            ^{:returns "String" :signatures [{:params [] :return-type "String"}]}
   (fn [s & rest] (if-let [ctx (first rest)] (format-value-with-ctx ctx s) (nex-set-str s)))
   "equals"               ^{:returns "Boolean"
                            :signatures [{:params [{:name "other" :type {:base-type "Set" :type-params ["T"]}}]
                                          :return-type "Boolean"}]}
   (fn [s other & _] (nex-deep-equals? s other))
   "hash"                 ^{:returns "Integer" :signatures [{:params [] :return-type "Integer"}]}
   (fn [s & _] (->nex-integer (nex-structural-hash s)))
   "clone"                ^{:returns :self :signatures [{:params []
                                                         :return-type {:base-type "Set" :type-params ["T"]}}]}
   (fn [s & _] (nex-clone-value s))
   "cursor"               ^{:returns "Cursor" :signatures [{:params [] :return-type {:base-type "Cursor" :type-params ["T"]}}]}
   (fn [s & _]
     {:nex-builtin-type :SetCursor
      :source s
      :values (atom (vec (nex-set-seq s)))
      :index (atom 0)})})

;; `get(0)`/`get(1)` keep the pre-Map_Entry pair spelling working.
(def map-entry-type-methods
  {"key"       ^{:signatures [{:params [] :return-type "K"}]}
   (fn [e & _] (:key e))
   "value"     ^{:signatures [{:params [] :return-type "V"}]}
   (fn [e & _] (:value e))
   "get"       ^{:signatures [{:params [{:name "index" :type "Integer"}] :return-type "Any"}]}
   (fn [e index & _]
     (case (long index)
       0 (:key e)
       1 (:value e)
       (throw (ex-info "Map_Entry index out of range (0 or 1)" {:index index}))))
   "to_string" ^{:signatures [{:params [] :return-type "String"}]}
   (fn [e & rest]
     (if-let [ctx (first rest)]
       (format-value-with-ctx ctx e)
       (nex-format-value e)))
   "equals"    ^{:signatures [{:params [{:name "other" :type "Any"}] :return-type "Boolean"}]}
   (fn [e other & _] (nex-deep-equals? e other))})

(def min-heap-type-methods
  {"insert"          ^{:signatures [{:params [{:name "value" :type "T"}] :return-type "Void"}]}
   (fn [heap value & [ctx]] (heap-insert! ctx heap value))
   "extract_min"     ^{:signatures [{:params [] :return-type "T"}]}
   (fn [heap & [ctx]]
     (or (heap-extract-min! ctx heap)
         (throw (ex-info "Min_Heap is empty" {:heap heap}))))
   "try_extract_min" ^{:signatures [{:params [] :return-type {:base-type "T" :detachable true}}]}
   (fn [heap & [ctx]] (heap-extract-min! ctx heap))
   "peek"            ^{:signatures [{:params [] :return-type "T"}]}
   (fn [heap & _]
     (or (heap-peek heap)
         (throw (ex-info "Min_Heap is empty" {:heap heap}))))
   "try_peek"        ^{:signatures [{:params [] :return-type {:base-type "T" :detachable true}}]}
   (fn [heap & _] (heap-peek heap))
   "size"            ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [heap & _] (->nex-integer (count @(:data heap))))
   "is_empty"        ^{:signatures [{:params [] :return-type "Boolean"}]}
   (fn [heap & _] (empty? @(:data heap)))})

;; Atomic_Integer and Atomic_Integer64 are both 64-bit (AtomicLong on the JVM,
;; a BigInt-holding atom on JS). On JS, Integer is a BigInt, so increment/add
;; must use the BigInt-safe primitives — `inc`/`dec`/`+` mix BigInt and number
;; and throw.
(def atomic-integer-type-methods
  {"load"            ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [atomic & _] (.get ^AtomicLong (:state atomic)))
   "store"           ^{:signatures [{:params [{:name "value" :type "Integer"}]
                                     :return-type "Void"}]}
   (fn [atomic value & _]
     (.set ^AtomicLong (:state atomic) (long value))
     nil)
   "compare_and_set" ^{:signatures [{:params [{:name "expected" :type "Integer"}
                                              {:name "update" :type "Integer"}]
                                     :return-type "Boolean"}]}
   (fn [atomic expected update & _]
     (.compareAndSet ^AtomicLong (:state atomic) (long expected) (long update)))
   "get_and_add"     ^{:signatures [{:params [{:name "delta" :type "Integer"}]
                                     :return-type "Integer"}]}
   (fn [atomic delta & _]
     (.getAndAdd ^AtomicLong (:state atomic) (long delta)))
   "add_and_get"     ^{:signatures [{:params [{:name "delta" :type "Integer"}]
                                     :return-type "Integer"}]}
   (fn [atomic delta & _]
     (.addAndGet ^AtomicLong (:state atomic) (long delta)))
   "increment"       ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [atomic & _]
     (.incrementAndGet ^AtomicLong (:state atomic)))
   "decrement"       ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [atomic & _]
     (.decrementAndGet ^AtomicLong (:state atomic)))})

(def atomic-integer64-type-methods
  {"load"            ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [atomic & _] (.get ^AtomicLong (:state atomic)))
   "store"           ^{:signatures [{:params [{:name "value" :type "Integer"}]
                                     :return-type "Void"}]}
   (fn [atomic value & _]
     (.set ^AtomicLong (:state atomic) (long value))
     nil)
   "compare_and_set" ^{:signatures [{:params [{:name "expected" :type "Integer"}
                                              {:name "update" :type "Integer"}]
                                     :return-type "Boolean"}]}
   (fn [atomic expected update & _]
     (.compareAndSet ^AtomicLong (:state atomic) (long expected) (long update)))
   "get_and_add"     ^{:signatures [{:params [{:name "delta" :type "Integer"}]
                                     :return-type "Integer"}]}
   (fn [atomic delta & _]
     (.getAndAdd ^AtomicLong (:state atomic) (long delta)))
   "add_and_get"     ^{:signatures [{:params [{:name "delta" :type "Integer"}]
                                     :return-type "Integer"}]}
   (fn [atomic delta & _]
     (.addAndGet ^AtomicLong (:state atomic) (long delta)))
   "increment"       ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [atomic & _]
     (.incrementAndGet ^AtomicLong (:state atomic)))
   "decrement"       ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [atomic & _]
     (.decrementAndGet ^AtomicLong (:state atomic)))})

(def atomic-boolean-type-methods
  {"load"            ^{:signatures [{:params [] :return-type "Boolean"}]}
   (fn [atomic & _] (.get ^AtomicBoolean (:state atomic)))
   "store"           ^{:signatures [{:params [{:name "value" :type "Boolean"}]
                                     :return-type "Void"}]}
   (fn [atomic value & _]
     (.set ^AtomicBoolean (:state atomic) (boolean value))
     nil)
   "compare_and_set" ^{:signatures [{:params [{:name "expected" :type "Boolean"}
                                              {:name "update" :type "Boolean"}]
                                     :return-type "Boolean"}]}
   (fn [atomic expected update & _]
     (.compareAndSet ^AtomicBoolean (:state atomic)
                     (boolean expected)
                     (boolean update)))})

(def atomic-reference-type-methods
  {"load"            ^{:signatures [{:params [] :return-type {:base-type "T" :detachable true}}]}
   (fn [atomic & _] (.get ^AtomicReference (:state atomic)))
   "store"           ^{:signatures [{:params [{:name "value" :type {:base-type "T" :detachable true}}]
                                     :return-type "Void"}]}
   (fn [atomic value & _]
     (.set ^AtomicReference (:state atomic) value)
     nil)
   "compare_and_set" ^{:signatures [{:params [{:name "expected" :type {:base-type "T" :detachable true}}
                                              {:name "update" :type {:base-type "T" :detachable true}}]
                                     :return-type "Boolean"}]}
   (fn [atomic expected update & _]
     (atomic-reference-cas! atomic expected update))})

(def task-type-methods
  {"await"    ^{:signatures [{:params [] :return-type "T"}]}
   (fn [t & [timeout]]
     (let [result (if (some? timeout)
                    (task-await t timeout)
                    (task-await t))]
       (if (= result task-timeout-signal) nil result)))
   "cancel"   ^{:signatures [{:params [] :return-type "Boolean"}]}
   (fn [t & _] (task-cancel t))
   "is_done"  ^{:signatures [{:params [] :return-type "Boolean"}]}
   (fn [t & _] (.isDone ^CompletableFuture (:future t)))
   "is_cancelled" ^{:signatures [{:params [] :return-type "Boolean"}]}
   (fn [t & _] (task-cancelled? t))})

(def channel-type-methods
  {"send"      ^{:signatures [{:params [{:name "value" :type "T"}] :return-type "Void"}]}
   (fn [ch value & [timeout]]
     (if (some? timeout)
       (channel-send ch value timeout)
       (channel-send ch value)))
   "try_send"  ^{:signatures [{:params [{:name "value" :type "T"}] :return-type "Boolean"}]}
   (fn [ch value & _] (channel-try-send ch value))
   "receive"   ^{:signatures [{:params [] :return-type "T"}]}
   (fn [ch & [timeout]]
     (if (some? timeout)
       (channel-receive ch timeout)
       (channel-receive ch)))
   "try_receive" ^{:signatures [{:params [] :return-type {:base-type "T" :detachable true}}]}
   (fn [ch & _] (channel-try-receive ch))
   "close"     ^{:signatures [{:params [] :return-type "Void"}]}
   (fn [ch & _] (channel-close ch))
   "is_closed" ^{:signatures [{:params [] :return-type "Boolean"}]}
   (fn [ch & _] (:closed? @(:state ch)))
   "capacity"  ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [ch & _] (:capacity @(:state ch)))
   "size"      ^{:signatures [{:params [] :return-type "Integer"}]}
   (fn [ch & _]
     (count (:buffer @(:state ch))))})

(def console-type-methods
  {"print"        ^{:returns "Void"
                    :signatures [{:params [{:name "msg" :type "String"}]
                                  :return-type "Void"}]}
   (fn [_ msg & _] (nex-console-print (nex-display-value msg)) nil)
   "print_line"   ^{:returns "Void" :signatures [{:params [{:name "msg" :type "String"}]
                                                  :return-type "Void"}]}
   (fn [_ msg & _] (nex-console-println (nex-display-value msg)) nil)
   "read_line"    ^{:returns "String"
                    :signatures [{:params [] :return-type "String"}
                                 {:params [{:name "prompt" :type "String"}] :return-type "String"}]}
   (fn [_ & args] (when (seq args) (nex-console-print (str (first args)))) (nex-console-read-line))
   "error"        ^{:returns "Void" :signatures [{:params [{:name "msg" :type "String"}]
                                                  :return-type "Void"}]}
   (fn [_ msg & _] (nex-console-error (nex-display-value msg)) nil)
   "new_line"     ^{:returns "Void" :signatures [{:params [] :return-type "Void"}]}
   (fn [_ & _] (nex-console-newline) nil)
   "flush"        ^{:returns "Void" :signatures [{:params [] :return-type "Void"}]}
   (fn [_ & _] (nex-console-flush) nil)
   "read_integer" ^{:returns "Integer" :signatures [{:params [] :return-type "Integer"}]}
   (fn [_ & _] (nex-parse-integer (nex-console-read-line)))
   "read_real"    ^{:returns "Real" :signatures [{:params [] :return-type "Real"}]}
   (fn [_ & _] (nex-parse-real (nex-console-read-line)))})

(def program-type-methods
  {"arguments"    ^{:returns {:base-type "Array" :type-params ["String"]}
                    :signatures [{:params []
                                  :return-type {:base-type "Array" :type-params ["String"]}}]}
   (fn [_ & _] (rt/nex-program-arguments))
   "env"          ^{:returns "String"
                    :signatures [{:params [{:name "name" :type "String"}]
                                  :return-type "String"}]}
   (fn [_ name & _] (rt/nex-program-env (str name)))
   "has_env"      ^{:returns "Boolean"
                    :signatures [{:params [{:name "name" :type "String"}]
                                  :return-type "Boolean"}]}
   (fn [_ name & _] (rt/nex-program-has-env (str name)))
   "pid"          ^{:returns "Integer" :signatures [{:params [] :return-type "Integer"}]}
   (fn [_ & _] (rt/nex-program-pid))
   "working_directory" ^{:returns "String" :signatures [{:params [] :return-type "String"}]}
   (fn [_ & _] (rt/nex-program-working-directory))
   "exit"         ^{:returns "Void"
                    :signatures [{:params [{:name "code" :type "Integer"}]
                                  :return-type "Void"}]}
   (fn [_ code & _] (System/exit (int code)))})

(def process-type-methods
  {"getenv"       ^{:returns "String"
                    :signatures [{:params [{:name "name" :type "String"}]
                                  :return-type "String"}]}
   (fn [proc name & _] (or (nex-process-getenv proc (str name)) ""))
   "setenv"       ^{:returns "Void"
                    :signatures [{:params [{:name "name" :type "String"}
                                           {:name "value" :type "String"}]
                                  :return-type "Void"}]}
   (fn [proc name value & _] (nex-process-setenv proc (str name) (str value)) nil)
   "command_line" ^{:returns {:base-type "Array" :type-params ["String"]}
                    :signatures [{:params []
                                  :return-type {:base-type "Array" :type-params ["String"]}}]}
   (fn [proc & _] (nex-process-command-line proc))

   "is_self"      ^{:returns "Boolean" :signatures [{:params [] :return-type "Boolean"}]}
   (fn [proc & _] (nex-process-is-self proc))
   "is_child"     ^{:returns "Boolean" :signatures [{:params [] :return-type "Boolean"}]}
   (fn [proc & _] (nex-process-is-child proc))

   "set_working_directory"        ^{:returns "Void"
                                    :signatures [{:params [{:name "dir" :type "String"}]
                                                  :return-type "Void"}]}
   (fn [proc dir & _] (nex-process-set-working-directory proc (str dir)))
   "set_redirect_error_to_output" ^{:returns "Void"
                                    :signatures [{:params [{:name "flag" :type "Boolean"}]
                                                  :return-type "Void"}]}
   (fn [proc flag & _] (nex-process-set-redirect-error-to-output proc (boolean flag)))

   "start"        ^{:returns "Void" :signatures [{:params [] :return-type "Void"}]}
   (fn [proc & _] (nex-process-start proc))
   "is_started"   ^{:returns "Boolean" :signatures [{:params [] :return-type "Boolean"}]}
   (fn [proc & _] (nex-process-is-started proc))
   "is_alive"     ^{:returns "Boolean" :signatures [{:params [] :return-type "Boolean"}]}
   (fn [proc & _] (nex-process-is-alive proc))
   "pid"          ^{:returns "Integer" :signatures [{:params [] :return-type "Integer"}]}
   (fn [proc & _] (nex-process-pid proc))

   ;; wait() never actually returns nil (it blocks until exit), but the JVM
   ;; lowering's static return type is keyed by method name only, not arity
   ;; — see builtin-type-method-return-type — so both arities share the
   ;; nullable declaration here. The typechecker itself (typechecker.clj)
   ;; still gives wait() and wait(ms) their precise per-arity types.
   "wait"         ^{:returns {:base-type "Integer" :detachable true}
                    :signatures [{:params [] :return-type "Integer"}
                                 {:params [{:name "timeout_ms" :type "Integer"}]
                                  :return-type {:base-type "Integer" :detachable true}}]}
   (fn [proc & [timeout]]
     (if (some? timeout)
       (nex-process-wait-timeout proc timeout)
       (nex-process-wait proc)))
   "exit_code"    ^{:returns {:base-type "Integer" :detachable true}
                    :signatures [{:params [] :return-type {:base-type "Integer" :detachable true}}]}
   (fn [proc & _] (nex-process-exit-code proc))

   "terminate"    ^{:returns "Void" :signatures [{:params [] :return-type "Void"}]}
   (fn [proc & _] (nex-process-terminate proc))
   "kill"         ^{:returns "Void" :signatures [{:params [] :return-type "Void"}]}
   (fn [proc & _] (nex-process-kill proc))

   "write"            ^{:returns "Void" :signatures [{:params [{:name "text" :type "String"}]
                                                      :return-type "Void"}]}
   (fn [proc text & _] (nex-process-write proc (str text)))
   "write_line"       ^{:returns "Void" :signatures [{:params [{:name "text" :type "String"}]
                                                      :return-type "Void"}]}
   (fn [proc text & _] (nex-process-write-line proc (str text)))
   "close_stdin"      ^{:returns "Void" :signatures [{:params [] :return-type "Void"}]}
   (fn [proc & _] (nex-process-close-stdin proc))
   "read_line"        ^{:returns {:base-type "String" :detachable true}
                        :signatures [{:params []
                                      :return-type {:base-type "String" :detachable true}}]}
   (fn [proc & _] (nex-process-read-line proc))
   "read_all"         ^{:returns "String" :signatures [{:params [] :return-type "String"}]}
   (fn [proc & _] (nex-process-read-all proc))
   "read_error_line"  ^{:returns {:base-type "String" :detachable true}
                        :signatures [{:params []
                                      :return-type {:base-type "String" :detachable true}}]}
   (fn [proc & _] (nex-process-read-error-line proc))
   "read_error_all"   ^{:returns "String" :signatures [{:params [] :return-type "String"}]}
   (fn [proc & _] (nex-process-read-error-all proc))

   "to_string"    ^{:returns "String" :signatures [{:params [] :return-type "String"}]}
   (fn [proc & _] (nex-process-to-string proc))})

(def arraycursor-type-methods
  {;; A cursor is itself Iterable: its cursor is itself.
   "cursor"  (fn [c & _] c)
   "start"   (fn [c & _] (reset! (:index c) 0) nil)
   "item"    (fn [c & _]
               (let [arr (:source c)
                     idx @(:index c)]
                 (if (< idx (nex-array-size arr))
                   (nex-array-get arr idx)
                   (throw (ex-info "Cursor is at end" {:index idx})))))
   "next"    (fn [c & _]
               (let [arr (:source c)
                     idx @(:index c)]
                 (when (< idx (nex-array-size arr))
                   (swap! (:index c) inc))
                 nil))
   "at_end"  (fn [c & _]
               (>= @(:index c) (nex-array-size (:source c))))})

(def interval-type-methods
  {"cursor" ^{:returns "Cursor" :signatures [{:params [] :return-type {:base-type "Cursor" :type-params ["Integer"]}}]}
            (fn [iv & _]
              ;; :at the integer it is at, and :done whether it has passed
              ;; the last: an integer one past it may not exist.
              {:nex-builtin-type :IntervalCursor
               :low (:low iv)
               :high (:high iv)
               :state (atom {:at (:low iv) :done (> (long (:low iv)) (long (:high iv)))})})})

(def intervalcursor-type-methods
  {"cursor"  (fn [c & _] c)
   "start"   (fn [c & _]
               (reset! (:state c) {:at (:low c) :done (> (long (:low c)) (long (:high c)))})
               nil)
   "item"    (fn [c & _]
               (let [{:keys [at done]} @(:state c)]
                 (if done
                   (throw (ex-info "Cursor is at end" {:index at}))
                   at)))
   "next"    (fn [c & _]
               (swap! (:state c)
                      (fn [{:keys [at done] :as st}]
                        (cond done st
                              (= (long at) (long (:high c))) (assoc st :done true)
                              :else (assoc st :at (inc (long at))))))
               nil)
   "at_end"  (fn [c & _] (:done @(:state c)))})

(def stringcursor-type-methods
  {;; A cursor is itself Iterable: its cursor is itself.
   "cursor"  (fn [c & _] c)
   "start"   (fn [c & _] (reset! (:index c) 0) nil)
   ;; :source is the host text and :index the UTF-16 offset of the current
   ;; character, which `next` steps over whole.
   "item"    (fn [c & _]
               (let [^String s (:source c)
                     idx @(:index c)]
                 (if (< idx (.length s))
                   (rt/make-char (long (.codePointAt s (int idx))))
                   (throw (ex-info "Cursor is at end" {:index idx})))))
   "next"    (fn [c & _]
               (let [^String s (:source c)
                     idx @(:index c)]
                 (when (< idx (.length s))
                   (swap! (:index c) + (Character/charCount (.codePointAt s (int idx)))))
                 nil))
   "at_end"  (fn [c & _]
               (>= @(:index c) (count (:source c))))})

(def mapcursor-type-methods
  {;; A cursor is itself Iterable: its cursor is itself.
   "cursor"  (fn [c & _] c)
   "start"   (fn [c & _]
               (reset! (:keys c) (nex-map-keys (:source c)))
               (reset! (:index c) 0)
               nil)
   "item"    (fn [c & _]
               (let [ks @(:keys c)
                     idx @(:index c)]
                 (if (< idx (count ks))
                   (let [k (nth ks idx)
                         v (nex-map-get (:source c) k)]
                     (make-map-entry k v))
                   (throw (ex-info "Cursor is at end" {:index idx})))))
   "next"    (fn [c & _]
               (let [ks @(:keys c)
                     idx @(:index c)]
                 (when (< idx (count ks))
                   (swap! (:index c) inc))
                 nil))
   "at_end"  (fn [c & _]
               (>= @(:index c) (count @(:keys c))))})

(def setcursor-type-methods
  {;; A cursor is itself Iterable: its cursor is itself.
   "cursor"  (fn [c & _] c)
   "start"   (fn [c & _]
               (reset! (:values c) (vec (nex-set-seq (:source c))))
               (reset! (:index c) 0)
               nil)
   "item"    (fn [c & _]
               (let [vals @(:values c)
                     idx @(:index c)]
                 (if (< idx (count vals))
                   (nth vals idx)
                   (throw (ex-info "Cursor is at end" {:index idx})))))
   "next"    (fn [c & _]
               (let [vals @(:values c)
                     idx @(:index c)]
                 (when (< idx (count vals))
                   (swap! (:index c) inc))
                 nil))
   "at_end"  (fn [c & _]
               (>= @(:index c) (count @(:values c))))})

(def builtin-type-methods
  "Methods available on built-in types"
  {:Any any-type-methods
   :String (merge string-type-methods (functional-methods "Char" "String"))
   :Integer integer-type-methods
   :Byte byte-type-methods
   :Integer16 integer16-type-methods
   :Integer32 integer32-type-methods
   :Real real-type-methods
   :Char char-type-methods
   :Boolean boolean-type-methods
   :Array (merge array-type-methods
                 (functional-methods "T" {:base-type "Array" :type-params ["T"]}))
   :Map (merge map-type-methods
               (functional-methods {:base-type "Map_Entry" :type-params ["K" "V"]}
                                   {:base-type "Map" :type-params ["K" "V"]}))
   :Set (merge set-type-methods
               (functional-methods "T" {:base-type "Set" :type-params ["T"]}))
   :Min_Heap min-heap-type-methods
   :Map_Entry map-entry-type-methods
   :Atomic_Integer atomic-integer-type-methods
   :Atomic_Integer64 atomic-integer64-type-methods
   :Atomic_Boolean atomic-boolean-type-methods
   :Atomic_Reference atomic-reference-type-methods
   :Task task-type-methods
   :Channel channel-type-methods
   :Console console-type-methods
   :Process process-type-methods
   :Program program-type-methods
   :ArrayCursor arraycursor-type-methods
   :Interval interval-type-methods
   :IntervalCursor intervalcursor-type-methods
   :StringCursor stringcursor-type-methods
   :MapCursor mapcursor-type-methods
   :SetCursor setcursor-type-methods})

(defn builtin-type-method-return-type
  "Static return type for a built-in method, consumed by the compiler's lowering
   pass. The return type is carried as `:returns` metadata on the method fn in
   `builtin-type-methods`, so built-in method names stay defined in a single
   place. The value is either a concrete Nex type or a marker keyword that the
   consumer resolves against the receiver's generic arguments:

   - `:element`          first type argument (`Array`/`Set` element, `Map` key)
   - `:value`            second type argument (`Map` value)
   - `:self`             the receiver collection type itself
   - `:array-of-element` `Array` of the first type argument
   - `:array-of-value`   `Array` of the second type argument"
  [type-name method-name]
  (:returns (meta (get-in builtin-type-methods [type-name method-name]))))

(def get-type-name typeinfo/get-type-name)

(defn- declares-string-result?
  [f]
  (let [m (meta f)
        string-type? #(or (= "String" %) (and (map? %) (= "String" (:base-type %))))]
    (or (string-type? (:returns m))
        (some #(string-type? (:return-type %)) (:signatures m)))))

(def string-result-methods
  "#{[type-key method-name]} of the built-in methods declared to return a
   String, outside String's own table (whose methods make their results in
   the right form themselves): their result is host text -- a number's
   digits, a collection's rendering, a line read from the console -- which
   rt/->nex-string turns into a Nex String. Only these: a method returning a
   stored value (Array.get) hands back a Nex String already."
  (into #{}
        (for [[type-key methods] builtin-type-methods
              :when (not (#{:String :StringCursor} type-key))
              [method-name f] methods
              :when (declares-string-result? f)]
          [type-key method-name])))

(defn normalize-method-result
  "RESULT of built-in method METHOD-NAME of TYPE-KEY, as a Nex value (see
   string-result-methods)."
  [type-key method-name result]
  (if (and (string? result) (contains? string-result-methods [type-key method-name]))
    (rt/->nex-string result)
    result))

(defn call-builtin-method
  "Call a built-in method on a primitive value"
  ([target value method-name args]
   (call-builtin-method nil target value method-name args))
  ([ctx target value method-name args]
   (let [type-name (get-type-name value)
         own-fn (when type-name
                  (when-let [methods (get builtin-type-methods type-name)]
                    (get methods method-name)))
         table (if own-fn type-name :Any)]
     (if-let [method-fn (or own-fn (get-in builtin-type-methods [:Any method-name]))]
       (normalize-method-result
        table method-name
        (if (and ctx
                 (or (and (= type-name :Array)
                          (contains? #{"sort" "contains" "index_of"} method-name))
                     ;; map, filter, ... call a function value
                     (and (contains? #{:Array :Map :Set :String} type-name)
                          (contains? functional-method-names method-name))
                     (and (contains? #{:Array :Map :Set} type-name)
                          (= method-name "to_string"))
                     (= type-name :Min_Heap)
                     (and (= type-name :Map_Entry) (= method-name "to_string"))))
          (apply method-fn value (concat args [ctx]))
          (apply method-fn value args)))
       (throw (ex-info (str "Method not found on type: " method-name)
                       {:target target :value value :method method-name}))))))

;; ---------------------------------------------------------------------------
;; Free-function builtins (Stage D2). `builtins` maps a builtin function name
;; to (fn [ctx & args]); print, type_is, and http-server handler dispatch go
;; through the engine hooks (:add-output, :is-parent?, :call-object-method).
;; ---------------------------------------------------------------------------

(defn add-output
  "Record one line of program output through the engine hook (the interpreter
   accumulates it on the context; the default writes to the console)."
  [ctx line]
  ((hook ctx :add-output) ctx line))

(defn is-parent?
  "Class-hierarchy query through the engine hook."
  [ctx class-name parent-name]
  ((hook ctx :is-parent?) ctx class-name parent-name))

(defn format-value-with-ctx
  "Like nex-format-value, but recurses into Array/Map/Set elements with a
   context so a nested Nex object's to_string override is honoured instead of
   falling straight to the generic \"#<ClassName object>\" placeholder —
   nex-format-value itself takes no ctx and can't call a user method at all.
   Top-level object formatting reuses concat-string-value, the already-correct
   to_string-or-placeholder logic print-output-value used to call directly."
  [ctx value]
  (cond
    (nex-object? value) (concat-string-value ctx value)
    (nex-set? value) (rt/nex-set-str (partial format-value-with-ctx ctx) value)
    (nex-map? value) (rt/nex-map-str (partial format-value-with-ctx ctx) value)
    (nex-array? value) (rt/nex-array-str (partial format-value-with-ctx ctx) value)
    (rt/nex-map-entry? value) (str (format-value-with-ctx ctx (:key value)) ": "
                                   (format-value-with-ctx ctx (:value value)))
    ;; A compiled object the REPL handed to the interpreter: its own to_string.
    :else (or (user-to-string ctx value) (nex-format-value value))))

(defn print-output-value
  "Convert a value for built-in print/println output. Respects user-defined
   to_string implementations on Nex objects, including ones nested inside an
   Array/Map/Set being printed."
  [ctx value]
  (format-value-with-ctx ctx value))

(defn runtime-type-name [value]
  (typeinfo/runtime-type-name nex-object? get-type-name value))

(defn runtime-type-is? [ctx target-type value]
  (typeinfo/runtime-type-is? runtime-type-name is-parent? ctx target-type value))

(defn java-http-request
  ([method url body timeout-ms]
   (http/java-http-request make-object method url body timeout-ms))
  ([method url body timeout-ms headers]
   (http/java-http-request make-object method url body timeout-ms headers)))

(defn make-http-server-handle
  [port]
  (http/make-http-server-handle port))

(defn start-http-server!
  [ctx handle]
  (http/start-http-server!
   make-object
   (fn [inner-ctx handler request-obj]
     (eval-call inner-ctx handler "call1" [request-obj]))
   ctx
   handle))

(def ^:private ^java.util.concurrent.ConcurrentHashMap qualified-names
  "[imports class-name] -> the qualified name the imports give class-name."
  (java.util.concurrent.ConcurrentHashMap.))

(defn- qualified-java-name
  "The qualified name IMPORTS give CLASS-NAME (CLASS-NAME itself if none
   does), worked out once for each list of imports."
  ^String [imports ^String class-name]
  (let [k [imports class-name]]
    (or (.get qualified-names k)
        (let [q (or (some (fn [{:keys [qualified-name source]}]
                            (when (and (nil? source)
                                       qualified-name
                                       (= class-name (last (str/split qualified-name #"\."))))
                              qualified-name))
                          imports)
                    class-name)]
          (.put qualified-names k q)
          q))))

(defn resolve-imported-java-class
  "Resolve a Java class name using imports in the context."
  [ctx class-name]
  (reflect/class-for-name (qualified-java-name @(:imports ctx) class-name)))

(defn- class-def-if-exists
  "Nex class-def lookup mirroring nex.interpreter/lookup-class-if-exists,
   duplicated here (rather than required) so this namespace stays free of a
   dependency on nex.interpreter (see the Stage D extraction note above)."
  [ctx class-name]
  (or (get @(:classes ctx) class-name)
      (get @(:specialized-classes ctx) class-name)))

(defn- class-java-interfaces
  "Reflected Class objects for the Java interfaces CLASS-NAME's `inherit`
   chain declares, walking through Nex parents (a Java interface parent is a
   leaf — see docs/proposals/java-interop.md)."
  [ctx class-name]
  (letfn [(walk [cn visited]
            (when-let [class-def (and (not (contains? visited cn))
                                      (class-def-if-exists ctx cn))]
              (let [visited' (conj visited cn)]
                (mapcat (fn [{:keys [parent]}]
                          (if (class-def-if-exists ctx parent)
                            (walk parent visited')
                            (when-let [^Class klass (resolve-imported-java-class ctx parent)]
                              (when (.isInterface klass) [klass]))))
                        (:parents class-def)))))]
    (distinct (walk class-name #{}))))

(defn- coerce-java-return
  "Narrow a Nex return value to the primitive type a Java interface method
   declares, so java.lang.reflect.Proxy's return-value check (which requires
   an exact wrapper match, e.g. Integer for `int`, not any boxed number)
   accepts it."
  [^Class return-type value]
  (cond
    (= return-type Void/TYPE) nil
    (= return-type Integer/TYPE) (int value)
    (= return-type Long/TYPE) (long value)
    (= return-type Double/TYPE) (double value)
    (= return-type Float/TYPE) (float value)
    (= return-type Boolean/TYPE) (boolean value)
    (= return-type Short/TYPE) (short value)
    (= return-type Byte/TYPE) (byte value)
    (= return-type Character/TYPE) (if (rt/nex-char? value) (char (rt/char-code value)) (char value))
    :else value))

(defn- java-proxy-for-object
  "Wrap a Nex OBJ that implements one or more Java interfaces (via `inherit`)
   in a java.lang.reflect.Proxy, so it can be handed to a real Java API that
   expects one of them (Runnable, ActionListener, ...). InvocationHandler
   dispatch reuses the ordinary Nex method-call path (eval-call), so calling
   an interface method on the proxy runs exactly like a Nex-side call to the
   same method on the object. equals/hashCode/toString inherited from Object
   (declaring class Object, not the Nex-declared interface) get identity-based
   defaults instead of an eval-call, since the wrapped class is not required
   to define them.

   State mutated by a proxied call must be visible both (a) to the *next*
   proxied call, and (b) to an ordinary Nex read of the same object
   afterwards (`counter.count`) — and NexObject fields are an immutable map,
   propagated by write-back-by-convention (nex.interpreter/write-back-target!)
   rather than a mutable cell. eval-call's dispatch target,
   `{:type :literal :value obj}`, names no slot that convention can write
   back to; write-back-target! now treats that shape as a request to
   propagate the mutation to every *other* alias of the same identity in the
   current env chain instead (env-replace-object-aliases!), which is exactly
   what makes (b) work. (a) still needs a slot of its own to re-read from on
   the next call — a bare Clojure closure over `obj` would keep re-dispatching
   against the pre-call identity forever, since nothing ever tells the
   closure a new one exists. So OBJ is registered here under a private,
   unique binding in the *current* env (the one live when this object
   crossed into a Java call — e.g. inside the `with \"java\"` block that
   called `addActionListener`), and each dispatch re-reads that binding first:
   env-replace-object-aliases! keeps it current the same way it keeps
   `counter` current, since both are just bindings in the same map."
  [ctx obj]
  (let [interfaces (class-java-interfaces ctx (:class-name obj))]
    (if (empty? interfaces)
      obj
      (let [env (:current-env ctx)
            slot (str "__java_proxy_target_" (gensym) "__")
            _ (swap! (:bindings env) assoc slot obj)]
        (java.lang.reflect.Proxy/newProxyInstance
         (.getContextClassLoader (Thread/currentThread))
         (into-array Class interfaces)
         (reify java.lang.reflect.InvocationHandler
           (invoke [_ proxy method args]
             (let [^java.lang.reflect.Method method method
                   method-name (.getName method)
                   ;; Java's arguments as Nex values (a String, a char).
                   arg-values (mapv rt/java->nex (or args []))
                   current-obj (get @(:bindings env) slot obj)]
               (if (= (.getDeclaringClass method) Object)
                 (case method-name
                   "hashCode" (System/identityHashCode current-obj)
                   "equals" (identical? current-obj (first arg-values))
                   "toString" (str "NexProxy<" (:class-name current-obj) ">")
                   nil)
                 (coerce-java-return (.getReturnType method)
                                     (let [r (eval-call ctx current-obj method-name arg-values)]
                                       (if (rt/nex-wide-string? r) (rt/host-string r) r))))))))))))

(defn java-arg
  "Convert one argument for a reflective Java call: a Nex object implementing
   a Java interface crosses the boundary as a real Proxy for it; everything
   else passes through unchanged."
  [ctx v]
  (cond
    (nex-object? v) (java-proxy-for-object ctx v)
    (or (rt/nex-sized? v) (rt/nex-char? v) (rt/nex-wide-string? v)) (rt/nex->java v)
    :else v))

(defn java-args
  "java-arg over a whole argument list — for every interpreter call site that
   marshals arguments into a reflective Java call (static methods, `new`,
   constructors, instance methods alike)."
  [ctx arg-values]
  (mapv #(java-arg ctx %) arg-values))

(defn java-create-object
  "Create a Java object via reflection."
  [ctx class-name arg-values]
  (let [klass (resolve-imported-java-class ctx class-name)]
    (when-not klass
      (throw (ex-info (str "Undefined class: " class-name)
                      {:class-name class-name})))
    (reflect/invoke-constructor klass (to-array (java-args ctx arg-values)))))

(defn java-call-method
  "Call a Java method via reflection."
  [ctx target method-name arg-values]
  (rt/java->nex
   (reflect/invoke-method target method-name (to-array (java-args ctx arg-values)))))

(def core-builtins
  {"print"
   (fn [ctx & args]
     (let [output (str/join " " (map #(print-output-value ctx %) args))]
       (add-output ctx output)
       nil))
   "println"
   (fn [ctx & args]
     (let [output (str/join " " (map #(print-output-value ctx %) args))]
       (add-output ctx output)
       nil))
   "type_of"
   (fn [ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "type_of expects exactly 1 argument"
                       {:function "type_of" :expected 1 :actual (count args)})))
     (runtime-type-name (first args)))
   "type_is"
   (fn [ctx & args]
     (when (not= (count args) 2)
       (throw (ex-info "type_is expects exactly 2 arguments"
                       {:function "type_is" :expected 2 :actual (count args)})))
     (let [[target-type value] args]
       (runtime-type-is? ctx target-type value)))
   "await_all"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "await_all expects exactly 1 argument"
                       {:function "await_all" :expected 1 :actual (count args)})))
     (let [tasks (first args)]
       (when-not (nex-array? tasks)
         (throw (ex-info "await_all requires an array of tasks"
                         {:function "await_all" :actual-type (runtime-type-name tasks)})))
       (doseq [task tasks]
         (when-not (= (:nex-builtin-type task) :Task)
           (throw (ex-info "await_all requires an array of tasks"
                           {:function "await_all" :actual-type (runtime-type-name task)}))))
       (await-all-tasks tasks)))
   "await_any"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "await_any expects exactly 1 argument"
                       {:function "await_any" :expected 1 :actual (count args)})))
     (let [tasks (first args)]
       (when-not (nex-array? tasks)
         (throw (ex-info "await_any requires an array of tasks"
                         {:function "await_any" :actual-type (runtime-type-name tasks)})))
       (doseq [task tasks]
         (when-not (= (:nex-builtin-type task) :Task)
           (throw (ex-info "await_any requires an array of tasks"
                           {:function "await_any" :actual-type (runtime-type-name task)}))))
       (await-any-task tasks)))
   "sleep"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "sleep expects exactly 1 argument"
                       {:function "sleep" :expected 1 :actual (count args)})))
     (do
       (Thread/sleep (long (first args)))
       nil))
   "hint_spin"
   (fn [_ctx & args]
     (when (not= (count args) 0)
       (throw (ex-info "hint_spin expects exactly 0 arguments"
                       {:function "hint_spin" :expected 0 :actual (count args)})))
     (Thread/onSpinWait)
     nil)
   "exit"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "exit expects exactly 1 argument"
                       {:function "exit" :expected 1 :actual (count args)})))
     (System/exit (int (first args))))
   "random_real"
   (fn [_ctx & args]
     (when (not= (count args) 0)
       (throw (ex-info "random_real expects exactly 0 arguments"
                       {:function "random_real" :expected 0 :actual (count args)})))
     (rand))})

(def http-client-builtins
  {"http_get"
   (fn [_ctx & args]
     (when-not (or (= (count args) 1) (= (count args) 2))
       (throw (ex-info "http_get expects 1 or 2 arguments"
                       {:function "http_get" :expected "1 or 2" :actual (count args)})))
     (let [[url timeout-ms] args]
       (java-http-request "GET" (str url) nil timeout-ms)))
   "http_post"
   (fn [_ctx & args]
     (when-not (or (= (count args) 2) (= (count args) 3))
       (throw (ex-info "http_post expects 2 or 3 arguments"
                       {:function "http_post" :expected "2 or 3" :actual (count args)})))
     (let [[url body timeout-ms] args]
       (java-http-request "POST" (str url) (str body) timeout-ms)))
   "http_request"
   (fn [_ctx & args]
     (when-not (or (= (count args) 4) (= (count args) 5))
       (throw (ex-info "http_request expects 4 or 5 arguments"
                       {:function "http_request" :expected "4 or 5" :actual (count args)})))
     (let [[method url body headers timeout-ms] args]
       (java-http-request (str method) (str url) (str body) timeout-ms headers)))})

(def json-builtins
  {"json_parse"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "json_parse expects exactly 1 argument"
                       {:function "json_parse" :expected 1 :actual (count args)})))
     (json-types/nex-json-parse (first args)))
   "json_parse_lenient"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "json_parse_lenient expects exactly 1 argument"
                       {:function "json_parse_lenient" :expected 1 :actual (count args)})))
     (json-types/nex-json-parse-lenient (first args)))
   "json_stringify"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "json_stringify expects exactly 1 argument"
                       {:function "json_stringify" :expected 1 :actual (count args)})))
     (json-types/nex-json-stringify (first args)))})

(def regex-builtins
  {"__regex_validate"
   (fn [_ctx & args]
     (when (not= (count args) 2)
       (throw (ex-info "__regex_validate expects exactly 2 arguments"
                       {:function "__regex_validate"})))
     (regex-types/regex-validate (first args) (second args)))
   "__regex_matches"
   (fn [_ctx & args]
     (when (not= (count args) 3)
       (throw (ex-info "__regex_matches expects exactly 3 arguments"
                       {:function "__regex_matches"})))
     (apply regex-types/regex-matches? args))
   "__regex_find"
   (fn [_ctx & args]
     (when (not= (count args) 3)
       (throw (ex-info "__regex_find expects exactly 3 arguments"
                       {:function "__regex_find"})))
     (apply regex-types/regex-find args))
   "__regex_find_all"
   (fn [_ctx & args]
     (when (not= (count args) 3)
       (throw (ex-info "__regex_find_all expects exactly 3 arguments"
                       {:function "__regex_find_all"})))
     (apply regex-types/regex-find-all args))
   "__regex_replace"
   (fn [_ctx & args]
     (when (not= (count args) 4)
       (throw (ex-info "__regex_replace expects exactly 4 arguments"
                       {:function "__regex_replace"})))
     (apply regex-types/regex-replace args))
   "__regex_split"
   (fn [_ctx & args]
     (when (not= (count args) 3)
       (throw (ex-info "__regex_split expects exactly 3 arguments"
                       {:function "__regex_split"})))
     (apply regex-types/regex-split args))})

(def datetime-builtins
  {"__datetime_now"
   (fn [_ctx & args]
     (when (not= (count args) 0)
       (throw (ex-info "__datetime_now expects exactly 0 arguments"
                       {:function "__datetime_now"})))
     (dt/datetime-now))
   "__datetime_from_epoch_millis"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__datetime_from_epoch_millis expects exactly 1 argument"
                       {:function "__datetime_from_epoch_millis"})))
     (dt/datetime-from-epoch-millis (first args)))
   "__datetime_parse_iso"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__datetime_parse_iso expects exactly 1 argument"
                       {:function "__datetime_parse_iso"})))
     (dt/datetime-parse-iso (first args)))
   "__datetime_make"
   (fn [_ctx & args]
     (when (not= (count args) 6)
       (throw (ex-info "__datetime_make expects exactly 6 arguments"
                       {:function "__datetime_make"})))
     (apply dt/datetime-make args))
   "__datetime_year"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__datetime_year expects exactly 1 argument"
                       {:function "__datetime_year"})))
     (dt/datetime-year (first args)))
   "__datetime_month"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__datetime_month expects exactly 1 argument"
                       {:function "__datetime_month"})))
     (dt/datetime-month (first args)))
   "__datetime_day"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__datetime_day expects exactly 1 argument"
                       {:function "__datetime_day"})))
     (dt/datetime-day (first args)))
   "__datetime_weekday"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__datetime_weekday expects exactly 1 argument"
                       {:function "__datetime_weekday"})))
     (dt/datetime-weekday (first args)))
   "__datetime_day_of_year"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__datetime_day_of_year expects exactly 1 argument"
                       {:function "__datetime_day_of_year"})))
     (dt/datetime-day-of-year (first args)))
   "__datetime_hour"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__datetime_hour expects exactly 1 argument"
                       {:function "__datetime_hour"})))
     (dt/datetime-hour (first args)))
   "__datetime_minute"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__datetime_minute expects exactly 1 argument"
                       {:function "__datetime_minute"})))
     (dt/datetime-minute (first args)))
   "__datetime_second"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__datetime_second expects exactly 1 argument"
                       {:function "__datetime_second"})))
     (dt/datetime-second (first args)))
   "__datetime_epoch_millis"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__datetime_epoch_millis expects exactly 1 argument"
                       {:function "__datetime_epoch_millis"})))
     (dt/datetime-epoch-millis (first args)))
   "__datetime_add_millis"
   (fn [_ctx & args]
     (when (not= (count args) 2)
       (throw (ex-info "__datetime_add_millis expects exactly 2 arguments"
                       {:function "__datetime_add_millis"})))
     (apply dt/datetime-add-millis args))
   "__datetime_diff_millis"
   (fn [_ctx & args]
     (when (not= (count args) 2)
       (throw (ex-info "__datetime_diff_millis expects exactly 2 arguments"
                       {:function "__datetime_diff_millis"})))
     (apply dt/datetime-diff-millis args))
   "__datetime_truncate_to_day"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__datetime_truncate_to_day expects exactly 1 argument"
                       {:function "__datetime_truncate_to_day"})))
     (dt/datetime-truncate-to-day (first args)))
   "__datetime_truncate_to_hour"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__datetime_truncate_to_hour expects exactly 1 argument"
                       {:function "__datetime_truncate_to_hour"})))
     (dt/datetime-truncate-to-hour (first args)))
   "__datetime_format_iso"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__datetime_format_iso expects exactly 1 argument"
                       {:function "__datetime_format_iso"})))
     (dt/datetime-format-iso (first args)))})

(def path-query-builtins
  "Read-only path inspection and navigation."
  {"__path_exists"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__path_exists expects exactly 1 argument"
                       {:function "__path_exists"})))
     (rt/path-exists? (str (first args))))
   "__path_is_file"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__path_is_file expects exactly 1 argument"
                       {:function "__path_is_file"})))
     (rt/path-is-file? (str (first args))))
   "__path_is_directory"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__path_is_directory expects exactly 1 argument"
                       {:function "__path_is_directory"})))
     (rt/path-is-directory? (str (first args))))
   "__path_name"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__path_name expects exactly 1 argument"
                       {:function "__path_name"})))
     (rt/path-name (str (first args))))
   "__path_extension"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__path_extension expects exactly 1 argument"
                       {:function "__path_extension"})))
     (rt/path-extension (str (first args))))
   "__path_name_without_extension"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__path_name_without_extension expects exactly 1 argument"
                       {:function "__path_name_without_extension"})))
     (rt/path-name-without-extension (str (first args))))
   "__path_absolute"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__path_absolute expects exactly 1 argument"
                       {:function "__path_absolute"})))
     (str (rt/path-absolute (str (first args)))))
   "__path_normalize"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__path_normalize expects exactly 1 argument"
                       {:function "__path_normalize"})))
     (str (rt/path-normalize (str (first args)))))
   "__path_size"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__path_size expects exactly 1 argument"
                       {:function "__path_size"})))
     (rt/path-size (str (first args))))
   "__path_modified_time"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__path_modified_time expects exactly 1 argument"
                       {:function "__path_modified_time"})))
     (rt/path-modified-time (str (first args))))
   "__path_parent"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__path_parent expects exactly 1 argument"
                       {:function "__path_parent"})))
     (rt/path-parent (str (first args))))
   "__path_child"
   (fn [_ctx & args]
     (when (not= (count args) 2)
       (throw (ex-info "__path_child expects exactly 2 arguments"
                       {:function "__path_child"})))
     (rt/path-child (str (first args)) (str (second args))))
   "__path_list"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__path_list expects exactly 1 argument"
                       {:function "__path_list"})))
     (rt/path-list (str (first args))))})

(def path-mutation-builtins
  "Filesystem-mutating path operations (create/delete/copy/move)."
  {"__path_create_file"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__path_create_file expects exactly 1 argument"
                       {:function "__path_create_file"})))
     (rt/path-create-file (str (first args))))
   "__path_create_directory"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__path_create_directory expects exactly 1 argument"
                       {:function "__path_create_directory"})))
     (rt/path-create-directory (str (first args))))
   "__path_create_directories"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__path_create_directories expects exactly 1 argument"
                       {:function "__path_create_directories"})))
     (rt/path-create-directories (str (first args))))
   "__path_delete"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__path_delete expects exactly 1 argument"
                       {:function "__path_delete"})))
     (rt/path-delete (str (first args))))
   "__path_delete_tree"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__path_delete_tree expects exactly 1 argument"
                       {:function "__path_delete_tree"})))
     (rt/path-delete-tree (str (first args))))
   "__path_copy"
   (fn [_ctx & args]
     (when (not= (count args) 2)
       (throw (ex-info "__path_copy expects exactly 2 arguments"
                       {:function "__path_copy"})))
     (rt/path-copy (str (first args)) (str (second args))))
   "__path_move"
   (fn [_ctx & args]
     (when (not= (count args) 2)
       (throw (ex-info "__path_move expects exactly 2 arguments"
                       {:function "__path_move"})))
     (rt/path-move (str (first args)) (str (second args))))})

(def path-io-builtins
  "Whole-file text read/write helpers."
  {"__path_read_text"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__path_read_text expects exactly 1 argument"
                       {:function "__path_read_text"})))
     (rt/path-read-text (str (first args))))
   "__path_write_text"
   (fn [_ctx & args]
     (when (not= (count args) 2)
       (throw (ex-info "__path_write_text expects exactly 2 arguments"
                       {:function "__path_write_text"})))
     (rt/path-write-text (str (first args)) (str (second args))))
   "__path_append_text"
   (fn [_ctx & args]
     (when (not= (count args) 2)
       (throw (ex-info "__path_append_text expects exactly 2 arguments"
                       {:function "__path_append_text"})))
     (rt/path-append-text (str (first args)) (str (second args))))})

(def path-builtins
  (merge path-query-builtins path-mutation-builtins path-io-builtins))

(def file-builtins
  {"__text_file_open_read"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__text_file_open_read expects exactly 1 argument"
                       {:function "__text_file_open_read"})))
     (rt/text-file-open-read (str (first args))))
   "__text_file_open_write"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__text_file_open_write expects exactly 1 argument"
                       {:function "__text_file_open_write"})))
     (rt/text-file-open-write (str (first args))))
   "__text_file_open_append"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__text_file_open_append expects exactly 1 argument"
                       {:function "__text_file_open_append"})))
     (rt/text-file-open-append (str (first args))))
   "__text_file_read_line"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__text_file_read_line expects exactly 1 argument"
                       {:function "__text_file_read_line"})))
     (rt/text-file-read-line (first args)))
   "__text_file_write"
   (fn [_ctx & args]
     (when (not= (count args) 2)
       (throw (ex-info "__text_file_write expects exactly 2 arguments"
                       {:function "__text_file_write"})))
     (rt/text-file-write (first args) (str (second args))))
   "__text_file_close"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__text_file_close expects exactly 1 argument"
                       {:function "__text_file_close"})))
     (rt/text-file-close (first args)))
   "__binary_file_open_read"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__binary_file_open_read expects exactly 1 argument"
                       {:function "__binary_file_open_read"})))
     (rt/binary-file-open-read (str (first args))))
   "__binary_file_open_write"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__binary_file_open_write expects exactly 1 argument"
                       {:function "__binary_file_open_write"})))
     (rt/binary-file-open-write (str (first args))))
   "__binary_file_open_append"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__binary_file_open_append expects exactly 1 argument"
                       {:function "__binary_file_open_append"})))
     (rt/binary-file-open-append (str (first args))))
   "__binary_file_read_all"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__binary_file_read_all expects exactly 1 argument"
                       {:function "__binary_file_read_all"})))
     (rt/binary-file-read-all (first args)))
   "__binary_file_read"
   (fn [_ctx & args]
     (when (not= (count args) 2)
       (throw (ex-info "__binary_file_read expects exactly 2 arguments"
                       {:function "__binary_file_read"})))
     (rt/binary-file-read (first args) (second args)))
   "__binary_file_write"
   (fn [_ctx & args]
     (when (not= (count args) 2)
       (throw (ex-info "__binary_file_write expects exactly 2 arguments"
                       {:function "__binary_file_write"})))
     (rt/binary-file-write (first args) (second args)))
   "__binary_file_position"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__binary_file_position expects exactly 1 argument"
                       {:function "__binary_file_position"})))
     (rt/binary-file-position (first args)))
   "__binary_file_seek"
   (fn [_ctx & args]
     (when (not= (count args) 2)
       (throw (ex-info "__binary_file_seek expects exactly 2 arguments"
                       {:function "__binary_file_seek"})))
     (rt/binary-file-seek (first args) (second args)))
   "__binary_file_close"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__binary_file_close expects exactly 1 argument"
                       {:function "__binary_file_close"})))
     (rt/binary-file-close (first args)))
   "__byte_array_make"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__byte_array_make expects exactly 1 argument"
                       {:function "__byte_array_make"})))
     (rt/byte-array-make (nth args 0)))
   "__byte_array_from_array"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__byte_array_from_array expects exactly 1 argument"
                       {:function "__byte_array_from_array"})))
     (rt/byte-array-from-array (nth args 0)))
   "__byte_array_from_java"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__byte_array_from_java expects exactly 1 argument"
                       {:function "__byte_array_from_java"})))
     (rt/byte-array-from-java (nth args 0)))
   "__byte_array_length"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__byte_array_length expects exactly 1 argument"
                       {:function "__byte_array_length"})))
     (rt/byte-array-length (nth args 0)))
   "__byte_array_get"
   (fn [_ctx & args]
     (when (not= (count args) 2)
       (throw (ex-info "__byte_array_get expects exactly 2 arguments"
                       {:function "__byte_array_get"})))
     (rt/byte-array-get (nth args 0), (nth args 1)))
   "__byte_array_set"
   (fn [_ctx & args]
     (when (not= (count args) 3)
       (throw (ex-info "__byte_array_set expects exactly 3 arguments"
                       {:function "__byte_array_set"})))
     (rt/byte-array-set! (nth args 0), (nth args 1), (nth args 2)))
   "__byte_array_slice"
   (fn [_ctx & args]
     (when (not= (count args) 3)
       (throw (ex-info "__byte_array_slice expects exactly 3 arguments"
                       {:function "__byte_array_slice"})))
     (rt/byte-array-slice (nth args 0), (nth args 1), (nth args 2)))
   "__byte_array_to_array"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__byte_array_to_array expects exactly 1 argument"
                       {:function "__byte_array_to_array"})))
     (rt/byte-array-to-array (nth args 0)))
   "__byte_array_equals"
   (fn [_ctx & args]
     (when (not= (count args) 2)
       (throw (ex-info "__byte_array_equals expects exactly 2 arguments"
                       {:function "__byte_array_equals"})))
     (rt/byte-array-equals (nth args 0), (nth args 1)))
   "__byte_array_hash"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__byte_array_hash expects exactly 1 argument"
                       {:function "__byte_array_hash"})))
     (rt/byte-array-hash (nth args 0)))
   "__byte_array_fill"
   (fn [_ctx & args]
     (when (not= (count args) 2)
       (throw (ex-info "__byte_array_fill expects exactly 2 arguments"
                       {:function "__byte_array_fill"})))
     (rt/byte-array-fill! (nth args 0), (nth args 1)))
   "__byte_array_concat"
   (fn [_ctx & args]
     (when (not= (count args) 2)
       (throw (ex-info "__byte_array_concat expects exactly 2 arguments"
                       {:function "__byte_array_concat"})))
     (rt/byte-array-concat (nth args 0), (nth args 1)))
   "__byte_array_copy_into"
   (fn [_ctx & args]
     (when (not= (count args) 3)
       (throw (ex-info "__byte_array_copy_into expects exactly 3 arguments"
                       {:function "__byte_array_copy_into"})))
     (rt/byte-array-copy-into! (nth args 0), (nth args 1), (nth args 2)))
   "__byte_array_index_of"
   (fn [_ctx & args]
     (when (not= (count args) 2)
       (throw (ex-info "__byte_array_index_of expects exactly 2 arguments"
                       {:function "__byte_array_index_of"})))
     (rt/byte-array-index-of (nth args 0), (nth args 1)))
   "__byte_array_compare"
   (fn [_ctx & args]
     (when (not= (count args) 2)
       (throw (ex-info "__byte_array_compare expects exactly 2 arguments"
                       {:function "__byte_array_compare"})))
     (rt/byte-array-compare (nth args 0), (nth args 1)))
   "__byte_array_to_hex"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__byte_array_to_hex expects exactly 1 argument"
                       {:function "__byte_array_to_hex"})))
     (rt/byte-array-to-hex (nth args 0)))
   "__byte_array_to_utf8"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "__byte_array_to_utf8 expects exactly 1 argument"
                       {:function "__byte_array_to_utf8"})))
     (rt/byte-array-to-utf8 (nth args 0)))})

(def http-server-builtins
  {"http_server_create"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "http_server_create expects exactly 1 argument"
                       {:function "http_server_create" :expected 1 :actual (count args)})))
     (make-http-server-handle (int (first args))))
   "http_server_get"
   (fn [_ctx & args]
     (when (not= (count args) 3)
       (throw (ex-info "http_server_get expects exactly 3 arguments"
                       {:function "http_server_get" :expected 3 :actual (count args)})))
     (let [[handle path handler] args]
       (do
         (swap! (get-in handle [:routes "GET"]) conj {:path-pattern (str path)
                                                      :handler handler})
         nil)))
   "http_server_post"
   (fn [_ctx & args]
     (when (not= (count args) 3)
       (throw (ex-info "http_server_post expects exactly 3 arguments"
                       {:function "http_server_post" :expected 3 :actual (count args)})))
     (let [[handle path handler] args]
       (do
         (swap! (get-in handle [:routes "POST"]) conj {:path-pattern (str path)
                                                       :handler handler})
         nil)))
   "http_server_put"
   (fn [_ctx & args]
     (when (not= (count args) 3)
       (throw (ex-info "http_server_put expects exactly 3 arguments"
                       {:function "http_server_put" :expected 3 :actual (count args)})))
     (let [[handle path handler] args]
       (do
         (swap! (get-in handle [:routes "PUT"]) conj {:path-pattern (str path)
                                                      :handler handler})
         nil)))
   "http_server_delete"
   (fn [_ctx & args]
     (when (not= (count args) 3)
       (throw (ex-info "http_server_delete expects exactly 3 arguments"
                       {:function "http_server_delete" :expected 3 :actual (count args)})))
     (let [[handle path handler] args]
       (do
         (swap! (get-in handle [:routes "DELETE"]) conj {:path-pattern (str path)
                                                         :handler handler})
         nil)))
   "http_server_start"
   (fn [ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "http_server_start expects exactly 1 argument"
                       {:function "http_server_start" :expected 1 :actual (count args)})))
     (start-http-server! ctx (first args)))
   "http_server_stop"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "http_server_stop expects exactly 1 argument"
                       {:function "http_server_stop" :expected 1 :actual (count args)})))
     (let [handle (first args)
           server @(:server handle)]
       (when server
         (.stop ^com.sun.net.httpserver.HttpServer server 0)
         (reset! (:server handle) nil))
       nil))
   "http_server_is_running"
   (fn [_ctx & args]
     (when (not= (count args) 1)
       (throw (ex-info "http_server_is_running expects exactly 1 argument"
                       {:function "http_server_is_running" :expected 1 :actual (count args)})))
     (some? @(:server (first args))))})

(defn- host-arg
  "A free builtin's argument as the host functions behind it take it: a
   String with characters outside the BMP as its java.lang.String text."
  [v]
  (if (rt/nex-wide-string? v) (rt/host-string v) v))

(defn- nex-result
  "A free builtin's result as a Nex value: host text (a path, a line read
   from a file, a regex match, an HTTP body) as a Nex String, and so each
   String in an Array it made."
  [r]
  (cond
    (string? r) (rt/->nex-string r)
    (instance? java.util.ArrayList r)
    (let [^java.util.ArrayList a r]
      (dotimes [i (.size a)]
        (let [x (.get a i)]
          (when (string? x) (.set a i (rt/->nex-string x)))))
      a)
    :else r))

(defn- strings-at-boundary
  "F, a free builtin (fn [ctx & args]), taking and giving Nex Strings in
   either form (see nex.types.runtime \"Strings\")."
  [f]
  (fn [ctx & args]
    (nex-result (apply f ctx (map host-arg args)))))

(def builtins
  "Free (target-less) builtin functions, grouped by domain."
  (update-vals (merge core-builtins
                      http-client-builtins
                      json-builtins
                      regex-builtins
                      datetime-builtins
                      path-builtins
                      file-builtins
                      http-server-builtins)
               strings-at-boundary))
