# nex-repair

Repairs a Nex file: it asks a model, Claude by default, for a new version, over and over, until
[`nex verify`](../../docs/cmd/verify.md) proves it and
[`nex check`](../../docs/cmd/check.md) finds no failure. A change to a
contract that callers rely on is made only if you approve it.

It is a program of its own, written in Nex. The compiler never calls a
model; this knows Nex only through `nex verify --json`,
`nex contracts --json`, `nex weak --json` and `nex check`.

```text
$ tools/nex-repair/nex-repair stack.nex
4 things to repair:
  Stack.make, line 78: invariant positive_capacity: max_size > 0, where it ends
    unknown: Z3 finds it fails when capacity is 0
  ...

Round 1: asking claude-opus-5-6
  | `make` accepts a capacity of 0, which the invariant forbids, ...
  32 proved, 1 left to repair

LOCKED  make (constructor of Stack), line 19
  + require positive: capacity > 0
  accepts less: callers must now meet it too
  a call this no longer allows: make(0)

Approve? [y / n / what to do instead] y
```

Any answer but `y`, `n` or an empty line is taken as the reason you refuse,
and the model is told it.

## Setting up

It needs a `nex` with Z3, and credentials for the API of the model:

```bash
export ANTHROPIC_API_KEY=...      # or a login token, from the ant CLI:
export ANTHROPIC_AUTH_TOKEN=$(ant auth print-credentials --access-token)
```

`ant auth login` signs in without an API key; the CLI is described at
<https://platform.claude.com/docs/en/cli-sdks-libraries/cli/quickstart>. A
login token lasts a short while, so print it just before a run.

With `--model gpt-5.6-terra`, or another `gpt-...` model, it asks OpenAI
instead, with the key in `OPENAI_API_KEY`.

**The whole file is sent to the API of the model you use**, Claude's unless
you name another, and you pay for the tokens; a run ends by saying how many it used. The default model, Claude Opus 5.6,
needs an organization with 30-day data retention: without it, use
`--model claude-opus-5-5`. If a safety check declines a request, the API
tries it again on another Claude model.

## Options

| Option | Default | Meaning |
|---|---|---|
| `--routine NAME` | | Repair only this routine, and make no other worse |
| `--rounds N` | 6 | The most answers to ask for |
| `--unattended` | | Ask nobody: refuse each locked change, show weak contracts, and go on, and leave a version with proposed changes for you to read |
| `--model ID` | `claude-opus-5-6` | Which model: a `claude-...`, or a `gpt-...` one |
| `--effort LEVEL` | `medium` | How hard it thinks: `low`, `medium`, `high`, `xhigh` or `max` |
| `--record FILE` | | Save the prompts and answers |
| `--replay FILE` | | Use the answers of a recorded run: no network, no cost |

`NEX` names the `nex` to use, if not the one on the PATH.
`ANTHROPIC_BASE_URL` or `OPENAI_BASE_URL` sends requests to another address,
such as a proxy.

## What it does

Each round it verifies the model's version, and compares it with your file:

- A **locked** change, such as a new `require` of a public routine, is put
  to you at once. If you approve it, it is not asked about again.
- **Proposed** changes, such as a class invariant, or a routine that now
  changes an array it was given, are put to you at the
  end, when all is proved.
- **Weak contracts** are shown just before that. For each routine the run
  touched, [`nex weak`](../../docs/cmd/weak.md) looks, for up to 30 seconds,
  for another body that meets the contract and does something else. `y` lets
  the contract pass. Any other answer goes back to the model, which can add
  the clause that is missing; you are asked about the clause too.
- Bodies and loop invariants are the model's to change. Those it changed
  are named at the end: a body can do something new that no contract
  speaks of.

[Comparing Contracts](../../docs/cmd/contracts.md) says what is in each.

It is **done** when every obligation is proved, there is no
[gap](../../docs/cmd/verify.md#gaps), `nex check --strict` finds nothing,
and you have approved what needed it. Only then is your file changed. It
stops without being done after `--rounds`, when two versions in a row leave
the same things unproved, or when the model says the contract cannot be
met. The best version is then in `NAME.candidate.nex`, beside your file.
Move or delete it before the next run.

It exits with 0 when done, 1 when not, and 2 when it could not start.

## Keep in mind

- **It runs the model's code**, since `nex check`, `nex weak`, and `nex verify`
  when it confirms what Z3 finds, call its routines. They do not call one that may
  use files, the network or the like. They go by the names a routine
  calls, so this is a precaution and not a sandbox.
- **A proof is as good as the contract.** With `ensure result >= a` alone,
  `result := a` is a proved `max`. Read the contract, not only the report.
  Such a body is looked for before the end, but only small changes are
  tried: finding none does not show that the contract says enough.
  In one run, with a `require capacity > 0` refused, the model made
  `make(0)` build a stack of size 1: proved, as `make` promised nothing.
  In others it changed the caller's array to make its result. No proof
  notices that, so you are asked about it.
- `nex check --strict` counts any exception as a failure. A routine that
  raises one on purpose, for an argument its `require` allows, is never
  done.
- One file at a time. What the file interns is used, not repaired.

## Files

| File | What it does |
|---|---|
| `nex-repair` | Runs `nex_repair.nex` (bash) |
| `nex_repair.nex` | The command line |
| `repair.nex` | The loop, and what the model is told each round |
| `guide.nex` | The model's instructions, with a short guide to Nex proofs |
| `nex_tool.nex` | Running `nex`, and reading its reports |
| `person.nex` | Who approves changes |
| `model.nex` | A model as the loop sees it, and recordings |
| `http_model.nex` | What the two below share: a request, tried again when busy |
| `claude_model.nex` | Claude's Messages API |
| `openai_model.nex` | OpenAI's Responses API |
| `text.nex` | JSON, files and text |
| `checks.nex` | Checks of all of this, with no model and no network |
| `models.nex` | Which class asks which model |
| `bench.nex`, `bench/` | [How well it does](bench/README.md), on 40 small tasks |

`nex checks.nex` runs all the checks, and `nex checks.nex stack` one group.
