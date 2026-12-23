(ns nex.prove-powers-test
  "nex verify follows `b ^ e` when the exponent is not written out: of a
   literal base, as a power whose value is known for every exponent that
   fits and whose facts hold of every power; of an exponent written out, as
   a product; of any other, unfolded as far as a written-out exponent is.
   Each proof is checked against the powers it claims. These tests run only
   where Z3 is found."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nex.confirm :as confirm]
            [nex.eval :as e]
            [nex.prove]
            [nex.types.runtime :as rt]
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
  (let [f (java.io.File/createTempFile "powers" ".nex")]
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
  "{routine-name proof} for SOURCE, its functions run with what Z3 finds."
  [source path]
  (let [prep (prepared source)]
    (into {} (for [p (v/prove-routines (:routines prep) path (:runner prep) (:context prep))]
               [(:name (:routine p)) p]))))

(defn- kinds [p] (mapv (juxt :kind :result) (:obligations p)))

(defn- results [p] (set (map :result (:obligations p))))

(deftest the-limits-are-the-runtimes
  (testing "the greatest exponent that fits in an Integer"
    (doseq [b (concat (range -10 -1) (range 2 11) [1000 -1000 3037000499 Long/MAX_VALUE Long/MIN_VALUE])]
      (let [k (#'nex.prove/int64-power-limit b)]
        (is (some? (rt/nex-int-pow b k)) [b k])
        (is (thrown? Exception (rt/nex-int-pow b (inc k))) [b k]))))
  (testing "the greatest exponent a contract computes"
    (doseq [b [2 -2 3 -3 7 10 -10 1000 Long/MAX_VALUE Long/MIN_VALUE]]
      (let [k (#'nex.prove/exact-power-limit b)]
        (is (some? (rt/exact-arithmetic "^" b k)) [b k])
        (is (thrown? Exception (rt/exact-arithmetic "^" b (inc k))) [b k])))))

(deftest a-literal-base-fits-up-to-its-limit
  (with-z3 [path]
    (let [found (proofs "function two_fits(n: Integer): Integer
  require
    small: n >= 0 and n <= 62
  do
    result := 2 ^ n
  end

function two_over(n: Integer): Integer
  require
    small: n >= 0 and n <= 63
  do
    result := 2 ^ n
  end

function minus_two(n: Integer): Integer
  require
    small: n >= 0 and n <= 63
  do
    result := (-2) ^ n
  end

function minus_two_over(n: Integer): Integer
  require
    small: n >= 0 and n <= 64
  do
    result := (-2) ^ n
  end

function ten(n: Integer): Integer
  require
    small: n >= 0 and n <= 18
  do
    result := 10 ^ n
  ensure
    positive: result >= 1
    known: n = 3 implies result = 1000
  end

function units(n: Integer): Integer
  require
    natural: n >= 0
  do
    result := 1 ^ n + 0 ^ n + (-1) ^ n
  ensure
    small: result >= 0 and result <= 3
  end

function negative(n: Integer): Integer
  do
    result := 2 ^ n
  end

function signs(n: Integer): Integer
  require
    natural: n >= 0 and n <= 5
  do
    result := (-1) ^ n
  ensure
    odd: n = 1 implies result = -1
    even: n = 2 implies result = 1
    zero_at_zero: n = 0 implies 0 ^ n = 1
    zero_after: n = 1 implies 0 ^ n = 0
  end

function one_past(n: Integer): Boolean
  require
    natural: n >= 0 and n <= 63
  do
    result := true
  ensure
    past: n = 63 implies 2 ^ n = Integer.MAX + 1
    negative_past: n = 63 implies (-2) ^ n = Integer.MIN
  end
" path)]
      (is (= #{:proved} (results (get found "two_fits"))) (kinds (get found "two_fits")))
      (is (= [[:power :proved] [:overflow :failed]] (kinds (get found "two_over"))))
      (is (= #{:proved} (results (get found "minus_two"))) (kinds (get found "minus_two")))
      (is (= [[:power :proved] [:overflow :failed]] (kinds (get found "minus_two_over"))))
      (is (= #{:proved} (results (get found "ten"))) (kinds (get found "ten")))
      (is (= #{:proved} (results (get found "units"))) (kinds (get found "units")))
      (is (= #{:proved} (results (get found "signs"))) (kinds (get found "signs")))
      (is (= #{:proved} (results (get found "one_past"))) (kinds (get found "one_past")))
      (testing "a negative exponent raises, and a run confirms it"
        (is (= :failed (:result (first (:obligations (get found "negative"))))))))))

(deftest a-power-in-a-contract-is-exact
  (with-z3 [path]
    (let [found (proofs "function doubles(n: Integer): Integer
  require
    small: n >= 0 and n <= 61
  do
    result := 2 ^ n
  ensure
    doubled: result * 2 = 2 ^ (n + 1)
    larger: result > n
    beyond: 2 ^ (n + 100) > 2 ^ (n + 99)
  end

function huge(n: Integer): Boolean
  require
    big: n >= 0 and n <= 999999
  do
    result := true
  ensure
    computed: 2 ^ n >= 1
  end

function too_huge(n: Integer): Boolean
  require
    big: n >= 0 and n <= 1000000
  do
    result := true
  ensure
    computed: 2 ^ n >= 1
  end
" path)]
      (is (= #{:proved} (results (get found "doubles"))) (kinds (get found "doubles")))
      (is (= #{:proved} (results (get found "huge"))) (kinds (get found "huge")))
      (testing "past a million bits a contract's power raises, and a run confirms it"
        (is (= :failed (:result (first (filter #(= :overflow (:kind %)) (:obligations (get found "too_huge"))))))
            (kinds (get found "too_huge")))))))

(deftest false-claims-fail
  (testing "what is known of a power holds at every exponent, 0 too: else a false claim is proved"
    (with-z3 [path]
      (let [found (proofs "function from_zero(n: Integer): Integer
  require
    natural: n >= 0 and n <= 5
  do
    result := 2 ^ n
  ensure
    wrong: n > 0
  end

function from_one(n: Integer): Integer
  require
    natural: n >= 0 and n <= 5
  do
    result := 2 ^ n
  ensure
    wrong: n > 1
  end

function to_the_end(n: Integer): Boolean
  require
    natural: n >= 0 and n <= 63
  do
    result := true
  ensure
    wrong: 2 ^ n > 0 and n < 63
  end

function any_from_zero(x, n: Integer): Integer
  require
    natural: n >= 0 and n <= 5 and x.abs <= 10
  do
    result := x ^ n
  ensure
    wrong: n > 0
  end
" path)]
        (doseq [n ["from_zero" "from_one" "to_the_end" "any_from_zero"]]
          (is (= :failed (:result (first (filter #(= :ensure (:kind %)) (:obligations (get found n))))))
              [n (kinds (get found n))]))))))

(deftest a-power-past-the-limit-in-a-contract-is-not-proved-to-fit
  (testing "of a base that is itself exact, or any Integer to an exponent past what every Integer allows"
    (with-z3 [path]
      (let [found (proofs "function squared(n: Integer): Boolean
  require
    big: n >= 0 and n <= 999999
  do
    result := true
  ensure
    computed: (2 ^ n) ^ 2 >= 1
  end

function any_base(x, n: Integer): Boolean
  require
    big: n >= 0 and n <= 20000
  do
    result := true
  ensure
    computed: x ^ n = x ^ n
  end
" path)
            limit (fn [n] (filter #(and (= :overflow (:kind %)) (:limit? %)) (:obligations (get found n))))]
        (is (seq (limit "squared")) (kinds (get found "squared")))
        ;; `2 ^ n` fits; its square may not
        (is (some #(not= :proved (:result %)) (limit "squared")) (kinds (get found "squared")))
        (is (seq (limit "any_base")) (kinds (get found "any_base")))
        ;; the first; the second is known from it
        (is (not= :proved (:result (first (limit "any_base")))) (kinds (get found "any_base")))))))

(deftest a-written-out-exponent-is-a-product
  (with-z3 [path]
    (let [found (proofs "function square(x: Integer): Integer
  require
    small: x.abs <= 3037000499
  do
    result := x ^ 2
  ensure
    not_negative: result >= 0
    product: result = x * x
  end

function square_over(x: Integer): Integer
  require
    small: x.abs <= 3037000500
  do
    result := x ^ 2
  end

function cube(x: Integer): Integer
  require
    small: x.abs <= 1000
  do
    result := x ^ 3
  ensure
    product: result = x * x * x
  end

function bounded(x: Integer): Boolean
  do
    result := true
  ensure
    exact: x ^ 2 >= 0
  end
" path)]
      (is (= #{:proved} (results (get found "square"))) (kinds (get found "square")))
      (is (= [[:power :proved] [:overflow :failed]] (kinds (get found "square_over"))))
      (testing "a product of three is what it is, though whether it fits is nonlinear"
        (is (= :proved (:result (first (filter #(= :ensure (:kind %)) (:obligations (get found "cube"))))))
            (kinds (get found "cube"))))
      (testing "in a contract, an Integer's square needs no limit"
        (is (= #{:proved} (results (get found "bounded"))) (kinds (get found "bounded")))))))

(deftest any-power-is-unfolded
  (with-z3 [path]
    (let [found (proofs "function small(x, n: Integer): Integer
  require
    small: n >= 0 and n <= 3 and x.abs <= 1000
  do
    result := x ^ n
  ensure
    one: n = 0 implies result = 1
  end

function unfolded(x, n: Integer): Integer
  require
    small: n >= 0 and n <= 3 and x.abs <= 1000
  do
    result := x ^ n
  ensure
    two: n = 2 implies result = x * x
    three: n = 3 implies result = x * x * x
  end

function any(a, b: Integer): Integer
  do
    result := a ^ b
  end
" path)]
      (is (= #{:proved} (results (get found "small"))) (kinds (get found "small")))
      (is (= #{:proved} (results (get found "unfolded"))) (kinds (get found "unfolded")))
      (testing "with nothing known, the exponent may be negative, and the power too large"
        (is (= [:failed :failed] (mapv :result (:obligations (get found "any"))))
            (mapv #(#'v/obligation-reason %) (:obligations (get found "any"))))))))

(deftest a-fibonacci-is-proved-and-used-as-a-definition
  (with-z3 [path]
    (let [found (proofs "function fib(n: Integer): Integer
  require
    natural: n >= 0 and n <= 63
  variant
    n
  do
    if n < 2 then
      result := n
    else
      result := fib(n - 2) + fib(n - 1)
    end
  ensure
    bounded: 0 <= result and result <= 2 ^ n
  end

function fib_loop(n: Integer): Integer
  require
    natural: n >= 0 and n <= 61
  do
    let a := 0
    let b := 1
    from
      let i := 0
    invariant
      counted: 0 <= i and i <= n
      pair: a = fib(i) and b = fib(i + 1)
    variant
      n - i
    until
      i = n
    do
      let next := a + b
      a := b
      b := next
      i := i + 1
    end
    result := a
  ensure
    same: result = fib(n)
  end
" path)]
      (is (= #{:proved} (results (get found "fib"))) (kinds (get found "fib")))
      (is (= #{:proved} (results (get found "fib_loop"))) (kinds (get found "fib_loop")))
      (is (contains? (set (:defs-used (get found "fib_loop"))) "fib")))))

;; Random claims about powers of a literal base, each checked against the
;; powers themselves for every exponent allowed. `^` binds as `*` does, and
;; groups to the left, so `2 * 2 ^ n` is `4 ^ n`: a power is parenthesized.

(def ^:private bases [2 3 -2 -3 10])

(defn- random-term
  "[text value-fn]: a term over n and m, whose value-fn gives its value."
  [^java.util.Random rnd b]
  (case (.nextInt rnd 6)
    0 [(str "(" b ") ^ n") (fn [n _] (.pow (biginteger b) (int n)))]
    1 [(str "(" b ") ^ m") (fn [_ m] (.pow (biginteger b) (int m)))]
    2 [(str "(" b ") ^ (n + 1)") (fn [n _] (.pow (biginteger b) (int (inc n))))]
    3 [(str b " * ((" b ") ^ n)") (fn [n _] (.multiply (biginteger b) (.pow (biginteger b) (int n))))]
    4 ["n" (fn [n _] (biginteger n))]
    5 (let [c (- (.nextInt rnd 2000) 1000)] [(str c) (fn [_ _] (biginteger c))])))

(defn- pow [b e] (.pow (biginteger b) (int e)))

(defn- template
  "[left right op], a claim often true of powers of B."
  [^java.util.Random rnd b]
  (case (.nextInt rnd 7)
    0 [[(str "(" b ") ^ (n + 1)") (fn [n _] (pow b (inc n)))]
       [(str b " * ((" b ") ^ n)") (fn [n _] (.multiply (biginteger b) (pow b n)))] "="]
    1 [[(str "(" b ") ^ n") (fn [n _] (pow b n))] [(str "(" b ") ^ m") (fn [_ m] (pow b m))] "<="]
    2 [[(str "(" b ") ^ n") (fn [n _] (pow b n))] ["n" (fn [n _] (biginteger n))] ">"]
    3 [[(str "(" b ") ^ n") (fn [n _] (pow b n))] ["1" (fn [_ _] (biginteger 1))] ">="]
    4 [[(str "(" b ") ^ n") (fn [n _] (pow b n))] ["0" (fn [_ _] (biginteger 0))] "/="]
    5 [[(str "(" b ") ^ (n + 1)") (fn [n _] (pow b (inc n)))] [(str "(" b ") ^ n") (fn [n _] (pow b n))] ">"]
    6 [[(str "(" b ") ^ (m + 2)") (fn [_ m] (pow b (+ m 2)))]
       [(str "(" b ") * (" b ") * ((" b ") ^ m)") (fn [_ m] (.multiply (biginteger (* b b)) (pow b m)))] "="]))

(defn- random-routine
  [^java.util.Random rnd i]
  (let [b (nth bases (.nextInt rnd (count bases)))
        hi-n (.nextInt rnd 70)
        hi-m (.nextInt rnd 70)
        ordered? (.nextBoolean rnd)
        [[lt lv] [rt rv] op] (if (.nextBoolean rnd)
                               (template rnd b)
                               [(random-term rnd b) (random-term rnd b)
                                (nth ["<" "<=" "=" ">=" ">" "/="] (.nextInt rnd 6))])
        holds (fn [n m]
                (let [c (compare (lv n m) (rv n m))]
                  (case op "<" (neg? c) "<=" (<= c 0) "=" (zero? c)
                        ">=" (>= c 0) ">" (pos? c) "/=" (not (zero? c)))))]
    {:name (str "claim" i)
     :base b :hi-n hi-n
     :pairs (for [n (range (inc hi-n)) m (range (inc hi-m))
                  :when (or (not ordered?) (<= n m))]
              [n m])
     :holds holds
     :text (str "function claim" i "(n, m: Integer): Integer
  require
    ranges: 0 <= n and n <= " hi-n " and 0 <= m and m <= " hi-m (when ordered? " and n <= m") "
  do
    result := (" b ") ^ n
  ensure
    claim: " lt " " op " " rt "
  end
")}))

(deftest claims-proved-hold-of-the-powers
  (with-z3 [path]
    (let [rnd (java.util.Random. 20261223)
          routines (mapv #(random-routine rnd %) (range 60))
          found (proofs (str/join "\n" (map :text routines)) path)
          tally (atom {})]
      (doseq [{:keys [name base hi-n pairs holds]} routines
              :let [os (:obligations (get found name))
                    _ hi-n
                    claim (first (filter #(= :ensure (:kind %)) os))
                    fits (first (filter #(and (= :overflow (:kind %)) (not (:limit? %))) os))
                    limit (#'nex.prove/int64-power-limit base)
                    ;; the greatest n allowed: n <= m may bound it more
                    top (apply max (map first pairs))
                    all-hold? (every? (fn [[n m]] (holds n m)) pairs)]]
        (swap! tally update [(:result fits) (:result claim)] (fnil inc 0))
        (testing (str name ": the body's power fits exactly when every exponent allowed fits")
          (is (= (if (<= top limit) :proved :failed) (:result fits)) (kinds (get found name))))
        (testing (str name ": a claim proved holds for every exponent allowed, one failed does not")
          ;; where the body's power raises, the claim is never read
          (when (<= top limit)
            (case (:result claim)
              :proved (is all-hold? name)
              :failed (is (not all-hold?) name)
              nil))))
      (println "powers: [fits claim] ->" (into (sorted-map-by #(compare (str %1) (str %2))) @tally))
      (testing "most claims are decided"
        (is (< (get @tally [:proved :unknown] 0) 8) @tally)))))
