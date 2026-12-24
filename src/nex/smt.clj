(ns nex.smt
  "Nex conditions in SMT-LIB, the language Z3 reads
   (docs/proposals/static-contracts.md, step 6).

   An obligation becomes a *query*: the facts known where a call is made,
   then the opposite of the condition to prove. Z3 is asked whether any
   values make all of them true. `unsat` means none do, so the condition
   holds for every value the facts allow; `sat` gives values that break it,
   which may be impossible in practice when a fact was left out.

   The translation must never claim more than is true:

   - Z3's integers have no limit, but each Nex `Integer` fits in 64 bits,
     and an operation whose result does not raises. So each operation's
     result must fit, as part of the condition to prove (its *safe* part).
     In a contract, arithmetic does not overflow (nex.exact): an operation
     whose parent takes its exact value need not fit, `MIN / -1` included;
     one whose value is used as an Integer, as a feature's argument, must.
     `and`, `or`, `implies` and `when` run their other sides only when
     needed, and so the safe part asks only that what runs not raise.
   - `/` rounds toward zero in Nex, not in SMT-LIB, and `%` takes the sign
     of what is divided. Both raise for a zero divisor, and `/` for
     `MIN / -1`.
   - A String's `length` counts characters, as Z3's `str.len` does, and so
     do its `index_of`, `substring` and `char_at`, which are Z3's too, as
     are `contains`, `starts_with` and `ends_with`. `char_at` and
     `substring` raise for a position outside the string. Z3's characters
     go up to U+2FFFF; a literal with a larger one is not translated.
   - A Char is a String of one character, ordered by code point, as Nex
     orders Chars and Z3 strings; its code is never translated (see
     char-literal).
   - A part of a condition this cannot translate (a feature call, a name
     whose type it does not know, a `Real`) is never guessed at: a fact
     with one is left out, which only weakens the query, and a condition to
     prove with one is not sent at all.

   Names are written as quoted symbols, `|count|`, so that no Nex name can
   clash with a word of SMT-LIB."
  (:require [clojure.string :as str]
            [nex.exact :as exact]
            [nex.ranges :as ranges]))

(def ^:private ^:dynamic *exact-operand*
  "The node whose parent, being translated, takes its exact value."
  nil)

(defn- exact-value?
  "Whether NODE, being translated, may give an Integer outside 64 bits: it
   computes exactly, for a parent that takes its exact value."
  [node]
  (and (exact/marked? node) (identical? *exact-operand* node)))

(defn- fits
  "The safe part that NODE's value TERM fits in an Integer: none when NODE
   may give one that does not (exact-value?)."
  [node term]
  (when-not (exact-value? node) (str "(int64 " term ")")))

(declare translate)

(defn- operand
  "CHILD, an operand of PARENT, translated: an exact one when PARENT is
   marked, as it then takes CHILD's exact value."
  [ctx parent child]
  (if (exact/marked? parent)
    (binding [*exact-operand* child] (translate ctx child))
    (translate ctx child)))

(def ^:private MIN Long/MIN_VALUE)
(def ^:private MAX Long/MAX_VALUE)

(def preamble
  "What every query begins with: 64-bit bounds, and Nex's `/` and `%`."
  (str/join
   "\n"
   ["(set-option :produce-models true)"
    "(set-option :smt.random_seed 0)"
    "(set-logic ALL)"
    (str "(define-fun nex-min () Int (- " (- (biginteger MIN)) "))")
    (str "(define-fun nex-max () Int " MAX ")")
    "(define-fun int64 ((x Int)) Bool (and (<= nex-min x) (<= x nex-max)))"
    ;; rounds toward zero
    "(define-fun nex-div ((x Int) (y Int)) Int"
    "  (ite (= (>= x 0) (> y 0)) (div (abs x) (abs y)) (- (div (abs x) (abs y)))))"
    ;; the sign of x
    "(define-fun nex-mod ((x Int) (y Int)) Int (- x (* y (nex-div x y))))"
    ;; `b ^ e`, known only by the facts nex.prove gives of each power
    ;; (power-term): it is not defined here, since Z3 does badly with a
    ;; recursive definition
    "(declare-fun nex-pow (Int Int) Int)"]))

(def ^:private conversions
  "What a query that converts between Integers and Strings begins with,
   after the preamble. Only such a query has it: a String sort can make Z3
   bring in its strings solver."
  (str/join
   "\n"
   [;; `to_string` of an Integer
    "(define-fun nex-int-string ((n Int)) String"
    "  (ite (>= n 0) (str.from_int n) (str.++ \"-\" (str.from_int (- n)))))"
    ;; how many digits n >= 0 has
    (str "(define-fun nex-digit-count ((n Int)) Int "
         (apply str (for [k (range 1 19)] (str "(ite (< n " (.pow (biginteger 10) k) ") " k " ")))
         "19" (apply str (repeat 18 ")")) ")")
    ;; `to_integer` of a String. Nex parses the digits after an optional
    ;; `-`, then negates: so a run of ASCII digits whose value fits, or `-`
    ;; and one, is known. Anything else Nex parses (`_`, `0x`, spaces, other
    ;; scripts' digits) is some value of the string, nex-parse, or raises
    "(define-fun nex-unsigned ((s String)) Bool"
    "  (and (str.in_re s (re.+ (re.range \"0\" \"9\"))) (<= (str.to_int s) nex-max)))"
    "(define-fun nex-plain-integer ((s String)) Bool"
    "  (or (nex-unsigned s) (and (str.prefixof \"-\" s) (nex-unsigned (str.substr s 1 (- (str.len s) 1))))))"
    "(declare-fun nex-parse (String) Int)"
    "(define-fun nex-to-integer ((s String)) Int"
    "  (ite (nex-unsigned s) (str.to_int s)"
    "    (ite (nex-plain-integer s) (- (str.to_int (str.substr s 1 (- (str.len s) 1))))"
    "      (nex-parse s))))"]))

(defn preamble-for
  "The preamble SCRIPT needs: the conversions only when it uses them."
  [script]
  (if (re-find #"\(nex-(int-string|digit-count|unsigned|plain-integer|to-integer) " script)
    (str preamble "\n" conversions)
    preamble))

;; ---------------------------------------------------------------------------
;; Terms

(defn symbol-for
  "Nex name NAME as an SMT-LIB symbol."
  [name]
  (str "|" name "|"))

(defn int-literal [v]
  (if (neg? v) (str "(- " (- (biginteger v)) ")") (str v)))

(defn- bits-text
  "V's lowest N bits, as binary digits."
  [v n]
  (let [s (Long/toBinaryString v)]
    (str (apply str (repeat (- n (count s)) \0)) (subs s (max 0 (- (count s) n))))))

(defn real-literal
  "Double D as an SMT-LIB 64-bit floating-point literal, exactly: its sign,
   exponent and significand bits; NaN as Z3's one NaN, since Nex never
   tells one NaN from another."
  [d]
  (let [d (double d)]
    (if (Double/isNaN d)
      "(_ NaN 11 53)"
      (let [bits (Double/doubleToRawLongBits d)]
        (str "(fp #b" (bits-text (unsigned-bit-shift-right bits 63) 1)
             " #b" (bits-text (bit-and (unsigned-bit-shift-right bits 52) 0x7FF) 11)
             " #b" (bits-text (bit-and bits 0xFFFFFFFFFFFFF) 52) ")")))))

(def ^:private max-z3-char 0x2FFFF)

(defn string-literal
  "Nex string S as an SMT-LIB string literal, or nil when S has a character
   Z3 cannot hold. Every character but printable ASCII is written
   `\\u{...}`, and so is `\\`, which would otherwise start an escape."
  [^String s]
  (let [cps (.toArray (.codePoints s))]
    (when (every? #(<= % max-z3-char) cps)
      (str "\""
           (apply str (map (fn [cp]
                             (cond
                               (= cp 34) "\"\""
                               (and (<= 32 cp 126) (not= cp 92)) (str (char cp))
                               :else (format "\\u{%x}" cp)))
                           cps))
           "\""))))

(def ^:private max-char-literal
  "The largest Char literal translated. A Char is a String of one character
   in Z3, compared as Z3 compares strings, by code point; Z3's characters end
   at U+2FFFF, but Nex's at U+10FFFF. A proof stays true for text with larger
   characters as long as there is room above every literal for them, in the
   same order: this leaves 4095 places."
  0x2F000)

(defn char-literal
  "The Char with code point CP as a one-character SMT-LIB string, or nil
   when it is too large to translate (max-char-literal)."
  [cp]
  (when (and (integer? cp) (<= 0 cp max-char-literal))
    (string-literal (String. (Character/toChars (int cp))))))

(defn- conj-all
  "The conjunction of the terms in PARTS, leaving out nil (true)."
  [parts]
  (let [parts (remove nil? parts)]
    (case (count parts)
      0 nil
      1 (first parts)
      (str "(and " (str/join " " parts) ")"))))

(defn- implies [a b]
  (when b (str "(=> " a " " b ")")))

(defn- t
  "A translated part: its SORT (:int, :bool or :str), its TERM, and SAFE, a
   term that holds when evaluating it raises nothing (nil: always)."
  [sort term safe]
  {:sort sort :term term :safe safe})

(def ^:private comparison-ops {"<" "<" "<=" "<=" ">" ">" ">=" ">="})

(declare translate)

(defn- translate-binary
  [ctx {:keys [operator left right] :as node}]
  (let [l (operand ctx node left)
        r (operand ctx node right)]
    (when (and l r)
      (let [ls (:sort l) rs (:sort r)
            lt (:term l) rt (:term r)]
        (case operator
          ("and" "or" "implies")
          (when (= :bool ls rs)
            (t :bool
               (str "(" ({"and" "and" "or" "or" "implies" "=>"} operator) " " lt " " rt ")")
               ;; the right side runs only when the left does not decide
               (conj-all [(:safe l)
                          (implies (if (= "or" operator) (str "(not " lt ")") lt) (:safe r))])))

          ("=" "/=")
          ;; not objects: `=` of two objects may call `equals`, which an
          ;; object of a query (unknown-value) does not follow
          (when (and (= ls rs) (not= :obj ls))
            (let [eq (str "(= " lt " " rt ")")]
              (t :bool (if (= "=" operator) eq (str "(not " eq ")"))
                 (conj-all [(:safe l) (:safe r)]))))

          ("<" "<=" ">" ">=")
          ;; Strings are ordered by Java's UTF-16 units in Nex, which Z3
          ;; does not follow; Chars by code point, which it does.
          (cond
            (= :int ls rs)
            (t :bool (str "(" (comparison-ops operator) " " lt " " rt ")")
               (conj-all [(:safe l) (:safe r)]))
            (= :char ls rs)
            (t :bool (case operator
                       "<" (str "(str.< " lt " " rt ")")
                       "<=" (str "(str.<= " lt " " rt ")")
                       ">" (str "(str.< " rt " " lt ")")
                       ">=" (str "(str.<= " rt " " lt ")"))
               (conj-all [(:safe l) (:safe r)]))
            :else nil)

          ("+" "-" "*")
          (cond
            (= :int ls rs)
            (let [term (str "(" operator " " lt " " rt ")")]
              (t :int term (conj-all [(:safe l) (:safe r) (fits node term)])))
            (and (= "+" operator) (= :str ls rs))
            (t :str (str "(str.++ " lt " " rt ")") (conj-all [(:safe l) (:safe r)]))
            :else nil)

          ("/" "%")
          (when (= :int ls rs)
            (let [term (str "(" (if (= "/" operator) "nex-div" "nex-mod") " " lt " " rt ")")]
              (t :int term
                 (conj-all [(:safe l) (:safe r)
                            (str "(not (= " rt " 0))")
                            (when (= "/" operator) (fits node term))]))))
          nil)))))

(defn- translate-string-feature
  "NODE, a call of a feature of the String S (translated) with ARGS
   (translated), or nil when it is not one followed."
  [{:keys [method]} s args]
  (let [[a b] (map :term args)
        st (:term s)
        safe (conj-all (cons (:safe s) (map :safe args)))]
    (case [method (mapv :sort args)]
      ["index_of" [:str]] (t :int (str "(str.indexof " st " " a " 0)") safe)
      ["contains" [:str]] (t :bool (str "(str.contains " st " " a ")") safe)
      ["starts_with" [:str]] (t :bool (str "(str.prefixof " a " " st ")") safe)
      ["ends_with" [:str]] (t :bool (str "(str.suffixof " a " " st ")") safe)
      ["char_at" [:int]] (t :char (str "(str.at " st " " a ")")
                            (conj-all [safe (str "(<= 0 " a ")") (str "(< " a " (str.len " st "))")]))
      ["substring" [:int :int]] (t :str (str "(str.substr " st " " a " (- " b " " a "))")
                                   (conj-all [safe (str "(<= 0 " a ")") (str "(<= " a " " b ")")
                                              (str "(<= " b " (str.len " st "))")]))
      ["to_string" []] (t :str st safe)
      ;; raises for some strings: known not to only for a plain integer
      ["to_integer" []] (t :int (str "(nex-to-integer " st ")")
                           (conj-all [safe (str "(nex-plain-integer " st ")")]))
      nil)))

(defn- translate-value-feature
  "NODE, a call of a feature of the Integer, Boolean or Char V (translated)
   with ARGS (translated), or nil when it is not one followed."
  [{:keys [method] :as node} v args]
  (let [[a] (map :term args)
        vt (:term v)
        safe (conj-all (cons (:safe v) (map :safe args)))]
    (case [(:sort v) method (mapv :sort args)]
      [:int "to_string" []] (t :str (str "(nex-int-string " vt ")") safe)
      [:int "to_integer" []] (t :int vt safe)
      [:int "abs" []] (t :int (str "(abs " vt ")") (conj-all [safe (fits node (str "(abs " vt ")"))]))
      [:int "min" [:int]] (t :int (str "(ite (> " vt " " a ") " a " " vt ")") safe)
      [:int "max" [:int]] (t :int (str "(ite (< " vt " " a ") " a " " vt ")") safe)
      ;; whether the operation would not raise
      [:int "can_add" [:int]] (t :bool (str "(int64 (+ " vt " " a "))") safe)
      [:int "can_subtract" [:int]] (t :bool (str "(int64 (- " vt " " a "))") safe)
      [:int "can_multiply" [:int]] (t :bool (str "(int64 (* " vt " " a "))") safe)
      [:bool "to_string" []] (t :str (str "(ite " vt " \"true\" \"false\")") safe)
      [:char "to_string" []] (t :str vt safe)
      [:char "to_integer" []] (t :int (str "(str.to_code " vt ")") safe)
      nil)))

(def ^:private fun-sort-name
  "The SMT-LIB sort of a value of each kind an unknown value's function
   takes or gives (unknown-value). A Char is a String of one character."
  {:int "Int" :bool "Bool" :str "String" :char "String" :obj "Obj"})

(declare string-length-limit)

(defn- declare-const!
  "Note in CTX's :state that NAME is a constant of SORT, with the facts a
   value of SORT has."
  [ctx name sort]
  (let [x (symbol-for name)]
    (vswap! (:state ctx) (fn [st]
                           (if (contains? (:consts st) name)
                             st
                             (cond-> (assoc-in st [:consts name] sort)
                               (= :int sort) (update :defs conj (str "(int64 " x ")"))
                               (= :str sort) (update :defs conj (string-length-limit x))))))))

(def ^:private max-collection-length
  "The most elements a Nex collection holds: a Java array's limit."
  Integer/MAX_VALUE)

(defn- literal-value
  "NODE, an array, set or map literal with condition-key KEY, as a new
   object whose length is known: an array's, its number of elements, each
   known too when they are values; a set's or a map's, at most that, since
   its elements or keys may repeat, and at least 1 when it has any."
  [ctx key node {:keys [base]}]
  (let [n (or (get-in @(:state ctx) [:literals key])
              (let [n (str "#literal" (count (:literals @(:state ctx))))]
                (vswap! (:state ctx) assoc-in [:literals key] n)
                n))
        x (symbol-for n)
        f (str base ".length/0:int")
        len (str "(" (symbol-for f) " " x ")")
        parts (if (= :map-literal (:type node)) (map :key (:entries node)) (:elements node))
        count* (count parts)
        elements (when (= :array-literal (:type node)) (mapv #(translate ctx %) (:elements node)))
        element-sort (when (and (seq elements) (every? some? elements)
                                (apply = (map :sort elements))
                                (#{:int :bool :str} (:sort (first elements))))
                       (:sort (first elements)))]
    (vswap! (:state ctx) (fn [st]
                           (-> st
                               (assoc-in [:consts n] :obj)
                               (assoc-in [:funs f] [["Obj"] "Int"]))))
    (vswap! (:state ctx) update :defs into
            (cond
              (= :array-literal (:type node)) [(str "(= " len " " count* ")")]
              (zero? count*) [(str "(= " len " 0)")]
              :else [(str "(<= 1 " len ")") (str "(<= " len " " count* ")")]))
    (when element-sort
      (let [g (str "Array.get/1:" (name element-sort))]
        (vswap! (:state ctx) assoc-in [:funs g] [["Obj" "Int"] (fun-sort-name element-sort)])
        (vswap! (:state ctx) update :defs into
                (map-indexed (fn [i e] (str "(= (" (symbol-for g) " " x " " i ") " (:term e) ")")) elements))))
    (t :obj x nil)))

(declare translate)

(defn- postcondition-facts!
  "Note in CTX's :state, as facts, the postcondition of the call INFO
   (nex.typechecker/call-kinds' :ensures, read at the call, `result` as
   the call): each clause holds where its precondition does, since a
   routine whose precondition holds is taken to return (Decision 1), and
   it returns only where its postcondition holds (Decision 2). A clause
   this cannot translate is left out, and so are all when the precondition
   cannot be. Not for a call in a postcondition (:in-ensure?): a routine's
   own postcondition may call it again."
  [ctx {:keys [ensures requires has-require?]}]
  (when (and (seq ensures) (not (:in-ensure? ctx)) (not has-require?))
    (let [c (assoc ctx :in-ensure? true :fact? true :depth 1)
          rs (map #(translate c (:condition %)) requires)]
      (when (every? #(= :bool (:sort %)) rs)
        (doseq [{:keys [condition]} ensures
                :let [e (translate c condition)]
                :when (= :bool (:sort e))]
          (vswap! (:state ctx) update :defs conj
                  (if (seq rs)
                    (str "(=> " (conj-all (map :term rs)) " " (:term e) ")")
                    (:term e))))))))

(defn- unknown-value
  "NODE, a call or a name this does not follow otherwise, as a value Z3
   does not know (docs/proposals/calls-in-conditions.md): from CTX's
   :calls, {condition-key info} (nex.typechecker/call-kinds), or nil when
   it is not there. A name is a constant; a call, the application of a
   function, declared with no definition, to its target and arguments, so
   that the same call of the same values gives one value. One of value
   type is named by its :text, so that Z3's values name it as written.

   Its safe part, where CTX is not a fact's (:fact?): none for a field, a
   constant or a built-in feature, nor for a call that CTX's :returned
   says a known condition holds. For any other, its precondition, read at
   the call, must hold, and a routine with none raises nothing (Decision
   1). Only one level of preconditions is read (:depth): a call in one,
   whose own precondition is not known to hold, is not translated."
  [ctx node]
  (let [key (ranges/condition-key node)
        {:keys [kind how text] :as info} (get (:calls ctx) key)
        sort-name #(get fun-sort-name %)]
    (when (and info (:state ctx))
      (case how
        :name
        (when-let [n (if (= :this (:type node)) "this" (ranges/bound-name node))]
          (declare-const! ctx n kind)
          (when-let [k (:array-of info)]
            (vswap! (:state ctx) assoc-in [:arrays n] k))
          (t kind (symbol-for n) nil))
        :literal
        (literal-value ctx key node info)
        ;; a call
        (let [this (when (:this? info)
                     (declare-const! ctx "this" :obj)
                     (t :obj (symbol-for "this") nil))
              target (cond
                       this this
                       (nil? (:target node)) nil
                       :else (let [tn (:target node)]
                               (translate ctx (if (string? tn) {:type :identifier :name tn} tn))))
              args (mapv #(translate ctx %) (:args node))
              parts (if (or this (some? (:target node))) (cons target args) args)
              length-of (fn [target]
                          (let [f (str (:base info) ".length/0:int")]
                            (vswap! (:state ctx) assoc-in [:funs f] [["Obj"] "Int"])
                            (str "(" (symbol-for f) " " (:term target) ")")))
              own-safe (cond
                         (:fact? ctx) nil
                         (#{:field :builtin} how) nil
                         (contains? (:returned ctx) key) nil
                         ;; `get`: the position is within the array
                         (= :get how) (when (and target (first args))
                                        (str "(and (<= 0 " (:term (first args)) ") (< " (:term (first args))
                                             " " (length-of target) "))"))
                         (contains? (:returned ctx) key) nil
                         (:has-require? info) ::refused
                         (seq (:requires info))
                         (if (pos? (or (:depth ctx) 0))
                           ::refused
                           (let [rs (mapv #(translate (assoc ctx :depth 1) (:condition %)) (:requires info))]
                             (if (every? #(= :bool (:sort %)) rs)
                               (conj-all (mapcat (fn [r] [(:safe r) (:term r)]) rs))
                               ::refused)))
                         :else nil)]
          (when (and (every? some? parts)
                     (or (nil? (:target node)) (= :obj (:sort target)))
                     (every? (comp sort-name :sort) parts)
                     (not= ::refused own-safe))
            (let [f (symbol-for (:fn info))
                  app (if (empty? parts) f (str "(" f " " (str/join " " (map :term parts)) ")"))
                  _ (vswap! (:state ctx) assoc-in [:funs (:fn info)]
                            [(mapv (comp sort-name :sort) parts) (sort-name kind)])
                  named (when (and text (not= :obj kind))
                          (let [same (get-in @(:state ctx) [:named text])]
                            (cond
                              (= same app) text
                              (or (some? same) (contains? (:sorts ctx) text)) nil
                              :else (do (declare-const! ctx text kind)
                                        (vswap! (:state ctx)
                                                #(-> %
                                                     (assoc-in [:named text] app)
                                                     (update :defs conj (str "(= " (symbol-for text) " " app ")"))))
                                        text))))
                  term (if named (symbol-for named) app)]
              (when-not named
                (case kind
                  :int (vswap! (:state ctx) update :defs conj (str "(int64 " term ")"))
                  :str (vswap! (:state ctx) update :defs conj (string-length-limit term))
                  nil))
              (postcondition-facts! ctx info)
              ;; what is known of a collection's length
              (when (= :builtin how)
                (case (:method info)
                  "length" (vswap! (:state ctx) update :defs conj
                                   (str "(<= 0 " term ")") (str "(<= " term " " max-collection-length ")"))
                  "is_empty" (vswap! (:state ctx) update :defs conj
                                     (str "(= " term " (= " (length-of target) " 0))"))
                  nil))
              (t kind term (conj-all (concat (map :safe parts) [own-safe]))))))))))

(defn translate
  "NODE, a Nex expression, as {:sort :term :safe} (see t), or nil when it
   has a part this cannot translate. CTX: :sorts, {name sort} for each name
   that may be read; :known, {condition-key value} of conditions whose value
   is known, written as that value; :calls, :returned, :fact? and :depth,
   for what it does not follow otherwise (unknown-value), and :state, a
   volatile that gathers the constants, functions and facts those need."
  [ctx node]
  (cond
    (not (map? node)) nil

    (and (:known ctx) (contains? (:known ctx) (ranges/condition-key node)))
    (t :bool (str (get (:known ctx) (ranges/condition-key node))) nil)

    :else
    (case (:type node)
      :integer (let [v (:value node)]
                 (when (and (integer? v) (<= MIN v MAX)) (t :int (int-literal v) nil)))
      :boolean (let [v (:value node)]
                 (when (boolean? v) (t :bool (str v) nil)))
      :string (let [v (:value node)]
                (when-let [lit (and (string? v) (string-literal v))]
                  (t :str lit nil)))
      :char (when-let [lit (char-literal (:value node))]
              (t :char lit nil))
      (:this :array-literal :set-literal :map-literal) (unknown-value ctx node)
      (:identifier :call)
      (or
      (if-let [target (ranges/length-target node)]
        (let [s (translate ctx target)]
          (when (= :str (:sort s))
            (t :int (str "(str.len " (:term s) ")") (:safe s))))
        (if-let [name (ranges/bound-name node)]
          (when-let [sort (get (:sorts ctx) name)]
            (t sort (symbol-for name) nil))
          (when-let [target (and (= :call (:type node)) (:target node))]
            ;; abs, min and max in a contract take exact values
            (let [exact-feature? (and (exact/marked? node) (contains? exact/integer-features (:method node)))
                  part #(if exact-feature? (operand ctx node %) (translate ctx %))
                  s (part (if (string? target) {:type :identifier :name target} target))
                  args (mapv part (:args node))]
              (when (every? some? args)
                (case (:sort s)
                  :str (translate-string-feature node s args)
                  (:int :bool :char) (translate-value-feature node s args)
                  nil))))))
      (unknown-value ctx node))
      :unary (let [e (operand ctx node (:expr node))]
               (case (:operator node)
                 "not" (when (= :bool (:sort e))
                         (t :bool (str "(not " (:term e) ")") (:safe e)))
                 "-" (when (= :int (:sort e))
                       (let [term (str "(- " (:term e) ")")]
                         (t :int term (conj-all [(:safe e) (fits node term)]))))
                 nil))
      :binary (translate-binary ctx node)
      ;; a `when` passes its value on: its branches are exact when it is
      :when (let [c (translate ctx (:condition node))
                  branch #(if (exact-value? node)
                            (binding [*exact-operand* %] (translate ctx %))
                            (translate ctx %))
                  a (branch (:consequent node))
                  b (branch (:alternative node))]
              (when (and (= :bool (:sort c)) a b (= (:sort a) (:sort b)))
                (t (:sort a) (str "(ite " (:term c) " " (:term a) " " (:term b) ")")
                   (conj-all [(:safe c)
                              (when (or (:safe a) (:safe b))
                                (str "(ite " (:term c) " " (or (:safe a) "true") " "
                                     (or (:safe b) "true") ")"))]))))
      nil)))

;; ---------------------------------------------------------------------------
;; Ranges as facts

(defn sort-of
  "The sort of a variable with range R: :int, :bool or :str, or nil."
  [r]
  (#{:int :bool :str} (:kind r)))

(defn- int-bounds
  "Facts that TERM is in Integer range R."
  [term {:keys [lo hi excluded]}]
  (concat [(str "(<= " (int-literal lo) " " term ")")
           (str "(<= " term " " (int-literal hi) ")")]
          (for [v (sort excluded)] (str "(not (= " term " " (int-literal v) "))"))))

(def ^:private max-string-length
  "The most characters a Nex string holds: a Java string's limit."
  Integer/MAX_VALUE)

(defn string-length-limit
  "The fact that String TERM is no longer than a Nex string can be."
  [term]
  (str "(<= (str.len " term ") " max-string-length ")"))

(defn range-facts
  "Facts that the variable NAME has a value in range R."
  [name r]
  (let [x (symbol-for name)]
    (case (:kind r)
      :int (int-bounds x r)
      :bool (let [vs (:values r)]
              (when (= 1 (count vs)) [(str "(= " x " " (first vs) ")")]))
      :str (if-let [vs (:values r)]
             (let [lits (map string-literal (sort vs))]
               ;; A value Z3 cannot hold leaves the fact out.
               (when (every? some? lits)
                 [(str "(or " (str/join " " (map #(str "(= " x " " % ")") lits)) " false)")]))
             (concat (int-bounds (str "(str.len " x ")") (:length r))
                     [(string-length-limit x)]
                     (keep (fn [s] (when-let [lit (string-literal s)]
                                     (str "(not (= " x " " lit "))")))
                           (sort (:excluded r)))))
      nil)))

;; ---------------------------------------------------------------------------
;; Queries

(def ^:private sort-name {:int "Int" :bool "Bool" :str "String" :obj "Obj"})

(defn- symbols-in
  "The Nex names TERM reads, from the quoted symbols in it."
  [term]
  (set (map second (re-seq #"\|([^|]*)\|" term))))

(def ^:private shown-elements
  "How many of an array's elements Z3 is asked for, as nex.prove asks:
   a run can only be given an array that short."
  8)

(defn- array-values!
  "For each array name in STATE (unknown-value's :arrays), its length and
   first elements as constants named as nex.prove names them (`s#length`,
   `s#0`), so that a run of a function (nex.confirm) can be given the
   array Z3 found; and in :small, what keeps them small for one."
  [state]
  (doseq [[n k] (sort-by key (:arrays @state))]
    (let [x (symbol-for n)
          len (str n "#length")
          g (str "Array.get/1:" (name k))]
      (vswap! state (fn [st]
                      (-> st
                          (assoc-in [:consts len] :int)
                          (assoc-in [:funs "Array.length/0:int"] [["Obj"] "Int"])
                          (assoc-in [:funs g] [["Obj" "Int"] (fun-sort-name k)])
                          (update :defs conj (str "(= " (symbol-for len) " (" (symbol-for "Array.length/0:int") " " x "))"))
                          (update :small (fnil conj []) (str "(<= " (symbol-for len) " " shown-elements ")")))))
      (doseq [i (range shown-elements)
              :let [e (str n "#" i)]]
        (vswap! state (fn [st]
                        (cond-> (-> st
                                    (assoc-in [:consts e] k)
                                    (update :defs conj (str "(= " (symbol-for e) " (" (symbol-for g) " " x " " i "))")))
                          (= :int k) (update :small conj (str "(<= (- 1000) " (symbol-for e) " 1000)")))))))))

(defn query
  "The SMT-LIB query, without the preamble, that GOAL (a Nex condition)
   holds and raises nothing, where each name in RANGES has a value in its
   range and each condition in FACTS, {condition-key value}, has its value.
   KNOWN, {condition-key value}, are written as their value wherever they
   appear in GOAL. CALLS and FACT-CALLS, {condition-key info}
   (nex.typechecker/call-kinds, with :text), are the calls and names that
   GOAL and FACTS may read as values Z3 does not know (unknown-value), and
   RETURNED, the keys of those a known condition shows returned.
   {:script s :names [name ...] :shown [name ...]}: the names of values it
   reads, for asking Z3 their values, and of them those GOAL reads, the
   ones a reason shows; nil when GOAL cannot be translated."
  [{:keys [ranges goal facts known calls fact-calls returned]}]
  (let [sorts (into {} (keep (fn [[n r]] (when-let [s (sort-of r)] [n s]))) ranges)
        state (volatile! {:consts {} :funs {} :defs [] :named {}})
        g (translate {:sorts sorts :known known :calls calls :returned returned :state state} goal)]
    (when (= :bool (:sort g))
      (let [;; eager: translating them gathers what state holds
            fact-terms (vec (keep (fn [[k v]]
                               (let [f (translate {:sorts sorts :calls fact-calls :fact? true :state state} k)]
                                 (when (= :bool (:sort f))
                                   (conj-all [(:safe f) (if v (:term f) (str "(not " (:term f) ")"))]))))
                             (sort-by pr-str facts)))
            goal-term (conj-all [(:safe g) (:term g)])
            _ (array-values! state)
            {:keys [consts funs defs small]} @state
            ;; a name of the ranges keeps its own sort
            all-sorts (merge consts sorts)
            read (into (symbols-in goal-term) (mapcat symbols-in (concat fact-terms defs)))
            declared (sort (filter read (keys all-sorts)))
            names (filter #(not= :obj (get all-sorts %)) declared)
            objects? (or (some #{:obj} (vals all-sorts))
                         (some (fn [[args result]] (some #{"Obj"} (cons result args))) (vals funs)))]
        {:names (vec names)
         :shown (vec (sort (filter (symbols-in goal-term) names)))
         ;; what keeps an array's values small, for a run (nex.verify)
         :small (vec small)
         :script (str/join
                  "\n"
                  (concat
                   (when objects? ["(declare-sort Obj 0)"])
                   (for [n declared] (str "(declare-const " (symbol-for n) " " (sort-name (get all-sorts n)) ")"))
                   (for [[f [args result]] (sort-by key funs)]
                     (str "(declare-fun " (symbol-for f) " (" (str/join " " args) ") " result ")"))
                   (for [n declared
                         f (range-facts n (get ranges n))]
                     (str "(assert " f ")"))
                   (for [d (distinct defs)] (str "(assert " d ")"))
                   (for [f fact-terms] (str "(assert " f ")"))
                   [(str "(assert (not " goal-term "))")]))}))))
