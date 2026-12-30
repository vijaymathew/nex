# Comparing Contracts

```text
nex contracts BASELINE CANDIDATE [--json]
```

Shows what a changed Nex file asks of whoever approved it before. It
compares `BASELINE`, the file as it was approved, with `CANDIDATE`, the file
as it is now, and lists each change that touches what callers rely on. A
change of a routine's body is only named. Neither file is run, type-checked
or proved: for that there are [`nex check`](check.md) and
[`nex verify`](verify.md).

It is meant for code someone else wrote, a colleague or an AI assistant. A
file can be made to pass `nex verify` by fixing the code or by weakening the
contract, and this tells the two apart.

```text
$ nex contracts old/stack.nex stack.nex
stack.nex: 2 changes to decide

  LOCKED    make (constructor of Stack), line 19
            + require positive: capacity > 0
            accepts less: callers must now meet it too

  PROPOSED  Stack, line 83
            + invariant counted: items.length = top_index + 1
            promises more: each routine of the class, and of its heirs, must keep it

  free: the body of clear (Stack)
```

To compare with a version kept by git:

```text
git show main:stack.nex > /tmp/stack.nex
nex contracts /tmp/stack.nex stack.nex
```

A file that `BASELINE` interns is looked for beside it, and then beside
`CANDIDATE`, so the copy can be anywhere.

## The levels

| Level | What is in it |
|---|---|
| **locked** | the `require` and `ensure` of a public routine; its signature; that it is there and public; public fields; what a class inherits; a `declare type`; an `intern` or `import` that is gone; the top-level statements; and what a locked contract rests on |
| **proposed** | a class invariant, and what it rests on; a private routine's contract; a lemma's statement; an `assert` that is gone; a public routine, field or class that is new; a new `intern` or `import`; a new way to fail; an argument that a routine did not change before |
| **free** | bodies; the invariants and variants of loops; ghost code; new `assert`s and lemmas; private routines and fields that no contract reads; the names of parameters and labels; the order of clauses |

A locked change is one to refuse unless you meant it. A proposed one is
often part of a good repair, such as an invariant that was missing, and
needs a look.

### What a contract rests on

A contract can keep its text and change its meaning:

```nex
function max_of(a, b: Integer): Integer
do
  result := a
end

function biggest(a, b: Integer): Integer
do
  result := a
ensure
  is_max: result = max_of(a, b)
end
```

So the body of `max_of` is locked, since the contract of `biggest` reads it,
and so is that of any function `max_of` calls. A constant, a field and the
condition of a `declare type` are followed in the same way. So is something
new that takes a name a contract reads.

Names are followed by name only: a contract that reads `b.size` rests on
every `size` in the file. This can lock more than it needs to. A loop's
invariant and ghost code give a function no other meaning, so changing them
is free there too.

### A new way to fail

A contract says nothing of what a routine does instead of returning. Each of
these is proposed when the baseline did not have it:

- a `raise`, or one that is there under another condition of an `if`;
- a `rescue`;
- a way to reach outside the program: files, the network, the clock, tasks
  or Java, as [`nex check`](check.md) decides it.

A loop that no longer ends is not found here. `nex verify` reports it as a
[gap](verify.md#gaps).

### An argument that is changed

This meets its contract, and `nex verify` proves it:

```nex
function without_zeros(xs: Array[Integer]): Array[Integer]
do
  result := xs
  from
    let i := 0
  until
    i = result.length
  do
    if result.get(i) = 0 then
      result.remove(i)
    else
      i := i + 1
    end
  end
ensure
  no_zeros: across result as x all x /= 0 end
end
```

But `result` is the caller's own array, which has lost its zeros. No contract
has to say so. So when a routine changes something it was given, and did not
in the baseline, that is proposed:

```text
  PROPOSED  without_zeros, line 10
            + it changes `xs`, by `result.remove(i)`
            it may now change what its caller passed in
```

For a routine that is meant to, such as a `sort` in place, approve it.

This is read off the code, without types. A variable is followed to what it
names, so is what is reached through an argument, as `box.items` or an
element of an array, and so is a call to another routine: by name, where
the type is not plain, which can report too much. It does not see a change
made later through an object that keeps what it was given, by a function
value, or by Java code.

## Directions

A change of a contract says who is worse off, where the clauses show it:

| Direction | When | Who is affected |
|---|---|---|
| `accepts-less` | clauses only added to a `require` | callers, who must now meet them |
| `accepts-more` | clauses only taken from a `require` | the body, which must handle more |
| `promises-more` | clauses only added to an `ensure` | heirs, which must keep them |
| `promises-less` | clauses only taken from an `ensure` | callers, who may rely on them |
| `invariant-more`, `invariant-less` | the same, of a class invariant | the class and its heirs; its callers |
| `not-known` | anything else, as a clause that is rewritten | read it as if callers are |

A clause written in another way is `not-known` even when it says the same,
as `100 > b` for `b < 100`.

## The report as JSON

`--json` writes one JSON object, and nothing else, to stdout: `format`
(`"nex-contracts"`), `version`, `baseline`, `candidate`, `status` (`"ok"`,
`"to-decide"` or `"error"`) and `changes`. With `"error"` there is `errors`
in place of `changes`, a list of objects with a `message`. A change has:

| Field | Meaning |
|---|---|
| `level` | `"locked"`, `"proposed"` or `"free"` |
| `change` | what changed: `require`, `ensure`, `signature`, `body`, `invariant`, `class`, `field`, `type`, `assert`, `raise`, `rescue`, `effect`, `argument`, `new`, `gone`, `private`, `public`, `intern`, `import` or `statements` |
| `unit` | the routine, field, class or type, as `nex verify --json` names it, or `null` for the file |
| `title`, `text` | what the text report says of it |
| `line` | the line in the candidate, or, when `gone` is true, in the baseline |
| `removed`, `added` | the clauses or declarations, as text |
| `direction` | one of those above, or `null` |

## Exit status

- 0: nothing is locked or proposed.
- 1: something is.
- 2: the files could not be compared: one is not there or has a syntax
  error, a file one of them interns is not found, or the options are wrong.
