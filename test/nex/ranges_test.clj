(ns nex.ranges-test
  "The range evaluator (nex.ranges) must never claim more than is true: each
   answer is compared with evaluating the expression for every value in the
   ranges, with the interpreter's own operators. A range that is too wide is
   allowed; a range that misses a value, or a claim that nothing raises when
   something does, is a failure."
  (:require [clojure.set :as set]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [nex.interpreter :as i]
            [nex.parser :as p]
            [nex.ranges :as r]
            [nex.types.runtime :as rt]))

(def ^:private MIN Long/MIN_VALUE)
(def ^:private MAX Long/MAX_VALUE)

;; ---------------------------------------------------------------------------
;; Trying every value

(def ^:private universe
  "The strings tried: each of up to two characters, from `a` and one that
   Java holds as two (so that a length in characters is tested)."
  (let [cs ["a" "\uD83D\uDE00"]]
    (vec (concat [""] cs (for [x cs y cs] (str x y))))))

(defn- characters
  "The length of S in characters, counted here independently of Nex."
  [^String s]
  (.codePointCount s 0 (.length s)))

(defn- holds-string? [{:keys [values length excluded]} v]
  (if values
    (contains? values v)
    (and (r/in-range? length (characters v)) (not (contains? excluded v)))))

(def ^:private special-doubles
  "The doubles tried in a Real range, besides its ends and those next to
   them: the infinities, both zeros, the least and greatest, subnormals,
   and some ordinary ones."
  [Double/NEGATIVE_INFINITY (- Double/MAX_VALUE) -1.0e308 -3.0 -2.0 -1.0 -0.5 (- Double/MIN_VALUE)
   -0.0 0.0 Double/MIN_VALUE 1.0e-310 0.1 0.5 1.0 1.5 2.0 3.0 1.0e308 Double/MAX_VALUE
   Double/POSITIVE_INFINITY])

(defn- real-values
  "Doubles of Real range R: each special one in it, its ends, the doubles
   next to them, one in the middle, and NaN when it may be."
  [{:keys [lo hi nan?] :as r}]
  (distinct
   (concat (when nan? [Double/NaN])
           (when lo
             (filter #(r/real-in? r %)
                     (concat special-doubles
                             [lo hi (Math/nextUp (double lo)) (Math/nextDown (double hi))
                              (+ (/ lo 2.0) (/ hi 2.0))]))))))

(defn- values-of [{:keys [kind lo hi values excluded] :as r}]
  (case kind
    :real (real-values r)
    ;; `-'`: boxed `-` negates its right side, and -MIN overflows.
    :int (remove #(contains? excluded %) (map #(+ lo %) (range (inc (-' hi lo)))))
    :bool (sort values)
    :str (filter #(holds-string? r %) universe)))

(defn- states
  "Every assignment of a value to each name in ENV."
  [env]
  (reduce (fn [acc [name range]]
            (for [s acc v (values-of range)] (assoc s name v)))
          [{}]
          env))

(defn- run
  "NODE's value in STATE, as the interpreter computes it: `and`, `or` and
   `implies` run their right side only when needed."
  [state node]
  (case (:type node)
    (:integer :boolean :string :real) (:value node)
    :identifier (get state (:name node))
    ;; `s.length`
    :call (let [target (:target node)]
            (rt/str-length (rt/->nex-string (if (string? target) (get state target) (run state target)))))
    :unary (i/apply-unary-op (:operator node) (run state (:expr node)))
    :binary (let [{:keys [operator left right]} node]
              (case operator
                "and" (and (run state left) (run state right))
                "or" (or (run state left) (run state right))
                "implies" (if (run state left) (run state right) true)
                (let [l (run state left)
                      rt (run state right)]
                  ;; The interpreter joins strings where it can write any
                  ;; value as text; two strings are simply joined.
                  (if (and (= "+" operator) (string? l) (string? rt))
                    (str l rt)
                    (i/apply-binary-op operator l rt)))))
    :when (if (run state (:condition node))
            (run state (:consequent node))
            (run state (:alternative node)))))

(defn- outcome [state node]
  (try [:value (run state node)]
       (catch Exception _ [:raises])))

(defn- holds? [range v]
  (case (:kind range)
    :int (and (integer? v) (r/in-range? range v))
    :bool (contains? (:values range) v)
    :str (and (string? v) (holds-string? range v))
    :real (and (double? v) (r/real-in? range v))))

(defn- evaluation-problem
  "nil when what r/evaluate says of NODE in ENV is true of every state, or
   the first state for which it is not."
  [env node]
  (let [{:keys [value raises?]} (r/evaluate env node)]
    (some (fn [s]
            (let [[kind v] (outcome s node)]
              (cond
                (= :raises kind) (when-not raises? {:state s :raised-but-claimed-not true})
                (= :unknown value) nil
                (= :none value) {:state s :value v :claimed :none}
                (not (holds? value v)) {:state s :value v :claimed value})))
          (states env))))

(defn- assume-problem
  "nil when r/assume of NODE and POLARITY in ENV keeps every state in which
   NODE gives POLARITY, or the first state it drops."
  [env node polarity]
  (let [narrowed (r/assume env node polarity)]
    (some (fn [s]
            (when (and (= [:value polarity] (outcome s node))
                       (not (and narrowed (every? (fn [[n v]] (holds? (get narrowed n) v)) s))))
              {:state s :polarity polarity :narrowed narrowed}))
          (states env))))

(defn- answer-problem
  "nil when r/answer of NODE in ENV is true of every state."
  [env node]
  (let [a (r/answer env node)
        outcomes (map #(outcome % node) (states env))]
    (case a
      :false (when (some #{[:value true]} outcomes) {:answer a})
      :true (when-not (every? #{[:value true]} outcomes) {:answer a})
      :unknown nil)))

;; ---------------------------------------------------------------------------
;; Every operator, every pair of small ranges

(def ^:private small-ranges
  "Every range within -3..3, short ranges at the limits of Integer, and
   ranges that leave values out of their middle."
  (concat (for [lo (range -3 4) hi (range lo 4)] (r/int-range lo hi))
          [(r/int-range (- MAX 2) MAX) (r/int-range (- MAX 1) MAX) (r/int-range MAX MAX)
           (r/int-range MIN (+ MIN 2)) (r/int-range MIN (+ MIN 1)) (r/int-range MIN MIN)
           (r/int-range (+ MIN 1) (+ MIN 1))]
          (for [[lo hi out] [[-3 3 [0]] [-1 1 [0]] [-3 3 [0 1]] [-3 3 [-1]] [-2 2 [-1 1]]
                             [-3 -1 [-2]] [1 3 [2]] [MIN (+ MIN 2) [(+ MIN 1)]]
                             [(- MAX 2) MAX [(- MAX 1)]]]]
            (reduce r/without (r/int-range lo hi) out))))

(def ^:private boolean-ranges
  [(r/boolean-values [true]) (r/boolean-values [false]) r/any-boolean])

(defn- id [name] {:type :identifier :name name})
(defn- int-lit [v] {:type :integer :value v})
(defn- bool-lit [v] {:type :boolean :value v})
(defn- binary [op l rt] {:type :binary :operator op :left l :right rt})
(defn- unary [op e] {:type :unary :operator op :expr e})
(defn- when-node [c a b] {:type :when :condition c :consequent a :alternative b})

(def ^:private x (id "x"))
(def ^:private y (id "y"))

(defn- attained?
  "Whether some state gives each end of the range r/evaluate claims."
  [env node]
  (let [{:keys [value]} (r/evaluate env node)
        vs (set (keep (fn [s] (let [[k v] (outcome s node)] (when (= :value k) v))) (states env)))]
    (and (contains? vs (:lo value)) (contains? vs (:hi value)))))

(deftest every-arithmetic-operator-on-every-pair
  (doseq [op ["+" "-" "*" "/" "%"]
          a small-ranges
          b small-ranges
          :let [env {"x" a "y" b}
                node (binary op x y)]]
    (is (nil? (evaluation-problem env node)) (pr-str op a b (evaluation-problem env node)))
    ;; % gives a range that holds every remainder, but not always the
    ;; smallest one. The others give exactly the values reached, when
    ;; nothing raises.
    (when (and (not= "%" op)
               (every? #(= :value (first (outcome % node))) (states env)))
      (is (attained? env node) (pr-str op a b (r/evaluate env node))))))

(deftest negation-on-every-range
  (doseq [a small-ranges
          :let [env {"x" a} node (unary "-" x)]]
    (is (nil? (evaluation-problem env node)) (pr-str a))
    (when (not= MIN (:lo a))
      (is (attained? env node) (pr-str a)))))

(deftest every-comparison-on-every-pair
  (doseq [op ["=" "/=" "<" "<=" ">" ">="]
          a small-ranges
          b small-ranges
          :let [env {"x" a "y" b}
                node (binary op x y)
                vs (set (map (comp second #(outcome % node)) (states env)))]]
    (testing "a comparison of two Integers gives exactly the answers reached"
      ;; or, when a range leaves out values, at least them: `x = y` for x in
      ;; {-1, 1} and y in {-2, 0, 2} is never true, but the ranges overlap.
      (if (or (:excluded a) (:excluded b))
        (is (set/subset? vs (:values (:value (r/evaluate env node)))) (pr-str op a b))
        (is (= vs (:values (:value (r/evaluate env node)))) (pr-str op a b))))
    (doseq [polarity [true false]]
      (is (nil? (assume-problem env node polarity)) (pr-str op a b polarity)))))

(deftest every-comparison-with-a-constant
  (doseq [op ["=" "/=" "<" "<=" ">" ">="]
          a small-ranges
          k [-2 0 1 MAX MIN]
          node [(binary op x (int-lit k)) (binary op (int-lit k) x)]
          polarity [true false]
          :let [env {"x" a}]]
    (is (nil? (assume-problem env node polarity)) (pr-str node a polarity))))

(deftest every-boolean-operator-on-every-pair
  (doseq [op ["and" "or" "implies" "=" "/="]
          a boolean-ranges
          b boolean-ranges
          :let [env {"p" a "q" b}
                node (binary op (id "p") (id "q"))]]
    (is (nil? (evaluation-problem env node)) (pr-str op a b))
    (doseq [polarity [true false]]
      (is (nil? (assume-problem env node polarity)) (pr-str op a b polarity)))))

;; ---------------------------------------------------------------------------
;; Nested expressions, generated

(def ^:private int-leaf
  (gen/one-of [(gen/return x)
               (gen/return y)
               (gen/fmap int-lit (gen/elements [-2 -1 0 1 2 3 MAX MIN]))]))

(def ^:private bool-leaf
  (gen/one-of [(gen/return (id "b"))
               (gen/fmap bool-lit gen/boolean)]))

(declare bool-expr)

(defn- int-expr [depth]
  (if (zero? depth)
    int-leaf
    (let [sub (int-expr (dec depth))]
      (gen/frequency
       [[2 int-leaf]
        [4 (gen/let [op (gen/elements ["+" "-" "*" "/" "%"]) l sub rt sub] (binary op l rt))]
        [1 (gen/fmap #(unary "-" %) sub)]
        [1 (gen/let [c (bool-expr (dec depth)) a sub b sub] (when-node c a b))]]))))

(defn- bool-expr [depth]
  (if (zero? depth)
    bool-leaf
    (let [sub (bool-expr (dec depth))
          ints (int-expr (dec depth))]
      (gen/frequency
       [[1 bool-leaf]
        [4 (gen/let [op (gen/elements ["=" "/=" "<" "<=" ">" ">="]) l ints rt ints] (binary op l rt))]
        [3 (gen/let [op (gen/elements ["and" "or" "implies" "=" "/="]) l sub rt sub] (binary op l rt))]
        [1 (gen/fmap #(unary "not" %) sub)]
        [1 (gen/let [c sub a sub b sub] (when-node c a b))]]))))

(def ^:private gen-env
  (gen/let [a (gen/elements small-ranges)
            b (gen/elements small-ranges)
            c (gen/elements boolean-ranges)]
    {"x" a "y" b "b" c}))

(defn- check [property]
  (let [outcome (tc/quick-check 4000 property :seed 20261214 :max-size 30)]
    (is (:pass? outcome) (pr-str (-> outcome :shrunk :smallest)))))

(deftest generated-integer-expressions
  (check (prop/for-all [env gen-env node (int-expr 3)]
                       (nil? (evaluation-problem env node)))))

(deftest generated-conditions
  (check (prop/for-all [env gen-env node (bool-expr 3)]
                       (and (nil? (evaluation-problem env node))
                            (nil? (answer-problem env node))
                            (nil? (assume-problem env node true))
                            (nil? (assume-problem env node false))))))

;; ---------------------------------------------------------------------------
;; What the ranges learn, in the proposal's examples

(defn- expr
  "Nex expression SRC, parsed."
  [src]
  (-> (p/ast (str "let __x := " src)) :statements first :value))

(def ^:private any-int r/any-integer)

(deftest a-require-rules-out-a-call
  (testing "report requires count <= 0, and percent requires whole > 0"
    (let [env (r/assume {"count" any-int} (expr "count <= 0") true)]
      (is (= (r/int-range MIN 0) (get env "count")))
      (is (= :false (r/answer {"whole" (get env "count")} (expr "whole > 0"))))
      (testing "half(count - 1) gives a range up to -1"
        (is (= (r/int-range MIN -1) (:value (r/evaluate env (expr "count - 1")))))
        (is (:raises? (r/evaluate env (expr "count - 1"))) "count may be the least Integer")))))

(deftest a-condition-and-its-negation
  (is (= (r/int-range 6 MAX) (get (r/assume {"n" any-int} (expr "n > 5") true) "n")))
  (is (= (r/int-range MIN 5) (get (r/assume {"n" any-int} (expr "n > 5") false) "n")))
  (is (= (r/int-range 5 5) (get (r/assume {"n" any-int} (expr "n = 5") true) "n")))
  (is (= (r/without any-int 5) (get (r/assume {"n" any-int} (expr "n = 5") false) "n")))
  (is (= (r/int-range 6 MAX) (get (r/assume {"n" any-int} (expr "5 < n") true) "n")))
  (is (= (r/boolean-values [false]) (get (r/assume {"ready" r/any-boolean} (expr "ready") false) "ready")))
  (is (= (r/int-range MIN 5) (get (r/assume {"n" any-int} (expr "not (n > 5)") true) "n"))))

(deftest and-or-implies
  (let [env {"n" any-int "m" any-int}]
    (testing "`a and b` true: both"
      (let [e (r/assume env (expr "n > 0 and m < 0") true)]
        (is (= [(r/int-range 1 MAX) (r/int-range MIN -1)] [(get e "n") (get e "m")]))))
    (testing "`a or b` false: both false"
      (let [e (r/assume env (expr "n > 0 or m < 0") false)]
        (is (= [(r/int-range MIN 0) (r/int-range 0 MAX)] [(get e "n") (get e "m")]))))
    (testing "`a implies b` false: a true and b false"
      (let [e (r/assume env (expr "n > 0 implies m < 0") false)]
        (is (= [(r/int-range 1 MAX) (r/int-range 0 MAX)] [(get e "n") (get e "m")]))))
    (testing "`a or b` true on one name: what either side allows"
      (is (= (r/int-range 0 9) (get (r/assume {"n" (r/int-range 0 100)} (expr "n < 5 or n < 10") true) "n"))))))

(deftest an-end-of-a-range-can-be-excluded
  (is (= (r/int-range 1 10) (get (r/assume {"b" (r/int-range 0 10)} (expr "b /= 0") true) "b")))
  (is (= (r/int-range 0 9) (get (r/assume {"b" (r/int-range 0 10)} (expr "b /= 10") true) "b"))))

(deftest a-value-can-be-left-out-of-the-middle
  (let [b (get (r/assume {"b" any-int} (expr "b /= 0") true) "b")]
    (is (= (r/without any-int 0) b))
    (is (not (r/in-range? b 0)))
    (testing "which proves `b /= 0`, and that dividing by b does not raise"
      (is (= :true (r/answer {"b" b} (expr "b /= 0"))))
      (is (= :false (r/answer {"b" b} (expr "b = 0"))))
      (is (not (:raises? (r/evaluate {"a" (r/int-range 0 10) "b" b} (expr "a / b")))))
      (is (:raises? (r/evaluate {"a" any-int "b" b} (expr "a / b"))) "MIN / -1")
      (is (not (:raises? (r/evaluate {"a" any-int "b" (r/without b -1)} (expr "a / b"))))))
    (testing "a value at an end moves the end"
      (is (= (r/int-range 1 5) (r/without (r/int-range 0 5) 0)))
      (is (= (r/int-range 2 5) (r/without (r/without (r/int-range 0 5) 1) 0))))
    (testing "meet keeps what either leaves out; join what both do"
      (is (= (r/without (r/without (r/int-range -5 5) 0) 1)
             (r/meet (r/without (r/int-range -5 5) 0) (r/without (r/int-range -9 9) 1))))
      (is (= (r/without (r/int-range -9 9) 0)
             (r/join (r/without (r/int-range -5 5) 0) (r/without (r/int-range -9 9) 0))))
      (is (= (r/int-range -9 9)
             (r/join (r/without (r/int-range -5 5) 0) (r/without (r/int-range -9 9) 1)))))
    (testing "nothing left"
      (is (nil? (r/without (r/int-range 3 3) 3))))))

(deftest a-guard-removes-a-possible-raise
  (let [env {"a" any-int "b" (r/int-range 0 10)}]
    (is (:raises? (r/evaluate env (expr "a / b > 1"))) "b may be 0")
    (is (not (:raises? (r/evaluate env (expr "b /= 0 and a / b > 1"))))
        "the right of `and` runs knowing the left is true")
    (is (not (:raises? (r/evaluate env (expr "b = 0 or a % b = 0")))))
    (is (not (:raises? (r/evaluate env (expr "b > 0 implies a / b <= a")))))
    (is (not (:raises? (r/evaluate env (expr "when b = 0 then 0 else a / b end")))))))

(deftest overflow-raises
  (is (:raises? (r/evaluate {"n" any-int} (expr "n + 1"))))
  (is (not (:raises? (r/evaluate {"n" (r/int-range 0 100)} (expr "n + 1")))))
  (is (:raises? (r/evaluate {"n" any-int} (expr "-n"))) "-MIN overflows")
  (testing "an operation that always overflows has no value"
    (is (= {:value :none :raises? true}
           (r/evaluate {"n" (r/int-range MAX MAX)} (expr "n + 1")))))
  (testing "MIN / -1 overflows, but MIN % -1 is 0"
    (let [env {"n" (r/int-range MIN MIN) "d" (r/int-range -1 -1)}]
      (is (= :none (:value (r/evaluate env (expr "n / d")))))
      (is (= {:value (r/int-range 0 0) :raises? false} (r/evaluate env (expr "n % d")))))))

(deftest a-false-condition-ignores-the-values-that-raise
  (testing "the call fails for those values too, with another error"
    (is (= :false (r/answer {"n" (r/int-range 0 MAX)} (expr "n + 1 < 0"))))
    (is (= :unknown (r/answer {"n" (r/int-range 0 MAX)} (expr "n + 1 > 0")))
        "true but for the overflow, so not proved")))

(deftest code-that-cannot-run
  (testing "contradictory facts leave no state"
    (is (nil? (-> {"n" any-int}
                  (r/assume (expr "n < 0") true)
                  (r/assume (expr "n > 5") true)))))
  (testing "and no answer is given there"
    (is (= :unknown (r/answer nil (expr "1 > 2"))))))

(deftest what-the-ranges-do-not-understand
  (let [env {"n" any-int}]
    (is (= :unknown (r/answer env (expr "s.length > 0"))))
    (is (= :unknown (r/answer env (expr "r > 0.0"))))
    (is (= env (r/assume env (expr "s.length > n") true)) "nothing is learnt")
    (testing "a definite side still settles `and`"
      (is (= :false (r/answer env (expr "s.length > 0 and 1 > 2")))))
    (testing "a name the environment does not hold is unknown"
      (is (= :unknown (r/answer env (expr "m > 0")))))))

(deftest constants-agree-with-step-one
  (is (= :false (r/answer {} (expr "0 /= 0"))))
  (is (= :true (r/answer {} (expr "#a = #a"))))
  (is (= :false (r/answer {} (expr "#a = #b"))))
  (is (= :unknown (r/answer {} (expr "#a = 97"))) "a Char is not an Integer")
  (is (= :unknown (r/answer {} (expr "1 / 0 = 0")))))

;; ---------------------------------------------------------------------------
;; Strings

(def ^:private wide "😀")

(def ^:private string-ranges
  "Strings that are one of a few, and strings of some lengths but a few."
  [(r/string-values [""]) (r/string-values ["a"]) (r/string-values [wide])
   (r/string-values ["a" (str "a" wide)]) (r/string-values ["" "aa"])
   r/any-string
   (r/string-range (r/int-range 1 MAX) nil)
   (r/string-range (r/int-range 0 1) nil)
   (r/string-range (r/int-range 2 3) nil)
   (r/string-range (r/int-range 0 2) ["a"])
   (r/string-range (r/int-range 1 2) [(str wide "a") wide])
   (r/string-range (r/int-range 0 0) nil)])

(defn- str-lit [v] {:type :string :value v})
(defn- length-of [n] {:type :call :target n :method "length" :args []})

(def ^:private s (id "s"))
(def ^:private t (id "t"))

(deftest every-string-comparison-on-every-pair
  (doseq [a string-ranges b string-ranges op ["=" "/="]]
    (let [env {"s" a "t" b}
          node (binary op s t)]
      (is (nil? (evaluation-problem env node)) [a b op])
      (is (nil? (answer-problem env node)) [a b op])
      (is (nil? (assume-problem env node true)) [a b op])
      (is (nil? (assume-problem env node false)) [a b op]))))

(deftest every-string-comparison-with-a-constant
  (doseq [a string-ranges v universe op ["=" "/="]]
    (let [env {"s" a}]
      (doseq [node [(binary op s (str-lit v)) (binary op (str-lit v) s)]]
        (is (nil? (answer-problem env node)) [a v op])
        (is (nil? (assume-problem env node true)) [a v op])
        (is (nil? (assume-problem env node false)) [a v op])))))

(deftest every-length-comparison
  (doseq [a string-ranges k (range -1 4) op ["=" "/=" "<" "<=" ">" ">="]]
    (let [env {"s" a}]
      (doseq [node [(binary op (length-of s) (int-lit k)) (binary op (int-lit k) (length-of s))
                    (binary op (length-of "s") (int-lit k))]]
        (is (nil? (evaluation-problem env node)) [a k op])
        (is (nil? (answer-problem env node)) [a k op])
        (is (nil? (assume-problem env node true)) [a k op])
        (is (nil? (assume-problem env node false)) [a k op])))))

(deftest every-concatenation
  (doseq [a string-ranges b string-ranges]
    (let [env {"s" a "t" b}]
      (is (nil? (evaluation-problem env (binary "+" s t))) [a b])
      (is (nil? (evaluation-problem env (length-of (binary "+" s t)))) [a b]))))

(deftest every-meet-and-join
  (doseq [a string-ranges b string-ranges]
    (let [m (r/meet a b)
          j (r/join a b)]
      (doseq [v universe]
        (when (and (holds-string? a v) (holds-string? b v))
          (is (and m (holds-string? m v)) [a b v :meet]))
        (when (or (holds-string? a v) (holds-string? b v))
          (is (holds-string? j v) [a b v :join]))))))

(def ^:private str-leaf
  (gen/one-of [(gen/return s) (gen/return t)
               (gen/fmap str-lit (gen/elements ["" "a" wide (str "a" wide)]))]))

(defn- str-expr [depth]
  (if (zero? depth)
    str-leaf
    (let [sub (str-expr (dec depth))]
      (gen/frequency [[3 str-leaf] [1 (gen/let [l sub rt sub] (binary "+" l rt))]]))))

(defn- str-condition [depth]
  (if (zero? depth)
    (gen/let [l (str-expr 1) rt (str-expr 1) op (gen/elements ["=" "/="])] (binary op l rt))
    (let [sub (str-condition (dec depth))]
      (gen/frequency
       [[3 (gen/let [l (str-expr 1) rt (str-expr 1) op (gen/elements ["=" "/="])] (binary op l rt))]
        [3 (gen/let [e (str-expr 1)
                     k (gen/elements [-1 0 1 2 3])
                     op (gen/elements ["=" "/=" "<" "<=" ">" ">="])]
             (binary op (length-of e) (int-lit k)))]
        [3 (gen/let [op (gen/elements ["and" "or" "implies"]) l sub rt sub] (binary op l rt))]
        [1 (gen/fmap #(unary "not" %) sub)]]))))

(def ^:private gen-string-env
  (gen/let [a (gen/elements string-ranges) b (gen/elements string-ranges)]
    {"s" a "t" b}))

(deftest generated-string-conditions
  (check (prop/for-all [env gen-string-env node (str-condition 2)]
                       (and (nil? (evaluation-problem env node))
                            (nil? (answer-problem env node))
                            (nil? (assume-problem env node true))
                            (nil? (assume-problem env node false))))))

(deftest what-strings-learn
  (let [any {"s" r/any-string}]
    (testing "an empty string is ruled out"
      (is (= :false (r/answer (r/assume any (expr "s /= \"\"") true) (expr "s = \"\""))))
      (is (= :true (r/answer (r/assume any (expr "s /= \"\"") true) (expr "s.length > 0")))))
    (testing "a length rules out a value"
      (is (= :true (r/answer (r/assume any (expr "s.length >= 3") true) (expr "s /= \"ab\"")))))
    (testing "one of a few values"
      (is (= :true (r/answer (r/assume any (expr "s = \"x\" or s = \"y\"") true) (expr "s.length = 1")))))
    (testing "a length in characters"
      (is (= :true (r/answer {} (expr (str "\"a" wide "\".length = 2"))))))
    (testing "a concatenation"
      (is (= :true (r/answer (r/assume any (expr "s /= \"\"") true) (expr "(s + \"!\").length >= 2")))))))

(deftest a-string-and-what-it-cannot-be
  (testing "a value meets a range that leaves it out in nothing"
    (is (nil? (r/meet (r/string-values ["a"]) (r/string-range (r/int-range 0 MAX) ["a"]))))
    (is (nil? (r/meet (r/string-range (r/int-range 0 MAX) ["a"]) (r/string-values ["a"])))))
  (testing "so code that cannot run is seen"
    (is (nil? (r/assume (r/assume {"s" r/any-string} (expr "s /= \"a\"") true) (expr "s = \"a\"") true)))))

(deftest joining-with-what-is-not-followed
  ;; u may be a String field, or a value whose text is "": the result may
  ;; be no longer than s.
  (doseq [src ["s + u" "u + s"]]
    (let [{:keys [value]} (r/evaluate {"s" (r/string-values [""])} (expr src))]
      (is (= :str (:kind value)) src)
      (is (r/in-range? (:length value) 0) src))))

;; ---------------------------------------------------------------------------
;; Reals: every operator on pairs of ranges, each answer checked against
;; running it on the special doubles, the ends and the doubles next to them

(def ^:private real-ends
  [Double/NEGATIVE_INFINITY -1.0e308 -1.0 0.0 Double/MIN_VALUE 1.0 2.0 1.0e308 Double/POSITIVE_INFINITY])

(def ^:private real-ranges
  (vec (concat [(r/real-range nil nil true)]
               (for [[i lo] (map-indexed vector real-ends)
                     hi (drop i real-ends)
                     nan? [false true]
                     ;; not every one: enough to cross each end
                     :when (or nan? (even? (+ i (count (str hi)))))]
                 (r/real-range lo hi nan?)))))

(defn- real-lit [v] {:type :real :value v})

(deftest every-real-operator-on-pairs
  (doseq [op ["+" "-" "*" "/"]
          a real-ranges
          b real-ranges
          :let [env {"x" a "y" b}
                node (binary op x y)]]
    (is (nil? (evaluation-problem env node)) (pr-str op a b (evaluation-problem env node)))))

(deftest real-negation
  (doseq [a real-ranges
          :let [env {"x" a} node (unary "-" x)]]
    (is (nil? (evaluation-problem env node)) (pr-str a))))

(deftest every-real-comparison-on-pairs
  (doseq [op ["=" "/=" "<" "<=" ">" ">="]
          a real-ranges
          b real-ranges
          :let [env {"x" a "y" b}
                node (binary op x y)]]
    (is (nil? (evaluation-problem env node)) (pr-str op a b))
    (is (nil? (answer-problem env node)) (pr-str op a b))
    (doseq [polarity [true false]]
      (is (nil? (assume-problem env node polarity)) (pr-str op a b polarity)))))

(deftest every-real-comparison-with-a-constant
  (doseq [op ["=" "/=" "<" "<=" ">" ">="]
          a real-ranges
          c [-1.0 -0.0 0.0 0.5 1.0 1.0e308]
          node [(binary op x (real-lit c)) (binary op (real-lit c) x)
                (unary "not" (binary op x (real-lit c)))]
          :let [env {"x" a}]]
    (is (nil? (evaluation-problem env node)) (pr-str node a))
    (is (nil? (answer-problem env node)) (pr-str node a))
    (doseq [polarity [true false]]
      (is (nil? (assume-problem env node polarity)) (pr-str node a polarity)))))

(defn- real-term [depth]
  (if (zero? depth)
    (gen/one-of [(gen/elements [x y]) (gen/fmap real-lit (gen/elements [-2.0 -0.0 0.0 0.5 1.0 3.0 1.0e308]))])
    (gen/one-of [(real-term 0)
                 (gen/let [op (gen/elements ["+" "-" "*" "/"]) l (real-term (dec depth)) rt (real-term (dec depth))]
                   (binary op l rt))
                 (gen/fmap #(unary "-" %) (real-term (dec depth)))])))

(defn- real-condition [depth]
  (let [cmp (gen/let [op (gen/elements ["=" "/=" "<" "<=" ">" ">="]) l (real-term 1) rt (real-term 1)]
              (binary op l rt))]
    (if (zero? depth)
      cmp
      (gen/one-of [cmp
                   (gen/let [op (gen/elements ["and" "or" "implies"])
                             l (real-condition (dec depth)) rt (real-condition (dec depth))]
                     (binary op l rt))
                   (gen/fmap #(unary "not" %) (real-condition (dec depth)))]))))

(deftest generated-real-conditions
  (check (prop/for-all [a (gen/elements real-ranges) b (gen/elements real-ranges) node (real-condition 2)]
                       (let [env {"x" a "y" b}]
                         (and (nil? (evaluation-problem env node))
                              (nil? (answer-problem env node))
                              (nil? (assume-problem env node true))
                              (nil? (assume-problem env node false)))))))

(deftest what-reals-learn
  (let [any {"x" r/any-real}]
    (testing "a comparison that holds rules out NaN"
      (is (= :true (r/answer (r/assume any (expr "x > 0.0") true) (expr "x /= 0.0"))))
      (is (= :true (r/answer (r/assume any (expr "x >= 1.0") true) (expr "x - 1.0 >= 0.0")))))
    (testing "one that does not, does not: x may be NaN"
      (is (= :unknown (r/answer (r/assume any (expr "x < 0.0") false) (expr "x >= 0.0"))))
      (is (= :unknown (r/answer (r/assume any (expr "not (x < 0.0)") true) (expr "x >= 0.0")))))
    (testing "x = x is not known: x may be NaN"
      (is (= :unknown (r/answer any (expr "x = x")))))
    (testing "-0.0 is 0.0"
      (is (= :true (r/answer {} (expr "-0.0 = 0.0"))))
      (is (= :false (r/answer {} (expr "-0.0 < 0.0")))))
    (testing "each operation rounds"
      (is (= :false (r/answer {} (expr "0.1 + 0.2 = 0.3"))))
      (is (= :true (r/answer {} (expr "1.0e308 * 10.0 > 1.0e308")))))
    (testing "nothing raises: a zero divisor gives an infinity or NaN"
      (is (false? (:raises? (r/evaluate any (expr "1.0 / x"))))))))
