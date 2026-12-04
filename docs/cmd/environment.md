# The Launcher and its Environment

`nex` is a launcher script: `bin/nex` on Linux and macOS, `bin/nex.cmd` on
Windows. It finds Java and the Nex installation, puts Nex's JAR files on the
classpath, and starts the JVM. The JVM runs in the Nex installation folder,
but every relative path on the command line is relative to the folder `nex`
was started from, and programs see that folder as their working folder.

Nex needs Java 17 or later.

## `--classpath`

```text
nex app.nex --classpath lib/a.jar:lib/classes
nex compile jvm app.nex --classpath lib/a.jar:lib/classes
nex check app.nex --classpath lib/a.jar
```

Puts extra JAR files or folders on the JVM's classpath, for Java interop.
It works with [`nex FILE`](run.md), [`nex compile jvm`](compile.md) and
[`nex check`](check.md). [`nex compile jvm`](compile.md) also copies them
into the JAR it writes.

Entries are separated as in `java -cp`: with `:` on Linux and macOS, and
with `;` on Windows. Quote the list on Windows: `--classpath "a.jar;b.jar"`.
A relative entry is relative to the folder `nex` was started from. Only the
last `--classpath` on the command line is used.

The entries are on the classpath from the moment the JVM starts, so a Java
class is found both when the program is type-checked and compiled and when
it runs. A program never sees `--classpath` or its value among its own
arguments.

## Environment variables

### `NEX_HOME`

The Nex installation folder. By default it is the folder above the one the
launcher is in. It holds either a release (`nex.jar`, its dependency JARs,
and a `classpath` file listing them) or, on Linux and macOS, a source
checkout (`deps.edn` and `src/`). A source checkout runs through the
Clojure CLI and starts several times more slowly.

### `JAVA_HOME`

The Java installation to run Nex with. When it is not set, or holds no
`java`, the `java` on the `PATH` is used.

### `J_OPTIONS`

Options for the JVM, each written with a `-J` prefix, separated by spaces:

```text
J_OPTIONS="-J--enable-native-access=ALL-UNNAMED -J-Xmx4g" nex big.nex
```

Setting `J_OPTIONS` replaces its default,
`-J--enable-native-access=ALL-UNNAMED`, so include that too, as above,
unless you mean to drop it.
