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
     :index     a position given to `char_at` or `substring` is in the string,
                or to an array's `get`, `set`, `add_at` or `remove` in the array
     :key       a key given to a map's `get` is one of its keys

   Each obligation is stated with only what is known *before* it runs: the
   precondition, the path condition, and what earlier code made true. Code
   that raises ends its path, so what follows may assume it did not raise.

   - `if` splits the path; after it, each variable is the value its branch
     gave it, as an `ite` on the branch's path condition.
   - `raise` ends the path.
   - A call of a free function is judged by its contract: where the call
     runs, its `require` held (else it raised) and so does its `ensure`,
     which is checked when the program runs. A call of a pure one is
     followed into its body too (inlined). A call of anything else gives a
     value nothing is known of.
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
   - `all` and `any` given a `fn` literal are Z3's `forall` and `exists`
     (quantified).
   - A variable a `fn` literal assigns may change whenever the `fn` runs:
     wherever it is read, it is a value nothing is known of.

   A String is a Z3 string, and its `length`, `index_of`, `contains`,
   `starts_with`, `ends_with`, `substring` and `char_at` are Z3's, which
   count characters as Nex does. A Char is a string of one character, and
   is ordered as Z3 orders strings, by code point; its code itself is never
   translated, since Z3's characters stop at U+2FFFF (see
   nex.smt/char-literal).

   An array of Integers, Booleans, Strings or Chars is followed too: see
   Arrays below. A call that may change an array, as nex.verify's effects
   tell, makes what every array holds unknown. So are a Map with keys of
   one of those kinds and a Set of them: see Maps and sets below.

   A part of an expression that cannot be translated (a field, a feature
   call, a `Real`) is a value nothing is known of, when its sort is known;
   otherwise the expression is not translated. This only ever weakens what
   is known, so a proof stays sound."
  (:require [clojure.string :as str]
            [nex.contracts :as contracts]
            [nex.exact :as exact]
            [nex.ghost :as ghost]
            [nex.ranges :as ranges]
            [nex.types.runtime :as rt]
            [nex.smt :as smt]))

;; ---------------------------------------------------------------------------
;; Terms

(def ^:private default-values
  {:int "0" :bool "false" :str "\"\"" :char (smt/char-literal 0) :real "(_ +zero 11 53)"
   ;; a Big_Integer has none: the type checker sees to it that one is
   ;; assigned before it is read
   :big "0"})

(declare tparam fn-kind opt-kind none-of)

(defn- default-value
  "The default value of kind K: of a type parameter, or a function, one
   constant nothing is known of, since a run gives each type one default;
   of one that may be nil, nil."
  [k]
  (cond
    (tparam k) (str "|default:" (tparam k) "|")
    (fn-kind k) "|default:Fn|"
    (opt-kind k) (none-of k)
    :else (get default-values k)))

(def ^:private max-length
  "The most elements an array can hold: Java's limit."
  "2147483647")

(defn- tparam
  "N, when SORT is [:tparam n], a value of the type parameter N of the
   routine's generic class or function: of a Z3 sort of its own, of which
   nothing is known, not even that its `=` is reflexive, since it may be
   Real's (docs/proposals/static-contracts.md, Generic routines and
   classes)."
  [sort]
  (when (and (vector? sort) (= :tparam (first sort))) (second sort)))

(defn- fn-kind
  "[arity result-kind] when SORT is [:fn arity result-kind], a function
   value: of a Z3 sort of its own, |Fn|, of which nothing is known."
  [sort]
  (when (and (vector? sort) (= :fn (first sort))) [(second sort) (nth sort 2 nil)]))

(defn tparam-sort-name
  "The Z3 sort of the values of the type parameter N."
  [n]
  (str "|T:" n "|"))

(defn- opt-kind
  "K, when SORT is [:opt k], a value that may be nil, of a type `?T` whose
   values are of kind k: an Integer's, a Boolean's, a String's, a Char's or
   a type parameter's (an object that may be nil is [:ref C :nil]). Z3
   holds one as a value of a datatype of its own, nil or some value of k
   (opt-declarations)."
  [sort]
  (when (and (vector? sort) (= :opt (first sort))) (second sort)))

(defn- opt-tag
  "The name of the datatype of the values that may be nil of kind K, in
   the names of its sort and its parts: a Char is a String to Z3."
  [k]
  (if-let [n (tparam k)]
    (str "T:" n)
    ({:int "Int" :bool "Bool" :str "String" :char "String"} k)))

(defn- none-of
  "Nil, as a value of SORT, [:opt k]."
  [sort]
  (str "|none:" (opt-tag (opt-kind sort)) "|"))

(defn- some-of
  "TERM, a value of kind (opt-kind SORT), as one of SORT."
  [sort term]
  (str "(|some:" (opt-tag (opt-kind sort)) "| " term ")"))

(defn- value-in
  "The value TERM, of SORT, holds where it is not nil: anything where it
   is, which is never so where a run reads it, since the type checker
   lets a program read it only where it is not nil."
  [sort term]
  (str "(|val:" (opt-tag (opt-kind sort)) "| " term ")"))

(defn- nil-test
  "Whether TERM, of SORT, [:opt k], is nil."
  [sort term]
  (str "(= " term " " (none-of sort) ")"))

(defn opt-declarations
  "The datatypes the Z3 script TEXT names a part of, declared: of each
   kind's values that may be nil, nil or some value of it."
  [text]
  (for [tag (sort (distinct (map second (re-seq #"\|(?:Opt|none|some|val):(Int|Bool|String|T:[^|]+)\|" text))))
        :let [base (if (str/starts-with? tag "T:") (tparam-sort-name (subs tag 2)) tag)]]
    (str "(declare-datatypes ((|Opt:" tag "| 0)) (((|none:" tag "|) (|some:" tag "| (|val:" tag "| " base ")))))")))

(defn tparam-eq-name
  "The Z3 function that is `=` on the values of the type parameter N."
  [n]
  (str "|eq:" n "|"))

(defn generic?
  "Whether a sort of the type parameters' is part of K."
  [k]
  (boolean (some tparam (tree-seq vector? seq k))))

(defn- array-kind
  "K, when SORT is [:array k], an array of values of kind k."
  [sort]
  (when (and (vector? sort) (= :array (first sort))) (second sort)))

(defn- map-kind?
  "Whether SORT is [:map k v], a Map with keys of kind k and values of
   kind v."
  [sort]
  (and (vector? sort) (= :map (first sort))))

(defn- set-kind?
  "Whether SORT is [:set k], a Set of values of kind k."
  [sort]
  (and (vector? sort) (= :set (first sort))))

(defn- collection?
  "Whether SORT is a Map's or a Set's."
  [sort]
  (or (map-kind? sort) (set-kind? sort)))

(defn- reference?
  "Whether a value of SORT is a reference to what may change, an array, a
   map or a set, whose `=` compares what they hold."
  [sort]
  (boolean (or (array-kind sort) (collection? sort))))

(defn- ref-class
  "C, when SORT is [:ref C], an object of the program's class C, or [:ref
   C :nil], one that may be nil (`?C`)."
  [sort]
  (when (and (vector? sort) (= :ref (first sort))) (second sort)))

(defn- compatible?
  "Whether a value of sort SORT can be held where KIND is: of that sort, or
   an object, or nil, where an object is; or a function value of the same
   arity; or nil, or a value of kind k, where one of [:opt k] is, or one of
   [:opt k] where one of k is, which the type checker allows only where it
   is not nil (conform). (The type checker has checked the classes and
   types.)"
  [kind sort]
  (or (= kind sort)
      (and (ref-class kind) (or (ref-class sort) (= :nil sort)))
      (and (fn-kind kind) (fn-kind sort) (= (first (fn-kind kind)) (first (fn-kind sort))))
      (and (opt-kind kind) (or (= :nil sort) (= (opt-kind kind) sort)))
      (and (opt-kind sort) (= kind (opt-kind sort)))))

(defn- conform
  "E, a value, as one of KIND where it is held: nil, or a value of kind k,
   as one of [:opt k]; one of [:opt k] as its value, where one of k is,
   which the type checker allows only where it is not nil. Else E."
  [kind e]
  (let [s (:sort e)]
    (cond
      (or (nil? kind) (nil? (:term e)) (:opaque e) (= kind s)) e
      (and (opt-kind kind) (= :nil s)) (assoc e :sort kind :term (none-of kind))
      (and (opt-kind kind) (= (opt-kind kind) s)) (assoc e :sort kind :term (some-of kind (:term e)))
      (and (opt-kind s) (= kind (opt-kind s))) (assoc e :sort kind :term (value-in s (:term e)))
      :else e)))

(defn- unwrap
  "E, of [:opt k], as its value, of k: where an operation, a feature or a
   condition reads it, which the type checker allows only where it is not
   nil. Else E."
  [e]
  (if (and (opt-kind (:sort e)) (:term e) (not (:opaque e)))
    (conform (opt-kind (:sort e)) e)
    e))

(defn- conform-args
  "ARGS, as ROUTINE's parameters hold them (conform)."
  [routine args]
  (if (= (count args) (count (:params routine)))
    (mapv (fn [p a] (conform (:kind p) a)) (:params routine) args)
    args))

(def ^:dynamic ^:private *field-kinds*
  "While a routine's obligations are made, {heap name kind} of the fields
   followed in it."
  {})

(def ^:dynamic ^:private *collection-kinds*
  "While a routine's obligations are made, {tag kind} of the maps and sets
   followed in it (kind-tag)."
  {})

(defn- sort-name
  "SORT as Z3's: an array is a reference, an Int; what the arrays of
   element kind k hold, [:elems k], maps each to its contents, [:contents
   k], a map from position to element; :lengths maps each to its length."
  [sort]
  (if (vector? sort)
    (case (first sort)
      (:array :ref :map :set) "Int"
      :contents (str "(Array Int " (sort-name (second sort)) ")")
      :elems (str "(Array Int (Array Int " (sort-name (second sort)) "))")
      :field (str "(Array Int " (sort-name (second sort)) ")")
      ;; of a map or set kind ck: which keys one holds, and each's value
      :keyset (str "(Array " (sort-name (second (second sort))) " Bool)")
      :keysets (str "(Array Int " (sort-name [:keyset (second sort)]) ")")
      :valmap (let [[_ k v] (second sort)] (str "(Array " (sort-name k) " " (sort-name v) ")"))
      :valmaps (str "(Array Int " (sort-name [:valmap (second sort)]) ")")
      ;; a position for each key of a set of kind ck
      :positions (str "(Array " (sort-name (second (second sort))) " Int)")
      :tparam (tparam-sort-name (second sort))
      :opt (str "|Opt:" (opt-tag (second sort)) "|")
      :fn "|Fn|")
    ({:int "Int" :bool "Bool" :str "String" :char "String" :real "Float64" :lengths "(Array Int Int)" :nil "Int"
      :big "Int"} sort)))

(defn- value-facts
  "What holds of every value TERM of kind KIND: an Integer fits in 64 bits,
   a String in Java's limit, a Char is one character."
  [kind term]
  (cond
    ;; an attached object is never nil: the type checker sees to it that a
    ;; field of one is set before it is read
    (and (ref-class kind) (= 2 (count kind))) [(str "(not (= " term " 0))")]
    ;; what holds of its value, where it is not nil
    (opt-kind kind) (for [f (value-facts (opt-kind kind) (value-in kind term))]
                      (str "(=> (not " (nil-test kind term) ") " f ")"))
    :else (case kind
            :int [(str "(int64 " term ")")]
            :str [(smt/string-length-limit term)]
            :char [(str "(= (str.len " term ") 1)")]
            [])))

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
;; not followed; :fresh, a counter; :heap, what the arrays hold (see Arrays);
;; :refs, {k [term]}, every array of kind k known so far. And, fixed:
;; :contracts, {function name routine} of the free functions whose contracts
;; calls may use; :changes?, whether a call node may change something;
;; :chaotic, true when nothing an array holds can be known at any point
;; (see obligations).
;;
;; A state ST is {:store {name term} :sorts {name sort} :path term}; a store
;; holds only the variables followed.

(defn- fresh!
  "A new value of SORT nothing is known of, but what ORIGIN says: where it
   came from, {:opaque node}, {:unfollowed statement}, {:call name},
   {:loop node :name n :invariant? b}, the value of n after some passes of
   a loop, {:element name}, an element an `across` gives, or {:changed
   node}, what the arrays hold after NODE may have changed them. With no
   ORIGIN, a value that hides nothing: a new array."
  [ctx sort origin]
  (let [n (str "nex#" (swap! (:fresh ctx) inc))
        sym (smt/symbol-for n)]
    (swap! (:decls ctx) assoc n sort)
    (when origin (swap! (:origins ctx) assoc sym origin))
    (when-let [k (array-kind sort)]
      (swap! (:refs ctx) update k (fnil conj []) sym))
    (when (collection? sort)
      (swap! (:refs ctx) update sort (fnil conj []) sym))
    {:sort sort :term sym}))

(defn- int-op?
  "Whether NODE is an arithmetic operation the type checker found to be on
   Integers, or a call of a feature that may raise of an Integer or a
   String, whose kind it gives, :int or :str (nex.typechecker/*int-ops*)."
  [ctx node]
  (when-let [^java.util.IdentityHashMap ops (:int-ops (:routine ctx))]
    (.get ops node)))

(defn- int-operand
  "E, an operand of an operation on Integers: itself when it is translated,
   else a fresh Integer that says where it came from, so that what the
   operation may raise is still an obligation, unknown, with that as the
   reason, and is never dropped."
  [ctx e part]
  (let [e (unwrap e)]
    (if (and (= :int (:sort e)) (:term e) (not (:opaque e)))
      e
      (fresh! ctx :int {:opaque (or (:opaque e) part)}))))

(declare assume!)

(defn- real-named
  "E, a value whose term does something with a Real, a comparison's or a
   conversion's: as a fresh value of its sort, defined to be that term by a
   fact of its own. A path condition, or another term, then names it, not
   floating point: where the goal reads no Real, the definition is left out
   (nex.prove/query), and the rest is told what it would be if the Real
   were not followed. Inside a quantifier's body, where a value made would
   stop the quantifier being followed, E as it is."
  [ctx e]
  (if (or (:quantified? ctx) (not (:term e)) (:opaque e))
    e
    (let [v (fresh! ctx (:sort e) nil)]
      (assume! ctx "true" (str "(= " (:term v) " " (:term e) ")"))
      (assoc e :term (:term v)))))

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
  (let [origins @(:origins ctx)
        decls @(:decls ctx)]
    (into {} (keep (fn [sym]
                     (let [o (get origins sym)]
                       (when (and (:loop o)
                                  (#{:int :bool :str :char :real :big} (get decls (subs sym 1 (dec (count sym))))))
                         [(subs sym 1 (dec (count sym))) (select-keys o [:name :at])]))))
          (distinct (re-seq #"\|nex#\d+\|" term)))))

(defn- assume!
  "Record that TERM holds where GUARD does."
  [ctx guard term]
  (when-not (= "true" (implies guard term))
    (swap! (:assumes ctx) conj (implies guard term))))

(defn- inherited-info
  "INFO, of an obligation of a clause a routine inherits (as-inherited),
   with :from, the class the clause is written in, and what it names in the
   routine's own parameters, as Nex names them when it runs."
  [{:keys [from from-params params]} info]
  (let [own #(when % (:condition (first (contracts/rename-params [{:condition %}] from-params params))))]
    (cond-> (assoc info :from from :node (own (:node info)))
      (:clause info) (update :clause own))))

(defn- oblige!
  "Record an obligation that GOAL holds where GUARD does, with what is
   known so far, and from then on assume it: code after it runs only where
   it held. INFO says what it is (:kind, :node, ...)."
  [ctx guard goal info]
  (swap! (:obligations ctx) conj
         (cond-> (assoc (if-let [i (:inherited ctx)] (inherited-info i info) info)
                        :guard guard :goal goal :assumes @(:assumes ctx)
                        ;; ghost code's, which a run never checks (nex.ghost)
                        :ghost? (boolean (or (:ghost? info) (:ghost ctx)))
                        :origins (origins-in ctx goal)
                        :loop-values (loop-values ctx (str guard " " goal))
                        ;; a part of an expression may have no line of its own
                        :line (or (when-not (:inherited ctx) (:dbg/line (:node info))) @(:line ctx)))
           @(:phase ctx) (assoc :phase @(:phase ctx))))
  (assume! ctx guard goal))

(defn- oblige-only!
  "As oblige!, but GOAL is not assumed after it: code after it runs where
   it did not hold too, as after a lemma's call, whose precondition a run
   does not check."
  [ctx guard goal info]
  (let [assumes @(:assumes ctx)]
    (oblige! ctx guard goal info)
    (reset! (:assumes ctx) assumes)))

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
;; Arrays
;;
;; An array is a reference: an Int that says which array it is, so that two
;; names may name one array. What the arrays of element kind k hold is a
;; variable of the state, named "#elems:k", a map from each array to its
;; contents, a map from position to element; their lengths are another,
;; "#length:k". These "heap" variables are in a state's :store with the
;; others, so that `if`, loops and `old` treat them as they treat the
;; others. Changing an array gives them new values, so a change made
;; through one name is seen through every other. A new array is a new
;; reference, unlike every array known so far: it did not exist before.
;;
;; While an expression is translated, the heap variables are in the
;; context's :heap atom: the order of what an expression changes is the
;; program's, left to right, but for a call's target and arguments, whose
;; order the backends differ on (call-with-target). A statement takes them
;; from its state and puts them back (with-heap).
;;
;; A call that may change something (:changes?) makes what every array
;; holds unknown; one that changes nothing does not, nor does `get`.

(declare expression)

;; Exact arithmetic in contracts (nex.exact): an operation in a clause whose
;; parent takes its exact value does not raise when it does not fit in 64
;; bits, so it has no overflow obligation, and in :assume mode gives no
;; such fact (which would claim more than a run checks). Where its value is
;; used as an Integer it must fit, as before. Z3's integers are exact.

(def ^:private ^:dynamic *exact-operand*
  "The node whose parent, being translated, takes its exact value."
  nil)

(defn- exact-value?
  "Whether NODE, being translated, may give an Integer outside 64 bits."
  [node]
  (and (exact/marked? node) (identical? *exact-operand* node)))

(defn- operand-expression
  "CHILD's value, an operand of PARENT: an exact one when PARENT is marked."
  [ctx st parent child guard mode]
  (if (exact/marked? parent)
    (binding [*exact-operand* child] (expression ctx st child guard mode))
    (expression ctx st child guard mode)))

(defn- with-opaque [result & parts]
  (if-let [o (some :opaque parts)] (assoc result :opaque o) result))

(declare kind-tag)

(defn- elems-name [k] (str "#elems:" (kind-tag k)))
(defn- length-name [k] (str "#length:" (kind-tag k)))

(defn- kind-tag
  "The kind K in a word, for the name of a heap variable."
  [k]
  (cond
    (keyword? k) (name k)
    (tparam k) (str "tparam-" (tparam k))
    (fn-kind k) "fn"
    (array-kind k) (str "array-" (name (array-kind k)))
    (ref-class k) (str "ref-" (ref-class k))
    (map-kind? k) (str "map-" (kind-tag (second k)) "-" (kind-tag (nth k 2)))
    (set-kind? k) (str "set-" (kind-tag (second k)))))

(defn- keys-name [ck] (str "#keys:" (kind-tag ck)))
(defn- vals-name [ck] (str "#vals:" (kind-tag ck)))
(defn- size-name [ck] (str "#size:" (kind-tag ck)))

(defn heap-name?
  "Whether NAME is one of the heap variables, not a variable of the
   program."
  [name]
  (and (string? name) (str/starts-with? name "#")))

(defn- field-heap-name
  "The heap variable of the field F declared in class C: a map from each
   object to its value of F."
  [c f]
  (str "#field:" c "." f))

(defn- field-heap-name? [name]
  (str/starts-with? name "#field:"))

(defn- field-key
  "[class field] of the heap variable NAME of a field: the class with no
   type arguments, so that `Box[Integer].value` and `Box.value` are one
   field seen two ways, which what changes one changes."
  [name]
  (let [s (subs name 7)
        i (str/last-index-of s ".")]
    [(first (str/split (subs s 0 i) #"\[" 2)) (subs s (inc i))]))

(defn- views
  "The heap variables, of HEAP-NAMES, of the field whose heap variable is
   HN: each view of it (field-key)."
  [heap-names hn]
  (let [k (field-key hn)]
    (filter #(and (field-heap-name? %) (= k (field-key %))) heap-names)))

(defn field-name
  "The field whose heap variable is NAME, as `C.f`: nil when NAME is no
   field's."
  [name]
  (when (and (string? name) (field-heap-name? name)) (subs name 7)))

(defn- heap-sort [name]
  (cond
    (str/starts-with? name "#elems:") [:elems (let [tag (subs name 7)]
                                                (if (str/starts-with? tag "tparam-")
                                                  [:tparam (subs tag 7)]
                                                  (keyword tag)))]
    (field-heap-name? name) [:field (get *field-kinds* name)]
    (str/starts-with? name "#keys:") [:keysets (get *collection-kinds* (subs name 6))]
    (str/starts-with? name "#vals:") [:valmaps (get *collection-kinds* (subs name 6))]
    :else :lengths))

(defn- heap-of
  "The heap variables of state ST, {name term}."
  [st]
  (into {} (filter (comp heap-name? key)) (:store st)))

(defn- with-heap
  "Run F, with the context's heap ST's: [what it returns, ST with the heap
   it left]."
  [ctx st f]
  (reset! (:heap ctx) (heap-of st))
  (let [v (f)]
    [v (update st :store merge @(:heap ctx))]))

(defn- in-state
  "Run F with the context's heap ST's: for a condition, which changes no
   array (a routine where one may is :chaotic)."
  [ctx st f]
  (reset! (:heap ctx) (heap-of st))
  (f))

(declare writes?)

(defn- assigns-field?
  "Whether NODES may assign a field of an object: `o.f := v`, or `f := v`
   where f is the name of a field of a class of the program."
  [ctx nodes]
  (let [fields (into #{} (mapcat (comp keys :fields val)) (:classes ctx))]
    (boolean (some (fn [n] (and (map? n)
                                (or (= :member-assign (:type n))
                                    (and (= :assign (:type n)) (contains? fields (:target n))))))
                   (tree-seq coll? seq nodes)))))

(defn- changes?
  "Whether the call or `create` NODE may change something, an array
   among them. What a `fn` literal does is the routine's it is written in,
   not the call's it is given to, though the call may run it: so a call
   with one that may change an array may too."
  [ctx node]
  (or ((or (:changes? ctx) (constantly true)) node)
      (boolean (some #(and (map? %) (= :anonymous-function (:type %))
                           (or (writes? ctx (dissoc % :type) false)
                               (assigns-field? ctx (dissoc % :type))))
                     (:args node)))))

(defn- fresh-heap!
  "Forget what every array holds and how long it is, and every field of
   every object: NODE may have changed them."
  [ctx node]
  (doseq [n (keys @(:heap ctx))]
    (swap! (:heap ctx) assoc n (:term (fresh! ctx (heap-sort n) {:changed node :name n})))))

(defn- followed?
  "Whether arrays of element kind K are followed in this routine."
  [ctx k]
  (contains? @(:heap ctx) (elems-name k)))

(def ^:private array-writers
  "The features that change an array, a map or a set."
  #{"set" "add" "add_at" "remove" "put"})

(def ^:private array-makers
  "The features that make a new array, map or set."
  #{"reverse" "clone" "take" "drop" "concat" "sort" "slice" "take_last" "drop_last"
    "keys" "values" "to_array" "union" "difference" "intersection" "symmetric_difference"})

(defn- writes?
  "Whether running NODES (expressions or statements) may change what an
   array holds, or, with MAKES?, make a new one: as far as can be told
   before they are translated, erring towards yes. A `fn` literal's body
   runs only when it is called."
  [ctx nodes makes?]
  (letfn [(walk [n]
            (cond
              (map? n) (case (:type n)
                         :anonymous-function false
                         :array-literal (or makes? (boolean (some walk (:elements n))))
                         (:map-literal :set-literal)
                         (or makes? (boolean (some walk (vals (dissoc n :type)))))
                         :create (or makes? (changes? ctx n) (boolean (some walk (:args n))))
                         :call (or (contains? array-writers (:method n))
                                   (and makes? (contains? array-makers (:method n)))
                                   (and (not (contains? array-makers (:method n))) (changes? ctx n))
                                   (boolean (some walk (vals n))))
                         (boolean (some walk (vals n))))
              (sequential? n) (boolean (some walk n))
              :else false))]
    (walk nodes)))

(defn- length-of
  "The length of the array R, of element kind K, as NODE reads it where
   GUARD holds: only there is the heap one the program reaches, so only
   there is the length one an array can have."
  [ctx k r node guard]
  (let [t (if (:chaotic ctx)
            (:term (fresh! ctx :int {:opaque node}))
            (str "(select " (get @(:heap ctx) (length-name k)) " " r ")"))]
    (assume! ctx guard (str "(<= 0 " t " " max-length ")"))
    t))

(defn- contents-of
  "What the array R, of element kind K, holds, as NODE reads it."
  [ctx k r node]
  (if (:chaotic ctx)
    (:term (fresh! ctx [:contents k] {:opaque node}))
    (str "(select " (get @(:heap ctx) (elems-name k)) " " r ")")))

(defn- write!
  "The array R, of element kind K, now holds CONTENTS, and is LEN long
   (either nil: as before)."
  [ctx k r contents len]
  (when-not (:chaotic ctx)
    (when contents
      (swap! (:heap ctx) update (elems-name k) #(str "(store " % " " r " " contents ")")))
    (when len
      (swap! (:heap ctx) update (length-name k) #(str "(store " % " " r " " len ")")))))

(defn- allocate!
  "A new array of element kind K, LEN long, holding CONTENTS."
  [ctx k len contents]
  (let [others (get @(:refs ctx) k)
        r (:term (fresh! ctx [:array k] nil))]
    (doseq [o others]
      (assume! ctx "true" (str "(not (= " r " " o "))")))
    (write! ctx k r contents len)
    {:sort [:array k] :term r}))

(defn- known-object!
  "Note R, a term of sort SORT, as an object that exists: a new one is not
   it."
  [ctx sort r]
  (when (ref-class sort)
    (swap! (:objects ctx) conj r)))

(declare class-chain class-of class-id base-of)

(defn- node-kind
  "The kind of what the `create` NODE makes, as the type checker found it:
   of a generic class, which instance (nex.typechecker/*node-kinds*)."
  [ctx node]
  (when-let [^java.util.IdentityHashMap m (:node-kinds (:routine ctx))]
    (.get m node)))

(defn- new-object!
  "A new object of class C: not nil, and none of those that exist. Each
   field followed is a value nothing is known of yet, whatever was known of
   the maps before: an object Z3 may make the same is one that did not
   exist."
  [ctx c]
  (let [r (:term (fresh! ctx [:ref c] nil))]
    (doseq [o @(:objects ctx)]
      (assume! ctx "true" (str "(not (= " r " " o "))")))
    (doseq [hn (keys @(:heap ctx))
            :when (and (field-heap-name? hn)
                       (some #(str/starts-with? hn (str "#field:" % ".")) (class-chain ctx c)))
            :let [k (get *field-kinds* hn)
                  v (:term (fresh! ctx k nil))]]
      (swap! (:heap ctx) update hn #(str "(store " % " " r " " v ")")))
    (assume! ctx "true" (str "(= " (class-of ctx r) " " (class-id ctx (base-of ctx c)) ")"))
    (known-object! ctx [:ref c] r)
    {:sort [:ref c] :term r}))

(defn- class-chain
  "The class C and each class it inherits from, C first."
  [ctx c]
  (loop [todo [c] seen []]
    (if-let [x (first todo)]
      (if (some #{x} seen)
        (recur (rest todo) seen)
        (recur (concat (rest todo) (get-in (:classes ctx) [x :parents])) (conj seen x)))
      seen)))

(defn- field-of
  "[heap name, kind] of the field F of an object of class C, when it is one
   followed in this routine."
  [ctx c f]
  (some (fn [d]
          (when (contains? (get-in (:classes ctx) [d :fields]) f)
            (let [n (field-heap-name d f)]
              (when (contains? @(:heap ctx) n) [n (get *field-kinds* n)]))))
        (class-chain ctx c)))

(defn- declared-field?
  "Whether F is a field of class C, followed or not."
  [ctx c f]
  (some #(contains? (get-in (:classes ctx) [% :fields]) f) (class-chain ctx c)))

(defn- read-field
  "The field whose heap variable is N, of kind K, of the object R, as NODE
   reads it where GUARD holds."
  [ctx n k r node guard]
  (let [t (if (:chaotic ctx)
            (:term (fresh! ctx k {:opaque node}))
            (str "(select " (get @(:heap ctx) n) " " r ")"))]
    (doseq [f (value-facts k t)] (assume! ctx guard f))
    (when-let [ek (array-kind k)]
      (swap! (:refs ctx) update ek (fnil conj []) t))
    (known-object! ctx k t)
    {:sort k :term t}))

(declare views)

(defn- write-field!
  "The object R's field whose heap variable is N now holds V. Every other
   view of the field (views), as of another instance of its generic class,
   is unknown at R: it is the same field."
  [ctx n r v]
  (when-not (:chaotic ctx)
    (swap! (:heap ctx) update n #(str "(store " % " " r " " v ")"))
    (doseq [hn (views (keys @(:heap ctx)) n) :when (not= hn n)]
      (let [w (:term (fresh! ctx (get *field-kinds* hn) {:changed n :name hn :one? true}))]
        (swap! (:heap ctx) update hn #(str "(store " % " " r " " w ")"))))))

(defn- base-of
  "The class C is an instance of, `Box` of `Box[Integer]`; C itself when it
   is none."
  [ctx c]
  (or (get-in (:classes ctx) [c :instance-of]) c))

(declare substitute)

(defn- as-instance
  "[class routine]: ROUTINE, of a class, as an object of class C has it.
   Where C is, or inherits from, an instance of the generic class whose
   code ROUTINE is, such as `Box[Integer]`, that instance, and ROUTINE with
   the class's type parameters replaced by the instance's type arguments:
   its contract is read of those. Else ROUTINE's own class, and ROUTINE."
  [ctx c routine]
  (let [d (:class routine)
        inst (when (and d c)
               (some #(when (and (not= % d) (= d (base-of ctx %))) %) (class-chain ctx c)))]
    (if-not inst
      [d routine]
      (let [b (get-in (:classes ctx) [inst :bindings])
            sub (partial substitute b)]
        [inst (-> routine
                  (update :params (fn [ps] (mapv #(update % :kind sub) ps)))
                  (update :result #(when % (sub %)))
                  (update :locals #(when % (into {} (for [[n k] %] [n (sub k)])))))]))))

(def ^:private classes-name
  "The variable that maps each object to its class's number (class-id): a
   map, since an object's class never changes."
  "#classes")

(defn- class-id
  "The number of the class C, not an instance of a generic class: its place
   among the program's classes, from 1."
  [ctx c]
  (inc (.indexOf ^java.util.List (vec (sort (remove #(get-in (:classes ctx) [% :instance-of])
                                                     (keys (:classes ctx)))))
                 c)))

(defn- class-of
  "The number of the class of the object R (class-id)."
  [ctx r]
  (swap! (:decls ctx) assoc classes-name [:field :int])
  (str "(select " (smt/symbol-for classes-name) " " r ")"))

(defn- exact-classes
  "The classes an object of class C may be exactly of: each class that is
   C's class or is below it, but a deferred one, which has no objects of
   its own, and an instance of a generic class, whose objects are of the
   class."
  [ctx c]
  (let [b (base-of ctx c)]
    (sort (for [[d info] (:classes ctx)
                :when (and (not (:instance-of info)) (not (:deferred? info))
                           (some #{b} (class-chain ctx d)))]
            d))))

(defn- is-a
  "The term: the object R, not nil, is of class C or one below it."
  [ctx c r]
  (let [cl (class-of ctx r)]
    (conj-all (cons (str "(not (= " r " 0))")
                    [(let [ds (exact-classes ctx c)]
                       (case (count ds)
                         0 "false"
                         1 (str "(= " cl " " (class-id ctx (first ds)) ")")
                         (str "(or " (str/join " " (map #(str "(= " cl " " (class-id ctx %) ")") ds)) ")")))]))))

(defn- below?
  "Whether an object of class D may be one of class C: C is D or a class D
   inherits from. Of an instance C of a generic class B, also a class below
   B that names no instance of it: a generic class, such as `Sub[T]`
   inheriting from `B[T]`, which an object of C may be an instance of."
  [ctx c d]
  (let [chain (class-chain ctx d)
        b (base-of ctx c)]
    (boolean
     (or (some #{c} chain)
         ;; (B itself is not one: its instance C stands for it)
         (and (not= b c) (not= b d) (some #{b} chain)
              (not (some #(and (not= % b) (= b (base-of ctx %))) chain)))))))

(defn- class-routine
  "The routine named M that an object of class C has, as Nex looks it up:
   C's own, or that of the first parent that has one, each parent's whole
   ancestry before the next parent. From the routines of KIND (:method or
   :constructor) of the program, (:routines ctx)."
  [ctx kind c m]
  (letfn [(find-in [seen c]
            (when-not (contains? seen c)
              (or (get-in (:routines ctx) [kind c m])
                  (some #(find-in (conj seen c) %) (get-in (:classes ctx) [c :parents])))))]
    (find-in #{} c)))

(defn- used-as
  "The class that says which routine named M, of ARITY, an object of class D
   runs when it is used as one of class C: D, or, where D inherits the name
   ambiguously, the first class on the way to its C part that does not
   (nex.clashes/view-path)."
  [ctx c d m arity]
  (let [same? #(= (base-of ctx %1) (base-of ctx %2))
        ambiguous? (fn [d] (contains? (get-in (:classes ctx) [d :ambiguous]) [m arity]))
        way (fn way [seen d]
              (cond
                (same? c d) [d]
                (contains? seen d) nil
                :else (some #(when-let [w (way (conj seen d) %)] (into [d] w))
                            (get-in (:classes ctx) [d :parents]))))]
    (if (ambiguous? d)
      (let [w (way #{} d)]
        (or (first (remove ambiguous? w)) d))
      d)))

(defn- deferred-routine?
  "Whether the routine named M that class C has, as Nex looks it up, is a
   deferred one, for which there is nothing in (:routines ctx)."
  [ctx c m]
  (letfn [(find-in [seen c]
            (when-not (contains? seen c)
              (if (contains? (get-in (:classes ctx) [c :routines]) m)
                (if (get-in (:routines ctx) [:method c m]) :body :deferred)
                (some #(find-in (conj seen c) %) (get-in (:classes ctx) [c :parents])))))]
    (= :deferred (find-in #{} c))))

(defn- replaced?
  "Whether an object of class C may have, in place of ROUTINE, the one named
   M that C has, one that does not inherit its contract: where a class below
   C has it from another parent, that is not below ROUTINE's class. Nex does
   not check ROUTINE's contract there."
  [ctx c m routine]
  (let [bases (fn [d] (set (map #(base-of ctx %) (class-chain ctx d))))
        rc (base-of ctx (:class routine))]
    (boolean
     (some (fn [[d info]]
             (when (and (not (:deferred? info)) (below? ctx c d))
               (let [part (used-as ctx c d m (count (:params routine)))
                     r (class-routine ctx :method part m)]
                 (or (and r (not (contains? (bases (:class r)) rc)))
                     ;; deferred there: D's own stands in, whichever it is
                     (and (not= part d) (deferred-routine? ctx part m))
                     (some #(contains? (get-in (:classes ctx) [% :fields]) m) (class-chain ctx part))))))
           (:classes ctx)))))

(defn- redeclared-as-field?
  "Whether a class of the program that inherits from C redeclares its
   query M as a field, whose reads check no postcondition."
  [ctx c m]
  (let [c (base-of ctx c)]
    (some (fn [[d info]]
            (and (not= d c) (contains? (:fields info) m)
                 (some #{c} (class-chain ctx d))))
          (:classes ctx))))

(defn- own-routine?
  "Whether an object of class C has a routine named M, deferred or not."
  [ctx c m]
  (some #(contains? (get-in (:classes ctx) [% :routines]) m) (class-chain ctx c)))

(defn- redefined?
  "Whether a class of the program other than C, that inherits from it,
   redefines its routine M."
  [ctx c m]
  ;; of an instance, its class's: what is below it is below its class
  (let [c (base-of ctx c)]
    (some (fn [[d info]]
            (and (not= d c) (contains? (:routines info) m)
                 (some #{c} (class-chain ctx d))))
          (:classes ctx))))

;; ---------------------------------------------------------------------------
;; What a routine may change (docs/proposals/static-contracts.md, step 11.3)
;;
;; A summary is a set of effects: :all, anything; :arrays, what any array
;; holds and how long it is; or [:field heap-name role], the field whose
;; heap variable is heap-name, of the object ROLE says: :this, [:param i]
;; (the routine's i-th parameter, which it does not assign), or :any.

(declare assigned-names)

(defn- normal-summary
  "SUMMARY with what a larger effect in it covers left out."
  [summary]
  (if (contains? summary :all)
    #{:all}
    (let [anywhere (set (keep (fn [e] (when (and (vector? e) (= :any (nth e 2))) (second e))) summary))]
      (set (remove (fn [e] (and (vector? e) (not= :any (nth e 2)) (contains? anywhere (second e))))
                   summary)))))

(defn- fn-literal-writes?
  "Whether a `fn` written in place among the arguments of NODE may change
   something when it is called."
  [ctx node]
  (boolean (some #(and (map? %) (= :anonymous-function (:type %))
                       (or (writes? ctx (dissoc % :type) false)
                           (assigns-field? ctx (dissoc % :type))))
                 (:args node))))

(declare summary-of routine-key generic?)

(defn- may-be-value?
  "Whether the `fn` literal or free function R may be a value of a function
   type of SIG ({:arity n :params kinds}): of that arity, and each
   parameter of a kind that fits, where both are known and are values, not
   objects, of which a parameter may take a subclass's."
  [{:keys [arity params]} r]
  (and (= arity (count (:params r)))
       (every? (fn [[want have]]
                 (or (nil? want) (nil? have) (ref-class want) (ref-class have)
                     (generic? want) (generic? have) (= want have)))
               (map vector (or params (repeat arity nil)) (map :kind (:params r))))))

(defn- function-values-summary
  "What a call of a function value of SIG (may-be-value?) may change: what
   any `fn` literal (:closures) or free function of the program that may be
   such a value may change, of any object: a `fn` written in a routine of a
   class may change the fields of the object it was written for. A program
   is checked whole, so they are all known."
  [ctx sig]
  (if (nil? (:closures ctx))
    ;; the `fn` literals are not known
    #{:all}
    (let [fits (concat (filter #(may-be-value? sig %) (:closures ctx))
                       (filter #(and (may-be-value? sig %) (not (:lemma? %))) (vals (:contracts ctx))))]
      (normal-summary
       (set (for [e (summary-of ctx fits)]
              (if (vector? e) [:field (second e) :any] e)))))))

(defn- leaf-summary
  "What the call or `create` NODE may change, when what it runs is no
   routine of the program: from what the type checker found it does (its
   :effect-of). A command of an array, a map or a set changes them; of a
   cursor or a Map_Entry, nothing followed; anything else, anything."
  ([ctx node] (leaf-summary ctx node false))
  ([ctx node routines-counted?]
  (cond
    ;; the cursor of an `across` over `lo |..| hi`, which the walker makes:
    ;; an interval is two Integers, already evaluated (interval-value), and
    ;; its cursor changes nothing followed
    (and (= "cursor" (:method node)) (= :interval (:type (:target node)))) #{}
    (not (changes? ctx node)) #{}
    (fn-literal-writes? ctx node) #{:all}
    ;; equals, hash, compare or to_string, which collections call by
    ;; themselves, may change something
    (:implicit? ctx) #{:all}
    :else
    (let [e (when-let [f (:effect-of ctx)] (f node))
          ;; calls of the program's routines, when the caller counted them
          counted? (fn [[k x y]]
                     (case k
                       ;; a routine of that name, which the caller counted for
                       ;; every class that has one
                       :method (and (contains? (:classes ctx) x) (= y (:method node)))
                       ;; those of the call's arguments, each a call of its own
                       :function (contains? (:contracts ctx) x)
                       :constructor (some? (get-in (:routines ctx) [:constructor x y]))
                       false))
          calls (if routines-counted? (remove counted? (:calls e)) (:calls e))]
      (cond
        ;; a call of a function value: what any that fits may change
        (:function-value e) (function-values-summary ctx (:function-value e))
        (or (nil? e) (seq calls)) #{:all}
        (and routines-counted? (empty? (:changes e))) #{}
        (empty? (:changes e)) #{:all}
        :else
        (normal-summary
         (set (for [r (:changes e)]
                (if-let [[_ t] (re-matches #"calls \S+ on an? (\S+)" r)]
                  (cond (#{"Array" "Map" "Set"} t) :arrays
                        (#{"Map_Entry" "Cursor" "ArrayCursor" "StringCursor" "MapCursor" "SetCursor"} t) nil
                        :else :all)
                  :all)))))))))

(defn- versions
  "The routines that may run for a call of the method M of an object of
   class C: for each class that is C or inherits from it, each routine named
   M it declares or inherits, from any parent, so that which one Nex picks
   does not matter. A deferred class has no objects of its own, so it adds
   none; a deferred routine has no body, so it is none. A class that has
   none recorded adds {:missing true}, whose summary is anything."
  [ctx c m]
  (vec (distinct
        (mapcat (fn [[d info]]
                  (when (and (below? ctx c d) (not (:deferred? info)))
                    (let [rs (keep #(get-in (:routines ctx) [:method % m]) (class-chain ctx d))]
                      (if (seq rs) rs [{:kind :method :class d :name m :missing true}]))))
                (:classes ctx)))))

(declare parent-routine parent-call? synthetic?)

(defn- constructor-of
  "The constructor named M that `create C.M` runs: C's, or the nearest one
   C inherits."
  [ctx c m]
  (when m (some #(get-in (:routines ctx) [:constructor % m]) (class-chain ctx c))))

(defn- routine-key [r] [(:kind r) (:class r) (:name r)])

(defn- summary-of
  "The summary of each of ROUTINES, united, from (:summaries ctx): anything
   for one it has none of."
  [ctx routines]
  (normal-summary
   (reduce (fn [acc r] (into acc (if (:missing r) #{:all} (get (:summaries ctx) (routine-key r) #{:all}))))
           #{} routines)))

(defn- declaring-class
  "The class among C and those it inherits from that declares the field F."
  [ctx c f]
  (some #(when (contains? (get-in (:classes ctx) [% :fields]) f) %) (class-chain ctx c)))

(defn- body-summary
  "What NODES, written in routine R, may change: the fields they assign,
   and what the calls among them may change, as the summaries in
   (:summaries ctx) say."
  [ctx r nodes]
  (let [c (cond (#{:method :constructor} (:kind r)) (:class r)
                ;; a `fn`'s: of the routine it is written in
                (= :closure (:kind r)) (:enclosing r))
        assigned (assigned-names nodes)
        locals (or (:locals r) {})
        params (vec (map :name (:params r)))
        local? (fn [n] (or (contains? locals n) (some #{n} params) (= "result" n)))
        role (fn [node]
               (cond
                 (= :this (:type node)) :this
                 :else (let [n (if (string? node) node (ranges/bound-name node))
                             i (when n (first (keep-indexed (fn [i p] (when (= n p) i)) params)))]
                         (if (and i (not (contains? assigned n))) [:param i] :any))))
        class-of (fn [node]
                   ;; the class of the object NODE is, as declared: of `this`, a
                   ;; parameter, a local, or a field of `this`
                   (cond
                     (= :this (:type node)) c
                     :else (let [n (if (string? node) node (ranges/bound-name node))
                                 k (cond
                                     (nil? n) nil
                                     (local? n) (or (some #(when (= n (:name %)) (:kind %)) (:params r)) (get locals n))
                                     :else (when-let [d (and c (declaring-class ctx c n))]
                                             (get-in (:classes ctx) [d :fields n])))]
                             (ref-class k))))
        mapped (fn [summary recv args]
                 ;; the callee's effects, said of the caller's objects
                 (set (keep (fn [e]
                              (if-not (vector? e)
                                e
                                (let [[_ hn at] e]
                                  (cond
                                    (= :this at) (when-not (= :new recv) [:field hn (or recv :any)])
                                    (vector? at) [:field hn (if-let [a (get args (second at))] (role a) :any)]
                                    :else e))))
                            summary)))
        call-effects (fn [node]
                       (let [t (:target node)
                             m (:method node)
                             args (vec (:args node))]
                         (cond
                           ;; `super.m` or `Parent.m`: that routine, on this object,
                           ;; whatever the type checker says (it does not count
                           ;; what a constructor assigns of its own object)
                           (and c (parent-routine ctx c node))
                           (into (mapped (summary-of ctx [(second (parent-routine ctx c node))]) :this args)
                                 (when (fn-literal-writes? ctx node) #{:all}))
                           (and c (parent-call? ctx c node)) #{:all}
                           (not (changes? ctx node)) #{}
                           (fn-literal-writes? ctx node) #{:all}
                           ;; a routine of this object
                           (and (nil? t) c (not (local? m)) (own-routine? ctx c m))
                           (mapped (summary-of ctx (versions ctx c m)) :this args)
                           (and (nil? t) (get (:contracts ctx) m))
                           (mapped (summary-of ctx [(get (:contracts ctx) m)]) :any args)
                           (nil? t) (leaf-summary ctx node)
                           :else
                           (let [rc (class-of t)]
                             (cond
                               (and rc (own-routine? ctx rc m))
                               (mapped (summary-of ctx (versions ctx rc m)) (role t) args)
                               rc (leaf-summary ctx node)
                               ;; an object of a class not known here: any class's
                               ;; routine of that name, or a built-in feature
                               :else
                               (let [vs (vec (mapcat (fn [[d info]] (when (contains? (:routines info) m) (versions ctx d m)))
                                                     (:classes ctx)))]
                                 (into (if (seq vs) (mapped (summary-of ctx vs) :any args) #{})
                                       (leaf-summary ctx node (boolean (seq vs))))))))))
        effects (fn [node]
                  (case (:type node)
                    :assign (let [t (:target node)]
                              (if-let [d (and (string? t) c (not (local? t)) (declaring-class ctx c t))]
                                #{[:field (field-heap-name d t) :this]}
                                #{}))
                    :member-assign (let [o (:object node)
                                         f (:field node)]
                                     (if-let [d (some-> (class-of o) (#(declaring-class ctx % f)))]
                                       #{[:field (field-heap-name d f) (role o)]}
                                       (set (for [[d info] (:classes ctx) :when (contains? (:fields info) f)]
                                              [:field (field-heap-name d f) :any]))))
                    :create (let [k (constructor-of ctx (:class-name node) (:constructor node))]
                              (cond
                                (not (changes? ctx node)) #{}
                                k (mapped (summary-of ctx [k]) :new (vec (:args node)))
                                :else (leaf-summary ctx node)))
                    :call (call-effects node)
                    :identifier (if (and c (not (local? (:name node))) (own-routine? ctx c (:name node)))
                                  (call-effects {:type :call :method (:name node) :args []})
                                  #{})
                    #{}))]
    (normal-summary
     (reduce into #{} (map effects (filter map? (tree-seq coll? seq nodes)))))))

(defn- forget!
  "Forget what SUMMARY says NODE may change. RECV is the term of the object
   the routine runs on, for its :this effects; ARGS, its arguments,
   translated, for its [:param i] effects. A field of one object is given a
   new value at that object only: (store F r v)."
  [ctx node summary recv args]
  (if (contains? summary :all)
    (fresh-heap! ctx node)
    (doseq [e summary]
      (if (= :arrays e)
        (doseq [n (keys @(:heap ctx)) :when (not (field-heap-name? n))]
          (swap! (:heap ctx) assoc n (:term (fresh! ctx (heap-sort n) {:changed node :name n}))))
        (doseq [:let [[_ hn0 at] e]
                hn (views (keys @(:heap ctx)) hn0)]
            (let [k (get *field-kinds* hn)
                  r (cond
                      (= :this at) recv
                      (vector? at) (let [a (get args (second at))]
                                     (when (and a (ref-class (:sort a)) (not (:opaque a))) (:term a))))]
              (if r
                (let [v (:term (fresh! ctx k {:changed node :name hn :one? true}))]
                  (doseq [f (value-facts k v)] (assume! ctx "true" f))
                  (known-object! ctx k v)
                  (swap! (:heap ctx) update hn #(str "(store " % " " r " " v ")")))
                (swap! (:heap ctx) assoc hn (:term (fresh! ctx (heap-sort hn) {:changed node :name hn}))))))))))

(defn- call-summary
  "What the call or `create` NODE of one of ROUTINES (those that may run
   for it) may change; of what the type checker found when they are none.
   For a call of a parent's routine on `this` (PARENT?), the routine's
   summary, whatever the type checker says: it does not count what a
   constructor assigns of its own object."
  ([ctx node routines] (call-summary ctx node routines false))
  ([ctx node routines parent?]
  (cond
    (and parent? (seq routines)) (cond-> (summary-of ctx routines)
                                   (fn-literal-writes? ctx node) (conj :all))
    (not (changes? ctx node)) #{}
    (fn-literal-writes? ctx node) #{:all}
    (seq routines) (summary-of ctx routines)
    :else (leaf-summary ctx node))))

(defn summaries
  "{routine-key summary} for each of ROUTINES (nex.typechecker/record-routine!),
   what it may change, worked out from its body and those of the routines
   it calls, until nothing changes. OPTS as for obligations, with :routines
   {kind {class {name routine}}} and :classes."
  [routines opts]
  (let [ctx (assoc opts
                   :contracts (into {} (keep (fn [r] (when (= :function (:kind r)) [(:name r) r]))) routines))]
    (loop [cur (into {} (map (fn [r] [(routine-key r) #{}])) routines)
           n 0]
      (let [nxt (into {} (map (fn [r] [(routine-key r)
                                       (body-summary (assoc ctx :summaries cur) r [(:body r) (:rescue r)])]))
                      routines)]
        (cond
          (= nxt cur) cur
          (> n 40) (into {} (map (fn [r] [(routine-key r) #{:all}])) routines)
          :else (recur nxt (inc n)))))))

;; ---------------------------------------------------------------------------
;; Class invariants (docs/proposals/static-contracts.md, step 11.4)
;;
;; Nex checks an object's invariant when `create` makes it, and on entry to
;; and exit from each qualified call (`a.m`, `this.m`); not for an
;; unqualified one (`m`, `super.m`, `Parent.m`), unless made in a `fn`, and
;; not for any call made while an invariant is being checked.

(defn- invariant-of
  "The clauses of the invariant of class C: its own and those of every
   class it inherits from, each with the :class that declares it. What an
   object of class C, or of any class below it, holds where it is checked."
  [ctx c]
  (let [chain (class-chain ctx c)
        ;; a generic class an instance of which is in the chain is read as
        ;; that instance, whose fields are of its type arguments' kinds
        shadowed? (fn [d] (some #(and (not= % d) (= d (base-of ctx %))) chain))]
    (vec (distinct (for [d chain
                         :when (not (shadowed? d))
                         cl (get-in (:classes ctx) [d :invariant])]
                     (assoc cl :class d))))))

(defn- invariant-below
  "The clauses Nex may check on an object of class C: of C's invariant, and
   of the invariant of every class below it, which the object may be of."
  [ctx c]
  ;; not of another instance of a generic class, whose clauses are its
  ;; class's, which is below C too
  (vec (distinct (mapcat (fn [[d info]] (when (and (below? ctx c d) (or (= c d) (not (:instance-of info))))
                                          (invariant-of ctx d)))
                         (:classes ctx)))))

(defn- parent-routine
  "For the call NODE in the code of class C, `super.m(...)` or
   `Parent.m(...)`, which runs on `this` the routine (or constructor) of
   that class itself, whatever the object is: that routine, as
   [class routine]. nil for any other call."
  [ctx c node]
  (let [t (:target node)
        m (:method node)
        p (cond
            (and (map? t) (= :super (:type t)))
            (let [ps (get-in (:classes ctx) [c :parents])] (when (= 1 (count ps)) (first ps)))
            (and (string? t) c (not= t c) (some #{t} (class-chain ctx c))) t)]
    (when p
      (if-let [k (constructor-of ctx p m)]
        [(:class k) k]
        (when-let [r (class-routine ctx :method p m)] [(:class r) r])))))

(defn- parent-call?
  "Whether NODE, in the code of class C, calls a routine of a class above it
   on `this`: `super.m(...)` or `Parent.m(...)`."
  [ctx c node]
  (let [t (:target node)]
    (boolean (or (and (map? t) (= :super (:type t)))
                 (and (string? t) c (not= t c) (some #{t} (class-chain ctx c)))))))

(defn call-names
  "Of ROUTINES (nex.typechecker/record-routine!) and the program's CLASSES:
   {:bare names :qualified names :validating names}, the names of the
   routines a class's code calls unqualified somewhere (outside a `fn`), of
   those it calls qualified, and of every routine a class invariant's
   clause may reach, at any depth, whose calls check no invariant."
  [routines classes]
  (let [method-names (into #{} (mapcat (comp :routines val)) classes)
        parts (fn [r] [(:require r) (:ensure r) (:body r) (:rescue r)])
        ;; a `fn`'s body is left out: an unqualified call there is checked
        walk (fn walk [x]
               (cond
                 (and (map? x) (= :anonymous-function (:type x))) []
                 (map? x) (cons x (mapcat walk (vals x)))
                 (coll? x) (mapcat walk x)
                 :else []))
        in-class (filter #(#{:method :constructor} (:kind %)) routines)
        nodes (mapcat #(walk (parts %)) in-class)
        all-nodes (tree-seq coll? seq (map parts in-class))
        bare (set (keep (fn [n]
                          (case (:type n)
                            :call (when (or (nil? (:target n)) (map? (:target n)) (string? (:target n)))
                                    (when (or (nil? (:target n)) (= :super (:type (:target n)))
                                              (and (string? (:target n)) (contains? classes (:target n))))
                                      (:method n)))
                            :identifier (when (contains? method-names (:name n)) (:name n))
                            nil))
                        nodes))
        qualified (set (keep (fn [n] (when (and (map? n) (= :call (:type n)) (:target n)
                                                (not (= :super (:type (:target n))))
                                                (not (and (string? (:target n)) (contains? classes (:target n)))))
                                       (:method n)))
                             all-nodes))
        ;; bare calls in a `fn` are checked, as qualified ones are
        qualified (into qualified
                        (for [n all-nodes
                              :when (and (map? n) (= :anonymous-function (:type n)))
                              m (tree-seq coll? seq n)
                              :when (and (map? m) (= :call (:type m)) (nil? (:target m)))]
                          (:method m)))
        by-name (group-by :name routines)
        names-in (fn [x] (set (keep (fn [n] (when (map? n)
                                              (case (:type n)
                                                :call (:method n)
                                                :identifier (:name n)
                                                nil)))
                                    (tree-seq coll? seq x))))
        validating (loop [todo (names-in (map :invariant (vals classes))) seen #{}]
                     (if-let [n (first todo)]
                       (if (contains? seen n)
                         (recur (disj todo n) seen)
                         (recur (into (disj todo n) (names-in (map parts (get by-name n)))) (conj seen n)))
                       seen))]
    {:bare bare :qualified qualified :validating validating}))

(declare expression bool-or-fresh)

(defn- invariant!
  "Of the object OBJ (a term), of class C, the clauses CLAUSES of an
   invariant, where GUARD holds: in MODE :assume, assumed; in :check,
   obligations of KIND, at NODE (the call before which Nex checks it), or
   at each clause when NODE is nil. A clause is translated as Nex checks it:
   with `this` the object, and checking no invariant for the calls it
   makes. Its own operations are obligations too where it is one. nil."
  [ctx obj c clauses guard mode kind node]
  (doseq [cl clauses]
    (let [d (:class cl)
          vctx (assoc ctx :validating true :class d :locals {} :inlining (:inlining ctx))
          st {:store {"this" obj} :sorts {"this" [:ref d]} :path guard :old {"this" obj}}
          e (if (= :check mode)
              (bool-or-fresh vctx st (:condition cl) guard :check)
              (expression vctx st (:condition cl) guard :assume))]
      (cond
        ;; a clause with a part nex verify does not follow is unknown at
        ;; every call: noted once, and an obligation only where a routine ends
        (and (= :check mode) (= :call-invariant kind) (:opaque e))
        (swap! (:unchecked-clauses ctx) conj [d (or (:label cl) (str "line " (:dbg/line (:condition cl))))])
        (= :check mode)
        (oblige! ctx guard (:term e)
                 {:kind kind :node (or node (:condition cl)) :clause (:condition cl)
                  :label (:label cl) :class d :opaque (:opaque e)})
        :else
        (when (and (= :bool (:sort e)) (not (:opaque e)))
          (assume! ctx guard (:term e)))))))

(defn- empty-contents [k]
  (str "((as const (Array Int " (sort-name k) ")) " (default-value k) ")"))

(defn- shifted
  "The contents whose element at each position j is ELEMENT's (a term over
   |#j|)."
  [element]
  (str "(lambda ((|#j| Int)) " element ")"))

(defn- array-literal
  "NODE, `[a, b, ...]`, a new array, of element kind KIND when it is `[]`."
  [ctx st node guard mode kind]
  (let [es (mapv #(expression ctx st % guard mode) (:elements node))
        k (or kind (some #(when (#{:int :bool :str :char :real} (:sort %)) (:sort %)) es))]
    (if (and k (followed? ctx k) (every? #(or (nil? (:sort %)) (= k (:sort %))) es))
      (let [terms (mapv #(if (= k (:sort %)) (:term %) (:term (fresh! ctx k {:opaque node}))) es)]
        (apply with-opaque
               (allocate! ctx k (str (count terms))
                          (reduce (fn [c [i t]] (str "(store " c " " i " " t ")"))
                                  (empty-contents k) (map-indexed vector terms)))
               es))
      {:opaque node})))

(defn- empty-array? [node]
  (and (map? node) (= :array-literal (:type node)) (empty? (:elements node))))

(defn- array-feature
  "NODE, a call of a feature of the array S (translated), of element kind
   K, with its arguments translated to AS, as Z3's: nil when it is not one
   of those followed. A position outside the array raises: an obligation
   (:index)."
  [ctx {:keys [method] :as node} s k as guard mode]
  (let [r (:term s)
        term-of (fn [i sort]
                  (let [e (get as i)]
                    (if (and (= sort (:sort e)) (:term e))
                      (:term e)
                      (:term (fresh! ctx sort {:opaque (or (:opaque e) (get (:args node) i))})))))
        value (fn [sort term] (apply with-opaque {:sort sort :term term} s as))
        void {:sort :void :term "true"}
        n (delay (length-of ctx k r node guard))
        c (delay (contents-of ctx k r node))
        within (fn [goal] (check! ctx mode guard goal {:kind :index :node node :in :array}))
        clamp (fn [a] (str "(ite (<= " a " 0) 0 (ite (>= " a " " @n ") " @n " " a "))"))]
    (case [method (count as)]
      ["length" 0] (value :int @n)
      ["is_empty" 0] (value :bool (str "(= " @n " 0)"))
      ["get" 1] (let [i (term-of 0 :int)]
                  (within (str "(and (<= 0 " i ") (< " i " " @n "))"))
                  (let [v (str "(select " @c " " i ")")]
                    ;; only where the read runs: a value stored on another
                    ;; path may not be one
                    (doseq [f (value-facts k v)] (assume! ctx guard f))
                    (value k v)))
      ["set" 2] (let [i (term-of 0 :int) v (term-of 1 k)]
                  (within (str "(and (<= 0 " i ") (< " i " " @n "))"))
                  (write! ctx k r (str "(store " @c " " i " " v ")") nil)
                  void)
      ["add" 1] (let [v (term-of 0 k)]
                  (write! ctx k r (str "(store " @c " " @n " " v ")") (str "(+ " @n " 1)"))
                  void)
      ["add_at" 2] (let [i (term-of 0 :int) v (term-of 1 k)]
                     (within (str "(and (<= 0 " i ") (<= " i " " @n "))"))
                     (write! ctx k r (shifted (str "(ite (< |#j| " i ") (select " @c " |#j|) (ite (= |#j| " i ") "
                                                   v " (select " @c " (- |#j| 1))))"))
                             (str "(+ " @n " 1)"))
                     void)
      ["remove" 1] (let [i (term-of 0 :int)]
                     (within (str "(and (<= 0 " i ") (< " i " " @n "))"))
                     (write! ctx k r (shifted (str "(ite (< |#j| " i ") (select " @c " |#j|) (select " @c " (+ |#j| 1)))"))
                             (str "(- " @n " 1)"))
                     void)
      ["reverse" 0] (value [:array k] (:term (allocate! ctx k @n (shifted (str "(select " @c " (- (- " @n " 1) |#j|))")))))
      ["clone" 0] (value [:array k] (:term (allocate! ctx k @n @c)))
      ["sort" 0] (value [:array k] (:term (allocate! ctx k @n (:term (fresh! ctx [:contents k] nil)))))
      ["take" 1] (let [a (term-of 0 :int)]
                   (value [:array k] (:term (allocate! ctx k (clamp a) @c))))
      ["drop" 1] (let [a (term-of 0 :int) m (clamp a)]
                   (value [:array k] (:term (allocate! ctx k (str "(- " @n " " m ")")
                                                       (shifted (str "(select " @c " (+ |#j| " m "))"))))))
      ["slice" 2] (let [a (term-of 0 :int) b (term-of 1 :int)
                        ;; a negative position counts from the end
                        from-end (fn [x] (clamp (str "(ite (< " x " 0) (+ " @n " " x ") " x ")")))
                        from (from-end a) to (from-end b)]
                    (within (str "(<= " from " " to ")"))
                    (value [:array k] (:term (allocate! ctx k (str "(- " to " " from ")")
                                                        (shifted (str "(select " @c " (+ |#j| " from "))"))))))
      ["concat" 1] (when (= [:array k] (:sort (first as)))
                     (let [r2 (:term (first as))
                           n2 (length-of ctx k r2 node guard)
                           c2 (contents-of ctx k r2 node)]
                       (value [:array k] (:term (allocate! ctx k (str "(+ " @n " " n2 ")")
                                                           (shifted (str "(ite (< |#j| " @n ") (select " @c " |#j|) (select "
                                                                         c2 " (- |#j| " @n ")))")))))))
      nil)))

;; ---------------------------------------------------------------------------
;; Maps and sets
;;
;; A map or a set is a reference too, as an array is (docs/proposals/
;; static-contracts.md, Stage C). Of each kind ck followed, [:map k v] or
;; [:set k], three heap variables say what they hold: "#keys:ck", which
;; keys each holds, a map from key to Boolean; "#vals:ck", for a map, each
;; key's value; and "#size:ck", how many keys each holds. Keys are of
;; kinds whose `=` is Z3's, so a key is one Z3 can tell apart. A map's `get`
;; of a key it lacks raises: an obligation (:key). What holds of every map
;; and set is assumed where its size is read: it is from 0 to Java's limit,
;; and 0 exactly when it holds no key.

(defn- followed-collection?
  "Whether maps or sets of kind CK are followed in this routine."
  [ctx ck]
  (contains? @(:heap ctx) (keys-name ck)))

(defn- no-keys [ck]
  (str "((as const " (sort-name [:keyset ck]) ") false)"))

(defn- keys-of
  "Which keys the map or set R, of kind CK, holds, as NODE reads it."
  [ctx ck r node]
  (if (:chaotic ctx)
    (:term (fresh! ctx [:keyset ck] {:opaque node}))
    (str "(select " (get @(:heap ctx) (keys-name ck)) " " r ")")))

(defn- vals-of
  "Each key's value in the map R, of kind CK, as NODE reads it."
  [ctx ck r node]
  (if (:chaotic ctx)
    (:term (fresh! ctx [:valmap ck] {:opaque node}))
    (str "(select " (get @(:heap ctx) (vals-name ck)) " " r ")")))

(defn- size-of
  "How many keys the map or set R, of kind CK, holds, as NODE reads it
   where GUARD holds: from 0 to Java's limit, and 0 exactly when it holds
   none."
  [ctx ck r node guard]
  (if (:chaotic ctx)
    (let [t (:term (fresh! ctx :int {:opaque node}))]
      (assume! ctx guard (str "(<= 0 " t " " max-length ")"))
      t)
    (let [t (str "(select " (get @(:heap ctx) (size-name ck)) " " r ")")]
      (assume! ctx guard (str "(and (<= 0 " t " " max-length ") (= (= " t " 0) (= "
                              (keys-of ctx ck r node) " " (no-keys ck) ")))"))
      t)))

(defn- write-collection!
  "The map or set R, of kind CK, now holds the keys KEYS, with the values
   VALS, and SIZE of them (each nil: as before)."
  [ctx ck r keys vals size]
  (when-not (:chaotic ctx)
    (doseq [[n t] [[(keys-name ck) keys] [(vals-name ck) vals] [(size-name ck) size]]
            :when t]
      (swap! (:heap ctx) update n #(str "(store " % " " r " " t ")")))))

(defn- allocate-collection!
  "A new map or set of kind CK, holding KEYS, with VALS, SIZE of them."
  [ctx ck keys vals size]
  (let [others (get @(:refs ctx) ck)
        r (:term (fresh! ctx ck nil))]
    (doseq [o others]
      (assume! ctx "true" (str "(not (= " r " " o "))")))
    (write-collection! ctx ck r keys (when (map-kind? ck) vals) size)
    {:sort ck :term r}))

(defn- empty-collection!
  "A new empty map or set of kind CK."
  [ctx ck]
  (allocate-collection! ctx ck (no-keys ck)
                        (when (map-kind? ck)
                          (let [v (nth ck 2)]
                            (str "((as const " (sort-name [:valmap ck]) ") "
                                 (if (keyword? v) (default-value v) "0") ")")))
                        "0"))

(defn- with-key
  "After KEY is put in what holds KEYS, SIZE of them: [keys size]."
  [keys size key]
  [(str "(store " keys " " key " true)")
   (str "(ite (select " keys " " key ") " size " (+ " size " 1))")])

(defn- without-key
  "After KEY is taken out of what holds KEYS, SIZE of them: [keys size]."
  [keys size key]
  [(str "(store " keys " " key " false)")
   (str "(ite (select " keys " " key ") (- " size " 1) " size ")")])

(defn- collection-literal
  "NODE, `{k: v, ...}` or `#{a, b, ...}`, a new map or set, of kind CK
   when given (else of its keys' and values' kinds)."
  [ctx st node guard mode ck]
  (let [map? (= :map-literal (:type node))
        pairs (if map?
                (mapv (fn [e] [(expression ctx st (:key e) guard mode) (expression ctx st (:value e) guard mode)])
                      (:entries node))
                (mapv (fn [e] [(expression ctx st e guard mode) nil]) (:elements node)))
        [k0 v0] (first pairs)
        ck (or ck (when (and k0 (#{:int :bool :str :char} (:sort k0)))
                    (if map?
                      (when (#{:int :bool :str :char :real} (:sort v0)) [:map (:sort k0) (:sort v0)])
                      [:set (:sort k0)])))
        parts (mapcat identity pairs)]
    (if (and ck (followed-collection? ctx ck)
             (every? (fn [[k v]] (and (= (second ck) (:sort k)) (:term k)
                                      (or (not map?) (and (:term v) (compatible? (nth ck 2) (:sort v))))))
                     pairs))
      (let [e (empty-collection! ctx ck)
            [keys vals size] (reduce (fn [[keys vals size] [k v]]
                                       (let [[keys' size'] (with-key keys size (:term k))]
                                         [keys' (when vals (str "(store " vals " " (:term k) " " (:term v) ")")) size']))
                                     [(no-keys ck)
                                      (when map? (str "(select " (get @(:heap ctx) (vals-name ck)) " " (:term e) ")"))
                                      "0"]
                                     pairs)]
        (write-collection! ctx ck (:term e) keys vals size)
        (apply with-opaque e (remove nil? parts)))
      (apply with-opaque {:opaque node} (remove nil? parts)))))

(defn- empty-collection-node?
  "Whether NODE makes an empty map or set: `{}`, `#{}`, or `create Map[K,
   V]` or `create Set[T]` with no constructor."
  [node]
  (and (map? node)
       (or (and (= :map-literal (:type node)) (empty? (:entries node)))
           (and (= :set-literal (:type node)) (empty? (:elements node)))
           (and (= :create (:type node)) (#{"Map" "Set"} (:class-name node))
                (nil? (:constructor node)) (empty? (:args node))))))

(defn- elements-in
  "That each of the first N elements of the array contents C is a key of
   KEYS."
  [c n keys]
  (str "(forall ((|#j| Int)) (=> (and (<= 0 |#j|) (< |#j| " n ")) (select " keys " (select " c " |#j|))))"))

(defn- collection-feature
  "NODE, a call of a feature of the map or set S (translated), of kind CK,
   with its arguments translated to AS, as Z3's: nil when it is not one of
   those followed. A map's `get` of a key it lacks raises: an obligation
   (:key)."
  [ctx {:keys [method] :as node} s ck as guard mode]
  (let [r (:term s)
        k (second ck)
        vk (when (map-kind? ck) (nth ck 2))
        term-of (fn [i sort]
                  (let [e (conform sort (get as i))]
                    (if (and (:term e) (compatible? sort (:sort e)) (not= :nil (:sort e)))
                      (:term e)
                      (:term (fresh! ctx sort {:opaque (or (:opaque e) (get (:args node) i))})))))
        value (fn [sort term] (apply with-opaque {:sort sort :term term} s as))
        void {:sort :void :term "true"}
        n (delay (size-of ctx ck r node guard))
        ks (delay (keys-of ctx ck r node))
        vs (delay (vals-of ctx ck r node))
        read-value (fn [v]
                     (doseq [f (value-facts vk v)] (assume! ctx guard f))
                     (known-object! ctx vk v)
                     (value vk v))
        ;; a new array of kind ak, N long. That each element is a key is
        ;; not said: as a quantifier over every question after it, it can
        ;; cost Z3 seconds a question.
        listed (fn [ak]
                 (when (and (#{:int :bool :str :char :real} ak) (followed? ctx ak))
                   (value [:array ak] (:term (allocate! ctx ak @n (:term (fresh! ctx [:contents ak] nil)))))))
        other (fn []
                ;; another set of the same kind: what it holds, and how many
                (let [o (first as)]
                  (when (and (= ck (:sort o)) (:term o) (not (:opaque o)))
                    [(keys-of ctx ck (:term o) node) (size-of ctx ck (:term o) node guard)])))
        combined (fn [keys bounds]
                   (let [e (allocate-collection! ctx ck keys nil nil)
                         m (size-of ctx ck (:term e) node guard)]
                     (assume! ctx guard (bounds m))
                     (value ck (:term e))))]
    (case [(if vk :map :set) method (count as)]
      ([:map "size" 0] [:set "size" 0]) (value :int @n)
      ([:map "is_empty" 0] [:set "is_empty" 0]) (value :bool (str "(= " @n " 0)"))
      ([:map "contains_key" 1] [:set "contains" 1]) (value :bool (str "(select " @ks " " (term-of 0 k) ")"))
      [:map "get" 1] (let [key (term-of 0 k)]
                       (check! ctx mode guard (str "(select " @ks " " key ")") {:kind :key :node node})
                       (read-value (str "(select " @vs " " key ")")))
      [:map "try_get" 2] (let [key (term-of 0 k) d (term-of 1 vk)]
                           (read-value (str "(ite (select " @ks " " key ") (select " @vs " " key ") " d ")")))
      ([:map "set" 2] [:map "put" 2]) (let [key (term-of 0 k) v (term-of 1 vk)
                                            [keys size] (with-key @ks @n key)]
                                        (write-collection! ctx ck r keys (str "(store " @vs " " key " " v ")") size)
                                        void)
      [:set "add" 1] (let [[keys size] (with-key @ks @n (term-of 0 k))]
                       (write-collection! ctx ck r keys nil size)
                       void)
      ([:map "remove" 1] [:set "remove" 1]) (let [[keys size] (without-key @ks @n (term-of 0 k))]
                                              (write-collection! ctx ck r keys nil size)
                                              void)
      [:map "keys" 0] (listed k)
      [:map "values" 0] (listed vk)
      [:set "to_array" 0] (listed k)
      ;; a deep copy: values that are references are new ones
      ([:map "clone" 0] [:set "clone" 0])
      (value ck (:term (allocate-collection! ctx ck @ks
                                             (when vk (if (keyword? vk) @vs (:term (fresh! ctx [:valmap ck] nil))))
                                             @n)))
      [:set "union" 1] (when-let [[ok on] (other)]
                         (combined (str "(lambda ((|#e| " (sort-name k) ")) (or (select " @ks " |#e|) (select " ok " |#e|)))")
                                   #(str "(and (<= " @n " " % ") (<= " on " " % ") (<= " % " (+ " @n " " on ")))")))
      [:set "intersection" 1] (when-let [[ok on] (other)]
                                (combined (str "(lambda ((|#e| " (sort-name k) ")) (and (select " @ks " |#e|) (select " ok " |#e|)))")
                                          #(str "(and (<= " % " " @n ") (<= " % " " on "))")))
      [:set "difference" 1] (when-let [[ok on] (other)]
                              (combined (str "(lambda ((|#e| " (sort-name k) ")) (and (select " @ks " |#e|) (not (select " ok " |#e|))))")
                                        #(str "(and (<= " % " " @n ") (<= (- " @n " " on ") " % "))")))
      [:set "symmetric_difference" 1] (when-let [[ok on] (other)]
                                        (combined (str "(lambda ((|#e| " (sort-name k) ")) (xor (select " @ks " |#e|) (select " ok " |#e|)))")
                                                  #(str "(<= " % " (+ " @n " " on "))")))
      nil)))

;; ---------------------------------------------------------------------------
;; Expressions

(defn- bool-or-fresh
  "NODE translated as a Boolean, or else a fresh Boolean (with :opaque, the
   part not translated)."
  [ctx st node guard mode]
  (let [e (unwrap (expression ctx st node guard mode))]
    (if (= :bool (:sort e))
      e
      (assoc (fresh! ctx :bool {:opaque (or (:opaque e) node)}) :opaque (or (:opaque e) node)))))

(declare int-or-fresh)

(defn- recursion-obligation!
  "Where GUARD holds, the call NODE of ROUTINE, in the cycle of calls the
   routine being proved is in, its variant in state ST (the callee's
   parameters bound to the call's arguments) at least 0 and less than the
   routine's own where it started: an obligation, `the recursion ends`
   (docs/proposals/static-contracts.md, Termination). Not inside a routine
   being looked into (inlined), whose calls are its own proof's."
  [ctx sub-ctx st node routine guard]
  (when-let [{:keys [cycle v0]} (some-> (:recursion ctx) deref)]
    (when (and (:variant routine) (= cycle (:cycle routine)) (empty? (:inlining ctx)))
      (let [v (int-or-fresh sub-ctx st (:variant routine) guard :assume)]
        (oblige! ctx guard (str "(and (>= " (:term v) " 0) (< " (:term v) " " (:term v0) "))")
                 {:kind :recursion :node node :called (:name routine)
                  :opaque (or (:opaque v) (:opaque v0))})))))

(defn- as-inherited
  "[ctx st] to read CLAUSE in, of a postcondition of the routine whose
   PARAMS and state ST these are. A clause it inherits (:from, see
   nex.typechecker/record-routine!) names the parameters of the declaration
   it is written on: each is what the routine's own at its place is, and no
   other variable of the routine is one the clause can mean."
  [ctx st params clause]
  (if-not (:from clause)
    [ctx st]
    (let [own (mapv :name params)
          names (zipmap (:params clause) own)
          rebind (fn [m] (into (into {} (filter (fn [[n _]] (or (#{"this" "result"} n) (heap-name? n)))) m)
                               (keep (fn [[theirs ours]] (when (contains? m ours) [theirs (get m ours)])))
                               names))
          captured (or (:captured ctx) #{})
          mine (into (set own) (keys (:locals ctx)))]
      [(assoc ctx
              :locals {}
              :captured (into (set (remove #(and (mine %) (not= "result" %)) captured))
                              (keep (fn [[theirs ours]] (when (captured ours) theirs))) names)
              :inherited {:from (:from clause)
                          :from-params (mapv #(hash-map :name %) (:params clause))
                          :params params})
       (-> st (update :store rebind) (update :sorts rebind) (update :old rebind))])))

(defn- call-contract
  "Assume, where GUARD holds and the call NODE of ROUTINE with argument
   terms ARGS runs, its precondition and postcondition, its result being
   RESULT (a term, or nil). The precondition is of the arrays and objects
   as they are before the call; the postcondition, of them after it, which
   are unknown when CHANGES?. A contract that may itself change something
   is not used. For a routine of a class, ON is {:this term :class c}, the
   object it is called on, and :require? whether its precondition held
   where the call ran: not so where a redefinition may have run in its
   place, whose precondition may be weaker."
  ([ctx node routine args result guard changes?]
   (call-contract ctx node routine args result guard changes? {:require? true}))
  ([ctx node routine args result guard changes? on]
  (let [args (conform-args routine args)
        store (cond-> (into {} (map (fn [p a] [(:name p) (:term a)]) (:params routine) args))
                (:this on) (assoc "this" (:this on)))
        sorts (cond-> (into {} (map (fn [p a] [(:name p) (:sort a)]) (:params routine) args))
                (:this on) (assoc "this" [:ref (:class on)]))
        st {:store (cond-> store result (assoc "result" (:term result)))
            :sorts (cond-> sorts result (assoc "result" (:sort result)))
            :path guard
            :old (merge store @(:heap ctx))}
        sub-ctx (assoc ctx :contracts {} :class (:class on) :locals {})
        assume-all! (fn [clauses]
                      (when-not (writes? ctx (map :condition clauses) false)
                        (doseq [{:keys [condition] :as clause} clauses
                                :when condition]
                          (let [[sub-ctx st] (as-inherited sub-ctx st (:params routine) clause)
                                e (expression sub-ctx st condition guard :assume)]
                            ;; A clause with a part nothing is known of says nothing.
                            (when (and (= :bool (:sort e)) (not (:opaque e)))
                              (assume! ctx guard (:term e)))))))]
    (when (:require? on) (assume-all! (:require routine)))
    (recursion-obligation! ctx sub-ctx st node routine guard)
    (cond
      (writes? ctx (map :condition (concat (:require routine) (:ensure routine))) false) (fresh-heap! ctx node)
      ;; what the call may change, as its summary says
      (fn? changes?) (changes?)
      changes? (fresh-heap! ctx node))
    (assume-all! (:ensure routine)))))

(defn- callee-state
  "The state where a call of ROUTINE, with argument terms ARGS, starts,
   where GUARD holds: its parameters bound to them."
  [ctx routine args guard]
  (let [args (conform-args routine args)
        store (into {} (map (fn [p a] [(:name p) (:term a)]) (:params routine) args))]
    {:store store
     :sorts (into {} (map (fn [p a] [(:name p) (:sort a)]) (:params routine) args))
     :path guard
     :old (merge store @(:heap ctx))}))

(defn- callee-ctx
  "CTX, to read a free function's contract in: with the program's
   functions and their definitions, but no class, no locals, and not as a
   lemma's body, since a contract is not run there (see :total)."
  [ctx]
  (-> ctx (assoc :class nil :locals {}) (dissoc :total)))

(defn- callee-clauses
  "Each of CLAUSES, of ROUTINE's contract, read where a call of it with
   argument terms ARGS starts, where GUARD holds: [{:clause c :e e}]. A
   clause with a part not followed is the term false, and :opaque: as an
   obligation it is never proved, and it is never assumed."
  [ctx routine args guard clauses]
  (let [st (callee-state ctx routine args guard)
        sub (callee-ctx ctx)]
    (vec (for [c clauses :when (:condition c)
               :let [e (expression sub st (:condition c) guard :assume)]]
           {:clause c
            :e (if (and (= :bool (:sort e)) (:term e) (not (:opaque e)))
                 e
                 {:sort :bool :term "false" :opaque (or (:opaque e) (:condition c))})}))))

(declare fits?)

(defn- ask-precondition!
  "Where the call NODE of ROUTINE, with argument terms ARGS, is about to
   run, where GUARD holds: for each clause of its precondition nex verify
   could not prove of the call by itself (:unsettled, a set of [node
   condition]), an obligation of :kind :call-require that it holds. Asked
   before anything is assumed of the call, since what is known after it is
   known only because the clause held. Each operation in the clause that
   may raise is an obligation of the same clause too. nex.verify takes these out again: they settle the call,
   and are none of the routine's own. ON: see call-contract."
  [ctx node routine args guard mode on]
  (when (and (seq (:unsettled ctx)) (= :check mode) routine
             (not (:validating ctx)) (not (:inherited ctx)))
    (doseq [{:keys [condition from]} (:require routine)
            :when (and condition (not from) (contains? (:unsettled ctx) [node condition]))]
      (let [info {:kind :call-require :node node :clause condition}
            missing #(oblige-only! ctx guard "false" (assoc info :opaque condition))]
        (if-not (and (fits? routine args) (not (writes? ctx condition false)))
          (missing)
          (let [st (cond-> (callee-state ctx routine args guard)
                     (:this on) (assoc-in [:store "this"] (:this on))
                     (:this on) (assoc-in [:sorts "this"] [:ref (:class on)]))
                heap @(:heap ctx)
                assumes @(:assumes ctx)
                parts (atom [])
                sub (assoc ctx :contracts {} :class (:class on) :locals {} :unsettled nil
                           :obligations parts :unfollowed (atom []) :loops (atom []))
                e (bool-or-fresh sub st condition guard :check)]
            (reset! (:heap ctx) heap)
            (doseq [o @parts]
              (swap! (:obligations ctx) conj (merge o info)))
            (if (:opaque e)
              (missing)
              (oblige-only! ctx guard (:term e) info))
            (reset! (:assumes ctx) assumes)))))))

(defn- unify
  "B, the bindings {name sort} of type parameters, with those that make
   KIND, a parameter's, the sort S of its argument; nil when none do."
  [b kind s]
  (cond
    (nil? b) nil
    (tparam kind) (let [n (tparam kind)]
                    (cond
                      (or (nil? s) (#{:void :nil} s)) nil
                      (not (contains? b n)) (assoc b n s)
                      (= (get b n) s) b))
    (not (generic? kind)) b
    ;; `?T`, given a value of T, or nil, which gives T nothing
    (and (opt-kind kind) (not (opt-kind s)))
    (if (= :nil s) b (unify b (opt-kind kind) s))
    (and (vector? s) (= (count kind) (count s)) (= (first kind) (first s)))
    (reduce (fn [b [k x]] (unify b k x)) b (map vector (rest kind) (rest s)))))

(defn- substitute
  "KIND with each type parameter of B replaced by its sort."
  [b kind]
  (cond
    (tparam kind) (get b (tparam kind) kind)
    ;; `?T`, of what T now is: an object's that may be nil is [:ref C :nil]
    (opt-kind kind) (let [k (substitute b (opt-kind kind))]
                      (cond
                        (or (#{:int :bool :str :char} k) (tparam k)) [:opt k]
                        (ref-class k) [:ref (ref-class k) :nil]
                        (opt-kind k) k
                        :else [:opt k]))
    (vector? kind) (mapv #(substitute b %) kind)
    :else kind))

(defn- instantiate
  "ROUTINE, a free function, as a call with argument terms ARGS runs it:
   when it is generic, with each type parameter replaced by the sort of the
   argument that gives it, so that its contract is read of those; a
   generic one whose type parameters the arguments do not all give is
   :unfit, judged by nothing (fits?)."
  [routine args]
  (let [kinds (cons (:result routine) (map :kind (:params routine)))]
    (if-not (and routine (some generic? kinds))
      routine
      (let [b (when (= (count args) (count (:params routine)))
                (reduce (fn [b [p a]] (unify b (:kind p) (:sort a)))
                        {} (map vector (:params routine) args)))
            bound? (fn [k] (every? #(contains? b %) (keep tparam (tree-seq vector? seq k))))]
        (if (and b (every? bound? kinds)
                 ;; not `?T` with T an array's, a map's or a function's
                 (not-any? (fn [k] (some #(and (opt-kind %) (nil? (opt-tag (opt-kind %))))
                                         (tree-seq vector? seq (substitute b k))))
                           (remove nil? kinds)))
          (-> routine
              (update :params (fn [ps] (mapv #(update % :kind (partial substitute b)) ps)))
              (update :result #(when % (substitute b %))))
          (assoc routine :unfit true))))))

(defn- fits?
  "Whether ARGS, translated, are of the kinds of ROUTINE's parameters."
  [routine args]
  (and routine
       (not (:unfit routine))
       (= (count args) (count (:params routine)))
       (every? (fn [[p a]] (and (:sort a) (compatible? (:kind p) (:sort a))))
               (map vector (:params routine) args))))

(defn- finish-call
  "The call NODE, its arguments translated to ARGS, run: judged by ROUTINE's
   contract when it has one that fits them. ON, for a routine of a class:
   see call-contract."
  ([ctx node routine args guard] (finish-call ctx node routine args guard {:require? true}))
  ([ctx node routine args guard on]
  (let [forget #(forget! ctx node (call-summary ctx node (or (:versions on) (when routine [routine])) (:parent? on))
                         (:this on) (vec args))]
    ;; In a lemma, which must raise nothing, a call judged by its contract
    ;; only may raise: an obligation nothing shows. Not the calls an
    ;; `across` makes of a built-in cursor, which raise nothing: `item` is
    ;; called only where `at_end` is false.
    (when (and (:total ctx)
               (not (and (nil? routine)
                         (or (:from-across node)
                             (and (synthetic? (:target node))
                                  (#{"start" "next" "at_end" "item"} (:method node)))))))
      (oblige-only! ctx guard "false" {:kind :returns :node node :called (:name routine)
                                      :because (str "nex verify cannot tell that `" (:name routine)
                                                    "` returns: it is not used as a definition")}))
    (if (fits? routine args)
      (let [result (when-let [k (:result routine)] (fresh! ctx k {:call (:name routine) :replaced? (:replaced? routine)}))]
        (when result (known-object! ctx (:sort result) (:term result)))
        (call-contract ctx node routine args result guard forget on)
        (or result {:sort :void :term "true"}))
      (do (forget)
          {:opaque node})))))

(declare inlined)

(defn- method-call
  "The call NODE of the routine M of the object THIS, of class C, its
   arguments translated to ARGS: judged by the contract of the routine an
   object of class C has. A redefinition may run in its place: its
   postcondition holds too, but its precondition may be weaker, so the
   precondition is assumed only when no class redefines the routine, and
   the routine itself is no redefinition. A query a subclass redeclares as
   a field is judged by nothing: a field's read checks no postcondition.
   Nor is a routine another parent's may stand in for (replaced?).

   A QUALIFIED call (`a.m`, `this.m`) checks the object's invariant when it
   starts, where it is an obligation in MODE :check, and when it ends, where
   it is assumed after: the clauses of C's, which hold of any object of
   class C. What is obliged is what Nex may check: the invariant of any
   class below C too. No call made while an invariant is checked checks
   one."
  ([ctx node c this m args guard] (method-call ctx node c this m args guard :check false))
  ([ctx node c this m args guard mode qualified?]
  (let [[rc routine] (as-instance ctx c (when-not (redeclared-as-field? ctx c m) (class-routine ctx :method c m)))
        replaced (and routine (replaced? ctx c m routine))
        routine (if replaced (assoc routine :require nil :ensure nil :replaced? true) routine)
        ;; the class that declares it, whose code it is: of an instance of
        ;; a generic class, that instance
        on {:this this :class (or rc c)
            :require? (and (:require-holds? routine) (not replaced) (not (redefined? ctx c m)))
            ;; what may run in its place
            :versions (versions ctx c m)}
        checked? (and qualified? (not (:validating ctx)) (some? routine))]
    ;; its own `require`, or the nearest it inherits: an override accepts
    ;; more, so either is enough
    (ask-precondition! ctx node routine args guard mode {:this this :class (or rc c)})
    (when checked?
      (if (= :check mode)
        (invariant! ctx this c (invariant-below ctx c) guard :check :call-invariant node)
        (invariant! ctx this c (invariant-of ctx c) guard :assume nil nil)))
    (let [r (or (inlined ctx node routine args guard on)
                (finish-call ctx node routine args guard on))]
      (when checked?
        (invariant! ctx this c (invariant-of ctx c) guard :assume nil nil))
      r))))

(declare statements captured-names assigned-names)

(def ^:private inline-depth
  "How many pure functions deep a call is looked inside."
  4)

(defn- lemma-of
  "Whether a bare call of a name with an arity is of a lemma of CONTRACTS:
   as nex.ghost/mark asks."
  [contracts]
  (fn [n arity]
    (let [r (get contracts n)]
      (boolean (and (:lemma? r) (= arity (count (:params r))))))))

(defn- inlined
  "The call NODE of ROUTINE, a pure free function, its arguments translated
   to ARGS, where GUARD holds: its body followed with its parameters those
   values, so that what it returns is known, and not only what its contract
   says (docs/proposals/static-contracts.md, Stage B). Its own obligations
   are its own proof's: here they are only assumed, as is its contract.
   nil when it cannot be looked inside: it is not pure, it is being looked
   inside already (it calls itself, and so is followed one level down), it
   is too deep, or its arguments do not fit. With ON ({:this :class
   :require?}, see call-contract), ROUTINE is a query of an object's, not
   redefined by any class, and the call is one that changes nothing: its
   body may read fields, which are part of the state."
  ([ctx node routine args guard] (inlined ctx node routine args guard nil))
  ([ctx node routine args guard on]
  (let [stack (or (:inlining ctx) #{})
        key (if on [(:class routine) (:name routine)] (:name routine))
        k (:result routine)
        ek (array-kind k)]
    (when (and routine (:result routine) (seq (:body routine)) (empty? (:rescue routine))
               ;; a generic one's body is of its own type parameters' sorts
               (not (some generic? (concat [(:result routine)] (map :kind (:params routine))
                                           (vals (:locals routine)))))
               (not (:unfit routine))
               ;; in a lemma, only a definition shows where a call returns
               (not (:total ctx))
               (if on
                 (:require? on)
                 ((or (:pure? ctx) (constantly false)) (:name routine)))
               (not (contains? stack key))
               (< (count stack) inline-depth)
               (fits? routine args)
               (or (nil? ek) (followed? ctx ek))
               (not (changes? ctx node)))
      (let [heap @(:heap ctx)
            ;; without its ghost code, which a run never runs: what a
            ;; follower assumes of it, no run checks (nex.ghost). No value
            ;; of the program depends on it.
            body (ghost/strip (ghost/mark (:body routine) (lemma-of (:contracts ctx))))
            names (map :name (:params routine))
            args (conform-args routine args)
            result (cond ek (:term (allocate! ctx ek "0" (empty-contents ek)))
                         (ref-class k) "0"
                         :else (default-value k))
            store (cond-> (merge @(:heap ctx) (zipmap names (map :term args)) {"result" result})
                    on (assoc "this" (:this on)))
            sub {:store store
                 :sorts (cond-> (merge (into {} (map (fn [n] [n (heap-sort n)]) (keys heap)))
                                       (zipmap names (map :sort args)) {"result" k})
                          on (assoc "this" [:ref (:class on)]))
                 :path guard
                 :old store}
            sub-ctx (assoc ctx :inlining (conj stack key)
                           :class (:class on)
                           :routine routine
                           :locals (:locals routine)
                           :captured (captured-names [body])
                           :obligations (atom []) :unfollowed (atom []) :loops (atom []))
            end (statements sub-ctx sub body)
            v {:sort k :term (get-in end [:store "result"])}]
        (reset! (:heap ctx) (heap-of end))
        ;; where the call runs, it returned: else it raised
        (assume! ctx guard (:path end))
        (if on
          (call-contract ctx node routine args v guard false on)
          (call-contract ctx node routine args v guard false))
        v)))))

(declare this-of call* constant-value constant-expression)

(defn- call
  "NODE, a call with no target: of a free function, judged by its contract,
   or, for a pure one, by what its body does; or, in a routine of a class,
   of a routine of `this`."
  [ctx st node guard mode]
  (if-let [this (and (nil? (:target node))
                     (not (contains? (:locals ctx) (:method node)))
                     (:class ctx) (own-routine? ctx (:class ctx) (:method node))
                     (this-of st))]
    ;; a routine of the class is called, not a free function of that name
    (let [args (mapv #(expression ctx st % guard mode) (:args node))]
      (apply with-opaque (method-call ctx node (:class ctx) (:term this) (:method node) args guard) args))
    (call* ctx st node guard mode)))

(defn def-symbol
  "The SMT-LIB name of the function NAME used as a definition."
  [name]
  (smt/symbol-for (str "def:" name)))

(defn- out-symbol
  "What the function NAME used as a definition gives where its
   precondition does not hold: nothing is known of it."
  [name]
  (smt/symbol-for (str "out:" name)))

(defn- returns-symbol
  "Whether the function NAME used as a definition returns, rather than
   raises, for its arguments."
  [name]
  (smt/symbol-for (str "ret:" name)))

(defn definition-heap
  "The heap variables a definition of ROUTINE takes after its parameters:
   what the arrays of each element kind of its array parameters hold, and
   how long they are, so that each use passes them as they are there, and a
   definition read before an array changes is not used after."
  [routine]
  (vec (for [k (sort-by kind-tag (distinct (keep (comp array-kind :kind) (:params routine))))
             n [(elems-name k) (length-name k)]]
         n)))

(defn- applied
  "The function SYM applied to the terms ARGS."
  [sym args]
  (if (seq args) (str "(" sym " " (str/join " " args) ")") sym))

(defn- defined-call
  "The call NODE of ROUTINE, a function used as a definition
   (docs/proposals/static-contracts.md, Functions as definitions), its
   arguments translated to ARGS: the term that applies its definition,
   which Z3 unfolds as far as a proof needs, judged by its contract too.
   Not in the proof of a routine of its own cycle of calls (:own), which
   judges such a call by its contract: that is induction. nil when it is
   not one, or its arguments do not fit."
  [ctx node routine args guard]
  (when-let [d (and routine (get (:definitions ctx) (:name routine)))]
    (let [heap (definition-heap routine)
          now @(:heap ctx)]
      (when (and (not (contains? (:own ctx) (:name routine)))
                 (fits? routine args)
                 (not-any? :opaque args)
                 ;; a definition says what it returns, not what it changes
                 (not (changes? ctx node))
                 ;; what the arrays hold here is known
                 (or (empty? heap)
                     (and (not (:chaotic ctx)) (every? #(contains? now %) heap))))
        (swap! (:defs-used ctx) conj (:name routine))
        (let [k (:result d)
              terms (concat (map :term (conform-args routine args)) (map now heap))
              v {:sort k :term (applied (def-symbol (:name routine)) terms)}]
          (doseq [f (value-facts k (:term v))] (assume! ctx "true" f))
          ;; In a lemma, which must raise nothing, that its precondition
          ;; holds and that it returns are obligations.
          (when (:total ctx)
            (doseq [{:keys [clause e]} (callee-clauses ctx routine args guard (:require routine))]
              (oblige-only! ctx guard (:term e)
                            {:kind :callee-require :node node :called (:name routine)
                             :label (:label clause) :clause (:condition clause) :opaque (:opaque e)}))
            (oblige-only! ctx guard (applied (returns-symbol (:name routine)) terms)
                          {:kind :returns :node node :called (:name routine)}))
          ;; where the call runs, it returned: else it raised
          (assume! ctx guard (applied (returns-symbol (:name routine)) terms))
          (call-contract ctx node routine args v guard false)
          v)))))

(defn- lemma-call
  "The call NODE of the lemma ROUTINE, its arguments translated to ARGS,
   where GUARD holds. A run does not run it: its arguments are evaluated,
   and nothing else. So each clause of its precondition is an obligation,
   but not assumed after it; its postcondition is assumed where its
   precondition holds; and it changes nothing
   (docs/proposals/static-contracts.md, Lemmas). Its contract is read with
   the program's functions, and their definitions, so that what it says of
   them is known."
  [ctx node routine args guard]
  (swap! (:lemmas-used ctx) conj (:name routine))
  (let [reqs (callee-clauses ctx routine args guard (:require routine))]
    (doseq [{:keys [clause e]} reqs]
      (oblige-only! ctx guard (:term e)
                    {:kind :lemma-require :node node :called (:name routine)
                     :label (:label clause) :clause (:condition clause) :opaque (:opaque e)}))
    (let [st (callee-state ctx routine args guard)]
      (recursion-obligation! ctx (callee-ctx ctx) st node routine guard))
    (let [held (conj-all (cons guard (map (comp :term :e) reqs)))]
      (when (not-any? (comp :opaque :e) reqs)
        (doseq [{:keys [e]} (callee-clauses ctx routine args guard (:ensure routine))
                :when (and (= :bool (:sort e)) (not (:opaque e)))]
          (assume! ctx held (:term e)))))
    {:sort :void :term "true"}))

(declare fn-literal?)

(defn- function-value-call
  "NODE, a call of the function value F (translated), its arguments
   translated to ARGS, where GUARD holds: it may run any `fn` literal or free
   function of the program that fits, so it may change what any of them may
   (function-values-summary), and of what it returns nothing is known. In
   a lemma or ghost code, which must end and raise nothing, it is an
   obligation nothing shows."
  [ctx node f args guard]
  (let [[_ r] (fn-kind (:sort f))]
    (when (:total ctx)
      (oblige-only! ctx guard "false" {:kind :returns :node node
                                      :because "a call of a function value may not return"}))
    (forget! ctx node (call-summary ctx node nil) nil args)
    (cond
      (= :void r) {:sort :void :term "true"}
      (nil? r) {:opaque node}
      :else (let [v (fresh! ctx r {:call "a function value"})]
              (known-object! ctx (:sort v) (:term v))
              v))))

(defn- function-value
  "A function value of the kind of the `fn` literal NODE, or of the free
   function NODE names: one nothing is known of; nil when NODE is neither."
  [ctx st node]
  (cond
    (fn-literal? node)
    (when-let [k (some #(when (= (:class-name node) (:class %)) (:fn-kind %)) (:closures ctx))]
      (fresh! ctx k nil))
    (and (= :identifier (:type node)) (not (contains? (:store st) (:name node))))
    (when-let [r (get (:contracts ctx) (:name node))]
      (when (and (seq (:params r)) (not (:lemma? r)))
        (fresh! ctx [:fn (count (:params r)) nil] nil)))))

(defn- call*
  [ctx st node guard mode]
  (let [routine (and (nil? (:target node)) (get (:contracts ctx) (:method node)))
        _ (when routine (swap! (:called ctx) conj (:name routine)))
        args (vec (map-indexed
                   (fn [i a]
                     (let [k (array-kind (:kind (get (:params routine) i)))]
                       (if (and k (not (generic? k)) (empty-array? a))
                         (array-literal ctx st a guard mode k)
                         (expression ctx st a guard mode))))
                   (:args node)))
        ;; a generic one, of the sorts its arguments give
        routine (instantiate routine args)
        ;; a local or parameter that holds a function value, `f(x)`
        f (when-let [t (get (:store st) (:method node))]
            (when (fn-kind (get (:sorts st) (:method node)))
              {:sort (get (:sorts st) (:method node)) :term t}))]
    (cond
      f (function-value-call ctx node f args guard)
      ;; a lemma is never run: never follow its body, and when its arguments
      ;; are not followed, assume nothing of it (finish-call)
      (and (:lemma? routine) (fits? routine args)) (lemma-call ctx node routine args guard)
      (:lemma? routine) (finish-call ctx node routine args guard)
      :else
      (or (ask-precondition! ctx node routine args guard mode nil)
          (defined-call ctx node routine args guard)
          (inlined ctx node routine args guard)
          (finish-call ctx node routine args guard)))))

(def ^:private string-features
  #{"index_of" "contains" "starts_with" "ends_with" "char_at" "substring"
    "to_string" "to_integer" "trim"})

(def ^:private whitespace
  "The characters Java's Character.isWhitespace holds, which `trim`
   removes (clojure.string/trim), as a Z3 regular expression."
  (str "(re.union"
       (apply str (for [[a b] [[0x9 0xd] [0x1c 0x20] [0x1680 0x1680] [0x2000 0x2006]
                               [0x2008 0x200a] [0x2028 0x2029] [0x205f 0x205f] [0x3000 0x3000]]]
                    (format " (re.range \"\\u{%x}\" \"\\u{%x}\")" a b)))
       ")"))

(defn- made!
  "The fresh value MAKE makes for KEY, made once in a routine: a String's
   `trim` or an Integer's digits are the same for the same value, and Z3
   does badly with two of them for one value. Its facts are assumed
   everywhere, being true of any value."
  [ctx key make]
  (or (get @(:made ctx) key)
      (let [v (make)]
        (swap! (:made ctx) assoc key v)
        v)))

(defn- trimmed!
  "The String T with no whitespace at either end (`trim`): a fresh String
   that T is, after whitespace and before more."
  [ctx t]
  (made! ctx [:trim t]
         (fn []
           (let [[before r after] (repeatedly 3 #(:term (fresh! ctx :str nil)))
                 ws #(str "(str.in_re " % " " whitespace ")")]
             (assume! ctx "true"
                      (str "(and (= " t " (str.++ " before " " r " " after "))"
                           " (str.in_re " before " (re.* " whitespace "))"
                           " (str.in_re " after " (re.* " whitespace "))"
                           " (or (= " r " \"\") (and (not " (ws (str "(str.at " r " 0)")) ")"
                           " (not " (ws (str "(str.at " r " (- (str.len " r ") 1))")) "))))"))
             r))))

(defn- string-feature
  "NODE, a call of a feature of the String S (translated), as Z3's: nil when
   it is not one of those followed. `char_at` and `substring` raise for a
   position outside the string: an obligation (:index)."
  [ctx {:keys [method] :as node} s as guard mode]
  (let [;; a position not translated is an Integer nothing is known of, so
        ;; that the obligation remains
        as (if (#{"char_at" "substring"} method)
             (mapv #(int-operand ctx %1 %2) as (:args node))
             as)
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
                      {:kind :index :node node :in :string})
              (value :char (str "(str.at " t " " a ")")))
          ["substring" [:int :int]]
          (do (check! ctx mode guard (str "(and (<= 0 " a ") (<= " a " " b ") (<= " b " (str.len " t ")))")
                      {:kind :index :node node :in :string})
              (value :str (str "(str.substr " t " " a " (- " b " " a "))")))
          ["to_string" []] (value :str t)
          ;; a String that is no number raises, which is not an obligation:
          ;; nex verify does not follow what is parsed
          ["to_integer" []] (do
                              ;; and a lemma must raise nothing
                              (when (and (:total ctx) (= :check mode))
                                (oblige-only! ctx guard "false" {:kind :raises :node node
                                                                 :because "nex verify does not follow what `to_integer` parses"}))
                              (value :int (str "(nex-to-integer " t ")")))
          ["trim" []] (value :str (trimmed! ctx t))
          {:opaque node})))))

(def ^:private real-functions
  "The features of a Real that give a Real Z3 has no function for: what one
   gives is a double nothing more is known of."
  #{"cbrt" "exp" "log" "log10" "log2" "power" "sin" "sinh" "cosh" "tanh" "cos" "tan"
    "asin" "acos" "atan" "atan2" "to_radians" "to_degrees" "sign" "clamp" "hypot"})

(def ^:private integer-reals
  "-2^63 and 2^63, as Z3 doubles: a Real converts to an Integer when it is
   at least the first and less than the second."
  [(smt/real-literal -9.223372036854775808E18) (smt/real-literal 9.223372036854775808E18)])

(defn- real-feature
  "NODE, a call of feature METHOD of the Real V (translated), with its
   arguments AS: as Z3's, by VALUE; nil when it is not one followed.

   `abs`, `min` and `max` are written out as the runtime computes them:
   `abs` keeps -0.0 and NaN, `min` and `max` give their target when it is
   NaN, else the smaller (larger) one, or the argument when neither is,
   so that 0.0.min(-0.0) is -0.0 and (-0.0).min(0.0) is 0.0. `sqrt` is
   IEEE's, as Java's is.

   `round`, `floor`, `ceiling` and `truncate` raise on NaN, an infinity,
   and a value with no Integer: an obligation each (:conversion), that
   the value is at least -2^63 and less than 2^63. For `round` the runtime
   checks that of the value itself, and for the others of what they round
   it to, which, the doubles near 2^63 being 1024 apart, holds just when
   it holds of the value. It is said in floating point, which Z3 decides
   at once; through Z3's reals, it gives up. The Integer each gives is
   Z3's conversion of the double rounded so, and `round` is floor(x +
   1/2), computed exactly, as Java's Math.round is: the floor, plus one
   when what is left, exact in doubles, is a half or more."
  [ctx {:keys [method] :as node} v as guard mode value]
  (let [t (:term v)
        [a] (map :term as)
        [lo hi] integer-reals
        to-int (fn [mode] (str "(sbv_to_int ((_ fp.to_sbv 64) " mode " " t "))"))
        converted (fn [term]
                    (check! ctx mode guard (str "(and (fp.geq " t " " lo ") (fp.lt " t " " hi "))")
                            {:kind :conversion :node node})
                    (real-named ctx (value :int term)))]
    (case [method (mapv :sort as)]
      ["abs" []] (value :real (str "(ite (fp.lt " t " (_ +zero 11 53)) (fp.neg " t ") " t ")"))
      ["sqrt" []] (value :real (str "(fp.sqrt RNE " t ")"))
      ["min" [:real]] (value :real (str "(ite (fp.isNaN " t ") " t " (ite (fp.lt " t " " a ") " t " " a "))"))
      ["max" [:real]] (value :real (str "(ite (fp.isNaN " t ") " t " (ite (fp.gt " t " " a ") " t " " a "))"))
      ["floor" []] (converted (to-int "RTN"))
      ["ceiling" []] (converted (to-int "RTP"))
      ["truncate" []] (converted (to-int "RTZ"))
      ["round" []] (converted (str "(+ " (to-int "RTN") " (ite (fp.geq (fp.sub RNE " t " (fp.roundToIntegral RTN " t
                                   ")) " (smt/real-literal 0.5) ") 1 0))"))
      ["to_string" []] (fresh! ctx :str {:opaque node})
      (when (real-functions method) (fresh! ctx :real {:opaque node})))))

(defn- value-feature
  "NODE, a call of a feature of the Integer, Boolean or Char V
   (translated), as Z3's: nil when it is not one of those followed. `abs`
   of the least Integer overflows: an obligation (:overflow)."
  [ctx {:keys [method] :as node} v as guard mode]
  (let [bad (some #(when (or (nil? (:sort %)) (:opaque %)) %) as)
        [a] (map :term as)
        t (:term v)
        value (fn [sort term] (apply with-opaque {:sort sort :term term} v as))]
    (if bad
      {:opaque (or (:opaque bad) node)}
      (case [(:sort v) method (mapv :sort as)]
        ;; The digits are given as facts: Z3 does not relate them to the
        ;; number well on its own. (That they are digits it knows: said
        ;; again, with how many there are, it makes Z3 slow.)
        [:int "to_string" []]
        (let [n (str "(abs " t ")")
              d (made! ctx [:digits t]
                       (fn []
                         (let [d (:term (fresh! ctx :str nil))]
                           (assume! ctx "true"
                                    (str "(and (= " d " (str.from_int " n "))"
                                         " (= (str.len " d ") (nex-digit-count " n "))"
                                         " (= (str.to_int " d ") " n "))"))
                           d)))]
          (value :str (str "(ite (>= " t " 0) " d " (str.++ \"-\" " d "))")))
        [:int "to_integer" []] (value :int t)
        [:int "abs" []] (do (when-not (exact-value? node)
                              (check! ctx mode guard (str "(int64 (abs " t "))") {:kind :overflow :node node}))
                            (value :int (str "(abs " t ")")))
        [:int "min" [:int]] (value :int (str "(ite (> " t " " a ") " a " " t ")"))
        [:int "max" [:int]] (value :int (str "(ite (< " t " " a ") " a " " t ")"))
        ;; whether the operation would not raise
        [:int "can_add" [:int]] (value :bool (str "(int64 (+ " t " " a "))"))
        [:int "can_subtract" [:int]] (value :bool (str "(int64 (- " t " " a "))"))
        [:int "can_multiply" [:int]] (value :bool (str "(int64 (* " t " " a "))"))
        [:bool "to_string" []] (value :str (str "(ite " t " \"true\" \"false\")"))
        [:char "to_string" []] (value :str t)
        [:char "to_integer" []] (value :int (str "(str.to_code " t ")"))
        ;; rounded to the nearest double, ties to even, as Java converts
        [:int "to_real" []] (value :real (str "((_ to_fp 11 53) RNE (to_real " t "))"))
        (when (= :real (:sort v))
          (real-feature ctx node v as guard mode value))))))

(declare literal-int)

(def ^:private big-power-bits
  "The most bits a Big_Integer's `power` may give: its precondition
   not_too_large (lib/math/big_integer.nex)."
  1000000)

(defn- big-power-allowed?
  "Whether Big_Integer's `power` accepts base A and exponent B, both
   known: its preconditions not_negative, fits_java and not_too_large."
  [a b]
  (let [bits (.bitLength (.abs (biginteger a)))]
    (and (>= b 0) (<= b Integer/MAX_VALUE)
         (or (<= bits 1) (<= (* (bigint b) bits) big-power-bits)))))

(defn- big-power
  "`l ^ r`, or `l.power(r)`, of the Big_Integer L and the Integer R: an
   exponent that is not negative, an obligation (:power), and one that
   keeps the result within big-power-bits (:overflow :limit?), which only
   a known base and exponent, or a base of -1, 0 or 1, can show. Its value
   is written out for a known base and exponent, and as a product for a
   known exponent up to 4; else a Big_Integer nothing is known of."
  [ctx node l r guard mode]
  (let [a (literal-int (:term l)) b (literal-int (:term r))
        t (:term l) n (:term r)]
    (check! ctx mode guard (str "(>= " n " 0)") {:kind :power :node node :requires #{"not_negative"}})
    (check! ctx mode guard
            (cond
              (and a b) (if (big-power-allowed? a b) "true" "false")
              (and a (<= -1 a 1)) (str "(<= " n " " Integer/MAX_VALUE ")")
              ;; no bits at all: 0 * bit_length
              (= 0 b) "true"
              :else (:term (fresh! ctx :bool {:opaque node})))
            {:kind :overflow :node node :limit? true :requires #{"fits_java" "not_too_large"}})
    (cond
      (and a b (big-power-allowed? a b) (<= (* (bigint b) (inc (.bitLength (.abs (biginteger a))))) 4096))
      {:sort :big :term (smt/int-literal (.pow (biginteger a) (int b)))}
      (and b (<= 0 b 4))
      {:sort :big :term (if (zero? b) "1" (str "(* " (str/join " " (repeat b t)) ")"))}
      (and a (<= -1 a 1))
      {:sort :big :term (case (long a)
                          0 (str "(ite (= " n " 0) 1 0)")
                          1 "1"
                          -1 (str "(ite (= (mod " n " 2) 0) 1 (- 1))"))}
      :else (fresh! ctx :big {:opaque node}))))

(defn- big-feature
  "NODE, a call of a feature of V, a Big_Integer (lib/math/big_integer.nex),
   as what it computes, on Z3's integers, which are exact as a Big_Integer
   is: nil when it is not one followed. Where a precondition of the
   feature may fail, an obligation: a divisor that is not zero
   (:division), a value that fits in an Integer for `to_integer`
   (:overflow), and `power`'s (big-power). METHOD, when given, is the
   feature an operator NODE stands for."
  ([ctx node v as guard mode] (big-feature ctx node (:method node) v as guard mode))
  ([ctx node method v as guard mode]
  (let [bad (some #(when (or (nil? (:sort %)) (:opaque %)) %) as)
        [a] (map :term as)
        t (:term v)
        value (fn [sort term] (apply with-opaque {:sort sort :term term} v as))
        divided (fn [op]
                  (check! ctx mode guard (str "(not (= " a " 0))") {:kind :division :node node :exact? true
                                                                     :requires #{"divisor_not_zero"}})
                  (value :big (str "(" op " " t " " a ")")))]
    (if bad
      {:opaque (or (:opaque bad) node)}
      (case [method (mapv :sort as)]
        ["plus" [:big]] (value :big (str "(+ " t " " a ")"))
        ["minus" [:big]] (value :big (str "(- " t " " a ")"))
        ["times" [:big]] (value :big (str "(* " t " " a ")"))
        ["quotient" [:big]] (divided "nex-div")
        ["remainder" [:big]] (divided "nex-mod")
        ["power" [:int]] (apply with-opaque (big-power ctx node v (first as) guard mode) v as)
        ["negated" []] (value :big (str "(- " t ")"))
        ["abs" []] (value :big (str "(abs " t ")"))
        ["sign" []] (value :int (str "(ite (> " t " 0) 1 (ite (< " t " 0) (- 1) 0))"))
        ["is_zero" []] (value :bool (str "(= " t " 0)"))
        ["fits_integer" []] (value :bool (str "(int64 " t ")"))
        ["to_integer" []] (do (check! ctx mode guard (str "(int64 " t ")") {:kind :overflow :node node
                                                                            :requires #{"fits"}})
                              (value :int t))
        ;; rounded to the nearest double, ties to even, infinite past the
        ;; largest, as BigInteger.doubleValue converts
        ["to_real" []] (value :real (str "((_ to_fp 11 53) RNE (to_real " t "))"))
        ;; its digits, however many: not nex-digit-count's, which stops at
        ;; an Integer's 19
        ["to_string" []]
        (let [n (str "(abs " t ")")
              d (made! ctx [:big-digits t]
                       (fn []
                         (let [d (:term (fresh! ctx :str nil))]
                           (assume! ctx "true" (str "(and (= " d " (str.from_int " n "))"
                                                    " (= (str.to_int " d ") " n "))"))
                           d)))]
          (value :str (str "(ite (>= " t " 0) " d " (str.++ \"-\" " d "))")))
        ["compare" [:big]] (value :int (str "(ite (< " t " " a ") (- 1) (ite (= " t " " a ") 0 1))"))
        ["equals" [:big]] (value :bool (str "(= " t " " a ")"))
        ;; what is known of these, as their postconditions say
        ["bit_length" []]
        (value :int (made! ctx [:bit-length t]
                           (fn []
                             (let [b (:term (fresh! ctx :int {:opaque node}))]
                               (assume! ctx "true" (str "(and (>= " b " 0) (= (= " b " 0) (= " t " 0)))"))
                               b))))
        ["gcd" [:big]]
        (value :big (made! ctx [:gcd t a]
                           (fn []
                             (let [g (:term (fresh! ctx :big {:opaque node}))]
                               (assume! ctx "true" (str "(and (>= " g " 0) (= (= " g " 0) (and (= " t " 0) (= " a " 0))))"))
                               g))))
        nil)))))

(defn- big-create
  "NODE, `create Big_Integer.c(...)`, its arguments translated to AS, as
   the number it makes: `from_integer`'s argument; `from_string`'s value,
   where the String is digits after an optional `-`, which its precondition
   digits asks (an obligation, :callee-require); `from_java`'s, a
   Big_Integer nothing is known of."
  [ctx node as guard mode]
  (let [[a] as
        value (fn [term] (apply with-opaque {:sort :big :term term} as))]
    (cond
      (some #(or (nil? (:sort %)) (:opaque %)) as)
      (if (= "from_java" (:constructor node))
        (fresh! ctx :big {:opaque node})
        {:opaque (or (some :opaque as) node)})
      (and (= "from_integer" (:constructor node)) (= [:int] (mapv :sort as)))
      (value (:term a))
      (and (= "from_string" (:constructor node)) (= [:str] (mapv :sort as)))
      (let [s (:term a)
            digits (fn [x] (str "(str.in_re " x " (re.+ (re.range \"0\" \"9\")))"))
            rest (str "(str.substr " s " 1 (- (str.len " s ") 1))")]
        (check! ctx mode guard (str "(or " (digits s) " (and (str.prefixof \"-\" " s ") " (digits rest) "))")
                {:kind :callee-require :node node :called "Big_Integer.from_string" :label "digits"
                 :clause-text "is_integer_text(s)" :requires #{"digits"}})
        (value (str "(ite (str.prefixof \"-\" " s ") (- (str.to_int " rest ")) (str.to_int " s "))")))
      :else (fresh! ctx :big {:opaque node}))))

(defn- fn-literal? [node]
  (and (map? node) (= :anonymous-function (:type node))))

(defn- own-names
  "The names the `fn` literal F has of its own: its parameters, `result`,
   and those the `let`s of its body declare, but in a `fn` written in it."
  [f]
  (letfn [(lets [n] (cond (fn-literal? n) []
                          (map? n) (concat (when (= :let (:type n)) [(:name n)]) (mapcat lets (vals n)))
                          (sequential? n) (mapcat lets n)
                          :else []))]
    (into #{"result"} (concat (map :name (:params f)) (mapcat lets (:body f))))))

(defn- captured-names
  "The names a `fn` literal in NODES assigns that are not its own: those of
   the routine it is written in, which the `fn` may change whenever it is
   called, so that where they are read no value of them is known."
  [nodes]
  (set (for [f (tree-seq coll? seq nodes)
             :when (fn-literal? f)
             :let [own (own-names f)]
             n (assigned-names (:body f))
             :when (not (own n))]
         n)))

(def ^:private quantifiers #{"all" "any"})

(defn- element-source
  "What a quantifier over S (translated) goes through, as {:binder sort
   :within f :elem f :kind k}: the bound variable is of sort BINDER, (WITHIN
   j) says j is one of the source's, (ELEM j) is the element there, of kind
   K. For an array or a String, j is a position; for an interval, the
   integer itself; for a set, the element itself. nil when S is none of
   these, or is not followed."
  [ctx s node guard]
  (let [sort (:sort s)
        r (:term s)
        k (array-kind sort)]
    (cond
      (:opaque s) nil
      (= :str sort)
      {:binder :int :kind :char
       :within (fn [j] (str "(and (<= 0 " j ") (< " j " (str.len " r ")))"))
       :elem (fn [j] (str "(str.at " r " " j ")"))}
      (and k (followed? ctx k))
      (let [n (length-of ctx k r node guard)
            c (contents-of ctx k r node)]
        {:binder :int :kind k
         :within (fn [j] (str "(and (<= 0 " j ") (< " j " " n "))"))
         :elem (fn [j] (str "(select " c " " j ")"))})
      (= :interval sort)
      (let [[lo hi] (:bounds s)]
        {:binder :int :kind :int
         :within (fn [j] (str "(and (<= " lo " " j ") (<= " j " " hi "))"))
         :elem identity})
      (and (set-kind? sort) (followed-collection? ctx sort) (followed? ctx (second sort)))
      (let [ks (keys-of ctx sort r node)]
        {:binder (second sort) :kind (second sort)
         :within (fn [j] (str "(select " ks " " j ")"))
         :elem identity})
      :else nil)))

(defn- quantify
  "ALL? (else some) of what RUN gives for each element of SRC
   (element-source), as Z3's `forall` or `exists`. RUN, given a context and
   state with NAME the element at a position nothing more is known of, gives
   {:sort :term}, what is said of it; it is followed there, so that an
   obligation in it is one for every element: Nex runs it only up to the
   element that decides, so these may ask more than Nex needs, never less.
   OWN are the names that are the quantifier's own, NODES what RUN runs.
   nil when it cannot be followed so: it may change an array, or what it
   says depends on a value made as it runs, which a quantifier cannot hold."
  [ctx st {:keys [all? name own nodes run]} {:keys [binder within elem kind]} guard mode]
  (when-not (writes? ctx nodes false)
    (let [;; the element's place, made before what RUN makes
          i (:term (fresh! ctx binder nil))
          mark @(:fresh ctx)
          g (conj-all [guard (within i)])
          x (elem i)
          _ (doseq [fact (value-facts kind x)] (assume! ctx g fact))
          heap @(:heap ctx)
          sub {:store (merge (:store st) heap {name x})
               :sorts (merge (:sorts st) (into {} (map (fn [n] [n (heap-sort n)]) (keys heap)))
                             {name kind})
               :path g
               :old (:old st)}
          sub-ctx (cond-> (-> ctx
                              (update :captured #(apply disj (set %) own))
                              (update :locals assoc name kind)
                              (assoc :quantified? true))
                    (= :assume mode) (assoc :obligations (atom []) :unfollowed (atom []) :loops (atom [])))
          v (try (run sub-ctx sub g)
                 (finally (reset! (:heap ctx) heap)))
          made (filter #(< mark (parse-long (second (re-find #"nex#(\d+)" %))))
                       (re-seq #"\|nex#\d+\|" (str (:term v))))]
      (when (and (= :bool (:sort v)) (:term v) (not (:opaque v)) (empty? made))
        (let [q (str "|#q" (swap! (:fresh ctx) inc) "|")
              body (str/replace (:term v) i q)]
          {:sort :bool
           :term (if all?
                   (str "(forall ((" q " " (sort-name binder) ")) (=> " (within q) " " body "))")
                   (str "(exists ((" q " " (sort-name binder) ")) (and " (within q) " " body "))"))})))))

(defn- quantified
  "NODE, `all` or `any` of the array or String S (translated) given a `fn`
   literal: of what the `fn`'s body makes `result`, its parameter the
   element (quantify). nil when the `fn` cannot be followed so: it has a
   contract, or quantify cannot follow it."
  [ctx st {:keys [method] :as node} s guard mode]
  (let [f (first (:args node))]
    (when (and (fn-literal? f) (= 1 (count (:params f)))
               (empty? (:require f)) (empty? (:ensure f)) (empty? (:rescue f)))
      (when-let [src (element-source ctx s node guard)]
        (some-> (quantify ctx st
                          {:all? (= "all" method)
                           :name (:name (first (:params f)))
                           :own (own-names f)
                           :nodes (:body f)
                           :run (fn [sub-ctx sub _g]
                                  (let [end (statements sub-ctx
                                                        (-> sub
                                                            (assoc-in [:store "result"] "false")
                                                            (assoc-in [:sorts "result"] :bool))
                                                        (:body f))]
                                    {:sort (get-in end [:sorts "result"])
                                     :term (get-in end [:store "result"])}))}
                          src guard mode)
                (with-opaque s))))))

(defn- interval-value
  "NODE, `lo |..| hi`, in ST: both bounds are evaluated, as Nex does where
   the `across` starts. {:sort :interval :bounds [lo hi]}, or {:opaque part}."
  [ctx st node guard mode]
  (let [lo (expression ctx st (:low node) guard mode)
        hi (expression ctx st (:high node) guard mode)
        v (if (and (= :int (:sort lo)) (= :int (:sort hi)) (not (:opaque lo)) (not (:opaque hi)))
            {:sort :interval :term "0" :bounds [(:term lo) (:term hi)]}
            {:opaque (or (:opaque lo) (:opaque hi) node)})]
    ;; for an `across` over it, which reads it where its `init` ends
    (some-> (:intervals ctx) (swap! assoc node v))
    v))

(defn- quantifier-expression
  "NODE, `across S as x all P end` or `some`: Z3's `forall` or `exists`
   over what S gives (quantify). When S is not followed, P is still
   followed, for x any value of its kind, so that what may raise in it is
   an obligation; the answer is then not known."
  [ctx st node guard mode]
  (let [s (expression ctx st (:source node) guard mode)
        name (:name node)
        body (:body node)
        own #{name}
        run (fn [sub-ctx sub g] (expression sub-ctx sub body g mode))
        src (element-source ctx s node guard)]
    (or (when src
          (some-> (quantify ctx st {:all? (= "all" (:quantifier node)) :name name :own own
                                    :nodes [body] :run run}
                            src guard mode)
                  (with-opaque s)))
        ;; not followed: P for an element nothing is known of
        (let [kind (or (:kind src) (get (:locals ctx) name))
              sub-ctx (cond-> (-> ctx
                                  (update :captured #(apply disj (set %) own))
                                  (update :locals assoc name kind))
                        (= :assume mode) (assoc :obligations (atom []) :unfollowed (atom []) :loops (atom [])))
              sub (if (and kind (some? (sort-name kind)))
                    (-> st
                        (assoc-in [:store name] (:term (fresh! ctx kind {:element name})))
                        (assoc-in [:sorts name] kind))
                    (-> st (update :store dissoc name) (update :sorts dissoc name)))]
          (try (expression sub-ctx sub body guard mode)
               (finally (when (writes? ctx [body] false) (fresh-heap! ctx node))))
          {:opaque (or (:opaque s) node)}))))

(defn- this-of
  "`this`, translated, in state ST, when it is followed."
  [st]
  (when-let [t (get-in st [:store "this"])]
    {:sort (get-in st [:sorts "this"]) :term t}))

(defn- object-feature
  "NODE, a call of the feature M of the object O (translated), of class C,
   with ARGS translated: a field read, or a call of one of its routines, a
   qualified one, in MODE."
  [ctx node c o as guard mode]
  (let [m (:method node)
        v (when (empty? as) (constant-value ctx c m))]
    (cond
      (map? v) (apply with-opaque (constant-expression ctx {:store {} :sorts {}} v guard :check) o as)
      (= :other v) {:opaque node}
      :else
    (if-let [[n k] (and (empty? as) (not (:has-parens node)) (field-of ctx c m))]
      (with-opaque (read-field ctx n k (:term o) node guard) o)
      (if (and (empty? as) (declared-field? ctx c m))
        ;; a field not followed
        {:opaque node}
        (if (own-routine? ctx c m)
          (apply with-opaque (method-call ctx node c (:term o) m as guard mode true) o as)
          (do (forget! ctx node (leaf-summary ctx node) nil nil)
              {:opaque node})))))))

(defn- own-feature
  "The bare name NAME, NODE, that is no variable, in a routine of a class:
   a field of `this`, one of its constants, or a call of one of its
   routines with no arguments. nil when it is none of these."
  [ctx st node name guard mode]
  (when-let [c (and (not (contains? (:locals ctx) name)) (:class ctx))]
    (let [this (this-of st)]
      (cond
        (and this (field-of ctx c name))
        (let [[n k] (field-of ctx c name)] (read-field ctx n k (:term this) node guard))
        (declared-field? ctx c name) {:opaque node}
        (constant-value ctx c name)
        (let [v (constant-value ctx c name)]
          (if (map? v) (constant-expression ctx st v guard mode) {:opaque node}))
        (and this (own-routine? ctx c name))
        (method-call ctx node c (:term this) name [] guard)))))

(declare call-with-target*)

(defn- constant-value
  "The value node of the constant N of class C or one it inherits from, when
   it is a literal, or, of the library's Big_Integer, `from_integer` of one,
   {:big value}; :other when C has such a constant of another value; nil
   when C has none."
  [ctx c n]
  (when-let [d (some #(when (contains? (get-in (:classes ctx) [% :constants]) n) %) (class-chain ctx c))]
    (let [v (get-in (:classes ctx) [d :constants n])
          [a & more] (:args v)]
      (cond
        (#{:integer :boolean :string :char} (:type v)) v
        (and (get-in (:classes ctx) [d :big?])
             (= :create (:type v)) (#{"Big_Integer" "math.Big_Integer"} (:class-name v))
             (= "from_integer" (:constructor v))
             (nil? more) (= :integer (:type a)) (integer? (:value a)))
        {:big (:value a)}
        :else :other))))

(defn- constant-expression
  "V, a constant's value as constant-value gives it, in state ST."
  [ctx st v guard mode]
  (if-let [n (:big v)]
    {:sort :big :term (smt/int-literal n)}
    (expression ctx st v guard mode)))

(defn- call-with-target
  "NODE, a call with a target: of a constant of a class, `Account.LIMIT`,
   its value; or else call-with-target*."
  [ctx st node guard mode]
  (let [t (:target node)
        cname (cond (string? t) t
                    (= :identifier (:type t)) (:name t))
        v (and cname (empty? (:args node))
               (not (contains? (:store st) cname)) (not (contains? (:locals ctx) cname))
               (contains? (:classes ctx) cname)
               (constant-value ctx cname (:method node)))]
    (cond
      (map? v) (constant-expression ctx st v guard mode)
      (= :other v) {:opaque node}
      :else
      (cond
        (and (this-of st) (parent-routine ctx (:class ctx) node))
        ;; `super.m(...)` or `Parent.m(...)`: that routine itself, on `this`,
        ;; unqualified
        (let [[p0 r0] (parent-routine ctx (:class ctx) node)
              ;; of a generic parent given type arguments: as that instance
              [p r] (let [[ip ir] (as-instance ctx (:class ctx) r0)] (if (= ip (:class r0)) [p0 r0] [ip ir]))
              as (mapv #(expression ctx st % guard mode) (:args node))]
          (apply with-opaque
                 (finish-call ctx node r as guard {:this (:term (this-of st)) :class p :parent? true
                                                   :require? (boolean (:require-holds? r)) :versions [r0]})
                 as))
        ;; one not found may change anything of `this`, which the type
        ;; checker does not count for a constructor
        (parent-call? ctx (:class ctx) node)
        (do (doseq [a (:args node)] (expression ctx st a guard mode))
            (fresh-heap! ctx node)
            {:opaque node})
        :else (call-with-target* ctx st node guard mode)))))

(defn- call-with-target*
  "NODE, a call with a target. The compiled code runs a call's target
   before its arguments, the interpreter after them. So what the target's
   own checks showed is not assumed while the arguments are translated;
   and when the arguments may change an array, the target is translated
   with nothing known of what the arrays hold, as are the arguments when
   the target changed one. The call itself runs after both."
  [ctx st node guard mode]
  (let [heap (:heap ctx)
        assumes (:assumes ctx)
        target (:target node)
        pre @heap
        _ (when (writes? ctx (:args node) false) (fresh-heap! ctx node))
        before-target @heap
        before @assumes
        ;; a feature of a value that may be nil is called only where it
        ;; is not, as the type checker sees to it
        exact-feature? (and (exact/marked? node) (contains? exact/integer-features (:method node)))
        s (unwrap (let [t (if (string? target) {:type :identifier :name target} target)]
                    (if exact-feature?
                      (binding [*exact-operand* t] (expression ctx st t guard mode))
                      (expression ctx st t guard mode))))
        shown (subvec @assumes (count before))
        target-wrote? (not= before-target @heap)
        after-target @heap
        _ (reset! assumes before)
        _ (if target-wrote? (fresh-heap! ctx node) (reset! heap pre))
        before-args @heap
        as (mapv #(if exact-feature?
                    (binding [*exact-operand* %] (expression ctx st % guard mode))
                    (expression ctx st % guard mode))
                 (:args node))
        _ (cond
            (and target-wrote? (not= before-args @heap)) (fresh-heap! ctx node)
            target-wrote? (reset! heap after-target)
            :else nil)
        _ (swap! assumes into shown)
        ;; a feature that may raise, of an Integer or a String not
        ;; translated: one nothing is known of, so that the obligation remains
        s (if-let [tk (int-op? ctx node)]
            (if (keyword? tk)
              (if (and (= tk (:sort s)) (:term s) (not (:opaque s)))
                s
                (fresh! ctx tk {:opaque (or (:opaque s) target)}))
              s)
            s)
        k (array-kind (:sort s))
        ;; a built-in feature, of a value, an array, a map or a set, takes
        ;; no argument that may be nil: one that may be is not, there
        as (if (or (ref-class (:sort s)) (fn-kind (:sort s))) as (mapv unwrap as))]
    (or (cond
          ;; `f.call(x)`, a function value's, or one with no feature named
          (and (fn-kind (:sort s)) (or (nil? (:method node)) (re-matches #"call\d*" (:method node))))
          (function-value-call ctx node s as guard)
          (and (quantifiers (:method node)) (= 1 (count as))
               (or (= :str (:sort s)) (and k (followed? ctx k))))
          (quantified ctx st node s guard mode)
          (and (= :str (:sort s)) (= "length" (:method node)) (empty? as))
          (with-opaque {:sort :int :term (str "(str.len " (:term s) ")")} s)
          (and (= :str (:sort s)) (string-features (:method node)))
          (string-feature ctx node s as guard mode)
          (#{:int :bool :char :real} (:sort s))
          (value-feature ctx node s as guard mode)
          (= :big (:sort s))
          (big-feature ctx node s as guard mode)
          (and k (followed? ctx k))
          (array-feature ctx node s k as guard mode)
          (and (collection? (:sort s)) (followed-collection? ctx (:sort s)))
          (collection-feature ctx node s (:sort s) as guard mode)
          (ref-class (:sort s))
          (object-feature ctx node (ref-class (:sort s)) s as guard mode))
        (finish-call ctx node nil as guard))))

(defn- literal-int
  "The value of TERM when it is an Integer literal (smt/int-literal), else
   nil."
  [term]
  (when (string? term)
    (if-let [[_ digits] (re-matches #"\(- (\d+)\)" term)]
      (let [v (- (bigint digits))] (when (<= Long/MIN_VALUE v) (long v)))
      (when-let [v (and (re-matches #"\d+" term) (bigint term))]
        (when (<= v Long/MAX_VALUE) (long v))))))

(defn- int64-power-limit
  "The greatest e for which B ^ e fits in an Integer, |B| >= 2. Every
   smaller e >= 0 fits too: |B ^ e| grows with e."
  [b]
  (loop [e 0 p (biginteger 1)]
    (let [p' (.multiply p (biginteger b))]
      (if (<= Long/MIN_VALUE p' Long/MAX_VALUE) (recur (inc e) p') e))))

(def ^:private exact-power-limit
  "The greatest e for which B ^ e has at most rt/exact-power-bits bits,
   |B| >= 2: what `^` in a contract computes (rt/exact-arithmetic)."
  (memoize
   (fn [b]
     (let [base (.abs (biginteger b))
           bits #(.bitLength (.pow base (int %)))
           limit rt/exact-power-bits
           guess (long (/ (dec limit) (/ (Math/log (.doubleValue base)) (Math/log 2.0))))]
       (loop [e guess]
         (cond (> (bits e) limit) (recur (dec e))
               (<= (bits (inc e)) limit) (recur (inc e))
               :else e))))))

(def ^:private max-written-exponent
  "The greatest exponent written out as a product (`x ^ 3` as `x * x * x`)."
  8)

(defn- power-term!
  "The term of B ^ E, B an Integer literal with |B| >= 2 and E a term, made
   once in a routine, with what is known of it, which holds of every power,
   so is assumed everywhere: it is 1 for E <= 0 (a negative exponent
   raises, so is never used) and B times the power before for E >= 1; for
   each E from 0 to one past the greatest that fits in an Integer, its
   value; for B > 1, that it is more than E, and grows with E, against each
   other power of B in the routine. With UNFOLD?, the power before is made
   too, with all of these but its own power before: Z3 is not asked to
   unfold the definition, and one step is what a proof by induction needs."
  ([ctx b e] (power-term! ctx b e true))
  ([ctx b e unfold?]
   (let [p (str "(nex-pow " (smt/int-literal b) " " e ")")]
     (when-not (get @(:made ctx) [:power b e])
       (swap! (:made ctx) assoc [:power b e] p)
       (let [k (inc (int64-power-limit b))
             table (reduce (fn [else i]
                             (str "(ite (= " e " " i ") " (smt/int-literal (.pow (biginteger b) (int i))) " " else ")"))
                           (smt/int-literal (.pow (biginteger b) (int k)))
                           (range (dec k) -1 -1))]
         (assume! ctx "true" (str "(=> (<= " e " 0) (= " p " 1))"))
         (assume! ctx "true" (str "(=> (and (<= 0 " e ") (<= " e " " k ")) (= " p " " table "))"))
         (when (> b 1)
           (assume! ctx "true" (str "(> " p " " e ")"))
           (doseq [[e' p'] (get @(:made ctx) [:powers b])]
             (assume! ctx "true" (str "(=> (and (<= 0 " e' ") (< " e' " " e ")) (< " p' " " p "))"))
             (assume! ctx "true" (str "(=> (and (<= 0 " e ") (< " e " " e' ")) (< " p " " p' "))")))
           (swap! (:made ctx) update [:powers b] (fnil conj []) [e p]))
         (when unfold?
           (let [before (power-term! ctx b (str "(- " e " 1)") false)]
             (assume! ctx "true" (str "(=> (>= " e " 1) (= " p " (* " (smt/int-literal b) " " before ")))"))))))
     p)))

(defn- power
  "`l ^ r` on Integers. It raises for a negative exponent, an obligation of
   its own, and for a result that does not fit, another. Of two literals,
   the value is computed. Of a literal base and any exponent, it is
   power-term!'s, and it fits exactly when the exponent is at most the
   greatest that fits; of a base of -1, 0 or 1, it is written out. Of an
   exponent written out up to max-written-exponent, it is a product. Of
   any other, it is nex-pow of the two, which is 1 or the base times the
   power before, unfolded max-written-exponent times, and whether it fits
   is asked of that. An exact one
   (exact-value?) fits when it has at most rt/exact-power-bits bits: the
   obligation says so (:limit?), and of a base nothing is known of but that
   it is an Integer, asks for an exponent small enough that no Integer's
   power is too large."
  [ctx node l r guard mode]
  (let [a (literal-int (:term l)) b (literal-int (:term r))
        lt (:term l) e (:term r)
        exact? (exact-value? node)
        ;; the base, when it is not an exact value: within an Integer
        int-base? (not (exact/producer? (:left node)))
        v (when (and a b (>= b 0))
            (try (if exact?
                   (rt/exact-arithmetic "^" a b)
                   (rt/nex-int-pow a b))
                 (catch Exception _ ::overflows)))
        fits! (fn [goal] (check! ctx mode guard goal {:kind :overflow :node node :limit? exact?}))]
    (check! ctx mode guard (str "(>= " e " 0)") {:kind :power :node node})
    (cond
      (= ::overflows v)
      (do (fits! "false")
          (fresh! ctx :int {:opaque node}))
      ;; an exact one too long to write out: an Integer nothing is known of
      (and (some? v) (> (.bitLength (biginteger v)) 4096))
      (fresh! ctx :int nil)
      (some? v)
      {:sort :int :term (smt/int-literal v)}
      ;; -1, 0 or 1 to any exponent that is not negative
      (and a (<= -1 a 1))
      {:sort :int :term (case (long a)
                          1 "1"
                          0 (str "(ite (= " e " 0) 1 0)")
                          -1 (str "(ite (= (mod " e " 2) 0) 1 (- 1))"))}
      a
      (do (fits! (str "(or (< " e " 0) (<= " e " "
                      (if exact? (exact-power-limit a) (int64-power-limit a)) "))"))
          {:sort :int :term (power-term! ctx a e)})
      (and b (<= 0 b max-written-exponent))
      (let [term (if (zero? b) "1" (str "(* " (str/join " " (repeat b lt)) ")"))]
        (cond
          (not exact?) (fits! (str "(int64 " term ")"))
          int-base? nil
          :else (fits! (:term (fresh! ctx :bool {:opaque node}))))
        {:sort :int :term (if (= 1 b) lt term)})
      :else
      (let [p (str "(nex-pow " lt " " e ")")]
        ;; unfolded as far as an exponent written out is a product
        (when-not (get @(:made ctx) [:power lt e])
          (swap! (:made ctx) assoc [:power lt e] p)
          (doseq [j (range (+ 2 max-written-exponent))
                  :let [ej (if (zero? j) e (str "(- " e " " j ")"))
                        pj (str "(nex-pow " lt " " ej ")")]]
            (assume! ctx "true" (str "(=> (<= " ej " 0) (= " pj " 1))"))
            (when (<= j max-written-exponent)
              (assume! ctx "true" (str "(=> (>= " ej " 1) (= " pj " (* " lt " (nex-pow " lt " (- " e " " (inc j) ")))))")))))
        (cond
          (not exact?) (fits! (str "(int64 " p ")"))
          int-base? (fits! (str "(or (< " e " 0) (<= (abs " lt ") 1) (<= " e " "
                                (quot (dec rt/exact-power-bits) 63) "))"))
          :else (fits! (:term (fresh! ctx :bool {:opaque node}))))
        {:sort :int :term p}))))

(defn- binary
  [ctx st {:keys [operator left right] :as node} guard mode]
  (case operator
    ("and" "or" "implies")
    (let [l (bool-or-fresh ctx st left guard mode)
          ;; the right side runs only where the left does not decide
          r-guard (conj-all [guard (if (= "or" operator) (negate (:term l)) (:term l))])
          before @(:heap ctx)
          r (bool-or-fresh ctx st right r-guard mode)
          ;; the right side may not have run
          _ (when (not= before @(:heap ctx)) (fresh-heap! ctx node))]
      (with-opaque {:sort :bool
                    :term (str "(" ({"and" "and" "or" "or" "implies" "=>"} operator) " "
                               (:term l) " " (:term r) ")")}
        l r))
    (let [l (operand-expression ctx st node left guard mode)
          r (operand-expression ctx st node right guard mode)
          ;; a value that may be nil is compared with `=` as it is, and read
          ;; as its value by any other operation, which the type checker
          ;; allows only where it is not nil
          [l r] (if (#{"=" "/=" "==" "!="} operator) [l r] [(unwrap l) (unwrap r)])
          ;; on Integers: an operand not translated is an Integer nothing
          ;; is known of, so that the operation's obligations remain
          [l r] (if (int-op? ctx node)
                  [(int-operand ctx l left) (int-operand ctx r right)]
                  [l r])
          ;; an Integer with a Real is that Integer's double
          to-real (fn [e] (if (and (= :int (:sort e)) (:term e) (not (:opaque e)))
                            (assoc e :sort :real :term (str "((_ to_fp 11 53) RNE (to_real " (:term e) "))"))
                            e))
          [l r] (if (and (#{"+" "-" "*" "/"} operator) (some #(= :real (:sort %)) [l r]))
                  [(to-real l) (to-real r)]
                  [l r])
          ls (:sort l) rs (:sort r)
          lt (:term l) rt (:term r)]
      (if-not (and ls rs (not (:opaque l)) (not (:opaque r)) (not= :void ls) (not= :void rs))
        {:opaque (or (:opaque l) (:opaque r) node)}
        (case operator
          ("=" "/=")
          (cond
            ;; Reals by IEEE's `=`: NaN equals nothing, and -0.0 equals 0.0
            (= :real ls rs)
            (let [eq (:term (real-named ctx {:sort :bool :term (str "(fp.eq " lt " " rt ")")}))]
              {:sort :bool :term (if (= "=" operator) eq (negate eq))})
            ;; a value that may be nil: nil only when it is nil; else a
            ;; value of its kind only when it holds that value
            (or (and (opt-kind ls) (#{:nil (opt-kind ls)} rs) (not (tparam (opt-kind ls))))
                (and (opt-kind rs) (#{:nil (opt-kind rs)} ls) (not (tparam (opt-kind rs))))
                (and (opt-kind ls) (= :nil rs))
                (and (opt-kind rs) (= :nil ls)))
            (let [[a b] (if (opt-kind ls) [l r] [r l])
                  eq (str "(= " (:term a) " " (:term (conform (:sort a) b)) ")")]
              {:sort :bool :term (if (= "=" operator) eq (negate eq))})
            ;; two that may be nil, of a type parameter's values: not
            ;; followed, since `=` on those may not even be reflexive
            (and (= ls rs) (opt-kind ls) (generic? ls)) nil
            ;; on a type parameter's values, a function nothing is known
            ;; of: `x = x` may be false, as for Real's NaN
            (and (tparam ls) (= ls rs))
            (let [eq (str "(" (tparam-eq-name (tparam ls)) " " lt " " rt ")")]
              {:sort :bool :term (if (= "=" operator) eq (negate eq))})
            ;; an object is never equal to nil, whatever its `equals` says;
            ;; two objects are equal when their `equals` says, which is not
            ;; followed
            (and (some #{:nil} [ls rs]) (every? #(or (= :nil %) (ref-class %)) [ls rs]))
            (let [eq (str "(= " lt " " rt ")")]
              {:sort :bool :term (if (= "=" operator) eq (negate eq))})
            ;; arrays, maps and sets are equal when what they hold is
            (and (= ls rs) (not (reference? ls)) (not (ref-class ls)))
            (let [eq (str "(= " lt " " rt ")")]
              {:sort :bool :term (if (= "=" operator) eq (negate eq))}))
          ("==" "!=")
          ;; the same object
          (when (every? #(or (= :nil %) (ref-class %)) [ls rs])
            (let [eq (str "(= " lt " " rt ")")]
              {:sort :bool :term (if (= "==" operator) eq (negate eq))}))
          ("<" "<=" ">" ">=")
          (cond
            ;; a Big_Integer's, from its `compare`, by value
            (or (= :int ls rs) (= :big ls rs))
            {:sort :bool :term (str "(" operator " " lt " " rt ")")}
            ;; false when either is NaN
            (= :real ls rs)
            (real-named ctx {:sort :bool :term (str "(" ({"<" "fp.lt" "<=" "fp.leq" ">" "fp.gt" ">=" "fp.geq"} operator)
                                                    " " lt " " rt ")")})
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
              (when-not (exact-value? node)
                (check! ctx mode guard (str "(int64 " term ")") {:kind :overflow :node node}))
              {:sort :int :term term})
            ;; a Big_Integer's `plus`, `minus` and `times` (`alias`): exact
            (= :big ls rs)
            {:sort :big :term (str "(" operator " " lt " " rt ")")}
            (and (= "+" operator) (= :str ls rs))
            {:sort :str :term (str "(str.++ " lt " " rt ")")}
            ;; rounded to the nearest double, ties to even; nothing raises
            (= :real ls rs)
            {:sort :real :term (str "(" ({"+" "fp.add" "-" "fp.sub" "*" "fp.mul"} operator) " RNE " lt " " rt ")")}
            :else {:opaque node})
          ("/" "%")
          (if (= :big ls rs)
            (big-feature ctx node (if (= "/" operator) "quotient" "remainder") l [r] guard mode)
          (if (= :real ls rs)
            (if (= "/" operator)
              {:sort :real :term (str "(fp.div RNE " lt " " rt ")")}
              ;; Java's remainder, not IEEE's (fp.rem)
              (fresh! ctx :real {:opaque node}))
          (when (= :int ls rs)
            (let [term (str "(" (if (= "/" operator) "nex-div" "nex-mod") " " lt " " rt ")")]
              (check! ctx mode guard
                      (conj-all [(str "(not (= " rt " 0))")
                                 (when (and (= "/" operator) (not (exact-value? node)))
                                   (str "(int64 " term ")"))])
                      {:kind :division :node node :exact? (exact-value? node)})
              {:sort :int :term term}))))
          "^"
          (cond
            (= :int ls rs) (power ctx node l r guard mode)
            (and (= :big ls) (= :int rs)) (big-power ctx node l r guard mode)
            (some #{:real} [ls rs]) (fresh! ctx :real {:opaque node})
            :else {:opaque node})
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
      :real (if (number? (:value node))
              {:sort :real :term (smt/real-literal (:value node))}
              {:opaque node})
      :old (let [old-st (assoc st :store (:old st))
                 saved @(:heap ctx)]
             ;; and what the arrays held then
             (swap! (:heap ctx) merge (heap-of old-st))
             (let [v (try (operand-expression ctx old-st node (:expr node) guard mode)
                          (finally (reset! (:heap ctx) saved)))]
               ;; recorded exactly, and used here as an Integer
               (when (and (exact/marked? node) (not (exact-value? node))
                          (exact/producer? (:expr node))
                          (= :int (:sort v)) (not (:opaque v)))
                 (check! ctx mode guard (str "(int64 " (:term v) ")") {:kind :overflow :node node}))
               v))
      :this (or (this-of st) {:opaque node})
      :nil {:sort :nil :term "0"}
      (:identifier :call)
      (if-let [name (ranges/bound-name node)]
        (if-let [term (get (:store st) name)]
          (if (contains? (:captured ctx) name)
            (fresh! ctx (get (:sorts st) name) {:captured name})
            {:sort (get (:sorts st) name) :term term})
          (or (own-feature ctx st node name guard mode)
              (if (= :call (:type node)) (call ctx st node guard mode)
                  (or (function-value ctx st node) {:opaque node}))))
        (cond
          (and (= :call (:type node)) (:target node)) (call-with-target ctx st node guard mode)
          (= :call (:type node)) (call ctx st node guard mode)
          :else {:opaque node}))
      ;; a `fn`, whose body runs only when it is called
      :anonymous-function (or (function-value ctx st node) {:opaque node})
      :array-literal (array-literal ctx st node guard mode nil)
      (:map-literal :set-literal) (collection-literal ctx st node guard mode nil)
      :create (let [as (mapv #(expression ctx st % guard mode) (:args node))
                    [n v] as
                    k (:sort v)
                    named {"Integer" :int "Boolean" :bool "String" :str "Char" :char}
                    gk (mapv named (:generic-args node))
                    ck (case [(:class-name node) (count gk)]
                         ["Map" 2] [:map (first gk) (second gk)]
                         ["Set" 1] [:set (first gk)]
                         nil)
                    ak (array-kind (:sort n))]
                (cond
                  ;; `create Map[K, V]` or `create Set[T]`: an empty one
                  (and ck (every? some? gk) (followed-collection? ctx ck)
                       (empty-collection-node? node))
                  (empty-collection! ctx ck)
                  ;; `create Set.from_array(xs)`: each element is in it, and
                  ;; it holds no more than xs has
                  (and (= "Set" (:class-name node)) (= "from_array" (:constructor node)) (= 1 (count as))
                       ak (followed? ctx ak) (followed-collection? ctx [:set ak]) (not (:opaque n))
                       (or (empty? gk) (= [ak] gk)))
                  (let [len (length-of ctx ak (:term n) node guard)
                        c (contents-of ctx ak (:term n) node)
                        e (allocate-collection! ctx [:set ak] (:term (fresh! ctx [:keyset [:set ak]] nil)) nil nil)
                        m (size-of ctx [:set ak] (:term e) node guard)]
                    (assume! ctx guard (elements-in c len (keys-of ctx [:set ak] (:term e) node)))
                    (assume! ctx guard (str "(and (<= " m " " len ") (= (= " m " 0) (= " len " 0)))"))
                    e)
                  ;; a Big_Integer (lib/math/big_integer.nex): the number made
                  (= :big (node-kind ctx node))
                  (big-create ctx node as guard mode)
                  :else
                (if (and (= "Array" (:class-name node)) (= "filled" (:constructor node)) (= 2 (count as))
                         (= :int (:sort n)) (#{:int :bool :str :char :real} k) (followed? ctx k))
                  ;; it raises for a negative size
                  (do (assume! ctx guard (str "(>= " (:term n) " 0)"))
                      (apply with-opaque
                             (allocate! ctx k (:term n) (str "((as const (Array Int " (sort-name k) ")) " (:term v) ")"))
                             as))
                  (if-let [c (let [made (ref-class (node-kind ctx node))]
                               (cond
                                 ;; of a generic class: which instance
                                 (seq (get-in (:classes ctx) [(:class-name node) :type-params]))
                                 (when (get-in (:classes ctx) [made :followed?]) made)
                                 (get-in (:classes ctx) [(:class-name node) :followed?]) (:class-name node)))]
                    ;; a new object, as its constructor's contract says
                    (let [routine0 (constructor-of ctx c (:constructor node))
                          [rc routine] (as-instance ctx c routine0)
                          o (new-object! ctx c)
                          forget #(forget! ctx node (call-summary ctx node (when routine0 [routine0]))
                                           (:term o) (vec as))]
                      (ask-precondition! ctx node routine as guard mode {:this (:term o) :class (or rc c)})
                      (if (fits? routine as)
                        (call-contract ctx node routine as nil guard forget
                                       {:this (:term o) :class (or rc c) :require? true})
                        (forget))
                      ;; Nex checks its invariant once it is made: of exactly C
                      (when-not (:validating ctx)
                        (invariant! ctx (:term o) c (invariant-of ctx c) guard :assume nil nil))
                      (apply with-opaque o as))
                    (let [routine (constructor-of ctx (:class-name node) (:constructor node))]
                      ;; a new object not followed: what its constructor changes of
                      ;; it is no one else's
                      (forget! ctx node (call-summary ctx node (when routine [routine])) nil (vec as))
                      {:opaque node})))))
      :unary (case (:operator node)
               "not" (let [e (bool-or-fresh ctx st (:expr node) guard mode)]
                       (with-opaque {:sort :bool :term (negate (:term e))} e))
               "-" (let [inner (:expr node)]
                     (if (and (= :integer (:type inner)) (integer? (:value inner))
                              (<= (- Long/MAX_VALUE) (:value inner) Long/MAX_VALUE))
                       ;; a negative literal
                       {:sort :int :term (smt/int-literal (- (:value inner)))}
                       (let [e (unwrap (operand-expression ctx st node inner guard mode))
                             e (if (int-op? ctx node) (int-operand ctx e inner) e)]
                         (cond
                           (and (= :int (:sort e)) (not (:opaque e)))
                           (let [term (str "(- " (:term e) ")")]
                             (when-not (exact-value? node)
                               (check! ctx mode guard (str "(int64 " term ")") {:kind :overflow :node node}))
                             {:sort :int :term term})
                           (and (= :real (:sort e)) (not (:opaque e)))
                           {:sort :real :term (str "(fp.neg " (:term e) ")")}
                           :else {:opaque (or (:opaque e) node)}))))
               (do (when (writes? ctx node false) (fresh-heap! ctx node))
                   {:opaque node}))
      :binary (or (binary ctx st node guard mode) {:opaque node})
      :interval (interval-value ctx st node guard mode)
      :quantifier (quantifier-expression ctx st node guard mode)
      :when (let [c (bool-or-fresh ctx st (:condition node) guard mode)
                  heap (:heap ctx)
                  before @heap
                  ;; a branch's value is exact where the `when`'s is
                  branch (fn [b g] (if (exact-value? node)
                                     (binding [*exact-operand* b] (expression ctx st b g mode))
                                     (expression ctx st b g mode)))
                  a (branch (:consequent node) (conj-all [guard (:term c)]))
                  after-a @heap
                  _ (reset! heap before)
                  b (branch (:alternative node) (conj-all [guard (negate (:term c))]))
                  ;; only one of them ran
                  _ (when (or (not= before after-a) (not= before @heap)) (fresh-heap! ctx node))]
              (if (and (:sort a) (= (:sort a) (:sort b)) (not (:opaque a)) (not (:opaque b)))
                (with-opaque {:sort (:sort a) :term (str "(ite " (:term c) " " (:term a) " " (:term b) ")")} c)
                {:opaque (or (:opaque a) (:opaque b) node)}))
      (:paren :parenthesized) (expression ctx st (:expr node) guard mode)
      (do (when (writes? ctx node false) (fresh-heap! ctx node))
          {:opaque node}))))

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
    :else (let [e (conform kind e)
                v (if (and (:term e) (not (:opaque e))
                           (or (= kind (:sort e))
                               ;; an object, or nil, held as of a class above
                               ;; its own: the type checker has checked it
                               (and (ref-class kind) (or (ref-class (:sort e)) (= :nil (:sort e))))))
                    (assoc e :sort kind)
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
  (let [[c st] (with-heap ctx st #(bool-or-fresh ctx st condition (:path st) :check))
        then-st (block ctx (assoc st :path (conj-all [(:path st) (:term c)])) then)
        else-st (assoc st :path (conj-all [(:path st) (negate (:term c))]))
        else-st (if (seq elseif)
                  (if-statement ctx else-st (assoc (first elseif)
                                                   :elseif (rest elseif)
                                                   :else (:else node)))
                  (block ctx else-st (:else node)))]
    (merge-states ctx then-st else-st)))

(declare unfollowed)

(defn- match-statement
  "ST after the `match` NODE: each clause a branch, taken where the object
   is of the clause's class (is-a) and its guard holds, and no earlier
   clause was taken; with no `else`, that one is taken is an obligation, of
   kind :match: else Nex raises No_Matching_Clause. The object is of a
   class below the type it is followed as. Not followed: an object not
   followed, a clause of a class the program does not have, a program
   where two classes may share a name, and guards or bindings that may
   change something, after which a later clause would start elsewhere."
  [ctx st node]
  (let [classes (:classes ctx)
        clauses (:clauses node)
        [s st] (with-heap ctx st #(expression ctx st (:expr node) (:path st) :check))
        kc (ref-class (:sort s))]
    (if (or (nil? kc) (:opaque s) (not (:term s))
            (not-every? :followed? (vals classes))
            (not-every? #(contains? classes (:class-name %)) clauses)
            (writes? ctx (mapv (juxt :bindings :guard) clauses) true))
      (unfollowed ctx st node)
      (let [r (:term s)
            base-path (:path st)
            _ (assume! ctx "true" (str "(=> (not (= " r " 0)) " (is-a ctx kc r) ")"))
            [branches fall]
            (reduce
             (fn [[branches fall] {:keys [class-name var-name bindings guard body generic-args]}]
               (let [;; a clause naming type arguments also tests those
                     c (conj-all (cond-> [(is-a ctx class-name r)]
                                   (seq generic-args) (conj (:term (fresh! ctx :bool {:opaque node})))))
                     in (-> st
                            (assoc :path (conj-all (concat [base-path] fall [c])))
                            (as-> x (set-var ctx x var-name (get (:locals ctx) var-name)
                                             {:sort (get (:locals ctx) var-name) :term r})))
                     in (statements ctx in bindings)
                     [g in] (if guard
                              (with-heap ctx in #(bool-or-fresh ctx in guard (:path in) :check))
                              [{:term "true"} in])
                     taken (block ctx (assoc in :path (conj-all [(:path in) (:term g)])) body)
                     taken (restore-scope st taken (into #{var-name} (declared-names bindings)))]
                 [(conj branches taken) (conj fall (negate (conj-all [c (:term g)])))]))
             [[] []] clauses)
            rest-path (conj-all (cons base-path fall))
            other (if (:else node)
                    (block ctx (assoc st :path rest-path) (:else node))
                    (do (at ctx node nil
                          (oblige! ctx base-path (negate (conj-all fall)) {:kind :match :node node}))
                        (assoc st :path "false")))]
        (reduce #(merge-states ctx %1 %2) other (reverse branches))))))

(defn- assigned-fields
  "The names of the fields STMTS may assign, at any depth: of `this`, or
   of another object. (A name assigned may be a local variable's: that
   errs towards forgetting.)"
  [stmts]
  (set (keep (fn [n] (when (map? n)
                       (case (:type n)
                         :member-assign (:field n)
                         :assign (when (string? (:target n)) (:target n))
                         nil)))
             (tree-seq coll? seq stmts))))

(defn- changed-names
  "The variables of ST that STMTS may change: those they assign, the
   fields they assign, and what every array and object holds when they may
   change it."
  [ctx st stmts]
  (let [fields (assigned-fields stmts)
        heap (keys (heap-of st))
        ;; with the routine known, what its calls change is as their
        ;; summaries say; else they may change anything
        summary (if-let [r (:routine ctx)] (body-summary ctx r stmts) #{:all})
        arrays? (or (contains? summary :arrays)
                    ;; a new array, or a command of one
                    (writes? (assoc ctx :changes? (constantly false)) stmts true))]
    (cond-> (filterv #(contains? (:store st) %) (sort (assigned-names stmts)))
      true (into (sort (filter #(and (field-heap-name? %)
                                     (contains? fields (subs % (inc (str/last-index-of % ".")))))
                               heap)))
      true (into (sort (distinct (mapcat #(views heap %) (keep #(when (vector? %) (second %)) summary)))))
      arrays? (into (sort (remove field-heap-name? heap)))
      (contains? summary :all) (into (sort heap))
      true (-> distinct vec))))

(defn- unfollowed
  "ST after STMT, a statement not followed: each variable it may change is
   forgotten, and it is reported."
  [ctx st stmt]
  (let [names (changed-names ctx st [stmt])]
    (swap! (:unfollowed ctx) conj {:node stmt :forgotten (vec (remove heap-name? names))})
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
    (let [e (in-state ctx st #(bool-or-fresh ctx st condition (:path st) :assume))]
      (assume! ctx (:path st) (:term e)))))

(defn- oblige-invariant!
  "Each clause of the loop NODE's invariant holds in ST, as KIND."
  [ctx st node kind]
  (doseq [{:keys [condition label] :as clause} (:invariant node)
          :when condition]
    (at ctx condition kind
      (let [e (in-state ctx st #(bool-or-fresh ctx st condition (:path st) :check))]
        (oblige! ctx (:path st) (:term e)
                 {:kind kind :node condition :label label :loop node :opaque (:opaque e)
                  :ghost? (:ghost? clause)})))))

(defn- across-shape
  "The parts of NODE when the parser made it of `across COLL as ITEM [after
   SEEN]`, with no `rescue`: {:cursor :collection :item :seen :body}, BODY
   the statements written in the loop. nil when it is not such a loop."
  [{:keys [init until body]}]
  (let [[c start & more] init
        f (first body)
        l (last body)]
    (when (and (map? c) (:synthetic c) (:from-across (:value c))
               (= :call (:type start)) (= "start" (:method start)) (= (:name c) (:target start))
               (every? :after-of more)
               (map? until) (= :call (:type until)) (= "at_end" (:method until)) (= (:name c) (:target until))
               (map? f) (= :let (:type f)) (:synthetic f)
               (= (:name c) (get-in f [:value :target])) (= "item" (get-in f [:value :method]))
               (map? l) (= :call (:type l)) (= "next" (:method l)) (= (:name c) (:target l)))
      {:cursor (:name c)
       :collection (:target (:value c))
       :item (:name f)
       :seen (:name (first more))
       :body (vec (remove :contract-only (butlast (rest body))))})))

(defn- set-order
  "For the set S, of kind CK, in ST0: the order a cursor gives its elements
   in, which is not known, as {:elem f :length f}: an array of its keys,
   each once, of as many as it holds, where each of its keys is."
  [ctx st0 node s ck]
  (let [heap (heap-of st0)
        keys (str "(select " (get heap (keys-name ck)) " " s ")")
        n (str "(select " (get heap (size-name ck)) " " s ")")
        order (:term (fresh! ctx [:contents (second ck)] nil))
        at (:term (fresh! ctx [:positions ck] nil))
        guard (:path st0)]
    (assume! ctx guard (str "(and (<= 0 " n " " max-length ") (= (= " n " 0) (= " keys " " (no-keys ck) ")))"))
    (assume! ctx guard (elements-in order n keys))
    (assume! ctx guard (str "(forall ((|#i| Int) (|#j| Int)) (=> (and (<= 0 |#i|) (< |#i| |#j|) (< |#j| " n "))"
                            " (not (= (select " order " |#i|) (select " order " |#j|)))))"))
    (assume! ctx guard (str "(forall ((|#e| " (sort-name (second ck)) ")) (=> (select " keys " |#e|)"
                            " (and (<= 0 (select " at " |#e|)) (< (select " at " |#e|) " n ")"
                            " (= (select " order " (select " at " |#e|)) |#e|))))"))
    {:elem (fn [_heap j] (str "(select " order " " j ")"))
     :length (fn [_heap] n)}))

(defn- across-position
  "For the `across` loop NODE over an array, a String or a set, in ST0, the
   state after the loop's `init`: what the loop's cursor does, as
   nex.types's cursors do it, {:pos name :elem f :length term :seen name},
   with POS the name of a variable that is the cursor's position, (ELEM j)
   the element at position j and LENGTH where the cursor ends. Only when
   the body changes no array, map or set and does not assign the element,
   so that the collection is the same at every pass and SEEN holds the
   elements before POS. A set's elements come in an order not known
   (set-order). nil otherwise."
  [ctx st0 node]
  (when-let [{:keys [cursor collection item seen body]} (across-shape node)]
    (if (= :interval (:type collection))
      ;; the integers from lo to hi, as the `init` evaluated them
      (let [v (some-> (:intervals ctx) deref (get collection))]
        (when (and (:bounds v) (not (:chaotic ctx))
                   (not (writes? ctx body false))
                   (not (contains? (assigned-names body) item)))
          (let [[lo hi] (:bounds v)
                n (str "(ite (<= " lo " " hi ") (+ (- " hi " " lo ") 1) 0)")]
            {:cursor cursor
             :pos (str "__across_p_" cursor)
             :seen seen
             :kind :int
             :elem (fn [_heap j] (str "(+ " lo " " j ")"))
             :length (fn [_heap] n)})))
    (let [named (cond (string? collection) collection
                      (= :identifier (:type collection)) (:name collection))
          coll (when (contains? (:store st0) named) named)
          sort (get-in st0 [:sorts coll])
          s (get-in st0 [:store coll])
          k (array-kind sort)
          set? (and (set-kind? sort) (followed-collection? ctx sort) (followed? ctx (second sort)))]
      (when (and coll (not (:chaotic ctx))
                 (or (= :str sort) (and k (followed? ctx k)) set?)
                 (not (writes? ctx body false))
                 (not (contains? (assigned-names body) item))
                 (not (contains? (:captured ctx) coll)))
        (merge
         {:cursor cursor
          :pos (str "__across_p_" cursor)
          :seen seen
          :kind (cond (= :str sort) :char set? (second sort) :else k)}
         (cond
           (= :str sort) {:elem (fn [_heap j] (str "(str.at " s " " j ")"))
                          :length (fn [_heap] (str "(str.len " s ")"))}
           set? (set-order ctx st0 node s sort)
           :else {:elem (fn [heap j] (str "(select (select " (get heap (elems-name k)) " " s ") " j ")"))
                  :length (fn [heap] (str "(select " (get heap (length-name k)) " " s ")"))})))))))

(defn- across-facts!
  "Assume, in ST, what the cursor of the `across` loop of POSITION
   (across-position) says: its position is from 0 to where it ends, and
   SEEN holds the elements before it."
  [ctx st {:keys [pos seen kind elem length]}]
  (let [heap (heap-of st)
        p (get-in st [:store pos])
        n (length heap)]
    (assume! ctx (:path st) (str "(and (<= 0 " p ") (<= " p " " n "))"))
    (when-let [r (and seen (get-in st [:store seen]))]
      (assume! ctx (:path st)
               (str "(and (= (select " (get heap (length-name kind)) " " r ") " p ")"
                    " (forall ((|#k| Int)) (=> (and (<= 0 |#k|) (< |#k| " p "))"
                    " (= (select (select " (get heap (elems-name kind)) " " r ") |#k|) "
                    (elem heap "|#k|") "))))")))))

(defn- with-seen-forgotten
  "ST, a pass of the `across` loop of POSITION about to start, with what its
   SEEN holds unknown but for the facts (across-facts!): the only array its
   body changes."
  [ctx node {:keys [seen kind]} invariant? at st]
  (if-let [r (and seen (get-in st [:store seen]))]
    (let [origin {:loop node :name seen :invariant? invariant? :at at}]
      (-> st
          (update-in [:store (elems-name kind)]
                     #(str "(store " % " " r " " (:term (fresh! ctx [:contents kind] origin)) ")"))
          (update-in [:store (length-name kind)]
                     #(str "(store " % " " r " " (:term (fresh! ctx :int (assoc origin :name (str seen ".length")))) ")"))))
    st))

(defn- loop-statement
  "ST after the loop NODE (see the namespace's docstring). An `across` over
   an array or a String whose body changes no array is followed with the
   cursor's position (across-position): the element is the one there, the
   loop ends where the collection does, and `after`'s SEEN is what comes
   before it."
  [ctx st {:keys [init invariant variant until body] :as node}]
  (let [st0 (statements ctx st init)
        position (across-position ctx st0 node)
        st0 (cond-> st0 position (-> (assoc-in [:store (:pos position)] "0")
                                     (assoc-in [:sorts (:pos position)] :int)))
        ctx (cond-> ctx position (assoc-in [:across (:cursor position)] position))
        until-in (fn [st mode]
                   (if position
                     {:sort :bool :term (str "(>= " (get-in st [:store (:pos position)]) " "
                                             ((:length position) (heap-of st)) ")")}
                     (in-state ctx st #(bool-or-fresh ctx st until (:path st) mode))))
        _ (oblige-invariant! ctx st0 node :invariant-entry)
        names (if position
                ;; the body changes no array but SEEN (with-seen-forgotten)
                (conj (filterv #(contains? (:store st0) %) (sort (assigned-names body)))
                      (:pos position))
                (changed-names ctx st0 body))
        invariant? (boolean (seq invariant))
        ;; A pass, from any state where a pass can start.
        start (cond->> (havoc ctx st0 names node invariant? :pass)
                position (with-seen-forgotten ctx node position invariant? :pass))
        _ (when position (across-facts! ctx start position))
        _ (assume-invariant! ctx start invariant)
        until-start (until-in start :check)
        pass (assoc start :path (conj-all [(:path start) (negate (:term until-start))]))
        v (when variant (in-state ctx pass #(int-or-fresh ctx pass variant (:path pass) :check)))
        _ (when v
            (oblige! ctx (:path pass) (str "(>= " (:term v) " 0)")
                     {:kind :variant-bound :node variant :loop node :opaque (:opaque v)
                      :ghost? (:ghost-variant? node)}))
        end (block ctx pass body)]
    (oblige-invariant! ctx end node :invariant-kept)
    (when (and v (not= "false" (:path end)))
      ;; Where another pass starts, the variant is smaller.
      (let [until-end (until-in end :assume)
            again (assoc end :path (conj-all [(:path end) (negate (:term until-end))]))
            v2 (in-state ctx again #(int-or-fresh ctx again variant (:path again) :assume))]
        (oblige! ctx (:path again) (str "(< " (:term v2) " " (:term v) ")")
                 {:kind :variant-decreases :node variant :loop node
                  :opaque (or (:opaque v) (:opaque v2)) :ghost? (:ghost-variant? node)})))
    (swap! (:loops ctx) conj {:node node
                              ;; what is still there after the loop
                              :names (vec (remove #(or (synthetic? %) (heap-name? %) ((declared-names init) %)) names))
                              :invariant? invariant?
                              :variant? (some? variant)
                              ;; it ends: it has a variant, or goes over what
                              ;; an `across` gives, which nothing it does
                              ;; changes when it is ghost code or a lemma's
                              :ends? (or (some? variant) (some? position))
                              :ghost? (boolean (:ghost ctx))})
    ;; After the loop: the invariant holds, and so does `until`.
    (let [after (cond->> (havoc ctx st0 names node invariant? :after)
                  position (with-seen-forgotten ctx node position invariant? :after))]
      (when position (across-facts! ctx after position))
      (assume-invariant! ctx after invariant)
      (assume! ctx (:path after) (:term (until-in after :assume)))
      (restore-scope st (cond-> after position (update :store dissoc (:pos position)))
                     (declared-names init)))))

(defn- value-of
  "NODE, the value a variable of KIND is given, translated in ST: `[]` is a
   new array of the variable's element kind."
  [ctx st node kind mode]
  (cond
    (and (array-kind kind) (empty-array? node))
    (array-literal ctx st node (:path st) mode (array-kind kind))
    ;; `{}`, `#{}`, `create Map[K, V]`: a new empty one of the variable's kind
    (and (collection? kind) (followed-collection? ctx kind) (empty-collection-node? node))
    (do (doseq [a (:args node)] (expression ctx st a (:path st) mode))
        (empty-collection! ctx kind))
    (and (collection? kind) (#{:map-literal :set-literal} (:type node)))
    (collection-literal ctx st node (:path st) mode kind)
    :else (expression ctx st node (:path st) mode)))

(defn- field-assignment
  "ST after the field of the object O (translated) whose heap variable is
   N, of kind K, is given the value of NODE."
  [ctx st n k o node]
  (let [[e st] (with-heap ctx st #(value-of ctx st node k :check))
        e (conform k e)
        v (if (and (compatible? k (:sort e)) (:term e) (not (:opaque e)))
            (:term e)
            (:term (fresh! ctx k {:opaque (or (:opaque e) node)})))]
    (second (with-heap ctx st #(write-field! ctx n (:term o) v)))))

(defn- forget-field
  "ST with the field F of every class unknown: some object's may have
   changed, at STMT."
  [ctx st f stmt]
  (reduce (fn [st n]
            (if (and (field-heap-name? n) (str/ends-with? n (str "." f)))
              (assoc-in st [:store n] (:term (fresh! ctx (heap-sort n) {:changed stmt :name n})))
              st))
          st (keys (heap-of st))))

(defn- member-assignment
  "ST after STMT, `o.f := v`: o's field f is given v. The target runs
   first. When o is not followed, the field f of every object is forgotten."
  [ctx st {:keys [object field value] :as stmt}]
  (let [[o st] (with-heap ctx st #(expression ctx st object (:path st) :check))
        c (ref-class (:sort o))]
    (if-let [[n k] (and c (not (:opaque o)) (field-of ctx c field))]
      (field-assignment ctx st n k o value)
      (let [[_ st] (with-heap ctx st #(expression ctx st value (:path st) :check))]
        (forget-field ctx st field stmt)))))

(declare statement*)

(defn- statement
  [ctx st stmt]
  (cond
    (= "false" (:path st)) st
    ;; Ghost code, which a run never runs (nex.ghost): it must raise
    ;; nothing, as a lemma's body must, and change nothing.
    (and (:ghost? stmt) (not (:ghost ctx)))
    (let [end (at ctx stmt nil (statement* (assoc ctx :total true :ghost true) st stmt))]
      (when (not= (heap-of st) (heap-of end))
        (swap! (:ghost-changes ctx) conj (or (:dbg/line stmt) @(:line ctx))))
      end)
    :else (at ctx stmt nil (statement* ctx st stmt))))

(defn- statement*
  [ctx st stmt]
  (case (:type stmt)
      :let (if (and (:synthetic stmt) (synthetic? (:target (:value stmt))) (= "item" (:method (:value stmt))))
             ;; the element an `across` gives
             (let [kind (get (:locals ctx) (:name stmt))
                   position (get (:across ctx) (:target (:value stmt)))]
               (cond
                 (and position kind (= kind (:kind position)))
                 (let [v (:term (fresh! ctx kind {:element (:name stmt)}))]
                   (assume! ctx (:path st) (str "(= " v " " ((:elem position) (heap-of st)
                                                             (get-in st [:store (:pos position)])) ")"))
                   (-> st (assoc-in [:store (:name stmt)] v) (assoc-in [:sorts (:name stmt)] kind)))
                 kind
                 (assoc-in (assoc-in st [:store (:name stmt)]
                                     (:term (fresh! ctx kind {:element (:name stmt)})))
                           [:sorts (:name stmt)] kind)
                 :else
                 (set-var ctx st (:name stmt) nil nil)))
             (let [kind (get (:locals ctx) (:name stmt))
                   [e st] (with-heap ctx st #(value-of ctx st (:value stmt) kind :check))]
               (set-var ctx st (:name stmt) kind e)))
      :assign (if (string? (:target stmt))
                (if-let [[fname k] (and (not (contains? (:store st) (:target stmt)))
                                        (not (contains? (:locals ctx) (:target stmt)))
                                        (:class ctx) (this-of st)
                                        (field-of ctx (:class ctx) (:target stmt)))]
                  ;; a field of `this`
                  (field-assignment ctx st fname k (this-of st) (:value stmt))
                (let [n (:target stmt)
                      kind (when (contains? (:store st) n) (get-in st [:sorts n]))
                      ;; `repeat`'s count goes up by 1 only while it is below
                      ;; an Integer, so that cannot overflow.
                      [e st] (with-heap ctx st #(value-of ctx st (:value stmt) kind
                                                          (if (synthetic? n) :assume :check)))]
                  (set-var ctx st n kind e)))
                ;; an element: not followed
                (second (with-heap ctx st #(expression ctx st (:value stmt) (:path st) :check))))
      :member-assign (member-assignment ctx st stmt)
      :if (if-statement ctx st stmt)
      :match (match-statement ctx st stmt)
      :raise (do
               ;; a lemma must raise nothing
               (when (:total ctx)
                 (oblige-only! ctx (:path st) "false" {:kind :raises :node stmt}))
               (-> (second (with-heap ctx st #(expression ctx st (:value stmt) (:path st) :check)))
                   (assoc :path "false")))
      :assert (reduce (fn [st {:keys [condition] :as a}]
                        (if condition
                          (let [[e st] (with-heap ctx st #(bool-or-fresh ctx st condition (:path st) :check))]
                            (oblige! ctx (:path st) (:term e)
                                     {:kind :assert :node condition :label (:label a) :opaque (:opaque e)
                                      :ghost? (:ghost? a)})
                            st)
                          st))
                      st (:assertions stmt))
      :call (if-let [position (and (= "next" (:method stmt)) (get (:across ctx) (:target stmt)))]
              ;; an `across` cursor moves on: the body never ends where it ends
              (update-in st [:store (:pos position)] #(str "(+ " % " 1)"))
              (second (with-heap ctx st #(expression ctx st stmt (:path st) :check))))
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

(declare obligations*)

(defn- object-values
  "For the objects of OBJS ([[name kind]], parameters and `this`), as they
   are where the routine starts: {:names [...] :defines [...]}, Z3's
   values to show for them: whether one is nil, whether two are the same
   object, and the value of each field followed of a value type, `a.f`,
   or `f` for `this`'s when no parameter of NAMES is named f."
  [ctx objs names]
  (let [parts (concat
               (for [[o k] objs :when (= 3 (count k))
                     :let [n (str o " = nil")]]
                 [n (str "(define-fun " (smt/symbol-for n) " () Bool (= " (smt/symbol-for o) " 0))")])
               (for [[[a _] [b _]] (for [[i x] (map-indexed vector objs) y (drop (inc i) objs)] [x y])
                     :let [n (str a " == " b)]]
                 [n (str "(define-fun " (smt/symbol-for n) " () Bool (= " (smt/symbol-for a) " "
                         (smt/symbol-for b) "))")])
               (for [[o k] objs
                     c (class-chain ctx (ref-class k))
                     [f fk] (get-in (:classes ctx) [c :fields])
                     :let [hn (field-heap-name c f)]
                     :when (and (#{:int :bool :str :char :real} fk) (contains? *field-kinds* hn))
                     :let [n (if (and (= "this" o) (not (contains? names f))) f (str o "." f))]]
                 [n (str "(define-fun " (smt/symbol-for n) " () " (sort-name fk) " (select "
                         (smt/symbol-for hn) " " (smt/symbol-for o) "))")]))]
    {:names (mapv first parts) :defines (mapv second parts)}))

(defn- mentioned
  "Every name NODES read or assign, or call. A call's target may be a bare
   name, `name.length`, kept as a string."
  [nodes]
  (set (remove nil?
               (mapcat (fn [n] (when (map? n)
                                 (case (:type n)
                                   :identifier [(:name n)]
                                   :call (cond-> [(:method n)] (string? (:target n)) (conj (:target n)))
                                   :member-assign [(:field n)]
                                   :assign (when (string? (:target n)) [(:target n)])
                                   nil)))
                       (tree-seq coll? seq nodes)))))

(defn- followed-fields
  "{heap name kind} of the fields ROUTINE may read or assign, of the
   program's CLASSES: each field followed whose name it names, or a
   routine it calls (by name, from BY-NAME, {name [routine]}) does, in its
   contract or body."
  ([routine classes by-name] (followed-fields routine classes by-name #{}))
  ([routine classes by-name extra]
  (let [parts (fn [r] [(:require r) (:ensure r) (:body r) (:rescue r)])
        names (loop [todo (into (mentioned (parts routine)) extra) seen #{}]
                (if-let [n (first todo)]
                  (if (contains? seen n)
                    (recur (disj todo n) seen)
                    (recur (into (disj todo n) (mentioned (map parts (get by-name n)))) (conj seen n)))
                  seen))]
    (into {} (for [[c {:keys [fields]}] classes
                   [f k] fields
                   ;; a field of a type parameter's, only in its own class's
                   ;; routines, whose type parameter it is: a subclass may
                   ;; give the class another type
                   :when (and k (contains? names f)
                              (or (not (generic? k)) (= c (:class routine))))]
               [(field-heap-name c f) k])))))

(defn- invariant-names
  "The names the invariants of the classes ROUTINE's objects may be of
   name: its own class, those of its parameters, result, locals and FIELDS,
   and those it makes, with each class above and below them."
  [routine classes fields]
  (let [chain (fn chain [c seen]
                (if (or (nil? c) (contains? seen c))
                  seen
                  (reduce #(chain %2 %1) (conj seen c) (get-in classes [c :parents]))))
        start (set (concat [(:class routine)]
                           (keep (comp ref-class :kind) (:params routine))
                           [(ref-class (:result routine))]
                           (keep ref-class (vals (:locals routine)))
                           (keep ref-class (vals fields))
                           (keep (fn [n] (when (and (map? n) (= :create (:type n))) (:class-name n)))
                                 (tree-seq coll? seq (:body routine)))))
        up (reduce (fn [acc c] (chain c acc)) #{} (remove nil? start))
        related (into up (for [[d _] classes :when (some up (chain d #{}))] d))]
    (mentioned (for [c related cl (get-in classes [c :invariant])] (:condition cl)))))

(defn- contract-writes?
  "Whether a clause of ROUTINE's contract, or of a loop's in its body, may
   change an array."
  [ctx routine]
  (writes? ctx (concat (map :condition (concat (:require routine) (:ensure routine)))
                       (for [n (tree-seq coll? seq (:body routine))
                             :when (and (map? n) (= :loop (:type n)))
                             part (concat [(:until n) (:variant n)] (map :condition (:invariant n)))]
                         part))
           false))

(defn- definitions-text
  "The SMT-LIB that gives Z3 the definitions DEFS ({name definition}) of
   those USED, and of those they use: each cycle of calls with one
   define-funs-rec, in the order the definitions were made, which puts
   each after those it uses."
  [defs used]
  (let [needed (loop [todo (vec used) seen #{}]
                 (if-let [[n & more] (seq todo)]
                   (if (or (seen n) (not (get defs n)))
                     (recur (vec more) seen)
                     (recur (into (vec more) (concat (:uses (get defs n)) (:group (get defs n))))
                            (conj seen n)))
                   seen))
        groups (->> (vals defs)
                    (filter #(and (:group %) (needed (:name %))))
                    (sort-by :order)
                    (map :group)
                    distinct)]
    (vec (for [g groups
               :let [ds (sort-by :name (map defs g))]
               line (concat
                     (for [d ds]
                       (str "(declare-fun " (out-symbol (:name d)) " ("
                            (str/join " " (map (comp sort-name second) (:params d))) ") "
                            (sort-name (:result d)) ")"))
                     [(str "(define-funs-rec ("
                           (str/join " " (for [d ds]
                                           (str "(" (def-symbol (:name d)) " ("
                                                (str/join " " (for [[sym k] (:params d)] (str "(" sym " " (sort-name k) ")")))
                                                ") " (sort-name (:result d)) ")")))
                           ") ("
                           (str/join " " (for [d ds]
                                           (str "(ite " (:pre d) " " (:body d) " "
                                                (applied (out-symbol (:name d)) (map first (:params d))) ")")))
                           "))")]
                     ;; where its precondition holds, it returns only where
                     ;; its body does not raise
                     (for [d ds]
                       (str "(define-fun " (returns-symbol (:name d)) " ("
                            (str/join " " (for [[sym k] (:params d)] (str "(" sym " " (sort-name k) ")")))
                            ") Bool (=> " (:pre d) " " (:returns d) "))")))]
           line))))

(def ^:private max-definition-size
  "The longest term a definition may be, in characters: an `if` that
   joins values doubles what follows it."
  200000)

(defn- closed-term
  "TERM, in which the only names are those of ALLOWED, but values that join
   others after an `if` (ORIGINS, fresh!), each replaced by the `ite` of
   what it joins. nil when another value nothing is known of is in it, or
   it grows too long."
  [term origins allowed]
  (loop [t term n 0]
    (let [syms (set (re-seq #"\|[^|]*\|" t))
          bad (remove #(or (allowed %) (str/starts-with? % "|def:")) syms)
          joins (map (fn [sym] [sym (:join (get origins sym))]) bad)]
      (cond
        (empty? bad) t
        (or (> n 1000) (> (count t) max-definition-size) (some (comp nil? second) joins)) nil
        :else (recur (reduce (fn [t [sym [x y path]]]
                               (str/replace t sym (str "(ite " path " " x " " y ")")))
                             t joins)
                     (inc n))))))

(declare obligations)

(defn definition-of
  "ROUTINE, a free function whose parameters are values or arrays of
   values, and whose result is a value, read as a definition
   (docs/proposals/static-contracts.md, Functions as definitions):
   {:name :params [[symbol kind]] :result :pre :body :uses}, its
   parameters followed by the heap variables it reads (definition-heap);
   its precondition and what it returns as terms of its parameters, and
   the definitions those use; or {:not reason} when what it returns is not
   one term. DEFS are the definitions made so far, and GROUP those of its
   cycle of calls, given as {name {:result kind}}, whose calls are terms
   too."
  [routine contracts opts defs group]
  (let [p (obligations routine contracts
                       (assoc opts :defining? true
                              :definitions (merge defs group)
                              :own #{}))
        {:keys [result pre returns origins heap]} (:defined p)
        params (into (mapv (fn [q] [(smt/symbol-for (:name q)) (:kind q)]) (:params routine))
                     ;; and what the arrays hold, as they are where it is called
                     (map (fn [n] [(smt/symbol-for n) (heap-sort n)]) (definition-heap routine)))
        allowed (set (map first params))
        body (when result (closed-term result origins allowed))
        pre-terms (map #(when % (closed-term % origins allowed)) pre)]
    (cond
      (and (contains? (:called p) (:name routine)) (not (contains? group (:name routine))))
      {:not "it calls itself, and has no variant"}
      (seq (:unfollowed p)) {:not "nex verify does not follow all of its body"}
      ;; a definition says what it returns, not what it changes
      (not-every? (fn [n] (= (smt/symbol-for n) (get heap n))) (definition-heap routine))
      {:not "it changes an array"}
      (or (nil? body) (some nil? pre-terms))
      {:not "what it returns is not a term of its parameters nex verify translates"}
      :else {:name (:name routine) :params params :result (:result routine)
             :pre (conj-all pre-terms) :body body
             ;; where it returns: else nothing is said of it
             :returns (or (when returns (closed-term returns origins allowed)) "true")
             :uses (set (filter #(contains? defs %) (:defs-used p)))})))

(defn obligations
  "The obligations of ROUTINE, as {:obligations [...] :unfollowed [...]
   :loops [...] :decls {symbol sort} :facts [term]}: each obligation with
   :kind, :node, :guard, :goal and :assumes; each loop with :node, :names
   (what it assigns), :invariant? and :variant?. CONTRACTS: {name routine}
   of the free functions calls may be judged by. OPTS: :changes?, whether
   a call or `create` node may change something (else every one may);
   :chaotic?, true when something may change an array at any time, as a
   task can, so that nothing it holds can be known; :pure?, whether a free
   function, by name, is pure, so that a call of it is followed into its
   body."
  ([routine contracts] (obligations routine contracts {}))
  ([routine contracts opts]
  (let [classes (or (:classes routine) {})
        by-name (or (:by-name opts) {})
        fields (followed-fields routine classes by-name)
        ;; and what the invariants it may assume or must show read
        fields (followed-fields routine classes by-name (invariant-names routine classes fields))
        named {"Integer" :int "Boolean" :bool "String" :str "Char" :char}
        ;; and those `create Map[K, V]` and `create Set[T]` name
        made (for [n (tree-seq coll? seq [(:require routine) (:ensure routine) (:body routine)])
                   :when (and (map? n) (= :create (:type n)))
                   :let [gk (mapv named (:generic-args n))]
                   :when (every? some? gk)
                   ck (case [(:class-name n) (count gk)]
                        ["Map" 2] [[:map (first gk) (second gk)]]
                        ["Set" 1] [[:set (first gk)]]
                        nil)]
               ck)
        collections (set (filter collection? (concat (map :kind (:params routine)) [(:result routine)]
                                                     (vals (:locals routine)) (vals fields) made)))]
    (binding [*field-kinds* fields
              *collection-kinds* (into {} (map (juxt kind-tag identity)) collections)]
      (obligations* routine contracts opts classes fields)))))

(defn- obligations*
  [routine contracts opts classes fields]
  (let [;; its ghost code marked (nex.ghost), lemma calls with it
        routine (update routine :body #(ghost/mark % (lemma-of contracts)))
        params (:params routine)
        collections (sort-by kind-tag (vals *collection-kinds*))
        ;; a map's or set's keys and values may be listed in an array
        kinds (set (concat (keep array-kind (concat (map :kind params) [(:result routine)] (vals (:locals routine))
                                                    (vals fields)
                                                    ;; and the arrays the free functions it calls take, so
                                                    ;; that one can be passed a new array
                                                    ;; (a generic one's, of its own type parameters, gives none)
                                                    (for [n (tree-seq coll? seq [(:require routine) (:body routine) (:ensure routine)])
                                                          :when (and (map? n) (= :call (:type n)) (nil? (:target n)))
                                                          q (:params (get contracts (:method n)))
                                                          :when (not (generic? (:kind q)))]
                                                      (:kind q))))
                           (for [ck collections
                                 x (if (map-kind? ck) [(second ck) (nth ck 2)] [(second ck)])
                                 :let [ak (if (keyword? x) x (array-kind x))]
                                 :when ak]
                             ak)))
        heap0 (merge (into {} (for [k (sort-by kind-tag kinds) n [(elems-name k) (length-name k)]] [n (smt/symbol-for n)]))
                     (into {} (for [ck collections
                                    n (if (map-kind? ck) [(keys-name ck) (vals-name ck) (size-name ck)]
                                          [(keys-name ck) (size-name ck)])]
                                [n (smt/symbol-for n)]))
                     (into {} (for [n (keys fields)] [n (smt/symbol-for n)])))
        constructor? (= :constructor (:kind routine))
        this-class (when (and (#{:method :constructor} (:kind routine)) (get-in classes [(:class routine) :followed?]))
                     (:class routine))
        ctx {:decls (atom {}) :assumes (atom []) :obligations (atom []) :unfollowed (atom [])
             :loops (atom []) :fresh (atom 0) :origins (atom {}) :contracts contracts
             :classes classes :class this-class :routines (or (:routines opts) {})
             :routine routine :summaries (:summaries opts)
             ;; the clauses of calls to settle (ask-precondition!)
             :unsettled (:unsettled opts)
             ;; the `fn` literals: a function value may be any of them
             :closures (:closures opts)
             :effect-of (:effect-of opts) :implicit? (:implicit? opts)
             :objects (atom [])
             ;; each interval's value where it was last evaluated
             :intervals (atom {})
             :assumed (atom [])
             :unchecked-clauses (atom [])
             :made (atom {})
             :line (atom (:line routine)) :phase (atom nil)
             :locals (:locals routine)
             :heap (atom heap0) :refs (atom {}) :changes? (:changes? opts)
             :pure? (:pure? opts)
             ;; functions used as definitions, and the names of the
             ;; routine's own cycle of calls, whose definitions its proof
             ;; does not use; the free functions its proof calls, and the
             ;; definitions it uses
             :definitions (or (:definitions opts) {})
             :own (or (:own opts) #{(:name routine)})
             :called (atom #{})
             :defs-used (atom #{})
             ;; the lemmas its proof calls; and, for a lemma, that its body
             ;; must raise nothing, since what it ensures is assumed where
             ;; it is called but a run never runs it
             :lemmas-used (atom #{})
             :total (boolean (:lemma? routine))
             ;; the ghost statements that may change something
             :ghost-changes (atom [])
             :captured (captured-names [(:body routine) (:require routine) (:ensure routine)])}
        ;; A contract that changes an array: what any holds is known nowhere.
        ctx (assoc ctx :chaotic (boolean (or (:chaotic? opts) (contract-writes? ctx routine))))
        ctx (assoc ctx :defined (atom nil))
        ;; Where Nex checks `this`'s invariant (call-names): on entry when
        ;; every call is qualified and none is made by an invariant; on
        ;; exit when some call is qualified. Not known, neither is assumed.
        names (:call-names opts)
        assume-this? (boolean (and this-class (not constructor?) names
                                   (not (contains? (:bare names) (:name routine)))
                                   (not (contains? (:validating names) (:name routine)))))
        obliged-at-end? (or (nil? names)
                            (not (contains? (:bare names) (:name routine)))
                            (contains? (:qualified names) (:name routine)))
        entry (cond-> (merge (into {} (map (fn [p] [(:name p) (smt/symbol-for (:name p))]) params)) heap0)
                this-class (assoc "this" (smt/symbol-for "this")))
        _ (doseq [p params] (swap! (:decls ctx) assoc (:name p) (:kind p)))
        _ (when this-class
            (swap! (:decls ctx) assoc "this" [:ref this-class])
            (known-object! ctx [:ref this-class] (smt/symbol-for "this")))
        _ (doseq [p params] (known-object! ctx (:kind p) (smt/symbol-for (:name p))))
        this-sym (smt/symbol-for "this")
        ;; A constructor runs on a new object: none of those passed in, and
        ;; with each field at its type's default. An attached object's
        ;; field has none it can be read with.
        _ (when (and constructor? this-class)
            (doseq [p params :when (ref-class (:kind p))]
              (assume! ctx "true" (str "(not (= " this-sym " " (smt/symbol-for (:name p)) "))"))))
        _ (doseq [[n _] heap0] (swap! (:decls ctx) assoc n (heap-sort n)))
        _ (when (and constructor? this-class)
            (doseq [[hn k] fields
                    :when (some #(str/starts-with? hn (str "#field:" % ".")) (class-chain ctx this-class))
                    :let [v (cond
                              (array-kind k) (:term (allocate! ctx (array-kind k) "0" (empty-contents (array-kind k))))
                              (collection? k) (:term (empty-collection! ctx k))
                              (and (ref-class k) (= 3 (count k))) "0"
                              (or (#{:int :bool :str :char :real} k) (opt-kind k)) (default-value k))]
                    :when v]
              (swap! (:heap ctx) update hn #(str "(store " % " " this-sym " " v ")"))))
        _ (doseq [p params :when (array-kind (:kind p))]
            (swap! (:refs ctx) update (array-kind (:kind p)) (fnil conj []) (smt/symbol-for (:name p))))
        _ (doseq [p params :when (collection? (:kind p))]
            (swap! (:refs ctx) update (:kind p) (fnil conj []) (smt/symbol-for (:name p))))
        ;; `result` starts as its type's default: an array, a new empty one
        result (when-let [k (:result routine)]
                 (cond
                   (array-kind k) (:term (allocate! ctx (array-kind k) "0" (empty-contents (array-kind k))))
                   ;; a map or a set, a new empty one
                   (collection? k) (:term (empty-collection! ctx k))
                   ;; an object, nil
                   (ref-class k) "0"
                   :else (default-value k)))
        st {:store (cond-> (merge entry @(:heap ctx)) result (assoc "result" result))
            :sorts (cond-> (merge (into {} (map (fn [p] [(:name p) (:kind p)]) params))
                                  (into {} (map (fn [[n _]] [n (heap-sort n)]) heap0)))
                     (:result routine) (assoc "result" (:result routine))
                     this-class (assoc "this" [:ref this-class]))
            :path "true"
            :old entry}
        ;; the terms of its precondition, when its definition is read
        pre (atom [])
        ;; whether its body may change an array, a map, a set or a field
        changed (atom false)
        starts (atom nil)
        ends (atom nil)]
    ;; The precondition held, or the routine did not run. A redefinition's
    ;; own may not: it runs where an ancestor's holds, and what holds is
    ;; what Nex checks in its place.
    (doseq [{:keys [condition]} (if (contains? routine :entry-require)
                                  (:entry-require routine)
                                  (:require routine))
            :when condition]
      (let [e (in-state ctx st #(expression (dissoc ctx :total) st condition "true" :assume))]
        (when (:defining? opts) (swap! pre conj (when (and (= :bool (:sort e)) (not (:opaque e))) (:term e))))
        (when (= :bool (:sort e)) (assume! ctx "true" (:term e)))))
    ;; Invariants that hold where the routine starts: of `this`, checked
    ;; there when every call of the routine is qualified; and of each
    ;; object passed in, assumed (docs/proposals/static-contracts.md,
    ;; Decision 13), but of one that may be `this` while its invariant
    ;; may not hold.
    (when assume-this?
      (in-state ctx st #(invariant! ctx this-sym this-class (invariant-of ctx this-class) "true" :assume nil nil)))
    (doseq [p params
            :let [c (ref-class (:kind p))]
            :when (and c (get-in classes [c :followed?]) (seq (invariant-of ctx c)))
            :let [ps (smt/symbol-for (:name p))
                  guard (conj-all [(when (= 3 (count (:kind p))) (str "(not (= " ps " 0))"))
                                   (when (and this-class (not assume-this?) (not constructor?))
                                     (str "(not (= " ps " " this-sym "))"))])]]
      (swap! (:assumed ctx) conj (:name p))
      (in-state ctx st #(invariant! ctx ps c (invariant-of ctx c) guard :assume nil nil)))
    ;; What is known where the body starts: Z3 can tell when nothing meets it.
    (reset! starts {:kind :never-called :reach? true :guard "true" :goal "false" :assumes @(:assumes ctx)})
    (let [;; a routine with a variant in a cycle of calls: each call in
          ;; the cycle its body makes must make the variant smaller
          ;; (recursion-obligation!), than this, where it starts
          ctx (assoc ctx :recursion
                     (atom (when (and (:variant routine) (:cycle routine))
                             {:cycle (:cycle routine)
                              :v0 (in-state ctx st #(int-or-fresh ctx st (:variant routine) "true" :assume))})))
          start-heap (heap-of st)
          end (statements ctx st (:body routine))
          _ (reset! changed (not= start-heap (heap-of end)))
          ;; and where it ends, before what must hold there is assumed
          _ (reset! ends {:kind :never-ends :reach? true :guard (:path end) :goal "false" :assumes @(:assumes ctx)})
          _ (reset! (:recursion ctx) nil)
          _ (when (:defining? opts)
              (reset! (:defined ctx) {:result (get-in end [:store "result"]) :pre @pre
                                      :returns (:path end) :origins @(:origins ctx)
                                      ;; what the arrays hold where it ends
                                      :heap (heap-of end)}))]
      ;; Its own postcondition, and each it inherits: that one is shown at
      ;; the routine, since it may be written in another file.
      (doseq [{:keys [condition label from] :as clause} (:ensure routine)
              :when condition
              :let [[ctx end] (as-inherited ctx end params clause)]]
        (at ctx (when-not from condition) nil
          (let [e (in-state ctx end #(bool-or-fresh (dissoc ctx :total) end condition (:path end) :check))]
            (oblige! ctx (:path end) (:term e)
                     {:kind :ensure :node condition :label label :opaque (:opaque e)}))))
      ;; The invariant of `this` where it ends: of each class whose objects
      ;; may run the routine, the class's own or one below that does not
      ;; declare a routine of its own of that name. Nex checks it there for
      ;; a constructor, and for a qualified call.
      (when (and this-class (or constructor? obliged-at-end?))
        (let [m (:name routine)
              runs-it? (fn [d info]
                         ;; not an instance of a generic class: its routines
                         ;; and invariant are its class's, which this is or
                         ;; is below
                         (and (some #{this-class} (class-chain ctx d)) (not (:deferred? info))
                              (not (:instance-of info))
                              (or (= d this-class)
                                  (if constructor?
                                    (= (routine-key (constructor-of ctx d m)) (routine-key routine))
                                    (not (contains? (:routines info) m))))))
              clauses (vec (distinct (mapcat (fn [[d info]] (when (runs-it? d info) (invariant-of ctx d)))
                                             (:classes ctx))))]
          (in-state ctx end #(invariant! ctx this-sym this-class clauses (:path end) :check :class-invariant nil)))))
    {:obligations @(:obligations ctx)
     :called @(:called ctx)
     :defs-used @(:defs-used ctx)
     :lemmas-used @(:lemmas-used ctx)
     :ghost-changes @(:ghost-changes ctx)
     :changes? @changed
     ;; that no state gets where its body starts, and where it ends, each as
     ;; an obligation would ask it: proved, it is a gap (nex.verify)
     :starts @starts
     :ends @ends
     ;; the definitions its queries need, in the order they were made
     :definitions (definitions-text (:definitions ctx) @(:defs-used ctx))
     :defined @(:defined ctx)
     :assumed-invariants (vec (distinct @(:assumed ctx)))
     :unchecked-clauses (vec (distinct @(:unchecked-clauses ctx)))
     :unfollowed @(:unfollowed ctx)
     :loops @(:loops ctx)
     :decls @(:decls ctx)
     :facts (vec (mapcat (fn [p] (smt/range-facts (:name p) (:range p))) params))
     :params (mapv :name params)
     :arrays (into {} (keep (fn [p] (when-let [k (array-kind (:kind p))] [(:name p) k]))) params)
     ;; a constructor's object is new: none of its values is an input
     :objects (object-values ctx (cond-> (vec (keep (fn [p] (when (ref-class (:kind p)) [(:name p) (:kind p)])) params))
                                   (and this-class (not constructor?)) (conj ["this" [:ref this-class]]))
                             (set (map :name params)))}))

(def shown-elements
  "How many of an array parameter's elements Z3 is asked for: a run can
   only be given an array that short."
  8)

(defn array-value-name
  "The name Z3 gives the length of the array parameter P (I nil), or its
   element at I."
  [p i]
  (str p "#" (if i i "length")))

(defn- array-values
  "For each array parameter, of ARRAYS ({name kind}): {:names [...] :defines
   [...] :small [...]}, the names of its length and first elements as Z3's
   values, their definitions, and what keeps them small for a run."
  [arrays]
  (let [parts (for [[p k] (sort-by key arrays)
                    :let [len (array-value-name p nil)
                          contents (str "(select " (smt/symbol-for (elems-name k)) " " (smt/symbol-for p) ")")]]
                {:names (into [p len] (map #(array-value-name p %) (range shown-elements)))
                 :defines (into [(str "(define-fun " (smt/symbol-for len) " () Int (select "
                                      (smt/symbol-for (length-name k)) " " (smt/symbol-for p) "))")]
                                (for [i (range shown-elements)]
                                  (str "(define-fun " (smt/symbol-for (array-value-name p i)) " () "
                                       (sort-name k) " (select " contents " " i "))")))
                 :small (into [(str "(<= " (smt/symbol-for len) " " shown-elements ")")]
                              (when (= :int k)
                                (for [i (range shown-elements)
                                      :let [x (smt/symbol-for (array-value-name p i))]]
                                  (str "(<= (- 1000) " x " 1000)"))))})]
    {:names (vec (mapcat :names parts))
     :defines (vec (mapcat :defines parts))
     :small (vec (mapcat :small parts))}))

(defn- reads-real?
  "Whether the Z3 term TERM does anything with a Real: an operation, a
   comparison or a literal of floating point."
  [term]
  (boolean (re-find #"\(fp[ .]|\(_ (NaN|[+-]zero|[+-]oo) 11 53\)|\(_ to_fp " term)))

(defn- top-level-parts
  "The parts of the Z3 term TEXT, a list: what is between its parentheses,
   split where its own items end. A string literal and a quoted symbol are
   one item each, whatever they hold."
  [^String text]
  (let [n (count text)]
    (loop [i 1 depth 0 start 1 parts []]
      (if (>= i n)
        parts
        (let [c (.charAt text i)]
          (cond
            (= c \") (let [j (loop [j (inc i)]
                               (cond (>= j n) j
                                     (and (= \" (.charAt text j)) (< (inc j) n) (= \" (.charAt text (inc j)))) (recur (+ j 2))
                                     (= \" (.charAt text j)) j
                                     :else (recur (inc j))))]
                       (recur (inc j) depth start parts))
            (= c \|) (let [j (or (str/index-of text "|" (inc i)) n)] (recur (inc j) depth start parts))
            (= c \() (recur (inc i) (inc depth) start parts)
            (and (= c \)) (zero? depth)) (let [t (str/trim (subs text start i))]
                                          (recur (inc i) depth (inc i) (if (seq t) (conj parts t) parts)))
            (= c \)) (recur (inc i) (dec depth) start parts)
            (and (Character/isWhitespace c) (zero? depth))
            (let [t (str/trim (subs text start i))]
              (recur (inc i) depth (inc i) (if (seq t) (conj parts t) parts)))
            :else (recur (inc i) depth start parts)))))))

(defn- conjuncts
  "The conjuncts of the Z3 term TERM: its parts, at any depth, when it is
   an `and`, else TERM itself."
  [term]
  (if (str/starts-with? term "(and ")
    (mapcat conjuncts (rest (top-level-parts term)))
    [term]))

(defn- fact-parts
  "The facts the Z3 term TERM, a fact, says at once: its conjuncts, and of
   each implication, `(=> g c)`, one implication from g for each conjunct
   of c."
  [term]
  (mapcat (fn [part]
            (if (str/starts-with? part "(=> ")
              (let [[_ g c :as items] (top-level-parts part)]
                (if (= 3 (count items))
                  (map #(str "(=> " g " " % ")") (conjuncts c))
                  [part]))
              [part]))
          (conjuncts term)))

(defn- without-reals
  "What a query of a goal that reads no Real is told of what holds: of
   FACTS, ASSUMES and GUARD, the parts that do nothing with a Real
   (fact-parts). Telling Z3 less can only leave more unproved, never prove
   what is false: an implication whose condition reads a Real is left out
   whole, never weakened to one with less of its condition. What is known
   of Reals rarely bears on an Integer's or a String's, but it costs Z3
   most of its work, since it turns each floating-point operation into a
   circuit. [facts assumes guard]"
  [facts assumes guard]
  (let [kept (fn [fact] (if (reads-real? fact) (remove reads-real? (fact-parts fact)) [fact]))]
    ;; What reads no Real is kept as it is: the query of a routine with no
    ;; Real in it is the same as before Reals were followed.
    [(mapcat kept facts)
     (mapcat kept assumes)
     (if (reads-real? guard) (conj-all (remove reads-real? (conjuncts guard))) guard)]))

(defn- real-names
  "The fresh values ASSUMES define, each by a fact `(= |nex#n| term)`
   (real-named), whose term does something with a Real, or names one of
   these."
  [assumes]
  (let [defs (keep #(when-let [[_ sym term] (re-matches #"(?s)\(= (\|nex#\d+\|) (.*)\)" %)] [sym term])
                   assumes)]
    (loop [found #{}]
      (let [more (into found (for [[sym term] defs
                                   :when (and (not (found sym))
                                              (or (reads-real? term) (some #(str/includes? term %) found)))]
                               sym))]
        (if (= more found) found (recur more))))))

(defn- goal-reads-real?
  "Whether GOAL does something with a Real, itself or through a value
   ASSUMES define by one (real-names)."
  [goal assumes]
  (or (reads-real? goal)
      (let [names (real-names assumes)]
        (boolean (some #(str/includes? goal %) names)))))

(defn query
  "OBLIGATION of a routine whose obligations are PROVED (obligations), as a
   query for nex.z3/check: {:script :names :small}, SMALL what keeps the
   values of the names small enough for a run, beyond each Integer's
   bounds. With :reach?, whether any state gets there at all, it is told
   what holds of Reals too: that is all there is to go by."
  [{:keys [decls facts params arrays objects definitions]} {:keys [guard goal assumes loop-values reach?]}]
  (let [[facts assumes guard] (if (or reach? (goal-reads-real? goal assumes)) [facts assumes guard] (without-reals facts assumes guard))
        ;; values of a type parameter's sort, nothing a run can be given
        arrays (into {} (remove (comp tparam val)) arrays)
        av (array-values arrays)
        refs (set (keep (fn [[n sort]] (when (or (ref-class sort) (collection? sort) (generic? sort)
                                                 ;; nil, or a value: nothing a run is given yet
                                                 (opt-kind sort)
                                                 (some fn-kind (tree-seq vector? seq sort)))
                                         n))
                        decls))
        tparams (sort (distinct (keep tparam (mapcat #(tree-seq vector? seq %) (vals decls)))))
        fns? (some fn-kind (mapcat #(tree-seq vector? seq %) (vals decls)))]
  {:names (-> (vec (remove #(or (contains? arrays %) (contains? refs %)) params))
              (into (:names av))
              (into (:names objects))
              (into (sort (keys loop-values))))
   :small (:small av)
   ;; asked with a small work limit (nex.z3/reach-rlimit)
   :reach? (boolean reach?)
   :script (let [lines (vec
            (concat
             ;; function values', of which nothing is known
             (when fns? ["(declare-sort |Fn| 0)" "(declare-const |default:Fn| |Fn|)"])
             ;; each type parameter's sort, and its `=`, of which nothing is known
             (for [t tparams
                   line [(str "(declare-sort " (tparam-sort-name t) " 0)")
                         (str "(declare-fun " (tparam-eq-name t) " (" (tparam-sort-name t) " "
                              (tparam-sort-name t) ") Bool)")
                         (str "(declare-const " (default-value [:tparam t]) " " (tparam-sort-name t) ")")]]
               line)
             (for [[n sort] (sort-by key decls)]
               (str "(declare-const " (smt/symbol-for n) " " (sort-name sort) ")"))
             ;; the functions used as definitions
             definitions
             (:defines av)
             (:defines objects)
             ;; Every Integer fits in 64 bits, and every String in Java's limit.
             (for [[n sort] (sort-by key decls) :when (= :int sort)]
               (str "(assert (int64 " (smt/symbol-for n) "))"))
             (for [[n sort] (sort-by key decls) :when (= :str sort)]
               (str "(assert " (smt/string-length-limit (smt/symbol-for n)) ")"))
             (for [[n sort] (sort-by key decls) :when (= :char sort)]
               (str "(assert (= (str.len " (smt/symbol-for n) ") 1))"))
             ;; what holds of the value of one that may be nil, where it is not
             (for [[n sort] (sort-by key decls) :when (opt-kind sort)
                   f (value-facts sort (smt/symbol-for n))]
               (str "(assert " f ")"))
             ;; an attached object is not nil
             (for [[n sort] (sort-by key decls) :when (and (ref-class sort) (= 2 (count sort)))]
               (str "(assert (not (= " (smt/symbol-for n) " 0)))"))
             (for [f facts] (str "(assert " f ")"))
             (for [a assumes] (str "(assert " a ")"))
             [(str "(assert " guard ")")
              (str "(assert " (negate goal) ")")]))
                 ;; after the sorts of the type parameters, the datatypes of
                 ;; the values that may be nil the rest names
                 k (+ (if fns? 2 0) (* 3 (count tparams)))]
             (str/join "\n" (concat (subvec lines 0 k)
                                    (opt-declarations (str/join "\n" (subvec lines k)))
                                    (subvec lines k))))}))
