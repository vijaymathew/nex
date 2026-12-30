(ns nex.eval
  "Evaluate Nex code snippets from the command line"
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [nex.clashes :as clashes]
            [nex.contracts :as contracts]
            [nex.parser :as parser]
            [nex.predeclared :as predeclared]
            [nex.extend :as extend]
            [nex.intern :as intern]
            [nex.typechecker :as tc]
            [nex.types.runtime :as rt]
            [nex.types.builtins :as bi]
            [nex.types.concurrency :as conc]
            [nex.compiler.jvm.emit :as jvm-emit]
            [nex.compiler.jvm.file :as jvm-file]
            [nex.compiler.jvm.classloader :as loader]
            [nex.walker :as walker])
  (:import [clj_antlr ParseError]))

(defn- type-check-ast!
  [source-id ast {:keys [max-errors skip-contracts? call-sites?]}]
  ;; The compiler's merge (which also re-runs the cross-file refinement
  ;; passes), so that what is checked here is exactly what is compiled.
  (let [module-ast (jvm-file/augment-ast-with-interns source-id ast)
        result (tc/type-check module-ast (cond-> {:strict-undefined-targets? true
                                                  :reject-discarded-top-level? true
                                                  :skip-contracts? skip-contracts?
                                                  :call-sites? call-sites?}
                                           max-errors (assoc :max-errors max-errors)))]
    (doseq [w (:warnings result)]
      (binding [*out* *err*]
        (println (str "Warning: " w))))
    (when-not (:success result)
      (let [lines (tc/format-type-errors result)]
        (throw (ex-info (str "Type checking failed"
                             (when (seq lines)
                               (str "\n" (str/join "\n" lines))))
                        {:errors lines}))))
    ;; The checked program, with the interns merged in and every `fn` literal
    ;; given the types its context supplied (tc/apply-inferred-lambda-types).
    {:module-ast (-> module-ast
                     ;; Calls of a built-in type's extension features become
                     ;; calls of the functions that implement them
                     ;; (docs/proposals/open-features.md); values stored
                     ;; into a refinement-typed element slot go through
                     ;; its check.
                     (extend/rewrite-checked-sites (:extension-calls result)
                                                   (:refinement-sites result))
                     (tc/apply-inferred-lambda-types (:lambda-types result))
                     ;; each recursive routine with a variant, its cycle
                     (tc/apply-recursion-cycles (:cycles result)))
     :lambda-types (:lambda-types result)
     :cycles (:cycles result)
     ;; what each receiver is used as, for the interpreter, when a class
     ;; may inherit a name twice (nex.clashes)
     :receiver-types (when (some #(next (:parents %)) (:classes module-ast))
                       (clashes/receiver-table module-ast (:receiver-types result)))
     :refinement-sites (:refinement-sites result)
     :call-sites (:call-sites result)
     :routines (:routines result)
     :purity (:purity result)
     :effects (:effects result)}))

(defn- run-interpreted
  [source-id ast program-args skip-contracts?]
  ;; Process.command_line() is process-wide state (see nex.types.runtime),
  ;; not threaded through ctx — set once, here, before the program runs.
  (rt/set-program-args! program-args)
  ;; Resolved lazily: the tree-walker is loaded only when a run actually
  ;; needs it (--interpret, or the LinkageError fallback in run-ast), never
  ;; just because nex.eval was.
  (let [make-context (requiring-resolve 'nex.interpreter/make-context)
        eval-node (requiring-resolve 'nex.interpreter/eval-node)
        ctx (assoc (make-context)
                   :debug-source source-id
                   :receiver-types (:receiver-types ast)
                   :skip-contracts? skip-contracts?)]
    ;; The program writes its own output as it runs, interleaved with `Console`
    ;; in the order the program produced it; nothing is echoed afterwards.
    (eval-node ctx ast)
    @(:output ctx)))

(defn- warn-fallback!
  [reason]
  (binding [*out* *err*]
    (println (str "Warning: falling back to the tree-walking interpreter: " reason))))

(def ^:private diagnostic-detail-keys
  "ex-data keys worth naming in a compile diagnostic, in the order shown. The
   message alone says a construct is unsupported without saying *which* — these
   turn \"Unsupported user-defined target access\" into the actionable
   \"to_string on Money\"."
  [:node-type :method :target-type :class-name :constructor :field :name])

(defn- diagnostic-details
  [e]
  (let [data (ex-data e)]
    (->> diagnostic-detail-keys
         (keep (fn [k]
                 (when-let [v (get data k)]
                   (str (name k) " " (pr-str v)))))
         (str/join ", ")
         not-empty)))

(defn- diagnostic-location
  "\"at line N, column M\" for the failing node, or nil. `compile-ast` has
   already resolved this into :errors by walking the ex-data for debug info."
  [e]
  (some-> (first (:errors (ex-data e)))
          (str/replace #"^At " "at ")))

(defn- compile-error-message
  "Report a compile failure as what it actually is.

   A marked gap (`:nex/unsupported`) is a valid program the backend cannot yet
   handle: --interpret is a real workaround. A walker rejection (`:error` —
   nex.walker's own convention, e.g. a removed literal field pattern) is a
   deliberate diagnosis of the program itself, already phrased for the user;
   report it verbatim, the same way it reads when it fires at parse time
   rather than here (a walker pass re-run by
   nex.compiler.jvm.file/augment-ast-with-interns after intern merging).
   Anything else reaching here is a genuine compiler
   defect — the typechecker already accepted this program — so asking the
   user to work around it silently would be wrong; it should be reported.
   All three name the construct and the line where they can."
  [e]
  (let [detail (str/join " " (remove nil? [(ex-message e)
                                           (some->> (diagnostic-details e)
                                                    (format "(%s)"))
                                           (diagnostic-location e)]))]
    (cond
      (:nex/unsupported (ex-data e))
      (str "this program uses a construct the compiled backend does not support"
           " yet: " detail
           "\n  Run it with --interpret to use the tree-walking interpreter.")

      (:error (ex-data e))
      (ex-message e)

      ;; Not marked :nex/unsupported or :error, so by convention (see
      ;; nex.lower/unsupported's docstring) this is a compiler defect — the
      ;; typechecker already accepted this program, so reaching here means
      ;; some earlier pass admitted something it should have rejected.
      ;; That's frequently a real gap in type-checking itself (as it was
      ;; here: a loop's `until` clause went entirely unchecked, letting an
      ;; undefined variable straight through to lowering) rather than a
      ;; backend limitation — so this deliberately stays terse and doesn't
      ;; presume to tell the user whose fault it is, direct them to
      ;; --interpret (which hits the identical gap, just later and less
      ;; clearly), or ask them to file a report themselves.
      :else
      (str "internal error in the compiled backend: " detail))))

(defn- try-compile
  "Compile the whole program with the JVM backend. Returns {:compiled result} or,
   when the program is outside the compilable subset, {:compile-error e}. Type
   errors are caught earlier by `type-check-ast!`, so a failure here means an
   unsupported construct (or a compiler defect) — `compile-error-message` tells
   the two apart."
  [source-id ast module-ast skip-contracts?]
  ;; MODULE-AST, when given, is AST with its interns already merged (by
  ;; type-check-ast!), so the compiler must not merge them again.
  (try
    {:compiled (jvm-file/compile-ast source-id (or module-ast ast)
                                     {:skip-type-check true
                                      :interns-merged? (some? module-ast)
                                      :skip-contracts? skip-contracts?})}
    (catch Throwable e {:compile-error e})))

(defn- run-compiled
  "Define the generated classes in a fresh loader and invoke the program's `Main`,
   running with the JVM backend's reference semantics (the same engine the REPL
   uses). Stdout is captured only so the program's partial output survives an
   exception; it is always printed — a runtime exception is the program's
   outcome (spec §7.3), not a reason to re-execute under the interpreter.

   Returns nil on success. A LinkageError (VerifyError and kin) is a backend
   defect surfacing after compile time, not the program's behaviour, so it is
   returned as {:backend-defect e} for the caller to fall back on; any other
   throwable is rethrown (unwrapped from the reflective call) after the partial
   output is flushed."
  [{:keys [main-class classes]} program-args]
  (let [ldr (loader/make-loader)]
    ;; Not the dispatch interfaces, which are for a jar: the loader makes
    ;; each when first needed (loader/make-loader).
    (doseq [[binary-name ^bytes bytecode] classes
            :when (not (str/starts-with? binary-name "nex.dispatch."))]
      (loader/define-class! ldr binary-name bytecode))
    (let [cls (loader/resolve-class ldr main-class)
          m (.getMethod cls "main" (into-array Class [(Class/forName "[Ljava.lang.String;")]))
          buf (java.io.ByteArrayOutputStream.)
          real-out System/out
          flush-buf! (fn [] (print (.toString buf "UTF-8")) (flush))]
      (try
        (System/setOut (java.io.PrintStream. buf true "UTF-8"))
        ;; The class's own `main` (emit-launcher-main!) records these as
        ;; Process.command_line() before running the program — this is not
        ;; just plumbing for this in-process call; it is what makes a jar
        ;; built from `classes` behave identically whether run through
        ;; nex.eval or directly (`java -jar foo.jar arg1 arg2`).
        ;; Hosted: the launcher must not report task failures or exit this
        ;; JVM; run-file reports them for `nex file.nex`.
        (binding [conc/*hosted-launch* true
                  conc/*hosted-loader* ldr]
          (.invoke m nil (object-array [(into-array String program-args)])))
        (System/setOut real-out)
        (flush-buf!)
        nil
        (catch Throwable t
          (System/setOut real-out)
          (let [cause (loop [e t]
                        (if (and (or (instance? java.lang.reflect.InvocationTargetException e)
                                     (instance? ExceptionInInitializerError e))
                                 (.getCause e))
                          (recur (.getCause e))
                          e))]
            (if (instance? LinkageError cause)
              ;; Classes link lazily, so in principle this can fire mid-run;
              ;; in practice the program's classes are resolved before user
              ;; statements execute, so no output has been produced yet.
              {:backend-defect cause}
              (do
                (flush-buf!)
                (throw (if (instance? Exception cause)
                         cause
                         (ex-info (str cause) {:cause cause})))))))
        (finally
          (System/setOut real-out))))))

(defn- run-ast
  "Run a whole program on the compiled JVM backend (reference semantics,
   matching the REPL). The tree-walking interpreter runs only on explicit
   request (:interpret? — the CLI's --interpret flag); a program outside the
   compiled subset is otherwise an error naming the unsupported construct. A
   runtime failure of the compiled program is the program's outcome and is
   never re-executed. The one automatic fallback left is a LinkageError — a
   backend defect, not the program's behaviour — which runs interpreted with a
   warning rather than failing a valid program."
  ([source-id ast opts] (run-ast source-id ast nil opts))
  ([source-id ast module-ast {:keys [interpret? program-args skip-contracts?]}]
  (bi/variant-reset!)
  (let [program-args (or program-args [])
        ;; what is there only for contracts is not run without them
        ast (cond-> ast skip-contracts? contracts/without-contract-only)
        module-ast (cond-> module-ast (and module-ast skip-contracts?) contracts/without-contract-only)]
    (if interpret?
      (run-interpreted source-id ast program-args skip-contracts?)
      (let [{:keys [compiled compile-error]} (try-compile source-id ast module-ast skip-contracts?)]
        (if compile-error
          (throw (ex-info (compile-error-message compile-error)
                          {:type :not-compilable}
                          compile-error))
          (if-let [{:keys [backend-defect]} (run-compiled compiled program-args)]
            (do (warn-fallback! (str "compiled program failed to link ("
                                     (or (ex-message backend-defect) (str backend-defect))
                                     ")"))
                (run-interpreted source-id ast program-args skip-contracts?))
            nil)))))))

(defn- with-interned-refinements
  "AST with the walker's refinement passes run again, seeing the aliases of
   MODULE-AST, the intern-merged program: as nex.compiler.jvm.file/augment-
   ast-with-interns does for the compiled backend. The interpreter runs the
   file's own AST, whose parse saw only its own aliases, so a refinement
   declared in an interned file went unchecked there (`let q: Quantity :=
   -1`), and a `convert` to one tested against a class of its name, never
   matching."
  [ast module-ast]
  (let [own (:type-aliases ast)
        merged (:type-aliases module-ast)]
    (if (= (count own) (count merged))
      ast
      (-> ast
          (assoc :type-aliases merged)
          walker/resolve-convert-aliases
          walker/inject-refinement-checks
          (assoc :type-aliases own)))))

(defn- with-generated-checks
  "AST with the functions the walker generated to check a refinement
   (`__refine_...`) that MODULE-AST, the intern-merged program, has and AST
   lacks: those for a refinement declared in an interned file are made only
   once the files are merged, yet the interpreter runs AST, whose call sites
   the type checker's rewrite routes through them."
  [ast module-ast]
  (let [have (set (map :name (:functions ast)))
        missing (filter #(and (str/starts-with? (str (:name %)) "__refine")
                              (not (have (:name %))))
                        (:functions module-ast))]
    (if (empty? missing)
      ast
      (-> ast
          (update :functions #(vec (concat % missing)))
          (update :classes #(vec (concat % (keep :class-def missing))))))))

(defn prepare-file
  "Parse and type-check a Nex file, as eval-file does before running it:
   {:source-id its canonical path, :ast the program as the interpreter runs
   it, :module-ast the program with its interned files merged in, as the type
   checker saw it and the compiler compiles it}. Throws on a parse or type
   error. {:max-errors n} caps how many type errors are reported;
   {:skip-contracts? bool} says it will run with contract checks off, so a
   call that breaks a precondition is not a type error;
   {:extra-source text} adds TEXT, Nex declarations, after the file's own
   (nex.check.compiled's wrapper functions); {:ast ast} is a parsed AST to
   use in place of the file's text (nex.weak-contracts changes one);
   {:call-sites? true} also gives
   :call-sites, the calls `nex verify` checks, :purity, what it needs to
   know which functions are pure, and :effects, what it needs to know where
   something may change (nex.typechecker/type-check)."
  [file-path opts]
  (let [source-id (.getCanonicalPath (io/file file-path))
        parsed (or (:ast opts)
                   (parser/ast (cond-> (slurp source-id)
                                 (:extra-source opts) (str "\n" (:extra-source opts)))))
        ;; `console` and `program` (see nex.predeclared), declared before
        ;; the program's first statement.
        ast (predeclared/add parsed)
        {:keys [module-ast lambda-types refinement-sites call-sites routines purity effects cycles receiver-types]} (type-check-ast! source-id ast opts)]
    ;; The interpreter loads interned files itself, so it gets the program's
    ;; own AST (with its lambdas' inferred types and refinement-site checks,
    ;; the latter found by value in the merged program the checker saw),
    ;; not the merged one.
    {:source-id source-id
     :ast (-> ast
              (with-interned-refinements module-ast)
              (with-generated-checks module-ast)
              (extend/rewrite-checked-sites nil refinement-sites)
              (tc/apply-inferred-lambda-types lambda-types)
              (tc/apply-recursion-cycles cycles)
              (clashes/annotate receiver-types nil)
              ;; for the files the interpreter interns itself
              (cond-> receiver-types (assoc :receiver-types receiver-types)))
     :module-ast module-ast
     :call-sites call-sites
     ;; each with a variant, with the cycle of calls it is in
     :routines (when routines
                 (mapv (fn [r]
                         (if-let [c (get cycles (if (= :function (:kind r))
                                                  [:function (:name r)]
                                                  [(:kind r) (:class r) (:name r)]))]
                           (assoc r :cycle c)
                           r))
                       routines))
     :purity purity
     :effects effects
     :cycles cycles}))

(defn eval-file
  "Parse and evaluate a Nex file. opts: {:interpret? bool} to force the
   tree-walking interpreter instead of the compiled JVM backend; {:skip-contracts?
   bool} to lower require/ensure/invariant checks to no-ops (bare `assert`
   always runs regardless); {:program-args [...]} the program's own argv,
   returned by Process.command_line() — everything after the file name on the
   command line, not to be confused with the `nex` launcher's own flags like
   --interpret. {:max-errors n} caps how many type errors are reported
   (nex.typechecker/default-max-errors otherwise)."
  ([file-path] (eval-file file-path {}))
  ([file-path opts]
   (let [{:keys [source-id ast module-ast]} (prepare-file file-path opts)]
     (run-ast source-id ast module-ast opts))))

;;
;; Where a runtime error happened
;;
;; Compiled Nex classes carry their .nex file as SourceFile and a line number
;; for each statement (nex.compiler.jvm.emit/emit-line-number!), so the JVM
;; stack trace of a runtime error already says where in the Nex program it
;; happened, and through which calls. Contract-checking code has no line of
;; its own (-1): a precondition fails in the routine it guards, but the call
;; that broke it is in the caller's frame, one up.

(defn- frame-routine
  "The Nex routine a compiled method belongs to, as the reader wrote it, or
   nil for top-level code and anything unrecognised."
  [class-name method]
  (let [;; A companion class holds routines of its class written in another
        ;; file (nex.compiler.jvm.emit/split-foreign-methods); they are still
        ;; that class's routines.
        cls (str/replace (last (str/split class-name #"\.")) jvm-emit/companion-suffix-pattern "")]
    (cond
      (str/starts-with? cls "AnonymousFunction") "an anonymous function"
      (str/starts-with? cls "AnonymousSpawn") "a spawn body"
      :else
      (when-let [[_ kind name] (re-matches #"__(i?method|ctor)_(.+)\$arity\d+(?:\$t)?" method)]
        (cond
          (str/starts-with? name "$invariant") {:invariant-of cls}
          (and (= cls "Program") (not= kind "ctor")) (or (extend/extension-function-feature name) name)
          :else (str cls "." name))))))

(defn- typed-wrapper-frame?
  "Whether OUTER is the boxing wrapper of a routine's typed method, called
   just inside it as INNER (see nex.compiler.jvm.emit/
   emit-typed-routine-methods!): one call of the routine, not two."
  [^StackTraceElement inner ^StackTraceElement outer]
  (and inner
       (= (.getClassName inner) (.getClassName outer))
       (= (.getMethodName inner) (str (.getMethodName outer) "$t"))
       (not (pos? (.getLineNumber outer)))))

(defn- generated-check-frame?
  "Whether FRAME is in a function the walker generated to check a
   refinement (`__refine_check_...` for a value entering a collection, a
   generic class's `T` or a whole collection; `__refine_...` for a
   `convert`). The reader never wrote it: the error belongs to the line
   that handed it the value, the next frame out, so it is left out."
  [{:keys [routine]}]
  (and (string? routine) (str/starts-with? routine "__refine_")))

(defn- nex-frames
  "The frames of compiled Nex code in T's stack trace, innermost first:
   [{:file :line :routine}], :line nil for contract-checking code. MAIN-NAME
   is the main file's name, which a `#!` script may give without `.nex`."
  [^Throwable t main-name]
  (let [trace (vec (.getStackTrace t))]
    (for [[i ^StackTraceElement fr] (map-indexed vector trace)
          :let [file (.getFileName fr)
                method (.getMethodName fr)]
          :when (and file (or (str/ends-with? file ".nex") (= file main-name))
                     (not= method "main")
                     (not (typed-wrapper-frame? (when (pos? i) (nth trace (dec i))) fr)))]
      {:file file
       :line (when (pos? (.getLineNumber fr)) (.getLineNumber fr))
       :routine (frame-routine (.getClassName fr) method)})))

(defn- user-frames
  "nex-frames without those of generated refinement checks."
  [^Throwable t main-name]
  (remove generated-check-frame? (nex-frames t main-name)))

(defn- drop-forwarder-frames
  "FRAMES (innermost first) without the frames of the methods that forward a
   routine to its body in a companion class (see frame-routine): a frame with
   no line, of the same routine as the frame just inside it."
  [frames]
  (when (seq frames)
   (cons (first frames)
        (keep (fn [[inner outer]]
                (when-not (and (nil? (:line outer))
                               (some? (:routine outer))
                               (= (:routine outer) (:routine inner)))
                  outer))
              (partition 2 1 frames)))))

(defn- collapse-repeats
  "Runs of identical frames — a recursion — as one frame with a :times count."
  [frames]
  (->> (partition-by identity frames)
       (map #(assoc (first %) :times (count %)))))

(def ^:private max-trace-lines 6)

(defn- contract-sentence
  "For a contract violation, a sentence saying whose obligation was broken:
   a precondition is the caller's, a postcondition or invariant the routine's.
   Returns [sentence frames-left-to-show], or nil when FRAMES do not have the
   shape it needs. FRAMES are innermost first."
  [contract label frames place in & [on-entry?]]
  (let [[routine-frame & more] frames
        routine (:routine routine-frame)
        invariant-of (when (map? routine) (:invariant-of routine))
        ;; an invariant is checked in its own frame, inside the routine's
        [routine-frame more] (if invariant-of [(first more) (rest more)] [routine-frame more])
        routine (:routine routine-frame)
        [caller & outer] (drop-while (complement :line) more)]
    (when (and (string? routine) caller)
      (case contract
        "Precondition"
        (when (nil? (:line routine-frame))
          [(str "The call at " (place caller) (in caller) " does not meet the precondition `"
                label "` of " routine ".")
           outer])

        "Postcondition"
        [(str routine ", called at " (place caller) (in caller)
              ", does not deliver its postcondition `" label "`.")
         outer]

        "Class invariant"
        (if on-entry?
          ;; Not this routine's fault: the object was already inconsistent
          ;; when the call reached it.
          [(str routine ", called at " (place caller) (in caller) ", finds the invariant `"
                label "`" (when invariant-of (str " of " invariant-of))
                " already broken on entry: the object was changed since its last check,"
                " by a call back into it mid-update or through a shared reference.")
           outer]
          [(str routine ", called at " (place caller) (in caller) ", leaves the invariant `"
                label "`" (when invariant-of (str " of " invariant-of)) " broken.")
           outer])

        nil))))

(defn- runtime-error-trace
  "Lines saying where in the Nex source runtime error E happened, and through
   which calls; empty when it did not come from compiled Nex code (a type
   error, say). A broken contract says whose obligation it was."
  [e main-file]
  (let [;; run-compiled stores a non-Exception throwable under :cause; other
        ;; code (nex.walker/walk-node) uses the key for a message string.
        cause (:cause (ex-data e))
        t ^Throwable (if (instance? Throwable cause) cause e)
        ;; The JVM keeps at most this many frames, so a deep recursion's
        ;; repeat count is only a lower bound.
        truncated? (>= (count (.getStackTrace t)) 1024)
        main-name (.getName (io/file main-file))
        frames (collapse-repeats (drop-forwarder-frames (user-frames t main-name)))
        place (fn [{:keys [file line]}]
                (str "line " line (when (not= file main-name) (str " of " file))))
        in (fn [{:keys [routine]}] (when (string? routine) (str ", in " routine)))
        times (fn [{:keys [times]}]
                (when (> times 1)
                  (str " (repeated " (when truncated? "at least ") times " times)")))
        describe (fn [i frame]
                   (if (:line frame)
                     (str "  " (if (zero? i) "at " "called from ") (place frame) (in frame) (times frame))
                     (when (string? (:routine frame))
                       (str "  in " (:routine frame) (times frame)))))
        data (ex-data e)
        lines (if-let [[sentence outer] (contract-sentence (or (:kind data) (:contract-type data))
                                                           (:label data) frames place in
                                                           (some? (:on-entry-of data)))]
                (cons (str "  " sentence)
                      (keep-indexed (fn [i f] (describe (inc i) f)) outer))
                (keep-indexed describe (remove #(map? (:routine %)) frames)))]
    (if (> (count lines) max-trace-lines)
      (concat (take max-trace-lines lines)
              [(str "  ... " (- (count lines) max-trace-lines) " more calls")])
      lines)))

(defn- print-error!
  "Print runtime or type error E as the `nex` command reports it, its message
   after HEADING (\"Error:\" by default)."
  ([e file] (print-error! e file "Error:"))
  ([e file heading]
   (println heading (rt/nex-error-message e))
   (let [lines (runtime-error-trace e file)
         on-entry-of (:on-entry-of (ex-data e))]
     (doseq [line lines]
       (println line))
     ;; The interpreter has no compiled frames to build a trace from.
     (when (and (empty? lines) on-entry-of)
       (println (str "  " on-entry-of " found the invariant already broken on entry: the object"
                     " was changed since its last check, by a call back into it mid-update"
                     " or through a shared reference."))))))

(defn- print-task-failures!
  "Print FAILURES, the throwables of tasks that failed and that nothing
   awaited, as the `nex` command reports a runtime error."
  [failures file]
  (doseq [^Throwable t failures]
    (let [t (loop [t t]
              (if (and (or (instance? java.lang.reflect.InvocationTargetException t)
                           (instance? ExceptionInInitializerError t))
                       (.getCause t))
                (recur (.getCause t))
                t))
          ;; as run-compiled passes on an Error
          e (if (instance? Exception t) t (ex-info (str t) {:cause t}))]
      (print-error! e file "Error in a task that nothing awaited:"))))

(defn- run-file*
  "run-file, apart from its report of task failures nothing awaited."
  [file opts]
  (try
    (eval-file file opts)
    0
    (catch ParseError e
      (println "Syntax error:")
      (let [source (try (slurp file) (catch Exception _ ""))]
        (parser/format-parse-errors e source 0))
      1)
    ;; A syntax error in a file `file` interns, not `file` itself
    ;; (nex.intern/parse-interned-file) — arrives wrapped in an
    ;; ex-info, not a bare ParseError, precisely so it does NOT match the
    ;; clause above: rendering it against `file`'s own source (which the
    ;; ParseError's line/column have nothing to do with) is what this
    ;; case exists to avoid. Any other ex-info (a type error, say) falls
    ;; through to the same rendering the generic `catch Exception` below
    ;; already gives it.
    (catch clojure.lang.ExceptionInfo e
      (let [data (ex-data e)]
        (if (:nex/intern-parse-error data)
          (let [{:keys [file-path source parse-error]} data]
            (println (str "Syntax error in " file-path ":"))
            (parser/format-parse-errors parse-error source 0))
          (print-error! e file))
        1))
    (catch Exception e
      (print-error! e file)
      1)))

(defn run-file
  "Run FILE the way the `nex <file.nex>` command does: evaluate it, reporting
   any syntax, type or runtime error on *out* exactly as the user sees it.
   Returns the process exit code. opts as for eval-file.

   A task that failed and that nothing awaited is reported after the program
   ends, and makes the exit code 1."
  [file opts]
  (conc/report-unawaited-failures! :nex-eval #(print-task-failures! % file))
  (let [status (run-file* file opts)
        failures (conc/take-unawaited-failures!)]
    (print-task-failures! failures file)
    (flush)
    (if (seq failures) 1 status)))

(defn -main
  "Main entry point for nex eval command.
   Usage: nex.eval [--interpret] [--skip-contracts] [--max-errors N] <file.nex> [program-args...]"
  [& args]
  (let [[max-errors args] (jvm-file/take-max-errors-option args)
        interpret? (boolean (some #{"--interpret"} args))
        skip-contracts? (boolean (some #{"--skip-contracts"} args))
        files (vec (remove #{"--interpret" "--skip-contracts"} args))
        file (first files)
        program-args (vec (rest files))]
    (when (nil? file)
      (println "Error: No file provided")
      (println "Usage: nex <file.nex> [--interpret] [--skip-contracts] [--max-errors N] [program-args...]")
      (System/exit 1))
    (System/exit (run-file file (cond-> {:interpret? interpret?
                                         :skip-contracts? skip-contracts?
                                         :program-args program-args}
                                  max-errors (assoc :max-errors max-errors))))))
