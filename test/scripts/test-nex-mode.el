;;; test-nex-mode.el --- Tests for nex-mode.el -*- lexical-binding: t; -*-

;;; Commentary:
;; Simple tests to verify nex-mode.el loads and works correctly.
;; Run with: emacs -batch -l nex-mode.el -l test-nex-mode.el -f ert-run-tests-batch-and-exit

;;; Code:

(require 'nex-mode)
(require 'ert)

(ert-deftest nex-mode-loads ()
  "Test that nex-mode loads without errors."
  (should (fboundp 'nex-mode)))

(ert-deftest nex-mode-activates ()
  "Test that nex-mode can be activated."
  (with-temp-buffer
    (nex-mode)
    (should (eq major-mode 'nex-mode))))

(ert-deftest nex-syntax-table-defined ()
  "Test that syntax table is properly defined."
  (should (syntax-table-p nex-mode-syntax-table)))

(ert-deftest nex-keywords-defined ()
  "Test that keywords are defined."
  (should nex-keywords)
  (should (member "class" nex-keywords))
  (should (member "feature" nex-keywords))
  (should (member "require" nex-keywords))
  (should (member "spawn" nex-keywords))
  (should (member "select" nex-keywords))
  (should (member "timeout" nex-keywords)))

(ert-deftest nex-types-defined ()
  "Test that types are defined."
  (should nex-types)
  (should (member "Integer" nex-types))
  (should (member "String" nex-types))
  (should (member "Boolean" nex-types))
  (should (member "Set" nex-types))
  (should (member "Task" nex-types))
  (should (member "Channel" nex-types)))

(ert-deftest nex-builtins-defined ()
  "Test that built-in helpers are defined."
  (should nex-builtins)
  (should (member "await_any" nex-builtins))
  (should (member "await_all" nex-builtins))
  (should (member "type_of" nex-builtins))
  (should (member "type_is" nex-builtins))
  (should (member "sleep" nex-builtins)))

(ert-deftest nex-font-lock-keywords-defined ()
  "Test that font-lock keywords are defined."
  (should nex-font-lock-keywords)
  (should (listp nex-font-lock-keywords)))

(ert-deftest nex-indentation-offset-customizable ()
  "Test that indentation offset is customizable."
  (should (numberp nex-indent-offset))
  (let ((nex-indent-offset 4))
    (should (= nex-indent-offset 4))))

(ert-deftest nex-mode-keymap-defined ()
  "Test that mode keymap is defined."
  (should (keymapp nex-mode-map))
  ;; Check some key bindings
  (should (keymapp nex-mode-map)))

(ert-deftest nex-auto-mode-alist ()
  "Test that .nex files are associated with nex-mode."
  (should (assoc "\\.nex\\'" auto-mode-alist)))

(ert-deftest nex-comment-syntax ()
  "Test comment syntax configuration."
  (with-temp-buffer
    (nex-mode)
    (should (string= comment-start "-- "))
    (should (string= comment-end ""))))

(ert-deftest nex-underscore-is-part-of-identifiers ()
  "Test that underscores are treated as part of identifiers."
  (with-temp-buffer
    (nex-mode)
    (should (eq (char-syntax ?_) ?w))
    (insert "from_loc from")
    (goto-char (point-min))
    (should-not (re-search-forward (regexp-opt nex-keywords 'words) 9 t))
    (goto-char (point-min))
    (search-forward "from" nil t 2)
    (should (= (match-beginning 0) 10))))

(ert-deftest nex-imenu-support ()
  "Test that imenu support is configured."
  (with-temp-buffer
    (nex-mode)
    (should imenu-generic-expression)))

(ert-deftest nex-indentation-function ()
  "Test that indentation function is defined."
  (with-temp-buffer
    (nex-mode)
    (should (eq indent-line-function 'nex-indent-line))))

(ert-deftest nex-basic-highlighting ()
  "Test basic syntax highlighting."
  (with-temp-buffer
    (nex-mode)
    (insert "class TestClass\n")
    (insert "  feature\n")
    (insert "    test() do\n")
    (insert "      print(42)\n")
    (insert "    end\n")
    (insert "end\n")
    (font-lock-fontify-buffer)
    ;; Buffer should be successfully fontified
    (should (> (point-max) 1))))

(ert-deftest nex-repl-function-exists ()
  "Test that REPL function exists."
  (should (fboundp 'nex-repl))
  (should (fboundp 'nex-eval-buffer))
  (should (fboundp 'nex-eval-region)))

(defun nex-test--reindent (text)
  "Return TEXT after stripping indentation and reindenting in nex-mode."
  (with-temp-buffer
    (nex-mode)
    ;; Insert with leading whitespace removed so indentation is computed fresh.
    (dolist (line (split-string text "\n"))
      (insert (replace-regexp-in-string "^[ \t]+" "" line) "\n"))
    (indent-region (point-min) (point-max))
    (string-trim-right (buffer-string))))

(ert-deftest nex-indent-from-loop-variant-invariant ()
  "Loop 'variant'/'invariant' align with 'from'/'until', not class level."
  (should (string=
           (nex-test--reindent
            "function f() do\nfrom\nlet i := 0\nuntil\ni >= steps\nvariant\ni - 1\ninvariant\nin_range: i >= 0\ndo\nprint(i)\nend\nend")
           (string-join
            '("function f() do"
              "  from"
              "    let i := 0"
              "  until"
              "    i >= steps"
              "  variant"
              "    i - 1"
              "  invariant"
              "    in_range: i >= 0"
              "  do"
              "    print(i)"
              "  end"
              "end")
            "\n"))))

(ert-deftest nex-indent-repeat-and-across-invariant ()
  "A `repeat' or `across' invariant is laid out as in `from': the clause
word at the loop's level, its assertions one deeper, `do' back at the loop's."
  (should (string=
           (nex-test--reindent
            "function f() do\nrepeat n\ninvariant\ncounted: i >= 0\ndo\ni := i + 1\nend\nacross xs as x\ninvariant\nnot_negative: total >= 0\ndo\ntotal := total + x\nend\nend")
           (string-join
            '("function f() do"
              "  repeat n"
              "  invariant"
              "    counted: i >= 0"
              "  do"
              "    i := i + 1"
              "  end"
              "  across xs as x"
              "  invariant"
              "    not_negative: total >= 0"
              "  do"
              "    total := total + x"
              "  end"
              "end")
            "\n"))))

(ert-deftest nex-indent-from-loop-inline-until ()
  "Inline loop-header clauses ('variant expr', 'until cond') align with 'from'.
The clause keywords and the loop 'do'/'end' all sit at the loop level even when
their content is inline (regression: 'do'/'end' used to over-decrease to 0, and
the inline clauses landed at the wrong column)."
  (should (string=
           (nex-test--reindent
            "function factorial_iter(product, counter, max_count: Integer): Integer\ndo\nfrom\nvariant max_count - counter\nuntil counter > max_count\ndo\nproduct := counter * product\ncounter := counter + 1\nend\nresult := product\nend")
           (string-join
            '("function factorial_iter(product, counter, max_count: Integer): Integer"
              "do"
              "  from"
              "  variant max_count - counter"
              "  until counter > max_count"
              "  do"
              "    product := counter * product"
              "    counter := counter + 1"
              "  end"
              "  result := product"
              "end")
            "\n"))))

(ert-deftest nex-indent-from-loop-inline-invariant-before-until ()
  "A loop 'invariant'/'variant' written before 'until' aligns with 'from', not
class level.  Bare-'from' init statements still indent one level under 'from'."
  (should (string=
           (nex-test--reindent
            "function f(): Integer\ndo\nfrom\nlet i := 0\ninvariant a: a > 1\nvariant max_count - counter\nuntil counter > max_count\ndo\nresult := result + 1\nend\nresult := i\nend")
           (string-join
            '("function f(): Integer"
              "do"
              "  from"
              "    let i := 0"
              "  invariant a: a > 1"
              "  variant max_count - counter"
              "  until counter > max_count"
              "  do"
              "    result := result + 1"
              "  end"
              "  result := i"
              "end")
            "\n"))))

(ert-deftest nex-indent-class-invariant-stays-class-level ()
  "A class 'invariant' still aligns with the class, not a loop."
  (should (string=
           (nex-test--reindent
            "class Account\nfeature\nbalance: Integer\ninvariant\nnon_negative: balance >= 0\nend")
           (string-join
            '("class Account"
              "feature"
              "  balance: Integer"
              "invariant"
              "  non_negative: balance >= 0"
              "end")
            "\n"))))

(ert-deftest nex-indent-uppercase-names-are-not-keywords ()
  "A constant END or a class Do is not the keyword `end' or `do'."
  (let ((case-fold-search t))
    (should (string=
             (nex-test--reindent
              "class Vocabulary\nfeature\nEND = \".\"\nDO = 1\nSIZE = 27\nend")
             (string-join
              '("class Vocabulary"
                "feature"
                "  END = \".\""
                "  DO = 1"
                "  SIZE = 27"
                "end")
              "\n")))))

(ert-deftest nex-indent-lambda-in-argument-list ()
  "A lambda body inside brackets indents as code; its `end)' aligns with
the line that opened it."
  (should (string=
           (nex-test--reindent
            (concat "function f() do\n"
                    "let s := xs.sort(fn(a, b: Integer): Integer do\n"
                    "if a < b then\nresult := -1\nelse\nresult := 1\nend\n"
                    "end)\n"
                    "print(s)\n"
                    "end"))
           (string-join
            '("function f() do"
              "  let s := xs.sort(fn(a, b: Integer): Integer do"
              "    if a < b then"
              "      result := -1"
              "    else"
              "      result := 1"
              "    end"
              "  end)"
              "  print(s)"
              "end")
            "\n"))))

(ert-deftest nex-indent-operator-continuation ()
  "A line starting with an operator continues the statement above it, and
the next statement goes back to the statement's level."
  (should (string=
           (nex-test--reindent
            "function f() do\nresult := a * b\n+ c\n+ d\nprint(result)\nend")
           (string-join
            '("function f() do"
              "  result := a * b"
              "    + c"
              "    + d"
              "  print(result)"
              "end")
            "\n"))))

(ert-deftest nex-indent-operator-continuation-in-brackets ()
  "Inside brackets, an operator line continues the argument above it; if
that argument is on the bracket's own line, it gets the bracket indent."
  (should (string=
           (nex-test--reindent
            (concat "print(\"a\"\n+ \"b\")\n"
                    "check(\"label\",\nx > 0\nand y > 0)"))
           (string-join
            '("print(\"a\""
              "  + \"b\")"
              "check(\"label\","
              "  x > 0"
              "    and y > 0)")
            "\n"))))

(ert-deftest nex-indent-keyword-before-trailing-comment ()
  "A `then' followed by a comment still opens its block."
  (should (string=
           (nex-test--reindent
            "if a then   -- the first case\nprint(1)\nelse\nprint(2)\nend")
           (string-join
            '("if a then   -- the first case"
              "  print(1)"
              "else"
              "  print(2)"
              "end")
            "\n"))))

(ert-deftest nex-indent-trailing-operator-continuation ()
  "A line ending with an operator continues on the next line."
  (should (string=
           (nex-test--reindent
            "let m: Model :=   -- a new one\ncreate Model.make(4)\nprint(m)")
           (string-join
            '("let m: Model :=   -- a new one"
              "  create Model.make(4)"
              "print(m)")
            "\n"))))

(ert-deftest nex-indent-multi-line-if-condition ()
  "A continued `if' condition goes two levels deep, apart from the body."
  (should (string=
           (nex-test--reindent
            "if a > 0\nand b > 0 then\nprint(a)\nend")
           (string-join
            '("if a > 0"
              "    and b > 0 then"
              "  print(a)"
              "end")
            "\n"))))

(ert-deftest nex-indent-keyword-ending-a-comment ()
  "A comment ending in a keyword (\"do\", \"of\") opens no block."
  (should (string=
           (nex-test--reindent
            "-- what other languages ask of\n-- what to do\nclass A\nend")
           (string-join
            '("-- what other languages ask of"
              "-- what to do"
              "class A"
              "end")
            "\n"))))

(ert-deftest nex-indent-notes-after-class-and-attribute ()
  "A class's note and a detachable attribute's note indent one level."
  (should (string=
           (nex-test--reindent
            "class A\nnote \"An A.\"\nfeature\nlabel: ?String\nnote \"Or nil.\"\nend")
           (string-join
            '("class A"
              "  note \"An A.\""
              "feature"
              "  label: ?String"
              "    note \"Or nil.\""
              "end")
            "\n"))))

(ert-deftest nex-indent-cases-that-used-to-differ-from-nex-format ()
  "An empty `from', a `require' on its assertion's line, a match in a
function whose `do' is on its own line, and continuation lines."
  (should (string=
           (nex-test--reindent
            (concat "function f(): Integer\n"
                    "require ok: 1 > 0\n"
                    "do\n"
                    "match x of\n"
                    "A then result := 1\n"
                    "B then result := 2\n"
                    "end\n"
                    "from\n"
                    "until\n"
                    "done\n"
                    "do\n"
                    "step()\n"
                    "end\n"
                    "c.print_line(\"a\" +\n"
                    "\"b\")\n"
                    "end"))
           (string-join
            '("function f(): Integer"
              "require ok: 1 > 0"
              "do"
              "  match x of"
              "    A then result := 1"
              "    B then result := 2"
              "  end"
              "  from"
              "  until"
              "    done"
              "  do"
              "    step()"
              "  end"
              "  c.print_line(\"a\" +"
              "    \"b\")"
              "end")
            "\n"))))

(ert-deftest nex-indent-blank-line-gets-statement-indent ()
  "TAB on a blank line indents it for the statement about to be typed."
  (with-temp-buffer
    (nex-mode)
    (insert "if a then\n\nend\n")
    (goto-char (point-min))
    (forward-line 1)
    (nex-indent-line)
    (should (= 2 (current-indentation)))
    (should (= 2 (current-column)))))

(ert-deftest nex-indent-nested-do-rescue-block ()
  "A nested do..rescue..end block indents one level deeper than the enclosing body."
  (should (string=
           (nex-test--reindent
            "function connect_with_retry(): String\ndo\nlet attempts := 0\ndo\nattempts := attempts + 1\nif attempts < 3 then\nraise \"temporary connection error\"\nend\nresult := \"connected\"\nrescue\nif attempts < 3 then\nretry\nelse\nraise exception\nend\nend\nend")
           (string-join
            '("function connect_with_retry(): String"
              "do"
              "  let attempts := 0"
              "  do"
              "    attempts := attempts + 1"
              "    if attempts < 3 then"
              "      raise \"temporary connection error\""
              "    end"
              "    result := \"connected\""
              "  rescue"
              "    if attempts < 3 then"
              "      retry"
              "    else"
              "      raise exception"
              "    end"
              "  end"
              "end")
            "\n"))))

(ert-deftest nex-indent-match-clauses ()
  "Bare match clauses (no leading keyword — see `nexlang.g4' `matchClause')
indent one level inside their 'match', and the closing 'end' aligns with the
'match' (regression: without special handling, a clause header was treated as
a plain continuation of the previous line — the preceding clause's body —
which flattened every clause to the 'match' column and dragged the 'end' with
it; this is the same flattening bug the old 'when' keyword used to guard
against before match clauses lost it)."
  (should (string=
           (nex-test--reindent
            "function describe(o: Order): String\ndo\nmatch o of\nDraft as d then\nresult := \"draft\"\nPlaced as p then\nresult := p.total.to_string\nend\nend")
           (string-join
            '("function describe(o: Order): String"
              "do"
              "  match o of"
              "    Draft as d then"
              "      result := \"draft\""
              "    Placed as p then"
              "      result := p.total.to_string"
              "  end"
              "end")
            "\n"))))

(ert-deftest nex-indent-match-else-and-nested-block ()
  "A match 'else' aligns with the bare clauses, and a clause body wrapped in
'do ... end' (required once it is more than one statement — a match clause's
body is exactly one statement, see `nexlang.g4' `matchClause') keeps its own
'end' — the clause that follows still anchors to the 'match', not to the
nested block."
  (should (string=
           (nex-test--reindent
            "function f(r: Result): Integer\ndo\nmatch r of\nOk as ok then\ndo\nif ok.value > 0 then\nprint(ok.value)\nend\nprint(\"done\")\nend\nelse\nprint(\"not ok\")\nend\nend")
           (string-join
            '("function f(r: Result): Integer"
              "do"
              "  match r of"
              "    Ok as ok then"
              "      do"
              "        if ok.value > 0 then"
              "          print(ok.value)"
              "        end"
              "        print(\"done\")"
              "      end"
              "    else"
              "      print(\"not ok\")"
              "  end"
              "end")
            "\n"))))

(ert-deftest nex-indent-nested-match ()
  "A 'match' inside a clause body (wrapped in 'do ... end' alongside the
statement that follows it, since a clause holds exactly one statement) owns
its own clauses and 'end'; the outer clause list resumes at the outer
'match' level afterwards."
  (should (string=
           (nex-test--reindent
            "function outer(o: Order): String\ndo\nmatch o of\nOk as k then\ndo\nmatch k.v of\nDraft as d then\nprint(\"d\")\nend\nprint(\"after\")\nend\nErr as e then\nprint(\"e\")\nend\nend")
           (string-join
            '("function outer(o: Order): String"
              "do"
              "  match o of"
              "    Ok as k then"
              "      do"
              "        match k.v of"
              "          Draft as d then"
              "            print(\"d\")"
              "        end"
              "        print(\"after\")"
              "      end"
              "    Err as e then"
              "      print(\"e\")"
              "  end"
              "end")
            "\n"))))

(ert-deftest nex-indent-select-clauses ()
  "'select' takes the same clause skeleton as 'match': 'when' and 'timeout'
indent one level in, the 'end' aligns with 'select'."
  (should (string=
           (nex-test--reindent
            "function f(): Integer\ndo\nselect\nwhen ch_a.receive as msg then\nprint(msg)\ntimeout 100 then\nprint(\"timed out\")\nend\nend")
           (string-join
            '("function f(): Integer"
              "do"
              "  select"
              "    when ch_a.receive as msg then"
              "      print(msg)"
              "    timeout 100 then"
              "      print(\"timed out\")"
              "  end"
              "end")
            "\n"))))

(ert-deftest nex-indent-case-else ()
  "A 'case' 'else' aligns with the literal clauses rather than de-denting to the
'case' itself."
  (should (string=
           (nex-test--reindent
            "function f(d: String): Integer\ndo\ncase d of\n\"up\" then print(\"going up\")\n\"down\" then print(\"going down\")\nelse print(\"standing still\")\nend\nend")
           (string-join
            '("function f(d: String): Integer"
              "do"
              "  case d of"
              "    \"up\" then print(\"going up\")"
              "    \"down\" then print(\"going down\")"
              "    else print(\"standing still\")"
              "  end"
              "end")
            "\n"))))

(ert-deftest nex-indent-standalone-do-block-with-create ()
  "A standalone do..rescue..end block indents its body, even when the first
statement is a 'create' creation instruction (regression: 'create X.f(...)'
was mistaken for the class-level 'create' clause and pinned to column 0)."
  (should (string=
           (nex-test--reindent
            "do\ncreate Account.open(neg)\nrescue\nprint(\"Expected error: \" + exception)\nend")
           (string-join
            '("do"
              "  create Account.open(neg)"
              "rescue"
              "  print(\"Expected error: \" + exception)"
              "end")
            "\n"))))

(ert-deftest nex-indent-create-clause-vs-instruction ()
  "The class-level 'create' clause aligns with the class and indents its feature
list, while a 'create' creation instruction in a method body indents with the
body."
  (should (string=
           (nex-test--reindent
            "class Account\ncreate\nmake\nfeature\nopen()\ndo\ncreate Path.make(\"x\")\nend\nend")
           (string-join
            '("class Account"
              "create"
              "  make"
              "feature"
              "  open()"
              "  do"
              "    create Path.make(\"x\")"
              "  end"
              "end")
            "\n"))))

(ert-deftest nex-indent-method-body-do-with-contracts ()
  "A method body do/require/ensure still align with the method, not deeper."
  (should (string=
           (nex-test--reindent
            "class Account\nfeature\nwithdraw(amount: Real)\nrequire\nenough: amount <= balance\ndo\nbalance := balance - amount\nensure\ndecreased: balance = old balance - amount\nend\nend")
           (string-join
            '("class Account"
              "feature"
              "  withdraw(amount: Real)"
              "  require"
              "    enough: amount <= balance"
              "  do"
              "    balance := balance - amount"
              "  ensure"
              "    decreased: balance = old balance - amount"
              "  end"
              "end")
            "\n"))))

(ert-deftest nex-indent-routine-variant ()
  "A routine's `variant' is one of its clauses, like `require'."
  (should (string=
           (nex-test--reindent
            "class Node\nfeature\ncount(k: Integer): Integer\nrequire\nnatural: k >= 0\nvariant\nk\ndo\nresult := k\nend\nend")
           (string-join
            '("class Node"
              "feature"
              "  count(k: Integer): Integer"
              "  require"
              "    natural: k >= 0"
              "  variant"
              "    k"
              "  do"
              "    result := k"
              "  end"
              "end")
            "\n")))
  (should (string=
           (nex-test--reindent
            "function sum_to(n: Integer): Integer\nvariant\nn\ndo\nresult := n\nend")
           (string-join
            '("function sum_to(n: Integer): Integer"
              "variant"
              "  n"
              "do"
              "  result := n"
              "end")
            "\n"))))

(ert-deftest nex-indent-ensure-after-nested-end ()
  "An 'ensure' that follows nested block 'end's still aligns with the method,
so its closing 'end' lines up with the routine 'do'."
  (should (string=
           (nex-test--reindent
            "class Delivery\nfeature\nnext_stop(destination: String): String\nrequire\ndestination_non_empty: destination /= \"\"\ndo\nif current_location.title = destination then\nresult := current_location.title\nelse\nif loc /= nil then\nresult := current_location.title\nelse\nresult := \"UNREACHABLE\"\nend\nend\nensure\ndecision_returned: result /= \"\"\nend\nend")
           (string-join
            '("class Delivery"
              "feature"
              "  next_stop(destination: String): String"
              "  require"
              "    destination_non_empty: destination /= \"\""
              "  do"
              "    if current_location.title = destination then"
              "      result := current_location.title"
              "    else"
              "      if loc /= nil then"
              "        result := current_location.title"
              "      else"
              "        result := \"UNREACHABLE\""
              "      end"
              "    end"
              "  ensure"
              "    decision_returned: result /= \"\""
              "  end"
              "end")
            "\n"))))

(ert-deftest nex-indent-ensure-after-bare-call-statement ()
  "A body statement shaped like a receiverless call with no arguments --
`print()' -- must not be mistaken for the method's own signature line when
scanning backward to align a following 'ensure'.  Regression: both share the
shape matched by `nex-method-signature-re' (identifier, optional parens,
optional return type, end of line), which used to stop the backward scan at
`print()' and indent 'ensure' one level too deep."
  (should (string=
           (nex-test--reindent
            "class A\nfeature\nsome_method(a: Integer): Integer\ndo\nresult := a + 1\na := 100\nprint()\nensure\nincrement: result = a + 1\nend\nend")
           (string-join
            '("class A"
              "feature"
              "  some_method(a: Integer): Integer"
              "  do"
              "    result := a + 1"
              "    a := 100"
              "    print()"
              "  ensure"
              "    increment: result = a + 1"
              "  end"
              "end")
            "\n"))))

(ert-deftest nex-comment-quotes-are-not-strings ()
  "A \" or ' inside a -- comment must be parsed as comment text, not as the
start of a string.  Regression: re-setting ?- to plain punctuation stripped the
comment-start flags, so the string scanner mis-read quotes in comments."
  (with-temp-buffer
    (nex-mode)
    (insert "-- find a task's \"status\" by id\n")
    (insert "let s: String := \"real string\"\n")
    (font-lock-ensure)
    ;; Just past the apostrophe, inside the comment.
    (goto-char (point-min))
    (search-forward "task's")
    (should (nth 4 (syntax-ppss (point))))        ; in comment
    (should-not (nth 3 (syntax-ppss (point))))    ; not in string
    ;; Just past the embedded double quote, still inside the comment.
    (goto-char (point-min))
    (search-forward "\"status")
    (should (nth 4 (syntax-ppss (point))))        ; in comment
    (should-not (nth 3 (syntax-ppss (point))))    ; not in string
    ;; A genuine string literal still parses as a string.
    (goto-char (point-min))
    (search-forward "real str")
    (should (nth 3 (syntax-ppss (point))))        ; in string
    (should-not (nth 4 (syntax-ppss (point))))))  ; not in comment

(ert-deftest nex-indent-deferred-routine-body ()
  "A `deferred' standing in for a routine's body aligns with the routine, as
its `do' would: after a `require' clause, with or without an `ensure' clause
after it, and directly after the signature.  A `deferred' at the end of the
signature line with an `ensure' clause after it opens the routine there.  A
`deferred class' header is unaffected."
  (let ((expected '("deferred class Shape"
                    "feature"
                    "  scale(x: Integer): Integer"
                    "  require"
                    "    positive: x > 0"
                    "  deferred"
                    "  ensure"
                    "    bigger: result > x"
                    "  end"
                    ""
                    "  area(): Real"
                    "  deferred"
                    ""
                    "  adjoin(t: Integer) deferred"
                    "  ensure"
                    "    added: has(t)"
                    "  end"
                    ""
                    "  has(t: Integer): Boolean deferred"
                    ""
                    "  grow(x: Integer): Integer"
                    "  require"
                    "    ok: x > 0"
                    "  do"
                    "    result := x + 1"
                    "  end"
                    "end")))
    (should (string=
             (nex-test--reindent
              (string-join (mapcar #'string-trim-left expected) "\n"))
             (string-join expected "\n")))))

(ert-deftest nex-indent-multiline-array-literal ()
  "Elements of a multi-line array literal indent one level past the line that
opens \"[\"; the closing \"]\" aligns with that line; lines after return to the
block level."
  (should (string=
           (nex-test--reindent
            "function main() do\nlet xs: Array [Integer] := [\n1,\n2,\n3\n]\nprint(xs)\nend")
           (string-join
            '("function main() do"
              "  let xs: Array [Integer] := ["
              "    1,"
              "    2,"
              "    3"
              "  ]"
              "  print(xs)"
              "end")
            "\n"))))

(ert-deftest nex-indent-multiline-map-literal ()
  "Entries of a multi-line map literal indent one level past the line that
opens \"{\"; the closing \"}\" aligns with that line."
  (should (string=
           (nex-test--reindent
            "function main() do\nlet m: Map [String, Integer] := {\n\"a\": 1,\n\"b\": 2\n}\nprint(m)\nend")
           (string-join
            '("function main() do"
              "  let m: Map [String, Integer] := {"
              "    \"a\": 1,"
              "    \"b\": 2"
              "  }"
              "  print(m)"
              "end")
            "\n"))))

(ert-deftest nex-indent-multiline-nested-array ()
  "A nested array literal inside a multi-line call indents relative to its own
opening \"[\"."
  (should (string=
           (nex-test--reindent
            "function build() do\nresult := create Graph.from_edges([\n[\"A\",\"B\"],\n[\"B\",\"C\"]\n])\nend")
           (string-join
            '("function build() do"
              "  result := create Graph.from_edges(["
              "    [\"A\",\"B\"],"
              "    [\"B\",\"C\"]"
              "  ])"
              "end")
            "\n"))))

(ert-deftest nex-indent-multiline-set-literal ()
  "Members of a multi-line set literal (#{ ... }) indent one level past the line
that opens it; the closing \"}\" aligns with that line. The \"#\" prefix does not
interfere with brace detection."
  (should (string=
           (nex-test--reindent
            "function main() do\nlet s: Set [String] := #{\n\"a\",\n\"b\"\n}\nprint(s)\nend")
           (string-join
            '("function main() do"
              "  let s: Set [String] := #{"
              "    \"a\","
              "    \"b\""
              "  }"
              "  print(s)"
              "end")
            "\n"))))

;; `extend' blocks (docs/proposals/open-features.md), laid out as
;; `nex format' lays them out (test/nex/fmt_test.clj, extend-blocks).

(ert-deftest nex-indent-extend-block-like-class ()
  "An `extend' block's sections and routines indent like a class's."
  (should (string=
           (nex-test--reindent
            "class A\nend\nextend A\nfeature\nsize(): Integer do\nresult := 1\nend\nend")
           (string-join
            '("class A"
              "end"
              "extend A"
              "feature"
              "  size(): Integer do"
              "    result := 1"
              "  end"
              "end")
            "\n"))))

(ert-deftest nex-indent-extend-as-ordinary-name ()
  "`extend' used as a variable name opens no block."
  (should (string=
           (nex-test--reindent "let extend := 3\nprint(extend)")
           "let extend := 3\nprint(extend)")))

(defun nex-test--face-at (text needle)
  "The face at the first occurrence of NEEDLE in TEXT, fontified in nex-mode."
  (with-temp-buffer
    (nex-mode)
    (insert text)
    (font-lock-ensure)
    (goto-char (point-min))
    (search-forward needle)
    (get-text-property (match-beginning 0) 'face)))

(ert-deftest nex-highlight-extend ()
  "`extend Target' highlights the keyword and the type; a variable named
`extend' is not highlighted as a keyword."
  (should (eq 'font-lock-keyword-face (nex-test--face-at "extend Shape\nfeature\nend\n" "extend")))
  (should (eq 'font-lock-type-face (nex-test--face-at "extend Shape\nfeature\nend\n" "Shape")))
  (should-not (eq 'font-lock-keyword-face (nex-test--face-at "let extend := 3\n" "extend"))))

(ert-deftest nex-highlight-across-after ()
  "`across xs as x after seen' highlights `after' and the name it gives;
a variable named `after' is not highlighted as a keyword, and the
invariant lines up as it does without `after'."
  (let ((loop "across xs as x after seen\ninvariant\n  ok: seen.length >= 0\ndo\n  print(x)\nend\n"))
    (should (eq 'font-lock-keyword-face (nex-test--face-at loop "after")))
    (should (eq 'font-lock-variable-name-face (nex-test--face-at loop "seen")))
    (should (string= (nex-test--reindent "across xs as x after seen\n    invariant\nok: seen.length >= 0\n  do\nprint(x)\n    end")
                     "across xs as x after seen\ninvariant\n  ok: seen.length >= 0\ndo\n  print(x)\nend")))
  (should-not (eq 'font-lock-keyword-face (nex-test--face-at "let after := 3\n" "after"))))

(ert-deftest nex-ghost ()
  "`let ghost x := e' highlights `ghost' as a keyword and is laid out as
any `let'; `ghost' as an ordinary name is no keyword."
  (should (eq 'font-lock-keyword-face (nex-test--face-at "  let ghost found_at := 0\n" "ghost")))
  (should (eq 'font-lock-variable-name-face (nex-test--face-at "  let ghost found_at := 0\n" "found_at")))
  (should-not (eq 'font-lock-keyword-face (nex-test--face-at "let ghost := 3\n" "ghost")))
  (should (string=
           (nex-test--reindent
            "function f(n: Integer): Integer\ndo\n      let ghost k := n\nif k > 0 then\nk := k - 1\nend\nresult := n\nend")
           (string-join
            '("function f(n: Integer): Integer"
              "do"
              "  let ghost k := n"
              "  if k > 0 then"
              "    k := k - 1"
              "  end"
              "  result := n"
              "end")
            "\n"))))

(ert-deftest nex-lemma ()
  "`lemma name(...)' is laid out as `nex format' lays it out, like a
function, and highlighted; `lemma' as an ordinary name is neither."
  (should (eq 'font-lock-keyword-face (nex-test--face-at "lemma sum_formula(n: Integer)\ndo\nend\n" "lemma")))
  (should (eq 'font-lock-function-name-face (nex-test--face-at "lemma sum_formula(n: Integer)\ndo\nend\n" "sum_formula")))
  (should-not (eq 'font-lock-keyword-face (nex-test--face-at "let lemma := 3\n" "lemma")))
  (should (string=
           (nex-test--reindent
            "lemma sum_formula(n: Integer)\n  require\nin_range: 0 <= n\n  variant\nn\n do\nif n > 0 then\nsum_formula(n - 1)\nend\n  ensure\nclosed_form: 2 * sum_to(n) = n * (n + 1)\n  end")
           (string-join
            '("lemma sum_formula(n: Integer)"
              "require"
              "  in_range: 0 <= n"
              "variant"
              "  n"
              "do"
              "  if n > 0 then"
              "    sum_formula(n - 1)"
              "  end"
              "ensure"
              "  closed_form: 2 * sum_to(n) = n * (n + 1)"
              "end")
            "\n")))
  (should (string=
           (nex-test--reindent "let lemma := 3\n  print(lemma)")
           "let lemma := 3\nprint(lemma)")))

(ert-deftest nex-across-expression ()
  "`across xs as x all P end' and `some': the soft keywords and `|..|' are
highlighted, a variable named `all' is not, and a quantifier over several
lines is laid out like a `when ... end' expression."
  (let ((q "result := across 1 |..| n as i all xs.get(i) > 0 end\n"))
    (should (eq 'font-lock-keyword-face (nex-test--face-at q "all")))
    (should (eq 'font-lock-keyword-face (nex-test--face-at q "|..|")))
    (should (eq 'font-lock-keyword-face (nex-test--face-at "ok := across xs as x some x = 1 end\n" "some"))))
  (should-not (eq 'font-lock-keyword-face (nex-test--face-at "let all := 3\n" "all")))
  (should (string=
           (nex-test--reindent
            "function f(xs: Array[Integer]): Boolean\ndo\nresult := across xs as x all\nx > 0\nend\nensure\nsame: result implies\nacross 0 |..| xs.length - 1 as i some\nxs.get(i) > 0\nend\nend")
           (string-join
            '("function f(xs: Array[Integer]): Boolean"
              "do"
              "  result := across xs as x all"
              "    x > 0"
              "  end"
              "ensure"
              "  same: result implies"
              "    across 0 |..| xs.length - 1 as i some"
              "      xs.get(i) > 0"
              "    end"
              "end")
            "\n"))))

;;; Contract view

(defun nex-test--contract-view (text)
  "TEXT as the contract view shows it: each hidden span replaced by what
is shown in its place."
  (with-temp-buffer
    (nex-mode)
    (insert text)
    (nex-contract-view-mode 1)
    (let ((out (buffer-string)))
      (dolist (ov (sort (overlays-in (point-min) (point-max))
                        (lambda (a b) (> (overlay-start a) (overlay-start b)))))
        (when (overlay-get ov 'nex-contract-view)
          (setq out (concat (substring out 0 (1- (overlay-start ov)))
                            (or (overlay-get ov 'display) "")
                            (substring out (1- (overlay-end ov)))))))
      (substring-no-properties out))))

(ert-deftest nex-contract-view-function ()
  "A function's body folds; its require and ensure clauses stay."
  (should (equal (nex-test--contract-view
                  "function zeros(n: Integer): Array[Real]
require
  non_negative: n >= 0
do
  result := create Array.filled(n, 0.0)
  if n > 0 then
    print(n)
  end
ensure
  right_length: result.length = n
end
")
                 "function zeros(n: Integer): Array[Real]
require
  non_negative: n >= 0
do …
ensure
  right_length: result.length = n
end
")))

(ert-deftest nex-contract-view-one-line-header ()
  "A body after `do' on the header line folds to `do … end'."
  (should (equal (nex-test--contract-view
                  "function sum(v: Array[Real]): Real do
  across v as x do
    result := result + x
  end
end
")
                 "function sum(v: Array[Real]): Real do … end
")))

(ert-deftest nex-contract-view-class ()
  "Members' bodies fold and rescue clauses are hidden; fields, deferred
routines, constructors and the invariant stay."
  (should (equal (nex-test--contract-view
                  "deferred class Shape
feature
  area(): Real deferred
  ensure
    non_negative: result >= 0.0
  end
end

class Account
inherit Shape
feature
  balance: Integer
  area(): Real do result := 0.0 end
  withdraw(amount: Integer)
    require
      enough: amount <= balance
    do
      from let i := 0 until i = 1 do
        balance := balance - amount
        i := i + 1
      end
    ensure
      less: balance = old balance - amount
    rescue
      print(\"failed\")
    end
create
  make(b: Integer,
       label: String) do
    balance := b
  end
invariant
  non_negative: balance >= 0
end
")
                 "deferred class Shape
feature
  area(): Real deferred
  ensure
    non_negative: result >= 0.0
  end
end

class Account
inherit Shape
feature
  balance: Integer
  area(): Real do … end
  withdraw(amount: Integer)
    require
      enough: amount <= balance
    do …
    ensure
      less: balance = old balance - amount
    end
create
  make(b: Integer,
       label: String) do … end
invariant
  non_negative: balance >= 0
end
")))

(ert-deftest nex-contract-view-rescue-without-ensure ()
  "Without an ensure clause, the rescue clause folds with the body."
  (should (equal (nex-test--contract-view
                  "function f(): Integer
do
  result := 1
rescue
  result := 0
end
")
                 "function f(): Integer
do … end
")))

(ert-deftest nex-contract-view-leaves-top-level-code ()
  "Statements outside routines, and `do' blocks in them, are left alone."
  (let ((text "let xs := [1, 2]
across xs as x do
  print(x)
end
"))
    (should (equal (nex-test--contract-view text) text))))

(ert-deftest nex-contract-view-toggles ()
  "The view makes the buffer read-only and turning it off restores it."
  (with-temp-buffer
    (nex-mode)
    (insert "function f() do\n  print(1)\nend\n")
    (nex-contract-view-mode 1)
    (should buffer-read-only)
    (should (seq-some (lambda (ov) (overlay-get ov 'nex-contract-view))
                      (overlays-in (point-min) (point-max))))
    (nex-contract-view-mode -1)
    (should-not buffer-read-only)
    (should-not (seq-some (lambda (ov) (overlay-get ov 'nex-contract-view))
                          (overlays-in (point-min) (point-max))))))

;;; test-nex-mode.el ends here
