(ns nex.argument-changes
  "Which of the objects a routine is given it may change: an array it adds
   to, an object it sets a field of. `nex contracts` (nex.contract-changes)
   reports a routine that did not before and now does, since no contract has
   to say so, and nothing else would.

   Decided on the syntax tree, with no type checker, so by what can be seen:

   - A variable is followed to what it may name where it is used: after
     `result := xs`, `result.add(1)` changes xs. In a `fn`, a task, and
     where there is a `rescue`, to all it may ever name.
   - What is reached through an argument is part of it: `b.items.add(1)` and
     `bs.get(0).put(1)` change b and bs. A new container that shares
     elements with one (`xs.slice(0, 2)`, `[b]`) can be changed itself, but
     its elements are still the argument's. `clone` copies those too.
   - A call changes what the routine it calls does: by name where the type
     of the receiver is not known here to be a built-in one, as
     nex.check.model/effects does it.

   Not seen: a change through an object that keeps what it was given
   (`create Sorter.make(xs)`, then `s.sort()`), and one a function value, or
   Java code, makes."
  (:require [clojure.set :as set]
            [nex.ast-walk :as ast-walk]
            [nex.check.model :as model]))

;; A root is [WHAT HELD?]: WHAT is the position of a parameter, or :this;
;; HELD? is whether a value only holds things that are part of WHAT, and is
;; not part of it itself.

(def ^:private value-types
  #{"String" "Integer" "Integer64" "Byte" "Integer16" "Integer32" "Real" "Char" "Boolean" "Big_Integer"})

(def ^:private commands
  "The methods of each built-in type that change the object."
  (let [atomic #{"store" "compare_and_set" "get_and_add" "add_and_get" "increment" "decrement" "get_and_set"}]
    {"Array" #{"add" "add_at" "put" "set" "remove"}
     "Map" #{"put" "set" "remove"}
     "Set" #{"add" "remove"}
     "Min_Heap" #{"insert" "extract_min" "try_extract_min"}
     "Atomic_Integer" atomic "Atomic_Integer64" atomic
     "Atomic_Boolean" atomic "Atomic_Reference" atomic
     "Channel" #{"send" "try_send" "receive" "try_receive" "close"}}))

(def ^:private getters
  "The methods of built-in types that give a thing the object holds."
  #{"get" "try_get" "item" "value" "key" "peek" "try_peek" "extract_min" "try_extract_min"
    "load" "get_and_set" "receive" "try_receive"})

(defn- base [aliases t]
  (loop [t t seen #{}]
    (let [b (model/type-base t)]
      (if (and (contains? aliases b) (not (seen b)))
        (recur (get aliases b) (conj seen b))
        b))))

(defn- type-args [t] (when (map? t) (or (:type-args t) (:type-params t))))

(defn- maps-in
  "The maps of X, but not the class a `fn` is compiled as: its body is there
   as written too."
  [x]
  (ast-walk/maps x #(not= :class (:type %))))

(defn- bare-name
  "The name, when X is no more than one."
  [x]
  (cond (string? x) x
        (= :identifier (:type x)) (:name x)
        (and (= :call (:type x)) (nil? (:target x)) (not (:has-parens x)) (empty? (:args x))) (:method x)))

(defn- binding-of
  "[name value type] when N gives a variable a value."
  [n]
  (case (:type n)
    :let [(:name n) (:value n) (:var-type n)]
    :assign [(:target n) (:value n) nil]
    (:attached-test :convert) [(:var-name n) (:value n) (:target-type n)]
    nil))

(defn- prepare
  "Routine R with what is looked at in it, once."
  [r]
  (let [ns (maps-in [(:body r) (:rescue r)])
        bindings (concat (keep binding-of ns)
                         (for [m ns :when (= :match (:type m)) c (:clauses m) :when (:var-name c)]
                           [(:var-name c) (:expr m) (:class-name c)]))
        declared (set (concat ["result"] (map :name (:params r))
                              (keep #(when (#{:let :attached-test :convert} (:type %))
                                       (or (:name %) (:var-name %))) ns)
                              (keep :var-name (mapcat :clauses ns))))]
    (assoc r ::nodes ns ::bindings bindings ::variables declared)))

(defn key-of [r] [(:kind r) (:owner r) (:name r) (count (:params r))])

(defn- analyse
  "{:changes {what reason node} :gives roots}: what routine R may change, and
   what its result may be part of, as far as KNOWN, {key the same}, says for
   those it calls."
  [{:keys [by-name fields aliases]} known r]
  (let [{:keys [params owner return-type]} r
        ns (::nodes r)
        variable? (::variables r)
        value? #(contains? value-types (base aliases %))
        types (merge {"result" return-type}
                     (into {} (for [[n _ t] (::bindings r) :when t] [n t]))
                     (into {} (map (juxt :name :type)) params))
        field-type (fn [n] (let [ts (distinct (map :field-type (get fields n)))]
                             (when (= 1 (count ts)) (first ts))))
        own-field? (fn [n] (and owner (not (variable? n)) (contains? fields n)))
        callees (fn [method argc receiver?]
                  (for [c (get by-name method)
                        :when (and (= argc (count (:params c)))
                                   (= receiver? (= :method (:kind c))))]
                    c))]
    (letfn [(type-of [x]
              (if-let [n (bare-name x)]
                (if (variable? n) (get types n) (field-type n))
                (case (:type x)
                  :this owner
                  :create (:class-name x)
                  :call (cond
                          (nil? (:target x))
                          (let [ts (distinct (map :return-type (callees (:method x) (count (:args x)) (boolean owner))))]
                            (when (= 1 (count ts)) (first ts)))
                          (contains? commands (base aliases (type-of (:target x))))
                          (when (#{"get" "try_get" "peek" "try_peek"} (:method x))
                            (last (type-args (type-of (:target x)))))
                          (:has-parens x) nil
                          :else (field-type (:method x)))
                  :array-literal "Array" :map-literal "Map" :set-literal "Set"
                  (:integer :real :string :char :boolean :binary :unary) "Integer"
                  nil)))

            (held [roots] (set (map (fn [[w _]] [w true]) roots)))
            (whole [roots] (set (map (fn [[w _]] [w false]) roots)))

            ;; what the result of calling C may be part of
            (given [vars c target args]
              (reduce (fn [out [w h]]
                        (let [rs (if (= :this w) target (roots vars (get args w)))]
                          (into out (if h (held rs) rs))))
                      #{} (:gives (get known (key-of c)))))

            (roots [vars x]
              (cond
                (nil? x) #{}
                (sequential? x) (reduce into #{} (map #(roots vars %) x))
                :else
                (let [n (bare-name x)]
                  (cond
                    (and (value? (type-of x)) (type-of x)) #{}
                    (and n (variable? n)) (get vars n #{})
                    (and n (own-field? n)) (conj (get vars n #{}) [:this false])
                    n (reduce into #{} (map #(given vars % #{[:this false]} []) (callees n 0 (boolean owner))))
                    :else
                    (case (:type x)
                      :this #{[:this false]}
                      :when (into (roots vars (:consequent x)) (roots vars (:alternative x)))
                      (:array-literal :set-literal) (held (roots vars (:elements x)))
                      :map-literal (held (roots vars (mapcat #(if (map? %) (vals (select-keys % [:key :value])) %) (:entries x))))
                      :create (held (roots vars (:args x)))
                      :convert (roots vars (:value x))
                      :call (call-roots vars x)
                      #{})))))

            (call-roots [vars {:keys [target method args]}]
              (if (nil? target)
                (reduce into #{} (map #(given vars % #{[:this false]} args)
                                      (concat (callees method (count args) false)
                                              (when owner (callees method (count args) true)))))
                (let [rs (roots vars target) t (base aliases (type-of target))]
                  (cond
                    (= "clone" method) #{}
                    (or (contains? commands t) (nil? t))
                    (into (if (contains? getters method) (whole rs) (held rs))
                          (when (nil? t)
                            ;; a field of an object not known here, or a
                            ;; routine that gives a part of it
                            (concat (when (contains? fields method) (whole rs))
                                    (mapcat #(given vars % rs args) (callees method (count args) true)))))
                    (and (empty? args) (contains? fields method)) (whole rs)
                    :else (reduce into #{} (map #(given vars % rs args) (callees method (count args) true)))))))

            (changed [vars n]
              ;; the roots N changes
              (case (:type n)
                :assign (when (own-field? (:target n)) #{[:this false]})
                :member-assign (roots vars (:object n))
                :create (callee-changes vars (get by-name (:constructor n)) #{} (:args n)
                                        #(and (= :constructor (:kind %)) (= (model/type-base (:class-name n)) (:owner %))))
                :call
                (let [{:keys [target method args]} n t (when target (base aliases (type-of target)))]
                  (cond
                    (nil? target)
                    (when-not (and (bare-name n) (or (variable? method) (own-field? method)))
                      (callee-changes vars (get by-name method) #{[:this false]} args
                                      #(or (= :function (:kind %)) (and owner (= :method (:kind %))))))
                    (contains? value-types t) nil
                    (contains? commands t) (when (contains? (commands t) method) (roots vars target))
                    :else
                    (into (or (when (and (nil? t) (some #(contains? % method) (vals commands))) (roots vars target)) #{})
                          (callee-changes vars (get by-name method) (roots vars target) args
                                          #(= :method (:kind %))))))
                nil))

            (callee-changes [vars cs target args may?]
              (reduce (fn [out c]
                        (reduce (fn [out what]
                                  (into out (if (= :this what) target (roots vars (get (vec args) what)))))
                                out (keys (:changes (get known (key-of c))))))
                      #{} (filter #(and (may? %) (= (count args) (count (:params %)))) cs)))]
      (let [start (into {} (keep-indexed (fn [i p] (when-not (value? (:type p)) [(:name p) #{[i false]}]))) params)
            vars (loop [vars start]
                   (let [next (reduce (fn [vs [n value t]]
                                        (if (and t (value? t)) vs
                                            (update vs n (fnil into #{}) (roots vs value))))
                                      vars (::bindings r))]
                     (if (= next vars) vars (recur next))))
            found (volatile! {})
            note! (fn [vars n]
                    (doseq [[what held?] (changed vars n)
                            :when (not (or held? (contains? @found what)))]
                      (vswap! found assoc what n)))
            join (partial merge-with into)]
        ;; Follows the statements, with ENV what each variable may name
        ;; there; VARS is what it may name anywhere.
        (letfn [(anywhere [x] (doseq [n (maps-in x)] (note! vars n)) vars)
                (in-turn [env x]
                  (cond
                    (sequential? x) (reduce in-turn env x)
                    (or (not (map? x)) (= :class (:type x))) env
                    (seq (:rescue x)) (anywhere x)
                    :else
                    (case (:type x)
                      (:anonymous-function :spawn) (do (anywhere x) env)
                      (:let :assign)
                      (let [env (in-turn env (:value x)) [n value t] (binding-of x)]
                        (note! env x)
                        (assoc env n (if (and t (value? t)) #{} (roots env value))))
                      :if
                      (loop [env (in-turn env (:condition x)) out (in-turn env (:then x)) more (:elseif x)]
                        (if-let [[e & more] (seq more)]
                          (let [env (in-turn env (:condition e))]
                            (recur env (join out (in-turn env (:then e))) more))
                          (join out (in-turn env (:else x)))))
                      :loop
                      (loop [env (in-turn env (:init x))]
                        (let [next (join env (in-turn (in-turn env (:until x)) (:body x)))]
                          (if (= next env) env (recur next))))
                      :match
                      (let [env (in-turn env (:expr x)) in-clause (fn [c] (in-turn (assoc env (:var-name c) (roots env (:expr x)))
                                                                                  [(:bindings c) (dissoc c :bindings)]))]
                        (reduce join env (cons (in-turn env (:else x)) (map in-clause (:clauses x)))))
                      :scoped-block (in-turn env (:body x))
                      ;; anything else: what is in it may run or not
                      (do (note! env x)
                          (let [out (reduce (fn [out part] (join out (in-turn env part)))
                                            env (vals (dissoc x :invariant :variant :type)))]
                            (if-let [[n value] (binding-of x)]
                              (update out n (fnil into #{}) (roots env value))
                              out))))))]
          (let [end (if (seq (:rescue r)) (anywhere [(:body r) (:rescue r)]) (in-turn start (:body r)))]
            {:changes @found
             :gives (if (and return-type (value? return-type)) #{} (get end "result" #{}))}))))))

(defn argument-changes
  "{key {position node}}: for each routine of ROUTINES (units, as
   nex.contract-changes/program gives them, of a file and what it interns),
   its parameters it may change, each with the first node that does. FIELDS
   are the units of the fields, and ALIASES the `declare type`s."
  [{:keys [routines fields aliases]}]
  (let [rs (mapv prepare (remove #(= :lemma (:kind %)) routines))
        ctx {:by-name (group-by :name rs)
             :fields (group-by :name fields)
             :aliases (into {} (map (juxt :name :type-expr)) aliases)}
        summary (fn [s] {:changes (set (keys (:changes s))) :gives (:gives s)})]
    (loop [known {}]
      (let [next (reduce (fn [out r]
                           (let [s (analyse ctx known r) k (key-of r) before (get out k)]
                             ;; two of one key: extensions of two files
                             (assoc out k {:changes (merge (:changes s) (:changes before))
                                           :gives (set/union (or (:gives before) #{}) (:gives s))})))
                         {} rs)]
        (if (= (update-vals next summary) (update-vals known summary))
          (into {} (for [[k s] next] [k (dissoc (:changes s) :this)]))
          (recur next))))))
