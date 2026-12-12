# Proposal: Checking contracts with value ranges

Status: **draft**. Step 1, the check on constant arguments, is implemented
(`src/nex/static_contracts.clj`). This proposal covers the steps after it.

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
point in the program. The work comes in two main parts:

1. **Reject more calls that always fail**, using ranges learned from `require`
   and `if`.
2. **Report which calls are proved safe**, with a new command, `nex verify`.
   It never changes which programs compile.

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
| `n = 5` | `n` is 5 | nothing |
| `n /= 5` | nothing | `n` is 5 |
| `ready` (a `Boolean`) | `ready` is true | `ready` is false |
| `not c` | what `c` gives when false | what `c` gives when true |
| `a and b` | both | nothing |
| `a or b` | nothing | both are false |
| `a implies b` | nothing | `a` is true and `b` is false |
| anything else | nothing | nothing |

When a variable has several facts, its range is where they overlap.

Part 1 tracks `Integer` and `Boolean` parameters and locals. Constants of the
types step 1 handles (`Integer`, `Boolean`, `Char`) are checked as they are now.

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
can be proved.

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

Proofs need more facts than errors do, so this part also adds:

- excluded values, so that `if b /= 0 then` proves `b /= 0`, which a range
  cannot express;
- the code after a guard, such as `if n <= 0 then raise "..." end`, where `n`
  is positive;
- loop conditions: the `until` condition is false in the body and true after
  the loop;
- parameters and locals of a refinement type: a `Quantity` is always above 0;
- `let` values, as above.

## Which types to add next

The order should follow the preconditions people write. These are the 803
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

- **Strings come next.** Comparisons with a `String` constant are the largest
  group a simple extension could cover. Lengths follow closely, though that row
  counts arrays and other collections as well as strings.
- **Few conditions compare two variables.** Ranges cannot express
  `low <= high`. That is the main reason to add a solver, and it accounts for
  only a small share here.

Array lengths need more care than string lengths. A `String` never changes, but
an `Array` can be changed by any code that holds it, so a fact about
`items.length` cannot survive a call. `Real` ranges need care with rounding and
with NaN, for which every ordering comparison is false: `not (x > 0.0)` does not
mean `x <= 0.0`.

## Plan

Each step can be merged on its own.

1. **Fix `retry` for nil checks.** Rule 3 is also missing from the existing
   nil checks (see [Bugs found](#bugs-found-while-writing-this)). Fixing it
   first gives facts a correct base.
2. **Ranges as errors.** Ranges in `static_contracts.clj`, facts in the type
   environment, and facts from `require` and `if`, for `Integer` and `Boolean`.
3. **`nex verify`**, with the extra facts listed above.
4. **Strings:** constants first, then lengths and emptiness.
5. **Decide on a solver.** Run `nex verify` on real programs and look at what
   is still unknown. Add an SMT solver such as Z3 only if many of those need
   to compare variables with each other. It would bring a large native
   dependency and errors that are harder to explain.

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
- **Inheritance:** a redefined method gives no facts from its `require`.
- **Existing programs:** the full test suite and every file in `examples/`
  still pass. A new rejection there is either a real mistake or a bug in this
  check.

## Non-goals

- Removing run-time checks for proved calls. It could be a later optimisation,
  chosen explicitly.
- Proving postconditions, class invariants or loop invariants.
- Requiring a program to be fully proved.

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

## Open questions

1. **Should `nex verify` fail when a call is unknown?** Recommendation: exit
   with 0 by default, and add `--strict` for use in CI.

## Bugs found while writing this

Both exist today and neither comes from the contract check.

1. **A nil check survives `retry`.** The type checker accepts this program, but
   the second run of the block reads `d.x` when `d` is nil, and prints "Used a
   value that is void (nil)":

   ```nex
   class P
   feature
     x: Integer
   end

   function g(d: ?P)
   do
     let tries := 0
     if d /= nil then
       do
         print(d.x)
         d := nil
         raise "again"
       rescue
         print(exception)
         tries := tries + 1
         if tries < 3 then retry end
       end
     end
   end

   g(create P)
   ```

2. **Assigning to a parameter inside a closure does not compile.** The compiled
   backend reports "internal error in the compiled backend: Unable to infer
   expression type during lowering". With `--interpret` it prints 8, and the
   same closure works on a `let` local.

   ```nex
   function h(n: Integer)
   do
     let bump := fn () do n := 8 end
     bump()
     print(n)
   end

   h(0)
   ```
