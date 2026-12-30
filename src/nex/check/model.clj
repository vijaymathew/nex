(ns nex.check.model
  "What `nex check` tests, read off a type-checked program: its classes, each
   with its creation procedures and public routines (inherited ones too), and
   its free functions. A generic class is tested as one instantiation, so the
   parameter types here are resolved for it. A routine that may reach outside
   the program (files, the network, the clock, threads, Java) is marked with
   the reason, and is not called.

   Types are kept as the AST writes them: a name (\"Integer\", \"G\") or a map
   ({:base-type \"Array\" :type-args [\"G\"]}, {:base-type \"Dog\"
   :detachable true})."
  (:require [clojure.string :as str]
            [nex.clashes :as clashes]
            [nex.intern :as intern]))

;;
;; Types
;;

(def scalar-types
  #{"Integer" "Integer16" "Integer32" "Byte" "Real" "Boolean" "Char" "String"})

(def collection-types #{"Array" "Map" "Set"})

(defn type-base [t] (if (map? t) (:base-type t) t))

(defn type-args [t] (when (map? t) (:type-args t)))

(defn detachable? [t] (boolean (and (map? t) (:detachable t))))

(defn attached
  "T without its `?`."
  [t]
  (if (detachable? t)
    (let [t' (dissoc t :detachable)]
      (if (and (= [:base-type] (keys t')) (string? (:base-type t')))
        (:base-type t')
        t'))
    t))

(defn function-type?
  "Is T a `Function(...)` type with its signature written out?"
  [t]
  (and (map? t) (= "Function" (:base-type t)) (contains? t :param-types)))

(defn type-text
  "T as Nex writes it: `Integer`, `Array[G]`, `?Dog`,
   `Function(Integer, String): Boolean`."
  [t]
  (cond
    (string? t) t
    (function-type? t) (str (when (:detachable t) "?")
                            "Function(" (str/join ", " (map (comp type-text :type) (:param-types t))) ")"
                            (when-let [r (:return-type t)] (str ": " (type-text r))))
    (map? t) (str (when (:detachable t) "?")
                  (:base-type t)
                  (when (seq (:type-args t))
                    (str "[" (str/join ", " (map type-text (:type-args t))) "]")))
    :else (str t)))

(defn subst-type
  "T with each generic parameter named in SUBST replaced."
  [t subst]
  (cond
    (empty? subst) t
    (string? t) (get subst t t)
    (map? t) (let [base (:base-type t)
                   replaced (when (string? base) (get subst base))
                   t' (cond-> t
                        (seq (:type-args t)) (update :type-args (fn [args] (mapv #(subst-type % subst) args)))
                        (seq (:param-types t)) (update :param-types
                                                       (fn [ps] (mapv #(update % :type subst-type subst) ps)))
                        (:return-type t) (update :return-type subst-type subst))]
               (cond
                 (nil? replaced) t'
                 (string? replaced) (assoc t' :base-type replaced)
                 ;; `?G` with G := Array[Integer]: the replacement, detachable.
                 :else (cond-> replaced (:detachable t) (assoc :detachable true))))
    :else t))

;;
;; Classes
;;

(defn synthetic-class?
  "A class the compiler made: a free function's wrapper, a closure, a
   refinement check."
  [class-name]
  (or (str/ends-with? class-name "_Function")
      (str/starts-with? class-name "AnonymousFunction_")
      (str/starts-with? class-name "__")))

(defn- feature-sections [class-def]
  (filter #(= :feature-section (:type %)) (:body class-def)))

(defn- own-methods
  "CLASS-DEF's own routines, each with :private? from its section."
  [class-def]
  (for [section (feature-sections class-def)
        member (:members section)
        :when (= :method (:type member))]
    (assoc member :private? (= :private (-> section :visibility :type)))))

(defn- own-constructors [class-def]
  (mapcat :constructors (filter #(= :constructors (:type %)) (:body class-def))))

(defn- parent-subst
  "The substitution for the generic parameters of PARENT-DEF, inherited as
   `inherit Parent[ARGS]` by a class whose own substitution is SUBST."
  [parent-def generic-args subst]
  (zipmap (map :name (:generic-params parent-def))
          (map #(subst-type % subst) generic-args)))

(defn- routine-record
  "A routine as the checker sees it: DECLARED-IN, the class whose text it is."
  [declared-in m subst]
  {:name (:name m)
   :declared-in declared-in
   :routine-name (str declared-in "." (:name m))
   :params (mapv #(update % :type subst-type subst) (or (:params m) []))
   :return-type (some-> (:return-type m) (subst-type subst))
   :private? (:private? m)
   :deferred? (boolean (or (:declaration-only? m) (nil? (:body m))))
   :require? (boolean (seq (:require m)))
   :ensure? (boolean (seq (:ensure m)))
   :def m})

(defn- routine-key [r] [(:name r) (count (:params r))])

(defn routines
  "The routines an object of CLASS-NAME has, under SUBST (its generic
   parameters' types), keyed [name arity]: inherited ones, the first
   parent's of two, replaced by the class's own of the same name and arity."
  ([class-map class-name subst] (routines class-map class-name subst #{}))
  ([class-map class-name subst seen]
   (let [class-def (get class-map class-name)]
     (if (or (nil? class-def) (contains? seen class-name))
       {}
       (let [seen (conj seen class-name)
             inherited (reduce (fn [acc {:keys [parent generic-args]}]
                                 (if-let [parent-def (get class-map parent)]
                                   (merge (routines class-map parent
                                                    (parent-subst parent-def generic-args subst)
                                                    seen)
                                          acc)
                                   acc))
                               {}
                               (:parents class-def))
             own (into {} (map (fn [m] (let [r (routine-record class-name m subst)]
                                         [(routine-key r) r])))
                       (own-methods class-def))]
         (merge-with (fn [inherited-r own-r]
                       ;; An effected deferred routine is the heir's; a
                       ;; redeclared one keeps the contract it inherits.
                       (assoc own-r
                              :require? (or (:require? own-r) (:require? inherited-r))
                              :ensure? (or (:ensure? own-r) (:ensure? inherited-r))))
                     inherited own))))))

(defn constructors
  "The creation procedures CLASS-NAME has under SUBST: its own, and those of
   its ancestors whose names it does not declare itself. Not two of one
   name from unrelated parents, which no program can use: the name is
   ambiguous."
  ([class-map class-name subst] (constructors class-map class-name subst #{}))
  ([class-map class-name subst seen]
   (let [class-def (get class-map class-name)]
     (if (or (nil? class-def) (contains? seen class-name))
       []
       (let [own (mapv #(routine-record class-name % subst) (own-constructors class-def))
             own-names (set (map :name own))
             inherited (for [{:keys [parent generic-args]} (:parents class-def)
                             :let [parent-def (get class-map parent)]
                             :when parent-def
                             c (constructors class-map parent
                                             (parent-subst parent-def generic-args subst)
                                             (conj seen class-name))
                             :when (not (own-names (:name c)))]
                         c)
             by-key (group-by routine-key inherited)
             ambiguous? #(next (distinct (map :declared-in (by-key (routine-key %)))))]
         (vec (concat own (remove ambiguous? (distinct inherited)))))))))

(defn ancestors-of
  "Every class CLASS-NAME inherits from, at any distance."
  [class-map class-name]
  (loop [todo [class-name] seen #{}]
    (if-let [[c & more] (seq todo)]
      (let [parents (keep :parent (:parents (get class-map c)))
            new (remove seen parents)]
        (recur (concat more new) (into seen new)))
      seen)))

(defn conforms?
  "Is an object of class SUB usable where SUP is expected?"
  [class-map sub sup]
  (or (= sub sup) (contains? (ancestors-of class-map sub) sup)))

(defn concrete-classes
  "The classes that can be created where CLASS-NAME is expected: itself
   unless deferred, and its creatable descendants."
  [class-map class-name]
  (->> (vals class-map)
       (remove :deferred?)
       (map :name)
       (remove synthetic-class?)
       (filter #(conforms? class-map % class-name))
       sort
       vec))

;;
;; Effects
;;

(def ^:private effect-prefixes
  ["__binary_file_" "__text_file_" "__path_" "http_"])

(def ^:private effect-builtins
  "Built-in functions that reach outside the program, or whose result
   changes from run to run."
  #{"sleep" "exit" "await_all" "await_any" "hint_spin" "random_real" "__datetime_now"})

(defn- effect-builtin? [name]
  (and (string? name)
       (or (contains? effect-builtins name)
           (some #(str/starts-with? name %) effect-prefixes))))

(defn- nodes
  "Every map within X."
  [x]
  (cond
    (map? x) (cons x (mapcat nodes (vals x)))
    (sequential? x) (mapcat nodes x)
    :else nil))

(defn direct-effects
  "Each reason the code of DEF (a routine's definition) itself reaches
   outside the program."
  [def]
  (keep (fn [n]
          (case (:type n)
            :spawn "starts a task"
            :select "waits on channels"
            :with "runs host (Java) code"
            :call (cond
                    (and (nil? (:target n)) (effect-builtin? (:method n)))
                    (str "calls " (:method n))
                    (#{"console" "program"} (:target n))
                    (str "uses " (:target n))
                    :else nil)
            nil))
        (nodes (select-keys def [:body :rescue :require :ensure]))))

(defn- direct-effect
  "Why the code of DEF itself reaches outside the program, or nil."
  [def]
  (first (direct-effects def)))

(defn called-names
  "The routine names, and the [class constructor] pairs of `create`s, DEF's
   code reaches: by name only, so a call reaches every routine of that name."
  [def]
  (let [ns (nodes (select-keys def [:body :rescue :require :ensure]))]
    {:names (set (keep #(when (= :call (:type %)) (:method %)) ns))
     :creates (set (keep #(when (= :create (:type %))
                            [(type-base (:class-name %)) (:constructor %)])
                         ns))}))

(defn effects
  "{key reason} for every routine (key [class name], or [nil name] for a
   free function) of PROGRAM's classes and functions that may reach outside
   the program: directly, or by calling, by name, one that does."
  [class-map functions]
  (let [entries (concat
                 (for [c (vals class-map)
                       m (concat (own-methods c) (own-constructors c))]
                   [[(:name c) (:name m) (= :constructor (:type m))] m])
                 (for [f functions]
                   [[nil (:name f) false] f]))
        ;; the library's Big_Integer's Java code changes nothing
        ;; (nex.intern/effect-free-library?)
        library? (into #{} (keep (fn [c] (when (intern/effect-free-library? (:source-file c)) (:name c))))
                       (vals class-map))
        library-fn? (into #{} (keep (fn [f] (when (intern/effect-free-library? (:source-file f)) (:name f))))
                          functions)
        direct (into {} (keep (fn [[[c n _ :as k] def]]
                                (when-not (if c (library? c) (library-fn? n))
                                  (when-let [why (direct-effect def)] [k why]))))
                     entries)
        calls (into {} (map (fn [[k def]] [k (called-names def)])) entries)]
    (loop [tainted direct]
      (let [tainted-names (into {} (keep (fn [[[_ n ctor?] _]] (when-not ctor? [n true])))
                                tainted)
            tainted-ctors (into #{} (keep (fn [[[c n ctor?] _]] (when ctor? [c n]))) tainted)
            more (into {}
                       (keep (fn [[k {:keys [names creates]}]]
                               (when-not (contains? tainted k)
                                 (if-let [n (some #(when (tainted-names %) %) names)]
                                   [k (str "calls " n ", which may have effects")]
                                   (when-let [[c ctor] (some #(when (tainted-ctors %) %) creates)]
                                     [k (str "creates " c " with " ctor ", which may have effects")])))))
                       calls)]
        (if (empty? more)
          (into {} (map (fn [[[c n _] why]] [[c n] why])) tainted)
          (recur (merge tainted more)))))))

;;
;; Constants, for test values
;;

(defn literal-constants
  "{:integers #{..} :strings #{..}} written anywhere in DEFS."
  [defs]
  (let [ns (nodes defs)]
    {:integers (set (keep #(when (= :integer (:type %)) (:value %)) ns))
     :strings (set (keep #(when (and (= :string (:type %)) (string? (:value %))) (:value %)) ns))}))

;;
;; The program
;;

(defn- instantiation
  "Type arguments for testing generic class CLASS-DEF: a parameter
   constrained by a program class gets that class; any other, Integer."
  [class-map class-def]
  (into {}
        (map (fn [{:keys [name constraint]}]
               [name (if (and constraint (contains? class-map (type-base constraint)))
                       constraint
                       "Integer")]))
        (:generic-params class-def)))

(defn class-type
  "The type an object of CLASS-DEF is tested as: its name, with the type
   arguments of its instantiation."
  [class-def subst]
  (if (seq (:generic-params class-def))
    {:base-type (:name class-def)
     :type-args (mapv #(get subst (:name %)) (:generic-params class-def))}
    (:name class-def)))

(defn build
  "The model of a program: MODULE-AST, the type-checked program with its
   interns merged, of which OWN-AST's classes and functions (the file's
   own) are the ones to test."
  [own-ast module-ast]
  (let [class-map (into {} (map (juxt :name identity)) (:classes module-ast))
        functions (vec (remove #(str/starts-with? (:name %) "__") (:functions module-ast)))
        effect-map (effects class-map functions)
        aliases (into {} (map (juxt :name identity)) (:type-aliases module-ast))
        own-class-names (set (map :name (:classes own-ast)))
        own-function-names (set (map :name (:functions own-ast)))
        with-effects (fn [cls r] (assoc r :effect (get effect-map [cls (:name r)])))
        classes (vec
                 (for [c (:classes module-ast)
                       :when (and (own-class-names (:name c))
                                  (not (synthetic-class? (:name c)))
                                  (not (:deferred? c)))
                       :let [subst (instantiation class-map c)]]
                   {:name (:name c)
                    :type (class-type c subst)
                    :subst subst
                    :invariant? (boolean (some (fn [a] (seq (:invariant (get class-map a))))
                                               (cons (:name c) (ancestors-of class-map (:name c)))))
                    :constructors (mapv #(with-effects (:declared-in %) %)
                                        (constructors class-map (:name c) subst))
                    :routines (->> (vals (apply dissoc (routines class-map (:name c) subst)
                                                      ;; no program can call these on it
                                                      (clashes/ambiguous-keys class-map (:name c))))
                                   (remove :private?)
                                   (remove :deferred?)
                                   (map #(with-effects (:declared-in %) %))
                                   (sort-by :name)
                                   vec)}))
        free-functions (vec
                        (for [f functions
                              :when (own-function-names (:name f))]
                          {:name (:name f)
                           :routine-name (:name f)
                           :function? true
                           :params (vec (or (:params f) []))
                           :return-type (:return-type f)
                           :require? (boolean (seq (or (:require f)
                                                       (some-> f :class-def :body first :members first :require))))
                           :ensure? (boolean (seq (or (:ensure f)
                                                      (some-> f :class-def :body first :members first :ensure))))
                           :effect (get effect-map [nil (:name f)])
                           :def f}))]
    {:class-map class-map
     :aliases aliases
     :classes classes
     :functions free-functions
     :constants (literal-constants [(:classes own-ast) (:functions own-ast)])}))

(defn resolve-alias
  "T with a `declare type` alias seen through: [type refinement-name], the
   name being that of the alias when it is a refinement (`Integer where ...`)."
  [model t]
  (let [base (type-base t)]
    (if-let [alias (and (string? base) (empty? (type-args t)) (get (:aliases model) base))]
      (let [[t' refinement] (resolve-alias model (:type-expr alias))]
        [(cond-> t' (detachable? t) (as-> x (if (map? x) (assoc x :detachable true)
                                                {:base-type x :detachable true})))
         (or (when (:refinement alias) base) refinement)])
      [t nil])))
