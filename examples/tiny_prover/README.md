# How a Solver Proves a Program, in Nex

`nex verify` proves that a routine keeps its contract for every input, or
finds a call that breaks it. It does that by asking Z3, a solver. This
project builds a small verifier and a small solver of its own, in Nex,
from nothing, to show how that works inside: how a routine becomes
formulas, and how a program can be sure that a formula has no solution
without trying every one.

```
nex tiny_prove.nex samples/middle.nex          # prove a file, or break it
nex tiny_prove.nex samples/add.nex --all       # list the proved obligations too
nex tiny_prove.nex samples/clamp.nex --show    # print each question the solver is asked
nex checks.nex                                 # 27 checks of everything
```

```
$ nex tiny_prove.nex samples/middle.nex
samples/middle.nex: 1 routine, 3 obligations
  proved   2
  failed   1

  middle, line 1
    line 5    FAILED  `low + high` fits in an Integer
              middle(1, 9223372036854775807) breaks it
```

It reads real Nex, and its verdicts are those of `nex verify` on the same
files. No library is used beyond Nex's own `Big_Integer`. Everything is
written out:

- a lexer and a recursive-descent parser for a part of Nex;
- symbolic execution: path conditions, `if` joined with `ite`, an
  obligation for each operation that may overflow or divide by zero, each
  `assert` and each postcondition, loops judged by their invariants and
  variants, and calls by their callees' contracts;
- SAT: a truth table, the Tseitin transformation to clauses, DPLL, and
  CDCL with 1-UIP conflict analysis, backjumping and activity-based
  decisions;
- theories: equality with uninterpreted functions (union-find and
  congruence closure), Ackermann's reduction, and linear integer
  arithmetic (Fourier-Motzkin elimination over exact fractions, with
  branch and bound);
- DPLL(T): the SAT solver and the arithmetic theory together, with
  purification of `ite`, division and calls, and every model checked
  against the formula before it is believed.

The tutorial `tutorial/tiny_prover_tutorial.pdf` builds all of it step by
step, for a reader who programs well but has never met a SAT solver.

## What it proves

`tiny_prove` reads functions with `Integer` and `Boolean` parameters and
results, with `require`, `variant` and `ensure`; `let` and assignment,
`if`/`elseif`/`else`, `assert`, `raise`, and
`from ... invariant ... variant ... until ... do ... end` loops; and
expressions with `+ - * / %`, comparisons, `and`, `or`, `not`, `implies`,
`when ... then ... else ... end`, calls, `Integer.MIN` and `Integer.MAX`.

Each obligation is *proved*, *failed* with a call that breaks the routine,
or *unknown* with the reason: the solver's counterexample may lie in a
state no run reaches (a loop known only by its invariant, a call known
only by its contract), or depend on a product or remainder of variables,
which the solver treats as a value it knows nothing of.

## Files

| File | What it does |
|---|---|
| `terms.nex` | Terms and formulas as data; printing them; evaluating them in a model |
| `lexer.nex` | Cutting Nex text into tokens |
| `parser.nex` | Routines, statements and contracts, with expressions as terms |
| `symbolic.nex` | Running a routine on symbols; obligations; loops and calls |
| `sat.nex` | A truth table, and DPLL |
| `cnf.nex` | The Tseitin transformation to clauses |
| `cdcl.nex` | Conflict-driven clause learning |
| `theory.nex` | What a theory solver does for the SAT solver; explaining a clash |
| `euf.nex` | Equality and uninterpreted functions; Ackermann's reduction |
| `arith.nex` | Linear integer arithmetic: Fourier-Motzkin, branch and bound |
| `smt.nex` | DPLL(T): purifying, clauses with arithmetic atoms, the checked model |
| `tiny_prove.nex` | The command line |
| `checks.nex` | Executable checks of all of the above |
| `samples/` | Routines to prove: `middle`, `clamp`, `add`, `largest`, `gcd`, and fixed or weakened versions |

## The tutorial

The tutorial's LaTeX source, `tutorial/tutorial.tex` and the chapters it
inputs, is also the source of the code: every line of every `.nex` file,
the samples included, appears in it, in the order a reader adds it.

```bash
cd tutorial
python3 build.py            # rebuild the code from the tutorial, run every
                            # program, compare with ../*.nex, typeset the PDF
python3 build.py --no-pdf   # everything except typesetting
python3 build.py --pdf-only # only typeset, using the last build's outputs
python3 build.py --sync     # also copy the tutorial's code into the project
```

The programs run with the `nex` on the PATH, or with the command in the
`NEX` environment variable, which must be an absolute path, since each
program runs in a folder of its own (`NEX=$PWD/../../../bin/nex` for this
checkout's own). Building the PDF needs `pdflatex` (TeX Live). Every output
in it comes from running the code as printed.
