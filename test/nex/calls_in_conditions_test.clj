(ns nex.calls-in-conditions-test
  "Calls in a precondition, read at a call (docs/proposals/
   calls-in-conditions.md). Step 1: every parameter whose argument is a
   constant or a name is given it, whatever its type, when the precondition
   is read with each parameter replaced by its argument."
  (:require [clojure.test :refer [deftest is testing]]
            [nex.confirm :as confirm]
            [nex.eval :as e]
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

;; ---------------------------------------------------------------------------
;; Step 3: lengths, literals and `get`

(def ^:private first-positive
  "function first_positive(s: Array[Integer]): Integer
require
  positive: s.get(0) > 0
do
  result := s.get(0)
end
")

(def ^:private at-most-one
  "function at_most_one(t: Set[Integer]): Integer
require
  two: t.size = 2
do
  result := 0
end
")

(deftest lengths-literals-and-get
  (with-z3 [path]
    (testing "a literal's length"
      (is (= [:proved] (results (str part "print(part([1, 2, 3, 4, 5], 0, 3))\n") path))))
    (testing "a length is never below 0"
      (is (= [:proved] (results (str part "
function total(s: Array[Integer]): Integer
do
  result := part(s, 0, s.length)
end
") path))))
    (testing "is_empty is a length of 0"
      (is (= [:proved] (results (str part "
function f(s: Array[Integer]): Integer
do
  if not s.is_empty then
    result := part(s, 0, 1)
  end
end
") path))))
    (testing "get within the array"
      (is (= :proved (last (clause-results "function g(s: Array[Integer], i: Integer): Integer
require
  same: s.get(i) = s.get(i)
do
  result := 0
end

function f(s: Array[Integer], i: Integer): Integer
require
  within: 0 <= i and i < s.length
do
  result := g(s, i)
end
" path)))))
    (testing "a literal's elements"
      (is (= [:proved] (results (str first-positive "print(first_positive([3, 1]))\n") path))))
    (testing "a set or a map literal with elements has some"
      (is (= [:proved :proved] (results "function some(t: Set[Integer]): Integer
require
  any: t.size >= 1
do
  result := 0
end

function keys(m: Map[String, Integer]): Integer
require
  any: not m.is_empty
do
  result := 0
end

print(some(#{1, 1}))
print(keys({\"a\": 1, \"a\": 2}))
" path))))))

(deftest what-is-not-known-of-lengths-and-literals
  (with-z3 [path]
    (testing "get with nothing known of the position"
      (is (= :unknown (first (last (clause-results "function g(s: Array[Integer], i: Integer): Integer
require
  same: s.get(i) = s.get(i)
do
  result := 0
end

function f(s: Array[Integer], i: Integer): Integer
do
  result := g(s, i)
end
" path))))))
    (testing "a length may be 0"
      (is (= [:unknown] (results "function g(s: Array[Integer]): Integer
require
  some: s.length >= 1
do
  result := 0
end

function f(s: Array[Integer]): Integer
do
  result := g(s)
end
" path))))
    (testing "a literal too short"
      (is (= [:unknown] (results (str part "print(part([1, 2], 0, 3))\n") path))))
    (testing "an argument that reads what a later argument changes"
      (is (= [:unknown] (results "function shrink(s: Array[Integer]): Integer
do
  s.remove(0)
  result := 0
end

function part3(s: Array[Integer], hi, extra: Integer): Integer
require
  fits: hi <= s.length
do
  result := 0
end

function f(s: Array[Integer]): Integer
require
  some: s.length > 0
do
  result := part3(s, s.length, shrink(s))
end
" path))))
    (testing "a literal's element that breaks it"
      (is (= [:unknown] (results (str first-positive "print(first_positive([0, 1]))\n") path))))
    (testing "a set literal's elements may repeat"
      (is (= [:unknown] (results (str at-most-one "print(at_most_one(#{1, 1}))\n") path))))
    (testing "a literal of an expression is not read in"
      (is (= [:unknown] (results (str box first-positive "
function f(b: Box): Integer
do
  if b.size > 0 then
    result := first_positive([b.size])
  end
end
") path))))))

(defn- run-results
  "The result of each call in CODE, written to a file and verified as nex
   verify does, Z3 at Z3-PATH and runs of what it finds included, each
   with its reason when not proved."
  [code z3-path]
  (let [f (java.io.File/createTempFile "calls" ".nex")]
    (try
      (spit f code)
      (let [{:keys [call-sites purity effects routines] :as prep} (e/prepare-file (.getPath f) {:call-sites? true})
            runner (confirm/runner prep routines)]
        (vec (for [c (v/verify-call-sites call-sites purity effects z3-path runner)
                   o (:clauses c)]
               [(:result o) (v/reason-text o)])))
      (finally (.delete f)))))

(deftest a-run-is-given-the-array-z3-found
  (with-z3 [path]
    ;; An empty array does not break it: only the one Z3 found does.
    (let [[[result reason]] (run-results "function g(s: Array[Integer]): Integer
require
  first_positive: s.length > 0 implies s.get(0) > 0
do
  result := 0
end

function f(s: Array[Integer]): Integer
do
  result := g(s)
end
" path)]
      (is (= :failed result) reason)
      (is (re-find #"f\(\[-?\d+" reason) reason))))

;; ---------------------------------------------------------------------------
;; Step 4: a query's postcondition as facts

(def ^:private bag
  "class Bag
feature
  items: Array[Integer]
  count: Integer
  do
    result := items.length
  ensure
    non_negative: result >= 0
  end
  take(n: Integer)
  require
    enough: n <= count
  do
  end
  drain
  do
    take(0)
  end
create
  make
  do
    items := []
  end
end
")

(deftest a-query-gives-what-its-postcondition-says
  (with-z3 [path]
    (testing "a query of an object"
      (is (= :proved (last (clause-results (str bag "
function g(b: Bag): Integer
require
  some: 0 <= b.count
do
  result := 0
end

function f(b: Bag): Integer
do
  result := g(b)
end
") path)))))
    (testing "a function, where its precondition holds"
      ;; the call of double is a call site too: proved, inside the `if`
      (is (= [:proved :proved] (results "function double(n: Integer): Integer
require
  small: n.abs < 1000
do
  result := n * 2
ensure
  twice: result = n * 2
end

function need(x: Integer): Integer
require
  heavy: x > 10
do
  result := x
end

function f(k: Integer): Integer
do
  if k > 5 and k < 100 then
    result := need(double(k))
  end
end
" path))))
    (testing "a query of the caller's own object"
      (is (= :proved (last (clause-results bag path)))))))

(deftest a-postcondition-holds-only-where-its-precondition-does
  (with-z3 [path]
    ;; the last call is f's
    (is (= :unknown (last (results "function weird(n: Integer): Integer
require
  positive: n > 0
do
  result := 0
ensure
  positive: n > 0
end

function g(k: Integer): Integer
require
  either: k > 0 or weird(k) = 0
do
  result := 0
end

function f(k: Integer): Integer
do
  result := g(k)
end
" path))))))

(deftest postconditions-with-lengths
  (with-z3 [path]
    ;; clamp's lower and upper clauses together keep the position within
    ;; the array; its own call is proved from `s.length > 0`
    (is (= [:proved :proved] (results "function clamp(x, lo, hi: Integer): Integer
require
  ordered: lo <= hi
do
  result := x
  if result < lo then result := lo end
  if result > hi then result := hi end
ensure
  above: result >= lo
  below: result <= hi
end

function pick(s: Array[Integer], i: Integer): Integer
require
  in_range: 0 <= i and i < s.length
do
  result := s.get(i)
end

function safe_pick(s: Array[Integer], i: Integer): Integer
do
  if s.length > 0 then
    result := pick(s, clamp(i, 0, s.length - 1))
  end
end
" path)))))

(def ^:private counter
  "class Counter
feature
  n: Integer
  value: Integer
  do
    result := n
  ensure
    same: result = old n
    bounded: result <= 10
  end
  bump: Integer
  require
    room: n < 10
  do
    n := n + 1
    result := n
  ensure
    positive: result > 0
  end
create
  make
  do
    n := 0
  end
invariant
  in_range: 0 <= n and n <= 10
end

function need(x: Integer): Integer
require
  small: x <= 10
  big: x > 5
  positive: x > 0
do
  result := x
end
")

(deftest which-clauses-of-a-postcondition-are-used
  (with-z3 [path]
    (testing "a clause that reads `old` is left out, the others are used"
      ;; need's clauses: small (bounded gives it), big (only `same`,
      ;; with `old`, would give it), positive (likewise)
      (is (= [:proved :unknown :unknown]
             (mapv #(if (vector? %) (first %) %)
                   (clause-results (str counter "
function f(c: Counter): Integer
do
  if c.n > 5 then
    result := need(c.value)
  end
end
") path)))))
    (testing "a query that changes something is not used, whatever it ensures"
      ;; need's clauses, then bump's own room; positive, the third, is
      ;; what bump's postcondition would give
      (is (= :unknown (nth (mapv #(if (vector? %) (first %) %)
                                 (clause-results (str counter "
function f(c: Counter): Integer
do
  if c.n < 3 then
    result := need(c.bump)
  end
end
") path))
                           2))))
    (testing "nor a query that changes something, called by the precondition"
      ;; bump's room holds and it ensures result > 0, but each call of it
      ;; gives another value. The calls: bump's in g's precondition, then
      ;; f's of g
      (is (= :unknown (last (results (str counter "
function g(c: Counter): Integer
require
  ok: c.bump > 0
do
  result := 0
end

function f(c: Counter): Integer
do
  if c.n < 3 then
    result := g(c)
  end
end
") path)))))))

(deftest a-recursive-postcondition
  (with-z3 [path]
    ;; sum_to's postcondition calls sum_to: it is read once, not again
    ;; inside itself
    (is (= :proved (last (results "function sum_to(n: Integer): Integer
require
  natural: n >= 0
do
  if n > 0 then
    result := n + sum_to(n - 1)
  end
ensure
  non_negative: result >= 0
  step: n = 0 or result = n + sum_to(n - 1)
end

function need(x: Integer): Integer
require
  natural: x >= 0
do
  result := x
end

function f(k: Integer): Integer
do
  if k >= 0 and k < 100 then
    result := need(sum_to(k))
  end
end
" path))))))

(def ^:private shapes
  "class Shape
feature
  sides: Integer
  do
    result := 3
  ensure
    polygon: result >= 3
  end
end

class Square
inherit Shape
feature
  sides: Integer
  do
    result := 4
  end
end

function need(x: Integer): Integer
require
  polygon: x >= 3
do
  result := x
end
")

(deftest an-inherited-postcondition
  (with-z3 [path]
    (testing "the routine's own, of the class the target's type names"
      (is (= [:proved] (results (str shapes "
function f(s: Shape): Integer
do
  result := need(s.sides)
end
") path))))
    (testing "not one a redefinition inherits: Square's sides has none of its own"
      (is (= [:unknown] (results (str shapes "
function f(s: Square): Integer
do
  result := need(s.sides)
end
") path))))))

(deftest the-report-says-what-a-proof-relies-on
  (with-z3 [path]
    (let [r (tc/type-check (p/ast (str shapes "
function f(s: Shape): Integer
do
  result := need(s.sides)
end
")) {:call-sites? true})
          calls (v/verify-call-sites (:call-sites r) (:purity r) (:effects r) path)
          out (with-out-str (v/print-report "shapes.nex" calls false))]
      (is (= [:proved] (mapv :result calls)))
      (is (re-find #"a routine a precondition calls meets its\s+postcondition" out)))))

(deftest a-clause-about-an-object-result-is-left-out
  (with-z3 [path]
    ;; first's `result.size > 0` would prove it, but its result is a call,
    ;; and only names and constants are read into an object parameter
    (is (= [:unknown] (results "class Box
feature
  size: Integer
  inner: Box
  first: Box
  do
    result := inner
  ensure
    full: result.size > 0
  end
create
  make(k: Integer, other: Box)
  do
    size := k
    inner := other
  end
end

function need(x: Integer): Integer
require
  heavy: x > 0
do
  result := x
end

function f(b: Box): Integer
do
  result := need(b.first.size)
end
" path)))))
