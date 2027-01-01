# Repairs of the ledger's core, recorded

Seven runs of [`nex-repair`](../../README.md) with `gpt-5.6-terra`, on
1 January 2027, on damaged copies of
[`ledger_core.nex`](../../../../examples/ledger/ledger_core.nex). They can be
replayed without a key, a network or any cost:

```bash
replay rounding-bug          # with the answers given then
replay rounding-bug --ask    # asking you instead
NEX=nex replay rounding-bug  # with the nex on the PATH, not this checkout's
```

| Run | Starts with | Answer to the question | Ends |
|---|---|---|---|
| `no-body` | `fee_for` returns 0 | not asked | done, round 1 |
| `rounding-bug` | the fee rounds down | not asked | done, round 1 |
| `all-bodies` | every body is a placeholder | `y` | done, round 1 |
| `all-bodies-refused` | the same | `n` | not done: the model says it cannot be |
| `weak-contract` | `can_settle` promises too little, and always says yes | `y` | done, round 1 |
| `weak-contract-refused` | the same | a reason, which refuses | not done: the model says it cannot be |
| `impossible` | the fee must be exact, in whole cents | not asked | not done: the model says it cannot be |

Each folder has the file the run started from, the prompts and answers
(`run.json`), and what the person answered (`answers`). With `--ask`, other
answers than those recorded can lead where the recording has no more to say.

In `weak-contract` the model's new promise lets a transfer of 0 cents
through, which the real ledger's core does not. All is proved.

These are single runs. [The benchmark](../README.md) says how often the loop
works.
