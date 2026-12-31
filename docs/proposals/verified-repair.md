# Proposal: Verified repair, a loop that writes code against a contract

Status: **done**. All eight steps are done: see [Plan](#plan). All five
[decisions](#decisions) are made.

## Summary

A person states what a routine must do, as a contract. A language model
writes the body. `nex verify` says what is not proved, and the model tries
again, until everything is proved or the loop gives up and says why.

That loop needs two things Nex does not have, and this proposal is mostly
about them:

1. **A report a program can read.** `nex verify --json` gives what the
   text report gives, as data, with a name for each obligation that stays
   the same while the code around it is edited.
2. **Contract-change rules.** A model can make a report clean by weakening
   an `ensure` as easily as by fixing the code. The rules say which parts
   of a program it may change, which it may only propose to change, and
   how a proposed change is shown to the person who decides.

The loop itself, and the editor support on top of it, are outlined at the
end. They are small once these two are right.

## Background

[Checking code an assistant wrote](../cmd/verify.md#checking-code-an-assistant-wrote)
describes this loop done by hand, and warns that "an assistant can make a
report clean by weakening the `ensure` or by asking for more in the
`require`, so a change to either is yours to approve". Nothing enforces
that today.

### What a repair looks like

`examples/stack.nex`, before it was repaired as described here, had 4
obligations of 25 that were not proved:

```text
  make (constructor of Stack), line 17
    line 77   invariant valid_top: top_index >= -1 and top_index < max_size, where it ends
              Z3 finds it fails when capacity is -9223372036854775808
    line 78   invariant positive_capacity: max_size > 0, where it ends
              Z3 finds it fails when capacity is 0

  peek (Stack), line 43
    line 47   `items.get(top_index)` is within the array
              Z3 finds it fails when max_size is 1, top_index is 0

  pop (Stack), line 60
    line 64   `items.get(top_index)` is within the array
              Z3 finds it fails when max_size is 1, top_index is 0
```

None of the four is best repaired in a body:

- `make` accepts a capacity of 0, which the invariant forbids. It needs
  `require positive: capacity > 0`, which every caller must then meet.
- `peek` and `pop` are safe only if `items` has `top_index + 1` elements,
  which nothing says. The class needs another invariant, `counted:
  items.length = top_index + 1`.

With both added, one new obligation is not proved:

```text
  clear (Stack), line 74
    line 82   invariant counted: items.length = top_index + 1, where it ends
              Z3 finds it fails when max_size is 1, top_index is 0
```

This is a bug. `clear` sets `top_index` to -1 and leaves `items` as it
was, so after `push(1)`, `push(2)`, `clear` and `push(9)`, `peek` returns
1. With `items := []` in `clear`, all 33 obligations are proved.

So the rule cannot be "the model writes bodies and never touches
contracts". The right repair here changes a precondition, an invariant and
a body. What matters is that the person sees the first as a new demand on
callers.

### What passes today and should not

Before steps 1 and 2, each of these bodies was accepted by `nex verify --strict`, with status 0,
for a `biggest(a, b)` that ensures `result >= a`, `result >= b` and
`result = a or result = b`:

| Body or contract | Why it passes | `nex check --strict` |
|---|---|---|
| `raise "todo"` | the postcondition is asked only where the body ends, and it never does | fails it |
| a loop whose `until` is `false`, with no variant | the same; the report has a note, but the status is 0 | fails it |
| `require never: a > b and b > a` | no call is allowed, so there is nothing to show | passes, with a note |

Two more pass because the contract itself says less than it seems to:

- With only `ensure at_least_a: result >= a`, the body `result := a` is
  proved.
- With `ensure is_max: result = max_of(a, b)`, where `max_of` is an
  ordinary function whose body is `result := a`, the body `result := a` is
  proved. The contract's text has not changed; its meaning is in
  `max_of`.

None of this is unsound: `nex verify` says what it proves. But a loop that
stops at status 0 would find these, since they are the shortest way there.

## The JSON report

```text
nex verify FILE --json [--strict] [--no-z3]
```

`--json` writes one JSON object to stdout, and nothing else. Proved
obligations are always included, so `--all` changes nothing. The exit
status is as without `--json`. A file that does not parse or type-check
also gives an object, with `status` `"error"`, and exit status 2.

With `--strict`, with or without `--json`, a [gap](#gaps-and-assumptions)
makes the exit status 1, as an unknown obligation does.

### An example

For `examples/stack.nex` before its repair, with most of the routines and obligations left
out:

```json
{
  "format": "nex-verify",
  "version": 1,
  "nex": "0.8.7",
  "file": "examples/stack.nex",
  "status": "unknown",
  "prover": {"name": "z3", "state": "used", "version": "5.5.0"},
  "summary": {
    "calls": {"proved": 0, "failed": 0, "unknown": 0},
    "obligations": {"proved": 21, "failed": 0, "unknown": 4},
    "gaps": 0
  },
  "calls": [],
  "routines": [
    {
      "id": "Stack.peek",
      "kind": "method",
      "class": "Stack",
      "name": "peek",
      "line": 43,
      "status": "unknown",
      "obligations": [
        {
          "id": "Stack.peek/index:items.get(top_index)",
          "kind": "index",
          "result": "unknown",
          "line": 47,
          "column": 19,
          "label": null,
          "text": "`items.get(top_index)` is within the array",
          "source": "items.get(top_index)",
          "reason": {
            "why": "counterexample",
            "text": "Z3 finds it fails when max_size is 1, top_index is 0",
            "model": {"max_size": 1, "top_index": 0},
            "run": null,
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

### The top level

| Field | Meaning |
|---|---|
| `format`, `version` | always `"nex-verify"`, and the version of this format |
| `nex` | the version of Nex |
| `file` | the path as it was given |
| `status` | `"proved"`, `"failed"`, `"unknown"` or `"error"`: the worst result in the file. A gap makes it at best `"unknown"`, and so does having no Z3 for a file with routines |
| `prover` | `state` is `"used"`, `"off"` (`--no-z3`), `"missing"` or `"failed"`; `version` is Z3's, when it was found |
| `summary` | the counts the text report gives |
| `calls` | each call with a precondition |
| `routines` | each routine that is checked |
| `errors` | only with status `"error"`: a list of `line`, `column` and `message` |

### Results

A `result` is `"proved"`, `"failed"` or `"unknown"`, as in the text report.
`"failed"` keeps its strict meaning: the call can never meet its
precondition, or a run broke the obligation. A counterexample from Z3 that
no run confirmed is `"unknown"`. A reader must not show it as a failure,
since it may be a state no run reaches.

### Obligations

`kind` is the kind nex.prove gives: `ensure`, `assert`, `overflow`,
`division`, `index`, `key`, `invariant-entry`, `invariant-kept`,
`class-invariant`, `variant-decreases`, and so on. New kinds may be added
without a new format version, so a reader must accept one it does not know,
and has `text` to show for it.

`text` is the sentence the text report prints. `source` is the expression
alone. `from` names the class whose postcondition it is, when the clause is
inherited.

`reason` is left out when the obligation is proved. Its `why` is one of:

| `why` | Meaning |
|---|---|
| `counterexample` | Z3 found values that break it: `model` |
| `undecided` | neither what is known here nor Z3 decides it |
| `crashed` | Z3 crashed on it, twice |
| `not-followed` | it uses something `nex verify` does not follow: `part` |
| `not-shown` | nothing known here says it holds: `condition` |
| `changed` | it was checked, but `line` may have changed it since |
| `not-kept` | a condition that would prove it cannot be relied on, such as one that calls a function that is not pure |
| `never-holds` | it is false for every value the arguments may have |

The text report has more reasons for a call than these. Each maps to one
of them, and `text` keeps the exact words. `model` maps the names in the
source to values. An Integer outside the range a double holds exactly, and
a `Real` that is not finite, is written as a string, since many JSON
readers would change it.

`run` says what running the routine with those values did: `result` is
`"failed"`, `"ok"`, `"other"`, `"invalid"`, `"hang"` or `"skipped"`,
`text` is the call (`"biggest(1, 0)"`), and `message` or `why` gives the
detail. It is `null` when nothing was run, as for a method.

`depends_on` lists the values nothing is known of that the obligation
reads: a loop with no invariant, a call beyond its postcondition, a change
to an object. This is often the most useful field for a repair, because it
says which *other* line to change.

### Calls

A call has an `id`, `line`, `column`, `caller` (a routine's id, or `null`
at the top level), `callee`, `text`, `result`, and `clauses`. Each clause
has a `label`, `source`, `result` and `reason`, as an obligation does.

### Gaps and assumptions

`gaps` lists what stops "every obligation is proved" from meaning "the
routine is correct". The text report prints these as notes, or not at all:

| `kind` | Meaning | Today |
|---|---|---|
| `never-ends` | no input reaches the end of the body | a note (step 2) |
| `never-called` | the precondition can never hold | a note (step 2) |
| `no-variant` | nothing shows a loop ends | a note |
| `not-followed` | a statement is not checked, such as a block with a `rescue` | a note |
| `not-checked` | nothing in the routine is checked, for its `rescue` or the type of a parameter | not reported |
| `unchecked-clause` | a clause was not checked before a call | a note |
| `unproved-lemma` | a lemma it assumes is not proved | a note |
| `unproved-ghost` | its ghost code is not proved | a note |

A loop with no invariant is a note in the text report, but no gap: less is
known after it, and what is proved is still proved.

`never-ends` and `never-called` are step 2's. Each is a question for Z3: is
there a state that meets the precondition, and one that also reaches the
end of the body? They are gaps only when Z3 answers that there is none.
The other answers are not reported: a state Z3 finds may be one no run
reaches, so it does not show that the routine ends. A routine meant never
to return is reported too ([Decision 2](#decisions)).

`never-ends` finds `raise "todo"` and the endless loop above. It does not
find a body that raises for only some inputs. That is for the
contract-change rules (*A new way to fail*, below) and `nex check`.

`assumes` lists what the proof takes as given but is no defect: the
invariants of an object passed in, each function used as a definition, and
each lemma.

### Obligation ids

A loop must be able to say "this one is fixed, that one is new", and an
editor must keep its marks in place while lines move. So an id holds no
line number:

```text
ROUTINE "/" KIND ":" NAME ["#" N]
```

- `ROUTINE` is `name` for a free function or lemma, and `Class.name` for a
  method or constructor.
- `NAME` is the clause's label when it has one, else its source as `nex
  format` writes it.
- `#N` is added from the second obligation on that would have the same id,
  in the order they are listed. Two `x + 1` in one routine are
  `use/overflow:x + 1` and `use/overflow:x + 1#2`.

An obligation inside a loop or called through another routine adds what it
needs to be told apart: `.../invariant-kept:counted`,
`.../callee-require:sum_seq.in_range`.

An id changes when its routine or label is renamed, or its unlabelled
expression is edited. That is right: it is then another obligation. Ids
are for comparing two reports on versions of one file, not for storing for
good.

### Versions

Adding a field, a `kind`, a `why` or a gap is not a new version. Removing
or renaming a field, or changing what one means, is. While `nex verify` is
experimental the version may go up in any release, and the CHANGELOG says
so.

## Contract-change rules

The rules compare two versions of a program: the **baseline**, which a
person approved, and the **candidate**, which a model wrote. They are
checked on the syntax trees, by Nex. They are not instructions to the
model, which may be told of them but is not trusted to keep them.

### Three levels

| Level | What is in it | A change to it |
|---|---|---|
| **Free** | bodies; loop invariants and variants; `ghost` code; new `assert`s; new lemmas; new private routines | is accepted |
| **Proposed** | class invariants; contracts of private routines; a baseline `assert` or lemma | is accepted for the rest of the loop, and must be approved at the end |
| **Locked** | contracts of public routines and constructors; signatures; everything a locked contract's meaning rests on | is not made: the loop stops and asks |

A loop invariant is free because it cannot hide anything: a wrong one is
not proved, and one that says too little leaves the postcondition
unproved. The same holds of a variant, a lemma, and ghost code.

A class invariant is not free. It is checked, so it cannot be false. But a
stronger one binds every routine and heir, and removing one drops a
promise. It is not locked either, because finding a missing one is the
most common useful repair, as in `Stack`.

A model that needs a locked change says so, with the change and the
obligation that needs it. For `make`, that is
`require positive: capacity > 0`, for
`Stack.make/class-invariant:positive_capacity`.

### What a contract rests on

A clause can keep its text and change its meaning. So these are locked too,
when a locked contract reads them, directly or through one another:

- the body and contract of a function or query it calls, such as `max_of`
  above;
- the condition of a refinement type (`declare type Quantity = Integer
  where n: n > 0`) in the signature or the clause;
- a constant, and the type of a field;
- the parents of a class, since a routine inherits its contracts from
  them;
- an `extend` that adds a routine the clause calls.

What a clause reads is worked out from the baseline. A function only the
body calls stays free.

Files that the program interns, top-level statements, and tests are locked
as a whole. So is every file the person did not name.

### Which way a contract changed

"The precondition changed" is little help to the person deciding. The
question is who is worse off:

| Change | Clause by clause | Who is affected |
|---|---|---|
| `require` accepts more | old implies new | no caller; the body must handle more |
| `require` accepts less | new implies old | **callers**, who must now meet it |
| `ensure` promises more | new implies old | no caller; heirs must keep it |
| `ensure` promises less | old implies new | **callers**, who may rely on it |
| neither implies the other | | **callers** |
| both imply each other | | nobody: it is reworded |

The implications are asked of Z3, over all the clauses together, with the
class invariant known. The two `ensure`s are compared where the old
`require` holds, since callers of the old contract are the ones who may be
hurt. When Z3 cannot tell, the answer is "not known", and the change is
treated as one that affects callers.

For contracts over values, a lemma already asks this question. This one is
not proved, with `capacity is -1` as the reason, which says that `make`
now accepts less:

```nex
lemma accepts_as_much(capacity: Integer)
do
ensure
  positive: capacity > 0
end
```

A lemma is not enough in general. One that takes an object is reported as
"not proved as a lemma: it is not pure", and one cannot read `old`. So the
comparison is a query of its own, built by nex.prove from the two
contracts.

Every change to a locked contract is asked about, even one that affects no
caller. The direction decides how it is shown, not whether.

### A new way to fail

Contracts say nothing about some things a caller would notice. Each of
these, in the candidate and not in the baseline, is **proposed**:

- a `raise`, or a `rescue`, in a routine that had none;
- an effect: files, the network, the clock, tasks, or Java, as `nex check`
  decides it;
- a gap, or an obligation that was proved and no longer is;
- a public routine or class that is new.

The third is seen by comparing two reports of `nex verify --json`, which is
for the loop to do: `nex contracts` proves nothing.

A public routine or class that is gone is **locked**. Its contract is gone
with it, which is worse for callers than any clause less.

A routine that is new, or whose baseline body is a placeholder, has no
baseline to compare with, so the first three are shown whenever they
appear.

### How a change is shown

`nex contracts BASELINE CANDIDATE` compares two files and prints what needs
a decision:

```text
$ nex contracts stack.nex stack.new.nex
stack.new.nex: 2 contract changes

  LOCKED    make (constructor of Stack), line 17
            + require positive: capacity > 0
            accepts less: callers must now show capacity > 0
            a call this no longer allows: make(0)

  PROPOSED  Stack, line 83
            + invariant counted: items.length = top_index + 1
            promises more: each routine of Stack, and of its heirs, must keep it

  free: the body of clear
```

It exits with 0 when nothing needs a decision, 1 when something does, and
2 when the files cannot be compared. `--json` gives the same as data, with
`level`, `routine`, `clause`, `change`, `direction` and `example`. It is
useful without any model: in a code review, or a build script that stops a
pull request from quietly weakening a contract.

### Is the contract worth proving?

The rules keep a contract from getting weaker. They do not say it was
strong enough to begin with. For that, Nex can change the finished body in
small ways (`>` to `>=`, `a` to `b`, a statement left out) and verify each
changed one. A changed body that is still proved, and that a run shows to
give another result, is something the contract allows:

```text
  biggest, line 1
    its whole body can be `result := 9223372036854775807`
      biggest(0, 0) returns 9223372036854775807, and yours returns 0
```

Either the difference does not matter, or a clause is missing. Only the
person knows which. This is a command of its own, `nex weak`, and works on
any routine `nex verify` proves, whoever wrote it.

## The loop

```text
nex-repair FILE [--routine NAME] [--rounds N] [--unattended]
```

`nex-repair` is a program of its own, not a command of `nex`. It knows Nex
only through `nex verify --json`, `nex contracts --json`, `nex weak --json`
and `nex check`, so the compiler holds no API keys and makes no calls to a model.

1. Take the file as the baseline.
2. Verify it. Give the model the source, the report, and the levels.
3. Take its edit. Compare it with the baseline. A locked change stops the
   loop and is put to the person; it is never made silently.
4. Verify the candidate. Tell the model which obligations are fixed, which
   are new, and which remain.
5. Repeat from 3, until it is done, or a limit is met.

**Done** means all of these: every call and obligation is proved; there
are no gaps; `nex check --strict` finds no failure; and the person has let
each weak contract pass, and approved each proposed change. Otherwise the loop ends as **not done**, and lists what
is left. It never describes an unknown as proved.

**Limits.** The loop stops after N rounds, or when two rounds leave the
same set of ids unproved. It keeps the best candidate, not the last.

**Running code.** `nex check` runs what the model wrote. It does not call
routines that may reach outside the program unless told to, and the loop
never passes `--allow-effects`.

**The model** is reached through a small interface: a prompt in, an edit
out. The loop holds no provider's details, and its tests replay recorded
answers, as `examples/coding_agent` does.

**The editor** comes last. The VS Code extension and `nex lsp` can show
each obligation's result beside its line, from the JSON report, and each
contract change for approval, from `nex contracts --json`. A separate IDE
is not proposed.

## Not covered

- Writing the first contract from a description. The loop starts from one.
  A drafted contract is all new, so every clause of it needs approval.
- Repairs across several files.
- What a contract cannot say, such as speed or what is printed.

## Alternatives

- **Parse the text report.** It needs no change to Nex, but the text is
  meant to change ("its report may change"), and it has no ids and no
  notes on `never-ends` or `never-called`.
- **SARIF**, the format many code scanners write. Editors and code hosts
  read it, but it is built around findings: it has no natural place for a
  proved obligation, a counterexample, or what a proof assumes. It can be
  made from this format later.
- **Tell the model not to change contracts.** It costs nothing and mostly
  works. But the loop rewards a clean report, and "mostly" is not enough
  for the one thing the person relies on.
- **Lock every contract.** It is simpler, and `Stack` could not be
  repaired.
- **Compare contracts as text.** It cannot tell a rewording from a
  weakening, so each would need the same care from the person. It is the
  fallback where Z3 cannot tell.

## Decisions

1. **Should gaps count under `--strict`?** *Decided: (a).* Today a statement that is not
   followed does, and a loop with no variant does not. Either:
   - **(a)** every gap makes `--strict` exit with 1. *Recommended*:
     `raise "todo"` should not pass a strict check. It can break a build
     that passes today, so it needs a CHANGELOG entry and a measurement
     over examples/ and lib/ first.
   - **(b)** only the JSON report has them, and the loop looks there.
2. **A routine meant never to return**, such as one that always raises an
   error. *Decided: (a).* Either:
   - **(a)** it is a gap like any other, which the person approves.
     *Recommended* to start with.
   - **(b)** it can say so, with `ensure false` or a new keyword.
3. **Where the baseline comes from.** *Decided: (a).* Either:
   - **(a)** two files, as shown. The loop keeps its own copy, and git can
     provide one. *Recommended*: Nex then needs to know nothing of git.
   - **(b)** a git revision, `nex contracts --against main FILE`.
4. **Are class invariants proposed or locked?** *Decided: proposed.* They are *proposed* above.
   Locking them is safer for a class with heirs in other files, which the
   loop does not see. A middle way is to lock them only for a class that
   is not `sealed`.
5. **Is the repair loop part of Nex?** *Decided: (a).* Either:
   - **(a)** a separate program that uses `nex verify --json` and `nex
     contracts --json`. *Recommended*: it changes as fast as models do,
     and it keeps API keys and network calls out of the compiler.
   - **(b)** a command of `nex` itself.

## Plan

Each step is useful without the ones after it.

1. **`nex verify --json`**, with ids, and the gaps that are notes today.
   `verify-file` already returns the calls and the routines as data, so
   this is a second way to write them, beside `print-report` and
   `print-routines`. Under `--strict` these gaps now give exit status 1:
   measure examples/ and lib/ before and after, and say so in the
   CHANGELOG.

   *Done:* nex.verify/verify-data verifies and prints nothing; the text
   report and nex.verify-json are both made from it. routine-gaps lists a
   proof's gaps, for the notes, the JSON and `--strict` alike. One gap was
   not a note before: `not-checked`, a routine nex.prove does not follow at
   all, which the text report now names too. The JSON `status` is `proved`
   just when `--strict` exits with 0, but under `--no-z3`, where `--strict`
   speaks only for the calls. With Z3 missing, or not able to run,
   `--strict` fails for a file with routines. Tests in test/nex/verify_json_test.clj. Over
   examples/ and lib/ (324 files), the JSON has the counts, results and
   lines of the text report, and no id twice in a file (8,481 ids). Of 61
   files that passed `--strict`, 50 still do. Of the 11 others, 9 have a
   routine that is not checked, and 2 a loop with no variant.
2. **`never-ends` and `never-called`**, in both reports, and
   under `--strict`.

   *Done:* nex.prove/obligations keeps what is known where a routine's body
   starts and where it ends (`:starts`, `:ends`), and nex.verify,
   ask-unreached, asks Z3 whether anything meets it. It is asked with a
   small work limit (nex.z3/reach-rlimit): with the full one, looking for a
   state that does get there took longer than all the obligations, and
   found no more gaps. A class invariant that can never hold gives its
   methods `never-called` too. Over examples/ and lib/, no result changed,
   and the time grew by about 9%. Five routines have `never-ends`, each
   rightly: four only raise an error, and one loops for ever on purpose.
   None has `never-called`. The 50 files that passed `--strict` still do.
3. **`nex contracts`, comparing trees**: the levels, what a contract rests
   on, and new ways to fail. The direction is "not known" for any clause
   that is not the same.

   *Done:* nex.contract-changes, documented in docs/cmd/contracts.md. The
   direction is known without Z3 where clauses are only added or only
   taken away. A public routine that is gone is locked, where
   the first draft had it proposed; a gap or a proof that is lost is left to the loop.
   Tests in test/nex/contract_changes_test.clj. Each file of examples/ and
   lib/, compared with itself and with its formatted text, has no change,
   and each of their 2,241 clauses, taken out one at a time, is reported.
4. **The direction of a change**, asked of Z3, with an example call.

   *Done:* nex.contract-directions. The query is not built by nex.prove, as
   the text above has it: the clauses are put to the verifier as functions
   that require the one contract and assert the other, with the fields and
   each `old` value as parameters. So the example is one that was run. A
   clause that needs its object is checked in a method of its class, with
   no example. When what a clause reads has changed too, nothing is
   claimed. Tests in test/nex/contract_directions_test.clj. On over 1,000 random
   changes of clauses over Integers, no direction disagreed with trying
   each value from -12 to 12. Of 348 changes in examples/ and lib/ that
   only turn a comparison around, 331 are found to be the same, 17 are not
   known and none is wrong. In the editor it comes a moment after the
   change, from a run of its own.
5. **The loop**, `nex-repair`, with recorded answers in its tests.

   *Done, before step 4*, which it does not need: tools/nex-repair, written
   in Nex. A locked change is asked about once: after that only if
   something locked differs from the version approved. With nobody to
   ask, the run stops there, or with `--unattended` refuses the change and
   goes on, for step 6. The file is not touched before the end. The
   model's instructions hold a short guide to proofs in Nex, whose
   examples the checks verify. Its checks use scripted answers.

   *Tried by hand* with gpt-5.6-terra, on four small tasks; not yet with
   Claude. It found the three repairs of `Stack` above in one round, and
   the invariants of a linear search. Asked for a number strictly between
   any `a < b`, it first asked for a stronger `require`, and when that was
   refused said that the contract cannot be met. With `--unattended`, the
   `require` of `make` refused, it made `make(0)` build a stack of size 1:
   proved, since `make` promises nothing. So the bodies that changed are
   now named at the end. Step 7 would find such a contract weak.
6. **A measurement**: 30 to 50 tasks, each a contract with no body, or a
   body with a planted bug. Record how many are done, in how many rounds,
   how often a locked change is tried, and how often a person finds that
   the finished code is wrong. *Go on to step 8 only if this shows the loop
   works.*

   *Done:* 40 tasks in tools/nex-repair/bench, whose
   [README](../../tools/nex-repair/bench/README.md) has the results. In 120
   runs with gpt-5.6-terra, 113 were right, 2 were not finished, and 5 were
   proved and yet wrong. No contract was weakened. So the loop works on
   small routines. All 8 wrong answers, of two models, changed the caller's
   array, which their contracts did not speak of: this is what step 7 is
   for. Not yet measured with Claude, or on larger files.
7. **Bodies that also meet the contract**. *Done.*

   *Part 1 done:* `nex contracts` proposes a change that makes a routine
   change what it was given, when it did not before
   (nex.argument-changes). In the 240 recorded runs of step 6 it names the
   8 wrong answers, and `swap`, which is meant to, and nothing else.

   *Part 2:* `nex weak FILE` (nex.weak-contracts, nex.body-changes). A
   changed body is run before it is proved, which drops most and keeps it
   to a few seconds for a small file. On the answers of step 6 it finds
   all 4 contracts made weak on purpose, and 2 nobody had noticed
   (`insert_sorted` does not say that `x` is in the result). Functions
   that a contract calls are left out: their bodies are part of what it
   says. `nex-repair` runs it when all is proved, on the routines the run
   touched, and shows what it finds before the proposed changes. If the
   person says that it matters, the model is told, and may add a clause,
   which is a locked change like any other. With `--unattended` it is
   shown, and stops nothing. *Tried by hand* with gpt-5.6-terra on three
   weak contracts: each time the person said no, the model added a clause
   that rules the other bodies out.
8. **Results and contract changes in `nex lsp` and VS Code.**

   *Part 1 done:* results (nex.lsp-verify). The server runs
   `nex verify --json` on the saved file when asked, in a process of its
   own, and shows a diagnostic for what is not proved and a code lens at
   each routine. It turned out not to need verifying one routine at a time:
   most files take about two seconds, and a longer one,
   `examples/proofs/fibonacci.nex`, takes ten but holds nothing up.
   Verifying at each save is off unless turned on, since a file written
   without proofs in mind has much that is not proved.

   *Part 2 done:* contract changes (nex.lsp-contracts), compared in the
   server as you type, since nothing is run or type-checked. The client says
   what to compare with. The VS Code extension sends the last commit, so a
   commit is the approval, and Nex itself still only compares two texts.

## Testing plan

- **The two reports agree.** For each file in examples/ and lib/, the
  counts, results and lines in the JSON are those of the text report.
- **Ids.** No two obligations in a report share one. Adding a comment, a
  blank line or an unrelated routine changes none. `nex format` changes
  none.
- **Valid output.** Everything on stdout is one JSON object: with Z3
  missing, with a syntax error, and when the program prints.
- **`--strict`.** Each kind of gap, alone in a file, gives exit status 1
  with `--strict` and 0 without.
- **Cheats.** Each row of *What passes today and should not* is a test, as
  are: a weaker `ensure`; a stronger `require`; a changed `max_of`; a
  changed refinement; a changed parent; an `assert` removed; a `raise` for
  one input only; a public routine made private.
- **Not cheats.** A reworded clause, a renamed parameter, and clauses in
  another order have no direction. A stronger loop invariant is free.
- **Planted bugs.** Compare only the first clause; swap the direction of
  `require`; compare `ensure`s without the old `require`; treat "not
  known" as "reworded"; leave out what a called function calls.
- **`Stack`**, from start to end: the locked `require`, the proposed
  invariant, the free change to `clear`, and 33 obligations proved.
- **Full suite**, after each step.
