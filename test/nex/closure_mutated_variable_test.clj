(ns nex.closure-mutated-variable-test
  "A variable that a closure or `spawn` body uses, and that anything assigns,
   is one variable: the closure and the code around it see each other's
   assignments. The compiled backend copies a closure's captures into it, so
   such a variable is kept in a box (\"Shared mutable captures\" in nex.lower).

   Only a `let` directly in a routine used to be boxed, and only if nothing
   else in the routine had its name. A parameter, or a `let` in a branch, a
   loop or a closure, failed to compile (\"Unable to infer expression type
   during lowering\") or, worse, gave the value it had before the assignment.

   Every case runs on both backends, which must agree."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [nex.eval :as e]))

(defn- both
  "Printed output of CODE, asserted identical on both backends, and returned
   as the compiled backend's output (a vector of lines)."
  [code]
  (let [f (java.io.File/createTempFile "closure_mutated_variable" ".nex")
        run (fn [opts] (str/split-lines (str/trim-newline (with-out-str (e/eval-file (.getPath f) opts)))))]
    (try
      (spit f code)
      (let [compiled (run {})]
        (is (= (run {:interpret? true}) compiled) "compiled and interpreted output must agree")
        compiled)
      (finally (.delete f)))))

(deftest parameter-assigned-in-a-closure-test
  ;; a parameter is a variable like any other
  (testing "of a free function"
    (is (= ["3"]
           (both "function h(n: Integer) do
  function g() do n := n + 1 end
  g()
  g()
  print(n)
end
h(1)"))))
  (testing "of a method"
    (is (= ["3"]
           (both "class A
feature
  h(n: Integer) do
    let g := fn () do n := n + 1 end
    g() g()
    print(n)
  end
end
(create A).h(1)"))))
  (testing "of a constructor"
    (is (= ["3"]
           (both "class A
feature
  v: Integer
create
  make(n: Integer) do
    let g := fn () do n := n + 1 end
    g() g()
    v := n
  end
end
print((create A.make(1)).v)"))))
  (testing "of a closure"
    (is (= ["8"]
           (both "let f := fn (n: Integer) do
  let g := fn () do n := 8 end
  g()
  print(n)
end
f(1)"))))
  (testing "of a generic function"
    (is (= ["\"b\""]
           (both "function h[T](x, y: T): T do
  let g := fn () do x := y end
  g()
  result := x
end
print(h[String](\"a\", \"b\"))"))))
  (testing "two of them"
    (is (= ["21"]
           (both "function h(a, b: Integer): Integer do
  let swap := fn () do let t := a a := b b := t end
  swap()
  result := a * 10 + b
end
print(h(1, 2))"))))
  (testing "in a spawn"
    (is (= ["9"]
           (both "function h(n: Integer) do
  let t := spawn do n := 9 end
  t.await
  print(n)
end
h(1)"))))
  (testing "assigned outside the closure that reads it"
    (is (= ["7"]
           (both "function h(n: Integer) do
  let peek := fn (): Integer do result := n end
  n := 7
  print(peek())
end
h(1)"))))
  (testing "of every kind of type"
    (is (= ["\"1.5 a! false z [9] 7 2 93\""]
           (both "function h(r: Real, s: String, b: Boolean, c: Char, xs: Array[Integer], i: Integer32, o: ?String): String do
  let g := fn () do
    r := r + 0.5
    s := s + \"!\"
    b := not b
    c := #z
    xs := [9]
    i := 7i32
    o := \"set\"
  end
  g()
  result := r + \" \" + s + \" \" + b + \" \" + c + \" \" + xs + \" \" + i + \" \" + s.length + \" \" + xs.get(0)
  if ?o as v then result := result + v.length end
end
print(h(1.0, \"a\", true, #a, [1], 3i32, nil))"))))
  (testing "holding a function, which is then called"
    (is (= ["1063" "12"]
           (both "let xs := [3, 1, 2]
function total(acc: Integer, xs: Array[Integer]): Integer do
  let ys := xs.map(fn (x: Integer): Integer do
    acc := acc + x
    result := acc
  end)
  result := acc * 10 + ys.length
end
print(total(100, xs))
function fnparam(f: Function(): Integer): Integer do
  let swap := fn () do f := fn (): Integer do result := 2 end end
  result := f()
  swap()
  result := result * 10 + f()
end
print(fnparam(fn (): Integer do result := 1 end))"))))
  (testing "through two levels of closure"
    (is (= ["12" "22" "67"]
           (both "function h(n: Integer): Integer do
  let outer := fn (m: Integer) do
    let inner := fn () do
      m := m + 1
      n := n + m
    end
    inner()
    inner()
    print(m)
  end
  outer(10)
  outer(20)
  result := n
end
print(h(1))")))))

(deftest parameter-in-contract-and-rescue-test
  ;; the rest of the routine sees what the closure assigned
  (testing "the postcondition"
    (is (= ["50"]
           (both "function h(n: Integer): Integer do
  let g := fn () do n := 50 end
  g()
  result := n
ensure
  seen: n = 50 and result = n
end
print(h(1))"))))
  (testing "an inherited postcondition, and a super call"
    (is (= ["3" "8" "Precondition violation: pos"]
           (both "class A
feature
  f(n: Integer): Integer
  require pos: n > 0
  do
    let g := fn () do n := n * 2 end
    g()
    result := n
  ensure doubled: result = n
  end
end
class B
inherit A
feature
  f(n: Integer): Integer
  do
    let g := fn () do n := n * 3 end
    g()
    result := n + super.f(n) - super.f(n)
  ensure more: n >= 3
  end
invariant
  ok: true
end
let a: A := create B
print(a.f(1))
print((create A).f(4))
do print(a.f(0)) rescue print(exception) end"))))
  (testing "a closure's own contract"
    (is (= ["2" "Precondition violation: pos"]
           (both "let f := fn (n: Integer): Integer
  require pos: n > 0
  do
    let g := fn () do n := n + 1 end
    g()
    result := n
  ensure up: result = n
  end
print(f(1))
do print(f(0)) rescue print(exception) end"))))
  (testing "the rescue, and the body it retries"
    (is (= ["\"rescue sees 1\"" "\"rescue sees 2\"" "\"rescue sees 3\"" "4"]
           (both "function h(n: Integer): Integer do
  let g := fn () do n := n + 1 end
  g()
  if n < 4 then raise \"again\" end
  result := n
rescue
  print(\"rescue sees \" + n)
  retry
end
print(h(0))"))))
  (testing "a closure made in the rescue"
    (is (= ["6"]
           (both "function h(n: Integer): Integer do
  raise \"x\"
rescue
  let g := fn () do n := n + 1 end
  g()
  result := n
end
print(h(5))"))))
  (testing "the postcondition after a rescue"
    (is (= ["\"rescued 11\"" "100"]
           (both "function h(n: Integer): Integer do
  let g := fn () do n := n + 10 end
  g()
  if n > 5 then raise \"x\" end
  result := n
ensure
  big: result = 100 and n = 11
rescue
  print(\"rescued \" + n)
  result := 100
end
print(h(1))"))))
  (testing "a constructor that retries"
    (is (= ["3" "4"]
           (both "class P
feature v: Integer
create make(n: Integer) do v := n end
end
class C
inherit P
feature w: Integer
create make(n: Integer) do
    let g := fn () do n := n + 1 end
    P.make(n)
    g()
    if n < 4 then raise \"more\" end
    w := n
  rescue
    retry
  end
end
let c := create C.make(1)
print(c.v)
print(c.w)")))))

(deftest let-in-any-block-test
  ;; a `let` is shared wherever it is declared
  (testing "in a branch"
    (is (= ["8"]
           (both "function h(b: Boolean) do
  if b then
    let n := 0
    let g := fn () do n := 8 end
    g()
    print(n)
  end
end
h(true)"))))
  (testing "in a loop's body, a new one each time round"
    (is (= ["10" "11"]
           (both "function h() do
  from let i := 0 until i = 2 do
    let n := i
    let g := fn () do n := n + 10 end
    g()
    print(n)
    i := i + 1
  end
end
h()"))))
  (testing "in an across, and kept by a closure that outlives it"
    (is (= ["12" "22" "32"]
           (both "let fs: Array[Function(): Integer] := []
across [1, 2, 3] as x do
  let y := x * 10
  let inc := fn (): Integer do y := y + 1 result := y end
  inc()
  fs.add(inc)
end
across fs as f do print(f()) end"))))
  (testing "in a closure"
    (is (= ["8"]
           (both "function h() do
  let f := fn () do
    let n := 0
    let g := fn () do n := 8 end
    g()
    print(n)
  end
  f()
end
h()"))))
  (testing "a field a match clause destructures"
    (is (= ["310" "3"]
           (both "union Shape
  Circle(r: Integer)
  Square(s: Integer)
end
function h(x: Shape, n: Integer): Integer do
  match x of
    Circle(r) then do
      let bump := fn () do
        r := r + 1
        n := n + r
      end
      bump()
      bump()
      result := r * 100 + n
    end
    Square as q then result := q.s
  end
end
print(h(create Circle.make(1), 5))
print(h(create Square.make(3), 5))"))))
  (testing "read in the rescue"
    (is (= ["4" "4"]
           (both "function h(): Integer do
  let n := 0
  let g := fn () do n := n + 4 end
  g()
  if n > 0 then raise \"x\" end
rescue
  print(n)
  result := n
end
print(h())"))))
  (testing "read in the postcondition"
    (is (= ["4"]
           (both "function h(): Integer do
  let n := 0
  let g := fn () do n := n + 4 end
  g()
  result := n
ensure
  same: result = n
end
print(h())")))))

(deftest another-variable-of-the-same-name-test
  ;; a name reused in an inner scope is a different variable
  (testing "a `let` in a nested block"
    (is (= ["5" "8"]
           (both "function h() do
  let n := 0
  let g := fn () do n := 8 end
  g()
  do let n := 5 print(n) end
  print(n)
end
h()"))))
  (testing "a closure's parameter"
    (is (= ["6" "8"]
           (both "function h(n: Integer) do
  let g := fn () do n := 8 end
  let k := fn (n: Integer): Integer do result := n * 2 end
  g()
  print(k(3))
  print(n)
end
h(1)")))))

(deftest use-of-a-shared-variable-test
  ;; every way of using a variable goes through its box
  (testing "a call on it"
    (is (= ["3"]
           (both "let s := \"a\"
let g := fn () do s := \"bcd\" end
g()
print(s.length)"))))
  (testing "a call on it where a nil check narrows it"
    (is (= ["0" "true"]
           (both "class P feature x: Integer end
function h(d: ?P) do
  let peek := fn (): Boolean do result := d = nil end
  if d /= nil then print(d.x) end
  d := nil
  print(peek())
end
h(create P)"))))
  (testing "a call of the function it holds"
    (is (= ["2"]
           (both "let f := fn (): Integer do result := 1 end
let g := fn () do f := fn (): Integer do result := 2 end end
g()
print(f())"))))
  (testing "a top-level variable read by functions and classes"
    (is (= ["5" "\"field:\"" "10" "7" "77" "1"]
           (both "let k := 0
let name := \"g\"
let g := fn () do
  k := k + 5
  name := \"changed\"
end
class A
feature
  name: String
  show() do print(k) end
  who(): String do result := \"field:\" + name end
  deep(): Integer do
    let f := fn (): Integer do result := k * 2 end
    result := f()
  end
end
function len(): Integer do result := name.length end
function own(k: Integer): Integer do result := k end
g()
let a := create A
a.show
print(a.who)
print(a.deep)
print(len())
print(own(77))
k := 1
a.show")))))
