(ns nex.prove-reals-test
  "Reals in proofs (nex.prove, nex.verify): a Real is Z3's 64-bit floating
   point, and each operation and feature is translated as the runtime
   computes it. Each translation is checked against the runtime on the
   special doubles, value by value, and random routines' proofs are
   checked by running them. These tests run only where Z3 is found."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [nex.confirm :as confirm]
            [nex.eval :as e]
            [nex.types.builtins :as builtins]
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
  [source]
  (let [f (java.io.File/createTempFile "reals" ".nex")]
    (try
      (spit f source)
      (let [prep (e/prepare-file (.getPath f) {:call-sites? true})
            runner (confirm/runner prep (:routines prep))
            ctx ((:load runner))]
        (assoc prep
               :runner (assoc runner :load (constantly ctx))
               :context (#'v/context (or (:purity prep) {}) (:effects prep))))
      (finally (.delete f)))))

(defn- proofs
  "{name proof} for the functions of SOURCE, run with what Z3 finds."
  [source path]
  (let [prep (prepared source)]
    (into {} (for [p (v/prove-routines (:routines prep) path (:runner prep) (:context prep))]
               [(:name (:routine p)) p]))))

(defn- results [p] (mapv (juxt :kind :result) (:obligations p)))

(defn- all-proved? [p] (and (seq (:obligations p)) (every? #(= :proved (:result %)) (:obligations p))))

;; ---------------------------------------------------------------------------
;; Each translation, value by value

(def ^:private specials
  [Double/NaN Double/POSITIVE_INFINITY Double/NEGATIVE_INFINITY 0.0 -0.0 Double/MIN_VALUE
   (- Double/MIN_VALUE) -1.5 1.0 2.5 0.1 Double/MAX_VALUE -1.0e308 0.5 -2.5 9.223372036854775E18
   -9.223372036854775808E18 9.223372036854775808E18])

(def ^:private pair-specials
  "Fewer, for operations on two: each kind of double once."
  [Double/NaN Double/POSITIVE_INFINITY Double/NEGATIVE_INFINITY 0.0 -0.0 Double/MIN_VALUE
   -1.5 1.0 0.1 Double/MAX_VALUE -2.5])

(defn- lit
  "Double D as a Nex expression."
  [d]
  (cond
    (Double/isNaN d) "(0.0 / 0.0)"
    (= Double/POSITIVE_INFINITY d) "(1.0 / 0.0)"
    (= Double/NEGATIVE_INFINITY d) "(-1.0 / 0.0)"
    (= -0.0 d) (if (neg? (Math/copySign 1.0 d)) "(-0.0)" "0.0")
    :else (str "(" d ")")))

(defn- same-claim
  "A Nex condition that RESULT is exactly double D: NaN, or equal and of
   the same sign when a zero."
  [d]
  (if (Double/isNaN d)
    "result /= result"
    (str "result = " (lit d) " and 1.0 / result = 1.0 / " (lit d))))

(defn- feature [name] (get builtins/real-type-methods name))

(def ^:private real-cases
  "[expression expected]: each operation and feature, on special doubles,
   with what the runtime gives."
  (concat
   (for [[op f] [["+" +] ["-" -] ["*" *] ["/" (fn [x y] (/ (double x) (double y)))]]
         a pair-specials b pair-specials]
     [(str (lit a) " " op " " (lit b)) (f (double a) (double b))])
   (for [a specials] [(str "-" (lit a)) (- (double a))])
   (for [n ["abs" "sqrt"] a specials] [(str (lit a) "." n) ((feature n) a)])
   (for [n ["min" "max"] a pair-specials b pair-specials] [(str (lit a) "." n "(" (lit b) ")") ((feature n) a b)])
   (for [i [0 1 -1 9007199254740993 Long/MAX_VALUE Long/MIN_VALUE 123456789]]
     [(str "(" i ").to_real") (double i)])
   ;; an Integer with a Real is its double, rounded to nearest: these
   ;; differ from what rounding down gives
   (for [i [9007199254740995 -9007199254740995 Long/MAX_VALUE]
         a [0.0 1.0 -0.5]
         [op f] [["+" +] ["*" *]]]
     [(str "(" i ") " op " " (lit a)) (f (double i) a)])))

(def ^:private boolean-cases
  (for [[op f] [["=" ==] ["/=" (complement ==)] ["<" <] ["<=" <=] [">" >] [">=" >=]]
        a pair-specials b pair-specials]
    [(str (lit a) " " op " " (lit b)) (boolean (f (double a) (double b)))]))

(def ^:private integer-cases
  "[expression expected], expected nil where the runtime raises."
  (for [n ["round" "floor" "ceiling" "truncate"]
        a (concat specials [2.4999999999999996 -0.5 0.49999999999999994 -2.4999999999999996 1.0e18 -3.7])]
    [(str (lit a) "." n) (try ((feature n) a) (catch Exception _ nil))]))

(defn- routines-source
  "One function for each case of CASES, of result type TYPE, whose
   postcondition is CLAIM of what is expected."
  [prefix cases type claim]
  (str/join "\n" (map-indexed (fn [i [expr expected]]
                                (str "function " prefix i "(): " type "\ndo\n  result := " expr
                                     "\nensure\n  exact: " (claim expected) "\nend\n"))
                              cases)))

(defn- case-results
  [path prefix cases type claim]
  (let [found (proofs (routines-source prefix cases type claim) path)]
    (map-indexed (fn [i c] [c (results (get found (str prefix i)))]) cases)))

(deftest each-real-operation-is-what-the-runtime-computes
  (with-z3 [path]
    (doseq [[c rs] (case-results path "r" real-cases "Real" same-claim)]
      (is (= [[:ensure :proved]] rs) (pr-str c)))
    (doseq [[c rs] (case-results path "b" boolean-cases "Boolean" #(str "result = " %))]
      (is (= [[:ensure :proved]] rs) (pr-str c)))))

(deftest each-conversion-raises-where-the-runtime-does
  (with-z3 [path]
    (doseq [[[expr expected :as c] rs] (case-results path "i" integer-cases "Integer"
                                                     #(str "result = " (or % 0)))]
      (if (some? expected)
        (is (= [[:conversion :proved] [:ensure :proved]] rs) (pr-str c))
        (is (= :failed (second (first rs))) (pr-str c rs))))))

;; ---------------------------------------------------------------------------
;; Routines

(deftest what-is-proved-of-reals
  (with-z3 [path]
    (let [found (proofs "function shifted(x: Real): Real
require
  big: x > 1.0
do
  result := x - 1.0
ensure
  positive: result > 0.0
end

function reflexive(x: Real): Boolean
do
  result := x = x
ensure
  always: result
end

function sums(a, b: Real): Real
require
  given: a = a and b = b
do
  result := (a + b) - b
ensure
  back: result = a
end

function rounded(x: Real): Integer
do
  result := x.round
end

function bounded(x: Real): Integer
require
  small: x >= -1000.0 and x <= 1000.0
do
  result := x.floor
end

function promoted(x: Real): Real
require
  pos: x >= 0.0
do
  result := x + 1
ensure
  bigger: result >= 1.0
end

function absolute(x: Real): Real
do
  result := x.abs
ensure
  not_negative: result >= 0.0
end

function counted(n: Integer): Real
require
  ok: n >= 0 and n <= 100
do
  result := n.to_real + 0.5
ensure
  positive: result > 0.0
end
" path)]
      (testing "a comparison that holds rules out NaN"
        (is (all-proved? (get found "shifted")) (results (get found "shifted"))))
      (testing "x = x is false for NaN, and a run shows it"
        (is (= [[:ensure :failed]] (results (get found "reflexive")))))
      (testing "each operation rounds: (a + b) - b is not always a"
        (is (not (all-proved? (get found "sums"))) (results (get found "sums"))))
      (testing "a conversion raises for NaN, and one in range does not"
        (is (= [[:conversion :failed]] (results (get found "rounded"))))
        (is (all-proved? (get found "bounded")) (results (get found "bounded"))))
      (testing "an Integer with a Real is its double"
        (is (all-proved? (get found "promoted")) (results (get found "promoted")))
        (is (all-proved? (get found "counted")) (results (get found "counted"))))
      (testing "abs keeps NaN"
        (is (= [[:ensure :failed]] (results (get found "absolute"))))))))

(deftest arrays-and-fields-of-reals
  (with-z3 [path]
    (let [found (proofs "function first(xs: Array[Real]): Real
require
  some: xs.length > 0
do
  result := xs.get(0)
end

function filled(n: Integer): Array[Real]
require
  ok: n >= 1 and n <= 10
do
  result := create Array[Real].filled(n, 1.5)
ensure
  value: result.get(0) = 1.5
end

class Account
  feature
    balance: Real
    deposit(amount: Real)
      require
        positive: amount > 0.0 and amount < 1.0e300
      do
        balance := balance + amount
      ensure
        more: balance >= old balance or old balance /= old balance
      end
end
" path)]
      (is (all-proved? (get found "first")) (results (get found "first")))
      (is (all-proved? (get found "filled")) (results (get found "filled")))
      (testing "a Real field"
        (is (all-proved? (get found "deposit")) (results (get found "deposit")))))))

;; Random routines on Reals, each proof checked by running them on the
;; special doubles.

(def ^:private stmt-gen
  (gen/elements ["result := x + y" "result := x - 1.0" "result := x * 2.0" "result := x / y"
                 "result := x.abs" "result := x.min(y)" "result := x.max(y)" "result := -x"
                 "result := (x + y) / 2.0" "result := x.sqrt" "result := y"
                 "if x > y then\n    result := x\n  else\n    result := y\n  end"
                 "if x /= x then\n    result := 0.0\n  else\n    result := x\n  end"
                 "result := n.to_real + x"]))

(def ^:private claim-gen
  (gen/elements ["result >= 0.0" "result = result" "result /= result" "result >= x" "result <= x"
                 "result = x or result = y" "x > 0.0 implies result > 0.0" "result < 1.0e308"
                 "x = x implies result = result" "result = 0.0" "not (result < 0.0)"
                 "result.abs >= 0.0" "(x >= 0.0 and x <= 10.0) implies result.round <= 20"]))

(def ^:private routine-gen
  (gen/let [s (gen/vector stmt-gen 1 2)
            claims (gen/vector claim-gen 1 2)
            pre (gen/elements ["x = x" "x >= 0.0" "x > 1.0 and y > 1.0" "y /= 0.0" "true" "x < 100.0"])]
    (str "function g(x, y: Real, n: Integer): Real
require
  given: " pre "
  small: n >= 0 and n < 3
do
  " (str/join "\n  " s) "
ensure
" (str/join "" (map-indexed #(str "  claim_" %1 ": " %2 "\n") claims)) "end
")))

(def ^:private inputs
  (let [xs [Double/NaN Double/POSITIVE_INFINITY Double/NEGATIVE_INFINITY 0.0 -0.0 Double/MIN_VALUE
            -1.5 1.0 2.5 5.0 1.0e308 Double/MAX_VALUE 99.99]]
    (vec (for [x xs y [Double/NaN 0.0 -0.0 1.5 -3.0 Double/POSITIVE_INFINITY 1.0e308] n [0 2]]
           ["g" {"x" x "y" y "n" n}]))))

(def ^:private routine-count 100)

(deftest z3-proofs-on-reals-hold-when-run
  (with-z3 [path]
    (let [counted (atom 0)]
      (doseq [source (map #(gen/generate routine-gen 6 %) (range routine-count))
              :let [prep (try (prepared source) (catch Exception _ nil))]
              :when prep]
        (let [p (first (filter #(= "g" (:name (:routine %)))
                               (v/prove-routines (:routines prep) path nil (:context prep))))
              proved (filter #(= :proved (:result %)) (:obligations p))
              runs (vec (for [[w values] inputs] (confirm/run-function (:runner prep) w values)))]
          (doseq [run runs]
            (is (nil? (:skipped run)) (:skipped run)))
          (doseq [o proved]
            (swap! counted inc)
            (doseq [run runs]
              (is (not (confirm/breaks? o run)) [source (:text run) (:message (:outcome run))])))))
      (testing "and enough are proved for this to test something"
        (println "proofs on Reals checked by running them:" @counted)
        (is (< 40 @counted))))))

(deftest what-is-checked-without-being-translated
  (with-z3 [path]
    (testing "a Real starts as 0.0, the positive zero"
      (let [found (proofs "function zero(): Real
do
ensure
  is_zero: result = 0.0 and 1.0 / result > 0.0
end
" path)]
        (is (all-proved? (get found "zero")) (results (get found "zero")))))
    (testing "a conversion of a Real nex verify does not follow is still an obligation"
      (let [found (proofs "function g(n: Integer): Integer
do
  let xs: Array[Array[Real]] := [[1.5]]
  result := xs.get(0).get(0).round
end
" path)]
        (is (= [[:conversion :unknown]] (results (get found "g"))))))))

(deftest a-goal-that-reads-no-real-is-asked-without-reals
  (let [parts @#'nex.prove/top-level-parts
        conjuncts @#'nex.prove/conjuncts
        without @#'nex.prove/without-reals]
    (testing "a term's parts, whatever its strings and quoted symbols hold"
      (is (= ["and" "a" "(b c)" "\"x)(\"\" y\"" "|q r|" "(fp.gt x y)"]
             (parts "(and a (b c) \"x)(\"\" y\" |q r| (fp.gt x y))"))))
    (testing "the conjuncts at any depth"
      (is (= ["a" "(fp.lt x y)" "(> n 0)"] (conjuncts "(and (and a (fp.lt x y)) (> n 0))")))
      (is (= ["(or a b)"] (conjuncts "(or a b)"))))
    (testing "an implication whose condition reads a Real is left out whole"
      (is (= [[] [] "true"]
             (mapv #(if (string? %) % (vec %))
                   (without ["(=> (and (fp.gt x y) (> m 0)) (> n 0))"] [] "true")))))
    (testing "what reads a Real is left out"
      (is (= [["(> n 0)"] [] "(> n 0)"]
             (mapv #(if (string? %) % (vec %))
                   (without ["(fp.eq a b)" "(> n 0)"] [] "(and (fp.gt x (_ +zero 11 53)) (> n 0))"))))))
  (with-z3 [path]
    (testing "and an Integer obligation after Real work is still proved"
      (let [found (proofs "function scaled(x: Real, n: Integer): Integer
require
  small: n >= 0 and n < 100
do
  if x > 0.0 and x * x / 3.0 > x.sqrt then
    result := n + 1
  else
    result := n - 1
  end
end
" path)]
        (is (all-proved? (get found "scaled")) (results (get found "scaled")))))))
