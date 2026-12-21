# Proposal: Checking and proving contracts

Status: **draft**. Steps 1 and 2 are implemented: the check on constant
arguments (`src/nex/static_contracts.clj`), and the check with ranges, which
uses the range evaluator (`src/nex/ranges.clj`) and facts that the type
checker holds (`src/nex/typechecker.clj`). So is step 3: `nex verify` for
calls (`src/nex/verify.clj`), with the extra facts proofs need, and the
first two parts of step 4, value and state [known
conditions](#known-conditions), step 5, strings in ranges, the first part
of step 6, Z3 as a second prover (`src/nex/smt.clj`, `src/nex/z3.clj`), and
step 7, proving routines without loops (`src/nex/prove.clj`), the
installers and `nex verify` getting Z3 (`src/nex/z3_install.clj`),
step 8, loops, step 9, running what Z3 finds (`src/nex/confirm.clj`), and
step 10, stage B: strings and arrays in proofs, `all` and `any` with pure
functions, and `across ... after` (but for `Set` and `Map` in proofs).
Stage C, objects, is designed as step 11, and its five parts are done:
conversions, objects read, what a routine may change, constructors and
class invariants, and `Map` and `Set`. Stage D, help for hard proofs, is
designed as step 12, and its five parts, termination, quantifiers,
functions as definitions, lemmas (`src/nex/lemmas.clj`) and ghost code
(`src/nex/ghost.clj`), are done. Generics and function values are designed
as step 13, whose first part, generic routines and classes, is done for
generic functions, a class's own routines and objects of a generic type
outside them, and whose second, function values, is done but for following
a known `fn` into its body; `match`, values that may be `nil` (`?T`,
`?String`, `?Integer`) and `T -> Comparable` are followed too. `Real` is
designed as step 14, whose three parts, ranges of `Real`, `Real` in
proofs, and measuring them, are done.

## Summary

Today the type checker rejects a call whose *constant* arguments can never
meet the callee's precondition, such as `percent(3, 0)`. This proposal lets it
use what the surrounding code guarantees as well:

```nex
function percent(part, whole: Integer): Integer
require
  whole_positive: whole > 0
do
  result := part * 100 / whole
end

function report(total, count: Integer)
require
  empty: count <= 0
do
  print(percent(total, count))
end
```

There is no constant in the call `percent(total, count)`. But `report` requires
`count <= 0`, and `percent` requires `whole > 0`, so the call can never succeed.

For each variable, the checker keeps the range of values it may have at that
point in the program. The work comes in three parts:

1. **Reject more calls that always fail**, using ranges learned from `require`
   and `if`.
2. **Report which calls are proved safe**, with a new command, `nex verify`.
   It never changes which programs compile.
3. **Prove that routines keep their promises**: that a routine which is called
   correctly meets its `ensure`, for every input. `nex verify` does this with
   the Z3 solver, in the way the Dafny language does. See
   [Proving routines](#proving-routines), and [What it is for](#what-it-is-for)
   for the uses that motivate it.

## Background

This section explains the ideas the rest of the proposal uses.

**A range describes every value a variable might have.** Inside
`if count <= 0 then`, the range of `count` is "any integer up to 0". Outside
it, nothing is known, so the range is every `Integer`. Working with ranges
instead of single values is called *interval analysis*. It needs no external
solver, and its answers are easy to explain in an error message.

**Evaluating a condition over ranges has three answers.** Take `whole > 0`:

| Range of `whole` | Answer | Why |
|---|---|---|
| up to 0 | false | no value in the range satisfies it |
| 1 to 100 | true | every value satisfies it |
| -5 to 5 | unknown | some do and some do not |

**So each call is in one of three groups:**

| Result | Meaning | What the checker does |
|---|---|---|
| Violated | the precondition is false for every possible value | compile error |
| Proved | the precondition is true for every possible value | nothing |
| Unknown | neither could be shown | nothing, but `nex verify` lists it |

**Unknown is never an error.** This is the rule that keeps the check from
rejecting a call that could succeed. When in doubt, the checker must widen a
range, never narrow it. A range that is too wide only misses an error, which
the run-time check still catches. A range that is too narrow rejects a working
program.

**Calls are checked against the contract, not the body.** Checking a call
reads the callee's `require` and nothing else of the callee.

## Where facts come from

A *fact* is a range known for one variable. Part 1 learns facts from two
places.

**The routine's own `require`.** Each assertion holds when the body starts.

**The condition of an `if`.** The condition is true in the `then` branch and
false in the `else` branch. An `elseif` branch knows that every earlier
condition was false and its own is true. The `when` expression, and the right
side of `and` and `implies`, work the same way.

A condition is broken down like this:

| Condition | Known when it is true | Known when it is false |
|---|---|---|
| `n > 5`, `5 < n` | `n` is 6 or more | `n` is 5 or less |
| `n = 5` | `n` is 5 | `n` is not 5 |
| `n /= 5` | `n` is not 5 | `n` is 5 |
| `ready` (a `Boolean`) | `ready` is true | `ready` is false |
| `not c` | what `c` gives when false | what `c` gives when true |
| `a and b` | both | nothing |
| `a or b` | nothing | both are false |
| `a implies b` | nothing | `a` is true and `b` is false |
| anything else | nothing | nothing |

When a variable has several facts, its range is where they overlap.

The evaluator (`src/nex/ranges.clj`) learns a little more than the table, in
ways that are still never too narrow:

- The other side of a comparison may be any expression, including another
  variable: `n < m` gives `n` a range below the largest value of `m`, and `m`
  one above the smallest value of `n`.
- A range can leave out a few values from its middle, so `b /= 0` is known
  even of a `b` that may be negative or positive, and `a / b` then cannot
  divide by zero. When 0 is an end of the range, the end moves instead:
  `b /= 0` with `b` from 0 to 10 gives 1 to 10.
- `a and b` when false, and `a or b` and `a implies b` when true, give
  whatever holds in either case. With `n` from 0 to 100, `n < 5 or n < 10`
  gives 0 to 9.

Part 1 tracks `Integer` and `Boolean` parameters and locals. Constants of the
types step 1 handles (`Integer`, `Boolean`, `Char`) are checked as they are now.

Step 3 adds more places facts come from. They are used for errors as well
as proofs, except the last:

- **After a guard.** When only one branch of an `if` can complete, as after
  `if n <= 0 then raise "..." end`, the code after it knows what that
  branch knew: here, that `n` is positive. What the branch assigns is
  forgotten.
- **Loops.** The body runs only while the `until` condition is false, and
  the code after the loop knows it is true. The loop's invariant is checked
  before the condition, so it does not know it is false.
- **Refinement types.** A local or parameter of a refinement type, such as
  `q: Quantity` for `Integer where n: n > 0`, has the values its predicate
  allows when nothing more is known. Each value is checked as it enters the
  variable. `result` is not: it starts at its type's default.
- **`let` and assignment values**, for `nex verify` only: see
  [below](#let-values-are-not-used-for-errors).

## When a fact stops holding

These rules decide whether the check is safe, so each one is stated with the
reason for it. The type checker already solves most of the same problems for
nil checks (`env-mark-non-nil`, `env-kill-non-nil!`, `check-exclusive-branches!`
in `src/nex/typechecker.clj`), and facts should be stored and removed the same
way.

1. **Assignment.** `n := ...` removes every fact about `n`, in this block and
   the ones around it. This applies to parameters too, since Nex lets a routine
   assign to its parameters.
2. **Loops.** The body may run again after its own assignments, so a name
   assigned anywhere in a loop loses its facts before the loop is checked.
3. **`retry`.** `retry` runs a block again from its start, so it acts as a
   loop. When a `rescue` contains `retry`, every name assigned in the block or
   in its `rescue` loses its facts before the block is checked. This includes
   facts from `require`, because the precondition is not checked again:

   ```nex
   function f(n: Integer): Integer
   require negative: n <= 0
   do
     if n > 0 then result := n else raise "again" end
   rescue
     n := 7
     retry          -- the body now runs with n = 7
   end
   ```

4. **Closures and `spawn`.** A variable that a closure or `spawn` body assigns
   never has facts, because any call might run the closure. In the other
   direction, no fact from outside is used inside a closure, `spawn` body or
   nested function, which may run later.
5. **Shadowing.** A fact belongs to one variable, not to a name. A new `let` of
   the same name starts with no facts.
6. **Fields.** Fields never have facts. Any call may change one.

### A method's `require` cannot always be trusted

A redefined method accepts whatever *any* of its ancestors' preconditions
accept. So its own `require` may be false in its own body:

```nex
class A
feature
  f(n: Integer)
  require big: n > 10
  do print(n) end
end

class B
inherit A
feature
  f(n: Integer)
  require negative: n < 0
  do print(n) end           -- reached with n = 20
end

(create B).f(20)
```

A method's `require` therefore gives facts only when no ancestor has a method
it redefines. If it is redefined in an heir, its own body is still safe: a
`super` call checks the precondition of the method it calls. Free functions and
constructors have only their own `require`, so they always give facts.

## Deciding a call

Each argument gives a range to its parameter, and the callee's precondition is
evaluated with those ranges. An argument may be an expression:
`half(count - 1)` with `count` up to 0 gives a range up to -1.

As now, only calls of free functions and constructors can be *violated*. An
override may accept more than the declared class does, so a method call that
looks wrong may be fine.

**Overflow.** `Integer` arithmetic that overflows raises an exception. The two
answers treat this differently:

- For *violated*, values that overflow can be ignored. The call fails for
  those too, with a different error.
- For *proved*, they cannot. If evaluating the precondition might overflow or
  divide by zero, the call is not proved.

So evaluating a range must also report whether the operation might raise. Part
1 can work without this, but the evaluator should return it from the start.

**Code that cannot run.** Contradictory facts, such as `if n > 5` inside
`if n < 0`, leave a variable with no possible values. Every condition is then
"false for every value", which would produce errors about code that never runs.
When any variable's range is empty, ranges report nothing. The constant check
is unchanged: `if false then percent(3, 0) end` is still rejected.

**The message** says what is known and about which variable:

```text
This call to percent can never meet its precondition `whole_positive`
(whole > 0), since whole is count, which is 0 or less here. The call would
always fail.
```

## `let` values are not used for errors

The checker could also learn that `n` is 0 after `let n := 0`. Part 1
deliberately does not. Several examples and tests demonstrate a run-time
violation, and they avoid the compile error by putting the constant in a
variable first. Using `let` values would reject them, and leave no simple way
to write such a demonstration.

`nex verify` can use `let` values, since it never rejects a program. That is
where they help most: `let size := 10` followed by `create Stack.make(size)`
can be proved. It uses the value of an assignment the same way, worked out
from what was known before it, so `size := size - 20` gives -10. Such a
demonstration is then reported as failed, which is what it is.

## `nex verify`

Once ranges exist, the same evaluator can say which calls are safe. A new
command lists the ones it could not prove:

```text
$ nex verify report.nex
report.nex: 14 calls with preconditions
  proved   9
  unknown  5

  line 22  percent(total, n)     whole_positive: whole > 0
           n can be any Integer here
  line 31  take(items, i)        in_range: i < items.length
           not a condition nex verify understands
```

For each unknown, it says why: either the range was too wide, or the condition
is of a kind the checker does not handle. The first can often be fixed by
adding a `require` or an `if`. The second shows what the checker should learn
next.

**Method calls can be proved**, even though they cannot be violated. An
override can only accept *more* than the declared class, so a call that meets
the declared class's precondition is safe for every heir.

It is separate from `nex check`, which *runs* the code with generated arguments
to look for failures. `nex verify` only reads it. The two complement each
other: `nex check` can find a failing example, and `nex verify` can show there
is none.

Proofs need more facts than errors do, so this part also adds the
following. They are described under
[Where facts come from](#where-facts-come-from).

- excluded values, so that `if b /= 0 then` proves `b /= 0`, which a range
  cannot express;
- the code after a guard, such as `if n <= 0 then raise "..." end`, where `n`
  is positive;
- loop conditions: the `until` condition is false in the body and true after
  the loop;
- locals and parameters of a refinement type: a `Quantity` is always above 0.
  Assigning to a parameter of one is now checked too (see
  [Bugs found](#bugs-found-while-writing-this));
- `let` values, as above.

## Known conditions

Ranges cover conditions on numbers. The largest group of preconditions
that `nex verify` cannot prove today is of another kind: a condition the
caller has already checked. In `examples/` and `lib/`, about 700 of the
1,800 clauses not proved are a call of a Boolean query, such as
`is_cell_name` (319), `contains_key` (78), `contains` (74) and `has_node`
(64). Typically:

```nex
run_recorded(sheet: Sheet, line: String): String
do
  let cmd := parse_command(line)
  let name := changed_cell(cmd)
  if is_cell_name(name) then
    remember(sheet, name)     -- requires is_cell_name(name)
  end
  result := run(sheet, cmd)
end
```

A *known condition* is a Boolean expression that the checker knows to be
true, or false, at a point of the program. It is learned in the places that
facts are, and a precondition that matches it is proved. This is a step of
its own, before strings (see [Plan](#plan)).

### Where known conditions come from

They come from the same places as facts: a routine's `require`, the
condition of `if`, `elseif` and `when`, the left side of `and` and
`implies`, a guard, and a loop's `until` condition. A condition is broken
down as for facts:

- `a and b` true gives `a` true and `b` true;
- `a or b` false gives `a` false and `b` false;
- `not c` gives `c` with the other value.

The whole condition is also kept, so that `a or b`, once true, matches a
precondition `a or b`.

A known condition is a Boolean whose value is known, so the range evaluator
can use it as one. In `i >= 0 and i < items.length`, the range of `i` can
prove the first part and a known condition the second.

### Matching a precondition

The callee's precondition is read in the caller's terms, as it already is
for ranges: each argument takes the place of its parameter, and for a
method call, the target takes the place of the callee's `this`. A method
requiring `has_key(k)`, called as `w.add(key)`, needs `w.has_key(key)`. The
result is compared with the known conditions, ignoring where each was
written. A few forms that mean the same are made equal first: `a < b` and
`b > a`, `not (a = b)` and `a /= b`.

Only an argument that is a constant or a name can take the place of its
parameter. An argument is evaluated once, before the precondition is. Put
in its place, `next_name()` would be called a second time, and could give a
different answer.

Nothing is inferred from what a condition means. `is_cell_name(s)` does not
tell the checker that `s.length >= 2`, though the function's body makes it
so. That is what postconditions, and the Z3 stages, are for.

### When a known condition stops holding

This is what makes known conditions safe, and it depends on what the
condition reads. There are two kinds.

A **value condition** reads only constants and locals and parameters of
type `Integer`, `Real`, `Boolean`, `Char` or `String`, through operators and
calls of *pure* functions. Values of these types never change, so a value
condition stops holding only where a variable it reads does: the six rules
in [When a fact stops holding](#when-a-fact-stops-holding) apply unchanged.
`is_cell_name(name)` is one.

A function is pure when its body, and every routine it calls, does none of
these:

- read a top-level variable or a field. A free function can read a
  top-level `let`, and the program may assign that between two calls;
- change anything (see below);
- reach outside the program, as `nex check` decides it for each routine
  (`nex.check.model/effects`): files, the network, the clock, random
  numbers, tasks, host code;
- call a function value it was given. Closures written in its own body are
  part of its body.

Purity is worked out from the program's text, by name and transitively, as
`nex check` works out effects.

A **state condition** is any other: a query of an object
(`g.has_node(source)`, `items.length > i`), a query of the current object
in its own class (`has_node(n)`), or one that reads a field or a top-level
variable. Besides the six rules, a state condition stops holding wherever
something might change, which is at:

- an assignment to a field or a top-level variable;
- a call of a routine that may change something. A routine changes nothing
  when its body, and every routine it calls, assigns no field and no
  top-level variable, and calls no command of a built-in class (`add`,
  `put`, `remove`). It may create objects, if their constructors change
  nothing but the new object. Built-in queries (`length`, `contains`,
  `get`, `is_empty`) change nothing;
- a call of a function value;
- the evaluation of the arguments of the call being checked, when it may
  change something.

This is coarse: a state condition is dropped even when what changed was
another object. It needs no reasoning about which objects may be the same,
which is left to [stage C](#stage-c-objects). Its summary of what a routine
may change is the one stage C starts from (see
[Keeping C and D possible](#keeping-c-and-d-possible)): nothing, or
anything.

**Tasks.** Another task may change an object at any time. A program that
starts tasks (`spawn`) keeps no state conditions at all. Value conditions
are not affected.

### Proofs only, at first

A known condition false where a call needs it true makes the call always
fail: `if not is_cell_name(s) then remember(sheet, s) end`. That could be a
compile error, as for ranges. At first, known conditions are used only by
`nex verify`, which never rejects a program. Whether they become errors is
decided once they have run over `examples/` and the rules for when they
stop holding have been tested in use.

How many of the 700 clauses become proved is not known yet. It depends on
how many of the calls are guarded by the very condition the callee
requires, and on how often something that may change state comes between.
The first part measures it.

## Proving routines

Checking a call asks "is this precondition met?". Proving a routine asks more:
if the precondition holds, does the body always meet the postcondition? The
work is in four stages. Stages A to C are done, and stage D is designed
(Plan, step 12).

| Stage | Covers | What it can prove |
|---|---|---|
| **A** | numbers and booleans | postconditions, loops, no overflow, no division by zero |
| **B** | strings and arrays | indexes in bounds, statements about every element |
| **C** | objects | class invariants, what a call leaves unchanged |
| **D** | help for hard proofs | termination, and facts that need induction or a witness |

### What it is for

These uses follow from what Nex already is: a language in which contracts are
written everywhere, a tool for teaching, and the language of *Tight Core, Open
Edge*. They are listed in order of how well they fit.

**1. Teaching the difference between a test and a proof.** Today a student's
contracts are checked only on the inputs the student runs, so a wrong invariant
can pass every test. `nex verify` reports a loop with no invariant and advises
adding one. When an invariant is too weak, it shows a state that the invariant
allows and that the program never reaches. The classic exercises are within
stages A and B: `quotient`, `gcd`, binary search, the largest element,
insertion sort.

Binary search makes the point best. `mid := (low + high) / 2` overflows when
`low + high` is larger than the largest `Integer`. The same bug was in the
Java library's own `binarySearch` for about nine years. A student's tests will
almost never reach it. Z3 finds it at once, with an input that fails.

**2. Proving the tight core.** The README of `examples/tight_core_open_edge`
describes "a constrained core the compiler proves correct". Today that is true
of types only. `nex verify` makes it true of behaviour as well. A core of pure
functions over values, such as `Quantity`, `Money`, `sum_of` and the order
state machine, is what stages A and B handle. The shell, with its input,
output, payments and mail, is what `nex verify` reports as not covered, and
the design keeps it thin. Nex can then say: write a pure core with contracts
and it is proved; keep effects at the edge, where they are checked at run time.

**3. Contracts already written give more.** `examples/` and `lib/` already have
803 preconditions (see [Which types to add next](#which-types-to-add-next)),
and postconditions and invariants besides. Most tools for proving programs
first ask their users to write specifications. Nex users have them already, so
`nex verify` finds problems with nothing added:

- calls that cannot be shown to meet a precondition;
- mistakes in contracts themselves: a postcondition that can overflow, as in
  `quotient`, or an invariant that no constructor can establish;
- overflow, division by zero and indexes out of bounds in code it proves.

**4. Checking code written by an AI agent.** A person writes the contract, an
agent writes the body, and `nex verify` checks one against the other. This is
better than relying on tests:

- a contract is short enough for a person to review, and generated code often
  is not;
- a failed obligation comes with an input that breaks the code, which an agent
  can act on;
- a proved routine cannot have been fitted to the tests.

Contracts are already the usual way of stating intent in Nex, so it suits this
better than most languages. Of these uses, it is the one most likely to matter
beyond teaching.

**5. Finding inputs that random testing misses.** `nex check` chooses inputs at
random, and seldom chooses values such as `(MAX, MAX - 1)`. Z3 works such
values out instead of searching for them. [Results](#results) already joins the
two: Z3 suggests an input, and the machinery of `nex check` confirms it. This
strengthens `nex check` even for people who never read a proof.

**6. Libraries proved once for every caller.** A routine in `lib/` whose
`ensure` is proved gives facts to every program that calls it (see
[Calls](#calls)). `lib/math` and `lib/text` are the natural places to start.

**7. Later: removing run-time checks.** This is a [non-goal](#non-goals) for
now, but it is the payoff for programs in production. A precondition proved at
every call needs no check at run time, so contracts would cost less where speed
matters.

**Where it will help little.** Most code in `examples/` is methods that change
fields, input and output, graphics, HTTP and concurrency. Until stage C, most
of it will be unknown. So the claim is not that Nex proves programs. It is
that Nex proves algorithms and cores, and says exactly where the proof stops.

Uses 1 and 2 should lead, since they match what Nex already says about itself,
and use 4 is the reason the work matters beyond teaching. Each has a first
example: binary search, `order_core.nex`, and an agent that runs `nex verify` on
the code it has written.

### How a proof works

```nex
function quotient(a, b: Integer): Integer
require
  not_negative: a >= 0
  positive: b > 0
do
  from
    let left := a
  invariant
    split: a = result * b + left
    enough: left >= 0
  variant
    left
  until left < b do
    result := result + 1
    left := left - b
  end
ensure
  close: result * b <= a and a - result * b < b
end

print(quotient(17, 5))
```

`nex verify` turns the routine into a list of *obligations*, statements that
must be true if the routine is right. Each is a formula, and Z3 is asked whether
any values make it false. If none can, it is proved for every input.

A loop may run any number of times, so it cannot be followed step by step. Its
`invariant` takes the place of that. The obligations are:

1. The invariant holds when the loop starts.
2. If it holds and `left < b` is false, one run of the body makes it hold again.
3. The variant is not negative, and each run of the body makes it smaller. So
   the loop ends.
4. When the loop ends, the invariant holds and `left < b` is true. From these
   two facts alone, `close` follows.

Other obligations come from the code itself: the precondition of each call, each
`assert`, each value given a refinement type, each division, and each arithmetic
operation that might overflow.

[The obligations for `quotient`](#appendix-the-obligations-for-quotient) shows
them written out as Z3 reads them.

**Contracts have obligations too.** The postcondition above might have been
written `a < (result + 1) * b`. That reads better, but `(result + 1) * b` can
overflow when `a` is close to the largest `Integer`. The contract then raises an
exception although `result` is right. `nex verify` should report it.

### Calls

A call is judged by the callee's contract, never its body:

1. Prove the callee's `require`.
2. Forget whatever the call may have changed.
3. Assume the callee's `ensure`.

Step 3 is safe even when the callee itself is not proved, because its `ensure`
is still checked at run time before the caller goes on. The report must say that
this does not hold under `--skip-contracts`.

A callee with no `ensure` tells its caller nothing. `nex verify` should say so
when a proof fails for that reason.

For a method, the contract is that of the declared class. An override is proved
against the contract it really has: any of the inherited preconditions may have
let the call in, and all of the inherited postconditions must hold.

### Loops without an invariant

`nex verify` reports every loop that has no `invariant`:

```text
  line 8   this loop has no invariant, so nothing is known about `result`
           after it. Add an invariant.
```

It does not guess one. The rest of the routine is still checked, knowing only
that the `until` condition is true after the loop and that variables the loop
does not assign are unchanged.

Only `from` loops can have an invariant today. `repeat` and `across` have no
place for one, so this advice could not be followed. Stage A lets both take an
`invariant`, written before `do`. Stage B adds a name for the elements an
`across` has visited (see [below](#the-elements-an-across-has-visited)). This is
the only new syntax that A and B need.

### Results

Each obligation has one of three results:

| Result | Meaning |
|---|---|
| Proved | true for every input |
| Failed | an input breaks it, and running the routine with that input confirmed it |
| Unknown | not proved, with the reason |

When a proof does not succeed, Z3 usually offers values that break the formula.
They may be impossible in practice, for example when an invariant is too weak.
So `nex verify` runs the routine with them and reports a failure only when it
really happens. It uses the machinery of `nex check`, and follows the same
rule: a routine that may reach outside the program is not run.

For `quotient` with its postcondition written the other way, the report might
be:

```text
$ nex verify quotient.nex
quotient.nex: 1 routine, 11 obligations
  proved   10
  failed    1

  line 18  quotient              close: result * b <= a and a < (result + 1) * b
           Arithmetic overflow in the postcondition
           quotient(9223372036854775807, 9223372036854775806)
```

No result stops a program from compiling.

### Stage A: numbers and booleans

Covers the bodies of routines that use only `Integer`, `Boolean` and `Char`
parameters and locals, with `if`, loops, `assert`, calls and recursion.

- **Integers.** Z3 works with whole numbers of any size. Each operation gets an
  obligation that its result fits in 64 bits. This is easier for the solver than
  imitating 64-bit arithmetic, and it is how overflow is found.
- **Division.** `/` and `%` round toward zero in Nex, but not in Z3's language.
  The translation must allow for this, or proofs about negative numbers will be
  wrong. The [appendix](#division) gives a translation.
- **Multiplying two variables** makes a problem that no solver can always
  decide. Some of these will be unknown.
- **`Real`** is unknown at first. Z3 can reason about floating-point numbers,
  but slowly (see [`Real`](#real), step 14).
- **`retry`** makes a routine a loop with nowhere to write an invariant. Nothing
  is known about the variables it may have changed (see rule 3 in
  [When a fact stops holding](#when-a-fact-stops-holding)).
- **Recursion.** A recursive call is judged by its contract like any other. This
  shows the result is right *if* the routine returns. That it returns is shown
  by the routine's `variant` ([Termination](#termination)).

### Stage B: strings and arrays

**Strings** never change, so a string is simply a value. Stage B covers `=`,
`length`, emptiness and `char_at`. The meaning of `length` must match Nex's own
for characters outside the basic set. (Done in step 10a, with `index_of`,
`contains`, `starts_with`, `ends_with` and `substring` too: see the Plan.)

**Arrays** add two questions. The first is indexes: `xs.get(i)` gets the
obligation that `i` is in bounds. (Done in step 10b, with `set`, `add`,
`add_at`, `remove` and what calls may change: see the Plan.) The second is
statements about every element:

```nex
function none_above(xs: Array[Integer], limit: Integer): Boolean
do
  result := xs.all(fn (x: Integer): Boolean => x <= limit)
end

function largest(xs: Array[Integer]): Integer
require
  some: xs.length > 0
do
  result := xs.get(0)
  from
    let i := 1
  invariant
    in_range: 1 <= i and i <= xs.length
    so_far: none_above(xs.slice(0, i), result)
  variant
    xs.length - i
  until i = xs.length do
    if xs.get(i) > result then result := xs.get(i) end
    i := i + 1
  end
ensure
  at_least_all: none_above(xs, result)
end

print(largest([3, 9, 4]))
```

To use `at_least_all`, the verifier must understand `all` and `any` with an `fn`,
and must look inside `none_above`. This is the one exception to judging calls by
their contract, and it needs a *pure* function: one that changes nothing, reaches
nothing outside the program and is not recursive. Nex can work out which
functions are pure. A contract that calls one that is not gets a report, since
checking it could change the program's behaviour. (Done in step 10c: see
the Plan. A function that calls itself is followed one level down, the
call inside judged by its contract, so recursion needs no exception.)

#### The elements an `across` has visited

An `across` invariant often needs to mention the elements handled so far.
`after` gives them a name:

```text
result := xs.get(0)
across xs as x after seen
invariant
  so_far: none_above(seen, result)
do
  if x > result then result := x end
end
```

`seen` holds every item the cursor has produced and the body has finished with,
in order. It starts empty, and gains `x` at the end of each run of the body. Its
type is `Array[T]`, where `T` is the type `across` already gives `x`.

It is defined by the cursor's items and not by the collection, so it works with
everything `across` does: arrays, strings, sets, maps, a `Cursor`, and any class
with a `cursor` of its own. For a map, the items are its entries.

What can be *proved* depends on what is known about the cursor:

| Looping over | Known when the loop ends | Known to end |
|---|---|---|
| `Array`, `String` | `seen` is exactly its elements, in order | yes |
| `Set`, `Map` | `seen` is exactly its elements, in an unknown order | yes |
| any other cursor | only what the invariant says | no |

The first two rows need a body that does not change the collection. (Step
10.4 does the first, and step 11.5 the second for a `Set`; a `Map`'s
entries are not followed yet.)
In the last
row the invariant is still proved, and still useful: if it says `total >= 0`,
that is known after the loop. But nothing connects `seen` to the object looped
over, because that is for its class to say. A way to say it belongs to stage C.
Until then `nex verify` reports that it did not prove the loop ends.

- `after seen` is optional. An invariant such as `total >= 0` does not need it.
- `seen` can be used only in the invariant. It is then not built at all under
  `--skip-contracts`.
- Otherwise it is built as the loop runs, and keeps every item. A loop over a
  very long or endless cursor should leave it out.
- `after` is a keyword only in this position. It is a common name in existing
  programs.

`repeat` gets no such name. A loop whose invariant needs the count can keep its
own counter, or be written with `from`.

#### What a call may change

**Arrays can be changed by a call.** Two names may also refer to the same array.
Stage B needs a simple answer to "what did that call change?":

- Work out, for each routine, whether it may change an array. A routine does if
  it calls something like `add` or `put`, or calls a routine that does.
- After a call that may, forget the contents and length of every array.
- After assigning into one array, forget every other array of the same type that
  might be the same one. An array made in this routine and not yet passed on or
  stored cannot be.

This is cautious. It will leave some true statements unknown, which stage C
improves.

### Stage C: objects

Most Nex code is methods that change fields ([what is still unknown after
stage B](#what-is-still-unknown-after-stage-b) counts how much). Judging a
call by its contract is then not enough, because a contract says what changed
and not what stayed the same. After `a.deposit(10)`, the verifier cannot tell
that `b.balance` or `a.owner` is unchanged.

#### One rule for what is proved and what is assumed

Nex already checks contracts at run time, at fixed points: a `require` when a
call starts, an `ensure` when it ends, and a class invariant when an object is
made and when a *qualified* call (`a.m`, `this.m`) starts and ends. Stage C
keeps to one rule:

- **Every run-time check is an obligation**, where it happens.
- **What a check guarantees is assumed** on the paths that go on after it,
  since a run where it failed has stopped.

Nothing else is assumed, with one exception: the invariants of objects passed
in as parameters (see [Class invariants](#class-invariants)). So "proved"
keeps its meaning, the check can never fail, but for that one assumption,
which the report names. Stages A and B follow the same rule for `require`
and `ensure`.

#### Objects in Z3

As arrays are in stage B, and as the [appendix](#objects) sketches:

- **An object is a reference**, an `Int` as an array is. `nil` is `0`, which no
  object is. A new object is a reference that no object known so far has.
- **Each field is a map from reference to value**, one for each field of each
  class: `#field:Account.balance`. Assigning `a.balance` stores at `a`. A field
  of a type nex verify does not follow, such as `Real`, is not kept: reading it
  gives a value nothing is known of.
- **Each object has a class**, a number for each class of the program. A
  reference of type `Account` is of `Account` or of one of its heirs. A program
  is checked with every file it interns, so all of its classes are known, and
  `if x is B`, `convert` and `?x as y` give facts.
- **What exists is a set** of references, so that a call can be said to change
  no object that existed before it, but for those it names.
- **A field read** of a reference that may be `nil` cannot happen: the type
  checker requires a `?T` to be narrowed first. So an attached reference is
  assumed not to be `nil`, and a `?T` may be.

`==` and `!=` compare references. `=` and `/=` call `equals`, which a class may
redefine, so they are judged as calls. Write `require other != this`, not
`other /= this`, to rule out two names for one object.

#### Reading objects

A query is a routine that returns a value. A call of one is judged by its
contract, unless it is *pure* (it changes nothing and reaches nothing outside
the program) and no class of the program overrides it, in which case it is
followed into its body with `this` the object, as step 10.3 follows pure
functions. An override may compute something else, so a query that has one
is judged by its contract, which every override keeps. Contracts and invariants call
queries all the time, so this matters early. A class constant whose value is
a constant expression is that value.

#### What a routine may change

Every routine gets a summary of what it may change, worked out from its body:

- **`this.f`, `p.f`, or `C.f` of any object.** Only code of the class that
  declares a field may assign it, but on any object of that class:
  `other.balance := 0` is allowed in `Account`. An assignment through `this`
  or a parameter that is not reassigned is summarised as such; any other is
  `C.f` of any object.
- **The arrays and other collections**, as stage B already does: any of a kind.
- **Anything**, for a call nex verify cannot follow.

A call adds its callee's summary, with `this` and the parameters replaced by
the call's receiver and arguments. A routine that calls itself, directly or
not, is summarised by iterating until nothing changes. Objects the callee made
are new, so changing them changes nothing the caller knew.

A call bound at run time may run any override, so it is given the union of the
summaries of every override in the program, which is known. So no clause is
needed for this: see [Is `modifies` needed?](#is-modifies-needed).

After a call, each field map is kept except where the summary says: at the
receiver for `this.f`, at the argument for `p.f`, and everywhere for `C.f`.
Then the callee's `ensure` is assumed. With `old`, a postcondition reads the
field maps as they were when the routine started.

#### Two names for one object

In `a.move_to(b, 10)`, `a` and `b` may be the same account, so a contract such
as `balance = old balance - amount` may be false. Nothing special is needed:
`a` and `b` are two `Int`s that Z3 may make equal, and a run with them equal
confirms the failure. A `require other != this` rules it out.

#### Class invariants

By the rule above:

- **A routine assumes the invariant of `this` when it starts** only if every
  call of it in the program is qualified, for only then does Nex check it. A
  call through a parent's type counts as a call of each override it may run.
  A helper called unqualified, as `log` is in [Design by
  Contract](../md/SYNTAX.md#design-by-contract), may run while the invariant
  is broken, and assumes nothing. An override reached from a parent's
  constructor is such a call.
- **The invariant of `this` is an obligation when a routine ends**, if some
  call of it is qualified, and when a constructor ends.
- **The invariant** is the class's own and every ancestor's, as Nex checks it.
- **At a qualified call `a.m(...)`**, the invariant of `a` is an obligation
  before the call, as its precondition is, and assumed after it, with its
  postcondition.
- **Nothing is checked when code changes another object's field**, as in
  `other.balance := 0`, and so nothing is obliged there. Nex checks `other`'s
  invariant at its next qualified call, and so does nex verify.
- **No call checks an invariant while one is being checked.** A clause may
  call a query, `this.ok`, and whatever that calls, at any depth, runs with
  no check on entry. So a routine an invariant's clause may reach assumes
  nothing of `this`, as a helper does.
- **An object may be of a class below the one it is declared as**, whose
  invariant Nex checks. So what is assumed of an object is its declared
  class's invariant, which every class below it has too; what is an
  obligation is the invariant of each class below that may run the
  routine: the class's own, and each below that does not declare a
  routine of that name itself. For a constructor, each class that `create`
  may make with it.

The obligation at a qualified call is proved where the object's state is known
since a check that held: it was made here, its last qualified call returned,
or it was passed in, and nothing has changed it since.

**The invariants of objects passed in are assumed.** When a routine starts,
the invariant of each object parameter is assumed, as most verifiers do. Nex
does not check it there, so this is the one assumption that no run-time check
guarantees. It is false only when the object was changed without one of its
own routines ending: by its class's code assigning its fields directly
(`other.balance := 0`), through an array or another object it shares with
its fields, or because a routine of it is running and handed it out with its
invariant broken. Nex catches each of these at the object's next qualified
call, and so does nex verify, where the change is in the code it proves. So:

- **It is assumed for parameters only**, not for an object read from a field
  or returned by a call.
- **A parameter may be `this`.** A routine that does not assume the invariant
  of `this` (a helper) assumes a parameter's only where it is not `this`.
- **It holds at entry only.** Once the routine may have changed the object,
  its invariant must be shown again, as for any other object.
- **The report says so.** A routine whose proof could use it is noted, once:
  "assumes the invariants of `a` and `b`, as passed in".

A callback is covered by the same rules. If a routine hands `this` to another
object while its invariant is broken, and that object calls back, the
callback's entry check is an obligation that fails.

#### What stage C leaves out

- **`Real` fields and values**, which need a design of their own ([`Real`](#real)).
- **Fields of a generic type**, such as `value: T` in `Box[T]`, at first.
  They can be followed later with one map for each type a program uses.
- **Functions held in fields**, whose bodies are not known: calling one may
  change anything.
- **A program that starts tasks** keeps no fact about objects, as with arrays.

Generic fields and function values are designed in [Generics and function
values](#generics-and-function-values).

#### Is `modifies` needed?

Not to be sound. Every summary is worked out from bodies, and every override
in the program is known. A `modifies` clause would state a summary by hand,
which helps a reader and a deferred routine whose overrides are not written
yet, but it is a new clause, checked against the body and kept by every
override. It is left out until a program shows that the worked-out summary is
not enough. If added, it would be a keyword only where the clause can appear
(see [Keeping C and D possible](#keeping-c-and-d-possible)).

Decided after stage C: not needed for now. Parts 3 to 5 worked out every
summary from bodies, a deferred routine's from its implementations, and no
proof in `examples/` or `lib/` was lost for want of one. A summary that is
too coarse shows in the report as an obligation that depends on "a call that
may change" what it reads; if such reports become common for code whose
author knows the call changes less, that is the case for `modifies`.

### Stage D: help for hard proofs

Stages A to C prove what Z3 finds by itself. Some true contracts it cannot
prove: anything that needs induction, such as a closed form for a recursive
sum, and many statements about every element that need a witness or a
chain of steps. Stage D gives the programmer ways to supply what is missing,
in five parts:

1. **Termination**: a `variant` for a recursive routine, as loops have.
2. **Quantifiers**: "for every" and "for some" over an interval of integers
   or a collection, in any expression.
3. **Functions as definitions**: a recursive function whose body Z3 can
   unfold as far as a proof needs, not one level.
4. **Lemmas**: routines that state a fact and prove it, which other proofs
   call to use it.
5. **Ghost code**: variables and statements that exist only for proofs and
   are never run.

Termination comes first because the others depend on it: a definition or a
lemma that may not end can be used to prove anything.

#### Every contract can still be run

Nex checks contracts when the program runs, and `nex verify` never decides
whether a program compiles. Stage D keeps both. The hardest choice in it is
what a quantifier means when the program runs: `for every Integer i` cannot be
checked by running it.

So a quantifier in Nex always ranges over something finite: an interval of
integers or a collection, which the program can go through. An unbounded
"for every" is a lemma's parameter: a lemma `sum_formula(n: Integer)` states
its `ensure` for every `n` that meets its `require`, and a proof uses it at
the values it needs by calling it. Nothing in a contract is left unchecked
at run time because only a proof could decide it.

Dafny allows unbounded quantifiers anywhere, because nothing in Dafny is
checked at run time. The cost of Nex's rule is that some facts take a lemma
where Dafny would write a `forall`. The gain is that every contract a
program states is still one its runs check, and that lemmas and ghost code,
which are never run, can still be run as tests (see [Lemmas](#lemmas)).

Proofs so far are of *partial* correctness: if a routine returns, its
postcondition holds. A loop with a `variant` is proved to end. Stage D adds
the same for recursion, and requires it where a proof would otherwise rest
on something that never ends.

#### Termination

A routine that calls itself, directly or through others, may have a
`variant`, after its `require`:

```nex
function sum_to(n: Integer): Integer
  require
    in_range: 0 <= n and n <= 1000000
  variant
    n
  do
    if n = 0 then
      result := 0
    else
      result := n + sum_to(n - 1)
    end
  ensure
    bounded: 0 <= result and result <= n * 1000000
  end
```

Its `ensure` bounds what it returns, so that `n + sum_to(n - 1)` is proved
not to overflow, which [Functions as
definitions](#functions-as-definitions) needs.

The routines that call each other in a cycle are found by name, with every
override of a method, as summaries are. If one routine in a cycle has a
variant, each must, and at every call from one of them to another, the
callee's variant, with the call's arguments, must be at least 0 and less
than the caller's when the caller started.

- **When the program runs**, both are checked at each such call, as a loop's
  variant is checked on each pass. A variant that does not decrease, or is
  negative, raises `Variant_Violation`, as a loop's does.
  `--skip-contracts` skips it.
- **In `nex verify`**, each call in a cycle is an obligation: under the path
  to it, `0 <= V(args) < V0`. It is reported as "the recursion ends".
- **Where it is required**: a function used as a definition, a lemma, and a
  ghost loop or recursion, for the reasons given with each. Elsewhere it is
  optional; a recursive routine without one is proved only partly, as a loop
  without a variant is.

A variant is one `Integer`. Lexicographic variants (`variant a, b`), which
Ackermann's function needs, are left until an example needs them.

#### Quantifiers

An `across` expression says that a condition holds for every element, or for
some element, of what an `across` statement can go through:

```nex
function is_sorted(xs: Array[Integer]): Boolean
  do
    result := across 1 |..| xs.length - 1 as i all xs.get(i - 1) <= xs.get(i) end
  end

function holds(xs: Array[Integer], x: Integer): Boolean
  do
    result := across xs as y some y = x end
  end
```

- `lo |..| hi` is the integers from `lo` to `hi`, both included, and none when
  `hi < lo`. It can follow `across`, in a statement or an expression, and
  nowhere else: it is not a value of its own, so there is no new type. Eiffel
  writes intervals the same way.
- `all` and `some` are words only in that position, after `across ... as x`,
  so programs that use them as names still compile. `xs.all(fn ...)` stays,
  and means the same as `across xs as x all ... end`.
- **When the program runs**, the elements are gone through in order, and the
  first that decides the answer stops it, as `and` and `or` stop.
- **In `nex verify`**, it becomes `forall` or `exists` over the positions of
  the collection, or over the interval, as `all` and `any` do
  ([Stage B](#stage-b-strings-and-arrays), step 10.3). Anything in the
  condition that can raise is an obligation for every element.
- Quantifiers nest. When Z3 cannot use one, which happens, an `assert` that
  names the element it needs, or a lemma, gives it the step.

#### Functions as definitions

Today a call of a pure function is followed into its body, four calls deep,
and a function that calls itself one level down. So `sum_to(k)` is known for
`k` a constant, but not for a `k` that may be anything: proving
`2 * sum_to(n) = n * (n + 1)` needs `sum_to` at every smaller `n`.

A free function is *used as a definition* when:

1. it is **pure**, as [Known conditions](#known-conditions) define it;
2. its body has **no loop**: `let`, assignment, `if`, `when` and calls, so
   that what it returns is one term;
3. its recursion, if any, has a **variant that is proved**;
4. **every obligation in it is proved**, under its `require`.

Then Z3 is given its definition, with the routines it calls in a cycle, as
`define-funs-rec`, guarded by its precondition:

```smt2
(define-fun-rec sum_to ((n Int)) Int
  (ite (and (<= 0 n) (<= n 1000000))
       (ite (= n 0) 0 (+ n (sum_to (- n 1))))
       (sum_to_outside n)))
```

and each use, a call as today, with its precondition an obligation where it
runs, is the term `(sum_to k)`, which Z3 unfolds as far as a proof needs.

Each condition stops a way of proving something false:

- **Without termination**, a definition can say `f(x) = f(x) + 1`, and then
  every obligation in the file is proved. The guard makes the recursion run
  only where the variant is proved to decrease.
- **Without its obligations proved**, the definition computes with
  mathematical integers where the program would raise: a contract proved
  with it could still fail when the program runs. Proved, the two agree on
  every input that meets its `require`.
- **With a loop**, the body's result is known only through the loop's
  invariant, so it is not a term. Such a function is still used by its
  contract, and followed four calls deep, as now.

A function's own proof never uses its own definition, or those of its
cycle: a recursive call is judged by its contract, as now. That is
induction, and it is sound because the recursion is proved to end.

At first, definitions are of functions whose parameters and result are
values: `Integer`, `Boolean`, `Char` and `String`. Functions that read
arrays come next: the definition takes the heaps it reads as more
arguments, and each use passes the heap at that point, so that a definition
read before an array changes is not used after. (Both are done: see Plan,
step 12.3.)

`nex verify` says, for each function used in a proof, whether it was used as
a definition, and if not, which condition it does not meet.

#### Lemmas

A lemma states a fact and proves it. Its parameters stand for every value
that meets its `require`:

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
  ensure
    same: result = sum_to(n)
  end
```

Z3 cannot prove `triangle` alone: it needs `sum_to` at every `n`. The call
`sum_formula(n)` gives it the closed form at the `n` it needs, and the lemma
proves the closed form by induction: its body calls itself at `n - 1`, whose
`ensure` is assumed, and the definition of `sum_to` does the rest.

- **Syntax.** `lemma` begins a top-level declaration, as `function` does, and
  takes no result. It is a word only there, before a name and `(`. Its body
  is ghost code.
- **A call** is a statement, in a routine, a loop or another lemma. In a
  proof, its `require` is an obligation and its `ensure` is assumed after it.
- **A lemma is proved** as a routine is, and must also end and raise nothing:
  its recursion needs a variant, and every obligation in its body must be
  proved. The calls of it are removed when the program runs, so a lemma that
  never ended, or raised, would never be caught: the proofs that call it
  would rest on a fact no run checks.
- **A lemma that is not proved** can still be called. The routines whose
  proofs call it are reported as "proved, assuming `sum_formula`, which is
  not proved", as decision 13's assumption is named.
- **When the program runs**, calls of lemmas are removed, by both backends.
- **`nex check` runs lemmas as tests**: it calls each one with inputs that
  meet its `require` and checks its `ensure`, which finds a false lemma before
  any time is spent proving it. That works because quantifiers range over
  finite things, so a lemma's body and contracts can be run.

Lemmas about an object's state, in a class, are left until an example needs
them.

#### Ghost code

A ghost variable exists only for proofs. It records something the program
does not need, such as where an element was found, so that an invariant can
say it:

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

Without `found_at`, the invariant would need a `some`, which Z3 finds harder
to keep than an equation.

- **Ghost statements** are a `let ghost`, an assignment to a ghost variable,
  and a call of a lemma. An `if` or a loop whose body has only ghost
  statements is ghost too.
- **The type checker keeps ghost values out of the program:**
  - a variable that is not ghost cannot be given a value that reads a ghost
    variable;
  - a statement that is not ghost cannot be under a condition that reads one;
  - ghost code changes nothing the program has: it calls only pure
    functions, queries and lemmas, and assigns no field, array, map or set.
- **Ghost loops and recursion must end, and ghost code must raise nothing,**
  for the reason lemmas must: they are removed when the program runs.
- **When the program runs**, ghost statements are removed, by both backends,
  so a program with ghost code runs exactly as it would without it.

`ghost` is a word only between `let` and a name. Ghost fields and
parameters are left until an example needs them.

#### What stage D leaves out

- `calc` blocks: a chain of `assert`s does the same.
- Definitions hidden from Z3 until asked for (Dafny's `opaque` and
  `reveal`), which large proofs use to keep Z3 fast.
- Unbounded quantifiers, quantifiers over every object of a class, lemmas in
  classes, and ghost fields and parameters.
- Lexicographic variants.

Each is added when an example needs it.

### Generics and function values

These are the parts of the language stage C leaves out, besides `Real`. They
change no syntax.

#### Generic routines and classes

A generic routine or class is proved once, for every type its parameters may
be. A type parameter `T` is a sort of its own in Z3, with nothing known of its
values.

- **`=` on `T` has no properties at all,** not even that `x = x`: for `Real`,
  `0.0 / 0.0` is not equal to itself, and `T` may be `Real`. So a postcondition
  `value = v` after `value := v` is not proved, rightly. Nor is `value == v`:
  on numbers `==` compares values too, so it is false for a `NaN` as well.
  Contracts that do not compare `T`s are proved.
- **A constraint** `T -> Comparable` lets `<` and the other orderings be
  used on `T`, and nothing is known of what they give: not even that `x < y`
  twice gives the same, since a class's `compare` is the program's own code.
  (A field that a `compare` may change is not followed at all, so a `<` that
  runs one changes nothing a proof knows.)
- **Fields of a generic class** are kept per instance: each object is a
  `Box[Integer]` or a `Box[String]`, never both, so `Box[Integer].value` is a
  map of its own, from references to `Integer`s. The class's own methods are
  proved with the map for `Box[T]`; callers use their contracts with `T`
  replaced, and read fields through the map of their instance.

In the measurement after step 11.2, 88 routines were left out because of a
generic class. Generic code takes `Array[T]` often, as `numel` and `reshape`
in `examples/apl.nex` do, so arrays, maps and sets whose elements are of a
type parameter's sort are part of it.

#### Function values

Today a call of a function value may change anything, and what it returns is
not known.

- **What a call may change** is the union of what every `fn` literal and
  routine in the program that fits the function's type may change. A
  program is checked whole, so every one is known, as every override is,
  and the union is sound.
- **What it returns** is known when the value is: a local given a `fn`
  literal once, and never assigned again, is followed into the literal's
  body, with the literal's `require` an obligation at the call. Otherwise
  nothing is known of it.
- **A parameter or result of a function type is followed,** as a value of a
  sort of its own of which nothing is known but what the two points above
  give. Without this, a routine that takes a function is left out whole,
  and that is where almost every call of a function value is (see the
  measurement below).
- **Contracts on function types**, such as a parameter that must be given a
  function returning at least its argument, would need new syntax. They are
  left until a measurement shows how many proofs they would help.

#### What step 13 can bring in

Measured after step 12, over `examples/` and `lib/`: of 3,790 routines, 944
are left out, by what stops them:

| What stops them | Routines |
|---|---|
| `Real` alone | 292 |
| `Real` with something else | 49 |
| Other types, such as arrays of objects and `?` values | 267 |
| Generics alone: a type parameter, an `Array[T]`, or a generic class's instance | 63 |
| Function values alone: a function-typed parameter or result | 20 |
| Generics and function values together (`each`, `reduce`, `zip` and the like) | 78 |
| Generics with another type | 25 |
| A constructor whose parameters are not followed | 122 |
| A `rescue` | 23 |

So step 13 can bring in up to about 160 routines, and `Real` (step 14) about
340. Among the routines already proved, only one calls a function value (12
calls), and 6 unknown obligations depend on such a call: function values
matter almost only through parameters, which is why 13.2 follows them. 134
routines in generic classes are proved already, their own parameters being
followed, but not their fields of type `T`; 13.1 helps those too.

### `Real`

`Real` is the largest gap left in the examples: 276 routines take one, and 72
clauses of preconditions compare one with a constant (see [What is still
unknown after stage B](#what-is-still-unknown-after-stage-b)). Proving
anything about it starts with what a `Real` is.

#### What a `Real` is

A `Real` is an IEEE 754 double, on both backends:

- **No operation raises.** `1.0 / 0.0` is `Infinity`, `0.0 / 0.0` is `NaN`,
  and `1.0e308 * 10.0` is `Infinity`. `(-1.0).sqrt` is `NaN`.
- **Each operation rounds.** `(0.1 + 0.2) - 0.2 = 0.1` is `false`, and
  `(9007199254740993).to_real` is `9007199254740992.0`.
- **`=` is not equality.** `0.0 / 0.0 = 0.0 / 0.0` is `false`, and
  `-0.0 = 0.0` is `true`, though `1.0 / -0.0` is `-Infinity`.
- **Converting to an `Integer` raises.** `round`, `floor`, `ceiling` and
  `truncate` raise on `NaN`, on the infinities, and on a value outside the
  `Integer` range: `(1.0e20).round` raises "1.0E20 has no Integer value".
  `round` rounds half up: `(2.5).round` is 3, and `(-2.5).round` is -2.
- **`min`, `max` and `abs`** are not Java's. `x.min(y)` is `x` when `x` is
  `NaN`, else `x` when `x < y`, else `y`: so it is `NaN` when either is,
  but `0.0.min(-0.0)` is `-0.0` and `(-0.0).min(0.0)` is `0.0`. `max` is
  the same with `>`. `abs` gives `-0.0` for `-0.0`, and `NaN` for `NaN`.

So a `Real` cannot be treated as a real number. If it were, `nex verify`
would prove `(a + b) - b = a`, and `x = x`, both false for doubles. Every
proof would then be in doubt.

#### `Real` in Z3

A `Real` becomes Z3's 64-bit floating point, `(_ FloatingPoint 11 53)`,
whose operations are IEEE 754's, rounding to nearest, ties to even, as
Java's do:

- `+ - * /` are `fp.add`, `fp.sub`, `fp.mul` and `fp.div`; negation is
  `fp.neg`; `sqrt` is `fp.sqrt`, which Java's `Math.sqrt` matches, both
  being correctly rounded. An `Integer` with a `Real` is that `Integer`'s
  double.
- `<`, `<=`, `>`, `>=` are `fp.lt` and the others, false when either side
  is `NaN`, as in Nex. `=` is `fp.eq`, not Z3's `=`, which would make
  `NaN` equal to itself and `-0.0` different from `0.0`; `/=` is its
  negation.
- `min`, `max` and `abs` are written out as the runtime computes them,
  not as `fp.min`, `fp.max` and `fp.abs`, which differ on `-0.0` and
  `NaN`.
- `round`, `floor`, `ceiling` and `truncate` are `fp.to_sbv` with the mode
  each needs, and for `round` one more when what is left after the floor
  is a half or more. Each is an obligation where it is: the value is at
  least -2^63 and less than 2^63, which rules out `NaN` and the
  infinities. For `round` the runtime checks the value itself, and for the
  others what they round it to, but the doubles near 2^63 being 1024
  apart, that holds just when it holds of the value. These are the only
  obligations `Real` adds, since no other operation raises. Said through
  Z3's reals (`fp.to_real`), the same obligations were beyond it; in
  floating point it decides them at once.
- `to_real` of an `Integer` is `to_fp` of it, rounded as Java rounds it.
- A literal is the double Nex reads from it, given to Z3 exactly.
- `sin`, `cos`, `exp`, `log`, `power`, `cbrt` and the other functions Z3's
  floating point lacks give a value nothing is known of but that it is a
  double; so does `to_string`.

Each translation of a feature is checked against running it, value by
value: the special values (`NaN`, both infinities, both zeros, the least
and greatest doubles, the subnormals) and random doubles.

A query about `Real`s is asked with a tactic of Z3's that turns floating
point into bit-vectors, and those into propositions, before its usual
solver starts. Left to that solver, which turns floating point into
circuits only as it needs them, proving that a field grows when a
positive amount is added to it took four times the work limit; with the
tactic, a tenth of it.

Fields, arrays and the values of maps follow as they do for other kinds.
Two arrays of `Real` are equal when their elements are, by `=`, so `NaN`
in one makes them unequal. A `Map` with `Real` keys, and a `Set` of
`Real`, are not followed: the backends do not agree on which keys are the
same (see [Bugs found while writing this](#bugs-found-while-writing-this)).

#### Ranges first

Z3 reasons about floating point by turning it into circuits, which is slow,
above all for `*` and `/` of two variables. So a cheaper prover comes first,
as ranges came before Z3 for integers: a `Real`'s range is an interval,
with whether it may be `NaN`, its ends being doubles, the infinities
among them. No outward rounding is needed: rounding never reverses an
order, so an operation's extremes are those of the doubles at the ends,
computed in doubles. That is sound, if less precise than Z3.

Ranges decide comparisons with constants, such as `metres > 0.0`, which is
most of what preconditions on `Real`s say. They serve the compile-time
check, the facts the type checker keeps, and `nex verify` for calls, as
integer ranges do. What they cannot decide goes to Z3, with a work limit of
its own, as strings have. What Z3 gives up on stays unknown.

#### Running what Z3 finds

A value Z3 finds is written in the call `nex verify` runs as the double it
is: a decimal with 17 significant digits, which Nex reads back exactly;
`0.0 / 0.0` for `NaN`; `1.0 / 0.0` and `-1.0 / 0.0` for the infinities; and
`0.0 * -1.0` for `-0.0`.

### Keeping C and D possible

These choices cost little now and avoid rewriting A and B later:

1. **Obligations are separate from provers.** One part turns a routine into
   obligations, and another tries to prove them. Ranges are the first prover and
   Z3 the second. New stages add obligations, not a new design.
2. **Every routine has a summary of what it may change.** In stage A it is empty
   or "anything". Stage B adds arrays, and stage C adds fields, worked out from
   bodies (see [What a routine may change](#what-a-routine-may-change)). A
   `modifies` clause would state the same summary by hand.
3. **The state includes objects from the start.** Obligations describe variables
   and, separately, the contents of objects, even while stage A says nothing
   about the second.
4. **New words are not reserved.** `modifies` and any words for stage D should
   be keywords only where the clause can appear, so that existing programs that
   use them as names still compile. Stage D's words are `lemma`, before a
   name and `(` at the top level; `ghost`, between `let` and a name; and `all` and
   `some`, after `across ... as x`. Its one new symbol is `|..|`.

### What is not covered

`with "java"` blocks, `spawn`, channels, and functions held in variables whose
body is not known. A routine that uses them is reported as unknown. Its contract
can still be used by its callers, for the reason given under [Calls](#calls).

### Z3

Only `nex verify` uses Z3. Compiling and running programs never does. Nex runs
it as a separate program and sends it text in SMT-LIB, the standard language for
solvers, so another solver could be used instead.

Z3 understands strings and arrays directly, and objects can be described in
terms of what it does understand. See
[Other types in Z3](#appendix-other-types-in-z3).

- **Nex installs Z3.** Users need not know about it. See
  [Installing Z3](#installing-z3).
- **Results must be repeatable.** Different versions can prove different things.
  Because Nex installs one version of Z3, every user gets the same answers, and
  moving to a new version is a change to Nex that its tests check. Nex also
  fixes the random seed. The limit on each proof should be Z3's count of its own
  work rather than time, so that a slow machine gives the same answer as a fast
  one.

#### Installing Z3

Z3 is under the MIT license, so Nex may give it out with its own files,
together with that license. Z3's releases have programs built for Linux, macOS
and Windows, on x64 and arm64.

- **The installer gets it.** `install.sh` and `install.ps1` run the installed
  `nex verify --install-z3`, which downloads one chosen release of Z3 for the
  user's system into the user's Nex folder (`~/.nex/z3`) and checks it
  against a checksum written into Nex. So the checksums are in one place,
  not one copy in each installer. `--no-z3` (`-NoZ3`) skips it.
- **Otherwise `nex verify` gets it, the first time it runs.** It downloads the
  same release, checks it against a checksum built into Nex, and keeps it in
  the user's Nex folder. People who never run `nex verify` do not download it.
- **A checksum never comes from where Z3 is downloaded.** If it did, whoever
  changed the download could change the checksum too.
- **Nex looks for Z3 in this order:** a path the user gives, in `NEX_Z3`; the
  copy Nex installed; `z3` on the `PATH`. A version other than Nex's own gets a
  warning that its answers may differ.
- **Some systems have no built Z3**, such as Linux with musl (Alpine), or with
  an older glibc than Z3 was built for. There, `nex verify` says how to install
  Z3 on that system, and goes on with ranges only.

Nex does not load Z3 into its own process, though Maven packages exist that
would allow it, such as `tools.aqua:z3-turnkey`. Those would make every Nex
download larger, and would lose what a separate program gives: a crash in Z3
cannot stop Nex, a proof that runs too long can be stopped by ending the
process, and another solver can be used by naming another program.

### What is still unknown after stage B

After step 10, `nex verify` was run over the 297 files of `examples/` and
`lib/`, and each routine left out, each obligation not proved and each
call not proved was sorted by what stopped it. The counts are of this
repository's code, which is not a sample of everyone's, and an obligation
is counted under the first unknown value its proof depends on.

**Routines.** Of 3,247 routines (1,748 functions, 1,499 methods), 1,791 are
ones `nex verify` tries; 754 of them have something to prove, and 215 are
proved in full. The other 1,456 are left out, almost all for a type they
take or return:

| Left out for | Routines |
|---|---|
| A class of the program's own, or an array of them | 938 |
| `Real`, an array or a map of them | 276 |
| A detachable `?String` or `?Integer` | 91 |
| A generic type `T` | 57 |
| A `Map` of other types | 29 |
| `Any` | 25 |
| A `rescue` | 23 |
| `Function`, `Byte`, `Channel`, `Task`, `Regex` | 17 |

**Obligations.** In the routines tried, 829 obligations are unknown:

| The proof depends on | Obligations |
|---|---|
| A feature of an object, a field, or a `create` | 470 (57%) |
| A loop with no invariant (183), or one that says too little (11) | 194 |
| A call of a free function not followed | 96 |
| A call's result, beyond what its `ensure` says | 28 |
| Nothing unknown: Z3's values break it, a run with them does not | 18 |
| A statement not followed, 11 of them a block with a `rescue` | 17 |
| Another expression not followed | 6 |

Of the 390 feature calls in the first row, 162 are of locals of a type not
followed, 128 of fields and other objects, 111 of a call's result and 31 of
another expression. About 100 are of an `Integer` or a `String` and only not
translated yet: `to_string` (about 57), `to_integer` (26), `abs` (12),
`max` (11) and `trim`.

**Calls.** 1,015 calls with preconditions are unknown, against 574 proved and
7 failed. By clause:

- **543: nothing at the call shows the condition.** A sample has three
  kinds: the state of an object (`Tcp_Socket.send_line` needs `writer /=
  nil`, `EC_Task.assign` a `status`), what an earlier call's `ensure`
  would give, and a query of a `Map` (`points.contains_key(id)`).
- **464: a part of the condition is not understood.** 170 are fields,
  constants or values of types not followed, 86 a `.length` of one, 76 a
  call of a free function, and 81 a query of a `Map` or a `Set`,
  `contains_key` (58) and `contains` (23).
- **175: the arguments are known too loosely**, and Z3 cannot prove it
  either.
- **51: a state condition was forgotten**, something having changed it in
  between.

What this says for what comes next:

1. **[Stage C](#stage-c-objects), objects, is most of what is left.** 938
   routines are left out only for an object, 470 unknown obligations depend
   on a feature of one or a field, and many unknown calls wait on an
   object's state, which class invariants would give.
2. **Three smaller steps could come first**, each like a part of stage B:
   - `to_string`, `to_integer`, `abs`, `max`, `min` and `trim` of
     `Integer` and `String`, for about 100 unknown obligations;
   - detachable `?String` and `?Integer`, for 91 routines;
   - `Map` and `Set`, for about 30 routines and 81 call clauses, and the
     row of [the elements an `across` has visited](#the-elements-an-across-has-visited)
     that step 10 left.
3. **`Real` is large but costly.** 276 routines take one, but to be sound
   Z3 must reason about floating point, which is slow. It needs a design
   of its own: see [`Real`](#real) and Plan, step 14.
4. **Loops without an invariant** are for the programs to fix: `nex verify`
   notes each.

## Which types to add next

This is about the ranges that the compiler uses. The order should follow the
preconditions people write. These are the 803
conditions in every `require` in `examples/` and `lib/` (297 files), after
splitting `and`, `or`, `implies` and `not`:

| Kind of condition | Example | All | Functions and constructors only |
|---|---|---|---|
| Parameter and an `Integer`, `Boolean` or `Char` constant | `n > 0` | 226 (28%) | 97 (29%) |
| Other feature or function call | `roles.contains("user")` | 151 (19%) | 67 (20%) |
| Comparison with a `String` constant | `title /= ""` | 131 (16%) | 38 (11%) |
| Length, count or emptiness | `docs.length >= 1` | 121 (15%) | 79 (23%) |
| Comparison with a `Real` constant | `metres > 0.0` | 72 (9%) | 28 (8%) |
| Other comparison, often with a field | `day >= lent_on` | 69 (9%) | 17 (5%) |
| Two parameters | `low <= high` | 19 (2%) | 11 (3%) |
| Nil check | `handler /= nil` | 14 (2%) | 2 (1%) |

The conditions were sorted by a script that looks at their text and shape, so
the counts are approximate. The repository's own code is also not a sample of
everyone's.

Two things stand out:

- **Strings come next**, after [known conditions](#known-conditions), which
  cover many of the feature and function calls. Comparisons with a `String`
  constant are the largest group a simple extension could cover. Lengths follow closely, though that row
  counts arrays and other collections as well as strings.
- **Few conditions compare two variables.** Ranges cannot express
  `low <= high`. Few preconditions need a solver for that reason. Postconditions
  do, since most of them relate `result` to the parameters.

Array lengths need more care than string lengths. A `String` never changes, but
an `Array` can be changed by any code that holds it, so a fact about
`items.length` cannot survive a call. `Real` ranges need care with rounding and
with NaN, for which every ordering comparison is false: `not (x > 0.0)` does not
mean `x <= 0.0`.

## Plan

Each step can be merged on its own.

1. **Fix `retry` for nil checks.** Done. Rule 3 was also missing from the
   existing nil checks. `kill-retried-non-nil!` in `typechecker.clj` applies it,
   and facts should use the same function.
2. **Ranges as errors.** In two parts:
   1. *The range evaluator.* Done, in `src/nex/ranges.clj`. It evaluates a
      condition over ranges, says whether evaluating it might raise, and
      narrows ranges by a condition, following
      [Where facts come from](#where-facts-come-from). The tests compare it
      with trying every value.
   2. *Facts in the type checker.* Done. Facts in the type environment, from
      `require` and `if`, for `Integer` and `Boolean`, removed by the rules in
      [When a fact stops holding](#when-a-fact-stops-holding), and used by the
      check on calls.
3. **`nex verify` for calls.** Done, in two parts:
   1. *The command, its report and the obligations.* Done. The type checker
      records each call of a routine with a precondition in the file, with
      the ranges its facts give the arguments (`record-call-site!`). Each
      clause becomes an obligation, proved by ranges, the only prover so far
      (`src/nex/verify.clj`). Method calls are checked against the contract
      of the declared class, or, for a redefinition with no `require`, the
      one it inherits. Calls through `super` are not checked yet.
   2. *The extra facts listed above.* Done. Excluded values are kept in the
      range (`:excluded`), and `let` and assignment values in a layer of
      facts that only `nex verify` reads. Across `examples/` and `lib/`,
      they prove 11 more calls, of about 1,600. Most of the rest need
      strings, or conditions already checked by an `if` (`is_cell_name(s)`).
4. **[Known conditions](#known-conditions)**, for `nex verify` only. In three
   parts:
   1. *Value conditions*, with the analysis of which functions are pure.
      Measure how many calls they prove. Done. The type checker notes, while
      it checks each free function, what may make it answer differently
      (`*purity*`), and keeps the known conditions of each scope beside its
      facts; `nex verify` works out which functions are pure. Across
      `examples/` and `lib/`, proved calls went from 157 to 333, of about
      1,600. Of the clauses still unknown, 180 are value conditions that
      nothing at the call shows, most of them in the spreadsheet example:
      they would need a callee's `ensure` (`references(f.expr)` gives only
      cell names) or an earlier clause of the same `ensure`. Only 8 are
      stopped by a function that is not pure, 7 of them because it calls a
      method of `Regex`, a class in `lib/text`.
   2. *State conditions*, with the analysis of which routines change
      nothing. Done. While it checks the program, the type checker logs,
      in order, each call, `create` and assignment to a field or a
      top-level variable, with what it may do, and notes what each
      routine's body does (`*effects*`). A loop and a block that can
      `retry` are marked in the log, since their code may run again. A
      state condition remembers where in the log it was learned; `nex
      verify` settles which routines may change something and keeps the
      condition at a call only if nothing between may. A method's
      precondition is read on the call's target. Three things beyond the
      design were needed: a routine that changes only collections it made
      itself changes nothing a caller knows of; a `Min_Heap` made with a
      comparator calls it on `insert` and `extract_min`; and collections,
      `print` and `+` call `equals`, `hash`, `compare` and `to_string`
      where no call shows, so a program in which one of these may change
      something keeps no state conditions. Across `examples/` and `lib/`,
      proved calls went from 333 to 389. Of the clauses still unknown, 26
      are state conditions something may have changed, 14 of them because
      `dijkstra` calls the cost function it is given; 560 are conditions
      that nothing at the call shows.
   3. *Errors.* Decide, from what the first two find in `examples/`, whether
      a call that a known condition shows always fails becomes a compile
      error. Decided: not yet. Across `examples/` and `lib/`, no call fails
      by a known condition; the 5 that `nex verify` reports as failed all
      fail by ranges, and are written to show a precondition failing. An
      error would be sound for a function or a constructor, since a false
      condition is kept only while nothing may have changed it, and a
      method call is never an error. But it would be a new way to reject
      programs with nothing yet to show it is needed. `nex verify` reports
      such a call as failed, and exits with 1. Revisit when a program shows
      the need.
5. **Strings in ranges:** constants first, then lengths and emptiness.
   *Done.* A `String` range is either one of a few values (at most 8), or
   every string whose length is in an `Integer` range, except a few. So
   `s = "x" or s = "y"` gives one of two values, `s /= ""` gives a length
   of 1 or more, and `s.length > 2` rules out `"ab"`. `+` adds lengths.
   Lengths are counted as Nex counts them, in characters, so a character
   Java holds as two is one. `String` has no `is_empty`; emptiness is
   `s = ""`, `s /= ""` or a test of `s.length`. Facts about a string never
   stop holding at a call, since a string never changes; only an
   assignment ends them, as for an `Integer`. Ranges follow a `String`
   local or parameter, not a field. The exhaustive tests run every
   comparison, length test and `+` over every string of up to two
   characters from `a` and a character Java holds as two.

   The compiler's check uses string ranges too, so a call such as
   `greet("")`, where `greet` requires `name /= ""`, is now an error. Two
   examples wrote such a call to show the failure at run time; they now
   hold the value in a variable first, as the others already did. Across
   `examples/` and `lib/`, proved calls went from 389 to 573; the 2 new
   failed calls are those two, and no file is newly rejected.
6. **Z3 as the second prover**, for the same obligations, and the installers
   and `nex verify` getting Z3. This settles how Z3 is installed, run and
   reported before there is much for it to prove.
   1. *The translation and the prover.* `src/nex/smt.clj` writes an
      obligation as SMT-LIB: the ranges of the caller's variables and the
      known conditions that hold at the call as facts, then the opposite of
      the clause, with each parameter replaced by its argument. The clause
      must also raise nothing: each operation's result fits in 64 bits,
      each divisor is not 0, and only what runs counts, so the right side
      of `and` is checked only where the left is true. `/` rounds toward
      zero and `%` takes the sign of what is divided, as in Nex. A clause
      with a part that cannot be translated, such as a feature call or a
      `Real`, is not asked; a fact with one is left out. Strings use Z3's
      `str.len`, which counts characters as Nex does; `<` on strings is
      not translated, since Nex orders them by UTF-16 units.
      `src/nex/z3.clj` finds Z3 (`NEX_Z3`, then `~/.nex/z3/bin`, then the
      `PATH`), and asks every obligation the ranges leave unknown in one
      run of Z3, each from a `(reset)` (step 10a: first between `push` and
      `pop`), with a limit on Z3's work (`rlimit`) and its random seed fixed. `unsat` proves the call; for
      `sat`, the values Z3 gives are shown in the reason, and step 9 runs
      them to confirm a failure. A clause that names a field of the
      callee, or anything but its parameters, is not read with the
      arguments put in, since the name means something else in the caller.

      Run with Z3 5.5.0 across `examples/` and `lib/`, 178 of the clauses
      left unknown could be translated, and Z3 found values that break
      every one: `start < text.length` is known, but not `start >= 0`.
      So proved calls stay at 573. What the examples' calls lack is facts,
      not a prover that relates them; Z3 proves such calls when the facts
      are there (`if a < b then span(a, b)`), and its larger use is still
      to come, in proving routines (stage A). The tests check each proof
      Z3 gives against running the condition for every value in small
      ranges, and that `/`, `%` and overflow are as in Nex.
   2. *Getting Z3 to users:* the installers, and `nex verify` on its first
      run (see [Installing Z3](#installing-z3)). *Done.*
      `src/nex/z3_install.clj` holds Z3 5.5.0's checksum for each system
      and downloads the build for this one into `~/.nex/z3`, with Z3's
      license and a `VERSION` file. The builds are the release's Python
      packages, zip files with a `z3` that runs on its own: the release's
      own zip for Linux on x64 needs glibc 2.43, newer than Ubuntu 24.04
      has, and the package needs 2.27. `nex verify --install-z3` does
      only that; both installers run it, with an option to skip it, and
      `nex verify` runs it when `NEX_Z3` names no Z3 and Nex's copy is
      missing or another version. A failure never stops `nex verify`: it
      goes on with ranges, or with a Z3 on the `PATH`. The tests download
      nothing: a zip made by the test stands in, read from a `file:` URL.
      Each real build was checked once by hand: its checksum, and what it
      holds; the one for Linux on x64 was run.
7. **Stage A without loops:** postconditions, overflow, division and calls.
   *Done.* `src/nex/prove.clj` runs each routine's body symbolically: each
   variable holds an SMT-LIB term over the parameters, and a path
   condition says which inputs reach the code. An obligation is asked of
   Z3 with only what is known before it runs, in Nex's order: the
   precondition, the path, what earlier code made true. Code that raises
   ends its path. A call of a free function is judged by its contract,
   where the call runs. After an `if`, a variable the branches leave
   different gets a new value, equal to each branch's on its path: Z3 5.5.0
   could not decide `(= (ite c s "B") "")` on strings in a minute, but
   decides the same with a new value at once. A Nex string is no longer
   than 2³¹ − 1 characters, Java's limit, and Z3 is told so. A statement
   not followed yet, such as a loop, forgets what it assigns and is
   reported. When an obligation is not proved and depends on a value
   nothing is known of, the reason says where that value came from, not
   the values Z3 found. A routine is proved when its parameters are
   `Integer`, `Boolean` or `String` and it has no `rescue`; `old` of a
   field, and fields, are values nothing is known of until stage C.

   Across `examples/` and `lib/`, 656 of 3,247 routines are proved this
   way, with 849 obligations, in a minute. 182 are proved. Of the rest, 30
   come with values from Z3 that break them: 28 overflows, such as
   `position + velocity` with no bound on either, and 2 divisions by 0
   (`is_divisor(n, i)` with `i` 0). 115 depend on what a function returns
   beyond its postcondition, and 522 on something not followed: an object,
   a feature call, or one of 427 loops. The tests check each proof
   against running the routine with the interpreter for every input in
   small ranges, over 120 routines made at random.
8. **Stage A with loops:** invariants, variants, the report for loops without an
   invariant, and `invariant` in `repeat` and `across`. *Done.* A loop is
   followed through its invariant: it must hold after the `from` part, and
   after a pass that starts in a state where each variable the body assigns
   has a value nothing is known of but the invariant and that `until` is
   false. The variant is asked to be non-negative where a pass starts, and
   smaller only where another pass starts, as the program checks it. After
   the loop, those variables are new values that only the invariant and
   `until` say anything of. A loop without an invariant is followed as one
   whose invariant is `true`, so the code in it is still checked, and it is
   noted; so is a `from` loop without a variant. When an obligation that
   depends on a loop's variables is not proved, the reason gives the state
   a pass starts in, which Z3 finds the invariant allows: the invariant may
   say too little. Each fresh `Integer` is now known to fit in 64 bits,
   which step 7 left out. `repeat` and `across` take an invariant, written
   before `do` and laid out as in `from`; an `across` invariant cannot name
   the element.

   Across `examples/` and `lib/`, obligations proved went from 182 to 262,
   and statements not followed from 427 to 192 (`with` blocks, blocks with
   a `rescue`, `match` and the like). Of 275 loops, 4 have an invariant.
   117 obligations are not proved because they depend on a loop with none,
   such as `i + 1` after `until i = n`, and their reason says to add one.
   One invariant fails where its loop starts, a real mistake:
   `count_down(from_n)` in `examples/emacs_demo.nex` has no precondition,
   and `count_down(-1)` breaks `i >= 0`. The tests check each proof
   against running random routines with loops, whose invariants and
   variants are made at random.

   *Open:* a `repeat`'s count of passes has no name, so its invariant
   cannot relate a variable to it: `i <= n` cannot be proved of a counter
   `i` the body raises once a pass. `from` can say it.
9. **Failing inputs:** run what Z3 suggests, with the machinery of `nex check`.
   *Done.* When Z3 finds values that break an obligation of a routine, or
   a call's precondition, the free function it is in is run with them on
   the interpreter, through `nex check`'s runner, and with its rule that a
   function that may reach outside the program is not run. A method is not
   run: Z3's values give no object. The interpreter has a hook,
   `:on-failure`, that each operator, loop check, call and `create` calls
   with its node when a failure passes through it. An obligation has
   failed only when the failure that ends the run passed through the very
   node the obligation is about: the operation, the clause, the loop (and
   whether at its start or after a pass), the call. Nodes are compared by
   value, which holds their line and column, not by identity: preparing a
   file can rebuild its AST, so the type checker and the interpreter may
   hold copies. Z3 is first asked again for values within -1000..1000, so
   that a loop run with them ends; only an overflow needs larger ones. When
   the run does not break the obligation, it stays unknown, and the reason
   says what the run did; one that breaks nothing, in a loop, points at an
   invariant that says too little.

   Across `examples/` and `lib/`, 192 runs, in 97 seconds for all of
   `nex verify`, confirm 19 obligations of routines as failed: 17 overflows
   and 2 divisions by zero, all real, such as `add(9223372036854775807, 1)`
   and `sum_to(-9223372036854775808)` in the book's examples. No call
   newly fails. Of the obligations Z3 found values for, 161 runs break
   nothing, 92 do not meet a precondition `nex verify` cannot read (Z3 does
   not use it, as it is a call of another function), 6 do not finish, and
   for 383 nothing is run: 257 of these are asserts in `main` functions that
   use `console`, which `nex check` does not run either.
10. **Stage B,** in four parts:

    1. **Strings in proofs.** *Done.* In a routine's body and in a call's
       precondition, a String's `index_of`, `contains`, `starts_with`,
       `ends_with`, `substring` and `char_at` are Z3's, which count
       characters as Nex does: `"a😀b".index_of("b")` is 2 in both.
       `char_at` and `substring` raise for a position outside the string,
       so each call of one is an obligation, a new kind, `:index`; a run
       confirms it when it raises `Index_Out_Of_Bounds` at that call.
       A `Char` is a string of one character in Z3. Nex orders `Char`s by
       code point, as Z3 orders strings, so `<` and its kin are Z3's too.
       Z3's characters stop at U+2FFFF, though Nex's go to U+10FFFF; a
       `Char`'s code is never translated, and a literal is only translated
       up to U+2F000, which leaves room above every literal for the
       characters Z3 lacks, in the same order. So a proof holds for text
       with any characters; the tests run every proof on strings that hold
       U+30000. A `Char` parameter, local or result is followed; `result`
       starts as the character with code 0.

       Three things found on the way changed what was there before:

       - **The two backends run a call's parts in a different order:** the
         compiled code runs the target before the arguments, the
         interpreter after them. So a proof no longer lets the checks in a
         call's target show what its arguments need, or the other way
         round. That a target is now followed at all also brings the
         overflow checks in it into the proof.
       - **Z3 now answers each query from a `(reset)`, not inside a
         `push`.** After a push, Z3 uses its incremental solver, which
         gave up on a String query after 33 seconds that it answers in
         0.02 from a reset. Across the examples this also proves more
         that has nothing to do with strings: 240 overflow checks instead
         of 160, 67 postconditions instead of 57.
       - **A query over a String's features has a work limit of 1 million,
         not 5.** Z3's string solver spends from 10 to 110 seconds on 5
         million units for a query it cannot decide, while every string
         query it decided in the tests needed under 1.4 million. Of 318
         such queries, the smaller limit kept every proof and lost one set
         of failing values, and cut the time from 320 seconds to 60.

       Across `examples/` and `lib/`, 132 obligations of `char_at` and
       `substring` are proved and 64 are not; `nex verify` takes 103
       seconds, as before. What the examples need most next is arrays: of
       the routines `nex verify` does not follow at all, 142 take one.
    2. **Array indexes.** *Done.* An array of Integers, Booleans, Strings
       or Chars is a reference, an Int, and what the arrays of each kind
       hold is part of the state: a map from reference to contents, and
       one from reference to length. These are variables of the state like
       the others, so `if`, loops and `old` treat them the same way.
       Changing an array (`set`, `add`, `add_at`, `remove`) gives them new
       values, so a change made through one name is seen through every
       other, and two parameters may be one array; a run is then given one
       array for both. A new array (`[a, b]`, `create Array.filled`,
       `reverse`, `clone`, `take`, `drop`, `concat`, `sort`, and `result`
       at the start) is a new reference, unlike every one known before it.
       Each position given to `get`, `set`, `add_at` or `remove` is an
       `:index` obligation. (The method that writes is `set`, not `put`.)

       What a call may change is what [state
       conditions](#known-conditions) already use: the type checker's note
       on each call and `create`, settled over the routines it calls. A
       call that may change something makes what every array holds
       unknown, beyond what its `ensure` says; `print`, and a function
       that changes nothing, do not. In a program that starts tasks,
       nothing an array holds is known anywhere, and nor is it in a
       routine whose contract or loop conditions may change an array.

       Five things needed care:

       - **The order of a call's target and arguments.** The backends
         differ on it (step 10a). When the arguments may change an array,
         the target is translated with nothing known of what the arrays
         hold, and so are the arguments when the target changed one.
         Likewise, after the right side of `and`, `or` or `implies`, or a
         branch of `when`, that changed an array, nothing is known of what
         they hold: it may not have run.
       - **Facts hold only where they are read.** That a length is not
         negative and not above Java's limit, and that an element fits its
         type, are assumed only where the code that reads them runs: a
         heap made on another path, as by `remove` on an empty array, need
         not be one the program reaches.
       - **`=` on two arrays compares what they hold.** It is not
         translated, so that two equal new arrays are not taken to be
         one.
       - **The type checker gives an array literal's type `:type-params`,
         not `:type-args`.** Both are read, so that `let ys := [0]` is
         followed.
       - **A `fn` literal's effects are its routine's, not the call's.**
         The type checker counts what `xs.map(fn (x) => pop(ys))` may do
         where the `fn` is written, so the note on the `map` call says it
         changes nothing. That serves state conditions, which read the
         log in order, but not a proof, which reads each call alone: a
         call given a `fn` literal that may change an array may change
         one too. A test that gave `map` such a `fn` found it, and the
         random test now gives `map` one too.

       Across `examples/` and `lib/`, 754 routines are proved instead of
       680, and 244 positions are proved within their string or array
       instead of 132; more overflow checks are proved too (337 instead of
       240), since the routines that take arrays are proved now. Two
       functions of the book's chapter 9 fail on an empty array, and a run
       confirms both: `maximum([])` and `min_element([])` read
       `arr.get(0)` with no precondition. `nex verify` takes 111 seconds
       instead of 107.

       Three parts of the order rules above cannot be seen today, since
       no expression changes an array in place but by making a new one,
       and what a call's target showed is set aside while its arguments
       are translated: what the arrays hold after the target changed
       them, and after `and`, `or` or `when`. They are kept for features
       that would.
    3. **`all` and `any`** with pure functions. *Done.* `all` and `any` of
       an array or a String given a `fn` literal are Z3's `forall` and
       `exists` over its positions. The `fn`'s body is followed once, for
       the element at a position nothing more is known of, so that each
       obligation in it is one for every element, and what it makes
       `result` becomes the quantifier's body. Nex stops at the first
       element that decides, so this may ask more than a run needs, never
       less. A `fn` with a contract, one that may change an array, or one
       whose `result` depends on a value made as it runs (a join after an
       `if`, a call's result) is not followed: a quantifier cannot hold a
       value made for one element.

       A call of a pure function ([Known conditions](#known-conditions))
       is followed into its body, wherever it is: its parameters are the
       call's values, and what it leaves in `result` is the call's value.
       Its own obligations are its own proof's, so here they are only
       assumed, as is its contract; where the call runs, it returned. A
       function is followed at most four deep, and one already being
       followed is judged by its contract, so a recursive function is
       unrolled once. `slice` is followed as well, a start after the end
       being an obligation (`:index`).

       Three things needed care:
       - **A variable a `fn` assigns.** `xs.map(fn (x: Integer): Integer
         do n := n + 1 result := x end)` changes `n` when `map` runs the
         `fn`, and a `fn` value can run at any later call. Every proof
         since step 7 assumed `n` kept its value, and proved a
         postcondition the run breaks. Now no value of such a variable is
         known anywhere in the routine.
       - **Z3 over quantifiers.** Over arrays that change, Z3 ran for
         minutes on a question it could not decide, far past its work
         limit in time, and the whole batch for the file came back
         unknown. A question with a quantifier gets a work limit of
         300,000, about a sixteenth of the usual. Nothing proved in the
         examples was lost, and the tests' random routines went from over
         ten minutes to under five seconds.
       - **What Z3 gives for a String** can be a formula, `(str.++ "A"
         (str.power "a" 30610))`, which is now read; Z3 is first asked for
         Strings of at most eight characters.

       `slice` whose start is after its end fails in Java's words
       (`fromIndex(2) > toIndex(1)`), as a `Host_Exception`, not an
       `Index_Out_Of_Bounds`; a run confirms it at that call.

       In the examples, the proposal's `largest` is proved, invariant
       and all, and so are 37 assertions instead of 11, 288 positions
       instead of 244, and 215 routines instead of 206. Two overflows
       are newly confirmed, both real: `range3(0, -1, MIN)` and
       `sum_of_squares` in chapter 6, found by following `max3`, `min3`
       and `square` into their bodies. Postconditions proved stay at 67:
       few in the examples say something of every element. `nex verify`
       takes 127 seconds instead of 115.
    4. **`across ... after`.** Done. `across xs as x after seen` is a
       loop whose `init` also makes `seen := []` and whose body ends,
       inside what a `rescue` guards, with `seen.add(x)`: a body that
       fails adds nothing, and one that `retry` runs again adds its
       element once. Both statements are marked as being there only for
       contracts, and under `--skip-contracts` they are removed before
       either backend runs, with the loop's invariant. `seen` is typed
       `Array[T]` from the cursor's `item`, on both backends. The type
       checker refuses it everywhere but the invariant: in the body, in a
       `fn` the body makes, as the target of an assignment, and under a
       name it shadows, since at run time the body would see the loop's
       `seen`. `after` is matched as an identifier and its spelling
       checked, like `alias`, so `let after := 3` still works.

       In proofs, an `across` over an array or a `String` whose body
       changes no array, and calls nothing that may, is followed with the
       cursor's position: at each pass start it is between 0 and the
       length, `seen` is exactly the elements before it, the element is
       the one at it, and the loop ends when it reaches the length. These
       are facts about what the run-time cursor does, assumed where each
       pass starts, not proved by the loop. A body that only *makes*
       arrays keeps them: a new array is distinct from every known one.
       `Set` and `Map` are not followed in proofs at all yet, so the
       table's second row is still to do; a `Cursor` or a class's own
       cursor gets only what the invariant says.

       The proposal's `largest` is proved with `so_far: none_above(seen,
       result)`, and a loop that counts proves `result = xs.length`. The
       tests check proofs of 75 random `across ... after` routines over
       arrays and Strings by running them, two parameters being one array
       among the inputs: 43 postconditions and 54 kept invariants proved,
       none broken. No example uses `after`, so the examples' numbers are
       unchanged, and so is the time (129 seconds).

After step 10, look at what is still unknown in real programs before designing
stage C. (Done: see [What is still unknown after stage
B](#what-is-still-unknown-after-stage-b).)

11. **Stage C,** in five parts, each measured over `examples/` and `lib/` as
    step 10 was ([Stage C](#stage-c-objects)):

    1. **`Integer` and `String` conversions.** `to_string`, `to_integer`,
       `abs`, `max`, `min` and `trim` in proofs. Not about objects, and small;
       about 100 unknown obligations use them.

       Done. An `Integer`'s `to_string` is its digits with the facts Z3
       needs about them given at each use (how many, and their value),
       since Z3 does not relate a number to its digits well on its own.
       `trim` is a part of the string with whitespace on either side, as
       Java counts whitespace; each value is made once in a routine,
       because Z3 does badly with two splits of one string. `to_integer`
       of a `String` is known for plain digits whose value fits, with or
       without a `-`: Nex accepts more, and what that gives is not
       followed. A string that is no number makes it raise, and that is
       not an obligation, since nothing in Nex can test a string first.
       `abs` of the least `Integer` is an overflow obligation. A question
       that converts has a work limit of its own, between that of the
       String features and the general one: with the general one, Z3 spent
       half a minute on a `to_integer` it could not decide.

       Over `examples/` and `lib/`, 231 routines are proved instead of
       215: postconditions 75 instead of 67, positions 304 instead of 288,
       and overflow checks 399 instead of 338. There are 64 more overflow
       obligations, since an operator one of whose operands was not
       followed made none. Unknown obligations went from 829 to 813: most
       of those that use a conversion also depend on a loop or an object.
       One more is failed, and real: `grouped` in
       `examples/coding_agent/context.nex` takes `n.abs` of any `n`.
       Calls are unchanged.

       Matching a run to an obligation compared nodes, and a call that is
       another's target has no line of its own: two written alike, such
       as the two `n.abs` in `n.abs.to_string = n.abs.to_string`, were
       one. They are told apart now by where their names are written.
    2. **Objects read.** Routines that take, return or make objects are
       tried. Fields are maps, objects have classes, `==` and `!=` compare
       references, and `?T` may be `nil`, `?String` and `?Integer` among
       them. Pure queries are followed into their bodies, and class constants
       are their values. A call on an object, or one that may change
       anything, forgets every field: there are no summaries yet.

       Done for objects of the program's own classes, not generic ones. An
       object is an `Int`, `nil` being 0, and each field a map from objects
       to values, named by the class that declares it. Only the fields a
       routine names, or a routine it may call names, are in its proof. An
       object that is not `?` is not `nil`, since Nex sees that each such
       field is set before it is read. A new object is none of those that
       exist. Writes are followed with reads, since a read must see them;
       so `old` of a field is too. `=` between objects is their `equals`,
       and is not followed; `= nil` is. A class constant whose value is
       written as a literal is that value.

       A method's call is judged by its contract, with `this` the object it
       is called on: its postcondition always, its precondition only where
       no class redefines it and it redefines nothing, since a redefinition
       may accept more. A query a subclass redeclares as a field is judged
       by nothing, since a field's read checks no postcondition. A query
       that changes nothing, that no class redefines and that redefines
       none, is followed into its body. In a class, a bare call is of its
       own routine, not of a free function of that name, as Nex runs it. A
       `fn` that assigns a field changes it where it is called.

       This found a mistake from step 7: a method that redefines another
       was proved with its own `require` assumed where its body starts.
       Nex checks there the `require` of every declaration, each group's
       assertions AND-ed and the groups OR-ed, and that is what is assumed
       now.

       Not done, and left for a part of its own: `?String`, `?Integer` and
       other `?` values, which need a `nil` beside every value of their
       type; an object's class, for `is` and `convert`; objects in arrays;
       and generic classes. A routine that takes an object is not run with
       what Z3 finds, since Z3's values give no object. Class invariants
       are part 4.

       Over `examples/` and `lib/`, counted on `main` and on this part
       alike (the count differs from that of part 1, whose script was
       lost): 779 routines have an obligation instead of 549, and 197 of
       them are proved instead of 148. Postconditions proved went from 75
       to 130, overflow checks from 399 to 507, positions from 304 to 329,
       and `assert`s from 39 to 54. Failed obligations are the same 23.
       One routine proved before is not now: `send_dispatch`, in
       `examples/beyond_code/studio_5/level3_incident_drills.nex`, adds to
       a field that may hold the largest `Integer`. Calls are unchanged.
       The run takes 236 seconds instead of 174.
    3. **What a routine may change.** The summaries, the union over
       overrides, the set of what exists, and `old` of fields. After a call,
       only what it may change is forgotten.

       *Done.* Each routine's summary is worked out from its body, and from
       the summaries of what it calls, until nothing changes: a field of
       `this`, of its i-th parameter (one it does not assign), or of any
       object; the arrays; or anything. A call of a method takes, for each
       class that is the receiver's or inherits from it and is not deferred,
       every routine of that name the class declares or inherits, from any
       parent, so which one Nex picks does not matter. Without that, a call
       through a deferred routine, such as `Tool.run`, could only change
       anything: that happened 560 times in the examples. A call that is no
       routine of the program is judged by what the type checker found it
       does: a command of an array changes the arrays; of a `Map`, a `Set`
       or a cursor, nothing followed; anything else, a function value, a
       call-back, or a call on elements whose `equals`, `hash` or `compare`
       may change something, anything. A `fn` written in place that may
       change something makes its call change anything.

       After a call, a field of one object is given a new value at that
       object only, `(store f r v)`, and the field of any object a new map.
       A loop forgets what its body's summary says, so a loop whose body
       calls `a.reset` keeps every field but `balance`. A new object's
       fields start as values nothing is known of.

       Across `examples/` and `lib/`, measured on `main` and on the branch
       with the same script: 2 more postconditions proved (132), 2 more
       `check`s (56), 2 more overflow checks (509) and 1 more position check
       (330); Z3 gave up on 194 questions instead of 209; the routines
       proved in full are the same 197; no proof is lost. The run takes 247
       seconds instead of 228. Of the 84 obligations that first depended on
       a call that forgot everything, 68 still depend first on a call. The
       largest group is one that changes what they read: `chk.check` adds
       to the counter `passed`, which may overflow after enough checks. The gain is
       small by itself; it is what part 4 needs, since an invariant to
       prove after a call is about the fields the call keeps.
    4. **Methods that change fields, constructors and class invariants**, by
       [the rules above](#class-invariants), with the invariants of objects
       passed in as parameters assumed. Done. A constructor starts on a new
       object, none of its parameters, with each field at its type's
       default; an attached object field has no value until it is given
       one. A call of a parent's routine on `this`, `super.m(...)` or
       `Parent.m(...)`, runs that routine, constructors included; it
       changes what the routine may, whatever the type checker found,
       since the type checker does not count what a constructor assigns of
       its own object.

       Which calls are qualified is found over the whole program: a name
       called bare anywhere, outside a `fn`, is a routine that may run
       while `this`'s invariant is broken, and so is any routine an
       invariant's clause may reach. Those assume nothing of `this`, and a
       method called only bare is not obliged to keep the invariant where it
       ends. What is assumed of an object is its declared class's
       invariant; what is obliged is that of each class below that may run
       the routine. The fields an invariant reads are followed in every
       routine that may meet an object of its class.

       A clause with a part `nex verify` does not follow, mostly a `Real`
       field, would be unknown before every qualified call: 428 of the 723
       unknown call obligations at first, 136 each from three clauses of
       `Canvas`. Such a clause is an obligation only where a routine ends;
       before a call it is noted once per routine and assumed nowhere.

       Across `examples/` and `lib/`, measured on `main` and on the branch
       with the same script: 258 more routines have obligations (1,037), of
       which 56 more are proved in full (253); 26 more postconditions are
       proved (158), 38 more position checks (368) and 62 more overflow
       checks (571); of the new obligations, 302 invariants before a call
       and 207 where a routine ends are proved, and 295 and 426 are
       unknown. No proof is lost. Z3 gave up on 265 questions instead of
       194. The run takes 378 seconds instead of 247. The failed obligations
       are the same 23.
    5. **`Map` and `Set`**, as references with contents, as arrays are, and
       the `Set` and `Map` row of [the elements an `across` has
       visited](#the-elements-an-across-has-visited). Done for a `Map`
       whose keys are `Integer`s, `Boolean`s, `String`s or `Char`s, kinds
       whose `=` is Z3's, and whose values are of those, an array of them,
       or an attached object; and for a `Set` of those. Of each kind, three
       heap variables say which keys each holds, each key's value and how
       many keys; where a size is read, it is from 0 to Java's limit and 0
       exactly when no key is held. A map's `get` of a key it lacks raises
       (`key_must_exist`), so it is an obligation, `:key`, which a run of a
       function that makes the map confirms. `put`, `remove` and `add` keep
       the size as Nex does: one more only for a key not held. `union`,
       `intersection`, `difference` and `symmetric_difference` make a new
       set, with bounds on its size. A command of a map or a set that is not
       followed changes the arrays, maps and sets, as an array's does.

       An `across` over a set of a kind followed, whose body changes
       nothing, gives the set's elements in an order not known: each is in
       the set, each comes once, and every one comes, so `seen` is exactly
       its elements, in an unknown order, as the table says. A function
       that counts them proves `result = s.size`. An `across` over a `Map`
       gives `Map_Entry`s, which are not followed; that row is still to do.

       That each key `keys` or `to_array` lists is one the map holds was
       said at first, as a quantifier. Over maps keyed by Strings it made
       Z3 spend 6 to 12 seconds on each question it could not decide: the
       spreadsheet example took 56 seconds instead of 9. No proof in the
       examples used it, so it is not said. Questions about maps and sets get
       a smaller work limit too, as String questions do.

       Across `examples/` and `lib/`, measured with the same script: 27
       more routines have obligations (1,064), and 6 more are proved in
       full (259); of the 78 `get`s, 29 are proved and 49 unknown; 3 more
       `check`s (59), 8 more position checks (376) and 8 more overflow
       checks (579) are proved. No proof is lost, and the failed
       obligations are the same 23. The run takes 363 seconds against 378.

    Whether to add a `modifies` clause was decided after part 5: not for
    now ([Is `modifies` needed?](#is-modifies-needed)).

12. **Stage D: help for hard proofs.** In five parts, in this order, since
    each later one needs the earlier: a definition or a lemma that may not
    end can prove anything. Parts 1, 2, 4 and 5 change the syntax, so each
    also changes the grammar, the walker, both backends, the type checker,
    the formatter, `docs/ref`, the editor modes, the Definition of Nex and,
    where it teaches the feature, Programming with Nex.
    1. **Termination.** A routine's `variant`, checked at each call in a
       cycle when the program runs, on both backends, and an obligation
       "the recursion ends" in `nex verify` ([Termination](#termination)).
       *Done.* Cycles are found by the type checker from the calls it
       records of each routine, in its body and its contracts, a method's
       call reaching every override; a routine in a cycle where another has
       a variant and it has none is a type error. Each routine with a
       variant in a cycle is marked with the cycle, and when the program
       runs, the variant each cycle has in force is kept per thread: a
       routine's variant is evaluated once its `old` values are recorded,
       compared with the one in force for its cycle, if any, and put in
       force for its body; a return, or an exception, puts back the one
       before, and so does a `rescue` on the compiled backend, which keeps
       no `finally`. The call that enters a cycle is compared with nothing,
       and a `retry` does not evaluate the variant again. A program, and
       each input of the REPL, starts with none in force. In `nex verify`,
       each call within the caller's cycle is an obligation where the call
       is, after the callee's precondition is assumed, and a run that
       raises `Variant_Violation` at that call confirms a failure. The REPL,
       and interned files on the interpreter, are not given cycles: there
       each routine is its own cycle, compared only with its own earlier
       call, so a recursion that never ends is still stopped, but a call
       from one routine of a cycle to another is not compared. Programs in `examples/` have no routine variants,
       so the measurement there is unchanged.
    2. **Quantifiers.** The `across ... all ... end` and `some` expressions,
       and `lo |..| hi` after `across`, in statements too
       ([Quantifiers](#quantifiers)).
       *Done.* An interval is a built-in value of its own, `Interval`,
       whose cursor gives the integers from `lo` to `hi`, so an `across`
       statement over one is the cursor loop it always was; it ends at `hi`
       without overflowing, even at the largest `Integer`. A program cannot
       name the type, since `|..|` is written only after `across`. The
       interpreter evaluates a quantifier through the cursor; the compiled
       backend lowers it to that loop with an answer, in an expression node
       of its own that runs statements and gives a value. The type checker
       gives the variable the type an `across` would, in the quantifier
       only, and rejects an `old` that reads it, since it has no value on
       entry: `(old items).get(i)` is written instead. An inherited contract
       renamed to a heir's parameter names leaves a quantifier's variable
       alone, and a heir parameter named like one is a type error, as one
       that would capture another name already was. In `nex verify`, step
       10.3's code for `all` and `any` is shared: a quantifier over an
       array, a `String`, a `Set` or an interval is `forall` or `exists`
       over its positions, its elements or the integers, and an `across`
       statement over an interval is followed pass by pass, as one over an
       array is. Over anything else, the condition is still followed for
       any value of the variable's type, so that what may raise in it is an
       obligation. A quantifier is also a known condition, whatever its
       variable is named: a value condition over a `String` or an
       interval, a state condition over an array or a set. Programs in
       `examples/` use no quantifiers, so the measurement there is
       unchanged; the routines written to test this step, `largest`, Gauss's
       sum over an interval, and a `first_zero` whose loop invariant says
       what has been passed, are proved in full.
    3. **Functions as definitions.** First for functions of values, then
       for functions that read arrays ([Functions as
       definitions](#functions-as-definitions)).
       *Done for functions of values.* `nex verify` proves the file as
       before, then reads each function that meets the four conditions,
       and whose parameters and result are values, as a definition: its
       body is run as for a proof, with its parameters as names, and the
       value an `if` joins becomes an `ite` of what each branch gives, so
       that what it returns is one term of its parameters, or it is not
       used. Its own cycle's calls are terms only when the cycle has
       variants: else `liar(b) = not liar(b)` would be one. The routines
       that call it, directly or through other functions, are proved again
       with the definition given, as `define-funs-rec` guarded by its
       precondition, and a call of it is the term that applies it, judged
       by its contract too. A function proved only with another's
       definition is used in the next round, up to four. A function's own
       proof, and those of its cycle, judge its calls by its contract. The
       report notes, for each function a routine calls, whether it was used
       as a definition, and if not, which condition it does not meet.
       `examples/proofs/sums.nex`, a loop specified by `sum_to`, is proved
       in full.
       *Done for functions that read arrays.* A function may take arrays
       of values. Its definition takes, after its parameters, what the
       arrays of each element kind of its array parameters hold and how
       long they are (two heap variables for each kind), and each call
       passes them as they are where it is made, `old` included. A routine
       follows the arrays of the kinds the functions it calls take, so that
       one can be passed a new array. A definition says what a function
       returns, not what it changes, so a function that may change an array
       is not one, and no call that may change something is read through
       one: purity alone does not rule it out, since it allows a function
       to change an array it is passed. Z3 unfolds a definition only as far
       as a proof's lengths go: that a change leaves what a function says of
       the elements before it the same, for any length, takes induction,
       which lemmas (12.4) give. `examples/proofs/largest.nex`, a loop
       specified by `max_of`, is proved in full (19 obligations).
    4. **Lemmas.** Declarations, calls removed by both backends, their
       proofs, the report of proofs that assume a lemma not proved, and
       `nex check` running lemmas as tests ([Lemmas](#lemmas)).
       *Done*, with three changes to the design:
       - **A call is not removed: it evaluates its arguments and nothing
         else.** Each backend is given the lemma with no body and no
         contract. Removing the call with its arguments would break the
         proofs that follow, which assume each argument was evaluated and
         raised nothing.
       - **`nex check` runs a lemma's contract, but not its body.** A
         lemma's body is a proof, not a computation: run, the induction of
         `sum_formula` over a million recurses a million deep. So `nex
         check` gives each lemma its `require` and `ensure`, and calls it
         as a test, which finds a false lemma; and every call of it in a
         routine checks it too, which finds a call where its precondition
         does not hold.
       - **What "raises nothing" takes.** In a lemma's proof, a call
         judged by a contract only may raise, so it is an obligation
         nothing shows; a call of a function used as a definition obliges
         its precondition and that it returns; a `raise` must be
         unreachable; and a function's body is never followed in place of
         its call, as no run shows it returns.
       At a call, each `require` clause is an obligation, not assumed
       after it, since no run checks it; the `ensure` is assumed where the
       `require` holds, and nowhere when part of the `require` is not
       followed; the recursion obligation is made as for any call; and the
       call changes nothing. A lemma whose arguments are not followed is
       judged by nothing. A lemma is proved when it is pure, changes
       nothing, follows all of its body, has a variant on each loop and on
       its cycle of calls, has every obligation proved, and assumes no
       lemma not proved outside its own cycle, which is induction; that is
       worked out as a fixpoint. A routine that assumes a lemma not proved
       is reported, with why, and a function that does is not used as a
       definition. Lemmas are never run to confirm what Z3 finds.
       `examples/proofs/triangle.nex` proves `n * (n + 1) / 2` is
       `sum_to(n)` through `sum_formula`, in full (17 obligations).
    5. **Ghost code.** `let ghost`, the type checker's rules that keep ghost
       values out of the program, and ghost statements removed by both
       backends ([Ghost code](#ghost-code)).
       *Done*, with these changes to the design:
       - **The syntax is `let ghost x := e`, not `ghost let x := e`.** Nex's
         parser cannot tell `ghost let` from a bare call of something named
         `ghost` followed by a `let` on the next line, so `ghost` would have
         had to be reserved. Between `let` and a name, it stays a soft
         keyword: `let ghost := 3` still declares a variable named `ghost`.
       - **What is ghost.** A `let ghost`; an assignment to a ghost
         variable; a call that reads one, which must be of a lemma; an
         `if` or loop whose condition (or an `across`'s collection) reads
         one, or whose own statements are all ghost; an invariant clause
         or assertion that reads one, and an `assert` whose assertions all
         do; a loop variant that reads one. For `nex verify`, any call of
         a lemma is ghost too. `nex.ghost` marks these, and the type
         checker rejects a ghost value reaching the program, a statement
         that is not ghost under a ghost condition, a ghost variable
         declared outside a routine's body (at the top level, in the REPL,
         in a `fn`), and ghost code in a `case`, `match` or other statement
         it does not look inside. A lemma's body is ghost whole.
       - **Removed only where it is declared.** Each backend, and the
         REPL, is given each routine without its ghost code, by the same
         step that empties lemmas. A routine that declares no ghost
         variable is given as it is, and a call of a lemma that reads no
         ghost variable evaluates its arguments, as 12.4 has it.
       - **Proved as a lemma's body is,** where it is: it must end (a
         ghost loop needs a variant, or goes over what an `across` gives),
         raise nothing, and change nothing that is not ghost; each
         obligation in it is ghost. Ghost obligations are never run to
         confirm what Z3 finds, since a run never runs them. A routine
         whose ghost code is not proved is reported, with why, and is not
         used as a definition. Where a callee's body is followed in place
         of a call, it is followed without its ghost code, which is what a
         run of it does.
       Two gaps found on the way are filled: the calls an `across` makes of
       a built-in cursor raise nothing, so a lemma or ghost code may have
       an `across` loop; and an interval and its cursor are pure receivers,
       so a function with an `across 1 |..| n` loop can be pure.
       `examples/proofs/largest_at.nex` proves, with the ghost variable
       `found_at`, that the largest element is one of the elements, in full
       (9 obligations).

    Programs in `examples/` rarely need any of this, so the measure of
    stage D is a set of programs written for it, in `examples/proofs/`:
    binary search, insertion sort, sums and their closed forms, the greatest
    common divisor and the largest element, each proved in full with what
    stage D gives. They are also the examples for the first use in [What it
    is for](#what-it-is-for): teaching the difference between a test and a
    proof.
13. **Generics and function values.** No syntax changes.
    1. **Generic routines and classes**, proved once for every type, with
       fields kept per instance ([Generic routines and
       classes](#generic-routines-and-classes)). *Done* for generic
       functions and the routines of generic classes:
       - **A type parameter's values** are of a Z3 sort of their own, and
         `=` on them is a function nothing is known of. `==` on them is not
         followed: on numbers it compares values, so it is false for a
         `NaN`, as `=` is. Arrays of them are followed as arrays of
         `Integer`s are.
       - **A generic class's own routines** follow its fields of a type
         parameter's, as values of that parameter's sort.
       - **A call of a generic function** is judged by its contract, read
         with each type parameter the sort of the argument that gives it.
         The proof of the callee holds whatever the sort and whatever its
         `=` does, so it holds for that one. A call whose arguments do not
         give every type parameter, or give one two sorts, is judged by
         nothing. A generic function is never followed into its body, used
         as a definition, or run to confirm what Z3 finds: nothing can be
         made of a type parameter's sort.
       - **Objects of a generic class outside its own routines**, *done*
         in a second part: an object of `Box[Integer]` is followed as of a
         class of its own, whose fields of a type parameter's are of the
         kinds its type arguments give, and which inherits from `Box`.
         `Box[Integer].value` is then a map of its own, from references to
         `Integer`s; `Box.value`, the class's own code's map, is the same
         field seen as `T`. What a call or a loop may change of one view
         it may change of every other, and where the class's own code
         assigns the field, the other views of it are unknown at that
         object. A routine of the class called on a `Box[Integer]`, or a
         `create Box[Integer]`, is judged by its contract read with `T`
         an `Integer`. A subclass that gives the type parameter a type,
         `Int_Box inherit Box[Integer]`, inherits from that instance, so
         its routines read `value` as an `Integer`. A generic subclass,
         `Sub[T] inherit Box[T]`, may run in place of a `Box[Integer]`'s
         routine, and its redefinitions are counted. `Box[T]` with the
         class's own type parameters, or a generic routine's of the same
         names, is the class itself.

         Measured over `examples/` and `lib/`, routines left out because
         of a generic type alone fell from 85 to 4. Most of those now
         included have nothing yet to prove: `result_map` and the other
         combinators of `Result` and `Option` use `match`, which is not
         followed. Proofs went up a little (4 more invariants before a
         call, 2 position checks, 2 overflow checks and an assertion,
         most of them in the book's `main`s, which use `Stack[Integer]`
         and `Queue[Integer]`), no proof is lost, and the time is
         unchanged (400 s against 405 s).
       - **`match`**, *done* in a third part, though it is no generic
         feature: the combinators of `Result` and `Option` need it. Each
         object is of a class that never changes, a number Z3 knows
         nothing of but that it is that of the class the object was made
         of, and of a class below the type it is held as that is not
         deferred. A clause is a branch, taken where the object is of the
         clause's class or one below it, its guard holds and no earlier
         clause was taken; with no `else`, that some clause is taken is an
         obligation, of kind `match`, which a run confirms where Nex raises
         `No_Matching_Clause`. A clause naming type arguments tests them
         too, which is not followed. A `match` is not followed where a
         guard or pattern may change something, or where two classes of
         the program share a name, since the classes below a type may then
         not all be known.

         Measured over `examples/` and `lib/`, 221 more routines are
         attempted (1,391 against 1,170), and 189 more are proved in full
         (483 against 294). Those 189 are exactly the new routines whose
         only obligations are that a `match` over a sealed class takes a
         clause, which the type checker already makes sure of; 246 such
         obligations are proved. The other 32 new routines, most of them
         datalog's `literal_text` and `literal_variables` and the
         spreadsheet's `assign`, have obligations of other kinds, mostly
         invariants before a call, now reached inside a clause, and still
         unknown. No proof is lost, and the time is
         unchanged (406 s against 400 s).
       - **Done in a fourth part: values that may be `nil`, and `T ->
         Comparable`.** A value of `?Integer`, `?Boolean`, `?String`,
         `?Char` or `?T` is one of a Z3 datatype of its own, `nil` or some
         value of the type (`|Opt:Int|`, declared in a query only when it
         names it). It is read as its value only where the type checker
         requires that, where it is not `nil`: in an operation, as the
         target of a feature, as a condition, as an argument of a built-in
         feature, or where a value of the type is held. So no proof
         depends on what nil's value would be. `=` compares one with `nil`
         or with a value, and nil with a value is false; two of `?T` are
         not compared, as two of `T` are not. Where one is held, nil or a
         value becomes one of the datatype: a field of a generic class of
         type `?V` is `?Integer` in a `Box[Integer]`, and an object's
         `?C`, as before. A field or `result` of such a type starts as
         `nil`. A routine with such a parameter is not run to confirm what
         Z3 finds.

         A `T -> Comparable` needed nothing new: such routines were
         already attempted, and an ordering on `T` is a value nothing is
         known of.

         Measured over `examples/` and `lib/`, nothing changes: no proof is
         lost, and no routine is newly attempted (1,391; 483 proved in
         full; 424 s against 406 s). The 91 routines counted after stage B
         as left out for `?String` or `?Integer` are not left out for that
         now: those that return one, or have a field of one, were brought
         in with objects, their values unknown, and no routine in the
         examples takes one as a parameter. The gain is for new programs:
         a nil check now shows what it shows.

       Measured over `examples/` and `lib/`, 49 more routines are attempted
       (1,148 against 1,099), and 28 more are proved in full (287 against
       259). Most are `pop`, `peek` and `push` of the stacks in the book,
       whose reads of `items.get(items.length - 1)` are now proved where a
       precondition says the stack is not empty; 6 more postconditions, 57
       more position checks and 60 more overflow checks are proved. No proof
       is lost, the same 23 obligations fail, and the run takes 431 s
       against 404 s. The tests check 163 proofs of random generic routines
       by running them with `Integer`s, `String`s and `Real`s, a `NaN`
       among them; none broke.
    2. **Function values**: function-typed parameters and results followed,
       what a call may change, from every `fn` literal and routine that
       fits, and what it returns where the value is known ([Function
       values](#function-values)). *Done* but for what a call returns
       where the value is known:
       - **A value of a function type** is followed, of a Z3 sort of its
         own of which nothing is known, as a parameter, a local, a result
         or a field: a routine that takes or returns a function is proved.
         A `fn` literal and a free function named as a value are values of
         it.
       - **A call of a function value**, `f(x)` or `f.call1(x)`, may
         change what any `fn` literal or free function of the program may
         that fits its type: of its arity, with each parameter of a kind
         that fits where both are known. A parameter of an object fits any
         object, since a `fn` that takes an `Animal` may be a
         `Function(Dog): Integer`. What a `fn` written in a routine of a
         class may change of its object is said of any object, since the
         call does not know which. The type checker records each `fn`
         literal, those of top-level code too, and marks each call of a
         function value with its type. Where the `fn` literals are not
         known, a call may change anything. Of what it returns nothing is
         known, and in a lemma or ghost code it is an obligation nothing
         shows, since it may not return.
       - **Not yet:** following a local given a `fn` literal once into the
         literal's body; built-in features that call a function they are
         given, such as an array's `map`, which may still change anything.

       Measured over `examples/` and `lib/`, 22 more routines are attempted
       (1,170 against 1,148), mostly the searches in
       `examples/digital_map/`, which take a cost function, and 7 more are
       proved in full (294 against 287): `route_cost`, which totals a route
       with the cost function it is given, in each of the seven files that
       have it. No proof is lost, and the run
       takes the same time. Most routines that take a function also take
       an object of a generic class, such as `result_map` of a
       `Result[T,E]`, and wait for objects of a generic class outside the
       class (13.1). The tests check 141 proofs of random routines that
       call a function value by running them with `fn` literals that change
       the array the routine is given, or change nothing; none broke.
    Measured before it began ([What step 13 can bring
    in](#what-step-13-can-bring-in)), it can bring in up to about 160
    routines.
14. **`Real`.** No syntax changes. Nothing in steps 12 and 13 depends on it,
    so it can come before or after them ([`Real`](#real)).
    1. **Ranges of `Real`**: intervals with `NaN` and the infinities,
       rounded outward, in the compile-time check, the type checker's facts
       and `nex verify` for calls. Tested as integer ranges were, against
       running every operation on the special values and random doubles.

       Done. A `Real` range is the doubles from one end to the other, as
       `<=` orders them, so that `0.0` and `-0.0` are both in it or
       neither, and whether it may be `NaN`; its ends may be the
       infinities. No outward rounding was needed: rounding never reverses
       an order, so an operation's extremes are those of the doubles at
       the ends, computed in doubles, and exact. `NaN` comes from `NaN`, an
       infinity minus itself, an infinity times a zero, even one inside the
       other range (the tests found that one at once), an infinity over an
       infinity, and a zero over a zero. A divisor that may be zero gives
       any number, but a zero over it gives a zero or `NaN`. A comparison
       that holds rules out `NaN` on both sides; one that fails does not,
       so `not (x < 0.0)` says nothing of `x`, which may be `NaN`, and `x
       = x` is unknown. The type checker keeps facts of `Real` locals and
       parameters, and the compile-time check and `nex verify` read
       preconditions on them; proofs of routines do not follow `Real` yet.

       Measured over `examples/` and `lib/`, 48 more calls with
       preconditions are proved (622 against 574), and 48 fewer are unknown
       (967 against 1,015). No example is newly rejected, and nothing else
       changes.
    2. **`Real` in proofs**: Z3's floating point, the features, the
       obligations of conversions to `Integer`, fields, arrays and the
       values of maps, and running what Z3 finds with `Real` values.

       Done. A `Real` is Z3's `Float64`, each operation rounding to
       nearest, as Java's does: `+ - * /`, negation, the comparisons and
       `=` as IEEE's, `sqrt`, an `Integer` with a `Real`, and `to_real`.
       `abs`, `min` and `max` are written as the runtime computes them,
       not as Z3's `fp.abs`, `fp.min` and `fp.max`, which differ on `-0.0`
       and `NaN`: `(-0.0).abs` is `-0.0` in Nex. `round`, `floor`,
       `ceiling` and `truncate` are followed, `round` as Java's
       `Math.round`, and each is an obligation that its value has an
       `Integer`, written in floating point, which Z3 decides at once,
       where through Z3's reals it gave up. The other features give a
       double nothing is known of. Each operation is tested against the
       runtime on the special doubles (`NaN`, the infinities, both zeros,
       the least and largest, subnormals), about 2,000 cases; 45 proofs of
       random routines were checked by running them.

       Two things keep Z3's work in bounds. A query that does something
       with a `Real` is asked with a tactic that turns floating point into
       bits, which decides in a fraction of a second what Z3's default
       gives up on. And a query whose goal does nothing with a `Real`,
       itself or through a value defined by one, is told only the facts
       that do nothing with one: a `Real` comparison or conversion is a
       value named by a fact of its own, so a path condition keeps its
       shape without it. Telling Z3 less can only leave more unproved;
       without this, an `Integer` field's invariant after drawing on a
       `Real` canvas went from proved to unknown. Queries are also sent
       in runs of 40, each with its own time limit, so a slow one loses
       only its own run: one file's queries had all been lost together.

       Measured over `examples/` and `lib/`, 166 more routines are
       attempted (1,557 against 1,391) and 61 more proved in full (544
       against 483). Among obligations: 59 more overflow checks proved,
       47 more divisions, 43 more indexes, 15 more postconditions and 173
       more invariants before calls. Of 52 conversions, 24 are proved and
       17 confirmed failed, as `(seconds / 60.0).round` in the digital
       map's `duration_text`, given an infinity. New confirmed failures
       are real: `softmax([∞])` gives `NaN`, which breaks `sums_to_one`,
       and the digital map's `turn_angle` breaks its range. No proof is
       lost, and calls are unchanged. The run takes 17 minutes against 7,
       most of it in the digital map's files, which are full of `Real`
       arithmetic.
    3. **Measure**: how many of the 276 routines are brought in, and how
       many obligations Z3 gives up on, to set the work limit.

       Done. When step 13 was measured, 341 routines were left out for a
       `Real` in what they take or return, some for something else too;
       11 now are, all for a matrix, `Array[Array[Real]]`, and an array of
       arrays is not followed whatever its elements.

       Of the 871 questions about `Real`s asked over `examples/` and
       `lib/`, Z3 proved 302, found values that break 430, and gave up on
       139. Asked again with ten times the work, it proved 19 more and
       found values for 68. Of the 321 it can prove, half need under
       360,000 units of work, nine in ten under 1.9 million, and all but
       one under 5 million, the limit every other question has. So the
       limit stays: 2 million would lose 22 proofs, and more than 5 would
       gain one.

       What was wrong was which limit a question got. One that also used
       a feature of a `String`, a map or a conversion got the smaller
       limit of that feature, 1 or 2 million, and turning floating point
       into circuits spent it: 205 questions did, and Z3 gave up on 81 of
       them. With the full limit it proves 18 more, finds values for 33
       more, and gives up on 30. A question about `Real`s now has the full
       limit, unless it has a quantifier, which can make Z3 run for
       minutes past any limit; no question in the examples has both. 18
       more invariants before calls are proved (499 against 481), all in
       the digital map's `navigate.nex`, and no proof is lost.

Expect step 2 to find few errors by itself, since code that *always* fails is
rare. Its main value is the base it gives step 3.

## Testing plan

- **Evaluator:** for small ranges, compare every answer with the result of
  trying every value in them. "False" must mean that no value works, and
  "true" that all of them do. Include the limits of `Integer`.
- **Facts:** a test for each row of the condition table, and for each rule in
  [When a fact stops holding](#when-a-fact-stops-holding), showing that a
  program that works is *not* rejected. These matter more than the tests that
  errors are found.
- **The translation to Z3:** the most serious mistake is to prove something
  false. For small ranges of inputs, run each routine of a test set on every
  input, and check that nothing proved ever fails. Include division of negative
  numbers and the limits of `Integer`.
- **Wrong programs:** take proved routines, change one operator or constant in
  each, and check that the proof no longer succeeds.
- **`across ... after`:** every kind of collection, a `Cursor`, and a class with
  a cursor of its own, on both backends.
- **Inheritance:** a redefined method gives no facts from its `require`.
- **Known conditions:** for each place a known condition stops holding, a
  program where something comes between the check and the call, and the
  call is *not* proved: an assignment to a variable it reads, to a field
  and to a top-level variable; a call of a routine that changes something,
  directly and through another routine; a call of a function value; an
  argument that changes something; and a program that starts a task. For
  purity, a function that reads a top-level variable, one that reads a
  field, and one that calls a function value it was given are not pure.
- **Installing Z3:** both installers and the first run of `nex verify`, on each
  system Z3 is built for. Also a download that does not match its checksum, a
  system with no built Z3, `NEX_Z3`, and a different version on the `PATH`.
- **Termination:** a variant that does not decrease raises when the program
  runs, on both backends, through direct and mutual recursion and an
  override; and a function whose variant is not proved is never used as a
  definition.
- **Definitions:** planted functions that do not end, that overflow on some
  input meeting their `require`, or that have a loop, are not used as
  definitions, and nothing false is proved with them. Proofs that use a
  definition are checked by running them, as stage B's are.
- **Lemmas:** a false lemma is not proved, `nex check` finds an input that
  breaks it, and a routine that calls it is reported as assuming it.
- **Ghost code:** the type checker rejects each way a ghost value could reach
  the program; and every program in `examples/proofs/` prints exactly the
  same with its ghost code and lemma calls deleted by hand.
- **Existing programs:** the full test suite and every file in `examples/`
  still pass. A new rejection there is either a real mistake or a bug in this
  check.

## Non-goals

- Removing run-time checks for proved calls. It could be a later optimisation,
  chosen explicitly.
- Requiring a program to be proved. `nex verify` reports, and nothing else
  depends on what it finds.
- Guessing loop invariants.
- Unbounded quantifiers in contracts that run (decision 14).

## Decisions

1. **`--skip-contracts` turns precondition errors off.** With that option no
   precondition is checked at run time, so a call that breaks one may still
   succeed: `half(0)` runs and returns 0. The type checker must not reject a
   program that works. This is implemented for step 1, and errors found with
   ranges follow the same rule. Refinement types are still enforced at run time
   with the option, so their errors stay.
2. **The new command is `nex verify`**, not an option of `nex check`. One reads
   the program and the other runs it. `nex verify` has no `--skip-contracts`
   option, since its purpose is to reason about contracts.
3. **Stages A and B come first.** The design must leave room for C and D (see
   [Keeping C and D possible](#keeping-c-and-d-possible)).
4. **`nex verify` depends on Z3**, which it runs as a separate program.
5. **A loop with no invariant is reported**, with the advice to add one.
6. **An unknown result does not make `nex verify` fail.** It exits with 0, or
   with 1 under `--strict`, for use in CI. A *failed* obligation is different: it
   comes with an input that breaks the program, and always exits with 1.
7. **Nex installs Z3.** The installer downloads one chosen version, or
   `nex verify` does the first time it runs, and checks it against a checksum
   that Nex holds. Users are told how to install Z3 only on systems with no
   built Z3. See [Installing Z3](#installing-z3).
8. **`across ... after seen` names the elements visited so far**, for any cursor.
9. **Known conditions are used only by `nex verify` at first.** They prove
   calls, but do not reject programs until they have been tested in use.
   See [Proofs only, at first](#proofs-only-at-first). After steps 4.1 and
   4.2 this was kept: no call in `examples/` or `lib/` fails by a known
   condition (Plan, step 4.3).
10. **Stage C proves exactly the run-time checks, and assumes only what they
    guarantee**, but for decision 13. A class invariant is assumed where Nex
    has checked it, and obliged where Nex will. See [One rule for what is
    proved and what is assumed](#one-rule-for-what-is-proved-and-what-is-assumed).
11. **What a routine may change is worked out, not written.** A program is
    checked with all its classes, so the summaries of every override are
    known. `modifies` is not added until a program needs it.
12. **The design comes before `Map`, `Set` and `?T`**, so that they are built
    once, on the references objects use.
13. **The invariants of objects passed in as parameters are assumed** when a
    routine starts, but for a parameter that may be `this` in a helper. Nex
    does not check them there, so the report names each routine that
    assumes them. See [Class invariants](#class-invariants).
14. **Every contract can still be run.** A quantifier ranges over an
    interval of integers or a collection; an unbounded "for every" is a
    lemma's parameter. See [Every contract can still be
    run](#every-contract-can-still-be-run).
15. **A recursion's variant is checked when the program runs**, at each call
    in a cycle, as a loop's is on each pass.
16. **A function is used as a definition only when it is pure, has no loop,
    is proved to end, and has every obligation proved**, so that Z3's
    definition can neither prove something false nor disagree with a run.
17. **Lemmas and ghost code are never run, so they must be proved to end and
    to raise nothing.** A proof that calls a lemma not proved says so.
18. **Generic code is proved once for every type**, and `=` on a type
    parameter has no properties, since for `Real` it is not even reflexive.
19. **A `Real` is a double in proofs, never a real number.** Treating it as
    a real number would be faster, and would prove things that are false.
    Ranges come first, to keep most proofs cheap.

## Bugs found while writing this

None of these come from the contract check.

1. **A nil check survived `retry`.** Fixed. In `if d /= nil then do ... rescue
   ... retry end end`, `d` counted as not nil even when the block set it to nil
   before running again.
2. **A parameter assigned inside a closure did not compile, or kept its old
   value.** Fixed, along with the same fault for a `let` in a branch, a loop or
   a closure.
3. **Assigning to a parameter of a refinement type was not checked.** Fixed,
   for functions and methods; a constructor's parameter was already checked.
   This printed -2, where the same assignment to a `let` variable is a
   refinement violation:

   ```nex
   declare type Quantity = Integer where n: n > 0

   function take(q: Quantity)
   do
     q := q - 5
     print(q)
   end

   take(3)
   ```
4. **The backends compare `Real` keys differently.** Not fixed. With the
   keys `0.0 / 0.0` and `0.0 * -1.0` in a `Map[Real, Integer]`, the compiled
   backend finds `NaN` and not `0.0`, comparing keys as Java's `equals` does,
   and the interpreter finds `0.0` and not `NaN`, comparing them with `=`.
   `[nan] = [nan]` is `false` compiled and `true` interpreted. The two must
   agree before a map or set of `Real` can be proved.
5. **An obligation on a value `nex verify` cannot translate is dropped.**
   Fixed. In `result := xs.get(1) + 100 / r.to_real.round`, `r.to_real.round`
   is not translated, so `nex verify` asks nothing of the division or of the
   `+`: the routine is reported with only `xs.get(1)`'s obligation, and is
   counted as proved in full once that one is. An operation that may raise,
   with an operand not translated, should be an obligation reported unknown,
   with that operand as the reason. Found while testing a quantifier over a
   class of the program's own, whose condition meets the same gap when its
   variable's type is not followed. The same held for `abs` of a value not
   translated, for `char_at` and `substring` with a position or a `String`
   not translated, and for `^`, which had no obligation at all. Now the
   type checker marks each operation on `Integer`s, and each `abs` of an
   `Integer` and `char_at` or `substring` of a `String`, and `nex verify`
   reads a part it cannot translate as a value of that type nothing is known
   of: the obligation stays, unknown, with that part as the reason, and a
   run can still confirm it. `^` is two obligations, a negative exponent,
   which Z3 decides, and a result that does not fit, which it decides only
   for two literals.
6. **An error in a query could be read as a proof.** Fixed. Z3 goes on past
   a command it cannot read: given a definition whose body names a function
   it does not know, it declares the function, drops the body, and answers
   unsat to the goal. Each query's marker was printed after its script, so
   the error was read with the query before, and `unsat` as proved. Now
   the marker comes first, and a query with an error before its answer is
   unknown. Found by a planted bug in step 12.3 that left out a definition
   another uses. No proof in `examples/` or `lib/` rested on an error.
7. **An inherited postcondition was not an obligation.** Fixed. A
   redefinition was proved against the `ensure` written on it alone, so one
   that broke its parent's was reported as proved in full, while callers
   assumed the parent's. Now every postcondition it inherits is an
   obligation of its own, and is assumed after a call of it, `super.m`
   included. The clause is read with the parent's parameters standing for
   the redefinition's, and not renamed, since what the type checker notes of
   its operations is found by the node itself.
8. **A routine from another parent was trusted to keep a contract it does
   not have.** Fixed. In `class C inherit A, B`, where `A` and `B` each
   declare an `f`, a call of `f` through a `B` ran `A`'s, on both backends.
   It assumed `B`'s postcondition, which nothing checked, so something false
   could be proved. The error was in the lookup: the name is ambiguous on
   `C`, and the type the object is used as says which `f` is meant. The call
   now runs `B`'s, and its postcondition is assumed again. When the two are
   versions of one routine (`X` and `B` inherit `f` from `A`, only `B`
   redefines it, and `C` inherits `X, B`), the first parent's runs, as the
   Definition says, and the call gives a value nothing is known of.
9. **The backends differ on a private routine's contract.** Not fixed. When
   a class redefines a routine its parent declares in a `private feature`
   section, a compiled program checks the parent's `ensure` too, and
   `--interpret` does not. `nex verify` goes by the compiled program.
10. **A crash in Z3 was read as an answer.** Fixed. Z3 5.5.0 crashed twice
    in about two hours of tests and measuring, once on questions it answered
    when the same file was verified again. The questions left in that run of
    Z3, up to 40, were reported as ones it could not decide, so two runs of
    `nex verify` could differ. Now each run of Z3 ends with a marker, and without it the question Z3 was at is
    asked again on its own, and those after it in a new run. An answer cut
    short is never used, since `1234` may be read as `12`. A question Z3
    crashes on twice is unknown, and the report says why.

## Appendix: the obligations for `quotient`

This shows how `nex verify` would turn `quotient` (from
[How a proof works](#how-a-proof-works)) into SMT-LIB for Z3. The results given
are the ones expected; these have not yet been run through Z3.

### The form of an obligation

Each obligation is a list of facts, given with `assert`, followed by the
*opposite* of the goal. Z3 is asked whether any values make all of them true:

- `unsat`: no values break the goal, so it is proved.
- `sat`: Z3 has found values that break it. `(get-model)` returns them, and
  `nex verify` runs the routine with them to see whether it really fails.

Z3's integers have no limit, so every Nex `Integer` gets a fact that it fits in
64 bits, and every operation gets an obligation that its result does too. All
the obligations below begin with:

```smt2
(set-logic ALL)
(define-fun MIN () Int (- 9223372036854775808))
(define-fun MAX () Int 9223372036854775807)
(define-fun int64 ((x Int)) Bool (and (<= MIN x) (<= x MAX)))
```

### The loop

**1. The invariant holds when the loop starts.** The code so far runs straight
through, so every variable has a known value: `result` is 0, its default, and
`left` is `a`. Each assignment gives a new name.

```smt2
(push)
(declare-const a Int)
(declare-const b Int)
(assert (int64 a))
(assert (int64 b))
(assert (>= a 0))                          ; require not_negative
(assert (> b 0))                           ; require positive

(define-fun result0 () Int 0)              ; result's default
(define-fun left0   () Int a)              ; let left := a

(assert (not (and (= a (+ (* result0 b) left0))   ; split
                  (>= left0 0))))                 ; enough
(check-sat)                                ; unsat: proved
(pop)
```

**2. One run of the body keeps the invariant.** The loop may already have run
any number of times, so `result` and `left` are *new, unknown* values. All that
is known about them is the invariant, and that the `until` condition is false.
The body is then followed once.

```smt2
(push)
(declare-const a Int)
(declare-const b Int)
(declare-const result Int)                 ; values at the start of some run
(declare-const left Int)
(assert (and (int64 a) (int64 b) (int64 result) (int64 left)))
(assert (>= a 0))
(assert (> b 0))
(assert (= a (+ (* result b) left)))       ; invariant split
(assert (>= left 0))                       ; invariant enough
(assert (not (< left b)))                  ; until is false, so the body runs

(define-fun result1 () Int (+ result 1))   ; result := result + 1
(define-fun left1   () Int (- left b))     ; left := left - b

(assert (not (and (= a (+ (* result1 b) left1))
                  (>= left1 0))))
(check-sat)                                ; unsat: proved
(pop)
```

`split` holds because `(result + 1) * b + (left - b)` equals `result * b + left`.
`enough` holds because `left >= b`.

**3. The variant decreases.** The facts are those of 2. Only the goal changes:

```smt2
(assert (not (and (>= left 0)              ; the variant is not negative
                  (< left1 left))))        ; and gets smaller
```

**4. The postcondition holds when the loop ends.** The values are again unknown,
and the `until` condition is now true:

```smt2
; the declarations, Integer limits, require and invariant of 2, then:
(assert (< left b))                        ; the loop has ended
(assert (not (and (<= (* result b) a)
                  (< (- a (* result b)) b))))   ; ensure close
(check-sat)                                ; unsat: proved
```

### Overflow

Each operation, in the body or in a contract, gets a goal `(int64 ...)`, with
the facts known where it is evaluated:

| Operation | Facts | Goal |
|---|---|---|
| `result + 1` in the body | those of 2 | `(int64 (+ result 1))` |
| `left - b` in the body | those of 2 | `(int64 (- left b))` |
| `result * b` in `split`, at the start and after each run | those of 1 and 2 | `(int64 (* result b))` |
| `result * b + left` in `split` | those of 1 and 2 | `(int64 (+ (* result b) left))` |
| `result * b` and `a - result * b` in `close` | those of 4 | `(int64 ...)` |

All are `unsat`, but some need the solver to reason about multiplication. For
example, `result + 1` is safe only because `result * b = a - left <= MAX - b`
and `b >= 1`.

### A failure

If the postcondition is written `a < (result + 1) * b`, its overflow obligation,
with the facts of 4, is:

```smt2
(assert (not (int64 (* (+ result 1) b))))
(check-sat)                                ; sat
(get-model)
; one possible answer: a = 9223372036854775807, b = 9223372036854775806,
;                      result = 1, left = 1
```

Only `a` and `b` are parameters, so `nex verify` runs
`quotient(9223372036854775807, 9223372036854775806)`. The overflow happens, so
the obligation is reported as failed, as in the report under
[Results](#results).

Running the routine is what tells a failure from a weak invariant. Without
`enough: left >= 0`, obligation 4 is `sat`, with a negative `left`. No real call
reaches that state, so running `quotient` with the `a` and `b` of that answer
succeeds, and the result is unknown, not failed.

### Division

`quotient` does not divide, but division is easy to translate wrongly. In
SMT-LIB, `(div -7 2)` is `-4`, while in Nex `-7 / 2` is `-3`. Nex's `/` is
translated with a function that rounds toward zero:

```smt2
(define-fun nex-div ((x Int) (y Int)) Int
  (ite (= (>= x 0) (> y 0))
       (div (abs x) (abs y))
       (- (div (abs x) (abs y)))))
```

Each `/` also gets two obligations: `(not (= y 0))`, and
`(int64 (nex-div x y))`, which fails for `MIN / -1`.

## Appendix: other types in Z3

Z3 reasons about strings and arrays directly. It has no objects, but they can
be described with what it has, as Dafny does. The difficulty lies less in the
types than in two other things: what a call may change, with two names for the
same object, and statements about every element.

### Strings

Z3 has strings, with `str.len`, `str.at`, `str.++`, `str.contains`,
`str.prefixof`, `str.indexof` and regular expressions. A Nex string never
changes, so it can be a plain value:

```smt2
(declare-const title String)
(assert (not (= title "")))                 ; require title /= ""
(assert (not (> (str.len title) 0)))        ; goal: title.length > 0
(check-sat)                                 ; unsat: proved
```

Z3 counts Unicode characters. If Nex's `length` counts something else for
characters outside the basic set, such as UTF-16 units, the translation must
allow for it (see [Stage B](#stage-b-strings-and-arrays)).

### Arrays

In Z3, `(Array Int Int)` is a map from every integer to an integer, read with
`select` and written with `store`. A Nex array is such a map and a length:

```smt2
(declare-const xs (Array Int Int))
(declare-const xs_len Int)
(declare-const i Int)
; xs.put(i, 5), then xs.get(i) = 5?
(assert (and (<= 0 i) (< i xs_len)))        ; obligation from put
(assert (not (= (select (store xs i 5) i) 5)))
(check-sat)                                 ; unsat: proved
```

Two things make arrays harder than numbers:

- **Statements about every element**, from `all`, `any` or an invariant such as
  `none_above(seen, result)`, become `forall` in Z3. Z3 proves these by finding
  terms to try them with, and it may not find the right ones. This is the main
  reason stage B will leave more unknown than stage A.
- **Two names for one array.** A Nex array is shared, not copied, so the model
  above is too simple once an array has been passed on or stored. It is then
  described as an object, as below. (Step 10b does so for every array: an
  array is a reference, and what the arrays hold is a map from reference
  to contents, `(Array Int (Array Int Int))` for arrays of Integers.)

### Objects

Z3 has no objects. The usual description, used by Dafny and Boogie, is:

- An object is a value of a sort `Ref`, which says only which object it is.
- Each field is a map from `Ref` to its value, the *heap* for that field.
- Assigning a field gives a new map, as assigning a variable gives a new name
  in [the loop obligations](#the-loop).

This is enough to find the problem of two names for one account described in
[Stage C](#stage-c-objects):

```smt2
(declare-sort Ref 0)
(declare-const a Ref)
(declare-const b Ref)
(declare-const balance0 (Array Ref Int))    ; every object's balance, before

; a.deposit(10): assume its ensure, and that it changes only a.balance
(define-fun balance1 () (Array Ref Int)
  (store balance0 a (+ (select balance0 a) 10)))

; goal: b.balance is unchanged
(assert (not (= (select balance1 b) (select balance0 b))))
(check-sat)                                 ; sat
(get-model)                                 ; a = b
```

Z3 finds that `a` and `b` may be the same account. A `require other != this`
gives `(assert (not (= a b)))`, and the goal is then proved. (Stage C uses
`Int` for references, as stage B does for arrays, rather than a sort of its
own: see [Objects in Z3](#objects-in-z3).)

This also shows what `modifies` is for. Without it, a call must replace
`balance0` with a `balance1` about which nothing is known, and no balance of
any object survives the call.

The rest of a class is described the same way:

- **The type of an object at run time** is a function
  `(declare-fun dtype (Ref) Type)`, so that `if x is B` can give facts.
- **Class invariants** are formulas over the field maps.
- **Generic classes** get a sort or a map for each type they are used with.
- **`Set` and `Map`** become `(Array T Bool)` and `(Array K V)`, with a set of
  the keys present.

### What Z3 does poorly

- **`Real`.** Z3 has floating-point numbers, but proofs with them are slow.
- **Mixing strings and integers**, as in `to_string` or parsing, often makes
  the solver give up.
- **Functions held in variables.** A function whose body is unknown can be
  described, but then nothing is known about its results.
