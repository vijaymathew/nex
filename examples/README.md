# Nex Language Examples

Example programs demonstrating the features of the Nex programming language.
Every example here is a plain Nex script — run one with:

```bash
nex examples/basics_example.nex
```

## Language tour

Each of these is self-contained and prints its results, so the quickest way to
read one is to run it alongside the source.

- **postcard.nex** — nearly all of Nex's syntax in one small program, in the
  spirit of the Smalltalk syntax postcard. It is the program on the website's
  [syntax postcard](https://schemer.in/nex/syntax.html); keep the two the same
- **basics_example.nex** — arithmetic, comparison and logical operators,
  strings, operator precedence, and a first class
- **let_example.nex** — local variables: `let` to declare (typed or inferred),
  `:=` to assign
- **gcd_example.nex** — the full loop construct (`from` / `invariant` /
  `variant` / `until` / `do`) and grouped parameter syntax, `gcd(a, b: Integer)`
- **contracts_example.nex** — Design by Contract end to end: `require`,
  `ensure` (including `old`), and class `invariant`, with each violation caught
  and reported
- **inheritance_example.nex** — single inheritance, redefining a feature,
  calling the parent's version via `Parent.feature(...)`, inherited contracts,
  and multiple inheritance
- **create_example.nex** — the `create` clause: several creation procedures per
  class, default initialization, and creation preconditions
- **parameterless_calls_example.nex** — why `counter.increment` takes no
  parentheses, and why that makes fields and functions interchangeable
- **generics_example.nex** — `Box [T]`, `Pair [F, S]`, and constrained
  parameters, `Sorted_List [G -> Comparable]`
- **arrays_maps_example.nex** — `Array [T]` and `Map [K, V]`, their literal
  syntax, and nesting them

## Projects

- **neural_network/** — a next-letter predictor: a small neural network with
  hand-written backpropagation, trained on a word list, with an interactive
  word-completion program and a step-by-step tutorial (PDF)
- **digital_map/** — digital maps and navigation on an imaginary island:
  latitude and longitude, map projection, drawing with label placement,
  breadth-first search, Dijkstra and A*, turn-by-turn directions, and a live
  map in a window where a simulated traveller follows the route (and gets
  rerouted after a wrong turn), with a step-by-step tutorial (PDF)
- **datalog/** — a Datalog engine: facts, rules and questions, a lexer and
  recursive-descent parser, matching and joins, naive and semi-naive
  evaluation to a fixpoint, safe rules, negation evaluated one stratum at a
  time, an index, and explanations of why each answer holds, with a
  step-by-step tutorial (PDF)
- **coding_agent/** — a coding agent: a program that gives Claude tools to
  read, search, edit and test a project, and fixes a bug in a small sample
  project; the agent loop, a sandboxed workspace, safe edits, commands with
  time limits, permissions, the Messages API over HTTP, and recorded
  sessions you can play back without an API key, with a step-by-step
  tutorial (PDF)
- **ledger/** — a REST service that moves money between accounts, kept in
  SQLite: the rules of a transfer are proved by `nex verify`, and the
  database and the API around them are tested, with many transfers at once
- **tiny_prover/** — how `nex verify` and Z3 prove a routine, built from
  nothing: a verifier for a part of Nex (symbolic execution, obligations,
  loop invariants and contracts) and the solver under it (Tseitin clauses,
  DPLL, CDCL, equality and linear arithmetic theories, DPLL(T)), which
  finds the same bugs as `nex verify`, with a step-by-step tutorial (PDF)

## Data structures

- **stack.nex** — a generic array-backed stack with full contracts
- **apl.nex** — array-oriented operations in the APL style
- **constraint_propagation.nex** — SICP 3.3.5: a network of constraints and
  connectors that converts Celsius to Fahrenheit in either direction

## Library and tooling

- **graphics_example.nex** — `graphics/Canvas`: a scene saved as a PNG, then a
  short bouncing-ball animation in a window
- **graphics_input_example.nex** — a sketchpad: drawing with the mouse, keys to
  change color and clear
- **graphics_sprite_example.nex** — a rocket sprite (`assets/ship.png`) flown
  with the arrow keys and dragged with the mouse
- **audio_example.nex** — `audio/`: a generated beep, notes played live on the
  MIDI synthesizer, and a tune written in code (no sound files needed)
- **io_text_example.nex**, **io_binary_example.nex** — file I/O
- **echo_server.nex**, **echo_client.nex** — TCP sockets
- **http_server.nex**, **http_client_to_server.nex** — HTTP
- **notes_example.nex** — the `note` clause for feature metadata
- **with_example.nex** — the `with` statement
- **formatted_example.nex** — canonical layout produced by `nex format`
- **docgen_comprehensive.nex** — doc comments consumed by `nex doc`
- **emacs_demo.nex** — a syntax-highlighting sampler for `nex-mode.el`
- **demo_repl.md** — a walkthrough of an interactive REPL session

## Longer collections

- **programming_in_nex/** — worked solutions to the end-of-chapter exercises in
  *Programming with Nex*, one directory per chapter
- **beyond_code/** — larger programs that go past single-feature demos
- **tight_core_open_edge/** — the Appendix B capstone from *Tight Core, Open
  Edge*: a constrained order core, an open pricing edge, a contract
  membrane, fulfillment routing by unification and search, and a thin
  imperative shell, with `check.nex` exercising every region

## Running

```bash
nex examples/<file>.nex              # compiled JVM backend (the default)
nex examples/<file>.nex --interpret  # tree-walking interpreter
nex compile jvm examples/<file>.nex  # build a standalone jar
```
