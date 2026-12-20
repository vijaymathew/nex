(ns nex.static-contracts-test
  "A constant argument that can never satisfy the precondition of a free
   function or a constructor, or a constant that can never satisfy a
   refinement type, is a type error (nex.static-contracts). Anything the
   checker cannot decide is left to the run-time check."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [nex.compiler.jvm.file :as file]
            [nex.eval :as e]
            [nex.parser :as p]
            [nex.static-contracts :as sc]
            [nex.typechecker :as tc]))

(defn- type-check-errors
  "Formatted type errors with the location prefix stripped."
  [code]
  (let [result (tc/type-check (p/ast code))]
    (map #(str/replace % #"^Type error at line \d+, column \d+: " "")
         (map tc/format-type-error (:errors result)))))

(defn- type-checks? [code]
  (let [r (tc/type-check (p/ast code))]
    (and (:success r) (empty? (:errors r)))))

(def ^:private safe-div
  "function safe_div(a, b: Integer): Integer
  require
    nonzero: b /= 0
  do
    result := a / b
  end
")

(def ^:private stack
  "class Stack
  create
    make(capacity: Integer)
      require
        positive: capacity > 0
      do
      end
end
")

(def ^:private quantity "declare type Quantity = Integer where n: n > 0\n")

;; ---------------------------------------------------------------------------
;; The evaluator

(defn- ev
  "The value of Nex expression SRC with BINDINGS, or nil when unknown."
  ([src] (ev src {}))
  ([src bindings]
   (let [ast (p/ast (str "let __x := " src))
         value (-> ast :statements first :value)]
     (sc/evaluate bindings value))))

(deftest evaluator-arithmetic
  (is (= 7 (ev "1 + 2 * 3")))
  (is (= -3 (ev "-7 / 2")) "/ truncates toward zero")
  (is (= -1 (ev "-7 % 2")) "% takes the dividend's sign")
  (is (= 0 (ev "(-9223372036854775807 - 1) % -1")))
  (testing "an operation that raises at run time is unknown, not false"
    (is (nil? (ev "1 / 0")))
    (is (nil? (ev "1 % 0")))
    (is (nil? (ev "9223372036854775807 + 1")))
    (is (nil? (ev "(-9223372036854775807 - 1) / -1")))
    (is (nil? (ev "-(-9223372036854775807 - 1)")))))

(deftest evaluator-logic
  (is (false? (ev "1 > 2")))
  (is (true? (ev "not (1 = 2)")))
  (is (true? (ev "#a = #a")))
  (is (false? (ev "#a = #b")))
  (is (nil? (ev "#a = 97")) "a Char is not an Integer")
  (is (false? (ev "true and false")))
  (is (true? (ev "false implies false")))
  (testing "a definite side settles `and`, `or` and `implies`"
    (is (false? (ev "x > 0 and 1 > 2")))
    (is (true? (ev "x > 0 or 2 > 1")))
    (is (true? (ev "x > 0 implies 2 > 1")))
    (is (nil? (ev "x > 0 and 2 > 1")))
    (is (nil? (ev "x > 0 or 1 > 2")))))

(deftest evaluator-unknowns
  (is (nil? (ev "x")) "an unbound name")
  (is (= 3 (ev "x + 1" {"x" 2})))
  (is (nil? (ev "1.5 > 1.0")) "Real is not handled")
  (is (nil? (ev "\"a\" = \"a\"")) "nor is String")
  (is (nil? (ev "1 = true")) "nor mixed kinds")
  (is (nil? (ev "s.length > 0" {"s" 1})) "nor a feature call"))

;; ---------------------------------------------------------------------------
;; Preconditions

(deftest free-function-precondition
  (is (= ["This call to safe_div can never meet its precondition `nonzero` (b /= 0), since b is 0. The call would always fail."]
         (type-check-errors (str safe-div "print(safe_div(10, 0))"))))
  (testing "a constant expression is evaluated"
    (is (seq (type-check-errors (str safe-div "print(safe_div(10, 3 - 3))")))))
  (testing "inside a routine or class, as at the top level"
    (is (seq (type-check-errors (str safe-div "function g(): Integer do result := safe_div(1, 0) end"))))
    (is (seq (type-check-errors (str safe-div "class C feature g: Integer do result := safe_div(1, 0) end end")))))
  (testing "a call that may succeed is left alone"
    (is (type-checks? (str safe-div "print(safe_div(10, 2))")))
    (is (type-checks? (str safe-div "let d := 0\nprint(safe_div(10, d))")))
    (is (type-checks? (str safe-div "function g(x: Integer): Integer do result := safe_div(1, x) end")))))

(deftest error-carries-the-call-location
  (let [r (tc/type-check (p/ast (str safe-div "\n\nprint(safe_div(10, 0))")))]
    (is (some #(re-find #"^Type error at line 9, column \d+: This call to safe_div" %)
              (map tc/format-type-error (:errors r))))))

(deftest each-assertion-is-checked-on-its-own
  (let [f "function f(a, b: Integer)
  require
    a_known: a > 0
    b_small: b < 10
  do end
"]
    (is (= ["This call to f can never meet its precondition `b_small` (b < 10), since b is 20. The call would always fail."]
           (type-check-errors (str f "let x := 1\nf(x, 20)"))))
    (is (type-checks? (str f "let x := 1\nf(x, 5)")))))

(deftest message-names-every-constant-the-assertion-reads
  (is (some #(str/includes? % "since lo is 5 and hi is 1")
            (type-check-errors "function f(lo, hi: Integer) require ordered: lo <= hi do end\nf(5, 1)"))))

(deftest boolean-and-char-parameters
  (is (seq (type-check-errors "function f(on: Boolean) require must_be_on: on do end\nf(false)")))
  (is (= ["This call to f can never meet its precondition `not_x` (c /= #x), since c is #x. The call would always fail."]
         (type-check-errors "function f(c: Char) require not_x: c /= #x do end\nf(#x)")))
  (is (some #(str/includes? % "since c is #32")
            (type-check-errors "function f(c: Char) require not_space: c /= #32 do end\nf(#32)")))
  (is (type-checks? "function f(c: Char) require not_x: c /= #x do end\nf(#y)")))

(deftest real-arguments
  (testing "a constant"
    (is (= ["This call to f can never meet its precondition `pos` (r > 0.0), since r is -1.0. The call would always fail."]
           (type-check-errors "function f(r: Real) require pos: r > 0.0 do end\nf(-1.0)"))))
  (testing "NaN meets no comparison"
    (is (= ["This call to f can never meet its precondition `non_negative` (r >= 0.0), since r is NaN. The call would always fail."]
           (type-check-errors "function f(r: Real) require non_negative: r >= 0.0 do end\nf(0.0 / 0.0)")))
    (is (type-checks? "function f(r: Real) require not_negative: not (r < 0.0) do end\nf(0.0 / 0.0)")))
  (testing "-0.0 is 0.0"
    (is (seq (type-check-errors "function f(r: Real) require pos: r > 0.0 do end\nf(-0.0)")))
    (is (type-checks? "function f(r: Real) require zero: r = 0.0 do end\nf(-0.0)")))
  (testing "each operation rounds"
    (is (type-checks? "function f(r: Real) require big: r > 1.0e308 do end\nf(1.0e308 * 10.0)"))
    (is (seq (type-check-errors "function f(r: Real) require exact: r = 0.3 do end\nf(0.1 + 0.2)"))))
  (testing "a fact of the caller"
    (is (seq (type-check-errors "function f(r: Real) require pos: r > 0.0 do end
function g(x: Real) require neg: x < 0.0 do f(x) end")))
    (testing "x at most 0.0, or NaN: neither is above 0.0"
      (is (seq (type-check-errors "function f(r: Real) require pos: r > 0.0 do end
function g(x: Real) require not_pos: not (x > 0.0) do f(x) end"))))
    (is (type-checks? "function f(r: Real) require non_neg: r >= 0.0 do end
function g(x: Real) require not_neg: not (x < 0.0) do f(x) end"))))

(deftest unsupported-parameter-types-are-not-checked
  (testing "a String's other features"
    (is (type-checks? "function f(s: String) require upper: s = s.to_upper do end\nf(\"a\")"))))

(deftest string-arguments
  (testing "a constant"
    (is (= ["This call to f can never meet its precondition `some` (s.length > 0), since s is \"\". The call would always fail."]
           (type-check-errors "function f(s: String) require some: s.length > 0 do end\nf(\"\")")))
    (is (seq (type-check-errors "function f(s: String) require named: s /= \"\" do end\nf(\"\")")))
    (is (seq (type-check-errors "function f(s: String) require short: s.length <= 2 do end\nf(\"abc\")")))
    (is (type-checks? "function f(s: String) require named: s /= \"\" do end\nf(\"a\")")))
  (testing "a length in characters, as Nex counts them"
    (is (type-checks? "function f(s: String) require one: s.length = 1 do end\nf(\"\\u{1F600}\")")))
  (testing "two arguments"
    (is (seq (type-check-errors "function f(a, b: String) require differ: a /= b do end\nf(\"x\", \"x\")")))
    (is (type-checks? "function f(a, b: String) require differ: a /= b do end\nf(\"x\", \"y\")")))
  (testing "the facts the caller has"
    (is (= ["This call to f can never meet its precondition `named` (s /= \"\"), since s is t, which is \"\" here. The call would always fail."]
           (type-check-errors "function f(s: String) require named: s /= \"\" do end
function g(t: String) do if t.length = 0 then f(t) end end")))
    (is (type-checks? "function f(s: String) require named: s /= \"\" do end
function g(t: String) do if t /= \"\" then f(t) end end"))))

(deftest constructor-precondition
  (is (= ["This call to Stack.make can never meet its precondition `positive` (capacity > 0), since capacity is 0. The call would always fail."]
         (type-check-errors (str stack "let s := create Stack.make(0)"))))
  (is (type-checks? (str stack "let s := create Stack.make(4)")))
  (testing "an inherited constructor carries its own precondition"
    (is (seq (type-check-errors
              (str stack "class Big_Stack inherit Stack end\nlet s := create Big_Stack.make(0)"))))))

(deftest method-preconditions-are-not-checked-yet
  (testing "an override may accept more than the declared type's routine, so a
            method call is left to the run-time check"
    (is (type-checks? "class C
  feature
    f(x: Integer) require pos: x > 0 do end
end
let c := create C
c.f(0)"))))

;; ---------------------------------------------------------------------------
;; Refinement types

(deftest refinement-let
  (is (= ["0 is not a Quantity: a Quantity n must satisfy `n > 0`."]
         (type-check-errors (str quantity "let q: Quantity := 0"))))
  (is (type-checks? (str quantity "let q: Quantity := 3")))
  (testing "a value the checker cannot decide is left to the run-time check"
    (is (type-checks? (str quantity "let x := 0\nlet q: Quantity := x"))))
  (testing "one error only: the variable is still bound after a rejected let"
    (is (= 1 (count (type-check-errors (str quantity "let q: Quantity := 0\nprint(q)")))))))

(deftest refinement-assignment
  (is (seq (type-check-errors (str quantity "let q: Quantity := 1\nq := -5"))))
  (testing "`result` is checked as the routine returns, so it may hold anything until then"
    (is (type-checks? (str quantity "function f(): Quantity do result := 0 result := 1 end")))))

(deftest refinement-parameter-assignment
  (testing "a parameter typed as a refinement is checked when assigned, as a let is"
    (is (= ["-5 is not a Quantity: a Quantity n must satisfy `n > 0`."]
           (type-check-errors (str quantity "function g(q: Quantity) do q := -5 end")))))
  (is (type-checks? (str quantity "function g(q: Quantity) do q := 5 end"))))

(deftest refinement-parameter
  (is (= ["0 is not a Quantity: a Quantity n must satisfy `n > 0`."]
         (type-check-errors (str quantity "function g(q: Quantity) do end\ng(0)"))))
  (is (seq (type-check-errors (str quantity "class K create make(q: Quantity) do end end\nlet k := create K.make(0)"))))
  (is (type-checks? (str quantity "function g(q: Quantity) do end\ng(2)"))))

;; ---------------------------------------------------------------------------
;; --skip-contracts

(def ^:private half-of-zero
  "function half(n: Integer): Integer
  require
    pos: n > 0
  do
    result := n / 2
  end
print(half(0))")

(defn- with-file [code f]
  (let [file (java.io.File/createTempFile "static_contracts" ".nex")]
    (try
      (spit file code)
      (f (.getPath file))
      (finally (.delete file)))))

(deftest skip-contracts-turns-precondition-errors-off
  (testing "preconditions are not checked at run time then, so the call succeeds"
    (doseq [opts [{} {:interpret? true}]]
      (with-file half-of-zero
        (fn [path]
          (is (thrown-with-msg? Exception #"can never meet its precondition"
                                (e/eval-file path opts)))
          (is (= "0" (str/trim (with-out-str
                                 (e/eval-file path (assoc opts :skip-contracts? true)))))
              (str "opts " opts))))))
  (testing "a constructor's too"
    (is (:success (tc/type-check (p/ast (str stack "let s := create Stack.make(0)"))
                                 {:skip-contracts? true}))))
  (testing "and in `nex compile jvm`"
    (let [ast (p/ast half-of-zero)]
      (is (thrown-with-msg? Exception #"Type checking failed"
                            (file/compile-ast "half.nex" ast {})))
      (is (some? (file/compile-ast "half.nex" ast {:skip-contracts? true}))))))

(deftest skip-contracts-keeps-refinement-errors
  (testing "a refinement type is enforced at run time even then"
    (doseq [code ["let q: Quantity := 0"
                  "let q: Quantity := 1\nq := -5"
                  "function g(q: Quantity) do end\ng(0)"]]
      (is (not (:success (tc/type-check (p/ast (str quantity code))
                                        {:skip-contracts? true})))
          code))))

;; ---------------------------------------------------------------------------
;; Step 2: arguments whose range the facts here give (nex.ranges)
;;
;; Most of these show that a program that works is NOT rejected: a fact used
;; after it stopped holding would reject one.

(def ^:private percent
  "function percent(part, whole: Integer): Integer
  require
    whole_positive: whole > 0
  do
    result := part * 100 / whole
  end
")

(defn- rejected?
  "Whether CODE, after `percent`, is rejected, and for a precondition."
  [code]
  (let [errors (type-check-errors (str percent code))]
    (and (seq errors) (every? #(str/includes? % "can never meet its precondition") errors))))
(defn- accepted? [code] (type-checks? (str percent code)))

(deftest a-require-gives-facts
  (is (= ["This call to percent can never meet its precondition `whole_positive` (whole > 0), since whole is count, which is 0 or less here. The call would always fail."]
         (type-check-errors (str percent "function report(total, count: Integer)
  require
    empty: count <= 0
  do
    print(percent(total, count))
  end"))))
  (testing "an argument may be an expression"
    (is (some #(str/includes? % "since whole is count - 1, which is -1 or less here")
              (type-check-errors (str percent "function f(count: Integer) require none: count <= 0 do print(percent(1, count - 1)) end")))))
  (testing "a constructor's"
    (is (rejected? "class S create make(n: Integer) require neg: n < 0 do print(percent(1, n)) end end")))
  (testing "a method's that redefines nothing"
    (is (rejected? "class A feature f(n: Integer) require neg: n < 0 do print(percent(1, n)) end end")))
  (testing "a fact survives an `if` that does not assign the variable"
    (is (rejected? "function f(n: Integer) require neg: n <= 0 do if n = -1 then print(1) end print(percent(1, n)) end"))))

(deftest a-redefined-method-gives-no-facts
  (testing "B.f is reached with n = 20 by (create B).f(20), since A.f accepts it"
    (is (accepted? "class A feature f(n: Integer) require big: n > 10 do print(n) end end
class B inherit A feature f(n: Integer) require negative: n < 0 do print(percent(1, n)) end end"))))

(deftest a-condition-gives-facts
  (testing "then"
    (is (rejected? "function f(n: Integer) do if n < 1 then print(percent(1, n)) end end")))
  (testing "else"
    (is (rejected? "function f(n: Integer) do if n > 0 then print(1) else print(percent(1, n)) end end")))
  (testing "elseif knows the earlier conditions were false"
    (is (rejected? "function f(n: Integer) do if n > 0 then print(1) elseif n > -5 then print(percent(1, n)) end end"))
    (is (rejected? "function f(n: Integer) do if n > 0 then print(1) elseif n > -5 then print(2) else print(percent(1, n)) end end")))
  (testing "when"
    (is (rejected? "function f(n: Integer): Integer do result := when n < 0 then percent(1, n) else 0 end end"))
    (is (accepted? "function f(n: Integer): Integer do result := when n > 0 then percent(1, n) else 0 end end")))
  (testing "the right side of `and` and `implies`"
    (is (rejected? "function f(n: Integer): Boolean do result := n < 0 and percent(1, n) > 2 end"))
    (is (rejected? "function f(n: Integer): Boolean do result := n < 0 implies percent(1, n) > 2 end")))
  (testing "`not`, and `or` when false"
    (is (rejected? "function f(n: Integer) do if not (n > 0) then print(percent(1, n)) end end"))
    (is (rejected? "function f(n, m: Integer) do if n > 0 or m > 0 then print(1) else print(percent(1, n)) end end")))
  (testing "a Boolean"
    (is (seq (type-check-errors "function f(on: Boolean) require must: on do end
function g(b: Boolean) do if not b then f(b) end end"))))
  (testing "a comparison of two variables"
    (is (rejected? "function f(n, m: Integer) require neg: m < 0 do if n <= m then print(percent(1, n)) end end")))
  (testing "a condition that says nothing about the argument"
    (is (accepted? "function f(n: Integer) do if n > -5 then print(percent(1, n)) end end"))
    (is (accepted? "function f(n: Integer) do if n = 0 then print(1) else print(percent(1, n)) end end"))))

(deftest a-fact-stops-holding
  (testing "1. after an assignment"
    (is (accepted? "function f(n: Integer) require neg: n <= 0 do n := 5 print(percent(1, n)) end"))
    (testing "in a branch, for the code after the `if`"
      (is (accepted? "function f(n: Integer) require neg: n <= 0 do if n = -1 then n := 4 end print(percent(1, n)) end"))
      (is (accepted? "function f(n: Integer) do if n <= 0 then if n = -1 then n := 4 end print(percent(1, n)) end end"))))
  (testing "2. in a loop that assigns it"
    (is (accepted? "function f(n: Integer) require neg: n <= 0 do from until n > 3 do print(percent(1, n)) n := n + 1 end end"))
    (is (accepted? "function f(n: Integer) do if n <= 0 then from let i := 0 until i > 3 do print(percent(1, n)) n := 1 i := i + 1 end end end")))
  (testing "3. with `retry`, even a fact from `require`"
    (is (accepted? "function f(n: Integer): Integer
  require negative: n <= 0
  do
    result := percent(1, n)
  rescue
    n := 7
    retry
  end"))
    (is (accepted? "function f(n: Integer) do if n <= 0 then do print(percent(1, n)) rescue n := 7 retry end end end")))
  (testing "4. for a variable a closure assigns: any call may run it"
    (is (accepted? "function f(n: Integer) require neg: n <= 0 do let h := fn () do n := 5 end h() print(percent(1, n)) end"))
    (is (accepted? "function f(n: Integer) do let h := fn () do n := 5 end if n <= 0 then h() print(percent(1, n)) end end")))
  (testing "4. and inside a closure or spawn body, which may run later"
    (is (accepted? "function f(n: Integer) require neg: n <= 0 do let h := fn () do print(percent(1, n)) end h() end")))
  (testing "5. for a new variable of the same name"
    (is (accepted? "function f(n: Integer) do if n <= 0 then let n := 5 print(percent(1, n)) end end"))
    (is (accepted? "function f(n: Integer) do if n <= 0 then do let n := 5 print(percent(1, n)) end end end")))
  (testing "6. never for a field"
    (is (accepted? "class C feature n: Integer
  g do if n <= 0 then print(percent(1, n)) end end
end"))))

(deftest let-values-are-not-used
  (is (accepted? "let d := 0\nprint(percent(10, d))"))
  (is (accepted? "function f() do let d := -3 print(percent(1, d)) end")))

(deftest unreachable-code-gives-no-errors
  (is (accepted? "function f(n: Integer) do if n < 0 then if n > 5 then print(percent(1, n)) end end end"))
  (testing "but a constant is checked there as everywhere"
    (is (rejected? "function f(n: Integer) do if n < 0 then if n > 5 then print(percent(1, 0)) end end end"))))

(deftest a-method-call-is-not-rejected
  (testing "an override may accept more than the declared class"
    (is (accepted? "class C feature f(x: Integer) require pos: x > 0 do end end
function g(c: C, n: Integer) require neg: n < 0 do c.f(n) end"))))

(deftest range-messages
  (testing "a constant, and a variable of the parameter's own name"
    (is (= ["This call to f can never meet its precondition `ordered` (a < b), since a is 0 and b is 0 or less here. The call would always fail."]
           (type-check-errors "function f(a, b: Integer) require ordered: a < b do end
function g(b: Integer) require neg: b <= 0 do f(0, b) end"))))
  (testing "a range with two ends"
    (is (some #(str/includes? % "since whole is n, which is from -5 to -1 here")
              (type-check-errors (str percent "function f(n: Integer) do if n < 0 and n >= -5 then print(percent(1, n)) end end"))))))

(deftest skip-contracts-turns-range-errors-off
  (let [code (str percent "function f(n: Integer) require neg: n <= 0 do print(percent(1, n)) end")]
    (is (not (:success (tc/type-check (p/ast code)))))
    (is (:success (tc/type-check (p/ast code) {:skip-contracts? true})))))

;; ---------------------------------------------------------------------------
;; Step 3b's facts make errors too (all but a `let`'s value, which is only
;; for `nex verify`)

(deftest the-facts-of-step-3b-make-errors
  (testing "the code after a guard"
    (is (rejected? "function report(total, count: Integer)
do
  if count > 0 then raise \"has items\" end
  print(percent(total, count))
end
")))
  (testing "after a loop"
    (is (rejected? "function report(total, count: Integer)
do
  from until count <= 0 do count := count - 1 end
  print(percent(total, count))
end
")))
  (testing "an excluded value"
    (is (= ["This call to zero_only can never meet its precondition `zero` (n = 0), since n is any Integer except 0 here. The call would always fail."]
           (type-check-errors "function zero_only(n: Integer): Integer
require
  zero: n = 0
do
  result := n
end
function f(n: Integer)
do
  if n /= 0 then print(zero_only(n)) end
end
"))))
  (testing "a refinement type"
    (is (rejected? "declare type Quantity = Integer where n: n > 0
function nothing(n: Integer): Integer
require
  none: n <= 0
do
  result := n
end
function f(q: Quantity) do print(nothing(q)) end
")))
  (testing "but not a `let`'s value"
    (is (accepted? "let d := 0
print(percent(10, d))
"))))
