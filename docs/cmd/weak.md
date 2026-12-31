# Finding Weak Contracts

```text
nex weak FILE [options]
```

Looks for contracts that say too little. A proof is only as good as the
contract: if it leaves something out, a wrong body is proved too, and
[`nex verify`](verify.md) cannot tell.

`nex weak` takes each routine that `nex verify` proves and changes its body
in small ways. When a changed body is proved as well, and does something
else when it is run, it is shown, with a call that tells the two apart:

```text
$ nex weak biggest.nex
biggest.nex: 1 contract tested, 1 met by a body that does something else

  biggest, line 1
    its whole body can be `result := 9223372036854775807`
      biggest(0, 0) returns 9223372036854775807, and yours returns 0

Each of these is proved too. Either the difference does not matter, or the
contract lacks a clause that says so.
```

Here `biggest(a, b)` promises only `result >= a and result >= b`. With
`one_of_them: result = a or result = b` added to its `ensure`, no other body
is found.

Only you can say whether a clause is missing. A contract may leave something
open on purpose, such as which of two equal elements is found.

## What is changed

- The whole body: left empty, or replaced by `result := ` a parameter or a
  simple value.
- One statement: left out, or with another value of the same type,
  also as an element of an array written out, `[a, b]`.
- One condition: always true, always false, or with another comparison.
- One operator or number: `+` for `-`, `and` for `or`, `1` for `0`.

A loop's invariant and variant, an `assert` and ghost code are left as they
are. At most three changed bodies are shown for a routine.

To compare two bodies, both are run with calls made as
[`nex check`](check.md) makes them. What is compared is the result, each
array, set or map passed in, and for an object its public fields and what
its public queries return.

## What is not tested

The report names these:

- a routine with no `ensure`, since it promises nothing
- a routine that `nex verify` does not prove, or proves with a
  [gap](verify.md#gaps)
- a private routine, or one no call could be made of, such as one that may
  use files, the network, the clock, threads or Java
- a function that a contract calls: what its body does is part of what that
  contract says

[`nex-repair`](../../tools/nex-repair/README.md) runs this on the routines
it touched, and asks about what is found.

**Finding nothing does not show that a contract is strong.** Only small
changes are tried, one at a time, and a loop's invariant must hold for the
changed body too. So a body written in quite another way is not found.

## Options

| Option | Meaning |
|---|---|
| `--routine NAME` | Test only this routine, as `name` or `Class.name`; give it again for each other one |
| `--seconds N` | Time limit for the whole run (default 60) |
| `--seed N` | Seed for the calls that are made (default 1) |
| `--json` | Write the report as JSON |

It needs Z3, as `nex verify` does.

## Exit status

| Status | Meaning |
|---|---|
| 0 | No contract was found that another body meets |
| 1 | One was |
| 2 | The file could not be tested: a wrong option, a syntax or type error, or no Z3 |

## The JSON report

```json
{
  "format": "nex-weak",
  "version": 1,
  "file": "biggest.nex",
  "status": "weak",
  "routines": [
    {
      "id": "biggest",
      "line": 1,
      "state": "weak",
      "tried": 18,
      "bodies": [
        {
          "line": null,
          "whole": true,
          "was": null,
          "now": "result := 9223372036854775807",
          "text": "its whole body can be `result := 9223372036854775807`",
          "example": {
            "before": [],
            "call": "biggest(0, 0)",
            "what": "result",
            "changed": "9223372036854775807",
            "own": "0",
            "text": "biggest(0, 0) returns 9223372036854775807, and yours returns 0"
          }
        }
      ]
    }
  ]
}
```

- `status` is `weak`, `none-found`, `no-prover` or `error`, with `errors`.
- `state` is `weak`, `none`, `no-ensure`, `not-proved`, `not-run`,
  `read-by-contracts` or `no-time`.
- `now` is null when the statement `was` is left out, or the body is empty.
- `before` has the statements to run before `call`.
- `what` is `result`, `argument NAME`, `field NAME` or `query NAME`.
