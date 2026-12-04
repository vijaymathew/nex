# Other Commands

## `nex lsp`

```text
nex lsp
```

Starts the Nex language server, which speaks the Language Server Protocol
on standard input and output. An editor starts it; it is not meant to be
run by hand. An editor that speaks LSP gets:

- the syntax and type errors `nex` reports, underlined as you type;
- hovers: types, and the signature and contracts of the feature a name
  calls;
- go to definition, into interned files too;
- completion: the features of a value after `.`, and the names in scope
  elsewhere;
- formatting, as [`nex format`](format.md) does;
- an outline of classes, features and functions.

See Editor Support in the project's [README](../../README.md#editor-support)
for setting up VS Code, Emacs and other editors.

## `nex help`

```text
nex help
nex --help
nex -h
```

Prints a summary of the commands and options, with examples.
`nex check --help` prints the options of [`nex check`](check.md).

## `nex version`

```text
nex version
nex --version
nex -v
```

Prints the version of Nex:

```text
$ nex version
Nex Language v0.8.0 (JVM)
```

## Unknown commands

A first argument that is neither a command nor a file to run is reported as
an unknown command, with exit status 1:

```text
$ nex frobnicate
Error: Unknown command 'frobnicate'
Run 'nex help' for usage information.
```
