(ns nex.weak-contracts-test
  "`nex weak`: bodies that also meet a routine's contract
   (nex.weak-contracts, nex.body-changes)."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nex.body-changes :as body-changes]
            [nex.parser :as parser]
            [nex.weak-contracts :as weak]
            [nex.z3 :as z3]))

(defn- data-of [source opts]
  (let [f (java.io.File/createTempFile "weak" ".nex")]
    (try (spit f source)
         (weak/weak-data (.getPath f) opts)
         (finally (io/delete-file f true)))))

(defn- states [data]
  (into {} (for [r (get (weak/report-json "f.nex" data) "routines")] [(get r "id") (get r "state")])))

(defn- body-texts [data id]
  (for [r (get (weak/report-json "f.nex" data) "routines") :when (= id (get r "id")), b (get r "bodies")]
    [(get b "now") (get-in b ["example" "text"])]))

(deftest changes-to-a-body
  (let [f (first (:functions (parser/ast "function f(xs: Array[Integer], a: Integer): Integer
do
  assert a >= 0
  from
    let i := 0
  invariant
    ok: i >= 7
  variant
    a - i
  until
    i = a
  do
    xs.add(i)
    i := i + 1
  end
  if a > 3 then
    result := a
  end
end")))
        cs (body-changes/changes f {"a" :int "i" :int "result" :int "xs" [:array :int]})
        nows (set (map :now cs))]
    (testing "the whole body first"
      (is (= [nil "result := a" "result := 0" "result := 1"] (map :now (take 4 (filter :whole? cs)))))
      (is (every? :whole? (take-while :whole? cs)))
      (is (not-any? :whole? (drop-while :whole? cs))))
    (testing "a condition, a value, an operator, and what is left out"
      (is (every? nows ["if true then" "if false then" "if a >= 3 then" "until i /= a" "i := i - 1"
                        "xs.add(a)" "result := i"]))
      (is (some #(and (nil? (:now %)) (= "xs.add(i)" (:was %))) cs)))
    (testing "what only the proof reads stays"
      (is (not-any? #(str/includes? (str (:was %)) "assert") (remove :whole? cs)))
      (is (every? (fn [c] (or (:whole? c)
                              (= (:invariant (second (:body f))) (:invariant (first (filter #(= :loop (:type %)) (:body c)))))
                              (not-any? #(= :loop (:type %)) (:body c))))
                  cs)))
    (testing "each once, and none the body it was"
      (is (= (count cs) (count (distinct (map (juxt :body) cs)))))
      (is (not-any? #(= (:body f) (:body %)) cs)))))

(def ^:private two-functions "function bigger(a, b: Integer): Integer
do
  if a > b then
    result := a
  else
    result := b
  end
ensure
  upper: result >= a and result >= b
end

function biggest(a, b: Integer): Integer
do
  if a > b then
    result := a
  else
    result := b
  end
ensure
  upper: result >= a and result >= b
  one_of_them: result = a or result = b
end

function twice(n: Integer): Integer
require
  small: 0 <= n and n <= 100
do
  result := n + n
end

function count_down(n: Integer): Integer
require
  small: 0 <= n and n <= 100
do
  result := n
ensure
  some: result >= 0
end

function uses(n: Integer): Integer
require
  small: 0 <= n and n <= 100
do
  result := count_down(n)
ensure
  same: result = count_down(n)
end

function unproved(n: Integer): Integer
do
  result := n + 1
ensure
  more: result > 0
end
")

(deftest a-body-that-also-meets-the-contract
  (when (z3/find-z3)
    (let [data (data-of two-functions {})]
      (testing "a clause is missing, or not"
        (is (= {"bigger" "weak" "biggest" "none" "twice" "no-ensure" "count_down" "read-by-contracts"
                "uses" "none" "unproved" "not-proved"}
               (states data)))
        (is (= 1 (weak/exit-status data))))
      (testing "the example is simple, and true"
        (let [[[now text] :as found] (body-texts data "bigger")]
          (is (<= 1 (count found) 3))
          (is (str/includes? now "9223372036854775807"))
          (is (str/starts-with? text "bigger("))
          (is (str/includes? text "and yours returns"))))
      (testing "the text report"
        (let [text (with-out-str (weak/print-report "f.nex" data))]
          (is (str/includes? text "f.nex: 3 contracts tested, 1 met by a body that does something else"))
          (is (str/includes? text "promise nothing, having no `ensure`: twice"))
          (is (str/includes? text "`nex verify`): unproved")))))))

(deftest only-one-routine
  (when (z3/find-z3)
    (is (= {"biggest" "none"} (states (data-of two-functions {:routines ["biggest"]}))))
    (is (thrown-with-msg? Exception #"no routine `nobody`" (data-of two-functions {:routines ["biggest" "nobody"]})))))

(deftest what-a-call-does-to-an-array
  (when (z3/find-z3)
    (let [data (data-of "function put_first(xs: Array[Integer], x: Integer)
require
  some: xs.length > 0
do
  xs.set(0, x)
ensure
  same_length: xs.length = old xs.length
end" {})]
      (is (= {"put_first" "weak"} (states data)))
      (is (some #(re-find #"leaves `xs` as" (second %)) (body-texts data "put_first"))))))

(deftest what-a-call-does-to-an-object
  (when (z3/find-z3)
    (let [data (data-of "class Counter
create
  make
  do
    count := 0
    limit := 10
  ensure
    empty: count = 0
  end
feature
  count: Integer
  up
  require
    room: count < limit
  do
    count := count + 1
  ensure
    more: count > old count
  end
  left: Integer
  do
    result := limit - count
  ensure
    what_is_left: result = limit - count
  end
private feature
  limit: Integer
  hidden
  do
    limit := 3
  ensure
    three: limit > 0
  end
invariant
  in_range: 0 <= count and count <= limit and limit <= 100
end" {})]
      (is (= "weak" (get (states data) "Counter.up")))
      (is (= "weak" (get (states data) "Counter.make")))
      (is (= "none" (get (states data) "Counter.left")))
      (is (= "not-run" (get (states data) "Counter.hidden")))
      (testing "a query shows what a private field does not"
        (is (some #(re-find #"makes `left` return" (second %)) (body-texts data "Counter.make"))))
      (testing "the steps before the call"
        (is (every? #(re-find #"^after let o1 := create Counter.make, o1.up" (second %))
                    (body-texts data "Counter.up")))))))

(deftest an-array-written-out
  (when (z3/find-z3)
    (let [data (data-of "function in_order(a, b: Integer): Array[Integer]
do
  if a <= b then
    result := [a, b]
  else
    result := [b, a]
  end
ensure
  two: result.length = 2
  sorted: result.get(0) <= result.get(1)
end" {})]
      (is (= {"in_order" "weak"} (states data)))
      (is (some #(re-find #"^result := \[a, a\]$" (first %)) (body-texts data "in_order"))))))

(deftest an-empty-body
  (when (z3/find-z3)
    (is (= {"Tally.zero" "none" "Tally.idle" "no-ensure"}
           (states (data-of "class Tally
create
  zero() do
  ensure
    small: n >= 0
  end
feature
  n: Integer
  idle() do
  end
end" {}))))))

(deftest the-command-line
  (is (= ["f.nex" {:json? true :seconds 5 :seed 0 :routines ["f" "C.g"]}]
         (weak/parse-args ["--json" "f.nex" "--seconds" "5" "--seed" "0" "--routine" "f" "--routine" "C.g"])))
  (doseq [bad [[] ["a" "b"] ["--what" "a"] ["a" "--seconds" "0"] ["a" "--seconds"] ["a" "--routine"]]]
    (is (thrown? clojure.lang.ExceptionInfo (weak/parse-args bad))))
  (testing "statuses"
    (is (= 0 (weak/exit-status {:routines [{:state :none} {:state :no-ensure}]})))
    (is (= 2 (weak/exit-status {:no-z3? true})))
    (is (= "error" (get (weak/error-json "x" "f.nex") "status")))))
