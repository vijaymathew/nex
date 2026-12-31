(ns nex.lsp-test
  "Tests for `nex lsp`: diagnostics, the outline, formatting, and the
   JSON-RPC framing they travel in."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nex.lsp :as lsp]
            [nex.lsp-contracts :as lsp-contracts]
            [nex.lsp-verify :as lsp-verify]
            [nex.z3 :as z3])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream PipedInputStream PipedOutputStream]
           [java.nio.charset StandardCharsets]))

(defn- lines [& ls] (str (str/join "\n" ls) "\n"))

(defn- check [text]
  (lsp/check-text (str (io/file (System/getProperty "java.io.tmpdir") "lsp_test.nex")) text))

(deftest type-errors-are-located
  (let [diags (check (lines "class A"
                            "  feature"
                            "    f(n: Integer): Integer do"
                            "      result := n + \"a\""
                            "    end"
                            "end"
                            "let y: Integer := \"hi\""))]
    (is (= [[4 7] [7 1]] (map (juxt :line #(some-> (:col %) inc)) diags)))
    (is (every? #(str/includes? (:message %) "Cannot assign String") diags))))

(deftest syntax-errors-are-located
  (let [[d & more] (check (lines "class A"
                                 "  feature"
                                 "    f() do"
                                 "      print(\"hi\""
                                 "    end"
                                 "end"))]
    (is (empty? more))
    (is (= 5 (:line d)))
    (is (str/starts-with? (:message d) "Syntax error: "))))

(deftest a-correct-program-has-no-diagnostics
  (is (empty? (check (lines "let x: Integer := 1" "print(x + 1)")))))

(deftest warnings-point-at-their-class
  (let [[d] (check (lines "print(1)"
                          "class P"
                          "  feature"
                          "    equals(other: Any): Boolean do"
                          "      result := true"
                          "    end"
                          "end"))]
    (is (= 2 (:severity d)))
    (is (= 2 (:line d)))))

(deftest a-missing-intern-is-reported-on-its-line
  (let [[d] (check (lines "-- a program" "intern nowhere/Nothing" "print(1)"))]
    (is (= 2 (:line d)))
    (is (str/includes? (:message d) "Cannot find intern file"))))

(defn- outline [syms]
  (mapv (fn [s] (cond-> [(:name s) (:kind s) (get-in s [:range :start :line]) (get-in s [:range :end :line])]
                  (:children s) (conj (outline (:children s)))))
        syms))

(deftest the-outline-lists-declarations
  (let [text (lines "declare type Id = Integer"
                    "union Shape"
                    "  Circle(r: Real)"
                    "  Square(s: Real)"
                    "end"
                    "class A"
                    "  create"
                    "    make(n: Integer) do"
                    "      x := n"
                    "    end"
                    "  feature"
                    "    x: Integer"
                    "    limit = 10"
                    "    area(): Real do"
                    "      result := 1.0"
                    "    end"
                    "end"
                    "function twice(n: Integer): Integer do"
                    "  result := n * 2"
                    "end"
                    "let g := 5")
        syms (lsp/document-symbols (str/split text #"\n" -1) (nex.parser/ast text))]
    (is (= [["Id" 26 0 0]
            ["Shape" 10 1 4 [["Circle" 22 2 2] ["Square" 22 3 3]]]
            ["A" 5 5 16 [["make" 9 7 9] ["x" 8 11 11] ["limit" 14 12 12] ["area" 6 13 15]]]
            ["twice" 12 17 19]
            ["g" 13 20 20]]
           (outline syms)))
    (testing "the selection range is the name"
      (is (= {:start {:line 17 :character 9} :end {:line 17 :character 14}}
             (:selectionRange (nth syms 3)))))))

(deftest the-outline-lists-extensions
  (let [text (lines "class Shape"
                    "feature"
                    "  sides: Integer"
                    "end"
                    "extend Shape"
                    "feature"
                    "  area(): Real do"
                    "    result := 1.0"
                    "  end"
                    "  edges: Integer do result := 0 end"
                    "end")
        syms (lsp/document-symbols (str/split text #"\n" -1) (nex.parser/ast text))]
    (testing "a class and an extension written flush, as `nex format` writes them"
      (is (= [["Shape" 5 0 3 [["sides" 8 2 2]]]
              ["Shape" 5 4 10 [["area" 6 6 8] ["edges" 6 9 9]]]]
             (outline syms))))
    (is (= "extend" (:detail (second syms))))
    (testing "the selection range is the target's name"
      (is (= {:start {:line 4 :character 7} :end {:line 4 :character 12}}
             (:selectionRange (second syms)))))))

;;
;; The protocol, end to end
;;

(defn- frame [msg]
  (let [body (.getBytes ^String (json/write-str (assoc msg :jsonrpc "2.0")) StandardCharsets/UTF_8)]
    (concat (.getBytes (str "Content-Length: " (alength body) "\r\n\r\n") StandardCharsets/US_ASCII)
            body)))

(defn- unframe [^bytes bs]
  (loop [s (String. bs StandardCharsets/UTF_8) out []]
    (if-let [[header n] (re-find #"^Content-Length: (\d+)\r\n\r\n" s)]
      (let [rest-bytes (.getBytes (subs s (count header)) StandardCharsets/UTF_8)
            n (parse-long n)
            body (String. rest-bytes 0 n StandardCharsets/UTF_8)]
        (recur (String. rest-bytes n (- (alength rest-bytes) n) StandardCharsets/UTF_8)
               (conj out (json/read-str body :key-fn keyword))))
      out)))

(deftest a-session
  (let [uri "file:///tmp/nex_lsp_session_test.nex"
        ugly (lines "class P" "feature" "x: Integer" "end")
        in (ByteArrayInputStream.
            (byte-array
             (mapcat frame
                     [{:id 1 :method "initialize" :params {:capabilities {}}}
                      {:method "initialized" :params {}}
                      {:method "textDocument/didOpen"
                       :params {:textDocument {:uri uri :languageId "nex" :version 1 :text ugly}}}
                      {:id 2 :method "textDocument/formatting"
                       :params {:textDocument {:uri uri} :options {:tabSize 2 :insertSpaces true}}}
                      {:id 3 :method "textDocument/documentSymbol" :params {:textDocument {:uri uri}}}
                      {:id 4 :method "textDocument/rename"
                       :params {:textDocument {:uri uri} :position {:line 0 :character 0}}}
                      {:id 5 :method "shutdown"}
                      {:method "exit"}])))
        out (ByteArrayOutputStream.)
        old @lsp/protocol-out]
    (reset! lsp/protocol-out out)
    (try
      (is (= 0 (lsp/serve in)))
      (lsp/await-idle)
      (finally (reset! lsp/protocol-out old)))
    (let [msgs (unframe (.toByteArray out))
          by-id (into {} (keep (fn [m] (when (:id m) [(:id m) m]))) msgs)]
      (is (true? (get-in by-id [1 :result :capabilities :documentFormattingProvider])))
      (is (= "class P\nfeature\n  x: Integer\nend\n"
             (get-in by-id [2 :result 0 :newText])))
      (is (= ["P"] (map :name (get-in by-id [3 :result]))))
      (is (= -32601 (get-in by-id [4 :error :code])))
      (is (contains? (get by-id 5) :result))
      (is (some #(and (= "textDocument/publishDiagnostics" (:method %))
                      (= [] (get-in % [:params :diagnostics])))
                msgs)))))

;;
;; Hover and go-to-definition
;;

(defn- run-session
  "Serve MSGS (requests get ids 1, 2, ...) and return the responses, in
   order, and every notification."
  [msgs]
  (let [numbered (map-indexed (fn [i m] (if (:method m) (if (:notify? m) (dissoc m :notify?) (assoc m :id (inc i))) m)) msgs)
        in (ByteArrayInputStream.
            (byte-array (mapcat frame (concat numbered [{:id 9999 :method "shutdown"} {:method "exit"}]))))
        out (ByteArrayOutputStream.)
        old @lsp/protocol-out]
    (reset! lsp/protocol-out out)
    (try
      (lsp/serve in)
      (lsp/await-idle)
      (finally (reset! lsp/protocol-out old)))
    (let [msgs (unframe (.toByteArray out))]
      (into {} (keep (fn [m] (when (:id m) [(:id m) (:result m)]))) msgs))))

(defn- position-of
  "{:line :character} (0-based) of the Nth (1-based) whole-word WORD on the
   1-based line LINE of TEXT, one character into it."
  ([text line word] (position-of text line word 1))
  ([text line word n]
   (let [l (nth (str/split text #"\n" -1) (dec line))
         m (re-matcher (re-pattern (str "(?<![A-Za-z0-9_])" word "(?![A-Za-z0-9_])")) l)]
     (dotimes [_ n] (.find m))
     {:line (dec line) :character (inc (.start m))})))

(deftest hover-and-definition
  (let [dir (doto (io/file (System/getProperty "java.io.tmpdir") (str "nex-lsp-test-" (System/nanoTime)))
              (.mkdirs))
        lib (doto (io/file dir "lib" "geo") (.mkdirs))
        point (io/file lib "Point.nex")
        main (io/file dir "main.nex")
        main-text (lines "intern geo/Point"
                         ""
                         "class Account"
                         "  note \"A bank account.\""
                         "  create"
                         "    make(start: Integer) do"
                         "      balance := start"
                         "    end"
                         "  feature"
                         "    balance: Integer"
                         "    deposit(n: Integer)"
                         "      require"
                         "        positive: n > 0"
                         "      do"
                         "        let before := balance"
                         "        balance := before + n"
                         "      end"
                         "  invariant"
                         "    non_negative: balance >= 0"
                         "end"
                         ""
                         "function twice(n: Integer): Integer do"
                         "  result := n * 2"
                         "end"
                         ""
                         "let acct := create Account.make(10)"
                         "acct.deposit(5)"
                         "let p := create Point.make(1, 2)"
                         "let label: String := \"total\""
                         "print(label.length + twice(p.x) + acct.balance)")
        _ (spit point (lines "class Point"
                             "  create"
                             "    make(ax, ay: Integer) do"
                             "      x := ax"
                             "      y := ay"
                             "    end"
                             "  feature"
                             "    x: Integer"
                             "    y: Integer"
                             "end"))
        _ (spit main main-text)
        uri (str (.toUri (.toPath main)))
        point-uri (str (.toUri (.toPath (.getCanonicalFile point))))
        probes [[27 "deposit"] [30 "x"] [30 "length"] [30 "twice"] [16 "before"] [16 "n"]
                [7 "balance"] [26 "Account"] [28 "make"] [30 "label"] [27 "acct"] [23 "result"]]
        requests (mapcat (fn [[line word]]
                           (let [pos (position-of main-text line word)]
                             [{:method "textDocument/hover" :params {:textDocument {:uri uri} :position pos}}
                              {:method "textDocument/definition" :params {:textDocument {:uri uri} :position pos}}]))
                         probes)
        responses (run-session (concat [{:method "initialize" :params {:capabilities {}}}
                                        {:notify? true :method "textDocument/didOpen"
                                         :params {:textDocument {:uri uri :languageId "nex" :version 1 :text main-text}}}]
                                       requests))
        ;; requests are numbered from 3: initialize is 1, didOpen took 2
        result-for (fn [i] (let [base (+ 3 (* 2 i))] [(get responses base) (get responses (inc base))]))
        hover-text (fn [i] (get-in (first (result-for i)) [:contents :value]))
        def-at (fn [i] (let [d (second (result-for i))]
                         (when d [(if (= uri (:uri d)) :main (if (= point-uri (:uri d)) :point (:uri d)))
                                  (inc (get-in d [:range :start :line]))])))]
    (testing "a call: the feature's signature and contracts, and its declaration"
      (is (str/includes? (hover-text 0) "Account.deposit(n: Integer)"))
      (is (str/includes? (hover-text 0) "positive: `n > 0`"))
      (is (= [:main 11] (def-at 0))))
    (testing "a feature of an interned class lives in its own file"
      (is (str/includes? (hover-text 1) "Point.x: Integer"))
      (is (= [:point 8] (def-at 1))))
    (testing "a built-in feature has a signature but no declaration"
      (is (str/includes? (hover-text 2) "String.length(): Integer"))
      (is (nil? (def-at 2))))
    (testing "a free function"
      (is (str/includes? (hover-text 3) "twice(n: Integer): Integer"))
      (is (= [:main 22] (def-at 3))))
    (testing "locals and parameters"
      (is (str/includes? (hover-text 4) "before: Integer"))
      (is (= [:main 15] (def-at 4)))
      (is (str/includes? (hover-text 5) "parameter"))
      (is (= [:main 11] (def-at 5))))
    (testing "an assignment target that is a field"
      (is (str/includes? (hover-text 6) "Account.balance: Integer"))
      (is (= [:main 10] (def-at 6))))
    (testing "a class, with its note and invariant"
      (is (str/includes? (hover-text 7) "class Account"))
      (is (str/includes? (hover-text 7) "A bank account."))
      (is (str/includes? (hover-text 7) "non_negative: `balance >= 0`"))
      (is (= [:main 3] (def-at 7))))
    (testing "a constructor of an interned class"
      (is (str/includes? (hover-text 8) "create Point.make(ax: Integer, ay: Integer)"))
      (is (= [:point 3] (def-at 8))))
    (testing "globals, with their declared or inferred type"
      (is (str/includes? (hover-text 9) "label: String"))
      (is (= [:main 29] (def-at 9)))
      (is (str/includes? (hover-text 10) "acct: Account"))
      (is (= [:main 26] (def-at 10))))
    (testing "result"
      (is (str/includes? (hover-text 11) "result: Integer")))))

;;
;; Completion
;;

(deftest completion
  (let [dir (doto (io/file (System/getProperty "java.io.tmpdir") (str "nex-lsp-complete-" (System/nanoTime)))
              (.mkdirs))
        main (io/file dir "main.nex")
        text (lines "class Account"
                    "  create"
                    "    make(start: Integer) do"
                    "      balance := start"
                    "    end"
                    "  feature"
                    "    balance: Integer"
                    "    deposit(n: Integer)"
                    "      do"
                    "        let before := balance"
                    "        balance := before + n"
                    "      end"
                    "  private feature"
                    "    secret: Integer"
                    "end"
                    "let acct := create Account.make(10)"
                    "let names: Array[String] := [\"a\"]")
        _ (spit main text)
        uri (str (.toUri (.toPath main)))
        ;; each case: the document with `|` where the cursor is
        cases ["acct.|"
               "print(acct.dep|)"
               "names.get(0).to_|"
               "let other := create Account.|"
               "let a: Acc|"
               "acc|"]
        edit (fn [i c]
               (let [doc (str text c "\n")
                     ls (str/split doc #"\n" -1)
                     l (count (str/split-lines text))
                     col (str/index-of (nth ls l) "|")]
                 [{:notify? true :method "textDocument/didChange"
                   :params {:textDocument {:uri uri :version (+ 2 i)}
                            :contentChanges [{:text (str/replace doc "|" "")}]}}
                  {:method "textDocument/completion"
                   :params {:textDocument {:uri uri} :position {:line l :character col}}}]))
        responses (run-session (concat [{:method "initialize" :params {:capabilities {}}}
                                        {:notify? true :method "textDocument/didOpen"
                                         :params {:textDocument {:uri uri :languageId "nex" :version 1 :text text}}}]
                                       (mapcat edit (range) cases)))
        ;; initialize is 1, didOpen 2; each case is a didChange then its request
        labels (fn [i] (set (map :label (:items (get responses (+ 4 (* 2 i)))))))
        item (fn [i label] (some #(when (= label (:label %)) %) (:items (get responses (+ 4 (* 2 i))))))]
    (testing "after `x.`: the features of x's class and of Any, but not its private ones"
      (is (every? (labels 0) ["balance" "deposit" "to_string"]))
      (is (not ((labels 0) "secret")))
      (is (not ((labels 0) "make")))
      (is (= "Account.deposit(n: Integer)" (:detail (item 0 "deposit")))))
    (testing "inside a call's arguments"
      (is ((labels 1) "deposit")))
    (testing "a built-in type, through a generic's element type"
      (is (every? (labels 2) ["to_upper" "length"])))
    (testing "after `create C.`: C's constructors"
      (is (= #{"make"} (labels 3))))
    (testing "where a type is expected: classes and built-in types"
      (is (every? (labels 4) ["Account" "Integer" "Array"]))
      (is (not ((labels 4) "acct"))))
    (testing "elsewhere: the names in scope, and keywords"
      (is (every? (labels 5) ["acct" "names" "Account" "print" "if" "console"]))
      (is (str/includes? (:detail (item 5 "acct")) "Account")))))

(deftest locals-in-scope
  (let [text (lines "class A"
                    "  feature"
                    "    f(n: Integer): Integer do"
                    "      let k := n"
                    "      across [1] as i do"
                    "        result := k + i"
                    "      end"
                    "    end"
                    "end"
                    "let g := 1")
        ls (str/split text #"\n" -1)
        ast (nex.parser/ast text)
        names (fn [line col] (set (map :name (#'lsp/visible-bindings ls ast line col))))]
    (is (= #{"n" "k" "i"} (names 5 8)))
    (is (= #{"n"} (names 3 6)) "a local is in scope only after its `let`")
    (is (= #{} (names 9 0)) "what routines bind is not in scope at top level")))

;;
;; Proofs
;;

(deftest where-lines-go-after-an-edit
  (let [old ["a" "b" "c" "d"]
        at (fn [new] (mapv (lsp-verify/moved old new) [1 2 3 4]))]
    (is (= [1 2 3 4] (at old)))
    (is (= [1 2 4 5] (at ["a" "b" "new" "c" "d"])))
    (is (= [1 nil 3 4] (at ["a" "B" "c" "d"])))
    (is (= [1 nil 2 3] (at ["a" "c" "d"])))
    (testing "a line like the one beside it"
      (is (= [1 2 3 5] (mapv (lsp-verify/moved ["a" "x" "x" "b"] ["a" "x" "x" "x" "b"]) [1 2 3 4]))))
    (is (= [nil] (mapv (lsp-verify/moved ["a"] ["b"]) [1])))))

(deftest what-is-shown-of-a-report
  (let [report {:status "failed" :prover {:state "used"}
                :summary {:calls {:proved 0 :failed 0 :unknown 1} :obligations {:proved 2 :failed 1 :unknown 0} :gaps 1}
                :calls [{:caller "f" :line 4 :column 3 :text "g(n)" :result "unknown"
                         :clauses [{:source "n > 0" :result "unknown" :reason {:text "n can be 0"}}
                                   {:source "n < 9" :result "proved"}]}]
                :routines [{:id "f" :line 1
                            :obligations [{:line 2 :column 5 :text "ensure up" :result "failed" :reason {:text "f(0) breaks it"}}
                                          {:line 2 :text "x" :result "proved"}]
                            :gaps [{:kind "no-variant" :line 3 :text "no variant"}]}
                           {:id "ok" :line 9 :obligations [{:result "proved"}] :gaps []}]}]
    (is (= [[2 4 2 "failed" "Fails: ensure up\nf(0) breaks it"]
            [3 nil 3 "no-variant" "Not proved: no variant"]
            [4 2 3 "unknown" "Not proved: the call g(n)\nrequire n > 0: n can be 0"]]
           (map (juxt :line :col :severity :code :message) (lsp-verify/items report))))
    (is (= [{:line 1 :title "✗ 1 fails, 1 not proved, 1 gap, 1 proved"} {:line 9 :title "✓ 1 proved"}]
           (lsp-verify/lenses report)))
    (is (= "1 failed, 1 not proved, 1 gap, 2 proved" (:message (lsp-verify/summary report))))
    (is (= "cancelled" (:status (lsp-verify/summary nil))))
    (is (= "no-prover" (:status (lsp-verify/summary {:status "unknown" :prover {:state "missing"}}))))))

(deftest proofs-in-a-session
  (when (z3/find-z3)
    (let [file (java.io.File/createTempFile "nex_lsp" ".nex")
          uri (str (.toURI file))
          text (lines "function biggest(a, b: Integer): Integer" "do" "  result := a"
                      "ensure" "  one: result >= a" "  other: result >= b" "end"
                      "function same(a: Integer): Integer" "do" "  result := a"
                      "ensure" "  same: result = a" "end")
          client (PipedOutputStream.)
          in (PipedInputStream. client 100000)
          out (ByteArrayOutputStream.)
          old @lsp/protocol-out
          say (fn [msg] (.write client (byte-array (frame msg))) (.flush client))
          answer (fn [id]
                   (loop [n 0]
                     (or (first (filter #(= id (:id %)) (unframe (.toByteArray out))))
                         (if (< n 1200) (do (Thread/sleep 100) (recur (inc n))) (throw (ex-info "no answer" {:id id}))))))
          shown (fn [] (->> (unframe (.toByteArray out))
                            (filter #(= "textDocument/publishDiagnostics" (:method %)))
                            last :params :diagnostics (filter #(= "nex verify" (:source %)))))
          ask (fn [id & more] (say {:id id :method "workspace/executeCommand"
                                    :params {:command lsp-verify/command :arguments (into [uri] more)}}))
          lens (fn [id] (say {:id id :method "textDocument/codeLens" :params {:textDocument {:uri uri}}})
                 (map (juxt #(get-in % [:range :start :line]) #(get-in % [:command :title])) (:result (answer id))))]
      (spit file text)
      (reset! lsp/protocol-out out)
      (let [server (future (lsp/serve in))]
        (try
          (say {:id 1 :method "initialize" :params {:capabilities {:workspace {:codeLens {:refreshSupport true}}}}})
          (say {:method "textDocument/didOpen"
                :params {:textDocument {:uri uri :languageId "nex" :version 1 :text text}}})
          (testing "a run that another takes the place of"
            (ask 2)
            (ask 3)
            (is (= "cancelled" (:status (:result (answer 2))))))
          (testing "what is not proved"
            (is (= {:status "failed" :failed 1 :gaps 0} (select-keys (:result (answer 3)) [:status :failed :gaps])))
            (is (= [[5 2]] (map (juxt #(get-in % [:range :start :line]) :severity) (shown))))
            (is (= [0 7] (map first (lens 4))))
            (is (str/starts-with? (second (second (lens 5))) "✓"))
            (is (some #(= "workspace/codeLens/refresh" (:method %)) (unframe (.toByteArray out)))))
          (testing "after an edit above it, it is where its line went, and says it is old"
            (say {:method "textDocument/didChange"
                  :params {:textDocument {:uri uri :version 2} :contentChanges [{:text (str "-- new\n" text)}]}})
            (is (= [1 8] (map first (lens 6))))
            (is (every? #(str/ends-with? (second %) "before the last edits") (lens 7)))
            (lsp/await-idle)
            (is (= [6] (map #(get-in % [:range :start :line]) (shown)))))
          (testing "text that is not saved is not verified"
            (ask 8)
            (is (= "unsaved" (:status (:result (answer 8)))))
            (is (some #(= "window/showMessage" (:method %)) (unframe (.toByteArray out)))))
          (testing "a file with errors shows no proofs"
            (spit file "let x: Integer := true\n")
            (say {:method "textDocument/didChange"
                  :params {:textDocument {:uri uri :version 3} :contentChanges [{:text "let x: Integer := true\n"}]}})
            (ask 9 {:quiet true})
            (is (= "error" (:status (:result (answer 9)))))
            (is (empty? (lens 10)))
            (is (empty? (shown))))
          (say {:id 11 :method "shutdown"})
          (say {:method "exit"})
          (is (= 0 (deref server 20000 :late)))
          (finally
            (.close client)
            (reset! lsp/protocol-out old)
            (.delete file)))))))

;;
;; Contract changes
;;

(def ^:private push-before
  "function pushed(xs: Array[Integer], x: Integer): Integer
require
  some: xs.length > 0
do
  result := xs.length
ensure
  many: result > 0
end
")

(deftest contract-changes-in-a-session
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory "nex_lsp_contracts" (make-array java.nio.file.attribute.FileAttribute 0)))
        file (io/file dir "it.nex")
        candidate (io/file dir "it.candidate.nex")
        stricter (str/replace push-before "xs.length > 0" "xs.length > 5")
        client (PipedOutputStream.)
        in (PipedInputStream. client 100000)
        out (ByteArrayOutputStream.)
        old @lsp/protocol-out
        id (atom 0)
        say (fn [msg] (.write client (byte-array (frame msg))) (.flush client))
        ask (fn [method params]
              (let [i (swap! id inc)]
                (say {:id i :method method :params params})
                (loop [n 0]
                  (if-let [m (first (filter #(= i (:id %)) (unframe (.toByteArray out))))]
                    (:result m)
                    (if (< n 600) (do (Thread/sleep 50) (recur (inc n))) (throw (ex-info "no answer" {:method method})))))))
        uri-of (fn [f] (str (.toURI ^java.io.File f)))
        open (fn [f text] (say {:method "textDocument/didOpen"
                                :params {:textDocument {:uri (uri-of f) :languageId "nex" :version 1 :text text}}}))
        edit (fn [f version text]
               (say {:method "textDocument/didChange"
                     :params {:textDocument {:uri (uri-of f) :version version} :contentChanges [{:text text}]}})
               ;; longer than the pause it waits for
               (Thread/sleep 1000)
               (ask "textDocument/documentSymbol" {:textDocument {:uri (uri-of f)}}))
        compare (fn [f options] (ask "workspace/executeCommand" {:command lsp-contracts/command :arguments [(uri-of f) options]}))
        lenses (fn [f] (map (juxt #(get-in % [:range :start :line]) #(get-in % [:command :title]))
                            (ask "textDocument/codeLens" {:textDocument {:uri (uri-of f)}})))
        shown (fn [f] (->> (unframe (.toByteArray out))
                           (filter #(and (= "textDocument/publishDiagnostics" (:method %)) (= (uri-of f) (get-in % [:params :uri]))))
                           last :params :diagnostics (filter #(= "nex contracts" (:source %)))))]
    (spit file push-before)
    (spit candidate stricter)
    (reset! lsp/protocol-out out)
    (let [server (future (lsp/serve in))]
      (try
        (ask "initialize" {:capabilities {:workspace {:codeLens {:refreshSupport true}}}})
        (open file push-before)
        (testing "a baseline given as text"
          (is (= {:status "ok" :locked 0} (select-keys (compare file {:text push-before :name "the last commit"}) [:status :locked])))
          (is (empty? (lenses file))))
        (testing "it keeps up with the edits, which are not saved"
          (edit file 2 (str "-- new\n" stricter))
          (let [[d & more] (shown file)]
            (is (empty? more))
            (is (= [2 "locked"] ((juxt :severity :code) d)))
            (is (str/starts-with? (:message d) "LOCKED  pushed, since the last commit\n- require some: xs.length > 0\n+ require some: xs.length > 5\n")))
          (is (= 1 (count (lenses file))))
          (is (str/starts-with? (second (first (lenses file))) "LOCKED ")))
        (testing "which way it goes comes later, from a run of its own"
          (when (z3/find-z3)
            (let [said (loop [n 0]
                         (let [m (:message (first (shown file)))]
                           (if (or (< 300 n) (str/includes? (str m) "accepts less")) m (do (Thread/sleep 100) (recur (inc n))))))]
              (is (str/includes? said "\naccepts less: callers must now meet it too\na call this no longer allows: ")))
            (testing "and stays while the change does"
              (edit file 2 (str "-- new\n-- newer\n" stricter))
              (is (str/includes? (:message (first (shown file))) "accepts less")))
            (edit file 2 (str "-- new\n" stricter))))
        (testing "while it does not parse, what was shown stays where its line went"
          (let [[[line title]] (lenses file)]
            (edit file 3 (str "-- new\nlet\n" stricter))
            (is (= [[(inc line) title]] (lenses file)))))
        (testing "a body is not shown"
          (edit file 4 (str/replace push-before "result := xs.length" "result := 1"))
          (is (empty? (shown file)))
          (is (empty? (lenses file))))
        (testing "what is gone is shown on the first line"
          (edit file 5 "-- nothing\n")
          (is (= [0] (map #(get-in % [:range :start :line]) (shown file))))
          (is (str/includes? (:message (first (shown file))) ", was line "))
          (is (empty? (lenses file))))
        (testing "a baseline that does not parse"
          (let [{:keys [status message]} (compare file {:text "class" :name "the last commit"})]
            (is (= "error" status))
            (is (str/starts-with? message "the last commit: "))
            (is (empty? (shown file)))))
        (testing "a candidate of nex-repair is compared with its file"
          (open candidate stricter)
          (is (= ["to-decide" 1 0 "1 locked change to contracts since it.nex"]
                 ((juxt :status :locked :proposed :message) (compare candidate {}))))
          (is (= 1 (count (shown candidate))))
          (is (= "off" (:status (compare candidate {:off true}))))
          (is (empty? (shown candidate))))
        (testing "nothing to compare with"
          (is (= "no-baseline" (:status (compare file {})))))
        (say {:id 9999 :method "shutdown"})
        (say {:method "exit"})
        (is (= 0 (deref server 20000 :late)))
        (finally
          (.close client)
          (reset! lsp/protocol-out old)
          (run! #(.delete ^java.io.File %) (reverse (file-seq dir))))))))
