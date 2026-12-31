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
- an outline of classes, features and functions;
- proofs, and changes to contracts, when asked: see below.

### Proofs in the editor

The command `nex.server.verify` runs [`nex verify`](verify.md) on the file
and shows what is not proved where it is, with the reason. Above each
routine, as a code lens, is how it did:

| Line | Meaning |
|---|---|
| `✓ 5 proved` | All of it is proved |
| `? 2 not proved, 3 proved` | Some is not known to hold. A [gap](verify.md#gaps) counts here too |
| `✗ 1 fails, 4 proved` | A run with the values Z3 found broke it |

What fails is a warning, and what is not proved is information, so neither
is mixed up with the errors that keep a program from running. A call
outside any routine is reported at its line only.

The saved file is verified, in a process of its own, so the editor stays
quick meanwhile. After an edit, results outside the edited lines stay and
say `before the last edits`, until the file is verified again.

VS Code has *Nex: Verify File* for this. In another editor, send
`workspace/executeCommand` with the document's uri:

```lua
-- Neovim: verify the current file with <leader>v
vim.keymap.set("n", "<leader>v", function()
  vim.lsp.get_clients({ name = "nex" })[1]:exec_cmd({
    title = "Verify", command = "nex.server.verify",
    arguments = { vim.uri_from_bufnr(0) } })
end)
```

The answer, when the run is over, has `status` (as in the
[JSON report](verify.md#the-report-as-json), or `unsaved`, `no-prover`,
`crashed` or `cancelled`), a `message`, and the counts `proved`, `failed`,
`unknown` and `gaps`. A second argument `{"quiet": true}` keeps the server
from also showing a message when the file could not be verified.

### Contract changes in the editor

The command `nex.server.contracts` shows which changes to a document touch
what callers rely on, as [`nex contracts`](contracts.md) does. Each is shown
at its line, with the clauses that went and came: a **locked** one as a
warning, a **proposed** one as information. Which way a rewritten clause
goes takes Z3 a moment, and is added when it is known. Above each routine or class
that has one, a code lens says what it means for callers. Bodies and other
free changes are not shown. It keeps up as you type, before you save.

It takes the document's uri and what to compare with:

| Second argument | Compared with |
|---|---|
| `{"text": "...", "name": "the last commit"}` | This text, which goes by that name |
| `{"path": "/full/path/old.nex"}` | That file |
| `{}` | `NAME.nex`, for `NAME.candidate.nex`, which [`nex-repair`](../../tools/nex-repair/README.md) leaves |
| `{"off": true}` | Nothing: show no changes any more |

Nex knows nothing of git: VS Code's *Nex: Show Contract Changes* gets the
last commit and sends it. The answer has `status` (`ok`, `to-decide`,
`no-baseline`, `not-open`, `off` or `error`), a `message`, and the counts
`locked` and `proposed`.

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
