(ns nex.exact-contracts-test
  "Exact Integer arithmetic in contracts (docs/proposals/unbounded-contracts.md,
   step 1). In a `require`, `ensure`, `invariant`, `variant` or `assert`, and
   in a `fn` written in one, Integer arithmetic does not overflow; wherever a
   value is used as an Integer (an argument, a feature's target, a literal's
   element) it must fit again.

   1. The runtime's exact functions against BigInteger arithmetic.
   2. nex.exact marks the clauses' nodes, and nothing else.
   3. Examples on both backends: each kind of clause, `old`, `when`, `abs`,
      `min`, `max`, `^`, Real operands, sized types, a `fn`, where a value
      must fit, and --skip-contracts.
   4. Random clauses on both backends give what a model of exact arithmetic
      says.
   5. A refinement type's predicate stays 64-bit.
   6. The type checker's compile-time checks do not call a call impossible
      for an overflow that a contract no longer has.
   7. nex verify: arithmetic whose value stays in the contract has no
      overflow obligation, and gives no fact that it fits; a value used as
      an Integer still must fit. Marking keeps nodes by identity, which the
      type checker's findings are looked up by.
   8. Step 2: the range evaluator's ranges past 64 bits, checked against
      the exact values; the constant check; a call's precondition asked of
      Z3; `can_add`, `can_subtract` and `can_multiply` followed; what the
      report says of a power and a division in a contract."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.walk :as walk]
            [nex.confirm :as confirm]
            [nex.eval :as e]
            [nex.exact :as exact]
            [nex.parser :as p]
            [nex.ranges :as ranges]
            [nex.static-contracts :as sc]
            [nex.types.runtime :as rt]
            [nex.verify :as v]
            [nex.z3 :as z3]))

(defn- run [code opts]
  (let [f (java.io.File/createTempFile "exact_contracts" ".nex")]
    (try
      (spit f code)
      (str/split-lines (str/trim-newline (with-out-str (e/eval-file (.getPath f) opts))))
      (finally (.delete f)))))

(defn- both
  "Printed output of CODE (with OPTS), asserted identical on both backends."
  ([code] (both code {}))
  ([code opts]
   (let [compiled (run code opts)]
     (is (= (run code (assoc opts :interpret? true)) compiled)
         "compiled and interpreted output must agree")
     compiled)))

(def MAX Long/MAX_VALUE)
(def MIN Long/MIN_VALUE)

;; ---------------------------------------------------------------------------
;; 1. The runtime

(def ^:private samples
  (let [r (java.util.Random. 7)]
    (vec (concat [0 1 -1 2 -2 3 MAX MIN (dec MAX) (inc MIN) 4294967296 -4294967296
                  3037000499 3037000500 -3037000500]
                 (repeatedly 30 #(.nextLong r))
                 (repeatedly 10 #(- (.nextInt r 2001) 1000))))))

(defn- model [op a b]
  (let [a (biginteger a) b (biginteger b)]
    (case op
      "+" (.add a b) "-" (.subtract a b) "*" (.multiply a b)
      "/" (if (zero? (.signum b)) ::raises (.divide a b))
      "%" (if (zero? (.signum b)) ::raises (.remainder a b)))))

(defn- outcome [f]
  (try (biginteger (f)) (catch clojure.lang.ExceptionInfo _ ::raises)))

(deftest exact-arithmetic-is-biginteger-arithmetic
  (doseq [op ["+" "-" "*" "/" "%"] a samples b samples]
    (let [v (outcome #(rt/exact-arithmetic op a b))]
      (is (= (model op a b) v) (str a " " op " " b))))
  (testing "a value is a Long whenever it fits in one"
    (doseq [op ["+" "-" "*"] a samples b samples]
      (let [v (rt/exact-arithmetic op a b)]
        (is (= (<= MIN (biginteger v) MAX) (instance? Long v))))))
  (testing "a result goes on as an operand"
    (let [big (rt/exact-arithmetic "+" MAX MAX)]
      (is (= MAX (rt/exact-arithmetic "/" big 2)))
      (is (= (biginteger -1) (biginteger (rt/exact-arithmetic "-" (rt/exact-arithmetic "-" big MAX) (biginteger (inc' MAX))))))))
  (testing "negation, abs, min, max"
    (doseq [a samples]
      (is (= (.negate (biginteger a)) (biginteger (rt/exact-negate a))))
      (is (= (.abs (biginteger a)) (biginteger (rt/exact-abs a))))
      (doseq [b samples]
        (is (= (.min (biginteger a) (biginteger b)) (biginteger (rt/exact-min a b))))
        (is (= (.max (biginteger a) (biginteger b)) (biginteger (rt/exact-max a b)))))))
  (testing "comparisons, exactly and with a Real"
    (let [big (rt/exact-arithmetic "+" MAX 1)]
      (is (rt/exact-compare ">" big MAX))
      (is (rt/exact-compare "/=" big MAX))
      (is (rt/exact-compare "=" (rt/exact-arithmetic "-" big 1) MAX))
      (is (rt/exact-compare ">" big 1.5))
      (is (not (rt/exact-compare "<" big ##NaN)))
      (is (rt/exact-compare "/=" big ##NaN))))
  (testing "narrowing"
    (is (= MAX (rt/exact-narrow (rt/exact-arithmetic "-" (rt/exact-arithmetic "+" MAX 1) 1))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not fit"
                          (rt/exact-narrow (rt/exact-arithmetic "+" MAX 1))))
    (is (= "Arithmetic_Overflow"
           (:builtin-kind (ex-data (try (rt/exact-narrow (rt/exact-arithmetic "*" MIN 2))
                                        (catch clojure.lang.ExceptionInfo x x))))))))

(deftest power
  (is (= (.pow (biginteger 2) 64) (biginteger (rt/exact-arithmetic "^" 2 64))))
  (is (= 1 (rt/exact-arithmetic "^" 0 0)))
  (is (= -1 (rt/exact-arithmetic "^" -1 MAX)))
  (is (= 1 (rt/exact-arithmetic "^" -1 (dec MAX)) (rt/exact-arithmetic "^" 1 MAX)))
  (is (= 0 (rt/exact-arithmetic "^" 0 MAX)))
  (testing "up to a million bits, and no further"
    (is (= 1000000 (.bitLength ^BigInteger (rt/exact-arithmetic "^" 2 999999))))
    (is (= 1000000 (.bitLength (.abs ^BigInteger (rt/exact-arithmetic "^" -2 999999)))))
    ;; -(2 ^ 1000000), whose two's complement takes a bit less
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"more than 1000000 bits"
                          (rt/exact-arithmetic "^" (rt/exact-negate (rt/exact-arithmetic "^" 2 64)) 15625)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"more than 1000000 bits"
                          (rt/exact-arithmetic "^" 2 1000000)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"more than 1000000 bits"
                          (rt/exact-arithmetic "^" 3 630930)))
    (is (= 999999 (.bitLength ^BigInteger (rt/exact-arithmetic "^" 3 630929))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"more than 1000000 bits"
                          (rt/exact-arithmetic "^" 3 MAX))))
  (testing "a negative exponent raises, as it always has"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"non-negative exponent"
                          (rt/exact-arithmetic "^" 2 -1)))))

;; ---------------------------------------------------------------------------
;; 2. Marking

(defn- marked-lines
  "[type operator-or-method line] of each marked node in CODE's program."
  [code]
  (let [acc (atom [])]
    (walk/postwalk (fn [x]
                     (when (exact/marked? x)
                       (swap! acc conj [(:type x) (or (:operator x) (:method x)) (:dbg/line x)]))
                     x)
                   (p/ast code))
    (set @acc)))

(deftest only-the-clauses-are-marked
  (let [code "class C
  feature
    x: Integer
    f(n: Integer): Integer
      require
        r: n + 1 > 0
      do
        from
          let i := 0
        invariant
          li: i * 2 >= 0
        variant
          n - i
        until
          i + 1 > n
        do
          i := i + 1
        end
        assert a: x.abs >= 0
        result := n * 3
      ensure
        e: result = old (n - 1) + 1
      end
  create
    make
      do
        x := 1 + 1
      end
invariant
  ci: -x <= 0
end"
        lines (marked-lines code)]
    (is (= #{[:binary "+" 6] [:binary ">" 6]
             [:binary "*" 11] [:binary ">=" 11]
             [:binary "-" 12]
             [:call "abs" 19] [:binary ">=" 19]
             [:binary "=" 22] [:old nil 22] [:binary "-" 22] [:binary "+" 22]
             [:unary "-" 30] [:binary "<=" 30]}
           lines))
    (testing "not `until`, a body, or a constructor's"
      (is (not-any? #(#{15 17 20 27} (nth % 2)) lines))))
  (testing "a `fn` in a clause, its body included, and a routine's variant"
    (is (= #{[:binary "*" 3] [:binary ">" 3] [:binary "-" 4]}
           (marked-lines "function f(xs: Array[Integer], n: Integer): Boolean
  require
    all: xs.all(fn (y: Integer): Boolean do result := y * 2 > y end)
  variant
    n - 1
  do
    result := true
  end"))))
  (testing "marking again changes nothing"
    (let [ast (p/ast "function f(n: Integer): Integer require ok: n + 1 > n do result := n end")]
      (is (= ast (exact/mark-program ast))))))

;; ---------------------------------------------------------------------------
;; 3. Examples

(deftest each-kind-of-clause
  (is (= ["3" "\"add: Precondition violation: fits\"" "true" "\"ok\""]
         (both "function add(a, b: Integer): Integer
  require
    fits: Integer.MIN <= a + b and a + b <= Integer.MAX
  do
    result := a + b
  ensure
    sum: result = a + b
    wide: result * 2 = a * 2 + b * 2
  end

function count_down(n: Integer): Integer
  require
    ok: n >= 0
  do
    from
      let i := n
    invariant
      inv: i * 3 >= 0 and i + Integer.MAX >= Integer.MAX
    variant
      i + Integer.MAX - Integer.MAX
    until
      i = 0
    do
      i := i - 1
    end
    result := 0
  end

class Big
  feature
    n: Integer
  create
    make(v: Integer)
      do
        n := v
      end
invariant
  doubled: n * 2 > n or n <= 0
end

function biggest(): Integer
  do
    result := Integer.MAX
  end

print(add(1, 2))
do
  -- not with constants: the type checker would reject the call
  print(add(biggest(), 1))
rescue
  print(\"add: \" + exception.to_string)
end
let b := create Big.make(Integer.MAX)
print(count_down(5) = 0)
assert big: Integer.MAX + 1 > Integer.MAX and -Integer.MIN = Integer.MAX + 1
assert div: Integer.MIN / -1 = Integer.MAX + 1 and Integer.MIN % -1 = 0
print(\"ok\")"))))

(deftest old-values
  (is (= ["9223372036854775805" "6" "\"narrowed: Integer overflow: 9223372036854775812 does not fit in an Integer\""]
         (both "class Counter
  feature
    n: Integer
    bump(k: Integer)
      do
        n := n + k
      ensure
        grew: n = old (n + k + Integer.MAX) - Integer.MAX
        same: old n + k = n
      end
  create
    make(v: Integer)
      do
        n := v
      end
end

function keep(k: Integer): Integer
  do
    result := k
  ensure
    wide: result.max(old (k + Integer.MAX)) > 0
    narrowed: id(old (k + Integer.MAX)) > 0
  end

function id(x: Integer): Integer
  do
    result := x
  end

let c := create Counter.make(Integer.MAX - 5)
c.bump(3)
print(c.n)
let d := create Counter.make(5)
d.bump(1)
print(d.n)
do
  print(keep(5))
rescue
  print(\"narrowed: \" + exception.to_string)
end"))))

(deftest operations
  (is (= (repeat 6 "true")
         (both "function byte_case(b: Byte, s: Integer16, x: Integer): Boolean
  require
    bytes: -b <= 0 and (-s).abs = s.abs and b + x > x - 1000
  do
    result := true
  end

function real_case(x: Integer, r: Real): Boolean
  require
    reals: (x + x) * r > 0.0 and (x * x) / 1 > 0
  do
    result := true
  end

function names(x, y: Integer): Boolean
  require
    mm: x.max(y) + 1 > x and (x + 1).min(y + 1) - 1 <= x and x.abs + 0 >= 0 and (x * 2).abs > 0
  do
    result := true
  end

function power(x: Integer): Boolean
  require
    big: x ^ 70 > 0 and 2 ^ 64 = Integer.MAX + Integer.MAX + 2
  do
    result := true
  end

function chosen(x: Integer, up: Boolean): Boolean
  require
    w: (when up then x + 1 else x - 1 end) /= x
  do
    result := true
  end

print(byte_case(5.to_byte, 7i16, Integer.MIN + 1000))
print(real_case(Integer.MAX, 1.5))
print(names(Integer.MAX, Integer.MAX))
print(names(Integer.MIN + 1, 0))
print(power(3))
print(chosen(Integer.MAX, true) and chosen(Integer.MIN, false))"))))

(deftest sized-operands
  (testing "a Byte, Integer16 or Integer32 operand gives an Integer, exactly"
    (is (= ["true" "true" "true" "true"]
           (both "function f(b: Byte, s: Integer16, w: Integer32, x: Integer): Boolean
  require
    sums: b + x > x and s + x > x and w + x > x and x + b - b = x
  do
    result := true
  end

print(f(5.to_byte, 7i16, 9i32, Integer.MAX))
print(f(255.to_byte, 32767i16, 2147483647i32, Integer.MAX - 1))
print(f(1.to_byte, 1i16, 1i32, Integer.MAX - 1000))
assert w: 2147483647i32 + Integer.MAX > Integer.MAX
print(true)")))))

(deftest errors-are-kept
  (is (= ["\"pow: Integer power too large: 2 ^ 1000001 has more than 1000000 bits\""
          "\"negative: Integral exponentiation requires a non-negative exponent\""
          "\"zero: Division by zero\""]
         (both "do
  assert t: 2 ^ 1000001 > 0
rescue
  print(\"pow: \" + exception.to_string)
end
do
  assert n: 2 ^ -1 > 0
rescue
  print(\"negative: \" + exception.to_string)
end
do
  assert z: (Integer.MAX + 1) / 0 > 0
rescue
  print(\"zero: \" + exception.to_string)
end"))))

(deftest functions-written-in-a-clause
  (testing "exact where it is called, in the clause or in a routine it is passed to"
    (is (= ["true" "true" "\"room: Precondition violation: room\""]
           (both "function apply(f: Function(v: Integer): Boolean, v: Integer): Boolean
  do
    result := f(v)
  end

function use_fn(x: Integer): Boolean
  require
    via: apply(fn (y: Integer): Boolean do result := y * 2 > y end, x)
  do
    result := true
  end

function all_below(xs: Array[Integer], k, limit: Integer): Boolean
  require
    room: xs.all(fn (x: Integer): Boolean do result := x + k <= limit end)
  do
    result := true
  end

print(use_fn(Integer.MAX))
print(all_below([1, Integer.MAX], 0, Integer.MAX))
do
  print(all_below([1, Integer.MAX], 1, Integer.MAX))
rescue
  print(\"room: \" + exception.to_string)
end"))))
  (testing "an assignment in one narrows"
    (is (= ["\"Arithmetic overflow\""]
           (both "function f(x: Integer): Boolean
  require
    ok: [x].all(fn (y: Integer): Boolean
      do
        let z: Integer := y + 1
        result := z > y
      end)
  do
    result := true
  end

do
  print(f(Integer.MAX))
rescue
  print(exception.to_string)
end")))))

(deftest a-value-used-as-an-integer-must-fit
  ;; An operation whose operands are plain Integers, used as one, computes
  ;; as code does (\"target\"); one computed from an exact value is
  ;; narrowed (\"target2\").
  (is (= ["true" "\"argument: Arithmetic overflow\"" "true" "\"literal: Arithmetic overflow\""
          "\"target: Arithmetic overflow\"" "\"target2: Integer overflow: 9223372036854775808 does not fit in an Integer\"" "\"done\""]
         (both "function id(x: Integer): Integer
  do
    result := x
  end

function narrow_arg(x: Integer): Boolean
  require
    arg: id(x + 1 - 1) = x
  do
    result := true
  end

function narrow_fail(x: Integer): Boolean
  require
    arg: id(x + 1) > x
  do
    result := true
  end

print(narrow_arg(Integer.MAX))
do
  print(narrow_fail(Integer.MAX))
rescue
  print(\"argument: \" + exception.to_string)
end
assert m: [Integer.MAX + 1 - 1].length = 1
print(true)
do
  assert m2: [Integer.MAX + 1].length = 1
rescue
  print(\"literal: \" + exception.to_string)
end
do
  assert t: (Integer.MAX + 1).to_string.length > 0
rescue
  print(\"target: \" + exception.to_string)
end
do
  assert t2: (Integer.MAX + 1 - 0).to_string.length > 0
rescue
  print(\"target2: \" + exception.to_string)
end
assert rng: across Integer.MAX - 2 |..| Integer.MAX + 1 - 1 as i all i + 1 > i end
print(\"done\")"))))

(deftest skip-contracts
  (testing "no clause is checked, and `assert` still is"
    (is (= ["9223372036854775807" "true"]
           (both "function f(x: Integer): Integer
  require
    never: id(x + 1) > 0
  do
    result := x
  ensure
    never2: id(result + 1) > 0
  end

function id(x: Integer): Integer
  do
    result := x
  end

print(f(Integer.MAX))
assert a: Integer.MAX + 1 > 0
print(true)" {:skip-contracts? true})))))

(deftest code-is-unchanged
  (testing "outside a clause, arithmetic still raises on overflow"
    (is (= ["\"Arithmetic overflow\"" "\"Arithmetic overflow\""]
           (both "function f(x: Integer): Integer
  require
    ok: x + 1 > x
  do
    result := x + 1
  end

do
  print(f(Integer.MAX))
rescue
  print(exception.to_string)
end
do
  print(Integer.MAX + 1 > 0)
rescue
  print(exception.to_string)
end")))))

;; ---------------------------------------------------------------------------
;; 4. Random clauses

(def ^:private extremes
  [0 1 -1 2 -3 7 MAX MIN (dec MAX) (inc MIN) 3037000499 -3037000500 4611686018427387904])

(defn- gen-expr
  "[source model] of a random Integer expression over a, b and c, whose
   model is a function of {a b c} to a BigInteger or ::raises."
  [^java.util.Random r depth]
  (let [leaf (fn []
               (case (.nextInt r 3)
                 0 (let [v (nth ["a" "b" "c"] (.nextInt r 3))]
                     [v (fn [env] (biginteger (get env v)))])
                 1 (let [v (nth extremes (.nextInt r (count extremes)))]
                     [(cond (= v MIN) "Integer.MIN" (= v MAX) "Integer.MAX" (neg? v) (str "(" v ")") :else (str v))
                      (constantly (biginteger v))])
                 2 (let [v (- (.nextInt r 21) 10)]
                     [(if (neg? v) (str "(" v ")") (str v)) (constantly (biginteger v))])))
        sub #(gen-expr r (dec depth))
        lift (fn [f & ms] (fn [env] (let [vs (map #(% env) ms)]
                                      (if (some #{::raises} vs) ::raises (apply f vs)))))]
    (if (zero? depth)
      (leaf)
      (case (.nextInt r 9)
        (0 1) (let [[ls lm] (sub) [rs rm] (sub)
                    op (nth ["+" "-" "*"] (.nextInt r 3))]
                [(str "(" ls " " op " " rs ")")
                 (lift #(case op "+" (.add ^BigInteger %1 %2) "-" (.subtract ^BigInteger %1 %2)
                              "*" (.multiply ^BigInteger %1 %2)) lm rm)])
        2 (let [[ls lm] (sub) [rs rm] (sub) op (nth ["/" "%"] (.nextInt r 2))]
            [(str "(" ls " " op " " rs ")")
             (lift #(cond (zero? (.signum ^BigInteger %2)) ::raises
                          (= op "/") (.divide ^BigInteger %1 %2)
                          :else (.remainder ^BigInteger %1 %2)) lm rm)])
        3 (let [[s m] (sub)] [(str "(- " s ")") (lift #(.negate ^BigInteger %) m)])
        4 (let [[s m] (sub)] [(str s ".abs") (lift #(.abs ^BigInteger %) m)])
        5 (let [[ls lm] (sub) [rs rm] (sub) f (nth ["min" "max"] (.nextInt r 2))]
            [(str ls "." f "(" rs ")")
             (lift #(if (= f "min") (.min ^BigInteger %1 %2) (.max ^BigInteger %1 %2)) lm rm)])
        6 (let [[ls lm] (sub) [rs rm] (sub) [ts tm] (sub)]
            [(str "(when " ts " > 0 then " ls " else " rs " end)")
             (fn [env] (let [t (tm env)]
                         (cond (= ::raises t) ::raises
                               (pos? (.signum ^BigInteger t)) (lm env)
                               :else (rm env))))])
        ;; an argument must fit in an Integer
        7 (let [[s m] (sub)]
            [(str "id(" s ")")
             (lift #(if (<= MIN % MAX) % ::raises) m)])
        8 (leaf)))))

(defn- case-program
  "[program expected-lines] for N random clauses, each a precondition run
   with extreme arguments."
  [seed n]
  (let [r (java.util.Random. seed)
        cases (for [i (range n)]
                (let [[ls lm] (gen-expr r 3)
                      [rs rm] (gen-expr r 2)
                      op (nth ["<" "<=" ">" ">=" "=" "/="] (.nextInt r 6))
                      env {"a" (nth extremes (.nextInt r (count extremes)))
                           "b" (nth extremes (.nextInt r (count extremes)))
                           "c" (- (.nextInt r 7) 3)}
                      l (lm env) rv (rm env)
                      expected (if (or (= ::raises l) (= ::raises rv))
                                 "raised"
                                 (let [c (compare l rv)
                                       holds (case op "<" (neg? c) "<=" (<= c 0) ">" (pos? c)
                                                   ">=" (>= c 0) "=" (zero? c) "/=" (not (zero? c)))]
                                   (if holds "held" "violated")))]
                  {:i i :clause (str ls " " op " " rs) :env env :expected expected}))
        lit #(cond (= % MIN) "Integer.MIN" (= % MAX) "Integer.MAX" :else (str %))]
    [(str "function id(x: Integer): Integer\n  do\n    result := x\n  end\n\n"
          (str/join
           (for [{:keys [i clause]} cases]
             (str "function t" i "(a, b, c: Integer): Boolean\n  require\n    p: " clause
                  "\n  do\n    result := true\n  end\n\n")))
          (str/join
           (for [{:keys [i env]} cases]
             ;; through id, so that the type checker does not see constants
             ;; and reject a call it can tell is broken
             (str "do\n  let r" i " := t" i "(id(" (lit (env "a")) "), id(" (lit (env "b")) "), id(" (lit (env "c")) "))\n"
                  "  print(\"held\")\nrescue\n"
                  "  print(when exception.to_string.contains(\"Precondition\") then \"violated\" else \"raised\" end)\nend\n"))))
     (mapv :expected cases)
     (mapv :clause cases)]))

(deftest random-clauses-follow-the-model
  (doseq [seed [1 2 3]]
    (let [[program expected clauses] (case-program seed 40)
          got (both program)]
      (is (= (count expected) (count got)))
      (doseq [[e g c] (map vector expected got clauses)]
        (is (= (str "\"" e "\"") g) c)))))

;; ---------------------------------------------------------------------------
;; 5. Refinement predicates

(deftest refinement-predicates-stay-64-bit
  (is (= ["\"Arithmetic overflow\""]
         (both "declare type Growing = Integer where n: n + 1 > n

function f(x: Growing): Integer
  do
    result := x
  end

do
  print(f(Integer.MAX))
rescue
  print(exception.to_string)
end"))))

;; ---------------------------------------------------------------------------
;; 6. Compile-time checks

(deftest compile-time-checks-allow-what-runs
  (testing "a range check that read an overflow as a raise no longer rejects the call"
    (is (= ["true"]
           (both "function p(x: Integer): Boolean
  require
    big: x ^ 70 > 0 and 2 ^ 64 = Integer.MAX + Integer.MAX + 2
  do
    result := true
  end

print(p(3))"))))
  (testing "a call that can never meet its precondition is still rejected"
    (is (thrown-with-msg? Exception #"can never meet its precondition"
                          (run "function p(x: Integer): Boolean
  require
    pos: x + 1 > 1
  do
    result := true
  end

print(p(0))" {})))))

;; ---------------------------------------------------------------------------
;; 7. nex verify

(def ^:private real-z3
  (delay (when-let [{:keys [path]} (z3/find-z3)]
           (when (z3/version path) path))))

(defn- verify
  "{routine name {obligation's source text [kind result]}} for CODE."
  [code]
  (let [f (java.io.File/createTempFile "exact_verify" ".nex")]
    (try
      (spit f code)
      (let [prep (e/prepare-file (.getPath f) {:call-sites? true})
            runner (confirm/runner prep (:routines prep))]
        (into {}
              (for [{:keys [routine obligations]} (v/prove-routines (:routines prep) @real-z3 runner)]
                [(:name routine)
                 (mapv (fn [o] [(:kind o) (:result o)]) obligations)])))
      (finally (.delete f)))))

(deftest nex-verify-follows-the-rule
  (if-not @real-z3
    (println "Z3 was not found: skipping a test that needs it")
    (let [found (verify "function r(n: Integer): Integer
  require
    pre: not (n.min(-n) >= 1)
  do
    result := n.abs
  end

function add(a, b: Integer): Integer
  require
    fits: Integer.MIN <= a + b and a + b <= Integer.MAX
  do
    result := a + b
  ensure
    sum: result = a + b
  end

function quotient(a, b: Integer): Integer
  require
    a_not_negative: a >= 0
    b_positive: b > 0
  do
    from
      let r := a
    invariant
      split: a = result * b + r
      r_not_negative: r >= 0
    variant
      r
    until
      r < b
    do
      r := r - b
      result := result + 1
    end
  ensure
    quotient_exact: result * b <= a and a < (result + 1) * b
  end

function keep(n: Integer): Integer
  do
    result := n
  ensure
    narrowed: id(old (n + Integer.MAX)) /= 0 or true
  end

function id(x: Integer): Integer
  do
    result := x
  end
")]
      (testing "a precondition's `-n` no longer rules out Integer.MIN"
        (is (= [[:overflow :failed]] (get found "r"))))
      (testing "a precondition that the sum fits proves the body's sum"
        ;; one overflow obligation, the body's: the clauses' sums are none
        (is (= [[:overflow :proved] [:ensure :proved]] (get found "add"))))
      (testing "a postcondition's `(result + 1) * b` is no obligation"
        (is (every? #(= :proved (second %)) (get found "quotient"))))
      (testing "an exact value used as an argument must fit"
        (is (= [[:overflow :failed]] (filterv #(= :overflow (first %)) (get found "keep"))))))))

(deftest marking-keeps-nodes
  (let [ast (p/ast "function f(xs: Array[Integer], n: Integer): Boolean
  require
    all: xs.all(fn (y: Integer): Boolean do result := y * 2 > y end)
  do
    result := xs.all(fn (y: Integer): Boolean do result := y > 0 end)
  end")
        f (first (:functions ast))
        m (-> f :class-def :body first :members first)
        class-body #(-> % :class-def :body first :members first :body)]
    (testing "a `fn` shares its body with its class, in a body and in a clause"
      (let [in-body (-> m :body first :value :args first)
            in-clause (-> m :require first :condition :args first)]
        (is (identical? (:body in-body) (class-body in-body)))
        (is (identical? (:body in-clause) (class-body in-clause)))
        (is (exact/marked? (-> in-clause :body first :value)))
        (is (not (exact/marked? (-> in-body :body first :value))))))
    (testing "a program without clauses is kept whole"
      (let [plain (p/ast "function g(n: Integer): Integer
  do
    result := n + 1
  end")]
        (is (identical? plain (exact/mark-program plain)))))))

;; ---------------------------------------------------------------------------
;; 8. Step 2

(defn- clause-of
  "The (marked) condition of the precondition of a function written with
   SOURCE as its one clause."
  [source]
  (-> (p/ast (str "function f(a, b, c: Integer): Boolean\n  require\n    p: " source
                  "\n  do\n    result := true\n  end"))
      :functions first :class-def :body first :members first :require first :condition))

(defn- samples-in
  "Values of the Integer range from LO to HI: its ends, the extremes in it,
   and a few at random."
  [^java.util.Random r lo hi]
  (let [lo (biginteger lo) hi (biginteger hi)
        width (.add (.subtract hi lo) BigInteger/ONE)]
    (distinct
     (concat [lo hi]
             (filter #(and (<= lo %) (<= % hi)) (map biginteger extremes))
             (repeatedly 4 #(.add lo (.mod (BigInteger. 70 r) width)))))))

(defn- env-of [r]
  (into {} (for [v ["a" "b" "c"]]
             (let [x (nth extremes (.nextInt r (count extremes)))
                   y (nth extremes (.nextInt r (count extremes)))]
               [v [(min x y) (max x y)]]))))

(deftest ranges-hold-every-exact-value
  (let [r (java.util.Random. 7)
        checked (atom 0)]
    (dotimes [_ 1500]
      (let [[source model] (gen-expr r 3)
            bounds (env-of r)
            env (into {} (for [[v [lo hi]] bounds] [v (ranges/int-range lo hi)]))
            node (:left (clause-of (str source " = 0")))
            {:keys [value raises?]} (ranges/evaluate env node)
            states (for [a (apply samples-in r (bounds "a"))
                         b (apply samples-in r (bounds "b"))
                         c (apply samples-in r (bounds "c"))]
                     {"a" a "b" b "c" c})]
        (doseq [st (take 60 states)
                :let [m (model st)]]
          (swap! checked inc)
          (cond
            (= ::raises m) (is raises? (str source " raises for " st ", which the range must say"))
            (= :none value) (is false (str source " gives " m " for " st ", but its range has none"))
            (map? value) (is (and (<= (:lo value) m) (<= m (:hi value))
                                  (not (contains? (:excluded value) m)))
                             (str source " gives " m " for " st ", outside " (select-keys value [:lo :hi :excluded])))
            :else nil))))
    (is (< 50000 @checked))))

(deftest ranges-answer-past-64-bits
  (let [env {"a" (ranges/int-range (dec MAX) MAX)
             "b" (ranges/int-range 5 6)
             "c" (ranges/int-range -1 1)}
        answer #(ranges/answer env (clause-of %))]
    (testing "a sum past the Integer range is a value, which comparisons see"
      (is (= :false (answer "a + b <= Integer.MAX")))
      (is (= :true (answer "a + b > Integer.MAX")))
      (is (= :true (answer "-(a + b) < Integer.MIN"))))
    (testing "a `when` keeps both branches whole"
      (is (= :unknown (answer "(when c > 0 then a + b else 0 end) > Integer.MAX")))
      (is (= :true (answer "(when c > 0 then a + b else Integer.MAX + 1 end) > Integer.MAX"))))
    (testing "a remainder is no larger than its dividend"
      (is (= :true (answer "(a + b) % (a * b) >= 0")))
      (is (= :false (answer "(a + b) % (a * b) > Integer.MAX + 6")))
      ;; it is a + 1, past the Integer range: the range must reach it
      (is (not= :false (answer "((a + b) * b) % (a + b + 1) > Integer.MAX"))))
      (is (= :unknown (answer "(a + b) % (a + b + c) = 0")))
    (testing "code still overflows: its sum raises"
      (is (:raises? (ranges/evaluate env (dissoc (:left (clause-of "a + b = 0")) :exact)))))))

(deftest constants-are-exact
  (testing "the evaluator computes a clause's arithmetic exactly"
    (let [ev #(sc/evaluate %2 (clause-of %1))]
      (is (true? (ev "a + b > Integer.MAX" {"a" MAX "b" 1})))
      (is (true? (ev "-a = Integer.MAX + 1" {"a" MIN})))
      (is (true? (ev "a / b = Integer.MAX + 1 and a % b = 0" {"a" MIN "b" -1})))
      (is (true? (ev "a * a - a * a + 1 = 1" {"a" MAX})))
      (is (nil? (ev "a / b = 0" {"a" 1 "b" 0})) "a zero divisor still raises")
      (is (false? (ev "(a = b) = c > 0" {"a" 1 "b" 2 "c" 3})) "Booleans are compared as before")))
  (testing "a precondition false only past 64 bits rejects the call"
    (is (thrown-with-msg? Exception #"can never meet its precondition `fits`"
                          (run "function add(a, b: Integer): Integer
  require
    fits: a + b <= Integer.MAX
  do
    result := a + b
  end

print(add(Integer.MAX, 1))" {})))
    (is (thrown-with-msg? Exception #"can never meet its precondition `small`"
                          (run "function q(a, b: Integer): Integer
  require
    nonzero: b /= 0
    small: a / b < 100
  do
    result := 1
  end

print(q(Integer.MIN, -1))" {}))))
  (testing "one that holds is accepted"
    (is (= ["9223372036854775806"]
           (both "function add(a, b: Integer): Integer
  require
    fits: a + b <= Integer.MAX and Integer.MIN <= a + b
  do
    result := a + b
  end

print(add(Integer.MAX, -1))")))))

(defn- report
  "What `nex verify --all` prints for CODE."
  [code]
  (let [f (java.io.File/createTempFile "exact_report" ".nex")]
    (try
      (spit f code)
      (with-out-str (v/verify-file (.getPath f) {:all? true :display-path "t.nex"}))
      (finally (.delete f)))))

(deftest nex-verify-step-2
  (if-not @real-z3
    (println "Z3 was not found: skipping a test that needs it")
    (let [out (report "function grow(a, b: Integer): Integer
  require
    more: a + b > a
  do
    result := 1
  end

function add(a, b: Integer): Integer
  require
    fits: Integer.MIN <= a + b and a + b <= Integer.MAX
  do
    result := a + b
  end

function add2(a, b: Integer): Integer
  require
    fits: a.can_add(b)
  do
    result := a + b
  ensure
    sum: result = a + b
  end

function scaled(a, b: Integer): Integer
  require
    fits: a.can_multiply(b) and (a * b).can_subtract(1) and b.can_subtract(a)
  do
    result := a * b - 1
    result := b - a
  end

function power(n, k: Integer): Boolean
  require
    k_small: k >= 0 and k < 100
  do
    result := true
  ensure
    grows: n ^ k >= 0 or true
  end

function halves(a, b: Integer): Integer
  require
    nonzero: b /= 0
  do
    result := 1
  ensure
    half: a / b = a / b
  end

function caller(x, y: Integer): Integer
  do
    if y > 0 and y < 10 then
      result := grow(x, y)
    end
    if x.can_add(1) then
      result := add2(x, 1)
    end
    if x < 10 then
      result := add2(x, 9)
    end
    result := add(x, y)
  end
")
          lines (str/split-lines out)
          ;; the line that matches RE, with the one after it: a call's
          ;; result is on the next line
          line (fn [re] (some (fn [[l nxt]] (when (re-find re l) (str l "\n" nxt)))
                              (partition 2 1 (concat lines [""]))))]
      (testing "a precondition's sum need not fit where it is checked"
        (is (re-find #"proved by Z3" (str (line #"grow\(x, y\)")))))
      (testing "a call's can_add is known where an `if` checked it, and Z3 follows it"
        (is (re-find #"t.nex: 4 calls with preconditions\n  proved   3\n  failed   1\n" out))
        (is (not (re-find #"FAILED|unknown|depends" (str (line #"add2\(x, 1\)")))))
        (is (re-find #"proved by Z3" (str (line #"add2\(x, 9\)")))))
      (testing "a precondition false past 64 bits fails, for values Z3 finds"
        (is (re-find #"FAILED" (str (line #"add\(x, y\)")))))
      (testing "can_add, can_multiply and can_subtract prove the body"
        (is (re-find #"add2, line \d+\n(    line [^\n]*\n {14}proved by Z3\n){2}" out))
        (is (re-find #"scaled, line \d+\n(    line [^\n]*\n {14}proved by Z3\n){3}" out)))
      (testing "a power in a contract fits when it has at most a million bits"
        (is (line #"`n \^ k` has at most 1000000 bits"))
        (is (not (line #"`n \^ k` fits in an Integer"))))
      (testing "a division in a contract may be MIN / -1"
        (is (line #"`a / b` divides by a number other than 0$"))
        (is (not (line #"`a / b` divides .*MIN / -1")))))))

(deftest a-precondition-value-used-as-an-integer-must-fit
  (if-not @real-z3
    (println "Z3 was not found: skipping a test that needs it")
    (let [out (report "function shown(a, b: Integer): Integer
  require
    digits: (a + b).to_string.length > 0
  do
    result := 1
  end

function caller(x, y: Integer): Integer
  do
    if y > 0 and y < 10 then
      result := shown(x, y)
    end
    if x < 10 and x > -10 and y < 10 and y > -10 then
      result := shown(x, y)
    end
    if y > 0 and y < 10 then
      result := chosen(x, y)
    end
  end

function chosen(a, b: Integer): Integer
  require
    more: (when b > 0 then a + b else a + 1 end) > a
  do
    result := 1
  end
")]
      (testing "a `when` passes its branches' exact values on"
        (is (re-find #"line 17 .*\n *proved by Z3" out)))
      (testing "`(x + y).to_string` raises for a sum past the Integer range"
        (is (re-find #"t.nex: 3 calls with preconditions\n  proved   2\n  unknown  1\n" out))
        (is (re-find #"line 14 .*\n *proved by Z3" out))))))

(deftest each-can-feature-alone
  (if-not @real-z3
    (println "Z3 was not found: skipping a test that needs it")
    (let [found (verify "function times(a, b: Integer): Integer
  require
    fits: a.can_multiply(b)
  do
    result := a * b
  end

function less(a, b: Integer): Integer
  require
    fits: a.can_subtract(b)
  do
    result := a - b
  end

function more(a, b: Integer): Integer
  require
    fits: a.can_add(b)
  do
    result := a + b
  end

function wrong(a, b: Integer): Integer
  require
    fits: a.can_add(b)
  do
    result := a * b
  end
")]
      (doseq [r ["times" "less" "more"]]
        (is (= [[:overflow :proved]] (get found r)) r))
      (is (= [[:overflow :failed]] (get found "wrong")) "can_add says nothing of a product"))))
