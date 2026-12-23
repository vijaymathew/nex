# Nex Syntax on a Postcard

## Comments

```nex
-- This is a comment. The computer ignores it.
-- Use comments to explain your code to other humans!
```

## Values and Variables

```nex
let name: String := "Alice"      -- a piece of text (String)
let age: Integer := 10           -- a whole number (Integer)
let height: Real := 4.5          -- a decimal number (Real)
let likes_cats: Boolean := true  -- true or false (Boolean)
```

Real literals must include at least one digit after the decimal point. Valid
examples: `4.5`, `10.0`, `.5`, `12.0e-3`. Invalid examples: `10.`, `12.e-3`.

## Printing

```nex
print("Hello, world!")
print(name)
print("I am " + age + " years old")
```

`print` shows a string with its quotes (`"Hello, world!"`), which is handy
while you experiment. To write text as it is, use `console`:

```nex
console.print_line("Hello, world!")     -- Hello, world!
```

## Predeclared names: `console` and `program`

Every program can use two names without declaring them:

```nex
console.print_line("Hello")                         -- the program's Console
let name: String := console.read_line("Name? ")
console.print_line("arguments: " + program.arguments.to_string)
if program.has_env("DEBUG") then console.error("debugging") end
```

- `console` is a `Console`: `print`, `print_line`, `read_line`, `error`, ...
- `program` is the running `Program`: `arguments`, `env(name)`,
  `has_env(name)`, `pid`, `working_directory` (the folder `nex` was started
  from) and `exit(code)`.

They behave like top-level `let`s declared before your first line: you can
use them at the top level and inside any function or class. They are
read-only (`console := ...` is an error). A program that declares the name
itself, with a top-level `let console := ...`, a function called `program`,
or its own class `Console` or `Program`, gets its own instead. A
parameter, field or local of the same name simply shadows it.

## Math

```nex
let sum: Integer := 3 + 4       -- 7
let diff: Integer := 10 - 3     -- 7
let product: Integer := 5 * 6   -- 30
let quotient: Integer := 20 / 4 -- 5
let remainder: Integer := 10 % 3 -- 1
let power: Integer := 2 ^ 8     -- 256
```

`Integer` arithmetic raises `Arithmetic_Overflow` when the result does not fit in 64
bits. `Integer.MIN` and `Integer.MAX` name the limits. In a contract, arithmetic does
not overflow (see [Arithmetic in contracts](#arithmetic-in-contracts)), so a
precondition can say what a body needs as it reads:

```nex
function safe_add(a, b: Integer): Integer
  require
    no_overflow: Integer.MIN <= a + b and a + b <= Integer.MAX
  do
    result := a + b
  end
```

`can_add`, `can_subtract` and `can_multiply` test for overflow without overflowing,
in a contract or anywhere else: `a.can_add(b)` says the same as the precondition above.

`Real` has the usual math as methods, and `Real.PI` and `Real.E`:

```nex
let hyp: Real := 3.0.hypot(4.0)          -- 5.0
let root: Real := 2.0.sqrt               -- 1.4142135623730951
let y: Real := (Real.PI / 6.0).sin       -- 0.49999999999999994
let n: Integer := 2.7.floor              -- 2
let s: String := 2.5.format(3)           -- "2.500" (exactly 3 decimals)
```

See the scalar types reference for the full list (`floor`, `ceiling`,
`truncate`, `sqrt`, `exp`, `log`, trigonometry, `clamp`, ...).

Integer literals can also be written with explicit bases:

```nex
let flags: Integer := 0b1111_0000
let perms: Integer := 0o755
let color: Integer := 0xFF_AA_33
```

Use lowercase prefixes `0b`, `0o`, and `0x`. `_` may be used as a digit separator.

`Integer` is a 64-bit integer; `Integer64` is another spelling of the same type.

### Bytes and fixed-width integers

`Byte`, `Integer16` and `Integer32` are integers of an exact width, for binary data
and protocols. Each is its own type, written with a suffix on an integer literal:

```nex
let b: Byte := 200u8            -- unsigned, 0..255
let port: Integer16 := 8080i16  -- signed, -32768..32767
let id: Integer32 := -70000i32  -- signed, -2147483648..2147483647
let mask: Byte := 0xFFu8        -- bases and `_` work as usual
```

An unsuffixed literal is always an `Integer`, so `let b: Byte := 200` is a type error.
Unary minus keeps the type of a signed operand, so `-5i16` is an `Integer16`, and
`-32768i16` (the minimum) can be written although `32768i16` is out of range.

None of `Integer`, `Integer16`, `Integer32` and `Byte` converts to another on its own.
Convert with a method; narrowing raises if the value does not fit:

```nex
let n: Integer := 300
let s: Integer16 := n.to_integer16()   -- ok
let bb: Byte := n.to_byte()            -- raises: 300 is not in 0..255
let back: Integer := s.to_integer()
```

Binary arithmetic on any of them gives an `Integer`, so it cannot overflow the narrow type;
narrow the result again if you need to: `(s + s).to_integer16()`. `s.can_add(s)` (and
`can_subtract`, `can_multiply`) tells whether that will succeed. Each type has `MIN` and
`MAX` constants of its own type: `Byte.MAX` is `255u8`, `Integer16.MIN` is `-32768i16`.
Comparison and `=` are between two values of the same type.

`Byte` is also the element type of `"text".to_bytes()`, and `create String.from_bytes(bytes)`
turns an `Array[Byte]` back into a `String`. Their methods are in the scalar types reference.

## Comparing Things

```nex
x = y                            -- equal?
x /= y                           -- not equal?
x == y                           -- same object?
x != y                           -- different object?
x < y    x <= y                  -- less than? less or equal?
x > y    x >= y                  -- greater than? greater or equal?
x and y                          -- both true?
x or y                           -- at least one true?
x implies y                      -- if x, then y? (true whenever x is false)
not x                            -- flip true/false
```

`and`, `or` and `implies` stop early: the right side runs only when it can
still change the answer, so `x implies y` skips `y` when `x` is false.
`implies` binds loosest of all, so `a and b implies c or d` means
`(a and b) implies (c or d)`, and it groups to the right:
`a implies b implies c` means `a implies (b implies c)`. It reads well in
contracts:

```nex
ensure
  first_kept: old items.length > 0 implies items.get(0) = old items.get(0)
```

## Comparison

Nex has two kinds of equality:

- `=` and `/=` compare by value
- `==` and `!=` compare by identity

Value equality checks whether two values have the same contents:

```nex
print([1, 2] = [1, 2])           -- true
print([1, 2] /= [1, 2])          -- false
print("abc" = "abc")             -- true
```

For objects, `=`/`/=` use the class's `equals` method. By default that is a
structural, field-by-field comparison, but a class may override `equals` (and the
matching `hash`) to define its own value equality. `==`/`!=` ignore any override
and always compare object identity.

Identity equality checks whether two variables refer to the same runtime object:

```nex
let a := [1, 2]
let b := a
let c := [1, 2]

print(a == b)                    -- true
print(a == c)                    -- false
print(a != c)                    -- true
```

For scalar values like numbers, booleans, characters, strings, and `nil`, `==`
and `!=` compare the values directly:

```nex
print(1 == 1)                    -- true
print("x" != "y")                -- true
```

## Choosing: if / then / else

```nex
if age >= 18 then
  print("You can vote!")
elseif age >= 13 then
  print("You are a teenager")
else
  print("You are a kid")
end
```

## Inline Choice: when

```nex
let label: String := when age >= 18 then "adult" else "minor" end
```

The type of a `when` is the narrowest type both branches conform to:
`when c then create Dog.make else create Fish.make end` is an `Animal`. When
there is no single narrowest type, it is `Any`: `when c then 1 else "one" end`,
or even `when c then 1 else 2.5 end`, since no numeric type conforms to another.
A `nil` branch makes the type optional (`?T`).

## Loops: from / until

```nex
from let i: Integer := 1 until i > 5 do
  print(i)
  i := i + 1
end
-- prints 1 2 3 4 5
```

## Repeat

```nex
repeat 3 do
  print("hello!")
end
-- prints hello! three times
```

## Across

Iterate over anything `Iterable`: an Array, Set, String or Map, a cursor, or
a class of your own that inherits `Iterable[T]` (see the reference's
Foundational Classes):

```nex
across [10, 20, 30] as x do
  print(x)
end
-- prints 10 20 30
```

Strings iterate by character:

```nex
across "abc" as ch do
  print(ch)
end
-- prints #a #b #c
```

Maps iterate as `Map_Entry[K, V]` values, read-only key/value pairs with typed `key` and `value` members:

```nex
across {"name": "Alice", "age": "10"} as entry do
  print(entry.key + ": " + entry.value)
end
-- prints "name: Alice"  "age: 10"
```

An entry itself prints as `"name": "Alice"` (that is, `print(entry)`). For compatibility with earlier code, `entry.get(0)` and `entry.get(1)` still return the key and value, typed `Any`; prefer `key` and `value`.

After `across`, `lo |..| hi` is the integers from `lo` to `hi`, both
included; none when `lo` is larger than `hi`. Both bounds are evaluated once,
where the loop starts:

```nex
across 1 |..| 3 as i do
  print(i)
end
-- prints 1 2 3
```

`|..|` can be written only after `across`.

## Loop Invariants and Variants

A loop's `invariant` is what holds before each pass and after it. A `from`
loop may also have a `variant`: an `Integer` that is never negative where a
pass starts and is smaller on each pass, so the loop ends.

```nex
from
  let i := 0
invariant
  in_range: 0 <= i and i <= 10
variant
  10 - i
until
  i = 10
do
  i := i + 1
end
```

`repeat` and `across` take an invariant, before `do`:

```nex
let total := 0
across [3, 1, 4] as x
invariant
  not_negative: total >= 0
do
  total := total + x
end
```

An `across` invariant cannot name the element (`x` here): it is checked
before each pass, and `x` is bound in the body. Breaking an invariant
raises `Loop_Invariant_Violation`, and breaking a variant
`Variant_Violation`. [`nex verify`](../cmd/verify.md) proves them.

To speak of the elements handled so far, `after` names them:

```nex
let largest := 0
across [3, 9, 4] as x after seen
invariant
  so_far: seen.all(fn (y: Integer): Boolean => y <= largest)
do
  if x > largest then
    largest := x
  end
end
print(largest)
```

`seen` is an `Array` of what the loop goes over: empty when the loop
starts, it gains `x` each time the body finishes with it. It works with
anything `across` does, and can be used only in the invariant; with
`--skip-contracts` it is not built at all. `after` is a keyword only in
this position.

## Quantifiers

`across S as x all P end` is true when `P` holds for each element `x` of
`S`, and `across S as x some P end` when it holds for at least one. `S` is
anything `across` goes over, an interval too, and `P` is a `Boolean`:

```nex
function is_sorted(xs: Array[Integer]): Boolean
do
  result := across 1 |..| xs.length - 1 as i all xs.get(i - 1) <= xs.get(i) end
end

function has_zero(xs: Array[Integer]): Boolean
do
  result := across xs as x some x = 0 end
end
```

The elements are taken in order, and the quantifier stops at the first one
that decides it: a false `P` for `all`, a true one for `some`. So
`across [1, 0] as d all 10 / d > 100 end` is false without dividing by zero.
Over nothing, `all` is true and `some` is false.

`x` is known only in `P`, where it hides any other `x`. `all` and `some` are
keywords only after `across ... as x`; elsewhere they are ordinary names.

Quantifiers are what contracts about collections are written with:

```nex
function largest(xs: Array[Integer]): Integer
  require
    not_empty: xs.length > 0
  do
    result := xs.get(0)
    across xs as x after seen
    invariant
      upper: across seen as y all y <= result end
    do
      if x > result then
        result := x
      end
    end
  ensure
    upper: across xs as x all x <= result end
    attained: across xs as x some x = result end
  end
```

In an `ensure`, `old` cannot read `x`, which has no value on entry: write
`(old items).get(i)`, not `old items.get(i)`. [`nex verify`](../cmd/verify.md)
proves quantified contracts.


## Map, Filter, Fold

Arrays, sets, maps and strings have `map`, `filter`, `fold`, `reduce`,
`any`, `all`, `count` and `find`. The function's parameter types come from the
collection, so a short `fn (x) => ...` is usually all that's needed:

```nex
let xs: Array[Integer] := [1, 2, 3, 4]
print(xs.map(fn (x) => x * 10))                  -- [10, 20, 30, 40]
print(xs.filter(fn (x) => x % 2 = 0))            -- [2, 4]
print(xs.fold(0, fn (sum, x) => sum + x))        -- 10
print(xs.any(fn (x) => x > 3))                   -- true
print("hello".count(fn (c) => c = #l))           -- 2
```

`map` always gives an `Array`; `filter` gives back the receiver's own kind (a
`Set` stays a `Set`, a `String` a `String`). A `Map` is walked as its
`Map_Entry` values (`e.key`, `e.value`). To get a `Map` back from `map`, make
entries and collect them:

```nex
let ages: Map[String, Integer] := {"ann": 31, "bo": 17}
print(create Map.from_entries(
  ages.map(fn (e) => create Map_Entry.make(e.key, e.value * 2))))   -- {"ann": 62, "bo": 34}
```

See the collection reference for all eight.

## Functions

```nex
function greet(name: String) do
  print("Hello, " + name + "!")
end

greet("Bob")
```

A function that gives back a value:

```nex
function double(n: Integer): Integer do
  result := n * 2
end

print(double(5))                 -- 10
```

`result` is reserved for the value a routine returns. It cannot be declared as
anything else — a `let`, a parameter, a field, an `across` or `match` variable —
because the declaration would hide the return value and the routine would
silently return the default. Assign it with `result := ...`; choose another name
for everything else.

A routine returns whatever `result` holds when it exits — the last assignment
that ran, or whatever was done to it in place (`result.add(x)`). Only an explicit
`result := ...` sets it: a trailing expression is **not** the return value.
Because such an expression would be computed and silently thrown away, the
typechecker rejects a routine body (function, method, `fn`, constructor or
`spawn` body) that ends in one:

```
function twice(n: Integer): Integer do
  n * 2
end
-- Type error: Discarded value: `n * 2` is computed and thrown away.
--   A routine returns only what `result` holds; did you mean `result := n * 2`?
```

"Ends in" includes the last statement of each branch of a trailing `if`, `case`,
`match` or `do ... end`. Only value-only expressions count — literals, names,
operators, `when`, collection literals, `fn` values. A trailing call is fine,
since it may be made for its effect (`items.remove(x)`), and so is a paren-less
call of one of the class's own routines. Top-level statements are not a routine
body, so a script or the REPL can still end in an expression (the REPL shows its
value).

Two discarded statements are always a mistake, so they are rejected anywhere in
a routine or a script — only REPL input, which shows the value, is exempt:

```
x = 5          -- Type error: Discarded value: `x = 5` compares `x` with `5` and
               --   throws the answer away. To assign, write `x := 5`.
hello          -- Type error: Discarded value: `hello` names a function but does
               --   not call it. To call it, write `hello()`.
```

A call's arguments always go in parentheses. `greet "Bob"` is rejected with
"Missing parentheses: ... `greet("Bob")`". A builtin's name alone, such as
`print`, is a call with no arguments, like a class's own routine.

`result` starts at its return type's zero value, so a routine that never assigns
it returns that value:

| Return type | Zero value |
|---|---|
| `Integer` (and the other integer types), `Real` | `0`, `0.0` |
| `Boolean`, `Char` | `false`, `#nul` |
| `String` | `""` |
| `Array[T]`, `Map[K, V]`, `Set[T]` | `[]`, `{}`, `#{}` (a fresh empty collection) |
| any detachable type `?T` | `nil` |

Any other return type — an attached class type, say — has no zero value, so the
typechecker rejects a routine that does not assign `result` on every path that
returns.

Every function in a program is checked against every other function's
signature regardless of which is written first, so mutually recursive
functions need no forward declaration at all:

```nex
function is_even(n: Integer): Boolean do
  if n = 0 then
    result := true
  else
    result := is_odd(n - 1)
  end
end

function is_odd(n: Integer): Boolean do
  if n = 0 then
    result := false
  else
    result := is_even(n - 1)
  end
end
```

`declare function` is available separately, to pin a function's signature
explicitly at a point before its real definition — useful for documentation,
or when the definition is far away — and the later definition is checked
against it exactly:

```nex
declare function is_even(n: Integer): Boolean
declare function is_odd(n: Integer): Boolean

function is_even(n: Integer): Boolean do
  if n = 0 then
    result := true
  else
    result := is_odd(n - 1)
  end
end

function is_odd(n: Integer): Boolean do
  if n = 0 then
    result := false
  else
    result := is_even(n - 1)
  end
end
```

Mutual recursion between `let`-bound closures works the same way: consecutive
closure-literal `let`s in one block are elaborated together, so any of them
may call any other, and one may call itself:

```nex
let is_even := fn(n: Integer): Boolean do
  if n = 0 then result := true else result := is_odd(n - 1) end
end
let is_odd := fn(n: Integer): Boolean do
  if n = 0 then result := false else result := is_even(n - 1) end
end
```

This works for a whole file (as bare top-level statements) and for a single,
multi-statement REPL input (wrap the statements in `do ... end` to submit
them to the REPL as one input, since the REPL otherwise treats each complete
statement as its own separate input) — including two or more closures that
merely *share* a captured, mutated variable without calling each other at
all (`let total := 0 / let add := fn(x) do total := total + x end / let peek
:= fn(): Integer do result := total end`). It does **not** currently work
across separate REPL inputs — defining both closures
in one input and then calling one from a later, separate input fails (a
limitation of the interactive session bridging interpreted and compiled
state, not of the language). A single self-recursive or self-mutating
closure (e.g. a counter) is unaffected either way; the gap is specific to
two or more closures that reference each other or share mutated state,
split across separate inputs. If you need that, use `function` (with
`declare function` if needed) instead of `let` — named functions are not
affected.

### No default arguments

Nex has no default parameter values. A call must pass exactly as many
arguments as the function (or method) declares.

Free functions cannot be overloaded either: each function name must be
unique, so you cannot define two `greet` functions that differ only in the
number of parameters. If you need variants, give them distinct names.

Class **methods**, however, *can* be overloaded by arity (see
[Optional arguments via method overloading](#optional-arguments-via-method-overloading)
under Classes), which is the idiomatic way to get optional-argument
ergonomics in Nex.

## Arrays

```nex
let colors: Array [String] := ["red", "green", "blue"]
print(colors.get(0))            -- "red"
colors.add("yellow")            -- add to the end
print(colors.length)            -- 4
```

A literal's elements are of one type. With `nil` among them, it is the
detachable type: `[nil, "z"]` is an `Array[?String]`, and so is
`["z", s]` when `s` is a `?String`. The same holds for a `Set` literal and
a `Map` literal's keys and values.

### Bytes: `Byte_Array`

An `Array[Byte]` is a list of boxed values. For binary data, `intern data/Byte_Array` gives a
fixed-size buffer stored as a real Java `byte[]`:

```nex
intern data/Byte_Array

let buf: Byte_Array := create Byte_Array.make(4)
buf.set(0, 200u8)
print(buf.get(0))                 -- 200
print(buf.slice(0, 2))            -- Byte_Array([200, 0])
across buf as b do print(b) end   -- b is a Byte
```

## Maps

```nex
let pet: Map [String, String] := {"name": "Max", "kind": "dog"}
print(pet.get("name"))            -- "Max"
pet.put("kind", "cat")            -- update a value
```

## Sets

Use a set when you want an unordered collection of distinct values.

```nex
let evens: Set[Integer] := #{0, 2, 4}
print(evens.contains(2))          -- true
```

An empty set uses the explicit set literal syntax:

```nex
let empty: Set[Integer] := #{}
```

You can also build a set from an array. Duplicate elements are removed:

```nex
let numbers: Set[Integer] := create Set[Integer].from_array([1, 2, 2, 3])
print(numbers.size)               -- 3
```

Sets support the usual set operations:

```nex
let a: Set[Integer] := #{1, 2, 3}
let b: Set[Integer] := #{3, 4}

print(a.union(b))                 -- #{1, 2, 3, 4}
print(a.intersection(b))          -- #{3}
print(a.difference(b))            -- #{1, 2}
```

## Concurrency: spawn, Task, and Channel

Use `spawn` to start a lightweight task:

```nex
let t: Task[Integer] := spawn do
  result := 1 + 2
end

print(t.await)                    -- 3
print(t.is_done)                  -- true (after completion)
```

The result may be detachable. A body that assigns `nil` on one path and a
`String` on another is a `Task[?String]`, and so is one that assigns a
`?String`:

```nex
let name: ?String := nil
let n: Task[?String] := spawn do
  result := name
end

print(n.await)                    -- nil
```

If the spawn body does not assign `result`, the type is plain `Task`:

```nex
let t: Task := spawn do
  print("background work")
end
```

Task operations:
- `await` waits until the task finishes
- `await(ms)` waits up to `ms` milliseconds and returns `nil` on timeout
- `cancel` requests task cancellation and returns `true` if the task was cancelled before finishing
- `is_done` reports whether the task has finished
- `is_cancelled` reports whether the task was cancelled
- `await_any([t1, t2, ...])` waits for the first task to finish and returns its result
- `await_all([t1, t2, ...])` waits for all tasks and returns an array of results

If a task fails, `await` raises the failure in the task that waits. A failure
that nothing awaits is not lost: it is reported when the program ends.

```nex
let t: Task := spawn do
  raise "boom"
end
sleep(100)
print("main done")
```

```text
"main done"
Error in a task that nothing awaited: boom
  at line 2, in a spawn body
```

Use `Channel[T]` to communicate between tasks:

```nex
let ch: Channel[Integer] := create Channel[Integer]

spawn do
  ch.send(42)
end

print(ch.receive)                 -- 42
ch.close
print(ch.is_closed)               -- true
```

Use `.with_capacity(n)` for buffered channels:

```nex
let ch: Channel[Integer] := create Channel[Integer].with_capacity(2)
ch.send(10)
ch.send(20)
print(ch.size)                    -- 2
print(ch.capacity)                -- 2
```

Channel operations:
- `send(value)` blocks until accepted
- `send(value, ms)` waits up to `ms` milliseconds and returns `true` on success, `false` on timeout
- `receive` blocks until a value is available
- `receive(ms)` waits up to `ms` milliseconds and returns `nil` on timeout
- `try_send(value)` returns `true` if the send succeeds immediately, otherwise `false`
- `try_receive` returns a value if one is immediately available, otherwise `nil`
- `close` prevents future sends; buffered values may still be received
- `is_closed`, `size`, and `capacity` report channel state

Use `select` to wait on multiple channel operations or completed tasks:

```nex
select
  when jobs.receive as job then
    print(job)
  when worker.await as value then
    print(value)
  when control.receive as signal then
    print(signal)
  timeout 1000 then
    print("timed out")
  else
    print("idle")
end
```

`select` probes its clauses using `try_send` / `try_receive` for channels and `is_done` for tasks. Task clauses must use `Task.await`; they fire only when the task has already completed. If no clause is ready and there is no `else`, `select` waits until one becomes ready.

For full concurrency semantics and runtime details, see the [Concurrency Guide](docs/definition-of-nex/concurrency.html).

## Classes

A class bundles data and actions together:

```nex
class Pet
  feature
    name: String
    sound: String

  create
    make(name: String, sound: String) do
	  this.name := name
	  this.sound := sound
	end

  feature
    speak do
       print(name + " says " + sound)
     end
end
```

A routine with no parameters may leave out the parentheses, as `speak` does,
and is still called with or without them (`p.speak`, `p.speak()`). That holds
for a deferred routine too, `area: Real deferred`; without parentheses its
`deferred` is what tells it apart from a field, `area: Real`.

## Creating Objects

```nex
let cat: Pet := create Pet.make("Mimi", "meow")
cat.speak                        -- "Mimi says meow"
```

## Constructors

A constructor sets up an object when it is created:

```nex
class Circle
  create
    make(r: Real) do
      radius := r
    end

  feature
    radius: Real

    area(): Real do
      result := 3.14159 * (radius ^ 2)
    end
end

let c: Circle := create Circle.make(5.0)
print(c.area)                    -- 78.53975
```

A field is set by assigning it (`radius := r`). Declaring a local with the
field's name (`let radius := r`) would only hide the field, so a `let` in a
class's routines may not reuse the name of a field, constant or routine
visible there, including an inherited one. A local named like a routine hides
it the same way: in `let rest := fn(...) do result := rest.map(f) end`,
`rest` is the function being defined, not the routine. A parameter may reuse
such a name, as in `make(name: String) do this.name := name end`.

A constructor can delegate to another constructor of the same class with
`this.<ctor-name>(...)`, so shared setup lives in one place:

```nex
class Box
  feature
    value: Integer
  create
    make(v: Integer) do
      value := v
    end
    default do
      this.make(0)              -- delegates to make
    end
end

let b: Box := create Box.default
print(b.value)                   -- 0
```

(To call a *parent* class's constructor instead, see
[Inheritance](#inheritance).)

### Using the object in its constructor

A field of a class type (not `?T`, a scalar, `String`, or a collection) is
void until the constructor assigns it, and the constructor must assign it on
every path. Until it does, the object is incomplete, so the constructor may
not use it in a way that could read the void field:

- read the field;
- call a routine of the object that reads it, directly or through other
  routines;
- pass `this` to other code.

Assignments, delegation, and work with locals and parameters are fine. Each of
these is a compile-time error:

```nex
class Engine
  feature
    status: String do result := "ok" end
end

class Car
  feature
    engine: Engine
    report: String do result := engine.status end
  create
    make do
      print(report)              -- error: `report` reads `engine`, not yet assigned
      engine := create Engine
    end
    maybe(fast: Boolean) do
      if fast then
        engine := create Engine
      end                        -- error: `engine` is void when `fast` is false
    end
end
```

Assign first, then use:

```nex
class Engine
  feature
    status: String do result := "ok" end
end

class Car
  feature
    engine: Engine
    report: String do result := engine.status end
  create
    make do
      engine := create Engine
      print(report)              -- "ok"
    end
end

let c := create Car.make
```

## Optional arguments via method overloading

Nex has no default parameter values, but a class may define several methods
with the **same name and different numbers of parameters**. The right one is
chosen by the number of arguments at the call site. Have the shorter version
forward to the longer one to supply a default:

```nex
class Greeter
  feature
    greet(name: String): String do
      result := greet(name, "!")        -- forward with a chosen default
    end

    greet(name: String, punct: String): String do
      result := "Hello, " + name + punct
    end
end

let g: Greeter := create Greeter
print(g.greet("Ann"))              -- "Hello, Ann!"
print(g.greet("Bob", "."))         -- "Hello, Bob."
```

Overloads are distinguished only by the *number* of arguments, not their
types, so you cannot have two same-name methods with the same arity that
differ only in parameter type. (Free functions cannot be overloaded at all —
see [Functions](#functions).)

## Inheritance

A class can build on another class:

```nex
class Animal
  feature
    name: String
    speak do print(name) end
  create
    with_name(n: String) do name := n end
end

class Dog
  inherit Animal
  feature
    speak do
      print(name + " says Woof!")
    end
  create
    with_name(n: String) do Animal.with_name(n) end
end
```

### Constructing the parent

A constructor usually calls the parent's constructor first. That runs on the
new object, so when the parent's constructor calls a routine that the class
overrides, it runs the override, before the rest of the class's constructor.
If the override reads a field of the class that is not yet assigned, the
class must assign it before calling the parent's constructor:

```nex
class Engine
  feature
    status: String do result := "ok" end
end

class Vehicle
  feature
    describe: String do result := "a vehicle" end
  create
    make do
      print(describe)            -- runs Car's describe on a Car
    end
end

class Car
  inherit Vehicle
  feature
    engine: Engine
    describe: String do result := "a car, engine " + engine.status end
  create
    make do
      engine := create Engine    -- before Vehicle.make, which reads it
      Vehicle.make
    end
end

let c := create Car.make         -- "a car, engine ok"
```

With the two lines the other way around, the compiler reports that `make`
must assign `engine` before it calls `Vehicle.make`, and why. When the parent's
constructor reaches no such override, the order is free.

### Several parents and ambiguous names

A class may name several parents: `inherit A, B`. If two of them pass on
members with the same name (and the same number of arguments) that are
unrelated, because each parent declared its own, the class still inherits
both, and each parent's code keeps using its own. But the name is ambiguous
on the class, so an unqualified use of it is an error. Name the parent to say
which one you mean:

```nex
class A feature x: Integer end
class B feature x: Integer end

class C
  inherit A, B
  feature
    sum(): Integer do result := A.x + B.x end   -- fine
    bad(): Integer do result := x end           -- error: x is ambiguous on C
end
```

A client can't write `c.x` either. It can use the object as an `A` or a `B`
(`let a: A := c` then `a.x`), or `C` can expose the one it means through a
feature of its own (`a_x(): Integer do result := A.x end`). Declaring `x` in
`C` itself also settles it.

So for an ambiguous name, the type an object is used as says which member is
meant, whatever the order of the parents: with `let b: B := c`, `b.x` is
`B`'s `x`. The same goes for a call. If `A` and `B` each declare an `f`,
`b.f` runs `B`'s, or that of an heir of `B` that `C` inherits it through. If
`C` declares its own `f`, that one runs, as for any redefinition.

The name is not ambiguous when both come from one shared ancestor (`B` and `C`
both inherit `A`, and `D` inherits `B, C`), when both are `deferred` routines
(they join into one), or for `private` members, which an heir never sees.

### Redeclaring queries as attributes

A heir may answer an inherited **query** (a routine with no arguments) with a
stored **attribute** of the same name. Its type must conform to the query's
return type. This is also how a deferred query is most often implemented:

```nex
deferred class Shape
  feature
    area: Real deferred
    describe: String do result := "area=" + area.to_string end
end

class Square
  inherit Shape
  feature
    area: Real                     -- answers Shape's area
  create
    make(a: Real) do area := a end
end

let sh: Shape := create Square.make(4.0)
print(sh.describe)                 -- "area=4.0"
```

Clients and the parent's own code (`describe` above) read the attribute through
the query, and the query's inherited postconditions still apply to it. Inside
`Square`, `area` is the attribute, which only `Square` can assign. `super.area`
still reaches the parent's query.

The reverse is **not** allowed. An attribute cannot be redeclared as a routine:
the class that declares the attribute, and its contracts, would keep using the
stored value while every client saw the routine. So the parent's promises would
describe something clients can no longer observe. To keep a value open to
redefinition, store it under another name and publish it as a query:

```nex
class Account
  feature
    stored_balance: Integer
    balance: Integer do result := stored_balance end
    deposit(amount: Integer) do stored_balance := stored_balance + amount end
  create
    make(b: Integer) do stored_balance := b end
end

class Checking_Account
  inherit Account
  feature
    required: Integer
    balance: Integer do                -- overrides the query
      if super.balance > required then result := super.balance end
    end
  create
    make(b, r: Integer) do super.make(b) required := r end
end
```

Clients write `a.balance` either way, whether the value is stored or computed.

## Operator Aliases

A feature can bind itself to an arithmetic operator with an `alias` clause. The
operator is then exactly sugar for the call: `a - b` *is* `a.minus(b)`, so the
feature's preconditions and postconditions apply at the operator too.

```nex
class Money
  feature
    once amount: Integer
    once currency: String

    minus(other: Money): Money
      alias "-"
      require
        same_currency: currency = other.currency
      do
        result := create Money.make(amount - other.amount, currency)
      end
  create
    make(a: Integer, c: String) do amount := a  currency := c end
end

let owed: Money := create Money.make(100, "USD")
let paid: Money := create Money.make(30, "USD")
let rest: Money := owed - paid          -- calls minus, checks same_currency
```

Three rules keep this from becoming the licence to invent notation that operator
overloading usually is:

- **The operator set is closed.** Only `+`, `-`, `*`, `/`, `%`, and `^` can be
  aliased. No program can introduce a symbol a reader has never seen.
- **Only arithmetic.** Ordering already dispatches through `Comparable`'s
  `compare`, and `=` through `equals`; a class gets `<`, `<=`, `>`, `>=`, and
  `=` by inheriting `Comparable` and overriding those, not by aliasing.
- **Built-in arithmetic wins, always.** An alias is consulted only where the
  operands are not numeric (or String, for `+`), so no class can change what
  `+` means on `Integer` or `Real`.

An alias is inherited: if a deferred parent declares `plus … alias "+"`, then `+`
works on any descendant, dispatching to its override.

`alias` is a **soft keyword**: it carries this meaning only in the position
above, and stays available as an ordinary name anywhere else.

```nex
let alias := "vj"          -- still a perfectly good variable
print(u.alias)             -- and a perfectly good field
```

`union` is a keyword too, but narrower than `alias`: it still works as a
**member name** (`Set.union`), but not as a general identifier — `let union := 5`
does not parse. `where` is not restricted at all; it is recognized only inside a
refinement type's `where n: <expr>` clause (see [Refinement
Types](#refinement-types)) and is an ordinary identifier everywhere else,
including `let where := 5`.

A class whose values are compared with `=` — including in a postcondition like
`ensure reduced: balance = old balance - amount` — should also override `equals`
(and `hash`), or `=` compares object identity rather than value.

## Once Fields

A field declared with `once` can be set in a constructor but never reassigned afterward.
The typechecker enforces this at compile time; the interpreter enforces it at runtime.

```nex
class Point
  feature
    once x: Integer
    once y: Integer
  create
    make(px: Integer, py: Integer) do
      x := px
      y := py
    end
end

let p: Point := create Point.make(3, 7)
-- p.x and p.y are now permanently 3 and 7
```

Attempting to assign a `once` field outside a constructor is a compile-time error:

```nex
class Box
  feature
    once value: Integer
  create
    make(v: Integer) do value := v end
  feature
    overwrite(v: Integer) do
      value := v     -- error: 'value' is a once field
    end
end
```

## Class Constants

A feature written `NAME = expression` (with an initializer, no constructor) is a
class-level constant, shared by all instances and read through the class name:

```nex
class Screen
  feature
    WIDTH  = 1920
    HEIGHT = 1080
    AREA   = WIDTH * HEIGHT      -- may reference an earlier constant
end

print(Screen.WIDTH)             -- 1920
print(Screen.AREA)              -- 2073600
```

The initializer is any expression, including an object or a collection — not only
a scalar. A constant is **interned**: evaluated once for the whole run, so every
read returns the same value.

```nex
class Origin
  feature
    POINT = create Point.make(0, 0)
end

print(Origin.POINT.x)                 -- 0
print(Origin.POINT == Origin.POINT)   -- true: the one canonical value
```

- The initializer may reference an earlier constant of the same class or an
  inherited one; a forward or cyclic reference is a compile-time error.

## Design by Contract

Tell Nex what must be true before, after, and always:

```nex
class Wallet
  feature
    money: Real

    spend(amount: Real)
      require                    -- must be true BEFORE
        enough: amount <= money
      do
        money := money - amount
      ensure                     -- must be true AFTER
        less: money = old money - amount
      end

  invariant                      -- must ALWAYS be true
    not_negative: money >= 0.0
end
```

`old e` is the value `e` had on entry. Nex evaluates `e` once, right after
the precondition and before the body, so it may be any expression over fields,
parameters and queries: `old count()`, `old items.length`,
`old other.balance`. `old` covers the whole call chain after it (`old a.b.c`
is `old (a.b.c)`) and stops at the first operator (`old money - amount` is
`(old money) - amount`). An object value is the same object, not a copy, so
write `old other.balance`, not `(old other).balance`; an array or map value
keeps the membership it had on entry. If evaluating `e` on entry raises, the
exception is held back, as in Eiffel, and raised only if the postcondition
reads `old e`: `old items.length = 0 or items.get(0) = old items.get(0)` is
fine on an empty array.

The invariant is checked when an object is created, and on entry to and exit
from every *qualified* call: `w.spend(1.0)`, or `this.spend(1.0)`. An unqualified call
(`spend(1.0)`), `super.spend(1.0)` or `Parent.spend(1.0)` is part of the
routine that makes it, so it is not checked. A routine may break the
invariant for a moment and call a helper, as long as the invariant holds
again by the time the routine returns:

```nex
class Pair
  feature
    a: Integer
    b: Integer

    bump do
      a := a + 1      -- invariant broken here...
      log             -- ...so this call is unqualified, and not checked
      b := b + 1      -- ...and restored before bump returns
    end

    log do print(a.to_string + " " + b.to_string) end
  invariant
    same: a = b
end
```

A call made from inside a closure counts as qualified, since the closure may
run long after the routine that made it has returned.

The check on entry catches an object that was changed since its last check on
exit, without one of its own routines finishing. That happens when a routine
hands `this` to another object while the invariant is broken, and that object
calls back into it:

```nex
class Account
  feature
    balance: Integer
    logged: Integer

    deposit(v: Integer, auditor: Auditor) do
      balance := balance + v
      auditor.on_deposit(this)   -- calls back a.statement: fails on entry
      logged := logged + v
    end

    statement: String do result := balance.to_string end
  invariant
    consistent: balance = logged
end
```

Finish the update before calling out (move `auditor.on_deposit(this)` to the
end), or pass the values the other object needs instead of `this`. A call out
that does not come back, such as writing to a log, may still be made while the
invariant is broken. The same check catches a change made through a shared
reference: if a client changes an array the object keeps in a field, the
object's next qualified call reports the invariant as already broken on entry.

Calls made while an invariant is being checked check no invariant themselves,
so a clause may call the object's queries, even as `this.q`.

`require`, `ensure`, and `invariant` speak about a routine's boundaries or a
class. `assert` states what must be true at one point *inside* a body:

```nex
assert enough_left: money >= 0.0   -- named: the failure reports the name
assert money >= 0.0                -- bare: the failure reports the line

assert                             -- several at once, like require
  not_negative: money >= 0.0
  under_limit: money <= 10000.0
```

A failed `assert` raises the same contract violation as a failed `require` or
`ensure`. Assertions always run; there is no mode that strips them.

### Arithmetic in contracts

In a `require`, `ensure`, `invariant`, `variant` or `assert`, `Integer`
arithmetic does not overflow: `+`, `-`, `*`, `/`, `%`, `^`, unary minus,
`abs`, `min`, `max` and the comparisons work on the exact numbers. A contract
says what is true, and `a + b <= Integer.MAX` is true or false; it never
raises:

```nex
function average(a, b: Integer): Integer
  require
    fits: Integer.MIN <= a + b and a + b <= Integer.MAX
  do
    result := (a + b) / 2
  ensure
    halved: result * 2 = a + b or result * 2 + 1 = a + b or result * 2 - 1 = a + b
  end
```

The body's `a + b` is code, and still raises when it overflows; the
precondition is what rules that out. So does the body of a `fn` written in a
contract, wherever it is called:

```nex
function add_to_all(xs: Array[Integer], k: Integer)
  require
    room: xs.all(fn (x: Integer): Boolean do result := x + k <= Integer.MAX end)
    k_not_negative: k >= 0
  do
    across 0 |..| xs.length - 1 as i do
      xs.set(i, xs.get(i) + k)
    end
  end
```

A value too large for an `Integer` may go on into more arithmetic, a
comparison, a branch of `when` or `old`. Anywhere else, where it is used as an
`Integer`, it must fit in one again, or `Arithmetic_Overflow` is raised there:
an argument (`is_even(n + 1)`), a feature's target (`(n + 1).to_string`), an
element of a literal, a bound of `|..|`, or a variable assigned in a `fn`.

- `/` and `%` still raise on a zero divisor, and `Integer.MIN / -1` is
  `Integer.MAX + 1`.
- `^` is exact too: `2 ^ 64 = Integer.MAX + Integer.MAX + 2` holds. A negative
  exponent still raises, and so does a result of more than a million bits,
  which no computer could hold for long.
- Beside a `Real`, an exact value is the `Real` nearest it.
- `Byte`, `Integer16` and `Integer32` arithmetic gives an `Integer` anyway,
  so it is exact too; unary minus on an `Integer16` or `Integer32` keeps its
  type, and raises as before.
- A refinement type's predicate (`where n: ...`) is part of the type, not a
  contract: its arithmetic overflows as code does.

A contract that never overflowed gives the same answers as before, and costs
nothing more: a clause computes exactly only where a value could be too large.

Code that needs numbers past 64 bits uses the library class
`Big_Integer` (`intern math/Big_Integer`, see the
[math libraries](../ref/math.md#mathbig_integer)). A contract never needs it.

### Recursion variants

A recursive routine may say why its recursion ends, as a `from` loop does
with its `variant`. The routine's `variant`, written after its `require`,
is an `Integer` that is never negative and is smaller at each recursive
call:

```nex
function sum_to(n: Integer): Integer
  require
    natural: n >= 0
  variant
    n
  do
    if n = 0 then
      result := 0
    else
      result := n + sum_to(n - 1)
    end
  end
```

Functions, methods and constructors may have one; a function declared
inside a block may not. The variant is checked at each call from a routine
to itself, or to another routine that may call it back: such routines form
a *cycle*. A call within a cycle must give the callee a variant that is at
least 0 and less than the one its caller started with. Otherwise it raises
`Variant_Violation`. The call that enters a cycle from outside it has
nothing to be compared with, and is not checked:

```nex
function is_even(n: Integer): Boolean
  variant
    n
  do
    if n = 0 then
      result := true
    else
      result := is_odd(n - 1)
    end
  end

function is_odd(n: Integer): Boolean
  variant
    n
  do
    if n = 0 then
      result := false
    else
      result := is_even(n - 1)
    end
  end
```

Here `is_even` and `is_odd` form one cycle, and each call within it passes
`n - 1`. A call of a method may reach any override of it, so overrides are
part of the same cycle. If one routine in a cycle has a variant, each must:
otherwise the type checker reports the one without. A routine that calls
others but is in no cycle has no use for a variant, and its variant is
never checked.

When an exception leaves a recursion, a `rescue` that catches it starts
again from the variants in force where the `rescue` is. With
`--skip-contracts` variants of recursion are not checked.
[`nex verify`](../cmd/verify.md) proves that each call within a cycle makes
the variant smaller.

### Lemmas

A *lemma* states a fact and proves it, for
[`nex verify`](../cmd/verify.md#lemmas). It is declared at the top level
like a function with no result, `lemma` in place of `function`, and is
called as a statement:

```nex
lemma sum_formula(n: Integer)
  require
    in_range: 0 <= n and n <= 1000000
  variant
    n
  do
    if n > 0 then
      sum_formula(n - 1)
    end
  ensure
    closed_form: 2 * sum_to(n) = n * (n + 1)
  end

function triangle(n: Integer): Integer
  require
    in_range: 0 <= n and n <= 1000000
  do
    sum_formula(n)
    result := n * (n + 1) / 2
  end
```

Its `ensure` is what it states; its `require`, where that holds; and its
body, the proof. A program never runs a lemma: a call of one evaluates its
arguments and nothing else, so neither its body nor its contract is run
or checked, and the call costs nothing. `nex verify` proves the lemma, and
at each call checks its `require` and assumes its `ensure`.
[`nex check`](../cmd/check.md) tests what it states.

`lemma` is a keyword only at the start of a declaration, followed by a
name and `(`: elsewhere it is an ordinary name, as in `let lemma := 3`.

### Ghost variables

A *ghost variable* exists only for proofs, for
[`nex verify`](../cmd/verify.md#ghost-code). It is declared in a routine's
body with `let ghost`:

```nex
function largest(xs: Array[Integer]): Integer
  require
    not_empty: not xs.is_empty
  do
    let ghost found_at := 0
    result := xs.get(0)
    across 1 |..| xs.length - 1 as i
    invariant
      known: 0 <= found_at and found_at < xs.length and result = xs.get(found_at)
    do
      if xs.get(i) > result then
        result := xs.get(i)
        found_at := i
      end
    end
  ensure
    an_element: across xs as x some x = result end
  end
```

What declares, assigns or reads a ghost variable is *ghost code*: a
program never runs it, so it does what it does without it, and an
invariant clause or assertion that reads one is not checked when it runs.
Code that is not ghost cannot read a ghost variable or be under a
condition that reads one, and only a lemma may be called with one. A ghost
variable cannot be declared at the top level, in the REPL or in an
anonymous function.

`ghost` is a keyword only between `let` and a name: elsewhere it is an
ordinary name, as in `let ghost := 3`.

### Contracts and inheritance

An override inherits every ancestor's contract. Its own `require` is OR-ed with
the inherited precondition, so it can only accept *more* calls. Its own `ensure`
is AND-ed with the inherited postcondition, so it can only promise *more*. An
override with no `require` keeps the precondition it inherits.

A call that breaks such a combined precondition has broken every alternative,
so the violation names the failing assertion of each, ancestor first:
`Precondition violation: positive or is_neg_one`. Postconditions and class
invariants are AND-ed, so a violation names the one assertion that failed,
wherever it was declared.

A deferred routine can state the contract that every implementation inherits.
Put `require` before `deferred` and `ensure` after it. An `ensure` is closed by
`end`:

```nex
deferred class Shape
  feature
    scale(x: Integer): Integer
      require
        positive: x > 0
      deferred
      ensure
        bigger: result > x
      end

    area: Real deferred ensure non_negative: result >= 0.0 end
end
```

A routine's first declaration with no `require` accepts every call. Since an
override can only widen that, a `require` added further down could never be
checked, and the type checker rejects it. The precondition belongs on the
first declaration, which may be a deferred one:

```nex
class Parent
  feature
    f(x: Integer) do ... end
end

class Child
  inherit Parent
  feature
    f(x: Integer)
      require positive: x > 0   -- error: Parent.f accepts every call
      do ... end
end
```

Inherited assertions are checked under the override's own parameter names, so
an implementation may rename its parameters. It may not take a name that the
inherited contract already uses for something else, such as a field: that
name would then mean the parameter.

### Contracts checked at compile time

Some broken preconditions are caught before the program runs. When a call
can never satisfy the callee's precondition, whatever its variables hold
there, it would fail every time, so the type checker rejects it:

```nex
function safe_div(a, b: Integer): Integer
  require
    nonzero: b /= 0
  do
    result := a / b
  end

print(safe_div(10, 0))
-- Type error at line 8, column 7: This call to safe_div can never meet its
-- precondition `nonzero` (b /= 0), since b is 0. The call would always fail.
```

The checker puts each argument in place of its parameter and works out each
assertion of the precondition. It reports an assertion only when it is
certainly false. One it cannot decide is left to the check at run time, so
this never rejects a call that could succeed. At present it decides:

- calls of free functions and constructors (`create Stack.make(0)`). A call
  of a feature on an object is left to run time: an override in the object's
  class may accept more calls than the routine of its declared type.
- arguments that are `Integer`, `Boolean`, `Char`, `String` and `Real`
  constants, or arithmetic on them (`3 - 3`, `1.0 / 0.0`). A `Real` follows
  the doubles: `NaN` is equal to nothing and ordered with nothing, so
  `sqrt_of(0.0 / 0.0)` cannot meet `x >= 0.0`.
- local variables and parameters of those types, except `Char`, from what
  the code around the call guarantees of them (see below).
- assertions made of those values with `+ - * / %`, comparisons, `and`, `or`,
  `implies` and `not`, and a `String`'s `length`. Most other feature calls
  are undecided.

What the code guarantees of a variable comes from the routine's `require`,
the conditions of `if`, `elseif` and `when`, the left side of `and` and
`implies`, a guard such as `if n > 0 then raise "..." end`, a loop's `until`,
and the variable's refinement type:

```nex
function ratio(total, count: Integer): Integer
do
  if count = 0 then
    result := safe_div(total, count)
  end
end
-- This call to safe_div can never meet its precondition `nonzero` (b /= 0),
-- since b is count, which is 0 here. The call would always fail.
```

It stops holding where the variable is assigned. A field is not followed,
and neither is the value a variable was given: `let d := 0` followed by
`safe_div(10, d)` compiles, and fails when it runs. That is how to show a
precondition failing on purpose. [`nex verify`](../cmd/verify.md) follows
those values too.

With `--skip-contracts`, preconditions are not checked at run time, so such a
call might succeed, and it is not rejected.

A constant given a refinement type is checked the same way (see [Refinement
Types](#refinement-types)). `--skip-contracts` does not turn this off, since
refinement types are still checked at run time.

## Error Handling

```nex
let attempts: Integer := 0
do
  attempts := attempts + 1
  if attempts < 3 then
    raise "not ready yet"
  end
  print("done on attempt " + attempts)
rescue
  print("failed, trying again...")
  retry                        -- jump back to do and try again
end
```

`raise` throws an error. `rescue` catches it (the value is in `exception`).
`retry` jumps back to the `do` block and runs it again from the top.

## Case / Of

```nex
case direction of
  "up"    then print("going up")
  "down"  then print("going down")
  else         print("standing still")
end
```

## Sealed Classes

A `sealed` modifier closes a class hierarchy. Only classes defined together with the sealed class can extend it. The typechecker knows the complete set of subclasses and can verify that every variant is handled.

A sealed class must be declared `deferred` — it cannot be instantiated directly, and the typechecker rejects a `sealed` class that is not also `deferred`. (Otherwise a bare instance of the parent would be a runtime value that an exhaustive `match` over its subclasses does not cover.)

```nex
sealed deferred class Result
end

class Ok
  inherit Result
  feature value: Integer
  create make(v: Integer) do value := v end
end

class Err
  inherit Result
  feature msg: String
  create make(m: String) do msg := m end
end
```

## Sum Types (`union`)

Writing a sealed hierarchy by hand is verbose: a `sealed deferred class` parent plus a full `class … inherit … feature … create make` for every variant. The `union` form is concise sugar for exactly that shape.

```nex
union Order
  Draft
  Placed(id: String, total: Real)
  Shipped(tracking: String, at: Date)
end
```

This desugars to a `sealed deferred class Order` parent and one ordinary class per variant. Each variant's payload becomes `feature` fields plus an auto-generated `make` constructor, so construction and matching are the same as for hand-written sealed classes:

```nex
let o: Order := create Placed.make("A-100", 42.0)

match o of
  Draft   as d then print("draft")
  Placed  as p then print(p.id)       -- payloads are ordinary fields
  Shipped as s then print(s.tracking)
end
```

- A variant with no payload (`Draft`) has nothing to initialise, so, like a hand-written class with no fields, it gets no constructor: create it with `create Draft`. (An `enum union` member is taken from its type instead, `Color.Red`.)
- Generic parameters carry through to every variant: `union Result[T]` gives `Ok`/`Err` that inherit `Result[T]`.
- Because a `union` *is* a sealed hierarchy after desugaring, `match` exhaustiveness is checked exactly as in the previous section — a missing variant is a compile-time error.

The `union` form is deliberately data-only. When a variant needs its own contracts, invariants, or methods, write the explicit `sealed deferred class` form above; both compile to the same thing.

### Enumerations (`enum union`)

When every variant is payload-free, prefix the declaration with `enum` to get an enumeration — a closed set of named, ordered, canonical values:

```nex
enum union Color
  Red
  Green
  Blue
end
```

On top of the plain `union` desugaring (a sealed hierarchy plus `match` exhaustiveness), `enum` adds three things:

```nex
print(Color.Red == Color.Red)        -- true: interned, one canonical value
print(Color.Red < Color.Green)       -- true: ordered by declaration order
print(Color.values.length())         -- 3: an Array[Color] of every member
across Color.values as c do print(c.ordinal) end   -- 0  1  2
```

- **Members** are interned constants on the type: `Color.Red` is *the* one `Red`, so `==` (reference identity) holds — no allocation per use.
- **Ordering** comes from `Comparable`: members compare by the order they are written.
- **`values`** is an `Array[Color]` of all members, in declaration order.

`enum` is allowed only when every variant is payload-free and the union is non-generic — its members are canonical constants, which need a concrete type. A variant may not be named `values`, `ordinal`, or `compare` (those back the generated members). Plain `union` never gains any of this; the enrichment is opt-in.

## Standard Result and Option

The standard library provides two sealed sum types for error handling and
optional values, imported with `intern`:

```nex
intern data/Result
intern data/Option

let r: Result[Integer, String] := create Ok[Integer, String].make(10)
let doubled: Result[Integer, String] :=
  result_map(r, fn (x: Integer): Integer do result := x * 2 end)
print(doubled.unwrap_or(0))          -- 20

let o: Option[Integer] := create Some[Integer].make(7)
print(o.get_or(0))                   -- 7
```

- `Result[T, E]` is `Ok(value: T)` or `Err(error: E)`; `Option[T]` is
  `Some(value: T)` or `None`.
- Query/unwrap are methods: `is_ok()`, `is_err()`, `unwrap_or(fallback)` on
  `Result`; `is_some()`, `is_none()`, `get_or(fallback)` on `Option`.
- Transforming combinators are free functions (they introduce a fresh type
  parameter): `result_map`, `result_and_then`, `result_map_err`; `option_map`,
  `option_and_then`, `option_filter`. `and_then` is the bind that chains fallible
  steps and short-circuits on the first `Err`/`None`.
- Construction infers type arguments from the constructor's arguments, so
  `create Ok.make(10)` gives `Ok[Integer, Any]` — assignable to
  `Result[Integer, String]` (a parameter the constructor does not mention, like
  `Err`'s value type here, stays `Any` and acts as a wildcard). Write explicit
  arguments (`create Ok[Integer, String].make(…)`) when you need to pin them.

## Match Statement

`match` dispatches on the runtime type of an expression. Used with a sealed parent class it becomes an exhaustive type switch — every variant must be handled or the typechecker rejects the program:

```nex
match r of
  Ok as ok then
    print(ok.value)
  Err as err then
    print(err.msg)
end
```

- Each `ClassName as var then` clause binds `var` to the matched object, typed as `ClassName`. A clause's body is a single statement — use `do ... end` for more than one.
- The typechecker verifies all sealed subclasses are covered. A missing variant is a compile-time error.
- An `else` branch covers remaining cases and suppresses the exhaustiveness check:

```nex
match r of
  Ok as ok then
    print(ok.value)
  else
    print("not ok")
end
```

### Destructuring and wildcards

A clause may destructure the matched variant's payload fields by name, instead of
binding the whole object and reading `.field`:

```nex
match order of
  Draft                   then print("draft")
  Placed(id, total)       then print(id)        -- bind fields id, total
  Shipped(tracking as t)  then print(t)         -- rename tracking→t, ignore at
end
```

- `Variant(a, b)` binds the payload fields named `a` and `b` to locals of the
  same name; `Variant(a as x)` binds field `a` to a local `x`. Order does not
  matter — fields are matched by name, and a field you do not name is ignored.
- In a field pattern the name **before** the colon is always a field of the
  variant, and `:` means exactly one thing: *this field has this type*
  (`total: Integer`). Renaming is `as`. So `Variant(a: x)` does not bind `x`; it
  requires field `a` to be an `x`, and is an error unless `x` names a type.
  To compare a field to a value, use a guard.
- `as` still binds the whole value and composes with destructuring
  (`Placed(id, total) as p then …`). A clause may bind neither (`Draft`).
- `_` is a catch-all, equivalent to `else`, and likewise suppresses the
  exhaustiveness check.

Destructuring and `_` are pure sugar over the type-dispatch form above, so
exhaustiveness and type checking behave identically (a destructured field the
variant does not have is a compile-time error).

### Guards

A clause may add an `if <boolean>` guard, evaluated after the type match and
destructuring. A false guard falls through to the next clause:

```nex
match order of
  Placed(id, total) if total > 1000 then flag(id)
  Placed(id, total)                 then charge(id, total)
  Draft                             then note_draft()
end
```

- The guard may reference the destructured fields and the `as` binding.
- A guard must be `Boolean`.
- A guarded clause does **not** count toward exhaustiveness (it might not fire),
  so a variant handled only by guarded clauses still needs an unguarded clause,
  a `_`, or `else`.

Guards run on the JVM (compiled) and interpreter backends.

### Comparing a field to a value

Use a guard. There is no literal field pattern: `Move(dx: 0)` was once sugar for
`Move(dx) if dx == 0`, and it is now rejected, with an error naming the guard to
write.

```nex
match cmd of
  Move(dx, dy) if dx = 0 and dy = 0 then stay()
  Move(dx, dy)                      then move(dx, dy)
  Say(text) if text = "quit"        then bye()
  Say(text)                         then say(text)
end
```

The guard is not merely the surviving spelling — it is the better one. It binds
the field it constrains (the literal form did not, so a body naming that field
silently saw `nil`), and it leaves `:` with exactly one meaning in a field
pattern: *this field has this type*.

### Type patterns

A field pattern may pin a field to a *type* with `field: Type`; the clause
matches only when the field is one at runtime, and binds the narrowed field
under its own name:

```nex
match shape of
  Box(content: Circle) then print(content.radius)   -- content is a Circle here
  Box(content)         then print("not a circle")
end
```

- Like a guard, a type pattern is a test, so a clause constrained by one does
  not count toward exhaustiveness. A test against the field's *declared* type is
  therefore a no-op that only costs you the exhaustiveness check — narrow a wider
  type (`content: Any` down to `Circle`); do not restate a known one.
- The type may be a builtin (`total: Integer`), a user class, a parameterized
  type (`items: Array[String]`), or a `declare type` alias, which is tested as
  the type it names.
- A **refinement** (`declare type Quantity = Integer where n: n > 0`) may *not*
  be used here, and is rejected. A type pattern is a runtime test, and a
  refinement's predicate is erased at runtime — the test could only check
  `Integer` and would match values `Quantity` excludes. Test the base type and
  put the predicate in a guard, or narrow with a typed `let`, which does run it.

### Nested patterns

A type pattern may go on to match the narrowed field's payload —
`field: Type(sub-patterns)`:

```nex
match result of
  Ok(value: Some[Integer](value as x)) then use(x)   -- Ok whose value is a Some
  _                                    then fallback()
end
```

- The field is narrowed with a runtime type test; if it is not that variant, the
  clause falls through (so, like a guard, a nested pattern does not count toward
  exhaustiveness).
- With sub-patterns you reach the value through them, so the field itself is not
  bound; without them (`inner: Some[Integer]`) the narrowed field binds as
  `inner`.
- Sub-patterns are matched **by field name** and nest arbitrarily deep. Give the
  nested type its arguments (`Some[Integer]`) for the bound sub-fields to keep
  their element type; without them the sub-fields bind as `Any`.
- Match binding now carries the subject's generic arguments onto the clause
  variable, so a matched field such as `o.inner` has its real type
  (`Option[Integer]`, not `Option[Any]`) — which is what lets the nested test
  type-check.

Nested patterns run on the JVM (compiled) and interpreter backends.

## Scoped Blocks

```nex
let x: Integer := 10
do
  let x: Integer := 99          -- shadows the outer x
  print(x)                      -- 99
end
print(x)                        -- 10
```

## Type Conversion: convert

```nex
convert <value> to <name>:<Type>
```

- Returns `true` if conversion succeeds, else `false`.
- On success, `<name>` is bound to the converted value.
- On failure, `<name>` is bound to `nil`.
- Conversion follows Java-style related-type rules:
  `<Type>` must be a supertype or subtype of the runtime type of `<value>`.
- `convert` never changes a number's representation, so converting between `Integer`, `Byte`,
  `Integer16`, `Integer32` and `Real` is rejected. Use `to_byte()`, `to_integer16()`,
  `to_integer32()`, `to_integer()` or `to_real()`.

```nex
do
  convert vehicle_1 to my_car:Car
  -- my_car is visible in this block
end
```

```nex
if convert vehicle_1 to my_car:Car then
  my_car.sound_horn
end
```

In a contract clause (`require`, `ensure`, or an `invariant`), the name is
visible only within that clause, since the clause might not run (contracts
can be skipped, and an inherited precondition can be met by another
alternative). It must be a new name: not a parameter, local or field already
in scope.

```nex
pred(n: Number): Number
  require
    not_zero: not (convert n to z: Zero)            -- z is unused, and fine
    has_pred: convert n to s: Succ and s.pred /= nil -- s, for this clause only
  do ... end
```

## Object Test: `?<expr> as <name>`

```nex
?<expr> as <name>
```

- `<expr>` must have a detachable (`?T`) type. Returns `true` if `<expr>` is
  non-`nil`, else `false`.
- On success, `<name>` is bound to `<expr>`'s attached (non-detachable) value
  for the branch this guards.
- Unlike `x /= nil`, `<expr>` can be any expression, not just a bare
  identifier — a dotted chain (`?p.age as a`) or a safe-navigation read
  (`?p?.age as a`) narrows directly, no intermediate `let` needed.
- Chains of `and` are each narrowed in turn, so a later conjunct can use an
  earlier one's binding:

```nex
if ?p.age as a and ?q.age as b then
  print(when a < b then "p is younger" else "p is not younger" end)
end
```

The same goes for `x /= nil`: after `if x /= nil and y /= nil then`, both `x`
and `y` are attached in the branch.

The right side of an `and` sees the left side's narrowing wherever the `and`
appears, not only in an `if`, since it runs only when the left side held. So a
contract can guard its own access:

```nex
f(b: ?Box): Integer
  require
    big: b /= nil and b.n > 10
  do ... end
```

The narrowing ends with the `and`: after `let ok := b /= nil and b.n > 10`, `b`
is still `?Box`. The right side of an `implies` sees the left side's narrowing
in the same way (`b /= nil implies b.n > 10`), since it too runs only when the
left side held. An `or` narrows nothing, and an `if` whose condition is an
`implies` narrows nothing in either branch.

`x /= nil` narrows a local or a parameter, and only while nothing can have made
it `nil` again:

- Assigning it a value that may be `nil` (`x := nil`, `x := find()` returning
  `?T`) ends the narrowing for the rest of every enclosing block. Assigning an
  attached value keeps it. In one branch of an `if` or `match`, the other
  branches are unaffected.
- A loop body that assigns `x` ends a narrowing made before the loop, since
  the next iteration sees the assignment. So does a block whose `rescue` can
  `retry` it, when the block or the `rescue` assigns `x`.
- A local that some closure or `spawn` body assigns is never narrowed: any
  call may run that closure. A closure reading a narrowed local sees it
  narrowed only if nothing in the routine assigns that local.
- A **field** is never narrowed by `x /= nil`, since any call (or another
  task) may reset it. Bind it to a local with the object test instead; the
  local stays attached whatever happens to the field:

```nex
if ?socket as s then
  close_all()
  s.close()
end
```

## Anonymous Functions

```nex
let add: Function(a: Integer, b: Integer): Integer :=
  fn (a, b: Integer): Integer do result := a + b end
print(add(3, 4))                -- 7
```

A function whose body only computes its result can be written with `=>` and
the expression. Its result type is the expression's (or the one the context
expects), and the expression runs as far to the right as an expression can:

```nex
let double := fn (n: Integer) => n * 2
print(double(21))                       -- 42
names.sort(fn (a, b) => a.length - b.length)
let say := fn (m: String) => print(m)   -- no result: the call is the body
```

`fn (x) => e` means `fn (x) do result := e end`. Use the `do ... end` form for
anything with statements, contracts or `rescue`. Writing a user-defined
generic function over a function argument becomes easy too: for
`map_all[T, U](xs: Array[T], f: Function(x: T): U): Array[U]`, the call
`map_all(["a", "bb"], fn (s) => s.length)` takes `T` from the array and `U`
from what the function returns, so it gives an `Array[Integer]`.

Bare `Function` is still valid and compatible with any typed function value:

```nex
let f: Function := fn (n: Integer): Integer do result := n * 2 end
```

When the target already carries a concrete `Function(...)` type, `fn`'s own
parameter and return types can be left out — they're inferred from that
target:

```nex
let add2: Function(a: Integer, b: Integer): Integer := fn(a, b) do result := a + b end
print(add2(3, 4))                -- 7
```

The same works when `fn` is passed as an argument: the parameter it is passed
to supplies the types. That covers methods, free and generic functions,
constructors, and built-ins such as `Array.sort`:

```nex
function twice(f: Function(n: Integer): Integer, x: Integer): Integer do
  result := f(f(x))
end
print(twice(fn (n) do result := n * 3 end, 2))     -- 18

let names: Array[String] := ["bo", "ann"]
print(names.sort(fn (a, b) do result := a.length - b.length end))   -- ["bo", "ann"]

server.post("/echo", fn (req) do                   -- req is an Http_Request
  result := create Http_Server_Response.make(200, req.body(), {})
end)
```

For a generic function, the other arguments are looked at first:
`apply_to[T](x: T, f: Function(v: T): T)` called as `apply_to(10, fn (v) do
result := v + 1 end)` binds `T` to `Integer` from `10`, so `v` is an
`Integer`.

Inference only works where a target type is actually available: a typed
`let`, or a parameter of a `Function(...)` type. With no such context (`let f
:= fn (x) do ... end`), every parameter needs its own explicit type, or it's a
compile error.

A `Function(...)` type's parameter names are for documentation only — they
can be dropped, leaving just the types:

```nex
let is_positive: Function(Integer): Boolean := fn(n: Integer): Boolean do result := n > 0 end
```

An `fn` takes the same `require`, `ensure` and `rescue` clauses as a named
routine:

```nex
let half := fn (n: Integer): Integer
  require
    even: n % 2 = 0
  do
    result := n / 2
  ensure
    halved: result * 2 = n
  end
print(half(10))                 -- 5
```

### Local functions

A `function` written inside a routine (or any other block) is local to it. It
is a closure with a name: `function f(...) ... end` there means
`let f := fn (...) ... end`, so it sees the enclosing parameters and locals,
may call itself, and can be returned as a value.

```nex
declare type Pair = Function(Integer): Any

function cons(x, y: Any): Pair
do
  function dispatch(m: Integer): Any
  require
    valid_selector: m = 0 or m = 1
  do
    if m = 0 then result := x else result := y end
  end
  result := dispatch
end

let p := cons(1, "two")
print(p(0))                     -- 1
print(p(1))                     -- "two"
```

`old` is not available in the `ensure` of an `fn` or a local function; it
belongs to the postconditions of methods and constructors.

## Type Aliases

`declare type` binds a name to any type expression — most commonly used to
name a function signature for reuse:

```nex
declare type Transformer = Function(n: Integer): Integer

let double: Transformer := fn (n: Integer): Integer do result := n * 2 end
let square: Transformer := fn (n: Integer): Integer do result := n * n end
```

Any type can be aliased, not just function types:

```nex
declare type Matrix = Array[Array[Real]]
```

## Refinement Types

A `declare type` with a `where` clause is a **refinement type**: an existing type
narrowed by a boolean predicate, without declaring a class.

```nex
declare type Quantity   = Integer where n: n > 0
declare type Percentage = Real    where p: p >= 0.0 and p <= 100.0
declare type NonEmpty   = String  where s: s.length() > 0
```

`where n: <expr>` binds the value under test to `n` (any name) and gives a
boolean predicate over it, mirroring the `label: condition` shape of contracts.

A refinement is its base type with a checked constraint — **not** a class: no
fields, no constructor, no wrapper. A `Quantity` *is* an `Integer` at runtime, so
it interoperates freely with its base:

```nex
let q: Quantity := 5          -- checked: raises if the value is not > 0
let total: Integer := q + 10  -- free: a Quantity is an Integer
```

The predicate is enforced wherever a value is **narrowed** into the refinement —
a `let` of that type, a parameter of that type (checked at the call boundary),
and a return of that type. Widening (`Quantity` → `Integer`) is always free.

```nex
function debit(amount: Quantity): Integer do   -- amount checked on entry
  result := amount
end
```

A constant that can never satisfy the predicate is a type error, in a `let`,
an assignment to a variable, or an argument of a free function or a
constructor:

```nex
let q: Quantity := 0   -- Type error: 0 is not a Quantity: a Quantity n must satisfy `n > 0`.
debit(-5)              -- Type error: -5 is not a Quantity: ...
```

Notes and current limits:

- Operations do not propagate the refinement: `q + q` is an `Integer`. Flow the
  result back into a refinement-typed binding to re-check it.
- Fields, `convert` targets, `?R` detachable bindings, and `distinct` nominal
  newtypes are not yet checked/supported — use a class where you need those.
- The predicate should be side-effect free.

## Generics

```nex
class Box [T]
  feature
    value: T
  create
    make(v: T) do value := v end
end

let b: Box [Integer] := create Box[Integer].make(42)
b.value -- 42
```

Type arguments must match exactly: a `Box[Dog]` is not a `Box[Animal]`, even
though a `Dog` is an `Animal`. Otherwise an `Animal` could be put into the
`Box[Dog]` through it. The same holds for `Array`, `Map` and `Set`, and for
`Any`: a `Box[Dog]` is not a `Box[Any]` either. A `?` is part of the
argument, too: an `Array[?String]` is not an `Array[String]`, whose elements
are never `nil`, nor the other way round, since `put(nil)` on the first
would reach the second. Narrowing a `?Array[?String]` with `/= nil` gives
an `Array[?String]`. Arguments left to inference
fit what the context needs: `let xs: Array[Integer] := []`, and
`let b: Box[Any] := create Box.make(5)` makes a `Box[Any]`.

A value of type `Any` reaches a more specific type, a generic one included,
only through `convert`: `if convert json.parse(text) to m: Map[String, Any] then`.

Generic functions use the same bracket syntax after the function name:

```nex
function first[T](values: Array[T]): T do
  result := values.get(0)
end

print(first([10, 20, 30]))      -- 10
print(first(["a", "b", "c"]))   -- "a"
```

Multiple generic parameters are allowed:

```nex
function pick_or_default[K, V](present: Boolean, value: V, fallback: V): V do
  result := when present then value else fallback end
end
```

Anonymous functions can also declare generic parameters explicitly:

```nex
let id: Function := fn[T](x: T): T do
  result := x
end

print(id(42))                   -- 42
```

### Constrained Generics

`T -> Bound` constrains a generic parameter to a type, and the body may then use
the routines and fields of that bound on a value of type `T`. The bound may be a
builtin such as `Comparable`, or any class you declare:

```nex
deferred class Shape
  feature
    area: Integer deferred
    name: String
end

function total_area[T -> Shape](xs: Array[T]): Integer do
  result := 0
  across xs as s do
    result := result + s.area()     -- a routine of the bound
  end
end
```

Calls through a bound dispatch dynamically, so a deferred routine resolves to the
runtime subclass's override. The bound itself must be a plain type name: a
parameterized bound (`[T -> Addable[T]]`) is not yet supported.

## Assignment

```nex
x := 10                         -- set an existing variable
let y: Integer := 20            -- create a new variable
this.name := "Nex"              -- set a field inside a method
```

## That's it!

Nex reads like English: `if...then...end`, `from...until...do...end`, `repeat...do...end`, `across...as...do...end`, `class...feature...end`.
Write what you mean, and Nex will check that you mean what you write.
