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

(deftest unsupported-parameter-types-are-not-checked
  (testing "a Real parameter"
    (is (type-checks? "function f(r: Real) require pos: r > 0.0 do end\nf(-1.0)")))
  (testing "a String parameter"
    (is (type-checks? "function f(s: String) require some: s.length > 0 do end\nf(\"\")"))))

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
