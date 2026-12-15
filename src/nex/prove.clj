(ns nex.prove
  "Proving routines (docs/proposals/static-contracts.md, Proving routines,
   stage A without loops): the body of each routine is checked against its
   contract, for every input its precondition allows.

   The body is run *symbolically*: each variable holds an SMT-LIB term over
   the routine's parameters instead of a value, and a *path condition* says
   which inputs reach the code being run. Along the way, each thing that
   must hold becomes an *obligation*, asked of Z3 with what is known where
   it is:

     :overflow  an operation's result fits in 64 bits
     :division  a divisor is not 0, and `/` is not MIN / -1
     :assert    an `assert` holds
     :ensure    each clause of the postcondition holds where the body ends
     :invariant-entry    a loop's invariant holds when the loop starts
     :invariant-kept     and again after each pass of its body
     :variant-bound      a loop's variant is not negative where a pass starts
     :variant-decreases  and is smaller where the next pass starts
     :index     a position given to `char_at` or `substring` is in the string

   Each obligation is stated with only what is known *before* it runs: the
   precondition, the path condition, and what earlier code made true. Code
   that raises ends its path, so what follows may assume it did not raise.

   - `if` splits the path; after it, each variable is the value its branch
     gave it, as an `ite` on the branch's path condition.
   - `raise` ends the path.
   - A call of a free function is judged by its contract: where the call
     runs, its `require` held (else it raised) and so does its `ensure`,
     which is checked when the program runs. A call of anything else gives
     a value nothing is known of.
   - A loop is followed through its invariant, which stands for the passes
     it makes: the invariant must hold when the loop starts, and again after
     a pass of the body that starts in any state where it holds and `until`
     is false. That pass is followed with each variable the body assigns
     given a value nothing is known of but the invariant. The variant must
     not be negative where a pass starts, and must be smaller where the
     next one does. After the loop, those variables are again values that
     only the invariant and `until` say anything of. A loop without an
     invariant is followed as one whose invariant is `true`.
   - A statement this does not follow yet, such as a block with a `rescue`,
     forgets the variables it assigns, and is reported; obligations inside
     it are not checked.
   - `result` starts as its type's default, `old e` is e's value when the
     routine starts.

   A String is a Z3 string, and its `length`, `index_of`, `contains`,
   `starts_with`, `ends_with`, `substring` and `char_at` are Z3's, which
   count characters as Nex does. A Char is a string of one character, and
   is ordered as Z3 orders strings, by code point; its code itself is never
   translated, since Z3's characters stop at U+2FFFF (see
   nex.smt/char-literal).

   A part of an expression that cannot be translated (a field, a feature
   call, a `Real`) is a value nothing is known of, when its sort is known;
   otherwise the expression is not translated. This only ever weakens what
   is known, so a proof stays sound."
  (:require [clojure.string :as str]
            [nex.ranges :as ranges]
            [nex.smt :as smt]))

;; ---------------------------------------------------------------------------
;; Terms

(def ^:private default-value
  {:int "0" :bool "false" :str "\"\"" :char (smt/char-literal 0)})

(defn- conj-all [parts]
  (let [parts (remove #(or (nil? %) (= "true" %)) parts)]
    (cond
      (some #{"false"} parts) "false"
      (empty? parts) "true"
      (= 1 (count parts)) (first parts)
      :else (str "(and " (str/join " " parts) ")"))))

(defn- implies [a b]
  (cond
    (= "true" a) b
    (= "false" a) "true"
    (= "true" b) "true"
    :else (str "(=> " a " " b ")")))

(defn- negate [a]
  (case a "true" "false" "false" "true" (str "(not " a ")")))

(defn- disj-all [a b]
  (cond (= "false" a) b (= "false" b) a (or (= "true" a) (= "true" b)) "true"
        :else (str "(or " a " " b ")")))

;; ---------------------------------------------------------------------------
;; The proof's state
;;
;; CTX holds what the whole routine shares, in atoms: :decls {symbol sort}
;; for the fresh values; :assumes, what holds, each term already guarded by
;; the path condition it holds on; :obligations; :unfollowed, the statements
;; not followed; :fresh, a counter. And, fixed: :contracts, {function name
;; routine} of the free functions whose contracts calls may use.
;;
;; A state ST is {:store {name term} :sorts {name sort} :path term}; a store
;; holds only the variables followed.

(defn- fresh!
  "A new value of SORT nothing is known of, but what ORIGIN says: where it
   came from, {:opaque node}, {:unfollowed statement}, {:call name},
   {:loop node :name n :invariant? b}, the value of n after some passes of
   a loop, or {:element name}, an element an `across` gives."
  [ctx sort origin]
  (let [n (str "nex#" (swap! (:fresh ctx) inc))]
    (swap! (:decls ctx) assoc n sort)
    (swap! (:origins ctx) assoc (smt/symbol-for n) origin)
    {:sort sort :term (smt/symbol-for n)}))

(defn- origins-in
  "Where the fresh values TERM reads came from (fresh!), in the order they
   were made. A value that joins others after an `if` ({:join [term ...]})
   comes from where they came from."
  [ctx term]
  (let [origins @(:origins ctx)]
    (loop [todo (re-seq #"\|nex#\d+\|" term) seen #{} found []]
      (if-let [[sym & more] (seq todo)]
        (if (seen sym)
          (recur more seen found)
          (let [o (get origins sym)
                k (parse-long (second (re-find #"nex#(\d+)" sym)))]
            (if-let [joined (:join o)]
              (recur (concat more (mapcat #(re-seq #"\|nex#\d+\|" %) joined))
                     (conj seen sym) found)
              (recur more (conj seen sym) (if o (conj found [k o]) found)))))
        (->> found (sort-by first) (map second) distinct vec)))))

(defn- loop-values
  "{symbol {:name n :at at}} for each value in TERM that is a loop's
   variable (havoc), so that Z3 can be asked what it is."
  [ctx term]
  (let [origins @(:origins ctx)]
    (into {} (keep (fn [sym]
                     (let [o (get origins sym)]
                       (when (:loop o)
                         [(subs sym 1 (dec (count sym))) (select-keys o [:name :at])]))))
          (distinct (re-seq #"\|nex#\d+\|" term)))))

(defn- assume!
  "Record that TERM holds where GUARD does."
  [ctx guard term]
  (when-not (= "true" (implies guard term))
    (swap! (:assumes ctx) conj (implies guard term))))

(defn- oblige!
  "Record an obligation that GOAL holds where GUARD does, with what is
   known so far, and from then on assume it: code after it runs only where
   it held. INFO says what it is (:kind, :node, ...)."
  [ctx guard goal info]
  (swap! (:obligations ctx) conj
         (cond-> (assoc info :guard guard :goal goal :assumes @(:assumes ctx)
                        :origins (origins-in ctx goal)
                        :loop-values (loop-values ctx (str guard " " goal))
                        ;; a part of an expression may have no line of its own
                        :line (or (:dbg/line (:node info)) @(:line ctx)))
           @(:phase ctx) (assoc :phase @(:phase ctx))))
  (assume! ctx guard goal))

(defmacro ^:private at
  "Run BODY with the obligations it makes placed at NODE's line, when it
   has one, and, when PHASE is given, marked with it."
  [ctx node phase & body]
  `(let [line# (:line ~ctx) phase# (:phase ~ctx) old-line# @line# old-phase# @phase#]
     (when-let [l# (:dbg/line ~node)] (reset! line# l#))
     (when ~phase (reset! phase# ~phase))
     (try ~@body
          (finally (reset! line# old-line#) (reset! phase# old-phase#)))))

(defn- check!
  "In MODE :check, an obligation (oblige!); in :assume, only assumed:
   checking a precondition that raises means the routine never ran."
  [ctx mode guard goal info]
  (if (= :check mode)
    (oblige! ctx guard goal info)
    (assume! ctx guard goal)))

;; ---------------------------------------------------------------------------
;; Expressions

(declare expression)

(defn- bool-or-fresh
  "NODE translated as a Boolean, or else a fresh Boolean (with :opaque, the
   part not translated)."
  [ctx st node guard mode]
  (let [e (expression ctx st node guard mode)]
    (if (= :bool (:sort e))
      e
      (assoc (fresh! ctx :bool {:opaque (or (:opaque e) node)}) :opaque (or (:opaque e) node)))))

(defn- with-opaque [result & parts]
  (if-let [o (some :opaque parts)] (assoc result :opaque o) result))

(defn- call-contract
  "Assume, where GUARD holds and the call of ROUTINE with argument terms
   ARGS runs, its precondition and postcondition, its result being RESULT
   (a term, or nil)."
  [ctx routine args result guard]
  (let [store (into {} (map (fn [p a] [(:name p) (:term a)]) (:params routine) args))
        sorts (into {} (map (fn [p a] [(:name p) (:sort a)]) (:params routine) args))
        st {:store (cond-> store result (assoc "result" (:term result)))
            :sorts (cond-> sorts result (assoc "result" (:sort result)))
            :path guard
            :old store}
        sub-ctx (assoc ctx :contracts {})]
    (doseq [{:keys [condition]} (concat (:require routine) (:ensure routine))
            :when condition]
      (let [e (expression sub-ctx st condition guard :assume)]
        ;; A clause with a part nothing is known of says nothing.
        (when (and (= :bool (:sort e)) (not (:opaque e)))
          (assume! ctx guard (:term e)))))))

(defn- call
  [ctx st node guard mode]
  (let [routine (and (nil? (:target node)) (get (:contracts ctx) (:method node)))
        args (mapv #(expression ctx st % guard mode) (:args node))]
    (if (and routine
             (= (count args) (count (:params routine)))
             (every? (fn [[p a]] (and (:sort a) (= (:kind p) (:sort a))))
                     (map vector (:params routine) args)))
      (let [result (when-let [k (:result routine)] (fresh! ctx k {:call (:name routine)}))]
        (call-contract ctx routine args result guard)
        (or result {:sort :void :term "true"}))
      {:opaque node})))

(def ^:private string-features
  #{"index_of" "contains" "starts_with" "ends_with" "char_at" "substring"})

(defn- string-feature
  "NODE, a call of a feature of the String S (translated), as Z3's: nil when
   it is not one of those followed. `char_at` and `substring` raise for a
   position outside the string: an obligation (:index)."
  [ctx st {:keys [method args] :as node} s guard mode]
  (let [as (mapv #(expression ctx st % guard mode) args)
        bad (some #(when (or (nil? (:sort %)) (:opaque %)) %) as)
        [a b] (map :term as)
        t (:term s)
        value (fn [sort term] (apply with-opaque {:sort sort :term term} s as))]
    (do
      (if bad
        {:opaque (or (:opaque bad) node)}
        (case [method (mapv :sort as)]
          ["index_of" [:str]] (value :int (str "(str.indexof " t " " a " 0)"))
          ["contains" [:str]] (value :bool (str "(str.contains " t " " a ")"))
          ["starts_with" [:str]] (value :bool (str "(str.prefixof " a " " t ")"))
          ["ends_with" [:str]] (value :bool (str "(str.suffixof " a " " t ")"))
          ["char_at" [:int]]
          (do (check! ctx mode guard (str "(and (<= 0 " a ") (< " a " (str.len " t ")))")
                      {:kind :index :node node})
              (value :char (str "(str.at " t " " a ")")))
          ["substring" [:int :int]]
          (do (check! ctx mode guard (str "(and (<= 0 " a ") (<= " a " " b ") (<= " b " (str.len " t ")))")
                      {:kind :index :node node})
              (value :str (str "(str.substr " t " " a " (- " b " " a "))")))
          {:opaque node})))))

(defn- binary
  [ctx st {:keys [operator left right] :as node} guard mode]
  (case operator
    ("and" "or" "implies")
    (let [l (bool-or-fresh ctx st left guard mode)
          ;; the right side runs only where the left does not decide
          r-guard (conj-all [guard (if (= "or" operator) (negate (:term l)) (:term l))])
          r (bool-or-fresh ctx st right r-guard mode)]
      (with-opaque {:sort :bool
                    :term (str "(" ({"and" "and" "or" "or" "implies" "=>"} operator) " "
                               (:term l) " " (:term r) ")")}
        l r))
    (let [l (expression ctx st left guard mode)
          r (expression ctx st right guard mode)
          ls (:sort l) rs (:sort r)
          lt (:term l) rt (:term r)]
      (if-not (and ls rs (not (:opaque l)) (not (:opaque r)) (not= :void ls) (not= :void rs))
        {:opaque (or (:opaque l) (:opaque r) node)}
        (case operator
          ("=" "/=")
          (when (= ls rs)
            (let [eq (str "(= " lt " " rt ")")]
              {:sort :bool :term (if (= "=" operator) eq (negate eq))}))
          ("<" "<=" ">" ">=")
          (cond
            (= :int ls rs)
            {:sort :bool :term (str "(" operator " " lt " " rt ")")}
            ;; Chars, by code point
            (= :char ls rs)
            {:sort :bool :term (case operator
                                 "<" (str "(str.< " lt " " rt ")")
                                 "<=" (str "(str.<= " lt " " rt ")")
                                 ">" (str "(str.< " rt " " lt ")")
                                 ">=" (str "(str.<= " rt " " lt ")"))})
          ("+" "-" "*")
          (cond
            (= :int ls rs)
            (let [term (str "(" operator " " lt " " rt ")")]
              (check! ctx mode guard (str "(int64 " term ")") {:kind :overflow :node node})
              {:sort :int :term term})
            (and (= "+" operator) (= :str ls rs))
            {:sort :str :term (str "(str.++ " lt " " rt ")")}
            :else {:opaque node})
          ("/" "%")
          (when (= :int ls rs)
            (let [term (str "(" (if (= "/" operator) "nex-div" "nex-mod") " " lt " " rt ")")]
              (check! ctx mode guard
                      (conj-all [(str "(not (= " rt " 0))")
                                 (when (= "/" operator) (str "(int64 " term ")"))])
                      {:kind :division :node node})
              {:sort :int :term term}))
          {:opaque node})))))

(defn expression
  "NODE's value in state ST, evaluated where GUARD holds: {:sort :term}, or
   {:opaque part} when it cannot be translated (and its sort is not known).
   Each operation that may raise is an obligation in MODE :check, and only
   assumed in :assume. A known value nothing more is known of has :opaque
   too, the part that made it so."
  [ctx st node guard mode]
  (cond
    (not (map? node)) {:opaque node}
    :else
    (case (:type node)
      :integer (let [v (:value node)]
                 (if (and (integer? v) (<= Long/MIN_VALUE v Long/MAX_VALUE))
                   {:sort :int :term (smt/int-literal v)}
                   {:opaque node}))
      :boolean (if (boolean? (:value node)) {:sort :bool :term (str (:value node))} {:opaque node})
      :string (if-let [lit (and (string? (:value node)) (smt/string-literal (:value node)))]
                {:sort :str :term lit}
                {:opaque node})
      :char (if-let [lit (smt/char-literal (:value node))]
              {:sort :char :term lit}
              {:opaque node})
      :old (let [old-st (assoc st :store (:old st))]
             (expression ctx old-st (:expr node) guard mode))
      (:identifier :call)
      (if-let [target (ranges/length-target node)]
        (let [s (expression ctx st target guard mode)]
          (if (= :str (:sort s))
            (with-opaque {:sort :int :term (str "(str.len " (:term s) ")")} s)
            {:opaque node}))
        (if-let [name (ranges/bound-name node)]
          (if-let [term (get (:store st) name)]
            {:sort (get (:sorts st) name) :term term}
            (if (= :call (:type node)) (call ctx st node guard mode) {:opaque node}))
          (if-let [target (and (= :call (:type node)) (:target node))]
            ;; The compiled code runs a call's target before its arguments,
            ;; the interpreter after them: what the target's own checks
            ;; showed is not assumed while the arguments are translated, so
            ;; a proof holds in either order.
            (let [assumes (:assumes ctx)
                  before @assumes
                  s (expression ctx st (if (string? target) {:type :identifier :name target} target)
                                guard mode)
                  shown (subvec @assumes (count before))]
              (reset! assumes before)
              (let [r (if (and (= :str (:sort s)) (string-features (:method node)))
                        (string-feature ctx st node s guard mode)
                        (call ctx st node guard mode))]
                (swap! assumes into shown)
                r))
            (if (= :call (:type node)) (call ctx st node guard mode) {:opaque node}))))
      :unary (case (:operator node)
               "not" (let [e (bool-or-fresh ctx st (:expr node) guard mode)]
                       (with-opaque {:sort :bool :term (negate (:term e))} e))
               "-" (let [inner (:expr node)]
                     (if (and (= :integer (:type inner)) (integer? (:value inner))
                              (<= (- Long/MAX_VALUE) (:value inner) Long/MAX_VALUE))
                       ;; a negative literal
                       {:sort :int :term (smt/int-literal (- (:value inner)))}
                       (let [e (expression ctx st inner guard mode)]
                         (if (and (= :int (:sort e)) (not (:opaque e)))
                           (let [term (str "(- " (:term e) ")")]
                             (check! ctx mode guard (str "(int64 " term ")") {:kind :overflow :node node})
                             {:sort :int :term term})
                           {:opaque (or (:opaque e) node)}))))
               {:opaque node})
      :binary (or (binary ctx st node guard mode) {:opaque node})
      :when (let [c (bool-or-fresh ctx st (:condition node) guard mode)
                  a (expression ctx st (:consequent node) (conj-all [guard (:term c)]) mode)
                  b (expression ctx st (:alternative node) (conj-all [guard (negate (:term c))]) mode)]
              (if (and (:sort a) (= (:sort a) (:sort b)) (not (:opaque a)) (not (:opaque b)))
                (with-opaque {:sort (:sort a) :term (str "(ite " (:term c) " " (:term a) " " (:term b) ")")} c)
                {:opaque (or (:opaque a) (:opaque b) node)}))
      (:paren :parenthesized) (expression ctx st (:expr node) guard mode)
      {:opaque node})))

;; ---------------------------------------------------------------------------
;; Statements

(defn- assigned-names
  "Every name STMTS may assign, at any depth."
  [stmts]
  (set (keep (fn [n] (when (and (map? n) (= :assign (:type n)) (string? (:target n))) (:target n)))
             (tree-seq coll? seq stmts))))

(defn- declared-names
  "The names `let` declares directly in STMTS, which are gone after them."
  [stmts]
  (set (keep (fn [s] (when (and (map? s) (= :let (:type s))) (:name s))) stmts)))

(defn- set-var
  "ST with NAME given value E, of the variable's KIND: followed when E has
   that sort, else a fresh value of it; not followed when KIND is nil."
  [ctx st name kind e]
  (cond
    (nil? kind) (-> st (update :store dissoc name) (update :sorts dissoc name))
    :else (let [v (if (and (= kind (:sort e)) (:term e) (not (:opaque e)))
                    e
                    (fresh! ctx kind {:opaque (or (:opaque e) (:node e))}))]
            (-> st (assoc-in [:store name] (:term v)) (assoc-in [:sorts name] kind)))))

(defn- forget
  "ST with each of NAMES given a fresh value of its sort, STMT having
   changed them in a way not followed."
  [ctx st names stmt]
  (reduce (fn [st n]
            (if-let [sort (get (:sorts st) n)]
              (assoc-in st [:store n] (:term (fresh! ctx sort {:unfollowed stmt})))
              st))
          st names))

(defn- restore-scope
  "AFTER, the state at the end of a block run from BEFORE, with the names
   the block's own `let`s declared as they were before it."
  [before after names]
  (reduce (fn [st n]
            (if (contains? (:store before) n)
              (-> st (assoc-in [:store n] (get-in before [:store n]))
                  (assoc-in [:sorts n] (get-in before [:sorts n])))
              (-> st (update :store dissoc n) (update :sorts dissoc n))))
          after names))

(defn- merge-states
  "The state after two branches, A and B, whose path conditions do not
   overlap. A variable the branches leave with different values gets a new
   one, which is each branch's on that branch's path. (An `ite` would say
   the same, but Z3's strings can get lost in one.)"
  [ctx a b]
  (cond
    (= "false" (:path a)) b
    (= "false" (:path b)) a
    :else
    (let [names (filter #(and (contains? (:store b) %) (= (get-in a [:sorts %]) (get-in b [:sorts %])))
                        (keys (:store a)))]
      {:store (into {} (map (fn [n]
                              (let [x (get-in a [:store n]) y (get-in b [:store n])]
                                [n (if (= x y)
                                     x
                                     (let [v (:term (fresh! ctx (get-in a [:sorts n]) {:join [x y (:path a)]}))]
                                       (assume! ctx (:path a) (str "(= " v " " x ")"))
                                       (assume! ctx (:path b) (str "(= " v " " y ")"))
                                       v))])))
                    names)
       :sorts (select-keys (:sorts a) names)
       :path (disj-all (:path a) (:path b))
       :old (:old a)})))

(declare statements)

(defn- block
  "ST after STMTS, a block of its own."
  [ctx st stmts]
  (restore-scope st (statements ctx st stmts) (declared-names stmts)))

(defn- if-statement
  [ctx st {:keys [condition then elseif] :as node}]
  (let [c (bool-or-fresh ctx st condition (:path st) :check)
        then-st (block ctx (assoc st :path (conj-all [(:path st) (:term c)])) then)
        else-st (assoc st :path (conj-all [(:path st) (negate (:term c))]))
        else-st (if (seq elseif)
                  (if-statement ctx else-st (assoc (first elseif)
                                                   :elseif (rest elseif)
                                                   :else (:else node)))
                  (block ctx else-st (:else node)))]
    (merge-states ctx then-st else-st)))

(defn- unfollowed
  "ST after STMT, a statement not followed: each variable it may assign is
   forgotten, and it is reported."
  [ctx st stmt]
  (let [names (filter #(contains? (:store st) %) (sort (assigned-names [stmt])))]
    (swap! (:unfollowed ctx) conj {:node stmt :forgotten names})
    (forget ctx st names stmt)))

(defn- synthetic?
  "Whether NAME is one the parser made up, for `repeat`, `across` or a loop's
   `rescue`."
  [name]
  (and (string? name) (str/starts-with? name "__")))

(defn- havoc
  "ST with each of NAMES given a fresh value of its sort: its value after
   some passes of the loop NODE, where a pass starts (AT :pass) or after
   the loop (:after)."
  [ctx st names node invariant? at]
  (reduce (fn [st n]
            (assoc-in st [:store n]
                      (:term (fresh! ctx (get-in st [:sorts n])
                                     {:loop node :name n :invariant? invariant? :at at}))))
          st names))

(defn- int-or-fresh
  "NODE translated as an Integer, or else a fresh one (with :opaque)."
  [ctx st node guard mode]
  (let [e (expression ctx st node guard mode)]
    (if (and (= :int (:sort e)) (not (:opaque e)))
      e
      (assoc (fresh! ctx :int {:opaque (or (:opaque e) node)}) :opaque (or (:opaque e) node)))))

(defn- assume-invariant!
  "Assume the clauses of INVARIANT in ST, where its path holds: they were
   checked wherever a pass can start."
  [ctx st invariant]
  (doseq [{:keys [condition]} invariant
          :when condition]
    (let [e (bool-or-fresh ctx st condition (:path st) :assume)]
      (assume! ctx (:path st) (:term e)))))

(defn- oblige-invariant!
  "Each clause of the loop NODE's invariant holds in ST, as KIND."
  [ctx st node kind]
  (doseq [{:keys [condition label]} (:invariant node)
          :when condition]
    (at ctx condition kind
      (let [e (bool-or-fresh ctx st condition (:path st) :check)]
        (oblige! ctx (:path st) (:term e)
                 {:kind kind :node condition :label label :loop node :opaque (:opaque e)})))))

(defn- loop-statement
  "ST after the loop NODE (see the namespace's docstring)."
  [ctx st {:keys [init invariant variant until body] :as node}]
  (let [st0 (statements ctx st init)
        _ (oblige-invariant! ctx st0 node :invariant-entry)
        names (filterv #(contains? (:store st0) %) (sort (assigned-names body)))
        invariant? (boolean (seq invariant))
        ;; A pass, from any state where a pass can start.
        start (havoc ctx st0 names node invariant? :pass)
        _ (assume-invariant! ctx start invariant)
        until-start (bool-or-fresh ctx start until (:path start) :check)
        pass (assoc start :path (conj-all [(:path start) (negate (:term until-start))]))
        v (when variant (int-or-fresh ctx pass variant (:path pass) :check))
        _ (when v
            (oblige! ctx (:path pass) (str "(>= " (:term v) " 0)")
                     {:kind :variant-bound :node variant :loop node :opaque (:opaque v)}))
        end (block ctx pass body)]
    (oblige-invariant! ctx end node :invariant-kept)
    (when (and v (not= "false" (:path end)))
      ;; Where another pass starts, the variant is smaller.
      (let [until-end (bool-or-fresh ctx end until (:path end) :assume)
            again (assoc end :path (conj-all [(:path end) (negate (:term until-end))]))
            v2 (int-or-fresh ctx again variant (:path again) :assume)]
        (oblige! ctx (:path again) (str "(< " (:term v2) " " (:term v) ")")
                 {:kind :variant-decreases :node variant :loop node
                  :opaque (or (:opaque v) (:opaque v2))})))
    (swap! (:loops ctx) conj {:node node
                              ;; what is still there after the loop
                              :names (vec (remove #(or (synthetic? %) ((declared-names init) %)) names))
                              :invariant? invariant?
                              :variant? (some? variant)})
    ;; After the loop: the invariant holds, and so does `until`.
    (let [after (havoc ctx st0 names node invariant? :after)]
      (assume-invariant! ctx after invariant)
      (assume! ctx (:path after) (:term (bool-or-fresh ctx after until (:path after) :assume)))
      (restore-scope st after (declared-names init)))))

(declare statement*)

(defn- statement
  [ctx st stmt]
  (if (= "false" (:path st))
    st
    (at ctx stmt nil (statement* ctx st stmt))))

(defn- statement*
  [ctx st stmt]
  (case (:type stmt)
      :let (if (and (:synthetic stmt) (synthetic? (:target (:value stmt))) (= "item" (:method (:value stmt))))
             ;; the element an `across` gives
             (let [kind (get (:locals ctx) (:name stmt))]
               (if kind
                 (assoc-in (assoc-in st [:store (:name stmt)]
                                     (:term (fresh! ctx kind {:element (:name stmt)})))
                           [:sorts (:name stmt)] kind)
                 (set-var ctx st (:name stmt) nil nil)))
             (let [e (expression ctx st (:value stmt) (:path st) :check)]
               (set-var ctx st (:name stmt) (get (:locals ctx) (:name stmt)) e)))
      :assign (if (string? (:target stmt))
                (let [n (:target stmt)
                      ;; `repeat`'s count goes up by 1 only while it is below
                      ;; an Integer, so that cannot overflow.
                      e (expression ctx st (:value stmt) (:path st)
                                    (if (synthetic? n) :assume :check))]
                  (set-var ctx st n (when (contains? (:store st) n) (get-in st [:sorts n])) e))
                ;; a field or an element: not followed
                (do (expression ctx st (:value stmt) (:path st) :check) st))
      :if (if-statement ctx st stmt)
      :raise (do (expression ctx st (:value stmt) (:path st) :check)
                 (assoc st :path "false"))
      :assert (do (doseq [{:keys [condition] :as a} (:assertions stmt)
                          :when condition]
                    (let [e (bool-or-fresh ctx st condition (:path st) :check)]
                      (oblige! ctx (:path st) (:term e)
                               {:kind :assert :node condition :label (:label a) :opaque (:opaque e)})))
                  st)
      :call (do (expression ctx st stmt (:path st) :check) st)
      :loop (loop-statement ctx st stmt)
      :scoped-block (if (:rescue stmt)
                      (unfollowed ctx st stmt)
                      (block ctx st (:body stmt)))
      (unfollowed ctx st stmt)))

(defn- statements [ctx st stmts]
  (reduce #(statement ctx %1 %2) st stmts))

;; ---------------------------------------------------------------------------
;; Routines

(defn in-scope?
  "Whether ROUTINE (nex.typechecker/record-routine!) can be proved here: each
   parameter, and its result, of a type followed, and no rescue."
  [{:keys [params rescue entry?]}]
  (and entry?
       (every? :kind params)
       (empty? rescue)))

(defn obligations
  "The obligations of ROUTINE, as {:obligations [...] :unfollowed [...]
   :loops [...] :decls {symbol sort} :facts [term]}: each obligation with
   :kind, :node, :guard, :goal and :assumes; each loop with :node, :names
   (what it assigns), :invariant? and :variant?. CONTRACTS: {name routine} of the free
   functions calls may be judged by."
  [routine contracts]
  (let [ctx {:decls (atom {}) :assumes (atom []) :obligations (atom []) :unfollowed (atom [])
             :loops (atom []) :fresh (atom 0) :origins (atom {}) :contracts contracts
             :line (atom (:line routine)) :phase (atom nil)
             :locals (:locals routine)}
        params (:params routine)
        entry (into {} (map (fn [p] [(:name p) (smt/symbol-for (:name p))]) params))
        st {:store (cond-> entry (:result routine) (assoc "result" (default-value (:result routine))))
            :sorts (cond-> (into {} (map (fn [p] [(:name p) (:kind p)]) params))
                     (:result routine) (assoc "result" (:result routine)))
            :path "true"
            :old entry}]
    (doseq [p params] (swap! (:decls ctx) assoc (:name p) (:kind p)))
    ;; The precondition held, or the routine did not run.
    (doseq [{:keys [condition]} (:require routine)
            :when condition]
      (let [e (expression ctx st condition "true" :assume)]
        (when (= :bool (:sort e)) (assume! ctx "true" (:term e)))))
    (let [end (statements ctx st (:body routine))]
      (doseq [{:keys [condition label]} (:ensure routine)
              :when condition]
        (at ctx condition nil
          (let [e (bool-or-fresh ctx end condition (:path end) :check)]
            (oblige! ctx (:path end) (:term e)
                     {:kind :ensure :node condition :label label :opaque (:opaque e)})))))
    {:obligations @(:obligations ctx)
     :unfollowed @(:unfollowed ctx)
     :loops @(:loops ctx)
     :decls @(:decls ctx)
     :facts (vec (mapcat (fn [p] (smt/range-facts (:name p) (:range p))) params))
     :params (mapv :name params)}))

(def ^:private sort-name {:int "Int" :bool "Bool" :str "String" :char "String"})

(defn query
  "OBLIGATION of a routine whose obligations are PROVED (obligations), as a
   query for nex.z3/check: {:script :names}."
  [{:keys [decls facts params]} {:keys [guard goal assumes loop-values]}]
  {:names (into (vec params) (sort (keys loop-values)))
   :script (str/join
            "\n"
            (concat
             (for [[n sort] (sort-by key decls)]
               (str "(declare-const " (smt/symbol-for n) " " (sort-name sort) ")"))
             ;; Every Integer fits in 64 bits, and every String in Java's limit.
             (for [[n sort] (sort-by key decls) :when (= :int sort)]
               (str "(assert (int64 " (smt/symbol-for n) "))"))
             (for [[n sort] (sort-by key decls) :when (= :str sort)]
               (str "(assert " (smt/string-length-limit (smt/symbol-for n)) ")"))
             (for [[n sort] (sort-by key decls) :when (= :char sort)]
               (str "(assert (= (str.len " (smt/symbol-for n) ") 1))"))
             (for [f facts] (str "(assert " f ")"))
             (for [a assumes] (str "(assert " a ")"))
             [(str "(assert " guard ")")
              (str "(assert " (negate goal) ")")]))})
