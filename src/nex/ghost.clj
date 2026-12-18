(ns nex.ghost
  "Ghost code (docs/proposals/static-contracts.md, Ghost code): code that
   exists only for proofs, which a run never runs.

   A ghost variable is declared `let ghost x := e`. What is ghost:

   - a statement: a `let ghost`; an assignment to a ghost variable; a call
     that reads a ghost variable, which the type checker allows only of a
     lemma; and, for `nex verify`, any call of a lemma;
   - an `if` or a loop whose condition reads a ghost variable, or whose
     every statement (at least one) is ghost: it is ghost whole, its
     condition too;
   - a clause: a loop's invariant clause, an `assert`'s assertion, and a
     loop's variant, that reads a ghost variable. A loop or `assert` that is
     not ghost keeps its other clauses.

   mark gives each its mark (:ghost? on a statement or a clause,
   :ghost-variant? on a loop); check-errors says where ghost values would
   reach the program; strip takes ghost code away, for a run. A run
   strips without knowing which calls are of lemmas: a lemma's call reads
   no ghost variable there, so it is run, which evaluates its arguments
   and nothing else (nex.lemmas). `nex verify` knows them, and treats more
   as ghost: never less, so what it proves of ghost code holds where a run
   runs it."
  (:require [clojure.string :as str]))

(defn reads
  "The names NODE reads: each identifier in it, at any depth, each name a
   call is made on, and each bare call with no arguments and no
   parentheses, which may be a name."
  [node]
  (let [found (transient #{})]
    (letfn [(walk [x]
              (cond
                (map? x) (do (case (:type x)
                               :identifier (conj! found (:name x))
                               :call (cond
                                       ;; `xs.length`: the target is a name
                                       (string? (:target x)) (conj! found (:target x))
                                       (and (nil? (:target x)) (empty? (:args x))
                                            (false? (:has-parens x)))
                                       (conj! found (:method x)))
                               nil)
                             (run! walk (vals x)))
                (sequential? x) (run! walk x)
                :else nil))]
      (walk node))
    (persistent! found)))

(defn- synthetic?
  "Whether STMT is part of the loop it is in, made by the walker: an
   `across`'s cursor and element, a `repeat`'s count."
  [stmt]
  (let [n (case (:type stmt)
            :let (:name stmt)
            :assign (:target stmt)
            :call (:target stmt)
            nil)]
    (boolean (or (:synthetic stmt) (and (string? n) (str/starts-with? n "__"))))))

(defn- error! [ctx node message]
  (when-let [errors (:errors ctx)]
    (swap! errors conj {:node node :message message})))

(defn- reads-ghost
  "The ghost variables of G that NODE reads, sorted."
  [g node]
  (sort (filter g (reads node))))

(defn- name-list [names]
  (str/join ", " (map #(str "`" % "`") names)))

(defn- real-reading!
  "STMT, which is not ghost, reads the ghost variables of G it reads: an
   error."
  [ctx g stmt]
  (when-let [names (seq (reads-ghost g stmt))]
    (error! ctx stmt (str (name-list names) (if (next names) " are ghost variables" " is a ghost variable")
                          ": only ghost code, which a run never runs, may read "
                          (if (next names) "them" "it")))))

(declare mark-block)

(defn- all-ghost?
  "Whether STMTS have at least one statement of their own, and each is
   ghost."
  [stmts]
  (let [own (remove synthetic? stmts)]
    (and (seq own) (every? :ghost? own))))

(defn- under-ghost-condition!
  "Each statement of STMTS that is not ghost is under a condition that
   reads the ghost variables NAMES: an error."
  [ctx stmts names]
  (doseq [s (remove synthetic? stmts) :when (not (:ghost? s))]
    (error! ctx s (str "this statement is under a condition that reads "
                       (name-list names) ": a run never runs it, so only ghost code may be there"))))

(defn- mark-clauses
  "CLAUSES ({:condition c}), each marked :ghost? when it reads G."
  [g clauses]
  (when clauses
    (mapv #(if (seq (reads-ghost g (:condition %))) (assoc % :ghost? true) %) clauses)))

(defn- nested-ghost!
  "Ghost code within STMT, a statement whose kind does not take it: an
   error."
  [ctx g stmt]
  (let [found (atom nil)]
    (letfn [(walk [x]
              (cond
                @found nil
                (map? x) (cond
                           (and (= :let (:type x)) (:ghost? x)) (reset! found x)
                           (and (= :assign (:type x)) (string? (:target x)) (g (:target x))) (reset! found x)
                           :else (run! walk (vals x)))
                (sequential? x) (run! walk x)
                :else nil))]
      (walk (dissoc stmt :type)))
    (when-let [x @found]
      (error! ctx x (str "ghost code cannot be in a `" (name (:type stmt))
                         "`: only in a routine's body, a block, an `if` or a loop")))))

(defn- mark-stmt
  "[STMT marked, the ghost variables in scope after it], STMT read with G
   the ghost variables in scope before it. CTX: :lemma? (name arity), and
   :errors, an atom the errors go in when they are wanted."
  [ctx g stmt]
  (case (:type stmt)
    :let (cond
           (:ghost? stmt) [stmt (conj g (:name stmt))]
           (synthetic? stmt) [stmt g]
           :else (do (real-reading! ctx g stmt) [stmt (disj g (:name stmt))]))
    :assign (if (and (string? (:target stmt)) (g (:target stmt)))
              [(assoc stmt :ghost? true) g]
              (do (when-not (synthetic? stmt) (real-reading! ctx g stmt)) [stmt g]))
    :call (let [lemma? (and (nil? (:target stmt)) ((:lemma? ctx) (:method stmt) (count (:args stmt))))
                names (seq (reads-ghost g stmt))]
            (when (and names (not lemma?) (:check? ctx))
              (error! ctx stmt (str (name-list names) (if (next names) " are ghost variables" " is a ghost variable")
                                    ": only a lemma may be called with "
                                    (if (next names) "them" "it")
                                    ", as a run never runs ghost code")))
            [(cond-> stmt (or lemma? names) (assoc :ghost? true)) g])
    :assert (let [as (mark-clauses g (:assertions stmt))]
              [(cond-> (assoc stmt :assertions as)
                 (and (seq as) (every? :ghost? as)) (assoc :ghost? true))
               g])
    :if (let [conds (cons (:condition stmt) (map :condition (:elseif stmt)))
              names (seq (sort (distinct (mapcat #(reads-ghost g %) conds))))
              then (mark-block ctx g (:then stmt))
              elseifs (when (:elseif stmt)
                        (mapv #(update % :then (fn [b] (mark-block ctx g b))) (:elseif stmt)))
              else (when (:else stmt) (mark-block ctx g (:else stmt)))
              branches (concat [then] (map :then elseifs) (when else [else]))
              all (apply concat branches)]
          (when names (under-ghost-condition! ctx all names))
          [(cond-> (assoc stmt :then then :elseif elseifs :else else)
             (or names (all-ghost? all)) (assoc :ghost? true))
           g])
    :loop (let [[init g1] (reduce (fn [[out g] s] (let [[s g] (mark-stmt ctx g s)] [(conj out s) g]))
                                  [[] g] (:init stmt))
                body (mark-block ctx g1 (:body stmt))
                ;; what decides how often it runs: its condition, and what an
                ;; `across` goes over
                names (seq (sort (distinct (concat (reads-ghost g1 (:until stmt))
                                                   (mapcat #(reads-ghost g %) (filter synthetic? (:init stmt)))))))
                own (concat (remove synthetic? init) body)]
            (when names (under-ghost-condition! ctx own names))
            [(cond-> (assoc stmt :init init :body body
                            :invariant (mark-clauses g1 (:invariant stmt)))
               (and (:variant stmt) (seq (reads-ghost g1 (:variant stmt)))) (assoc :ghost-variant? true)
               (or names (all-ghost? own)) (assoc :ghost? true))
             g])
    :scoped-block [(cond-> (update stmt :body #(mark-block ctx g %))
                     (:rescue stmt) (update :rescue #(mark-block ctx g %)))
                   g]
    ;; any other: not ghost, and holds none
    (do (real-reading! ctx g stmt)
        (nested-ghost! ctx g stmt)
        [stmt g])))

(defn mark-block
  "STMTS, each marked, read with G the ghost variables in scope: a block's
   own do not outlive it."
  [ctx g stmts]
  (when stmts
    (first (reduce (fn [[out g] s] (let [[s g] (mark-stmt ctx g s)] [(conj out s) g]))
                   [[] g] stmts))))

(defn mark
  "BODY, a routine's statements, marked. LEMMA? says whether a call of a
   name with an arity is of a lemma."
  ([body] (mark body (constantly false)))
  ([body lemma?] (mark-block {:lemma? lemma?} #{} body)))

(defn check-errors
  "Where BODY, a routine's statements, would let ghost values reach the
   program: [{:node n :message m}], in order. LEMMA? as for mark."
  [body lemma?]
  (let [errors (atom [])]
    (mark-block {:lemma? lemma? :errors errors :check? true} #{} body)
    @errors))

(def ^:private outside-a-routine
  "a ghost variable belongs in a routine: a program's own code is never proved")

(defn top-level-errors
  "Ghost variables declared outside any routine's body, in STMTS: a
   program's own statements, a REPL input or an anonymous function's body:
   [{:node n :message m}], with MESSAGE."
  ([stmts] (top-level-errors stmts outside-a-routine))
  ([stmts message]
   (let [found (atom [])]
     (letfn [(walk [x]
               (cond
                 (map? x) (if (and (= :let (:type x)) (:ghost? x))
                            (swap! found conj {:node x :message message})
                            (run! walk (vals x)))
                 (sequential? x) (run! walk x)
                 :else nil))]
       (walk stmts))
     @found)))

(defn strip
  "STMTS, marked (mark), without their ghost code: what a run runs."
  [stmts]
  (when stmts
    (into []
          (comp (remove :ghost?)
                (map (fn [s]
                       (case (:type s)
                         :if (cond-> (update s :then strip)
                               (:elseif s) (update :elseif (fn [es] (mapv #(update % :then strip) es)))
                               (:else s) (update :else strip))
                         :loop (cond-> (-> s (update :init strip) (update :body strip)
                                           (update :invariant #(when % (vec (remove :ghost? %)))))
                                 (:ghost-variant? s) (assoc :variant nil))
                         :assert (update s :assertions #(vec (remove :ghost? %)))
                         :scoped-block (cond-> (update s :body strip)
                                         (:rescue s) (update :rescue strip))
                         s))))
          stmts)))

(defn declares-ghost?
  "Whether X, at any depth, declares a ghost variable."
  [x]
  (cond
    (map? x) (or (and (= :let (:type x)) (:ghost? x))
                 (boolean (some declares-ghost? (vals x))))
    (sequential? x) (boolean (some declares-ghost? x))
    :else false))

(defn runnable
  "ROUTINE (a method, constructor or function node) as a run runs it: its
   body and rescue without their ghost code. Without ghost variables there
   is none a run strips, and ROUTINE is returned as it is: some of a run's
   tables are of nodes, by identity."
  [routine]
  (if (declares-ghost? [(:body routine) (:rescue routine)])
    (cond-> routine
      (seq (:body routine)) (update :body (comp strip mark))
      (seq (:rescue routine)) (update :rescue (comp strip mark)))
    routine))
