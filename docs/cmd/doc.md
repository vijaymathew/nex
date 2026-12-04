# Generating Documentation

```text
nex doc FILE [OUTPUT]
nex doc DIR [OUTPUT-DIR]
```

Writes Markdown documentation for the classes in Nex source files: each
class's constructors and features, with their signatures, notes and
contracts.

Given a file, it writes the documentation to `OUTPUT`, or prints it when
`OUTPUT` is left out:

```text
$ nex doc greeter.nex greeter.md
Documentation generated: /home/ann/greeter.md
$ nex doc greeter.nex | head -3
# Class: Greeter

## Constructors
```

Given a folder, it documents every `.nex` file in it and in the folders
under it, writing `NAME.md` for each `NAME.nex` into `OUTPUT-DIR`, or into
the current folder when it is left out. `OUTPUT-DIR` is created if it does
not exist. Files from different folders all go into the one `OUTPUT-DIR`,
so two files with the same name overwrite one another's documentation.

```text
$ nex doc src/ docs/
Generating docs: /home/ann/src/a.nex -> /home/ann/docs/a.md
Documentation generated: /home/ann/docs/a.md
Generating docs: /home/ann/src/sub/b.nex -> /home/ann/docs/b.md
Documentation generated: /home/ann/docs/b.md
```

## Exit status

- 0: the documentation was generated.
- 1: a file could not be read or parsed, or a missing argument or path.
