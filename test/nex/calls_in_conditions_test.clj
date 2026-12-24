(ns nex.calls-in-conditions-test
  "Calls in a precondition, read at a call (docs/proposals/
   calls-in-conditions.md). Step 1: every parameter whose argument is a
   constant or a name is given it, whatever its type, when the precondition
   is read with each parameter replaced by its argument."
  (:require [clojure.test :refer [deftest is testing]]
            [nex.parser :as p]
            [nex.typechecker :as tc]
            [nex.verify :as v]
            [nex.z3 :as z3]))

(def ^:private real-z3
  (delay (when-let [{:keys [path]} (z3/find-z3)]
           (when (z3/version path) path))))

(defmacro ^:private with-z3
  "BODY, with Z3's path bound to PATH-SYM, where Z3 is found."
  [[path-sym] & body]
  `(if-let [~path-sym @real-z3]
     (do ~@body)
     (println "Z3 was not found: skipping a test that needs it")))

(defn- results
  "The result of each call in SRC with a precondition, verified with Z3 at
   Z3-PATH, in order."
  [src z3-path]
  (let [r (tc/type-check (p/ast src) {:call-sites? true})]
    (is (:success r) (str (mapv tc/format-type-error (:errors r))))
    (mapv :result (v/verify-call-sites (:call-sites r) (:purity r) (:effects r) z3-path))))

(def ^:private part
  "function part(s: Array[Integer], lo, hi: Integer): Integer
require
  in_range: 0 <= lo and lo <= hi and hi <= s.length
do
  result := 0
end
")

(deftest an-array-argument-is-read-into-the-precondition
  (with-z3 [path]
    (testing "a recursion whose position is an expression"
      (is (= [:proved] (results "function sum(s: Array[Integer], lo, hi: Integer): Integer
require
  in_range: 0 <= lo and lo <= hi and hi <= s.length
do
  if lo /= hi then
    result := s.get(lo) + sum(s, lo + 1, hi)
  end
end
" path))))
    (testing "a checked condition, written another way"
      (is (= [:proved] (results (str part "
function first_three(s: Array[Integer]): Integer
do
  if s.length >= 3 then
    result := part(s, 0 + 1, 3)
  end
end
") path))))
    (testing "a method's precondition, on another object"
      (is (= [:proved] (results "class Summer
feature
  sum(s: Array[Integer], lo, hi: Integer): Integer
  require
    in_range: lo <= hi and hi <= s.length
  do
    result := 0
  end
end

function total(c: Summer, s: Array[Integer], lo, hi: Integer): Integer
require
  in_range: lo < hi and hi <= s.length
do
  result := c.sum(s, lo + 1, hi)
end
" path))))
    (testing "an object argument"
      (is (= [:proved] (results "class Box
feature
  size: Integer
end

function take(b: Box, n: Integer): Integer
require
  fits: n <= b.size
do
  result := n
end

function take_next(b: Box, n: Integer): Integer
do
  if n + 1 <= b.size then
    result := take(b, n + 1)
  end
end
" path))))))

(deftest what-is-not-read-into-the-precondition
  (with-z3 [path]
    (testing "another array than the one checked"
      (is (= [:unknown] (results (str part "
function f(s, t: Array[Integer], lo, hi: Integer): Integer
require
  in_range: 0 <= lo and lo < hi and hi <= s.length
do
  result := part(t, lo + 1, hi)
end
") path))))
    (testing "a change between the check and the call"
      (is (= [:unknown] (results (str part "
function f(s: Array[Integer], lo, hi: Integer): Integer
require
  in_range: 0 <= lo and lo < hi and hi <= s.length
do
  s.remove(0)
  result := part(s, lo + 1, hi)
end
") path))))
    (testing "a change made by an argument the precondition does not read"
      (is (= [:unknown] (results "function drop_one(s: Array[Integer]): Integer
do
  s.remove(0)
  result := 0
end

function part(s: Array[Integer], lo, hi, unused: Integer): Integer
require
  in_range: 0 <= lo and lo <= hi and hi <= s.length
do
  result := 0
end

function f(s: Array[Integer], lo, hi: Integer): Integer
require
  in_range: 0 <= lo and lo < hi and hi <= s.length
do
  result := part(s, lo + 1, hi, drop_one(s))
end
" path))))
    (testing "an argument that is neither a constant nor a name"
      (is (= [:unknown] (results (str part "
function make(n: Integer): Array[Integer]
do
  result := []
  across 1 |..| n as i do
    result.add(i)
  end
end

function f(lo, hi: Integer): Integer
require
  in_range: 0 <= lo and lo < hi and hi <= make(hi).length
do
  result := part(make(hi), lo + 1, hi)
end
") path))))))

;; ---------------------------------------------------------------------------
;; Step 2: a call is a value Z3 does not know

(def ^:private box
  "class Box
feature
  size: Integer
  next: Box
  at(i: Integer): Integer
  do
    result := i * size
  end
  fee(n: Integer): Integer
  require
    positive: n > 0
  do
    result := size / n
  end
  grow
  do
    size := size + 1
  end
  bump: Integer
  do
    size := size + 1
    result := size
  end
create
  make(n: Integer, other: Box)
  do
    size := n
    next := other
  end
end

function take(b: Box, n: Integer): Integer
require
  fits: n <= b.size
do
  result := n
end
")

(defn- clause-results
  "The result of each clause of each call in SRC, verified with Z3 at
   Z3-PATH, with its reason when not proved."
  [src z3-path]
  (let [r (tc/type-check (p/ast src) {:call-sites? true})]
    (is (:success r) (str (mapv tc/format-type-error (:errors r))))
    (vec (for [c (v/verify-call-sites (:call-sites r) (:purity r) (:effects r) z3-path)
               o (:clauses c)]
           (if (= :proved (:result o)) :proved [(:result o) (v/reason-text o)])))))

(deftest a-call-is-a-value-z3-does-not-know
  (with-z3 [path]
    (testing "a field of an object, checked another way"
      (is (= [:proved] (results (str box "
function f(b: Box): Integer
do
  if b.size > 3 then
    result := take(b, 3)
  end
end
") path))))
    (testing "a feature of the caller's own object"
      (is (= [:proved] (results "class Counter
feature
  count: Integer
  step(n: Integer)
  require
    enough: n <= count
  do
    count := count - n
  end
  go
  do
    if count >= 5 then
      step(4)
    end
  end
end
" path))))
    (testing "a pure free function"
      (is (= [:proved] (results "function weight(n: Integer): Integer
do
  result := n * 2
end

function need(x: Integer): Integer
require
  heavy: x > 10
do
  result := x
end

function f(k: Integer): Integer
require
  small: k >= 0 and k < 1000
do
  if weight(k) >= 11 then
    result := need(weight(k))
  end
end
" path))))
    (testing "a call through a call"
      (is (= [:proved] (results (str box "
function g(b: Box): Integer
require
  next_big: b.next.size >= 1
do
  result := 0
end

function f(b: Box): Integer
do
  if b.next.size > 0 then
    result := g(b)
  end
end
") path))))
    (testing "calls of values Z3 shows are equal"
      (is (= [:proved] (results (str box "
function g(b: Box, j: Integer): Integer
require
  positive: b.at(j) > 0
do
  result := 0
end

function f(b: Box, i, j: Integer): Integer
do
  if b.at(i) > 0 and i = j then
    result := g(b, j)
  end
end
") path))))
    (testing "an array's length"
      (is (= [:proved] (results (str part "
function f(s: Array[Integer]): Integer
do
  if s.length > 5 then
    result := part(s, 0, 3)
  end
end
") path))))
    (testing "a call whose own precondition is known to hold (Decision 1)"
      ;; the last clause is f's call's `same`; g's own calls of fee come
      ;; first, unknown since its `positive` is not known in its `same`
      (is (= :proved (last (clause-results (str box "
function g(a: Box, n: Integer): Integer
require
  positive: n > 0
  same: a.fee(n) = a.fee(n)
do
  result := 0
end

function f(a: Box, n: Integer): Integer
require
  positive: n > 0
do
  result := g(a, n)
end
") path)))))))

(deftest a-call-that-is-not-one-value
  (with-z3 [path]
    (testing "a change between the check and the call"
      (is (= [:unknown] (results (str box "
function f(b: Box): Integer
do
  if b.size > 3 then
    b.grow
    result := take(b, 3)
  end
end
") path))))
    (testing "two names that may be one object, or two"
      (is (= [:unknown] (results (str box "
function f(a, b: Box): Integer
do
  if a.size > 3 then
    result := take(b, 3)
  end
end
") path))))
    (testing "a call that changes something: the two calls differ"
      (is (= [:unknown] (results (str box "
function g(b: Box): Integer
require
  same: b.bump = b.bump
do
  result := 0
end

function f(b: Box): Integer
do
  result := g(b)
end
") path))))
    (testing "a function that does not give the same answer twice"
      (is (= [:unknown] (results (str box "
function next_id(b: Box): Integer
do
  result := b.bump
end

function g(b: Box): Integer
require
  same: next_id(b) = next_id(b)
do
  result := 0
end

function f(b: Box): Integer
do
  result := g(b)
end
") path))))
    (testing "a call one side of an `or` may not have run"
      (is (= :unknown (first (last (clause-results (str box "
function g(a: Box, n: Integer): Integer
require
  same: a.fee(n) = a.fee(n)
do
  result := 0
end

function f(a: Box, n: Integer): Integer
do
  if n <= 0 or a.fee(n) > 5 then
    result := g(a, n)
  end
end
") path))))))
    (testing "a precondition two levels down is not read"
      (is (= :unknown (first (last (clause-results (str box "
class Feeder
feature
  feed(a: Box, n: Integer): Integer
  require
    fed: a.fee(n) = a.fee(n)
  do
    result := 0
  end
end

function g(f: Feeder, a: Box, n: Integer): Integer
require
  same: f.feed(a, n) = f.feed(a, n)
do
  result := 0
end

function h(f: Feeder, a: Box, n: Integer): Integer
do
  result := g(f, a, n)
end
") path))))))
    (testing "calls of values Z3 cannot show are equal"
      (is (= [:unknown] (results (str box "
function g(b: Box, j: Integer): Integer
require
  positive: b.at(j) > 0
do
  result := 0
end

function f(b: Box, i, j: Integer): Integer
do
  if b.at(i) > 0 then
    result := g(b, j)
  end
end
") path))))
    (testing "a call whose own precondition may not hold (Decision 1)"
      (is (= :unknown (first (last (clause-results (str box "
function g(a: Box, n: Integer): Integer
require
  positive: n > 0
  same: a.fee(n) = a.fee(n)
do
  result := 0
end

function f(a: Box, n: Integer): Integer
do
  result := g(a, n)
end
") path))))))
    (testing "Z3's value of a call is named as it is written"
      (let [[[result reason]] (clause-results (str box "
function f(b: Box): Integer
do
  result := take(b, 3)
end
") path)]
        (is (= :unknown result))
        (is (re-find #"Z3 finds it fails when b.size is" reason) reason)))))
