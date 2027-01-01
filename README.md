# Nex Programming Language

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/logo/nex-logo-concept-7-orbit-n-dark.svg">
    <source media="(prefers-color-scheme: light)" srcset="docs/assets/logo/nex-logo-concept-7-orbit-n-light.svg">
    <img src="docs/assets/logo/nex-logo-concept-7-orbit-n-light.svg" alt="Nex logo" width="160" />
  </picture>
</p>

Nex is a programming language designed to make good software engineering habits the path of least resistance — where contracts, invariants, and explicit behavioral guarantees are not add-ons but the natural way code is written. It compiles to the JVM, bringing specification-quality discipline to production environments.

Nex is also a serious tool for teaching software engineering. Because contracts are woven into the language rather than bolted on, students learn to think about preconditions, postconditions, and invariants not as formalism but as ordinary practice — the way professional engineers think about code before they write it.

Homepage: <https://schemer.in/nex>


## What Makes Nex Distinctive

Most languages treat correctness as an afterthought: you write code, then add tests, then hope the documentation stays current. Nex inverts this. The contract — what a routine requires, what it guarantees, what must always remain true — is written in the same place as the code it governs, in the same syntax, and is enforced at runtime.

This has consequences that go beyond style.

**Contracts are executable specifications.** A `require` clause is not a comment that might drift out of date. It is a runtime check that fires at the call boundary. When a precondition is violated, the failure is reported at the point of the violation — at the caller who failed to meet their obligation — rather than at some downstream consequence that is harder to diagnose.

**Invariants enforce class-level consistency.** An `invariant` block on a class asserts conditions that must hold after every operation on that class. The runtime checks these automatically. A class whose invariant can be violated by any operation on it has a structural defect, and Nex makes that defect visible immediately rather than silently allowing inconsistent state to propagate.

**Loop contracts prove termination.** A loop `variant` is an expression that must decrease with every iteration and never fall below zero. Writing one is a commitment that the loop terminates — not as a belief but as a verified property. Combined with loop invariants, this gives loops the same specification discipline as methods.

**The language is designed for clarity at every level of abstraction.** From high-level system design — where classes represent domain entities and their invariants — down to individual routines, Nex's English-like syntax keeps intent visible. This makes Nex well-suited to contexts where code must be read and reasoned about carefully: education, specification-first development, and code review.

---

## Language at a Glance

### Design by Contract

```nex
class Account
feature
  balance: Real
end

class Savings_Account
inherit
  Account
create
  make(opening_balance: Real, current_interest_rate: Real) do
    balance := opening_balance
    interest_rate := current_interest_rate
  end
feature
  interest_rate: Real

  deposit(amount: Real)
    require
      positive_amount: amount > 0.0
    do
      balance := balance + amount
      update_interest()
    ensure
      balance_increased: balance >= old balance
    end

  update_interest() do
    let interest: Real := balance * interest_rate
    balance := balance + interest
  end

invariant
  valid_balance: balance >= 0.0
  valid_rate: interest_rate >= 0.0 and interest_rate <= 1.0
end
```

The `require` clause states the caller's obligation. The `ensure` clause states the routine's guarantee. The `invariant` block states what must be true of every instance at all times. None of these are comments — they are checked at runtime and reported with their label when violated.

Those clauses speak about boundaries. The `assert` statement states what must be true at one point inside a body — `assert non_empty: items.length > 0`, or `assert i < n` when a name would add nothing — and fails the same way. Assertions always run; there is no build that strips them.

### Loop Contracts

```nex
class Math
  feature
    gcd(a, b: Integer) do
      let x: Integer := 0
      let y: Integer := 0
      from
        x := a
        y := b
      invariant
        x_positive: x > 0
        y_positive: y > 0
      variant
        x + y
      until
        x = y
      do
        if x > y then
          x := x - y
        else
          y := y - x
        end
      end
      print(x)
    end
end
```

The `variant` expression decreases with every iteration and is verified to remain non-negative. The loop invariant is checked at the start of each iteration. Together they constitute a proof of partial correctness and termination.

### Exception Handling

```nex
class HttpClient
  feature
    fetch(url: String) do
      let attempts := 0
      do
        attempts := attempts + 1
        if attempts < 3 then
          raise "connection timeout"
        else
          print("success on attempt " + attempts)
        end
      rescue
        print("attempt " + attempts + " failed: " + exception)
        retry
      end
    end
end
```

`raise` throws any value as an exception. The `rescue` block catches it, binding the value to `exception`. `retry` re-executes the `do` block from the beginning. If `rescue` completes without `retry`, the exception is rethrown. This model applies uniformly to both scoped `do...end` blocks and method bodies.

### Generic Types

```nex
class Box [T]
  create
    make(initial: T) do
      value := initial
    end
  feature
    value: T

    set(new_value: T) do
      value := new_value
    end

    print_value do
      print(value)
    end
end

let int_box: Box [Integer] := create Box.make(42)
int_box.print_value   -- Prints: 42
int_box.set(100)
int_box.print_value   -- Prints: 100

let str_box: Box [String] := create Box.make("hello")
str_box.print_value   -- Prints: hello
```

### Sum Types and Pattern Matching

```nex
declare type Quantity = Integer where n: n > 0   -- a refinement type

union Shape
  Circle(radius: Real)
  Rectangle(width: Real, height: Real)
  Empty
end

function area(s: Shape): Real do
  match s of
    Circle(radius)           then result := 3.14159 * radius * radius
    Rectangle(width, height) then result := width * height
    Empty                    then result := 0.0
  end
end

let q: Quantity := 3                            -- checked at the boundary: 3 > 0
print(area(create Rectangle.make(2.0, 5.0)))    -- 10.0
```

A `union` declares a closed set of variants; `match` dispatches over them, and the compiler checks that every case is handled. Patterns destructure a variant's fields by name, may rename or ignore them, and may carry an `if` guard. A refinement type (`declare type … where`) narrows a base type by a predicate, checked wherever a value is narrowed in — a positive `Quantity` without the ceremony of a class. For success-or-failure and presence-or-absence values, the standard library ships `Result` and `Option` (`intern data/Result`, `intern data/Option`).

---

## Code Generation

Nex compiles to a single implementation target: a JVM bytecode compiler that
produces standalone runnable jars. Programs can also run directly on the
tree-walking interpreter.

The repository does not currently ship a source-code generator for other
platforms.

### JVM Compilation

```nex
class Account
  feature
    balance: Real

    deposit(amount: Real)
      require
        positive: amount > 0.0
      do
        balance := balance + amount
      ensure
        increased: balance >= 0.0
      end
end
```

```bash
nex compile jvm account.nex build/
```

This produces a standalone jar plus the generated class files under `build/`.

From Clojure, use the JVM backend directly:

```clojure
(require '[nex.compiler.jvm.file :as jvm])

;; Compile a Nex file to a standalone JVM jar
(jvm/compile-jar "account.nex" "build/")
```

---

## Getting Started

### Prerequisites

- Java 17 or higher
- [Clojure CLI tools](https://clojure.org/guides/install_clojure) (version 1.11.1.1420+),
  only to build from source (as `./install.sh` in a clone does)

The installer checks both, and `--install-deps` installs or upgrades them.

### Installation

```bash
git clone https://github.com/vijaymathew/nex.git
cd nex

# Install with automatic dependency resolution
./install.sh jvm --install-deps

# Verify
nex help
```

If you want a single downloadable installer instead of cloning the repo (it
installs the latest prebuilt release, which needs only Java 17+; add
`--from-source` to build from source instead):

```bash
curl -fsSL -o bootstrap-install.sh https://raw.githubusercontent.com/vijaymathew/nex/main/bootstrap-install.sh
bash bootstrap-install.sh jvm --install-deps
```

To install without `sudo`, target a user-local prefix:

```bash
bash bootstrap-install.sh jvm --prefix "$HOME/.local"
export PATH="$HOME/.local/bin:$PATH"
```

The shipped Nex libraries from `lib/` are installed with Nex, so `intern` can
resolve standard library namespaces such as `io/Path`, `time/Date_Time`, and
`net/Http_Client` from an installed Nex command.

The installer supports Ubuntu, Debian, Fedora, CentOS, RHEL, Arch, Manjaro and
macOS. On Windows, run this in PowerShell (see [INSTALL.md](INSTALL.md#windows)):

```powershell
irm https://raw.githubusercontent.com/vijaymathew/nex/main/install.ps1 | iex
```

On any platform you can also download a prebuilt release by hand; it needs
only Java 17+ (see [INSTALL.md](INSTALL.md#prebuilt-release-linux-macos-windows)).

For manual installation and platform-specific instructions, see [INSTALL.md](INSTALL.md).

### Interactive REPL

```bash
nex
```

```
nex> print("Hello, Nex!")
"Hello, Nex!"

nex> let x := 10
10

nex> if x > 5 then print("big") else print("small") end
"big"

nex> class Point
...    feature
...      x: Integer
...      y: Integer
...  end

nex> :help      -- available commands
nex> :classes   -- list defined classes
nex> :vars      -- list defined variables
nex> :typecheck -- show or change REPL type checking
nex> :quit      -- exit
```

The REPL defaults to the compiled JVM backend and falls back to the interpreter
when a cell is outside the current compiled subset.

## Usage

### Running the Interpreter

```clojure
(require '[nex.parser :as p])
(require '[nex.interpreter :as interp])

(def code "
class Math
  feature
    gcd(a, b: Integer) do
      from
        let x := a
        let y := b
      until
        x = y
      do
        if x > y then
          x := x - y
        else
          y := y - x
        end
      end
      print(x)
    end
end")

(def ast (p/ast code))
(def ctx (interp/make-context))
(interp/register-class ctx (first (:classes ast)))
```

### JVM Compilation

```clojure
(require '[nex.compiler.jvm.file :as jvm])

;; Compile a Nex file to a standalone JVM jar
(jvm/compile-jar "input.nex" "build/")
```

The JVM compiler shades the current compiler classpath into the output jar. To
include extra Java/Maven dependencies when calling `jvm/compile-jar` directly,
launch the compiler with those deps already on the classpath.

The `nex` CLI has a `--classpath` flag for this instead of requiring a custom
launch: `nex compile jvm app.nex --classpath a.jar:b.jar` puts the given
jars/dirs on the classpath before compiling (so they're shaded into the
output jar too), and `nex app.nex --classpath a.jar:b.jar` does the same for
running a script directly — entries are separated by the platform path
separator, matching `java -cp`.

The CLI also has a `--skip-contracts` flag: `nex compile jvm app.nex
--skip-contracts` and `nex app.nex --skip-contracts` lower `require`/`ensure`/
`invariant` checks to no-ops, for a trusted, perf-critical release build. Bare
`assert` always runs regardless — there is no mode that strips it.

Type checking reports up to 10 errors at once, one per routine or top-level
statement; `--max-errors N` (on both `nex app.nex` and `nex compile jvm`)
changes that limit. Run `nex help` for the full list of CLI commands and
examples.

### Running Tests

```bash
clojure -M:test test/scripts/run_tests.clj
```

### Running Examples

```bash
nex examples/basics_example.nex
nex examples/gcd_example.nex
nex examples/contracts_example.nex
nex examples/inheritance_example.nex
```

See [examples/README.md](examples/README.md) for the full list.

### Running a File as a Script

A file whose first line starts with `#!` runs like any other script:

```bash
$ cat hello
#!/usr/bin/env nex
let args := (create Process).command_line()
print("Hello, " + args.get(0) + "!")
$ chmod +x hello
$ ./hello World
"Hello, World!"
```

Nex skips the `#!` line, and `nex format` keeps it. With a `#!` line, the
file doesn't need the `.nex` extension. `command_line()` returns the
arguments after the script's name, except `--classpath` and its value,
which the `nex` launcher takes for itself. Prefer `#!/usr/bin/env nex` to a
fixed path such as `#!/usr/local/bin/nex`: `nex` is itself a shell script,
and not every system allows a `#!` line to name one directly.

### Testing Against Contracts

`nex check` tests a file's classes using the contracts they already have,
with no tests to write. It creates objects and calls their public routines
in random sequences, with generated arguments, and reports every way it
finds to break a contract, each shrunk to the shortest example it can find.
For a copy of `examples/stack.nex` whose `make` has lost its `require`:

```
$ nex check stack.nex
Checking stack.nex (seed 1, compiled)

class Stack[Integer]: 100 sequences, 1024 calls (292 rejected by preconditions)
  FAIL  Class invariant `positive_capacity` does not hold after Stack.make
        shortest example found (1 step):
        let o1 := create Stack[Integer].make(0)    -- Class invariant violation: positive_capacity
  ...
```

Here `make` needs `require positive: capacity > 0`. The contracts decide every
outcome:

- A call whose precondition does not hold is the checker's mistake, and is
  dropped.
- Once the precondition holds, a broken postcondition, class invariant,
  `assert`, loop invariant or variant is a failure. So is a precondition of
  a routine called from inside the routine, a crash (a void value, an index
  out of range, division by zero), and a call that does not return.
- An exception a routine raises itself is how it reports an error, so it is
  only noted. `--strict` counts it as a failure.

The program runs compiled, as `nex FILE` runs it; `--interpret` runs it on
the interpreter instead. A routine that takes a function gets one of a few
`fn`s that fit its type, such as `fn (a: Integer): Boolean do result := a > 0
end`. A generic class is tested as one instantiation (`Stack[Integer]`).
Routines that may use files, the network, the clock, threads or Java are not
called unless `--allow-effects` is given. The report also says which routines
were never tested, and which have no postcondition, so that only crashes can
be found there.

Failures are saved in `.nex-check/` beside the file, and tried first on the
next run, which says which of them are fixed. `nex check` exits with status
1 when it finds a failure. `--seed N` repeats a run. Run
`nex check --help` for the other options, and see the
[command reference](docs/cmd/check.md) for the details.

---

## Language Reference

### Contract Mechanisms

| Construct | Keyword | Scope | Checked |
|---|---|---|---|
| Precondition | `require` | Method entry | Before execution |
| Postcondition | `ensure` | Method exit | After execution |
| Class invariant | `invariant` | Class | After creation, and on entry to and exit from every qualified call |
| Loop invariant | `invariant` | Loop body | Each iteration |
| Loop variant | `variant` | Loop | Each iteration, must decrease and stay non-negative |

### Type System

- **Scalar types:** `Integer`, `Integer64`, `Real`, `Decimal`, `Char`, `String`, `Boolean`
- **Generic types:** Parameterized classes with optional constraints — `List [G]`, `Sorted_Map [K -> Comparable, V]`
- **Sum types:** `union` declares a closed set of data variants; a `match` over one is checked for exhaustiveness. The standard library ships `Result` and `Option` on top of this.
- **Refinement types:** `declare type Quantity = Integer where n: n > 0` narrows a base type by a predicate, checked at the boundary and erased to the base representation.
- **Nil-safety:** Types are non-nullable by default. Detachable references use `?T` and require nil-guards before feature access.
- **Uniform access:** Fields and parameterless methods share the same call syntax — `obj.field` and `obj.method` are indistinguishable to the caller.

### Object-Oriented Features

- Single and multiple inheritance with `inherit`
- Deferred classes and features for abstract design
- Explicit object construction with `create`

### Control Flow

- Conditionals: `if ... then ... elseif ... then ... else ... end`
- Loops: `from ... invariant ... variant ... until ... do ... end`
- Pattern matching: `match ... of ... then ... end`, with field destructuring and `if` guards; `case` for literal-value dispatch
- Scoped blocks: `do ... end` with lexical scoping and variable shadowing
- Exceptions: `raise`, `rescue`, `retry`
- Mid-body assertions: `assert label: condition`, or `assert condition`

---

## Project Structure

```
nex/
├── src/nex/
│   ├── parser.clj              # ANTLR parser entry point
│   ├── walker.clj              # Parse-tree to AST transformation
│   ├── interpreter.clj         # Runtime interpreter
│   ├── typechecker.clj         # Static type checker
│   ├── lower.clj               # Lowering to compiler IR/class specs
│   ├── ir.clj                  # Compiler IR nodes
│   ├── repl.clj                # User-facing REPL
│   ├── fmt.clj                 # Formatter
│   ├── docgen.clj              # Markdown documentation generator
│   ├── eval.clj                # `nex eval` entry point
│   ├── debugger.clj            # REPL debugger
│   └── compiler/jvm/           # JVM bytecode compiler backend
│       ├── emit.clj
│       ├── file.clj
│       ├── repl.clj
│       └── runtime.clj
├── lib/                        # Shipped Nex libraries (`io`, `net`, `text`, `time`, ...)
├── test/
│   ├── nex/                    # Test suites by feature
│   └── scripts/                # Test runners
├── examples/                   # Example Nex programs and demo scripts
├── docs/
│   ├── md/                     # Guides and developer notes
│   ├── ref/                    # Reference manual
│   ├── tut/                    # Tutorial/book manuscript
│   ├── design/                 # Design and implementation notes
│   └── book/                   # Longer book manuscript
├── editor/
│   ├── emacs/
│   │   └── nex-mode.el         # Emacs major mode
│   └── vscode/                 # VS Code extension (and the TextMate grammar)
├── grammar/
│   └── nexlang.g4              # ANTLR grammar definition
├── deps.edn
└── README.md
```

---

## Documentation

| Document | Description |
|---|---|
| [Syntax on a Postcard](docs/md/SYNTAX.md) | Core language syntax and quick reference |
| [Tutorial](docs/md/TUTORIAL.md) | Step-by-step introduction to the language |
| [Emacs Support](docs/md/EMACS.md) | Emacs mode setup and key bindings |
| [VS Code Extension](editor/vscode/README.md) | VS Code support: highlighting, errors as you type, REPL |
| [Development Notes](docs/md/DEVELOPMENT.md) | Architecture and contribution notes |
| [JVM Bytecode Translation Reference](https://schemer.in/nex/docs/design/chapter_5.html) | How the current JVM backend lowers and emits Nex programs |
| [Library Reference Index](docs/ref/index.md) | Standard library reference (collections, I/O, networking, time, ...) |
| [Command Reference](docs/cmd/README.md) | The `nex` command: running, the REPL, `compile`, `check`, `format`, `doc`, `eval` |

### Library Reference

Shipped Nex libraries under `lib/` are documented separately from the core runtime reference.
See [docs/ref/libraries.md](docs/ref/libraries.md) for the library index, including the portable `Http_Client` and the JVM-only networking classes under `lib/net`.

Example:

```nex
intern net/Tcp_Socket

let sock: Tcp_Socket := create Tcp_Socket.make("example.com", 80)
sock.connect
sock.send_line("GET / HTTP/1.0")
sock.send_line("")
print(sock.read_line())
sock.close()
```

---

## Editor Support

`nex lsp` is a [language server](https://microsoft.github.io/language-server-protocol/):
any editor that speaks LSP gets the syntax and type errors `nex` reports,
underlined as you type; hover (types, and the signature and contracts of the
feature a name calls); go to definition, into interned files too; completion (the features of a
value after `.`, and the names in scope elsewhere); formatting
(`nex format`); an outline of classes, features and functions; and, when
asked, [what `nex verify` proves](docs/cmd/other.md#proofs-in-the-editor) of
each routine and [how its contracts changed](docs/cmd/other.md#contract-changes-in-the-editor).

### VS Code

The extension in [`editor/vscode`](editor/vscode/README.md) adds syntax
highlighting, the language server, snippets, a Run button and REPL commands
(Shift+Enter sends the selection to a `nex` REPL in the terminal). Download
`nex-<version>.vsix` from the
[latest release](https://github.com/vijaymathew/nex/releases/latest), and
install it:

```sh
code --install-extension nex-<version>.vsix
```

To build it yourself, see its [README](editor/vscode/README.md#building-the-extension).

Its TextMate grammar, `editor/vscode/syntaxes/nex.tmLanguage.json`, also works
in Sublime Text, JetBrains IDEs (TextMate bundles) and highlighters such as
Shiki.

### Emacs

A full major mode is included with syntax highlighting, automatic indentation, REPL integration, and Imenu navigation support.

```elisp
;; Add to ~/.emacs.d/init.el
(load-file "/path/to/nex/editor/emacs/nex-mode.el")
(add-hook 'nex-mode-hook #'eglot-ensure)   ; errors as you type, via nex lsp
```

Key bindings:

| Key | Action |
|---|---|
| `C-c C-z` | Start Nex REPL |
| `C-c C-c` | Evaluate buffer in REPL |
| `C-c C-r` | Evaluate region in REPL |

See [docs/md/EMACS.md](docs/md/EMACS.md) for full configuration options.

### Other editors

Point the editor's LSP client at `nex lsp` for `.nex` files. Neovim 0.11+:

```lua
vim.filetype.add({ extension = { nex = "nex" } })
vim.lsp.config("nex", { cmd = { "nex", "lsp" }, filetypes = { "nex" }, root_markers = { ".git" } })
vim.lsp.enable("nex")
```

Helix (`~/.config/helix/languages.toml`):

```toml
[language-server.nex]
command = "nex"
args = ["lsp"]

[[language]]
name = "nex"
scope = "source.nex"
file-types = ["nex"]
comment-token = "--"
indent = { tab-width = 2, unit = "  " }
language-servers = ["nex"]
```

---

## Roadmap

| Status | Item |
|---|---|
| Done | JVM bytecode compiler and standalone jar packaging |
| Done | Shipped standard libraries under `lib/` |
| Planned | LSP server for IDE integration |
| Planned | Expanded standard libraries |
| Planned | Package manager |
| Planned | Compile-time contract checking |
| Planned | Proof obligation generation |

---

## Contributing

Contributions are welcome. Please read the [Contributing Guidelines](CONTRIBUTING.md) before submitting a pull request. The [Development Notes](docs/md/DEVELOPMENT.md) describe the interpreter architecture and code generation pipeline.

---

## License

Copyright (c) Vijay Mathew.

This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy of the MPL was not distributed with this file, you can obtain one at [https://mozilla.org/MPL/2.0/](https://mozilla.org/MPL/2.0/).

---

## Acknowledgments

Nex draws on Bertrand Meyer's Design by Contract philosophy as realized in the Eiffel programming language, and on the tradition of specification-first software engineering that runs from Hoare logic through to modern dependent type systems. The goal is to make that tradition accessible — not as academic formalism, but as the ordinary practice of writing code that says what it means.

---

*Built with Clojure and ANTLR.*
