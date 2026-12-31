(ns nex.compiler.jvm.emit
  "ASM-backed JVM bytecode emission for Nex.

  Emits lowered Nex IR and class specs as JVM bytecode for:

  - compiled REPL cells with `eval(NexReplState)`
  - user-defined classes, constructors, methods, and constants
  - launcher classes with `main(String[])`

  The emitter handles control flow, runtime helper calls, object-model support,
  and debug metadata such as source files, line tables, and local variables."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [nex.compiler.jvm.descriptor :as desc]
            [nex.ir :as ir]
            [nex.types.builtins :as bi]
            [nex.types.runtime :as rt])
  (:import [org.objectweb.asm ClassReader ClassVisitor ClassWriter Label MethodVisitor Opcodes Type]))

(def ^:private class-version Opcodes/V17)
(def ^:private repl-state-internal-name "nex/compiler/jvm/runtime/NexReplState")
(def ^:private atom-internal-name "clojure/lang/Atom")
(def ^:private arraylist-internal-name "java/util/ArrayList")
(def ^:private hashmap-internal-name "java/util/HashMap")
;; Map values are typed/cast/described as plain HashMap throughout this file
;; (hashmap-internal-name, above) since that's the wider, already-pervasive
;; static type -- but the two sites that actually allocate a fresh instance
;; (a `{...}` literal, and a Map-typed field's zero-value) construct a
;; LinkedHashMap instead: HashMap iterates in hash-bucket order, not
;; insertion order, which diverged from the interpreter's portable map (which
;; does preserve insertion order) -- `m.keys()` on the same `put` sequence
;; came back in a different order per backend. LinkedHashMap IS-A HashMap, so
;; every existing CHECKCAST/INVOKEVIRTUAL against hashmap-internal-name still
;; resolves correctly against it; only the allocation site needs to change.
(def ^:private linkedhashmap-internal-name "java/util/LinkedHashMap")
(def ^:private linkedhashset-internal-name "java/util/LinkedHashSet")
(def ^:private rt-internal-name "clojure/lang/RT")
(def ^:private var-internal-name "clojure/lang/Var")
(def ^:private throwable-internal-name "java/lang/Throwable")
(def ^:dynamic *local-debug-ranges* nil)

(declare emit-const!)
(declare emit-runtime-call!)
(declare emit-runtime-invoke-1!)
(declare emit-expression!)
(declare emit-expr!)
(declare primitive-class->jvm-type)
(declare primitive-box-info)

(defn- wide-text?
  "Whether the text S holds a surrogate, so that as a Nex String it is a
   NexWideString (nex.types.runtime \"Strings\")."
  [^String s]
  (boolean (some #(Character/isSurrogate (char %)) s)))

(declare emit-wide-string-const!)

(defn- emit-string-constant!
  "Push a String onto the stack. A plain LDC references a single CONSTANT_Utf8
   entry, which the class-file format caps at 65535 bytes — a limit large
   programs hit when the whole class table is serialized into one blob (see
   `classes-edn` in file.clj). When the string is large enough to risk the cap,
   split it into fixed char chunks and rebuild it with StringBuilder at runtime.

   Chunks are 16384 chars: modified UTF-8 uses at most 3 bytes per char, so a
   chunk is at most 49152 bytes — safely under 65535. Splitting by char index is
   exact even when a boundary falls between the halves of a surrogate pair, since
   the appends reassemble the identical string."
  [^MethodVisitor mv ^String s]
  ;; Fast path guards well below the cap so the multi-byte worst case can never
  ;; push a single-chunk string over it.
  (if (< (count s) 21000)
    (.visitLdcInsn mv s)
    (do
      (.visitTypeInsn mv Opcodes/NEW "java/lang/StringBuilder")
      (.visitInsn mv Opcodes/DUP)
      (.visitMethodInsn mv Opcodes/INVOKESPECIAL "java/lang/StringBuilder"
                        "<init>" "()V" false)
      (doseq [chunk (map (partial apply str) (partition-all 16384 s))]
        (.visitLdcInsn mv ^String chunk)
        (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL "java/lang/StringBuilder"
                          "append" "(Ljava/lang/String;)Ljava/lang/StringBuilder;" false))
      (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL "java/lang/StringBuilder"
                        "toString" "()Ljava/lang/String;" false))))

(defn eval-method-descriptor
  []
  (desc/method-descriptor
   [(ir/object-jvm-type "nex/compiler/jvm/runtime/NexReplState")]
   (ir/object-jvm-type "java/lang/Object")))

(defn repl-fn-method-descriptor
  []
  "(Lnex/compiler/jvm/runtime/NexReplState;[Ljava/lang/Object;)Ljava/lang/Object;")

(defn launcher-main-method-descriptor
  []
  "([Ljava/lang/String;)V")

(declare emit-runtime-invoke-1!)
(declare emit-sized-const!)

(defn- emit-short-const!
  "Push a boxed java.lang.Short for V (the compiled form of a Nex Byte): the
   runtime's own shared box, as a constant (emit-sized-const!)."
  [^MethodVisitor mv v]
  (emit-sized-const! mv "Byte" v))

(defn- class-default-value
  [jvm-type]
  (cond
    (= :int jvm-type) 0
    (ir/sized-jvm-type? jvm-type) 0
    (= :long jvm-type) 0
    (= :double jvm-type) 0.0
    (= :boolean jvm-type) false
    (= :char jvm-type) 0
    :else nil))

(defn- source-file-name
  [source-file]
  (when source-file
    (last (str/split (str source-file) #"[\\/]"))))

(defn minimal-class-spec
  "Create a minimal class spec for a compiled REPL cell."
  [unit]
  {:internal-name (desc/internal-class-name (:name unit))
   :binary-name (desc/binary-class-name (:name unit))
   :source-file (:source-file unit)
   :super-name "java/lang/Object"
   :interfaces []
   :flags Opcodes/ACC_PUBLIC
   :methods (vec
             (concat
              [{:name "<init>"
                :descriptor "()V"
                :flags Opcodes/ACC_PUBLIC
                :kind :default-constructor}
               {:name "eval"
                :descriptor (eval-method-descriptor)
                :flags (+ Opcodes/ACC_PUBLIC Opcodes/ACC_STATIC)
                :kind :eval-from-ir
                :owner (:name unit)
                :functions (:functions unit)
                :locals (:locals unit)
                :body (:body unit)}]
              (map (fn [fn-node]
                     {:name (:emitted-name fn-node)
                      :descriptor (repl-fn-method-descriptor)
                      :flags (+ Opcodes/ACC_PUBLIC Opcodes/ACC_STATIC)
                      :kind :repl-fn
                      :fn-node fn-node})
                   (:functions unit))))})

(def ^:dynamic *dispatch-keys*
  "While bound (to an atom of a set), collects the [name arity] of every
   dispatch interface the emitted code names: one per routine a class emits,
   and one per call site that calls through one. A compiler binds it around
   emission and then emits exactly those interfaces (see
   compile-dispatch-interface->bytes), since a call site's `instanceof` needs
   its interface to exist even when no class implements it."
  nil)

(defn- note-dispatch-key!
  [k]
  (when-let [keys *dispatch-keys*]
    (swap! keys conj k))
  k)

(def ^:private dispatch-kinds
  "Dispatch interface kind -> the prefix of the routine method it declares:
   F for a routine (`__method_`), whose qualified calls check the invariant,
   U for its unchecked twin (`__imethod_`), which a class whose hierarchy has
   an invariant also emits, and an unqualified call prefers
   (nex.lower/self-call-method-name)."
  {"F" "__method_" "U" "__imethod_"})

(defn routine-dispatch-key
  "[kind name arity] of an emitted user routine, `__method_<name>$arity<N>`
   (kind F) or its unchecked twin `__imethod_<name>$arity<N>` (kind U); nil
   for any other method (a constructor, or the synthetic `$invariant`, whose
   `$` no Nex identifier has)."
  [emitted-name]
  (some (fn [[kind prefix]]
          (when-let [[_ name arity] (re-matches (re-pattern (str prefix "([A-Za-z_][A-Za-z0-9_]*)\\$arity(\\d+)"))
                                                (str emitted-name))]
            [kind name (Long/parseLong arity)]))
        dispatch-kinds))

(defn dispatch-interface-name
  "Internal name of the interface every class with routine NAME of ARITY
   implements (kind F, the default), or its unchecked twin (kind U), so that
   a call of it can be a JVM interface call whatever the receiver's class:
   an heir is not a JVM subclass of its parent (it holds the parent as a
   composition carrier), but it has the routine itself, its own or a
   forwarding stub, with the same signature. Kinds T and S, with CODE (see
   typed-dispatch-code), are for the typed methods of a routine and of its
   unchecked twin."
  ([name arity] (dispatch-interface-name "F" name arity))
  ([kind name arity] (str "nex/dispatch/" kind "_" name "$" arity))
  ([kind name arity code] (str "nex/dispatch/" kind "_" name "$" arity "$" code)))

(defn typed-dispatch-code
  "A typed method descriptor (nex.lower/typed-method-descriptor) as a short
   code for its T interface's name: a letter per parameter after the state,
   `_`, then the result's (J long, D double, Z boolean, C char, L Object)."
  [^String typed-desc]
  (let [letter (fn [^Type t] (if (= Type/OBJECT (.getSort t)) "L" (.getDescriptor t)))]
    (str (apply str (map letter (rest (Type/getArgumentTypes typed-desc))))
         "_"
         (letter (Type/getReturnType typed-desc)))))

(defn- typed-dispatch-descriptor
  "The typed method descriptor a T interface's CODE stands for."
  [^String code]
  (let [[params ret] (str/split code #"_" -1)
        desc (fn [c] (if (= "L" (str c)) "Ljava/lang/Object;" (str c)))]
    (str "(Lnex/compiler/jvm/runtime/NexReplState;" (apply str (map desc params)) ")" (desc ret))))

(defn dispatch-routine-name
  "The method a dispatch interface of KIND declares for routine NAME of ARITY."
  [kind name arity]
  (str (get dispatch-kinds kind) name "$arity" arity))

(defn typed-kind
  "The dispatch interface kind for the typed method of a routine of KIND:
   T for a routine's (F), S for its unchecked twin's (U)."
  [kind]
  (if (= "U" kind) "S" "T"))

(defn class-dispatch-keys
  "[kind name arity] of each routine LOWERED-CLASS emits a callable method
   for, and [kind name arity code] of each one's typed method (typed-kind).
   Not for an inherited routine whose name is ambiguous on the class, when
   called qualified (kinds F and T): an object that lacks the interface sends
   the call to the runtime, which goes by the type the object is used as
   (nex.compiler.jvm.runtime/part-routine)."
  [lowered-class]
  (into (sorted-set)
        (mapcat (fn [fn-node]
                  (when-not (:deferred? fn-node)
                    (when-let [[kind name arity :as k] (routine-dispatch-key (:emitted-name fn-node))]
                      (cond-> (if (and (:ambiguous? fn-node) (= "F" kind)) [] [k])
                        (and (:typed-descriptor fn-node)
                             (not (and (:ambiguous? fn-node) (= "F" kind))))
                        (conj [(typed-kind kind) name arity
                               (typed-dispatch-code (:typed-descriptor fn-node))]))))))
        (:methods lowered-class)))

(def ^:private invariant-interface
  "nex.compiler.jvm.runtime/NexInvariant, which a class with an invariant
   implements so the runtime can call its invariant method directly."
  "nex/compiler/jvm/runtime/NexInvariant")

(def ^:private carrier-interface
  "nex.compiler.jvm.runtime/NexCarrier, which every user class implements
   (its `__container__`/`__outer__` getters, below)."
  "nex/compiler/jvm/runtime/NexCarrier")

(defn- call-interfaces
  "nex.compiler.jvm.runtime/NexCall0..NexCall3 for each concrete callN of
   that arity the class has, so the runtime can call it directly. Every
   concrete method in :methods is emitted as a public instance method with
   the standard routine descriptor (user-class-spec), which is theirs."
  [lowered-class]
  (let [names (into #{} (comp (remove :deferred?) (map :emitted-name)) (:methods lowered-class))]
    (for [n (range 4)
          :when (contains? names (str "__method_call" n "$arity" n))]
      (str "nex/compiler/jvm/runtime/NexCall" n))))

(defn- has-invariant-method?
  [lowered-class]
  (some #(and (not (:deferred? %)) (= "__method_$invariant$arity0" (:emitted-name %)))
        (:methods lowered-class)))

(defn- interface-bytes
  [internal-name method-name descriptor]
  (let [cw (ClassWriter. 0)]
    (.visit cw class-version
            (+ Opcodes/ACC_PUBLIC Opcodes/ACC_INTERFACE Opcodes/ACC_ABSTRACT)
            internal-name nil "java/lang/Object" nil)
    (-> (.visitMethod cw (+ Opcodes/ACC_PUBLIC Opcodes/ACC_ABSTRACT) method-name descriptor nil nil)
        (.visitEnd))
    (.visitEnd cw)
    (.toByteArray cw)))

(defn compile-dispatch-interface->bytes
  "The dispatch interface of KIND (F by default) for routine NAME of ARITY
   (see dispatch-interface-name): one abstract method, with the signature
   every compiled routine has; or, for kind T and CODE, the routine's typed
   method."
  ([name arity] (compile-dispatch-interface->bytes "F" name arity))
  ([kind name arity]
   (interface-bytes (dispatch-interface-name kind name arity)
                    (dispatch-routine-name kind name arity)
                    (repl-fn-method-descriptor)))
  ([kind name arity code]
   (interface-bytes (dispatch-interface-name kind name arity code)
                    (str (dispatch-routine-name (if (= "S" kind) "U" "F") name arity) "$t")
                    (typed-dispatch-descriptor code))))

(defn user-class-spec
  ([class-spec] (user-class-spec class-spec {}))
  ([class-spec {:keys [classes-edn imports-edn program-owner program-functions]}]
   {:internal-name (:internal-name class-spec)
    :binary-name (desc/binary-class-name (:jvm-name class-spec))
    :source-file (:source-file class-spec)
    :super-name (or (:java-super-class class-spec) "java/lang/Object")
    :interfaces (vec (concat (:interfaces class-spec)
                             (map (fn [k]
                                    (note-dispatch-key! k)
                                    (apply dispatch-interface-name k))
                                  (class-dispatch-keys class-spec))
                             (when (has-invariant-method? class-spec)
                               [invariant-interface])
                             (call-interfaces class-spec)
                             [carrier-interface]))
    :flags Opcodes/ACC_PUBLIC
    :fields (vec
             (concat
              [{:name "__outer__"
                :descriptor "Ljava/lang/Object;"
                :flags Opcodes/ACC_PUBLIC
                :jvm-type (ir/object-jvm-type "java/lang/Object")}
               ;; The object this one is a composition carrier of, one level
               ;; up (nil on an object inside no other). Set by set_outer. A
               ;; self-call walks these up to the outer object to find an
               ;; override on its own path (runtime/dispatch-path-call).
               {:name "__container__"
                :descriptor "Ljava/lang/Object;"
                :flags Opcodes/ACC_PUBLIC
                :jvm-type (ir/object-jvm-type "java/lang/Object")}
              ;; The state that created this object, so the emitted `equals`/
              ;; `hashCode` below can reach Nex semantics. Java hands those two
              ;; methods nothing but the receiver, yet answering them means
              ;; dispatching to a class's `equals`/`hash` override, whose lowered
              ;; form takes a NexReplState as its first argument. Set at the
              ;; `:new` site (see emit-expr! :new), which is the only place a
              ;; user object is constructed with state in scope.
               {:name "__state__"
                :descriptor (str "L" repl-state-internal-name ";")
                :flags Opcodes/ACC_PUBLIC
                :jvm-type (ir/object-jvm-type repl-state-internal-name)}]
             ;; Package-private (no ACC_PRIVATE), not private: a composition
             ;; field holds an ancestor object (_parent_Base, say), and a
             ;; class more than one inheritance level down needs to reach
             ;; through an INTERMEDIATE ancestor's own composition field to
             ;; get at a further-back one -- Grandchild.__ctor forwarding to
             ;; Parent.make(...) via Child's own `_parent_Base` field, not
             ;; just Child's immediate one. JVM `private` is only visible
             ;; within the exact declaring class, which an intermediate
             ;; ancestor never is from a further subclass's perspective, so
             ;; a 3-level (or deeper) generic inheritance chain crashed at
             ;; class-load time with IllegalAccessError. Every class the
             ;; compiler emits for one program shares one package (see
             ;; class-jvm-meta), so package-private is exactly the right
             ;; width: visible to every other class this program generates,
             ;; not part of any public API a real Java caller could see.
              (map (fn [{:keys [name jvm-type]}]
                     {:name name
                      :descriptor (desc/jvm-type->descriptor jvm-type)
                      :flags 0
                      :jvm-type jvm-type})
                   (:composition-fields class-spec))
              (map (fn [{:keys [name jvm-type]}]
                     {:name name
                      :descriptor (desc/jvm-type->descriptor jvm-type)
                      :flags 0
                      :jvm-type jvm-type})
                   (:runtime-type-fields class-spec))
              (map (fn [{:keys [name jvm-type nex-type]}]
                     {:name name
                      :descriptor (desc/jvm-type->descriptor jvm-type)
                      :flags Opcodes/ACC_PUBLIC
                      :jvm-type jvm-type
                      :nex-type nex-type})
                   (:fields class-spec))))
    :static-fields (vec
                    (concat
                     (mapv (fn [{:keys [name jvm-type]}]
                             {:name name
                              :descriptor (desc/jvm-type->descriptor jvm-type)
                              :flags (+ Opcodes/ACC_PUBLIC Opcodes/ACC_STATIC Opcodes/ACC_FINAL)
                              :jvm-type jvm-type})
                           (:constants class-spec))
                     ;; A Char field is a JVM int, as an Integer32 one is, so
                     ;; a field read by reflection could not tell them apart;
                     ;; this constant names the Char ones
                     ;; (nex.types.runtime/char-field?).
                     (when-let [names (seq (keep (fn [{:keys [name jvm-type]}]
                                                   (when (= :char jvm-type) name))
                                                 (:fields class-spec)))]
                       [{:name rt/char-fields-field
                         :descriptor "Ljava/lang/String;"
                         :flags (+ Opcodes/ACC_PUBLIC Opcodes/ACC_STATIC Opcodes/ACC_FINAL)
                         :jvm-type (ir/object-jvm-type "java/lang/String")
                         :value (str/join " " names)}])
                     ;; The names that say something only with the type the
                     ;; object is used as (runtime/part-way).
                     (when-let [names (seq (:ambiguous-names class-spec))]
                       [{:name rt/ambiguous-names-field
                         :descriptor "Ljava/lang/String;"
                         :flags (+ Opcodes/ACC_PUBLIC Opcodes/ACC_STATIC Opcodes/ACC_FINAL)
                         :jvm-type (ir/object-jvm-type "java/lang/String")
                         :value (str/join " " (sort (map (fn [[n arity]] (str n "/" arity)) names)))}])))
    :methods (vec
              (concat
               [{:name "<init>"
                 :descriptor "()V"
                 :flags Opcodes/ACC_PUBLIC
                 :kind :user-default-constructor
                 :owner (:internal-name class-spec)
                 :super-name (or (:java-super-class class-spec) "java/lang/Object")
                 :composition-fields (:composition-fields class-spec)
                 :runtime-type-fields (:runtime-type-fields class-spec)
                 :fields (:fields class-spec)}]
              ;; One further <init> overload per own constructor that
              ;; forwards real arguments into the Java superclass
              ;; constructor (see nex.lower/java-super-ctor-forward-spec) —
              ;; alongside, never instead of, the shared zero-arg one above,
              ;; which every other constructor (no super-args, or none at
              ;; all) still targets.
               (map (fn [{:keys [own-descriptor super-descriptor boxed-args]}]
                      {:name "<init>"
                       :descriptor own-descriptor
                       :flags Opcodes/ACC_PUBLIC
                       :kind :user-default-constructor
                       :owner (:internal-name class-spec)
                       :super-name (or (:java-super-class class-spec) "java/lang/Object")
                       :super-descriptor super-descriptor
                       :boxed-args boxed-args
                       :composition-fields (:composition-fields class-spec)
                       :runtime-type-fields (:runtime-type-fields class-spec)
                       :fields (:fields class-spec)})
                    (:java-super-ctor-forwards class-spec))
               [{:name "__container"
                 :descriptor "()Ljava/lang/Object;"
                 :flags Opcodes/ACC_PUBLIC
                 :kind :field-getter
                 :field "__container__"
                 :owner (:internal-name class-spec)}
                {:name "__outer"
                 :descriptor "()Ljava/lang/Object;"
                 :flags Opcodes/ACC_PUBLIC
                 :kind :field-getter
                 :field "__outer__"
                 :owner (:internal-name class-spec)}
                {:name "set_outer"
                 :descriptor "(Ljava/lang/Object;)V"
                 :flags Opcodes/ACC_PUBLIC
                 :kind :set-outer
                 :owner (:internal-name class-spec)
                 :composition-fields (:composition-fields class-spec)}
                {:name "<clinit>"
                 :descriptor "()V"
                 :flags (+ Opcodes/ACC_STATIC)
                 :kind :class-initializer
                 :owner (:internal-name class-spec)
                 :constants (:constants class-spec)
                 :classes-edn classes-edn
                 :imports-edn imports-edn
                 :program-owner program-owner
                 :program-functions program-functions}
               ;; Java's equality, delegating to Nex's. Set and Map are a
               ;; LinkedHashSet and a HashMap on this backend, so membership,
               ;; dedup and key lookup are decided by these two methods and
               ;; nothing else — without them a class's `equals`/`hash` override
               ;; is ignored the moment its instances go into a collection, and
               ;; `#{a, b}` keeps two objects the program considers one.
                {:name "equals"
                 :descriptor "(Ljava/lang/Object;)Z"
                 :flags Opcodes/ACC_PUBLIC
                 :kind :object-equals
                 :owner (:internal-name class-spec)}
                {:name "hashCode"
                 :descriptor "()I"
                 :flags Opcodes/ACC_PUBLIC
                 :kind :object-hash-code
                 :owner (:internal-name class-spec)}]
               (map (fn [fn-node]
                      {:name (:emitted-name fn-node)
                       :descriptor (repl-fn-method-descriptor)
                       :flags (+ Opcodes/ACC_PUBLIC)
                       :kind :instance-ctor-fn
                       :fn-node fn-node})
                    (:constructors class-spec))
               (keep (fn [fn-node]
                       (when-not (:deferred? fn-node)
                         {:name (:emitted-name fn-node)
                          :descriptor (repl-fn-method-descriptor)
                          ;; A stub forwarding an inherited routine is marked
                          ;; synthetic, so the runtime can tell it from a
                          ;; routine the class declares itself.
                          :flags (if (:inherited-stub? fn-node)
                                   (+ Opcodes/ACC_PUBLIC Opcodes/ACC_SYNTHETIC)
                                   Opcodes/ACC_PUBLIC)
                          :kind :instance-fn
                          :fn-node fn-node}))
                     (:methods class-spec))
               (map (fn [bridge]
                      {:name (:java-name bridge)
                       :descriptor (:descriptor bridge)
                       :flags Opcodes/ACC_PUBLIC
                       :kind :interface-bridge
                       :owner (:internal-name class-spec)
                       :bridge bridge})
                    (:java-bridge-methods class-spec))))}))

(defn launcher-class-spec
  [{:keys [internal-name binary-name source-file program-internal-name classes-edn imports-edn]}]
  {:internal-name internal-name
   :binary-name binary-name
   :source-file source-file
   :super-name "java/lang/Object"
   :interfaces []
   :flags Opcodes/ACC_PUBLIC
   :methods [{:name "<init>"
              :descriptor "()V"
              :flags Opcodes/ACC_PUBLIC
              :kind :default-constructor}
             {:name "main"
              :descriptor (launcher-main-method-descriptor)
              :flags (+ Opcodes/ACC_PUBLIC Opcodes/ACC_STATIC)
              :kind :launcher-main
              :program-internal-name program-internal-name
              :classes-edn classes-edn
              :imports-edn imports-edn}]})

(defn- emit-default-constructor!
  [^ClassWriter cw {:keys [name descriptor flags]}]
  (let [^MethodVisitor mv (.visitMethod cw flags name descriptor nil nil)]
    (.visitCode mv)
    (.visitVarInsn mv Opcodes/ALOAD 0)
    (.visitMethodInsn mv Opcodes/INVOKESPECIAL "java/lang/Object" "<init>" "()V" false)
    (.visitInsn mv Opcodes/RETURN)
    (.visitMaxs mv 0 0)
    (.visitEnd mv)))

(defn- emit-local-variable-table!
  [^MethodVisitor mv start-label end-label locals local-ranges]
  (doseq [{:keys [name slot jvm-type descriptor]} locals
          :when (and name (some? slot) (or descriptor jvm-type))]
    (.visitLocalVariable mv
                         ^String (str name)
                         ^String (or descriptor
                                     ;; A sized local is a JVM int, whatever
                                     ;; its field width.
                                     (if (ir/sized-jvm-type? jvm-type)
                                       "I"
                                       (desc/jvm-type->descriptor jvm-type)))
                         nil
                         (or (get-in local-ranges [slot :start]) start-label)
                         (or (get-in local-ranges [slot :end]) end-label)
                         (int slot))))

(defn- mark-local-debug-before!
  [^MethodVisitor mv slot]
  (when *local-debug-ranges*
    (when-not (get @*local-debug-ranges* slot)
      (let [label (Label.)]
        (.visitLabel mv label)
        (swap! *local-debug-ranges* assoc slot {:start label :end label})))))

(defn- mark-local-debug-after!
  [^MethodVisitor mv slot]
  (when *local-debug-ranges*
    (when (get @*local-debug-ranges* slot)
      (let [label (Label.)]
        (.visitLabel mv label)
        (swap! *local-debug-ranges* assoc-in [slot :end] label)))))

(defn- emit-launcher-main!
  [^ClassWriter cw {:keys [name descriptor flags program-internal-name classes-edn imports-edn]}]
  (let [^MethodVisitor mv (.visitMethod cw flags name descriptor nil nil)]
    (.visitCode mv)
    (let [start-label (Label.)
          end-label (Label.)]
      (.visitLabel mv start-label)
      (.visitLdcInsn mv "clojure.core")
      (.visitLdcInsn mv "require")
      (.visitMethodInsn mv
                        Opcodes/INVOKESTATIC
                        rt-internal-name
                        "var"
                        "(Ljava/lang/String;Ljava/lang/String;)Lclojure/lang/Var;"
                        false)
      (.visitLdcInsn mv "nex.compiler.jvm.runtime")
      (.visitMethodInsn mv
                        Opcodes/INVOKESTATIC
                        "clojure/lang/Symbol"
                        "intern"
                        "(Ljava/lang/String;)Lclojure/lang/Symbol;"
                        false)
      (.visitMethodInsn mv
                        Opcodes/INVOKEVIRTUAL
                        var-internal-name
                        "invoke"
                        "(Ljava/lang/Object;)Ljava/lang/Object;"
                        false)
      (.visitInsn mv Opcodes/POP)

      ;; Record the program's own argv before anything else runs, so
      ;; Process.command_line() sees it — the reflective in-process caller
      ;; (nex.eval/run-compiled) sets the same value again redundantly, but
      ;; a jar run directly (`java -jar foo.jar arg1 arg2`, no nex.eval in
      ;; the picture) depends on this call to see its args at all.
      (emit-runtime-call! mv "set-program-args!"
                          [(fn [] (.visitVarInsn mv Opcodes/ALOAD 0))])
      (.visitInsn mv Opcodes/POP)

      ;; Keep the failures of tasks nothing awaits, for end-program! below.
      (emit-runtime-call! mv "start-program!" [])
      (.visitInsn mv Opcodes/POP)

      (emit-runtime-call! mv "make-repl-state" [])
      (.visitTypeInsn mv Opcodes/CHECKCAST repl-state-internal-name)
      (.visitVarInsn mv Opcodes/ASTORE 1)

      (emit-runtime-call! mv "bootstrap-compiled-state!"
                          [(fn [] (.visitVarInsn mv Opcodes/ALOAD 1))
                           (fn [] (emit-string-constant! mv classes-edn))
                           (fn [] (emit-string-constant! mv imports-edn))])
      (.visitInsn mv Opcodes/POP)

      (emit-runtime-call! mv "state-set-immediate-output!"
                          [(fn [] (.visitVarInsn mv Opcodes/ALOAD 1))
                           (fn []
                             (.visitInsn mv Opcodes/ICONST_1)
                             (.visitMethodInsn mv Opcodes/INVOKESTATIC
                                               "java/lang/Boolean" "valueOf"
                                               "(Z)Ljava/lang/Boolean;" false))])
      (.visitInsn mv Opcodes/POP)

      (.visitVarInsn mv Opcodes/ALOAD 1)
      (.visitMethodInsn mv
                        Opcodes/INVOKESTATIC
                        program-internal-name
                        "eval"
                        (eval-method-descriptor)
                        false)
      (.visitInsn mv Opcodes/POP)

      (emit-runtime-call! mv "print-state-output!"
                          [(fn [] (.visitVarInsn mv Opcodes/ALOAD 1))])
      (.visitInsn mv Opcodes/POP)

      (emit-runtime-call! mv "end-program!" [])
      (.visitInsn mv Opcodes/POP)
      (.visitLabel mv end-label)
      (emit-local-variable-table! mv start-label end-label
                                  [{:name "args"
                                    :slot 0
                                    :descriptor "[Ljava/lang/String;"}
                                   {:name "state"
                                    :slot 1
                                    :jvm-type (ir/object-jvm-type repl-state-internal-name)}]
                                  {})
      (.visitInsn mv Opcodes/RETURN)
      (.visitMaxs mv 0 0)
      (.visitEnd mv))))

(defn- emit-user-default-constructor!
  "The ordinary case (super-descriptor/boxed-args absent) is the shared,
   zero-arg <init> every compiled class gets: it calls the Java superclass's
   own no-arg constructor unconditionally, which the typechecker guarantees
   exists whenever no Nex constructor explicitly forwards real arguments
   into it (nex.typechecker/check-java-super-constructor-call). A
   constructor that DOES forward real arguments gets its own dedicated
   <init> overload instead (see nex.lower/java-super-ctor-forward-spec and
   lower-user-create) — DESCRIPTOR is then that constructor's own real
   parameter types, BOXED-ARGS (already-lowered nex.ir/java-arg-box-node
   values, each knowing its own param slot) are pushed before the
   INVOKESPECIAL, and SUPER-DESCRIPTOR is the resolved Java constructor's
   real descriptor instead of the plain \"()V\". Everything else — field
   defaults, composition fields, the set_outer bootstrap below — is
   identical either way."
  [^ClassWriter cw {:keys [name descriptor flags fields composition-fields runtime-type-fields owner super-name
                           super-descriptor boxed-args]}]
  (let [^MethodVisitor mv (.visitMethod cw flags name descriptor nil nil)]
    (.visitCode mv)
    (.visitVarInsn mv Opcodes/ALOAD 0)
    (doseq [arg boxed-args]
      (emit-expr! mv arg 0))
    (.visitMethodInsn mv Opcodes/INVOKESPECIAL super-name "<init>" (or super-descriptor "()V") false)
    (doseq [{:keys [name jvm-type]} composition-fields]
      (.visitVarInsn mv Opcodes/ALOAD 0)
      (.visitTypeInsn mv Opcodes/NEW (second jvm-type))
      (.visitInsn mv Opcodes/DUP)
      (.visitMethodInsn mv Opcodes/INVOKESPECIAL (second jvm-type) "<init>" "()V" false)
      (.visitFieldInsn mv
                       Opcodes/PUTFIELD
                       owner
                       name
                       (desc/jvm-type->descriptor jvm-type)))
    (doseq [{:keys [name jvm-type nex-type]} (concat runtime-type-fields fields)]
      (.visitVarInsn mv Opcodes/ALOAD 0)
      (cond
        ;; A detachable field (`?Array[...]`/`?Map[...]`/`?Set[...]`) defaults
        ;; to nil like any other detachable reference type, not to an empty
        ;; collection — matches get-default-field-value in the interpreter
        ;; and the analogous :detachable check in lower.clj's result-init-stmt.
        (and (map? nex-type) (:detachable nex-type))
        (.visitInsn mv Opcodes/ACONST_NULL)

        (= (ir/object-jvm-type "java/util/ArrayList") jvm-type)
        (do
          (.visitTypeInsn mv Opcodes/NEW arraylist-internal-name)
          (.visitInsn mv Opcodes/DUP)
          (.visitMethodInsn mv Opcodes/INVOKESPECIAL arraylist-internal-name "<init>" "()V" false))

        (= (ir/object-jvm-type "java/util/HashMap") jvm-type)
        (do
          (.visitTypeInsn mv Opcodes/NEW linkedhashmap-internal-name)
          (.visitInsn mv Opcodes/DUP)
          (.visitMethodInsn mv Opcodes/INVOKESPECIAL linkedhashmap-internal-name "<init>" "()V" false))

        (= (ir/object-jvm-type "java/util/LinkedHashSet") jvm-type)
        (do
          (.visitTypeInsn mv Opcodes/NEW linkedhashset-internal-name)
          (.visitInsn mv Opcodes/DUP)
          (.visitMethodInsn mv Opcodes/INVOKESPECIAL linkedhashset-internal-name "<init>" "()V" false))

        (= "String" nex-type)
        (.visitLdcInsn mv "")

        ;; A Byte, Integer16 or Integer32 field is a JVM byte/short/int.
        (ir/sized-jvm-type? jvm-type)
        (.visitInsn mv Opcodes/ICONST_0)

        :else
        (emit-const! mv {:value (class-default-value jvm-type) :jvm-type jvm-type}))
      (.visitFieldInsn mv
                       Opcodes/PUTFIELD
                       owner
                       name
                       (desc/jvm-type->descriptor jvm-type)))
    ;; Bootstrap __outer__ (see emit-set-outer-method!) to this, recursively
    ;; through every composition field, however deeply nested.
    (.visitVarInsn mv Opcodes/ALOAD 0)
    (.visitVarInsn mv Opcodes/ALOAD 0)
    (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL owner "set_outer" "(Ljava/lang/Object;)V" false)
    (.visitInsn mv Opcodes/RETURN)
    (.visitMaxs mv 0 0)
    (.visitEnd mv)))

(defn- emit-set-outer-method!
  "Sets `__outer__` (this class's self-reference for dynamic self-call
   dispatch — see the `method-def` branch of `nex.lower/lower-target-call`
   that reads it) to OUTER, then recurses into every composition field with
   the same OUTER value.

   `emit-user-default-constructor!` bootstraps this with `outer = this` once
   an object's own composition-field tree is fully built. A one-shot,
   depth-one `parent.__outer__ = this` at construction time (the previous
   approach) is wrong past a single level of composition: when a class with
   its own composition fields (e.g. `Circle2`, composed from `Shape`) is
   itself constructed as *another* class's composition field (e.g. inside
   `Circle3`), `Circle2`'s own `<init>` runs first and points its `Shape`
   field's `__outer__` at the nested `Circle2` instance, not at the true
   outermost `Circle3` object — so a self-call inside a method inherited
   from `Shape` (e.g. `describe()` calling `area()`) resolves against
   `Circle2`, which may not implement it either, instead of `Circle3`'s
   actual override. Recursing here — an ordinary virtual method call chain,
   not something baked in at construction time — self-corrects to the same
   OUTER value no matter how many composition levels deep it runs, the same
   way `Circle3`'s own construction now overwrites whatever `Circle2`'s
   already-finished `<init>` set."
  [^ClassWriter cw {:keys [owner composition-fields]}]
  (let [^MethodVisitor mv (.visitMethod cw Opcodes/ACC_PUBLIC "set_outer" "(Ljava/lang/Object;)V" nil nil)]
    (.visitCode mv)
    (.visitVarInsn mv Opcodes/ALOAD 0)
    (.visitVarInsn mv Opcodes/ALOAD 1)
    (.visitFieldInsn mv Opcodes/PUTFIELD owner "__outer__" "Ljava/lang/Object;")
    (doseq [{:keys [name jvm-type]} composition-fields]
      (.visitVarInsn mv Opcodes/ALOAD 0)
      (.visitFieldInsn mv Opcodes/GETFIELD owner name (desc/jvm-type->descriptor jvm-type))
      (.visitVarInsn mv Opcodes/ALOAD 1)
      (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL (second jvm-type) "set_outer" "(Ljava/lang/Object;)V" false)
      ;; child.__container__ = this
      (.visitVarInsn mv Opcodes/ALOAD 0)
      (.visitFieldInsn mv Opcodes/GETFIELD owner name (desc/jvm-type->descriptor jvm-type))
      (.visitVarInsn mv Opcodes/ALOAD 0)
      (.visitFieldInsn mv Opcodes/PUTFIELD (second jvm-type) "__container__" "Ljava/lang/Object;"))
    (.visitInsn mv Opcodes/RETURN)
    (.visitMaxs mv 0 0)
    (.visitEnd mv)))

(declare emit-sized-box! emit-sized-unbox!)

(declare emit-char-box! emit-char-unbox!)

(defn- emit-box!
  [^MethodVisitor mv jvm-type]
  (when (ir/sized-jvm-type? jvm-type)
    (emit-sized-box! mv jvm-type))
  (when (= :char jvm-type)
    (emit-char-box! mv))
  (when-let [owner (desc/boxing-owner jvm-type)]
    (.visitMethodInsn mv
                      Opcodes/INVOKESTATIC
                      owner
                      "valueOf"
                      (desc/boxing-descriptor jvm-type)
                      false)))

(defn- emit-unbox-or-cast!
  [^MethodVisitor mv jvm-type]
  (cond
    (= :void jvm-type)
    nil

    (ir/sized-jvm-type? jvm-type)
    (emit-sized-unbox! mv jvm-type)

    (= :char jvm-type)
    (emit-char-unbox! mv)

    (= :int jvm-type)
    (do
      (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/Number")
      (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL "java/lang/Number" "intValue" "()I" false))

    (= :long jvm-type)
    (do
      (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/Number")
      (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL "java/lang/Number" "longValue" "()J" false))

    (= :double jvm-type)
    (do
      (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/Number")
      (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL "java/lang/Number" "doubleValue" "()D" false))

    (contains? ir/primitive-jvm-types jvm-type)
    (let [{:keys [owner name descriptor]} (desc/unboxing-method jvm-type)]
      (.visitTypeInsn mv Opcodes/CHECKCAST owner)
      (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL owner name descriptor false))

    (and (ir/object-jvm-type? jvm-type)
         (not= (ir/object-jvm-type "java/lang/Object") jvm-type))
    (.visitTypeInsn mv Opcodes/CHECKCAST (second jvm-type))

    :else
    nil))

(defn- emit-unbox-or-cast-to-collection!
  "Like emit-unbox-or-cast!, but for a HashMap/LinkedHashSet target type,
   converts a portable (tagged) value to the compiled backend's native shape
   before the cast — needed wherever a value crosses from a backend-agnostic
   helper (most commonly a builtin free function like json_parse, whose
   static Nex type is Any) into a declared Map/Set-typed local/field/param;
   nothing upstream of that boundary could have known to convert it already.

   NOT the same as unconditionally patching emit-unbox-or-cast! itself: that
   function also runs on every ordinary re-read of an *already*-Map/Set-typed
   value (a plain local/field load, a method-call target) — re-converting
   those replaces the live HashMap/LinkedHashSet reference with a fresh copy
   on every read, silently breaking a subsequent `.put`/`.add` (it mutates the
   throwaway copy, never the value actually stored in the local/field/global).
   This wrapper is only reached from emit-stack-coerce!'s from/to-type-differ
   branch, which by construction never fires when the value is already the
   declared type (an equal-type coercion short-circuits before it)."
  [^MethodVisitor mv jvm-type]
  (if (and (ir/object-jvm-type? jvm-type)
           (#{hashmap-internal-name linkedhashset-internal-name} (second jvm-type)))
    (do
      (emit-runtime-invoke-1! mv "portable-value->compiled")
      (.visitTypeInsn mv Opcodes/CHECKCAST (second jvm-type)))
    (emit-unbox-or-cast! mv jvm-type)))

(defn- emit-const!
  [^MethodVisitor mv {:keys [value jvm-type]}]
  (cond
    (nil? value)
    (.visitInsn mv Opcodes/ACONST_NULL)

    (= :int jvm-type)
    (.visitLdcInsn mv (int value))

    ;; A Byte, Integer16 or Integer32 constant: a JVM int (a Byte literal's
    ;; value is a Short).
    (ir/sized-jvm-type? jvm-type)
    (.visitLdcInsn mv (int (long value)))

    (= :long jvm-type)
    (.visitLdcInsn mv (long value))

    (= :double jvm-type)
    (.visitLdcInsn mv (double value))

    (= :boolean jvm-type)
    (.visitInsn mv (if value Opcodes/ICONST_1 Opcodes/ICONST_0))

    (= :char jvm-type)
    (.visitLdcInsn mv (int value))

    ;; A String constant. One holding a character outside the BMP is a
    ;; NexWideString, made once per class from its text by a dynamic
    ;; constant (see nex.types.runtime "Strings").
    (string? value)
    (if (wide-text? value)
      (emit-wide-string-const! mv value)
      (.visitLdcInsn mv ^String value))

    ;; A Nex Byte constant (a java.lang.Short holding 0..255).
    (and (instance? Short value) (= (ir/object-jvm-type "java/lang/Short") jvm-type))
    (emit-short-const! mv value)

    :else
    (throw (ex-info "Unsupported constant emission"
                    {:value value :jvm-type jvm-type}))))

(defn- local-load-op
  [jvm-type]
  (cond
    (#{:int :boolean :char :u8 :i16 :i32} jvm-type) Opcodes/ILOAD
    (= :long jvm-type) Opcodes/LLOAD
    (= :double jvm-type) Opcodes/DLOAD
    (ir/object-jvm-type? jvm-type) Opcodes/ALOAD
    :else (throw (ex-info "Unsupported local load type"
                          {:jvm-type jvm-type}))))

(defn- emit-stack-coerce!
  [^MethodVisitor mv from-jvm-type to-jvm-type]
  (cond
    (= from-jvm-type to-jvm-type)
    nil

    ;; A Byte, Integer16 or Integer32 is a JVM int: widened to a long for
    ;; arithmetic, and the same int as a plain JVM int (a Java interop int).
    (and (ir/sized-jvm-type? from-jvm-type) (= :long to-jvm-type))
    (.visitInsn mv Opcodes/I2L)

    (and (ir/sized-jvm-type? from-jvm-type) (= :int to-jvm-type))
    nil

    (and (ir/sized-jvm-type? to-jvm-type) (#{:long :int} from-jvm-type))
    (throw (ex-info "A sized integer is made from an Integer only by a checked conversion"
                    {:from-jvm-type from-jvm-type :to-jvm-type to-jvm-type}))

    (and (= :int from-jvm-type) (= :long to-jvm-type))
    (.visitInsn mv Opcodes/I2L)

    ;; Narrowing a 64-bit Nex Integer down to a 32-bit int — used at Java
    ;; collection boundaries (ArrayList.get(int), etc.) that take int indices.
    (and (= :long from-jvm-type) (= :int to-jvm-type))
    (.visitInsn mv Opcodes/L2I)

    (and (= :int from-jvm-type) (= :double to-jvm-type))
    (.visitInsn mv Opcodes/I2D)

    (and (= :long from-jvm-type) (= :double to-jvm-type))
    (.visitInsn mv Opcodes/L2D)

    (and (contains? ir/primitive-jvm-types from-jvm-type)
         (ir/object-jvm-type? to-jvm-type))
    (emit-box! mv from-jvm-type)

    (and (ir/object-jvm-type? from-jvm-type)
         (contains? ir/primitive-jvm-types to-jvm-type))
    (emit-unbox-or-cast! mv to-jvm-type)

    ;; Reached only when from/to differ (the equal-type clause above already
    ;; excludes a value re-read at its own already-known type), so this is
    ;; always a genuine type-changing coercion — the boundary
    ;; emit-unbox-or-cast-to-collection! guards against a portable-vs-native
    ;; Map/Set mismatch for.
    (and (ir/object-jvm-type? from-jvm-type)
         (ir/object-jvm-type? to-jvm-type))
    (emit-unbox-or-cast-to-collection! mv to-jvm-type)

    :else
    (throw (ex-info "Unsupported JVM stack coercion"
                    {:from-jvm-type from-jvm-type
                     :to-jvm-type to-jvm-type}))))


(defn- emit-value-coerce!
  "emit-stack-coerce!, except that between two object types it only casts,
   as emit-unbox-or-cast! does. For moving a value that is already what its
   Nex type says between a call's arguments or result and a method's locals
   (a typed method's parameters and result, see emit-typed-routine-methods!):
   emit-stack-coerce! converts a value going to a Map- or Set-typed slot to
   the compiled representation, which copies it, so an update made through
   the copy would be lost to the caller."
  [^MethodVisitor mv from-jvm-type to-jvm-type]
  (cond
    (= from-jvm-type to-jvm-type) nil
    (and (ir/object-jvm-type? from-jvm-type) (ir/object-jvm-type? to-jvm-type))
    (emit-unbox-or-cast! mv to-jvm-type)
    :else (emit-stack-coerce! mv from-jvm-type to-jvm-type)))
(defn- emit-as-int!
  "Emit `expr` and narrow its result to a 32-bit int, inserting L2I when it is a
   64-bit Nex Integer (:long). Used for the JVM int positions: collection indices,
   shift amounts, and the 32-bit bitwise island (the interpreter masks bitwise ops
   to int32, so the compiler matches by computing them in int and widening back)."
  [^MethodVisitor mv expr state-slot]
  (emit-stack-coerce! mv (emit-expr! mv expr state-slot) :int))

(defn- numeric-promotion-jvm-type
  [left-jvm-type right-jvm-type]
  (cond
    (= left-jvm-type right-jvm-type) left-jvm-type
    (or (= :double left-jvm-type) (= :double right-jvm-type)) :double
    (or (= :long left-jvm-type) (= :long right-jvm-type)) :long
    (and (= :int left-jvm-type) (= :int right-jvm-type)) :int
    :else nil))

(defn- local-store-op
  [jvm-type]
  (cond
    (#{:int :boolean :char :u8 :i16 :i32} jvm-type) Opcodes/ISTORE
    (= :long jvm-type) Opcodes/LSTORE
    (= :double jvm-type) Opcodes/DSTORE
    (ir/object-jvm-type? jvm-type) Opcodes/ASTORE
    :else (throw (ex-info "Unsupported local store type"
                          {:jvm-type jvm-type}))))

(defn- binary-opcode
  ([operator jvm-type] (binary-opcode operator jvm-type nil))
  ([operator jvm-type expr]
   (case [operator jvm-type]
     [:add :int] Opcodes/IADD
     [:sub :int] Opcodes/ISUB
     [:mul :int] Opcodes/IMUL
     [:div :int] Opcodes/IDIV
     [:mod :int] Opcodes/IREM
     [:bit-shl :int] Opcodes/ISHL
     [:bit-shr :int] Opcodes/ISHR
     [:bit-ushr :int] Opcodes/IUSHR
     [:bit-and :int] Opcodes/IAND
     [:bit-or :int] Opcodes/IOR
     [:bit-xor :int] Opcodes/IXOR

     [:add :long] Opcodes/LADD
     [:sub :long] Opcodes/LSUB
     [:mul :long] Opcodes/LMUL
     [:div :long] Opcodes/LDIV
     [:mod :long] Opcodes/LREM

     [:add :double] Opcodes/DADD
     [:sub :double] Opcodes/DSUB
     [:mul :double] Opcodes/DMUL
     [:div :double] Opcodes/DDIV
     [:mod :double] Opcodes/DREM

     (throw (ex-info "Unsupported binary opcode emission"
                     {:operator operator :jvm-type jvm-type :expr expr})))))

(defn- unary-opcode
  [operator jvm-type]
  (case [operator jvm-type]
    [:neg :int] Opcodes/INEG
    [:neg :long] Opcodes/LNEG
    [:neg :double] Opcodes/DNEG
    [:bit-not :int] Opcodes/ICONST_M1
    nil))

(defn- emit-checked-long-binary!
  "Emit a checked 64-bit add/sub/mul via java.lang.Math.*Exact so the compiled
   code raises ArithmeticException on overflow exactly as the interpreter (and
   Clojure's checked arithmetic) does, instead of silently wrapping with
   LADD/LSUB/LMUL. Returns true when it emitted the op, nil otherwise — callers
   fall back to the raw opcode for non-long types and for div/mod/neg.
   (Integer division by zero is still surfaced by LDIV/LREM; the Long.MIN_VALUE/-1
   wraparound is left as-is to match the interpreter, which also wraps there.)"
  [^MethodVisitor mv operator jvm-type]
  (when (= :long jvm-type)
    (when-let [method (case operator
                        :add "addExact"
                        :sub "subtractExact"
                        :mul "multiplyExact"
                        nil)]
      (.visitMethodInsn mv Opcodes/INVOKESTATIC "java/lang/Math" method "(JJ)J" false)
      true)))

(defn- compare-branch-opcode
  [operator jvm-type]
  (case [operator jvm-type]
    [:gt :int] Opcodes/IF_ICMPGT
    [:gte :int] Opcodes/IF_ICMPGE
    [:lt :int] Opcodes/IF_ICMPLT
    [:lte :int] Opcodes/IF_ICMPLE
    [:eq :int] Opcodes/IF_ICMPEQ
    [:neq :int] Opcodes/IF_ICMPNE

    [:gt :boolean] Opcodes/IF_ICMPGT
    [:gte :boolean] Opcodes/IF_ICMPGE
    [:lt :boolean] Opcodes/IF_ICMPLT
    [:lte :boolean] Opcodes/IF_ICMPLE
    [:eq :boolean] Opcodes/IF_ICMPEQ
    [:neq :boolean] Opcodes/IF_ICMPNE

    [:gt :char] Opcodes/IF_ICMPGT
    [:gte :char] Opcodes/IF_ICMPGE
    [:lt :char] Opcodes/IF_ICMPLT
    [:lte :char] Opcodes/IF_ICMPLE
    [:eq :char] Opcodes/IF_ICMPEQ
    [:neq :char] Opcodes/IF_ICMPNE

    [:eq [:object "java/lang/Object"]] Opcodes/IF_ACMPEQ
    [:neq [:object "java/lang/Object"]] Opcodes/IF_ACMPNE

    nil))

(defn- emit-numeric-compare!
  [^MethodVisitor mv operator jvm-type]
  (let [true-label (Label.)
        end-label (Label.)
        branch-op (compare-branch-opcode operator jvm-type)]
    (.visitJumpInsn mv branch-op true-label)
    (.visitInsn mv Opcodes/ICONST_0)
    (.visitJumpInsn mv Opcodes/GOTO end-label)
    (.visitLabel mv true-label)
    (.visitInsn mv Opcodes/ICONST_1)
    (.visitLabel mv end-label)))

(defn- emit-long-or-double-compare!
  [^MethodVisitor mv operator jvm-type]
  (let [true-label (Label.)
        end-label (Label.)
        branch-op (case operator
                    :gt Opcodes/IFGT
                    :gte Opcodes/IFGE
                    :lt Opcodes/IFLT
                    :lte Opcodes/IFLE
                    :eq Opcodes/IFEQ
                    :neq Opcodes/IFNE
                    (throw (ex-info "Unsupported compare operator"
                                    {:operator operator :jvm-type jvm-type})))]
    ;; NaN handling (spec §B.3): DCMPG pushes +1 on NaN so `<`/`<=` fall to
    ;; false; DCMPL pushes -1 so `>`/`>=` do — the same split javac emits.
    (.visitInsn mv (cond
                     (= :long jvm-type) Opcodes/LCMP
                     (#{:lt :lte} operator) Opcodes/DCMPG
                     :else Opcodes/DCMPL))
    (.visitJumpInsn mv branch-op true-label)
    (.visitInsn mv Opcodes/ICONST_0)
    (.visitJumpInsn mv Opcodes/GOTO end-label)
    (.visitLabel mv true-label)
    (.visitInsn mv Opcodes/ICONST_1)
    (.visitLabel mv end-label)))

(defn- emit-object-compare!
  [^MethodVisitor mv operator]
  (let [true-label (Label.)
        end-label (Label.)
        branch-op (compare-branch-opcode operator (ir/object-jvm-type "java/lang/Object"))]
    (.visitJumpInsn mv branch-op true-label)
    (.visitInsn mv Opcodes/ICONST_0)
    (.visitJumpInsn mv Opcodes/GOTO end-label)
    (.visitLabel mv true-label)
    (.visitInsn mv Opcodes/ICONST_1)
    (.visitLabel mv end-label)))

(declare emit-binary!)
(declare emit-compare!)
(declare emit-stmt!)
(declare emit-expr-java-arg-box!)
(declare emit-boxed-expr!)
(declare emit-boxed-arg-array!)

(def ^:private constant-bootstraps-invoke
  "java.lang.invoke.ConstantBootstraps/invoke: computes a dynamic constant by
   calling a method handle, so no bootstrap method of our own is needed."
  (org.objectweb.asm.Handle. Opcodes/H_INVOKESTATIC
                             "java/lang/invoke/ConstantBootstraps"
                             "invoke"
                             (str "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;"
                                  "Ljava/lang/invoke/MethodHandle;[Ljava/lang/Object;)Ljava/lang/Object;")
                             false))

(def ^:private rt-var-handle
  (org.objectweb.asm.Handle. Opcodes/H_INVOKESTATIC
                             rt-internal-name
                             "var"
                             "(Ljava/lang/String;Ljava/lang/String;)Lclojure/lang/Var;"
                             false))

(defn- emit-runtime-var!
  "Push the Var of runtime function FN-NAME. Loaded as a dynamic constant
   (`RT.var(ns, name)` run once, on first use, then cached by the JVM in the
   class's constant pool), not by calling RT.var on every call: that interns
   a symbol and looks up the namespace each time, and every runtime helper
   call goes through here."
  [^MethodVisitor mv fn-name]
  (.visitLdcInsn mv (org.objectweb.asm.ConstantDynamic.
                     "nexvar"
                     "Lclojure/lang/Var;"
                     constant-bootstraps-invoke
                     (object-array [rt-var-handle "nex.compiler.jvm.runtime" fn-name]))))

;; ---------------------------------------------------------------------------
;; Byte, Integer16 and Integer32 values. On the compiled backend a Byte is a
;; java.lang.Short and an Integer16 / Integer32 a wrapper object (see
;; nex.types.runtime), so arithmetic needs the value unwrapped to a long, and
;; a result wrapped again. Both go through the runtime's primitive-typed
;; functions (sized-long, long->byte, ...) by Clojure's IFn$OL / IFn$LO
;; interfaces: no Long is boxed, and the JIT can inline the call.

(def ^:private short-jvm-type (ir/object-jvm-type "java/lang/Short"))

(def ^:private sized-wrap-fns
  "Sized type -> the runtime function making one from a long, range-checked."
  {"Byte" "long->byte" "Integer16" "long->int16" "Integer32" "long->int32"})

(def ^:private sized-widths {"Byte" 8 "Integer16" 16 "Integer32" 32})

(def ^:private ifn-invoke-1-handle
  (org.objectweb.asm.Handle. Opcodes/H_INVOKEINTERFACE "clojure/lang/IFn" "invoke"
                             "(Ljava/lang/Object;)Ljava/lang/Object;" true))

(defn- emit-sized-const!
  "Push the NEX-TYPE (Byte, Integer16 or Integer32) value N as a dynamic
   constant: made once, by the runtime's own conversion, then kept by the
   JVM, rather than built again each time the code runs."
  [^MethodVisitor mv nex-type n]
  (.visitLdcInsn mv (org.objectweb.asm.ConstantDynamic.
                     "nexsized"
                     "Ljava/lang/Object;"
                     constant-bootstraps-invoke
                     (object-array [ifn-invoke-1-handle
                                    (org.objectweb.asm.ConstantDynamic.
                                     "nexvar"
                                     "Lclojure/lang/Var;"
                                     constant-bootstraps-invoke
                                     (object-array [rt-var-handle "nex.compiler.jvm.runtime"
                                                    (get sized-wrap-fns nex-type)]))
                                    (Long/valueOf (long n))])))
  (when (= "Byte" nex-type)
    (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/Short")))

(defn- emit-wide-string-const!
  "Push the Nex String of the text S, which holds a character outside the
   BMP, as a dynamic constant: the runtime's NexWideString of it, made once
   and then kept by the JVM."
  [^MethodVisitor mv ^String s]
  (.visitLdcInsn mv (org.objectweb.asm.ConstantDynamic.
                     "nexwidestr"
                     "Ljava/lang/Object;"
                     constant-bootstraps-invoke
                     (object-array [ifn-invoke-1-handle
                                    (org.objectweb.asm.ConstantDynamic.
                                     "nexvar"
                                     "Lclojure/lang/Var;"
                                     constant-bootstraps-invoke
                                     (object-array [rt-var-handle "nex.compiler.jvm.runtime"
                                                    "make-nex-string"]))
                                    s]))))

(def ^:private var-get-raw-root-handle
  (org.objectweb.asm.Handle. Opcodes/H_INVOKEVIRTUAL var-internal-name "getRawRoot"
                             "()Ljava/lang/Object;" false))

(defn- emit-prim-fn!
  "Push runtime function FN-NAME, cast to Clojure primitive interface IFACE.
   The function itself, not its Var, is the dynamic constant, so the JIT
   sees one fixed target and can inline the call."
  [^MethodVisitor mv fn-name iface]
  (.visitLdcInsn mv (org.objectweb.asm.ConstantDynamic.
                     "nexfn"
                     "Ljava/lang/Object;"
                     constant-bootstraps-invoke
                     (object-array [var-get-raw-root-handle
                                    (org.objectweb.asm.ConstantDynamic.
                                     "nexvar"
                                     "Lclojure/lang/Var;"
                                     constant-bootstraps-invoke
                                     (object-array [rt-var-handle "nex.compiler.jvm.runtime" fn-name]))])))
  (.visitTypeInsn mv Opcodes/CHECKCAST iface))

(defn- emit-char-box!
  "Replace the Char code point on the stack (a JVM int, IR :char) with its
   runtime value, a NexChar."
  [^MethodVisitor mv]
  (.visitInsn mv Opcodes/I2L)
  (emit-prim-fn! mv "make-char" "clojure/lang/IFn$LO")
  (.visitInsn mv Opcodes/DUP_X2)
  (.visitInsn mv Opcodes/POP)
  (.visitMethodInsn mv Opcodes/INVOKEINTERFACE "clojure/lang/IFn$LO" "invokePrim"
                    "(J)Ljava/lang/Object;" true))

(defn- emit-char-unbox!
  "Replace the NexChar on the stack with its code point, a JVM int."
  [^MethodVisitor mv]
  (emit-prim-fn! mv "char-code" "clojure/lang/IFn$OL")
  (.visitInsn mv Opcodes/SWAP)
  (.visitMethodInsn mv Opcodes/INVOKEINTERFACE "clojure/lang/IFn$OL" "invokePrim"
                    "(Ljava/lang/Object;)J" true)
  (.visitInsn mv Opcodes/L2I))

(def ^:private sized-jvm-type-of
  "Sized type name -> its IR JVM type (ir/sized-jvm-types)."
  {"Byte" :u8 "Integer16" :i16 "Integer32" :i32})

(def ^:private sized-nex-type-of
  (into {} (map (fn [[k v]] [v k])) sized-jvm-type-of))

(defn- emit-sized-unwrap!
  "Replace the Byte, Integer16 or Integer32 value on the stack, of JVM type
   FROM, with its value as a long: a sized JVM int widened, or a boxed one
   (a Short or a wrapper, from `Any`, a generic or a collection) unwrapped."
  [^MethodVisitor mv from]
  (cond
    (= :long from) nil

    (#{:int :u8 :i16 :i32} from)
    (.visitInsn mv Opcodes/I2L)

    (= short-jvm-type from)
    (do (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL "java/lang/Short" "shortValue" "()S" false)
        (.visitInsn mv Opcodes/I2L))

    :else
    (do (emit-prim-fn! mv "sized-long" "clojure/lang/IFn$OL")
        (.visitInsn mv Opcodes/SWAP)
        (.visitMethodInsn mv Opcodes/INVOKEINTERFACE "clojure/lang/IFn$OL" "invokePrim"
                          "(Ljava/lang/Object;)J" true))))

(def ^:private sized-check-fns
  "Sized type name -> the runtime function returning a long unchanged when it
   is in the type's range, raising the conversion's error otherwise."
  {"Byte" "check-byte" "Integer16" "check-int16" "Integer32" "check-int32"})

(defn- emit-sized-wrap!
  "Replace the long on the stack with the NEX-TYPE (Byte, Integer16 or
   Integer32) value holding it, a JVM int, raising as the runtime's
   conversion does when out of range. Returns the result's JVM type."
  [^MethodVisitor mv nex-type]
  (emit-prim-fn! mv (get sized-check-fns nex-type) "clojure/lang/IFn$LL")
  (.visitInsn mv Opcodes/DUP_X2)
  (.visitInsn mv Opcodes/POP)
  (.visitMethodInsn mv Opcodes/INVOKEINTERFACE "clojure/lang/IFn$LL" "invokePrim" "(J)J" true)
  (.visitInsn mv Opcodes/L2I)
  (get sized-jvm-type-of nex-type))

(defn- emit-sized-box!
  "Replace the sized JVM int on the stack, of JVM-TYPE, with its tagged
   runtime value: a Byte's shared Short, or an Integer16's or Integer32's
   wrapper."
  [^MethodVisitor mv jvm-type]
  (.visitInsn mv Opcodes/I2L)
  (emit-prim-fn! mv (get sized-wrap-fns (get sized-nex-type-of jvm-type)) "clojure/lang/IFn$LO")
  (.visitInsn mv Opcodes/DUP_X2)
  (.visitInsn mv Opcodes/POP)
  (.visitMethodInsn mv Opcodes/INVOKEINTERFACE "clojure/lang/IFn$LO" "invokePrim"
                    "(J)Ljava/lang/Object;" true))

(defn- emit-sized-unbox!
  "Replace the tagged value on the stack (see emit-sized-box!) with the
   sized JVM int of JVM-TYPE it holds."
  [^MethodVisitor mv jvm-type]
  (if (= :u8 jvm-type)
    ;; A Byte's box is a Short: read it directly, and leave anything else
    ;; (a Long from Java interop) to the runtime.
    (let [other (Label.) done (Label.)]
      (.visitInsn mv Opcodes/DUP)
      (.visitTypeInsn mv Opcodes/INSTANCEOF "java/lang/Short")
      (.visitJumpInsn mv Opcodes/IFEQ other)
      (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/Short")
      (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL "java/lang/Short" "shortValue" "()S" false)
      (.visitJumpInsn mv Opcodes/GOTO done)
      (.visitLabel mv other)
      (emit-sized-unwrap! mv (ir/object-jvm-type "java/lang/Object"))
      (.visitInsn mv Opcodes/L2I)
      (.visitLabel mv done))
    (do (emit-sized-unwrap! mv (ir/object-jvm-type "java/lang/Object"))
        (.visitInsn mv Opcodes/L2I))))

(defn- emit-sized-norm!
  "Reduce the long on the stack to NEX-TYPE's range by its low bits, as the
   runtime's bitwise methods do: unsigned for a Byte, sign-extended for an
   Integer16 / Integer32."
  [^MethodVisitor mv nex-type]
  (case nex-type
    "Byte" (do (.visitLdcInsn mv (Long/valueOf 255)) (.visitInsn mv Opcodes/LAND))
    "Integer16" (do (.visitInsn mv Opcodes/L2I) (.visitInsn mv Opcodes/I2S) (.visitInsn mv Opcodes/I2L))
    "Integer32" (do (.visitInsn mv Opcodes/L2I) (.visitInsn mv Opcodes/I2L))))

(defn- emit-runtime-invoke-0!
  [^MethodVisitor mv fn-name]
  (emit-runtime-var! mv fn-name)
  (.visitMethodInsn mv
                    Opcodes/INVOKEVIRTUAL
                    var-internal-name
                    "invoke"
                    "()Ljava/lang/Object;"
                    false))

(defn- emit-runtime-invoke-1!
  [^MethodVisitor mv fn-name]
  (emit-runtime-var! mv fn-name)
  (.visitInsn mv Opcodes/SWAP)
  (.visitMethodInsn mv
                    Opcodes/INVOKEVIRTUAL
                    var-internal-name
                    "invoke"
                    "(Ljava/lang/Object;)Ljava/lang/Object;"
                    false))

(defn- emit-runtime-invoke-2!
  [^MethodVisitor mv fn-name]
  (emit-runtime-var! mv fn-name)
  (.visitInsn mv Opcodes/DUP_X2)
  (.visitInsn mv Opcodes/POP)
  (.visitMethodInsn mv
                    Opcodes/INVOKEVIRTUAL
                    var-internal-name
                    "invoke"
                    "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
                    false))

(defn- runtime-invoke-descriptor
  [arity]
  (case arity
    0 "()Ljava/lang/Object;"
    1 "(Ljava/lang/Object;)Ljava/lang/Object;"
    2 "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
    3 "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
    4 "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
    5 "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
    6 "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
    7 "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
    8 "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
    (throw (ex-info "Unsupported runtime invoke arity" {:arity arity}))))

(defn- emit-runtime-call!
  [^MethodVisitor mv fn-name arg-emitters]
  (emit-runtime-var! mv fn-name)
  (doseq [emit! arg-emitters]
    (emit!))
  (.visitMethodInsn mv
                    Opcodes/INVOKEVIRTUAL
                    var-internal-name
                    "invoke"
                    (runtime-invoke-descriptor (count arg-emitters))
                    false))

(defn- direct-derived-builtin-helper-name
  [helper]
  (cond
    ;; Library-support builtins are named `__<domain>_<op>`; the runtime helper
    ;; is `builtin-<domain>-<op>` (the `__` marker is not part of it).
    (re-matches #"^__(regex_|datetime_|path_|text_file_|binary_file_|byte_array_).*$" helper)
    (str "builtin-" (str/replace (subs helper 2) "_" "-"))

    (str/starts-with? helper "builtin-method:")
    (let [[_ base method] (str/split helper #":" 3)]
      (str "builtin-method-"
           (str/lower-case base)
           "-"
           (-> method
               (str/replace "_" "-"))))

    :else
    nil))

(def ^:private call-site-counter
  "Numbers the call-site caches, so that each is a distinct constant: ASM
   merges identical dynamic constants into one constant-pool entry, which
   would make every call site in a class share one cache."
  (atom 0))

(def ^:private atomic-reference-ctor
  (org.objectweb.asm.Handle. Opcodes/H_NEWINVOKESPECIAL
                             "java/util/concurrent/atomic/AtomicReference"
                             "<init>"
                             "()V"
                             false))

(defn- emit-call-site-cache!
  "Push this call site's own cache, an empty AtomicReference made the first
   time the site runs and kept by the JVM as a dynamic constant (see
   nex.compiler.jvm.runtime/call-user-method)."
  [^MethodVisitor mv]
  (.visitLdcInsn mv (org.objectweb.asm.ConstantDynamic.
                     (str "site" (swap! call-site-counter inc))
                     "Ljava/util/concurrent/atomic/AtomicReference;"
                     constant-bootstraps-invoke
                     (object-array [atomic-reference-ctor]))))

(defn- runtime-helper-emitters
  "Build the ordered emitter list for a direct runtime-helper call from a
   compact spec (see direct-runtime-helper-specs)."
  [^MethodVisitor mv args state-slot spec]
  (vec (mapcat
        (fn [tok]
          (case tok
            :state      [(fn [] (.visitVarInsn mv Opcodes/ALOAD state-slot))]
            :site-cache [(fn [] (emit-call-site-cache! mv))]
            :e0         [(fn [] (emit-expr! mv (first args) state-slot))]
            :b0         [(fn [] (emit-boxed-expr! mv (first args) state-slot))]
            :b1         [(fn [] (emit-boxed-expr! mv (second args) state-slot))]
            :b2         [(fn [] (emit-boxed-expr! mv (nth args 2) state-slot))]
            :args       [(fn [] (emit-boxed-arg-array! mv args state-slot))]
            :args-drop2 [(fn [] (emit-boxed-arg-array! mv (vec (drop 2 args)) state-slot))]
            :args-drop3 [(fn [] (emit-boxed-arg-array! mv (vec (drop 3 args)) state-slot))]
            :bvar       (mapv (fn [arg] (fn [] (emit-boxed-expr! mv arg state-slot))) args)))
        spec)))

(def ^:private direct-runtime-helper-specs
  "helper key -> [runtime-fn-name arg-emitter-spec]. Spec tokens (read by
   runtime-helper-emitters): :state loads the repl state; :e<n>/:b<n> emit the
   nth arg raw/boxed; :args / :args-drop2 / :args-drop3 pass all args / args
   after the first two / three as a boxed array; :bvar splices each arg boxed."
  {"builtin-method:Cursor:start"             ["builtin-cursor-start" [:state :e0]]
   "builtin-method:Cursor:cursor"            ["builtin-cursor-cursor" [:state :e0]]
   "builtin-method:Cursor:item"              ["builtin-cursor-item" [:state :e0]]
   "builtin-method:Cursor:next"              ["builtin-cursor-next" [:state :e0]]
   "builtin-method:Cursor:at_end"            ["builtin-cursor-at-end" [:state :e0]]
   ;; String's map, filter, ...: the same runtime functions as an Array's
   "builtin-method:String:map"               ["collection-map" [:state :b0 :b1]]
   "builtin-method:String:filter"            ["collection-filter" [:state :b0 :b1]]
   "builtin-method:String:fold"              ["collection-fold" [:state :b0 :b1 :b2]]
   "builtin-method:String:reduce"            ["collection-reduce" [:state :b0 :b1]]
   "builtin-method:String:any"               ["collection-any" [:state :b0 :b1]]
   "builtin-method:String:all"               ["collection-all" [:state :b0 :b1]]
   "builtin-method:String:count"             ["collection-count" [:state :b0 :b1]]
   "builtin-method:String:find"              ["collection-find" [:state :b0 :b1]]
   "builtin-method:Min_Heap:insert"          ["min-heap-insert-method" [:state :b0 :b1]]
   "builtin-method:Min_Heap:extract_min"     ["min-heap-extract-min-method" [:state :b0]]
   "builtin-method:Min_Heap:try_extract_min" ["min-heap-try-extract-min-method" [:state :b0]]
   "builtin-method:Min_Heap:peek"            ["min-heap-peek-method" [:state :b0]]
   "builtin-method:Min_Heap:try_peek"        ["min-heap-try-peek-method" [:state :b0]]
   "builtin-method:Min_Heap:size"            ["min-heap-size-method" [:state :b0]]
   "builtin-method:Min_Heap:is_empty"        ["min-heap-is-empty-method" [:state :b0]]
   "print"                                   ["builtin-print!" [:state :args]]
   "println"                                 ["builtin-println!" [:state :args]]
   "type_of"                                 ["builtin-type-of" [:state :b0]]
   "type_is"                                 ["builtin-type-is" [:state :b0 :b1]]
   "sleep"                                   ["builtin-sleep!" [:b0]]
   "hint_spin"                               ["builtin-hint-spin!" []]
   "exit"                                    ["builtin-exit!" [:b0]]
   "http_get"                                ["builtin-http-get" [:state :bvar]]
   "http_post"                               ["builtin-http-post" [:state :bvar]]
   "http_request"                            ["builtin-http-request" [:state :bvar]]
   "json_parse"                              ["builtin-json-parse" [:state :b0]]
   "json_parse_lenient"                      ["builtin-json-parse-lenient" [:state :b0]]
   "json_stringify"                          ["builtin-json-stringify" [:state :b0]]
   "http_server_create"                      ["builtin-http-server-create" [:b0]]
   "http_server_get"                         ["builtin-http-server-get!" [:b0 :b1 :b2]]
   "http_server_post"                        ["builtin-http-server-post!" [:b0 :b1 :b2]]
   "http_server_put"                         ["builtin-http-server-put!" [:b0 :b1 :b2]]
   "http_server_delete"                      ["builtin-http-server-delete!" [:b0 :b1 :b2]]
   "http_server_start"                       ["builtin-http-server-start!" [:state :b0]]
   "http_server_stop"                        ["builtin-http-server-stop!" [:b0]]
   "http_server_is_running"                  ["builtin-http-server-is-running" [:b0]]
   "java-call-static"                        ["java-call-static" [:state :b0 :b1 :args-drop2]]
   "java-get-static-field"                   ["java-get-static-field" [:state :b0 :b1]]
   "validate-object-state"                   ["validate-object-state" [:state :b0 :b1]]
   "validate-object-state-on-entry"          ["validate-object-state-on-entry" [:state :b0 :b1 :b2]]
   "validate-object-state-on-exit"           ["validate-object-state-on-exit" [:state :b0 :b1]]
   ;; Emitted only for `nex check` (nex.lower/*check-hooks?*).
   "check-entered"                           ["check-entered" [:b0]]
   "check-interrupt"                         ["check-interrupt" []]
   "dispatch-self-call"                      ["dispatch-self-call" [:state :b0 :b1 :b2 :args-drop3]]
   "dispatch-path-call"                      ["dispatch-path-call" [:state :b0 :b1 :b2 :args-drop3]]
   "op:string-concat"                        ["string-concat" [:state :args]]
   "op:div-int"                              ["div-int" [:b0 :b1]]
   "op:div-long"                             ["div-long" [:b0 :b1]]
   "op:mod-int"                              ["mod-int" [:b0 :b1]]
   "op:mod-long"                             ["mod-long" [:b0 :b1]]
   "op:pow-int"                              ["pow-int" [:b0 :b1]]
   "op:pow-long"                             ["pow-long" [:b0 :b1]]
   "op:dynamic-arithmetic"                   ["dynamic-arithmetic" [:state :b0 :b1 :b2]]
   "op:dynamic-negate"                       ["dynamic-negate" [:b0]]
   "op:pow-double"                           ["pow-double" [:b0 :b1]]
   "exact:arith"                             ["exact-arith" [:b0 :b1 :b2]]
   "exact:neg"                               ["exact-neg" [:b0]]
   "exact:abs"                               ["exact-abs" [:b0]]
   "exact:min"                               ["exact-min" [:b0 :b1]]
   "exact:max"                               ["exact-max" [:b0 :b1]]
   "exact:narrow"                            ["exact-narrow" [:b0]]
   "exact:compare"                           ["exact-compare" [:b0 :b1 :b2]]
   "op:sized->integer"                       ["sized->integer" [:b0]]
   "make-int16"                              ["make-int16" [:b0]]
   "op:neg-int16"                            ["neg-int16" [:b0]]
   "op:neg-int32"                            ["neg-int32" [:b0]]
   "make-int32"                              ["make-int32" [:b0]]
   "spawn-function-object"                   ["spawn-function-object" [:state :b0]]
   "function-value-for-name"                 ["function-value-for-name" [:state :b0]]
   "create-channel"                          ["create-channel" [:bvar]]
   "create-string-from-bytes"                ["create-string-from-bytes" [:b0]]
   "create-array"                            ["create-array" []]
   "create-array-filled"                     ["create-array-filled" [:bvar]]
   "create-min-heap-empty"                   ["create-min-heap-empty" []]
   "create-min-heap-from-comparator"         ["create-min-heap-from-comparator" [:bvar]]
   "create-atomic-integer"                   ["create-atomic-integer" [:b0]]
   "create-atomic-integer64"                 ["create-atomic-integer64" [:b0]]
   "create-atomic-boolean"                   ["create-atomic-boolean" [:b0]]
   "create-atomic-reference"                 ["create-atomic-reference" [:b0]]
   "op:await-all"                            ["task-await-all" [:b0]]
   "op:await-any"                            ["task-await-any" [:b0]]
   "select-deadline"                         ["select-deadline" [:b0]]
   "deadline-expired?"                       ["deadline-expired?" [:b0]]
   "select-sleep-step"                       ["select-sleep-step!" []]
   "__datetime_make"                           ["builtin-datetime-make-from-array" [:args]]})

(declare descriptor-jvm-type)

(def ^:dynamic *scratch-slot*
  "While a routine's method is emitted, an atom of the next local slot free
   for scratch values (above every slot its IR uses, see
   with-scratch-slots); nil elsewhere, where code that wants one does without."
  nil)

(defn- max-ir-slot
  "One past the highest local slot that IR (any nested node) names, by a
   :slot or :*-slot key, counting a long or double as two."
  [ir]
  (let [hi (atom 0)]
    (walk/postwalk (fn [x]
                     (when (map? x)
                       (doseq [[k v] x
                               :when (and (integer? v) (keyword? k)
                                          (or (= k :slot) (str/ends-with? (name k) "-slot")))]
                         (swap! hi max (+ v (if (#{:long :double} (:jvm-type x)) 2 1)))))
                     x)
                   ir)
    @hi))

(defn- alloc-scratch!
  "A scratch local for a value of JVM-TYPE (see *scratch-slot*)."
  [jvm-type]
  (let [slot @*scratch-slot*]
    (swap! *scratch-slot* + (if (#{:long :double} jvm-type) 2 1))
    slot))

(defn- emit-used-as!
  "Push the class a user-method call's target is used as (:used-as), or null."
  [^MethodVisitor mv expr]
  (if-let [used-as (:used-as expr)]
    (.visitLdcInsn mv ^String used-as)
    (.visitInsn mv Opcodes/ACONST_NULL)))

(defn- emit-typed-user-method-call!
  "emit-user-method-call! when the target's static type gives the routine a
   typed method (:typed-descriptor) and scratch locals are at hand. The
   target and each argument, converted to the typed parameter's type, are
   evaluated once into scratch locals; then, when the target implements the
   routine's T interface, the call is to its typed method, the arguments
   passed and the result returned unboxed. Otherwise the arguments are boxed
   into an array and the call goes on as emit-user-method-call!'s does."
  [^MethodVisitor mv expr state-slot]
  (let [[lowered-ir name-ir target-ir & arg-irs] (:args expr)
        method-name (:value name-ir)
        arity (count arg-irs)
        typed-desc (:typed-descriptor expr)
        code (typed-dispatch-code typed-desc)
        t-iface (dispatch-interface-name "T" method-name arity code)
        f-iface (dispatch-interface-name method-name arity)
        param-types (map descriptor-jvm-type (rest (Type/getArgumentTypes ^String typed-desc)))
        return-type (descriptor-jvm-type (Type/getReturnType ^String typed-desc))
        void? (= :void (:jvm-type expr))
        boxed (Label.)
        slow (Label.)
        done (Label.)
        end (Label.)
        target-slot (alloc-scratch! (ir/object-jvm-type "java/lang/Object"))
        arg-slots (mapv alloc-scratch! param-types)]
    (note-dispatch-key! ["T" method-name arity code])
    (note-dispatch-key! ["F" method-name arity])
    (emit-boxed-expr! mv target-ir state-slot)
    (.visitVarInsn mv Opcodes/ASTORE target-slot)
    (doseq [[arg t slot] (map vector arg-irs param-types arg-slots)]
      (emit-value-coerce! mv (emit-expr! mv arg state-slot) t)
      (.visitVarInsn mv (local-store-op t) slot))
    ;; The typed call.
    (.visitVarInsn mv Opcodes/ALOAD target-slot)
    (.visitTypeInsn mv Opcodes/INSTANCEOF t-iface)
    (.visitJumpInsn mv Opcodes/IFEQ boxed)
    (.visitVarInsn mv Opcodes/ALOAD target-slot)
    (.visitTypeInsn mv Opcodes/CHECKCAST t-iface)
    (.visitVarInsn mv Opcodes/ALOAD state-slot)
    (doseq [[t slot] (map vector param-types arg-slots)]
      (.visitVarInsn mv (local-load-op t) slot))
    (.visitMethodInsn mv Opcodes/INVOKEINTERFACE t-iface
                      (str "__method_" method-name "$arity" arity "$t") typed-desc true)
    (if void?
      (.visitInsn mv (if (#{:long :double} return-type) Opcodes/POP2 Opcodes/POP))
      (emit-value-coerce! mv return-type (:jvm-type expr)))
    (.visitJumpInsn mv Opcodes/GOTO end)
    ;; Boxed: the arguments into an array, then the routine's interface or
    ;; the runtime.
    (.visitLabel mv boxed)
    (.visitVarInsn mv Opcodes/ALOAD target-slot)
    (.visitLdcInsn mv (int arity))
    (.visitTypeInsn mv Opcodes/ANEWARRAY "java/lang/Object")
    (doseq [[i t slot] (map vector (range) param-types arg-slots)]
      (.visitInsn mv Opcodes/DUP)
      (.visitLdcInsn mv (int i))
      (.visitVarInsn mv (local-load-op t) slot)
      (emit-value-coerce! mv t (ir/object-jvm-type "java/lang/Object"))
      (.visitInsn mv Opcodes/AASTORE))                     ; target args
    (.visitInsn mv Opcodes/DUP2)
    (.visitInsn mv Opcodes/POP)
    (.visitTypeInsn mv Opcodes/INSTANCEOF f-iface)
    (.visitJumpInsn mv Opcodes/IFEQ slow)
    (.visitInsn mv Opcodes/SWAP)
    (.visitTypeInsn mv Opcodes/CHECKCAST f-iface)
    (.visitInsn mv Opcodes/SWAP)
    (.visitVarInsn mv Opcodes/ALOAD state-slot)
    (.visitInsn mv Opcodes/SWAP)
    (.visitMethodInsn mv Opcodes/INVOKEINTERFACE f-iface
                      (str "__method_" method-name "$arity" arity)
                      (repl-fn-method-descriptor) true)
    (.visitJumpInsn mv Opcodes/GOTO done)
    (.visitLabel mv slow)
    (emit-runtime-var! mv "call-user-method-fallback")
    (.visitInsn mv Opcodes/DUP_X2)
    (.visitInsn mv Opcodes/POP)
    (.visitVarInsn mv Opcodes/ALOAD state-slot)
    (emit-call-site-cache! mv)
    (emit-boxed-expr! mv lowered-ir state-slot)
    (emit-boxed-expr! mv name-ir state-slot)
    (emit-used-as! mv expr)
    (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL var-internal-name "invoke"
                      (runtime-invoke-descriptor 7) false)
    (.visitLabel mv done)
    (if void?
      (.visitInsn mv Opcodes/POP)
      (emit-unbox-or-cast! mv (:jvm-type expr)))
    (.visitLabel mv end)
    (if void? :void (:jvm-type expr))))

(declare emit-boxed-user-method-call!)

(defn- emit-user-method-call!
  "A qualified call `x.f(args)` on a user object (IR helper
   \"call-user-method\": args are the routine's JVM name, its Nex name, the
   target, then the call's own arguments). When the target implements f's
   dispatch interface, the call is a JVM interface call, which the JIT can
   inline; otherwise (nil, an interpreter object, a Java object) it is
   runtime/call-user-method, as before. The target and the arguments are
   evaluated once, before the test. Returns the result's JVM type."
  [^MethodVisitor mv expr state-slot]
  (if (and (:typed-descriptor expr) *scratch-slot*)
    (emit-typed-user-method-call! mv expr state-slot)
    (emit-boxed-user-method-call! mv expr state-slot)))

(defn- emit-boxed-user-method-call!
  [^MethodVisitor mv expr state-slot]
  (let [[lowered-ir name-ir target-ir & arg-irs] (:args expr)
        method-name (:value name-ir)
        arity (count arg-irs)
        iface (dispatch-interface-name method-name arity)
        slow (Label.)
        done (Label.)]
    (note-dispatch-key! ["F" method-name arity])
    (emit-boxed-expr! mv target-ir state-slot)          ; target
    (emit-boxed-arg-array! mv (vec arg-irs) state-slot)  ; target args
    (.visitInsn mv Opcodes/DUP2)                         ; target args target args
    (.visitInsn mv Opcodes/POP)                          ; target args target
    (.visitTypeInsn mv Opcodes/INSTANCEOF iface)         ; target args bool
    (.visitJumpInsn mv Opcodes/IFEQ slow)
    ;; target args -> iface state args
    (.visitInsn mv Opcodes/SWAP)
    (.visitTypeInsn mv Opcodes/CHECKCAST iface)
    (.visitInsn mv Opcodes/SWAP)
    (.visitVarInsn mv Opcodes/ALOAD state-slot)
    (.visitInsn mv Opcodes/SWAP)
    (.visitMethodInsn mv Opcodes/INVOKEINTERFACE iface
                      (str "__method_" method-name "$arity" arity)
                      (repl-fn-method-descriptor) true)
    (.visitJumpInsn mv Opcodes/GOTO done)
    (.visitLabel mv slow)
    ;; target args -> var target args, then state, site, names
    (emit-runtime-var! mv "call-user-method-fallback")
    (.visitInsn mv Opcodes/DUP_X2)
    (.visitInsn mv Opcodes/POP)
    (.visitVarInsn mv Opcodes/ALOAD state-slot)
    (emit-call-site-cache! mv)
    (emit-boxed-expr! mv lowered-ir state-slot)
    (emit-boxed-expr! mv name-ir state-slot)
    (emit-used-as! mv expr)
    (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL var-internal-name "invoke"
                      (runtime-invoke-descriptor 7) false)
    (.visitLabel mv done)
    (if (= :void (:jvm-type expr))
      (do (.visitInsn mv Opcodes/POP) :void)
      (do (emit-unbox-or-cast! mv (:jvm-type expr))
          (:jvm-type expr)))))

(defn- emit-typed-path-call!
  "emit-path-call! when the routine has a typed method (:typed-descriptor)
   and scratch locals are at hand. The carrier and each argument, converted
   to the typed parameter's type, are evaluated once into scratch locals, and
   the object that runs the routine is found as emit-path-call! finds it.
   Then, for each method the routine may run as, in emit-path-call!'s order
   (the unchecked twin before the routine itself), its typed interface (S or
   T) is tried before its boxed one (U or F), so the arguments and result
   stay unboxed whenever the object has the typed method. Anything else is
   runtime/dispatch-path-call, as before."
  [^MethodVisitor mv expr state-slot]
  (let [[carrier-ir unchecked-ir checked-ir & arg-irs] (:args expr)
        unchecked (:value unchecked-ir)
        checked (:value checked-ir)
        typed-desc (:typed-descriptor expr)
        code (typed-dispatch-code typed-desc)
        param-types (map descriptor-jvm-type (rest (Type/getArgumentTypes ^String typed-desc)))
        return-type (descriptor-jvm-type (Type/getReturnType ^String typed-desc))
        void? (= :void (:jvm-type expr))
        object-type (ir/object-jvm-type "java/lang/Object")
        try-keys (distinct (keep routine-dispatch-key [unchecked checked]))
        resolve (Label.)
        have-target (Label.)
        end (Label.)
        carrier-slot (alloc-scratch! object-type)
        target-slot (alloc-scratch! object-type)
        arg-slots (mapv alloc-scratch! param-types)
        load-args! (fn []
                     (doseq [[t slot] (map vector param-types arg-slots)]
                       (.visitVarInsn mv (local-load-op t) slot)))
        load-arg-array! (fn []
                          (.visitLdcInsn mv (int (count arg-slots)))
                          (.visitTypeInsn mv Opcodes/ANEWARRAY "java/lang/Object")
                          (doseq [[i t slot] (map vector (range) param-types arg-slots)]
                            (.visitInsn mv Opcodes/DUP)
                            (.visitLdcInsn mv (int i))
                            (.visitVarInsn mv (local-load-op t) slot)
                            (emit-value-coerce! mv t object-type)
                            (.visitInsn mv Opcodes/AASTORE)))
        finish! (fn [from]                                 ; result of type FROM -> the call's value
                  (if void?
                    (.visitInsn mv (if (#{:long :double} from) Opcodes/POP2 Opcodes/POP))
                    (emit-value-coerce! mv from (:jvm-type expr)))
                  (.visitJumpInsn mv Opcodes/GOTO end))]
    (emit-boxed-expr! mv carrier-ir state-slot)
    (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/Object")
    (.visitVarInsn mv Opcodes/ASTORE carrier-slot)
    (doseq [[arg t slot] (map vector arg-irs param-types arg-slots)]
      (emit-value-coerce! mv (emit-expr! mv arg state-slot) t)
      (.visitVarInsn mv (local-store-op t) slot))
    ;; The object that runs it: the carrier itself when it is inside no
    ;; other object, else the runtime's answer.
    (.visitVarInsn mv Opcodes/ALOAD carrier-slot)
    (.visitInsn mv Opcodes/DUP)
    (.visitTypeInsn mv Opcodes/INSTANCEOF carrier-interface)
    (.visitJumpInsn mv Opcodes/IFEQ resolve)
    (.visitInsn mv Opcodes/DUP)
    (.visitTypeInsn mv Opcodes/CHECKCAST carrier-interface)
    (.visitMethodInsn mv Opcodes/INVOKEINTERFACE carrier-interface "__container"
                      "()Ljava/lang/Object;" true)
    (.visitJumpInsn mv Opcodes/IFNULL have-target)
    (.visitLabel mv resolve)                               ; carrier
    (emit-runtime-var! mv "path-call-target")
    (.visitInsn mv Opcodes/SWAP)
    (emit-call-site-cache! mv)
    (.visitInsn mv Opcodes/SWAP)
    (.visitLdcInsn mv ^String unchecked)
    (.visitLdcInsn mv ^String checked)
    (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL var-internal-name "invoke"
                      (runtime-invoke-descriptor 4) false)
    (.visitLabel mv have-target)                           ; target
    (.visitVarInsn mv Opcodes/ASTORE target-slot)
    (doseq [[kind name arity] try-keys
            :let [typed-iface (dispatch-interface-name (typed-kind kind) name arity code)
                  boxed-iface (dispatch-interface-name kind name arity)
                  routine (dispatch-routine-name kind name arity)
                  no-typed (Label.)
                  no-boxed (Label.)]]
      (note-dispatch-key! [(typed-kind kind) name arity code])
      (note-dispatch-key! [kind name arity])
      (.visitVarInsn mv Opcodes/ALOAD target-slot)
      (.visitTypeInsn mv Opcodes/INSTANCEOF typed-iface)
      (.visitJumpInsn mv Opcodes/IFEQ no-typed)
      (.visitVarInsn mv Opcodes/ALOAD target-slot)
      (.visitTypeInsn mv Opcodes/CHECKCAST typed-iface)
      (.visitVarInsn mv Opcodes/ALOAD state-slot)
      (load-args!)
      (.visitMethodInsn mv Opcodes/INVOKEINTERFACE typed-iface (str routine "$t") typed-desc true)
      (finish! return-type)
      (.visitLabel mv no-typed)
      (.visitVarInsn mv Opcodes/ALOAD target-slot)
      (.visitTypeInsn mv Opcodes/INSTANCEOF boxed-iface)
      (.visitJumpInsn mv Opcodes/IFEQ no-boxed)
      (.visitVarInsn mv Opcodes/ALOAD target-slot)
      (.visitTypeInsn mv Opcodes/CHECKCAST boxed-iface)
      (.visitVarInsn mv Opcodes/ALOAD state-slot)
      (load-arg-array!)
      (.visitMethodInsn mv Opcodes/INVOKEINTERFACE boxed-iface routine (repl-fn-method-descriptor) true)
      (finish! object-type)
      (.visitLabel mv no-boxed))
    ;; The runtime, as before.
    (emit-runtime-var! mv "dispatch-path-call-fallback")
    (.visitVarInsn mv Opcodes/ALOAD carrier-slot)
    (load-arg-array!)
    (.visitVarInsn mv Opcodes/ALOAD state-slot)
    (.visitLdcInsn mv ^String unchecked)
    (.visitLdcInsn mv ^String checked)
    (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL var-internal-name "invoke"
                      (runtime-invoke-descriptor 5) false)
    (finish! object-type)
    (.visitLabel mv end)
    (if void? :void (:jvm-type expr))))

(defn- emit-path-call!
  "A call on the current object made by code running on its carrier (IR
   helper \"dispatch-path-call\": args are the carrier, the routine's
   unchecked and checked JVM names, then the call's own arguments): `this.f`,
   or an unqualified call an heir may override. The runtime picks the object
   that runs it (runtime/path-call-target); the call is then a JVM interface
   call on that object, through the unchecked twin's interface when the
   unchecked name is one and the object has it, else the routine's. Anything
   else is runtime/dispatch-path-call, as before. The carrier and the
   arguments are evaluated once. Returns the result's JVM type."
  [^MethodVisitor mv expr state-slot]
  (let [[carrier-ir unchecked-ir checked-ir & arg-irs] (:args expr)
        unchecked (:value unchecked-ir)
        checked (:value checked-ir)
        try-keys (distinct (keep routine-dispatch-key [unchecked checked]))
        resolve (Label.)
        dispatch (Label.)
        slow (Label.)
        done (Label.)]
    (emit-boxed-expr! mv carrier-ir state-slot)            ; carrier
    ;; Typed Object from here on: the carrier and the runtime's answer meet at
    ;; `dispatch`, and a frame merging the carrier's own class with Object
    ;; makes ASM look that class up, which may not be loaded yet.
    (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/Object")
    (emit-boxed-arg-array! mv (vec arg-irs) state-slot)    ; carrier args
    (.visitInsn mv Opcodes/DUP2)
    (.visitInsn mv Opcodes/POP)                            ; carrier args carrier
    ;; A carrier inside no other object (any object not part of an heir's)
    ;; runs the routine itself: no need to ask the runtime.
    (.visitInsn mv Opcodes/DUP)
    (.visitTypeInsn mv Opcodes/INSTANCEOF carrier-interface)
    (.visitJumpInsn mv Opcodes/IFEQ resolve)
    (.visitInsn mv Opcodes/DUP)
    (.visitTypeInsn mv Opcodes/CHECKCAST carrier-interface)
    (.visitMethodInsn mv Opcodes/INVOKEINTERFACE carrier-interface "__container"
                      "()Ljava/lang/Object;" true)
    (.visitJumpInsn mv Opcodes/IFNULL dispatch)            ; carrier args carrier(=target)
    (.visitLabel mv resolve)                               ; carrier args carrier
    (emit-runtime-var! mv "path-call-target")
    (.visitInsn mv Opcodes/SWAP)                           ; carrier args var carrier
    (emit-call-site-cache! mv)
    (.visitInsn mv Opcodes/SWAP)                           ; carrier args var site carrier
    (.visitLdcInsn mv ^String unchecked)
    (.visitLdcInsn mv ^String checked)
    (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL var-internal-name "invoke"
                      (runtime-invoke-descriptor 4) false) ; carrier args target
    (.visitLabel mv dispatch)
    (doseq [[kind name arity :as k] try-keys
            :let [iface (dispatch-interface-name kind name arity)
                  next-try (Label.)]]
      (note-dispatch-key! k)
      (.visitInsn mv Opcodes/DUP)
      (.visitTypeInsn mv Opcodes/INSTANCEOF iface)
      (.visitJumpInsn mv Opcodes/IFEQ next-try)
      ;; carrier args target -> iface state args
      (.visitTypeInsn mv Opcodes/CHECKCAST iface)
      (.visitInsn mv Opcodes/DUP_X2)                       ; iface carrier args iface
      (.visitInsn mv Opcodes/POP)                          ; iface carrier args
      (.visitInsn mv Opcodes/SWAP)                         ; iface args carrier
      (.visitInsn mv Opcodes/POP)                          ; iface args
      (.visitVarInsn mv Opcodes/ALOAD state-slot)
      (.visitInsn mv Opcodes/SWAP)                         ; iface state args
      (.visitMethodInsn mv Opcodes/INVOKEINTERFACE iface
                        (dispatch-routine-name kind name arity)
                        (repl-fn-method-descriptor) true)
      (.visitJumpInsn mv Opcodes/GOTO done)
      (.visitLabel mv next-try))
    (.visitLabel mv slow)
    (.visitInsn mv Opcodes/POP)                            ; carrier args
    (emit-runtime-var! mv "dispatch-path-call-fallback")
    (.visitInsn mv Opcodes/DUP_X2)
    (.visitInsn mv Opcodes/POP)                            ; var carrier args
    (.visitVarInsn mv Opcodes/ALOAD state-slot)
    (.visitLdcInsn mv ^String unchecked)
    (.visitLdcInsn mv ^String checked)
    (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL var-internal-name "invoke"
                      (runtime-invoke-descriptor 5) false)
    (.visitLabel mv done)
    (if (= :void (:jvm-type expr))
      (do (.visitInsn mv Opcodes/POP) :void)
      (do (emit-unbox-or-cast! mv (:jvm-type expr))
          (:jvm-type expr)))))

(defn- static-math-call
  "Emit a call of java.lang.Math's static METHOD with DESCRIPTOR."
  [method descriptor]
  (fn [^MethodVisitor mv & _]
    (.visitMethodInsn mv Opcodes/INVOKESTATIC "java/lang/Math" method descriptor false)))

(declare direct-derived-builtin-helper-name)

(defn- real->integer-intrinsic
  "Emitter for a Real -> Integer method (round, floor, ceiling, truncate):
   ROUND! rounds the double on the stack. When CHECK-ROUNDED?, the range
   check runs on the rounded value, else on the unrounded one, as the
   builtin's does. In range the result is the rounded value as a long
   (CONVERT! turns the double the check ran on into it); otherwise the
   runtime's own method runs, so a value with no Integer raises exactly the
   error it always has."
  [round! check-rounded? convert!]
  (fn [^MethodVisitor mv helper]
    (let [bad (Label.)
          done (Label.)]
      (.visitInsn mv Opcodes/DUP2)                         ; d d
      (when check-rounded? (round! mv))                    ; d r
      (.visitInsn mv Opcodes/DUP2)
      (.visitLdcInsn mv (double -9.223372036854775808E18))
      (.visitInsn mv Opcodes/DCMPL)                        ; NaN -> -1: bad
      (.visitJumpInsn mv Opcodes/IFLT bad)
      (.visitInsn mv Opcodes/DUP2)
      (.visitLdcInsn mv (double 9.223372036854775808E18))
      (.visitInsn mv Opcodes/DCMPG)                        ; NaN -> 1: bad
      (.visitJumpInsn mv Opcodes/IFGE bad)
      (convert! mv)                                        ; d J
      (.visitInsn mv Opcodes/DUP2_X2)
      (.visitInsn mv Opcodes/POP2)
      (.visitInsn mv Opcodes/POP2)                         ; J
      (.visitJumpInsn mv Opcodes/GOTO done)
      (.visitLabel mv bad)                                 ; d r
      (.visitInsn mv Opcodes/POP2)                         ; d
      (emit-box! mv :double)
      (emit-runtime-var! mv (direct-derived-builtin-helper-name helper))
      (.visitInsn mv Opcodes/SWAP)
      (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL var-internal-name "invoke"
                        (runtime-invoke-descriptor 1) false)
      (emit-unbox-or-cast! mv :long)
      (.visitLabel mv done))))

(defn- math-d->d!
  [method]
  (fn [^MethodVisitor mv]
    (.visitMethodInsn mv Opcodes/INVOKESTATIC "java/lang/Math" method "(D)D" false)))

(defn- truncate!
  "Round the double on the stack toward zero, as Real's truncate does:
   ceiling below zero, floor otherwise (so NaN and -0.0 go to floor)."
  [^MethodVisitor mv]
  (let [non-neg (Label.)
        done (Label.)]
    (.visitInsn mv Opcodes/DUP2)
    (.visitInsn mv Opcodes/DCONST_0)
    (.visitInsn mv Opcodes/DCMPG)
    (.visitJumpInsn mv Opcodes/IFGE non-neg)
    ((math-d->d! "ceil") mv)
    (.visitJumpInsn mv Opcodes/GOTO done)
    (.visitLabel mv non-neg)
    ((math-d->d! "floor") mv)
    (.visitLabel mv done)))

(defn- d2l! [^MethodVisitor mv] (.visitInsn mv Opcodes/D2L))

(def ^:private numeric-intrinsics
  "Built-in Integer and Real methods emitted as JVM instructions, by IR
   helper name: [argument JVM types (receiver first), result JVM type, an
   emitter of the operation on those arguments]. Only methods whose builtin
   (nex.types.builtins) computes exactly this: Real's math methods are
   java.lang.Math's own; Real's `abs` negates only below zero, as nex-abs
   does, so -0.0 stays -0.0. Real's min/max (Clojure's, which treat NaN
   differently) and Integer's abs (whose overflow error is Clojure's) are
   left to the runtime."
  (let [d->d (fn [m] [[:double] :double (static-math-call m "(D)D")])
        dd->d (fn [m] [[:double :double] :double (static-math-call m "(DD)D")])]
    (merge
     (into {} (map (fn [[nex m]] [(str "builtin-method:Real:" nex) (d->d m)]))
           {"sqrt" "sqrt" "cbrt" "cbrt" "exp" "exp" "log" "log" "log10" "log10"
            "sin" "sin" "cos" "cos" "tan" "tan" "asin" "asin" "acos" "acos" "atan" "atan"
            "sinh" "sinh" "cosh" "cosh" "tanh" "tanh"
            "to_radians" "toRadians" "to_degrees" "toDegrees" "sign" "signum"})
     (into {} (map (fn [[nex m]] [(str "builtin-method:Real:" nex) (dd->d m)]))
           {"power" "pow" "atan2" "atan2" "hypot" "hypot"})
     {"builtin-method:Real:round"
      [[:double] :long
       (real->integer-intrinsic nil false
                                (fn [^MethodVisitor mv]
                                  (.visitMethodInsn mv Opcodes/INVOKESTATIC "java/lang/Math" "round" "(D)J" false)))]
      "builtin-method:Real:floor" [[:double] :long (real->integer-intrinsic (math-d->d! "floor") true d2l!)]
      "builtin-method:Real:ceiling" [[:double] :long (real->integer-intrinsic (math-d->d! "ceil") true d2l!)]
      "builtin-method:Real:truncate" [[:double] :long (real->integer-intrinsic truncate! true d2l!)]
      "builtin-method:Real:to_string"
      [[:double] (ir/object-jvm-type "java/lang/String")
       (fn [^MethodVisitor mv & _]
         (.visitMethodInsn mv Opcodes/INVOKESTATIC "java/lang/Double" "toString" "(D)Ljava/lang/String;" false))]
      "builtin-method:Integer:to_string"
      [[:long] (ir/object-jvm-type "java/lang/String")
       (fn [^MethodVisitor mv & _]
         (.visitMethodInsn mv Opcodes/INVOKESTATIC "java/lang/Long" "toString" "(J)Ljava/lang/String;" false))]
      "builtin-method:Real:abs"
      [[:double] :double
       (fn [^MethodVisitor mv & _]
         (let [keep (Label.)]
           (.visitInsn mv Opcodes/DUP2)
           (.visitInsn mv Opcodes/DCONST_0)
           (.visitInsn mv Opcodes/DCMPG)
           (.visitJumpInsn mv Opcodes/IFGE keep)
           (.visitInsn mv Opcodes/DNEG)
           (.visitLabel mv keep)))]
      "builtin-method:Real:is_nan"
      [[:double] :boolean
       (fn [^MethodVisitor mv & _]
         (.visitMethodInsn mv Opcodes/INVOKESTATIC "java/lang/Double" "isNaN" "(D)Z" false))]
      "builtin-method:Real:is_infinite"
      [[:double] :boolean
       (fn [^MethodVisitor mv & _]
         (.visitMethodInsn mv Opcodes/INVOKESTATIC "java/lang/Double" "isInfinite" "(D)Z" false))]
      "builtin-method:Integer:to_real" [[:long] :double (fn [^MethodVisitor mv & _] (.visitInsn mv Opcodes/L2D))]
      "builtin-method:Integer:to_integer" [[:long] :long (fn [& _])]
      "builtin-method:Integer:min" [[:long :long] :long (static-math-call "min" "(JJ)J")]
      "builtin-method:Integer:max" [[:long :long] :long (static-math-call "max" "(JJ)J")]})))

(defn- emit-numeric-intrinsic!
  "EXPR, a call of a built-in Integer or Real method (numeric-intrinsics),
   as JVM instructions, when its receiver is an unboxed number, so never
   nil. Returns the result's JVM type, or nil when it does not apply."
  [^MethodVisitor mv expr state-slot]
  (when-let [[arg-types result emit-op] (get numeric-intrinsics (:helper expr))]
    (let [args (:args expr)]
      (when (and (= (count args) (count arg-types))
                 (#{:long :double} (:jvm-type (first args))))
        (doseq [[arg t] (map vector args arg-types)]
          (emit-value-coerce! mv (emit-expr! mv arg state-slot) t))
        (emit-op mv (:helper expr))
        (if (= :void (:jvm-type expr))
          (do (.visitInsn mv (if (#{:long :double} result) Opcodes/POP2 Opcodes/POP)) :void)
          (do (emit-value-coerce! mv result (:jvm-type expr))
              (:jvm-type expr)))))))

(defn- const-count
  "The value of IR when it is an Integer constant, else nil."
  [ir]
  (when (and (= :const (:op ir)) (integer? (:value ir)))
    (long (:value ir))))

(defn- sized-method-plan
  "How to emit the built-in method call EXPR (helper
   `builtin-method:<type>:<method>`) inline, for a Byte, Integer16 or Integer32
   receiver, or an Integer one converted to one of them: [result-kind emit-op],
   or [result-kind emit-op 1] when only the receiver is pushed (the
   operation holds a constant count itself), where emit-op emits the
   operation on the unwrapped long arguments and
   result-kind is :long (left a long), :boolean or a sized type name (left a
   long to wrap as one). nil when the call is not emitted inline: then it goes
   to the runtime's method as before. Each computes what the method in
   nex.types.builtins does. A shift or bit index must be a constant, so that
   its range check is done here; any other goes to the runtime, which raises
   the method's own error for a bad one."
  [expr]
  (let [[_ base method] (str/split (str (:helper expr)) #":" 3)
        args (:args expr)
        sized? (contains? sized-widths base)
        w (get sized-widths base)
        mask (when w (dec (bit-shift-left 1 w)))
        arity (dec (count args))
        k (when (= 1 arity) (const-count (second args)))
        shift! (fn [^MethodVisitor mv op n]
                 (.visitIntInsn mv Opcodes/BIPUSH (int n))
                 (.visitInsn mv op))
        swap-longs! (fn [^MethodVisitor mv]
                      (.visitInsn mv Opcodes/DUP2_X2)
                      (.visitInsn mv Opcodes/POP2))
        bits! (fn [^MethodVisitor mv]
                (when-not (= "Byte" base)
                  (.visitLdcInsn mv (Long/valueOf (long mask)))
                  (.visitInsn mv Opcodes/LAND)))
        bit (fn [n] (Long/valueOf (bit-shift-left 1 n)))
        same (fn [emit-op] [base emit-op])
        ;; For a constant count, which the operation itself holds: only the
        ;; receiver is pushed.
        receiver-only (fn [[kind emit-op]] [kind emit-op 1])
        nothing (fn [& _])]
    (cond
      (and (= "Integer" base) (= 0 arity)
           (contains? #{"to_byte" "to_integer16" "to_integer32"} method))
      [(case method "to_byte" "Byte" "to_integer16" "Integer16" "to_integer32" "Integer32") nothing]

      (not sized?) nil

      (= 0 arity)
      (case method
        "to_integer" [:long nothing]
        "to_byte" ["Byte" nothing]
        "to_integer16" ["Integer16" nothing]
        "to_integer32" ["Integer32" nothing]
        "bitwise_not" (same (fn [^MethodVisitor mv]
                              (.visitLdcInsn mv (Long/valueOf (if (= "Byte" base) 255 -1)))
                              (.visitInsn mv Opcodes/LXOR)))
        nil)

      (not= 1 arity) nil

      (contains? #{"bitwise_and" "bitwise_or" "bitwise_xor"} method)
      (same (fn [^MethodVisitor mv]
              (.visitInsn mv (case method
                               "bitwise_and" Opcodes/LAND
                               "bitwise_or" Opcodes/LOR
                               "bitwise_xor" Opcodes/LXOR))))

      (contains? #{"min" "max"} method)
      (same (fn [^MethodVisitor mv]
              (.visitMethodInsn mv Opcodes/INVOKESTATIC "java/lang/Math" method "(JJ)J" false)))

      (nil? k) nil

      (contains? #{"bitwise_left_shift" "bitwise_right_shift" "bitwise_logical_right_shift"} method)
      (when-not (neg? k)
        (let [n (min k w)]
          (receiver-only
           (same (case method
                  "bitwise_left_shift"
                  (fn [mv] (shift! mv Opcodes/LSHL n) (emit-sized-norm! mv base))
                  ;; A Byte is never negative, so its two right shifts agree.
                  "bitwise_right_shift"
                  (fn [mv] (shift! mv Opcodes/LSHR n))
                  "bitwise_logical_right_shift"
                  (fn [mv] (bits! mv) (shift! mv Opcodes/LUSHR n) (emit-sized-norm! mv base)))))))

      (contains? #{"bitwise_rotate_left" "bitwise_rotate_right"} method)
      (let [n (mod k w)
            [first-op second-op] (if (= "bitwise_rotate_left" method)
                                   [Opcodes/LSHL Opcodes/LUSHR]
                                   [Opcodes/LUSHR Opcodes/LSHL])]
        (receiver-only
         (same (fn [^MethodVisitor mv]
                (bits! mv)                          ; u
                (.visitInsn mv Opcodes/DUP2)        ; u u
                (shift! mv first-op n)              ; u a
                (swap-longs! mv)                    ; a u
                (shift! mv second-op (- w n))       ; a b
                (.visitInsn mv Opcodes/LOR)
                (emit-sized-norm! mv base)))))

      (contains? #{"bitwise_is_set" "bitwise_set" "bitwise_unset"} method)
      (when (<= 0 k (dec w))
        (receiver-only
         (case method
          "bitwise_is_set"
          [:boolean (fn [^MethodVisitor mv]
                      (let [no (Label.) done (Label.)]
                        (.visitLdcInsn mv (bit k))
                        (.visitInsn mv Opcodes/LAND)
                        (.visitInsn mv Opcodes/LCONST_0)
                        (.visitInsn mv Opcodes/LCMP)
                        (.visitJumpInsn mv Opcodes/IFEQ no)
                        (.visitInsn mv Opcodes/ICONST_1)
                        (.visitJumpInsn mv Opcodes/GOTO done)
                        (.visitLabel mv no)
                        (.visitInsn mv Opcodes/ICONST_0)
                        (.visitLabel mv done)))]
          "bitwise_set"
          (same (fn [^MethodVisitor mv]
                  (.visitLdcInsn mv (bit k))
                  (.visitInsn mv Opcodes/LOR)
                  (emit-sized-norm! mv base)))
          "bitwise_unset"
          (same (fn [^MethodVisitor mv]
                  (.visitLdcInsn mv (Long/valueOf (bit-not (bit-shift-left 1 k))))
                  (.visitInsn mv Opcodes/LAND)
                  (emit-sized-norm! mv base))))))

      :else nil)))

(defn- sized-literal-value
  "[n] when IR is a Byte, Integer16 or Integer32 literal (or default) holding
   N, else nil."
  [ir]
  (cond
    (and (= :const (:op ir)) (instance? Short (:value ir)))
    [(long (:value ir))]

    (and (= :call-runtime (:op ir)) (#{"make-int16" "make-int32"} (:helper ir))
         (= 1 (count (:args ir))))
    (when-let [n (const-count (first (:args ir)))]
      (let [w (if (= "make-int16" (:helper ir)) 16 32)
            bound (bit-shift-left 1 (dec w))]
        (when (and (<= (- bound) n) (< n bound))
          [n])))

    :else nil))

(defn- unwrapped-sized-op
  "[arguments-to-push emit-op] when IR is a built-in bitwise, min or max
   method on a Byte, Integer16 or Integer32 (sized-method-plan) whose result
   is of the receiver's type: its long result is always in range, so where it
   is unwrapped at once it need not be wrapped. nil otherwise, conversions
   included, since those must check the range."
  [ir]
  (when (and (= :call-runtime (:op ir))
             (str/starts-with? (str (:helper ir)) "builtin-method:"))
    (let [[_ base method] (str/split (str (:helper ir)) #":" 3)]
      (when (and (contains? sized-widths base)
                 (or (str/starts-with? method "bitwise_") (#{"min" "max"} method)))
        (when-let [[kind emit-op pushed] (sized-method-plan ir)]
          (when (= kind base)
            [(if pushed (take pushed (:args ir)) (:args ir)) emit-op]))))))

(defn- emit-sized-intrinsic!
  "EXPR, an operation on a Byte, Integer16 or Integer32 value, as JVM
   instructions on its value as a long: unwrapping one for arithmetic
   (op:sized->integer), a literal or default (make-int16/make-int32 of a
   constant, which becomes a constant), and the built-in methods
   sized-method-plan covers. Returns the result's JVM type, or nil when it
   does not apply."
  [^MethodVisitor mv expr state-slot]
  (let [helper (:helper expr)
        args (:args expr)
        finish (fn [jvm-type]
                 (if (= :void (:jvm-type expr))
                   (do (.visitInsn mv (if (#{:long :double} jvm-type) Opcodes/POP2 Opcodes/POP)) :void)
                   (do (emit-value-coerce! mv jvm-type (:jvm-type expr))
                       (:jvm-type expr))))
        ;; Every argument here is a Byte, Integer16, Integer32 or Integer:
        ;; an object one is unwrapped by the runtime's sized-long, which
        ;; also takes a boxed Integer.
        push-long! (fn push-long! [arg]
                     (if-let [[n] (sized-literal-value arg)]
                       (.visitLdcInsn mv (Long/valueOf (long n)))
                       (if-let [[pushed emit-op] (unwrapped-sized-op arg)]
                         ;; A bitwise result unwrapped at once: never wrapped.
                         (do (doseq [a pushed] (push-long! a))
                             (emit-op mv))
                         (let [t (emit-expr! mv arg state-slot)]
                           (if (keyword? t)
                             (emit-value-coerce! mv t :long)
                             (emit-sized-unwrap! mv t))))))]
    (cond
      (and (= "op:sized->integer" helper) (= 1 (count args)))
      (do (push-long! (first args))
          (finish :long))

      (and (#{"make-int16" "make-int32"} helper) (= 1 (count args)))
      (let [nex-type (if (= "make-int16" helper) "Integer16" "Integer32")
            n (const-count (first args))]
        (finish
         (cond
           ;; A literal or default where an int is wanted: the int itself.
           (and n (ir/sized-jvm-type? (:jvm-type expr)))
           (do (.visitLdcInsn mv (int n))
               (:jvm-type expr))

           n
           (do (emit-sized-const! mv nex-type n)
               (ir/object-jvm-type "java/lang/Object"))

           :else
           (do (push-long! (first args))
               (emit-sized-wrap! mv nex-type)))))

      (str/starts-with? (str helper) "builtin-method:")
      (when-let [[result-kind emit-op pushed] (sized-method-plan expr)]
        (doseq [arg (if pushed (take pushed args) args)] (push-long! arg))
        (emit-op mv)
        (finish (case result-kind
                  :long :long
                  :boolean :boolean
                  (if (unwrapped-sized-op expr)
                    ;; A bitwise, min or max result is always in range.
                    (do (.visitInsn mv Opcodes/L2I)
                        (get sized-jvm-type-of result-kind))
                    (emit-sized-wrap! mv result-kind)))))

      :else nil)))

(defn- emit-byte-array-intrinsic!
  "EXPR, a call of Byte_Array's support builtins `__byte_array_length`,
   `__byte_array_get` or `__byte_array_set` (lib/data/byte_array.nex), as JVM
   array instructions on its handle, a Java byte[]: an `arraylength`, or a
   `baload`/`bastore` once the index is checked to be in range. A handle that
   is not a byte[], or an index out of range, goes to the runtime's helper
   instead, which raises its own error. Each used to be a runtime call, its
   index boxed, every time. Returns the result's JVM type, or nil when it
   does not apply (no scratch locals at hand)."
  [^MethodVisitor mv expr state-slot]
  (let [helper (:helper expr)
        args (:args expr)
        object-type (ir/object-jvm-type "java/lang/Object")]
    (when (and *scratch-slot*
               (#{"__byte_array_length" "__byte_array_get" "__byte_array_set"} helper)
               (= (count args) (case helper "__byte_array_length" 1 "__byte_array_get" 2 3)))
      (let [slow (Label.)
            done (Label.)
            h (alloc-scratch! object-type)
            store-arg! (fn [arg t]
                         (let [slot (alloc-scratch! t)]
                           (emit-value-coerce! mv (emit-expr! mv arg state-slot) t)
                           (.visitVarInsn mv (local-store-op t) slot)
                           slot))
            _ (emit-value-coerce! mv (emit-expr! mv (first args) state-slot) object-type)
            _ (.visitVarInsn mv Opcodes/ASTORE h)
            i (when (< 1 (count args)) (store-arg! (second args) :long))
            v (when (= 3 (count args)) (store-arg! (nth args 2) :u8))
            push-array! (fn []
                          (.visitVarInsn mv Opcodes/ALOAD h)
                          (.visitTypeInsn mv Opcodes/CHECKCAST "[B"))
            slow-call! (fn [result-type]
                         (.visitLabel mv slow)
                         (emit-runtime-call! mv (direct-derived-builtin-helper-name helper)
                                             (cond-> [(fn [] (.visitVarInsn mv Opcodes/ALOAD h))]
                                               i (conj (fn [] (.visitVarInsn mv Opcodes/LLOAD i)
                                                         (emit-box! mv :long)))
                                               v (conj (fn [] (.visitVarInsn mv Opcodes/ILOAD v)
                                                         (emit-box! mv :u8)))))
                         (if (= :void result-type)
                           (.visitInsn mv Opcodes/POP)
                           (emit-unbox-or-cast! mv result-type))
                         (.visitLabel mv done))
            result-type (case helper
                          "__byte_array_length" :long
                          "__byte_array_get" :u8
                          :void)]
        ;; A byte[] handle, and an index in 0..length-1.
        (.visitVarInsn mv Opcodes/ALOAD h)
        (.visitTypeInsn mv Opcodes/INSTANCEOF "[B")
        (.visitJumpInsn mv Opcodes/IFEQ slow)
        (when i
          (.visitVarInsn mv Opcodes/LLOAD i)
          (.visitInsn mv Opcodes/LCONST_0)
          (.visitInsn mv Opcodes/LCMP)
          (.visitJumpInsn mv Opcodes/IFLT slow)
          (.visitVarInsn mv Opcodes/LLOAD i)
          (push-array!)
          (.visitInsn mv Opcodes/ARRAYLENGTH)
          (.visitInsn mv Opcodes/I2L)
          (.visitInsn mv Opcodes/LCMP)
          (.visitJumpInsn mv Opcodes/IFGE slow))
        (case helper
          "__byte_array_length"
          (do (push-array!)
              (.visitInsn mv Opcodes/ARRAYLENGTH)
              (.visitInsn mv Opcodes/I2L))
          "__byte_array_get"
          (do (push-array!)
              (.visitVarInsn mv Opcodes/LLOAD i)
              (.visitInsn mv Opcodes/L2I)
              (.visitInsn mv Opcodes/BALOAD)
              ;; The storage is a signed byte; a Byte is 0..255.
              (.visitIntInsn mv Opcodes/SIPUSH 255)
              (.visitInsn mv Opcodes/IAND))
          "__byte_array_set"
          (do (push-array!)
              (.visitVarInsn mv Opcodes/LLOAD i)
              (.visitInsn mv Opcodes/L2I)
              (.visitVarInsn mv Opcodes/ILOAD v)
              (.visitInsn mv Opcodes/BASTORE)))
        (.visitJumpInsn mv Opcodes/GOTO done)
        (slow-call! result-type)
        (cond
          (= :void (:jvm-type expr))
          (do (when-not (= :void result-type)
                (.visitInsn mv (if (= :long result-type) Opcodes/POP2 Opcodes/POP)))
              :void)

          (= :void result-type)
          (do (.visitInsn mv Opcodes/ACONST_NULL)
              (emit-value-coerce! mv object-type (:jvm-type expr))
              (:jvm-type expr))

          :else
          (do (emit-value-coerce! mv result-type (:jvm-type expr))
              (:jvm-type expr)))))))

(declare emit-direct-runtime-helper-call*)

(def ^:private prim-long-arith-fns
  "Integer `/` and `%` helper -> the runtime function computing it on two
   primitive longs (an IFn$LLL), raising Nex's errors as the boxed call did."
  {"op:div-long" "div-long" "op:mod-long" "mod-long"})

(defn- emit-prim-long-arith!
  "Integer `/` or `%` EXPR on two unboxed long operands, as an unboxed call
   of its runtime function (IFn$LLL invokePrim), which the JIT can inline:
   the boxed call through its Var cost more than the arithmetic in a loop.
   Returns :long, or nil when EXPR is not that."
  [^MethodVisitor mv expr state-slot]
  (when-let [fn-name (get prim-long-arith-fns (:helper expr))]
    (let [args (:args expr)]
      (when (and (= :long (:jvm-type expr))
                 (= 2 (count args))
                 (every? #(= :long (:jvm-type %)) args))
        (emit-prim-fn! mv fn-name "clojure/lang/IFn$LLL")
        (doseq [arg args]
          (emit-value-coerce! mv (emit-expr! mv arg state-slot) :long))
        (.visitMethodInsn mv Opcodes/INVOKEINTERFACE "clojure/lang/IFn$LLL" "invokePrim" "(JJ)J" true)
        :long))))

(defn- emit-string-concat-2!
  "String `+` EXPR (op:string-concat of two operands) as a call of the
   runtime's string-concat-2 held as a constant, not looked up through its
   Var, with the operands passed directly rather than in an array: the
   general call cost several times the concatenation itself. Returns the
   result's JVM type, or nil when EXPR is not that."
  [^MethodVisitor mv expr state-slot]
  (let [args (:args expr)]
    (when (and (= "op:string-concat" (:helper expr)) (= 2 (count args)))
      (emit-prim-fn! mv "string-concat-2" "clojure/lang/IFn")
      (.visitVarInsn mv Opcodes/ALOAD state-slot)
      (emit-boxed-expr! mv (first args) state-slot)
      (emit-boxed-expr! mv (second args) state-slot)
      (.visitMethodInsn mv Opcodes/INVOKEINTERFACE "clojure/lang/IFn" "invoke"
                        "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;" true)
      (if (= :void (:jvm-type expr))
        (do (.visitInsn mv Opcodes/POP) :void)
        (do (emit-unbox-or-cast! mv (:jvm-type expr))
            (:jvm-type expr))))))

(defn- emit-integer-compare!
  "`a.compare(b)` on two unboxed Integers as Long.compare, which gives -1, 0
   or 1 as Integer's compare does. Both operands must be longs: a Real
   argument goes to the runtime, which compares it as a Real. Returns :long,
   or nil when EXPR is not that."
  [^MethodVisitor mv expr state-slot]
  (let [args (:args expr)]
    (when (and (= "builtin-method:Integer:compare" (:helper expr))
               (= 2 (count args))
               (every? #(= :long (:jvm-type %)) args)
               (not= :void (:jvm-type expr)))
      (doseq [arg args]
        (emit-value-coerce! mv (emit-expr! mv arg state-slot) :long))
      (.visitMethodInsn mv Opcodes/INVOKESTATIC "java/lang/Long" "compare" "(JJ)I" false)
      (.visitInsn mv Opcodes/I2L)
      (emit-value-coerce! mv :long (:jvm-type expr))
      (:jvm-type expr))))

(def ^:private exact-ll-fns
  "Exact `+`, `-` and `*` of two unboxed Integers -> the runtime function
   computing it (an IFn$LLO), which gives a Long or a BigInteger."
  {"+" "exact-add-ll" "-" "exact-sub-ll" "*" "exact-mul-ll"})

(defn- emit-exact-intrinsic!
  "Exact arithmetic in a contract (nex.exact), without the general helper
   call, which boxes both operands and tells the operator by its name: an
   exact `+`, `-` or `*` of two unboxed Integers as a call of its primitive
   runtime function; an exact comparison of Integers as the sign that
   exact-sign-oo, -ol or -lo gives, compared with 0; and exact:narrow to an
   unboxed Integer as a call of exact-narrow-long. With them a clause costs
   about what it did before it was exact: the general call took 60 times as
   long for `result = a + b`. Returns the result's JVM type, or nil when
   EXPR is not one of these."
  [^MethodVisitor mv expr state-slot]
  (let [args (:args expr)]
    (case (:helper expr)
      "exact:arith"
      (let [[op-node a b] args
            fn-name (get exact-ll-fns (:value op-node))]
        (when (and fn-name (= :long (:jvm-type a)) (= :long (:jvm-type b)))
          (emit-prim-fn! mv fn-name "clojure/lang/IFn$LLO")
          (emit-value-coerce! mv (emit-expr! mv a state-slot) :long)
          (emit-value-coerce! mv (emit-expr! mv b state-slot) :long)
          (.visitMethodInsn mv Opcodes/INVOKEINTERFACE "clojure/lang/IFn$LLO" "invokePrim" "(JJ)Ljava/lang/Object;" true)
          (emit-unbox-or-cast! mv (:jvm-type expr))
          (:jvm-type expr)))

      "exact:compare"
      (let [[op-node a b] args
            jump (get {"<" Opcodes/IFGE "<=" Opcodes/IFGT ">" Opcodes/IFLE
                       ">=" Opcodes/IFLT "=" Opcodes/IFNE "/=" Opcodes/IFEQ}
                      (:value op-node))
            ;; an unboxed Integer, or an Integer boxed: a Long or BigInteger.
            ;; One is boxed, the exact value that made this an exact:compare.
            kind (fn [arg]
                   (cond
                     (= :long (:jvm-type arg)) :long
                     (and (ir/object-jvm-type? (:jvm-type arg))
                          (contains? #{"Integer" "Integer64"} (:nex-type arg))) :object))
            [fn-name iface desc] (case [(kind a) (kind b)]
                                   [:object :object] ["exact-sign-oo" "clojure/lang/IFn$OOL" "(Ljava/lang/Object;Ljava/lang/Object;)J"]
                                   [:object :long] ["exact-sign-ol" "clojure/lang/IFn$OLL" "(Ljava/lang/Object;J)J"]
                                   [:long :object] ["exact-sign-lo" "clojure/lang/IFn$LOL" "(JLjava/lang/Object;)J"]
                                   nil)]
        (when (and jump fn-name (= :boolean (:jvm-type expr)))
          (let [emit-arg (fn [arg]
                           (if (= :long (:jvm-type arg))
                             (emit-value-coerce! mv (emit-expr! mv arg state-slot) :long)
                             (emit-boxed-expr! mv arg state-slot)))
                false-label (Label.)
                end-label (Label.)]
            ;; the sign, compared with 0
            (emit-prim-fn! mv fn-name iface)
            (emit-arg a)
            (emit-arg b)
            (.visitMethodInsn mv Opcodes/INVOKEINTERFACE iface "invokePrim" desc true)
            (.visitInsn mv Opcodes/LCONST_0)
            (.visitInsn mv Opcodes/LCMP)
            (.visitJumpInsn mv jump false-label)
            (.visitInsn mv Opcodes/ICONST_1)
            (.visitJumpInsn mv Opcodes/GOTO end-label)
            (.visitLabel mv false-label)
            (.visitInsn mv Opcodes/ICONST_0)
            (.visitLabel mv end-label)
            :boolean)))

      "exact:narrow"
      (when (= :long (:jvm-type expr))
        (emit-prim-fn! mv "exact-narrow-long" "clojure/lang/IFn$OL")
        (emit-boxed-expr! mv (first args) state-slot)
        (.visitMethodInsn mv Opcodes/INVOKEINTERFACE "clojure/lang/IFn$OL" "invokePrim" "(Ljava/lang/Object;)J" true)
        :long)

      nil)))

(defn- emit-string-char-intrinsic!
  "`c.to_integer` on a Char, and `s.length` and `s.char_at(i)` on a String,
   without the general built-in method call: that boxes the arguments, goes
   through a Var and a variadic helper, and for a Char makes a NexChar only to
   read its code point back. Compiled code keeps a Char as a JVM int (its code
   point), so `to_integer` is I2L; `length` and `char_at` call primitive
   runtime helpers (string-length-prim, string-code-at), and `char_at` leaves
   the code point as the Char. Returns the result's JVM type, or nil when EXPR
   is not one of these."
  [^MethodVisitor mv expr state-slot]
  (let [args (:args expr)
        finish (fn [result]
                 (if (= :void (:jvm-type expr))
                   (do (.visitInsn mv (if (= :long result) Opcodes/POP2 Opcodes/POP)) :void)
                   (do (emit-value-coerce! mv result (:jvm-type expr))
                       (:jvm-type expr))))]
    (case (:helper expr)
      "builtin-method:Char:to_integer"
      (when (and (= 1 (count args)) (= :char (:jvm-type (first args))))
        (emit-value-coerce! mv (emit-expr! mv (first args) state-slot) :char)
        (.visitInsn mv Opcodes/I2L)
        (finish :long))

      "builtin-method:String:length"
      (when (= 1 (count args))
        (emit-prim-fn! mv "string-length-prim" "clojure/lang/IFn$OL")
        (emit-boxed-expr! mv (first args) state-slot)
        (.visitMethodInsn mv Opcodes/INVOKEINTERFACE "clojure/lang/IFn$OL" "invokePrim"
                          "(Ljava/lang/Object;)J" true)
        (finish :long))

      "builtin-method:String:char_at"
      (when (and (= 2 (count args)) (#{:long :int} (:jvm-type (second args))))
        (emit-prim-fn! mv "string-code-at" "clojure/lang/IFn$OLL")
        (emit-boxed-expr! mv (first args) state-slot)
        (emit-value-coerce! mv (emit-expr! mv (second args) state-slot) :long)
        (.visitMethodInsn mv Opcodes/INVOKEINTERFACE "clojure/lang/IFn$OLL" "invokePrim"
                          "(Ljava/lang/Object;J)J" true)
        (.visitInsn mv Opcodes/L2I)
        (finish :char))

      nil)))

(defn- emit-direct-runtime-helper-call!
  [^MethodVisitor mv expr state-slot]
  (or (emit-prim-long-arith! mv expr state-slot)
      (emit-integer-compare! mv expr state-slot)
      (emit-exact-intrinsic! mv expr state-slot)
      (emit-string-concat-2! mv expr state-slot)
      (emit-string-char-intrinsic! mv expr state-slot)
      (emit-sized-intrinsic! mv expr state-slot)
      (emit-byte-array-intrinsic! mv expr state-slot)
      (emit-numeric-intrinsic! mv expr state-slot)
      (emit-direct-runtime-helper-call* mv expr state-slot)))

(defn- emit-direct-runtime-helper-call*
  [^MethodVisitor mv expr state-slot]
  (let [helper (:helper expr)
        args (:args expr)
        emit-return (fn [jvm-type]
                      (if (= :void jvm-type)
                        (do (.visitInsn mv Opcodes/POP) :void)
                        (do (emit-unbox-or-cast! mv jvm-type)
                            jvm-type)))]
    (case helper
      "call-user-method" (emit-user-method-call! mv expr state-slot)
      "dispatch-path-call" (if (and (:typed-descriptor expr) *scratch-slot*)
                             (emit-typed-path-call! mv expr state-slot)
                             (emit-path-call! mv expr state-slot))
    (if-let [[runtime-fn spec] (get direct-runtime-helper-specs helper)]
      (do
        (emit-runtime-call! mv runtime-fn (runtime-helper-emitters mv args state-slot spec))
        (emit-return (:jvm-type expr)))
      (when-let [derived-helper (direct-derived-builtin-helper-name helper)]
        (do
          (emit-runtime-call! mv derived-helper
                              (mapv (fn [arg]
                                      (fn [] (emit-boxed-expr! mv arg state-slot)))
                                    args))
          (emit-return (:jvm-type expr))))))))

(defn- emit-boolean-short-circuit!
  [^MethodVisitor mv operator left-expr right-expr state-slot]
  (let [skip-label (Label.)
        false-label (Label.)
        end-label (Label.)
        left-type (emit-expr! mv left-expr state-slot)]
    (when-not (= :boolean left-type)
      (throw (ex-info "Logical operator requires boolean lhs"
                      {:operator operator :jvm-type left-type})))
    (case operator
      :and (.visitJumpInsn mv Opcodes/IFEQ false-label)
      :or (.visitJumpInsn mv Opcodes/IFNE skip-label)
      (throw (ex-info "Unsupported short-circuit operator"
                      {:operator operator})))
    (let [right-type (emit-expr! mv right-expr state-slot)]
      (when-not (= :boolean right-type)
        (throw (ex-info "Logical operator requires boolean rhs"
                        {:operator operator :jvm-type right-type}))))
    (case operator
      :and
      (do
        (.visitJumpInsn mv Opcodes/IFEQ false-label)
        (.visitInsn mv Opcodes/ICONST_1)
        (.visitJumpInsn mv Opcodes/GOTO end-label)
        (.visitLabel mv false-label)
        (.visitInsn mv Opcodes/ICONST_0)
        (.visitLabel mv end-label))

      :or
      (do
        (.visitJumpInsn mv Opcodes/IFNE skip-label)
        (.visitInsn mv Opcodes/ICONST_0)
        (.visitJumpInsn mv Opcodes/GOTO end-label)
        (.visitLabel mv skip-label)
        (.visitInsn mv Opcodes/ICONST_1)
        (.visitLabel mv end-label)))))

(defn- emit-bit-test!
  [^MethodVisitor mv left-expr right-expr state-slot]
  (let [true-label (Label.)
        end-label (Label.)]
    (emit-as-int! mv left-expr state-slot)
    (.visitInsn mv Opcodes/ICONST_1)
    (emit-as-int! mv right-expr state-slot)
    (.visitInsn mv Opcodes/ISHL)
    (.visitInsn mv Opcodes/IAND)
    (.visitJumpInsn mv Opcodes/IFNE true-label)
    (.visitInsn mv Opcodes/ICONST_0)
    (.visitJumpInsn mv Opcodes/GOTO end-label)
    (.visitLabel mv true-label)
    (.visitInsn mv Opcodes/ICONST_1)
    (.visitLabel mv end-label)))

(defn- emit-bit-set-like!
  "Leaves a 32-bit int on the stack; the caller widens to the Nex Integer (:long)."
  [^MethodVisitor mv operator left-expr right-expr state-slot]
  (emit-as-int! mv left-expr state-slot)
  (.visitInsn mv Opcodes/ICONST_1)
  (emit-as-int! mv right-expr state-slot)
  (.visitInsn mv Opcodes/ISHL)
  (case operator
    :bit-set (.visitInsn mv Opcodes/IOR)
    :bit-unset (do
                 (.visitInsn mv Opcodes/ICONST_M1)
                 (.visitInsn mv Opcodes/IXOR)
                 (.visitInsn mv Opcodes/IAND))
    (throw (ex-info "Unsupported bit-set-like operator"
                    {:operator operator}))))

(defn- emit-load-values-map!
  [^MethodVisitor mv state-slot]
  (.visitVarInsn mv Opcodes/ALOAD state-slot)
  (.visitFieldInsn mv
                   Opcodes/GETFIELD
                   repl-state-internal-name
                   "values"
                   "Ljava/lang/Object;")
  (.visitTypeInsn mv Opcodes/CHECKCAST atom-internal-name)
  (.visitMethodInsn mv
                    Opcodes/INVOKEVIRTUAL
                    atom-internal-name
                    "deref"
                    "()Ljava/lang/Object;"
                    false)
  (.visitTypeInsn mv Opcodes/CHECKCAST hashmap-internal-name))

(defn- emit-state-load-functions-map!
  [^MethodVisitor mv state-slot]
  (.visitVarInsn mv Opcodes/ALOAD state-slot)
  (.visitFieldInsn mv
                   Opcodes/GETFIELD
                   repl-state-internal-name
                   "functions"
                   "Ljava/lang/Object;")
  (.visitTypeInsn mv Opcodes/CHECKCAST atom-internal-name)
  (.visitMethodInsn mv
                    Opcodes/INVOKEVIRTUAL
                    atom-internal-name
                    "deref"
                    "()Ljava/lang/Object;"
                    false)
  (.visitTypeInsn mv Opcodes/CHECKCAST hashmap-internal-name))

(defn- emit-boxed-arg-array!
  [^MethodVisitor mv args state-slot]
  (.visitLdcInsn mv (int (count args)))
  (.visitTypeInsn mv Opcodes/ANEWARRAY "java/lang/Object")
  (doseq [[idx arg] (map-indexed vector args)]
    (.visitInsn mv Opcodes/DUP)
    (.visitLdcInsn mv (int idx))
    (let [emitted-type (emit-expr! mv arg state-slot)
          declared-type (:jvm-type arg)]
      ;; A Void-declared arg legitimately emits as Object: the low-level
      ;; builtin/concurrency call it lowers to reports a real Object jvm-type
      ;; rather than bare :void specifically so it leaves a genuine value on
      ;; the stack here (see emit-array-method-remove!, emit-concurrency-
      ;; return!, etc.) — not a mismatch.
      (when (and declared-type
                 (not= declared-type :void)
                 (not= emitted-type declared-type))
        (throw (ex-info "Argument emission type did not match IR declaration"
                        {:arg arg
                         :emitted-type emitted-type
                         :declared-type declared-type})))
      (when (contains? ir/primitive-jvm-types declared-type)
        (emit-box! mv declared-type)))
    (.visitInsn mv Opcodes/AASTORE)))

(defn- emit-boxed-expr!
  [^MethodVisitor mv expr state-slot]
  (let [jvm-type (emit-expr! mv expr state-slot)]
    (when (contains? ir/primitive-jvm-types jvm-type)
      (emit-box! mv jvm-type))
    (ir/object-jvm-type "java/lang/Object")))

(def ^:private scalar-nex-types
  "Nex types whose values are never a collection (see
   emit-boxed-expr-for-storage!)."
  #{"String" "Integer" "Integer64" "Real" "Boolean" "Char" "Byte" "Integer16" "Integer32"})

(defn- emit-boxed-expr-for-storage!
  "Like emit-boxed-expr!, but also runs the boxed value through the compiled
   backend's portable-value->compiled conversion before it is stored as an
   ArrayList element or a HashMap/LinkedHashSet key/value — i.e. everywhere a
   value is written into a compiled-native collection outside the
   emit-stack-coerce!/emit-unbox-or-cast-to-collection! path (array/map/set
   literals, and the Array/Map add/add_at/put/set methods).

   Needed because a value can reach this boundary with a static Nex type of
   Any (e.g. an element read out of an Array[Any], or the result of a
   backend-agnostic helper like json_parse) while still being a portable
   NexMap/NexSet at runtime; nothing upstream had a declared Map/Set type to
   convert against. portable-value->compiled is a no-op for every other kind
   of value, so calling it here unconditionally is safe."
  [^MethodVisitor mv expr state-slot]
  (emit-boxed-expr! mv expr state-slot)
  ;; A value statically typed as a built-in scalar can't be a portable map or
  ;; set, so it needs no conversion: skipping it saves a runtime call for each
  ;; String or Integer stored, which in a loop filling a map cost about as
  ;; much as the map itself.
  (when-not (or (contains? ir/primitive-jvm-types (:jvm-type expr))
                (contains? scalar-nex-types (:nex-type expr)))
    (emit-runtime-invoke-1! mv "portable-value->compiled")))

(defn- emit-array-literal!
  [^MethodVisitor mv expr state-slot]
  (.visitTypeInsn mv Opcodes/NEW arraylist-internal-name)
  (.visitInsn mv Opcodes/DUP)
  (.visitMethodInsn mv Opcodes/INVOKESPECIAL arraylist-internal-name "<init>" "()V" false)
  (doseq [element (:elements expr)]
    (.visitInsn mv Opcodes/DUP)
    (emit-boxed-expr-for-storage! mv element state-slot)
    (.visitMethodInsn mv
                      Opcodes/INVOKEVIRTUAL
                      arraylist-internal-name
                      "add"
                      "(Ljava/lang/Object;)Z"
                      false)
    (.visitInsn mv Opcodes/POP))
  (:jvm-type expr))

(defn- emit-map-literal!
  [^MethodVisitor mv expr state-slot]
  (.visitTypeInsn mv Opcodes/NEW linkedhashmap-internal-name)
  (.visitInsn mv Opcodes/DUP)
  (.visitMethodInsn mv Opcodes/INVOKESPECIAL linkedhashmap-internal-name "<init>" "()V" false)
  (doseq [{:keys [key value]} (:entries expr)]
    (.visitInsn mv Opcodes/DUP)
    (emit-boxed-expr-for-storage! mv key state-slot)
    (emit-boxed-expr-for-storage! mv value state-slot)
    (.visitMethodInsn mv
                      Opcodes/INVOKEVIRTUAL
                      hashmap-internal-name
                      "put"
                      "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
                      false)
    (.visitInsn mv Opcodes/POP))
  (:jvm-type expr))

(defn- emit-set-literal!
  [^MethodVisitor mv expr state-slot]
  (.visitTypeInsn mv Opcodes/NEW linkedhashset-internal-name)
  (.visitInsn mv Opcodes/DUP)
  (.visitMethodInsn mv Opcodes/INVOKESPECIAL linkedhashset-internal-name "<init>" "()V" false)
  (doseq [element (:elements expr)]
    (.visitInsn mv Opcodes/DUP)
    (emit-boxed-expr-for-storage! mv element state-slot)
    (.visitMethodInsn mv
                      Opcodes/INVOKEVIRTUAL
                      linkedhashset-internal-name
                      "add"
                      "(Ljava/lang/Object;)Z"
                      false)
    (.visitInsn mv Opcodes/POP))
  (:jvm-type expr))

(defn- emit-register-repl-fn!
  "Registers FN-NODE into the running program's functions map under
   KEY-NAME — see its caller, which registers under both FN-NODE's plain
   :name and its :qualified-name (when different) so a bare call to a
   non-colliding interned function AND a dot-qualified call to any interned
   function (nex.walker/resolve-qualified-function-calls already rewrote
   `trade.ship(x)` to a bare call naming \"trade.ship\" by the time this
   runs) each find the same registration under whichever name they call it
   by."
  [^MethodVisitor mv state-slot owner-internal-name key-name fn-node]
  (emit-state-load-functions-map! mv state-slot)
  (.visitLdcInsn mv ^String key-name)
  (.visitLdcInsn mv (Type/getObjectType owner-internal-name))
  (.visitLdcInsn mv ^String (:emitted-name fn-node))
  (.visitInsn mv Opcodes/ICONST_2)
  (.visitTypeInsn mv Opcodes/ANEWARRAY "java/lang/Class")
  (.visitInsn mv Opcodes/DUP)
  (.visitInsn mv Opcodes/ICONST_0)
  (.visitLdcInsn mv (Type/getObjectType repl-state-internal-name))
  (.visitInsn mv Opcodes/AASTORE)
  (.visitInsn mv Opcodes/DUP)
  (.visitInsn mv Opcodes/ICONST_1)
  (.visitLdcInsn mv (Type/getType "[Ljava/lang/Object;"))
  (.visitInsn mv Opcodes/AASTORE)
  (.visitMethodInsn mv
                    Opcodes/INVOKEVIRTUAL
                    "java/lang/Class"
                    "getDeclaredMethod"
                    "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;"
                    false)
  (.visitMethodInsn mv
                    Opcodes/INVOKEVIRTUAL
                    hashmap-internal-name
                    "put"
                    "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
                    false)
  (.visitInsn mv Opcodes/POP))

(defn- emit-convert!
  [^MethodVisitor mv {:keys [value binding target-type target-runtime temp-slot]} state-slot]
  (emit-runtime-var! mv "convert-value")
  (.visitVarInsn mv Opcodes/ALOAD state-slot)
  (let [value-type (emit-expr! mv value state-slot)]
    (when (contains? ir/primitive-jvm-types value-type)
      (emit-box! mv value-type)))
  (if (ir/ir-node? target-runtime)
    (do
      (let [target-type-jvm (emit-expr! mv target-runtime state-slot)]
        (when (contains? ir/primitive-jvm-types target-type-jvm)
          (emit-box! mv target-type-jvm))))
    (.visitLdcInsn mv ^String (if (map? target-type) (:base-type target-type) target-type)))
  (.visitMethodInsn mv
                    Opcodes/INVOKEVIRTUAL
                    var-internal-name
                    "invoke"
                    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
                    false)
  (.visitTypeInsn mv Opcodes/CHECKCAST "[Ljava/lang/Object;")
  (.visitVarInsn mv Opcodes/ASTORE temp-slot)

  (case (:kind binding)
    :local
    (do
      (.visitVarInsn mv Opcodes/ALOAD temp-slot)
      (.visitInsn mv Opcodes/ICONST_1)
      (.visitInsn mv Opcodes/AALOAD)
      (emit-unbox-or-cast! mv (:jvm-type binding))
      (.visitVarInsn mv (local-store-op (:jvm-type binding)) (:slot binding)))

    :top
    (do
      (emit-load-values-map! mv state-slot)
      (.visitLdcInsn mv ^String (:name binding))
      (.visitVarInsn mv Opcodes/ALOAD temp-slot)
      (.visitInsn mv Opcodes/ICONST_1)
      (.visitInsn mv Opcodes/AALOAD)
      (.visitMethodInsn mv
                        Opcodes/INVOKEVIRTUAL
                        hashmap-internal-name
                        "put"
                        "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
                        false)
      (.visitInsn mv Opcodes/POP))

    (throw (ex-info "Unsupported convert binding kind"
                    {:binding binding})))

  (.visitVarInsn mv Opcodes/ALOAD temp-slot)
  (.visitInsn mv Opcodes/ICONST_0)
  (.visitInsn mv Opcodes/AALOAD)
  (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/Boolean")
  (.visitMethodInsn mv
                    Opcodes/INVOKEVIRTUAL
                    "java/lang/Boolean"
                    "booleanValue"
                    "()Z"
                    false)
  :boolean)

(defn- emit-non-null-check!
  "Consume the reference on top of stack, pushing 1/0 for non-null/null."
  [^MethodVisitor mv]
  (let [true-label (Label.)
        end-label (Label.)]
    (.visitJumpInsn mv Opcodes/IFNONNULL true-label)
    (.visitInsn mv Opcodes/ICONST_0)
    (.visitJumpInsn mv Opcodes/GOTO end-label)
    (.visitLabel mv true-label)
    (.visitInsn mv Opcodes/ICONST_1)
    (.visitLabel mv end-label)))

;; `?<expr> as <name>`: unlike emit-convert! above, no runtime type-compatibility
;; check is needed — the typechecker already proved <expr>'s static type is
;; detachable, so the only question left at runtime is whether it's nil. <value>
;; is stashed in temp-slot (so it can be read twice — once to store into
;; <binding>'s slot, once for the null test — without stack-order juggling
;; around the two different binding :kind stores), evaluated exactly once.
(defn- emit-attached-test!
  [^MethodVisitor mv {:keys [value binding temp-slot]} state-slot]
  (let [value-type (emit-expr! mv value state-slot)]
    (when (contains? ir/primitive-jvm-types value-type)
      (emit-box! mv value-type)))
  (.visitVarInsn mv Opcodes/ASTORE temp-slot)

  ;; Each branch below loads its own copy from temp-slot rather than sharing
  ;; one pre-loaded value: :top's own sequence (map, key, value) needs the
  ;; value last, so a shared load-before-case (as emit-convert! above uses,
  ;; where both branches start from the same freshly-AALOAD'd array element)
  ;; would leave :local's leftover copy stranded under :top's [map key value],
  ;; corrupting the stack (VerifyError) once :top's own load re-pushes it.
  (case (:kind binding)
    :local
    (do
      (.visitVarInsn mv Opcodes/ALOAD temp-slot)
      (emit-unbox-or-cast! mv (:jvm-type binding))
      (.visitVarInsn mv (local-store-op (:jvm-type binding)) (:slot binding)))

    :top
    (do
      (emit-load-values-map! mv state-slot)
      (.visitLdcInsn mv ^String (:name binding))
      (.visitVarInsn mv Opcodes/ALOAD temp-slot)
      (.visitMethodInsn mv
                        Opcodes/INVOKEVIRTUAL
                        hashmap-internal-name
                        "put"
                        "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
                        false)
      (.visitInsn mv Opcodes/POP))

    (throw (ex-info "Unsupported attached-test binding kind"
                    {:binding binding})))

  (.visitVarInsn mv Opcodes/ALOAD temp-slot)
  (emit-non-null-check! mv)
  :boolean)

(declare emit-collection-method!)

(defn- emit-array-method-get!
  [^MethodVisitor mv {:keys [target args jvm-type]} state-slot]
  (emit-expr! mv target state-slot)
  (.visitTypeInsn mv Opcodes/CHECKCAST arraylist-internal-name)
  (emit-as-int! mv (first args) state-slot)
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL arraylist-internal-name "get" "(I)Ljava/lang/Object;" false)
  (emit-unbox-or-cast! mv jvm-type)
  jvm-type)

;; add/add_at/put/remove report a real Object jvm-type rather than :void, even
;; though their Nex-level return type is Void — same reasoning as
;; emit-expr-call-virtual!'s comment: a statement-position `emit-pop!` must
;; still pop the value these leave on the stack (ArrayList.add/set/remove's own
;; return, or a compensating ACONST_NULL for add_at, whose underlying
;; ArrayList.add(int,Object) is genuinely void), and an expression-position
;; caller (print/let/args needing a value) must have something real to read —
;; reporting bare :void here left the stack short by one value in exactly
;; that case (ASM's Frame.merge then throws NegativeArraySizeException at
;; compile time). The IR node's own `:jvm-type` field stays "Void" for
;; definite-assignment purposes elsewhere; only these functions' return value
;; lies.
(defn- emit-array-method-add!
  [^MethodVisitor mv {:keys [target args]} state-slot]
  (emit-expr! mv target state-slot)
  (.visitTypeInsn mv Opcodes/CHECKCAST arraylist-internal-name)
  (emit-boxed-expr-for-storage! mv (first args) state-slot)
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL arraylist-internal-name "add" "(Ljava/lang/Object;)Z" false)
  (emit-box! mv :boolean)
  (ir/object-jvm-type "java/lang/Object"))

(defn- emit-array-method-add-at!
  [^MethodVisitor mv {:keys [target args]} state-slot]
  (emit-expr! mv target state-slot)
  (.visitTypeInsn mv Opcodes/CHECKCAST arraylist-internal-name)
  (emit-as-int! mv (first args) state-slot)
  (emit-boxed-expr-for-storage! mv (second args) state-slot)
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL arraylist-internal-name "add" "(ILjava/lang/Object;)V" false)
  (.visitInsn mv Opcodes/ACONST_NULL)
  (ir/object-jvm-type "java/lang/Object"))

(defn- emit-array-method-put!
  [^MethodVisitor mv {:keys [target args]} state-slot]
  (emit-expr! mv target state-slot)
  (.visitTypeInsn mv Opcodes/CHECKCAST arraylist-internal-name)
  (emit-as-int! mv (first args) state-slot)
  (emit-boxed-expr-for-storage! mv (second args) state-slot)
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL arraylist-internal-name "set" "(ILjava/lang/Object;)Ljava/lang/Object;" false)
  (ir/object-jvm-type "java/lang/Object"))

(defn- emit-array-method-length!
  [^MethodVisitor mv {:keys [target jvm-type]} state-slot]
  (emit-expr! mv target state-slot)
  (.visitTypeInsn mv Opcodes/CHECKCAST arraylist-internal-name)
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL arraylist-internal-name "size" "()I" false)
  ;; size() is a 32-bit int; widen to the Nex Integer (:long) result.
  (emit-stack-coerce! mv :int jvm-type)
  jvm-type)

(defn- emit-array-method-is-empty!
  [^MethodVisitor mv {:keys [target]} state-slot]
  (emit-expr! mv target state-slot)
  (.visitTypeInsn mv Opcodes/CHECKCAST arraylist-internal-name)
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL arraylist-internal-name "isEmpty" "()Z" false)
  :boolean)

(defn- emit-array-method-contains!
  [^MethodVisitor mv {:keys [target args]} state-slot]
  (emit-runtime-call! mv "array-contains"
                      [(fn [] (emit-expr! mv target state-slot))
                       (fn [] (emit-boxed-expr! mv (first args) state-slot))])
  (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/Boolean")
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL "java/lang/Boolean" "booleanValue" "()Z" false)
  :boolean)

(defn- emit-array-method-index-of!
  [^MethodVisitor mv {:keys [target args jvm-type]} state-slot]
  (emit-runtime-call! mv "array-index-of"
                      [(fn [] (emit-expr! mv target state-slot))
                       (fn [] (emit-boxed-expr! mv (first args) state-slot))])
  (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/Number")
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL "java/lang/Number" "intValue" "()I" false)
  (emit-stack-coerce! mv :int jvm-type)
  jvm-type)

(defn- emit-array-method-remove!
  [^MethodVisitor mv {:keys [target args]} state-slot]
  (emit-expr! mv target state-slot)
  (.visitTypeInsn mv Opcodes/CHECKCAST arraylist-internal-name)
  (emit-as-int! mv (first args) state-slot)
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL arraylist-internal-name "remove" "(I)Ljava/lang/Object;" false)
  (ir/object-jvm-type "java/lang/Object"))

(defn- emit-array-method-reverse!
  [^MethodVisitor mv {:keys [target jvm-type]} state-slot]
  (.visitTypeInsn mv Opcodes/NEW arraylist-internal-name)
  (.visitInsn mv Opcodes/DUP)
  (emit-expr! mv target state-slot)
  (.visitTypeInsn mv Opcodes/CHECKCAST arraylist-internal-name)
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL arraylist-internal-name "reversed" "()Ljava/util/List;" false)
  (.visitMethodInsn mv Opcodes/INVOKESPECIAL arraylist-internal-name "<init>" "(Ljava/util/Collection;)V" false)
  jvm-type)

(defn- emit-array-method-slice!
  [^MethodVisitor mv {:keys [target args jvm-type]} state-slot]
  (emit-runtime-call! mv "array-slice"
                      [(fn [] (emit-expr! mv target state-slot))
                       (fn [] (emit-boxed-expr! mv (first args) state-slot))
                       (fn [] (emit-boxed-expr! mv (second args) state-slot))])
  (emit-unbox-or-cast! mv jvm-type)
  jvm-type)

(defn- emit-array-method-take!
  [^MethodVisitor mv {:keys [target args jvm-type]} state-slot]
  (emit-runtime-call! mv "array-take"
                      [(fn [] (emit-expr! mv target state-slot))
                       (fn [] (emit-boxed-expr! mv (first args) state-slot))])
  (emit-unbox-or-cast! mv jvm-type)
  jvm-type)

(defn- emit-array-method-drop!
  [^MethodVisitor mv {:keys [target args jvm-type]} state-slot]
  (emit-runtime-call! mv "array-drop"
                      [(fn [] (emit-expr! mv target state-slot))
                       (fn [] (emit-boxed-expr! mv (first args) state-slot))])
  (emit-unbox-or-cast! mv jvm-type)
  jvm-type)

(defn- emit-array-method-take-last!
  [^MethodVisitor mv {:keys [target args jvm-type]} state-slot]
  (emit-runtime-call! mv "array-take-last"
                      [(fn [] (emit-expr! mv target state-slot))
                       (fn [] (emit-boxed-expr! mv (first args) state-slot))])
  (emit-unbox-or-cast! mv jvm-type)
  jvm-type)

(defn- emit-array-method-drop-last!
  [^MethodVisitor mv {:keys [target args jvm-type]} state-slot]
  (emit-runtime-call! mv "array-drop-last"
                      [(fn [] (emit-expr! mv target state-slot))
                       (fn [] (emit-boxed-expr! mv (first args) state-slot))])
  (emit-unbox-or-cast! mv jvm-type)
  jvm-type)

(defn- emit-array-method-concat!
  [^MethodVisitor mv {:keys [target args jvm-type]} state-slot]
  (.visitTypeInsn mv Opcodes/NEW arraylist-internal-name)
  (.visitInsn mv Opcodes/DUP)
  (emit-expr! mv target state-slot)
  (.visitTypeInsn mv Opcodes/CHECKCAST arraylist-internal-name)
  (.visitMethodInsn mv Opcodes/INVOKESPECIAL arraylist-internal-name "<init>" "(Ljava/util/Collection;)V" false)
  (.visitInsn mv Opcodes/DUP)
  (emit-expr! mv (first args) state-slot)
  (.visitTypeInsn mv Opcodes/CHECKCAST "java/util/Collection")
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL arraylist-internal-name "addAll" "(Ljava/util/Collection;)Z" false)
  (.visitInsn mv Opcodes/POP)
  jvm-type)

(defn- emit-array-method-sort!
  [^MethodVisitor mv {:keys [target jvm-type] :as expr} state-slot]
  (let [arg-emitters (cond-> [(fn [] (.visitVarInsn mv Opcodes/ALOAD state-slot))
                              (fn [] (emit-expr! mv target state-slot))]
                       (first (:args expr))
                       (conj (fn [] (emit-boxed-expr! mv (first (:args expr)) state-slot))))]
    (emit-runtime-call! mv "array-sort" arg-emitters)
    (emit-unbox-or-cast! mv jvm-type)
    jvm-type))

(defn- emit-array-method-to-string!
  [^MethodVisitor mv {:keys [target jvm-type]} state-slot]
  (emit-runtime-call! mv "array-to-string"
                      [(fn [] (.visitVarInsn mv Opcodes/ALOAD state-slot))
                       (fn [] (emit-expr! mv target state-slot))])
  (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/String")
  jvm-type)

(defn- emit-array-method-equals!
  [^MethodVisitor mv {:keys [target args]} state-slot]
  (emit-runtime-call! mv "deep-equals"
                      [(fn [] (emit-boxed-expr! mv target state-slot))
                       (fn [] (emit-boxed-expr! mv (first args) state-slot))])
  (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/Boolean")
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL "java/lang/Boolean" "booleanValue" "()Z" false)
  :boolean)

(defn- emit-collection-method-hash!
  "`hash` on an Array, Map or Set: runtime any-hash, which reaches each
   element's own hash (a compiled object's override included), so equal
   collections hash equal."
  [^MethodVisitor mv {:keys [target jvm-type]} state-slot]
  (emit-runtime-call! mv "any-hash"
                      [(fn [] (.visitVarInsn mv Opcodes/ALOAD state-slot))
                       (fn [] (emit-boxed-expr! mv target state-slot))])
  (emit-unbox-or-cast! mv jvm-type)
  jvm-type)

(defn- emit-array-method-clone!
  [^MethodVisitor mv {:keys [target jvm-type]} state-slot]
  ;; deep-clone, not the stateless clone-value: it also copies the compiled
  ;; objects the collection holds, which clone-value would share.
  (emit-runtime-call! mv "deep-clone"
                      [(fn [] (.visitVarInsn mv Opcodes/ALOAD state-slot))
                       (fn [] (emit-boxed-expr! mv target state-slot))])
  (emit-unbox-or-cast! mv jvm-type)
  jvm-type)

(defn- emit-array-method-cursor!
  [^MethodVisitor mv {:keys [target jvm-type]} state-slot]
  (emit-runtime-call! mv "collection-cursor"
                      [(fn [] (.visitVarInsn mv Opcodes/ALOAD state-slot))
                       (fn [] (.visitLdcInsn mv "Array"))
                       (fn [] (emit-boxed-expr! mv target state-slot))])
  (emit-unbox-or-cast! mv jvm-type)
  jvm-type)

(defn- emit-collection-functional-method!
  "map, filter, fold, reduce, any, all, count and find on an Array, Map or
   Set: runtime collection-<method>, which is given the repl state so it can
   call the function argument (nex.types.builtins/functional-call)."
  [^MethodVisitor mv {:keys [target args method jvm-type]} state-slot]
  (emit-runtime-call! mv (str "collection-" method)
                      (into [(fn [] (.visitVarInsn mv Opcodes/ALOAD state-slot))
                             (fn [] (emit-boxed-expr! mv target state-slot))]
                            (map (fn [arg] (fn [] (emit-boxed-expr! mv arg state-slot))) args)))
  (emit-unbox-or-cast! mv jvm-type)
  jvm-type)

(def ^:private emit-functional-method-dispatch
  (into {} (map (fn [m] [m emit-collection-functional-method!])) bi/functional-method-names))

(defn- assert-direct-methods-in-sync!
  "Fails fast at namespace load if `dispatch-methods` — the method names a
   \"direct\" JVM bytecode-emission dispatch table implements — drifts from
   the canonical method set for `builtin-type` in nex.types.builtins, the
   authoritative source of what the type actually supports. Array/Map/Set/
   Task/Channel have no generic runtime-dispatch fallback (unlike scalar and
   cursor types), so any drift here is a guaranteed crash the first time a
   user calls the missing method on the compiled backend, not just a stray
   inconsistency — this is exactly the shape of bug that motivated the
   check (push/at/size/first/last used to exist here without a matching
   nex.types.builtins entry, and were unreachable dead aliases as a result)."
  [table-name builtin-type dispatch-methods]
  (let [canonical (set (keys (get bi/builtin-type-methods builtin-type)))
        emitted (set dispatch-methods)]
    (assert (= canonical emitted)
            (str table-name " is out of sync with nex.types.builtins " builtin-type
                 (when-let [extra (seq (set/difference emitted canonical))]
                   (str " — entries with no canonical method: " (sort extra)))
                 (when-let [missing (seq (set/difference canonical emitted))]
                   (str " — canonical methods with no direct emitter: " (sort missing)))))))

(def ^:private emit-array-method-dispatch
  "Array method name -> `(fn [mv expr state-slot] -> jvm-type)`: the primary
   dispatch table for `emit-array-method!`."
  (merge
  {"get"       emit-array-method-get!
   "add"       emit-array-method-add!
   "add_at"    emit-array-method-add-at!
   "put"       emit-array-method-put!
   "set"       (fn [mv expr state-slot] (emit-collection-method! mv (assoc expr :method "put") state-slot))
   "length"    emit-array-method-length!
   "is_empty"  emit-array-method-is-empty!
   "contains"  emit-array-method-contains!
   "index_of"  emit-array-method-index-of!
   "remove"    emit-array-method-remove!
   "reverse"   emit-array-method-reverse!
   "slice"     emit-array-method-slice!
   "take"      emit-array-method-take!
   "drop"      emit-array-method-drop!
   "take_last" emit-array-method-take-last!
   "drop_last" emit-array-method-drop-last!
   "concat"    emit-array-method-concat!
   "sort"      emit-array-method-sort!
   "to_string" emit-array-method-to-string!
   "equals"    emit-array-method-equals!
   "hash"      emit-collection-method-hash!
   "clone"     emit-array-method-clone!
   "cursor"    emit-array-method-cursor!}
   ;; map, filter, fold, ... (nex.types.builtins/functional-methods)
   emit-functional-method-dispatch))

(assert-direct-methods-in-sync!
 "emit-array-method-dispatch" :Array (keys emit-array-method-dispatch))

(defn- emit-array-method!
  [^MethodVisitor mv expr state-slot]
  (if-let [handler (get emit-array-method-dispatch (:method expr))]
    (handler mv expr state-slot)
    (throw (ex-info "Unsupported collection method emission"
                    {:expr expr}))))

(defn- emit-map-method-get!
  [^MethodVisitor mv {:keys [target args jvm-type]} state-slot]
  (emit-runtime-call! mv "map-get"
                      [(fn [] (.visitVarInsn mv Opcodes/ALOAD state-slot))
                       (fn [] (emit-expr! mv target state-slot))
                       (fn [] (emit-boxed-expr! mv (first args) state-slot))])
  (emit-unbox-or-cast! mv jvm-type)
  jvm-type)

(defn- emit-map-method-try-get!
  [^MethodVisitor mv {:keys [target args jvm-type]} state-slot]
  (emit-runtime-call! mv "map-try-get"
                      [(fn [] (.visitVarInsn mv Opcodes/ALOAD state-slot))
                       (fn [] (emit-expr! mv target state-slot))
                       (fn [] (emit-boxed-expr! mv (first args) state-slot))
                       (fn [] (emit-boxed-expr! mv (second args) state-slot))])
  (emit-unbox-or-cast! mv jvm-type)
  jvm-type)

(defn- emit-map-method-put!
  [^MethodVisitor mv {:keys [target args]} state-slot]
  (emit-expr! mv target state-slot)
  (.visitTypeInsn mv Opcodes/CHECKCAST hashmap-internal-name)
  (emit-boxed-expr-for-storage! mv (first args) state-slot)
  (emit-boxed-expr-for-storage! mv (second args) state-slot)
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL hashmap-internal-name "put" "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;" false)
  (ir/object-jvm-type "java/lang/Object"))

(defn- emit-map-method-size!
  [^MethodVisitor mv {:keys [target jvm-type]} state-slot]
  (emit-expr! mv target state-slot)
  (.visitTypeInsn mv Opcodes/CHECKCAST hashmap-internal-name)
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL hashmap-internal-name "size" "()I" false)
  (emit-stack-coerce! mv :int jvm-type)
  jvm-type)

(defn- emit-map-method-is-empty!
  [^MethodVisitor mv {:keys [target]} state-slot]
  (emit-expr! mv target state-slot)
  (.visitTypeInsn mv Opcodes/CHECKCAST hashmap-internal-name)
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL hashmap-internal-name "isEmpty" "()Z" false)
  :boolean)

(defn- emit-map-method-contains-key!
  [^MethodVisitor mv {:keys [target args]} state-slot]
  (emit-runtime-call! mv "map-contains-key"
                      [(fn [] (emit-expr! mv target state-slot))
                       (fn [] (emit-boxed-expr! mv (first args) state-slot))])
  (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/Boolean")
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL "java/lang/Boolean" "booleanValue" "()Z" false)
  :boolean)

(defn- emit-map-method-keys!
  [^MethodVisitor mv {:keys [target jvm-type]} state-slot]
  (.visitTypeInsn mv Opcodes/NEW arraylist-internal-name)
  (.visitInsn mv Opcodes/DUP)
  (emit-expr! mv target state-slot)
  (.visitTypeInsn mv Opcodes/CHECKCAST hashmap-internal-name)
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL hashmap-internal-name "keySet" "()Ljava/util/Set;" false)
  (.visitMethodInsn mv Opcodes/INVOKESPECIAL arraylist-internal-name "<init>" "(Ljava/util/Collection;)V" false)
  jvm-type)

(defn- emit-map-method-values!
  [^MethodVisitor mv {:keys [target jvm-type]} state-slot]
  (.visitTypeInsn mv Opcodes/NEW arraylist-internal-name)
  (.visitInsn mv Opcodes/DUP)
  (emit-expr! mv target state-slot)
  (.visitTypeInsn mv Opcodes/CHECKCAST hashmap-internal-name)
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL hashmap-internal-name "values" "()Ljava/util/Collection;" false)
  (.visitMethodInsn mv Opcodes/INVOKESPECIAL arraylist-internal-name "<init>" "(Ljava/util/Collection;)V" false)
  jvm-type)

(defn- emit-map-method-remove!
  [^MethodVisitor mv {:keys [target args]} state-slot]
  (emit-expr! mv target state-slot)
  (.visitTypeInsn mv Opcodes/CHECKCAST hashmap-internal-name)
  (emit-boxed-expr! mv (first args) state-slot)
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL hashmap-internal-name "remove" "(Ljava/lang/Object;)Ljava/lang/Object;" false)
  (ir/object-jvm-type "java/lang/Object"))

(defn- emit-map-method-to-string!
  [^MethodVisitor mv {:keys [target jvm-type]} state-slot]
  (emit-runtime-call! mv "map-to-string"
                      [(fn [] (.visitVarInsn mv Opcodes/ALOAD state-slot))
                       (fn [] (emit-expr! mv target state-slot))])
  (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/String")
  jvm-type)

(defn- emit-map-method-equals!
  [^MethodVisitor mv {:keys [target args]} state-slot]
  (emit-runtime-call! mv "deep-equals"
                      [(fn [] (emit-boxed-expr! mv target state-slot))
                       (fn [] (emit-boxed-expr! mv (first args) state-slot))])
  (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/Boolean")
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL "java/lang/Boolean" "booleanValue" "()Z" false)
  :boolean)

(defn- emit-map-method-clone!
  [^MethodVisitor mv {:keys [target jvm-type]} state-slot]
  ;; deep-clone, not the stateless clone-value: it also copies the compiled
  ;; objects the collection holds, which clone-value would share.
  (emit-runtime-call! mv "deep-clone"
                      [(fn [] (.visitVarInsn mv Opcodes/ALOAD state-slot))
                       (fn [] (emit-boxed-expr! mv target state-slot))])
  (emit-unbox-or-cast! mv jvm-type)
  jvm-type)

(defn- emit-map-method-cursor!
  [^MethodVisitor mv {:keys [target jvm-type]} state-slot]
  (emit-runtime-call! mv "collection-cursor"
                      [(fn [] (.visitVarInsn mv Opcodes/ALOAD state-slot))
                       (fn [] (.visitLdcInsn mv "Map"))
                       (fn [] (emit-boxed-expr! mv target state-slot))])
  (emit-unbox-or-cast! mv jvm-type)
  jvm-type)

(def ^:private emit-map-method-dispatch
  "Map method name -> `(fn [mv expr state-slot] -> jvm-type)`. \"set\" is a
   pure alias for \"put\", so it's an inline lambda rather than a named
   function of its own — same convention as `emit-array-method-dispatch`."
  (merge
  {"get"          emit-map-method-get!
   "try_get"      emit-map-method-try-get!
   "put"          emit-map-method-put!
   "set"          (fn [mv expr state-slot] (emit-collection-method! mv (assoc expr :method "put") state-slot))
   "size"         emit-map-method-size!
   "is_empty"     emit-map-method-is-empty!
   "contains_key" emit-map-method-contains-key!
   "keys"         emit-map-method-keys!
   "values"       emit-map-method-values!
   "remove"       emit-map-method-remove!
   "to_string"    emit-map-method-to-string!
   "equals"       emit-map-method-equals!
   "hash"         emit-collection-method-hash!
   "clone"        emit-map-method-clone!
   "cursor"       emit-map-method-cursor!}
   ;; map, filter, fold, ... (nex.types.builtins/functional-methods)
   emit-functional-method-dispatch))

(assert-direct-methods-in-sync!
 "emit-map-method-dispatch" :Map (keys emit-map-method-dispatch))

(defn- emit-map-method!
  [^MethodVisitor mv expr state-slot]
  (if-let [handler (get emit-map-method-dispatch (:method expr))]
    (handler mv expr state-slot)
    (throw (ex-info "Unsupported collection method emission"
                    {:expr expr}))))

(defn- emit-set-method-contains!
  [^MethodVisitor mv {:keys [target args]} state-slot]
  (emit-runtime-call! mv "set-contains"
                      [(fn [] (emit-expr! mv target state-slot))
                       (fn [] (emit-boxed-expr! mv (first args) state-slot))])
  (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/Boolean")
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL "java/lang/Boolean" "booleanValue" "()Z" false)
  :boolean)

;; Mutating, so -- unlike contains! above -- the value being stored gets the
;; same emit-boxed-expr-for-storage! treatment as Array.add/Map.put: it may
;; reach here with a static type of Any while still being a portable
;; NexMap/NexSet at runtime (see that function's docstring).
(defn- emit-set-method-add!
  [^MethodVisitor mv {:keys [target args]} state-slot]
  (emit-runtime-call! mv "set-add!"
                      [(fn [] (emit-expr! mv target state-slot))
                       (fn [] (emit-boxed-expr-for-storage! mv (first args) state-slot))])
  (ir/object-jvm-type "java/lang/Object"))

(defn- emit-set-method-remove!
  [^MethodVisitor mv {:keys [target args]} state-slot]
  (emit-runtime-call! mv "set-remove!"
                      [(fn [] (emit-expr! mv target state-slot))
                       (fn [] (emit-boxed-expr! mv (first args) state-slot))])
  (ir/object-jvm-type "java/lang/Object"))

;; union/difference/intersection/symmetric_difference are the same shape —
;; a two-arg runtime helper call, then unbox — differing only in which
;; helper they call.
(defn- emit-set-binary-op!
  [runtime-helper-name]
  (fn [^MethodVisitor mv {:keys [target args jvm-type]} state-slot]
    (emit-runtime-call! mv runtime-helper-name
                        [(fn [] (emit-expr! mv target state-slot))
                         (fn [] (emit-expr! mv (first args) state-slot))])
    (emit-unbox-or-cast! mv jvm-type)
    jvm-type))

(defn- emit-set-method-size!
  [^MethodVisitor mv {:keys [target jvm-type]} state-slot]
  (emit-expr! mv target state-slot)
  (.visitTypeInsn mv Opcodes/CHECKCAST linkedhashset-internal-name)
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL linkedhashset-internal-name "size" "()I" false)
  (emit-stack-coerce! mv :int jvm-type)
  jvm-type)

(defn- emit-set-method-is-empty!
  [^MethodVisitor mv {:keys [target]} state-slot]
  (emit-expr! mv target state-slot)
  (.visitTypeInsn mv Opcodes/CHECKCAST linkedhashset-internal-name)
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL linkedhashset-internal-name "isEmpty" "()Z" false)
  :boolean)

(defn- emit-set-method-to-array!
  [^MethodVisitor mv {:keys [target jvm-type]} state-slot]
  (emit-runtime-call! mv "set-to-array"
                      [(fn [] (emit-expr! mv target state-slot))])
  (emit-unbox-or-cast! mv jvm-type)
  jvm-type)

(defn- emit-set-method-to-string!
  [^MethodVisitor mv {:keys [target jvm-type]} state-slot]
  (emit-runtime-call! mv "set-to-string"
                      [(fn [] (.visitVarInsn mv Opcodes/ALOAD state-slot))
                       (fn [] (emit-expr! mv target state-slot))])
  (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/String")
  jvm-type)

(defn- emit-set-method-equals!
  [^MethodVisitor mv {:keys [target args]} state-slot]
  (emit-runtime-call! mv "deep-equals"
                      [(fn [] (emit-boxed-expr! mv target state-slot))
                       (fn [] (emit-boxed-expr! mv (first args) state-slot))])
  (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/Boolean")
  (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL "java/lang/Boolean" "booleanValue" "()Z" false)
  :boolean)

(defn- emit-set-method-clone!
  [^MethodVisitor mv {:keys [target jvm-type]} state-slot]
  ;; deep-clone, not the stateless clone-value: it also copies the compiled
  ;; objects the collection holds, which clone-value would share.
  (emit-runtime-call! mv "deep-clone"
                      [(fn [] (.visitVarInsn mv Opcodes/ALOAD state-slot))
                       (fn [] (emit-boxed-expr! mv target state-slot))])
  (emit-unbox-or-cast! mv jvm-type)
  jvm-type)

(defn- emit-set-method-cursor!
  [^MethodVisitor mv {:keys [target jvm-type]} state-slot]
  (emit-runtime-call! mv "collection-cursor"
                      [(fn [] (.visitVarInsn mv Opcodes/ALOAD state-slot))
                       (fn [] (.visitLdcInsn mv "Set"))
                       (fn [] (emit-boxed-expr! mv target state-slot))])
  (emit-unbox-or-cast! mv jvm-type)
  jvm-type)

(def ^:private emit-set-method-dispatch
  "Set method name -> `(fn [mv expr state-slot] -> jvm-type)`."
  (merge
  {"contains"             emit-set-method-contains!
   "add"                  emit-set-method-add!
   "remove"               emit-set-method-remove!
   "union"                (emit-set-binary-op! "set-union")
   "difference"           (emit-set-binary-op! "set-difference")
   "intersection"         (emit-set-binary-op! "set-intersection")
   "symmetric_difference" (emit-set-binary-op! "set-symmetric-difference")
   "size"                 emit-set-method-size!
   "is_empty"             emit-set-method-is-empty!
   "to_array"             emit-set-method-to-array!
   "to_string"            emit-set-method-to-string!
   "equals"               emit-set-method-equals!
   "hash"                 emit-collection-method-hash!
   "clone"                emit-set-method-clone!
   "cursor"               emit-set-method-cursor!}
   ;; map, filter, fold, ... (nex.types.builtins/functional-methods)
   emit-functional-method-dispatch))

(assert-direct-methods-in-sync!
 "emit-set-method-dispatch" :Set (keys emit-set-method-dispatch))

(defn- emit-set-method!
  [^MethodVisitor mv expr state-slot]
  (if-let [handler (get emit-set-method-dispatch (:method expr))]
    (handler mv expr state-slot)
    (throw (ex-info "Unsupported collection method emission"
                    {:expr expr}))))

(defn- emit-collection-method!
  [^MethodVisitor mv expr state-slot]
  (case (:collection-kind expr)
    :array (emit-array-method! mv expr state-slot)
    :map   (emit-map-method! mv expr state-slot)
    :set   (emit-set-method! mv expr state-slot)
    (throw (ex-info "Unsupported collection method emission"
                    {:expr expr}))))

(defn- emit-concurrency-return!
  "The runtime helper call always leaves exactly one boxed value on the stack
   (Var.invoke's descriptor always returns Object) even when the Nex-level
   return type is Void. Reporting bare :void here — as this used to — made a
   statement-position `emit-pop!` correctly discard that value, but left
   expression-position callers (print/let/args needing a value) with nothing
   to read once the emitted call was actually used as a value: the value was
   there but the tag lied, so downstream code assumed the stack was one short.
   Report the real Object jvm-type instead, same fix as
   emit-array-method-add!/-put!/-remove! and emit-map-method-put!/-remove!."
  [^MethodVisitor mv jvm-type]
  (if (= :void jvm-type)
    (ir/object-jvm-type "java/lang/Object")
    (do (emit-unbox-or-cast! mv jvm-type)
        jvm-type)))

;; Most Task/Channel methods take the receiver only (no user args) and
;; forward straight to a same-named runtime helper — differing only in
;; which helper.
(defn- emit-concurrency-target-only-op!
  [runtime-helper-name]
  (fn [^MethodVisitor mv {:keys [target jvm-type]} state-slot]
    (emit-runtime-call! mv runtime-helper-name
                        [(fn [] (emit-boxed-expr! mv target state-slot))])
    (emit-concurrency-return! mv jvm-type)))

(defn- emit-concurrency-task-await!
  [^MethodVisitor mv {:keys [target args jvm-type]} state-slot]
  (emit-runtime-call! mv "task-await-method"
                      (cond-> [(fn [] (emit-boxed-expr! mv target state-slot))]
                        (seq args) (conj (fn [] (emit-boxed-expr! mv (first args) state-slot)))))
  (emit-concurrency-return! mv jvm-type))

(defn- emit-concurrency-channel-send!
  [^MethodVisitor mv {:keys [target args jvm-type]} state-slot]
  (emit-runtime-call! mv "channel-send-method"
                      (cond-> [(fn [] (emit-boxed-expr! mv target state-slot))
                               (fn [] (emit-boxed-expr! mv (first args) state-slot))]
                        (= 2 (count args)) (conj (fn [] (emit-boxed-expr! mv (second args) state-slot)))))
  (emit-concurrency-return! mv jvm-type))

(defn- emit-concurrency-channel-try-send!
  [^MethodVisitor mv {:keys [target args jvm-type]} state-slot]
  (emit-runtime-call! mv "channel-try-send-method"
                      [(fn [] (emit-boxed-expr! mv target state-slot))
                       (fn [] (emit-boxed-expr! mv (first args) state-slot))])
  (emit-concurrency-return! mv jvm-type))

(defn- emit-concurrency-channel-receive!
  [^MethodVisitor mv {:keys [target args jvm-type]} state-slot]
  (emit-runtime-call! mv "channel-receive-method"
                      (cond-> [(fn [] (emit-boxed-expr! mv target state-slot))]
                        (seq args) (conj (fn [] (emit-boxed-expr! mv (first args) state-slot)))))
  (emit-concurrency-return! mv jvm-type))

(def ^:private emit-concurrency-method-dispatch
  "[concurrency-kind method] -> `(fn [mv expr state-slot] -> jvm-type)`.
   Most entries take the receiver only and forward to a same-named runtime
   helper, so `emit-concurrency-target-only-op!` builds those handlers from
   just the helper name; the four with their own argument shapes (task
   await, channel send/try_send/receive) get their own function."
  {[:task "await"]          emit-concurrency-task-await!
   [:task "cancel"]         (emit-concurrency-target-only-op! "task-cancel-method")
   [:task "is_done"]        (emit-concurrency-target-only-op! "task-is-done-method")
   [:task "is_cancelled"]   (emit-concurrency-target-only-op! "task-is-cancelled-method")
   [:channel "send"]        emit-concurrency-channel-send!
   [:channel "try_send"]    emit-concurrency-channel-try-send!
   [:channel "receive"]     emit-concurrency-channel-receive!
   [:channel "try_receive"] (emit-concurrency-target-only-op! "channel-try-receive-method")
   [:channel "close"]       (emit-concurrency-target-only-op! "channel-close-method")
   [:channel "is_closed"]   (emit-concurrency-target-only-op! "channel-is-closed-method")
   [:channel "capacity"]    (emit-concurrency-target-only-op! "channel-capacity-method")
   [:channel "size"]        (emit-concurrency-target-only-op! "channel-size-method")})

(assert-direct-methods-in-sync!
 "emit-concurrency-method-dispatch [:task ...]" :Task
 (->> emit-concurrency-method-dispatch keys (filter #(= :task (first %))) (map second)))
(assert-direct-methods-in-sync!
 "emit-concurrency-method-dispatch [:channel ...]" :Channel
 (->> emit-concurrency-method-dispatch keys (filter #(= :channel (first %))) (map second)))

(defn- emit-concurrency-method!
  [^MethodVisitor mv expr state-slot]
  (if-let [handler (get emit-concurrency-method-dispatch [(:concurrency-kind expr) (:method expr)])]
    (handler mv expr state-slot)
    (throw (ex-info "Unsupported concurrency method emission"
                    {:expr expr}))))

(defn- emit-expr-const!
  [^MethodVisitor mv expr _state-slot]
  (emit-const! mv expr)
  (:jvm-type expr))

(defn- emit-expr-local!
  [^MethodVisitor mv expr _state-slot]
  (mark-local-debug-before! mv (:slot expr))
  (.visitVarInsn mv (local-load-op (:jvm-type expr)) (:slot expr))
  (mark-local-debug-after! mv (:slot expr))
  (:jvm-type expr))

(defn- emit-old-value!
  "An `old` value (see emit-old-capture!): raise the exception its operand
   raised on entry, if any, else load the value recorded then."
  [^MethodVisitor mv {:keys [slot err-slot jvm-type]} _state-slot]
  (let [ok (Label.)]
    (.visitVarInsn mv Opcodes/ALOAD err-slot)
    (.visitJumpInsn mv Opcodes/IFNULL ok)
    (.visitVarInsn mv Opcodes/ALOAD err-slot)
    (.visitTypeInsn mv Opcodes/CHECKCAST throwable-internal-name)
    (.visitInsn mv Opcodes/ATHROW)
    (.visitLabel mv ok)
    (.visitVarInsn mv (local-load-op jvm-type) slot)
    jvm-type))

(defn- emit-expr-this!
  [^MethodVisitor mv expr _state-slot]
  (.visitVarInsn mv Opcodes/ALOAD 0)
  (:jvm-type expr))

(defn- emit-expr-new!
  [^MethodVisitor mv expr state-slot]
  (.visitTypeInsn mv Opcodes/NEW (:class expr))
  (.visitInsn mv Opcodes/DUP)
  (doseq [arg (:args expr)]
    (emit-expr! mv arg state-slot))
  (.visitMethodInsn mv Opcodes/INVOKESPECIAL (:class expr) "<init>" (:descriptor expr) false)
  ;; Hand the object the state that made it (see the __state__ field): the
  ;; emitted equals/hashCode need it and Java gives them no way to obtain it.
  (.visitInsn mv Opcodes/DUP)
  (.visitVarInsn mv Opcodes/ALOAD state-slot)
  (.visitFieldInsn mv Opcodes/PUTFIELD (:class expr) "__state__"
                   (str "L" repl-state-internal-name ";"))
  (:jvm-type expr))

(defn- emit-expr-top-get!
  [^MethodVisitor mv expr state-slot]
  (emit-load-values-map! mv state-slot)
  (.visitLdcInsn mv ^String (:name expr))
  (.visitMethodInsn mv
                    Opcodes/INVOKEVIRTUAL
                    hashmap-internal-name
                    "get"
                    "(Ljava/lang/Object;)Ljava/lang/Object;"
                    false)
  (emit-unbox-or-cast! mv (:jvm-type expr))
  (:jvm-type expr))

(defn- emit-byte-field-mask!
  "A Byte field is a signed JVM byte, which a load sign-extends: mask the
   value back to 0..255."
  [^MethodVisitor mv jvm-type]
  (when (= :u8 jvm-type)
    (.visitIntInsn mv Opcodes/SIPUSH 255)
    (.visitInsn mv Opcodes/IAND)))

(defn- emit-expr-field-get!
  [^MethodVisitor mv expr state-slot]
  (emit-expr! mv (:target expr) state-slot)
  (.visitTypeInsn mv Opcodes/CHECKCAST (:owner expr))
  (.visitFieldInsn mv
                   Opcodes/GETFIELD
                   (:owner expr)
                   (:field expr)
                   (desc/jvm-type->descriptor (:jvm-type expr)))
  (emit-byte-field-mask! mv (:jvm-type expr))
  (:jvm-type expr))

(defn- emit-expr-static-field-get!
  [^MethodVisitor mv expr _state-slot]
  (.visitFieldInsn mv
                   Opcodes/GETSTATIC
                   (:owner expr)
                   (:field expr)
                   (desc/jvm-type->descriptor (:jvm-type expr)))
  (emit-byte-field-mask! mv (:jvm-type expr))
  (:jvm-type expr))

(declare emit-expr-call-repl-fn-by-name!)

(defn- emit-expr-call-repl-fn!
  "A call of a free function. One the compiler resolved to a function of the
   same compiled file (:direct, see nex.lower/*direct-free-functions*) is an
   INVOKESTATIC of its typed method, each argument passed as the descriptor's
   type and the result converted to the type the call expects; any other is
   a lookup by name in the program's function table and a reflective call."
  [^MethodVisitor mv expr state-slot]
  (if-let [{:keys [owner method typed-descriptor]} (:direct expr)]
    (let [param-types (map descriptor-jvm-type (Type/getArgumentTypes ^String typed-descriptor))
          return-type (descriptor-jvm-type (Type/getReturnType ^String typed-descriptor))]
      (.visitVarInsn mv Opcodes/ALOAD state-slot)
      (doseq [[arg to] (map vector (:args expr) (rest param-types))]
        (emit-value-coerce! mv (emit-expr! mv arg state-slot) to))
      (.visitMethodInsn mv Opcodes/INVOKESTATIC owner (str method "$t") typed-descriptor false)
      ;; As in emit-typed-call-virtual!: a Void call still leaves a value.
      (if (= :void (:jvm-type expr))
        (do (emit-value-coerce! mv return-type (ir/object-jvm-type "java/lang/Object"))
            (ir/object-jvm-type "java/lang/Object"))
        (do (emit-value-coerce! mv return-type (:jvm-type expr))
            (:jvm-type expr))))
    (emit-expr-call-repl-fn-by-name! mv expr state-slot)))

(defn- emit-expr-call-repl-fn-by-name!
  [^MethodVisitor mv expr state-slot]
  (emit-state-load-functions-map! mv state-slot)
  (.visitLdcInsn mv ^String (:name expr))
  (.visitMethodInsn mv
                    Opcodes/INVOKEVIRTUAL
                    hashmap-internal-name
                    "get"
                    "(Ljava/lang/Object;)Ljava/lang/Object;"
                    false)
  (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/reflect/Method")
  (.visitInsn mv Opcodes/ACONST_NULL)
  (.visitInsn mv Opcodes/ICONST_2)
  (.visitTypeInsn mv Opcodes/ANEWARRAY "java/lang/Object")
  (.visitInsn mv Opcodes/DUP)
  (.visitInsn mv Opcodes/ICONST_0)
  (.visitVarInsn mv Opcodes/ALOAD state-slot)
  (.visitInsn mv Opcodes/AASTORE)
  (.visitInsn mv Opcodes/DUP)
  (.visitInsn mv Opcodes/ICONST_1)
  (emit-boxed-arg-array! mv (:args expr) state-slot)
  (.visitInsn mv Opcodes/AASTORE)
  (.visitMethodInsn mv
                    Opcodes/INVOKEVIRTUAL
                    "java/lang/reflect/Method"
                    "invoke"
                    "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;"
                    false)
  (emit-unbox-or-cast! mv (:jvm-type expr))
  ;; Same stack-effect vs. reported-type mismatch as emit-expr-call-virtual!
  ;; (see its comment): `Method.invoke` always returns a real
  ;; `Ljava/lang/Object;` — a boxed null for a genuinely Void-returning Nex
  ;; function — so a `:void` jvm-type here would make a statement-position
  ;; `emit-pop!` skip popping a value that is, in fact, on the stack.
  (if (= :void (:jvm-type expr))
    (ir/object-jvm-type "java/lang/Object")
    (:jvm-type expr)))

(defn- emit-typed-function-call!
  "A call of a function value whose static type gives it a typed descriptor
   (:typed-descriptor, see nex.lower/function-value-call-node), when scratch
   locals are at hand. The target and each argument, converted to the typed
   parameter's type, are evaluated once into scratch locals, in the order
   the boxed call evaluates them. When the target implements callN's T
   interface for that descriptor (a closure of exactly that signature, or a
   class inheriting Function that defines such a callN), the call is to its
   typed method, the arguments and result unboxed, which the JIT can inline.
   Anything else (a function passed by name, an interpreter object, a
   closure of another signature) goes to the runtime's
   invoke-function-object as before. Returns the result's JVM type."
  [^MethodVisitor mv expr state-slot]
  (let [target-ir (:target expr)
        arg-irs (:args expr)
        arity (count arg-irs)
        method-name (str "call" arity)
        typed-desc (:typed-descriptor expr)
        code (typed-dispatch-code typed-desc)
        t-iface (dispatch-interface-name "T" method-name arity code)
        param-types (map descriptor-jvm-type (rest (Type/getArgumentTypes ^String typed-desc)))
        return-type (descriptor-jvm-type (Type/getReturnType ^String typed-desc))
        void? (= :void (:jvm-type expr))
        boxed (Label.)
        end (Label.)
        target-slot (alloc-scratch! (ir/object-jvm-type "java/lang/Object"))
        arg-slots (mapv alloc-scratch! param-types)]
    (note-dispatch-key! ["T" method-name arity code])
    (emit-boxed-expr! mv target-ir state-slot)
    (.visitVarInsn mv Opcodes/ASTORE target-slot)
    (doseq [[arg t slot] (map vector arg-irs param-types arg-slots)]
      (emit-value-coerce! mv (emit-expr! mv arg state-slot) t)
      (.visitVarInsn mv (local-store-op t) slot))
    ;; The typed call.
    (.visitVarInsn mv Opcodes/ALOAD target-slot)
    (.visitTypeInsn mv Opcodes/INSTANCEOF t-iface)
    (.visitJumpInsn mv Opcodes/IFEQ boxed)
    (.visitVarInsn mv Opcodes/ALOAD target-slot)
    (.visitTypeInsn mv Opcodes/CHECKCAST t-iface)
    (.visitVarInsn mv Opcodes/ALOAD state-slot)
    (doseq [[t slot] (map vector param-types arg-slots)]
      (.visitVarInsn mv (local-load-op t) slot))
    (.visitMethodInsn mv Opcodes/INVOKEINTERFACE t-iface
                      (str "__method_" method-name "$arity" arity "$t") typed-desc true)
    (if void?
      (.visitInsn mv (if (#{:long :double} return-type) Opcodes/POP2 Opcodes/POP))
      (emit-value-coerce! mv return-type (:jvm-type expr)))
    (.visitJumpInsn mv Opcodes/GOTO end)
    ;; Boxed: the runtime, as emit-expr-call-function! calls it.
    (.visitLabel mv boxed)
    (emit-runtime-var! mv "invoke-function-object")
    (.visitVarInsn mv Opcodes/ALOAD state-slot)
    (.visitVarInsn mv Opcodes/ALOAD target-slot)
    (.visitLdcInsn mv (int arity))
    (.visitTypeInsn mv Opcodes/ANEWARRAY "java/lang/Object")
    (doseq [[i t slot] (map vector (range) param-types arg-slots)]
      (.visitInsn mv Opcodes/DUP)
      (.visitLdcInsn mv (int i))
      (.visitVarInsn mv (local-load-op t) slot)
      (emit-value-coerce! mv t (ir/object-jvm-type "java/lang/Object"))
      (.visitInsn mv Opcodes/AASTORE))
    (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL var-internal-name "invoke"
                      "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;" false)
    (if void?
      (.visitInsn mv Opcodes/POP)
      (emit-unbox-or-cast! mv (:jvm-type expr)))
    (.visitLabel mv end)
    (if void? :void (:jvm-type expr))))

(declare emit-boxed-function-call!)

(defn- emit-expr-call-function!
  [^MethodVisitor mv expr state-slot]
  (if (and (:typed-descriptor expr) *scratch-slot*)
    (emit-typed-function-call! mv expr state-slot)
    (emit-boxed-function-call! mv expr state-slot)))

(defn- emit-boxed-function-call!
  [^MethodVisitor mv expr state-slot]
  (emit-runtime-var! mv "invoke-function-object")
  (.visitVarInsn mv Opcodes/ALOAD state-slot)
  (emit-boxed-expr! mv (:target expr) state-slot)
  (emit-boxed-arg-array! mv (:args expr) state-slot)
  (.visitMethodInsn mv
                    Opcodes/INVOKEVIRTUAL
                    var-internal-name
                    "invoke"
                    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
                    false)
  (if (= :void (:jvm-type expr))
    (do (.visitInsn mv Opcodes/POP) :void)
    (do
      (emit-unbox-or-cast! mv (:jvm-type expr))
      (:jvm-type expr))))

(defn- descriptor-jvm-type
  "The IR JVM type of an ASM Type in a typed method descriptor."
  [^Type t]
  (condp = (.getSort t)
    Type/LONG :long
    Type/DOUBLE :double
    Type/BOOLEAN :boolean
    Type/CHAR :char
    ;; A typed descriptor has an int or short only for an Integer32 or
    ;; Integer16 (nex.lower/typed-descriptor-by-type).
    Type/INT :i32
    Type/SHORT :i16
    (ir/object-jvm-type (.getInternalName t))))

(declare emit-expr-call-virtual-boxed!)

(defn- emit-typed-call-virtual!
  "A direct call of a routine's typed method (:typed-descriptor): each
   argument passed as the descriptor's type, unboxed where it is a
   primitive, and the result converted to the type the call expects."
  [^MethodVisitor mv expr state-slot]
  (let [descriptor (:typed-descriptor expr)
        param-types (map descriptor-jvm-type (Type/getArgumentTypes ^String descriptor))
        return-type (descriptor-jvm-type (Type/getReturnType ^String descriptor))]
    (emit-expr! mv (:target expr) state-slot)
    (.visitTypeInsn mv Opcodes/CHECKCAST (:owner expr))
    (.visitVarInsn mv Opcodes/ALOAD state-slot)
    (doseq [[arg to] (map vector (:args expr) (rest param-types))]
      (emit-value-coerce! mv (emit-expr! mv arg state-slot) to))
    (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL (:owner expr) (:method expr) descriptor false)
    (if (= :void (:jvm-type expr))
      (do (emit-value-coerce! mv return-type (ir/object-jvm-type "java/lang/Object"))
          (ir/object-jvm-type "java/lang/Object"))
      (do (emit-value-coerce! mv return-type (:jvm-type expr))
          (:jvm-type expr)))))

(defn- emit-expr-call-virtual!
  [^MethodVisitor mv expr state-slot]
  (if (:typed-descriptor expr)
    (emit-typed-call-virtual! mv expr state-slot)
    (emit-expr-call-virtual-boxed! mv expr state-slot)))

(defn- emit-expr-call-virtual-boxed!
  [^MethodVisitor mv expr state-slot]
  (emit-expr! mv (:target expr) state-slot)
  (.visitTypeInsn mv Opcodes/CHECKCAST (:owner expr))
  (.visitVarInsn mv Opcodes/ALOAD state-slot)
  (emit-boxed-arg-array! mv (:args expr) state-slot)
  (.visitMethodInsn mv
                    Opcodes/INVOKEVIRTUAL
                    (:owner expr)
                    (:method expr)
                    (:descriptor expr)
                    false)
  (emit-unbox-or-cast! mv (:jvm-type expr))
  ;; `:descriptor` here is always the uniform REPL-style
  ;; `(...)Ljava/lang/Object;` shape (see `desc/repl-instance-method-
  ;; descriptor`), regardless of the callee's Nex-level return type — a Void
  ;; Nex method still compiles to a real JVM method that pushes a boxed
  ;; `null` (see `emit-instance-fn-method!`'s unconditional
  ;; ACONST_NULL/ARETURN epilogue). So INVOKEVIRTUAL always leaves exactly
  ;; one value on the stack here, even when `(:jvm-type expr)` is `:void` —
  ;; reporting `:void` upward would make a statement-position `emit-pop!`
  ;; skip popping that very real value, leaking it (a `Frame.merge`
  ;; ArrayIndexOutOfBoundsException from ASM's stack-map-frame computation
  ;; once enough leak accumulates across a loop). Report the true stack
  ;; effect instead; `:void` stays accurate for definite-assignment/type
  ;; purposes everywhere else in the compiler, which reason about the IR
  ;; node's `:jvm-type` field directly, not this function's return value.
  (if (= :void (:jvm-type expr))
    (ir/object-jvm-type "java/lang/Object")
    (:jvm-type expr)))

(defn- emit-expr-call-super-java!
  [^MethodVisitor mv expr state-slot]
  (emit-expr! mv (:target expr) state-slot)
  (doseq [arg (:args expr)]
    (emit-expr! mv arg state-slot))
  (.visitMethodInsn mv Opcodes/INVOKESPECIAL (:owner expr) (:method expr) (:descriptor expr) false)
  (let [java-kind (get primitive-class->jvm-type (:java-return-class expr))]
    (cond
      (= java-kind :void)
      ;; The internal calling convention represents Void as a null Object; a
      ;; bare call statement pops it, an expression context sees the same
      ;; nil any other Void-returning Nex call would.
      (.visitInsn mv Opcodes/ACONST_NULL)

      ;; A Java char is a Nex Char, a NexChar.
      (= java-kind :char)
      (emit-char-box! mv)

      java-kind
      (let [{:keys [box-owner box-desc]} (get primitive-box-info java-kind)]
        (.visitMethodInsn mv Opcodes/INVOKESTATIC box-owner "valueOf" box-desc false))

      ;; A Java String is a Nex String in the form its text calls for.
      (#{String CharSequence} (:java-return-class expr))
      (emit-runtime-invoke-1! mv "make-nex-string")

      ;; A reference return is already Object-shaped on the stack — no
      ;; conversion needed, matching Nex's own boxed-everything internal
      ;; representation.
      :else nil))
  ;; Same stack-effect vs. reported-type mismatch as emit-expr-call-virtual!/
  ;; emit-expr-call-repl-fn! — the cond above guarantees a real value is on
  ;; the stack in every case, including the compensating ACONST_NULL for a
  ;; genuinely void Java method, so reporting `:void` upward would still let
  ;; a statement-position `emit-pop!` skip popping it. Currently dead
  ;; (`lower-java-super-call` hardcodes `:jvm-type` to Any's Object type,
  ;; never :void), but keep this in step with the other two call sites so a
  ;; future void-aware Java-return mapping doesn't silently reopen the leak.
  (if (= :void (:jvm-type expr))
    (ir/object-jvm-type "java/lang/Object")
    (:jvm-type expr)))

(defn- emit-expr-call-runtime!
  [^MethodVisitor mv expr state-slot]
  (or (emit-direct-runtime-helper-call! mv expr state-slot)
      (do
        (emit-runtime-var! mv "invoke-builtin")
        (.visitVarInsn mv Opcodes/ALOAD state-slot)
        (.visitLdcInsn mv ^String (:helper expr))
        (emit-boxed-arg-array! mv (:args expr) state-slot)
        (.visitMethodInsn mv
                          Opcodes/INVOKEVIRTUAL
                          var-internal-name
                          "invoke"
                          "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
                          false)
        (if (= :void (:jvm-type expr))
          (do (.visitInsn mv Opcodes/POP) :void)
          (do (emit-unbox-or-cast! mv (:jvm-type expr))
              (:jvm-type expr))))))

(defn- emit-expr-unary!
  [^MethodVisitor mv expr state-slot]
  (let [operand-type (emit-expr! mv (:expr expr) state-slot)]
    (case (:operator expr)
      :not
      (do
        (when-not (= :boolean operand-type)
          (throw (ex-info "Boolean not requires boolean operand"
                          {:expr expr :jvm-type operand-type})))
        (.visitInsn mv Opcodes/ICONST_1)
        (.visitInsn mv Opcodes/IXOR)
        (:jvm-type expr))

      :bit-not
      (do
        ;; 32-bit bitwise island (see emit-binary!): narrow the operand to int,
        ;; complement, then widen the result back to Nex Integer (:long).
        (emit-stack-coerce! mv operand-type :int)
        (.visitInsn mv Opcodes/ICONST_M1)
        (.visitInsn mv Opcodes/IXOR)
        (emit-stack-coerce! mv :int (:jvm-type expr))
        (:jvm-type expr))

      (do
        (when-not (= operand-type (:jvm-type expr))
          (throw (ex-info "Unary operand lowered to unexpected JVM type"
                          {:expr expr
                           :operand-jvm-type operand-type
                           :expr-jvm-type (:jvm-type expr)})))
        ;; Checked negation matches the interpreter: -Long.MIN_VALUE overflows
        ;; and must raise rather than wrap back to Long.MIN_VALUE (LNEG).
        (if (and (= :neg (:operator expr)) (= :long (:jvm-type expr)))
          (.visitMethodInsn mv Opcodes/INVOKESTATIC "java/lang/Math" "negateExact" "(J)J" false)
          (.visitInsn mv (or (unary-opcode (:operator expr) (:jvm-type expr))
                             (throw (ex-info "Unsupported unary opcode emission"
                                             {:operator (:operator expr)
                                              :jvm-type (:jvm-type expr)
                                              :expr expr})))))
        (:jvm-type expr)))))

(defn- emit-expr-if!
  [^MethodVisitor mv expr state-slot]
  (let [else-label (Label.)
        end-label (Label.)
        test-type (emit-expr! mv (:test expr) state-slot)
        then-exprs (:then expr)
        else-exprs (:else expr)]
    (when-not (= :boolean test-type)
      (throw (ex-info "If test did not lower to boolean"
                      {:expr expr :test-jvm-type test-type})))
    (when (or (not= 1 (count then-exprs))
              (not= 1 (count else-exprs)))
      (throw (ex-info "If emission expects one expression per branch"
                      {:expr expr})))
    (.visitJumpInsn mv Opcodes/IFEQ else-label)
    (let [result-type (:jvm-type expr)
          then-type (emit-expr! mv (first then-exprs) state-slot)
          else-type (do
                      (emit-stack-coerce! mv then-type result-type)
                      (.visitJumpInsn mv Opcodes/GOTO end-label)
                      (.visitLabel mv else-label)
                      (let [emitted-else-type (emit-expr! mv (first else-exprs) state-slot)]
                        (emit-stack-coerce! mv emitted-else-type result-type)
                        emitted-else-type))]
      (.visitLabel mv end-label)
      result-type)))

(declare ^:private emit-stmt!)

(defn- emit-expr-seq!
  [^MethodVisitor mv expr state-slot]
  (doseq [stmt (:stmts expr)]
    (emit-stmt! mv stmt state-slot))
  (emit-expr! mv (:expr expr) state-slot))

(def ^:private emit-expr-dispatch
  "IR node `:op` -> `(fn [mv expr state-slot] -> jvm-type)`: the primary
   dispatch table for `emit-expr!`. `emit-binary!`/`emit-compare!` are only
   forward-declared this early in the file (their own defns come later) —
   wrapped for the same reason `infer-type-dispatch`'s `:call` entry in
   lower.clj is; every other entry here is already defined above this
   point, so it's referenced bare."
  {:const              emit-expr-const!
   :array-literal      emit-array-literal!
   :map-literal        emit-map-literal!
   :set-literal        emit-set-literal!
   :local              emit-expr-local!
   :this               emit-expr-this!
   :new                emit-expr-new!
   :top-get            emit-expr-top-get!
   :field-get          emit-expr-field-get!
   :static-field-get   emit-expr-static-field-get!
   :call-repl-fn       emit-expr-call-repl-fn!
   :call-function      emit-expr-call-function!
   :call-virtual       emit-expr-call-virtual!
   :call-super-java    emit-expr-call-super-java!
   :java-arg-box       (fn [mv expr state-slot] (emit-expr-java-arg-box! mv expr state-slot))
   :call-runtime       emit-expr-call-runtime!
   :collection-method  emit-collection-method!
   :concurrency-method emit-concurrency-method!
   :convert            emit-convert!
   :attached-test      emit-attached-test!
   :unary              emit-expr-unary!
   :binary             (fn [mv expr state-slot] (emit-binary! mv expr state-slot))
   :compare            (fn [mv expr state-slot] (emit-compare! mv expr state-slot))
   :if                 emit-expr-if!
   :seq-expr           (fn [mv expr state-slot] (emit-expr-seq! mv expr state-slot))
   :old-value          emit-old-value!})

(defn- emit-expr!
  [^MethodVisitor mv expr state-slot]
  (if-let [handler (get emit-expr-dispatch (:op expr))]
    (handler mv expr state-slot)
    (throw (ex-info "Unsupported IR expression emission"
                    {:expr expr :op (:op expr)}))))

(defn- emit-binary!
  [^MethodVisitor mv expr state-slot]
  (cond
    (#{:and :or} (:operator expr))
    (do
      (emit-boolean-short-circuit! mv (:operator expr) (:left expr) (:right expr) state-slot)
      (:jvm-type expr))

    ;; Bitwise ops form a 32-bit island: the interpreter masks them to int32
    ;; (types/runtime.clj), so the compiler narrows the Nex Integer (:long)
    ;; operands to int, computes in int, then widens the result back to :long.
    (= :bit-rotl (:operator expr))
    (do
      (emit-as-int! mv (:left expr) state-slot)
      (emit-as-int! mv (:right expr) state-slot)
      (.visitMethodInsn mv
                        Opcodes/INVOKESTATIC
                        "java/lang/Integer"
                        "rotateLeft"
                        "(II)I"
                        false)
      (emit-stack-coerce! mv :int (:jvm-type expr))
      (:jvm-type expr))

    (= :bit-rotr (:operator expr))
    (do
      (emit-as-int! mv (:left expr) state-slot)
      (emit-as-int! mv (:right expr) state-slot)
      (.visitMethodInsn mv
                        Opcodes/INVOKESTATIC
                        "java/lang/Integer"
                        "rotateRight"
                        "(II)I"
                        false)
      (emit-stack-coerce! mv :int (:jvm-type expr))
      (:jvm-type expr))

    (= :bit-test (:operator expr))
    (do
      (emit-bit-test! mv (:left expr) (:right expr) state-slot)
      (:jvm-type expr))

    (#{:bit-set :bit-unset} (:operator expr))
    (do
      (emit-bit-set-like! mv (:operator expr) (:left expr) (:right expr) state-slot)
      (emit-stack-coerce! mv :int (:jvm-type expr))
      (:jvm-type expr))

    (#{:bit-shl :bit-shr :bit-ushr :bit-and :bit-or :bit-xor} (:operator expr))
    (do
      (emit-as-int! mv (:left expr) state-slot)
      (emit-as-int! mv (:right expr) state-slot)
      (.visitInsn mv (binary-opcode (:operator expr) :int expr))
      (emit-stack-coerce! mv :int (:jvm-type expr))
      (:jvm-type expr))

    :else
    (let [left-type (emit-expr! mv (:left expr) state-slot)
          operand-type (or (numeric-promotion-jvm-type left-type (:jvm-type expr))
                           (:jvm-type expr))]
      (emit-stack-coerce! mv left-type operand-type)
      (let [right-type (emit-expr! mv (:right expr) state-slot)]
        (emit-stack-coerce! mv right-type operand-type)
        (when-not (= operand-type (:jvm-type expr))
          (throw (ex-info "Binary operand promotion disagrees with result JVM type"
                          {:expr expr
                           :operand-jvm-type operand-type
                           :result-jvm-type (:jvm-type expr)
                           :left-jvm-type left-type
                           :right-jvm-type right-type})))
        (or (emit-checked-long-binary! mv (:operator expr) operand-type)
            (.visitInsn mv (binary-opcode (:operator expr) operand-type expr))))
      (:jvm-type expr))))

(defn- emit-compare!
  [^MethodVisitor mv expr state-slot]
  (let [operator (:operator expr)]
    (cond
      ;; Compiler-internal reference identity on two object operands (see
      ;; nex.lower/overridable-self-call-ir): a bare IF_ACMPEQ, no runtime call.
      (= :ref-eq operator)
      (do
        (emit-boxed-expr! mv (:left expr) state-slot)
        (emit-boxed-expr! mv (:right expr) state-slot)
        (emit-object-compare! mv :eq))

      (#{:ident-eq :ident-neq} operator)
      (do
        (emit-runtime-var! mv "identity-equals")
        (emit-boxed-expr! mv (:left expr) state-slot)
        (emit-boxed-expr! mv (:right expr) state-slot)
        (.visitMethodInsn mv
                          Opcodes/INVOKEVIRTUAL
                          var-internal-name
                          "invoke"
                          "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
                          false)
        (emit-unbox-or-cast! mv :boolean)
        (when (= :ident-neq operator)
          (.visitInsn mv Opcodes/ICONST_1)
          (.visitInsn mv Opcodes/IXOR)))

      :else
      (let [declared-left-type (:jvm-type (:left expr))
            declared-right-type (:jvm-type (:right expr))
            compare-type (or (numeric-promotion-jvm-type declared-left-type declared-right-type)
                             (when (and (#{:eq :neq} operator)
                                        (or (ir/object-jvm-type? declared-left-type)
                                            (ir/object-jvm-type? declared-right-type)))
                               (ir/object-jvm-type "java/lang/Object"))
                             (when (and (ir/object-jvm-type? declared-left-type)
                                        (ir/object-jvm-type? declared-right-type))
                               (ir/object-jvm-type "java/lang/Object"))
                             (when (= declared-left-type declared-right-type) declared-left-type))
            ;; Two values of one sized type (a `case` on one) compare as the
            ;; JVM ints they are.
            compare-type (if (ir/sized-jvm-type? compare-type) :int compare-type)]
        (when-not compare-type
          (throw (ex-info "Compare operands lowered to incompatible JVM types"
                          {:expr expr
                           :left-jvm-type declared-left-type
                           :right-jvm-type declared-right-type})))
        (if (and (ir/object-jvm-type? compare-type)
                 (not (#{:eq :neq} operator)))
          (do
            (emit-runtime-var! mv "runtime-compare-values")
            (.visitVarInsn mv Opcodes/ALOAD state-slot)
            (emit-boxed-expr! mv (:left expr) state-slot)
            (emit-boxed-expr! mv (:right expr) state-slot)
            (.visitMethodInsn mv
                              Opcodes/INVOKEVIRTUAL
                              var-internal-name
                              "invoke"
                              "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
                              false)
            (emit-unbox-or-cast! mv :int)
            (.visitInsn mv Opcodes/ICONST_0)
            (emit-numeric-compare! mv operator :int))
          (if (ir/object-jvm-type? compare-type)
            (do
              ;; `=`/`/=` on objects: honour a class's `equals` override, else
              ;; structural. value-equals needs the repl state to dispatch the
              ;; (reflective) user method, like runtime-compare-values above.
              (emit-runtime-var! mv "value-equals")
              (.visitVarInsn mv Opcodes/ALOAD state-slot)
              (emit-boxed-expr! mv (:left expr) state-slot)
              (emit-boxed-expr! mv (:right expr) state-slot)
              (.visitMethodInsn mv
                                Opcodes/INVOKEVIRTUAL
                                var-internal-name
                                "invoke"
                                "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
                                false)
              (emit-unbox-or-cast! mv :boolean)
              (when (= :neq operator)
                (.visitInsn mv Opcodes/ICONST_1)
                (.visitInsn mv Opcodes/IXOR)))
            (do
              (let [left-type (emit-expr! mv (:left expr) state-slot)]
                (emit-stack-coerce! mv left-type compare-type))
              (let [right-type (emit-expr! mv (:right expr) state-slot)]
                (emit-stack-coerce! mv right-type compare-type))
              (cond
                (#{:int :boolean :char} compare-type)
                (emit-numeric-compare! mv operator compare-type)

                (#{:long :double} compare-type)
                (emit-long-or-double-compare! mv operator compare-type)

                (ir/object-jvm-type? compare-type)
                (emit-object-compare! mv operator)

                :else
                (throw (ex-info "Unsupported compare emission type"
                                {:expr expr :jvm-type compare-type}))))))))
    (:jvm-type expr)))

(defn- emit-pop!
  [^MethodVisitor mv jvm-type]
  (when-not (= :void jvm-type)
    (.visitInsn mv
                (if (#{:long :double} jvm-type)
                  Opcodes/POP2
                  Opcodes/POP))))

(def ^:dynamic *typed-return*
  "The JVM type a `return` in the method being emitted returns: bound while
   a routine's typed method (see emit-typed-routine-methods!) is emitted;
   otherwise nil, and a return is a boxed Object."
  nil)

(defn- return-op
  [jvm-type]
  (cond
    (#{:int :boolean :char :u8 :i16 :i32} jvm-type) Opcodes/IRETURN
    (= :long jvm-type) Opcodes/LRETURN
    (= :double jvm-type) Opcodes/DRETURN
    :else Opcodes/ARETURN))

(defn- emit-return!
  [^MethodVisitor mv expr state-slot]
  (let [jvm-type (emit-expr! mv expr state-slot)]
    (if-let [typed *typed-return*]
      (do (emit-value-coerce! mv jvm-type typed)
          (.visitInsn mv (return-op typed)))
      (do (when (contains? ir/primitive-jvm-types jvm-type)
            (emit-box! mv jvm-type))
          (.visitInsn mv Opcodes/ARETURN)))))

(defn- emit-raise!
  [^MethodVisitor mv expr builtin state-slot]
  (let [jvm-type (emit-expr! mv expr state-slot)]
    (when (contains? ir/primitive-jvm-types jvm-type)
      (emit-box! mv jvm-type))
    (if builtin
      (do (.visitLdcInsn mv ^String builtin)
          (emit-runtime-invoke-2! mv "make-builtin-failure"))
      (do (.visitVarInsn mv Opcodes/ALOAD state-slot)
          (.visitInsn mv Opcodes/SWAP)
          (emit-runtime-invoke-2! mv "make-raised-exception-in")))
    (.visitTypeInsn mv Opcodes/CHECKCAST throwable-internal-name)
    (.visitInsn mv Opcodes/ATHROW)))

(defn- emit-retry!
  [^MethodVisitor mv]
  (emit-runtime-invoke-0! mv "make-retry-signal")
  (.visitTypeInsn mv Opcodes/CHECKCAST throwable-internal-name)
  (.visitInsn mv Opcodes/ATHROW))

(defn- emit-assert!
  [^MethodVisitor mv {:keys [kind label label-expr expr] :as stmt} state-slot]
  (let [ok-label (Label.)
        expr-type (emit-expr! mv expr state-slot)
        kind-label (case kind
                     :require "Precondition"
                     :ensure "Postcondition"
                     :invariant "Loop invariant"
                     :variant "Loop variant"
                     :variant-bound "Loop variant bound"
                     :class-invariant "Class invariant"
                     :assert "Assertion"
                     (name kind))
        ;; Only a bare `assert expr` reaches here unlabelled; the runtime falls
        ;; back to the line, passed as a string so no boxing is needed.
        line (when-let [line (:dbg/line stmt)] (str line))]
    (when-not (= :boolean expr-type)
      (throw (ex-info "Assert emission requires boolean expression"
                      {:stmt {:kind kind :label label}
                       :jvm-type expr-type})))
    (.visitJumpInsn mv Opcodes/IFNE ok-label)
    (emit-runtime-call! mv "make-contract-violation"
                        [(fn [] (.visitLdcInsn mv ^String kind-label))
                         (fn [] (cond
                                  label-expr (emit-expr! mv label-expr state-slot)
                                  label (.visitLdcInsn mv ^String label)
                                  :else (.visitInsn mv Opcodes/ACONST_NULL)))
                         (fn [] (if line
                                  (.visitLdcInsn mv ^String line)
                                  (.visitInsn mv Opcodes/ACONST_NULL)))
                         ;; The routine the clause belongs to (nex.lower's
                         ;; :routine), for the violation's :routine.
                         (fn [] (if-let [routine (:routine stmt)]
                                  (.visitLdcInsn mv ^String routine)
                                  (.visitInsn mv Opcodes/ACONST_NULL)))])
    (.visitTypeInsn mv Opcodes/CHECKCAST throwable-internal-name)
    (.visitInsn mv Opcodes/ATHROW)
    (.visitLabel mv ok-label)))

(defn- emit-try!
  [^MethodVisitor mv {:keys [body rescue throwable-slot rescue-throwable-slot exception-slot]} state-slot]
  (let [loop-start (Label.)
        body-start (Label.)
        body-end (Label.)
        body-handler (Label.)
        rescue-start (Label.)
        rescue-end (Label.)
        rescue-handler (Label.)
        not-retry-label (Label.)
        rescue-not-retry-label (Label.)
        end-label (Label.)]
    (.visitLabel mv loop-start)
    (.visitLabel mv body-start)
    ;; The JVM rejects an exception range that is empty, as an empty body's
    ;; or `rescue`'s would be, or one of statements that emit nothing.
    (.visitInsn mv Opcodes/NOP)
    (doseq [stmt body]
      (emit-stmt! mv stmt state-slot))
    (.visitLabel mv body-end)
    (.visitJumpInsn mv Opcodes/GOTO end-label)

    (.visitLabel mv body-handler)
    (.visitVarInsn mv Opcodes/ASTORE throwable-slot)
    (.visitVarInsn mv Opcodes/ALOAD throwable-slot)
    (emit-runtime-invoke-1! mv "retry-signal?")
    (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/Boolean")
    (.visitMethodInsn mv
                      Opcodes/INVOKEVIRTUAL
                      "java/lang/Boolean"
                      "booleanValue"
                      "()Z"
                      false)
    (.visitJumpInsn mv Opcodes/IFEQ not-retry-label)
    (.visitVarInsn mv Opcodes/ALOAD throwable-slot)
    (.visitInsn mv Opcodes/ATHROW)

    (.visitLabel mv not-retry-label)
    (.visitVarInsn mv Opcodes/ALOAD state-slot)
    (.visitVarInsn mv Opcodes/ALOAD throwable-slot)
    (emit-runtime-invoke-2! mv "rescue-exception-value")
    (.visitVarInsn mv Opcodes/ASTORE exception-slot)
    (.visitLabel mv rescue-start)
    (.visitInsn mv Opcodes/NOP)
    (doseq [stmt rescue]
      (emit-stmt! mv stmt state-slot))
    (.visitLabel mv rescue-end)
    (.visitJumpInsn mv Opcodes/GOTO end-label)

    (.visitLabel mv rescue-handler)
    (.visitVarInsn mv Opcodes/ASTORE rescue-throwable-slot)
    (.visitVarInsn mv Opcodes/ALOAD rescue-throwable-slot)
    (emit-runtime-invoke-1! mv "retry-signal?")
    (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/Boolean")
    (.visitMethodInsn mv
                      Opcodes/INVOKEVIRTUAL
                      "java/lang/Boolean"
                      "booleanValue"
                      "()Z"
                      false)
    (.visitJumpInsn mv Opcodes/IFEQ rescue-not-retry-label)
    (.visitJumpInsn mv Opcodes/GOTO loop-start)

    (.visitLabel mv rescue-not-retry-label)
    (.visitVarInsn mv Opcodes/ALOAD rescue-throwable-slot)
    (.visitInsn mv Opcodes/ATHROW)
    (.visitLabel mv end-label)

    ;; Registered after emitting body/rescue (and any nested try/rescue blocks
    ;; therein) so this try's handlers land later in the exception table.
    ;; The JVM tries handlers in table order, so nested handlers must precede
    ;; enclosing ones for overlapping ranges to dispatch to the innermost match.
    (.visitTryCatchBlock mv body-start body-end body-handler throwable-internal-name)
    (.visitTryCatchBlock mv rescue-start rescue-end rescue-handler throwable-internal-name)))

(defn- emit-line-number!
  [^MethodVisitor mv stmt]
  (when-let [line (:dbg/line stmt)]
    (let [label (Label.)]
      (.visitLabel mv label)
      (.visitLineNumber mv (int line) label))))

(defn- emit-stmt-set-local!
  [^MethodVisitor mv stmt state-slot]
  (let [expr-jvm-type (emit-expr! mv (:expr stmt) state-slot)]
    (emit-stack-coerce! mv expr-jvm-type (:jvm-type stmt))
    (mark-local-debug-before! mv (:slot stmt))
    (.visitVarInsn mv (local-store-op (:jvm-type stmt)) (:slot stmt))
    (mark-local-debug-after! mv (:slot stmt))
    expr-jvm-type))

(defn- emit-old-capture!
  "Evaluate an `old` operand on entry and hold back any exception it raises,
   as Eiffel does: the value goes to :slot, or the exception to :err-slot,
   which stays null on success. The postcondition raises it only if it reads
   this `old` value (emit-old-value!)."
  [^MethodVisitor mv {:keys [err-slot] :as stmt} state-slot]
  (let [start (Label.)
        end (Label.)
        handler (Label.)
        done (Label.)]
    (.visitInsn mv Opcodes/ACONST_NULL)
    (.visitVarInsn mv Opcodes/ASTORE err-slot)
    (.visitLabel mv start)
    (emit-stmt-set-local! mv stmt state-slot)
    (.visitLabel mv end)
    (.visitJumpInsn mv Opcodes/GOTO done)
    (.visitLabel mv handler)
    (.visitVarInsn mv Opcodes/ASTORE err-slot)
    (.visitLabel mv done)
    ;; Registered last, so any handler nested in the operand comes first.
    (.visitTryCatchBlock mv start end handler throwable-internal-name)))

(defn- emit-stmt-top-set!
  [^MethodVisitor mv stmt state-slot]
  (emit-load-values-map! mv state-slot)
  (.visitLdcInsn mv ^String (:name stmt))
  (let [expr-jvm-type (emit-expr! mv (:expr stmt) state-slot)]
    (cond
      (contains? ir/primitive-jvm-types expr-jvm-type)
      (emit-box! mv expr-jvm-type)

      ;; An object-typed value stored into a *Map/Set-declared* global may
      ;; need the same portable-vs-native conversion emit-stack-coerce!
      ;; applies at every other write site (:set-local, :field-set) — a
      ;; top-level `let root: Map[...] := json.parse(...)` reaches only this
      ;; path, and previously stored the raw (possibly portable) value with
      ;; no conversion at all, so every later read (:top-get, itself an
      ;; ordinary CHECKCAST with no conversion of its own) failed. Gated on
      ;; the *declared* type actually being Map/Set (not just "object, and
      ;; differs from expr's own type" the way emit-stack-coerce! decides it
      ;; for a local): a top-level Integer/Real global stores its value as a
      ;; boxed Object regardless of the Nex-level declared type (unlike
      ;; :set-local's real primitive JVM local slot), so unconditionally
      ;; coercing expr-jvm-type=Object down to to-jvm-type=:long here — as
      ;; emit-stack-coerce! would for a *local* — left a raw unboxed long on
      ;; the stack where HashMap.put expects a boxed Object (hit by a `with
      ;; "java"` global sourced from a raw Java call whose static Nex type
      ;; is Any/Object, e.g. `let n: Integer :=
      ;; System.getProperty(...).length()`).
      ;;
      ;; Still requires expr-jvm-type to actually differ from the declared
      ;; type, same as emit-stack-coerce!'s own equal-type short-circuit for
      ;; a local: without it, `let alias := existing_map` (both sides
      ;; already Map[...]/Set[...]) ran portable-value->compiled on an
      ;; already-native HashMap/LinkedHashSet anyway, rebuilding a fresh copy
      ;; on every top-level assignment and silently severing `alias` from
      ;; `existing_map` -- a `.put`/`.add`/`add`/`remove` on one was invisible
      ;; through the other, even though the same code inside a function (a
      ;; local, not a global) aliased correctly.
      (and (not= expr-jvm-type (:jvm-type stmt))
           (ir/object-jvm-type? (:jvm-type stmt))
           (#{hashmap-internal-name linkedhashset-internal-name} (second (:jvm-type stmt))))
      (emit-unbox-or-cast-to-collection! mv (:jvm-type stmt))

      :else nil))
  (.visitMethodInsn mv
                    Opcodes/INVOKEVIRTUAL
                    hashmap-internal-name
                    "put"
                    "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
                    false)
  (.visitInsn mv Opcodes/POP))

(defn- emit-stmt-field-set!
  [^MethodVisitor mv stmt state-slot]
  (emit-expr! mv (:target stmt) state-slot)
  (.visitTypeInsn mv Opcodes/CHECKCAST (:owner stmt))
  (emit-stack-coerce! mv (emit-expr! mv (:expr stmt) state-slot) (:jvm-type stmt))
  (.visitFieldInsn mv
                   Opcodes/PUTFIELD
                   (:owner stmt)
                   (:field stmt)
                   (desc/jvm-type->descriptor (:jvm-type stmt))))

(defn- emit-stmt-block!
  [^MethodVisitor mv stmt state-slot]
  (doseq [nested (:body stmt)]
    (emit-stmt! mv nested state-slot)))

(defn- emit-stmt-if!
  [^MethodVisitor mv stmt state-slot]
  (let [else-label (Label.)
        end-label (Label.)
        test-type (emit-expr! mv (:test stmt) state-slot)]
    (when-not (= :boolean test-type)
      (throw (ex-info "If statement test did not lower to boolean"
                      {:stmt stmt :test-jvm-type test-type})))
    (.visitJumpInsn mv Opcodes/IFEQ else-label)
    (doseq [then-stmt (:then stmt)]
      (emit-stmt! mv then-stmt state-slot))
    (.visitJumpInsn mv Opcodes/GOTO end-label)
    (.visitLabel mv else-label)
    (doseq [else-stmt (:else stmt)]
      (emit-stmt! mv else-stmt state-slot))
    (.visitLabel mv end-label)))

(defn- emit-stmt-loop!
  [^MethodVisitor mv stmt state-slot]
  (let [loop-label (Label.)
        end-label (Label.)]
    (doseq [init-stmt (:init stmt)]
      (emit-stmt! mv init-stmt state-slot))
    (.visitLabel mv loop-label)
    (let [test-type (emit-expr! mv (:test stmt) state-slot)]
      (.visitJumpInsn mv Opcodes/IFNE end-label))
    (doseq [body-stmt (:body stmt)]
      (emit-stmt! mv body-stmt state-slot))
    (.visitJumpInsn mv Opcodes/GOTO loop-label)
    (.visitLabel mv end-label)))

(def ^:private emit-stmt-dispatch
  "IR statement `:op` -> `(fn [mv stmt state-slot] -> ...)`: the primary
   dispatch table for `emit-stmt!`, consulted after it has already emitted
   the line number — that applies unconditionally, regardless of which
   branch runs, so it stays in `emit-stmt!` itself rather than in each
   handler."
  {:return       (fn [mv stmt state-slot] (emit-return! mv (:expr stmt) state-slot))
   :pop          (fn [mv stmt state-slot] (emit-pop! mv (emit-expr! mv (:expr stmt) state-slot)))
   :set-local    emit-stmt-set-local!
   :top-set      emit-stmt-top-set!
   :field-set    emit-stmt-field-set!
   :call-runtime (fn [mv stmt state-slot] (emit-pop! mv (emit-expr! mv stmt state-slot)))
   :raise        (fn [mv stmt state-slot] (emit-raise! mv (:expr stmt) (:builtin stmt) state-slot))
   :retry        (fn [mv _stmt _state-slot] (emit-retry! mv))
   :assert       (fn [mv stmt state-slot] (emit-assert! mv stmt state-slot))
   :try          (fn [mv stmt state-slot] (emit-try! mv stmt state-slot))
   :old-capture  (fn [mv stmt state-slot] (emit-old-capture! mv stmt state-slot))
   :block        emit-stmt-block!
   :if-stmt      emit-stmt-if!
   :loop         emit-stmt-loop!})

(defn- emit-stmt!
  [^MethodVisitor mv stmt state-slot]
  (emit-line-number! mv stmt)
  (if-let [handler (get emit-stmt-dispatch (:op stmt))]
    (handler mv stmt state-slot)
    (throw (ex-info "Unsupported IR statement emission"
                    {:stmt stmt :op (:op stmt)}))))

(defn- emit-function-arg-prologue!
  [^MethodVisitor mv fn-node arg-array-slot]
  (doseq [{:keys [arg-index slot jvm-type]} (:params fn-node)]
    (.visitVarInsn mv Opcodes/ALOAD arg-array-slot)
    (.visitLdcInsn mv (int arg-index))
    (.visitInsn mv Opcodes/AALOAD)
    (emit-unbox-or-cast! mv jvm-type)
    (mark-local-debug-before! mv slot)
    (.visitVarInsn mv (local-store-op jvm-type) slot)
    (mark-local-debug-after! mv slot)))

(defn- emit-eval-method!
  [^ClassWriter cw {:keys [name descriptor flags body owner functions locals]}]
  (let [^MethodVisitor mv (.visitMethod cw flags name descriptor nil nil)]
    (.visitCode mv)
    (let [start-label (Label.)
          end-label (Label.)
          local-ranges (atom {})]
      (binding [*local-debug-ranges* local-ranges
                ;; Top-level code: state in slot 0, its own locals above.
                *scratch-slot* (atom (max 2 (max-ir-slot [body locals])))]
        (.visitLabel mv start-label)
        (doseq [fn-node functions
                key-name (distinct [(:name fn-node) (:qualified-name fn-node)])
                :when key-name]
          (emit-register-repl-fn! mv 0 owner key-name fn-node))
        (doseq [stmt body]
          (emit-stmt! mv stmt 0))
        (.visitInsn mv Opcodes/ACONST_NULL)
        (.visitLabel mv end-label)
        (emit-local-variable-table! mv start-label end-label
                                    (concat [{:name "state"
                                              :slot 0
                                              :jvm-type (ir/object-jvm-type repl-state-internal-name)}]
                                            locals)
                                    @local-ranges)
        (.visitInsn mv Opcodes/ARETURN)
        (.visitMaxs mv 0 0)
        (.visitEnd mv)))))

(defn- emit-repl-fn-arity-check!
  "A top-level function is found by name when called, so in the REPL its
   caller may have been compiled against an earlier definition with a
   different number of parameters. Check the count before unpacking the
   arguments, and report it, rather than reading past the end of the array."
  [^MethodVisitor mv fn-node arg-array-slot]
  (let [ok (Label.)
        expected (count (:params fn-node))]
    (.visitVarInsn mv Opcodes/ALOAD arg-array-slot)
    (.visitInsn mv Opcodes/ARRAYLENGTH)
    (.visitLdcInsn mv (int expected))
    (.visitJumpInsn mv Opcodes/IF_ICMPEQ ok)
    (emit-runtime-var! mv "repl-fn-arity-error")
    (.visitLdcInsn mv ^String (str (:name fn-node)))
    (.visitLdcInsn mv (int expected))
    (.visitMethodInsn mv Opcodes/INVOKESTATIC "java/lang/Integer" "valueOf"
                      "(I)Ljava/lang/Integer;" false)
    (.visitVarInsn mv Opcodes/ALOAD arg-array-slot)
    (.visitMethodInsn mv
                      Opcodes/INVOKEVIRTUAL
                      var-internal-name
                      "invoke"
                      "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
                      false)
    (.visitInsn mv Opcodes/POP)
    (.visitLabel mv ok)))

(declare emit-static-typed-fn-methods! emit-repl-fn-method-boxed!)

(defn- emit-repl-fn-method!
  [^ClassWriter cw {:keys [name descriptor flags fn-node] :as method-spec}]
  (if (:static-typed? fn-node)
    (emit-static-typed-fn-methods! cw method-spec)
    (emit-repl-fn-method-boxed! cw method-spec)))

(defn- emit-repl-fn-method-boxed!
  [^ClassWriter cw {:keys [name descriptor flags fn-node]}]
  (let [^MethodVisitor mv (.visitMethod cw flags name descriptor nil nil)]
    (.visitCode mv)
    (let [start-label (Label.)
          end-label (Label.)
          local-ranges (atom {})]
      (binding [*local-debug-ranges* local-ranges
                ;; A top-level function: state in slot 0, its arguments in
                ;; slot 1, its own locals above.
                *scratch-slot* (atom (max 3 (max-ir-slot fn-node)))]
        (.visitLabel mv start-label)
        (emit-repl-fn-arity-check! mv fn-node 1)
        (emit-function-arg-prologue! mv fn-node 1)
        (doseq [stmt (:body fn-node)]
          (emit-stmt! mv stmt 0))
        (.visitInsn mv Opcodes/ACONST_NULL)
        (.visitLabel mv end-label)
        (emit-local-variable-table! mv start-label end-label
                                    (concat [{:name "state"
                                              :slot 0
                                              :jvm-type (ir/object-jvm-type repl-state-internal-name)}
                                             {:name "__args"
                                              :slot 1
                                              :descriptor "[Ljava/lang/Object;"}]
                                            (:locals fn-node))
                                    @local-ranges)
        (.visitInsn mv Opcodes/ARETURN)
        (.visitMaxs mv 0 0)
        (.visitEnd mv)))))

(defn- emit-static-typed-fn-methods!
  "A free function FN-NODE of a whole-file compile (:static-typed?), as two
   static methods, like a class routine's (emit-typed-routine-methods!).
   `NAME$t`, of its :typed-descriptor, holds the body; direct calls (an
   `:call-repl-fn` with :direct) call it with unboxed arguments. NAME, of
   the uniform (state, Object[]) -> Object descriptor, which the program's
   function table registers for calls by name, checks the argument count,
   unpacks the arguments, calls `NAME$t` and boxes the result."
  [^ClassWriter cw {:keys [name descriptor flags fn-node]}]
  (let [typed-desc (:typed-descriptor fn-node)
        owner (:owner fn-node)
        params (:params fn-node)
        param-types (map descriptor-jvm-type (rest (Type/getArgumentTypes ^String typed-desc)))
        return-type (descriptor-jvm-type (Type/getReturnType ^String typed-desc))
        width (fn [t] (if (#{:long :double} t) 2 1))
        ;; Incoming argument slots: state 0, then the arguments.
        in-slots (reductions + 1 (map width param-types))
        ;; Above every local the body uses, for the two-phase move below.
        temp-base (+ 4 (reduce max 3 (map (fn [{:keys [slot jvm-type]}] (+ slot (width jvm-type)))
                                          (concat params (:locals fn-node)))))
        temp-slots (reductions + temp-base (map width param-types))]
    ;; NAME$t: the body.
    (let [^MethodVisitor mv (.visitMethod cw flags (str name "$t") typed-desc nil nil)
          start-label (Label.)
          end-label (Label.)
          local-ranges (atom {})]
      (.visitCode mv)
      (binding [*local-debug-ranges* local-ranges
                *typed-return* return-type
                *scratch-slot* (atom (max (last temp-slots) (max-ir-slot fn-node)))]
        (.visitLabel mv start-label)
        ;; The incoming slots overlap the body's: move each argument out to a
        ;; temporary first, then into its local, converting it to the
        ;; local's type.
        (doseq [[t in tmp] (map vector param-types in-slots temp-slots)]
          (.visitVarInsn mv (local-load-op t) in)
          (.visitVarInsn mv (local-store-op t) tmp))
        (doseq [[{:keys [slot jvm-type]} t tmp] (map vector params param-types temp-slots)]
          (.visitVarInsn mv (local-load-op t) tmp)
          (emit-value-coerce! mv t jvm-type)
          (mark-local-debug-before! mv slot)
          (.visitVarInsn mv (local-store-op jvm-type) slot)
          (mark-local-debug-after! mv slot))
        (doseq [stmt (:body fn-node)]
          (emit-stmt! mv stmt 0))
        ;; A function with a result ends in a return; one without returns nil.
        (if (contains? ir/primitive-jvm-types return-type)
          (do (.visitInsn mv (case return-type
                               :long Opcodes/LCONST_0
                               :double Opcodes/DCONST_0
                               Opcodes/ICONST_0))
              (.visitInsn mv (return-op return-type)))
          (do (.visitInsn mv Opcodes/ACONST_NULL)
              (.visitInsn mv Opcodes/ARETURN)))
        (.visitLabel mv end-label)
        (emit-local-variable-table! mv start-label end-label
                                    (concat [{:name "state" :slot 0
                                              :jvm-type (ir/object-jvm-type repl-state-internal-name)}]
                                            (:locals fn-node))
                                    @local-ranges))
      (.visitMaxs mv 0 0)
      (.visitEnd mv))
    ;; NAME: check the count, unpack, call NAME$t, box.
    (let [^MethodVisitor mv (.visitMethod cw flags name descriptor nil nil)]
      (.visitCode mv)
      (emit-repl-fn-arity-check! mv fn-node 1)
      (.visitVarInsn mv Opcodes/ALOAD 0)
      (doseq [[i t] (map-indexed vector param-types)]
        (.visitVarInsn mv Opcodes/ALOAD 1)
        (.visitLdcInsn mv (int i))
        (.visitInsn mv Opcodes/AALOAD)
        (emit-unbox-or-cast! mv t))
      (.visitMethodInsn mv Opcodes/INVOKESTATIC owner (str name "$t") typed-desc false)
      (when (contains? ir/primitive-jvm-types return-type)
        (emit-box! mv return-type))
      (.visitInsn mv Opcodes/ARETURN)
      (.visitMaxs mv 0 0)
      (.visitEnd mv))))

(declare emit-instance-fn-method-boxed!)

(defn- emit-typed-routine-methods!
  "A class routine FN-NODE with a :typed-descriptor (nex.lower/
   typed-method-descriptor), as two methods. `NAME$t`, of that descriptor,
   holds the body: its arguments arrive unboxed where they are primitives
   and are moved into the body's own locals, and it returns its result the
   same way. NAME, of the uniform (state, Object[]) -> Object descriptor that
   interfaces, stubs and the runtime call, unpacks its arguments, calls
   `NAME$t` and boxes the result. A direct call (nex.lower/
   typed-call-virtual-node) calls `NAME$t` and allocates neither."
  [^ClassWriter cw {:keys [name descriptor flags fn-node]}]
  (let [typed-desc (:typed-descriptor fn-node)
        owner (:owner fn-node)
        params (:params fn-node)
        param-types (map descriptor-jvm-type (rest (Type/getArgumentTypes ^String typed-desc)))
        return-type (descriptor-jvm-type (Type/getReturnType ^String typed-desc))
        width (fn [t] (if (#{:long :double} t) 2 1))
        ;; Incoming argument slots: this 0, state 1, then the arguments.
        in-slots (reductions + 2 (map width param-types))
        ;; Above every local the body uses, for the two-phase move below.
        temp-base (+ 4 (reduce max 3 (map (fn [{:keys [slot jvm-type]}] (+ slot (width jvm-type)))
                                          (concat params (:locals fn-node)))))
        temp-slots (reductions + temp-base (map width param-types))]
    ;; NAME$t: the body.
    (let [^MethodVisitor mv (.visitMethod cw flags (str name "$t") typed-desc nil nil)
          start-label (Label.)
          end-label (Label.)
          local-ranges (atom {})]
      (.visitCode mv)
      (binding [*local-debug-ranges* local-ranges
                *typed-return* return-type
                *scratch-slot* (atom (max (last temp-slots) (max-ir-slot fn-node)))]
        (.visitLabel mv start-label)
        ;; The incoming slots overlap the body's: move each argument out to a
        ;; temporary first, then into its local, converting it to the
        ;; local's type.
        (doseq [[t in tmp] (map vector param-types in-slots temp-slots)]
          (.visitVarInsn mv (local-load-op t) in)
          (.visitVarInsn mv (local-store-op t) tmp))
        (doseq [[{:keys [slot jvm-type]} t tmp] (map vector params param-types temp-slots)]
          (.visitVarInsn mv (local-load-op t) tmp)
          (emit-value-coerce! mv t jvm-type)
          (mark-local-debug-before! mv slot)
          (.visitVarInsn mv (local-store-op jvm-type) slot)
          (mark-local-debug-after! mv slot))
        (doseq [stmt (:body fn-node)]
          (emit-stmt! mv stmt 1))
        ;; A routine with a result ends in a return; one without returns nil.
        (if (contains? ir/primitive-jvm-types return-type)
          (do (.visitInsn mv (case return-type
                               :long Opcodes/LCONST_0
                               :double Opcodes/DCONST_0
                               Opcodes/ICONST_0))
              (.visitInsn mv (return-op return-type)))
          (do (.visitInsn mv Opcodes/ACONST_NULL)
              (.visitInsn mv Opcodes/ARETURN)))
        (.visitLabel mv end-label)
        (emit-local-variable-table! mv start-label end-label
                                    (concat [{:name "this" :slot 0 :jvm-type (ir/object-jvm-type owner)}
                                             {:name "state" :slot 1
                                              :jvm-type (ir/object-jvm-type repl-state-internal-name)}]
                                            (:locals fn-node))
                                    @local-ranges))
      (.visitMaxs mv 0 0)
      (.visitEnd mv))
    ;; NAME: unpack, call NAME$t, box.
    (let [^MethodVisitor mv (.visitMethod cw flags name descriptor nil nil)]
      (.visitCode mv)
      (.visitVarInsn mv Opcodes/ALOAD 0)
      (.visitVarInsn mv Opcodes/ALOAD 1)
      (doseq [[i t] (map-indexed vector param-types)]
        (.visitVarInsn mv Opcodes/ALOAD 2)
        (.visitLdcInsn mv (int i))
        (.visitInsn mv Opcodes/AALOAD)
        (emit-unbox-or-cast! mv t))
      (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL owner (str name "$t") typed-desc false)
      (when (contains? ir/primitive-jvm-types return-type)
        (emit-box! mv return-type))
      (.visitInsn mv Opcodes/ARETURN)
      (.visitMaxs mv 0 0)
      (.visitEnd mv))))

(defn- emit-instance-fn-method!
  [^ClassWriter cw {:keys [name descriptor flags fn-node kind] :as method-spec}]
  (if (and (= kind :instance-fn)
           (:typed-descriptor fn-node)
           (routine-dispatch-key name))
    (emit-typed-routine-methods! cw method-spec)
    (emit-instance-fn-method-boxed! cw method-spec)))

(defn- emit-instance-fn-method-boxed!
  [^ClassWriter cw {:keys [name descriptor flags fn-node]}]
  (let [^MethodVisitor mv (.visitMethod cw flags name descriptor nil nil)]
    (.visitCode mv)
    (let [start-label (Label.)
          end-label (Label.)
          local-ranges (atom {})]
      (binding [*local-debug-ranges* local-ranges
                *scratch-slot* (atom (max 3 (max-ir-slot fn-node)))]
        (.visitLabel mv start-label)
        (emit-function-arg-prologue! mv fn-node 2)
        (doseq [stmt (:body fn-node)]
          (emit-stmt! mv stmt 1))
        (.visitInsn mv Opcodes/ACONST_NULL)
        (.visitLabel mv end-label)
        (emit-local-variable-table! mv start-label end-label
                                    (concat [{:name "this"
                                              :slot 0
                                              :jvm-type (ir/object-jvm-type (:owner fn-node))}
                                             {:name "state"
                                              :slot 1
                                              :jvm-type (ir/object-jvm-type repl-state-internal-name)}
                                             {:name "__args"
                                              :slot 2
                                              :descriptor "[Ljava/lang/Object;"}]
                                            (:locals fn-node))
                                    @local-ranges)
        (.visitInsn mv Opcodes/ARETURN)
        (.visitMaxs mv 0 0)
        (.visitEnd mv)))))

(defn- emit-abstract-instance-fn-method!
  [^ClassWriter cw {:keys [name descriptor flags]}]
  (let [^MethodVisitor mv (.visitMethod cw flags name descriptor nil nil)]
    (.visitEnd mv)))

(defn- emit-field!
  "A field of the class. A static final one with a :value gets it as its
   ConstantValue, so it needs no <clinit>."
  [^ClassWriter cw {:keys [name descriptor flags value]}]
  (let [fv (.visitField cw flags name descriptor nil value)]
    (.visitEnd fv)))

(defn- emit-class-initializer!
  [^ClassWriter cw {:keys [name descriptor flags owner constants classes-edn imports-edn
                          program-owner program-functions]}]
  (let [^MethodVisitor mv (.visitMethod cw flags name descriptor nil nil)
        ;; A scalar constant lowers to a `:const` (LDC) that never touches the
        ;; state slot. An object- or collection-valued constant dispatches a
        ;; constructor/call and needs a session state. `<clinit>` is static and
        ;; receives none, so we bootstrap a throwaway one (as the launcher's main
        ;; does) into local slot 0. Because <clinit> runs exactly once per class
        ;; load, the resulting PUTSTATIC interns the value: every read of the
        ;; constant yields the same instance.
        needs-state? (some (fn [{:keys [value]}] (not= :const (:op value))) constants)]
    (when (and needs-state? (or (nil? classes-edn) (nil? imports-edn)))
      (throw (ex-info "Object-valued class constant needs class metadata to bootstrap its <clinit> state"
                      {:owner owner
                       :constants (mapv :name constants)})))
    (.visitCode mv)
    (when needs-state?
      (emit-runtime-call! mv "make-repl-state" [])
      (.visitTypeInsn mv Opcodes/CHECKCAST repl-state-internal-name)
      (.visitVarInsn mv Opcodes/ASTORE 0)
      (emit-runtime-call! mv "bootstrap-compiled-state!"
                          [(fn [] (.visitVarInsn mv Opcodes/ALOAD 0))
                           (fn [] (emit-string-constant! mv classes-edn))
                           (fn [] (emit-string-constant! mv imports-edn))])
      (.visitInsn mv Opcodes/POP)
      ;; The throwaway state has no free functions registered (the program's
      ;; eval method does that for its own state), so a constant whose value
      ;; calls one — `xs = [mk(1)]` — would find nothing. Register them here.
      (when program-owner
        (doseq [fn-node program-functions
                key-name (distinct [(:name fn-node) (:qualified-name fn-node)])
                :when key-name]
          (emit-register-repl-fn! mv 0 program-owner key-name fn-node))))
    (doseq [{:keys [name jvm-type value]} constants]
      (emit-expr! mv value 0)
      (.visitFieldInsn mv
                       Opcodes/PUTSTATIC
                       owner
                       name
                       (desc/jvm-type->descriptor jvm-type)))
    (.visitInsn mv Opcodes/RETURN)
    (.visitMaxs mv 0 0)
    (.visitEnd mv)))

(defn- emit-object-state-arg!
  "Load `this.__state__` — the argument the runtime helpers need and that Java's
   equals/hashCode contract does not provide."
  [^MethodVisitor mv owner]
  (.visitVarInsn mv Opcodes/ALOAD 0)
  (.visitFieldInsn mv Opcodes/GETFIELD owner "__state__"
                   (str "L" repl-state-internal-name ";")))

(defn- emit-object-equals!
  "public boolean equals(Object other) { return Runtime.object_equals(__state__, this, other); }"
  [^ClassWriter cw {:keys [name descriptor flags owner]}]
  (let [^MethodVisitor mv (.visitMethod cw flags name descriptor nil nil)]
    (.visitCode mv)
    (emit-runtime-call! mv "object-equals"
                        [(fn [] (emit-object-state-arg! mv owner))
                         (fn [] (.visitVarInsn mv Opcodes/ALOAD 0))
                         (fn [] (.visitVarInsn mv Opcodes/ALOAD 1))])
    (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/Boolean")
    (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL "java/lang/Boolean" "booleanValue" "()Z" false)
    (.visitInsn mv Opcodes/IRETURN)
    (.visitMaxs mv 0 0)
    (.visitEnd mv)))

(defn- emit-object-hash-code!
  "public int hashCode() { return Runtime.object_hash_code(__state__, this); }"
  [^ClassWriter cw {:keys [name descriptor flags owner]}]
  (let [^MethodVisitor mv (.visitMethod cw flags name descriptor nil nil)]
    (.visitCode mv)
    (emit-runtime-call! mv "object-hash-code"
                        [(fn [] (emit-object-state-arg! mv owner))
                         (fn [] (.visitVarInsn mv Opcodes/ALOAD 0))])
    (.visitTypeInsn mv Opcodes/CHECKCAST "java/lang/Integer")
    (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL "java/lang/Integer" "intValue" "()I" false)
    (.visitInsn mv Opcodes/IRETURN)
    (.visitMaxs mv 0 0)
    (.visitEnd mv)))

(def ^:private primitive-class->jvm-type
  {Integer/TYPE :int, Long/TYPE :long, Double/TYPE :double, Boolean/TYPE :boolean
   Character/TYPE :char, Float/TYPE :float, Byte/TYPE :byte, Short/TYPE :short
   Void/TYPE :void})

(def ^:private primitive-box-info
  "Per-primitive boxing/unboxing/load/return info for interface-bridge codegen.
   Broader than descriptor.clj's boxing-owner/unboxing-method (int/long/double/
   boolean/char only, the five Nex's own type system needs): a reflected Java
   interface method's descriptor can use any of the eight JVM primitives, so
   this table covers all of them."
  {:int     {:box-owner "java/lang/Integer"   :box-desc "(I)Ljava/lang/Integer;"   :unbox-name "intValue"     :unbox-desc "()I" :load Opcodes/ILOAD :return Opcodes/IRETURN}
   :long    {:box-owner "java/lang/Long"      :box-desc "(J)Ljava/lang/Long;"      :unbox-name "longValue"    :unbox-desc "()J" :load Opcodes/LLOAD :return Opcodes/LRETURN}
   :double  {:box-owner "java/lang/Double"    :box-desc "(D)Ljava/lang/Double;"    :unbox-name "doubleValue"  :unbox-desc "()D" :load Opcodes/DLOAD :return Opcodes/DRETURN}
   :float   {:box-owner "java/lang/Float"     :box-desc "(F)Ljava/lang/Float;"     :unbox-name "floatValue"   :unbox-desc "()F" :load Opcodes/FLOAD :return Opcodes/FRETURN}
   :boolean {:box-owner "java/lang/Boolean"   :box-desc "(Z)Ljava/lang/Boolean;"   :unbox-name "booleanValue" :unbox-desc "()Z" :load Opcodes/ILOAD :return Opcodes/IRETURN}
   :char    {:box-owner "java/lang/Character" :box-desc "(C)Ljava/lang/Character;" :unbox-name "charValue"    :unbox-desc "()C" :load Opcodes/ILOAD :return Opcodes/IRETURN}
   :byte    {:box-owner "java/lang/Byte"      :box-desc "(B)Ljava/lang/Byte;"      :unbox-name "byteValue"    :unbox-desc "()B" :load Opcodes/ILOAD :return Opcodes/IRETURN}
   :short   {:box-owner "java/lang/Short"     :box-desc "(S)Ljava/lang/Short;"     :unbox-name "shortValue"   :unbox-desc "()S" :load Opcodes/ILOAD :return Opcodes/IRETURN}})

(def ^:private java-wrapper-class->kind
  "The primitive-box-info kind a Java wrapper class boxes — the reverse of
   each entry's :box-owner, used by emit-expr-java-arg-box! to box an
   outgoing Nex argument into the exact wrapper type a resolved super
   method/constructor parameter declares (java.lang.Integer, not just int)."
  {Integer :int, Long :long, Double :double, Float :float,
   Boolean :boolean, Character :char, Byte :byte, Short :short})

(defn- reference-type-internal-name
  [^Class klass]
  (.getInternalName (Type/getType klass)))

(defn- param-slot-offsets
  "Local-variable slot for each of an instance method's real params, starting
   at slot 1 (slot 0 is `this`); long/double each occupy two slots."
  [param-classes]
  (loop [cs (seq param-classes) slot 1 acc []]
    (if (empty? cs)
      acc
      (let [width (if (#{Long/TYPE Double/TYPE} (first cs)) 2 1)]
        (recur (next cs) (+ slot width) (conj acc slot))))))

(defn- numeric-conversion-kind
  "byte/short share int's JVM computational category (no separate load/return
   opcodes exist for them), so a conversion opcode lookup treats them as int."
  [k]
  (case k (:byte :short) :int k))

(defn- numeric-widen-narrow-opcode
  "The JVM primitive-conversion opcode from FROM to TO (both one of :int
   :long :float :double, after normalizing byte/short to :int), or nil when
   no conversion is needed — same kind, or a non-numeric primitive
   (:boolean/:char) where the only sensible case is identity."
  [from to]
  (let [from (numeric-conversion-kind from)
        to (numeric-conversion-kind to)]
    (when (and (not= from to)
               (#{:int :long :float :double} from)
               (#{:int :long :float :double} to))
      (get {[:int :long] Opcodes/I2L, [:int :float] Opcodes/I2F, [:int :double] Opcodes/I2D
            [:long :int] Opcodes/L2I, [:long :float] Opcodes/L2F, [:long :double] Opcodes/L2D
            [:float :int] Opcodes/F2I, [:float :long] Opcodes/F2L, [:float :double] Opcodes/F2D
            [:double :int] Opcodes/D2I, [:double :long] Opcodes/D2L, [:double :float] Opcodes/D2F}
           [from to]))))

(defn- emit-expr-java-arg-box!
  "Coerce an already-emitted Nex argument value (still on the stack, in its
   own :long/:double/:boolean/:char/object shape) into the exact Java
   parameter type a resolved super method/constructor call needs — the
   mirror, outgoing direction of emit-interface-bridge-method!'s incoming-
   param handling, reusing the same primitive-class->jvm-type/primitive-box-
   info/numeric-widen-narrow-opcode tables."
  [^MethodVisitor mv expr state-slot]
  (let [^Class target (:target-class expr)
        nex-kind (emit-expr! mv (:value expr) state-slot)]
    (cond
      ;; A Nex Char (a code point, a JVM int) to a Java char or Character:
      ;; narrowed to its 16 bits, as Java's own (char) cast does.
      (and (= :char nex-kind) (#{Character/TYPE Character} target))
      (do (.visitInsn mv Opcodes/I2C)
          (when (= Character target)
            (.visitMethodInsn mv Opcodes/INVOKESTATIC "java/lang/Character" "valueOf"
                              "(C)Ljava/lang/Character;" false)))

      (get primitive-class->jvm-type target)
      (let [java-kind (get primitive-class->jvm-type target)]
        (when-let [conv (numeric-widen-narrow-opcode nex-kind java-kind)]
          (.visitInsn mv conv)))

      (contains? java-wrapper-class->kind target)
      (let [java-kind (get java-wrapper-class->kind target)
            {:keys [box-owner box-desc]} (get primitive-box-info java-kind)]
        (when-let [conv (numeric-widen-narrow-opcode nex-kind java-kind)]
          (.visitInsn mv conv))
        (.visitMethodInsn mv Opcodes/INVOKESTATIC box-owner "valueOf" box-desc false))

      :else
      (do
        ;; A Nex String crosses into a Java String parameter as its text.
        (when (#{String CharSequence} target)
          (emit-runtime-invoke-1! mv "host-string"))
        (.visitTypeInsn mv Opcodes/CHECKCAST (reference-type-internal-name target)))))
  (:jvm-type expr))

(defn- emit-interface-bridge-method!
  "Bridges a Java interface method's real descriptor to the compiled class's
   own internal Nex method, which always uses the uniform
   (NexReplState, Object[])->Object descriptor (repl-fn-method-descriptor) —
   so a real Java caller (a JVM collection sort, a Thread, a Swing listener
   list) reaches the Nex method exactly as if it had been called from Nex.

   The internal method needs a NexReplState, which a real Java caller has no
   way to supply. Solved the same way emit-object-equals!/emit-object-
   hash-code! already solve it for equals/hashCode — another pair of methods
   Java calls with no state in scope — by reading `this.__state__`, the
   object's own field set at construction (emit-object-state-arg!), rather
   than threading a param through."
  [^ClassWriter cw {:keys [name descriptor flags owner bridge]}]
  (let [{:keys [target-method-name param-classes return-class param-nex-kinds return-nex-kind]} bridge
        ^MethodVisitor mv (.visitMethod cw flags name descriptor nil nil)
        slots (param-slot-offsets param-classes)]
    (.visitCode mv)
    ;; `this`, kept on the stack under `state` and `args` as the receiver for
    ;; the INVOKEVIRTUAL below.
    (.visitVarInsn mv Opcodes/ALOAD 0)
    (emit-object-state-arg! mv owner)
    (.visitIntInsn mv Opcodes/BIPUSH (count param-classes))
    (.visitTypeInsn mv Opcodes/ANEWARRAY "java/lang/Object")
    (doseq [[idx ^Class param-class slot nex-kind] (map vector (range) param-classes slots param-nex-kinds)]
      (.visitInsn mv Opcodes/DUP)
      (.visitIntInsn mv Opcodes/BIPUSH idx)
      (if-let [java-kind (get primitive-class->jvm-type param-class)]
        ;; A primitive Java param: load it, convert to the Nex-side primitive
        ;; kind when it differs (a genuinely `int`-typed Java param landing in
        ;; a Nex `Integer` (long) parameter, say), then box with whichever
        ;; wrapper the already-emitted Nex method body actually expects to
        ;; read back out of the args array — falling back to Java's own
        ;; wrapper only when the Nex side isn't itself primitive-shaped (a
        ;; loosely typed `Any` parameter).
        (let [box-kind (if (contains? primitive-box-info nex-kind) nex-kind java-kind)
              {:keys [load]} (get primitive-box-info java-kind)
              {:keys [box-owner box-desc]} (get primitive-box-info box-kind)]
          (.visitVarInsn mv load slot)
          (if (= :char java-kind)
            ;; A Java char reaches Nex as a Char, a NexChar.
            (emit-char-box! mv)
            (do
              (when-let [conv (numeric-widen-narrow-opcode java-kind box-kind)]
                (.visitInsn mv conv))
              (.visitMethodInsn mv Opcodes/INVOKESTATIC box-owner "valueOf" box-desc false))))
        (do
          (.visitVarInsn mv Opcodes/ALOAD slot)
          ;; A Java String reaches Nex as a Nex String.
          (when (#{String CharSequence} param-class)
            (emit-runtime-invoke-1! mv "make-nex-string"))))
      (.visitInsn mv Opcodes/AASTORE))
    (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL owner target-method-name (repl-fn-method-descriptor) false)
    (let [java-kind (get primitive-class->jvm-type return-class)]
      (cond
        (= java-kind :void)
        (do (.visitInsn mv Opcodes/POP)
            (.visitInsn mv Opcodes/RETURN))

        ;; A Nex Char returned where Java wants a char: its code point,
        ;; narrowed to 16 bits.
        (= java-kind :char)
        (do (emit-char-unbox! mv)
            (.visitInsn mv Opcodes/I2C)
            (.visitInsn mv Opcodes/IRETURN))

        ;; A primitive Java return: unbox using whichever wrapper the Nex
        ;; method body actually returned (Nex Integer is a boxed Long
        ;; regardless of the Java interface's own primitive return type),
        ;; then convert to the Java-expected primitive kind if they differ.
        java-kind
        (let [unbox-kind (if (contains? primitive-box-info return-nex-kind) return-nex-kind java-kind)
              {:keys [box-owner unbox-name unbox-desc]} (get primitive-box-info unbox-kind)
              {:keys [return]} (get primitive-box-info java-kind)]
          (.visitTypeInsn mv Opcodes/CHECKCAST box-owner)
          (.visitMethodInsn mv Opcodes/INVOKEVIRTUAL box-owner unbox-name unbox-desc false)
          (when-let [conv (numeric-widen-narrow-opcode unbox-kind java-kind)]
            (.visitInsn mv conv))
          (.visitInsn mv return))

        (.isArray ^Class return-class)
        (.visitInsn mv Opcodes/ARETURN)

        :else
        (do
          ;; A Nex String returned to Java as its text.
          (when (#{String CharSequence} return-class)
            (emit-runtime-invoke-1! mv "host-string"))
          (.visitTypeInsn mv Opcodes/CHECKCAST (reference-type-internal-name return-class))
          (.visitInsn mv Opcodes/ARETURN))))
    (.visitMaxs mv 0 0)
    (.visitEnd mv)))

(defn- emit-field-getter!
  "A no-argument method returning the Object-typed field (:field) of `this`."
  [^ClassWriter cw {:keys [name descriptor owner field]}]
  (let [^MethodVisitor mv (.visitMethod cw Opcodes/ACC_PUBLIC name descriptor nil nil)]
    (.visitCode mv)
    (.visitVarInsn mv Opcodes/ALOAD 0)
    (.visitFieldInsn mv Opcodes/GETFIELD owner field "Ljava/lang/Object;")
    (.visitInsn mv Opcodes/ARETURN)
    (.visitMaxs mv 0 0)
    (.visitEnd mv)))

(defn emit-method!
  [^ClassWriter cw method-spec]
  (case (:kind method-spec)
    :field-getter (emit-field-getter! cw method-spec)
    :object-equals (emit-object-equals! cw method-spec)
    :object-hash-code (emit-object-hash-code! cw method-spec)
    :default-constructor (emit-default-constructor! cw method-spec)
    :launcher-main (emit-launcher-main! cw method-spec)
    :user-default-constructor (emit-user-default-constructor! cw method-spec)
    :set-outer (emit-set-outer-method! cw method-spec)
    :class-initializer (emit-class-initializer! cw method-spec)
    :eval-from-ir (emit-eval-method! cw method-spec)
    :repl-fn (emit-repl-fn-method! cw method-spec)
    :instance-ctor-fn (emit-instance-fn-method! cw method-spec)
    :abstract-instance-fn (emit-abstract-instance-fn-method! cw method-spec)
    :instance-fn (emit-instance-fn-method! cw method-spec)
    :interface-bridge (emit-interface-bridge-method! cw method-spec)
    (throw (ex-info "Unsupported method emission kind"
                    {:method-spec method-spec}))))

(defn- resolve-super-chain
  "Walk KNOWN-SUPERS (internal class name -> super internal class name) from
   NAME up to java/lang/Object, stopping (without necessarily reaching
   Object) at the first ancestor KNOWN-SUPERS doesn't have an entry for —
   that ancestor is assumed to be a real, already-loadable JVM class the
   default reflection-based algorithm can resolve from there."
  [known-supers name]
  (loop [name name acc [name]]
    (if (= name "java/lang/Object")
      acc
      (if-let [super (get known-supers name)]
        (recur super (conj acc super))
        acc))))

(defn- local-common-super-class
  "Resolve the common ancestor of TYPE1/TYPE2 using KNOWN-SUPERS, without
   touching `Class/forName` (ASM's `ClassWriter/getCommonSuperClass` default,
   which requires the class to already be loadable on some classloader —
   impossible for a class this very compilation is still emitting bytecode
   for, e.g. two different anonymous-function classes merging into one
   `Function`-typed local at a control-flow join). Returns nil (defer to the
   caller's reflection fallback) unless at least one of TYPE1/TYPE2 is a
   class this compilation unit itself generates."
  [known-supers type1 type2]
  (when (and known-supers (or (contains? known-supers type1) (contains? known-supers type2)))
    (let [chain2 (set (resolve-super-chain known-supers type2))]
      (some chain2 (resolve-super-chain known-supers type1)))))

(defn- make-class-writer
  "A ClassWriter whose COMPUTE_FRAMES common-superclass resolution consults
   KNOWN-SUPERS (internal name -> super internal name, for every class this
   compilation unit itself emits) before falling back to ASM's default
   reflection-based lookup — see `local-common-super-class`."
  ^ClassWriter [known-supers]
  (proxy [ClassWriter] [(+ ClassWriter/COMPUTE_FRAMES ClassWriter/COMPUTE_MAXS)]
    (getCommonSuperClass [type1 type2]
      (or (local-common-super-class known-supers type1 type2)
          (proxy-super getCommonSuperClass type1 type2)))))

(defn emit-class
  "Emit one minimal JVM class from a class spec and return bytecode. OPTS may
   include :known-supers (see `make-class-writer`)."
  ([class-spec] (emit-class class-spec {}))
  ([{:keys [internal-name super-name interfaces flags methods fields static-fields source-file]}
    {:keys [known-supers]}]
   (let [cw (make-class-writer known-supers)]
     (.visit cw
             class-version
             flags
             internal-name
             nil
             super-name
             (when (seq interfaces) (into-array String interfaces)))
     (when-let [sf (source-file-name source-file)]
       (.visitSource cw sf nil))
     (doseq [field fields]
       (emit-field! cw field))
     (doseq [field static-fields]
       (emit-field! cw field))
     (doseq [method methods]
       (emit-method! cw method))
     (.visitEnd cw)
     (.toByteArray cw))))

(defn compile-unit->bytes
  "Compile the first minimal IR unit to JVM bytecode. OPTS may include
   :known-supers (see `make-class-writer`)."
  ([unit] (compile-unit->bytes unit {}))
  ([unit opts]
   (emit-class (minimal-class-spec unit) opts)))

(defn compile-user-class->bytes
  ([class-spec] (compile-user-class->bytes class-spec {} {}))
  ([class-spec bootstrap-edn] (compile-user-class->bytes class-spec bootstrap-edn {}))
  ([class-spec bootstrap-edn opts]
   (emit-class (user-class-spec class-spec bootstrap-edn) opts)))

(defn compile-launcher->bytes
  ([launcher-spec] (compile-launcher->bytes launcher-spec {}))
  ([launcher-spec opts]
   (emit-class (launcher-class-spec launcher-spec) opts)))

;; ---------------------------------------------------------------------------
;; Methods from another source file
;;
;; The JVM records one SourceFile per class, so a stack frame names the file
;; of the class its method is in. A class may hold methods written in another
;; file, though: the routines an `extend` block in another module adds to it
;; (docs/proposals/open-features.md), or the program's free functions from an
;; interned module. Each such method moves to a companion class,
;; `<Class>$Src<N>`, whose SourceFile is that file, as a static method taking
;; the object first; the class keeps a same-named method forwarding to it, so
;; dispatch and every call site are unchanged. A static method's arguments,
;; and an instance method's `this` and arguments, occupy the same local slots
;; in both forms, so the body moves unchanged.

(def companion-suffix-pattern
  "Matches the suffix that names a companion class (see split-foreign-methods)."
  #"\$Src\d+$")

(defn- emit-companion-forwarder!
  [^ClassWriter cw access name desc companion companion-desc]
  (let [^MethodVisitor mv (.visitMethod cw access name desc nil nil)
        static? (pos? (bit-and access Opcodes/ACC_STATIC))]
    (.visitCode mv)
    (loop [[^Type t & more] (cond->> (seq (Type/getArgumentTypes ^String desc))
                              (not static?) (cons (Type/getObjectType "java/lang/Object")))
           slot 0]
      (when t
        (.visitVarInsn mv (.getOpcode t Opcodes/ILOAD) slot)
        (recur more (+ slot (.getSize t)))))
    (.visitMethodInsn mv Opcodes/INVOKESTATIC companion name companion-desc false)
    (.visitInsn mv (.getOpcode (Type/getReturnType ^String desc) Opcodes/IRETURN))
    (.visitMaxs mv 0 0)
    (.visitEnd mv)))

(defn split-foreign-methods
  "CLASS-BYTES, the class INTERNAL-NAME compiled from SOURCE-FILE, as
   {internal name -> bytes}: itself, and a companion class for each other
   file FOREIGN ({JVM method name -> source file}) names, holding that file's
   methods. Just the class itself when FOREIGN names no other file."
  [^bytes class-bytes internal-name source-file foreign {:keys [known-supers]}]
  (let [own (source-file-name source-file)
        foreign (into {} (keep (fn [[m f]]
                                 (let [n (source-file-name f)]
                                   (when (and n (not= n own)) [m n]))))
                      foreign)]
    (if (empty? foreign)
      {internal-name class-bytes}
      (let [files (vec (distinct (vals foreign)))
            companions (into {}
                             (map-indexed
                              (fn [i f]
                                (let [cname (str internal-name "$Src" (inc i))
                                      cw (make-class-writer known-supers)]
                                  (.visit cw class-version
                                          (+ Opcodes/ACC_PUBLIC Opcodes/ACC_SUPER Opcodes/ACC_SYNTHETIC)
                                          cname nil "java/lang/Object" nil)
                                  (.visitSource cw f nil)
                                  [f {:name cname :writer cw}])))
                             files)
            owner (make-class-writer known-supers)
            visitor (proxy [ClassVisitor] [Opcodes/ASM9 owner]
                      (visitMethod [access name desc signature exceptions]
                        (if-let [{cname :name ^ClassWriter cw :writer} (some-> (get foreign name) companions)]
                          (let [static? (pos? (bit-and access Opcodes/ACC_STATIC))
                                cdesc (if static? desc (str "(L" internal-name ";" (subs desc 1)))]
                            (emit-companion-forwarder! owner access name desc cname cdesc)
                            ;; The body, read on into the companion.
                            (.visitMethod cw
                                          (+ Opcodes/ACC_PUBLIC Opcodes/ACC_STATIC
                                             (bit-and access Opcodes/ACC_SYNTHETIC))
                                          name cdesc signature exceptions))
                          (proxy-super visitMethod access name desc signature exceptions))))]
        (.accept (ClassReader. class-bytes) visitor ClassReader/SKIP_FRAMES)
        (into {internal-name (.toByteArray owner)}
              (map (fn [{cname :name ^ClassWriter cw :writer}]
                     (.visitEnd cw)
                     [cname (.toByteArray cw)]))
              (vals companions))))))
