(ns nex.contract-routine-test
  "Every contract violation names, as :routine, the routine the broken clause
   belongs to: \"Class.name\", the class being the one that declares the
   routine and named without generic arguments; a free function by its own
   name; a closure by the routine that made it. A class invariant is named by
   the routine on whose entry or exit it was checked. Code outside any
   routine has no :routine. Both backends agree, so a tool that drives calls
   can tell a precondition of the routine it called from one that routine
   broke further in."
  (:require [clojure.test :refer [deftest is testing]]
            [nex.eval :as e]))

(def ^:private backends [{} {:interpret? true}])

(defn- error-data
  "ex-data of the first exception in E's cause chain that has any."
  [e]
  (some ex-data (take-while some? (iterate #(.getCause ^Throwable %) e))))

(defn- violation
  "The ex-data of the violation running CODE with OPTS raises, or nil."
  [code opts]
  (let [f (java.io.File/createTempFile "contract_routine" ".nex")]
    (try
      (spit f code)
      (binding [*out* (java.io.StringWriter.)]
        (try (e/eval-file (.getPath f) opts) nil
             (catch Exception ex (error-data ex))))
      (finally (.delete f)))))

(defn- names-routine
  "CODE breaks the clause LABEL, and both backends name ROUTINE (nil: none)
   as its routine, and ON-ENTRY-OF (nil: none) as the routine it was found
   broken on entry to."
  ([code label routine] (names-routine code label routine nil))
  ([code label routine on-entry-of]
   (doseq [opts backends]
     (let [data (violation code opts)]
       (is (some? data) (str "backend " opts ": expected a violation"))
       (when data
         (is (= label (:label data)) (str "backend " opts))
         (is (= routine (:routine data)) (str "backend " opts))
         (is (= on-entry-of (:on-entry-of data)) (str "backend " opts)))))))

(deftest precondition-and-postcondition-test
  (testing "the routine called"
    (names-routine "class A
feature
  f(x: Integer)
  require
    pos: x > 0
  do
  end
end
let a := create A
a.f(0)" "pos" "A.f")
    (names-routine "class A
feature
  n: Integer
  f
  do
    n := 1
  ensure
    two: n = 2
  end
end
let a := create A
a.f" "two" "A.f"))
  (testing "a precondition broken further in is the inner routine's"
    (names-routine "class B
feature
  g(x: Integer)
  require
    pos: x > 0
  do
  end
end
class A
feature
  f
  do
    let b := create B
    b.g(0)
  end
end
let a := create A
a.f" "pos" "B.g"))
  (testing "a built-in routine's precondition"
    (names-routine "class A
feature
  f
  do
    let m: Map[String, Integer] := {}
    print(m.get(\"k\"))
  end
end
let a := create A
a.f" "key_must_exist" "Map.get")))

(deftest class-invariant-test
  (testing "on exit"
    (names-routine "class A
feature
  n: Integer
  f
  do
    n := -1
  end
invariant
  nonneg: n >= 0
end
let a := create A
a.f" "nonneg" "A.f"))
  (testing "on entry, after a call back into the object mid-update"
    (names-routine "class Account
create
  make
  do
    balance := 0
    logged := 0
  end
feature
  balance: Integer
  logged: Integer
  deposit(v: Integer, a: Auditor)
  do
    balance := balance + v
    a.on(this)
    logged := logged + v
  end
  statement: String
  do
    result := balance.to_string
  end
invariant
  consistent: balance = logged
end
class Auditor
feature
  on(a: Account)
  do
    print(a.statement)
  end
end
let acc: Account := create Account.make
acc.deposit(10, create Auditor)" "consistent" "Account.statement" "Account.statement"))
  (testing "after the constructor; none after `create` without one"
    (names-routine "class A
create
  make(x: Integer)
  do
    n := x
  end
feature
  n: Integer
invariant
  pos: n > 0
end
let a := create A.make(0)" "pos" "A.make")
    (names-routine "class A
feature
  n: Integer
invariant
  pos: n > 0
end
let a := create A" "pos" nil)))

(def ^:private base
  "class Base
create
  make(x: Integer)
  require
    pos: x > 0
  do
    n := x
  end
feature
  n: Integer
  balance: Integer
  logged: Integer
  f
  do
    n := 1
  ensure
    two: n = 2
  end
  deposit(v: Integer, a: Auditor)
  do
    balance := balance + v
    a.on(this)
    logged := logged + v
  end
  statement: String
  do
    result := balance.to_string
  end
invariant
  consistent: balance = logged
end

class Heir
inherit Base
feature
  m: Integer
end

class Auditor
feature
  on(a: Base)
  do
    print(a.statement)
  end
end
")

(deftest inherited-routine-test
  (testing "named by the class that declares it"
    (names-routine (str base "let h := create Heir.make(1)\nh.f") "two" "Base.f")
    (names-routine (str base "let zero := 0\nlet h := create Heir.make(zero)") "pos" "Base.make"))
  (testing "on entry: :on-entry-of names the object's class"
    (names-routine (str base "let h: Heir := create Heir.make(1)\nh.deposit(10, create Auditor)")
                   "consistent" "Base.statement" "Heir.statement")))

(deftest generic-class-test
  (names-routine "class Box [G]
create
  make
  do
    items := []
  end
feature
  items: Array[G]
  first: G
  require
    some: items.length > 0
  do
    result := items.get(0)
  end
end
let b: Box[Integer] := create Box[Integer].make
print(b.first)" "some" "Box.first"))

(deftest body-clauses-test
  (testing "an `assert`, a loop invariant and a loop variant are the routine's"
    (names-routine "class A
feature
  f
  do
    assert never: 1 = 2
  end
end
let a := create A
a.f" "never" "A.f")
    (names-routine "class A
feature
  f
  do
    from
      let i := 0
    invariant
      small: i < 2
    until
      i = 5
    do
      i := i + 1
    end
  end
end
let a := create A
a.f" "small" "A.f")
    (doseq [opts backends]
      (is (= "A.f" (:routine (violation "class A
feature
  f
  do
    from
      let i := 0
    variant
      3 - i
    until
      i = 5
    do
      i := i + 1
    end
  end
end
let a := create A
a.f" opts)))
          (str "backend " opts))))
  (testing "outside any routine, none"
    (names-routine "assert never: 1 = 2" "never" nil)))

(deftest function-and-closure-test
  (testing "a free function, by its own name"
    (names-routine "function half(x: Integer): Integer
require
  even: x % 2 = 0
do
  result := x / 2
end
let three := 3
print(half(three))" "even" "half"))
  (testing "a closure, by the routine that made it"
    (names-routine "class A
feature
  n: Integer
  f
  do
    let g := fn (x: Integer): Integer do
      assert above: x > n
      result := x
    end
    print(g(0))
  end
end
let a := create A
a.f" "above" "A.f")
    (names-routine "function k(y: Integer): Integer
do
  let g := fn (x: Integer): Integer do
    assert above: x > y
    result := x
  end
  result := g(0)
end
print(k(1))" "above" "k"))
  (testing "a closure made outside any routine, none"
    (names-routine "let g := fn (x: Integer): Integer do
  assert pos: x > 0
  result := x
end
print(g(0))" "pos" nil)))
