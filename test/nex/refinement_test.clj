(ns nex.refinement-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nex.eval :as e]
            [nex.parser :as p]
            [nex.repl :as repl]
            [nex.interpreter :as interp]
            [nex.typechecker :as tc]))

;; Refinement types (`declare type X = Base where n: <pred>`) register as an
;; alias to Base for type checking and inject a predicate check at every
;; narrowing site (let / parameter / return). These tests drive the injected
;; checks through the tree-walking interpreter.

(defn- run
  "Evaluate a whole program, returning its printed output."
  [code]
  (let [ast (p/ast code)
        ctx (interp/make-context)]
    (interp/eval-node ctx ast)
    @(:output ctx)))

(defn- violates?
  "True if running the program raises a refinement violation."
  [code]
  (try
    (run code)
    false
    (catch clojure.lang.ExceptionInfo e
      (boolean (re-find #"Refinement" (str (ex-message e)))))))

(deftest refinement-valid-let-passes
  (testing "a value satisfying the predicate binds without error"
    (is (= ["6"]
           (run "declare type Quantity = Integer where n: n > 0
let q: Quantity := 5
print(q + 1)")))))

(deftest refinement-bad-let-raises
  (testing "a let that violates the predicate raises"
    (is (violates? "declare type Quantity = Integer where n: n > 0
let q: Quantity := -3
print(q)"))))

(deftest refinement-widening-is-free
  (testing "using a refinement where its base is wanted needs no check and no wrapper"
    (is (= ["13"]
           (run "declare type Quantity = Integer where n: n > 0
let q: Quantity := 3
let total: Integer := q + 10
print(total)")))))

(deftest refinement-parameter-checked-at-boundary
  (testing "passing a base value that violates the predicate raises at entry"
    (is (violates? "declare type Quantity = Integer where n: n > 0
function use(x: Quantity): Integer do result := x end
let bad: Integer := 0
print(use(bad))"))
    (is (= ["7"]
           (run "declare type Quantity = Integer where n: n > 0
function use(x: Quantity): Integer do result := x end
let ok: Integer := 7
print(use(ok))")))))

(deftest refinement-return-checked
  (testing "returning a value that violates the predicate raises"
    (is (violates? "declare type Quantity = Integer where n: n > 0
function make_bad(): Quantity do result := -1 end
print(make_bad())"))))

(deftest refinement-field-assignment-checked-via-this
  (testing "assigning a value that violates the predicate to a refinement-typed
            field via `this.field := v` raises"
    (is (violates? "declare type Quantity = Integer where n: n > 0
class Box
  create make(v: Integer) do this.q := v end
  feature q: Quantity
end
print(create Box.make(-5).q)"))
    (is (= ["7"]
           (run "declare type Quantity = Integer where n: n > 0
class Box
  create make(v: Integer) do this.q := v end
  feature q: Quantity
end
print(create Box.make(7).q)")))))

(deftest refinement-field-assignment-checked-via-implicit-self
  (testing "assigning a value that violates the predicate to a refinement-typed
            field via bare `field := v` (implicit self) raises"
    (is (violates? "declare type Quantity = Integer where n: n > 0
class Box
  create make(v: Integer) do q := v end
  feature q: Quantity
end
print(create Box.make(-5).q)"))
    (is (= ["7"]
           (run "declare type Quantity = Integer where n: n > 0
class Box
  create make(v: Integer) do q := v end
  feature q: Quantity
end
print(create Box.make(7).q)")))))

(deftest refinement-field-check-ignores-shadowing-local
  (testing "a local that is not the refinement-typed field is never mistaken
            for a field write — only the later `this.q := v` is checked, and a
            local-only reassignment does not raise"
    (is (= ["5"]
           (run "declare type Quantity = Integer where n: n > 0
class Box
  create make(v: Integer) do
    let tmp := -100
    tmp := -200
    this.q := v
  end
  feature q: Quantity
end
print(create Box.make(5).q)")))))

(deftest refinement-nested-let-checked
  (testing "a refinement let nested inside a body is still checked"
    (is (violates? "declare type Quantity = Integer where n: n > 0
function f(x: Integer): Integer do
  result := 0
  if x < 100 then
    let q: Quantity := x
    result := q
  end
end
print(f(-5))"))))

(deftest refinement-compound-predicate
  (testing "predicates may use connectives and the base type's methods"
    (is (= ["42.5"]
           (run "declare type Percentage = Real where p: p >= 0.0 and p <= 100.0
let pct: Percentage := 42.5
print(pct)")))
    (is (violates? "declare type Percentage = Real where p: p >= 0.0 and p <= 100.0
let pct: Percentage := 150.0
print(pct)"))
    (is (violates? "declare type NonEmpty = String where s: s.length() > 0
let e: NonEmpty := \"\"
print(e)"))))

(deftest refinement-plain-alias-still-works
  (testing "declare type without a where is unchanged (structural alias, no checks)"
    (is (= ["7"]
           (run "declare type Count = Integer
let c: Count := -7
print(c * -1)")))))

(deftest where-as-member-name-alongside-a-refinement
  (testing "`where` stays usable as a member name alongside a refinement decl"
    (is (= ["3"]
           (run "declare type Quantity = Integer where n: n > 0
let s: Set[Integer] := #{1, 2}
let t: Set[Integer] := #{2, 3}
print(s.union(t).size())")))))

;; ─── Compiled backend: calling methods on a refinement-typed receiver ────────
;;
;; A refinement is an alias to its base plus checks at the narrowing sites; by
;; lowering time it is erased and the value simply *is* a String/Integer. The
;; compiled backend used to pick its dispatch strategy from the unresolved
;; declared type, and the refinement's name matches no class and no builtin —
;; so every method call on such a receiver died with "Unsupported target call
;; expression for lowering" and the program ran only under --interpret. Reading
;; the field without a call (`b.t`) always worked, which is what made this look
;; like a `to_string` problem rather than a dispatch one.
;;
;; Driven through `nex.eval/eval-file` — the same path `nex <file>` takes.

(defn- run-backend
  [code interpret?]
  (let [f (java.io.File/createTempFile "refinement" ".nex")]
    (try
      (spit f code)
      (let [out (with-out-str (e/eval-file (.getPath f) {:interpret? interpret?}))]
        (is (not (str/includes? out "falling back to the tree-walking interpreter"))
            (str "compiled backend declined this program:\n" out))
        (str/split-lines (str/trim-newline out)))
      (finally (.delete f)))))

(defn- both
  "Printed output of CODE, asserted identical on both backends, and returned."
  [code]
  (let [compiled (run-backend code false)
        interpreted (run-backend code true)]
    (is (= interpreted compiled) "compiled and interpreted output must agree")
    compiled))

;; A generic refinement applied to type arguments (`Pair[String]`) is an
;; annotation with type args, which refinement-for used to skip outright, so
;; none of its narrowing sites got a check: `let p: Pair[String] := ["only"]`
;; was silently accepted. The check now binds the predicate's binder at the
;; base specialized to those args (`Array[String]`).
(def ^:private generic-pair-prelude
  "declare type Pair[T] = Array[T] where a: a.length = 2
function swap(p: Pair[String]): Pair[String] do result := [p.get(1), p.get(0)] end
function bad_ret(): Pair[Integer] do result := [1] end
class Box
  create make(v: Pair[Integer]) do this.p := v end
  feature p: Pair[Integer]
  feature set(v: Array[Integer]) do p := v end
end
")

(deftest generic-refinement-narrowing-sites-are-checked
  (testing "let, parameter, return and field narrowing into Pair[X] test the predicate"
    (is (violates? (str generic-pair-prelude "let p: Pair[String] := [\"only\"]")) "let")
    (is (violates? (str generic-pair-prelude "print(swap([\"x\"]))")) "parameter")
    (is (violates? (str generic-pair-prelude "print(bad_ret())")) "return")
    (is (violates? (str generic-pair-prelude "let b := create Box.make([1, 2, 3])")) "constructor field")
    (is (violates? (str generic-pair-prelude "let b := create Box.make([1, 2])\nb.set([1])")) "field")))

(deftest generic-refinement-valid-values-pass-on-both-backends
  (testing "values satisfying a generic refinement's predicate flow through every site"
    (is (= ["[\"b\", \"a\"]" "[1, 2]" "[3, 4]"]
           (both (str generic-pair-prelude
                      "let ok: Pair[String] := [\"a\", \"b\"]
print(swap(ok))
let b := create Box.make([1, 2])
print(b.p)
b.set([3, 4])
print(b.p)"))))))

;; A refinement used as a type argument of a built-in generic class
;; (`Array[Quantity]`, `Map[String, Pair[String]]`, `Task[Quantity]`) is
;; checked wherever a value enters it: a storing feature (`add`, `set`,
;; `put`, `send`, `insert`, ...), a collection literal's elements, a `spawn`'s
;; result. Only the type checker can see those sites, so they are recorded
;; there (*refinement-sites*) and routed through a checking function the
;; walker generated (add-element-refinement-checkers) — on both backends.

(defn- violation-on
  "The error message running CODE raises on the given backend, or nil."
  [code interpret?]
  (let [f (java.io.File/createTempFile "refinement" ".nex")]
    (try
      (spit f code)
      (with-out-str (e/eval-file (.getPath f) {:interpret? interpret?}))
      nil
      (catch Exception ex (ex-message ex))
      (finally (.delete f)))))

(defn- violates-on-both?
  "True when CODE raises a violation of refinement RNAME on both backends."
  [rname code]
  (let [expected (str "Refinement " rname " violated")]
    (and (= expected (violation-on code false))
         (= expected (violation-on code true)))))

(def ^:private element-prelude
  "declare type Pair[T] = Array[T] where a: a.length = 2
declare type Q = Integer where n: n > 0
")

(deftest refinement-type-argument-storing-features-are-checked
  (testing "a feature storing an element into a refinement-typed slot checks it"
    (doseq [[rname body]
            [["Pair" "let ps: Array[Pair[String]] := [[\"a\", \"b\"]]\nps.add([\"f\"])"]
             ["Pair" "let ps: Array[Pair[String]] := [[\"a\", \"b\"]]\nps.set(0, [\"f\"])"]
             ["Q" "let xs: Array[Q] := [1]\nxs.add_at(0, -5)"]
             ["Q" "let m: Map[String, Q] := {\"a\": 1}\nm.put(\"b\", 0)"]
             ["Q" "let m: Map[Q, String] := {1: \"a\"}\nm.put(-1, \"b\")"]
             ["Q" "let s: Set[Q] := #{1}\ns.add(-2)"]
             ["Q" "let ch: Channel[Q] := create Channel[Q].with_capacity(4)\nch.send(-3)"]
             ["Q" "let ch: Channel[Q] := create Channel[Q].with_capacity(4)\nprint(ch.try_send(0))"]
             ["Q" "let h: Min_Heap[Q] := create Min_Heap.empty\nh.insert(0)"]]]
      (is (violates-on-both? rname (str element-prelude body)) body))))

(deftest refinement-type-argument-literals-and-spawn-are-checked
  (testing "collection literal elements, nested ones, and a spawn's result are checked"
    (doseq [[rname body]
            [["Pair" "let ps: Array[Pair[String]] := [[\"x\"]]"]
             ["Q" "let qs: Array[Array[Q]] := [[1], [0]]"]
             ["Q" "let m: Map[String, Q] := {\"a\": -1}"]
             ["Q" "let s: Set[Q] := #{1, -1}"]
             ["Q" "let t: Task[Q] := spawn do result := -4 end\nprint(t.await)"]]]
      (is (violates-on-both? rname (str element-prelude body)) body))))

(deftest refinement-type-argument-valid-values-pass
  (testing "values satisfying the refinement are stored unchanged, and a lookup
            never raises, even for a value that could not be in the collection"
    (is (= ["[[\"x\", \"y\"], [\"c\", \"d\"]]" "false" "[5, 1, 2]"
            "{\"a\": 1, \"b\": 2}" "#{1, 2}" "3" "2" "4"]
           (both (str element-prelude
                      "let ps: Array[Pair[String]] := [[\"a\", \"b\"]]
ps.add([\"c\", \"d\"])
ps.set(0, [\"x\", \"y\"])
print(ps)
print(ps.contains([\"z\"]))
let qs: Array[Q] := [1]
qs.add(2)
qs.add_at(0, 5)
print(qs)
let m: Map[String, Q] := {\"a\": 1}
m.put(\"b\", 2)
print(m)
let s: Set[Q] := #{1}
s.add(2)
print(s)
let ch: Channel[Q] := create Channel[Q].with_capacity(4)
ch.send(3)
print(ch.receive)
let h: Min_Heap[Q] := create Min_Heap.empty
h.insert(2)
print(h.peek)
let t: Task[Q] := spawn do result := 4 end
print(t.await)"))))))

(def ^:private gap-prelude
  (str element-prelude
       "class Box[T]
  create make(v: T) do this.item := v end
  feature item: T
  feature set(v: T) do item := v end
  feature maybe(v: ?T) do end
  feature all(vs: Array[T]) do end
end
function total(qs: Array[Q]): Integer do result := qs.length end
function make_raw(): Array[Integer] do result := [1, 0] end
"))

;; A whole collection narrowed into a collection of refinements — by `let`,
;; assignment, argument or `result` — has every element checked
;; (nex.walker/checker-body); its static type said nothing about them.
(deftest whole-collection-narrowing-is-checked
  (testing "every element of a collection narrowed into a collection of refinements"
    (doseq [body ["let raw: Array[Integer] := [1, 0]\nlet qs: Array[Q] := raw"
                  "let qs: Array[Q] := [1]\nlet raw: Array[Integer] := [1, 0]\nqs := raw"
                  "let raw: Array[Integer] := [1, 0]\nprint(total(raw))"
                  "function f(): Array[Q] do result := make_raw() end\nprint(f())"
                  "let raw: Map[String, Integer] := {\"a\": 0}\nlet m: Map[String, Q] := raw"
                  "let raw: Map[Integer, String] := {0: \"a\"}\nlet m: Map[Q, String] := raw"
                  "let raw: Set[Integer] := #{0}\nlet s: Set[Q] := raw"
                  "let raw: Array[Array[Integer]] := [[1], [0]]\nlet qs: Array[Array[Q]] := raw"
                  "let raw: Atomic_Reference[Integer] := create Atomic_Reference[Integer].make(0)\nlet r: Atomic_Reference[Q] := raw"]]
      (is (violates-on-both? "Q" (str gap-prelude body)) body))))

;; A detachable refinement slot — `?Q` itself, an `Array[?Q]` element, or an
;; Atomic_Reference's value (its features take `?T`) — lets nil through and
;; checks anything else.
(deftest detachable-refinement-slots-are-checked
  (testing "a value that isn't nil is checked"
    (doseq [body ["let q: ?Q := -1"
                  "let opt: Array[?Q] := [nil, -1]"
                  "let opt: Array[?Q] := [nil]\nopt.add(-1)"
                  "let r: Atomic_Reference[Q] := create Atomic_Reference[Q].make(0)"
                  "let r: Atomic_Reference[Q] := create Atomic_Reference[Q].make(1)\nr.store(-1)"
                  "let r: Atomic_Reference[Q] := create Atomic_Reference[Q].make(1)\nprint(r.compare_and_set(1, 0))"]]
      (is (violates-on-both? "Q" (str gap-prelude body)) body))))

;; A user-defined generic class's `T` bound to a refinement narrows each
;; argument passed for a `T`-typed parameter, at the call.
(deftest user-generic-class-arguments-are-checked
  (testing "an argument for a parameter typed in the class's own type parameters"
    (doseq [[rname body]
            [["Q" "let b: Box[Q] := create Box[Q].make(0)"]
             ["Q" "let b: Box[Q] := create Box[Q].make(1)\nb.set(-1)"]
             ["Q" "let b: Box[Q] := create Box[Q].make(1)\nb.maybe(-1)"]
             ["Q" "let b: Box[Q] := create Box[Q].make(1)\nlet raw: Array[Integer] := [0]\nb.all(raw)"]
             ["Pair" "let bp: Box[Pair[String]] := create Box[Pair[String]].make([\"a\"])"]]]
      (is (violates-on-both? rname (str gap-prelude body)) body))))

;; A parameter typed as a refinement is checked as the routine starts, and
;; again whenever it is assigned, as a `let` of that type is. Its type used to
;; be expanded to the base as the routine was checked, so `q := q - 5` was
;; not seen as narrowing into `Q` and `take(3)` printed -2.
(deftest assigning-to-a-refinement-parameter-is-checked
  (testing "a value that does not satisfy it raises"
    (doseq [body ["function take(q: Q) do q := q - 5 print(q) end\ntake(3)"
                  "function take(q: ?Q) do q := 0 - 1 end\ntake(nil)"
                  "class K feature f(q: Q) do q := 0 - q end end\nlet k := create K\nk.f(3)"
                  "class K create make(q: Q) do q := q - 5 end end\nlet k := create K.make(3)"
                  "let f := fn (q: Q) do q := q - 5 end\nf(3)"]]
      (is (violates-on-both? "Q" (str element-prelude body)) body)))
  (testing "a value that satisfies it passes, and nil passes a detachable one"
    (is (= ["8" "true" "2"]
           (both (str element-prelude
                      "function take(q: Q): Q do q := q + 5 result := q end
print(take(3))
function opt(q: ?Q) do q := nil print(q = nil) end
opt(4)
let f := fn (q: Q) do q := q + 1 print(q) end
f(1)"))))))

(deftest refinement-gaps-valid-values-pass
  (testing "valid values pass every one of those sites, and nil passes a detachable one"
    (is (= ["2" "false" "2" "[1, 2]" "{\"b\": 2}" "[nil, 1, nil, 3]" "4"]
           (both (str gap-prelude
                      "let raw: Array[Integer] := [1, 2]
let qs: Array[Q] := raw
print(total(raw))
let m: Map[String, Q] := {\"a\": 1}
let raw_m: Map[String, Integer] := {\"b\": 2}
m := raw_m
let opt: Array[?Q] := [nil, 1]
opt.add(nil)
opt.add(3)
let r: Atomic_Reference[Q] := create Atomic_Reference[Q].make(1)
r.store(2)
r.store(nil)
print(r.compare_and_set(-1, 5))
let b: Box[Q] := create Box[Q].make(1)
b.set(2)
b.maybe(nil)
b.all([1, 2])
let q: ?Q := nil
q := 4
let bp: Box[Pair[String]] := create Box[Pair[String]].make([\"a\", \"b\"])
print(b.item)
print(qs)
print(m)
print(opt)
print(q)"))))))

;; The functions generated to check a refinement slot are the walker's, not
;; the reader's: an error raised in one is reported at the line that handed
;; it the value (nex.eval/generated-check-frame?), as an inline check at a
;; `let` is, never as `in __refine_check_Pair_String_`.
(defn- reported-error
  "What `nex` prints when CODE fails."
  [code]
  (let [f (java.io.File/createTempFile "refinement" ".nex")]
    (try
      (spit f code)
      (with-out-str (e/run-file (.getPath f) {}))
      (finally (.delete f)))))

(deftest generated-refinement-checks-are-not-shown-in-error-traces
  (testing "the trace starts at the reader's own line"
    (let [out (reported-error (str element-prelude
                                   "let ps: Array[Pair[String]] := [[\"a\", \"b\"]]\nps.add([\"f\"])"))]
      (is (str/includes? out "Error: Refinement Pair violated") out)
      (is (str/includes? out "  at line 4") out)
      (is (not (str/includes? out "__refine")) out)))
  (testing "inside a routine, the routine and its caller are shown"
    (let [out (reported-error (str element-prelude
                                   "function g(xs: Array[Q], v: Integer) do xs.add(v) end
let qs: Array[Q] := [1]
g(qs, 0)"))]
      (is (str/includes? out "  at line 3, in g") out)
      (is (str/includes? out "  called from line 5") out)
      (is (not (str/includes? out "__refine")) out)))
  (testing "a spawn body is named as such"
    (let [out (reported-error (str element-prelude
                                   "let t: Task[Q] := spawn do result := -4 end\nprint(t.await)"))]
      (is (str/includes? out "in a spawn body") out)
      (is (not (str/includes? out "AnonymousSpawn")) out)
      (is (not (str/includes? out "__refine")) out))))

;; A REPL line naming an alias runs on the interpreter, whose maps and sets
;; are its own portable structures; a compiled line using one afterwards
;; failed with a ClassCastException ("a value was not of the expected
;; type"). They are now turned into host collections as they reach the
;; compiled session (nex.types.runtime/nex-host-collections).
(deftest alias-typed-map-from-interpreted-repl-line-is-usable
  (doseq [typecheck? [false true]]
    (testing (str "maps and sets made by an alias-typed line, type checking " typecheck?)
      (let [ctx (repl/init-repl-context)
            out (try
                  (reset! repl/*type-checking-enabled* typecheck?)
                  (with-out-str
                    (doseq [l ["declare type C = Integer"
                               "let m: Map[String, C] := {\"a\": 1}"
                               "m.put(\"b\", 2)"
                               "m"
                               "let s: Set[C] := #{1}"
                               "s.add(2)"
                               "s"
                               "let nested: Array[Map[String, C]] := [{\"x\": 1}]"
                               "nested.get(0).put(\"y\", 2)"
                               "nested"]]
                      (repl/eval-code ctx l)))
                  (finally
                    (reset! repl/*type-checking-enabled* false)
                    (reset! repl/*repl-var-types* {})))]
        (is (not (str/includes? out "Error")) out)
        (is (str/includes? out "{\"a\": 1, \"b\": 2}") out)
        (is (str/includes? out "#{1, 2}") out)
        (is (str/includes? out "[{\"x\": 1, \"y\": 2}]") out)))))

(deftest refinement-type-argument-in-later-repl-cells
  (testing "a collection declared on one REPL line is checked when stored into on a later one"
    (let [ctx (repl/init-repl-context)
          out (try
                (reset! repl/*type-checking-enabled* true)
                (with-out-str
                  (doseq [l ["declare type Pair[T] = Array[T] where a: a.length = 2"
                             "let ps: Array[Pair[String]] := [[\"a\", \"b\"]]"
                             "ps.add([\"c\", \"d\"])"
                             "ps.add([\"f\"])"
                             "ps"]]
                    (repl/eval-code ctx l)))
                (finally
                  (reset! repl/*type-checking-enabled* false)
                  (reset! repl/*repl-var-types* {})))]
      (is (str/includes? out "Array[Pair[String]] [[\"a\", \"b\"]]")
          "the declaring cell still echoes its value")
      (is (str/includes? out "Refinement Pair violated") out)
      (is (str/includes? out "[[\"a\", \"b\"], [\"c\", \"d\"]]") out)
      (is (not (str/includes? out "[\"f\"]]")) out))))

(deftest compiled-refinement-local-receiver
  (testing "base-type methods dispatch on a refinement-typed local"
    (is (= ["5" "\"TRK-1\"" "true"]
           (both "declare type Tid = String where s: s.length > 0
let t: Tid := \"TRK-1\"
print(t.length)
print(t.to_upper)
print(t.starts_with(\"TRK\"))")))))

(deftest compiled-refinement-field-receiver
  (testing "base-type methods dispatch on a refinement-typed field"
    ;; `to_string` on a String is the text itself (string_to_string_test),
    ;; which print then quotes as it does any String — the interpreter does the
    ;; same, which is the point of the test.
    (is (= ["5" "\"TRK-1\""]
           (both "declare type Tid = String where s: s.length > 0
class Shipment
  feature tracking: Tid
  create make(t: Tid) do tracking := t end
end
let s := create Shipment.make(\"TRK-1\")
print(s.tracking.length)
print(s.tracking.to_string)")))))

(deftest compiled-refinement-parameter-receiver
  (testing "base-type methods dispatch on a refinement-typed parameter"
    (is (= ["3"]
           (both "declare type NonEmpty = String where s: s.length > 0
function size_of(v: NonEmpty): Integer
do
  result := v.length
end
print(size_of(\"abc\"))")))))

(deftest compiled-refinement-numeric-receiver
  (testing "a refinement over a non-String base dispatches too"
    (is (= ["\"7\""]
           (both "declare type Quantity = Integer where n: n > 0
let q: Quantity := 7
print(q.to_string)")))))

;; Regression: nex.lower/infer-type-binary re-inferred a binary expression's
;; result type independently of the typechecker, without expanding refinement
;; aliases first. `Quantity * Percentage` (Integer/Real refinements) type-checked
;; fine as Real, but lowering computed it as Quantity (JVM :long) since neither
;; alias name read as numeric — leaving a genuine Real (:double) value under a
;; :long IR type, which the JVM emitter rejected with "Unsupported JVM stack
;; coercion" rather than silently truncating it.
(deftest compiled-refinement-mixed-numeric-arithmetic-promotes-to-real
  (testing "an Integer-refinement times a Real-refinement promotes to Real,
            not the left operand's refinement, so a later Integer-typed use
            of it (via .round) does not crash the compiled backend"
    (is (= ["8"]
           (both "declare type Quantity = Integer where n: n > 0
declare type Percentage = Real where p: p >= 0.0 and p <= 100.0
function cut_missing(total_qty: Quantity, percentage: Percentage): Quantity
do
  result := total_qty - (total_qty * percentage).round
end
print(cut_missing(10, 0.2))")))))

(deftest compiled-refinement-return-type-is-the-base-type
  (testing "the call's result type resolves through the alias, so it binds to the base type"
    ;; A wrong (or "Any") inferred return type here fails to verify rather than
    ;; producing a wrong answer, so this pins the inference, not just dispatch.
    (is (= ["6"]
           (both "declare type Tid = String where s: s.length > 0
let t: Tid := \"TRK-1\"
let n: Integer := t.length
print(n + 1)")))))

;; ─── Aliases and refinements in a runtime type test ──────────────────────────
;;
;; `convert` — and the `field: Type` patterns that desugar to it — tests a
;; *runtime* type. A `declare type` alias names no runtime type, so the test
;; silently never matched: `convert x to y: Count` took the else branch for
;; x = 5, and `Holds(content: Count)` fell straight through. Nothing warned,
;; because the checker sees Count as related to the value's type and accepts it.
;; Aliases are now resolved to their base before either backend sees the convert.
;;
;; A refinement cannot be resolved that way: a test against
;; `Quantity = Integer where n > 0` checking only `Integer` would silently
;; match -5. Definition 4.3/5.6: convert to a refinement tests the base type
;; *and* the predicate, yielding false (variable nil) when either fails. The
;; walker routes the value through a synthetic checker, `__refine_Quantity`,
;; and tests its result against the base; the typechecker still sees the
;; target as `Quantity`. (This used to be rejected outright.)

(defn- type-error-message [code]
  (let [result (tc/type-check (p/ast code))]
    (when-not (:success result)
      (str/join "\n" (map #(if (map? %) (or (:message %) (pr-str %)) (str %))
                          (:errors result))))))

;; expand-type-aliases dropped the `?` on an alias reference, so `?Q` expanded
;; to a plain, attached `Integer` and `let m: ?Q := nil` was rejected with
;; "Cannot assign Nil" — for plain aliases, refinements and generic ones alike.
(deftest detachable-alias-accepts-nil
  (testing "a `?Alias` variable can hold nil and later a value"
    (is (= ["nil" "[\"a\", \"b\"]" "nil" "5" "nil"]
           (both "declare type Pair[T] = Array[T] where a: a.length = 2
declare type Q = Integer where n: n > 0
declare type C = Integer
let m: ?Pair[String] := nil
print(m)
m := [\"a\", \"b\"]
print(m)
let q: ?Q := nil
print(q)
q := 5
print(q)
let c: ?C := nil
print(c)"))))
  (testing "the `?` is kept, so the value must still be checked for nil before use"
    (is (str/includes? (str (type-error-message "declare type Q = Integer where n: n > 0
let q: ?Q := nil
print(q + 1)"))
                       "?Integer")))
  (testing "an alias without `?` still rejects nil"
    (is (str/includes? (str (type-error-message "declare type C = Integer
let c: C := nil"))
                       "Cannot assign Nil"))))

(deftest plain-alias-resolves-in-a-convert
  (testing "convert to an alias tests the alias's base type"
    (is (= ["\"matched 5\""]
           (both "declare type Count = Integer
let x: Any := 5
if convert x to y: Count then
  print(\"matched \" + y.to_string)
else
  print(\"no match\")
end")))))

(deftest plain-alias-resolves-in-a-type-pattern
  (testing "a `field: Alias` pattern tests the alias's base type"
    ;; Before, this fell past the Count clause into the Integer one.
    (is (= ["\"a Count\"" "\"other\""]
           (both "declare type Count = Integer
union Box
  Holds(content: Any)
  Empty
end
function d(b: Box): String do
  result := \"?\"
  match b of
    Holds(content: Count) then result := \"a Count\"
    Holds(content)        then result := \"other\"
    Empty                 then result := \"empty\"
  end
end
print(d(create Holds.make(5)))
print(d(create Holds.make(\"hi\")))")))))

(deftest convert-to-a-refinement-tests-base-and-predicate
  (testing "true and bound for a satisfying value; false and nil for one that
            fails the predicate or is not the base type at all"
    (is (= ["\"ok 3\"" "\"rejected\"" "\"rejected\"" "5" "\"no\"" "\"no\""]
           (both "declare type Quantity = Integer where n: n > 0
function try(x: Integer): String do
  result := \"rejected\"
  if convert x to q: Quantity then
    result := \"ok \" + q.to_string
  end
end
print(try(3))
print(try(0))
print(try(-5))
let xs: Array[Any] := [5, \"five\", -1]
across xs as x do
  if convert x to q: Quantity then print(q) else print(\"no\") end
end")))))

(deftest convert-to-a-refinement-as-a-plain-expression
  (testing "outside a condition: the Boolean result, and the variable nil on failure"
    (is (= ["false" "nil" "true" "7"]
           (both "declare type Quantity = Integer where n: n > 0
let a := convert 0 to q: Quantity
print(a)
print(q)
let b := convert 7 to r: Quantity
print(b)
print(r)")))))

(deftest convert-to-a-refinement-binds-the-refinement-type
  (testing "the bound variable is a Quantity: it passes to a Quantity parameter"
    (is (= ["42"]
           (both "declare type Quantity = Integer where n: n > 0
function need(q: Quantity): Integer do
  result := q * 2
end
let v: Any := 21
if convert v to q: Quantity then print(need(q)) end")))))

(deftest convert-to-a-refinement-still-requires-related-types
  (testing "a value whose type cannot be a Quantity is a compile-time error,
            not a convert that is always false"
    (let [msg (type-error-message "declare type Quantity = Integer where n: n > 0
print(convert \"abc\" to q: Quantity)")]
      (is (some? msg) "String to Quantity must be rejected")
      (is (re-find #"convert requires related types" (or msg "")) msg))))

(deftest convert-to-a-refinement-of-a-class
  (testing "a refinement of a user class runs its predicate on the object"
    (is (= ["10" "\"no\"" "\"no\""]
           (both "class Account
create
  make(b: Integer) do
    balance := b
  end
feature
  balance: Integer
end
declare type Funded = Account where a: a.balance > 0
let xs: Array[Any] := [create Account.make(10), create Account.make(0), \"acct\"]
across xs as x do
  if convert x to f: Funded then print(f.balance) else print(\"no\") end
end")))))

(deftest convert-to-a-refinement-whose-binder-collides-with-the-checker
  (testing "a predicate binder named like the checker's own parameter still works"
    (is (= ["true" "false"]
           (both "declare type Small = Integer where __refine_value__: __refine_value__ < 10
print(convert 3 to s: Small)
print(convert 30 to t: Small)")))))

(deftest refinement-in-a-field-pattern-tests-the-predicate
  (testing "type patterns desugar to convert, so `content: Quantity` tests the
            predicate too, and a failing value falls to the next clause"
    (is (= ["\"qty 4\"" "\"other\"" "\"other\""]
           (both "declare type Quantity = Integer where n: n > 0
union Box
  Holds(content: Any)
  Empty
end
function d(b: Box): String do
  match b of
    Holds(content: Quantity) then result := \"qty \" + content.to_string
    Holds(content)           then result := \"other\"
    Empty                    then result := \"empty\"
  end
end
print(d(create Holds.make(4)))
print(d(create Holds.make(-4)))
print(d(create Holds.make(\"x\")))")))))

(deftest refinement-still-checked-at-its-narrowing-sites
  (testing "a convert to a refinement does not disturb let/param/return checks"
    (is (violates? "declare type Quantity = Integer where n: n > 0
let q: Quantity := -3
print(q)"))
    (is (= ["5"] (both "declare type Quantity = Integer where n: n > 0
let q: Quantity := 5
print(q)")))))

(deftest alias-resolves-in-every-target-shape
  (testing "a plain, parameterized, or detachable alias all resolve"
    ;; The first pass at this only handled a bare name, so `?Count` still
    ;; silently never matched — the same bug, one shape short. `?Integer`
    ;; matched all along, so the gap was in alias resolution, not detachability.
    (is (= ["\"plain\"" "\"parameterized\"" "\"detachable\""]
           (both "declare type Count = Integer
declare type Ints = Array[Integer]
let a: Any := 5
if convert a to x: Count then print(\"plain\") else print(\"plain NO\") end
let b: Any := [1, 2]
if convert b to y: Ints then print(\"parameterized\") else print(\"parameterized NO\") end
let c: Any := 7
if convert c to z: ?Count then print(\"detachable\") else print(\"detachable NO\") end")))))

(deftest detachable-refinement-in-a-convert
  (testing "`?Quantity` as a convert target tests the predicate like the bare form"
    (is (= ["\"yes 5\"" "\"no\""]
           (both "declare type Quantity = Integer where n: n > 0
let a: Any := 5
if convert a to y: ?Quantity then print(\"yes \" + y.to_string) else print(\"no\") end
let b: Any := -5
if convert b to z: ?Quantity then print(\"yes\") else print(\"no\") end")))))

;; Refinement checks are injected at parse time, which sees only the current REPL
;; cell's `declare type`. A `let x: R := v` typed on a *later* line than its
;; `declare type R ... where` must still be checked — the REPL re-injects for
;; refinements declared in earlier cells. (Regression: previously such a binding
;; carried no check, so `let q: Quantity := -1` was silently accepted.)
(deftest refinement-from-earlier-repl-cell-is-enforced
  (testing "a refinement declared on a previous REPL line checks a later binding"
    (let [ctx (repl/init-repl-context)
          out (with-out-str
                (repl/eval-code ctx "declare type Quantity = Integer where n: n > 0")
                (repl/eval-code ctx "let bad: Quantity := -1")
                (repl/eval-code ctx "let zero: Quantity := 0")
                (repl/eval-code ctx "let ok: Quantity := 5")
                (repl/eval-code ctx "ok"))]
      (is (str/includes? out "Refinement Quantity violated")
          "a negative binding on a later line must be rejected")
      ;; The two invalid bindings each raise; the valid one is accepted and echoes.
      (is (= 2 (count (re-seq #"Refinement Quantity violated" out)))
          "both -1 and 0 must be rejected, 5 accepted")
      (is (str/includes? out "5")))))

(deftest convert-to-alias-from-earlier-repl-cell
  (testing "a convert to a refinement or plain alias declared on a previous REPL
            line tests the predicate / base type, rather than a class named after
            the alias (which never matched)"
    (let [ctx (repl/init-repl-context)
          out (with-out-str
                (repl/eval-code ctx "declare type Quantity = Integer where n: n > 0")
                (repl/eval-code ctx "declare type Count = Integer")
                (repl/eval-code ctx "print(convert 3 to a: Quantity)")
                (repl/eval-code ctx "print(convert 0 to b: Quantity)")
                (repl/eval-code ctx "let v: Any := 9")
                (repl/eval-code ctx "print(convert v to c: Count)"))
          printed (->> (str/split-lines out)
                       (map str/trim)
                       (filter #{"true" "false"}))]
      (is (= ["true" "false" "true"] printed) out))))

;; The REPL rewrites each recorded variable type through the session's aliases
;; (repl-alias-env). That env used to carry no generic-param lists, so
;; `Pair[String]` expanded to its raw body `Array[T]`, `ps` was recorded as
;; `Array[Array[T]]`, and the next line's `ps.add(["c", "d"])` failed with
;; "should be Array[T], but got Array[String]".
(deftest generic-refinement-alias-from-earlier-repl-cell
  (testing "a generic alias applied on an earlier REPL line keeps its type argument"
    (let [ctx (repl/init-repl-context)
          out (try
                (reset! repl/*type-checking-enabled* true)
                (with-out-str
                  (repl/eval-code ctx "declare type Pair[T] = Array[T] where a: a.length = 2")
                  (repl/eval-code ctx "let ps: Array[Pair[String]] := [[\"a\", \"b\"]]")
                  (repl/eval-code ctx "ps.add([\"c\", \"d\"])")
                  (repl/eval-code ctx "ps"))
                (finally
                  (reset! repl/*type-checking-enabled* false)
                  (reset! repl/*repl-var-types* {})))]
      (is (not (str/includes? out "Type error")) out)
      (is (str/includes? out "[[\"a\", \"b\"], [\"c\", \"d\"]]") out))))

;; `where` is matched the same way `alias` is (see operator_alias_test.clj):
;; a plain IDENTIFIER at the one position it means something, spelling checked
;; by the walker. That makes it usable everywhere else — local, field,
;; parameter, routine, member access — unlike `union`, which stays a member-
;; access-only soft keyword because no declaration rule accepts it.
(deftest where-is-a-soft-keyword
  (testing "`where` remains usable as an ordinary name — local, field, parameter,
            routine, and member access — so the refinement clause reserved nothing"
    (is (= ["6" "\"vj\"" "\"vijay\"" "true"]
           (run "declare type Quantity = Integer where n: n > 0
let q: Quantity := 5
print(q + 1)

class User
  feature
    where: String
    set_where(where: String) do
      this.where := where
    end
  create
    make(n: String) do where := n end
end

let where := \"vj\"
print(where)
let u := create User.make(\"v\")
u.set_where(\"vijay\")
print(u.where)
print(u.where = \"vijay\")")))))

(deftest a-misspelled-where-clause-is-reported-as-such
  (testing "since the grammar accepts any identifier there, the walker must name the typo"
    (is (thrown-with-msg?
         Exception #"Unexpected \"whree\""
         (p/ast "declare type Quantity = Integer whree n: n > 0")))))

;; ─── Refinements declared in an interned file ────────────────────────────────
;;
;; inject-refinement-checks (and resolve-convert-aliases's refinement
;; rejection) run once per file, at parse time — before `intern` has merged
;; anything in. A refinement declared in one file and narrowed (let/param/
;; return/field) or runtime-type-tested (`convert`) in a file that interns it
;; was therefore invisible to both passes: no check, no rejection, values
;; silently sailed through unchecked. nex.compiler.jvm.file/augment-ast-with-
;; interns now re-runs both passes on the intern-merged program.

(defn- write-lib-and-main!
  "tmp-dir/lib/units/Currency.nex := LIB-SRC, tmp-dir/main.nex :=
   `intern units/Currency\\n\\n` + MAIN-SRC — a path-qualified intern (the
   `lib/<path>/<file>` layout `find-intern-file` resolves relative to the
   entry file's own directory), not a bare one. Returns the main file."
  [lib-src main-src]
  (let [tmp-dir (io/file (System/getProperty "java.io.tmpdir")
                         (str "nex-cross-file-refinement-" (System/nanoTime)))
        lib-dir (io/file tmp-dir "lib" "units")
        lib-file (io/file lib-dir "Currency.nex")
        main-file (io/file tmp-dir "main.nex")]
    (.mkdirs lib-dir)
    (spit lib-file lib-src)
    (spit main-file (str "intern units/Currency\n\n" main-src))
    main-file))

(defn- run-cross-file
  "Run MAIN-FILE (see write-lib-and-main!) through the real `nex <file>` path
   (nex.eval/eval-file — the compiled backend, same as the CLI's default),
   returning its printed output, or {:error <message>} if it raised."
  [^java.io.File main-file]
  (try
    {:output (with-out-str (e/eval-file (.getPath main-file)))}
    (catch Exception ex
      {:error (ex-message ex)})
    (finally
      (let [tmp-dir (.getParentFile main-file)
            units-dir (io/file tmp-dir "lib" "units")]
        (doseq [f (.listFiles units-dir)] (.delete f))
        (.delete units-dir)
        (.delete (io/file tmp-dir "lib"))
        (.delete main-file)
        (.delete tmp-dir)))))

(deftest cross-file-refinement-narrowing-is-enforced-test
  (testing "a let narrowing into a refinement declared in an interned file raises,
            same as if the refinement were declared in the entry file itself"
    (let [main-file (write-lib-and-main!
                     "declare type Currency_Code = String where s: s.length() = 3"
                     "let code: Currency_Code := \"USDX\"\nprint(code)")]
      (is (= "Refinement Currency_Code violated" (:error (run-cross-file main-file)))))))

(deftest cross-file-refinement-narrowing-passes-for-valid-value-test
  (testing "the same interned refinement accepts a value satisfying its predicate"
    (let [main-file (write-lib-and-main!
                     "declare type Currency_Code = String where s: s.length() = 3"
                     "let code: Currency_Code := \"USD\"\nprint(code)")]
      (is (= "\"USD\"\n" (:output (run-cross-file main-file)))))))

(deftest cross-file-refinement-parameter-is-enforced-test
  (testing "a refinement declared in an interned file is checked at a
            parameter boundary, not just a bare let"
    (let [main-file (write-lib-and-main!
                     "declare type Quantity = Integer where n: n > 0"
                     "function use(x: Quantity): Integer do result := x end
print(use(5))")]
      (is (= "5\n" (:output (run-cross-file main-file)))))
    (let [main-file (write-lib-and-main!
                     "declare type Quantity = Integer where n: n > 0"
                     "function use(x: Quantity): Integer do result := x end
let z := -1
print(use(z))")]
      (is (= "Refinement Quantity violated" (:error (run-cross-file main-file)))))))

(deftest cross-file-refinement-field-assignment-is-enforced-test
  (testing "a refinement declared in an interned file is checked at a field
            assignment (`this.field := v`) in a class declared in the entry file"
    (let [main-file (write-lib-and-main!
                     "declare type Quantity = Integer where n: n > 0"
                     "class Box
  create make(v: Integer) do this.q := v end
  feature q: Quantity
end
print(create Box.make(7).q)")]
      (is (= "7\n" (:output (run-cross-file main-file)))))
    (let [main-file (write-lib-and-main!
                     "declare type Quantity = Integer where n: n > 0"
                     "class Box
  create make(v: Integer) do this.q := v end
  feature q: Quantity
end
print(create Box.make(-5).q)")]
      ;; A field-assignment check names the *field*, not the refinement type
      ;; (unlike let/param/return, which name the type) — a pre-existing,
      ;; same-file quirk (see narrow-field-assignment's make-refinement-check
      ;; call), reproduced here rather than fixed, since it's orthogonal to
      ;; cross-file enforcement working at all.
      (is (= "Refinement q violated" (:error (run-cross-file main-file)))))))

(deftest cross-file-convert-to-refinement-tests-the-predicate-test
  (testing "`convert x to y: R` tests R's predicate whether R is declared in the
            entry file or reached via intern"
    (let [main-file (write-lib-and-main!
                     "declare type Quantity = Integer where n: n > 0"
                     "let x: Any := 5
if convert x to y: Quantity then print(y) end
print(convert 0 to z: Quantity)")]
      (is (= "5\nfalse\n" (:output (run-cross-file main-file)))))))

(deftest cross-file-convert-to-plain-alias-still-resolves-test
  (testing "a non-refinement alias reached via intern still resolves in a
            convert target, same as a same-file one already does"
    (let [main-file (write-lib-and-main!
                     "declare type Count = Integer"
                     "let x: Any := 5
if convert x to y: Count then print(\"matched \" + y.to_string) else print(\"no match\") end")]
      (is (= "\"matched 5\"\n" (:output (run-cross-file main-file)))))))

;; ─── Coverage: every refinement shape and site, on both backends ───────────
;;
;; The tests above grew with the features; these fill in what they left out:
;; the direct narrowing sites on the compiled backend (the early tests run
;; only the interpreter, unchecked), refinements declared in an interned file,
;; the remaining whole-collection and `?` sites, the declaration shapes a
;; refinement can take, and generic classes beyond a single `T`.

(def ^:private coverage-prelude
  "declare type Q = Integer where n: n > 0
declare type Pair[T] = Array[T] where a: a.length = 2
declare type Qs = Array[Q]
class Holder
  create make(qs: Array[Q]) do this.qs := qs end
  feature
    qs: Array[Q]
    opt: ?Q
    count: Q
    replace(raw: Array[Integer]) do this.qs := raw end
    take(xs: Array[Q]) do end
    set_opt(v: ?Q) do opt := v end
    set_count(v: Integer) do count := v end
    set_count_this(v: Integer) do this.count := v end
end
function want_q(v: Q): Integer do result := v end
function bad_ret(): Q do result := -1 end
function want_opt(v: ?Q): Integer do result := 0 end
function maybe_q(v: Integer): ?Q do result := v end
")

(deftest direct-refinement-sites-on-both-backends
  (testing "let, parameter, return, nested let"
    (doseq [body ["let z := -3\nlet q: Q := z"
                  "let z := 0\nprint(want_q(z))"
                  "print(bad_ret())"
                  "let z := 0\nif true then\n  let q: Q := z\nend"]]
      (is (violates-on-both? "Q" (str coverage-prelude body)) body)))
  ;; A field's check names the field, not the refinement (see
  ;; narrow-field-assignment), as cross-file-refinement-field-assignment-
  ;; is-enforced-test records.
  (testing "field, implicit and `this.`"
    (doseq [body ["let h := create Holder.make([1])\nh.set_count(0)"
                  "let h := create Holder.make([1])\nh.set_count_this(-1)"]]
      (is (violates-on-both? "count" (str coverage-prelude body)) body))))

(defn- violation-on-file
  "The error message running FILE raises on the given backend, or nil."
  [^java.io.File file interpret?]
  (try
    (with-out-str (e/eval-file (.getPath file) {:interpret? interpret?}))
    nil
    (catch Exception ex (ex-message ex))))

(deftest cross-file-refinement-checks-on-both-backends
  (testing "a refinement declared in an interned file, checked in the main file"
    (doseq [body ["let qs: Array[Quantity] := [1]\nqs.add(0)"
                  "let qs: Array[Quantity] := [1, -1]"
                  "let raw: Array[Integer] := [0]\nlet qs: Array[Quantity] := raw"
                  "let z := -1\nlet q: Quantity := z"
                  "function f(q: Quantity): Integer do result := q end\nlet z := 0\nprint(f(z))"
                  "let t: Task[Quantity] := spawn do result := -5 end\nprint(t.await)"]
            interpret? [false true]]
      (is (= "Refinement Quantity violated"
             (violation-on-file (write-lib-and-main! "declare type Quantity = Integer where n: n > 0" body)
                                interpret?))
          (str body (when interpret? " (interpreted)")))))
  (testing "valid values pass, and a convert tests the predicate"
    (doseq [interpret? [false true]]
      (let [main (write-lib-and-main!
                  "declare type Quantity = Integer where n: n > 0"
                  "let qs: Array[Quantity] := [1]
qs.add(2)
let m: Map[String, Quantity] := {\"a\": 1}
let x: Any := 5
let z: Any := -5
print(qs)
print(m)
print(convert x to y: Quantity)
print(convert z to w: Quantity)")
            out (with-out-str (e/eval-file (.getPath main) {:interpret? interpret?}))]
        (is (= ["[1, 2]" "{\"a\": 1}" "true" "false"] (str/split-lines (str/trim-newline out)))
            (str "interpreted? " interpret?))))))

(deftest whole-collection-narrowing-at-every-site
  (testing "a field, a method argument, a constructor argument, a `?` collection, an alias"
    (doseq [body ["let h := create Holder.make([1])\nlet raw: Array[Integer] := [0]\nh.replace(raw)"
                  "let h := create Holder.make([1])\nlet raw: Array[Integer] := [0]\nh.take(raw)"
                  "let raw: Array[Integer] := [0]\nlet h := create Holder.make(raw)"
                  "let raw: Array[Integer] := [0]\nlet qs: ?Array[Q] := raw"
                  "let raw: Array[Integer] := [0]\nlet qs: Qs := raw"
                  "let qs: Qs := [1]\nqs.add(0)"]]
      (is (violates-on-both? "Q" (str coverage-prelude body)) body))))

(deftest detachable-refinement-at-every-site
  (testing "a `?` parameter, return, field, map value, and generic refinement"
    (doseq [[rname body] [["Q" "print(want_opt(-1))"]
                          ["Q" "print(maybe_q(-1))"]
                          ["Q" "let h := create Holder.make([1])\nh.set_opt(-2)"]
                          ["Q" "let m: Map[String, ?Q] := {\"a\": nil}\nm.put(\"b\", -1)"]
                          ["Pair" "let p: ?Pair[String] := [\"only\"]"]]]
      (is (violates-on-both? rname (str coverage-prelude body)) body))))

(deftest refinement-declaration-shapes
  (testing "a refinement of a refinement checks its base's predicate, then its own"
    (let [decl "declare type Small = Q where n: n < 10\n"]
      (is (violates-on-both? "Small" (str coverage-prelude decl "let s: Small := 20")))
      (is (violates-on-both? "Q" (str coverage-prelude decl "let s: Small := -1"))
          "the base's predicate, on the interpreter too")
      (is (violates-on-both? "Small" (str coverage-prelude decl "let xs: Array[Small] := [1]\nxs.add(20)")))
      (is (violates-on-both? "Q" (str coverage-prelude decl "let xs: Array[Small] := [1]\nxs.add(-1)")))))
  (testing "a refinement whose base is a plain alias"
    (let [decl "declare type Count = Integer\ndeclare type Pos = Count where n: n > 0\n"]
      (is (violates-on-both? "Pos" (str coverage-prelude decl "let p: Pos := 0")))
      (is (violates-on-both? "Pos" (str coverage-prelude decl "let xs: Array[Pos] := [1]\nxs.add(0)")))))
  (testing "a generic refinement with a constraint"
    (let [decl "declare type Sorted2[T -> Comparable] = Array[T] where a: a.length < 2 or a.get(0) <= a.get(1)\n"]
      (is (violates-on-both? "Sorted2" (str coverage-prelude decl "let s: Sorted2[Integer] := [3, 1]")))
      (is (violates-on-both? "Sorted2" (str coverage-prelude decl
                                            "let xs: Array[Sorted2[Integer]] := [[1, 2]]\nxs.add([3, 1])")))))
  (testing "a predicate that doesn't fit an instantiation is a type error"
    (is (str/includes? (str (type-error-message
                             "declare type Pos[T] = Array[T] where a: a.get(0) > 0
let xs: Array[Pos[String]] := []"))
                       "Comparison requires compatible types"))))

(deftest refinement-declaration-shapes-valid-values-and-convert
  (testing "valid values pass, and a convert to each shape tests every predicate"
    (is (= ["6" "true" "false" "false" "[1, 9, 3]" "true" "false" "true" "false" "[[1, 2], [2, 5]]"]
           (both (str coverage-prelude
                      "declare type Small = Q where n: n < 10
declare type Count = Integer
declare type Num = Count
declare type Pos = Count where n: n > 0
declare type Sorted2[T -> Comparable] = Array[T] where a: a.length < 2 or a.get(0) <= a.get(1)
let ok: Small := 5
print(ok + 1)
let five: Any := 5
let twenty: Any := 20
let minus: Any := -1
let zero: Any := 0
let s: Any := \"s\"
print(convert five to a: Small)
print(convert twenty to b: Small)
print(convert minus to c: Small)
let xs: Array[Small] := [1, 9]
xs.add(3)
print(xs)
print(convert five to d: Pos)
print(convert zero to e: Pos)
print(convert five to f: Num)
print(convert s to g: Num)
let sorted: Array[Sorted2[Integer]] := [[1, 2]]
sorted.add([2, 5])
print(sorted)"))))))

(deftest generic-class-shapes
  (testing "a subclass fixing the type parameter, and a class with two"
    (let [classes "class Box[T]
  create make(v: T) do this.item := v end
  feature
    item: T
    set(v: T) do item := v end
end
class QBox inherit Box[Q]
  create make(v: Q) do Box.make(v) end
end
class Duo[A, B]
  create make(a: A, b: B) do this.a := a  this.b := b end
  feature
    a: A
    b: B
    set_b(v: B) do b := v end
end
"]
      (doseq [body ["let b := create QBox.make(1)\nb.set(-1)"
                    "let d: Duo[String, Q] := create Duo[String, Q].make(\"x\", 1)\nd.set_b(-1)"
                    "let d: Duo[String, Q] := create Duo[String, Q].make(\"x\", 0)"]]
        (is (violates-on-both? "Q" (str coverage-prelude classes body)) body))
      (is (= ["5" "\"x\"" "2"]
             (both (str coverage-prelude classes
                        "let b := create QBox.make(1)
b.set(5)
print(b.item)
let d: Duo[String, Q] := create Duo[String, Q].make(\"x\", 1)
d.set_b(2)
print(d.a)
print(d.b)")))))))

(deftest coverage-sites-valid-values-pass
  (testing "valid values pass every site above, and nil every `?` one"
    (is (= ["0" "3" "nil" "[2]" "[1, 5]" "{\"a\": nil, \"b\": 1}" "nil" "[\"a\", \"b\"]" "4" "3"]
           (both (str coverage-prelude
                      "let h := create Holder.make([1])
let raw: Array[Integer] := [2]
h.replace(raw)
h.take(raw)
h.set_opt(nil)
h.set_count(4)
print(want_opt(nil))
print(maybe_q(3))
print(h.opt)
print(h.qs)
let qs: Qs := [1]
qs.add(5)
print(qs)
let m: Map[String, ?Q] := {\"a\": nil}
m.put(\"b\", 1)
print(m)
let p: ?Pair[String] := nil
print(p)
p := [\"a\", \"b\"]
print(p)
print(h.count)
h.set_opt(3)
print(h.opt)"))))))

;; ─── Reassigning a refinement-typed local ───────────────────────────────────
;;
;; `let q: Q := 5` was checked, `q := -1` after it was not: the type checker
;; reads Q as Integer, and the walker's narrowing sites are a `let`,
;; parameter, return and field. `q` then held a value Q forbids, and the
;; element checks — which trust a value already typed as their slot — let
;; it into `[q]`, `create Box[Q].make(q)` and `b.set(q)`. The type checker
;; now routes a value assigned to a local or global declared with a
;; refinement through the refinement's check (check-assignment).

(def ^:private reassign-prelude
  "declare type Q = Integer where n: n > 0
declare type Pair[T] = Array[T] where a: a.length = 2
class Box[T]
  create make(v: T) do this.item := v end
  feature
    item: T
    set(v: T) do item := v end
end
")

(deftest reassigning-a-refinement-local-is-checked
  (testing "at the assignment itself, wherever the local is"
    (doseq [[rname body]
            [["Q" "let q: Q := 5\nq := q - 6"]
             ["Q" "let q: ?Q := nil\nq := 3\nq := nil\nq := -1"]
             ["Pair" "let p: Pair[String] := [\"a\", \"b\"]\np := [\"c\"]"]
             ["Q" "let q: Q := 5\nfrom let i := 0 until i = 3 do\n  q := q - 2\n  i := i + 1\nend"]
             ["Q" "function f(): Integer do\n  let q: Q := 1\n  q := q - 1\n  result := q\nend\nprint(f())"]]]
      (is (violates-on-both? rname (str reassign-prelude body)) body)))
  (testing "so a value broken by reassignment can no longer reach a slot that trusts its type"
    (doseq [body ["let q: Q := 5\nq := q - 6\nlet qs: Array[Q] := [q]"
                  "let q: Q := 5\nq := q - 6\nlet b: Box[Q] := create Box[Q].make(q)"
                  "let q: Q := 5\nq := q - 6\nlet b: Box[Q] := create Box[Q].make(1)\nb.set(q)"]]
      (is (violates-on-both? "Q" (str reassign-prelude body)) body)))
  (testing "the error is reported at the assignment"
    (is (str/includes? (reported-error (str reassign-prelude "let q: Q := 5\nq := q - 6"))
                       "  at line 10"))))

(deftest reassigning-a-refinement-local-with-valid-values
  (testing "valid values, nil for a `?` local, and a value already typed as the refinement"
    (is (= ["9" "[9]" "nil" "3" "[\"c\", \"d\"]"]
           (both (str reassign-prelude
                      "let q: Q := 5
let r: Q := 7
q := r
q := 9
print(q)
let qs: Array[Q] := [q]
print(qs)
let o: ?Q := 3
o := nil
print(o)
o := 3
print(o)
let p: Pair[String] := [\"a\", \"b\"]
p := [\"c\", \"d\"]
print(p)"))))))

(deftest reassigning-a-refinement-local-in-a-later-repl-line
  (testing "a REPL variable declared with a refinement is checked when assigned later"
    (let [ctx (repl/init-repl-context)
          out (try
                (reset! repl/*type-checking-enabled* true)
                (with-out-str
                  (doseq [l ["declare type Q = Integer where n: n > 0"
                             "let q: Q := 5"
                             "q := 7"
                             "q := q - 8"
                             "q"]]
                    (repl/eval-code ctx l)))
                (finally
                  (reset! repl/*type-checking-enabled* false)
                  (reset! repl/*repl-var-types* {})))]
      (is (str/includes? out "Refinement Q violated") out)
      (is (str/includes? out "Integer 7") "the failed assignment left q as it was"))))

;; ─── `convert` to a generic alias applied to arguments ──────────────────────
;;
;; nex.walker/alias-target-name refused a target with type arguments — from
;; before an alias could be generic — so `convert x to y: Pair[String]`
;; tested against a class named Pair and was always false, for a refinement
;; and a plain generic alias alike. It is now resolved: a plain one to what it
;; stands for (`Box2[String]` -> Array[String]); a refinement through a
;; checker made for that instantiation (`__refine_Pair_String_`), which tests
;; its base and every predicate in the chain. A runtime type test does not
;; see element types, so `Pair[String]` accepts `[1, 2]` exactly as
;; `Array[String]` does.

(deftest convert-to-a-generic-alias-with-arguments
  (testing "refinement, plain generic alias, `?` form, and a refinement of one"
    (is (= ["true" "false" "true" "true" "false"
            "true" "false" "false" "3" "false" "false" "true"]
           (both "declare type Pair[T] = Array[T] where a: a.length = 2
declare type Box2[T] = Array[T]
declare type SPair[T -> Comparable] = Pair[T] where a: a.get(0) <= a.get(1)
let two: Any := [\"a\", \"b\"]
let one: Any := [\"a\"]
print(convert two to p: Pair[String])
print(convert one to q: Pair[String])
print(convert two to r: Box2[String])
print(convert two to s: ?Pair[String])
print(convert one to t: ?Pair[String])
let up: Any := [1, 2]
let down: Any := [2, 1]
let three: Any := [1, 2, 3]
print(convert up to a: SPair[Integer])
print(convert down to b: SPair[Integer])
print(convert three to c: SPair[Integer])
if convert up to pair: Pair[Integer] then
  print(pair.get(0) + pair.get(1))
end
let m: Any := {\"k\": 1}
print(convert m to d: Pair[Integer])
let n: Any := nil
print(convert n to e: ?Pair[Integer])
print(convert up to f: Pair[String])")))))

;; The compiled backend's alias expansion (nex.lower/resolve-type-alias)
;; dropped the `?` of a generic alias, and skipped a non-generic one behind a
;; `?` altogether: a routine returning `?Box2[Integer]` started `result` at []
;; instead of nil — which is what made a checker for `SPair[Integer]` above,
;; returning `?Pair[Integer]`, fail its own return check.
(deftest detachable-generic-alias-result-starts-nil
  (testing "a routine returning a `?` alias returns nil when nothing assigns result"
    (is (= ["nil" "nil"]
           (both "declare type Box2[T] = Array[T]
declare type Ints = Array[Integer]
function f(): ?Box2[Integer] do end
function g(): ?Ints do end
print(f())
print(g())")))))

;; ─── The name in `where` belongs to the check alone ────────────────────────
;;
;; A check runs inside the routine it was generated for, so the name in
;; `where n: ...` once met that routine's own names. The checks now bind a
;; name no program can write (nex.walker/private-binder).

(def ^:private same-name-prelude
  "declare type Quantity = Integer where n: n > 0
class Tally
  create
    make(k: Integer) do
      n := k
    end
  feature
    n: Quantity
    m: Integer
    add(k: Quantity): Quantity do
      m := n
      let z: Quantity := n + k
      n := z
      this.n := n + 1
      result := n
    end
    lose(k: Quantity) do
      if k > 1 then
        n := 0 - k
      end
    end
    adder(k: Quantity): Function(): Integer do
      let g := fn (): Integer => n + k
      n := n + 1
      result := g
    end
end
")

(deftest a-field-may-have-the-name-in-where
  (testing "the class is accepted, and its routines see their field"
    (is (= ["8" "8" "3" "10"]
           (both (str same-name-prelude "let t := create Tally.make(3)
print(t.add(4))
print(t.n)
print(t.m)
let f: Function(): Integer := t.adder(1)
print(f())")))))
  (testing "each check still runs, also of a bare assignment after a parameter's check"
    (doseq [[rname body] [["n" "let z := 0\nlet t := create Tally.make(z)"]
                          ["n" "let t := create Tally.make(3)\nt.lose(4)"]
                          ["Quantity" "let t := create Tally.make(3)\nlet z := 0\nprint(t.add(z))"]]]
      (is (violates-on-both? rname (str same-name-prelude body)) body)))
  (testing "a `let` written with a field's name is refused as before"
    (is (str/includes? (reported-error "declare type Quantity = Integer where n: n > 0
class A
  create
    make() do
      let n: Quantity := 3
    end
  feature
    n: Quantity
end
print(1)")
                       "Local variable 'n' has the same name as the field 'n'"))))

(deftest a-routine-or-global-may-have-the-name-in-where
  (is (= ["8"]
         (both "declare type Quantity = Integer where n: n > 0
class A
  create
    make() do
    end
  feature
    n(): Integer do
      result := 7
    end
    f(k: Quantity): Integer do
      result := k + n()
    end
end
print(create A.make().f(1))")))
  (is (= ["11"]
         (both "declare type Quantity = Integer where n: n > 0
function f(k: Quantity): Integer do
  result := k + n
end
let n := 10
print(f(1))"))))

(deftest the-name-in-where-does-not-hide-a-read-too-early
  (testing "of a field its constructor has not assigned yet"
    (doseq [binder ["n" "q"]]
      (is (str/includes? (reported-error (str "declare type Quantity = Integer where " binder ": " binder " > 0
class B
  create
    make() do
    end
  feature
    hello(): String do
      result := \"hi\"
    end
end
class A
  create
    make(k: Quantity) do
      print(n.hello())
      n := create B.make()
    end
  feature
    n: B
end
let a := create A.make(1)"))
                         "Constructor 'make' reads `n` before it is assigned")
          binder)))
  (testing "of a global initialized further down"
    (doseq [binder ["n" "q"]]
      (is (str/includes? (reported-error (str "declare type Quantity = Integer where " binder ": " binder " > 0
function f(k: Quantity): Integer do
  result := k + n
end
print(f(1))
let n := 10"))
                         "Global 'n' is read")
          binder))))

(deftest every-use-of-the-name-in-where-is-the-value
  (let [prelude "declare type Name = String where n: n.length > 0 and [1].all(fn (i: Integer): Boolean => n.length > i) and across 0 |..| 1 as i all n.char_at(i) /= #x end
declare type Test = Function(i: Integer): Boolean where f: f(0)
declare type Pos = Array[Integer] where a: a.all(fn (a: Integer): Boolean => a > 0) and across a as a all a < 9 end and a.length > 1
function name_of(s: Name): String do result := s end
function try_it(t: Test): Boolean do result := t(1) end
function second(xs: Pos): Integer do result := xs.get(1) end
"]
    (testing "a receiver, a name read in a closure or a quantifier, a call, a name bound again"
      (is (= ["\"abc\"" "false" "2"]
             (both (str prelude "print(name_of(\"abc\"))
print(try_it(fn (i: Integer): Boolean => i < 1))
print(second([1, 2]))")))))
    (doseq [[rname body] [["Name" "print(name_of(\"axc\"))"]
                          ["Name" "print(name_of(\"a\"))"]
                          ["Test" "print(try_it(fn (i: Integer): Boolean => i > 1))"]
                          ["Pos" "print(second([1, 0]))"]
                          ["Pos" "print(second([1, 9]))"]
                          ["Pos" "print(second([1]))"]]]
      (is (violates-on-both? rname (str prelude body)) body))))

(deftest an-error-in-a-predicate-gives-the-name-written
  (let [error (reported-error "function n(i: Integer): Integer do result := i end
declare type Q = Integer where n: n(n) > 0
function f(k: Q): Integer do result := k end
print(f(1))")]
    (is (str/includes? error "`n` is a Integer, which is not callable") error)
    (is (not (str/includes? error "$")) error)))
