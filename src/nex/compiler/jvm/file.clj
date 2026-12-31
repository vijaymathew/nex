(ns nex.compiler.jvm.file
  "File-oriented JVM bytecode compilation for Nex.

  This compiles a `.nex` source file into `.class` files using the existing
  lowering/emission pipeline that previously existed only for the compiled REPL
  helper path."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [nex.compiler.jvm.descriptor :as desc]
            [nex.compiler.jvm.emit :as emit]
            [nex.contracts :as contracts]
            [nex.extend :as extend]
            [nex.intern :as intern]
            [nex.lower :as lower]
            [nex.parser :as p]
            [nex.predeclared :as predeclared]
            [nex.typechecker :as tc]
            [nex.walker :as walker])
  (:import [java.io ByteArrayInputStream File FileInputStream]
           [java.util.jar JarEntry JarFile JarOutputStream Manifest]))

;; --- Structural trim of the embedded class table -------------------------
;; A whole-file artifact embeds every class's AST as `classes-edn` (below) so
;; the runtime can answer reflection/subtype/field queries, which need just
;; signatures and the inheritance/field structure — never executable bodies:
;; every method runs as compiled bytecode (closures included, see
;; docs/md/COMPILED_CLOSURES.md), so no Nex code in a whole-file program
;; runs on the tree-walker. Dropping the bodies shrinks the blob to ~40% —
;; which, ahead of the chunker, keeps most programs to a single LDC. This path is
;; whole-file only — the REPL compiles through its own entry point and never
;; reaches here.

(defn- trim-class-member [m]
  (case (:type m)
    :method (dissoc m :body :require :ensure :rescue :note :dbg/line :dbg/col)
    :field  (dissoc m :value :note :dbg/line :dbg/col)
    m))

(defn- trim-class-body-item [item]
  (case (:type item)
    :feature-section (update item :members #(mapv trim-class-member %))
    :constructors    (update item :constructors
                             (fn [cs] (mapv #(dissoc % :body :require :ensure :rescue
                                                     :note :dbg/line :dbg/col)
                                            cs)))
    item))

(defn- structural-trim-class
  "Strip executable payloads (method/constructor bodies + contracts, field
   initializers, invariants) while keeping every signature and the inheritance
   and field structure the runtime's reflection walks read."
  [c]
  (-> c
      (dissoc :invariant :note :dbg/line :dbg/col)
      (update :body #(mapv trim-class-body-item %))))

(defn- sanitize-stem
  [path]
  (let [stem (-> (io/file path)
                 .getName
                 (str/replace #"\.nex$" "")
                 (str/replace #"[^A-Za-z0-9_]+" "_"))]
    (if (re-matches #"^[0-9].*" stem)
      (str "_" stem)
      stem)))

(defn- hidden-package-root
  [source-path]
  (str "nex/file/" (sanitize-stem source-path)))

(defn- merge-import-like-nodes
  [existing incoming]
  (let [seen (atom (set (map pr-str existing)))]
    (reduce (fn [acc node]
              (let [k (pr-str node)]
                (if (contains? @seen k)
                  acc
                  (do
                    (swap! seen conj k)
                    (conj acc node)))))
            (vec existing)
            incoming)))

(defn augment-ast-with-interns
  "Merge every interned file's classes/functions/imports/type-aliases into
   AST, and put its top-level statements ahead of AST's own. Also re-runs, on the merged result, passes that each ran once per
   file at parse time — before intern-resolution had merged anything — so
   each only ever saw that one file's own declarations:

   - walker/qualify-interned-function-class-names: two interned files
     defining the same bare function name emitted the SAME synthetic
     wrapper class name (derived from the bare name alone at parse time) —
     a JVM ClassFormatError at bytecode emission, regardless of whether
     either was ever called. Renaming it from each fn-def's :qualified-name
     instead (unique per intern path) has to happen before either of the
     next two passes see :functions.
   - walker/resolve-convert-aliases and walker/inject-refinement-checks: a
     refinement declared in one file and used (`let`/param/return/field, or
     a `convert` target) in another was invisible to the refinement pass
     the first time around.
   - walker/resolve-qualified-function-calls: with the class-name collision
     above fixed, two interned files defining the same bare function name
     can coexist rather than being an unconditional compile error (there's
     no `intern ... as` for a function the way there is for a class) —
     callable via their qualified name (`trade.ship(x)`/`other.ship(x)`);
     nex.typechecker/check-program's own ambiguous-function tracking
     (mirroring its existing ambiguous-class one) rejects only an actual
     *bare*, still-ambiguous reference, at that call site, not the whole
     program merely for having interned both."
  [source-id ast]
  (let [{intern-classes :classes
         intern-functions :functions
         intern-imports :imports
         intern-type-aliases :type-aliases
         intern-extensions :extensions
         intern-statements :statements} (intern/resolve-interned source-id ast)
        merged-imports (merge-import-like-nodes intern-imports (:imports ast))
        ;; `console` and `program` (nex.predeclared/add put them first in
        ;; AST's own statements) come before every statement of the merged
        ;; program, interned files' included: a module's top-level code
        ;; reads them too, and they are the program's first globals
        ;; (Definition §7.4.1). Worked out again against the merged program,
        ;; so a module declaring one of those names itself makes the
        ;; predeclared one give way, as the program's own declaration does.
        own-statements (remove #(and (map? %) (:predeclared %)) (:statements ast))
        predeclared? (not= (count own-statements) (count (:statements ast)))
        statements (concat intern-statements own-statements)
        statements (if predeclared?
                     (concat (predeclared/statements
                              {:statements statements
                               :functions (concat intern-functions (:functions ast))
                               :classes (concat intern-classes (:classes ast))})
                             statements)
                     statements)
        merged (assoc ast
                      :imports merged-imports
                      :classes (vec (concat intern-classes (:classes ast)))
                      :functions (walker/qualify-interned-function-class-names
                                  (vec (concat intern-functions (:functions ast))))
                      :type-aliases (vec (concat intern-type-aliases (:type-aliases ast)))
                      :extensions (vec (concat intern-extensions (:extensions ast)))
                      ;; An interned file's top-level statements run once,
                      ;; ahead of this program's own, as the interpreter's
                      ;; process-intern runs them: its `let`s are globals
                      ;; that its routines and the interning program read.
                      :statements (vec statements))]
    (-> merged
        ;; `extend` blocks join their target classes now that every class of
        ;; the program is in one place (docs/proposals/open-features.md).
        (as-> program
              (try
                (extend/apply-extensions program source-id)
                ;; Left unapplied: the type checker applies the extensions
                ;; again and reports the error as a type error.
                (catch clojure.lang.ExceptionInfo e
                  (if (:nex/extension-error (ex-data e)) program (throw e)))))
        walker/resolve-convert-aliases
        walker/inject-refinement-checks
        walker/add-element-refinement-checkers
        walker/resolve-qualified-function-calls)))

(defn- foreign-method-sources
  "{JVM method name -> source file} for the lowered routines FN-NODES that
   carry a :source-file of their own (see nex.lower/with-member-source-file):
   each routine's method, and its typed body method `NAME$t`."
  [fn-nodes]
  (into {}
        (for [{:keys [emitted-name source-file]} fn-nodes
              :when (and emitted-name source-file)
              n [emitted-name (str emitted-name "$t")]]
          [n source-file])))

(defn- debug-location
  [x]
  (cond
    (and (map? x) (:dbg/line x))
    [(:dbg/line x) (:dbg/col x)]

    (and (map? x) (:line x))
    [(:line x) (:column x)]

    ;; `x` reaches here as ex-data or an ex-data value, which is not always a
    ;; node map — walker.clj's refinement/convert-alias rejections carry a
    ;; plain string message (`{:error "..."}`), and `select-keys` throws on
    ;; anything but a map (or nil), so both non-map shapes need handling
    ;; before falling through to it.
    (map? x)
    (some debug-location
          (concat
           (vals (select-keys x [:expr :stmt :value :target :left :right :condition]))
           (when (sequential? x) x)))

    (sequential? x)
    (some debug-location x)

    :else
    nil))

(defn- format-exception-diagnostics
  [^Exception e]
  (let [data (ex-data e)
        existing-errors (:errors data)
        [line col] (or (debug-location data)
                       (debug-location (:error data)))]
    (cond
      (seq existing-errors)
      (vec existing-errors)

      line
      [(str "At line " line
            (when col
              (str ", column " col)))]

      :else
      [])))

(defn- user-class-defs
  [ast]
  (let [synthetic-class-names (set (keep :class-name (:functions ast)))]
    (remove #(contains? synthetic-class-names (:name %))
            (:classes ast))))

(defn- emitted-anonymous-class-defs
  [ast]
  (vec (lower/collect-anonymous-class-defs ast)))

(defn- class-metadata-entry
  "class-def is embedded on the returned metadata (docs/proposals/namespaces.md,
   Phase 3/4) so a class that lost the bare-name collapse can still be
   recovered by lowering wherever compiled-classes reaches, even from a scope
   whose own :classes list doesn't happen to carry it — see
   nex.lower/visible-class-map. Every metadata entry carries it, not only a
   losing class-def's, since it costs nothing to keep and lowering has no
   other reason to prefer one source of a class-def over another."
  [package-root internal-name-suffix bare-name class-def]
  (let [internal-name (format "%s/%s" package-root internal-name-suffix)]
    {:name bare-name
     :internal-name internal-name
     :jvm-name internal-name
     :binary-name (desc/binary-class-name internal-name)
     :class-def class-def}))

(defn- file-class-metadata
  [source-path prepared-ast]
  (let [package-root (hidden-package-root source-path)
        emitted-classes (vec (concat (user-class-defs prepared-ast)
                                     (emitted-anonymous-class-defs prepared-ast)))
        ;; Whichever class-def is *last* for a given bare name is the one
        ;; that "wins" it — the exact last-wins rule the plain `into {}`
        ;; collapse below already applies; computed up front, as class-defs
        ;; rather than metadata, purely to answer "is THIS class-def the one
        ;; that owns the bare-name slot" per class-def below.
        bare-winner-by-name (into {} (map (juxt :name identity)) emitted-classes)
        ;; A class-def gets the ordinary flat internal name
        ;; (`<package-root>/Account`) when it's also the bare-name slot's
        ;; winner — matching every *bare* reference to it elsewhere in the
        ;; program, which is the overwhelming majority of interned classes,
        ;; not just the colliding ones (every interned class carries
        ;; :qualified-name, Phase 1). Only a class-def that actually lost the
        ;; bare-name collapse to a *different* class-def — a genuine
        ;; same-bare-name collision — gets a distinct internal name, nested
        ;; as a genuine JVM sub-package (`<package-root>/finance/Account`),
        ;; so two classes sharing a bare name (`finance/Account` and
        ;; `billing/Account`, both `Account`) become two distinct compiled
        ;; .class files instead of one silently winning the bare-name
        ;; collapse (the JVM-identity half of the same bug the
        ;; `intern ... as` alias fix closed for aliasing specifically). Using
        ;; the qualified internal name unconditionally here — even for a
        ;; class with no collision at all — would compile it under one
        ;; internal name while every ordinary bare reference to it resolves
        ;; to the (never emitted) flat one instead: a LinkageError on every
        ;; interned class, not just colliding ones.
        entry-for (fn [class-def]
                    (if (= class-def (get bare-winner-by-name (:name class-def)))
                      (class-metadata-entry package-root (:name class-def) (:name class-def) class-def)
                      (class-metadata-entry package-root
                                            (str/replace (:qualified-name class-def) "." "/")
                                            (:name class-def)
                                            class-def)))
        base (into {} (map (fn [cd] [(:name cd) (entry-for cd)])) emitted-classes)
        base (into base
                   (comp (filter :qualified-name)
                         (map (fn [cd] [(:qualified-name cd) (entry-for cd)])))
                   emitted-classes)]
    ;; An `intern ... as` alias (see nex.intern/resolve-interned*) adds a
    ;; :type-aliases entry rather than a second, nominally distinct class-def,
    ;; so the alias name needs an entry here too, pointing at the SAME
    ;; metadata as the real class rather than a separately compiled
    ;; duplicate. Folding over the growing map (not just `base`) lets a
    ;; forward-ordered alias-of-an-alias chain resolve in this one pass.
    (reduce (fn [m {:keys [name type-expr]}]
              (if-let [meta (and (string? type-expr) (get m type-expr))]
                (assoc m name meta)
                m))
            base
            (:type-aliases prepared-ast))))

(defn- output-file-for-class
  [output-dir binary-name]
  (io/file output-dir
           (str (str/replace binary-name "." java.io.File/separator)
                ".class")))

(defn- write-class!
  [output-dir binary-name bytecode]
  (let [f (output-file-for-class output-dir binary-name)]
    (.mkdirs (.getParentFile f))
    (with-open [out (io/output-stream f)]
      (.write out ^bytes bytecode))
    (.getPath f)))

(defn compile-ast
  "Compile a parsed Nex AST into JVM class byte arrays.

  Returns:
  {:program-class <binary-name>
   :main-class <binary-name>
   :classes {<binary-name> <byte-array> ...}
   :classes-edn <the class table the launcher bootstraps its state from>
   :imports-edn <its imports>}"
  ([source-id ast] (compile-ast source-id ast {}))
  ([source-id ast opts]
   (try
     (let [;; :interns-merged? — AST already has its interned files merged in
           ;; (and checked): nex.eval passes the very AST it type-checked, so
           ;; the `fn` literals in interned files keep the names their
           ;; inferred types were recorded under.
           module-ast (if (:interns-merged? opts)
                        ast
                        (augment-ast-with-interns source-id ast))
           module-ast (if (:skip-type-check opts)
                        module-ast
                        (let [result (tc/type-check module-ast (cond-> {:strict-undefined-targets? true
                                                                        :reject-discarded-top-level? true
                                                                        :skip-contracts? (:skip-contracts? opts)}
                                                                 (:max-errors opts) (assoc :max-errors (:max-errors opts))))]
                          (when-not (:success result)
                            (throw (ex-info "Type checking failed"
                                            {:errors (tc/format-type-errors result)})))
                          (-> module-ast
                              ;; Calls of a built-in type's extension features
                              ;; become calls of the functions that implement
                              ;; them (docs/proposals/open-features.md), and
                              ;; values stored into a refinement-typed element
                              ;; slot are routed through its check.
                              (extend/rewrite-checked-sites (:extension-calls result)
                                                            (:refinement-sites result))
                              (tc/apply-inferred-lambda-types (:lambda-types result))
                              (tc/apply-recursion-cycles (:cycles result)))))
           ;; what is there only for contracts is not run without them
           module-ast (cond-> module-ast (:skip-contracts? opts) contracts/without-contract-only)
           prepared-ast (lower/prepare-program-for-closures
                         module-ast
                         {:classes (:classes module-ast)
                          :functions (:functions module-ast)
                          :imports (:imports module-ast)
                          :var-types {}})
           package-root (hidden-package-root source-id)
           program-internal-name (str package-root "/__nex/Program")
           launcher-internal-name (str package-root "/__nex/Main")
           compiled-classes (file-class-metadata source-id prepared-ast)
           {:keys [unit]} (lower/lower-repl-cell prepared-ast
                                                 {:name program-internal-name
                                                  :source-file source-id
                                                  :compiled-classes compiled-classes
                                                  :classes []
                                                  :functions []
                                                  :imports (:imports prepared-ast)
                                                  :var-types {}
                                                  :promote-locals? true
                                                  :skip-contracts? (:skip-contracts? opts)})
           class-asts (vec (concat (user-class-defs prepared-ast)
                                   (lower/collect-anonymous-class-defs prepared-ast)))
           ;; A raw parsed class-def carries no :binary-name — that's computed
           ;; separately, above, into compiled-classes, and was never merged
           ;; back in here. Runtime helpers that build a Nex object at
           ;; runtime (java-http-request and kin, via make-runtime-object)
           ;; look a class up by name in exactly this table
           ;; (bootstrap-compiled-state! populates it verbatim) to construct
           ;; a real instance of the compiled class; without :binary-name
           ;; that lookup always failed, silently downgrading every such
           ;; object to an interpreter-only NexObject with no method bodies
           ;; to run (the embedded table is trimmed of bodies, below).
           ;; :qualified-name over the bare :name when present — the bare
           ;; slot in compiled-classes (docs/proposals/namespaces.md, Phase
           ;; 3/4) holds whichever class won the bare-name collapse when two
           ;; interned classes share a name, which is not necessarily this
           ;; one; looking itself up by bare name here would stamp this
           ;; entry with a *different* class's internal name — one no
           ;; `lower-class-def` call actually emitted a .class under (it
           ;; used its own qualified internal name instead), so anything
           ;; that touches this table's :internal-name at class-load time
           ;; hits a LinkageError for a class that was never defined.
           class-asts (mapv (fn [c]
                              (if-let [{:keys [internal-name jvm-name binary-name]}
                                       (get compiled-classes (or (:qualified-name c) (:name c)))]
                                (assoc c
                                       :internal-name internal-name
                                       :jvm-name jvm-name
                                       :binary-name binary-name)
                                c))
                            class-asts)
           ;; Shrink the embedded table to structural metadata, then let the
           ;; chunker (emit-string-constant!) split whatever is still over the
           ;; 65535-byte LDC cap.
           classes-edn (pr-str (mapv structural-trim-class class-asts))
           imports-edn (pr-str (:imports prepared-ast))
           ;; Every class this compilation itself emits, mapped to its super
           ;; internal name — consulted by the emitted ClassWriters'
           ;; COMPUTE_FRAMES common-superclass resolution instead of ASM's
           ;; default `Class/forName` lookup, which cannot find a class this
           ;; same compile is still emitting bytecode for (none of these
           ;; classes are loaded anywhere yet). Without this, two distinct
           ;; freshly-compiled classes (e.g. two anonymous-function classes,
           ;; or two Nex subclasses of a common Nex parent) merging into one
           ;; local at a control-flow join point crashes with
           ;; TypeNotPresentException ("Type ... not present") — a compiler
           ;; defect, not a program error. See `nex.compiler.jvm.emit/
           ;; make-class-writer`.
           known-supers (into {program-internal-name "java/lang/Object"
                               launcher-internal-name "java/lang/Object"}
                              (map (fn [c] [(:internal-name c) (or (:java-super-class c) "java/lang/Object")]))
                              (:classes unit))
           dispatch-keys (atom #{})
           class-bytes (binding [emit/*dispatch-keys* dispatch-keys]
                        (into {(desc/binary-class-name program-internal-name)
                              (emit/compile-unit->bytes unit {:known-supers known-supers})
                              (desc/binary-class-name launcher-internal-name)
                              (emit/compile-launcher->bytes
                               {:internal-name launcher-internal-name
                                :binary-name (desc/binary-class-name launcher-internal-name)
                                :source-file source-id
                                :program-internal-name program-internal-name
                                :classes-edn classes-edn
                                :imports-edn imports-edn}
                               {:known-supers known-supers})}
                             (map (fn [lowered-class]
                                    ;; A class's <clinit> bootstraps a session state
                                    ;; to build object-valued constants, so it needs
                                    ;; the same class/import metadata as the launcher.
                                    [(desc/binary-class-name (:jvm-name lowered-class))
                                     (emit/compile-user-class->bytes
                                      lowered-class
                                      {:classes-edn classes-edn
                                       :imports-edn imports-edn
                                       :program-owner program-internal-name
                                       :program-functions
                                       (mapv #(select-keys % [:name :qualified-name :emitted-name])
                                             (:functions unit))}
                                      {:known-supers known-supers})])
                                  (:classes unit))))
           ;; Routines written in another file than their class's (an
           ;; `extend` block in another module, a free function of an
           ;; interned module) move to companion classes of that file, so
           ;; their stack frames name it (emit/split-foreign-methods).
           split-info (into {(desc/binary-class-name program-internal-name)
                             {:internal (desc/internal-class-name program-internal-name)
                              :source source-id
                              :foreign (foreign-method-sources (:functions unit))}}
                            (map (fn [c]
                                   [(desc/binary-class-name (:jvm-name c))
                                    {:internal (:internal-name c)
                                     :source (:source-file c)
                                     :foreign (foreign-method-sources (:methods c))}]))
                            (:classes unit))
           class-bytes (into {}
                             (mapcat (fn [[bin bytes]]
                                       (if-let [{:keys [internal source foreign]} (get split-info bin)]
                                         (map (fn [[iname b]] [(desc/binary-class-name iname) b])
                                              (emit/split-foreign-methods bytes internal source foreign
                                                                          {:known-supers known-supers}))
                                         [[bin bytes]])))
                             class-bytes)
           ;; The interfaces the classes implement and the call sites call
           ;; through (see nex.compiler.jvm.emit/*dispatch-keys*).
           class-bytes (into class-bytes
                             (map (fn [k]
                                    [(desc/binary-class-name (apply emit/dispatch-interface-name k))
                                     (apply emit/compile-dispatch-interface->bytes k)]))
                             @dispatch-keys)]
       {:program-class (desc/binary-class-name program-internal-name)
        :main-class (desc/binary-class-name launcher-internal-name)
        :classes class-bytes
        ;; What the launcher bootstraps its state from, for a caller that
        ;; runs the program without it (nex.check.compiled).
        :classes-edn classes-edn
        :imports-edn imports-edn})
     (catch clojure.lang.ExceptionInfo e
       (let [diagnostics (format-exception-diagnostics e)]
         (if (seq diagnostics)
           (throw (ex-info (.getMessage e)
                           (assoc (or (ex-data e) {}) :errors diagnostics)
                           e))
           (throw e)))))))

(defn compile-file
  "Compile a Nex source file into JVM `.class` files.

  When `output-dir` is supplied, class files are written there and the return
  value includes the output paths. Otherwise the byte arrays are returned
  in-memory."
  ([nex-file] (compile-file nex-file nil {}))
  ([nex-file output-dir] (compile-file nex-file output-dir {}))
  ([nex-file output-dir opts]
   (let [source-path (.getPath (io/file nex-file))
         ;; `console` and `program` (see nex.predeclared), as nex.eval/eval-file
         ;; declares them.
         ast (predeclared/add (p/ast (slurp source-path)))
         result (compile-ast source-path ast opts)]
     (if output-dir
       (let [out-dir (io/file output-dir)
             _ (.mkdirs out-dir)
             written (into {}
                           (map (fn [[binary-name bytecode]]
                                  [binary-name (write-class! out-dir binary-name bytecode)])
                                (:classes result)))]
         (assoc result
                :output-dir (.getPath out-dir)
                :class-files written))
       result))))

(defn- classpath-entries
  []
  (->> (str/split (System/getProperty "java.class.path")
                  (re-pattern (java.util.regex.Pattern/quote File/pathSeparator)))
       (remove str/blank?)
       (map io/file)))

(defn- skip-jar-entry?
  [entry-name]
  (or (= entry-name "META-INF/MANIFEST.MF")
      (str/ends-with? entry-name ".SF")
      (str/ends-with? entry-name ".DSA")
      (str/ends-with? entry-name ".RSA")
      (= entry-name "nex/compiler/jvm/runtime.clj")))

(defn- add-entry!
  "Add ENTRY-NAME to the jar, last modified at MODIFIED (epoch millis), the
   time of the file or jar entry it is copied from. Clojure loads a namespace
   from its __init.class only when that is newer than the namespace's .clj
   beside it, and otherwise compiles the .clj at every start: with every
   entry stamped with the time the jar was written, a program spent seconds
   compiling clojure.core and the other libraries that ship their source."
  [^JarOutputStream jar-out seen entry-name modified input-fn]
  (when-not (or (skip-jar-entry? entry-name)
                (contains? @seen entry-name))
    (swap! seen conj entry-name)
    (.putNextEntry jar-out (let [e (JarEntry. ^String entry-name)]
                             ;; -1: the source jar entry has no time; the
                             ;; JarOutputStream then stamps it, as before.
                             (when-not (neg? modified) (.setTime e modified))
                             e))
    (input-fn jar-out)
    (.closeEntry jar-out)))

(defn- add-file-tree!
  ([^JarOutputStream jar-out seen root]
   (add-file-tree! jar-out seen root nil nil))
  ([^JarOutputStream jar-out seen root entry-prefix]
   (add-file-tree! jar-out seen root entry-prefix nil))
  ([^JarOutputStream jar-out seen root entry-prefix exclude-canonical-path]
   (let [root-file (io/file root)
         root-path (.toPath root-file)]
     (doseq [f (file-seq root-file)
             :when (and (.isFile f)
                        (not= exclude-canonical-path (.getCanonicalPath f)))]
       (let [relative-name (-> (.relativize root-path (.toPath f))
                               str
                               (str/replace File/separator "/"))
             entry-name (if entry-prefix
                          (str entry-prefix "/" relative-name)
                          relative-name)]
         (add-entry! jar-out seen entry-name (.lastModified f)
                     (fn [out]
                       (with-open [in (FileInputStream. f)]
                         (io/copy in out)))))))))

(defn- add-jar-file!
  [^JarOutputStream jar-out seen jar-path]
  (with-open [jar (JarFile. (io/file jar-path))]
    (doseq [entry (enumeration-seq (.entries jar))
            :when (not (.isDirectory ^JarEntry entry))]
      (let [entry-name (.getName ^JarEntry entry)]
        (add-entry! jar-out seen entry-name (.getTime ^JarEntry entry)
                    (fn [out]
                      (with-open [in (.getInputStream jar entry)]
                        (io/copy in out))))))))

(defn- delete-tree!
  [root]
  (doseq [f (reverse (file-seq (io/file root)))]
    (.delete f)))

(defn- compile-runtime-support!
  [compile-dir]
  (binding [*compile-path* (.getPath (io/file compile-dir))]
    (compile 'nex.compiler.jvm.runtime))
  compile-dir)

(defn- runtime-dependencies-aot?
  "Whether the namespaces the compiled runtime loads come as AOT classes, as
   from a release's nex.jar. From a source checkout they come as .clj files."
  []
  (some? (io/resource "nex/types/runtime__init.class")))

(defn- compile-runtime-in-fresh-jvm!
  "AOT-compile nex.compiler.jvm.runtime in a new JVM on this one's classpath
   into DIR, or return nil if that fails. `compile` writes classes only for
   the namespaces it loads, and in this JVM the runtime's dependencies
   (nex.types.*, clojure.data.json) are loaded already: a jar would then
   carry them as source, and compile them at every start."
  [^File dir]
  (try
    (let [java (str (io/file (System/getProperty "java.home") "bin" "java"))
          classpath (str (.getPath dir) File/pathSeparator (System/getProperty "java.class.path"))
          form (pr-str `(binding [*compile-path* ~(.getPath dir)]
                          (compile '~'nex.compiler.jvm.runtime)))
          direct-linking (System/getProperty "clojure.compiler.direct-linking")
          command (cond-> [java "-cp" classpath]
                    direct-linking (conj (str "-Dclojure.compiler.direct-linking=" direct-linking))
                    true (into ["clojure.main" "-e" form]))
          process (-> (ProcessBuilder. ^java.util.List command)
                      (.redirectErrorStream true)
                      (.start))
          output (slurp (.getInputStream process))]
      (if (zero? (.waitFor process))
        dir
        (do (binding [*out* *err*]
              (println "Warning: could not AOT-compile the Nex runtime in a new JVM;"
                       "the jar will compile part of it at every start.")
              (print output)
              (flush))
            nil)))
    (catch Exception e
      (binding [*out* *err*]
        (println "Warning: could not AOT-compile the Nex runtime in a new JVM:" (.getMessage e)))
      nil)))

(def ^:private fresh-runtime-classes
  "The runtime and its dependencies AOT-compiled once per process (from a
   source checkout, where they do not come compiled), or nil if that failed.
   The folder is deleted when the JVM exits."
  (delay
    (let [dir (io/file (System/getProperty "java.io.tmpdir")
                       (str "nex-jvm-runtime-" (System/nanoTime)))]
      (.mkdirs dir)
      (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable #(delete-tree! dir)))
      (compile-runtime-in-fresh-jvm! dir))))

(defn- runtime-support-classes
  "A folder of the AOT-compiled runtime classes to put in the jar."
  [compile-dir]
  (or (when-not (runtime-dependencies-aot?) @fresh-runtime-classes)
      (compile-runtime-support! compile-dir)))

(defn compile-jar
  "Compile a Nex file to a standalone JVM jar that includes generated classes,
  the AOT-compiled compiled-runtime support, project source resources, and
  resolved dependency jars from the current classpath."
  ([nex-file] (compile-jar nex-file nil {}))
  ([nex-file output-dir] (compile-jar nex-file output-dir {}))
  ([nex-file output-dir opts]
   (let [jar-name (or (:jar-name opts)
                      (sanitize-stem nex-file))
         out-dir (io/file (or output-dir "."))
         build-dir (io/file (System/getProperty "java.io.tmpdir")
                            (str "nex-jvm-build-" (System/nanoTime)))
         classes-dir (io/file build-dir "classes")
         compile-dir (io/file build-dir "aot")
         _ (.mkdirs classes-dir)
         _ (.mkdirs compile-dir)]
     (try
       (let [compile-result (compile-file nex-file (.getPath classes-dir) opts)
             runtime-dir (runtime-support-classes compile-dir)
             manifest-str (str "Manifest-Version: 1.0\n"
                               "Main-Class: " (:main-class compile-result) "\n\n")
             manifest (Manifest. (ByteArrayInputStream. (.getBytes manifest-str)))
             jar-file (io/file out-dir (str jar-name ".jar"))
             jar-canonical-path (.getCanonicalPath jar-file)
             seen (atom #{})]
         (.mkdirs out-dir)
         (with-open [jar-out (JarOutputStream. (java.io.FileOutputStream. jar-file) manifest)]
           (add-file-tree! jar-out seen classes-dir nil jar-canonical-path)
           (add-file-tree! jar-out seen runtime-dir nil jar-canonical-path)
           (when (.exists (p/installation-file "src"))
             (add-file-tree! jar-out seen (p/installation-file "src") nil jar-canonical-path))
           (when (.exists (p/installation-file "grammar"))
             (add-file-tree! jar-out seen (p/installation-file "grammar") "grammar" jar-canonical-path))
           (doseq [cp-entry (classpath-entries)
                   :when (.exists cp-entry)]
             (cond
               (.isDirectory cp-entry)
               (when-not (= (.getCanonicalPath cp-entry) (.getCanonicalPath (p/installation-file "test")))
                 (add-file-tree! jar-out seen cp-entry nil jar-canonical-path))

               (str/ends-with? (.getName cp-entry) ".jar")
               (add-jar-file! jar-out seen cp-entry)

               :else nil)))
         {:jar (.getPath jar-file)
          :main-class (:main-class compile-result)
          :program-class (:program-class compile-result)
          :class-files (:class-files compile-result)})
       (finally
         (when (.exists build-dir)
           (delete-tree! build-dir)))))))

(defn take-max-errors-option
  "ARGS with a `--max-errors N` option taken out: [n other-args], n nil when
   absent. Exits with a usage error when N is not a positive integer."
  [args]
  (loop [[a & more] args, n nil, out []]
    (cond
      (nil? a) [n out]
      (= a "--max-errors")
      (let [v (first more)
            parsed (when v (parse-long v))]
        (when-not (and parsed (pos? parsed))
          (println "Error: --max-errors requires a positive integer")
          (System/exit 1))
        (recur (rest more) parsed out))
      :else (recur more n (conj out a)))))

(defn -main
  [& args]
  (when (empty? args)
    (println "Usage: nex compile jvm <input.nex> [output-dir] [--skip-contracts] [--max-errors N]")
    (System/exit 1))
  (let [[max-errors args] (take-max-errors-option args)
        skip-contracts? (boolean (some #{"--skip-contracts"} args))
        args (vec (remove #{"--skip-contracts"} args))
        input-file (first args)
        output-dir (or (second args) ".")]
    (try
      (let [result (compile-jar input-file output-dir (cond-> {:skip-contracts? skip-contracts?}
                                                        max-errors (assoc :max-errors max-errors)))]
        (println (str "Compiled " input-file " -> " (:jar result)))
        (println (str "Main class: " (:main-class result))))
      (System/exit 0)
      (catch Exception e
        ;; A syntax error in a file input-file interns, not input-file itself
        ;; (nex.intern/parse-interned-file) — arrives wrapped this way
        ;; with the actually-broken file's own path/source/ParseError, rather
        ;; than as a bare ParseError misattributed to input-file.
        (let [data (ex-data e)]
          (if (:nex/intern-parse-error data)
            (let [{:keys [file-path source parse-error]} data]
              (println (str "Syntax error in " file-path ":"))
              (p/format-parse-errors parse-error source 0))
            (do (println "Error:" (.getMessage e))
                (doseq [line (:errors data)]
                  (println line)))))
        (System/exit 1)))))
