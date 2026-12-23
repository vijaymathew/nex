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
          (when (= ls rs)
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

(defn translate
  "NODE, a Nex expression, as {:sort :term :safe} (see t), or nil when it
   has a part this cannot translate. CTX: :sorts, {name sort} for each name
   that may be read; :known, {condition-key value} of conditions whose value
   is known, written as that value."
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
      (:identifier :call)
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

(def ^:private sort-name {:int "Int" :bool "Bool" :str "String"})

(defn- symbols-in
  "The Nex names TERM reads, from the quoted symbols in it."
  [term]
  (set (map second (re-seq #"\|([^|]*)\|" term))))

(defn query
  "The SMT-LIB query, without the preamble, that GOAL (a Nex condition)
   holds and raises nothing, where each name in RANGES has a value in its
   range and each condition in FACTS, {condition-key value}, has its value.
   KNOWN, {condition-key value}, are written as their value wherever they
   appear in GOAL. {:script s :names [name ...] :shown [name ...]}: the
   names it reads, for asking Z3 their values, and of them those GOAL
   reads, the ones a reason shows; nil when GOAL cannot be translated."
  [{:keys [ranges goal facts known]}]
  (let [sorts (into {} (keep (fn [[n r]] (when-let [s (sort-of r)] [n s]))) ranges)
        g (translate {:sorts sorts :known known} goal)]
    (when (= :bool (:sort g))
      (let [fact-terms (keep (fn [[k v]]
                               (let [f (translate {:sorts sorts} k)]
                                 (when (= :bool (:sort f))
                                   (conj-all [(:safe f) (if v (:term f) (str "(not " (:term f) ")"))]))))
                             (sort-by pr-str facts))
            goal-term (conj-all [(:safe g) (:term g)])
            read (into (symbols-in goal-term) (mapcat symbols-in fact-terms))
            names (sort (filter read (keys sorts)))]
        {:names (vec names)
         :shown (vec (sort (filter (symbols-in goal-term) names)))
         :script (str/join
                  "\n"
                  (concat
                   (for [n names] (str "(declare-const " (symbol-for n) " " (sort-name (get sorts n)) ")"))
                   (for [n names
                         f (range-facts n (get ranges n))]
                     (str "(assert " f ")"))
                   (for [f fact-terms] (str "(assert " f ")"))
                   [(str "(assert (not " goal-term "))")]))}))))
