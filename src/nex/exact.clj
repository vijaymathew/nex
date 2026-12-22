(ns nex.exact
  "Exact Integer arithmetic in contracts (docs/proposals/unbounded-contracts.md).

   In the text of a contract clause (`require`, `ensure`, a class or loop
   `invariant`, a `variant`, an `assert`), and in the body of a `fn` written
   in one, Integer arithmetic does not overflow. `mark-program` notes the
   nodes this concerns, with `:exact true`, when a file is parsed, so that
   both backends and the prover see the same nodes:

   - arithmetic (`+ - * / % ^`) and comparisons (`< <= > >= = /=`);
   - unary minus;
   - `when`, which passes on a branch's value;
   - `old`, which keeps its operand's value;
   - a call of `abs`, `min` or `max`, which Integer has.

   A marked node computes exactly, on Integers, and asks its operands for
   their exact values: it is aware of them. Anywhere else a value is used, it
   must fit in an Integer again: a marked node whose parent is not aware
   narrows its own result. A marked node that neither has an aware parent
   nor an operand that may be too large computes as code does
   (needs-exact?), so what it gives and raises does not change. So which values may be too large for an Integer is decided by the
   parent, as the backends lower or evaluate it: the interpreter with
   nex.interpreter/eval-operand, the compiler with nex.lower/lower-exact."
  )

(def ^:private arithmetic #{"+" "-" "*" "/" "%" "^"})
(def ^:private comparison #{"<" "<=" ">" ">=" "=" "/="})

(def integer-features
  "Integer's features that a contract computes exactly, with their arity."
  {"abs" 0 "min" 1 "max" 1})

(defn arithmetic? [operator] (contains? arithmetic operator))

(defn- marks?
  "Whether NODE is one mark-program notes."
  [{:keys [type operator method args target]}]
  (case type
    :binary (or (contains? arithmetic operator) (contains? comparison operator))
    :unary (= "-" operator)
    (:when :old) true
    :call (and (some? target)
               (= (get integer-features method ::none) (count args)))
    false))

(defn- rebuild
  "X with F applied to each of its parts: X itself when no part changes."
  [f x]
  (cond
    (map? x) (reduce-kv (fn [m k v]
                          (let [v' (f v)] (if (identical? v v') m (assoc m k v'))))
                        x x)
    (vector? x) (let [v (mapv f x)]
                  (if (every? true? (map identical? x v)) x (with-meta v (meta x))))
    (seq? x) (let [v (doall (map f x))]
               (if (every? true? (map identical? x v)) x (with-meta (apply list v) (meta x))))
    :else x))

(defn- memo
  "F, giving one result for each collection it is given, by identity. The
   type checker notes what it finds of a node by the node's identity
   (nex.verify/prove-options), and a `fn` literal shares its body with the
   class made for it: a copy of it would be another node."
  [f]
  (let [cache (java.util.IdentityHashMap.)]
    (fn [x]
      (if-not (coll? x)
        x
        (if (.containsKey cache x)
          (.get cache x)
          (let [r (f x)] (.put cache x r) r))))))

(defn mark-program
  "PROGRAM, a parsed program, with the arithmetic in its contract clauses
   marked exact (see the namespace doc). Marking again changes nothing, and
   a node that does not change is kept as it is, by identity (see memo)."
  [program]
  (let [mark (atom nil)
        walk (atom nil)]
    ;; a part of a clause: each node marks? holds of noted
    (reset! mark (memo (fn [x]
                         (let [x (rebuild @mark x)]
                           (if (and (map? x) (marks? x) (not (true? (:exact x))))
                             (assoc x :exact true)
                             x)))))
    (let [assertions (memo (fn [as]
                             (if (sequential? as)
                               (rebuild (memo #(if (map? %) (update % :condition @mark) %)) as)
                               as)))]
     (letfn [;; a node's clauses, if it has any: a routine's `require`,
            ;; `ensure` and `variant`, a class's or a loop's `invariant`, a
            ;; loop's `variant`, an `assert`'s assertions
            (clauses [node]
              (cond-> node
                (sequential? (:require node)) (update :require assertions)
                (sequential? (:ensure node)) (update :ensure assertions)
                (sequential? (:invariant node)) (update :invariant assertions)
                (map? (:variant node)) (update :variant @mark)
                (= :assert (:type node)) (update :assertions assertions)))]
      (reset! walk (memo (fn [x]
                           (let [x (rebuild @walk x)]
                             (if (map? x) (clauses x) x)))))
      (@walk program)))))

(defn marked?
  "Whether NODE computes exactly: it is in a contract clause."
  [node]
  (and (map? node) (true? (:exact node))))

(defn producer?
  "Whether NODE is a marked node that may give an Integer too large for a
   Long: arithmetic, unary minus, `when`, `old`, `abs`, `min` or `max`."
  [node]
  (and (marked? node)
       (case (:type node)
         :binary (arithmetic? (:operator node))
         (:unary :when :old :call) true
         false)))

(defn needs-exact?
  "Whether a marked node must compute exactly: when its parent is aware of
   exact values (BIG-OK?), or one of OPERANDS may give a value too large for
   a Long. Otherwise it computes as code does, with the same value and the
   same errors: every value it is given is an Integer."
  [big-ok? operands]
  (or big-ok? (boolean (some producer? operands))))
