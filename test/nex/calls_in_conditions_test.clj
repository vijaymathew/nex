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
