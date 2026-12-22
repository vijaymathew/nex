# Proposal: Unbounded integers in contracts, and `Big_Integer`

Status: **draft**. Nothing is implemented yet. The choices it needed are
made: see [Decisions](#decisions).

## Summary

Integer arithmetic written in a contract is exact: `+`, `-`, `*` and the
others in a `require`, `ensure`, `invariant`, `variant` or `assert` work on
mathematical integers, and never overflow. Code keeps its 64-bit `Integer`,
which raises `Arithmetic_Overflow` as it does today.

```nex
function add(a, b: Integer): Integer
  require
    fits: Integer.MIN <= a + b and a + b <= Integer.MAX
  do
    result := a + b
  ensure
    sum: result = a + b
  end
```

Today `fits` is wrong: `a + b` overflows while the precondition is checked,
which is the very thing it is meant to rule out. With this proposal it says
what it reads as, and `nex verify` proves the body's `a + b`.

Separately, a library class `Big_Integer` (`intern math/Big_Integer`) gives
programs integers of any size, for code that computes with them.

## Background

A contract states what is true. A precondition that guards against
overflow has to talk about a value that may not fit, and in Nex today it
cannot compute that value. This came up writing a small tutorial:

```nex
class MaxSum_Result
feature
  max: Integer
  sum: Integer
  ...
invariant
  -- "sum - max fits in an Integer", written so that it cannot overflow
  difference_fits: (max >= 0 and sum >= Integer.MIN + max) or
                   (max < 0 and sum <= Integer.MAX + max)
end
```

The first attempt was `Integer.MIN > (sum - max)`, which can never hold,
and whose own `sum - max` can overflow. The version above works, and
`nex verify` proves it, but it takes a moment's thought to see that it
means `Integer.MIN <= sum - max <= Integer.MAX`. Each new bound needs that
thought again.

Nex has two answers today, and neither is enough:

- **`can_add`, `can_subtract` and `can_multiply`** on `Integer` say whether
  an operation would overflow (SYNTAX.md, Math). They cover one operation:
  "`a + b - c` fits" is not one call, and neither is "`a * b <= limit`".
  `nex verify` does not follow them yet, so a precondition `a.can_add(b)`
  does not prove the body's `a + b`.
- **Writing the bound by hand**, as above: correct, but it is easy to get
  wrong, and the mistake is itself an overflow.

Other verifiers settled this the same way. GNAT, the Ada compiler SPARK
uses, has an overflow mode, `Eliminated`, in which assertions are evaluated
without overflow. OpenJML evaluates specifications in unbounded arithmetic by
default, and JML has a `\bigint` type for them. Dafny's `int` is unbounded
everywhere.

## Rules

### Where arithmetic is exact

In the text of these clauses:

- `require` and `ensure`, inherited ones too;
- a class `invariant`;
- a loop's `invariant` and `variant`, and a routine's `variant`;
- `assert`, wherever it is;
- the body of a `fn` written in one of these, wherever the `fn` is called.

`old e` is evaluated as part of the clause it is in, so `old (a + b)` is
exact too, and keeps the exact value until the clause reads it.

Not in:

- the body of a routine a clause calls: that is code;
- a refinement type's predicate (`Integer where n: n > 0`): it is part of
  the type, not a contract, and is checked as code where a value enters
  the type (nex.walker). See [Decisions](#decisions).

### Which operations

On `Integer` operands, and on `Byte`, `Integer16` and `Integer32`, whose
arithmetic already gives an `Integer`:

- `+`, `-`, `*`, unary `-`: exact;
- `/` and `%`: as today, truncating toward zero, and raising on a zero
  divisor. `Integer.MIN / -1` is `Integer.MAX + 1`, and does not raise;
- `abs`, `min` and `max`: exact, so `Integer.MIN.abs` is `Integer.MAX + 1`;
- `<`, `<=`, `>`, `>=`, `=`, `/=`: compare the exact values;
- `^`: exact, so `n ^ 2 <= limit` holds or fails as it reads. A negative
  exponent raises, as today. A result too large to compute, more than a
  million bits (`2 ^ n` for a large `n`), raises `Arithmetic_Overflow`.

`Real` is unchanged: a `Real` is a double, in a contract as elsewhere. An
exact value mixed with a `Real` (`a + b > 1.5`) becomes the double nearest
to it.

### Where an exact value may go

An exact value may be:

- an operand of the operations above;
- a branch of a `when` expression;
- what `old` keeps.

Anywhere else, it must fit in an `Integer` again: as an argument of a
call, the target of a feature that is not listed above (`(a + b).to_string`),
an element of a collection literal, a bound of `|..|`, or, in the body of
a `fn`, what is assigned to a variable or to `result` of type `Integer`. If
it does not fit, `Arithmetic_Overflow` is raised there, as the operation
would have raised it today. A clause never gives a routine an `Integer` that is not
one.

### What stays the same

- **A clause that evaluates today gives the same answer.** Where nothing
  overflows, exact and 64-bit arithmetic agree. Only clauses that raised
  `Arithmetic_Overflow` change: they now give an answer, or raise later, at
  a call that cannot take the value.
- **Code is not touched.** A body's `a + b` still raises when it does not
  fit, and `nex verify` still reports it.
- **`--skip-contracts`** still removes `require`, `ensure` and invariants,
  and `assert` still always runs.
- **The type of `a + b` in a clause is `Integer`.** Nothing new is written,
  and nothing new is checked by the type checker. The difference is only
  in what the value may be while the clause is evaluated.
- **No syntax changes**, so the editor modes need nothing.

## Examples

```nex
function average(a, b: Integer): Integer
  require
    in_range: 0 <= a and 0 <= b
  do
    result := a + (b - a) / 2
  ensure
    between: result * 2 <= a + b + 1 and a + b <= result * 2 + 1
  end
```

`result * 2` and `a + b + 1` may not fit in an `Integer`, and need not:
the postcondition is about numbers.

```nex
function all_below(xs: Array[Integer], k, limit: Integer): Boolean
  require
    room: xs.all(fn (x: Integer): Boolean do result := x + k <= limit end)
  do
    ...
  end
```

The `fn`'s body is part of the clause, so `x + k` is exact, as it would be
in `across xs as x all x + k <= limit end`. Its `result` is a `Boolean`,
so nothing is narrowed.

```nex
function scaled(n, factor: Integer): Integer
  require
    fits: Integer.MIN <= n * factor and n * factor <= Integer.MAX
  do
    result := n * factor
  end
```

No `can_multiply`, no division to rearrange the bound.

```nex
function successor(n: Integer): Integer
  require
    room: n + 1 <= Integer.MAX
  do
    result := n + 1
  end

function is_even(n: Integer): Boolean
  do
    result := n % 2 = 0
  end

function next_even(n: Integer): Integer
  require
    odd: is_even(n + 1)
  do
    result := n + 1
  end
```

In `successor`, `room` can be evaluated for every `n`: for `Integer.MAX`
it is false, so the call fails its precondition, as it should. In the
body, `n + 1` is code, and `room` proves it fits.

In `next_even`, `n + 1` is given to `is_even`, which takes an `Integer`.
For `n = Integer.MAX` it does not fit, and the precondition raises
`Arithmetic_Overflow` at that call, as it does today.

## The backends

### Interpreter

Contract clauses are evaluated by `check-assertions` (and the code for
`assert`, `old` and variants). Evaluating a clause binds a flag in the
context. With it set, the `Integer` operations above promote to a
`BigInteger` when the result does not fit in a `long` (Clojure's `+'`,
`-'`, `*'` do exactly that), and a value is narrowed back with a check at
each place listed in [Where an exact value may
go](#where-an-exact-value-may-go). A value that fits stays a `Long`, so
most clauses never see a `BigInteger`. A `fn` made while the flag is set
keeps it, and sets it again whenever it is called, inside the clause or
later.

### Compiled

Clauses are lowered by `contract-assertion-ir` and `assertion-ir`
(lower.clj). Lowering a clause sets the same flag in the lowering
environment. A sub-expression with no `+`, `-`, `*`, unary `-`, `abs`,
`/`, `%`, `^`, `min` or `max` in it compiles as today, to `long`s. The others
compile to calls of runtime helpers that take and return `Object` (a
`Long`, or a `BigInteger` when the value does not fit), and a comparison of
two of them to a helper too. A value narrowed back to `long` goes through
a helper that raises `Arithmetic_Overflow`. `old` of such an expression is
kept in an `Object` slot. The body of a `fn` written in a clause is lowered
with the flag set too, so the class it compiles to (lower.clj, closures)
is exact wherever it is called.

So a clause such as `0 <= i and i < items.length` costs what it costs
today, and one with arithmetic pays for boxing. That cost is measured in
step 1 (see [Testing plan](#testing-plan)).

Both backends must agree before either ships: step 1 does both.

## `nex verify`

Z3's integers are already unbounded. Today a clause is given two kinds of
facts about its arithmetic: where it is proved (an `ensure`), each
operation is an obligation "fits in an Integer"; where it is assumed (a
`require`, an invariant), the routine is known to have run only if nothing
overflowed, so that is assumed. Both go:

- an operation in a clause, or in the body of a `fn` written in one, is
  the Z3 term it is, with no obligation and no assumption that it fits;
- a value narrowed back to `Integer` (an argument, a feature's target)
  becomes an obligation that it fits, where the clause is proved, and an
  assumption where it is assumed;
- `Integer.MIN / -1`, `abs` and `^` in a clause are no longer
  obligations that the result fits. (Z3 is given a power only of two
  numbers written out, as today; otherwise its value is unknown.)

The range evaluator (ranges.clj) and the check of constant arguments
(static_contracts.clj) evaluate preconditions too. In a clause they treat
an operation as exact: today they mark one that may leave the `Integer`
range as one that raises.

`nex check` needs nothing of its own: it runs the program, on either
backend.

`can_add`, `can_subtract` and `can_multiply` are followed too, as the
condition they stand for, so code that already uses them is proved.

## `Big_Integer`

A library class, `lib/math/big_integer.nex`, written in Nex around Java's
`BigInteger`, for code that computes with integers of any size.

```nex
intern math/Big_Integer

let f := create Big_Integer.from_integer(1)
across 1 |..| 30 as i do
  f := f * create Big_Integer.from_integer(i)
end
print(f)                       -- 265252859812191058636308480000000
```

Its features:

- **Creating one:** `from_integer(n: Integer)`, `from_string(s: String)`
  (digits, with or without a `-`; a precondition says so).
- **Arithmetic**, each aliased to its operator: `plus` (`+`), `minus`
  (`-`), `times` (`*`), `quotient` (`/`, truncating, like `Integer`'s),
  `remainder` (`%`), `power(n: Integer)` (`^`, with `n >= 0`), `negated`,
  `abs`. `quotient` and `remainder` require a divisor that is not zero.
- **Comparing:** it inherits `Comparable`, so `<`, `<=`, `>`, `>=` work,
  and `equals` and `hash` compare values.
- **Converting:** `fits_integer: Boolean`, `to_integer: Integer` (requires
  `fits_integer`), `to_real`, `to_string`.
- **Other:** `sign`, `gcd`, `is_zero`.

Each feature has a contract, so a program can use `nex check` with it.
Combining a `Big_Integer` and an `Integer` takes a conversion
(`a + create Big_Integer.from_integer(n)`), as operator aliases are
consulted only where the operands are not numeric (SYNTAX.md, Operator
Aliases).

`nex verify` follows a `Big_Integer` as an object whose features it does not
know: a call is judged by its contract, as any other. Following one as a
Z3 integer is possible later, as the last step of the plan.

Unbounded contract arithmetic and `Big_Integer` are separate. A contract
never needs a `Big_Integer` to talk about a large value, and code never
gets unbounded arithmetic without asking for it.

## Alternatives

- **`Big_Integer` alone, used in contracts.** Every clause about a bound
  would convert each `Integer` first:
  `create Big_Integer.from_integer(a) + create Big_Integer.from_integer(b)
  <= ...`. That is harder to read than the hand-written bound it replaces.
- **A type only for specifications**, like JML's `\bigint`, written where it
  is wanted. More to learn, and the common case, `a + b <= Integer.MAX`, would
  still overflow unless the reader knew to write something else.
- **Unbounded `Integer` everywhere**, as in Dafny. It changes the meaning
  and the speed of every program, and hides the overflow bugs `nex verify`
  now finds in code.
- **A switch, as in GNAT.** One meaning for a contract is simpler to teach,
  and a switch would make a clause's answer depend on how the program was
  run.
- **Only `can_add` and friends, followed by `nex verify`.** Worth doing
  anyway (it is part of step 2), but they do not compose.

## Decisions

1. **Contracts are exact, code is not.** Integer arithmetic in a contract
   is unbounded; code keeps 64-bit `Integer`. Big numbers in code come from
   a library class, `Big_Integer`, not a new built-in type.
2. **`^` is exact in a clause**, up to a result that can be computed (a
   million bits). The other choice was to keep it bounded, as in code; but
   `n ^ 2 <= limit` is the case that most needs to be exact.
3. **Refinement predicates are not contracts.** A refinement type's
   predicate is part of the type: it is checked as code where a value
   enters the type, and runs even under `--skip-contracts`. Its arithmetic
   stays 64-bit.
4. **A `fn` written in a clause is part of it.** Its body is exact, so
   `xs.all(fn (x: Integer): Boolean do result := x + k <= limit end)`
   means what `across xs as x all x + k <= limit end` means. It stays exact
   if the `fn` is called after the clause, since it is the text that
   decides, not when it runs.
5. **The library class is `math/Big_Integer`**, next to `math/Random`.

## Plan

One branch per step, off `main`.

1. **Exact arithmetic in clauses, both backends.** The runtime helpers
   (types/runtime.clj), the interpreter's clause flag and narrowing, and the
   compiled lowering. Tests: random clauses checked against a model with
   exact arithmetic on both backends; narrowing at every place listed;
   `^` up to its limit, and past it; `old`; a `fn` written in a clause,
   called in it and after it; `--skip-contracts`; a clause that evaluates
   today gives the same answer. Measure that clauses without arithmetic cost what they did, and
   what boxing costs for those with it. Update SYNTAX.md (Math and
   Contracts), the Definition of Nex (where it gives the meaning of a
   contract and of `Integer` arithmetic), the book's chapters on contracts,
   and CHANGELOG.md.
   *Cost, measured in step 1.* Each program calls a two-argument routine
   2,000,000 times compiled (100,000 interpreted), its clauses checked;
   medians of five runs, `main` against the branch:

   | Clauses | Compiled | Interpreted |
   |---|---|---|
   | no arithmetic (`a >= 0 and b >= 0`) | 18.2 ms, 18.0 ms | 10.95 s, 10.93 s |
   | `ensure result = a + b` | 18.1 ms, 19.5 ms | 11.67 s, 11.31 s |
   | `require a + b <= Integer.MAX and a + b >= 0`, `ensure result = a + b and result - b = a` | 18.4 ms, 22.7 ms | 12.50 s, 12.53 s |

   The first compiled version, through the general runtime call, took
   1,083 ms and 4,253 ms for the last two: it boxed both operands and found
   the operator by its name. The compiler now calls primitive helpers for
   an exact `+`, `-` and `*` of two Integers, for a comparison of Integers
   (a sign compared with 0) and for narrowing (emit-exact-intrinsic!).

2. **`nex verify`, the range evaluator and the constant check.** Drop the
   overflow obligations and assumptions in clauses; add the narrowing
   obligations; follow `can_add`, `can_subtract` and `can_multiply`.
   Measure over `examples/` and `lib/` before and after, and expect only
   overflow obligations in clauses to change. Update docs/cmd/verify.md.

   *Done in step 1 instead:* the prover's part, and enough of the range
   evaluator's. Leaving them could not wait. A precondition's `-n` let the
   prover assume `n` is not `Integer.MIN`, so a body's `n.abs` was proved
   while the exact precondition let `Integer.MIN` through: `nex verify`
   proved what fails. And the range evaluator read a clause that overflows
   as one that raises, so the type checker rejected a call that works. In
   step 1, an operation whose parent takes its exact value has no overflow
   obligation and gives no fact; one used as an `Integer` (an argument, a
   target, an `old` read as one) keeps its obligation; and the range
   evaluator gives an operation in a clause that may overflow an unknown
   value instead of a raise. Left for step 2: ranges of values past 64
   bits, a power past a million bits (still an unknown overflow
   obligation, with a reason that says it does not fit), `can_add` and
   friends, and the measurement.

   *Done in step 2:* the range evaluator's result of an operation in a
   clause is the range of its exact values, bounds past 64 bits and all,
   which comparisons, `when` and `%` keep whole; the constant check
   computes a clause's arithmetic exactly; the query for a call's
   precondition (smt.clj) asks that only a value used as an Integer fit;
   `can_add`, `can_subtract` and `can_multiply` are followed, by the
   prover and in that query; and in a clause, a power's obligation reads
   "has at most 1000000 bits", a division's leaves out `MIN / -1`.
3. **`Big_Integer`.** The class, its contracts, tests on both backends,
   `nex check` on it, docs/ref/math.md and the library reference.

   *Done in step 3:* the class as described, with `bit_length`,
   `to_java` and `from_java` added, and the functions `is_integer_text`
   and `is_java_big_integer` that the preconditions of `from_string` and
   `from_java` use. Nex has no private constructors, so `from_java` is
   public, guarded by its precondition. `compare` takes only a
   `Big_Integer`, since the type checker rejects comparing one with an
   `Integer` anyway. `power` requires a result of at most a million bits,
   the limit a power in a contract has. `nex check --allow-effects` finds
   no failures in it (it calls no routine that runs Java code without
   `--allow-effects`). Four bugs it exposed were fixed: a class interned
   by path could not read another object's private field (both the type
   checker and the compiler compared its qualified name with its bare
   one); inside `with "java"`, the interpreter treated a Java
   `BigInteger` as an Integer; the compiler typed an aliased `^` as
   `Real`; and `nex check` crashed on a field past a long, or holding
   `Integer.MIN`.
4. **`Big_Integer` in `nex verify`** (optional). Follow it as a Z3
   integer, so a routine computing with one can be proved.

   *Done in step 4:* the type checker gives the library's class (interned
   as `math/Big_Integer`, so its qualified name is `math.Big_Integer`) the
   kind `:big`, a Z3 integer, but not as an array's element; a class of
   that name of the program's own stays an object. nex.prove translates
   each feature as what it computes (`gcd` and `bit_length` by their
   postconditions only), the operators that stand for them, and
   `from_integer` and `from_string`. A feature's precondition is an
   obligation of the calling routine, and its call is left out of the
   call sites, but for `from_java`'s, which asks what a Java object is;
   top-level calls stay call sites. The size of a power is shown only for
   a known base and exponent, a base of -1, 0 or 1, or an exponent of 0:
   `bit_length` has no Z3 term. A run that confirms a failure makes a
   `Big_Integer` parameter from Z3's digits, and counts a precondition
   violation of the feature at that call, or at the operator (the
   interpreter now notes an aliased operator's failure as the operator's).
   Three bugs it exposed were fixed: the library's Java code was taken to
   change anything (now exempt, in the type checker's effects and in
   nex check's, by nex.intern/effect-free-library?), which made array
   proofs fail in any program that interned it and kept `nex check` from
   calling routines that used it; and a free function of an interned file
   was checked as the entry file's (its class lacked the function's
   :source-file), so nex verify proved it and checked its calls. A
   precondition about Big_Integers is still left unknown at a call: the
   call-site check (smt.clj) takes only constants and names as arguments,
   and knows no facts of a Big_Integer.

## Testing plan

- **Agreement with exact arithmetic.** Random expressions over `Integer`
  variables and literals near the limits, used as `require`, `ensure`,
  invariant, variant and `assert`, compared with the same expression
  computed with Clojure's unbounded integers, on both backends.
- **No change where nothing overflows.** The same expressions, where no
  operation overflows, give the same answer as on `main`.
- **A `fn` in a clause.** Its body is exact when `all` or `any` calls it,
  and when a call stored it and calls it later; a `fn` written in code is
  not.
- **Narrowing.** A large value given to a call, used as a feature's target,
  put in a collection, used as a bound of `|..|`, or assigned in a `fn`'s
  body, raises
  `Arithmetic_Overflow`, on both backends, with the same message.
- **Code is unchanged.** A body's overflow still raises; the full suite
  passes.
- **`nex verify`.** Every proof still holds when checked by running the
  routine for each input in small ranges (the existing harness). Planted
  bugs: an obligation left in a clause, a narrowing obligation dropped, an
  operation in a body treated as exact.
- **Speed.** Contract checking on a routine with arithmetic-free clauses,
  and on one with arithmetic, compiled and interpreted, against `main`.
