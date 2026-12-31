(ns nex.typechecker
  "Static type checker for Nex language"
  (:require [clojure.string :as str]
            [clojure.set :as set]
            [clojure.walk]
            [nex.ast-walk :as aw]
            [nex.extend :as extend]
            [nex.field-shadowing :as field-shadowing]
            [nex.fmt :as fmt]
            [nex.ghost :as ghost]
            [nex.intern :as intern]
            [nex.redeclare :as redeclare]
            [nex.contracts :as contracts]
            [nex.static-contracts :as static-contracts]
            [nex.ranges :as ranges]
            [nex.types.bootstrap :as bootstrap]
            [nex.types.builtins :as bi]
            [nex.refinements :as refs]))

;;
;; Type Environment
;;

(declare env-lookup-type-alias)
(declare env-lookup-type-alias-generic-params)
(declare resolve-generic-type)
(declare type-error)
(declare conversion-hint)
(declare check-no-discarded-values! check-missing-call-parens! short-source closest-spelling
         lookup-class-constructors argument-mismatch-message assignment-mismatch-message)

(def ^:dynamic *strict-undefined-targets*
  "When true, a member access / call on an unresolved bare-identifier target is a
   compile-time 'Undefined variable' error. Enabled for whole-program/file
   compilation; left off for the interactive REPL, whose incremental inputs may
   reference bindings from earlier inputs that this type-check env does not carry."
  false)

(def ^:dynamic *seen-names*
  "The names `across ... after <name>` gives the loops being checked, while
   their `until`, variant and body are (check-loop): there such a name,
   whatever it shadows, is reported as one that can be used only in the
   invariant (env-lookup-var). The statement that adds an element to it
   (nex.walker/across-seen) and the invariant see it."
  #{})

(defn- undefined-variable-message
  [name]
  (if (contains? *seen-names* name)
    (str "`" name "` names the elements the `across` has finished with: "
         "it can be used only in the loop's invariant")
    (str "Undefined variable: " name)))

(def ^:dynamic *skip-contracts?*
  "When true (`--skip-contracts`), the program runs with no precondition
   checks, so a call that breaks one may still succeed and is not rejected
   (check-constant-arguments!). A refinement type is enforced either way, so
   its constants are still checked."
  false)

(def ^:dynamic *call-sites*
  "nil, or, while `nex verify` type-checks a program (type-check's
   :call-sites? option), an atom of a vector holding each call of a routine
   with a precondition in the entry file, as record-call-site! describes it.
   nex.verify turns them into obligations."
  nil)

(def ^:dynamic *routines*
  "nil, or, while `nex verify` type-checks a program, an atom of a vector
   holding each routine with a body, as record-routine! describes it, so
   that nex.prove can prove its body against its contract."
  nil)

(def ^:dynamic *prove-classes*
  "nil, or, while `nex verify` type-checks a program, an atom of {:names
   :table}: NAMES, the program's classes whose objects nex.prove follows
   (prove-kind); TABLE, what it needs to know of each (prove-class-table)."
  nil)

(def ^:dynamic *instances*
  "While *routines* is on, an atom {name {:base b :bindings {param kind}}}
   of the instances of generic classes the program's types name, such as
   `Box[Integer]`, whose type arguments are all of kinds nex.prove follows
   (prove-kind): it follows an object of one as of a class of its own,
   whose fields of a type parameter's are of those kinds
   (docs/proposals/static-contracts.md, Generic routines and classes)."
  nil)

(def ^:dynamic *node-kinds*
  "While *routines* is on, an IdentityHashMap from each `create` of a
   program's class to the kind of what it makes (prove-kind): of which
   instance, where the class is generic."
  nil)

(def ^:dynamic *closures*
  "While *routines* is on, an atom of the `fn` literals of the program, each
   recorded as record-routine! records a routine, with :kind :closure and
   :enclosing, the class of the routine it is written in (nil in a free
   function or top-level code): nex.prove judges a call of a function value
   by what any of them may change (docs/proposals/static-contracts.md,
   Function values)."
  nil)

(def ^:dynamic *type-params*
  "While *routines* is on, the names of the type parameters of the generic
   class or function whose routine is being checked: prove-kind follows a
   value of one as [:tparam name], a value of a type nothing is known of
   (docs/proposals/static-contracts.md, Generic routines and classes)."
  #{})

(def ^:dynamic *int-ops*
  "While *routines* is on, an IdentityHashMap whose keys are the arithmetic
   operations (binary + - * / % ^, unary -) whose operands are Integers, and
   the calls of `abs` on an Integer (value :int) and of `char_at` and
   `substring` on a String (:str): what may raise, so that nex.prove makes
   each an obligation even when it cannot translate an operand or the
   target, whose type it then does not know."
  nil)

(def ^:dynamic *routine-locals*
  "While *routines* is on and a routine's body is checked, an atom of
   {name #{kind}}: the kind of range (type-kind) of each `let` in it, nil
   for a type nex.prove does not follow."
  nil)

(def ^:dynamic *call-node*
  "While *call-sites* is on, the innermost call or `create` being checked, so
   that a call site knows where it is."
  nil)

(def ^:dynamic *call-start*
  "While *call-sites* and *effects* are on, where the log of effects had got
   to when the innermost call or `create` began to be checked: what its
   target and arguments do is logged after it."
  nil)

;; Purity, for `nex verify`'s known conditions (docs/proposals/
;; static-contracts.md, Known conditions). A free function called with
;; values only (numbers, characters, Booleans, strings) gives the same
;; answer each time when it reads nothing that may change: no top-level
;; variable, nothing outside the program, no function value it was given, no
;; routine of a program class. Every object it can reach is then one it made
;; itself, so what it does to them is invisible outside the call. While a
;; function's body is checked, what breaks this is noted here, with the free
;; functions it calls; nex.verify settles which are pure once every body has
;; been checked.

(def ^:dynamic *purity*
  "nil, or, while *call-sites* is on, an atom of {function name {:impure
   reasons :calls names}}."
  nil)

(def ^:dynamic *current-function*
  "While *purity* is on, the free function whose body is being checked."
  nil)

(defn- note-impure!
  "Note that the function being checked may not give the same answer twice,
   for REASON (`reads the top-level variable limit`)."
  [reason]
  (when (and *purity* *current-function*)
    (swap! *purity* update-in [*current-function* :impure] (fnil conj #{}) reason)))

(defn- note-function-call!
  "Note that the function being checked calls free function NAME."
  [name]
  (when (and *purity* *current-function*)
    (swap! *purity* update-in [*current-function* :calls] (fnil conj #{}) name)))

(def ^:private pure-receiver-types
  "The built-in types whose methods read and change only the object they
   are called on: values, collections and their cursors."
  #{"String" "Integer" "Integer64" "Byte" "Integer16" "Integer32" "Real" "Char" "Boolean"
    "Array" "Map" "Set" "Min_Heap" "Map_Entry"
    "Cursor" "ArrayCursor" "StringCursor" "MapCursor" "SetCursor"
    ;; `lo |..| hi`, two Integers, and its cursor
    "Interval" "IntervalCursor"})

(def ^:private effect-builtin-prefixes
  "Built-in functions that reach outside the program, as nex check sees them
   (nex.check.model): by prefix, and by name."
  ["__binary_file_" "__text_file_" "__path_" "http_"])

(def ^:private effect-builtins
  #{"sleep" "exit" "await_all" "await_any" "hint_spin" "random_real" "__datetime_now"})

;; What may change state, for `nex verify`'s state conditions (docs/
;; proposals/static-contracts.md, When a known condition stops holding). A
;; state condition reads objects, fields or top-level variables, so it stops
;; holding wherever something might change. Whether a call might is known
;; only once every routine has been checked, so the type checker writes down
;; what happens, in order, and nex.verify decides afterwards:
;;
;; - the log: each call, `create` and assignment to a field or a top-level
;;   variable, with its effect, in the order the checker meets them. A known
;;   condition remembers where in the log it was learned, and a call where
;;   it is used: what lies between may have changed it. A loop or a block
;;   that can `retry` runs again, so it is marked as a span: a condition
;;   learned before it and used inside it sees all of it.
;; - for each routine, the effects its body has: what it changes itself
;;   (:changes), what it reads from outside the program (:outside), and the
;;   routines it calls (:calls), as [:function f], [:method C m] and
;;   [:constructor C m].
;;
;; An effect is {:changes reasons :outside reasons :calls routines}, each a
;; set. A call the checker cannot follow changes anything.

(def ^:dynamic *effects*
  "nil, or, while *call-sites* is on, {:log (atom []) :notes (atom {})
   :described IdentityHashMap :spawn? (atom false) :spans (atom 0)
   :dispatch (atom {})}."
  nil)

(def ^:dynamic *current-routine*
  "While *effects* is on, the routine whose body is being checked:
   [:function f], [:method C m] or [:constructor C m]."
  nil)

(def ^:dynamic *fresh-locals*
  "While a routine is checked for *effects*, the names of its locals that
   only ever hold a collection it creates itself: changing one changes
   nothing its callers can know about."
  #{})

(defn- fresh-locals
  "The names that BODY declares with `let` and only ever gives a new array,
   map, set or object, except PARAMS."
  [body params]
  (let [values (atom {})]
    (letfn [(walk [n]
              (cond
                (map? n) (do (case (:type n)
                               :let (swap! values update (:name n) conj (:value n))
                               :assign (swap! values update (:target n) conj (:value n))
                               nil)
                             (run! walk (vals n)))
                (sequential? n) (run! walk n)
                :else nil))]
      (walk body)
      (set (for [[name vs] @values
                 :when (and (string? name)
                            (not (contains? (set (map :name params)) name))
                            (every? #(and (map? %) (#{:array-literal :map-literal :set-literal :create} (:type %)))
                                    vs))]
             name)))))

(def ^:dynamic *retry-spans*
  "While a routine is checked, an atom of the spans its blocks that can
   `retry` opened, to close when it is done."
  nil)

(def ^:private unknown-effect
  {:changes #{"makes a call nex verify does not follow"}
   :outside #{"makes a call nex verify does not follow"}})

(defn- log-position
  "Where the log of effects has got to."
  []
  (count @(:log *effects*)))

(defn- log-event!
  [entry]
  (when *effects*
    (swap! (:log *effects*) conj entry)))

(def ^:dynamic *checking-source-file*
  "The interned file whose class or function is being checked, or nil in the
   entry file (see with-source-file)."
  nil)

(defn- note-routine-effect!
  "Add EFFECT to what the routine being checked does."
  [effect]
  (when (and *effects* *current-routine* (not (intern/effect-free-library? *checking-source-file*)))
    (swap! (:notes *effects*) update *current-routine*
           #(merge-with into (or % {}) (select-keys effect [:changes :outside :calls])))))

(defn- describe-call!
  "Note EFFECT as what call NODE does, for record-call-effect!."
  [node effect]
  (when *effects*
    (.put ^java.util.IdentityHashMap (:described *effects*) node effect)))

(defn- change!
  "Note that something changes here, for REASON, as at LINE: in the log, and,
   unless IN-NEW-OBJECT? (a constructor setting its own object's fields), in
   what the routine being checked does."
  [reason line in-new-object?]
  (when *effects*
    (log-event! {:effect {:changes #{reason}} :line line})
    (when-not in-new-object?
      (note-routine-effect! {:changes #{reason}}))))

(defn- open-span!
  "Mark the start of code that may run again (a loop's, or a block's that
   can retry); give the id to close-span!."
  []
  (when *effects*
    (let [id (swap! (:spans *effects*) inc)]
      (log-event! {:span-start id})
      id)))

(defn- close-span!
  [id]
  (when (and *effects* id)
    (log-event! {:span-end id})))

(defn make-type-env
  "Create a new type environment"
  ([] (make-type-env nil))
  ([parent]
   {:parent parent
    :vars (atom {})
    :methods (atom {})
    :classes (atom {})
    ;; Bare class names that resolve to more than one distinct interned
    ;; class ({name -> #{qualified-name ...}}), populated once by
    ;; check-program from ambiguous-class-names before any lookups happen.
    ;; Lives on the root env; children reach it via env-root, the same way
    ;; :globals/:warnings do. See env-lookup-class and
    ;; docs/proposals/namespaces.md (Phase 2).
    :ambiguous-classes (atom {})
    ;; Same idea as :ambiguous-classes, for free functions: bare names that
    ;; resolve to more than one distinct interned function
    ;; ({name -> #{qualified-name ...}}), populated once by check-program
    ;; from ambiguous-function-names. See check-call's bare-call branch,
    ;; which is where a reference to one of these names is actually
    ;; rejected (mirroring env-lookup-class's ambiguous-classes check) —
    ;; there is no single env-lookup-function to hook the way classes have
    ;; env-lookup-class, since a bare call resolves through the generic
    ;; env-lookup-var (a free function is registered there as a variable
    ;; naming its synthesized call-dispatch class).
    :ambiguous-functions (atom {})
    :type-aliases (atom {})
    ;; Generic parameter list for a `declare type Name[T, ...] = ...` alias
    ;; ({name -> [{:name "T" ...} ...]}), keyed separately from :type-aliases
    ;; itself so every existing env-lookup-type-alias caller (which expects
    ;; the raw, unparameterized body back) is untouched — only
    ;; expand-type-aliases and validate-generic-args need this.
    :type-alias-generic-params (atom {})
    ;; A refinement alias's predicate ({name -> {:refinement {:binder
    ;; :predicate} :base-type type-expr}}), for nex.static-contracts to read a
    ;; constant against. Lives on the root env (env-lookup-refinement).
    :refinements (atom {})
    :non-nil-vars (atom #{})
    ;; Facts (nex.ranges): {name -> range} for the Integer and Boolean locals
    ;; this scope knows more about than their type says, from an `if` or a
    ;; `require` (learn-facts!). Looked up, kept and dropped as the nil checks
    ;; in :non-nil-vars are. :unreachable is set on the scope of a branch no
    ;; state can enter, such as `if n > 5` inside `if n < 0`.
    :facts (atom {})
    :unreachable (atom false)
    ;; For `nex verify` only (*call-sites*): the range of the value a `let`
    ;; or an assignment gave an Integer or Boolean local, kept and dropped
    ;; as :facts are. Never used for an error, so that a program may still
    ;; put a bad constant in a variable to show a contract failing at run
    ;; time (docs/proposals/static-contracts.md).
    :values (atom {})
    ;; For `nex verify` only: the known conditions of this scope, Boolean
    ;; expressions with a value known here, as {condition-key {:value v
    ;; :names n :functions f}} (learn-conditions!). Kept and dropped as
    ;; :facts are, by the names in N.
    :conditions (atom {})
    ;; Names bound in this env's :vars that are fields of the enclosing class
    ;; (see bind-visible-class-fields!). A field is never narrowed by a nil
    ;; check: any call may reset it, so env-var-non-nil? ignores its marks.
    :field-names (atom #{})
    ;; Set on a routine's (or the top level's) statement env by
    ;; register-assigned-names!: every name assigned anywhere in it, and the
    ;; subset assigned inside a closure or spawn body.
    :assigned-names (atom #{})
    :closure-assigned-names (atom #{})
    ;; Set on the env a closure or spawn body is checked in: names whose
    ;; narrowing from outside the closure does not carry in (see
    ;; narrowing-barrier-env).
    :narrowing-barrier (atom nil)
    :across-cursors (atom {})
    ;; Names this env's block has declared with `let` (per-env, not inherited), so
    ;; a second `let` of the same name in the *same* block is rejected while a
    ;; nested block may still shadow.
    :let-names (atom #{})
    ;; A direct closure-literal `:let`'s provisional Function(...) signature,
    ;; registered by register-closure-let-signatures! BEFORE that `:let` is
    ;; actually reached in sequence — kept in its own table, never merged
    ;; into :vars directly, so it is NOT visible to this env's own ordinary
    ;; statements (which must still see an out-of-order reference as the
    ;; plain undefined-variable error rule 4.16 sequential-let semantics
    ;; gives it). check-expr-anonymous-function is the only reader: entering
    ;; a nested closure's own body promotes every pending signature reachable
    ;; from here into a fresh child env first, which is what actually lets
    ;; one closure-let see a sibling declared later in the same block. See
    ;; register-closure-let-signatures!'s own docstring.
    :pending-closure-signatures (atom {})
    ;; Non-fatal diagnostics surfaced to the user (e.g. equals/hash mismatch).
    ;; Lives on the root env; children share it via env-add-warning.
    :warnings (atom [])
    ;; Top-level `let` globals, readable (not assignable) from the static world
    ;; (function and class bodies). Populated by a pre-pass before body checking;
    ;; consulted via the root env by env-lookup-global. See §7 of the spec.
    :globals (atom {})
    ;; Names bound in this (root) env by a predeclared `let` (`console`,
    ;; `program`; see nex.predeclared), which may be read but not assigned.
    :predeclared (atom #{})}))

(defn env-add-warning
  "Record a non-fatal type-checker warning on the root environment."
  [env msg]
  (let [root (loop [e env] (if (:parent e) (recur (:parent e)) e))]
    (when-let [warnings (:warnings root)]
      (swap! warnings conj msg))))


(defn env-lookup-var
  "Look up a variable type in the environment. A name `across ... after`
   gives can be used only in its loop's invariant (*seen-names*)."
  [env name]
  (when (contains? *seen-names* name)
    (throw (ex-info (undefined-variable-message name)
                    {:error (type-error (undefined-variable-message name))})))
  (if-let [type (get @(:vars env) name)]
    type
    (when (:parent env)
      (env-lookup-var (:parent env) name))))

(defn env-add-var
  "Add a variable to the environment"
  [env name type]
  (swap! (:vars env) assoc name type))

(defn- env-root
  [env]
  (loop [e env] (if (:parent e) (recur (:parent e)) e)))

(defn- env-add-refinement
  [env name refinement base-type]
  (when-let [refinements (:refinements (env-root env))]
    (swap! refinements assoc name {:refinement refinement :base-type base-type})))

(defn- env-lookup-refinement
  "The refinement TYPE-NAME declares, as {:refinement :base-type}, when it is
   a non-generic refinement alias."
  [env type-name]
  (when (string? type-name)
    (some-> (:refinements (env-root env)) deref (get type-name))))

(defn- names-refinement?
  "Whether TYPE-EXPR is a refinement alias, detachable or not
   (env-lookup-refinement): `Quantity` or `?Quantity`, not `Array[Quantity]`."
  [env type-expr]
  (let [type-name (cond
                    (string? type-expr) type-expr
                    (and (map? type-expr) (empty? (:type-args type-expr))) (:base-type type-expr))]
    (some? (env-lookup-refinement env type-name))))

(defn env-lookup-global
  "Look up a top-level global's type. Globals live on the root env and are
   readable from anywhere in the static world (function and class bodies)."
  [env name]
  (get @(:globals (env-root env)) name))

(defn env-add-global
  "Register a top-level global's type on the root env."
  [env name type]
  (swap! (:globals (env-root env)) assoc name type))

(defn env-set!
  "Update a variable type in the nearest environment where it is defined."
  [env name type]
  (if (contains? @(:vars env) name)
    (swap! (:vars env) assoc name type)
    (when-let [parent (:parent env)]
      (env-set! parent name type))))

(defn env-lookup-method
  "Look up a method signature in the environment. Falls back to resolving
   class-name as a type alias (see env-lookup-class) when no methods are
   registered under the literal name."
  ([env class-name method-name]
   (env-lookup-method env class-name method-name nil))
  ([env class-name method-name arity]
   (if-let [class-methods (get @(:methods env) class-name)]
     (let [method-entry (get class-methods method-name)]
       (cond
         (nil? method-entry) nil
         (nil? arity) (if (map? method-entry)
                        (or (get method-entry 0) (val (first method-entry)))
                        method-entry)
         (map? method-entry) (get method-entry arity)
         :else method-entry))
     (if (:parent env)
       (env-lookup-method (:parent env) class-name method-name arity)
       (when-let [aliased (env-lookup-type-alias env class-name)]
         (when (and (string? aliased) (not= aliased class-name))
           (env-lookup-method env aliased method-name arity)))))))

(defn env-add-method
  "Add a method signature to the environment"
  [env class-name method-name signature]
  (let [arity (count (or (:params signature) []))]
    (swap! (:methods env) update class-name
           (fn [class-methods]
             (assoc (or class-methods {})
                    method-name
                    (assoc (or (get class-methods method-name) {}) arity signature))))))

(defn- ambiguous-class-reference-error
  "Build the ex-info thrown when class-name resolves to more than one
   distinct interned class. qualified-names is the #{...} recorded for it in
   :ambiguous-classes (see ambiguous-class-names).

   Two escape hatches, both real fixes (docs/proposals/namespaces.md, Phase
   3): reference either one directly by its qualified name
   (`finance/Account`), or rename one on the way in — `intern billing/Account
   as Billing_Account` — PROVIDED the intern is path-qualified. A *bare*
   alias resolves no better than the bare name itself did (nothing to
   qualify), and — subtler — an aliased intern's :type-expr points at the
   qualified identity specifically (`nex.intern/resolve-interned*`), not
   the bare one: earlier, before that fix, the alias fell through
   env-lookup-class's alias fallback to the SAME (still-ambiguous) bare name
   a direct reference would hit, leaving `intern X as Y` unable to resolve a
   real collision at all despite looking like exactly the tool for the job."
  [class-name qualified-names]
  (let [sorted (sort qualified-names)
        msg (str "Ambiguous reference to '" class-name "': interned from "
                 (str/join " and " sorted) ". Reference one directly by its "
                 "qualified name (e.g. " (first sorted) "), or rename it on "
                 "the way in with a path-qualified `intern ... as`.")]
    (ex-info msg {:error (type-error msg)})))

(defn- ambiguous-function-reference-error
  "Build the ex-info thrown when a bare call resolves to more than one
   distinct interned function. qualified-names is the #{...} recorded for
   it in :ambiguous-functions (see ambiguous-function-names).

   Unlike a class, a function has no `intern ... as` escape hatch — the
   alias mechanism only ever matches against a file's :classes (see
   nex.intern/resolve-interned* and process-intern) — so the only
   route out is the qualified call itself
   (nex.walker/resolve-qualified-function-calls): `trade.ship(x)`."
  [fn-name qualified-names]
  (let [sorted (sort qualified-names)
        msg (str "Ambiguous reference to '" fn-name "': interned from "
                 (str/join " and " sorted) ". Call one directly by its "
                 "qualified name, e.g. " (first sorted) "(...).")]
    (ex-info msg {:error (type-error msg)})))

(defn env-lookup-class
  "Look up a class definition in the environment. Falls back to resolving
   class-name as a type alias (e.g. from `intern ... as`, which registers only
   an alias to the real class rather than a nominally distinct duplicate of
   it) when no class is registered under the literal name. Throws when
   class-name is registered in :ambiguous-classes on the root env — two or
   more interned classes share this bare name and neither the entry program
   nor an earlier REPL cell has a same-named class of its own to take
   precedence (see docs/proposals/namespaces.md, Phase 2)."
  [env class-name]
  (if-let [class-def (get @(:classes env) class-name)]
    (if-let [qualified-names (get @(:ambiguous-classes (env-root env)) class-name)]
      (throw (ambiguous-class-reference-error class-name qualified-names))
      class-def)
    (if (:parent env)
      (env-lookup-class (:parent env) class-name)
      (when-let [aliased (env-lookup-type-alias env class-name)]
        (when (and (string? aliased) (not= aliased class-name))
          (env-lookup-class env aliased))))))

(defn env-add-class
  "Add a class definition to the environment"
  [env class-name class-def]
  (swap! (:classes env) assoc class-name class-def))

(defn- env-raw-class
  "Fetch whatever is registered under class-name in this exact env's own
   :classes map — no parent-chain walk, no type-alias fallback, and
   critically no :ambiguous-classes check. For a caller re-reading a
   class-def it registered itself moments earlier under this same key (e.g.
   check-class re-fetching the enriched def collect-class-info just stored):
   that isn't a bare name someone is asking to *resolve*, so env-lookup-class's
   ambiguity check is a false trip there — this class-def is not in question,
   only its latest stored shape is being read back."
  [env class-name]
  (get @(:classes env) class-name))

(defn env-add-type-alias
  [env name type-expr]
  (swap! (:type-aliases env) assoc name type-expr))

(defn env-lookup-type-alias
  [env name]
  ;; Tolerate envs without a :type-aliases atom: the lowering layer calls
  ;; types-compatible?/types-equal? with its own env map, which carries class
  ;; and generic info but no alias registry.
  (if-let [t (when-let [aliases (:type-aliases env)]
               (get @aliases name))]
    t
    (when (:parent env)
      (env-lookup-type-alias (:parent env) name))))

(defn env-add-type-alias-generic-params
  [env name generic-params]
  (when (seq generic-params)
    (swap! (:type-alias-generic-params env) assoc name generic-params)))

(defn env-lookup-type-alias-generic-params
  "The generic-param list a `declare type Name[T, ...] = ...` alias was
   declared with, or nil for a plain (non-generic) alias. Tolerates envs
   without the registry, same as env-lookup-type-alias."
  [env name]
  (if-let [gp (when-let [m (:type-alias-generic-params env)]
                (get @m name))]
    gp
    (when (:parent env)
      (env-lookup-type-alias-generic-params (:parent env) name))))

(declare normalize-type type-name-string)

(defn- merge-generic-constraint-entry
  [acc generic-name constraint]
  (let [generic-name (cond
                       (string? generic-name) generic-name
                       (symbol? generic-name) (name generic-name)
                       (keyword? generic-name) (name generic-name)
                       :else generic-name)
        constraint (cond
                     (string? constraint) constraint
                     (symbol? constraint) (name constraint)
                     (keyword? constraint) (name constraint)
                     :else constraint)]
    (cond
      (nil? generic-name) acc
      (not (contains? acc generic-name)) (assoc acc generic-name constraint)
      (and (nil? (get acc generic-name)) constraint) (assoc acc generic-name constraint)
      :else acc)))

(defn- infer-generic-constraints-from-type
  [class-lookup type-expr]
  (let [t (normalize-type type-expr)]
    (cond
      (string? t) {}
      (map? t)
      (let [base (:base-type t)
            args (or (:type-params t) (:type-args t) [])
            class-def (class-lookup base)
            param-constraints (reduce (fn [acc [{:keys [name constraint]} arg]]
                                        (let [acc' (if (and (string? arg)
                                                            (re-matches #"[A-Z][A-Za-z0-9_]*" arg))
                                                     (merge-generic-constraint-entry acc arg constraint)
                                                     acc)]
                                          (merge acc'
                                                 (infer-generic-constraints-from-type class-lookup arg))))
                                      {}
                                      (map vector (:generic-params class-def) args))]
        param-constraints)
      :else {})))

(defn- normalize-generic-params
  [generic-params constraint-map]
  (let [ordered-names (->> generic-params
                           (map (comp type-name-string :name))
                           (remove nil?)
                           distinct)]
    (mapv (fn [generic-name]
            {:name generic-name
             :constraint (get constraint-map generic-name)})
          ordered-names)))

(defn- normalize-function-def
  [class-lookup {:keys [params return-type class-def generic-params] :as fn-def}]
  (let [constraint-sources (concat
                            (map #(infer-generic-constraints-from-type class-lookup (:type %)) params)
                            [(infer-generic-constraints-from-type class-lookup return-type)]
                            [(reduce (fn [acc {:keys [name constraint]}]
                                       (merge-generic-constraint-entry acc name constraint))
                                     {}
                                     generic-params)])
        constraint-map (reduce (fn [acc source]
                                 (reduce-kv (fn [inner generic-name constraint]
                                              (merge-generic-constraint-entry inner generic-name constraint))
                                            acc
                                            source))
                               {}
                               constraint-sources)
        normalized-generic-params (normalize-generic-params generic-params constraint-map)
        normalized-class-def (assoc class-def :generic-params normalized-generic-params)]
    (-> fn-def
        (assoc :generic-params normalized-generic-params)
        (assoc :class-def normalized-class-def))))

(defn- normalize-function-defs
  [classes functions]
  (let [class-map (merge
                   (into {} (map (fn [class-def] [(:name class-def) class-def]) classes))
                   {"Array" {:name "Array" :generic-params [{:name "T"}]}
                    "Map" {:name "Map" :generic-params [{:name "K"} {:name "V"}]}
                    "Set" {:name "Set" :generic-params [{:name "T"}]}
                    "Task" {:name "Task" :generic-params [{:name "T"}]}
                    "Channel" {:name "Channel" :generic-params [{:name "T"}]}
                    "Min_Heap" {:name "Min_Heap" :generic-params [{:name "T"}]}
                    "Map_Entry" {:name "Map_Entry" :generic-params [{:name "K"} {:name "V"}]}
                    "Atomic_Reference" {:name "Atomic_Reference" :generic-params [{:name "T"}]}})
        class-lookup (fn [class-name] (get class-map class-name))]
    (mapv #(normalize-function-def class-lookup %) functions)))

(defn- class-defs-by-name-last-wins
  "Deduplicate class defs by name (a later definition wins) while preserving the
   original ordering. Ordering matters: the first collection pass type-checks
   constant initializers eagerly and relies on a class's dependencies appearing
   before it — e.g. an `enum union` emits its variant classes before the parent
   whose constants read them (`P.Red = create Red.make()`). Reducing into a hash
   map and taking `vals` reordered classes into hash-bucket order, which broke
   that invariant for some class-name sets (the parent could land before its
   variants). Keep each name at its first appearance, but use the last-defined
   value for that name."
  [class-defs]
  (let [last-def (reduce (fn [m class-def]
                           (assoc m (:name class-def) class-def))
                         {} class-defs)]
    (->> class-defs
         (reduce (fn [[seen out] class-def]
                   (let [nm (:name class-def)]
                     (if (contains? seen nm)
                       [seen out]
                       [(conj seen nm) (conj out (last-def nm))])))
                 [#{} []])
         second)))

(defn- function-class-defs
  "The classes FUNCTIONS are checked as, each with its function's
   :source-file (nex.intern stamps the function, not the class made for
   it): so a function an interned file declares is checked as that file's
   (with-source-file), as its classes are, and not as the entry file's,
   whose routines nex verify proves and whose calls it checks."
  [functions]
  (keep (fn [f]
          (when-let [c (:class-def f)]
            (if-let [source (:source-file f)]
              (assoc c :source-file source)
              c)))
        functions))

(defn- ambiguous-class-names
  "Bare names that resolve to more than one distinct interned class, from the
   same pre-dedup list class-defs-by-name-last-wins collapses. A class-def
   carries :qualified-name (stamped by nex.intern/resolve-interned*)
   exactly when it came in through `intern`; one declared directly in this
   program, or already established by an earlier REPL cell, has no
   :qualified-name and always wins outright — so a bare name only counts as
   ambiguous when EVERY def sharing it is interned and at least two of them
   have different qualified names. Two `intern` paths that happen to resolve
   to the same file (a diamond dependency) never reach here as duplicates in
   the first place: resolve-interned* already dedupes those by canonical file
   path before returning. Returns {bare-name -> #{qualified-name ...}}, empty
   when nothing collides. See docs/proposals/namespaces.md, Phase 2."
  [class-defs]
  (->> class-defs
       (group-by :name)
       (keep (fn [[nm defs]]
               (when (every? :qualified-name defs)
                 (let [qualified-names (into #{} (map :qualified-name) defs)]
                   (when (> (count qualified-names) 1)
                     [nm qualified-names])))))
       (into {})))

(defn- ambiguous-function-names
  "The free-function analog of ambiguous-class-names: bare names that
   resolve to more than one distinct interned function, from the pre-dedup
   normalized-functions list (two interned files defining the same bare
   function name concatenate into it, unlike a same-file duplicate, which
   the walker already collapses to one def before this is even reached). A
   function declared directly in this program (or an earlier REPL cell) has
   no :qualified-name and always wins outright, exactly like a class."
  [fn-defs]
  (->> fn-defs
       (group-by :name)
       (keep (fn [[nm defs]]
               (when (every? :qualified-name defs)
                 (let [qualified-names (into #{} (map :qualified-name) defs)]
                   (when (> (count qualified-names) 1)
                     [nm qualified-names])))))
       (into {})))

(defn- type-name-string
  [x]
  (cond
    (string? x) x
    (symbol? x) (name x)
    (keyword? x) (name x)
    :else x))

(defn env-mark-non-nil
  "Mark a variable as proven non-nil in this environment scope."
  [env var-name]
  (when-let [nn (:non-nil-vars env)]
    (swap! nn conj var-name)))

(defn- env-binding-env
  "The env in ENV's chain whose own :vars binds VAR-NAME, or nil."
  [env var-name]
  (loop [e env]
    (cond
      (nil? e) nil
      (contains? @(:vars e) var-name) e
      :else (recur (:parent e)))))

(defn field-var?
  "Whether VAR-NAME, as resolved from ENV, is a field of the enclosing class
   rather than a local (a `let`, parameter, or binding shadowing it)."
  [env var-name]
  (boolean (some-> (env-binding-env env var-name) :field-names deref (contains? var-name))))

(defn- closure-assigned?
  "Whether VAR-NAME is assigned inside a closure or spawn body somewhere in a
   routine enclosing ENV. Such a local may change whenever any call runs the
   closure, so no nil check narrows it."
  [env var-name]
  (loop [e env]
    (cond
      (nil? e) false
      (some-> (:closure-assigned-names e) deref (contains? var-name)) true
      :else (recur (:parent e)))))

(defn env-var-non-nil?
  "Check whether a variable is proven non-nil in this env chain. A mark only
   counts up to the env that binds the variable (above that it belongs to a
   different, shadowed variable of the same name) and not across a closure
   barrier for a name the routine reassigns. Fields and locals that a
   closure assigns are never narrowed."
  [env var-name]
  (and (not (field-var? env var-name))
       (not (closure-assigned? env var-name))
       (loop [e env]
         (cond
           (nil? e) false
           (some-> (:non-nil-vars e) deref (contains? var-name)) true
           (contains? @(:vars e) var-name) false
           (some-> (:narrowing-barrier e) deref (contains? var-name)) false
           :else (recur (:parent e))))))

(defn env-kill-non-nil!
  "Forget that VAR-NAME is non-nil, in ENV and every enclosing env up to the
   one binding it: after `d := nil`, d may be nil for the rest of every block
   that contains the assignment, not just the innermost."
  [env var-name]
  (loop [e env]
    (when e
      (some-> (:non-nil-vars e) (swap! disj var-name))
      (when-not (contains? @(:vars e) var-name)
        (recur (:parent e))))))

(defn- closure-node? [n]
  (and (map? n) (contains? #{:anonymous-function :spawn} (:type n))))

(defn- let-names-in
  "Names declared by a `let` anywhere in NODES, descending into closures only
   when INTO-CLOSURES?."
  [nodes into-closures?]
  (->> (aw/maps nodes #(or into-closures? (not (closure-node? %))))
       (keep #(when (and (= :let (:type %)) (string? (:name %))) (:name %)))
       set))

(defn- assigned-names-in
  "{:all names assigned anywhere in NODES, :in-closure those a closure or
   spawn body assigns while capturing them}. A write inside a closure to its
   own parameter, or to its own `let` that shadows nothing OUTER? names, is
   not a capture. Otherwise by name, ignoring scopes, which errs on the side
   of counting a write as a capture."
  ([nodes] (assigned-names-in nodes (constantly true)))
  ([nodes outer?]
   (let [all (transient #{}) in-closure (transient #{})]
     (letfn [(walk [n closure? own]
               (cond
                 (map? n)
                 (let [entering? (closure-node? n)
                       own (if entering?
                             (into own (concat (keep :name (:params n))
                                               (remove outer? (let-names-in (:body n) true))))
                             own)
                       closure? (or closure? entering?)]
                   (when (and (= :assign (:type n)) (string? (:target n)))
                     (conj! all (:target n))
                     (when (and closure? (not (contains? own (:target n))))
                       (conj! in-closure (:target n))))
                   (doseq [v (vals n)] (walk v closure? own)))
                 (sequential? n) (doseq [v n] (walk v closure? own))
                 :else nil))]
       (walk nodes false #{})
       {:all (persistent! all) :in-closure (persistent! in-closure)}))))

(defn register-assigned-names!
  "Record on ENV, a routine's or the top level's statement env, the names
   STMTS assign, for closure-assigned? and narrowing-barrier-env."
  [env stmts]
  (let [root-lets (let-names-in stmts false)
        outer? #(or (contains? root-lets %) (some? (env-lookup-var env %)))
        {:keys [all in-closure]} (assigned-names-in stmts outer?)]
    (swap! (:assigned-names env) into all)
    (swap! (:closure-assigned-names env) into in-closure)))

(defn- narrowing-barrier-env
  "A child of ENV to check a closure or spawn body in. The body may run after
   any later statement of the enclosing routine, so a local narrowed outside
   stays narrowed inside only if nothing in the routine reassigns it."
  [env]
  (let [child (make-type-env env)
        assigned (loop [e env acc #{}]
                   (if e
                     (recur (:parent e) (into acc (some-> (:assigned-names e) deref)))
                     acc))]
    (reset! (:narrowing-barrier child) assigned)
    child))

(defn- check-exclusive-branches!
  "Run BRANCHES (thunks checking the alternatives of an if or match) so that a
   nil-check mark or a fact one branch kills does not vanish for its
   siblings, then keep, in ENV's chain, only the marks and facts that every
   path leaves standing. A branch only removes them from ENV's chain: what it
   learns, it learns in a scope of its own."
  [env branches]
  (let [chain (->> env (iterate :parent) (take-while some?))
        atoms (vec (concat (keep :non-nil-vars chain) (keep :facts chain) (keep :values chain) (keep :conditions chain)))
        before (mapv deref atoms)
        afters (mapv (fn [branch]
                       (dorun (map reset! atoms before))
                       (branch)
                       (mapv deref atoms))
                     branches)]
    (dorun (map-indexed (fn [i a]
                          (let [b (before i)
                                as (map #(% i) afters)]
                            (reset! a (if (set? b)
                                        (reduce set/intersection b as)
                                        (into {} (filter (fn [[k v]] (every? #(= v (get % k ::absent)) as)))
                                              b)))))
                        atoms))))

(defn env-add-across-cursor
  "Associate a synthetic across cursor binding with its iterated item type."
  [env cursor-name item-type]
  (when-let [ac (:across-cursors env)]
    (swap! ac assoc cursor-name item-type)))

(defn env-lookup-across-cursor
  "Look up the iterated item type for a synthetic across cursor binding."
  [env cursor-name]
  (or (when-let [ac (:across-cursors env)]
        (get @ac cursor-name))
      (when (:parent env)
        (env-lookup-across-cursor (:parent env) cursor-name))))

;;
;; Built-in Types
;;

(def sized-integer-types
  "The fixed-width integer types. Arithmetic on any of them promotes to Integer,
   and none converts to another (or to Integer) implicitly."
  #{"Byte" "Integer16" "Integer32"})

(defn unary-minus-result-type
  "The type of `-x` where x has type OPERAND-TYPE (BASE-NAME once normalised).
   Unary minus keeps the type of a signed operand, so an Integer16 stays an
   Integer16 (negating the minimum raises). A Byte, never negative, gives an
   Integer."
  [base-name operand-type]
  (if (= "Byte" base-name) "Integer" operand-type))

(def builtin-types
  #{"Integer" "Byte" "Integer16" "Integer32" "Real" "Char" "Boolean" "String"
    "Array" "Map" "Set" "Map_Entry" "Min_Heap" "Atomic_Integer" "Atomic_Integer64" "Atomic_Boolean" "Atomic_Reference"
    "Task" "Channel" "Any" "Void" "Nil" "Console" "Process" "Program" "Function"
    "Cursor" "Iterable"})

(defn builtin-type? [type-name]
  (contains? builtin-types type-name))

;;
;; Type Checking Errors
;;

(defrecord TypeError [message line column])

(defn type-error
  "Create a type error"
  ([msg] (type-error msg nil nil))
  ([msg line] (type-error msg line nil))
  ([msg line column]
   (->TypeError (refs/written-names msg) line column)))

(defn format-type-error
  "Format a type error for display. :source-file (see with-source-file) is
   present only for an error inside an interned file's own body, never for
   one in the entry file the user directly ran — the file they're already
   looking at needs no name, but a line number 60-odd lines into a 7-line
   entry file, with nothing to say it is actually about a file it interned,
   is a diagnostic that actively misleads rather than merely under-informs."
  [{:keys [message line column source-file]}]
  (if line
    (str "Type error"
         (when source-file (str " in " source-file))
         " at line " line
         (when column (str ", column " column))
         ": " message)
    (str "Type error"
         (when source-file (str " in " source-file))
         ": " message)))

(defn- resolve-super-parent-class-name
  "The single direct parent of CURRENT-CLASS, i.e. what `super` resolves to —
   mirrors `single-super-parent-name` in `nex.lower` (the compiled backend) and
   `resolve-super-parent-name` in `nex.interpreter`, so all three agree.

   `super` is an ordinary identifier at parse time (see `check-target-call`'s
   exemption from the undefined-variable check below), so `super.field := v`
   needs this to resolve which class's field access rules to check against —
   without it, `check-expression` on a bare `super` throws \"Undefined
   variable: super\" before ever reaching the field-assignment checks."
  [env current-class]
  (when-not current-class
    (throw (ex-info "super used outside a method or constructor body"
                    {:error (type-error "super used outside a method or constructor body")})))
  (let [parents (mapv :parent (:parents (env-lookup-class env current-class)))]
    (case (count parents)
      1 (first parents)
      0 (throw (ex-info "super requires a direct parent"
                        {:error (type-error "super requires a direct parent")}))
      (throw (ex-info "super is ambiguous with multiple direct parents"
                      {:error (type-error "super is ambiguous with multiple direct parents")})))))

(defn- location-from-node
  [node]
  (when (map? node)
    (let [line (:dbg/line node)
          column (:dbg/col node)]
      (when line
        {:line line :column column}))))

(defn- error-with-location
  [err node]
  (let [{:keys [line column]} (location-from-node node)]
    (if (and err line (nil? (:line err)))
      (cond-> (assoc err :line line)
        column (assoc :column column))
      err)))

(defn- annotate-type-exception
  [e node]
  (let [data (ex-data e)
        err (:error data)]
    (if-let [located (or (error-with-location err node)
                         (when-let [{:keys [line column]} (location-from-node node)]
                           (type-error (ex-message e) line column)))]
      (ex-info (ex-message e) (assoc data :error located) e)
      e)))

(defn- with-type-error-location
  [node f]
  (try
    (f)
    (catch clojure.lang.ExceptionInfo e
      (throw (annotate-type-exception e node)))))

(defn- error-with-source-file
  [err source-file]
  (if (and err source-file (nil? (:source-file err)))
    (assoc err :source-file source-file)
    err))

(defn- annotate-type-exception-source-file
  "Stamp :source-file (unless already set — an inner class checked under its
   own source-file, e.g. by a NESTED with-source-file for a class this one's
   body itself refers into, wins) onto whichever TypeError(s) an exception
   carries — a single :error (the common case, most type errors) or a batch
   :errors (collect-undefined-type-errors, which gathers several at once —
   see with-source-file, below, for why that one still needs its own,
   different treatment)."
  [e source-file]
  (let [data (ex-data e)]
    (cond
      (:error data)
      (ex-info (ex-message e) (update data :error error-with-source-file source-file) e)

      (:errors data)
      (ex-info (ex-message e)
               (update data :errors (fn [errs] (mapv #(error-with-source-file % source-file) errs)))
               e)

      :else e)))

(def ^:dynamic *collected-errors*
  "While check-program runs, an atom of the type errors found so far, so one
   run can report several: a routine, class-level check or top-level
   statement that fails is recorded (see recovering) and checking goes on
   with the next one. Unbound everywhere else, where the first error throws
   as before."
  nil)

(defn- exception-type-errors
  "The TypeErrors type-check exception E carries: a batch (:errors), a
   single :error, or one made from its message."
  [e]
  (let [data (ex-data e)]
    (or (:errors data)
        [(or (:error data) (type-error (ex-message e)))])))

(defn- recovering
  "Run F. While errors are being collected (*collected-errors*), a type
   error F throws is recorded instead, and ::failed returned, so checking
   can continue with the next routine or statement. Only one error per F is
   found: what follows the first inside it may hinge on what failed."
  [f]
  (if-let [sink *collected-errors*]
    (try
      (f)
      (catch clojure.lang.ExceptionInfo e
        (swap! sink into (exception-type-errors e))
        ::failed))
    (f)))

(def ^:dynamic *expression-types*
  "nil, or what editor tooling (nex.lsp) asked the checker to record about
   the entry file: {:by-pos (atom {[line col] entry}) :by-node
   IdentityHashMap}. An entry is {:name n :type T} for a variable, or
   {:name m :type T :call? true :target-type T' :current-class C} for a
   call, keyed by where the name starts (see record-expression-type!)."
  nil)

(defn- with-source-file
  "Run f, and — when source-file is given — stamp it onto any TypeError(s)
   an exception escaping f carries (see annotate-type-exception-source-file).
   check-program wraps each class/function it processes in this, using the
   :source-file resolve-interned* stamped on it (docs/proposals/
   namespaces.md): a class or function from an interned file otherwise
   carries no record of which file it came from once merged into one
   program, so a type error deep in its own body — a bad field type, a typo
   in a method — reports a line number with no file to go with it. A nil
   source-file (every class/function the entry file declares directly,
   which resolve-interned* never touches) makes this a no-op, exactly as
   before this existed."
  [source-file f]
  (if-not source-file
    (binding [*checking-source-file* nil] (f))
    (binding [*checking-source-file* source-file]
     (let [sink *collected-errors*
          before (when sink (count @sink))]
      (try
        (f)
        (catch clojure.lang.ExceptionInfo e
          (throw (annotate-type-exception-source-file e source-file)))
        (finally
          ;; Errors recovered inside f never escape it, so stamp them here.
          (when sink
            (swap! sink (fn [errs]
                          (into (subvec errs 0 before)
                                (map #(error-with-source-file % source-file))
                                (subvec errs before)))))))))))

(def unknown-type-arg
  "A type argument inference left open: the element type of an empty `[]`,
   `{}` or set literal, or a generic parameter a constructor's arguments do
   not mention (`create Ok.make(5)` is `Ok[Integer, unknown]`). It conforms
   like any argument — `let xs: Array[Integer] := []` — where a written `Any`
   argument is just `Any` (`Box[Any]` is not a `Box[Dog]`; see
   type-args-match?). Read as a type in its own right, it is Any. The `$`
   keeps it from clashing with any name a program can write."
  "$Unknown")

(defn display-type
  "Format a type value for human-readable display."
  [type-val]
  (cond
    (= type-val unknown-type-arg) "Any"
    (string? type-val) type-val
    (map? type-val)
    (let [base (:base-type type-val)
          param-types (:param-types type-val)
          return-type (:return-type type-val)
          params (or (:type-params type-val) (:type-args type-val))
          core (cond
                 param-types
                 (let [params-str (clojure.string/join ", "
                                                       (map (fn [p]
                                                              (if (:name p)
                                                                (str (:name p) ": " (display-type (:type p)))
                                                                (display-type (:type p))))
                                                            param-types))
                       sig (str "Function(" params-str ")")]
                   (if return-type
                     (str sig ": " (display-type return-type))
                     sig))
                 (seq params)
                 (str base "[" (clojure.string/join ", " (map display-type params)) "]")
                 :else base)]
      (if (:detachable type-val)
        (str "?" core)
        core))
    :else (str type-val)))

;;
;; Type Utilities
;;

(defn normalize-type
  "Normalize a type expression to a string or map.
   Canonicalizes :type-args to :type-params so that inferred types
   (which use :type-params) and declared types (which use :type-args)
   can be compared with simple equality."
  [type-expr]
  (cond
    (string? type-expr) type-expr
    (map? type-expr)
    (cond
      (:param-types type-expr)
      ;; Function type with explicit signature
      (cond-> {:base-type "Function"
               :param-types (mapv (fn [p] {:name (:name p) :type (normalize-type (:type p))})
                                  (:param-types type-expr))}
        (:return-type type-expr) (assoc :return-type (normalize-type (:return-type type-expr)))
        (:detachable type-expr) (assoc :detachable true))

      (:base-type type-expr)
      (let [params (or (:type-params type-expr) (:type-args type-expr))
            detachable? (true? (:detachable type-expr))]
        (cond-> {:base-type (:base-type type-expr)}
          params (assoc :type-params (mapv normalize-type params))
          detachable? (assoc :detachable true)))

      :else (str type-expr))
    :else (str type-expr)))

(defn detachable-type?
  "Check whether a normalized type is detachable."
  [t]
  (and (map? t) (true? (:detachable t))))

(defn attachable-type
  "Return type with detachable marker removed (normalized). A simple named
   type (no type-params/param-types/return-type) collapses back to a bare
   string, matching how the walker represents a non-detachable, non-generic
   type — e.g. attachable-type of ?Integer's {:base-type \"Integer\"
   :detachable true} is the string \"Integer\", not {:base-type \"Integer\"},
   which is-numeric-type?/is-comparable-type? (plain string equality checks)
   would not recognize as numeric/comparable.

   Only the type's own `?` goes: an Array[?String] narrowed from a
   ?Array[?String] still holds nil elements, and a Function(x: ?Dog) may
   still be passed nil."
  [t]
  (let [n (normalize-type t)]
    (if (map? n)
      (let [m (dissoc n :detachable)]
        (if (and (= (keys m) [:base-type]) (string? (:base-type m)))
          (:base-type m)
          m))
      n)))

(defn- expand-alias-once
  "TYPE-EXPR's declared alias replaced by the alias's body, one level only, or
   nil when TYPE-EXPR names no alias. A generic alias applied with explicit
   args (`Pair[Integer]`) gets its own generic-param names substituted for
   them; a plain alias, or a generic one referenced bare (its params left
   unresolved, as an unspecialized class's would be), expands straight to its
   stored body, any :type-args on TYPE-EXPR dropped."
  [env type-expr]
  (cond
    (string? type-expr)
    (env-lookup-type-alias env type-expr)

    (and (map? type-expr) (:base-type type-expr) (not (:param-types type-expr)))
    (let [alias-name (:base-type type-expr)
          alias-body (env-lookup-type-alias env alias-name)
          alias-generic-params (env-lookup-type-alias-generic-params env alias-name)
          explicit-args (or (:type-args type-expr) (:type-params type-expr))
          body (cond
                 (and alias-body (seq alias-generic-params) (seq explicit-args))
                 (resolve-generic-type alias-body
                                       (into {} (map (fn [p a] [(:name p) a])
                                                     alias-generic-params explicit-args)))
                 :else alias-body)]
      ;; `?Q` / `?Pair[String]`: the `?` sits on this map, not on the alias
      ;; body, so carry it over to whatever the alias expands to. Dropping it
      ;; turned `let m: ?Q := nil` into an assignment of Nil to a plain,
      ;; attached Integer.
      (when body
        (cond
          (not (:detachable type-expr)) body
          (string? body) {:base-type body :detachable true}
          (map? body) (assoc body :detachable true)
          :else body)))

    :else nil))

(defn- map-type-args
  "TYPE-EXPR with F applied to each type inside it one level down: a generic
   type's arguments, a Function type's parameter and return types."
  [f type-expr]
  (if (map? type-expr)
    (cond-> type-expr
      (:param-types type-expr) (update :param-types #(mapv (fn [p] (update p :type f)) %))
      (:return-type type-expr) (update :return-type f)
      (:type-params type-expr) (update :type-params #(mapv f %))
      (:type-args type-expr) (update :type-args #(mapv f %)))
    type-expr))

(defn- type-names-in
  "Every type name TYPE-EXPR mentions: its base and, recursively, its type
   arguments and a Function type's parameter and return types."
  [type-expr]
  (cond
    (string? type-expr) #{type-expr}
    (map? type-expr)
    (into (if (string? (:base-type type-expr)) #{(:base-type type-expr)} #{})
          (mapcat type-names-in)
          (concat (:type-params type-expr)
                  (:type-args type-expr)
                  (map :type (:param-types type-expr))
                  (some-> (:return-type type-expr) vector)))
    :else #{}))

(defn type-alias-cycle
  "The first cycle among ALIASES (`declare type` nodes: :name, :type-expr,
   :generic-params), as the alias names along it with the first repeated at
   the end (`[\"Pair\" \"Pair\"]`, `[\"A\" \"B\" \"A\"]`), or nil. An alias is
   replaced by its definition wherever it is used, so one that reaches
   itself has no finite expansion. A generic alias's own parameters are not
   references to other aliases."
  [aliases]
  (let [refs (into {}
                   (map (fn [{:keys [name type-expr generic-params]}]
                          [name (remove (set (map :name generic-params))
                                        (sort (type-names-in type-expr)))]))
                   aliases)
        cycle-from (fn cycle-from [start path seen]
                     (some (fn [n]
                             (cond
                               (= n start) (conj path n)
                               (or (seen n) (not (contains? refs n))) nil
                               :else (cycle-from start (conj path n) (conj seen n))))
                           (refs (peek path))))]
    (some #(cycle-from (:name %) [(:name %)] #{(:name %)}) aliases)))

(defn type-alias-cycle-error
  "The error for an alias that refers back to itself along CYCLE (see
   type-alias-cycle), reported at ALIAS's declaration."
  [alias cycle]
  (let [msg (str "Type alias " (first cycle) " refers to itself ("
                 (str/join " -> " cycle) "). A type alias stands for its "
                 "definition, so it cannot be recursive; declare a class for a "
                 "recursive type.")]
    (ex-info msg {:error (type-error msg (:dbg/line alias) (:dbg/col alias))})))

(defn expand-type-aliases
  "Recursively expand declared type aliases in a type expression."
  [env type-expr]
  (if-let [expanded (expand-alias-once env type-expr)]
    (expand-type-aliases env expanded)
    (map-type-args (partial expand-type-aliases env) type-expr)))

;; Refinements used as type arguments (`Array[Quantity]`). A value reaching
;; such a slot — `qs.add(v)`, an element of a collection literal, a `spawn`
;; into `Task[Quantity]` — is recorded here, with the function that checks it
;; (generated by nex.walker/add-element-refinement-checkers, named by
;; nex.refinements/checker-name), and nex.extend/rewrite-checked-sites routes
;; it through that function before either backend runs.

(def ^:dynamic *refinement-sites*
  "While type-check runs on a program that has functions checking a
   refinement slot (nex.walker/add-element-refinement-checkers), a
   java.util.HashMap from each expression node that flows into such a slot
   to the name of the function that checks it (a :spawn node: that checks its
   result). Keyed by value, not identity: the interpreter runs the file's own
   AST, of which the checked, intern-merged program holds rebuilt (equal)
   copies. nil otherwise — which is also what keeps a program with no
   refinement in any type argument from paying anything for this."
  nil)

(defn- refinement-checker-for
  "The name of the generated function checking a value entering a slot of
   TYPE-EXPR (nex.refinements/checker-name), when the program has one: for a
   refinement applied as a type argument (`Quantity`, `Pair[String]`), a
   detachable one (`?Quantity`), or a collection of them (`Array[Quantity]`).
   nil otherwise. TYPE-EXPR is expected with its refinements kept named
   (keep-refinements)."
  [env type-expr]
  (when (and *refinement-sites*
             (or (string? type-expr)
                 (and (map? type-expr)
                      (string? (:base-type type-expr))
                      (not (:param-types type-expr)))))
    (let [fn-name (refs/checker-name type-expr)]
      (when (env-lookup-var env fn-name)
        fn-name))))

(defn- keep-refinements
  "TYPE-EXPR with its plain aliases expanded and every refinement it applies
   (itself included) kept named, normalized: the form a slot's type is
   recognised in (refinement-checker-for) and two such types compared."
  [env type-expr]
  (letfn [(nested [t]
            (cond
              (refinement-checker-for env t) t
              :else (if-let [e (expand-alias-once env t)]
                      (nested e)
                      (map-type-args nested t))))]
    (normalize-type (nested type-expr))))

(defn expand-type-aliases-keeping-refinements
  "TYPE-EXPR with its aliases expanded, except a refinement applied inside its
   type arguments, which stays named (`Array[Pair[String]]` keeps `Pair[String]`)
   so the element slot it types can still be recognised as one. TYPE-EXPR
   itself is expanded whatever it names: a caller typing a literal against it
   needs the base (`Array[...]`) to see what kind of literal is wanted."
  [env type-expr]
  (cond
    ;; No checking functions (no refinement in any type argument): nothing
    ;; to keep, so this is just expand-type-aliases.
    (nil? *refinement-sites*) (expand-type-aliases env type-expr)
    :else (if-let [e (expand-alias-once env type-expr)]
            (expand-type-aliases-keeping-refinements env e)
            (map-type-args (partial keep-refinements env) type-expr))))

(def ^:private builds-its-own-elements
  "Expressions whose elements reach a collection slot one by one, each
   recorded as its own site, or that start empty: a whole-collection check
   on them would only repeat those."
  #{:array-literal :map-literal :set-literal :create :nil})

(defn- record-refinement-site!
  "Record NODE as flowing into a slot of type SLOT-TYPE, when the program has
   a function checking that slot (refinement-checker-for). ACTUAL, when
   known, is NODE's own type: a value already typed as the slot is (`q`, a
   `Quantity`, added to an `Array[Quantity]`) was checked on the way in and
   is not recorded again. COLLECTIONS-ONLY? leaves a refinement slot
   (`Quantity`, `?Quantity`) to the walker's narrowing checks, which already
   cover a `let`, parameter, return or field of that type."
  ([env node slot-type] (record-refinement-site! env node slot-type nil false))
  ([env node slot-type actual collections-only?]
   (when-let [^java.util.HashMap sites *refinement-sites*]
     (when (map? node)
       (let [slot (keep-refinements env slot-type)]
         (when-let [fn-name (refinement-checker-for env slot)]
           (let [base (if (map? slot) (:base-type slot) slot)
                 collection? (not (env-lookup-type-alias env base))]
             (when-not (or (and collections-only? (not collection?))
                           (= :nil (:type node))
                           (and collection? (builds-its-own-elements (:type node)))
                           (and actual (= slot (keep-refinements env actual))))
               (.put sites node fn-name)))))))))

(defn- record-argument-refinements!
  "Record the ARGS of a call whose parameters PARAMS were checked against
   ARG-TYPES (any may be nil) under TYPE-MAP (record-refinement-site!). A
   parameter of a generic class written in its type parameters (`v: T`,
   `xs: Array[T]`) is resolved with RAW-TYPE-MAP, the receiver's arguments
   with their refinements kept: `Box[Quantity].set(v)` narrows `v` into a
   `Quantity`. Any other parameter is a slot only when it is typed as a
   collection of refinements (`xs: Array[Quantity]`); one typed as a
   refinement itself is checked by the routine (nex.walker)."
  [env args params arg-types type-map raw-type-map]
  (when *refinement-sites*
    (doseq [[arg param arg-type] (map vector args params (concat arg-types (repeat nil)))
            :let [declared (:type param)]
            :when declared]
      (let [via-generics (when (seq raw-type-map) (resolve-generic-type declared raw-type-map))]
        (if (and via-generics (not= via-generics declared))
          (record-refinement-site! env arg via-generics arg-type false)
          (record-refinement-site! env arg (resolve-generic-type declared type-map) arg-type true))))))

(defn reference-like-type?
  "Whether type is a reference-like (potentially detachable) object type."
  [t]
  (let [n (attachable-type t)
        base (cond
               (string? n) n
               (map? n) (:base-type n)
               :else nil)]
    (and (string? base)
         (not (#{"Integer" "Byte" "Integer16" "Integer32" "Real" "Char" "Boolean"} base)))))

(defn- auto-initializable-reference-type?
  "Whether type is a builtin reference type with a sensible empty default --
   String (\"\") or a collection (an empty Array/Map/Set) -- matching
   get-default-field-value in the interpreter and result-local-init-stmt in
   the JVM lowerer, so `result` need not be explicitly assigned on every path
   the way other reference-like types are."
  [t]
  (let [n (attachable-type t)
        base (cond
               (string? n) n
               (map? n) (:base-type n)
               :else nil)]
    (contains? #{"String" "Array" "Map" "Set"} base)))

(defn- attached-non-scalar-type?
  "Whether a type is an attached, non-scalar return type that must not
   implicitly fall back to nil."
  [t]
  (let [n (normalize-type t)]
    (and (not (detachable-type? n))
         (not= n "Void")
         (reference-like-type? n)
         (not (auto-initializable-reference-type? n)))))

(defn is-generic-type-param?
  "Check if a type is a generic type parameter (single uppercase letter)."
  ([type]
   (let [t (normalize-type type)]
     (and (string? t)
          (re-matches #"[A-Z][A-Za-z0-9_]*" t))))
  ([env type]
   (let [t (normalize-type type)]
     (and (string? t)
          (re-matches #"[A-Z][A-Za-z0-9_]*" t)
          ;; A generic param bound in scope (a class's own `[T]`, or a
          ;; `function reduce[T](...)`/`fn[T](...)`'s own) is registered as a
          ;; synthetic placeholder class by register-generic-param-classes!
          ;; so constraint/subtype checks have something to look up -- that
          ;; must NOT make it stop looking like a generic param here. Without
          ;; this, "T" reads as generic everywhere EXCEPT from inside the very
          ;; scope that declares it, which is backwards: comparing two
          ;; `Function(T, T): T`-shaped signatures from inside a generic
          ;; function's own body (e.g. an anonymous-function argument checked
          ;; against another generic function's unsubstituted parameter type)
          ;; is exactly where this predicate needs to say yes.
          (or (not (env-lookup-class env t))
              (:generic-param? (env-lookup-class env t)))
          (not (builtin-type? t))
          ;; A declared type alias names a concrete type, not a generic param.
          (not (env-lookup-type-alias env t))))))

(declare visible-class-defs)

(defn- declared-generic-param?
  [env type]
  (let [t (normalize-type type)
        current-class (some-> (env-lookup-var env "__current_class__")
                              type-name-string)
        current-class-def (when current-class
                            (env-lookup-class env current-class))
        current-class-generic? (some (fn [{:keys [name]}]
                                       (= (type-name-string name) t))
                                     (:generic-params current-class-def))
        visible-generic? (some (fn [class-def]
                                 (some (fn [{:keys [name]}]
                                         (= (type-name-string name) t))
                                       (:generic-params class-def)))
                               (visible-class-defs env))]
    (and (string? t)
         (re-matches #"[A-Z][A-Za-z0-9_]*" t)
         (or current-class-generic?
             visible-generic?))))

(defn- visible-class-defs
  [env]
  (let [here (vals @(:classes env))]
    (if-let [parent (:parent env)]
      (concat here (visible-class-defs parent))
      here)))

(defn- generic-param-constraint
  [env generic-name]
  (let [generic-name (type-name-string generic-name)
        current-class (env-lookup-var env "__current_class__")
        current-class-constraint (when current-class
                                   (some (fn [{:keys [name constraint]}]
                                           (when (= (type-name-string name) generic-name)
                                             (type-name-string constraint)))
                                         (:generic-params (env-lookup-class env current-class))))
        visible-constraints (->> (visible-class-defs env)
                                 (mapcat :generic-params)
                                 (filter #(= (type-name-string (:name %)) generic-name))
                                 (keep (comp type-name-string :constraint))
                                 distinct
                                 vec)]
    (or current-class-constraint
        (when (= 1 (count visible-constraints))
          (first visible-constraints)))))

(defn- class-name-identity
  "Normalize a bare or qualified class-name string to a common identity for
   type-equality purposes — `Account` and `finance.Account`
   (docs/proposals/namespaces.md, Phase 3) name the SAME class whenever
   `Account` alone isn't ambiguous, and must compare equal: an interned
   class's actual type never changes depending on which spelling a caller
   happened to write. Resolves through env-lookup-class (the same choke
   point every other class-name resolution goes through) and prefers
   :true-name — the real bare identity check-program's qualified-class-defs
   stashes there — falling back to the resolved class-def's own :name.
   A lookup that throws (name not found, or ambiguous — env-lookup-class
   throws for that, see ambiguous-class-names) or a non-class string
   (builtins, generic param names) passes through unchanged; an ambiguous
   bare name reaching here at all means something upstream should already
   have thrown before two *values* of that type were ever being compared,
   so silently declining to normalize it here changes nothing observable."
  [env s]
  (if (and env (string? s))
    (if-let [cd (try (env-lookup-class env s) (catch Exception _ nil))]
      (or (:true-name cd) (:name cd) s)
      s)
    s))

(declare types-equal?)

(defn type-args-match?
  "Whether two type arguments are the same type, as generic invariance needs
   (Box[Dog] is not a Box[Animal]). An argument inference left open
   (unknown-type-arg) matches any; a written `Any` only `Any` — otherwise a
   Box[Dog] would pass as a Box[Any], and through it take a Cat."
  [env a b]
  (let [na (normalize-type a)
        nb (normalize-type b)
        args #(or (:type-params %) (:type-args %))]
    (cond
      (or (= na unknown-type-arg) (= nb unknown-type-arg)) true
      ;; Array[?String] is not an Array[String], whose elements are never
      ;; nil, nor the other way round, whose `put(nil)` the first refuses.
      (not= (detachable-type? na) (detachable-type? nb)) false
      (or (= na "Any") (= nb "Any")) (= na nb)
      (and (map? na) (map? nb)
           (not= "Function" (:base-type na))
           (not= "Function" (:base-type nb)))
      (and (types-equal? env (:base-type na) (:base-type nb))
           (= (count (args na)) (count (args nb)))
           (every? true? (map #(type-args-match? env %1 %2) (args na) (args nb))))
      :else (types-equal? env na nb))))

(defn types-equal?
  "Check if two types are equal"
  ([type1 type2]
   (types-equal? nil type1 type2))
  ([env type1 type2]
   (let [t1 (normalize-type type1)
         t2 (normalize-type type2)]
     (or (= t1 t2)
         (and env (string? t1) (string? t2)
              (= (class-name-identity env t1) (class-name-identity env t2)))
         ;; Any is compatible with all types
         (or (= t1 "Any") (= t2 "Any"))
         ;; A generic type parameter is opaque: while checking a generic
         ;; declaration's own body in the abstract, it is equal only to
         ;; itself (already handled by `(= t1 t2)` above) -- never to a
         ;; different generic name (that let a G-typed value flow into an
         ;; unrelated T-typed slot) and never to a concrete type either (that
         ;; let `function f[G](x: G): Integer do result := x end` silently
         ;; accept any G as an Integer). A caller with an actual binding for a
         ;; generic name resolves it via resolve-generic-type BEFORE reaching
         ;; this comparison (see infer-free-function-return-type, the callN
         ;; argument-checking path, check-override-conformance, and the
         ;; Function-signature branch of types-compatible? below) -- so by the
         ;; time a bare generic name reaches here unresolved, there either is
         ;; no caller-provided binding to apply (the declaration-checking
         ;; case), or resolution has already happened and this name is
         ;; genuinely a mismatch.
         ;; Function types are equal iff they have the same parameter types and
         ;; the same return type (parameter names are irrelevant). Their
         ;; conformance under subtyping -- contravariant parameters, covariant
         ;; return -- is handled separately by types-compatible?,
         ;; so two differing signatures must NOT be reported equal here on the
         ;; strength of a shared (empty) :type-params list.
         (and (map? t1) (map? t2)
              (= (:base-type t1) "Function") (= (:base-type t2) "Function")
              (= (mapv :type (:param-types t1)) (mapv :type (:param-types t2)))
              (= (:return-type t1) (:return-type t2)))
         ;; Handle other parameterized types, argument by argument (see
         ;; type-args-match?: an inferred `Ok[Integer, unknown]` matches
         ;; `Ok[Integer, String]`; a written `Any` argument is only `Any`).
         (and (map? t1) (map? t2)
              (not= (:base-type t1) "Function")
              (= (:base-type t1) (:base-type t2))
              (= (count (:type-params t1)) (count (:type-params t2)))
              (every? (fn [[a b]] (type-args-match? env a b))
                      (map vector (:type-params t1) (:type-params t2))))
         ;; Allow base class name to match parameterized type (e.g., "Box" matches {:base-type "Box", ...})
         (or (and (string? t1) (map? t2) (= t1 (:base-type t2)))
             (and (map? t1) (string? t2) (= (:base-type t1) t2)))))))

(defn class-subtype?
  "Check if sub is the same as or a subclass of super."
  [env sub super]
  (let [sub (normalize-type sub)
        super (normalize-type super)]
    (cond
      (or (nil? sub) (nil? super)) false
      (= super "Any") true
      (= sub super) true
      (not (and (string? sub) (string? super))) false
      :else
      (let [sub (or (when-not (env-lookup-class env sub)
                      (generic-param-constraint env sub))
                    sub)
            super (or (when-not (env-lookup-class env super)
                        (generic-param-constraint env super))
                      super)
            ;; A parent recorded via a qualified `inherit` clause (`inherit
            ;; flex/Rule`, walked to the :parent string "flex.Rule") must
            ;; still match a SUPER written bare ("Rule") — the same identity
            ;; normalization types-equal? already applies to a direct
            ;; comparison (see class-name-identity), needed again here since
            ;; the ancestor walk compares :parent strings that types-equal?
            ;; never sees. Without it, a class inherited through its
            ;; qualified name was accepted everywhere BUT as an argument to a
            ;; parameter typed with the same class's bare name — "Expected
            ;; Rule, got Percent_Off" even though Percent_Off truly does
            ;; inherit Rule, just spelled "flex/Rule" at the inherit site.
            super-identity (class-name-identity env super)]
        (letfn [(sub? [current seen]
                  (if (contains? seen current)
                    false
                    (if-let [class-def (env-lookup-class env current)]
                      (let [parents (map :parent (:parents class-def))
                            seen (conj seen current)]
                        (or (some #(= (class-name-identity env %) super-identity) parents)
                            (some #(sub? % seen) parents)))
                      false)))]
          (sub? sub #{}))))))

(declare types-compatible?)
(declare lookup-class-method)
(declare merge-inferred-generic-bindings)
(declare infer-generic-type-map-from-arg)
(declare generic-names-in-type)
(declare resolve-generic-type)

(defn- substitute-type-params
  "Replace generic parameter names in `t` using `subst` (param name -> type)."
  [t subst]
  (let [t (normalize-type t)]
    (cond
      (string? t) (get subst t t)
      (and (map? t) (:type-params t))
      (assoc t :type-params (mapv #(substitute-type-params % subst) (:type-params t)))
      :else t)))

(defn- ancestor-instantiation
  "Walk `sub`'s inheritance chain looking for `super-name`, substituting generic
   arguments through each `inherit` clause. Returns the type arguments `sub`
   supplies to `super-name` (a vector, possibly empty), or nil when `super-name`
   is not an ancestor.

   This is what lets a non-generic heir of an instantiated generic conform to its
   parent: `class Over_Amount inherit Spec[Draft]` carries no arguments of its
   own, yet instantiates `Spec` at `[Draft]`. It equally handles arguments that
   are threaded (`C[T] inherit P[T]`), reordered, or nested (`C[T] inherit
   P[Array[T]]`).

   Compares names through class-name-identity, not raw `=` — SUPER-NAME may
   be written bare while a step of the walk (SUB-NAME itself, or a `parent`
   string found along the way) is qualified, e.g. `inherit flex/Spec[T]`
   walked to \"flex.Spec\" against a parameter typed bare `Spec[Integer]`.
   Both denote the same class whenever the bare name isn't itself ambiguous
   (see class-name-identity) — without this normalization here, a generic
   heir reached through a qualified `inherit` clause was rejected as not
   conforming to its own parent's bare-named parameterized type, the exact
   generic-type analog of the fix class-subtype? needed for non-generic
   inheritance."
  [env sub-name sub-args super-name seen]
  (cond
    (= (class-name-identity env sub-name) (class-name-identity env super-name)) (vec sub-args)
    (contains? seen sub-name) nil
    :else
    (when-let [class-def (env-lookup-class env sub-name)]
      (let [gparams (map #(type-name-string (:name %)) (:generic-params class-def))
            subst (zipmap gparams sub-args)
            seen (conj seen sub-name)]
        (some (fn [{:keys [parent generic-args]}]
                (ancestor-instantiation
                 env parent
                 (mapv #(substitute-type-params % subst) generic-args)
                 super-name seen))
              (:parents class-def))))))

(defn- generic-class-conforms?
  "Does class type `a1` conform to the parameterized class type `a2`, given the
   generic arguments `a1` supplies to `a2`'s base class along its inheritance
   chain? `a1` may be a bare class name (a non-generic heir) or parameterized."
  [env a1 a2]
  (let [b1 (if (map? a1) (:base-type a1) a1)
        args1 (if (map? a1) (vec (:type-params a1)) [])
        b2 (:base-type a2)
        args2 (vec (:type-params a2))]
    (boolean
     (when (and (string? b1) (string? b2) (seq args2)
                (not= b1 "Function") (not= b2 "Function"))
       (when-let [inst (ancestor-instantiation env b1 args1 b2 #{})]
         ;; Type arguments are invariant, as for the same-base case in
         ;; types-compatible?.
         (and (= (count inst) (count args2))
              (every? true? (map #(type-args-match? env %1 %2) inst args2))))))))

(declare narrows-any?)

(defn- attachable-outer-type
  "attachable-type: a type without its own `?`, its arguments, parameter and
   return types keeping theirs."
  [t]
  (attachable-type t))

(defn types-compatible?
  "Check if two types are compatible (including inheritance)."
  [env type1 type2]
  (let [type1 (expand-type-aliases env type1)
        type2 (expand-type-aliases env type2)
        t1 (normalize-type type1) ;; source type
        t2 (normalize-type type2) ;; target type
        d1 (detachable-type? t1)
        d2 (detachable-type? t2)
        a1 (attachable-outer-type t1)
        a2 (attachable-outer-type t2)]
    (cond
      ;; Nil can only flow into detachable/reference-like targets.
      (= t1 "Nil")
      (or d2
          (= a2 "Any"))

      ;; Detachable value must not flow into attachable target.
      (and d1 (not d2))
      false

      :else
      (or (types-equal? env a1 a2)
          ;; A named class that implements the Function protocol — a free
          ;; function's generated `<name>_Function` wrapper (`inherit
          ;; Function`, a single `callN` method; see
          ;; `nex.walker/build-function-node`), or any user class declared
          ;; the same way — is compatible with a structural `Function(...)`
          ;; target when its own `callN` signature conforms. Passing a free
          ;; function by name (`filter_items(is_rare_or_legendary)`) resolves
          ;; to this generated class name as a bare string (`env-add-var`
          ;; binds a function's identifier to `(:class-name fn-def)`), which
          ;; none of the other branches here recognize: the string/string
          ;; branch below only accepts a bare "Function" target, and the
          ;; map/map branch only compares two already-structural types.
          ;; Reuses that map/map branch by building the same shape of
          ;; structural type for a1 from the class's callN method and
          ;; recursing, rather than duplicating the contravariant-params/
          ;; covariant-return comparison here.
          ;;
          ;; A1 is a MAP rather than a bare string when it names a still- (or
          ;; explicitly-)parameterized generic class — a generic function
          ;; pinned to a concrete type via `name[Integer]` (see
          ;; resolve-explicit-generic-args) resolves to exactly this shape.
          ;; Its callN signature is stated in the class's OWN unresolved
          ;; generic-param names (e.g. literally "T"), so those must be
          ;; substituted via A1's :type-args before the structural comparison
          ;; below means anything — the identical substitution
          ;; nex.lower/infer-call-type performs for the same reason on the
          ;; compiled backend's own, separate return-type inference.
          ;;
          ;; Excludes a1 already being the literal structural "Function"
          ;; shape itself (a1's own :base-type = "Function") -- that case is
          ;; NOT a class reference at all, it's a genuine two-signatures
          ;; comparison, and belongs solely to the contravariant/covariant
          ;; function-signature branch further below. Without this exclusion,
          ;; a1 = "Function" trivially satisfies class-subtype? against
          ;; itself and resolves to the generic, Any-typed builtin callN
          ;; (register-function-call-methods!) instead, discarding the real
          ;; parameter/return types and recursing on a degraded signature —
          ;; for a nested Function-in-Function type this recurses forever
          ;; (StackOverflowError), and for anything else it would silently
          ;; accept incompatible signatures as Any-compatible.
          (and (or (string? a1) (and (map? a1) (not= (:base-type a1) "Function")))
               (map? a2) (= (:base-type a2) "Function") (:param-types a2)
               (let [a1-base (if (string? a1) a1 (:base-type a1))]
                 (and (class-subtype? env a1-base "Function")
                      (when-let [method-sig (lookup-class-method env a1-base (str "call" (count (:param-types a2)))
                                                                 (count (:param-types a2)))]
                        (let [type-map (when (map? a1)
                                        (let [class-def (env-lookup-class env a1-base)
                                              explicit-args (or (:type-args a1) (:type-params a1))]
                                          (when (seq explicit-args)
                                            (into {} (map (fn [p a] [(:name p) a])
                                                         (:generic-params class-def) explicit-args)))))
                              raw-sig {:base-type "Function"
                                       :param-types (mapv (fn [p] {:name (:name p) :type (:type p)})
                                                          (:params method-sig))
                                       :return-type (:return-type method-sig)}]
                          (types-compatible? env
                                             (if (seq type-map) (resolve-generic-type raw-sig type-map) raw-sig)
                                             a2))))))
          ;; Function type with signature is compatible with bare Function
          (and (map? a1) (= (:base-type a1) "Function") (:param-types a1) (= a2 "Function"))
          ;; Two function signatures: parameters CONTRAVARIANT, return COVARIANT.
          ;; a1 is the source (value) type; a2 the target (expected) type. The
          ;; value conforms when it accepts at least what the target promises to
          ;; pass (params contravariant) and returns at most what the target
          ;; promises to deliver (return covariant).
          (and (map? a1) (map? a2)
               (= (:base-type a1) "Function") (= (:base-type a2) "Function")
               (:param-types a1) (:param-types a2)
               (= (count (:param-types a1)) (count (:param-types a2)))
               ;; a2 (the target) may be written in terms of the callee's own,
               ;; still-unbound generic params (`Function(v: G): T`). Unify
               ;; those against a1's actual, concrete signature first and
               ;; compare against the SUBSTITUTED target -- rather than
               ;; comparing the raw generic names, which relied on a generic
               ;; name being treated as compatible with anything.
               (let [generic-names (generic-names-in-type env a2)
                     type-map (when (seq generic-names)
                                (reduce (fn [acc [d a]]
                                          (merge-inferred-generic-bindings
                                           env acc (infer-generic-type-map-from-arg env generic-names d a)))
                                        {}
                                        (cond-> (mapv vector (map :type (:param-types a2)) (map :type (:param-types a1)))
                                          (and (:return-type a2) (:return-type a1))
                                          (conj [(:return-type a2) (:return-type a1)]))))
                     a2' (if (seq type-map) (resolve-generic-type a2 type-map) a2)]
                 ;; Any is a wildcard to types-compatible?, so each direction
                 ;; also refuses an Any that would be narrowed implicitly:
                 ;; `fn (x: Integer)` is no Function(x: Any), and `fn (): Any`
                 ;; no Function(): Integer.
                 (and (every? true?
                              (map (fn [p1 p2]
                                     ;; contravariant: target param must conform to source param
                                     (and (not (narrows-any? env (:type p1) (:type p2)))
                                          (types-compatible? env (:type p2) (:type p1))))
                                   (:param-types a1) (:param-types a2')))
                      (or (nil? (:return-type a1)) (nil? (:return-type a2'))
                          ;; covariant: source return must conform to target return
                          (and (not (narrows-any? env (:return-type a2') (:return-type a1)))
                               (types-compatible? env (:return-type a1) (:return-type a2')))))))
          (and (string? a1) (string? a2) (class-subtype? env a1 a2))
          (and (map? a1) (string? a2) (class-subtype? env (:base-type a1) a2))
          ;; Conformance to a parameterized target through an instantiated
          ;; generic parent. A non-generic heir (`class Over_Amount inherit
          ;; Spec[Draft]`) has a bare class name as its type but still conforms
          ;; to `Spec[Draft]`, so the source may be a string here; the arguments
          ;; come from the inherit clause rather than from the source type.
          (and (map? a2) (or (string? a1) (map? a1))
               (generic-class-conforms? env a1 a2))
          ;; Same-base-type conformance. Function types are excluded here: their
          ;; conformance is decided solely by the function-signature branch above
          ;; (contravariant params, covariant return), so two distinct function
          ;; signatures are NOT silently accepted as a no-type-params class match.
          ;; Inheritance between *different* base types is handled by the
          ;; generic-class-conforms? branch above, which resolves the heir's
          ;; arguments through its inherit clause instead of assuming they line up
          ;; positionally with the parent's.
          ;;
          ;; Type arguments are invariant: Box[Dog] does not conform to
          ;; Box[Animal], or an Animal could be put into the Box[Dog] through
          ;; it (see type-args-match?).
          (and (map? a1) (map? a2)
               (not= (:base-type a1) "Function") (not= (:base-type a2) "Function")
               (= (:base-type a1) (:base-type a2))
               (= (count (:type-params a1)) (count (:type-params a2)))
               (every? true? (map #(type-args-match? env %1 %2)
                                  (:type-params a1) (:type-params a2))))))))

(defn validate-generic-args
  "Validate generic arguments against a class's generic constraints -- or, when
   CLASS-NAME instead names a `declare type Name[T, ...] = ...` generic alias,
   against that alias's own generic-param list. Aliases and classes share one
   name to look up against here (a name is never both), so this single check
   covers `Pair[Integer]` in an annotation exactly like `Box[Integer]`, with
   no separate alias-specific arity path."
  [env class-name generic-args]
  (when (seq generic-args)
    (let [class-def (env-lookup-class env class-name)
          generic-params (or (:generic-params class-def)
                             (env-lookup-type-alias-generic-params env class-name))]
      (when (seq generic-params)
        (when (not= (count generic-params) (count generic-args))
          (throw (ex-info (str "Type argument count mismatch for " class-name)
                          {:error (type-error
                                   (str "Expected " (count generic-params)
                                        " type arguments, got " (count generic-args)))})))
        (doseq [[param arg] (map vector generic-params generic-args)]
          (when-let [constraint (:constraint param)]
            (when-not (types-compatible? env arg constraint)
              (let [message (str "Type argument " (display-type arg)
                                 " does not satisfy constraint " (display-type constraint))]
                (throw (ex-info message {:error (type-error message)}))))))))))

(defn validate-type-annotation
  "Validate parameterized type annotations against generic constraints."
  [env type-expr]
  (let [t (normalize-type type-expr)]
    (when (map? t)
      (let [base (:base-type t)
            args (or (:type-args t) (:type-params t))]
        (validate-generic-args env base args)
        (doseq [arg args]
          (validate-type-annotation env arg))))))

(defn is-numeric-type?
  "Check if a type is numeric"
  [type]
  (let [t (normalize-type type)]
    (or (= t "Integer")
        (contains? sized-integer-types t)
        (= t "Real"))))

(defn sortable-array-element-type?
  [env elem-type]
  (let [t (attachable-type (normalize-type elem-type))]
    (or (= t "String")
        (= t "Char")
        (= t "Boolean")
        (is-numeric-type? t)
        (types-compatible? env t "Comparable"))))

(declare user-cursor-item-type)

(defn cursor-item-type
  "Return the static element type yielded when iterating over target-type.
   The two-argument form also understands a user class that defines
   `cursor()`: the element type is then the `item` return type of the cursor
   class it returns (`Byte_Array` yields `Byte`), rather than `Any`."
  ([env target-type]
   (let [t (cursor-item-type target-type)]
     (if (= t "Any")
       (or (user-cursor-item-type env target-type) "Any")
       t)))
  ([target-type]
  (let [t (attachable-type (normalize-type target-type))
        base (if (map? t) (:base-type t) t)
        type-args (when (map? t) (or (:type-params t) (:type-args t)))]
    (case base
      "Array" (or (first type-args) "Any")
      "Set" (or (first type-args) "Any")
      "String" "Char"
      "Map" {:base-type "Map_Entry"
             :type-params [(or (first type-args) "Any") (or (second type-args) "Any")]}
      "Cursor" "Any"
      "Interval" "Integer"
      "Any"))))

(declare check-expression)

(defn- user-cursor-item-type
  "The element type of `across` over a value of class type TARGET-TYPE that is
   not one of the built-in collections: a Cursor (its own `item`), an Iterable,
   or any class with a zero-argument `cursor` method (the `item` of the cursor
   that returns). Typed by checking `t.item()` or `t.cursor().item()` on a
   variable of that type, so inheritance, generic substitution (`Stack[String]`
   whose `cursor(): Stack_Cursor[G]` yields Strings) and overriding (a class
   that inherits a bare `Cursor` but declares `item(): Integer`) are all
   resolved by the ordinary call rules. Nil when the type is not iterable."
  [env target-type]
  (let [t (attachable-type (normalize-type target-type))
        base (if (map? t) (:base-type t) t)]
    (when (and (string? base) (env-lookup-class env base))
      (try
        (let [tmp (make-type-env env)
              call (fn [target method]
                     (binding [*collected-errors* nil]
                       (check-expression tmp {:type :call :target target :method method
                                              :args [] :has-parens true})))]
          (env-add-var tmp "__iter_target__" t)
          (if (class-subtype? env base "Cursor")
            (call "__iter_target__" "item")
            (let [cursor-type (call "__iter_target__" "cursor")]
              (env-add-var tmp "__iter_cursor__" cursor-type)
              (call "__iter_cursor__" "item"))))
        (catch Exception _ nil)))))

(defn- collect-generic-names-from-type
  [type-expr]
  (let [t (normalize-type type-expr)]
    (cond
      (string? t) #{t}
      (map? t) (reduce set/union #{}
                       (map collect-generic-names-from-type
                            (or (:type-params t) (:type-args t) [])))
      :else #{})))

(defn- generic-constraint-map
  [class-defs]
  (reduce (fn [acc {:keys [name generic-params]}]
            (if (or (builtin-type? name) (empty? generic-params))
              acc
              (reduce (fn [inner {:keys [name constraint]}]
                        (let [name (type-name-string name)
                              constraint (type-name-string constraint)]
                          (cond
                            (not (contains? inner name)) (assoc inner name constraint)
                            (and (nil? (get inner name)) constraint) (assoc inner name constraint)
                            :else inner)))
                      acc
                      generic-params)))
          {}
          class-defs))

(defn- register-generic-param-classes!
  [env generic-params]
  (doseq [{:keys [name constraint]} generic-params]
    (let [name (type-name-string name)
          constraint (type-name-string constraint)]
      (when (and name
                 (not (builtin-type? name))
                 (not (env-lookup-class env name)))
        (env-add-class env name
                       (cond-> {:name name
                                :deferred? true
                                :generic-param? true
                                :generic-params nil
                                :parents [{:parent "Any"}]
                                :body []}
                         constraint
                         (update :parents conj {:parent constraint})))))))

(defn- register-visible-generic-classes!
  [env class-defs var-types]
  (let [constraint-map (generic-constraint-map class-defs)
        visible-generic-names (reduce set/union #{}
                                      (map collect-generic-names-from-type (vals var-types)))]
    (doseq [generic-name visible-generic-names]
      (when (and (not (builtin-type? generic-name))
                 (not (env-lookup-class env generic-name)))
        (register-generic-param-classes!
         env
         [{:name generic-name :constraint (get constraint-map generic-name)}])))))

(defn integral-type?
  "Check if a type is an integral numeric type. The sized types count:
   arithmetic on them promotes to Integer, so `Byte / Byte` is integral division."
  [type]
  (let [t (normalize-type type)]
    (or (= t "Integer") (contains? sized-integer-types t))))

(defn division-result-type
  "Infer the result type of division.
   Integral / integral stays integral; any non-integral operand yields Real."
  [left-type right-type]
  (if (and (integral-type? left-type) (integral-type? right-type))
    "Integer"
    "Real"))

(defn numeric-result-type
  "Infer a common numeric type for non-division arithmetic.
   Real wins over the integral types; a sized operand (Byte, Integer16,
   Integer32) promotes to Integer, so the result of arithmetic is never a sized
   type (narrow it back with `to_byte` / `to_integer16` / `to_integer32`)."
  [left-type right-type]
  (let [left (normalize-type left-type)
        right (normalize-type right-type)]
    (cond
      (or (= left "Real") (= right "Real")) "Real"
      :else "Integer")))

(defn power-result-type
  "Infer the result type of exponentiation.
   Integral ^ integral stays integral; any non-integral operand yields Real."
  [left-type right-type]
  (division-result-type left-type right-type))

(defn is-comparable-type?
  "Check if a type supports comparison operators"
  [type]
  (let [t (normalize-type type)]
    (or (is-numeric-type? t)
        (= t "String")
        (= t "Char"))))

;;
;; Expression Type Checking
;;

(declare check-expression)
(declare check-expression-with-expected)
(declare any-into-concrete-without-convert?)
(declare throw-any-narrowing-error!)
(declare collect-class-info)
(declare check-class)
(declare check-method)
(declare collect-pending-closure-signatures)
(declare convert-guard-binding)
(declare convert-guard-bindings)
(declare attached-test-guards)
(declare resolve-generic-type)
(declare build-generic-type-map)
(declare lookup-class-field-member)

(defn- check-sized-literal-range
  "The type of a signed fixed-width literal. The walker admits 2^(bits-1) so that
   `-32768i16` parses; a positive one is out of range here."
  [{:keys [value]} type-name lo hi]
  (when-not (<= lo value hi)
    (throw (ex-info (str type-name " literal out of range")
                    {:error (type-error (str type-name " literal " value " is outside "
                                             lo ".." hi))})))
  type-name)

(defn check-literal
  "Check the type of a literal expression"
  [env expr]
  (case (:type expr)
    :integer "Integer"
    :byte "Byte"
    :int16 (check-sized-literal-range expr "Integer16" -32768 32767)
    :int32 (check-sized-literal-range expr "Integer32" -2147483648 2147483647)
    :real "Real"
    :string "String"
    :char "Char"
    :boolean "Boolean"
    :nil "Nil"
    (throw (ex-info "Unknown literal type" {:expr expr}))))

(declare feature-members)
(declare public-member?)

(def ^:dynamic *extension-body-of*
  "While a routine added by an `extend` block is checked, the name of the
   class it extends; nil otherwise. An extension is written by a client of
   its target, not by the target's author, so its body gets a client's view:
   no private features, and no field assignment
   (docs/proposals/open-features.md, \"Visibility of the target's features\")."
  nil)

(defn- same-class?
  "Whether the class names A and B name one class. A class interned by path
   (`intern math/Big_Integer`) is checked as its qualified name,
   `math.Big_Integer`, while a type written in it, `other: Big_Integer`,
   names it bare: both lead to its definition, whose :qualified-name they
   share. Two classes of one bare name from different paths do not."
  [env a b]
  (or (= a b)
      (let [qualified (fn [n] (try (some-> (env-lookup-class env n) :qualified-name)
                                   (catch clojure.lang.ExceptionInfo _ nil)))
            qa (qualified a)]
        (and (some? qa) (= qa (qualified b))))))

(defn- class-own-access?
  "True when code running as CALLER-CLASS-NAME may use CN's class-private
   powers (private features, field writes): CN's own code, but not an
   extension's, even though an extension's body runs as its target class."
  [env caller-class-name cn]
  (and (nil? *extension-body-of*) (same-class? env caller-class-name cn)))

(defn lookup-class-method
  "Look up a method on a class and its parent chain"
  ([env class-name method-name]
   (lookup-class-method env class-name method-name nil class-name))
  ([env class-name method-name arity]
   (lookup-class-method env class-name method-name arity class-name))
  ([env class-name method-name arity caller-class-name]
   (let [class-name (or (when-not (env-lookup-class env class-name)
                          (generic-param-constraint env class-name))
                        class-name)]
     (letfn [(lookup-method [cn visited]
               (when (and cn (not (contains? visited cn)))
                 (let [class-def (env-lookup-class env cn)
                       visited' (conj visited cn)
                       method-sig (env-lookup-method env cn method-name arity)
                       feature-member (when class-def
                                        (some (fn [member]
                                                (when (and (= (:type member) :method)
                                                           (= (:name member) method-name)
                                                           (or (nil? arity)
                                                               (= (count (or (:params member) [])) arity)))
                                                  member))
                                              (feature-members class-def)))
                       own-method (when (and method-sig
                                             (or (nil? feature-member)
                                                 (class-own-access? env caller-class-name cn)
                                                 (public-member? feature-member)))
                                  ;; Record where the routine was declared: an
                                  ;; inherited routine's signature is written in
                                  ;; its declaring class's generic parameters, so
                                  ;; callers need that class to resolve them.
                                    (assoc method-sig :declaring-class cn))]
                   (or own-method
                       (when class-def
                         (some (fn [{:keys [parent]}]
                                 (lookup-method parent visited'))
                               (:parents class-def)))))))]
       (lookup-method class-name #{})))))

(defn lookup-class-method-any-arity
  "Look up a method name on a class and its parent chain, ignoring arity."
  [env class-name method-name caller-class-name]
  (let [class-name (or (when-not (env-lookup-class env class-name)
                         (generic-param-constraint env class-name))
                       class-name)]
    (letfn [(lookup-method [cn visited]
              (when (and cn (not (contains? visited cn)))
                (let [class-def (env-lookup-class env cn)
                      visited' (conj visited cn)
                      method-sig (env-lookup-method env cn method-name)
                      feature-member (when class-def
                                       (some (fn [member]
                                               (when (and (= (:type member) :method)
                                                          (= (:name member) method-name))
                                                 member))
                                             (feature-members class-def)))
                      own-method (when (and method-sig
                                            (or (nil? feature-member)
                                                (class-own-access? env caller-class-name cn)
                                                (public-member? feature-member)))
                                   method-sig)]
                  (or own-method
                      (when class-def
                        (some (fn [{:keys [parent]}]
                                (lookup-method parent visited'))
                              (:parents class-def)))))))]
      (lookup-method class-name #{}))))

(defn- resolve-imported-java-class
  [env class-name]
  (when (string? class-name)
    (let [class-def (env-lookup-class env class-name)
          qualified-name (or (:import class-def)
                             (when (str/includes? class-name ".")
                               class-name))]
      (when qualified-name
        (try
          (Class/forName qualified-name)
          (catch Exception _
            nil))))))

(defn- known-reference-type
  [env ^Class klass]
  (let [simple-name (.getSimpleName klass)]
    (cond
      (builtin-type? simple-name) simple-name
      (env-lookup-class env simple-name) simple-name
      :else "Any")))

(defn- java-class->nex-type
  [env ^Class klass]
  (cond
    (nil? klass) "Any"
    (= klass Void/TYPE) "Void"
    (= klass java.lang.Void) "Void"
    (.isArray klass)
    {:base-type "Array"
     :type-params [(java-class->nex-type env (.getComponentType klass))]}

    (= klass java.lang.String) "String"

    (or (= klass Byte/TYPE)
        (= klass java.lang.Byte)
        (= klass Short/TYPE)
        (= klass java.lang.Short)
        (= klass Integer/TYPE)
        (= klass java.lang.Integer))
    "Integer"

    (or (= klass Long/TYPE)
        (= klass java.lang.Long))
    "Integer"

    (or (= klass Float/TYPE)
        (= klass java.lang.Float)
        (= klass Double/TYPE)
        (= klass java.lang.Double))
    "Real"

    (or (= klass Boolean/TYPE)
        (= klass java.lang.Boolean))
    "Boolean"

    (or (= klass Character/TYPE)
        (= klass java.lang.Character))
    "Char"

    (= klass java.lang.Object) "Any"

    :else
    (known-reference-type env klass)))

(defn- reflected-java-method-signatures
  [env class-name method-name argc static?]
  (when-let [klass (resolve-imported-java-class env class-name)]
    (->> (.getMethods ^Class klass)
         (filter (fn [^java.lang.reflect.Method method]
                   (and (= (.getName method) method-name)
                        (= (java.lang.reflect.Modifier/isStatic (.getModifiers method)) static?)
                        (= (alength (.getParameterTypes method)) argc))))
         (mapv (fn [^java.lang.reflect.Method method]
                 {:params (mapv (fn [index ^Class param-type]
                                  {:name (str "arg" index)
                                   :type (java-class->nex-type env param-type)})
                                (range argc)
                                (.getParameterTypes method))
                  :return-type (java-class->nex-type env (.getReturnType method))})))))

(defn- reflected-java-method-signature
  [env class-name method-name arg-types static?]
  (let [static? (boolean static?)]
    (some (fn [signature]
            (when (every? true?
                          (map (fn [arg-type param]
                                 (types-compatible? env arg-type (:type param)))
                               arg-types
                               (:params signature)))
              signature))
          (reflected-java-method-signatures env class-name method-name (count arg-types) static?))))

(defn- class-java-superclass-name
  "The name of the concrete Java class CLASS-NAME (or one of its Nex
   ancestors) extends via `inherit` (Phase 2, docs/proposals/java-interop.md),
   or nil. At most one exists anywhere in the chain — check-inheritance
   enforces that the JVM's single-inheritance rule holds."
  [env class-name]
  (letfn [(walk [cn visited]
            (when (and cn (not (contains? visited cn)))
              (when-let [class-def (env-lookup-class env cn)]
                (let [visited' (conj visited cn)]
                  (some (fn [{:keys [parent]}]
                          (let [parent-def (env-lookup-class env parent)
                                real-nex-class? (and parent-def (not (:import parent-def)))]
                            (if real-nex-class?
                              (walk parent visited')
                              (when-let [^Class klass (resolve-imported-java-class env parent)]
                                (when-not (.isInterface klass) parent)))))
                        (:parents class-def))))))]
    (walk class-name #{})))

(defn- reflected-java-constructor-arities
  "The arities of KLASS's public constructors — used by
   check-java-super-constructor-call, at the same name+arity precision as the
   rest of Phase 1/2's Java-interop checks (no full per-argument type
   verification, matching the settled simplification for interface method
   coverage)."
  [^Class klass]
  (->> (.getConstructors klass)
       (filter #(java.lang.reflect.Modifier/isPublic (.getModifiers ^java.lang.reflect.Constructor %)))
       (map #(alength (.getParameterTypes ^java.lang.reflect.Constructor %)))
       set))

(defn- java-super-constructor-call?
  "True when STMT is `super.new(args)` or `<JavaSuperclassName>.new(args)` —
   the reserved selector (docs/proposals/java-interop.md) for forwarding to a
   Java superclass's real constructor."
  [super-name stmt]
  (and (map? stmt)
       (= :call (:type stmt))
       (= "new" (:method stmt))
       (or (and (map? (:target stmt)) (= :super (:type (:target stmt))))
           (= super-name (:target stmt)))))

(defn- check-java-super-constructor-call
  "For a class extending a concrete Java class, each constructor must open
   with exactly one super.new(args)/<JavaClassName>.new(args) call, matching
   one of the Java class's public constructors by arity — or, if omitted, the
   Java class must have a public no-arg constructor (mirroring javac's own
   implicit super()). The JVM requires the superclass constructor to run
   before `this` is touched at all, hence the first-statement requirement."
  [env class-name constructors]
  (when-let [super-name (class-java-superclass-name env class-name)]
    (let [^Class klass (resolve-imported-java-class env super-name)
          valid-arities (reflected-java-constructor-arities klass)
          ;; A class with no explicit `create` block still needs a Java
          ;; super-constructor call to exist somewhere (implicitly, if the
          ;; Java class has a no-arg constructor) — checked as if there were
          ;; one constructor with an empty body.
          ctors (if (seq constructors) constructors [{:name "make" :body [] :params []}])]
      (doseq [{ctor-name :name ctor-body :body ctor-params :params} ctors]
        (let [first-stmt (first ctor-body)
              ;; A fresh per-constructor env with its own params bound, mirroring
              ;; check-constructor's own ctor-env — super.new(...)'s arguments may
              ;; reference the constructor's parameters (the common case: forwarding
              ;; a Nex constructor arg straight into the Java super-constructor).
              ctor-env (make-type-env env)]
          (doseq [param ctor-params]
            (env-add-var ctor-env (:name param) (or (:type param) "Any")))
          (cond
            (java-super-constructor-call? super-name first-stmt)
            (let [arg-types (mapv #(check-expression ctor-env %) (:args first-stmt))]
              (when-not (contains? valid-arities (count arg-types))
                (throw (ex-info (str "No matching constructor for " super-name)
                                {:error (type-error
                                         (str class-name "'s super.new(...) call in " ctor-name
                                              " passes " (count arg-types) " argument(s); " super-name
                                              " has no public constructor of that arity."))}))))

            (some #(java-super-constructor-call? super-name %) ctor-body)
            (throw (ex-info (str "super.new(...) must be the first statement in " ctor-name)
                            {:error (type-error
                                     (str "In " class-name "." ctor-name ": the call to " super-name
                                          "'s constructor (super.new(...) or " super-name ".new(...)) "
                                          "must be the first statement — the JVM requires the "
                                          "superclass constructor to run before `this` is touched "
                                          "at all."))}))

            :else
            (when-not (contains? valid-arities 0)
              (throw (ex-info (str class-name "." ctor-name " must call " super-name "'s constructor")
                              {:error (type-error
                                       (str class-name "." ctor-name " must open with super.new(...) "
                                            "or " super-name ".new(...): " super-name " has no public "
                                            "no-arg constructor to call implicitly."))})))))))))

(defn lookup-class-field
  "Look up a field on a class and its parent chain."
  ([env class-name field-name]
   (lookup-class-field env class-name field-name class-name))
  ([env class-name field-name caller-class-name]
   (some-> (lookup-class-field-member env class-name field-name caller-class-name)
           :field-type)))

(defn lookup-class-field-member
  "Look up a field member on a class and its parent chain."
  ([env class-name field-name]
   (lookup-class-field-member env class-name field-name class-name))
  ([env class-name field-name caller-class-name]
   (letfn [(lookup-field [cn visited]
             (when (and cn (not (contains? visited cn)))
               (let [class-def (env-lookup-class env cn)
                     visited' (conj visited cn)
                     own-field
                     (when class-def
                       (some (fn [member]
                               (when (and (= (:type member) :field)
                                          (not (:constant? member))
                                          (= (:name member) field-name)
                                          (or (class-own-access? env caller-class-name cn)
                                              (public-member? member)))
                                 (assoc member :declaring-class cn)))
                             (feature-members class-def)))]
                 (or own-field
                     (when class-def
                       (some (fn [{:keys [parent]}]
                               (lookup-field parent visited'))
                             (:parents class-def)))))))]
     (lookup-field class-name #{}))))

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

(defn- visible-field-names
  "Names of the fields readable on CLASS-NAME from CALLER-CLASS-NAME, parents
   included — the same reachability `lookup-class-field-member` applies."
  [env class-name caller-class-name]
  (letfn [(walk [cn visited]
            (when (and cn (not (contains? visited cn)))
              (when-let [class-def (env-lookup-class env cn)]
                (concat
                 (keep (fn [m]
                         (when (and (= (:type m) :field)
                                    (not (:constant? m))
                                    (or (class-own-access? env caller-class-name cn)
                                        (public-member? m)))
                           (:name m)))
                       (feature-members class-def))
                 (mapcat (fn [{:keys [parent]}] (walk parent (conj visited cn)))
                         (:parents class-def))))))]
    (distinct (walk class-name #{}))))

(defn- registered-method-names
  "Names of the routines registered for class CN in ENV or any enclosing env."
  [env cn]
  (loop [e env, names #{}]
    (if e
      (recur (:parent e) (into names (keys (get @(:methods e) cn))))
      names)))

(defn- visible-routine-names
  "Names of the routines callable on CLASS-NAME from CALLER-CLASS-NAME, parents
   included, builtin types' too; internal names (`__...`, `$...`) left out."
  [env class-name caller-class-name]
  (letfn [(walk [cn visited]
            (when (and cn (not (contains? visited cn)))
              (let [class-def (env-lookup-class env cn)
                    ;; constructors share the registry, but are not called on an object
                    constructor? (fn [name]
                                   (and (some #(= (:name %) name) (lookup-class-constructors env cn))
                                        (not-any? #(and (= (:type %) :method) (= (:name %) name))
                                                  (when class-def (feature-members class-def)))))
                    private? (fn [name]
                               (some #(and (= (:type %) :method) (= (:name %) name)
                                           (not (public-member? %)))
                                     (when class-def (feature-members class-def))))]
                (concat
                 (remove #(or (str/starts-with? % "_") (str/starts-with? % "$")
                              (constructor? %)
                              (and (not (class-own-access? env caller-class-name cn)) (private? %)))
                         (registered-method-names env cn))
                 (mapcat (fn [{:keys [parent]}] (walk parent (conj visited cn)))
                         (:parents class-def))))))]
    (distinct (walk class-name #{}))))

(defn- edit-distance
  "Levenshtein distance between strings A and B."
  [^String a ^String b]
  (let [n (count b)]
    (peek
     (reduce (fn [prev [i ca]]
               (reduce (fn [row j]
                         (conj row (min (inc (peek row))
                                        (inc (nth prev (inc j)))
                                        (+ (nth prev j) (if (= ca (.charAt b j)) 0 1)))))
                       [(inc i)]
                       (range n)))
             (vec (range (inc n)))
             (map-indexed vector a)))))

(def ^:private feature-names-elsewhere
  "What other languages call a feature, and Nex's name for it."
  {"size" "length", "len" "length", "count" "length",
   "push" "add", "append" "add",
   "toString" "to_string", "str" "to_string",
   "toUpperCase" "to_upper", "upper" "to_upper",
   "toLowerCase" "to_lower", "lower" "to_lower"})

(defn- closest-name
  "The name in CANDIDATES most likely meant by NAME: what another language
   calls it (`size` for `length`), a small misspelling (`lenght`, `valu`), or
   a longer or shorter form of it (`increment` for `inc`); nil when none is
   close."
  [name candidates]
  (if-let [nex-name (some #{(get feature-names-elsewhere name)} candidates)]
    nex-name
    (closest-spelling name candidates)))

(defn- closest-spelling
  [name candidates]
  (->> candidates
       (keep (fn [c]
               (let [d (edit-distance name c)]
                 (when (or (<= d (cond (<= (count name) 2) 0
                                       (<= (count name) 4) 1
                                       :else (max 2 (quot (count name) 3))))
                           (and (>= (min (count name) (count c)) 3)
                                (or (str/starts-with? name c) (str/starts-with? c name))))
                   [d c]))))
       sort
       first
       second))

(def ^:private max-listed-features
  "Beyond this many, a class's features are not listed in an error: a builtin
   like String has dozens, and the suggestion is what helps."
  12)

(defn- extension-private-feature-message
  "While an extension's routine is checked (see *extension-body-of*), the
   error for NAME when it is a private feature of CLASS-NAME: the routine
   cannot see it because an extension is a client, not because it is
   missing. nil otherwise."
  [env class-name name]
  (when (and *extension-body-of* class-name)
    (when-let [class-def (env-lookup-class env class-name)]
      (when (some #(and (= name (:name %)) (not (public-member? %)))
                  (feature-members class-def))
        (str "`" name "` is private to " class-name ". The body of an 'extend "
             *extension-body-of* "' block is a client of " class-name
             " and sees only its public features.")))))

(defn- undefined-field-message
  "The error for NAME, which is not a feature of CLASS-NAME. Names the class,
   suggests the feature most likely meant, and lists what the class has when
   that is short — fields only when WRITING?, since only a field can be
   assigned. FROM-PATTERN adds the rule a `match` clause is most often
   tripping over: the name before the colon is a field, not a new binding.

   The listing is visibility-filtered, so it never discloses a private feature
   to a caller that could not use it."
  ([env class-name name caller-class-name from-pattern]
   (undefined-field-message env class-name name caller-class-name from-pattern false))
  ([env class-name name caller-class-name from-pattern writing?]
   (or
    (extension-private-feature-message env class-name name)
    (let [fields (visible-field-names env class-name caller-class-name)
         candidates (sort (distinct (concat fields
                                            (when-not (or writing? from-pattern)
                                              (visible-routine-names env class-name caller-class-name)))))
         kind (if (or writing? from-pattern) "field" "feature")
         suggestion (closest-name name candidates)]
     (str "`" name "` is not a " kind " of " class-name "."
          (when suggestion (str " Did you mean `" suggestion "`?"))
          (cond
            (empty? candidates) (str " " class-name " has no " kind "s you can use here.")
            (<= (count candidates) max-listed-features)
            (str " " class-name " has: " (str/join ", " candidates) "."))
          (when from-pattern
            (str " In a pattern the name before `:` is a field of the variant;"
                 " to bind a field to a local named `" name "`, write"
                 " `<field> as " name "`.")))))))

(defn- field-write-error
  [field-name declaring-class]
  (type-error
   (if *extension-body-of*
     (str "Cannot assign to field " field-name " in an 'extend "
          *extension-body-of* "' block. An extension is a client of "
          declaring-class " and changes its state only by calling its routines.")
     (str "Cannot assign to field " field-name
          " outside of class " declaring-class))))

(defn lookup-class-constant
  "Look up a constant on a class and its parent chain.
   Local constants always apply; inherited constants must be public."
  [env class-name constant-name]
  (letfn [(lookup-constant [cn visited inherited?]
            (when (and cn (not (contains? visited cn)))
              (let [class-def (env-lookup-class env cn)
                    visited' (conj visited cn)
                    own-constant (when class-def
                                   (some (fn [member]
                                           (when (and (= (:type member) :field)
                                                      (:constant? member)
                                                      (= (:name member) constant-name)
                                                      (or (and (not inherited?) (nil? *extension-body-of*))
                                                          (public-member? member)))
                                             member))
                                         (feature-members class-def)))]
                (or own-constant
                    (when class-def
                      (some (fn [{:keys [parent]}]
                              (lookup-constant parent visited' true))
                            (:parents class-def)))))))]
    (lookup-constant class-name #{} false)))

(defn lookup-class-constructors
  "Collect constructors declared on a class and inherited parent chain."
  [env class-name]
  (letfn [(collect-ctors [cn visited]
            (if (contains? visited cn)
              []
              (let [class-def (env-lookup-class env cn)
                    visited' (conj visited cn)
                    own (if class-def
                          (->> (:body class-def)
                               (filter #(= :constructors (:type %)))
                               (mapcat :constructors))
                          [])
                    inherited (if class-def
                                (mapcat (fn [{:keys [parent]}]
                                          (collect-ctors parent visited'))
                                        (:parents class-def))
                                [])]
                (concat own inherited))))]
    (collect-ctors class-name #{})))

(defn- class-own-constructor
  "A constructor declared directly on class-name (not inherited) matching
   ctor-name + arity. Mirrors `nex.lower`'s `class-constructor-def`: a
   `super.ctor(...)` constructor-chaining call may only reach the *immediate*
   super parent's own constructor, never a grandparent's — lowering has no
   mechanism to skip past a parent lacking a matching constructor, so the
   typechecker must not accept a call that only resolves further up."
  [env class-name ctor-name arity]
  (when-let [class-def (env-lookup-class env class-name)]
    (some #(when (and (= (:name %) ctor-name)
                      (= (count (or (:params %) [])) arity))
             %)
          (->> (:body class-def)
               (filter #(= :constructors (:type %)))
               (mapcat :constructors)))))

(defn- lookup-super-feature-method
  "A genuine feature-section method reachable from class-name or an ancestor,
   by name + arity — mirrors `nex.lower`'s `class-method-def` +
   `inherited-method-def`, which a `super.method(...)` call must agree with.
   Unlike an ordinary call (`lookup-class-method`), this never matches a
   constructor registered under the same name further up the chain — such a
   match type-checks but has nothing for lowering to call, surfacing as an
   opaque internal-error crash instead of a type error."
  [env class-name method-name arity]
  (letfn [(walk [cn visited]
            (when (and cn (not (contains? visited cn)))
              (let [class-def (env-lookup-class env cn)
                    visited' (conj visited cn)
                    own (when class-def
                          (some (fn [m]
                                  (when (and (= (:type m) :method)
                                             (= (:name m) method-name)
                                             (= (count (or (:params m) [])) arity))
                                    m))
                                (feature-members class-def)))]
                (or own
                    (when class-def
                      (some (fn [{:keys [parent]}] (walk parent visited'))
                            (:parents class-def)))))))]
    (walk class-name #{})))

(defn- bind-visible-class-fields!
  "Bind fields visible inside class-name into target-env.
   Own fields are always visible; inherited fields must be public."
  [target-env env class-name]
  (letfn [(bind-fields [cn subst visited inherited?]
            (when (and cn (not (contains? visited cn)))
              (when-let [class-def (env-lookup-class env cn)]
                (let [visited' (conj visited cn)]
                  (doseq [{:keys [parent generic-args]} (:parents class-def)]
                    ;; Restate the parent's generic parameters in this class's terms
                    ;; before descending, so a field declared `first: A` in
                    ;; `Pair[A, B]` binds as `Y` inside `C[X, Y] inherit Pair[Y, X]`
                    ;; and as `Draft` inside `class C inherit Pair[Draft, Final]`.
                    (let [parent-def (env-lookup-class env parent)
                          parent-params (map #(type-name-string (:name %))
                                             (:generic-params parent-def))
                          parent-args (mapv #(substitute-type-params % subst)
                                            (or generic-args []))]
                      (bind-fields parent (zipmap parent-params parent-args)
                                   visited' true)))
                  (doseq [member (feature-members class-def)]
                    (when (and (= (:type member) :field)
                               (not (:constant? member))
                               (or (and (not inherited?) (nil? *extension-body-of*))
                                   (public-member? member)))
                      (swap! (:field-names target-env) conj (:name member))
                      (env-add-var target-env (:name member)
                                   (if (seq subst)
                                     (substitute-type-params (:field-type member) subst)
                                     (:field-type member)))))))))]
    (bind-fields class-name {} #{} false)))

(defn- resolve-explicit-generic-args
  "Pin BASE-NAME (a bare variable/class name resolved from an identifier or a
   bare call, e.g. a free function's synthesized call-dispatch class) to a
   concrete instantiation when the reference/call site wrote explicit type
   arguments (`linear_search[Integer]`, `linear_search[Integer](...)`) --
   mirroring check-create-user-class's own explicit-`[...]` handling for
   `create Foo[Integer]`. Once wrapped this way, the existing
   build-generic-type-map (already used for `create`) resolves the generic
   binding for check-function-object-call with no further changes there.

   No-op (returns BASE-NAME unchanged) when EXPLICIT-GENERIC-ARGS is empty --
   the overwhelmingly common case, an ordinary unparameterized reference."
  [env base-name explicit-generic-args]
  (if (and base-name (seq explicit-generic-args))
    (let [class-def (env-lookup-class env base-name)]
      (when-not (seq (:generic-params class-def))
        (throw (ex-info (str base-name " is not generic")
                        {:error (type-error (str "'" base-name "' is not generic; it takes no [...] type arguments"))})))
      (validate-generic-args env base-name explicit-generic-args)
      {:base-type base-name :type-args explicit-generic-args})
    base-name))

(declare check-ambiguous-member!)

(defn check-identifier
  "Check the type of an identifier"
  [env {:keys [name explicit-generic-args] :as expr}]
  (if-let [var-type (when-let [vt (env-lookup-var env name)]
                      (resolve-explicit-generic-args env vt explicit-generic-args))]
    (do
     (when-let [current-class (and (field-var? env name)
                                   (env-lookup-var env "__current_class__"))]
       (check-ambiguous-member! env current-class [:feature name 0]))
     (if (and (env-var-non-nil? env name)
             (detachable-type? var-type))
      (attachable-type var-type)
      var-type))
    (if-let [current-class (env-lookup-var env "__current_class__")]
      (if-let [field-type (do (check-ambiguous-member! env current-class [:feature name 0])
                              (lookup-class-field env current-class name))]
        ;; A field is never narrowed by a nil check (see env-var-non-nil?).
        field-type
        (if-let [constant (lookup-class-constant env current-class name)]
          (:field-type constant)
          (if-let [method-sig (lookup-class-method env current-class name)]
            (or (:return-type method-sig) "Void")
            ;; Inside the static world, an otherwise-unknown name may be a
            ;; readable top-level global (§7).
            (if-let [global-type (env-lookup-global env name)]
              (do (note-impure! (str "reads the top-level variable " name))
                  global-type)
              (let [msg (or (extension-private-feature-message env current-class name)
                            (undefined-variable-message name))]
                (throw (ex-info msg {:error (type-error msg)})))))))
      (throw (ex-info (undefined-variable-message name)
                      {:error (type-error (undefined-variable-message name))})))))

(defn- lambda-awaiting-types?
  "Is ARG a `fn` literal with a parameter or result type left out, to be
   taken from the type its context expects?"
  [arg]
  (and (map? arg)
       (= :anonymous-function (:type arg))
       (or (some (comp nil? :type) (:params arg))
           (nil? (:return-type arg)))))

(defn- unbound-generic-names
  "The generic-parameter names in type T that nothing in ENV binds: not the
   enclosing class's or routine's own (registered as placeholder classes),
   so a parameter of some other routine's signature."
  [env t]
  (when t
    (remove #(env-lookup-class env %) (generic-names-in-type env t))))

(defn- contextual-function-type
  "EXPECTED as a structural Function type a `fn` literal can take its omitted
   types from, or nil: it must name its parameter types, and none of them may
   be a generic parameter still unbound at this call (`U` of a method's own
   signature). One bound in scope (the enclosing class's `G`) is fine."
  [env expected]
  (let [t (when expected (normalize-type (expand-type-aliases env expected)))]
    (when (and (map? t)
               (= "Function" (:base-type t))
               (:param-types t)
               (not-any? (fn [p]
                           (some #(nil? (env-lookup-class env %))
                                 (generic-names-in-type env (:type p))))
                         (:param-types t)))
      t)))

(defn- check-arg-in-context
  "The type of call argument ARG, whose parameter has type EXPECTED (nil when
   unknown). A `fn` literal with omitted types is checked against EXPECTED,
   which supplies them; any other argument is checked on its own."
  [env arg expected]
  (if-let [ft (and (lambda-awaiting-types? arg) (contextual-function-type env expected))]
    (check-expression-with-expected env arg ft)
    (check-expression env arg)))

(def ^:private method-generic-counter (atom 0))

;; Contracts checked at compile time (nex.static-contracts): a constant that
;; can never satisfy a precondition or a refinement is a type error, since
;; the code using it would always fail.

(defn- check-constant-refinement!
  "Reject constant expression VALUE given type TYPE-NAME when TYPE-NAME is a
   refinement VALUE can never satisfy."
  [env type-name value]
  (when-let [{:keys [refinement base-type]} (env-lookup-refinement env type-name)]
    (when (static-contracts/broken-refinement? refinement base-type value)
      (let [msg (static-contracts/refinement-message type-name refinement value)]
        (throw (ex-info msg {:error (type-error msg)}))))))

(declare range-env type-kind range-kind)

(defn- call-arguments
  "{parameter name -> {:range r :node argument :known? k}} for each of
   PARAMS of type Integer, Boolean or String, or an alias of one, with ARGS its
   arguments. R is the
   range ENV's facts give the argument (with PROOF?, its :values too), when
   K, or else every value of the type. nil when no state reaches ENV."
  [env params args proof?]
  (when-let [known (range-env env (mapcat static-contracts/names-read args) proof?)]
    (into {}
          (keep (fn [[{:keys [name type]} arg]]
                  (when-let [kind (range-kind env type)]
                    (let [v (:value (ranges/evaluate known arg))
                          known? (and (map? v) (= kind (:kind v)))]
                      [name {:range (cond known? v
                                          :else (ranges/any-of kind))
                             :node arg
                             :known? known?}]))))
          (map vector params args))))

(defn- argument-ranges
  "{parameter name -> {:range r :node argument}} for each of PARAMS, of type
   Integer or Boolean, whose argument in ARGS has a known range in ENV. nil
   when no state reaches ENV."
  [env params args]
  (some->> (call-arguments env params args false)
           (into {} (keep (fn [[n a]] (when (:known? a) [n (dissoc a :known?)]))))))

(declare known-conditions condition-names value-condition-functions state-condition-type log-position free-function-call?
         call-kinds)

(defn- readable-argument
  "ARG, an argument of a call, as a precondition read at the call may read
   it: a constant, or a name, as an identifier. nil for anything else,
   which was evaluated once, before the precondition, and may not give the
   same value again."
  [arg]
  (cond
    (#{:integer :boolean :char :string :real :nil} (:type arg)) arg
    (ranges/bound-name arg) {:type :identifier :name (ranges/bound-name arg)}
    ;; a literal of constants and names: one made again holds the same
    (#{:array-literal :set-literal} (:type arg))
    (let [es (mapv readable-argument (:elements arg))]
      (when (every? some? es) (assoc arg :elements es)))
    (= :map-literal (:type arg))
    (let [es (mapv (fn [{:keys [key value] :as e}]
                     (let [k (readable-argument key) v (readable-argument value)]
                       (when (and k v) (assoc e :key k :value v))))
                   (:entries arg))]
      (when (every? some? es) (assoc arg :entries es)))
    :else nil))

(defn- in-caller-terms
  "CONDITION, a clause of the precondition of a routine with PARAMS, as a
   call with ARGS reads it: each parameter replaced by its argument, when
   that is a constant or a name. A routine of class CALLEE-CLASS reads its
   own features, on its own object. For a call on RECEIVER, a name, they
   become features of that name (`has_key(k)`, called as `w.add(key)`,
   reads `w.has_key(key)`); for a call on the caller's own object
   (::bare), they stay as they are. Otherwise, as for a constructor, whose
   object does not exist yet, they are left unknown (::opaque), as are the
   parameters whose argument is anything else (evaluated once, before the
   precondition), and anything else."
  ([env callee-class receiver params args condition]
   (in-caller-terms env callee-class receiver params args condition false))
  ([env callee-class receiver params args condition expressions?]
  (let [by-param (zipmap (map :name params) args)
        value-param? (into #{} (keep #(when (range-kind env (:type %)) (:name %))) params)
        opaque {:type ::opaque}
        own? (fn [m] (and callee-class
                          (or (some? (lookup-class-method env callee-class m))
                              (some? (lookup-class-field env callee-class m))
                              (some? (lookup-class-constant env callee-class m)))))
        on-receiver (fn [n m args]
                      (cond
                        (= ::bare receiver) n
                        (string? receiver) {:type :call :target receiver :method m :args args}
                        :else opaque))
        argument (fn [p]
                   (let [arg (get by-param p)]
                     (or (readable-argument arg)
                         ;; With EXPRESSIONS?, any argument of a value
                         ;; parameter. Evaluating it again gives what it
                         ;; gave when it reads only values; when it reads
                         ;; state, nex verify reads it so only where the
                         ;; target and arguments change nothing
                         ;; (nex.verify/goal-calls).
                         (when (and expressions? (value-param? p) (map? arg))
                           arg))))
        ;; the variables of the quantifiers being walked, renamed to names
        ;; no argument can have
        bound (volatile! #{})
        counter (volatile! 0)]
    (letfn [(walk [n]
              (cond
                (not (map? n)) opaque
                (#{:integer :boolean :char :string :real :nil} (:type n)) n
                (and (some? (ranges/bound-name n)) (contains? @bound (ranges/bound-name n)))
                {:type :identifier :name (ranges/bound-name n)}
                (= :quantifier (:type n))
                (let [to (str "#b" (vswap! counter inc))
                      source (walk (:source n))
                      saved @bound]
                  (vswap! bound conj to)
                  (try (assoc n :name to :source source
                              :body (walk (ranges/rename-bound (:body n) (:name n) to)))
                       (finally (vreset! bound saved))))
                (= :interval (:type n)) (assoc n :low (walk (:low n)) :high (walk (:high n)))
                (some? (ranges/bound-name n))
                (let [name (ranges/bound-name n)]
                  (cond
                    (contains? by-param name) (or (argument name) opaque)
                    (own? name) (on-receiver n name [])
                    :else opaque))
                (= :this (:type n))
                (cond
                  (= ::bare receiver) n
                  (string? receiver) {:type :identifier :name receiver}
                  :else opaque)
                (#{:binary} (:type n)) (assoc n :left (walk (:left n)) :right (walk (:right n)))
                (#{:unary} (:type n)) (assoc n :expr (walk (:expr n)))
                (= :when (:type n)) (assoc n :condition (walk (:condition n))
                                           :consequent (walk (:consequent n))
                                           :alternative (walk (:alternative n)))
                (and (= :call (:type n)) (nil? (:target n)))
                (let [args (mapv walk (:args n))]
                  (cond
                    (contains? by-param (:method n)) opaque
                    (own? (:method n)) (on-receiver (assoc n :args args) (:method n) args)
                    ;; a free function, if the same name here is one too
                    (free-function-call? env (:method n) (count args)) (assoc n :args args)
                    :else opaque))
                (= :call (:type n))
                (let [t (:target n)
                      t' (cond
                           (and (string? t) (contains? @bound t)) t
                           (and (string? t) (contains? by-param t))
                           (when-let [a (argument t)] (if (= :identifier (:type a)) (:name a) a))
                           (and (string? t) (own? t))
                           (let [r (on-receiver t t [])] (when-not (= opaque r) r))
                           (string? t) nil
                           :else (let [w (walk t)]
                                   (if (= :identifier (:type w)) (:name w) w)))]
                  (if (or (nil? t') (= opaque t'))
                    opaque
                    (assoc n :target t' :args (mapv walk (:args n)))))
                :else opaque))]
      (walk condition)))))

(defn- with-constants
  "CONDITION, a clause of the precondition of a routine with PARAMS of class
   CALLEE-CLASS (nil for a free function), with each constant of a class it
   reads, `LIMIT` of its own or `Account.LIMIT`, replaced by its value, when
   that is a literal: nex verify can then compare it."
  [env callee-class params condition]
  (let [literal (fn [cn n]
                  (let [v (:value (lookup-class-constant env cn n))]
                    (when (or (#{:integer :boolean :string :char} (:type v))
                              (and (= :unary (:type v)) (= "-" (:operator v))
                                   (= :integer (:type (:expr v)))))
                      v)))
        class-name (fn [t bound]
                     (let [n (cond (string? t) t (= :identifier (:type t)) (:name t))]
                       (when (and n (not (bound n))
                                  ;; a field of the callee's own is no class
                                  (not (and callee-class (lookup-class-field env callee-class n)))
                                  (env-lookup-class env n))
                         n)))]
    (letfn [(walk [n bound]
              (cond
                (sequential? n) (mapv #(walk % bound) n)
                (not (map? n)) n
                (= :quantifier (:type n))
                (assoc n :source (walk (:source n) bound)
                         :body (walk (:body n) (conj bound (:name n))))
                ;; its own parameters and locals may hide a name
                (= :anonymous-function (:type n)) n
                :else
                (or (when-let [b (ranges/bound-name n)]
                      (when (and callee-class (not (bound b))) (literal callee-class b)))
                    (when (and (= :call (:type n)) (empty? (:args n)))
                      (when-let [c (class-name (:target n) bound)]
                        (literal c (:method n))))
                    (into {} (map (fn [[k v]] [k (walk v bound)])) n))))]
      (walk condition (set (map :name params))))))

(declare library-big-integer?)

(defn- record-call-site!
  "For `nex verify` (*call-sites*), record a call in the entry file of
   CALLEE, a :function, :constructor or :method (KIND) of class
   CALLEE-CLASS (nil for a function), whose precondition is ASSERTIONS,
   written against PARAMS, with ARGS: where it is, what the facts here say
   of each argument (call-arguments), and, for known conditions, each
   clause in the caller's terms (in-caller-terms) with what the facts here
   say of the names it reads, and the conditions known here. :reached? is
   false where no state gets."
  [env callee kind callee-class receiver assertions params args]
  (when (and *call-sites* (nil? *checking-source-file*) (seq assertions)
             ;; In a routine, nex.prove follows a feature of the library's
             ;; Big_Integer as what it computes, each precondition an
             ;; obligation of the routine's: all but from_java's, which
             ;; asks what a Java object is.
             (not (and *current-routine*
                       (or (= "math.Big_Integer" callee-class)
                           (library-big-integer? env callee-class))
                       (not (str/ends-with? (str callee) ".from_java")))))
    (let [arguments (call-arguments env params args true)
          assertions (mapv (fn [{:keys [condition] :as clause}]
                             (cond-> clause
                               condition (assoc :condition (with-constants env callee-class params condition)
                                                :written condition)))
                           assertions)]
      (swap! *call-sites* conj
             {:callee callee
              :kind kind
              :assertions assertions
              :params params
              :node *call-node*
              ;; The routine the call is in ([:function name], [:method
              ;; class name]), for nex verify to run it; nil at top level.
              :caller *current-routine*
              :line (:dbg/line *call-node*)
              :column (:dbg/col *call-node*)
              :reached? (some? arguments)
              :arguments (or arguments {})
              ;; {parameter name -> argument} for each parameter, of any
              ;; type, whose argument is a constant or a name
              ;; (readable-argument): for reading the precondition with
              ;; each parameter replaced by its argument, where :arguments
              ;; has only values
              :argument-nodes (into {} (keep (fn [[{:keys [name]} arg]]
                                               (when-let [a (readable-argument arg)] [name a])))
                                    (map vector params args))
              :in-caller-terms (mapv (fn [{:keys [condition]}]
                                       (let [c (in-caller-terms env callee-class receiver params args condition)
                                             ;; for Z3: an argument that reads only values
                                             ;; is read in as it is too
                                             w (in-caller-terms env callee-class receiver params args condition true)]
                                         {:condition c
                                          :with-arguments w
                                          ;; for Z3, what each call and object
                                          ;; in them is (call-kinds)
                                          :kinds (when *effects* (merge (call-kinds env w) (call-kinds env c)))
                                          :ranges (or (range-env env (condition-names c) true) {})
                                          ;; for Z3, the names the known conditions read too
                                          :fact-ranges (or (range-env env (distinct (concat (condition-names c)
                                                                                            (condition-names w)
                                                                                            (mapcat condition-names args)
                                                                                            (mapcat :names (vals (known-conditions env)))))
                                                                      true)
                                                           {})
                                          ;; nil when it is no value condition here
                                          :functions (value-condition-functions env c)
                                          ;; nil when it is no state condition here
                                          :state (when *effects* (state-condition-type env c))}))
                                     assertions)
              :known (known-conditions env)
              ;; Where the call's target and arguments began to be
              ;; evaluated: a precondition that reads state again reads
              ;; what they may have changed.
              :arguments-since *call-start*
              :position (when *effects* (log-position))}))))

(defn- check-constant-arguments!
  "Reject a call of CALLEE (named so in the message), a :function or
   :constructor (KIND), whose ARGS can never satisfy its precondition
   ASSERTIONS, written against PARAMS, either as constants or with the
   ranges the facts here give them, or whose constant ARGS can never satisfy
   the refinement type of one of PARAMS. Only a routine whose precondition
   is exactly its own `require` may be checked this way: a free function or
   a constructor. A method's precondition depends on the object's class at
   run time, since an override may accept more. The precondition is not
   checked under `--skip-contracts` (*skip-contracts?*). The call is also
   recorded for `nex verify` (record-call-site!)."
  [env callee kind assertions params args]
  (record-call-site! env callee kind
                     (when (= kind :constructor) (first (str/split callee #"\.")))
                     nil assertions params args)
  (when-not *skip-contracts?*
    (when-let [broken (static-contracts/broken-precondition assertions params args)]
      (let [msg (static-contracts/precondition-message callee broken)]
        (throw (ex-info msg {:error (type-error msg)}))))
    ;; Then with what is known of the arguments' ranges here.
    (when-let [broken (static-contracts/range-broken-precondition
                       assertions (argument-ranges env params args))]
      (let [msg (static-contracts/range-precondition-message callee broken)]
        (throw (ex-info msg {:error (type-error msg)})))))
  (doseq [[{:keys [type]} arg] (map vector params args)]
    (check-constant-refinement! env type arg)))

(defn- own-routine
  "The routine NAME with ARITY parameters that class CLASS-NAME itself
   declares, or nil."
  [env class-name name arity]
  (when-let [class-def (when (string? class-name) (env-lookup-class env class-name))]
    (some #(when (and (= :method (:type %))
                      (= name (:name %))
                      (= arity (count (or (:params %) []))))
             %)
          (feature-members class-def))))

(defn- method-call-contract
  "{:assertions :params}: a precondition that, when it holds, admits a call
   of routine NAME with ARITY parameters, found in class DECLARING, whatever
   class the object has. That is the routine's own `require`, or, for a
   redefinition with none, which keeps what it inherits, the nearest
   ancestor's, renamed to its parameters. An override can only accept more
   (the preconditions are OR-ed), so either is enough. nil when there is
   none to meet."
  [env declaring name arity]
  (when-let [own (own-routine env declaring name arity)]
    (if (seq (:require own))
      {:assertions (:require own) :params (:params own)}
      (loop [queue (mapv :parent (:parents (env-lookup-class env declaring)))
             seen #{}]
        (when-let [cn (first queue)]
          (let [queue (subvec queue 1)
                inherited (when-not (contains? seen cn) (own-routine env cn name arity))]
            (cond
              (contains? seen cn) (recur queue seen)
              (seq (:require inherited))
              {:assertions (contracts/rename-params (:require inherited) (:params inherited) (:params own))
               :params (:params own)}
              :else (recur (into queue (map :parent (:parents (when (string? cn) (env-lookup-class env cn)))))
                           (conj seen cn)))))))))

(defn- call-receiver
  "What in-caller-terms reads a callee's own features on, for a call on
   TARGET: ::bare for the caller's own object, the name of a variable, or
   nil."
  [env target]
  (cond
    (nil? target) ::bare
    (and (map? target) (= :this (:type target))) ::bare
    (and (map? target) (= :identifier (:type target))) (:name target)
    (and (string? target)
         (or (env-lookup-var env target)
             (when-let [c (env-lookup-var env "__current_class__")]
               (lookup-class-field env c target))
             (env-lookup-global env target))) target
    :else nil))

(defn- record-method-call-site!
  "For `nex verify`, record a call with ARGS, on TARGET (nil for a bare
   call), of the routine METHOD-SIG describes (as lookup-class-method finds
   it). A method call is never rejected for its precondition, since an
   override may accept more, but it can be proved to meet the declared
   class's."
  [env method-sig method target args]
  (when *call-sites*
    (when-let [declaring (:declaring-class method-sig)]
      (when-let [{:keys [assertions params]} (method-call-contract env declaring method (count args))]
        (record-call-site! env (str declaring "." method) :method declaring
                           (call-receiver env target) assertions params args)))))

(defn- check-call-signature
  [env method args method-sig type-map & {:keys [arg-types raw-type-map]}]
  ;; Each argument is checked with its parameter's type as the expected type,
  ;; so a `fn (item) do ... end` argument takes its parameter types from the
  ;; parameter it is passed to (check-arg-in-context). The types it gets are
  ;; recorded and written into the AST before either backend runs (see
  ;; *inferred-lambda-types*), so lowering never has to work them out.
  ;;
  ;; A signature may declare generic parameters of its own (:generic-params,
  ;; as the built-in `map` does with U and `fold` with A). They are renamed
  ;; apart from anything in scope, bound first from the arguments that are
  ;; not `fn` literals awaiting their types (`fold`'s A from `init`), then
  ;; from what those literals return (`map`'s U), and default to Any.
  (let [own-generics (seq (:generic-params method-sig))
        fresh (into {} (map (fn [g] [g (str g "__" (swap! method-generic-counter inc))]))
                    own-generics)
        method-sig (if own-generics
                     (-> method-sig
                         (update :params #(clojure.walk/postwalk-replace fresh %))
                         (update :return-type #(clojure.walk/postwalk-replace fresh %)))
                     method-sig)
        own-names (set (vals fresh))
        bind (fn [acc pairs]
               (reduce (fn [acc [param-type arg-type]]
                         (if (and arg-type param-type (seq own-names))
                           (merge-inferred-generic-bindings
                            env acc
                            (infer-generic-type-map-from-arg
                             env own-names (resolve-generic-type param-type type-map) arg-type))
                           acc))
                       acc pairs))
        params (:params method-sig)
        pre-arg-types (when-not arg-types
                        (mapv #(when-not (lambda-awaiting-types? %) (check-expression env %)) args))
        pre-bindings (bind {} (map vector (map :type params) pre-arg-types))
        arg-types (or arg-types
                      (mapv (fn [arg pre param]
                              (or pre
                                  (check-arg-in-context
                                   env arg (some-> (:type param)
                                                   (resolve-generic-type (merge type-map pre-bindings))))))
                            args
                            pre-arg-types
                            (concat params (repeat nil))))
        type-map (merge type-map
                        (zipmap own-names (repeat "Any"))
                        (bind pre-bindings (map vector (map :type params) arg-types)))]
    (when (not= (count args) (count params))
      (throw (ex-info (str "Method " method " expects " (count params)
                           " arguments, got " (count args))
                      {:error (type-error
                               (str "Method " method " expects " (count params)
                                    " arguments, got " (count args)))})))
    (doseq [[arg-type param arg] (map vector arg-types params args)]
      (let [param-type (resolve-generic-type (:type param) type-map)]
        (when (any-into-concrete-without-convert? env param-type arg-type)
          (throw-any-narrowing-error! (str "parameter '" (:name param) "' of " method) param-type))
        (when-not (types-compatible? env arg-type param-type)
          (throw (ex-info (str "Argument type mismatch for method " method)
                          {:error (type-error
                                   (argument-mismatch-message env (:name param) method
                                                              arg-type param-type arg))})))))
    (record-argument-refinements! env args params arg-types type-map raw-type-map)
    ;; A method with no return-type annotation stores :return-type as nil, not
    ;; the string "Void" — coalesce it here (same convention as other
    ;; return-type call sites) so a Void-returning user method's call
    ;; expression is recognizably Void to check-expression's Void-as-value
    ;; guard, not a bare nil that guard doesn't match.
    (or (resolve-generic-type (:return-type method-sig) type-map) "Void")))

(defn lookup-operator-alias
  "The feature on `class-name` (or an ancestor) bound to `operator` by an `alias`
   clause, as {:name … :sig …}. Only one-argument features can back a binary
   operator. Returns nil when the class aliases nothing to `operator` — callers
   then report the ordinary 'requires numeric operands' error."
  [env class-name operator]
  (letfn [(search [cn visited]
            (when (and cn (string? cn) (not (contains? visited cn)))
              (when-let [class-def (env-lookup-class env cn)]
                (or (some (fn [member]
                            (when (and (= (:type member) :method)
                                       (= (:alias member) operator)
                                       (= 1 (count (or (:params member) []))))
                              {:name (:name member)
                               :declaring-class cn
                               :sig (env-lookup-method env cn (:name member) 1)}))
                          (feature-members class-def))
                    (some (fn [{:keys [parent]}] (search parent (conj visited cn)))
                          (:parents class-def))))))]
    (search class-name #{})))

(defn operator-alias-target
  "Resolve `operator` against the left operand's type, or nil if that type is not
   a user class that aliases it. This is consulted only after the numeric and
   String paths have declined, so it can never shadow built-in arithmetic."
  [env left-type operator]
  (let [class-name (let [t (attachable-type left-type)]
                     (if (map? t) (:base-type t) t))]
    (when (and (string? class-name) (env-lookup-class env class-name))
      (lookup-operator-alias env class-name operator))))

(defn check-aliased-operator
  "Type an operator that a user class has bound to a feature with `alias`. The
   operator is exactly sugar for the call, so the argument is checked against the
   feature's parameter and the operator's type is the feature's return type.
   Returns nil when no alias applies, leaving the caller to raise its own error."
  [env expr operator left-type right]
  (when-let [{:keys [name sig]} (operator-alias-target env left-type operator)]
    (let [type-map (build-generic-type-map env left-type)]
      (check-call-signature env name [right] sig type-map))))

(defn- check-numeric-binary-op
  "Shared checking for a purely numeric operator (`/`, `-`, `*`, `%`, `^`, and
   the non-String case of `+`): both operands must be numeric, in which case
   RESULT-TYPE-FN gives the result type; otherwise fall back to a user-defined
   operator alias, and failing that raise a \"requires numeric operands\" error."
  [env expr operator left-type right-type right result-type-fn]
  (if (and (is-numeric-type? left-type) (is-numeric-type? right-type))
    (result-type-fn left-type right-type)
    (or (check-aliased-operator env expr operator left-type right)
        (throw (ex-info (str "Operator " operator " requires numeric operands")
                        {:error (type-error
                                 (str "Operator " operator " requires numeric operands, got "
                                      (display-type left-type) " and " (display-type right-type)))})))))

(declare check-condition check-binary-op*)

(defn check-binary-op
  "Check the type of a binary operation"
  [env {:keys [operator left right] :as expr}]
  (if (#{"and" "implies"} operator)
    ;; Wherever it appears, the right operand of an `and` or `implies` is
    ;; checked with the left's narrowings in effect (`b /= nil and b.n > 10`,
    ;; `b /= nil implies b.n > 10`): both short-circuit, so the right side
    ;; runs only when the left held.
    (check-condition env expr)
    (check-binary-op* env expr)))

(defn- check-binary-op*
  [env {:keys [operator left right] :as expr}]
  (let [;; Expand aliases (incl. refinement types) so a `Quantity` operand is
        ;; seen as its base `Integer` for arithmetic/comparison.
        left-type (expand-type-aliases env (check-expression env left))
        right-type (expand-type-aliases env (check-expression env right))
        _ (when (and *int-ops* (#{"+" "-" "*" "/" "%" "^"} operator)
                     (= "Integer" left-type right-type))
            (.put ^java.util.IdentityHashMap *int-ops* expr true))
        left-base (let [t (attachable-type left-type)]
                    (if (map? t) (:base-type t) t))
        right-base (let [t (attachable-type right-type)]
                     (if (map? t) (:base-type t) t))]
    (case operator
      "+"
      (cond
        ;; Runtime supports string concatenation if either side is a string.
        (or (= left-base "String") (= right-base "String"))
        "String"

        (and (is-numeric-type? left-type) (is-numeric-type? right-type))
        (numeric-result-type left-type right-type)

        :else
        (or (check-aliased-operator env expr operator left-type right)
            (throw (ex-info (str "Operator " operator " requires numeric or String operands")
                            {:error (type-error
                                     (str "Operator " operator " requires numeric or String operands, got "
                                          (display-type left-type) " and " (display-type right-type)))}))))

      ("/")
      (check-numeric-binary-op env expr operator left-type right-type right division-result-type)

      ("-" "*" "%")
      (check-numeric-binary-op env expr operator left-type right-type right numeric-result-type)

      ("^")
      (check-numeric-binary-op env expr operator left-type right-type right power-result-type)

      ("=" "/=" "==" "!=")
      (if (or (= left-type "Nil")
              (= right-type "Nil")
              (types-compatible? env left-type right-type)
              (types-compatible? env right-type left-type)
              ;; Allow comparisons with generic type parameters
              (is-generic-type-param? env left-type)
              (is-generic-type-param? env right-type))
        "Boolean"
        (throw (ex-info (str "Cannot compare " left-type " with " right-type)
                        {:error (type-error
                                 (str "Cannot compare " left-type " with " right-type))})))

      ("<" "<=" ">" ">=")
      (if (and (or (is-comparable-type? left-type)
                   (types-compatible? env left-type "Comparable"))
               (or (is-comparable-type? right-type)
                   (types-compatible? env right-type "Comparable"))
               (types-equal? env left-type right-type))
        "Boolean"
        (throw (ex-info (str "Cannot compare " left-type " with " right-type)
                        {:error (type-error
                                 (str "Comparison requires compatible types, got "
                                      (display-type left-type) " and " (display-type right-type)))})))

      ("and" "or" "implies")
      (if (and (= left-type "Boolean") (= right-type "Boolean"))
        "Boolean"
        (throw (ex-info (str "Operator " operator " requires Boolean operands")
                        {:error (type-error
                                 (str "Operator " operator " requires Boolean operands, got "
                                      (display-type left-type) " and " (display-type right-type)))})))

      (throw (ex-info (str "Unknown operator: " operator)
                      {:error (type-error (str "Unknown operator: " operator))})))))

(defn check-unary-op
  "Check the type of a unary operation"
  [env {:keys [operator operand expr] :as unary-expr}]
  (let [operand-node (or operand expr)
        operand-type (check-expression env operand-node)]
    (when (and *int-ops* (= "-" operator) (= "Integer" (expand-type-aliases env operand-type)))
      (.put ^java.util.IdentityHashMap *int-ops* unary-expr true))
    (case operator
      "-" (if (is-numeric-type? operand-type)
            (unary-minus-result-type (normalize-type operand-type) operand-type)
            (throw (ex-info "Unary minus requires numeric operand"
                            {:error (type-error
                                     (str "Unary minus requires numeric operand, got "
                                          operand-type))})))

      "not" (if (= operand-type "Boolean")
              "Boolean"
              (throw (ex-info "Not operator requires Boolean operand"
                              {:error (type-error
                                       (str "Not operator requires Boolean operand, got "
                                            operand-type))})))

      (throw (ex-info (str "Unknown unary operator: " operator)
                      {:error (type-error (str "Unknown unary operator: " operator))})))))

(defn resolve-generic-type
  "Substitute generic type parameters using a type-map.
   E.g., with type-map {\"T\" \"Integer\"}, resolves \"T\" to \"Integer\".
   A Function-shaped type's generic-relevant substructure lives under
   :param-types/:return-type rather than :type-params/:type-args (those are
   how Array[T]/Map[K,V]/user generic classes are shaped), so both are
   substituted -- otherwise a declared `Function(v: G): T` is left with its
   raw, unsubstituted generic names even after a caller's G/T bindings are
   known."
  [param-type type-map]
  (letfn [(resolve [param-type]
            (cond
              (nil? type-map) param-type
              (string? param-type) (get type-map param-type param-type)
              (map? param-type) (-> param-type
                                    (update :base-type #(get type-map % %))
                                    (update :type-args #(when % (mapv resolve %)))
                                    (update :type-params #(when % (mapv resolve %)))
                                    (update :param-types #(when % (mapv (fn [p] (update p :type resolve)) %)))
                                    (update :return-type #(when % (resolve %))))
              :else param-type))]
    ;; A parameter bound to an argument inference left open (`first([])`)
    ;; is a type of its own here, so Any (see unknown-type-arg); inside a
    ;; type's arguments it stays open (`Array[T]` -> `Array[unknown]`).
    (let [resolved (resolve param-type)]
      (if (= resolved unknown-type-arg) "Any" resolved))))

(defn build-generic-type-map
  "Build a type-map from a class's generic params and a parameterized target type.
   E.g., class Box[T] with target-type Box[Integer] => {\"T\" \"Integer\"}."
  [env target-type]
  (let [base-name (cond
                    (map? target-type) (:base-type target-type)
                    (string? target-type) target-type
                    :else nil)
        type-args (when (map? target-type)
                    (or (:type-args target-type) (:type-params target-type)))
        class-def (when base-name
                    (env-lookup-class env base-name))]
    (when-let [generic-params (:generic-params class-def)]
      (into {}
            (map (fn [param arg]
                   [(:name param) (if (or (nil? arg) (= arg unknown-type-arg)) "Any" arg)])
                 generic-params
                 (concat type-args (repeat "Any")))))))

(defn build-member-generic-type-map
  "Build the type-map for resolving a member declared in `declaring-class`, as seen
   through the receiver type `target-type`.

   An inherited member's signature is written in *its declaring class's* generic
   parameters, which need not line up with the heir's: `C[X, Y] inherit P[Y, X]`
   renames and reorders them, and `class C inherit P[Draft]` supplies them outright
   while having none of its own. Resolving the receiver's arguments along the
   inherit chain binds the declaring class's parameters to whatever the heir
   actually supplies. Falls back to the receiver's own map when the member is not
   inherited, or when the chain cannot be resolved."
  [env target-type declaring-class]
  (let [base-name (cond
                    (map? target-type) (:base-type target-type)
                    (string? target-type) target-type
                    :else nil)
        type-args (when (map? target-type)
                    (or (:type-args target-type) (:type-params target-type)))]
    (or (when (and declaring-class base-name (not= declaring-class base-name))
          (when-let [inst (ancestor-instantiation env base-name (vec type-args)
                                                  declaring-class #{})]
            (build-generic-type-map env {:base-type declaring-class
                                         :type-args inst})))
        (build-generic-type-map env target-type))))

(defn- member-type-map
  "The type-map to resolve `member`'s declared types against, given receiver type
   `target-type`. Builtin signatures carry no declaring class and keep `fallback`."
  [env target-type fallback member]
  (if-let [declaring-class (:declaring-class member)]
    (build-member-generic-type-map env target-type declaring-class)
    fallback))

(defn- merge-inferred-generic-bindings
  [env left right]
  (reduce-kv
   (fn [acc generic-name inferred-type]
     (if-let [existing (get acc generic-name)]
       (if (or (types-equal? env existing inferred-type)
               (types-compatible? env inferred-type existing)
               (types-compatible? env existing inferred-type))
         acc
         (throw (ex-info (str "Conflicting inferred types for generic parameter " generic-name)
                         {:error (type-error
                                  (str "Conflicting inferred types for generic parameter "
                                       generic-name ": "
                                       (display-type existing)
                                       " and "
                                       (display-type inferred-type)))
                          :generic-name generic-name
                          :existing existing
                          :inferred inferred-type})))
       (assoc acc generic-name inferred-type)))
   left
   right))

(defn- raw-generic-params
  "The generic parameter names of class T when T is written bare (`Leaf`,
   not `Leaf[Integer]`), or nil."
  [env t]
  (when (string? t)
    (seq (map #(type-name-string (:name %))
              (:generic-params (env-lookup-class env t))))))

(defn- raw-generic-hint
  "Explain that CLASS-NAME, a generic class used without type arguments,
   needs them written out, suggesting each from BINDINGS (parameter name ->
   type) where known. VALUE is the offending expression: a bare
   `create Leaf.make` is shown corrected in place."
  [env class-name bindings value]
  (let [written (str class-name "["
                     (str/join ", " (map #(display-type (get bindings % "..."))
                                         (raw-generic-params env class-name)))
                     "]")]
    (if (and (map? value) (= :create (:type value))
             (= class-name (:class-name value)) (empty? (:generic-args value)))
      (str " `" class-name "` is generic; write its type arguments: `create " written
           (when-let [ctor (:constructor value)] (str "." ctor)) "`.")
      (str " `" class-name "` is generic, and this value was created without type"
           " arguments; write them where it is created, as `" written "`."))))

(defn- assignment-raw-generic-hint
  "raw-generic-hint for assigning a bare generic VAL-TYPE (`create Leaf.make`)
   to a parameterized TARGET-TYPE (`Tree[Integer]`) it inherits, or nil."
  [env val-type target-type value]
  (let [target (normalize-type target-type)
        target-args (when (map? target) (or (:type-args target) (:type-params target)))]
    (when-let [params (and (seq target-args) (raw-generic-params env val-type))]
      (when-let [inst (ancestor-instantiation env val-type (vec params) (:base-type target) #{})]
        (raw-generic-hint env val-type
                          (into {} (filter (comp (set params) first)) (map vector inst target-args))
                          value)))))

(defn- with-raw-generic-conflict-hint
  "E, a conflicting-binding error from inferring a call's generic arguments,
   with a raw-generic-hint added when the conflict comes from an argument
   whose generic class was created without type arguments: its own
   parameter name (`A` of a bare `Leaf`) is what clashed with the binding
   the other arguments gave (`Integer`)."
  [env e arg-types args]
  (let [{:keys [generic-name existing inferred error]} (ex-data e)]
    (or (when generic-name
          (some (fn [[t arg]]
                  (let [params (set (raw-generic-params env t))]
                    (some (fn [[leaked other]]
                            (when (contains? params leaked)
                              (ex-info (ex-message e)
                                       (assoc (ex-data e) :error
                                              (type-error (str (:message error) "."
                                                               (raw-generic-hint env t {leaked other} arg)))))))
                          [[inferred existing] [existing inferred]])))
                (map vector arg-types (concat args (repeat nil)))))
        e)))

(defn- generic-names-in-type
  "Every bare generic-parameter-shaped name reachable within a type
   expression -- recursing into type-params/type-args (Array[T]/Map[K,V]/user
   generic classes) and, for a Function type, param-types/return-type -- as
   judged by is-generic-type-param?, not just \"looks like a capitalized
   name\" (that would also match real classes like Comparable)."
  [env t]
  (let [t (normalize-type t)]
    (cond
      (and (string? t) (is-generic-type-param? env t)) #{t}
      (map? t) (reduce set/union #{}
                       (concat (map #(generic-names-in-type env %)
                                    (or (:type-params t) (:type-args t) []))
                               (map #(generic-names-in-type env (:type %)) (:param-types t))
                               (when (:return-type t) [(generic-names-in-type env (:return-type t))])))
      :else #{})))

(defn- infer-generic-type-map-from-arg
  [env generic-names param-type arg-type]
  (let [param-type (normalize-type param-type)
        arg-type (normalize-type arg-type)]
    (cond
      (and (string? param-type) (contains? generic-names param-type))
      {param-type arg-type}

      ;; The argument is a bare class name -- a free function passed by
      ;; reference, or an anonymous lambda's generated wrapper class (see the
      ;; analogous branch in types-compatible? above) -- rather than an
      ;; already-structural Function type. Resolve its callN method to an
      ;; equivalent structural shape before unifying against param-type.
      (and (map? param-type) (= (:base-type param-type) "Function") (:param-types param-type)
           (string? arg-type))
      (if-let [method-sig (lookup-class-method env arg-type
                                               (str "call" (count (:param-types param-type)))
                                               (count (:param-types param-type)))]
        (infer-generic-type-map-from-arg
         env generic-names param-type
         {:base-type "Function"
          :param-types (mapv (fn [p] {:name (:name p) :type (:type p)}) (:params method-sig))
          :return-type (:return-type method-sig)})
        {})

      ;; A Function-typed param/arg carries its generic-relevant substructure
      ;; under :param-types/:return-type, not :type-params/:type-args (those
      ;; are how Array[T]/Map[K,V]/user generic classes are shaped) -- so a
      ;; generic parameter appearing only in a Function value's parameter or
      ;; return position (e.g. `f: Function(v: G): T` matched against an
      ;; argument lambda `fn(v: Integer): String`) must be unified here
      ;; explicitly, or its binding is silently missed.
      (and (map? param-type) (map? arg-type)
           (= (:base-type param-type) (:base-type arg-type))
           (= (:base-type param-type) "Function"))
      (let [param-params (or (:param-types param-type) [])
            arg-params (or (:param-types arg-type) [])]
        (if (= (count param-params) (count arg-params))
          (reduce (fn [acc [pt at]]
                    (merge-inferred-generic-bindings
                     env acc (infer-generic-type-map-from-arg env generic-names pt at)))
                  {}
                  (cond-> (mapv (fn [pp ap] [(:type pp) (:type ap)]) param-params arg-params)
                    (and (:return-type param-type) (:return-type arg-type))
                    (conj [(:return-type param-type) (:return-type arg-type)])))
          {}))

      (and (map? param-type) (map? arg-type)
           (= (:base-type param-type) (:base-type arg-type)))
      (let [param-args (vec (or (:type-params param-type) (:type-args param-type)))
            arg-args (vec (or (:type-params arg-type) (:type-args arg-type)))]
        (if (= (count param-args) (count arg-args))
          (reduce (fn [acc [param-arg arg-arg]]
                    (merge-inferred-generic-bindings
                     env acc (infer-generic-type-map-from-arg env generic-names param-arg arg-arg)))
                  {}
                  (map vector param-args arg-args))
          {}))

      ;; The argument's class inherits the parameter's (`Leaf inherit
      ;; Mid[String, Integer]`, `Mid[P, Q] inherit Base[Q, P]`, against a
      ;; `Base[T, U]` parameter): match against the arguments its inherit
      ;; chain gives that ancestor (here Base[Integer, String]).
      (and (map? param-type)
           (not= "Function" (:base-type param-type))
           (string? (if (map? arg-type) (:base-type arg-type) arg-type)))
      (let [arg-base (if (map? arg-type) (:base-type arg-type) arg-type)
            arg-args (when (map? arg-type) (or (:type-params arg-type) (:type-args arg-type)))
            param-args (vec (or (:type-params param-type) (:type-args param-type)))
            inst (ancestor-instantiation env arg-base (vec arg-args) (:base-type param-type) #{})]
        (if (and inst (= (count param-args) (count inst)))
          (reduce (fn [acc [param-arg inst-arg]]
                    (merge-inferred-generic-bindings
                     env acc (infer-generic-type-map-from-arg env generic-names param-arg inst-arg)))
                  {}
                  (map vector param-args inst))
          {}))

      :else
      {})))

(defn nil-literal?
  "Whether an expression node is a nil literal."
  [expr]
  (or (= expr "nil")
      (and (map? expr) (= :nil (:type expr)))))

(defn identifier-name
  "Extract identifier name from expression if it is a direct identifier."
  [expr]
  (cond
    (string? expr) expr
    (and (map? expr) (= :identifier (:type expr))) (:name expr)
    :else nil))

(defn guarded-non-nil-var
  "Extract variable name from condition of the form `x /= nil` or `nil /= x`."
  [condition]
  (when (and (map? condition)
             (= :binary (:type condition))
             (= "/=" (:operator condition)))
    (let [left (:left condition)
          right (:right condition)
          left-id (identifier-name left)
          right-id (identifier-name right)]
      (cond
        (and left-id (nil-literal? right)) left-id
        (and right-id (nil-literal? left)) right-id
        :else nil))))

(defn guarded-non-nil-vars
  "Every variable CONDITION proves non-nil when true: `x` in `x /= nil`, and
   in each conjunct of an `and` chain of them (`x /= nil and y /= nil`)."
  [condition]
  (if (and (map? condition) (= :binary (:type condition)) (= "and" (:operator condition)))
    (concat (guarded-non-nil-vars (:left condition))
            (guarded-non-nil-vars (:right condition)))
    (when-let [var-name (guarded-non-nil-var condition)]
      [var-name])))

(defn guarded-else-non-nil-var
  "Extract variable name from condition of the form `x = nil` or `nil = x`,
   where the variable is proven non-nil in the else branch."
  [condition]
  (when (and (map? condition)
             (= :binary (:type condition))
             (= "=" (:operator condition)))
    (let [left (:left condition)
          right (:right condition)
          left-id (identifier-name left)
          right-id (identifier-name right)]
      (cond
        (and left-id (nil-literal? right)) left-id
        (and right-id (nil-literal? left)) right-id
        :else nil))))

(declare detachable-version)

(defn- nested-convert-nodes
  "The `convert` expressions inside CONDITION that are not its guards (see
   convert-guard-bindings): `convert a to d: Dog` passed as an argument, say.
   Each still binds its variable, as a ?S, for the rest of the scope."
  [condition]
  (let [guards (set (map :name (convert-guard-bindings condition)))]
    (->> (aw/maps condition #(and (or (map? %) (sequential? %))
                                  (not= :anonymous-function (:type %))))
         (filter #(and (= :convert (:type %))
                       (not (contains? guards (:var-name %))))))))

;; ---------------------------------------------------------------------------
;; Facts: the range of values an Integer or Boolean local may have at a point
;; of the program (nex.ranges, docs/proposals/static-contracts.md). They come
;; from the condition of an `if`, `elseif` or `when`, the left side of an
;; `and` or `implies`, and a routine's `require`. A fact stops holding when
;; its variable is assigned, and is never used for a field, for a local a
;; closure assigns, or inside a closure or `spawn` body: the rules are those
;; of the nil checks above, and each is applied where theirs is.

(defn- type-kind
  "The kind of range a value of type T has: :int for an Integer, :bool for a
   Boolean, :str for a String, through any alias or refinement, else nil."
  [env t]
  (when (or (string? t) (map? t))
    (case (expand-type-aliases env t)
      "Integer" :int
      "Boolean" :bool
      "String" :str
      nil)))

(defn- range-kind
  "The kind of range the type checker keeps facts of for a value of type
   T: type-kind's, or :real for a Real."
  [env t]
  (or (type-kind env t)
      (when (or (string? t) (map? t))
        (when (= "Real" (expand-type-aliases env t)) :real))))

(declare prove-kind)

(defn opt-kind
  "The kind of a value that may be nil, of a type `?T` whose values are of
   kind K: [:opt k] when K is an Integer's, a Boolean's, a String's, a
   Char's or a type parameter's; [:ref C :nil] when K is an object's of
   class C; K itself when it may be nil already; else nil, not followed."
  [k]
  (cond
    (or (#{:int :bool :str :char} k)
        (and (vector? k) (= :tparam (first k))))
    [:opt k]
    (and (vector? k) (= :ref (first k))) [:ref (second k) :nil]
    (and (vector? k) (= :opt (first k))) k
    :else nil))

(defn- substitute-kind
  "The kind K with each type parameter of BINDINGS ({name kind}) replaced by
   its kind; nil when K is nil, or when it becomes one not followed, `?T`
   with T an array's."
  [bindings k]
  (when (some? k)
    (let [unfollowed (Object.)
          r (clojure.walk/postwalk
             #(cond
                (and (vector? %) (= :tparam (first %))) (get bindings (second %) %)
                ;; `?T`, of what T now is
                (and (vector? %) (= :opt (first %))) (or (opt-kind (second %)) unfollowed)
                :else %)
             k)]
      (when-not (some #(identical? unfollowed %) (tree-seq vector? seq r)) r))))

(defn- kind-display
  "The kind K as a Nex type, for the name of an instance: `Integer`,
   `Array[String]`, `Box[Integer]`, `?Account`, a type parameter's name."
  [k]
  (cond
    (keyword? k) ({:int "Integer" :bool "Boolean" :str "String" :char "Char"} k (name k))
    (= :array (first k)) (str "Array[" (kind-display (second k)) "]")
    (= :ref (first k)) (str (when (= 3 (count k)) "?") (second k))
    (= :tparam (first k)) (second k)
    (= :opt (first k)) (str "?" (kind-display (second k)))
    (= :map (first k)) (str "Map[" (kind-display (second k)) ", " (kind-display (nth k 2)) "]")
    (= :set (first k)) (str "Set[" (kind-display (second k)) "]")
    :else (pr-str k)))

(defn- instance-kind
  "The kind of an object of BASE, a generic class of the program, with the
   type arguments ARGS (types): [:ref name], `Box[Integer]` its name, noted
   in *instances*; nil when an argument is of a kind not followed, or its
   number is not the class's."
  [env base args]
  (when *instances*
    (let [cd (env-lookup-class env base)
          params (mapv :name (:generic-params cd))
          ks (mapv #(prove-kind env %) args)]
      (when (and (seq params) (= (count params) (count ks)) (every? some? ks))
        (if (= ks (mapv (fn [p] [:tparam p]) params))
          ;; `Box[T]` in Box's own code, or of a generic routine's type
          ;; parameters of the same names: the class itself, whose fields of
          ;; a type parameter's are followed only in its own routines
          [:ref base]
        (let [n (str base "[" (str/join ", " (map kind-display ks)) "]")]
          (swap! *instances* assoc n {:base base :bindings (zipmap params ks)})
          [:ref n]))))))

(defn library-big-integer?
  "Whether T, an expanded type, is the class math/Big_Integer that ships
   with Nex (lib/math/big_integer.nex), interned by that path: not a class
   of that name of the program's own, nor one interned by its bare name,
   whose features may compute anything."
  [env t]
  (and (= "Big_Integer" (if (map? t)
                          (when (and (empty? (:type-args t)) (not (:detachable t))) (:base-type t))
                          t))
       (= "math.Big_Integer"
          (try (:qualified-name (env-lookup-class env "Big_Integer"))
               (catch clojure.lang.ExceptionInfo _ nil)))))

(defn- prove-kind
  "The kind of value nex.prove follows a value of type T as: type-kind's,
   :char for a Char, [:array k] for an Array (not detachable) of a type of
   kind k but an array, or [:ref C] for an object of the program's class
   C, [:ref C :nil] when the type is detachable, `?C`. A Map (not
   detachable) whose keys are Integers, Booleans, Strings or Chars is
   [:map k v], with v the kind of its values when they are of one of those,
   an array of them, or an attached object; a Set of them, [:set k]. The
   library's Big_Integer is :big, but not as an array's element."
  [env t]
  (or (type-kind env t)
      (when (or (string? t) (map? t))
        (let [e (expand-type-aliases env t)
              names (:names (some-> *prove-classes* deref))]
          (cond
            (= "Char" e) :char
            (= "Real" e) :real
            ;; the library's math/Big_Integer: a Z3 integer, its features
            ;; translated as what they compute (nex.prove, Big_Integer)
            (library-big-integer? env e) :big
            ;; a function, [:fn arity result-kind], the kind nil when it
            ;; returns nothing or what is not followed
            (and (map? e) (= "Function" (:base-type e)) (not (:detachable e))
                 (contains? e :param-types))
            (let [r (:return-type e)]
              [:fn (count (:param-types e)) (if (or (nil? r) (= "Void" r)) :void (prove-kind env r))])
            ;; a type parameter of the routine's class or function
            (and (string? e) (contains? *type-params* e)) [:tparam e]
            ;; `?Integer`, `?String`, `?T`: nil, or a value of that kind
            (and (map? e) (:detachable e) (empty? (:type-args e)) (empty? (:type-params e))
                 (not (contains? e :param-types))
                 (or (#{"Integer" "Boolean" "String" "Char"} (:base-type e))
                     (contains? *type-params* (:base-type e))))
            (opt-kind (prove-kind env (:base-type e)))
            (and (string? e) (contains? names e)) [:ref e]
            (and (map? e) (contains? names (:base-type e)) (empty? (:type-args e)))
            (if (:detachable e) [:ref (:base-type e) :nil] [:ref (:base-type e)])
            ;; an instance of a generic class, `Box[Integer]`
            (and (map? e) (contains? names (:base-type e)) (seq (:type-args e)))
            (when-let [[_ n] (instance-kind env (:base-type e) (:type-args e))]
              (if (:detachable e) [:ref n :nil] [:ref n]))
            ;; an array literal's type has :type-params
            (and (map? e) (= "Array" (:base-type e)) (not (:detachable e))
                 (= 1 (count (or (:type-args e) (:type-params e)))))
            (let [k (prove-kind env (first (or (:type-args e) (:type-params e))))]
              (when (or (and (keyword? k) (not= :big k)) (and (vector? k) (= :tparam (first k)))) [:array k]))
            (and (map? e) (#{"Map" "Set"} (:base-type e)) (not (:detachable e)))
            (let [args (or (:type-args e) (:type-params e))
                  scalar? #{:int :bool :str :char}
                  ks (mapv #(prove-kind env %) args)]
              (case (:base-type e)
                "Set" (when (and (= 1 (count ks)) (scalar? (first ks))) [:set (first ks)])
                "Map" (let [[k v] ks]
                        (when (and (= 2 (count ks)) (scalar? k)
                                   (or (scalar? v) (= :real v)
                                       (and (vector? v) (= :array (first v)))
                                       (and (vector? v) (= :ref (first v)) (= 2 (count v)))))
                          [:map k v])))))))))

(defn- fact-kind
  "The kind of range NAME can have facts of, as ENV sees it: :int for an
   Integer local or parameter, :bool for a Boolean one, :str for a String
   one, :real for a Real one, else nil."
  [env name]
  (when (and (string? name)
             (not (field-var? env name))
             (not (closure-assigned? env name)))
    (range-kind env (env-lookup-var env name))))

(defn- refinement-range
  "The values of refinement type TYPE-NAME (`Quantity`), of kind KIND: those
   of its base type its predicate allows, as far as nex.ranges can tell.
   nil when TYPE-NAME is no refinement."
  [env type-name kind]
  (when-let [{:keys [refinement base-type]} (env-lookup-refinement env type-name)]
    (let [base (or (refinement-range env base-type kind)
                   (ranges/any-of kind))
          binder (:binder refinement)]
      (or (some-> (ranges/assume {binder base} (:predicate refinement) true) (get binder))
          base))))

(defn- type-range
  "The values NAME, of kind KIND, may have when nothing more is known of it:
   every value of its type, or, for a refinement type, those it allows. A
   value is checked against its refinement wherever it enters a variable
   (a `let`, an assignment, a parameter, a `convert`), but `result` starts
   as its type's default, which is not."
  [env name kind]
  (or (when-not (= "result" name)
        (refinement-range env (env-lookup-var env name) kind))
      (ranges/any-of kind)))

(defn- env-fact
  "The range ENV knows NAME to be in, or nil when it knows nothing. A fact
   counts up to the scope that binds NAME, as a nil-check mark does, and not
   from outside a closure or spawn body. LAYER is :facts, or :values for the
   value a `let` or an assignment gave it."
  ([env name] (env-fact env name :facts))
  ([env name layer]
   (loop [e env]
     (when e
       (let [facts (some-> (layer e) deref)]
         (cond
           (contains? facts name) (get facts name)
           (contains? @(:vars e) name) nil
           (some? (some-> (:narrowing-barrier e) deref)) nil
           :else (recur (:parent e))))))))

(defn- env-unreachable?
  "Whether ENV is in a branch no state can enter (learn-facts!)."
  [env]
  (loop [e env]
    (cond
      (nil? e) false
      (some-> (:unreachable e) deref) true
      (some? (some-> (:narrowing-barrier e) deref)) false
      :else (recur (:parent e)))))

(defn- env-kill-facts!
  "Forget every fact about VAR-NAME, in ENV and every enclosing scope up to
   the one binding it, as env-kill-non-nil! does for a nil check."
  [env var-name]
  (loop [e env]
    (when e
      (some-> (:facts e) (swap! dissoc var-name))
      (some-> (:values e) (swap! dissoc var-name))
      (some-> (:conditions e) (swap! #(into {} (remove (fn [[_ c]] (contains? (:names c) var-name))) %)))
      (when-not (contains? @(:vars e) var-name)
        (recur (:parent e))))))

(defn- range-env
  "The ranges of NAMES in ENV, for nex.ranges: each one that can have facts,
   with its fact or else every value of its type. A name that cannot is
   left out, and so is unknown. nil when no state reaches ENV. With PROOF?,
   for `nex verify`, also what the value a `let` or an assignment gave it
   says (:values)."
  ([env names] (range-env env names false))
  ([env names proof?]
   (when-not (env-unreachable? env)
     (reduce (fn [acc n]
               (if-let [kind (fact-kind env n)]
                 (let [r (or (env-fact env n) (type-range env n kind))
                       r (if-let [v (and proof? (env-fact env n :values))]
                           (when (= (:kind v) (:kind r)) (ranges/meet r v))
                           r)]
                   ;; Facts that contradict each other: no state gets here.
                   (if r (assoc acc n r) (reduced nil)))
                 acc))
             {}
             names))))

(defn- learn-value!
  "For `nex verify` (*call-sites*), record in ENV the range of VALUE, given
   to NAME by a `let` or an assignment, worked out in KNOWN (range-env)."
  [env name value known]
  (when (and *call-sites* known (fact-kind env name))
    (let [v (:value (ranges/evaluate known value))]
      (when (and (map? v) (= (fact-kind env name) (:kind v)))
        (swap! (:values env) assoc name v)))))

(declare ^:dynamic *extension-calls*)

;; Known conditions, for `nex verify` (docs/proposals/static-contracts.md,
;; Known conditions). Step 4.1 keeps value conditions only: those that read
;; nothing but values that never change, so that they stop holding only
;; where a variable they read is assigned, as a fact does.

(def ^:private value-types
  #{"String" "Integer" "Integer64" "Byte" "Integer16" "Integer32" "Real" "Char" "Boolean"})

(defn- value-name?
  "Whether NAME, as ENV sees it, is a local or parameter holding a value of
   a type whose values never change: a number, a character, a Boolean or a
   string. Not a field, nor a variable a closure assigns."
  [env name]
  (and (string? name)
       (not (field-var? env name))
       (not (closure-assigned? env name))
       (let [t (env-lookup-var env name)]
         (and (or (string? t) (map? t))
              (contains? value-types (expand-type-aliases env t))))))

(defn- free-function-call?
  "Whether a bare call of NAME with ARITY arguments, here, calls the free
   function NAME: not a method of the current class, nor a variable holding
   another function value (check-call resolves it the same way)."
  [env name arity]
  (let [current-class (env-lookup-var env "__current_class__")]
    (and (not (and current-class (lookup-class-method env current-class name arity current-class)))
         (let [t (or (env-lookup-var env name) (env-lookup-global env name))
               base (if (map? t) (:base-type t) t)
               class-def (when (string? base) (env-lookup-class env base))]
           (boolean
            (some #(and (= :method (:type %))
                        (= (str "call" arity) (:name %))
                        (= name (:function-name %)))
                  (when class-def (feature-members class-def))))))))

(defn- condition-names
  "Every name condition NODE reads: bare names, and the targets of calls."
  [node]
  (set (concat (static-contracts/names-read node)
               (letfn [(targets [n]
                         (cond
                           (map? n) (concat (when (string? (:target n)) [(:target n)])
                                            (mapcat targets (vals n)))
                           (sequential? n) (mapcat targets n)
                           :else nil))]
                 (targets node)))))

(defn- value-condition-functions
  "The free functions condition NODE calls, when it is a value condition:
   it reads only constants and value-name?s, through operators, free
   functions, and methods of what those give. nil when it is not. Whether
   the free functions are pure is settled later (nex.verify)."
  [env node]
  (let [;; the variables of the quantifiers being walked: each a Char or an
        ;; Integer, one of what a String or an interval gives
        bound (volatile! #{})
        value? (fn [n] (or (contains? @bound n) (value-name? env n)))]
  (letfn [(not-value [] (throw (ex-info "not a value condition" {::not-value true})))
          (walk [n]
            (cond
              (string? n) (if (value? n) #{} (not-value))
              (not (map? n)) (not-value)
              (#{:integer :boolean :char :string :real} (:type n)) #{}
              (some? (ranges/bound-name n)) (if (value? (ranges/bound-name n)) #{} (not-value))
              (= :interval (:type n)) (into (walk (:low n)) (walk (:high n)))
              ;; over a String or an interval, both values; not over an array
              (= :quantifier (:type n))
              (let [src (:source n)]
                (when-not (or (= :interval (:type src))
                              (and (some? (ranges/bound-name src))
                                   (= "String" (expand-type-aliases env (env-lookup-var env (ranges/bound-name src))))))
                  (not-value))
                (let [fs (walk src)
                      saved @bound]
                  (vswap! bound conj (:name n))
                  (try (into fs (walk (:body n)))
                       (finally (vreset! bound saved)))))
              (= :binary (:type n)) (into (walk (:left n)) (walk (:right n)))
              (= :unary (:type n)) (walk (:expr n))
              (= :when (:type n)) (reduce into #{} (map walk [(:condition n) (:consequent n) (:alternative n)]))
              (and (= :call (:type n)) (nil? (:target n)))
              (let [m (:method n)]
                (if (free-function-call? env m (count (:args n)))
                  (reduce into #{m} (map walk (:args n)))
                  (not-value)))
              ;; A method of a value, or of what a value gave: a built-in one,
              ;; not an extension feature (docs/proposals/open-features.md).
              (= :call (:type n))
              (if (and *extension-calls* (.containsKey ^java.util.IdentityHashMap *extension-calls* n))
                (not-value)
                (reduce into (walk (:target n)) (map walk (:args n))))
              :else (not-value)))]
    (try (walk node)
         (catch clojure.lang.ExceptionInfo e
           (if (::not-value (ex-data e)) nil (throw e)))))))

(declare builtin-method-signature builtin-command? dispatch-effect collection-types explicit-class-constructor-name+arity?)

(def ^:private numeric-types
  #{"Integer" "Integer64" "Byte" "Integer16" "Integer32" "Real"})

(defn- base-of [t] (if (map? t) (:base-type t) t))

(defn- feature-type
  "The type of feature M, given ARGC arguments, of a value of type T, with
   what reading it may do: {:type :effect}. nil if nex verify does not follow
   it in a state condition: a command, or a feature of a type it does not
   know."
  [env t m argc]
  (let [b (base-of t)
        tm (build-generic-type-map env t)
        sig-of #(or (builtin-method-signature b m argc tm) (lookup-class-method env b m argc))]
    (cond
      (contains? value-types b)
      (when-let [sig (sig-of)]
        {:type (resolve-generic-type (:return-type sig) tm) :effect {}})

      (contains? collection-types b)
      (when-let [sig (sig-of)]
        (when-not (builtin-command? env b m argc)
          {:type (resolve-generic-type (:return-type sig) (member-type-map env t tm sig)) :effect {}}))

      (and (string? b) (not (builtin-type? b)) (env-lookup-class env b))
      (cond
        (zero? argc)
        (or (when-let [ft (lookup-class-field env b m)]
              {:type (resolve-generic-type ft tm) :effect {}})
            (when-let [c (lookup-class-constant env b m)]
              {:type (:field-type c) :effect {}})
            (when-let [sig (lookup-class-method env b m 0)]
              {:type (resolve-generic-type (:return-type sig) (member-type-map env t tm sig))
               :effect (dispatch-effect env b m)}))
        :else
        (when-let [sig (lookup-class-method env b m argc)]
          {:type (resolve-generic-type (:return-type sig) (member-type-map env t tm sig))
           :effect (dispatch-effect env b m)}))

      :else nil)))

(defn- function-return-type
  "The result type of free function NAME called with ARGC arguments."
  [env name argc]
  (let [t (or (env-lookup-var env name) (env-lookup-global env name))]
    (:return-type (lookup-class-method env (base-of t) (str "call" argc) argc))))

(defn- state-condition-type
  "The type of NODE, a condition nex verify may keep as a state condition,
   with what evaluating it may do: {:type :effect}. nil when it reads
   something nex verify does not follow: a command, an operator on objects,
   a value of a type it does not know."
  [env node]
  (let [current-class (env-lookup-var env "__current_class__")
        merge-effects (fn [& es] (apply merge-with into {} es))
        plain #(base-of (attachable-type (expand-type-aliases env %)))
        ;; the type of each variable of the quantifiers being walked
        bound (volatile! {})]
    (letfn [(fail [] (throw (ex-info "not followed" {::unfollowed true})))
            (name-type [n]
              (or (when-let [t (get @bound n)] {:type t :effect {}})
                  (when-let [t (env-lookup-var env n)] {:type t :effect {}})
                  (when current-class
                    (or (when-let [t (lookup-class-field env current-class n)] {:type t :effect {}})
                        (when-let [c (lookup-class-constant env current-class n)] {:type (:field-type c) :effect {}})
                        (when-let [sig (lookup-class-method env current-class n 0 current-class)]
                          {:type (:return-type sig) :effect (dispatch-effect env current-class n)})))
                  (when-let [t (env-lookup-global env n)] {:type t :effect {}})
                  (fail)))
            (literal [t] {:type t :effect {}})
            (typ [n]
              (cond
                (string? n) (name-type n)
                (not (map? n)) (fail)
                (some? (ranges/bound-name n)) (name-type (ranges/bound-name n))
                :else
                (case (:type n)
                  :integer (literal "Integer")
                  :real (literal "Real")
                  :string (literal "String")
                  :char (literal "Char")
                  :boolean (literal "Boolean")
                  :nil (literal "Nil")
                  :this (if current-class (literal current-class) (fail))
                  :unary (let [o (typ (:expr n))
                               b (plain (:type o))]
                           (case (:operator n)
                             "not" (if (= "Boolean" b) {:type "Boolean" :effect (:effect o)} (fail))
                             "-" (if (numeric-types b) o (fail))
                             (fail)))
                  :binary (let [l (typ (:left n))
                                r (typ (:right n))
                                lb (plain (:type l))
                                rb (plain (:type r))
                                e (merge-effects (:effect l) (:effect r))
                                op (:operator n)]
                            (cond
                              (#{"and" "or" "implies"} op)
                              (if (= "Boolean" lb rb) {:type "Boolean" :effect e} (fail))
                              (#{"=" "/="} op)
                              (if (or (= "Nil" lb) (= "Nil" rb)
                                      (and (value-types lb) (value-types rb)))
                                {:type "Boolean" :effect e}
                                (fail))
                              (#{"<" "<=" ">" ">="} op)
                              (if (and (value-types lb) (value-types rb)) {:type "Boolean" :effect e} (fail))
                              (#{"+" "-" "*" "/" "%"} op)
                              (cond
                                (and (numeric-types lb) (= lb rb)) {:type lb :effect e}
                                (and (= "+" op) (or (= "String" lb) (= "String" rb))
                                     (value-types lb) (value-types rb))
                                {:type "String" :effect e}
                                :else (fail))
                              :else (fail)))
                  :when (let [c (typ (:condition n))
                              a (typ (:consequent n))
                              b (typ (:alternative n))]
                          {:type (:type a) :effect (merge-effects (:effect c) (:effect a) (:effect b))})
                  :interval (let [lo (typ (:low n))
                                  hi (typ (:high n))]
                              (if (= "Integer" (plain (:type lo)) (plain (:type hi)))
                                {:type "Interval" :effect (merge-effects (:effect lo) (:effect hi))}
                                (fail)))
                  :quantifier (let [src (typ (:source n))
                                    item (try (cursor-item-type env (:type src))
                                              (catch clojure.lang.ExceptionInfo _ nil))
                                    _ (when (or (nil? item) (= "Any" item)) (fail))
                                    saved @bound
                                    _ (vswap! bound assoc (:name n) item)
                                    b (try (typ (:body n)) (finally (vreset! bound saved)))]
                                (if (= "Boolean" (plain (:type b)))
                                  {:type "Boolean" :effect (merge-effects (:effect src) (:effect b))}
                                  (fail)))
                  :call (let [args (mapv typ (:args n))
                              argc (count args)
                              arg-effects (apply merge-effects (map :effect args))
                              m (:method n)
                              t (:target n)]
                          (cond
                            (nil? t)
                            (cond
                              (and current-class (lookup-class-method env current-class m argc current-class))
                              {:type (:return-type (lookup-class-method env current-class m argc current-class))
                               :effect (merge-effects arg-effects (dispatch-effect env current-class m))}
                              (free-function-call? env m argc)
                              {:type (function-return-type env m argc)
                               :effect (merge-effects arg-effects {:calls #{[:function m]}})}
                              :else (fail))
                            :else
                            (let [tt (typ t)
                                  ft (or (feature-type env (attachable-type (expand-type-aliases env (:type tt))) m argc)
                                         (fail))]
                              {:type (:type ft) :effect (merge-effects arg-effects (:effect tt) (:effect ft))})))
                  (fail))))]
      (try (typ node)
           (catch clojure.lang.ExceptionInfo e
             (if (::unfollowed (ex-data e)) nil (throw e)))))))

(declare function-type?)

(def ^:private never-raising-builtins
  "Features of the built-in collections that call-kinds reads as values
   nex verify does not know: none of them raises."
  #{"length" "size" "is_empty" "contains" "contains_key"})

(def ^:private literal-bases
  {:array-literal "Array" :set-literal "Set" :map-literal "Map"})

(defn- unknown-kind
  "The kind of a value of type T that nex verify may take as one it does
   not know (call-kinds): :int, :bool or :str for an Integer, a Boolean or
   a String, :obj for an object of a class of the program or of a built-in
   collection; nil for anything else, and for a value that may be nil."
  [env t]
  (when (and (or (string? t) (map? t))
             (not (detachable-type? (normalize-type t)))
             (not (function-type? t)))
    (or (type-kind env t)
        (let [b (base-of (expand-type-aliases env t))]
          (when (and (string? b)
                     (not (function-type? b))
                     (or (contains? collection-types b)
                         (and (not (builtin-type? b))
                              (not (contains? value-types b))
                              (some? (try (env-lookup-class env b) (catch Exception _ nil))))))
            :obj)))))

(defn- free-function-member
  "The member that holds free function NAME with ARITY parameters, with
   its :params and :require, or nil."
  [env name arity]
  (let [t (or (env-lookup-var env name) (env-lookup-global env name))
        base (if (map? t) (:base-type t) t)
        class-def (when (string? base) (env-lookup-class env base))]
    (some #(when (and (= :method (:type %))
                      (= (str "call" arity) (:name %))
                      (= name (:function-name %)))
             %)
          (when class-def (feature-members class-def)))))

(defn- call-kinds
  "{condition-key info} for each call and each name in condition NODE, read
   here, that a query of nex verify may take as a value it does not know
   (docs/proposals/calls-in-conditions.md, step 2). INFO is {:kind k :how
   h}: K the kind of its value (unknown-kind); H :name, for a variable, a
   field or a constant read by its name (and `this`), :field, for a field
   or a constant of an object, :builtin, for a feature of a built-in
   collection that raises nothing, :get, for an Array's `get`, :literal,
   for an array, set or map literal, :routine, for a routine of a class,
   or :function, for a free function. A built-in has :base, its type, and
   :method, an Array's `length` and a Map's or Set's `size` both
   `length`; a literal, :base. An Array name has :array-of, the kind of
   its elements, when they are values. A call also has :fn, the function it
   applies, named by the class it is a feature of, its name, its number
   of arguments and K; :this?, when it is a routine of the current object
   called bare; and, for a routine or a function, :effect, what calling it
   may do, :name, for a function, and :requires, its precondition read at
   the call (in-caller-terms), as [{:condition c}]. The calls and names
   of those are in the map too, but their own preconditions are not read
   (DEPTH 1 and on): they have :has-require? instead. A part this cannot
   type is left out."
  ([env node] (call-kinds env node 0))
  ([env node depth]
   (let [current-class (env-lookup-var env "__current_class__")
         acc (volatile! {})
         kind-of #(unknown-kind env %)
         fn-name (fn [cls m argc k] (str cls "." m "/" argc ":" (name k)))
         ;; A routine's precondition and its own postcondition, read at
         ;; the call: in the postcondition, `result` is the call NODE.
         with-contract
         (fn [info assertions params receiver args declaring node ensures ensure-params return-type]
           (if (pos? depth)
             (assoc info :has-require? (boolean (seq assertions)))
             (let [read (fn [ps as c] (in-caller-terms env declaring receiver ps as c true))
                   rs (mapv (fn [{:keys [condition]}] {:condition (read params args condition)})
                            assertions)
                   es (when (and node (seq ensures))
                        (mapv (fn [{:keys [condition]}]
                                {:condition (read (conj (vec ensure-params) {:name "result" :type return-type})
                                                  (conj (vec args) node)
                                                  condition)})
                              ensures))]
               (doseq [{:keys [condition]} (concat rs es)]
                 (let [inner (call-kinds env condition (inc depth))]
                   (vswap! acc #(merge inner %))))
               (cond-> (assoc info :requires rs)
                 (seq es) (assoc :ensures es)))))
         ;; a routine's own postcondition: [clauses params]
         own-ensure
         (fn [declaring m argc]
           (when-let [r (own-routine env declaring m argc)]
             [(:ensure r) (:params r)]))
         ;; a routine of the current object, called bare
         this-routine
         (fn [m args node]
           (when-let [sig (and current-class (lookup-class-method env current-class m (count args) current-class))]
             (when-let [k (kind-of (:return-type sig))]
               (let [declaring (:declaring-class sig)
                     {:keys [assertions params]} (method-call-contract env declaring m (count args))
                     [ensures ensure-params] (own-ensure declaring m (count args))]
                 (with-contract {:kind k :how :routine :this? true
                                 :fn (fn-name current-class m (count args) k)
                                 :effect (dispatch-effect env current-class m)}
                   assertions params ::bare args declaring node ensures ensure-params (:return-type sig))))))
         name-info
         (fn [n]
           (if-let [t (or (env-lookup-var env n)
                          (when current-class
                            (or (lookup-class-field env current-class n)
                                (:field-type (lookup-class-constant env current-class n)))))]
             (when-let [k (kind-of t)]
               (let [elements (when (and (= :obj k) (= "Array" (base-of (expand-type-aliases env t))))
                                (let [e (try (cursor-item-type env t) (catch Exception _ nil))]
                                  (#{:int :bool :str} (some->> e (kind-of)))))]
                 (cond-> {:kind k :how :name}
                   ;; for a run of a function: the array's length and
                   ;; elements Z3 finds
                   elements (assoc :array-of elements))))
             (or (this-routine n [] {:type :identifier :name n})
                 (when-let [t (env-lookup-global env n)]
                   (when-let [k (kind-of t)] {:kind k :how :name})))))
         call-info
         (fn [{:keys [target method args] :as node}]
           (let [argc (count args)
                 tnode (if (string? target) {:type :identifier :name target} target)
                 literal (get literal-bases (:type tnode))
                 tt (when-not literal
                      (some->> (state-condition-type env tnode) :type
                               (expand-type-aliases env) attachable-type))
                 b (or literal (base-of tt))
                 ft (cond
                      literal (case [method argc]
                                ["length" 0] (when (= "Array" literal) {:type "Integer"})
                                ["size" 0] (when (not= "Array" literal) {:type "Integer"})
                                ["is_empty" 0] {:type "Boolean"}
                                ["get" 1] (when (= "Array" literal)
                                            (some->> (first (:elements tnode)) (state-condition-type env)))
                                nil)
                      (string? b) (feature-type env tt method argc))
                 k (some-> ft :type kind-of)]
             (when (and k (string? b) (not (contains? value-types b)))
               (cond
                 (contains? collection-types b)
                 (cond
                   ;; an Array's `length`, a Map's or a Set's `size`: one
                   ;; length, whichever feature reads it
                   (and (#{"length" "size"} method) (zero? argc))
                   {:kind k :how :builtin :base b :method "length" :fn (fn-name b "length" 0 k)}
                   (contains? never-raising-builtins method)
                   {:kind k :how :builtin :base b :method method :fn (fn-name b method argc k)}
                   ;; raises unless the position is within the array
                   (and (= "Array" b) (= ["get" 1] [method argc]))
                   {:kind k :how :get :base b :method method :fn (fn-name b method argc k)})
                 (and (zero? argc) (or (lookup-class-field env b method)
                                       (lookup-class-constant env b method)))
                 {:kind k :how :field :fn (fn-name b method argc k)}
                 :else
                 (when-let [sig (lookup-class-method env b method argc)]
                   (let [declaring (:declaring-class sig)
                         {:keys [assertions params]} (method-call-contract env declaring method argc)
                         [ensures ensure-params] (own-ensure declaring method argc)]
                     (with-contract {:kind k :how :routine :fn (fn-name b method argc k) :effect (:effect ft)}
                       assertions params (call-receiver env target) args declaring
                       node ensures ensure-params (:type ft))))))))
         bare-info
         (fn [{:keys [method args] :as node}]
           (let [argc (count args)]
             (if (free-function-call? env method argc)
               (when-let [f (free-function-member env method argc)]
                 (let [rt (function-return-type env method argc)]
                   (when-let [k (kind-of rt)]
                     (with-contract {:kind k :how :function :name method
                                     :fn (str "fn:" method "/" argc ":" (name k))
                                     :effect {:calls #{[:function method]}}}
                       (:require f) (:params f) nil args nil node (:ensure f) (:params f) rt))))
               (this-routine method args node))))
         info (fn [n]
                (try
                  (cond
                    (= :this (:type n)) (when current-class {:kind :obj :how :name})
                    (contains? literal-bases (:type n)) {:kind :obj :how :literal :base (literal-bases (:type n))}
                    (some? (ranges/bound-name n)) (name-info (ranges/bound-name n))
                    (= :call (:type n)) (if (some? (:target n)) (call-info n) (bare-info n))
                    :else nil)
                  (catch clojure.lang.ExceptionInfo _ nil)))]
     (letfn [(walk [n]
               (cond
                 (map? n)
                 ;; a quantifier's variable is bound in it: nothing there
                 ;; is read as it is here
                 (when-not (= :quantifier (:type n))
                   (when-let [i (info n)]
                     (vswap! acc assoc (ranges/condition-key n) i))
                   (when (and (= :call (:type n)) (string? (:target n)))
                     (when-let [i (info {:type :identifier :name (:target n)})]
                       (vswap! acc assoc {:type :identifier :name (:target n)} i)))
                   (doseq [v (vals n)] (walk v)))
                 (sequential? n) (doseq [x n] (walk x))
                 :else nil))]
       (walk node))
     @acc)))

(defn- condition-parts
  "[part value] for CONDITION known to give POLARITY, and for each part that
   then has a known value: both sides of a true `and`, and so on."
  [{:keys [type operator left right expr] :as condition} polarity]
  (cons [condition polarity]
        (cond
          (and (= :binary type) (= "and" operator) polarity)
          (concat (condition-parts left true) (condition-parts right true))
          (and (= :binary type) (= "or" operator) (not polarity))
          (concat (condition-parts left false) (condition-parts right false))
          (and (= :binary type) (= "implies" operator) (not polarity))
          (concat (condition-parts left true) (condition-parts right false))
          (and (= :unary type) (= "not" operator))
          (condition-parts expr (not polarity))
          :else nil)))

(defn- learn-conditions!
  "For `nex verify`, record in ENV that CONDITION, and each of its parts
   that then has a known value, gives that value, when it is a value
   condition."
  [env condition polarity]
  (when (and *call-sites* (map? condition))
    (doseq [[part value] (condition-parts condition polarity)]
      (if-let [functions (value-condition-functions env part)]
        (swap! (:conditions env) assoc (ranges/condition-key part)
               {:value value :names (condition-names part) :functions functions
                :kinds (when *effects* (call-kinds env part))})
        ;; A state condition: it also stops holding where something may
        ;; change (nex.verify reads the log from :since on).
        (when *effects*
          (when-let [{:keys [type effect]} (state-condition-type env part)]
            (when (= "Boolean" (base-of (attachable-type type)))
              (swap! (:conditions env) assoc (ranges/condition-key part)
                     {:value value :names (condition-names part)
                      :state? true :effect effect :since (log-position)
                      :kinds (call-kinds env part)}))))))))

(defn- known-conditions
  "The known conditions ENV sees, {condition-key {:value :functions}}: those
   of its scope and the ones around it, up to a closure, but not one that
   reads a name a nearer scope binds anew."
  [env]
  (loop [e env bound #{} acc {}]
    (if (nil? e)
      acc
      (let [acc (reduce (fn [acc [k c]]
                          (if (or (contains? acc k) (some bound (:names c)))
                            acc
                            (assoc acc k (select-keys c [:value :functions :state? :effect :since :names :kinds]))))
                        acc
                        (some-> (:conditions e) deref))]
        (if (some? (some-> (:narrowing-barrier e) deref))
          acc
          (recur (:parent e) (into bound (keys @(:vars e))) acc))))))

(defn- learn-facts!
  "Record in ENV what is known where CONDITION gave POLARITY (true or false):
   the range of each local it narrows, or that no state gets there, and,
   for `nex verify`, the known conditions it gives."
  [env condition polarity]
  (learn-conditions! env condition polarity)
  (when-let [known (range-env env (static-contracts/names-read condition))]
    (if-let [narrowed (ranges/assume known condition polarity)]
      (doseq [[n r] narrowed
              :when (not= r (get known n))]
        (swap! (:facts env) assoc n r))
      (reset! (:unreachable env) true))))

(defn- apply-condition-branch-refinement!
  [env condition branch]
  (doseq [{:keys [var-name target-type]} (nested-convert-nodes condition)]
    (env-add-var env var-name (detachable-version target-type)))
  (when (#{:then :else} branch)
    (learn-facts! env condition (= branch :then)))
  (case branch
    :then
    (do
      (doseq [non-nil-var (guarded-non-nil-vars condition)]
        (env-mark-non-nil env non-nil-var))
      (doseq [{:keys [name type]} (convert-guard-bindings condition)]
        (env-add-var env name type)
        (env-mark-non-nil env name))
      (doseq [{:keys [name value]} (attached-test-guards condition)]
        (env-add-var env name (attachable-type (check-expression env value)))
        (env-mark-non-nil env name))
      env)

    :else
    (do
      (when-let [non-nil-var (guarded-else-non-nil-var condition)]
        (env-mark-non-nil env non-nil-var))
      env)

    env))

(defn- check-condition
  "Type-check a boolean CONDITION for its overall (Boolean) type, threading
   each `and` conjunct's own convert/attached-test binding into a scratch
   child env before checking the next conjunct — so a later conjunct's own
   VALUE expression can reference an earlier one's bound name (`?x as t1 and
   ?t1.y as t2`), the same way apply-condition-branch-refinement! already
   threads bindings sequentially through a single `doseq` when building the
   `:then` branch's env. Without this, only the *body* of a `?x as t1 and
   ?t1.y as t2`-guarded branch could see t1 (via that already-threaded
   refinement); checking the raw condition itself — done once up front by
   both check-if and check-expr-when just to confirm it's Boolean — used
   env unchanged across both sides, so t1 read as undefined there even
   though the very same condition's *branch* would have resolved it fine.
   A plain check-expression call for every other condition shape (a bare
   `and` node still recurses into its own two sides here, so a 3+-conjunct
   left-associated chain threads all the way through)."
  [env condition]
  (if (and (map? condition) (= :binary (:type condition))
           (#{"and" "implies"} (:operator condition)))
    (let [operator (:operator condition)
          scratch (make-type-env env)
          left-type (check-condition scratch (:left condition))]
      (apply-condition-branch-refinement! scratch (:left condition) :then)
      (let [right-type (check-condition scratch (:right condition))]
        (if (and (= left-type "Boolean") (= right-type "Boolean"))
          "Boolean"
          (throw (ex-info (str "Operator " operator " requires Boolean operands")
                          {:error (type-error
                                   (str "Operator " operator " requires Boolean operands, got "
                                        (display-type left-type) " and " (display-type right-type)))})))))
    (check-expression env condition)))

(defn- contract-binding-nodes
  "The `convert` and object-test (`?e as x`) nodes in a contract clause's
   CONDITION, outside any closure (which is checked as a routine of its own)."
  [condition]
  (->> (aw/maps condition #(and (or (map? %) (sequential? %))
                                (not= :anonymous-function (:type %))))
       (filter #(and (#{:convert :attached-test} (:type %))
                     (:var-name %) (not= "_" (:var-name %))))))

(defn- check-contract-condition
  "Type-check a contract clause's CONDITION (require, ensure, or a loop or
   class invariant) and return its type. A name it binds (`convert n to s:
   Succ`, `?x as y`) is local to the clause, as Eiffel scopes an object-test
   local: visible to the rest of the clause (`convert n to s: Succ and
   s.pred /= nil`), but not to the body, other clauses, or anything after.
   A clause may be skipped (`--skip-contracts`, or an inherited precondition
   met through another alternative), so code outside it must not depend on
   its bindings. So that a clause never shadows what the routine sees, a
   bound name must also be new: not a parameter, local, field or global
   already in scope, and not bound twice in the clause."
  [env condition]
  (let [nodes (contract-binding-nodes condition)]
    (doseq [[name same] (group-by :var-name nodes)]
      (with-type-error-location
        (first same)
        (fn []
          (when (env-lookup-var env name)
            (throw (ex-info (str "Contract binding shadows " name)
                            {:error (type-error
                                     (str "`" name "` is already defined here, so a contract"
                                          " cannot bind it. Choose a new name for the"
                                          " binding."))})))
          (when (next same)
            (throw (ex-info (str "Contract binding repeated: " name)
                            {:error (type-error
                                     (str "`" name "` is bound more than once in this"
                                          " clause. Give each binding its own name."))}))))))
    (check-condition (make-type-env env) condition)))

(defn convert-guard-binding
  "Extract convert-bound variable info from condition of form:
   convert <expr> to <var>:<Type>"
  [condition]
  (when (and (map? condition) (= :convert (:type condition)))
    {:name (:var-name condition)
     :type (attachable-type (:target-type condition))}))

(defn convert-guard-bindings
  "Extract convert-bound variables that are guaranteed in a true condition.
   In `a and convert x to y: T`, both operands must be true, so y is attached
   in the then branch."
  [condition]
  (cond
    (nil? condition) []

    (and (map? condition) (= :convert (:type condition)))
    [(convert-guard-binding condition)]

    (and (map? condition)
         (= :binary (:type condition))
         (= "and" (:operator condition)))
    (vec (concat (convert-guard-bindings (:left condition))
                 (convert-guard-bindings (:right condition))))

    :else []))

(defn attached-test-guards
  "Extract {:name :value} pairs for `?<expr> as <name>` guards that are
   guaranteed true in a true condition, decomposing `and` conjunctions the
   same way convert-guard-bindings does. Pure/syntactic like
   guarded-non-nil-var — unlike a `convert` guard, an attached-test's bound
   type isn't in the AST (no user-written target type), so it is left for
   the caller to resolve via its own type inference (check-expression here;
   lower.clj's infer-type for the compiled backend)."
  [condition]
  (cond
    (nil? condition) []

    (and (map? condition) (= :attached-test (:type condition)))
    [{:name (:var-name condition) :value (:value condition)}]

    (and (map? condition)
         (= :binary (:type condition))
         (= "and" (:operator condition)))
    (vec (concat (attached-test-guards (:left condition))
                 (attached-test-guards (:right condition))))

    :else []))

(defn detachable-version
  "Return a detachable type version for variable bindings that may be nil."
  [t]
  (let [n (normalize-type t)]
    (if (map? n)
      (assoc n :detachable true)
      {:base-type n :detachable true})))

(defn- check-pattern-type
  "A field pattern's `field: T` names a type to test against. When T names no
   type the likeliest cause is the pre-`as` rename spelling (`field: local`,
   which now means \"field must be a `local`\"), so name the fix. Only reachable
   for a convert the walker synthesized from a pattern."
  [env field target-type]
  (let [base (let [t (normalize-type target-type)]
               (if (map? t) (:base-type t) t))]
    ;; An unknown *capitalized* name is indistinguishable from a generic param
    ;; here (is-generic-type-param? accepts any), so only a name that cannot be
    ;; a type at all is diagnosed. That is the migration case: locals are
    ;; lowercase, types are not.
    (when (and (string? base)
               (not (env-lookup-class env base))
               (not (builtin-type? base))
               (not (env-lookup-type-alias env base))
               (not (is-generic-type-param? env base)))
      (throw (ex-info "Invalid pattern type"
                      {:error (type-error
                               (str "In the pattern for field `" field "`: `" base
                                    "` is not a type. "
                                    (if (= base "_")
                                      (str "Fields are matched by name, so omit `"
                                           field "` to ignore it.")
                                      (str "To bind the field to a local named `"
                                           base "`, write `" field " as " base "`."))))})))))

(defn check-convert
  "Type-check convert expression:
   convert <value> to <var>:<Type>
   Returns Boolean and binds <var> as detachable <Type> in current scope."
  [env {:keys [value var-name target-type from-pattern runtime-target-type]}]
  (validate-type-annotation env target-type)
  (when from-pattern
    (check-pattern-type env from-pattern target-type))
  (let [value-type (if runtime-target-type
                     ;; A refinement target: nex.walker routed the value through
                     ;; the refinement's checker, `__refine_R(v: Any): ?Base`,
                     ;; which accepts anything. Relate the value the program
                     ;; wrote to R instead -- the checker is synthesized, so
                     ;; checking its call adds nothing.
                     (check-expression env (first (:args value)))
                     (check-expression env value))
        target-type (normalize-type target-type)
        base-name (fn [t] (if (map? t) (:base-type t) t))
        numeric? (conj sized-integer-types "Integer" "Real")
        value-base (base-name value-type)
        target-base (base-name target-type)
        ;; convert never changes numeric representation: Integer, Byte and Real
        ;; are unrelated classes (spec §4.3), so a statically numeric-to-numeric
        ;; convert would always yield false at runtime. Reject it here.
        _ (when (and (numeric? value-base)
                     (numeric? target-base)
                     (not= value-base target-base))
            (throw (ex-info "Invalid convert type relation"
                            {:error (type-error
                                     (str "convert cannot change numeric representation ("
                                          (display-type value-type) " to " (display-type target-type)
                                          "); use the to_byte / to_integer16 / to_integer32 /"
                                          " to_integer / to_real methods to change it, and"
                                          " Real.round() yields an Integer"))})))
        compatible? (or (types-compatible? env value-type target-type)
                        (types-compatible? env target-type value-type)
                        (declared-generic-param? env value-type)
                        (declared-generic-param? env target-type)
                        (is-generic-type-param? env value-type)
                        (is-generic-type-param? env target-type))]
    (when-not compatible?
      (throw (ex-info "Invalid convert type relation"
                      {:error (type-error
                               (str "convert requires related types, got "
                                    (display-type value-type)
                                    " and "
                                    (display-type target-type)))})))
    ;; convert may fail at runtime, so variable is detachable in this scope.
    (env-add-var env var-name (detachable-version target-type))
    "Boolean"))

(defn check-attached-test
  "Type-check `?<expr> as <name>` (object test): <expr> must be a detachable
   type. The expression itself is Boolean; <name>'s binding to <expr>'s
   attached value happens separately, in apply-condition-branch-refinement!
   via attached-test-guards, mirroring how a `convert` guard's binding is
   handled apart from its own Boolean type here."
  [env {:keys [value]}]
  (let [value-type (check-expression env value)]
    (when-not (detachable-type? (normalize-type value-type))
      (throw (ex-info "'?' test requires a detachable type"
                      {:error (type-error
                               (str "'?' test requires a detachable type, got "
                                    (display-type value-type)))})))
    "Boolean"))

(declare check-create)

(defn- invalid-bare-create-call-error
  [class-name]
  (ex-info (str "Invalid create syntax for " class-name)
           {:error (type-error
                    (str "Invalid create syntax for " class-name
                         ". Use 'create " class-name
                         "' for the default constructor or 'create "
                         class-name ".<ctor>(...)' for an explicit constructor."))}))
(declare check-statement)

(defn- maybe-update-spawn-result!
  [env value-type]
  (when (env-lookup-var env "__spawn_result_type__")
    (let [current (env-lookup-var env "__spawn_result_type__")]
      (cond
        (= current "Void")
        (env-set! env "__spawn_result_type__" value-type)

        ;; `nil` on one path and a String on another, in either order: a
        ;; ?String.
        (and (= current "Nil") (not= value-type "Nil"))
        (env-set! env "__spawn_result_type__" (detachable-version value-type))

        (= value-type "Nil")
        (when-not (detachable-type? (normalize-type current))
          (env-set! env "__spawn_result_type__" (detachable-version current)))

        (types-compatible? env value-type current)
        nil

        (types-compatible? env current value-type)
        (env-set! env "__spawn_result_type__" value-type)

        :else
        (throw (ex-info "Inconsistent result types in spawn body"
                        {:error (type-error
                                 (str "Spawn body assigns incompatible result types: "
                                      (display-type current) " and " (display-type value-type)))}))))))

(defn check-spawn
  [env {:keys [body]}]
  (let [spawn-env (narrowing-barrier-env env)]
    ;; Anything may be assigned, a detachable value too: the task's type
    ;; comes from what is (maybe-update-spawn-result!).
    (env-add-var spawn-env "result" {:base-type "Any" :detachable true})
    (env-add-var spawn-env "__spawn_result_type__" "Void")
    (check-missing-call-parens! spawn-env body)
    (doseq [stmt body]
      (check-statement spawn-env stmt))
    (check-no-discarded-values! spawn-env body {:routine? true :returns-value? true})
    (let [result-type (env-lookup-var spawn-env "__spawn_result_type__")]
      (if (= result-type "Void")
        "Task"
        {:base-type "Task" :type-params [result-type]}))))

;; The universal protocol: what *every* value has, whatever its type. This
;; case is consulted for every receiver (see `check-target-call`), so a name
;; listed here typechecks against a class that never declares it — which is
;; a promise only worth making for names that have a default implementation
;; behind them. It must therefore stay in step with the two things that
;; provide those defaults: the "Any" protocol class registered in
;; `register-builtin-methods`, and `builtin-type-methods` :Any in
;; nex.types.builtins. All three now list the same names.
;;
;; The cursor protocol (`cursor`/`start`/`item`/`next`/`at_end`) used to be
;; here and is deliberately not: there is no universal default for it, so
;; listing it promised an iteration protocol on every value in the language
;; and delivered it on none — `p.cursor` on a plain class typechecked and
;; then failed at runtime ("Method not found") or refused to compile. Each
;; of those names is now owned by the types that actually implement it: the
;; "Cursor" case below, the `across` loop's cursor path in
;; `check-target-call`, Array/Map/Set/String in `register-builtin-methods`,
;; and any user class that declares its own.
;;
;; `hash` is every value's, like `equals`, with which it must agree: the same
;; structural hash `Map` and `Set` use to place keys and elements.
(defn- builtin-method-signature-any
  [method argc _type-map]
  (case method
    "to_string" (when (= argc 0)
                  {:params [] :return-type "String"})
    "equals" (when (= argc 1)
               {:params [{:name "other" :type "Any"}] :return-type "Boolean"})
    "hash" (when (= argc 0)
             {:params [] :return-type "Integer"})
    "clone" (when (= argc 0)
              {:params [] :return-type "Any"})
    nil))

(defn- builtin-method-signature-task
  [method argc type-map]
  (case method
    "await" (case argc
              0 {:params [] :return-type (resolve-generic-type "T" type-map)}
              1 {:params [{:name "timeout_ms" :type "Integer"}]
                 :return-type (detachable-version (resolve-generic-type "T" type-map))}
              nil)
    "cancel" (when (= argc 0)
               {:params [] :return-type "Boolean"})
    "is_done" (when (= argc 0)
                {:params [] :return-type "Boolean"})
    "is_cancelled" (when (= argc 0)
                     {:params [] :return-type "Boolean"})
    nil))

(defn- builtin-method-signature-channel
  [method argc type-map]
  (let [elem-type (or (resolve-generic-type "T" type-map) "Any")]
    (case method
      "send" (case argc
               1 {:params [{:name "value" :type elem-type}] :return-type "Void"}
               2 {:params [{:name "value" :type elem-type}
                           {:name "timeout_ms" :type "Integer"}]
                  :return-type "Boolean"}
               nil)
      "try_send" (when (= argc 1)
                   {:params [{:name "value" :type elem-type}] :return-type "Boolean"})
      "receive" (case argc
                  0 {:params [] :return-type elem-type}
                  1 {:params [{:name "timeout_ms" :type "Integer"}]
                     :return-type (detachable-version elem-type)}
                  nil)
      "try_receive" (when (= argc 0)
                      {:params [] :return-type (detachable-version elem-type)})
      "close" (when (= argc 0) {:params [] :return-type "Void"})
      "is_closed" (when (= argc 0) {:params [] :return-type "Boolean"})
      "capacity" (when (= argc 0) {:params [] :return-type "Integer"})
      "size" (when (= argc 0) {:params [] :return-type "Integer"})
      nil)))

(defn- builtin-method-signature-map-entry
  [method argc type-map]
  (case method
    "key" (when (= argc 0)
            {:params [] :return-type (or (resolve-generic-type "K" type-map) "Any")})
    "value" (when (= argc 0)
              {:params [] :return-type (or (resolve-generic-type "V" type-map) "Any")})
    "get" (when (= argc 1)
            {:params [{:name "index" :type "Integer"}] :return-type "Any"})
    "to_string" (when (= argc 0) {:params [] :return-type "String"})
    "equals" (when (= argc 1)
               {:params [{:name "other" :type "Any"}] :return-type "Boolean"})
    nil))

(defn- builtin-method-signature-min-heap
  [method argc type-map]
  (let [elem-type (or (resolve-generic-type "T" type-map) "Any")]
    (case method
      "insert" (when (= argc 1)
                 {:params [{:name "value" :type elem-type}] :return-type "Void"})
      "extract_min" (when (= argc 0)
                      {:params [] :return-type elem-type})
      "try_extract_min" (when (= argc 0)
                          {:params [] :return-type (detachable-version elem-type)})
      "peek" (when (= argc 0)
               {:params [] :return-type elem-type})
      "try_peek" (when (= argc 0)
                   {:params [] :return-type (detachable-version elem-type)})
      "size" (when (= argc 0) {:params [] :return-type "Integer"})
      "is_empty" (when (= argc 0) {:params [] :return-type "Boolean"})
      nil)))

;; Atomic_Integer and Atomic_Integer64 are both 64-bit atomics on the JVM
;; (see nex.types.builtins) and share this exact signature set — one
;; handler, used for both keys in the dispatch table below.
(defn- builtin-method-signature-atomic-numeric
  [method argc _type-map]
  (case method
    "load" (when (= argc 0) {:params [] :return-type "Integer"})
    "store" (when (= argc 1) {:params [{:name "value" :type "Integer"}] :return-type "Void"})
    "compare_and_set" (when (= argc 2)
                        {:params [{:name "expected" :type "Integer"}
                                  {:name "update" :type "Integer"}]
                         :return-type "Boolean"})
    "get_and_add" (when (= argc 1) {:params [{:name "delta" :type "Integer"}] :return-type "Integer"})
    "add_and_get" (when (= argc 1) {:params [{:name "delta" :type "Integer"}] :return-type "Integer"})
    "increment" (when (= argc 0) {:params [] :return-type "Integer"})
    "decrement" (when (= argc 0) {:params [] :return-type "Integer"})
    nil))

(defn- builtin-method-signature-atomic-boolean
  [method argc _type-map]
  (case method
    "load" (when (= argc 0) {:params [] :return-type "Boolean"})
    "store" (when (= argc 1) {:params [{:name "value" :type "Boolean"}] :return-type "Void"})
    "compare_and_set" (when (= argc 2)
                        {:params [{:name "expected" :type "Boolean"}
                                  {:name "update" :type "Boolean"}]
                         :return-type "Boolean"})
    nil))

(defn- builtin-method-signature-atomic-reference
  [method argc type-map]
  (let [elem-type (or (resolve-generic-type "T" type-map) "Any")
        maybe-elem (detachable-version elem-type)]
    (case method
      "load" (when (= argc 0) {:params [] :return-type maybe-elem})
      "store" (when (= argc 1) {:params [{:name "value" :type maybe-elem}] :return-type "Void"})
      "compare_and_set" (when (= argc 2)
                          {:params [{:name "expected" :type maybe-elem}
                                    {:name "update" :type maybe-elem}]
                           :return-type "Boolean"})
      nil)))

(defn- builtin-method-signature-cursor
  [method argc type-map]
  (let [elem-type (or (resolve-generic-type "T" type-map) "Any")]
  (case method
    "start" (when (= argc 0)
              {:params [] :return-type "Void"})
    "cursor" (when (= argc 0)
               {:params [] :return-type {:base-type "Cursor" :type-params [elem-type]}})
    "item" (when (= argc 0)
             {:params [] :return-type elem-type})
    "next" (when (= argc 0)
             {:params [] :return-type "Void"})
    "at_end" (when (= argc 0)
               {:params [] :return-type "Boolean"})
    nil)))

(def ^:private builtin-method-signature-dispatch
  "base-type -> `(fn [method argc type-map] -> signature-or-nil)`: the
   primary dispatch table for `builtin-method-signature`. Each handler
   keeps its own `case method`(+argc) dispatch internally — a method can be
   genuinely overloaded (Task.await, Channel.send/receive) — the map only
   replaces the outer `case base-type` that used to pick the handler out."
  {"Any" builtin-method-signature-any
   "Task" builtin-method-signature-task
   "Channel" builtin-method-signature-channel
   "Min_Heap" builtin-method-signature-min-heap
   "Map_Entry" builtin-method-signature-map-entry
   "Atomic_Integer" builtin-method-signature-atomic-numeric
   "Atomic_Integer64" builtin-method-signature-atomic-numeric
   "Atomic_Boolean" builtin-method-signature-atomic-boolean
   "Atomic_Reference" builtin-method-signature-atomic-reference
   "Cursor" builtin-method-signature-cursor
   ;; `lo |..| hi`, which only an `across` goes through
   "Interval" (fn [method argc _type-map]
                (when (and (= method "cursor") (= argc 0))
                  {:params [] :return-type {:base-type "Cursor" :type-params ["Integer"]}}))})

(defn- builtin-method-signature
  [base-type method argc type-map]
  (when-let [handler (get builtin-method-signature-dispatch base-type)]
    (handler method argc type-map)))

(defn- across-target-message
  "The diagnostic for an `across` whose target cannot be iterated. `cursor` is
   invented by the desugaring, so naming it would point at code the programmer
   never wrote."
  [base-type]
  (str "`across` needs an Iterable: an Array, Map, Set, String, Cursor, or a"
       " class that inherits Iterable; this one is "
       base-type "."
       (when (= "Any" base-type)
         (str " Narrow it first, for example: if convert <expr> to"
              " items: Array[Integer] then across items as x do ... end end"))))

(defn- resolve-call-target-info
  "Resolve everything the branches below need about `target` itself, once,
   up front: what class/type it names, whether it's detachable and
   nil-guarded, and the generic type-param bindings visible through it.
   Returned as a map so each branch can destructure just the handful of
   keys it actually needs."
  [env {:keys [target]}]
  (let [target-name (when (string? target) target)
        across-item-type (and target-name
                              (env-lookup-across-cursor env target-name))
        with-java? (boolean (env-lookup-var env "__with_java__"))
        class-target (when target-name (env-lookup-class env target-name))
        current-class (env-lookup-var env "__current_class__")
        ;; Resolve any declared type alias before deriving `base-type` etc., so
        ;; that a value typed through an alias (e.g. `declare type F =
        ;; Function(...)`) is treated as its underlying type. Without this a
        ;; call through a function-type alias misses the `Function` branch below
        ;; and fails with an opaque "Method not found: callN".
        ;; Kept unexpanded too: a refinement in its type arguments
        ;; (`Array[Quantity]`) marks the element slots a storing call
        ;; narrows into (record-stored-element-refinements!).
        raw-target-type (if class-target
                       ;; `Ancestor.m(...)` from inside a heir runs on this
                       ;; object, so the ancestor's generic parameters are
                       ;; the ones the inherit chain binds (`inherit
                       ;; Box[Integer]`: T = Integer), not unknowns.
                       (or (when (and current-class
                                      (seq (:generic-params class-target))
                                      (not= (class-name-identity env current-class)
                                            (class-name-identity env target-name)))
                             (when-let [inst (ancestor-instantiation
                                              env current-class
                                              (mapv #(type-name-string (:name %))
                                                    (:generic-params (env-lookup-class env current-class)))
                                              target-name #{})]
                               {:base-type target-name :type-args inst}))
                           target-name)
                       (if (string? target)
                         (or (env-lookup-var env target)
                             (when current-class
                               (or (lookup-class-field env current-class target)
                                   (:field-type (lookup-class-constant env current-class target))
                                   ;; A routine with no arguments, called
                                   ;; without parentheses (`rest.map(f)`), as
                                   ;; check-identifier types a bare one. Without
                                   ;; it the receiver had no type, and the call
                                   ;; was typed Any.
                                   (some-> (lookup-class-method env current-class target 0)
                                           (#(or (:return-type %) "Void")))
                                   ;; A readable top-level global (§7). Gated on
                                   ;; being in the static world so top-level
                                   ;; source-order threading is preserved.
                                   (when-let [g (env-lookup-global env target)]
                                     (note-impure! (str "reads the top-level variable " target))
                                     g))))
                         (check-expression env target)))
        target-type (expand-type-aliases env raw-target-type)
        normalized-target (normalize-type target-type)
        target-detachable? (detachable-type? normalized-target)
        guarded? (and (string? target) (env-var-non-nil? env target))
        base-type (if (map? target-type)
                    (:base-type target-type)
                    target-type)
        type-map (build-generic-type-map env target-type)]
    {:target-name target-name
     :across-item-type across-item-type
     :with-java? with-java?
     :class-target class-target
     :current-class current-class
     :target-type target-type
     :raw-target-type raw-target-type
     :normalized-target normalized-target
     :target-detachable? target-detachable?
     :guarded? guarded?
     :base-type base-type
     :type-map type-map}))

;; A bare-identifier target that resolves to nothing — not a local, field,
;; class, across cursor, a parameterless routine of the current class, nor a
;; Java name inside `with java` — is an undefined variable. Without this the
;; member access slips through type-checking with a nil/Any target type and
;; fails later (cryptically in the JVM lowering, or only at runtime).
;;
;; A call-shaped target (`target.method(...)`) gets a more specific message
;; when TARGET is itself a real intern-path prefix — some other qualified
;; function is registered as "target.something" — but "target.method" isn't:
;; that's a misspelled/nonexistent function under a real module, not a
;; missing variable, and "Undefined variable: transaction" for
;; `transaction.fullfill(...)` sent a user chasing the wrong identifier
;; (nex.walker/resolve-qualified-function-calls already rewrote any exact
;; "target.method" match to an ordinary call before this ever runs, so
;; finding no such var here means either name really is wrong). This must
;; NOT fire when "target.method" exactly matches a registered qualified name:
;; that combination reaching here at all means the rewrite pass deliberately
;; declined it (collect-possibly-bound-names saw TARGET bound as a real
;; local/param in the enclosing routine/class and refused to steal
;; its meaning) — "Undefined variable" is the correct, intentional message
;; for that shadowing case.
(defn- reject-undefined-target!
  [env {:keys [target method]} {:keys [across-item-type with-java? current-class target-type]}]
  (when (and *strict-undefined-targets*
             (string? target)
             (nil? target-type)
             (not across-item-type)
             (not with-java?)
             ;; `this`/`Current` are special call targets, not variables (both
             ;; reach here as their own node type, never as this bare-string
             ;; `target`, so the `string? target` guard above already excludes
             ;; them — kept only for `Current`, a vestigial alias with no
             ;; grammar token or handling of its own anywhere in the codebase.
             ;; `super` used to need the same treatment before it got its own
             ;; node type too; now `(string? target)` alone excludes it.
             (not (#{"this" "Current"} target))
             (not (and current-class
                       (lookup-class-method env current-class target 0 current-class))))
    (let [vars @(:vars env)
          qualified-name (when method (str target "." method))]
      (if (and qualified-name
               (not (contains? vars qualified-name))
               (some #(str/starts-with? % (str target ".")) (keys vars)))
        (throw (ex-info (str "Undefined function: " qualified-name)
                        {:error (type-error (str "Undefined function: " qualified-name))}))
        (throw (ex-info (undefined-variable-message target)
                        {:error (type-error (undefined-variable-message target))}))))))

(defn- reject-unguarded-detachable-target!
  [env {:keys [method]} {:keys [class-target target-detachable? guarded? normalized-target target-name]}]
  (when (and (not class-target) target-detachable? (not guarded?))
    (throw (ex-info (str "Feature access on detachable target requires nil-check: " method)
                    {:error (type-error
                             (if (and target-name
                                      (or (field-var? env target-name)
                                          (not (env-lookup-var env target-name))))
                               ;; A field: `/= nil` cannot narrow it.
                               (str "Cannot call feature '" method "' on detachable field '" target-name
                                    "' of type " (display-type normalized-target)
                                    ". A nil check does not narrow a field, since any call may reset it. "
                                    "Bind it to a local first: if ?" target-name " as " target-name
                                    "_ then " target-name "_." method "(...) end")
                               (str "Cannot call feature '" method "' on detachable "
                                    (display-type normalized-target)
                                    ". Wrap with: if <obj> /= nil then <obj>." method "(...) end")))}))))

(declare self-type-with-own-generic-params)

;; `super.method(...)` / `super.method` resolve against the immediate super
;; parent only — never further up the chain for a constructor, and never
;; falling back to a universal `Any` protocol signature — because that is
;; exactly what `nex.lower` is able to call. `check-general-target-call`
;; (via `lookup-class-method`) walks the whole ancestor chain looking for
;; *any* matching-arity entry, constructors included; that lets an invalid
;; super call (wrong arity, or naming a constructor that only some ancestor
;; happens to have) pass type-checking, only to crash lowering with an
;; opaque "internal error" instead of a real type error.
(defn- check-super-call
  [env {:keys [method args has-parens]} {:keys [base-type current-class]}]
  ;; The parent's members are written in its generic parameters, which the
  ;; inherit clause instantiates (`inherit Box[Dog]` binds Box's T to Dog), so
  ;; resolve them along the chain, as the `Parent.make(...)` spelling does.
  (if-let [ctor-def (class-own-constructor env base-type method (count args))]
    (check-call-signature env method args
                          {:params (:params ctor-def) :return-type base-type}
                          (build-member-generic-type-map
                           env (self-type-with-own-generic-params env current-class) base-type))
    (if-let [method-sig (lookup-super-feature-method env base-type method (count args))]
      (check-call-signature env method args method-sig
                            (build-member-generic-type-map
                             env (self-type-with-own-generic-params env current-class)
                             (or (:declaring-class method-sig) base-type)))
      (if-let [field-member (and (false? has-parens)
                                 (lookup-class-field-member env base-type method current-class))]
        (resolve-generic-type (:field-type field-member) {})
        ;; base-type names no Nex-declared member here — it may instead be
        ;; a Java interface/class parent (docs/proposals/java-interop.md,
        ;; Phase 2). `new` is the super-constructor selector
        ;; (super.new(args), validated separately against the Java
        ;; class's reflected constructors by
        ;; check-java-super-constructor-call); any other name may be a
        ;; real inherited Java method this override calls through to
        ;; (e.g. `super.paintComponent(g)`).
        (let [arg-types (mapv #(check-expression env %) args)]
          (cond
            (= method "new")
            "Any"

            (reflected-java-method-signature env base-type method arg-types false)
            (:return-type (reflected-java-method-signature env base-type method arg-types false))

            :else
            (let [msg (str "Method not found: " method " on " base-type
                           ". `super` only reaches " base-type
                           "'s own features and constructor.")]
              (throw (ex-info msg {:error (type-error msg)})))))))))

(defn- check-across-item-call
  [_env {:keys [method]} {:keys [across-item-type]}]
  (case method
    "item" across-item-type
    "start" "Void"
    "next" "Void"
    "at_end" "Boolean"
    "cursor" "Cursor"
    nil))

(defn- check-class-constant-access
  "`ClassName.member`, with no call parens, on Current — used to disambiguate
   which ancestor's routine to run in a multiple-inheritance diamond
   (`Second.init`, `Third.make`), and, for a field, to *read* one specific
   ancestor path's copy where repeated inheritance would otherwise duplicate
   it (Section 4.9's Ambiguous member resolution / Repeated inheritance —
   `lookup-class-field-member` already applies ordinary visibility here, so a
   field private to BASE-TYPE is invisible this way exactly as it would be to
   any other outside access).

   This is READ-only. Field *assignment* has no such qualified form at all —
   check-member-assign restricts every field write, whatever the receiver
   spelling (`this.`, `super.`, an explicit ancestor name, or bare), to the
   field's own declaring class, so that only the class whose contracts and
   invariants govern a field can ever change it. `ClassName.field := v`
   reaching this far as a read would be meaningless for an assignment target
   anyway; the walker routes `:= ` targets to check-member-assign instead,
   never here."
  [env {:keys [method]} {:keys [base-type type-map current-class target-type]}]
  (if-let [constant (lookup-class-constant env base-type method)]
    (resolve-generic-type (:field-type constant) type-map)
    (if-let [method-sig (and current-class
                             (not= current-class base-type)
                             (class-subtype? env current-class base-type)
                             (lookup-class-method env base-type method 0 current-class))]
      (check-call-signature env method [] method-sig
                            (member-type-map env target-type type-map method-sig)
                            :arg-types [])
      (if-let [field-member (and current-class
                                 (not= current-class base-type)
                                 (class-subtype? env current-class base-type)
                                 (lookup-class-field-member env base-type method current-class))]
        (resolve-generic-type (:field-type field-member)
                              (member-type-map env target-type type-map field-member))
        ;; Neither a routine nor a field of BASE-TYPE matched. For an
        ;; imported Java class (an empty-body placeholder, :import set) that
        ;; is intentional — static member resolution for those happens via
        ;; reflection elsewhere, not here — so Any is still correct there.
        ;; For a real Nex class it is not: silently returning Any here used
        ;; to let a meaningless access like a bare `B.v` written outside any
        ;; class body (no enclosing `this` for "B"'s composition slot to be
        ;; reached from at all — CURRENT-CLASS is nil precisely because
        ;; there is no such body) type-check clean and fail only later, at
        ;; lowering or interpretation, with a message naming neither this
        ;; construct nor why.
        (let [class-def (env-lookup-class env base-type)]
          (if (and class-def (not (:import class-def)))
            (let [msg (if-not current-class
                        (str base-type "." method
                             " requires an enclosing class body: there is no current object "
                             "for the ancestor name to select a routine or field on. Write "
                             "this on a concrete instance instead, e.g. `x." method "`.")
                        (str "Method not found: " method " on " base-type))]
              (throw (ex-info msg {:error (type-error msg)})))
            "Any"))))))

(defn- check-array-sort-call
  [env {:keys [args]} {:keys [target-type type-map]}]
  (let [elem-type (if (map? target-type)
                    (or (first (or (:type-params target-type) (:type-args target-type)))
                        "Any")
                    "Any")]
    (case (count args)
      0
      (do
        (when-not (sortable-array-element-type? env elem-type)
          (throw (ex-info "Array.sort requires Comparable element type"
                          {:error (type-error
                                   (str "Array.sort requires elements of a built-in sortable type or Comparable, got "
                                        (display-type elem-type)))})))
        (resolve-generic-type {:base-type "Array" :type-params ["T"]} type-map))

      1
      ;; A `fn (a, b) ...` comparator takes its types from the elements.
      (let [compare-type (check-arg-in-context
                          env (first args)
                          {:base-type "Function"
                           :param-types [{:name "a" :type elem-type} {:name "b" :type elem-type}]
                           :return-type "Integer"})]
        (when (any-into-concrete-without-convert? env "Function" compare-type)
          (throw-any-narrowing-error! "the Array.sort comparator argument" "Function"))
        (when-not (types-compatible? env compare-type "Function")
          (throw (ex-info "Array.sort(compareFn) expects a Function argument"
                          {:error (type-error
                                   (str "Expected Function, got " (display-type compare-type)))})))
        (resolve-generic-type {:base-type "Array" :type-params ["T"]} type-map))

      (throw (ex-info "Method sort expects 0 or 1 arguments"
                      {:error (type-error
                               (str "Method sort expects 0 or 1 arguments, got " (count args)))})))))

;; Invoking a Function value that carries an explicit signature (e.g.
;; `f.call1(x)` where `f: Function(n: Integer): Integer`, or `adder(1)(x)`):
;; the declared return type is more precise than the generic callN result
;; (Any), and the arguments are held to the declared parameters -- their
;; number and types -- exactly as a direct `f(x)` call is.
(defn- check-typed-function-call
  [env {:keys [method args]} {:keys [target-type]}]
  (let [params (vec (map-indexed (fn [i p]
                                   ;; A positional parameter has no name; give
                                   ;; it one for the messages.
                                   (let [p (if (and (map? p) (contains? p :type)) p {:type p})]
                                     (cond-> p
                                       (nil? (:name p)) (assoc :name (str "arg" (inc i))))))
                                 (:param-types target-type)))]
    (check-call-signature env
                          (or method (str "call" (count args)))
                          args
                          {:params params :return-type (:return-type target-type)}
                          {})
    (:return-type target-type)))

(def ^:dynamic *receiver-types*
  "While type-check runs, an IdentityHashMap from each call `e.m(...)`, field
   read `e.x` and assignment `e.x := v` whose receiver is an object of a
   user's class to the class it is used as, which says what an ambiguous
   name means on it (nex.clashes). nil otherwise."
  nil)

(defn- record-receiver-type!
  "Note that NODE's receiver is used as a CLASS-NAME, or, for a generic
   parameter, as its constraint."
  [env node class-name]
  (when (and *receiver-types* (string? class-name))
    (when-let [n (let [class-def (env-lookup-class env class-name)]
                   (if (or (nil? class-def) (:generic-param? class-def))
                     (generic-param-constraint env class-name)
                     class-name))]
      (.put ^java.util.IdentityHashMap *receiver-types* node n))))

(def ^:dynamic *extension-calls*
  "While type-check runs, an IdentityHashMap from each call node that reaches
   a feature of a built-in type's extension to the generated function that
   implements it (see nex.extend/builtin-extension-functions), for the
   compiled backend to rewrite into a call of the function
   (nex.extend/rewrite-extension-calls). nil otherwise."
  nil)

(defn register-builtin-extension-methods!
  "Register, as a method of its built-in type, the feature each generated
   extension function in FUNCTIONS implements: its parameters after the
   receiver, and the name of the function."
  [env functions]
  (doseq [f functions
          :let [{:keys [type feature java-class]} (:builtin-extension f)]
          :when type]
    (let [sig {:params (vec (rest (:params f)))
               :return-type (:return-type f)
               :extension-fn (:name f)
               :extension-constraints
               (into {} (keep (fn [{:keys [name constraint]}]
                                (when constraint
                                  [(type-name-string name) (type-name-string constraint)])))
                     (:generic-params f))}]
      (env-add-method env type feature sig)
      ;; A Java class's subtypes reach it by its qualified name (see
      ;; java-extension-signature).
      (when java-class
        (env-add-method env java-class feature sig)))))

(defn- java-extension-signature
  "The signature of METHOD of ARGC that an extension of a Java supertype of
   BASE-TYPE, an imported Java class, adds, or nil."
  [env base-type method argc]
  (when-let [qualified (some-> (env-lookup-class env base-type) :import)]
    (when-let [cls (try (Class/forName qualified false (.getContextClassLoader (Thread/currentThread)))
                        (catch Throwable _ nil))]
      (some (fn [^Class c]
              (let [sig (env-lookup-method env (.getName c) method argc)]
                (when (:extension-fn sig) sig)))
            (extend/java-supertypes cls)))))

(defn- root-extension-signature
  "The signature of METHOD of ARGC that an extension of Comparable (when
   BASE-TYPE is comparable) or of Any adds, or nil: every value has the
   features an extension gives Any, whatever its type."
  [env base-type method argc]
  (some (fn [root]
          (when-let [sig (env-lookup-method env root method argc)]
            (when (and (:extension-fn sig)
                       (or (= root "Any")
                           (and base-type (types-compatible? env base-type "Comparable"))))
              sig)))
        ["Comparable" "Any"]))

(defn- check-extension-call!
  "For CALL, which reaches the built-in extension feature METHOD-SIG
   describes: check that the receiver's type arguments satisfy the
   extension's constraints (`extend Array [T -> Comparable]`), and record the
   call for the compiled backend. The call is recorded first, so that a
   REPL running with type checking off, which checks quietly only for the
   calls to rewrite, still runs it as a call of the extension, and the
   unsatisfied constraint shows up at run time as it would without a
   checker."
  [env call method-sig base-type target-type]
  (when-let [^java.util.IdentityHashMap calls *extension-calls*]
    (.put calls call (:extension-fn method-sig)))
  ;; An extension's body is a program's own code, not the built-in type's.
  (note-impure! (str "calls " (:method call) ", which extends " base-type))
  (let [constraints (:extension-constraints method-sig)]
    (when (seq constraints)
      (let [param-names (map #(type-name-string (:name %))
                             (:generic-params (env-lookup-class env base-type)))
            ;; A receiver's type arguments are :type-params on a checked
            ;; type (`{:base-type "Array" :type-params ["A"]}`).
            args (when (map? target-type)
                   (or (:type-params target-type) (:type-args target-type) (:generic-args target-type)))
            bound (zipmap param-names args)]
        (doseq [[gname constraint] constraints
                :let [arg (get bound gname)]
                :when arg]
          (when-not (types-compatible? env arg constraint)
            (let [msg (str "'" (:method call) "' is a feature of " base-type " [" gname " -> "
                           constraint "] only, and " (display-type arg)
                           " does not satisfy " constraint ".")]
              (throw (ex-info msg {:error (type-error msg)})))))))))

(def ^:private element-storing-methods
  "The features of built-in generic classes that store an argument as an
   element: {class {method [arity #{index of each stored argument}]}}. Ones
   that take an element only to look it up (`contains`, `index_of`,
   `remove`, `get`, the `expected` of `compare_and_set`) are not here —
   asking whether a list holds a value that could never be in it is just
   false. Atomic_Reference's `make` is a constructor: see
   record-created-element-refinements!."
  {"Array" {"add" [1 #{0}] "add_at" [2 #{1}] "set" [2 #{1}]}
   "Map" {"put" [2 #{0 1}] "set" [2 #{0 1}]}
   "Set" {"add" [1 #{0}]}
   "Channel" {"send" [1 #{0}] "try_send" [1 #{0}]}
   "Min_Heap" {"insert" [1 #{0}]}
   "Atomic_Reference" {"store" [1 #{0}] "compare_and_set" [2 #{1}]}})

(defn- record-stored-element-refinements!
  "For a call storing ARGS into a built-in generic receiver of TARGET-TYPE
   (`qs.add(v)` on an `Array[Quantity]`), record each argument whose
   parameter is a refinement-typed element slot (record-refinement-site!).
   METHOD-SIG is the signature the call resolved to."
  [env base-type method args target-type method-sig]
  (when-let [[arity stored] (and *refinement-sites*
                                (get-in element-storing-methods [base-type method]))]
   (when (= (count args) arity)
    (let [t (normalize-type (expand-type-aliases-keeping-refinements env target-type))
          type-args (when (map? t) (or (:type-params t) (:type-args t)))
          gparams (map #(if (map? %) (:name %) %)
                       (:generic-params (env-lookup-class env base-type)))
          gmap (zipmap gparams type-args)]
      (when (seq type-args)
        ;; A signature from builtin-method-signature (Channel, Min_Heap) was
        ;; resolved against the expanded receiver, its `T` already Integer
        ;; where the receiver said Quantity; make it again from GMAP. The
        ;; rest (Array, Map, Set) come from the registry with `T` unresolved.
        (doseq [[i param arg] (map vector
                                   (range)
                                   (:params (or (builtin-method-signature base-type method (count args) gmap)
                                                method-sig))
                                   args)
                :when (stored i)]
          (record-refinement-site! env arg (resolve-generic-type (:type param) gmap))))))))

;; ---------------------------------------------------------------------------
;; What a call does, for *effects*.

(def ^:private value-receiver-types
  "Built-in types whose values never change: any of their methods only
   reads."
  #{"String" "Integer" "Integer64" "Byte" "Integer16" "Integer32" "Real" "Char" "Boolean"})

(def ^:private collection-types
  "Built-in types whose objects change only by their own commands."
  #{"Array" "Map" "Set" "Min_Heap" "Map_Entry"})

(def ^:private cursor-types
  #{"Cursor" "ArrayCursor" "StringCursor" "MapCursor" "SetCursor"})

(def ^:private outside-receiver-types
  "Built-in types whose methods reach outside the program but change no
   object of it."
  #{"Console" "Process" "Program"})

(def ^:private commands-giving-a-value
  "Built-in commands that also give a value."
  #{"extract_min" "try_extract_min"})

(defn- program-classes
  [env]
  (keys @(:classes (env-root env))))

(defn- defines-routine?
  "Whether class NAME has a routine M with a body of its own."
  [env name m]
  (when-let [class-def (try (env-lookup-class env name) (catch Exception _ nil))]
    (some #(and (= :method (:type %)) (= m (:name %)) (not (:declaration-only? %)))
          (feature-members class-def))))

(defn- related-classes
  "The classes of the program that are CLS, its ancestors or its heirs: any
   of them may give the routine a call through CLS runs."
  [env cls]
  (filter #(try (or (class-subtype? env % cls) (class-subtype? env cls %))
                (catch Exception _ false))
          (program-classes env)))

(defn- dispatch-effect
  "What a call of routine M through a CLS may do: what any definition of M
   in CLS, an ancestor or an heir does."
  [env cls m]
  (let [k [cls m]]
    (or (get @(:dispatch *effects*) k)
        (let [impls (set (for [x (related-classes env cls)
                               :when (defines-routine? env x m)]
                           [:method x m]))
              effect (cond
                       (seq impls) {:calls impls}
                       ;; Any's own, which change nothing
                       (#{"to_string" "equals" "hash" "clone"} m) {}
                       :else unknown-effect)]
          (swap! (:dispatch *effects*) assoc k effect)
          effect))))

(defn- constructor-effect
  "What `create CLS.CTOR` may do: what CTOR does, wherever CLS's family
   defines it."
  [env cls ctor]
  (when (and *effects* (= "Min_Heap" cls) (= "from_comparator" ctor))
    (reset! (:comparator? *effects*) true))
  (if (or (nil? ctor) (builtin-type? cls))
    {}
    (let [own? (fn [x]
                 (when-let [class-def (try (env-lookup-class env x) (catch Exception _ nil))]
                   (some #(= ctor (:name %))
                         (->> (:body class-def)
                              (filter #(= :constructors (:type %)))
                              (mapcat :constructors)))))
          ctors (set (for [x (related-classes env cls)
                           :when (and (try (class-subtype? env cls x) (catch Exception _ false))
                                      (own? x))]
                       [:constructor x ctor]))]
      (if (seq ctors) {:calls ctors} unknown-effect))))

(defn- function-args-run-elsewhere?
  "Whether a call with ARGS hands over a function value written elsewhere,
   which it may then call: an argument that is neither a `fn` literal (its
   body is checked where it is written) nor plainly a value."
  [env args]
  (some (fn [a]
          (and (not (and (map? a) (= :anonymous-function (:type a))))
               (let [t (when-let [n (ranges/bound-name a)] (env-lookup-var env n))
                     b (if (map? t) (:base-type t) t)]
                 (or (= "Function" b)
                     (and (string? b) (str/ends-with? b "_Function"))
                     (and (map? t) (:return-type t))))))
        args))

(defn- a-or-an
  [type-name]
  (str (if (re-find #"^[AEIOU]" (str type-name)) "an " "a ") type-name))

(defn- function-type?
  [t]
  (or (and (map? t) (or (= "Function" (:base-type t)) (contains? t :return-type)))
      (= "Function" t)))

(defn- calls-back?
  "Whether built-in method M of BASE, given ARGS, may call a function value
   written elsewhere: an argument for a parameter of a function type that
   is not a `fn` literal, whose body is checked where it is written."
  [env base m args]
  (let [n (count args)
        sig (or (builtin-method-signature base m n {})
                (lookup-class-method env base m n))]
    (if sig
      (some (fn [[p a]]
              (and (function-type? (:type p))
                   (not (and (map? a) (= :anonymous-function (:type a))))))
            (map vector (:params sig) args))
      (function-args-run-elsewhere? env args))))

(defn- builtin-command?
  "Whether M, called on a value of built-in type BASE with ARGC arguments,
   changes it."
  [env base m argc]
  (or (contains? commands-giving-a-value m)
      (let [sig (or (builtin-method-signature base m argc {})
                    (lookup-class-method env base m argc))]
        (or (nil? sig) (contains? #{nil "Void"} (:return-type sig))))))

(declare function-value-effect)

(defn- target-call-effect
  "What call EXPR, on a target (check-target-call's CALL-INFO), may do."
  [env {:keys [target method args has-parens] :as expr}
   {:keys [base-type class-target current-class target-name]}]
  (let [n (count args)]
    (cond
      (and (map? target) (= :super (:type target)))
      (let [impls (set (for [x (program-classes env)
                             :when (and (not= x current-class)
                                        (try (class-subtype? env current-class x) (catch Exception _ false))
                                        (defines-routine? env x method))]
                         [:method x method]))]
        (if (seq impls) {:calls impls} unknown-effect))

      (and class-target (false? has-parens)) {}

      (and class-target has-parens
           (explicit-class-constructor-name+arity? env target-name method n))
      (constructor-effect env target-name method)

      (nil? base-type) unknown-effect

      (= "Function" base-type) (if (or (nil? method) (re-matches #"call\d*" method))
                                 (function-value-effect
                                  env (some->> (or target-name (ranges/bound-name target))
                                               (env-lookup-var env)
                                               (expand-type-aliases env))
                                  n)
                                 unknown-effect)

      (contains? value-receiver-types base-type)
      (if (or (builtin-method-signature base-type method n {})
              (lookup-class-method env base-type method n))
        (if (calls-back? env base-type method args) unknown-effect {})
        unknown-effect)

      (contains? collection-types base-type)
      (cond
        (calls-back? env base-type method args) unknown-effect
        (builtin-command? env base-type method n)
        (let [local (or target-name (ranges/bound-name target))]
          (cond-> {:changes #{(str "calls " method " on " (a-or-an base-type))}}
            ;; it orders its items with the comparator it may have been
            ;; made with
            (= "Min_Heap" base-type) (assoc :calls #{[:heap-comparators]})
            ;; one the routine made itself: no caller knows of it
            (and local (contains? *fresh-locals* local) (not (field-var? env local)))
            (assoc :local? true)))
        :else {})

      (contains? cursor-types base-type)
      (cond
        ;; the cursor an `across` makes, which nothing else can see
        (and target-name (str/starts-with? target-name "__across_c_")) {}
        (builtin-command? env base-type method n) {:changes #{(str "calls " method " on " (a-or-an base-type))}}
        :else {})

      (contains? outside-receiver-types base-type)
      {:outside #{(str "calls " method " on " (a-or-an base-type))}}

      (builtin-type? base-type) unknown-effect

      (or (lookup-class-field env base-type method)
          (lookup-class-constant env base-type method))
      {}

      :else (dispatch-effect env base-type method))))

(defn- check-general-target-call
  [env {:keys [method args has-parens from-pattern from-across] :as call}
   {:keys [base-type type-map current-class class-target target-type raw-target-type with-java?]}]
  (when-not (pure-receiver-types base-type)
    (note-impure! (str "calls " method " on a " base-type)))
  (let [class-def (env-lookup-class env base-type)]
    ;; Resolution order is what makes an override an override. The receiver's
    ;; own declaration must beat the universal "Any" protocol, or a class
    ;; redefining a protocol member is checked against the *protocol's*
    ;; signature instead of its own: `clone: M` was typed by Any's
    ;; `clone: Any`, so `m.clone.v` — the whole point of overriding it —
    ;; failed with "Undefined field: v" while the override itself ran
    ;; correctly at runtime. `to_string`/`equals` hid the bug because the
    ;; signature you would override them with matches Any's already.
    ;;
    ;; The receiver's *builtin* signature still comes first: for Task,
    ;; Channel, Cursor and friends that table is the authority, and it is
    ;; keyed on the real base type rather than a fallback.
    (if-let [method-sig (or (builtin-method-signature base-type method (count args) type-map)
                            (lookup-class-method env base-type method (count args) current-class)
                            (builtin-method-signature "Any" method (count args) type-map)
                            (java-extension-signature env base-type method (count args))
                            (root-extension-signature env base-type method (count args)))]
      (let [result (do
                     (when (:extension-fn method-sig)
                       (check-extension-call! env call method-sig base-type target-type))
                     (check-call-signature env method args method-sig
                                           (member-type-map env target-type type-map method-sig)
                                           :raw-type-map
                                           (when (and *refinement-sites* raw-target-type
                                                      (not (builtin-type? base-type)))
                                             (member-type-map
                                              env
                                              (normalize-type (expand-type-aliases-keeping-refinements env raw-target-type))
                                              {} method-sig))))]
        (record-method-call-site! env method-sig method (:target call) args)
        (record-stored-element-refinements! env base-type method args
                                            (or raw-target-type target-type)
                                            method-sig)
        result)
      (let [arg-types (mapv #(check-expression env %) args)]
        ;; A function has no features but the ones every value has (found
        ;; above): it is called. Typed Any
        ;; instead, `rest.map(f)` on a local `rest` holding a function was
        ;; reported only where its Any value was used ("Cannot assign Any"),
        ;; and compiled code then failed on the call itself.
        (when (and (= "Function" base-type) (not with-java?))
          (let [target (:target call)
                msg (str "`" method "` is not a feature of "
                         (if (string? target) (str "`" target "`, a function") "a function")
                         " of type " (display-type target-type)
                         ". A function is called"
                         (when (string? target) (str ": `" target "(...)`"))
                         ".")]
            (throw (ex-info msg {:error (type-error msg)}))))
        ;; A method not declared/inherited anywhere in the Nex chain may
        ;; still be a real, inherited (non-overridden) member of a Java
        ;; class this class `extends` (Phase 2, docs/proposals/
        ;; java-interop.md) — e.g. `t.start()` on a class inheriting
        ;; Thread. Tried after base-type's own reflection (the ordinary
        ;; "bare imported Java object" case) so neither shadows the other.
        (if-let [java-method-sig (or (reflected-java-method-signature env base-type method arg-types class-target)
                                     (when-let [super-name (class-java-superclass-name env base-type)]
                                       (reflected-java-method-signature env super-name method arg-types false)))]
          (check-call-signature env method args java-method-sig {} :arg-types arg-types)
          (if (false? has-parens)
            (if-let [field-member (lookup-class-field-member env base-type method current-class)]
              (resolve-generic-type (:field-type field-member)
                                    (member-type-map env target-type type-map field-member))
              (if with-java?
                "Any"
                (if (and class-def (not (:import class-def)))
                  (if-let [method-sig (lookup-class-method-any-arity env base-type method current-class)]
                    (throw (ex-info (str "Method " method " on " base-type
                                         " requires " (count (:params method-sig))
                                         " argument(s); zero-argument access is invalid")
                                    {:error (type-error
                                             (str "Method " method " on " base-type
                                                  " requires " (count (:params method-sig))
                                                  " argument(s); zero-argument access is invalid"))}))
                    (throw (ex-info (str "Undefined field: " method)
                                    {:error (type-error
                                             (undefined-field-message
                                              env base-type method current-class
                                              from-pattern))})))
                  "Any")))
            (if with-java?
              "Any"
              (if (and class-def (not (:import class-def)))
                (if-let [method-sig (and (not (and from-across (= "cursor" method)))
                                         (lookup-class-method-any-arity env base-type method current-class))]
                  (let [msg (str "Method " method " on " base-type
                                 " expects " (count (:params method-sig))
                                 " argument(s), got " (count args))]
                    (throw (ex-info msg {:error (type-error msg)})))
                  (let [field-member (lookup-class-field-member env base-type method current-class)
                        msg (cond
                              (and from-across (= "cursor" method))
                              (across-target-message base-type)

                              ;; `x.f()` where `f` is a field: the parentheses
                              ;; ask for a routine, and the plain "not a
                              ;; feature" message then suggests `f` itself.
                              field-member
                              (let [field-type (resolve-generic-type
                                                (:field-type field-member)
                                                (member-type-map env target-type type-map field-member))
                                    function? (types-compatible? env field-type "Function")]
                                (str "`" method "` is a field of " base-type
                                     " (of type " (display-type field-type) "), not a routine,"
                                     " so it cannot be called with parentheses."
                                     (if function?
                                       (str " To call the function it holds, bind it first:"
                                            " `let f := <obj>." method "` then `f(...)`.")
                                       (str " Write `<obj>." method "` without `()`."))))

                              :else
                              (undefined-field-message env base-type method current-class nil))]
                    (throw (ex-info msg {:error (type-error msg)}))))
                (let [msg (if (and from-across (= "cursor" method))
                            (across-target-message base-type)
                            (str "Method not found: " method))]
                  (if (and from-across (= "cursor" method))
                    (throw (ex-info msg {:error (type-error msg)}))
                    "Any"))))))))))

;; The explicit-class-name spelling of constructor delegation
;; (`Account.make(owner_name, opening)` from within SavingsAccount.make, or
;; same-class `Square.make(n, 1.0)` from within another of Square's own
;; constructors) shares its syntax with an ordinary explicit-class-qualified
;; feature-method call (`Account.deposit(amount)`, also valid, also checked
;; below), so it isn't split out until METHOD+arity actually resolves to a
;; constructor *somewhere* in TARGET-NAME's chain — exactly the shape
;; check-general-target-call's lookup-class-method falls back to otherwise,
;; with the exact same defect the check-super-call comment above describes
;; for `super`: it walks the whole chain looking for any matching-arity
;; entry, constructors included, so a class name that is neither
;; CURRENT-CLASS nor one of its ancestors (most often a plain mistake —
;; writing the current class's own name where the parent's was meant) still
;; resolves, passes type-checking, and only crashes lowering with an opaque,
;; unlocated internal error — lowering has no mechanism to call a
;; constructor through a receiver named after some other class in the chain.
(defn- explicit-class-constructor-name+arity?
  [env class-target-name method arity]
  (boolean (some #(and (= (:name %) method) (= (count (or (:params %) [])) arity))
                 (lookup-class-constructors env class-target-name))))

(defn- self-type-with-own-generic-params
  "CLASS-NAME as its own receiver type, generic parameters supplied to
   themselves -- `class Swapped [X, Y] inherit Pair[Y, X]` used from within
   Swapped's own body becomes {:base-type \"Swapped\" :type-args [\"X\" \"Y\"]}.
   That is exactly the shape build-member-generic-type-map needs to walk
   an ancestor's inherit-clause substitution (Pair[Y, X]) and bind the
   ancestor's own parameter names (A, B) to whatever this class's own
   constructor body actually has in scope (Y, X) -- a rename, reorder, or
   both. A non-generic class collapses to its bare name, an identity
   type-map's worth of information."
  [env class-name]
  (if-let [gparams (seq (:generic-params (env-lookup-class env class-name)))]
    {:base-type class-name :type-args (mapv #(type-name-string (:name %)) gparams)}
    class-name))

(defn- check-explicit-class-constructor-call
  [env {:keys [method args]} {:keys [target-name current-class]}]
  (if-let [ctor-def (class-own-constructor env target-name method (count args))]
    ;; TARGET-NAME must declare this constructor *directly* — class-own-
    ;; constructor doesn't walk ancestors, so an arity match found only
    ;; further up TARGET-NAME's own chain (inherited under a name that only
    ;; coincidentally matches METHOD) falls to the else branch below instead
    ;; of here, the same restriction check-super-call already applies to the
    ;; immediate super parent's own constructor.
    ;;
    ;; Same-class delegation (one of a class's own constructors calling
    ;; another) is a real, already-supported feature — but only spelled
    ;; `this.ctor(...)` (see constructor-delegation-calls below and
    ;; nex.lower/lower-call-stmt); nex.lower/lower-call-with-target's
    ;; constructor-delegation branch requires TARGET-NAME to be a *parent*
    ;; of the current class, so TARGET-NAME = CURRENT-CLASS itself still
    ;; type-checks fine under class-subtype? (which treats identity as
    ;; trivially "conforms") but has nowhere to go in lowering — the same
    ;; "typechecker permissive, lowering crashes" defect this whole function
    ;; exists to close, just for the self-reference case instead of an
    ;; unrelated one. Excluded explicitly, with a message pointing at the
    ;; spelling that actually works, rather than silently reopening it.
    (cond
      (= (class-name-identity env current-class) (class-name-identity env target-name))
      (let [msg (str target-name "." method "(...) cannot delegate to another of "
                     target-name "'s own constructors this way; use this." method
                     "(...) instead")]
        (throw (ex-info msg {:error (type-error msg)})))

      (class-subtype? env current-class target-name)
      (check-call-signature env method args
                            {:params (:params ctor-def) :return-type target-name}
                            (build-member-generic-type-map
                             env (self-type-with-own-generic-params env current-class) target-name))

      ;; Almost always a `create` left out: `Counter.make(1)` where
      ;; `create Counter.make(1)` was meant. Calling an ancestor's
      ;; constructor directly is only for a heir's constructor delegating to
      ;; it, so mention that rule only where it could apply — in a class.
      :else
      (let [call (str target-name "." method "("
                      (or (some->> args (map short-source) (#(when (every? some? %) %))
                                   (str/join ", "))
                          "...")
                      ")")
            article (if (re-find #"(?i)^[aeiou]" target-name) "an" "a")
            msg (str "`" call "` runs a constructor without creating an object. To create "
                     article " " target-name ", write `create " call "`."
                     (when (seq current-class)
                       (str " (Calling a constructor directly like this is only for a"
                            " constructor of a class that inherits from " target-name
                            ", and " current-class " does not.)")))]
        (throw (ex-info msg {:error (type-error msg)}))))
    (let [msg (str "Constructor not found: " target-name "." method " with "
                   (count args) " argument(s)")]
      (throw (ex-info msg {:error (type-error msg)})))))

(defn- check-ancestor-qualified-target!
  "`Ancestor.m(...)` runs ANCESTOR's version of m on this object, so it is
   meaningful only inside a proper descendant of ANCESTOR. From anywhere else
   there is no object to run it on: Nex has no static routines."
  [env {:keys [method]} {:keys [target-name current-class]}]
  (let [fail! (fn [msg] (throw (ex-info msg {:error (type-error msg)})))]
    (cond
      (nil? current-class)
      (fail! (str target-name "." method "(...) can only be called from inside a class that inherits "
                  target-name "; call it on an object instead"))

      (= (class-name-identity env current-class) (class-name-identity env target-name))
      (fail! (str target-name "." method "(...) names " current-class
                  " itself; call it as " method "(...) or this." method "(...)"))

      (not (class-subtype? env current-class target-name))
      (fail! (str target-name "." method "(...) is not reachable here: " target-name
                  " is not an ancestor of " current-class)))))

(defn- reject-ambiguous-target-member!
  "An unqualified use of a name the receiver's class inherits ambiguously
   (Definition §4.9): the bare target of `x.m()` written in such a class,
   and the member of `c.x`, `c.m()`, `C.K` or `C.make(...)`. An ancestor name
   whose class is not ambiguous itself (`A.x`) passes."
  [env {:keys [target method has-parens args]} call-info]
  (let [{:keys [class-target current-class base-type target-name]} call-info]
    (when (and target-name (not class-target) current-class
               (or (field-var? env target-name) (not (env-lookup-var env target-name))))
      (check-ambiguous-member! env current-class [:feature target-name 0]))
    (when (and method (not (and (map? target) (= :super (:type target)))))
      (let [n (count (or args []))
            cls (if class-target target-name base-type)
            k (if (and class-target has-parens
                       (explicit-class-constructor-name+arity? env target-name method n))
                [:create method n]
                [:feature method (if has-parens n 0)])]
        (when (string? cls)
          (check-ambiguous-member! env cls k))))))

(defn- check-target-call
  [env {:keys [target method has-parens] :as expr}]
  (let [call-info (resolve-call-target-info env expr)]
    (when *effects*
      (describe-call! expr (try (target-call-effect env expr call-info)
                                (catch Exception _ unknown-effect))))
    (reject-undefined-target! env expr call-info)
    (when (and *int-ops* (#{"abs" "char_at" "substring" "round" "floor" "ceiling" "truncate"} method))
      (let [t (try (expand-type-aliases env (:target-type call-info)) (catch Exception _ nil))]
        (cond
          (and (= "abs" method) (= "Integer" t))
          (.put ^java.util.IdentityHashMap *int-ops* expr :int)
          (and (#{"char_at" "substring"} method) (= "String" t))
          (.put ^java.util.IdentityHashMap *int-ops* expr :str)
          ;; a Real's conversion to an Integer, which may raise
          (and (#{"round" "floor" "ceiling" "truncate"} method) (= "Real" t))
          (.put ^java.util.IdentityHashMap *int-ops* expr :real))))
    (reject-unguarded-detachable-target! env expr call-info)
    (reject-ambiguous-target-member! env expr call-info)
    (when-not (:class-target call-info)
      (record-receiver-type! env expr (:base-type call-info)))
    (cond
      (and (map? target) (= :super (:type target)))
      (check-super-call env expr call-info)

      (:across-item-type call-info)
      (check-across-item-call env expr call-info)

      (and (:class-target call-info) (false? has-parens))
      (check-class-constant-access env expr call-info)

      (and (= (:base-type call-info) "Array") (= method "sort"))
      (check-array-sort-call env expr call-info)

      (and (= (:base-type call-info) "Function")
           (map? (:target-type call-info))
           (:return-type (:target-type call-info))
           ;; A nil method is the walker's shape for calling an expression's
           ;; result directly — `a(1)(2)(3)`: each call past the first has no
           ;; identifier to attach as `:method`, only a `:target` that is
           ;; itself the previous call (see :postfix's "Call on expression
           ;; result: (expr)(...)" case). That's exactly a callN invocation
           ;; on a Function-typed target, same as the explicit `f.call1(x)`
           ;; spelling below — just without the name.
           (or (nil? method) (re-matches #"call\d+" (str method))))
      (check-typed-function-call env expr call-info)

      (and (:class-target call-info) has-parens
           (explicit-class-constructor-name+arity? env (:target-name call-info) method (count (:args expr))))
      (check-explicit-class-constructor-call env expr call-info)

      (and (:class-target call-info) has-parens
           (not (:import (:class-target call-info)))
           (not (builtin-type? (:target-name call-info))))
      (do (check-ancestor-qualified-target! env expr call-info)
          (check-general-target-call env expr call-info))

      :else
      (check-general-target-call env expr call-info))))

;; ---------------------------------------------------------------------------
;; Built-in free-function call checking.
;;
;; Most built-ins share a few shapes: a fixed arity, an optional uniform or
;; positional argument-type constraint, and a fixed result type.  Those are
;; expressed as data in `builtin-call-checkers`; the handful of irregular
;; built-ins (variadic, optional args, generic result inference) get bespoke
;; checker functions.  Each checker is `(fn [env args] -> type)` and is
;; responsible for arity/type validation, raising the same errors the original
;; inline `cond` produced.
;; ---------------------------------------------------------------------------

(defn- builtin-arg-noun [n]
  (if (= n 1) "argument" "arguments"))

(defn- assert-builtin-arity!
  [name n args]
  (when (not= (count args) n)
    (throw (ex-info (str name " expects exactly " n " " (builtin-arg-noun n))
                    {:error (type-error
                             (str name " expects " n " " (builtin-arg-noun n)
                                  ", got " (count args)))}))))

(defn- builtin-nullary
  "Arity 0, no argument checks; returns `ret`."
  [name ret]
  (fn [_env args]
    (assert-builtin-arity! name 0 args)
    ret))

(defn- builtin-checked-args
  "Arity `n`; type-checks each argument with no type constraint; returns `ret`."
  [name n ret]
  (fn [env args]
    (assert-builtin-arity! name n args)
    (doseq [arg args] (check-expression env arg))
    ret))

(defn- builtin-single-arg
  "Arity 1; the argument's attachable type must equal `arg-type`; returns `ret`."
  [name arg-type ret]
  (fn [env args]
    (assert-builtin-arity! name 1 args)
    (let [t (check-expression env (first args))]
      (when-not (= (attachable-type t) (attachable-type arg-type))
        (throw (ex-info (str name " argument must be " arg-type)
                        {:error (type-error
                                 (str name " argument must be " arg-type
                                      ", got " (display-type t)))}))))
    ret))

(defn- builtin-uniform-args
  "Arity `n`; every argument's attachable type must equal `arg-type` (plural
   \"arguments\" wording); returns `ret`."
  [name n arg-type ret]
  (fn [env args]
    (assert-builtin-arity! name n args)
    (doseq [arg args]
      (let [t (check-expression env arg)]
        (when-not (= (attachable-type t) (attachable-type arg-type))
          (throw (ex-info (str name " arguments must be " arg-type)
                          {:error (type-error
                                   (str name " arguments must be " arg-type
                                        ", got " (display-type t)))})))))
    ret))

(def ^:private builtin-ordinals
  ["first" "second" "third" "fourth" "fifth" "sixth"])

(defn- builtin-positional-args
  "Arity (count arg-types); type-checks all arguments first, then validates each
   position's attachable type against `arg-types` using ordinal wording;
   returns `ret`."
  [name arg-types ret]
  (let [n (count arg-types)]
    (fn [env args]
      (assert-builtin-arity! name n args)
      (let [types (mapv #(check-expression env %) args)]
        (doseq [[i t expected] (map vector (range) types arg-types)]
          (when-not (= (attachable-type t) (attachable-type expected))
            (throw (ex-info (str name " " (nth builtin-ordinals i) " argument must be " expected)
                            {:error (type-error
                                     (str name " " (nth builtin-ordinals i)
                                          " argument must be " expected
                                          ", got " (display-type t)))})))))
      ret)))

(defn- check-builtin-print [env args]
  (doseq [arg args]
    (check-expression env arg))
  "Void")

(defn- check-builtin-sleep [env args]
  (assert-builtin-arity! "sleep" 1 args)
  (let [arg-type (check-expression env (first args))]
    (when (any-into-concrete-without-convert? env "Integer" arg-type)
      (throw-any-narrowing-error! "the sleep argument" "Integer"))
    (when-not (types-compatible? env arg-type "Integer")
      (throw (ex-info "sleep argument must be Integer"
                      {:error (type-error
                               (str "sleep argument must be Integer, got "
                                    (display-type arg-type)))}))))
  "Void")

(defn- check-builtin-type-is [env args]
  (assert-builtin-arity! "type_is" 2 args)
  (let [target-type-type (check-expression env (first args))]
    (when-not (= (attachable-type target-type-type) "String")
      (throw (ex-info "type_is first argument must be String"
                      {:error (type-error
                               (str "type_is first argument must be String, got "
                                    (display-type target-type-type)))}))))
  (check-expression env (second args))
  "Boolean")

(defn- check-builtin-await-all [env args]
  (assert-builtin-arity! "await_all" 1 args)
  (let [tasks-type (normalize-type (check-expression env (first args)))
        task-type (when (map? tasks-type)
                    (let [base-type (:base-type tasks-type)
                          type-args (or (:type-params tasks-type) (:type-args tasks-type))]
                      (when (= base-type "Array")
                        (first type-args))))]
    (when-not (and task-type
                   (= (if (map? (attachable-type task-type))
                        (:base-type (attachable-type task-type))
                        (attachable-type task-type))
                      "Task"))
      (throw (ex-info "await_all expects Array[Task[T]]"
                      {:error (type-error
                               (str "await_all expects Array[Task[T]], got "
                                    (display-type tasks-type)))})))
    {:base-type "Array"
     :type-params [(or (first (or (:type-params task-type) (:type-args task-type))) "Any")]}))

(defn- check-builtin-await-any [env args]
  (assert-builtin-arity! "await_any" 1 args)
  (let [tasks-type (normalize-type (check-expression env (first args)))
        task-type (when (map? tasks-type)
                    (let [base-type (:base-type tasks-type)
                          type-args (or (:type-params tasks-type) (:type-args tasks-type))]
                      (when (= base-type "Array")
                        (first type-args))))]
    (when-not (and task-type
                   (= (if (map? (attachable-type task-type))
                        (:base-type (attachable-type task-type))
                        (attachable-type task-type))
                      "Task"))
      (throw (ex-info "await_any expects Array[Task[T]]"
                      {:error (type-error
                               (str "await_any expects Array[Task[T]], got "
                                    (display-type tasks-type)))})))
    (or (first (or (:type-params task-type) (:type-args task-type)))
        "Any")))

(defn- check-builtin-http-get [env args]
  (when-not (or (= (count args) 1) (= (count args) 2))
    (throw (ex-info "http_get expects 1 or 2 arguments"
                    {:error (type-error
                             (str "http_get expects 1 or 2 arguments, got " (count args)))})))
  (let [url-type (check-expression env (first args))]
    (when-not (= (attachable-type url-type) "String")
      (throw (ex-info "http_get first argument must be String"
                      {:error (type-error
                               (str "http_get first argument must be String, got "
                                    (display-type url-type)))}))))
  (when (= (count args) 2)
    (let [timeout-type (check-expression env (second args))]
      (when-not (= (attachable-type timeout-type) "Integer")
        (throw (ex-info "http_get timeout argument must be Integer"
                        {:error (type-error
                                 (str "http_get timeout argument must be Integer, got "
                                      (display-type timeout-type)))})))))
  "Http_Response")

(defn- check-builtin-http-post [env args]
  (when-not (or (= (count args) 2) (= (count args) 3))
    (throw (ex-info "http_post expects 2 or 3 arguments"
                    {:error (type-error
                             (str "http_post expects 2 or 3 arguments, got " (count args)))})))
  (let [url-type (check-expression env (first args))
        body-type (check-expression env (second args))]
    (when-not (= (attachable-type url-type) "String")
      (throw (ex-info "http_post first argument must be String"
                      {:error (type-error
                               (str "http_post first argument must be String, got "
                                    (display-type url-type)))})))
    (when-not (= (attachable-type body-type) "String")
      (throw (ex-info "http_post second argument must be String"
                      {:error (type-error
                               (str "http_post second argument must be String, got "
                                    (display-type body-type)))}))))
  (when (= (count args) 3)
    (let [timeout-type (check-expression env (nth args 2))]
      (when-not (= (attachable-type timeout-type) "Integer")
        (throw (ex-info "http_post timeout argument must be Integer"
                        {:error (type-error
                                 (str "http_post timeout argument must be Integer, got "
                                      (display-type timeout-type)))})))))
  "Http_Response")

(defn- check-builtin-http-request [env args]
  (when-not (or (= (count args) 4) (= (count args) 5))
    (throw (ex-info "http_request expects 4 or 5 arguments"
                    {:error (type-error
                             (str "http_request expects 4 or 5 arguments, got " (count args)))})))
  (doseq [[i what] [[0 "method"] [1 "url"] [2 "body"]]]
    (let [t (check-expression env (nth args i))]
      (when-not (= (attachable-type t) "String")
        (throw (ex-info (str "http_request " what " argument must be String")
                        {:error (type-error
                                 (str "http_request " what " argument must be String, got "
                                      (display-type t)))})))))
  (let [t (check-expression env (nth args 3))]
    (when-not (and (map? t)
                   (= (:base-type t) "Map")
                   (= (mapv attachable-type (or (:type-params t) (:type-args t)))
                      ["String" "String"]))
      (throw (ex-info "http_request headers argument must be Map[String, String]"
                      {:error (type-error
                               (str "http_request headers argument must be Map[String, String], got "
                                    (display-type t)))}))))
  (when (= (count args) 5)
    (let [timeout-type (check-expression env (nth args 4))]
      (when-not (= (attachable-type timeout-type) "Integer")
        (throw (ex-info "http_request timeout argument must be Integer"
                        {:error (type-error
                                 (str "http_request timeout argument must be Integer, got "
                                      (display-type timeout-type)))})))))
  "Http_Response")

(defn- check-builtin-text-file-write [env args]
  (assert-builtin-arity! "__text_file_write" 2 args)
  (check-expression env (first args))
  (let [text-type (check-expression env (second args))]
    (when-not (= (attachable-type text-type) "String")
      (throw (ex-info "__text_file_write second argument must be String"
                      {:error (type-error
                               (str "__text_file_write second argument must be String, got "
                                    (display-type text-type)))}))))
  "Void")

(defn- check-builtin-binary-file-read [env args]
  (assert-builtin-arity! "__binary_file_read" 2 args)
  (check-expression env (first args))
  (let [count-type (check-expression env (second args))]
    (when-not (= (attachable-type count-type) "Integer")
      (throw (ex-info "__binary_file_read second argument must be Integer"
                      {:error (type-error
                               (str "__binary_file_read second argument must be Integer, got "
                                    (display-type count-type)))}))))
  {:base-type "Array" :type-params ["Byte"]})

(defn- check-builtin-binary-file-write [env args]
  (assert-builtin-arity! "__binary_file_write" 2 args)
  (check-expression env (first args))
  (let [bytes-type (normalize-type (check-expression env (second args)))]
    (when-not (and (map? bytes-type)
                   (= (:base-type bytes-type) "Array")
                   (= (first (or (:type-params bytes-type) (:type-args bytes-type))) "Byte"))
      (throw (ex-info "__binary_file_write second argument must be Array[Byte]"
                      {:error (type-error
                               (str "__binary_file_write second argument must be Array[Byte], got "
                                    (display-type bytes-type)))}))))
  "Void")

(defn- check-builtin-binary-file-seek [env args]
  (assert-builtin-arity! "__binary_file_seek" 2 args)
  (check-expression env (first args))
  (let [offset-type (check-expression env (second args))]
    (when-not (= (attachable-type offset-type) "Integer")
      (throw (ex-info "__binary_file_seek second argument must be Integer"
                      {:error (type-error
                               (str "__binary_file_seek second argument must be Integer, got "
                                    (display-type offset-type)))}))))
  "Void")

(defn- check-builtin-http-server-route
  "http_server_get/post/put/delete: (handle, path:String, handler:Function) -> Void."
  [name]
  (fn [env args]
    (assert-builtin-arity! name 3 args)
    (check-expression env (first args))
    (let [path-type (check-expression env (second args))
          handler-type (check-expression env (nth args 2))]
      (when-not (= (attachable-type path-type) "String")
        (throw (ex-info (str name " path argument must be String")
                        {:error (type-error
                                 (str name " path argument must be String, got "
                                      (display-type path-type)))})))
      (when (any-into-concrete-without-convert? env "Function" handler-type)
        (throw-any-narrowing-error! (str "the " name " handler argument") "Function"))
      (when-not (types-compatible? env handler-type "Function")
        (throw (ex-info (str name " handler argument must be Function")
                        {:error (type-error
                                 (str name " handler argument must be Function, got "
                                      (display-type handler-type)))}))))
    "Void"))

(def ^:private foreign-statement-hints
  "Words from other languages that a beginner writes as if they were Nex, and
   what to write instead. They parse as calls of an unknown function, so the
   plain message would be \"Undefined function: while\"."
  {"return" (str "Nex has no `return`: a routine returns whatever `result` holds when it"
                 " ends, so write `result := ...` instead.")
   "while" (str "Nex has no `while` loop. Write `from ... until <stop condition> do ... end`;"
                " `until` takes the condition for stopping, the opposite of `while`'s.")
   "for" (str "Nex has no `for` loop. To go through a collection, write"
              " `across <collection> as <item> do ... end`; to count, write"
              " `from let i := 0 until i >= n do ... i := i + 1 end`.")
   "println" "Nex prints with `print(...)`, which ends the line itself."
   "printf" "Nex prints with `print(...)`; build the text with `+`, as in `print(\"n = \" + n)`."
   "puts" "Nex prints with `print(...)`."
   "echo" "Nex prints with `print(...)`."})

(defn- unknown-call-message
  "The error for a call of METHOD, which names nothing: PREFIX and the name,
   or, for a word carried over from another language, what Nex writes instead."
  [prefix method]
  (or (get foreign-statement-hints method)
      (str prefix method)))

(def ^:private builtin-call-checkers
  {"print"   check-builtin-print
   "println" check-builtin-print
   "sleep"   check-builtin-sleep
   "hint_spin"    (builtin-nullary "hint_spin" "Void")
   "exit"    (builtin-single-arg "exit" "Integer" "Void")
   "random_real"  (builtin-nullary "random_real" "Real")
   "__datetime_now" (builtin-nullary "__datetime_now" "Integer")
   "type_of"  (builtin-checked-args "type_of" 1 "String")
   "type_is"  check-builtin-type-is
   "await_all" check-builtin-await-all
   "await_any" check-builtin-await-any

   ;; regex
   "__regex_validate" (builtin-uniform-args "__regex_validate" 2 "String" "Boolean")
   "__regex_matches"  (builtin-uniform-args "__regex_matches" 3 "String" "Boolean")
   "__regex_find"     (builtin-uniform-args "__regex_find" 3 "String" {:base-type "String" :detachable true})
   "__regex_find_all" (builtin-uniform-args "__regex_find_all" 3 "String" {:base-type "Array" :type-args ["String"]})
   "__regex_replace"  (builtin-uniform-args "__regex_replace" 4 "String" "String")
   "__regex_split"    (builtin-uniform-args "__regex_split" 3 "String" {:base-type "Array" :type-args ["String"]})

   ;; datetime
   "__datetime_from_epoch_millis" (builtin-single-arg "__datetime_from_epoch_millis" "Integer" "Integer")
   "__datetime_parse_iso"  (builtin-single-arg "__datetime_parse_iso" "String" "Integer")
   "__datetime_make"       (builtin-uniform-args "__datetime_make" 6 "Integer" "Integer")
   "__datetime_year"       (builtin-single-arg "__datetime_year" "Integer" "Integer")
   "__datetime_month"      (builtin-single-arg "__datetime_month" "Integer" "Integer")
   "__datetime_day"        (builtin-single-arg "__datetime_day" "Integer" "Integer")
   "__datetime_weekday"    (builtin-single-arg "__datetime_weekday" "Integer" "Integer")
   "__datetime_day_of_year" (builtin-single-arg "__datetime_day_of_year" "Integer" "Integer")
   "__datetime_hour"       (builtin-single-arg "__datetime_hour" "Integer" "Integer")
   "__datetime_minute"     (builtin-single-arg "__datetime_minute" "Integer" "Integer")
   "__datetime_second"     (builtin-single-arg "__datetime_second" "Integer" "Integer")
   "__datetime_epoch_millis" (builtin-single-arg "__datetime_epoch_millis" "Integer" "Integer")
   "__datetime_add_millis"  (builtin-uniform-args "__datetime_add_millis" 2 "Integer" "Integer")
   "__datetime_diff_millis" (builtin-uniform-args "__datetime_diff_millis" 2 "Integer" "Integer")
   "__datetime_truncate_to_day"  (builtin-single-arg "__datetime_truncate_to_day" "Integer" "Integer")
   "__datetime_truncate_to_hour" (builtin-single-arg "__datetime_truncate_to_hour" "Integer" "Integer")
   "__datetime_format_iso" (builtin-single-arg "__datetime_format_iso" "Integer" "String")

   ;; path
   "__path_exists"       (builtin-single-arg "__path_exists" "String" "Boolean")
   "__path_is_file"      (builtin-single-arg "__path_is_file" "String" "Boolean")
   "__path_is_directory" (builtin-single-arg "__path_is_directory" "String" "Boolean")
   "__path_name"         (builtin-single-arg "__path_name" "String" "String")
   "__path_extension"    (builtin-single-arg "__path_extension" "String" "String")
   "__path_name_without_extension" (builtin-single-arg "__path_name_without_extension" "String" "String")
   "__path_absolute"     (builtin-single-arg "__path_absolute" "String" "String")
   "__path_normalize"    (builtin-single-arg "__path_normalize" "String" "String")
   "__path_size"         (builtin-single-arg "__path_size" "String" "Integer")
   "__path_modified_time" (builtin-single-arg "__path_modified_time" "String" "Integer")
   "__path_parent"       (builtin-single-arg "__path_parent" "String" {:base-type "String" :detachable true})
   "__path_child"        (builtin-positional-args "__path_child" ["String" "String"] "String")
   "__path_create_file"  (builtin-single-arg "__path_create_file" "String" "Void")
   "__path_create_directory"   (builtin-single-arg "__path_create_directory" "String" "Void")
   "__path_create_directories" (builtin-single-arg "__path_create_directories" "String" "Void")
   "__path_delete"       (builtin-single-arg "__path_delete" "String" "Void")
   "__path_delete_tree"  (builtin-single-arg "__path_delete_tree" "String" "Void")
   "__path_copy"         (builtin-positional-args "__path_copy" ["String" "String"] "Void")
   "__path_move"         (builtin-positional-args "__path_move" ["String" "String"] "Void")
   "__path_read_text"    (builtin-single-arg "__path_read_text" "String" "String")
   "__path_write_text"   (builtin-positional-args "__path_write_text" ["String" "String"] "Void")
   "__path_append_text"  (builtin-positional-args "__path_append_text" ["String" "String"] "Void")
   "__path_list"         (builtin-single-arg "__path_list" "String" {:base-type "Array" :type-params ["String"]})

   ;; text files
   "__text_file_open_read"   (builtin-single-arg "__text_file_open_read" "String" "Any")
   "__text_file_open_write"  (builtin-single-arg "__text_file_open_write" "String" "Any")
   "__text_file_open_append" (builtin-single-arg "__text_file_open_append" "String" "Any")
   "__text_file_read_line"   (builtin-checked-args "__text_file_read_line" 1 {:base-type "String" :detachable true})
   "__text_file_write"       check-builtin-text-file-write
   "__text_file_close"       (builtin-checked-args "__text_file_close" 1 "Void")

   ;; binary files
   "__binary_file_open_read"   (builtin-single-arg "__binary_file_open_read" "String" "Any")
   "__binary_file_open_write"  (builtin-single-arg "__binary_file_open_write" "String" "Any")
   "__binary_file_open_append" (builtin-single-arg "__binary_file_open_append" "String" "Any")
   "__binary_file_read_all"    (builtin-checked-args "__binary_file_read_all" 1
                                                   {:base-type "Array" :type-params ["Byte"]})
   "__binary_file_read"        check-builtin-binary-file-read
   "__binary_file_write"       check-builtin-binary-file-write
   "__binary_file_position"    (builtin-checked-args "__binary_file_position" 1 "Integer")
   "__binary_file_seek"        check-builtin-binary-file-seek
   "__binary_file_close"       (builtin-checked-args "__binary_file_close" 1 "Void")

   ;; Byte_Array (lib/data/byte_array.nex): a real Java byte[] behind an opaque handle
   "__byte_array_make" (builtin-checked-args "__byte_array_make" 1 "Any")
   "__byte_array_from_array" (builtin-checked-args "__byte_array_from_array" 1 "Any")
   "__byte_array_from_java" (builtin-checked-args "__byte_array_from_java" 1 "Any")
   "__byte_array_length" (builtin-checked-args "__byte_array_length" 1 "Integer")
   "__byte_array_get" (builtin-checked-args "__byte_array_get" 2 "Byte")
   "__byte_array_set" (builtin-checked-args "__byte_array_set" 3 "Void")
   "__byte_array_slice" (builtin-checked-args "__byte_array_slice" 3 "Any")
   "__byte_array_to_array" (builtin-checked-args "__byte_array_to_array" 1 {:base-type "Array" :type-params ["Byte"]})
   "__byte_array_equals" (builtin-checked-args "__byte_array_equals" 2 "Boolean")
   "__byte_array_hash" (builtin-checked-args "__byte_array_hash" 1 "Integer")
   "__byte_array_fill" (builtin-checked-args "__byte_array_fill" 2 "Void")
   "__byte_array_concat" (builtin-checked-args "__byte_array_concat" 2 "Any")
   "__byte_array_copy_into" (builtin-checked-args "__byte_array_copy_into" 3 "Void")
   "__byte_array_index_of" (builtin-checked-args "__byte_array_index_of" 2 "Integer")
   "__byte_array_compare" (builtin-checked-args "__byte_array_compare" 2 "Integer")
   "__byte_array_to_hex" (builtin-checked-args "__byte_array_to_hex" 1 "String")
   "__byte_array_to_utf8" (builtin-checked-args "__byte_array_to_utf8" 1 "String")

   ;; http client / json
   "http_get"  check-builtin-http-get
   "http_post" check-builtin-http-post
   "http_request" check-builtin-http-request
   "json_parse"     (builtin-single-arg "json_parse" "String" "Any")
   "json_parse_lenient" (builtin-single-arg "json_parse_lenient" "String" "Any")
   "json_stringify" (builtin-checked-args "json_stringify" 1 "String")

   ;; http server
   "http_server_create" (builtin-single-arg "http_server_create" "Integer" "Any")
   "http_server_get"    (check-builtin-http-server-route "http_server_get")
   "http_server_post"   (check-builtin-http-server-route "http_server_post")
   "http_server_put"    (check-builtin-http-server-route "http_server_put")
   "http_server_delete" (check-builtin-http-server-route "http_server_delete")
   "http_server_start"  (builtin-checked-args "http_server_start" 1 "Integer")
   "http_server_stop"   (builtin-checked-args "http_server_stop" 1 "Void")
   "http_server_is_running" (builtin-checked-args "http_server_is_running" 1 "Boolean")})

(defn- env-call-method-arities
  "Collect the arities at which `class-name` directly defines `callN` methods,
   walking the env parent chain (mirrors how env-lookup-method resolves). Used to
   turn an unmatched `callN` lookup into a clear function-arity error rather than
   an opaque \"Method not found: callN\"."
  [env class-name]
  (loop [e env
         acc #{}]
    (if e
      (recur (:parent e)
             (into acc
                   (mapcat (fn [[mname arities]]
                             (when (re-matches #"call\d+" (str mname))
                               (keys arities)))
                           (get @(:methods e) class-name))))
      (sort acc))))

(defn- check-function-object-call
  "A bare `f(args)` where `f` is a variable holding a callable — a Function
   value or a by-reference free function. Resolves the right `callN`, prefers
   the variable's own declared signature over the generic Any-typed one,
   infers and constraint-checks any generic bindings from the arguments, and
   returns the (generic-resolved) return type."
  [env method args var-type]
  (let [base-type (if (map? var-type) (:base-type var-type) var-type)
        call-name (str "call" (count args))
        method-sig (env-lookup-method env base-type call-name (count args))
        class-def (env-lookup-class env base-type)]
    ;; Call syntax `f(args)` is for Function values only. A class that merely
    ;; defines a `callN` method, without inheriting Function, is not callable
    ;; this way, matching types-compatible?, which also refuses it as a
    ;; Function value.
    (when (and class-def
               (string? base-type)
               (not (class-subtype? env base-type "Function")))
      (let [msg (str "`" method "` is a " base-type
                     ", which is not callable; a class must inherit Function"
                     " to be called like a function")]
        (throw (ex-info msg {:error (type-error msg)}))))
    (when-not method-sig
      (let [call-arities (env-call-method-arities env base-type)]
        (if (= 1 (count call-arities))
              ;; A free function (or single-arity callable) invoked at the wrong
              ;; arity: report the function and the counts instead of `callN`.
          (let [expected (first call-arities)
                given (count args)
                msg (str "Function `" method "` takes " expected
                         (if (= 1 expected) " argument" " arguments")
                         ", " (when (< given expected) "only ") given " given")]
            (throw (ex-info msg {:error (type-error msg)})))
          (throw (ex-info (str "Method not found: " call-name)
                          {:error (type-error
                                   (str "Method not found: " call-name))})))))
    (let [generic-names (set (concat (map :name (:generic-params class-def))
                                         ;; A Function-typed variable holding an
                                         ;; anonymous function declared with its own
                                         ;; type params (`fn[T](x: T): T`) carries
                                         ;; those directly (see
                                         ;; check-expr-anonymous-function) rather
                                         ;; than through base-type's class-def --
                                         ;; "Function" itself has none -- so they
                                         ;; must be unioned in here too, or T below
                                         ;; is never recognized as inferable and
                                         ;; every call reports it as unresolved.
                                     (map :name (:generic-params var-type))))
          ;; A `fn` literal with omitted types is checked last, once the
          ;; other arguments have bound the generic parameters its expected
          ;; type may mention (see check-arg-in-context).
          pre-arg-types (mapv #(when-not (lambda-awaiting-types? %) (check-expression env %)) args)
              ;; A Function-typed variable carries its own declared signature
              ;; (e.g. `Function(Dog): String`), which is more specific than
              ;; the generic call<N> method registered by
              ;; register-function-call-methods! (Any-typed params, used only
              ;; so *some* callN resolves for arbitrary arity). Prefer the
              ;; variable's own param types here so call-site arguments are
              ;; checked against the declared signature instead of Any.
          effective-params (if (and (map? var-type)
                                    (= "Function" (:base-type var-type))
                                    (:param-types var-type))
                             (:param-types var-type)
                             (:params method-sig))
          inferred-type-map (try
                              (reduce (fn [acc [arg-type param]]
                                        (if (nil? arg-type)
                                          acc
                                          (merge-inferred-generic-bindings
                                           env
                                           acc
                                           (infer-generic-type-map-from-arg
                                            env generic-names (:type param) arg-type))))
                                      {}
                                      (map vector pre-arg-types effective-params))
                              (catch clojure.lang.ExceptionInfo e
                                (throw (with-raw-generic-conflict-hint
                                        env e (mapv #(or % "Any") pre-arg-types) args))))
          ;; Type arguments written at the call (`total_area[Circle](xs)`)
          ;; fix the binding: an argument must then conform to the
          ;; instantiated parameter, not re-bind it. Without them,
          ;; build-generic-type-map defaults every parameter to Any and the
          ;; bindings inferred from the arguments take over.
          ;; A $Unknown placeholder is not a written argument, so it must not
          ;; displace an inferred binding with build-generic-type-map's Any.
          explicit-type-map (when (map? var-type)
                              (let [written (or (:type-args var-type) (:type-params var-type))]
                                (when (seq written)
                                  (into {}
                                        (keep (fn [[param arg]]
                                                (when (and arg (not= arg unknown-type-arg))
                                                  [(:name param) arg])))
                                        (map vector
                                             (:generic-params
                                              (env-lookup-class env (:base-type var-type)))
                                             written)))))
          type-map (merge (build-generic-type-map env var-type)
                          inferred-type-map
                          explicit-type-map)
          ;; Only what was inferred or written, not build-generic-type-map's
          ;; Any defaults: a generic still unbound must stay open in a `fn`
          ;; literal's expected type, for its result to bind it.
          bound-type-map (merge inferred-type-map explicit-type-map)
          arg-types (mapv (fn [arg pre param]
                            (or pre
                                (check-arg-in-context
                                 env arg (some-> (:type param) (resolve-generic-type bound-type-map)))))
                          args pre-arg-types (concat effective-params (repeat nil)))
          ;; ... and what those `fn` literals turned out to return binds the
          ;; generic parameters only their result types mention (`U`).
          type-map (merge (reduce (fn [acc [pre arg-type param]]
                                    (if (or pre (nil? param))
                                      acc
                                      (merge-inferred-generic-bindings
                                       env acc
                                       (infer-generic-type-map-from-arg
                                        env generic-names (:type param) arg-type))))
                                  {}
                                  (map vector pre-arg-types arg-types effective-params))
                          ;; above the Any defaults, below what the other
                          ;; arguments inferred and what was written
                          inferred-type-map
                          explicit-type-map)
          type-map (merge (build-generic-type-map env var-type) type-map)]
          ;; An inferred binding must itself satisfy its generic parameter's
          ;; own declared constraint (`[G -> Animal]`) -- validate-generic-args
          ;; already does this for an EXPLICIT type argument (`Box[Dog]`), but
          ;; nothing did for a binding inferred from a call's own arguments
          ;; (`describe(42)` against `describe[G -> Animal](x: G)` type-checked
          ;; with G bound to Integer, which doesn't satisfy Animal).
      (doseq [{:keys [name constraint]} (concat (:generic-params class-def) (:generic-params var-type))
              :when constraint
              :let [gname (type-name-string name)
                    constraint (type-name-string constraint)
                    bound (get type-map gname)]
              :when bound]
        (when-not (types-compatible? env bound constraint)
          (throw (ex-info (str "Argument type " (display-type bound)
                               " does not satisfy constraint " constraint
                               " for generic parameter " gname)
                          {:error (type-error
                                   (str "Argument type " (display-type bound)
                                        " does not satisfy constraint " constraint
                                        " for generic parameter " gname))}))))
      (when (not= (count args) (count effective-params))
        (throw (ex-info (str "Method " call-name " expects " (count effective-params)
                             " arguments, got " (count args))
                        {:error (type-error
                                 (str "Method " call-name " expects " (count effective-params)
                                      " arguments, got " (count args)))})))
      (record-argument-refinements! env args effective-params arg-types type-map nil)
      (doseq [[arg-type param arg] (map vector arg-types effective-params args)]
        (let [param-type (resolve-generic-type (:type param) type-map)]
          (when (and (is-generic-type-param? env param-type)
                     (not (contains? type-map param-type))
                       ;; Calling a Function(T)-typed *parameter* from inside
                       ;; the very generic scope that binds T (`each[T](a:
                       ;; Array[T], f: Function(T): T) do ... f(elem) ... end`,
                       ;; elem: T) needs no instantiation at all -- the
                       ;; argument already IS that scope's T, not some
                       ;; concrete type standing in for it. Only an argument
                       ;; whose type actually differs from the declared
                       ;; (still-unresolved) param type represents a real,
                       ;; failed inference.
                     (not= arg-type param-type))
            (throw (ex-info (str "Could not infer generic type parameter " param-type
                                 " for function " method)
                            {:error (type-error
                                     (str "Could not infer generic type parameter "
                                          param-type
                                          " for function "
                                          method))})))
          (when (any-into-concrete-without-convert? env param-type arg-type)
            (throw-any-narrowing-error! (str "parameter of " method) param-type))
          (when-not (types-compatible? env arg-type param-type)
            (throw (ex-info (str "Argument type mismatch for method " call-name)
                            {:error (type-error
                                     (argument-mismatch-message env (:name param) method
                                                                arg-type param-type arg))})))))
      ;; A free function's class holds the function as its callN, marked
      ;; with :function-name; any other Function value's contract is unknown.
      (if-let [fn-member (when class-def
                           (some #(when (and (= :method (:type %))
                                             (= call-name (:name %))
                                             (:function-name %))
                                    %)
                                 (feature-members class-def)))]
        (do (note-function-call! (:function-name fn-member))
            (check-constant-arguments! env (:function-name fn-member) :function
                                       (:require fn-member) (:params fn-member) args))
        (note-impure! (str "calls the function value " method)))
          ;; A Function value carrying an explicit signature knows its own return
          ;; type; prefer it over the generic callN result (which is Any). Still
          ;; resolve it through type-map: when that signature is itself generic
          ;; (`let id := fn[T](x: T): T ...`), the raw declared return type is
          ;; the unbound "T", not this call's actual inferred type -- without
          ;; this, `let y: Integer := id(10)` reported the call's type as the
          ;; literal name "T" instead of the "Integer" this call resolved it to.
      (if (and (map? var-type)
               (= "Function" (:base-type var-type))
               (:return-type var-type))
        (resolve-generic-type (:return-type var-type) type-map)
            ;; Coalesce a missing :return-type to "Void" — see
            ;; check-call-signature's identical fix for why a bare nil here
            ;; would slip past check-expression's Void-as-value guard.
        (or (resolve-generic-type (:return-type method-sig) type-map) "Void")))))

(defn- anonymous-function-class-name?
  "Whether NAME is a synthesized closure-wrapper class — `fn(...) do ... end`
   literals compile to `AnonymousFunction_N` (nex.walker's next-fn-id
   counter; see nex.repl's identically-named check). Distinguishes a
   genuine named `function`/method body (part of the readable-globals
   \"static world\", §7) from a closure literal's own body, which stays on
   ordinary sequential-let/shadow-guarded resolution instead — see
   check-bare-name-call's global fallback for why that distinction matters."
  [^String name]
  (.startsWith name "AnonymousFunction_"))

(defn- bare-constructor-call?
  "Whether a bare `name(args)` in CLASS-NAME names one of its constructors
   (its own or inherited) and no routine. The lookup that resolves bare
   calls also finds constructors, so `make(0)` passed the checker, but
   neither backend runs a constructor called that way: delegation is
   spelled `this.make(0)`."
  [env class-name method arity]
  (letfn [(routine? [cn visited]
            (when-let [class-def (and (not (contains? visited cn))
                                      (env-lookup-class env cn))]
              (or (some #(and (= :method (:type %))
                              (= method (:name %))
                              (= arity (count (or (:params %) []))))
                        (feature-members class-def))
                  (some #(routine? (:parent %) (conj visited cn))
                        (:parents class-def)))))]
    (and (some #(and (= method (:name %))
                     (= arity (count (or (:params %) []))))
               (lookup-class-constructors env class-name))
         (not (routine? class-name #{}))
         (not (env-lookup-global env method)))))

(defn- check-bare-name-call
  "A bare `f(args)` that is neither a builtin nor a known callable variable:
   an implicit-`this` method call inside a class body, a readable top-level
   global holding a callable (§7 — e.g. `let sort: Sort := selection` called
   as `sort(a)` from inside a function body, where `sort` never reaches
   :vars), else an error.

   The global fallback is withheld inside a closure literal's own body
   (anonymous-function-class-name?): a `let`-bound closure sibling calling
   another by name is resolved by register-closure-let-signatures!'s own
   pre-registration into :vars, which deliberately excludes a name shadowed
   elsewhere (see shadowed-closure-let-names) so a genuine forward
   reference is cleanly rejected rather than silently misresolved. Since
   the closure's OWN name is also, incidentally, a top-level global,
   falling further back to env-lookup-global here would defeat that
   exclusion — resolving the very reference the shadow guard exists to
   reject, just through a different, unguarded path."
  [env method args]
  (when-let [current-class (env-lookup-var env "__current_class__")]
    (when (bare-constructor-call? env current-class method (count args))
      (let [msg (str "`" method "` is a constructor, and a constructor is not called"
                     " by its bare name. Another constructor of the class can delegate"
                     " to it with `this." method "(...)`.")]
        (throw (ex-info msg {:error (type-error msg)})))))
  (if-let [current-class (env-lookup-var env "__current_class__")]
    (if-let [method-sig (lookup-class-method env current-class method (count args) current-class)]
      ;; A bare call to an INHERITED generic method used to check each
      ;; argument straight against method-sig's own :params/:return-type —
      ;; the raw types the *declaring* class wrote them in (e.g. `X`,
      ;; `Y`), never resolved to what the current class's own generic
      ;; arguments actually instantiate them to (`P`, `Q` in `Same[P, Q]
      ;; inherit Base[P, Q]`), even though the explicit `this.method(...)`
      ;; spelling of the identical call already resolves this correctly via
      ;; build-member-generic-type-map. check-call-signature is that same,
      ;; already-correct shared helper; this now builds the same type-map
      ;; (self-type-with-own-generic-params, exactly as the explicit-target
      ;; path does) and delegates to it instead of re-checking by hand.
      (let [t (check-call-signature env method args method-sig
                                    (build-member-generic-type-map
                                     env (self-type-with-own-generic-params env current-class)
                                     (:declaring-class method-sig)))]
        (record-method-call-site! env method-sig method nil args)
        t)
      (if-let [global-type (and (not (anonymous-function-class-name? current-class))
                                (expand-type-aliases env (env-lookup-global env method)))]
        (check-function-object-call env method args global-type)
        (do
          (doseq [arg args] (check-expression env arg))
          (let [msg (unknown-call-message "Undefined function or method: " method)]
            (throw (ex-info msg {:error (type-error msg)}))))))
    (if-let [global-type (expand-type-aliases env (env-lookup-global env method))]
      (check-function-object-call env method args global-type)
      (do
        (doseq [arg args] (check-expression env arg))
        (let [msg (unknown-call-message "Undefined function: " method)]
          (throw (ex-info msg {:error (type-error msg)})))))))

(defn- function-value-effect
  "What a call of a function value of type T (nil when not known), with N
   arguments, may do: anything, as far as the type checker tells; for
   nex.prove, :function-value, its arity and the kinds of the parameters of
   its type, nil where not known, so that it can unite what every `fn`
   literal and function that fits may change."
  [env t n]
  (assoc unknown-effect :function-value
         {:arity n
          :params (when (and (map? t) (= n (count (:param-types t))))
                    (mapv #(prove-kind env (:type %)) (:param-types t)))}))

(defn- bare-call-effect
  "What call EXPR, of a bare name, may do."
  [env {:keys [method args has-parens]}]
  (let [n (count args)
        current-class (env-lookup-var env "__current_class__")]
    (cond
      (contains? builtin-call-checkers method)
      (cond
        (str/starts-with? method "__byte_array_") unknown-effect
        (or (effect-builtins method)
            (some #(str/starts-with? method %) effect-builtin-prefixes))
        {:outside #{(str "calls " method)}}
        (function-args-run-elsewhere? env args) unknown-effect
        :else {})

      (and current-class (lookup-class-method env current-class method n current-class))
      (dispatch-effect env current-class method)

      (and (false? has-parens) (empty? args)
           (or (env-lookup-var env method) (env-lookup-global env method)))
      {}

      (free-function-call? env method n) {:calls #{[:function method]}}

      ;; a function value's: any `fn` literal's or function's that fits,
      ;; which nex.prove unites
      (function-type? (some->> (or (env-lookup-var env method) (env-lookup-global env method))
                               (expand-type-aliases env)))
      (function-value-effect env (some->> (or (env-lookup-var env method) (env-lookup-global env method))
                                          (expand-type-aliases env))
                             n)

      :else unknown-effect)))

(defn check-call
  "Check the type of a method call"
  [env {:keys [target method args has-parens explicit-generic-args] :as expr}]
  (when (and *effects* (nil? target))
    (describe-call! expr (try (bare-call-effect env expr)
                              (catch Exception _ unknown-effect))))
  (cond
    (and (map? target) (= :create (:type target)) (nil? method))
    (if (nil? (:constructor target))
      (throw (invalid-bare-create-call-error (:class-name target)))
      (do (describe-call! expr (constructor-effect env (:class-name target) (:constructor target)))
          (check-create env (assoc target :args args))))

    target
    (check-target-call env expr)

    :else
    ;; A bare call to a name interned from more than one file — reject it here,
    ;; before either the builtin-checker or env-lookup-var lookup below would
    ;; silently resolve to whichever fn-def happened to register last (see
    ;; check-program's function-variable registration loop). A builtin name is
    ;; never in :ambiguous-functions (only interned user fn-defs populate it),
    ;; so this can't misfire there.
    (do
      (when-let [qualified-names (get @(:ambiguous-functions (env-root env)) method)]
        (throw (ambiguous-function-reference-error method qualified-names)))
      (if-let [checker (get builtin-call-checkers method)]
        (do (when (or (effect-builtins method)
                      (some #(str/starts-with? method %) effect-builtin-prefixes))
              (note-impure! (str "calls " method)))
            (checker env args))
        (let [current-class (env-lookup-var env "__current_class__")]
          (cond
            (and current-class
                 (lookup-class-method env current-class method (count args) current-class))
            ;; An own method of the enclosing class, matched by name+arity,
            ;; takes priority over a same-named readable global (§7) — a free
            ;; `function` is registered as a :var reachable from anywhere in
            ;; the static world (check-program's function-variable
            ;; registration loop), so without this check the env-lookup-var
            ;; branch below would resolve a bare self-call to the unrelated
            ;; global instead of the class's own method (e.g. a private
            ;; helper shadowed by a same-named top-level function), tripping
            ;; check-function-object-call's arity check against the wrong
            ;; signature. check-bare-name-call re-derives this same
            ;; current-class/method-sig pair to actually perform the call.
            (do (check-ambiguous-member! env current-class [:feature method (count args)])
                (check-bare-name-call env method args))

            ;; A bare name standing alone as a statement arrives here as a
            ;; paren-less call (see nex.walker/statement-position-node), but a
            ;; variable or function value named without parentheses is that
            ;; value, not a call of it — both backends evaluate it so (the
            ;; interpreter's eval-call-without-target, the lowering's
            ;; lower-call-expr). Type it the same way, or an implicit-result
            ;; tail `do k end` on an Integer `k` fails as "Method not found:
            ;; call0", and `do f end` on a Function `f` checks as f's return
            ;; type while the routine really returns f.
            (and (false? has-parens)
                 (empty? args)
                 (or (env-lookup-var env method)
                     (and current-class
                          (not (anonymous-function-class-name? current-class))
                          (env-lookup-global env method))))
            (check-identifier env {:type :identifier
                                   :name method
                                   :explicit-generic-args explicit-generic-args})

            :else
            (if-let [var-type (when-let [vt (env-lookup-var env method)]
                                (expand-type-aliases
                                 env (resolve-explicit-generic-args env vt explicit-generic-args)))]
              (check-function-object-call env method args var-type)
              (check-bare-name-call env method args))))))))

(defn- check-create-array
  [env {:keys [generic-args constructor args]}]
  (let [target-type (if (seq generic-args)
                      (do
                        (validate-generic-args env "Array" generic-args)
                        {:base-type "Array" :type-args generic-args})
                      "Array")]
    (cond
      (nil? constructor)
      (do
        (when (seq args)
          (throw (ex-info "create Array expects no arguments"
                          {:error (type-error "create Array expects no arguments")})))
        target-type)

      (= constructor "filled")
      (do
        (when-not (= 2 (count args))
          (throw (ex-info "Array.filled expects 2 arguments"
                          {:error (type-error "Array.filled expects exactly 2 arguments")})))
        (let [size-type (check-expression env (first args))
              value-type (check-expression env (second args))
              elem-type (or (first generic-args) value-type)]
          (when (any-into-concrete-without-convert? env "Integer" size-type)
            (throw-any-narrowing-error! "the Array.filled size argument" "Integer"))
          (when-not (types-compatible? env size-type "Integer")
            (throw (ex-info "Array.filled requires Integer size"
                            {:error (type-error
                                     (str "Array.filled expects Integer size, got "
                                          (display-type size-type)))})))
          (when (any-into-concrete-without-convert? env elem-type value-type)
            (throw-any-narrowing-error! "the Array.filled value argument" elem-type))
          (when-not (types-compatible? env value-type elem-type)
            (throw (ex-info "Array.filled value type mismatch"
                            {:error (type-error
                                     (str "Array.filled expects "
                                          (display-type elem-type)
                                          " value, got "
                                          (display-type value-type)))})))
          {:base-type "Array" :type-args [elem-type]}))

      :else
      (throw (ex-info (str "Constructor not found: Array." constructor)
                      {:error (type-error (str "Constructor not found: Array." constructor))})))))

(defn- check-create-console
  [_env _expr]
  "Console")

(defn- check-create-program
  [_env {:keys [constructor args]}]
  (when (or constructor (seq args))
    (throw (ex-info "create Program takes no constructor or arguments"
                    {:error (type-error (str "create Program takes no constructor or arguments: "
                                             "there is only the one running program, which "
                                             "`program` already names."))})))
  "Program")

(defn- check-create-process
  [env {:keys [constructor args]}]
  (case constructor
    nil
    (do
      (when (seq args)
        (throw (ex-info "create Process expects no arguments"
                        {:error (type-error "create Process expects no arguments")})))
      "Process")

    "self"
    (do
      (when (seq args)
        (throw (ex-info "Process.self expects no arguments"
                        {:error (type-error "Process.self expects no arguments")})))
      "Process")

    "command"
    (do
      (when-not (<= 1 (count args) 2)
        (throw (ex-info "Process.command expects 1 or 2 arguments"
                        {:error (type-error "Process.command expects (String) or (String, Array[String])")})))
      (let [command-type (check-expression env (first args))]
        (when (any-into-concrete-without-convert? env "String" command-type)
          (throw-any-narrowing-error! "the Process.command command argument" "String"))
        (when-not (types-compatible? env command-type "String")
          (throw (ex-info "Process.command requires a String command"
                          {:error (type-error
                                   (str "Process.command expects String, got "
                                        (display-type command-type)))})))
        (when (= 2 (count args))
          (let [args-type (check-expression env (second args))
                expected {:base-type "Array" :type-params ["String"]}]
            (when (any-into-concrete-without-convert? env expected args-type)
              (throw-any-narrowing-error! "the Process.command args argument" expected))
            (when-not (types-compatible? env args-type expected)
              (throw (ex-info "Process.command requires Array[String] arguments"
                              {:error (type-error
                                       (str "Process.command expects Array[String], got "
                                            (display-type args-type)))}))))))
      "Process")

    (throw (ex-info (str "Constructor not found: Process." constructor)
                    {:error (type-error (str "Constructor not found: Process." constructor))}))))

(defn- check-create-min-heap
  [env {:keys [generic-args constructor args]}]
  (let [target-type (if (seq generic-args)
                      (do
                        (validate-generic-args env "Min_Heap" generic-args)
                        {:base-type "Min_Heap" :type-args generic-args})
                      "Min_Heap")]
    (case constructor
      nil
      (do
        (when (seq args)
          (throw (ex-info "create Min_Heap expects no arguments"
                          {:error (type-error "create Min_Heap expects no arguments")})))
        (when-let [elem-type (first generic-args)]
          (when-not (sortable-array-element-type? env elem-type)
            (throw (ex-info "Min_Heap.empty requires Comparable element type"
                            {:error (type-error
                                     (str "Min_Heap.empty requires a built-in sortable type or Comparable element type, got "
                                          (display-type elem-type)
                                          ". Use Min_Heap.from_comparator(...) instead."))}))))
        target-type)

      "empty"
      (do
        (when (seq args)
          (throw (ex-info "Min_Heap.empty expects no arguments"
                          {:error (type-error "Min_Heap.empty expects no arguments")})))
        (when-let [elem-type (first generic-args)]
          (when-not (sortable-array-element-type? env elem-type)
            (throw (ex-info "Min_Heap.empty requires Comparable element type"
                            {:error (type-error
                                     (str "Min_Heap.empty requires a built-in sortable type or Comparable element type, got "
                                          (display-type elem-type)
                                          ". Use Min_Heap.from_comparator(...) instead."))}))))
        target-type)

      "from_comparator"
      (do
        (when-not (= 1 (count args))
          (throw (ex-info "Min_Heap.from_comparator expects 1 argument"
                          {:error (type-error "Min_Heap.from_comparator expects exactly 1 Function argument")})))
        (let [compare-type (check-expression env (first args))]
          (when (any-into-concrete-without-convert? env "Function" compare-type)
            (throw-any-narrowing-error! "the Min_Heap.from_comparator argument" "Function"))
          (when-not (types-compatible? env compare-type "Function")
            (throw (ex-info "Min_Heap.from_comparator requires a Function"
                            {:error (type-error
                                     (str "Min_Heap.from_comparator expects Function, got "
                                          (display-type compare-type)))}))))
        target-type)

      (throw (ex-info (str "Constructor not found: Min_Heap." constructor)
                      {:error (type-error (str "Constructor not found: Min_Heap." constructor))})))))

(defn- check-create-single-arg-atomic
  "Builds a `create <Class>.make(value)` checker for the non-generic atomic
   builtins (Atomic_Integer, Atomic_Integer64, Atomic_Boolean): all three
   share this one-arg-named-'make' shape, differing only in the class name
   (for error messages) and the expected argument type. Atomic_Reference is
   the odd one out (generic, detachable) and keeps its own checker below."
  [class-name expected-type]
  (fn [env {:keys [constructor args]}]
    (when-not (= constructor "make")
      (throw (ex-info (str "Constructor not found: " class-name "." constructor)
                      {:error (type-error (str "Constructor not found: " class-name "." constructor))})))
    (when-not (= 1 (count args))
      (throw (ex-info (str class-name ".make expects 1 argument")
                      {:error (type-error (str class-name ".make expects exactly 1 " expected-type " argument"))})))
    (let [arg-type (check-expression env (first args))]
      (when (any-into-concrete-without-convert? env expected-type arg-type)
        (throw-any-narrowing-error! (str "the " class-name ".make argument") expected-type))
      (when-not (types-compatible? env arg-type expected-type)
        (throw (ex-info (str class-name ".make requires " expected-type " initial value")
                        {:error (type-error
                                 (str class-name ".make expects " expected-type ", got "
                                      (display-type arg-type)))}))))
    class-name))

(defn- check-create-atomic-reference
  [env {:keys [generic-args constructor args]}]
  (let [target-type (if (seq generic-args)
                      (do
                        (validate-generic-args env "Atomic_Reference" generic-args)
                        {:base-type "Atomic_Reference" :type-args generic-args})
                      nil)]
    (when-not (= constructor "make")
      (throw (ex-info (str "Constructor not found: Atomic_Reference." constructor)
                      {:error (type-error (str "Constructor not found: Atomic_Reference." constructor))})))
    (when-not (= 1 (count args))
      (throw (ex-info "Atomic_Reference.make expects 1 argument"
                      {:error (type-error "Atomic_Reference.make expects exactly 1 argument")})))
    (let [arg-type (check-expression env (first args))
          elem-type (or (first generic-args)
                        (if (= (attachable-type arg-type) "Nil")
                          "Any"
                          (attachable-type arg-type)))
          maybe-elem (detachable-version elem-type)]
      (when (any-into-concrete-without-convert? env maybe-elem arg-type)
        (throw-any-narrowing-error! "the Atomic_Reference.make argument" maybe-elem))
      ;; `create Atomic_Reference[Quantity].make(v)` stores `v`.
      (when (seq generic-args)
        (record-refinement-site! env (first args) (detachable-version (keep-refinements env (first generic-args)))))
      (when-not (types-compatible? env arg-type maybe-elem)
        (throw (ex-info "Atomic_Reference.make initial value type mismatch"
                        {:error (type-error
                                 (str "Atomic_Reference.make expects "
                                      (display-type maybe-elem)
                                      ", got "
                                      (display-type arg-type)))})))
      (or target-type
          {:base-type "Atomic_Reference" :type-args [elem-type]}))))

(defn- check-create-channel
  [env {:keys [generic-args constructor args]}]
  (cond
    (nil? constructor)
    nil

    (= constructor "with_capacity")
    (do
      (when-not (= 1 (count args))
        (throw (ex-info "Channel.with_capacity expects 1 argument"
                        {:error (type-error "Channel.with_capacity expects exactly 1 Integer argument")})))
      (let [arg-type (check-expression env (first args))]
        (when (any-into-concrete-without-convert? env "Integer" arg-type)
          (throw-any-narrowing-error! "the Channel.with_capacity argument" "Integer"))
        (when-not (types-compatible? env arg-type "Integer")
          (throw (ex-info "Channel.with_capacity requires Integer capacity"
                          {:error (type-error
                                   (str "Channel.with_capacity expects Integer, got "
                                        (display-type arg-type)))})))))

    :else
    (throw (ex-info (str "Constructor not found: Channel." constructor)
                    {:error (type-error (str "Constructor not found: Channel." constructor))})))
  (if (seq generic-args)
    {:base-type "Channel" :type-args generic-args}
    "Channel"))

(defn- check-create-string
  "`create String.from_bytes(bytes)`: decode an Array[Byte] as UTF-8."
  [env {:keys [constructor args]}]
  (when-not (= constructor "from_bytes")
    (throw (ex-info "Constructor not found: String"
                    {:error (type-error
                             (if constructor
                               (str "Constructor not found: String." constructor)
                               "create String needs a constructor: String.from_bytes(bytes)"))})))
  (when-not (= 1 (count args))
    (throw (ex-info "String.from_bytes expects 1 argument"
                    {:error (type-error "String.from_bytes expects exactly 1 Array[Byte] argument")})))
  (let [arg-type (check-expression env (first args))
        bytes-type {:base-type "Array" :type-params ["Byte"]}]
    (when (any-into-concrete-without-convert? env bytes-type arg-type)
      (throw-any-narrowing-error! "the String.from_bytes argument" bytes-type))
    (when-not (types-compatible? env arg-type bytes-type)
      (throw (ex-info "String.from_bytes requires Array[Byte]"
                      {:error (type-error
                               (str "String.from_bytes expects Array[Byte], got "
                                    (display-type arg-type)))}))))
  "String")

(declare check-create-map-entry)

(def ^:private check-create-builtin-dispatch
  "class-name -> (fn [env expr] ...): the built-in-type half of
   `check-create`. A class name with no entry here falls through to
   `check-create-user-class`, which also handles Map/Set — registered as
   ordinary generic classes rather than special-cased here."
  {"Array"            check-create-array
   "Map_Entry"        #'check-create-map-entry
   "Console"          check-create-console
   "Program"          check-create-program
   "Process"          check-create-process
   "Min_Heap"         check-create-min-heap
   "Atomic_Integer"   (check-create-single-arg-atomic "Atomic_Integer" "Integer")
   "Atomic_Integer64" (check-create-single-arg-atomic "Atomic_Integer64" "Integer")
   "Atomic_Boolean"   (check-create-single-arg-atomic "Atomic_Boolean" "Boolean")
   "Atomic_Reference" check-create-atomic-reference
   "Channel"          check-create-channel
   "String"           check-create-string})

(defn- check-create-user-class
  [env {:keys [class-name generic-args constructor args]}]
  ;; Check if class exists
  (when-not (or (env-lookup-class env class-name) (builtin-type? class-name))
    (throw (ex-info (str "Undefined class: " class-name)
                    {:error (type-error (str "Undefined class: " class-name))})))
  (let [class-def (env-lookup-class env class-name)]
    ;; Map_Entry, Task, Byte, Any, ...: without this, `create` on one of them
    ;; typechecked and then failed in lowering as a "not supported yet" gap.
    (when-let [msg (bootstrap/non-creatable-message class-name class-def)]
      (throw (ex-info msg {:error (type-error msg)})))
    (when (:deferred? class-def)
      (throw (ex-info (str "Cannot instantiate deferred class: " class-name)
                      {:error (type-error
                               (str "Cannot instantiate deferred class " class-name
                                    "; instantiate a concrete child class instead"))})))
    ;; Imported Java classes have no Nex constructor signatures; skip validation.
    (if (and class-def (:import class-def))
      (if (seq generic-args)
        (do (validate-generic-args env class-name generic-args)
            {:base-type class-name :type-args generic-args})
        class-name)
      (let [_ (when constructor
                (check-ambiguous-member! env class-name [:create constructor (count args)]))
            constructors (lookup-class-constructors env class-name)
            has-constructors? (seq constructors)
            ctor-name (or constructor "make")
            ctor-sig (lookup-class-method env class-name ctor-name)
            gparams (:generic-params class-def)
            ;; The constructor's parameter types, in this class's own generic
            ;; parameters. An inherited one is written in its declaring
            ;; class's (`make(v: T)` in Box), which `class Dog_Box inherit
            ;; Box[Dog]` instantiates at Dog: resolve them along the inherit
            ;; chain, as build-member-generic-type-map does for a routine.
            param-types (when ctor-sig
                          (let [declaring (:declaring-class ctor-sig)
                                raw (mapv :type (:params ctor-sig))]
                            (or (when (and declaring (not= declaring class-name))
                                  (when-let [inst (ancestor-instantiation
                                                   env class-name
                                                   (mapv #(type-name-string (:name %)) gparams)
                                                   declaring #{})]
                                    (let [declaring-params (:generic-params (env-lookup-class env declaring))
                                          subst (zipmap (map :name declaring-params) inst)]
                                      (mapv #(resolve-generic-type % subst) raw))))
                                raw)))
            ;; A `fn` literal with omitted types is checked last, once the
            ;; other arguments have bound the class's generic parameters its
            ;; expected type may mention (see check-arg-in-context).
            pre-arg-types (when (and (or constructor (seq args)) ctor-sig)
                            (mapv #(when-not (lambda-awaiting-types? %) (check-expression env %)) args))
            ;; When type arguments are not written explicitly, infer them from
            ;; the constructor's argument types (`create Ok.make(5)` ->
            ;; Ok[Integer, Any]); parameters not mentioned by the constructor
            ;; stay `Any`. Explicit `[…]` remains authoritative.
            inferred-map (when (and (empty? generic-args) (seq gparams) ctor-sig (seq args))
                           (try
                             (reduce (fn [acc [arg-type param-type]]
                                       (if (nil? arg-type)
                                         acc
                                         (merge-inferred-generic-bindings
                                          env acc
                                          (infer-generic-type-map-from-arg
                                           env (set (map :name gparams)) param-type arg-type))))
                                     {}
                                     (map vector pre-arg-types param-types))
                             (catch clojure.lang.ExceptionInfo e
                               (throw (with-raw-generic-conflict-hint
                                       env e (mapv #(or % "Any") pre-arg-types) args)))))
            target-type (cond
                          (seq generic-args)
                          (do (validate-generic-args env class-name generic-args)
                              {:base-type class-name :type-args generic-args})
                          (and (seq gparams) inferred-map)
                          {:base-type class-name
                           :type-args (mapv #(get inferred-map (:name %) unknown-type-arg) gparams)}
                          :else class-name)
            type-map (build-generic-type-map env target-type)
            arg-types (when pre-arg-types
                        (mapv (fn [arg pre declared]
                                (or pre
                                    (check-arg-in-context
                                     env arg (some-> declared (resolve-generic-type type-map)))))
                              args pre-arg-types (concat param-types (repeat nil))))]
        ;; If class defines constructors, disallow implicit default create.
        (when (and has-constructors?
                   (nil? constructor)
                   (empty? args))
          (throw (ex-info (str "Constructor required for class " class-name)
                          {:error (type-error
                                   (str "Class " class-name
                                        " defines constructors; use an explicit constructor call, e.g. create "
                                        class-name ".<ctor>(...)"))})))
        (when (or constructor (seq args))
          ;; A class with no constructors at all, such as a union variant with
          ;; no data (`create Resign`), is created without naming one.
          (when (and (not has-constructors?) (empty? args) (not ctor-sig)
                     (not (builtin-type? class-name)))
            (let [written (str class-name
                               (when (seq generic-args)
                                 (str "[" (str/join ", " (map display-type generic-args)) "]")))
                  msg (str "Class " class-name " has no constructors; create it with `create "
                           written "`")]
              (throw (ex-info msg {:error (type-error msg)}))))
          (when-not ctor-sig
            (throw (ex-info (str "Constructor not found: " class-name "." ctor-name)
                            {:error (type-error
                                     (str "Constructor not found: " class-name "." ctor-name))})))
          (let [params (:params ctor-sig)]
            (when (not= (count params) (count args))
              (throw (ex-info (str "Constructor argument count mismatch for " class-name "." ctor-name)
                              {:error (type-error
                                       (str "Constructor `" class-name "." ctor-name "` takes "
                                            (count params) (if (= 1 (count params)) " argument" " arguments")
                                            ", " (when (< (count args) (count params)) "only ")
                                            (count args) " given"))})))
            (doseq [[arg-type param declared-type arg] (map vector arg-types params param-types args)]
              (let [param-type (resolve-generic-type declared-type type-map)]
                (when (any-into-concrete-without-convert? env param-type arg-type)
                  (throw-any-narrowing-error! (str "parameter '" (:name param) "' of constructor "
                                                   class-name "." ctor-name)
                                              param-type))
                (when-not (types-compatible? env arg-type param-type)
                  (throw (ex-info (str "Argument type mismatch for constructor " class-name "." ctor-name)
                                  {:error (type-error
                                           (argument-mismatch-message env (:name param)
                                                                      (str class-name "." ctor-name)
                                                                      arg-type param-type arg))})))))
            ;; `create Box[Quantity].make(v)` narrows `v` into a Quantity.
            (record-argument-refinements!
             env args (map #(assoc %1 :type %2) params param-types) arg-types type-map
             (when (and *refinement-sites* (seq generic-args))
               (zipmap (map #(type-name-string (:name %)) gparams)
                       (map (partial keep-refinements env) generic-args))))
            ;; A constructor checks its own `require` only, none inherited.
            (when-let [ctor-def (class-own-constructor env (or (:declaring-class ctor-sig) class-name)
                                                       ctor-name (count args))]
              (check-constant-arguments! env (str class-name "." ctor-name) :constructor
                                         (:require ctor-def) (:params ctor-def) args))))
        target-type))))

(defn- check-create-map-entry
  "`create Map_Entry.make(key, value)`, K and V inferred from the arguments
   unless written. `make` is checked as an ordinary generic constructor; only
   a bare `create Map_Entry` needs saying, since a built-in's constructors
   don't make one required the way a class's own do."
  [env {:keys [constructor] :as expr}]
  (when (nil? constructor)
    (let [msg "create Map_Entry needs a key and a value: create Map_Entry.make(key, value)"]
      (throw (ex-info msg {:error (type-error msg)}))))
  (check-create-user-class env expr))

(defn check-create
  "Check the type of a create expression"
  [env {:keys [class-name] :as expr}]
  (when-not (#{"Array" "Map" "Set" "Map_Entry" "Min_Heap" "String"} class-name)
    (note-impure! (str "creates a " class-name)))
  (if-let [handler (get check-create-builtin-dispatch class-name)]
    (handler env expr)
    (let [t (check-create-user-class env expr)]
      (when *node-kinds*
        (when-let [k (try (prove-kind env t) (catch Exception _ nil))]
          (.put ^java.util.IdentityHashMap *node-kinds* expr k)))
      t)))

(defn- literal-element-join
  "The one type of a literal's elements of types A and B, or nil when they
   have none. `nil` and a T are a ?T, and so are a ?T and a T, in either
   order; types-equal? alone counts a ?T equal to a T, and kept whichever
   came first, so [\"x\", s] for a ?String s was an Array[String]."
  [env a b]
  (let [na (normalize-type a)
        nb (normalize-type b)]
    (cond
      (= na "Nil") (if (= nb "Nil") "Nil" (detachable-version nb))
      (= nb "Nil") (detachable-version na)
      :else
      (let [d? (or (detachable-type? na) (detachable-type? nb))
            aa (attachable-type na)]
        (when (types-equal? env aa (attachable-type nb))
          (if d? (detachable-version aa) aa))))))

(defn- literal-elements-type
  "The one type of a literal's elements of TYPES (literal-element-join),
   or, for the first pair with none, (on-mismatch joined next)."
  [env types on-mismatch]
  (reduce (fn [acc t]
            (or (literal-element-join env acc t)
                (on-mismatch acc t)))
          (first types)
          (rest types)))

(defn check-array-literal
  "Check the type of an array literal"
  [env {:keys [elements] :as expr}]
  (cond
    ;; `across ... after seen`: what the loop's cursor gives
    ;; (nex.walker/across-seen)
    (:element-of expr)
    {:base-type "Array"
     :type-params [(check-expression env {:type :call :target (:element-of expr)
                                          :method "item" :args [] :has-parens false})]}
    (empty? elements)
    {:base-type "Array" :type-params [unknown-type-arg]}
    :else
    ;; All elements of one type, `nil` or a ?T beside a T making it a ?T.
    (let [types (mapv #(check-expression env %) elements)]
      {:base-type "Array"
       :type-params [(literal-elements-type
                      env types
                      (fn [acc t]
                        (throw (ex-info "Array elements must have same type"
                                        {:error (type-error
                                                 (str "Array elements must have same type, got "
                                                      (display-type acc) " and " (display-type t)))}))))]})))

(defn check-map-literal
  "Check the type of a map literal"
  [env {:keys [entries] :as expr}]
  (if (empty? entries)
    {:base-type "Map" :type-params [unknown-type-arg unknown-type-arg]}
    (let [entry-types (mapv (fn [{:keys [key value]}]
                              {:key-type (check-expression env key)
                               :value-type (check-expression env value)})
                            entries)
          value-types (mapv :value-type entry-types)]
      (let [key-type (literal-elements-type
                      env (mapv :key-type entry-types)
                      (fn [_ _]
                        (throw (ex-info "Map entries must have consistent key types"
                                        {:error (type-error
                                                 "Map entries must have consistent key types")}))))
            ;; Values of no one type make a Map[K, Any].
            value-type (literal-elements-type env value-types (constantly "Any"))]
        {:base-type "Map" :type-params [key-type value-type]}))))

(defn check-set-literal
  "Check the type of a set literal"
  [env {:keys [elements] :as expr}]
  (if (empty? elements)
    {:base-type "Set" :type-params [unknown-type-arg]}
    (let [types (mapv #(check-expression env %) elements)]
      {:base-type "Set"
       :type-params [(literal-elements-type
                      env types
                      (fn [acc t]
                        (throw (ex-info "Set elements must have same type"
                                        {:error (type-error
                                                 (str "Set elements must have same type, got "
                                                      (display-type acc) " and " (display-type t)))}))))]})))

(declare patch-anonymous-function-types set-anonymous-function-body record-inferred-lambda-types!
         check-expression-value)

(defn- void-type?
  [t]
  (or (nil? t) (= "Void" (normalize-type t))))

(defn- finalize-expression-lambda
  "For `fn (x) => e` (an :expression-body): when no result type is written or
   supplied by the context, it is the type of `e`, checked with the parameters
   in scope; and when the result is Void (written, supplied, or `e` itself has
   no value, like a call to a procedure), `e` becomes the body as a plain
   statement rather than `result := e`. Any other literal is returned as is."
  [env expr]
  (if-not (:expression-body expr)
    expr
    (let [e (:expression-body expr)
          expr (if (or (some? (:return-type expr))
                       (some (comp nil? :type) (:params expr)))
                 expr
                 (let [scope (make-type-env (narrowing-barrier-env env))]
                   (doseq [{:keys [name type]} (:params expr)]
                     (env-add-var scope name type))
                   ;; check-expression-value: `e` may be a call with no value.
                   (let [t (check-expression-value scope e)]
                     (if (void-type? t)
                       (assoc expr :void-body? true)
                       (patch-anonymous-function-types expr (mapv :type (:params expr)) t)))))]
      (if (or (:void-body? expr)
              (and (some? (:return-type expr)) (void-type? (:return-type expr))))
        (set-anonymous-function-body (dissoc expr :void-body?) [e])
        expr))))

(defn- check-expr-anonymous-function
  [env expr]
  (let [class-def (:class-def expr)
        ;; A closure literal's own body must be able to see any sibling
        ;; closure-let pre-registered by register-closure-let-signatures! in
        ;; this block or any further-out one — regardless of declaration
        ;; order — without leaking those names to the enclosing block's own
        ;; ordinary statements (see that function's own docstring).
        ;; Promoting them into a fresh child env here, rather than exposing
        ;; them on the ordinary :vars chain directly, is what keeps that
        ;; scoping: everything checked from here down (this closure's own
        ;; body, and any closure nested further inside it) resolves through
        ;; this rebound env; the enclosing block's own statements never do.
        env (let [pending (collect-pending-closure-signatures env)]
              (if (seq pending)
                (let [scoped (make-type-env env)]
                  (doseq [[n t] pending] (env-add-var scoped n t))
                  scoped)
                env))
        ;; Written inside an instance method, this literal's `this`/bare
        ;; field or method access means the *enclosing* class's, not the
        ;; synthetic AnonymousFunction_N's own (which has none of those
        ;; members) — a plain independent check-class scopes
        ;; __current_class__ to the synthetic class and rejects it as
        ;; "Method not found". check-method already takes class-name as a
        ;; parameter distinct from the env it extends, so checking the
        ;; callN body directly under the enclosing class's name (exactly as
        ;; check-spawn already does for a spawn body, by simply not
        ;; overriding __current_class__ at all) resolves this with no new
        ;; machinery.
        enclosing-class (env-lookup-var env "__current_class__")
        settled (finalize-expression-lambda env expr)
        _ (when-not (identical? settled expr)
            (record-inferred-lambda-types! settled))
        expr settled
        class-def (:class-def expr)]
    ;; Register the dynamic class definition in the type environment
    (collect-class-info env class-def)
    ;; An error in the literal's body is the enclosing statement's: it must
    ;; propagate, not be recovered from inside check-class.
    (binding [*collected-errors* nil]
      (if enclosing-class
        (check-method (narrowing-barrier-env env) enclosing-class
                      (some #(when (= :method (:type %)) %)
                            (feature-members class-def)))
        ;; No enclosing class (a top-level anonymous function): check the class
        ;; as before.
        (check-class (narrowing-barrier-env env) class-def)))
    ;; Anonymous functions have distinct generated runtime classes, but their
    ;; stable static type is structural Function -- carrying the literal's own
    ;; param/return types (falling back to Any for anything left unannotated
    ;; and not patched in by an expected-type context) rather than collapsing
    ;; to the bare "Function" string. Erasing to bare "Function" here made
    ;; calling the value back (`transform(5)`, or a generic `id(10)`) type as
    ;; Any regardless of how fully-typed the literal actually was --
    ;; check-typed-function-call reads :return-type straight off this map, so
    ;; losing it here was strictly a precision gap, not a soundness escape
    ;; hatch: the signature was always known at the literal itself.
    (cond-> {:base-type "Function"
             :param-types (mapv (fn [p] {:name (:name p) :type (or (:type p) "Any")}) (:params expr))
             :return-type (or (:return-type expr) "Any")}
      (seq (:generic-params expr)) (assoc :generic-params (:generic-params expr)))))

(def ^:dynamic *inferred-lambda-types*
  "While a program is checked, an atom: anonymous-function class name ->
   {:params .. :return-type ..}, the signature each `fn` literal with omitted
   types got from its context (a typed `let`, or the parameter it is passed
   to). type-check returns it as :lambda-types, and apply-inferred-lambda-types
   writes it into the AST, so both backends see fully typed literals."
  nil)

(defn- record-inferred-lambda-types!
  [patched]
  (when-let [table *inferred-lambda-types*]
    (when-let [n (get-in patched [:class-def :name])]
      (swap! table assoc n (cond-> {:params (:params patched)
                                    :return-type (:return-type patched)}
                             ;; `fn (x) => e` whose `e` became a plain
                             ;; statement (see finalize-expression-lambda).
                             ;; A flag, not the body: the body is rebuilt
                             ;; from the node's own `e`, whose nested `fn`s
                             ;; are by then patched themselves.
                             (and (:expression-body patched)
                                  (= [(:expression-body patched)] (:body patched)))
                             (assoc :void-body? true))))))

(defn- set-anonymous-function-body
  "EXPR (an :anonymous-function node) with BODY as its body, both on the node
   and on the call method of its class-def."
  [expr body]
  (-> expr
      (assoc :body body)
      (update :class-def
              (fn [class-def]
                (update class-def :body
                        (fn [sections]
                          (mapv (fn [section]
                                  (if (= :feature-section (:type section))
                                    (update section :members
                                            #(mapv (fn [m] (cond-> m (= :method (:type m)) (assoc :body body))) %))
                                    section))
                                sections)))))))

(defn- patch-anonymous-function-types
  "Return EXPR (an `:anonymous-function` node) with every param whose `:type`
   is nil filled in from PARAM-TYPES (positional), and a nil `:return-type`
   filled in from RETURN-TYPE. An already-declared type is left untouched, so
   this is a no-op for a fully-annotated `fn(...)`. Patches both the node's
   own `:params`/`:return-type` and the mirrored copies inside its embedded
   `:class-def`'s single method member — `check-expr-anonymous-function`
   reads only the latter (via `collect-class-info`/`check-method`), so both
   must agree or the check would run against the stale, unpatched signature."
  [expr param-types return-type]
  (let [patched-params (mapv (fn [p t] (if (:type p) p (assoc p :type t)))
                             (:params expr) param-types)
        patched-return (or (:return-type expr) return-type)
        patch-method (fn [m] (assoc m :params patched-params :return-type patched-return))
        patch-class-def
        (fn [class-def]
          (update class-def :body
                  (fn [sections]
                    (mapv (fn [section]
                            (if (= :feature-section (:type section))
                              (update section :members
                                      #(mapv (fn [m] (cond-> m (= :method (:type m)) patch-method)) %))
                              section))
                          sections))))]
    (-> expr
        (assoc :params patched-params :return-type patched-return)
        (update :class-def patch-class-def))))

(defn- proper-ancestor-types
  "Every type class type T conforms to through inheritance, T itself
   excluded: each ancestor class, instantiated with the type arguments T's
   `inherit` clauses give it."
  [env t]
  (let [base (if (map? t) (:base-type t) t)
        args (if (map? t) (vec (or (:type-params t) (:type-args t))) [])]
    (when (and (string? base) (env-lookup-class env base))
      (letfn [(ancestors-of [name seen]
                (if (contains? seen name)
                  seen
                  (reduce (fn [acc parent] (ancestors-of parent acc))
                          (conj seen name)
                          (keep :parent (:parents (env-lookup-class env name))))))]
        (for [ancestor (disj (ancestors-of base #{}) base)
              :let [inst (ancestor-instantiation env base args ancestor #{})]
              :when inst]
          (if (seq inst) {:base-type ancestor :type-params inst} ancestor))))))

(defn join-type
  "The type of `when c then a else b end` from the types of A and B: the
   narrowest type to which both conform. When there is no single narrowest
   one, it is Any. Integer and String, say, share only Comparable and Any, and
   since types-compatible? lets Any stand for anything, neither of those counts
   as narrower: their join is Any. A nil branch makes the other branch's type
   optional."
  [env t1 t2]
  (let [n1 (normalize-type t1)
        n2 (normalize-type t2)]
    (cond
      (and (= n1 "Nil") (= n2 "Nil")) "Nil"
      (= n1 "Nil") (detachable-version t2)
      (= n2 "Nil") (detachable-version t1)
      :else
      (let [a1 (attachable-type n1)
            a2 (attachable-type n2)
            joined (cond
                     ;; types-equal? lets Any match anything, so it is
                     ;; settled first: whatever joins with Any is Any.
                     (or (= a1 "Any") (= a2 "Any")) "Any"
                     (types-compatible? env a1 a2) a2
                     (types-compatible? env a2 a1) a1
                     :else
                     (let [common (filter #(types-compatible? env a2 %)
                                          (proper-ancestor-types env a1))
                           narrowest (remove (fn [c]
                                               (some #(and (not= % c) (types-compatible? env % c))
                                                     common))
                                             common)]
                       (if (= 1 (count (distinct narrowest)))
                         (first narrowest)
                         "Any")))]
        (if (and (not= joined "Any")
                 (or (detachable-type? n1) (detachable-type? n2)))
          (detachable-version joined)
          joined)))))

(defn- check-expr-when
  [env expr]
  (let [cond-type (check-condition env (:condition expr))
        cons-env (doto (make-type-env env)
                   (apply-condition-branch-refinement! (:condition expr) :then))
        alt-env (doto (make-type-env env)
                  (apply-condition-branch-refinement! (:condition expr) :else))
        cons-type (check-expression cons-env (:consequent expr))
        alt-type (check-expression alt-env (:alternative expr))]
    (when-not (types-compatible? env cond-type "Boolean")
      (throw (ex-info "when condition must be Boolean"
                      {:error (type-error
                               (str "when condition has type " cond-type ", expected Boolean"))})))
    (join-type env cons-type alt-type)))

(defn- check-interval
  "`lo |..| hi`, which only an `across` can go through: both Integers."
  [env expr]
  (doseq [[which e] [["start" (:low expr)] ["end" (:high expr)]]]
    (let [t (check-expression env e)]
      (when-not (types-compatible? env "Integer" t)
        (throw (ex-info "interval bounds must be Integers"
                        {:error (type-error
                                 (str "The " which " of an interval `lo |..| hi` must be an Integer, got "
                                      (display-type t)))})))))
  "Interval")

(defn- check-quantifier
  "`across S as x all P end` or `some`: P, a Boolean, with x one of what an
   `across` over S gives, in a scope of its own."
  [env expr]
  (let [source-type (check-expression env (:source expr))
        item-type (cursor-item-type env source-type)
        body-env (make-type-env env)
        _ (env-add-var body-env (:name expr) item-type)
        ;; for nex.prove, as a `let` would be
        _ (when (and *routine-locals* (string? (:name expr)))
            (swap! *routine-locals* update (:name expr) (fnil conj #{})
                   (prove-kind env item-type)))
        body-type (check-expression body-env (:body expr))]
    (when-not (types-compatible? env "Boolean" body-type)
      (throw (ex-info "quantifier body must be Boolean"
                      {:error (type-error
                               (str "What `across ... " (:quantifier expr) "` says of each element must be a Boolean, got "
                                    (display-type body-type)))})))
    "Boolean"))

(defn- check-expr-old
  [env expr]
  (check-expression env (:expr expr)))

(defn- check-expr-this
  "`this` in a generic class `C[T]` is a `C[T]`, its parameters standing for
   themselves. As a bare `C`, every parameter read as Any, and a call such as
   `this.set_f(d)` with `d: Function(T): T` was refused for not matching
   `Function(Any): Any`."
  [env _expr]
  (if-let [class-name (env-lookup-var env "__current_class__")]
    (self-type-with-own-generic-params env class-name)
    "Any"))

;; `super`'s type is its resolved parent class, so a call/field access
;; through it type-checks through the ordinary machinery for a value of a
;; known class type — the same one `this` uses above. Non-virtual dispatch
;; to that parent's own implementation (rather than whatever overrides it)
;; is a lowering/interpreter concern, not a typechecking one; see
;; `resolve-super-parent-class-name`.
(defn- check-expr-super
  [env _expr]
  (resolve-super-parent-class-name env (env-lookup-var env "__current_class__")))

(def ^:private check-expression-dispatch
  "AST node `:type` -> `(fn [env expr] -> type)`: the map-shaped half of
   `check-expression`'s dispatch, consulted once `expr` is known to be a
   map (see the outer `cond` in `check-expression`, which handles nil/
   string/number/boolean shapes first). All the delegate functions here are
   already defined above this point in the file, so — unlike
   `infer-type-dispatch`'s `:call` entry in lower.clj — none need wrapping
   to dodge an as-yet-Unbound forward declare. A `:type` with no entry here
   falls through to \"Any\", matching the case's original trailing default."
  {:integer            check-literal
   :byte               check-literal
   :int16              check-literal
   :int32              check-literal
   :real               check-literal
   :string             check-literal
   :char               check-literal
   :boolean            check-literal
   :nil                check-literal
   :identifier         check-identifier
   :binary             check-binary-op
   :unary              check-unary-op
   :call               check-call
   :create             check-create
   :array-literal      check-array-literal
   :set-literal        check-set-literal
   :map-literal        check-map-literal
   :anonymous-function check-expr-anonymous-function
   :when               check-expr-when
   :interval           check-interval
   :quantifier         check-quantifier
   :old                check-expr-old
   :convert            check-convert
   :attached-test      check-attached-test
   :spawn              check-spawn
   :this               check-expr-this
   :super              check-expr-super})

(defn- record-expression-type!
  "Note T, the type EXPR checked as, in *expression-types* (editor tooling
   only): every node by identity, and each name with a source position —
   an identifier, a call's name, and a call's bare-identifier target — by
   where it starts."
  [env expr t]
  (let [{:keys [by-pos ^java.util.IdentityHashMap by-node]} *expression-types*]
    (.put by-node expr t)
    (when-not *checking-source-file*
      (case (:type expr)
        :identifier
        (when-let [line (:dbg/line expr)]
          (swap! by-pos assoc [line (:dbg/col expr)]
                 {:name (:name expr) :type t
                  :current-class (env-lookup-var env "__current_class__")}))

        :call
        (let [{:nex/keys [name-pos target-pos]} (meta expr)
              target (:target expr)
              target-type (cond
                            (nil? target) nil
                            (string? target) (env-lookup-var env target)
                            :else (.get by-node target))
              name-pos (or name-pos
                           (when (and (nil? target) (:dbg/line expr))
                             [(:dbg/line expr) (:dbg/col expr)]))]
          (when (and name-pos (:method expr))
            (swap! by-pos assoc name-pos
                   {:name (:method expr) :type t :call? true
                    :target (when (string? target) target)
                    :target-type target-type
                    :current-class (env-lookup-var env "__current_class__")}))
          (when (and target-pos (string? target) target-type)
            (swap! by-pos assoc target-pos {:name target :type target-type})))

        nil))))

(defn- record-let-type!
  "Note the type a `let` gave its variable in *expression-types*, at the
   variable's name (editor tooling only)."
  [env stmt]
  (when (and (not *checking-source-file*) (:dbg/line stmt) (string? (:name stmt))
             (not (:synthetic stmt)))
    (when-let [t (env-lookup-var env (:name stmt))]
      (swap! (:by-pos *expression-types*) assoc
             ;; the name follows `let `
             [(:dbg/line stmt) (+ (:dbg/col stmt) 4)]
             {:name (:name stmt) :type t :declared? true}))))

(defn- record-call-effect!
  "Note what call or `create` EXPR, just checked, may do: in the log, after
   its own arguments' effects, and in what the routine being checked does."
  [env expr]
  (let [effect (or (.get ^java.util.IdentityHashMap (:described *effects*) expr)
                   (when (= :create (:type expr))
                     (try (constructor-effect env (:class-name expr) (:constructor expr))
                          (catch Exception _ unknown-effect)))
                   unknown-effect)]
    ;; kept for nex.prove, which needs every call's
    (.put ^java.util.IdentityHashMap (:described *effects*) expr effect)
    (note-routine-effect! (if (:local? effect) (dissoc effect :changes) effect))
    (log-event! {:effect (dissoc effect :local?) :line (:dbg/line expr)})))

(defn- check-expression-value
  "The raw dispatch behind check-expression, with no Void guard. Used only by
   check-statement's :call case: a Void-returning method/function call used
   as a bare statement is the one legitimate way to produce Void in
   Nex — its result is deliberately discarded, never consumed as a value —
   so that case routes through this function directly instead of the
   Void-rejecting check-expression below."
  [env expr]
  (with-type-error-location
    expr
    (fn []
      (cond
        (nil? expr) "Void"
        (string? expr) (or (env-lookup-var env expr)
                           (throw (ex-info (undefined-variable-message expr)
                                           {:error (type-error (undefined-variable-message expr))})))
        (number? expr) "Integer"
        (boolean? expr) "Boolean"
        (map? expr)
        (if-let [handler (get check-expression-dispatch (:type expr))]
          (let [_ (when (and *current-function* (#{:spawn :select :with} (:type expr)))
                    (note-impure! (str "uses " (name (:type expr)))))
                _ (when (and *effects* (= :spawn (:type expr)))
                    (reset! (:spawn? *effects*) true))
                t (if (and *call-sites* (#{:call :create} (:type expr)))
                    (binding [*call-node* expr
                              *call-start* (when *effects* (log-position))]
                      (handler env expr))
                    (handler env expr))
                _ (when (and *effects* (#{:call :create} (:type expr)))
                    (record-call-effect! env expr))]
            (when *expression-types* (record-expression-type! env expr t))
            t)
          "Any")
        :else "Any"))))

(defn check-expression
  "Check the type of an expression used as a value. Rejects Void: a
   Void-returning call has nothing meaningful to hand back, and using one as
   a value (a print/call argument, a let/assignment source, an operand, ...)
   used to reach the compiled backend and crash it outright (a builtin or
   concurrency Void method reports a real stack value only when its
   Nex-level type isn't Void; see emit-array-method-remove! and
   emit-concurrency-return! in compiler/jvm/emit.clj) instead of failing
   here with a clear message. Every recursive call site inside the
   check-expression-dispatch handlers refers to this function by name, so
   the guard applies uniformly to every sub-expression, not just top-level
   ones. The sole exception is check-statement's :call case, which calls
   check-expression-value directly.

   The guard only fires for a real (non-nil) expr: check-expression-value's
   own `(nil? expr) \"Void\"` clause isn't reporting a Void-typed value at
   all — it's a sentinel for \"no expression here\" (e.g. a free function
   call's absent :target), and infer-expression-type/lower.clj's infer-type
   fallback depends on getting that \"Void\" back without an exception to
   keep inferring the rest of the expression. Rejecting it here turned that
   harmless absent-expression signal into a hard 'Unable to infer expression
   type during lowering' failure for perfectly valid programs (e.g. a safe
   call whose argument chains through a free function call)."
  [env expr]
  (let [t (check-expression-value env expr)]
    (when (and (some? expr) (= t "Void"))
      (throw (ex-info "Cannot use a Void expression as a value"
                      {:error (type-error "Cannot use a Void expression as a value")})))
    t))

;;
;; Statement Type Checking
;;

(declare check-statement)
(declare check-expression-with-expected)

(defn- check-collection-literal-elems-against
  "Shared element-type check for an Array/Set literal against an annotated
   `Array[T]` / `Set[T]` target: every element must be compatible with T
   (with no implicit Any-narrowing). KIND is \"array\" or \"set\", used only
   for the diagnostic wording."
  [env expr elem-type kind]
  (doseq [elem (:elements expr)]
    (let [actual-elem-type (check-expression-with-expected env elem elem-type)]
      (record-refinement-site! env elem elem-type actual-elem-type false)
      (when (any-into-concrete-without-convert? env elem-type actual-elem-type)
        (throw-any-narrowing-error! (str "a" (when (= kind "array") "n") " " kind " element") elem-type))
      (when-not (types-compatible? env actual-elem-type elem-type)
        (throw (ex-info (str (clojure.string/capitalize kind) " elements must have same type")
                        {:error (type-error
                                 (str (clojure.string/capitalize kind) " elements must have same type, got "
                                      (display-type elem-type) " and " (display-type actual-elem-type)))}))))))

(defn- check-map-literal-against
  "Check a map literal's keys and values against an annotated `Map[K, V]`."
  [env expr expected-type]
  (let [[expected-key-type expected-val-type] (:type-params expected-type)]
    (doseq [{:keys [key value]} (:entries expr)]
      (let [actual-key-type (check-expression-with-expected env key expected-key-type)
            actual-val-type (check-expression-with-expected env value expected-val-type)]
        (record-refinement-site! env key expected-key-type actual-key-type false)
        (record-refinement-site! env value expected-val-type actual-val-type false)
        (when (any-into-concrete-without-convert? env expected-key-type actual-key-type)
          (throw-any-narrowing-error! "a map key" expected-key-type))
        (when-not (types-compatible? env actual-key-type expected-key-type)
          (throw (ex-info "Map keys must have consistent types"
                          {:error (type-error
                                   (str "Cannot assign " (display-type actual-key-type)
                                        " to map key type " (display-type expected-key-type)))})))
        (when (any-into-concrete-without-convert? env expected-val-type actual-val-type)
          (throw-any-narrowing-error! "a map value" expected-val-type))
        (when-not (types-compatible? env actual-val-type expected-val-type)
          (throw (ex-info "Map values must have consistent types"
                          {:error (type-error
                                   (str "Cannot assign " (display-type actual-val-type)
                                        " to map value type " (display-type expected-val-type)))})))))))

(defn check-expression-with-expected
  "Check an expression against an expected type when contextual typing matters,
   especially for collection literals with annotated target types."
  [env expr expected-type]
  ;; Refinements in the expected type's arguments stay named, so a literal's
  ;; elements typed by one are recorded (record-refinement-site!); every
  ;; compatibility check below expands them anyway.
  (let [expected-type (normalize-type (expand-type-aliases-keeping-refinements env expected-type))]
    (cond
      ;; `let t: Task[Quantity] := spawn do ... end`: the spawn's result is
      ;; narrowed into Quantity, so it is checked as the task finishes.
      (and (map? expr)
           (= :spawn (:type expr))
           (map? expected-type)
           (= "Task" (:base-type expected-type))
           (= 1 (count (:type-params expected-type))))
      (do (record-refinement-site! env expr (first (:type-params expected-type)))
          (check-expression env expr))

      ;; `let b: Box[Any] := create Box.make(5)`: with no type arguments
      ;; written, the declared ones are meant (Box[Any], not the Box[Integer]
      ;; the argument alone would give — which, generics being invariant, is
      ;; not a Box[Any]).
      (and (map? expr)
           (= :create (:type expr))
           (empty? (:generic-args expr))
           (map? expected-type)
           (not (:detachable expected-type))
           (seq (:type-params expected-type))
           (= (class-name-identity env (:class-name expr))
              (class-name-identity env (:base-type expected-type)))
           (= (count (:type-params expected-type))
              (count (:generic-params (env-lookup-class env (:class-name expr))))))
      (check-expression env (assoc expr :generic-args (vec (:type-params expected-type))))

      (and (map? expr)
           (= :array-literal (:type expr))
           (map? expected-type)
           (= (:base-type expected-type) "Array")
           (= 1 (count (:type-params expected-type))))
      (do (check-collection-literal-elems-against env expr (first (:type-params expected-type)) "array")
          expected-type)

      (and (map? expr)
           (= :map-literal (:type expr))
           (map? expected-type)
           (= (:base-type expected-type) "Map")
           (= 2 (count (:type-params expected-type))))
      (do (check-map-literal-against env expr expected-type)
          expected-type)

      (and (map? expr)
           (= :set-literal (:type expr))
           (map? expected-type)
           (= (:base-type expected-type) "Set")
           (= 1 (count (:type-params expected-type))))
      (do (check-collection-literal-elems-against env expr (first (:type-params expected-type)) "set")
          expected-type)

      ;; `fn(item) do ... end` — an anonymous function with some or all of its
      ;; parameter types (and/or its return type) omitted, checked against a
      ;; structural `Function(...)` target. This is the only place such an
      ;; omission can be resolved: `fn`'s params/return-type are fixed once,
      ;; at the source-level literal, so the *first* (and, in practice, only)
      ;; context that ever sees this literal alongside a concrete expected
      ;; type is here — a typed `let` (`check-let` already calls this
      ;; function with the declared type) or a call argument (see
      ;; `check-call-signature`, updated to do the same per-argument). Once
      ;; checked, this returns EXPECTED-TYPE itself (matching the
      ;; array/map/set-literal branches above) rather than the generic bare
      ;; "Function" `check-expr-anonymous-function` would otherwise report,
      ;; both because that's already known compatible and because it carries
      ;; the concrete signature a caller further up (e.g. another `let` that
      ;; copies this one without its own annotation) might still need.
      (and (map? expr)
           (= :anonymous-function (:type expr))
           (map? expected-type)
           (= (:base-type expected-type) "Function")
           (:param-types expected-type))
      (let [expected-params (:param-types expected-type)
            own-params (:params expr)]
        (when (not= (count own-params) (count expected-params))
          (throw (ex-info "Anonymous function parameter count does not match expected Function type"
                          {:error (type-error
                                   (str "Expected a Function with " (count expected-params)
                                        " parameter" (if (= 1 (count expected-params)) "" "s")
                                        ", got one with " (count own-params) "."))})))
        (let [;; A result type naming a generic the call has not bound yet
              ;; (the `U` of `map_all[T, U](xs: Array[T], f: Function(x: T): U)`)
              ;; is not imposed: the literal's own result type stands, and
              ;; for `fn (x) => e` is inferred from `e`. The caller then binds
              ;; `U` from the type this returns.
              open-return? (boolean (seq (unbound-generic-names env (:return-type expected-type))))
              patched (patch-anonymous-function-types expr
                                                      (mapv :type expected-params)
                                                      (when-not open-return?
                                                        (:return-type expected-type)))
              ;; A param/return already declared on the literal itself is left
              ;; untouched by patch-anonymous-function-types (only nil slots
              ;; are filled from EXPECTED-TYPE) — so a fully- or partially-
              ;; typed `fn` can still disagree with the context it's being
              ;; checked against (e.g. a nested `Function(...)` return type
              ;; that doesn't match a scalar expected return). Comparing the
              ;; patched signature back against EXPECTED-TYPE here catches
              ;; that instead of silently trusting the arity check above.
              actual-type {:base-type "Function"
                           :param-types (mapv (fn [p] {:name (:name p) :type (:type p)})
                                              (:params patched))
                           :return-type (if open-return?
                                          (:return-type expected-type)
                                          (:return-type patched))}]
          (when-not (types-compatible? env actual-type expected-type)
            (throw (ex-info "Anonymous function type does not match expected Function type"
                            {:error (type-error
                                     (str "Expected " (display-type expected-type)
                                          ", got " (display-type actual-type)))})))
          ;; Recorded before checking: checking may settle an `=>` body
          ;; further, and records that itself.
          (record-inferred-lambda-types! patched)
          (let [checked (check-expr-anonymous-function env patched)]
            (if open-return? checked expected-type))))

      :else
      (check-expression env expr))))

(defn any-into-concrete-without-convert?
  "True when narrowing an `Any`-typed VAL-TYPE directly into a concrete
   scalar/class TARGET-TYPE would happen implicitly. `Any` is deliberately a
   wildcard everywhere else in the checker (TYPES-EQUAL?'s Any-matches-
   anything rule, generic partial inference like `Ok[Integer, Any]` matching
   `Ok[Integer, String]`, and the `Map[String, Any]`/`Array[Any]` container
   idiom used throughout JSON-shaped code) -- but at the point a value is
   actually bound to a *named* scalar or class type, accepting an Any value
   implicitly would silently defeat that type the same way an unchecked class
   downcast would (`let b: B := an_instance_of_a` is already rejected).
   Narrowing must go through the same explicit mechanism a class downcast
   already requires: `convert ... to ...: T` (or `?attached-test`).
   That includes a parameterized target (Array[...], Map[...], a generic
   class): `let m: Map[String, Any] := json.parse(text)` is unchecked in just
   the same way — the value need not be a Map at all — so it is written
   `if convert json.parse(text) to m: Map[String, Any] then ... end`. Only
   the Function types are left out; a closure's type is checked elsewhere.
   A `with \"java\" do ... end` block is also exempt: everything unresolved
   inside one is deliberately typed Any (the java-interop dynamic escape
   hatch -- see `__with_java__` in check-statement's :with case), and its
   whole documented idiom is recovering a concrete type right there, e.g.
   `let t: Thread := Thread.new(task)`. That's a different kind of Any than
   `Map[String, Any].get(...)` -- an interop boundary standing in for a type
   the checker simply doesn't track, not a genuinely-unknown runtime shape --
   so narrowing it implicitly doesn't defeat anything the checker could have
   caught anyway."
  [env target-type val-type]
  (and (not (env-lookup-var env "__with_java__"))
       (= (normalize-type (expand-type-aliases env val-type)) "Any")
       (let [tt (normalize-type (expand-type-aliases env target-type))]
         (and (or (string? tt) (and (map? tt) (not= "Function" (:base-type tt))))
              (not= tt "Any")
              (not (and (string? tt) (is-generic-type-param? env tt)))))))

(defn narrows-any?
  "Whether a slot of type FROM, when it is Any or ?Any, is narrowed into TO,
   for conforming one signature to another (an override to the routine it
   redefines, a function value to a Function type). Unlike
   any-into-concrete-without-convert?, which governs binding a value, a
   generic parameter or a Function type counts as narrower than Any here:
   `take(x: E)` cannot redefine `take(x: Any)`, since E may be Integer. The
   outer `?` on both sides is ignored, because whether nil may flow is
   types-compatible?'s question, so `?Any` into `?Integer` is caught as well
   as `Any` into `Integer`. A Void target narrows nothing: a procedure-style
   `fn (x: Integer) do ... end` (typed as returning Any) is a
   Function(Integer): Void, whose result is discarded."
  [env to from]
  (let [base #(let [t (normalize-type (expand-type-aliases env %))]
                (if (and (map? t) (:detachable t) (not (:param-types t))
                         (empty? (or (:type-params t) (:type-args t))))
                  (:base-type t)
                  t))
        to (base to)]
    (boolean (and (not (env-lookup-var env "__with_java__"))
                  (= (base from) "Any")
                  (not= to "Any")
                  (not= to "Void")))))

(defn- throw-any-narrowing-error!
  [what target-type]
  (throw (ex-info (str "Cannot implicitly narrow Any to " what)
                  {:error (type-error
                           (str "Cannot assign Any to " what " of type "
                                (display-type target-type)
                                " without narrowing it first. Use `convert ... to "
                                "<name>: " (display-type target-type) " then ... end`."))})))

(defn- let-shadowed?
  "True when TARGET was introduced by a `let` reachable from ENV — i.e. a
   local (or an enclosing block's local) currently shadows any same-named
   field. `:let-names` is per-env (see check-let), fresh for each nested
   block/routine, and only `let` ever adds to it — a field bound by
   bind-visible-class-fields! never does — so walking every env from ENV up
   to the root and checking each one's own set is exactly the same shadowing
   check env-lookup-var itself performs to resolve TARGET's *type*, applied
   here to answer whether that resolution would land on a local rather than
   the field lookup-class-field-member finds independently of scope."
  [env target]
  (loop [e env]
    (cond
      (nil? e) false
      (contains? @(:let-names e) target) true
      :else (recur (:parent e)))))

(defn- predeclared-binding?
  "True when TARGET, as seen from ENV, is a predeclared name (`console`,
   `program`) not shadowed by anything nearer: the nearest env that binds
   it is the root, where the predeclared `let` put it."
  [env target]
  (let [root (env-root env)]
    (and (contains? @(:predeclared root) target)
         (loop [e env]
           (cond
             (nil? e) false
             (contains? @(:vars e) target) (identical? e root)
             :else (recur (:parent e)))))))

(defn check-assignment
  "Check an assignment statement"
  [env {:keys [target value] :as stmt}]
  (when (predeclared-binding? env target)
    (let [msg (str "Cannot assign to " target ": it is predeclared, and read-only. "
                   "To use a different value, declare your own with "
                   "`let " target " := ...` instead.")]
      (throw (ex-info msg {:error (type-error msg)}))))
  (when-let [current-class (env-lookup-var env "__current_class__")]
    (when (lookup-class-constant env current-class target)
      (throw (ex-info (str "Cannot assign to constant: " target)
                      {:error (type-error (str "Cannot assign to constant: " target))})))
    (when (and (not (let-shadowed? env target))
               (lookup-class-field-member env current-class target current-class))
      (let [field-member (lookup-class-field-member env current-class target current-class)]
        (when (and (:once? field-member) (not (env-lookup-var env "__in_constructor__")))
          (throw (ex-info (str "Cannot assign to once field outside constructor: " target)
                          {:error (type-error (str "'" target "' is a once field and can only be assigned in a constructor"))})))
        ;; Bare `f := v` (implicit self) names the same assignment as
        ;; `this.f := v` — check-member-assign (the explicit-receiver path)
        ;; already confines a field write to its declaring class regardless
        ;; of receiver; this path used to skip that check entirely, so the
        ;; bare spelling of an inherited field silently bypassed it, letting
        ;; a subclass mutate a parent's field (and any contract or invariant
        ;; guarding it) without going through the parent's own routines.
        (when-not (class-own-access? env current-class (:declaring-class field-member))
          (throw (ex-info (str "Cannot assign to field " target)
                          {:error (field-write-error target (:declaring-class field-member))}))))))
  (let [var-type (env-lookup-var env target)
        val-type (if var-type
                   (check-expression-with-expected env value var-type)
                   (check-expression env value))
        current-class (env-lookup-var env "__current_class__")]
    (when *effects*
      (cond
        (and current-class (not (let-shadowed? env target))
             (lookup-class-field-member env current-class target current-class))
        (change! (str "assigns the field " target) (:dbg/line stmt)
                 (some? (env-lookup-var env "__in_constructor__")))
        (env-lookup-global env target)
        (change! (str "assigns the top-level variable " target) (:dbg/line stmt) false)))
    ;; `qs := raw`, `result := raw`: every element is narrowed. And
    ;; `q := v` on a local or global declared `Quantity` (or `?Quantity`)
    ;; narrows `v` into it: only its `let` was checked, so `q` could come to
    ;; hold anything, and every later site that trusts a value already typed
    ;; `Quantity` (record-refinement-site!'s ACTUAL) would let it through. A
    ;; field is checked by the walker (narrow-field-assignment), `result` as
    ;; the routine returns (add-param-return-checks).
    (when var-type
      (let [field? (when-let [current-class (env-lookup-var env "__current_class__")]
                     (and (not (let-shadowed? env target))
                          (lookup-class-field-member env current-class target current-class)))]
        (record-refinement-site! env value var-type val-type
                                 (boolean (or field? (#{"result" "Result"} target))))
        ;; Only where the assignment itself is checked: `result` is checked
        ;; as the routine returns, so it may hold anything until then.
        (when-not (or field? (#{"result" "Result"} target) (:arrow-result stmt))
          (check-constant-refinement! env var-type value))))
    (when-not var-type
      (if (and (env-lookup-var env "__current_class__")
               (env-lookup-global env target))
        (throw (ex-info (str "Cannot assign to global: " target)
                        {:error (type-error
                                 (str "'" target "' is a top-level global and is read-only "
                                      "inside a function or class body."))}))
        (throw (ex-info (str "Undefined variable: " target)
                        {:error (type-error (str "Undefined variable: " target))}))))
    (when (any-into-concrete-without-convert? env var-type val-type)
      (throw-any-narrowing-error! (if (:arrow-result stmt)
                                    "the result of this function"
                                    (str "variable '" target "'"))
                                  var-type))
    (when-not (types-compatible? env val-type var-type)
      (throw (ex-info (str "Type mismatch in assignment to " target)
                      {:error (type-error
                               (if (:arrow-result stmt)
                                 ;; `fn (x) => e`: no `result` in sight
                                 (str "This function's result should be " (display-type var-type)
                                      ", but the expression after `=>` is " (display-type val-type) "."
                                      (or (conversion-hint val-type var-type (:value stmt)) ""))
                                 (assignment-mismatch-message env (str "variable '" target "'")
                                                              val-type var-type (:value stmt))))})))
    ;; Keep nil-check narrowing in step with the assignment: a value that may
    ;; be nil undoes it for every block containing this one. One that cannot
    ;; be nil leaves it standing.
    (when (and (detachable-type? (normalize-type var-type))
               (or (= val-type "Nil") (detachable-type? (normalize-type val-type))))
      (env-kill-non-nil! env target))
    ;; Any assignment undoes what was known of the variable's range. For
    ;; `nex verify`, the value assigned, worked out from what was known
    ;; before it, takes its place.
    (when (string? target)
      (let [known (when *call-sites* (range-env env (static-contracts/names-read value) true))]
        (env-kill-facts! env target)
        (learn-value! env target value known)))
    (when (= target "result")
      (maybe-update-spawn-result! env val-type))))

(defn- anonymous-function-provisional-signature
  "A Function(...) type for an :anonymous-function EXPR, computed directly
   from its own (possibly still-unannotated) :params/:return-type — the
   same shape check-expr-anonymous-function's own return value uses (see
   there). check-let registers this as NAME's type BEFORE the closure's
   own body is type-checked, so a self-referential call inside that body
   (`let fact := fn(n) do ... fact(n-1) ... end`) resolves NAME as an
   ordinary Function-valued local — exactly like calling any other local
   holding a Function value, which check-call already supports; the only
   missing piece was NAME simply not being in scope yet while its own
   body was checked. An untyped param/return falls back to \"Any\", same
   as everywhere else an omission reaches this point unresolved -- a
   recursive call still type-checks, just with less precision, rather
   than failing to resolve NAME at all."
  [expr]
  {:base-type "Function"
   :param-types (mapv (fn [p] {:name (:name p) :type (or (:type p) "Any")}) (:params expr))
   :return-type (or (:return-type expr) "Any")})

(defn- shadowed-closure-let-names
  "Every name declared more than once anywhere in STMTS — as a :let (at
   any depth) or as an :anonymous-function's own parameter — mirroring
   nex.lower/shadowed-anywhere-names exactly, and needed for the identical
   reason on the typechecking side: register-closure-let-signatures!
   below has no scope tracking of its own, so without this it could not
   tell a closure's own same-named parameter, or an unrelated nested
   `let` reusing the name, from a genuine mutual-recursion reference.
   Left unexcluded, such a name type-checked as a resolvable Function
   value on the strength of THIS pre-registration alone, while the
   lowering side's own, separately-added shadow guard (for the identical
   reason) correctly declined to back it with a real box — a program that
   type-checked but then read an uninitialized/incorrect value at
   runtime, worse than the plain rejection ordinary sequential-let
   semantics (rule 4.16) would have given it. Excluding the name here
   restores exactly that: check-let's own ordinary, unmodified handling,
   which correctly rejects a genuine forward reference to it."
  [stmts]
  (->> (aw/maps stmts)
       (keep (fn [n]
               (case (:type n)
                 :let (:name n)
                 :anonymous-function (seq (keep :name (:params n)))
                 nil)))
       (mapcat (fn [n] (if (coll? n) n [n])))
       frequencies
       (keep (fn [[name n]] (when (> n 1) name)))
       set))

(defn- register-closure-let-signatures!
  "Pre-register every DIRECT closure-literal `:let` in STMTS (not
   descending into nested if/loop/match/etc. bodies — those are checked in
   their own child env by their own check-* function, which calls
   check-statements again there) with a provisional Function(...) signature,
   BEFORE any of STMTS is type-checked. Excludes any name shadowed
   elsewhere in STMTS (see shadowed-closure-let-names) — mutual/self
   recursion under that name simply does not apply, falling back to
   check-let's own ordinary (unmodified) handling of it.

   This is the multi-name analog of check-let's own single-name
   pre-registration: `let is_even := fn(n) do ... is_odd(n - 1) ... end`
   declared before `let is_odd := fn(n) do ... end` needs `is_odd` already
   resolvable while checking `is_even`'s body — not just a closure seeing
   itself, but one closure seeing a SIBLING declared later in the same
   block, exactly how ordinary top-level `function is_even(...) ... end` /
   `function is_odd(...) ... end` already resolve each other regardless of
   order (check-program registers every function's signature before
   checking any body — this gives closures the same guarantee).

   Written into ENV's own :pending-closure-signatures, NOT :vars — unlike
   an earlier version of this function, which called env-add-var directly
   and so made every one of these names resolvable from ANYWHERE in STMTS,
   including an ordinary (non-closure) statement that runs BEFORE the
   `:let` in question. That let a ordinary statement call a closure that
   does not exist yet at that point in execution (`result := b(1.0)` before
   `let b := fn(...) ... end`) sail through type-checking as if `b` were
   already bound, then crash opaquely much later, at lowering time, once
   nex.lower's own AST-only rewrite (which has no such registration at all)
   failed to resolve it. :vars is where check-expr-anonymous-function reads
   these back FROM — see its own comment — promoting them into a closure's
   own body-checking env specifically, which is the one place \"reference a
   sibling regardless of order\" is actually meant to apply."
  [env stmts]
  (let [shadowed (shadowed-closure-let-names stmts)]
    (doseq [stmt stmts]
      (when (and (map? stmt) (= :let (:type stmt)) (string? (:name stmt))
                 (not (contains? shadowed (:name stmt)))
                 (map? (:value stmt)) (= :anonymous-function (:type (:value stmt))))
        (swap! (:pending-closure-signatures env) assoc (:name stmt)
               (or (:var-type stmt) (anonymous-function-provisional-signature (:value stmt))))))))

(defn- collect-pending-closure-signatures
  "Every pending closure-let signature (see register-closure-let-signatures!)
   reachable from ENV, walking outward through :parent — a closure nested
   inside another closure still needs to see an outer block's own
   mutually-recursive siblings, not just its immediate one. Merged
   outermost-first so an inner block's own entry wins any (already-rare,
   already-excluded-by-shadowing) name collision."
  [env]
  (loop [e env, acc {}]
    (if e
      (recur (:parent e) (merge (into {} @(:pending-closure-signatures e)) acc))
      acc)))

(defn check-statements
  "Check STMTS in ENV in order, first pre-registering every direct
   closure-literal `:let` (see register-closure-let-signatures!) so
   mutually (or self-) recursive closures resolve each other regardless of
   declaration order. Used at the scopes where this matters in practice —
   top-level statements, a function/method body, a constructor body — not
   at every single statement-list site in the checker (an if/loop/match
   branch's own body still calls check-statement directly, one statement
   at a time): a closure declared inside a conditional/loop branch is a
   narrower, rarer case, deliberately left with the ordinary sequential-
   let behavior rather than widening this change to every call site."
  [env stmts]
  (register-closure-let-signatures! env stmts)
  (register-assigned-names! env stmts)
  (doseq [stmt stmts]
    (check-statement env stmt)))

(defn- conversion-hint
  "How to turn a VAL-TYPE value into a TARGET-TYPE one, for the mix-ups
   beginners make most, or nil. VALUE is the expression being assigned: an
   Integer division gets its own explanation, since `7 / 2` looking like 3.5
   is the usual reason for putting it in a Real."
  [val-type target-type value]
  (let [integer? #{"Integer" "Integer16" "Integer32" "Integer64" "Byte"}
        [v t] [(display-type val-type) (display-type target-type)]]
    (cond
      (and (integer? v) (= t "Real") (= :binary (:type value)) (= "/" (:operator value)))
      (str " `/` between Integers keeps only the whole part (7 / 2 is 3). For a Real"
           " result, convert one side first: `" (or (short-source (:left value)) "a")
           ".to_real / " (or (short-source (:right value)) "b") "`.")

      (and (integer? v) (= t "Real"))
      " To use an Integer as a Real, convert it with `.to_real`."

      (and (= v "Real") (integer? t))
      " To turn a Real into an Integer, round it with `.round`."

      (and (or (integer? v) (= v "Real")) (= t "String"))
      " To make text from a number, use `.to_string`."

      ;; not for a literal that plainly isn't a number, like "five"
      (and (= v "String") (or (integer? t) (= t "Real"))
           (not (and (= :string (:type value))
                     (not (re-matches #"\s*-?\d+(\.\d+)?\s*" (str (:value value)))))))
      (str " To read a number from text, use `.to_" (if (= t "Real") "real" "integer") "`."))))

(defn- assignment-mismatch-message
  "The error for assigning a VAL-TYPE VALUE to WHAT (\"variable 'x'\",
   \"field 'v'\"), which has TARGET-TYPE."
  [env what val-type target-type value]
  (str "Cannot assign " (display-type val-type) " to " what " of type "
       (display-type target-type) "."
       (or (assignment-raw-generic-hint env val-type target-type value)
           (conversion-hint val-type target-type value))))

(defn- argument-mismatch-message
  "The error for passing an ARG-TYPE value as parameter PARAM-NAME (of type
   PARAM-TYPE) of ROUTINE."
  [env param-name routine arg-type param-type arg]
  (str "Argument `" param-name "` of "
       ;; `callN` is how a function value is invoked, not a name the reader wrote
       (if (re-matches #"call\d+" (str routine)) "the function" (str "`" routine "`"))
       " should be " (display-type param-type)
       ", but got " (display-type arg-type) "."
       (or (assignment-raw-generic-hint env arg-type param-type arg)
           (conversion-hint arg-type param-type arg))))

(declare check-let*)

(defn check-let
  "Check a let statement"
  [env {:keys [name var-type value synthetic] :as stmt}]
  ;; For `nex verify`, what is known of VALUE, before NAME (which it may
  ;; read, as the variable NAME shadows) is bound.
  (let [known (when *call-sites* (range-env env (static-contracts/names-read value) true))
        r (check-let* env stmt)]
    (learn-value! env name value known)
    r))

(defn- check-let*
  [env {:keys [name var-type value synthetic] :as stmt}]
  ;; No two `let` declarations in the same block may bind the same identifier.
  ;; `:let-names` is per-env, so a nested block (its own env) may still shadow.
  ;; Compiler-synthesised lets (e.g. an across cursor) are exempt.
  (when (:predeclared stmt)
    (swap! (:predeclared (env-root env)) conj name))
  (when (and (not synthetic) (string? name) (:let-names env))
    (if (contains? @(:let-names env) name)
      (let [msg (str "Duplicate local variable '" name "' declared in the same block. "
                     "A nested block may shadow an outer binding, but two declarations "
                     "in one block may not share a name.")]
        (throw (ex-info msg {:error (type-error msg)})))
      (swap! (:let-names env) conj name)))
  ;; A closure literal may reference its OWN let-bound name recursively —
  ;; register NAME with a provisional signature before checking VALUE, not
  ;; after, so `fact` resolves inside its own body. Every other :let RHS
  ;; keeps ordinary sequential-let semantics (an outer `x` is what `let x
  ;; := x + 1` sees, never the new binding); this is a deliberate, narrow
  ;; exception for the one case where seeing yourself is exactly the point
  ;; (the same convention a JS named function expression's own name gets
  ;; inside its own body). Harmless if VALUE never actually calls itself —
  ;; this only ever makes NAME resolve somewhere it previously did not.
  (when (and (string? name) (map? value) (= :anonymous-function (:type value)))
    (env-add-var env name (or var-type (anonymous-function-provisional-signature value))))
  (let [val-type (if var-type
                   (check-expression-with-expected env value var-type)
                   (check-expression env value))
        inferred-type (or var-type val-type)]
    ;; `let qs: Array[Quantity] := raw`: every element is narrowed.
    (when var-type
      (record-refinement-site! env value var-type val-type true))
    (when-not inferred-type
      (throw (ex-info (str "Type annotation required for variable '" name "'")
                      {:error (type-error
                               (str "Type annotation required for variable '" name
                                    "'. Use: let " name ": <Type> := ..."))})))
    (when var-type
      (validate-type-annotation env var-type))
    (when (any-into-concrete-without-convert? env inferred-type val-type)
      (throw-any-narrowing-error! (str "variable '" name "'") inferred-type))
    (when-not (types-compatible? env val-type inferred-type)
      (throw (ex-info (str "Type mismatch in let binding for " name)
                      {:error (type-error
                               (assignment-mismatch-message env (str "variable '" name "'")
                                                            val-type inferred-type value))})))
    (env-add-var env name inferred-type)
    ;; After NAME is bound, so the code after a rejected `let` still sees it.
    (when-not (#{"result" "Result"} name)
      (check-constant-refinement! env var-type value))
    ;; A mark or a fact already in this env for NAME was about the variable
    ;; this one shadows.
    (swap! (:non-nil-vars env) disj name)
    (swap! (:facts env) dissoc name)
    (swap! (:values env) dissoc name)
    (swap! (:conditions env) #(into {} (remove (fn [[_ c]] (contains? (:names c) name))) %))
    (when (and synthetic
               (string? name)
               (str/starts-with? name "__across_c_")
               (= :call (:type value))
               (= "cursor" (:method value))
               (empty? (:args value)))
      ;; Through any alias, so `across v` over a `Vector = Array[Real]`
      ;; yields Reals, not Any.
      (env-add-across-cursor env name (cursor-item-type env (expand-type-aliases env (check-expression env (:target value))))))
    (when (= name "result")
      (maybe-update-spawn-result! env inferred-type))))

(declare body-may-complete-normally?)

(defn- learn-from-the-one-way-through!
  "When only one branch of `if` statement STMT can complete normally, as
   after `if n <= 0 then raise \"...\" end`, the code after it is reached
   only through that branch: learn in ENV that the conditions before it were
   false and its own true, then forget what the branch assigns."
  [env {:keys [condition then elseif else]}]
  (let [branches (concat [{:conditions [[condition true]] :body then}]
                         (map-indexed (fn [i clause]
                                        {:conditions (conj (mapv #(vector % false)
                                                                 (cons condition (map :condition (take i elseif))))
                                                           [(:condition clause) true])
                                         :body (:then clause)})
                                      elseif)
                         [{:conditions (mapv #(vector % false) (cons condition (map :condition elseif)))
                           :body (or else [])}])
        through (filter #(body-may-complete-normally? (:body %)) branches)]
    (when (= 1 (count through))
      (let [{:keys [conditions body]} (first through)]
        (doseq [[c polarity] conditions]
          (learn-facts! env c polarity))
        (doseq [n (:all (assigned-names-in body))]
          (env-kill-facts! env n))))))

(defn check-if
  "Check an if statement"
  [env {:keys [condition then elseif else] :as stmt}]
  ;; A condition's guard bindings (`if convert a to c: C`) belong to the
  ;; branches (apply-condition-branch-refinement! adds them there), not to
  ;; the code after the `if`: check it in a scope of its own, or `c` would
  ;; outlive the `if` here while the compiled backend (rightly) scopes it to
  ;; the `if`. A convert nested deeper (`if f(convert a to d: Dog)`) still
  ;; binds for the rest of the scope, as in any other statement.
  (let [cond-type (check-condition (make-type-env env) condition)]
    (doseq [{:keys [var-name target-type]} (nested-convert-nodes condition)]
      (env-add-var env var-name (detachable-version target-type)))
    (when-not (= cond-type "Boolean")
      (throw (ex-info "If condition must be Boolean"
                      {:error (type-error
                               (str "If condition must be Boolean, got " cond-type))}))))
  ;; The branches are alternatives: check-exclusive-branches! keeps an
  ;; assignment in one from undoing a nil check for the others.
  (let [else-chain-env (doto (make-type-env env)
                         (apply-condition-branch-refinement! condition :else))
        then-branch (fn []
                      (let [then-env (make-type-env env)]
                        (apply-condition-branch-refinement! then-env condition :then)
                        (doseq [stmt then]
                          (check-statement then-env stmt))))
        ;; Each elseif's condition is checked in the env left by the ones
        ;; before it failing; its body, and the final else, are branches.
        [elseif-branches final-else-env]
        (reduce
         (fn [[branches residual-env] clause]
           (let [ei-cond-type (check-condition (make-type-env residual-env) (:condition clause))]
             (when-not (= ei-cond-type "Boolean")
               (throw (ex-info "Elseif condition must be Boolean"
                               {:error (type-error
                                        (str "Elseif condition must be Boolean, got " ei-cond-type))}))))
           [(conj branches
                  (fn []
                    (let [elseif-env (make-type-env residual-env)]
                      (apply-condition-branch-refinement! elseif-env (:condition clause) :then)
                      (doseq [stmt (:then clause)]
                        (check-statement elseif-env stmt)))))
            (doto (make-type-env residual-env)
              (apply-condition-branch-refinement! (:condition clause) :else))])
         [[] else-chain-env]
         elseif)]
    (check-exclusive-branches!
     env
     (cond-> (into [then-branch] elseif-branches)
       else (conj (fn []
                    (doseq [stmt else]
                      (check-statement final-else-env stmt))))))
    (learn-from-the-one-way-through! env stmt)))

(defn check-loop
  "Check a `from ... until ... [invariant ...] [variant ...] do ... end`
   loop statement (also how `repeat`/`across` desugar — see
   nex.walker/handle-repeat-statement and handle-across-statement).

   The AST key for the exit test is `:until`, not `:condition` — every
   loop-node producer in nex.walker (handle-loop-statement,
   handle-repeat-statement, handle-across-statement) has always used
   `:until`; this function's own destructure named the wrong key, so `(when
   condition ...)` never ran and no loop's until/invariant/variant clause
   was ever type-checked: not for well-typedness (a non-Boolean until
   test), and not even for basic soundness (an undefined variable
   referenced only inside one). A bad reference there surfaced, if at all,
   only much later and far less clearly — an opaque \"Unable to infer
   expression type during lowering\" internal-compiler-error report on a
   program that should have failed type-checking outright."
  [env {:keys [init until variant invariant body] :as stmt}]
  (let [loop-env (make-type-env env)
        ;; `across ... after seen`: seen can be used only in the invariant
        seen (set (keep #(when (:after-of %) (:name %)) init))
        _ (binding [*seen-names* (apply disj *seen-names* seen)]
            (doseq [s init] (check-statement loop-env s)))
        ;; Everything from here runs again, for state conditions.
        span (open-span!)]
    (binding [*seen-names* (into *seen-names* seen)]
    ;; The body runs again after its own assignments, so a nil check or a
    ;; fact from before the loop no longer holds for anything the body
    ;; assigns.
    (doseq [n (:all (assigned-names-in body))]
      (env-kill-non-nil! loop-env n)
      (env-kill-facts! loop-env n))
    (when until
      (let [cond-type (check-expression loop-env until)]
        (when-not (or (= cond-type "Boolean") (= cond-type "Void"))
          (throw (ex-info "Loop until condition must be Boolean"
                          {:error (type-error
                                   (str "Loop until condition must be Boolean, got "
                                        (display-type cond-type)))})))))
    (binding [*seen-names* (apply disj *seen-names* seen)]
      (doseq [{:keys [condition]} invariant]
        (let [cond-type (check-contract-condition loop-env condition)]
          (when-not (= cond-type "Boolean")
            (throw (ex-info "Loop invariant must be Boolean"
                            {:error (type-error
                                     (str "Loop invariant must be Boolean, got "
                                          (display-type cond-type)))}))))))
    (when variant
      (let [variant-type (check-expression loop-env variant)]
        (when-not (= (attachable-type variant-type) "Integer")
          (throw (ex-info "Loop variant must be Integer"
                          {:error (type-error
                                   (str "Loop variant must be Integer, got "
                                        (display-type variant-type)))})))))
    ;; The body runs only once `until` is false, and the loop ends only once
    ;; it is true. Anything the body assigns has lost its facts above, and
    ;; the invariant is checked before `until` is.
    (when until
      (learn-facts! loop-env until false))
    (doseq [stmt body] (check-statement loop-env stmt)))
    (close-span! span)
    (when until
      (learn-facts! env until true))))

(defn- select-clause-op
  [expr]
  (when (and (map? expr) (= :call (:type expr)))
    expr))

(defn- check-select-clause-body
  "Check a select clause's body statements in a fresh scope, optionally binding
   the `as <name>` alias to the channel/task element type."
  [env alias alias-type body]
  (let [body-env (make-type-env env)]
    (when alias
      (env-add-var body-env alias alias-type))
    (doseq [stmt body]
      (check-statement body-env stmt))))

(defn- check-select-task-clause
  [env method args alias body type-args]
  (when-not (= method "await")
    (throw (ex-info "select task clauses support only Task.await"
                    {:error (type-error "select task clauses support only Task.await")})))
  (when (seq args)
    (throw (ex-info "Task.await in select takes no arguments"
                    {:error (type-error "Task.await in select takes no arguments")})))
  (check-select-clause-body env alias (or (first type-args) "Any") body))

(defn- check-select-channel-receive-clause
  [env method args alias body type-args]
  (cond
    (= method "try_receive")
    (when (seq args)
      (throw (ex-info "Channel.try_receive takes no arguments"
                      {:error (type-error "Channel.try_receive takes no arguments")})))

    (= method "receive")
    (when (> (count args) 1)
      (throw (ex-info "Channel.receive expects 0 or 1 arguments"
                      {:error (type-error "Channel.receive expects 0 or 1 arguments")}))))
  (when (= 1 (count args))
    (let [timeout-type (check-expression env (first args))]
      (when-not (= (attachable-type timeout-type) "Integer")
        (throw (ex-info "Channel.receive timeout must be Integer"
                        {:error (type-error
                                 (str "Channel.receive timeout must be Integer, got "
                                      (display-type timeout-type)))})))))
  (check-select-clause-body env alias (or (first type-args) "Any") body))

(defn- check-select-channel-send-clause
  [env method args alias body type-args]
  (cond
    (= method "try_send")
    (when-not (= 1 (count args))
      (throw (ex-info "Channel.try_send expects 1 argument"
                      {:error (type-error "Channel.try_send expects 1 argument")})))

    (= method "send")
    (when-not (<= 1 (count args) 2)
      (throw (ex-info "Channel.send expects 1 or 2 arguments"
                      {:error (type-error "Channel.send expects 1 or 2 arguments")}))))
  (when alias
    (throw (ex-info "send clauses cannot bind a value"
                    {:error (type-error "send clauses cannot use 'as <name>'")})))
  (let [arg-type (check-expression env (first args))
        elem-type (or (first type-args) "Any")]
    (when (any-into-concrete-without-convert? env elem-type arg-type)
      (throw-any-narrowing-error! (str "the Channel." method " argument") elem-type))
    (when-not (types-compatible? env arg-type elem-type)
      (throw (ex-info (str "Channel." method " argument type mismatch")
                      {:error (type-error
                               (str "Expected " (display-type elem-type)
                                    ", got " (display-type arg-type)))})))
    (when (= 2 (count args))
      (let [timeout-type (check-expression env (second args))]
        (when-not (= (attachable-type timeout-type) "Integer")
          (throw (ex-info "Channel.send timeout must be Integer"
                          {:error (type-error
                                   (str "Channel.send timeout must be Integer, got "
                                        (display-type timeout-type)))})))))
    (let [body-env (make-type-env env)]
      (doseq [stmt body]
        (check-statement body-env stmt)))))

(defn- check-select-clause
  [env {:keys [expr alias body]}]
  (let [{:keys [target method args]} (or (select-clause-op expr)
                                         (throw (ex-info "select clause must be a channel or task operation"
                                                         {:error (type-error "select clause must be a channel send/receive call or task await call")})))
        target-type (check-expression env target)
        normalized-target (normalize-type target-type)
        base-type (if (map? normalized-target) (:base-type normalized-target) normalized-target)
        type-args (when (map? normalized-target)
                    (or (:type-params normalized-target) (:type-args normalized-target)))]
    (case base-type
      "Task"
      (check-select-task-clause env method args alias body type-args)

      "Channel"
      (case method
        ("receive" "try_receive")
        (check-select-channel-receive-clause env method args alias body type-args)

        ("send" "try_send")
        (check-select-channel-send-clause env method args alias body type-args)

        (throw (ex-info "select clauses support only Channel send/receive or Task.await operations"
                        {:error (type-error
                                 "select clauses support only send, try_send, receive, try_receive, and Task.await")})))

      (throw (ex-info "select clause target must be a Channel or Task"
                      {:error (type-error
                               (str "select clause target must be Channel or Task, got "
                                    (display-type normalized-target)))})))))

(defn check-select
  [env {:keys [clauses else timeout]}]
  (doseq [clause clauses]
    (check-select-clause env clause))
  (when timeout
    (let [duration-type (check-expression env (:duration timeout))]
      (when-not (= (attachable-type duration-type) "Integer")
        (throw (ex-info "select timeout must be Integer"
                        {:error (type-error
                                 (str "select timeout must be Integer, got "
                                      (display-type duration-type)))})))
      (let [timeout-env (make-type-env env)]
        (doseq [stmt (:body timeout)]
          (check-statement timeout-env stmt)))))
  (when else
    (let [else-env (make-type-env env)]
      (doseq [stmt else]
        (check-statement else-env stmt)))))

(defn- find-sealed-subclasses
  "Return the names of all classes in env that directly inherit from
   sealed-class-name. Reads :true-name over :name (falling back when absent)
   so a class also reachable through a qualified-only registration (Phase 3,
   :name there is the qualified string — see check-program's
   qualified-class-defs) is counted once, under its real bare name, not as an
   extra variant.

   Matches a heir's :parent through class-name-identity, not raw `=` — a
   heir declared with a QUALIFIED `inherit` clause (`inherit flex/Shape`,
   walked to the :parent string \"flex.Shape\") is exactly as much a variant
   of bare `Shape` as one declared `inherit Shape` directly, the same
   identity class-subtype? and ancestor-instantiation already normalize for
   ordinary and generic subtyping. Without this, such a heir was silently
   missing from `known` here, so check-match's exhaustiveness check never
   flagged it as an uncovered variant — a `match` on a sealed type could
   omit a real variant entirely and still compile, so long as that variant
   happened to be reached through a qualified `inherit`."
  [env sealed-class-name]
  (let [sealed-identity (class-name-identity env sealed-class-name)]
    (->> (visible-class-defs env)
         (filter (fn [class-def]
                   (some #(= (class-name-identity env (:parent %)) sealed-identity)
                         (:parents class-def))))
         (map #(or (:true-name %) (:name %)))
         set)))

(defn match-clause-binding-type
  "Reconstruct a match clause's type with generic arguments carried over from the
  matched subject. Given subject `Parent[A…]` and clause class `C` declared
  `C[G…] inherit Parent[P…]`, map each `Gᵢ` to the subject arg at the position
  where `Pⱼ = Gᵢ`. Falls back to the bare class name when it cannot be resolved
  (raw subject, unknown class, or an indirect/ mismatched inherit).

  Matches `C`'s own `:parent` entry through class-name-identity, not raw `=`
  — `C` may declare `inherit path/Parent[P…]` (a qualified reference,
  walked to a :parent string like \"path.Parent\") while SUBJECT-BASE is the
  bare `Parent` the enclosing function actually matched on, or vice versa.
  Both spellings name the same class; without normalizing here, this fell
  through to the bare-class-name fallback and every generic field on the
  bound clause variable came back erased to \"Any\" instead of the subject's
  real element type — the same identity gap already fixed for ordinary and
  generic subtyping (class-subtype?, ancestor-instantiation) and sealed
  match exhaustiveness (find-sealed-subclasses), one level up in generic
  binding-type reconstruction."
  [env subject-type class-name]
  (let [subject (normalize-type subject-type)
        subject-base (if (map? subject) (:base-type subject) subject)
        subject-args (when (map? subject) (or (:type-args subject) (:type-params subject)))
        class-def (when (string? class-name) (env-lookup-class env class-name))
        gparams (map :name (:generic-params class-def))]
    (if (and (seq subject-args) (seq gparams))
      (let [subject-base-identity (class-name-identity env subject-base)
            parent-entry (some #(when (= (class-name-identity env (:parent %)) subject-base-identity) %)
                               (:parents class-def))
            parent-args (map #(if (map? %) (:base-type %) %) (:generic-args parent-entry))]
        (if (and parent-entry (= (count parent-args) (count subject-args)))
          (let [name->arg (zipmap parent-args subject-args)]
            {:base-type class-name
             :type-args (mapv #(get name->arg % unknown-type-arg) gparams)})
          class-name))
      class-name)))

(defn- field-type-check-guaranteed?
  "True when narrowing FIELD into TARGET-TYPE is guaranteed to succeed --
   FIELD's own declared type on CLASS-NAME, with CLASS-NAME's generic
   parameters substituted per BINDING-TYPE's resolved type-args (the same
   substitution match-clause-binding-type already worked out for the bound
   variable itself — a generic variant's field is declared in terms of its
   own `T`, not the subject's real element type, so comparing it unsubstituted
   would reject e.g. `Ok2(value: Integer)` against `Result2[Integer, String]`
   even though `value` really is an Integer there), already satisfies
   TARGET-TYPE. That makes the field-type pattern this desugared from
   (nex.walker's top-level-field-type-checks) unable to actually fail, even
   though it still runs -- and binds the field -- via the same `convert`
   mechanism a genuinely narrowing one does. False (not proven, treated
   conservatively as fallible) when the field can't be found at all; that
   is a different, earlier error this pass doesn't need to duplicate."
  [env class-name binding-type {:keys [field target-type]}]
  (when-let [declared (lookup-class-field env class-name field)]
    (let [class-def (env-lookup-class env class-name)
          gparams (map #(type-name-string (:name %)) (:generic-params class-def))
          type-args (when (map? binding-type) (:type-args binding-type))
          resolved-declared (if (and (seq gparams) (seq type-args) (= (count gparams) (count type-args)))
                              (substitute-type-params declared (zipmap gparams type-args))
                              declared)
          resolved-base (let [n (normalize-type resolved-declared)]
                          (if (map? n) (:base-type n) n))]
      ;; types-compatible? is deliberately lenient for Any *as a source*
      ;; (an Any-typed value is allowed to flow anywhere, pending a runtime
      ;; check) -- exactly the leniency a real narrowing convert exists to
      ;; resolve, and exactly the case this predicate must call unproven:
      ;; still resolved (T substituted to Any, say) after generic
      ;; substitution is the one shape that can never be "guaranteed"
      ;; regardless of what types-compatible? would say about it.
      (and (not= resolved-base "Any")
           (types-compatible? env resolved-declared target-type)))))

(defn- clause-may-not-fire?
  "True when CLAUSE might not fire for its variant -- a real `if` guard, or
   a field-type pattern that isn't provably a no-op -- so it must not count
   toward match exhaustiveness. `:guard` itself (the AST that actually
   *runs*) is not the signal here: a field-type pattern's narrowing
   `convert` stays in `:guard` unconditionally (it is also how the pattern's
   binding gets its value), whether or not the checker can prove it always
   succeeds -- see nex.walker's :matchClause and top-level-field-type-checks
   for the full split -- including a nested `field: T(...)` (sub-patterns
   present), which contributes nothing to :field-type-checks and is instead
   signaled by :has-nested-field-pattern?, unconditionally treated as a
   real, unproven guard (proving it trivial would need this same reasoning
   applied one field deeper, which this pass does not attempt). BINDING-TYPE
   is the clause's own resolved bound-variable type (as check-match's main
   pass already computes it, per match-clause-binding-type) -- needed to
   substitute a generic variant's field type before comparing."
  [env {:keys [class-name explicit-guard? field-type-checks has-nested-field-pattern?]} binding-type]
  (or explicit-guard?
      has-nested-field-pattern?
      (some #(not (field-type-check-guaranteed? env class-name binding-type %)) field-type-checks)))

(defn check-match
  "Type-check a match statement over a sealed type."
  [env {:keys [expr clauses else]}]
  (let [expr-type (check-expression env expr)
        base-type-name (if (map? expr-type) (:base-type expr-type) expr-type)
        class-def (env-lookup-class env base-type-name)
        sealed? (and class-def (:sealed? class-def))]
    ;; Clauses (and the else) are alternatives; see check-exclusive-branches!.
    (check-exclusive-branches!
     env
     (cond->
      (mapv
       (fn [{:keys [class-name var-name bindings guard body generic-args]}]
        (fn []
      (when-not (or (= class-name base-type-name)
                    (class-subtype? env class-name base-type-name))
        (throw (ex-info (str "Match clause type " class-name
                             " is not a subclass of " base-type-name)
                        {:error (type-error
                                 (str class-name " is not a subclass of "
                                      base-type-name))})))
      ;; A clause naming type arguments must instantiate the subject's class
      ;; with the subject's own (generic arguments are invariant): with
      ;; `o: Opt[Integer]`, `Some[String](...)` can never match. An argument
      ;; that is a type parameter of the surrounding generic code is decided
      ;; at run time instead.
      (when (and (seq generic-args) (map? expr-type))
        (let [subject-args (vec (or (:type-args expr-type) (:type-params expr-type)))
              clause-args (ancestor-instantiation env class-name generic-args base-type-name #{})
              generic-param? #(or (declared-generic-param? env %) (is-generic-type-param? env %))]
          (when (and (seq subject-args)
                     clause-args
                     (= (count clause-args) (count subject-args))
                     (some (fn [[c a]]
                             (and (not (generic-param? c))
                                  (not (generic-param? a))
                                  (not (and (types-compatible? env c a)
                                            (types-compatible? env a c)))))
                           (map vector clause-args subject-args)))
            (let [clause-type (display-type {:base-type class-name :type-args (vec generic-args)})]
              (throw (ex-info (str "Match clause type " clause-type
                                   " does not conform to " (display-type expr-type))
                              {:error (type-error
                                       (str clause-type " does not conform to "
                                            (display-type expr-type)
                                            ": its type arguments differ, so this clause can never match"))}))))))
      (let [clause-env (make-type-env env)
            ;; Carry the subject's type arguments onto the bound variable so
            ;; `o.field` resolves with the real element types. An explicit
            ;; `C[...]` on the clause wins over inference.
            binding-type (if (seq generic-args)
                           {:base-type class-name :type-args generic-args}
                           (match-clause-binding-type env expr-type class-name))]
        (env-add-var clause-env var-name binding-type)
        (env-mark-non-nil clause-env var-name)
        ;; for nex.prove, as a `let` would be
        (when (and *routine-locals* (string? var-name))
          (swap! *routine-locals* update var-name (fnil conj #{})
                 (prove-kind env binding-type)))
        ;; Destructure bindings come into scope before the guard and body.
        (doseq [b bindings]
          (check-statement clause-env b))
        (when guard
          ;; check-condition, not check-expression: a pattern's guard is an
          ;; `and` chain whose later conjuncts read the variables its earlier
          ;; `convert`s bind (a nested pattern's sub-field reads, and the
          ;; explicit `if`, which nex.walker rewrites to read them too).
          (let [guard-type (check-condition clause-env guard)]
            (when-not (types-compatible? clause-env guard-type "Boolean")
              (throw (ex-info "Match guard must be Boolean"
                              {:error (type-error
                                       (str "Match guard must be Boolean, got "
                                            (display-type guard-type)))})))
            ;; The body runs only when the guard held, so refine it: a
            ;; `convert … to v: T` guard makes `v` a non-nil `T` in the body
            ;; (this is what lets a nested pattern narrow a field).
            (apply-condition-branch-refinement! clause-env guard :then)))
        (doseq [s body]
          (check-statement clause-env s)))))
       clauses)
      else (conj (fn [] (doseq [s else] (check-statement env s))))))
    (when (and sealed? (not else))
      ;; A clause that may not fire does not cover its variant -- see
      ;; clause-may-not-fire? for what that means once a field-type pattern
      ;; is in the mix (its guard-shaped `convert` doesn't automatically
      ;; disqualify a clause the way a real `if` guard does).
      ;; Resolved through env-lookup-class rather than read off the clause's
      ;; :class-name literally, so a qualified clause (`when finance/Ok(...)`,
      ;; docs/proposals/namespaces.md Phase 3 — walked to "finance.Ok") is
      ;; normalized to the same true bare identity ("Ok") find-sealed-subclasses
      ;; already reports in `known`; otherwise a qualified clause that in fact
      ;; covers its variant would still be flagged missing.
      (let [not-guarded (remove (fn [{:keys [class-name generic-args] :as clause}]
                                  (let [binding-type (if (seq generic-args)
                                                       {:base-type class-name :type-args generic-args}
                                                       (match-clause-binding-type env expr-type class-name))]
                                    (clause-may-not-fire? env clause binding-type)))
                                clauses)
            covered (set (keep (fn [{:keys [class-name]}]
                                 (let [cd (env-lookup-class env class-name)]
                                   (or (:true-name cd) (:name cd) class-name)))
                               not-guarded))
            known (find-sealed-subclasses env base-type-name)
            uncovered (set/difference known covered)]
        (when (seq uncovered)
          (throw (ex-info (str "Non-exhaustive match on sealed type " base-type-name)
                          {:error (type-error
                                   (str "Match on sealed type " base-type-name
                                        " does not cover all variants. Missing: "
                                        (str/join ", " (sort uncovered))))})))))))

(defn- check-with-java-block
  "A `with \"java\" ... end` block type-checks its body with `__with_java__`
   bound, then lifts every non-marker var the body declared back into the
   enclosing scope."
  [env stmt]
  (let [with-env (make-type-env env)]
    (env-add-var with-env "__with_java__" true)
    (doseq [s (:body stmt)]
      (check-statement with-env s))
    (doseq [[name type] @(:vars with-env)]
      (when-not (= name "__with_java__")
        (env-add-var env name type)))))

(defn- check-member-assign
  "Type-check `obj.field := v` / `this.field := v` / `super.field := v` /
   `ClassName.field := v`: resolve the field's owning class (the *parent* for
   `super`, the named class for an explicit ancestor), reject writes to a
   constant, to a `once` field outside a constructor, or to a field the
   *current* class does not itself declare — regardless of receiver spelling,
   a field write is confined to its declaring class, so only the class whose
   contracts and invariants govern the field can ever change it (Section
   4.9's Attachment note: this is exactly why an inherited attachable field
   can only be attached by delegating to a constructor of its declaring
   class, never by assigning it directly, however it is spelled) — and check
   the value against the field type."
  [env stmt]
  (change! (str "assigns the field " (:field stmt)) (:dbg/line stmt)
           (and (some? (env-lookup-var env "__in_constructor__"))
                (= :this (:type (:object stmt)))))
  (let [field-name (:field stmt)
        object-expr (:object stmt)
        current-class (env-lookup-var env "__current_class__")
        ;; `super.field := v` — `super` has its own node type, like `this`.
        ;; Detected directly here (rather than going through the generic
        ;; `check-expression env target-expr` call below, which would now
        ;; happily type it as the parent class — see the `:super` case in
        ;; `check-expression`) because the field-access checks below must run
        ;; as the resolved *parent*, not the lexically current class — the
        ;; point of `super.field := v` is writing a field only that ancestor
        ;; could otherwise touch directly.
        super-target? (and (map? object-expr) (= :super (:type object-expr)))
        super-parent-name (when super-target?
                            (resolve-super-parent-class-name env current-class))
        ;; `ClassName.field := v` — an explicit ancestor named outright,
        ;; mirroring the `Shape.describe`/`Shape.make(...)` qualified-call
        ;; form (Section 4.4). A bare identifier resolving to a real class
        ;; (env-lookup-class) is treated as naming that class here the same
        ;; way resolve-call-target-info already treats a call's own bare
        ;; identifier target — before it is ever considered a variable —
        ;; since the declaring-class check below rejects the write anyway
        ;; whenever the named class is not CURRENT-CLASS itself, there is no
        ;; ambiguity this could silently paper over.
        class-target? (and (not super-target?)
                           (map? object-expr)
                           (= :identifier (:type object-expr))
                           (env-lookup-class env (:name object-expr)))
        target-expr (or object-expr {:type :this})
        class-name (cond
                     super-target? super-parent-name
                     class-target? (:name object-expr)
                     :else (let [target-type (check-expression env target-expr)
                                 base-target-type (attachable-type target-type)]
                             (if (map? base-target-type)
                               (:base-type base-target-type)
                               base-target-type)))
        caller-class (if super-target? super-parent-name current-class)
        _ (when-not (or super-target? class-target? (= :this (:type target-expr)))
            (record-receiver-type! env stmt class-name))
        _ (when-not class-name
            (throw (ex-info "Field assignment target must be an object"
                            {:error (type-error "Field assignment target must be an object")})))
        _ (when (lookup-class-constant env class-name field-name)
            (throw (ex-info (str "Cannot assign to constant: " field-name)
                            {:error (type-error (str "Cannot assign to constant: " field-name))})))
        field-member (lookup-class-field-member env class-name field-name caller-class)
        _ (when (and (:once? field-member)
                     (not (env-lookup-var env "__in_constructor__")))
            (throw (ex-info (str "Cannot assign to once field outside constructor: " field-name)
                            {:error (type-error (str "'" field-name "' is a once field and can only be assigned in a constructor"))})))
        field-type (:field-type field-member)
        val-type (check-expression env (:value stmt))]
    (when-not field-type
      (throw (ex-info (str "Undefined field: " field-name)
                      {:error (type-error
                               (undefined-field-message
                                env class-name field-name caller-class nil true))})))
    ;; Write permission is always checked against the class whose code is
    ;; actually running (CURRENT-CLASS), never CALLER-CLASS — unlike
    ;; visibility just above, which correctly resolves `super.field` as the
    ;; parent would see it, allowing a write here would let a subclass reach
    ;; through `super`/`this`/any receiver and mutate a field only the
    ;; declaring class's own routines and constructors are meant to touch,
    ;; bypassing whatever contracts or invariants guard it there. So
    ;; `super.field := v` is rejected exactly like `this.field := v` for an
    ;; inherited field: writing is confined to the field's own declaring
    ;; class, with no explicit-receiver spelling exempted.
    (when-not (class-own-access? env current-class (:declaring-class field-member))
      (throw (ex-info (str "Cannot assign to field " field-name)
                      {:error (field-write-error field-name (:declaring-class field-member))})))
    (when (any-into-concrete-without-convert? env field-type val-type)
      (throw-any-narrowing-error! (str "field '" field-name "'") field-type))
    (when-not (types-compatible? env val-type field-type)
      (throw (ex-info (str "Type mismatch in assignment to " field-name)
                      {:error (type-error
                               (assignment-mismatch-message env (str "field '" field-name "'")
                                                            val-type field-type (:value stmt)))})))
    (record-refinement-site! env (:value stmt) field-type val-type true)))

(declare collect-illegal-retry)

(defn- kill-retried-narrowing!
  "Forget, before BODY is checked, that any name BODY or its RESCUE assigns is
   non-nil, and every fact about it, when RESCUE can `retry` BODY. BODY then
   runs again after those assignments, as a loop's does (see check-loop), so
   a nil check or a fact from before it no longer holds: for a routine's own
   body, not even one from its `require`, which is not checked again. A
   `retry` in a block nested in RESCUE that has a rescue of its own retries
   that block instead."
  [env body rescue]
  (when (seq (collect-illegal-retry rescue false))
    ;; For state conditions: the body may run again, up to the end of the
    ;; routine it is in (with-retry-spans).
    (when-let [id (open-span!)]
      (when *retry-spans* (swap! *retry-spans* conj id)))
    (doseq [n (:all (assigned-names-in [body rescue]))]
      (env-kill-non-nil! env n)
      (env-kill-facts! env n))))

(declare check-statement*)

(defn check-statement
  "Check a statement. The one that adds an element to the name `across
   ... after` gives sees that name (*seen-names*)."
  [env stmt]
  (if (and (map? stmt) (:contract-only stmt) (= :call (:type stmt)))
    (binding [*seen-names* (disj *seen-names* (:target stmt))]
      (check-statement* env stmt))
    (check-statement* env stmt)))

(defn- check-statement*
  [env stmt]
  (with-type-error-location
    stmt
    (fn []
      (when (and *current-function* (map? stmt) (#{:spawn :select :with} (:type stmt)))
        (note-impure! (str "uses " (name (:type stmt)))))
      (when (map? stmt)
        (case (:type stmt)
          :assign (check-assignment env stmt)
          :let (let [r (check-let env stmt)]
                 (when *expression-types* (record-let-type! env stmt))
                 (when (and *routine-locals* (string? (:name stmt)))
                   (swap! *routine-locals* update (:name stmt) (fnil conj #{})
                          (prove-kind env (env-lookup-var env (:name stmt)))))
                 r)
          ;; A bare-statement call is the one place a Void-returning call is
          ;; legitimate — its result is discarded, not used as a value — so
          ;; this goes through check-expression-value directly rather than
          ;; the Void-rejecting check-expression.
          :call (check-expression-value env stmt)
          :convert (check-expression env stmt)
          :spawn (check-expression env stmt)
          :if (check-if env stmt)
          :loop (check-loop env stmt)
          :select (check-select env stmt)
          :scoped-block (do
                          (kill-retried-narrowing! env (:body stmt) (:rescue stmt))
                          (let [block-env (make-type-env env)]
                            (doseq [s (:body stmt)] (check-statement block-env s)))
                          (when-let [rescue (:rescue stmt)]
                            (let [rescue-env (make-type-env env)]
                              (env-add-var rescue-env "exception" "Any")
                              (doseq [s rescue] (check-statement rescue-env s)))))
          :with (if (= (:target stmt) "java")
                  (check-with-java-block env stmt)
                  (doseq [s (:body stmt)] (check-statement env s)))
          :case (do
                  (check-expression env (:expr stmt))
                  (doseq [clause (:clauses stmt)]
                    (check-statement env (:body clause)))
                  (when-let [else-stmt (:else stmt)]
                    (check-statement env else-stmt)))
          :match (check-match env stmt)
          :raise (check-expression env (:value stmt))
          :retry nil
          :assert
          (doseq [{:keys [label condition]} (:assertions stmt)]
            (let [cond-type (check-expression env condition)]
              (when-not (= cond-type "Boolean")
                (throw (ex-info (str "assert condition must be Boolean"
                                     (when label (str " in '" label "'")))
                                {:error (type-error
                                         (str "assert condition must be Boolean, got "
                                              cond-type))})))))
          :member-assign
          (check-member-assign env stmt)

          ;; Top-level REPL/program expression inputs are often parsed into
          ;; :statements, so fall back to expression checking for any remaining
          ;; expression-shaped node.
          (check-expression env stmt))))))

;;
;; Method/Constructor Type Checking
;;

(def ^:private value-only-node-types
  "Expression shapes that do nothing but produce a value — standing alone as a
   statement, that value is simply thrown away. Calls, `create` and `spawn` are
   deliberately absent: they may be run for their effect."
  #{:integer :byte :int16 :int32 :real :string :char :boolean :nil
    :identifier :binary :unary :when :this :old
    :array-literal :map-literal :set-literal :anonymous-function})

(defn- discarded-value-statement?
  "True when STMT, standing alone as a statement, only computes a value that is
   then discarded. A bare name alone on a line arrives as a paren-less call (see
   nex.walker/statement-position-node); it is a call only when it names one of
   the current class's own zero-argument routines or a builtin function —
   otherwise it merely reads a variable, field, constant or function value."
  [env stmt]
  (and (map? stmt)
       (or (contains? value-only-node-types (:type stmt))
           (and (= :call (:type stmt))
                (nil? (:target stmt))
                (false? (:has-parens stmt))
                (empty? (:args stmt))
                (not (contains? builtin-call-checkers (:method stmt)))
                (not (when-let [current-class (env-lookup-var env "__current_class__")]
                       (lookup-class-method env current-class (:method stmt) 0 current-class)))))))

(defn- tail-statements
  "The statements in tail position of STMTS: its last statement, or — when that
   is a branching or block statement — the tail statements of each branch."
  [stmts]
  (let [stmts (if (map? stmts) [stmts] stmts)
        stmt (last stmts)]
    (when (map? stmt)
      (case (:type stmt)
        :if (concat (tail-statements (:then stmt))
                    (mapcat (comp tail-statements :then) (:elseif stmt))
                    (tail-statements (:else stmt)))
        :match (concat (mapcat (comp tail-statements :body) (:clauses stmt))
                       (tail-statements (:else stmt)))
        :case (concat (mapcat (comp tail-statements :body) (:clauses stmt))
                      (tail-statements (:else stmt)))
        (:scoped-block :with) (tail-statements (:body stmt))
        [stmt]))))

(defn- nested-statement-lists
  "The statement lists directly inside STMT: branches, loop bodies, blocks. A
   `case`/`match` clause body is a single statement, not a list."
  [stmt]
  (case (:type stmt)
    :if (concat [(:then stmt)] (map :then (:elseif stmt)) [(:else stmt)])
    :loop [(:init stmt) (:body stmt)]
    :select (concat (map :body (:clauses stmt)) [(:body (:timeout stmt)) (:else stmt)])
    (:case :match) (concat (map :body (:clauses stmt)) [(:else stmt)])
    :scoped-block [(:body stmt) (:rescue stmt)]
    ;; A `with "java"` body is host code, checked by its own rules.
    :with (when-not (= "java" (:target stmt)) [(:body stmt)])
    nil))

(defn- each-statement-list
  "Call F on STMTS and on every statement list nested inside them."
  [f stmts]
  (let [stmts (if (map? stmts) [stmts] stmts)]
    (f stmts)
    (doseq [stmt stmts
            :when (map? stmt)
            nested (nested-statement-lists stmt)
            :when nested]
      (each-statement-list f nested))))

(defn- paren-less-name
  "The name in a bare, paren-less, argument-less call statement (`hello`),
   which is how a name alone on a line arrives (nex.walker/statement-position-node)."
  [stmt]
  (when (and (map? stmt)
             (= :call (:type stmt))
             (nil? (:target stmt))
             (false? (:has-parens stmt))
             (empty? (:args stmt)))
    (:method stmt)))

(defn- free-function-name?
  "True when NAME is bound to a function value: a free function (whose
   variable's type is its generated `Function` class) or a local holding one."
  [env name]
  (let [t (env-lookup-var env name)]
    (and (string? t)
         (boolean (try (class-subtype? env t "Function") (catch Exception _ false))))))

(defn- callable-name?
  "True when NAME, written alone, could be meant as a call taking ARITY
   arguments: a builtin, a function value, or one of the current class's
   routines."
  [env name arity]
  (or (contains? bi/builtins name)
      (free-function-name? env name)
      (boolean (when-let [current-class (env-lookup-var env "__current_class__")]
                 (lookup-class-method env current-class name arity current-class)))))

(defn- short-source
  "NODE as source text, or nil when it cannot be rendered or is too long to
   quote in a message."
  [node]
  (let [s (try (fmt/format-expression node) (catch Exception _ nil))]
    (when (and s (<= (count s) 60)) s)))

(defn- check-missing-call-parens!
  "Reject a call written without parentheses around its arguments, such as
   `greet \"Bob\"` or `print \"hi\"`. It parses as two statements on one line —
   the bare name, then the argument — and would otherwise either do nothing
   at all or fail somewhere far less helpful."
  [env stmts]
  (each-statement-list
   (fn [stmts]
     (doseq [[stmt next-stmt] (partition 2 1 stmts)
             :let [name (paren-less-name stmt)]
             :when (and name
                        (map? next-stmt)
                        (some? (:dbg/line stmt))
                        (= (:dbg/line stmt) (:dbg/line next-stmt))
                        (callable-name? env name 1))]
       (let [arg (short-source next-stmt)
             msg (str "Missing parentheses: to call `" name "`, put its arguments in"
                      " parentheses: `" name "(" (or arg "...") ")`.")]
         (with-type-error-location
           stmt
           #(throw (ex-info msg {:error (type-error msg)}))))))
   stmts))

(defn- comparison-meant-as-assignment
  "For `x = 5` or `p.x = 5` — a comparison whose left side could be assigned
   to — the [left right] source texts; nil otherwise."
  [stmt]
  (when (and (= :binary (:type stmt)) (= "=" (:operator stmt)))
    (let [left (:left stmt)
          sides [(short-source left) (short-source (:right stmt))]]
      (when (and (or (= :identifier (:type left))
                     (and (= :call (:type left)) (false? (:has-parens left))
                          (empty? (:args left))))
                 (every? some? sides))
        sides))))

(defn- beginner-discard?
  "True for the two discarded statements that are always a mistake, wherever
   they stand: `x = 5` written for `x := 5`, and a function named without
   being called."
  [env stmt]
  (boolean (or (comparison-meant-as-assignment stmt)
               (some->> (paren-less-name stmt) (free-function-name? env)))))

(defn- discarded-value-message
  "Why STMT, a statement whose value is thrown away, is rejected, and the
   likeliest fix: a call missing its parentheses, an assignment written with
   `=`, or — in tail position of a routine that returns a value — a missing
   `result :=`."
  [env stmt result-hint?]
  (let [name (paren-less-name stmt)
        src (if name name (short-source stmt))]
    (str "Discarded value: "
         (cond
           (and name (free-function-name? env name))
           (str "`" name "` names a function but does not call it. "
                (if result-hint?
                  (str "A routine returns only what `result` holds; did you mean `result := "
                       name "()`?")
                  (str "To call it, write `" name "()`.")))

           (comparison-meant-as-assignment stmt)
           (let [[left right] (comparison-meant-as-assignment stmt)]
             (str "`" src "` compares `" left "` with `" right "` and throws the answer away."
                  " To assign, write `" left " := " right "`."))

           :else
           (str (if src (str "`" src "`") "this expression")
                " is computed and thrown away. "
                (cond
                  (and result-hint? src)
                  (str "A routine returns only what `result` holds; did you mean `result := " src "`?")

                  result-hint?
                  "A routine returns only what `result` holds; assign it with `result := ...`."

                  :else
                  "Remove it, or use its value."))))))

(defn- check-no-discarded-values!
  "Reject statements in BODY, nested ones included, that only compute a value
   which is then thrown away. In a routine (ROUTINE? true), a value-only
   expression in tail position is rejected: the routine returns only what
   `result` holds, so a trailing `n * 2` is almost always a missing
   `result :=`. Anywhere — routine or, when running a script, its top-level
   statements — `x = 5` (a comparison, not an assignment) and a function
   named but not called are rejected too. REPL input is not checked: the REPL
   shows a value left standing."
  [env body {:keys [routine? returns-value?]}]
  (let [tails (when routine? (tail-statements body))]
    (each-statement-list
     (fn [stmts]
       (doseq [stmt stmts
               :let [tail? (boolean (some #(identical? % stmt) tails))]
               :when (and (map? stmt)
                          (not (:synthetic stmt))
                          (discarded-value-statement? env stmt)
                          (or tail? (beginner-discard? env stmt)))]
         (let [msg (discarded-value-message env stmt (and returns-value? tail?))]
           (with-type-error-location
             stmt
             #(throw (ex-info msg {:error (type-error msg)}))))))
     body)))

(defn references-result?
  "Check if an AST node or any of its descendants references 'result' or 'Result'."
  [node]
  (cond
    (nil? node) false
    (string? node) (or (= node "result") (= node "Result"))
    (sequential? node) (some references-result? node)
    (map? node)
    (case (:type node)
      :assign (or (= (:target node) "result") (= (:target node) "Result")
                  (references-result? (:value node)))
      :let (or (= (:name node) "result") (= (:name node) "Result")
               (references-result? (:value node)))
      :identifier (or (= (:name node) "result") (= (:name node) "Result"))
      :anonymous-function false ;; Skip anonymous functions, they have their own Result scope
      :spawn false              ;; Spawn bodies have their own result scope
      :string false             ;; the text "result" is not the variable
      ;; Walk all map values for other node types
      (some references-result? (vals node)))
    :else false))

(declare result-definitely-assigned-in-body?)
(declare body-may-complete-normally?)

(defn- result-definitely-assigned-after-stmt
  "Whether result is definitely assigned after executing stmt, assuming assigned? before it."
  [stmt assigned?]
  (let [;; A branch/clause that cannot complete normally (it always raises or
        ;; retries) contributes no path that falls through to the rest of the
        ;; routine, so it need not assign result itself. Shared by every
        ;; multi-branch construct below (:if, :select, :case, :match) so a
        ;; raising/retrying branch never has to also assign result.
        branch-out (fn [body]
                     (or (not (body-may-complete-normally? body))
                         (result-definitely-assigned-in-body? body assigned?)))]
    (case (:type stmt)
      :assign (if (#{"result" "Result"} (:target stmt)) true assigned?)
      :let (if (#{"result" "Result"} (:name stmt)) true assigned?)
      :if (let [branch-outs (concat
                             [(branch-out (:then stmt))]
                             (map #(branch-out (:then %)) (:elseif stmt))
                             [(if (:else stmt)
                                (branch-out (:else stmt))
                                assigned?)])]
            (every? true? branch-outs))
      :loop (result-definitely-assigned-in-body? (:init stmt) assigned?)
      :select (let [clause-outs (map #(branch-out (:body %)) (:clauses stmt))
                    timeout-out (when-let [timeout (:timeout stmt)]
                                  (branch-out (:body timeout)))
                    else-out (when-let [else-body (:else stmt)]
                               (branch-out else-body))
                    all-outs (concat clause-outs
                                     (when timeout-out [timeout-out])
                                     (when else-out [else-out]))]
                (if (seq all-outs)
                  (every? true? all-outs)
                  assigned?))
      :scoped-block (let [body-out (result-definitely-assigned-in-body? (:body stmt) assigned?)]
                      (if-let [rescue-body (:rescue stmt)]
                        ;; The block completes normally either by the body completing
                        ;; (result assigned iff body-out) or by the rescue completing
                        ;; normally. A rescue that always 'retry's (re-runs the body) or
                        ;; 're-raise's never falls through, so it adds no returning path
                        ;; and need not assign result itself.
                        (if (body-may-complete-normally? rescue-body)
                          (and body-out
                               (result-definitely-assigned-in-body? rescue-body assigned?))
                          body-out)
                        body-out))
      :with (result-definitely-assigned-in-body? (:body stmt) assigned?)
      :case (let [clause-outs (map #(branch-out (:body %)) (:clauses stmt))
                  else-out (if-let [else-body (:else stmt)]
                             (branch-out else-body)
                             assigned?)]
              (every? true? (concat clause-outs [else-out])))
      :match (let [clause-outs (map #(branch-out (:body %)) (:clauses stmt))
                   ;; A match with no `else` that type-checked is exhaustive over a
                   ;; sealed type (the exhaustiveness check rejects it otherwise), so
                   ;; there is no fall-through path — every value hits a clause.
                   else-out (if-let [else-body (:else stmt)]
                              (branch-out else-body)
                              true)]
               (every? true? (concat clause-outs [else-out])))
      assigned?)))

(defn- result-definitely-assigned-in-body?
  "BODY is usually a vector of statements, but a `case`/`match` clause (or its
   `else`) with no `do...end` is a single bare statement map, not a
   one-element vector (see `nex.walker`) — `reduce`ing a map directly walks
   its own key/value pairs as `[k v]` tuples instead of treating it as one
   statement, so `(:type stmt)` never matched anything and a clause's own
   `result := ...` was invisible to this analysis. Normalizing here, once,
   keeps every caller (and `body-may-complete-normally?` below) agnostic to
   which shape a given clause happened to parse as."
  [body assigned?]
  (reduce (fn [acc stmt]
            (result-definitely-assigned-after-stmt stmt acc))
          assigned?
          (if (map? body) [body] body)))

(declare body-may-complete-normally?)

(defn- stmt-may-complete-normally?
  [stmt]
  (case (:type stmt)
    :raise false
    ;; 'retry' transfers control back to the start of the protected body, so the
    ;; rescue clause containing it does not fall through to its own end.
    :retry false
    :if (let [branch-outs (concat
                           [(body-may-complete-normally? (:then stmt))]
                           (map #(body-may-complete-normally? (:then %)) (:elseif stmt))
                           [(if (:else stmt)
                              (body-may-complete-normally? (:else stmt))
                              true)])]
          (some true? branch-outs))
    :case (let [clause-outs (map #(body-may-complete-normally? (:body %)) (:clauses stmt))
                else-out (if-let [else-body (:else stmt)]
                           (body-may-complete-normally? else-body)
                           true)]
            (some true? (concat clause-outs [else-out])))
    :match (let [clause-outs (map #(body-may-complete-normally? (:body %)) (:clauses stmt))
                 else-out (if-let [else-body (:else stmt)]
                            (body-may-complete-normally? else-body)
                            true)]
             (some true? (concat clause-outs [else-out])))
    :scoped-block (or (body-may-complete-normally? (:body stmt))
                      (when-let [rescue-body (:rescue stmt)]
                        (body-may-complete-normally? rescue-body)))
    :with (body-may-complete-normally? (:body stmt))
    ;; Be conservative for constructs whose runtime completion depends on data/coordination.
    :loop true
    :select true
    true))

(defn- body-may-complete-normally?
  "See `result-definitely-assigned-in-body?`'s docstring: BODY may be a single
   bare statement map (a `case`/`match` clause with no `do...end`), not a
   vector. Normalized the same way, or a one-statement `raise`/`retry` clause
   silently read as `true` (falls through, completing normally) instead of
   `false`, by walking the statement's own map entries instead of the
   statement."
  [body]
  (loop [stmts (if (map? body) [body] body)]
    (if-let [stmt (first stmts)]
      (if (stmt-may-complete-normally? stmt)
        (recur (rest stmts))
        false)
      true)))

;; -----------------------------------------------------------------------------
;; Static structural restrictions (the Definition's "Syntactic Restrictions").
;; Diagnosed here, before evaluation, so a violation is a compile-time error even
;; on a code path that never executes.
;; -----------------------------------------------------------------------------

(defn- first-duplicate
  "The first value that occurs more than once in `coll`, or nil."
  [coll]
  (let [r (reduce (fn [seen x] (if (contains? seen x) (reduced x) (conj seen x)))
                  #{} coll)]
    (when-not (set? r) r)))

(defn- restriction-error!
  [msg]
  (throw (ex-info msg {:error (type-error msg)})))

(defn- check-distinct-parameters!
  "No two parameters of one routine may bind the same identifier."
  [params kind routine-name]
  (when-let [dup (first-duplicate (map :name params))]
    (restriction-error!
     (str "Duplicate parameter '" dup "' in " kind
          (when routine-name (str " '" routine-name "'"))
          ". The parameters of a routine must have distinct names."))))

(defn- check-distinct-fields!
  "No two fields of one class may bind the same identifier."
  [class-name body]
  (let [field-names (->> body
                         (filter #(= :feature-section (:type %)))
                         (mapcat :members)
                         (filter #(= :field (:type %)))
                         (map :name))]
    (when-let [dup (first-duplicate field-names)]
      (restriction-error!
       (str "Duplicate field '" dup "' in class '" class-name
            "'. The fields of a class must have distinct names.")))))

(defn- check-distinct-methods!
  "Nex dispatches methods by name and argument count, so no two routines (or
   two constructors) of one class may share both a name and an arity. Same-name
   routines that differ in arity are permitted; a type-based overload is not."
  [class-name body]
  (let [routines (->> body
                      (filter #(= :feature-section (:type %)))
                      (mapcat :members)
                      (filter #(= :method (:type %))))
        constructors (->> body
                          (filter #(= :constructors (:type %)))
                          (mapcat :constructors))
        signature (fn [m] [(:name m) (count (or (:params m) []))])]
    (doseq [[kind members] [["routine" routines] ["constructor" constructors]]]
      (when-let [dup (first-duplicate (map signature members))]
        (let [[dup-name dup-arity] dup]
          (restriction-error!
           (str "Duplicate " kind " '" dup-name "' taking " dup-arity
                (if (= 1 dup-arity) " argument" " arguments")
                " in class '" class-name "'. Nex dispatches by name and argument "
                "count, so two " kind "s cannot share both a name and an arity; "
                "give them different arities or names.")))))))

(defn- collect-old-nodes
  "All `old` expression nodes within an AST fragment. A closure is a routine of
   its own, with its own `ensure`, and is checked as one."
  [node]
  (cond
    (sequential? node) (mapcat collect-old-nodes node)
    (map? node) (case (:type node)
                  :old (cons node (collect-old-nodes (vals (dissoc node :type))))
                  :anonymous-function nil
                  (collect-old-nodes (vals (dissoc node :type))))
    :else nil))

(defn- names-read-in
  "The plain names NODE reads: identifiers and named call targets. A closure
   has a scope of its own, so it is not searched."
  [node]
  (cond
    (sequential? node) (mapcat names-read-in node)
    (map? node) (case (:type node)
                  :anonymous-function nil
                  :identifier [(:name node)]
                  (concat (when (and (= :call (:type node)) (string? (:target node)))
                            [(:target node)])
                          (mapcat names-read-in (vals (dissoc node :type)))))
    :else nil))

(defn- clause-bindings-outside-old
  "The names a `convert`, an object test or an `across` expression binds in
   an assertion's condition, outside any `old` operand."
  [node]
  (cond
    (sequential? node) (mapcat clause-bindings-outside-old node)
    (map? node) (case (:type node)
                  (:old :anonymous-function) nil
                  (concat (when (#{:convert :attached-test} (:type node))
                            [(:var-name node)])
                          (when (= :quantifier (:type node))
                            [(:name node)])
                          (mapcat clause-bindings-outside-old (vals (dissoc node :type)))))
    :else nil))

(defn- collect-illegal-retry
  "`retry` nodes that are not enclosed in a rescue block."
  [node in-rescue?]
  (cond
    (sequential? node) (mapcat #(collect-illegal-retry % in-rescue?) node)
    (map? node)
    (case (:type node)
      :retry (when-not in-rescue? [node])
      ;; A nested `do ... rescue ... end`: its rescue arm is a valid retry context.
      :scoped-block (concat (collect-illegal-retry (:body node) in-rescue?)
                            (collect-illegal-retry (:rescue node) true))
      ;; Closures and spawn bodies start a fresh routine context.
      (:anonymous-function :spawn) nil
      (mapcat #(collect-illegal-retry % in-rescue?) (vals (dissoc node :type))))
    :else nil))

(defn- check-old-and-retry!
  "`old` may appear only in an `ensure` clause, and its operand must be
   something that has a value on entry; `retry` may appear only inside a
   `rescue` block."
  [kind routine-name params require body ensure & {:keys [closure?]}]
  (when (some #(seq (collect-old-nodes %)) (cons body (map :condition require)))
    (restriction-error!
     (str "'old' may appear only in an ensure (postcondition) clause; found it "
          "outside one in " kind (when routine-name (str " '" routine-name "'")) ".")))
  (let [param-names (set (map :name params))]
    (doseq [assertion ensure
            o (collect-old-nodes (:condition assertion))]
      ;; A closure has no object of its own to snapshot at entry: the fields
      ;; it names are its enclosing routine's object's.
      (when closure?
        (restriction-error!
         (str "'old' is not available in the ensure clause of "
              (if routine-name (str "the local function '" routine-name "'") "an anonymous function")
              "; it may appear only in the ensure clause of a method or constructor.")))
      ;; `old e` is evaluated on entry, before the body, so E may read only
      ;; what exists then: fields, parameters, and the routines it can call.
      (let [e (:expr o)
            where (str kind (when routine-name (str " '" routine-name "'")))
            read (set (names-read-in e))]
        (when (and (map? e) (= :identifier (:type e))
                   (contains? param-names (:name e)))
          (restriction-error!
           (str "'old' may not be applied to the parameter '" (:name e) "' in "
                where "; a parameter cannot change, so 'old " (:name e)
                "' would always equal '" (:name e) "'.")))
        (when (seq (collect-old-nodes e))
          (restriction-error!
           (str "'old' may not be nested inside another 'old' in " where ".")))
        (when (contains? read "result")
          (restriction-error!
           (str "'old' may not be applied to an expression that reads 'result' in "
                where "; 'result' has no value on entry.")))
        (when-let [n (some read (clause-bindings-outside-old (:condition assertion)))]
          (restriction-error!
           (str "'old' may not read '" n "' in " where
                "; it is bound in the postcondition, so it has no value on entry."))))))
  (when (seq (concat (mapcat #(collect-illegal-retry (:condition %) false) require)
                     (collect-illegal-retry body false)
                     (mapcat #(collect-illegal-retry (:condition %) false) ensure)))
    (restriction-error!
     (str "'retry' may appear only inside a rescue block; found it elsewhere in "
          kind (when routine-name (str " '" routine-name "'")) "."))))

(defn- require-declared-param-types!
  "Throw unless every param has a non-nil `:type`. A param's type is nil only
   when the source omitted it (`nexlang.g4`'s `param` production allows a
   bare identifier everywhere a typed param is legal, and the walker no
   longer defaults the missing type to \"Any\" — see `nex.walker`'s `:param`
   transform). For an ordinary method/constructor/free-function this is
   always a real error: there is exactly one declaration site, so there is
   nothing to infer a type *from*. For an anonymous function (`fn(...)`)
   omitting a type is meaningful — its class-def reaches `check-method` here
   only after `check-expression-with-expected` has already tried to fill
   every nil in from a surrounding `Function(...)`-typed context (a typed
   `let`, or the matching parameter of a call target) and patched the
   class-def accordingly; a nil that survives to here means no such context
   was available, so this is the single place that failure surfaces, for
   every caller of `check-method`."
  [class-name owner-kind owner-name params]
  (doseq [{:keys [name type]} params]
    (when (nil? type)
      (let [anonymous? (.startsWith ^String class-name "AnonymousFunction_")]
        (throw (ex-info (str "Parameter '" name "' of " owner-kind " '" owner-name "' has no declared type")
                        {:error (type-error
                                 (if anonymous?
                                   (str "Cannot infer the type of parameter '" name
                                        "' for this anonymous function. Either declare it explicitly "
                                        "(`fn(" name ": SomeType) ...`), or use the function where a "
                                        "concrete `Function(...)` type can be inferred from context "
                                        "(a typed `let`, or a call argument whose parameter is "
                                        "`Function(...)`-typed).")
                                   (str "Parameter '" name "' of " owner-kind " '" owner-name
                                        "' must declare a type.")))}))))))

(defn- routine-description
  "[kind name] for the routine METHOD of CLASS-NAME as the program wrote it,
   for messages. A free function and an anonymous function are checked as the
   `callN` method of a synthesized wrapper class; naming that method would
   point the reader at something they never wrote. NAME is nil for an
   anonymous function, which has none."
  [class-name method]
  (cond
    (:function-name method) ["function" (:function-name method)]
    ;; A REPL input is checked as this synthesized method.
    (and (= class-name "__ReplTemp__") (= (:name method) "__eval__")) ["top-level code" nil]
    (.startsWith ^String (str class-name) "AnonymousFunction_") ["anonymous function" nil]
    :else ["method" (:name method)]))

(defn- describe-routine
  "\"function 'f'\", \"anonymous function\", \"method 'm'\"."
  [[kind routine-name]]
  (str kind (when routine-name (str " '" routine-name "'"))))

(declare check-method*)

(defn- with-retry-spans
  "Run THUNK, which checks a routine, then close the spans its blocks that
   can retry opened."
  [thunk]
  (if *effects*
    (binding [*retry-spans* (atom [])]
      (try (thunk)
           (finally (doseq [id @*retry-spans*] (close-span! id)))))
    (thunk)))

(defn- inherited-contract-sources
  "Every declaration, in an ancestor of class CLASS-NAME, of the routine
   NAME with ARITY parameters, ancestors first and each class once, as the
   interpreter collects them (nex.interpreter/lookup-method-with-inheritance):
   [{:method m :class c :seed? b}], SEED? when the declaration overrides nothing.
   :unknown when a class among the ancestors cannot be looked up."
  [env class-name name arity]
  (let [unknown (volatile! false)
        seen (volatile! {})
        declares (fn [cd] (some #(and (= :method (:type %)) (= name (:name %))
                                      (= arity (count (:params %))) %)
                                (feature-members cd)))]
    (letfn [(collect [cn]
              ;; [sources, whether CN or an ancestor declares it]
              (if (contains? @seen cn)
                [[] (get @seen cn)]
                (let [cd (when (string? cn) (env-lookup-class env cn))]
                  (if (nil? cd)
                    (do (vreset! unknown true) [[] false])
                    (let [parts (map collect (keep :parent (:parents cd)))
                          above (vec (mapcat first parts))
                          above? (boolean (some second parts))
                          own (declares cd)
                          declares? (or above? (some? own))]
                      (vswap! seen assoc cn declares?)
                      [(cond-> above own (conj {:method own :class cn :seed? (not above?)})) declares?])))))]
      (let [cd (env-lookup-class env class-name)
            sources (vec (mapcat (comp first collect) (keep :parent (:parents cd))))]
        (if @unknown :unknown sources)))))

(defn- entry-require
  "The precondition that holds where the body of METHOD, of class
   CLASS-NAME, starts: its own `require`, or, for a redefinition, the
   assertions the interpreter checks in its place (each group's AND-ed, the
   groups OR-ed; none when a first declaration has no `require`). nil when
   it cannot be told."
  [env class-name method]
  (let [sources (when (and (not (:function-name method)) (not (:constructor? method))
                           (not (:closure? method)))
                  (inherited-contract-sources env class-name (:name method) (count (:params method))))]
    (cond
      (= :unknown sources) nil
      (empty? sources) (vec (:require method))
      (some #(and (:seed? %) (empty? (:require (:method %)))) sources) []
      :else (vec (contracts/combine-precondition-groups
                  (mapv #(contracts/rename-params (:require (:method %)) (:params (:method %)) (:params method))
                        sources)
                  (:require method))))))

(defn- inherited-ensure
  "The clauses of the postconditions that METHOD, of class CLASS-NAME,
   inherits by redefining a routine, ancestors first: all of them must hold
   where it ends, with its own. Each has :from, the class that declares it,
   and :params, that declaration's parameters: its condition is left as it
   is written there, since what else is noted of its nodes is by identity.
   A private routine's are too: a compiled program checks them."
  [env class-name method]
  (when-not (or (:function-name method) (:constructor? method) (:closure? method))
    (let [sources (inherited-contract-sources env class-name (:name method) (count (:params method)))]
      (when-not (= :unknown sources)
        (vec (for [{source :method from :class} sources
                   clause (:ensure source)]
               (assoc clause :from from :params (mapv :name (:params source)))))))))

(defn- class-type-params
  "The names of the type parameters of the class CLASS-NAME, in ENV."
  [env class-name]
  (set (keep :name (:generic-params (env-lookup-class env class-name)))))

(defn- record-routine!
  "For nex.prove, note METHOD of class CLASS-NAME (a free function's own
   class for one), checked in ENV, with LOCALS ({name #{kind}}, from
   *routine-locals*): its name; whether it is a :function or a :method; its
   parameters, each with its kind of range (type-kind) and the values its
   type allows (a refinement's, or else every value); the kind of its
   result; its contract, body and rescue; :require-holds?, whether its own
   `require` holds where its body starts; and :entry?, whether it is in the
   file being verified rather than one it interns."
  [env class-name method locals]
  (when-not (:declaration-only? method)
    (let [kind-of #(when (some? %) (prove-kind env %))]
      (swap! *routines* conj
             {:name (or (:function-name method) (:name method))
              :class class-name
              :kind (cond (:constructor? method) :constructor
                          (:function-name method) :function
                          :else :method)
              :entry? (nil? *checking-source-file*)
              ;; a lemma: proved, and called, as one (nex.prove)
              :lemma? (boolean (:lemma? method))
              :params (mapv (fn [{:keys [name type]}]
                              (let [k (kind-of type)]
                                {:name name
                                 :kind k
                                 :range (when (#{:int :bool :str} k)
                                          (or (refinement-range env type k) (ranges/any-of k)))}))
                            (:params method))
              :result (kind-of (:return-type method))
              :require (:require method)
              ;; whether its own `require` holds where its body starts: not
              ;; so for a redefinition, entered when an ancestor's holds
              :require-holds? (boolean (or (:constructor? method) (::require-gives-facts? method)))
              ;; what holds where its body starts, its own `require` or, for a
              ;; redefinition, what is checked in its place; nil: not known
              :entry-require (entry-require env class-name method)
              ;; its own, and what a redefinition inherits
              :ensure (into (vec (inherited-ensure env class-name method)) (:ensure method))
              :variant (:variant method)
              :body (:body method)
              :rescue (:rescue method)
              :locals (into {} (map (fn [[n ks]] [n (when (= 1 (count ks)) (first ks))])) locals)
              :line (or (:dbg/line method) (some :dbg/line (:body method)))}))))

(defn- record-closure!
  "For nex.prove, note the `fn` literal whose routine METHOD of class
   CLASS-NAME is, as record-routine! notes a routine: with :kind :closure,
   and :enclosing, the class of the routine it is written in."
  [env class-name method]
  (let [kind-of #(when (some? %) (prove-kind env %))
        [k c] *current-routine*]
    (swap! *closures* conj
           {:name (:name method)
            :class class-name
            :kind :closure
            :enclosing (when (#{:method :constructor} k) c)
            :params (mapv (fn [{:keys [name type]}] {:name name :kind (kind-of type)}) (:params method))
            :result (kind-of (:return-type method))
            ;; the kind of a value of it
            :fn-kind [:fn (count (:params method))
                      (let [r (:return-type method)]
                        (if (or (nil? r) (= "Void" r)) :void (kind-of r)))]
            :body (:body method)
            :rescue (:rescue method)
            :locals {}})))

(defn- check-routine-variant!
  "A routine's VARIANT, checked in ENV (its parameters'): an Integer, like a
   loop's (docs/proposals/static-contracts.md, Termination)."
  [env variant routine]
  (when variant
    (with-type-error-location
      variant
      (fn []
        (let [variant-type (check-contract-condition env variant)]
          (when-not (= (attachable-type variant-type) "Integer")
            (throw (ex-info (str "Variant must be Integer in " routine)
                            {:error (type-error
                                     (str "The variant of " routine " must be an Integer, got "
                                          (display-type variant-type)))}))))))))

(defn check-method
  "Check a method definition. A free function's body is checked as its own
   for purity (*current-function*) and effects (*current-routine*); a
   closure's, as part of the routine it is written in."
  [env class-name method]
  (let [f (:function-name method)]
    (when (and *purity* f)
      (swap! *purity* update f #(or % {})))
    (binding [*current-function* (if (and *purity* f) f *current-function*)
              *current-routine* (cond
                                  (not *effects*) nil
                                  f [:function f]
                                  (:closure? method) *current-routine*
                                  :else [:method class-name (:name method)])]
      (when (and *effects* *current-routine* (not (:closure? method)))
        (swap! (:notes *effects*) update *current-routine* #(or % {})))
      (binding [*fresh-locals* (if (and *effects* (not (:closure? method)))
                                 (fresh-locals [(:body method) (:rescue method)] (:params method))
                                 *fresh-locals*)
                *routine-locals* (if (and *routines* (not (:closure? method)))
                                   (atom {})
                                   *routine-locals*)
                *type-params* (if (and *routines* (not (:closure? method)))
                                (class-type-params env class-name)
                                *type-params*)]
        (with-retry-spans #(check-method* env class-name method))
        (when (and *routines* (not (:closure? method)))
          (record-routine! env class-name method @*routine-locals*))
        (when (and *closures* (:closure? method))
          (record-closure! env class-name method))))))

(defn- lemma-call?
  "Whether a bare call of NAME with ARITY arguments, here, calls a lemma."
  [env name arity]
  (and (free-function-call? env name arity)
       (let [t (or (env-lookup-var env name) (env-lookup-global env name))
             base (if (map? t) (:base-type t) t)
             class-def (when (string? base) (env-lookup-class env base))]
         (boolean (some #(and (= :method (:type %)) (:lemma? %) (= name (:function-name %)))
                        (when class-def (feature-members class-def)))))))

(defn- check-ghost!
  "Ghost code in ROUTINE (a method, constructor or function), whose BODY
   and RESCUE were checked in ENV: an error where a ghost value would reach
   the program (nex.ghost). A lemma is ghost whole, and a closure's body,
   which a run never strips, and a REPL input, whose variables later
   inputs read, hold none."
  [env class-name routine body rescue]
  (let [outside (cond
                  (:closure? routine) "an anonymous function"
                  (= class-name "__ReplTemp__") "the REPL")
        errors (cond
                 (:lemma? routine) nil
                 outside (ghost/top-level-errors (concat body rescue)
                                                 (str "a ghost variable cannot be declared in " outside
                                                      ": only in a routine's body"))
                 :else (let [lemma? (fn [n arity] (lemma-call? env n arity))]
                         (concat (ghost/check-errors body lemma?)
                                 (when rescue (ghost/check-errors rescue lemma?)))))]
    (when-let [{:keys [node message]} (first errors)]
      (with-type-error-location
        node
        #(throw (ex-info message {:error (type-error message)}))))))

(defn- check-method*
  [env class-name {:keys [name params return-type require body ensure rescue] :as method}]
  (let [deferred? (:declaration-only? method)
        [kind routine-name :as described] (routine-description class-name method)
        routine (describe-routine described)
        Routine (str (str/upper-case (subs routine 0 1)) (subs routine 1))]
  (check-distinct-parameters! params kind routine-name)
  (check-old-and-retry! kind routine-name params require body ensure
                        :closure? (:closure? method))
  (require-declared-param-types! class-name kind (or routine-name name) params)
  ;; Validate parameter and return type annotations (generic constraints)
  (with-type-error-location
    method
    (fn []
      (doseq [param params]
        (when (:type param)
          (validate-type-annotation env (:type param))))
      (when return-type
        (validate-type-annotation env return-type))))
  ;; Check that methods using `result` declare a return type
  (when (and (not return-type)
             (or (some references-result? body)
                 (some #(references-result? (:condition %)) ensure)))
    (let [msg (str Routine " uses `result` but declares no return type, so it has"
                   " nothing to return. Declare the type it returns: `"
                   (or routine-name "fn") "(...): <Type>`."
                   ;; an anonymous function can also let its expression say
                   (when-not routine-name
                     " Or, if it only computes its result, write `fn (...) => <expression>`."))]
      ;; at the first statement using it, or else the routine itself
      (with-type-error-location
        (or (first (filter references-result? body)) method)
        #(throw (ex-info (str "Return type required for " routine " because it uses result")
                         {:error (type-error msg)})))))

  (let [method-env (make-type-env env)]
    ;; Track current class for this/super resolution
    (env-add-var method-env "__current_class__" class-name)

    ;; Add parameters to method environment. Expand type aliases so a parameter
    ;; declared with an alias type (e.g. `f: Transformer`) resolves its methods.
    ;; Refinements in their type arguments stay named (`xs: Array[Quantity]`),
    ;; so storing into one, or `result := raw`, is still recognised as
    ;; narrowing into them (record-refinement-site!). A parameter typed as a
    ;; refinement itself (`q: Quantity`) keeps it, as a `let` or a
    ;; constructor's parameter does, so that `q := q - 5` is checked as
    ;; narrowing into it (check-assignment).
    (doseq [param params
            :let [declared (or (:type param) "Any")]]
      (env-add-var method-env (:name param)
                   (if (names-refinement? env declared)
                     declared
                     (expand-type-aliases-keeping-refinements env declared))))

    ;; Add Result variable for return type
    (when return-type
      (let [rt (expand-type-aliases-keeping-refinements env return-type)]
        (env-add-var method-env "Result" rt)
        (env-add-var method-env "result" rt)))

    ;; Check preconditions
    (doseq [assertion require]
      (let [cond-type (check-contract-condition method-env (:condition assertion))]
        (when-not (= cond-type "Boolean")
          (throw (ex-info (str "Precondition must be Boolean in " routine)
                          {:error (type-error
                                   (str "Precondition must be Boolean, got " cond-type))})))))
    (check-routine-variant! method-env (:variant method) routine)
    ;; The body starts with its precondition true, when that precondition
    ;; is this `require` (::require-gives-facts?, from check-class-sections!).
    (when (::require-gives-facts? method)
      (doseq [assertion require
              :when assertion]
        (learn-facts! method-env (:condition assertion) true)))
    (when rescue
      (kill-retried-narrowing! method-env body rescue))

    ;; A deferred routine has no body: only its signature and the contract
    ;; its implementations inherit are checked.
    (when-not deferred?
      ;; Check method body
      (check-missing-call-parens! method-env body)
      (check-statements method-env body)
      (check-ghost! method-env class-name method body rescue)
      ;; A REPL cell is run as `__ReplTemp__.__eval__` and may end in a bare
      ;; expression, whose value the REPL shows.
      (when-not (and (= class-name "__ReplTemp__") (= name "__eval__"))
        (check-no-discarded-values! method-env body {:routine? true
                                                     :returns-value? (some? return-type)}))

      ;; Check rescue clause
      (when rescue
        (let [rescue-env (make-type-env method-env)]
          (env-add-var rescue-env "exception" "Any")
          (doseq [stmt rescue]
            (check-statement rescue-env stmt))))

      (let [normal-path-returns? (body-may-complete-normally? body)
            rescue-path-returns? (when rescue (body-may-complete-normally? rescue))
            normal-path-inits? (result-definitely-assigned-in-body? body false)
            rescue-path-inits? (when rescue (result-definitely-assigned-in-body? rescue false))]
        (when (and return-type
                   ;; Through any alias: `Vector = Array[Real]` has the Array's
                   ;; zero value, an empty array, as `Array[Real]` itself does.
                   (attached-non-scalar-type? (expand-type-aliases method-env return-type))
                   (or (and normal-path-returns? (not normal-path-inits?))
                       (and rescue-path-returns? (not rescue-path-inits?))))
          (let [msg (str Routine " returns " (display-type return-type)
                         ", but not every path through it assigns `result`. Assign it on"
                         " every path (an `else` branch, say), or make the return type"
                         " detachable (`?" (display-type return-type) "`) so it may stay nil.")]
            (with-type-error-location
              method
              #(throw (ex-info (str Routine " does not initialize result")
                               {:error (type-error msg)})))))))

;; Check postconditions
    (doseq [assertion ensure]
      (let [cond-type (check-contract-condition method-env (:condition assertion))]
        (when-not (= cond-type "Boolean")
          (throw (ex-info (str "Postcondition must be Boolean in " routine)
                          {:error (type-error
                                   (str "Postcondition must be Boolean, got " cond-type))}))))))))

(declare check-constructor*)

(defn check-constructor
  "Check a constructor definition"
  [env class-name constructor]
  (binding [*current-routine* (when *effects* [:constructor class-name (:name constructor)])
            *fresh-locals* (if *effects*
                             (fresh-locals [(:body constructor) (:rescue constructor)] (:params constructor))
                             #{})]
    (when *effects*
      (swap! (:notes *effects*) update *current-routine* #(or % {})))
    (binding [*routine-locals* (if *routines* (atom {}) *routine-locals*)
              *type-params* (if *routines* (class-type-params env class-name) *type-params*)]
      (with-retry-spans #(check-constructor* env class-name constructor))
      (when *routines*
        (record-routine! env class-name (assoc constructor :constructor? true) @*routine-locals*)))))

(defn- check-constructor*
  [env class-name {:keys [name params require body ensure rescue] :as constructor}]
  (check-distinct-parameters! params "constructor" name)
  (check-old-and-retry! "constructor" name params require body ensure)
  (require-declared-param-types! class-name "constructor" name params)
  (let [ctor-env (make-type-env env)]
    ;; Track current class for this/super resolution
    (env-add-var ctor-env "__current_class__" class-name)
    ;; Mark constructor context so once-field writes are permitted
    (env-add-var ctor-env "__in_constructor__" true)

    ;; Validate parameter type annotations (generic constraints)
    (with-type-error-location
      constructor
      (fn []
        (doseq [param params]
          (when (:type param)
            (validate-type-annotation env (:type param))))))
    ;; Add parameters
    (doseq [param params]
      (env-add-var ctor-env (:name param) (or (:type param) "Any")))

    ;; Check preconditions
    (doseq [assertion require]
      (when assertion
        (let [cond-type (check-contract-condition ctor-env (:condition assertion))]
          (when-not (= cond-type "Boolean")
            (throw (ex-info (str "Precondition must be Boolean in constructor " name)
                            {:error (type-error
                                     (str "Precondition must be Boolean, got " cond-type))}))))))
    (check-routine-variant! ctor-env (:variant constructor) (str "constructor " name))
    ;; A constructor checks its own `require` only, none inherited, so the
    ;; body starts with it true.
    (doseq [assertion require
            :when assertion]
      (learn-facts! ctor-env (:condition assertion) true))
    (when rescue
      (kill-retried-narrowing! ctor-env body rescue))

    ;; Check body
    (check-missing-call-parens! ctor-env body)
    (check-statements ctor-env body)
    (check-ghost! ctor-env class-name constructor body rescue)
    (check-no-discarded-values! ctor-env body {:routine? true :returns-value? false})

    ;; Check postconditions
    (doseq [assertion ensure]
      (when assertion
        (let [cond-type (check-contract-condition ctor-env (:condition assertion))]
          (when-not (= cond-type "Boolean")
            (throw (ex-info (str "Postcondition must be Boolean in constructor " name)
                            {:error (type-error
                                     (str "Postcondition must be Boolean, got " cond-type))}))))))

    ;; Check rescue clause
    (when rescue
      (let [rescue-env (make-type-env ctor-env)]
        (env-add-var rescue-env "exception" "Any")
        (doseq [stmt rescue]
          (check-statement rescue-env stmt))))))

;;
;; Class Type Checking
;;

(defn- bind-inherited-constants!
  "Seed TARGET-ENV with the constants CLASS-DEF inherits, nearest parent last so
   it wins. A constant's initializer may name one — `class Derived inherit Base`
   with `C = B + 1` — which is the only reason an initializer needs to see
   anything beyond its own class. Constants only: an inherited *field* has no
   value at collect time and is not in scope here."
  [target-env env class-def]
  (letfn [(walk [cn visited]
            (when (and cn (not (contains? visited cn)))
              (when-let [cd (env-lookup-class env cn)]
                (let [visited' (conj visited cn)]
                  (doseq [{:keys [parent]} (:parents cd)]
                    (walk parent visited'))
                  (doseq [m (feature-members cd)]
                    (when (and (= (:type m) :field)
                               (:constant? m)
                               (public-member? m)
                               (:field-type m))
                      (env-add-var target-env (:name m) (:field-type m))))))))]
    (doseq [{:keys [parent]} (:parents class-def)]
      (walk parent #{}))))

(defn collect-class-signatures!
  "Register CLASS-DEF and its method and constructor signatures in ENV, which
   is all method lookup needs (the first half of collect-class-info, without
   inferring constant types). Used by lowering to type calls on program
   classes."
  [env {:keys [name body] :as class-def}]
  (env-add-class env name class-def)
  ;; Collect method and constructor signatures *before* inferring constant
  ;; types: a constant's initializer may construct the class itself
  ;; (`RED = create Color.make(255, 0, 0)`) or call one of its routines, and
  ;; every signature here is declared, so none depends on a constant's type.
  ;; Reads class-def directly rather than re-fetching it via
  ;; (env-lookup-class env name): when `name` is a bare name flagged
  ;; ambiguous (docs/proposals/namespaces.md, Phase 2), that lookup throws —
  ;; and this pass runs unconditionally over every class in
  ;; `visible-classes`, including the one that happens to win the bare-name
  ;; collapse, regardless of whether the program ever actually references
  ;; the bare name. Re-fetching through env-lookup-class turned that into an
  ;; eager, presence-based throw for every ambiguous pair, defeating the
  ;; reference-time design Phase 2 was built around; reading the local
  ;; binding restores it.
  (doseq [section body]
    (cond
      (= (:type section) :feature-section)
      (doseq [member (:members section)]
        (when (= (:type member) :method)
          (env-add-method env name (:name member)
                          {:params (:params member)
                           :return-type (:return-type member)
                           :alias (:alias member)})))

      (= (:type section) :constructors)
      (doseq [ctor (:constructors section)]
        (env-add-method env name (:name ctor)
                        {:params (:params ctor)
                         :return-type name})))))

(defn collect-class-info
  "Collect class information (first pass)"
  [env {:keys [name body] :as class-def}]
  (collect-class-signatures! env class-def)

  ;; Collect fields/constants and infer constant types.
  ;;
  ;; A constant's initializer may name an earlier constant of the same class
  ;; (`feature A = 1  B = A + 1`), so the names must be in scope to infer its
  ;; type — but only *here*. Binding them into `env` would make every field name
  ;; in the program, private ones included, a readable and assignable global
  ;; initialized to nil: `class Account feature balance: Integer end` was enough
  ;; to make a bare `print(balance)` typecheck at top level and evaluate to nil,
  ;; which is exactly the void the type system exists to rule out. Field access
  ;; inside a class is bound properly by `bind-visible-class-fields!` in
  ;; `check-class`, which also honours inherited-field visibility and generic
  ;; substitution — neither of which this pass could.
  (let [const-env (doto (make-type-env env)
                    (bind-inherited-constants! env class-def))
        updated-body
        (mapv (fn [section]
                (if (= (:type section) :feature-section)
                  (update section :members
                          (fn [members]
                            (mapv (fn [member]
                                    (let [member (if (:visibility member)
                                                   member
                                                   (assoc member :visibility (:visibility section)))]
                                      (if (= (:type member) :field)
                                        (if (:constant? member)
                                          (let [inferred-type (check-expression const-env (:value member))
                                                final-type (or (:field-type member) inferred-type)]
                                            (when (:field-type member)
                                              (with-type-error-location
                                                member
                                                (fn [] (validate-type-annotation const-env (:field-type member))))
                                              (when (any-into-concrete-without-convert? const-env (:field-type member) inferred-type)
                                                (throw-any-narrowing-error! (str "constant '" (:name member) "'") (:field-type member)))
                                              (when-not (types-compatible? const-env inferred-type (:field-type member))
                                                (throw (ex-info (str "Type mismatch in constant " (:name member))
                                                                {:error (type-error
                                                                         (str "Cannot assign " (display-type inferred-type)
                                                                              " to constant '" (:name member)
                                                                              "' of type "
                                                                              (display-type (:field-type member))))}))))
                                            (env-add-var const-env (:name member) final-type)
                                            (assoc member :field-type final-type))
                                          (do
                                            (env-add-var const-env (:name member) (:field-type member))
                                            member))
                                        member)))
                                  members)))
                  section))
              body)
        updated-class-def (assoc class-def :body updated-body)]
    (env-add-class env name updated-class-def)))

(defn- java-type-parent
  "The reflected Class for parent-name, when it names an imported Java type
   (interface or class) rather than a Nex class. Nil for a Nex class or an
   unresolvable name. resolve-imported-java-class already returns nil for a
   real Nex class (its class-def has no :import and its bare name has no
   dot), so no extra guard is needed here."
  [env parent-name]
  (resolve-imported-java-class env parent-name))

(def ^:private object-instance-methods
  "[name arity] of java.lang.Object's own public instance methods. Some
   interfaces (Comparator is the standard example) redeclare equals(Object)
   purely for documentation; reflection reports it as abstract on the
   interface, but javac never requires an implementor to write it, since
   every class already inherits a concrete equals from Object regardless of
   what the interface says. Excluded here for the same reason."
  #{["equals" 1] ["hashCode" 0] ["toString" 0]})

(defn- java-interface-abstract-methods
  "[name arity] pairs for KLASS's abstract instance methods — the members a
   Nex class inheriting this interface/class must provide. Every non-default,
   non-static interface method is necessarily abstract, which is why Phase
   1 (interfaces only) worked without an explicit Modifier/isAbstract check —
   but Phase 2 also reflects concrete Java classes, whose non-static methods
   are mostly *not* abstract (Thread has none), so the check is required here
   to avoid demanding an override of every inherited concrete method. Also
   excludes Object's own methods (always already provided, see
   object-instance-methods)."
  [^Class klass]
  (->> (.getMethods klass)
       (remove (fn [^java.lang.reflect.Method m]
                 (let [mods (.getModifiers m)]
                   (or (.isDefault m)
                       (java.lang.reflect.Modifier/isStatic mods)
                       (not (java.lang.reflect.Modifier/isAbstract mods))))))
       (map (fn [^java.lang.reflect.Method m]
              [(.getName m) (alength (.getParameterTypes m))]))
       (remove object-instance-methods)
       distinct))

(defn- class-provides-method?
  "True when CLASS-NAME declares, or inherits through its Nex parent chain, a
   method member named METHOD-NAME with exactly ARITY params. Java-interface/
   -class parents contribute nothing here (they have no Nex feature members);
   only the Nex side of the inheritance chain is walked."
  [env class-name method-name arity]
  (letfn [(walk [cn visited]
            (when (and cn (not (contains? visited cn)))
              (when-let [class-def (env-lookup-class env cn)]
                (or (some (fn [m]
                            (and (= (:type m) :method)
                                 (= (:name m) method-name)
                                 (= (count (or (:params m) [])) arity)))
                          (feature-members class-def))
                    (some (fn [{:keys [parent]}] (walk parent (conj visited cn)))
                          (:parents class-def))))))]
    (boolean (walk class-name #{}))))

(defn- check-java-interface-conformance
  "For each `inherit` entry that resolves to an imported Java type — an
   interface (Phase 1) or a concrete/abstract class (Phase 2) — require the
   class to provide every abstract method the Java type declares, matched by
   exact Java name and arity (see the java-interop proposal's settled naming
   convention — no snake_case/camelCase bridging). A no-op for a concrete
   class with no abstract methods (Thread, JFrame, ...) — the vast majority
   of Phase 2's use cases."
  [env class-name parents]
  (doseq [{:keys [parent]} parents]
    (when-let [^Class klass (java-type-parent env parent)]
      (let [missing (->> (java-interface-abstract-methods klass)
                         (remove (fn [[m-name arity]]
                                   (class-provides-method? env class-name m-name arity))))]
        (when (seq missing)
          (throw (ex-info (str "Class " class-name " does not implement " parent)
                          {:error (type-error
                                   (str "Class " class-name " inherits " parent
                                        " but does not implement its abstract member(s): "
                                        (str/join ", "
                                                  (map (fn [[m-name arity]]
                                                         (str m-name "(" arity
                                                              (if (= arity 1) " arg)" " args)")))
                                                       missing))
                                        ". Declare a method with the exact Java name and arity"
                                        " for each."))})))))))

(defn check-inheritance
  "Check that inheritance declarations are valid"
  [env class-name parents]
  ;; class-name-identity-normalized once, up front: cycle-path's own walk and
  ;; the self-inheritance check below both compare a chain-walked :parent
  ;; string against CLASS-NAME, and that :parent string may be qualified
  ;; ("path.Loop") even when CLASS-NAME is bare ("Loop") or vice versa — the
  ;; same class reached back through a different spelling than the one this
  ;; particular pass (check-program registers every interned class under
  ;; both its bare AND qualified identity, running this check once per key)
  ;; happens to be validating it under. Comparing raw strings let a genuine
  ;; self- or cyclic-inheritance escape detection whenever the closing edge
  ;; of the cycle used the "other" spelling — the same identity gap already
  ;; fixed for ordinary and generic subtyping, sealed match exhaustiveness,
  ;; and generic match-clause binding.
  (let [class-identity (class-name-identity env class-name)]
    (letfn [(cycle-path [start-parent]
              (letfn [(visit [current path seen]
                        (cond
                          (= (class-name-identity env current) class-identity)
                          (conj path current)

                          (contains? seen current)
                          nil

                          :else
                          (when-let [class-def (env-lookup-class env current)]
                            (let [seen' (conj seen current)
                                  path' (conj path current)]
                              (some #(visit (:parent %) path' seen')
                                    (:parents class-def))))))]
                (visit start-parent [class-name] #{class-name})))]
      (doseq [{:keys [parent]} parents]
    ;; Check that parent class exists: a Nex class, a builtin, or an imported
    ;; Java interface or class (docs/proposals/java-interop.md). The
    ;; at-most-one-concrete-Java-class constraint (JVM single inheritance) is
    ;; checked once below, across the whole parents list, not per entry here.
        (let [parent-def (env-lookup-class env parent)
              real-nex-class? (and parent-def (not (:import parent-def)))
              java-class (when-not real-nex-class? (resolve-imported-java-class env parent))]
          (when-not (or real-nex-class? (builtin-type? parent) java-class)
            (throw (ex-info (str "Parent class " parent " not found for class " class-name)
                            {:error (type-error
                                     (str "Undefined parent class: " parent))}))))
        (when (= (class-name-identity env parent) class-identity)
          (throw (ex-info (str "Class " class-name " cannot inherit from itself")
                          {:error (type-error
                                   (str "Class " class-name " cannot inherit from itself"))})))
        (when-let [path (cycle-path parent)]
          (throw (ex-info (str "Cyclic inheritance detected: " (str/join " -> " path))
                          {:error (type-error
                                   (str "Cyclic inheritance detected: "
                                        (str/join " -> " path)))}))))
      (let [concrete-java-parents (->> parents
                                       (map :parent)
                                       (filter (fn [parent]
                                                 (let [parent-def (env-lookup-class env parent)
                                                       real-nex-class? (and parent-def (not (:import parent-def)))]
                                                   (when-let [^Class klass (and (not real-nex-class?)
                                                                                (resolve-imported-java-class env parent))]
                                                     (not (.isInterface klass)))))))]
        (when (< 1 (count concrete-java-parents))
          (throw (ex-info (str "Class " class-name " cannot extend more than one Java class")
                          {:error (type-error
                                   (str "Class " class-name " inherits more than one concrete Java class ("
                                        (str/join ", " concrete-java-parents)
                                        ") — the JVM allows extending only one."))}))))
      (check-java-interface-conformance env class-name parents))))

(defn- substitute-method-types
  "Apply a generic substitution map to a method member's parameter and return
   types, so an inherited routine's signature is expressed in the heir's type
   context."
  [member subst]
  (if (empty? subst)
    member
    (-> member
        (update :params (fn [ps]
                          (mapv (fn [p]
                                  (if (:type p)
                                    (update p :type #(resolve-generic-type % subst))
                                    p))
                                ps)))
        (update :return-type #(when % (resolve-generic-type % subst))))))

(defn- inherited-method-member
  "Walk the parent chain and return the nearest ancestor's method member (a
   feature-member map) whose name and arity match, with its parameter and return
   types substituted into the heir's type context by resolving the generic type
   arguments supplied on each `inherit` clause. Returns nil if the routine is not
   inherited. This is the routine an override redefines."
  [env parents method-name arity]
  (letfn [(search [parent-entry subst visited]
            (let [cn (:parent parent-entry)]
              (when (and (string? cn) (not (contains? visited cn)))
                (let [class-def (env-lookup-class env cn)
                      ;; Map this class's own generic params to heir-context types,
                      ;; resolving the inherit-clause arguments through the
                      ;; substitution accumulated from classes below it.
                      args (mapv #(resolve-generic-type % subst)
                                 (or (:generic-args parent-entry) []))
                      subst' (or (build-generic-type-map env {:base-type cn :type-args args}) {})
                      visited' (conj visited cn)
                      own (when class-def
                            (some (fn [member]
                                    (when (and (= (:type member) :method)
                                               (= (:name member) method-name)
                                               (= (count (or (:params member) [])) arity))
                                      member))
                                  (feature-members class-def)))]
                  (or (when own (substitute-method-types own subst'))
                      (when class-def
                        (some (fn [pe] (search pe subst' visited'))
                              (:parents class-def))))))))]
    (some (fn [pe] (search pe {} #{})) parents)))

(defn- all-deferred-method-keys
  "[[name arity] ...], distinct, for every declaration-only (`deferred`)
   method declared anywhere in class-name's own body or its ancestor chain —
   regardless of whether some other ancestor already overrides it. Paired
   with `effective-method-member` below to check that each one actually has
   a body somewhere between class-name and that declaration.

   `Function` (`nex.types.bootstrap/build-function-base-class`) is excluded:
   it deliberately declares call0..call32 all deferred as a menu of arity
   overloads, not a contract every implementor must fully satisfy — every
   function-value class (from a top-level `function`, an anonymous `fn`, or
   a `spawn` closure) inherits it and implements only the single call<N>
   matching its own arity, by design, forever leaving the other 32 deferred."
  [env class-name]
  (letfn [(walk [cn visited]
            (when (and cn (not= cn "Function") (not (contains? visited cn)))
              (let [class-def (env-lookup-class env cn)
                    visited' (conj visited cn)]
                (when class-def
                  (concat
                   (keep (fn [member]
                           (when (and (= (:type member) :method)
                                      (:declaration-only? member))
                             [(:name member) (count (or (:params member) []))]))
                         (feature-members class-def))
                   (mapcat (fn [{:keys [parent]}] (walk parent visited'))
                           (:parents class-def)))))))]
    (distinct (walk class-name #{}))))

(defn- effective-method-member
  "The feature member that answers method-name/arity when called on an
   instance of class-name: its own definition if it has one, otherwise the
   nearest ancestor's (see `inherited-method-member`). `:declaration-only?`
   on the result means nothing between class-name and the declaring
   ancestor supplies a body."
  [env class-name method-name arity]
  (let [class-def (env-lookup-class env class-name)
        own (when class-def
              (some (fn [member]
                      (when (and (= (:type member) :method)
                                 (= (:name member) method-name)
                                 (= (count (or (:params member) [])) arity))
                        member))
                    (feature-members class-def)))]
    (or own
        (when class-def
          (inherited-method-member env (:parents class-def) method-name arity)))))

;; Only a `deferred class` may leave a feature unimplemented — Nex's
;; Eiffel-style abstract-method contract. Without this check, a concrete
;; class that skips an inherited deferred method (or declares its own
;; `deferred` without being a deferred class) compiles and instantiates
;; fine, and only fails the first time the missing method is actually
;; called — as a raw JVM "Internal error" naming a synthetic
;; `__method_<name>$arityN` symbol, with nothing pointing back at the
;; missing override.
(defn- direct-function-value-class?
  "True for a class whose own `inherit` clause names the builtin `Function`
   base directly -- the shape every function-value class has, since walker.clj
   and lower.clj are the only places that ever write `:parents [{:parent
   \"Function\"}]` (a top-level `function`, an anonymous `fn`, a `spawn`
   closure, and a `declare function` forward-declaration stub)."
  [class-def]
  (boolean (some #(= "Function" (:parent %)) (:parents class-def))))

(defn- check-deferred-methods-implemented!
  [env class-name class-def]
  (when (and (not (:deferred? class-def))
             ;; A function-value class's own call<N> is exempt for two
             ;; reasons: `all-deferred-method-keys` already excludes the 32
             ;; other call arities Function declares but this class will
             ;; never implement, by design (see its docstring) -- but a
             ;; `declare function` forward-declaration stub's *own* call<N> is
             ;; itself still declaration-only at this point (its real `function
             ;; ... end` body arrives in a later statement/cell), which is
             ;; exactly as legitimate, not a class that will never be
             ;; completed.
             (not (direct-function-value-class? class-def)))
    (doseq [[m-name arity] (all-deferred-method-keys env class-name)
            ;; An interned class is checked under its qualified name too
            ;; (`geometry.Triangle`); the message names it as source does,
            ;; so the two checks report one error.
            :let [class-name-shown (or (:true-name class-def) class-name)]]
      (let [member (effective-method-member env class-name m-name arity)
            class-name class-name-shown]
        (when (:declaration-only? member)
          (throw (ex-info (str "Class " class-name " does not implement deferred method " m-name)
                          {:error (type-error
                                   (if-let [{:keys [target source-file line]} (:extension member)]
                                     ;; Declared by an `extend` block, possibly in a
                                     ;; module this class's author never saw: say
                                     ;; where, and how to supply it from outside.
                                     (str "Class '" class-name "' does not implement deferred feature '"
                                          m-name "', declared by 'extend " target "'"
                                          (when line
                                            (str " at " (when source-file (str source-file ", "))
                                                 "line " line))
                                          ". Add 'extend " class-name " feature " m-name
                                          " ... end', give '" m-name "' a default body in 'extend "
                                          target "', or declare '" class-name "' 'deferred'.")
                                     (str "Class '" class-name "' does not implement deferred method '"
                                          m-name "'. Provide a body for '" m-name
                                          "', or declare '" class-name "' itself 'deferred'.")))})))))))

(def ^:private builtin-protocol-classes
  "The builtin classes whose routines live only in the method table (their
   `:body` is empty), so `inherited-method-member` never sees them. Any is
   every class's implicit root; Comparable is reached through `inherit`."
  #{"Any" "Comparable"})

(defn- inherited-method-members
  "Every routine named METHOD-NAME of ARITY that the heir redefines: the
   nearest one along each `inherit` clause, deduplicated (a diamond reaches the
   same declaration twice). An override must conform to all of them, not just
   the first parent's, or `Both inherit L, R` may narrow R's parameter."
  [env parents method-name arity]
  (->> parents
       (keep #(inherited-method-member env [%] method-name arity))
       distinct
       vec))

(defn- inherited-protocol-method-member
  "The signature of a builtin protocol routine (Any.equals, Any.hash,
   Comparable.compare, ...) that a method named METHOD-NAME of ARITY redefines, or
   nil. Explicit protocol ancestors are tried before the implicit Any."
  [env parents method-name arity]
  (letfn [(ancestors [class-name visited]
            (if (or (not (string? class-name)) (contains? visited class-name))
              visited
              (reduce (fn [seen pe] (ancestors (:parent pe) seen))
                      (conj visited class-name)
                      (:parents (env-lookup-class env class-name)))))]
    (let [reached (reduce (fn [seen pe] (ancestors (:parent pe) seen)) #{} parents)]
      (some (fn [cn]
              (when (or (= cn "Any") (contains? reached cn))
                (when-let [sig (env-lookup-method env cn method-name arity)]
                  (assoc sig :name method-name))))
            ["Comparable" "Any"]))))

(defn- check-override-conformance
  "Enforce CONTRAVARIANT parameters and COVARIANT return for a method that
   overrides an inherited routine of the same name and arity. The inherited
   signature is first substituted into the heir's type context (so a method
   inherited from, say, Container[Integer] is compared with T resolved to
   Integer). A type still naming one of the heir's own generic parameters after
   that substitution is compared like any other: `Stack[E] inherit
   Container[E]` cannot take `store(x: Integer)`, since E may be String. ENV
   must therefore be the class env, where those parameters are registered.

   The override must conform to the routine inherited along every `inherit`
   clause, not only the first. A builtin protocol routine counts as inherited too: every class has Any's
   `equals(other: Any)`, so `equals(other: Rational)` narrows a parameter
   exactly as an override of a user ancestor's routine would."
  [env class-name parents member]
  (when (= (:type member) :method)
    (let [m-name (:name member)
          m-params (or (:params member) [])
          arity (count m-params)
          parent-ms (or (seq (inherited-method-members env parents m-name arity))
                        (some-> (inherited-protocol-method-member env parents m-name arity) list))]
      (doseq [parent-m parent-ms]
        ;; Parameters are contravariant: each inherited parameter type must
        ;; conform to the overriding parameter type (the override must accept at
        ;; least what the inherited routine accepted).
        (doseq [[idx pp cp] (map vector (range) (or (:params parent-m) []) m-params)]
          (let [pt (:type pp) ct (:type cp)]
            ;; types-compatible? lets Any stand for any type, so an
            ;; inherited `Any` parameter would pass for any narrowing of it.
            (when (and pt ct
                       (or (narrows-any? env ct pt)
                           (not (types-compatible? env pt ct))))
              (throw (ex-info (str "Invalid override of '" m-name "'")
                              {:error (type-error
                                       (str "Override of '" m-name "' in class '" class-name
                                            "' narrows parameter " (inc idx) " from "
                                            (display-type pt) " to " (display-type ct)
                                            ". Parameters are contravariant: an overriding routine must "
                                            "accept at least what the inherited one accepts. Keep the wider "
                                            "type and narrow inside with convert/match, or use generics."))})))))
        ;; Return is covariant: the overriding return type must conform to the
        ;; inherited return type.
        (let [pr (:return-type parent-m) cr (:return-type member)]
          (when (and pr cr
                     (or (narrows-any? env pr cr)
                         (not (types-compatible? env cr pr))))
            (throw (ex-info (str "Invalid override of '" m-name "'")
                            {:error (type-error
                                     (if (:synthesized-getter? member)
                                       (str "Attribute '" m-name "' in class '" class-name
                                            "' redeclares the inherited query '" m-name "': "
                                            (display-type pr) " with type " (display-type cr)
                                            ", which does not conform. The attribute's type must "
                                            "conform to the query's return type.")
                                       (str "Override of '" m-name "' in class '" class-name
                                            "' changes the return type from " (display-type pr)
                                            " to " (display-type cr) ", which does not conform. "
                                            "Returns are covariant: the overriding return type must "
                                            "conform to the inherited one.")))}))))))))

(defn- inherited-attribute-member
  "The nearest ancestor's non-constant field named FIELD-NAME, or nil."
  [env parents field-name]
  (letfn [(search [class-name visited]
            (when (and (string? class-name) (not (contains? visited class-name)))
              (when-let [class-def (env-lookup-class env class-name)]
                (or (some (fn [member]
                            (when (and (= (:type member) :field)
                                       (not (:constant? member))
                                       (= (:name member) field-name))
                              (assoc member :declaring-class class-name)))
                          (feature-members class-def))
                    (some #(search (:parent %) (conj visited class-name))
                          (:parents class-def))))))]
    (some #(search (:parent %) #{}) parents)))

(defn- inherited-routine-arities
  "Arities of every routine named ROUTINE-NAME declared by some ancestor."
  [env parents routine-name]
  (letfn [(walk [class-name visited]
            (when (and (string? class-name) (not (contains? visited class-name)))
              (when-let [class-def (env-lookup-class env class-name)]
                (concat (keep (fn [member]
                                (when (and (= (:type member) :method)
                                           (= (:name member) routine-name))
                                  (count (or (:params member) []))))
                              (feature-members class-def))
                        (mapcat #(walk (:parent %) (conj visited class-name))
                                (:parents class-def))))))]
    (set (mapcat #(walk (:parent %) #{}) parents))))

;; Ambiguous inherited names (Definition §4.9). Members a class inherits
;; through two parents that match by name and arity are one member reached
;; twice when they share an origin (a diamond), and two unrelated members
;; otherwise. A class may inherit both, but an unqualified use of the name on
;; it is rejected: inside the class an ancestor name says which one is meant
;; (`A.x`); a client can use the object as an `A`. Declaring the member in
;; the class itself settles it, and deferred routines join instead.

(def ^:dynamic *member-origins-cache*
  "nil, or an atom {class-identity -> member table} shared by one program
   check (see check-program)."
  nil)

(defn- member-match-key
  "What members are matched by: [kind name arity]. Fields and constants
   match zero-argument routines; constructors match only constructors."
  [member]
  (case (:type member)
    :field [:feature (:name member) 0]
    :method [:feature (:name member) (count (or (:params member) []))]
    nil))

(defn- class-own-member-keys
  "Match keys of the public members CLASS-DEF declares itself, constructors
   included. Private members are left out: an heir never reaches them."
  [class-def]
  (set (concat (keep member-match-key (filter public-member? (feature-members class-def)))
               (->> (:body class-def)
                    (filter #(= :constructors (:type %)))
                    (mapcat :constructors)
                    (map (fn [c] [:create (:name c) (count (or (:params c) []))]))))))

(defn- builtin-table-member-keys
  "Match keys of the routines a builtin class (Any, Comparable) has only in
   the method table."
  [env class-name]
  (for [[m-name by-arity] (get @(:methods (env-root env)) class-name)
        arity (keys by-arity)]
    [:feature m-name arity]))

(defn- deferred-in-parent?
  "True when what PARENT passes on for match key K is a deferred routine."
  [env parent [kind m-name arity]]
  (and (= kind :feature)
       (not (java-type-parent env parent))
       (boolean (:declaration-only? (effective-method-member env parent m-name arity)))))

(declare member-table)

(defn- parent-member-table
  "The member table of what PARENT-ENTRY (an `inherit` clause) passes on."
  [env parent-entry memo]
  (if-let [^Class klass (java-type-parent env (:parent parent-entry))]
    (let [origin (.getName klass)]
      (into {} (for [^java.lang.reflect.Method m (.getMethods klass)
                     :when (not (java.lang.reflect.Modifier/isStatic (.getModifiers m)))
                     :let [k [:feature (.getName m) (.getParameterCount m)]]]
                 [k {:origins #{[origin k]}}])))
    (member-table env (:parent parent-entry) memo)))

(defn- combine-inherited
  "One key's entry from the VERSIONS ([parent entry] ...) the parents pass on:
   the union of their origins, and :clash [p1 p2] when two of them are
   unrelated (no shared origin, not both deferred) or a parent already
   carries an unsettled clash."
  [env k versions]
  {:origins (apply set/union (map (comp :origins second) versions))
   :clash (or (some (comp :clash second) versions)
              (first (for [[i [p1 e1]] (map-indexed vector versions)
                           [p2 e2] (drop (inc i) versions)
                           :when (and (empty? (set/intersection (:origins e1) (:origins e2)))
                                      (not (and (deferred-in-parent? env p1 k)
                                                (deferred-in-parent? env p2 k))))]
                       [p1 p2])))})

(defn- member-table
  "Match key -> {:origins #{[declaring-class key] ...}, :clash [p1 p2]?} for
   every public member of CLASS-NAME, declared or inherited. A member the
   class declares takes the origins of the inherited members it redefines,
   or is its own origin when it redefines none, and is never a clash."
  [env class-name memo]
  (let [class-id (class-name-identity env class-name)]
    (if-let [known (get @memo class-id)]
      known
      (do
        ;; A cycle (reported by check-inheritance) must not recurse forever.
        (swap! memo assoc class-id {})
        (let [table-of (fn [cn] (into {} (map (fn [k] [k {:origins #{[cn k]}}])
                                              (builtin-table-member-keys env cn))))
              any-table (table-of "Any")
              class-def (env-lookup-class env class-name)
              result (cond
                       (contains? builtin-protocol-classes class-name)
                       (merge any-table (table-of class-name))

                       (nil? class-def)
                       any-table

                       :else
                       (let [per-parent (map (fn [pe] [(:parent pe) (parent-member-table env pe memo)])
                                             (:parents class-def))
                             inherited (into {}
                                             (for [k (distinct (concat (keys any-table)
                                                                       (mapcat (comp keys second) per-parent)))
                                                   :let [versions (keep (fn [[p t]]
                                                                          (when-let [e (get t k)] [p e]))
                                                                        per-parent)]]
                                               [k (if (seq versions)
                                                    (combine-inherited env k versions)
                                                    (get any-table k))]))]
                         (into inherited
                               (map (fn [k] [k {:origins (or (:origins (get inherited k))
                                                             #{[class-id k]})}]))
                               (class-own-member-keys class-def))))]
          (swap! memo assoc class-id result)
          result)))))

(defn check-ambiguous-member!
  "Reject a use of member K ([kind name arity]) on CLASS-NAME when the class
   inherits two unrelated members that match K and declares none itself.
   ENV is where the use is written: inside CLASS-NAME or a descendant, the
   message suggests an ancestor name; elsewhere, using the object as one of
   the parents."
  [env class-name [kind m-name arity :as k]]
  (when (and (string? class-name) (env-lookup-class env class-name))
    (let [memo (or *member-origins-cache* (atom {}))]
      (when-let [[p1 p2] (:clash (get (member-table env class-name memo) k))]
        (let [shown (or (:true-name (env-lookup-class env class-name)) class-name)
              current (env-lookup-var env "__current_class__")
              inside? (and current (types-compatible? env current class-name))
              constant? (and (= kind :feature) (zero? arity)
                             (some? (lookup-class-constant env p1 m-name)))
              spelled (fn [p] (str p "." m-name (when (or (pos? arity) (= kind :create)) "(...)")))
              a-or-an (fn [p] (str (if (re-find #"(?i)^[aeiou]" p) "an '" "a '") p "'"))
              what (if (= kind :create) "constructors" "features")
              advice (cond
                       (= kind :create)
                       (str "Give '" shown "' a constructor of its own named '" m-name
                            "'; it can delegate to '" (spelled p1) "' or '" (spelled p2) "'.")

                       (or inside? constant?)
                       (str "Write '" (spelled p1) "' or '" (spelled p2)
                            "' to say which one you mean.")

                       :else
                       (str "Use the object as " (a-or-an p1) " or " (a-or-an p2)
                            " to reach one of them, or give '" shown
                            "' a feature of its own that exposes the one it means."))
              msg (str "'" m-name "' is ambiguous on '" shown "': it inherits unrelated "
                       what " named '" m-name "' from '" p1 "' and from '" p2 "'. " advice)]
          (throw (ex-info msg {:error (type-error msg)})))))))

(defn- inherited-contract-declarations
  "Every public ancestor declaration of METHOD-NAME/ARITY, each class once:
   the declarations whose contracts an override inherits (as both backends
   assemble them). `:seed?` marks one that overrides nothing -- the routine's
   first declaration on that inheritance path."
  [env parents method-name arity]
  (let [declares (fn [class-def]
                   (some (fn [member]
                           (when (and (= (:type member) :method)
                                      (= (:name member) method-name)
                                      (= (count (or (:params member) [])) arity)
                                      (public-member? member))
                             member))
                         (feature-members class-def)))]
    (letfn [;; SEEN maps each class walked to whether it, or an ancestor of
            ;; it, declares the routine, so a diamond's shared ancestor is
            ;; reported once and still tells each heir it is not a seed.
            (walk [cn seen]
              (if (contains? seen cn)
                [[] seen (get seen cn)]
                (let [class-def (when (string? cn) (env-lookup-class env cn))
                      [found seen' parents-declare?]
                      (reduce (fn [[acc seen-so-far any?] {:keys [parent]}]
                                (let [[decls seen-next declares?] (walk parent seen-so-far)]
                                  [(into acc decls) seen-next (or any? declares?)]))
                              [[] seen false]
                              (when class-def (:parents class-def)))
                      own (when class-def (declares class-def))
                      declares? (boolean (or parents-declare? own))]
                  [(cond-> found
                     own (conj {:class-name cn :member own :seed? (not parents-declare?)}))
                   (assoc seen' cn declares?)
                   declares?])))]
      (first (reduce (fn [[acc seen] {:keys [parent]}]
                       (let [[decls seen'] (walk parent seen)]
                         [(into acc decls) seen']))
                     [[] {}]
                     parents)))))

(defn- check-override-contracts
  "An override inherits every ancestor's contract. Its own `require` can only
   widen the inherited precondition (the two are OR-ed), so one added below a
   first declaration that has no precondition -- and so admits every call --
   would never be checked; it is rejected rather than silently ignored.
   Inherited assertions are read under the override's parameter names, which
   must not capture any other name those assertions use."
  [env class-name parents member]
  (when (and (= (:type member) :method) (seq parents))
    (let [m-name (:name member)
          params (:params member)
          decls (inherited-contract-declarations env parents m-name (count (or params [])))]
      (when (seq (:require member))
        (when-let [{seed-class :class-name} (first (filter #(and (:seed? %)
                                                                 (empty? (:require (:member %))))
                                                           decls))]
          (throw (ex-info (str "Precondition on '" m-name "' in class '" class-name "' can never be checked")
                          {:error (type-error
                                   (str "Precondition on '" m-name "' in class '" class-name
                                        "' can never be checked: '" m-name "' is first declared in '"
                                        seed-class "' with no precondition, so it accepts every call, "
                                        "and an override can only widen what its ancestors accept. "
                                        "State the precondition on '" seed-class "." m-name
                                        "' (a deferred routine may carry one: `" m-name
                                        "(...) require ... deferred`), or remove it."))}))))
      (doseq [{decl-class :class-name decl :member} decls]
        (let [captured (contracts/captured-names (concat (:require decl) (:ensure decl))
                                                 (:params decl)
                                                 params)]
          (when (seq captured)
            (let [n (first captured)]
              (throw (ex-info (str "Parameter '" n "' of '" m-name "' in class '" class-name
                                   "' hides a name its inherited contract reads")
                              {:error (type-error
                                       (str "Parameter '" n "' of '" m-name "' in class '" class-name
                                            "' takes a name the contract inherited from '" decl-class "."
                                            m-name "' already uses for something else. That contract "
                                            "is checked here under this routine's parameter names, so '"
                                            n "' would then mean the parameter. Rename the parameter."))})))))))))

(defn- check-attribute-redeclaration
  "An inherited attribute may not be redeclared as a routine: the ancestor's
   own code (and its contracts) keeps reading and writing the stored value,
   while every client would see the routine instead. The reverse is allowed
   for a zero-argument query (see nex.redeclare), but not for a routine that
   takes arguments."
  [env class-name parents member]
  (when (seq parents)
    (cond
      (and (= (:type member) :method) (not (:synthesized-getter? member)))
      (when-let [attr (inherited-attribute-member env parents (:name member))]
        (let [n (:name member)]
          (throw (ex-info (str "Invalid redeclaration of attribute '" n "'")
                          {:error (type-error
                                   (str "Routine '" n "' in class '" class-name
                                        "' redeclares the attribute '" n "' inherited from '"
                                        (:declaring-class attr) "'. An attribute cannot be "
                                        "redeclared as a routine: '" (:declaring-class attr)
                                        "' and its contracts would keep using the stored value "
                                        "while clients see the routine. Instead, store the value "
                                        "under another name in '" (:declaring-class attr)
                                        "' and publish '" n "' as a query there; '" class-name
                                        "' can then override that query."))}))))

      (and (= (:type member) :field) (not (:constant? member)))
      (let [arities (inherited-routine-arities env parents (:name member))]
        (when (and (seq arities) (not (contains? arities 0)))
          (let [n (:name member)]
            (throw (ex-info (str "Invalid redeclaration of routine '" n "'")
                            {:error (type-error
                                     (str "Attribute '" n "' in class '" class-name
                                          "' redeclares an inherited routine '" n
                                          "' that takes arguments. Only a query with no "
                                          "arguments can be redeclared as an attribute."))}))))))))

(defn- class-defines-method?
  "True when the class body itself declares a method of the given name."
  [class-def method-name]
  (boolean
   (some (fn [section]
           (and (= (:type section) :feature-section)
                (some (fn [member]
                        (and (= (:type member) :method)
                             (= (:name member) method-name)))
                      (:members section))))
         (:body class-def))))

(defn- check-equals-hash-consistency
  "Equality and hashing must agree: equal objects must hash equal. Warn when a
   class redefines one of `equals`/`hash` without the other, since such a class
   misbehaves as a Set element or Map key."
  [env class-name class-def]
  (let [has-equals (class-defines-method? class-def "equals")
        has-hash (class-defines-method? class-def "hash")]
    (cond
      (and has-equals (not has-hash))
      (env-add-warning env
                       (str "Class '" class-name "' overrides 'equals' but not 'hash'. "
                            "A class that redefines equality should also redefine 'hash' so "
                            "that equal objects hash equal; otherwise it misbehaves as a Set "
                            "element or Map key."))

      (and has-hash (not has-equals))
      (env-add-warning env
                       (str "Class '" class-name "' overrides 'hash' but not 'equals'. "
                            "A custom 'hash' is only meaningful alongside a matching 'equals'.")))))

(defn- constructor-statements
  "STMT and every statement nested inside it. Void-safety asks two questions of
   a constructor body — which fields it assigns, and which parent constructors it
   calls — and both mean \"anywhere the constructor might run\", so both walk
   this. Note a branch counts even when only one arm takes it: the check is a
   guard against forgetting to initialize a field, not a proof that every path
   does."
  [stmt]
  (cons stmt
        (case (:type stmt)
          :if (mapcat constructor-statements
                      (concat (:then stmt)
                              (mapcat :then (:elseif stmt))
                              (:else stmt)))
          :loop (mapcat constructor-statements (concat (:init stmt) (:body stmt)))
          :scoped-block (mapcat constructor-statements
                                (concat (:body stmt) (:rescue stmt)))
          :with (mapcat constructor-statements (:body stmt))
          ;; A case clause's body is a single statement (:body is one node); a
          ;; match clause's is also one statement, but its :body is wrapped in
          ;; a vector (see :matchClause in walker.clj).
          :case (mapcat constructor-statements
                        (concat (keep :body (:clauses stmt))
                                (when-let [e (:else stmt)] [e])))
          :match (mapcat constructor-statements
                         (concat (mapcat :body (:clauses stmt)) (:else stmt)))
          nil)))

(def ^:private self-initializing-types
  "Types whose non-detachable fields need no constructor assignment: a scalar
   starts at its zero value, and an Array, Map or Set field starts empty
   ([], {}, #{})."
  #{"Integer" "Byte" "Integer16" "Integer32" "Real" "Char" "Boolean" "String"
    "Array" "Map" "Set"})

(defn- attachable-init-field-names
  "Names of the fields declared in BODY that a constructor must initialize:
   the attached (non-detachable) ones whose type has no initial value. A
   scalar has a zero value, an Array/Map/Set starts empty, a detachable field
   may be void, and a generic parameter may stand for a scalar, so none of
   those needs one; every other class type (Console, Task, a function type, a
   user class, ...) does."
  [env body]
  (->> body
       (filter #(= :feature-section (:type %)))
       (mapcat :members)
       (filter #(and (= :field (:type %)) (not (:constant? %))))
       (filter (fn [{:keys [field-type]}]
                 ;; Expand a type alias (`declare type Id = Integer`, or an
                 ;; `intern ... as` class alias) before classifying: since
                 ;; env-lookup-class now itself falls back through aliases
                 ;; (so a class alias correctly counts as the real class
                 ;; here), leaving field-type unexpanded would classify by
                 ;; the alias's literal name instead of its target — e.g.
                 ;; `builtin-type?` on the un-expanded name "Id" misses,
                 ;; wrongly treating an aliased scalar as a user class field
                 ;; that requires constructor initialization.
                 (let [t (normalize-type (expand-type-aliases env field-type))
                       a (attachable-type t)
                       base (if (map? a) (:base-type a) a)]
                   (and (not (detachable-type? t))
                        (string? base)
                        (or (builtin-type? base) (some? (env-lookup-class env base)))
                        (not (contains? self-initializing-types base))
                        (not (contains? #{"Void" "Nil"} base))))))
       (map :name)
       set))

(defn- constructor-delegation-calls
  "Every `this.ctor(...)` call statement anywhere in CTOR-BODY, as
   [method-name arg-count] pairs — the same-class constructor delegation
   feature (see [[nex.lower/lower-call-stmt]])."
  [ctor-body]
  (->> (mapcat constructor-statements ctor-body)
       (keep (fn [stmt]
               (when (and (= :call (:type stmt))
                          (map? (:target stmt))
                          (= :this (:type (:target stmt))))
                 [(:method stmt) (count (:args stmt))])))))

(defn- constructor-initialized-fields
  "Attachable fields CTOR-NAME/CTOR-BODY is guaranteed to initialize: its own
   direct `field := v` / `this.field := v` assignments, plus — transitively —
   whatever a `this.ctor(...)` delegation call reaches. Without this, a
   constructor that only initializes its fields by delegating to a sibling
   constructor (`rare(...) do this.with_stats(...) ... end`) is wrongly
   flagged as never initializing them at all, even though every field ends up
   set on every path.

   ALL-CTORS is every constructor declared on this class, for resolving what
   a delegation call names (matched by name *and* arity, since two
   constructors may share a name). VISITED guards a delegation cycle
   (`this.a` calls `this.b` calls `this.a`) from recursing forever; a cycle
   is a user bug the checker need not chase further, so it just stops
   contributing there rather than looping."
  [ctor-name ctor-body all-ctors visited]
  (if (contains? visited ctor-name)
    #{}
    (let [own (->> (mapcat constructor-statements ctor-body)
                   (keep (fn [stmt]
                           (case (:type stmt)
                             :assign (:target stmt)
                             :member-assign (:field stmt)
                             nil)))
                   set)
          visited' (conj visited ctor-name)]
      (reduce (fn [acc [delegated-name arg-count]]
                (if-let [delegated-ctor (some #(when (and (= (:name %) delegated-name)
                                                          (= (count (or (:params %) [])) arg-count))
                                                 %)
                                              all-ctors)]
                  (into acc (constructor-initialized-fields delegated-name (:body delegated-ctor)
                                                            all-ctors visited'))
                  acc))
              own
              (constructor-delegation-calls ctor-body)))))

(defn- needs-constructor-init?
  "True when CLASS-NAME declares an attachable field, or inherits one. Used to
   decide whether a subclass constructor has to chain to a parent's."
  ([env class-name] (needs-constructor-init? env class-name #{}))
  ([env class-name seen]
   (boolean
    (when-not (contains? seen class-name)
      (when-let [class-def (env-lookup-class env class-name)]
        (or (seq (attachable-init-field-names env (:body class-def)))
            (some #(needs-constructor-init? env (:parent %) (conj seen class-name))
                  (:parents class-def))))))))

(defn- check-class-invariants!
  "Every `invariant` clause must type-check as Boolean. The parser puts a
   clause's expression under `:condition`, as for require/ensure; this read
   `:expr`, so no invariant was ever type-checked."
  [class-env name invariant]
  (doseq [assertion invariant]
    (when-let [condition (:condition assertion)]
      (with-type-error-location
        condition
        (fn []
          (let [inv-type (check-contract-condition class-env condition)]
            (when-not (= inv-type "Boolean")
              (throw (ex-info (str "Invariant must be Boolean in class " name)
                              {:error (type-error
                                       (str "Invariant must be Boolean, got "
                                            (display-type inv-type)))})))))))))

(defn- with-extension-member
  "Run F, checking MEMBER of class CLASS-NAME. A routine an `extend` block
   added (see nex.extend) is checked with a client's view of its target (see
   *extension-body-of*), and its errors name the file the extension is in,
   which need not be its target's."
  [class-name member f]
  (if (:extension member)
    (binding [*extension-body-of* class-name]
      (if (:source-file member)
        (with-source-file (:source-file member) f)
        (f)))
    (f)))

(defn- ancestor-declares-routine?
  "Whether a class among PARENTS or their ancestors declares a routine named
   ROUTINE-NAME, with any number of parameters. A class that cannot be looked
   up is taken to declare it."
  [env parents routine-name]
  (loop [queue (mapv :parent parents)
         seen #{}]
    (if (empty? queue)
      false
      (let [cn (first queue)
            queue (subvec queue 1)]
        (if (contains? seen cn)
          (recur queue seen)
          (let [class-def (when (string? cn) (env-lookup-class env cn))]
            (cond
              (nil? class-def) true
              (some #(and (= :method (:type %)) (= routine-name (:name %)))
                    (feature-members class-def)) true
              :else (recur (into queue (map :parent (:parents class-def)))
                           (conj seen cn)))))))))

(defn- require-gives-facts?
  "Whether routine MEMBER of a class with PARENTS starts its body with its
   own `require` true. A free function's does. A method that redefines an
   ancestor's may be entered when any ancestor's precondition holds, so its
   own may be false there (docs/proposals/static-contracts.md). A closure's
   is left out."
  [env parents member]
  (boolean (or (:function-name member)
               (and (not (:closure? member))
                    (not (ancestor-declares-routine? env parents (:name member)))))))

(defn- check-class-sections!
  "Check each feature/constructor section: override conformance and bodies for
   methods, type annotations for non-constant fields, and every constructor."
  [env class-env name parents body]
  (doseq [section body]
    (cond
      (= (:type section) :feature-section)
      (doseq [member (:members section)]
        (cond
          ;; Each routine is checked on its own (recovering): an error in
          ;; one does not stop the others being checked.
          (= (:type member) :method)
          (with-extension-member
            name member
            #(recovering
              (fn []
                (with-type-error-location
                  member
                  (fn []
                    (check-attribute-redeclaration env name parents member)
                    ;; A function's `callN` (in its generated `<name>_Function`
                    ;; class; :function-name marks it) is not an override anyone
                    ;; wrote. Held to Function's own callN (returning Any, with
                    ;; no precondition), `function pick(): ?String` and any
                    ;; zero-argument function with a `require` were rejected in
                    ;; the type-checked REPL.
                    (when-not (:function-name member)
                      (check-override-conformance class-env name parents member)
                      (check-override-contracts env name parents member))))
                (check-method class-env name
                              (cond-> member
                                (require-gives-facts? env parents member)
                                (assoc ::require-gives-facts? true))))))
          (= (:type member) :field)
          (when-not (:constant? member)
            (recovering
             #(with-type-error-location
                member
                (fn []
                  (check-attribute-redeclaration env name parents member)
                  (validate-type-annotation class-env (:field-type member))))))))

      (= (:type section) :constructors)
      (doseq [ctor (:constructors section)]
        (recovering #(check-constructor class-env name ctor))))))

(defn- constructor-parent-calls
  "[target ctor-name arg-count] for every call `P.k(...)` (or `super.k(...)`,
   resolved to P) anywhere in CTOR-BODY, and transitively in the constructors
   of this class it delegates to with `this.k(...)`. ALL-CTORS and VISITED as
   for constructor-initialized-fields."
  [env class-name ctor-name ctor-body all-ctors visited]
  (if (contains? visited ctor-name)
    #{}
    (let [visited' (conj visited ctor-name)
          own (->> (mapcat constructor-statements ctor-body)
                   (keep (fn [stmt]
                           (when (= :call (:type stmt))
                             (let [target (:target stmt)
                                   t (if (and (map? target) (= :super (:type target)))
                                       (resolve-super-parent-class-name env class-name)
                                       target)]
                               (when (string? t)
                                 [t (:method stmt) (count (:args stmt))])))))
                   set)]
      (reduce (fn [acc [delegated-name arg-count]]
                (if-let [delegated (some #(when (and (= (:name %) delegated-name)
                                                     (= (count (or (:params %) [])) arg-count))
                                            %)
                                         all-ctors)]
                  (into acc (constructor-parent-calls env class-name delegated-name
                                                      (:body delegated) all-ctors visited'))
                  acc))
              own
              (constructor-delegation-calls ctor-body)))))

(defn- class-ancestor-names
  "Every proper ancestor of CLASS-NAME, by name."
  [env class-name]
  (loop [todo [class-name] seen #{}]
    (if-let [cn (first todo)]
      (let [ps (map :parent (:parents (env-lookup-class env cn)))
            new (remove seen ps)]
        (recur (concat (rest todo) new) (into seen new)))
      seen)))

(defn- constructs-parent?
  "Whether CALLS (from constructor-parent-calls) run a constructor of PARENT:
   `P.k(...)` naming one of P's constructors, declared or inherited, or, when
   P declares none of its own, `Q.k(...)` naming a constructor of the ancestor
   Q that P inherits it from."
  [env parent calls]
  (let [ctor-keys (set (map (fn [c] [(:name c) (count (or (:params c) []))])
                            (lookup-class-constructors env parent)))
        own-ctors? (some #(= :constructors (:type %)) (:body (env-lookup-class env parent)))
        ancestors (class-ancestor-names env parent)]
    (boolean
     (some (fn [[t k n]]
             (and (contains? ctor-keys [k n])
                  (or (= (class-name-identity env t) (class-name-identity env parent))
                      (and (not own-ctors?) (contains? ancestors t)))))
           calls))))

;;
;; Object readiness in constructors
;;
;; A constructor runs on an object whose attachable fields are void until it
;; assigns them. Until every one is assigned, on every path, and every parent
;; that must be constructed has been, the object is not ready: the
;; constructor may assign fields, delegate (`this.k(...)`, `P.k(...)`) and
;; compute with locals and parameters, but may not read a field still void,
;; call a routine of the object that can reach a read of one
;; (reach-violation), or pass `this` on. A parent constructor runs the
;; class's overrides, so one that can reach a read of a field of the class
;; must be called after that field is assigned (parent-init-call!).
;; Definition of Nex, Section 4.9, Use before attachment.

(declare body-let-names class-field-names)

(defn- routine-bound-names
  "Names a routine body binds locally, which shadow a like-named feature: its
   parameters, every `let` (and the names an attached test or `convert`
   binds), and the parameters of the closures inside it."
  [params body]
  (-> (set (map :name params))
      (into (body-let-names body))
      (into (for [n (aw/maps body)
                  :when (= :anonymous-function (:type n))
                  p (:params n)]
              (:name p)))))

(defn- class-and-ancestors
  "CLASS-NAME and its ancestors, nearest first, as they are searched for a
   feature."
  [env class-name]
  (loop [todo [class-name] seen #{} out []]
    (if-let [cn (first todo)]
      (if (contains? seen cn)
        (recur (rest todo) seen out)
        (recur (concat (rest todo) (map :parent (:parents (env-lookup-class env cn))))
               (conj seen cn) (conj out cn)))
      out)))

(defn- class-own-routines
  "The methods declared in CLASS-NAME's own feature sections."
  [env class-name]
  (filter #(= :method (:type %)) (feature-members (env-lookup-class env class-name))))

(defn- resolve-routine
  "[declaring-class member] for the routine NAME (with ARITY args, when
   given) that a call on an object of class CLASS-NAME runs: the nearest
   declaration, searching CLASS-NAME first."
  [env class-name name arity]
  (some (fn [cn]
          (some #(when (and (= name (:name %))
                            (or (nil? arity) (= arity (count (or (:params %) [])))))
                   [cn %])
                (class-own-routines env cn)))
        (class-and-ancestors env class-name)))

(defn- resolve-constructor
  "[declaring-class ctor] for the constructor NAME/ARITY of CLASS-NAME,
   declared or inherited."
  [env class-name name arity]
  (some (fn [cn]
          (some #(when (and (= name (:name %)) (= arity (count (or (:params %) []))))
                   [cn %])
                (->> (:body (env-lookup-class env cn))
                     (filter #(= :constructors (:type %)))
                     (mapcat :constructors))))
        (class-and-ancestors env class-name)))

(defn- this-escapes?
  "Whether BODY uses `this` as a value -- passes it, stores it, compares it
   -- rather than only as the target of a call or field assignment."
  [body]
  (let [nodes (aw/maps body)
        this? #(= :this (:type %))]
    (> (count (filter this? nodes))
       (count (filter #(or (and (= :call (:type %)) (map? (:target %)) (this? (:target %)))
                           (and (= :member-assign (:type %)) (this? (:object %))))
                      nodes)))))

(defn- this-target-name
  "The feature a node names on the current object, or nil: a bare
   identifier, a call with no target, or a call or read on `this`. BOUND
   names are locals, not features."
  [bound node]
  (case (:type node)
    :identifier (when-not (contains? bound (:name node)) (:name node))
    :call (let [t (:target node)]
            (cond
              (nil? t) (when-not (contains? bound (:method node)) (:method node))
              (and (map? t) (= :this (:type t))) (:method node)
              :else nil))
    nil))

(defn- field-reads
  "The fields of FIELDS that BODY reads on the current object, by name."
  [fields bound body]
  (into #{}
        (keep (fn [n]
                (or (when-let [f (this-target-name bound n)]
                      (when (contains? fields f) f))
                    ;; `a.hello` parses its receiver to a string target
                    (when (and (= :call (:type n)) (string? (:target n))
                               (not (contains? bound (:target n)))
                               (contains? fields (:target n)))
                      (:target n)))))
        (aw/maps body)))

(defn- reach-violation
  "A routine run on an object of class CLASS-NAME before its fields UNSET
   are assigned: the first routine it can reach that reads one of them, as
   {:path [routine ...] :field f}, or {:path [...] :field f :escape? true}
   when the routines reach code that is passed `this`, and a routine of the
   object reads one. START is [declaring-class routine], PATH the names that
   lead to it (empty for a parent constructor, which cannot read the fields
   of CLASS-NAME itself). The call reaches what the routines call on the
   object, through the routines an object of CLASS-NAME runs for them."
  [env class-name unset [start-class start] path]
  (let [lineage (class-and-ancestors env class-name)
        methods (set (mapcat #(map :name (class-own-routines env %)) lineage))
        reads-unset (fn [member]
                      (first (sort (field-reads unset
                                                (routine-bound-names (:params member) (:body member))
                                                (:body member)))))
        key-of (fn [owner member] [owner (:name member) (count (:params member))])]
    (loop [todo [[start-class start path]]
           seen #{}
           escaped nil]
      (if-let [[owner member path] (first todo)]
        (if (contains? seen (key-of owner member))
          (recur (rest todo) seen escaped)
          (or (when (seq path)
                (when-let [f (reads-unset member)] {:path path :field f}))
              (let [body (:body member)
                    bound (routine-bound-names (:params member) body)
                    ancestors (set (rest (class-and-ancestors env owner)))
                    calls (for [n (aw/maps body)
                                :when (#{:call :identifier} (:type n))
                                :let [t (:target n)
                                      arity (count (:args n))
                                      named (this-target-name bound n)
                                      sibling (when (and (= :call (:type n)) (map? t) (= :this (:type t)))
                                                (resolve-constructor env owner (:method n) arity))]
                                :let [hit (cond
                                            ;; a sibling constructor of the routine's own class
                                            (and sibling (= owner (first sibling)))
                                            [sibling path]
                                            ;; a routine of the object, as its class runs it
                                            (and named (contains? methods named))
                                            (when-let [r (resolve-routine env class-name named
                                                                          (when (= :call (:type n)) arity))]
                                              [r (conj path named)])
                                            ;; `super.m(...)`, `P.m(...)`, `P.k(...)`: that one
                                            (and (= :call (:type n))
                                                 (or (and (map? t) (= :super (:type t)))
                                                     (and (string? t) (not (contains? bound t))
                                                          (contains? ancestors t))))
                                            (let [q (if (map? t)
                                                      (try (resolve-super-parent-class-name env owner)
                                                           (catch Exception _ nil))
                                                      t)]
                                              (when-let [r (and q (or (resolve-constructor env q (:method n) arity)
                                                                      (resolve-routine env q (:method n) arity)))]
                                                [r (if (seq path) (conj path (str q "." (:method n))) path)])))]
                                :when hit]
                            (let [[[cn m] p] hit] [cn m p]))]
                (recur (concat (rest todo) calls)
                       (conj seen (key-of owner member))
                       (or escaped (when (this-escapes? body) path))))))
        (when escaped
          (some (fn [cn]
                  (some (fn [m] (when-let [f (reads-unset m)]
                                  {:path (conj (vec escaped) (:name m)) :field f :escape? true}))
                        (class-own-routines env cn)))
                lineage))))))

(defn- reach-sentence
  "How a call reached the read of a field, from reach-violation: \"`m`
   reads `a`\", \"`m` → `n` reads `a`\", \"`m` passes `this` to other code,
   which may call `n`, which reads `a`\". LEAD names the call, for a path
   that does not start with a routine name."
  [lead {:keys [path field escape?]}]
  (let [q #(str "`" % "`")]
    (if escape?
      (str (str/join " → " (map q (remove nil? (cons lead (butlast path)))))
           " passes `this` to other code, which may call " (q (last path))
           ", which reads " (q field))
      (str (str/join " → " (map q (remove nil? (cons lead path)))) " reads " (q field)))))

(defn- name-list
  "`a`, `a` and `b`, `a`, `b` and `c`."
  [names]
  (let [q (map #(str "`" % "`") names)]
    (if (< (count q) 2)
      (first q)
      (str (str/join ", " (butlast q)) " and " (last q)))))

(defn- unready-reason
  "Why the object is not ready in STATE, as the end of a sentence
   (\"before `a` is assigned\")."
  [{:keys [required needed-parents]} {:keys [assigned parents]}]
  (let [fields (sort (set/difference required assigned))
        ps (sort (set/difference needed-parents parents))]
    (str "before "
         (str/join " and "
                   (concat (when (seq fields)
                             [(str (name-list fields) (if (= 1 (count fields)) " is" " are") " assigned")])
                           (when (seq ps)
                             [(str "a constructor of " (name-list ps) " runs")]))))))

(defn- ready?
  [{:keys [required needed-parents]} {:keys [assigned parents]}]
  (and (set/subset? required assigned) (set/subset? needed-parents parents)))

(defn- meet-states
  "The state after joining paths: only what holds on all of them."
  [states]
  {:assigned (apply set/intersection (map :assigned states))
   :parents (apply set/intersection (map :parents states))})

(declare ctor-walk constructor-end-state)

(defn- ctor-error!
  [{:keys [report? ctor]} node msg]
  (when report?
    (throw (ex-info msg {:error (type-error msg
                                            (or (:dbg/line node) (:dbg/line ctor))
                                            (if (:dbg/line node) (:dbg/col node) (:dbg/col ctor)))}))))

(defn- check-field-read!
  [{:keys [required inherited-required ctor-name] :as ctx} state node f]
  (cond
    (and (contains? required f) (not (contains? (:assigned state) f)))
    (ctor-error! ctx node (str "Constructor '" ctor-name "' reads `" f "` before it is assigned. "
                               "Until then `" f "` is void."))
    ;; an inherited field is set by the parent constructors
    (and (contains? inherited-required f)
         (not (set/subset? (:needed-parents ctx) (:parents state))))
    (ctor-error! ctx node (str "Constructor '" ctor-name "' reads `" f "` "
                               (unready-reason (assoc ctx :required #{}) state)
                               ". Until then `" f "` may be void."))))

(defn- unset-fields
  "The fields of the object still void in STATE: its own unassigned ones,
   and the inherited ones until its parents are constructed."
  [{:keys [required inherited-required needed-parents]} {:keys [assigned parents]}]
  (set/union (set/difference required assigned)
             (if (set/subset? needed-parents parents) #{} inherited-required)))

(defn- check-routine-call!
  "A call of the routine START ([declaring-class member], or nil for one
   with no Nex body), named LABEL, on the object in STATE: it may not reach
   a read of a field that is still void."
  [{:keys [env class-name ctor-name required] :as ctx} state node label start]
  (when (and start (not (ready? ctx state)))
    (when-let [v (reach-violation env class-name (unset-fields ctx state) start [label])]
      (let [f (:field v)]
        (ctor-error! ctx node (str "Constructor '" ctor-name "' calls `" label "` "
                                   (if (contains? required f)
                                     (str "before `" f "` is assigned")
                                     (unready-reason (assoc ctx :required #{}) state))
                                   ": " (reach-sentence nil v)
                                   (if (contains? required f)
                                     ". Assign it first, or move the call after."
                                     ". Call the parent's constructor first.")))))))

(defn- parent-init-call!
  "A call STMT that constructs (or, for a parent without constructors,
   initializes) PARENT: checks what it can reach, and records it."
  [{:keys [env class-name required ctor-name needed-parents] :as ctx} state node parent ctor?]
  (let [arity (count (:args node))
        unset (set/difference required (:assigned state))
        start (if ctor?
                (resolve-constructor env parent (:method node) arity)
                (resolve-routine env parent (:method node) arity))
        label (str parent "." (:method node))]
    (when (and (seq unset) start)
      (when-let [v (reach-violation env class-name unset start (if ctor? [] [label]))]
        (ctor-error! ctx node
                     (str "Constructor '" ctor-name "' in class '" class-name "' must assign `"
                          (:field v) "` before it calls `" label "`: "
                          (reach-sentence (when ctor? label) v)
                          " (`" (last (:path v)) "` as '" class-name "' defines it)."))))
    (update state :parents into
            (filter #(or (= % parent)
                         (constructs-parent? env % [[parent (:method node) arity]]))
                    needed-parents))))

(defn- ctor-walk-call
  [{:keys [env class-name bound fields methods own-ctors needed-parents] :as ctx} node state]
  (let [{:keys [target method args]} node
        arity (count args)
        state (ctor-walk ctx args state)
        ancestors (set (rest (class-and-ancestors env class-name)))]
    (cond
      (nil? target)
      (do (when-not (contains? bound method)
            (cond (contains? fields method) (check-field-read! ctx state node method)
                  (contains? methods method) (check-routine-call! ctx state node method
                                                                (resolve-routine env class-name method arity))))
          state)

      (and (map? target) (= :this (:type target)))
      (if-let [k (some #(when (and (= method (:name %)) (= arity (count (or (:params %) [])))) %)
                       own-ctors)]
        ;; delegation: the object gets what that constructor gives it
        (let [out (constructor-end-state ctx k)]
          {:assigned (set/union (:assigned state) (:assigned out))
           :parents (set/union (:parents state) (:parents out))})
        (do (if (and (contains? fields method) (zero? arity) (not (:has-parens node)))
              (check-field-read! ctx state node method)
              (check-routine-call! ctx state node method
                                   (resolve-routine env class-name method
                                                    (when (:has-parens node) arity))))
            state))

      (and (map? target) (= :super (:type target)))
      (let [p (try (resolve-super-parent-class-name env class-name) (catch Exception _ nil))]
        (cond
          (and p (resolve-constructor env p method arity)) (parent-init-call! ctx state node p true)
          :else (do (check-routine-call! ctx state node (str "super." method)
                                         (when p (resolve-routine env p method arity)))
                    state)))

      (string? target)
      (cond
        (contains? bound target) state
        (contains? fields target) (do (check-field-read! ctx state node target) state)
        (contains? ancestors target)
        (cond
          (resolve-constructor env target method arity) (parent-init-call! ctx state node target true)
          ;; a parent without constructors is set up by a routine of its own
          (and (contains? needed-parents target)
               (empty? (lookup-class-constructors env target)))
          (parent-init-call! ctx state node target false)
          :else (do (check-routine-call! ctx state node (str target "." method)
                                         (resolve-routine env target method arity))
                    state))
        :else state)

      :else (ctor-walk ctx target state))))

(defn- ctor-walk-branches
  "The state after a construct that runs one of BODIES, entered in STATE;
   FALLS-THROUGH? when it may run none of them."
  [ctx state bodies falls-through?]
  (let [outs (for [b bodies
                   :let [out (ctor-walk ctx b state)]
                   :when (body-may-complete-normally? (if (map? b) [b] b))]
               out)
        outs (if falls-through? (conj (vec outs) state) outs)]
    (if (seq outs) (meet-states outs) state)))

(defn- ctor-walk
  "Walk NODE, part of a constructor body, entered with STATE: what the
   object has on every path that reaches it, {:assigned fields :parents
   constructed}. Returns the state after it, and reports (when (:report?
   CTX)) each use of the object before it is ready."
  [{:keys [bound fields] :as ctx} node state]
  (cond
    (sequential? node) (reduce (fn [s n] (ctor-walk ctx n s)) state node)
    (not (map? node)) state
    :else
    (case (:type node)
      :assign (let [s (ctor-walk ctx (:value node) state)
                    t (:target node)]
                (if (and (contains? fields t) (not (contains? bound t)))
                  (update s :assigned conj t)
                  s))
      :member-assign (if (= :this (:type (:object node)))
                       (update (ctor-walk ctx (:value node) state) :assigned conj (:field node))
                       (ctor-walk ctx (:value node) (ctor-walk ctx (:object node) state)))
      :this (let [unset (unset-fields ctx state)
                  own (sort (set/intersection unset (:required ctx)))]
              (when (seq unset)
                (ctor-error! ctx node (str "Constructor '" (:ctor-name ctx) "' passes `this` on "
                                           (if (seq own)
                                             (str "before " (name-list own)
                                                  (if (= 1 (count own)) " is" " are") " assigned")
                                             (unready-reason (assoc ctx :required #{}) state))
                                           ". Code it reaches could read a void field.")))
              state)
      :identifier (let [n (:name node)]
                    (when-not (contains? bound n)
                      (cond (contains? fields n) (check-field-read! ctx state node n)
                            (contains? (:methods ctx) n)
                            (check-routine-call! ctx state node n
                                                 (resolve-routine (:env ctx) (:class-name ctx) n nil))))
                    state)
      :call (ctor-walk-call ctx node state)
      ;; a closure runs later, but may run before the object is ready
      :anonymous-function (do (ctor-walk ctx (:body node) state) state)
      :if (let [state (reduce #(ctor-walk ctx %2 %1)
                              (ctor-walk ctx (:condition node) state)
                              (map :condition (:elseif node)))]
            (ctor-walk-branches ctx state
                                (concat [(:then node)] (map :then (:elseif node))
                                        (when (:else node) [(:else node)]))
                                (nil? (:else node))))
      :loop (let [s (ctor-walk ctx (:init node) state)]
              (ctor-walk ctx [(:until node) (:invariant node) (:variant node) (:body node)] s)
              s)
      :scoped-block (let [b (ctor-walk ctx (:body node) state)]
                      (if-let [r (:rescue node)]
                        (let [r-out (ctor-walk ctx r state)]
                          (if (body-may-complete-normally? r) (meet-states [b r-out]) b))
                        b))
      :with (ctor-walk ctx (:body node) (ctor-walk ctx (dissoc node :body :type) state))
      :case (ctor-walk-branches ctx (ctor-walk ctx (:expr node) state)
                                (concat (keep :body (:clauses node))
                                        (when-let [e (:else node)] [e]))
                                (nil? (:else node)))
      :match (ctor-walk-branches ctx (ctor-walk ctx (:expr node) state)
                                 (concat (map :body (:clauses node))
                                         (when-let [e (:else node)] [e]))
                                 false)
      ;; anything else: checked inside, but it may assign nothing for sure
      (do (reduce-kv (fn [s k v]
                       (if (or (= k :class-def) (not (coll? v))) s (ctor-walk ctx v s)))
                     state node)
          state))))

(defn- constructor-end-state
  "What the constructor K gives the object on every path through it,
   followed through the constructors it delegates to. Reports nothing: K's
   own check does."
  [ctx k]
  (let [key [(:name k) (count (or (:params k) []))]]
    (if (contains? (:visiting ctx) key)
      {:assigned #{} :parents #{}}
      (ctor-walk (assoc ctx
                        :report? false
                        :visiting (conj (:visiting ctx #{}) key)
                        :bound (routine-bound-names (:params k) (:body k)))
                 (:body k)
                 {:assigned #{} :parents #{}}))))

(defn- check-attachable-field-initialization!
  "Void-safety: every attachable class-object field must be assigned by every
   constructor, and a constructor of a class that inherits attachable fields
   must call a parent constructor that initializes them."
  [env name body parents]
  (let [constructors (->> body
                          (filter #(= :constructors (:type %)))
                          (mapcat :constructors))
        required-fields (attachable-init-field-names env body)
        ;; Parents that hold attachable fields of their own. A subclass cannot
        ;; assign an inherited field directly ("Cannot assign to field a outside
        ;; of class B"), so the only way it can initialize one is by calling that
        ;; parent's constructor — and the parent's own check guarantees every one
        ;; of its constructors initializes its fields, which makes checking the
        ;; direct parents enough to cover the whole chain.
        parents-needing-init (->> parents
                                  (map :parent)
                                  (filter #(needs-constructor-init? env %))
                                  set)
        ;; Parents with constructors, declared or inherited: every
        ;; constructor of this class must run one of each (Definition §4.9,
        ;; Parent construction). A Java parent is checked separately
        ;; (check-java-super-constructor-call).
        constructed-parents (->> parents
                                 (map :parent)
                                 (remove #(java-type-parent env %))
                                 (filter #(seq (lookup-class-constructors env %)))
                                 distinct
                                 vec)]
    (when (and (seq required-fields) (empty? constructors))
      (throw (ex-info (str "Class " name " has attachable fields that require constructor initialization")
                      {:error (type-error
                               (str "Attachable fields must be initialized by constructors in class "
                                    name ": " (str/join ", " (sort required-fields))))})))
    ;; With no constructors of its own, a class is created through an
    ;; inherited one, which runs only the parent that declares it.
    (when (and (empty? constructors) (< 1 (count constructed-parents)))
      (throw (ex-info (str "Class " name " must declare a constructor")
                      {:error (type-error
                               (str "Class '" name "' inherits constructors from "
                                    (str/join " and " (map #(str "'" % "'") constructed-parents))
                                    ", but an inherited constructor runs only its own class's. "
                                    "Declare a constructor in '" name "' that calls one constructor of each."))})))
    (doseq [{ctor-name :name ctor-body :body :as ctor} constructors]
      (let [lineage (class-and-ancestors env name)
            ctx {:env env
                 :class-name name
                 :required required-fields
                 :inherited-required (set (mapcat #(attachable-init-field-names
                                                    env (:body (env-lookup-class env %)))
                                                  (rest lineage)))
                 :needed-parents (set (concat constructed-parents
                                              (remove #(seq (lookup-class-constructors env %))
                                                      parents-needing-init)))
                 :fields (set (mapcat #(class-field-names (env-lookup-class env %)) lineage))
                 :methods (set (mapcat #(map :name (class-own-routines env %)) lineage))
                 :own-ctors constructors
                 :report? true
                 :ctor ctor
                 :ctor-name ctor-name
                 :visiting #{[ctor-name (count (or (:params ctor) []))]}
                 :bound (routine-bound-names (:params ctor) ctor-body)}
            ;; on every path through it, which also reports each use of the
            ;; object before it is ready
            assigned (:assigned (ctor-walk ctx ctor-body {:assigned #{} :parents #{}}))
            somewhere (constructor-initialized-fields ctor-name ctor-body constructors #{})
            missing (sort (seq (set/difference required-fields assigned)))
            parent-calls (constructor-parent-calls env name ctor-name ctor-body constructors #{})
            ;; A parent with attachable fields but no constructors can only be
            ;; set up through a method it provides (the derived forms of
            ;; Appendix C do this), so any call on it counts.
            called-parents (set (map first parent-calls))
            uninitialized-parents (sort (seq (remove #(or (contains? called-parents %)
                                                          (seq (lookup-class-constructors env %)))
                                                     parents-needing-init)))
            unconstructed-parents (remove #(constructs-parent? env % parent-calls)
                                          constructed-parents)]
        (when (seq missing)
          (throw (ex-info (str "Constructor " ctor-name " does not initialize all attachable fields")
                          {:error (type-error
                                   (if (every? somewhere missing)
                                     (str "Constructor '" ctor-name "' in class '" name
                                          "' must assign " (name-list missing)
                                          " on every path through it; some paths leave "
                                          (if (= 1 (count missing)) "it" "them") " void.")
                                     (str "Constructor '" ctor-name "' in class '" name
                                          "' must initialize attachable fields: "
                                          (str/join ", " missing)
                                          ". Only scalars (zero) and Array, Map and Set (empty) "
                                          "start with a value; assign the others, or make them "
                                          "optional (?T)."))
                                   (:dbg/line ctor) (:dbg/col ctor))})))
        (when (seq uninitialized-parents)
          (throw (ex-info (str "Constructor " ctor-name " does not initialize its inherited attachable fields")
                          {:error (type-error
                                   (str "Constructor " ctor-name " in class " name
                                        " must call a constructor of "
                                        (str/join ", " uninitialized-parents)
                                        " to initialize inherited attachable field(s): "
                                        (str/join ", "
                                                  (sort (mapcat #(attachable-init-field-names
                                                                  env (:body (env-lookup-class env %)))
                                                                uninitialized-parents)))))})))
        (when (seq unconstructed-parents)
          (let [call-for (fn [p]
                           (let [c (first (lookup-class-constructors env p))]
                             (str p "." (:name c) "(" (str/join ", " (map :name (:params c))) ")")))
                field-note (fn [p]
                             (when-let [fs (seq (sort (attachable-init-field-names
                                                       env (:body (env-lookup-class env p)))))]
                               (str "'" p "' initializes " (str/join ", " fs))))
                notes (keep field-note unconstructed-parents)
                quoted (map #(str "'" % "'") unconstructed-parents)]
            (throw (ex-info (str "Constructor " ctor-name " does not construct its parents")
                            {:error (type-error
                                     (str "Constructor '" ctor-name "' in class '" name
                                          "' must call a constructor of "
                                          (if (= 1 (count quoted))
                                            (str "its parent " (first quoted))
                                            (str "each of its parents " (str/join " and " quoted)))
                                          (when (seq notes) (str " (" (str/join "; " notes) ")"))
                                          ". Add " (if (= 1 (count quoted)) "a call such as " "calls such as ")
                                          (str/join " and " (map #(str "'" (call-for %) "'")
                                                                 unconstructed-parents))
                                          ".")
                                     (:dbg/line ctor) (:dbg/col ctor))}))))))))

(defn check-class
  "Check a class definition"
  [env {:keys [name body invariant parents generic-params] :as class-def}]
  (let [class-def (or (env-raw-class env name) class-def)
        body (:body class-def)
        invariant (:invariant class-def)
        parents (:parents class-def)
        class-env (make-type-env env)]
    ;; Each check below that can fail is `recovering`: one failing does not
    ;; hide errors in the others, or in the class's routines.
    (recovering
     (fn []
       (check-distinct-fields! name (:body class-def))
       (check-distinct-methods! name (:body class-def))
       (check-equals-hash-consistency env name class-def)))
    (env-add-var class-env "__current_class__" name)
    (register-generic-param-classes! class-env generic-params)
    (bind-visible-class-fields! class-env env name)
  ;; A sealed class must be deferred. If it could be instantiated, a value of
  ;; the bare parent type would slip past an exhaustive `match` over its
  ;; subclasses (the very guarantee `sealed` exists to provide), failing at
  ;; runtime with no compile-time warning.
    (when (and (:sealed? class-def) (not (:deferred? class-def)))
      (recovering
       #(throw (ex-info (str "Sealed class " name " must be deferred")
                        {:error (type-error
                                 (str "Sealed class '" name "' must be declared 'sealed deferred'. "
                                      "A sealed class cannot be instantiated; otherwise an exhaustive "
                                      "match over its subclasses would not cover a bare " name " value."))}))))
  ;; Check inheritance
    (when parents
      (recovering
       (fn []
         (check-inheritance env name parents)
         (check-java-super-constructor-call env name
                                            (->> body
                                                 (filter #(= :constructors (:type %)))
                                                 (mapcat :constructors))))))
    (recovering #(check-deferred-methods-implemented! env name class-def))
    (recovering #(check-class-invariants! class-env name invariant))
    (check-class-sections! env class-env name parents body)
    (recovering #(check-attachable-field-initialization! env name body parents))))

;;
;; Program Type Checking
;;

;; A builtin method's static signature (params + return type) lives as
;; `:signatures` metadata on its implementation in nex.types.builtins'
;; `builtin-type-methods` — the same place the runtime behaviour and (for
;; Array/Map/Set/Task/Channel) the JVM bytecode-emission gate live, so the
;; three no longer drift the way push/at/size/first/last once did. A method
;; can have more than one signature (Array.sort, Task.await, Channel.send
;; are each overloaded on arity), hence a vector.
(defn- register-builtin-type-signatures!
  [env type-name]
  (doseq [[method-name fn-val] (get bi/builtin-type-methods (keyword type-name))
          sig (:signatures (meta fn-val))]
    (env-add-method env type-name method-name sig)))

(defn- register-any-protocol!
  [env]
  (env-add-class env "Any" {:name "Any"
                            :deferred? false
                            :generic-params nil
                            :parents nil
                            :body []})
  (register-builtin-type-signatures! env "Any"))

(defn- register-comparable-protocol!
  [env]
  (env-add-class env "Comparable" {:name "Comparable"
                                   :deferred? true
                                   :generic-params nil
                                   :parents nil
                                   :body []})
  (env-add-method env "Comparable" "compare"
                  {:params [{:name "a" :type "Any"}]
                   :return-type "Integer"}))

;; The iteration protocol: `Iterable[T]` is anything with `cursor(): Cursor[T]`,
;; and a `Cursor[T]` walks one (`start`, `item`, `next`, `at_end`). A cursor is
;; itself iterable: its `cursor` is the cursor. `across` accepts any Iterable.
;; Array, Set, String and Map are registered as heirs of Iterable below.
(declare collect-class-signatures!)

(defn- register-iteration-protocol!
  [env]
  ;; From the same definitions the interpreter and lowering use, bodies
  ;; included: an heir that leaves a deferred method out, or overrides `item`
  ;; with a type that doesn't conform, is then caught as for any other
  ;; deferred parent.
  (doseq [class-def [(bootstrap/build-iterable-base-class)
                     (bootstrap/build-cursor-base-class)]]
    (collect-class-signatures! env class-def)))

;; Built-in scalar classes implement Comparable
(defn- register-scalar-classes!
  [env]
  (doseq [scalar ["String" "Integer" "Byte" "Integer16" "Integer32" "Real" "Boolean" "Char"]]
    (env-add-class env scalar {:name scalar
                               :deferred? false
                               :generic-params nil
                               :parents (cond-> [{:parent "Any"} {:parent "Comparable"}]
                                          ;; A String is a sequence of Chars.
                                          (= scalar "String")
                                          (conj {:parent "Iterable" :generic-args ["Char"]}))
                               :body []})
    (env-add-method env scalar "compare"
                    {:params [{:name "a" :type "Any"}]
                     :return-type "Integer"})
    (env-add-method env scalar "hash"
                    {:params []
                     :return-type "Integer"})))

(defn- register-integer-methods!
  [env]
  (register-builtin-type-signatures! env "Integer"))

(defn- register-byte-methods!
  [env]
  (register-builtin-type-signatures! env "Byte")
  (register-builtin-type-signatures! env "Integer16")
  (register-builtin-type-signatures! env "Integer32"))

(defn- register-real-methods!
  [env]
  (register-builtin-type-signatures! env "Real"))

(defn- register-char-methods!
  [env]
  (register-builtin-type-signatures! env "Char"))

(defn- register-string-methods!
  [env]
  (register-builtin-type-signatures! env "String"))

(defn- register-console-methods!
  [env]
  (env-add-class env "Console" {:name "Console"
                                :generic-params nil})
  (register-builtin-type-signatures! env "Console"))

(defn- register-task-methods!
  [env]
  (env-add-class env "Task" {:name "Task"
                             :generic-params [{:name "T"}]})
  (register-builtin-type-signatures! env "Task"))

(defn- register-program-methods!
  [env]
  (env-add-class env "Program" {:name "Program"
                                :generic-params nil})
  (register-builtin-type-signatures! env "Program"))

(defn- register-process-methods!
  [env]
  (env-add-class env "Process" {:name "Process"
                                :generic-params nil})
  (register-builtin-type-signatures! env "Process"))

(defn- register-array-methods!
  [env]
  (env-add-class env "Array" {:name "Array"
                              :generic-params [{:name "T"}]
                              :parents [{:parent "Iterable" :generic-args ["T"]}]})
  (env-add-method env "Array" "filled"
                  {:params [{:name "size" :type "Integer"}
                            {:name "value" :type "T"}]
                   :return-type {:base-type "Array" :type-params ["T"]}})
  (register-builtin-type-signatures! env "Array"))

(defn- register-map-methods!
  [env]
  (env-add-class env "Map" {:name "Map"
                            :generic-params [{:name "K"} {:name "V"}]
                            :parents [{:parent "Iterable"
                                       :generic-args [{:base-type "Map_Entry" :type-params ["K" "V"]}]}]})
  (env-add-method env "Map" "from_entries"
                  {:params [{:name "entries"
                             :type {:base-type "Array"
                                    :type-params [{:base-type "Map_Entry" :type-params ["K" "V"]}]}}]
                   :return-type {:base-type "Map" :type-params ["K" "V"]}})
  (register-builtin-type-signatures! env "Map"))

(defn- register-set-methods!
  [env]
  (env-add-class env "Set" {:name "Set"
                            :generic-params [{:name "T"}]
                            :parents [{:parent "Iterable" :generic-args ["T"]}]})
  (env-add-method env "Set" "from_array"
                  {:params [{:name "values"
                             :type {:base-type "Array" :type-params ["T"]}}]
                   :return-type {:base-type "Set" :type-params ["T"]}})
  (register-builtin-type-signatures! env "Set"))

(defn- register-map-entry-methods!
  [env]
  (env-add-class env "Map_Entry" {:name "Map_Entry"
                                  :generic-params [{:name "K"} {:name "V"}]})
  (env-add-method env "Map_Entry" "make"
                  {:params [{:name "key" :type "K"}
                            {:name "value" :type "V"}]
                   :return-type {:base-type "Map_Entry" :type-params ["K" "V"]}})
  (register-builtin-type-signatures! env "Map_Entry"))

(defn- register-min-heap-methods!
  [env]
  (env-add-class env "Min_Heap" {:name "Min_Heap"
                                 :generic-params [{:name "T"}]})
  (env-add-method env "Min_Heap" "empty"
                  {:params []
                   :return-type {:base-type "Min_Heap" :type-params ["T"]}})
  (env-add-method env "Min_Heap" "from_comparator"
                  {:params [{:name "compare" :type "Function"}]
                   :return-type {:base-type "Min_Heap" :type-params ["T"]}})
  (register-builtin-type-signatures! env "Min_Heap"))

;; Atomic_Integer and Atomic_Integer64 are both 64-bit atomics on the JVM
;; (see nex.types.builtins) and share this exact method set — differing
;; only in the class name.
(defn- register-atomic-integer-like-methods!
  [env class-name]
  (env-add-class env class-name {:name class-name})
  (env-add-method env class-name "make"
                  {:params [{:name "initial" :type "Integer"}]
                   :return-type class-name})
  (register-builtin-type-signatures! env class-name))

(defn- register-atomic-boolean-methods!
  [env]
  (env-add-class env "Atomic_Boolean" {:name "Atomic_Boolean"})
  (env-add-method env "Atomic_Boolean" "make"
                  {:params [{:name "initial" :type "Boolean"}]
                   :return-type "Atomic_Boolean"})
  (register-builtin-type-signatures! env "Atomic_Boolean"))

(defn- register-atomic-reference-methods!
  [env]
  (env-add-class env "Atomic_Reference" {:name "Atomic_Reference"
                                         :generic-params [{:name "T"}]})
  (env-add-method env "Atomic_Reference" "make"
                  {:params [{:name "initial" :type {:base-type "T" :detachable true}}]
                   :return-type {:base-type "Atomic_Reference" :type-params ["T"]}})
  (register-builtin-type-signatures! env "Atomic_Reference"))

(defn- register-channel-methods!
  [env]
  (env-add-class env "Channel" {:name "Channel"
                                :generic-params [{:name "T"}]})
  (register-builtin-type-signatures! env "Channel"))

;; Built-in Function methods: call0..call32
(defn- register-function-call-methods!
  [env]
  (doseq [n (range 0 33)]
    (env-add-method env "Function"
                    (str "call" n)
                    {:params (mapv (fn [i] {:name (str "arg" i) :type "Any"})
                                   (range 1 (inc n)))
                     :return-type "Any"})))

(defn- register-builtin-methods*
  "Register method signatures for built-in types, one by one. See
   register-builtin-methods, which reuses this function's result."
  [env]
  (register-any-protocol! env)
  (register-comparable-protocol! env)
  (register-iteration-protocol! env)
  (register-scalar-classes! env)
  (register-integer-methods! env)
  (register-byte-methods! env)
  (register-real-methods! env)
  (register-char-methods! env)
  (register-string-methods! env)
  (register-console-methods! env)
  (register-task-methods! env)
  (register-process-methods! env)
  (register-program-methods! env)
  (register-array-methods! env)
  (register-map-methods! env)
  (register-set-methods! env)
  (register-min-heap-methods! env)
  (register-map-entry-methods! env)
  (register-atomic-integer-like-methods! env "Atomic_Integer")
  (register-atomic-integer-like-methods! env "Atomic_Integer64")
  (register-atomic-boolean-methods! env)
  (register-atomic-reference-methods! env)
  (register-channel-methods! env)
  (register-function-call-methods! env))

(def ^:private builtin-registrations
  "The classes and method signatures register-builtin-methods* adds to an
   empty env. They're the same every time, and it only adds, never reads."
  (delay (let [env (make-type-env)]
           (register-builtin-methods* env)
           {:classes @(:classes env) :methods @(:methods env)})))

(defn register-builtin-methods
  "Register method signatures for built-in types. A fresh type env is made
   for every expression the lowering pass infers a type for, so these are
   computed once and merged in rather than registered one by one each time.
   The result is the same: like env-add-class and env-add-method, a builtin
   replaces a class, or a method signature of the same arity, that ENV
   already has under its name."
  [env]
  (let [{:keys [classes methods]} @builtin-registrations]
    (swap! (:classes env) merge classes)
    ;; class -> method -> arity -> signature
    (swap! (:methods env) #(merge-with (partial merge-with merge) % methods))))

;;
;; Undefined-type validation
;;
;; Every type annotation must name a type that some class, interned class,
;; imported host class, type alias, generic parameter, or builtin defines.
;; Without this, a typo'd type (`x: Trakcing_Id`) is silently treated as an
;; unchecked reference, which disables type checking for every use of that
;; value — a soundness hole, not just a missing diagnostic. The pass runs after
;; class/alias/import collection (so forward references resolve) and accumulates
;; up to a bound of errors instead of stopping at the first, so a single run
;; surfaces many typos.

(def default-max-undefined-type-errors
  "Upper bound on undefined-type errors collected in one check before the pass
   stops scanning. Keeps a file full of typos from producing unbounded output."
  100)

(defn- type-base-name-refs
  "Every class-name reference in a (possibly nested, detachable, or function)
   type expression, e.g. Array[?Map[K, Widget]] -> (\"Array\" \"Map\" \"K\" \"Widget\")."
  [type-expr]
  (let [t (normalize-type type-expr)]
    (cond
      (string? t) [t]
      (map? t) (concat (when-let [b (:base-type t)] [b])
                       (mapcat type-base-name-refs (:type-params t))
                       (mapcat type-base-name-refs (map :type (:param-types t)))
                       (when (:return-type t) (type-base-name-refs (:return-type t))))
      :else [])))

(defn- known-type-name?
  "Whether a bare type name resolves to something in scope: a builtin, a
   collected class (user/interned/imported-Java placeholder), a declared type
   alias, or a generic type parameter of some visible class/function."
  [env nm]
  (or (builtin-type? nm)
      (some? (env-lookup-class env nm))
      (some? (env-lookup-type-alias env nm))
      (declared-generic-param? env nm)))

(defn- typed-let-nodes
  "Every `let` node carrying a declared type anywhere within a body form,
   including lets nested in if/from/across blocks and anonymous functions."
  [form]
  (->> (aw/maps form)
       (filter #(some? (:var-type %)))))

(defn- anonymous-function-nodes
  "Every `fn(...) ... end` node anywhere within a body form, including ones
   nested inside if/from/across blocks, let initializers, and other anonymous
   functions. A param or return-type annotation here (`fn(item: Item): ...`)
   is not a `let`, so it is invisible to `typed-let-nodes` — without this, an
   undefined type named only in a lambda's signature isn't reported as such;
   it silently resolves to Any during expression checking, and the first
   member access it enables (or the first past one Any already tolerates)
   surfaces instead as a confusing downstream \"Undefined field ... on Any\"."
  [form]
  (->> (aw/maps form)
       (filter #(= :anonymous-function (:type %)))))

(defn collect-undefined-type-errors
  "Collect type annotations that name an undefined type, across every
   declaration position (generic constraints, parent type arguments, fields,
   method and constructor parameters, return types, local `let`s, and top-level
   `let`s). A bare undefined parent class is left to the dedicated inheritance
   check. Returns a vector of TypeError, deduplicated by message and capped at
   `max-n`. `env` must already have every class, type alias and import collected."
  [env classes functions statements max-n]
  (let [;; Each free function is also hoisted into `classes` as a generated
        ;; `<name>_Function` class. Walk the functions directly (for source-level
        ;; labels like "function 'f'") and skip their generated twins so a
        ;; function's annotations are not reported twice.
        fn-class-names (into #{} (keep #(get-in % [:class-def :name])) functions)
        errs (volatile! [])
        seen (volatile! #{})
        full? #(>= (count @errs) max-n)
        ;; The declaration currently being walked, by the two doseqs below —
        ;; unlike check-program's own class/function loops, this one function
        ;; walks every declaration in ONE pass and batches every error it
        ;; finds into a single :errors list (see check-program's "Undefined
        ;; type(s) referenced" throw), so there is no single class/function
        ;; boundary check-program's with-source-file could wrap; add! reads
        ;; this instead, at the point each error is actually recorded, to
        ;; stamp it with whichever declaration it came from — a class or
        ;; function from an interned file otherwise reports a line number
        ;; with no file to go with it (docs/proposals/namespaces.md). For a
        ;; top-level `let`/anonymous function, the :source-file of the
        ;; statement it sits in: nil in the entry file's own, an interned
        ;; file's for one resolve-interned* brought in.
        current-source-file (volatile! nil)
        add! (fn [nm label line]
               (let [msg (str "Undefined type: " nm (when label (str " — " label)))]
                 (when-not (or (full?) (contains? @seen msg))
                   (vswap! seen conj msg)
                   (vswap! errs conj (error-with-source-file (type-error msg line) @current-source-file)))))
        ;; The names a class/function/lambda itself declares as generic
        ;; parameters (`[G, T]`) -- NOT every generic-param name visible
        ;; anywhere in the program. `known-type-name?`/`declared-generic-param?`
        ;; can't be reused for the generic-shaped case here: they treat a name
        ;; as a "declared" generic param as soon as it matches *some* visible
        ;; class's own `[...]` list, which would let an unrelated class's `[G]`
        ;; silently authorize a bare, undeclared `G` in a completely different
        ;; function. No synthetic generic-param placeholder classes have been
        ;; registered in `env` yet at this point in the pipeline (that happens
        ;; later, during body checking), so `env-lookup-class` can't be relied
        ;; on to distinguish "genuinely declared here" from "coincidentally
        ;; named the same as someone else's type variable" either.
        generic-param-names (fn [gparams]
                              (into #{} (keep (comp type-name-string :name)) gparams))
        known-here? (fn [nm local-generics]
                      (or (builtin-type? nm)
                          (some? (env-lookup-class env nm))
                          (some? (env-lookup-type-alias env nm))
                          (contains? local-generics nm)))
        check! (fn [label line type-expr local-generics]
                 (when (and type-expr (not (full?)))
                   (doseq [nm (distinct (type-base-name-refs type-expr))
                           :while (not (full?))]
                     (when-not (known-here? nm local-generics)
                       (add! nm label line)))))
        check-constraints! (fn [gparams owner line local-generics]
                             (doseq [{:keys [name constraint]} gparams
                                     :when constraint]
                               (check! (str "constraint on type parameter '"
                                            (type-name-string name) "' of " owner)
                                       line constraint local-generics)))
        check-params! (fn [params owner line local-generics]
                        (doseq [{pname :name ptype :type} params]
                          (check! (str "parameter '" pname "' of " owner) line ptype local-generics)))
        check-body-lets! (fn [body owner local-generics]
                           (doseq [{:keys [name var-type] line :dbg/line} (typed-let-nodes body)]
                             (check! (str "local variable '" name "' in " owner) line var-type local-generics))
                           (doseq [{:keys [params return-type generic-params] line :dbg/line}
                                   (anonymous-function-nodes body)]
                             (let [lambda-generics (into local-generics (generic-param-names generic-params))]
                               (check-params! params (str "anonymous function in " owner) line lambda-generics)
                               (check! (str "return type of anonymous function in " owner)
                                       line return-type lambda-generics))))]
    ;; Free functions.
    (doseq [{:keys [name params return-type generic-params body source-file] line :dbg/line} functions
            :while (not (full?))]
      (vreset! current-source-file source-file)
      (let [owner (str "function '" name "'")
            local-generics (generic-param-names generic-params)]
        (check-constraints! generic-params owner line local-generics)
        (check-params! params owner line local-generics)
        (check! (str "return type of " owner) line return-type local-generics)
        (check-body-lets! body owner local-generics)))
    ;; Classes (user + interned); generated function classes handled above.
    (doseq [{:keys [name generic-params parents body source-file] cline :dbg/line} classes
            :when (not (contains? fn-class-names name))
            :while (not (full?))]
      (vreset! current-source-file source-file)
      (let [cowner (str "class '" name "'")
            local-generics (generic-param-names generic-params)]
        (check-constraints! generic-params cowner cline local-generics)
        (doseq [{:keys [parent generic-args]} parents]
          ;; The bare parent name has a dedicated inheritance check with a
          ;; clearer "Undefined parent class" message; leave it to that pass and
          ;; only validate the parent's type arguments (otherwise unchecked).
          ;; Skip the arguments when the parent itself is undefined so the
          ;; dedicated check surfaces rather than a generic one.
          (when (known-type-name? env parent)
            (doseq [ga generic-args]
              (check! (str "type argument to parent of " cowner) cline ga local-generics))))
        (doseq [section body
                :when (= (:type section) :feature-section)
                member (:members section)
                :while (not (full?))]
          (let [mline (:dbg/line member)]
            (case (:type member)
              :field (check! (str "field '" (:name member) "' in " cowner)
                             mline (:field-type member) local-generics)
              :method (let [owner (str "method '" (:name member) "' in " cowner)]
                        (check-params! (:params member) owner mline local-generics)
                        (check! (str "return type of " owner) mline (:return-type member) local-generics)
                        (check-body-lets! (:body member) owner local-generics))
              nil)))
        (doseq [section body
                :when (= (:type section) :constructors)
                ctor (:constructors section)
                :while (not (full?))]
          (let [owner (str "constructor '" (:name ctor) "' in " cowner)]
            (check-params! (:params ctor) owner (:dbg/line ctor) local-generics)
            (check-body-lets! (:body ctor) owner local-generics)))))
    ;; Top-level `let` statements, each under its own statement's file (nil
    ;; in the entry file; an interned file's top-level statements come
    ;; first, stamped by resolve-interned*), never mind whichever
    ;; :source-file the classes loop above left set.
    (doseq [stmt statements
            :let [_ (vreset! current-source-file (when (map? stmt) (:source-file stmt)))]
            {:keys [name var-type] line :dbg/line} (typed-let-nodes [stmt])
            :while (not (full?))]
      (check! (str "variable '" name "'") line var-type #{}))
    ;; Top-level anonymous functions (`fn(...) ... end` used directly in a
    ;; top-level statement, e.g. as an argument, not bound through a typed
    ;; `let` above).
    (doseq [stmt statements
            :let [_ (vreset! current-source-file (when (map? stmt) (:source-file stmt)))]
            {:keys [params return-type generic-params] line :dbg/line} (anonymous-function-nodes [stmt])
            :while (not (full?))]
      (let [local-generics (generic-param-names generic-params)]
        (check-params! params "a top-level anonymous function" line local-generics)
        (check! "return type of a top-level anonymous function" line return-type local-generics)))
    @errs))

(defn- collect-top-level-globals!
  "Infer the type of each direct top-level `let` (a program global) and register
   it on the root env so function and class bodies can read it (§7). Runs before
   body checking, in source order. Uses a scratch env that shares the class,
   method and alias registries but keeps its own vars/warnings, so this
   inference neither pollutes top-level source-order threading nor double-reports
   diagnostics. Only *direct* top-level lets count as globals; lets nested inside
   top-level control flow are block-scoped and are not registered."
  [env statements]
  (let [scratch (assoc (make-type-env)
                       :classes (:classes env)
                       :methods (:methods env)
                       :type-aliases (:type-aliases env)
                       :globals (:globals env))]
    (doseq [stmt statements
            :when (and (map? stmt) (= :let (:type stmt)))]
      (let [nm (:name stmt)
            declared (:var-type stmt)
            ty (or (when declared (expand-type-aliases env (normalize-type declared)))
                   (try (check-expression scratch (:value stmt))
                        (catch Exception _ "Any")))]
        (env-add-var scratch nm (or ty "Any"))
        (env-add-global env nm (or ty "Any"))))))

(defn- body-let-names
  "Names bound locally anywhere in `body` — locals that shadow a like-named
   global: every `let` (including lets synthesized into a body, e.g. a
   refinement predicate inlined as `let s := t; if not (s...) ...`, or an
   `across` loop's variable), and the name an attached test (`if ?x as s`) or
   a `convert ... to s` binds. None of these read as globals."
  [body]
  (into #{}
        (keep (fn [node]
                (case (:type node)
                  :let (:name node)
                  (:attached-test :convert) (:var-name node)
                  nil)))
        (aw/maps body)))

(defn- body-bound-names
  "Names that shadow a global within `body`: its params, the enclosing class's
   field names, and any `let`-bound local. A shadowed name is not a global read."
  [params field-names body]
  (-> (set (map :name params))
      (into field-names)
      (into (body-let-names body))))

(defn- body-global-refs
  "Set of global names read anywhere in `body`, excluding names in `bound`.
   Reads appear either as a bare `:identifier` or as a string call receiver
   (`x.m(...)` parses the receiver `x` to a string target)."
  [globals bound body]
  (let [refs (volatile! #{})
        consider! (fn [nm]
                    (when (and (contains? globals nm)
                               (not (contains? bound nm)))
                      (vswap! refs conj nm)))]
    (doseq [node (aw/maps body)]
      (cond
        (and (= :call (:type node)) (string? (:target node)))
        (consider! (:target node))
        (= :identifier (:type node))
        (consider! (:name node))))
    @refs))

(defn- class-field-names
  [class-def]
  (into #{}
        (for [section (:body class-def)
              :when (= (:type section) :feature-section)
              member (:members section)
              :when (= (:type member) :field)]
          (:name member))))

(defn- call-and-create-nodes
  "Every :call and :create node found anywhere within BODY, at any depth."
  [body]
  (into [] (filter #(#{:call :create} (:type %))) (aw/maps body)))

(defn- collect-callable-bodies
  "Index every callable body in the program — free functions plus class
   methods and constructors — for the watermark's call-graph reachability
   analysis (see check-global-watermark). Returns:
     :bodies         {def-key -> {:body :bound}}, :bound being the names
                      that shadow a global inside that body (params, and for
                      a class member also its class's field names) — what
                      body-global-refs needs to tell a real global read from
                      a same-named local/param/field.
     :fn-names       the set of free-function names
     :method-index   {[class-name method-name arity] -> def-key}, exact
     :method-by-name {[method-name arity] -> #{def-key}}, across every
                      class — a pre-typecheck pass has no receiver type to
                      resolve a `.method(...)` call against, so it is
                      resolved conservatively by name+arity alone
     :ctor-index     {[class-name ctor-name arity] -> def-key}, exact
     :ctors-by-class {class-name -> #{def-key}}, every constructor of a
                      class — the fallback when a `create`'s named
                      constructor+arity isn't found exactly (e.g. an
                      inherited constructor)"
  [normalized-functions classes]
  (let [fn-rows (for [f normalized-functions]
                  {:def-key [:fn (:name f)] :body (:body f)
                   :bound (body-bound-names (:params f) #{} (:body f))})
        member-rows (for [c classes
                          :let [cname (:name c) fields (class-field-names c)]
                          section (:body c)
                          :when (#{:feature-section :constructors} (:type section))
                          :let [kind (if (= (:type section) :constructors) :ctor :method)]
                          member (if (= kind :ctor) (:constructors section) (:members section))
                          :when (:body member)]
                      {:def-key [:member cname kind (:name member) (count (:params member))]
                       :kind kind :class cname :name (:name member)
                       :arity (count (:params member)) :body (:body member)
                       :bound (body-bound-names (:params member) fields (:body member))})
        method-rows (filter #(= (:kind %) :method) member-rows)
        ctor-rows (filter #(= (:kind %) :ctor) member-rows)]
    {:bodies (into {} (map (juxt :def-key #(select-keys % [:body :bound])))
                   (concat fn-rows member-rows))
     :fn-names (set (map :name normalized-functions))
     :method-index (into {} (map (fn [r] [[(:class r) (:name r) (:arity r)] (:def-key r)])) method-rows)
     :method-by-name (reduce (fn [m r] (update m [(:name r) (:arity r)] (fnil conj #{}) (:def-key r)))
                             {} method-rows)
     :ctor-index (into {} (map (fn [r] [[(:class r) (:name r) (:arity r)] (:def-key r)])) ctor-rows)
     :ctors-by-class (reduce (fn [m r] (update m (:class r) (fnil conj #{}) (:def-key r)))
                             {} ctor-rows)}))

(defn- method-defs-by-name
  "Every def-key registered under any arity for METHOD (any class) — the
   fallback when an exact [name arity] lookup in :method-by-name misses."
  [method-by-name method]
  (apply set/union #{} (keep (fn [[[n _] ks]] (when (= n method) ks)) method-by-name)))

(defn- invoked-def-keys
  "The def-key(s) a single :call/:create NODE, found inside the body of
   OWNER-CLASS (nil for a free function or a top-level statement), might
   invoke — used to walk the call graph one hop. A name matching nothing
   registered (a builtin, or code that will fail type-checking on its own
   merits regardless) contributes no def-key: builtins never read a user
   global, and an otherwise-invalid program is rejected by body-checking
   anyway, so under-resolving it here cannot hide a real unsafe read."
  [{:keys [fn-names method-index method-by-name ctor-index ctors-by-class]} owner-class node]
  (case (:type node)
    :call
    (let [{:keys [target method args]} node
          arity (count args)]
      (if (nil? target)
        ;; No explicit receiver: inside a class member this is ambiguous
        ;; between an implicit self-call and a free-function call (the same
        ;; ambiguity nex.typechecker/check-call resolves using type info
        ;; this pre-typecheck pass doesn't have) — include whichever of the
        ;; two actually exist by this name+arity so a real read is never
        ;; missed regardless of which way it really resolves, falling back
        ;; to the any-class method table (catches an inherited self-call
        ;; this simple per-class index misses) when neither matches.
        (let [self (when owner-class (get method-index [owner-class method arity]))
              free (when (contains? fn-names method) [:fn method])
              primary (cond-> #{} self (conj self) free (conj free))]
          (if (seq primary) primary (method-defs-by-name method-by-name method)))
        (let [exact (get method-by-name [method arity])]
          (if (seq exact) exact (method-defs-by-name method-by-name method)))))
    :create
    (let [{:keys [class-name constructor args]} node
          ctor-name (or constructor "make")
          arity (count args)
          exact (get ctor-index [class-name ctor-name arity])]
      (if exact #{exact} (get ctors-by-class class-name #{})))
    nil))

(defn- callable-direct-reads
  [global-names bodies]
  (into {} (map (fn [[k {:keys [body bound]}]] [k (body-global-refs global-names bound body)])) bodies))

(defn- callable-call-edges
  "For each def-key, the def-key(s) directly invoked anywhere in its body."
  [index bodies]
  (into {}
        (map (fn [[k {:keys [body]}]]
               (let [owner-class (when (= (first k) :member) (second k))]
                 [k (apply set/union #{}
                           (keep #(invoked-def-keys index owner-class %) (call-and-create-nodes body)))])))
        bodies))

(defn- callable-transitive-reads
  "Fixed-point closure of DIRECT-READS over CALL-EDGES: reads[k] ends up as
   k's own direct global reads unioned with the reads of everything k
   (transitively) calls. A plain iterate-to-fixed-point (not a DFS with a
   visited guard) so mutual/self recursion in the call graph converges
   correctly instead of needing special-casing — the global-name universe is
   finite, so this always terminates."
  [direct-reads call-edges]
  (loop [reads direct-reads]
    (let [reads' (reduce-kv (fn [acc k callees]
                              (update acc k into (mapcat #(get reads % #{}) callees)))
                            reads call-edges)]
      (if (= reads' reads) reads (recur reads')))))

(defn- statement-reachable-reads
  "Every global STMT could read, directly or transitively, by way of any
   call/create node appearing anywhere within it (at any depth, so this
   covers calls nested in argument expressions too)."
  [index reads stmt]
  (apply set/union #{}
         (keep (fn [node]
                 (let [ks (invoked-def-keys index nil node)]
                   (when (seq ks) (apply set/union #{} (map #(get reads % #{}) ks)))))
               (call-and-create-nodes stmt))))

(defn- global-let-name
  [global-names stmt]
  (when (and (map? stmt) (= :let (:type stmt)) (contains? global-names (:name stmt)))
    (:name stmt)))

(defn- check-global-watermark
  "Enforce the def-before-use watermark for readable globals (§7): a global
   must be initialized before any top-level statement that could — directly,
   or transitively through however many function/method calls — read it.

   This is a per-statement call-graph reachability check, not a single
   whole-program cutoff: a `create`/call whose invoked body (transitively)
   never reads a not-yet-defined global is fine no matter how early it runs.
   That is what makes ordinary sequential construction legal —
   `let a := create A.make(...)` then `let b := create B.make(a)` then a
   function reading both `a` and `b` — where a single \"first statement that
   runs any user code at all\" cutoff would reject `b` (and anything defined
   after it) the moment `A.make` itself counted as \"entering user code\",
   regardless of whether `A.make` could ever actually reach `b`.

   Returns a vector of TypeError."
  [statements normalized-functions classes globals-map]
  (let [global-names (set (keys globals-map))]
    (if (empty? global-names)
      []
      (let [index (collect-callable-bodies normalized-functions classes)
            direct-reads (callable-direct-reads global-names (:bodies index))
            call-edges (callable-call-edges index (:bodies index))
            reads (callable-transitive-reads direct-reads call-edges)]
        (loop [defined #{}
               reported #{}
               remaining statements
               errors []]
          (if-let [stmt (first remaining)]
            (let [reachable (statement-reachable-reads index reads stmt)
                  violations (-> (set/intersection reachable global-names)
                                 (set/difference defined)
                                 (set/difference reported))
                  errors' (into errors
                                (map (fn [g]
                                       ;; A statement from an interned file
                                       ;; (nex.intern/resolve-interned*)
                                       ;; names that file.
                                       (error-with-source-file
                                        (type-error
                                         (str "Global '" g "' is read by a function or class body but is "
                                              "not initialized before this call"
                                              (when-let [wl (:dbg/line stmt)] (str " (line " wl ")"))
                                              ". Move its `let` above that point."))
                                        (:source-file stmt))))
                                (sort violations))
                  gname (global-let-name global-names stmt)]
              (recur (cond-> defined gname (conj gname))
                     (into reported violations)
                     (rest remaining)
                     errors'))
            (vec errors)))))))

(defn- order-by-constant-deps
  "Stable dependency order for class-defs: a class whose constant values
   mention another class's name, or a free function (via FN-NAME->CLASS, its
   wrapper class), comes after it. collect-class-info checks constants
   eagerly, so it needs those already registered. Cycles are broken
   arbitrarily (first visit wins). Every input class is kept, including
   several sharing one bare name."
  [class-defs fn-name->class]
  (let [bare #(or (:true-name %) (:name %))
        by-bare (group-by bare class-defs)
        constant-values (fn [cd]
                          (for [section (:body cd)
                                :when (= :feature-section (:type section))
                                m (:members section)
                                :when (and (= :field (:type m)) (:constant? m))]
                            (:value m)))
        deps (fn [cd]
               (->> (mapcat aw/strings (constant-values cd))
                    (distinct)
                    (mapcat (fn [x] (get by-bare (or (get fn-name->class x) x))))
                    (remove #(identical? % cd))))
        visited (volatile! #{})
        out (volatile! [])]
    (letfn [(visit [cd]
              (when-not (contains? @visited cd)
                (vswap! visited conj cd)
                (doseq [d (deps cd)] (visit d))
                (vswap! out conj cd)))]
      (doseq [cd class-defs] (visit cd)))
    @out))

(def default-max-errors
  "How many type errors one check reports, unless :max-errors says otherwise."
  10)

(defn- error-result
  "check-program's failing result for ERRORS: duplicates dropped, in source
   order (the entry file's first, by line), and at most :max-errors of them,
   with :omitted-errors saying how many more there were."
  [opts errors env]
  (let [max-errors (or (:max-errors opts) default-max-errors)
        errors (->> (distinct errors)
                    (map-indexed vector)
                    (sort-by (fn [[i e]] [(if (:source-file e) 1 0)
                                          (or (:line e) Long/MAX_VALUE)
                                          (or (:column e) 0)
                                          i]))
                    (map second))]
    {:success false
     :errors (vec (take max-errors errors))
     :omitted-errors (max 0 (- (count errors) max-errors))
     :warnings (vec @(:warnings env))}))

(defn- check-top-level-statements!
  "check-statements for a program's top-level statements, recovering from
   each failing statement in turn so later ones are still checked. A `let`
   that fails still defines its name, as Any, so its later uses are not
   reported as undefined too."
  [env stmts]
  (register-closure-let-signatures! env stmts)
  (register-assigned-names! env stmts)
  (doseq [stmt stmts]
    ;; A statement from an interned file (nex.intern/resolve-interned* puts
    ;; them ahead of the program's own) reports its errors in that file.
    (when (and (= ::failed (recovering #(with-source-file (:source-file stmt)
                                          (fn [] (check-statement env stmt)))))
               (= :let (:type stmt))
               (string? (:name stmt))
               (nil? (env-lookup-var env (:name stmt))))
      (env-add-var env (:name stmt) "Any"))))

(defn format-type-errors
  "The lines reporting type-check RESULT's errors, ending with a count of any
   left out (see :max-errors)."
  [result]
  (let [omitted (:omitted-errors result 0)]
    (cond-> (mapv format-type-error (:errors result))
      (pos? omitted) (conj (str "... and " omitted " more error" (when (> omitted 1) "s")
                                " (use --max-errors to see more)")))))

(def ^:private reserved-class-names
  "Built-in type names a class may not take (see check-program*): the
   collections, whose names are identifiers rather than keywords."
  #{"Array" "Map" "Set"})

(declare prove-class-names prove-class-table)

(defn- check-program*
  "Type check a complete program whose extensions are applied (see
   check-program)."
  ([{:keys [classes calls statements imports functions type-aliases duplicate-functions duplicate-classes
            function-signature-conflicts] :as program} opts]
   (binding [*strict-undefined-targets* (boolean (:strict-undefined-targets? opts))
             *skip-contracts?* (boolean (:skip-contracts? opts))
             *collected-errors* (atom [])]
     (let [env (make-type-env)
           normalized-functions (normalize-function-defs classes functions)
           all-class-defs (vec (concat (redeclare/desugar-classes classes)
                                       (function-class-defs normalized-functions)))
           visible-classes (class-defs-by-name-last-wins all-class-defs)
           fn-name->class (into {} (map (juxt :name :class-name)) normalized-functions)
         ;; Every interned class-def, under its qualified identity (Phase 3,
         ;; docs/proposals/namespaces.md) — not just whichever one won the
         ;; bare-name collapse above. `:name` is swapped to the qualified
         ;; string so collect-class-info/check-class register its fields,
         ;; methods and constructors under that (always-unique) key instead
         ;; of the bare one, with zero risk of tripping the Phase 2 ambiguity
         ;; check along the way — that check only ever triggers on a bare
         ;; name. This is what makes `finance/Account` resolvable regardless
         ;; of whether `Account` alone is currently ambiguous.
         ;; :true-name preserves the class's real bare :name (e.g. "Ok")
         ;; underneath the qualified one now occupying :name (e.g.
         ;; "data.Ok") — anything that enumerates *all* registered classes
         ;; for identity rather than looking one up by a specific key (e.g.
         ;; find-sealed-subclasses' match-exhaustiveness check) needs the
         ;; former: this same underlying class is also reachable through its
         ;; ordinary bare-name registration, and enumerating it as a second,
         ;; differently-named entry would count it as an extra sealed variant
         ;; that does not exist.
           qualified-class-defs (->> all-class-defs
                                     (filter :qualified-name)
                                     (map (fn [cd] (assoc cd :name (:qualified-name cd) :true-name (:name cd))))
                                     (into [] (distinct)))
           ambiguous-classes (ambiguous-class-names all-class-defs)
         ;; The free-function analog — normalized-functions, not
         ;; all-class-defs: a function's OWN bare :name, not its
         ;; synthesized, always-unique :class-name (which ambiguous-classes
         ;; already covers and could never find ambiguous).
           ambiguous-functions (ambiguous-function-names normalized-functions)
         ;; Names whose bodies should be collected for resolution but not re-checked
         ;; (used by the REPL to avoid re-validating previously defined code).
           skip-body-names (or (:skip-class-body-names opts) #{})]
     ;; Populate ambiguity info before any lookup can happen — env-lookup-class
     ;; consults it on every resolved bare name (see ambiguous-class-names).
       (reset! (:ambiguous-classes env) ambiguous-classes)
       (reset! (:ambiguous-functions env) ambiguous-functions)
       (when *prove-classes*
         (reset! *prove-classes* {:names (prove-class-names classes ambiguous-classes true)
                                  :all (prove-class-names classes #{} true)}))
       (try
         (try
           (field-shadowing/check-classes! all-class-defs (redeclare/class-lookup all-class-defs))
           (catch clojure.lang.ExceptionInfo e
             (throw (ex-info (ex-message e)
                             {:errors (mapv type-error (or (:messages (ex-data e))
                                                           [(ex-message e)]))}))))
       ;; Reject duplicate free-function definitions before they are collapsed
       ;; last-wins (which would otherwise make the earlier definition silently
       ;; vanish and surface later as an obscure "Method not found: callN").
         (when-let [dup (first duplicate-functions)]
           (throw (ex-info (str "Duplicate function definition: " dup)
                           {:error (type-error
                                    (str "Function '" dup "' is defined more than once. "
                                         "Free-function names must be unique within a program; "
                                         "a later definition would silently replace the earlier one. "
                                         "Rename or remove the duplicate."))})))

       ;; Likewise a class declared twice in one source (recorded by the
       ;; walker). Collapsed last-wins, the earlier one would vanish
       ;; silently, and the compiled backend would trip over the pair.
         (when-let [{dup :name :keys [lines line column]} (first duplicate-classes)]
           (throw (ex-info (str "Duplicate class definition: " dup)
                           {:error (type-error
                                    (str "Class '" dup "' is defined more than once"
                                         (when (seq lines)
                                           (str " (at lines " (str/join " and " lines) ")"))
                                         ". Class names must be unique within a program; "
                                         "a later definition would silently replace the earlier one. "
                                         "Rename or remove the duplicate.")
                                    line column)})))

       ;; A class may not take the name of a built-in collection type. Unlike
       ;; `String` or `Integer`, `Array`, `Map` and `Set` are not keywords, so
       ;; the parser accepts `class Set[T]`, but the compiled backend reads
       ;; `Set[...]` as the built-in type wherever it appears, and calls on
       ;; the user's objects would be compiled as built-in Set operations.
         (when-let [clash (first (filter #(contains? reserved-class-names (:name %)) classes))]
           (let [n (:name clash)]
             (throw (ex-info (str "Class name clashes with built-in type: " n)
                             {:error (type-error
                                      (str "Class '" n "' has the same name as the built-in type `"
                                           n "`. Choose another name, such as `My_" n "`.")
                                      (:dbg/line clash) (:dbg/col clash))}))))

       ;; A free function may not reuse a built-in function's name: the compiled
       ;; backend resolves builtins first (silently ignoring the user's
       ;; function) while the interpreter prefers the user's (which then also
       ;; hijacks library code calling the builtin). Reject it up front so
       ;; both backends agree.
         (when-let [clash (first (filter #(contains? bi/builtins %)
                                         (map :name normalized-functions)))]
           (throw (ex-info (str "Function name clashes with built-in: " clash)
                           {:error (type-error
                                    (str "Function '" clash "' has the same name as a built-in "
                                         "function, so calls to it would not reach your definition. "
                                         "Rename it."))})))

       ;; A `declare function` signature must be matched exactly by its later
       ;; definition (the declaration is collapsed away, so an unchecked
       ;; mismatch would silently take the definition's signature).
         (when-let [conflict (first function-signature-conflicts)]
           (throw (ex-info (:message conflict)
                           {:error (type-error (:message conflict))})))

       ;; Register imported Java classes (as placeholders)
         (doseq [{:keys [qualified-name source]} imports]
           (when (nil? source)
             (let [simple-name (last (str/split qualified-name #"\."))]
               (env-add-class env simple-name {:name simple-name :body [] :import qualified-name}))))

         (register-builtin-methods env)

       ;; Register type aliases first so they are available throughout the program.
       ;; A recursive one would expand forever wherever it's used.
         (when-let [cycle (type-alias-cycle type-aliases)]
           (throw (type-alias-cycle-error
                   (first (filter #(= (first cycle) (:name %)) type-aliases))
                   cycle)))
         (doseq [{:keys [name type-expr generic-params refinement]} (or type-aliases [])]
           (env-add-type-alias env name type-expr)
           (env-add-type-alias-generic-params env name generic-params)
           (when (and refinement (empty? generic-params))
             (env-add-refinement env name refinement type-expr)))

       ;; Register function variables (name -> generated class): the bare
       ;; name, always (an ambiguous one just gets whichever fn-def visits
       ;; last — harmless, since a bare call to it is rejected below before
       ;; this registration is ever consulted, exactly how the analogous
       ;; ambiguous-class registration a few lines up is "raw, so
       ;; env-lookup-var finds *something* to be ambiguous about" rather
       ;; than a real pick), and additionally the qualified name for every
       ;; interned function — this is what makes `trade.ship(x)` resolvable
       ;; at all: nex.walker/resolve-qualified-function-calls already
       ;; rewrote it to an ordinary bare call naming "trade.ship" by the
       ;; time this program reaches check-program, so it needs a real var
       ;; registered under that exact key like any other free function.
         (doseq [fn-def normalized-functions]
           (let [arity (count (:params fn-def))]
             (when (> arity 32)
               (throw (ex-info (str "Function " (:name fn-def)
                                    " must have at most 32 parameters")
                               {:error (type-error
                                        (str "Function " (:name fn-def)
                                             " must have at most 32 parameters"))}))))
           (env-add-var env (:name fn-def) (:class-name fn-def))
           (when (:qualified-name fn-def)
             (env-add-var env (:qualified-name fn-def) (:class-name fn-def))))
         (register-builtin-extension-methods! env (concat (:builtin-extension-functions opts)
                                                          normalized-functions))

       ;; (Registered before class collection: a class constant's value is
       ;; checked eagerly in collect-class-info and may call a free function.)
       ;; Warm-up: best-effort collection so class constants can see what they
       ;; name. A class constant is type-checked eagerly inside
       ;; collect-class-info and may call a free function or use another
       ;; class (`xs = [mk(Direction.East)]`), but a class is registered
       ;; under its qualified name in the first pass below and its bare name
       ;; (the one source text uses) only in the second. Running both passes
       ;; once first, dependencies ordered ahead and failures ignored, leaves
       ;; every name registered by the time the real passes run; those
       ;; re-collect everything and report any genuine error. Skipped when a
       ;; bare name is ambiguous: registering it early would mask the error.
         (doseq [defs (when (empty? ambiguous-classes)
                        [qualified-class-defs visible-classes])
                 class-def (order-by-constant-deps defs fn-name->class)]
           (try
             (with-source-file (:source-file class-def)
               (fn [] (collect-class-info env class-def)))
             (catch clojure.lang.ExceptionInfo _ nil)))

       ;; First pass: collect every interned class under its qualified
       ;; identity (see qualified-class-defs) — including one that will go on
       ;; to lose the bare-name slot below to an ambiguity or another interned
       ;; class, so `finance/Account` resolves fully even when `Account`
       ;; alone does not. Runs BEFORE the bare-name pass below deliberately: a
       ;; class constant's value is type-checked eagerly, inline, right here
       ;; in collect-class-info — not deferred to check-class like an
       ;; ordinary method body — so an own-file (bare-name-pass) class whose
       ;; constant references a qualified/aliased interned class (`default =
       ;; create finance/Account.make(...)`) needs that qualified registration
       ;; to already exist at the point its OWN constant is checked, not
       ;; merely by the time the whole program finishes elaborating.
         (doseq [class-def (order-by-constant-deps qualified-class-defs fn-name->class)]
           (with-source-file (:source-file class-def)
             (fn [] (collect-class-info env class-def))))

       ;; Second pass: collect the rest of the program's class definitions —
       ;; the entry file's own classes, allowing them to override builtin
       ;; placeholder names such as Task or Channel, and every interned
       ;; class's ordinary bare-name registration. An entry whose bare name is
       ;; ambiguous is registered raw only, never run through
       ;; collect-class-info under that key: collect-class-info (and
       ;; check-class, below) walk a class's own fields/parent chain via
       ;; env-lookup-class on its own name — for an ambiguous name that
       ;; throws immediately, during ordinary registration, before any user
       ;; code has asked for anything (defeating the reference-time design
       ;; Phase 2 was built around). env-lookup-class still needs *something*
       ;; registered under the bare key so it notices the collision and
       ;; throws "Ambiguous reference" instead of falling through to a
       ;; misleading "Undefined class" — this raw registration is that, and
       ;; nothing more; the class's real processing already happened above,
       ;; under its qualified key, where no such collision exists.
         (doseq [class-def (order-by-constant-deps visible-classes fn-name->class)]
           (if (contains? ambiguous-classes (:name class-def))
             (env-add-class env (:name class-def) class-def)
             (with-source-file (:source-file class-def)
               (fn [] (collect-class-info env class-def)))))

       ;; Undefined-type validation. Runs now that every class, alias and import
       ;; is collected, so forward references resolve. Collects up to a bound of
       ;; errors (not just the first) and reports them together; short-circuits
       ;; before body checking so an undefined type does not also spray unrelated
       ;; downstream noise. REPL-skipped classes were validated when first defined.
         (let [undefined-type-errors
               (collect-undefined-type-errors
                env
                (remove #(contains? skip-body-names (:name %)) classes)
                functions
                statements
                (or (:max-undefined-type-errors opts)
                    ;; scan past the reported cap, so the count of the rest is right
                    (max default-max-undefined-type-errors (or (:max-errors opts) 0))))]
           (when (seq undefined-type-errors)
             (throw (ex-info "Undefined type(s) referenced"
                             {:errors undefined-type-errors}))))

       ;; Inject pre-existing variable types (e.g., from REPL). Expand any type
       ;; aliases so a variable declared with an alias type (e.g. a REPL `let m:
       ;; Matrix := ...`) resolves its methods on later inputs. A refinement
       ;; in its type arguments stays named (`Array[Quantity]`), so storing
       ;; into it is still checked (record-stored-element-refinements!).
         ;; Itself too, when it is one (`q: Quantity`), as a `let` in the same
         ;; input would leave it: assigning `q` then narrows into it.
         (doseq [[var-name var-type] (:var-types opts)]
           (env-add-var env var-name (if *refinement-sites*
                                       (keep-refinements env var-type)
                                       (expand-type-aliases env var-type))))

       ;; Register top-level `let` globals so class and function bodies can read
       ;; them (§7), and enforce the def-before-use watermark before those bodies
       ;; are checked (so an undefined global surfaces as an init-order error,
       ;; not a downstream "Undefined variable").
         (when (seq statements)
           (collect-top-level-globals! env statements)
           (let [watermark-errors (check-global-watermark
                                   statements normalized-functions classes
                                   @(:globals env))]
             (when (seq watermark-errors)
               (throw (ex-info "Global initialized after first use"
                               {:errors watermark-errors})))))

       ;; Second pass: check every interned class's body under its qualified
       ;; identity, mirroring the collect-class-info ordering above (qualified
       ;; before bare-name) for consistency, though body-checking itself has
       ;; no known eager cross-dependency on registration order the way a
       ;; class constant's value does — undefined-type validation and global
       ;; registration have already completed for both passes by this point
       ;; regardless.
         ;; skip-body-names (a REPL concern; see :skip-class-body-names) holds
         ;; bare names; :true-name is the bare name
         ;; under the qualified one, so a REPL input does not check again an
         ;; interned class an earlier input checked. That matters beyond cost
         ;; now that an `extend` block in another module can leave such a
         ;; class short of a deferred feature: re-checking it with every input
         ;; would fail every later input of the session.
         (doseq [class-def qualified-class-defs]
           (when-not (contains? skip-body-names (:true-name class-def))
             (with-source-file (:source-file class-def)
               (fn [] (check-class env class-def)))))

       ;; Third pass: check the rest of the program's class bodies. Skipped
       ;; for an ambiguous bare name for the same reason as the first pass
       ;; above — its body was already fully checked under its qualified key.
         (doseq [class-def visible-classes]
           (when-not (or (contains? skip-body-names (:name class-def))
                         (contains? ambiguous-classes (:name class-def)))
             (with-source-file (:source-file class-def)
               (fn [] (check-class env class-def)))))

       ;; Check top-level statements in source order when available.
       ;; Fall back to legacy :calls-only programs.
         ;; `retry` may appear only inside a rescue block (Definition 2.9);
         ;; routine bodies are checked by check-method/-constructor.
         (when-let [stray (first (collect-illegal-retry statements false))]
           (with-type-error-location
             stray
             (fn [] (check-old-and-retry! "top-level code" nil nil nil statements nil))))
         (if (seq statements)
           (do
             (recovering #(check-missing-call-parens! env statements))
             (check-top-level-statements! env statements)
             ;; `x = 5` or a function named but not called, standing alone,
             ;; is a mistake in a script, which never shows a top-level value;
             ;; the REPL, which does show it, leaves this option off.
             (when (:reject-discarded-top-level? opts)
               (recovering #(check-no-discarded-values! env statements {:routine? false}))))
           (doseq [call calls]
             (check-expression env call)))

         (when *prove-classes*
           (swap! *prove-classes* assoc :table (prove-class-table env @*prove-classes*)))
         (if (seq @*collected-errors*)
           (error-result opts @*collected-errors* env)
           {:success true
            :errors []
            :warnings (vec @(:warnings env))})

         (catch clojure.lang.ExceptionInfo e
           ;; A pass that checks the program as a whole (undefined types,
           ;; duplicate functions, ...) stops the run: what follows would mostly
           ;; repeat it. It may report several errors at once via :errors.
           (error-result opts (into @*collected-errors* (exception-type-errors e)) env))

       ;; Any other exception is an internal type-checker fault (e.g. a shape
       ;; assumption broken by an unexpected AST). Surface it as a type error
       ;; instead of letting a raw JVM exception escape this entry point; callers
       ;; rely on type-check always returning a result map. (In cljs the `:default`
       ;; clause above already covers this, so this JVM-only clause is elided there.)
         (catch Exception e
           {:success false
            :errors [(type-error (str "Internal type checker error: " (ex-message e)))]
            :warnings (vec @(:warnings env))}))))))

(defn- prove-class-names
  "The names of the classes of CLASS-DEFS, a program's, whose objects
   nex.prove follows: each but a generic one, one whose name is ambiguous
   (in AMBIGUOUS), and a free function's; with ALL?, generic ones too. A
   generic class's objects are followed in its own routines, as `this`:
   elsewhere, as Box[Integer], prove-kind follows none."
  ([class-defs ambiguous] (prove-class-names class-defs ambiguous false))
  ([class-defs ambiguous all?]
  (set (for [cd class-defs
             :when (and (string? (:name cd)) (or all? (empty? (:generic-params cd)))
                        (not (contains? ambiguous (:name cd)))
                        ;; a free function's own class
                        (not-any? :function-name (feature-members cd)))]
         (:name cd)))))

(defn- prove-class-table
  "For nex.prove, each class of the program, of ALL, as registered in ENV:
   {name {:followed? b :parents [name] :fields {field kind} :constants {name
   node} :routines #{name} :deferred? b :invariant [clause]}}: whether its
   objects are followed (in NAMES), its own fields with the kind each is
   followed as (nil: not followed), its constants with their values, the
   names of the routines it declares or redefines, the [name arity] of each
   member it inherits ambiguously (:ambiguous, see member-table), and its
   own invariant's clauses ({:label :condition})."
  [env {:keys [names all]}]
  (let [parent-names (fn [cd bindings]
                       ;; a generic parent's instance, given type arguments
                       (vec (for [{:keys [parent generic-args]} (:parents cd)
                                  :when parent]
                              (or (when (seq generic-args)
                                    (binding [*type-params* (set (keys bindings))]
                                      (let [ks (mapv #(substitute-kind bindings (prove-kind env %)) generic-args)]
                                        ;; of the class's own type parameters: itself
                                        (when (and (every? some? ks)
                                                   (not-any? #(and (vector? %) (= :tparam (first %)))
                                                             (mapcat (fn [k] (tree-seq vector? seq k)) ks)))
                                          (let [n (str parent "[" (str/join ", " (map kind-display ks)) "]")]
                                            (swap! *instances* assoc n
                                                   {:base parent
                                                    :bindings (zipmap (map :name (:generic-params (env-lookup-class env parent))) ks)})
                                            n)))))
                                  parent))))
        base-table
        (into {}
        (for [n all
              :let [cd (env-lookup-class env n)]
              :when cd]
          [n {:followed? (contains? names n)
              ;; the library's Big_Integer, whose constants nex.prove reads
              ;; as the numbers they make
              :big? (library-big-integer? env n)
              :type-params (mapv :name (:generic-params cd))
              ;; a generic parent given type arguments, as that instance,
              ;; `Int_Box inherit Box[Integer]`; of the class's own type
              ;; parameters, as itself: its fields of a type parameter's
              ;; are followed only in its own routines
              :parents (if *instances*
                         (parent-names cd {})
                         (vec (keep :parent (:parents cd))))
              ;; a field of a type parameter's, [:tparam name] (prove-kind),
              ;; which nex.prove follows only in the class's own routines
              :fields (binding [*type-params* (set (keep :name (:generic-params cd)))]
                        (into {} (for [m (feature-members cd)
                                       :when (and (= :field (:type m)) (not (:constant? m)))]
                                   [(:name m) (when (:field-type m) (prove-kind env (:field-type m)))])))
              :constants (into {} (for [m (feature-members cd)
                                        :when (and (= :field (:type m)) (:constant? m))]
                                    [(:name m) (:value m)]))
              :routines (set (for [m (feature-members cd)
                                   :when (= :method (:type m))]
                               (:name m)))
              :ambiguous (set (when (seq (:parents cd))
                                (for [[[kind m arity] e] (member-table env n (or *member-origins-cache* (atom {})))
                                      :when (and (:clash e) (= :feature kind))]
                                  [m arity])))
              :deferred? (boolean (:deferred? cd))
              :invariant (vec (filter :condition (:invariant cd)))}]))]
    (if-not *instances*
      base-table
      ;; each instance, as a class of its own: its fields of a type
      ;; parameter's, of the kinds its type arguments give; the instances of
      ;; its generic parents, then its class, as its parents. Its other
      ;; fields and its routines are its class's.
      (loop [table base-table done #{}]
        (let [todo (remove #(contains? done (key %)) @*instances*)]
          (if (empty? todo)
            table
            (recur
             (into table
                   (for [[n {:keys [base bindings]}] todo
                         :let [cd (env-lookup-class env base)
                               info (get base-table base)]
                         ;; of a class not in the table: not followed
                         :when (and cd info)]
                     [n {:followed? (:followed? info)
                         :instance-of base
                         :bindings bindings
                         :parents (conj (vec (remove #(= % base) (parent-names cd bindings))) base)
                         :fields (into {} (for [[f k] (:fields info)
                                                :when (and (vector? k)
                                                           (some #(and (vector? %) (= :tparam (first %)))
                                                                 (tree-seq vector? seq k)))]
                                            [f (substitute-kind bindings k)]))
                         :constants {}
                         :routines #{}
                         :ambiguous (:ambiguous info)
                         :deferred? (:deferred? info)
                         :invariant (:invariant info)}]))
             (into done (map key todo)))))))))

(defn- extension-type-error
  "The TypeError for E, an extension nex.extend rejected."
  [e]
  (let [{:keys [error line column source-file]} (ex-data e)]
    (error-with-source-file (type-error error line column) source-file)))

(defn- check-program-with-extensions
  [program opts]
  (let [applied (try
                   (extend/apply-extensions program)
                   (catch clojure.lang.ExceptionInfo e
                     (if (:nex/extension-error (ex-data e))
                       {::extension-error e}
                       (throw e))))]
     (if-let [e (::extension-error applied)]
       {:success false
        :errors [(extension-type-error e)]
        :warnings []}
       (check-program* applied opts))))

(defn check-program
  "Type check a complete program.
   opts may include :var-types - a map of {var-name => type} for pre-existing variables,
   and :skip-contracts? - whether it will run with contract checks off.
   The program's `extend` blocks are merged into their target classes first
   (nex.extend/apply-extensions; a no-op when the caller already did)."
  ([program] (check-program program {}))
  ([program opts]
   (if-let [{:keys [node message]} (first (ghost/top-level-errors
                                           (concat (:statements program) (:calls program))))]
     ;; a ghost variable outside any routine (nex.ghost)
     {:success false
      :errors [(type-error message (:dbg/line node) (:dbg/col node))]}
     (binding [*member-origins-cache* (or *member-origins-cache* (atom {}))]
       (check-program-with-extensions program opts)))))


;; Recursion's variants (docs/proposals/static-contracts.md, Termination).
;; The routines that call one another in a cycle are found from what each
;; routine calls, as *effects* notes it: by name, with every definition a
;; call through a class may run. If one routine in a cycle has a variant,
;; each must, so that every call in the cycle can be checked; each routine
;; with a variant in a cycle is given the cycle's name, which the backends
;; use to find the variant in force when one of the cycle's routines calls
;; another.

(defn- routines-with-variants
  "{routine key node} for each routine of AST with a variant: [:function f],
   [:method C m] or [:constructor C m]."
  [ast]
  (into {}
        (concat
         (for [f (:functions ast) :when (:variant f)]
           [[:function (:name f)] f])
         (for [c (:classes ast)
               m (feature-members c)
               :when (and (= :method (:type m)) (:variant m) (not (:function-name m)))]
           [[:method (:name c) (:name m)] m])
         (for [c (:classes ast)
               section (:body c)
               :when (= :constructors (:type section))
               k (:constructors section)
               :when (:variant k)]
           [[:constructor (:name c) (:name k)] k]))))

(defn- routine-key-text
  [[kind a b]]
  (case kind
    :function a
    :method (str a "." b)
    :constructor (str "create " a "." b)))

(defn- strongly-connected
  "The strongly connected components of GRAPH ({node #{node}}) that form a
   cycle: more than one node, or one that calls itself."
  [graph]
  (let [index (atom 0) indices (atom {}) lows (atom {}) stack (atom []) on (atom #{})
        out (atom [])]
    (letfn [(visit [v]
              (swap! indices assoc v @index) (swap! lows assoc v @index) (swap! index inc)
              (swap! stack conj v) (swap! on conj v)
              (doseq [w (get graph v)]
                (cond
                  (not (contains? @indices w)) (do (visit w)
                                                   (swap! lows update v min (get @lows w)))
                  (contains? @on w) (swap! lows update v min (get @indices w))))
              (when (= (get @lows v) (get @indices v))
                (let [scc (loop [scc []]
                            (let [w (peek @stack)]
                              (swap! stack pop) (swap! on disj w)
                              (if (= w v) (conj scc w) (recur (conj scc w)))))]
                  (when (or (> (count scc) 1) (contains? (get graph v) v))
                    (swap! out conj (set scc))))))]
      (doseq [v (keys graph) :when (not (contains? @indices v))]
        (visit v))
      @out)))

(defn- recursion-cycles
  "From NOTES (*effects*' notes) and AST: [cycles errors], CYCLES the
   {routine key cycle name} of each routine with a variant in a cycle, and
   ERRORS a type error for each routine in a cycle without one, when another
   in it has one."
  [notes ast]
  (let [variants (routines-with-variants ast)
        routine? #(and (vector? %) (#{:function :method :constructor} (first %)))
        graph (into {} (for [[k effect] notes :when (routine? k)]
                         [k (set (filter routine? (:calls effect)))]))
        cycles (strongly-connected graph)
        mixed (filter #(and (some variants %) (not-every? variants %)) cycles)
        nodes (into {} (concat
                        (for [f (:functions ast)] [[:function (:name f)] f])
                        (for [c (:classes ast) m (feature-members c)
                              :when (= :method (:type m))]
                          [[:method (:name c) (:name m)] m])
                        (for [c (:classes ast) section (:body c)
                              :when (= :constructors (:type section))
                              k (:constructors section)]
                          [[:constructor (:name c) (:name k)] k])))]
    [(into {} (for [scc cycles
                    :let [name (str/join ", " (sort (map routine-key-text scc)))]
                    k scc :when (variants k)]
                [k name]))
     (vec (for [scc mixed
                :let [with (routine-key-text (first (sort-by routine-key-text (filter variants scc))))]
                k (sort-by routine-key-text (remove variants scc))
                :let [node (or (get nodes k) {})]]
            (type-error (str (routine-key-text k) " calls itself through "
                             (str/join ", " (sort (map routine-key-text (disj scc k))))
                             ", and " with " has a variant, so " (routine-key-text k)
                             " needs one too: each routine in a cycle of calls must have"
                             " a variant when one of them has, so that every call in it"
                             " can be checked.")
                        (:dbg/line node) (:dbg/col node))))]))

(defn type-check
  "Type check Nex code (entry point).
   opts may include :var-types - a map of {var-name => type} for pre-existing
   variables, and :call-sites? - whether to record, as :call-sites, each call
   in the entry file of a routine with a precondition (for `nex verify`, see
   record-call-site!)."
  ([ast] (type-check ast {}))
  ([ast opts]
   (let [variants? (seq (routines-with-variants ast))]
   (binding [*inferred-lambda-types* (atom {})
             *extension-calls* (java.util.IdentityHashMap.)
             *receiver-types* (java.util.IdentityHashMap.)
             *refinement-sites* (when (some #(refs/element-refinement-checker? (:name %))
                                            (:functions ast))
                                  (java.util.HashMap.))
             *call-sites* (when (:call-sites? opts) (atom []))
             *routines* (when (:call-sites? opts) (atom []))
             *closures* (when (:call-sites? opts) (atom []))
             *instances* (when (:call-sites? opts) (atom {}))
             *node-kinds* (when (:call-sites? opts) (java.util.IdentityHashMap.))
             *int-ops* (when (:call-sites? opts) (java.util.IdentityHashMap.))
             *prove-classes* (when (:call-sites? opts) (atom nil))
             *purity* (when (:call-sites? opts) (atom {}))
             ;; on for `nex verify`, and for a program with a variant, whose
             ;; cycles of calls it gives (recursion-cycles)
             *effects* (when (or (:call-sites? opts) variants?)
                         {:log (atom []) :notes (atom {})
                          :described (java.util.IdentityHashMap.)
                          :spawn? (atom false) :spans (atom 0) :dispatch (atom {})
                          :comparator? (atom false)})]
     (cond-> (let [checked (check-program ast opts)
                   [cycles cycle-errors] (if (and variants? (:success checked))
                                           (recursion-cycles @(:notes *effects*) ast)
                                           [{} []])]
               (cond-> (assoc checked
                              :lambda-types @*inferred-lambda-types*
                              :extension-calls *extension-calls*
                              :receiver-types *receiver-types*
                              :refinement-sites *refinement-sites*
                              :cycles cycles)
                 (seq cycle-errors) (-> (assoc :success false)
                                        (update :errors (fnil into []) cycle-errors))))
       *call-sites* (assoc :call-sites @*call-sites* :purity @*purity*
                           ;; each with the program's classes, which nex.prove needs
                           :routines (let [table (or (:table @*prove-classes*) {})]
                                       (mapv #(assoc % :classes table :int-ops *int-ops* :node-kinds *node-kinds*) @*routines*))
                           :classes (:table @*prove-classes*)
                           :effects {:log @(:log *effects*)
                                     :notes (assoc @(:notes *effects*) [:heap-comparators]
                                                   (if @(:comparator? *effects*)
                                                     {:changes #{"calls a comparator a Min_Heap was made with"}
                                                      :outside #{"calls a comparator a Min_Heap was made with"}}
                                                     {}))
                                     :spawn? @(:spawn? *effects*)
                                     ;; the `fn` literals, each as a routine
                                     :closures (let [table (or (:table @*prove-classes*) {})]
                                                 (mapv #(assoc % :classes table :int-ops *int-ops* :node-kinds *node-kinds*) @*closures*))
                                     ;; what each call and `create` node may do,
                                     ;; by identity (record-call-effect!)
                                     :described (:described *effects*)}))))))

(defn apply-recursion-cycles
  "AST with each routine CYCLES (type-check's :cycles) names given :cycle,
   the name of the cycle of calls it is in: a free function's method, which
   runs, as well as its declaration."
  [ast cycles]
  (if (empty? cycles)
    ast
    (let [mark (fn [node k] (if-let [c (get cycles k)] (assoc node :cycle c) node))
          mark-members (fn [class-def]
                         (update class-def :body
                                 (fn [sections]
                                   (mapv (fn [section]
                                           (case (:type section)
                                             :feature-section
                                             (update section :members
                                                     (fn [ms] (mapv #(if (= :method (:type %))
                                                                       (mark % [:method (:name class-def) (:name %)])
                                                                       %)
                                                                    ms)))
                                             :constructors
                                             (update section :constructors
                                                     (fn [ks] (mapv #(mark % [:constructor (:name class-def) (:name %)]) ks)))
                                             section))
                                         sections))))]
      (-> ast
          (update :classes #(mapv mark-members %))
          (update :functions
                  (fn [fs]
                    (mapv (fn [f]
                            (let [k [:function (:name f)]]
                              (if (get cycles k)
                                (-> (mark f k)
                                    (update-in [:class-def :body 0 :members 0] mark k))
                                f)))
                          fs)))))))

(defn apply-inferred-lambda-types
  "AST with every `fn` literal named in LAMBDA-TYPES (type-check's
   :lambda-types) given the parameter and result types its context supplied.
   Only omitted types are filled in; the AST is otherwise unchanged."
  [ast lambda-types]
  (if (empty? lambda-types)
    ast
    (clojure.walk/postwalk
     (fn [node]
       (if-let [{:keys [params return-type void-body?]}
                (and (map? node)
                     (= :anonymous-function (:type node))
                     (get lambda-types (get-in node [:class-def :name])))]
         (let [patched (patch-anonymous-function-types node (mapv :type params) return-type)]
           (cond-> patched
             void-body? (set-anonymous-function-body [(:expression-body patched)])))
         node))
     ast)))

(defn infer-expression-type
  "Infer the type of an expression AST node.
   opts: :classes - seq of class defs, :functions - seq of function defs,
   :var-types - {name type} map, :type-aliases - {name type-expr} map,
   :current-class - name of the class whose method/feature body `expr` sits
   in, if any. Without it, a bare implicit-`this` call (a zero-arg feature
   invoked with no receiver and no parens, e.g. `rarity_multiplier` inside
   its own class) can't resolve, even though a bare *field* reference
   happens to work via the field-name-as-global leak in collect-class-info.
   Returns the type (string or map) or nil on failure."
  [expr opts]
  (try
    (let [env (make-type-env)
          normalized-functions (normalize-function-defs (:classes opts) (:functions opts))
          function-classes (vec (function-class-defs normalized-functions))
          visible-classes (vec (concat (:classes opts) function-classes))
          visible-var-types (or (:var-types opts) {})]
      ;; Registered before any class or expression is looked at: a declared
      ;; alias may name the type of a field or of a var in `visible-var-types`
      ;; (`let t: Tid := ...`), and an env whose alias registry is empty cannot
      ;; tell that `Tid` is a `String` — it resolves to no class and no builtin,
      ;; so every method on it infers as nil. The whole-program check registers
      ;; these from source order; a caller inferring one expression in isolation
      ;; (the compiler's lowering pass) has to supply them.
      (doseq [[alias-name type-expr] (:type-aliases opts)]
        (env-add-type-alias env alias-name type-expr))
      (doseq [{:keys [qualified-name source]} (:imports opts)]
        (when (nil? source)
          (let [simple-name (last (str/split qualified-name #"\."))]
            (env-add-class env simple-name {:name simple-name :body [] :import qualified-name}))))
      (register-builtin-methods env)
      ;; collect-class-info type-checks each constant initializer eagerly, and one
      ;; that reads another class (e.g. `= create Other.make(...)`) needs that
      ;; class already collected. The whole-program check gets this from source
      ;; order (dependencies first); here `visible-classes` arrives in arbitrary
      ;; order, so collecting a dependent class first would throw. Collect to a
      ;; fixpoint instead: keep the classes that fail and retry them while any
      ;; still make progress, so a dependency collected on a later pass unblocks
      ;; its dependents. Anything still failing is a genuine error, left for the
      ;; outer best-effort catch.
      (loop [pending (vec visible-classes)]
        (when (seq pending)
          (let [failed (reduce (fn [acc class-def]
                                 (try (collect-class-info env class-def) acc
                                      (catch Exception _ (conj acc class-def))))
                               [] pending)]
            (when (< (count failed) (count pending))
              (recur failed)))))
      (register-visible-generic-classes! env visible-classes visible-var-types)
      (doseq [fn-def normalized-functions]
        (env-add-var env (:name fn-def) (:class-name fn-def)))
      (register-builtin-extension-methods! env normalized-functions)
      (doseq [[var-name var-type] visible-var-types]
        (env-add-var env var-name var-type))
      (when-let [current-class (:current-class opts)]
        (env-add-var env "__current_class__" current-class))
      ;; check-expression-value, not check-expression: this function is
      ;; lowering's best-effort "what type is this" utility (see lower.clj's
      ;; infer-type, which falls back to it for a call/target its own
      ;; primary dispatch doesn't resolve), not the typechecker's own
      ;; top-down pass over user code — a Void-returning call reached here
      ;; is very often exactly the right, expected answer (a concurrency
      ;; send/statement-position call lowering needs to type for its own
      ;; bookkeeping), not a user using Void as a value. That rejection
      ;; belongs solely to check-expression's ordinary recursive use during
      ;; check-statement/check-let/argument-checking, where "value needed"
      ;; is actually true; routing it through here as well turned a
      ;; legitimate Void inference into a swallowed exception (this function
      ;; catches everything and returns nil on failure) and then a
      ;; "Unable to infer expression type during lowering" crash once every
      ;; fallback was exhausted.
      (check-expression-value env expr))
    (catch Exception _ nil)))
