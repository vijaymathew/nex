(ns nex.verify-test
  "`nex verify` for calls (nex.verify, docs/proposals/static-contracts.md,
   step 3): each call of a routine with a precondition is proved, unknown
   with a reason, or failed."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nex.eval :as e]
            [nex.parser :as p]
            [nex.typechecker :as tc]
            [nex.verify :as verify]))

(defn- verified
  "The calls of CODE, verified: [{:result r :clauses [...]}], in order."
  [code]
  (let [r (tc/type-check (p/ast code) {:call-sites? true})]
    (is (:success r) (str (mapv tc/format-type-error (:errors r))))
    (verify/verify-call-sites (:call-sites r))))

(defn- results [code] (mapv :result (verified code)))

(defn- reasons
  "The reason given for each clause not proved, of each call."
  [code]
  (vec (for [{:keys [clauses]} (verified code)
             c clauses
             :when (not= :proved (:result c))]
         (verify/reason-text c))))

(def ^:private percent
  "function percent(part, whole: Integer): Integer
  require
    whole_positive: whole > 0
  do
    result := part * 100 / whole
  end
")

(defn- with-percent
  "CODE as the body of `report(total, count: Integer)`, with percent."
  [code]
  (str percent "
function report(total, count: Integer)
do
" code "
end
"))

(deftest a-call-is-proved-by-its-facts
  (testing "an if"
    (is (= [:proved] (results (with-percent "if count > 0 then print(percent(total, count)) end")))))
  (testing "a constant"
    (is (= [:proved] (results (with-percent "print(percent(total, 7))")))))
  (testing "the caller's own require"
    (is (= [:proved :proved]
           (results (str percent "
function share(total, count: Integer): Integer
require
  some: count >= 1
do
  result := percent(total, count)
end
print(share(1, 2))
"))))))

(deftest a-call-not-proved-says-why
  (testing "an argument that can be any value"
    (is (= ["whole is count, which can be any Integer here"]
           (reasons (with-percent "print(percent(total, count))")))))
  (testing "an argument the facts narrow, but not enough"
    (is (= ["whole is count, which is 0 or more here"]
           (reasons (with-percent "if count >= 0 then print(percent(total, count)) end")))))
  (testing "an argument with the parameter's name"
    (is (= ["whole can be any Integer here"]
           (reasons (str percent "
function report(total, whole: Integer) do print(percent(total, whole)) end
")))))
  (testing "a condition with something ranges cannot follow"
    (is (= ["not a condition nex verify understands: `items.length`"]
           (reasons "function pick(items: Array[Integer], i: Integer): Integer
require
  in_range: i < items.length
do
  result := items.get(i)
end
print(pick([1, 2], 0))
"))))
  (testing "a parameter of a type ranges do not follow"
    (is (= ["x is a Real, which nex verify does not follow yet"]
           (reasons "function root(x: Real): Real
require
  positive: x > 0.0
do
  result := x
end
print(root(2.0))
")))))

(deftest only-the-clauses-not-proved-are-unknown
  (let [[call] (verified (str "function both(a, b: Integer): Integer
require
  a_positive: a > 0
  b_small: b < 10
do
  result := a + b
end
function main(n: Integer)
require
  positive: n > 0
do
  print(both(n, n))
end
main(1)
"))]
    (is (= :unknown (:result call)))
    (is (= [:proved :unknown] (mapv :result (:clauses call))))
    (is (= ["a_positive" "b_small"] (mapv :label (:clauses call))))))

(deftest a-call-no-state-reaches-is-proved
  (let [[call] (verified (with-percent "if count > 10 and count < 5 then print(percent(total, count)) end"))]
    (is (= :proved (:result call)))
    (is (= "this call is never reached" (verify/reason-text (first (:clauses call)))))))

(deftest a-call-that-always-fails
  (testing "for every value of its type: a field, which the type checker does not follow"
    (is (= [:failed]
           (results "function odd(a: Integer): Integer
require
  never: a > 0 and a < 0
do
  result := a
end
class Box
create
  make do size := 1 end
feature
  size: Integer
  show do print(odd(size)) end
end
")))))

(def ^:private shapes
  "class Shape
feature
  scale(k: Integer)
  require
    positive: k > 0
  do
  end
end

class Square inherit Shape
feature
  scale(k: Integer)
  do
  end
end
")

(deftest method-calls
  (testing "proved against the declared class's contract"
    (is (= [:proved]
           (results (str shapes "
function grow(s: Shape, n: Integer)
do
  if n > 0 then s.scale(n) end
end
")))))
  (testing "a redefinition without a require keeps the one it inherits"
    (is (= ["k is n, which can be any Integer here"]
           (reasons (str shapes "
function grow(s: Square, n: Integer) do s.scale(n) end
")))))
  (testing "a bare call of the class's own method"
    (is (= [:proved :unknown]
           (results "class Counter
feature
  step(k: Integer)
  require
    positive: k > 0
  do
  end
  run(n: Integer)
  do
    step(1)
    step(n)
  end
end
"))))
  (testing "never failed, since the object's class may accept more"
    (let [[call] (verified (str shapes "
function shrink(s: Shape) do s.scale(0) end
"))]
      (is (= :unknown (:result call)))
      (is (= "it never holds here (k is 0), so the call works only if the object's class accepts more"
             (verify/reason-text (first (:clauses call))))))))

(deftest a-call-checked-twice-counts-once
  ;; The body of a `fn` literal whose types come from its context is
  ;; checked more than once.
  (let [code (str percent "
let xs := [1, 2, 3]
print(xs.map(fn (m) => percent(1, m)))
")]
    (is (= 2 (count (:call-sites (tc/type-check (p/ast code) {:call-sites? true})))))
    (is (= [:unknown] (results code)))
    (is (= 1 (count (:clauses (first (verified code)))))))
  (testing "a clause is only as good as its worst result"
    (let [site (fn [r] {:callee "percent" :kind :function :line 3 :column 7 :reached? true
                        :params [{:name "whole" :type "Integer"}]
                        :assertions [{:label "whole_positive"
                                      :condition (-> (p/ast "let x := whole > 0") :statements first :value)}]
                        :arguments {"whole" {:range r :node {:type :identifier :name "m"} :known? true}}})
          proved {:kind :int :lo 1 :hi 5}
          unknown {:kind :int :lo 0 :hi 5}]
      (is (= [:unknown] (mapv :result (verify/verify-call-sites [(site proved) (site unknown)]))))
      (is (= [:unknown] (mapv :result (verify/verify-call-sites [(site unknown) (site proved)]))))
      (is (= [:proved] (mapv :result (verify/verify-call-sites [(site proved) (site proved)])))))))

(deftest a-closure-gets-no-outside-facts
  (is (= [:unknown]
         (results (with-percent "if count > 0 then
  let f := fn (): Integer do result := percent(total, count) end
  print(f())
end")))))

(deftest only-the-entry-file-is-verified
  (let [dir (io/file (System/getProperty "java.io.tmpdir") (str "nex-verify-" (System/nanoTime)))
        lib (io/file dir "Meter.nex")
        main (io/file dir "main.nex")]
    (.mkdirs dir)
    (spit lib "class Meter
feature
  check(k: Integer)
  require
    positive: k > 0
  do
  end
  run(n: Integer)
  do
    check(n)
  end
end
")
    (spit main "intern Meter

function main(n: Integer)
do
  let m := create Meter
  m.check(5)
end
")
    (try
      (let [calls (verify/verify-call-sites (:call-sites (e/prepare-file (.getPath main) {:call-sites? true})))]
        (is (= 1 (count calls)))
        (is (= :proved (:result (first calls))))
        (is (= 6 (:line (first (:clauses (first calls)))))))
      (finally
        (.delete lib)
        (.delete main)
        (.delete dir)))))

(deftest type-checking-is-unchanged
  (let [code (with-percent "print(percent(total, count))")]
    (testing "nothing is recorded unless asked"
      (is (not (contains? (tc/type-check (p/ast code)) :call-sites))))
    (testing "the same errors either way"
      (let [bad (with-percent "if count <= 0 then print(percent(total, count)) end")]
        (is (= (map tc/format-type-error (:errors (tc/type-check (p/ast bad))))
               (map tc/format-type-error (:errors (tc/type-check (p/ast bad) {:call-sites? true})))))
        (is (seq (:errors (tc/type-check (p/ast bad)))))))))

(deftest the-report
  (let [calls (verified (with-percent "print(percent(total, count))
if count > 0 then print(percent(total, count)) end"))
        out (with-out-str (verify/print-report "report.nex" calls false))
        all (with-out-str (verify/print-report "report.nex" calls true))]
    (is (str/starts-with? out "report.nex: 2 calls with preconditions\n  proved   1\n  unknown  1\n"))
    (is (str/includes? out "line 10   percent(total, count)  whole_positive: whole > 0\n"))
    (is (str/includes? out "            whole is count, which can be any Integer here\n"))
    (is (not (str/includes? out "line 11")))
    (is (str/includes? all "line 11"))))

(deftest exit-status
  (is (= 0 (verify/exit-status [{:result :proved}] false)))
  (is (= 0 (verify/exit-status [{:result :proved}] true)))
  (is (= 0 (verify/exit-status [{:result :unknown}] false)))
  (is (= 1 (verify/exit-status [{:result :unknown}] true)))
  (is (= 1 (verify/exit-status [{:result :failed}] false))))

(deftest command-line
  (is (= ["a.nex" {}] (verify/parse-args ["a.nex"])))
  (is (= ["a.nex" {:all? true :strict? true}] (verify/parse-args ["--strict" "a.nex" "--all"])))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No file" (verify/parse-args [])))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown option" (verify/parse-args ["a.nex" "--fast"])))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"one file" (verify/parse-args ["a.nex" "b.nex"]))))

;; ---------------------------------------------------------------------------
;; Step 3b: the facts proofs need

(def ^:private safe-div
  "function safe_div(a, b: Integer): Integer
  require
    nonzero: b /= 0
  do
    result := a / b
  end
")

(deftest an-excluded-value
  (testing "`if b /= 0` proves `b /= 0`, though b may be negative or positive"
    (is (= [:proved] (results (str safe-div "
function f(a, b: Integer) do if b /= 0 then print(safe_div(a, b)) end end
")))))
  (testing "so does the else of `if b = 0`"
    (is (= [:proved] (results (str safe-div "
function f(a, b: Integer) do if b = 0 then print(0) else print(safe_div(a, b)) end end
"))))))

(deftest the-code-after-a-guard
  (testing "a branch that raises"
    (is (= [:proved] (results (with-percent "if count <= 0 then raise \"no items\" end
print(percent(total, count))")))))
  (testing "every branch but one raises"
    (is (= [:proved] (results (with-percent "if count < 0 then
  raise \"negative\"
elseif count = 0 then
  raise \"empty\"
end
print(percent(total, count))")))))
  (testing "the way through is the else"
    (is (= [:proved] (results (with-percent "if count <= 0 then
  raise \"no items\"
else
  print(total)
end
print(percent(total, count))")))))
  (testing "not when the way through assigns the variable"
    (is (= [:unknown] (results (with-percent "if count <= 0 then
  raise \"no items\"
else
  count := count - 5
end
print(percent(total, count))")))))
  (testing "not when two branches complete"
    (is (= [:unknown] (results (with-percent "if count <= 0 then
  print(0)
end
print(percent(total, count))"))))))

(deftest loop-conditions
  (testing "the body runs only while `until` is false"
    (is (= [:proved] (results (with-percent "from
  let i := count
until i <= 0 do
  print(percent(total, i))
  i := i - 1
end")))))
  (testing "after the loop, `until` is true"
    (is (= [:proved] (results (with-percent "from
until count > 10 do
  count := count + 1
end
print(percent(total, count))")))))
  (testing "the invariant is checked before `until` is"
    (is (= [:unknown] (results (with-percent "from
  let i := count
invariant
  ok: percent(total, i) >= 0
until i <= 0 do
  i := i - 1
end")))))
  (testing "`repeat`"
    (is (= [:unknown] (results (with-percent "repeat 3 do print(percent(total, count)) end"))))))

(def ^:private quantity
  "declare type Quantity = Integer where n: n > 0
")

(deftest refinement-types
  (testing "a parameter of a refinement type has the values it allows"
    (is (= [:proved] (results (str quantity percent "
function f(total: Integer, q: Quantity) do print(percent(total, q)) end
")))))
  (testing "a `let` of one"
    (is (= [:proved] (results (str quantity percent "
function f(total, n: Integer) do
  let q: Quantity := n
  print(percent(total, q))
end
")))))
  (testing "the callee's parameter of one is followed"
    (is (= ["count is q, which is 1 or more here"]
           (reasons (str quantity "
function per_item(total: Integer, count: Quantity): Integer
require
  small: count < 1000
do
  result := total / count
end
function f(total: Integer, q: Quantity) do print(per_item(total, q)) end
")))))
  (testing "but not `result`, which starts at 0"
    (is (= [:unknown] (results (str quantity percent "
function f(total: Integer): Quantity
do
  print(percent(total, result))
  result := 1
end
"))))))

(deftest let-values
  (testing "a `let`'s value proves a call"
    (is (= [:proved] (results (with-percent "let size := 10
print(percent(total, size))")))))
  (testing "and an assignment's, worked out from what was known before it"
    (is (= [:proved :failed] (results (with-percent "let size := 10
size := size - 5
print(percent(total, size))
size := size - 5
print(percent(total, size))")))))
  (testing "a value one branch assigns is still known in the others"
    (is (= [:proved] (results (with-percent "let k := 5
if total > 0 then k := 0 else print(percent(total, k)) end")))))
  (testing "a value given in one branch is gone after it"
    (is (= [:unknown] (results (with-percent "let k := 5
if total > 0 then k := 0 - count end
print(percent(total, k))")))))
  (testing "nor is it known inside a closure"
    (is (= [:unknown] (results (with-percent "let k := 5
let f := fn (): Integer do result := percent(total, k) end
print(f())")))))
  (testing "never an error, so a program can still show a call failing"
    (let [code (with-percent "let d := 0
print(percent(total, d))")]
      (is (empty? (:errors (tc/type-check (p/ast code)))))
      (is (= [:failed] (results code))))))
