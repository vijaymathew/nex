(ns nex.clashes
  "Names a class inherits ambiguously (Definition §4.9), when it runs.

   `class C inherit A, B`, where A and B each declare an `f` of their own,
   holds both. The type checker rejects `c.f` (nex.typechecker/
   check-ambiguous-member!), but the object may be used as an A or a B, and
   then the type it is used as says which `f` is meant: through a `b: B`,
   `b.f` is B's. An object's class alone does not say, so a call or a field
   read of such a name needs that type.

   - The compiled backend knows it where it lowers the call.
   - The interpreter has no static types. The type checker notes them for it
     (nex.typechecker/*receiver-types*), as a table (receiver-table) that
     says it of the nodes of each file as the file is parsed again, since
     the interpreter loads interned files itself (annotate).

   Members are matched by name and number of parameters, a field with a
   routine that takes none, and two are unrelated when they descend from no
   common declaration: the rule the type checker applies."
  (:require [clojure.set :as set]))

(defn- members [class-def]
  (->> (:body class-def)
       (filter #(= :feature-section (:type %)))
       (mapcat (fn [section]
                 (map #(if (:visibility %) % (assoc % :visibility (:visibility section)))
                      (:members section))))))

(defn- member-key [m]
  (case (:type m)
    :field [(:name m) 0]
    :method [(:name m) (count (:params m))]
    nil))

(def ^:private any-keys
  "What every class has from Any."
  #{["to_string" 0] ["equals" 1] ["hash" 0] ["clone" 0]})

(defn- own-members
  "{key deferred?} of the public members CLASS-DEF declares. An attribute
   that redeclares a query has a getter too, so is not deferred."
  [class-def]
  (reduce (fn [acc m]
            (if-let [k (and (not= :private (-> m :visibility :type)) (member-key m))]
              (update acc k #(and (if (nil? %) true %) (boolean (:declaration-only? m))))
              acc))
          {} (members class-def)))

(defn- unrelated? [a b]
  (and (empty? (set/intersection (:origins a) (:origins b)))
       (not (and (:deferred? a) (:deferred? b)))))

(defn- combine
  "One member's entry from the VERSIONS the parents pass on, the first of
   which is the class's."
  [versions]
  {:origins (into #{} (mapcat :origins) versions)
   :deferred? (:deferred? (first versions))
   :clash? (boolean (or (some :clash? versions)
                        (some (fn [[a & more]] (some #(unrelated? a %) more))
                              (take-while seq (iterate rest versions)))))})

(defn- class-identity [class-def class-name]
  (or (:qualified-name class-def) (:name class-def) class-name))

(defn- member-table
  "{:members {key {:origins #{[class key]} :clash? bool :deferred? bool}}
     :unknown #{class name}}: each public member CLASS-NAME declares or
   inherits, its classes from LOOKUP, a function from a name to a class
   definition or nil, and the ancestors LOOKUP does not know (Comparable, a
   Java class), whose members nobody lists here: what such a class's heirs
   declare may be a member of its. MEMO, an atom, keeps each class's."
  [lookup class-name memo]
  (or (get @memo class-name)
      (let [any-table (into {} (map (fn [k] [k {:origins #{["Any" k]}}])) any-keys)
            class-def (lookup class-name)
            _ (swap! memo assoc class-name {:members {} :unknown #{}}) ; a cycle ends here
            result
            (if-not class-def
              {:members any-table :unknown (if (= "Any" class-name) #{} #{class-name})}
              (let [parents (mapv #(member-table lookup (:parent %) memo) (:parents class-def))
                    unknown (into #{} (mapcat :unknown) parents)
                    versions (reduce (fn [acc t]
                                       (reduce-kv (fn [acc k e] (update acc k (fnil conj []) e))
                                                  acc (:members t)))
                                     {} parents)
                    inherited (merge any-table (update-vals versions combine))
                    id (class-identity class-def class-name)]
                {:unknown unknown
                 :members (reduce-kv
                           (fn [acc k deferred?]
                             (assoc acc k {:origins (or (:origins (get inherited k))
                                                        (into #{[id k]} (map #(vector % k)) unknown))
                                           :deferred? deferred?}))
                           inherited (own-members class-def))}))]
        (swap! memo assoc class-name result)
        result)))

(defn ambiguous-keys
  "The [name arity] of each member that the class CLASS-NAME inherits
   ambiguously and does not declare itself, its classes from LOOKUP, a
   function from a name to a class definition or nil."
  [lookup class-name]
  (letfn [(multiple? [cn seen]
            (when-not (seen cn)
              (let [ps (:parents (lookup cn))]
                (or (next ps) (some #(multiple? (:parent %) (conj seen cn)) ps)))))]
    (if (multiple? class-name #{})
      (into #{} (keep (fn [[k e]] (when (:clash? e) k)))
            (:members (member-table lookup class-name (atom {}))))
      #{})))

(defn receiver-class
  "The class that the receiver of NODE, a call or an assignment of a field,
   is used as, or nil when it is not known (annotate)."
  [node]
  (::receiver-class (meta node)))

(defn view-path
  "The way from an object of class CLASS-NAME to the part of it that says
   what member K, a [name arity], is when the object is used as a TARGET, a
   class it inherits from: the names of the parents it goes through. Nil
   when K is not ambiguous on the class, or it is no TARGET: the object's own
   class says it then, as always.

   The way is the first one to a TARGET, in `inherit` order, and ends at the
   first class on it that has one K only: so an heir of TARGET that
   redefines K still wins. SAME? says whether two names are one class's."
  [lookup same? class-name target k]
  (letfn [(way [cn seen]
            (cond
              (same? cn target) []
              (contains? seen cn) nil
              :else (some (fn [{:keys [parent]}]
                            (when-let [p (way parent (conj seen cn))]
                              (into [parent] p)))
                          (:parents (lookup cn)))))]
    (when (contains? (ambiguous-keys lookup class-name) k)
      (when-let [path (seq (way class-name #{}))]
        (loop [done [] [step & more] path]
          (let [done (conj done step)]
            (if (and more (contains? (ambiguous-keys lookup step) k))
              (recur done more)
              done)))))))

;; ---------------------------------------------------------------------------
;; Receiver types for the interpreter

(defn- call-key
  "What a node of a routine is counted by: calls `e.m(...)` by name and number
   of arguments, assignments `e.x := v` by the field. Nil for any other node."
  [n]
  (when (map? n)
    (case (:type n)
      :call (when (and (:target n) (:method n)) [(:method n) (count (:args n))])
      :member-assign [:assign (:field n)]
      nil)))

(defn- walk-calls
  "X with F applied to each node that has a call-key, in one order that
   depends only on X's shape: F is given the node, its children done, and
   the node as it was."
  [f x]
  (letfn [(walk [x]
            (cond
              (map? x)
              (let [x' (reduce (fn [m k]
                                 (let [v (get x k)
                                       v' (if (coll? v) (walk v) v)]
                                   (if (identical? v v') m (assoc m k v'))))
                               x
                               ;; :class-def of a `fn` holds its body again
                               (sort-by str (remove #{:class-def} (keys x))))
                    x' (if-let [cd (:class-def x)] (let [cd' (walk cd)] (if (identical? cd cd') x' (assoc x' :class-def cd'))) x')]
                (if (call-key x) (f x' x) x'))
              (vector? x) (reduce-kv (fn [acc i e]
                                       (let [e' (if (coll? e) (walk e) e)]
                                         (if (identical? e e') acc (assoc acc i e'))))
                                     x x)
              (seq? x) (let [es (doall (map #(if (coll? %) (walk %) %) x))]
                         (if (every? true? (map identical? x es)) x es))
              :else x))]
    (walk x)))

(defn- routine-id [r]
  [(:type r) (:name r) (count (:params r))])

(defn- update-routines
  "PROGRAM with F applied to [id routine], for each routine, constructor and
   class invariant of its classes and each function. An id is the same for
   the same routine however the program was put together."
  [f program]
  (let [in-class (fn [c]
                   (let [id [:class (:name c)]
                         section (fn [s]
                                   (case (:type s)
                                     :feature-section
                                     (update s :members #(mapv (fn [m] (if (= :method (:type m)) (f (conj id (routine-id m)) m) m)) %))
                                     :constructors
                                     (update s :constructors #(mapv (fn [k] (f (conj id [:create (:name k) (count (:params k))]) k)) %))
                                     s))]
                     (cond-> c
                       (:body c) (update :body #(mapv section %))
                       (seq (:invariant c)) (assoc :invariant (:v (f (conj id :invariant) {:v (:invariant c)}))))))]
    (cond-> program
      (seq (:classes program)) (update :classes #(mapv (fn [c] (if (map? c) (in-class c) c)) %))
      (seq (:functions program))
      (update :functions #(mapv (fn [g]
                                  (if (map? g)
                                    (let [g' (f [:function (:name g)] (dissoc g :class-def))]
                                      (cond-> g'
                                        (:class-def g) (assoc :class-def (in-class (:class-def g)))))
                                    g))
                                %)))))

(defn receiver-table
  "From NOTED, the type checker's IdentityHashMap from a call node to the
   class its receiver is used as, and PROGRAM, the program it checked, the
   same facts of each file's own text:
   {file {routine-id {[method arity] [class or nil, for each such call in the
   routine, in order]}}}, the file nil for the entry file."
  [program ^java.util.IdentityHashMap noted]
  (if (.isEmpty noted)
    {}
    (let [table (volatile! {})
          note! (fn [file id x]
                  (let [calls (volatile! {})]
                    (walk-calls (fn [n original]
                                  (vswap! calls update (call-key original) (fnil conj []) (.get noted original))
                                  n)
                                x)
                    (let [kept (into {} (filter #(some some? (val %))) @calls)]
                      (when (seq kept) (vswap! table assoc-in [file id] kept)))))]
      (doseq [c (:classes program) :when (map? c)]
        (update-routines (fn [id r] (note! (or (:source-file r) (:source-file c)) id r) r) {:classes [c]}))
      (doseq [g (:functions program) :when (map? g)]
        (update-routines (fn [id r] (note! (:source-file g) id r) r) {:functions [g]}))
      (doseq [[file stmts] (group-by :source-file (filter map? (:statements program)))]
        (note! file :statements (vec (remove :predeclared stmts))))
      @table)))

(defn annotate
  "PROGRAM, the text of FILE (nil: the entry file) as parsed, with the class
   that TABLE (receiver-table) says each receiver is used as noted on its
   call: see receiver-class. In its metadata, since nodes are compared
   (nex.confirm finds the one that failed so)."
  [program table file]
  (if-let [routines (get table file)]
    (let [mark (fn [id x]
                 (if-let [calls (get routines id)]
                   (let [seen (volatile! {})]
                     (walk-calls (fn [n original]
                                   (let [k (call-key original)
                                         i (get @seen k 0)
                                         c (get-in calls [k i])]
                                     (vswap! seen assoc k (inc i))
                                     (cond-> n c (vary-meta assoc ::receiver-class c))))
                                 x))
                   x))
          own (vec (remove :predeclared (filter map? (:statements program))))
          marked (mark :statements own)
          by-node (zipmap own marked)]
      (cond-> (update-routines mark program)
        (seq own) (update :statements #(mapv (fn [s] (get by-node s s)) %))))
    program))
