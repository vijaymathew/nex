(ns nex.check.gen
  "Test values for `nex check`, kept as data so they can be written as Nex
   and made simpler when a failure is shrunk:

     {:t :int :v 3}  {:t :int16 :v 3}  {:t :int32 :v 3}  {:t :byte :v 3}
     {:t :real :v 0.5}  {:t :bool :v true}  {:t :char :v \\a}
     {:t :str :v \"ab\"}  {:t :nil}  {:t :ref :var \"o1\"}
     {:t :array :items [..]}  {:t :set :items [..]}  {:t :map :entries [[k v] ..]}
     {:t :fn :text \"fn (a: Integer): Boolean do result := a > 0 end\" :alts [..]}
     {:t :channel :elem \"Integer\" :capacity 2}   an empty buffered channel
     {:t :atomic :class \"Atomic_Integer\" :v {:t :int :v 3}}
     {:t :atomic :class \"Atomic_Reference\" :elem \"String\" :v {:t :nil}}
     {:t :task :v {:t :int :v 3}}   a task that finished with that result;
     {:t :task}                     one with no result

   An object is a variable of the sequence's pool, or a new one: then the
   value comes with the `create` steps that make it. A function is an `fn`
   chosen from a few that fit its type (function-values); :alts are those
   before it, which are simpler."
  (:require [clojure.string :as str]
            [nex.check.model :as model]))

;;
;; Writing values as Nex
;;

(defn- string-literal [s]
  (str "\"" (-> s (str/replace "\\" "\\\\") (str/replace "\"" "\\\"")) "\""))

(defn- char-literal [c]
  (let [code (int c)]
    (cond
      (= c \space) "#space"
      (or (<= (int \a) code (int \z)) (<= (int \A) code (int \Z))) (str "#" c)
      :else (str "#" code))))

(defn- real-literal [d]
  (let [d (double d)]
    (cond
      (Double/isNaN d) "(0.0 / 0.0)"
      (= Double/POSITIVE_INFINITY d) "(1.0 / 0.0)"
      (= Double/NEGATIVE_INFINITY d) "(-1.0 / 0.0)"
      :else (str d))))

(defn render
  "Value V as a Nex expression."
  [v]
  (case (:t v)
    :int (str (:v v))
    :int16 (str (:v v) "i16")
    :int32 (str (:v v) "i32")
    :byte (str (:v v) "u8")
    :real (real-literal (:v v))
    :bool (str (:v v))
    :char (char-literal (:v v))
    :str (string-literal (:v v))
    :nil "nil"
    :ref (:var v)
    :fn (:text v)
    :array (str "[" (str/join ", " (map render (:items v))) "]")
    :set (str "#{" (str/join ", " (map render (:items v))) "}")
    :map (if (empty? (:entries v))
           "{}"
           (str "{" (str/join ", " (map (fn [[k x]] (str (render k) ": " (render x))) (:entries v))) "}"))
    :channel (str "create Channel[" (:elem v) "].with_capacity(" (:capacity v) ")")
    :atomic (str "create " (:class v) (when (:elem v) (str "[" (:elem v) "]"))
                 ".make(" (render (:v v)) ")")
    :task (if (contains? v :v)
            (str "spawn do result := " (render (:v v)) " end")
            "spawn do end")))

(defn refs
  "The pool variables value V mentions."
  [v]
  (case (:t v)
    :ref #{(:var v)}
    (:array :set) (into #{} (mapcat refs) (:items v))
    :map (into #{} (mapcat (fn [[k x]] (concat (refs k) (refs x)))) (:entries v))
    (:atomic :task) (if (contains? v :v) (refs (:v v)) #{})
    #{}))

;;
;; Random choices
;;

(defn- pick [^java.util.Random rng xs]
  (nth xs (.nextInt rng (count xs))))

(defn- chance? [^java.util.Random rng p]
  (< (.nextDouble rng) p))

(def ^:private small-integers [-2 -1 0 1 2 3 4 5])
(def ^:private other-integers [-100 -10 7 10 16 100 1000 -1000000 1000000 2147483647 -2147483648])

(defn- gen-integer
  "Mostly small, sometimes far off, often one of HINTS: the program's own
   constants and numbers read from the object being called, each with its
   neighbours."
  [rng hints]
  (let [r (.nextDouble ^java.util.Random rng)]
    (cond
      (and (seq hints) (< r 0.45)) (pick rng (vec hints))
      (< r 0.85) (pick rng small-integers)
      :else (pick rng other-integers))))

(def ^:private sample-strings ["" "a" "ab" "abc" " " "Hello, World" "x y z" "ÿüñ" "42" "-1" "a\"b"])

(defn- gen-string [rng constants]
  (if (and (seq constants) (chance? rng 0.3))
    (pick rng (vec constants))
    (pick rng sample-strings)))

(def ^:private sample-reals [0.0 1.0 -1.0 0.5 -2.5 3.25 100.0 1.0E-6 -1.0E9])

(def ^:private sample-chars [\a \b \z \A \Z \space \0 \9 \- \_])

;;
;; Functions
;;

(def ^:private param-names ["a" "b" "c" "d" "e" "f" "g" "h"])

(defn- constant-results
  "What a function whose result type is T (alias resolved) can return
   whatever its arguments, simplest first."
  [t]
  (concat
   (when (model/detachable? t) ["nil"])
   (case (model/type-base (model/attached t))
     "Integer" ["0" "1" "-1"]
     "Integer16" ["0i16" "1i16"]
     "Integer32" ["0i32" "1i32"]
     "Byte" ["0u8" "1u8"]
     "Real" ["0.0" "1.0"]
     "Boolean" ["false" "true"]
     "Char" ["#a"]
     "String" ["\"\"" "\"a\""]
     "Array" ["[]"]
     "Set" ["#{}"]
     "Map" ["{}"]
     nil)))

(defn- derived-results
  "What a function can return computed from its PARAMS ({:name :type}, the
   types alias resolved), for result type T: a parameter of that type, and a
   few sums, comparisons and tests."
  [params t]
  (let [text (comp model/type-text :type)
        of-base (fn [base] (filter #(= base (:type %)) params))
        ints (of-base "Integer")
        strs (of-base "String")
        pairs (for [base ["Integer" "Real" "Char" "String"]
                    :let [ps (of-base base)]
                    :when (>= (count ps) 2)]
                (map :name (take 2 ps)))]
    (concat
     ;; A parameter of the result's type, which a detachable one is only
     ;; when the result is detachable too.
     (map :name (filter #(or (= (text %) (model/type-text t))
                             (= (text %) (model/type-text (model/attached t))))
                        params))
     (case (model/type-base (model/attached t))
       "Integer" (concat (map #(str (:name %) " + 1") ints)
                         (when (>= (count ints) 2)
                           (let [[x y] (map :name ints)]
                             [(str x " - " y) (str y " - " x)]))
                         (when (>= (count strs) 2)
                           [(str (:name (first strs)) ".length - " (:name (second strs)) ".length")]))
       "Boolean" (concat (map #(str (:name %) " > 0") ints)
                         (map #(str (:name %) " % 2 = 0") ints)
                         (mapcat (fn [[x y]] [(str x " < " y) (str x " = " y)]) pairs))
       "String" (map #(str (:name %) " + \"!\"") strs)
       nil))))

(defn function-values
  "`fn`s of the function type T, as Nex, simplest first: one doing nothing
   for a procedure type; for a function type, ones returning a constant, a
   parameter, or a little computed from the parameters. Empty when none can
   be written (a result of a class type no parameter has)."
  [model t]
  (let [declared (:param-types t)
        names (take (count declared) param-names)
        resolved (mapv (fn [n {:keys [type]}] {:name n :type (first (model/resolve-alias model type))})
                       names declared)
        header (str "fn (" (str/join ", " (map (fn [n {:keys [type]}] (str n ": " (model/type-text type)))
                                             names declared))
                    ")")]
    (when (<= (count declared) (count param-names))
      (if-let [r (:return-type t)]
        (let [r-resolved (first (model/resolve-alias model r))]
          (vec (for [e (distinct (concat (constant-results r-resolved) (derived-results resolved r-resolved)))]
                 (str header ": " (model/type-text r) " do result := " e " end"))))
        [(str header " do end")]))))

;;
;; Values of a type
;;

(defn- pool-candidates
  "The pool variables usable where type T (a program class type) is
   expected."
  [model pool t]
  (let [cm (:class-map model)
        text (model/type-text (model/attached t))]
    (filterv (fn [{:keys [type class]}]
               (if (seq (model/type-args t))
                 (= text (model/type-text type))
                 (model/conforms? cm class (model/type-base t))))
             pool)))

(declare gen-value)

(def made-builtin-types
  "The built-in classes, other than scalars and collections, that the checker
   makes values of: an empty buffered channel, an atomic holding a value, and
   a task that has finished."
  #{"Channel" "Task" "Atomic_Integer" "Atomic_Integer64" "Atomic_Boolean" "Atomic_Reference"})

(defn- detachable-type
  "T with a `?`."
  [t]
  (if (map? t) (assoc t :detachable true) {:base-type t :detachable true}))

(defn- builtin-value
  "A value of built-in class BASE with type arguments ARGS (one of
   made-builtin-types): {:value :steps}, or nil."
  [g base args depth]
  (let [{:keys [rng]} g
        elem (first args)
        holding (fn [inner-type make]
                  (when-let [inner (gen-value g inner-type (inc depth))]
                    {:value (make (:value inner)) :steps (:steps inner)}))]
    (case base
      "Channel" (when elem
                  {:value {:t :channel :elem (model/type-text elem) :capacity (pick rng [1 2 4])}
                   :steps []})
      ("Atomic_Integer" "Atomic_Integer64")
      (holding "Integer" (fn [v] {:t :atomic :class base :v v}))
      "Atomic_Boolean" (holding "Boolean" (fn [v] {:t :atomic :class base :v v}))
      "Atomic_Reference" (when elem
                           (holding (detachable-type elem)
                                    (fn [v] {:t :atomic :class base :elem (model/type-text elem) :v v})))
      "Task" (if elem
               (holding elem (fn [v] {:t :task :v v}))
               {:value {:t :task} :steps []}))))

(defn creation-options
  "The ways to make a new object of type T (a program class type): each
   {:class :type :constructors}, the type the object is made as, and its
   creation procedures; none for `create C` of a class that has none."
  [model t]
  (let [cm (:class-map model)
        base (model/type-base t)
        candidates (if (seq (model/type-args t))
                     (when-not (:deferred? (get cm base)) [base])
                     (model/concrete-classes cm base))]
    (vec (for [cls candidates
               :let [class-def (get cm cls)
                     subst (if (seq (model/type-args t))
                             (zipmap (map :name (:generic-params class-def)) (model/type-args t))
                             {})
                     all (model/constructors cm cls subst)
                     ctors (vec (remove :effect all))]
               :when (or (empty? all) (seq ctors))]
           {:class cls
            :type (if (seq (model/type-args t)) (model/attached t) cls)
            :constructors ctors}))))

(defn creation-plan
  "Steps that make a new object of type T (a program class type), the last
   one binding it: {:value {:t :ref ..} :steps [..]}, or nil when there is no
   way to make one within DEPTH."
  [g t depth]
  (let [{:keys [model rng]} g
        options (creation-options model t)]
    (when (and (seq options) (< depth 4))
      (let [{cls :class the-type :type ctors :constructors} (pick rng options)
            ctor (when (seq ctors) (pick rng ctors))
            args (mapv #(gen-value g (:type %) (inc depth)) (:params ctor))]
        (when (every? some? args)
          (let [var ((:fresh-var g) "o")]
            {:value {:t :ref :var var}
             :steps (conj (vec (mapcat :steps args))
                          {:op :create
                           :var var
                           :type the-type
                           :class cls
                           :ctor (:name ctor)
                           ;; A refinement-typed parameter given a value
                           ;; outside it is a bad input, as a broken
                           ;; precondition is (see nex.check.run/classify).
                           :routine (when ctor
                                      (assoc ctor :refinements
                                             (set (keep #(second (model/resolve-alias model (:type %)))
                                                        (:params ctor)))))
                           :args (mapv :value args)})}))))))

(defn- distinct-by-text [values]
  (vals (into {} (map (juxt (comp render :value) identity)) values)))

(defn gen-value
  "A value of type T: {:value v :steps [create steps it needs]}, or nil if
   none can be made. G holds the generator's state: :model, :rng, :pool (the
   variables made so far, each {:var :type :class}), :hints (integers worth
   trying), :fresh-var (a function naming a new variable)."
  ([g t] (gen-value g t 0))
  ([g t depth]
   (let [{:keys [model rng pool hints]} g
         [t refinement] (model/resolve-alias model t)
         plain (fn [v] {:value v :steps []})]
     (if (and (model/detachable? t) (chance? rng 0.1))
       (plain {:t :nil})
       (let [t (model/attached t)
             base (model/type-base t)
             args (model/type-args t)
             cm (:class-map model)]
         (cond
           (= base "Integer") (plain {:t :int :v (gen-integer rng (concat hints (:integers (:constants model))))})
           (= base "Integer16") (plain {:t :int16 :v (pick rng [-3 -1 0 1 2 100 32767 -32768])})
           (= base "Integer32") (plain {:t :int32 :v (pick rng [-3 -1 0 1 2 100 2147483647])})
           (= base "Byte") (plain {:t :byte :v (pick rng [0 1 2 10 127 128 255])})
           (= base "Real") (plain {:t :real :v (pick rng sample-reals)})
           (= base "Boolean") (plain {:t :bool :v (.nextBoolean ^java.util.Random rng)})
           (= base "Char") (plain {:t :char :v (pick rng sample-chars)})
           (= base "String") (plain {:t :str :v (gen-string rng (:strings (:constants model)))})
           (= base "Any") (gen-value g (pick rng ["Integer" "String"]) depth)

           (model/function-type? t)
           (let [options (function-values model t)]
             (when (seq options)
               (let [i (.nextInt ^java.util.Random rng (count options))]
                 (plain {:t :fn :text (nth options i) :alts (subvec options 0 i)}))))

           (and (contains? model/collection-types base) (< depth 3))
           (let [n (pick rng [0 0 1 1 2 3])
                 elem-type (if (= base "Map") (second args) (first args))
                 key-type (when (= base "Map") (first args))
                 items (repeatedly n #(gen-value g elem-type (inc depth)))
                 ks (when key-type (repeatedly n #(gen-value g key-type (inc depth))))]
             (when (and elem-type
                        (every? some? items)
                        (or (nil? key-type) (every? some? ks)))
               (case base
                 "Array" {:value {:t :array :items (mapv :value items)}
                          :steps (vec (mapcat :steps items))}
                 "Set" (let [items (distinct-by-text items)]
                         {:value {:t :set :items (mapv :value items)}
                          :steps (vec (mapcat :steps items))})
                 "Map" (let [pairs (vals (into {} (map (fn [k x] [(render (:value k)) [k x]]) ks items)))]
                         {:value {:t :map :entries (mapv (fn [[k x]] [(:value k) (:value x)]) pairs)}
                          :steps (vec (mapcat (fn [[k x]] (concat (:steps k) (:steps x))) pairs))}))))

           (and (contains? made-builtin-types base) (not (contains? cm base)) (< depth 3))
           (builtin-value g base args depth)

           (contains? cm base)
           (let [candidates (pool-candidates model pool t)]
             (if (and (seq candidates) (chance? rng 0.8))
               (plain {:t :ref :var (:var (pick rng candidates))})
               (or (creation-plan g t depth)
                   (when (seq candidates)
                     (plain {:t :ref :var (:var (pick rng candidates))})))))

           :else nil))))))

(defn supported-type?
  "Can values of type T be made at all? (A bare `Function`, a function type
   no `fn` can be written for, and the built-in classes other than scalars,
   collections and made-builtin-types cannot.)"
  [model t]
  (let [[t _] (model/resolve-alias model t)
        t (model/attached t)
        base (model/type-base t)
        cm (:class-map model)]
    (cond
      (contains? model/scalar-types base) true
      (= base "Any") true
      (model/function-type? t) (boolean (seq (function-values model t)))
      (contains? model/collection-types base) (every? #(supported-type? model %) (model/type-args t))
      (contains? cm base) (boolean (seq (model/concrete-classes cm base)))
      ;; empty, so no value of its element type is needed
      (= "Channel" base) (= 1 (count (model/type-args t)))
      (= "Atomic_Reference" base) (and (= 1 (count (model/type-args t)))
                                       (supported-type? model (first (model/type-args t))))
      (contains? made-builtin-types base) (every? #(supported-type? model %) (model/type-args t))
      :else false)))

;;
;; Simpler values, for shrinking
;;

(defn simpler
  "Values simpler than V of the same type, simplest first."
  [v]
  (case (:t v)
    (:int :int16 :int32 :byte)
    (let [n (:v v)]
      (when-not (zero? n)
        (distinct (map #(assoc v :v %)
                       (filter #(< (Math/abs (long %)) (Math/abs (long n)))
                               [0 (quot n 2) (if (pos? n) (dec n) (inc n))])))))
    ;; Shorter to write, or as short and nearer zero: 0.0, then the
    ;; whole number, then ±1.0, then one decimal place.
    :real (let [x (double (:v v))
                cost (fn [y] [(count (render {:t :real :v y})) (Math/abs (double y))])
                simpler? (fn [y] (neg? (compare (cost y) (cost x))))]
            (when-not (zero? x)
              (->> [0.0 (double (long x)) (if (neg? x) -1.0 1.0) (/ (Math/round (* x 10.0)) 10.0)]
                   (map #(if (zero? %) 0.0 %))
                   distinct
                   (filter simpler?)
                   (map #(assoc v :v %)))))
    :bool (when (:v v) [(assoc v :v false)])
    :fn (let [alts (:alts v)]
          (for [i (range (count alts))]
            {:t :fn :text (nth alts i) :alts (subvec (vec alts) 0 i)}))
    :char (when-not (= \a (:v v)) [(assoc v :v \a)])
    :channel (when (> (:capacity v) 1) [(assoc v :capacity 1)])
    (:atomic :task) (when (contains? v :v)
                      (map #(assoc v :v %) (simpler (:v v))))
    :str (let [s (:v v)]
           (when (and (seq s) (not= "a" s))
             (distinct (map #(assoc v :v %)
                            (remove #(= s %)
                                    ["" "a" (subs s 0 (quot (count s) 2)) (subs s 0 (dec (count s)))])))))
    (:array :set)
    (let [items (:items v)]
      (when (seq items)
        (concat [(assoc v :items [])]
                (for [i (range (count items))]
                  (assoc v :items (vec (concat (subvec (vec items) 0 i) (subvec (vec items) (inc i))))))
                (for [i (range (count items))
                      s (simpler (nth items i))]
                  (assoc v :items (assoc (vec items) i s))))))
    :map
    (let [entries (:entries v)]
      (when (seq entries)
        (concat [(assoc v :entries [])]
                (for [i (range (count entries))]
                  (assoc v :entries (vec (concat (subvec entries 0 i) (subvec entries (inc i))))))
                (for [i (range (count entries))
                      s (simpler (second (nth entries i)))]
                  (assoc-in v [:entries i 1] s)))))
    nil))
