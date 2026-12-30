(ns nex.check.run
  "Running `nex check`'s steps on the interpreter, and saying what each one
   did, on either backend (nex.check.compiled runs them compiled).

   A step is Nex code the checker wrote: `let o1 := create Stack[Integer].make(3)`,
   `o1.push(5)`, `let r2 := o1.pop`. It runs in a context holding the
   program's classes and functions, and the variables earlier steps made. Its
   outcome is :ok; :invalid when the routine it calls was not entered because
   its precondition did not hold (the checker chose a bad input, so the step
   is dropped); or a failure. The interpreter tells which by calling
   :on-routine-entered once the called routine's precondition has held: a
   precondition that fails after that point was broken by the routine."
  (:require [clojure.string :as str]
            [nex.check.gen :as gen]
            [nex.check.model :as model]
            [nex.interpreter :as interp]
            [nex.parser :as parser]
            [nex.types.concurrency :as conc]
            [nex.types.runtime :as rt]))

;;
;; Steps as Nex
;;

(defn- args-text [args]
  (str "(" (str/join ", " (map gen/render args)) ")"))

(defn step-text
  "STEP as a line of Nex."
  [{:keys [op var type ctor target routine args bind value]}]
  (case op
    ;; a name for a value, so that it can be looked at after a call
    :let (str "let " var " := " (gen/render value))
    :create (str "let " var " := create " (model/type-text type)
                 (when ctor (str "." ctor (when (seq args) (args-text args)))))
    :call (str (when bind (str "let " bind " := "))
               (when target (str target "."))
               (:name routine)
               ;; A function called with no arguments still needs its
               ;; parentheses; without them it names the function.
               (if (or (seq args) (:function? routine)) (args-text args) ""))))

(defn step-defines
  "The variables STEP makes."
  [{:keys [op var bind]}]
  (case op
    (:create :let) #{var}
    :call (if bind #{bind} #{})))

(defn step-uses
  "The variables STEP reads."
  [{:keys [target args value]}]
  (into (if target #{target} #{}) (mapcat gen/refs) (cond-> args value (conj value))))

;;
;; The program, loaded
;;

(defn- simple-value?
  "Is EXPR built from literals alone, so a top-level `let` of it is a
   constant the classes may read, safe to run without the rest of the
   program's statements?"
  [expr]
  (case (:type expr)
    (:integer :byte :int16 :int32 :real :boolean :char :string :nil) true
    (:array-literal :set-literal) (every? simple-value? (:elements expr))
    :unary (simple-value? (:expr expr))
    false))

(defn declarations
  "AST, the program as the interpreter runs it, without the statements that
   would run it: its declarations, `console` and `program`, and top-level
   `let`s of constants."
  [ast]
  (update ast :statements
          (fn [stmts]
            (filterv #(and (= :let (:type %))
                           (or (#{"console" "program"} (:name %))
                               (simple-value? (:value %))))
                     stmts))))

(defn load-context
  "A fresh interpreter context holding the declarations of the program
   (see declarations) from file SOURCE-ID."
  [source-id decls]
  (let [ctx (assoc (interp/make-context)
                   :debug-source source-id
                   :receiver-types (:receiver-types decls)
                   :interruptible? true)]
    (binding [*out* (java.io.StringWriter.)]
      (interp/eval-node ctx decls))
    ctx))

(def ^:private parsed
  "Step text -> its statements. A shrink replays the same steps many times."
  (atom {}))

(defn- statements-of [text]
  (or (get @parsed text)
      (let [stmts (:statements (parser/ast text))]
        (when (< (count @parsed) 20000)
          (swap! parsed assoc text stmts))
        stmts)))

(defn lookup
  "The value of variable NAME in CTX, or nil."
  [ctx name]
  (try (interp/env-lookup (:current-env ctx) name)
       (catch Exception _ nil)))

;;
;; What a step did
;;

(defn- chain [^Throwable t]
  (take-while some? (iterate #(.getCause ^Throwable %) t)))

(defn- contract-kind [data]
  (or (:contract-type data)
      (when (= :nex-contract-violation (:type data)) (:kind data))))

(defn- violation
  "[throwable ex-data] for the exception in T's cause chain that says what
   failed, or nil."
  [t]
  (some (fn [c]
          (let [d (ex-data c)]
            (when (or (contract-kind d) (:builtin-kind d) (= :nex-exception (:type d)))
              [c d])))
        (chain t)))

(defn- refinement-name
  "The refinement type a failed refinement check was for (nex.walker raises
   it as \"Refinement_Violation/<name>\")."
  [data]
  (when (= "Refinement_Violation" (:builtin-kind data))
    (or (:label data) "")))

(defn classify
  "What throwing T, in a step that calls ROUTINE (a model routine), says:
   ENTERED? whether ROUTINE's precondition had held."
  [^Throwable t routine entered?]
  (let [[carrier data] (violation t)
        kind (contract-kind data)
        root (last (chain t))
        message (or (some-> ^Throwable carrier .getMessage) (ex-message t) (str t))
        refinement (when data (refinement-name data))
        param-refinements (set (:refinements routine))]
    (cond
      ;; A channel operation that would have waited for ever: no other task
      ;; can use the channels the checker passes (conc/call-alone). An input
      ;; that cannot be tested, as one that breaks the precondition is.
      (some conc/would-wait-alone? (chain t))
      {:status :invalid :would-wait? true}

      (some #(instance? InterruptedException %) (chain t))
      {:status :fail :kind :hang}

      (and (= "Precondition" kind) (not entered?)
           (= (:routine data) (:routine-name routine)))
      {:status :invalid}

      (and refinement (contains? param-refinements refinement))
      {:status :invalid}

      (and (= "Class invariant" kind) (:on-entry-of data))
      {:status :fail :kind :invariant-on-entry :label (:label data)
       :violated (:routine data) :message message}

      kind
      {:status :fail
       :kind (case kind
               "Precondition" (if entered? :callee-precondition :contract-error)
               "Postcondition" :postcondition
               "Class invariant" :invariant
               "Loop invariant" :loop-invariant
               ("Loop variant" "Loop variant bound") :loop-variant
               "Assertion" :assertion
               :contract)
       :contract kind
       :label (:label data)
       :violated (:routine data)
       :message message}

      (= "Variant_Violation" (:builtin-kind data))
      {:status :fail :kind :loop-variant :violated (:routine data) :message message}

      refinement
      {:status :fail :kind :refinement :label refinement :message message}

      ;; The routine reported an error itself, with `raise`: a failure only
      ;; when the checker is asked to count these (nex check --strict).
      (= :nex-exception (:type data))
      {:status :raised :kind :raised :message message}

      (instance? StackOverflowError root)
      {:status :fail :kind :crash :class "Stack_Overflow" :message "stack overflow"}

      :else
      (let [[cls msg] (or (rt/builtin-failure root) ["Host_Exception" (str root)])]
        (if (and (not entered?) (= "Host_Exception" cls))
          ;; Not in the routine: the precondition or invariant could not be
          ;; evaluated, or the step itself is wrong.
          {:status :fail :kind :error :class cls :message (or msg message)}
          {:status :fail :kind :crash :class cls :message (or msg message)})))))

(defn signature
  "What makes two failures the same one. A broken contract is told by the
   contract itself (kind, label, and the routine it belongs to), however the
   call reached it; a crash or a hang by the routine called and what went
   wrong, not the message, which often holds the input that caused it."
  [routine outcome]
  (if (:violated outcome)
    [(:kind outcome) (:label outcome) (:violated outcome)]
    [(:routine-name routine) (:kind outcome) (:label outcome) (:class outcome)]))

;;
;; Running a step
;;

(def ^:dynamic *alone?*
  "Whether a call runs alone: no task but its own can use a channel it is
   given, since routines that start tasks are not called (see
   conc/call-alone). Not so under --allow-effects."
  true)

(defn run-with-timeout
  "Call F on a fresh thread with a deep stack; its value, or what it threw.
   Past TIMEOUT-MS the thread is interrupted, which stops a loop or a
   recursion (interpreted, or compiled for checking); {:timeout? true}
   then. F runs alone (conc/call-alone) when *alone?*: no other task can use
   a channel it is given, so a channel operation that would wait does not."
  [f timeout-ms]
  (let [alone? *alone?*
        result (promise)
        thread (Thread. nil
                        (fn []
                          (deliver result
                                   (try {:value (if alone? (conc/call-alone f) (f))}
                                        (catch Throwable t {:thrown t}))))
                        "nex-check"
                        (* 512 1024 1024))]
    (.setDaemon thread true)
    (.start thread)
    (let [r (deref result timeout-ms nil)]
      (or r
          (do (.interrupt thread)
              ;; Give a loop the chance to notice and unwind.
              (deref result 2000 nil)
              {:timeout? true})))))

(defn run-step
  "Run STEP in CTX. Its outcome (see classify), with :value, the value it
   bound, if any."
  [ctx step timeout-ms]
  (let [routine (:routine step)
        ;; `create C` with no constructor checks no precondition.
        entered (atom (and (= :create (:op step)) (nil? (:ctor step))))
        run-ctx (assoc ctx :on-routine-entered
                       (fn [c] (when (= 1 (:debug-depth c)) (reset! entered true))))
        text (step-text step)
        r (run-with-timeout
           (fn []
             (binding [*out* (java.io.StringWriter.)]
               (interp/with-value-semantics* run-ctx
                 (fn []
                   (doseq [s (statements-of text)]
                     (interp/eval-node run-ctx s))))))
           timeout-ms)]
    (cond
      (:timeout? r) {:status :fail :kind :hang}
      (:thrown r) (classify (:thrown r) routine @entered)
      :else (let [bound (first (step-defines step))]
              (cond-> {:status :ok}
                bound (assoc :value (lookup ctx bound)))))))

(defn interpreter-engine
  "Running steps on the interpreter: what nex.check needs of a backend.
   :load makes a fresh context for a sequence; :run-step runs a step in it;
   :lookup reads a variable; :object? tells an object of the program's
   classes; :field-values gives an object's field values."
  [source-id decls]
  {:name "interpreted"
   :load #(load-context source-id decls)
   :run-step run-step
   :lookup lookup
   :object? interp/nex-object?
   :field-values (fn [v] (when (interp/nex-object? v) (vals (:fields v))))})
