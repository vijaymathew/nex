# A Short Tutorial to Nex

This tutorial is a compact, linear introduction to Nex in small steps, with complete examples.

Unless noted otherwise, snippets are REPL-friendly fragments.

## 1. A First Program

Nex programs are built from class declarations, function declarations, and calls.

```nex
print("Hello, Nex")
```

Comments start with `--`:

```nex
-- This line is ignored by the compiler/interpreter
print("Hello again")
```

## 2. Values, Variables, and Types

Variables are introduced with `let` and assigned with `:=`.

```nex
let name: String := "Ada"
let age: Integer := 12
let height: Real := 1.52
let ok: Boolean := true
```

In the REPL, type annotations are optional by default:

```nex
let x := 10
let y := x + 5
```

Built-in scalar types include:

- `Integer`
- `Byte` (an unsigned 8-bit value, `0..255`; see the scalar types reference)
- `Real`
- `Char`
- `Boolean`
- `String`

Detachable (nullable) types use a leading `?`:

```nex
let maybe_name: ?String := nil
```

## 3. Expressions and Operators

Arithmetic:

```nex
let a := 10 + 2 * 3
let b := (10 + 2) * 3
let c := 10 % 3
let d := 2 ^ 8
```

Comparison and boolean logic:

```nex
let e := a = b
let f := a /= b
let g := (a > 5) and (b < 40)
let h := not g
```

Operator precedence follows conventional order: unary, multiplicative, additive, comparison, equality, `and`, `or`.

## 4. Control Flow

### 4.1 Conditional execution

```nex
if age >= 18 then
  print("adult")
elseif age >= 13 then
  print("teen")
else
  print("child")
end
```

### 4.2 Expression-level choice

`when` is an expression, so it can appear on the right-hand side:

```nex
let category := when age >= 18 then "adult" else "minor" end
```

### 4.3 Case analysis

```nex
case age of
  0, 1, 2 then print("small")
  3, 4, 5 then print("medium")
  else print("large")
end
```

Each `then` branch takes a statement. If you need multiple statements, use a scoped `do ... end` block.

## 5. Repetition

### 5.1 `from ... until ... do ... end`

```nex
from
  let i: Integer := 1
until
  i > 5
do
  print(i)
  i := i + 1
end
```

### 5.2 `repeat`

```nex
repeat 3 do
  print("tick")
end
```

### 5.3 `across`

```nex
across [10, 20, 30] as x do
  print(x)
end
```

`across` also works with strings, maps and anything that exposes a `cursor`.

## 6. Functions

Top-level functions:

```nex
function greet(name: String) do
  print("Hello, " + name)
end

function double(n: Integer): Integer do
  result := n * 2
end
```

Call forms:

```nex
greet("Bob")
print(double(5))
```

Anonymous functions use `fn`:

```nex
let inc := fn (n: Integer): Integer do
  result := n + 1
end

print(inc(10))
```

## 7. Data Structures

### 7.1 Arrays

```nex
let xs: Array [Integer] := [1, 2, 3]
print(xs.get(0))
```

### 7.2 Maps

```nex
let m: Map [String, String] := {"name": "Nex", "kind": "language"}
print(m.get("name"))
```

Array and map literals are expressions, so they can be nested.

### 7.3 Sets

```nex
let ids: Set[Integer] := #{1, 2, 3}
print(ids.contains(2))
print(ids.union(#{4}))
```

An empty set uses `#{}`:

```nex
let empty_ids: Set[Integer] := #{}
```

### 7.4 Tasks and Channels

`spawn` starts a lightweight concurrent task:

```nex
let t: Task[Integer] := spawn do
  result := 40 + 2
end

print(t.await)
```

If a task does not produce a value, use plain `Task`:

```nex
let t: Task := spawn do
  print("working")
end

t.await
```

Tasks can also be timed or cancelled:

```nex
print(t.await(100))
print(t.cancel)
print(t.is_cancelled)
```

Task groups can be joined in two ways:

```nex
print(await_any([t1, t2]))
print(await_all([t1, t2]))
```

Channels let tasks exchange values safely:

```nex
let ch: Channel[Integer] := create Channel[Integer]

spawn do
  ch.send(42)
end

print(ch.receive)
ch.close
```

By default, channels are unbuffered: `send` and `receive` rendezvous, so each side waits for the other.

For buffered communication:

```nex
let ch: Channel[Integer] := create Channel[Integer].with_capacity(2)
ch.send(1)
ch.send(2)
print(ch.size)
```

Non-blocking probes are also available:

```nex
print(ch.try_send(3))
print(ch.try_receive)
```

Timed channel operations use the same feature names with an extra timeout argument:

```nex
print(ch.send(3, 50))
print(ch.receive(50))
```

Use `select` when you want to react to whichever channel operation is ready first, or to a task that has already finished:

```nex
select
  when inbox.receive as msg then
    print(msg)
  when worker.await as value then
    print(value)
  when control.receive as signal then
    print(signal)
  timeout 100 then
    print("timed out")
  else
    print("idle")
end
```

`select` uses channel readiness checks for channels and `is_done` checks for tasks. Task clauses use `Task.await`, but only become selectable after the task has already completed. If no clause is ready and there is no `else`, `select` waits until one becomes ready. If a `timeout` clause is present, that body runs once the timeout expires.

For the precise concurrency semantics and runtime design, see the [Concurrency Guide](docs/definition-of-nex/concurrency.html).

## 8. Classes and Objects

A class groups fields and methods.

```nex
class Counter
  create
    make(start: Integer) do
      this.value := start
    end

  feature
    value: Integer

    inc() do
      this.value := this.value + 1
    end

    current(): Integer do
      result := value
    end
end
```

Construction uses `create`:

```nex
let c: Counter := create Counter.make(10)
c.inc
print(c.current)
```

Parameterless calls may omit parentheses (`c.inc`, `c.current`).

## 9. Generic Classes

```nex
class Box [T]
  create
    make(initial: T) do
      this.value := initial
    end

  feature
    value: T

    get(): T do
      result := value
    end
end
```

With constraints:

```nex
class Sorted_Map [K -> Comparable, V]
  feature
    key: K
    value: V
end
```

## 10. Inheritance

```nex
class Animal
  feature
    name: String

    speak do
      print(name)
    end
  create
    named(name: String) do
      this.name := name
    end
end

class Dog
  inherit Animal
  feature
    speak do
      print(name + " says woof")
    end
end

let a: Animal := create Animal.named("Ko")
a.speak -- "Ko"
let d: Animal := create Dog.named("Ki")
d.speak -- "Ki says woof"
```

Nex supports inheritance with `inherit` for code reuse and specialization.

## 11. Design by Contract

Contracts are first-class in Nex.

```nex
class Wallet
  feature
    money: Real

    spend(amount: Real)
      require
        non_negative_amount: amount >= 0.0
        enough: amount <= money
      do
        this.money := money - amount
      ensure
        decreased: money = old money - amount
      end

    create
      with_balance(amount: Real) do
        money := amount
      end

  invariant
    never_negative: money >= 0.0
end

let w: Wallet := create Wallet.with_balance(-10.0)
Error: Class invariant violation: never_negative
```

With a valid balance the methods run, and a broken precondition is reported the same way:

```nex
let w: Wallet := create Wallet.with_balance(10.2)
w.spend(9.0)
w.money -- 1.1999999999999993
w.spend(2.0) -- Error: Precondition violation: enough
```

Use contracts to state assumptions (`require`), guarantees (`ensure`), and global consistency rules (`invariant`).

Those three speak about a routine's boundaries or a whole class. To state
something that must hold *part way through* a body, use `assert`:

```nex
assert enough_left: money >= 0.0   -- named: the failure reports the name
assert money >= 0.0                -- bare: the failure reports the line
```

A failed `assert` reports a contract violation exactly as `require` and `ensure`
do, which makes it the natural way to write checks in a test routine:

```nex
function test_spend() do
  let w: Wallet := create Wallet.with_balance(10.0)
  w.spend(4.0)
  assert spent: w.money = 6.0
end
```

## 12. Errors and Recovery

```nex
let attempts := 0

do
  attempts := attempts + 1
  if attempts < 3 then
    raise "not ready"
  end
  print("ok")
rescue
  print("retrying")
  retry
end
```

`raise`, `rescue`, and `retry` provide structured recovery paths.

## 13. Modules and Interop

### 13.1 Import external Java symbols

```nex
import java.util.Scanner
```

### 13.2 Load Nex classes from other files

```nex
intern math/Calculator
intern math/Calculator as Calc
```

`intern` first searches relative to the loaded file, then the current working directory, then `~/.nex/deps`.
For path-qualified classes it accepts `lib/<path>/<Class>.nex`, `lib/<path>/<class>.nex`, and the corresponding `src/` variants.

An interned file's top-level statements run once, before the statements of the file that interns
it, however often it is interned. So a top-level `let` in it is a global that its own functions and
the interning program can read:

```nex
-- tokens.nex
union Token
  Open_Paren
  Word(s: String)
end

let OP := create Open_Paren
```

```nex
intern Tokens

print(OP)
```

Use `intern` for Nex-to-Nex modularity and `import` for target-platform interop.

## 14. A Complete Example

```nex
class BankAccount
  create
    make(initial: Real) do
      this.balance := initial
    end

  feature
    balance: Real

    deposit(amount: Real)
      require
        positive: amount > 0.0
      do
        this.balance := balance + amount
      ensure
        grew: balance >= old balance
      end

    withdraw(amount: Real)
      require
        positive: amount > 0.0
        enough: amount <= balance
      do
        this.balance := balance - amount
      ensure
        shrank: balance = old balance - amount
      end

    show do
      print("balance = " + balance)
    end

  invariant
    never_negative: balance >= 0.0
end

let account := create BankAccount.make(100.0)
account.deposit(25.0)
account.withdraw(40.0)
account.show
```

## 15. Suggested Study Order

1. Write and run tiny programs from Sections 1-5.
2. Implement 3-5 utility functions (Section 6).
3. Build one small class with constructor + contracts (Sections 8 and 11).
4. Add one inheritance step (Section 10).
5. Split code into files and use `intern` (Section 13).

## 16. Exercises

1. Implement `max(a, b: Integer): Integer` using `if`.
2. Write a loop that prints numbers `10` down to `1`.
3. Define a generic `Pair [A, B]` class with `first` and `second`.
4. Add contracts to a `transfer(amount)` method between two accounts.
5. Create two files and load one class from the other with `intern`.

## 17. Debugger Quickstart

Optional tooling — skip on a first read. Nex ships an interactive debugger you
can drive from the REPL once you are comfortable writing programs. This is a
quick reference; type `:help` at the `nex>` or `dbg>` prompt for every command.

Enable the debugger in the REPL:

```text
:debug on
```

Turn it on *before* you define or `:load` the code you want to debug. Classes
defined while the debugger is off run compiled and do not stop at breakpoints.

Set breakpoints, then run some code (for example `w.spend(150.0)` with the
`Wallet` from Section 11):

```text
:break Wallet.spend
:break Wallet.spend if amount > 100
:break field:money
:tbreak Wallet.spend
:breaks
```

`field:money` pauses on writes of the form `this.money := ...`. `:tbreak` sets
a temporary breakpoint that is removed after its first hit.

At the `dbg>` prompt:

```text
:where
:locals
:print money
:step         -- or :s, step into calls
:next         -- or :n, step over calls
:finish       -- or :f, run until the current method returns
:frames
:frame 1
:continue     -- or :c
```

Watch values change:

```text
:watch money
:watch money if money > 100
:watches
```

Tune breakpoint hit behavior:

```text
:ignore 1 2   -- breakpoint[1] ignores first 2 hits
:every 1 3    -- breakpoint[1] pauses every 3rd hit
```

Hit counts and watched values start fresh with each REPL input, so `:ignore`,
`:every`, and watchpoints act within a single input — for example a loop:

```nex
across [1, 2, 3, 4, 5, 6] as x do w.spend(1.0) end
```

Control breakpoints without deleting:

```text
:disable 1
:enable 1
```

Remove them:

```text
:clearbreak 1
:clearbreak all
:clearwatch all
```

Pause on failures:

```text
:breakon exception on
:breakon contract on
:breakon contract filter invariant
```

The contract filter takes `pre`, `post`, `invariant`, or `assert` — or any
substring to match against the violation message.

Save and restore debugger state:

```text
:breaksave .nex-debug.edn
:breakload .nex-debug.edn
```

Script debugger commands from a file:

```text
:debugscript debug_commands.dbg
```

The file's lines are fed, in order, to the `dbg>` prompt whenever execution
pauses. Turn the debugger off with `:debug off`.
