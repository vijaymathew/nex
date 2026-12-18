(ns nex.lemmas
  "Lemmas when a program runs (docs/proposals/static-contracts.md, Lemmas).

   A lemma states a fact for `nex verify` and proves it. A run never runs
   one: a call of a lemma evaluates its arguments and nothing else, so that
   the program does what the proofs say it does, whatever the lemma's body
   would do. (Evaluating the arguments, rather than removing the call with
   them, keeps a proof sound where an argument may raise: the proof of what
   follows assumes it did not.) So each backend is given the lemma with no
   body and no contracts: runnable-class, runnable-program. Each other
   routine is given without its ghost code (nex.ghost), which a run never
   runs either.

   `nex check` tests lemmas, and binds *checked?*: a lemma then keeps its
   contract, so that a call of it checks that what it states holds there,
   but still has no body, which is a proof, not a computation: run, the
   proof of a fact about every n up to a million recurses a million deep."
  (:require [nex.ghost :as ghost]))

(def ^:dynamic *checked?*
  "Whether a lemma keeps its contract when it runs: only for `nex check`."
  false)

(defn- runnable-method
  [m]
  (cond
    (not (map? m)) m
    (:lemma? m) (cond-> (assoc m :body [] :variant nil :rescue nil)
                  (not *checked?*) (assoc :require nil :ensure nil))
    ;; a routine's ghost code (nex.ghost)
    :else (ghost/runnable m)))

(defn runnable-class
  "CLASS-DEF, with the method of a lemma's generated class emptied."
  [class-def]
  (if (and (map? class-def)
           (some (fn [section] (some #(and (map? %) (or (:lemma? %) (ghost/declares-ghost? %)))
                                     (:members section)))
                 (:body class-def)))
    (update class-def :body
            (fn [sections] (mapv #(update % :members (partial mapv runnable-method)) sections)))
    class-def))

(defn runnable-function
  "FN-NODE, a :function node, emptied when it is a lemma, and without its
   ghost code otherwise."
  [fn-node]
  (cond
    (:lemma? fn-node)
    (-> fn-node
        (assoc :body [] :variant nil)
        (cond-> (not *checked?*) (assoc :require nil :ensure nil))
        (update :class-def runnable-class))
    (ghost/declares-ghost? (:body fn-node))
    (-> (ghost/runnable fn-node) (update :class-def runnable-class))
    :else fn-node))

(defn runnable-program
  "PROGRAM with each lemma emptied, its function and its generated class."
  [program]
  (cond-> program
    (:functions program) (update :functions (partial mapv runnable-function))
    (:classes program) (update :classes (partial mapv runnable-class))))
