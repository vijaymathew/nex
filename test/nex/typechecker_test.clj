(ns nex.typechecker-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nex.parser :as p]
            [nex.typechecker :as tc]))

(deftest test-simple-arithmetic
  (testing "Type checking simple arithmetic"
    (let [code "class Test
                  feature
                    add(x, y: Integer): Integer
                    do
                      result := x + y
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-type-mismatch-assignment
  (testing "Type mismatch in assignment should fail"
    (let [code "class Test
                  private feature
                    x: Integer
                  feature
                    wrong()
                    do
                      x := \"not an integer\"
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (seq (:errors result))))))

(deftest test-any-root-methods
  (testing "Any exposes to_string, equals, and clone on explicit Any subclasses"
    (let [code "class Box inherit Any
                  feature
                    x: Integer
                  create
                    make(v: Integer) do
                      x := v
                    end
                    demo(other: Box) do
                      let s: String := this.to_string()
                      let eq: Boolean := this.equals(other)
                      let copy: Any := this.clone()
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-return-type-mismatch
  (testing "Return type mismatch should fail"
    (let [code "class Test
                  feature
                    get_number(): Integer
                    do
                      result := \"not a number\"
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (seq (:errors result))))))

(deftest test-undefined-variable
  (testing "Using undefined variable should fail"
    (let [code "class Test
                  feature
                    bad()
                    do
                      print(undefined_var)
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (seq (:errors result))))))

(deftest test-private-field-not-accessible-from-outside
  (testing "Private fields cannot be accessed from outside the defining class"
    (let [code "class Counter
                  create
                    make(start: Integer) do
                      count := start
                    end
                  feature
                    current(): Integer
                    do
                      result := count
                    end
                  private feature
                    count: Integer
                  end

                let c := create Counter.make(10)
                c.count"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      ;; `count` is private, so from outside it is simply not there. The message
      ;; must not disclose it as an alternative: it lists only what the caller
      ;; can use, never the very field being hidden.
      (is (some #(= "`count` is not a feature of Counter. Counter has: current."
                    (:message %))
                (:errors result))))))

(deftest test-map-put-typechecks-inside-function-body
  (testing "Map.put type-checks for typed map values inside top-level functions"
    (let [code "function word_frequencies(text: String): Map[String, Integer]
do
  result := {}
  let words := text.to_lower.split(\" \")
  across words as w do
    let count := result.try_get(w, 0)
    result.put(w, count + 1)
  end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-map-set-typechecks-inside-function-body
  (testing "Map.set type-checks for typed map values inside top-level functions"
    (let [code "function word_frequencies(text: String): Map[String, Integer]
do
  result := {}
  let words := text.to_lower.split(\" \")
  across words as w do
    let count := result.try_get(w, 0)
    result.set(w, count + 1)
  end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-map-across-entry-get-typechecks
  (testing "across over maps exposes each entry as an array-like key/value pair"
    (let [code "function show_capitals() do
  let capitals := {\"France\": \"Paris\", \"Japan\": \"Tokyo\", \"Brazil\": \"Brasília\"}
  across capitals as entry do
    print(entry.get(0) + \" -> \" + entry.get(1))
  end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-array-concat-typechecks
  (testing "Array.concat returns a new array with the same element type"
    (let [code "function append_scores(a, b: Array[Integer]): Array[Integer] do
  result := a.concat(b)
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-min-heap-constructors-typecheck
  (testing "Min_Heap.empty requires Comparable elements while from_comparator supports custom ordering"
    (let [ok-code "class Box
  feature
    value: Integer
  create
    make(v: Integer) do
      value := v
    end
end

function cmp(a: Box, b: Box): Integer
do
  result := a.value - b.value
end

let numbers: Min_Heap[Integer] := create Min_Heap.empty
let boxes: Min_Heap[Box] := create Min_Heap.from_comparator(cmp)"
          ok-result (tc/type-check (p/ast ok-code))
          bad-code "class Box
  feature
    value: Integer
end

let boxes: Min_Heap[Box] := create Min_Heap[Box].empty"
          bad-result (tc/type-check (p/ast bad-code))]
      (is (:success ok-result))
      (is (not (:success bad-result)))
      (is (some #(str/includes? (:message %) "Min_Heap.empty requires")
                (:errors bad-result))))))

(deftest test-atomic-constructors-and-methods-typecheck
  (testing "atomic built-ins typecheck with their declared value types"
    (let [code "let ai: Atomic_Integer := create Atomic_Integer.make(1)
let ai64: Atomic_Integer64 := create Atomic_Integer64.make(1)
let ab: Atomic_Boolean := create Atomic_Boolean.make(true)
let ar: Atomic_Reference[String] := create Atomic_Reference.make(\"x\")
let n: Integer := ai.increment
let ok: Boolean := ai.compare_and_set(n, 10)
let s: ?String := ar.load
ar.store(nil)
let swapped: Boolean := ar.compare_and_set(nil, \"done\")"
          result (tc/type-check (p/ast code))]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-comparison-operators
  (testing "Comparison operators should work on compatible types"
    (let [code "class Test
                  feature
                    compare(x, y: Integer): Boolean
                    do
                      result := x < y
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result)))))

(deftest test-comparison-type-mismatch
  (testing "Comparing incompatible types should fail"
    (let [code "class Test
                  feature
                    bad_compare()
                    do
                      let x: Integer := 5
                      let y: String := \"hello\"
                      print(x < y)
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (seq (:errors result))))))

(deftest test-unary-minus-literal-typechecks
  (testing "Unary minus on numeric literal should typecheck"
    (let [code "class Test
                  feature
                    neg(): Integer
                    do
                      result := -1
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-special-char-names-remain-valid-identifiers
  (testing "newline/tab/space style names can be used as identifiers while #newline still parses as a char literal"
    (let [code "class Test
                  feature
                    demo(): Char
                    do
                      let newline: Char := #newline
                      let tab: Char := #tab
                      result := newline
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-member-field-access-types-correctly
  (testing "Field access via obj.field should resolve declared field type"
    (let [code "class A
                  inherit Comparable
                  feature
                    x: Integer
                    compare(other: Any): Integer
                    do
                      if convert other to a: A then
                        if x < a.x then
                          result := -1
                        elseif x > a.x then
                          result := 1
                        else
                          result := 0
                        end
                      end
                    end
                  create
                    make(x: Integer)
                    do
                      this.x := x
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-member-field-access-inherited-field
  (testing "Field access via obj.field should resolve inherited field type"
    (let [code "class A
                  feature
                    x: Integer
                  end

                class B
                  inherit A
                  feature
                    gt(other: B): Boolean
                    do
                      result := other.x > 0
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-member-field-assignment-rejected-outside-declaring-class
  (testing "Top-level object.field assignment is rejected even for public fields"
    (let [code "class Task
                  feature
                    status: String
                  end

                let t: Task := create Task
                t.status := \"PENDING\""
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (some #(str/includes? (tc/format-type-error %) "Cannot assign to field status outside of class Task")
                (:errors result))))))

(deftest test-member-field-assignment-rejected-in-subclass
  (testing "A subclass cannot directly assign a parent field"
    (let [code "class Account
                  feature
                    balance: Real
                  end

                class Savings_Account
                  inherit Account
                  feature
                    reset_balance() do
                      this.balance := 0.0
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (some #(str/includes? (tc/format-type-error %) "Cannot assign to field balance outside of class Account")
                (:errors result))))))

(deftest test-member-field-assignment-rejected-in-multiple-inheritance-first-parent
  (testing "A multiply-inheriting child cannot directly assign a field from its first parent"
    (let [code "class A
                  feature
                    x: Integer
                  end

                class B
                  feature
                    y: Integer
                  end

                class C
                  inherit A, B
                  feature
                    break_x() do
                      this.x := 1
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (some #(str/includes? (tc/format-type-error %) "Cannot assign to field x outside of class A")
                (:errors result))))))

(deftest test-member-field-assignment-rejected-in-multiple-inheritance-second-parent
  (testing "A multiply-inheriting child cannot directly assign a field from its second parent"
    (let [code "class A
                  feature
                    x: Integer
                  end

                class B
                  feature
                    y: Integer
                  end

                class C
                  inherit A, B
                  feature
                    break_y() do
                      this.y := 2
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (some #(str/includes? (tc/format-type-error %) "Cannot assign to field y outside of class B")
                (:errors result))))))

(deftest test-member-field-assignment-allowed-on-other-instance-within-declaring-class
  (testing "A class may directly assign one of its own fields on another instance of the same class"
    (let [code "class Counter
                  feature
                    value: Integer
                    sync_to(other: Counter, v: Integer) do
                      other.value := v
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-user-class-can-shadow-builtin-task-type
  (testing "A user-defined Task class should not be clobbered by the builtin Task placeholder"
    (let [code "class Task
                  create
                    make(id: String, status: String) do
                      this.id := id
                      this.status := status
                    end
                  feature
                    id: String
                    status: String
                  invariant
                    id_present: id /= \"\"
                    valid_status:
                      status = \"PENDING\" or
                      status = \"IN_TRANSIT\" or
                      status = \"DELIVERED\" or
                      status = \"FAILED\"
                  end

                class Task_Sequence
                  create
                    make(t1: Task, t2: Task, t3: Task) do
                      this.t1 := t1
                      this.t2 := t2
                      this.t3 := t3
                    end
                  feature
                    t1: Task
                    t2: Task
                    t3: Task

                    find_by_id(task_id: String): String
                      require
                        id_present: task_id /= \"\"
                      do
                        if t1.id = task_id then
                          result := t1.status
                        elseif t2.id = task_id then
                          result := t2.status
                        elseif t3.id = task_id then
                          result := t3.status
                        else
                          result := \"NOT_FOUND\"
                        end
                      ensure
                        declared_result:
                          result = \"PENDING\" or
                          result = \"IN_TRANSIT\" or
                          result = \"DELIVERED\" or
                          result = \"FAILED\" or
                          result = \"NOT_FOUND\"
                      end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-later-class-field-name-does-not-poison-earlier-method-call-resolution
  (testing "A later class field named v2 should not change the type of an earlier class field named v2"
    (let [code "class Evolution_Result
                  create
                    make(status: String, value: String, mode: String) do
                      this.status := status
                      this.value := value
                      this.mode := mode
                    end
                  feature
                    status: String
                    value: String
                    mode: String
                  end

                class Rollout_Config
                  feature
                    use_v2: Boolean
                  end

                class Delivery_Policy_V1
                  feature
                    decide_priority(tier: String): String
                      do
                        result := \"FAST_TRACK\"
                      end
                  end

                class Delivery_Policy_V2
                  feature
                    decide_priority(tier: String, risk_score: Integer): String
                      do
                        result := \"SAFE_TRACK\"
                      end
                  end

                class Delivery_Evolution_Service
                  create
                    make(v1: Delivery_Policy_V1, v2: Delivery_Policy_V2, config: Rollout_Config) do
                      this.v1 := v1
                      this.v2 := v2
                      this.config := config
                    end
                  feature
                    v1: Delivery_Policy_V1
                    v2: Delivery_Policy_V2
                    config: Rollout_Config
                    route_mode(tier: String, risk_score: Integer): Evolution_Result
                      do
                        if config.use_v2 then
                          result := create Evolution_Result.make(\"OK\", v2.decide_priority(tier, risk_score), \"V2\")
                        else
                          result := create Evolution_Result.make(\"OK\", v1.decide_priority(tier), \"V1\")
                        end
                      end
                  end

                class Knowledge_Query_V2
                  feature
                    run(query: String, intent: String): String
                      do
                        result := \"DOC:K-FAST\"
                      end
                  end

                class Knowledge_Compatibility_Adapter
                  create
                    make(v2: Knowledge_Query_V2) do
                      this.v2 := v2
                    end
                  feature
                    v2: Knowledge_Query_V2
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-nil-equality
  (testing "Equality comparison with nil should type check"
    (let [code "class Test
                  feature
                    is_nil(x: String): Boolean
                    do
                      result := x = nil
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-java-import-typecheck
  (testing "Imported Java classes should be recognized"
    (let [code "import java.net.Socket

class Client
  feature
    connect(host: String, port: Integer) do
      let s: Socket := create Socket.make(host, port)
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-generic-constraint-enforced
  (testing "Generic constraints should be enforced"
    (let [code "class A feature p do end end
class B inherit A feature p do end end
class X feature p do end end
class C[T -> A]
  feature
    t: T
  create
    make(tt: T) do
      t := tt
    end
end
class Test
  feature
    demo() do
      let b: B := create B
      let x: X := create X
      let ok: C[B] := create C[B].make(b)
      let bad: C[X] := create C[X].make(x)
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (seq (:errors result))))))

(deftest test-generic-constructor-arg-mismatch
  (testing "Constructor args must respect resolved generic types"
    (let [code "class A feature p do end end
class B inherit A feature p do end end
class Y inherit B feature p do end end
class X feature p do end end
class C[T -> A]
  feature
    t: T
  create
    make(tt: T) do
      t := tt
    end
end
class Test
  feature
    demo() do
      let x: X := create X
      let ok: C[Y] := create C[Y].make(create Y)
      let bad: C[Y] := create C[Y].make(x)
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (seq (:errors result))))))

(deftest test-function-typecheck
  (testing "Function definitions and calls should typecheck"
    (let [code "function increment(x: Integer): Integer
do
  result := x + 1
end
class Test
  feature
    demo() do
      let y: Integer := increment(10)
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result)))))

(deftest test-function-arg-mismatch
  (testing "Function call with wrong argument type should fail"
    (let [code "function increment(x: Integer): Integer
do
  result := x + 1
end
class Test
  feature
    demo() do
      let y: Integer := increment(\"oops\")
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (seq (:errors result))))))

(deftest test-explicit-generic-function-call-infers-type-params-from-arguments
  (testing "Explicit generic free-function calls infer type parameters from argument types"
    (let [code "function zip[T](a: Array[T], b: Array[T], f: Function): Array[T]
do
  result := a
end
function add(a: Integer, b: Integer): Integer
do
  result := a + b
end
class Test
  feature
    demo() do
      let values: Array[Integer] := zip([1, 2, 3], [4, 5, 6], add)
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result) (pr-str result)))))

(deftest test-explicit-generic-anonymous-function-typechecks
  (testing "Explicit generic anonymous functions typecheck"
    (let [code "class Test
  feature
    demo() do
      let id := fn[T](x: T): T do
        result := x
      end
      let y: Integer := id(10)
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result) (pr-str result)))))

(deftest test-anonymous-function-let-infers-function-type
  (testing "Unannotated let bindings infer Function for anonymous functions"
    (let [code "class Test
  feature
    demo() do
      let transform := fn(x: Integer): Integer do
        result := x + x
      end
      transform := fn(x: Integer): Integer do
        result := x * x
      end
      let y: Integer := transform(5)
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result) (pr-str result)))))

(deftest test-function-type-alias-value-is-callable
  (testing "Calling a value declared through a function-type alias resolves the alias"
    (let [code "declare type F = Function(x: Integer): Integer
class Test
  feature
    demo() do
      let p: F := fn (x: Integer): Integer do result := x + 1 end
      let y: Integer := p(6)
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result) (pr-str result)))))

(deftest test-function-type-alias-value-callable-from-array
  (testing "A function-type-alias value read out of a collection is callable"
    (let [code "declare type Pred = Function(x: Integer): Boolean
class Test
  feature
    demo() do
      let preds: Array[Pred] := [fn (x: Integer): Boolean do result := x > 0 end]
      let p: Pred := preds.get(0)
      let ok: Boolean := p(6)
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result) (pr-str result)))))

(deftest test-console-read-line-allows-prompt
  (testing "Console.read_line accepts an optional String prompt"
    (let [code "class Test
  feature
    demo() do
      let con: Console := create Console
      let name: String := con.read_line(\"Name: \")
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result) (pr-str result)))))

(deftest test-attached-non-scalar-return-requires-result-assignment
  (testing "Attached non-scalar return types must definitely assign result"
    (let [code "class Box
  feature
    x: Integer
end

class Test
  feature
    bad(): Box do
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (some #(re-find #"not every path through it assigns `result`" %)
                (map tc/format-type-error (:errors result)))))))

(deftest test-detachable-non-scalar-return-may-omit-result-assignment
  (testing "Detachable non-scalar return types may omit result assignment"
    (let [code "class Box
  feature
    x: Integer
end

class Test
  feature
    ok(): ?Box do
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result) (pr-str result)))))

(deftest test-attached-array-map-set-return-may-omit-result-assignment
  (testing "Array/Map/Set are auto-initialized to empty, like Integer/Real/Boolean, so an
            attached (non-detachable) return of one of these types may omit an explicit
            'result :=' as long as the method only mutates result in place"
    (doseq [return-type ["Array[Integer]" "Map[String, Integer]" "Set[Integer]"]]
      (let [code (str "class Test\n"
                      "  feature\n"
                      "    ok(): " return-type " do\n"
                      "    end\n"
                      "end")
            ast (p/ast code)
            result (tc/type-check ast)]
        (is (:success result) (str return-type " -> " (pr-str result)))))))

(deftest test-rescue-with-retry-or-raise-does-not-require-result-assignment
  (testing "A rescue that only retries or re-raises adds no returning path, so result need not be assigned there"
    (let [code "class Test
  feature
    connect_with_retry(): String
    do
      let attempts := 0
      do
        attempts := attempts + 1
        if attempts < 3 then
          raise \"temporary connection error\"
        end
        result := \"connected\"
      rescue
        if attempts < 3 then
          retry
        else
          raise exception
        end
      end
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result) (pr-str result)))))

(deftest test-rescue-that-completes-normally-still-requires-result-assignment
  (testing "A rescue that can fall through without assigning result is still rejected"
    (let [code "class Pt feature x: Integer end
class Test
  feature
    bad(): Pt
    do
      do
        result := create Pt
      rescue
        let x := 1
      end
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (some #(re-find #"not every path through it assigns `result`" %)
                (map tc/format-type-error (:errors result)))))))

(deftest test-case-clause-with-no-do-end-assigns-result
  (testing "a case clause's body is a single bare statement (not a vector) when it has no
            do...end -- result-definitely-assigned-in-body? used to reduce over that map's
            own key/value pairs instead of treating it as one statement, so `result := ...`
            directly in a one-liner clause was invisible to the analysis"
    (let [code "function classify(tag: Integer): String
do
  case tag of
    1 then result := \"one\"
    else result := \"other\"
  end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result) (pr-str result)))))

(deftest test-match-clause-with-no-do-end-assigns-result
  (testing "the same fix for match, whose clauses have the identical single-statement shape"
    (let [code "deferred class Shape end
class Circle inherit Shape end
class Square inherit Shape end

function describe(s: Shape): String
do
  match s of
    Circle as c then result := \"circle\"
    Square as sq then result := \"square\"
  end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result) (pr-str result)))))

(deftest test-case-clause-that-always-raises-does-not-need-result-assignment
  (testing "a case clause that always raises (never completes normally) contributes no
            returning path, so it need not assign result itself -- unlike `:if`, `:case`'s
            definite-assignment check did not consult body-may-complete-normally? at all"
    (let [code "function classify(n: Integer): String
do
  case n of
    1 then raise \"one\"
    else result := \"other\"
  end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result) (pr-str result)))))

(deftest test-match-clause-that-always-raises-does-not-need-result-assignment
  (testing "the same fix for match"
    (let [code "deferred class Shape end
class Circle inherit Shape end
class Square inherit Shape end

function describe(s: Shape): String
do
  match s of
    Circle as c then raise \"no circles\"
    Square as sq then result := \"square\"
  end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result) (pr-str result)))))

(deftest test-select-else-that-always-raises-does-not-need-result-assignment
  (testing "the same fix for select's else clause"
    (let [code "function pick(ch: Channel[Integer]): Integer
do
  select
    when ch.receive as value then
      result := value
  else
    raise \"nothing ready\"
  end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result) (pr-str result)))))

(deftest test-string-concatenation-typecheck
  (testing "String concatenation with + should typecheck"
    (let [code "class Test
                  feature
                    greet(name: String): String
                    do
                      result := \"hello \" + name
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-division-result-types
  (testing "Division is integral for integral operands and Real otherwise"
    (let [code "class Test
                  feature
                    demo() do
                      let i: Integer := 10 / 3
                      let r: Real := 10 / 3.0
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-power-result-types
  (testing "Exponentiation is integral for integral operands and Real otherwise"
    (let [code "class Test
                  feature
                    demo() do
                      let i: Integer := 2 ^ 8
                      let r: Real := 2.0 ^ 8
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-mixed-numeric-arithmetic-widens
  (testing "Mixed numeric arithmetic widens to a common numeric type"
    (let [code "class Test
                  feature
                    demo() do
                      let r1: Real := 10 + 3.5
                      let r2: Real := 10 * 3.5
                      let j: Integer := \"3\".to_integer64()
                      let i64: Integer := 10 + j
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-boolean-operators
  (testing "Boolean operators should require Boolean operands"
    (let [code "class Test
                  feature
                    bool_op(x, y: Boolean): Boolean
                    do
                      result := x and y
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result)))))

(deftest test-boolean-operator-type-mismatch
  (testing "Boolean operators with non-Boolean operands should fail"
    (let [code "class Test
                  feature
                    bad_bool()
                    do
                      let x: Integer := 5
                      let y: Integer := 10
                      print(x and y)
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (seq (:errors result))))))

(deftest test-if-condition-type
  (testing "If condition must be Boolean"
    (let [code "class Test
                  feature
                    check(x: Integer)
                    do
                      if x then
                        print(x)
                      else
                        print(0)
                      end
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (seq (:errors result))))))

(deftest test-contracts
  (testing "Contracts must be Boolean"
    (let [code "class Test
                  feature
                    safe_divide(x, y: Integer): Integer
                    require
                      non_zero: y /= 0
                    do
                      result := x / y
                    ensure
                      positive: result >= 0
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result)))))

(deftest test-bad-contract
  (testing "Non-Boolean contract should fail"
    (let [code "class Test
                  feature
                    bad_contract(x: Integer)
                    require
                      bad: x + 5
                    do
                      print(x)
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (seq (:errors result))))))

(deftest test-let-with-type
  (testing "Let with explicit type should check value type"
    (let [code "class Test
                  feature
                    test()
                    do
                      let x: Integer := 42
                      print(x)
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result)))))

(deftest test-let-type-mismatch
  (testing "Let with mismatched type should fail"
    (let [code "class Test
                  feature
                    bad_let()
                    do
                      let x: Integer := \"not a number\"
                      print(x)
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (seq (:errors result))))))

(deftest test-undefined-parent-class
  (testing "Inheriting from undefined parent class should fail"
    (let [code "class Savings_Account
                inherit
                  Account
                feature
                  balance: Integer
                end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (seq (:errors result)))
      (is (some #(re-find #"Undefined parent class" %)
                (map tc/format-type-error (:errors result)))))))

(deftest test-valid-inheritance
  (testing "Inheriting from defined parent class should succeed"
    (let [code "class Account
                  feature
                    balance: Integer

                    deposit(amount: Integer)
                    do
                      balance := balance + amount
                    end
                  end

                class Savings_Account
                inherit
                  Account
                feature
                  interest_rate: Real

                  deposit(amount: Integer)
                  do
                    super.deposit(amount)
                  end
                end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-self-inheritance-fails
  (testing "Inheriting from self should fail with a real type error"
    (let [code "class C inherit C end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (some #(re-find #"cannot inherit from itself" %)
                (map tc/format-type-error (:errors result)))))))

(deftest test-cyclic-inheritance-fails
  (testing "Inheritance cycles should fail with a real type error"
    (let [code "class A inherit B end

class B inherit A end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (some #(re-find #"Cyclic inheritance detected" %)
                (map tc/format-type-error (:errors result)))))))

(deftest test-array-filled-constructor-types
  (testing "Array.filled typechecks with inferred or explicit element type"
    (let [ok-code "class Test
  feature
    demo() do
      let xs: Array[Integer] := create Array.filled(3, 0)
    end
end"
          bad-code "class Test
  feature
    demo() do
      let xs: Array[Integer] := create Array.filled(3, \"oops\")
    end
end"]
      (is (:success (tc/type-check (p/ast ok-code))))
      (is (not (:success (tc/type-check (p/ast bad-code))))))))

(deftest test-string-chars-types
  (testing "String.chars typechecks as Array[Char]"
    (let [code "class Test
  feature
    demo() do
      let xs: Array[Char] := \"cat\".chars()
      let ch: Char := xs.get(1)
    end
end"]
      (is (:success (tc/type-check (p/ast code)))))))

(deftest test-string-to-bytes-types
  (testing "String.to_bytes typechecks as Array[Byte]"
    (let [code "class Test
  feature
    demo() do
      let xs: Array[Byte] := \"cat\".to_bytes()
      let b: Byte := xs.get(1)
    end
end"]
      (is (:success (tc/type-check (p/ast code))))))
  (testing "String.to_bytes is no longer an Array[Integer]"
    (let [code "class Test
  feature
    demo() do
      let xs: Array[Integer] := \"cat\".to_bytes()
    end
end"]
      (is (not (:success (tc/type-check (p/ast code))))))))

;; Let type inference tests

(deftest test-let-without-type-annotation-succeeds
  (testing "Let without type annotation should infer the variable type"
    (let [code "class Test
                  feature
                    test()
                    do
                      let a := 1
                      print(a)
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-let-with-type-annotation-succeeds
  (testing "Let with type annotation should pass in typechecking mode"
    (let [code "class Test
                  feature
                    test()
                    do
                      let a: Integer := 1
                      print(a)
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result)))))

(deftest test-let-without-type-create-expression-succeeds
  (testing "Let without type annotation on create expression should infer the variable type"
    (let [code "class Box
                  feature
                    value: Integer
                  end

                class Test
                  feature
                    test()
                    do
                      let b := create Box
                      print(b)
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-let-with-type-create-expression-succeeds
  (testing "Let with type annotation on create expression should pass"
    (let [code "class Box
                  feature
                    value: Integer
                  end

                class Test
                  feature
                    test()
                    do
                      let b: Box := create Box
                      print(b)
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result)))))

;; Mandatory return type tests

(deftest the-text-result-is-not-the-variable
  (testing "a routine with no return type may use the string \"result\""
    (is (:success (tc/type-check (p/ast "class A
feature
  f()
  do
    print(\"result\")
  end
end"))))))

(deftest test-method-using-result-without-return-type-fails
  (testing "Method using result without return type should fail"
    (let [code "class Test
                  feature
                    compute(x: Integer)
                    do
                      result := x + 1
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (seq (:errors result)))
      (is (some #(re-find #"declares no return type" %)
                (map tc/format-type-error (:errors result)))))))

(deftest test-method-using-result-with-return-type-succeeds
  (testing "Method using result with return type should pass"
    (let [code "class Test
                  feature
                    compute(x: Integer): Integer
                    do
                      result := x + 1
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result)))))

(deftest test-method-without-result-no-return-type-succeeds
  (testing "Method not using result without return type should pass"
    (let [code "class Test
                  private feature
                    x: Integer
                  feature
                    set_x(val: Integer)
                    do
                      x := val
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result)))))

(deftest test-method-result-in-postcondition-requires-return-type
  (testing "Method referencing result in postcondition must declare return type"
    (let [code "class Test
                  feature
                    compute(x: Integer)
                    do
                      result := x * 2
                    ensure
                      positive: result > 0
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (some #(re-find #"declares no return type" %)
                (map tc/format-type-error (:errors result)))))))

;; Generic type safety tests

(deftest test-generic-method-type-mismatch
  (testing "Calling generic method with wrong type should fail"
    (let [code "class Box [T]
                  feature
                    value: T

                    set(new_value: T)
                    do
                      value := new_value
                    end
                  end

                class Main
                  feature
                    demo()
                    do
                      let b: Box[Integer] := create Box[Integer]
                      b.set(\"hello\")
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (some #(re-find #"should be Integer, but got String" %)
                (map tc/format-type-error (:errors result)))))))

(deftest test-generic-method-correct-type-succeeds
  (testing "Calling generic method with correct type should pass"
    (let [code "class Box [T]
                  feature
                    value: T

                    set(new_value: T)
                    do
                      value := new_value
                    end
                  end

                class Main
                  feature
                    demo()
                    do
                      let b: Box[Integer] := create Box[Integer]
                      b.set(42)
                    end
                  end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result)))))

(deftest test-generic-method-with-var-types
  (testing "Type checking with pre-existing var-types catches generic mismatches"
    (let [code "class Box [T]
                  feature
                    value: T

                    set(new_value: T)
                    do
                      value := new_value
                    end
                  end"
          ast (p/ast code)
          ;; Simulate REPL: b was previously defined as Box[Integer]
          var-types {"b" {:base-type "Box" :type-args ["Integer"]}}
          ;; Now check b.set("hello") as a top-level call
          call-ast {:type :program
                    :classes (:classes ast)
                    :calls [{:type :call
                             :target "b"
                             :method "set"
                             :args [{:type :string :value "hello"}]}]}
          result (tc/type-check call-ast {:var-types var-types})]
      (is (not (:success result)))
      (is (some #(re-find #"should be Integer, but got String" %)
                (map tc/format-type-error (:errors result)))))))

(deftest test-string-conversion-methods-typecheck
  (testing "String conversion methods resolve to concrete numeric types"
    (let [code "class Test
  feature
    parse_values() do
      let i: Integer := \"123\".to_integer()
      let i64: Integer := \"123\".to_integer64()
      let r: Real := \"3.14\".to_real()
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-string-to-real-not-integer
  (testing "String.to_real should not type-check as Integer"
    (let [code "class Test
  feature
    bad() do
      let i: Integer := \"3.14\".to_real()
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (seq (:errors result))))))

(deftest test-attachable-field-without-constructor-fails
  (testing "Attachable class field must be initialized by constructors"
    (let [code "class A
  feature
    show() do
      print(\"A\")
    end
end

class B
  feature
    a: A
    show() do
      a.show()
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (some #(re-find #"Attachable fields must be initialized by constructors" %)
                (map tc/format-type-error (:errors result)))))))

(deftest test-detachable-field-without-constructor-succeeds
  (testing "Detachable class field is allowed to remain uninitialized"
    (let [code "class A
  feature
    show() do
      print(\"A\")
    end
end

class B
  feature
    a: ?A
    show() do
      print(\"ok\")
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-attachable-field-must-be-initialized-by-all-constructors
  (testing "Every constructor must initialize attachable fields"
    (let [code "class A
  feature
    show() do
      print(\"A\")
    end
end

class B
  feature
    a: A
  create
    make_ok() do
      a := create A
    end
    make_bad() do
      print(\"skip\")
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (some #(re-find #"must initialize attachable fields: a" %)
                (map tc/format-type-error (:errors result)))))))

(deftest test-attachable-field-initialized-via-this-constructor-delegation
  (testing "A constructor that only initializes a field by delegating to a
sibling constructor via this.ctor(...) counts as initializing it"
    (let [code "class A
  feature
    show() do
      print(\"A\")
    end
end

class B
  feature
    a: A
  create
    make() do
      a := create A
    end
    make_via_delegation() do
      this.make()
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-attachable-field-not-initialized-through-delegation-cycle
  (testing "A pure this.ctor(...) delegation cycle initializes nothing, and is
still rejected rather than looping forever"
    (let [code "class A
  feature
    show() do
      print(\"A\")
    end
end

class B
  feature
    a: A
  create
    x() do
      this.y()
    end
    y() do
      this.x()
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (some #(re-find #"must initialize attachable fields: a" %)
                (map tc/format-type-error (:errors result)))))))

(deftest test-detachable-cannot-assign-to-attachable
  (testing "A detachable value cannot be assigned to attachable variable"
    (let [code "class A
  feature
    show() do
      print(\"A\")
    end
end

class B
  feature
    src: ?A
  create
    make() do
      src := create A
    end
    demo() do
      let dst: A := src
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (some #(re-find #"Cannot assign \?A to variable 'dst' of type A" %)
                (map tc/format-type-error (:errors result)))))))

(deftest test-detachable-feature-access-requires-nil-guard
  (testing "Calling a feature on detachable object without nil-guard should fail"
    (let [code "class A
  feature
    show() do
      print(\"A\")
    end
end

class B
  feature
    a: ?A
    demo() do
      a.show()
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (some #(re-find #"Cannot call feature 'show' on detachable" %)
                (map tc/format-type-error (:errors result)))))))

(deftest test-type-errors-include-source-location
  (testing "Type errors are reported with AST source line and column when available"
    (let [code "class A
  feature
    show() do
      print(\"A\")
    end
end

class B
  feature
    a: ?A
    demo() do
      a.show()
    end
end"
          result (tc/type-check (p/ast code))
          formatted (map tc/format-type-error (:errors result))]
      (is (not (:success result)))
      (is (some #(re-find #"Type error at line 12, column 7: Cannot call feature 'show' on detachable" %)
                formatted)))))

(deftest test-convert-in-and-condition-refines-then-branch
  (testing "Convert bindings nested under `and` are attached in the then branch"
    (let [code "class Node
  feature
    left: ?Node
end

function is_red(node: ?Node): Boolean do
  result := node /= nil
end

function fix(node: Node)
do
  if is_red(node.left) and convert node.left to left_child: Node then
    if is_red(left_child.left) then
      print(\"ok\")
    end
  end
end"
          result (tc/type-check (p/ast code))]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-detachable-feature-access-with-nil-guard-succeeds
  (testing "Calling a feature on detachable object inside `if a /= nil` should pass"
    (let [code "class A
  feature
    show() do
      print(\"A\")
    end
end

class B
  feature
    demo(a: ?A) do
      if a /= nil then
        a.show()
      end
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-detachable-feature-access-with-else-nil-guard-succeeds
  (testing "Calling a feature on detachable object inside the else branch of `if a = nil` should pass"
    (let [code "class A
  feature
    show() do
      print(\"A\")
    end
end

class B
  feature
    demo(a: ?A) do
      if a = nil then
        print(\"nil\")
      else
        a.show()
      end
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-detachable-feature-access-in-elseif-after-nil-guard-succeeds
  (testing "Elseif conditions inherit non-nil refinement after `if a = nil`"
    (let [code "class Node [K -> Comparable, V]
  create
    make(key: K, value: V) do
      this.key := key
      this.value := value
      this.left := nil
      this.right := nil
    end
  feature
    key: K
    value: ?V
    left: ?Node[K, V]
    right: ?Node[K, V]
end

function search [K, V] (node: ?Node[K, V], key: K): ?V
do
  if node = nil then
    result := nil
  elseif key < node.key then
    result := search(node.left, key)
  elseif key > node.key then
    result := search(node.right, key)
  else
    result := node.value
  end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-detachable-value-refines-in-elseif-after-nil-guard-succeeds
  (testing "Elseif branches can pass a nil-guarded detachable variable as an attachable value"
    (let [code "class Node [K -> Comparable, V]
  create
    make(key: K, value: V) do
      this.key := key
      this.value := value
      this.left := nil
      this.right := nil
    end
  feature
    key: K
    value: ?V
    left: ?Node[K, V]
    right: ?Node[K, V]

    set_left(n: ?Node[K, V]) do
      this.left := n
    end

    set_right(n: ?Node[K, V]) do
      this.right := n
    end

    set_value(v: V) do
      this.value := v
    end
end

function rebalance [K, V] (node: Node[K, V]): Node[K, V]
do
  result := node
end

function insert [K, V] (node: ?Node[K, V], key: K, value: V): Node[K, V]
do
  if node = nil then
    result := create Node[K, V].make(key, value)
  elseif key < node.key then
    node.set_left(insert(node.left, key, value))
    result := rebalance(node)
  elseif key > node.key then
    node.set_right(insert(node.right, key, value))
    result := rebalance(node)
  else
    node.set_value(value)
    result := node
  end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result) (pr-str (:errors result)))
      (is (empty? (:errors result))))))

(deftest test-default-create-disallowed-when-constructors-exist
  (testing "create B without constructor should fail if class B defines constructors"
    (let [code "class A
  feature
    show() do
      print(\"A\")
    end
end

class B
  feature
    x: Integer
    a: A
  create
    m1(a: A) do
      x := 10
      this.a := a
    end
    m2(a: A) do
      this.a := a
      x := 20
    end
  feature
    show() do
      print(x)
      a.show()
    end
end

class Main
  feature
    run() do
      let b: B := create B
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (some #(re-find #"defines constructors; use an explicit constructor call" %)
                (map tc/format-type-error (:errors result)))))))

(deftest test-explicit-create-allowed-when-constructors-exist
  (testing "create B.m1(...) should pass when class B defines constructors"
    (let [code "class A
  feature
    show() do
      print(\"A\")
    end
end

class B
  feature
    x: Integer
    a: A
  create
    m1(a: A) do
      x := 10
      this.a := a
    end
  feature
    show() do
      print(x)
      a.show()
    end
end

class Main
  feature
    run() do
      let a: A := create A
      let b: B := create B.m1(a)
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-bare-create-call-syntax-is-rejected
  (testing "create B(...) is rejected; explicit constructor syntax is required"
    (let [code "class Rectangle
  create
    make(w, h: Real) do
      width := w
      height := h
    end
  feature
    width: Real
    height: Real
end

class Main
  feature
    run() do
      let r: Rectangle := create Rectangle(4.0, 6.0)
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (some #(re-find #"Invalid create syntax for Rectangle" %)
                (map tc/format-type-error (:errors result)))))))

(deftest test-inherited-constructor-create
  (testing "Constructor lookup in create() supports inheritance"
    (let [code "class A
  feature
    x: Integer
  create
    make(x: Integer) do
      this.x := x
    end
end

class B inherit A
end

class Test
  feature
    demo() do
      let b: A := create B.make(20)
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-deferred-class-direct-instantiation-disallowed
  (testing "create A should fail when A is deferred"
    (let [code "deferred class A
  feature
    f(i: Integer): Boolean do end
end

class Main
  feature
    demo() do
      let a: A := create A
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (some #(re-find #"Cannot instantiate deferred class A" %)
                (map tc/format-type-error (:errors result)))))))

(deftest test-deferred-parent-child-instantiation-allowed
  (testing "create B is valid when B inherits deferred A and assigned to A"
    (let [code "deferred class A
  feature
    f(i: Integer): Boolean do end
end

class B inherit A
  feature
    f(i: Integer): Boolean do
      result := i > 0
    end
end

class Main
  feature
    demo() do
      let a: A := create B
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-concrete-class-must-implement-inherited-deferred-method
  (testing "a non-deferred class that skips an inherited deferred method fails to type-check"
    (let [code "deferred class Shape
  feature
    colour: String
    area(): Real deferred
    perimeter(): Real deferred
end

class Circle inherit Shape
  create
    make(c: String, r: Real) do
      colour := c
      radius := r
    end
  feature
    radius: Real
    perimeter(): Real do
      result := 2.0 * 3.14159 * radius
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (some #(re-find #"Circle.*does not implement deferred method 'area'" %)
                (map tc/format-type-error (:errors result)))))))

(deftest test-concrete-class-implementing-all-deferred-methods-type-checks
  (testing "a class that overrides every inherited deferred method type-checks fine"
    (let [code "deferred class Shape
  feature
    colour: String
    set_colour(c: String) do colour := c end
    area(): Real deferred
    perimeter(): Real deferred
end

class Square inherit Shape
  create
    make(c: String, s: Real) do
      set_colour(c)
      side := s
    end
  feature
    side: Real
    area(): Real do
      result := side * side
    end
    perimeter(): Real do
      result := 4.0 * side
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-non-deferred-class-cannot-declare-its-own-deferred-method
  (testing "a plain class with a body-less `deferred` method fails even with no inheritance involved"
    (let [code "class Widget
  feature
    render(): String deferred
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (not (:success result)))
      (is (some #(re-find #"Widget.*does not implement deferred method 'render'" %)
                (map tc/format-type-error (:errors result)))))))

(deftest test-deferred-subclass-may-leave-deferred-method-unimplemented
  (testing "a deferred subclass is not required to implement inherited deferred methods"
    (let [code "deferred class Shape
  feature
    area(): Real deferred
    perimeter(): Real deferred
end

deferred class Polygon inherit Shape
  feature
    perimeter(): Real do
      result := 0.0
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-function-value-classes-need-not-implement-every-call-arity
  (testing "a top-level function, an anonymous fn, and a spawn closure all inherit
            the builtin Function class (call0..call32, all deferred) and only
            implement the single call<N> matching their own arity -- the deferred-
            method-implemented check must not require the other 32"
    (let [code "function choose(flag: Boolean): String
do
  if flag then
    result := \"yes\"
  else
    result := \"no\"
  end
end

class Main
  feature
    demo() do
      let inc := fn (n: Integer): Integer do
        result := n + 1
      end
      print(inc(41))
      print(choose(false))
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-builtin-comparable-constraints
  (testing "Built-in scalar types satisfy Comparable generic constraints"
    (let [code "class Sorted_Box [T -> Comparable]
  feature
    value: T
  create
    make(v: T) do
      value := v
    end
end

class Main
  feature
    demo() do
      let s1: Sorted_Box[String] := create Sorted_Box[String].make(\"x\")
      let s2: Sorted_Box[Integer] := create Sorted_Box[Integer].make(10)
      let s3: Sorted_Box[Boolean] := create Sorted_Box[Boolean].make(true)
      let s4: Sorted_Box[Char] := create Sorted_Box[Char].make(#A)
    end
end"
          ast (p/ast code)
          result (tc/type-check ast)]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-array-sort-requires-sortable-elements
  (testing "Array.sort accepts built-in sortable types and Comparable classes"
    (let [ok-code "class Box inherit Comparable
  feature
    value: Integer
  create
    make(value: Integer) do
      this.value := value
    end
  feature
    compare(other: Any): Integer do
      if convert other to b: Box then
        result := value.compare(b.value)
      end
    end
end

class Main
  feature
    demo() do
      let xs: Array[Integer] := [10, 2, 3]
      let ys: Array[Box] := [create Box.make(2), create Box.make(1)]
      let a: Array[Integer] := xs.sort
      let b: Array[Box] := ys.sort
    end
end"
          ok-result (tc/type-check (p/ast ok-code))
          bad-code "class Box
  feature
    value: Integer
  create
    make(value: Integer) do
      this.value := value
    end
end

class Main
  feature
    demo() do
      let ys: Array[Box] := [create Box.make(2), create Box.make(1)]
      let b := ys.sort
    end
end"
          bad-result (tc/type-check (p/ast bad-code))]
      (is (:success ok-result))
      (is (empty? (:errors ok-result)))
      (is (false? (:success bad-result)))
      (is (some #(str/includes? (tc/format-type-error %) "Array.sort requires elements of a built-in sortable type or Comparable")
                (:errors bad-result))))))

(deftest test-array-sort-with-comparator-function
  (testing "Array.sort(compareFn) accepts a Function comparator and returns Array[T]"
    (let [ok-code "class Main
  feature
    demo() do
      let xs: Array[Integer] := [10, 2, 3]
      let sorted: Array[Integer] := xs.sort(fn(a: Integer, b: Integer): Integer do
        result := b - a
      end)
    end
end"
          bad-code "class Main
  feature
    demo() do
      let xs: Array[Integer] := [10, 2, 3]
      let sorted := xs.sort(123)
    end
end"
          ok-result (tc/type-check (p/ast ok-code))
          bad-result (tc/type-check (p/ast bad-code))]
      (is (:success ok-result))
      (is (empty? (:errors ok-result)))
      (is (false? (:success bad-result)))
      (is (some #(str/includes? (tc/format-type-error %) "Expected Function, got Integer")
                (:errors bad-result))))))

(deftest test-array-reverse-types-as-array-expression
  (testing "Array.reverse remains an Array[T] expression so it composes with type_of"
    (let [code "class Main
  feature
    demo(): String
    do
      let numbers: Array[Integer] := [1, 2, 3]
      result := type_of(numbers.reverse)
    end
end"
          result (tc/type-check (p/ast code))]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-regex-validate-types-as-boolean-expression
  (testing "__regex_validate remains a Boolean expression so it composes with print and control flow"
    (let [code "class Main
  feature
    demo()
    do
      if __regex_validate(\"a+\", \"\") then
        print(\"ok\")
      end
    end
end"
          result (tc/type-check (p/ast code))]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-contextual-map-any-literal-typing
  (testing "typed collection literals can widen nested heterogeneous map values to Any"
    (let [code "let books: Array[Map[String, Any]] := [
  {\"title\": \"Dune\", \"author\": \"Frank Herbert\", \"year\": 1965},
  {\"title\": \"Neuromancer\", \"author\": \"William Gibson\", \"year\": 1984},
  {\"title\": \"Foundation\", \"author\": \"Isaac Asimov\", \"year\": 1951}
]"
          result (tc/type-check (p/ast code))]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-user-defined-methods-can-overload-by-arity
  (testing "user-defined methods with the same name dispatch by arity"
    (let [code "class Greeter
feature
  greet(): String
  do
    result := \"hello\"
  end

  greet(name: String): String
  do
    result := \"hello, \" + name
  end
end

class Main
feature
  demo() do
    let g: Greeter := create Greeter
    print(g.greet())
    print(g.greet(\"Ada\"))
  end
end"
          result (tc/type-check (p/ast code))]
      (is (:success result))
      (is (empty? (:errors result))))))

(deftest test-type-alias-resolves-across-repl-inputs
  (testing "a variable declared with an alias type resolves its methods when the
            alias is supplied via :type-aliases and the var via :var-types, as the
            REPL does across separate inputs"
    (let [alias-ast (p/ast "declare type Matrix = Array[Array[Real]]")
          use-ast (assoc (p/ast "m.get(0).get(1)")
                         :type-aliases (:type-aliases alias-ast))
          result (tc/type-check use-ast {:var-types {"m" "Matrix"}})]
      (is (:success result))
      (is (empty? (:errors result)))))
  (testing "a function-typed alias variable can be invoked across inputs"
    (let [alias-ast (p/ast "declare type Transformer = Function(n: Integer): Integer")
          use-ast (assoc (p/ast "double.call1(21)")
                         :type-aliases (:type-aliases alias-ast))
          result (tc/type-check use-ast {:var-types {"double" "Transformer"}})]
      (is (:success result))))
  (testing "assigning an incompatible value to an alias-typed variable still fails"
    (let [code "declare type Transformer = Function(n: Integer): Integer
                let bad: Transformer := 5"
          result (tc/type-check (p/ast code))]
      (is (not (:success result)))
      (is (seq (:errors result))))))

(deftest test-function-value-call-uses-declared-return-type
  (testing "calling a Function value with an explicit signature yields its
            declared return type, not the generic Any"
    (let [ftype (:type-expr (first (:type-aliases
                                    (p/ast "declare type T = Function(n: Integer): Integer"))))
          opts {:classes [] :imports [] :var-types {"double" ftype}}]
      (is (= "Integer"
             (tc/infer-expression-type
              (first (:statements (p/ast "double.call1(10)"))) opts)))
      (is (= "Integer"
             (tc/infer-expression-type
              (first (:statements (p/ast "double(10)"))) opts)))))
  (testing "a bare Function (no signature) still yields Any from a callN"
    (let [opts {:classes [] :imports [] :var-types {"g" "Function"}}]
      (is (= "Any"
             (tc/infer-expression-type
              (first (:statements (p/ast "g.call1(10)"))) opts))))))

(deftest infer-expression-type-is-class-order-independent
  ;; collect-class-info type-checks each constant initializer eagerly, so a class
  ;; whose constant reads another class must be collected after it. The best-effort
  ;; env used during lowering receives classes in arbitrary (hash) order; a
  ;; fixpoint collection retries blocked classes, so a bad order no longer swallows
  ;; the result as nil (which surfaced downstream as "Unable to infer expression
  ;; type during lowering").
  (testing "inference does not depend on the order classes are supplied in"
    (let [cs (:classes (p/ast "class Point
  feature
    once x: Integer
  create make(px: Integer) do x := px end
end
class Holder
  feature
    ORIGIN = create Point.make(0)
end"))
          point  (first (filter #(= "Point" (:name %)) cs))
          holder (first (filter #(= "Holder" (:name %)) cs))]
      ;; [holder point] is the failing order: the constant reader precedes its class.
      (doseq [order [[point holder] [holder point]]]
        (is (= "Integer"
               (tc/infer-expression-type {:type :integer :value 255} {:classes order}))
            (str "literal must infer regardless of order: " (mapv :name order)))
        (is (= "Point"
               (tc/infer-expression-type
                {:type :create :class-name "Point" :constructor "make"
                 :args [{:type :integer :value 0}]}
                {:classes order}))
            (str "create must infer regardless of order: " (mapv :name order)))))))

(deftest test-type-alias-function-parameter
  (testing "a parameter declared with a Function-alias type can be invoked, and
            the function can be called with a matching argument"
    (let [code "declare type Transformer = Function(n: Integer): Integer
                function apply_twice(f: Transformer, n: Integer): Integer do
                  result := f(f(n))
                end
                let d: Transformer := fn (n: Integer): Integer do result := n * 2 end
                apply_twice(d, 3)"
          result (tc/type-check (p/ast code))]
      (is (:success result))
      (is (empty? (:errors result)))))
  (testing "an alias-typed parameter is not mistaken for a generic type parameter;
            passing an incompatible argument is rejected"
    (let [code "declare type Transformer = Function(n: Integer): Integer
                function apply_twice(f: Transformer, n: Integer): Integer do
                  result := f(f(n))
                end
                apply_twice(5, 3)"
          result (tc/type-check (p/ast code))]
      (is (not (:success result)))
      (is (seq (:errors result))))))

(deftest test-free-function-wrong-arity-reports-function-and-counts
  (testing "calling a free function with the wrong number of arguments reports the
            function name and arg counts, not an opaque `callN` lookup failure"
    (let [too-few "function gcd(a, b: Integer): Integer
                   do
                     if b = 0 then result := a else result := gcd(a % b) end
                   end"
          too-few-result (tc/type-check (p/ast too-few))
          too-many "function gcd(a, b: Integer): Integer
                    do
                      result := gcd(a, b, a)
                    end"
          too-many-result (tc/type-check (p/ast too-many))]
      (is (not (:success too-few-result)))
      (is (some #(str/includes? (:message %)
                                "Function `gcd` takes 2 arguments, only 1 given")
                (:errors too-few-result))
          (pr-str (:errors too-few-result)))
      (is (not (str/includes? (str (:errors too-few-result)) "call1")))
      (is (not (:success too-many-result)))
      (is (some #(str/includes? (:message %)
                                "Function `gcd` takes 2 arguments, 3 given")
                (:errors too-many-result))
          (pr-str (:errors too-many-result))))))

(deftest test-unexpected-internal-exception-becomes-error-result
  (testing "a non-ExceptionInfo fault during checking returns a failure result, not a raw throw"
    ;; type-check must always return a result map; internal shape faults (e.g. a
    ;; ClassCastException from an unexpected AST) must be caught and reported
    ;; rather than escaping to the caller (REPL/CLI). Force such a fault by making
    ;; a helper called inside check-program throw a plain RuntimeException.
    (let [ast (p/ast "let x: Integer := 1")]
      (with-redefs [tc/check-statement (fn [& _] (throw (RuntimeException. "boom")))]
        (let [result (tc/type-check ast)]
          (is (false? (:success result)))
          (is (seq (:errors result)))
          (is (some #(str/includes? (:message %) "boom") (:errors result))
              (pr-str (:errors result))))))))

(deftest test-enum-parent-constant-resolves-regardless-of-class-set
  (testing "an enum union whose parent constants read its variants type-checks alongside sibling classes"
    ;; The first collection pass type-checks constant initializers eagerly and
    ;; relies on dependency-first ordering. An `enum union` desugars to variant
    ;; classes (INR, USD) followed by the parent Currency, whose auto-generated
    ;; constants read them (`Currency.INR = create INR.make()`). Deduplicating the
    ;; class list through a hash map + `vals` reordered classes into hash-bucket
    ;; order, so for some class-name sets the parent landed before its variants and
    ;; the constant failed with "Undefined class: INR". The class names below are a
    ;; set that triggered that ordering; ordering is now preserved.
    (let [code "enum union Currency
                  INR
                  USD
                end

                class Money
                feature
                  value: Real
                  currency: Currency
                create make(c: Currency, v: Real) do value := v  currency := c end
                end

                function sum_of(): Money
                do
                  result := create Money.make(Currency.INR, 1.0)
                end

                sealed deferred class Order
                  feature
                    tag: Integer
                  create init(t: Integer) do tag := t end
                end

                class Draft inherit Order create make() do Order.init(0) end end

                class Placed
                  inherit Order
                  feature
                    total: Money
                  create make(t: Money) do Order.init(1)  total := t end
                end

                class Shipped inherit Order create make() do Order.init(2) end end"
          result (tc/type-check (p/ast code))]
      (is (:success result) (pr-str (:errors result)))
      (is (empty? (:errors result))))))

;;
;; Undefined-type validation
;;

(defn- error-messages [result]
  (mapv :message (:errors result)))

(deftest test-undefined-type-reported-in-every-position
  (testing "an undefined type name is a compiler error wherever it is written"
    ;; Each annotation position names a distinct undefined type so the messages
    ;; are unambiguous. Positions (12): generic constraint, parent type-arg (on a
    ;; known generic parent), field, detachable field, method param, method
    ;; return, method local, constructor param, function param, function return,
    ;; function local, and a top-level let. A bare undefined parent is covered
    ;; separately by test-undefined-parent-class.
    (let [code "class Base[X] feature slot: X create make(v: X) do slot := v end end

                class Bad[T -> Bogus1] inherit Base[Bogus3]
                feature
                  fld: Bogus4
                  opt: ?Bogus5
                  meth(p: Bogus6): Bogus7
                  do
                    let loc: Bogus8 := p
                  end
                create make(c: Bogus9) do end end

                function helper(x: Bogus10): Bogus11
                do
                  let z: Bogus12 := x
                end

                let top: Bogus13 := 1"
          ;; above the default reporting cap of 10, which this is not about
          result (tc/type-check (p/ast code) {:max-errors 20})
          msgs (error-messages result)
          expected [1 3 4 5 6 7 8 9 10 11 12 13]]
      (is (false? (:success result)))
      ;; Every position surfaces at once (not just the first).
      (is (= (count expected) (count msgs)) (pr-str msgs))
      (doseq [n expected]
        (is (some #(str/includes? % (str "Undefined type: Bogus" n)) msgs)
            (str "missing Bogus" n " in " (pr-str msgs)))))))

(deftest test-undefined-type-error-bound
  (testing ":max-undefined-type-errors caps how many undefined types are collected"
    (let [code "class A
                feature
                  a: Bogus1
                  b: Bogus2
                  c: Bogus3
                  d: Bogus4
                create make() do end end"
          result (tc/type-check (p/ast code) {:max-undefined-type-errors 2})]
      (is (false? (:success result)))
      (is (= 2 (count (:errors result)))))))

(deftest test-known-types-not-flagged-as-undefined
  (testing "builtins, defined classes, generic params, aliases and detachables pass"
    (let [code "declare type Id = Integer

                class Container[T -> Comparable] inherit Any
                feature
                  item: T
                  tag: Id
                  maybe: ?String
                  nums: Array[Integer]
                  pair: Map[String, T]
                  peer: ?Container[T]
                  swap(other: Container[T]): T
                  do
                    let tmp: T := item
                    result := tmp
                  end
                create make(v: T) do item := v end
                end

                let box: Container[Integer] := create Container.make(1)"
          result (tc/type-check (p/ast code))]
      (is (:success result) (pr-str (:errors result)))
      (is (empty? (:errors result))))))

(deftest test-free-function-bare-generic-letter-must-be-declared
  (testing "a `function` can no longer imply `[G]` from a bare capital-letter type in its signature"
    (let [code "function every_other(xs: Array[G]): Array[G]
                do
                  result := xs
                end"
          result (tc/type-check (p/ast code))
          msgs (error-messages result)]
      (is (false? (:success result)))
      (is (some #(str/includes? % "Undefined type: G") msgs) (pr-str msgs)))))

(deftest test-anonymous-function-bare-generic-letter-must-be-declared
  (testing "a `fn(...)` lambda can no longer imply `[T]` from a bare capital-letter type either"
    (let [code "let f := fn(x: T): T do result := x end"
          result (tc/type-check (p/ast code))
          msgs (error-messages result)]
      (is (false? (:success result)))
      (is (some #(str/includes? % "Undefined type: T") msgs) (pr-str msgs)))))

(deftest test-unrelated-class-generic-name-does-not-authorize-undeclared-function-generic
  (testing "another class declaring `[G]` elsewhere in the file must not make a bare, undeclared `G` pass for an unrelated function"
    (let [code "class Box [G]
                feature
                  value: G
                create make(v: G) do value := v end
                end

                function every_other(xs: Array[G]): Array[G]
                do
                  result := xs
                end"
          result (tc/type-check (p/ast code))
          msgs (error-messages result)]
      (is (false? (:success result)))
      (is (some #(str/includes? % "Undefined type: G") msgs) (pr-str msgs)))))

(deftest test-distinct-generic-params-are-not-interchangeable
  (testing "two distinct, properly-declared generic parameters are not silently compatible with each other"
    (let [code "function every_other [G, T] (xs: Array[G]): Array[T]
                do
                  result := []
                  from
                    let i := 0
                  until
                    i = xs.length
                  do
                    if i % 2 = 0 then result.add(xs.get(i)) end
                    i := i + 1
                  end
                end"
          result (tc/type-check (p/ast code))
          msgs (error-messages result)]
      (is (false? (:success result)))
      (is (some #(str/includes? % "should be T, but got G") msgs) (pr-str msgs)))))

(deftest test-generic-function-relating-two-params-through-a-function-arg-succeeds
  (testing "a generic parameter that only flows from one to another through an actual G -> T Function argument still checks out"
    (let [code "function transform [G, T] (x: G, f: Function(v: G): T): T
                do
                  result := f(x)
                end"
          result (tc/type-check (p/ast code))]
      (is (:success result) (pr-str (:errors result)))
      (is (empty? (:errors result))))))

(deftest test-single-generic-param-not-compatible-with-concrete-type
  (testing "an unconstrained generic parameter is opaque: it cannot be assigned into a concretely-typed slot"
    (let [code "function f [G] (x: G): Integer
                do
                  result := x
                end"
          result (tc/type-check (p/ast code))
          msgs (error-messages result)]
      (is (false? (:success result)))
      (is (some #(str/includes? % "Cannot assign G to variable 'result' of type Integer") msgs) (pr-str msgs)))))

(deftest test-generic-constraint-checked-against-inferred-call-argument
  (testing "an argument inferred to bind a constrained generic parameter must itself satisfy the constraint"
    (let [code "class Animal
                feature
                  speak(): String do result := \"...\" end
                end

                function describe [G -> Animal] (x: G): String
                do
                  result := x.speak()
                end

                print(describe(42))"
          result (tc/type-check (p/ast code))
          msgs (error-messages result)]
      (is (false? (:success result)))
      (is (some #(str/includes? % "does not satisfy constraint Animal") msgs) (pr-str msgs)))))

(deftest test-duplicate-class-is-a-type-error
  (testing "a class defined twice in one program is reported, at the second definition"
    (let [code "class Point
                feature
                  x: Integer
                end

                class Point
                feature
                  y: Integer
                end"
          result (tc/type-check (p/ast code))
          msgs (error-messages result)]
      (is (false? (:success result)))
      (is (some #(str/includes? % "Class 'Point' is defined more than once (at lines 1 and 6)") msgs)
          (pr-str msgs)))))

(deftest test-explicit-type-argument-constraint-error-is-readable
  (testing "a type argument that fails its constraint is shown as Nex writes it, not as internal data"
    (let [code "class Sorted_List [G -> Comparable]
                create
                  make() do
                  end
                end

                let a: Sorted_List[Array[Integer]] := create Sorted_List[Array[Integer]].make()"
          result (tc/type-check (p/ast code))
          msgs (error-messages result)]
      (is (false? (:success result)))
      (is (some #(str/includes? % "Type argument Array[Integer] does not satisfy constraint Comparable") msgs)
          (pr-str msgs))
      (is (not-any? #(str/includes? % ":base-type") msgs) (pr-str msgs)))))

(deftest test-generic-constraint-satisfied-by-inferred-call-argument-succeeds
  (testing "an argument that does satisfy the constraint still checks out"
    (let [code "class Animal
                feature
                  speak(): String do result := \"...\" end
                end

                class Dog inherit Animal
                create make() do end
                feature
                  speak(): String do result := \"Woof\" end
                end

                function describe [G -> Animal] (x: G): String
                do
                  result := x.speak()
                end

                let d: Dog := create Dog.make()
                print(describe(d))"
          result (tc/type-check (p/ast code))]
      (is (:success result) (pr-str (:errors result)))
      (is (empty? (:errors result))))))

(deftest test-generic-value-upcast-to-its-constraint-succeeds
  (testing "a constrained generic parameter's value can be assigned to a slot typed as its own constraint"
    (let [code "class Animal
                feature
                  speak(): String do result := \"...\" end
                end

                function describe [G -> Animal] (x: G): String
                do
                  let a: Animal := x
                  result := a.speak()
                end"
          result (tc/type-check (p/ast code))]
      (is (:success result) (pr-str (:errors result)))
      (is (empty? (:errors result))))))

(deftest test-same-generic-name-bound-inconsistently-in-one-call-rejected
  (testing "the same generic name used twice in a signature must resolve to one consistent type per call"
    (let [code "function transform [G] (x: G, f: Function(v: G): G): G
                do
                  result := f(x)
                end

                print(transform(5, fn(v: Integer): String do result := \"n=\" + v end))"
          result (tc/type-check (p/ast code))
          msgs (error-messages result)]
      (is (false? (:success result)))
      (is (some #(str/includes? % "Conflicting inferred types for generic parameter G") msgs) (pr-str msgs)))))

;; Regression (backend-alignment C3a): `ClassName.field` (a class-qualified
;; field access, no call parens) used to fall through check-class-constant-
;; access's method/constant lookups straight to "Any" with no diagnostic —
;; type-checking silently, then failing only later at lowering or
;; interpretation with a message naming neither the construct nor a fix.
;; Rejected at type-check time now, naming the field and the supported
;; alternative (a routine, which does support `ClassName.routine(...)`
;; dispatch).
;; `Parent.field` reads: originally rejected outright (a field falling
;; through to `Any` unchecked, backend-alignment C3a); now a real, supported
;; form, letting a diamond-inheriting class read one specific ancestor
;; path's copy the same way `Parent.routine()` already picks one ancestor
;; path's routine.
(deftest test-class-qualified-field-read-succeeds
  (testing "`Parent.field` (no call parens) type-checks as a read of that
            field, the same as `Parent.routine()` already does for a routine"
    (let [code "class First
                feature
                  k: Integer
                create
                  init(v: Integer) do k := v end
                end

                class Second
                inherit First
                create
                  init do super.init(10) end
                end

                class Third
                inherit First
                create
                  make do super.init(20) end
                end

                class Fourth
                inherit Second, Third
                create
                  init
                  do
                    Second.init
                    Third.make
                  end
                feature
                  total: Integer do result := Second.k + Third.k end
                end"
          result (tc/type-check (p/ast code))]
      (is (:success result) (pr-str (:errors result))))))

;; Field *assignment* has no such qualified form: a write is confined to the
;; field's own declaring class regardless of receiver spelling (bare,
;; `this.`, `super.`, or an explicit ancestor name), so `Parent.field := v`
;; is rejected the same way `this.field := v` already is for an inherited
;; field — naming the ancestor changes nothing about who may write it.
(deftest test-class-qualified-field-write-is-rejected
  (testing "`Parent.field := v` is rejected, naming the field's real
            declaring class"
    (let [code "class First
                feature
                  k: Integer
                create
                  init(v: Integer) do k := v end
                end

                class Second
                inherit First
                create
                  init do super.init(10) end
                feature
                  reset do Second.k := 0 end
                end

                let s := create Second.init"
          result (tc/type-check (p/ast code))
          msgs (error-messages result)]
      (is (false? (:success result)))
      (is (some #(str/includes? % "Cannot assign to field k outside of class First") msgs)
          (pr-str msgs)))))

(deftest test-class-qualified-routine-access-still-works
  (testing "`Parent.routine(...)` — the supported form of the same syntax —
            is unaffected by rejecting the field case"
    (let [code "class First
                feature
                  k: Integer
                create
                  init(v: Integer) do k := v end
                end

                class Second
                inherit First
                feature
                  get_k: Integer do result := k end
                create
                  init do super.init(10) end
                end

                class Third
                inherit First
                feature
                  get_k2: Integer do result := k end
                create
                  make do super.init(20) end
                end

                class Fourth
                inherit Second, Third
                create
                  init
                  do
                    Second.init
                    Third.make
                  end
                feature
                  total: Integer do result := Second.get_k() + Third.get_k2() end
                end"
          result (tc/type-check (p/ast code))]
      (is (:success result) (pr-str (:errors result))))))

(deftest test-calling-a-field-with-parens-names-the-field
  (testing "`x.f()` on a field says it is a field, not \"did you mean `f`\""
    (let [code "class Cons
                feature
                  head: Integer
                  tail: Function(): Cons
                create
                  make(h: Integer, t: Function(): Cons) do head := h tail := t end
                end

                function f(xs: Cons): Integer do
                  result := xs.head()
                end

                function g(xs: Cons): Cons do
                  result := xs.tail()
                end"
          msgs (map :message (:errors (tc/type-check (p/ast code))))]
      (is (not-any? #(re-find #"Did you mean" %) msgs) (pr-str msgs))
      (is (some #(re-find #"`head` is a field of Cons \(of type Integer\), not a routine.*without `\(\)`" %) msgs)
          (pr-str msgs))
      (is (some #(re-find #"`tail` is a field of Cons \(of type Function\(\): Cons\), not a routine.*bind it first" %) msgs)
          (pr-str msgs)))))
