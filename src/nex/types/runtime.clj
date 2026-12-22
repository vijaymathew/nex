(ns nex.types.runtime
  (:require [clojure.string :as str]))

(declare nex-set? nex-integer? ->nex-integer nex-int->number nex-hash-code)

(defn nex-array [] (java.util.ArrayList.))
(defn nex-array-from [coll] (java.util.ArrayList. ^java.util.Collection (vec coll)))
(defn nex-array? [v] (instance? java.util.ArrayList v))
;; Nex Integer indices are BigInt on JS; convert to a plain number for the host
;; collection. nex-int->number is identity on the JVM (a long index works as-is).
(defn nex-array-get [arr idx] (let [idx (nex-int->number idx)] (.get ^java.util.List arr (int idx))))
(defn nex-array-add [arr val]
  (do
    (.add ^java.util.List arr val)
    nil))
(defn nex-array-add-at [arr idx val]
  (let [idx (nex-int->number idx)]
    (do
      (.add ^java.util.List arr (int idx) val)
      nil)))
(defn nex-array-set [arr idx val]
  (let [idx (nex-int->number idx)]
    (do
      (.set ^java.util.List arr (int idx) val)
      nil)))
(defn nex-array-size [arr] (.size ^java.util.List arr))
(defn nex-array-empty? [arr] (.isEmpty ^java.util.List arr))
(defn nex-array-contains [arr elem] (.contains ^java.util.List arr elem))
(defn nex-array-index-of [arr elem] (.indexOf ^java.util.List arr elem))
(defn nex-array-remove [arr idx]
  (let [idx (nex-int->number idx)]
    (do
      (.remove ^java.util.ArrayList arr ^int (int idx))
      nil)))
(defn nex-array-reverse [arr] (java.util.ArrayList. ^java.util.Collection (.reversed ^java.util.List arr)))
(defn nex-array-sort [arr] (.sort ^java.util.List arr nil))
(defn nex-array-slice [arr start end]
  (let [start (nex-int->number start)
        end (nex-int->number end)
        len (.size ^java.util.List arr)
        resolve (fn [i] (-> (if (< i 0) (+ len i) i) (max 0) (min len)))
        s (resolve start)
        e (resolve end)]
    (java.util.ArrayList. ^java.util.Collection (.subList ^java.util.List arr (int s) (int e)))))

(defn nex-array-take [arr n]
  (let [n (nex-int->number n)
        len (.size ^java.util.List arr)
        end (-> n (max 0) (min len))]
    (java.util.ArrayList. ^java.util.Collection (.subList ^java.util.List arr (int 0) (int end)))))

(defn nex-array-drop [arr n]
  (let [n (nex-int->number n)
        len (.size ^java.util.List arr)
        start (-> n (max 0) (min len))]
    (java.util.ArrayList. ^java.util.Collection (.subList ^java.util.List arr (int start) (int len)))))

(defn nex-array-take-last [arr n]
  (let [n (nex-int->number n)
        len (.size ^java.util.List arr)
        start (-> len (- (max 0 n)) (max 0))]
    (java.util.ArrayList. ^java.util.Collection (.subList ^java.util.List arr (int start) (int len)))))

(defn nex-array-drop-last [arr n]
  (let [n (nex-int->number n)
        len (.size ^java.util.List arr)
        end (-> len (- (max 0 n)) (max 0))]
    (java.util.ArrayList. ^java.util.Collection (.subList ^java.util.List arr (int 0) (int end)))))
(defn nex-array-concat [arr other]
  (doto (java.util.ArrayList. ^java.util.Collection arr)
    (.addAll ^java.util.Collection other)))
(defn nex-array-str [formatter arr]
  (str "[" (str/join ", " (map formatter arr)) "]"))

;; ---------------------------------------------------------------------------
;; Value semantics for Set/Map: equality and hashing are injected so the
;; collections can match elements/keys by Nex equality. They default to structural
;; (host =/hash, value-based for Nex records on both backends); the interpreter
;; binds richer versions that honour a class's `equals`/`hash` overrides.
;; ---------------------------------------------------------------------------

(def ^:dynamic *value-equals*
  "Equality used for Set/Map membership and dedup. nil => structural host equality."
  nil)

(def ^:dynamic *value-hash*
  "Hash used to bucket Set elements and Map keys. nil => structural host hash."
  nil)

(defn value-equals? [a b] (if *value-equals* (*value-equals* a b) (= a b)))
(defn value-hash [v] (if *value-hash* (*value-hash* v) (nex-hash-code v)))

;; ---------------------------------------------------------------------------
;; Map: a portable, value-semantics collection (companion to Set below).
;;
;; Backed by plain Clojure data behind a single mutable cell rather than a host
;; HashMap/js.Map, so keys are matched by Nex equality on every backend (host maps
;; key by structural hashing on the JVM but reference identity on JS). A map is a
;; tagged map { :state (atom { :keys  <insertion-ordered key vector>,
;;                             :index <key-hash -> vector of [k v] pairs> }) }.
;; Keys keep insertion order on both backends. put/remove mutate the cell, so the
;; reference (and its aliases) observe updates as before.
;; ---------------------------------------------------------------------------

(defn nex-map [] {:nex-builtin-type :NexMap :state (atom {:keys [] :index {}})})

;; Portable map (the interpreter's representation). The compiled JVM/JS backends
;; still pass a host HashMap/js.Map through the shared interpreter bridge, so the
;; accessors below also accept a host map (the `:else` branches). Phase 4 removes
;; the host representation and the dual handling.
(defn portable-map?
  "Only the portable tagged map, unlike nex-map?, which also accepts a host map."
  [v]
  (and (map? v) (= (:nex-builtin-type v) :NexMap)))
(defn nex-map? [v]
  (or (portable-map? v)
      (instance? java.util.HashMap v)))

(defn- map-find-pair [state k]
  (some #(when (value-equals? (first %) k) %)
        (get (:index state) (value-hash k))))

(defn nex-map-entries
  "The map's [k v] pairs (insertion order for portable maps)."
  [m]
  (if (portable-map? m)
    (let [s @(:state m)] (map #(map-find-pair s %) (:keys s)))
    (map (fn [^java.util.Map$Entry e] [(.getKey e) (.getValue e)])
         (.entrySet ^java.util.Map m))))

(defn nex-map-get [m k]
  (if (portable-map? m)
    (when-let [pair (map-find-pair @(:state m) k)] (second pair))
    (.get ^java.util.Map m k)))
(defn nex-map-contains-key [m k]
  (if (portable-map? m)
    (boolean (map-find-pair @(:state m) k))
    (.containsKey ^java.util.Map m k)))

(defn nex-map-put [m k v]
  (if (portable-map? m)
    (swap! (:state m)
           (fn [{:keys [index] :as s}]
             (let [h (value-hash k)
                   bucket (get index h [])
                   i (first (keep-indexed (fn [idx p] (when (value-equals? (first p) k) idx)) bucket))]
               (if i
                 (assoc-in s [:index h i] [k v])
                 (-> s
                     (update :keys conj k)
                     (assoc-in [:index h] (conj bucket [k v])))))))
    (.put ^java.util.Map m k v))
  nil)

(defn nex-map-remove [m k]
  (if (portable-map? m)
    (swap! (:state m)
           (fn [{:keys [keys index] :as s}]
             (let [h (value-hash k)
                   new-bucket (filterv #(not (value-equals? (first %) k)) (get index h []))]
               (-> s
                   (assoc :keys (filterv #(not (value-equals? % k)) keys))
                   (assoc :index (if (seq new-bucket) (assoc index h new-bucket) (dissoc index h)))))))
    (.remove ^java.util.Map m k))
  nil)

(defn nex-map-size [m]
  (if (portable-map? m)
    (count (:keys @(:state m)))
    (.size ^java.util.Map m)))
(defn nex-map-empty? [m]
  (if (portable-map? m)
    (empty? (:keys @(:state m)))
    (.isEmpty ^java.util.Map m)))
(defn nex-map-keys [m] (nex-array-from (map first (nex-map-entries m))))
(defn nex-map-values [m] (nex-array-from (map second (nex-map-entries m))))
(defn nex-map-from [pairs]
  (let [m (nex-map)]
    (doseq [[k v] pairs] (nex-map-put m k v))
    m))
(defn nex-host-map-from
  "Build a host-backed map (the representation the compiled backend uses).
   LinkedHashMap, not HashMap: `pairs` arrives in the source map's own
   insertion order (see nex-clone-value), and a plain HashMap would scramble
   it to hash-bucket order."
  [pairs]
  (let [m (java.util.LinkedHashMap.)] (doseq [[k v] pairs] (.put m k v)) m))
(defn nex-map-str [formatter m]
  (str "{"
       (str/join ", " (map (fn [[k v]] (str (formatter k) ": " (formatter v)))
                           (nex-map-entries m)))
       "}"))

;; ---------------------------------------------------------------------------
;; Set: a portable, value-semantics collection.
;;
;; Backed by plain immutable Clojure data rather than a host LinkedHashSet/js.Set,
;; so element identity is decided by Nex equality on every backend instead of host
;; hashing (structural on the JVM, but reference-based on JS). A set is a tagged map
;; { :nex-builtin-type :NexSet
;;   :state (atom { :items <deduped vector, insertion order>, :index <hash -> vector of items> }) }.
;; Mirroring nex-map's :state-atom shape lets add!/remove! mutate the cell in
;; place -- the reference (and its aliases) observe the update, same as put/
;; remove on a map -- without disturbing nex-deep-equals?/nex-structural-hash,
;; which already compare Set/Map by dereferenced content rather than raw `=`.
;;
;; Element equality/hashing use the shared injected *value-equals*/*value-hash*
;; defined above (structural by default, override-aware when the interpreter binds
;; them).
;; ---------------------------------------------------------------------------

;; Portable set (the interpreter's representation). As with maps, the compiled
;; backends bridge a host LinkedHashSet/js.Set through the interpreter, so the read
;; accessors also accept a host set (the `:else` branches). Phase 4 removes this.
(defn portable-set?
  "Only the portable tagged set, unlike nex-set?, which also accepts a host set."
  [v]
  (and (map? v) (= (:nex-builtin-type v) :NexSet)))
(defn nex-set? [v]
  (or (portable-set? v)
      (instance? java.util.LinkedHashSet v)))

(defn- set-bucket-member? [index v]
  (boolean (some #(value-equals? % v) (get index (value-hash v)))))

(defn- set-conj [{:keys [index] :as state} v]
  (if (set-bucket-member? index v)
    state
    (-> state
        (update :items conj v)
        (update :index update (value-hash v) (fnil conj []) v))))

(defn- set-disj [{:keys [index] :as state} v]
  (if-not (set-bucket-member? index v)
    state
    (let [h (value-hash v)
          bucket (filterv #(not (value-equals? % v)) (get index h))]
      (-> state
          (update :items (fn [items] (filterv #(not (value-equals? % v)) items)))
          (assoc :index (if (seq bucket) (assoc index h bucket) (dissoc index h)))))))

(defn nex-set [] {:nex-builtin-type :NexSet :state (atom {:items [] :index {}})})
(defn nex-set-from [coll]
  {:nex-builtin-type :NexSet :state (atom (reduce set-conj {:items [] :index {}} coll))})
(defn nex-host-set-from
  "Build a host-backed set (the representation the compiled backend uses)."
  [coll]
  (let [s (java.util.LinkedHashSet.)] (doseq [e coll] (.add s e)) s))
(defn nex-set-seq
  "The set's elements as a seq, in insertion order."
  [s]
  (if (portable-set? s)
    (:items @(:state s))
    (seq s)))
(defn nex-host-collections
  "V with every portable map or set in it (the interpreter's representation)
   replaced by the host one the compiled backend expects, looking inside
   arrays, maps and sets. Compiled code takes a Map or Set value to be a host
   collection outright, so one the interpreter built (a REPL cell it ran)
   failed with a ClassCastException the first time a compiled cell used it.
   An array is updated in place, so every reference to it sees the change;
   a portable map or set becomes a new host one."
  ([v] (nex-host-collections v (java.util.IdentityHashMap.)))
  ([v ^java.util.IdentityHashMap seen]
   (cond
     (portable-map? v)
     (nex-host-map-from (map (fn [[k x]] [(nex-host-collections k seen) (nex-host-collections x seen)])
                             (nex-map-entries v)))

     (portable-set? v)
     (nex-host-set-from (map #(nex-host-collections % seen) (nex-set-seq v)))

     (and (instance? java.util.ArrayList v) (not (.containsKey seen v)))
     (let [^java.util.ArrayList a v]
       (.put seen a true)
       (dotimes [i (.size a)]
         (let [e (.get a i)
               e' (nex-host-collections e seen)]
           (when-not (identical? e e') (.set a i e'))))
       a)

     (and (instance? java.util.Map v) (not (.containsKey seen v)))
     (let [^java.util.Map m v]
       (.put seen m true)
       (doseq [^java.util.Map$Entry e (vec (.entrySet m))]
         (let [x (.getValue e)
               x' (nex-host-collections x seen)]
           (when-not (identical? x x') (.put m (.getKey e) x'))))
       m)

     :else v)))

(defn nex-set-contains [s v]
  (cond
    (portable-set? s) (set-bucket-member? (:index @(:state s)) v)
    ;; No richer equality bound: the common case, where s is a compiled-
    ;; backend host LinkedHashSet whose elements already carry Nex-correct
    ;; equals/hashCode (emit.clj's :object-equals/:object-hash-code override
    ;; on every user class; boxed scalars match natively) -- trust the host
    ;; Set's own O(1)-average lookup instead of a linear value-equals? scan.
    (nil? *value-equals*) (.contains ^java.util.Set s v)
    :else (boolean (some #(value-equals? % v) (nex-set-seq s)))))
(defn nex-set-size [s]
  (if (portable-set? s)
    (count (:items @(:state s)))
    (.size ^java.util.Set s)))
(defn nex-set-empty? [s]
  (if (portable-set? s)
    (empty? (:items @(:state s)))
    (.isEmpty ^java.util.Set s)))
(defn nex-set-union [a b]
  (nex-set-from (concat (nex-set-seq a) (nex-set-seq b))))
(defn nex-set-difference [a b]
  (nex-set-from (remove #(nex-set-contains b %) (nex-set-seq a))))
(defn nex-set-intersection [a b]
  (nex-set-from (filter #(nex-set-contains b %) (nex-set-seq a))))
(defn nex-set-symmetric-difference [a b]
  (nex-set-from (concat (remove #(nex-set-contains b %) (nex-set-seq a))
                        (remove #(nex-set-contains a %) (nex-set-seq b)))))
(defn nex-set-str [formatter s]
  (str "#{" (str/join ", " (map formatter (nex-set-seq s))) "}"))
(defn nex-set-to-array [s] (nex-array-from (nex-set-seq s)))

(defn nex-set-add!
  "Add v to s, mutating it in place (like nex-map-put) so the reference and its
   aliases observe the update. A duplicate per Nex value-equality is a no-op,
   preserving the set's no-duplicates invariant."
  [s v]
  (cond
    (portable-set? s) (swap! (:state s) set-conj v)
    ;; See nex-set-contains: with no bound override, the host Set's own
    ;; equals/hashCode already decide membership correctly, so its native add
    ;; (itself a no-op on a duplicate) replaces the linear pre-check + add.
    (nil? *value-equals*) (.add ^java.util.Set s v)
    :else (when-not (some #(value-equals? % v) (nex-set-seq s))
            (.add ^java.util.Set s v)))
  nil)

(defn nex-set-remove!
  "Remove the element Nex-equal to v from s, mutating it in place. A value
   with no match is a no-op."
  [s v]
  (cond
    (portable-set? s) (swap! (:state s) set-disj v)
    ;; See nex-set-contains: with no bound override, the host Set's own
    ;; equals/hashCode already decide membership correctly, so a single
    ;; native remove replaces the linear scan + removal loop.
    (nil? *value-equals*) (.remove ^java.util.Set s v)
    :else (doseq [e (filterv #(value-equals? % v) (vec (nex-set-seq s)))]
            (.remove ^java.util.Set s e)))
  nil)

;; Bitwise operators are a 32-bit island: they mask operands to int32 and the
;; interpreter/compiler agree on that. On JS a Nex Integer is a BigInt, which
;; cannot be mixed with `number` in a bit op, so int32/bit-index convert through
;; `js/Number` on the way in, and `i32->int` lifts the int32 result back to the
;; Nex Integer representation on the way out.
(defn- int32 [n]
  ;; Truncate, never range-check: values outside int32 keep their low 32 bits
  ;; (`(int n)` would raise), matching the compiled backend's l2i truncation.
  (unchecked-int (long n)))

(defn- bit-index [n]
  (bit-and (unchecked-int (long n)) 31))

(defn- i32->int [v] (->nex-integer v))

(defn nex-bitwise-left-shift [n shift]
  (i32->int (int32 (bit-shift-left (int32 n) (bit-index shift)))))

(defn nex-bitwise-right-shift [n shift]
  (i32->int (int32 (bit-shift-right (int32 n) (bit-index shift)))))

(defn nex-bitwise-logical-right-shift [n shift]
  (i32->int
   (long (bit-shift-right (bit-and 0xFFFFFFFF (long (int32 n)))
                          (bit-index shift)))))

(defn nex-bitwise-rotate-left [n shift]
  (i32->int
   (Integer/rotateLeft (int32 n) (bit-index shift))))

(defn nex-bitwise-rotate-right [n shift]
  (i32->int
   (Integer/rotateRight (int32 n) (bit-index shift))))

(defn nex-bitwise-and [n other]
  (i32->int (int32 (bit-and (int32 n) (int32 other)))))

(defn nex-bitwise-or [n other]
  (i32->int (int32 (bit-or (int32 n) (int32 other)))))

(defn nex-bitwise-xor [n other]
  (i32->int (int32 (bit-xor (int32 n) (int32 other)))))

(defn nex-bitwise-not [n]
  (i32->int (int32 (bit-not (int32 n)))))

(defn nex-bitwise-is-set [n idx]
  (not (zero? (bit-and (int32 n) (bit-shift-left 1 (bit-index idx))))))

(defn nex-bitwise-set [n idx]
  (i32->int (int32 (bit-or (int32 n) (bit-shift-left 1 (bit-index idx))))))

(defn nex-bitwise-unset [n idx]
  (i32->int (int32 (bit-and (int32 n) (bit-not (bit-shift-left 1 (bit-index idx)))))))

(defn nex-abs [n]
  (if (neg? n) (- n) n))

(defn nex-round [n] (Math/round (double n)))

;; ---------------------------------------------------------------------------
;; Integer (Int64) representation
;;
;; On the JVM a Nex Integer is a Clojure `long` — 64-bit, and Clojure's +/-/*
;; already raise on overflow. On JavaScript a Nex Integer is a `BigInt`, so the
;; full signed 64-bit range is exact and overflow is detectable; a plain JS
;; `number` (IEEE binary64) would silently lose precision past 2^53. These
;; helpers centralize the representation so the shared interpreter and runtime
;; stay backend-agnostic. (See docs/md/NUMERIC_TOWER.md, Phase 4.)
;;
;; cljs facts these rely on (probed): native + - * / % < > <= >= = bit-* work on
;; BigInt; `js/BigInt.asIntN` wraps to 64 bits; `min`/`max`/`compare`/`quot`/
;; `rem`/`even?`/`odd?` and any BigInt<->number mix do NOT — hence the helpers.

(defn nex-integer?
  "True when v is a Nex Integer value in this host's representation."
  [v]
  (integer? v))

(defn ->nex-integer
  "Coerce a number, numeric string, or Integer to the host Integer representation."
  [v]
  (if (string? v) (Long/parseLong v) (long v)))

(defn nex-byte?
  "True when v is a Nex Byte. A Byte is a boxed java.lang.Short holding 0..255:
   Short is otherwise unused by Nex, so the box type is a runtime tag that lets
   a value be told apart from an Integer (a Long) while still behaving as an
   integer in host arithmetic and comparison. (java.lang.Byte is signed and would
   need masking everywhere.)"
  [v]
  (instance? Short v))

(def ^:private ^"[Ljava.lang.Short;" byte-box-cache
  ;; Short.valueOf only caches -128..127, so 128..255 would allocate a fresh box
  ;; on every conversion. Cache the whole Byte range, as Byte.valueOf does.
  (let [a (make-array Short 256)]
    (dotimes [i 256] (aset a i (Short/valueOf (short i))))
    a))

(defn ->nex-byte
  "Coerce an integer in 0..255 to a Nex Byte; raises when out of range.
   Returns a shared, cached Short box."
  [v]
  (let [n (long v)]
    (when-not (<= 0 n 255)
      (throw (ex-info (str "Byte value must be in range 0..255, got " n) {:value n :builtin-kind "Conversion_Error"})))
    (aget byte-box-cache (int n))))

(declare ->nex-char ->nex-string)

(defn java->nex
  "Normalize a value coming back from a Java call. A Java `short` is a
   java.lang.Short, which Nex reserves as the tag for Byte (see nex-byte?); the
   typechecker types a Java short as Integer, so hand it back as the Long an
   Integer is. A Java `int` likewise comes back as the Long the compiled
   backend already makes of it: left a java.lang.Integer, it compared equal in
   Nex but not as a key in a Java collection (`map.containsKey(Key.LEFT)` after
   `map.put(e.getKeyCode(), ...)`), so the two backends disagreed."
  [v]
  (cond
    (or (instance? Short v) (instance? Integer v)) (long v)
    ;; A Java `char` is a Nex Char.
    (instance? Character v) (->nex-char v)
    ;; A Java String is a Nex String, in the form its text calls for.
    (instance? String v) (->nex-string v)
    :else v))

;; Integer16 and Integer32 are signed fixed-width integers. Unlike Byte (a
;; java.lang.Short, see nex-byte?) they cannot borrow a host boxed class as their
;; runtime tag: java.lang.Integer is what Clojure interop returns for every plain
;; `int` (string lengths, `count`, hash codes), so it would misclassify ordinary
;; Integers. They are small wrapper types instead. A wrapper is deliberately not a
;; java.lang.Number, so a numeric path that forgets to unwrap it fails loudly
;; rather than miscomputing; `sized->long` is the one unwrap.
(deftype NexInt16 [^long v]
  Object
  (toString [_] (Long/toString v))
  (equals [_ o] (and (instance? NexInt16 o) (== v (.v ^NexInt16 o))))
  (hashCode [_] (Long/hashCode v))
  Comparable
  (compareTo [_ o] (Long/compare v (.v ^NexInt16 o))))

(deftype NexInt32 [^long v]
  Object
  (toString [_] (Long/toString v))
  (equals [_ o] (and (instance? NexInt32 o) (== v (.v ^NexInt32 o))))
  (hashCode [_] (Long/hashCode v))
  Comparable
  (compareTo [_ o] (Long/compare v (.v ^NexInt32 o))))

;; Char is a Unicode code point, 0..0x10FFFF, held in a JVM int. A
;; java.lang.Character holds only 16 bits, so it cannot hold a character
;; outside the Basic Multilingual Plane (an emoji); and java.lang.Integer is
;; what Java interop returns for every plain `int`, so it cannot be the tag
;; either (see NexInt16 above). NexChar is the runtime value of a Char on both
;; backends: compiled code keeps a Char as a JVM int (IR :char) and boxes it
;; to one of these only where an object is needed. Its toString is the
;; character itself, so `str` of a Char is the one-character String.
(deftype NexChar [^int cp]
  Object
  (toString [_] (String. (Character/toChars cp)))
  (equals [_ o] (and (instance? NexChar o) (== cp (.cp ^NexChar o))))
  (hashCode [_] cp)
  Comparable
  (compareTo [_ o] (Integer/compare cp (.cp ^NexChar o))))

(def ^:private ^"[Ljava.lang.Object;" char-cache
  "The NexChar of each code point below 256, made once: most characters a
   program handles are ASCII or Latin-1."
  (let [a (object-array 256)]
    (dotimes [i 256] (aset a i (NexChar. (int i))))
    a))

(defn nex-char? [v] (instance? NexChar v))

(defn make-char
  "The Char of code point CP, which must already be a valid code point (the
   compiled backend boxes its JVM-int Chars through this)."
  [^long cp]
  (if (< cp 256)
    (aget char-cache cp)
    (NexChar. (int cp))))

(defn ->nex-char
  "The Char of V: a code point (any integer), a java.lang.Character, or a
   Char. Raises Conversion_Error unless the code point is in 0..0x10FFFF."
  [v]
  (cond
    (instance? NexChar v) v
    (instance? Character v) (make-char (long (int (.charValue ^Character v))))
    :else (let [n (long v)]
            (when-not (<= 0 n 0x10FFFF)
              (throw (ex-info (str "Char code point must be in range 0..1114111, got " n)
                              {:value n :builtin-kind "Conversion_Error"})))
            (make-char n))))

(defn char-code
  "The code point of the Char C, as a long."
  ^long [c]
  (long (.cp ^NexChar c)))

(defn check-char
  "N unchanged when it is a valid code point, else the Conversion_Error a
   conversion to Char raises."
  ^long [^long n]
  (when-not (<= 0 n 0x10FFFF)
    (throw (ex-info (str "Char code point must be in range 0..1114111, got " n)
                    {:value n :builtin-kind "Conversion_Error"})))
  n)

;; ---------------------------------------------------------------------------
;; Strings
;;
;; A Nex String is a sequence of characters (code points, Definition B.2).
;; It has one of two runtime forms, chosen by its content alone:
;;
;; - a plain java.lang.String, when it holds no surrogate code unit, so that
;;   UTF-16 index i is character i and `length`/`char_at` are the host's own
;;   O(1) operations. Nearly every string is one of these;
;; - a NexWideString, when it holds any surrogate (a character outside the
;;   Basic Multilingual Plane, such as an emoji, or a lone surrogate), which
;;   keeps the same text and its length in characters, and the UTF-16 offset
;;   of every 32nd character ("breadcrumbs"), so character i is found in at
;;   most 31 steps. A 32-character block with no surrogate pair needs no
;;   steps, and the string remembers the last character it found, so a
;;   loop over i, i + 1, ... takes one step per character (see wide-offset).
;;
;; Every Nex string is made through ->nex-string (or is known to need no
;; check, as plain + plain is), so the form is canonical: two strings with
;; the same text have the same form, and equals/hashCode need not mix them.

(def ^:private ^:const crumb-shift 5)
(def ^:private ^:const crumb-mask 31)

(defn- has-surrogate?
  [^String s]
  (let [n (.length s)]
    (loop [i 0]
      (cond
        (= i n) false
        (Character/isSurrogate (.charAt s i)) true
        :else (recur (inc i))))))

(deftype NexWideString [^String s ^int n ^ints crumbs
                        ^java.util.concurrent.atomic.AtomicLong cursor]
  Object
  (toString [_] s)
  (equals [_ o] (and (instance? NexWideString o) (.equals s (.-s ^NexWideString o))))
  (hashCode [_] (.hashCode s))
  Comparable
  (compareTo [_ o] (.compareTo s (str o)))
  ;; The UTF-16 view, for Java APIs that take a CharSequence.
  CharSequence
  (length [_] (.length s))
  (charAt [_ i] (.charAt s i))
  (subSequence [_ a b] (.subSequence s a b))
  (chars [_] (.chars s))
  (codePoints [_] (.codePoints s)))

(defn- make-wide-string
  [^String s]
  (let [len (.length s)
        crumbs (java.util.ArrayList.)]
    (loop [off 0 k 0]
      (if (< off len)
        (do (when (zero? (bit-and k crumb-mask)) (.add crumbs (Integer/valueOf off)))
            (recur (+ off (Character/charCount (.codePointAt s (int off)))) (inc k)))
        ;; The cursor starts at character 0, which is at offset 0.
        (NexWideString. s (int k) (int-array (map int crumbs))
                        (java.util.concurrent.atomic.AtomicLong. 0))))))

(defn nex-wide-string? [v] (instance? NexWideString v))

(defn nex-string?
  "True for a Nex String in either form."
  [v]
  (or (instance? String v) (instance? NexWideString v)))

(defn ->nex-string
  "The Nex String holding the text of S (a java.lang.String, any
   CharSequence, or a Nex String): plain when it has no surrogate, else a
   NexWideString. Every string that enters Nex from outside (Java, files,
   the network, decoded bytes) and every string a wide string produces goes
   through here."
  [s]
  (cond
    (nil? s) nil
    (instance? NexWideString s) s
    :else (let [s (str s)]
            (if (has-surrogate? s) (make-wide-string s) s))))

(defn host-string
  "The java.lang.String holding the text of the Nex String V (either form);
   what crosses into Java."
  ^String [v]
  (if (instance? NexWideString v) (.-s ^NexWideString v) v))

(defn str-length
  "The length of the Nex String V in characters."
  ^long [v]
  (if (instance? NexWideString v)
    (long (.-n ^NexWideString v))
    (long (.length ^String v))))

(defn- wide-offset
  "The UTF-16 offset of character I (0 <= I <= its length) of the wide
   string W. Character I is in block K = I / 32, which starts at
   breadcrumb K. When the block holds no surrogate pair, its offsets advance
   by one per character, so I's is found without a walk. Otherwise the walk
   starts at the breadcrumb, or at W's cursor, the last character found,
   when that is in the same block at or before I. The cursor is one long,
   character << 32 | offset, read and written with opaque access, which
   cannot tear it: a thread that sees another's cursor sees a true pair."
  ^long [^NexWideString w ^long i]
  (let [^String s (.-s w)
        n (long (.-n w))]
    (if (>= i n)
      (long (.length s))
      (let [^ints crumbs (.-crumbs w)
            k (bit-shift-right i crumb-shift)
            base (long (aget crumbs k))
            next-k (inc k)
            block-end (if (< next-k (alength crumbs))
                        (long (aget crumbs next-k))
                        (long (.length s)))
            block-chars (min (inc crumb-mask) (- n (bit-shift-left k crumb-shift)))]
        (if (== (- block-end base) block-chars)
          (+ base (bit-and i crumb-mask))
          (let [^java.util.concurrent.atomic.AtomicLong cursor (.-cursor w)
                c (.getOpaque cursor)
                ci (unsigned-bit-shift-right c 32)
                from-cursor? (and (<= ci i) (== k (bit-shift-right ci crumb-shift)))
                off (loop [off (if from-cursor? (bit-and c 0xFFFFFFFF) base)
                           left (if from-cursor? (- i ci) (bit-and i crumb-mask))]
                      (if (zero? left)
                        off
                        (recur (+ off (Character/charCount (.codePointAt s (int off))))
                               (dec left))))]
            (.setOpaque cursor (bit-or (bit-shift-left i 32) off))
            off))))))

(defn str-offset
  "The UTF-16 offset of character I (0 <= I <= length) of the Nex String V."
  ^long [v ^long i]
  (if (instance? NexWideString v) (wide-offset v i) i))

(defn str-index-of-offset
  "The character index of UTF-16 offset OFF of the Nex String V (OFF at a
   character boundary)."
  ^long [v ^long off]
  (if (instance? NexWideString v)
    (let [^NexWideString w v
          ^ints crumbs (.-crumbs w)
          ;; the last breadcrumb at or before OFF
          k (loop [lo 0 hi (dec (alength crumbs))]
              (if (< lo hi)
                (let [mid (quot (+ lo hi 1) 2)]
                  (if (<= (aget crumbs mid) off) (recur mid hi) (recur lo (dec mid))))
                lo))]
      (+ (bit-shift-left (long k) crumb-shift)
         (.codePointCount ^String (.-s w) (int (aget crumbs k)) (int off))))
    off))

(declare make-char)

(defn str-code-at
  "The code point of character I of the Nex String V; I must be in range."
  ^long [v ^long i]
  (if (instance? NexWideString v)
    (long (.codePointAt ^String (.-s ^NexWideString v) (int (wide-offset v i))))
    ;; (int ...) first: Clojure has no long cast of a primitive char, and
    ;; reflects on one (microseconds per call).
    (long (int (.charAt ^String v (int i))))))

(defn str-char-at
  "Character I of the Nex String V, a Char; I must be in range."
  [v ^long i]
  (make-char (str-code-at v i)))

(defn str-substring
  "Characters START (inclusive) to END (exclusive) of the Nex String V."
  [v ^long start ^long end]
  (if (instance? NexWideString v)
    (->nex-string (.substring ^String (.-s ^NexWideString v)
                              (int (wide-offset v start)) (int (wide-offset v end))))
    (.substring ^String v (int start) (int end))))

(defn str-chars
  "The characters of the Nex String V, in order, as a vector of Chars."
  [v]
  (let [^String s (host-string v)
        n (.length s)]
    (loop [off 0 acc (transient [])]
      (if (< off n)
        (let [cp (.codePointAt s (int off))]
          (recur (+ off (Character/charCount cp)) (conj! acc (make-char (long cp)))))
        (persistent! acc)))))

(defn str-concat
  "The Nex String A followed by the Nex String B. Two plain strings make a
   plain one without a scan: neither holds a surrogate, so neither can
   their concatenation."
  [a b]
  (if (and (instance? String a) (instance? String b))
    (.concat ^String a ^String b)
    (make-wide-string (str (host-string a) (host-string b)))))

(defn str-compare
  "Ordering of the Nex Strings A and B (either form), as String.compareTo
   orders their text."
  ^long [a b]
  (long (.compareTo (host-string a) (host-string b))))

(defn nex-int16? [v] (instance? NexInt16 v))
(defn nex-int32? [v] (instance? NexInt32 v))

(defn ->nex-int16
  "Coerce an integer in -32768..32767 to a Nex Integer16; raises when out of range."
  [v]
  (let [n (long v)]
    (when-not (<= -32768 n 32767)
      (throw (ex-info (str "Integer16 value must be in range -32768..32767, got " n) {:value n :builtin-kind "Conversion_Error"})))
    (NexInt16. n)))

(defn ->nex-int32
  "Coerce an integer in -2^31..2^31-1 to a Nex Integer32; raises when out of range."
  [v]
  (let [n (long v)]
    (when-not (<= -2147483648 n 2147483647)
      (throw (ex-info (str "Integer32 value must be in range -2147483648..2147483647, got " n)
                      {:value n :builtin-kind "Conversion_Error"})))
    (NexInt32. n)))

(defn nex-sized?
  "True for a Byte, Integer16 or Integer32 — the fixed-width integer types."
  [v]
  (or (instance? Short v) (instance? NexInt16 v) (instance? NexInt32 v)))

(defn sized->long
  "The plain long value of a Byte, Integer16 or Integer32; any other value is
   returned unchanged. The one place arithmetic and comparison unwrap a tag."
  [v]
  (cond
    (instance? NexInt16 v) (.v ^NexInt16 v)
    (instance? NexInt32 v) (.v ^NexInt32 v)
    (instance? Short v) (long v)
    :else v))

(defn- negate-checked
  "-V for a TYPE-NAME value V; raises Arithmetic_Overflow for MIN-VALUE, which
   has no positive counterpart in the type."
  ^long [type-name ^long min-value ^long v]
  (when (== v min-value)
    (throw (ex-info (str type-name " negation: " v " has no positive counterpart")
                    {:value v :builtin-kind "Arithmetic_Overflow"})))
  (- v))

(defn negate-int16
  "-V for the value V of an Integer16, as a long."
  ^long [^long v]
  (negate-checked "Integer16" -32768 v))

(defn negate-int32
  "-V for the value V of an Integer32, as a long."
  ^long [^long v]
  (negate-checked "Integer32" -2147483648 v))

(defn nex-negate
  "Unary minus. It keeps the type of an Integer16 or Integer32; a Byte, never
   negative, gives an Integer."
  [v]
  (cond
    (instance? NexInt16 v) (NexInt16. (negate-int16 (.v ^NexInt16 v)))
    (instance? NexInt32 v) (NexInt32. (negate-int32 (.v ^NexInt32 v)))
    :else (- (sized->long v))))

;; Primitive-typed versions of the conversions above, for compiled code. A
;; `^long` parameter or result makes each function implement one of Clojure's
;; primitive interfaces (IFn$OL, IFn$LO), which compiled code calls with an
;; unboxed long and no Long allocation, and the JIT can inline the call. The
;; interfaces belong to Clojure itself, so a compiled jar can name them even
;; though it can't name NexInt16/NexInt32 (this namespace isn't AOT-compiled
;; into it). Out of range, each defers to the checked function above, so the
;; error is the same.

(defn sized-long
  "sized->long as a primitive long."
  ^long [v]
  (cond
    (instance? NexInt32 v) (.v ^NexInt32 v)
    (instance? NexInt16 v) (.v ^NexInt16 v)
    (instance? Short v) (long (.shortValue ^Short v))
    :else (long v)))

(defn long->byte
  "->nex-byte of a primitive long."
  [^long n]
  (if (and (<= 0 n) (<= n 255))
    (aget byte-box-cache (int n))
    (->nex-byte n)))

(defn long->int16
  "->nex-int16 of a primitive long."
  [^long n]
  (if (and (<= -32768 n) (<= n 32767))
    (NexInt16. n)
    (->nex-int16 n)))

(defn long->int32
  "->nex-int32 of a primitive long."
  [^long n]
  (if (and (<= -2147483648 n) (<= n 2147483647))
    (NexInt32. n)
    (->nex-int32 n)))

(defn check-byte
  "N when it is a Byte's value (0..255); raises as ->nex-byte does otherwise."
  ^long [^long n]
  (if (and (<= 0 n) (<= n 255)) n (do (->nex-byte n) n)))

(defn check-int16
  "N when it is an Integer16's value; raises as ->nex-int16 does otherwise."
  ^long [^long n]
  (if (and (<= -32768 n) (<= n 32767)) n (do (->nex-int16 n) n)))

(defn check-int32
  "N when it is an Integer32's value; raises as ->nex-int32 does otherwise."
  ^long [^long n]
  (if (and (<= -2147483648 n) (<= n 2147483647)) n (do (->nex-int32 n) n)))

(defn field-value->nex
  "The Nex value of V, read by reflection from a compiled object's field of
   class TYPE: a Byte, Integer16 or Integer32 field is a JVM byte, short or
   int (see nex.compiler.jvm.descriptor/jvm-type->descriptor), which
   reflection boxes to a java.lang.Byte, Short or Integer, and each is turned
   back into its tagged value. A Char field is a JVM int too, so an int field
   read without knowing which it holds is taken for an Integer32: read a field
   with reflected-field-value, which knows. A reference-typed field's value is
   already a Nex value."
  [^Class type v]
  (cond
    (= Integer/TYPE type) (NexInt32. (long (.intValue ^Integer v)))
    (= Short/TYPE type) (NexInt16. (long (.shortValue ^Short v)))
    (= Byte/TYPE type) (aget byte-box-cache (bit-and (long (.byteValue ^Byte v)) 0xFF))
    :else v))

(def ambiguous-names-field
  "The static String field of a compiled class listing the names it inherits
   ambiguously (nex.clashes/ambiguous-keys), each with its arity, `f/0`."
  "__ambiguous_names__")

(def char-fields-field
  "The static String field a compiled class lists its Char fields in,
   separated by spaces (nex.compiler.jvm.emit/user-class-spec)."
  "__char_fields__")

(def ^:private char-field-cache
  "java.lang.reflect.Field -> whether it holds a Char."
  (java.util.concurrent.ConcurrentHashMap.))

(defn char-field?
  "True when the compiled field F holds a Char. A Char is a JVM int, as an
   Integer32 is, so F's type cannot tell them apart; its class's
   char-fields-field lists the Char ones."
  [^java.lang.reflect.Field f]
  (and (= Integer/TYPE (.getType f))
       (let [^java.util.concurrent.ConcurrentHashMap cache char-field-cache
             hit (.get cache f)]
         (if (some? hit)
           (boolean hit)
           (let [names (try
                         (let [^java.lang.reflect.Field lf (.getDeclaredField (.getDeclaringClass f)
                                                                               ^String char-fields-field)]
                           (.setAccessible lf true)
                           (str (.get lf nil)))
                         (catch NoSuchFieldException _ ""))
                 char? (contains? (set (str/split names #" ")) (.getName f))]
             (.put cache f char?)
             char?)))))

(defn reflected-field-value
  "The Nex value of compiled field F of OWNER, read by reflection: a Char
   field's int as a Char (char-field?), else as field-value->nex gives it."
  [^java.lang.reflect.Field f owner]
  (let [v (.get f owner)]
    (if (char-field? f)
      (make-char (long (.intValue ^Integer v)))
      (field-value->nex (.getType f) v))))

(defn nex->field-value
  "V converted for Field/set into a field of class TYPE: a tagged sized value
   (or an Integer) into a JVM byte, short or int field, and a Char into the
   int that holds its code point. Anything else as is."
  [^Class type v]
  (cond
    (and (= Integer/TYPE type) (instance? NexChar v)) (Integer/valueOf (.cp ^NexChar v))
    (= Integer/TYPE type) (Integer/valueOf (int (sized-long v)))
    (= Short/TYPE type) (Short/valueOf (short (sized-long v)))
    (= Byte/TYPE type) (Byte/valueOf (unchecked-byte (sized-long v)))
    :else v))

(defn nex->java
  "Normalize an argument crossing into a reflective Java call. A Nex Byte is a
   java.lang.Short and an Integer16 / Integer32 a wrapper object; clojure.lang.
   Reflector matches neither to an `int` or `long` parameter, so pass the plain
   Long an Integer is, and a sized value can go wherever an Integer can. (The
   compile-time-resolved call path coerces to the exact parameter type itself,
   including Java's signed `byte`.)"
  [v]
  (cond
    (nex-sized? v) (sized->long v)
    ;; A Char goes as the java.lang.Character Java's `char` parameters take
    ;; when it fits in one, else as its code point (an `int`, as Java's own
    ;; code-point methods take it).
    (instance? NexChar v) (let [cp (.cp ^NexChar v)]
                            (if (< cp 0x10000) (Character/valueOf (char cp)) (Integer/valueOf cp)))
    ;; A String crosses as its java.lang.String text.
    (instance? NexWideString v) (.-s ^NexWideString v)
    :else v))

(defn nex-int->number
  "Convert a Nex Integer to a plain host number — for JS array indices, char
   codepoints, and other positions that require a 32/53-bit number."
  [v]
  v)

(defn nex-hash-code
  "A host-stable hash code for a Nex scalar value, used to bucket Set elements.
   Nex Integers are BigInt on JS, for which cljs `hash` is unreliable, so they are
   hashed via their (canonical) string form. Hashes need only be consistent within
   one host, not identical across hosts."
  [v]
  (hash v))

(defn ->nex-real
  "Coerce a Nex numeric (Integer or Real) to the host Real (floating) value."
  [v]
  (double v))

(defn nex-numeric?
  "True for any Nex number — Integer or Real — in this host's representation."
  [v]
  (number? v))

;; cljs `zero?` tests `=== 0` against a *number*, so it is always false for a
;; BigInt; compare against a BigInt zero instead. (`<`/`>`/`neg?`/`pos?` are fine —
;; JS allows BigInt/number ordering — only `zero?`, `even?`, `odd?` need help.)
(defn nex-int-zero? [a] (zero? a))

(defn nex-int-add [a b] (+ a b))
;; Not `(- a b)`: on boxed operands Clojure subtracts by adding the negated
;; right operand, so it raised for every `a - Integer.MIN`, even `-1 - MIN`,
;; which is Integer.MAX.
(defn nex-int-sub [a b] (Math/subtractExact (long a) (long b)))
(defn nex-int-mul [a b] (* a b))
(defn nex-int-neg [a]   (- a))
;; Truncating integer division (toward zero), like quot / BigInt `/`.
;; Raw — no zero or overflow check; nex-int-div is the checked entry point.
(defn nex-int-quot [a b] (quot a b))

(defn nex-int-div
  "Checked Integer division: raises on a zero divisor and on the one
   overflowing case (MIN_LONG / -1). Truncates toward zero. The canonical
   entry point for Nex `/` on Integers in every backend."
  [a b]
  (when (nex-int-zero? b)
    (throw (ex-info "Division by zero" {:left a :right b :builtin-kind "Division_by_Zero"})))
  (if (and (= a Long/MIN_VALUE) (= b -1))
    (throw (ArithmeticException. "long overflow"))
    (quot a b)))

;; Truncated remainder (sign of the dividend), like Java % / BigInt %.
;; Nex `%` is truncated in every backend — the JVM's LREM/DREM and JS's `%`
;; are truncated natively, and the interpreter matches them through here.
(defn nex-int-mod
  "Checked Integer remainder: raises on a zero divisor; truncated semantics."
  [a b]
  (when (nex-int-zero? b)
    (throw (ex-info "Division by zero" {:left a :right b :builtin-kind "Division_by_Zero"})))
  (rem a b))

(defn nex-real-rem
  "Truncated remainder on Reals (IEEE `%`, sign of the dividend), matching the
   JVM's DREM and JS's `%`; x % 0.0 is NaN."
  [a b]
  (let [d (double b)]
    (if (zero? d) Double/NaN (rem (double a) d))))
(defn nex-int-odd? [a]
  (odd? a))

(defn nex-numeric-compare
  "Three-way compare of two Nex numbers. Integers compare in their own
   representation; a mixed Integer/Real pair is compared as Reals."
  [x y]
  (let [[a b] (if (and (nex-integer? x) (nex-integer? y))
                [x y]
                [(->nex-real x) (->nex-real y)])]
    (cond (< a b) -1 (> a b) 1 :else 0)))

(defn nex-numeric-equals?
  "Numeric equality with the JVM's kind-sensitive rule: 5 and 5.0 are not equal."
  [x y]
  (cond
    ;; A wrapper type is not a Number: it equals only its own type and value.
    (or (nex-int16? x) (nex-int16? y) (nex-int32? x) (nex-int32? y)) (= x y)
    ;; A Byte is never equal to an Integer of the same value: they are distinct
    ;; types, and `=` rejects mixing them statically (Byte.equals says the same).
    (and (nex-integer? x) (nex-integer? y)) (and (= (nex-byte? x) (nex-byte? y)) (= x y))
    (and (number? x) (number? y)) (== x y)
    :else false))

;; IEEE-correct numeric ordering: unlike the 3-way nex-numeric-compare (which
;; cannot express "unordered"), these return false for any comparison against
;; NaN, as spec §B.3 requires. Integer pairs compare in their own
;; representation; mixed pairs as Reals.
(defn nex-numeric-lt [x y]
  (if (and (nex-integer? x) (nex-integer? y))
    (< x y)
    (< (->nex-real x) (->nex-real y))))
(defn nex-numeric-lte [x y]
  (if (and (nex-integer? x) (nex-integer? y))
    (<= x y)
    (<= (->nex-real x) (->nex-real y))))
(defn nex-numeric-gt [x y]
  (if (and (nex-integer? x) (nex-integer? y))
    (> x y)
    (> (->nex-real x) (->nex-real y))))
(defn nex-numeric-gte [x y]
  (if (and (nex-integer? x) (nex-integer? y))
    (>= x y)
    (>= (->nex-real x) (->nex-real y))))

(defn nex-int-pow [base exponent]
  (when (neg? exponent)
    (throw (ex-info "Integral exponentiation requires a non-negative exponent"
                    {:base base :exponent exponent})))
  (loop [acc (->nex-integer 1)
         b base
         e exponent]
    (if (nex-int-zero? e)
      acc
      ;; Square `b` only when another iteration will consume it. Squaring
      ;; unconditionally overflows the next power of `b` even when that value is
      ;; discarded (e.g. 2^40 computed (2^32)^2 and raised although 2^40 fits),
      ;; so the running product `acc` is the sole source of genuine overflow.
      (let [acc' (if (nex-int-odd? e) (nex-int-mul acc b) acc)
            e' (nex-int-quot e (->nex-integer 2))]
        (if (nex-int-zero? e')
          acc'
          (recur acc' (nex-int-mul b b) e'))))))

(defn nex-arithmetic
  "Arithmetic operator OP (\"+\" \"-\" \"*\" \"/\" \"%\" \"^\") on two values,
   chosen by what they are at run time: two Integers give Integer arithmetic
   (checked; `/` and `%` raise on a zero divisor), and any Real operand makes
   it Real arithmetic. A Byte, Integer16 or Integer32 counts as an Integer.
   The one implementation both backends use: the interpreter for every
   arithmetic operator (nex.interpreter/apply-binary-op), the compiled
   backend for one it can't type statically (an operand of type Any, as a
   Java call's result inside `with \"java\"` is). String `+` is handled by
   each backend before this, since it needs the value's to_string."
  [op left right]
  (let [left (sized->long left)
        right (sized->long right)
        ints? (and (nex-integer? left) (nex-integer? right))]
    (case op
      ;; Any Real operand promotes both to Real. On JS, BigInt and number
      ;; cannot be mixed in a raw operator, so the promotion is explicit
      ;; (->nex-real).
      "+" (cond
            (or (string? left) (string? right))
            (throw (ex-info "String concatenation requires evaluation context"
                            {:operator op :left left :right right}))
            ints? (nex-int-add left right)
            :else (+ (->nex-real left) (->nex-real right)))
      "-" (if ints? (nex-int-sub left right) (- (->nex-real left) (->nex-real right)))
      "*" (if ints? (nex-int-mul left right) (* (->nex-real left) (->nex-real right)))
      ;; Integer division by zero raises (there is no integer result); Real
      ;; division follows IEEE-754: x/0.0 -> +/-Infinity, 0.0/0.0 -> NaN.
      ;; NOTE (JVM): clojure.core// on *boxed* doubles routes through
      ;; Numbers.divide, which raises on a zero divisor — only primitive
      ;; doubles yield IEEE Inf/NaN, so the Real branch divides primitives.
      "/" (if ints? (nex-int-div left right) (/ (double left) (double right)))
      "^" (if ints? (nex-int-pow left right) (Math/pow (->nex-real left) (->nex-real right)))
      ;; Same asymmetry for remainder: integral % 0 raises, Real % 0.0 is IEEE
      ;; NaN. Both are truncated (sign of the dividend), matching LREM/DREM and
      ;; JS %.
      "%" (if ints? (nex-int-mod left right) (nex-real-rem (->nex-real left) (->nex-real right))))))

;; ---------------------------------------------------------------------------
;; Exact Integer arithmetic, for contracts (docs/proposals/unbounded-contracts.md)
;;
;; In a contract clause, `+ - * / % ^`, unary minus, `abs`, `min` and `max`
;; on Integers never overflow. A value is a Long while it fits in one and a
;; java.math.BigInteger only once it does not, so most clauses never make a
;; BigInteger. Wherever a value leaves the arithmetic (an argument, a feature's
;; target), exact-narrow makes it an Integer again, or raises. Both backends
;; use these: the interpreter directly, compiled code through its helpers.

(defn exact-integer?
  "Whether V is an Integer for exact arithmetic: a Long, a BigInteger that
   came from it, or a Byte, Integer16 or Integer32, whose arithmetic gives an
   Integer."
  [v]
  (or (integer? v) (nex-int16? v) (nex-int32? v)))

(defn- exact-value
  "V, an exact-integer?, as a Long or a BigInteger."
  [v]
  (cond
    (instance? Long v) v
    (instance? BigInteger v) v
    (instance? clojure.lang.BigInt v) (.toBigInteger ^clojure.lang.BigInt v)
    :else (long (sized->long v))))

(defn- big ^BigInteger [v]
  (if (instance? BigInteger v) v (BigInteger/valueOf (long v))))

(defn- normal
  "R as a Long when it fits in one."
  [^BigInteger r]
  (if (< (.bitLength r) 64) (.longValue r) r))

(def exact-power-bits
  "The most bits `^` in a contract computes; past it, Arithmetic_Overflow."
  1000000)

(defn- log2-abs
  "log2 of |B|, B not zero."
  ^double [^BigInteger b]
  (let [n (.bitLength b)]
    (if (< n 1000)
      (/ (Math/log (Math/abs (.doubleValue b))) (Math/log 2.0))
      (let [shift (- n 64)]
        (+ shift (/ (Math/log (Math/abs (.doubleValue (.shiftRight b shift)))) (Math/log 2.0)))))))

(defn- too-large-power [a b]
  (throw (ex-info (str "Integer power too large: " a " ^ " b " has more than "
                       exact-power-bits " bits")
                  {:base a :exponent b :builtin-kind "Arithmetic_Overflow"})))

(defn- exact-pow [a b]
  (when (neg? (compare (big b) BigInteger/ZERO))
    (throw (ex-info "Integral exponentiation requires a non-negative exponent"
                    {:base a :exponent b})))
  (let [base (big a)]
    (cond
      (zero? (.signum (big b))) 1
      (or (zero? (.signum base)) (= BigInteger/ONE base)) (normal base)
      (= (.negate BigInteger/ONE) base) (if (.testBit (big b) 0) -1 1)
      ;; |base| ^ b has about b * log2 |base| + 1 bits: computed only when
      ;; that is not clearly past the limit, and then counted exactly
      (or (> (.bitLength (big b)) 31)
          (> (+ 1.0 (* (.doubleValue (big b)) (log2-abs base))) (+ exact-power-bits 2)))
      (too-large-power a b)
      :else (let [r (.pow base (int (long b)))]
              (if (> (.bitLength (.abs r)) exact-power-bits)
                (too-large-power a b)
                (normal r))))))

(defn exact-arithmetic
  "OP (\"+\" \"-\" \"*\" \"/\" \"%\" \"^\") on A and B, two exact-integer?s, with
   no overflow: a Long, or a BigInteger when the result does not fit in one.
   `/` and `%` truncate and raise on a zero divisor, as Integer's do."
  [op a b]
  (let [a (exact-value a)
        b (exact-value b)]
    (if (and (instance? Long a) (instance? Long b))
      (let [x (long a) y (long b)]
        (case op
          "+" (try (Math/addExact x y) (catch ArithmeticException _ (normal (.add (big a) (big b)))))
          "-" (try (Math/subtractExact x y) (catch ArithmeticException _ (normal (.subtract (big a) (big b)))))
          "*" (try (Math/multiplyExact x y) (catch ArithmeticException _ (normal (.multiply (big a) (big b)))))
          "/" (cond
                (zero? y) (nex-int-div x y)
                (and (== x Long/MIN_VALUE) (== y -1)) (normal (.negate (big a)))
                :else (quot x y))
          "%" (if (zero? y) (nex-int-mod x y) (rem x y))
          "^" (exact-pow a b)))
      (let [x (big a) y (big b)]
        (case op
          "+" (normal (.add x y))
          "-" (normal (.subtract x y))
          "*" (normal (.multiply x y))
          "/" (if (zero? (.signum y)) (nex-int-div 1 0) (normal (.divide x y)))
          "%" (if (zero? (.signum y)) (nex-int-mod 1 0) (normal (.remainder x y)))
          "^" (exact-pow a b))))))

(defn exact-negate
  "-V for an Integer V, with no overflow."
  [v]
  (let [v (exact-value v)]
    (if (instance? Long v)
      (try (Math/negateExact (long v)) (catch ArithmeticException _ (normal (.negate (big v)))))
      (normal (.negate (big v))))))

(defn exact-abs [v]
  (if (neg? (.signum (big (exact-value v)))) (exact-negate v) (exact-value v)))

(defn exact-min [a b]
  (let [a (exact-value a) b (exact-value b)]
    (if (pos? (compare (big a) (big b))) b a)))

(defn exact-max [a b]
  (let [a (exact-value a) b (exact-value b)]
    (if (neg? (compare (big a) (big b))) b a)))

(defn exact-sign
  "-1, 0 or 1 as the exact-integer? A is less than, equal to or greater than
   the exact-integer? B."
  ^long [a b]
  (let [a (exact-value a)
        b (exact-value b)]
    (if (and (instance? Long a) (instance? Long b))
      (Long/compare (.longValue ^Long a) (.longValue ^Long b))
      (.compareTo (big a) (big b)))))

(defn exact-compare
  "Comparison OP (\"<\" \"<=\" \">\" \">=\" \"=\" \"/=\") on the numbers A and B:
   two exact-integer?s exactly; with a Real, as the Reals nearest them.
   Compiled contracts call it for every comparison with an exact operand, so
   it tells the operators apart by their characters: a `case` on the six
   strings took over ten times as long."
  [^String op a b]
  (let [one? (== 1 (.length op))
        ch (.charAt op 0)]
    (if (and (exact-integer? a) (exact-integer? b))
      (let [c (exact-sign a b)]
        (if one?
          (case ch \< (< c 0) \> (> c 0) \= (== c 0))
          (case ch \< (<= c 0) \> (>= c 0) \/ (not (== c 0)))))
      (let [x (double (->nex-real (sized->long a)))
            y (double (->nex-real (sized->long b)))]
        (if one?
          (case ch \< (< x y) \> (> x y) \= (== x y))
          (case ch \< (<= x y) \> (>= x y) \/ (not (== x y))))))))

(defn exact-narrow
  "V where an Integer is needed: a BigInteger that does not fit in one raises
   Arithmetic_Overflow, as the operation that made it would have outside a
   contract. Any other value is returned as it is."
  [v]
  (if (instance? BigInteger v)
    (if (< (.bitLength ^BigInteger v) 64)
      (.longValue ^BigInteger v)
      (throw (ex-info (str "Integer overflow: " v " does not fit in an Integer")
                      {:value v :builtin-kind "Arithmetic_Overflow"})))
    v))

(defn exact-big?
  "Whether V is a value only exact arithmetic makes: an Integer too large for
   a Long."
  [v]
  (instance? BigInteger v))

(defn nex-console-print [msg] (print msg))
(defn nex-console-println [msg] (println msg))
(defn nex-console-error [msg] (binding [*out* *err*] (println msg)))
(defn nex-console-newline [] (println))
(defn nex-console-flush [] (flush))
(defn nex-console-read-line []
  (do
    (flush)
    (read-line)))

(defn nex-parse-integer64-string [s]
  (let [trimmed (str/trim s)
        negative? (str/starts-with? trimmed "-")
        unsigned (if negative? (subs trimmed 1) trimmed)
        normalized (str/replace unsigned "_" "")
        [radix digits] (cond
                         (str/starts-with? normalized "0b") [2 (subs normalized 2)]
                         (str/starts-with? normalized "0o") [8 (subs normalized 2)]
                         (str/starts-with? normalized "0x") [16 (subs normalized 2)]
                         :else [10 normalized])
        ;; cljs parses via js/BigInt (which understands 0x/0o/0b prefixes) so
        ;; values above 2^53 are exact — js/parseInt would round through a double.
        parsed (->nex-integer (Long/parseLong digits radix))]
    (if negative? (- parsed) parsed)))

;; Integer is 64-bit, so to_integer no longer truncates to 32 bits.
(defn nex-parse-integer [s] (nex-parse-integer64-string s))
(defn nex-parse-real [s] (Double/parseDouble (.trim s)))

(defn user-file
  "PATH as a java.io.File, a relative PATH resolved against the folder the
   program was started from (the launcher's nex.user.dir / NEX_USER_DIR) rather than the JVM's own working
   directory: the `nex` launcher runs the JVM from its installation folder, so
   without this `create Path.make(\"notes.txt\").read_text` would look for
   notes.txt there. A program run some other way (`java -jar`) has no
   NEX_USER_DIR and is in its own folder already. Path strings themselves stay
   as written; only the file system access is resolved."
  ^java.io.File [path]
  (let [p (str path)
        f (java.io.File. p)]
    (if (.isAbsolute f)
      f
      (let [d (or (System/getProperty "nex.user.dir")
                  (System/getenv "NEX_USER_DIR"))]
        (if (and d (not= d ""))
          (java.io.File. ^String d p)
          f)))))

(defn nex-file-read [path] (->nex-string (slurp (user-file (host-string path)))))
(defn nex-file-write [path content] (spit (user-file path) content))
(defn nex-file-append [path content] (spit (user-file path) content :append true))
(defn path-exists? [path]
  (.exists (user-file path)))

(defn path-is-file? [path]
  (.isFile (user-file path)))

(defn path-is-directory? [path]
  (.isDirectory (user-file path)))

(defn path-name [path]
  (.getName (java.io.File. path)))

(defn path-extension [path]
  (let [name (path-name path)
        dot-index (.lastIndexOf ^String name ".")]
    (if (or (neg? dot-index) (zero? dot-index) (= dot-index (dec (count name))))
      ""
      (subs name (inc dot-index)))))

(defn path-name-without-extension [path]
  (let [name (path-name path)
        dot-index (.lastIndexOf ^String name ".")]
    (if (or (neg? dot-index) (zero? dot-index))
      name
      (subs name 0 dot-index))))

(defn path-absolute [path]
  (.getAbsolutePath (user-file path)))

(defn path-normalize [path]
  (.normalize (.toPath (java.io.File. path))))

(defn path-size [path]
  (.length (user-file path)))

(defn path-modified-time [path]
  (.lastModified (user-file path)))

(defn path-parent [path]
  (.getParent (java.io.File. path)))

(defn path-child [path child-name]
  (.getPath (java.io.File. ^String path ^String child-name)))

(defn path-create-file [path]
  (.createNewFile (user-file path))
  nil)

(defn path-create-directory [path]
  (.mkdir (user-file path))
  nil)

(defn path-create-directories [path]
  (.mkdirs (user-file path))
  nil)

(defn path-delete [path]
  (let [f (user-file path)]
    (when (.exists f)
      (if (.isDirectory f)
        (throw (ex-info "__path_delete does not remove directories" {:path path}))
        (.delete f))))
  nil)

(defn- delete-tree-clj! [^java.io.File f]
  (when (.exists f)
    (doseq [child (reverse (clojure.core/file-seq f))]
      (.delete ^java.io.File child))))

(defn- copy-tree-clj! [^java.io.File source ^java.io.File target]
  (if (.isDirectory source)
    (do
      (.mkdirs target)
      (doseq [child (or (.listFiles source) (make-array java.io.File 0))]
        (copy-tree-clj! child (java.io.File. target (.getName ^java.io.File child)))))
    (do
      (when-let [parent (.getParentFile target)]
        (.mkdirs parent))
      (java.nio.file.Files/copy (.toPath source)
                                (.toPath target)
                                (into-array java.nio.file.CopyOption
                                            [java.nio.file.StandardCopyOption/REPLACE_EXISTING])))))

(defn path-delete-tree [path]
  (delete-tree-clj! (user-file path))
  nil)

(defn path-copy [source-path target-path]
  (copy-tree-clj! (user-file source-path) (user-file target-path))
  nil)

(defn path-move [source-path target-path]
  (do
    (path-copy source-path target-path)
    (path-delete-tree source-path))
  nil)

(defn path-read-text [path]
  (nex-file-read path))

(defn path-write-text [path text]
  (nex-file-write path text)
  nil)

(defn path-append-text [path text]
  (nex-file-append path text)
  nil)

(defn path-list [path]
  ;; Children keep the form of PATH (relative stays relative); only the
  ;; listing itself is resolved against the user's folder.
  (let [names (.list (user-file path))]
    (nex-array-from (mapv #(.getPath (java.io.File. ^String (str path) ^String %))
                          (or names [])))))

(defn text-file-open-read [path]
  {:nex-builtin-type :TextFileHandle
   :mode :read
   :reader (java.io.BufferedReader.
            (java.io.InputStreamReader. (java.io.FileInputStream. (user-file path))
                                        java.nio.charset.StandardCharsets/UTF_8))
   :writer nil})

(defn text-file-open-write [path]
  {:nex-builtin-type :TextFileHandle
   :mode :write
   :reader nil
   :writer (java.io.BufferedWriter.
            (java.io.OutputStreamWriter. (java.io.FileOutputStream. (user-file path) false)
                                         java.nio.charset.StandardCharsets/UTF_8))})

(defn text-file-open-append [path]
  {:nex-builtin-type :TextFileHandle
   :mode :append
   :reader nil
   :writer (java.io.BufferedWriter.
            (java.io.OutputStreamWriter. (java.io.FileOutputStream. (user-file path) true)
                                         java.nio.charset.StandardCharsets/UTF_8))})

(defn text-file-read-line [handle]
  (.readLine ^java.io.BufferedReader (:reader handle)))

(defn text-file-write [handle text]
  (do (.write ^java.io.BufferedWriter (:writer handle) (str text))
      (.flush ^java.io.BufferedWriter (:writer handle)))
  nil)

(defn text-file-close [handle]
  (do
    (when-let [r (:reader handle)] (.close ^java.io.BufferedReader r))
    (when-let [w (:writer handle)] (.close ^java.io.BufferedWriter w)))
  nil)

(defn bytes->byte-array
  "A host byte[] as a Nex Array[Byte] (each element unsigned, 0..255)."
  [^bytes bs]
  (nex-array-from (mapv #(->nex-byte (bit-and (int %) 0xFF)) bs)))

(defn- byte-array->bytes [values]
  (byte-array (map (fn [v]
                     (when (or (neg? v) (> v 255))
                       (throw (ex-info "Binary byte values must be in range 0..255" {:value v})))
                     (unchecked-byte v))
                   values)))

(defn- make-binary-file-handle
  [mode ^java.io.RandomAccessFile raf]
  {:nex-builtin-type :BinaryFileHandle
   :mode mode
   :index (atom (.getFilePointer raf))
   :raf raf})

(defn utf8-decode-strict
  "Decode a byte[] as UTF-8 text. Malformed or unmappable input raises rather
   than being replaced with U+FFFD, so a round trip through to_bytes is exact
   and bad data is never silently altered."
  [^bytes bs]
  (let [decoder (doto (.newDecoder java.nio.charset.StandardCharsets/UTF_8)
                  (.onMalformedInput java.nio.charset.CodingErrorAction/REPORT)
                  (.onUnmappableCharacter java.nio.charset.CodingErrorAction/REPORT))]
    (try
      (str (.decode decoder (java.nio.ByteBuffer/wrap bs)))
      (catch java.nio.charset.CharacterCodingException _
        (throw (ex-info "bytes are not valid UTF-8" {:builtin-kind "Conversion_Error"}))))))

(defn utf8-encode-strict
  "The UTF-8 bytes of the text S. Text that is not a sequence of characters
   -- an unpaired UTF-16 surrogate, which only host text can hold -- raises
   Conversion_Error rather than being encoded as `?`, so that decoding the
   bytes always gives S back (Definition B.3)."
  ^bytes [^String s]
  (let [encoder (doto (.newEncoder java.nio.charset.StandardCharsets/UTF_8)
                  (.onMalformedInput java.nio.charset.CodingErrorAction/REPORT)
                  (.onUnmappableCharacter java.nio.charset.CodingErrorAction/REPORT))]
    (try
      (let [buf (.encode encoder (java.nio.CharBuffer/wrap s))
            out (byte-array (.remaining buf))]
        (.get buf out)
        out)
      (catch java.nio.charset.CharacterCodingException _
        (throw (ex-info "String.to_bytes: the text holds an unpaired surrogate, which is not a character"
                        {:builtin-kind "Conversion_Error"}))))))

(defn string-from-bytes
  "Decode a Nex Array[Byte] as UTF-8 text (see utf8-decode-strict)."
  [values]
  (try
    (->nex-string (utf8-decode-strict (byte-array->bytes values)))
    (catch clojure.lang.ExceptionInfo e
      (if (= "bytes are not valid UTF-8" (ex-message e))
        (throw (ex-info "String.from_bytes: bytes are not valid UTF-8" {:builtin-kind "Conversion_Error"}))
        (throw e)))))

(defn- byte-array-check-index
  [^bytes a index]
  (let [i (long index)]
    (when-not (< -1 i (alength a))
      (throw (ex-info (str "Byte_Array index out of range: " i " (length " (alength a) ")")
                      {:index i :length (alength a)})))
    i))

(defn- require-byte-array
  [what a]
  (when-not (bytes? a)
    (throw (ex-info (str what " requires a Java byte[]") {:value a})))
  a)

(defn byte-array-make
  "A zero-filled byte[] of SIZE elements."
  [size]
  (let [n (long size)]
    (when (neg? n)
      (throw (ex-info (str "Byte_Array size must be non-negative, got " n) {:size n})))
    (byte-array n)))

(defn byte-array-from-array
  "A byte[] holding a copy of a Nex Array[Byte]."
  [values]
  (byte-array->bytes values))

(defn byte-array-from-java
  "A copy of a Java byte[]."
  [raw]
  (aclone ^bytes (require-byte-array "Byte_Array.from_java" raw)))

(defn byte-array-length [^bytes a] (long (alength a)))

(defn byte-array-get
  "The element at INDEX as an unsigned Nex Byte (the storage is Java's signed byte)."
  [^bytes a index]
  (->nex-byte (bit-and (long (aget a (byte-array-check-index a index))) 0xFF)))

(defn byte-array-set!
  "Store a Nex Byte at INDEX (its 8 bits are kept; Java's byte reads them as signed)."
  [^bytes a index value]
  (aset-byte a (byte-array-check-index a index) (unchecked-byte (long (sized->long value))))
  nil)

(defn byte-array-slice
  "A copy of the elements in [START, STOP)."
  [^bytes a start stop]
  (let [s (long start) e (long stop) n (alength a)]
    (when-not (<= 0 s e n)
      (throw (ex-info (str "Byte_Array.slice range " s ".." e " is outside 0.." n)
                      {:start s :stop e :length n})))
    (java.util.Arrays/copyOfRange a (int s) (int e))))

(defn byte-array-to-array
  "The elements as a boxed Nex Array[Byte]."
  [^bytes a]
  (bytes->byte-array a))

(defn byte-array-equals
  "Whether OTHER is a byte[] with the same contents."
  [^bytes a other]
  (and (bytes? other) (java.util.Arrays/equals a ^bytes other)))

(defn byte-array-hash [^bytes a] (long (java.util.Arrays/hashCode a)))

(defn byte-array-fill!
  "Set every element to VALUE (a Nex Byte)."
  [^bytes a value]
  (java.util.Arrays/fill a (unchecked-byte (long (sized->long value))))
  nil)

(defn byte-array-concat
  "A new byte[] holding A's elements followed by B's."
  [^bytes a b]
  (let [^bytes b (require-byte-array "Byte_Array.concat" b)
        out (java.util.Arrays/copyOf a (+ (alength a) (alength b)))]
    (System/arraycopy b 0 out (alength a) (alength b))
    out))

(defn byte-array-copy-into!
  "Copy all of A into TARGET starting at TARGET-OFFSET; raises unless it fits."
  [^bytes a ^bytes target target-offset]
  (let [off (long target-offset)]
    (when-not (<= 0 off (- (alength target) (alength a)))
      (throw (ex-info (str "Byte_Array.copy_into: " (alength a) " bytes at offset " off
                           " do not fit in a target of length " (alength target))
                      {:offset off :length (alength a) :target-length (alength target)})))
    (System/arraycopy a 0 target (int off) (alength a))
    nil))

(defn byte-array-index-of
  "The first index holding VALUE (a Nex Byte), or -1."
  [^bytes a value]
  (let [b (unchecked-byte (long (sized->long value)))
        n (alength a)]
    (loop [i 0]
      (cond (>= i n) -1
            (== (aget a i) b) (long i)
            :else (recur (inc i))))))

(defn byte-array-compare
  "Lexicographic three-way comparison, treating each byte as unsigned; a proper
   prefix orders before the longer array."
  [^bytes a other]
  (let [^bytes b (require-byte-array "Byte_Array.compare" other)
        n (min (alength a) (alength b))]
    (loop [i 0]
      (if (< i n)
        (let [x (bit-and (aget a i) 0xFF)
              y (bit-and (aget b i) 0xFF)]
          (cond (< x y) -1
                (> x y) 1
                :else (recur (inc i))))
        (Long/signum (- (alength a) (alength b)))))))

(defn byte-array-to-hex
  "Two lowercase hex digits per byte."
  [^bytes a]
  (let [sb (StringBuilder. (* 2 (alength a)))]
    (dotimes [i (alength a)]
      (.append sb (format "%02x" (bit-and (aget a i) 0xFF))))
    (str sb)))

(defn byte-array-to-utf8
  "Decode as UTF-8; malformed input raises (see string-from-bytes)."
  [^bytes a]
  (utf8-decode-strict a))

(defn binary-file-open-read [path]
  (make-binary-file-handle :read
                           (java.io.RandomAccessFile. (user-file path) "r")))

(defn binary-file-open-write [path]
  (let [raf (java.io.RandomAccessFile. (user-file path) "rw")]
    (.setLength raf 0)
    (.seek raf 0)
    (make-binary-file-handle :write raf)))

(defn binary-file-open-append [path]
  (let [raf (java.io.RandomAccessFile. (user-file path) "rw")
        size (.length raf)]
    (.seek raf size)
    (make-binary-file-handle :append raf)))

(defn binary-file-read-all [handle]
  (let [^java.io.RandomAccessFile raf (:raf handle)
        pos (.getFilePointer raf)
        size (int (.length raf))
        data (byte-array size)]
    (.seek raf 0)
    (.readFully raf data)
    (.seek raf pos)
    (bytes->byte-array data)))

(defn binary-file-read [handle count]
  (let [^java.io.RandomAccessFile raf (:raf handle)
        idx @(:index handle)
        size (.length raf)
        bytes-to-read (int (max 0 (min count (- size idx))))
        out (byte-array bytes-to-read)]
    (.seek raf idx)
    (when (pos? bytes-to-read)
      (.readFully raf out))
    (reset! (:index handle) (+ idx bytes-to-read))
    (bytes->byte-array out)))

(defn binary-file-write [handle values]
  (let [^java.io.RandomAccessFile raf (:raf handle)
        idx @(:index handle)
        data ^bytes (byte-array->bytes values)]
    (.seek raf idx)
    (.write raf data)
    (reset! (:index handle) (+ idx (alength data))))
  nil)

(defn binary-file-position [handle]
  @(:index handle))

(defn binary-file-seek [handle offset]
  (when (neg? offset)
    (throw (ex-info "binary file position must be non-negative" {:offset offset})))
  (reset! (:index handle) offset)
  (when-let [^java.io.RandomAccessFile raf (:raf handle)]
    (.seek raf offset))
  nil)

(defn binary-file-close [handle]
  (when-let [^java.io.RandomAccessFile raf (:raf handle)]
    (.close raf))
  nil)

;; ---------------------------------------------------------------------------
;; Process: either the "self" process (the running Nex program) or a spawned
;; child. A self instance is {:nex-builtin-type :Process :self? true}. A
;; child instance additionally carries :command/:arguments (its launch argv),
;; a :process-builder (java.lang.ProcessBuilder, mutable up to start()), and
;; :state — an atom holding everything that changes once start() runs (the
;; live java.lang.Process plus its stdin/stdout/stderr streams). Keeping all
;; of that inside one atom, the same trick Channel/Atomic_Integer use, lets
;; the outer map stay an ordinary immutable Clojure map while every method
;; call still mutates the one true instance.

(defn nex-process-self []
  {:nex-builtin-type :Process :self? true})

(defn- process-self?
  "True for a self instance. :self? is missing (not just true) on the plain
   {:nex-builtin-type :Process} map that default-initialized `feature x:
   Process` fields and older code still produce, so treat 'missing' as self
   too — only an explicit `:self? false` (a spawned child) says otherwise."
  [proc]
  (not (false? (:self? proc))))

(defn- process-split-command-line
  "Minimal shell-word split: whitespace-separated, honoring '...' and \"...\"
   grouping (no escape-character support). This is what the single-string
   `command(str)` constructor uses; callers who need exact argv control
   (spaces inside an argument, etc.) should use `command(str, args)` instead."
  [command]
  (let [len (count command)]
    (loop [i 0 words [] current nil quote-char nil]
      (if (>= i len)
        (cond-> words (some? current) (conj current))
        (let [c (.charAt ^String command i)]
          (cond
            (some? quote-char)
            (if (= c quote-char)
              (recur (inc i) words (or current "") nil)
              (recur (inc i) words (str (or current "") c) quote-char))

            (or (= c \") (= c \'))
            (recur (inc i) words (or current "") c)

            (Character/isWhitespace c)
            (if (some? current)
              (recur (inc i) (conj words current) nil nil)
              (recur (inc i) words nil nil))

            :else
            (recur (inc i) words (str (or current "") c) nil)))))))

(defn nex-process-command
  ([full-command]
   (let [words (process-split-command-line (str full-command))]
     (nex-process-command (first words) (vec (rest words)))))
  ([command arguments]
   (let [command (str command)
         arguments (mapv str arguments)
         argv (java.util.ArrayList. ^java.util.Collection (into [command] arguments))
         pb (java.lang.ProcessBuilder. ^java.util.List argv)]
     {:nex-builtin-type :Process
      :self? false
      :command command
      :arguments arguments
      :process-builder pb
      :state (atom {:started? false :process nil
                    :stdin nil :stdout nil :stderr nil})})))

(defn- process-require-child!
  [proc]
  (when (process-self? proc)
    (throw (ex-info "Process: this operation is not supported on the current process" {}))))

(defn- process-require-not-started!
  [proc]
  (process-require-child! proc)
  (when (:started? @(:state proc))
    (throw (ex-info "Process: the process has already been started" {}))))

(defn- process-require-started!
  [proc]
  (process-require-child! proc)
  (when-not (:started? @(:state proc))
    (throw (ex-info "Process: the process has not been started" {}))))

(defn nex-process-is-self [proc] (boolean (process-self? proc)))
(defn nex-process-is-child [proc] (not (process-self? proc)))

(defn nex-process-set-working-directory [proc dir]
  (process-require-not-started! proc)
  (.directory ^java.lang.ProcessBuilder (:process-builder proc) (java.io.File. (str dir)))
  nil)

(defn nex-process-set-redirect-error-to-output [proc flag]
  (process-require-not-started! proc)
  (.redirectErrorStream ^java.lang.ProcessBuilder (:process-builder proc) (boolean flag))
  nil)

(defn nex-process-start [proc]
  (if (process-self? proc)
    nil
    (do
      (process-require-not-started! proc)
      (let [^java.lang.ProcessBuilder pb (:process-builder proc)
            merged-error? (.redirectErrorStream pb)
            ^java.lang.Process p (try
                                   (.start pb)
                                   (catch java.io.IOException e
                                     (throw (ex-info (str "Process: failed to start '" (:command proc)
                                                          "': " (.getMessage e))
                                                     {}))))
            stdin (java.io.BufferedWriter. (java.io.OutputStreamWriter. (.getOutputStream p)))
            stdout (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream p)))
            stderr (when-not merged-error?
                     (java.io.BufferedReader. (java.io.InputStreamReader. (.getErrorStream p))))]
        (reset! (:state proc) {:started? true :process p
                               :stdin stdin :stdout stdout :stderr stderr})
        nil))))

(defn nex-process-is-started [proc]
  (if (process-self? proc) true (:started? @(:state proc))))

(defn nex-process-is-alive [proc]
  (if (process-self? proc)
    true
    (let [{:keys [started? ^java.lang.Process process]} @(:state proc)]
      (boolean (and started? (.isAlive process))))))

(defn nex-process-pid [proc]
  (if (process-self? proc)
    (.pid (java.lang.ProcessHandle/current))
    (do
      (process-require-started! proc)
      (.pid ^java.lang.Process (:process @(:state proc))))))

(defn nex-process-wait [proc]
  (process-require-started! proc)
  (try
    (.waitFor ^java.lang.Process (:process @(:state proc)))
    (catch InterruptedException _
      (throw (ex-info "Process: interrupted while waiting" {})))))

(defn nex-process-wait-timeout [proc timeout-ms]
  (process-require-started! proc)
  (let [^java.lang.Process p (:process @(:state proc))]
    (try
      (if (.waitFor p (long timeout-ms) java.util.concurrent.TimeUnit/MILLISECONDS)
        (.exitValue p)
        nil)
      (catch InterruptedException _
        (throw (ex-info "Process: interrupted while waiting" {}))))))

(defn nex-process-exit-code [proc]
  (when-not (process-self? proc)
    (let [{:keys [started? ^java.lang.Process process]} @(:state proc)]
      (when (and started? (not (.isAlive process)))
        (.exitValue process)))))

(defn nex-process-terminate [proc]
  (process-require-started! proc)
  (.destroy ^java.lang.Process (:process @(:state proc)))
  nil)

(defn nex-process-kill [proc]
  (process-require-started! proc)
  (.destroyForcibly ^java.lang.Process (:process @(:state proc)))
  nil)

(defn nex-process-write [proc text]
  (process-require-started! proc)
  (let [^java.io.BufferedWriter w (:stdin @(:state proc))]
    (.write w (str text))
    (.flush w))
  nil)

(defn nex-process-write-line [proc text]
  (process-require-started! proc)
  (let [^java.io.BufferedWriter w (:stdin @(:state proc))]
    (.write w (str text))
    (.newLine w)
    (.flush w))
  nil)

(defn nex-process-close-stdin [proc]
  (process-require-started! proc)
  (.close ^java.io.BufferedWriter (:stdin @(:state proc)))
  nil)

(defn nex-process-read-line [proc]
  (process-require-started! proc)
  (.readLine ^java.io.BufferedReader (:stdout @(:state proc))))

(defn nex-process-read-all [proc]
  (process-require-started! proc)
  (or (slurp ^java.io.BufferedReader (:stdout @(:state proc))) ""))

(defn nex-process-read-error-line [proc]
  (process-require-started! proc)
  (when-let [^java.io.BufferedReader r (:stderr @(:state proc))]
    (.readLine r)))

(defn nex-process-read-error-all [proc]
  (process-require-started! proc)
  (if-let [^java.io.BufferedReader r (:stderr @(:state proc))]
    (or (slurp r) "")
    ""))

(defn nex-process-to-string [proc]
  (if (process-self? proc)
    "Process(self)"
    (str "Process(" (:command proc)
         (when (seq (:arguments proc)) (str " " (str/join " " (:arguments proc))))
         ")")))

(defn nex-process-getenv [proc name]
  (if (process-self? proc)
    (System/getenv name)
    (get (.environment ^java.lang.ProcessBuilder (:process-builder proc)) name)))

(defn nex-process-setenv [proc name value]
  (if (process-self? proc)
    (throw (ex-info "Setting env vars not supported on JVM" {}))
    (do
      (when (:started? @(:state proc))
        (throw (ex-info "Process: cannot set an environment variable after start()" {})))
      (.put (.environment ^java.lang.ProcessBuilder (:process-builder proc)) name value)
      nil)))

;; The program's own argv — the args a user passed after the script/jar name,
;; e.g. `nex report.nex --format csv` or `java -jar report.jar --format csv`.
;; Neither backend's entry point threads these through the normal call chain
;; (the compiled `main(String[] args)` never even reads its own parameter, and
;; the interpreter's builtin-method dispatch for a Process value discards the
;; ctx it's actually given), so command_line() is set process-wide, once, by
;; whichever entry point starts the program (nex.eval/eval-file for both
;; backends via nex.eval, and the compiled launcher's own `main` so a jar run
;; directly — `java -jar foo.jar arg1 arg2` — also works without nex.eval in
;; the picture at all). This used to read the *JVM's* input arguments
;; (ManagementFactory RuntimeMXBean) — launch flags like -Xmx, never the
;; program's own args, which RuntimeMXBean.getInputArguments() explicitly
;; excludes.
(defonce ^:private program-args-atom (atom []))

(defn set-program-args!
  "Record the program's own argv, once, at process start. ARGS may be a raw
   Java String[] (the compiled launcher's `main` parameter) or any seqable
   collection of strings (the interpreter's CLI entry point)."
  [args]
  (reset! program-args-atom (vec args))
  nil)

;; The running program, as the predeclared `program` (and `create Program`)
;; gives it: its arguments, environment, process id and the folder it was
;; started from. A thin view of the self Process, without the child-only
;; operations, which the self Process can only refuse.
(defn nex-program [] {:nex-builtin-type :Program})

(defn nex-program-arguments []
  (nex-array-from @program-args-atom))

(defn nex-program-env
  "The environment variable NAME, or \"\" when it is not set."
  [name]
  (or (System/getenv name) ""))

(defn nex-program-has-env [name]
  (some? (System/getenv name)))

(defn nex-program-pid []
  (.pid (java.lang.ProcessHandle/current)))

(defn nex-program-working-directory
  "The folder the program was started from. The `nex` launcher runs the JVM
   from its own installation folder and records the user's folder in
   NEX_USER_DIR; a program run some other way (`java -jar`) is in its own
   folder already."
  []
  (let [d (System/getenv "NEX_USER_DIR")]
    (if (and d (not= d ""))
      d
      (System/getProperty "user.dir"))))

(defn nex-process-command-line [proc]
  (if (process-self? proc)
    (nex-array-from @program-args-atom)
    (nex-array-from (into [(:command proc)] (:arguments proc)))))

(defn nex-console? [v] (and (map? v) (= (:nex-builtin-type v) :Console)))
(defn nex-program? [v] (and (map? v) (= (:nex-builtin-type v) :Program)))
(defn nex-process? [v] (and (map? v) (= (:nex-builtin-type v) :Process)))
(defn nex-task? [v] (and (map? v) (= (:nex-builtin-type v) :Task)))
(defn nex-channel? [v] (and (map? v) (= (:nex-builtin-type v) :Channel)))
(defn nex-min-heap? [v] (and (map? v) (= (:nex-builtin-type v) :MinHeap)))
(defn nex-atomic-integer? [v] (and (map? v) (= (:nex-builtin-type v) :AtomicInteger)))
(defn nex-atomic-integer64? [v] (and (map? v) (= (:nex-builtin-type v) :AtomicInteger64)))
(defn nex-atomic-boolean? [v] (and (map? v) (= (:nex-builtin-type v) :AtomicBoolean)))
(defn nex-atomic-reference? [v] (and (map? v) (= (:nex-builtin-type v) :AtomicReference)))

(defn nex-map-entry? [v] (and (map? v) (= (:nex-builtin-type v) :Map_Entry)))

(defn nex-array-cursor? [v] (and (map? v) (= (:nex-builtin-type v) :ArrayCursor)))
(defn nex-string-cursor? [v] (and (map? v) (= (:nex-builtin-type v) :StringCursor)))
(defn nex-map-cursor? [v] (and (map? v) (= (:nex-builtin-type v) :MapCursor)))
(defn nex-set-cursor? [v] (and (map? v) (= (:nex-builtin-type v) :SetCursor)))
(defn nex-interval? [v] (and (map? v) (= (:nex-builtin-type v) :Interval)))
(defn nex-interval-cursor? [v] (and (map? v) (= (:nex-builtin-type v) :IntervalCursor)))

(defn make-interval
  "`lo |..| hi` after `across`: the integers from LO to HI, none when HI < LO.
   Not a value a program can name; only an `across` goes through it."
  [lo hi]
  {:nex-builtin-type :Interval :low (long lo) :high (long hi)})

(defn nex-coll-get [coll idx]
  (cond
    (nex-array? coll) (nex-array-get coll idx)
    (nex-map? coll) (nex-map-get coll idx)
    :else (.get coll idx)))

(defn nex-error-message
  "A clean, Nex-level message for a Throwable raised during evaluation. Host
   (Clojure/JVM or JS) exceptions whose own messages would leak interpreter
   internals — integer overflow (\"long overflow\"), number parsing (\"For input
   string\"), type casts (\"class java.lang.String cannot be cast to ...\"),
   arity — are translated to Nex-facing wording; messages from the interpreter's
   own ex-info (already user-level: contract violations, \"Method not found\",
   \"Division by zero\", etc.) pass through unchanged."
  [e]
  (let [raw (or (ex-message e) "")
        ;; The compiled backend rethrows an Error (not an Exception) wrapped
        ;; in an ex-info carrying it as :cause (nex.eval/run-compiled).
        cause (or (:cause (ex-data e)) e)]
    (cond
      (instance? StackOverflowError cause)
      (str "Too many nested calls (stack overflow): usually a recursion that never"
           " reaches the case that stops it")

      (instance? java.lang.ArithmeticException e)
      (cond
        (re-find #"(?i)overflow" raw)                 "Arithmetic overflow"
        (re-find #"(?i)divide by zero|/ by zero" raw) "Division by zero"
        :else raw)
      (instance? java.lang.NumberFormatException e)
      (if-let [[_ input] (re-find #"For input string: (\".*\")" raw)]
        (str "Not a valid number: " input)
        "Not a valid number")
      (instance? java.lang.ClassCastException e)        "Type error: a value was not of the expected type"
      (instance? clojure.lang.ArityException e)         "Wrong number of arguments"
      (instance? java.lang.NullPointerException e)      "Used a value that is void (nil)"
      ;; A substring's range, worded like an index (Java writes `[1, 10)`).
      (instance? java.lang.StringIndexOutOfBoundsException e)
      (if-let [[_ from to len] (or (re-find #"Range \[(-?\d+), (-?\d+)\) out of bounds for length (\d+)" raw)
                                   (re-find #"begin (-?\d+), end (-?\d+), length (\d+)" raw))]
        (str "Range " from " to " to " out of bounds for length " len)
        (if (seq raw) raw "Index out of bounds"))
      (instance? java.lang.IndexOutOfBoundsException e) (if (seq raw) raw "Index out of bounds")
      :else (if (seq raw) raw (str e)))))

(def ^:private contract-kind->exception-class
  "A contract violation's kind, as both backends record it in ex-data
   (:contract-type, or :kind on the compiled runtime's own), to the built-in
   exception class lib/lang/exception.nex defines for it."
  {"Precondition"       "Precondition_Violation"
   "Postcondition"      "Postcondition_Violation"
   "Class invariant"    "Invariant_Violation"
   "Loop invariant"     "Loop_Invariant_Violation"
   "Loop variant"       "Variant_Violation"
   "Loop variant bound" "Variant_Violation"
   "Assertion"          "Assertion_Violation"
   "Refinement"         "Refinement_Violation"})

(defn builtin-failure
  "Classify a Throwable caught by a `rescue` as a built-in failure:
   [class-name message label], naming the lib/lang/exception.nex class its
   `exception` value should be (Definition B.7), the Nex-level message, and the
   label (a contract's assertion label, or the host class for a
   Host_Exception). nil for a value the program raised itself with `raise`,
   which reaches `exception` unchanged.

   A failure the runtime raises itself carries its class in ex-data
   (:builtin-kind) or, for a contract, its kind; a host exception is classified
   by its type; anything else is a Host_Exception."
  [^Throwable e]
  (let [data (ex-data e)
        message (nex-error-message e)
        contract-kind (or (:contract-type data)
                          (when (= :nex-contract-violation (:type data)) (:kind data)))]
    (cond
      (:builtin-kind data)
      [(:builtin-kind data) message (:label data)]

      (= :nex-exception (:type data))
      nil

      (contract-kind->exception-class contract-kind)
      [(contract-kind->exception-class contract-kind)
       message
       ;; A variant clause has no label of its own; the compiled runtime's
       ;; :label there is a description of the failure, not an assertion name.
       (when-not (#{"Loop variant" "Loop variant bound"} contract-kind) (:label data))]

      (instance? java.lang.ArithmeticException e)
      [(if (= message "Division by zero") "Division_by_Zero" "Arithmetic_Overflow") message nil]

      (instance? java.lang.NumberFormatException e)
      ["Conversion_Error" message nil]

      (instance? java.lang.NullPointerException e)
      ["Void_Access" message nil]

      (instance? java.lang.IndexOutOfBoundsException e)
      ["Index_Out_Of_Bounds" message nil]

      :else
      ["Host_Exception" message (.getName (class e))])))
