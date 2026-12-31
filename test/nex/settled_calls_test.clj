(ns nex.settled-calls-test
  "Calls whose precondition `nex verify` cannot prove by itself, asked again
   where the proof of the routine they are in reaches them
   (nex.prove/ask-precondition!): by class invariants, class constants and
   what came before the call. And calls that may break, which must not be
   proved so."
  (:require [clojure.test :refer [deftest is testing]]
            [nex.eval :as e]
            [nex.verify :as v]
            [nex.z3 :as z3]))

(defn- with-file [code f]
  (let [file (java.io.File/createTempFile "nex-settled" ".nex")]
    (try (spit file code) (f (.getPath file)) (finally (.delete file)))))

(defn- verdicts
  "{[line label] result} of the clauses of the calls of CODE."
  [code opts]
  (with-file code
    (fn [path]
      (into {} (for [c (:calls (v/verify-data path opts)), x (:clauses c)]
                 [[(:line x) (:label x)] (:result x)])))))

(def ^:private balances "class Balances
create
  make(s, t, h: Integer)
  require
    s_ok: 0 <= s and s <= LARGEST
    t_ok: 0 <= t and t <= LARGEST
    h_ok: 0 <= h and h <= Balances.LARGEST
  do
    source := s
    target := t
    house := h
  ensure
    kept: source = s and target = t and house = h
  end
feature
  LARGEST = 1000000000000
  source: Integer
  target: Integer
  house: Integer

  settle(amount, fee: Integer): Balances
  require
    positive: amount > 0 and fee >= 0
    covered: amount <= source and fee <= source - amount
    target_has_room: amount <= LARGEST - target
    house_has_room: fee <= LARGEST - house
  do
    result := create Balances.make(source - amount - fee, target + amount, house + fee)
  ensure
    paid: result.source = source - amount - fee
  end

  bad(amount: Integer): Balances
  require
    positive: amount > 0
  do
    result := create Balances.make(source - amount, target, house)
  end
invariant
  source_ok: 0 <= source and source <= LARGEST
  target_ok: 0 <= target and target <= LARGEST
  house_ok: 0 <= house and house <= LARGEST
end

function swap(b: Balances): Balances
do
  result := create Balances.make(b.target, b.source, b.house)
end

let top: Balances := create Balances.make(1, 2, 3)
print(top.settle(1, 0).source)
")

(def ^:private traps "-- each call here may break its require: none may be proved
class C
create make() do k := 1 end
feature
  k: Integer
  inverse(n: Integer): Integer
  require
    not_zero: n /= 0
  do
    result := 100 / n
  end
  ask(n: Integer): Integer
  do
    result := inverse(n)
  end
  twice(n: Integer): Integer
  require
    fine: n > 5
  do
    result := inverse(n) + inverse(n - 7)
  end
  reset(n: Integer)
  do
    k := n
  end
  after_change(): Integer
  require
    k_ok: k > 0
  do
    reset(0)
    result := inverse(k)
  end
invariant
  small: k < 1000
end
function pure_inverse(n: Integer): Integer
require
  not_zero: n /= 0
do
  result := 100 / n
end
function use(n: Integer): Integer
do
  result := pure_inverse(n)
end
function in_loop(n: Integer): Integer
do
  from
    let i: Integer := 3
  until
    i = -3
  do
    result := result + pure_inverse(i)
    i := i - 1
  end
end
function guess(n: Integer): Integer
require
  n_ok: n > 0
do
  let f: Function(x: Integer): Integer := fn(x: Integer): Integer do result := pure_inverse(x) end
  result := f(n - 1)
end
")

(def ^:private more-traps "-- more calls none of which may be proved, but those marked ok
function inv(n: Integer): Integer
require
  not_zero: n /= 0
do
  result := 100 / n
end
function odd_clause(n: Integer): Integer
require
  big: 10 / n >= 0 or true
do
  result := n
end
function chain(a, b: Integer): Integer
do
  if a > 0 then
    result := inv(inv(a) + b)
  end
end
function uses_odd(n: Integer): Integer
do
  result := odd_clause(n)
end
function in_rescue(n: Integer): Integer
do
  let k: Integer := 1
  do
    k := k - 1
    result := inv(k + 1)
    raise \"x\"
  rescue
    if k > -3 then
      retry
    end
    result := inv(k + 3)
  end
end
lemma nonsense(n: Integer)
do
ensure
  wrong: n > 5
end
function by_lemma(n: Integer): Integer
do
  nonsense(n)
  result := inv(n)
end
function later(n: Integer): Integer
require
  a: n >= 0
do
  result := inv(n)
  result := result + inv(n)
end
function ok(n: Integer): Integer
require
  a: n >= 0
do
  let m: Integer := n
  from
  invariant
    pos: m >= 0
  variant
    m
  until
    m = 0
  do
    result := inv(m)
    m := m - 1
  end
  result := inv(m - 1)
end
class P
feature
  LIMIT = -5
  go(LIMIT: Integer): Integer
  require
    r: LIMIT > 0
  do
    result := LIMIT
  end
  low(n: Integer): Integer
  require
    r: n > LIMIT
  do
    result := n
  end
end
let p: P := create P
print(p.low(-4))
print(p.go(0 - 3))
print(p.low(-6))
")

(deftest a-constant-in-a-precondition-is-its-value
  (let [found (verdicts balances {:no-z3? true})]
    (is (= [:proved :proved :proved] (map #(get found [50 %]) ["s_ok" "t_ok" "h_ok"]))))
  (testing "a parameter of the same name hides it"
    (let [found (verdicts more-traps {:no-z3? true})]
      (is (= :proved (get found [90 "r"])))
      (is (= :unknown (get found [91 "r"])))
      (is (= :unknown (get found [92 "r"]))))))

(deftest a-constant-in-a-quantifier-is-its-value
  (when (z3/find-z3)
    (let [found (verdicts "class C
feature
  MOST = 9
  sum(xs: Array[Integer]): Integer
  require
    all_small: across xs as x all x <= MOST end
  do
    result := 1
  end
  hidden(xs: Array[Integer]): Integer
  require
    all_small: across xs as MOST all MOST <= 3 end
  do
    result := 1
  end
end
function run(c: C, a, b: Array[Integer])
do
  if across a as y all y <= 9 end then
    print(c.sum(a))
    print(c.sum(b))
    print(c.hidden(a))
  end
  if across a as y all y <= 3 end then
    print(c.hidden(a))
  end
end
" {})]
      (is (= [:proved :unknown :unknown :proved]
             (map #(get found [% "all_small"]) [20 21 22 25]))))))

(deftest a-call-is-proved-by-the-invariant
  (when (z3/find-z3)
    (let [found (verdicts balances {})]
      (testing "of this, and of an object passed in"
        (doseq [line [28 47], label ["s_ok" "t_ok" "h_ok"]]
          (is (= :proved (get found [line label])) (str line label))))
      (testing "but only what follows from it"
        (is (= :unknown (get found [37 "s_ok"])))
        (is (= :proved (get found [37 "t_ok"])))))))

(deftest a-call-that-may-break-is-not-proved
  (when (z3/find-z3)
    (testing "not by what the callee's body shows once it has returned, nor by what held before a change"
      ;; on line 20, the second of two calls
      (is (= {[14 "not_zero"] :unknown [20 "not_zero"] :unknown [31 "not_zero"] :unknown
              [44 "not_zero"] :failed [53 "not_zero"] :failed [61 "not_zero"] :unknown}
             (verdicts traps {}))))
    (let [found (verdicts more-traps {})]
      (testing "nor by a clause that may itself raise, a block that retries, or a lemma not proved"
        (doseq [k [[22 "big"] [29 "not_zero"] [35 "not_zero"] [46 "not_zero"] [52 "not_zero"]]]
          (is (not= :proved (get found k)) (str k))))
      (testing "a call after one that needed the same, and one after a loop, are"
        (is (= :proved (get found [53 "not_zero"])))
        (is (= :proved (get found [71 "not_zero"])))))))

(deftest prove-only-looks-at-the-calls-of-a-routine
  (when-let [z3 (:path (z3/find-z3))]
    (with-file traps
      (fn [path]
        (let [prepared (e/prepare-file path {:call-sites? true})]
          (is (false? (v/routine-proved? prepared [:function "use_Function" "use"] z3)))
          (is (true? (v/routine-proved? prepared [:function "pure_inverse_Function" "pure_inverse"] z3))))))))
