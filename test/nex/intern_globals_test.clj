(ns nex.intern-globals-test
  "An interned file's top-level statements run once, ahead of the interning
   program's own, and its top-level `let`s are globals: its own routines and
   the program that interns it read them. The interpreter always ran an
   interned file's statements, but the type checker and the compiled backend
   saw only its classes and functions, so a function reading its module's
   `let` was \"Undefined variable\". See nex.intern/resolve-interned*."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nex.eval :as e]
            [nex.repl :as repl]))

(defn- with-files
  "Write FILES ({name source}) into a fresh temporary directory, call F with
   that directory, and remove the files afterwards."
  [files f]
  (let [dir (io/file (System/getProperty "java.io.tmpdir") (str "nex-intern-globals-" (System/nanoTime)))]
    (.mkdirs dir)
    (try
      (doseq [[name source] files]
        (spit (io/file dir name) source))
      (f dir)
      (finally
        (doseq [file (reverse (file-seq dir))]
          (.delete file))))))

(defn- run-both
  "Printed lines of DIR/main.nex, asserted identical on both backends."
  [dir]
  (let [path (.getPath (io/file dir "main.nex"))
        run #(str/split-lines (str/trim-newline (with-out-str (e/eval-file path %))))
        compiled (run {})]
    (is (= (run {:interpret? true}) compiled) "compiled and interpreted output must agree")
    compiled))

(def ^:private tokens-module
  "union Token
  Open_Paren
  Word(s: String)
end

let OP := create Open_Paren
let EMPTY: Array[Token] := []

function tokens(text: String): Array[Token]
do
  result := []
  if text = \"(\" then
    result.add(OP)
  end
end
")

(deftest module-let-is-a-global-test
  (testing "a module's routines and the interning program read its `let`s"
    (with-files {"Tokens.nex" tokens-module
                 "main.nex" "intern Tokens
print(tokens(\"(\").get(0) == OP)
print(EMPTY.length)"}
      (fn [dir]
        (is (= ["true" "0"] (run-both dir)))))))

(deftest module-statements-run-once-and-first-test
  (testing "interned twice, directly and through another module, a file's
            statements run once, nested modules' first, all before the
            program's own"
    (with-files {"Counter.nex" "print(\"Counter\")
let COUNTS: Array[Integer] := []
function bump(): Integer
do
  COUNTS.add(1)
  result := COUNTS.length
end
"
                 "User.nex" "intern Counter
print(\"User\")
let FIRST := bump()
"
                 "main.nex" "intern Counter
intern User
intern Counter
print(\"main\")
print(FIRST)
print(bump())"}
      (fn [dir]
        (is (= ["\"Counter\"" "\"User\"" "\"main\"" "1" "2"] (run-both dir)))))))

(deftest module-statement-type-error-names-its-file-test
  (testing "a type error in an interned file's top-level statement is
            reported in that file, not the entry file"
    (with-files {"Bad.nex" "let LIMIT: Integer := \"ten\"\n"
                 "main.nex" "intern Bad\nprint(LIMIT)"}
      (fn [dir]
        (let [ex (is (thrown? clojure.lang.ExceptionInfo
                              (e/eval-file (.getPath (io/file dir "main.nex")) {})))
              msg (ex-message ex)]
          (is (str/includes? msg "Bad.nex at line 1"))
          (is (str/includes? msg "variable 'LIMIT'")))))))

(deftest repl-module-let-is-a-session-global-test
  (testing "in the REPL, interning a module defines its globals once; a
            second intern neither reruns its statements nor echoes them"
    (with-files {"Counter.nex" "print(\"loading\")
let COUNTS: Array[Integer] := [10]
function bump(): Integer
do
  COUNTS.add(COUNTS.length)
  result := COUNTS.length
end
"
                 "main.nex" "intern Counter"}
      (fn [dir]
        (let [main (.getPath (io/file dir "main.nex"))
              ctx (repl/init-repl-context)
              cell #(str/split-lines (str/trim-newline (with-out-str (repl/eval-code ctx % main))))]
          (is (= ["\"loading\""] (cell "intern Counter")))
          (is (= ["2"] (cell "print(bump())")))
          (is (= [""] (cell "intern Counter")))
          (is (= ["[10, 1]"] (cell "print(COUNTS)"))))))))

(deftest module-statements-see-predeclared-globals-test
  (testing "`console` and `program` are bound before an interned file's
            top-level statements, which may call a function reading them"
    (with-files {"Greeter.nex" "function greet(name: String)
do
  console.print_line(\"hi \" + name)
end

greet(\"module\")
"
                 "main.nex" "intern Greeter
greet(\"main\")"}
      (fn [dir]
        (is (= ["hi module" "hi main"] (run-both dir)))))))

(deftest module-watermark-error-names-its-file-test
  (testing "a global read before its `let` by a module's own top-level call
            is reported in that module's file"
    (with-files {"Late.nex" "function show(): Integer
do
  result := LIMIT
end

print(show())
let LIMIT := 3
"
                 "main.nex" "intern Late\nprint(LIMIT)"}
      (fn [dir]
        (let [ex (is (thrown? clojure.lang.ExceptionInfo
                              (e/eval-file (.getPath (io/file dir "main.nex")) {})))
              msg (ex-message ex)]
          (is (str/includes? msg "Late.nex"))
          (is (str/includes? msg "Global 'LIMIT'")))))))
