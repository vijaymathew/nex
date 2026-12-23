(ns nex.interpreter
  (:require [clojure.string :as str]
            [clojure.walk :as walk]
            [nex.parser :as parser]
            [nex.lemmas :as lemmas]
            [nex.walker :as walker]
            [nex.types.runtime :as rt]
            [nex.types.concurrency :as conc]
            [nex.types.builtins :as bi]
            [nex.types.json :as json-types]
            [nex.types.http :as http]
            [nex.types.datetime :as dt]
            [nex.types.regex :as regex-types]
            [nex.types.value :as value]
            [nex.types.typeinfo :as typeinfo]
            [nex.types.bootstrap :as bootstrap]
            [nex.types.reflect :as reflect]
            [nex.clashes :as clashes]
            [nex.redeclare :as redeclare]
            [nex.contracts :as contracts]
            [nex.exact :as exact]
            [nex.extend :as extend]
            [nex.intern :as intern])
  (:import [clj_antlr ParseError]
           [java.lang.reflect Field]
           [java.nio.charset StandardCharsets]
           [java.util.concurrent ExecutionException Executors
            TimeUnit TimeoutException CancellationException]
           [java.util.concurrent.atomic AtomicBoolean AtomicInteger AtomicLong AtomicReference]))

(declare nex-format-value)
(declare eval-node)
(declare binary-on-values eval-exact-binary eval-exact-feature eval-call-with-target)
(declare object-equals-override)
(declare runtime-resolve-call-user-method)
(declare lookup-method-with-inheritance)
(declare lookup-class)
(declare lookup-class-if-exists)
(declare call-builtin-method)
(declare eval-node)
(declare create-node)
(declare eval-node)
(declare record-old-values)
(declare nex-ordering-compare)
(declare make-object)
(declare invoke-http-server-handler)
(declare nex-object?)

;;
;; Runtime type helpers imported from nex.types.*
;;

(def nex-array rt/nex-array)
(def nex-array-from rt/nex-array-from)
(def nex-array? rt/nex-array?)
(def nex-array-get rt/nex-array-get)
(def nex-array-add rt/nex-array-add)
(def nex-array-add-at rt/nex-array-add-at)
(def nex-array-set rt/nex-array-set)
(def nex-array-size rt/nex-array-size)
(def nex-array-empty? rt/nex-array-empty?)
(def nex-array-contains rt/nex-array-contains)
(def nex-array-index-of rt/nex-array-index-of)
(def nex-array-remove rt/nex-array-remove)
(def nex-array-reverse rt/nex-array-reverse)
(def nex-array-sort rt/nex-array-sort)
(def nex-array-slice rt/nex-array-slice)
(def nex-array-take rt/nex-array-take)
(def nex-array-drop rt/nex-array-drop)
(def nex-array-take-last rt/nex-array-take-last)
(def nex-array-drop-last rt/nex-array-drop-last)
(def nex-array-concat rt/nex-array-concat)
(defn nex-array-str [arr] (rt/nex-array-str nex-format-value arr))

(def nex-map rt/nex-map)
(def nex-map-from rt/nex-map-from)
(def nex-map? rt/nex-map?)
(def nex-map-get rt/nex-map-get)
(def nex-map-put rt/nex-map-put)
(def nex-map-size rt/nex-map-size)
(def nex-map-empty? rt/nex-map-empty?)
(def nex-map-contains-key rt/nex-map-contains-key)
(def nex-map-keys rt/nex-map-keys)
(def nex-map-values rt/nex-map-values)
(def nex-map-entries rt/nex-map-entries)
(def nex-map-remove rt/nex-map-remove)
(defn nex-map-str [m] (rt/nex-map-str nex-format-value m))

(defn- freeze-old-value
  "An `old e` value as recorded on entry. An Array (a real
   java.util.ArrayList) or Map (an atom-backed nex-map, see
   nex.types.runtime/nex-map) is a mutable container, so recording the
   reference alone would let an in-place `.add`/`.put` in the body show
   through `old items` too. A shallow copy freezes its membership; the
   elements themselves are not copied. Sets are immutable values already."
  [v]
  (cond
    (nex-array? v) (nex-array-from v)
    (nex-map? v) (nex-map-from (nex-map-entries v))
    :else v))

(defn- collect-old-exprs
  "The operands of the `old` expressions in ASSERTIONS, distinct. A closure is
   a routine of its own, and `old` cannot nest, so neither is searched."
  [assertions]
  (letfn [(walk [node]
            (cond
              (sequential? node) (mapcat walk node)
              (map? node) (case (:type node)
                            :old [(:expr node)]
                            :anonymous-function nil
                            (mapcat walk (vals node)))
              :else nil))]
    (distinct (mapcat #(walk (:condition %)) assertions))))

(def nex-set rt/nex-set)
(def nex-set-from rt/nex-set-from)
(def nex-set? rt/nex-set?)
(def nex-set-contains rt/nex-set-contains)
(def nex-set-size rt/nex-set-size)
(def nex-set-empty? rt/nex-set-empty?)
(def nex-set-union rt/nex-set-union)
(def nex-set-difference rt/nex-set-difference)
(def nex-set-intersection rt/nex-set-intersection)
(def nex-set-symmetric-difference rt/nex-set-symmetric-difference)
(def nex-set-to-array rt/nex-set-to-array)
(def nex-set-seq rt/nex-set-seq)
(defn nex-set-str [s] (rt/nex-set-str nex-format-value s))

(def nex-bitwise-left-shift rt/nex-bitwise-left-shift)
(def nex-bitwise-right-shift rt/nex-bitwise-right-shift)
(def nex-bitwise-logical-right-shift rt/nex-bitwise-logical-right-shift)
(def nex-bitwise-rotate-left rt/nex-bitwise-rotate-left)
(def nex-bitwise-rotate-right rt/nex-bitwise-rotate-right)
(def nex-bitwise-and rt/nex-bitwise-and)
(def nex-bitwise-or rt/nex-bitwise-or)
(def nex-bitwise-xor rt/nex-bitwise-xor)
(def nex-bitwise-not rt/nex-bitwise-not)
(def nex-bitwise-is-set rt/nex-bitwise-is-set)
(def nex-bitwise-set rt/nex-bitwise-set)
(def nex-bitwise-unset rt/nex-bitwise-unset)
(def nex-abs rt/nex-abs)
(def nex-round rt/nex-round)
(def nex-int-pow rt/nex-int-pow)
(def nex-integer? rt/nex-integer?)
(def ->nex-integer rt/->nex-integer)
(def nex-int->number rt/nex-int->number)
(def ->nex-real rt/->nex-real)
(def nex-numeric? rt/nex-numeric?)
(def nex-int-add rt/nex-int-add)
(def nex-int-sub rt/nex-int-sub)
(def nex-int-mul rt/nex-int-mul)
(def nex-int-neg rt/nex-int-neg)
(def nex-int-quot rt/nex-int-quot)
(def nex-int-div rt/nex-int-div)
(def nex-int-mod rt/nex-int-mod)
(def nex-real-rem rt/nex-real-rem)
(def nex-int-zero? rt/nex-int-zero?)
(def nex-numeric-compare rt/nex-numeric-compare)
(def nex-numeric-equals? rt/nex-numeric-equals?)
(def nex-numeric-lt rt/nex-numeric-lt)
(def nex-numeric-lte rt/nex-numeric-lte)
(def nex-numeric-gt rt/nex-numeric-gt)
(def nex-numeric-gte rt/nex-numeric-gte)

(def nex-error-message rt/nex-error-message)

(def nex-console-print rt/nex-console-print)
(def nex-console-println rt/nex-console-println)
(def nex-console-error rt/nex-console-error)
(def nex-console-newline rt/nex-console-newline)
(def nex-console-flush rt/nex-console-flush)
(def nex-console-read-line rt/nex-console-read-line)
(def nex-parse-integer64-string rt/nex-parse-integer64-string)
(def nex-parse-integer rt/nex-parse-integer)
(def nex-parse-real rt/nex-parse-real)

(def nex-process-getenv rt/nex-process-getenv)
(def nex-process-setenv rt/nex-process-setenv)
(def nex-process-command-line rt/nex-process-command-line)
(def nex-process-self rt/nex-process-self)
(def nex-process-command rt/nex-process-command)

(defn- http-response-headers->nex-map
  [headers]
  (http/http-response-headers->nex-map headers))

(defn- make-http-response-object
  [status body headers]
  (http/make-http-response-object make-object status body headers))

(defn- make-http-server-request-object
  [method-name path-value body-text header-map route-params query-map]
  (http/make-http-server-request-object make-object method-name path-value body-text header-map route-params query-map))

(defn- make-http-server-default-response-object
  []
  (http/make-http-server-default-response-object make-object))

(defn- http-exchange-headers->nex-map
  [headers]
  (http/http-exchange-headers->nex-map headers))

(def java-http-request bi/java-http-request)

(def make-http-server-handle bi/make-http-server-handle)

(def url-decode http/url-decode)
(def path-segments http/path-segments)
(def parse-query-map http/parse-query-map)
(def route-match http/route-match)
(def find-route http/find-route)
(def http-server-response-status http/http-server-response-status)
(def http-server-response-body http/http-server-response-body)
(def http-server-response-headers http/http-server-response-headers)

(def start-http-server! bi/start-http-server!)

;; Built-in IO / cursor / primitive predicates imported from nex.types.runtime
(def nex-console? rt/nex-console?)
(def nex-process? rt/nex-process?)
(def nex-task? rt/nex-task?)
(def nex-channel? rt/nex-channel?)
(def nex-array-cursor? rt/nex-array-cursor?)
(def nex-string-cursor? rt/nex-string-cursor?)
(def nex-map-cursor? rt/nex-map-cursor?)
(def nex-set-cursor? rt/nex-set-cursor?)
(def nex-coll-get rt/nex-coll-get)
(def nex-char? rt/nex-char?)

;;
;; Runtime Environment
;;

(defrecord Environment [bindings parent])

(defn make-env
  "Create a new environment, optionally with a parent scope."
  ([]
   (make-env nil))
  ([parent]
   (->Environment (atom {}) parent)))

(defn env-lookup
  "Look up a variable in the environment, searching parent scopes if needed."
  [env var-name]
  (let [bindings @(:bindings env)]
    (if (contains? bindings var-name)
      (get bindings var-name)
      (if-let [parent (:parent env)]
        (env-lookup parent var-name)
        (throw (ex-info (str "Undefined variable: " var-name)
                        {:var-name var-name}))))))

(defn- env-contains?
  [env var-name]
  (or (contains? @(:bindings env) var-name)
      (when-let [parent (:parent env)]
        (env-contains? parent var-name))))

(defn env-define
  "Define a variable in the current environment."
  [env var-name value]
  (swap! (:bindings env) assoc var-name value)
  value)

(defn env-set!
  "Set a variable in the environment where it's defined."
  [env var-name value]
  (if (contains? @(:bindings env) var-name)
    (env-define env var-name value)
    (if-let [parent (:parent env)]
      (env-set! parent var-name value)
      (throw (ex-info (str "Cannot assign to undefined variable: " var-name)
                      {:var-name var-name})))))

(declare walk-and-replace-object-alias!)

(defn- replace-object-alias-in-collection!
  "Mutate `coll` in place, replacing any element/value `identical?` to
   old-obj with new-obj — or, failing that, recursing into it (via
   walk-and-replace-object-alias!), since the element/value may itself be an
   object whose OWN field holds a nested array/map containing old-obj several
   levels down (`h.items.get(0).children`, say). Arrays (a real
   java.util.ArrayList) and Maps (an atom-backed nex-map, see
   nex.types.runtime/nex-map) are genuinely mutable containers already —
   unlike a plain env binding, which env-replace-object-aliases! rebinds
   wholesale, an object living inside one of these needs its *slot* updated
   directly, or a later read through the same array/map (`arr.get(i)`, a Map
   value) still sees the stale pre-mutation object. Sets are skipped: nex-set
   (nex.types.runtime) is an immutable value replaced wholesale on every op,
   not a stable container object-identity could apply to the same way."
  [coll old-obj new-obj visited]
  (cond
    (nex-array? coll)
    (dotimes [i (nex-array-size coll)]
      (let [item (nex-array-get coll i)]
        (if (identical? item old-obj)
          (nex-array-set coll i new-obj)
          (walk-and-replace-object-alias! item old-obj new-obj visited))))

    (nex-map? coll)
    (doseq [[k v] (nex-map-entries coll)]
      (if (identical? v old-obj)
        (nex-map-put coll k new-obj)
        (walk-and-replace-object-alias! v old-obj new-obj visited)))))

(defn- walk-and-replace-object-alias!
  "Search `v` for a nested Array/Map (at any depth, through any number of
   intervening objects' fields) that holds old-obj, and update it in place —
   this is what lets a mutation reached through one alias (a returned method
   result, say) become visible through a completely different one (the same
   object still sitting in an unrelated object's collection-typed field, e.g.
   `h.items` after `let c := h.first(); c.bump()`). Objects themselves are
   never rewritten here — write-back-target! already handles an object's OWN
   rebind on its own mutation — only the mutable containers reachable through
   them. `visited` (a java.util.IdentityHashMap used as a set) guards against
   an infinite loop on a cyclic object graph; identity, not `=`, is what
   matters for a guard whose only job is not revisiting the same physical
   container twice, and structural equality would wrongly conflate two
   distinct-but-equal objects."
  [v old-obj new-obj ^java.util.IdentityHashMap visited]
  (when (and v (not (.containsKey visited v)))
    (.put visited v true)
    (cond
      (or (nex-array? v) (nex-map? v))
      (replace-object-alias-in-collection! v old-obj new-obj visited)

      (nex-object? v)
      (doseq [[_ field-val] (:fields v)]
        (walk-and-replace-object-alias! field-val old-obj new-obj visited))

      :else nil)))

;; Guards the recursive descent below against reentrancy: a Map keyed by
;; objects with a user-defined `hash` override calls back into the
;; interpreter (rt/*value-hash*, bound in eval-node's :call dispatch) to
;; compute each key's hash while replace-object-alias-in-collection! iterates
;; it — and that nested interpreted call can itself trigger a mutation whose
;; OWN write-back-target! reaches this same function again, on the very map
;; already mid-iteration, an unbounded recursion that StackOverflowErrors
;; (surfaced how far away the actual stack blew depends on where the JVM
;; happens to run out first — a Var thread-binding lookup deep inside
;; rt/value-hash in the case that first exposed this). None of that nested
;; work has anything to do with the mutation already in progress here, so
;; skipping the recursive descent entirely on reentry is safe — it only ever
;; discards a walk that would have re-triggered itself anyway.
(def ^:dynamic *replacing-object-aliases?* false)

(defn- env-replace-object-aliases!
  "Replace all bindings in the environment chain that still point at old-obj,
   and — since a Nex Array/Map is a genuinely mutable container even in the
   interpreter (unlike an object, which write-back-target!'s whole rebind
   model exists to work around) — update any matching element found inside
   one, so `arr.get(i)` or a Map read sees a just-mutated object too, not only
   a plain variable holding the object directly. Also descends into an
   object-typed binding's own fields (walk-and-replace-object-alias!), so a
   mutation reached through, say, a method's return value still shows up
   through an unrelated object's collection field holding the same instance."
  [env old-obj new-obj]
  (when (and env (some? old-obj) (not (identical? old-obj new-obj)))
    (let [visited (java.util.IdentityHashMap.)
          recursive-descent? (not *replacing-object-aliases?*)]
      (binding [*replacing-object-aliases?* true]
        (swap! (:bindings env)
               (fn [bindings]
                 (reduce-kv (fn [m k v]
                              (cond
                                (identical? v old-obj)
                                (assoc m k new-obj)

                                (and recursive-descent?
                                     (or (nex-array? v) (nex-map? v) (nex-object? v)))
                                (do (walk-and-replace-object-alias! v old-obj new-obj visited)
                                    (assoc m k v))

                                :else (assoc m k v)))
                            {}
                            bindings)))))
    (when-let [parent (:parent env)]
      (env-replace-object-aliases! parent old-obj new-obj))))

(def ^:private write-back-target-key ::write-back-target)
(def ^:private write-back-source-key ::write-back-source)

(defn- make-literal-node
  [value]
  {:type :literal :value value})

(defn- infer-reference-target-expr
  "Infer an assignable target expression for an object result returned from a query.
   This supports query chains such as obj.child().grandchild().mutate()."
  [base-target current-obj result]
  (when (and base-target (nex-object? current-obj) (some? result))
    (some (fn [[field-key field-val]]
            (let [field-name (name field-key)
                  field-expr {:type :call
                              :target base-target
                              :method field-name
                              :args []
                              :has-parens false}]
              (cond
                (identical? field-val result)
                field-expr

                (nex-array? field-val)
                (when-let [idx (first (keep-indexed (fn [i item]
                                                      (when (identical? item result) i))
                                                    field-val))]
                  {:type :call
                   :target field-expr
                   :method "get"
                   :args [(make-literal-node idx)]
                   :has-parens true})

                (nex-map? field-val)
                (when-let [entry (some (fn [[k v]]
                                         (when (identical? v result) [k v]))
                                       field-val)]
                  {:type :call
                   :target field-expr
                   :method "get"
                   :args [(make-literal-node (first entry))]
                   :has-parens true})

                :else
                nil)))
          (:fields current-obj))))

(defn- annotate-reference-result
  [target-expr current-obj result]
  (if-let [origin (and (nex-object? result)
                       (infer-reference-target-expr target-expr current-obj result))]
    (try
      (with-meta result (assoc (meta result)
                               write-back-target-key origin
                               write-back-source-key result))
      (catch Exception _
        result))
    result))

;;
;; Runtime Context (holds classes, globals, current environment)
;;

(defrecord Context [classes globals current-env output imports specialized-classes compiled-state constant-cache])

(declare register-class)

(def build-function-base-class bootstrap/build-function-base-class)
(def build-cursor-base-class bootstrap/build-cursor-base-class)
(def build-comparable-base-class bootstrap/build-comparable-base-class)
(def build-any-base-class bootstrap/build-any-base-class)
(def build-builtin-scalar-class bootstrap/build-builtin-scalar-class)

(defn make-context
  "Create a new runtime context.

   A tool driving the interpreter (nex.check) may add two keys, which every
   context derived from this one keeps:
   - :on-routine-entered, a function called with a routine's (or
     constructor's) context once its precondition has held, before its body
     runs; its :debug-depth says how deep the call is.
   - :interruptible?, true to make a loop stop, throwing
     InterruptedException, when its thread is interrupted, so that code run
     under a time limit can be stopped."
  []
  (let [globals (make-env)]
    (let [ctx (->Context
               (atom {})           ; classes registry
               globals             ; global environment
               globals             ; current environment starts as global
               (atom [])           ; output accumulator
               (atom [])           ; imports registry
               (atom {})           ; specialized classes cache
               (atom nil)          ; compiled runtime state for fallback dispatch
               (atom {}))          ; evaluated class-constant cache (interning)
          ;; `declare type` aliases, name -> type expression, so a value's
          ;; zero value can see through one (alias-resolved-type).
          ctx (assoc ctx
                     :type-aliases (atom {})
                     ;; see of-classes
                     :class-facts (atom nil)
                     ;; `extend` blocks whose target class is not registered
                     ;; yet: an interned module may extend a class the file
                     ;; that interns it declares (see apply-extensions!).
                     :pending-extensions (atom [])
                     ;; Canonical paths of the interned files whose top-level
                     ;; statements have run (see process-intern).
                     :interned-statement-files (atom #{})
                     ;; Every `extend` block applied so far, so a class
                     ;; registered again (a module interned by two others is
                     ;; evaluated twice) gets its extensions back.
                     :applied-extensions (atom [])
                     ;; [type feature arity] -> generated function node, for
                     ;; the features extensions add to built-in types.
                     :builtin-extension-fns (atom {}))]
      ;; Register built-in base classes
      (doseq [class-def (bootstrap/base-class-defs)]
        (register-class ctx class-def))
      ctx)))

(declare register-class*)

(defn register-class
  "Register a class definition in the context: a lemma's generated class
   with its method emptied, since a run never runs a lemma (nex.lemmas)."
  [ctx class-def]
  (register-class* ctx (lemmas/runnable-class class-def)))

(defn- register-class*
  [ctx class-def]
  (letfn [(cycle-path [class-name start-parent]
            (letfn [(visit [current path seen]
                      (cond
                        (= current class-name)
                        (conj path current)

                        (contains? seen current)
                        nil

                        :else
                        (when-let [current-def (lookup-class-if-exists ctx current)]
                          (let [seen' (conj seen current)
                                path' (conj path current)]
                            (some #(visit (:parent %) path' seen')
                                  (:parents current-def))))))]
              (visit start-parent [class-name] #{class-name})))
          (validate-class! [registered-class]
            (let [class-name (:name registered-class)]
              (doseq [{:keys [parent]} (:parents registered-class)]
                (when (= parent class-name)
                  (throw (ex-info (str "Class " class-name " cannot inherit from itself")
                                  {:class-name class-name
                                   :parent parent})))
                (when-let [path (cycle-path class-name parent)]
                  (throw (ex-info (str "Cyclic inheritance detected: "
                                       (str/join " -> " path))
                                  {:class-name class-name
                                   :cycle path})))
                ;; Extending a concrete Java class (Phase 2,
                ;; docs/proposals/java-interop.md) real-subclasses at the JVM
                ;; bytecode level (real `extends`, a real super-constructor
                ;; call) — there is no cheap interpreter equivalent to the
                ;; java.lang.reflect.Proxy trick Phase 1 uses for interfaces
                ;; (Proxy only supports interfaces, not concrete classes), so
                ;; this is compiled-backend-only. Checked here, not just at
                ;; typecheck time, since the interpreter runs on its own AST
                ;; path independent of nex.typechecker.
                (when-not (lookup-class-if-exists ctx parent)
                  (when-let [^Class klass (bi/resolve-imported-java-class ctx parent)]
                    (when-not (.isInterface klass)
                      (throw (ex-info (str "Class " class-name " extends Java class " parent
                                           " — the interpreter does not support extending a Java "
                                           "class (only implementing a Java interface). Run this "
                                           "with the compiled backend (drop --interpret).")
                                      {:class-name class-name :parent parent}))))))))]
    (let [class-name (:name class-def)
          previous (get @(:classes ctx) class-name)]
      (swap! (:classes ctx) assoc class-name class-def)
      (try
        (validate-class! class-def)
        (catch Exception e
          (if previous
            (swap! (:classes ctx) assoc class-name previous)
            (swap! (:classes ctx) dissoc class-name))
          (throw e))))))

(defn lookup-class
  "Look up a class definition by name."
  [ctx class-name]
  (or (get @(:classes ctx) class-name)
      (get @(:specialized-classes ctx) class-name)
      (throw (ex-info (str "Undefined class: " class-name)
                      {:class-name class-name}))))

(defn lookup-class-if-exists
  "Look up a class definition by name, or nil if not found."
  [ctx class-name]
  (or (get @(:classes ctx) class-name)
      (get @(:specialized-classes ctx) class-name)))

(def resolve-imported-java-class bi/resolve-imported-java-class)
(def java-create-object bi/java-create-object)
(def java-call-method bi/java-call-method)

(defn runtime-resolve-call-user-method
  [ctx target method-name arg-values]
  (let [resolver (requiring-resolve 'nex.compiler.jvm.runtime/call-compiled-user-method)
        compiled-state-slot (:compiled-state ctx)
        state (cond
                (instance? clojure.lang.IDeref compiled-state-slot) @compiled-state-slot
                (some? compiled-state-slot) compiled-state-slot
                :else nil)]
    (resolver state target method-name arg-values)))

(defn- reflected-field
  [^Class cls field-name]
  (reflect/field cls field-name))

(defn- composition-fields
  [^Class cls]
  (->> (.getDeclaredFields cls)
       (filter (fn [^Field field] (str/starts-with? (.getName field) "_parent_")))
       (map (fn [^Field field]
              (.setAccessible field true)
              field))))

(defn- deep-reflected-field
  [value field-name]
  (or (when-let [^Field field (reflected-field (.getClass value) field-name)]
        [value field])
      (some (fn [^Field parent-field]
              (when-let [parent-value (.get parent-field value)]
                (deep-reflected-field parent-value field-name)))
            (composition-fields (.getClass value)))))

(defn- compiled-object-field
  [value field-name]
  (when-let [[owner ^Field field] (deep-reflected-field value field-name)]
    [true (rt/reflected-field-value field owner)]))

(defn- compiled-object-field-set!
  [value field-name new-value]
  (when-let [[owner ^Field field] (deep-reflected-field value field-name)]
    (.set field owner (rt/nex->field-value (.getType field) new-value))
    true))

(defn- compiled-runtime-class-name
  "The Nex class VALUE is a compiled instance of, or nil. Only classes the
   compiler generated (package nex.file.* or nex.repl.*) qualify, so a Java
   object reached through interop (say a javax.sound.midi.Track) is not taken
   for a Nex object merely because its simple name matches a Nex class."
  [ctx value]
  (when (and value
             (let [n (.getName (.getClass value))]
               (or (str/starts-with? n "nex.file.")
                   (str/starts-with? n "nex.repl."))))
    (let [binary-name (.getName (.getClass value))
          simple-name (last (str/split binary-name #"\."))
          known-classes @(:classes ctx)]
      (cond
        (contains? known-classes simple-name)
        simple-name

        :else
        (when-let [[_ candidate] (re-matches #"(.+)_\d{4}" simple-name)]
          (when (contains? known-classes candidate)
            candidate))))))

(defn register-specialized-class
  "Register a specialized (type-realized) class in the context."
  [ctx class-def]
  (swap! (:specialized-classes ctx) assoc (:name class-def) class-def))

(defn lookup-specialized-class
  "Look up a specialized class definition by name."
  [ctx class-name]
  (get @(:specialized-classes ctx) class-name))

;;
;; Generic Class Specialization
;;

(defn specialized-class-name
  "Build a specialized class name like Box[Integer]."
  [base-name type-args]
  (str base-name "[" (clojure.string/join "," type-args) "]"))

(defn substitute-type
  "Replace type parameter strings with concrete types using type-map."
  [type-expr type-map]
  (cond
    (string? type-expr)
    (get type-map type-expr type-expr)

    (map? type-expr)
    (-> type-expr
        (update :base-type #(get type-map % %))
        (update :type-args (fn [args]
                             (when args
                               (mapv #(substitute-type % type-map) args)))))

    :else type-expr))

(defn substitute-in-body
  "Walk class body sections, substituting types using type-map."
  [body type-map]
  (mapv (fn [section]
          (cond
            (= (:type section) :feature-section)
            (update section :members
                    (fn [members]
                      (mapv (fn [member]
                              (case (:type member)
                                :field
                                (update member :field-type #(substitute-type % type-map))

                                :method
                                (-> member
                                    (update :params
                                            (fn [params]
                                              (when params
                                                (mapv #(update % :type (fn [t] (substitute-type t type-map)))
                                                      params))))
                                    (update :return-type
                                            (fn [rt] (when rt (substitute-type rt type-map)))))

                                member))
                            members)))

            (= (:type section) :constructors)
            (update section :constructors
                    (fn [ctors]
                      (mapv (fn [ctor]
                              (update ctor :params
                                      (fn [params]
                                        (when params
                                          (mapv #(update % :type (fn [t] (substitute-type t type-map)))
                                                params)))))
                            ctors)))

            :else section))
        body))

(defn specialize-class
  "Create a specialized version of a generic class with concrete type args."
  [generic-class-def type-args]
  (let [generic-params (:generic-params generic-class-def)
        type-map (into {} (map (fn [param arg]
                                 [(:name param) arg])
                               generic-params type-args))
        spec-name (specialized-class-name (:name generic-class-def) type-args)]
    (-> generic-class-def
        (assoc :name spec-name)
        (assoc :template-name (:name generic-class-def))
        ;; Kept for runtime type tests that name type arguments
        ;; (generic-value-type-args-compatible?).
        (assoc :type-args (vec type-args))
        (assoc :generic-params nil)
        (update :body #(substitute-in-body % type-map)))))

(def ^:dynamic *echo-output*
  "Whether `add-output` writes to the stream as well as recording.

   False only where a caller synthesizes a `print` to render a value rather than
   to emit program output — the REPL wraps a bare expression as `print(expr)`
   and formats the result itself (see `wrap-expression` in repl.clj)."
  true)

(defn add-output
  "Emit a line of program output and record it on the context.

   The write happens now, not when the program ends. `Console` writes straight
   to the stream, so buffering `print` until the end reordered a program's own
   output against itself — and a prompt written before a `read_line` appeared
   only after the read. Callers still read `(:output ctx)` to know what a run
   produced; they must not print it again."
  [ctx value]
  (when *echo-output*
    (rt/nex-console-println value))
  (swap! (:output ctx) conj value))

;;
;; Object Representation
;;

(defrecord NexObject [class-name fields closure-env])

(defn make-object
  "Create a new object instance."
  ([class-name field-values]
   (make-object class-name field-values nil))
  ([class-name field-values closure-env]
   (->NexObject class-name field-values closure-env)))

(defonce ^:private concurrent-executor
  (Executors/newCachedThreadPool))

(defn shutdown-runtime!
  "Release shared JVM runtime resources so short-lived tools and test runners can exit cleanly."
  []
  (.shutdown ^java.util.concurrent.ExecutorService concurrent-executor)
  (when-not (.awaitTermination ^java.util.concurrent.ExecutorService concurrent-executor 100 TimeUnit/MILLISECONDS)
    (.shutdownNow ^java.util.concurrent.ExecutorService concurrent-executor)))

(defn nex-object?
  "Check if a value is a Nex object instance."
  [v]
  (or (instance? NexObject v)
      (and (map? v) (contains? v :class-name) (contains? v :fields))))

(def channel-timeout-signal conc/channel-timeout-signal)
(def task-timeout-signal conc/task-timeout-signal)
(def current-time-ms conc/current-time-ms)
(def timeout-ms conc/timeout-ms)
(def channel-closed-signal conc/channel-closed-signal)
(def queue-empty conc/queue-empty)
(def queue-conj conc/queue-conj)
(def queue-pop conc/queue-pop)
(def make-task conc/make-task)
(def make-channel conc/make-channel)
(def task-await conc/task-await)
(def task-done? conc/task-done?)
(def await-all-tasks conc/await-all-tasks)
(def await-any-task conc/await-any-task)
(def task-cancel conc/task-cancel)
(def task-cancelled? conc/task-cancelled?)
(def queue-remove-first conc/queue-remove-first)
(def channel-send conc/channel-send)
(def channel-try-send conc/channel-try-send)
(def channel-receive conc/channel-receive)
(def channel-try-receive conc/channel-try-receive)
(def channel-close conc/channel-close)

(declare eval-node)
(declare get-all-fields get-default-field-value lookup-method-in-class alias-resolved-type)
(declare get-all-constants)
(declare eval-body-with-rescue)
(declare lookup-constructor)
(declare get-parent-classes)
(declare combine-assertions)
(declare get-type-name)

(defn- select-op-call
  [expr]
  (when (and (map? expr) (= :call (:type expr)))
    expr))

(defn- eval-select-target
  [ctx target]
  (let [target-name (when (string? target) target)
        class-target (when target-name (lookup-class-if-exists ctx target-name))]
    (if class-target
      nil
      (if target-name
        (env-lookup (:current-env ctx) target-name)
        (eval-node ctx target)))))

(defn- prepare-select-clause
  [ctx {:keys [expr alias body] :as clause}]
  (let [{:keys [target method args] :as call} (select-op-call expr)]
    {:method method
     :alias alias
     :body body
     :target (eval-select-target ctx target)
     :args (mapv #(eval-node ctx %) args)}))

(defn- execute-select-body
  [ctx body alias value]
  (let [body-ctx (if alias
                   (assoc ctx :current-env (doto (make-env (:current-env ctx))
                                             (env-define alias value)))
                   ctx)]
    (last (map #(eval-node body-ctx %) body))))

(defn- attempt-select-clause
  [{:keys [method target args] :as prepared}]
  (cond
    (and (= (:nex-builtin-type target) :Task)
         (= method "await"))
    (when (task-done? target)
      {:selected? true
       :value (task-await target)})

    (#{"receive" "try_receive"} method)
    (let [value (channel-try-receive target)]
      (when (some? value)
        {:selected? true :value value}))

    (#{"send" "try_send"} method)
    (when (channel-try-send target (first args))
      {:selected? true})

    :else nil))

(defn- sleep-select-step! []
  (Thread/sleep 1))

;;
;; Debugger Hooks
;;

(def ^:private debuggable-node-types
  #{:call :member-assign :assign :let :if :case :match :loop :raise :retry :assert :scoped-block})

(defn debuggable-node?
  "Whether this node should trigger debugger pause checks."
  [node]
  (and (map? node)
       (contains? debuggable-node-types (:type node))))

(defn maybe-debug-pause
  "Invoke optional debugger hook before executing a debuggable node."
  [ctx node]
  (when (and (debuggable-node? node) (:debug-hook ctx))
    ((:debug-hook ctx) ctx node)))

;;
;; Contract Checking
;;

;; Contract types
(def Precondition bi/Precondition)
(def Postcondition bi/Postcondition)
(def Loop-invariant bi/Loop-invariant)
(def Class-invariant bi/Class-invariant)
(def report-contract-violation bi/report-contract-violation)

(defn- routine-name
  "The routine a contract violation names (its :routine) for the routine
   METHOD of the class CLASS-NAME declares, METHOD-DEF its definition:
   \"Class.name\", the class without generic arguments (`Box`, not
   `Box[Integer]`, as compiled code names it); a free function's own name
   (its wrapper class's `callN` is not what the program wrote); nil for a
   closure's `callN`, which is named instead by the routine that made it
   (the :current-routine its :enclosing carries)."
  [class-name method-def method]
  (cond
    (:function-name method-def) (:function-name method-def)
    (nil? class-name) nil
    (str/starts-with? class-name "AnonymousFunction_") nil
    :else (let [i (str/index-of class-name "[")]
            (str (if i (subs class-name 0 i) class-name) "." method))))

(defn- ctx-routine
  "The routine CTX runs the code of (see routine-name), or nil outside any."
  [ctx]
  (:current-routine ctx))

;; A tool that runs code with a time limit (nex.check, nex.confirm) stops it
;; by interrupting its thread, in a context that is :interruptible?. The code
;; notices at the top of each loop and quantifier iteration and of each
;; routine call, so neither a loop nor a recursion outlives its time limit,
;; and a `rescue` lets everything through once it is interrupted
;; (eval-body-with-rescue).

(defn- stop-if-interrupted
  "Throw InterruptedException when CTX is :interruptible? and this thread
   was interrupted (see above)."
  [ctx]
  (when (and (:interruptible? ctx) (.isInterrupted (Thread/currentThread)))
    (throw (InterruptedException. "interrupted"))))

(defn- with-recursion-variant
  "Run F, the body of CALLABLE, a routine whose context is CTX: with its
   variant, if it has one, checked against the one its cycle has in force,
   and in force for the calls F makes (bi/variant-enter!). Every routine's
   body runs through here, so this is where a call stops once its thread is
   interrupted (stop-if-interrupted)."
  [ctx callable f]
  (stop-if-interrupted ctx)
  (if (and (:variant callable) (not (:skip-contracts? ctx)))
    (let [routine (ctx-routine ctx)
          value (eval-node ctx (:variant callable))
          prev (bi/variant-enter! (or (:cycle callable) routine) value routine)]
      (try (f) (finally (bi/variant-exit! prev))))
    (f)))

(defn check-assertions
  "Check a list of assertions. Throws exception if any fail.
   No-op when `:skip-contracts?` is set on ctx — require/ensure/invariant are
   the only contract kinds routed through here; bare `assert` has its own
   eval-node case and always runs (per spec: \"there is no mode that strips
   them\")."
  [ctx assertions contract-type]
  (when-not (:skip-contracts? ctx)
    (doseq [{:keys [label label-expr condition]} assertions]
      (let [result (eval-node ctx condition)]
        (when-not result
          (report-contract-violation contract-type
                                     (if label-expr (eval-node ctx label-expr) label)
                                     condition
                                     nil
                                     (ctx-routine ctx)))))))

(defn check-class-invariant
  "Check the class invariant for an object or class context."
  [ctx class-def]
  (letfn [(collect-invariants [class-def seen]
            (let [class-name (:name class-def)
                  already-seen? (and class-name (contains? seen class-name))
                  seen' (if class-name (conj seen class-name) seen)]
              (if already-seen?
                [[] seen]
                (let [[parent-invariants seen'']
                      (if-let [parents (get-parent-classes ctx class-def)]
                        (reduce (fn [[acc seen-so-far] {parent-class-def :class-def}]
                                  (let [[inv seen-next] (collect-invariants parent-class-def seen-so-far)]
                                    [(into acc inv) seen-next]))
                                [[] seen']
                                parents)
                        [[] seen'])
                      local-invariants (when (seq (:invariant class-def))
                                         [[class-name (:invariant class-def)]])]
                  [(into parent-invariants local-invariants) seen'']))))]
    ;; Each class's clauses run as code of that class, so a bare zero-argument
    ;; query in a clause (`total = sum`) resolves even when the check is made
    ;; from outside the class (at creation), and may name a private feature.
    (let [[groups _] (collect-invariants class-def #{})]
      (doseq [[class-name assertions] groups]
        (check-assertions (cond-> ctx class-name (assoc :current-class-name class-name))
                          assertions Class-invariant)))))

;;
;; Inheritance Support
;;

(defn get-parent-classes
  "Get the list of parent class definitions for a class. A parent naming an
   imported Java type (an interface implemented via `inherit`, per
   docs/proposals/java-interop.md) has no Nex-side class-def and is omitted:
   callers walking this list for fields/methods/constants/invariants
   correctly see only the Nex side of the inheritance chain."
  [ctx class-def]
  (when-let [parents (:parents class-def)]
    (vec (keep (fn [parent-info]
                 (when-let [parent-class (lookup-class-if-exists ctx (:parent parent-info))]
                   (assoc parent-info :class-def parent-class)))
               parents))))

;;
;; Repeated inheritance: an object holds one copy of an ancestor's fields for
;; every path to that ancestor (Definition §4.9). A copy is named by its
;; *path*: the parent names leading from the object's class to the class that
;; declares the field. The copy along the field's home path (the first one,
;; in `inherit` order) is stored under the field's own name, so an object
;; without a repeated ancestor looks as it always did; any other copy is
;; stored under `Right>Counter>count`. Code runs along a path too
;; (:current-path in ctx): the text of the class at that path, which sees the
;; fields through a *view* naming the copies on its own path.
;;

(defn- own-fields
  [class-def]
  (->> (:body class-def)
       (mapcat (fn [section]
                 (when (= (:type section) :feature-section)
                   (:members section))))
       (filter #(and (= (:type %) :field) (not (:constant? %))))))

(defn- own-field-names
  [class-def]
  (set (map :name (own-fields class-def))))

(defn- field-home
  "The path from CLASS-DEF to the class declaring field F, through the first
   parent that reaches it: [] when CLASS-DEF declares F, nil when it has no F."
  [ctx class-def f]
  (if (contains? (own-field-names class-def) f)
    []
    (some (fn [{:keys [parent] parent-def :class-def}]
            (when-let [home (field-home ctx parent-def f)]
              (into [parent] home)))
          (get-parent-classes ctx class-def))))

(defn- ancestor-path
  "The path from CLASS-DEF to its ancestor ANCESTOR, through the first parent
   that reaches it: [] for CLASS-DEF itself, nil for a class that is not one."
  [ctx class-def ancestor]
  (if (= (:name class-def) ancestor)
    []
    (some (fn [{:keys [parent] parent-def :class-def}]
            (when-let [path (ancestor-path ctx parent-def ancestor)]
              (into [parent] path)))
          (get-parent-classes ctx class-def))))

(defn- class-at-path
  [ctx class-def path]
  (if (seq path) (lookup-class ctx (peek path)) class-def))

(defn- field-storage-key
  "The key under which an object of class OBJ-CLASS stores the copy of field
   F that PATH leads to."
  [ctx obj-class path f]
  (if (= path (field-home ctx obj-class f))
    (keyword f)
    (keyword (str (str/join ">" path) ">" f))))

(defn- field-slots
  "[path field] for every copy of every field an object of CLASS-DEF holds."
  [ctx class-def]
  (concat (mapcat (fn [{:keys [parent] parent-def :class-def}]
                    (map (fn [[path field]] [(into [parent] path) field])
                         (field-slots ctx parent-def)))
                  (get-parent-classes ctx class-def))
          (map (fn [field] [[] field]) (own-fields class-def))))

(defn- of-classes
  "The value of (F) for K, something the program's classes alone decide:
   remembered in CTX until a class is defined, redefined or extended. (A
   class's own definition does not say what its ancestors are now.)"
  [ctx k f]
  (let [cache (:class-facts ctx)
        classes @(:classes ctx)
        known (let [c @cache] (when (identical? classes (:classes c)) (get (:facts c) k)))]
    (if known
      (first known)
      (let [v (f)]
        (swap! cache #(assoc-in (if (identical? classes (:classes %)) % {:classes classes})
                                [:facts k] [v]))
        v))))

(defn- initial-field-map
  "Every field copy of a new CLASS-DEF object, at its zero value."
  [ctx class-def]
  (let [layout (of-classes ctx [::layout class-def]
                           (fn []
                             (mapv (fn [[path field]]
                                     [(field-storage-key ctx class-def path (:name field))
                                      (:field-type field)])
                                   (field-slots ctx class-def))))]
    (reduce (fn [m [k field-type]]
              (assoc m k (get-default-field-value (alias-resolved-type ctx field-type))))
            {}
            layout)))

(defn- frame-view
  "How the text of the class PATH leads to, running on an object of class
   OBJ-CLASS, names the object's fields: field name -> storage key, for the
   names that do not simply mean the field's own key. Empty along the home
   path of every field, so for almost all code."
  [ctx obj-class path]
  (if (empty? path)
    {}
    (of-classes ctx [::view obj-class path]
                (fn []
                  (let [class-def (class-at-path ctx obj-class path)]
                    (into {}
                          (keep (fn [f]
                                  (let [k (field-storage-key ctx obj-class
                                                             (into path (field-home ctx class-def f))
                                                             f)]
                                    (when (not= k (keyword f)) [f k]))))
                          (distinct (map :name (get-all-fields ctx class-def)))))))))

(defn- env-name-for-key
  "The name a frame with VIEW binds the field copy stored at K under: the name
   its text uses, or, for a copy its text cannot name (another path's, or
   one its view hides), a name no identifier can spell."
  [view k]
  (or (some (fn [[f vk]] (when (= vk k) f)) view)
      (if (contains? view (name k)) (str ">" (name k)) (name k))))

(defn- bind-fields!
  [env fields view]
  (doseq [[k v] fields]
    (env-define env (env-name-for-key view k) v)))

(defn- read-fields
  "FIELDS with each copy's value read back from ENV, as a frame with VIEW
   bound them (bind-fields!)."
  [env fields view]
  (reduce (fn [m [k _]]
            (let [v (try (env-lookup env (env-name-for-key view k))
                         (catch Exception _ ::not-found))]
              (if (= v ::not-found) m (assoc m k v))))
          fields
          fields))

(defn- sync-fields!
  "Set the bindings of a frame with VIEW to FIELDS' values, for the copies
   whose value differs from BEFORE (every copy when BEFORE is nil)."
  [env fields view before]
  (doseq [[k v] fields
          :when (or (nil? before) (not= v (get before k)))]
    (try (env-set! env (env-name-for-key view k) v)
         (catch Exception _))))

(defn- self-call-base
  "Where an unqualified or `this.` call of METHOD/ARITY, made by code running
   along the current path, is looked up: [class-name path-to-it]. An override
   between the object's own class and the running code wins, the outermost
   first; with none, the call stays on the running code's own path."
  [ctx obj-class method arity]
  (let [path (or (:current-path ctx) [])]
    (or (some (fn [i]
                (let [prefix (subvec path 0 i)
                      class-def (class-at-path ctx obj-class prefix)]
                  (when (lookup-method-in-class class-def method arity)
                    [(:name class-def) prefix])))
              (range (count path)))
        [(:name (class-at-path ctx obj-class path)) path])))

(defn- class-paths
  "[path class-def] for every path from CLASS-DEF to one of its ancestors,
   CLASS-DEF itself at []. An ancestor reached twice is listed twice."
  [ctx class-def]
  (cons [[] class-def]
        (mapcat (fn [{:keys [parent] parent-def :class-def}]
                  (map (fn [[path cd]] [(into [parent] path) cd])
                       (class-paths ctx parent-def)))
                (get-parent-classes ctx class-def))))

(defn- object-view
  "Where METHOD/ARITY (a field: arity 0) is looked up on an object of class
   CLASS-DEF used as a RECEIVER-CLASS, the class the type checker found for
   the receiver (nex.clashes/annotate): the path to one part of the object,
   when the name is ambiguous on its class, else nil, for the whole object."
  [ctx class-def method arity receiver-class]
  (when (and receiver-class (:parents class-def))
    (of-classes ctx [::part (:name class-def) method arity receiver-class]
                (fn []
                  (let [lookup #(lookup-class-if-exists ctx %)
                        identity-of (fn [n]
                                      (let [n (first (str/split (str n) #"\[" 2)) ; `Box[Integer]`
                                            cd (lookup n)]
                                        (or (:qualified-name cd) (:name cd) n)))
                        target (identity-of receiver-class)]
                    (clashes/view-path lookup #(= (identity-of %1) (identity-of %2))
                                       (:name class-def) target [method arity]))))))

(def ^:dynamic *validating-invariant*
  "True while an invariant is being checked. Calls an invariant clause makes
   check no invariant themselves, so a clause may call a query qualified
   (`this.q`) without recursing, as in the compiled runtime."
  false)

(declare check-object-invariant*)

(defn check-object-invariant
  "Check CLASS-DEF's invariant on OBJ. Every clause is checked on the copies
   along each field's home path, as check-class-invariant does; then an
   ancestor reached along another path, whose copy of its fields is a
   different one, has its own clauses checked again on that copy. A clause
   may call the object's queries, so OBJ is the current object meanwhile.
   ROUTINE names the routine (\"Class.name\") the check is for, on its entry
   or exit, or is nil when there is none (`create C` with no constructor);
   ON-ENTRY-OF names it too when this is the check on entry to a qualified
   call. A violation reports both (see bi/on-entry-data)."
  ([ctx class-def obj routine] (check-object-invariant ctx class-def obj routine nil))
  ([ctx class-def obj routine on-entry-of]
   (when-not *validating-invariant*
     (let [^objects st (.get ^ThreadLocal bi/invariant-check-state)
           outer-entry (aget st 1)
           outer-routine (aget st 2)]
       (aset st 1 on-entry-of)
       (aset st 2 routine)
       (try
         (binding [*validating-invariant* true]
           (check-object-invariant* ctx class-def obj))
         (finally
           (aset st 1 outer-entry)
           (aset st 2 outer-routine)))))))

(defn- check-object-invariant*
  [ctx class-def obj]
  (let [fields (:fields obj)
        inv-ctx (-> ctx
                    (assoc :current-object obj)
                    ;; An invariant's clauses belong to no routine.
                    (dissoc :current-target :caller-env :param-names :modified-fields :in-constructor?
                            :current-routine))]
    (let [env (make-env (:current-env ctx))]
      (bind-fields! env fields {})
      (check-class-invariant (assoc inv-ctx :current-env env :current-path [] :current-view {})
                             class-def))
    (doseq [[path ancestor] (rest (class-paths ctx class-def))
            :when (seq (:invariant ancestor))
            :let [view (frame-view ctx class-def path)]
            :when (seq view)]
      (let [env (make-env (:current-env ctx))]
        (bind-fields! env fields view)
        (check-assertions (assoc inv-ctx :current-env env :current-path path :current-view view
                                 :current-class-name (:name ancestor))
                          (:invariant ancestor) Class-invariant)))))

(defn feature-members
  "Return feature members with section visibility copied onto each member."
  [class-def]
  (mapcat (fn [section]
            (when (= (:type section) :feature-section)
              (map #(if (:visibility %)
                      %
                      (assoc % :visibility (:visibility section)))
                   (:members section))))
          (:body class-def)))

(defn public-member?
  [member]
  (not= :private (-> member :visibility :type)))

(defn- member-visible?
  [member declaring-class-name caller-class-name]
  (or (= caller-class-name declaring-class-name)
      (public-member? member)))

(defn get-all-constants
  "Collect accessible constants for a class:
   inherited public constants first, then local constants."
  [ctx class-def]
  (let [parent-constants (when-let [parents (get-parent-classes ctx class-def)]
                           (mapcat (fn [{:keys [class-def]}]
                                     (filter public-member?
                                             (get-all-constants ctx class-def)))
                                   parents))
        local-constants (->> (feature-members class-def)
                             (filter #(and (= (:type %) :field)
                                           (:constant? %)))
                             (map #(assoc % :declaring-class class-def)))
        merged (reduce (fn [m constant]
                         (assoc m (:name constant) constant))
                       {}
                       (concat parent-constants local-constants))]
    (vals merged)))

(defn lookup-class-constant
  "Look up a constant on a class and its parent chain.
   Local constants always apply; inherited constants must be public."
  [ctx class-def constant-name]
  (let [local-constant (some (fn [member]
                               (when (and (= (:type member) :field)
                                          (:constant? member)
                                          (= (:name member) constant-name))
                                 (assoc member :declaring-class class-def)))
                             (feature-members class-def))]
    (or local-constant
        (when-let [parents (get-parent-classes ctx class-def)]
          (some (fn [{:keys [class-def]}]
                  (some (fn [member]
                          (when (and (public-member? member)
                                     (= (:name member) constant-name))
                            member))
                        (get-all-constants ctx class-def)))
                parents)))))

(defn lookup-method-in-class
  "Look up a method in a specific class (without searching parents)."
  [class-def method-name arg-count]
  (->> (feature-members class-def)
       (filter #(= (:type %) :method))
       (filter #(= (:name %) method-name))
       (filter #(or (nil? arg-count)
                    (= (count (or (:params %) [])) arg-count)))
       first))

(defn- collect-inherited-method-contract-sources
  "Every ancestor declaration of METHOD-NAME/ARG-COUNT whose contract the
   routine inherits, ancestors first, each once. `:seed?` marks a declaration
   that overrides nothing: the routine's first declaration on that path."
  [ctx class-def method-name arg-count caller-class-name]
  (letfn [;; SEEN maps each class already walked to whether it, or an ancestor
          ;; of it, declares the routine -- so a class reached a second time
          ;; (a diamond) still tells its heir it is not a seed.
          (collect [cls seen]
            (let [class-name (:name cls)]
              (if (and class-name (contains? seen class-name))
                [[] seen (get seen class-name)]
                (let [[parent-sources seen' parents-declare?]
                      (reduce (fn [[acc seen-so-far declares?] {parent-class-def :class-def}]
                                (let [[sources seen-next found?] (collect parent-class-def seen-so-far)]
                                  [(into acc sources) seen-next (or declares? found?)]))
                              [[] seen false]
                              (get-parent-classes ctx cls))
                      local-method (lookup-method-in-class cls method-name arg-count)
                      local-source (when (and local-method
                                              (member-visible? local-method class-name caller-class-name))
                                     [{:method local-method
                                       :source-class cls
                                       :seed? (not parents-declare?)}])
                      declares? (boolean (or parents-declare? local-source))]
                  [(vec (concat parent-sources local-source))
                   (if class-name (assoc seen' class-name declares?) seen')
                   declares?]))))]
    (first (reduce (fn [[acc seen] {parent-class-def :class-def}]
                     (let [[sources seen'] (collect parent-class-def seen)]
                       [(into acc sources) seen']))
                   [[] {}]
                   (get-parent-classes ctx class-def)))))

(defn lookup-method-with-inheritance
  "Look up a method in a class, searching parent classes if needed."
  ([ctx class-def method-name arg-count]
   (lookup-method-with-inheritance ctx class-def method-name arg-count nil))
  ([ctx class-def method-name arg-count caller-class-name]
   (let [method (lookup-method-in-class class-def method-name arg-count)
         accessible? (and method
                          (member-visible? method (:name class-def) caller-class-name))]
     (if accessible?
       (let [inherited-sources (collect-inherited-method-contract-sources ctx
                                                                          class-def
                                                                          method-name
                                                                          arg-count
                                                                          caller-class-name)
             ;; Inherited assertions read this routine's parameter names.
             ;; Preconditions are OR-ed, postconditions AND-ed; a first
             ;; declaration with no `require` admits every call.
             renamed (fn [k {source :method}]
                       (contracts/rename-params (get source k) (:params source) (:params method)))
             effective-require (when-not (some (fn [{:keys [seed?] source :method}]
                                                 (and seed? (empty? (:require source))))
                                               inherited-sources)
                                 (contracts/combine-precondition-groups
                                  (mapv (partial renamed :require) inherited-sources)
                                  (:require method)))
             effective-ensure (vec (concat (mapcat (partial renamed :ensure) inherited-sources)
                                           (or (:ensure method) [])))]
         {:method method
          :source-class class-def
          ;; The path from the class looked in to SOURCE-CLASS.
          :path []
          :effective-require effective-require
          :effective-ensure effective-ensure})
       (when-let [parents (get-parent-classes ctx class-def)]
         (some (fn [parent-info]
                 (some-> (lookup-method-with-inheritance ctx
                                                         (:class-def parent-info)
                                                         method-name
                                                         arg-count
                                                         caller-class-name)
                         (update :path #(into [(:parent parent-info)] %))))
               parents))))))

(defn- lookup-field-with-inheritance
  [ctx class-def field-name caller-class-name]
  (let [local-field (some (fn [member]
                            (when (and (= (:type member) :field)
                                       (not (:constant? member))
                                       (= (:name member) field-name)
                                       (member-visible? member (:name class-def) caller-class-name))
                              (assoc member :declaring-class (:name class-def))))
                          (feature-members class-def))]
    (or local-field
        (when-let [parents (get-parent-classes ctx class-def)]
          (some (fn [{:keys [class-def]}]
                  (lookup-field-with-inheritance ctx class-def field-name caller-class-name))
                parents)))))

(defn- lookup-field-with-inheritance-any-visibility
  [ctx class-def field-name]
  (let [local-field (some (fn [member]
                            (when (and (= (:type member) :field)
                                       (not (:constant? member))
                                       (= (:name member) field-name))
                              (assoc member :declaring-class (:name class-def))))
                          (feature-members class-def))]
    (or local-field
        (when-let [parents (get-parent-classes ctx class-def)]
          (some (fn [{:keys [class-def]}]
                  (lookup-field-with-inheritance-any-visibility ctx class-def field-name))
                parents)))))

(defn- field-write-error-message
  [field-name declaring-class]
  (str "Cannot assign to field " field-name
       " outside of class " declaring-class))

(defn- ensure-callable-defined!
  [callable]
  (when (:declaration-only? callable)
    (throw (ex-info (str "Function or method declared but not defined: " (:name callable))
                    {:name (:name callable)
                     :declaration-only? true}))))

(defn is-parent?
  "Check if parent-name appears in the parent chain of class-name."
  [ctx class-name parent-name]
  (letfn [(parent? [current seen]
            (when (and current (not (contains? seen current)))
              (when-let [class-def (lookup-class-if-exists ctx current)]
                (when-let [parents (:parents class-def)]
                  (let [seen' (conj seen current)]
                    (or (some #(= (:parent %) parent-name) parents)
                        (some #(parent? (:parent %) seen') parents)))))))]
    (parent? class-name #{})))

(def runtime-type-name bi/runtime-type-name)

(def numeric-subtype-runtime? typeinfo/numeric-subtype-runtime?)
(def cursor-subtype-runtime? typeinfo/cursor-subtype-runtime?)

(def runtime-type-is? bi/runtime-type-is?)

(defn- convert-compatible-runtime? [ctx runtime-type target-type]
  (typeinfo/convert-compatible-runtime? is-parent? ctx runtime-type target-type))

(defn eval-class-constant
  "Evaluate a class constant value with inherited constant bindings available."
  ([ctx class-def constant-name]
   (eval-class-constant ctx class-def constant-name (or (:constant-visiting ctx) #{})))
  ([ctx class-def constant-name visiting]
   (let [visit-key [(:name class-def) constant-name]]
     (when (contains? visiting visit-key)
       (throw (ex-info (str "Cyclic constant definition: " (:name class-def) "." constant-name)
                       {:class-name (:name class-def)
                        :constant constant-name})))
     (let [constant (lookup-class-constant ctx class-def constant-name)]
       (when-not constant
         (throw (ex-info (str "Undefined constant: " (:name class-def) "." constant-name)
                         {:class-name (:name class-def)
                          :constant constant-name})))
       (let [source-class (:declaring-class constant class-def)
              ;; :qualified-name over bare :name when present (register-qualified-classes!
              ;; stamps it onto every interned class's registration, alias or
              ;; not — docs/proposals/namespaces.md, Phase 3): two different
              ;; interned classes sharing a bare name would otherwise share
              ;; one cache entry for a same-named constant, each seeing
              ;; whichever one happened to evaluate and cache first.
             cache-key [(or (:qualified-name source-class) (:name source-class)) constant-name]
             cache (:constant-cache ctx)]
          ;; A class constant denotes one canonical value for the whole run, so
          ;; evaluate its initializer once and intern the result. Without this an
          ;; object-valued constant would allocate a fresh instance per read
          ;; (`C.K == C.K` would be false); the compiled backend interns via a
          ;; write-once static field, and this matches it.
         (if (and cache (contains? @cache cache-key))
           (get @cache cache-key)
           (let [const-env (make-env (:globals ctx))
                 next-visiting (conj visiting visit-key)
                 eval-ctx (assoc ctx
                                 :current-env const-env
                                 :current-class-name (:name source-class)
                                 :constant-visiting next-visiting)
                 value (eval-node eval-ctx (:value constant))]
             (when cache (swap! cache assoc cache-key value))
             value)))))))

(defn bind-class-constants!
  "Bind all constants visible from class-def into env. Constants of a class that is
   currently mid-evaluation (some constant of it is in `:constant-visiting`) are
   left unbound rather than forced: an enum-style constant whose initializer is
   `create Variant.make()` constructs a subclass of the constant's own class, and
   construction re-binds the inherited constants — forcing them here would re-enter
   the in-flight constant (a false self-cycle). Skipped constants stay resolvable
   on demand via the identifier path (which memoizes), and genuine constant-to-
   constant cycles are still caught in eval-class-constant's reference path."
  [ctx env class-def]
  (let [visiting (or (:constant-visiting ctx) #{})
        in-flight-classes (into #{} (map first) visiting)]
    (doseq [constant (get-all-constants ctx class-def)]
      (let [decl (:declaring-class constant class-def)]
        (when-not (contains? in-flight-classes (:name decl))
          (env-define env
                      (:name constant)
                      (eval-class-constant ctx decl (:name constant))))))))

(defn combine-assertions
  "Combine assertions from parent and child methods (for contracts)."
  [parent-assertions child-assertions]
  (vec (concat (or parent-assertions []) (or child-assertions []))))

(def nex-format-value bi/nex-format-value)
(def nex-clone-value bi/nex-clone-value)
(def nex-map-entry-match? bi/nex-map-entry-match?)
(def nex-deep-equals? bi/nex-deep-equals?)
(def nex-structural-hash bi/nex-structural-hash)
(def builtin-scalar-value? bi/builtin-scalar-value?)
(def membership-equals? bi/membership-equals?)
(def nex-array-contains-value? bi/nex-array-contains-value?)
(def nex-array-index-of-value bi/nex-array-index-of-value)
(def nex-map-contains-key-value? bi/nex-map-contains-key-value?)
(def nex-set-contains-value? bi/nex-set-contains-value?)
(def sortable-builtin-scalar-value? bi/sortable-builtin-scalar-value?)
(def nex-value-compare bi/nex-value-compare)
(def nex-array-sort-with-ctx bi/nex-array-sort-with-ctx)
(def make-min-heap bi/make-min-heap)
(def make-atomic-integer bi/make-atomic-integer)
(def make-atomic-integer64 bi/make-atomic-integer64)
(def make-atomic-boolean bi/make-atomic-boolean)
(def make-atomic-reference bi/make-atomic-reference)
(def deep-equals-runtime? bi/deep-equals-runtime?)
(def atomic-reference-cas! bi/atomic-reference-cas!)
(def heap-compare bi/heap-compare)
(def heap-sift-up bi/heap-sift-up)
(def heap-sift-down bi/heap-sift-down)
(def heap-insert! bi/heap-insert!)
(def heap-peek bi/heap-peek)
(def heap-extract-min! bi/heap-extract-min!)
(def nex-display-value bi/nex-display-value)

(declare print-output-value)

;;
;; Built-in Functions
;;

(def builtins bi/builtins)

;;
;; Operator Implementations
;;

(def nex-ordering-compare bi/nex-ordering-compare)

(defn- scalar-identity-value?
  [v]
  (or (nil? v)
      (rt/nex-string? v)
      (nex-numeric? v)
      (boolean? v)
      (rt/nex-char? v)))

(defn- nex-identity-equals?
  [a b]
  (cond
    (and (nex-numeric? a) (nex-numeric? b))
    (nex-numeric-equals? a b)

    (and (scalar-identity-value? a)
         (scalar-identity-value? b))
    (= a b)

    :else
    (identical? a b)))

(defn apply-binary-op
  "Apply a binary operator to two values."
  [op left right]
  (if (contains? #{"+" "-" "*" "/" "^" "%"} op)
    ;; Arithmetic dispatches on representation; see rt/nex-arithmetic, which
    ;; the compiled backend shares for operands it can't type statically.
    ;; Comparison and equality keep a Byte/Integer16/Integer32's tag (they
    ;; are same-type only).
    (rt/nex-arithmetic op left right)
   (case op
    ;; Structural, not host, equality: the portable map is a record wrapping an
    ;; atom, so Clojure's `=` compares that atom by identity and two equal maps
    ;; never compared equal — including a map nested inside an array. Objects
    ;; never reach here; `=` on them honours an `equals` override higher up.
    "=" (if (and (nex-numeric? left) (nex-numeric? right))
          (nex-numeric-equals? left right)
          (nex-deep-equals? left right))
    "/=" (not (if (and (nex-numeric? left) (nex-numeric? right))
                (nex-numeric-equals? left right)
                (nex-deep-equals? left right)))
    "==" (nex-identity-equals? left right)
    "!=" (not (nex-identity-equals? left right))
    ;; Numeric ordering takes the IEEE-correct fast path: a 3-way compare cannot
    ;; express NaN-unordered (spec §B.3 — every ordering against NaN is false).
    "<" (if (and (nex-numeric? left) (nex-numeric? right))
          (nex-numeric-lt left right)
          (neg? (nex-ordering-compare left right)))
    "<=" (if (and (nex-numeric? left) (nex-numeric? right))
           (nex-numeric-lte left right)
           (not (pos? (nex-ordering-compare left right))))
    ">" (if (and (nex-numeric? left) (nex-numeric? right))
          (nex-numeric-gt left right)
          (pos? (nex-ordering-compare left right)))
    ">=" (if (and (nex-numeric? left) (nex-numeric? right))
           (nex-numeric-gte left right)
           (not (neg? (nex-ordering-compare left right))))
    "and" (and left right)
    "or" (or left right)
    "implies" (or (not left) right)
    (throw (ex-info (str "Unknown binary operator: " op)
                    {:operator op})))))

(def concat-string-value bi/concat-string-value)

(defn object-equals-override
  "If `a` and `b` are both Nex objects and `a`'s class (or an ancestor) overrides
   the `equals` feature, invoke it and return its boolean result. Returns nil to
   signal \"no override\" — callers then fall back to structural comparison. A nil
   `ctx` (no evaluation context available) also yields nil."
  [ctx a b]
  (when (and ctx (nex-object? a) (nex-object? b))
    (let [class-def (lookup-class ctx (:class-name a))
          override (and class-def
                        (lookup-method-with-inheritance ctx class-def "equals" 1))]
      (when override
        (boolean (eval-node ctx {:type :call
                                 :target {:type :literal :value a}
                                 :method "equals"
                                 :args [{:type :literal :value b}]}))))))

(defn object-hash-override
  "If `v` is a Nex object whose class (or an ancestor) overrides the `hash`
   feature, invoke it and return its hash as a host number for bucketing. Returns
   nil for \"no override\" (caller uses the structural hash) or when ctx is nil."
  [ctx v]
  (when (and ctx (nex-object? v))
    (let [class-def (lookup-class ctx (:class-name v))
          override (and class-def
                        (lookup-method-with-inheritance ctx class-def "hash" 0))]
      (when override
        (nex-int->number
         (eval-node ctx {:type :call
                         :target {:type :literal :value v}
                         :method "hash"
                         :args []}))))))

(defn operator-alias-target
  "The name of the feature that `v`'s class (or an ancestor) binds to `operator`
   with an `alias` clause, or nil. Only objects can carry aliases, so a numeric
   operand never reaches this."
  [ctx v operator]
  (when (and ctx (nex-object? v))
    (letfn [(search [class-def seen]
              (when (and class-def (not (contains? seen (:name class-def))))
                (or (->> (feature-members class-def)
                         (filter #(and (= (:type %) :method)
                                       (= (:alias %) operator)
                                       (= 1 (count (or (:params %) [])))))
                         first
                         :name)
                    (some (fn [{:keys [parent]}]
                            (search (lookup-class-if-exists ctx parent)
                                    (conj seen (:name class-def))))
                          (:parents class-def)))))]
      (search (lookup-class ctx (:class-name v)) #{}))))

(defn object-defines-compare?
  "True when `v` is an object whose class (or an ancestor) provides a
   single-argument `compare` — i.e. it participates in Comparable. Ordering
   operators dispatch through that `compare` rather than falling back to
   structural (printed-form) ordering."
  [ctx v]
  (boolean
   (and ctx (nex-object? v)
        (when-let [class-def (lookup-class-if-exists ctx (:class-name v))]
          (lookup-method-with-inheritance ctx class-def "compare" 1)))))

(defn value-equality-fn
  "Equality over Nex values bound into the runtime collections for the dynamic
   extent of a program run: a class's `equals` override when present, structural
   comparison otherwise."
  [ctx]
  (fn [a b]
    (let [overridden (object-equals-override ctx a b)]
      (if (some? overridden) overridden (nex-deep-equals? a b)))))

(defn value-hash-fn
  "Hash over Nex values consistent with value-equality-fn: a class's `hash`
   override when present, structural hash otherwise."
  [ctx]
  (fn [v]
    (or (object-hash-override ctx v)
        (nex-structural-hash v))))

(defn with-value-semantics*
  "Run `thunk` with Set/Map element equality and hashing bound to the Nex value
   semantics for `ctx` (honouring `equals`/`hash` overrides). Outside this extent
   the collections fall back to host structural equality, which is still correct
   for any value without an override."
  [ctx thunk]
  (binding [rt/*value-equals* (value-equality-fn ctx)
            rt/*value-hash* (value-hash-fn ctx)]
    (thunk)))

(defn- nex-objects-equal?
  "Value equality for `=` / `/=` when at least one operand is a Nex object.
   Two objects are equal when the (possibly inherited) `equals` feature says so;
   if no class on the hierarchy overrides `equals`, fall back to structural,
   field-by-field comparison (the same engine `=` used historically). An object
   is never equal to a non-object value, including void."
  [ctx a b]
  (cond
    (identical? a b) true
    (not (and (nex-object? a) (nex-object? b))) false
    :else
    (let [overridden (object-equals-override ctx a b)]
      (if (some? overridden) overridden (nex-deep-equals? a b)))))

(def print-output-value bi/print-output-value)

(defn apply-unary-op
  "Apply a unary operator to a value."
  [op value]
  (case op
    "-" (rt/nex-negate value)
    "not" (not value)
    (throw (ex-info (str "Unknown unary operator: " op)
                    {:operator op}))))

(defn alias-resolved-type
  "TYPE with any `declare type` alias it names replaced by what the alias
   stands for (following chains), so that, say, a routine returning
   `Vector = Array[Real]` starts with an empty array, as one returning
   `Array[Real]` does. A detachable type is left as it is: its default is nil
   whatever it names."
  [ctx type]
  (let [aliases (some-> (:type-aliases ctx) deref)]
    (loop [t type seen #{}]
      (let [alias-name (cond (string? t) t
                             (and (map? t) (not (:detachable t))) (:base-type t))
            body (when (and alias-name (not (contains? seen alias-name)))
                   (get aliases alias-name))]
        (if body
          (recur body (conj seen alias-name))
          t)))))

(defn get-default-field-value
  "Get default value for a field type"
  [field-type]
  (cond
    ;; A detachable field (`?T`) always defaults to nil, regardless of T's
    ;; own default — matches the JVM backend's field/result init.
    (and (map? field-type) (:detachable field-type))
    nil

    ;; Handle parameterized types
    (map? field-type)
    (case (:base-type field-type)
      "Array" (nex-array)
      "Map" (nex-map)
      "Set" (nex-set)
      "Min_Heap" (make-min-heap nil)
      nil)

    ;; Handle simple types
    (string? field-type)
    (case field-type
      "Integer" (->nex-integer 0)
      "Byte" (rt/->nex-byte 0)
      "Integer16" (rt/->nex-int16 0)
      "Integer32" (rt/->nex-int32 0)
      "Real" 0.0
      "Char" (rt/make-char 0)
      "Boolean" false
      "String" ""
      "Min_Heap" (make-min-heap nil)
      "Console" {:nex-builtin-type :Console}
      "Process" (nex-process-self)
      "Program" (rt/nex-program)
      "Task" nil
      "Channel" nil
      nil)

    :else nil))

;;
;; Built-in Type Methods
;;

(def builtin-type-methods bi/builtin-type-methods)
(def builtin-type-method-return-type bi/builtin-type-method-return-type)
(def get-type-name bi/get-type-name)
(declare invoke-nex-object-call)

(def ^:private comparable-builtin-types
  #{"Integer" "Byte" "Integer16" "Integer32" "Real" "Char" "String"})

(defn- builtin-extension-function
  "The function object implementing METHOD of ARITY for VALUE, added by an
   `extend` block of a built-in type (see nex.extend/builtin-extension-functions):
   of VALUE's own built-in type, else of Comparable when VALUE is comparable,
   else of Any. nil when there is none."
  [ctx value method arity]
  (when-let [table (some-> (:builtin-extension-fns ctx) deref not-empty)]
    (let [object-class (when (nex-object? value) (:class-name value))
          type-name (when-not object-class (some-> (bi/get-type-name value) name))
          comparable? (if object-class
                        (is-parent? ctx object-class "Comparable")
                        (contains? comparable-builtin-types type-name))
          java? (and (nil? object-class) (nil? type-name) (some? value))
          fn-node (or (when type-name (get table [type-name method arity]))
                      ;; A Java object: the extension of the nearest of its
                      ;; classes and interfaces that has one.
                      (when java?
                        (some #(get table [(.getName ^Class %) method arity])
                              (extend/java-supertypes (class value))))
                      (when comparable? (get table ["Comparable" method arity]))
                      (get table ["Any" method arity]))]
      (when fn-node
        (env-lookup (:globals ctx) (:name fn-node))))))

(defn call-builtin-method
  "Call METHOD on VALUE, a built-in value: one of its type's own features,
   or one an extension added."
  ([target value method args]
   (bi/call-builtin-method target value method args))
  ([ctx target value method args]
   (if-let [f (and ctx (builtin-extension-function ctx value method (count args)))]
     (invoke-nex-object-call ctx nil nil (str "call" (inc (count args))) f true
                             (into [value] args))
     (bi/call-builtin-method ctx target value method args))))
;;
;; Node Evaluators
;;

(defmacro ^:private noting-failure
  "BODY's value. When CTX has :on-failure, a throwable BODY raises is first
   passed to it, as (on-failure WHAT NODE EXTRA throwable), and then thrown
   on. `nex verify` runs routines with it, to tell exactly where a failure
   happened: WHAT is :operation (an arithmetic operator NODE raised), :loop
   (a check of the loop NODE's invariant, EXTRA being :entry or :kept, or of
   its variant, EXTRA :variant) or :call (the call or `create` NODE). An
   enclosing node sees the same throwable after an inner one."
  [ctx what node extra & body]
  `(if-let [on-failure# (:on-failure ~ctx)]
     (try ~@body
          (catch Throwable t#
            (on-failure# ~what ~node ~extra t#)
            (throw t#)))
     (do ~@body)))

;; ---------------------------------------------------------------------------
;; Exact arithmetic in contracts (nex.exact)
;;
;; A marked node evaluates the operands it is aware of with eval-operand,
;; which lets them give an Integer too large for a Long (a BigInteger). Any
;; other evaluation of a marked node narrows its value (rt/exact-narrow):
;; that is where the value is used as an Integer.

(def ^:private ^:dynamic *exact-operand*
  "The node an aware parent is evaluating with eval-operand, which may give
   an exact value; nil elsewhere."
  nil)

(defn- eval-operand
  "NODE's value, which may be an Integer too large for a Long when NODE is a
   marked node: its parent is aware of exact values (nex.exact)."
  [ctx node]
  (binding [*exact-operand* node]
    (eval-node ctx node)))

(defn- exact-result
  "V, the exact value of the marked NODE: as it is when BIG-OK?, NODE's
   parent being aware of exact values, else narrowed to an Integer."
  [ctx node big-ok? v]
  (if big-ok?
    v
    (noting-failure ctx :operation node nil (rt/exact-narrow v))))

(defmulti eval-node
  "Evaluate an AST node in the given context."
  (fn [ctx node]
    (cond
      (map? node) (:type node)
      :else :literal)))

;; Static intern resolution lives in nex.intern (shared with the typechecker
;; entry points and the compiled backend); the interpreter's runtime `intern`
;; reuses its file lookup, parsing and name qualification.
(def find-intern-file intern/find-intern-file)
(def ^:private parse-interned-file intern/parse-interned-file)
(def ^:private qualify-name intern/qualify-name)

(defn- register-qualified-classes!
  "Also register each of file-ast's own directly-declared classes under its
      qualified key (path-joined with the bare name, e.g. \"finance.Account\"
      for `intern finance/Account\" — see qualify-name), mirroring
      resolve-interned*'s :qualified-name stamping for static analysis, but
      for the interpreter's own runtime (:classes ctx) registry. This is what
      lets a qualified reference (`finance/Account`, walked to the string
      \"finance.Account\" — docs/proposals/namespaces.md, Phase 3) construct a
      real object under --interpret, or on the compiled backend's
      LinkageError fallback, exactly as it does for the ordinary bare name.
      A class transitively interned BY file-ast (not declared in it) is not
      re-processed here: eval-node already ran file-ast's own :interns before
      reaching this call, each through its own recursive process-intern,
      which already qualified it under its own path. Unpathed (bare)
      interns leave qualify-name a no-op (qn = name), so this is a silent
      no-op for the vast majority of intern statements, matching the static
      side's design exactly.

      Also stamps :qualified-name onto the bare registration itself (without
      renaming its :name) — eval-node's own :class handling registered it
      under the bare key just above, with no such marker. A class reached
      only that way, or via an `intern ... as` alias copied from it
      (process-intern, below, snapshots whatever is under the bare key at
      alias-assignment time), otherwise carries no way to tell it apart from
      a same-bare-named class from a *different* interned module — which is
      exactly what eval-class-constant's cache-key needs to avoid conflating
      two classes' constants under one cache entry just because they share a
      bare name (docs/proposals/namespaces.md, Phase 3)."
  [ctx path direct-classes]
  (doseq [{:keys [name] :as class-def} direct-classes]
    (let [qn (qualify-name path name)]
      (when (not= qn name)
        (register-class ctx (assoc class-def :name qn :qualified-name qn))
        (when (get @(:classes ctx) name)
          (swap! (:classes ctx) update name assoc :qualified-name qn))))))

(defn process-intern
  "Load and interpret an external file, bringing its classes and functions
   into scope, and register the class it is named for under ALIAS, if it
   declares one. A file need not declare a class of its own name: one that
   only holds functions, or classes named otherwise, is interned all the
   same, as the compiled backend does."
  [ctx {:keys [path class-name alias]}]
  (let [file-path (find-intern-file ctx path class-name)
           ;; Load and parse the external file
        file-content (slurp file-path)
        ;; Its `extend` blocks carry the file, as nex.intern/resolve-interned*
        ;; stamps them, so the same extension reached both ways (the REPL
        ;; type-checks a module the interpreter has loaded) is one extension.
        file-ast (update (parse-interned-file file-path file-content) :extensions
                         (fn [exts]
                           (let [canonical (.getCanonicalPath (clojure.java.io/file file-path))]
                             (mapv #(assoc % :source-file canonical) exts))))
           ;; Interpret the file under ITS OWN :debug-source, not the
           ;; caller's — intern-search-roots (see its docstring) resolves a
           ;; NESTED intern relative to :debug-source's directory, so a bare
           ;; `intern Line_Item` inside this just-loaded file must see
           ;; FILE-PATH's own directory, not wherever the file that interned
           ;; *this* one happened to live. ctx's mutable state (:classes,
           ;; :output, ...) is all atoms, so assoc-ing a new :debug-source
           ;; here shares every one of them unchanged — only the source-path
           ;; bookkeeping differs for the duration of this nested eval.
           ;; Without this, every nested intern resolved relative to the
           ;; ENTRY script's directory instead, however many levels deep —
           ;; the static analysis path (resolve-interned*, used for type
           ;; checking and the compiled backend) already gets this right by
           ;; rebinding :debug-source the same way per recursive call.
        ;; Its top-level statements run once, however often it is interned,
        ;; as on the compiled backend (nex.intern/resolve-interned*): its
        ;; `let`s are globals, initialized once. Its definitions are loaded
        ;; again each time, as before.
        canonical (.getCanonicalPath (clojure.java.io/file file-path))
        run-statements? (if-let [done (:interned-statement-files ctx)]
                          (let [[before _] (swap-vals! done conj canonical)]
                            (not (contains? before canonical)))
                          true)
        file-ast (clashes/annotate file-ast (:receiver-types ctx) canonical)
        file-ast (cond-> file-ast
                   (not run-statements?) (assoc :statements [] :calls []))
        _ (eval-node (assoc ctx :debug-source file-path) file-ast)
        _ (register-qualified-classes! ctx path (:classes file-ast))
           ;; Look up the class that was registered
        registered-class (get @(:classes ctx) class-name)
           ;; Determine the name to use (alias or original)
        intern-name (or alias class-name)]
       ;; Register the class under the new name (if alias is provided)
    (when (and alias registered-class)
      (swap! (:classes ctx) assoc alias registered-class))
       ;; Return the class name that was registered
    intern-name))

(defn- record-applied-extension!
  [ctx ext]
  (when-not (some #(= ext %) @(:applied-extensions ctx))
    (swap! (:applied-extensions ctx) conj ext)))

(defn- registered-class-keys
  "Registry keys under which the class EXT extends is registered: its bare
   and its qualified name (see register-qualified-classes!), both of which
   must see the added features."
  [ctx target]
  (let [registry @(:classes ctx)
        identity-of (fn [cd] (or (:qualified-name cd) (:name cd)))
        ids (into #{} (keep (fn [[k cd]]
                              (when (or (= k target) (= (:qualified-name cd) target))
                                (identity-of cd))))
                  registry)]
    (keep (fn [[k cd]] (when (contains? ids (identity-of cd)) k)) registry)))

(defn- extend-registered-class!
  "Merge EXT into its already-registered target. False when the target is
   not registered (yet)."
  [ctx ext]
  (let [ks (seq (registered-class-keys ctx (:target ext)))]
    (doseq [k ks]
      (swap! (:classes ctx) update k extend/merge-extension ext))
    (when ks (record-applied-extension! ctx ext))
    ;; A generic class's specializations were built from the old definition.
    (when ks (reset! (:specialized-classes ctx) {}))
    (boolean ks)))

(defn- redesugar-registered-classes!
  "Re-run the attribute-redeclaration desugaring over every registered class:
   an extension may have given an ancestor a query that an heir registered
   earlier answers with a field."
  [ctx]
  (doseq [[k cd] @(:classes ctx)]
    (let [cd' (redeclare/desugar-class #(lookup-class-if-exists ctx %) cd)]
      (when-not (identical? cd cd')
        (swap! (:classes ctx) assoc k cd')))))

(defn- extends-class?
  [ext class-def]
  (or (= (:target ext) (:name class-def))
      (= (:target ext) (:qualified-name class-def))))

(defn- apply-extensions!
  "Apply a program's `extend` blocks (docs/proposals/open-features.md): those
   whose target is among the program's own CLASSES are merged into it before
   registration, the rest into the registered class, or kept pending until
   it is registered. Extensions applied earlier to a class that CLASSES
   declares again are merged into it again. Returns CLASSES with the merges
   done."
  [ctx classes extensions]
  (let [earlier (filter (fn [ext] (some #(extends-class? ext %) classes))
                        @(:applied-extensions ctx))
        builtin-features (fn [target]
                           (into #{} (comp (filter #(= target (:target %)))
                                           (mapcat :body) (mapcat :members) (map :name))
                                 extensions))]
    (reduce (fn [classes ext]
              (let [idxs (keep-indexed (fn [i c] (when (extends-class? ext c) i)) classes)]
                (cond
                  ;; As in nex.extend/apply-extensions: a built-in type's
                  ;; name, unless this program declares a class of that name.
                  (and (empty? idxs) (extend/builtin-target? (:target ext)))
                  (do (doseq [f (extend/builtin-extension-functions
                                 ext (builtin-features (:target ext)))]
                        (eval-node ctx f))
                      classes)

                  ;; An imported Java class (phase 2 of the proposal).
                  (and (empty? idxs) (extend/java-target-class-name @(:imports ctx) (:target ext)))
                  (do (doseq [f (extend/java-extension-functions
                                 ext (extend/java-target-class-name @(:imports ctx) (:target ext))
                                 (builtin-features (:target ext)))]
                        (eval-node ctx f))
                      classes)

                  (seq idxs)
                  (do (record-applied-extension! ctx ext)
                      (reduce #(update %1 %2 extend/merge-extension ext) classes idxs))

                  (extend-registered-class! ctx ext)
                  classes

                  :else
                  (do (swap! (:pending-extensions ctx) conj ext) classes))))
            (vec classes)
            (distinct (concat earlier extensions)))))

(defn- apply-pending-extensions!
  "Merge every pending extension whose target is now registered. True when
   any was."
  [ctx]
  (let [pending @(:pending-extensions ctx)
        still (vec (remove #(extend-registered-class! ctx %) pending))]
    (reset! (:pending-extensions ctx) still)
    (not= (count still) (count pending))))

(defmethod eval-node :program
  [ctx {:keys [imports interns classes functions statements calls duplicate-functions
               function-signature-conflicts type-aliases extensions]}]
  ;; Free-function names must be unique within a program (Definition §4.8). The
  ;; walker collapses duplicate definitions last-wins before they reach here, so
  ;; the authoritative interpreter must reject them explicitly — otherwise the
  ;; earlier definition would vanish silently rather than being diagnosed.
  (when-let [dup (first duplicate-functions)]
    (throw (ex-info (str "Function '" dup "' is defined more than once. "
                         "Free-function names must be unique within a program; "
                         "a later definition would silently replace the earlier one. "
                         "Rename or remove the duplicate.")
                    {:nex-error :duplicate-function :function dup})))
  ;; A `declare function` signature must be matched exactly by its later
  ;; definition. The declaration is collapsed away before evaluation, so the
  ;; authoritative interpreter rejects a mismatch rather than silently adopting
  ;; the definition's signature.
  (when-let [conflict (first function-signature-conflicts)]
    (throw (ex-info (:message conflict)
                    {:nex-error :function-signature-conflict :function (:name conflict)})))
  ;; Bind Set/Map value semantics for the whole run so collection membership and
  ;; dedup honour `equals`/`hash` overrides (and are structural otherwise).
  (with-value-semantics* ctx
    (fn []
      ;; First, store all import statements (for code generation)
      (doseq [import-node imports]
        (when (map? import-node)
          (swap! (:imports ctx) conj import-node)))

      ;; `declare type` aliases, for zero values (alias-resolved-type).
      (when-let [aliases (:type-aliases ctx)]
        (swap! aliases into (map (juxt :name :type-expr)) type-aliases))

      ;; `console` and `program` (nex.predeclared) are the program's first
      ;; globals, bound before an interned file's top-level statements run,
      ;; which read them too -- as in the compiled backend's merged program
      ;; (nex.compiler.jvm.file/augment-ast-with-interns).
      (doseq [stmt statements
              :when (and (map? stmt) (:predeclared stmt))]
        (eval-node ctx stmt))

      ;; Then, process all intern statements
      (doseq [intern-node interns]
        (when (map? intern-node)
          (process-intern ctx intern-node)))

      ;; Register all class definitions, with the program's `extend` blocks
      ;; merged into their targets first.
      (let [classes (apply-extensions! ctx classes extensions)]
        (doseq [class-node (redeclare/desugar-classes classes #(lookup-class-if-exists ctx %))]
          (when (map? class-node)
            (register-class ctx class-node)))
        ;; `apply-pending-extensions!` first: it must run whether or not this
        ;; program has extensions of its own.
        (when (or (apply-pending-extensions! ctx) (seq extensions))
          (redesugar-registered-classes! ctx)))

      ;; Register and instantiate functions
      (doseq [fn-node functions]
        (when (map? fn-node)
          (eval-node ctx fn-node)))

      ;; Execute top-level executable statements in source order.
      ;; Fall back to legacy :calls-only programs if :statements is absent.
      (doseq [stmt-node (if (seq statements) statements calls)]
        (when (and (map? stmt-node) (not (:predeclared stmt-node)))
          (eval-node ctx stmt-node)))))

  ;; Return the context for inspection
  ctx)

(defmethod eval-node :class
  [ctx class-def]
  ;; Classes are just registered, not executed
  (register-class ctx (redeclare/desugar-class #(lookup-class-if-exists ctx %) class-def))
  nil)

(defmethod eval-node :function
  [ctx {:keys [name class-def class-name builtin-extension] :as fn-node}]
  ;; A function an `extend` block of a built-in type generated: calls of the
  ;; feature it implements reach it through call-builtin-method.
  (when-let [{:keys [type feature arity java-class]} builtin-extension]
    (when-let [table (:builtin-extension-fns ctx)]
      (swap! table assoc [type feature arity] fn-node)
      ;; A Java object is looked up by its classes' qualified names.
      (when java-class
        (swap! table assoc [java-class feature arity] fn-node))))
  ;; Register the generated function class and create a global instance
  (register-class ctx class-def)
  (let [obj (make-object class-name {})]
    (env-define (:current-env ctx) name obj)
    obj))

(defn- closure-this-as-this
  "CLASS-DEF, a closure's generated class, with its references to the
   enclosing object read as `this` again. Prepared for the compiled backend
   (nex.lower/prepare-program-for-closures, as the REPL keeps its session),
   such a closure reaches the object that made it through a captured
   `__closure_this__`, which only the compiled closure's constructor sets.
   Here the body runs as part of the routine that made it (see the
   :enclosing it is given below), where `this` already is that routine's
   live object — so `this` is what it should read."
  [class-def]
  (walk/postwalk (fn [n]
                   (if (and (map? n) (= :identifier (:type n)) (= "__closure_this__" (:name n)))
                     (merge {:type :this} (select-keys n [:dbg/line :dbg/col]))
                     n))
                 class-def))

(defmethod eval-node :anonymous-function
  [ctx {:keys [class-def class-name]}]
  ;; Register the generated function class and return an object with closure env
  (register-class ctx (closure-this-as-this class-def))
  (cond-> (make-object class-name {} (:current-env ctx))
    ;; Made inside a routine: its body's `this`, and its unqualified calls,
    ;; are that routine's object's, as they are in the routine itself (see
    ;; invoke-found-nex-method). The fields are reached through the closure
    ;; env, which holds the routine's live bindings.
    (:current-object ctx)
    (assoc :enclosing (assoc (select-keys ctx [:current-object :current-class-name :current-target
                                               :caller-env :current-path :current-view
                                               :param-names :modified-fields :live
                                               :current-routine])
                             :in-closure? true))))

(defn- write-back-target!
  "Propagate an updated object value back into a direct target expression.
   Supports plain variables, collection access (`get`), and field access."
  [ctx target-expr value & [old-value]]
  (letfn [(eval-target [expr]
            (if (string? expr)
              (env-lookup (:current-env ctx) expr)
              (eval-node ctx expr)))]
    (let [updated? (cond
                     ;; A name that is no variable is a routine called
                     ;; without parentheses (`rest.map(f)`): its result is
                     ;; a value, not a slot to write back to.
                     (string? target-expr)
                     (if (env-contains? (:current-env ctx) target-expr)
                       (do (env-set! (:current-env ctx) target-expr value)
                           true)
                       false)

                     (and (map? target-expr) (= :call (:type target-expr)))
                     (let [{:keys [target method args has-parens]} target-expr]
                       (cond
                         (some-> (-> (eval-target target-expr) meta write-back-target-key)
                                 (#(write-back-target! ctx % value old-value)))
                         true

                         (and has-parens (= method "get") (= 1 (count args)))
                         (let [coll (eval-target target)
                               idx  (eval-node ctx (first args))]
                           (cond
                             (nex-array? coll) (do (nex-array-set coll idx value) true)
                             (nex-map? coll)   (do (nex-map-put coll idx value) true)
                             :else false))

                         ;; `target` must actually be a value-bearing expression
                         ;; here, not a bare class name: `Origin.POINT` (a
                         ;; class-constant access) parses to this exact shape
                         ;; (`{:target "Origin" :method "POINT" :has-parens
                         ;; false}`), and `eval-target` on the string "Origin"
                         ;; is a plain `env-lookup` — which throws "Undefined
                         ;; variable: Origin", since a class name is never an
                         ;; env binding. A class constant isn't a writable
                         ;; slot anyway, so skip straight to the alias-based
                         ;; `:else` fallback below rather than resolving
                         ;; `target` at all.
                         (and (false? has-parens)
                              target
                              (not (and (string? target)
                                        (lookup-class-if-exists ctx target))))
                         (let [parent (eval-target target)]
                           (if (and (nex-object? parent)
                                    (contains? (:fields parent) (keyword method)))
                             (let [updated-parent (make-object (:class-name parent)
                                                               (assoc (:fields parent) (keyword method) value)
                                                               (:closure-env parent))]
                               (write-back-target! ctx target updated-parent parent))
                             false))

                         :else false))

                     ;; A target-expr shape none of the branches above
                     ;; recognise — most notably `{:type :literal ...}`, which
                     ;; `eval-call` (nex.types.builtins) synthesizes for
                     ;; dispatch that did not originate from any Nex-level
                     ;; expression at all (a Java interface's real vtable
                     ;; calling back into a Nex method through the
                     ;; java.lang.reflect.Proxy of docs/proposals/java-interop.md,
                     ;; via `call-object-method`). There is no single slot to
                     ;; write the mutated object back into, but
                     ;; env-replace-object-aliases! below needs none: it finds
                     ;; every binding in the current env chain that is
                     ;; `identical?` to the object's pre-call identity and
                     ;; replaces it, which is exactly what makes a later,
                     ;; ordinary read of the same Nex-level variable (e.g.
                     ;; `counter.count`) see the mutation. Reporting `true`
                     ;; here only enables that propagation; it is a safe no-op
                     ;; when old-value is not a Nex object or is not aliased
                     ;; anywhere in scope.
                     :else (nex-object? old-value))]
      (when updated?
        (env-replace-object-aliases! (:current-env ctx) old-value value))
      updated?)))

(defn- resolve-super-parent-name
  "The single direct parent of the class whose method/constructor body is
   currently executing (`:current-class-name` in ctx), i.e. what `super`
   resolves to. `super` is otherwise just an ordinary identifier — see
   `nex.typechecker/check-target-call`'s exemption from the undefined-variable
   check — so this is the one place its actual meaning is decided, mirroring
   `single-super-parent-name` in the compiled backend (`nex.lower`).

   Throws when used outside a method/constructor body, when the class has no
   parent, or when it has more than one (ambiguous for `super` — call the
   intended parent by name instead, e.g. `Flyable.fly()`)."
  [ctx]
  (let [current-class-name (:current-class-name ctx)]
    (when-not (and current-class-name (:current-object ctx))
      (throw (ex-info "super used outside a method or constructor body" {})))
    (let [current-def (lookup-class-if-exists ctx current-class-name)
          parents (get-parent-classes ctx current-def)]
      (case (count parents)
        0 (throw (ex-info "super requires a direct parent"
                          {:class-name current-class-name}))
        1 (:parent (first parents))
        (throw (ex-info "super is ambiguous with multiple direct parents"
                        {:class-name current-class-name
                         :parents (mapv :parent parents)}))))))

(defn- refresh-object-fields-from-env
  "OBJ with every one of its fields' values replaced by ENV's current
   binding of that field name, where ENV has one (falling back to OBJ's own
   value otherwise). dispatch-parent-call's own field-sync writes its
   callee's mutations back into ENV, but it *reads* CURRENT-OBJ as given —
   during construction, where the object is only ever a one-off snapshot
   (run-user-constructor's temp-obj, frozen at its initial field values,
   never updated as ctor-env's fields change) this matters: dispatching a
   *second* mid-construction call (e.g. a constructor's own field assignment
   followed later by a call to a setter method) with the stale snapshot as
   CURRENT-OBJ would sync that stale snapshot's fields back over ENV
   afterward, clobbering the assignment that ran first. A `super.f`/`A.f`
   call partway through a routine has the same problem: :current-object is
   the object as it was when the routine was entered. Called at each such
   call site rather than inside dispatch-parent-call itself."
  [ctx obj]
  (if (lookup-class-if-exists ctx (:class-name obj))
    (update obj :fields #(read-fields (:current-env ctx) % (or (:current-view ctx) {})))
    obj))

(defn dispatch-parent-call
  "Dispatch a call to a specific parent class's method/constructor on the
   current object. BASE-PATH is the path from the object's class to
   PARENT-CLASS-NAME; by default the one the running code reaches it by."
  ([ctx current-obj parent-class-name method arg-values]
   (let [obj-class (lookup-class ctx (:class-name current-obj))
         path (vec (or (:current-path ctx) []))]
     (dispatch-parent-call ctx current-obj parent-class-name method arg-values
                           (into path (ancestor-path ctx (class-at-path ctx obj-class path)
                                                     ;; its own name, not an alias
                                                     (:name (lookup-class ctx parent-class-name)))))))
  ([ctx current-obj parent-class-name method arg-values base-path]
  (let [parent-class-def (lookup-class ctx parent-class-name)
        ;; Try method first. Pass the calling class so a class's own private
        ;; routines are visible to it (e.g. a constructor's `init()` helper).
        method-lookup (lookup-method-with-inheritance ctx parent-class-def method (count arg-values)
                                                      (:current-class-name ctx))
        ;; If no method found, try constructor
        ctor-def (when-not method-lookup
                   (lookup-constructor parent-class-def method))]
    (if-let [callable (or (:method method-lookup) ctor-def)]
      (let [class-def (lookup-class ctx (:class-name current-obj))
            all-fields (get-all-fields ctx class-def)
            ;; The callee's text runs along this path into the object.
            path (into (vec base-path) (:path method-lookup))
            view (frame-view ctx class-def path)
            caller-view (or (:current-view ctx) {})
            method-env (make-env (:current-env ctx))
            ;; Define fields first, then params (so params shadow fields with same name)
            _ (bind-fields! method-env (:fields current-obj) view)
            params (:params callable)
            _ (ensure-callable-defined! callable)
            _ (when params
                (doseq [[param arg-val] (map vector params arg-values)]
                  (env-define method-env (:name param) arg-val)))
            return-type (:return-type callable)
            default-result (when return-type
                             (get-default-field-value (alias-resolved-type ctx return-type)))
            _ (env-define method-env "result" default-result)
            _ (env-define method-env "this" current-obj)
            new-ctx (-> ctx
                        (assoc :current-env method-env)
                        (assoc :current-object current-obj)
                        (assoc :param-names (set (map :name params)))
                        (assoc :current-target (:current-target ctx))
                        (assoc :caller-env (:caller-env ctx))
                        (assoc :current-class-name (:name (or (:source-class method-lookup)
                                                              parent-class-def)))
                        (assoc :current-path path)
                        (assoc :current-view view)
                        (assoc :current-method-name method)
                        (assoc :current-routine
                               (routine-name (:name (or (:source-class method-lookup)
                                                        parent-class-def))
                                             callable method))
                        (update :debug-stack (fnil conj [])
                                {:class parent-class-name
                                 :method method
                                 :env method-env
                                 :arg-names (set (map :name (or params [])))
                                 :field-names (set (map :name all-fields))
                                 :source (:debug-source ctx)})
                        (assoc :debug-depth (inc (or (:debug-depth ctx) 0))))
            ;; The callee's own contracts, as on any other call: a method's
            ;; effective ones (with the clauses it inherits), a
            ;; constructor's own. `super.m(...)`, `P.k(...)` and `this.k(...)`
            ;; used to skip them here, though compiled code checked them.
            require-assertions (if method-lookup
                                 (:effective-require method-lookup)
                                 (:require ctor-def))
            ensure-assertions (if method-lookup
                                (:effective-ensure method-lookup)
                                (:ensure ctor-def))
            _ (when (seq require-assertions)
                (check-assertions new-ctx require-assertions Precondition))
            old-values (when (and (seq ensure-assertions) (not (:skip-contracts? ctx)))
                         (record-old-values new-ctx ensure-assertions))
            _ (with-recursion-variant
                new-ctx callable
                #(if-let [rescue (:rescue callable)]
                   (eval-body-with-rescue new-ctx (:body callable) rescue)
                   (doseq [stmt (:body callable)]
                     (eval-node new-ctx stmt))))
            _ (when (seq ensure-assertions)
                (check-assertions (assoc new-ctx :old-values old-values)
                                  ensure-assertions Postcondition))
            updated-fields (read-fields method-env (:fields current-obj) view)
            updated-obj (make-object (:class-name current-obj) updated-fields (:closure-env current-obj))
            result (let [res (try
                               (env-lookup method-env "result")
                               (catch Exception _ ::not-found))]
                     (if (not= res ::not-found)
                       res
                       nil))]
        ;; Update the object in the calling context
        (when-let [tgt (:current-target ctx)]
          (try
            (env-set! (:current-env ctx) tgt updated-obj)
            (catch Exception _)))
        ;; Copy what the call changed into the caller's own bindings.
        (sync-fields! (:current-env ctx) updated-fields caller-view (:fields current-obj))
        result)
      (throw (ex-info (str "Method not found in parent " parent-class-name ": " method)
                      {:parent parent-class-name :method method}))))))

(defn- dispatch-self-call-mid-construction
  "An unqualified or `this.` call on the object a constructor is building,
   looked up as any self-call is (self-call-base)."
  [ctx live-obj method arg-values]
  (let [[base-class base-path] (self-call-base ctx (lookup-class ctx (:class-name live-obj))
                                               method (count arg-values))]
    (dispatch-parent-call ctx live-obj base-class method arg-values base-path)))

(defn- resolve-interp-call-target
  "Classify `target` once for `eval-call-with-target`'s dispatch below: what
   name (if any) it's written as, whether it's `super`/a parent-qualified
   call, whether it names a Java host class inside a `with \"java\"` block,
   and the live value it evaluates to otherwise."
  [ctx target]
  (let [target-name (when (string? target) target)
        ;; `super.method(...)`/`super.make(...)`: `super` has its own node
        ;; type (like `this`), resolved to the current class's one direct
        ;; parent rather than a literal name written at the call site.
        super-target? (and (map? target) (= :super (:type target)))
        super-parent-name (when super-target? (resolve-super-parent-name ctx))
        class-target (when target-name (lookup-class-if-exists ctx target-name))
        ;; Check if target is a parent class name (parent-qualified call:
        ;; A.method()), or `super`, which resolves to the direct parent of
        ;; the class whose body is currently executing rather than a
        ;; literal name written at the call site.
        parent-class (when (or target-name super-target?)
                       (if super-target?
                         (lookup-class-if-exists ctx super-parent-name)
                         (when (:current-object ctx)
                           (let [cls (lookup-class-if-exists ctx target-name)]
                             (when (and cls
                                        (is-parent? ctx (:class-name (:current-object ctx)) target-name))
                               cls)))))
        ;; Check if target is a Java host class (only when inside with "java" block)
        java-class? (and (:with-java? ctx)
                         target-name
                         (not class-target)
                         (not parent-class)
                         (re-matches #"[A-Z][A-Za-z0-9_]*" target-name)
                         (not (env-contains? (:current-env ctx) target-name)))
        obj (when-not (or parent-class java-class?)
              (if class-target
                nil
                (if target-name
                ;; Route through `eval-node :identifier` rather than a bare
                ;; `env-lookup` -- a call target written as a plain name (e.g.
                ;; `label` in `label.to_string`) is exactly as often a zero-
                ;; arg method/constant on `(:current-object ctx)` as it is a
                ;; local, and only that fallback chain knows how to resolve
                ;; one. `env-lookup` alone just threw "Undefined variable" for
                ;; every such call target, even one an external call (e.g.
                ;; `obj.label`) would have dispatched correctly.
                  (eval-node ctx {:type :identifier :name target-name})
                  (eval-node ctx target))))]
    {:target-name target-name
     :super-target? super-target?
     :super-parent-name super-parent-name
     :class-target class-target
     :parent-class parent-class
     :java-class? java-class?
     :obj obj}))

(defn- live-current-object
  "`this` inside a routine: the object with the fields the routine has set so
   far. A routine's fields live as env bindings while it runs (read back into
   the object when it returns), so :current-object is the object as it was on
   entry. A parameter that shadows a field hides the field's binding; that
   field keeps its entry value unless the routine wrote it with
   `this.field :=`."
  [ctx]
  (when-let [obj (:current-object ctx)]
    (let [live (refresh-object-fields-from-env ctx obj)
          written (some-> (:modified-fields ctx) deref)
          shadowed (remove #(contains? written %) (:param-names ctx))]
      (if (seq shadowed)
        (let [view (or (:current-view ctx) {})]
          (update live :fields merge
                  (select-keys (:fields obj) (map #(get view % (keyword %)) shadowed))))
        live))))

(defn- invoke-on-this!
  "`this.m(args)` inside a routine. A qualified call, so the invariant is
   checked on exit, but run on the live object (live-current-object), and
   with the fields it changes copied back into the running routine's
   bindings, where the routine (and its own read-back on return) sees them."
  [ctx obj method has-parens arg-values]
  (let [slot "$this"                    ; `$` cannot start a Nex identifier
        call-env (make-env (:current-env ctx))
        _ (env-define call-env slot obj)
        result (eval-node (assoc ctx :current-env call-env :self-call? true)
                          {:type :call
                           :target slot
                           :method method
                           :args (mapv (fn [v] {:type :literal :value v}) arg-values)
                           :has-parens has-parens})
        after (env-lookup call-env slot)]
    (doseq [[field-key value] (:fields after)
            :when (not= value (get (:fields obj) field-key))]
      (let [field-name (env-name-for-key (or (:current-view ctx) {}) field-key)]
        ;; A field hidden by a parameter is written through it, as
        ;; `this.field :=` does, and marked so the read-back keeps it.
        (when (contains? (:param-names ctx) field-name)
          (some-> (:modified-fields ctx) (swap! conj field-name)))
        (try
          (env-set! (:current-env ctx) field-name value)
          (catch Exception _))))
    result))

(defn- invoke-java-static-call
  "Java static method or field access inside a `with \"java\"` block."
  [ctx target-name method has-parens arg-values]
  (let [klass (or (resolve-imported-java-class ctx target-name)
                  (try (Class/forName (str "java.lang." target-name)) (catch Exception _ nil))
                  (throw (ex-info (str "Undefined Java class: " target-name) {:class-name target-name})))]
    (if has-parens
              ;; `method` here also covers ClassName.new(args) — Clojure's
              ;; Reflector special-cases the literal name "new" as
              ;; constructor invocation — so arguments need the same
              ;; Java-interface Proxy-wrapping java-create-object applies.
      (rt/java->nex
       (reflect/invoke-static klass method (to-array (bi/java-args ctx arg-values))))
      (let [^java.lang.reflect.Field field (.getField klass method)]
        (rt/java->nex (.get field nil))))))

(defn- read-back-method-fields
  "Collect the object's fields back out of METHOD-ENV after the body ran,
   through the frame's VIEW (see bind-fields!). A field shadowed by a
   same-named parameter is kept at its original value unless the body
   explicitly wrote it via `this.field := ...` (tracked in MODIFIED-FIELDS)."
  [method-env fields view param-names modified-fields]
  (reduce (fn [m [field-key _]]
            (let [field-name (env-name-for-key view field-key)]
              (if (and (contains? param-names field-name)
                       (not (contains? @modified-fields field-name)))
                m
                (let [val (try
                            (env-lookup method-env field-name)
                            (catch Exception _ ::not-found))]
                  (if (not= val ::not-found)
                    (assoc m field-key val)
                    m)))))
          fields
          fields))

(defn- method-result-value
  "The routine's `result` value after the body ran — honouring an explicit
   `result :=` flag, else the last value `result` holds, else nil."
  [method-env]
  (let [result-flag (try
                      (env-lookup method-env "__result_assigned__")
                      (catch Exception _ ::not-found))]
    (if (= result-flag "result")
      (env-lookup method-env "result")
      (let [res (try
                  (env-lookup method-env "result")
                  (catch Exception _ ::not-found))]
        (when (not= res ::not-found) res)))))

(defrecord OldFailure [exception])

(defn- record-old-values
  "Evaluate the operand of every `old` expression in ENSURE-ASSERTIONS in CTX,
   the routine's entry state (after the precondition, so a precondition can
   guard them, and before the body), as Eiffel does: `old twice()` and
   `old other.balance` mean their values on entry, not merely the fields'.
   An exception an operand raises is held back, also as in Eiffel: it is
   recorded as an OldFailure, raised only if the postcondition reads that
   `old` value. Returns a map from operand node to its value, or nil when
   there are none."
  [ctx ensure-assertions]
  (when-let [exprs (seq (collect-old-exprs ensure-assertions))]
    (let [entry-ctx (dissoc ctx :old-values)]
      (into {}
            (map (fn [e]
                   [e (try
                        ;; Exactly, for a postcondition to narrow if it
                        ;; must (eval-node :old).
                        (freeze-old-value (eval-operand entry-ctx e))
                        (catch Throwable t
                          (->OldFailure t)))]))
            exprs))))

(defn- invoke-found-nex-method
  "Invoke a method that resolved via `lookup-method-with-inheritance` on an
   interpreter object: validate the call shape, run the method body in its
   own environment with pre/postcondition checks, then write the resulting
   field mutations back to `target` — restoring the pre-call object first
   if anything in that final write-back/check step itself throws, so the
   exception doesn't leave `target` holding a half-written object."
  [ctx target target-name class-def method method-lookup obj has-parens arg-values]
  (let [method-def (:method method-lookup)
        params (:params method-def)]
    (ensure-callable-defined! method-def)
    ;; Bug fix: disallow paren-less calls to methods that require arguments
    (when (and (false? has-parens) (seq params))
      (throw (ex-info (str method " requires arguments")
                      {:method method :params (mapv :name params)})))
    (let [source-class (:source-class method-lookup)
          ;; The path from the object's class to SOURCE-CLASS, whose text runs.
          path (vec (or (:path method-lookup) []))
          view (frame-view ctx class-def path)
          effective-require (:effective-require method-lookup)
          effective-ensure (:effective-ensure method-lookup)
          source-obj (or (-> obj meta write-back-source-key) obj)]
      (let [method-env (make-env (or (:closure-env obj) (:current-env ctx)))
            param-names (set (map :name params))
            ;; Define fields first, then params — so params shadow fields
            _ (bind-fields! method-env (:fields obj) view)
            _ (bind-class-constants! ctx method-env class-def)
            _ (when params
                (doseq [[param arg-val] (map vector params arg-values)]
                  (env-define method-env (:name param) arg-val)))
            modified-fields (atom #{})
            return-type (:return-type method-def)
            default-result (if return-type
                             (get-default-field-value (alias-resolved-type ctx return-type))
                             nil)
            _ (env-define method-env "result" default-result)
            _ (env-define method-env "this" obj)
            live (atom true)
            new-ctx (-> ctx
                        (dissoc :unchecked-call? :self-call? :in-closure?)
                        (assoc :live live)
                        (assoc :param-names param-names)
                        (assoc :current-env method-env)
                        (assoc :current-object obj)
                        (assoc :current-target target-name)
                        ;; Where TARGET-NAME is bound: an unqualified call in
                        ;; the routine is routed back through it, and the
                        ;; routine's own names may shadow it (see
                        ;; eval-call-without-target).
                        (assoc :caller-env (:current-env ctx))
                        (assoc :current-class-name (:name source-class))
                        (assoc :current-path path)
                        (assoc :current-view view)
                        (assoc :current-method-name method)
                        (assoc :current-routine (routine-name (:name source-class) method-def method))
                        (dissoc :old-values)
                        (assoc :modified-fields modified-fields)
                        (update :debug-stack (fnil conj [])
                                {:class (:name source-class)
                                 :method method
                                 :env method-env
                                 :arg-names (set (map :name (or params [])))
                                 :field-names (set (map name (keys (:fields obj))))
                                 :source (:debug-source ctx)})
                        (assoc :debug-depth (inc (or (:debug-depth ctx) 0)))
                        ;; A closure's body runs as part of the routine that
                        ;; made it (see eval-node :anonymous-function).
                        (merge (:enclosing obj)))
            ;; A qualified call checks the invariant on entry too, as
            ;; Eiffel's run-time checking does: it fails when the object was
            ;; changed since its last check on exit, by a callback into it
            ;; mid-update or behind its back.
            _ (when-not (:unchecked-call? ctx)
                (check-object-invariant new-ctx class-def obj
                                        (routine-name (:name source-class) method-def method)
                                        (str (:name class-def) "." method)))
            _ (when-let [require-assertions effective-require]
                (check-assertions new-ctx require-assertions Precondition))
            _ (when-let [entered (:on-routine-entered ctx)]
                (entered new-ctx))
            old-values (when-not (:skip-contracts? ctx)
                         (record-old-values new-ctx effective-ensure))
            _ (try
                (with-recursion-variant
                  new-ctx method-def
                  #(if-let [rescue (:rescue method-def)]
                     (eval-body-with-rescue new-ctx (:body method-def) rescue)
                     (doseq [stmt (:body method-def)]
                       (eval-node new-ctx stmt))))
                (finally (reset! live false)))
            updated-fields (read-back-method-fields method-env (:fields obj) view
                                                    param-names modified-fields)
            ;; A closure keeps its enclosing context: written back into the
            ;; field that holds it (`delayed_rest(t)`), it lost it, and its
            ;; next call ran with the closure itself as `this`.
            updated-obj (cond-> (make-object (:class-name obj) updated-fields (:closure-env obj))
                          (:enclosing obj) (assoc :enclosing (:enclosing obj)))
            result (method-result-value method-env)]
        (try
          (when-let [ensure-assertions effective-ensure]
            (check-assertions (assoc new-ctx :old-values old-values)
                              ensure-assertions Postcondition))
          ;; As in Eiffel, only a qualified call (`x.f`, `this.f`) checks the
          ;; invariant on exit; an unqualified one (`f`) runs mid-routine,
          ;; where the invariant may be broken for a moment.
          (when-not (:unchecked-call? ctx)
            (check-object-invariant new-ctx class-def updated-obj
                                    (routine-name (:name source-class) method-def method)))
          (write-back-target! ctx target updated-obj source-obj)
          (annotate-reference-result target obj result)
          (catch Exception e
            (write-back-target! ctx target source-obj source-obj)
            (throw e)))))))

(defn- viewed-field-key
  "The key of the FIELD that VIEW (object-view), a path into an object of
   CLASS-DEF, leads to."
  [ctx class-def view field]
  (if (seq view)
    (field-storage-key ctx class-def
                       (into view (field-home ctx (class-at-path ctx class-def view) field))
                       field)
    (keyword field)))

(defn- resolve-nex-object-field-or-any-protocol
  "The method named didn't resolve on the object's class chain (no
   `method-lookup`): it may still be a field, a Function-valued field
   invoked with parens (`obj.on_click(...)`, dispatched as `call<N>` on the
   field's value), or one of the Any protocol's universal names."
  [ctx target target-name class-def method obj has-parens arg-values receiver-class]
  (let [view (object-view ctx class-def method 0 receiver-class)
        field (lookup-field-with-inheritance ctx (class-at-path ctx class-def view) method
                                             (:current-class-name ctx))]
    (if field
      (let [field-val (if (and (map? target) (= :this (:type target)) (:current-object ctx))
                        ;; `this.f`: the copy of f the running code's path sees.
                        (get (:fields (live-current-object ctx))
                             (get (or (:current-view ctx) {}) method (keyword method)))
                        (get (:fields obj) (viewed-field-key ctx class-def view method)))]
        (if (and has-parens (nex-object? field-val))
          ;; Function field with parens: invoke callN on it
          (let [call-method (str "call" (count arg-values))
                literal-args (mapv (fn [v] {:type :literal :value v}) arg-values)]
            (eval-node ctx {:type :call
                            :target {:type :literal :value field-val}
                            :method call-method
                            :args literal-args}))
          ;; No parens or not a Function: return field value (if no args)
          (if (empty? arg-values)
            field-val
            (throw (ex-info (str "Method not found: " method)
                            {:object obj :method method})))))
      (cond
        (get-in builtin-type-methods [:Any method])
        (call-builtin-method ctx (or target-name target) obj method arg-values)

        ;; A feature an extension of Any or Comparable adds.
        (builtin-extension-function ctx obj method (count arg-values))
        (call-builtin-method ctx (or target-name target) obj method arg-values)

        :else
        (throw (ex-info (str "Method not found: " method)
                        {:object obj :method method}))))))

(defn- invoke-nex-object-call
  [ctx target target-name method obj has-parens arg-values & [receiver-class]]
  (let [class-def (lookup-class ctx (:class-name obj))
        ;; A call on the current object — unqualified (re-dispatched here by
        ;; eval-call-without-target) or `this.m` (invoke-on-this!) — may
        ;; reach the class's private routines.
        self? (or (:unchecked-call? ctx) (:self-call? ctx))
        ;; A call on the current object from code running along a path into
        ;; it: an override between the object's class and that code wins,
        ;; else the call stays on the code's own path (self-call-base).
        ;; A routine still deferred all along that path is the object's own.
        client-lookup #(lookup-method-with-inheritance ctx class-def method (count arg-values)
                                                       (when self? (:current-class-name ctx)))
        ;; the routine at PATH into the object, unless it is deferred there
        at-path (fn [path class-def]
                  (let [found (some-> (lookup-method-with-inheritance ctx class-def method (count arg-values)
                                                                      (:current-class-name ctx))
                                      (update :path #(into path %)))]
                    (when (and found (not (:declaration-only? (:method found))))
                      found)))
        method-lookup (if (and self? (seq (:current-path ctx)))
                        (let [[base-class base-path] (self-call-base ctx class-def method (count arg-values))]
                          (or (at-path base-path (lookup-class ctx base-class))
                              (client-lookup)))
                        (or (when-let [view (object-view ctx class-def method (count arg-values)
                                                         receiver-class)]
                              (at-path view (class-at-path ctx class-def view)))
                            (client-lookup)))]
    (if method-lookup
      (invoke-found-nex-method ctx target target-name class-def method method-lookup obj has-parens arg-values)
      (resolve-nex-object-field-or-any-protocol ctx target target-name class-def method obj has-parens arg-values
                                                receiver-class))))

(defn- invoke-compiled-object-call
  [ctx obj method has-parens arg-values]
  (let [compiled-class-name (compiled-runtime-class-name ctx obj)
        compiled-class-def (when compiled-class-name
                             (lookup-class-if-exists ctx compiled-class-name))]
    (if compiled-class-def
      (if (and (empty? arg-values)
               (false? has-parens))
        (if-let [_ (lookup-field-with-inheritance ctx
                                                  compiled-class-def
                                                  method
                                                  (:current-class-name ctx))]
          (if-let [[_ field-value] (compiled-object-field obj method)]
            field-value
            (throw (ex-info (str "Undefined field: " method)
                            {:field method
                             :class-name compiled-class-name})))
          (if-let [_ (lookup-field-with-inheritance-any-visibility ctx
                                                                   compiled-class-def
                                                                   method)]
            (throw (ex-info (str "Undefined field: " method)
                            {:field method
                             :class-name compiled-class-name}))
            (runtime-resolve-call-user-method ctx obj method arg-values)))
        (runtime-resolve-call-user-method ctx obj method arg-values))
      (if-let [f (builtin-extension-function ctx obj method (count arg-values))]
        ;; A feature an extension of the object's Java class adds.
        (invoke-nex-object-call ctx nil nil (str "call" (inc (count arg-values))) f true
                                (into [obj] arg-values))
        (java-call-method ctx obj method arg-values)))))

(defn- eval-call-with-target
  [ctx {:keys [target method has-parens] :as node} arg-values]
  (let [{:keys [target-name super-parent-name class-target parent-class java-class? obj]}
        (resolve-interp-call-target ctx target)
        ;; `this.ctor(...)`: delegate to another of *this same class's* own
        ;; constructors (never an inherited one — `lookup-constructor`, unlike
        ;; `-with-inheritance`, only looks at the class's own body). Gated on
        ;; `method` actually naming a constructor so ordinary `this.field`/
        ;; `this.method()` calls are untouched and keep falling through to
        ;; `invoke-nex-object-call` below. `(:current-class-name ctx)` (the
        ;; class whose body is lexically executing) rather than
        ;; `(:class-name (:current-object ctx))` (the object's own concrete
        ;; class) — mirrors `resolve-super-parent-name` — so this still
        ;; resolves correctly when the executing constructor was itself
        ;; inherited and is now running on a further-subclassed instance.
        this-own-ctor? (and (map? target)
                            (= :this (:type target))
                            (:current-class-name ctx)
                            (lookup-constructor (lookup-class-if-exists ctx (:current-class-name ctx))
                                                method))
        ;; `this.method(...)` called *during construction* (:in-constructor?):
        ;; an ordinary method invoked this way must still write its field
        ;; mutations back into the constructor's own env (ctor-env in
        ;; run-user-constructor) — the same env dispatch-parent-call's
        ;; env-set! sync below already updates for a sibling/parent
        ;; constructor delegation. invoke-nex-object-call's general dispatch
        ;; has no such sync: it assumes the object is already a "live" value
        ;; reachable by name in the calling env, which is not true yet while
        ;; the constructor that owns it is still running — a field this call
        ;; sets would otherwise vanish the moment the method returns, since
        ;; run-user-constructor reads the final field values only from
        ;; ctor-env, never from whatever object the call happened to touch.
        ;; Resolved against the object's own concrete class
        ;; (:class-name (:current-object ctx)), not :current-class-name, so
        ;; an override further down the hierarchy than the constructor's own
        ;; declaring class is still honoured — ordinary virtual dispatch,
        ;; just routed through the field-syncing path while construction is
        ;; unfinished.
        this-method-mid-construction? (and (map? target)
                                           (= :this (:type target))
                                           (:in-constructor? ctx)
                                           (:current-object ctx)
                                           (not this-own-ctor?)
                                           (lookup-method-with-inheritance
                                            ctx
                                            (lookup-class-if-exists
                                             ctx (:class-name (:current-object ctx)))
                                            method
                                            (count arg-values)))]
    (cond
      ;; Java static method or field access inside with "java" block
      java-class?
      (invoke-java-static-call ctx target-name method has-parens arg-values)

      ;; Class-qualified constant access: A.CONST
      (and class-target
           (false? has-parens)
           (lookup-class-constant ctx class-target method))
      (eval-class-constant ctx class-target method)

      ;; Parent-qualified field read: A.field, mirroring A.routine() —
      ;; checked before dispatch-parent-call's method/constructor lookup
      ;; below, which has no notion of a field at all. Read-only: a field
      ;; write is never qualified this way (nex.typechecker/check-member-
      ;; assign confines every write to the field's own declaring class,
      ;; whatever the receiver spelling), so there is no corresponding
      ;; assignment path to add here.
      (and parent-class
           (false? has-parens)
           (empty? arg-values)
           (some #(= (:name %) method) (get-all-fields ctx parent-class)))
      ;; The copy of the field the ancestor's own path leads to.
      (let [obj (refresh-object-fields-from-env ctx (:current-object ctx))
            obj-class (lookup-class ctx (:class-name obj))
            path (vec (or (:current-path ctx) []))
            to-ancestor (into path (ancestor-path ctx (class-at-path ctx obj-class path)
                                                  (:name parent-class)))]
        (get (:fields obj)
             (field-storage-key ctx obj-class
                                (into to-ancestor (field-home ctx parent-class method))
                                method)))

      ;; Parent-qualified call: A.method() where A is a parent class, or
      ;; super.method()/super.make(...), where the parent is resolved from
      ;; the current class rather than named at the call site.
      parent-class
      (dispatch-parent-call ctx (refresh-object-fields-from-env ctx (:current-object ctx))
                            (or super-parent-name target-name) method arg-values)

      this-own-ctor?
      (dispatch-parent-call ctx (:current-object ctx) (:current-class-name ctx) method arg-values)

      this-method-mid-construction?
      (let [live-obj (refresh-object-fields-from-env ctx (:current-object ctx))]
        (dispatch-self-call-mid-construction ctx live-obj method arg-values))

      (and (map? target)
           (= :this (:type target))
           (:current-object ctx)
           (nex-object? obj)
           (lookup-method-with-inheritance ctx (lookup-class ctx (:class-name obj))
                                           method (count arg-values)
                                           (:current-class-name ctx)))
      (invoke-on-this! ctx obj method has-parens arg-values)

      ;; `a(1)(2)(3)` — invoking the result of a call/expression directly, no
      ;; member name to dispatch on (see :postfix's "Call on expression
      ;; result: (expr)(...)" case in the walker, and the matching lowering
      ;; branch in `lower-general-receiver-call`). `obj` is already the
      ;; evaluated callable (an anonymous-function object, a compiled
      ;; Function instance, or a plain Clojure fn); route it through the
      ;; ordinary callN dispatch on that value, same as a Function-valued
      ;; field invoked with parens does just below in
      ;; `resolve-nex-object-field-or-any-protocol`.
      (and (nil? method) (some? obj))
      (eval-call-with-target ctx
                             {:target {:type :literal :value obj}
                              :method (str "call" (count arg-values))
                              :has-parens true}
                             arg-values)

      (nex-object? obj)
      (invoke-nex-object-call ctx target target-name method obj has-parens arg-values
                              (clashes/receiver-class node))

      ;; A java.math.BigInteger is `integer?`, so get-type-name calls it an
      ;; Integer, and `value.abs()` on one ran Integer's `abs`, giving a
      ;; Clojure BigInt. No Nex Integer is one outside a contract's exact
      ;; arithmetic, which narrows a value before it leaves the contract
      ;; (nex.exact): inside `with "java"`, it is the Java object it is.
      (and (:with-java? ctx) (instance? java.math.BigInteger obj))
      (java-call-method ctx obj method arg-values)

      (get-type-name obj)
      ;; `get-type-name` classifies by JVM class alone (`nex-array?` etc. are
      ;; literally `instance? java.util.ArrayList`), so a *real* Java
      ;; ArrayList/HashMap/LinkedHashSet obtained via `with "java"` interop
      ;; (`create ArrayList`, an interned collection returned from a Java
      ;; API, ...) is indistinguishable at this point from Nex's own
      ;; Array/Map/Set, which reuse those same JVM classes as their runtime
      ;; representation. A method name Nex's builtin type doesn't define —
      ;; `size` (Nex arrays use `length`), `containsKey`, `remove(Object)`,
      ;; `isEmpty`, ... — used to hard-crash here with "Method not found on
      ;; type", even though the real Java object plainly has it. Inside a
      ;; `with "java"` block, fall back to real reflection before giving up.
      ;; This does NOT fix the inverse: a method name that collides with a
      ;; same-named Nex builtin method (`add`, `get`, `contains`, ...) still
      ;; silently dispatches to the Nex builtin's semantics rather than the
      ;; real Java method — those happen to agree for the common collection
      ;; operations, but are not guaranteed to. A real fix needs these two
      ;; representations kept distinguishable at the value level; out of
      ;; scope here.
      (if (:with-java? ctx)
        (try
          (call-builtin-method ctx (or target-name target) obj method arg-values)
          (catch clojure.lang.ExceptionInfo e
            (if (and (= method (:method (ex-data e)))
                     (str/starts-with? (.getMessage e) "Method not found on type"))
              (java-call-method ctx obj method arg-values)
              (throw e))))
        (call-builtin-method ctx (or target-name target) obj method arg-values))

      :else
      (invoke-compiled-object-call ctx obj method has-parens arg-values))))

(def ^:private self-call-target-name
  "The variable an unqualified call is routed through when the routine making
   it was invoked on something other than a variable (see
   eval-call-without-target). No Nex identifier starts with two underscores,
   so it cannot shadow or be shadowed by a name in the program."
  "__self_call_target__")

(defn- route-through-caller?
  "Whether an unqualified call on OBJ, the current object as the routine
   sees it, is routed back through TARGET-NAME, the variable the routine was
   invoked on (see eval-call-without-target). While the routine runs, it
   is. A closure the routine made may run after the routine returned, and
   by then the variable may be gone, or hold another object -- a stream's
   `at` walks `stream := stream.rest` -- so it routes through the variable
   only while that still holds OBJ."
  [ctx target-name obj]
  (and (string? target-name)
       (let [caller-env (or (:caller-env ctx) (-> ctx :current-env :parent))]
         (and caller-env
              (env-contains? caller-env target-name)
              (or (not (some-> (:live ctx) deref false?))
                  (let [v (env-lookup caller-env target-name)]
                    (and (nex-object? v)
                         (= (:class-name v) (:class-name obj))
                         (= (:fields v) (:fields obj)))))))))

(defn- eval-call-without-target
  "A call with no receiver: `method` is either a callable bound in the
   current env (a local Function, a compiled top-level function, or a host
   fn), or — failing that — an implicit call on `this` inside the currently
   executing method, or a global builtin.

   An own method of the currently executing object, matched by name+arity,
   is checked first and wins over the env-lookup below: env-lookup walks up
   to the root env, where a same-named top-level `function` is also bound
   (readable-globals, §7), so without this a self-call whose class defines
   its own method of that name would resolve to the unrelated global
   instead — e.g. dispatching `call2` on a 0-arity global Function object
   and blowing up with \"Method not found: call2\". Mirrors the analogous
   fix in nex.typechecker/check-call for the compiled backend."
  [ctx method args has-parens arg-values]
  (let [current-obj (:current-object ctx)
        own-method-sig (when (and current-obj (not (false? has-parens)))
                          (lookup-method-with-inheritance ctx
                                                          (lookup-class ctx (:class-name current-obj))
                                                          method
                                                          (count args)
                                                          (:current-class-name ctx)))]
   ;; A bare call to an own/inherited method *during construction*
   ;; (:in-constructor?) — the implicit-self spelling of the this.method(...)
   ;; case eval-call-with-target routes through dispatch-parent-call for the
   ;; same reason: the object is still being built in the constructor's own
   ;; env (ctor-env in run-user-constructor), not yet a "live" value bound to
   ;; a name anywhere, so the branch below (when target-name is not a
   ;; string) dispatches against a one-off snapshot and discards whatever
   ;; the call mutates — a field it sets would vanish the moment it returns.
   (if (and own-method-sig (:in-constructor? ctx))
     (let [live-obj (refresh-object-fields-from-env ctx current-obj)]
       (dispatch-self-call-mid-construction ctx live-obj method arg-values))
     (let [fn-obj (if own-method-sig
                    ::not-found
                    (try
                   (env-lookup (:current-env ctx) method)
                   (catch Exception _ ::not-found)))]
    (if (not= fn-obj ::not-found)
      (let [compiled-callable? (boolean (compiled-runtime-class-name ctx fn-obj))]
        (cond
          (or (nex-object? fn-obj) compiled-callable?)
          (if (not= has-parens false)
            ;; has-parens is true or nil (default): invoke the Function, with
            ;; the arguments already evaluated. Passing the argument
            ;; expressions again evaluated each one twice, so an argument
            ;; with an effect (`show(c.next)`) had it twice.
            (let [call-method (str "call" (count args))]
              (eval-node ctx {:type :call
                              :target method
                              :method call-method
                              :args (mapv (fn [v] {:type :literal :value v}) arg-values)}))
            ;; has-parens is false: return the Function object
            fn-obj)

          ;; A plain host callable (e.g. a compiled top-level function bridged
          ;; into the interpreter for a deoptimized closure): apply it.
          (and (fn? fn-obj) (not= has-parens false))
          (apply fn-obj arg-values)

          ;; Variable value found (non-callable). In no-parens form, treat as identifier.
          ;; This keeps expressions like x + 1 working when parser emits :call for bare identifiers.
          (false? has-parens)
          fn-obj

          :else
          (throw (ex-info (str "Undefined function: " method)
                          {:function method}))))
      (if-let [current-obj (:current-object ctx)]
        (let [class-def (lookup-class ctx (:class-name current-obj))
              method-lookup (lookup-method-with-inheritance ctx
                                                            class-def
                                                            method
                                                            (count args)
                                                            (:current-class-name ctx))]
          (if method-lookup
            (let [current-env (:current-env ctx)
                  view (or (:current-view ctx) {})
                  updated-fields (read-fields current-env (:fields current-obj) view)
                  updated-obj (make-object (:class-name current-obj) updated-fields (:closure-env current-obj))
                  target-name (:current-target ctx)
                  ;; Still an unqualified call, so exempt from the invariant
                  ;; check on exit (see invoke-found-nex-method) — unless it
                  ;; is made from a closure, which may run long after the
                  ;; routine that made it, so counts as qualified. Arguments
                  ;; go in already evaluated, so none of them runs under the
                  ;; flag.
                  self-ctx (assoc ctx :unchecked-call? (not (:in-closure? ctx))
                                      :self-call? true)
                  literal-args (mapv (fn [v] {:type :literal :value v}) arg-values)]
              (if (route-through-caller? ctx target-name updated-obj)
              ;; The enclosing method was invoked on a plain variable, so route
              ;; the self-call back through that variable to propagate any
              ;; field mutations to the caller. The variable is the caller's,
              ;; so it is looked up and called in the caller's env: in the
              ;; routine's own, a parameter, local or `result` of the same
              ;; name would shadow it.
                (let [caller-env (or (:caller-env ctx) (-> ctx :current-env :parent))
                      _ (env-set! caller-env target-name updated-obj)
                      result (eval-node (assoc self-ctx :current-env caller-env)
                                        {:type :call
                                         :target target-name
                                         :method method
                                         :args literal-args})
                      called-obj (env-lookup caller-env target-name)
                      _ (when called-obj
                          (sync-fields! current-env (:fields called-obj) view nil))]
                  result)
              ;; The enclosing method was invoked on a non-variable target
              ;; (`a.b.m()`, `(create C.make).m`), so there is no caller
              ;; variable to route through. Bind the current object to a
              ;; reserved name for the call instead, and copy what the call
              ;; changed back into the routine's own bindings, as the branch
              ;; above does through the caller's variable. Calling a literal
              ;; copy of the object, as this branch once did, lost every field
              ;; the call assigned; rewriting with a nil target would re-enter
              ;; this branch forever (StackOverflow).
                (let [self-env (make-env current-env)
                      _ (env-define self-env self-call-target-name updated-obj)
                      result (eval-node (assoc self-ctx :current-env self-env)
                                        {:type :call
                                         :target self-call-target-name
                                         :method method
                                         :args literal-args})
                      called-obj (env-lookup self-env self-call-target-name)
                      _ (when called-obj
                          (sync-fields! current-env (:fields called-obj) view nil))]
                  result)))
            (if-let [builtin (get builtins method)]
              (apply builtin ctx arg-values)
              (throw (ex-info (str "Undefined method: " method)
                              {:function method :object current-obj})))))
        (if-let [builtin (get builtins method)]
          (apply builtin ctx arg-values)
          (throw (ex-info (str "Undefined function: " method)
                          {:function method})))))))))

(defmethod eval-node :call
  [ctx {:keys [target method args has-parens] :as expr}]
  ;; The node itself, not a copy of some of its keys: the debugger needs its
  ;; :dbg/line for line breakpoints.
  (maybe-debug-pause ctx expr)
  (noting-failure ctx :call expr nil
  (if (and (exact/marked? expr) (contains? exact/integer-features method)
           (exact/needs-exact? (identical? *exact-operand* expr)
                               (cons (when (map? target) target) args)))
    (eval-exact-feature ctx expr)
  (if (and (map? target) (= :create (:type target)) (nil? method))
    (if (nil? (:constructor target))
      (throw (ex-info (str "Invalid create syntax for " (:class-name target)
                           ". Use 'create " (:class-name target)
                           "' or 'create " (:class-name target) ".<ctor>(...)'.")
                      {:class-name (:class-name target)
                       :args args}))
      (eval-node ctx (assoc target :args args)))
    (let [arg-values (mapv #(eval-node ctx %) args)]
      (if target
        (eval-call-with-target ctx expr arg-values)
        (eval-call-without-target ctx method args has-parens arg-values)))))))

(defmethod eval-node :this
  [ctx _]
  (live-current-object ctx))

(defmethod eval-node :super
  [ctx _]
  ;; `super` in call-target and member-assign-target position is intercepted
  ;; before it ever reaches here (see `:call`/`:member-assign` below), since
  ;; those need non-virtual dispatch to the resolved parent rather than the
  ;; object's own value. This handles the rest: `super` used as an ordinary
  ;; expression (e.g. a stray `print(super)`) evaluates the same as `this` —
  ;; there is only one underlying object either way.
  (:current-object ctx))

(defmethod eval-node :member-assign
  [ctx {:keys [object object-type field value] :as node}]
  (maybe-debug-pause ctx node)
  (let [;; `super.field := value`: like `this`, `super` has its own node type
        ;; (`{:type :super}`), detected here rather than evaluated as a plain
        ;; expression. It writes to the same object as `this` would (the
        ;; field lives on the one object being built/mutated), but the access
        ;; check below must run as the *parent* class — the whole point of
        ;; `super.field := v` is assigning a field the current (sub)class
        ;; alone isn't allowed to touch directly.
        super-target? (and (map? object) (= :super (:type object)))
        target-expr (or object (when (= object-type :this) {:type :this}))
        target-obj (if super-target? (:current-object ctx) (eval-node ctx target-expr))
        super-parent-name (when super-target? (resolve-super-parent-name ctx))
        ;; `class-name` finds the class-def to look the field up on; `caller-
        ;; class-name` is who's asking, for the access check below. Ordinarily
        ;; those differ — a field write dispatches on the object's *actual*
        ;; class, but the write is only allowed from the method body of the
        ;; class that declares the field, which is `:current-class-name`, not
        ;; necessarily the object's own class (that's exactly the this.x := x
        ;; case inside an ancestor's constructor: target-obj is the *most-
        ;; derived* object under construction, but the constructor executing
        ;; right now is the ancestor's). For `super`, both collapse to the
        ;; resolved parent, since that's the class we're asking to write as.
        class-name (if super-target?
                     super-parent-name
                     (or (:class-name target-obj) (:current-class-name ctx)))
        caller-class-name (if super-target? super-parent-name (:current-class-name ctx))
        class-def (when class-name (lookup-class-if-exists ctx class-name))
        ;; which part of the object holds the field, when its class has several
        view (when (and class-def (nex-object? target-obj))
               (if (= :this (:type target-expr))
                 ;; the part whose text this is
                 (:current-path ctx)
                 (object-view ctx class-def field 0 (clashes/receiver-class node))))
        field-def (when class-def
                    (lookup-field-with-inheritance ctx (class-at-path ctx class-def view) field
                                                   caller-class-name))
        ;; `target-obj` is a *compiled*-backend object (a real reflected Java
        ;; instance, not this interpreter's own tagged map) when this method
        ;; body is itself running interpreted but was captured from — or is
        ;; itself — compiled code: a spawn/anonymous-function body referencing
        ;; `this` (rewritten by nex.lower into a captured `__closure_this__`
        ;; identifier — see rewrite-expression-for-closures) or any other
        ;; object captured from a compiled caller. `class-name` above already
        ;; falls back to :current-class-name for such an object (it has no
        ;; :class-name of its own), which names the *wrong* class for field
        ;; lookup — compiled-runtime-class-name resolves the object's own real
        ;; class instead.
        compiled-class-name (when-not (nex-object? target-obj)
                              (compiled-runtime-class-name ctx target-obj))
        compiled-class-def (when compiled-class-name
                             (lookup-class-if-exists ctx compiled-class-name))]
    (if compiled-class-def
      (let [compiled-field-def (lookup-field-with-inheritance ctx compiled-class-def field caller-class-name)]
        (when-not compiled-field-def
          (throw (ex-info (str "Undefined field: " field)
                          {:field field :class-name compiled-class-name})))
        (let [val (eval-node ctx value)]
          (when-not (compiled-object-field-set! target-obj field val)
            (throw (ex-info (str "Undefined field: " field)
                            {:field field :class-name compiled-class-name})))
          val))
      (do
        (when-not (nex-object? target-obj)
          (throw (ex-info "Field assignment target must be an object"
                          {:target target-expr :value target-obj})))
        (when (and class-def (lookup-class-constant ctx class-def field))
          (throw (ex-info (str "Cannot assign to constant: " field)
                          {:field field :constant? true})))
        (when (and field-def (:once? field-def) (not (:in-constructor? ctx)))
          (throw (ex-info (str "Cannot assign to once field outside constructor: " field)
                          {:field field :once? true})))
        (when-not field-def
          (throw (ex-info (str "Undefined field: " field)
                          {:field field :class-name class-name})))
        (when-not (= caller-class-name (:declaring-class field-def))
          (throw (ex-info (field-write-error-message field (:declaring-class field-def))
                          {:field field
                           :class-name class-name
                           :declaring-class (:declaring-class field-def)})))
        (let [val (eval-node ctx value)]
          (if (and (or super-target? (= (:type target-expr) :this)) (:current-object ctx))
            (do
              ;; Track that this field was explicitly modified via this.field :=
              (when-let [mf (:modified-fields ctx)]
                (swap! mf conj field))
              ;; this.field/super.field sets the env variable
              ;; (fields are tracked as env vars, extracted back to object after body)
              (env-set! (:current-env ctx) field val)
              val)
            (let [updated-obj (make-object (:class-name target-obj)
                                           (assoc (:fields target-obj) (viewed-field-key ctx class-def view field) val)
                                           (:closure-env target-obj))
                  write-back-target (if (= :identifier (:type target-expr))
                                      (:name target-expr)
                                      target-expr)]
              (when-not (write-back-target! ctx write-back-target updated-obj target-obj)
                (throw (ex-info "Field assignment target is not writable"
                                {:target target-expr :field field})))
              val)))))))

(defmethod eval-node :assign
  [ctx {:keys [target value] :as node}]
  (maybe-debug-pause ctx node)
  (when-let [current-class-name (:current-class-name ctx)]
    (when-let [class-def (lookup-class-if-exists ctx current-class-name)]
      (when (lookup-class-constant ctx class-def target)
        (throw (ex-info (str "Cannot assign to constant: " target)
                        {:target target :constant? true})))
      (when-let [field-def (lookup-field-with-inheritance ctx class-def target current-class-name)]
        (when (and (:once? field-def) (not (:in-constructor? ctx)))
          (throw (ex-info (str "Cannot assign to once field outside constructor: " target)
                          {:target target :once? true}))))))
  (let [val (eval-node ctx value)]
    ;; Assignment (without let) ONLY updates existing variables
    ;; It should fail if the variable doesn't exist
    (env-set! (:current-env ctx) target val)
    (when (#{"result"} target)
      (env-define (:current-env ctx) "__result_assigned__" target))
    ;; Strictly speaking, assignment is a statement and does not have a value,
    ;; but returning the value is helpful for repl users.
    val))

(defmethod eval-node :let
  [ctx {:keys [name value] :as node}]
  (maybe-debug-pause ctx node)
  (let [val (eval-node ctx value)]
    ;; Always define a new binding in the current scope (can shadow outer scopes)
    (env-define (:current-env ctx) name val)
    (when (#{"result"} name)
      (env-define (:current-env ctx) "__result_assigned__" name))
    ;; Strictly speaking, let-binding is a statement and does not have a value,
    ;; but returning the value is helpful for repl users.
    val))

(defmethod eval-node :block
  [ctx statements]
  ;; Execute each statement and return the last value
  (when (sequential? statements)
    (last (map #(eval-node ctx %) statements))))

(defmethod eval-node :raise
  [ctx {:keys [value builtin] :as node}]
  (maybe-debug-pause ctx node)
  (let [val (eval-node ctx value)]
    (if builtin
      ;; A failure the language raises itself through a generated `raise`
      ;; (nex.walker's refinement checks): "Kind" or "Kind/label".
      (let [[kind label] (str/split (str builtin) #"/" 2)]
        (throw (ex-info (str val) {:builtin-kind kind :label label})))
      ;; Rendered as `print` would, so an uncaught raise of an object reports
      ;; its own to_string rather than an identity; a string stays unquoted.
      (throw (ex-info (if (rt/nex-string? val) (str val) (print-output-value ctx val))
                      {:type :nex-exception :value val})))))

(defmethod eval-node :retry
  [ctx node]
  (maybe-debug-pause ctx node)
  (throw (ex-info "retry" {:type :nex-retry})))

(defmethod eval-node :assert
  [ctx node]
  (maybe-debug-pause ctx node)
  (doseq [{:keys [label condition]} (:assertions node)]
    (when-not (eval-node ctx condition)
      (report-contract-violation bi/Assertion label condition (:dbg/line node)
                                 (ctx-routine ctx))))
  nil)

(defn- rescue-exception-value
  "What a `rescue` block's `exception` holds for E: a value the program raised
   is that value; a built-in failure is an instance of its lib/lang/exception.nex
   class (Definition B.7), built by that library's `__builtin_exception`. A
   program with a `rescue` has the library (nex.walker/add-implied-interns), so
   the message string is only a fallback for one that declared a colliding
   class of its own instead."
  [ctx e]
  (if (and (instance? clojure.lang.ExceptionInfo e)
           (= :nex-exception (:type (ex-data e))))
    (:value (ex-data e))
    (or (when-let [[kind message label] (rt/builtin-failure e)]
          (when (env-contains? (:globals ctx) "__builtin_exception")
            (eval-node ctx {:type :call
                            :target nil
                            :method "__builtin_exception"
                            :args [{:type :string :value kind}
                                   {:type :string :value message}
                                   (if label {:type :string :value label} {:type :nil})]
                            :has-parens true})))
        (nex-error-message e))))

(defn- generic-value-type-args-compatible?
  "Whether VALUE's type arguments agree with TARGET-ARGS, the type arguments a
   `convert` target or `match` clause names for TARGET-CLASS (Definition 4.7:
   a Some[Integer] is not a Some[String]). A generic instance is an object of a
   specialized class (`Some[Integer]`) that records its arguments; an argument
   that is not a known type (a type parameter of generic code) matches
   anything. True when TARGET-ARGS is empty."
  [ctx value target-class target-args]
  (or (empty? target-args)
      (not (nex-object? value))
      (let [class-name (:class-name value)
            spec (lookup-specialized-class ctx class-name)
            lookup (fn [n] (get @(:classes ctx) n))]
        (typeinfo/type-args-compatible?
         lookup
         (typeinfo/known-type-name-fn lookup)
         (or (:template-name spec) class-name)
         (:type-args spec)
         target-class
         target-args))))

(defn eval-body-with-rescue
  "Execute body statements with rescue/retry support.
   If rescue contains retry, re-executes body.
   If rescue completes without retry, the exception is considered handled."
  [ctx body rescue]
  (let [should-retry (atom true)]
    (while @should-retry
      (reset! should-retry false)
      (try
        (doseq [stmt body] (eval-node ctx stmt))
        (catch Exception e
          ;; Don't catch retry markers from nested blocks, nor anything
          ;; once the thread is interrupted: a `rescue` does not handle the
          ;; interruption that stops code past its time limit, nor run, so
          ;; it cannot `retry` for ever.
          (if (or (and (instance? clojure.lang.ExceptionInfo e)
                       (= :nex-retry (:type (ex-data e))))
                  ;; The flag, not the exception: a call may have wrapped it.
                  (and (:interruptible? ctx) (.isInterrupted (Thread/currentThread))))
            (throw e)
            ;; Real exception — run rescue
            (let [exc-value (rescue-exception-value ctx e)
                  rescue-env (make-env (:current-env ctx))
                  _ (env-define rescue-env "exception" exc-value)
                  rescue-ctx (assoc ctx :current-env rescue-env)]
              (try
                (doseq [stmt rescue] (eval-node rescue-ctx stmt))
                (catch Exception re
                  (if (and (instance? clojure.lang.ExceptionInfo re)
                           (= :nex-retry (:type (ex-data re))))
                    (reset! should-retry true) ;; retry: loop back
                    (throw re)))))))))))

(defmethod eval-node :scoped-block
  [ctx {:keys [body rescue] :as node}]
  (maybe-debug-pause ctx node)
  ;; Create a new lexical scope
  (let [new-env (make-env (:current-env ctx))
        new-ctx (assoc ctx :current-env new-env)]
    (if rescue
      (eval-body-with-rescue new-ctx body rescue)
      ;; Execute the block in the new scope
      (last (map #(eval-node new-ctx %) body)))))

(defmethod eval-node :when
  [ctx {:keys [condition consequent alternative] :as node}]
  ;; A `when` passes on its branch's value: exact only where it may be.
  (let [branch (if (eval-node ctx condition) consequent alternative)]
    (if (and (exact/marked? node) (identical? *exact-operand* node))
      (eval-operand ctx branch)
      (eval-node ctx branch))))

(defmethod eval-node :interval
  [ctx {:keys [low high]}]
  (rt/make-interval (eval-node ctx low) (eval-node ctx high)))

(defmethod eval-node :quantifier
  ;; `across S as x all P end` / `some`: through S as an `across` statement
  ;; goes, by its cursor, stopping at the first element that decides.
  [ctx {:keys [quantifier source name body]}]
  (let [all? (= "all" quantifier)
        env (make-env (:current-env ctx))
        qctx (assoc ctx :current-env env)
        call (fn [target method]
               (eval-node qctx {:type :call :target target :method method :args []}))]
    (env-define env "__quantifier_s__" (eval-node ctx source))
    (env-define env "__quantifier_c__"
                (eval-node qctx {:type :call :target "__quantifier_s__" :method "cursor"
                                 :args [] :from-across true}))
    (call "__quantifier_c__" "start")
    (loop []
      (stop-if-interrupted ctx)
      (if (call "__quantifier_c__" "at_end")
        all?
        (let [body-env (make-env env)]
          (env-define body-env name (call "__quantifier_c__" "item"))
          (if (= all? (boolean (eval-node (assoc ctx :current-env body-env) body)))
            (do (call "__quantifier_c__" "next") (recur))
            (not all?)))))))

(defmethod eval-node :convert
  [ctx {:keys [value var-name target-type runtime-target-type]}]
  (let [v (eval-node ctx value)
        ;; A refinement target is tested as its base class (nex.walker ran its
        ;; predicate in the checker it wrapped the value in).
        target-type (or runtime-target-type target-type)
        target-name (if (map? target-type) (:base-type target-type) target-type)
        runtime-name (runtime-type-name v)
        ;; A generic instance carries a specialized name ("Some[Integer]") while
        ;; the target is the base class ("Some"); compare on the base too.
        runtime-base (when (string? runtime-name)
                       (if-let [i (clojure.string/index-of runtime-name "[")]
                         (subs runtime-name 0 i)
                         runtime-name))
        ;; `boolean`: a failed convert is false, never the nil an `and`/`or`
        ;; chain would otherwise yield.
        ;; An imported Java class, when no Nex class has the name: a Java
        ;; object has no Nex type name to compare, so test it as Java does.
        java-class (when (and (string? target-name) (not (lookup-class-if-exists ctx target-name)))
                     (bi/resolve-imported-java-class ctx target-name))
        ok? (boolean
             (and (some? v)
                  (string? target-name)
                  (or (and java-class (instance? java-class v))
                      (convert-compatible-runtime? ctx runtime-name target-name)
                      (convert-compatible-runtime? ctx runtime-base target-name))
                  ;; ...and the type arguments, when the target names them.
                  (generic-value-type-args-compatible?
                   ctx v target-name
                   (when (map? target-type)
                     (or (:type-args target-type) (:type-params target-type))))))]
    (env-define (:current-env ctx) var-name (if ok? v nil))
    ok?))

;; `?<expr> as <name>` (object test): simpler than :convert above — no
;; runtime type-compatibility check needed, since the typechecker already
;; proved <expr>'s static type is detachable, so all that's left at runtime
;; is a nil test. <expr> is evaluated once and <name> bound to its value
;; (nil or not) in the current dynamic scope, same as :convert does, so the
;; binding is visible to the rest of the `if`/`elseif`/`until` block sharing
;; this ctx.
(defmethod eval-node :attached-test
  [ctx {:keys [value var-name]}]
  (let [v (eval-node ctx value)]
    (env-define (:current-env ctx) var-name v)
    (some? v)))

(defmethod eval-node :if
  [ctx {:keys [condition then elseif else] :as node}]
  (maybe-debug-pause ctx node)
  ;; Evaluate condition, then elseif chain, then optional else. Each branch
  ;; runs in its own scope, so a `let` inside it shadows rather than
  ;; overwriting an outer variable of the same name.
  (let [run-branch (fn [stmts]
                     (let [branch-ctx (assoc ctx :current-env (make-env (:current-env ctx)))]
                       (last (mapv #(eval-node branch-ctx %) stmts))))
        cond-val (eval-node ctx condition)]
    (if cond-val
      (run-branch then)
      (if-let [matched (some (fn [clause]
                               (when (eval-node ctx (:condition clause))
                                 clause))
                             elseif)]
        (run-branch (:then matched))
        (when else
          (run-branch else))))))

(defmethod eval-node :case
  [ctx {:keys [expr clauses else]}]
  (maybe-debug-pause ctx {:type :case :expr expr :clauses clauses :else else})
  (let [val (eval-node ctx expr)
        matched (loop [cs clauses]
                  (if (empty? cs)
                    ::no-match
                    (let [{:keys [values body]} (first cs)]
                      (if (some #(= val (eval-node ctx %)) values)
                        (eval-node ctx body)
                        (recur (rest cs))))))]
    (if (= matched ::no-match)
      (if else
        (eval-node ctx else)
        (throw (ex-info "No matching case and no else clause"
                        {:value val})))
      matched)))

(defmethod eval-node :match
  [ctx {:keys [expr clauses else] :as node}]
  (maybe-debug-pause ctx {:type :match :expr expr :clauses clauses :else else})
  (let [val (eval-node ctx expr)
        val-class (or (when (nex-object? val) (:class-name val))
                      (compiled-runtime-class-name ctx val))
        ;; A generic instance carries its specialized name (e.g. "Ok[Integer,String]")
        ;; while a `when` clause names the base class ("Ok"), so compare on the
        ;; base name too.
        val-class-base (when val-class
                         (if-let [i (clojure.string/index-of val-class "[")]
                           (subs val-class 0 i)
                           val-class))
        matched (some (fn [{:keys [class-name var-name bindings guard body generic-args]}]
                        (when (and val-class
                                   (or (= val-class class-name)
                                       (= val-class-base class-name)
                                       (is-parent? ctx val-class class-name)
                                       (is-parent? ctx val-class-base class-name))
                                   ;; A clause naming type arguments matches only
                                   ;; a value instantiated with them.
                                   (generic-value-type-args-compatible?
                                    ctx val class-name generic-args))
                          (let [match-env (make-env (:current-env ctx))
                                match-ctx (assoc ctx :current-env match-env)]
                            (env-define match-env var-name val)
                            ;; Destructure bindings run before the guard, so the
                            ;; guard may reference the bound field names.
                            (doseq [b bindings] (eval-node match-ctx b))
                            ;; A false guard falls through to the next clause.
                            (when (or (nil? guard) (eval-node match-ctx guard))
                              [:matched (last (map #(eval-node match-ctx %) body))]))))
                      clauses)]
    (if matched
      (second matched)
      (if else
        (last (map #(eval-node ctx %) else))
        ;; :match, which match, for `nex verify` (nex.confirm/breaks?)
        (throw (ex-info "No matching clause in match"
                        {:value val :builtin-kind "No_Matching_Clause" :match node}))))))

(defmethod eval-node :select
  [ctx {:keys [clauses else timeout] :as node}]
  (let [prepared (mapv #(prepare-select-clause ctx %) clauses)
        timeout-ms-val (when timeout (timeout-ms (eval-node ctx (:duration timeout))))
        deadline (when timeout-ms-val (+ (current-time-ms) timeout-ms-val))]
    (loop []
      (if-let [[clause outcome] (some (fn [prepared-clause]
                                        (when-let [outcome (attempt-select-clause prepared-clause)]
                                          [prepared-clause outcome]))
                                      prepared)]
        (execute-select-body ctx (:body clause) (:alias clause) (:value outcome))
        (if else
          (last (map #(eval-node ctx %) else))
          (if (and deadline (>= (current-time-ms) deadline))
            (last (map #(eval-node ctx %) (:body timeout)))
            (do
              (sleep-select-step!)
              (recur))))))))

(defmethod eval-node :loop
  [ctx {:keys [init invariant variant until body] :as node}]
  (maybe-debug-pause ctx {:type :loop :init init :invariant invariant :variant variant :until until :body body})
  (let [loop-env (make-env (:current-env ctx))
        loop-ctx (assoc ctx :current-env loop-env)]
    ;; Execute initialization statements inside the loop scope.
    (doseq [stmt init]
      (eval-node loop-ctx stmt))

    ;; Loop until the 'until' condition becomes true
    (loop [last-result nil
           prev-variant nil
           iteration 0]
      (stop-if-interrupted ctx)
      ;; Check invariant before iteration (if present)
      (when invariant
        (noting-failure ctx :loop node (if (zero? iteration) :entry :kept)
          (check-assertions loop-ctx invariant Loop-invariant)))

      ;; Check exit condition
      (let [until-val (eval-node loop-ctx until)]
        (if until-val
          ;; Exit loop
          last-result
          ;; Continue loop
          (let [;; Evaluate variant before body (if present)
                curr-variant (when variant (eval-node loop-ctx variant))

                ;; Check variant is non-negative (Eiffel semantics: a bounded-below
                ;; variant is what makes strict decrease a termination argument)
                _ (when (and variant (neg? curr-variant))
                    (noting-failure ctx :loop node :variant
                    (throw (ex-info "Loop variant must be non-negative"
                                    (cond-> {:builtin-kind "Variant_Violation"
                                             :iteration iteration
                                             :current-variant curr-variant}
                                      (ctx-routine loop-ctx) (assoc :routine (ctx-routine loop-ctx)))))))

                ;; Check variant decreases (if present and not first iteration)
                _ (when (and variant prev-variant)
                    (when-not (< curr-variant prev-variant)
                      (noting-failure ctx :loop node :variant
                      (throw (ex-info "Loop variant must decrease"
                                      (cond-> {:builtin-kind "Variant_Violation"
                                               :iteration iteration
                                               :previous-variant prev-variant
                                               :current-variant curr-variant}
                                        (ctx-routine loop-ctx) (assoc :routine (ctx-routine loop-ctx))))))))

                ;; Execute loop body in a NEW scope each iteration
                ;; This ensures 'let' creates shadowed variables that don't persist
                ;; while plain ':=' can still update variables in parent scopes
                body-env (make-env (:current-env loop-ctx))
                body-ctx (assoc loop-ctx :current-env body-env)
                result (last (map #(eval-node body-ctx %) body))]

            ;; Check invariant after iteration (if present)
            (when invariant
              (noting-failure ctx :loop node :kept
                (check-assertions loop-ctx invariant Loop-invariant)))

            ;; Recur with new state
            (recur result curr-variant (inc iteration))))))))

(defmethod eval-node :statement
  [ctx node]
  ;; Statement wrapper - just evaluate the inner node
  (eval-node ctx node))

(defmethod eval-node :binary
  [ctx {:keys [operator left right] :as node}]
  (cond
    ;; Short-circuit logical operators: the right operand is evaluated only
    ;; when the left does not already determine the result (matches the JVM
    ;; compiler's `emit-boolean-short-circuit!`).
    (= operator "and")
    (let [left-val (eval-node ctx left)]
      (if left-val (eval-node ctx right) left-val))

    (= operator "or")
    (let [left-val (eval-node ctx left)]
      (if left-val left-val (eval-node ctx right)))

    ;; `a implies b` is true when a is false, without evaluating b.
    (= operator "implies")
    (if (eval-node ctx left) (eval-node ctx right) true)

    (exact/marked? node)
    (eval-exact-binary ctx node)

    :else
    (binary-on-values ctx node (eval-node ctx left) (eval-node ctx right))))

(defn- binary-on-values
  "NODE, a binary operation other than `and`, `or` and `implies`, on the
   values its operands gave."
  [ctx {:keys [operator] :as node} left-val right-val]
      (cond
        (and (= operator "+")
             (or (rt/nex-string? left-val) (rt/nex-string? right-val)))
        (rt/str-concat (concat-string-value ctx left-val)
                       (concat-string-value ctx right-val))

        ;; Value equality honours a user-defined `equals` when an object is
        ;; involved; `==`/`!=` keep identity semantics in apply-binary-op.
        (and (or (= operator "=") (= operator "/="))
             (or (nex-object? left-val) (nex-object? right-val)))
        (let [eq (nex-objects-equal? ctx left-val right-val)]
          (if (= operator "=") eq (not eq)))

        ;; Ordering on a Comparable object dispatches through its `compare`
        ;; feature (result vs 0), matching the JVM backend. Without this the
        ;; operand would fall to `nex-ordering-compare`, which lexically orders
        ;; the object's printed form — giving results unrelated to `compare`.
        (and (#{"<" "<=" ">" ">="} operator)
             (object-defines-compare? ctx left-val))
        (let [c (nex-value-compare ctx left-val right-val)]
          (case operator
            "<"  (neg? c)
            "<=" (not (pos? c))
            ">"  (pos? c)
            ">=" (not (neg? c))))

        ;; An arithmetic operator on an object is sugar for the feature the class
        ;; aliased to it. Routing through :call means the feature's contracts run
        ;; exactly as they would at an explicit call site. What fails in it is
        ;; noted as the operator's failure, as a built-in one's is: the call
        ;; made up here has no place in the program's text (nex.confirm).
        :else
        (if-let [feature (and (walker/aliasable-operators operator)
                              (operator-alias-target ctx left-val operator))]
          (noting-failure ctx :operation node nil
            (eval-node ctx {:type :call
                            :target {:type :literal :value left-val}
                            :method feature
                            :args [{:type :literal :value right-val}]}))
          (noting-failure ctx :operation node nil
            (apply-binary-op operator left-val right-val)))))

(defn- exact-plain-integer?
  "Whether V is a Long or an exact BigInteger: unary minus keeps an
   Integer16's or Integer32's type, so it is exact only on these (and on a
   Byte, which cannot overflow)."
  [v]
  (or (instance? Long v) (rt/exact-big? v) (instance? Short v)))

(defn- eval-exact-binary
  [ctx {:keys [operator left right] :as node}]
  (let [big-ok? (identical? *exact-operand* node)]
    (if-not (exact/needs-exact? big-ok? [left right])
      (binary-on-values ctx node (eval-node ctx left) (eval-node ctx right))
  (let [left-val (eval-operand ctx left)
        right-val (eval-operand ctx right)]
    (cond
      (and (exact/arithmetic? operator) (rt/exact-integer? left-val) (rt/exact-integer? right-val))
      (exact-result ctx node big-ok?
                    (noting-failure ctx :operation node nil
                      (rt/exact-arithmetic operator left-val right-val)))

      ;; A comparison, or Real arithmetic: a BigInteger is the number it is,
      ;; and becomes the double nearest it beside a Real.
      (and (rt/nex-numeric? left-val) (rt/nex-numeric? right-val))
      (binary-on-values ctx node left-val right-val)

      ;; Anything else uses each value as an Integer.
      :else
      (binary-on-values ctx node
                        (exact-result ctx left false left-val)
                        (exact-result ctx right false right-val)))))))

(defn- eval-exact-feature
  "A marked call of `abs`, `min` or `max` (nex.exact/integer-features): on an
   Integer, exact; on anything else, the call it is."
  [ctx {:keys [target method args] :as node}]
  (let [big-ok? (identical? *exact-operand* node)
        named? (string? target)
        ;; A name may be a class's (a static call) or a Java class's.
        plain-name? (and named?
                         (not (:with-java? ctx))
                         (nil? (lookup-class-if-exists ctx target)))
        target-val (cond
                     (not named?) (eval-operand ctx target)
                     plain-name? (eval-node ctx {:type :identifier :name target})
                     :else ::other)]
    ;; Not a Byte's: its abs is a Byte.
    (if (and (not= ::other target-val) (or (instance? Long target-val) (rt/exact-big? target-val)))
      (let [arg-vals (mapv #(eval-operand ctx %) args)]
        (if (every? rt/exact-integer? arg-vals)
          (exact-result ctx node big-ok?
                        (case method
                          "abs" (rt/exact-abs target-val)
                          "min" (rt/exact-min target-val (first arg-vals))
                          "max" (rt/exact-max target-val (first arg-vals))))
          (eval-call-with-target ctx (assoc node :target {:type :literal :value (rt/exact-narrow target-val)})
                                 (mapv rt/exact-narrow arg-vals))))
      (if (or (= ::other target-val) named?)
        ;; Reading a name again changes nothing.
        (eval-node ctx (dissoc node :exact))
        (eval-call-with-target ctx (assoc node :target {:type :literal :value (rt/exact-narrow target-val)})
                               (mapv #(eval-node ctx %) args))))))

(defmethod eval-node :unary
  [ctx {:keys [operator expr] :as node}]
  (if (and (exact/marked? node) (= "-" operator)
           (exact/needs-exact? (identical? *exact-operand* node) [expr]))
    (let [big-ok? (identical? *exact-operand* node)
          val (eval-operand ctx expr)]
      (if (exact-plain-integer? val)
        (exact-result ctx node big-ok? (rt/exact-negate val))
        (noting-failure ctx :operation node nil
          (apply-unary-op operator (rt/exact-narrow val)))))
    (let [val (eval-node ctx expr)]
      (noting-failure ctx :operation node nil
        (apply-unary-op operator val)))))

(defmethod eval-node :integer
  [_ctx {:keys [value] :as node}]
  ;; Prefer the exact decimal string when present: the AST is parsed on the JVM
  ;; and may be transferred to JS, where a literal above 2^53 would lose precision
  ;; as a `number`. `:value-str` round-trips the full 64-bit value into a BigInt.
  (->nex-integer (or (:value-str node) value)))

(defmethod eval-node :byte
  [_ctx {:keys [value]}]
  (rt/->nex-byte value))

(defmethod eval-node :int16
  [_ctx {:keys [value]}]
  (rt/->nex-int16 value))

(defmethod eval-node :int32
  [_ctx {:keys [value]}]
  (rt/->nex-int32 value))

(defmethod eval-node :real
  [_ctx {:keys [value]}]
  value)

(defmethod eval-node :boolean
  [_ctx {:keys [value]}]
  value)

(defmethod eval-node :char
  [_ctx {:keys [value]}]
  (rt/->nex-char value))

(defmethod eval-node :string
  [_ctx {:keys [value]}]
  ;; Plain unless the text holds a character outside the BMP (see
  ;; nex.types.runtime "Strings").
  (rt/->nex-string value))

(defmethod eval-node :nil
  [_ctx _node]
  nil)

(defmethod eval-node :array-literal
  [ctx {:keys [elements]}]
  ;; Evaluate all elements and return as a mutable array
  (nex-array-from (mapv #(eval-node ctx %) elements)))

(defmethod eval-node :set-literal
  [ctx {:keys [elements]}]
  (nex-set-from (mapv #(eval-node ctx %) elements)))

(defmethod eval-node :map-literal
  [ctx {:keys [entries]}]
  ;; Evaluate all key-value pairs and return as a mutable map
  (nex-map-from (mapv (fn [{:keys [key value]}]
                        [(eval-node ctx key) (eval-node ctx value)])
                      entries)))

(defmethod eval-node :identifier
  [ctx {:keys [name]}]
  (let [val (try
              (env-lookup (:current-env ctx) name)
              (catch Exception _ ::not-found))]
    (if (not= val ::not-found)
      val
      ;; Not in env - check if it's a zero-arg method on current object
      (if-let [current-class-name (:current-class-name ctx)]
        (let [class-def (lookup-class ctx current-class-name)]
          (if-let [constant (lookup-class-constant ctx class-def name)]
            (eval-class-constant ctx (:declaring-class constant class-def) name)
            (if-let [current-obj (:current-object ctx)]
              ;; The existence check must start from the object's *actual*
              ;; runtime class, not `class-def` (the class whose source
              ;; happens to be executing): a method declared -- possibly
              ;; `deferred` -- on an ancestor and only implemented by a more-
              ;; derived class is reachable from an inherited method's body
              ;; exactly the way an external call reaches it, but searching
              ;; upward from `class-def` only ever finds an override *above*
              ;; it, never one below in the object's own subclass, so a
              ;; template method calling a still-abstract sibling feature
              ;; threw "Undefined variable" instead of dispatching to the
              ;; real object's override -- even though the call just below,
              ;; once this confirms a method by this name exists somewhere
              ;; reachable, already dispatches on `current-obj` correctly.
              (let [method-lookup (lookup-method-with-inheritance ctx
                                                                  (or (lookup-class ctx (:class-name current-obj))
                                                                      class-def)
                                                                  name
                                                                  0
                                                                  current-class-name)]
                (if method-lookup
                  ;; It's a method - invoke it (implicit this), exactly as the
                  ;; same call written `name()` is: on the object's live
                  ;; fields, writing them back afterwards, and unqualified, so
                  ;; with no invariant check on exit.
                  (eval-call-without-target ctx name [] nil [])
                  (throw (ex-info (str "Undefined variable: " name)
                                  {:var-name name}))))
              (throw (ex-info (str "Undefined variable: " name)
                              {:var-name name})))))
        (throw (ex-info (str "Undefined variable: " name)
                        {:var-name name}))))))

(defn get-all-fields
  "Get all fields from a class and its parents"
  [ctx class-def]
  (let [;; Get fields from parents first
        parent-fields (when-let [parents (get-parent-classes ctx class-def)]
                        (mapcat (fn [parent-info]
                                  (get-all-fields ctx (:class-def parent-info)))
                                parents))
        ;; Get fields from current class
        current-fields (->> (:body class-def)
                            (mapcat (fn [section]
                                      (when (= (:type section) :feature-section)
                                        (:members section))))
                            (filter #(and (= (:type %) :field)
                                          (not (:constant? %)))))]
    (concat parent-fields current-fields)))

(defn lookup-constructor
  "Look up a constructor by name in a class"
  [class-def constructor-name]
  (->> (:body class-def)
       (mapcat (fn [section]
                 (when (= (:type section) :constructors)
                   (:constructors section))))
       (filter #(= (:name %) constructor-name))
       first))

(defn lookup-constructor-with-inheritance
  "Look up a constructor by name in a class and its parent chain."
  [ctx class-def constructor-name]
  (or (some-> (lookup-constructor class-def constructor-name)
              (assoc :source-class class-def))
      (some (fn [{:keys [class-def]}]
              (lookup-constructor-with-inheritance ctx class-def constructor-name))
            (get-parent-classes ctx class-def))))

(defn- class-has-constructors?
  "Whether CLASS-DEF declares or inherits any constructor."
  [ctx class-def]
  (boolean
   (or (some #(and (= :constructors (:type %)) (seq (:constructors %))) (:body class-def))
       (some (fn [{:keys [class-def]}] (class-has-constructors? ctx class-def))
             (get-parent-classes ctx class-def)))))

(defn- create-console-builtin
  [_ctx _constructor _args]
  {:nex-builtin-type :Console})

(defn- create-program-builtin
  [_ctx _constructor _args]
  (rt/nex-program))

(defn- create-process-builtin
  [ctx constructor args]
  (let [arg-values (mapv #(eval-node ctx %) args)]
    (cond
      (or (nil? constructor) (= constructor "self"))
      (do
        (when (seq arg-values)
          (throw (ex-info "create Process expects no arguments"
                          {:class-name "Process" :constructor constructor})))
        (nex-process-self))

      (= constructor "command")
      (do
        (when-not (<= 1 (count arg-values) 2)
          (throw (ex-info "Process.command expects 1 or 2 arguments"
                          {:class-name "Process" :constructor constructor})))
        (if (= 2 (count arg-values))
          (nex-process-command (first arg-values) (second arg-values))
          (nex-process-command (first arg-values))))

      :else
      (throw (ex-info (str "Constructor not found: Process." constructor)
                      {:class-name "Process" :constructor constructor})))))

(defn- create-array-builtin
  [ctx constructor args]
  (let [arg-values (mapv #(eval-node ctx %) args)]
    (cond
      (nil? constructor) (nex-array)
      (= constructor "filled")
      (let [[size value] arg-values]
        (when-not (integer? size)
          (throw (ex-info "Array.filled requires an Integer size"
                          {:class-name "Array" :constructor constructor})))
        (when (neg? size)
          (throw (ex-info "Array size must be non-negative"
                          {:class-name "Array" :constructor constructor})))
        (nex-array-from (vec (repeat size value))))
      :else
      (throw (ex-info (str "Constructor not found: Array." constructor)
                      {:class-name "Array" :constructor constructor})))))

(defn- create-map-builtin
  [ctx constructor args]
  (let [arg-values (mapv #(eval-node ctx %) args)]
    (cond
      (nil? constructor) (nex-map)
      (= constructor "from_entries")
      (let [source (first arg-values)]
        (when-not (and (= 1 (count arg-values)) (nex-array? source))
          (throw (ex-info "Map.from_entries requires an Array of Map_Entry"
                          {:class-name "Map" :constructor constructor})))
        (let [m (nex-map)]
          (doseq [entry source]
            (when-not (rt/nex-map-entry? entry)
              (throw (ex-info "Map.from_entries requires an Array of Map_Entry"
                              {:class-name "Map" :constructor constructor})))
            (rt/nex-map-put m (:key entry) (:value entry)))
          m))
      :else (throw (ex-info (str "Constructor not found: Map." constructor)
                            {:class-name "Map" :constructor constructor})))))

(defn- create-map-entry-builtin
  [ctx constructor args]
  (when-not (= constructor "make")
    (throw (ex-info (if constructor
                      (str "Constructor not found: Map_Entry." constructor)
                      "create Map_Entry needs a key and a value: create Map_Entry.make(key, value)")
                    {:class-name "Map_Entry" :constructor constructor})))
  (when-not (= 2 (count args))
    (throw (ex-info "Map_Entry.make expects 2 arguments (key, value)"
                    {:class-name "Map_Entry" :constructor constructor})))
  (let [[k v] (mapv #(eval-node ctx %) args)]
    (bi/make-map-entry k v)))

(defn- create-min-heap-builtin
  [ctx constructor args]
  (let [arg-values (mapv #(eval-node ctx %) args)]
    (cond
      (or (nil? constructor) (= constructor "empty"))
      (do
        (when (seq arg-values)
          (throw (ex-info "Min_Heap.empty expects no arguments"
                          {:class-name "Min_Heap" :constructor constructor})))
        (make-min-heap nil))

      (= constructor "from_comparator")
      (do
        (when-not (= 1 (count arg-values))
          (throw (ex-info "Min_Heap.from_comparator expects 1 argument"
                          {:class-name "Min_Heap" :constructor constructor})))
        (make-min-heap (first arg-values)))

      :else
      (throw (ex-info (str "Constructor not found: Min_Heap." constructor)
                      {:class-name "Min_Heap" :constructor constructor})))))

(defn- create-single-arg-atomic
  "Builds a `create <Class>.make(value)` handler for the atomic builtins:
   all four (Atomic_Integer, Atomic_Integer64, Atomic_Boolean,
   Atomic_Reference) share this same one-arg-named-'make' shape, differing
   only in the class name (for error messages) and the underlying atomic
   constructor to call."
  [class-name make-fn]
  (fn [ctx constructor args]
    (let [arg-values (mapv #(eval-node ctx %) args)]
      (when-not (= constructor "make")
        (throw (ex-info (str "Constructor not found: " class-name "." constructor)
                        {:class-name class-name :constructor constructor})))
      (when-not (= 1 (count arg-values))
        (throw (ex-info (str class-name ".make expects 1 argument")
                        {:class-name class-name :constructor constructor})))
      (make-fn (first arg-values)))))

(defn- create-channel-builtin
  [ctx constructor args]
  (let [arg-values (mapv #(eval-node ctx %) args)]
    (cond
      (nil? constructor) (make-channel)
      (= constructor "with_capacity")
      (let [capacity (first arg-values)]
        (when-not (integer? capacity)
          (throw (ex-info "Channel.with_capacity requires an Integer capacity"
                          {:class-name "Channel" :constructor constructor})))
        (when (neg? capacity)
          (throw (ex-info "Channel capacity must be non-negative"
                          {:class-name "Channel" :constructor constructor})))
        (make-channel capacity))
      :else
      (throw (ex-info (str "Constructor not found: Channel." constructor)
                      {:class-name "Channel" :constructor constructor})))))

(defn- create-set-builtin
  [ctx constructor args]
  (let [arg-values (mapv #(eval-node ctx %) args)]
    (cond
      (nil? constructor) (nex-set)
      (= constructor "from_array") (let [source (first arg-values)]
                                     (cond
                                       (nex-array? source) (nex-set-from source)
                                       (sequential? source) (nex-set-from source)
                                       :else (throw (ex-info "Set.from_array requires an array"
                                                             {:class-name "Set"}))))
      :else (throw (ex-info (str "Constructor not found: Set." constructor)
                            {:class-name "Set" :constructor constructor})))))

(defn- create-string-builtin
  [ctx constructor args]
  (let [arg-values (mapv #(eval-node ctx %) args)]
    (when-not (= constructor "from_bytes")
      (throw (ex-info (str "Constructor not found: String." constructor)
                      {:class-name "String" :constructor constructor})))
    (when-not (= 1 (count arg-values))
      (throw (ex-info "String.from_bytes expects 1 argument"
                      {:class-name "String" :constructor constructor})))
    (rt/string-from-bytes (first arg-values))))

(def ^:private create-builtin-dispatch
  "class-name -> (fn [ctx constructor args] ...): the built-in-type half of
   `eval-node :create`. A class name with no entry here is a user-defined
   (or Java interop) class, handled by `create-user-object`."
  {"Console"          create-console-builtin
   "Program"          create-program-builtin
   "Process"          create-process-builtin
   "Array"            create-array-builtin
   "Map"              create-map-builtin
   "Map_Entry"        create-map-entry-builtin
   "Min_Heap"         create-min-heap-builtin
   "Atomic_Integer"   (create-single-arg-atomic "Atomic_Integer" make-atomic-integer)
   "Atomic_Integer64" (create-single-arg-atomic "Atomic_Integer64" make-atomic-integer64)
   "Atomic_Boolean"   (create-single-arg-atomic "Atomic_Boolean" make-atomic-boolean)
   "Atomic_Reference" (create-single-arg-atomic "Atomic_Reference" make-atomic-reference)
   "Channel"          create-channel-builtin
   "String"           create-string-builtin
   "Set"              create-set-builtin})

(defn- resolve-effective-class-name
  "The registry key `create ClassName[T, ...]` resolves to: the already-
   specialized class if present, otherwise a freshly specialized class-def
   registered under this reference's own spec-name (which may differ from the
   template's when reached through an alias or qualified name)."
  [ctx class-name generic-args]
  (if (seq generic-args)
    (let [spec-name (specialized-class-name class-name generic-args)]
      (if (lookup-specialized-class ctx spec-name)
        spec-name
        (let [template (get @(:classes ctx) class-name)]
          (when-not template
            (throw (ex-info (str "Undefined template class: " class-name)
                            {:class-name class-name})))
          (when-not (:generic-params template)
            (throw (ex-info (str "Class " class-name " is not generic")
                            {:class-name class-name})))
          (when (not= (count (:generic-params template)) (count generic-args))
            (throw (ex-info (str "Type argument count mismatch for " class-name
                                 ": expected " (count (:generic-params template))
                                 ", got " (count generic-args))
                            {:class-name class-name
                             :expected (count (:generic-params template))
                             :got (count generic-args)})))
          ;; specialize-class computes its own internal spec-name from the
          ;; TEMPLATE's own :name (:template-name, e.g. "Box") — unrelated to
          ;; how THIS call reached it. Through an alias (`intern .../Box as
          ;; BA`) that produces "Box[Integer]" while `spec-name` here is
          ;; "BA[Integer]": a real class-def gets registered, but under a
          ;; different key than the caller is about to look up, so object
          ;; creation falls through to the Java-interop fallback and fails
          ;; with "Undefined class". Re-stamping :name to `spec-name` makes
          ;; the registry key match what callers through THIS reference ask
          ;; for; :template-name is untouched.
          (let [specialized (assoc (specialize-class template generic-args) :name spec-name)]
            (register-specialized-class ctx specialized)
            spec-name))))
    class-name))

(defn- run-user-constructor
  "Execute CLASS-DEF's CONSTRUCTOR against ARGS in a fresh constructor env
   (fields bound first, then params so they shadow), checking pre/post
   conditions, and return the resulting field map."
  [ctx class-def class-name effective-class-name constructor args initial-field-map]
  (let [ctor-def (lookup-constructor-with-inheritance ctx class-def constructor)]
    (when-not ctor-def
      (throw (ex-info (if (class-has-constructors? ctx class-def)
                        (str "Constructor not found: " class-name "." constructor)
                        ;; e.g. `create Resign.make` for a union variant with
                        ;; no data, which has no constructor.
                        (str "Class " class-name " has no constructors; create it with `create "
                             class-name "`"))
                      {:class-name class-name :constructor constructor})))
    (let [ctor-env (make-env (:current-env ctx))
          ;; An inherited constructor runs along the path to its class.
          path (or (ancestor-path ctx class-def (:name (:source-class ctor-def))) [])
          view (frame-view ctx class-def path)
          _ (bind-fields! ctor-env initial-field-map view)
          _ (bind-class-constants! ctx ctor-env class-def)
          ;; Params bound after fields so a param shadows a same-named field.
          params (:params ctor-def)
          arg-values (mapv #(eval-node ctx %) args)
          _ (when params
              (doseq [[param arg-val] (map vector params arg-values)]
                (env-define ctor-env (:name param) arg-val)))
          temp-obj (make-object effective-class-name initial-field-map)
          source-class-name (:name (:source-class ctor-def))
          new-ctx (-> ctx
                      (assoc :current-env ctor-env)
                      (assoc :current-object temp-obj)
                      (assoc :current-class-name source-class-name)
                      (assoc :current-path path)
                      (assoc :current-view view)
                      (assoc :current-method-name constructor)
                      (assoc :current-routine (routine-name source-class-name ctor-def constructor))
                      (assoc :in-constructor? true)
                      (update :debug-stack (fnil conj [])
                              {:class source-class-name
                               :method (or constructor "make")
                               :env ctor-env
                               :arg-names (set (map :name (or params [])))
                               :field-names (set (map name (keys initial-field-map)))
                               :source (:debug-source ctx)})
                      (assoc :debug-depth (inc (or (:debug-depth ctx) 0))))
          _ (when-let [require-assertions (:require ctor-def)]
              (check-assertions new-ctx require-assertions Precondition))
          _ (when-let [entered (:on-routine-entered ctx)]
              (entered new-ctx))
          old-values (when-not (:skip-contracts? ctx)
                       (record-old-values new-ctx (:ensure ctor-def)))
          _ (with-recursion-variant
              new-ctx ctor-def
              #(if-let [rescue (:rescue ctor-def)]
                 (eval-body-with-rescue new-ctx (:body ctor-def) rescue)
                 (doseq [stmt (:body ctor-def)]
                   (eval-node new-ctx stmt))))
          ;; Read the (possibly mutated) field values back out of the env.
          updated-fields (read-fields ctor-env initial-field-map view)
          _ (when-let [ensure-assertions (:ensure ctor-def)]
              (check-assertions (assoc new-ctx :old-values old-values)
                                ensure-assertions Postcondition))]
      updated-fields)))

(defn- create-user-object
  [ctx class-name generic-args constructor args]
  (let [effective-class-name (resolve-effective-class-name ctx class-name generic-args)
        class-def (lookup-class-if-exists ctx effective-class-name)
        _ (when (and class-def (:deferred? class-def))
            (throw (ex-info (str "Cannot instantiate deferred class: " class-name)
                            {:class-name class-name
                             :deferred? true})))
        ;; Every field, one copy per path to its class, at its zero value
        initial-field-map (when class-def (initial-field-map ctx class-def))
        ;; If a constructor is specified, call it and update fields
        final-field-map (when class-def
                          (if constructor
                            (run-user-constructor ctx class-def class-name effective-class-name
                                                  constructor args initial-field-map)
                            ;; No constructor: use default initialization
                            initial-field-map))
        ;; Create the final object
        obj (when class-def
              (make-object effective-class-name final-field-map))]

    ;; Check class invariant with object fields in scope
    (if class-def
      (do
        (check-object-invariant ctx class-def obj
                                (when constructor
                                  (when-let [ctor-def (lookup-constructor-with-inheritance
                                                       ctx class-def constructor)]
                                    (routine-name (:name (:source-class ctor-def))
                                                  ctor-def constructor))))
        ;; Return the object
        obj)
      ;; Java interop fallback (CLJ only)
      (java-create-object ctx class-name (mapv #(eval-node ctx %) args)))))

(defmethod eval-node :create
  [ctx {:keys [class-name generic-args constructor args] :as node}]
  (noting-failure ctx :call node nil (create-node ctx node)))

(defn- create-node
  [ctx {:keys [class-name generic-args constructor args]}]
  ;; The typechecker rejects these too; this is for when it is off (the REPL's
  ;; default), where they otherwise failed as "Undefined class" or, for Any,
  ;; quietly made an object.
  (when-let [msg (bootstrap/non-creatable-message
                  class-name (lookup-class-if-exists ctx class-name))]
    (throw (ex-info msg {:class-name class-name})))
  ;; Program became a builtin type after programs could already have a class
  ;; called Program; such a class keeps its meaning.
  (if-let [handler (and (not (and (= "Program" class-name)
                                  (lookup-class-if-exists ctx class-name)))
                        (get create-builtin-dispatch class-name))]
    (handler ctx constructor args)
    (create-user-object ctx class-name generic-args constructor args)))

(defmethod eval-node :spawn
  [ctx {:keys [body]}]
  (conc/spawn-task
   (fn []
     (let [spawn-env (make-env (:current-env ctx))
           _ (env-define spawn-env "result" nil)
           spawn-ctx (assoc ctx :current-env spawn-env)]
       (doseq [stmt body]
         (eval-node spawn-ctx stmt))
       ;; "__result_assigned__" is always written via env-define (local
       ;; to whatever env the assignment statement is CURRENTLY executing
       ;; in — see eval-node :assign/:let), never env-set!, so it never
       ;; propagates up from a nested env-creating construct (an `if`, an
       ;; existing scoped-block, or now a spawn's own rescue arm) back to
       ;; spawn-env the way "result" itself correctly does via env-set!'s
       ;; parent-chain walk. Falling back to a direct "result" read when
       ;; the flag is missing (mirroring method-result-value's own,
       ;; already-correct fallback) avoids silently discarding a value
       ;; that genuinely was assigned, just from inside such a construct.
       (let [result-flag (try
                           (env-lookup spawn-env "__result_assigned__")
                           (catch Exception _ ::not-found))]
         (if (= result-flag "result")
           (env-lookup spawn-env "result")
           (let [res (try (env-lookup spawn-env "result")
                           (catch Exception _ ::not-found))]
             (when (not= res ::not-found) res))))))
   concurrent-executor))

(defmethod eval-node :literal
  [_ctx node]
  ;; Handle literal values that might be passed directly
  (cond
    (string? node) node
    (map? node) (:value node)
    :else node))

;; `old e` is the value E had on entry, recorded by record-old-values, or
;; the exception evaluating it raised then.
(defmethod eval-node :old
  [ctx {:keys [expr] :as node}]
  (let [v (get (:old-values ctx) expr ::missing)]
    (cond
      (= ::missing v) (throw (ex-info "'old' can only be used in postconditions"
                                      {:expr expr}))
      (instance? OldFailure v) (throw (:exception v))
      ;; recorded exactly (record-old-values)
      (exact/marked? node) (exact-result ctx node (identical? *exact-operand* node) v)
      :else v)))

(defmethod eval-node :with
  [ctx {:keys [target body]}]
  (when (= target "java")
    (let [ctx' (assoc ctx :with-java? true)]
      (doseq [stmt body] (eval-node ctx' stmt)))))

(defmethod eval-node :default
  [ctx node]
  ;; If it's a plain string (identifier), look it up
  (if (string? node)
    (env-lookup (:current-env ctx) node)
    (throw (ex-info (str "Cannot evaluate node type: " (or (:type node) (type node)))
                    {:node node}))))

;;
;; Public API
;;

(defn interpret
  "Interpret an AST and return the context with results."
  [ast]
  (let [ctx (make-context)]
    (eval-node ctx ast)
    ctx))

(defn interpret-and-get-output
  "Interpret an AST and return the output as a vector of strings."
  [ast]
  (let [ctx (interpret ast)]
    @(:output ctx)))

(defn run
  "Interpret an AST, returning what it printed. The program's output has already
   been written as it ran (see `add-output`); this only collects it."
  [ast]
  (interpret-and-get-output ast))

;; ---------------------------------------------------------------------------
;; Engine-hook registration: give the extracted builtin library
;; (nex.types.builtins) this engine's object representation and evaluator.
;; ---------------------------------------------------------------------------
(bi/set-engine-hooks!
 {:nex-object? nex-object?
  :make-object make-object
  :object-equals-override object-equals-override
  :call-object-method (fn [ctx obj method args]
                        (eval-node ctx {:type :call
                                        :target {:type :literal :value obj}
                                        :method method
                                        :args (mapv (fn [v] {:type :literal :value v}) args)}))
  :add-output add-output
  :is-parent? is-parent?
  :user-to-string (fn [ctx value]
                    (or
                     ;; A compiled object (an instance of a generated JVM class, which
                     ;; the REPL can hand to the interpreter) renders through its own
                     ;; compiled `to_string`, when it defines one.
                     (when (and ctx
                                value
                                (not (or (nex-object? value) (rt/nex-string? value) (number? value)
                                         (boolean? value) (rt/nex-char? value) (coll? value)
                                         (map? value)))
                                ((requiring-resolve 'nex.compiler.jvm.runtime/compiled-object-has-to-string?)
                                 value))
                       (let [result (runtime-resolve-call-user-method ctx value "to_string" [])]
                         (if (rt/nex-string? result) result (nex-format-value result))))
                     ;; A compiled object with no `to_string` keeps the placeholder an
                     ;; interpreter object gets, not Clojure's raw #object[...] form.
                     (when (and ctx
                                value
                                (not (or (nex-object? value) (rt/nex-string? value) (number? value)
                                         (boolean? value) (rt/nex-char? value) (coll? value)
                                         (map? value))))
                       (when-let [class-name ((requiring-resolve 'nex.compiler.jvm.runtime/compiled-object-class-name)
                                              value)]
                         (str "#<" class-name " object>")))
                     (when (and ctx (nex-object? value))
                       ;; A synthetic object whose class is not registered (a REPL closure)
                       ;; has no to_string to find; it keeps the placeholder.
                       (when-let [class-def (lookup-class-if-exists ctx (:class-name value))]
                         (when (lookup-method-with-inheritance ctx class-def "to_string" 0)
                           (let [result (eval-node ctx {:type :call
                                                        :target {:type :literal :value value}
                                                        :method "to_string"
                                                        :args []})]
                             (if (rt/nex-string? result) result (nex-format-value result))))))))})
