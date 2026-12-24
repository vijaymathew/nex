(ns nex.repl
  "Interactive REPL for the Nex programming language"
  (:require [nex.parser :as p]
            [nex.walker :as walker]
            [nex.predeclared :as predeclared]
            [nex.interpreter :as interp]
            [nex.ast-walk :as aw]
            [nex.clashes :as clashes]
            [nex.extend :as extend]
            [nex.refinements :as refs]
            [nex.intern :as intern]
            [nex.compiler.jvm.repl :as compiled-repl]
            [nex.compiler.jvm.runtime :as compiled-runtime]
            [nex.types.builtins :as bi]
            [nex.debugger :as dbg]
            [nex.lower :as lower]
            [nex.typechecker :as tc]
            [nex.ghost :as ghost]
            [nex.cli :as cli]
            [clojure.string :as str]
            [clojure.edn :as edn]
            [clojure.java.io :as io])
  (:import [org.jline.reader LineReaderBuilder LineReader LineReader$Option Completer Candidate]
           [org.jline.reader.impl DefaultParser]
           [org.jline.terminal TerminalBuilder]
           [org.jline.reader.impl.history DefaultHistory]
           [java.io EOFException]
           [java.lang.reflect InvocationTargetException]
           [clj_antlr ParseError])
  (:gen-class))

;; Two independent compiler-side counters synthesize hidden closure-wrapper
;; class names: walker.clj's for source-level `fn(...) do ... end` closures
;; ("AnonymousFunction_N") and lower.clj's for `spawn do ... end` blocks
;; ("AnonymousSpawn_N"). Both must stay invisible to REPL completion/type-
;; check bookkeeping below, so match either prefix rather than hardcoding one.
(defn- synthetic-anonymous-class-name?
  [^String name]
  (or (.startsWith name "AnonymousFunction_")
      (.startsWith name "AnonymousSpawn_")))

;;
;; REPL State
;;

(defonce ^:dynamic *repl-context* nil)
(defonce ^:dynamic *type-checking-enabled* (atom false))
(defonce ^:dynamic *repl-var-types* (atom {}))
;; Type aliases (`declare type Name = ...`) declared in earlier inputs, kept by
;; name so later lines and the type checker can resolve them.
(defonce ^:dynamic *repl-type-aliases* (atom {}))
;; Each session variable's type as its `let` declared it, aliases unexpanded
;; ({name -> type}). *repl-var-types* holds the types the compiled session
;; hands back, which have every alias expanded (it cannot resolve them), so a
;; variable declared `Array[Quantity]` comes back `Array[Integer]` and a later
;; `qs.add(-1)` no longer looks like it stores into a refinement. The checker
;; sees these instead, for the variables they cover.
(defonce ^:dynamic *repl-declared-var-types* (atom {}))
(defonce ^:dynamic *repl-backend*
  ;; Always :compiled: the interpreted REPL backend was removed (backend
  ;; alignment Stage D3). The interpreter remains reachable only through the
  ;; internal narrow-fallback paths (wrapped expressions, REPL type aliases,
  ;; the debugger) and the CLI's --interpret flag.
  (atom :compiled))
(defonce ^:dynamic *compiled-repl-session* (atom (compiled-repl/make-session)))

(def nex-keywords
  ["class" "enum" "deferred" "declare" "feature" "inherit" "end" "do" "if" "then" "else" "elseif"
   "when" "from" "until" "invariant" "variant" "require" "ensure"
   "let" "create" "convert" "to" "fn" "function" "and" "or" "implies" "old" "this" "note"
   "with" "import" "intern" "private" "raise" "rescue" "retry" "assert" "spawn"
   "select" "timeout" "repeat" "across" "case" "of"
   "true" "false" "nil"
   ;; strictly 'result' is not a keyword, but a pre-defined variable name.
   "result"])

(def nex-types
  ["Integer" "Byte" "Integer16" "Integer32" "Real" "Char" "Boolean" "String"
   "Array" "Map" "Set" "Map_Entry" "Min_Heap" "Atomic_Integer" "Atomic_Integer64" "Atomic_Boolean" "Atomic_Reference"
   "Task" "Channel" "Function" "Cursor" "Console" "Process" "Program"])

(def nex-builtins ["print" "println" "type_of" "type_is"])

(def nex-repl-commands
  [":help" ":quit" ":exit" ":clear" ":reset" ":classes" ":vars"
   ":typecheck" ":load"
   ":debug" ":break" ":tbreak" ":breaks" ":clearbreak" ":breakon"
   ":enable" ":disable" ":watch" ":watches" ":clearwatch"
   ":enablewatch" ":disablewatch"
   ":ignore" ":every"
   ":breaksave" ":breakload" ":debugscript"])

(defonce ^:dynamic *completer-ctx* (atom nil))

(defn make-nex-parser
  "Create a DefaultParser that also splits words at parentheses and commas,
  so that tab-completion works inside function-call arguments."
  []
  (proxy [DefaultParser] []
    (isDelimiterChar [^CharSequence buffer ^long pos]
      (let [ch (.charAt buffer (int pos))]
        (or (Character/isWhitespace ch)
            (= ch \() (= ch \)) (= ch \,))))))

(defn make-nex-completer
  "Create a JLine Completer that provides completions from static word
  lists and the dynamic REPL context stored in *completer-ctx*."
  []
  (reify Completer
    (complete [_ _reader line candidates]
      (let [word (.word line)]
        (when (seq word)
          (let [ctx        @*completer-ctx*
                var-names  (when ctx
                             (map name (keys @(:bindings (:globals ctx)))))
                cls-names  (when ctx
                             (->> (keys @(:classes ctx))
                                  (remove #(or (= % "__ReplTemp__")
                                               (synthetic-anonymous-class-name? %)
                                               (= % "Function")))
                                  (map name)))
                all-words  (concat nex-keywords nex-types nex-builtins
                                   nex-repl-commands
                                   var-names cls-names)]
            (doseq [w all-words]
              (when (.startsWith ^String w word)
                (.add candidates (Candidate. w))))))))))

(defn init-repl-context
  "Initialize or reset the REPL context"
  []
  (reset! *repl-var-types* {})
  (reset! *repl-declared-var-types* {})
  (reset! *repl-type-aliases* {})
  (reset! *compiled-repl-session* (compiled-repl/make-session))
  (interp/make-context))

;;
;; Input Reading
;;

(defn create-line-reader
  "Create a JLine LineReader with history support"
  []
  (let [terminal (-> (TerminalBuilder/builder)
                     (.system true)
                     (.build))
        history-file (io/file (System/getProperty "user.home") ".nex_history")]
    (-> (LineReaderBuilder/builder)
        (.terminal terminal)
        (.parser (make-nex-parser))
        (.variable LineReader/HISTORY_FILE (.getAbsolutePath history-file))
        (.option LineReader$Option/DISABLE_EVENT_EXPANSION true)
        (.completer (make-nex-completer))
        (.build))))

(defonce ^:dynamic *line-reader* nil)

(defn read-line-safe
  "Read a line using JLine, returning nil on EOF"
  [prompt-text]
  (try
    (when-not *line-reader*
      (throw (IllegalStateException. "Line reader not initialized")))
    (.readLine *line-reader* prompt-text)
    (catch EOFException _
      nil)
    (catch org.jline.reader.UserInterruptException _
      ;; Ctrl+C - return empty string to continue
      "")
    (catch org.jline.reader.EndOfFileException _
      ;; Ctrl+D - return nil to exit
      nil)
    (catch Exception e
      (println "Error reading input:" (.getMessage e))
      nil)))

(defn- sanitize-repl-line
  "Blank out string/char contents and comments in `line`, preserving its
   length and every other character's position, so the delimiter-balance
   and keyword-counting passes below aren't confused by a bracket or
   keyword that only appears inside a string literal or a comment."
  [line]
  (let [n (count line)]
    (loop [i 0
           in-string? false
           escaped? false
           out (StringBuilder.)]
      (if (>= i n)
        (str out)
        (let [ch (.charAt ^String line i)
              next-ch (when (< (inc i) n) (.charAt ^String line (inc i)))]
          (cond
            in-string?
            (cond
              escaped? (do (.append out \space)
                           (recur (inc i) true false out))
              (= ch \\) (do (.append out \space)
                            (recur (inc i) true true out))
              (= ch \") (do (.append out \space)
                            (recur (inc i) false false out))
              :else (do (.append out \space)
                        (recur (inc i) true false out)))

            (and (= ch \-) (= next-ch \-))
            ;; Rest of the line is a comment.
            (str out)

            (= ch \")
            (do (.append out \space)
                (recur (inc i) true false out))

            (and (= ch \#) next-ch (not= next-ch \{))
            ;; Character literals like #), #], or #} should not affect
            ;; delimiter balancing. Set literals start with #{, so keep
            ;; those characters visible to the delimiter pass.
            (let [j (cond
                      (Character/isLetterOrDigit next-ch)
                      (loop [j (inc i)]
                        (if (and (< j n)
                                 (Character/isLetterOrDigit (.charAt ^String line j)))
                          (recur (inc j))
                          j))

                      :else
                      (+ i 2))]
              (.append out (apply str (repeat (- j i) \space)))
              (recur j false false out))

            :else
            (do (.append out ch)
                (recur (inc i) false false out))))))))

;; A `when` is either a value-producing when-expression (`when c then x else
;; y end`, which opens its own `end`-terminated block) or a clause of
;; `match`/`select` (`when p then block`, which does not). Since both now
;; share the `then` keyword, they are told apart by context: a `when` is a
;; clause when its innermost enclosing construct is a `match`/`select`
;; guard. Only when-expressions count toward the open-block balance.
(def ^:private deferred-ensure-pattern
  "A deferred routine's `ensure` clause, which `end` closes (a bare
   `deferred` has none)."
  #"(?<![.\w])deferred\s+ensure\b")

(def ^:private union-decl-pattern
  "The start of a `union` or `enum union` declaration, which `end` closes.
   `union` is a soft keyword, so only its declaration position counts
   (`s.union(t)` is a call)."
  #"(?m)^\s*(?:enum\s+)?union\s+[A-Za-z_]")

(def ^:private extend-decl-pattern
  "The start of an `extend` declaration, which `end` closes. `extend` is a
   soft keyword, so only its declaration position counts: at the start of a
   line, followed by a type name and then nothing, generic parameters, `note`
   or `feature` (`extend and ok` or `x.extend(y)` is an expression)."
  #"(?m)^\s*extend\s+[A-Za-z_][\w./]*\s*(?:\[.*)?(?:\s*(?:note|feature)\b.*)?$")

(defn- count-when-expressions
  [text]
  (let [tokens (->> (re-seq #"(?m)(?<![.\w])deferred\s+ensure\b|^\s*(?:enum\s+)?union\s+[A-Za-z_]|^\s*extend\s+[A-Za-z_][\w./]*\s*(?:\[.*)?(?:\s*(?:note|feature)\b.*)?$|\bclass\b|\bdo\b|\bfrom\b|\brepeat\b|\bacross\b|\bif\b|\bcase\b|\bmatch\b|\bselect\b|\bwhen\b|\bthen\b|\belse\b|\bend\b" text)
                    ;; A deferred routine's ensure clause, a union declaration
                    ;; and an extend declaration are blocks like the rest.
                    (map #(if (or (re-matches deferred-ensure-pattern %)
                                  (re-matches union-decl-pattern %)
                                  (re-matches extend-decl-pattern %))
                            "class"
                            %)))]
    (loop [tokens tokens
           stack '()
           count 0]
      (if-let [token (first tokens)]
        (let [top (peek stack)]
          (case token
            ("class" "do" "from" "repeat" "across" "if" "case")
            (recur (rest tokens) (conj stack :block) count)

            ("match" "select")
            (recur (rest tokens) (conj stack :guard) count)

            "when"
            ;; A sibling clause closes the previous clause body first.
            (let [stack (if (= top :clausebody) (pop stack) stack)]
              (if (= (peek stack) :guard)
                (recur (rest tokens) (conj stack :clause) count)
                (recur (rest tokens) (conj stack :when) (inc count))))

            "then"
            ;; `then` after a clause's pattern opens that clause's body.
            (recur (rest tokens)
                   (if (= top :clause) (conj (pop stack) :clausebody) stack)
                   count)

            "else"
            ;; A trailing `else` closes the guard's last clause body.
            (recur (rest tokens)
                   (if (= top :clausebody) (pop stack) stack)
                   count)

            "end"
            (recur (rest tokens)
                   (cond
                     (= top :clausebody) (pop (pop stack)) ;; clause body + its guard
                     (seq stack) (pop stack)
                     :else stack)
                   count)

            (recur (rest tokens) stack count)))
        count))))

(defn- keyword-count
  "How many times the keyword KW occurs in TEXT as a keyword. One right after a
   `.` is a member name (`Byte_Array.from(...)`), not the start or end of a
   block, so it must not make the REPL wait for a matching `end`."
  [text kw]
  (count (re-seq (re-pattern (str "(?<![.\\w])" kw "\\b"))
                 (str/replace text #"\.\s+" "."))))

(defn- guard-if-count
  "How many `if`s in TEXT are `match` clause guards (`Step(dx, dy) if dx > 1
   then ...`). A guard opens no block of its own, so it has no `end`. A
   statement `if` starts its line or follows `then`, `else` or `do`; an `if`
   that follows a pattern on the same line is a guard."
  [text]
  (if (zero? (keyword-count text "match"))
    0
    (->> (str/split-lines (str/replace text #"\.\s+" "."))
         (mapcat (fn [line]
                   (let [m (re-matcher #"(?<![.\w])if\b" line)]
                     (loop [guards []]
                       (if (.find m)
                         (let [before (str/trimr (subs line 0 (.start m)))]
                           (recur (if (or (str/blank? before)
                                          (re-find #"(?<![.\w])(?:then|else|do)$" before))
                                    guards
                                    (conj guards before))))
                         guards)))))
         count)))

(defn continue-reading?
  "Check if we need to continue reading (unclosed block)"
  [lines]
  (let [raw-text (str/join "\n" lines)
        text (->> lines
                  (map sanitize-repl-line)
                  (str/join "\n"))
        delimiter-balance
        (reduce (fn [balance ch]
                  (case ch
                    \( (update balance :parens inc)
                    \) (update balance :parens dec)
                    \[ (update balance :brackets inc)
                    \] (update balance :brackets dec)
                    \{ (update balance :braces inc)
                    \} (update balance :braces dec)
                    balance))
                {:parens 0 :brackets 0 :braces 0}
                text)
        open-delimiters? (some pos? (vals delimiter-balance))
        ;; Count keyword pairs that need to be closed
        class-count (keyword-count text "class")
        feature-count (keyword-count text "feature")
        do-count (keyword-count text "do")
        from-count (keyword-count text "from")
        repeat-count (keyword-count text "repeat")
        across-count (keyword-count text "across")
        if-count (- (keyword-count text "if") (guard-if-count text))
        when-count (count-when-expressions text)
        case-count (keyword-count text "case")
        match-count (keyword-count text "match")
        select-count (keyword-count text "select")
        deferred-ensure-count (count (re-seq deferred-ensure-pattern text))
        union-count (count (re-seq union-decl-pattern text))
        extend-count (count (re-seq extend-decl-pattern text))
        end-count (keyword-count text "end")
        ;; In loops, 'do' is part of 'from...until...do...end', 'repeat...do...end', or 'across...do...end'
        ;; So subtract from-count, repeat-count, and across-count from do-count to avoid double-counting
        standalone-do-count (max 0 (- do-count from-count repeat-count across-count))
        ;; Total blocks that need closing
        open-blocks (+ class-count standalone-do-count from-count repeat-count
                       across-count if-count when-count case-count match-count select-count
                       deferred-ensure-count union-count extend-count)
        lines (vec (str/split-lines text))
        bare-function-header?
        (boolean
         (some identity
               (map-indexed
                (fn [idx line]
                  (when (and (re-find #"^\s*function\b" line)
                             (not (re-find #"\bdo\b" line)))
                    (not-any? #(re-find #"\bdo\b" %)
                              (subvec lines (inc idx)))))
                lines)))
        ;; A line ending on a dangling binary operator (e.g. `:=`, `+`, `and`)
        ;; needs a right-hand side, so keep reading. String and char literals
        ;; are collapsed to a placeholder first so that a literal ending in an
        ;; operator (e.g. `let s := "x :="`) is not mistaken for a dangling one.
        trailing-operator?
        (let [masked (-> raw-text
                         (str/replace #"\"(?:[^\"\\]|\\.)*\"" "0")
                         (str/replace #"#\w+" "0"))]
          (boolean
           (re-find #"(?::=|/=|<=|>=|\+|-|\*|/|%|\^|=|<|>|,|\band\b|\bor\b)$"
                    (str/trimr masked))))]
    ;; Continue if we have more opens than closes
    (or bare-function-header?
        open-delimiters?
        trailing-operator?
        (> open-blocks end-count))))

(defn read-input
  "Read potentially multi-line input from the user"
  []
  (when-let [first-line (read-line-safe "nex> ")]
    (if (str/starts-with? first-line ":")
      ;; REPL command - single line
      first-line
      ;; Code input - may be multi-line
      (loop [lines [first-line]]
        (if (continue-reading? lines)
          (if-let [next-line (read-line-safe "...  ")]
            (recur (conj lines next-line))
            ;; EOF during multi-line - return what we have
            (str/join "\n" lines))
          (str/join "\n" lines))))))

;;
;; REPL Commands
;;

(defn show-help []
  (println "╔════════════════════════════════════════════════════════════╗")
  (println "║                    NEX REPL HELP                           ║")
  (println "╚════════════════════════════════════════════════════════════╝")
  (println)
  (println "REPL Commands:")
  (println "  :help, :h, :?     - Show this help message")
  (println "  :quit, :q, :exit  - Exit the REPL (or press Ctrl+D)")
  (println "  :clear, :reset    - Clear all definitions and reset context")
  (println "  :classes          - List all defined classes")
  (println "  :vars             - List all defined variables")
  (println "  :typecheck on     - Enable type checking (validates code before execution)")
  (println "  :typecheck off    - Disable type checking (default)")
  (println "  :typecheck status - Show current type checking status")
  (println "  :load <path>      - Load and evaluate a .nex file")
  (println "  :debug on|off     - Enable/disable debugger")
  (println "  :debug status     - Show debugger status")
  (println "  :break <spec>     - Breakpoint: n | Class.method | Class.method:line | file.nex:line | field:name | Class#field")
  (println "  :tbreak <spec>    - Temporary breakpoint (auto-clears after first hit)")
  (println "  :breaks           - List breakpoints")
  (println "  :clearbreak <id|spec>- Remove one/matching breakpoints")
  (println "  :clearbreak all   - Remove all breakpoints")
  (println "  :enable <id|all>  - Enable one/all breakpoints")
  (println "  :disable <id|all> - Disable one/all breakpoints")
  (println "  :watch <expr>     - Add watchpoint (pause when value changes)")
  (println "  :watches          - List watchpoints")
  (println "  :clearwatch <id|all> - Remove watchpoint(s)")
  (println "  :enablewatch <id|all>  - Enable watchpoint(s)")
  (println "  :disablewatch <id|all> - Disable watchpoint(s)")
  (println "  :ignore <id> <n> - Ignore first n hits for a breakpoint")
  (println "  :every <id> <n>  - Break every n-th hit for a breakpoint")
  (println "  :breakon exception on|off - Pause when an exception is raised")
  (println "  :breakon contract on|off  - Pause on contract violations")
  (println "  :breakon <kind> filter <value> - Set break-on filter")
  (println "  :breakon <kind> clear         - Clear break-on filter")
  (println "  :breakon status           - Show break-on toggles")
  (println "  :breaksave <path> - Save breakpoints/watchpoints")
  (println "  :breakload <path> - Load breakpoints/watchpoints")
  (println "  :debugscript <path|off|status> - Script dbg prompt commands")
  (println)
  (println "Navigation:")
  (println "  Up/Down arrows    - Navigate command history")
  (println "  Ctrl+R            - Search command history")
  (println "  Ctrl+C            - Cancel current input")
  (println "  Ctrl+D            - Exit the REPL")
  (println)
  (println "Note: Command history is saved to ~/.nex_history")
  (println "Note: Compiled-backend fallback details are logged to ~/.nex/repl.log")
  (println)
  (println "Language Features:")
  (println "  • Define classes with 'class ClassName ... end'")
  (println "  • Create objects and call methods")
  (println "  • Use Design by Contract (require, ensure, invariant)")
  (println "  • Loops with contracts (from...until...do...end)")
  (println "  • Local variables with 'let'")
  (println "  • Built-in functions: print(), println()")
  (println)
  (println "Examples:")
  (println "  42                    # Expressions are automatically displayed")
  (println "  1 + 2                 # Arithmetic")
  (println "  \"hello\"               # Strings")
  (println "  1 < 2                 # Comparisons (shows true/false)")
  (println "  let x := 10           # Define variables")
  (println "  x + 5                 # Use variables in expressions")
  (println "  print(x)              # Print variable values")
  (println "  :vars                 # List all variables and their values")
  (println)
  (println "Multi-line input:")
  (println "  Start a class definition and press Enter")
  (println "  Continue typing on the '...  ' prompt")
  (println "  The REPL automatically detects when input is complete")
  (println))

(defn show-classes [ctx]
  (let [classes @(:classes ctx)]
    (if (empty? classes)
      (println "No classes defined.")
      (do
        (println "Defined classes:")
        (doseq [[class-name class-def] classes]
          (let [parents (:parents class-def)
                parent-names (when (seq parents)
                               (str " (inherits: "
                                    (str/join ", " (map :parent parents))
                                    ")"))]
            (println (str "  • " class-name parent-names))))))))

(defn- predeclared-binding?
  "Whether NAME = VALUE is still a predeclared name's own value (`console`,
   `program`), not one the user has since given it."
  [name value]
  (and (contains? predeclared/name-set name)
       (map? value)
       (contains? #{:Console :Program} (:nex-builtin-type value))))

(declare format-value)

(defn show-vars [ctx]
  ;; The predeclared names are in every session; listing them would only
  ;; bury the user's own variables.
  (let [bindings (remove (fn [[name value]] (predeclared-binding? name value))
                         @(:bindings (:globals ctx)))]
    (if (empty? bindings)
      (println "No variables defined.")
      (do
        (println "Defined variables:")
        (doseq [[var-name value] bindings]
          ;; Shown exactly as the REPL echoes a result (format-value), so an
          ;; array reads ["a", "b"] here too, not Clojure's ["a" "b"].
          (println (str "  • " var-name " = " (format-value ctx value))))))))

(declare eval-code)
(declare sync-compiled-session-into-interpreter!)

(defn normalize-load-path [raw]
  (let [trimmed (str/trim raw)]
    (if (and (>= (count trimmed) 2)
             (or (and (.startsWith trimmed "\"") (.endsWith trimmed "\""))
                 (and (.startsWith trimmed "'") (.endsWith trimmed "'"))))
      (subs trimmed 1 (dec (count trimmed)))
      trimmed)))

(defn resolve-user-path [path]
  (let [f (io/file path)]
    (if (.isAbsolute f)
      f
      (if-let [user-dir (System/getProperty "nex.user.dir")]
        (io/file user-dir path)
        f))))

(defn load-file-into-repl
  "Load and evaluate a .nex file, returning updated context."
  [ctx path]
  (let [path (normalize-load-path path)]
    (cond
      (str/blank? path)
      (do
        (println "Usage: :load <path-to-file.nex>")
        ctx)

      :else
      (let [;; Resolve relative paths against the user's original working directory
            ;; (NEX_USER_DIR is set by the nex shell script before cd-ing to NEX_HOME)
            file (resolve-user-path path)]
        (if-not (.exists file)
          (do
            (println (str "File not found: " (.getPath file)))
            ctx)
          (do
            (when-not (.endsWith (.getName file) ".nex")
              (println "Warning: expected a .nex file"))
            (eval-code ctx (slurp file) (.getPath file))))))))

(defn parse-contract-filter [s]
  (let [v (str/lower-case (str/trim s))]
    (case v
      "pre" :pre
      "post" :post
      "invariant" :invariant
      "assert" :assert
      s)))

(defn- repl-cmd-help [ctx input]
  (do (show-help) ctx))

(declare eval-code)

(defn session-context
  "A fresh context for an interactive session: init-repl-context, with the
   predeclared names (`console`, `program`; see nex.predeclared) already
   declared, as every program has them. Their declaration prints nothing."
  []
  (let [ctx (init-repl-context)
        source (str/join "\n" (for [[name type] predeclared/names]
                                 (str "let " name " := create " type)))]
    (binding [*out* (java.io.StringWriter.)]
      (eval-code ctx source))))

(defn- repl-cmd-quit [ctx input]
  :quit)

(defn- repl-cmd-clear [ctx input]
  (do
    (println "Context cleared.")
    (reset! *repl-var-types* {})
    (reset! *repl-declared-var-types* {})
    (reset! *repl-type-aliases* {})
    (reset! *compiled-repl-session* (compiled-repl/reset-session))
    (dbg/reset-run-state!)
    (session-context)))

(defn- repl-cmd-classes [ctx input]
  (do (show-classes ctx) ctx))

(defn- repl-cmd-vars [ctx input]
  (do (show-vars ctx) ctx))

(defn- repl-cmd-typecheck-on [ctx input]
  (do
    (reset! *type-checking-enabled* true)
    (println "Type checking enabled. Code will be validated before execution.")
    ctx))

(defn- repl-cmd-typecheck-off [ctx input]
  (do
    (reset! *type-checking-enabled* false)
    (println "Type checking disabled.")
    ctx))

(defn- repl-cmd-typecheck-status [ctx input]
  (do
    (println (str "Type checking is currently: "
                  (if @*type-checking-enabled* "ENABLED" "DISABLED")))
    ctx))

(defn- repl-cmd-load [ctx input]
  (let [path (subs input (min (count input) (count ":load")))]
    (load-file-into-repl ctx path)))

(defn- repl-cmd-debug-on [ctx input]
  (do
    (dbg/set-enabled! true)
    (println "Debugger enabled.")
    ctx))

(defn- repl-cmd-debug-off [ctx input]
  (do
    (dbg/set-enabled! false)
    (println "Debugger disabled.")
    ctx))

(defn- repl-cmd-debug-status [ctx input]
  (do
    (println (str "Debugger is currently: " (if (dbg/enabled?) "ENABLED" "DISABLED")))
    (println (str "Breakpoints: "
                  (if (seq (dbg/breakpoint-entries))
                    (str/join ", " (map dbg/breakpoint-entry->str (dbg/breakpoint-entries)))
                    "(none)")))
    (println (str "Watchpoints: "
                  (if (seq (dbg/watchpoint-entries))
                    (str/join ", " (map dbg/watchpoint-entry->str (dbg/watchpoint-entries)))
                    "(none)")))
    (println (str "Debug script: " (if (dbg/debug-script-active?) "loaded" "off")))
    ctx))

(defn- repl-cmd-break [ctx input]
  (let [parsed (dbg/parse-break-command (subs input (count ":break ")))]
    (if parsed
      (do
        (let [bp (cond-> (:spec parsed)
                   (:condition parsed) (assoc :condition (:condition parsed)))
              id (dbg/add-breakpoint! bp)]
          (println (str "Added breakpoint [" id "] " (dbg/breakpoint->str bp)
                        (when-let [cond-expr (:condition bp)]
                          (str " if " cond-expr)))))
        ctx)
      (do
        (println "Usage: :break <spec> [if <expr>]")
        (println "  spec: n | Class.method | Class.method:line | file.nex:line | field:name | Class#field")
        ctx))))

(defn- repl-cmd-tbreak [ctx input]
  (let [parsed (dbg/parse-break-command (subs input (count ":tbreak ")))]
    (if parsed
      (do
        (let [bp (cond-> (assoc (:spec parsed) :temporary true)
                   (:condition parsed) (assoc :condition (:condition parsed)))
              id (dbg/add-breakpoint! bp)]
          (println (str "Added temporary breakpoint [" id "] " (dbg/breakpoint->str bp)
                        (when-let [cond-expr (:condition bp)]
                          (str " if " cond-expr)))))
        ctx)
      (do
        (println "Usage: :tbreak <spec> [if <expr>]")
        (println "  spec: n | Class.method | Class.method:line | file.nex:line | field:name | Class#field")
        ctx))))

(defn- repl-cmd-breaks [ctx input]
  (do
    (if (seq (dbg/breakpoint-entries))
      (do
        (println "Breakpoints:")
        (doseq [entry (dbg/breakpoint-entries)]
          (println (str "  " (dbg/breakpoint-entry->str entry)))))
      (println "No breakpoints set."))
    ctx))

(defn- repl-cmd-clearbreak [ctx input]
  (let [arg (str/trim (subs input (count ":clearbreak")))]
    (cond
      (= (str/lower-case arg) "all")
      (do (dbg/clear-breakpoints!)
          (println "Cleared all breakpoints.")
          ctx)
      :else
      (if-let [id (dbg/parse-positive-int arg)]
        (let [removed (dbg/remove-breakpoint! id)]
          (if (pos? removed)
            (println (str "Cleared breakpoint [" id "]"))
            (println (str "No breakpoint with id [" id "]")))
          ctx)
        (if-let [parsed (dbg/parse-break-command arg)]
          (let [bp (cond-> (:spec parsed)
                     (:condition parsed) (assoc :condition (:condition parsed)))
                removed (dbg/remove-breakpoint! bp)]
            (println (str "Cleared " removed " breakpoint(s) matching " (dbg/breakpoint->str bp)
                          (when-let [cond-expr (:condition bp)]
                            (str " if " cond-expr))))
            ctx)
          (do
            (println "Usage: :clearbreak <id|spec|all>")
            (println "  spec: n | Class.method | Class.method:line | file.nex:line | field:name | Class#field")
            ctx))))))

(defn- repl-cmd-enable [ctx input]
  (let [arg (str/trim (subs input (count ":enable ")))
        arg-lower (str/lower-case arg)]
    (cond
      (= arg-lower "all")
      (do
        (dbg/set-all-breakpoints-enabled! true)
        (println "Enabled all breakpoints.")
        ctx)
      :else
      (if-let [id (dbg/parse-positive-int arg)]
        (do
          (if (dbg/set-breakpoint-enabled! id true)
            (println (str "Enabled breakpoint [" id "]"))
            (println (str "No breakpoint with id [" id "]")))
          ctx)
        (do
          (println "Usage: :enable <id|all>")
          ctx)))))

(defn- repl-cmd-disable [ctx input]
  (let [arg (str/trim (subs input (count ":disable ")))
        arg-lower (str/lower-case arg)]
    (cond
      (= arg-lower "all")
      (do
        (dbg/set-all-breakpoints-enabled! false)
        (println "Disabled all breakpoints.")
        ctx)
      :else
      (if-let [id (dbg/parse-positive-int arg)]
        (do
          (if (dbg/set-breakpoint-enabled! id false)
            (println (str "Disabled breakpoint [" id "]"))
            (println (str "No breakpoint with id [" id "]")))
          ctx)
        (do
          (println "Usage: :disable <id|all>")
          ctx)))))

(defn- repl-cmd-watch [ctx input]
  (let [parsed (dbg/parse-watch-command (subs input (count ":watch ")))]
    (if-not parsed
      (do
        (println "Usage: :watch <expr> [if <expr>]")
        ctx)
      (let [id (dbg/add-watchpoint! parsed)]
        (println (str "Added watchpoint [" id "] " (:expr parsed)
                      (when-let [cond-expr (:condition parsed)]
                        (str " if " cond-expr))))
        ctx))))

(defn- repl-cmd-watches [ctx input]
  (do
    (if (seq (dbg/watchpoint-entries))
      (do
        (println "Watchpoints:")
        (doseq [entry (dbg/watchpoint-entries)]
          (println (str "  " (dbg/watchpoint-entry->str entry)))))
      (println "No watchpoints set."))
    ctx))

(defn- repl-cmd-clearwatch [ctx input]
  (let [arg (str/trim (subs input (count ":clearwatch")))]
    (cond
      (= (str/lower-case arg) "all")
      (do
        (dbg/clear-watchpoints!)
        (println "Cleared all watchpoints.")
        ctx)
      :else
      (if-let [id (dbg/parse-positive-int arg)]
        (do
          (if (pos? (dbg/remove-watchpoint! id))
            (println (str "Cleared watchpoint [" id "]"))
            (println (str "No watchpoint with id [" id "]")))
          ctx)
        (do
          (println "Usage: :clearwatch <id|all>")
          ctx)))))

(defn- repl-cmd-enablewatch [ctx input]
  (let [arg (str/trim (subs input (count ":enablewatch ")))
        arg-lower (str/lower-case arg)]
    (cond
      (= arg-lower "all")
      (do
        (dbg/set-all-watchpoints-enabled! true)
        (println "Enabled all watchpoints.")
        ctx)
      :else
      (if-let [id (dbg/parse-positive-int arg)]
        (do
          (if (dbg/set-watchpoint-enabled! id true)
            (println (str "Enabled watchpoint [" id "]"))
            (println (str "No watchpoint with id [" id "]")))
          ctx)
        (do
          (println "Usage: :enablewatch <id|all>")
          ctx)))))

(defn- repl-cmd-disablewatch [ctx input]
  (let [arg (str/trim (subs input (count ":disablewatch ")))
        arg-lower (str/lower-case arg)]
    (cond
      (= arg-lower "all")
      (do
        (dbg/set-all-watchpoints-enabled! false)
        (println "Disabled all watchpoints.")
        ctx)
      :else
      (if-let [id (dbg/parse-positive-int arg)]
        (do
          (if (dbg/set-watchpoint-enabled! id false)
            (println (str "Disabled watchpoint [" id "]"))
            (println (str "No watchpoint with id [" id "]")))
          ctx)
        (do
          (println "Usage: :disablewatch <id|all>")
          ctx)))))

(defn- repl-cmd-ignore [ctx input]
  (let [parts (remove str/blank? (str/split (str/trim (subs input (count ":ignore "))) #"\s+"))
        id (dbg/parse-positive-int (first parts))
        n (try
            (let [v (Integer/parseInt (or (second parts) ""))]
              (when (>= v 0) v))
            (catch Exception _ nil))]
    (if (and id (some? n))
      (do
        (if (dbg/set-breakpoint-after! id n)
          (println (str "Breakpoint [" id "] will ignore first " n " hit(s)."))
          (println (str "No breakpoint with id [" id "]")))
        ctx)
      (do
        (println "Usage: :ignore <id> <n>")
        ctx))))

(defn- repl-cmd-every [ctx input]
  (let [parts (remove str/blank? (str/split (str/trim (subs input (count ":every "))) #"\s+"))
        id (dbg/parse-positive-int (first parts))
        n (dbg/parse-positive-int (second parts))]
    (if (and id n)
      (do
        (if (dbg/set-breakpoint-every! id n)
          (println (str "Breakpoint [" id "] will break every " n " hit(s)."))
          (println (str "No breakpoint with id [" id "]")))
        ctx)
      (do
        (println "Usage: :every <id> <n>")
        ctx))))

(defn- repl-cmd-breakon-status [ctx input]
  (let [{:keys [exception contract]} (dbg/break-on-status)
        filters (dbg/break-on-filters)
        exf (:exception filters)
        cf (:contract filters)]
    (println (str "break-on exception: " (if exception "on" "off")))
    (println (str "  exception filter: " (or exf "none")))
    (println (str "break-on contract: " (if contract "on" "off")))
    (println (str "  contract filter: " (or cf "none")))
    ctx))

(defn- repl-cmd-breakon [ctx input]
  (let [rest-arg (str/trim (subs input (count ":breakon ")))
        parts (remove str/blank? (str/split rest-arg #"\s+"))
        kind (first parts)
        flag (second parts)
        extra (str/join " " (drop 2 parts))]
    (cond
      (and (#{"exception" "contract"} (str/lower-case (or kind "")))
           (#{"on" "off"} (str/lower-case (or flag "")))
           (or (str/blank? extra) (= "on" (str/lower-case (or flag "")))))
      (let [k (keyword (str/lower-case kind))
            on? (= "on" (str/lower-case flag))]
        (dbg/set-break-on! k on?)
        (when (and on? (not (str/blank? extra)))
          (dbg/set-break-on-filter! k (if (= k :contract) (parse-contract-filter extra) extra)))
        (println (str "break-on " (name k) " set to " (if on? "on" "off")))
        ctx)
      (and (#{"exception" "contract"} (str/lower-case (or kind "")))
           (= "filter" (str/lower-case (or flag "")))
           (not (str/blank? extra)))
      (let [k (keyword (str/lower-case kind))
            filter-val (if (= k :contract) (parse-contract-filter extra) extra)]
        (dbg/set-break-on-filter! k filter-val)
        (println (str "break-on " (name k) " filter set to " filter-val))
        ctx)
      (and (#{"exception" "contract"} (str/lower-case (or kind "")))
           (= "clear" (str/lower-case (or flag ""))))
      (let [k (keyword (str/lower-case kind))]
        (dbg/clear-break-on-filter! k)
        (println (str "break-on " (name k) " filter cleared"))
        ctx)
      :else
      (do
        (println "Usage: :breakon <exception|contract> <on|off> [filter]")
        (println "   or: :breakon <exception|contract> filter <value>")
        (println "   or: :breakon <exception|contract> clear")
        ctx))))

(defn- repl-cmd-breaksave [ctx input]
  (let [path (normalize-load-path (subs input (count ":breaksave ")))
        file (resolve-user-path path)]
    (if (str/blank? path)
      (do
        (println "Usage: :breaksave <path>")
        ctx)
      (do
        (spit file (pr-str (dbg/snapshot-breakpoints-and-watchpoints)))
        (println (str "Saved breakpoints/watchpoints to " (.getPath file)))
        ctx))))

(defn- repl-cmd-breakload [ctx input]
  (let [path (normalize-load-path (subs input (count ":breakload ")))
        file (resolve-user-path path)]
    (cond
      (str/blank? path)
      (do
        (println "Usage: :breakload <path>")
        ctx)
      (not (.exists file))
      (do
        (println (str "File not found: " (.getPath file)))
        ctx)
      :else
      (try
        (let [snapshot (edn/read-string (slurp file))]
          (if (map? snapshot)
            (do
              (dbg/restore-breakpoints-and-watchpoints! snapshot)
              (println (str "Loaded breakpoints/watchpoints from " (.getPath file)))
              ctx)
            (do
              (println "Invalid breakpoint snapshot format.")
              ctx)))
        (catch Exception e
          (println (str "Error loading snapshot: " (.getMessage e)))
          ctx)))))

(defn- repl-cmd-debugscript-status [ctx input]
  (do
    (println (str "debugscript: " (if (dbg/debug-script-active?) "loaded" "off")))
    ctx))

(defn- repl-cmd-debugscript [ctx input]
  (let [arg (str/trim (subs input (count ":debugscript ")))
        arg-lower (str/lower-case arg)]
    (cond
      (= arg-lower "off")
      (do
        (dbg/clear-debug-script!)
        (println "Debugger script cleared.")
        ctx)
      (= arg-lower "status")
      (do
        (println (str "debugscript: " (if (dbg/debug-script-active?) "loaded" "off")))
        ctx)
      :else
      (let [file (resolve-user-path (normalize-load-path arg))]
        (if-not (.exists file)
          (do
            (println (str "File not found: " (.getPath file)))
            ctx)
          (do
            (dbg/set-debug-script! (str/split-lines (slurp file)))
            (println (str "Loaded debugger script: " (.getPath file)))
            ctx))))))

(def ^:private repl-commands
  "Ordered REPL command table; first match wins (mirrors the original cond order).
   :names = exact/alias match on the lower-cased input; :prefix = str/starts-with?."
  [{:names #{":help" ":h" ":?"} :handler repl-cmd-help}
   {:names #{":quit" ":q" ":exit"} :handler repl-cmd-quit}
   {:names #{":clear" ":reset"} :handler repl-cmd-clear}
   {:names #{":classes"} :handler repl-cmd-classes}
   {:names #{":vars"} :handler repl-cmd-vars}
   {:names #{":typecheck on"} :handler repl-cmd-typecheck-on}
   {:names #{":typecheck off"} :handler repl-cmd-typecheck-off}
   {:names #{":typecheck" ":typecheck status"} :handler repl-cmd-typecheck-status}
   {:prefix ":load" :handler repl-cmd-load}
   {:names #{":debug on"} :handler repl-cmd-debug-on}
   {:names #{":debug off"} :handler repl-cmd-debug-off}
   {:names #{":debug" ":debug status"} :handler repl-cmd-debug-status}
   {:prefix ":break " :handler repl-cmd-break}
   {:prefix ":tbreak " :handler repl-cmd-tbreak}
   {:names #{":breaks"} :handler repl-cmd-breaks}
   {:prefix ":clearbreak" :handler repl-cmd-clearbreak}
   {:prefix ":enable " :handler repl-cmd-enable}
   {:prefix ":disable " :handler repl-cmd-disable}
   {:prefix ":watch " :handler repl-cmd-watch}
   {:names #{":watches"} :handler repl-cmd-watches}
   {:prefix ":clearwatch" :handler repl-cmd-clearwatch}
   {:prefix ":enablewatch " :handler repl-cmd-enablewatch}
   {:prefix ":disablewatch " :handler repl-cmd-disablewatch}
   {:prefix ":ignore " :handler repl-cmd-ignore}
   {:prefix ":every " :handler repl-cmd-every}
   {:names #{":breakon" ":breakon status"} :handler repl-cmd-breakon-status}
   {:prefix ":breakon " :handler repl-cmd-breakon}
   {:prefix ":breaksave " :handler repl-cmd-breaksave}
   {:prefix ":breakload " :handler repl-cmd-breakload}
   {:names #{":debugscript" ":debugscript status"} :handler repl-cmd-debugscript-status}
   {:prefix ":debugscript " :handler repl-cmd-debugscript}])

(defn handle-command [ctx input]
  (let [input-lower (str/lower-case input)]
    (if-let [{:keys [handler]} (some (fn [{:keys [names prefix] :as cmd}]
                                       (when (if names
                                               (contains? names input-lower)
                                               (str/starts-with? input-lower prefix))
                                         cmd))
                                     repl-commands)]
      (handler ctx input)
      (do
        (println (str "Unknown command: " input))
        (println "Type :help for available commands")
        ctx))))

;;
;; Code Evaluation
;;

(defn wrap-as-method
  "Wrap code in a temporary class and method structure for parsing"
  [code]
  ;; For expressions, we need to use them as the result value
  (str "class __ReplTemp__\n"
       "  feature\n"
       "    __eval__() do\n"
       "      " code "\n"
       "    end\n"
       "end"))

(defn wrap-expression
  "Wrap an expression so it can be evaluated and its result returned"
  [expr]
  ;; Directly wrap in print() - this handles both expressions and identifiers
  (str "class __ReplTemp__\n"
       "  feature\n"
       "    __eval__() do\n"
       "      print(" expr ")\n"
       "    end\n"
       "end"))

(defn- top-level-safe-call-when-expr
  "A bare safe call typed at the REPL (e.g. `b?.get_value`) parses in statement
   position and desugars to a value-discarding scoped-block, so the REPL has no
   value to echo. When the parsed program is exactly such a safe call on a simple
   identifier receiver, rebuild it as the value-bearing `when` expression (the
   same shape used in expression position) so the result is echoed. Returns the
   rewritten AST, or the original AST when it does not match."
  [ast]
  (let [stmts (:statements ast)
        stmt (first stmts)
        [binding guard] (:body stmt)]
    (if (and (= 1 (count stmts))
             (= :scoped-block (:type stmt))
             (nil? (:rescue stmt))
             (= 2 (count (:body stmt)))
             (= :let (:type binding))
             (:synthetic binding)
             (string? (:name binding))
             (str/starts-with? (:name binding) "__safe_receiver_")
             (= :identifier (:type (:value binding)))
             (= :if (:type guard))
             (= 1 (count (:then guard)))
             (= :call (:type (first (:then guard))))
             (nil? (:else guard)))
      (let [target-expr (:value binding)
            call (first (:then guard))]
        (assoc ast :statements
               [{:type :when
                 :condition {:type :binary
                             :operator "/="
                             :left target-expr
                             :right {:type :nil}}
                 :consequent (assoc call :target (:name target-expr))
                 :alternative {:type :nil}}]))
      ast)))

(defn- compiled-object-class-name
  [value]
  (when (and value (= :compiled @*repl-backend*))
    (let [session @*compiled-repl-session*
          known-classes @(:classes (:state session))
          simple-name (some-> value .getClass .getName (str/split #"\.") last)]
      (cond
        (contains? known-classes simple-name)
        simple-name

        :else
        (when-let [[_ candidate] (and simple-name
                                      (re-matches #"(.+)_\d{4}" simple-name))]
          (when (contains? known-classes candidate)
            candidate))))))

(defn format-value
  "The text the REPL shows for a result. An instance of a class shows through
   the class's `to_string` when it defines one (as `print` does); with no
   `to_string` it shows `#<Class object>`. CTX, when given, lets interpreter
   objects (and collections of them) do the same."
  ([value] (format-value nil value))
  ([ctx value]
   (or (when (and value (= :compiled @*repl-backend*))
         (compiled-runtime/format-display-value (:state @*compiled-repl-session*) value))
       (if-let [class-name (compiled-object-class-name value)]
         (str "#<" class-name " object>")
         (if ctx
           (bi/format-value-with-ctx ctx value)
           (interp/nex-format-value value))))))

(defn format-type
  "Format a type value for REPL display"
  [type-val]
  (cond
    (nil? type-val) nil
    ;; An argument inference left open (`[]` is Array[unknown]) reads as Any.
    (= type-val tc/unknown-type-arg) "Any"
    (string? type-val) type-val
    (map? type-val) (let [base (:base-type type-val)
                          params (or (:type-params type-val) (:type-args type-val))
                          core-type (if (seq params)
                                      (str base "[" (str/join ", " (map format-type params)) "]")
                                      base)]
                      (if (:detachable type-val)
                        (str "?" core-type)
                        core-type))
    :else (str type-val)))

(defn infer-result-type
  "Infer and format the type of an expression in the REPL context.
   Returns a formatted type string, or nil if inference fails."
  [ctx expr-node]
  (when (and @*type-checking-enabled* expr-node)
    (try
      (when-let [t (case (:type expr-node)
                     :let (or (:var-type expr-node)
                              (get @*repl-var-types* (:name expr-node))
                              (when-let [value (:value expr-node)]
                                (tc/infer-expression-type
                                 value
                                 {:classes (vals @(:classes ctx))
                                  :imports @(:imports ctx)
                                  :var-types @*repl-var-types*})))
                     ;; the variable's type, which an assignment leaves as it was
                     :assign (or (get @*repl-var-types* (:target expr-node))
                                 (when-let [value (:value expr-node)]
                                   (tc/infer-expression-type
                                    value
                                    {:classes (vals @(:classes ctx))
                                     :imports @(:imports ctx)
                                     :var-types @*repl-var-types*})))
                     (tc/infer-expression-type
                      expr-node
                      {:classes (vals @(:classes ctx))
                       :imports @(:imports ctx)
                       :var-types @*repl-var-types*}))]
        (format-type t))
      (catch Exception _
        nil))))

(def builtin-sortable-types
  #{"Integer" "Byte" "Integer16" "Integer32" "Real" "Char" "Boolean" "String"})

(defn- normalized-type-params
  [t]
  (or (:type-params t) (:type-args t)))

(defn- nonbuiltin-array-sort?
  [ctx node]
  (when (and (map? node)
             (= :call (:type node))
             (= "sort" (:method node))
             (:target node))
    (let [env {:classes (vals @(:classes ctx))
               :imports @(:imports ctx)
               :var-types @*repl-var-types*}
          tc-env (let [e (tc/make-type-env)]
                   (doseq [class-def (vals @(:classes ctx))]
                     (tc/env-add-class e (:name class-def) class-def))
                   e)
          target-type (try (tc/infer-expression-type (:target node) env)
                           (catch Exception _ nil))
          type-params (when (map? target-type)
                        (normalized-type-params target-type))
          element-type (first type-params)]
      (and (= "Array" (:base-type target-type))
           (string? element-type)
           (not (contains? builtin-sortable-types element-type))
           (not (tc/types-compatible? tc-env element-type "Comparable"))))))

(defn- uncompiled-user-function-call?
  [node]
  (when (and (= :compiled @*repl-backend*)
             (map? node)
             (= :call (:type node))
             (nil? (:target node)))
    (let [function-name (:method node)
          binding-type (get @*repl-var-types* function-name)
          compiled-function-names (when-let [session @*compiled-repl-session*]
                                    (set (keys @(:functions (:state session)))))]
      (and binding-type
           (not (contains? compiled-function-names function-name))))))

(defn- type-expr-type-names
  "Every type name referenced by a type annotation, which may be a bare string
  (`\"Integer\"`) or a structured type (`{:base-type .. :type-args .. :param-types
  .. :return-type ..}`)."
  [t]
  (cond
    (string? t) [t]
    (map? t) (concat (when-let [b (:base-type t)] [b])
                     (mapcat type-expr-type-names (:type-args t))
                     (mapcat (comp type-expr-type-names :type) (:param-types t))
                     (type-expr-type-names (:return-type t)))
    :else nil))

(defn- references-type-alias?
  "True when any type annotation in `ast` names one of `alias-names`. Used to
  steer alias-typed inputs to the interpreter, which ignores type annotations,
  since the compiled backend's lowering cannot resolve declared aliases."
  [alias-names ast]
  (and (seq alias-names)
       (let [annotation-keys [:var-type :target-type :return-type :field-type
                              :element-type :value-type :key-type]]
         (boolean
          (some (fn [node]
                  (when (map? node)
                    (let [from-keys (mapcat #(type-expr-type-names (get node %))
                                            annotation-keys)
                          ;; a parameter's `:type` is a type, but a node's `:type`
                          ;; is its kind keyword — only the former is a string/map.
                          from-param (let [t (:type node)]
                                       (when (or (string? t) (and (map? t) (:base-type t)))
                                         (type-expr-type-names t)))]
                      (some alias-names (concat from-keys from-param)))))
                (aw/maps ast))))))

(defn- ast-needs-interpreter-fallback?
  [ctx ast]
  (or (references-type-alias? (set (keys @*repl-type-aliases*)) ast)
      (let [top-nodes (concat (:statements ast)
                              (:calls ast)
                              (:functions ast))
            nodes (aw/maps top-nodes)]
        (boolean
         (some (fn [node]
                 (or (nonbuiltin-array-sort? ctx node)
                     (uncompiled-user-function-call? node)))
               nodes)))))

(defn- ast-empty?
  "True when the AST carries nothing to run or declare — e.g. a comment-only
   or blank input. Such input never reaches the compiled backend, so it
   should be a silent no-op rather than a declined-and-fell-back-to-the-
   interpreter warning."
  [ast]
  (not (or (seq (:functions ast))
           (seq (:statements ast))
           (seq (:classes ast))
           (seq (:imports ast))
           (seq (:interns ast))
           (seq (:calls ast)))))

(defn- ast-declares-class-or-function?
  "True when AST introduces a real class or function definition, as opposed to
   a plain statement/expression cell (`__ReplTemp__` is the internal wrapper
   class used to run a bare statement, not a user definition).

   Mirrors `nex.compiler.jvm.repl/declares-class-or-function?` — kept as a
   separate check here because this predicate runs on the *original* AST,
   before `compile-and-eval!` augments it with prior-session context."
  [ast]
  (boolean (or (seq (remove #(= % "__ReplTemp__") (map :name (filter map? (:classes ast)))))
               (seq (:functions ast)))))

(defn- fallback-eligible-compiled-error?
  "True when E is a narrow, known-safe reason to silently re-run a cell on the
   interpreter. Never true for a class/function-declaring cell: such a
   definition persists for the rest of the session, and once it is only
   defined on the interpreter, a subclass calling `super.method()` against it
   throws \"Undefined variable: super\" (the interpreter does not implement
   that call — see `nex.this-super-test/super-method-call`) with no earlier
   warning that anything fell back. A declaring cell that hits this should
   surface as a visible error instead, same as any other compiled-backend gap."
  [^clojure.lang.ExceptionInfo e declaring?]
  (and (not declaring?)
       (contains? #{"Only eq/neq object comparisons are supported"
                    "Array.sort requires Comparable elements"}
                  (.getMessage e))))

(defn- sync-compiled-session-into-interpreter!
  [ctx]
  (when (= :compiled @*repl-backend*)
    (let [{:keys [var-types]} (compiled-repl/sync-session->interpreter!
                               @*compiled-repl-session*
                               ctx)]
      (reset! *repl-var-types* var-types))))

(defn- repl-alias-env
  "A minimal type-checker environment carrying just the active REPL type
  aliases, suitable for `tc/expand-type-aliases`. A generic alias's param list
  goes in too: without it `Pair[String]` (for `declare type Pair[T] = ...`)
  expands to its raw body `Array[T]`, leaving the recorded variable type with
  an unbound `T` that later calls (`ps.add(...)`) then fail to match."
  []
  {:type-aliases (atom (into {}
                             (map (fn [[k v]] [k (:type-expr v)]))
                             @*repl-type-aliases*))
   :type-alias-generic-params (atom (into {}
                                          (keep (fn [[k v]]
                                                  (when (seq (:generic-params v))
                                                    [k (:generic-params v)])))
                                          @*repl-type-aliases*))
   :parent nil})

(defn- expand-alias-type
  [env t]
  (if (and t (or (string? t) (map? t)))
    (tc/expand-type-aliases env t)
    t))

(defn- expand-type-aliases-in-ast
  "Rewrite every declared-type annotation in `ast` through the active REPL type
  aliases. The compiled backend is alias-agnostic: a variable recorded with an
  alias type (e.g. `Goods`) would later be treated as an unknown user class and
  fail to resolve to a JVM type, so the underlying type must be substituted
  before the AST reaches the compiled session."
  [ast]
  (if (empty? @*repl-type-aliases*)
    ast
    (let [env (repl-alias-env)
          ;; A node's own `:type` is its kind keyword; only a parameter's
          ;; `:type` (a string or `:base-type` map) is an annotation.
          type-key? (fn [k v]
                      (or (contains? #{:var-type :target-type :return-type :field-type
                                       :element-type :value-type :key-type} k)
                          (and (= k :type)
                               (or (string? v) (and (map? v) (:base-type v))))))
          walk (fn walk [node]
                 (cond
                   (map? node)
                   (reduce-kv (fn [m k v]
                                (assoc m k (if (type-key? k v)
                                             (expand-alias-type env v)
                                             (walk v))))
                              {} node)
                   (sequential? node) (mapv walk node)
                   :else node))]
      (walk ast))))

(defn- expand-type-aliases-in-var-types
  [var-types]
  (if (empty? @*repl-type-aliases*)
    var-types
    (let [env (repl-alias-env)]
      (into {} (map (fn [[k v]] [k (expand-alias-type env v)])) var-types))))

(defn- sync-interpreter-back-into-compiled-session!
  [ctx ast source-id]
  (when (= :compiled @*repl-backend*)
    (reset! *compiled-repl-session*
            (compiled-repl/sync-interpreter->session!
             @*compiled-repl-session*
             ctx
             (expand-type-aliases-in-var-types @*repl-var-types*)
             (expand-type-aliases-in-ast ast)
             source-id))))

(defn- unwrap-user-visible-exception
  [e]
  (loop [e e]
    (if (instance? InvocationTargetException e)
      (if-let [cause (.getCause ^InvocationTargetException e)]
        (recur cause)
        e)
      e)))

(defn- flush-compiled-output-on-error!
  []
  (when-let [session @*compiled-repl-session*]
    (when-let [state (:state session)]
      (let [output (compiled-runtime/state-output state)]
        (when (seq output)
          (doseq [line output]
            (println line))
          (compiled-runtime/clear-output! state))))))

(defn looks-like-class?
  "Check if input looks like a top-level declaration"
  [input]
  (or (re-find #"^\s*class\s+" input)
      (re-find #"^\s*declare\s+function\s+" input)
      (re-find #"^\s*function\s+" input)
      (re-find #"^\s*import\s+" input)
      (re-find #"^\s*intern\s+" input)))

(defn looks-like-statement?
  "Check if input needs to be wrapped in a method"
  [input]
  (or (re-find #"^\s*let\s+" input)
      (re-find #"^\s*if\s+" input)
      (re-find #"^\s*from\s+" input)
      (re-find #"^\s*repeat\s+" input)
      (re-find #"^\s*across\s+" input)
      (re-find #"^\s*do\s+" input)))

(defn looks-like-top-level-mutation?
  "Check if input is a top-level let/assignment shape that should get a raw
   compiled-path parse attempt before falling back to wrapper-based execution."
  [input]
  (or (re-find #"^\s*let\s+" input)
      (re-find #"^\s*[a-zA-Z_][a-zA-Z0-9_]*(?:\.[a-zA-Z_][a-zA-Z0-9_]*)?\s*:=" input)))

(defn looks-like-raw-compiled-statement?
  "Check if input is a top-level statement shape that should get a raw
   compiled-path parse attempt before wrapper fallback."
  [input]
  (or (looks-like-top-level-mutation? input)
      (re-find #"^\s*if\b" input)
      (re-find #"^\s*from\b" input)
      (re-find #"^\s*repeat\b" input)
      (re-find #"^\s*across\b" input)
      (re-find #"^\s*do\b" input)
      (re-find #"^\s*case\b" input)
      (re-find #"^\s*raise\b" input)
      (re-find #"^\s*retry\b" input)
      (re-find #"^\s*convert\b" input)
      (re-find #"^\s*with\b" input)
      (re-find #"^\s*select\b" input)))

(defn looks-like-identifier?
  "Check if input is a simple identifier (variable name)"
  [input]
  (re-matches #"^\s*[a-zA-Z_][a-zA-Z0-9_]*\s*$" input))

(defn- inject-session-refinements
  "Re-run convert-alias resolution and refinement-check injection on a freshly
   parsed REPL cell for aliases and refinements declared in EARLIER cells. Refinement narrowing checks are injected at parse
   time (nex.walker), which only sees the current cell's `declare type ... where`;
   a `let x: R := v` whose refinement R was declared on a previous line would
   otherwise carry no check. The current cell's own refinements are already
   injected by the parser, so they are excluded here to avoid a duplicate check.
   `prior-aliases` is the session alias map, which at call time holds only earlier
   cells' aliases (the current cell's are recorded afterwards)."
  [ast prior-aliases]
  (let [current-names (set (map :name (:type-aliases ast)))
        prior (->> (vals prior-aliases)
                   (remove #(contains? current-names (:name %)))
                   vec)
        prior-refinements (filterv :refinement prior)
        orig-aliases (:type-aliases ast)]
    (cond-> ast
      ;; A `convert` to an alias or refinement declared in an earlier cell:
      ;; resolved here for the same reason (the parser's pass only saw this
      ;; cell's aliases), which also adds a refinement's checker function.
      (seq prior)
      (-> (assoc :type-aliases (vec (concat prior orig-aliases)))
          walker/resolve-convert-aliases
          (assoc :type-aliases orig-aliases))

      (seq prior-refinements)
      (-> (assoc :type-aliases prior-refinements)
          walker/inject-refinement-checks
          (assoc :type-aliases orig-aliases))

      ;; Functions checking a refinement used as a type argument
      ;; (`Array[Quantity]`) written in this cell, for one declared in any
      ;; cell; those the session already defined are not made again.
      (seq prior-aliases)
      (-> (assoc :type-aliases (vec (concat prior orig-aliases)))
          (walker/add-element-refinement-checkers
           (set (keys @(:function-asts @*compiled-repl-session*))))
          (assoc :type-aliases orig-aliases)))))

(defn- build-exec-ctx
  "The context this input actually evaluates against: `ctx` plus debug-source/
   debug-stack bookkeeping, and (only when the debugger is enabled) a debug
   hook wired up to read-line-safe/wrap-expression."
  [ctx source-id]
  (let [base-ctx (assoc ctx
                        :debug-source source-id
                        :debug-stack [{:class "<repl>"
                                       :method "<top>"
                                       :env (:current-env ctx)
                                       :source source-id}])]
    (if (dbg/enabled?)
      (assoc base-ctx
             :debug-hook (dbg/make-debug-hook {:read-line-fn read-line-safe
                                               :wrap-expression-fn wrap-expression})
             :debug-depth 0)
      base-ctx)))

(defn- parse-repl-input
  "Parse one REPL input string into an AST, choosing how to parse it along
   the way. Returns `[ast was-wrapped? is-expression?]`:
   - `was-wrapped?` is true when `input` had to be wrapped in a synthetic
     method (see `wrap-as-method`/`wrap-expression`) to parse/evaluate at
     all — `eval-wrapped-input!` unwraps its body before running it.
   - `is-expression?` is true only when the wrap was `wrap-expression`
     (input's value, not just its side effects, is wanted).

   In compiled REPL mode, a top-level let/assignment gets a raw parse +
   compiled-eligibility attempt first, ahead of the wrapper-based fallback
   chain below."
  [input]
  (let [compiled-raw-candidate? (and (= :compiled @*repl-backend*)
                                     (not (dbg/enabled?))
                                     (looks-like-raw-compiled-statement? input))
        raw-compiled-attempt (when compiled-raw-candidate?
                               (try
                                 (let [raw-ast (p/ast input)]
                                   [raw-ast false false])
                                 (catch Exception _
                                   nil)))]
    (or raw-compiled-attempt
        (let [code-to-parse (cond
                              ;; Class definition - parse as is
                              (looks-like-class? input)
                              input

                              ;; Statement that needs wrapping
                              (looks-like-statement? input)
                              (wrap-as-method input)

                              ;; Try as a method call first, if it fails, wrap it
                              :else
                              input)]
          (try
            ;; Bare identifiers parse as methodCall but should
            ;; evaluate as expressions (return their value)
            (if (and (= code-to-parse input)
                     (looks-like-identifier? input))
              [(p/ast (wrap-expression input)) true true]
              (let [parsed (p/ast code-to-parse)]
                [(if (= code-to-parse input)
                   (top-level-safe-call-when-expr parsed)
                   parsed)
                 (not= code-to-parse input) false]))
            (catch Exception e
              ;; If parsing failed and we haven't wrapped yet, try wrapping
              (if (= code-to-parse input)
                (try
                  [(p/ast (wrap-expression input)) true true]
                  (catch Exception _e2
                    ;; If expression wrapping fails, try as statement
                    (try
                      [(p/ast (wrap-as-method input)) true false]
                      (catch Exception _e3
                        ;; All attempts failed - throw the ORIGINAL error
                        ;; so line numbers reference the user's actual code
                        (throw e)))))
                (throw e))))))))

(defn- sync-and-remember-type-aliases!
  "Sync the compiled session's state into the interpreter context, then
   record any type aliases this input declares — directly, or via an
   `intern` it brings into scope — so later REPL lines (and the type
   checker) can resolve them by name. Without the interned half, a
   refinement type declared in an interned file (rather than typed
   directly at the REPL) type-checked as an outright \"Undefined type\"
   everywhere it was used, since `*repl-type-aliases*` is the only source
   `type-check-repl-input!` draws `:type-aliases` from, and it was never
   populated from it."
  [exec-ctx source-id ast]
  (sync-compiled-session-into-interpreter! exec-ctx)
  (let [declared (concat (intern/resolve-interned-type-aliases source-id ast)
                         (:type-aliases ast))
        session (reduce #(assoc %1 (:name %2) %2) @*repl-type-aliases* declared)]
    ;; A recursive alias (`declare type Pair = Function(Integer, Pair): ?Pair`)
    ;; has no finite expansion, so it is turned away before it's recorded:
    ;; once in the session, every later line expanding aliases would overflow
    ;; the stack — whether or not type checking is on.
    ;; This input's own aliases first, so the cycle is named from the one
    ;; just declared (earlier cells' aliases have none among themselves).
    (when-let [cycle (tc/type-alias-cycle (concat declared (vals session)))]
      (let [e (tc/type-alias-cycle-error (session (first cycle)) cycle)]
        (println (tc/format-type-error (:error (ex-data e))))
        (throw (ex-info "Type checking failed" {:errors [(:error (ex-data e))]}))))
    (reset! *repl-type-aliases* session)))

(defn- session-builtin-extension-functions
  "The functions earlier inputs' extensions of built-in types generated
   (nex.extend/builtin-extension-functions), from whichever backend ran
   them."
  [ctx]
  (->> (concat (filter :builtin-extension (vals @(:function-asts @*compiled-repl-session*)))
               (some-> (:builtin-extension-fns ctx) deref vals))
       (reduce (fn [m f] (assoc m (:name f) f)) {})
       vals))

(defn- fold-session-extensions
  "AST with each `extend` block whose target this input or an earlier one
   declares folded into that class (docs/proposals/open-features.md): an
   extension of an earlier input's class becomes a redefinition of it, with
   the features added, so both backends take it in through the REPL's
   ordinary class redefinition. An extension of a class not known yet (one a
   module interned by this input declares) stays in :extensions, for the
   type checker and the backends to apply with the module."
  [ctx source-id ast]
  (if (empty? (:extensions ast))
    ast
    (extend/apply-extensions
     ast source-id
     {:lookup (fn [target]
                (let [cd (get @(:classes ctx) target)]
                  ;; Generated function classes are not user classes.
                  (when (and (map? cd) (= :class (:type cd)))
                    cd)))
      :builtin-features (fn [target]
                          (into #{} (comp (filter #(= target (get-in % [:builtin-extension :type])))
                                          (map #(get-in % [:builtin-extension :feature])))
                                (session-builtin-extension-functions ctx)))
      ;; An earlier input's `import` may name the Java class extended.
      :imports @(:imports ctx)
      :leave-unresolved? true})))

(defn- checkable-repl-input?
  "Whether there's anything in `ast` worth type-checking."
  [ast]
  (and (= (:type ast) :program)
       (or (seq (:classes ast)) (seq (:functions ast))
           (seq (:statements ast)) (seq (:calls ast))
           (seq (:extensions ast))
           ;; What an interned module declares is checked with the
           ;; session, as a file's interns are with the file: an
           ;; `extend` block in one module can leave a class another
           ;; declares short of a deferred feature.
           (seq (:interns ast)))))

(defn- contains-anonymous-function?
  [ast]
  (boolean (some #(and (map? %) (= :anonymous-function (:type %)))
                 (tree-seq coll? seq ast))))

(declare check-repl-input)

(defn- reject-top-level-ghost!
  "Throw, as a type error does, when AST, a REPL input, declares a ghost
   variable outside any routine's body: a later input would read it, and a
   run never has one (nex.ghost). Whether or not type checking is on."
  [ast]
  (let [top (if (= :program (:type ast))
              (concat (:statements ast) (:calls ast)
                      ;; a statement wrapped as the body of __ReplTemp__'s method
                      (for [c (:classes ast)
                            :when (= "__ReplTemp__" (:name c))
                            section (:body c)
                            m (:members section)]
                        (select-keys m [:body :rescue])))
              [ast])]
    (when-let [{:keys [node]} (first (ghost/top-level-errors top))]
      (let [message "a ghost variable cannot be declared in the REPL: only in a routine's body"]
        (println (str "Type error"
                      (when (:dbg/line node) (str " at line " (:dbg/line node)))
                      ": " message))
        (throw (ex-info "Type checking failed" {:errors [message]}))))))

(defn- type-check-repl-input!
  "Type-check `ast` against the session so far (`ctx`'s previously defined
   classes/functions/imports plus everything interned), when type checking
   is on and there's actually something in `ast` worth checking. Throws
   `ex-info` (after printing each error) on failure; otherwise returns
   tc/type-check's result (its :lambda-types and :extension-calls are what
   the caller needs), or nil when nothing was checked.

   With type checking off, an input holding a `fn` literal is still checked,
   quietly, for its :lambda-types: a parameter type left out
   (`xs.filter(fn (x) => x > 0)`) is known only to the checker, and without
   it a function or class whose body holds such a literal could not be
   compiled, so it was never defined. Likewise, while the session extends a
   built-in type, every input is checked quietly for its :extension-calls,
   without which a call of an extension feature would be compiled as a call
   of a built-in method that does not exist. Nothing is printed and nothing
   fails; whatever the checker could infer is used."
  [ctx ast source-id]
  (cond
    (not (checkable-repl-input? ast))
    nil

    @*type-checking-enabled*
    (let [result (check-repl-input ctx ast source-id)]
      (when-not (:success result)
        (doseq [line (tc/format-type-errors result)]
          (println line))
        (throw (ex-info "Type checking failed" {:errors (:errors result)})))
      result)

    ;; A call of a feature an extension gives a built-in type (`"Level".
    ;; is_palindrome`) reaches the function that implements it only through
    ;; the checker's :extension-calls, so such an input is checked quietly
    ;; for those too, whenever this input or an earlier one extends a
    ;; built-in type.
    (or (contains-anonymous-function? ast)
        (seq (:extensions ast))
        (seq (session-builtin-extension-functions ctx)))
    (try
      (select-keys (check-repl-input ctx ast source-id) [:lambda-types :extension-calls])
      (catch Throwable _ nil))

    :else nil))

(defn- check-repl-input
  "tc/type-check's result for `ast` checked against the session so far; see
   `type-check-repl-input!`."
  [ctx ast source-id]
  (do
    ;; Create an augmented AST that includes previously defined classes
    ;; so the type checker knows about them
    (let [prev-functions (vals @(:function-asts @*compiled-repl-session*))
          synthetic-function-class-names (set (map :class-name prev-functions))
          referenced-anonymous-class-names (->> (vals @*repl-var-types*)
                                                (filter string?)
                                                (filter synthetic-anonymous-class-name?)
                                                set)
          prev-classes (remove #(or (= "__ReplTemp__" (:name %))
                                    (contains? synthetic-function-class-names (:name %))
                                    (and (synthetic-anonymous-class-name? (str (:name %)))
                                         (not (contains? referenced-anonymous-class-names (:name %)))))
                               (vals @(:classes ctx)))
          {intern-classes :classes
           intern-functions :functions
           intern-extensions :extensions
           intern-statements :statements} (intern/resolve-interned source-id ast)
          ;; A module interned again brings back its classes as first
          ;; written; the session's own, possibly since extended (see
          ;; fold-session-extensions), must win, as on the compiled backend
          ;; (nex.compiler.jvm.repl/augment-ast-with-modules).
          prev-class-names (set (map :name prev-classes))
          intern-classes (remove #(contains? prev-class-names (:name %)) intern-classes)
          prev-imports @(:imports ctx)
          augmented-ast (cond
                          (and (seq prev-classes) (seq prev-imports) (seq intern-classes))
                          (assoc ast
                                 :classes (concat prev-classes intern-classes (:classes ast))
                                 :imports (concat prev-imports (:imports ast)))

                          (and (seq prev-classes) (seq prev-imports))
                          (assoc ast
                                 :classes (concat prev-classes (:classes ast))
                                 :imports (concat prev-imports (:imports ast)))

                          (and (seq prev-classes) (seq intern-classes))
                          (assoc ast :classes (concat prev-classes intern-classes (:classes ast)))

                          (and (seq prev-imports) (seq intern-classes))
                          (assoc ast
                                 :classes (concat intern-classes (:classes ast))
                                 :imports (concat prev-imports (:imports ast)))

                          (seq intern-classes)
                          (assoc ast :classes (concat intern-classes (:classes ast)))

                          (seq prev-classes)
                          (assoc ast :classes (concat prev-classes (:classes ast)))

                          (seq prev-imports)
                          (assoc ast :imports (concat prev-imports (:imports ast)))

                          :else
                          ast)
          augmented-ast (if (or (seq prev-functions) (seq intern-functions))
                          (update augmented-ast :functions
                                  #(vec (concat prev-functions intern-functions %)))
                          augmented-ast)
          ;; Make every type alias declared so far in the session visible to
          ;; the checker, not just any declared in the current input.
          augmented-ast (assoc augmented-ast
                               :type-aliases (vec (vals @*repl-type-aliases*))
                               ;; What fold-session-extensions left, and the
                               ;; `extend` blocks of the modules this input
                               ;; interns; check-program applies them.
                               :extensions (vec (concat intern-extensions (:extensions ast)))
                               ;; The top-level statements of the modules
                               ;; this input interns that have not run in
                               ;; the session yet run ahead of it (see
                               ;; nex.compiler.jvm.repl/augment-ast-with-
                               ;; modules), defining their globals.
                               :statements (vec (concat (if-let [session @*compiled-repl-session*]
                                                          (compiled-repl/pending-intern-statements
                                                           session intern-statements)
                                                          intern-statements)
                                                        (:statements augmented-ast))))
          ;; Previously defined classes/functions are included above only so the
          ;; type checker can resolve references from the *current* input. Their
          ;; bodies must not be re-validated: redefining one class can legitimately
          ;; invalidate an older, unrelated definition (e.g. a subclass that calls a
          ;; method this redefinition removed), and that stale code should not block
          ;; the new input. Skip body-checking for previously defined names that are
          ;; not part of the current input.
          current-class-names (set (concat (map :name (filter map? (:classes ast)))
                                           (keep :class-name (filter map? (:functions ast)))))
          skip-class-body-names (->> (concat (map :name prev-classes)
                                             (keep :class-name prev-functions))
                                     (remove current-class-names)
                                     set)
          var-types @*repl-var-types*
          result (tc/type-check augmented-ast
                                {:var-types (merge var-types
                                                   (select-keys @*repl-declared-var-types*
                                                                (keys var-types)))
                                 :skip-class-body-names skip-class-body-names
                                 ;; An interpreted session keeps no function
                                 ;; nodes the checker could read them from.
                                 :builtin-extension-functions
                                 (session-builtin-extension-functions ctx)})]
      ;; For the interpreter: what each receiver is used as (nex.clashes). A
      ;; class defined later may inherit a name twice, so always.
      (update result :receiver-types #(clashes/receiver-table augmented-ast %)))))

(defn- repl-log-path
  []
  (io/file (System/getProperty "user.home") ".nex" "repl.log"))

(defn- print-compiled-fallback-warning!
  "Tell the user this input is running on the tree-walking interpreter
   instead of the compiled backend, and why — printed to *err* so it doesn't
   get mixed into the cell's own output. Reserved for class/function-
   declaring cells: unlike a routine narrow-subset decline, a definition
   falling back has lasting, session-wide consequences (see
   `log-compiled-fallback!`'s docstring), so it's worth interrupting the
   session for."
  [ast]
  (let [reason @(:last-decline-reason @*compiled-repl-session*)]
    (binding [*out* *err*]
      (println (str "Warning: falling back to the tree-walking interpreter for this input"
                    (when reason (str " (" reason ")"))
                    "."))
      (println (str "         Any class/function defined here runs on the interpreter for the"
                    " rest of this session — behavior can differ from the compiled backend"
                    " (see docs/md/BACKEND_ALIGNMENT.md) even though this definition itself"
                    " succeeded.")))))

(defn- log-compiled-fallback!
  "Record that this input fell back to the tree-walking interpreter, and why.
   A plain expression/statement declining used to print a \"Warning: ...\"
   straight into the session, but that reads as alarming even when the
   fallback is harmless (a narrow compiled-backend gap, not a bug in the
   user's program) — so the detail goes to ~/.nex/repl.log instead, there to
   inspect without interrupting the session. A class/function-declaring cell
   still also gets `print-compiled-fallback-warning!` on top of this, since
   that case has lasting consequences worth surfacing immediately. Logs the
   input itself, the decline reason (when one was recorded), and — for a
   class/function definition — the note that it now runs on the interpreter
   for the rest of this session."
  [ast input]
  (let [reason @(:last-decline-reason @*compiled-repl-session*)
        declaring? (ast-declares-class-or-function? ast)
        log-file (repl-log-path)]
    (io/make-parents log-file)
    (spit log-file
          (str "[" (java.time.LocalDateTime/now) "] fell back to the tree-walking interpreter\n"
               "  input: " (pr-str input) "\n"
               "  reason: " (or reason
                                "no specific construct-level reason recorded (static eligibility check declined this input)")
               "\n"
               (when declaring?
                 (str "  note: defines a class/function that now runs on the interpreter for the"
                      " rest of this session — behavior can differ from the compiled backend"
                      " (see docs/md/BACKEND_ALIGNMENT.md) even though this definition itself"
                      " succeeded.\n"))
               "\n")
          :append true)))

(defn- eval-registered-program!
  "Run a `:program` AST on the interpreter: register any imports/interns/
   classes/functions and run its top-level statements, print a rendered
   result when the cell didn't already print anything itself, sync back
   into the compiled session, and return the context to continue the REPL
   with. Shared by the plain `:program` path and the compiled path's
   fallback.

   `eval-node` on a whole `:program` AST registers imports/interns/classes/
   functions AND executes its top-level statements/calls in one pass (see
   `interpreter.clj`'s `:program` method) — so when `registered?` is true,
   the statements have already run once; replaying them here would run any
   side effects (e.g. `print`) a second time."
  [exec-ctx ast source-id]
  (let [classes (:classes ast)
        functions (:functions ast)
        ;; An implied intern (a library an http builtin needs, see
        ;; nex.walker/add-implied-interns) does not make a cell a definition.
        interns (remove :implied (:interns ast))
        imports (:imports ast)
        statements (:statements ast)
        calls (:calls ast)
        real-class-names (filter #(not= % "__ReplTemp__")
                                 (map :name (filter map? classes)))
        function-names (map :name (filter map? functions))
        registered? (boolean (or (seq imports) (seq interns) (seq real-class-names) (seq function-names)))]
    (when registered?
      (interp/eval-node exec-ctx ast)
      (when @*type-checking-enabled*
        (doseq [fn-def (filter map? functions)]
          (swap! *repl-var-types* assoc (:name fn-def) (:class-name fn-def)))))
    (let [top-nodes (if (seq statements) statements calls)
          result (when (and (not registered?) (seq top-nodes))
                   (last (map #(interp/eval-node exec-ctx %) top-nodes)))
          ;; Already written as the statements ran; `output` is read
          ;; only to tell whether the cell printed anything.
          output @(:output exec-ctx)]
      (when (and (some? result) (empty? output) (not registered?))
        (if-let [type-str (infer-result-type exec-ctx (last top-nodes))]
          (println (str type-str " " (format-value exec-ctx result)))
          (println (format-value exec-ctx result)))))
    (sync-interpreter-back-into-compiled-session! exec-ctx ast source-id)
    exec-ctx))

(defn- throw-type-errors-of-failed-definition!
  "For a class or function definition, `ast`, that the compiled backend
   could not compile, with type checking off: when the type checker finds
   errors in it, print them and throw, as with type checking on. The
   compiler's own message (\"Unable to infer expression type during
   lowering\" for an undefined name) says nothing of the program; the
   checker's names the mistake and where it is. A definition the checker
   accepts, or one it fails on, is left to the compiler's message."
  [exec-ctx ast source-id]
  (when (and (not @*type-checking-enabled*) (checkable-repl-input? ast))
    (when-let [result (try (check-repl-input exec-ctx ast source-id)
                           (catch Throwable _ nil))]
      (when-not (:success result)
        (doseq [line (tc/format-type-errors result)]
          (println line))
        (throw (ex-info "Type checking failed" {:errors (:errors result)}))))))

(defn- eval-compiled-candidate!
  "Try the experimental compiled path for a narrow expression-shaped
   `:program` input. On success, print its output/result and return.
   Otherwise fall back to the tree-walking interpreter via
   `eval-registered-program!`, logging why to ~/.nex/repl.log."
  [exec-ctx ast source-id input]
  (if-let [{:keys [session result output]}
           (let [declaring? (ast-declares-class-or-function? ast)]
             (try
               (compiled-repl/compile-and-eval! @*compiled-repl-session*
                                                ast
                                                source-id)
               (catch clojure.lang.ExceptionInfo e
                 (if (fallback-eligible-compiled-error? e declaring?)
                   nil
                   (do (when declaring?
                         (throw-type-errors-of-failed-definition! exec-ctx ast source-id))
                       (throw e))))))]
    (do
      (reset! *compiled-repl-session* session)
      (let [{:keys [var-types]} (compiled-repl/sync-session->interpreter! session exec-ctx)]
        (reset! *repl-var-types* var-types))
      (when (seq output)
        (doseq [line output]
          (println line)))
      (when (some? result)
        (if-let [type-str (and (empty? output)
                               (infer-result-type exec-ctx (first (:statements ast))))]
          (println (str type-str " " (format-value exec-ctx result)))
          (println (format-value exec-ctx result))))
      exec-ctx)
    (let [declaring? (ast-declares-class-or-function? ast)]
      (try
        (let [result (eval-registered-program! exec-ctx ast source-id)]
          (log-compiled-fallback! ast input)
          (when declaring?
            (print-compiled-fallback-warning! ast))
          result)
        (catch Throwable e
          ;; A cell that just throws (e.g. an undefined variable) never
          ;; ran on a different backend with different semantics -- it's
          ;; the program's own error, on any backend, so logging/warning a
          ;; "fell back" note ahead of it is misleading noise, not a real
          ;; divergence. A class/function definition is the one exception:
          ;; it can partially register on the interpreter before throwing,
          ;; which still taints later cells for the rest of the session, so
          ;; that note is worth keeping even when this cell itself errored.
          (when declaring?
            (log-compiled-fallback! ast input)
            (print-compiled-fallback-warning! ast))
          (throw e))))))

(defn- eval-wrapped-input!
  "Run the synthetic wrapper method `parse-repl-input` built around `input`
   (a class/statement it had to wrap to parse), directly in `exec-ctx` so
   global vars are preserved. A wrapped *expression* is a synthetic
   `print(expr)` this REPL built to render a value, so its line is
   displayed below rather than echoed as it runs; a wrapped *statement* is
   the user's own code and streams normally."
  [exec-ctx ast source-id is-expression?]
  (let [class-def (first (:classes ast))
        method-def (-> class-def :body first :members first)
        result (binding [interp/*echo-output* (not is-expression?)]
                 (last (map #(interp/eval-node exec-ctx %) (:body method-def))))
        output @(:output exec-ctx)]
    ;; Persist variable types from let statements (for future type checking)
    (when @*type-checking-enabled*
      (doseq [stmt (:body method-def)]
        (when (and (map? stmt) (= (:type stmt) :let))
          (let [remembered-type (or (:var-type stmt)
                                    ;; Checked before infer-expression-type,
                                    ;; not after — see nex.lower/box-let-type
                                    ;; and nex.compiler.jvm.repl/sync-var-
                                    ;; types-from-ast! for the identical fix
                                    ;; and why: infer-expression-type type-
                                    ;; checks the WHOLE body in an isolated,
                                    ;; standalone env, and throws (silently
                                    ;; swallowed, returning nil here) the
                                    ;; moment that body references a sibling
                                    ;; closure elaborated alongside it — a
                                    ;; self- or mutually-recursive closure-
                                    ;; let. Without this, such a closure's
                                    ;; type was never remembered here at
                                    ;; all, so it was simply unresolvable —
                                    ;; not merely erased to Any — from any
                                    ;; later, separate REPL cell.
                                    (lower/anonymous-function-signature-type (:value stmt))
                                    (tc/infer-expression-type
                                     (:value stmt)
                                     {:classes (vals @(:classes exec-ctx))
                                      :imports @(:imports exec-ctx)
                                      :var-types @*repl-var-types*}))]
            (when remembered-type
              (swap! *repl-var-types* assoc (:name stmt) remembered-type))))))
    ;; Infer type of the result expression when typechecking is on
    (let [type-str (when is-expression?
                     (infer-result-type exec-ctx (-> method-def :body first :args first)))]
      ;; The rendered value of a wrapped expression, which was withheld
      ;; from the stream above. A wrapped statement's own output has
      ;; already been written, so there is nothing to show for it.
      (when (and is-expression? (seq output))
        (if type-str
          (println (str type-str " " (first output)))
          (doseq [line output]
            (println line))))
      ;; Show result if it's not nil and not from a print
      ;; Always show false/0 results too.
      (when (and (some? result) (empty? output))
        (if type-str
          (println (str type-str " " (format-value exec-ctx result)))
          (println (format-value exec-ctx result)))))
    (sync-interpreter-back-into-compiled-session!
     exec-ctx
     {:type :program
      :imports []
      :interns []
      :classes []
      :functions []
      :statements (:body method-def)
      :calls []}
     source-id)
    exec-ctx))

(defn- eval-single-node!
  "Run a plain single expression/statement AST — not a `:program`, and not
   wrapped."
  [exec-ctx ast source-id]
  (let [result (interp/eval-node exec-ctx ast)
        ;; Already written as the expression ran; `output` is read only
        ;; to tell whether it printed anything.
        output @(:output exec-ctx)]
    ;; Show result if it's not nil and not from a print
    ;; Always show false/0 results too.
    (when (and (some? result) (empty? output))
      (if-let [type-str (infer-result-type exec-ctx ast)]
        (println (str type-str " " (format-value exec-ctx result)))
        (println (format-value exec-ctx result))))
    (sync-interpreter-back-into-compiled-session!
     exec-ctx
     {:type :program
      :imports []
      :interns []
      :classes []
      :functions []
      :statements [ast]
      :calls []}
     source-id)
    exec-ctx))

(defn- unwrap-and-flush-error!
  "Common preamble for the exception catches below: unwrap to the
   user-visible cause and flush any output the compiled path had buffered,
   so it isn't lost ahead of the error message."
  [e]
  (let [e (unwrap-user-visible-exception e)]
    (flush-compiled-output-on-error!)
    e))

(defn- define-element-refinement-checkers!
  "Define in the session, ahead of the cell, the functions checking a
   refinement used as a type argument (nex.walker/add-element-refinement-
   checkers) that the cell's AST carries, and return the AST without them.
   Run as part of the cell they would make it a declaring cell, which echoes
   no value: `let qs: Array[Quantity] := [1]` would print nothing. Should the
   compiled session decline them, they stay in the cell."
  [exec-ctx ast source-id]
  (let [checker? (comp refs/element-refinement-checker? :name)
        fns (vec (filter checker? (:functions ast)))]
    (if (empty? fns)
      ast
      (let [class-names (set (map :class-name fns))
            program (expand-type-aliases-in-ast
                     {:type :program :imports [] :interns [] :type-aliases []
                      :extensions [] :statements [] :calls []
                      :functions fns
                      :classes (mapv :class-def fns)})]
        (if-let [{:keys [session]} (compiled-repl/compile-and-eval!
                                    @*compiled-repl-session* program source-id)]
          (do (reset! *compiled-repl-session* session)
              (let [{:keys [var-types]} (compiled-repl/sync-session->interpreter! session exec-ctx)]
                (reset! *repl-var-types* var-types))
              (-> ast
                  (update :functions #(vec (remove checker? %)))
                  (update :classes #(vec (remove (comp class-names :name) %)))))
          ast)))))

(defn- remember-declared-var-types!
  "Record the type each top-level `let` in this cell's AST declared (see
   *repl-declared-var-types*); a `let` with no type forgets the name's."
  [ast]
  (let [stmts (concat (:statements ast)
                      ;; A wrapped cell's statements sit in its temp method.
                      (for [c (:classes ast)
                            :when (= "__ReplTemp__" (:name c))
                            section (:body c)
                            m (:members section)
                            stmt (:body m)]
                        stmt))]
    (doseq [stmt stmts
            :when (and (map? stmt) (= :let (:type stmt)))]
      (if (:var-type stmt)
        (swap! *repl-declared-var-types* assoc (:name stmt) (:var-type stmt))
        (swap! *repl-declared-var-types* dissoc (:name stmt))))))

(defn eval-code
  ([ctx input]
   (eval-code ctx input "<repl>"))
  ([ctx input source-id]
   (bi/variant-reset!)
   (let [exec-ctx* (atom ctx)]
     (try
       ;; Clear output from previous evaluation -- the compiled session's
       ;; buffer too: it is otherwise cleared only just before a compiled
       ;; input runs, so an input failing earlier (an undefined name, while
       ;; compiling) had the previous input's output flushed again ahead of
       ;; its error (flush-compiled-output-on-error!).
       (reset! (:output ctx) [])
       (some-> @*compiled-repl-session* :state compiled-runtime/clear-output!)
       (dbg/reset-run-state!)
       (let [exec-ctx (build-exec-ctx ctx source-id)]
         (reset! exec-ctx* exec-ctx)
         ;; Determine if we need to wrap the input, then evaluate the result.
         (let [[ast was-wrapped? is-expression?] (parse-repl-input input)
               ;; Inject refinement checks for types declared on earlier lines, so a
               ;; `let x: R := v` is checked even when `declare type R ... where` ran
               ;; in a previous cell. *repl-type-aliases* here holds only prior cells'
               ;; aliases; the current cell's are recorded further below.
               ast (inject-session-refinements ast @*repl-type-aliases*)]
           (sync-and-remember-type-aliases! exec-ctx source-id ast)
           (let [ast (define-element-refinement-checkers! exec-ctx ast source-id)
                 ast (fold-session-extensions exec-ctx source-id ast)
                 _ (reject-top-level-ghost! ast)
                 checked (type-check-repl-input! ctx ast source-id)
                 ast (-> ast
                         ;; Calls of a built-in type's extension features
                         ;; become calls of the functions implementing them.
                         ;; Values stored into a refinement-typed element
                         ;; slot go through its check.
                         (extend/rewrite-checked-sites (:extension-calls checked)
                                                       (:refinement-sites checked))
                         (tc/apply-inferred-lambda-types (:lambda-types checked))
                         (clashes/annotate (:receiver-types checked) nil))
                 exec-ctx (assoc exec-ctx :receiver-types (:receiver-types checked))]
           (let [r (cond
             ;; Experimental compiled path for narrow expression-shaped program inputs.
             (and (= (:type ast) :program)
                  (not was-wrapped?)
                  (not (dbg/enabled?))
                  (= :compiled @*repl-backend*)
                  (not (ast-empty? ast))
                  (not (ast-needs-interpreter-fallback? exec-ctx ast)))
             (eval-compiled-candidate! exec-ctx ast source-id input)

             ;; If we wrapped the code, execute the temp method in GLOBAL context
             was-wrapped?
             (eval-wrapped-input! exec-ctx ast source-id is-expression?)

             ;; If it's a program, handle it based on content
             (= (:type ast) :program)
             (eval-registered-program! exec-ctx ast source-id)

             ;; Single expression or statement
             :else
             (eval-single-node! exec-ctx ast source-id))]
             ;; Only once the cell has run: a failed `let` binds nothing.
             (remember-declared-var-types! ast)
             r))))

       (catch ParseError e
         (println "Syntax error:")
         ;; When input was pre-wrapped as a statement, errors reference the wrapper
         ;; code (offset by 3 lines). Adjust accordingly.
         (let [pre-wrapped? (looks-like-statement? input)
               line-offset (if pre-wrapped? 3 0)]
           (p/format-parse-errors e input line-offset))
         ctx)

       (catch clojure.lang.ExceptionInfo e
         (let [e (unwrap-and-flush-error! e)
               data (ex-data e)]
           ;; A syntax error in a file THIS input interns, not the input
           ;; itself (nex.intern/parse-interned-file) — arrives wrapped
           ;; this way, not as a bare ParseError, precisely so it does NOT
           ;; match the `catch ParseError` clause above: rendering it against
           ;; `input`'s own text (which the wrapped ParseError's line/column
           ;; have nothing to do with) is what this branch exists to avoid.
           (if (:nex/intern-parse-error data)
             (let [{:keys [file-path source parse-error]} data]
               (println (str "Syntax error in " file-path ":"))
               (p/format-parse-errors parse-error source 0))
             (do
               (println "Error:" (interp/nex-error-message e))
               (when (contains? data :line)
                 (println "  at line" (:line data)))
               (dbg/maybe-break-on-error! @exec-ctx* e {:read-line-fn read-line-safe
                                                        :wrap-expression-fn wrap-expression})))
           ctx))

       (catch Exception e
         (let [e (unwrap-and-flush-error! e)]
           (dbg/maybe-break-on-error! @exec-ctx* e {:read-line-fn read-line-safe
                                                    :wrap-expression-fn wrap-expression})
           (println "Error:" (interp/nex-error-message e))
           ctx))

       ;; Final safety net: the REPL must survive any evaluation failure, including
       ;; JVM `Error`s that are not `Exception`s — e.g. a `ClassFormatError` from
       ;; bytecode generation, a `StackOverflowError` from runaway recursion, or an
       ;; `AssertionError`. Report it and keep the session alive rather than letting
       ;; it unwind and kill the loop. (Read-side control flow — EOF / Ctrl-C — is
       ;; handled separately in `read-input`, so it is unaffected.)
       (catch Throwable e
         (let [e (unwrap-and-flush-error! e)]
           (println "Internal error:" (interp/nex-error-message e))
           ctx))))))

;;
;; Main REPL Loop
;;

(defn show-banner []
  (println (str "Nex " cli/version " — write code that keeps its promises"))
  (println "Type :help for help, :quit to exit")
  (println))

(defn repl-loop
  "Main REPL loop"
  []
  (let [ctx (session-context)]
    (reset! *completer-ctx* ctx)
    (loop [ctx ctx]
      (if-let [input (read-input)]
        ;; Got input (could be empty line, command, or code)
        (let [trimmed (str/trim input)]
          (if (str/blank? trimmed)
            ;; Empty line - just continue the loop
            (recur ctx)
            ;; Non-empty input - process it. `eval-code` guards its own
            ;; evaluation, but wrap the whole step in a final Throwable net so a
            ;; failure in a command handler (`handle-command`) or anywhere else
            ;; cannot unwind and kill the session; on error, keep the prior ctx.
            (let [new-ctx (try
                            (if (str/starts-with? trimmed ":")
                              (handle-command ctx trimmed)
                              (eval-code ctx trimmed))
                            (catch Throwable e
                              (println "Internal error:"
                                       (interp/nex-error-message
                                        (unwrap-user-visible-exception e)))
                              ctx))]
              (if (= new-ctx :quit)
                ;; Exit requested via :quit command
                nil
                ;; Continue with new context
                (do (reset! *completer-ctx* new-ctx)
                    (recur new-ctx))))))
        ;; Got nil (EOF/Ctrl+D) - exit gracefully
        nil))))

(defn start-repl
  "Start the Nex REPL"
  []
  (show-banner)
  (binding [*line-reader* (create-line-reader)]
    (repl-loop)
    (println "\nGoodbye!")))

(defn -main
  "Entry point for standalone REPL"
  [& args]
  (start-repl)
  (System/exit 0))
