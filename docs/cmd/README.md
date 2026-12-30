# Nex Command Reference

This reference documents the `nex` command: running programs, the REPL, and
the tools for compiling, testing, formatting and documenting Nex code. The
language's built-in classes and functions are in the
[library reference](../ref/README.md).

## Contents

- [Running a Program](run.md): `nex FILE`
- [The REPL](repl.md): `nex`, `nex repl`
- [Compiling](compile.md): `nex compile jvm`
- [Testing Against Contracts](check.md): `nex check`
- [Verifying Contracts](verify.md): `nex verify` (experimental)
- [Comparing Contracts](contracts.md): `nex contracts`
- [Finding Weak Contracts](weak.md): `nex weak`
- [Formatting](format.md): `nex format`
- [Generating Documentation](doc.md): `nex doc`
- [Evaluating a Snippet](eval.md): `nex eval`
- [Other Commands](other.md): `nex lsp`, `nex help`, `nex version`
- [The Launcher and its Environment](environment.md): `--classpath`,
  `NEX_HOME`, `JAVA_HOME`, `J_OPTIONS`

## Summary

```text
nex                                   Start the REPL
nex FILE [options] [program-args]     Run a program
nex compile jvm FILE [output-dir]     Compile a program to a JAR
nex check FILE [options]              Test a file's classes against their contracts
nex verify FILE [options]             Prove that calls and routines keep their contracts
nex contracts BASELINE CANDIDATE      Show which changes to a file touch its contracts
nex weak FILE [options]               Look for contracts that another body meets too
nex format FILE|DIR                   Format source files in place
nex doc FILE|DIR [output]             Generate Markdown documentation
nex eval CODE                         Run a snippet of Nex code
nex lsp                               Start the language server
nex help                              Show the help message
nex version                           Show the Nex version
```

## Conventions

- `FILE` is a path to a Nex source file. A relative path is relative to the
  folder `nex` was started from.
- Options are shown in `--long-form`. An option that takes a value is
  written `--option VALUE`.
- Square brackets mark what may be left out: `[output-dir]`.
- Each page ends with the command's exit status. A status of 0 means
  success.
