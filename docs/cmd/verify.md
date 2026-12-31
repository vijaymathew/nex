# Verifying Contracts

```text
nex verify FILE [options]
```

**Experimental.** This is part of the work described in
[Static contracts](../proposals/static-contracts.md). What it can prove will
grow, and its report may change.

Shows, for every input and without running the program, which calls in
`FILE` meet their callee's precondition, and which routines keep their own
contracts and raise nothing on the way, such as an overflow. Where
[`nex check`](check.md) runs the code to look for a failing example,
`nex verify` reads it and shows that there is none.

```nex
function percent(part, whole: Integer): Integer
require
  whole_positive: whole > 0
do
  result := part * 100 / whole
end

function pick(items: Array[Integer], i: Integer): Integer
require
  in_range: i < items.length
do
  result := items.get(i)
end

function report(items: Array[Integer], total, count, i: Integer)
do
  print(percent(total, count))
  if count > 0 then
    print(percent(total, count))
  end
  print(pick(items, i))
end
```

```text
$ nex verify report.nex
report.nex: 3 calls with preconditions
  proved   1
  failed   1
  unknown  1

  line 17   percent(total, count)  FAILED  whole_positive: whole > 0
            whole is count, which can be any Integer here; Z3 finds it fails when count is -992, and report([], 0, -992, 0) breaks it

  line 21   pick(items, i)         in_range: i < items.length
            nothing here shows that i < items.length holds; an `if` or a `require` that checks it would prove the call; Z3 finds it fails when i is 0, items.length is 0; report([], 0, 0, 0) stops first on another failure: Precondition violation: whole_positive

A proof assumes that the routine making the call was itself called with
its precondition met, and that a routine a precondition calls meets its
postcondition. Both are checked when the program runs, but not under
--skip-contracts.

report.nex: 2 routines, 3 obligations
  proved   1
  failed   2

  percent, line 1
    line 5    FAILED  `part * 100` fits in an Integer
              percent(92233720368547759, 1) breaks it

  pick, line 8
    line 12   FAILED  `items.get(i)` is within the array
              pick([], -1) breaks it
```

The first part is about [calls](#what-it-proves), and the second about the
[routines](#proving-routines) themselves, which needs [Z3](#z3). `pick`
fails because its precondition allows a negative `i`.

To see it at work, start with [Try it](#try-it). The rest of this page says
in detail what `nex verify` can prove.

## Try it

Each program below is complete. Save it under the name given, and run `nex
verify` on it. The first run downloads Z3, once (see [Where Z3 comes
from](#where-z3-comes-from)).

### An overflow nobody spots

`middle.nex` finds the point halfway between two positions, as a binary
search does:

```nex
function middle(low, high: Integer): Integer
require
  ordered: 0 <= low and low <= high
do
  result := (low + high) / 2
ensure
  between: low <= result and result <= high
end
```

```text
$ nex verify middle.nex
middle.nex: 0 calls with preconditions
  proved   0

middle.nex: 1 routine, 3 obligations
  proved   2
  failed   1

  middle, line 1
    line 5    FAILED  `low + high` fits in an Integer
              middle(9223372036854775807, 9223372036854775807) breaks it
```

An *obligation* is something that must be true for the routine to work.
This one has three: that `low + high` fits in an `Integer`, and the two
halves of the work after it, the division and the postcondition. The last
two are proved. The first fails, and the report gives a call that shows it.
Few tests would try numbers that large.

Add half the distance instead, and everything is proved:

```nex
  result := low + (high - low) / 2
```

```text
middle.nex: 1 routine, 4 obligations
  proved   4
```

### A precondition nobody wrote

`clamp.nex` keeps a number within bounds:

```nex
function clamp(x, low, high: Integer): Integer
do
  if x < low then
    result := low
  elseif x > high then
    result := high
  else
    result := x
  end
ensure
  in_range: low <= result and result <= high
end
```

The code is what most people would write, and the report still finds a call
that breaks the promise:

```text
  clamp, line 1
    line 11   FAILED  in_range: low <= result and result <= high
              clamp(-1, 0, -1) breaks it
```

The bounds are the wrong way round: nothing is both at least 0 and at most
-1. The routine cannot keep its promise for such a call, so it should not
accept one. Say so, and it is proved:

```nex
function clamp(x, low, high: Integer): Integer
require
  ordered: low <= high
do
```

### A call that may break a rule

`scores.nex` runs, and prints `"Ada: 91"`. But is every call of `best` safe?

```nex
function best(scores: Array[Integer]): Integer
require
  not_empty: scores.length > 0
do
  result := scores.get(0)
  across scores as s do
    result := result.max(s)
  end
end

function report(name: String, scores: Array[Integer])
do
  let top := best(scores)
  print(name + ": " + top.to_string)
end

report("Ada", [72, 91])
```

```text
$ nex verify scores.nex
scores.nex: 1 call with preconditions
  proved   0
  failed   1

  line 13   best(scores)  FAILED  not_empty: scores.length > 0
            nothing here shows that scores.length > 0 holds; an `if` or a `require` that checks it would prove the call; Z3 finds it fails when scores.length is 0, and report("", []) breaks it

scores.nex: 1 routine, 1 obligation
  proved   1

  best, line 1
    line 6: this loop has no invariant, so after it nothing is known of result but that `until` holds
```

`report` can be called with no scores, and `best` cannot. Z3 finds that
an empty array breaks the call, and `nex verify` makes sure before it calls
it failed: it runs `report("", [])`, which stops at the call of `best`
(see [Running what Z3 finds](#running-what-z3-finds)). That `report`
prints does not stop it being run, and what a run prints is not shown. The
reason also says what would settle it.
The note on `best`'s loop is harmless here, since `best` promises nothing
of its result (see [Loops](#loops)). Check first, and the call is proved:

```nex
  if scores.length > 0 then
    let top := best(scores)
    print(name + ": " + top.to_string)
  end
```

### A key that may be missing

`stock.nex` takes some of an item, or as many as there are:

```nex
function take(stock: Map[String, Integer], item: String, wanted: Integer): Integer
require
  wanted_some: wanted > 0
do
  result := wanted.min(stock.get(item))
ensure
  no_more: result <= wanted
end
```

```text
  take, line 1
    line 5    `stock.get(item)` gets a key the map holds
              Z3 finds it fails when item is "", wanted is 1; take has a parameter of a type nex verify does not run
```

Nothing says the map holds `item`, and `get` raises when it does not. With
a check, both obligations are proved:

```nex
  if stock.contains_key(item) then
    result := wanted.min(stock.get(item))
  end
```

### A class that must stay valid

An `Account` promises, in its invariant, never to be overdrawn:

```nex
class Account
  create
    make(opening: Integer)
    require
      not_negative: opening >= 0
    do
      balance := opening
    end
  feature
    balance: Integer
    withdraw(amount: Integer)
    require
      positive: amount > 0
    do
      balance := balance - amount
    ensure
      taken: balance = old balance - amount
    end
  invariant
    never_overdrawn: balance >= 0
end
```

```text
  withdraw (Account), line 11
    line 20   invariant never_overdrawn: balance >= 0, where it ends
              Z3 finds it fails when amount is 1, balance is 0
```

The constructor keeps the invariant, but `withdraw` does not: nothing stops
it taking 1 from an empty account. The missing rule belongs in its
precondition, and with it all four obligations are proved:

```nex
    require
      positive: amount > 0
      enough: amount <= balance
```

### A loop and its invariant

A loop may run any number of times, so a proof needs to know what stays
true from one pass to the next. That is its invariant. Without one, little
is known after the loop:

```nex
function contains(items: Array[Integer], target: Integer): Boolean
do
  from
    let i := 0
  until
    i = items.length or result
  do
    result := items.get(i) = target
    i := i + 1
  end
ensure
  found: result implies across items as x some x = target end
  absent: not result implies across items as x all x /= target end
end
```

```text
  contains, line 1
    line 8    `items.get(i)` is within the array
              it depends on `i` after some passes of the loop at line 3, which has no invariant: add one that says what each pass keeps true
    line 12   found: result implies across items as x some x = target end
              it depends on `result` after some passes of the loop at line 3, which has no invariant: add one that says what each pass keeps true
    line 13   absent: not result implies across items as x all x /= target end
              it depends on `result` after some passes of the loop at line 3, which has no invariant: add one that says what each pass keeps true
    line 3: this loop has no invariant, so after it nothing is known of result but that `until` holds
    line 3: this loop has no variant, so nothing shows it ends
```

Say what each pass keeps true, for the positions already looked at, and
what gets smaller:

```nex
function contains(items: Array[Integer], target: Integer): Boolean
do
  from
    let i := 0
  invariant
    in_range: 0 <= i and i <= items.length
    seen: result implies across 0 |..| i - 1 as k some items.get(k) = target end
    not_seen: not result implies across 0 |..| i - 1 as k all items.get(k) /= target end
  variant
    items.length - i
  until
    i = items.length or result
  do
    result := items.get(i) = target
    i := i + 1
  end
ensure
  found: result implies across items as x some x = target end
  absent: not result implies across items as x all x /= target end
end
```

All 21 obligations are proved: the search is right for every array and
every target, and it always ends. For a loop over every element, `across
... after` is often shorter:

```nex
function largest(items: Array[Integer]): Integer
require
  not_empty: items.length > 0
do
  result := items.get(0)
  across items as item after seen
  invariant
    so_far: across seen as x all x <= result end
  do
    if item > result then
      result := item
    end
  end
ensure
  upper: across items as x all x <= result end
end
```

### A recursion that must end

A `variant` says what gets smaller at each recursive call:

```nex
function gcd(a, b: Integer): Integer
require
  positive: a > 0 and b >= 0
variant
  b
do
  if b = 0 then
    result := a
  else
    result := gcd(b, a % b)
  end
ensure
  positive: result > 0
end
```

Everything here is proved, so `gcd` ends for every call its precondition
allows. Now swap the arguments of the recursive call, a slip that is easy
to make: `gcd(a % b, b)`. The report shows both things it breaks:

```text
gcd.nex: 1 call with preconditions
  proved   0
  failed   1

  line 10   gcd(a % b, b)  FAILED  positive: a > 0 and b >= 0
            a is a % b, which is from 0 to 9223372036854775806 here; b is 1 or more here; Z3 finds it fails when a is 1000, b is 1000, and gcd(1000, 1000) breaks it

gcd.nex: 1 routine, 3 obligations
  proved   2
  failed   1

  gcd, line 1
    line 10   FAILED  the recursion ends: `gcd(a % b, b)` makes the variant of gcd smaller, and not below 0
              gcd(999, 1000) breaks it
```

### Checking code an assistant wrote

A contract is a good way to say what you want from an AI assistant, and
`nex verify` a quick way to find out whether you got it:

1. Write the header and the contract yourself, or read them closely if you
   did not. A proof is only as good as the contract: `clamp` would also be
   proved if it always returned `low`.
2. Let the assistant write the body.
3. Run `nex verify --strict FILE`, and give the assistant the report. It
   names the line, the clause and, where there is one, a call that breaks
   it, which is more to go on than "it does not work".
4. Repeat until the command ends with status 0.

Keep an eye on the contract while this goes on. An assistant can make a
report clean by weakening the `ensure` or by asking for more in the
`require`, so a change to either is yours to approve. [`nex
contracts`](contracts.md) shows each one.
[`nex-repair`](../../tools/nex-repair/README.md) does all of this with
a model, and asks you about each such change.

`--strict` counts what is unknown as well as what failed, and any
[gap](#gaps) in a proof, which makes the command fit for a build script. A
program that gives the report to the assistant can read it as data, with
[`--json`](#the-report-as-json). For what stays unknown, use [`nex
check`](check.md) and tests.

## What it proves

Each call of a routine with a `require` is checked against it. A call is:

- **proved** when every clause of the precondition holds for every value
  its arguments may have there;
- **failed** when one clause holds for none of them, so the call always
  fails, or when Z3 finds values that break it and running the routine
  the call is in with them breaks it at this call (see [Running what Z3
  finds](#running-what-z3-finds));
- **unknown** otherwise. Each clause not proved is listed, with the reason.

What is known of an argument comes from the code around the call:

- the routine's own `require`;
- the conditions of `if`, `elseif` and `when`, and the left side of `and`
  and `implies`: `if b /= 0 then` proves a call that requires `b /= 0`;
- a guard: after `if n <= 0 then raise "..." end`, `n` is positive;
- a loop: its body runs only while the `until` condition is false, and the
  code after it knows the condition is true;
- a refinement type: a `q: Quantity` (`Integer where n: n > 0`) is positive;
- the value a `let` or an assignment gave a variable: after `let size :=
  10`, `size` is 10.

The same holds for a `String`: what is known of one is its value, when it
is one of a few, or else its length, and the values it cannot be. So
inside `if name /= "" then`, a call requiring `name.length > 0` is proved,
and so is one requiring `s.length >= 3` given `t + "!!!"`, whatever `t`
is. Lengths are counted in characters, as `length` counts them.

A `Real` is known as the numbers it may be between, and whether it may be
`NaN`. Every comparison with `NaN` is false, so a comparison that holds
rules `NaN` out, and one that fails does not: inside `if x > 0.0 then`, a
call requiring `x >= 0.0` is proved, but inside `if not (x < 0.0) then`
it is unknown, since `x` may be `NaN` there. Arithmetic follows the
doubles: `x - 1.0` of an `x` above 1.0 is positive, a divisor that may be
zero gives an infinity or `NaN`, and nothing raises.

A condition the code has already checked is known too. Inside `if
is_cell_name(name) then`, a call that requires `is_cell_name(name)` is
proved, and inside `if g.has_node(n) then`, a call `g.degree(n)` whose
method requires `has_node(n)` is proved. A quantifier counts as the same
condition whatever its variable is named: inside `if across a as v all v
> 0 end then`, a call that requires `across xs as x all x > 0 end` of `a`
is proved. A method's precondition is read
on the object the method is called on. A checked condition stops being
known where a variable it reads is assigned, and, when it reads objects,
fields or top-level variables, wherever something may change:

- an assignment to a field or a top-level variable;
- a call of a routine that may change something, itself or through the
  routines it calls, including any redefinition in an heir. Changing a
  collection that the routine made itself does not count;
- a command of a built-in collection, such as `add`, `put` or `remove`;
- a call of a function value, or of a feature added by `extend`.

This is coarse: a change to any object stops every condition on objects,
even one about another object. Code in a loop, or in a block that can
`retry`, may run again, so a change later in it counts too. A program
that starts tasks keeps no conditions on objects, since a task may change
an object at any time.

A condition that reads only numbers, characters, Booleans and strings
stops being known only where a variable it reads is assigned, so long as
the functions it calls are pure. A function is pure when it reads no
top-level variable, calls no routine of a class, no feature added by
`extend` and no function value it was given, does not start tasks or call
Java, and calls only pure functions, so that it gives the same answer each
time for the same values.

`nex verify` relies on `equals`, `hash`, `compare` and `to_string`
changing nothing, since collections, `print` and `+` call them where no
call shows. It checks every one in the program, and when one may change
something, it keeps no conditions on objects.

The compiler uses the same facts to reject a call that can never meet its
precondition, except for the last item, a `let`'s value, and for checked
conditions. A `let`'s value is left out so that a program can still put a
bad value in a variable to show a precondition failing when it runs.
`nex verify` reports such a call as failed. So far the values of variables
are followed only for `Integer`, `Boolean`, `String` and `Real`.

In the example above, the second call to `percent` is proved, since
`count` is 1 or more inside the `if`.

A call no state can reach, such as one inside `if n > 10 and n < 5`, is
proved, and `--all` shows it as never reached.

## Z3

What the values and conditions above do not prove, `nex verify` asks
[Z3](https://github.com/Z3Prover/z3), a solver, when it finds one. Z3 can
relate one variable to another, which the values alone cannot: inside `if
a < b then`, a call requiring `low <= high` of `span(a, b)` is proved,
and so is `span(other.length, name.length)` inside `if name.length >
other.length then`. A call Z3 proves is listed by `--all` as *proved by
Z3*.

Z3 is given what is known at the call: the values of the variables and
the conditions checked there, as above. It must also show that checking
the precondition raises nothing: that no divisor is 0, and that a value
used as an `Integer`, such as an argument, fits in one. Arithmetic in a
contract does not overflow (see [Arithmetic in
contracts](../md/SYNTAX.md#arithmetic-in-contracts)), so `a + b <=
Integer.MAX` is no obligation. A condition with a part it cannot be given is not asked; a
known condition with one is left out of what Z3 is told.

Z3 reads the precondition at the call, with each parameter replaced by
its argument. An argument that is a name or a constant is read as it is,
whatever its type, so a condition checked about it counts. In a routine
that requires `lo < hi and hi <= s.length`, the call `part(s, lo + 1,
hi)` of a routine that requires `lo <= hi and hi <= s.length` is proved:
`hi <= s.length` is known of the same `s`. Any other argument was
evaluated once, before the precondition, so nothing known of the
expression is known of it: `part(make(hi), lo + 1, hi)` is not proved by
a check of `hi <= make(hi).length`.

A call in the precondition that `nex verify` does not otherwise follow,
such as `b.size`, `s.length` or `weight(k)`, is a value Z3 does not
know, but the same call of the same values is one value. So what the code
checked of it counts, whatever form the check takes: inside `if b.size > 3
then`, the call `take(b, 3)` of a routine that requires `n <= b.size` is
proved. What was checked counts only while it still holds, as above: a
check of `b.size` stops counting where `b` may change. And an object is
known only by its name, so a check of `a.size` says nothing of `b.size`:
`a` and `b` may be two objects.

Such a call must give an `Integer`, a `Boolean`, a `String` or an object,
not a value that may be `nil`. It must change nothing and read nothing
outside the program, and a free function must be pure, so that each call
gives one answer. Checking the precondition runs it, which must raise
nothing. A field or a constant never raises, nor do `length` or `size`,
`is_empty`, `contains` and `contains_key` of a collection, nor a call that a condition
still holding here already made. Any other routine is taken to raise
nothing when its own precondition holds, and Z3 must show that it does.
Only that one level is read: a call in that precondition must be one of
those that never raise, or have no precondition of its own. When
evaluating the call's target or arguments may change something, Z3 is not
asked about any of this.

A collection's `length` (an `Array`'s) or `size` (a `Map`'s or a `Set`'s)
is never below 0, and `is_empty` is a length of 0, so a call
`part(s, 0, s.length)` of a routine that requires `0 <= lo and lo <= hi and
hi <= s.length` is proved. An array, set or map literal of constants and
names is read into the precondition as it is: an array literal's length
and elements are known, so `part([1, 2, 3, 4, 5], 0, 3)` is proved. A set
or map literal's size is at most its number of elements or entries, since
they may repeat, and at least 1 when it has any. `get` of an `Array` is a
value Z3 does not know, and Z3 must show that the position is within the
array.

An argument that is an expression, of a parameter that is an `Integer`,
a `Boolean`, a `String` or a `Real`, is read into the precondition too,
as `s.length` above. When it reads something that may change, it is read
again when the precondition is, so only where evaluating the call's
target and arguments changes nothing.

What a routine's postcondition says of its result is known of each call
of it, where its precondition holds: a query `count` that ensures `result >= 0`
proves a call that requires `0 <= b.count`, and `v2.decide(tier,
risk)`, whose postcondition lists the three strings it may return,
proves a call that requires `value /= ""`. Only the routine's own
postcondition is used, not one it inherits, and a clause that reads `old`
or says something of an object result is left out. This relies on the
postcondition holding, which is checked when the program runs, but not
under `--skip-contracts`.

When Z3 finds values that break the precondition, the reason names a
call's value as it is written: *Z3 finds it fails when b.size is 2*. When
the call is in a function with an `Array` parameter, the run that checks
those values (see [Running what Z3 finds](#running-what-z3-finds)) is
given the array Z3 found.

When Z3 finds values for which the call fails, the reason says so:
*Z3 finds it fails when a is 5, b is 3*. Such values may be impossible in
practice, when something that rules them out is not known at the call. So
`nex verify` runs the code with them before it calls anything failed: see
[Running what Z3 finds](#running-what-z3-finds).

`nex verify` looks for Z3 in this order: the path in the `NEX_Z3`
variable; the copy Nex installs, in `~/.nex/z3/bin`; `z3` on the `PATH`.
Without it, only the values and conditions are used, and the report says
so. Each question has a limit on Z3's count of its own work, not on time,
so that a slow machine gets the same answers as a fast one. The limit is
smaller for a question about a `String`'s features beyond its length:
Z3 can spend a minute on one it cannot answer. It is smaller too, though
less so, for one that converts between `Integer`s and `String`s. A
question about `Real`s has the full limit, whatever else it is about,
unless it is also about every element of something (`all`, `any`).

Z3 itself crashes now and then. What it had not answered by then is asked
again, so a crash changes nothing in the report, unless Z3 crashes on the
same question twice. The report then says *Z3 crashed on it, twice, and
gave no answer*.

### Calls in a routine

A call that is still unknown is asked once more, where the proof of the
routine it is in reaches it (see [Proving routines](#proving-routines)).
That proof knows more than what was checked before the call: the class
invariant of `this` and of the objects passed in, the postconditions of the
calls before it, and what each assignment did.

```nex
class Tank
create
  make(litres: Integer)
  require
    fits: 0 <= litres and litres <= CAPACITY
  do
    level := litres
  ensure
    filled: level = litres
  end
feature
  CAPACITY = 500
  level: Integer

  half(): Tank
  do
    result := create Tank.make(level / 2)
  end
invariant
  in_range: 0 <= level and level <= CAPACITY
end
```

Nothing in `half` checks `level`, but the invariant says it is from 0 to
500, so `level / 2` fits, and the call is proved. In a program's own
statements, outside any routine, there is no such proof, and a call is
judged only by what is checked before it. The same goes for a call inside a
`fn`, or in a statement `nex verify` does not follow yet.

### Where Z3 comes from

Nex uses one release of Z3, 5.5.0, so that everyone gets the same answers.
The installers download it, and so does `nex verify` the first time it
runs, unless `NEX_Z3` names a Z3 or `--no-z3` is given:

```text
$ nex verify report.nex
Getting Z3 5.5.0 for nex verify (40 MB, once)...
Installed Z3 in /home/ada/.nex/z3
report.nex: 3 calls with preconditions
...
```

The download is checked against a checksum that Nex holds, and is not used
if it does not match. It goes in `~/.nex/z3`, with Z3's license. `nex
verify --install-z3` downloads it and does nothing else.

There is a build of Z3 for Linux (x64 with glibc 2.27 or later, arm64 with
glibc 2.38 or later), macOS 13 or later, and Windows, on x64 and arm64. On
other systems, such as Alpine Linux, which uses musl, `nex verify` says so
and uses only values and conditions. Install Z3 another way there, such as
`apk add z3`, and `nex verify` finds it on the `PATH`.

When the Z3 used is not 5.5.0, the report ends by saying so, since
another version may prove more or less.

### How Z3 proves it

[examples/tiny_prover](../../examples/tiny_prover/README.md) builds a
small verifier and solver in Nex, step by step, with a tutorial: how a
routine becomes one question per obligation, and how a solver (clauses,
CDCL, and theories of equality and arithmetic) shows that a question has
no answer, or finds the values that break the routine.

## Proving routines

With Z3, `nex verify` also checks the body of each routine against its
contract, for every input its precondition allows. Each of these is an
*obligation*:

- each operation that may raise: an `Integer` result that does not fit in
  64 bits (`abs` of the least `Integer` among them; in a contract, only one
  used as an `Integer`, such as an argument), a division by 0, `MIN / -1`
  (in code), a negative exponent given to `^`, a position given to
  `char_at` or `substring` that is outside the string, and one given to an
  array's `get`, `set`, `add_at` or `remove` that is outside the array.
  Each is an obligation even where a part of it is something `nex verify`
  does not follow, as in `100 / r.to_real.round`: it is then unknown, with
  that part as the reason, unless running the routine shows it failing.
  A power's obligation is that its exponent is at most the greatest that
  fits (see [Powers](#powers)). In a contract, a power fits when it has
  at most a million bits, and the obligation says so;
- each `assert`;
- each clause of the `ensure`, where the body ends. Its arithmetic does not
  overflow, but a value it uses as an `Integer`, such as an argument, must
  fit in one.

```text
report.nex: 3 routines, 4 obligations
  proved   2
  failed   1
  unknown  1

  average, line 1
    line 3    FAILED  `a + b` fits in an Integer
              average(1, 9223372036854775807) breaks it

  safe_name, line 15
    line 21   named: result /= ""
              it depends on `name.to_upper`, which nex verify does not follow yet
```

What is known at each obligation is the precondition, the `if` tests that
lead to it, and what the code before it does. After `if n < 0 then raise
"..." end`, `n` is not negative. A call of a function is judged by its
contract: where the call runs, its `require` held and its `ensure` holds,
since both are checked when the program runs. So a proof assumes contracts
are checked, which is not so under `--skip-contracts`. A recursive call is
judged the same way: the proof says the result is right *if* the routine
returns. That it does return is shown by its variant (see
[Recursion](#recursion)).

A routine is proved when each of its parameters is an `Integer`, a
`Boolean`, a `String`, a `Char`, a `Real`, an `Array` of one of these, a
[`Big_Integer`](#big-integers), or an object of one of the program's
classes (see [Objects](#objects)), and it has no `rescue`. What `nex verify` does not follow yet is reported instead of
guessed at:

- a field of a type not followed, or a feature call other than these: of
  a `String`, `length`, `index_of`, `contains`, `starts_with`,
  `ends_with`, `substring`, `char_at`, `trim`, `to_integer` and
  `to_string`; of an `Integer`, `to_string`, `to_integer`, `to_real`,
  `abs`, `min`, `max`, `can_add`, `can_subtract` and `can_multiply`; of a
  `Real`, those under [Reals](#reals); of a
  `Char`, `to_string` and `to_integer`; of a `Boolean`, `to_string`; and
  of an array (see [Arrays](#arrays)). The reason names it;
- a block with a `rescue`: what it asks is not checked, and what it
  assigns is not known after it.

`length`, `index_of`, `substring` and `char_at` count characters, as Nex
does, even one such as 😀 that Java holds as two. `Char`s are compared by
their code, as Nex compares them.

```nex
function first_word(text: String): String
  require
    has_space: text.contains(" ")
  do
    result := text.substring(0, text.index_of(" "))
  ensure
    shorter: result.length < text.length
    prefix: text.starts_with(result)
  end
```

Here the call of `substring` is proved to be within `text`, and both
postconditions hold. Without `has_space`, `index_of` may give -1, and
`nex verify` runs `first_word("")`, which raises.

`to_string` of an `Integer` is its digits, with a `-` before them when it
is negative. So `label`, in the file the report above is of, is proved:

```nex
function label(n: Integer): String
  require
    small: n >= 0 and n < 1000
  do
    result := "#" + n.to_string
  ensure
    short: result.length <= 4
  end
```

`trim` removes what Nex removes: every character Java counts
as whitespace, not only spaces. `to_integer` of a `String` is known when
the string is digits, with or without a `-` before them, whose value fits
in an `Integer`. Nex parses more than that (`1_000`, `0x1f`, spaces around
the number), but what those give is not followed. A string that is no
number makes `to_integer` raise, and that is the one raise that is not an
obligation: Nex has no way to test a string first, so no precondition could
meet it, and the string is most often input. Nex itself does not parse
`"-9223372036854775808"`, the least `Integer`: it reads the digits after
the `-` first, and as a positive number they are too large. So `n.to_string.to_integer = n` is not
proved for every `n`. Where `n` is known to be small, as in `-1000 < n and
n < 1000`, it is; over the whole range of `Integer`, Z3 gives up.

Every proof is checked by the tests against running the routine for each
input in small ranges.

### Reals

A `Real` is followed as the double it is, with each operation rounding as
the runtime's does, so nothing is proved that holds of real numbers but
not of doubles: `x = x` is false when `x` is `NaN`, and `(a + b) - b = a`
is not proved. `+ - * /`, negation, the comparisons, `abs`, `min`, `max`
and `sqrt` are followed, and an `Integer` with a `Real`, or `to_real` of
one, is its double. The other features of a `Real` give a double nothing
is known of. Nothing on a `Real` raises but `round`, `floor`, `ceiling`
and `truncate`, which raise for `NaN`, the infinities and a value with no
`Integer`; each is an obligation.

```nex
function half(x: Real): Integer
  require
    small: x >= 0.0 and x <= 1000.0
  do
    result := (x / 2.0).round
  end
```

Here `round` is proved to have a value. Without `small`, the obligation
fails: Z3 finds a double too large for an `Integer`, such as
`1.1235582092889474E307`, and running `half` with it raises.

A run with a `Real` Z3 found writes it as the double it is: `NaN` as
`(0.0 / 0.0)`, and the infinities as `(1.0 / 0.0)` and `(-1.0 / 0.0)`.
Z3 decides comparisons and sums quickly, but often gives up on a product
or a quotient of two values; a map with `Real` keys and a set of `Real`s
are not followed. In a call's precondition, a `Real` is still decided only
by what is known of its range (see [What it proves](#what-it-proves)).

### Powers

`b ^ e` is followed whatever its exponent. With a base written out, as in
`2 ^ n`, its value is known for each exponent that fits, and so is that it
is 1 for an exponent of 0, `b` times the power before for the others, and,
for a base above 1, more than its exponent and larger for a larger one. It
fits in an `Integer` exactly when the exponent is at most the greatest
that does: 62 for `2`, 63 for `-2`, 18 for `10`. A base of `-1`, `0` or
`1` always fits. With an exponent written out, up to 8, it is a product:
`x ^ 3` is `x * x * x`. With neither, it is the base times the power
before, as far as an exponent of 8.

So a bound such as `2 ^ n` can be written in a contract, where it is
exact, and proved by induction:

```nex
function fib(n: Integer): Integer
require
  natural: n >= 0 and n <= 63
variant
  n
do
  if n < 2 then
    result := n
  else
    result := fib(n - 2) + fib(n - 1)
  end
ensure
  bounded: 0 <= result and result <= 2 ^ n
end
```

Every obligation is proved: the two recursive calls give at most
`2 ^ (n - 2) + 2 ^ (n - 1)`, which is at most `2 ^ n`, and for `n` up to
63 it fits. Without `bounded`, the sum in the body is unknown, since
nothing says what `fib` returns. With it, `fib` can be used as a
definition (see [Functions as definitions](#functions-as-definitions)):
`examples/proofs/fibonacci.nex` proves a loop computes it.

`^` binds as `*` does and groups to the left, so `2 * 2 ^ n` is
`4 ^ n`: write `2 * (2 ^ n)`. In a call's precondition, a power is
still decided only by what is known of its range (see
[What it proves](#what-it-proves)).

### Big integers

A `Big_Integer` of the library (`intern math/Big_Integer`) is followed as
the number it is, with no limit on its size, and each of its features as
what it computes: `+ - * / %` and their names, `negated`, `abs`, `sign`,
`is_zero`, `compare`, `equals`, the comparisons, `fits_integer`,
`to_integer`, `to_real`, `to_string`, `from_integer` and `from_string` to
make one, and the constants `ZERO`, `ONE`, `TWO` and `TEN`. `==`, which
asks for the same object, is not followed. Of `gcd` and `bit_length`, only what their
postconditions say is known.

```nex
intern math/Big_Integer

function factorial(n: Integer): Big_Integer
  require
    not_negative: n >= 0 and n < 1000
  do
    result := create Big_Integer.from_integer(1)
    from
      let i := 1
    invariant
      positive: result.sign > 0
      counted: i >= 1 and i <= n + 1
    variant
      n + 1 - i
    until
      i > n
    do
      result := result * create Big_Integer.from_integer(i)
      i := i + 1
    end
  ensure
    positive: result.sign > 0
  end
```

Here every obligation is proved. A precondition of one of its features is
an obligation of the routine that calls it, as dividing by zero is for an
`Integer`: a divisor that is not zero for `/`, `%`, `quotient` and
`remainder`; a value that fits for `to_integer`; digits for
`from_string`; and, for `^` and `power`, an exponent that is not negative
and a result of at most a million bits. The size of a power is known
only for numbers written out, as in `2 ^ 64`, or a base of `-1`, `0` or
`1`: so, unlike an `Integer`'s, a `Big_Integer`'s `x ^ 2` is unknown, and
`x * x` is the way to write it. Where Z3
finds that one may fail, `nex verify` runs the routine with a
`Big_Integer` made from Z3's number:

```text
  half_of, line 3
    line 5    FAILED  `(create Big_Integer.from_integer(n)) / (create Big_Integer.from_integer(d))` divides by a number other than 0
              half_of(-984, 0) breaks it
```

A class of the program's own called `Big_Integer`, or one interned by its
bare name, is an object like any other. A precondition about
`Big_Integer`s, in a call of a routine that has one, is checked when the
program runs: in the call, `nex verify` leaves it unknown.

### Arrays

An array of `Integer`s, `Boolean`s, `String`s, `Char`s or `Real`s is followed:
its `length`, `is_empty`, `get`, `set`, `add`, `add_at` and `remove`, the
new arrays `reverse`, `clone`, `take`, `drop`, `slice`, `concat` and
`sort` make (what `sort` puts where is not followed), `[a, b]`, and
`create Array.filled`. A `slice` whose start, counted from the end when it
is negative, comes after its end raises, and is checked not to.

```nex
function push(xs: Array[Integer], v: Integer)
  do
    xs.add(v)
  ensure
    longer: xs.length = old xs.length + 1
    last: xs.get(xs.length - 1) = v
  end
```

Both postconditions of `push` are proved, and so is that `xs.get(...)` is
within the array.

An array is shared, not copied: after `let ys := xs`, a change made
through `ys` is seen through `xs`. Two parameters may be one array too,
and `nex verify` takes that into account:

```text
  aliasing, line 31
    line 38   FAILED  still_one: xs.get(0) = 1
              aliasing(xs, xs) where xs is [0] breaks it
```

Here `aliasing` sets `xs.get(0)` to 1 and then `ys.get(0)` to 2, which is
not 1 when `xs` and `ys` are one array. A new array, such as `[1, 2]`, is
none of those there were before it.

A call that may change an array, by its own body or by what it calls,
may change any array: after it, what every array holds and how long it
is are unknown, beyond what the callee's `ensure` says. One that changes
only fields keeps them (see [Objects](#objects)). Whether a call may change something is worked out
as it is for a checked condition on an object (see [What it
proves](#what-it-proves)): `print` and a function that changes nothing do
not. A program that starts tasks may have any array changed at
any time, so there nothing any array holds is known.

`=` on two arrays compares what they hold, which is not followed yet: it
is neither proved nor relied on. When an array parameter is given to a
run, Z3 is asked for one of at most 8 elements.

### Maps and sets

A `Map` whose keys are `Integer`s, `Boolean`s, `String`s or `Char`s, and
whose values are of one of those kinds, an array of them, or an object of
the program, is followed; so is a `Set` of those kinds. Of a map: `size`,
`is_empty`, `contains_key`, `get`, `try_get`, `put` and `set`, `remove`,
`keys`, `values` and `clone`; of a set: `size`, `is_empty`, `contains`,
`add`, `remove`, `union`, `intersection`, `difference`,
`symmetric_difference`, `to_array` and `clone`. So are `{k: v}`, `#{a,
b}`, `create Map[K, V]`, `create Set[T]` and `create Set[T].from_array`.
A map's `get` of a key it does not hold raises, and is checked not to:

```nex
function bump(counts: Map[String, Integer], w: String)
  require
    small: counts.try_get(w, 0) < 1000
  do
    counts.put(w, counts.try_get(w, 0) + 1)
  ensure
    has: counts.contains_key(w)
    one_more: counts.get(w) = old counts.try_get(w, 0) + 1
  end
```

```text
  bump, line 1
    line 5    `counts.try_get(w, 0) + 1` fits in an Integer
              proved by Z3
    line 7    has: counts.contains_key(w)
              proved by Z3
    line 8    `counts.get(w)` gets a key the map holds
              proved by Z3
    ...
```

What `keys`, `values` and `to_array` hold is not followed, only how many
there are. A
map or a set is shared, as an array is: two names may be one map, and a
new one is none of those there were. A call that may change an array, a
map or a set may change any of them. `=` on two maps or sets compares
what they hold, which is not followed.

A function with a map or a set parameter is not run, so Z3's values that
break one of its obligations are not confirmed. One that only makes maps
is: `get` of a key a literal lacks is reported failed.

### Objects

An object of one of the program's own classes is followed, and so is a
routine that takes, returns or makes such objects. An object of a generic
class is followed only in the class's own routines (see [Generic routines
and classes](#generic-routines-and-classes)). `?Account`, an object or `nil`, is
followed too. Each field that holds an `Integer`, a `Boolean`, a `String`,
a `Char`, an array of one of these or another object is known as it is
assigned and read, of `this` and of any other object; so is `old` of one.
A class's constant is its value, `Account.LIMIT` as well as `LIMIT`.

```nex
function richest(a, b: Account): Account
  do
    if a.balance >= b.balance then
      result := a
    else
      result := b
    end
  ensure
    one_of_them: result == a or result == b
    largest: result.balance >= a.balance and result.balance >= b.balance
  end
```

Both postconditions are proved. `==` and `!=` ask whether two names are
one object; `= nil` and `/= nil` whether one is `nil`. `=` between two
objects calls their `equals`, which is not followed. An object that is not
`?` is never `nil`: Nex sees to it that each such field is set before it
is read. A new object, from `create`, is none of those that already exist.

Two names may be one object, as two names may be one array: after
`a.set_balance(1)` and `b.set_balance(2)`, `a.balance` is 2 when `a` and
`b` are one object. Z3's values say so, as in "a and b are the same
object", and give the fields' values, as in "a.balance is 0", or "balance
is 0" for `this`'s. A routine that takes an object is not run with the
values Z3 finds, since they give no object to run it with.

A call of a method is judged by its contract, with `this` the object it is
called on. Its postcondition holds after the call. Its precondition is
known to hold there only when no class redefines the method, since a
redefinition may accept more, and only when the method itself is no
redefinition. For the same reason, a redefinition's own `require` is not
assumed where its body starts. A query that a subclass redeclares as a
field is judged by nothing: reading the field checks no postcondition.
A query that changes nothing, that no class redefines and that redefines
none, is followed into its body, as a pure function is: `p.sum`, whose body is `result := a + b`, is known to be `p.a
+ p.b` without a postcondition saying so.

What each routine may change is worked out from its body, and from what
the routines it calls may change: a field of the object it runs on, a field
of an object passed to it, a field of any object, what the arrays hold, or
anything. A call of a method may run any redefinition of it, so it may
change what any of them may. After a call, only what it may change is
forgotten. After `a.reset`, whose body assigns `balance`, `a.balance` is
unknown, but `b.balance` is kept when `a != b` is known, and every other
field of `a` is kept:

```nex
function other_kept(a, b: Account): Boolean
  require
    apart: a != b
    five: b.balance = 5
  do
    a.reset
    result := true
  ensure
    b_kept: b.balance = 5
  end
```

Without `apart`, `a` and `b` may be one object, and `b_kept` is unknown.
A field of an object held in a field, or in a parameter the routine
assigns, may be any object's. A call-back, or a call `nex verify` cannot
see into, may change anything; a call of a function value, what any `fn` or
function of its type may (see [Function values](#function-values)), and so may a
call on a collection when its elements' `equals`, `hash` or `compare` may
change something. Output, and the commands of a `Map` or a `Set`, change
nothing `nex verify` follows. A statement `nex verify` does not follow
forgets the field it assigns, of every object.

A loop forgets what its body may change, of any object, unless its
invariant says what it holds. A `fn` that assigns a field changes it when
it is called, so a call given one may change anything.

### Values that may be `nil`

A value of a detachable type, `?Integer`, `?Boolean`, `?String`, `?Char` or a
type parameter's `?T`, is `nil` or a value of its type. A proof reads its
value only where Nex lets the program read it: after a check that it is not
`nil`.

```nex
function inc(x: ?Integer): Integer
  do
    if x /= nil and x < 100 then
      result := x + 1
    end
  ensure
    nil_zero: x = nil implies result = 0
  end

function wrap(n: Integer): ?Integer
  do
    if n > 0 then
      result := n
    end
  ensure
    kept: n > 0 implies result = n
    none: n <= 0 implies result = nil
  end
```

Every obligation of both is proved. `x = 5` is false where `x` is `nil`, and
a field or `result` of such a type starts as `nil`. A field `value: ?V` of a
generic class is a `?Integer` in a `Box[Integer]`. Two values of `?T` are
not compared, as two of `T` are not. A routine that takes such a value is
not run to confirm what Z3 finds.

### Generic routines and classes

A generic function, and each routine of a generic class, is proved once, for
every type its type parameters may be. A value of a type parameter `T` is one
nothing is known of, and an `Array[T]` is followed as an `Array[Integer]` is.

```nex
function index_of[T](xs: Array[T], x: T): Integer
  do
    result := -1
    across 0 |..| xs.length - 1 as i
    invariant
      range: -1 <= result and result < xs.length
    do
      if result = -1 and xs.get(i) = x then
        result := i
      end
    end
  ensure
    in_range: -1 <= result and result < xs.length
  end
```

Every obligation of `index_of` is proved. Nothing is known of `=` on `T`,
not even that `x = x`: `T` may be `Real`, and a `NaN` is not equal to
itself. So a postcondition `result = xs.get(0)` after `result := xs.get(0)`
is unknown in a generic routine; `==` on `T` is not followed either.

A call of a generic function is judged by its contract with `T` the type its
arguments give: after `first := first_or(xs, n)` with `xs` an
`Array[Integer]`, its postcondition `result = xs.get(0)` is about
`Integer`s, and `=` is equality. A generic function is never followed into
its body, used as a definition, or run to confirm what Z3 finds.

A generic class's fields of a type parameter are followed in the class's own
routines, as values of `T`. An object of a generic type given type
arguments, such as a parameter `b: Box[Integer]` or `create
Box[Integer].make(5)`, is followed too, and so is a subclass that gives the
parameter a type (`class Int_Box inherit Box[Integer]`): there `value` is an
`Integer`, and a call such as `b.put(7)` is judged by `put`'s contract with
`T` an `Integer`.

```nex
function put_then_read(b: Box[Integer]): Integer
  do
    b.put(7)
    result := b.value * 2
  ensure
    fourteen: result = 14
  end
```

If `put` ensures `value = v`, every obligation of `put_then_read` is proved,
although `put`'s own postcondition is unknown in `Box`, where `=` is on `T`.
`Box[T]` written in `Box`'s own code, or with a generic routine's type
parameters of the same names, is the class itself.

A type parameter constrained by `Comparable`, `T -> Comparable`, can be
ordered with `<` and the others, and nothing is known of what that gives:
a class's `compare` is the program's own code. So a routine such as
`count_less(xs, x)` has its other obligations proved, and a postcondition
that depends on the order, such as "the list stays sorted", stays unknown.

### Function values

A parameter, local, result or field of a function type is followed: a
routine that takes or returns a function is proved. Nothing is known of a
function value, but what a call of it may change: what any `fn` literal or
free function of the program of its type may change, since it may be any of
them. A program is checked whole, so they are all known.

```nex
function map_into(xs: Array[Integer], f: Function(Integer): Integer): Array[Integer]
  do
    result := []
    from
      let i := 0
    invariant
      grown: result.length = i and 0 <= i and i <= xs.length
    variant
      xs.length - i
    until
      i >= xs.length
    do
      result.add(f(xs.get(i)))
      i := i + 1
    end
  ensure
    same: result.length = xs.length
  end
```

Every obligation of `map_into` is proved where no `fn` or function that
takes an `Integer` changes an array: `xs` and `result` are then as the loop
left them after each call of `f`. Where one does, such as a `fn` that adds
to an array it was written with, the invariant is unknown after each pass.
A `fn` written in a routine of a class may change the fields of its object;
a call of a function value may then change that field of any object.

Of what a call of a function value returns nothing is known, and its
precondition is not checked: it is the `fn`'s, which is not known. In a
lemma or ghost code a call of one is an obligation nothing shows, since it
may not return. A built-in feature that calls a function it is given, such
as an array's `map`, may change anything.

### `match`

A `match` on an object is followed clause by clause. Each object is of a
class that never changes, the class it was made of, which is below the type
it is held as. A clause is taken where the object is of the clause's class
or one below it, its guard holds, and no earlier clause was taken.

```nex
function sides_of(s: Shape): Integer
  do
    match s of
      Circle then result := 0
      Square then result := 4
    end
  ensure
    known: result = 0 or result = 4
  end
```

If `Circle` and `Square` are the only classes below `Shape` that are not
deferred, every obligation of `sides_of` is proved. With no `else`, that
some clause is taken is an obligation, "a clause of `match s` is taken":
otherwise Nex raises `No_Matching_Clause`. Over a sealed class with no
guards, the type checker has already made sure of it. A clause naming type
arguments, such as `Ok[Integer, String]`, tests them too, which is not
followed: nothing is known of whether that part holds.

A `match` is not followed when its object is not, when a guard or a
pattern may change something, so that a later clause would start
elsewhere, or when two classes of the program share a name.

### Constructors and class invariants

A constructor is proved too. It starts on a new object, none of those
passed to it, with each field at its type's default: 0, `false`, `""`, a
new empty array, or `nil`; an attached object field has no value until the
constructor gives it one. A call of the parent's constructor,
`Parent.make(...)` or `super.make(...)`, runs it on the object, as its
contract says.

A class's invariant is assumed where Nex checks it, and is an obligation
where Nex checks it next. Nex checks it when `create` makes an object, and
when each qualified call (`a.deposit(5)`, `this.deposit(5)`) starts and
ends; an unqualified call (`deposit(5)`, `super.deposit(5)`,
`Account.deposit(5)`) checks nothing, unless it is made in a `fn`, and no
call checks one while an invariant is being checked. So:

- **Where a constructor ends**, the invariant is an obligation, and so is
  it where a method ends, unless every call of it is unqualified.
- **Where a method starts**, `this`'s invariant is assumed, unless some
  class calls the method unqualified, or an invariant's clause may reach
  it: then it may run while the invariant is broken.
- **Before a qualified call** `a.m(...)`, `a`'s invariant is an
  obligation, and after it, it is assumed. So it is after `create`.
- **Where a routine starts**, the invariant of each object passed to it
  is assumed, as most verifiers do: the one thing assumed that no check
  of Nex's guarantees. In a method that may run while `this`'s does not
  hold, it is assumed of a parameter only where it is not `this`. The
  report notes it: "assumes the invariants of `a`, as passed in".

An object of a class may be of any class below it, whose invariant Nex
checks. So what is an obligation is the invariant of the class and of
each class below it that may run the routine, while what is assumed is
the class's own:

```nex
class Account
  feature
    balance: Integer
    deposit(n: Integer)
      require
        pos: n > 0 and n < 1000 and balance < 1000000
      do
        balance := balance + n
      end
  create
    make
      do
        balance := 0
      end
  invariant
    non_negative: balance >= 0
end
```

Here `make` and `deposit` keep `non_negative`. A class `Capped`, inheriting
from `Account` with the invariant `small: balance < 100`, would make
`small` an obligation where `deposit` ends too, which nothing shows.

A clause with a part `nex verify` does not follow, such as a `String`'s
`to_upper` in `label.to_upper = label`, would be unknown before every qualified call, and
there are many. So it is an obligation only where a routine ends; before
a call it is left unchecked, and the report notes it once for the
routine: "does not check `Tag`'s upper before its calls".
Nothing of it is assumed either, so no proof relies on it.

### `all`, `any` and pure functions

`all` and `any` of an array or a `String`, given a `fn` written in place,
say something of every element, or of some element:

```nex
function none_above(xs: Array[Integer], limit: Integer): Boolean
  do
    result := xs.all(fn (x: Integer): Boolean => x <= limit)
  end
```

The `fn`'s body is followed for an element nothing more is known of, so
that what can raise in it, such as `100 / x`, is checked for every
element. (Nex stops at the first element that decides, so this may ask
more than a run needs.) A `fn` is not followed this way when it has a
contract, when it may change an array, or when what it gives depends on
something worked out as it runs, such as the result of a function with an
`if`; then what `all` or `any` gives is unknown.

A call of a pure function (see [What it proves](#what-it-proves)) is
followed into its body, so what it returns is known, and not only what
its `ensure` says. That is how a postcondition such as
`none_above(xs, result)` is proved: `nex verify` looks inside
`none_above`. A function that calls itself is followed one level down;
where it calls itself again, the call is judged by its contract. What can
raise inside the function is checked in its own proof, not at the call.

A variable that a `fn` written in a routine assigns may change whenever
the `fn` is called, so nowhere in the routine is its value known:

```nex
function counted(xs: Array[Integer]): Integer
  do
    let n := 0
    let ys := xs.map(fn (x: Integer): Integer do n := n + 1 result := x end)
    result := n
  ensure
    zero: result = 0
  end
```

```text
  counted, line 1
    line 7    FAILED  zero: result = 0
              counted([228, -564, -149, 792, -639, -731, -555, -403]) breaks it
```

### Quantifiers

`across S as x all P end` and `across S as x some P end`, over an array,
a `String`, a `Set` or an interval `lo |..| hi`, are Z3's `forall` and
`exists`. As with `all` and `any`, `P` is followed for an element nothing
more is known of, so what can raise in it is checked for every element.
With quantifiers, a loop's invariant can say what the passes so far have
found:

```nex
function first_zero(xs: Array[Integer]): Integer
  require
    has_zero: across xs as x some x = 0 end
  do
    from
      result := 0
    invariant
      in_range: 0 <= result and result < xs.length
      none_before: across 0 |..| result - 1 as k all xs.get(k) /= 0 end
      ahead: across result |..| xs.length - 1 as k some xs.get(k) = 0 end
    until
      xs.get(result) = 0
    do
      result := result + 1
    end
  ensure
    found: xs.get(result) = 0
    first: across 0 |..| result - 1 as k all xs.get(k) /= 0 end
  end
```

```text
$ nex verify first_zero.nex
...
first_zero.nex: 1 routine, 21 obligations
  proved   21

  first_zero, line 1
    line 5: this loop has no variant, so nothing shows it ends
```

A quantifier over a `Map`, a `Cursor` or a class of the program's own is
not followed: what it gives is unknown, though `P` is still followed for
any value of `x`'s type, so what can raise in it is checked. When `x`'s
type is not one `nex verify` follows, such as a `Map_Entry`, the routine
is not proved at all, as for a local of that type.

### Loops

A loop may make any number of passes, so its invariant stands for them.
`nex verify` asks:

- that the invariant holds when the loop starts, and again after a pass
  that starts in any state where it holds and `until` is false;
- that the variant is not negative where a pass starts, and is smaller
  where the next one starts.

After the loop, what the loop assigns is known only through the invariant
and `until`. So the invariant must say what the code after the loop
needs:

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
    until
      left < b
    do
      left := left - b
      result := result + 1
    end
  ensure
    close: result * b <= a and a - result * b < b
  end
```

Every obligation of `quotient` is proved, `left - b` too, since `enough`
holds where a pass starts. When an invariant says too little, the reason
gives the state a pass starts in, which the invariant allows but no real
pass may reach:

```text
    line 19   rest: a - result * b >= 0
              Z3 finds it fails when a is 1000, b is 1; after the loop, result is 9223372036854775807, but quotient(1000, 1) does not break it: the invariant of the loop at line 6 may say too little
```

Here the invariant lacks `left >= 0`, so after the loop it allows a
`result` too large, which the run with those values does not reach.

A loop without an invariant is checked as one whose invariant is `true`,
and noted, with a `from` loop without a variant:

```text
    line 43: this loop has no invariant, so after it nothing is known of i but that `until` holds
    line 43: this loop has no variant, so nothing shows it ends
```

`repeat` and `across` take an invariant too, but no variant. A `repeat`'s
count of passes has no name, so its invariant cannot say how many passes
have been made; the reason shows it as *the count of passes*. Use `from`
when the invariant needs it.

### `across` and `after`

An `across` over an array, a `String` or an interval is followed pass by
pass: the element is the one at the cursor's position, and the loop ends
when that position reaches the end. Over `lo |..| hi`, the element at
position `p` is `lo + p`, and there are `hi - lo + 1` of them, or none. `after` names the elements the body has
finished with, so the invariant can speak of them:

```nex
function positives(xs: Array[Integer]): Integer
  do
    across xs as x after seen
    invariant
      not_more: result <= seen.length
    do
      if x > 0 then
        result := result + 1
      end
    end
  ensure
    at_most: result <= xs.length
  end
```

```text
$ nex verify --all positives.nex
...
  positives, line 1
    line 5    not_more: result <= seen.length, when the loop starts
              proved by Z3
    line 8    `result + 1` fits in an Integer
              proved by Z3
    line 5    not_more: result <= seen.length, after each pass
              proved by Z3
    line 12   at_most: result <= xs.length
              proved by Z3
```

After the loop, `seen` is the whole collection, so `at_most` follows from
`not_more`, and `result + 1` cannot overflow, since `result` is at most
the number of elements seen. `seen` can be used only in the invariant, and is not built
with `--skip-contracts`.

A `Set` of a kind followed is followed the same way, but its elements
come in an order that is not known: each is in the set, each comes once,
and every element comes, so after the loop `seen` holds exactly the set's
elements. A function that counts the elements of `s` this way proves
`result = s.size`.

This holds only when the body changes no array, map or set and does not
call something that may. Otherwise, and for a `Map`, a `Cursor` or a
class of the program's own, only what the invariant says is known, as in
any other loop.

### Recursion

A routine with a `variant` that calls itself, directly or through other
routines that call it back, gets one more obligation at each such call:
the variant the callee is given is at least 0 and less than the one the
caller started with. This is what is checked when the program runs, and
it shows the recursion ends.

```nex
function sum_to(n: Integer): Integer
  require
    natural: n >= 0 and n <= 1000
  variant
    n
  do
    if n > 0 then
      result := n + sum_to(n - 1)
    end
  end

function steps(n: Integer): Integer
  variant
    n
  do
    if n /= 0 then
      result := 1 + steps(n - 1)
    end
  end
```

```text
$ nex verify --all recursion.nex
...
  sum_to, line 1
    line 8    the recursion ends: `sum_to(n - 1)` makes the variant of sum_to smaller, and not below 0
              proved by Z3
  ...
  steps, line 12
    line 17   FAILED  the recursion ends: `steps(n - 1)` makes the variant of steps smaller, and not below 0
              steps(-1) breaks it
```

`steps` has no precondition, so `n` may be negative, and then the variant
goes below 0. A call of a routine outside the caller's cycle is no such
obligation. A routine whose cycle has no variant at all gets none either,
and nothing shows it ends.

### Functions as definitions

A call of a function is judged by its contract. A function that meets
four conditions is also *used as a definition*: Z3 is given what it
computes, for any argument, and unfolds it as far as a proof needs. The
function must:

1. be pure, change no array, return an `Integer`, a `Boolean`, a `Char` or
   a `String`, and take only those and arrays of them;
2. have no loop, so that what it returns is one expression of its
   parameters;
3. end, when it calls itself or is in a cycle of calls: each routine of
   the cycle has a variant, and each such call is proved;
4. have every obligation in it proved.

So a loop can be specified by a recursive function, the way the loop's
meaning is easiest to say:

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

function total(n: Integer): Integer
require
  in_range: 0 <= n and n <= 1000000
do
  result := 0
  from
    let i := 0
  invariant
    counted: 0 <= i and i <= n
    so_far: result = sum_to(i)
  variant
    n - i
  until
    i = n
  do
    i := i + 1
    result := result + i
  end
ensure
  same: result = sum_to(n)
end
```

Every obligation of both is proved (`examples/proofs/sums.nex`). The
`ensure` of `sum_to` is needed: without it, `n + sum_to(n - 1)` might
overflow, so `sum_to` would not meet condition 4. A function's own proof,
and those of its cycle, judge its calls by its contract: that is
induction, sound because the recursion ends. Each condition stops a way of
proving something false: `liar(b)`, which returns `not liar(b)` and has no
variant, would let every claim be proved, and is never used.

The report says, for each function a routine calls, how it was used:

```text
$ nex verify --all examples/proofs/sums.nex
...
  total, line 23
    ...
    uses `sum_to` as a definition
```

and, for a function it could not use, a line that says why, such as
"judges calls of `looped` by its contract only: it has a loop".

A function may read arrays it is passed. Its definition is then of what
the arrays hold too, and each call uses what they hold where it is made:
after `xs.set(0, 5)`, a call of `first_of(xs)` gives 5, and
`old first_of(xs)` gives what `xs` held where the routine started. So a
loop over an array can be specified by a function too
(`examples/proofs/largest.nex`):

```nex
  invariant
    counted: 1 <= i and i <= xs.length
    so_far: result = max_of(xs, i)
  ...
ensure
  largest: result = max_of(xs, xs.length)
```

Z3 unfolds a definition only as far as the lengths it knows: that `add`
leaves what `count_of(xs, n, v)` says the same for every `n` up to the old
length takes induction, which a lemma gives.

### Lemmas

Z3 unfolds a definition a few steps, so it cannot see a fact that holds
for every `n`, such as `2 * sum_to(n) = n * (n + 1)`. A *lemma* states such
a fact and proves it. It is declared at the top level, like a function
with no result, and called as a statement:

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

The proof of `sum_formula` is by induction: its call of itself, for
`n - 1`, gives the fact for `n - 1`, and one unfolding of `sum_to` gives
it for `n`. `triangle` calls the lemma, and its postcondition follows
(`examples/proofs/triangle.nex`). At a call of a lemma, its `require` is
an obligation, and its `ensure` is assumed after the call, where the
`require` holds.

A run never runs a lemma: a call evaluates its arguments and nothing else,
so it costs nothing and the program does what the proofs say it does. As
what a lemma ensures is assumed but never checked, it is proved only when
it also

1. is pure and changes nothing;
2. ends: when it calls itself, or is in a cycle of calls, each routine of
   the cycle has a variant and each such call is proved, and each loop in
   it has a variant;
3. raises nothing: a `raise` in it must be unreachable, and each function
   it calls must be one used as a definition, whose obligations are all
   proved, not one judged by its contract only, which may raise;
4. has every obligation in it proved;
5. assumes no lemma that is not proved, but those of its own cycle, which
   is induction.

A routine that calls a lemma that is not proved says so, and why:

```text
  use_wrong, line 82
    assumes the lemma `wrong`, which is not proved: not every obligation in it is proved
```

and the lemma itself, "is not proved as a lemma: ...". A function whose
proof assumes a lemma that is not proved is not used as a definition.

`lemma` is a keyword only at the start of a declaration, before a name and
`(`: elsewhere it is an ordinary name. `nex check` calls lemmas as tests:
there a lemma keeps its contract, so a call of it checks that what it
states holds there, but still not its body.

### Ghost code

A proof sometimes needs to know something the program does not keep, such
as where the largest element so far was found. A *ghost variable* keeps it
for the proof only:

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

The invariant `known` says the result is the element at `found_at`, from
which `an_element` follows (`examples/proofs/largest_at.nex`). Without
`found_at`, it would need a `some`, which Z3 finds harder to keep.

*Ghost code* is a `let ghost`, an assignment to a ghost variable, a call of
a lemma, an `if` or loop whose condition reads a ghost variable or whose
statements are all ghost, and an invariant clause, assertion or variant
that reads one. A run never runs it: each backend and the REPL leave it
out, so the program does what it does without it. So, as a lemma's body,
ghost code is proved only when it also

1. ends: a ghost loop has a variant, or goes over what an `across` gives;
2. raises nothing;
3. changes nothing but ghost variables;
4. has every obligation in it proved.

A routine whose ghost code is not proved says so, and why:

```text
  raising, line 9
    line 11   `xs.get(99)` is within the array
              Z3 finds it fails when xs is []: it is ghost code, which no run runs to confirm it
    relies on its ghost code, which a run never runs, and which is not proved: not every obligation in it is proved, as at line 11
```

A function whose ghost code is not proved is not used as a definition.
Where a function's body is followed in place of a call, it is followed
without its ghost code, which is what a run of it does.

The type checker keeps ghost values out of the program: code that is not
ghost cannot read a ghost variable, nor be under a condition that reads
one, and only a lemma may be called with one. A ghost variable is declared
only in a routine's body, not at the top level, in the REPL, or in a `fn`.
`ghost` is a keyword only between `let` and a name: `let ghost := 3`
declares a variable named `ghost`.

### Running what Z3 finds

Values Z3 finds that break an obligation may be ones no real call
reaches: an invariant, or a callee's postcondition, may say too little.
So `nex verify` runs the routine with them, as [`nex check`](check.md)
runs a call, on the interpreter. The obligation has **failed** only when
the run breaks it at the very place it is about: that operation
overflows, that clause does not hold, that loop's variant does not
decrease. A call has failed when running the function it is in breaks
its precondition at that call.

```text
report.nex: 1 call with preconditions
  proved   0
  failed   1

  line 12   percent(a, b - a)  FAILED  whole_positive: whole > 0
            whole is b - a, which is 1998 or less here; Z3 finds it fails when a is 0, b is 0, and share(0, 0) breaks it

report.nex: 3 routines, 5 obligations
  proved   3
  failed   2

  percent, line 1
    line 5    FAILED  `part * 100` fits in an Integer
              percent(92233720368547759, 1) breaks it

  total_cents, line 15
    line 19   FAILED  `dollars * 100` fits in an Integer
              total_cents(92321855328997375) breaks it
```

When the run does not break it, the obligation stays unknown, and the
reason says what the run did: it *does not break it* (with a loop, a sign
that the invariant says too little), it *stops first on another failure*,
it *does not meet its own precondition* (one `nex verify` cannot read, so
Z3 did not use it), or it *did not finish within 2 seconds*. Z3 is asked
first for values between -1000 and 1000, so that loops end; only an
overflow needs larger ones.

Only a free function is run, and only one that cannot reach outside the
program, as `nex check` decides it: one that uses `console`, files, the
network, the clock or tasks is not, and neither is a method, which needs
an object Z3's values do not give. The reason then says why it was not
run. One that prints is run, and what it prints is not shown. Nothing is
run without Z3.

## Why a call is unknown

The reason says what to do next:

- *whole is count, which can be any Integer here*: nothing here says enough
  about the argument. A `require` or an `if` that does would prove the call.
- *not a condition nex verify understands*: the precondition uses something
  `nex verify` cannot follow yet. The part it names is what it would need
  to learn.
- *x is an Any, which nex verify does not follow yet*: the condition reads a
  parameter whose type is not `Integer`, `Boolean`, `String`, `Char` or
  `Real`.
- *nothing here shows that is_cell_name(name) holds*: the condition is one
  the code could check first. An `if` or a `require` that checks it would
  prove the call.
- *is_small may not give the same answer twice*: the code checked the
  condition, but a function it calls is not pure, and the reason says why,
  for example that it reads the top-level variable `limit`.
- *Z3 finds it fails when a is 5, b is 3*: Z3 found values, allowed by
  what is known at the call, for which the precondition does not hold.
- *it was checked, but line 36 may have changed it since*: something
  between the check and the call may change an object, and the reason says
  what, for example `it calls Graph.add_node, which calls add on an
  Array`. Checking again after the change would prove the call.

## Method calls

A method call is checked against the precondition of the class it is
called through, its declared type. A redefinition with no `require` keeps
the one it inherits, and that one is used. An override can only accept
more, so a call that meets the declared class's precondition is safe for
every descendant.

For the same reason a method call is never reported as failed. When the
declared class's precondition can never hold, the call is unknown: it
works only if the object's class accepts more.

### Redefined methods

A method that redefines another must keep every postcondition it inherits,
as well as its own, and each is proved:

```nex
class Splitter
feature
  half(n: Integer): Integer
  require
    positive: n > 0
  do
    result := n / 2
  ensure
    smaller: result < n
  end
end

class Generous_Splitter
  inherit Splitter
feature
  half(amount: Integer): Integer
  do
    result := amount
  end
end
```

```text
  half (Generous_Splitter), line 16
    line 16   smaller: result < amount (inherited from Splitter)
              Z3 finds it fails when amount is 1
```

An inherited clause is shown at the line of the redefinition, with the
redefinition's parameter names. Since every redefinition is held to them, a
caller can rely on the postconditions of the declared class, whichever
class the object is of.

There is one exception. Take `class C inherit X, B`, where `X` and `B` both
inherit an `f` from `A` and only `B` redefines it. `C`'s `f` is `A`'s, the
one its first parent has. It was never written to keep what `B`'s promises,
and Nex does not check it against that. So where a `B` may be a `C`,
nothing is known of what `f` returns, and `A`'s `f` may need more than
`B`'s `require` says. When the two are unrelated, each parent having
declared its own `f`, a call through a `B` runs `B`'s, and its contract
holds.

## What is not verified

- Routines and calls in files that `FILE` interns. Verify those files on
  their own.
- Calls through `super`, and calls of a function held in a variable.
- Routines that take or return something `nex verify` does not follow yet,
  such as an array of arrays, and routines with a `rescue`. Calls inside
  them are still checked, and the report names each such routine. A loop
  without an invariant is checked, but little is known after it.
- Any routine's body, when there is no Z3.

A call of a free function or a constructor that the compiler can already
show always fails is a type error, so `FILE` does not type-check and is
not verified.

## Gaps

Every obligation of a routine can be proved and the routine still not do
what it seems to. The report says so in a note on the routine, and
`--strict` counts each such *gap* as it counts an obligation not proved:

| Gap | Meaning |
|---|---|
| `never-ends` | no call of it gets to the end of its body, so its postcondition is proved of nothing |
| `never-called` | what holds where it starts, its precondition first of all, can never hold, so no call of it is allowed |
| `no-variant` | nothing shows that a loop ends |
| `not-followed` | a statement is not checked, such as a block with a `rescue` |
| `not-checked` | nothing in the routine is checked: it has a `rescue`, or a parameter of a type `nex verify` does not follow |
| `unchecked-clause` | a clause of a routine it calls was not checked before the call |
| `unproved-lemma` | it is, or assumes, a lemma that is not proved |
| `unproved-ghost` | it relies on ghost code that is not proved |

This one never returns, and so never breaks its promise. Each
obligation is proved, and `--strict` fails it all the same:

```nex
function biggest(a, b: Integer): Integer
do
  from
    let i := 0
  invariant
    still: i = 0
  until
    i > 0
  do
    i := 0
  end
  result := a
ensure
  at_least_b: result >= b
end
```

```text
  biggest, line 1
    no call of it gets to the end of its body, so its postcondition is proved of nothing
    line 3: this loop has no variant, so nothing shows it ends
```

A body that is only `raise "todo"` is reported the same way. `never-ends` and
`never-called` are given only where Z3 shows them, so a routine without
them may still raise for most of what it is given: [`nex check`](check.md)
finds that. A routine that is meant never to return, such as one that
always raises an error, has the gap too.

A loop with no invariant has a note too, but is no gap: less is known after
it, and what is proved is still proved.

Without Z3 no routine is checked at all. `--strict` then fails for a file
with routines, unless `--no-z3` asked for that: it speaks only for the
calls.

## The report as JSON

`--json` writes the report as one JSON object, for a program to read.
Nothing else goes to stdout. It has the proved calls and obligations too,
so `--all` changes nothing. A file with a syntax or type error, or that
does not exist, gives an object too, with exit status 2.

For `use(x)` with the body `result := 10 / x`:

```json
{
  "format": "nex-verify",
  "version": 1,
  "nex": "0.8.7",
  "file": "use.nex",
  "status": "failed",
  "prover": {"name": "z3", "state": "used", "version": "5.5.0"},
  "summary": {
    "calls": {"proved": 0, "failed": 0, "unknown": 0},
    "obligations": {"proved": 0, "failed": 1, "unknown": 0},
    "gaps": 0
  },
  "calls": [],
  "routines": [
    {
      "id": "use",
      "kind": "function",
      "class": null,
      "name": "use",
      "line": 1,
      "status": "failed",
      "obligations": [
        {
          "id": "use/division:10 / x",
          "kind": "division",
          "result": "failed",
          "line": 3,
          "column": 13,
          "label": null,
          "text": "`10 / x` divides by a number other than 0, and is not MIN / -1",
          "source": "10 / x",
          "reason": {
            "why": "counterexample",
            "text": "use(0) breaks it",
            "model": {"x": 0},
            "run": {"result": "failed", "text": "use(0)"},
            "depends_on": []
          }
        }
      ],
      "gaps": [],
      "assumes": []
    }
  ]
}
```

- **`status`** is the worst result in the file, `proved`, `unknown` or
  `failed`, or `error`, when there is `errors` in place of the rest: a list
  of `line`, `column` and `message`. A gap makes it at best `unknown`, and
  so does having no Z3 for a file with routines.
- **`prover`** says whether Z3 was `used`, `off` (`--no-z3`), `missing`, or
  `failed` to run.
- **`routines`** has each routine with something to check. An obligation's
  `label` is its clause's, `from` the class it is inherited from, and
  `ghost` is `true` for ghost code. `gaps` are those [above](#gaps), each
  with a `kind`, `line` and `text`. `assumes` is what the proof rests on
  that is no defect: the `invariants` of an object passed in, a function
  used as a `definition`, a `lemma`.
- **`calls`** has each call with a precondition: its `caller`, a routine's
  id or `null` at the top level, its `callee`, `text` and `result`, whether
  it is ever `reached`, and its `clauses`, each with a `result` and
  `reason`.

An **id** has no line number in it, so it stays the same while other code
is edited, and two reports can be compared: what is fixed, what is new. It
is the routine, the kind, and the clause's label or else the source, with
`#2`, `#3` added when that is not enough. A call's is the caller, `/call:`
and its text.

A **`reason`** is there for what is not proved. `text` is what the text
report says, and `why` is one of:

| `why` | Meaning |
|---|---|
| `counterexample` | Z3 found values that break it: `model` |
| `undecided` | neither what is known here nor Z3 decides it |
| `crashed` | Z3 crashed on it, twice |
| `not-followed` | it uses something `nex verify` does not follow: `part` |
| `not-shown` | nothing here shows that `condition` holds |
| `changed` | it was checked, but `line` may have changed it since |
| `not-kept` | a condition that would prove it cannot be relied on |
| `never-holds` | it is false for every value the arguments may have |

`model` gives the values by name. A number that many JSON readers would
change, such as an Integer beyond 9007199254740991, is a string. `same`
lists names that are one array or object, and `loop` the values of a loop's
variables, `at` a `pass` or `after` it. `run` says what running the routine
with them did: `failed`, `ok`, `other`, `invalid`, `hang` or `skipped`; it
is `null` when there was no run. Only a `failed` run, or `never-holds`,
makes a result `failed`: any other counterexample may be one no call
reaches. `depends_on` lists values nothing is known of, each with the
`line` it comes from, which is often the line to change.

`version` goes up when a field is removed or renamed, or changes its
meaning. New fields, kinds and values of `why` do not raise it, so a
program must accept ones it does not know.

## Options

| Option | Meaning |
|---|---|
| `--all` | List the proved calls too |
| `--strict` | Exit with status 1 when a call or an obligation of a routine is not proved, or a proof has a [gap](#gaps), or Z3 was not found or could not be run |
| `--json` | Write the [report as JSON](#the-report-as-json) |
| `--no-z3` | Do not use Z3, and do not download it |
| `--install-z3` | Only download Z3 into `~/.nex/z3`, then stop (the installers run this) |
| `--help` | Show the options |

`--classpath ENTRIES` works as for [`nex FILE`](run.md).

## Exit status

- 0: no call or obligation failed. Unknown ones do not count, unless
  `--strict` is given.
- 1: a call or an obligation failed, or, with `--strict`, one is unknown,
  a proof has a gap, or no routine was checked since there is no Z3.
- 2: `FILE` could not be verified: a syntax or type error, or, with
  `--json`, no such file or a mistake in the options.
