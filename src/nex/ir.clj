(ns nex.ir
  "Typed lowered IR data shapes for future compiler backends.

  The IR is intentionally plain-data-based. Nodes are ordinary maps with:

  - `:op`       keyword identifying the IR operation
  - `:nex-type` resolved Nex type
  - `:jvm-type` lowered JVM type shape

  This namespace currently provides constructors and predicates only. Lowering
  and code generation will live elsewhere."
  (:require [clojure.string :as str]))

(def sized-jvm-types
  "The IR JVM types of Byte (:u8), Integer16 (:i16) and Integer32 (:i32): a
   JVM int on the operand stack and in a local, and a byte, short or int in a
   field (see nex.compiler.jvm.descriptor/jvm-type->descriptor). Each is
   boxed to its own tagged value (a Byte's Short, an Integer16's or
   Integer32's wrapper), never to a Long, so the Nex type survives `Any`,
   generics and collections."
  #{:u8 :i16 :i32})

(defn sized-jvm-type?
  [t]
  (contains? sized-jvm-types t))

(def primitive-jvm-types
  #{:int :long :double :boolean :char :void :u8 :i16 :i32})

(defn object-jvm-type
  "Construct an object JVM type descriptor shape."
  [internal-name]
  [:object internal-name])

(defn object-jvm-type?
  [x]
  (and (vector? x)
       (= 2 (count x))
       (= :object (first x))
       (string? (second x))))

(defn scalar-type [name]
  {:tag :scalar :name name})

(defn detachable-type [inner]
  {:tag :detachable :inner inner})

(defn ir-node?
  [x]
  (and (map? x) (keyword? (:op x))))

(defn with-debug
  "Attach source debug metadata from an AST node or metadata map to an IR node."
  [ir-node dbg-source]
  (if-not (map? ir-node)
    ir-node
    (cond-> ir-node
      (and (map? dbg-source) (integer? (:dbg/line dbg-source)))
      (assoc :dbg/line (:dbg/line dbg-source))

      (and (map? dbg-source) (integer? (:dbg/col dbg-source)))
      (assoc :dbg/col (:dbg/col dbg-source)))))

(defn unit
  [{:keys [name kind functions body result-jvm-type] :as m}]
  (assoc m :op :unit
         :functions (vec (or functions []))
         :body (vec (or body []))
         :result-jvm-type result-jvm-type
         :name name
         :kind kind))

(defn fn-node
  [{:keys [name owner params return-type return-jvm-type locals body] :as m}]
  (assoc m :op :fn
         :name name
         :owner owner
         :params (vec (or params []))
         :return-type return-type
         :return-jvm-type return-jvm-type
         :locals (vec (or locals []))
         :body (vec (or body []))))

(defn const-node [value nex-type jvm-type]
  {:op :const
   :value value
   :nex-type nex-type
   :jvm-type jvm-type})

(defn local-node [name slot nex-type jvm-type]
  {:op :local
   :name name
   :slot slot
   :nex-type nex-type
   :jvm-type jvm-type})

(defn set-local-node [slot expr nex-type jvm-type]
  {:op :set-local
   :slot slot
   :expr expr
   :nex-type nex-type
   :jvm-type jvm-type})

(defn top-get-node [name nex-type jvm-type]
  {:op :top-get
   :name name
   :nex-type nex-type
   :jvm-type jvm-type})

(defn top-set-node [name expr nex-type jvm-type]
  {:op :top-set
   :name name
   :expr expr
   :nex-type nex-type
   :jvm-type jvm-type})

(defn binary-node [operator left right nex-type jvm-type]
  {:op :binary
   :operator operator
   :left left
   :right right
   :nex-type nex-type
   :jvm-type jvm-type})

(defn unary-node [operator expr nex-type jvm-type]
  {:op :unary
   :operator operator
   :expr expr
   :nex-type nex-type
   :jvm-type jvm-type})

(defn compare-node [operator left right nex-type jvm-type]
  {:op :compare
   :operator operator
   :left left
   :right right
   :nex-type nex-type
   :jvm-type jvm-type})

(defn if-node [test then else nex-type jvm-type]
  {:op :if
   :test test
   :then (vec then)
   :else (vec else)
   :nex-type nex-type
   :jvm-type jvm-type})

(defn call-runtime-node [helper args nex-type jvm-type]
  {:op :call-runtime
   :helper helper
   :args (vec args)
   :nex-type nex-type
   :jvm-type jvm-type})

(defn call-function-node [target args nex-type jvm-type]
  {:op :call-function
   :target target
   :args (vec args)
   :nex-type nex-type
   :jvm-type jvm-type})

(defn call-repl-fn-node [name args nex-type jvm-type]
  {:op :call-repl-fn
   :name name
   :args (vec args)
   :nex-type nex-type
   :jvm-type jvm-type})

(defn this-node [nex-type jvm-type]
  {:op :this
   :nex-type nex-type
   :jvm-type jvm-type})

(defn new-node
  "NEW class; DUP; <push ARGS>; INVOKESPECIAL class.<init>DESCRIPTOR. The
   4-arity form is the ordinary, ubiquitous case (implicit/no-op superclass
   init, matching every constructor except one that forwards real arguments
   into a Java superclass — see nex.lower/java-super-ctor-forward-spec and
   lower-user-create) — no ARGS, and DESCRIPTOR defaults to the plain
   zero-arg \"()V\" every user-default-constructor <init> already has."
  ([class class-name nex-type jvm-type]
   (new-node class class-name "()V" [] nex-type jvm-type))
  ([class class-name descriptor args nex-type jvm-type]
   {:op :new
    :class class
    :class-name class-name
    :descriptor descriptor
    :args (vec args)
    :nex-type nex-type
    :jvm-type jvm-type}))

(defn field-get-node [owner field target nex-type jvm-type]
  {:op :field-get
   :owner owner
   :field field
   :target target
   :nex-type nex-type
   :jvm-type jvm-type})

(defn static-field-get-node [owner field nex-type jvm-type]
  {:op :static-field-get
   :owner owner
   :field field
   :nex-type nex-type
   :jvm-type jvm-type})

(defn array-literal-node [elements nex-type jvm-type]
  {:op :array-literal
   :elements (vec elements)
   :nex-type nex-type
   :jvm-type jvm-type})

(defn map-literal-node [entries nex-type jvm-type]
  {:op :map-literal
   :entries (vec entries)
   :nex-type nex-type
   :jvm-type jvm-type})

(defn set-literal-node [elements nex-type jvm-type]
  {:op :set-literal
   :elements (vec elements)
   :nex-type nex-type
   :jvm-type jvm-type})

(defn collection-method-node
  [collection-kind method target args nex-type jvm-type]
  {:op :collection-method
   :collection-kind collection-kind
   :method method
   :target target
   :args (vec args)
   :nex-type nex-type
   :jvm-type jvm-type})

(defn concurrency-method-node
  [concurrency-kind method target args nex-type jvm-type]
  {:op :concurrency-method
   :concurrency-kind concurrency-kind
   :method method
   :target target
   :args (vec args)
   :nex-type nex-type
   :jvm-type jvm-type})

(defn convert-node
  [value binding target-type target-runtime nex-type jvm-type temp-slot]
  {:op :convert
   :value value
   :binding binding
   :target-type target-type
   :target-runtime target-runtime
   :temp-slot temp-slot
   :nex-type nex-type
   :jvm-type jvm-type})

;; `?<expr> as <name>` (object test) — simpler than :convert above: the
;; typechecker already proved <expr>'s static type is detachable, so all
;; that's left at runtime is a nil test, no runtime type-compatibility check.
(defn attached-test-node
  [value binding nex-type jvm-type temp-slot]
  {:op :attached-test
   :value value
   :binding binding
   :temp-slot temp-slot
   :nex-type nex-type
   :jvm-type jvm-type})

(defn field-set-node [owner field target expr nex-type jvm-type]
  {:op :field-set
   :owner owner
   :field field
   :target target
   :expr expr
   :nex-type nex-type
   :jvm-type jvm-type})

(defn call-virtual-node [owner method descriptor target args nex-type jvm-type]
  {:op :call-virtual
   :owner owner
   :method method
   :descriptor descriptor
   :target target
   :args (vec args)
   :nex-type nex-type
   :jvm-type jvm-type})

(defn call-super-java-node
  "super.<method>() reaching a real Java superclass's own implementation
   (docs/proposals/java-interop.md Phase 2) — e.g. `super.paintComponent(g)`
   from within an overriding method. Unlike call-virtual (always the internal
   uniform (NexReplState, Object[])->Object descriptor, for calling another
   already-lowered Nex method), this carries a real Java method descriptor
   and is emitted as INVOKESPECIAL, not INVOKEVIRTUAL — bypassing virtual
   dispatch is the whole point: the target class's own vtable slot for
   `method` may itself be this Nex override (a bridge, see
   java-superclass-override-bridge-methods), and an ordinary virtual call
   would recurse into it instead of reaching the real superclass body.
   java-return-class is the reflected java.lang.reflect.Method's return Class
   (compile-time only, not serialized), used to box a primitive result back
   into Nex's internal representation. ARGS (default []) are already-lowered
   argument values, each wrapped in java-arg-box-node against the resolved
   method's own real parameter type — pushed in order right after TARGET,
   before the INVOKESPECIAL (see emit-expr-call-super-java!)."
  ([owner method descriptor target java-return-class nex-type jvm-type]
   (call-super-java-node owner method descriptor target [] java-return-class nex-type jvm-type))
  ([owner method descriptor target args java-return-class nex-type jvm-type]
   {:op :call-super-java
    :owner owner
    :method method
    :descriptor descriptor
    :target target
    :args (vec args)
    :java-return-class java-return-class
    :nex-type nex-type
    :jvm-type jvm-type}))

(defn java-arg-box-node
  "Coerce an already-lowered argument VALUE (Nex-shaped on the JVM stack —
   :long/:double/:boolean/:char primitive, or an object reference) into the
   exact Java parameter type TARGET-CLASS a resolved super method/constructor
   call needs: numeric widen/narrow for a Java primitive target, the same
   plus boxing for a wrapper-class target, or CHECKCAST for String/any other
   reference type. See emit-expr-java-arg-box! (docs/proposals/java-
   interop.md Phase 2 — real-argument super calls)."
  [value ^Class target-class]
  {:op :java-arg-box
   :value value
   :target-class target-class
   :nex-type (:nex-type value)
   :jvm-type (:jvm-type value)})

(defn box-node [from to expr nex-type]
  {:op :box
   :from from
   :to to
   :expr expr
   :nex-type nex-type
   :jvm-type to})

(defn return-node [expr nex-type jvm-type]
  {:op :return
   :expr expr
   :nex-type nex-type
   :jvm-type jvm-type})

(defn loop-node [init test body]
  {:op :loop
   :init (vec init)
   :test test
   :body (vec body)
   :nex-type "Void"
   :jvm-type :void})

(defn seq-expr-node
  "An expression that runs STMTS, then gives the value of EXPR: an `across`
   expression, whose loop needs statements."
  [stmts expr]
  {:op :seq-expr
   :stmts (vec stmts)
   :expr expr
   :nex-type (:nex-type expr)
   :jvm-type (:jvm-type expr)})

(defn block-node [body]
  {:op :block
   :body (vec body)
   :nex-type "Void"
   :jvm-type :void})

(defn if-stmt-node [test then else]
  {:op :if-stmt
   :test test
   :then (vec then)
   :else (vec else)
   :nex-type "Void"
   :jvm-type :void})

(defn raise-node
  ([expr] (raise-node expr nil))
  ([expr builtin]
   ;; BUILTIN, when present, is a failure the language raises itself (a match
   ;; no clause matched, a refinement's predicate): "Kind" or "Kind/label",
   ;; Kind naming its lib/lang/exception.nex class.
   (cond-> {:op :raise
            :expr expr
            :nex-type "Void"
            :jvm-type :void}
     builtin (assoc :builtin builtin))))

(defn retry-node []
  {:op :retry
   :nex-type "Void"
   :jvm-type :void})

(defn assert-node [kind label expr]
  {:op :assert
   :kind kind
   :label label
   :expr expr
   :nex-type "Void"
   :jvm-type :void})

(defn try-node [body rescue throwable-slot rescue-throwable-slot exception-slot]
  {:op :try
   :body (vec body)
   :rescue (vec rescue)
   :throwable-slot throwable-slot
   :rescue-throwable-slot rescue-throwable-slot
   :exception-slot exception-slot
   :nex-type "Void"
   :jvm-type :void})

(defn old-capture-node
  "Evaluate an `old` operand on entry: its value goes to SLOT, or, if it
   raises, the exception goes to ERR-SLOT instead (see old-value-node)."
  [slot err-slot expr nex-type jvm-type]
  {:op :old-capture
   :slot slot
   :err-slot err-slot
   :expr expr
   :nex-type nex-type
   :jvm-type jvm-type})

(defn old-value-node
  "Read an `old` value recorded by old-capture-node, raising the exception
   its evaluation raised on entry, if it did."
  [slot err-slot nex-type jvm-type]
  {:op :old-value
   :slot slot
   :err-slot err-slot
   :nex-type nex-type
   :jvm-type jvm-type})

(defn pop-node [expr]
  {:op :pop
   :expr expr})
