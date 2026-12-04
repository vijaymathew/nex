# The REPL

```text
nex
nex repl
```

Starts the interactive REPL. Type Nex code at the `nex>` prompt and it runs
as soon as it is complete. The value of an expression is shown:

```text
nex> let x := 10
nex> x + 5
15
```

A class, routine or other block can be typed over several lines. The REPL
keeps reading, with a `...` prompt, until the block's `end`. Classes,
functions and variables defined at the prompt stay defined until `:clear`
or the end of the session.

## Keys

| Key | Action |
|---|---|
| Up, Down | Move through the command history |
| Ctrl+R | Search the command history |
| Ctrl+C | Cancel the current input |
| Ctrl+D | Exit the REPL |

The command history is saved in `~/.nex_history`. When the compiled backend
declines an input and the REPL falls back to the interpreter, the details
are logged to `~/.nex/repl.log`.

## Commands

A line starting with `:` is a REPL command, not Nex code.

### Session

| Command | Action |
|---|---|
| `:help`, `:h`, `:?` | Show the list of commands |
| `:quit`, `:q`, `:exit` | Exit the REPL |
| `:clear`, `:reset` | Forget every definition and variable |
| `:classes` | List the classes defined |
| `:vars` | List the variables defined, with their values |
| `:load PATH` | Load and run a `.nex` file |
| `:typecheck on` | Type-check each input before running it |
| `:typecheck off` | Stop type-checking inputs (the default) |
| `:typecheck status` | Show whether inputs are type-checked |

### Debugger

| Command | Action |
|---|---|
| `:debug on`, `:debug off` | Turn the debugger on or off |
| `:debug status` | Show whether the debugger is on |
| `:break SPEC` | Set a breakpoint (see below) |
| `:tbreak SPEC` | Set a breakpoint that clears itself after its first hit |
| `:breaks` | List the breakpoints |
| `:clearbreak ID` or `SPEC` | Remove a breakpoint, or those matching `SPEC` |
| `:clearbreak all` | Remove every breakpoint |
| `:enable ID`, `:enable all` | Enable one breakpoint, or all of them |
| `:disable ID`, `:disable all` | Disable one breakpoint, or all of them |
| `:ignore ID N` | Pass over the first `N` hits of a breakpoint |
| `:every ID N` | Stop only at every `N`th hit of a breakpoint |
| `:watch EXPR` | Stop when the value of `EXPR` changes |
| `:watches` | List the watchpoints |
| `:clearwatch ID`, `:clearwatch all` | Remove one watchpoint, or all of them |
| `:enablewatch ID`, `:enablewatch all` | Enable one watchpoint, or all of them |
| `:disablewatch ID`, `:disablewatch all` | Disable one watchpoint, or all of them |
| `:breakon exception on`, `off` | Stop when an exception is raised |
| `:breakon contract on`, `off` | Stop when a contract is violated |
| `:breakon KIND filter VALUE` | Stop on `KIND` (`exception` or `contract`) only when it matches `VALUE` |
| `:breakon KIND clear` | Remove the filter for `KIND` |
| `:breakon status` | Show the `:breakon` settings |
| `:breaksave PATH` | Save the breakpoints and watchpoints to a file |
| `:breakload PATH` | Load breakpoints and watchpoints from a file |
| `:debugscript PATH` | Read debugger prompt commands from a file |
| `:debugscript off`, `status` | Stop reading them, or show the script in use |

A breakpoint `SPEC` is one of:

| Spec | Stops at |
|---|---|
| `N` | Line `N` |
| `Class.method` | Entry to the routine |
| `Class.method:N` | Line `N` of the routine |
| `file.nex:N` | Line `N` of the file |
| `field:NAME` | An assignment to any field called `NAME` |
| `Class#field` | An assignment to that field of that class |

Code runs on the interpreter while the debugger is on.

### At a breakpoint

When the program stops, the prompt takes these commands:

| Command | Action |
|---|---|
| `:help` | Show these commands |
| `:continue`, `:c` | Resume |
| `:step`, `:s` | Run to the next statement |
| `:next`, `:n` | Run to the next statement, stepping over calls |
| `:finish`, `:f` | Run until the current routine returns |
| `:where` | Show the location, the call stack and the source around it |
| `:frames` | List the call stack |
| `:frame N` | Select frame `N` |
| `:locals` | Show the local variables of the selected frame |
| `:print EXPR` | Evaluate `EXPR` in the selected frame |
