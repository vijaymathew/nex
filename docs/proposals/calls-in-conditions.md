# Proposal: Calls in preconditions, at a call

Status: **done**. Steps 1 to 4 are done: see [Plan](#plan). Both
decisions are made.

## Summary

When `nex verify` checks a call against its callee's precondition, it can
reason about a call written in that precondition, such as `s.length` or
`b.size`. Each call becomes a value it does not know, but one that is the
same wherever the same call reads the same things. What the code around
the call has checked then says something about it, and Z3 can do
arithmetic with it:

```nex
class Box
feature
  size: Integer
end

function take(b: Box, n: Integer): Integer
require
  fits: n <= b.size
do
  result := n
end

function take_three(b: Box): Integer
do
  if b.size > 3 then
    result := take(b, 3)    -- proved: 3 <= b.size, since b.size > 3
  end
end
```

Today that call is unknown. `nex verify` can match `fits` against a
condition the code checked only when the two read the same, and `b.size >
3` does not read like `3 <= b.size`.

The lengths of arrays, maps and sets, and what an array literal holds, are
also known, so that this recursion and its first call are proved:

```nex
function sum_seq(s: Array[Integer], lo: Integer, hi: Integer): Integer
require
  in_range: 0 <= lo and lo <= hi and hi <= s.length
variant
  hi - lo
do
  if lo = hi then
    result := 0
  else
    result := s.get(lo) + sum_seq(s, lo + 1, hi)    -- proved
  end
end

print(sum_seq([1, 2, 3, 4, 5], 0, 3))               -- proved
```

## Background

`nex verify` checks two things, and they follow different values:

- **A routine's body against its contract** (nex.prove, plan steps 11–14
  of static-contracts.md). It follows arrays, maps, sets and objects:
  an array's length and elements, an object's fields, what a call may
  change.
- **A call against its callee's precondition** (nex.ranges, then
  nex.smt for Z3). It follows only Integer, Boolean, String, Char and Real
  values, and of their features a fixed list: a String's `length`,
  `index_of`, `substring`, an Integer's `abs`, `min`, `max`, and a few
  more (smt.clj, `translate-string-feature`, `translate-value-feature`).

The call check also knows the conditions the code has checked (a
`require`, an `if`): a condition that calls something counts while the
check (why-not-kept, in verify.clj) can show that what it reads has not
changed since. But such a condition counts only as a whole. The
precondition, or a part of it, must read the same as the condition that
was checked, after `a > b` is written as `b < a` and `not (a = b)` as `a
/= b` (ranges/condition-key). A condition that calls something it does not
follow is left out of what Z3 is told. A precondition with such a call,
outside a part that was checked, is not sent to Z3 at all, and the call is
unknown, with the reason *not a condition nex verify understands*.

This came up in a small tutorial, with a `sum_seq` like the one above (it
returned a `Big_Integer`). Of its two calls, neither is proved:

```
line 29   sum_seq(s, lo + 1, hi)          in_range: 0 <= lo and lo <= hi and hi <= s.length
          not a condition nex verify understands: `s.length`

line 33   sum_seq([1, 2, 3, 4, 5], 0, 3)  in_range: 0 <= lo and lo <= hi and hi <= s.length
          not a condition nex verify understands: `s.length`
```

The body is proved: `s.get(lo)` is within the array, and the recursion
ends. The routine part knows what `s.length` is. The call part does not.

Three gaps are behind this, from the narrowest:

1. **An argument that is not a constant or a name.** For a call such as
   `sum_seq(s, lo + 1, hi)`, the precondition is read with each parameter
   replaced by its argument (verify.clj, `with-arguments`). But only
   Integer, Boolean and String parameters are given their argument there
   (typechecker.clj, `call-arguments`), so `s` in `s.length` is lost. The
   checked `hi <= s.length` is not matched, though it reads the same at
   the call. When the precondition is split into labelled clauses, that
   clause is proved through the other path, which keeps names. So
   splitting it is a workaround today.
2. **A call is not a value Z3 knows.** `b.size > 3` does not prove `3 <=
   b.size`, and `if s.length >= 2 then sum_seq(s, 0, 2)` is proved only
   because `s.length >= 2` and `2 <= s.length` happen to be one condition.
3. **Nothing is known of a length.** `sum_seq(s, 0, s.length)` needs `0 <=
   s.length`. Today `s.length` "can be any Integer here", and Z3 finds that
   the call fails when `hi` is `-1000`. The run that checks what Z3 finds
   does not fail, so the call is unknown, but the reason it shows is
   wrong. And a literal's length, as in the call `sum_seq([1, 2, 3, 4, 5],
   0, 3)`, is not known at all.

How often this matters, measured over examples/ and lib/ (291 files, on
`main` at 7b17482, with Z3): calls check 1,608 precondition clauses; 735
are proved, 7 failed and 866 unknown. Of the unknown ones:

| Reason | Clauses | Of them, a comparison |
|---|---|---|
| *nothing here shows that ... holds*: a condition with a call, which the code did not check | 403 | 176 |
| *not a condition nex verify understands* | 249 | 117 |
| the arguments' ranges are too wide | 178 | |
| other | 36 | |

The 249 name what they cannot follow: a feature of an object (73), the
`length` or `is_empty` of an array, map or set (57), a call of a free
function or of the object's own routine (53), a bare feature of the object,
a field or a query (50), something made by `create` (12) and a literal's
feature (4).

Not all of them can be proved: an unknown value proves a clause only
where the code checked something about the same call, or where what is
known of lengths is enough. The comparisons, such as `amount <= balance`
or `ring.length >= 3`, are the ones that may be. How many are is what the
measurements of steps 1 to 3 will show.

## Rules

### Every argument is read into the precondition

A parameter of any type is replaced by its argument when the precondition
is read at the call (gap 1), as an Integer, Boolean or String one is
today. An argument that is a name or a literal is read as it is. Any other
argument of an object's type is a value of its own, known through nothing
else: it was evaluated once, before the precondition, and evaluating it
again could give another object (`f(make_box(), 3)`).

### A call is an unknown value

Where the call check meets a call it does not follow, in the condition to
prove or in a condition known at the call, it translates the call as an
unknown value, when:

- the call's result is an Integer, a Boolean or a String, through any
  alias or refinement, and not `?T`;
- its target, if it has one, and its arguments are translated: values as
  today, or objects (below).

The call is an application, for Z3, of a function with no definition: one
for each routine, named by the class the type checker found it in, its
name and number of arguments; one for each free function. The same
function applied to the same values gives the same value, and Z3 knows
nothing else about it. A feature read on the caller's own object (a bare
`size` in a method of `Box`) is applied to `this`.

An object, an array, a map or a set is a value of a sort of its own, with
no order and no arithmetic: a name of such a type is a variable of that
sort, and a call that gives an object is an unknown value of that sort
(`b.next.size` applies `size` to the unknown `b.next`). Two names may be
the same object, unless the facts say otherwise. That is what they are in
the program, so nothing more needs saying.

### When an unknown value can be trusted

An unknown value stands for one value. A call stands for one only where
every evaluation of it, in the facts and in the condition to prove, gives
the same answer. That holds:

- **In a fact.** A known condition is used today only when it still holds
  at the call: one that reads only values, when the functions it calls are
  pure; one that reads state, when nothing may have changed since it was
  checked (why-not-kept). Nothing changes here: a condition left out today
  is left out. When nothing a condition reads has changed, each call in it
  gives at the call what it gave when it was checked.
- **In the condition to prove.** Each call in it must change nothing and
  read nothing outside the program: the same test why-not-kept makes of a
  known condition's own calls (`:changing-query`, `:outside-query`), and,
  for a free function, that it is pure. Otherwise the condition is not
  sent, as today.

The condition to prove must also raise nothing, which Z3 is asked as part
of it (smt.clj, the *safe* part). For an unknown call, see
[Decisions](#decisions), 1.

### What is known of lengths and literals

- The `length` of an Array, a Map or a Set is at least 0 and at most the
  largest length Java allows, as a String's is today. `is_empty` is `length
  = 0`.
- An array, set or map literal is a new object whose `length` is known:
  the number of its elements for an array, and at most that for a set or
  a map, whose keys may repeat.
- `get` of an Array, with an Integer position, is an unknown value of its
  element kind (when that is a value). It raises unless the position is at
  least 0 and below the length, and Z3 is asked that it does not, as it is
  for a String's `char_at`. The elements of an array literal are known.

### Reports

- When Z3 finds values that break a precondition, the unknown values it
  chose for calls of value type are shown as a name's is: *Z3 finds it
  fails when n is 3, b.size is 3*. The values of objects are not shown.
- A run of the function the call is in (Running what Z3 finds) is given
  only its parameters, as today. A call's value is whatever the program
  computes, so a run that breaks the precondition still shows it fails.
  An array parameter is given the length and elements Z3 found, as a run
  of a routine's obligation is.
- *not a condition nex verify understands* names what is still not
  followed: a call of a type above that is not, a `?T` result, a call that
  may change something.

### What stays the same

- **Without Z3**, the call check is unchanged. Unknown values are Z3's.
  nex.ranges keeps matching known conditions as wholes.
- **A call proved today is still proved.** A condition matched as a whole
  today is still matched first (`:known`, in smt/query), and nothing is
  taken away from what Z3 is told.
- **The routine part** (nex.prove) is not touched.
- **The type checker's rejection of a call that can never meet its
  precondition** (static_contracts.clj) does not use any of this.

## Examples

```nex
-- `fits` is proved: Z3 knows b.size > 3.
if b.size > 3 then
  result := take(b, 3)
end

-- unknown: the call to grow may change b.size
if b.size > 3 then
  b.grow
  result := take(b, 3)
end

-- unknown: a and b may be one Box, or two
if a.size > 3 then
  result := take(b, 3)
end

-- proved: the length of [1, 2, 3, 4, 5] is 5
print(sum_seq([1, 2, 3, 4, 5], 0, 3))

-- proved: 0 <= s.length, and s.length <= s.length
function total(s: Array[Integer]): Integer
do
  result := sum_seq(s, 0, s.length)
end
```

## Alternatives

- **Only lengths of arrays.** A variable for each array name's length,
  with the fact that it is at least 0, proves `sum_seq`. But it is the
  same work as an unknown value with one function, `length`, and leaves
  `b.size > 3` unproved.
- **A call as a variable named by its text.** `b.at(i)` and `b.at(j)`
  would be two unknowns that Z3 could not relate, even where it can show
  that `i = j`. An application of a function lets Z3 see that they are
  the same.
- **Check calls with nex.prove.** It already follows arrays, objects and
  postconditions, and makes an obligation of a callee's precondition in a
  lemma (`:callee-require`). Making every call such an obligation would
  give the call check all of that at once. But it would replace a check
  that works, call by call, with a larger one. It does not reach a call at
  top level, which is in no routine. And a routine it does not follow
  (an array of arrays, a `rescue`) would lose the call check it has
  today. Worth doing one day; not the first step.
- **A query's body as its definition**, as nex.prove does for a pure
  function (static-contracts.md, step 12.3). It would prove more, but
  needs the definition machinery in nex.smt. Left for later.

## Decisions

1. **When a call in the condition to prove raises nothing.** *Decided:
   (a).* Calls that
   read a field or a constant never raise, nor do `length` and `is_empty`.
   A call that appears in a fact at the call returned there, and nothing
   it reads has changed. Other calls run code. Either:
   - **(a)** such a call is taken to raise nothing when its own
     precondition holds, which is added, read at the call, to what Z3 is
     asked. A routine with no precondition is taken to raise nothing. Its
     body is checked on its own, in the routine part. *Recommended*: it is
     what a contract means, and `nex verify` already assumes, at each
     call, that the routine making it was called with its precondition
     met.
   - **(b)** such a call is not translated, and the condition is not sent.
     Only fields, constants, the built-ins listed, and calls a fact
     mentions, are unknown values in the condition to prove.

   With (a), a precondition read at the call is one level deep: a call in
   it of a routine with a precondition of its own is treated as under (b).
2. **A query's postcondition as facts.** *Decided: yes, as step 4.* A routine's `ensure` says what a
   call of it gives (`ensure result >= 0`). It could be added as a fact
   about each unknown value of that routine. That is true where
   postconditions are checked, and not under `--skip-contracts`, as the
   assumption above is. *Recommended*: as a later, separate step (Plan,
   step 4), once steps 1–3 show what they prove on their own.

## Plan

One branch per step, off `main`.

1. **Every argument is read into the precondition.** `call-arguments` (or
   a map beside it) keeps the argument of every parameter, and
   `with-arguments` gives each its argument, as [above](#every-argument-is-read-into-the-precondition)
   says. A small change, with a payoff of its own: `sum_seq`'s recursive
   call is proved without splitting `in_range`. (Checked with a patch
   outside the tree: the tutorial's line 29 is proved, line 33 is not.)
   Measure.

   *Done in step 1:* the type checker records, with each call, the
   argument of each parameter, of any type, that is a constant or a name
   (`:argument-nodes`, typechecker.clj `readable-argument`, which
   in-caller-terms uses too), and z3-query gives them to `with-arguments`
   beside the values'. An array, set or map literal is not read in yet:
   that is step 3's. Tests in test/nex/calls_in_conditions_test.clj: four
   calls proved, which `main` leaves unknown (an array, a method's
   precondition, an object), and four left unknown (another array, a
   change between the check and the call, a change made by an argument
   the precondition does not read, an argument that is an expression).
   Three planted bugs of four are caught; the fourth, letting a value
   parameter take its node from `:argument-nodes`, changes nothing, as
   both give the same node. Over examples/ and lib/ no call changes: 735
   of 1,608 clauses proved, as on `main`.
2. **A call is an unknown value.** The type checker records, with each
   call site, the kind of each call and of each object name read by the
   condition to prove and by the known conditions, and what each call may
   do. nex.smt translates them as above, with a sort of objects, and asks
   what Decision 1 decides. Reports as above. Update docs/cmd/verify.md
   (What it proves, Why a call is unknown), `nex verify --help` (it says
   only Integer, Boolean and String arguments are followed) and
   CHANGELOG.md.

   *Done in step 2:* typechecker.clj `call-kinds` gives each call and
   name of a condition its kind, how it reads (`:name`, `:field`,
   `:builtin`, `:routine`, `:function`), its function and its effect,
   and, for a routine or a function, its precondition read at the call
   (in-caller-terms), one level deep. It is recorded with each known
   condition (`:kinds`), with each clause of a call (`:kinds`, and the
   clause read with value expressions as arguments, `:with-arguments`),
   and where the call's target and arguments began in the log
   (`:arguments-since`, from `*call-start*`). verify.clj `goal-calls`
   keeps, of a clause's, the calls that change nothing and read nothing
   outside the program, and the pure functions, and none when something
   may change at any time or the target or an argument may have changed
   something; `evaluated-calls` gives the calls a kept fact surely ran.
   smt.clj `unknown-value` translates them, objects as a sort `Obj`, each
   value of a call named by its text; `=` of objects is not translated,
   since it may call `equals`. An argument that is an expression is read
   in only for a value parameter, and only when it reads values alone.
   The built-ins read are `length`, `size`, `is_empty`, `contains` and
   `contains_key`.
   When Z3 finds values, the reason no longer says *not a condition nex
   verify understands*. Tests in test/nex/calls_in_conditions_test.clj:
   seven calls proved, all unknown before (a field, the caller's own
   object, a pure function, a call through a call, equal arguments, an
   array's length, a precondition read at the call), and nine left
   unknown. Eight planted bugs of eight are caught. Over examples/ and
   lib/ no call changes: the unknown comparisons there need what a
   command leaves (`q.size` after two `enqueue`s), a literal's length
   (step 3), or a postcondition (step 4).
3. **Lengths, literals and `get`.** The facts above. Array parameters of a
   free function are given to a run (confirm.clj) as Z3 found them: the
   unknown lengths and elements are named as nex.prove names them
   (`s#length`, `s#0`), so that `array-argument` can read them.

   *Done in step 3:* a collection literal of constants and names is a
   readable argument (typechecker.clj `readable-argument`); call-kinds
   records literals (`:literal`), an Array's `get` (`:get`), and a
   collection's length as one function, `B.length`, whether an Array's
   `length` or a Map's or Set's `size` reads it (Maps and Sets have
   `size`, and a Map `contains_key`: step 2's list named `has_key`, which
   does not exist). smt.clj `literal-value` makes a literal a new object
   with its length, and an array literal's elements of value type; a
   length is at least 0 and at most a Java array's limit; `is_empty` is a
   length of 0; `get`'s safe part is its position within the array.
   `array-values!` names an Array name's length and first eight elements
   as nex.prove does, with what keeps them small, so a run is given the
   array Z3 found. One change from step 2: an argument of a value
   parameter is read in whatever it reads, as `s.length` in `part(s, 0,
   s.length)`, since goal-calls already lets the clause read state only
   where the target and arguments change nothing. Tests in
   test/nex/calls_in_conditions_test.clj: six calls proved and a run
   that fails with Z3's array, all unknown at step 2, and seven left
   unknown. Eight planted bugs of eight are caught. Over examples/ and
   lib/, 15 more clauses are proved, 750 of 1,608, and none is lost: the
   lengths of literal arrays (`average([2.0, 4.0, 9.0])`,
   `dot([1.0, 2.0, 3.0], [4.0, 5.0, 6.0])`) and `zeros(fp.x.length)`
   against `n >= 0`.
4. **A query's postcondition as facts** (optional, Decision 2).

   *Done in step 4:* call-kinds reads a routine's own postcondition at
   the call (`:ensures`), as in-caller-terms reads its precondition, with
   `result` a parameter whose argument is the call itself; a clause with
   `old`, or about an object result, is left opaque. smt.clj
   `postcondition-facts!` adds each clause it can translate as a fact,
   `precondition => postcondition`, for each call it translates, but not
   for a call inside a postcondition, so a recursive one cannot loop. The
   report's note now says the proofs rely on postconditions holding. Tests
   in test/nex/calls_in_conditions_test.clj: three calls proved, all
   unknown at step 3 (a query of an object, a function whose postcondition
   holds where its precondition does, a query of the caller's own object),
   and one left unknown (a postcondition used without its precondition
   would prove it). More tests then: clamp's two clauses keeping a
   position within an array; a clause with `old` left out while the
   others are used; a query that changes something not used, as an
   argument or called by the precondition; a postcondition that calls
   its own routine, read once; the postcondition of the class the
   target's type names used, and a redefinition's inherited one not; a
   clause about an object result left out, since a call is not read into
   an object parameter; and the report's note. Eight planted bugs of
   eight are caught: a postcondition without its precondition, one read
   inside its own, `old` read as the value now (in in-caller-terms, which
   makes `old` opaque), only the first clause, a free function's or a
   method's not read, `result` as the wrong argument, and a query that
   changes something followed. Over examples/
   and lib/, 5 more clauses are proved, 755 of 1,608, none lost: the five
   in examples/beyond_code/studio_6 whose argument is a `decide` that
   ensures one of three non-empty results. The unknown comparisons left
   there mostly need what a command leaves (`q.size` after two
   `enqueue`s), which no step here gives.

## Testing plan

- **Proved.** Each example above, and: a checked condition that reads a
  call, in any of its written forms (`>`, `<`, `>=`, `not`), proving
  another; a call on the caller's own object; a free function; a call
  through a call (`b.next.size`); calls with arguments that Z3 can show are
  equal (`b.at(i)`, `b.at(j)` with `i = j`); a literal's length, of an
  array, a set with repeated elements, a map.
- **Not proved.** A change between the check and the call: an assignment
  to a field, a command of a collection, a call that may change
  something, a change in a loop that runs again. An argument that changes
  something before the precondition is read (`take(b, b.pop)`). Two names
  that may be one object. A call that changes something, or reads outside
  the program, in the condition to prove. Two routines of the same name in
  unrelated classes. `get` of arrays of different element types. A `?T`
  result. A call that may raise in the condition to prove, under
  Decision 1.
- **Planted bugs.** Use a known condition that why-not-kept would drop;
  give two features one function; drop the safe part of `get`; make a
  length at least 1; make a set literal's length exact; translate a call
  that may change something; leave out an argument's own fact.
- **Nothing proved is lost.** Measure the calls over examples/ and lib/
  before and after each step: no call proved on `main` is unknown or
  failed after. A new failed call must be confirmed by a run.
- **Full suite**, after each step.
