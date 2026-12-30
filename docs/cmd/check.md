# Testing Against Contracts

```text
nex check FILE [options]
```

Tests the classes and free functions of `FILE` against the contracts they
already have, with no tests to write. For each class it creates objects and
calls their public routines in random sequences, with generated arguments.
Each way it finds to break a contract is reported, shrunk to the shortest
sequence of Nex statements it can find that shows it. For a copy of
`examples/stack.nex` whose `make` has lost its `require`:

```text
$ nex check stack.nex
Checking stack.nex (seed 1, compiled)

class Stack[Integer]: 100 sequences, 1024 calls (292 rejected by preconditions)
  FAIL  Class invariant `positive_capacity` does not hold after Stack.make
        shortest example found (1 step):
        let o1 := create Stack[Integer].make(0)    -- Class invariant violation: positive_capacity
  FAIL  Class invariant `valid_top` does not hold after Stack.make
        shortest example found (1 step):
        let o1 := create Stack[Integer].make(-1)    -- Class invariant violation: valid_top
  note  no postcondition, so only crashes and broken invariants can be found in: clear, is_empty, is_full, peek, size

2 failures found. The examples are saved in .nex-check/stack.edn and tried first next time.
To repeat this run: nex check stack.nex --seed 1
```

Here `make` needs `require positive: capacity > 0`.

## What counts as a failure

The contracts decide each call's outcome:

- A call whose own precondition does not hold is the checker's mistake. It
  is dropped and counted as rejected.
- Once the precondition has held, the routine is responsible for what
  happens. A broken postcondition, class invariant, `assert`, loop invariant
  or loop variant is a failure. So is a broken precondition of a routine it
  calls, a crash (a void value, an index out of range, a division by zero, a
  stack overflow), and a call that does not return within the time limit.
- An exception the routine raises itself, with `raise`, is how it reports
  an error. It is noted, not counted, unless `--strict` is given.
- A value outside a refinement type (`declare type Quantity = Integer where
  n: n > 0`) passed to a parameter of that type is a bad input, like a
  broken precondition, and is dropped.
- A call that would wait for ever on a channel, a `receive` from an empty
  one or a `send` to a full one, is dropped too, and counted apart as
  "would wait for ever on a channel". During a check no other task runs
  that could send or receive, so the call waits for nothing: the checker
  says so at once rather than when the time limit runs out. A `receive(ms)`
  or `send(v, ms)` gives its timeout result (`nil`, `false`) at once, as
  it would after waiting.

A failure is reported once, however many routines lead to it. A broken
contract is told apart by the contract (its kind, label and routine). A
crash or a hang is told apart by the routine called and the kind of
failure.

## What is tested

- Each class `FILE` declares, other than deferred classes. Its public
  routines are called, inherited ones included, and its objects are made
  with each of its creation procedures. A class with no creation procedure
  is made with `create C`.
- `FILE`'s free functions, as one more unit, with its lemmas
  ([Lemmas](verify.md#lemmas)). A lemma is called as a test of what it
  states: its body never runs, but its `require` and `ensure` are checked,
  at each call of it, in a test or in a routine that calls it. So a false
  lemma, or a routine that calls one where its precondition does not hold,
  is a failure, though a run of the program never checks either.
- Classes in files that `FILE` interns are used to make arguments, but not
  tested themselves.

A generic class is tested as one instantiation. Each generic parameter is
`Integer`, or the program class it is constrained by:
`Stack[Integer]`, `Sorted_List[Person]`.

A routine is not called, and the report says why, when:

- it may reach outside the program: use files, the network, the clock,
  random numbers, the console, tasks or channels, call `sleep` or `exit`, or
  run host code in a `with` block. This is read from the routine's text and
  from the routines it calls, so a routine that calls one of these is not
  called either. Calls are followed by name, so a routine that calls a
  harmless routine sharing a name with one of these is not called either.
  `--allow-effects` calls them all anyway. The library's `math/Big_Integer`
  runs host code but reaches nothing outside, and its objects never
  change, so a routine that uses it is called.
- a parameter has a type no value can be made for: a bare `Function`, a
  `Function(...)` type whose result no generated function can give, or a
  built-in class other than the scalar and collection types, `Channel`,
  `Task` and the atomics.

## Generated arguments

| Type | Values |
|---|---|
| `Integer` | Mostly small, sometimes extreme; often a number the program itself contains, or the value of an integer field or the size of a collection field of the object being called, each with its neighbours |
| `Integer16`, `Integer32`, `Byte` | Small values and the limits of the type |
| `Real` | Zero, small and large values, fractions |
| `Boolean` | `true`, `false` |
| `Char` | Letters, digits, space, punctuation |
| `String` | Empty, short, with spaces, quotes and non-ASCII characters, and strings the program itself contains |
| `Array`, `Set`, `Map` | Zero to three elements of the element type |
| A program class | An object made earlier in the sequence, or a new one made with a creation procedure of the class or of a class that inherits from it |
| `?T` | Sometimes `nil` |
| `Function(...)` | One of a few `fn`s that fit the type (see below) |
| `Any` | An `Integer` or a `String` |
| `Channel[T]` | An empty buffered channel of capacity 1, 2 or 4: `create Channel[T].with_capacity(2)` |
| `Task`, `Task[T]` | A task that has finished, with a generated result: `spawn do result := 3 end` |
| `Atomic_Integer`, `Atomic_Integer64`, `Atomic_Boolean`, `Atomic_Reference[T]` | One holding a generated value (`nil` sometimes, for `Atomic_Reference`) |

A function argument is an `fn` that does nothing, for a procedure type. For
a function type it returns a constant of the result type, one of its
parameters, or a little computed from them, such as `a + 1`, `a > 0`,
`a - b` or `a.length - b.length`:

```text
let r1 := o1.apply_twice(fn (a: Integer): Integer do result := 0 end, 1)
```

## Reading the report

Each tested unit gets a line saying how many sequences ran, how many calls
they made, and how many calls were rejected by preconditions. Then come its
failures:

- `FAIL` names what broke and the routine it belongs to, then the shortest
  example found. Its statements make the objects (`o1`, `o2`, ...), bind
  results (`r1`, ...), and make the call, which is marked with what went
  wrong. Pasted into a Nex file after the classes, they show the failure.
  With `--no-shrink` the example is reported as it was found, under
  `example found, not shortened`.
- `also met calling` lists other routines whose calls broke the same
  contract.
- `note` lines say which routines were not called and why, which were never
  reached in the time, which routines' preconditions never held (so they
  were never really tested), which raised exceptions, and which have no
  postcondition, so that only crashes and broken invariants can be found in
  them.

A failure in a class of an interned file, met only while making an argument,
is listed under `Other classes, met while making arguments`.

## Saved failures

The failures found are saved in `.nex-check/` beside `FILE`, as
`.nex-check/<name>.edn`. The next run tries them first. One that still fails
is reported with `example saved by an earlier run`. One that no longer fails
is reported as `fixed`, and is removed. The folder is removed when nothing
is left in it. To keep it out of version control, add `.nex-check/` to your
`.gitignore`. `--no-save` neither reads nor writes it.

## Repeating a run

The report ends with the command that repeats the run, with its `--seed`.
The same seed makes the same choices. Because the run is limited in time,
a slower or faster machine may get through more or fewer sequences, so it
can still find different failures.

## Options

| Option | Default | Meaning |
|---|---|---|
| `--seed N` | random | The random seed, to repeat a run |
| `--sequences N` | 100 | Sequences of calls per class |
| `--steps N` | 30 | Calls per sequence |
| `--seconds N` | 60 | Time limit for the whole run, shared among the units |
| `--timeout MS` | 2000 | Time limit for one call |
| `--class NAME` | | Test only this class |
| `--routine NAME` | | Call only routines with this name |
| `--interpret` | | Run the program on the tree-walking interpreter, not compiled |
| `--allow-effects` | | Also call routines that may use files, the network, the clock, threads or Java |
| `--strict` | | Count an exception a routine raises itself as a failure |
| `--no-shrink` | | Report failures as found, without shortening them |
| `--no-save` | | Neither read nor write `.nex-check/` |
| `--help` | | Show the options |

`--classpath ENTRIES` works as for [`nex FILE`](run.md).

## Compiled and interpreted

By default the program runs compiled, as [`nex FILE`](run.md) runs it. It
is compiled once, together with a small wrapper function for each kind of
call the checker makes, so no call is compiled on its own. This build also
lets each routine report when its precondition has held, and lets a call
that runs past `--timeout` be stopped, whether a loop or a recursion holds
it up. A program compiled any other way has neither.

`--interpret` runs the program on the tree-walking interpreter instead. Use
it for a program the compiled backend does not support. Both find the same
kinds of failure.

## Exit status

- 0: no failures found.
- 1: at least one failure found.
- 2: `FILE` could not be checked: a syntax or type error, or it could not
  be compiled.
