(ns nex.cli
  "The `nex` command. The launchers (bin/nex on Linux and macOS, bin/nex.cmd
   on Windows) only find Java and Nex, put Nex's jars and any `--classpath`
   entries on the JVM classpath, and start this namespace, in the folder nex
   was started from, with:

     -Dnex.user.dir=<the folder nex was started from>
     -Dnex.home=<the Nex installation folder>

   and the NEX_USER_DIR environment variable set to the same folder as
   nex.user.dir. Everything else about the command line is handled here, so
   that both launchers behave the same.

   Each tool namespace is loaded only when its command runs, so `nex help`
   does not load the compiler."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]))

(def version "0.8.7")

(def ^:private help-text
  (str "Nex Language v" version " - Write code that keeps its promises

USAGE:
    nex [NEX_SCRIPT | COMMAND] [OPTIONS]

COMMANDS:
    (no command)              Start the Nex REPL
    compile jvm <file> [output-dir] [--classpath entries] [--skip-contracts] [--max-errors N]
                              Compile a Nex file to a standalone JVM JAR
    check <file> [options]    Test a file's classes against their contracts,
                              calling their routines with generated
                              arguments (`nex check --help` for options)
    verify <file> [options]   Show which calls meet their callee's
                              precondition for every input, without running
                              the program; experimental (`nex verify --help`)
    contracts <old> <new>     Show which changes from one Nex file to another
                              touch its contracts (`nex contracts --help`)
    weak <file> [options]     Look for contracts that another body meets too
                              (`nex weak --help`)
    format <file|dir>         Format Nex source files
    doc <file|dir> [output]   Generate documentation from Nex files
    eval <code>               Evaluate a Nex code snippet
    lsp                       Start the language server (for editors; speaks
                              LSP on stdin/stdout)
    help                      Show this help message
    version                   Show the Nex version

OPTIONS:
    --classpath entries       Extra jar/dir paths for Java interop, separated
                              like `java -cp` entries on this platform (`:` on
                              Linux and macOS, `;` on Windows). Available on
                              both running (nex <file>.nex) and compiling
                              (nex compile jvm). On compile, the entries are
                              also shaded into the output jar.
    --skip-contracts          Lower require/ensure/invariant checks to no-ops
                              (both class and loop invariants). Bare `assert`
                              always runs regardless — there is no mode that
                              strips it. Meant for a trusted, perf-critical
                              release build; risky wherever untrusted input
                              or latent bugs remain. Available on both
                              running (nex <file>.nex) and compiling
                              (nex compile jvm).
    --max-errors N            Report at most N type errors (default 10).
                              Available on both running (nex <file>.nex)
                              and compiling (nex compile jvm).

EXAMPLES:
    nex                                      # Start REPL
    nex app.nex                              # Run app.nex (compiled JVM backend)
    nex app.nex --interpret                  # Run on the tree-walking interpreter
    ./app                                    # Run a file whose first line is #!/usr/bin/env nex
    nex app.nex --classpath a.jar:b.jar      # Run with extra jars on the classpath
    nex app.nex --skip-contracts             # Run with require/ensure/invariant checks off
    nex compile jvm app.nex                  # Compile to a standalone app.jar in current dir
    nex compile jvm app.nex build/           # Compile to a standalone app.jar in build/
    nex compile jvm app.nex --classpath a.jar:b.jar
                                              # Compile, bundling extra jars into the output jar
    nex compile jvm app.nex --skip-contracts
                                              # Compile a release build with contracts off
    nex check stack.nex                      # Test stack.nex's classes against their contracts
    nex check stack.nex --seed 42            # Repeat a check run
    nex verify stack.nex                     # Show which calls in stack.nex are proved safe
    nex contracts old.nex new.nex            # Show which contracts new.nex changes
    nex weak stack.nex                       # Show which contracts say too little
    nex format src/                          # Format all files in directory
    nex format MyClass.nex                   # Format single file
    nex doc MyClass.nex MyClass.md           # Generate documentation
    nex doc src/ docs/                       # Generate docs for directory
    nex eval 'print(\"Hello, World!\")'        # Evaluate code

ENVIRONMENT VARIABLES:
    NEX_HOME                  Nex installation directory (default: auto-detected)
    JAVA_HOME                 The Java to run Nex with (default: `java` on PATH)

For more information, visit: https://github.com/vijaymathew/nex"))

(defn- fail!
  "Print LINES and exit with status 1."
  [& lines]
  (doseq [line lines]
    (println line))
  (flush)
  (System/exit 1))

(defn- user-dir
  "The folder nex was started from. The JVM itself runs in the Nex
   installation folder, so relative paths on the command line are resolved
   against this instead."
  []
  (or (System/getProperty "nex.user.dir")
      (System/getenv "NEX_USER_DIR")
      (System/getProperty "user.dir")))

(defn- user-file
  "PATH as a file, relative to the folder nex was started from."
  ^java.io.File [path]
  (let [f (io/file path)]
    (if (.isAbsolute f)
      f
      (io/file (user-dir) path))))

(defn- absolute-path [path]
  (.getAbsolutePath (.getCanonicalFile (user-file path))))

(defn- run-main
  "Call NS's -main with ARGS, loading NS first."
  [ns-sym args]
  (apply (requiring-resolve (symbol (name ns-sym) "-main")) args))

(defn- take-classpath-options
  "ARGS without each `--classpath ENTRIES` pair. The launcher has already put
   the entries on the JVM classpath, from process start, so that both
   compile-time interop resolution and runtime class linkage see them."
  [args]
  (loop [[a & more] args, out []]
    (cond
      (nil? a) out
      (= a "--classpath") (if (seq more)
                            (recur (rest more) out)
                            (fail! "Error: --classpath requires an argument"))
      :else (recur more (conj out a)))))

(defn- nex-files
  "The .nex files under DIR, in name order."
  [^java.io.File dir]
  (->> (file-seq dir)
       (filter #(and (.isFile ^java.io.File %)
                     (str/ends-with? (.getName ^java.io.File %) ".nex")))
       (sort-by #(.getPath ^java.io.File %))))

(defn- cmd-compile [args]
  (let [[positional flags]
        (loop [[a & more] (take-classpath-options args), positional [], flags []]
          (cond
            (nil? a) [positional flags]
            (= a "--skip-contracts") (recur more positional (conj flags a))
            (= a "--max-errors") (if (seq more)
                                   (recur (rest more) positional (conj flags a (first more)))
                                   (fail! "Error: --max-errors requires an argument"))
            :else (recur more (conj positional a) flags)))
        [target file output] positional]
    (when (or (nil? target) (nil? file))
      (fail! "Error: compile requires target and file arguments"
             "Usage: nex compile jvm <file> [output-dir] [--classpath entries] [--skip-contracts] [--max-errors N]"))
    (when (not= target "jvm")
      (fail! (str "Error: Invalid target '" target "'. The only compile target is 'jvm'.")))
    (when-not (.isFile (user-file file))
      (fail! (str "Error: File not found: " file)))
    ;; The output folder defaults to the one nex was started from.
    (let [out-dir (user-file (or output (user-dir)))]
      (.mkdirs out-dir)
      (run-main 'nex.compiler.jvm.file
                (concat [(absolute-path file) (absolute-path (.getPath out-dir))] flags)))))

(defn- cmd-format [[path]]
  (when (nil? path)
    (fail! "Error: format requires a file or directory argument"
           "Usage: nex format <file|dir>"))
  (let [f (user-file path)]
    (when-not (.exists f)
      (fail! (str "Error: Path not found: " path)))
    (if (.isDirectory f)
      (doseq [file (nex-files (.getCanonicalFile f))]
        (println "Formatting:" (.getPath ^java.io.File file))
        (run-main 'nex.fmt [(.getPath ^java.io.File file)]))
      (run-main 'nex.fmt [(absolute-path path)]))))

(defn- cmd-doc [[input output]]
  (when (nil? input)
    (fail! "Error: doc requires an input file or directory"
           "Usage: nex doc <file|dir> [output]"))
  (let [f (user-file input)]
    (when-not (.exists f)
      (fail! (str "Error: Path not found: " input)))
    (if (.isDirectory f)
      (let [out-dir (.getCanonicalFile (user-file (or output ".")))]
        (.mkdirs out-dir)
        (doseq [^java.io.File file (nex-files (.getCanonicalFile f))]
          (let [out-file (io/file out-dir (str (str/replace (.getName file) #"\.nex$" "") ".md"))]
            (println "Generating docs:" (.getPath file) "->" (.getPath out-file))
            (run-main 'nex.docgen [(.getPath file) (.getPath out-file)]))))
      (run-main 'nex.docgen (cond-> [(absolute-path input)]
                              output (conj (.getPath (user-file output))))))))

(defn- cmd-check [args]
  (let [args (take-classpath-options args)
        check (requiring-resolve 'nex.check/check-file)
        parse-args (requiring-resolve 'nex.check/parse-args)
        usage @(requiring-resolve 'nex.check/usage)]
    (when (some #{"--help" "-h"} args)
      (println usage)
      (flush)
      (System/exit 0))
    (let [[path opts] (try (parse-args args)
                           (catch clojure.lang.ExceptionInfo e
                             (fail! (str "Error: " (ex-message e)) "" usage)))
          file (user-file path)]
      (when-not (.isFile file)
        (fail! (str "Error: no such file: " path)))
      ;; A file that does not parse or type-check cannot be checked.
      (let [failures (try (check (.getPath file) (assoc opts :display-path path))
                          (catch Exception e
                            (binding [*out* *err*]
                              (println (str "Error: " (or (ex-message e) e))))
                            (flush)
                            (System/exit 2)))]
        (flush)
        (System/exit (if (pos? failures) 1 0))))))

(defn- verify-json!
  "`nex verify --json`: the report on the file ARGS name as one JSON object,
   the only thing written to stdout. What the program or Nex itself prints
   on the way goes to stderr, a mistake on the command line too."
  [args]
  (let [parse-args (requiring-resolve 'nex.verify/parse-args)
        report (requiring-resolve 'nex.verify-json/report)
        write (requiring-resolve 'nex.verify-json/write)
        stdout System/out
        status (try
                 (System/setOut System/err)
                 (binding [*out* *err*]
                   (let [[path opts] (parse-args args)]
                     (when-not (:no-z3? opts)
                       ((requiring-resolve 'nex.z3-install/ensure-z3!)))
                     (let [{:keys [json exit]} (report (.getPath (user-file path))
                                                       (assoc opts :display-path path :nex-version version))]
                       (.println stdout ^String (write json))
                       exit)))
                 (catch clojure.lang.ExceptionInfo e
                   (binding [*out* *err*]
                     (println (str "Error: " (ex-message e))))
                   2)
                 (finally (System/setOut stdout)))]
    (.flush stdout)
    (binding [*out* *err*] (flush))
    (System/exit status)))

(defn- cmd-verify [args]
  (let [args (take-classpath-options args)
        verify (requiring-resolve 'nex.verify/verify-file)
        parse-args (requiring-resolve 'nex.verify/parse-args)
        exit-status (requiring-resolve 'nex.verify/data-exit-status)
        usage @(requiring-resolve 'nex.verify/usage)]
    (when (some #{"--help" "-h"} args)
      (println usage)
      (flush)
      (System/exit 0))
    (when (= ["--install-z3"] (vec args))
      (let [ok? ((requiring-resolve 'nex.z3-install/install-command!))]
        (flush)
        (System/exit (if ok? 0 1))))
    (when (some #{"--json"} args)
      (verify-json! args))
    (let [[path opts] (try (parse-args args)
                           (catch clojure.lang.ExceptionInfo e
                             (fail! (str "Error: " (ex-message e)) "" usage)))
          file (user-file path)]
      (when-not (.isFile file)
        (fail! (str "Error: no such file: " path)))
      ;; The first time, Nex gets its own copy of Z3.
      (when-not (:no-z3? opts)
        ((requiring-resolve 'nex.z3-install/ensure-z3!)))
      ;; A file that does not parse or type-check cannot be verified.
      (let [data (try (verify (.getPath file) (assoc opts :display-path path))
                       (catch Exception e
                         (binding [*out* *err*]
                           (println (str "Error: " (or (ex-message e) e))))
                         (flush)
                         (System/exit 2)))]
        (flush)
        (System/exit (exit-status data (:strict? opts)))))))

(defn- cmd-contracts [args]
  (let [here #(requiring-resolve (symbol "nex.contract-changes" %))
        json? (some #{"--json"} args)
        finish (fn [status] (flush) (System/exit status))]
    (when (some #{"--help" "-h"} args)
      (println @(here "usage"))
      (finish 0))
    (let [[baseline candidate opts] (try ((here "parse-args") args)
                                    (catch clojure.lang.ExceptionInfo e
                                      (binding [*out* *err*]
                                        (println (str "Error: " (ex-message e)))
                                        (println)
                                        (println @(here "usage"))
                                        (finish 2))))
          changes (try ((requiring-resolve 'nex.contract-directions/compare-files)
                        (.getPath (user-file baseline)) (.getPath (user-file candidate)) baseline candidate
                        (some-> (:beside opts) user-file .getPath))
                       (catch Exception e
                         (if json?
                           (println ((here "write") ((here "error-json") (ex-message e) baseline candidate)))
                           (binding [*out* *err*] (println (str "Error: " (ex-message e)))))
                         (finish 2)))]
      (if json?
        (println ((here "write") ((here "report-json") changes baseline candidate)))
        ((here "print-report") candidate changes))
      (finish ((here "exit-status") changes)))))

(defn- cmd-eval [[code]]
  (when (nil? code)
    (fail! "Error: eval requires a code argument"
           "Usage: nex eval '<code>'"))
  (let [tmp (doto (java.io.File/createTempFile "nex" ".nex")
              (.deleteOnExit))]
    (spit tmp (str code "\n"))
    (try
      (run-main 'nex.eval [(.getPath tmp)])
      (finally
        (.delete tmp)))))

(defn- script-file?
  "True when PATH names a file to run: a .nex file, or a file whose first line
   is a `#!` line (`#!/usr/bin/env nex`), which may be named without .nex."
  [path]
  (let [f (user-file path)]
    (and (.isFile f)
         (or (str/ends-with? path ".nex")
             (with-open [in (io/input-stream f)]
               (and (= (.read in) (int \#))
                    (= (.read in) (int \!))))))))

(defn- cmd-run-script [path args]
  (run-main 'nex.eval (cons (absolute-path path) (take-classpath-options args))))

(defn- cmd-weak [args]
  (let [here #(requiring-resolve (symbol "nex.weak-contracts" %))
        args (take-classpath-options args)
        json? (some #{"--json"} args)
        finish (fn [status] (flush) (System/exit status))]
    (when (some #{"--help" "-h"} args)
      (println @(here "usage"))
      (finish 0))
    (let [[path opts] (try ((here "parse-args") args)
                           (catch clojure.lang.ExceptionInfo e
                             (binding [*out* *err*]
                               (println (str "Error: " (ex-message e)))
                               (println)
                               (println @(here "usage")))
                             (finish 2)))
          file (user-file path)
          failed (fn [message]
                   (if json?
                     (println ((here "write") ((here "error-json") message path)))
                     (binding [*out* *err*] (println (str "Error: " message))))
                   (finish 2))]
      (when-not (.isFile file)
        (failed (str "no such file: " path)))
      (when-not json?
        ((requiring-resolve 'nex.z3-install/ensure-z3!)))
      (let [data (try ((here "weak-data") (.getPath file) opts)
                      (catch Exception e (failed (or (ex-message e) (str e)))))]
        (if json?
          (println ((here "write") ((here "report-json") path data)))
          ((here "print-report") path data))
        (finish ((here "exit-status") data))))))

(defn -main [& args]
  (let [[command & more] args]
    (case command
      (nil "repl") (run-main 'nex.repl [])
      "compile" (cmd-compile more)
      "check" (cmd-check more)
      "verify" (cmd-verify more)
      "contracts" (cmd-contracts more)
      "weak" (cmd-weak more)
      "format" (cmd-format more)
      "doc" (cmd-doc more)
      "eval" (cmd-eval more)
      "lsp" (run-main 'nex.lsp [])
      ("help" "--help" "-h") (println help-text)
      ("version" "--version" "-v") (println (str "Nex Language v" version " (JVM)"))
      (if (script-file? command)
        (cmd-run-script command more)
        (fail! (str "Error: Unknown command '" command "'")
               "Run 'nex help' for usage information.")))))
