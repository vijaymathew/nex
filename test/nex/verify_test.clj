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
    (verify/verify-call-sites (:call-sites r) (:purity r) (:effects r))))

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
    (is (= ["x is an Any, which nex verify does not follow yet"]
           (reasons "function pick(x: Any): Integer
require
  given: x /= nil
do
  result := 1
end
print(pick(1))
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

;; ---------------------------------------------------------------------------
;; Known conditions (step 4.1): a condition the code already checked proves a
;; precondition that is the same condition.

(def ^:private shout
  "function is_word(s: String): Boolean
  do
    result := s.length > 0
  end

  function shout(s: String): String
  require
    word: is_word(s)
  do
    result := s.to_upper
  end
")

(defn- with-shout
  "CODE as the body of `speak(name: String, k: Integer)`, with shout."
  [code]
  (str shout "
function speak(name: String, k: Integer)
do
" code "
end
"))

(deftest a-known-condition-proves-a-call
  (testing "an if"
    (is (= [:proved] (results (with-shout "if is_word(name) then print(shout(name)) end")))))
  (testing "one side of an and"
    (is (= [:proved] (results (with-shout "if k > 0 and is_word(name) then print(shout(name)) end")))))
  (testing "the else of its opposite"
    (is (= [:proved] (results (with-shout "if not is_word(name) then print(0) else print(shout(name)) end")))))
  (testing "the code after a guard"
    (is (= [:proved] (results (with-shout "if not is_word(name) then raise \"no\" end\nprint(shout(name))")))))
  (testing "a loop's until, after the loop"
    (is (= [:proved] (results (with-shout "from until is_word(name) do name := name + \"a\" end\nprint(shout(name))")))))
  (testing "in a loop, when the loop does not assign it"
    (is (= [:proved] (results (with-shout "if is_word(name) then across [1, 2] as i do print(shout(name)) end end")))))
  (testing "the caller's own require"
    (is (= [:proved] (results (str shout "
function relay(s: String): String
require
  word: is_word(s)
do
  result := shout(s)
end
")))))
  (testing "a constant argument"
    (is (= [:proved] (results (with-shout "let w := \"hi\"\nif is_word(\"hi\") then print(shout(\"hi\")) end")))))
  (testing "in one branch, though another assigns a name it reads"
    (is (= [:proved] (results (with-shout "if is_word(name) then\nif k > 0 then\nname := \"\"\nelse\nprint(shout(name))\nend\nend")))))
  (testing "a comparison written the other way round"
    (is (= [:proved] (results (str shout "
function long(s: String)
require
  long_enough: s.length > 3
do
  print(s)
end

function speak(name: String)
do
  if 3 < name.length then long(name) end
end
")))))
  (testing "a method call, read in the caller's terms"
    (is (= [:proved] (results (str shout "
class Box
  feature
    put(s: String)
      require
        word: is_word(s)
      do
        print(s)
      end
end

function speak(name: String, b: Box)
do
  if is_word(name) then b.put(name) end
end
"))))))

(deftest a-known-condition-stops-holding
  (testing "where a name it reads is assigned"
    (is (= [:unknown] (results (with-shout "if is_word(name) then\nname := name + \"!\"\nprint(shout(name))\nend")))))
  (testing "in a loop that assigns a name it reads"
    (is (= [:unknown] (results (with-shout "if is_word(name) then\nfrom let i := 0 until i > 2 do\nprint(shout(name))\nname := \"\"\ni := i + 1\nend\nend")))))
  (testing "after an if, unless every branch keeps it"
    (is (= [:unknown] (results (with-shout "if is_word(name) then\nname := \"x\"\nend\nprint(shout(name))")))))
  (testing "on retry, when the rescue assigns a name it reads"
    (is (= [:unknown] (results (str shout "
function speak(name: String)
do
  if is_word(name) then name := \"x\" end
  print(shout(name))
rescue
  name := \"\"
  retry
end
")))))
  (testing "inside a closure"
    (is (= [:unknown] (results (with-shout "if is_word(name) then\nlet f := fn (): String do result := shout(name) end\nprint(f())\nend")))))
  (testing "for a name a closure assigns"
    (is (= [:unknown] (results (with-shout "if is_word(name) then\nlet g := fn () do name := \"\" end\ng()\nprint(shout(name))\nend")))))
  (testing "for a name bound anew"
    (is (= [:unknown] (results (with-shout "if is_word(name) then\nlet name := \"\"\nprint(shout(name))\nend")))))
  (testing "for a name bound anew in a nested scope"
    (is (= [:unknown] (results (with-shout "if is_word(name) then\nif k > 0 then\nlet name := \"\"\nprint(shout(name))\nend\nend")))))
  (testing "for a name a closure written earlier assigns"
    (is (= [:unknown] (results (with-shout "let g := fn () do name := \"\" end\nif is_word(name) then\ng()\nprint(shout(name))\nend")))))
  (testing "only one side of an or"
    (is (= [:unknown] (results (with-shout "if is_word(name) or k > 0 then print(shout(name)) end"))))))

(deftest conditions-the-callee-reads-differently
  (testing "a field, which a state condition may read"
    (is (= [:proved] (results (str shout "
class Holder
  create
    make(n: String) do name := n end
  feature
    name: String
    speak
      do
        if is_word(name) then print(shout(name)) end
      end
end
")))))
  (testing "a method of the callee's own class of the same name"
    (is (= [:unknown] (results (str shout "
class Box
  feature
    is_word(s: String): Boolean do result := s = \"box\" end
    put(s: String)
      require
        word: is_word(s)
      do
        print(s)
      end
end

function speak(name: String, b: Box)
do
  if is_word(name) then b.put(name) end
end
")))))
  (testing "a method of the caller's own class of the same name"
    (is (= [:unknown] (results (str shout "
class Speaker
  feature
    is_word(s: String): Boolean do result := true end
    speak(name: String)
      do
        if is_word(name) then print(shout(name)) end
      end
end
"))))))

(defn- impure-reason
  "The reason the one call of CODE is not proved."
  [code]
  (let [[c] (verified code)]
    (is (= :unknown (:result c)))
    (verify/reason-text (first (:clauses c)))))

(defn- checked-with
  "`shout` and `speak`, with IS-WORD as the body of is_word, and PRELUDE
   before them."
  [prelude is-word]
  (str prelude "
function is_word(s: String): Boolean
do
" is-word "
end

function shout(s: String): String
require
  word: is_word(s)
do
  result := s.to_upper
end

function speak(name: String)
do
  if is_word(name) then print(shout(name)) end
end
"))

(deftest a-function-that-may-answer-differently-proves-nothing
  (testing "it reads a top-level variable"
    (is (re-find #"is_word may not give the same answer twice: it reads the top-level variable limit"
                 (impure-reason (checked-with "let limit := 3" "result := s.length < limit")))))
  (testing "it calls a function that does"
    (is (re-find #"it calls too_long, which reads the top-level variable limit"
                 (impure-reason (checked-with "let limit := 3
function too_long(s: String): Boolean do result := s.length >= limit end"
                                              "result := not too_long(s)")))))
  (testing "it calls a function value"
    (is (re-find #"calls the function value"
                 (impure-reason (checked-with "" "let f := fn (t: String): Boolean do result := t.length > 0 end\nresult := f(s)")))))
  (testing "it makes an object of a class"
    (is (re-find #"it creates a Checker"
                 (impure-reason (checked-with "class Checker
  feature
    ok(t: String): Boolean do result := true end
end" "let c: Checker := create Checker\nresult := s.length > 0")))))
  (testing "it calls a routine of a class"
    (is (re-find #"calls check, which calls ok on a Checker"
                 (impure-reason (checked-with "class Checker
  feature
    ok(t: String): Boolean do result := true end
end
function check(c: Checker, t: String): Boolean do result := c.ok(t) end
function make_checker(): Checker do result := create Checker end"
                                              "result := s.length > 0 and check(make_checker(), s)")))))
  (testing "it reaches outside the program"
    (is (re-find #"calls random_real"
                 (impure-reason (checked-with "" "result := random_real() < 0.5")))))
  (testing "it calls a feature that extends a built-in type"
    (is (re-find #"calls is_short, which extends String"
                 (impure-reason (checked-with "let limit := 3

extend String
  feature
    is_short: Boolean
      do
        result := this.length < limit
      end
end" "result := s.is_short")))))
  (testing "it calls Java"
    (is (re-find #"uses with"
                 (impure-reason (checked-with "" "with \"java\" do\nlet n := 1\nend\nresult := s.length > 0")))))
  (testing "it starts a task"
    (is (re-find #"uses spawn"
                 (impure-reason (checked-with "" "spawn do print(1) end\nresult := s.length > 0")))))
  (testing "it uses spawn"
    (is (re-find #"uses spawn"
                 (impure-reason (checked-with "" "let t := spawn do result := 1 end\nresult := s.length > 0"))))))

(deftest a-pure-function-may-use-what-it-makes
  (is (= [:proved]
         (results (checked-with "function count_a(s: String): Integer
do
  let seen: Array[Char] := []
  across s.chars as c do
    if c = #a then seen.add(c) end
  end
  result := seen.length
end"
                                "result := count_a(s) > 0 and s.to_upper.length > 0")))))

(deftest a-known-condition-that-is-false
  (testing "a function call fails"
    (is (= [:failed] (results (with-shout "if not is_word(name) then print(shout(name)) end"))))
    (is (= ["it can never hold: is_word(name) was checked and is false here"]
           (reasons (with-shout "if not is_word(name) then print(shout(name)) end")))))
  (testing "a method call is only unknown"
    (is (= ["it never holds here (is_word(name) was checked and is false), so the call works only if the object's class accepts more"]
           (reasons (str shout "
class Box
  feature
    put(s: String)
      require
        word: is_word(s)
      do
        print(s)
      end
end

function speak(name: String, b: Box)
do
  if not is_word(name) then b.put(name) end
end
")))))
  (testing "nothing fails by a function that is not pure"
    (is (= [:unknown] (results (str/replace (checked-with "let limit := 3" "result := s.length < limit")
                                            "if is_word(name)" "if not is_word(name)"))))))

(deftest the-reason-names-the-condition-not-shown
  (is (= ["nothing here shows that is_word(name) holds; an `if` or a `require` that checks it would prove the call"]
         (reasons (with-shout "print(shout(name))")))))

;; ---------------------------------------------------------------------------
;; State conditions (step 4.2): a condition on objects, fields or top-level
;; variables holds until something may change.

(def ^:private graph
  "class Graph
  create
    make do nodes := [] end
  feature
    nodes: Array[String]
    has_node(n: String): Boolean
      do
        result := nodes.contains(n)
      end
    add_node(n: String)
      do
        nodes.add(n)
      end
    size: Integer
      do
        result := nodes.length
      end
    degree(n: String): Integer
      require
        known: has_node(n)
      do
        result := 0
      end
end

function count_of(m: Map[String, Integer], k: String): Integer
require
  has: m.contains_key(k)
do
  result := m.get(k)
end
")

(defn- with-graph
  "CODE as the body of `look(g, other: Graph, n: String, m: Map[String,
   Integer])`, after PRELUDE, with graph."
  ([code] (with-graph "" code))
  ([prelude code]
   (str graph prelude "
function look(g, other: Graph, n: String, m: Map[String, Integer])
do
" code "
end
")))

(deftest a-state-condition-proves-a-call
  (testing "a query of an object"
    (is (= [:proved] (results (with-graph "if g.has_node(n) then print(g.degree(n)) end")))))
  (testing "a query of a built-in collection"
    (is (= [:proved] (results (with-graph "if m.contains_key(n) then print(count_of(m, n)) end")))))
  (testing "with calls between that change nothing"
    (is (= [:proved :proved]
           (results (with-graph "if g.has_node(n) then\nprint(g.degree(n))\nprint(g.size + other.size)\nprint(g.degree(n))\nend")))))
  (testing "a query of the object's own class, in its own routine"
    (is (= [:proved] (results (str/replace graph "      do
        result := 0
      end
end" "      do
        result := 0
      end
    twice(n: String): Integer
      require
        known: has_node(n)
      do
        result := degree(n) * 2
      end
end")))))
  (testing "a field"
    (is (= [:proved] (results (str graph "
class Holder
  create
    make(g: Graph) do graph := g end
  feature
    graph: Graph
    show(n: String)
      do
        if graph.has_node(n) then print(graph.degree(n)) end
      end
end
")))))
  (testing "a routine that changes only collections it makes"
    (is (= [:proved] (results (with-graph "function copy_of(a: Array[String]): Array[String]
do
  result := []
  across a as x do result.add(x) end
end"
                                          "if g.has_node(n) then\nprint(copy_of(g.nodes).length)\nprint(g.degree(n))\nend"))))))

(deftest a-state-condition-stops-holding
  (testing "at a call that changes the object"
    (is (= [:unknown] (results (with-graph "if g.has_node(n) then\ng.add_node(\"x\")\nprint(g.degree(n))\nend")))))
  (testing "at a call that changes another object"
    (is (= [:unknown] (results (with-graph "if g.has_node(n) then\nother.add_node(\"x\")\nprint(g.degree(n))\nend")))))
  (testing "at a command of a built-in collection"
    (is (= [:unknown] (results (with-graph "if m.contains_key(n) then\nm.put(\"z\", 1)\nprint(count_of(m, n))\nend")))))
  (testing "at an assignment to a field"
    (is (= [:unknown] (results (str graph "
class Holder
  create
    make(g: Graph) do graph := g end
  feature
    graph: Graph
    show(n: String, h: Graph)
      do
        if graph.has_node(n) then
          graph := h
          print(graph.degree(n))
        end
      end
end
")))))
  (testing "at an assignment to a field through this"
    (is (= [:unknown] (results (str graph "
class Holder
  create
    make(g: Graph) do graph := g end
  feature
    graph: Graph
    show(n: String, h: Graph)
      do
        if graph.has_node(n) then
          this.graph := h
          print(graph.degree(n))
        end
      end
end
")))))
  (testing "at a call of a function value"
    (is (= [:unknown] (results (with-graph "if g.has_node(n) then\nlet f := fn () do g.add_node(\"x\") end\nf()\nprint(g.degree(n))\nend")))))
  (testing "at a call of a function value it was given"
    (is (= [:unknown] (results (str graph "
function look(g: Graph, n: String, act: Function(): Integer)
do
  if g.has_node(n) then
    print(act())
    print(g.degree(n))
  end
end
")))))
  (testing "at a call of a function value it was given, by name"
    (is (= [:unknown] (results (str graph "
function look(g: Graph, n: String, act: Function(): Integer)
do
  if g.has_node(n) then
    print(act.call0())
    print(g.degree(n))
  end
end
")))))
  (testing "at a built-in method given a function value to call back"
    (is (= [:unknown] (results (str graph "
class Holder
  create
    make(f: Function(String): Boolean) do callback := f end
  feature
    callback: Function(String): Boolean
end

function look(g: Graph, n: String, xs: Array[String], h: Holder)
do
  if g.has_node(n) then
    print(xs.all(h.callback))
    print(g.degree(n))
  end
end
")))))
  (testing "not at one given a fn literal, checked where it is written"
    (is (= [:proved] (results (with-graph "if g.has_node(n) then\nprint(g.nodes.all(fn (s: String): Boolean do result := s.length > 0 end))\nprint(g.degree(n))\nend")))))
  (testing "in a loop that changes it after the call"
    (is (= [:unknown] (results (with-graph "if g.has_node(n) then\nfrom let i := 0 until i > 2 do\nprint(g.degree(n))\ng.add_node(\"x\")\ni := i + 1\nend\nend")))))
  (testing "in a block that can retry"
    (is (= [:unknown] (results (str graph "
function look(g: Graph, n: String)
require
  has: g.has_node(n)
do
  print(g.degree(n))
  g.add_node(\"x\")
rescue
  retry
end
")))))
  (testing "while an argument of the call is evaluated"
    (is (= [:unknown] (results (with-graph "function drop(m: Map[String, Integer]): Integer
do
  m.remove(\"a\")
  result := 1
end

function pick(m: Map[String, Integer], k: String, d: Integer): Integer
require
  has: m.contains_key(k)
do
  result := m.get(k) + d
end"
                                          "if m.contains_key(n) then print(pick(m, n, drop(m))) end")))))
  (testing "at a call that a heir's redefinition makes change it"
    (is (= [:unknown] (results (with-graph "class Base
  feature
    touch do end
end

class Heir
inherit Base
  feature
    count: Integer
    touch do count := count + 1 end
end"
                                          "let b: Base := create Heir\nif g.has_node(n) then\nb.touch\nprint(g.degree(n))\nend"))))))

(deftest why-a-state-condition-is-not-kept
  (testing "the change and where it is"
    (is (= ["it was checked, but line 36 may have changed it since: it calls Graph.add_node, which calls add on an Array"]
           (reasons (with-graph "if g.has_node(n) then\ng.add_node(\"x\")\nprint(g.degree(n))\nend")))))
  (testing "a program that starts tasks"
    (is (re-find #"the program starts tasks"
                 (first (reasons (with-graph "let t := spawn do result := 1 end\nif g.has_node(n) then print(g.degree(n)) end"))))))
  (testing "a query that changes something"
    (is (re-find #"checking it may change something: it calls Counter.bump"
                 (first (reasons (str "class Counter
  feature
    count: Integer
    bump: Boolean do count := count + 1 result := true end
    use
      require
        ok: bump
      do
        print(count)
      end
end

function look(c: Counter)
do
  if c.bump then c.use end
end
"))))))
  (testing "a query that reads outside the program"
    (is (re-find #"may not give the same answer twice: it calls Clock.late, which calls random_real"
                 (first (reasons (str "class Clock
  feature
    late: Boolean do result := random_real() > 0.5 end
    stop
      require
        ok: late
      do
        print(1)
      end
end

function look(c: Clock)
do
  if c.late then c.stop end
end
"))))))
  (testing "an equals that changes something, which collections call unseen"
    (is (re-find #"Noisy.equals may change something"
                 (first (reasons (with-graph "class Noisy
  feature
    seen: Integer
    equals(other: Any): Boolean do seen := seen + 1 result := false end
end"
                                             "if g.has_node(n) then print(g.degree(n)) end"))))))
  (testing "a Min_Heap made with a comparator, which its commands call"
    (is (re-find #"calls a comparator a Min_Heap was made with"
                 (first (reasons (with-graph "function smallest(): Integer
do
  let h: Min_Heap[Integer] := create Min_Heap[Integer].from_comparator(fn (a, b: Integer): Integer do result := a - b end)
  h.insert(1)
  result := h.peek
end"
                                             "if g.has_node(n) then\nprint(smallest())\nprint(g.degree(n))\nend")))))))

;; ---------------------------------------------------------------------------
;; Strings (step 5): a String's value, its length, and whether it is empty.

(def ^:private abbreviate
  "function abbreviate(s: String): String
  require
    long_enough: s.length > 2
  do
    result := s.substring(0, 3)
  end

function greet(name: String): String
  require
    named: name /= \"\"
  do
    result := \"Hello, \" + name
  end
")

(deftest a-string-call-is-proved
  (testing "by a length the caller checked"
    (is (= [:proved] (results (str abbreviate "
function f(t: String) do if t.length >= 3 then print(abbreviate(t)) end end
")))))
  (testing "by an emptiness the caller checked, either way"
    (is (= [:proved :proved] (results (str abbreviate "
function f(t: String) do
  if t /= \"\" then print(greet(t)) end
  if t.length > 0 then print(greet(t)) end
end
")))))
  (testing "after a guard"
    (is (= [:proved] (results (str abbreviate "
function f(t: String) do
  if t = \"\" then raise \"no name\" end
  print(greet(t))
end
")))))
  (testing "by a constant and a let"
    (is (= [:proved :proved] (results (str abbreviate "
function f()
do
  print(abbreviate(\"abcd\"))
  let t := \"Ada\"
  print(greet(t))
end
")))))
  (testing "by a concatenation"
    (is (= [:proved] (results (str abbreviate "
function f(t: String) do print(abbreviate(t + \"!!!\")) end
")))))
  (testing "by a refinement type"
    (is (= [:proved] (results (str abbreviate "
declare type Name = String where n: n /= \"\"

function f(n: Name) do print(greet(n)) end
"))))))

(deftest a-string-call-not-proved-says-why
  (is (= ["s is t, which can be any String here"]
         (reasons (str abbreviate "function f(t: String) do print(abbreviate(t)) end"))))
  (is (= ["s is t, which is a String of 1 or more characters here"]
         (reasons (str abbreviate "function f(t: String) do if t /= \"\" then print(abbreviate(t)) end end")))))

(deftest real-calls
  (let [root "function root(x: Real): Real
require
  non_negative: x >= 0.0
do
  result := x.sqrt
end
"]
    (testing "a comparison that holds proves the call"
      (is (= [:proved] (results (str root "function f(x: Real): Real do result := 0.0 if x > 1.0 then result := root(x - 1.0) end end")))))
    (testing "one that fails does not: x may be NaN"
      (is (= [:unknown] (results (str root "function f(x: Real): Real do result := 0.0 if not (x < 0.0) then result := root(x) end end"))))
      (is (= ["x is 0.0 or more or NaN here"]
             (reasons (str root "function f(x: Real): Real do result := 0.0 if not (x < 0.0) then result := root(x) end end")))))
    (testing "a let's value"
      (is (= [:proved] (results (str root "function f(): Real do let y := 2.0 * 3.0 result := root(y) end"))))
      (is (= [:failed] (results (str root "function f(): Real do let y := 0.0 / 0.0 result := root(y) end")))))))

(deftest a-report-gives-the-name-written-in-where
  ;; The check of a refinement binds a name of its own (nex.walker/private-binder).
  (let [calls (verified "function ok(i: Integer): Boolean
require
  small: i < 100
do
  result := i > 0
end
declare type Q = Integer where n: ok(n)
function f(k: Q): Integer do
  result := k
end
")
        out (with-out-str (verify/print-report "q.nex" calls true))]
    (is (str/includes? out "ok(n)") out)
    (is (str/includes? out "i is n, which can be any Integer here") out)
    (is (not (str/includes? out "$")) out)))
