(ns nex.body-changes
  "Small changes to a routine's body, for `nex weak` (nex.weak-contracts):
   a comparison or an operator changed, a condition that always or never
   holds, a statement left out, a value put in another's place, and the
   whole body replaced by one assignment. What each makes may not
   type-check; whoever asked finds out.

   Nothing that only the proof reads is changed: a loop's invariant and
   variant, an `assert`, ghost code. Nor is a `fn` or what a `rescue` does."
  (:require [clojure.string :as str]
            [nex.fmt :as fmt]))

;; ---------------------------------------------------------------------------
;; Kinds of value, as nex.prove has them

(defn kind-of-type
  "The kind of a value of type T, or nil for one with no simple values."
  [t]
  (cond
    (string? t) (get {"Integer" :int "Boolean" :bool "String" :str "Real" :real "Char" :char} t)
    (and (map? t) (= "Array" (:base-type t)) (not (:detachable t)))
    (when-let [k (kind-of-type (first (:type-args t)))] [:array k])))

(defn- integer [n] {:type :integer :value n :value-str (str n)})

(defn- constants
  "Simple values of KIND, as expressions."
  [kind]
  (case kind
    ;; The greatest integer last: it meets any `at least`.
    :int [(integer 0) (integer 1) (integer Long/MAX_VALUE)]
    :bool [{:type :boolean :value true} {:type :boolean :value false}]
    :str [{:type :string :value ""}]
    :real [{:type :real :value 0.0}]
    (if (vector? kind) [{:type :array-literal :elements []}] [])))

(defn- expression-kind
  "The kind of expression E, NAMES being {name kind}; nil when not known."
  [names e]
  (case (:type e)
    :integer :int
    :boolean :bool
    :string :str
    :real :real
    :identifier (get names (:name e))
    :binary (if (#{"<" "<=" ">" ">=" "=" "/=" "and" "or"} (:operator e))
              :bool
              (expression-kind names (:left e)))
    nil))

;; ---------------------------------------------------------------------------
;; Expressions

(defn- placed
  "NODE where OLD is in the file."
  [old node]
  (merge node (select-keys old [:dbg/line :dbg/col])))

(def ^:private other-operators
  {"<" ["<=" ">"] "<=" ["<" ">="] ">" [">=" "<"] ">=" [">" "<="]
   "=" ["/="] "/=" ["="]
   "and" ["or"] "or" ["and"]
   "+" ["-"] "-" ["+"] "*" ["+"] "/" ["*"] "%" ["/"]})

(defn- in-parts
  "NODE with each change of the parts at KEYS, CHANGE giving those of one."
  [node keys change]
  (for [k keys
        :let [part (get node k)]
        :when (map? part)
        part' (change part)]
    (assoc node k part')))

(defn- changed-each
  "XS with one of them changed, for each change of each."
  [xs change]
  (for [i (range (count xs)) x' (change (nth xs i))]
    (assoc (vec xs) i x')))

(defn- expressions
  "E with one small change inside it."
  [e]
  (case (:type e)
    :binary (concat (for [o (other-operators (:operator e))] (assoc e :operator o))
                    (in-parts e [:left :right] expressions))
    :unary (concat (when (= "not" (:operator e)) [(:expr e)])
                   (in-parts e [:expr] expressions))
    :integer (when (integer? (:value e))
               (for [n [(dec' (:value e)) (inc' (:value e))] :when (<= 0 n Long/MAX_VALUE)]
                 (placed e (integer n))))
    :boolean [(update e :value not)]
    :call (concat (in-parts e [:target] expressions)
                  (for [args (changed-each (:args e) expressions)] (assoc e :args args)))
    :when (in-parts e [:condition :consequent :alternative] expressions)
    :array-literal (for [es (changed-each (:elements e) expressions)] (assoc e :elements es))
    nil))

(defn- values
  "What to put in place of the value E, of KIND: names of NAMES that hold
   such a value, simple ones, and E with a small change, or with another
   element when it writes an array out."
  [names kind e]
  (concat (when kind
            (for [v (concat (for [[n k] names :when (= k kind)] {:type :identifier :name n})
                            (constants kind))
                  :when (not= (dissoc e :dbg/line :dbg/col) v)]
              (placed e v)))
          (when (and (vector? kind) (= :array-literal (:type e)))
            (for [es (changed-each (:elements e) #(values names (second kind) %))]
              (assoc e :elements es)))
          (expressions e)))

(defn- conditions
  "What to put in place of the condition E."
  [e]
  (concat (for [b [true false] :when (not= b (:value e))] (placed e {:type :boolean :value b}))
          (expressions e)))

;; ---------------------------------------------------------------------------
;; Statements
;;
;; A change is {:line l :was text :now text} with :with, the statement or
;; the statements with it made; :now is nil for what is left out.

(defn- one-line
  "TEXT on one line, cut where it goes on."
  [text]
  (let [lines (map str/trim (str/split-lines (str/trim text)))]
    (if (next lines) (str (first lines) " ...") (first lines))))

(defn- statement-text [s] (one-line (fmt/format-statement s 0)))

(declare statement-changes)

(defn- only-for-proof? [s]
  (or (:ghost? s) (:synthetic s) (:contract-only s) (= :assert (:type s))))

(defn- in-statements
  "The changes of the statements SS, :with being all of them."
  [names ss]
  (let [ss (vec ss)]
    (apply concat
           (for [i (range (count ss))
                 :let [s (nth ss i)]
                 :when (and (map? s) (not (only-for-proof? s)))]
             (concat
              (when-not (= :let (:type s))
                [{:line (:dbg/line s) :was (statement-text s) :now nil
                  :with (into (subvec ss 0 i) (subvec ss (inc i)))}])
              (for [c (statement-changes names s)]
                (update c :with #(assoc ss i %))))))))

(defn- in-key
  "The changes inside the statements of S at K."
  [names s k]
  (let [part (get s k)]
    (for [c (cond (sequential? part) (in-statements names part)
                  (map? part) (statement-changes names part))]
      (update c :with #(assoc s k %)))))

(defn- condition-changes
  "The changes of the condition of X at K, SHOW giving its line as text."
  [x k line show changes]
  (for [e (changes (get x k))]
    {:line line :was (show (get x k)) :now (show e) :with (assoc x k e)}))

(defn- element-kind
  "The kind of A, an argument of the call S, when S puts it in an array."
  [names {:keys [target method args]} a]
  (let [kind (when (string? target) (get names target))]
    (when (and (vector? kind) (#{"add" "set" "add_at"} method) (identical? a (last args)))
      (second kind))))

(defn- target-kind [names {:keys [type target name field]}]
  (get names (case type :let name :member-assign field target)))

(defn- statement-changes
  "The changes of the statement S, NAMES being {name kind}."
  [names s]
  (let [line (:dbg/line s)
        with (fn [s'] {:line line :was (statement-text s) :now (statement-text s') :with s'})]
    (case (:type s)
      (:assign :member-assign :let)
      (let [own (case (:type s) :let (:name s) :assign (:target s) nil)
            kind (or (target-kind names s) (expression-kind names (:value s)))]
        (for [v (values (dissoc names own) kind (:value s))] (with (assoc s :value v))))
      :call
      (for [args (changed-each (:args s) (fn [a] (values names (or (expression-kind names a)
                                                                   (element-kind names s a)) a)))]
        (with (assoc s :args args)))
      :if
      (concat
       (condition-changes s :condition line #(str "if " (fmt/format-expression %) " then") conditions)
       (in-key names s :then)
       (apply concat
              (for [i (range (count (:elseif s)))
                    :let [e (nth (:elseif s) i)]]
                (for [c (concat (condition-changes e :condition (or (:dbg/line (:condition e)) line)
                                                   #(str "elseif " (fmt/format-expression %) " then") conditions)
                                (in-key names e :then))]
                  (update c :with #(assoc s :elseif (assoc (vec (:elseif s)) i %))))))
       (in-key names s :else))
      :loop
      (concat (in-key names s :init)
              ;; `across` and `repeat` have an `until` nobody wrote
              (when-not (or (:synthetic (first (:init s))) (= "__repeat_i__" (:name (first (:init s)))))
                (condition-changes s :until (or (:dbg/line (:until s)) line)
                                   #(str "until " (fmt/format-expression %)) expressions))
              (in-key names s :body))
      (:case :match)
      (concat (apply concat
                     (for [i (range (count (:clauses s)))]
                       (for [c (in-key names (nth (:clauses s) i) :body)]
                         (update c :with #(assoc s :clauses (assoc (vec (:clauses s)) i %))))))
              (in-key names s :else))
      :scoped-block (in-key names s :body)
      nil)))

(defn changes
  "The changes to the body of ROUTINE, a node of the AST:
   [{:body b :whole? w :line l :was text :now text}], those that replace the
   whole of it first. NAMES is {name kind}: its parameters, its variables
   and the fields it can read, `result` with them when it has one."
  [{:keys [body params return-type]} names]
  (let [result-kind (when return-type (kind-of-type return-type))
        parameters (for [{:keys [name type]} params :when (and result-kind (= result-kind (kind-of-type type)))]
                     {:type :identifier :name name})
        whole (cons {:body [] :whole? true :now nil}
                    (for [v (concat parameters (when result-kind (constants result-kind)))
                          :let [s (placed (first body) {:type :assign :target "result" :value (placed (first body) v)})]]
                      {:body [s] :whole? true :now (statement-text s)}))
        parts (for [c (in-statements names body)] (-> c (assoc :body (:with c)) (dissoc :with)))
        plain (fn [b] (fmt/without-positions b))]
    (->> (concat whole parts)
         (reduce (fn [[seen out] c]
                   (let [p (plain (:body c))]
                     (if (seen p) [seen out] [(conj seen p) (conj out c)])))
                 [#{(plain (vec body))} []])
         second)))
