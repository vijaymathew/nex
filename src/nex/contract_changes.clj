(ns nex.contract-changes
  "`nex contracts BASELINE CANDIDATE`: what a changed program asks of a
   person who approved the program before it
   (docs/proposals/verified-repair.md, Contract-change rules).

   The two files are compared as syntax trees; neither is type-checked, run
   or proved. Each file is read as its *units*: its routines, each with its
   class, its classes, its `declare type`s, its top-level statements and what
   it interns. Units are matched by name, and each difference is one of
   three levels:

     :locked    part of what callers rely on: the contract or signature of
                a public routine, a class's parents, and all that a locked
                contract's meaning rests on
     :proposed  to be approved: a class invariant, a private routine's
                contract, a new public routine, a new way to fail
     :free      nothing a caller can tell by a contract: a body

   A clause can keep its text and change its meaning, when a function it
   calls is changed. So the names each contract of the baseline reads are
   followed (rests-on) into the bodies and contracts of what they name, and
   so on. That is by name only, as nex.check.model/effects does it: a call
   `b.size` reaches every `size` of the file. It may lock too much, never
   too little.

   A direction is given here only where the clauses themselves show it: with
   clauses only added, a `require` accepts no more than it did. Anything
   else is :not-known, and is to be read as one that affects callers, until
   nex.contract-directions asks Z3. A change it can ask about has :ask, what
   is compared: {:word w :old unit :new unit :gone clauses :added clauses}."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [nex.argument-changes :as arguments]
            [nex.ast-walk :as ast-walk]
            [nex.check.model :as model]
            [nex.compiler.jvm.file :as jvm-file]
            [nex.contracts :as contracts]
            [nex.fmt :as fmt]
            [nex.ghost :as ghost]
            [nex.parser :as parser]
            [nex.refinements :as refs]))

;; ---------------------------------------------------------------------------
;; Trees to compare

(defn- generated-check?
  "Whether STMT is the check of a refinement the walker puts in a body: no
   part of what was written there."
  [stmt]
  (and (map? stmt)
       (case (:type stmt)
         :scoped-block (str/ends-with? (str (:name (first (:body stmt)))) "$where")
         ;; of one that may be nil
         :if (and (= 1 (count (:then stmt))) (nil? (:else stmt)) (generated-check? (first (:then stmt))))
         false)))

(defn plain
  "NODE as it is compared: with no positions, no generated checks, and a
   literal as its value, however it was spelled."
  [node]
  (walk/postwalk
   (fn [x]
     (cond
       (map? x) (cond-> (dissoc x :value-str :refinement-checks-injected? :ghost? :line :column)
                  (and (contains? x :value) (string? (:source x))) (dissoc :source))
       (and (vector? x) (some generated-check? x)) (vec (remove generated-check? x))
       :else x))
   (fmt/without-positions node)))

(defn- renamed
  "NODE of a routine with PARAMS, plain, with each parameter named by its
   place, so that renaming one is no change. The names are ones no program
   has, so none is taken for a field's."
  [params node]
  (:condition (first (contracts/rename-params [{:condition (plain node)}]
                                              params
                                              (map-indexed (fn [i _] {:name (str "%" i)}) params)))))

(defn- meaning
  "BODY, a routine's, without what gives a call of it no meaning: ghost code,
   and the invariants and variants of its loops. LEMMAS, the lemmas' names."
  [lemmas body]
  (walk/postwalk
   (fn [x]
     (cond
       (and (map? x) (= :loop (:type x))) (dissoc x :invariant :variant)
       (vector? x) (vec (remove #(and (map? %) (:ghost? %)) x))
       :else x))
   (ghost/mark (vec body) (fn [name & _] (contains? lemmas name)))))

;; ---------------------------------------------------------------------------
;; Units

(defn- body-sections [class-def k]
  (filter #(= k (:type %)) (:body class-def)))

(defn- class-units
  "The units of CLASS-DEF, or of an `extend` of the class named OWNER."
  [class-def owner]
  (concat
   (for [s (body-sections class-def :constructors) c (:constructors s)]
     (assoc c :unit :routine :kind :constructor :owner owner :public? true))
   (for [s (body-sections class-def :feature-section)
         m (:members s)
         :let [public? (not= :private (-> s :visibility :type))]]
     (if (= :field (:type m))
       (assoc m :unit :field :owner owner :public? public?)
       (assoc m :unit :routine :kind :method :owner owner :public? public?
              :heir? (boolean (seq (:parents class-def))))))))

(defn program
  "AST, a file's own, as its units."
  [ast]
  (let [classes (remove #(model/synthetic-class? (:name %)) (:classes ast))
        functions (remove #(str/starts-with? (:name %) "__") (:functions ast))
        members (concat (mapcat #(class-units % (:name %)) classes)
                        (mapcat #(class-units % (:target %)) (:extensions ast)))]
    {:classes classes
     :routines (concat
                (for [f functions
                      ;; the contract is its class's method's
                      :let [m (-> f :class-def :body first :members first)]]
                  (merge m (select-keys f [:name :params :return-type :generic-params :dbg/line])
                         {:unit :routine :kind (if (:lemma? f) :lemma :function) :public? true}))
                (filter #(= :routine (:unit %)) members))
     :fields (filter #(= :field (:unit %)) members)
     :aliases (:type-aliases ast)
     :lemmas (set (map :name (filter :lemma? functions)))
     :interns (map #(assoc (select-keys % [:class-name :path :alias :names :type]) :line (:dbg/line %))
                   (remove :implied (:interns ast)))
     :imports (map #(select-keys % [:qualified-name :source :type]) (:imports ast))
     :statements (:statements ast)}))

(defn- unit-key [{:keys [kind owner name params]}]
  [kind owner name (count params)])

(defn pairs
  "[[old new] ...] of the routines OLDS and NEWS: by class, name and number of
   parameters, then those left by class and name, when only one is left of
   each. One with no match has nil for the other."
  [olds news]
  (let [index #(into {} (map (juxt %2 identity)) %1)
        by-new (index news unit-key)
        exact (for [o olds :let [n (get by-new (unit-key o))] :when n] [o n])
        old-left (remove (set (map (comp unit-key first) exact)) (map unit-key olds))
        new-left (remove (set (map (comp unit-key second) exact)) (map unit-key news))
        by-name #(group-by (fn [k] (vec (take 3 k))) %)
        olds-by (by-name old-left)
        news-by (by-name new-left)
        by-old (index olds unit-key)
        near (for [[k [o & more]] olds-by
                   :let [[n & more-n] (get news-by k)]
                   :when (and n (empty? more) (empty? more-n))]
               [o n])]
    (concat exact
            (for [[o n] near] [(by-old o) (by-new n)])
            (for [o (remove (set (map first near)) old-left)] [(by-old o) nil])
            (for [n (remove (set (map second near)) new-left)] [nil (by-new n)]))))

(defn- line-of [node]
  (or (:dbg/line node)
      (some :dbg/line (ast-walk/maps node))))

(defn- title [{:keys [kind owner name]}]
  (case kind
    :method (str name " (" owner ")")
    :constructor (str name " (constructor of " owner ")")
    :lemma (str name " (lemma)")
    name))

(defn- unit-id [{:keys [owner name]}] (if owner (str owner "." name) name))

;; ---------------------------------------------------------------------------
;; What a contract rests on

(defn type-names [t]
  (cond
    (string? t) [t]
    (map? t) (mapcat type-names (vals t))
    (sequential? t) (mapcat type-names t)
    :else nil))

(defn bound-names
  "The names X declares: variables, and the parameters of a `fn`."
  [x]
  (set (mapcat (fn [n]
                 (case (:type n)
                   (:let :quantifier :attached-test :convert) [(:name n) (:var-name n)]
                   :anonymous-function (map :name (:params n))
                   nil))
               (ast-walk/maps x))))

(defn names-read
  "The names X reads that something of the file may have: of a feature or
   function called, a field, a constant, a class created, a type. Not one of
   BOUND, but where it is called with parentheses or on something."
  [x bound]
  (set (mapcat (fn [n]
                 (concat
                  (when (string? (:target n)) (when-not (bound (:target n)) [(:target n)]))
                  (case (:type n)
                    :identifier (when-not (bound (:name n)) [(:name n)])
                    :call (when (and (:method n) (or (:target n) (:has-parens n) (not (bound (:method n)))))
                            [(:method n)])
                    :create [(:class-name n) (:constructor n)]
                    nil)
                  (type-names (:var-type n))
                  (type-names (:target-type n))))
               (ast-walk/maps x))))

(defn signature-types [{:keys [params return-type]}]
  (set (concat (mapcat (comp type-names :type) params) (type-names return-type))))

(defn- contract-reads [{:keys [params require ensure] :as r}]
  (set/union (names-read [require ensure] (into (bound-names [require ensure]) (map :name params)))
             (signature-types r)))

(defn- unit-reads
  "The names a unit reads: what the meaning of its name rests on in turn."
  [{:keys [unit params body rescue] :as u}]
  (case unit
    :routine (set/union (contract-reads u)
                        (names-read [body rescue] (into (bound-names [body rescue]) (map :name params))))
    :field (set/union (names-read (:value u) #{}) (set (type-names (:field-type u))))
    :alias (set/union (names-read (-> u :refinement :predicate) #{(-> u :refinement :binder)})
                      (set (type-names (:type-expr u))))))

(defn rests-on
  "{name reader} for each name ROOTS ([[reader names] ...]) rest on, READER
   being the first root that does: followed through every unit of PROGRAM of
   that name."
  [{:keys [routines fields aliases]} roots]
  (let [by-name (group-by :name (concat routines fields (map #(assoc % :unit :alias) aliases)))]
    (loop [found {} todo (vec (for [[reader names] roots n (sort (filter string? names))] [n reader]))]
      (if-let [[n reader] (first todo)]
        (if (contains? found n)
          (recur found (subvec todo 1))
          (recur (assoc found n reader)
                 (into (subvec todo 1)
                       (for [u (get by-name n) m (sort (filter string? (unit-reads u)))] [m reader]))))
        found))))

(defn- locked-names
  "{name reader}: what the contracts of PROGRAM's public routines rest on."
  [{:keys [routines] :as program}]
  (rests-on program (for [r routines :when (and (:public? r) (not= :lemma (:kind r)))]
                      [(str "the contract of `" (unit-id r) "`")
                       (contract-reads r)])))

(defn- proposed-names
  "{name reader}: what its class invariants and private contracts do."
  [{:keys [routines classes] :as program}]
  (rests-on program
            (concat (for [c classes :when (seq (:invariant c))]
                      [(str "the invariant of `" (:name c) "`")
                       (names-read (:invariant c) (bound-names (:invariant c)))])
                    (for [r routines :when (not (:public? r))]
                      [(str "the contract of `" (unit-id r) "`") (contract-reads r)]))))

;; ---------------------------------------------------------------------------
;; Differences

(defn- clause-text [{:keys [label condition]}]
  (let [text (refs/written-names (fmt/format-expression condition))]
    (if label (str label ": " text) text)))

(defn- without
  "XS less those whose F is one of KS, each of KS taking away one."
  [xs f ks]
  (first (reduce (fn [[out left] x]
                   (let [k (f x)]
                     (if (pos? (get left k 0)) [out (update left k dec)] [(conj out x) left])))
                 [[] (frequencies ks)] xs)))

(defn- clause-diff
  "The clauses of OLD not in NEW, and those of NEW not in OLD, {:gone :added},
   by their condition alone: neither their order nor a label matters.
   OLD-TREE and NEW-TREE give a condition as it is compared."
  [old old-tree new new-tree]
  (let [o (comp old-tree :condition) n (comp new-tree :condition)]
    {:gone (without old o (map n new))
     :added (without new n (map o old))}))

(defn- diff-lines [word {:keys [gone added]}]
  (concat (for [c gone] {:sign "-" :text (str word " " (clause-text c))})
          (for [c added] {:sign "+" :text (str word " " (clause-text c))})))

(defn- direction
  "Which way a change of clauses goes, as far as the clauses show it, for
   MORE, what more of them means, and LESS."
  [{:keys [gone added]} more less]
  (cond (empty? gone) more (empty? added) less :else :not-known))

(def direction-text
  {:same "means the same: it is written another way"
   :accepts-other "accepts other calls: some that were allowed are not now"
   :promises-other "promises something else: callers may rely on what is gone"
   :invariant-other "promises something else: nothing keeps what is gone true"
   :accepts-less "accepts less: callers must now meet it too"
   :accepts-more "accepts more: the body must handle what it excluded"
   :promises-more "promises more: each heir's redefinition must keep it too"
   :promises-less "promises less: callers may rely on what is gone"
   :invariant-more "promises more: each routine of the class, and of its heirs, must keep it"
   :invariant-less "promises less: nothing keeps what is gone true"
   :not-known "not known whether callers are worse off: read it as if they are"})

(defn- clause-change
  "The change, if any, between the clauses OLD and NEW called WORD."
  [change word diff more less [old new]]
  (when (or (seq (:gone diff)) (seq (:added diff)))
    (let [d (direction diff more less)]
      {:change change
       :direction d
       :lines (diff-lines word diff)
       :line (some line-of (map :condition (:added diff)))
       :ask (assoc diff :word (keyword word) :old old :new new)
       :text (direction-text d)})))

(defn- signature-text [{:keys [name params return-type generic-params declaration-only? kind]}]
  (str name
       (when (seq generic-params) (str " [" (str/join ", " (map :name generic-params)) "]"))
       "(" (str/join ", " (map #(str (:name %) ": " (fmt/format-type (:type %))) params)) ")"
       (when return-type (str ": " (fmt/format-type return-type)))
       (when (and declaration-only? (not= :lemma kind)) " deferred")))

(defn- signature [{:keys [params return-type generic-params declaration-only?]}]
  (plain [(map :type params) return-type generic-params (boolean declaration-only?)]))

(defn- raises
  "Each `raise` written in BODY, as [what it raises, the conditions it is
   under], each a tree."
  [body]
  (letfn [(walk [under x]
            (cond
              (sequential? x) (mapcat #(walk under %) x)
              (not (map? x)) nil
              (= :raise (:type x)) [[(:value x) under]]
              (= :if (:type x))
              (let [c (:condition x)]
                (concat (walk (conj under c) (:then x))
                        (walk (conj under [:not c]) (:elseif x))
                        (walk (into (conj under [:not c]) (map (fn [e] [:not (:condition e)]) (:elseif x)))
                              (:else x))))
              :else (let [under (if-let [c (and (not= :binary (:type x)) (:condition x))] (conj under c) under)]
                      (mapcat #(walk under %) (vals x)))))]
    (vec (walk [] body))))

(defn- raise-text [[value under]]
  (let [condition (fn [c] (if (vector? c)
                            (str "not (" (fmt/format-expression (second c)) ")")
                            (fmt/format-expression c)))]
    (refs/written-names
     (str "raise " (fmt/format-expression value)
          (when (seq under) (str ", where " (str/join " and " (map condition under))))))))

(defn- node-count [type x] (count (filter #(= type (:type %)) (ast-walk/maps x))))

(defn- rescues [{:keys [body rescue]}]
  (+ (if (seq rescue) 1 0)
     (count (filter #(and (not (:class-def %)) (seq (:rescue %))) (ast-walk/maps body)))))

(defn- new-failures
  "The ways to fail NEW has and OLD, nil for a new routine, has not."
  [old new old-tree new-tree old-effects new-effects]
  (let [olds (raises (old-tree (:body old)))
        written (raises (plain (:body new)))
        ;; compared with the parameters named by place, shown as written
        added (map first (without (map vector written (raises (new-tree (:body new)))) second olds))
        effects (sort (set/difference (set new-effects) (set old-effects)))]
    (concat
     (when (seq added)
       [{:change "raise" :lines (for [r added] {:sign "+" :text (raise-text r)})
         :text "it may now raise where it did not"}])
     (when (> (rescues new) (if old (rescues old) 0))
       [{:change "rescue" :lines [{:sign "+" :text "rescue"}]
         :text "it may now hide a failure its callers would have seen"}])
     (when (seq effects)
       [{:change "effect" :lines (for [e effects] {:sign "+" :text (str "it " e)})
         :text "it may now reach outside the program"}]))))

(defn- call-text [node]
  (refs/written-names
   (if (= :member-assign (:type node))
     (str (fmt/format-expression (:object node)) "." (:field node) " := " (fmt/format-expression (:value node)))
     (fmt/format-expression node))))

(defn- argument-change
  "The change, if any, that NEW may change arguments that OLD, nil for a new
   routine, did not. Each of OLD-ARGUMENTS and NEW-ARGUMENTS is {position
   node} (nex.argument-changes)."
  [new old-arguments new-arguments]
  (when-let [added (seq (sort-by key (apply dissoc new-arguments (keys old-arguments))))]
    {:change "argument"
     :lines (for [[i node] added]
              {:sign "+" :text (str "it changes `" (:name (get (vec (:params new)) i)) "`, by `" (call-text node) "`")})
     :line (some (comp line-of val) added)
     :text "it may now change what its caller passed in"}))

(defn- asserts [body]
  (mapcat :assertions (filter #(= :assert (:type %)) (ast-walk/maps body))))

;; ---------------------------------------------------------------------------
;; Changes

(defn- routine-changes
  "The changes from the routine OLD to NEW, one of them nil when it is new or
   gone. CTX: :locked and :proposed, what contracts rest on (locked-names,
   proposed-names), :lemmas, :effects and :arguments of both."
  [{:keys [locked proposed old-lemmas new-lemmas old-effects new-effects old-arguments new-arguments]} [old new]]
  (let [r (or new old)
        name (:name r)
        lemma? (= :lemma (:kind r))
        of (fn [level change]
             (merge {:level level :unit (unit-id r) :title (title r) :line (line-of r)}
                    (into {} (remove (comp nil? val)) change)))
        effects-of (fn [effects u] (get effects [(:owner u) (:name u) (= :constructor (:kind u))]))
        arguments-of (fn [arguments u] (get arguments (arguments/key-of u)))
        old-tree (partial renamed (:params old))
        new-tree (partial renamed (:params new))
        level (if (and (:public? old) (not lemma?)) :locked :proposed)
        reason (fn [names] (str (get names name) " rests on it"))]
    (cond
      (nil? new)
      (cond
        lemma? [(of :proposed {:change "gone" :gone? true :text "the lemma is gone"})]
        (:public? old) [(of :locked {:change "gone" :gone? true
                                     :text "it is gone, and what it promised with it"})]
        (contains? locked name) [(of :locked {:change "gone" :gone? true
                                              :text (str "it is gone, and " (reason locked))})]
        (contains? proposed name) [(of :proposed {:change "gone" :gone? true
                                                  :text (str "it is gone, and " (reason proposed))})]
        :else [(of :free {:change "gone" :gone? true :text (str (title r) " is gone")})])

      (nil? old)
      (let [failures (when-not lemma?
                       (map #(of :proposed %)
                            (concat (new-failures nil new old-tree new-tree nil (effects-of new-effects new))
                                    ;; of a private one, those that call it tell
                                    (when (:public? new)
                                      (keep identity [(argument-change new nil (arguments-of new-arguments new))])))))]
        (cons (cond
                (contains? locked name)
                (of :locked {:change "new" :text (str "it is new, and has a name that " (get locked name) " reads")})
                (and (:public? new) (not lemma?))
                (of :proposed {:change "new"
                               :lines (concat [{:sign "+" :text (signature-text new)}]
                                              (diff-lines "require" {:added (:require new)})
                                              (diff-lines "ensure" {:added (:ensure new)}))
                               :text "it is new, and callers may come to rely on it"})
                :else (of :free {:change "new" :text (str (title new) ", which is new")}))
              failures))

      :else
      (let [signature? (not= (signature old) (signature new))
            ;; A redefinition with no `require` has the one it inherits, so
            ;; its first clause may accept more, and losing its last less.
            inherits? (and (:heir? new) (not= (empty? (:require old)) (empty? (:require new))))
            diff #(clause-diff (% old) old-tree (% new) new-tree)
            body (fn [lemmas tree u] (tree (meaning lemmas (:body u))))
            body? (not= [(old-tree (:body old)) (old-tree (:rescue old))]
                        [(new-tree (:body new)) (new-tree (:rescue new))])
            meaning? (and body?
                          (not= [(body old-lemmas old-tree old) (old-tree (:rescue old))]
                                [(body new-lemmas new-tree new) (new-tree (:rescue new))]))
            asserts-gone (without (asserts (:body old)) (comp old-tree :condition)
                                  (map (comp new-tree :condition) (asserts (:body new))))]
        (concat
         (when (and (:public? old) (not (:public? new)))
           [(of :locked {:change "private" :text "it is private now, so callers can no longer call it"})])
         (when (and (not (:public? old)) (:public? new))
           [(of :proposed {:change "public" :text "it is public now, and callers may come to rely on it"})])
         (when signature?
           [(of level {:change "signature"
                       :lines [{:sign "-" :text (signature-text old)} {:sign "+" :text (signature-text new)}]
                       :direction :not-known
                       :text "its signature is another"})])
         (when-let [c (clause-change "require" "require" (diff :require) :accepts-less :accepts-more [old new])]
           [(of level (if inherits?
                        (-> c (assoc :direction :not-known :text (direction-text :not-known)) (dissoc :ask))
                        c))])
         (when-let [c (clause-change "ensure" "ensure" (diff :ensure) :promises-more :promises-less [old new])]
           [(of level c)])
         (when (seq asserts-gone)
           [(of :proposed {:change "assert"
                           :lines (for [a asserts-gone] {:sign "-" :text (str "assert " (clause-text a))})
                           :text "it no longer checks this"})])
         (when-not lemma?
           (map #(of :proposed %)
                (new-failures old new old-tree new-tree
                              (effects-of old-effects old) (effects-of new-effects new))))
         (when-let [c (argument-change new (arguments-of old-arguments old) (arguments-of new-arguments new))]
           [(of :proposed c)])
         (cond
           (and meaning? (contains? locked name) (not lemma?))
           [(of :locked {:change "body" :text (str "its body is another, and " (reason locked))})]
           (and meaning? (contains? proposed name) (not lemma?))
           [(of :proposed {:change "body" :text (str "its body is another, and " (reason proposed))})]
           (or body? (not= (old-tree (:variant old)) (new-tree (:variant new))))
           [(of :free {:change "body" :text (str "the body of " (title new))})]))))))

(defn- field-text [{:keys [name field-type value once?]}]
  (str (when once? "once ") name
       (when field-type (str ": " (fmt/format-type field-type)))
       (when value (str " = " (fmt/format-expression value)))))

(defn- field-changes [{:keys [locked proposed]} olds news]
  (let [k (juxt :owner :name)
        old-by (into {} (map (juxt k identity)) olds)
        new-by (into {} (map (juxt k identity)) news)
        same (fn [f] (plain (select-keys f [:field-type :value :once? :constant?])))]
    (for [key (distinct (concat (map k olds) (map k news)))
          :let [o (get old-by key) n (get new-by key) f (or n o)
                name (:name f)
                narrowed? (and o n (:public? o) (not (:public? n)))
                widened? (and o n (:public? n) (not (:public? o)))
                changed? (or (nil? o) (nil? n) (not= (same o) (same n)) narrowed? widened?)]
          :when changed?
          :let [read (or (get locked name) (get proposed name))
                level (cond
                        (contains? locked name) :locked
                        (and o (:public? o)) :locked
                        (:public? f) :proposed
                        (contains? proposed name) :proposed
                        :else :free)]]
      {:level level
       :unit (unit-id f) :title (str name " (" (:owner f) ")") :line (line-of f)
       :gone? (nil? n)
       :change (cond (nil? o) "new" (nil? n) "gone" narrowed? "private" widened? "public" :else "field")
       :lines (concat (when o [{:sign "-" :text (field-text o)}]) (when n [{:sign "+" :text (field-text n)}]))
       :text (cond
               (= :free level) (str "the field " name " (" (:owner f) ")")
               read (str read " rests on it")
               (nil? o) "it is new, and callers may come to rely on it"
               (nil? n) "it is gone, and callers may read it"
               narrowed? "it is private now, so callers can no longer read it"
               widened? "it is public now, and callers may come to rely on it"
               :else "callers may read it")})))

(defn- class-text [{:keys [name parents generic-params deferred? sealed?]}]
  (str (when sealed? "sealed ") (when deferred? "deferred ") "class " name
       (when (seq generic-params)
         (str " [" (str/join ", " (map #(str (:name %) (when (:constraint %) (str " -> " (:constraint %))))
                                       generic-params)) "]"))
       (when (seq parents)
         (str " inherit " (str/join ", " (map #(str (:parent %)
                                                    (when (seq (:generic-args %))
                                                      (str " [" (str/join ", " (map fmt/format-type (:generic-args %))) "]")))
                                              parents))))))

(defn- class-changes [olds news]
  (let [old-by (into {} (map (juxt :name identity)) olds)
        new-by (into {} (map (juxt :name identity)) news)
        head #(plain (select-keys % [:parents :generic-params :deferred? :sealed?]))
        head (fn [c] (into {} (remove (fn [[_ v]] (or (nil? v) (false? v) (= [] v)))) (head c)))]
    (mapcat
     (fn [name]
       (let [o (old-by name) n (new-by name)
             of (fn [level change]
                  (merge {:level level :unit name :title name :line (line-of (or n o))}
                         (into {} (remove (comp nil? val)) change)))]
         (cond
           (nil? n) [(of :locked {:change "gone" :gone? true :text "the class is gone, and what it promised with it"})]
           (nil? o) [(of :proposed {:change "new"
                                    :lines (cons {:sign "+" :text (class-text n)}
                                                 (diff-lines "invariant" {:added (:invariant n)}))
                                    :text "the class is new"})]
           :else
           (concat
            (when (not= (head o) (head n))
              [(of :locked {:change "class"
                            :lines [{:sign "-" :text (class-text o)} {:sign "+" :text (class-text n)}]
                            :text "what it inherits, or may be used as, is another"})])
            (when-let [c (clause-change "invariant" "invariant"
                                        (clause-diff (:invariant o) plain (:invariant n) plain)
                                        :invariant-more :invariant-less [o n])]
              [(of :proposed c)])))))
     (distinct (concat (map :name olds) (map :name news))))))

(defn- alias-text [{:keys [name type-expr refinement]}]
  (str "declare type " name " = " (fmt/format-type type-expr)
       (when refinement (str " where " (:binder refinement) ": "
                             (fmt/format-expression (:predicate refinement))))))

(defn- alias-changes [{:keys [locked]} olds news]
  (let [old-by (into {} (map (juxt :name identity)) olds)
        new-by (into {} (map (juxt :name identity)) news)
        tree (fn [{:keys [type-expr refinement]}]
               [(plain type-expr)
                (renamed [{:name (:binder refinement)}] (:predicate refinement))])]
    (for [name (distinct (concat (map :name olds) (map :name news)))
          :let [o (old-by name) n (new-by name)]
          :when (not (and o n (= (tree o) (tree n))))]
      {:level (if (or o (contains? locked name)) :locked :free)
       :unit name :title name :line (line-of (or n o)) :gone? (nil? n)
       :change (cond (nil? o) "new" (nil? n) "gone" :else "type")
       :lines (concat (when o [{:sign "-" :text (alias-text o)}]) (when n [{:sign "+" :text (alias-text n)}]))
       :text (cond (nil? n) "the type is gone"
                   (nil? o) (str "the type " name ", which is new")
                   :else "what it allows is what every contract and signature with it says")})))

(defn- file-changes
  "Changes of the file as a whole: what it interns and imports, and its
   top-level statements."
  [old new]
  (let [intern-text (fn [{:keys [path class-name alias names]}]
                      (str "intern " (str/join "/" (remove str/blank? [path class-name]))
                           (when alias (str " as " alias)) (when (seq names) (str " " names))))
        import-text (fn [{:keys [qualified-name source]}]
                      (str "import " qualified-name (when source (str " from " source))))
        uses (fn [change text k]
               (let [gone (without (map text (k old)) identity (map text (k new)))
                     added (without (map text (k new)) identity (map text (k old)))]
                 (when (or (seq gone) (seq added))
                   [{:level (if (seq gone) :locked :proposed)
                     :change change :unit nil :title "the file"
                     :lines (concat (for [g gone] {:sign "-" :text g}) (for [a added] {:sign "+" :text a}))
                     :text "a name may now mean something else"}])))
        olds (mapv plain (:statements old))
        news (mapv plain (:statements new))
        same (count (take-while true? (map = olds news)))]
    (concat
     (uses "intern" intern-text :interns)
     (uses "import" import-text :imports)
     (when (not= olds news)
       (let [n (get (vec (:statements new)) same)]
         [{:level :locked :change "statements" :unit nil :title "top-level statements"
           :line (line-of (or n (last (:statements new)))) :text "what the program runs is another"}])))))

;; ---------------------------------------------------------------------------
;; Comparing two files

(def ^:private levels {:locked 0 :proposed 1 :free 2})

(defn changes
  "The changes from the program OLD to NEW, each {:ast a file's own AST
   :effects (program-effects) :arguments (nex.argument-changes)}:
   [{:level :change :unit :title :line :lines
   :direction :text :gone?}], the locked first, then by line."
  [old new]
  (let [o (program (:ast old)) n (program (:ast new))
        ctx {:locked (locked-names o) :proposed (proposed-names o)
             :old-lemmas (:lemmas o) :new-lemmas (:lemmas n)
             :old-effects (:effects old) :new-effects (:effects new)
             :old-arguments (:arguments old) :new-arguments (:arguments new)}
        ;; a class's own changes say that it is new or gone
        class-names #(set (map :name (:classes %)))
        whole (set/union (set/difference (class-names o) (class-names n))
                         (set/difference (class-names n) (class-names o)))
        ;; but a member of a new one may still have a name a contract reads
        within? (fn [c u] (and (whole (:owner u)) (#{"new" "gone"} (:change c)) (not= :locked (:level c))))
        gone-with? (fn [c u] (and (whole (:owner u)) (= "gone" (:change c))))
        routine-cs (mapcat (fn [[a b :as pair]]
                             (remove #(or (within? % (or b a)) (gone-with? % (or b a)))
                                     (routine-changes ctx pair)))
                           (pairs (:routines o) (:routines n)))
        fields #(if (seq whole) (remove (comp whole :owner) (:fields %)) (:fields %))
        new-fields (filter #(and (whole (:owner %)) (contains? (:locked ctx) (:name %))) (:fields n))]
    (->> (concat (file-changes o n)
                 (class-changes (:classes o) (:classes n))
                 (alias-changes ctx (:aliases o) (:aliases n))
                 (field-changes ctx (fields o) (concat (fields n) new-fields))
                 routine-cs)
         (map #(update % :lines vec))
         (sort-by (juxt (comp levels :level) #(or (:line %) 0)))
         vec)))

(defn- program-effects
  "{[class name constructor?] #{reason}}: the ways each routine of the file
   OWN reaches outside the program, MERGED being it with its interns
   (nex.check.model/effects)."
  [own merged]
  (let [class-map (into {} (map (juxt :name identity)) (:classes merged))
        tainted (model/effects class-map (remove #(str/starts-with? (:name %) "__") (:functions merged)))
        by-name (set (map second (keys tainted)))]
    (into {} (for [r (:routines (program own))
                   :let [{:keys [names creates]} (model/called-names r)]]
               [[(:owner r) (:name r) (= :constructor (:kind r))]
                (set (concat (model/direct-effects r)
                             (for [n names :when (by-name n)] (str "calls " n ", which may have effects"))
                             (for [[c ctor] creates :when (contains? tainted [c ctor])]
                               (str "creates " c " with " ctor ", which may have effects"))))]))))

(defn read-text
  "TEXT, a Nex file's, for changes. What it interns is looked for beside
   PATH, and when it is not there, beside OTHER, since one of the two files
   compared is often a copy kept somewhere else. Throws when it does not
   parse."
  [text path other]
  (let [ast (parser/ast text)
        merged (fn [p] (jvm-file/augment-ast-with-interns (.getCanonicalPath (io/file p)) ast))
        merged (try (merged path) (catch Exception _ (merged other)))]
    {:ast ast
     :text text
     :path path
     :effects (program-effects ast merged)
     :arguments (arguments/argument-changes (program merged))}))

(defn read-files
  "The files at OLD-PATH and NEW-PATH, shown as OLD-NAME and NEW-NAME, for
   changes: [old new]. What they intern is looked for beside BESIDE, a path,
   when it is given. Throws, with the file in the message, when one cannot be
   read or parsed."
  ([old-path new-path old-name new-name beside]
   (let [read (fn [path other shown]
                (when-not (.isFile (io/file path))
                  (throw (ex-info (str "no such file: " shown) {:path path})))
                (try (read-text (slurp path) (or beside path) other)
                     (catch Exception e
                       (throw (ex-info (str shown ": " (or (ex-message e) e)) {:path path} e)))))]
     [(read old-path new-path old-name) (read new-path old-path new-name)])))

(defn compare-files
  "changes from the file at OLD-PATH to that at NEW-PATH (read-files), with
   the directions the clauses show."
  [old-path new-path]
  (apply changes (read-files old-path new-path old-path new-path nil)))

(defn to-decide
  "Those of CHANGES a person has to decide on."
  [changes]
  (remove #(= :free (:level %)) changes))

(defn exit-status [changes] (if (seq (to-decide changes)) 1 0))

;; ---------------------------------------------------------------------------
;; The reports

(defn print-report
  "Print CHANGES to the file shown as SHOWN."
  [shown changes]
  (let [decide (to-decide changes)
        free (distinct (map :text (filter #(= :free (:level %)) changes)))
        n (count decide)]
    (println (str shown ": " (if (zero? n) "nothing to decide" (str n " change" (when (not= 1 n) "s") " to decide"))))
    (doseq [{:keys [level title line lines text example gone?]} decide]
      (println)
      (println (str (format "  %-8s  " (str/upper-case (name level))) title
                    (when line (str ", " (when gone? "was ") "line " line))))
      (doseq [{:keys [sign text]} lines]
        (println (str "            " sign " " text)))
      (println (str "            " text))
      (when example (println (str "            " example))))
    (when (seq free)
      (println)
      (println (str "  free: " (str/join "; " free))))))

(defn written
  "X with each made-up name in its text as the program wrote it."
  [x]
  (cond (string? x) (refs/written-names x)
        (map? x) (apply array-map (mapcat (fn [[k v]] [k (written v)]) x))
        (sequential? x) (mapv written x)
        :else x))

(def format-version 1)

(defn report-json
  "CHANGES from the file shown as BASELINE to that shown as CANDIDATE, as the
   JSON object `nex contracts --json` writes."
  [changes baseline candidate]
  (written
   (array-map
    "format" "nex-contracts"
    "version" format-version
    "baseline" baseline
    "candidate" candidate
    "status" (if (seq (to-decide changes)) "to-decide" "ok")
    "changes" (for [{:keys [level change unit title line lines direction text example gone?]} changes]
                (array-map
                 "level" (name level)
                 "change" change
                 "unit" unit
                 "title" title
                 "line" line
                 "gone" (boolean gone?)
                 "removed" (mapv :text (filter #(= "-" (:sign %)) lines))
                 "added" (mapv :text (filter #(= "+" (:sign %)) lines))
                 "direction" (some-> direction name)
                 "text" text
                 "example" example)))))

(defn error-json [message baseline candidate]
  (array-map "format" "nex-contracts" "version" format-version "baseline" baseline "candidate" candidate
             "status" "error" "errors" [{"message" message}]))

(defn write [json] (json/write-str json :indent true :escape-slash false))

(def usage
  "Usage: nex contracts <baseline.nex> <candidate.nex> [options]

Shows what a changed Nex file asks of whoever approved it before: which
changes touch what callers rely on. Of a clause that is rewritten, Z3 is asked
whether it asks for more or less than before, and with what call that shows.
Clauses may be run for this, and what they call, but no other routine.

  LOCKED    the contract or signature of a public routine, what a class
            inherits, or something such a contract rests on
  PROPOSED  a class invariant, a private routine's contract, something new
            that is public, a new way to fail, or an argument that a
            routine did not change before
  free      a body, a loop's invariant, a lemma, a private routine

Exits with 0 when nothing is locked or proposed, 1 when something is, and 2
when the files cannot be compared.

Options:
  --json         Write the report as JSON, for a program to read
  --beside FILE  Look for what the two files intern beside FILE: for copies
                 kept somewhere else")

(defn parse-args
  "[baseline candidate opts], or throws with a message."
  [args]
  (let [json? (boolean (some #{"--json"} args))
        args (vec (remove #{"--json"} args))
        at (.indexOf ^java.util.List args "--beside")
        beside (when (<= 0 at)
                 (or (get args (inc at)) (throw (ex-info "--beside needs a file" {:usage true}))))
        paths (if beside (concat (subvec args 0 at) (subvec args (+ 2 at))) args)]
    (when-let [o (first (filter #(str/starts-with? % "--") paths))]
      (throw (ex-info (str "Unknown option " o) {:usage true})))
    (when-not (= 2 (count paths))
      (throw (ex-info "Two files are needed: the one approved, and the one changed" {:usage true})))
    [(first paths) (second paths) (cond-> {:json? json?} beside (assoc :beside beside))]))
