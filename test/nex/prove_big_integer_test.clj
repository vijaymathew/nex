(ns nex.prove-big-integer-test
  "The library's math/Big_Integer in proofs (docs/proposals/
   unbounded-contracts.md, step 4): a Big_Integer is a Z3 integer, and each
   of its features is what it computes (nex.prove/big-feature); a
   precondition of one is an obligation of the routine that calls it,
   which a run confirms where the feature raises for it. Its Java code
   changes nothing (nex.intern/effect-free-library?), so interning it
   leaves what nex verify knows of arrays, and what nex check may call,
   as they were. Claims proved are checked against Java's BigInteger on
   random numbers. These tests run only where Z3 is found."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nex.check :as check]
            [nex.confirm :as confirm]
            [nex.eval :as e]
            [nex.verify :as v]
            [nex.z3 :as z3]))

(def ^:private real-z3
  (delay (when-let [{:keys [path]} (z3/find-z3)]
           (when (z3/version path) path))))

(defmacro ^:private with-z3
  [[path-sym] & body]
  `(if-let [~path-sym @real-z3]
     (do ~@body)
     (println "Z3 was not found: skipping a test that needs it")))

(defn- prepared
  "SOURCE, after `intern math/Big_Integer`, written to a file and prepared
   as nex verify prepares it, with its runner and its context."
  [source]
  (let [f (java.io.File/createTempFile "big_verify" ".nex")]
    (try
      (spit f (str "intern math/Big_Integer\n\n" source))
      (let [prep (e/prepare-file (.getPath f) {:call-sites? true})
            runner (confirm/runner prep (:routines prep))
            ctx ((:load runner))]
        (assoc prep
               :runner (assoc runner :load (constantly ctx))
               :context (#'v/context (or (:purity prep) {}) (:effects prep))))
      (finally (.delete f)))))

(defn- proofs
  "{name proof} for the routines of SOURCE, run with what Z3 finds."
  ([source path] (proofs source path (prepared source)))
  ([_ path prep]
   (into {} (for [p (v/prove-routines (:routines prep) path (:runner prep) (:context prep))
                  :let [r (:routine p)]]
              [(if (= :function (:kind r)) (:name r) (str (:class r) "." (:name r))) p]))))

(defn- results [p] (mapv (juxt :kind :result) (:obligations p)))

(defn- all-proved? [p] (and (seq (:obligations p)) (every? #(= :proved (:result %)) (:obligations p))))

(defn- confirmed?
  "Whether obligation O failed, with a run that broke it."
  [o]
  (and (= :failed (:result o)) (= :failed (get-in o [:reason :run :result]))))

;; ---------------------------------------------------------------------------
;; Each feature, as what it computes

(def ^:private true-claims
  "function t_plus(x, y: Big_Integer): Big_Integer
do
  result := x + y
ensure
  ok: result - y = x and x.plus(y) = result and x.minus(y) = x - y
end

function t_times(x, y: Big_Integer): Big_Integer
do
  result := x * y
ensure
  ok: result.sign = x.sign * y.sign and y.times(x) = result
end

function t_div(x, y: Big_Integer): Big_Integer
require
  nz: not y.is_zero
do
  result := x / y
ensure
  ok: result * y + x % y = x and x.quotient(y) = result
  small: (x % y).abs < y.abs
  toward_zero: result.abs <= x.abs
  sign: (x % y).is_zero or (x % y).sign = x.sign
end

function t_neg(x: Big_Integer): Big_Integer
do
  result := x.negated
ensure
  ok: result + x = create Big_Integer.from_integer(0) and result.abs = x.abs and result.sign = -x.sign
end

function t_cmp(x, y: Big_Integer): Integer
do
  result := x.compare(y)
ensure
  ok: (result < 0) = (x < y) and (result = 0) = (x = y) and (result > 0) = (x > y)
  ordered: (x <= y) = not (x > y) and (x >= y) = not (x < y)
  equal: x.equals(y) = (x = y) and (x /= y) = not (x = y)
end

function t_fits(n: Integer): Big_Integer
do
  result := create Big_Integer.from_integer(n)
ensure
  ok: result.fits_integer and result.to_integer = n
end

function t_pow(x: Big_Integer): Big_Integer
do
  result := x.power(0) + x ^ 0
ensure
  ok: result = create Big_Integer.from_integer(2)
end

function t_pow_lit(): Big_Integer
do
  result := (create Big_Integer.from_integer(2)) ^ 64
ensure
  ok: not result.fits_integer
  value: result = create Big_Integer.from_string(\"18446744073709551616\")
end

function t_pow_unit(n: Integer): Big_Integer
require
  not_negative: n >= 0 and n <= 2147483647
do
  result := (create Big_Integer.from_integer(1)) ^ n
ensure
  one: result = create Big_Integer.from_integer(1)
end

function t_str(x: Big_Integer): String
do
  result := x.to_string
ensure
  ok: result.length > 0
  signed: result.starts_with(\"-\") = (x.sign < 0)
end

function t_real(n: Integer): Real
do
  result := (create Big_Integer.from_integer(n)).to_real
ensure
  ok: result = n.to_real
end

function t_gcd(x, y: Big_Integer): Big_Integer
do
  result := x.gcd(y)
ensure
  ok: result.sign >= 0 and result.is_zero = (x.is_zero and y.is_zero)
end

function t_bits(x: Big_Integer): Integer
do
  result := x.bit_length
ensure
  ok: result >= 0 and (result = 0) = x.is_zero
end

function t_parse(): Big_Integer
do
  result := create Big_Integer.from_string(\"-123456789012345678901234567890\")
ensure
  ok: result.sign < 0 and not result.fits_integer
  value: result + create Big_Integer.from_string(\"123456789012345678901234567890\") = create Big_Integer.from_integer(0)
end
")

(deftest each-feature-is-what-it-computes
  (with-z3 [path]
    (let [ps (proofs true-claims path)]
      (is (= 14 (count ps)))
      (doseq [[n p] ps]
        (is (all-proved? p) (str n " " (results p)))))))

(def ^:private false-claims
  "function f_plus(x, y: Big_Integer): Big_Integer
do
  result := x + y
ensure
  bad: result > x
end

function f_div(x, y: Big_Integer): Big_Integer
require
  nz: not y.is_zero
do
  result := x / y
ensure
  bad: result * y = x
end

function f_fits(x: Big_Integer): Boolean
do
  result := x.fits_integer
ensure
  bad: result
end

function f_pow(x: Big_Integer): Big_Integer
do
  result := x * x * x
ensure
  bad: result.sign >= 0
end

function f_neg(x: Big_Integer): Big_Integer
do
  result := x.negated
ensure
  bad: result /= x
end

function f_rem_sign(x, y: Big_Integer): Big_Integer
require
  nz: not y.is_zero
do
  result := x % y
ensure
  bad: result.sign >= 0
end

function f_past_integer(n: Integer): Big_Integer
do
  result := create Big_Integer.from_integer(n) * create Big_Integer.from_integer(n)
ensure
  bad: result.fits_integer
end
")

(deftest a-false-claim-fails-with-a-run
  (with-z3 [path]
    (let [ps (proofs false-claims path)]
      (is (= 7 (count ps)))
      (doseq [[n p] ps
              :let [os (:obligations p)]]
        (is (= [:failed] (mapv :result (filter #(= :ensure (:kind %)) os))) n)
        (is (every? confirmed? (filter #(= :ensure (:kind %)) os)) n)
        (is (every? #(= :proved (:result %)) (remove #(= :ensure (:kind %)) os)) n)))))

;; ---------------------------------------------------------------------------
;; Preconditions of its features

(def ^:private preconditions
  "function no_fit(n: Integer): Integer
do
  result := (create Big_Integer.from_integer(n) + create Big_Integer.from_integer(n)).to_integer
end

function fits(n: Integer): Integer
require
  half: n > -1000 and n < 1000
do
  result := (create Big_Integer.from_integer(n) + create Big_Integer.from_integer(n)).to_integer
end

function per(n, d: Integer): Big_Integer
do
  result := create Big_Integer.from_integer(n) / create Big_Integer.from_integer(d)
end

function per_safe(n, d: Integer): Big_Integer
require
  nz: d /= 0
do
  result := create Big_Integer.from_integer(n) / create Big_Integer.from_integer(d)
end

function rem(n, d: Integer): Big_Integer
do
  result := (create Big_Integer.from_integer(n)).remainder(create Big_Integer.from_integer(d))
end

function pw(n, e: Integer): Big_Integer
do
  result := create Big_Integer.from_integer(n) ^ e
end

function parsed(s: String): Big_Integer
do
  result := create Big_Integer.from_string(s)
end

function parsed_literal(): Big_Integer
do
  result := create Big_Integer.from_string(\"-0042\")
ensure
  value: result.to_integer = -42
end
")

(deftest a-features-precondition-is-an-obligation
  (with-z3 [path]
    (let [ps (proofs preconditions path)
          o (fn [n k] (first (filter #(= k (:kind %)) (:obligations (get ps n)))))]
      (testing "broken, each confirmed by a run that fails it"
        (is (confirmed? (o "no_fit" :overflow)))
        (is (confirmed? (o "per" :division)) "an operator, `/`")
        (is (confirmed? (o "rem" :division)) "a call, `remainder`")
        (is (confirmed? (o "pw" :power)) "a negative exponent of `^`")
        (is (confirmed? (o "parsed" :callee-require)) "from_string's digits"))
      (testing "kept"
        (is (all-proved? (get ps "fits")))
        (is (all-proved? (get ps "per_safe")))
        (is (all-proved? (get ps "parsed_literal"))))
      (testing "a power's size, followed only for numbers written out"
        (is (= :unknown (:result (first (filter :limit? (:obligations (get ps "pw")))))))))))

(deftest a-small-power-is-a-product
  (with-z3 [path]
    (let [p (get (proofs "function square(x: Big_Integer): Big_Integer
do
  result := x ^ 2
ensure
  product: result = x * x
  cube_differs: result * x = x ^ 3
end
" path) "square")
          by-kind (group-by :kind (:obligations p))]
      (is (= [:proved :proved] (mapv :result (:ensure by-kind))))
      (testing "its size, which no known bound on x shows"
        (is (every? #(= :unknown (:result %)) (filter :limit? (:obligations p))))))))

(deftest a-power-of-one-needs-an-exponent-java-takes
  (with-z3 [path]
    (let [p (get (proofs "function unit(n: Integer): Big_Integer
require
  not_negative: n >= 0
do
  result := (create Big_Integer.from_integer(1)) ^ n
end
" path) "unit")]
      (is (confirmed? (first (filter :limit? (:obligations p))))
          "fits_java: past 2147483647 BigInteger.pow raises"))))

(deftest a-features-precondition-leaves-the-call-sites
  (with-z3 [_]
    (let [prep (prepared "function inside(n: Integer): Integer
do
  result := (create Big_Integer.from_integer(n)).to_integer
end

function java(raw: Any): Big_Integer
do
  result := create Big_Integer.from_java(raw)
end

print((create Big_Integer.from_integer(3)).to_integer)
")
          callees (frequencies (map :callee (:call-sites prep)))]
      (is (= {"Big_Integer.from_java" 1 "Big_Integer.to_integer" 1} callees)
          "in a routine only from_java's, which asks what a Java object is; at top level, all"))))

;; ---------------------------------------------------------------------------
;; Classes, loops and calls

(def ^:private in-use
  "class Counter
  feature
    total: Big_Integer
  create
    make()
    do
      total := create Big_Integer.from_integer(0)
    ensure
      zero: total.is_zero
    end
  feature
    add(n: Integer)
    require
      positive: n > 0
    do
      total := total + create Big_Integer.from_integer(n)
    ensure
      grew: total > old total
      by_n: total - old total = create Big_Integer.from_integer(n)
    end
  invariant
    not_negative: total.sign >= 0
end

function factorial(n: Integer): Big_Integer
require
  not_negative: n >= 0 and n < 1000
do
  result := create Big_Integer.from_integer(1)
  from
    let i := 1
  invariant
    positive: result.sign > 0
    counted: i >= 1 and i <= n + 1
  variant
    n + 1 - i
  until
    i > n
  do
    result := result * create Big_Integer.from_integer(i)
    i := i + 1
  end
ensure
  positive: result.sign > 0
end

function twice(x: Big_Integer): Big_Integer
do
  result := x + x
ensure
  doubled: result = x * create Big_Integer.from_integer(2)
end

function four_times(x: Big_Integer): Big_Integer
do
  result := twice(twice(x))
ensure
  quadrupled: result = x * create Big_Integer.from_integer(4)
end

function first_kept(xs: Array[Integer], x: Big_Integer): Integer
require
  some: xs.length > 0
  small: xs.get(0) > 0 and xs.get(0) < 100
do
  let y := x * x + create Big_Integer.from_integer(xs.get(0))
  result := xs.get(0)
ensure
  same: result = xs.get(0)
  positive: result > 0
end
")

(deftest fields-old-loops-and-calls
  (with-z3 [path]
    (let [ps (proofs in-use path)]
      (doseq [n ["Counter.make" "Counter.add" "factorial" "twice" "four_times" "first_kept"]]
        (is (all-proved? (get ps n)) (str n " " (results (get ps n))))))))

(deftest interning-it-keeps-what-is-known-of-arrays
  (testing "its equals, hash, compare and to_string change nothing"
    (with-z3 [path]
      (let [p (get (proofs "function kept(xs: Array[Integer]): Integer
require
  some: xs.length > 0
do
  print(xs)
  result := xs.get(0)
ensure
  same: result = xs.get(0)
end
" path) "kept")]
        (is (all-proved? p) (str (results p)))))))

(deftest an-interned-files-functions-are-its-own
  (testing "nex verify proves the routines of the file it is given, not those it interns"
    (with-z3 [path]
      (let [prep (prepared "intern math/Random

function one(): Integer
do
  result := 1
ensure
  positive: result > 0
end
")]
        (is (= #{"one"} (set (keys (proofs nil path prep)))))
        (is (empty? (:call-sites prep)) "nor their calls")))))

(deftest a-class-of-its-name-not-the-librarys-is-an-object
  (with-z3 [path]
    (let [f (java.io.File/createTempFile "own_big" ".nex")]
      (try
        (spit f "class Big_Integer
  feature
    n: Integer
  create
    from_integer(k: Integer)
    do
      n := 0
    end
  feature
    plus(other: Big_Integer): Big_Integer
      alias \"+\"
    do
      result := other
    end
end

function sum(a, b: Integer): Big_Integer
do
  result := create Big_Integer.from_integer(a) + create Big_Integer.from_integer(b)
ensure
  bad: result = create Big_Integer.from_integer(b) + create Big_Integer.from_integer(a)
end
")
        (let [prep (e/prepare-file (.getPath f) {:call-sites? true})
              p (first (filter #(= "sum" (:name (:routine %)))
                               (v/prove-routines (:routines prep) path nil
                                                 (#'v/context (or (:purity prep) {}) (:effects prep)))))]
          (is (not= :proved (:result (first (:obligations p))))))
        (finally (.delete f))))))

(deftest the-constants-are-their-numbers
  (with-z3 [path]
    (let [found (proofs "function doubled(x: Big_Integer): Big_Integer
do
  result := x * Big_Integer.TWO
ensure
  twice: result = x + x
end

function factorial(n: Integer): Big_Integer
  require
    small: n >= 0 and n < 100
  do
    result := Big_Integer.ONE
    from
      let i := 1
    invariant
      positive: result > Big_Integer.ZERO
      counted: 1 <= i and i <= n + 1
    variant
      n + 1 - i
    until
      i > n
    do
      result := result * create Big_Integer.from_integer(i)
      i := i + 1
    end
  ensure
    positive: result > Big_Integer.ZERO
  end

function numbers(): Big_Integer
do
  result := Big_Integer.TEN
ensure
  ten: result.to_integer = 10
  zero: Big_Integer.ZERO.is_zero
  sum: Big_Integer.ONE + Big_Integer.ONE = Big_Integer.TWO
  made: Big_Integer.TWO * Big_Integer.TWO * Big_Integer.TWO + Big_Integer.TWO = result
end

function wrong(): Big_Integer
do
  result := Big_Integer.TEN
ensure
  wrong: result = Big_Integer.ONE + Big_Integer.TEN
end

function same_object(): Boolean
do
  result := create Big_Integer.from_integer(1) == Big_Integer.ONE
ensure
  claimed: result
end

function same_constant(): Boolean
do
  result := Big_Integer.ONE == Big_Integer.ONE
ensure
  claimed: result
end
" path)]
      (doseq [n ["doubled" "factorial" "numbers"]]
        (is (all-proved? (get found n)) [n (results (get found n))]))
      (is (confirmed? (first (:obligations (get found "wrong")))) (results (get found "wrong")))
      (testing "== asks for the same object, which a constant equal to a new one is not"
        (is (confirmed? (first (:obligations (get found "same_object")))) (results (get found "same_object")))
        (is (= [[:ensure :unknown]] (results (get found "same_constant"))))))))

(deftest constants-of-a-class-of-its-name-are-not-numbers
  (with-z3 [path]
    (let [f (java.io.File/createTempFile "own_big_constants" ".nex")]
      (try
        (spit f "class Big_Integer
  create
    from_integer(k: Integer)
    do
    end
  feature
    ZERO = create Big_Integer.from_integer(0)
    ONE = create Big_Integer.from_integer(1)
end

function same(): Boolean
do
  result := Big_Integer.ZERO = Big_Integer.ONE
ensure
  bad: not result
end
")
        (let [prep (e/prepare-file (.getPath f) {:call-sites? true})
              p (first (filter #(= "same" (:name (:routine %)))
                               (v/prove-routines (:routines prep) path nil
                                                 (#'v/context (or (:purity prep) {}) (:effects prep)))))]
          (is (not= :proved (:result (first (:obligations p)))) (results p)))
        (finally (.delete f))))))

(deftest nex-check-calls-what-uses-it
  (let [f (java.io.File/createTempFile "check_big" ".nex")]
    (try
      (spit f "intern math/Big_Integer

function doubled(n: Integer): Integer
require
  small: n > -1000 and n < 1000
do
  result := (create Big_Integer.from_integer(n) * create Big_Integer.from_integer(2)).to_integer
ensure
  twice: result = n + n
end
")
      (let [out (with-out-str (is (zero? (check/check-file (.getPath f) {:seed 1 :sequences 20}))))]
        (is (re-find #"Free functions: 20 sequences" out) out)
        (is (not (str/includes? out "may have effects")) out))
      (finally (.delete f)))))

;; ---------------------------------------------------------------------------
;; Claims proved hold of Java's BigInteger

(def ^:private atoms
  [["x" (fn [x _] x)] ["y" (fn [_ y] y)]
   ["create Big_Integer.from_integer(3)" (fn [_ _] (biginteger 3))]
   ["create Big_Integer.from_string(\"-100000000000000000000\")" (fn [_ _] (biginteger -100000000000000000000))]])

(defn- random-expression
  "[nex-text clojure-fn] of a random expression over x and y, of DEPTH."
  [^java.util.Random r depth]
  (if (or (zero? depth) (< (.nextInt r 3) 1))
    (nth atoms (.nextInt r (count atoms)))
    (let [[at af] (random-expression r (dec depth))
          [bt bf] (random-expression r (dec depth))]
      (case (.nextInt r 6)
        0 [(str "(" at " + " bt ")") (fn [x y] (.add ^BigInteger (af x y) (bf x y)))]
        1 [(str "(" at " - " bt ")") (fn [x y] (.subtract ^BigInteger (af x y) (bf x y)))]
        2 [(str "(" at " * " bt ")") (fn [x y] (.multiply ^BigInteger (af x y) (bf x y)))]
        3 [(str "(" at ").negated") (fn [x y] (.negate ^BigInteger (af x y)))]
        4 [(str "(" at ").abs") (fn [x y] (.abs ^BigInteger (af x y)))]
        ;; divided by y, which the precondition says is not zero
        5 [(str "(" at " / y)") (fn [x y] (.divide ^BigInteger (af x y) y))]))))

(def ^:private claims
  [["result.sign >= 0" (fn [r _ _] (>= (.signum ^BigInteger r) 0))]
   ["result >= x" (fn [r x _] (>= (.compareTo ^BigInteger r x) 0))]
   ["result = x * y" (fn [r x y] (= r (.multiply ^BigInteger x y)))]
   ["result.abs >= y.abs or result.abs < y.abs" (fn [_ _ _] true)]
   ["result = result.negated.negated" (fn [_ _ _] true)]
   ["(result - x) + x = result" (fn [_ _ _] true)]
   ["result.fits_integer" (fn [r _ _] (< (.bitLength ^BigInteger r) 64))]
   ["result /= x" (fn [r x _] (not= r x))]])

(deftest claims-proved-hold-of-bigintegers
  (with-z3 [path]
    (let [r (java.util.Random. 7)
          cases (vec (for [i (range 40)]
                       (let [[et ef] (random-expression r 3)
                             [ct cf] (nth claims (.nextInt r (count claims)))]
                         {:name (str "r" i) :text et :value ef :claim ct :holds cf})))
          source (str/join "\n"
                           (for [{:keys [name text claim]} cases]
                             (str "function " name "(x, y: Big_Integer): Big_Integer\n"
                                  "require\n  nz: not y.is_zero\n"
                                  "do\n  result := " text "\n"
                                  "ensure\n  claim: " claim "\nend\n")))
          ps (proofs source path)
          samples (let [r (java.util.Random. 11)]
                    (vec (for [_ (range 200)]
                           (let [big #(let [b (BigInteger. (int (inc (.nextInt r 100))) r)]
                                        (if (.nextBoolean r) (.negate b) b))
                                 y (loop [y (big)] (if (zero? (.signum ^BigInteger y)) (recur (big)) y))]
                             [(big) y]))))
          proved (atom 0)]
      (doseq [{:keys [name value holds text claim]} cases
              :let [p (get ps name)
                    o (first (filter #(= :ensure (:kind %)) (:obligations p)))]]
        (is (some? o) name)
        (when (= :proved (:result o))
          (swap! proved inc)
          (doseq [[x y] samples]
            (is (holds (value x y) x y) (str name ": " text " gives " claim " false for " x ", " y))))
        (when (= :failed (:result o))
          (is (confirmed? o) name)))
      (is (< 5 @proved) "some claims are proved"))))
