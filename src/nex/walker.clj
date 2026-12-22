(ns nex.walker
  (:require [clojure.string :as str]
            [clojure.walk :as walk]
            [nex.ast-walk :as aw]
            [nex.exact :as exact]
            [nex.field-shadowing :as field-shadowing]
            [nex.refinements :as refs]))

;;
;; Utilities
;;

(def aliasable-operators
  "Operators a class feature may bind itself to with `alias`. Arithmetic only:
   ordering already dispatches through Comparable and `=` through `equals`, and
   the set is closed so that no program can invent a symbol the reader has never
   seen."
  #{"+" "-" "*" "/" "%" "^"})

(defn token-text
  "Extract text from a token node (strings pass through)."
  [node]
  (when (string? node) node))

;; Forward declaration for mutual recursion
(declare transform-node)

(defn qualified-name-text
  "Extract a class-name reference's text, whether it parsed as a plain
   IDENTIFIER token (a leaf string) or as a :qualifiedName node (the `type`,
   `typeName`, and `createExpression` grammar rules all route a class-name
   reference through `qualifiedName`, docs/proposals/namespaces.md Phase 3).
   Either way the result is one flat string: a bare `Account` stays exactly
   `\"Account\"` (unchanged from before qualified names existed), and a
   qualified `finance/Account` becomes `\"finance.Account\"` — the same
   dot-joined form nex.intern/resolve-interned* stamps as a class-def's
   :qualified-name, so a qualified reference and the class-def it targets
   compare equal as plain strings with no further parsing downstream."
  [node]
  (if (sequential? node)
    (transform-node node)
    (token-text node)))

(defn walk-children
  "Walk all children of a node, skipping the node type tag."
  [node]
  (mapv transform-node (rest node)))

(defn- node-pos
  "Extract clj-antlr position metadata from a parse node."
  [node]
  (or (-> node meta :clj-antlr/position)
      (-> node meta :clj-antlr/position)))

(defn- attach-debug-pos
  "Attach 1-based debug line/column metadata to AST maps."
  [ast-node parse-node]
  (if (and (map? ast-node) (contains? ast-node :type))
    (if-let [{:keys [row column]} (node-pos parse-node)]
      (cond-> ast-node
        (integer? row) (assoc :dbg/line (inc row))
        (integer? column) (assoc :dbg/col (inc column)))
      ast-node)
    ast-node))

;;
;; Reusable transformation functions
;;

(defn make-binary-op-handler
  "Creates a handler for binary operators that handles operator precedence.
   For nodes with fixed operators (like 'and', 'or'), pass the operator string.
   For nodes with variable operators, pass nil."
  [fixed-operator]
  (fn [[_ left & rest]]
    (if (empty? rest)
      (transform-node left)
      (if fixed-operator
        ;; Fixed operator: rest is [operand1 operand2 ...], operator is constant
        (reduce
         (fn [acc operand]
           {:type :binary
            :operator fixed-operator
            :left acc
            :right (transform-node operand)})
         (transform-node left)
         (remove string? rest))  ; Filter out operator keywords
        ;; Variable operator: rest is [op1 operand1 op2 operand2 ...]
        (reduce
         (fn [acc [op operand]]
           {:type :binary
            :operator op
            :left acc
            :right (transform-node operand)})
         (transform-node left)
         (partition 2 rest))))))

(def ^:private special-char-codes
  {"nul" "\0"
   "space" " "
   "newline" "\n"
   "return" "\r"
   "tab" "\t"})

(defn- maybe-transform-special-char [v]
  ;; More than one character (code point, so `#😀` is not taken for a name).
  (if (and (string? v) (> (.codePointCount ^String v 0 (count v)) 1))
    (or (get special-char-codes v) 0)
    v))

(defn- parse-integer-literal
  "The value of an integer literal TOKEN, negated when NEGATIVE? (so that the
   minimum Integer, whose magnitude is out of range, can be read)."
  ([token] (parse-integer-literal token false))
  ([token negative?]
   (let [clean (str/replace token "_" "")
         [radix digits] (cond
                          (str/starts-with? clean "0b") [2 (subs clean 2)]
                          (str/starts-with? clean "0o") [8 (subs clean 2)]
                          (str/starts-with? clean "0x") [16 (subs clean 2)]
                          :else [10 clean])]
     (Long/parseLong (str (when negative? "-") digits) radix))))

(defn- codepoint->string [cp]
  (String/valueOf (Character/toChars cp)))

(defn- parse-hex [s]
  (Integer/parseInt s 16))

(defn- interpret-string-escapes
  "Interpret the backslash escapes of a double-quoted string's content. The
   recognised escapes are \\n \\t \\r \\0 \\\\ \\\" and \\u{HHHH} (a Unicode
   code point in hexadecimal); any other backslash sequence is an error, so a
   literal backslash is written either as \\\\ or in a raw single-quoted string."
  [content]
  (let [n (count content)]
    (loop [i 0, out []]
      (if (>= i n)
        (apply str out)
        (let [c (nth content i)]
          (if (not= c \\)
            (recur (inc i) (conj out c))
            (let [e (when (< (inc i) n) (nth content (inc i)))]
              (case e
                \n (recur (+ i 2) (conj out \newline))
                \t (recur (+ i 2) (conj out \tab))
                \r (recur (+ i 2) (conj out \return))
                \0 (recur (+ i 2) (conj out (char 0)))
                \\ (recur (+ i 2) (conj out \\))
                \" (recur (+ i 2) (conj out \"))
                \u (let [open (+ i 2)]
                     (if (and (< open n) (= (nth content open) \{))
                       (if-let [close (str/index-of content "}" (inc open))]
                         (recur (inc close)
                                (conj out (codepoint->string
                                           (parse-hex (subs content (inc open) close)))))
                         (throw (ex-info "Unterminated \\u{...} escape in string literal"
                                         {:string content})))
                       (throw (ex-info "Invalid \\u escape; expected \\u{HHHH} in string literal"
                                       {:string content}))))
                (throw (ex-info (str "Invalid escape sequence \\" e " in string literal; "
                                     "write \\\\ for a literal backslash, or use a single-quoted raw string")
                                {:string content :escape e}))))))))))

(defn- string-literal-token?
  "True for a STRING token's text: it begins with a double or single quote."
  [s]
  (and (string? s) (pos? (count s))
       (let [q (nth s 0)] (or (= q \") (= q \')))))

(defn- string-literal-value
  "The value denoted by a STRING literal token. A double-quoted literal
   interprets the standard escapes; a single-quoted literal is raw."
  [token]
  (let [content (subs token 1 (dec (count token)))]
    (if (= (nth token 0) \")
      (interpret-string-escapes content)
      content)))

;;
;; Node handlers map (data-driven transformations)
;;

(def ^:private next-fn-id (atom 0))

(defn- generate-unique-fn-name []
  (str "AnonymousFunction_" (swap! next-fn-id inc)))

(defn- identifier-target-expr [target]
  (if (string? target)
    {:type :identifier :name target}
    target))

(defn- call-target [acc]
  (if (and (map? acc) (= :identifier (:type acc)))
    (:name acc)
    acc))

(defn- node-start [n]
  (when (and (map? n) (:dbg/line n)) [(:dbg/line n) (:dbg/col n)]))

(defn- with-name-positions
  "CALL with where its name and its identifier target sit in the source, for
   editor tooling (nex.lsp): :nex/name-pos is NAME-NODE's start (a member
   access's `.`/`?.`, or the called identifier), :nex/target-pos the start of
   TARGET-NODE when that is a bare identifier. [line col], 1-based. Kept as
   metadata, so ASTs compare equal with or without it."
  [call name-node target-node]
  (let [name-pos (node-start name-node)
        target-pos (when (and (map? target-node) (= :identifier (:type target-node)))
                     (node-start target-node))]
    (if (or name-pos target-pos)
      (vary-meta call merge
                 (cond-> {}
                   name-pos (assoc :nex/name-pos name-pos)
                   target-pos (assoc :nex/target-pos target-pos)))
      call)))

(defn- raw-tag [node]
  (when (sequential? node) (first node)))

(defn- bare-integer-constant
  "The raw integer, i16 or i32 literal when the raw operand of a unary minus is
   just that constant, written right after the minus with no parentheses and
   no call after it: the 5i16 of `-5i16`. nil otherwise."
  [operand]
  (let [postfix (if (= :postfix (raw-tag operand))
                  operand
                  (when (and (#{:unary :postfixExpr} (raw-tag operand))
                             (= :postfix (raw-tag (second operand))))
                    (second operand)))
        primary (when (= 2 (count postfix)) (second postfix))
        literal (when (= :primary (raw-tag primary)) (second primary))
        constant (when (= :literal (raw-tag literal)) (second literal))]
    (when (#{:integerLiteral :int16Literal :int32Literal} (raw-tag constant))
      constant)))

(defn- negative-constant
  "The negated constant for `-` written right before the raw integer, i16 or
   i32 literal CONSTANT. Unary minus keeps the type of these operands, so this
   is the value `-` would give; folding it lets the minimum of each type be
   written, though its magnitude is one past the maximum (Definition 2.2)."
  [[tag text :as constant]]
  (if (= :integerLiteral tag)
    (let [v (try (parse-integer-literal text true)
                 (catch NumberFormatException _
                   (throw (ex-info (str "Integer literal out of range "
                                        Long/MIN_VALUE ".." Long/MAX_VALUE ": -" text)
                                   {:literal (str "-" text)}))))]
      {:type :integer :value v :value-str (str v)})
    (update (transform-node constant) :value -)))

(defn- unary-minus-node
  "The AST for `-` applied to the raw OPERAND."
  [operand]
  (if-let [constant (bare-integer-constant operand)]
    (negative-constant constant)
    {:type :unary
     :operator "-"
     :expr (transform-node operand)}))

(defn- desugar-safe-call [call-node]
  (if (and (:safe? call-node)
           (:target call-node)
           (:method call-node))
    (let [temp-name (str "__safe_receiver_" (swap! next-fn-id inc) "__")
          target-expr (identifier-target-expr (:target call-node))]
      {:type :scoped-block
       :body [{:type :let
               :name temp-name
               :synthetic true
               :value target-expr}
              {:type :if
               :condition {:type :binary
                           :operator "/="
                           :left {:type :identifier :name temp-name}
                           :right {:type :nil}}
               :then [(-> call-node
                          (dissoc :safe?)
                          (assoc :target temp-name))]
               :elseif []
               :else nil}]
       :rescue nil})
    call-node))

(defn- desugar-safe-expression-call [call-node]
  (if (and (:safe? call-node)
           (:target call-node)
           (:method call-node))
    (let [target (:target call-node)
          ;; TARGET is a *prior* `?.` in the very same postfix chain
          ;; (`a?.b?.c`: by the time `?.c` is folded in, TARGET is already
          ;; `a?.b`'s own desugared :when node, with :condition/:consequent
          ;; of its own) exactly when it carries this function's own
          ;; metadata -- call-target passes such a node through unchanged
          ;; (see handle-postfix), so the with-meta below survives on it
          ;; untouched. The metadata itself only marks that TARGET is one of
          ;; these nodes; the data folded into the new condition below comes
          ;; from TARGET directly, not from the metadata (which holds the
          ;; *pre*-desugar call-node, for a different consumer -- see
          ;; statement-position-node).
          chained? (and (map? target) (some? (::safe-call (meta target))))]
      ;; The origin travels as metadata, so the node itself is unchanged for
      ;; every consumer, but a safe call that turns out to be a whole statement
      ;; can still be re-desugared to the guarded-block form; see the :statement
      ;; handler.
      (with-meta
        (cond
          ;; Fold this guard into the prior `?.`'s `and`-chain instead of
          ;; nesting a `:when` inside an attached-test's `:value` (the
          ;; `:else` case just below, applied to TARGET itself, would do
          ;; exactly that): lower.clj's lower-attached-test-expression
          ;; allocates its scratch JVM local *after* choosing VALUE's
          ;; lowering env, so a VALUE that itself needs fresh locals (any
          ;; nested :when does, once it has to bind its own temp) collides
          ;; with that scratch slot instead of getting one of its own — a
          ;; real bug, previously unreachable because no VALUE expression
          ;; here ever needed a fresh local before. `?p.age as a and
          ;; ?q.age as b` never has this problem (each attached-test's own
          ;; VALUE is a plain expression), so chaining into the same
          ;; `and`-of-attached-tests shape this walker already produces
          ;; for that reuses its already-correct, already-tested slot
          ;; threading (lower-boolean-condition's "and" case) instead of
          ;; adding a second, parallel mechanism.
          chained?
          (let [temp-name (str "__safe_receiver_" (swap! next-fn-id inc) "__")]
            {:type :when
             :condition {:type :binary
                         :operator "and"
                         :left (:condition target)
                         :right {:type :attached-test
                                 :value (:consequent target)
                                 :var-name temp-name}}
             :consequent (-> call-node (dissoc :safe?) (assoc :target temp-name))
             :alternative {:type :nil}})

          ;; Any other receiver -- a bare name (`tail?.to_string`) or a
          ;; compound one (`x.y?.z`): reuse the `?<expr> as <name>` object-test
          ;; machinery to evaluate TARGET exactly once into a synthetic
          ;; binding. A `/= nil` test on the name itself would not do even for
          ;; a bare name: it narrows a local but not a field (any call may reset
          ;; a field), so `field?.m` was rejected as a call on a detachable
          ;; field, and it read the receiver twice. Every backend
          ;; (typechecker's apply-condition-branch-refinement!, lower's
          ;; ensure-attached-test-bindings/refine-condition-branch-env, the
          ;; interpreter's :attached-test eval) already narrows a `:when`
          ;; condition shaped this way, since it's the same node `if ?p.age
          ;; as a then ... end` produces.
          :else
          (let [temp-name (str "__safe_receiver_" (swap! next-fn-id inc) "__")]
            {:type :when
             :condition {:type :attached-test
                         :value (identifier-target-expr target)
                         :var-name temp-name}
             :consequent (-> call-node (dissoc :safe?) (assoc :target temp-name))
             :alternative {:type :nil}}))
        {::safe-call call-node}))
    call-node))

(defn- statement-position-node
  "Adjust an expression that is standing alone as a statement.

   Two forms reach statement position through `expression` rather than through a
   rule of their own, and each has a statement shape to restore: a bare
   identifier is a parameterless call, and a safe call is the guarded block
   rather than the nil-yielding `when` (only the block narrows the receiver for
   void safety)."
  [node]
  (cond
    (not (map? node))
    node

    (= :identifier (:type node))
    (merge (select-keys node [:dbg/line :dbg/col])
           {:type :call :target nil :method (:name node)
            :args [] :has-parens false})

    (::safe-call (meta node))
    (merge (select-keys node [:dbg/line :dbg/col])
           (desugar-safe-call (::safe-call (meta node))))

    (and (= :call (:type node)) (:safe? node))
    (merge (select-keys node [:dbg/line :dbg/col])
           (desugar-safe-call node))

    :else
    node))

(defn- phantom-call-glue-point?
  "A `:call` node is a *phantom application* (`handle-postfix`'s `Call on
   expression result: (expr)(...)` branch) when its own opening paren
   followed something that was already a complete expression, rather than
   a bare identifier or an existing `.method` reference -- `:method` is
   left `nil` and `:target` holds that whole preceding expression. The one
   argument list nex actually writes this way on purpose is a genuine
   curried call, `(fn(...) ...)(x)`, whose own `(` sits right after its
   target -- on one line, or immediately after it even split across lines
   itself (`f(a,\\n b)(c)`).

   The far more common way to reach this shape is two entirely unrelated
   statements the grammar glued into one: `stmt1` on its own line
   immediately followed by `(stmt2)...` on the next, with no operator
   between them. `postfixPart*` is greedy and a bare `(` is valid
   `callSuffix` syntax, so `print(a)` then `(create Foo).bar(a)` parses as
   \"call print(a)'s (Void) result with argument (create Foo), then call
   .bar on that\" -- see nex-paren-continuation-parse-gotcha in dev notes.
   clj-antlr's interpreted parser mode never evaluates semantic predicates
   (confirmed: `sempred` on ParserInterpreter is Recognizer's default,
   which always returns true), so this can't be rejected in the grammar
   itself; it has to be undone here, after the fact, from source position.

   handle-postfix stamps exactly the two lines needed to tell the two apart
   precisely: `:glue-paren-line`, this call-suffix's own line (i.e. its `('s
   true position -- NOT the argument's, which can differ from it, e.g.
   `print(a)(\\n  create Foo).bar(a)` keeps its `(` on print(a)'s own line
   even though the argument wraps), and `:glue-target-line`, :target's own
   most recently known line as of just before this call-suffix. A glue
   point is exactly when the former is strictly later than the latter."
  [node]
  (and (map? node)
       (= :call (:type node))
       (nil? (:method node))
       (map? (:target node))
       (= 1 (count (:args node)))
       (:glue-target-line node)
       (:glue-paren-line node)
       (> (:glue-paren-line node) (:glue-target-line node))))

(declare split-glued-value with-arrow-expression)

(defn- split-glued-statement
  "Undo a false merge detected by phantom-call-glue-point?, splitting NODE
   back into the two (or more, for a run of 3+ glued lines) statements the
   source actually wrote. Recurses down :target so a glue point buried
   under further chaining (`(create Foo).bar(a)`, where the glue point is
   beneath the `.bar` call) is still found and the `.bar` call re-attached
   to the right-hand half. Always returns a vector, even a single-element
   one for an ordinary statement with nothing to split -- but every :call
   node passed through here, split or not, comes out with handle-postfix's
   :glue-target-line/:glue-paren-line bookkeeping stripped; nothing past
   the walker should see them.

   A split-off fragment does NOT get statement-position-node applied here,
   even though it may turn out to need the paren-less-call/guarded-block
   restoration an ordinary bare-identifier/safe-call statement gets from
   handle-statement (`print(a)\n(b)` needs it; `print(a)\n(b).c(d)` must
   NOT get it, since there `b` stays a plain receiver for `.c` -- and
   whether a given split-off fragment is this call's own final element or
   goes on to be re-wrapped as an ancestor's :target, per the branch
   below, isn't knowable until splitting is completely done). The caller
   that starts a split (handle-block/handle-program) is the one place
   that both applies once and applies correctly, since every element in
   its final result is genuinely terminal by construction."
  [node]
  (cond
    (phantom-call-glue-point? node)
    (into (split-glued-statement (:target node))
          (split-glued-statement (first (:args node))))

    (and (map? node) (= :call (:type node)) (map? (:target node)))
    (let [split-target (split-glued-statement (:target node))
          clean (dissoc node :glue-target-line :glue-paren-line)]
      (if (> (count split-target) 1)
        ;; call-target here mirrors what handle-postfix's member-access
        ;; branch does when it first builds :target from acc -- a plain
        ;; identifier receiver is stored as its bare name string, never as
        ;; an :identifier node. Splitting bypasses that original call
        ;; (this fragment wasn't :acc yet when NODE was first built), so a
        ;; freshly split-off identifier (`(b).c(d)`'s `b`) needs it done
        ;; here instead; a no-op for every other node shape.
        (conj (vec (butlast split-target))
              (assoc clean :target (call-target (last split-target))))
        [clean]))

    ;; `let y := x + 1` then `(x + y).to_string` on the next line glues
    ;; the second line onto the end of the first's value, not onto a
    ;; statement of its own, so it is undone there.
    (and (map? node) (#{:let :assign} (:type node)))
    (let [[value split-off] (split-glued-value (:value node))]
      (into [(assoc node :value value)] split-off))

    (map? node)
    [(dissoc node :glue-target-line :glue-paren-line)]

    :else
    [node]))

(defn- split-glued-value
  "Split a glue point off the right-hand end of a `let` or assignment's
   VALUE, the only place the next line can have been glued onto it: [the
   value as written on its own line, the statements split off after it]."
  [value]
  (cond
    (and (map? value) (= :binary (:type value)))
    (let [[right split-off] (split-glued-value (:right value))]
      [(assoc value :right right) split-off])

    (and (map? value) (= :call (:type value)))
    (let [[own & split-off] (split-glued-statement value)]
      [own (vec split-off)])

    ;; `let sq := fn (n: Integer) => n * n` then `(sq)...` on the next line:
    ;; the glue is at the end of the lambda's expression.
    (and (map? value) (= :anonymous-function (:type value)) (:expression-body value))
    (let [[e split-off] (split-glued-value (:expression-body value))]
      (if (seq split-off)
        [(with-arrow-expression value e) split-off]
        [value []]))

    :else
    [value []]))

(defn- with-arrow-expression
  "LAMBDA, a `fn (x) => e`, with E as its expression: in :expression-body and
   in the `result := e` that is its body, on the node and on its class-def."
  [lambda e]
  (let [body (mapv #(assoc % :value e) (:body lambda))]
    (-> lambda
        (assoc :expression-body e :body body)
        (update-in [:class-def :body]
                   (fn [sections]
                     (mapv (fn [section]
                             (if (= :feature-section (:type section))
                               (update section :members
                                       #(mapv (fn [m] (cond-> m (= :method (:type m)) (assoc :body body))) %))
                               section))
                           sections))))))

(defn- build-function-node
  "POS ({:row :column}, 0-based, from node-pos on the raw parse node -- a bare
   token has no metadata of its own to carry it) is stamped onto the
   synthesized method-def as :dbg/line/:dbg/col: this map is built by hand
   rather than through transform-node, so it never gets attach-debug-pos's
   usual treatment, and a type error on one of its params/return-type (a
   generic-arity mismatch, say) would otherwise report no location at all --
   see with-type-error-location in nex.typechecker, which relies on exactly
   this key to backfill one."
  [name rest declaration-only? pos]
  (let [cleaned (remove #(#{"(" ")" "do" "end" ":"} %) rest)
        generic-params (first (filter #(and (sequential? %)
                                            (= :genericParams (first %)))
                                      cleaned))
        params (first (filter #(and (sequential? %)
                                    (= :paramList (first %)))
                              cleaned))
        return-type (first (filter #(and (sequential? %)
                                         (= :type (first %)))
                                   cleaned))
        note-clause (first (filter #(and (sequential? %)
                                         (= :noteClause (first %)))
                                   cleaned))
        require-clause (first (filter #(and (sequential? %)
                                            (= :requireClause (first %)))
                                      cleaned))
        variant-clause (first (filter #(and (sequential? %)
                                            (= :variantClause (first %)))
                                      cleaned))
        ensure-clause (first (filter #(and (sequential? %)
                                           (= :ensureClause (first %)))
                                     cleaned))
        rescue-clause (first (filter #(and (sequential? %)
                                           (= :rescueClause (first %)))
                                     cleaned))
        block (first (filter #(and (sequential? %)
                                   (= :block (first %)))
                             cleaned))
        declaration-only? (or declaration-only? (nil? block))
        variant (when variant-clause (transform-node variant-clause))
        params-v (when params (transform-node params))
        return-type-v (when return-type (transform-node return-type))
        body (when block (transform-node block))
        fn-name (token-text name)
        class-name (str fn-name "_Function")
        method-name (str "call" (count params-v))
        generic-params-v (when generic-params (transform-node generic-params))
        method-def (cond-> {:type :method
                            :name method-name
                            ;; The function this wrapper method is, for
                            ;; messages that would otherwise name `callN`.
                            :function-name fn-name
                            :params params-v
                            :return-type return-type-v
                            :declaration-only? declaration-only?
                            :note (when note-clause (transform-node note-clause))
                            :require (when require-clause (transform-node require-clause))
                            :body body
                            :ensure (when ensure-clause (transform-node ensure-clause))
                            :rescue (when rescue-clause (transform-node rescue-clause))}
                     variant (assoc :variant variant)
                     (:row pos) (assoc :dbg/line (inc (:row pos)))
                     (:column pos) (assoc :dbg/col (inc (:column pos))))
        class-def {:type :class
                   :name class-name
                   :generic-params generic-params-v
                   :note nil
                   :parents [{:parent "Function"}]
                   :body [{:type :feature-section
                           :visibility {:type :public}
                           :members [method-def]}]
                   :invariant nil}]
    (cond-> {:type :function
             :name fn-name
             :class-name class-name
             :generic-params generic-params-v
             :declaration-only? declaration-only?
             :params params-v
             :return-type return-type-v
             :body body
             :class-def class-def}
      variant (assoc :variant variant))))

(defn- function-signature
  "The type-relevant signature of a function node: ordered parameter types, the
   return type, and any generic parameters. Parameter names are excluded — calls
   are positional, so names do not participate in conformance."
  [f]
  {:params (mapv :type (or (:params f) []))
   :return-type (:return-type f)
   :generic-params (vec (or (:generic-params f) []))})

(defn- render-signature
  "Render a function signature for diagnostics, e.g. `f[T](Integer, String): Real`."
  [name {:keys [params return-type generic-params]}]
  (str name
       (when (seq generic-params) (str "[" (str/join ", " generic-params) "]"))
       "(" (str/join ", " params) ")"
       (when return-type (str ": " return-type))))

(defn- function-signature-conflicts
  "Each `declare function` announces a signature that the later definition must
   match exactly. The definitions collapse last-wins below, discarding the
   declarations, so detect any disagreement here and report it with a message
   the front-ends can surface verbatim."
  [fn-nodes]
  (let [decls (->> fn-nodes
                   (filter :declaration-only?)
                   (reduce (fn [m f] (if (contains? m (:name f)) m (assoc m (:name f) f))) {}))
        defs  (->> fn-nodes
                   (remove :declaration-only?)
                   (reduce (fn [m f] (assoc m (:name f) f)) {}))]
    (->> decls
         (keep (fn [[nm decl]]
                 (when-let [defn (get defs nm)]
                   (let [d-sig (function-signature decl)
                         f-sig (function-signature defn)]
                     (when (not= d-sig f-sig)
                       {:name nm
                        :declared d-sig
                        :defined f-sig
                        :message (str "Function '" nm "' is declared as "
                                      (render-signature nm d-sig)
                                      " but defined as " (render-signature nm f-sig)
                                      ". The later definition must match the earlier "
                                      "declaration exactly.")})))))
         vec)))

;;
;; union (concise sum type) desugaring
;;
;; A `union P[G…]` declaration is rewritten into the exact sealed-class AST Nex
;; already produces: a `sealed deferred class P[G…]` parent plus one ordinary
;; `class Vi[G…] inherit P[G…]` per variant, each with its payload fields and an
;; auto-generated `make` constructor that takes them. A variant with no payload
;; gets no constructor, as a hand-written class with no fields would have none,
;; and is created with a bare `create Vi`. Everything downstream (type checker,
;; interpreter, JVM/JS backends) only ever sees `:class` nodes.

(defn- union-variant->class
  "Build the ordinary :class AST node for one union variant.

  variant-node is a parsed (:unionVariant IDENTIFIER '(' paramList? ')') tree.
  generic-params is the parent's already-transformed generic-param vector, shared
  verbatim by every variant so payload types can reference them (e.g. Ok[T]).

  When `enum-ordinal` is supplied (an all-payload-free / enum union), the variant
  carries no payload; its nullary `make` sets the inherited `ordinal` field to the
  variant's declaration index, which backs Comparable ordering on the parent."
  ([variant-node parent-name generic-params]
   (union-variant->class variant-node parent-name generic-params nil))
  ([variant-node parent-name generic-params enum-ordinal]
   (let [var-name (token-text (second variant-node))
         param-list-node (first (filter #(and (sequential? %)
                                              (= :paramList (first %)))
                                        (drop 2 variant-node)))
         payload (if param-list-node (transform-node param-list-node) [])
        ;; inherit P[G…] — parent generic args are the bare param names.
         gargs (mapv :name generic-params)
         parent-entry (cond-> {:parent parent-name}
                        (seq gargs) (assoc :generic-args gargs))
         fields (mapv (fn [{:keys [name type]}]
                        {:type :field
                         :name name
                         :field-type type
                         :once? false
                         :constant? false
                         :value nil
                         :note nil})
                      payload)
        ;; Constructor params are given internal names distinct from the field
        ;; names (payload construction is positional), so the field-init
        ;; `field := arg__i` is never ambiguous with the param in scope.
         ctor-params (vec (map-indexed
                           (fn [i {:keys [type]}]
                             {:name (str "arg__" (inc i))
                              :type type})
                           payload))
         ctor-body (if enum-ordinal
                     ;; `ordinal` is the parent's own field, not this variant's —
                     ;; a bare `ordinal := ...` here would be a subclass writing
                     ;; a field it does not declare, which field assignment
                     ;; forbids regardless of spelling (only the declaring class
                     ;; may assign its own field, so the parent's invariants and
                     ;; contracts can never be bypassed from outside it). Routed
                     ;; instead through the parent's own `set_ordinal` method
                     ;; (enum-parent-class), which does the actual assignment on
                     ;; the parent's own behalf — an ordinary method call, not a
                     ;; constructor-delegation one, since `set_ordinal` is a
                     ;; regular routine the parent declares.
                     [{:type :call
                       :target {:type :this}
                       :method "set_ordinal"
                       :args [{:type :integer :value enum-ordinal}]
                       :has-parens true}]
                     (vec (map-indexed
                           (fn [i {:keys [name]}]
                             {:type :assign
                              :target name
                              :value {:type :identifier :name (str "arg__" (inc i))}})
                           payload)))
        ;; Enum members are canonical named constants (per the enum-union
        ;; doc), so each gets a `to_string` returning its own declared name —
        ;; otherwise `print(Color.Red)` falls through to the default
        ;; `#<Red object>` object rendering, which defeats the point of a
        ;; named enumeration. Plain (non-enum) union variants are untouched:
        ;; enrichment stays opt-in, so they keep the default rendering.
         to-string-method (when enum-ordinal
                            {:type :method :name "to_string"
                             :params nil :return-type "String" :alias nil
                             :note nil :require nil
                             :body [{:type :assign :target "result"
                                     :value {:type :string :value var-name}}]
                             :declaration-only? false :ensure nil :rescue nil})
         feature-section (when (or (seq fields) to-string-method)
                           {:type :feature-section
                            :visibility {:type :public}
                            :members (vec (concat fields
                                                  (when to-string-method [to-string-method])))})
         ;; A variant with no data has nothing to initialise, so, like a
         ;; hand-written class with no fields, it gets no constructor and is
         ;; created with a bare `create Resign`. An enum member keeps its
         ;; `make`, which records its ordinal.
         constructors (when (or (seq payload) enum-ordinal)
                        {:type :constructors
                         :constructors [{:type :constructor
                                         :name "make"
                                         :params (when (seq ctor-params) ctor-params)
                                         :require nil
                                         :body ctor-body
                                         :ensure nil
                                         :rescue nil}]})]
     {:type :class
      :name var-name
      :deferred? false
      :sealed? false
      :generic-params (when (seq generic-params) generic-params)
      :note nil
      :parents [parent-entry]
      :body (vec (remove nil? [feature-section constructors]))
      :invariant nil})))

(defn- payload-free-variant?
  "A variant with no `(payload)` — an enum-style tag."
  [variant-node]
  (not (some #(and (sequential? %) (= :paramList (first %)))
             (drop 2 variant-node))))

(def ^:private enum-reserved-member-names
  "Names the enum enrichment generates on the parent, so a variant cannot claim
   them (it would collide with the ordinal field, the compare routine, the
   set_ordinal method, or the values array)."
  #{"ordinal" "compare" "set_ordinal" "values"})

(defn- enum-parent-class
  "Parent class for an all-payload-free union — the enum enrichment. It is the
  same `sealed deferred` closed type the plain desugaring builds, plus: it is
  `Comparable` by declaration order (an `ordinal` field the variants set, and a
  `compare` over it), one interned constant per member (`P.Red` is the one
  canonical Red — a write-once class constant, not a fresh allocation), and a
  `values` array of all members. `values` references the member *constants*, so
  its elements are all typed `P` — a homogeneous `Array[P]`, sidestepping the
  heterogeneous-literal check that a list of `create Red.make()` calls would hit."
  [parent-name variant-names note]
  (let [ordinal-field {:type :field :name "ordinal" :field-type "Integer"
                       :once? false :constant? false :value nil :note nil}
        ;; Each variant's own constructor calls this (`this.set_ordinal(i)`) to
        ;; set `ordinal` — field assignment is restricted to the declaring
        ;; class regardless of spelling, so a variant may not assign the
        ;; parent's own field directly. An ordinary method, dispatched like
        ;; any other — no constructor-delegation machinery needed, since a
        ;; variant never overrides it.
        set-ordinal-method {:type :method :name "set_ordinal"
                            :params [{:name "o" :type "Integer"}]
                            :return-type nil :alias nil :note nil :require nil
                            :body [{:type :assign :target "ordinal"
                                    :value {:type :identifier :name "o"}}]
                            :declaration-only? false :ensure nil :rescue nil}
        ;; Comparable's `compare(a: Any)` cannot be narrowed by an override
        ;; (parameters are contravariant), so this takes Any and narrows to
        ;; the enum inside, raising for anything else as Byte_Array does.
        compare-method {:type :method :name "compare"
                        :params [{:name "other__" :type "Any"}]
                        :return-type "Integer" :alias nil :note nil :require nil
                        :body [{:type :if
                                :condition {:type :convert
                                            :value {:type :identifier :name "other__"}
                                            :var-name "o__"
                                            :target-type parent-name}
                                :then [{:type :assign :target "result"
                                        :value {:type :binary :operator "-"
                                                :left {:type :identifier :name "ordinal"}
                                                :right {:type :call :target "o__"
                                                        :method "ordinal" :args []
                                                        :has-parens false}}}]
                                :elseif []
                                :else [{:type :raise
                                        :value {:type :string
                                                :value (str parent-name ".compare requires a "
                                                            parent-name)}}]}]
                        :declaration-only? false :ensure nil :rescue nil}
        member-constants (mapv (fn [vname]
                                 {:type :field :name vname :field-type parent-name
                                  :once? false :constant? true
                                  :value {:type :create :class-name vname
                                          :generic-args nil :constructor "make"
                                          :args []}
                                  :note nil})
                               variant-names)
        values-constant {:type :field :name "values"
                         :field-type {:base-type "Array" :type-args [parent-name]}
                         :once? false :constant? true
                         :value {:type :array-literal
                                 :elements (mapv (fn [vname]
                                                   {:type :identifier :name vname})
                                                 variant-names)}
                         :note nil}]
    {:type :class
     :name parent-name
     :deferred? true
     :sealed? true
     :generic-params nil
     :note note
     :parents [{:parent "Comparable"}]
     :body [{:type :feature-section :visibility {:type :public}
             :members [ordinal-field compare-method set-ordinal-method]}
            {:type :feature-section :visibility {:type :public}
             :members (conj member-constants values-constant)}]
     :invariant nil}))

;;
;; refinement types (lightweight predicate-narrowed subtypes)
;;
;; `declare type Quantity = Integer where n: n > 0` is an alias to Integer for
;; type checking, plus a predicate checked wherever a value is *narrowed* into
;; the refinement. Narrowing sites reachable from the syntax alone are: a `let`
;; whose declared type is the refinement, a parameter of that type (checked at
;; entry), a return of that type (checked on `result`), and an assignment to a
;; field of that type (`this.field := v` or bare `field := v`). The check is
;; emitted as ordinary AST — a scoped block that binds the predicate's binder to
;; the value and raises when the predicate is false — so every backend runs it
;; and `skip-contracts` is out of scope here (a follow-up can gate it like
;; `require`).

(defn- collect-refinements
  "Map of refinement name -> {:base :binder :predicate :generic-params} from a
  program's aliases. :generic-params is the alias's own `[T, ...]` list (empty
  for a plain refinement), which refinement-for needs to specialize :base."
  [program]
  (reduce (fn [m {:keys [name type-expr refinement generic-params]}]
            (if refinement
              (assoc m name (assoc refinement
                                   :base type-expr
                                   :generic-params (vec generic-params)))
              m))
          {}
          (:type-aliases program)))

(defn- substitute-type-params
  "TYPE-EXPR with each generic-param name in TYPE-MAP replaced by its type
  argument, wherever it appears: a bare name, a :base-type, the args of an
  `Array[T]`-shaped type, or the parameters/return of a Function type."
  [type-expr type-map]
  (cond
    (string? type-expr) (get type-map type-expr type-expr)
    (map? type-expr)
    (cond-> type-expr
      (string? (:base-type type-expr)) (update :base-type #(get type-map % %))
      (:type-args type-expr) (update :type-args #(mapv (fn [t] (substitute-type-params t type-map)) %))
      (:type-params type-expr) (update :type-params #(mapv (fn [t] (substitute-type-params t type-map)) %))
      (:param-types type-expr) (update :param-types #(mapv (fn [p] (update p :type substitute-type-params type-map)) %))
      (:return-type type-expr) (update :return-type substitute-type-params type-map))
    :else type-expr))

(defn- refinement-for
  "[refinement-name info] for the refinement a type annotation names, or nil.
  A plain name (`Quantity`) looks the refinement up as is. A generic one applied
  to type arguments (`Pair[String]`, for `declare type Pair[T] = Array[T]
  where ...`) gets its :base specialized to them (`Array[String]`), since the
  check binds the predicate's binder at that type. A detachable annotation
  (`?Quantity`) gets an info marked :detachable: nil passes there, so
  make-refinement-check tests the predicate only on a value that isn't nil.

   A refinement of a refinement (`declare type Small = Quantity where n: n <
   10`) gets its base's [name info] as :parent, and its :binder-type is the
   base all the way down (Integer): its check runs the parent's predicate
   first, then its own, binding the value at that type. Binding it at
   `Quantity` instead left the parent's predicate to a later walker pass
   over the check itself, which only the compiled backend's intern merge
   made (nex.compiler.jvm.file/augment-ast-with-interns); the interpreter
   accepted `let s: Small := -1`. SEEN guards a cycle of declarations, which
   the type checker reports."
  ([refinements type-expr] (refinement-for refinements type-expr #{}))
  ([refinements type-expr seen]
   (let [found (cond
                 (string? type-expr)
                 (when-let [r (get refinements type-expr)]
                   [type-expr r])

                 (and (map? type-expr)
                      (string? (:base-type type-expr))
                      (not (:param-types type-expr)))
                 (let [rname (:base-type type-expr)
                       args (or (:type-args type-expr) (:type-params type-expr))]
                   (when-let [{:keys [generic-params] :as r} (get refinements rname)]
                     [rname (cond-> r
                              (and (seq generic-params) (= (count generic-params) (count args)))
                              (update :base substitute-type-params
                                      (zipmap (map :name generic-params) args))
                              (:detachable type-expr)
                              (assoc :detachable true))]))

                 :else nil)]
     (when-let [[rname r] found]
       (if (contains? seen rname)
         [rname r]
         (let [parent (refinement-for refinements (:base r) (conj seen rname))]
           [rname (assoc r
                         :parent parent
                         :binder-type (if-let [[_ pr] parent]
                                        (:binder-type pr)
                                        (:base r)))]))))))

(defn- private-binder
  "REFINEMENT ({:binder :predicate ...}) with its binder renamed, `n` to
  `n$where`, for a check generated into someone else's routine. No program can
  write that name, so the check can't hide a field, a routine or a global called
  `n` there. When it did, `declare type Quantity = Integer where n: n > 0`
  made a class with a field `n: Quantity` a compile error, and the passes that
  go by the names a routine's body binds took its `n` for the local: `n := -4`
  went unchecked in a method with a Quantity parameter, and a constructor
  with one could read a void field `n`.

   The name keeps the one written in it so that a message can give that back
   (nex.refinements/written-names). A name bound again inside the predicate
   (`a.all(fn (a: Integer): Boolean => a > 0)`) is renamed along with its
   uses, which changes nothing."
  [{:keys [binder predicate] :as refinement}]
  (let [new-name (refs/private-name binder)
        rename (fn [m k] (if (= binder (get m k)) (assoc m k new-name) m))]
    (assoc refinement
           :binder new-name
           :predicate
           (walk/postwalk
            (fn [n]
              (if (map? n)
                (cond-> (reduce rename n [:name :var-name :target :alias])
                  ;; `f(0)`, calling a binder that is a function
                  (and (= :call (:type n)) (nil? (:target n))) (rename :method))
                n))
            predicate))))

(defn- make-refinement-check
  "AST for `do let <binder>: <base> := <value-expr>  if not(<pred>) then raise ... end end`.
  The binder is given a name of its own (private-binder).
  Binding the predicate binder at the base type keeps its methods/operators
  resolvable on every backend (a refinement is otherwise opaque to lowering).
  VALUE-EXPR is a full expression node (not just a name), so a caller checking
  a narrowed field can pass a reference to the temp local it copied the
  right-hand side into (see narrow-field-assignment) rather than only a bare
  variable name.

   For a detachable refinement (`?Quantity`, INFO marked :detachable by
   refinement-for) nil passes: the check is guarded by `if <value> /= nil`,
   which narrows VALUE-EXPR — a name, at every site that builds one — for
   the binder."
  [rname {:keys [base binder-type parent detachable] :as refinement} value-expr]
  (let [{:keys [binder predicate]} (private-binder refinement)
        own {:type :scoped-block
             :rescue nil
             :body [{:type :let :name binder :var-type (or binder-type base)
                     :value value-expr}
                    {:type :if
                     :condition {:type :unary :operator "not" :expr predicate}
                     :then [{:type :raise
                             :value {:type :string
                                     :value (str "Refinement " rname " violated")}
                             :builtin (str "Refinement_Violation/" rname)}]
                     :elseif []
                     :else nil}]}
        ;; A refinement of a refinement: its base's predicate first.
        check (if-let [[pname pr] parent]
                {:type :scoped-block
                 :rescue nil
                 :body [(make-refinement-check pname (dissoc pr :detachable) value-expr)
                        own]}
                own)]
    (if detachable
      {:type :if
       :condition {:type :binary :operator "/=" :left value-expr :right {:type :nil}}
       :then [check]
       :elseif []
       :else nil}
      check)))

(defn- identifier-node [name]
  {:type :identifier :name name})

(defn- expand-refinement-lets
  "Expand each `let x: R := …` in a statement vector into [the-let, check].

   Skips a `:let` already marked :refinement-checked — inject-refinement-checks
   can run a second time over the same node (see its own docstring for why),
   and without this guard a narrowing site local to one file would pick up a
   duplicate check on the second pass."
  [stmts refinements]
  (vec (mapcat
        (fn [s]
          (if-let [[rname r] (and (map? s) (= :let (:type s))
                                  (not (:refinement-checked s))
                                  (refinement-for refinements (:var-type s)))]
            [(assoc s :refinement-checked true)
             (make-refinement-check rname r (identifier-node (:name s)))]
            [s]))
        stmts)))

(defn- add-param-return-checks
  "Prepend a check for each refinement-typed parameter and append one for a
  refinement return type (on `result`).

   A no-op when NODE is already marked :refinement-checks-injected? — see
   expand-refinement-lets for why a second injection pass needs this guard."
  [node refinements]
  (if (:refinement-checks-injected? node)
    node
    (let [param-checks (keep (fn [p]
                               (when-let [[rname r] (refinement-for refinements (:type p))]
                                 (make-refinement-check rname r (identifier-node (:name p)))))
                             (:params node))
          [ret-name ret-r] (refinement-for refinements (:return-type node))
          ret-check (when ret-r (make-refinement-check ret-name ret-r (identifier-node "result")))]
      (if (or (seq param-checks) ret-check)
        (assoc node
               :refinement-checks-injected? true
               :body (vec (concat param-checks
                                  (or (:body node) [])
                                  (when ret-check [ret-check]))))
        (assoc node :refinement-checks-injected? true)))))

;; `convert` (and the type patterns that desugar to it) tests a *runtime* type.
;; A `declare type` alias names no runtime type, so the test could never match:
;; `convert x to y: Count` with `declare type Count = Integer` took the else
;; branch for x = 5, and `Holds(content: Count)` fell straight through —
;; silently, since the checker sees Count as related to the value's type and
;; accepts it. Resolve the alias to what it actually is before either backend
;; sees it, so the test is against Integer.
;;
;; A refinement (`= Integer where n: n > 0`) is not resolvable this way: a test
;; against its base alone would silently *weaken* it — `content: Quantity` would
;; happily match -5. Instead (Definition 4.3, 5.6) the value is passed through a
;; synthetic checker, `__refine_Quantity`, that yields it when it is an Integer
;; satisfying the predicate and nil otherwise; the convert then tests that
;; result. So a failed predicate makes the convert false with its variable nil,
;; and the typechecker still sees the target as `Quantity`.

(defn- alias-target-name
  "The name a convert target refers to, which may be an alias: `Count`,
  `?Count`, and a generic one applied to arguments, `Pair[String]`. nil for a
  Function type. (It once refused a parameterized target, from before an
  alias could be generic, so `convert x to y: Pair[String]` tested against a
  class named Pair and was always false.)"
  [target-type]
  (cond
    (string? target-type) target-type
    (and (map? target-type)
         (string? (:base-type target-type))
         (not (:param-types target-type)))
    (:base-type target-type)
    :else nil))

(defn- detach
  "TYPE-EXPR as a detachable type, whatever shape it arrived in."
  [type-expr]
  (if (string? type-expr)
    {:base-type type-expr :detachable true}
    (assoc type-expr :detachable true)))

(defn- alias-body
  "The type the alias TARGET-TYPE names stands for: ALIAS's body, its
  generic parameters replaced by TARGET-TYPE's arguments (`Pair[String]` ->
  `Array[String]`), detachable when TARGET-TYPE is."
  [{:keys [type-expr generic-params]} target-type]
  (let [args (when (map? target-type) (or (:type-args target-type) (:type-params target-type)))
        body (if (and (seq generic-params) (= (count generic-params) (count args)))
               (substitute-type-params type-expr (zipmap (map :name generic-params) args))
               type-expr)]
    (if (and (map? target-type) (:detachable target-type))
      (detach body)
      body)))

(defn- refinement-target
  "TARGET-TYPE as the refinement it applies, `?` dropped and a bare name for
  one with no arguments: the key a convert's checker is made for."
  [target-type]
  (let [t (if (map? target-type) (dissoc target-type :detachable) target-type)]
    (if (and (map? t) (empty? (or (:type-args t) (:type-params t))))
      (:base-type t)
      t)))

(def ^:private refinement-checker-param "__refine_value__")

(defn- refinement-checker-function
  "`function __refine_R(__refine_value__: Any): ?Base do
     if convert __refine_value__ to <binder>: Base and <predicate> then
       result := <binder>
     end
   end` -- the value when it is a Base satisfying R's predicate, else nil. The
  predicate runs as at every other narrowing site; the `and` narrows the binder to Base for it."
  [aliases target]
  (let [{:keys [refinement] :as alias} (get aliases (alias-target-name target))
        type-expr (alias-body alias target)
        ;; Named as in make-refinement-check, which may be given the same
        ;; predicate: a closure in it is one class, whoever makes it.
        {:keys [binder predicate]} (private-binder refinement)
        fn-name (refs/convert-checker-name target)
        class-name (str fn-name "_Function")
        param refinement-checker-param
        params [{:name param :type "Any"}]
        return-type (detach type-expr)
        body [{:type :if
               :condition {:type :binary :operator "and"
                           :left {:type :convert
                                  :value (identifier-node param)
                                  :var-name binder
                                  :target-type type-expr}
                           :right predicate}
               :then [{:type :assign :target "result" :value (identifier-node binder)}]
               :elseif []
               :else nil}]]
    {:type :function
     :name fn-name
     :class-name class-name
     :generic-params nil
     :declaration-only? false
     :params params
     :return-type return-type
     :body body
     :class-def {:type :class
                 :name class-name
                 :generic-params nil
                 :note nil
                 :parents [{:parent "Function"}]
                 :body [{:type :feature-section
                         :visibility {:type :public}
                         :members [{:type :method
                                    :name "call1"
                                    :function-name fn-name
                                    :params params
                                    :return-type return-type
                                    :declaration-only? false
                                    :note nil
                                    :require nil
                                    :body body
                                    :ensure nil
                                    :rescue nil}]}]
                 :invariant nil}}))

(defn- runtime-type
  "TYPE-EXPR with the alias it names resolved, through a chain of them
  (`Small = Quantity where ...`, `Quantity = Integer where ...`), to a type
  that exists at run time. Stops at anything else, including a cycle."
  [aliases type-expr]
  (loop [t type-expr seen #{}]
    (let [nm (alias-target-name t)
          alias (get aliases nm)]
      (if (and alias (not (seen nm)))
        (recur (alias-body alias t) (conj seen nm))
        t))))

(defn- resolve-convert-alias
  "NODE with its alias target resolved. A refinement target R is kept as
  written, for the typechecker; the value is routed through R's checker, the
  runtime test is made against R's base (:runtime-target-type), and R's name
  is recorded in USED-REFINEMENTS so its checker gets defined."
  [{:keys [target-type value] :as node} aliases used-refinements]
  (let [alias-name (alias-target-name target-type)]
    (if-let [{:keys [type-expr refinement]} (get aliases alias-name)]
      (cond
        ;; Already routed through its checker (this pass may run twice).
        (:runtime-target-type node)
        node

        refinement
        (do (swap! used-refinements conj (refinement-target target-type))
            (assoc node
                   :value {:type :call
                           :target nil
                           :method (refs/convert-checker-name (refinement-target target-type))
                           :args [value]
                           :has-parens true}
                   :runtime-target-type (runtime-type aliases target-type)))

        :else
        (assoc node :target-type (runtime-type aliases target-type)))
      node)))

(defn resolve-convert-aliases
  "Rewrite every `convert` whose target names a plain alias to name the alias's
  base type, and route one whose target names a refinement through that
  refinement's checker function, which this adds to the program.

   Public so a later pass over a program with more type-aliases in scope than
   its own file had at parse time (an intern-merged program — see
   nex.compiler.jvm.file/augment-ast-with-interns) can re-run this: a
   `convert x to y: R` naming a refinement R declared in a different,
   interned file was invisible to `aliases` here at that file's own parse
   time, so it silently passed through unresolved, its runtime test against
   a class named R that never matches. Safe to call twice: a `:convert` this
   already resolved names its base type (or a name that is itself not a
   refinement), or carries :runtime-target-type, and a checker function
   already in the program is not added again, so a second pass is a no-op."
  [program]
  (let [aliases (into {} (map (juxt :name identity) (:type-aliases program)))]
    (if (empty? aliases)
      program
      (let [used-refinements (atom #{})
            program' (walk/postwalk
                      (fn [n]
                        (if (and (map? n) (= :convert (:type n)))
                          (resolve-convert-alias n aliases used-refinements)
                          n))
                      program)
            defined (set (map :name (:functions program')))
            ;; A checker's own `convert` targets R's base, which may itself be
            ;; an alias (`Pos = Count where ...`) or a refinement (`Small = Q
            ;; where ...`): resolve those too, which may need further
            ;; checkers, until none is missing. Without it, `convert x to y:
            ;; Small` tested against a class named Q and was always false.
            checkers (loop [made []
                            made-names #{}]
                       (let [missing (->> @used-refinements
                                          (map (juxt refs/convert-checker-name identity))
                                          (into (sorted-map))
                                          (remove (fn [[nm _]] (or (defined nm) (made-names nm)))))]
                         (if (empty? missing)
                           made
                           (recur (into made
                                        (map (fn [[_ target]]
                                               (walk/postwalk
                                                (fn [n]
                                                  (if (and (map? n) (= :convert (:type n)))
                                                    (resolve-convert-alias n aliases used-refinements)
                                                    n))
                                                (refinement-checker-function aliases target))))
                                        missing)
                                  (into made-names (map first missing))))))]
        (cond-> program'
          (seq checkers) (-> (update :functions #(vec (concat % checkers)))
                             (update :classes #(vec (concat % (map :class-def checkers))))))))))

(defn qualify-interned-function-class-names
  "An interned function's synthetic wrapper class name (build-function-node
   derives it as `<bare-name>_Function`, e.g. `ship_Function`) is computed
   at parse time from its bare :name alone, before intern-merging could
   know whether another file declares a same-named function too. Two
   interned files that both declare `function ship(...)` therefore emit the
   IDENTICAL synthetic class name into the merged program — a JVM
   ClassFormatError (duplicate method) at bytecode-emission time.

   Only rename an fn-def whose :class-name actually collides with another
   fn-def's in FUNCTIONS — to one derived from its :qualified-name instead,
   unique per intern path by construction — leaving every non-colliding
   interned function's :class-name (and its nested :class-def's :name, kept
   in lockstep, since lowering reads the class name from both places)
   exactly as parsed. This is deliberately narrower than 'rename every
   interned function unconditionally': that first version broke generic
   free functions like data/Result's result_map — something downstream
   (still unidentified) depends on an unqualified interned function's
   wrapper class keeping its parse-time name, and renaming it unconditionally
   surfaced as `Undefined class: Ok[U,E]` resolving result_map's own body.
   Since only a genuine collision needs a distinct name at all, gating this
   on one avoids that whole class of regression for the overwhelmingly
   common (non-colliding) case, at no cost to what this exists to fix."
  [functions]
  (let [class-name-freq (frequencies (keep :class-name functions))]
    (mapv (fn [fn-def]
            (if (and (:qualified-name fn-def)
                     (> (get class-name-freq (:class-name fn-def) 0) 1))
              (let [unique-class-name (str (str/replace (:qualified-name fn-def) "." "_") "_Function")]
                (-> fn-def
                    (assoc :class-name unique-class-name)
                    (assoc-in [:class-def :name] unique-class-name)))
              fn-def))
          functions)))

;;
;; dot-qualified free-function calls (`trade.ship(x)`, `trade.core.ship(x)`)
;;
;; A function has no `path/name` syntax the way a class does — `/` means
;; division in expression position, and calling a function IS an expression,
;; unlike a class reference (confined to a type position or `create`'s
;; target, neither of which is `expression` grammar). So qualification here
;; reuses `.`, resolved semantically rather than syntactically: `trade.ship`
;; parses as an ordinary method-call chain (`nex.walker`'s existing
;; memberAccess/callSuffix folding), and is only reinterpreted as a
;; module-qualified call when its ROOT identifier is not bound at the call
;; site — a local/param/field of that name wins inside the routine or class
;; that declares it, but never leaks out to shadow the module elsewhere.
;;
;; That resolution decision has to happen once, as an AST rewrite, not
;; inside the typechecker's per-node inference: the same merged AST feeds
;; both type-checking and lowering (nex.compiler.jvm.file/compile-ast), and
;; whatever the typechecker alone decided about a node would never reach
;; lowering — a `:call` node either says `trade.ship(x)` or it says
;; `trade.ship` the qualified name, consistently, before either backend
;; looks at it. See nex.compiler.jvm.file/augment-ast-with-interns and
;; nex.eval's own copy, which call this on the intern-merged program (after
;; every reachable function's :qualified-name is known) for the same reason
;; inject-refinement-checks and resolve-convert-aliases are re-run there.

(defn- collect-dotted-call-segments
  "TARGET's chain of identifier hops, oldest-first (`[\"trade\"]` for a plain
   identifier, `[\"trade\" \"core\"]` for `trade.core`), or nil if TARGET is
   anything else — a real expression, a call with its own arguments partway
   through the chain, `this`, `super`, and so on. Only a pure, argument-free
   chain of member accesses is even a *candidate* for a qualified-function
   reinterpretation; nothing else is touched.

   Mirrors how nex.walker's own :postfixPart folding already unwraps a
   plain-identifier target to its bare name string (see call-target) — a
   one-hop chain (`trade.ship`) arrives here as TARGET = the string
   \"trade\" directly, not a node; only a longer chain nests further :call
   nodes."
  [target]
  (cond
    (string? target) [target]
    (and (map? target) (= :call (:type target)) (false? (:has-parens target))
         (empty? (:args target)))
    (some-> (collect-dotted-call-segments (:target target))
            (conj (:method target)))
    :else nil))

(defn- collect-possibly-bound-names
  "Every :name appearing anywhere in FORM — a deliberately coarse
   over-approximation (same technique as body-let-names) of 'could this
   identifier be a real local/param/field/class/function here', used only to
   decide whether a dotted call chain's ROOT segment is safe to reinterpret
   as a module path.

   Over-inclusive is the safe direction: a name wrongly treated as bound just
   leaves a genuinely qualifiable call unrewritten (today's 'Undefined
   variable' error). Under-inclusive would risk silently stealing a real
   variable's meaning, which is why this doesn't try to be a precise scope
   analysis — but it is applied per enclosing unit (see
   resolve-qualified-function-calls), so a local in one function never
   blocks a qualified call elsewhere."
  [form]
  (into #{} (keep :name) (aw/maps form)))

(defn- rewrite-qualified-calls
  "Postwalk FORM, rewriting each qualified call whose root is not in BOUND."
  [form qualified-fn-names bound]
  (walk/postwalk
   (fn [n]
     (if (and (map? n) (= :call (:type n)) (:target n))
       (if-let [segments (collect-dotted-call-segments (:target n))]
         (let [qualified-name (str/join "." (conj (vec segments) (:method n)))]
           (if (and (contains? qualified-fn-names qualified-name)
                    (not (contains? bound (first segments))))
             (assoc n :target nil :method qualified-name)
             n))
         n)
       n))
   form))

(defn resolve-qualified-function-calls
  "Rewrite a `path.name(...)` / `path.sub.name(...)` call whose root is not
   bound at the call site into an ordinary bare call naming the qualified
   function directly (`{:target nil :method \"path.name\" ...}`) — from
   there it type-checks and lowers exactly like any other free-function
   call; nothing downstream needs to know this rewrite happened at all.

   Scoping is per enclosing unit (function, class, or the top-level
   statements): a root is bound if the unit itself declares it (param, let,
   field, closure param, ...) or it is program-global (a top-level `let`, or
   a class/function name). A local in one function therefore never shadows
   an interned module name in another function or at top level.

   PROGRAM must already carry every reachable function's :qualified-name
   (stamped by nex.intern/resolve-interned* on the intern-merged
   :functions list) — this only rewrites a call whose full dotted name
   matches one of those, so it is a no-op until this program interns
   something. Safe to call twice: a rewritten call has :target nil, which
   collect-dotted-call-segments never matches, so a second pass leaves it
   alone."
  [program]
  (let [qualified-fn-names (into #{} (comp (filter :qualified-name) (map :qualified-name))
                                 (:functions program))]
    (if (empty? qualified-fn-names)
      program
      (let [top-level (select-keys program [:statements :calls])
            global-bound (into (collect-possibly-bound-names top-level)
                               (keep :name)
                               (concat (:classes program) (:functions program)))
            rewrite-unit (fn [unit]
                           (rewrite-qualified-calls
                            unit qualified-fn-names
                            (into global-bound (collect-possibly-bound-names unit))))]
        (-> program
            (update :functions #(mapv rewrite-unit %))
            (update :classes #(mapv rewrite-unit %))
            (merge (rewrite-qualified-calls top-level qualified-fn-names global-bound)))))))

(defn- class-field-refinements
  "field-name -> refinement info, for CLASS-NODE's own (non-constant) fields
  declared with a refinement type."
  [class-node refinements]
  (into {}
        (keep (fn [member]
                (when (and (= :field (:type member)) (not (:constant? member)))
                  (when-let [[_ r] (refinement-for refinements (:field-type member))]
                    [(:name member) r]))))
        (mapcat :members (filter #(= :feature-section (:type %)) (:body class-node)))))

(defn- body-let-names
  "Every name some `let` anywhere in BODY binds — a coarse, whole-body
  approximation (mirrors nex.typechecker/body-let-names, used there for the
  analogous global-vs-local question) rather than a precise per-point scope
  trace. Used to avoid treating a bare `field := v` as a field write when the
  same name might instead be a shadowing local somewhere in this routine —
  `this.field := v` never needs this, since it names its field unambiguously."
  [body]
  (into #{}
        (comp (filter #(= :let (:type %)))
              (keep :name))
        (aw/maps body)))

(defn- assign-target-field-name
  "The field name a narrowing assignment STMT writes, or nil."
  [stmt shadowed]
  (case (:type stmt)
    :member-assign (when (= :this (:type (:object stmt))) (:field stmt))
    :assign (when-not (contains? shadowed (:target stmt)) (:target stmt))
    nil))

(defn- narrow-field-assignment
  "[assignment (rewritten to copy from a fresh temp), check] for a narrowing
  assignment STMT into one of FIELD-REFINEMENTS' fields, or nil when STMT
  isn't one. The right-hand side is evaluated exactly once, into the temp —
  both so a computed/side-effecting expression is not evaluated twice, and
  so the check reads an ordinary local rather than re-reading the field
  through `this`: the tree-walking interpreter's own object value-semantics
  (a mutation write-back can leave a stale copy of an object reachable
  through an outer binding) cannot yet be trusted to see a field as freshly
  written from inside the very statement that just wrote it.

   A no-op when STMT is already marked :refinement-checked — see
   expand-refinement-lets for why a second injection pass needs this guard;
   the rewritten assignment below carries the mark forward so a later pass
   doesn't wrap it a second time."
  [stmt field-refinements shadowed]
  (when-not (:refinement-checked stmt)
    (when-let [field-name (assign-target-field-name stmt shadowed)]
      (when-let [r (get field-refinements field-name)]
        (let [tmp (str "__field_check_" (swap! next-fn-id inc) "__")]
          [{:type :let :name tmp :var-type nil :value (:value stmt)}
           (assoc stmt :value (identifier-node tmp) :refinement-checked true)
           (make-refinement-check field-name r (identifier-node tmp))])))))

(defn- inject-field-checks-in-body
  "Insert a refinement check after each statement in STMTS that narrows a
  value into one of FIELD-REFINEMENTS' fields (`field := v` or `this.field :=
  v`), recursing into nested :then/:else/:body statement lists so a narrowing
  assignment inside an `if`/loop is caught too."
  [stmts field-refinements shadowed]
  (vec (mapcat
        (fn [s]
          (if (map? s)
            (let [s (reduce (fn [m k]
                              (if (sequential? (get m k))
                                (assoc m k (inject-field-checks-in-body
                                            (get m k) field-refinements shadowed))
                                m))
                            s [:body :then :else])]
              (or (narrow-field-assignment s field-refinements shadowed)
                  [s]))
            [s]))
        stmts)))

(defn- inject-class-field-refinement-checks
  "Rewrite CLASS-NODE's own constructors and methods, inserting a refinement
  check after every assignment that narrows a value into one of its
  refinement-typed fields. A no-op when the class has none."
  [class-node refinements]
  (let [field-refinements (class-field-refinements class-node refinements)]
    (if (empty? field-refinements)
      class-node
      (let [check-body (fn [routine]
                         (if (sequential? (:body routine))
                           (update routine :body
                                   #(inject-field-checks-in-body
                                     % field-refinements (body-let-names %)))
                           routine))]
        (update class-node :body
                (fn [sections]
                  (mapv (fn [section]
                          (case (:type section)
                            :constructors (update section :constructors #(mapv check-body %))
                            :feature-section (update section :members
                                                     (fn [members]
                                                       (mapv (fn [m]
                                                               (if (= :method (:type m))
                                                                 (check-body m)
                                                                 m))
                                                             members)))
                            section))
                        sections)))))))

(defn inject-refinement-checks
  "Rewrite a walked program, injecting predicate checks at every refinement
  narrowing site (let bindings, parameters, returns, and field assignments)
  throughout the tree.

   Runs once per file at parse time, so it only ever sees that file's own
   `:type-aliases` — a refinement declared in a file reached only via
   `intern` is invisible here, and a narrowing site that uses it gets no
   check. `nex.compiler.jvm.file/augment-ast-with-interns` re-runs this on
   the intern-merged program (every reachable file's classes/functions/
   type-aliases combined) so those cross-file narrowing sites are covered
   too. Safe to call twice on the same program: expand-refinement-lets,
   add-param-return-checks, and narrow-field-assignment each skip a node
   already marked from a prior pass, so a same-file narrowing site checked
   here already is left alone rather than double-checked."
  [program]
  (let [refinements (collect-refinements program)]
    (if (empty? refinements)
      program
      (-> (walk/postwalk
           (fn [n]
             (if (map? n)
               (let [n (reduce (fn [m k]
                                 (if (sequential? (get m k))
                                   (assoc m k (expand-refinement-lets (get m k) refinements))
                                   m))
                               n [:body :then :else :statements])]
                 (if (#{:method :constructor :function} (:type n))
                   (add-param-return-checks n refinements)
                   n))
               n))
           program)
          (update :classes (fn [classes]
                             (mapv #(inject-class-field-refinement-checks % refinements) classes)))))))

;; Refinements the walker's own narrowing checks can't reach (see
;; nex.refinements): a refinement used as a type argument (`Array[Quantity]`,
;; `Box[Pair[String]]`), a detachable one there (`Array[?Quantity]`,
;; `Atomic_Reference[Quantity]`), and a whole collection of them flowing into
;; a slot typed as one (`let qs: Array[Quantity] := raw`). Values reach those
;; through `xs.add(v)`, a literal, a `spawn`, an argument, an assignment —
;; sites only the type checker can tell are typed so. The walker generates a
;; checking function per such type written in the program; the type checker
;; records which expressions to route through it (nex.typechecker
;; *refinement-sites*), and nex.extend/rewrite-checked-sites wraps them.
;; Generated before type checking, so the checker checks these functions too:
;; an instantiation the predicate doesn't fit is a type error, as `let p: R :=
;; ...` with that same instantiation already is.

(def ^:private checked-collection-types
  "Built-in generic classes whose whole value can be checked element by
   element. A Channel, Task or Min_Heap can't be looked into without
   consuming it, so only what enters one is checked."
  #{"Array" "Set" "Map" "Atomic_Reference"})

(defn- plain-alias-expander
  "A function expanding PROGRAM's plain (non-refinement) aliases in a type,
   generic ones specialized to their arguments, so `Quantities` (= `Array[
   Quantity]`) is seen as the collection it is."
  [program]
  (let [aliases (into {}
                      (keep (fn [{:keys [name type-expr refinement generic-params]}]
                              (when-not refinement [name [type-expr generic-params]])))
                      (:type-aliases program))
        detach-like (fn [t like]
                      (if (and (map? like) (:detachable like))
                        (if (string? t) {:base-type t :detachable true} (assoc t :detachable true))
                        t))]
    (fn expand [t]
      (cond
        (and (string? t) (aliases t))
        (expand (first (aliases t)))

        (and (map? t) (string? (:base-type t)) (aliases (:base-type t)))
        (let [[body gparams] (aliases (:base-type t))
              args (or (:type-args t) (:type-params t))
              body (if (and (seq gparams) (= (count gparams) (count args)))
                     (substitute-type-params body (zipmap (map :name gparams) args))
                     body)]
          (expand (detach-like body t)))

        (map? t)
        (cond-> t
          (:type-args t) (update :type-args #(mapv expand %))
          (:type-params t) (update :type-params #(mapv expand %)))

        :else t))))

(defn- type-args-of [t]
  (when (map? t) (or (:type-args t) (:type-params t))))

(defn- mentions-refinement?
  "Whether type T applies a refinement anywhere, itself included."
  [refinements t]
  (boolean (or (refinement-for refinements t)
               (and (map? t) (some #(mentions-refinement? refinements %) (type-args-of t))))))

(defn- checked-collection?
  "Whether T is a built-in collection (see checked-collection-types) with a
   refinement somewhere in its type arguments."
  [refinements t]
  (and (map? t)
       (contains? checked-collection-types (:base-type t))
       (some #(mentions-refinement? refinements %) (type-args-of t))))

(defn- erase-refinements
  "T with each refinement it applies replaced by its (specialized) base: the
   type a checking function's parameter is declared at."
  [refinements t]
  (if-let [[_ r] (refinement-for refinements t)]
    (let [base (erase-refinements refinements (:base r))]
      (if (:detachable r)
        (if (string? base) {:base-type base :detachable true} (assoc base :detachable true))
        base))
    (if (map? t)
      (cond-> t
        (:type-args t) (update :type-args #(mapv (partial erase-refinements refinements) %))
        (:type-params t) (update :type-params #(mapv (partial erase-refinements refinements) %)))
      t)))

(defn- detachable-type [t]
  (cond
    (string? t) {:base-type t :detachable true}
    (map? t) (assoc t :detachable true)
    :else t))

(defn- fresh-name [prefix]
  (str "__" prefix "_" (swap! next-fn-id inc) "__"))

(defn- across-loop
  "The loop `across COLL as ITEM do BODY end` desugars to (handle-across-statement)."
  [coll item body]
  (let [cursor (fresh-name "refine_c")]
    {:type :loop
     :init [{:type :let :name cursor :synthetic true
             :value {:type :call :target coll :method "cursor" :args [] :from-across true}}
            {:type :call :target cursor :method "start" :args []}]
     :invariant nil
     :variant nil
     :until {:type :call :target cursor :method "at_end" :args []}
     :body (vec (concat [{:type :let :name item :synthetic true
                          :value {:type :call :target cursor :method "item" :args []}}]
                        body
                        [{:type :call :target cursor :method "next" :args []}]))}))

(defn- nil-guarded
  "`if <name> /= nil then BODY end`."
  [name body]
  {:type :if
   :condition {:type :binary :operator "/=" :left (identifier-node name) :right {:type :nil}}
   :then (vec body)
   :elseif []
   :else nil})

(defn- slot-check
  "Statements checking VALUE-EXPR, entering a slot of type T: T's refinement
  predicate (nil passing a detachable one), or for a checked collection every
  element, through its own checking function. Empty when T needs no check."
  [refinements t value-expr]
  (if-let [[rname r] (refinement-for refinements t)]
    (if (:detachable r)
      (let [tmp (fresh-name "refine_v")]
        [{:type :let :name tmp :var-type (erase-refinements refinements t) :value value-expr}
         (nil-guarded tmp [(make-refinement-check rname (dissoc r :detachable) (identifier-node tmp))])])
      [(make-refinement-check rname r value-expr)])
    (if (checked-collection? refinements (if (:detachable t) (dissoc t :detachable) t))
      [{:type :let :name (fresh-name "refine_v") :var-type (erase-refinements refinements t)
        :value {:type :call :target nil :method (refs/checker-name t)
                :args [value-expr] :has-parens true}}]
      [])))

(defn- checker-body
  "Statements checking parameter PARAM, a value of type T."
  [refinements t param]
  (let [v (identifier-node param)
        attached (if (and (map? t) (:detachable t)) (dissoc t :detachable) t)
        body (if (refinement-for refinements attached)
               (slot-check refinements attached v)
               (let [[a b] (type-args-of attached)]
                 (case (:base-type attached)
                   ("Array" "Set")
                   (let [x (fresh-name "refine_x")]
                     [(across-loop v x (slot-check refinements a (identifier-node x)))])

                   "Map"
                   (let [e (fresh-name "refine_e")
                         field (fn [f] {:type :call :target e :method f :args [] :has-parens false})]
                     [(across-loop v e (concat (slot-check refinements a (field "key"))
                                               (slot-check refinements b (field "value"))))])

                   "Atomic_Reference"
                   (slot-check refinements (detachable-type a)
                               {:type :call :target v :method "load" :args [] :has-parens false})

                   [])))]
    (if (not= t attached)
      [(nil-guarded param body)]
      body)))

(defn- slot-checker-function
  "`function <name>(v: <T erased>): <T erased> do <check v> result := v end`."
  [refinements t]
  (let [fn-name (refs/checker-name t)
        class-name (str fn-name "_Function")
        param (fresh-name "refine_value")
        erased (erase-refinements refinements t)
        params [{:name param :type erased}]
        body (conj (checker-body refinements t param)
                   {:type :assign :target "result" :value (identifier-node param)})]
    {:type :function
     :name fn-name
     :class-name class-name
     :generic-params nil
     :declaration-only? false
     :params params
     :return-type erased
     :body body
     :class-def {:type :class
                 :name class-name
                 :generic-params nil
                 :note nil
                 :parents [{:parent "Function"}]
                 :body [{:type :feature-section
                         :visibility {:type :public}
                         :members [{:type :method
                                    :name "call1"
                                    :function-name fn-name
                                    :params params
                                    :return-type erased
                                    :declaration-only? false
                                    :note nil
                                    :require nil
                                    :body body
                                    :ensure nil
                                    :rescue nil}]}]
                 :invariant nil}}))

(defn- checked-slot-types
  "Every type in PROGRAM's annotations that needs a checking function: a
  refinement (or detachable one) applied as a type argument, and a checked
  collection anywhere. An application mentioning a generic parameter
  (`Pair[T]` inside a generic class) is skipped: it isn't a type outside its
  class."
  [program refinements]
  (let [nodes (aw/maps (select-keys program [:statements :functions :classes]))
        expand (plain-alias-expander program)
        generic-names (into #{}
                            (comp (mapcat :generic-params)
                                  (keep #(if (map? %) (:name %) %))
                                  (filter string?))
                            nodes)
        names-in (fn names-in [t]
                   (cond
                     (string? t) [t]
                     (map? t) (concat (when (string? (:base-type t)) [(:base-type t)])
                                      (mapcat names-in (type-args-of t))
                                      (mapcat (comp names-in :type) (:param-types t))
                                      (some-> (:return-type t) names-in))
                     :else []))
        type-like? (fn [t] (or (string? t) (and (map? t) (or (:base-type t) (:param-types t)))))
        annotations (for [n nodes
                          t (concat [(:var-type n) (:return-type n) (:field-type n)
                                     (when (type-like? (:type n)) (:type n))]
                                    (when (and (= :create (:type n)) (seq (:generic-args n)))
                                      [{:base-type (:class-name n) :type-args (:generic-args n)}]))
                          :when (type-like? t)]
                      t)
        found (atom #{})
        visit (fn visit [t _nested?]
                (let [t (expand t)]
                  (when (not-any? generic-names (mapcat names-in (type-args-of t)))
                    (cond
                      ;; Both forms: a generic class's `?T` (Atomic_Reference's
                      ;; store, a user class's `?T` parameter) makes `?Quantity`
                      ;; a slot wherever `Quantity` is a type argument. At the
                      ;; top level too: assigning a local declared `Quantity`
                      ;; (`q := v`) narrows into it, and the type checker routes
                      ;; the value through the same function.
                      (refinement-for refinements t)
                      (let [attached (if (and (map? t) (:detachable t)) (dissoc t :detachable) t)]
                        (swap! found conj attached (detachable-type attached)))

                      (map? t)
                      (do (when (checked-collection? refinements (if (:detachable t) (dissoc t :detachable) t))
                            (swap! found conj t))
                          (doseq [a (type-args-of t)]
                            (visit a true)))))))]
    (doseq [t annotations] (visit t false))
    @found))

(defn add-element-refinement-checkers
  "PROGRAM with a checking function (named by nex.refinements/checker-name)
  for each type in its annotations that needs one (checked-slot-types),
  unless one of that name is already among its :functions or in
  ALREADY-DEFINED (a REPL session's functions). Safe to run twice.

   Public for the same reason inject-refinement-checks is: an intern-merged
   program, or a REPL cell, sees refinements its own parse did not."
  ([program] (add-element-refinement-checkers program #{}))
  ([program already-defined]
   (let [refinements (collect-refinements program)]
     (if (empty? refinements)
       program
       (let [defined (into (set already-defined) (map :name (:functions program)))
             new-fns (->> (checked-slot-types program refinements)
                          (map (fn [t] [(refs/checker-name t) t]))
                          (into (sorted-map))
                          (remove (comp defined key))
                          (mapv (fn [[_ t]] (slot-checker-function refinements t))))]
         (cond-> program
           (seq new-fns) (-> (update :functions #(vec (concat % new-fns)))
                             (update :classes #(vec (concat % (map :class-def new-fns)))))))))))

(defn- process-field-patterns
  "Desugar a variant's field patterns against a bound variable `var-name`.
  Returns {:bindings :guards :body-binds}:
   - :bindings   safe `let`s (direct field binds), run before the guard;
   - :guards     boolean conjuncts (the `convert` of each type/nested pattern);
   - :body-binds `let`s that depend on a nested `convert` succeeding, so they run
                 in the body after the guard.
  Nested patterns recurse: the field is narrowed with `convert … to __nest: T` in
  the guard, and the sub-pattern's binds move into :body-binds."
  [var-name field-patterns]
  (reduce
   (fn [acc {:keys [kind field] :as fp}]
     (let [fr {:type :call :target var-name :method field :args [] :has-parens false
               ;; Provenance: a field name that does not exist is reported as
               ;; the pattern the user wrote, not as the field read it becomes.
               :from-pattern true}]
       (case kind
         :bind (if (= "_" field)
                 acc
                 (update acc :bindings conj
                         {:type :let :name (:bind fp) :var-type nil :value fr}))
         :nested (let [sub-var (str "__nest_" (swap! next-fn-id inc) "__")
                       conv {:type :convert :value fr :var-name sub-var
                             :target-type (if (:generic-args fp)
                                            {:base-type (:type fp) :type-args (:generic-args fp)}
                                            (:type fp))
                             ;; Provenance: lets the checker report a bad type
                             ;; test as the pattern the user wrote rather than
                             ;; as the `convert` it desugars to.
                             :from-pattern field}
                       sub (process-field-patterns sub-var (:subpatterns fp))
                       ;; A bare `field: T` binds the narrowed field under its
                       ;; own name; it depends on the convert, so it is a
                       ;; body-bind like the sub-pattern binds.
                       own-bind (when-let [b (:bind fp)]
                                  (when-not (= "_" b)
                                    [{:type :let :name b :var-type nil
                                      :value {:type :identifier :name sub-var}}]))]
                   (-> acc
                       (update :guards #(vec (concat % [conv] (:guards sub))))
                       (update :body-binds #(vec (concat % own-bind (:bindings sub) (:body-binds sub)))))))))
   {:bindings [] :guards [] :body-binds []}
   field-patterns))

(defn- top-level-field-type-checks
  "The bare `field: T` (no sub-patterns) entries directly in FIELD-PATTERNS
  -- exactly the shape process-field-patterns turns into a fallible-looking
  `convert` guard conjunct, and exactly the shape the typechecker can prove
  is a no-op: whether narrowing FIELD (whose own declared type on the
  matched variant is already known) into T can only ever succeed. A nested
  `field: T(...)` (with sub-patterns) is excluded: proving *its* convert
  always succeeds would need this same reasoning applied one field deeper,
  which the typechecker does not attempt -- it still counts as a real
  guard, correctly, for exhaustiveness, same as before."
  [field-patterns]
  (vec (keep (fn [{:keys [kind field type generic-args subpatterns]}]
               (when (and (= kind :nested) (empty? subpatterns))
                 {:field field
                  :target-type (if generic-args
                                 {:base-type type :type-args generic-args}
                                 type)}))
             field-patterns)))

(defn- has-nested-field-pattern?
  "True when any of FIELD-PATTERNS is a `field: T(...)` (sub-patterns
  present) rather than a bare `field: T` -- the shape top-level-field-type-
  checks above deliberately excludes, so a clause built from nothing but
  these needs its own signal: it still has a real, unmodeled guard
  component in it (see clause-may-not-fire? in nex.typechecker), even
  though it contributes nothing to :field-type-checks."
  [field-patterns]
  (boolean (some (fn [{:keys [kind subpatterns]}]
                   (and (= kind :nested) (seq subpatterns)))
                 field-patterns)))

(declare transform-node)

(def ^:private implied-library-interns
  "Builtins that hand the program instances of a library class. `http_get`
   returns an `Http_Response`; an http-server handler receives an
   `Http_Request` and may get an `Http_Server_Response` back. Both backends
   build those objects as instances of the library's own classes, so a
   program using one of these builtins gets the library, as if it had written
   the `intern` itself — otherwise the classes would not exist in it at all."
  [{:builtins #{"http_get" "http_post" "http_request"}
    :path "net" :class-name "Http_Client"
    :provides #{"Http_Response"}}
   {:builtins #{"http_server_create" "http_server_get" "http_server_post"
                "http_server_put" "http_server_delete" "http_server_start"}
    :path "net" :class-name "Http_Server"
    :provides #{"Http_Request" "Http_Server_Response"}}])

(defn- program-nodes
  "Every map and every string in PROGRAM's statements, functions and
   classes, for the implied-intern checks below, which only test each one
   for membership (so the order of the two kinds doesn't matter)."
  [program]
  (let [parts (select-keys program [:statements :functions :classes])]
    (into (aw/maps parts) (aw/strings parts))))

(defn- add-implied-interns
  "Append an `:implied` intern to PROGRAM for each library in
   implied-library-interns whose builtins it calls, unless it already interns
   that library, declares one of the classes the library provides (the
   library's own file does), or defines a function of the builtin's name
   (then the call is to that function, not the builtin). NODES is
   program-nodes of PROGRAM."
  [program nodes]
  (let [called (into #{}
                     (comp (filter map?)
                           (filter #(and (= :call (:type %)) (nil? (:target %))))
                           (map :method))
                     nodes)
        declared-classes (set (map :name (:classes program)))
        own-functions (set (map :name (:functions program)))
        interned (set (map (juxt :path :class-name) (:interns program)))
        implied (for [{:keys [builtins path class-name provides]} implied-library-interns
                      :when (and (some #(and (called %) (not (own-functions %))) builtins)
                                 (not (interned [path class-name]))
                                 (not-any? declared-classes provides))]
                  {:type :intern :path path :class-name class-name :alias nil :implied true})]
    (cond-> program
      (seq implied) (update :interns into implied))))

(def ^:private exception-library-classes
  "The classes lib/lang/exception.nex declares (Definition B.7)."
  #{"Exception" "Contract_Violation" "Precondition_Violation"
    "Postcondition_Violation" "Invariant_Violation" "Loop_Invariant_Violation"
    "Variant_Violation" "Assertion_Violation" "Refinement_Violation"
    "Division_by_Zero" "Arithmetic_Overflow" "Void_Access" "Index_Out_Of_Bounds"
    "Conversion_Error" "No_Matching_Clause" "Channel_Closed" "Host_Exception"})

(defn- add-implied-exception-intern
  "Intern lib/lang/exception.nex into a program that can observe a built-in
   exception -- one with a `rescue` anywhere, whose `exception` the runtime
   builds as an instance of the library's classes -- or that names one of
   those classes. Not when the program declares one of them itself (the
   library's own file does), nor when it already interns it. NODES is
   program-nodes of PROGRAM."
  [program nodes]
  (let [declared-classes (set (map :name (:classes program)))]
    (if (and (not-any? declared-classes exception-library-classes)
             (not-any? #(= ["lang" "Exception"] [(:path %) (:class-name %)]) (:interns program))
             (some #(or (and (map? %) (seq (:rescue %)))
                        (and (string? %) (contains? exception-library-classes %)))
                   nodes))
      (update program :interns conj
              {:type :intern :path "lang" :class-name "Exception" :alias nil :implied true})
      program)))

(declare handle-function-decl)

(defn- handle-program
  [[_ & nodes]]
  (let [cleaned-nodes (remove string? nodes) ; Filter out "<EOF>" token
        ;; See handle-block: a top-level statement can be glued to an
        ;; unrelated next line the same way a block-level one can, and
        ;; needs the same statement-position-node pass once splitting is
        ;; fully resolved (harmless no-op here for the non-statement
        ;; nodes -- classes, functions, imports, ... -- also flowing
        ;; through this same mapcat).
        ;; A `function` is a statement to the grammar. Here, at the top
        ;; level, it is a free function; anywhere deeper `transform-node`
        ;; makes it a local closure (see handle-local-function-decl).
        transform-top-level (fn [[tag inner :as node]]
                              (if (and (= :statement tag)
                                       (sequential? inner)
                                       (= :functionDecl (first inner)))
                                (attach-debug-pos (handle-function-decl inner) inner)
                                (transform-node node)))
        transformed (->> cleaned-nodes
                         (mapcat #(split-glued-statement (transform-top-level %)))
                         (mapv statement-position-node))
        classes (filter #(= :class (:type %)) transformed)
        fn-nodes (filter #(= :function (:type %)) transformed)
        ;; Forward declarations (`declare function`) intentionally repeat a
        ;; name that a later definition fulfils, so only count real
        ;; definitions when looking for duplicates.
        defined-fn-names (->> fn-nodes (remove :declaration-only?) (map :name))
        defined-fn-freq (frequencies defined-fn-names)
        ;; Free-function names are collapsed last-wins below; record any name
        ;; defined more than once so the type checker can reject it instead of
        ;; letting the earlier definition vanish silently.
        duplicate-functions (->> defined-fn-names
                                 distinct
                                 (filter #(> (defined-fn-freq %) 1))
                                 vec)
        ;; Likewise a class (or union) declared twice in this source: the
        ;; type checker rejects it. Recorded here, per parsed source, so that
        ;; a REPL input redefining an earlier input's class is not one.
        declared-types (concat classes (filter #(= :union (:type %)) transformed))
        duplicate-classes (->> declared-types
                               (sort-by #(or (:dbg/line %) 0))
                               (group-by :name)
                               (filter #(> (count (val %)) 1))
                               (sort-by #(:dbg/line (first (val %))))
                               (mapv (fn [[class-name defs]]
                                       {:name class-name
                                        :lines (vec (keep :dbg/line defs))
                                        :line (:dbg/line (last defs))
                                        :column (:dbg/col (last defs))})))
        ;; A `declare function` signature must be matched exactly by its
        ;; later definition; record any that disagree before the collapse.
        signature-conflicts (function-signature-conflicts fn-nodes)
        functions (->> fn-nodes
                       (reduce (fn [m f] (assoc m (:name f) f)) {})
                       vals
                       vec)
        interns (filter #(= :intern (:type %)) transformed)
        imports (filter #(= :import (:type %)) transformed)
        type-aliases (filter #(= :type-alias (:type %)) transformed)
        extensions (filter #(= :extension (:type %)) transformed)
        statements (filter #(not (#{:class :union :function :intern :import :type-alias :extension} (:type %))) transformed)
        calls (filter #(= :call (:type %)) statements)
        function-classes (mapv :class-def functions)
        ;; `union` declarations desugar to a sealed parent + variant classes.
        union-classes (mapcat :classes (filter #(= :union (:type %)) transformed))
        all-classes (vec (concat classes function-classes union-classes))]
    ;; Aliases are resolved before the refinement pass so that pass sees only
    ;; the narrowing sites it owns (let/param/return), never a `convert`
    ;; target that was really an alias.
    (-> {:type :program
         :imports (vec imports)
         :interns (vec interns)
         :type-aliases (vec type-aliases)
         :classes all-classes
         :extensions (vec extensions)
         :functions (vec functions)
         :duplicate-functions duplicate-functions
         :duplicate-classes duplicate-classes
         :function-signature-conflicts signature-conflicts
         :statements (vec statements)
         :calls (vec calls)}
        ;; add-implied-interns only adds to :interns, so both checks can
        ;; share one walk of the statements, functions and classes.
        (as-> program
              (let [nodes (program-nodes program)]
                (-> program
                    (add-implied-interns nodes)
                    (add-implied-exception-intern nodes))))
        resolve-convert-aliases
        inject-refinement-checks
        add-element-refinement-checkers
        ;; Last, so that nothing the passes above add is marked: they put
        ;; their checks in bodies, never in a clause.
        exact/mark-program)))

(defn- handle-intern-stmt
  [[_ _intern-kw & tokens]]
  ;; Parse tokens: path1 / path2 / ClassName [as Alias]
  (let [;; Remove slash separators
        parts (remove #(= "/" %) tokens)
        ;; Check if "as" keyword exists
        has-alias? (some #(= "as" %) parts)
        ;; Split into path/class-name and optional alias
        main-parts (if has-alias?
                     (take-while #(not= "as" %) parts)
                     parts)
        alias (when has-alias?
                (last parts))
        ;; Last part of main-parts is the class name
        class-name (last main-parts)
        ;; Everything before class name is the path
        path-parts (butlast main-parts)
        path (when (seq path-parts)
               (clojure.string/join "/" path-parts))]
    {:type :intern
     :path path
     :class-name class-name
     :alias alias}))

(defn- handle-import-stmt
  [[_ _import-kw & tokens]]
  ;; Parse tokens: package.name.Class [from 'path']
  (let [;; Check if "from" keyword exists
        has-from? (some #(= "from" %) tokens)
        ;; Split into qualified name and optional source path
        main-parts (if has-from?
                     (take-while #(not= "from" %) tokens)
                     tokens)
        source (when has-from? (last tokens))
        ;; Remove dot separators from main parts
        name-parts (remove #(= "." %) main-parts)
        ;; For JS imports: first part is the identifier, rest is ignored
        ;; For Java imports: join all parts with dots
        qualified-name (if has-from?
                         (first name-parts)  ; JS: just the identifier
                         (clojure.string/join "." name-parts))] ; Java: full qualified name
    {:type :import
     :qualified-name qualified-name
     :source source}))

(defn- handle-class-decl
  [[_ & tokens]]
  (let [[sealed? deferred? _class-kw name rest]
        (cond
          (and (= "sealed" (token-text (first tokens)))
               (= "deferred" (token-text (second tokens))))
          [true true (nth tokens 2) (nth tokens 3) (drop 4 tokens)]
          (= "sealed" (token-text (first tokens)))
          [true false (second tokens) (nth tokens 2) (drop 3 tokens)]
          (= "deferred" (token-text (first tokens)))
          [false true (second tokens) (nth tokens 2) (drop 3 tokens)]
          :else
          [false false (first tokens) (second tokens) (drop 2 tokens)])
        ;; Filter out "end" keyword
        cleaned (remove #(= "end" %) rest)
        ;; Find different clauses
        generic-params (first (filter #(and (sequential? %)
                                            (= :genericParams (first %)))
                                      cleaned))
        note-clause (first (filter #(and (sequential? %)
                                         (= :noteClause (first %)))
                                   cleaned))
        inherit-clause (first (filter #(and (sequential? %)
                                            (= :inheritClause (first %)))
                                      cleaned))
        class-body (first (filter #(and (sequential? %)
                                        (= :classBody (first %)))
                                  cleaned))
        invariant-clause (first (filter #(and (sequential? %)
                                              (= :invariantClause (first %)))
                                        cleaned))]
    {:type :class
     :name (token-text name)
     :deferred? deferred?
     :sealed? sealed?
     :generic-params (when generic-params (transform-node generic-params))
     :note (when note-clause (transform-node note-clause))
     :parents (when inherit-clause (transform-node inherit-clause))
     :body (walk-children class-body)
     :invariant (when invariant-clause (transform-node invariant-clause))}))

(defn- extension-restriction-error
  "Why MEMBER (a transformed feature member) or SECTION may not appear in an
   `extend` block, or nil. An extension adds operations, never state or
   structure (docs/proposals/open-features.md, \"Restrictions\")."
  [target section member]
  (let [where (str "an 'extend " target "' block")]
    (cond
      (= :private (get-in section [:visibility :type]))
      (str "A private feature section is not allowed in " where
           ". An extension sees and adds only public features; use a free "
           "function for a helper.")

      (and (= :field (:type member)) (:once? member))
      (str "'once' feature '" (:name member) "' is not allowed in " where
           ". A once feature needs per-object storage, which an extension "
           "cannot add.")

      (and (= :field (:type member)) (:constant? member))
      (str "Constant '" (:name member) "' is not allowed in " where
           ". An extension adds routines only.")

      (= :field (:type member))
      (str "Field '" (:name member) "' is not allowed in " where
           ". An extension cannot change an object's layout; it adds routines "
           "only. A query computed from existing features is written as "
           "'" (:name member) "(): Type do ... end'."))))

(defn- handle-extend-decl
  [[_ extend-kw target-node & rest]]
  ;; `extend` is a soft keyword: the grammar accepts any identifier here (see
  ;; nexlang.g4), so the spelling is checked now.
  (let [kw (token-text extend-kw)
        target (let [[_ t] target-node]
                 (if (sequential? t) (transform-node t) (token-text t)))]
    (when-not (= kw "extend")
      (throw (ex-info (str "Unexpected " (pr-str kw) " before a feature section")
                      {:error (str "Expected 'extend' to add features to an existing class, got '"
                                   kw "'. An extension is written, for example, "
                                   "extend Shape feature area(): Real deferred end.")})))
    (let [node-of (fn [tag] (first (filter #(and (sequential? %) (= tag (first %))) rest)))
          generic-params (node-of :genericParams)
          note-clause (node-of :noteClause)
          sections (mapv transform-node
                         (filter #(and (sequential? %) (= :featureSection (first %))) rest))]
      (doseq [section sections
              member (cons nil (:members section))]
        (when-let [msg (extension-restriction-error target section member)]
          (throw (ex-info msg (cond-> {:error msg}
                                (:dbg/line member) (assoc :line (:dbg/line member)
                                                          :column (:dbg/col member)))))))
      {:type :extension
       :target target
       :generic-params (when generic-params (transform-node generic-params))
       :note (when note-clause (transform-node note-clause))
       :body sections})))

(defn- handle-union-decl
  [[_ & parts]]
  ;; `enum union …` (the ENUM keyword is present) enriches the enumeration;
  ;; plain `union …` keeps the bare sum-type desugaring even when every variant
  ;; is payload-free — the enrichment is opt-in, never inferred.
  (let [enum? (= "enum" (token-text (first parts)))
        parts (if enum? (rest parts) parts)
        name (second parts)
        rest (drop 2 parts)
        generic-params-node (first (filter #(and (sequential? %)
                                                 (= :genericParams (first %)))
                                           rest))
        note-clause (first (filter #(and (sequential? %)
                                         (= :noteClause (first %)))
                                   rest))
        generic-params (when generic-params-node (transform-node generic-params-node))
        variant-nodes (filter #(and (sequential? %)
                                    (= :unionVariant (first %)))
                              rest)
        parent-name (token-text name)
        note (when note-clause (transform-node note-clause))]
    (if enum?
      (let [variant-names (mapv #(token-text (second %)) variant-nodes)]
        (when generic-params
          (let [msg (str "enum union " parent-name " cannot be generic: its members are "
                         "canonical constants, which need a concrete type. Use a plain "
                         "generic 'union' for a tagged sum type.")]
            (throw (ex-info msg {:error msg}))))
        (when-not (every? payload-free-variant? variant-nodes)
          (let [msg (str "enum union " parent-name " variants cannot carry a payload — an "
                         "enum is a set of tags. Drop 'enum' for a tagged sum type with "
                         "per-variant fields.")]
            (throw (ex-info msg {:error msg}))))
        (when-let [bad (some enum-reserved-member-names variant-names)]
          (let [msg (str "'" bad "' is a reserved member name in enum union " parent-name
                         " (the enrichment generates ordinal/compare/values). Rename the "
                         "variant.")]
            (throw (ex-info msg {:error msg}))))
        (let [variant-classes (vec (map-indexed
                                    (fn [i vn]
                                      (union-variant->class vn parent-name nil i))
                                    variant-nodes))]
          {:type :union
           :name parent-name
           ;; Variants first, parent last: the parent's member constants name
           ;; the variant classes, which must already be in scope.
           :classes (conj variant-classes (enum-parent-class parent-name
                                                             variant-names
                                                             note))}))
      (let [parent {:type :class
                    :name parent-name
                    :deferred? true
                    :sealed? true
                    :generic-params generic-params
                    :note note
                    :parents nil
                    :body []
                    :invariant nil}
            variant-classes (mapv #(union-variant->class % parent-name generic-params)
                                  variant-nodes)]
        {:type :union
         :name parent-name
         :classes (into [parent] variant-classes)}))))

(defn- handle-function-decl
  [node]
  (let [[_ _function-kw name & rest] node]
    (build-function-node name rest false (node-pos node))))

(defn- handle-lemma-decl
  "A lemma (docs/proposals/static-contracts.md, Lemmas): a free function
   with no result, marked :lemma? on the node and on its method, which a
   run never runs (nex.lemmas). `lemma` is a soft keyword: the grammar
   accepts any identifier before the name (see nexlang.g4), so the spelling
   is checked now."
  [node]
  (let [[_ lemma-kw name & rest] node
        kw (token-text lemma-kw)]
    (when-not (= kw "lemma")
      (throw (ex-info (str "Unexpected " (pr-str kw) " before " (pr-str (token-text name)))
                      {:error (str "Expected 'lemma' to declare a lemma, got '" kw "'. A lemma is "
                                   "written, for example, lemma positive(n: Integer) require ... "
                                   "do ... ensure ... end.")})))
    (-> (build-function-node name rest false (node-pos node))
        (assoc :lemma? true)
        (update-in [:class-def :body 0 :members 0] assoc :lemma? true))))

(defn- handle-declare-function-decl
  [node]
  (let [[_ _declare-kw _function-kw name & rest] node]
    (build-function-node name rest true (node-pos node))))

(defn- build-anonymous-function-node
  "The :anonymous-function node for the tokens after `fn` — or, for a local
   `function`, after its name: the two share everything from the generic
   parameters on.

   `fn (x) => e` is `fn (x) do result := e end`, with the expression kept as
   :expression-body: the type checker may take the result type from it, and
   when the result type is Void it makes `e` the body as a plain statement."
  [rest]
  (let [cleaned (remove #(#{"(" ")" "do" "end" ":" "=>"} %) rest)
        clause (fn [tag] (first (filter #(and (sequential? %)
                                              (= tag (first %)))
                                        cleaned)))
        generic-params (clause :genericParams)
        params (clause :paramList)
        return-type (clause :type)
        note-clause (clause :noteClause)
        require-clause (clause :requireClause)
        ensure-clause (clause :ensureClause)
        rescue-clause (clause :rescueClause)
        params-v (when params (transform-node params))
        return-type-v (when return-type (transform-node return-type))
        expression-clause (clause :expression)
        expression-body (when expression-clause (transform-node expression-clause))
        body (if expression-clause
               [(merge {:type :assign :target "result" :value expression-body
                        ;; errors speak of the `=>` expression, not `result`
                        :arrow-result true}
                       (select-keys expression-body [:dbg/line :dbg/col]))]
               (transform-node (clause :block)))
        class-name (generate-unique-fn-name)
        method-name (str "call" (count params-v))
        generic-params-v (when generic-params (transform-node generic-params))
        method-def {:type :method
                    :name method-name
                    :closure? true
                    :params params-v
                    :return-type return-type-v
                    :note (when note-clause (transform-node note-clause))
                    :require (when require-clause (transform-node require-clause))
                    :body body
                    :ensure (when ensure-clause (transform-node ensure-clause))
                    :rescue (when rescue-clause (transform-node rescue-clause))}
        class-def {:type :class
                   :name class-name
                   :generic-params generic-params-v
                   :note nil
                   :parents [{:parent "Function"}]
                   :body [{:type :feature-section
                           :visibility {:type :public}
                           :members [method-def]}]
                   :invariant nil}]
    (cond->
     {:type :anonymous-function
     :class-name class-name
     :generic-params generic-params-v
     :params params-v
     :return-type return-type-v
     :require (:require method-def)
     :body body
     :ensure (:ensure method-def)
     :rescue (:rescue method-def)
     :class-def class-def}
      expression-clause (assoc :expression-body expression-body))))

(defn- handle-anonymous-function
  [[_ _fn-kw & rest]]
  (build-anonymous-function-node rest))

(defn- handle-local-function-decl
  "A `function` inside a block is a closure bound to its name: the `let name :=
   fn ... end` it could have been written as."
  [[_ _function-kw name & rest :as node]]
  (let [fn-name (token-text name)]
    (when (some #(and (sequential? %) (= :variantClause (first %))) rest)
      (let [msg (str "Function '" fn-name "' is declared inside a block, and only a "
                     "top-level function, a method or a constructor may have a variant. "
                     "Declare it at the top level, or remove the variant.")
            {:keys [row column]} (node-pos node)]
        (throw (ex-info msg (cond-> {:error msg}
                              (integer? row) (assoc :line (inc row))
                              (integer? column) (assoc :column (inc column)))))))
    {:type :let
     :name fn-name
     :var-type nil
     :value (assoc-in (build-anonymous-function-node rest)
                      [:class-def :body 0 :members 0 :function-name] fn-name)}))

(defn- handle-inherit-clause
  [[_ _inherit-kw & entries]]
  (->> entries
       (filter #(and (sequential? %)
                     (= :inheritEntry (first %))))
       (mapv transform-node)))

(defn- handle-qualified-name
  [[_ & tokens]]
  ;; tokens: IDENTIFIER ('/' IDENTIFIER)* — drop the '/' separators and
  ;; join what's left with '.'. A single-segment (unqualified) name joins
  ;; to itself unchanged, so this is a no-op for every reference that
  ;; isn't actually qualified.
  (->> tokens
       (remove #(= "/" %))
       (str/join ".")))

(defn- canonical-type-name
  "`Integer64` is another spelling of `Integer` (which is already 64-bit); every
   type reference is rewritten to `Integer` here, so nothing downstream needs to
   know the alias exists."
  [name]
  (if (= name "Integer64") "Integer" name))

(defn- handle-type-name
  [[_ name]]
  (canonical-type-name (qualified-name-text name)))

(defn- handle-inherit-entry
  [[_ parent-name & rest]]
  (let [generic-args-node (first (filter #(and (sequential? %)
                                               (= :typeArgs (first %)))
                                         rest))
        parent (if (sequential? parent-name)
                 (transform-node parent-name)
                 (token-text parent-name))]
    (cond-> {:parent parent}
      generic-args-node (assoc :generic-args (transform-node generic-args-node)))))

(defn- handle-visibility-modifier
  [node]
  ;; Return the node as-is, will be processed by featureSection
  node)

(defn- handle-feature-section
  [[_ first-elem & remaining]]
  ;; Structure: (:featureSection <visibility-modifier>? "feature" member*)
  ;; Check if first element is a visibility modifier or feature keyword
  (let [has-visibility? (and (sequential? first-elem)
                             (= :visibilityModifier (first first-elem)))
        visibility (when has-visibility?
                     (let [modifier first-elem]
                       (when (= "private" (token-text (second modifier)))
                         {:type :private})))
        ;; If has visibility: remaining = ("feature" member1 member2...)
        ;; If no visibility: remaining = (member1 member2...), first-elem = "feature"
        ;; In either case, we need to skip the "feature" keyword
        members-list (if has-visibility?
                       (drop 1 remaining)  ; Skip "feature" keyword
                       remaining)]          ; Already past "feature"
    {:type :feature-section
     :visibility (or visibility {:type :public})
     :members (mapv transform-node members-list)}))

(defn- handle-feature-member
  [[_ member]]
  (transform-node member))

(defn- handle-constructor-section
  [[_ _constructors-kw & ctors]]
  {:type :constructors
   :constructors (mapv transform-node ctors)})

(defn- handle-field-decl
  [[_ & tokens :as node]]
  (let [once? (= "once" (token-text (first tokens)))
        tokens (if once? (rest tokens) tokens)
        name (first tokens)
        has-colon? (some #(= ":" %) tokens)
        eq-idx (first (keep-indexed (fn [i v] (when (= "=" v) i)) tokens))
        note-clause (first (filter #(and (sequential? %)
                                         (= :noteClause (first %)))
                                   tokens))]
    (if has-colon?
      (let [type-node (nth tokens 2)
            value-node (when eq-idx (nth tokens (inc eq-idx)))]
        ;; The grammar shares one rule between fields and typed constants, so
        ;; `once k: T = e` parses; the Definition (§3.7) allows `once` on fields only.
        (when (and once? value-node)
          (let [msg (str "Constant '" (token-text name) "' cannot be marked 'once'. "
                         "'once' is for fields assigned in a constructor; a constant "
                         "('" (token-text name) ": T = value') can never be assigned "
                         "anyway. Remove 'once'.")
                {:keys [row column]} (node-pos node)]
            (throw (ex-info msg (cond-> {:error msg}
                                  (integer? row) (assoc :line (inc row))
                                  (integer? column) (assoc :column (inc column)))))))
        {:type :field
         :name (token-text name)
         :field-type (transform-node type-node)
         :once? once?
         :constant? (boolean value-node)
         :value (when value-node (transform-node value-node))
         :note (when note-clause (transform-node note-clause))})
      (let [value-node (nth tokens 2)]
        {:type :field
         :name (token-text name)
         :field-type nil
         :once? false
         :constant? true
         :value (transform-node value-node)
         :note (when note-clause (transform-node note-clause))}))))

(defn- handle-constructor-decl
  [[_ name & rest]]
  (let [;; Filter out punctuation tokens
        cleaned (remove #(#{"(" ")" "do" "end"} %) rest)
        ;; Separate params, require, ensure, rescue, and block
        params (first (filter #(and (sequential? %)
                                    (= :paramList (first %)))
                              cleaned))
        require-clause (first (filter #(and (sequential? %)
                                            (= :requireClause (first %)))
                                      cleaned))
        ensure-clause (first (filter #(and (sequential? %)
                                           (= :ensureClause (first %)))
                                     cleaned))
        rescue-clause (first (filter #(and (sequential? %)
                                           (= :rescueClause (first %)))
                                     cleaned))
        block (first (filter #(and (sequential? %)
                                   (= :block (first %)))
                             cleaned))
        variant-clause (first (filter #(and (sequential? %)
                                            (= :variantClause (first %)))
                                      cleaned))]
    (cond-> {:type :constructor
             :name (token-text name)
             :params (when params (transform-node params))
             :require (when require-clause (transform-node require-clause))
             :body (transform-node block)
             :ensure (when ensure-clause (transform-node ensure-clause))
             :rescue (when rescue-clause (transform-node rescue-clause))}
      variant-clause (assoc :variant (transform-node variant-clause)))))

(defn- handle-method-decl
  [[_ name & rest]]
  (let [;; Filter out punctuation tokens
        cleaned (remove #(#{"(" ")" "do" "end" ":" "deferred"} %) rest)
        ;; Separate params, return type, note, require, ensure, rescue, and block
        params (first (filter #(and (sequential? %)
                                    (= :paramList (first %)))
                              cleaned))
        return-type (first (filter #(and (sequential? %)
                                         (= :type (first %)))
                                   cleaned))
        note-clause (first (filter #(and (sequential? %)
                                         (= :noteClause (first %)))
                                   cleaned))
        require-clause (first (filter #(and (sequential? %)
                                            (= :requireClause (first %)))
                                      cleaned))
        ensure-clause (first (filter #(and (sequential? %)
                                           (= :ensureClause (first %)))
                                     cleaned))
        rescue-clause (first (filter #(and (sequential? %)
                                           (= :rescueClause (first %)))
                                     cleaned))
        block (first (filter #(and (sequential? %)
                                   (= :block (first %)))
                             cleaned))
        alias-clause (first (filter #(and (sequential? %)
                                          (= :aliasClause (first %)))
                                    cleaned))
        variant-clause (first (filter #(and (sequential? %)
                                            (= :variantClause (first %)))
                                      cleaned))
        ;; A method is deferred when no body is present (body-less syntax)
        ;; or when the explicit 'deferred' keyword was used
        deferred? (or (nil? block) (some #(= "deferred" %) rest))]
    (cond->
    {:type :method
     :name (token-text name)
     :params (when params (transform-node params))
     :return-type (when return-type (transform-node return-type))
     :alias (when alias-clause (transform-node alias-clause))
     :note (when note-clause (transform-node note-clause))
     :require (when require-clause (transform-node require-clause))
     :body (when-not deferred? (transform-node block))
     :declaration-only? (boolean deferred?)
     :ensure (when ensure-clause (transform-node ensure-clause))
     :rescue (when rescue-clause (transform-node rescue-clause))}
      variant-clause (assoc :variant (transform-node variant-clause)))))

(defn- handle-param-list
  [[_ & params]]
  (->> params
       (remove #(= "," %))
       (mapv transform-node)
       (apply concat)  ; Flatten since each param can now return multiple entries
       (vec)))

(defn- handle-param
  [[_ & parts]]
  ;; Parts can be: name1 "," name2 ":" type
  ;; or just: name ":" type
  ;; or just: name1 "," name2 (no type — nil, not defaulted here. A bare
  ;; `nil` type is only meaningful on an `fn(...)` param, where the
  ;; typechecker/lowering infer it from the surrounding expected-type
  ;; context (a typed `let`, or the matching parameter of a call target);
  ;; every other param list (method/constructor/free-function) requires an
  ;; explicit type and the typechecker rejects a nil one outright. This
  ;; used to default to "Any" right here, silently — which is a different,
  ;; wrong thing for `fn`: it discarded the inference opportunity and
  ;; masked a missing type everywhere else with no error at all.)
  (let [;; Find type node (it's a sequential node)
        type-node (first (filter sequential? parts))
        ;; Everything before the colon is identifiers (filter out commas)
        identifiers (->> parts
                         (take-while #(not= ":" %))
                         (filter string?)
                         (remove #(= "," %)))
        param-type (when type-node (transform-node type-node))]
    ;; Return a vector of parameter maps, one for each identifier
    (mapv (fn [name]
            {:name (token-text name)
             :type param-type})
          identifiers)))

(defn- handle-generic-params
  [[_ _open-bracket & params]]
  ;; Filter out brackets and commas
  (let [param-nodes (filter #(and (sequential? %)
                                  (= :genericParam (first %)))
                            params)]
    (mapv transform-node param-nodes)))

(defn- handle-generic-param
  [[_ first-node & nodes]]
  ;; Structure: QMARK? param-name (ARROW constraint)?
  (let [[detachable? param-name tail]
        (if (= "?" first-node)
          [true (first nodes) (clojure.core/rest nodes)]
          [false first-node nodes])
        has-constraint? (some #(= "->" %) tail)
        constraint (when has-constraint?
                     ;; Get all elements after the arrow, filter for string identifiers
                     (let [after-arrow (drop-while #(not= "->" %) tail)]
                       (first (filter #(and (string? %)
                                            (not= "->" %))
                                      after-arrow))))]
    {:name (token-text param-name)
     :constraint constraint
     :detachable detachable?}))

(defn- handle-generic-args
  [[_ _open-bracket & args]]
  (let [arg-nodes (filter #(and (sequential? %) (= :genericArg (first %))) args)]
    (mapv transform-node arg-nodes)))

(defn- handle-generic-arg
  [[_ arg]]
  (if (sequential? arg)
    (transform-node arg)     ;; parameterized type like List[Integer]
    (canonical-type-name (token-text arg))))

;; simple identifier like Integer
(defn- handle-type
  [[_ first-node & rest]]
  (cond
    ;; detachable type: ?T
    (= "?" first-node)
    (let [inner (transform-node (first rest))]
      (if (map? inner)
        (assoc inner :detachable true)
        {:base-type inner :detachable true}))

    ;; function type with signature: Function(...): T
    (and (sequential? first-node) (= :functionType (first first-node)))
    (transform-node first-node)

    ;; regular named type, optionally parameterized
    :else
    (let [type-name first-node
          type-args-node (first (filter #(and (sequential? %)
                                              (= :typeArgs (first %)))
                                        rest))]
      (if type-args-node
        {:base-type (canonical-type-name (qualified-name-text type-name))
         :type-args (transform-node type-args-node)}
        (canonical-type-name (qualified-name-text type-name))))))

(defn- handle-function-type
  [[_ & tokens]]
  ;; tokens: "Function" optionally "(" functionTypeParams? ")" (":" type)?
  (let [has-sig? (some #(= "(" %) tokens)
        params-node (first (filter #(and (sequential? %) (= :functionTypeParams (first %))) tokens))
        return-type-node (first (filter #(and (sequential? %) (= :type (first %))) tokens))]
    (if has-sig?
      {:base-type "Function"
       :param-types (if params-node (transform-node params-node) [])
       :return-type (when return-type-node (transform-node return-type-node))}
      "Function")))

(defn- handle-function-type-params
  [[_ & tokens]]
  (->> tokens
       (remove #(= "," %))
       (filter #(and (sequential? %) (= :functionTypeParam (first %))))
       (mapv transform-node)))

(defn- handle-function-type-param
  [[_ & parts]]
  ;; Named: IDENTIFIER ":" type  →  {:name "a" :type "Integer"}
  ;; Positional: type             →  {:name nil :type "Integer"}
  (let [has-colon? (some #(= ":" %) parts)
        type-node (first (filter #(and (sequential? %) (= :type (first %))) parts))
        param-name (when has-colon? (first (filter string? parts)))]
    {:name param-name
     :type (when type-node (transform-node type-node))}))

(defn- handle-declare-type-decl
  [[_ _declare-kw _type-kw name & rest]]
  ;; `declare type X = Base` is a structural alias. `... where n: <expr>`
  ;; makes it a refinement type: still an alias to Base for type checking, but
  ;; the predicate is recorded so the refinement pass can inject narrowing
  ;; checks. (Base is kept as :type-expr, so aliasing/transparency is free.)
  ;;
  ;; An optional `genericParams` (`declare type Pair[T] = ...`) sits between
  ;; the name and `=`, so `type-node`/`where-clause` are found by tag rather
  ;; than position -- the fixed positional destructuring this replaced broke
  ;; the moment that optional piece was introduced.
  (let [generic-params-node (first (filter #(and (sequential? %) (= :genericParams (first %))) rest))
        type-node (first (filter #(and (sequential? %) (= :type (first %))) rest))
        where-clause (first (filter #(and (sequential? %) (= :whereClause (first %))) rest))
        base (cond-> {:type :type-alias
                      :name (token-text name)
                      :type-expr (transform-node type-node)}
               generic-params-node (assoc :generic-params (transform-node generic-params-node)))]
    (if where-clause
      (assoc base :refinement (transform-node where-clause))
      base)))

(defn- handle-where-clause
  [[_ where-kw binder _colon predicate]]
  ;; `where` is a soft keyword: the grammar accepts any identifier here (see
  ;; nexlang.g4), so the spelling is checked now. Anything else in this
  ;; position is a typo, and saying so beats a bare parse error.
  (let [kw (token-text where-kw)]
    (when-not (= kw "where")
      (throw (ex-info (str "Unexpected " (pr-str kw) " after a type")
                      {:error (str "Expected 'where' to start a refinement predicate, got '"
                                   kw "'. A refinement type is written, for example, "
                                   "declare type Quantity = Integer where n: n > 0.")})))
    {:binder (token-text binder) :predicate (transform-node predicate)}))

(defn- handle-type-args
  [[_ _open-bracket & args]]
  ;; Filter out brackets and commas, get type nodes
  (let [type-nodes (filter #(and (sequential? %)
                                 (= :type (first %)))
                           args)]
    (mapv transform-node type-nodes)))

(defn- handle-block
  [[_ & statements]]
  ;; Each raw `statement` node normally becomes exactly one final statement,
  ;; but one that the grammar glued to an unrelated next line (see
  ;; split-glued-statement) expands back into the two (or more) it should
  ;; have been -- hence mapcat rather than mapv. statement-position-node
  ;; runs last, over every element of the fully-split result: only here is
  ;; each one known to be genuinely terminal (see split-glued-statement's
  ;; docstring for why it can't apply this any earlier), the same
  ;; restoration handle-statement gives an ordinary, non-glued statement.
  (->> statements
       (mapcat #(split-glued-statement (transform-node %)))
       (mapv statement-position-node)))

(defn- handle-statement
  [[_ stmt]]
  ;; Calls in statement position arrive here through `expression`, because a
  ;; call alternative of `statement` can match a proper prefix and strand the
  ;; rest (see the note above `methodCall` in nexlang.g4). What that costs is
  ;; the statement shapes those alternatives used to build, which are restored
  ;; here.
  (statement-position-node (transform-node stmt)))

(defn- handle-scoped-block
  [[_ _do-kw & rest]]
  (let [cleaned (remove #(#{"do" "end"} %) rest)
        rescue-clause (first (filter #(and (sequential? %) (= :rescueClause (first %))) cleaned))
        block (first (filter #(and (sequential? %) (= :block (first %))) cleaned))]
    {:type :scoped-block
     :body (transform-node block)
     :rescue (when rescue-clause (transform-node rescue-clause))}))

(defn- handle-case-statement
  [[_ _case-kw expr _of-kw & rest]]
  ;; rest: caseClause+ ("else" statement)? "end"
  (let [tokens (vec rest)
        clauses (filterv #(and (sequential? %) (= :caseClause (first %))) tokens)
        ;; Check for else clause: "else" followed by a statement node
        has-else? (some #(= "else" %) tokens)
        else-stmt (when has-else?
                    (let [after-else (second (drop-while #(not= "else" %) tokens))]
                      (when (and (sequential? after-else) (not= "end" after-else))
                        (transform-node after-else))))]
    {:type :case
     :expr (transform-node expr)
     :clauses (mapv transform-node clauses)
     :else else-stmt}))

(defn- handle-match-statement
  [[_ _match-kw expr _of-kw & rest]]
  (let [tokens (vec rest)
        clause-nodes (filterv #(and (sequential? %) (= :matchClause (first %))) tokens)
        transformed (mapv transform-node clause-nodes)
        ;; A `_` clause is a catch-all; fold its body into `else`.
        wildcard (first (filter :wildcard? transformed))
        clauses (filterv #(not (:wildcard? %)) transformed)
        has-else? (some #(= "else" %) tokens)
        explicit-else (when has-else?
                        (let [after-else (drop-while #(not= "else" %) tokens)
                              block-node (second after-else)]
                          (when (and (sequential? block-node) (= :block (first block-node)))
                            (transform-node block-node))))]
    {:type :match
     :expr (transform-node expr)
     :clauses clauses
     :else (or explicit-else (when wildcard (:body wildcard)))}))

(defn- handle-pattern-type
  [[_ name-node & rest]]
  ;; A builtin type arrives as a bare token, a user type as a :typeName node.
  (let [type-args-node (first (filter #(and (sequential? %) (= :typeArgs (first %))) rest))]
    {:type-name (if (sequential? name-node)
                  (transform-node name-node)
                  (token-text name-node))
     :generic-args (when type-args-node (transform-node type-args-node))}))

(defn- handle-field-pattern
  [[_ & toks]]
  ;; `id`         -> bind field `id` to local `id`
  ;; `id as x`    -> bind field `id` to local `x`
  ;; `id: T`      -> require field `id` to be a `T`, binding it as `id`
  ;; `id: T(...)` -> require field `id` to be a `T`, matching the sub-patterns
  (let [field (token-text (first toks))
        node-of (fn [tag] (first (filter #(and (sequential? %) (= tag (first %))) toks)))
        ptype (node-of :patternType)
        lit (node-of :literal)]
    (cond
      ptype
      (let [{:keys [type-name generic-args]} (transform-node ptype)]
        {:kind :nested :field field :type type-name :generic-args generic-args
         :subpatterns (mapv transform-node
                            (filter #(and (sequential? %) (= :fieldPattern (first %))) toks))
         ;; `id: T` has no sub-patterns to reach the narrowed value through,
         ;; so it binds that value itself; `id: T(...)` binds through them.
         :bind (when-not (some #(= "(" %) toks) field)})

      ;; Literal field patterns were sugar for an equality guard, and the
      ;; sugar cost more than it saved: it gave `:` a second meaning, and it
      ;; did not bind the field it named, so `Ok(value: 10) then
      ;; print(value)` printed nil. Say what to write instead.
      lit
      (let [msg (str "Literal field patterns were removed: `" field ": <literal>`"
                     " no longer matches a value. Write the comparison as a guard —"
                     " `<Variant>(" field ") if " field " = <literal> then …` —"
                     " which is what this desugared to. In a field pattern `:` now"
                     " means only \"this field has this type\".")]
        (throw (ex-info msg {:error msg})))

      (some #(= "as" %) toks)
      {:kind :bind :field field :bind (token-text (last toks))}

      :else
      {:kind :bind :field field :bind field})))

(defn- substitute-guard-names
  "Rewrite NODE (a match clause's explicit `if` guard) so each name in SUBST
   (name -> expression) reads that expression instead. The names are the
   clause's :body-binds: bindings that depend on a pattern's narrowing
   `convert`, so they are only `let` at the head of the body, after the
   guard has run. The expressions they bind read nothing but the `convert`
   variables, which the guard's `and` chain already has in scope by the time
   the explicit guard (its last conjunct) is reached -- so the substituted
   guard sees the same values the body will. A closure parameter, or a `let`
   in a statement sequence, that reuses one of the names hides it from there
   on, as ordinary scoping would."
  [subst node]
  (letfn [(located [replacement original]
            ;; Keep the user's source position on the expression that
            ;; replaces their name, so an error still points at it.
            (merge replacement (select-keys original [:dbg/line :dbg/col])))
          (walk-seq [subst nodes]
            (loop [subst subst, [n & more :as nodes] nodes, out []]
              (if (empty? nodes)
                out
                (let [n' (walk subst n)
                      subst' (if (and (map? n) (= :let (:type n)))
                               (dissoc subst (:name n))
                               subst)]
                  (recur subst' more (conj out n'))))))
          (walk [subst n]
            (cond
              (empty? subst) n

              (vector? n) (walk-seq subst n)

              (seq? n) (seq (walk-seq subst n))

              (not (map? n)) n

              (and (= :identifier (:type n)) (contains? subst (:name n)))
              (located (subst (:name n)) n)

              ;; A paren-less, argument-less bare name can surface as a
              ;; target-less call; it names the binding all the same.
              (and (= :call (:type n)) (nil? (:target n)) (not (:has-parens n))
                   (empty? (:args n)) (contains? subst (:method n)))
              (located (subst (:method n)) n)

              (= :anonymous-function (:type n))
              (let [inner (apply dissoc subst (map :name (:params n)))]
                (into {} (map (fn [[k v]] [k (walk inner v)])) n))

              :else
              (into {}
                    (map (fn [[k v]]
                           (if (and (= :target k) (string? v) (contains? subst v))
                             ;; `r.length`: the receiver is held as a bare name.
                             [k (subst v)]
                             [k (walk subst v)])))
                    n)))]
    (walk subst node)))

(defn- handle-match-clause
  [[_ class-name & rest]]
  (let [tokens (vec rest)
        type-args-node (first (filter #(and (sequential? %) (= :typeArgs (first %))) tokens))
        generic-args (when type-args-node (transform-node type-args-node))
        field-patterns (mapv transform-node
                             (filter #(and (sequential? %) (= :fieldPattern (first %))) tokens))
        as-idx (first (keep-indexed (fn [i v] (when (= "as" v) i)) tokens))
        explicit-var (when as-idx (token-text (nth tokens (inc as-idx))))
        if-idx (first (keep-indexed (fn [i v] (when (= "if" v) i)) tokens))
        explicit-guard (when if-idx (transform-node (nth tokens (inc if-idx))))
        body-node (first (filter #(and (sequential? %) (= :statement (first %))) tokens))
        ;; A clause's body is exactly one `statement` (multi-statement arms
        ;; use `do ... end`), but downstream (typechecker/lower/interpreter)
        ;; expects `:body` as a seq of statements, same as the `bindings`
        ;; and `body-binds` it's concatenated with below.
        body [(transform-node body-node)]
        resolved-class-name (if (sequential? class-name)
                              (transform-node class-name)
                              (token-text class-name))]
    (if (and (= resolved-class-name "_") (empty? field-patterns))
      ;; Top-level wildcard: handled as `else` by :matchStatement.
      {:wildcard? true :body body}
      ;; A synthetic binder lets a clause read destructured fields even when it
      ;; does not bind the whole value with `as`. Field patterns desugar to
      ;; `:bindings` (direct binds, before the guard), `:guard` conjuncts
      ;; (literal equalities and nested `convert`s, ANDed with any explicit
      ;; `if`), and body-prepended binds for nested sub-fields.
      (let [var-name (or explicit-var (str "__match_" (swap! next-fn-id inc) "__"))
            {:keys [bindings guards body-binds]} (process-field-patterns var-name field-patterns)
            ;; The explicit guard runs before :body-binds are bound, so it
            ;; reads each of them through the expression it would bind.
            explicit-guard (when explicit-guard
                             (substitute-guard-names
                              (into {} (map (juxt :name :value)) body-binds)
                              explicit-guard))
            guard-parts (concat guards (when explicit-guard [explicit-guard]))
            guard (when (seq guard-parts)
                    (reduce (fn [a b] {:type :binary :operator "and" :left a :right b})
                            guard-parts))]
        {:class-name resolved-class-name
         :generic-args generic-args
         :var-name var-name
         :bindings bindings
         :guard guard
         ;; `:guard` above is what actually runs -- a field-type pattern's
         ;; narrowing `convert` is also how its binding gets its value, so
         ;; it must stay in there unconditionally, even when the checker
         ;; can prove it never fails. These two are for the checker's
         ;; exhaustiveness pass only, which needs to tell "may not fire"
         ;; (a real `if`, or a field-type pattern actually narrowing a
         ;; wider declared type) apart from "always fires, just also
         ;; narrows/binds a value" (see check-match/clause-may-not-fire?).
         :explicit-guard? (boolean explicit-guard)
         :field-type-checks (top-level-field-type-checks field-patterns)
         :has-nested-field-pattern? (has-nested-field-pattern? field-patterns)
         :body (into (vec body-binds) body)}))))

(defn- handle-select-statement
  [[_ _select-kw & rest]]
  (let [tokens (vec rest)
        clauses (filterv #(and (sequential? %) (= :selectClause (first %))) tokens)
        timeout-clause (first (filter #(and (sequential? %) (= :timeoutClause (first %))) tokens))
        has-else? (some #(= "else" %) tokens)
        else-block (when has-else?
                     (let [after-else (second (drop-while #(not= "else" %) tokens))]
                       (when (and (sequential? after-else) (= :block (first after-else)))
                         (transform-node after-else))))]
    {:type :select
     :clauses (mapv transform-node clauses)
     :timeout (when timeout-clause (transform-node timeout-clause))
     :else else-block}))

(defn- handle-select-clause
  [[_ _when-kw expr & rest]]
  (let [tokens (vec rest)
        alias (when (some #(= "as" %) tokens)
                (token-text (second (drop-while #(not= "as" %) tokens))))
        then-block (first (filter #(and (sequential? %) (= :block (first %))) tokens))]
    {:expr (transform-node expr)
     :alias alias
     :body (transform-node then-block)}))

(defn- handle-timeout-clause
  [[_ _timeout-kw duration _then-kw block]]
  {:duration (transform-node duration)
   :body (transform-node block)})

(defn- handle-case-clause
  [[_ & tokens]]
  ;; tokens: literal ("," literal)* "then" statement
  (let [parts (vec tokens)
        then-idx (first (keep-indexed (fn [i v] (when (= "then" v) i)) parts))
        literals (->> (subvec parts 0 then-idx)
                      (remove #(= "," %))
                      (mapv transform-node))
        body (transform-node (nth parts (inc then-idx)))]
    {:values literals
     :body body}))

(defn- handle-if-statement
  [[_ _if-kw & rest]]
  ;; rest: condition "then" block ("elseif" condition "then" block)* ("else" block)? "end"
  (let [tokens (vec rest)
        ;; First condition and then-block
        condition (nth tokens 0)
        ;; skip "then" at index 1
        then-block (nth tokens 2)
        ;; Remaining tokens after the first then-block, before "end"
        remaining (subvec tokens 3)
        ;; Parse elseif clauses and optional else
        [elseif-clauses else-block]
        (loop [toks remaining
               elseifs []]
          (cond
            ;; "end" - done
            (or (empty? toks) (= "end" (first toks)))
            [elseifs nil]
            ;; "elseif" condition "then" block
            (= "elseif" (first toks))
            (recur (subvec (vec toks) 4)
                   (conj elseifs {:condition (transform-node (nth toks 1))
                                  :then (transform-node (nth toks 3))}))
            ;; "else" block ["end"]
            (= "else" (first toks))
            [elseifs (transform-node (second toks))]
            ;; skip unexpected tokens
            :else
            (recur (rest toks) elseifs)))]
    {:type :if
     :condition (transform-node condition)
     :then (transform-node then-block)
     :elseif elseif-clauses
     :else else-block}))

;; A loop-level `rescue` (from/until, repeat, across all share this — they
;; all desugar to the same {:type :loop} shape below) is pure syntactic
;; sugar: no new AST node type, no new typechecker/interpreter/backend
;; logic anywhere. Desugars into a synthetic boolean "stop flag" folded
;; into `until`, plus a nested {:type :scoped-block} wrapping the user's
;; own body statements — both constructs every layer already fully
;; supports. Why this gives "terminate the whole loop unless retried",
;; not just "continue to the next iteration": if the rescue clause
;; completes WITHOUT calling `retry`, execution falls through to the
;; appended `<flag> := true`, then normal scoped-block completion, then
;; whatever sits after it in the loop's own :body (for repeat/across,
;; their bookkeeping statement — bumping the counter/cursor one final
;; time before exiting is harmless). The loop's `until` is re-evaluated
;; at the top of the next pass and is now true via the flag, so the loop
;; exits through the exact same path an ordinary until-true exit already
;; takes. A `retry` inside the rescue re-runs just the wrapped body
;; (never :init/:until/:invariant/:variant or repeat/across's own
;; bookkeeping) via :scoped-block's own pre-existing retry machinery,
;; unaffected by anything here.
(defn- rescue-wrap-loop
  "[INIT UNTIL BODY-STMTS] unchanged when RESCUE is nil. Otherwise wraps
   BODY-STMTS (the loop's own raw, user-written body — for repeat/across,
   this must be called BEFORE their own synthetic bookkeeping statement is
   conjoined/prepended, so a retry can never skip or double-run it) into a
   single rescue-bearing scoped-block, and threads a fresh stop flag through
   INIT/UNTIL."
  [init until body-stmts rescue]
  (if-not rescue
    [init until body-stmts]
    (let [flag-name (str "__loop_rescue_stop_" (swap! next-fn-id inc) "__")]
      [(conj (vec init) {:type :let :name flag-name
                         :value {:type :boolean :value false}})
       {:type :binary :operator "or" :left until
        :right {:type :identifier :name flag-name}}
       [{:type :scoped-block
         :body (vec body-stmts)
         :rescue (conj (vec rescue)
                       {:type :assign :target flag-name
                        :value {:type :boolean :value true}})}]])))

(defn- handle-loop-statement
  [[_ _from-kw init-block & rest]]
  (let [;; Filter out keywords
        cleaned (remove #(#{"until" "do" "end"} %) rest)
        ;; Find optional clauses
        invariant-clause (first (filter #(and (sequential? %)
                                              (= :invariantClause (first %)))
                                        cleaned))
        variant-clause (first (filter #(and (sequential? %)
                                            (= :variantClause (first %)))
                                      cleaned))
        ;; Find until condition, body, and rescue
        until-expr (first (filter #(and (sequential? %)
                                        (= :expression (first %)))
                                  cleaned))
        body-block (first (filter #(and (sequential? %)
                                        (= :block (first %)))
                                  cleaned))
        rescue-clause (first (filter #(and (sequential? %)
                                           (= :rescueClause (first %)))
                                     cleaned))
        [init' until' body'] (rescue-wrap-loop (transform-node init-block)
                                                (transform-node until-expr)
                                                (transform-node body-block)
                                                (when rescue-clause (transform-node rescue-clause)))]
    {:type :loop
     :init init'
     :invariant (when invariant-clause (transform-node invariant-clause))
     :variant (when variant-clause (transform-node variant-clause))
     :until until'
     :body body'}))

(defn- handle-repeat-statement
  [[_ _repeat-kw count-expr & rest]]
  (let [cleaned (remove #(#{"do" "end"} %) rest)
        invariant-clause (first (filter #(and (sequential? %) (= :invariantClause (first %))) cleaned))
        body-block (first (filter #(and (sequential? %) (= :block (first %))) cleaned))
        rescue-clause (first (filter #(and (sequential? %) (= :rescueClause (first %))) cleaned))
        counter-name "__repeat_i__"
        counter-id {:type :identifier :name counter-name}
        count-ast (transform-node count-expr)
        body-stmts (transform-node body-block)
        rescue (when rescue-clause (transform-node rescue-clause))
        [init' until' body'] (rescue-wrap-loop
                              [{:type :let :name counter-name :value {:type :integer :value 0 :text "0"}}]
                              ;; `>=`, not `=` (Definition C.2): the bound is
                              ;; re-read every pass, so a negative bound, or one
                              ;; the body lowers below the counter, must stop the
                              ;; loop rather than never being hit exactly.
                              {:type :binary :operator ">=" :left counter-id :right count-ast}
                              body-stmts
                              rescue)]
    {:type :loop
     :init init'
     :invariant (when invariant-clause (transform-node invariant-clause))
     :variant nil
     :until until'
     :body (conj (vec body')
                 {:type :assign
                  :target counter-name
                  :value {:type :binary
                          :operator "+"
                          :left counter-id
                          :right {:type :integer :value 1 :text "1"}}})}))

(defn- handle-after-clause
  [[_ after-kw seen-name]]
  ;; `after` is a soft keyword (see nexlang.g4): the grammar accepts any
  ;; identifier here, so the spelling is checked now.
  (let [kw (token-text after-kw)]
    (when-not (= kw "after")
      (let [msg (str "Expected 'after' or 'do' after `across ... as <name>`, got '" kw "'")]
        (throw (ex-info msg {:error msg}))))
    (token-text seen-name)))

(defn- across-seen
  "For `across ... after SEEN`: the statement that makes SEEN, a new empty
   array of what CURSOR-NAME gives, and the one that adds ALIAS to it once
   the body has finished with it. Both are :contract-only: SEEN can be used
   only in the invariant, so under `--skip-contracts` they are removed
   (nex.contracts/without-contract-only) and SEEN is not built."
  [seen cursor-name alias]
  [{:type :let
    :name seen
    :synthetic true
    :contract-only true
    :after-of cursor-name
    :value {:type :array-literal :elements [] :element-of cursor-name}}
   {:type :call
    :target seen
    :method "add"
    :args [{:type :identifier :name alias}]
    :has-parens true
    :synthetic true
    :contract-only true}])

(defn- handle-across-statement
  [[_ _across-kw collection-expr _as-kw alias-name & rest]]
  (let [cleaned (remove #(#{"do" "end"} %) rest)
        after-clause (first (filter #(and (sequential? %) (= :afterClause (first %))) cleaned))
        invariant-clause (first (filter #(and (sequential? %) (= :invariantClause (first %))) cleaned))
        body-block (first (filter #(and (sequential? %) (= :block (first %))) cleaned))
        rescue-clause (first (filter #(and (sequential? %) (= :rescueClause (first %))) cleaned))
        cursor-name (str "__across_c_" (swap! next-fn-id inc) "__")
        cursor-id {:type :identifier :name cursor-name}
        collection-ast (transform-node collection-expr)
        alias (token-text alias-name)
        seen (when after-clause (transform-node after-clause))
        _ (when (= seen alias)
            (let [msg (str "In `across ... as " alias " after " seen "`, the elements the loop "
                           "has finished with need a name other than the element's")]
              (throw (ex-info msg {:error msg}))))
        [make-seen add-seen] (when seen (across-seen seen cursor-name alias))
        ;; The element joins SEEN once the body has finished with it: inside
        ;; what a `rescue` guards, so a body that fails does not add it, and
        ;; a `retry` runs the body, and so the addition, again.
        body-stmts (cond-> (vec (transform-node body-block)) seen (conj add-seen))
        rescue (when rescue-clause (transform-node rescue-clause))
        [init' until' body'] (rescue-wrap-loop
                              (cond-> [{:type :let
                                        :name cursor-name
                                        :synthetic true
                                        :value {:type :call
                                                :target collection-ast
                                                :method "cursor"
                                                :args []
                                                ;; `cursor` is this desugaring's own invention. The flag
                                                ;; lets the typechecker report a failure in terms of the
                                                ;; `across` the programmer wrote (see check-target-call).
                                                :from-across true}}
                                       {:type :call
                                        :target cursor-name
                                        :method "start"
                                        :args []}]
                                seen (conj make-seen))
                              {:type :call
                               :target cursor-name
                               :method "at_end"
                               :args []}
                              body-stmts
                              rescue)]
    {:type :loop
     :init init'
     :invariant (when invariant-clause (transform-node invariant-clause))
     :variant nil
     :until until'
     :body (vec (concat
                 [{:type :let
                   :name alias
                   :synthetic true
                   :value {:type :call
                           :target cursor-name
                           :method "item"
                           :args []}}]
                 body'
                 [{:type :call
                   :target cursor-name
                   :method "next"
                   :args []}]))}))

(defn- handle-with-statement
  [[_ _with-kw target-string _do-kw body-block _end-kw]]
  (let [target (string-literal-value (token-text target-string))]
    {:type :with
     :target target
     :body (transform-node body-block)}))

(defn- handle-variant-clause
  [[_ _variant-kw expr]]
  (transform-node expr))

(defn- handle-require-clause
  [[_ _require-kw & assertions]]
  (mapv transform-node assertions))

(defn- handle-ensure-clause
  [[_ _ensure-kw & assertions]]
  (mapv transform-node assertions))

(defn- handle-rescue-clause
  [[_ _rescue-kw block]]
  (transform-node block))

(defn- handle-raise-statement
  [[_ _raise-kw expr]]
  {:type :raise :value (transform-node expr)})

(defn- handle-retry-statement
  [[_ _retry-kw]]
  {:type :retry})

(defn- handle-assert-statement
  [[_ _assert-kw & body]]
  ;; Two shapes share this rule (see nexlang.g4): one or more labelled
  ;; `assertion`s, or a single bare expression. Normalise both to the
  ;; assertion list the contract clauses already produce, leaving :label nil
  ;; for the bare form so backends can fall back to the source line.
  {:type :assert
   :assertions (if (and (= 1 (count body))
                        (not (and (sequential? (first body))
                                  (= :assertion (first (first body))))))
                 [{:label nil :condition (transform-node (first body))}]
                 (mapv transform-node body))})

(defn- handle-invariant-clause
  [[_ _invariant-kw & assertions]]
  (mapv transform-node assertions))

(defn- handle-note-clause
  [[_ _note-kw string-literal]]
  (string-literal-value (token-text string-literal)))

(defn- handle-alias-clause
  [[_ alias-kw string-literal]]
  ;; `alias` is a soft keyword: the grammar accepts any identifier here (see
  ;; nexlang.g4), so the spelling is checked now. Anything else in this
  ;; position is a typo, and saying so beats a bare parse error.
  (let [kw (token-text alias-kw)
        op (string-literal-value (token-text string-literal))]
    (when-not (= kw "alias")
      (throw (ex-info (str "Unexpected " (pr-str kw) " in a routine signature")
                      {:error (str "Expected 'alias' before an operator string, got '"
                                   kw "'. A routine binds itself to an operator with, "
                                   "for example, alias \"-\".")})))
    (when-not (aliasable-operators op)
      (throw (ex-info (str "Cannot alias " (pr-str op))
                      {:error (str "'" op "' is not an aliasable operator. "
                                   "Nex has a fixed operator set; a feature may be "
                                   "aliased to one of: "
                                   (str/join " " (sort aliasable-operators))
                                   ". New operator symbols cannot be invented.")})))
    op))

(defn- handle-assertion
  [[_ label _colon expr]]
  {:label (token-text label)
   :condition (transform-node expr)})

(defn- handle-assignment
  [[_ first-token & rest]]
  (if (= ":=" (first rest))
    ;; Simple assignment: IDENTIFIER := expression
    (let [[_assign expr] rest]
      {:type :assign
       :target (token-text first-token)
       :value (transform-node expr)})
    ;; Member assignment: target.field := expr
    ;; Tokens: primary "." IDENTIFIER ":=" expression
    (let [[_dot field-name _assign expr] rest
          object-expr (if (and (string? first-token)
                               (not= first-token "this"))
                        {:type :identifier
                         :name (token-text first-token)}
                        (transform-node first-token))]
      {:type :member-assign
       :object object-expr
       :field (token-text field-name)
       :value (transform-node expr)})))

(declare handle-local-var-decl*)

(defn- handle-local-var-decl
  [[_ _let name & rest]]
  ;; `let ghost x := e`: a ghost variable (nex.ghost). `ghost` is a soft
  ;; keyword: the first of two names after `let`.
  (if (and (seq rest) (not (#{":" ":="} (token-text (first rest)))))
    (let [word (token-text name)]
      (when (not= "ghost" word)
        (throw (ex-info (str "Unexpected " (pr-str word) " before " (pr-str (token-text (first rest))))
                        {:error (str "Expected 'ghost' between `let` and the name, got '" word
                                     "'. A ghost variable is written let ghost found_at := 0.")})))
      (assoc (handle-local-var-decl* (first rest) (next rest)) :ghost? true))
    (handle-local-var-decl* name rest)))

(defn- handle-local-var-decl*
  [name rest]
  ;; Handle optional type: "let x: Integer := 10" or "let x := 10"
  (let [has-type? (and (>= (count rest) 4)
                       (= ":" (first rest)))
        ;; Extract and transform type node if present
        var-type (when has-type?
                   (let [type-node (second rest)]
                     (if (sequential? type-node)
                      ;; Transform the type node (handles both simple and parameterized types)
                       (transform-node type-node)
                       type-node)))
        assign-idx (if has-type? 2 0)
        expr (nth rest (inc assign-idx))]
    {:type :let
     :name (token-text name)
     :var-type var-type
     :value (transform-node expr)}))

(defn- handle-argument-list
  [[_ & args]]
  (->> args
       (remove #(= "," %))
       (mapv transform-node)))

(defn- handle-method-call
  [[_ & rest]]
  (cond
    ;; Parameterless call without parentheses: IDENTIFIER
    (and (= 1 (count rest))
         (string? (first rest)))
    {:type :call
     :target nil
     :method (first rest)
     :args []
     :has-parens false}

    ;; Chained call: primary callChain
    :else
    (let [[primary-node call-chain] rest
          base (transform-node primary-node)
          parts (transform-node call-chain)]
      (desugar-safe-call
       (reduce (fn [acc part]
                 (case (:type part)
                   :member-access
                   (with-name-positions
                     (cond-> {:type :call
                              :target (call-target acc)
                              :method (:name part)
                              :args (:args part)}
                       (some? (:has-parens part))
                       (assoc :has-parens (:has-parens part))
                       (:safe? part)
                       (assoc :safe? true))
                     part acc)

                   :call-suffix
                   (cond
                     ;; Function call: f(...)
                     (and (map? acc) (= :identifier (:type acc)))
                     (with-name-positions
                       {:type :call
                        :target nil
                        :method (:name acc)
                        :args (:args part)
                        :has-parens true}
                       acc nil)

                     ;; Method call split as memberAccess + callSuffix: obj.m(...)
                     (and (map? acc)
                          (= :call (:type acc))
                          (some? (:method acc))
                          (not (:has-parens acc)))
                     (assoc acc
                            :args (:args part)
                            :has-parens true)

                     ;; Call on expression result: (expr)(...)
                     :else
                     {:type :call
                      :target acc
                      :method nil
                      :args (:args part)
                      :has-parens true})

                   acc))
               base
               parts)))))

(defn- handle-call-chain
  [[_ & parts]]
  (->> parts
       (filter sequential?)
       (map transform-node)))

(defn- handle-expression
  [[_ expr]]
  (transform-node expr))

;; Unary operators
(defn- handle-unary
  [[_ first-child & rest-children]]
  (cond
    (= first-child "-")
    (unary-minus-node (first rest-children))
    (= first-child "not")
    {:type :unary
     :operator "not"
     :expr (transform-node (first rest-children))}
    ;; `?<expr> as <name>` (object test): true iff <expr> is non-nil, in
    ;; which case <name> is bound to <expr>'s attached (non-detachable)
    ;; value for the guarded branch.
    (= first-child "?")
    {:type :attached-test
     :value (transform-node (first rest-children))
     :var-name (token-text (nth rest-children 2))}
    :else
    (transform-node first-child)))

(defn- handle-unary-minus
  [[_ _minus expr]]
  (unary-minus-node expr))

(defn- handle-unary-not
  [[_ _not expr]]
  {:type :unary
   :operator "not"
   :expr (transform-node expr)})

;; `?<expr> as <name>` (object test): true iff <expr> is non-nil, in which
;; case <name> is bound to <expr>'s attached (non-detachable) value for the
;; guarded branch. See tc/attached-test-guards and lower's mirror of it.
(defn- handle-attached-test
  [[_ _qmark value-node _as var-name]]
  {:type :attached-test
   :value (transform-node value-node)
   :var-name (token-text var-name)})

(defn- handle-postfix-expr
  [[_ postfix]]
  (transform-node postfix))

(declare identifier-type-constant)

(defn- handle-postfix
  [[_ primary-node & parts]]
  (let [base (transform-node primary-node)
        parts (->> parts
                   (filter sequential?)
                   (map transform-node))]
    ;; `line` tracks the start line of whatever was most recently folded into
    ;; `acc` -- each `part` already carries its own accurate :dbg/line (it
    ;; went through transform-node individually), so this is exact, unlike
    ;; trying to infer a position from unrelated content after the fact. Only
    ;; the `:else` call-suffix branch below (a phantom application) reads it,
    ;; to tell a real same-line curried call from two statements the grammar
    ;; glued across a newline -- see phantom-call-glue-point?.
    (first
     (reduce
      (fn [[acc line] part]
        [(case (:type part)
           :member-access
           (or
            (identifier-type-constant acc part)
            (desugar-safe-expression-call
            (with-name-positions
              (cond-> {:type :call
                       :target (call-target acc)
                       :method (:name part)
                       :args (:args part)}
                (some? (:has-parens part))
                (assoc :has-parens (:has-parens part))
                (:safe? part)
                (assoc :safe? true))
              part acc)))

           ;; `name[Integer]` (no call following, or a call-suffix part
           ;; still to come): stash the explicit type args on the
           ;; accumulator so the call-suffix branch below (or the final
           ;; bare-reference value, if no call follows) can carry them.
           :explicit-generic-args
           (if (map? acc)
             (assoc acc :explicit-generic-args (:args part))
             acc)

           :call-suffix
           (cond
             ;; Function call: f(...)
             (and (map? acc) (= :identifier (:type acc)))
             (with-name-positions
               (cond-> {:type :call
                        :target nil
                        :method (:name acc)
                        :args (:args part)
                        :has-parens true}
                 (:explicit-generic-args acc)
                 (assoc :explicit-generic-args (:explicit-generic-args acc)))
               acc nil)

             ;; Method call split as memberAccess + callSuffix: obj.m(...)
             (and (map? acc)
                  (= :call (:type acc))
                  (some? (:method acc))
                  (not (:has-parens acc)))
             (desugar-safe-expression-call
              (assoc acc
                     :args (:args part)
                     :has-parens true))

             ;; Call on expression result: (expr)(...) -- the one
             ;; legitimate use is a same-line curried call. The far more
             ;; common way to reach this shape is two unrelated statements
             ;; the grammar's greedy postfixPart* glued together across a
             ;; newline (`print(a)` then `(create Foo).bar(a)` on the next
             ;; line -- see nex-paren-continuation-parse-gotcha in dev
             ;; notes), so tag it with both this call-suffix's own line
             ;; (the true position of its `(`) and `line`, ACC's own most
             ;; recently known one, for split-glued-statement to tell the
             ;; two apart by afterwards.
             :else
             (cond-> {:type :call
                      :target acc
                      :method nil
                      :args (:args part)
                      :has-parens true}
               line (assoc :glue-target-line line)
               (:dbg/line part) (assoc :glue-paren-line (:dbg/line part))))

           acc)
         (or (:dbg/line part) line)])
      [base (:dbg/line base)]
      parts))))

(defn- handle-postfix-part
  [[_ part]]
  ;; A bare `genericArgs` postfix part (`name[Integer]`) is tagged distinctly
  ;; from handle-generic-args's own plain-vector return (shared with
  ;; createExpression, which extracts it from the raw node itself rather than
  ;; through this dispatch) so handle-postfix's reduce below can recognize it.
  (if (and (sequential? part) (= :genericArgs (first part)))
    {:type :explicit-generic-args :args (transform-node part)}
    (transform-node part)))

(defn- handle-member-access
  [[_ & children]]
  (let [safe? (boolean (some #(= "?" %) children))
        name (first (filter #(and (string? %)
                                  (not (#{"?" "." "(" ")"} %)))
                            children))
        rest (drop-while #(not= name %) children)
        has-parens (boolean (some #(= "(" %) rest))
        args-node (first (filter #(and (sequential? %)
                                       (= :argumentList (first %)))
                                 rest))]
    (cond-> {:type :member-access
             :name (token-text name)
             :has-parens has-parens
             :args (if args-node
                     (transform-node args-node)
                     [])}
      safe? (assoc :safe? true))))

(defn- handle-call-suffix
  [[_ & rest]]
  (let [args-node (first (filter #(and (sequential? %)
                                       (= :argumentList (first %)))
                                 rest))]
    {:type :call-suffix
     :args (if args-node
             (transform-node args-node)
             [])}))

(defn- handle-primary-expr
  [[_ primary]]
  (transform-node primary))

;; Literals
(defn- handle-integer-literal
  [[_ value]]
  (let [v (try (parse-integer-literal value)
               (catch NumberFormatException _
                 ;; The lexer admits any run of digits; the range is checked
                 ;; here (Definition 2.2), as for the fixed-width literals.
                 (throw (ex-info (str "Integer literal out of range "
                                      Long/MIN_VALUE ".." Long/MAX_VALUE ": " value)
                                 {:literal value}))))]
    {:type :integer
     :value v
     ;; Exact decimal string so the literal survives a JVM->JS AST transfer
     ;; without precision loss (see eval-node :integer, NUMERIC_TOWER.md).
     :value-str (str v)}))

(defn- handle-byte-literal
  [[_ value]]
  (let [text (subs value 0 (- (count value) 2))
        v (try (parse-integer-literal text)
               (catch NumberFormatException _ nil))]
    (when-not (and v (<= 0 v 255))
      (throw (ex-info (str "Byte literal out of range 0..255: " value)
                      {:literal value})))
    {:type :byte
     :value v}))

(defn- handle-sized-int-literal
  "A signed fixed-width literal such as 300i16. The walker accepts up to 2^(bits-1)
   so that `-32768i16` can be written: negative-constant folds the minus in, making it
   in range, and the typechecker rejects a positive 32768i16."
  [value node-type bits]
  (let [text (subs value 0 (- (count value) 3))
        limit (bit-shift-left 1 (dec bits))
        v (try (parse-integer-literal text)
               (catch NumberFormatException _ nil))]
    (when-not (and v (<= 0 v limit))
      (throw (ex-info (str "Integer" bits " literal out of range: " value)
                      {:literal value})))
    {:type node-type :value v}))

(defn- handle-int16-literal [[_ value]] (handle-sized-int-literal value :int16 16))
(defn- handle-int32-literal [[_ value]] (handle-sized-int-literal value :int32 32))

(defn- handle-real-literal
  [[_ value]]
  {:type :real
   :value (Double/parseDouble value)})

(def builtin-type-constants
  "Constants of built-in types, `Type.NAME`, folded to literals by the walker:
   each is the literal node it stands for. `Integer64` is not listed: it is
   rewritten to `Integer` first (canonical-type-name). `Real` has no `MIN`
   on purpose: the least finite Real is `-Real.MAX`, and a `MIN` would invite
   the host's meaning, the least positive value."
  {"Real"      {"PI"  {:type :real :value Math/PI}
                "E"   {:type :real :value Math/E}
                "MAX" {:type :real :value Double/MAX_VALUE}}
   "Integer"   {"MIN" {:type :integer :value Long/MIN_VALUE :value-str (str Long/MIN_VALUE)}
                "MAX" {:type :integer :value Long/MAX_VALUE :value-str (str Long/MAX_VALUE)}}
   "Integer32" {"MIN" {:type :int32 :value -2147483648}
                "MAX" {:type :int32 :value 2147483647}}
   "Integer16" {"MIN" {:type :int16 :value -32768}
                "MAX" {:type :int16 :value 32767}}
   "Byte"      {"MIN" {:type :byte :value 0}
                "MAX" {:type :byte :value 255}}})

(defn- builtin-type-constant-node
  "The literal node for the constant CONSTANT-NAME of the built-in type
   TYPE-NAME (as written, so `Integer64` too), raising if it has none."
  [type-name constant-name]
  (let [type-name' (canonical-type-name type-name)]
    (if-let [node (get-in builtin-type-constants [type-name' constant-name])]
      ;; :source keeps the spelling for the formatter and docgen.
      (assoc node :source (str type-name "." constant-name))
      (throw (ex-info (str type-name " has no constant " constant-name
                           " (it has " (str/join ", " (sort (keys (get builtin-type-constants type-name')))) ")")
                      {:type-name type-name :constant constant-name})))))

(defn- handle-builtin-type-constant
  [[_ type-name _dot constant-name]]
  (builtin-type-constant-node (token-text type-name) (token-text constant-name)))

(defn- identifier-type-constant
  "The literal node when ACC (the postfix chain so far) is the bare name of a
   built-in type spelled as an IDENTIFIER (`Byte`, `Integer16`, `Integer32`,
   `Integer64`) and PART reads one of its constants, `Byte.MAX`: no
   parentheses, no `?.`, and a name in upper case, as constants are written.
   nil otherwise, so `Byte.foo()` and the like stay ordinary calls."
  [acc part]
  (let [type-name (:name acc)]
    (when (and (map? acc)
               (= :identifier (:type acc))
               (contains? #{"Byte" "Integer16" "Integer32" "Integer64"} type-name)
               (not (:has-parens part))
               (not (:safe? part))
               (re-matches #"[A-Z][A-Z0-9_]*" (str (:name part))))
      (builtin-type-constant-node type-name (:name part)))))

(defn- handle-boolean-literal
  [[_ value]]
  {:type :boolean
   :value (= value "true")})

(defn- handle-nil-literal
  [[_ _value]]
  {:type :nil})

(defn- handle-char-literal
  [[_ value]]
  (let [v0 (subs value 1)
        is-code (re-matches #"\d+" v0)
        v (if is-code v0 (maybe-transform-special-char v0))]
    ;; The value is the character's code point (a Char is one, Definition
    ;; B.2), so a character outside the Basic Multilingual Plane fits.
    {:type :char
     :value (if is-code
              (let [cp (try (Long/parseLong v) (catch NumberFormatException _ Long/MAX_VALUE))]
                (when-not (<= 0 cp 0x10FFFF)
                  (throw (ex-info (str "Char literal out of range: " value
                                       " (a code point is at most 1114111)")
                                  {:literal value})))
                cp)
              (long (.codePointAt ^String v 0)))}))

(defn- handle-array-literal
  [[_ _open-bracket & elements]]
  ;; Filter out brackets and commas, get expression nodes
  (let [expr-nodes (filter #(and (sequential? %)
                                 (= :expression (first %)))
                           elements)]
    {:type :array-literal
     :elements (mapv transform-node expr-nodes)}))

(defn- handle-set-literal
  [[_ _open-brace & elements]]
  (let [expr-nodes (filter #(and (sequential? %)
                                 (= :expression (first %)))
                           elements)]
    {:type :set-literal
     :elements (mapv transform-node expr-nodes)}))

(defn- handle-map-literal
  [[_ _open-brace & entries]]
  ;; Filter out braces and commas, get mapEntry nodes
  (let [entry-nodes (filter #(and (sequential? %)
                                  (= :mapEntry (first %)))
                            entries)]
    {:type :map-literal
     :entries (mapv transform-node entry-nodes)}))

(defn- handle-map-entry
  [[_ key _colon value]]
  {:key (if (string? key)
         ;; String literal key (double- or single-quoted) or identifier key
          (if (string-literal-token? key)
            {:type :string :value (string-literal-value key)}
            {:type :string :value key})
          (transform-node key))
   :value (transform-node value)})

(defn- handle-literal
  [[_ lit]]
  (if (string? lit)
    ;; String literals (double- or single-quoted) reach here as token text
    (if (string-literal-token? lit)
      {:type :string
       :value (string-literal-value lit)}
      (transform-node lit))
    (transform-node lit)))

(defn- handle-primary
  [[_ & children]]
  (if (= 1 (count children))
    (let [child (first children)]
      (cond
        (= child "this") {:type :this}
        (= child "super") {:type :super}
        (and (string? child) (not (.startsWith child "\"")))
        ;; It's an identifier (not a string literal)
        {:type :identifier :name child}
        :else
        ;; Otherwise, transform normally
        (transform-node child)))
    ;; Handle parenthesized expressions
    (transform-node (second children))))

(defn- handle-create-expression
  [[_ _create-kw class-name & rest]]
  ;; Structure: "create" ClassName genericArgs? ("." ConstructorName "(" argumentList? ")")?
  (let [;; Extract generic args node if present
        generic-args-node (first (filter #(and (sequential? %) (= :genericArgs (first %))) rest))
        generic-args (when generic-args-node (transform-node generic-args-node))
        ;; Remove punctuation and genericArgs node
        cleaned (remove #(or (#{"." "(" ")"} %)
                             (and (sequential? %) (= :genericArgs (first %)))) rest)
        ;; Check if there's a constructor call
        has-constructor? (seq cleaned)
        constructor-name (when has-constructor? (first cleaned))
        ;; Find argument list if present
        args-node (first (filter #(and (sequential? %)
                                       (= :argumentList (first %)))
                                 rest))]
    {:type :create
     :class-name (qualified-name-text class-name)
     :generic-args generic-args
     :constructor (when has-constructor? constructor-name)
     :args (if args-node
             (transform-node args-node)
             [])}))

(defn- handle-convert-expression
  [[_ _convert-kw value-expr _to-kw var-name _colon type-expr]]
  {:type :convert
   :value (transform-node value-expr)
   :var-name (token-text var-name)
   :target-type (transform-node type-expr)})

(defn- handle-spawn-expression
  [[_ _spawn-kw & rest]]
  (let [cleaned (remove #(#{"do" "end"} %) rest)
        block (first (filter #(and (sequential? %) (= :block (first %))) cleaned))
        rescue-clause (first (filter #(and (sequential? %) (= :rescueClause (first %))) cleaned))
        body (transform-node block)]
    {:type :spawn
     ;; Spawn's body is single-shot, not iterative — no stop-flag/until
     ;; trick needed (unlike a loop's rescue above). A rescue clause just
     ;; wraps the whole original body in a nested scoped-block, reusing
     ;; :scoped-block's existing run-once/retry-re-runs-body/otherwise-
     ;; falls-through semantics unchanged — exactly what a spawn's rescue
     ;; should mean.
     :body (if rescue-clause
             [{:type :scoped-block :body body :rescue (transform-node rescue-clause)}]
             body)}))

(defn- handle-old-expression
  [[_ _old-kw expr]]
  {:type :old
   :expr (transform-node expr)})

(defn- handle-across-source
  "What an `across` goes through: an expression, or `lo |..| hi`, an
   :interval, the integers from lo to hi, which only an `across` can name."
  [[_ low _interval high]]
  (if high
    {:type :interval
     :low (transform-node low)
     :high (transform-node high)}
    (transform-node low)))

(defn- handle-across-expression
  "`across xs as x all P end` and `... some P end`. `all` and `some` are soft
   keywords (see nexlang.g4): the grammar accepts any identifier there, so
   the spelling is checked now."
  [[_ _across-kw source _as-kw alias-name quantifier-kw body _end-kw]]
  (let [q (token-text quantifier-kw)]
    (when-not (#{"all" "some"} q)
      (let [msg (str "Expected 'all' or 'some' after `across ... as " (token-text alias-name)
                     "` in an expression, got '" q "'")]
        (throw (ex-info msg {:error msg}))))
    {:type :quantifier
     :quantifier q
     :source (transform-node source)
     :name (token-text alias-name)
     :body (transform-node body)}))

(defn- handle-when-expression
  [[_ _when-kw condition _then-kw consequent _else-kw alternative _end-kw]]
  {:type :when
   :condition (transform-node condition)
   :consequent (transform-node consequent)
   :alternative (transform-node alternative)})

(def node-handlers
  {:program handle-program
   :internStmt handle-intern-stmt
   :importStmt handle-import-stmt
   :classDecl handle-class-decl
   :unionDecl handle-union-decl
   :extendDecl handle-extend-decl
   :functionDecl handle-local-function-decl
   :lemmaDecl handle-lemma-decl
   :declareFunctionDecl handle-declare-function-decl
   :anonymousFunction handle-anonymous-function
   :inheritClause handle-inherit-clause
   :qualifiedName handle-qualified-name
   :typeName handle-type-name
   :inheritEntry handle-inherit-entry
   :visibilityModifier handle-visibility-modifier
   :featureSection handle-feature-section
   :featureMember handle-feature-member
   :constructorSection handle-constructor-section
   :fieldDecl handle-field-decl
   :constructorDecl handle-constructor-decl
   :methodDecl handle-method-decl
   :paramList handle-param-list
   :param handle-param
   :genericParams handle-generic-params
   :genericParam handle-generic-param
   :genericArgs handle-generic-args
   :genericArg handle-generic-arg
   ;; simple identifier like Integer
   :type handle-type
   :functionType handle-function-type
   :functionTypeParams handle-function-type-params
   :functionTypeParam handle-function-type-param
   :declareTypeDecl handle-declare-type-decl
   :whereClause handle-where-clause
   :typeArgs handle-type-args
   :block handle-block
   :statement handle-statement
   :scopedBlock handle-scoped-block
   :caseStatement handle-case-statement
   :matchStatement handle-match-statement
   :patternType handle-pattern-type
   :fieldPattern handle-field-pattern
   :matchClause handle-match-clause
   :selectStatement handle-select-statement
   :selectClause handle-select-clause
   :timeoutClause handle-timeout-clause
   :caseClause handle-case-clause
   :ifStatement handle-if-statement
   :loopStatement handle-loop-statement
   :repeatStatement handle-repeat-statement
   :acrossStatement handle-across-statement
   :withStatement handle-with-statement
   :variantClause handle-variant-clause
   :requireClause handle-require-clause
   :ensureClause handle-ensure-clause
   :rescueClause handle-rescue-clause
   :raiseStatement handle-raise-statement
   :retryStatement handle-retry-statement
   :assertStatement handle-assert-statement
   :invariantClause handle-invariant-clause
   :noteClause handle-note-clause
   :aliasClause handle-alias-clause
   :afterClause handle-after-clause
   :assertion handle-assertion
   :assignment handle-assignment
   :localVarDecl handle-local-var-decl
   :argumentList handle-argument-list
   :methodCall handle-method-call
   :callChain handle-call-chain
   :expression handle-expression
   ;; Binary operators (using our reusable handler)
   :addition (make-binary-op-handler nil)
   :multiplication (make-binary-op-handler nil)
   :comparison (make-binary-op-handler nil)
   :equality (make-binary-op-handler nil)
   :logicalAnd (make-binary-op-handler "and")
   :logicalOr (make-binary-op-handler "or")
   :implication (make-binary-op-handler "implies")
   ;; Unary operators
   :unary handle-unary
   :unaryMinus handle-unary-minus
   :unaryNot handle-unary-not
   ;; `?<expr> as <name>` (object test): true iff <expr> is non-nil, in which
   ;; case <name> is bound to <expr>'s attached (non-detachable) value for the
   ;; guarded branch. See tc/attached-test-guards and lower's mirror of it.
   :attachedTest handle-attached-test
   :postfixExpr handle-postfix-expr
   :postfix handle-postfix
   :postfixPart handle-postfix-part
   :memberAccess handle-member-access
   :callSuffix handle-call-suffix
   :primaryExpr handle-primary-expr
   ;; Literals
   :integerLiteral handle-integer-literal
   :byteLiteral handle-byte-literal
   :int16Literal handle-int16-literal
   :int32Literal handle-int32-literal
   :realLiteral handle-real-literal
   :booleanLiteral handle-boolean-literal
   :nilLiteral handle-nil-literal
   :charLiteral handle-char-literal
   :arrayLiteral handle-array-literal
   :setLiteral handle-set-literal
   :mapLiteral handle-map-literal
   :mapEntry handle-map-entry
   :literal handle-literal
   :primary handle-primary
   :builtinTypeConstant handle-builtin-type-constant
   :createExpression handle-create-expression
   :convertExpression handle-convert-expression
   :spawnExpression handle-spawn-expression
   :oldExpression handle-old-expression
   :whenExpression handle-when-expression
   :acrossSource handle-across-source
   :acrossExpression handle-across-expression})

;;
;; Core transformation function (forward-declared above; the handler fns
;; and the node-handlers map call it, and it dispatches through that map)
;;

(defn transform-node
  "Main tree transformation dispatcher. Uses a data-driven approach
   with the node-handlers map for transformation."
  [node]
  (cond
    ;; Leaf nodes (strings, numbers, etc.)
    (not (sequential? node))
    node

    ;; Empty nodes
    (empty? node)
    nil

    ;; Dispatch based on node type
    :else
    (let [node-type (first node)
          handler (get node-handlers node-type)]
      (if handler
        (attach-debug-pos (handler node) node)
        (throw (ex-info (str "Unhandled node type: " node-type)
                        {:node-type node-type
                         :node node}))))))

;;
;; Public API
;;

(defn- result-declaration-kind
  "What NODE declares under the reserved name `result`, or nil."
  [node]
  (cond
    (and (= :let (:type node)) (= "result" (:name node)))
    (cond
      (:from-pattern (:value node)) "pattern binding"
      (:synthetic node) "loop variable"
      :else "local variable")

    (and (= :field (:type node)) (= "result" (:name node)))
    "field"

    (and (sequential? (:params node))
         (some #(and (map? %) (= "result" (:name %))) (:params node)))
    "parameter"

    (= "result" (:var-name node))
    "pattern binding"

    (and (= "result" (:alias node)) (contains? node :expr))
    "select binding"))

(defn- check-no-result-declarations!
  "`result` names the value a routine returns. Declaring anything else under
   that name hides it: the routine then silently returns the default, and the
   backends disagree on which binding an assignment updates."
  [ast]
  (letfn [(walk [node line]
            (cond
              (map? node)
              (let [line (or (:dbg/line node) line)]
                (when-let [kind (result-declaration-kind node)]
                  (let [msg (str (when line (str "Line " line ": "))
                                 "'result' is reserved for a routine's return value and"
                                 " cannot be declared as a " kind ". Choose another name.")]
                    (throw (ex-info msg {:error msg :line line}))))
                (doseq [v (vals node)] (walk v line)))

              (sequential? node)
              (doseq [v node] (walk v line))))]
    (walk ast nil)
    ast))

(defn- check-no-field-shadowing!
  "Parents declared in the same unit are resolved here; the type checker
   repeats the check with every class in scope."
  [ast]
  (when (and (map? ast) (seq (:classes ast)))
    (let [by-name (into {} (keep (fn [cd] (when (map? cd) [(:name cd) cd]))) (:classes ast))]
      (field-shadowing/check-classes! (:classes ast) by-name)))
  ast)

(defn walk-node
  "Transform an ANTLR parse tree into a clean AST.
   This is the main entry point for tree transformation."
  [parse-tree]
  (try
    (check-no-field-shadowing! (check-no-result-declarations! (transform-node parse-tree)))
    (catch Exception e
      (let [err-message (.getMessage e)]
        (throw (ex-info err-message
                        {:parse-tree parse-tree
                         :cause err-message}
                        e))))))
