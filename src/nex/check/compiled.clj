(ns nex.check.compiled
  "Running `nex check`'s steps on the compiled JVM backend, the one `nex FILE`
   runs.

   The program is compiled once, as `nex FILE` compiles it, together with a
   wrapper function for each step the checker may take: making an object
   with a given creation procedure, calling a given routine or free function,
   or making one of the `fn`s it passes as arguments. A step is a call of its
   wrapper with the step's arguments made into compiled values, so no step
   is compiled on its own:

     function nex_check_3(t: Stack[Integer], a1: Integer)
     do
       t.push(a1)
     end

   The wrapper makes a qualified call, so the class invariant is checked on
   entry and on exit as anywhere else.

   The program is compiled with nex.lower/*check-hooks?*: each routine then
   says when its precondition has held (nex.compiler.jvm.runtime/check-
   entered), which tells a bad input from a bug as the interpreter's
   :on-routine-entered does, and each `from` loop stops when its thread is
   interrupted, so a call that does not return can be stopped."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [nex.check.gen :as gen]
            [nex.check.model :as model]
            [nex.check.run :as run]
            [nex.compiler.jvm.classloader :as loader]
            [nex.compiler.jvm.file :as jvm-file]
            [nex.compiler.jvm.runtime :as rt]
            [nex.eval :as nex-eval]
            [nex.lower :as lower]
            [nex.types.concurrency :as conc]
            [nex.types.runtime :as types-rt])
  (:import [java.util.concurrent CompletableFuture]))

;;
;; Wrappers
;;

(defn step-key
  "The wrapper STEP calls: [:create type ctor arity], [:call owner name
   arity], or [:function name arity]."
  [{:keys [op type ctor target routine args]}]
  (case op
    :create [:create (model/type-text type) ctor (count args)]
    :call (if target
            [:call (:owner routine) (:name routine) (count args)]
            [:function (:name routine) (count args)])))

(defn- fn-key [text] [:fn text])

(defn- param-type
  "T as a wrapper's parameter: a refinement type seen through, so that the
   wrapper's call passes the value on with a check, as the step does."
  [model t]
  (model/type-text (first (model/resolve-alias model t))))

(defn- arg-names [params] (mapv #(str "a" (inc %)) (range (count params))))

(defn- call-text [head names]
  (str head (when (seq names) (str "(" (str/join ", " names) ")"))))

(defn- function-source
  "A wrapper function NAME taking PARAMS ([name type-text] pairs), returning
   RET (a type's text, or nil), with BODY, one statement."
  [name params ret body]
  (str "function " name "(" (str/join ", " (map (fn [[n t]] (str n ": " t)) params)) ")"
       (when ret (str ": " ret))
       "\ndo\n  " body "\nend\n"))

(defn- wrapper-source
  "The wrapper NAME for KEY: SPEC is the routine (or `fn` text) it calls."
  [model name [kind :as key] spec]
  (case kind
    :create (let [[_ type-text ctor] key
                  names (arg-names (:params spec))]
              (function-source name
                               (map vector names (map #(param-type model (:type %)) (:params spec)))
                               type-text
                               (str "result := create " type-text
                                    (when ctor (call-text (str "." ctor) names)))))
    :call (let [[_ owner] key
                names (arg-names (:params spec))
                ret (some-> (:return-type spec) model/type-text)
                call (call-text (str "t." (:name spec)) names)]
            (function-source name
                             (cons ["t" owner]
                                   (map vector names (map #(param-type model (:type %)) (:params spec))))
                             ret
                             (if ret (str "result := " call) call)))
    :function (let [names (arg-names (:params spec))
                    ret (some-> (:return-type spec) model/type-text)
                    call (str (:name spec) "(" (str/join ", " names) ")")]
                (function-source name
                                 (map vector names (map #(param-type model (:type %)) (:params spec)))
                                 ret
                                 (if ret (str "result := " call) call)))
    :fn (function-source name [] "Any" (str "result := " spec))))

(defn- reachable-wrappers
  "{key spec} for the objects and `fn`s the checker may make as arguments of
   type T or of the types those need in turn, as nex.check.gen makes them."
  [model types]
  (loop [queue (into clojure.lang.PersistentQueue/EMPTY (map (fn [t] [t 0]) types))
         seen #{}
         out {}]
    (if-let [[t depth] (peek queue)]
      (let [queue (pop queue)
            t (model/attached (first (model/resolve-alias model t)))
            text (model/type-text t)
            base (model/type-base t)]
        (if (or (contains? seen text) (> depth 6))
          (recur queue seen out)
          (let [seen (conj seen text)]
            (cond
              (model/function-type? t)
              (recur queue seen (into out (map (fn [f] [(fn-key f) f])) (gen/function-values model t)))

              (contains? model/collection-types base)
              (recur (into queue (map (fn [a] [a (inc depth)])) (model/type-args t)) seen out)

              ;; the values a task or an atomic reference holds (a channel
              ;; is made empty)
              (and (#{"Task" "Atomic_Reference"} base)
                   (not (contains? (:class-map model) base)))
              (recur (into queue (map (fn [a] [a (inc depth)])) (model/type-args t)) seen out)

              (contains? (:class-map model) base)
              (let [options (gen/creation-options model t)
                    ctors (for [{:keys [type constructors]} options
                                c (if (seq constructors) constructors [nil])]
                            [type c])]
                (recur (into queue (for [[_ c] ctors p (:params c)] [(:type p) (inc depth)]))
                       seen
                       (into out (map (fn [[type c]]
                                        [[:create (model/type-text type) (:name c) (count (:params c))]
                                         (or c {:params []})]))
                             ctors)))

              :else (recur queue seen out)))))
      out)))

(defn- planned-wrappers
  "{key spec} for every step the checker may take on UNITS (nex.check's,
   whose routines that cannot be called carry :skip)."
  [model units]
  (let [callable (fn [rs] (remove :skip rs))
        own (for [unit units
                  r (callable (:routines unit))]
              (if (:functions? unit)
                [[:function (:name r) (count (:params r))] r]
                [[:call (:owner r) (:name r) (count (:params r))] r]))
        creates (for [unit units
                      :when (not (:functions? unit))
                      c (if (empty? (:constructors unit)) [nil] (callable (:constructors unit)))]
                  [[:create (model/type-text (:type unit)) (:name c) (count (:params c))]
                   (or c {:params []})])
        arg-types (for [unit units
                        r (concat (callable (:routines unit)) (callable (:constructors unit)))
                        p (:params r)]
                    (:type p))]
    (merge (reachable-wrappers model arg-types)
           (into {} creates)
           (into {} own))))

;;
;; The program, compiled
;;

(defn- compile-program
  "The program at PATH compiled with WRAPPERS ({key name}) and their
   sources, for checking: {:loader :program-eval :classes :imports}."
  [path sources]
  (let [{:keys [source-id module-ast]} (nex-eval/prepare-file path {:extra-source sources})
        compiled (try
                   (binding [lower/*check-hooks?* true]
                     (jvm-file/compile-ast source-id (run/declarations module-ast)
                                           {:skip-type-check true :interns-merged? true}))
                   (catch Exception e
                     (throw (ex-info (str "the program could not be compiled: " (ex-message e)
                                          "\n  Run nex check with --interpret to use the tree-walking interpreter.")
                                     {} e))))
        ldr (loader/make-loader)]
    (doseq [[binary-name ^bytes bytecode] (:classes compiled)
            :when (not (str/starts-with? binary-name "nex.dispatch."))]
      (loader/define-class! ldr binary-name bytecode))
    (let [program (loader/resolve-class ldr (:program-class compiled))]
      {:loader ldr
       :program-eval (first (filter #(= "eval" (.getName ^java.lang.reflect.Method %)) (.getMethods ^Class program)))
       :classes (into {} (map (juxt :name identity)) (edn/read-string (:classes-edn compiled)))
       :imports (edn/read-string (:imports-edn compiled))})))

(defn- load-context
  "A fresh state for a sequence: the program's declarations run, its
   functions registered, and no objects yet."
  [{:keys [program wrappers] :as engine}]
  (let [{:keys [loader program-eval classes imports]} program
        state (rt/make-repl-state loader)]
    (rt/state-set-classes! state classes)
    (rt/state-set-imports! state imports)
    (binding [*out* (java.io.StringWriter.)]
      (.invoke ^java.lang.reflect.Method program-eval nil (object-array [state])))
    {:engine engine
     :state state
     :wrappers wrappers
     :callables (atom {})
     :fns (atom {})
     :env (atom {})}))

(defn- callable
  "The wrapper for KEY, as a function of the step's arguments, or nil."
  [{:keys [state wrappers callables]} key]
  (when-let [name (get wrappers key)]
    (or (get @callables name)
        (let [f (rt/registered-fn-callable state (rt/state-get-fn state name))]
          (swap! callables assoc name f)
          f))))

(defn- lookup [ctx name]
  (get @(:env ctx) name))

;;
;; Values
;;

(defn- ->compiled
  "Value V (nex.check.gen's) as the compiled program holds it, or ::missing
   when it names an `fn` with no wrapper."
  [ctx v]
  (let [all (fn [xs] (let [ys (mapv #(->compiled ctx %) xs)]
                       (if (some #{::missing} ys) ::missing ys)))]
    (case (:t v)
      :int (long (:v v))
      :int16 (types-rt/->nex-int16 (:v v))
      :int32 (types-rt/->nex-int32 (:v v))
      :byte (types-rt/->nex-byte (:v v))
      :real (double (:v v))
      :bool (boolean (:v v))
      :char (types-rt/->nex-char (:v v))
      :str (types-rt/->nex-string (:v v))
      :nil nil
      :ref (lookup ctx (:var v))
      :fn (or (get @(:fns ctx) (:text v))
              (if-let [f (callable ctx (fn-key (:text v)))]
                (let [value (f)]
                  (swap! (:fns ctx) assoc (:text v) value)
                  value)
                ::missing))
      :array (let [ys (all (:items v))]
               (if (= ::missing ys) ys (java.util.ArrayList. ^java.util.Collection ys)))
      :set (let [ys (all (:items v))]
             (if (= ::missing ys) ys (java.util.LinkedHashSet. ^java.util.Collection ys)))
      :map (let [ks (all (map first (:entries v)))
                 xs (all (map second (:entries v)))]
             (if (or (= ::missing ks) (= ::missing xs))
               ::missing
               (let [m (java.util.LinkedHashMap.)]
                 (doseq [[k x] (map vector ks xs)]
                   (.put m k x))
                 m)))
      :channel (rt/create-channel (:capacity v))
      :atomic (let [x (->compiled ctx (:v v))]
                (if (= ::missing x)
                  x
                  ((case (:class v)
                     "Atomic_Integer" rt/create-atomic-integer
                     "Atomic_Integer64" rt/create-atomic-integer64
                     "Atomic_Boolean" rt/create-atomic-boolean
                     "Atomic_Reference" rt/create-atomic-reference)
                   x)))
      ;; finished already, as `spawn do result := x end` would be once run
      :task (let [x (if (contains? v :v) (->compiled ctx (:v v)) nil)]
              (if (= ::missing x)
                x
                (conc/make-task (CompletableFuture/completedFuture x)))))))

(defn- field-values
  "The values of V's fields, when V is an object of one of the program's
   classes (made by LOADER)."
  [loader v]
  (when (and v (identical? loader (.getClassLoader (class v))))
    (loop [^Class c (class v) out []]
      (if (or (nil? c) (= Object c))
        out
        (recur (.getSuperclass c)
               (into out
                     (keep (fn [^java.lang.reflect.Field f]
                             (when-not (or (java.lang.reflect.Modifier/isStatic (.getModifiers f))
                                           (str/starts-with? (.getName f) "__"))
                               (try (.setAccessible f true)
                                    (.get f v)
                                    (catch Exception _ nil)))))
                     (.getDeclaredFields c)))))))

;;
;; Running a step
;;

(defn- run-step
  "Run STEP in CTX: its outcome (see nex.check.run/classify), with :value,
   the value it bound, if any. A step with no wrapper (one the checker did
   not plan for, which is its own mistake) is :invalid, and counted."
  [ctx step timeout-ms]
  (let [routine (:routine step)
        f (callable ctx (step-key step))
        args (->compiled ctx {:t :array :items (:args step)})]
    (if (or (nil? f) (= ::missing args))
      (do (swap! (:misses (:engine ctx)) inc)
          {:status :invalid})
      (let [args (if (:target step) (into [(lookup ctx (:target step))] args) (vec args))
            wanted (:routine-name routine)
            ;; `create C` with no constructor checks no precondition.
            entered (atom (and (= :create (:op step)) (nil? (:ctor step))))
            r (run/run-with-timeout
               (fn []
                 (.set ^ThreadLocal rt/check-entered-hook
                       (fn [name] (when (= name wanted) (reset! entered true))))
                 (apply f args))
               timeout-ms)]
        (cond
          (:timeout? r) {:status :fail :kind :hang}
          (:thrown r) (run/classify (:thrown r) routine @entered)
          :else (let [bound (first (run/step-defines step))]
                  (when bound
                    (swap! (:env ctx) assoc bound (:value r)))
                  (cond-> {:status :ok}
                    bound (assoc :value (:value r)))))))))

(defn engine
  "Running steps on the compiled backend (see nex.check.run/interpreter-
   engine for what an engine is): the program at PATH compiled with a
   wrapper for each step the checker may take on UNITS, as MODEL describes
   them. :misses counts steps that had no wrapper."
  [path model units]
  (let [plans (planned-wrappers model units)
        names (into {} (map-indexed (fn [i k] [k (str "nex_check_" (inc i))])) (keys plans))
        sources (str/join "\n" (map (fn [[k spec]] (wrapper-source model (names k) k spec)) plans))
        program (compile-program path sources)
        e {:name "compiled"
           :program program
           :wrappers names
           :misses (atom 0)}]
    (assoc e
           :load #(load-context e)
           :run-step run-step
           :lookup lookup
           :object? some?
           :field-values (partial field-values (:loader program)))))
