(ns nex.compiler.jvm.file-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nex.compiler.jvm.file :as file]
            [nex.lower :as lower]
            [nex.parser :as p]))

(defn- delete-tree!
  [root]
  (doseq [f (reverse (file-seq (io/file root)))]
    (.delete f)))

(defn- invoke-main!
  [output-dir main-class]
  (let [runtime-dir (io/file output-dir "__aot_runtime")
        _ (.mkdirs runtime-dir)
        _ (binding [*compile-path* (.getPath runtime-dir)]
            (compile 'nex.compiler.jvm.runtime))
        classpath (str (.getCanonicalPath (io/file output-dir))
                       java.io.File/pathSeparator
                       (.getCanonicalPath runtime-dir)
                       java.io.File/pathSeparator
                       (System/getProperty "java.class.path"))
        pb (ProcessBuilder. ^java.util.List
            ["java" "-cp" classpath main-class])]
    (.redirectErrorStream pb true)
    (let [proc (.start pb)
          output (slurp (.getInputStream proc))]
      (.waitFor proc)
      (when-not (zero? (.exitValue proc))
        (throw (ex-info "Generated launcher failed"
                        {:main-class main-class
                         :output-dir output-dir
                         :exit (.exitValue proc)
                         :output output})))
      output)))

(defn- free-port []
  (with-open [socket (java.net.ServerSocket. 0)]
    (.getLocalPort socket)))

(deftest compile-file-writes-class-files-and-launcher-runs
  (testing "compile-file emits .class files and the generated launcher runs the program"
    (let [tmp-dir (io/file (System/getProperty "java.io.tmpdir") "nex-jvm-file-compile-test")
          nex-file (io/file tmp-dir "app.nex")
          out-dir (io/file tmp-dir "out")]
      (try
        (.mkdirs tmp-dir)
        (spit nex-file "class Greeter
feature
  greet(): String
  do
    result := \"hello from bytecode\"
  end
end

let g: Greeter := create Greeter
print(g.greet())")
        (let [result (file/compile-file (.getPath nex-file) (.getPath out-dir) {})]
          (is (.exists (io/file (get-in result [:class-files (:main-class result)]))))
          (is (.exists (io/file (get-in result [:class-files (:program-class result)]))))
          (is (some #(str/ends-with? % "Greeter.class") (vals (:class-files result))))
          (is (= "\"hello from bytecode\""
                 (str/trim (invoke-main! out-dir (:main-class result))))))
        (finally
          (when (.exists tmp-dir)
            (delete-tree! tmp-dir)))))))

(deftest compile-file-resolves-interned-classes
  (testing "compile-file resolves local interned classes before bytecode emission"
    (let [tmp-dir (io/file (System/getProperty "java.io.tmpdir") "nex-jvm-file-intern-test")
          nex-file (io/file tmp-dir "main.nex")
          intern-file (io/file tmp-dir "A.nex")
          out-dir (io/file tmp-dir "out")]
      (try
        (.mkdirs tmp-dir)
        (spit intern-file "class A
feature
  name(): String
  do
    result := \"interned\"
  end
end")
        (spit nex-file "intern A

let a: A := create A
print(a.name())")
        (let [result (file/compile-file (.getPath nex-file) (.getPath out-dir) {})]
          (is (some #(str/ends-with? % "A.class") (vals (:class-files result))))
          (is (= "\"interned\""
                 (str/trim (invoke-main! out-dir (:main-class result))))))
        (finally
          (when (.exists tmp-dir)
            (delete-tree! tmp-dir)))))))

(defn- generate-classes
  "Source for `n` trivial classes named `<prefix>0`..`<prefix>{n-1}`, each with a
   `v()` returning its index."
  [prefix n]
  (str/join "\n"
            (for [i (range n)]
              (str "class " prefix i "\nfeature\n  v(): Integer\n  do\n    result := " i "\n  end\nend"))))

(defn- prepared-class-asts
  "The class-AST vector that would be embedded for `program`, as `compile-ast`
   builds it (user classes + anonymous closure classes), before trimming."
  [nex-path program]
  (let [ast (p/ast program)
        module (#'file/augment-ast-with-interns nex-path ast)
        prepared (lower/prepare-program-for-closures
                  module {:classes (:classes module) :functions (:functions module)
                          :imports (:imports module) :var-types {}})]
    (vec (concat (#'file/user-class-defs prepared)
                 (lower/collect-anonymous-class-defs prepared)))))

(defn- edn-utf8-bytes [x] (count (.getBytes ^String (pr-str x) "UTF-8")))

(defn- emitted-class-table
  "The class table `compile-ast` embeds: always trimmed to structural metadata."
  [class-asts]
  (mapv #'file/structural-trim-class class-asts))

(deftest compile-file-with-oversized-class-table-runs
  (testing "a program whose embedded class table exceeds the 65535-byte
            CONSTANT_Utf8 limit still compiles: the table is emitted as chunked
            LDC + StringBuilder and the reconstructed EDN parses so the program
            runs. The fixture also has a closure that captures a variable,
            which compiles to a class of its own like any other.
            Regression against 'UTF8 string too large'."
    (let [tmp-dir (io/file (System/getProperty "java.io.tmpdir") "nex-jvm-large-table-test")
          nex-file (io/file tmp-dir "big.nex")
          out-dir (io/file tmp-dir "out")
          n 700
          program (str (generate-classes "C" n)
                       "\n\nlet base: Integer := 10"
                       "\nlet data: Array[Integer] := [3, 1, 2]"
                       "\nlet _ := data.sort(fn(a, b: Integer): Integer do result := (a + base).compare(b + base) end)"
                       "\nlet c: C" (dec n) " := create C" (dec n)
                       "\nprint(c.v())")]
      (try
        (.mkdirs tmp-dir)
        (spit nex-file program)
        (let [emitted-bytes (edn-utf8-bytes (emitted-class-table
                                             (prepared-class-asts (.getPath nex-file) program)))]
          (is (> emitted-bytes 65535)
              (str "emitted table must exceed the CONSTANT_Utf8 limit; got " emitted-bytes " bytes")))
        (let [result (file/compile-file (.getPath nex-file) (.getPath out-dir) {})]
          (is (= (str (dec n))
                 (str/trim (invoke-main! out-dir (:main-class result))))))
        (finally
          (when (.exists tmp-dir)
            (delete-tree! tmp-dir)))))))

(deftest compile-file-trims-class-table
  (testing "nothing in a whole-file program runs on the tree-walker, so its
            embedded class table is trimmed to structural metadata — closures
            that capture included: the blob shrinks and behaviour is unchanged."
    (let [tmp-dir (io/file (System/getProperty "java.io.tmpdir") "nex-jvm-trim-table-test")
          nex-file (io/file tmp-dir "trim.nex")
          out-dir (io/file tmp-dir "out")
          n 60
          program (str (generate-classes "D" n)
                       "\n\nlet k: Integer := 1"
                       "\nlet f := fn (x: Integer): Integer do result := x + k end"
                       "\nlet d: D" (dec n) " := create D" (dec n) "\nprint(f(d.v()))")]
      (try
        (.mkdirs tmp-dir)
        (spit nex-file program)
        (let [class-asts (prepared-class-asts (.getPath nex-file) program)]
          (is (< (edn-utf8-bytes (emitted-class-table class-asts))
                 (edn-utf8-bytes class-asts))
              "trim must shrink the embedded table"))
        (let [result (file/compile-file (.getPath nex-file) (.getPath out-dir) {})]
          (is (= (str n)
                 (str/trim (invoke-main! out-dir (:main-class result))))))
        (finally
          (when (.exists tmp-dir)
            (delete-tree! tmp-dir)))))))

(deftest compile-jar-produces-standalone-runnable-jar
  (testing "compile-jar builds a standalone runnable jar"
    (let [tmp-dir (io/file (System/getProperty "java.io.tmpdir") "nex-jvm-jar-test")
          nex-file (io/file tmp-dir "app.nex")
          out-dir (io/file tmp-dir "out")]
      (try
        (.mkdirs tmp-dir)
        (spit nex-file "class App
feature
  greet(): String
  do
    result := \"hello standalone\"
  end
end

let app: App := create App
print(app.greet())")
        (let [result (file/compile-jar (.getPath nex-file) (.getPath out-dir) {})
              proc (.exec (Runtime/getRuntime)
                          (into-array String ["java" "-jar" (:jar result)]))]
          (.waitFor proc)
          (let [output (slurp (.getInputStream proc))
                error-output (slurp (.getErrorStream proc))]
            (is (= 0 (.exitValue proc)) error-output)
            (is (= "\"hello standalone\"" (str/trim output)))))
        (finally
          (when (.exists tmp-dir)
            (delete-tree! tmp-dir)))))))

(deftest compile-jar-carries-runtime-as-classes-clojure-loads
  ;; Clojure loads a namespace from its __init.class only when that is newer
  ;; than the .clj beside it, and otherwise compiles the .clj at every start.
  ;; compile-jar stamped every entry with the time it wrote the jar, so a
  ;; program compiled clojure.core and every other library shipped with its
  ;; source each time it started (2-3 s); and from a source checkout the
  ;; runtime's own dependencies went in as source only.
  (testing "every namespace in the jar loads from its classes, the runtime's dependencies included"
    (let [tmp-dir (io/file (System/getProperty "java.io.tmpdir") "nex-jvm-jar-aot-test")
          nex-file (io/file tmp-dir "app.nex")
          out-dir (io/file tmp-dir "out")]
      (try
        (.mkdirs tmp-dir)
        (spit nex-file "print(1)")
        (let [result (file/compile-jar (.getPath nex-file) (.getPath out-dir) {})]
          (with-open [jar (java.util.jar.JarFile. ^String (:jar result))]
            (let [times (into {}
                              (map (fn [^java.util.jar.JarEntry e] [(.getName e) (.getTime e)]))
                              (enumeration-seq (.entries jar)))
                  shadowed (for [[entry-name t] times
                                 :when (str/ends-with? entry-name "__init.class")
                                 :let [clj (str (subs entry-name 0 (- (count entry-name) (count "__init.class")))
                                                ".clj")
                                       clj-time (get times clj)]
                                 :when (and clj-time (not (> t clj-time)))]
                             entry-name)]
              (is (empty? shadowed)
                  "an __init.class not newer than its .clj is ignored in favour of the source")
              (doseq [init ["clojure/core__init.class"
                            "nex/compiler/jvm/runtime__init.class"
                            "nex/types/runtime__init.class"
                            "nex/types/json__init.class"
                            "clojure/data/json__init.class"]]
                (is (some? (get times init)) (str init " is missing from the jar"))))))
        (finally
          (when (.exists tmp-dir)
            (delete-tree! tmp-dir)))))))

(deftest compile-file-http-server-launcher-runs
  (testing "compile-file emits class files whose launcher can start and stop an HTTP server"
    (let [tmp-dir (io/file (System/getProperty "java.io.tmpdir") "nex-jvm-http-server-file-test")
          nex-file (io/file tmp-dir "app.nex")
          out-dir (io/file tmp-dir "out")]
      (try
        (.mkdirs tmp-dir)
        (let [port (free-port)]
          (spit nex-file (str "let handle := http_server_create(" port ")\n"
                              "let actual_port: Integer := http_server_start(handle)\n"
                              "print(actual_port)\n"
                              "sleep(1000)\n"
                              "http_server_stop(handle)"))
          (let [result (file/compile-file (.getPath nex-file) (.getPath out-dir) {})
                run-future (future (invoke-main! out-dir (:main-class result)))
                client (java.net.http.HttpClient/newHttpClient)
                request (-> (java.net.http.HttpRequest/newBuilder
                             (java.net.URI/create (str "http://127.0.0.1:" port "/hello")))
                            (.GET)
                            (.build))
                response (loop [attempts 100]
                           (let [result (try
                                          (.send client request (java.net.http.HttpResponse$BodyHandlers/ofString))
                                          (catch Exception e
                                            e))]
                             (if (instance? Exception result)
                               (if (pos? attempts)
                                 (do
                                   (Thread/sleep 100)
                                   (recur (dec attempts)))
                                 (throw result))
                               result)))
                output (deref run-future 10000 :timeout)]
            (is (= 404 (.statusCode response)))
            (is (= "Not Found" (.body response)))
            (is (not= :timeout output))
            (is (= (str port) (str/trim output)))))
        (finally
          (when (.exists tmp-dir)
            (delete-tree! tmp-dir)))))))

(deftest compile-file-with-java-block-runs
  (testing "compile-file keeps with \"java\" blocks on the JVM bytecode path"
    (let [tmp-dir (io/file (System/getProperty "java.io.tmpdir") "nex-jvm-with-java-file-test")
          nex-file (io/file tmp-dir "app.nex")
          out-dir (io/file tmp-dir "out")]
      (try
        (.mkdirs tmp-dir)
        (spit nex-file (str "with \"java\" do\n"
                            "  let version_length: Integer := System.getProperty(\"java.version\").length()\n"
                            "end\n"
                            "print(version_length)"))
        (let [result (file/compile-file (.getPath nex-file) (.getPath out-dir) {})
              output (str/trim (invoke-main! out-dir (:main-class result)))]
          (is (re-matches #"\d+" output)))
        (finally
          (when (.exists tmp-dir)
            (delete-tree! tmp-dir)))))))

(deftest compile-file-supports-spawn-with-captured-channels
  (testing "compile-file handles spawn bodies that capture top-level Channel values"
    (let [tmp-dir (io/file (System/getProperty "java.io.tmpdir") "nex-jvm-captured-channel-file-test")
          nex-file (io/file tmp-dir "channel.nex")
          out-dir (io/file tmp-dir "out")]
      (try
        (.mkdirs tmp-dir)
        (spit nex-file "let input: Channel[Integer] := create Channel[Integer].with_capacity(4)
let output: Channel[Integer] := create Channel[Integer].with_capacity(4)

let worker: Task := spawn do
  let v: Integer := input.receive
  output.send(v * v)
end

input.send(9)
print(output.receive)
worker.await")
        (let [result (file/compile-file (.getPath nex-file) (.getPath out-dir) {})
              output (str/trim (invoke-main! out-dir (:main-class result)))]
          (is (= "81" output)))
        (finally
          (when (.exists tmp-dir)
            (delete-tree! tmp-dir)))))))

(deftest compile-file-supports-generic-stack-class
  (testing "compile-file handles a generic Stack class whose pop mutates after setting result"
    (let [tmp-dir (io/file (System/getProperty "java.io.tmpdir") "nex-jvm-generic-stack-file-test")
          nex-file (io/file tmp-dir "stack.nex")
          out-dir (io/file tmp-dir "out")]
      (try
        (.mkdirs tmp-dir)
        (spit nex-file "class Stack [G]
  create
    make() do
      items := []
    end
  feature
    items: Array[G]
    push(value: G) do
      items.add(value)
    end
    pop(): G do
      result := items.get(items.length - 1)
      items.remove(items.length - 1)
    end
    peek(): G do
      result := items.get(items.length - 1)
    end
    is_empty(): Boolean do
      result := items.is_empty
    end
    size(): Integer do
      result := items.length
    end
end

let s := create Stack[Integer].make
s.push(10)
s.push(20)
print(s.pop)
print(s.size)")
        (let [result (file/compile-file (.getPath nex-file) (.getPath out-dir) {})
              output (str/trim (invoke-main! out-dir (:main-class result)))]
          (is (some #(str/ends-with? % "Stack.class") (vals (:class-files result))))
          (is (= "20\n1" output)))
        (finally
          (when (.exists tmp-dir)
            (delete-tree! tmp-dir)))))))

(deftest compile-file-type-error-includes-formatted-diagnostics
  (testing "compile-file surfaces formatted type errors in ex-data for callers and CLI tooling"
    (let [tmp-dir (io/file (System/getProperty "java.io.tmpdir") "nex-jvm-file-type-error-test")
          nex-file (io/file tmp-dir "bad.nex")]
      (try
        (.mkdirs tmp-dir)
        (spit nex-file "let x: Integer := \"oops\"")
        (try
          (file/compile-file (.getPath nex-file) nil {})
          (is false "Expected compile-file to throw on a type error")
          (catch clojure.lang.ExceptionInfo e
            (is (= "Type checking failed" (.getMessage e)))
            (is (some #(str/includes? % "Cannot assign String to variable 'x' of type Integer")
                      (:errors (ex-data e))))))
        (finally
          (when (.exists tmp-dir)
            (delete-tree! tmp-dir)))))))

(deftest compile-file-parse-error-propagates-parser-message
  (testing "compile-file preserves parser diagnostics for invalid source files"
    (let [tmp-dir (io/file (System/getProperty "java.io.tmpdir") "nex-jvm-file-parse-error-test")
          nex-file (io/file tmp-dir "bad.nex")]
      (try
        (.mkdirs tmp-dir)
        (spit nex-file "let x := ")
        (try
          (file/compile-file (.getPath nex-file) nil {})
          (is false "Expected compile-file to throw on a parse error")
          (catch Exception e
            (is (str/includes? (.getMessage e) "mismatched input"))
            (is (str/includes? (.getMessage e) "<EOF>"))))
        (finally
          (when (.exists tmp-dir)
            (delete-tree! tmp-dir)))))))

(deftest compile-ast-lowering-error-includes-line-diagnostics
  (testing "compile-ast surfaces line and column diagnostics for lowering failures"
    (let [ast (p/ast "print(1)")
          failure (ex-info "Unable to infer expression type during lowering"
                           {:expr {:type :identifier
                                   :name "a"
                                   :dbg/line 7
                                   :dbg/col 13}})]
      (with-redefs [lower/lower-repl-cell (fn [& _] (throw failure))]
        (try
          (file/compile-ast "sample.nex" ast {})
          (is false "Expected compile-ast to rethrow lowering failure")
          (catch clojure.lang.ExceptionInfo e
            (is (= "Unable to infer expression type during lowering" (.getMessage e)))
            (is (= ["At line 7, column 13"] (:errors (ex-data e))))))))))
