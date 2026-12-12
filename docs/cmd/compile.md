# Compiling

```text
nex compile jvm FILE [OUTPUT-DIR] [--skip-contracts] [--max-errors N] [--classpath ENTRIES]
```

Compiles `FILE`, and the files it interns, to a standalone JAR in
`OUTPUT-DIR`, or in the current folder when it is left out. The folder is
created if it does not exist. `jvm` is the only target.

The JAR is named after the file: `app.nex` becomes `app.jar`. Characters
other than letters, digits and `_` become `_`, and a name that would start
with a digit gets a leading `_`, so `2-hello.nex` becomes `_2_hello.jar`.
The command prints the JAR's path and its main class:

```text
$ nex compile jvm app.nex build/
Compiled /home/ann/app.nex -> /home/ann/build/app.jar
Main class: nex.file.app.__nex.Main
```

The JAR holds the program and everything it needs to run, Nex's runtime
included. Run it with Java 17 or later. Arguments after the JAR's name are
the program's, read with `Process.command_line()`:

```text
$ java -jar build/app.jar one two
```

The program runs as it does under [`nex FILE`](run.md).

## Options

### `--skip-contracts`

Compiles `require`, `ensure`, class `invariant` and loop `invariant` and
`variant` checks to nothing. A bare `assert` still runs. This option is for a
trusted release build where speed matters. It is risky wherever input is
untrusted or bugs may remain.

A call whose constant arguments can never meet a precondition is normally a
type error. It is accepted with this option, since the precondition is not
checked. Refinement types are still checked, both by the type checker and
when the program runs.

### `--max-errors N`

Reports at most `N` type errors (default 10).

### `--classpath ENTRIES`

Puts extra JAR files or folders on the classpath, for Java interop, while
compiling. They are also copied into the output JAR, so it runs without
them. See [The Launcher and its Environment](environment.md#--classpath).

## Exit status

- 0: the JAR was written.
- 1: a syntax or type error, a construct the compiled backend does not
  support, or a missing or wrong argument.
