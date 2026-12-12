(ns nex.static-contracts
  "Contracts checked at compile time, step 1: a call whose arguments are
   constants, checked against the callee's precondition.

   The callee's `require` is read in the caller's terms by putting each
   argument in place of its parameter (`b /= 0` called as `safe_div(10, 0)`
   reads `0 /= 0`), and the result is evaluated by a small evaluator that
   gives one of three answers: true, false, or unknown. Only a definite false
   is reported: the call can never succeed, so the program is rejected.
   Anything the evaluator does not understand (a variable of the caller, a
   feature call, a `Real`) is unknown, and an unknown is never an error. The
   same goes for a constant given a refinement type (`let q: Quantity := 0`):
   the refinement's predicate is read with the value in place of its binder.

   The evaluator must agree with the runtime exactly, or it would reject a
   program that works. It handles `Integer`, `Boolean` and `Char` constants
   only, and an operation that would raise at runtime (an overflow, a zero
   divisor) is unknown rather than false."
  (:require [clojure.string :as str]
            [nex.fmt :as fmt]))

(def ^:private substitutable-types
  "The parameter types whose arguments the evaluator can hold. A parameter of
   any other type (a `Real`, an alias, a generic `T`) stays unknown."
  #{"Integer" "Boolean" "Char"})

(defn- long-value
  "V as a long when it is an integer within the `Integer` range, else nil."
  [v]
  (when (and (integer? v) (<= Long/MIN_VALUE v Long/MAX_VALUE))
    (long v)))

(defmacro ^:private exact
  "BODY's value, or nil when it overflows, as the runtime's checked
   arithmetic would raise."
  [& body]
  `(try ~@body (catch ArithmeticException _# nil)))

;; A `Char` constant: its code point, kept apart from an Integer's.
(defrecord Char [code-point])

(defn- integers? [a b] (and (instance? Long a) (instance? Long b)))

(defn- same-kind?
  "Whether A and B are constants of one type, so `=` compares them by value."
  [a b]
  (or (integers? a b)
      (and (boolean? a) (boolean? b))
      (and (instance? Char a) (instance? Char b))))

(defn- bound-name
  "The name NODE reads, when it is a bare name: an identifier, or the
   paren-less, argument-less call a bare name can also parse as."
  [node]
  (case (:type node)
    :identifier (:name node)
    :call (when (and (nil? (:target node)) (not (:has-parens node)) (empty? (:args node)))
            (:method node))
    nil))

(declare evaluate)

(defn- evaluate-binary
  [bindings {:keys [operator left right]}]
  (let [l (evaluate bindings left)
        r (evaluate bindings right)]
    (case operator
      ;; A definite false on either side settles `and`, whatever the other
      ;; side would do: the call fails either way.
      "and" (cond (or (false? l) (false? r)) false
                  (and (true? l) (true? r)) true)
      "or" (cond (or (true? l) (true? r)) true
                 (and (false? l) (false? r)) false)
      "implies" (cond (or (false? l) (true? r)) true
                      (and (true? l) (false? r)) false)
      "=" (when (same-kind? l r) (= l r))
      "/=" (when (same-kind? l r) (not= l r))
      "<" (when (integers? l r) (< l r))
      "<=" (when (integers? l r) (<= l r))
      ">" (when (integers? l r) (> l r))
      ">=" (when (integers? l r) (>= l r))
      "+" (when (integers? l r) (exact (Math/addExact (long l) (long r))))
      "-" (when (integers? l r) (exact (Math/subtractExact (long l) (long r))))
      "*" (when (integers? l r) (exact (Math/multiplyExact (long l) (long r))))
      ;; Truncating, as the runtime's div-long; MIN / -1 overflows.
      "/" (when (and (integers? l r) (not (zero? r))
                     (not (and (= l Long/MIN_VALUE) (= r -1))))
            (quot l r))
      ;; The dividend's sign, as the runtime's mod-long; MIN % -1 is 0.
      "%" (when (and (integers? l r) (not (zero? r)))
            (rem l r))
      nil)))

(defn evaluate
  "The value of NODE when BINDINGS (name -> constant) settle it: a Long, a
   Boolean or a Char. nil when it is unknown."
  [bindings node]
  (when (map? node)
    (case (:type node)
      :integer (long-value (:value node))
      :boolean (let [v (:value node)] (when (boolean? v) v))
      ;; `#a` parses to its code point.
      :char (let [v (:value node)] (when (integer? v) (->Char (long v))))
      (:identifier :call) (when-let [n (bound-name node)] (get bindings n))
      :unary (let [v (evaluate bindings (:expr node))]
               (case (:operator node)
                 "-" (when (instance? Long v) (exact (Math/negateExact (long v))))
                 "not" (when (boolean? v) (not v))
                 nil))
      :binary (evaluate-binary bindings node)
      nil)))

(defn- constant-arguments
  "Parameter name -> the constant its argument is, for each of PARAMS whose
   type the evaluator can hold and whose argument in ARGS is a constant."
  [params args]
  (into {}
        (keep (fn [[{:keys [name type]} arg]]
                (when (contains? substitutable-types type)
                  (let [v (evaluate {} arg)]
                    (when (some? v) [name v])))))
        (map vector params args)))

(defn- names-read
  "The bare names NODE reads, in the order they first appear."
  [node]
  (distinct
   (letfn [(walk [n]
             (cond
               (or (vector? n) (seq? n)) (mapcat walk n)
               (not (map? n)) nil
               :else (concat (when-let [b (bound-name n)] [b])
                             (mapcat walk (vals n)))))]
     (walk node))))

(defn render-value
  "Constant V as Nex source."
  [v]
  (if (instance? Char v)
    (let [cp (:code-point v)]
      ;; `#a`, or `#32` for one that does not read as itself after a `#`.
      (if (and (< 32 cp 127) (not (Character/isDigit (int cp))))
        (str "#" (char cp))
        (str "#" cp)))
    (str v)))

(defn- source
  [node]
  (try (fmt/format-expression node) (catch Exception _ nil)))

(defn- with-values
  "`, since b is 0` naming the constant each name in CONDITION read, or the
   empty string when it read none."
  [condition bindings]
  (let [read (filter #(contains? bindings %) (names-read condition))]
    (if (empty? read)
      ""
      (str ", since "
           (str/join " and " (map #(str % " is " (render-value (get bindings %))) read))))))

(defn broken-precondition
  "The first of ASSERTIONS (a routine's `require`, written against PARAMS)
   that is definitely false for a call with ARGS, as
   {:label :condition :bindings}, or nil when none is."
  [assertions params args]
  (when (seq assertions)
    (let [bindings (constant-arguments params args)]
      (when (seq bindings)
        (some (fn [{:keys [condition] :as assertion}]
                (when (false? (evaluate bindings condition))
                  (assoc assertion :bindings bindings)))
              assertions)))))

(defn precondition-message
  "The error for CALLEE (`safe_div`, `Stack.make`) called so that its
   precondition BROKEN (broken-precondition) can never hold."
  [callee {:keys [label condition bindings]}]
  (let [text (source condition)]
    (str "This call to " callee " can never meet its precondition `" label "`"
         (when text (str " (" text ")"))
         (with-values condition bindings)
         ". The call would always fail.")))

(defn broken-refinement?
  "Whether constant expression VALUE definitely does not satisfy REFINEMENT
   ({:binder :predicate}) of a type whose values are BASE-TYPE."
  [refinement base-type value]
  (when (and refinement (contains? substitutable-types base-type))
    (let [v (evaluate {} value)]
      (when (some? v)
        (false? (evaluate {(:binder refinement) v} (:predicate refinement)))))))

(defn refinement-message
  "The error for constant VALUE given refinement type TYPE-NAME, whose
   REFINEMENT it does not satisfy."
  [type-name refinement value]
  (let [text (source (:predicate refinement))
        v (evaluate {} value)]
    (str (render-value v) " is not a " type-name
         (when text
           (str ": a " type-name " " (:binder refinement) " must satisfy `" text "`"))
         ".")))
