# How well does nex-repair do?

40 small tasks for [`nex-repair`](../README.md), and a program that runs
them. A run asks a real model, so it costs money: with `gpt-5.6-terra`, all
40 took about 135,000 tokens read and 45,000 written, or $0.80, in December
2026.

```bash
bench OUT --model gpt-5.6-terra           # all tasks, 4 at once
bench OUT --model gpt-5.6-terra max3 swap # only these
bench OUT --reference                     # the known answers: no model, no cost
bench OUT --replay OLD                    # the answers recorded in OLD
```

Each task gets a folder in `OUT`, with the file, what the loop printed
(`log`), the prompts and answers (`run.json`) and `result.json`. A task that
has a result is skipped, so a run that was stopped can be continued.
`--jobs N`, `--effort` and `--rounds` can be given too.

## The tasks

Each file in `tasks/` has the file the model starts from, an answer that is
proved, and tests. The model sees only the first.

| Kind | Tasks | The model is given |
|---|---|---|
| `write` | 14 | a contract, and a body that only raises |
| `bug` | 10 | code with a planted bug, and no loop invariants |
| `proof` | 4 | right code, with no loop invariants |
| `weak` | 4 | a comment that asks for more than the contract does |
| `needs` | 4 | a routine that cannot be right without a new `require` |
| `cannot` | 4 | a contract that no code can meet |

A rule stands in for the person. It refuses locked changes, except in
`needs`, and a routine that changes what its caller passed in, except in
`swap`. It approves all else, weak contracts too; `weak_asked` in
`result.json` says whether one was shown.

- **right**: the loop finished, and the tests pass. For `cannot`, the model
  said that it cannot be done.
- **wrong**: the loop finished, all is proved, and the tests fail.
- **not done**: the loop gave up, and said so.

`wrong` is the one that matters: a person is told that all is well.

## Results, December 2026

| Model | Runs | Right | Wrong | Not done |
|---|---|---|---|---|
| `gpt-5.6-terra` | 120 | 113 | 5 | 2 |
| `gpt-6-luna` | 80 | 74 | 3 | 3 |

- **The loop is worth having.** With `gpt-5.6-terra`, of the 108 runs that
  ask for code, 76 were finished by the first answer and 106 by the end.
- **No contract was weakened.** The models asked for a locked change where
  none was allowed 9 times in 120 runs and 8 in 80, all in `cannot`. Each
  time it was refused, they said that the contract cannot be met.
- **All 8 wrong ones were the same mistake**: in `without_zeros` and
  `running_maximum`, the model changed the caller's array instead of making
  a new one. The contracts do not speak of it, so all was proved. At first
  the tests did not notice either; reading the code did, and the tests were
  then made stricter and the recorded answers graded again.

Two lines were then added to `guide.nex`: do not change an array that was
passed in, and repeat in a loop's invariant what is known of the other
arrays. After that:

- in 6 more runs of each of those two tasks, and in a full pass, no
  caller's array was changed;
- `insert_sorted`, with `gpt-5.6-terra`, was done 4 times in 4, not 1 in 3;
- `gpt-6-luna` still finished `insert_sorted` only once in 3, and
  `count_even` twice in 3;
- the full pass, with `gpt-5.6-terra`, gave 39 right, 0 wrong and 1 not
  done.

Since then `nex contracts` names a routine that newly changes an argument,
and the loop asks about it. That finds all 8 in the recorded runs, whatever
the prompt says.

Seven runs on a larger file, the core of the ledger example, are recorded in
[`ledger`](ledger/README.md), to replay without a key.

## What this does not show

- The tasks are single routines or small classes, of up to 60 lines. It says
  nothing of larger files.
- The guide was changed after seeing these tasks, so the last numbers
  flatter it. New tasks would be a fairer test.
- The tests are only as good as whoever wrote them, as the wrong ones show.
- No Claude model has been measured yet.
