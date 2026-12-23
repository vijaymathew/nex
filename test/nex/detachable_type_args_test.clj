(ns nex.detachable-type-args-test
  "A type argument's `?` is part of it: an Array[?String] is not an
   Array[String], whose elements are never nil, nor the other way round,
   since `put(nil)` on the first would put nil in the second. Type
   arguments are invariant, as Box[Dog] is not a Box[Animal].

   The checker removed every `?` inside a type along with its own
   (attachable-type), so all of these passed, and a nil element could be
   used as a String. Now only the type's own `?` goes: narrowing a
   ?Array[?String] gives an Array[?String]."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nex.parser :as p]
            [nex.typechecker :as tc]))

(defn- errors
  "The type errors of CODE, or [] when it checks."
  [code]
  (mapv :message (:errors (tc/type-check (p/ast code)))))

(defn- refused? [code message]
  (boolean (some #(str/includes? % message) (errors code))))

(def ^:private box
  "class Box[T]
create
  make(v: T)
  do
    item := v
  end
feature
  item: T
end
")

(deftest a-detachable-argument-is-another-type
  (doseq [[what code message]
          [["Array[?String] as Array[String]"
            "let a: Array[?String] := [nil]\nlet b: Array[String] := a\n"
            "Cannot assign Array[?String] to variable 'b' of type Array[String]"]
           ["Array[String] as Array[?String]"
            "let a: Array[String] := [\"x\"]\nlet b: Array[?String] := a\n"
            "Cannot assign Array[String] to variable 'b' of type Array[?String]"]
           ["a Map's value type"
            "let m: Map[String, ?Integer] := {\"a\": nil}\nlet n: Map[String, Integer] := m\n"
            "Cannot assign Map[String, ?Integer] to variable 'n' of type Map[String, Integer]"]
           ["a Task's result"
            "let s: ?String := nil\nlet t: Task[String] := spawn do\n  result := s\nend\n"
            "Cannot assign Task[?String] to variable 't' of type Task[String]"]
           ["a class of the program's"
            (str box "let s: ?String := nil\nlet b: Box[?String] := create Box[?String].make(s)\nlet c: Box[String] := b\n")
            "Cannot assign Box[?String] to variable 'c' of type Box[String]"]
           ["an argument"
            "function f(xs: Array[String]): Integer\ndo\n  result := xs.length\nend\nlet a: Array[?String] := [nil]\nprint(f(a))\n"
            "Argument `xs` of `f` should be Array[String], but got Array[?String]"]
           ["a type argument's own argument"
            "let a: Array[Array[?String]] := [[nil]]\nlet b: Array[Array[String]] := a\n"
            "Cannot assign Array[Array[?String]] to variable 'b' of type Array[Array[String]]"]]]
    (testing what
      (is (refused? code message)))))

(deftest narrowing-keeps-the-arguments-detachable
  (testing "a ?Array[?String] that is not nil is an Array[?String]"
    (is (= [] (errors "let a: ?Array[?String] := [nil]
if a /= nil then
  let b: Array[?String] := a
  print(b.length)
end
")))
    (is (refused? "let a: ?Array[?String] := [nil]
if a /= nil then
  let b: Array[String] := a
end
" "Cannot assign Array[?String] to variable 'b' of type Array[String]")))
  (testing "a ?Array[Integer] that is not nil is an Array[Integer]"
    (is (= [] (errors "let a: ?Array[Integer] := [1]
if a /= nil then
  let b: Array[Integer] := a
  print(b.get(0) + 1)
end
"))))
  (testing "a ?Function(x: ?String) that is not nil still takes nil"
    (is (= [] (errors "let f: ?Function(x: ?String): Integer := fn (x: ?String): Integer do result := 0 end
if f /= nil then
  print(f(nil))
  let g: Function(x: ?String): Integer := f
  print(g(nil))
  let h := f
  print(h(nil))
end
")))))

(deftest what-was-allowed-still-is
  (doseq [[what code]
          [["the same arguments"
            "let a: Array[?String] := [nil, \"x\"]\nlet b: Array[?String] := a\nprint(b.length)\n"]
           ["a literal of attached elements as detachable ones"
            "let a: Array[?String] := [\"x\"]\nprint(a.length)\n"]
           ["elements narrowed one by one"
            "let xs: Array[?String] := [\"a\", nil]\nacross xs as x do\n  if x /= nil then\n    print(x.length)\n  end\nend\n"]
           ["a function that takes nil where one that does not is wanted"
            "let g: Function(x: ?String): Integer := fn (x: ?String): Integer do result := 0 end\nlet h: Function(x: String): Integer := g\nprint(h(\"a\"))\n"]
           ["a Task[?String]"
            "let s: ?String := \"q\"\nlet t: Task[?String] := spawn do\n  result := s\nend\nlet r: ?String := t.await\nprint(r)\n"]]]
    (testing what
      (is (= [] (errors code))))))
