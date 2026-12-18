(ns nex.fmt
  "`nex format`, and Nex source text for an expression (used in error
   messages)."
  (:require [clojure.string :as str]
            [clojure.walk :as walk]
            [nex.parser :as p])
  (:gen-class))

(def indent-size 2)

(defn indent
  "Create indentation string for given level"
  [level]
  (str/join (repeat (* level indent-size) " ")))

(defn format-visibility
  "Format visibility modifier"
  [{:keys [type classes]}]
  (case type
    :private "private "
    :selective (str "-> " (str/join ", " classes) " ")
    :public ""))

;; ---------------------------------------------------------------------------
;; Nex source text for a type, an expression or a statement, from the AST:
;; for error messages, editor hovers and `nex doc`. The text is what you
;; would write: generic types as `Array[String]`, lambdas as `fn (w) => ...`,
;; and parentheses wherever the AST's shape needs them to read the same
;; (the parser drops the ones in the source).
;; ---------------------------------------------------------------------------

(defn format-type
  "Nex source text for a type: `Integer`, `?Array[Map[String, Integer]]`,
   `Function(Integer): String`."
  [type-expr]
  (cond
    (nil? type-expr) "Void"
    (string? type-expr) type-expr
    (map? type-expr)
    (let [base (:base-type type-expr)
          args (or (:type-args type-expr) (:type-params type-expr))
          core (cond
                 (contains? type-expr :param-types)
                 (str "Function("
                      (str/join ", " (map (fn [p]
                                            (if (map? p)
                                              (str (when (:name p) (str (:name p) ": "))
                                                   (format-type (:type p)))
                                              (format-type p)))
                                          (:param-types type-expr)))
                      ")"
                      (when-let [r (:return-type type-expr)]
                        (when (not= "Void" r) (str ": " (format-type r)))))
                 (seq args) (str base "[" (str/join ", " (map format-type args)) "]")
                 :else base)]
      (if (:detachable type-expr) (str "?" core) core))
    :else (str type-expr)))

(declare format-statement format-statements)

;; How tightly each binary operator binds, from the grammar: `implies`
;; loosest, then or, and, equality, comparison, + -, * / % ^.
(def ^:private binary-precedence
  {"implies" 1
   "or" 2
   "and" 3
   "=" 4 "/=" 4 "==" 4 "/==" 4 "!=" 4
   "<" 5 "<=" 5 ">" 5 ">=" 5
   "+" 6 "-" 6
   "*" 7 "/" 7 "%" 7 "^" 7})

(def ^:private unary-precedence 8)
(def ^:private postfix-precedence 9)

(defn- expression-precedence
  "How tightly EXPR holds together as an operand: a binary operator's level,
   unary 8, and 9 for everything that can be the target of a `.call`.
   Lambdas, `convert` and `create` read on to the right as far as they can,
   so they are 0: always in parentheses as an operand."
  [expr]
  (if (map? expr)
    (case (:type expr)
      :binary (get binary-precedence (:operator expr) 1)
      (:unary :attached-test :old) unary-precedence
      (:anonymous-function :convert :create :spawn) 0
      postfix-precedence)
    postfix-precedence))

(declare format-expression)


(defn- operand
  "EXPR as an operand that needs at least precedence MIN, in parentheses if
   it binds more loosely."
  [expr min]
  (let [text (format-expression expr)]
    (if (< (expression-precedence expr) min) (str "(" text ")") text)))

(defn- escape-string [s]
  (-> s
      (str/replace "\\" "\\\\")
      (str/replace "\"" "\\\"")
      (str/replace "\n" "\\n")
      (str/replace "\t" "\\t")
      (str/replace "\r" "\\r")))

(defn- format-char [c]
  ;; C is a code point (the walker's :char value); a Character or a
  ;; one-character string is accepted too.
  (let [cp (int (cond (integer? c) c
                      (char? c) (int (char c))
                      :else (.codePointAt (str c) 0)))]
    (case cp
      10 "#newline"
      9 "#tab"
      32 "#space"
      13 "#return"
      0 "#nul"
      (if (or (Character/isDigit cp) (Character/isISOControl cp)
              (Character/isWhitespace cp))
        (str "#" cp)
        (str "#" (String. (Character/toChars cp)))))))

(defn- format-args [args]
  (str "(" (str/join ", " (map format-expression args)) ")"))

(defn- format-generic-args [args]
  (when (seq args) (str "[" (str/join ", " (map format-type args)) "]")))

(defn- format-lambda-params [params]
  (str/join ", " (map (fn [{:keys [name type]}]
                        (if type (str name ": " (format-type type)) name))
                      params)))

(defn- format-assertions-inline [keyword assertions]
  (when (seq assertions)
    (str " " keyword " "
         (str/join " " (map (fn [{:keys [label condition]}]
                              (str (when label (str label ": ")) (format-expression condition)))
                            assertions)))))

(defn- format-lambda
  "`fn (w) => w.length <= n`, or `fn (x: T): R do ... end`."
  [{:keys [params return-type expression-body body require ensure]}]
  (let [head (str "fn (" (format-lambda-params params) ")"
                  (when return-type (str ": " (format-type return-type))))]
    (if (and expression-body (empty? require) (empty? ensure))
      (str head " => " (format-expression expression-body))
      (let [stmts (if expression-body
                    [{:type :assign :target "result" :value expression-body}]
                    body)
            contracts (str (format-assertions-inline "require" require))
            post (str (format-assertions-inline "ensure" ensure))]
        (if (and (= 1 (count stmts)) (not (str/includes? (format-statement (first stmts) 0) "\n")))
          (str head contracts " do " (format-statement (first stmts) 0) post " end")
          (str head contracts " do\n" (format-statements stmts 1) "\n" post (when (seq post) "\n") "end"))))))

(defn format-expression
  "Nex source text for an expression."
  [expr]
  (cond
    (nil? expr) "nil"
    (string? expr) expr
    (number? expr) (str expr)
    (boolean? expr) (str expr)
    (map? expr)
    (case (:type expr)
      :integer (or (:source expr) (:value-str expr) (str (:value expr)))
      :byte (or (:source expr) (str (:value expr) "u8"))
      :int16 (or (:source expr) (str (:value expr) "i16"))
      :int32 (or (:source expr) (str (:value expr) "i32"))
      :real (or (:source expr) (str (:value expr)))
      :string (str "\"" (escape-string (str (:value expr))) "\"")
      :char (format-char (:value expr))
      :boolean (str (:value expr))
      :nil "nil"
      :this "this"
      :super "super"
      :identifier (:name expr)
      :old (str "old " (operand (:expr expr) postfix-precedence))
      :spawn (str "spawn do\n" (format-statements (:body expr) 1) "\nend")
      :convert (str "convert " (format-expression (:value expr))
                    " to " (:var-name expr) ": " (format-type (:target-type expr)))
      :attached-test (str "?" (operand (:value expr) postfix-precedence) " as " (:var-name expr))
      :binary (let [op (:operator expr)
                    level (get binary-precedence op 1)
                    right-assoc? (= "implies" op)]
                (str (operand (:left expr) (if right-assoc? (inc level) level))
                     " " op " "
                     (operand (:right expr) (if right-assoc? level (inc level)))))
      :unary (let [op (:operator expr)
                   text (operand (:expr expr) unary-precedence)]
               (str op (when (= "not" op) " ")
                    ;; After `-`, parenthesise a bare integer constant (`-5i16`
                    ;; would read as one negative constant, and `-(32768i16)`,
                    ;; out of range, would become valid) and an operand
                    ;; starting with a minus (`--` starts a comment).
                    (if (and (= "-" op)
                             (or (str/starts-with? text "-")
                                 (#{:integer :int16 :int32} (:type (:expr expr)))))
                      (str "(" text ")")
                      text)))
      :when (str "when " (format-expression (:condition expr))
                 " then " (format-expression (:consequent expr))
                 " else " (format-expression (:alternative expr))
                 " end")
      :anonymous-function (format-lambda expr)
      :interval (str (format-expression (:low expr)) " |..| " (format-expression (:high expr)))
      :quantifier (str "across " (format-expression (:source expr)) " as " (:name expr)
                       " " (:quantifier expr) " " (format-expression (:body expr)) " end")
      :call (let [target (:target expr)
                  args (:args expr)
                  call-part (str (:method expr) (format-generic-args (:generic-args expr))
                                 (when (or (seq args) (:has-parens expr) (nil? target))
                                   (format-args args)))]
              (cond
                ;; Calling what an expression gives: `make_adder(1)(2)`.
                (and target (nil? (:method expr)))
                (str (operand target postfix-precedence) (format-args args))
                target (str (operand target postfix-precedence) "." call-part)
                :else call-part))
      :create (str "create " (:class-name expr) (format-generic-args (:generic-args expr))
                   (when (:constructor expr)
                     (str "." (:constructor expr) (format-args (:args expr)))))
      :array-literal (str "[" (str/join ", " (map format-expression (:elements expr))) "]")
      :set-literal (str "#{" (str/join ", " (map format-expression (:elements expr))) "}")
      :map-literal (str "{" (str/join ", " (map (fn [{:keys [key value]}]
                                                  (str (format-expression key) ": "
                                                       (format-expression value)))
                                                (:entries expr))) "}")
      ;; Something this printer does not know: say so, rather than print
      ;; the AST.
      "...")
    :else (str expr)))

(defn- across-loop
  "The parts of an `across` loop, as the parser expands it: a synthetic
   cursor over the collection, an `item` binding first in the body and a
   `next` call last, and for `after seen` a let of SEEN and a statement that
   adds to it (nex.walker/across-seen). Nil when LOOP is not one."
  [{:keys [init body]}]
  (let [[cursor-let start seen-let] init]
    (when (and (or (= 2 (count init))
                   (and (= 3 (count init)) (:after-of seen-let)))
               (:synthetic cursor-let)
               (= "cursor" (get-in cursor-let [:value :method]))
               (= "start" (:method start))
               (:synthetic (first body)))
      {:collection (get-in cursor-let [:value :target])
       :name (:name (first body))
       :seen (:name seen-let)
       :body (vec (remove :contract-only (butlast (rest body))))})))

(defn- repeat-loop
  "The parts of a `repeat n do ... end` loop, as the parser expands it, or nil."
  [{:keys [init body until]}]
  (when (and (= 1 (count init)) (= "__repeat_i__" (:name (first init))))
    {:count (:right until)
     :body (vec (butlast body))}))

(defn- loop-invariant
  "The `invariant` clause of the loop STMT at LEVEL, or nil."
  [stmt level]
  (when (:invariant stmt)
    (str (indent level) "invariant\n"
         (str/join "\n" (map #(str (indent (inc level))
                                   (when (:label %) (str (:label %) ": "))
                                   (format-expression (or (:condition %) (:expr %))))
                             (:invariant stmt))))))

(defn format-statements
  "STMTS, one per line, at indentation LEVEL."
  [stmts level]
  (str/join "\n" (map #(format-statement % level) stmts)))

(defn format-statement
  "Nex source text for a statement, at the given indentation level."
  [stmt level]
  (let [ind (indent level)]
    (cond
      (nil? stmt) ""
      (map? stmt)
      (case (:type stmt)
        :assign (str ind (if (map? (:target stmt)) (format-expression (:target stmt)) (:target stmt))
                     " := " (format-expression (:value stmt)))
        :member-assign (str ind (format-expression (:object stmt)) "." (:field stmt)
                            " := " (format-expression (:value stmt)))
        :let (str ind "let " (when (:ghost? stmt) "ghost ") (:name stmt)
                  (when (:var-type stmt) (str ": " (format-type (:var-type stmt))))
                  " := " (format-expression (:value stmt)))
        :raise (str ind "raise " (format-expression (:value stmt)))
        :retry (str ind "retry")
        :call (str ind (format-expression stmt))
        :if (str/join "\n"
                      (concat
                       [(str ind "if " (format-expression (:condition stmt)) " then")
                        (format-statements (:then stmt) (inc level))]
                       (mapcat (fn [{:keys [condition then]}]
                                 [(str ind "elseif " (format-expression condition) " then")
                                  (format-statements then (inc level))])
                               (:elseif stmt))
                       (when (seq (:else stmt))
                         [(str ind "else") (format-statements (:else stmt) (inc level))])
                       [(str ind "end")]))
        :select (str/join "\n"
                          (concat
                           [(str ind "select")]
                           (mapcat (fn [{:keys [expr alias body]}]
                                     [(str (indent (inc level)) "when " (format-expression expr)
                                           (when alias (str " as " alias))
                                           " then")
                                      (format-statements body (+ level 2))])
                                   (:clauses stmt))
                           (when-let [timeout (:timeout stmt)]
                             [(str (indent (inc level)) "timeout " (format-expression (:duration timeout)) " then")
                              (format-statements (:body timeout) (+ level 2))])
                           (when (seq (:else stmt))
                             [(str ind "else")
                              (format-statements (:else stmt) (inc level))])
                           [(str ind "end")]))
        :loop (if-let [{:keys [collection name seen body]} (across-loop stmt)]
                (str/join "\n" (remove nil?
                                       [(str ind "across " (format-expression collection) " as " name
                                             (when seen (str " after " seen))
                                             (if (:invariant stmt) "" " do"))
                                        (loop-invariant stmt level)
                                        (when (:invariant stmt) (str ind "do"))
                                        (format-statements body (inc level))
                                        (str ind "end")]))
                (if-let [{:keys [count body]} (repeat-loop stmt)]
                  (str/join "\n" (remove nil?
                                         [(str ind "repeat " (format-expression count)
                                               (if (:invariant stmt) "" " do"))
                                          (loop-invariant stmt level)
                                          (when (:invariant stmt) (str ind "do"))
                                          (format-statements body (inc level))
                                          (str ind "end")]))
                  (str/join "\n"
                            (remove nil?
                                    [(str ind "from")
                                     (when (seq (:init stmt)) (format-statements (:init stmt) (inc level)))
                                     (loop-invariant stmt level)
                                     (when (:variant stmt)
                                       (str (indent (inc level)) "variant\n"
                                            (str (indent (+ level 2)) (format-expression (:variant stmt)))))
                                     (str ind "until " (format-expression (or (:until stmt) (:condition stmt))))
                                     (str ind "do")
                                     (format-statements (:body stmt) (inc level))
                                     (str ind "end")]))))
        :with (str/join "\n"
                        [(str ind "with \"" (:target stmt) "\" do")
                         (format-statements (:body stmt) (inc level))
                         (str ind "end")])
        :scoped-block (str/join "\n"
                                (concat
                                 [(str ind "do")
                                  (format-statements (:body stmt) (inc level))]
                                 (when (:rescue stmt)
                                   [(str ind "rescue")
                                    (format-statements (:rescue stmt) (inc level))])
                                 [(str ind "end")]))
        :assert (let [assertions (:assertions stmt)
                      one-line (fn [{:keys [label condition]}]
                                 (str (when label (str label ": "))
                                      (format-expression condition)))]
                  ;; A single assertion stays on the `assert` line; several line
                  ;; up underneath it, the way `require` and `ensure` read.
                  (if (= 1 (count assertions))
                    (str ind "assert " (one-line (first assertions)))
                    (str/join "\n"
                              (cons (str ind "assert")
                                    (map #(str (indent (inc level)) (one-line %))
                                         assertions)))))
        ;; An expression used as a statement, or something this printer
        ;; does not know.
        (if (contains? #{:binary :unary :identifier :create :when} (:type stmt))
          (str ind (format-expression stmt))
          (str ind "...")))
      :else (str ind stmt))))

;; ---------------------------------------------------------------------------
;; Formatting a file
;;
;; `nex format` only changes indentation (and strips trailing spaces). Every
;; token, comment and blank line stays as written, so formatting can never
;; change what a program means; format-code also checks that before it
;; returns.
;;
;; A line's indentation comes from the blocks around it: class sections,
;; routine clauses (require / do / ensure / rescue), loop and if bodies, and
;; the clauses of case, match and select. A line that continues a statement
;; (inside brackets, after a trailing operator, or starting with one) goes one
;; level past the line it continues: see `continuation-indent`. A comment line
;; moves with the next line of code.
;;
;; editor/emacs/nex-mode.el indents with a port of this algorithm; a change
;; here should be made there too.
;; ---------------------------------------------------------------------------

(defn- word-start? [c] (or (Character/isLetter (char c)) (= \_ c)))
(defn- word-char? [c] (or (Character/isLetterOrDigit (char c)) (= \_ c)))

(defn- tokenize
  "The tokens of SRC as {:tokens [{:text :line :kind}] :string-lines #{}},
   :kind being :word, :string, :char, :comment, :punct or :other, and lines
   counted from 0. :string-lines holds the lines that end inside a string."
  [^String src]
  (let [n (count src)
        at (fn [i] (when (< i n) (.charAt src i)))]
    (loop [i 0 line 0 tokens (transient []) string-lines (transient #{})]
      (if (>= i n)
        {:tokens (persistent! tokens) :string-lines (persistent! string-lines)}
        (let [c (.charAt src i)
              tok (fn [kind end] (conj! tokens {:text (subs src i end) :line line :kind kind}))]
          (cond
            (= c \newline) (recur (inc i) (inc line) tokens string-lines)
            (Character/isWhitespace c) (recur (inc i) line tokens string-lines)

            (and (= c \-) (= (at (inc i)) \-))
            (let [end (or (str/index-of src "\n" i) n)]
              (recur end line (tok :comment end) string-lines))

            (or (= c \") (= c \'))
            (let [[end lines] (loop [j (inc i) lines []]
                                (let [d (at j)]
                                  (cond
                                    (nil? d) [n lines]
                                    (= d \\) (recur (+ j 2) (if (= (at (inc j)) \newline)
                                                              (conj lines (+ line (count lines)))
                                                              lines))
                                    (= d c) [(inc j) lines]
                                    (= d \newline) (recur (inc j) (conj lines (+ line (count lines))))
                                    :else (recur (inc j) lines))))]
              (recur end (+ line (count lines)) (tok :string end)
                     (reduce conj! string-lines lines)))

            (= c \#)
            (let [d (at (inc i))
                  end (cond
                        (= d \{) (+ i 2)
                        (and d (word-char? d)) (loop [j (+ i 2)]
                                                 (if (and (at j) (word-char? (at j))) (recur (inc j)) j))
                        (and d (not= d \newline)) (+ i 2)
                        :else (inc i))]
              (recur end line (tok (if (= d \{) :punct :char) end) string-lines))

            (word-start? c)
            (let [end (loop [j (inc i)] (if (and (at j) (word-char? (at j))) (recur (inc j)) j))]
              (recur end line (tok :word end) string-lines))

            (Character/isDigit c)
            (let [end (loop [j (inc i)]
                        (let [d (at j)]
                          (cond
                            (nil? d) j
                            (word-char? d) (recur (inc j))
                            (and (= d \.) (at (inc j)) (Character/isDigit (char (at (inc j))))) (recur (inc j))
                            :else j)))]
              (recur end line (tok :other end) string-lines))

            :else
            (let [two (when (< (inc i) n) (subs src i (+ i 2)))
                  end (if (#{":=" "/=" "<=" ">=" "->" "=>" "?."} two) (+ i 2) (inc i))]
              (recur end line (tok :punct end) string-lines))))))))

(def ^:private continuing-ends
  "A line ending with one of these continues on the next line."
  #{"+" "-" "*" "/" "%" "^" "=" "/=" "<" ">" "<=" ">=" ":=" "," "." "?." "->" "=>"
    ":" "and" "or" "implies" "not"})

(def ^:private continuing-starts
  "A line starting with one of these continues the line before."
  #{"and" "or" "implies" "." "?." "+" "*" "/" "%" "^" "=" "/=" "<" ">" "<=" ">=" ":="})

(def ^:private clause-words
  "For each kind of block, the words that start one of its clauses. A clause
   line sits at the block's clause level, and the lines after it one deeper."
  {:class #{"feature" "private" "create" "invariant"}
   :routine #{"require" "variant" "do" "ensure" "rescue" "deferred"}
   :do #{"ensure" "rescue"}
   :if #{"then" "elseif" "else"}
   :loop #{"invariant" "variant" "until" "do" "rescue"}
   :block-loop #{"invariant" "do" "rescue"}
   :case #{"else"}
   :select #{"when" "timeout" "else"}})

(defn- open-frame
  "A block opened on a line indented AT columns. A block's clauses go at
   column :c, its lines at :body, and its `end` at :end."
  [kind at & {:as more}]
  (merge {:kind kind :c at :body (+ at indent-size) :end at} more))

(defn- indent-width
  [^String line]
  (loop [i 0 w 0]
    (if (< i (count line))
      (case (.charAt line i)
        \space (recur (inc i) (inc w))
        \tab (recur (inc i) (+ w indent-size))
        w)
      w)))

(defn- assertion-line?
  "Whether TOKS start like `label: expression`."
  [toks]
  (and (= :word (:kind (first toks))) (= ":" (:text (second toks)))))

(defn- continuation-indent
  "The indentation of a line that continues a statement. TOP is the
   innermost open block or bracket, T0 the line's first token, PREV the last
   code token of the line above, OP? whether the line continues by an
   operator, HEAD and HEAD-WORD the indentation and first word of the
   statement's first line, PREV-LINE {:new} the line above's indentation."
  [top t0 prev op? head head-word prev-line]
  (case (:kind top)
    ;; Inside brackets: one level past the line that opened them, and a
    ;; closing bracket level with that line. An operator line continuing an
    ;; argument written on a line of its own goes one level past it.
    :bracket (cond
               (#{")" "]" "}"} (:text t0)) (:line top)
               (and op? (:arg top)) (+ (:arg top) indent-size)
               :else (+ (:line top) indent-size))
    ;; A `when ... then ... else ... end` expression reads like an `if`.
    :when-expr (if (#{"then" "else" "elseif" "end"} (:text t0))
                 (:line top)
                 (+ (:line top) indent-size))
    (cond
      ;; the next item of a list, as after `inherit`
      (= "," (:text prev)) (:new prev-line)
      (#{"then" "else" "elseif" "end"} (:text t0)) head
      ;; A condition goes two levels in, apart from the body below it.
      (#{"if" "elseif" "until"} head-word) (+ head (* 2 indent-size))
      :else (+ head indent-size))))

(defn- code-indents
  "For LINES, a map from line number to the line's code tokens:
   {:indent {line new-indentation} :after {line indentation}}, :after being
   where a statement would go on the line after (none inside an
   expression)."
  [lines]
  (let [order (vec (sort (keys lines)))
        first-word (fn [i] (let [t (first (get lines i))] (when (= :word (:kind t)) (:text t))))]
    (loop [k 0
           stack [(open-frame :top 0 :body 0)]
           prev nil          ; last code token of the previous code line
           head 0            ; new indentation of the current statement's first line
           head-word nil     ; and that line's first word
           pending? false    ; whether the previous statement may be a routine header
           prev-line nil     ; {:old :new :continues?} of the previous code line
           out {:indent {} :after {}}]
      (if (= k (count order))
        out
        (let [i (order k)
              toks (get lines i)
              old (:old (meta toks))
              t0 (first toks)
              w0 (when (= :word (:kind t0)) (:text t0))
              ;; Whether the line continues an expression by an operator,
              ;; at its start or at the end of the line above.
              op? (or (contains? continuing-starts (:text t0))
                      (and (contains? continuing-ends (:text prev)) (not= "," (:text prev))))
              continues? (or (#{:bracket :when-expr} (:kind (peek stack)))
                             ;; a routine's `note "..."` and `alias "-"` belong
                             ;; to its header
                             (and pending? (#{"note" "alias"} w0)
                                  (= :string (:kind (second toks))))
                             (contains? continuing-ends (:text prev))
                             (contains? continuing-starts (:text t0)))
              ;; A lone `assert` takes the `label: expression` lines after it.
              stack (if (and (= :assert (:kind (peek stack))) (not continues?)
                             (not (assertion-line? toks)))
                      (pop stack)
                      stack)
              ;; A header followed by `require` or `do` on a line of its own
              ;; is a routine. Its clauses go flush with the header.
              stack (if (and (not continues?) pending?
                             (#{"require" "variant" "do" "deferred"} w0)
                             (not (:await-do (peek stack))))
                      (conj stack (open-frame :routine head :await-do true))
                      stack)
              ;; A class's sections go flush with `class`.
              stack (let [top (peek stack)]
                      (if (and (not continues?) (= :class (:kind top)) (nil? (:c top))
                               (contains? (clause-words :class) w0))
                        (conj (pop stack) (assoc top :c (:end top)))
                        stack))
              top (peek stack)
              ;; `do` in a routine or loop body starts a block, unless the
              ;; routine or loop is still waiting for its own `do`.
              clause? (and (not continues?)
                           (contains? (clause-words (:kind top)) w0)
                           (or (not= "do" w0) (:await-do top)
                               (not (#{:routine :loop :block-loop} (:kind top)))))
              case-level (when (= :case (:kind top))
                           (if (or (:stmt? top) (:else-block? top)) (+ (:c top) indent-size) (:c top)))
              indent (cond
                       continues? (continuation-indent top t0 prev op? head head-word prev-line)
                       (= "end" w0) (:end top)
                       clause? (:c top)
                       (and (= :class (:kind top)) (= "note" w0)) (+ (:end top) indent-size)
                       ;; `inherit` goes flush with `class`.
                       (and (= :class (:kind top)) (= "inherit" w0)) (:end top)
                       case-level case-level
                       :else (:body top))
              clause-line? (and (not continues?) (= :case (:kind top))
                                (= indent (:c top)) (not= "else" w0))
              stack (cond-> stack
                      ;; The parents listed under `inherit` go one level deeper.
                      (and (not continues?) (= :class (:kind top)) (= "inherit" w0))
                      (-> pop (conj (assoc top :body (+ indent indent-size))))
                      ;; A clause sets the level of the lines after it.
                      (and clause? (not= :case (:kind top)))
                      (-> pop (conj (assoc top :body (+ (:c top) indent-size))))
                      ;; A case or match clause's statement ends at the line's end.
                      (= :case (:kind top))
                      (-> pop (conj (dissoc top :stmt?))))
              ;; An argument line inside brackets is what an operator line
              ;; after it continues.
              stack (if (and continues? (not op?) (= :bracket (:kind top)))
                      (conj (pop stack) (assoc top :arg indent))
                      stack)
              head (if continues? head indent)
              head-word (if continues? head-word w0)
              n (count toks)
              ;; Blocks opened on a statement's first line, or outside any
              ;; bracket, line up with that line; one opened inside brackets
              ;; on a later line lines up with its own line.
              anchor (fn [stack] (if (= :bracket (:kind (peek stack))) indent head))
              stack (loop [j 0 stack stack seen-then? false]
                      (if (= j n)
                        stack
                        (let [{:keys [text kind]} (toks j)
                              after-dot? (and (pos? j) (#{"." "?."} (:text (toks (dec j)))))
                              last? (= j (dec n))
                              top (peek stack)
                              at (anchor stack)
                              word (when (and (= :word kind) (not after-dot?)) text)]
                          (recur
                           (inc j)
                           (cond
                             (#{"(" "[" "{" "#{"} text) (conj stack {:kind :bracket :line indent})
                             (#{")" "]" "}"} text)
                             (let [s (loop [s stack]
                                       (if (and (> (count s) 1) (not= :bracket (:kind (peek s))))
                                         (recur (pop s))
                                         s))]
                               (if (> (count s) 1) (pop s) s))
                             (nil? word) stack
                             (= "class" word) (conj stack (open-frame :class at :c nil))
                             ;; `extend Target` (a soft keyword, so only at the
                             ;; top level and followed by a type name) is laid
                             ;; out like a class.
                             (and (= "extend" word) (zero? j) (= :top (:kind top))
                                  (> n 1) (= :word (:kind (toks 1))))
                             (conj stack (open-frame :class at :c nil))
                             (and (= "union" word) (#{"union" "enum"} w0))
                             (conj stack (open-frame :union at :c (+ at indent-size)))
                             (= "if" word) (if (and clause-line? (not seen-then?))
                                             stack ; a match clause's guard
                                             (conj stack (open-frame :if at)))
                             (and (= "from" word) (not= "import" w0))
                             (conj stack (open-frame :loop at :await-do true))
                             (#{"repeat" "across" "with"} word)
                             (conj stack (open-frame :block-loop at :await-do true))
                             (#{"case" "match"} word)
                             (conj stack (open-frame :case at :c (+ at indent-size)))
                             (= "select" word)
                             (conj stack (open-frame :select at :c (+ at indent-size) :body (+ at (* 2 indent-size))))
                             ;; `when` starting a line of a select is a clause;
                             ;; anywhere else it starts a `when ... end` expression
                             (= "when" word) (if (and (= :select (:kind top)) (zero? j))
                                               stack
                                               (conj stack {:kind :when-expr :line indent}))
                             ;; `across xs as x all` (or `some`) is an `across`
                             ;; expression, laid out like a `when ... end` one.
                             (and (#{"all" "some"} word) (= :block-loop (:kind top))
                                  (:await-do top) (>= j 2) (= "as" (:text (toks (- j 2)))))
                             (conj (pop stack) {:kind :when-expr :line indent})
                             (= "do" word) (if (:await-do top)
                                             (-> stack pop (conj (assoc top :await-do false
                                                                        :body (+ (:c top) indent-size))))
                                             (conj stack (open-frame :do at)))
                             (and (= "then" word) (= :case (:kind top)))
                             (if last? (-> stack pop (conj (assoc top :stmt? true))) stack)
                             (and (= "else" word) (= :case (:kind top)) last?)
                             (-> stack pop (conj (assoc top :else-block? true)))
                             (= "end" word) (if (> (count stack) 1) (pop stack) stack)
                             (and (= "deferred" word) (zero? j) (= :routine (:kind top))
                                  (not= "ensure" (some-> (get order (inc k)) first-word)))
                             (pop stack) ; a deferred routine without `ensure` has no `end`
                             ;; `deferred` ending a routine's header line, with
                             ;; `ensure ... end` on the lines after it, opens
                             ;; the routine there: its clauses and `end` go
                             ;; flush with the header.
                             (and (= "deferred" word) (pos? j) last? (not continues?)
                                  (not= :routine (:kind top))
                                  (= "ensure" (some-> (get order (inc k)) first-word)))
                             (conj stack (open-frame :routine at))
                             (and (= "assert" word) (zero? j) (= 1 n))
                             (conj stack {:kind :assert :c indent :body (+ indent indent-size) :end indent})
                             :else stack)
                           (or seen-then? (= "then" word))))))
              words (keep #(when (= :word (:kind %)) (:text %)) toks)
              no-do-after-fn? (when-let [fn-at (first (keep-indexed #(when (= "fn" %2) %1) words))]
                                (not (some #{"do"} (drop fn-at words))))
              pending? (if continues?
                         (and pending? (not (some #{"do"} words)))
                         (boolean
                          (or (and (= "function" w0) (not (some #{"do"} words)))
                              ;; `lemma name(` (a soft keyword) begins a
                              ;; lemma's header, as `function` does
                              (and (= "lemma" w0) (> (count toks) 2)
                                   (= :word (:kind (second toks))) (= "(" (:text (nth toks 2)))
                                   (not (some #{"do"} words)))
                              ;; a member, maybe after its section's word
                              ;; (`create make(x: Integer)`)
                              (and (= :class (:kind (last (remove #(= :bracket (:kind %)) stack))))
                                   (= :word (:kind t0))
                                   (not (some #{"class"} words))
                                   (some #(not (contains? (clause-words :class) %)) words)
                                   (not (#{"note" "inherit"} w0)))
                              no-do-after-fn?)))]
          (recur (inc k) stack (peek toks) head head-word pending?
                 {:old old :new indent :continues? continues?}
                 (let [top (peek stack)
                       after (case (:kind top)
                               (:bracket :when-expr :assert) nil
                               :case (if (or (:stmt? top) (:else-block? top))
                                       (+ (:c top) indent-size)
                                       (:c top))
                               (:body top))]
                   (cond-> (assoc-in out [:indent i] indent)
                     after (assoc-in [:after i] after)))))))))

(defn- reindent
  "SRC with each line indented by the blocks around it."
  [^String src]
  (let [crlf? (str/includes? src "\r\n")
        src (if crlf? (str/replace src "\r\n" "\n") src)
        shebang (p/shebang-line src)
        ;; Blank out the `#!` line so its text isn't read as code.
        {:keys [tokens string-lines]} (tokenize (if shebang
                                                  (str (str/join (repeat (count shebang) " "))
                                                       (subs src (count shebang)))
                                                  src))
        text-lines (str/split src #"\n" -1)
        starts-in-string (set (map inc string-lines))
        ;; A line that starts inside a string belongs to the line where the
        ;; string started.
        logical (fn [i] (loop [i i] (if (starts-in-string i) (recur (dec i)) i)))
        by-line (group-by (comp logical :line) tokens)
        code (into {}
                   (for [[i toks] by-line
                         :let [code-toks (vec (remove #(= :comment (:kind %)) toks))]
                         :when (seq code-toks)]
                     [i (with-meta code-toks {:old (indent-width (text-lines i))})]))
        {indents :indent after :after} (code-indents code)
        code-lines (vec (sort (keys indents)))
        ;; A comment line moves by as much as the next line of code does,
        ;; unless it is deeper than that line: then it ends the block above
        ;; and goes where a statement there would.
        delta-of (fn [j] (- (indents j) (indent-width (text-lines j))))
        comment-indent (fn [i]
                         (let [old (indent-width (text-lines i))
                               next-code (first (filter #(> % i) code-lines))
                               prev-code (last (filter #(< % i) code-lines))
                               next-old (some-> next-code text-lines indent-width)]
                           (cond
                             (and next-code (<= old next-old))
                             (max 0 (+ old (- (indents next-code) next-old)))
                             ;; far to the right: a note lined up with end-of-line
                             ;; comments above, so it moves with the line above
                             (and prev-code (> old (+ (indent-width (text-lines prev-code))
                                                      (* 2 indent-size))))
                             (max 0 (+ old (delta-of prev-code)))
                             (and prev-code (after prev-code)) (after prev-code)
                             next-code (max 0 (+ old (- (indents next-code) next-old)))
                             prev-code (max 0 (+ old (delta-of prev-code)))
                             :else old)))
        lines (map-indexed
               (fn [i ^String line]
                 (let [keep-end? (string-lines i)
                       body (str/triml line)
                       body (if keep-end? body (str/trimr body))]
                   (cond
                     (starts-in-string i) (if keep-end? line (str/trimr line))
                     (and shebang (zero? i)) line
                     (str/blank? body) ""
                     :else (let [width (or (indents i) (comment-indent i))]
                             (str (str/join (repeat width " ")) body)))))
               text-lines)
        out (str/join "\n" lines)]
    (if crlf? (str/replace out "\n" "\r\n") out)))

(defn- without-positions
  "AST without source positions, and with the names the parser makes up
   (`__across_c_1__`, `AnonymousFunction_2`) unnumbered, since each parse
   numbers them anew."
  [ast]
  (walk/postwalk #(cond
                    (map? %) (dissoc % :dbg/line :dbg/col)
                    (string? %) (-> %
                                    (str/replace #"^(__.*_)\d+__$" "$1__")
                                    (str/replace #"^AnonymousFunction_\d+$" "AnonymousFunction_"))
                    :else %)
                 ast))

(defn format-code
  "CODE with its indentation fixed. Throws when CODE does not parse, or (a
   bug in the formatter) when the result would mean something else."
  [code]
  (let [before (try
                 (p/ast code)
                 (catch Exception e
                   (throw (ex-info "Failed to format code" {:error (.getMessage e) :cause e}))))
        formatted (reindent code)]
    (when-not (= (without-positions before)
                 (without-positions (try (p/ast formatted) (catch Exception _ nil))))
      (throw (ex-info "Failed to format code: the result would change the program, so the file was left as it is"
                      {:error "formatting would change the program"})))
    formatted))

(defn format-file
  "The formatted text of the Nex file at FILE-PATH."
  [file-path]
  (format-code (slurp file-path)))

(defn format-file-in-place
  "Format the Nex file at FILE-PATH, writing it back only if it changes."
  [file-path]
  (let [original (slurp file-path)
        formatted (format-code original)]
    (when (not= original formatted)
      (spit file-path formatted))
    (println "Formatted:" file-path)))

(defn -main
  "Main entry point for the formatter CLI"
  [& args]
  (if (empty? args)
    (do
      (println "Nex Code Formatter")
      (println "Usage: clojure -M -m nex.fmt <file.nex> [<file2.nex> ...]")
      (println "       clojure -M -m nex.fmt --check <file.nex>  (check formatting only)")
      (System/exit 1))
    (let [check-only? (= "--check" (first args))
          files (if check-only? (rest args) args)]
      (doseq [file files]
        (try
          (if check-only?
            (let [original (slurp file)
                  formatted (format-file file)]
              (if (= original formatted)
                (println "✓" file "is properly formatted")
                (do
                  (println "✗" file "needs formatting")
                  (System/exit 1))))
            (format-file-in-place file))
          (catch Exception e
            (println "Error formatting" file ":" (.getMessage e))
            (System/exit 1)))))))
