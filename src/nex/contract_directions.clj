(ns nex.contract-directions
  "Which way a changed contract goes, asked of Z3, for `nex contracts`
   (docs/proposals/verified-repair.md, Which way a contract changed).

   nex.contract-changes knows it only where clauses are all added or all
   taken away. Here the clauses are put to the verifier as routines of the
   changed program that nobody wrote: one that requires all of the old
   clauses and asserts the new ones is proved exactly when the old imply the
   new, and one the other way round. Where one is not proved, a run with the
   values Z3 found gives an example: a call that was allowed and is not now.
   The run is of the check, so of the clauses and what they call, and of
   nothing else in the program.

   What a clause reads is made a parameter: the routine's own, `result`, the
   fields of its object, and what each `old e` was. So the checks are free
   functions, which can be run. A clause that calls a feature of its object
   is checked in a method of its class, which is proved but not run.
   Each parameter may be anything of its type, more than a real call or
   object may give, so what is proved holds, and what is not says little.

   Nothing is said when what a clause reads is itself changed, as the body
   of a function it calls: its text means another thing in each program. Nor
   when the two intern or import other files, for the same reason."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [nex.ast-walk :as ast-walk]
            [nex.confirm :as confirm]
            [nex.contract-changes :as changes]
            [nex.contracts :as contracts]
            [nex.eval :as nex-eval]
            [nex.fmt :as fmt]
            [nex.parser :as parser]
            [nex.refinements :as refs]
            [nex.verify :as verify]
            [nex.z3 :as z3]))

;; ---------------------------------------------------------------------------
;; What changed its meaning

(defn- changed-names
  "The names of what is not the same in the programs OLD and NEW, as units
   (nex.contract-changes/program)."
  [old new]
  (let [params-apart (fn [{:keys [params] :as r}]
                       (changes/plain [params (select-keys r [:return-type :generic-params :require :ensure :body
                                                              :rescue :variant :declaration-only?])]))
        differ (fn [f olds news] (map :name (concat (remove (comp (set (map f news)) f) olds)
                                                    (remove (comp (set (map f olds)) f) news))))]
    (set (concat
          (differ (juxt :owner :name :kind params-apart) (:routines old) (:routines new))
          (differ (juxt :owner :name #(changes/plain (select-keys % [:field-type :value :once? :constant?])))
                  (:fields old) (:fields new))
          (differ (juxt :name changes/plain) (:aliases old) (:aliases new))
          (differ (juxt :name #(changes/plain (select-keys % [:parents :generic-params :deferred? :invariant])))
                  (:classes old) (:classes new))))))

;; ---------------------------------------------------------------------------
;; From clauses to a check

(defn- type-of
  "The type of E, an expression an `old` is of, where it is plain to see:
   NAMES is {name type}, and QUERIES that of the features of its class."
  [names queries {:keys [type target method args name operator left] :as e}]
  (case type
    :integer "Integer"
    :boolean "Boolean"
    :string "String"
    :identifier (or (names name) (queries name))
    :unary (if (= "not" operator) "Boolean" (type-of names queries (:expr e)))
    :binary (if (#{"<" "<=" ">" ">=" "=" "/=" "and" "or" "implies"} operator)
              "Boolean"
              (type-of names queries left))
    :call (cond
            (and (empty? args) (= "length" method) (some? target)) "Integer"
            (and (empty? args) (or (nil? target) (= :this (:type target)))) (or (names method) (queries method))
            ;; an element of an array
            (and (= "get" method) (= 1 (count args)))
            (let [t (if (string? target) (names target) (type-of names queries target))]
              (when (and (map? t) (= "Array" (:base-type t))) (first (:type-args t)))))
    nil))

(defn- without-old
  "CLAUSES with a name for each `old e`: [clauses {name e}]."
  [clauses]
  (let [olds (atom {})
        name-of (fn [e] (let [k (changes/plain e)]
                          (or (first (get @olds k))
                              (let [n (str "nex_old_" (inc (count @olds)))]
                                (swap! olds assoc k [n e])
                                n))))
        clauses (walk/prewalk #(if (and (map? %) (= :old (:type %)))
                                 {:type :identifier :name (name-of (:expr %))}
                                 %)
                              (vec clauses))]
    [clauses (into {} (vals @olds))]))

(defn- free-names
  "The names CLAUSES read that they do not bind: of variables, fields and what
   is called on nothing."
  [clauses]
  (let [bound (changes/bound-names clauses)]
    (set (remove (fn [n] (or (nil? n) (bound n)))
                 (mapcat (fn [n]
                           [(when (string? (:target n)) (:target n))
                            (case (:type n)
                              :identifier (:name n)
                              :call (when (nil? (:target n)) (:method n))
                              nil)])
                         (ast-walk/maps clauses))))))

(def ^:private values-types #{"Integer" "Boolean" "String" "Real" "Char"})

(defn- plain-type?
  "Whether a check can be run with a T: a value, or an array of them."
  [t]
  (boolean (or (values-types t)
               (and (map? t) (= "Array" (:base-type t)) (values-types (first (:type-args t)))))))

(defn- only-lengths
  "CLAUSES, a vector of vectors of them, where an array of objects, which nex
   verify does not follow, is one of TYPES ({name type}) and only its length
   is read: with a name for that length. [clauses {name of-the-array}]."
  [clauses types]
  (let [bound (changes/bound-names clauses)
        array? (fn [n] (let [t (types n)]
                         (and (map? t) (= "Array" (:base-type t)) (not (plain-type? t)) (not (bound n)))))
        named (fn [target] (cond (string? target) target
                                 (= :identifier (:type target)) (:name target)
                                 (and (= :call (:type target)) (nil? (:target target)) (empty? (:args target))) (:method target)))
        length-of (fn [x] (when (and (map? x) (= :call (:type x)) (= "length" (:method x)) (empty? (:args x)))
                            (let [n (named (:target x))] (when (and n (array? n)) n))))
        shorten (fn [names] (walk/prewalk #(if-let [n (length-of %)]
                                             (if (names n) {:type :identifier :name (str "nex_length_" n)} %)
                                             %)
                                          clauses))
        all (set (keep length-of (ast-walk/maps clauses)))
        still-read (free-names (shorten all))
        names (set (remove still-read all))]
    [(shorten names) (into {} (for [n names] [(str "nex_length_" n) n]))]))

(defn- in-place-of-names
  "The conditions of CLAUSES, reading NAMES ({old new}) under their new name."
  [clauses names]
  (contracts/rename-params clauses (map (fn [n] {:name n}) (keys names)) (map (fn [n] {:name n}) (vals names))))

(defn- function-text
  "The check NAME, as Nex text: with PARAMS, [[name type] ...], it requires
   ASSUMED and asserts SHOWN."
  [word name generics params assumed shown]
  (let [clause (fn [prefix i c] (str "  " prefix i ": " (fmt/format-expression (:condition c)) "\n"))]
    (str word name
         (when (seq generics)
           (str "[" (str/join ", " (map #(str (:name %) (when (:constraint %) (str " -> " (:constraint %)))) generics)) "]"))
         "(" (str/join ", " (for [[n t] params] (str n ": " (fmt/format-type t)))) ")\n"
         (when (seq assumed) (str "require\n" (apply str (map-indexed (partial clause "given") assumed))))
         "do\n"
         (apply str (map-indexed (fn [i c] (str "  assert" (clause "shown" i c))) shown))
         "end\n")))

(defn- checks
  "What to ask of CHANGE, whose :ask it is, in the program NEW, CHANGED being
   the names that mean something else in the two: {:forward c :back c}, for
   whether the old clauses imply the new and the other way round, or nil. C is
   true, when there is nothing to show, or {:name n :text t :owner o :shows
   [[name shown] ...] :call? b :example? b}: OWNER the class whose method it
   has to be, if any."
  [{:keys [word old new gone added]} {:keys [routines fields classes] :as program} changed id]
  (let [invariant? (= :invariant word)
        class-name (if invariant? (:name new) (:owner new))
        class-def (first (filter #(= class-name (:name %)) classes))
        params (when-not invariant? (:params new))
        param-names (set (map :name params))
        to-new (fn [clauses] (if invariant? clauses (contracts/rename-params clauses (:params old) params)))
        ensure? (= :ensure word)
        requires (fn [r] (:require r))
        same-requires? (= (changes/plain (map :condition (to-new (requires old))))
                          (changes/plain (map :condition (requires new))))
        ;; it holds of what a call is given, and an `ensure` is read when the
        ;; call is over: only what nothing can have changed still says it
        lasting? (fn [c] (every? (fn [n] (some #(and (= n (:name %)) (values-types (:type %)))
                                               params))
                                 (free-names [c])))
        ;; (one that redefines another is also called where that one's holds,
        ;; and a body may give a parameter another value)
        assigned? (fn [r] (some #(and (= :assign (:type %)) (some (fn [p] (= (:target %) (:name p))) (:params r)))
                                (ast-walk/maps (:body r))))
        kept-requires (when (and ensure? same-requires? (not (:heir? new)) (not (assigned? old)) (not (assigned? new))) (filter lasting? (requires new)))
        whole-require? (or (not ensure?)
                           (and same-requires? (= (count kept-requires) (count (requires new)))))
        ;; the object's invariant, as far as both programs have it
        ;; (a constructor is given no object yet)
        invariants (when (and class-def (not= :constructor (:kind new)) (not invariant?))
                     (let [old-inv (set (map (comp changes/plain :condition) (::old-invariant new)))]
                       (filter #(old-inv (changes/plain (:condition %))) (:invariant class-def))))
        [[olds news gone added kept-requires invariants] old-values]
        (without-old [(vec (to-new (word old))) (vec (word new)) (vec (to-new gone)) (vec added)
                      (vec kept-requires) (vec invariants)])
        field-types (into {} (for [f fields
                                   :when (and (= class-name (:owner f)) (:field-type f)
                                              (not (:constant? f)) (not (:once? f)) (nil? (:value f)))]
                               [(:name f) (:field-type f)]))
        field-types (apply dissoc field-types param-names)
        queries (into {} (for [r routines :when (and (= class-name (:owner r)) (empty? (:params r)) (:return-type r))]
                           [(:name r) (:return-type r)]))
        param-types (into {} (map (juxt :name :type)) params)
        ;; what each `old e` was is read where its names are
        old-types (into {} (for [[n e] old-values] [n (type-of (merge field-types param-types) queries e)]))
        functions (set (keep #(when (#{:function :lemma} (:kind %)) (:name %)) routines))
        [[olds news gone added kept-requires invariants] lengths]
        (only-lengths [olds news gone added kept-requires invariants]
                      (cond-> (merge field-types param-types) (:return-type new) (assoc "result" (:return-type new))))
        clauses (concat olds news invariants)
        read (free-names clauses)
        known (set/union param-names (set (keys field-types)) (set (keys old-types)) (set (keys lengths)) #{"result"})
        this? (some #(= :this (:type %)) (ast-walk/maps clauses))
        members (set (concat (map :name (filter #(= class-name (:owner %)) routines))
                             (map :name (filter #(= class-name (:owner %)) fields))))
        loose (remove known read)
        ;; whether the clauses can be read outside the class
        free? (or (nil? class-name)
                  (and (not this?) class-def
                       (not-any? members loose)
                       (or (empty? (:parents class-def)) (every? functions loose))))
        reads (changes/names-read (concat (word old) (word new)) #{})
        signature (fn [r] (changes/plain [(map :type (:params r)) (:return-type r) (:generic-params r)]))]
    (when (and (or invariant? (= (signature old) (signature new)))
               ;; its clauses are what is compared: they cannot rest on it
               (not (contains? reads (:name new)))
               (every? some? (vals old-types))
               (or class-def (nil? class-name)))
      (let [result-name "nex_result"
            renames {"result" result-name}
            fix #(in-place-of-names % renames)
            ;; one no clause reads has no part in it: it is left out where a run
            ;; could not be given it
            parameters (vec (concat (for [p params :when (or (read (:name p)) (plain-type? (:type p)))] [(:name p) (:type p)])
                                    (for [n (sort (keys lengths))] [n "Integer"])
                                    (when free? (for [[n t] (sort-by key field-types) :when (read n)] [n t]))
                                    (when (and ensure? (:return-type new) (read "result")) [[result-name (:return-type new)]])
                                    (for [[n t] (sort-by key old-types) :when (read n)] [n t])))
            ;; the type parameters, of the routine or its class, that these name
            named (set (mapcat (comp changes/type-names second) parameters))
            generics (filter #(named (:name %)) (if class-name (:generic-params class-def) (:generic-params new)))
            ;; what the clauses mean, and what a parameter may be, rest on
            reached (set (keys (changes/rests-on program [["" (into reads (mapcat (comp changes/type-names second)) parameters)]])))
            check (fn [suffix assumed shown]
                    (if (empty? shown)
                      true
                      (let [name (str "nex_direction_" id suffix)
                            assumed (fix (concat (for [n (sort (keys lengths))]
                                                   {:condition {:type :binary :operator ">=" :exact true
                                                                :left {:type :identifier :name n}
                                                                :right {:type :integer :value 0 :value-str "0"}}})
                                                 kept-requires (when free? invariants) assumed))]
                        {:name name
                         :owner (when-not free? class-name)
                         :params parameters
                         :olds old-values
                         :lengths lengths
                         :fields (when free? (set (filter read (keys field-types))))
                         :example? (and free? whole-require? (not (:heir? new)))
                         :text (function-text (if free? "function " "  ") name (when free? generics)
                                              parameters assumed (fix shown))})))]
        (when (empty? (set/intersection changed (disj reached (:name new))))
          {:forward (check "f" olds added)
           :back (check "b" news gone)})))))

;; ---------------------------------------------------------------------------
;; Asking

(defn- with-checks
  "The AST of TEXT, a program's, with CHECKS in it, and of each class's
   invariant only the clauses KEEP-INVARIANT? says both programs have."
  [text checks keep-invariant?]
  (let [functions (remove :owner checks)
        methods (group-by :owner (filter :owner checks))
        ast (parser/ast (str text "\n" (apply str (map :text functions))))
        ;; on lines of their own, so that no two places are the same
        below (apply str (repeat (+ 10 (count (str/split-lines text)) (* 20 (count checks))) "\n"))
        sections (into {} (for [[owner cs] methods]
                            [owner (->> (parser/ast (str below "class Nex_directions\nfeature\n" (apply str (map :text cs)) "end\n"))
                                        :classes (filter #(= "Nex_directions" (:name %))) first
                                        :body (filter #(= :feature-section (:type %))))]))]
    (update ast :classes
            (fn [cs] (mapv (fn [c]
                             (cond-> c
                               (seq (:invariant c)) (update :invariant (fn [is] (vec (filter #(keep-invariant? (:name c) %) is))))
                               (sections (:name c)) (update :body #(vec (concat % (sections (:name c)))))))
                           cs)))))

(defn- arguments
  "The arguments of CALL, the text of a run of a check, as text; nil when it
   needs more than the call to say."
  [call]
  (let [statements (:statements (parser/ast call))]
    (when (= 1 (count statements))
      (mapv #(refs/written-names (fmt/format-expression %)) (:args (first statements))))))

(defn- simpler
  "MODEL, the values Z3 found (nex.prove/query), with each Integer in it made
   as small as it can be while BREAKS?, asked of a model, stays true: Z3 has
   no taste."
  [model breaks?]
  (let [tries (atom 60)
        ok? (fn [m] (and (<= 0 (swap! tries dec)) (breaks? m)))]
    (reduce (fn [m k]
              (let [v (get m k)]
                (if-not (integer? v)
                  m
                  (loop [m m]
                    (let [v (get m k)
                          smaller (distinct (remove #(>= (abs (bigint %)) (abs (bigint v))) [0 1 -1 (quot v 2)]))
                          better (first (filter ok? (map #(assoc m k %) smaller)))]
                      (if better (recur better) m))))))
            model (sort (keys model)))))

(defn- broken-by
  "The run that broke one of OBLIGATIONS of the check NAME, with values as
   simple as it can be, as the text of the call; nil when none did."
  [runner name obligations]
  (when-let [o (first (filter #(= :failed (:result %)) obligations))]
    (let [run #(confirm/run-function runner name %)
          model (simpler (:model (:reason o)) #(confirm/breaks? o (run %)))]
      (:text (run model)))))

(defn- answers
  "{name {:proved? b :values {parameter text}}} for CHECKS, asked together in
   the program TEXT, the file at PATH: VALUES those a run broke it with.
   Throws when the program with them does not type-check."
  [text path checks keep-invariant? z3-path]
  (let [ast (with-checks text checks keep-invariant?)
        prepared (nex-eval/prepare-file path {:call-sites? true :ast ast})
        names (set (map :name checks))
        keys (for [r (:routines prepared) :when (names (:name r))] (verify/routine-key r))
        runner (confirm/runner prepared (:routines prepared))
        found (verify/prove-only prepared keys z3-path runner)
        by-name (into {} (map (fn [[k v]] [(nth k 2) v])) found)]
    (into {} (for [{:keys [name params]} checks
                   :let [{:keys [shown? gaps obligations]} (get by-name name)
                         ;; clauses that can never hold imply any other
                         proved? (and shown? (empty? (disj gaps :never-called :never-ends)))
                         args (some-> (broken-by runner name obligations) arguments)]]
               [name {:proved? (boolean proved?)
                      :values (when args (zipmap (map first params) args))}]))))

(defn- ask
  "answers, for each on its own when they cannot be asked together: one may
   be of a kind that does not type-check outside its routine."
  [text path checks keep-invariant? z3-path]
  (let [quietly (fn [cs] (try (binding [*out* (java.io.StringWriter.)]
                                (answers text path cs keep-invariant? z3-path))
                              (catch Throwable _ nil)))]
    (or (quietly checks)
        (when (next checks) (apply merge (map #(quietly [%]) checks)))
        {})))

;; ---------------------------------------------------------------------------
;; What is said

(defn- example-text
  "The values VALUES of CHECK, as a call of the routine that CHANGE is of, or
   as an object."
  [{:keys [word new]} {:keys [params olds fields lengths]} values]
  (let [routine-args (map #(get values (:name %) "...") (:params new))
        others (concat (for [[n _] params :when (contains? fields n)] (str n " is " (values n)))
                       (for [[n array] (sort-by key lengths) :when (values n)]
                         (str array ".length is " (values n)))
                       (for [[n e] (sort-by key olds) :when (values n)]
                         (str "old " (refs/written-names (fmt/format-expression e)) " is " (values n))))
        result (get values "nex_result")
        call (when-not (= :invariant word) (str (:name new) "(" (str/join ", " routine-args) ")"))]
    (str call
         (when result (str " = " result))
         (when (seq others) (str (if call " where " "") (str/join " and " others))))))

(def ^:private example-titles
  {[:require :forward] "a call this no longer allows: "
   [:require :back] "a call this now allows: "
   [:ensure :forward] "no longer allowed: "
   [:ensure :back] "now allowed: "
   [:invariant :forward] "an object this no longer allows: one where "
   [:invariant :back] "an object this now allows: one where "})

(def ^:private directions
  "What it is when: both imply each other, only the old clauses imply the new,
   only the new the old, and neither."
  {:require [:same :accepts-more :accepts-less :accepts-other]
   :ensure [:same :promises-less :promises-more :promises-other]
   :invariant [:same :invariant-less :invariant-more :invariant-other]})

(defn- directed
  "CHANGE with its direction as FORWARD and BACK, each {:check c :proved? b
   :values m}, show it."
  [{:keys [ask direction] :as change} forward back]
  (let [[same less-asked more-asked other] (directions (:word ask))
        ;; the side that hurts callers has to be shown broken by a real
        ;; call, not only not proved, before it is said that some are hurt
        broken (if (= :require (:word ask)) forward back)
        found (cond
                (and (:proved? forward) (:proved? back)) same
                (:proved? forward) less-asked
                (:proved? back) more-asked
                (and (:values broken) (get-in broken [:check :example?])) other
                :else direction)
        ;; the one that says why it matters
        [side shown] (case found
                       (:accepts-less :accepts-other :invariant-more :promises-more) [:forward forward]
                       (:accepts-more :promises-less :promises-other :invariant-less :invariant-other) [:back back]
                       nil)
        example (when (and (:values shown) (get-in shown [:check :example?]))
                  (example-text ask (:check shown) (:values shown)))]
    (cond-> (assoc change :direction found :text (changes/direction-text found))
      example (assoc :example (str (example-titles [(:word ask) side]) example)))))

(defn with-directions
  "CHANGES from OLD to NEW (nex.contract-changes/read-files), those of
   clauses with the direction Z3 shows, and an :example of who it is for
   where there is one. Without Z3, or where it cannot tell, they are left as
   they are."
  [changes old new]
  (let [z3-path (:path (z3/find-z3))
        old-program (changes/program (:ast old))
        program (changes/program (:ast new))
        from-elsewhere (fn [p] (set (map #(dissoc % :line) (concat (:interns p) (:imports p)))))]
    (if-not (and z3-path (some :ask changes) (= (from-elsewhere old-program) (from-elsewhere program)))
      changes
      (let [changed (changed-names old-program program)
            invariant-of (into {} (map (juxt :name :invariant)) (:classes old-program))
            keep-invariant? (let [olds (into {} (for [[c is] invariant-of] [c (set (map (comp changes/plain :condition) is))]))]
                              (fn [c clause] (contains? (get olds c #{}) (changes/plain (:condition clause)))))
            asked (vec (map-indexed
                        (fn [i {:keys [ask] :as change}]
                          [change (when ask
                                    (checks (update ask :new assoc ::old-invariant (get invariant-of (:owner (:new ask))))
                                            program changed i))])
                        changes))
            to-ask (for [[_ {:keys [forward back]}] asked, c [forward back] :when (map? c)] c)
            answer (if (seq to-ask) (ask (:text new) (:path new) to-ask keep-invariant? z3-path) {})
            told (fn [c] (if (true? c) {:proved? true} (assoc (get answer (:name c)) :check c)))]
        (mapv (fn [[change {:keys [forward back] :as cs}]]
                (if cs (directed change (told forward) (told back)) change))
              asked)))))

(defn compare-files
  "nex.contract-changes/changes between two files (read-files), with their
   directions."
  [old-path new-path old-name new-name beside]
  (let [[old new] (changes/read-files old-path new-path old-name new-name beside)]
    (with-directions (changes/changes old new) old new)))
