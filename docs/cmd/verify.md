# Verifying Calls

```text
nex verify FILE [options]
```

**Experimental.** This is the first part of the work described in
[Static contracts](../proposals/static-contracts.md). What it can prove will
grow, and its report may change.

Shows which calls in `FILE` meet their callee's precondition for every
input, without running the program. Where [`nex check`](check.md) runs the
code to look for a failing example, `nex verify` reads it and shows that
there is none.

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
  unknown  2

  line 17   percent(total, count)  whole_positive: whole > 0
            whole is count, which can be any Integer here

  line 21   pick(items, i)         in_range: i < items.length
            not a condition nex verify understands: `items.length`

A proof assumes that the routine making the call was itself called with
its precondition met. That is checked when the program runs, but not
under --skip-contracts.
```

## What it proves

Each call of a routine with a `require` is checked against it. A call is:

- **proved** when every clause of the precondition holds for every value
  its arguments may have there;
- **failed** when one clause holds for none of them, so the call always
  fails;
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

A condition the code has already checked is known too. Inside `if
is_cell_name(name) then`, a call that requires `is_cell_name(name)` is
proved, and inside `if g.has_node(n) then`, a call `g.degree(n)` whose
method requires `has_node(n)` is proved. A method's precondition is read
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
are followed only for `Integer`, `Boolean` and `String`.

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
the precondition raises nothing: that no operation overflows, and no
divisor is 0. A condition with a part it cannot be given, such as a
feature call or a `Real`, is not asked; a known condition with one is left
out of what Z3 is told.

When Z3 finds values for which the call fails, the reason says so:
*Z3 finds it fails when a is 5, b is 3*. Such values may be impossible in
practice, when something that rules them out is not known at the call.

`nex verify` looks for Z3 in this order: the path in the `NEX_Z3`
variable; the copy Nex installs, in `~/.nex/z3/bin`; `z3` on the `PATH`.
Without it, only the values and conditions are used, and the report says
so. Each question has a limit on Z3's count of its own work, not on time,
so that a slow machine gets the same answers as a fast one.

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

## Proving routines

With Z3, `nex verify` also checks the body of each routine against its
contract, for every input its precondition allows. Each of these is an
*obligation*:

- each operation that may raise: an `Integer` result that does not fit in
  64 bits, a division by 0, and `MIN / -1`;
- each `assert`;
- each clause of the `ensure`, where the body ends. A postcondition that
  overflows fails too, though `result` is right.

```text
report.nex: 3 routines, 9 obligations
  proved   7
  unknown  2

  average, line 27
    line 29   `a + b` fits in an Integer
              Z3 finds it fails when a is -9223372036854775808, b is -1

  safe_name, line 40
    line 44   named: result /= ""
              it depends on `name.trim`, which nex verify does not follow yet
```

What is known at each obligation is the precondition, the `if` tests that
lead to it, and what the code before it does. After `if n < 0 then raise
"..." end`, `n` is not negative. A call of a function is judged by its
contract: where the call runs, its `require` held and its `ensure` holds,
since both are checked when the program runs. So a proof assumes contracts
are checked, which is not so under `--skip-contracts`. A recursive call is
judged the same way: the proof says the result is right *if* the routine
returns, not that it does.

A routine is proved when each of its parameters is an `Integer`, a
`Boolean` or a `String`, and it has no `rescue`. What `nex verify` does not
follow yet is reported instead of guessed at:

- a value read from an object, a feature call other than a string's
  `length`, or a `Real`: the reason names it;
- a block with a `rescue`: what it asks is not checked, and what it
  assigns is not known after it.

Every proof is checked by the tests against running the routine for each
input in small ranges.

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
    line 36   `x + y` fits in an Integer
              Z3 finds it fails when a is 1, b is 1; where a pass starts,
              x is 4611686018427387905, y is 4611686018427387903, unless
              the invariant of the loop at line 30 says too little
```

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

## Why a call is unknown

The reason says what to do next:

- *whole is count, which can be any Integer here*: nothing here says enough
  about the argument. A `require` or an `if` that does would prove the call.
- *not a condition nex verify understands*: the precondition uses something
  `nex verify` cannot follow yet, such as a feature call other than a
  string's `length`. The part it names is what it would need to learn.
- *x is a Real, which nex verify does not follow yet*: the condition reads a
  parameter whose type is not `Integer`, `Boolean` or `String`.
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

## What is not verified

- Calls in files that `FILE` interns. Verify those files on their own.
- Calls through `super`, and calls of a function held in a variable.
- A routine's body against its own postcondition. That is the next part of
  the work.

A call of a free function or a constructor that the compiler can already
show always fails is a type error, so `FILE` does not type-check and is
not verified.

## Options

| Option | Meaning |
|---|---|
| `--all` | List the proved calls too |
| `--strict` | Exit with status 1 when a call or an obligation of a routine is not proved |
| `--no-z3` | Do not use Z3, and do not download it |
| `--install-z3` | Only download Z3 into `~/.nex/z3`, then stop (the installers run this) |
| `--help` | Show the options |

`--classpath ENTRIES` works as for [`nex FILE`](run.md).

## Exit status

- 0: no call failed. Unknown calls do not count, unless `--strict` is given.
- 1: a call failed, or, with `--strict`, a call is unknown.
- 2: `FILE` could not be verified: a syntax or type error.
