# Running a Program

```text
nex FILE [--interpret] [--skip-contracts] [--max-errors N] [--classpath ENTRIES] [program-args...]
```

Parses, type-checks and runs `FILE`. The program is compiled for the JVM
in memory and run there. Nothing is written to disk; to get a JAR, use
[`nex compile jvm`](compile.md).

`FILE` is a `.nex` file, or any file whose first line starts with `#!` (see
[Scripts](#scripts)).

A program with a syntax or type error does not run. Type checking reports
up to 10 errors at once, at most one per routine or top-level statement.

## Options

### `--interpret`

Runs the program on the tree-walking interpreter instead of compiling it.
The interpreter supports every construct, including the few the compiled
backend does not. Without this option, a program that uses such a construct
is reported as an error that names the construct and suggests
`--interpret`.

### `--skip-contracts`

Turns `require`, `ensure`, class `invariant` and loop `invariant` and
`variant` checks into no-ops. A bare `assert` still runs. This option is
meant for a trusted build where speed matters. It is risky wherever input
is untrusted or bugs may remain.

A call whose constant arguments can never meet a precondition is normally a
type error. It is accepted with this option, since the precondition is not
checked. Refinement types are still checked, both by the type checker and
when the program runs.

### `--max-errors N`

Reports at most `N` type errors (default 10). `N` must be a positive
integer.

### `--classpath ENTRIES`

Puts extra JAR files or folders on the classpath, for Java interop. See
[The Launcher and its Environment](environment.md#--classpath).

## Program arguments

Arguments after `FILE` are passed to the program, which reads them with
`Process.command_line()`:

```nex
let args := (create Process).command_line()
print(args)
```

```text
$ nex args.nex one two
["one", "two"]
```

`nex` reads its own options from anywhere on the command line, so the
program never sees `--interpret`, `--skip-contracts`, `--max-errors` (with
its value) or `--classpath` (with its value), even when they come after
`FILE`.

## Scripts

A file whose first line starts with `#!` can be run directly. It does not
need the `.nex` extension:

```text
$ cat hello
#!/usr/bin/env nex
let args := (create Process).command_line()
print("Hello, " + args.get(0) + "!")
$ chmod +x hello
$ ./hello World
"Hello, World!"
```

Nex skips the `#!` line, and [`nex format`](format.md) keeps it. Prefer
`#!/usr/bin/env nex` to a fixed path such as `#!/usr/local/bin/nex`. `nex`
is itself a shell script, and not every system allows a `#!` line to name
one directly.

## Exit status

- 0: the program ran to its end.
- 1: a syntax error, a type error, or an exception the program did not
  rescue.

A program can set its own status with the built-in `exit(status)`.
