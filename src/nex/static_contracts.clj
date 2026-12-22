(ns nex.static-contracts
  "Contracts checked at compile time (docs/proposals/static-contracts.md).

   Step 1: a call whose arguments are constants, checked against the
   callee's precondition. Step 2, below: a call whose arguments have a range
   the type checker knows from the facts it holds (nex.ranges).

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
   divisor) is unknown rather than false. In a contract, arithmetic does not
   overflow (nex.exact): a marked operation computes exactly there, and its
   value, which may be a BigInteger, reaches only the marked arithmetic and
   comparisons around it."
  (:require [clojure.string :as str]
            [nex.exact :as exact]
            [nex.fmt :as fmt]
            [nex.ranges :as ranges :refer [bound-name]]
            [nex.types.runtime :as rt]))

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

(declare evaluate)

(defn- exact-integers?
  "Whether A and B are Integers a contract's exact arithmetic gives: Longs,
   or BigIntegers too large for one."
  [a b]
  (and (or (instance? Long a) (instance? BigInteger a))
       (or (instance? Long b) (instance? BigInteger b))))

(defn- evaluate-exact
  "Marked arithmetic or comparison OPERATOR on L and R (nex.exact): exactly,
   on Integers. nil when it is not that, or the operation raises."
  [operator l r]
  (when (exact-integers? l r)
    (case operator
      "=" (= l r)
      "/=" (not= l r)
      "<" (< l r)
      "<=" (<= l r)
      ">" (> l r)
      ">=" (>= l r)
      ("+" "-" "*") (rt/exact-arithmetic operator l r)
      ("/" "%") (when-not (zero? r) (rt/exact-arithmetic operator l r))
      nil)))

(defn- evaluate-plain
  [operator l r]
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
    nil))

(defn- evaluate-binary
  [bindings {:keys [operator left right] :as node}]
  (let [l (evaluate bindings left)
        r (evaluate bindings right)]
    (if (and (exact/marked? node) (exact-integers? l r))
      (evaluate-exact operator l r)
      (evaluate-plain operator l r))))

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
                 "-" (cond
                       (exact/marked? node) (when (exact-integers? v v) (rt/exact-negate v))
                       (instance? Long v) (exact (Math/negateExact (long v))))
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

(defn names-read
  "The bare names NODE reads, in the order they first appear: a call's
   target named bare, as `s` in `s.length`, too."
  [node]
  (distinct
   (letfn [(walk [n]
             (cond
               (or (vector? n) (seq? n)) (mapcat walk n)
               (not (map? n)) nil
               :else (concat (when-let [b (bound-name n)] [b])
                             (when (and (= :call (:type n)) (string? (:target n)))
                               [(:target n)])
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

;; ---------------------------------------------------------------------------
;; Step 2: arguments with a range (nex.ranges)
;;
;; An argument need not be a constant: `percent(total, count)` where `count`
;; is known to be 0 or less can never meet `whole > 0`. The type checker
;; works out the range of each argument from the facts it holds; the
;; precondition is then evaluated with each parameter given its argument's
;; range.

(defn range-broken-precondition
  "The first of ASSERTIONS that is false for every value ARGUMENTS may have,
   as {:label :condition :arguments}, or nil when none is. ARGUMENTS maps a
   parameter's name to {:range r :node argument}, for each parameter whose
   argument has a known range."
  [assertions arguments]
  (when (seq arguments)
    (let [env (update-vals arguments :range)]
      (some (fn [{:keys [condition] :as assertion}]
              (when (= :false (ranges/answer env condition))
                (assoc assertion :arguments arguments)))
            assertions))))

(declare describe-range)

(defn- describe-string-range
  "String range R in words: `\"\"`, `\"a\" or \"b\"`, `any String`, `a
   String of 1 or more characters`, `any String except \"x\"`."
  [{:keys [values length excluded]}]
  (if values
    (str/join " or " (map pr-str (sort values)))
    (let [{:keys [lo hi]} length
          any-length? (and (= 0 lo) (= Long/MAX_VALUE hi) (empty? (:excluded length)))]
      (str (if any-length?
             "any String"
             (str "a String of "
                  (if (and (= 1 lo) (= Long/MAX_VALUE hi) (empty? (:excluded length)))
                    "1 or more"
                    (describe-range length))
                  " characters"))
           (when (seq excluded)
             (str (if any-length? " except " ", except ")
                  (str/join " and " (map pr-str (sort excluded)))))))))

(defn- describe-real-range
  "Real range R in words: `0.0 or more`, `more than 0.0`, `from 1.5 to
   2.5`, `any number`, each `or NaN` when it may be."
  [{:keys [lo hi nan?]}]
  (let [inf Double/POSITIVE_INFINITY
        ;; an end next to a shorter double, as after `x > 0.0`, is said by it
        past (fn [x step] (let [d (step (double x))] (when (< (count (str d)) (count (str x))) d)))
        low (when (and lo (not= lo (- inf)))
              (if-let [d (past lo #(Math/nextDown %))] (str "more than " d) (str lo " or more")))
        high (when (and hi (not= hi inf))
               (if-let [u (past hi #(Math/nextUp %))] (str "less than " u) (str hi " or less")))
        nums (cond
               (nil? lo) nil
               (== lo hi) (str lo)
               (and (str/ends-with? (str low) " or more") (str/ends-with? (str high) " or less"))
               (str "from " lo " to " hi)
               (and low high) (str low " and " high)
               :else (or low high (if nan? "any Real" "any number")))]
    (cond
      (nil? nums) "NaN"
      (= nums "any Real") nums
      nan? (str nums " or NaN")
      :else nums)))

(defn describe-range
  "Range R in words: `0 or less`, `from 1 to 9`, `any Integer except 0`,
   `true`, `\"\"`, `a String of 1 or more characters`."
  [{:keys [kind lo hi values excluded] :as r}]
  (case kind
    :int (str (cond
                (= lo hi) (str lo)
                (and (= lo Long/MIN_VALUE) (= hi Long/MAX_VALUE)) "any Integer"
                (= lo Long/MIN_VALUE) (str hi " or less")
                (= hi Long/MAX_VALUE) (str lo " or more")
                :else (str "from " lo " to " hi))
              (when (seq excluded)
                (str " except " (str/join " and " (sort excluded)))))
    :bool (if (= 1 (count values)) (str (first values)) "true or false")
    :str (describe-string-range r)
    :real (describe-real-range r)))

(defn- describe-argument
  "`whole is count, which is 0 or less here`, for parameter NAME given
   argument NODE with range RANGE."
  [name {:keys [range node]}]
  (let [text (source node)
        values (describe-range range)]
    (cond
      ;; A constant: its value says it all.
      (empty? (names-read node)) (str name " is " values)
      ;; The caller's variable has the parameter's own name.
      (or (nil? text) (= text name)) (str name " is " values " here")
      :else (str name " is " text ", which is " values " here"))))

(defn range-precondition-message
  "The error for CALLEE called so that its precondition BROKEN
   (range-broken-precondition) can never hold."
  [callee {:keys [label condition arguments]}]
  (let [text (source condition)
        read (filter #(contains? arguments %) (names-read condition))]
    (str "This call to " callee " can never meet its precondition `" label "`"
         (when text (str " (" text ")"))
         (when (seq read)
           (str ", since " (str/join " and " (map #(describe-argument % (get arguments %)) read))))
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
