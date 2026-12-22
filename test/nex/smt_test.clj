(ns nex.smt-test
  "Z3 as the second prover for `nex verify` (step 6): the translation to
   SMT-LIB (nex.smt), running Z3 and reading its answers (nex.z3), and what
   nex verify does with them. The tests that need Z3's own answers run only
   where Z3 is found; the rest use a stand-in that answers as it is told."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [nex.interpreter :as i]
            [nex.parser :as p]
            [nex.ranges :as r]
            [nex.smt :as smt]
            [nex.typechecker :as tc-checker]
            [nex.verify :as v]
            [nex.z3 :as z3]))

(defn- expr
  "Nex expression SRC, parsed."
  [src]
  (-> (p/ast (str "let __x := " src)) :statements first :value))

(defn- tr [sorts src]
  (smt/translate {:sorts sorts} (expr src)))

;; ---------------------------------------------------------------------------
;; The translation

(deftest literals
  (is (= "(- 5)" (:term (tr {} "-5")))
      "a negative literal is the negation of 5, which may overflow only for MIN")
  (is (= "\"a\"\"b\"" (smt/string-literal "a\"b")))
  (is (= "\"\\u{5c}u{41}\"" (smt/string-literal "\\u{41}"))
      "a backslash cannot start an escape")
  (is (= "\"\\u{1f600}\"" (smt/string-literal "\uD83D\uDE00"))
      "a character Java holds as two is one")
  (is (= "\"\\u{e9}\"" (smt/string-literal "é")))
  (is (nil? (smt/string-literal (String. (Character/toChars 0xE0001))))
      "Z3 holds no character past U+2FFFF"))

(deftest operators
  (let [ints {"x" :int "y" :int}]
    (testing "arithmetic must fit in 64 bits"
      (is (= {:sort :int :term "(+ |x| |y|)" :safe "(int64 (+ |x| |y|))"} (tr ints "x + y"))))
    (testing "division rounds toward zero, and raises for 0 and MIN / -1"
      (is (= {:sort :int :term "(nex-div |x| |y|)"
              :safe "(and (not (= |y| 0)) (int64 (nex-div |x| |y|)))"}
             (tr ints "x / y")))
      (is (= {:sort :int :term "(nex-mod |x| |y|)" :safe "(not (= |y| 0))"} (tr ints "x % y"))))
    (testing "the right side of `and` runs only when the left is true"
      (is (= "(=> (not (= |y| 0)) (and (not (= |y| 0)) (int64 (nex-div |x| |y|))))"
             (:safe (tr ints "y /= 0 and x / y /= 0")))))
    (testing "and of `or` only when it is false"
      (is (str/starts-with? (:safe (tr ints "y = 0 or x / y > 1")) "(=> (not (= |y| 0))")))
    (testing "strings"
      (let [strs {"s" :str "t" :str}]
        (is (= {:sort :int :term "(str.len |s|)" :safe nil} (tr strs "s.length")))
        (is (= {:sort :str :term "(str.++ |s| |t|)" :safe nil} (tr strs "s + t")))
        (is (= "(not (= |s| \"\"))" (:term (tr strs "s /= \"\""))))
        (is (= {:sort :int :term "(str.indexof |s| |t| 0)" :safe nil} (tr strs "s.index_of(t)")))
        (is (= "(str.contains |s| |t|)" (:term (tr strs "s.contains(t)"))))
        (is (= "(str.prefixof |t| |s|)" (:term (tr strs "s.starts_with(t)"))))
        (is (= "(str.suffixof |t| |s|)" (:term (tr strs "s.ends_with(t)"))))))
    (testing "char_at and substring raise for a position outside the string"
      (let [sorts {"s" :str "i" :int "j" :int}]
        (is (= {:sort :char :term "(str.at |s| |i|)" :safe "(and (<= 0 |i|) (< |i| (str.len |s|)))"}
               (tr sorts "s.char_at(i)")))
        (is (= {:sort :str :term "(str.substr |s| |i| (- |j| |i|))"
                :safe "(and (<= 0 |i|) (<= |i| |j|) (<= |j| (str.len |s|)))"}
               (tr sorts "s.substring(i, j)")))))
    (testing "Chars, by code point"
      (is (= "(str.< \"a\" \"b\")" (:term (tr {} "#a < #b"))))
      (is (= "(str.<= \"b\" \"a\")" (:term (tr {} "#a >= #b"))))
      (is (= "(str.< \"b\" \"a\")" (:term (tr {} "#a > #b"))))
      (is (nil? (tr {} "#200000 = #a")) "Z3 holds no character past U+2FFFF"))))

(deftest what-is-not-translated
  (let [sorts {"x" :int "s" :str "t" :str "b" :bool}]
    (doseq [src ["x > 0.5"               ; a Real
                 "s < t"                 ; Nex orders strings by UTF-16 units
                 "s.to_upper = t"        ; a feature call
                 "is_ok(x)"              ; a function call
                 "y > 0"                 ; a name with no sort
                 "x + s = t"             ; Integer and String joined
                 "x = b"                 ; two sorts compared
                 "x.to_string(16) = s"   ; a base is not followed
                 "s.trim = t"]]          ; needs a fact, which a call's goal cannot hold
      (is (nil? (:sort (tr sorts src))) src))))

(deftest conversions
  (let [sorts {"x" :int "y" :int "s" :str "b" :bool "c" :char}]
    (is (= "(nex-int-string |x|)" (:term (tr sorts "x.to_string"))))
    (is (= "(ite |b| \"true\" \"false\")" (:term (tr sorts "b.to_string"))))
    (is (= "(str.to_code |c|)" (:term (tr sorts "c.to_integer"))))
    (is (= "|s|" (:term (tr sorts "s.to_string"))))
    (is (= "(ite (< |x| |y|) |y| |x|)" (:term (tr sorts "x.max(y)"))))
    (testing "what may raise"
      (is (= "(int64 (abs |x|))" (:safe (tr sorts "x.abs")))
          "`abs` of the least Integer overflows")
      (is (= "(nex-plain-integer |s|)" (:safe (tr sorts "s.to_integer")))
          "a String raises unless it is a plain integer, which is all that is followed"))
    (testing "the conversions are defined only where a query uses them"
      (is (str/includes? (smt/preamble-for "(assert (= (nex-int-string |x|) |s|))") "nex-digit-count"))
      (is (= smt/preamble (smt/preamble-for "(assert (> |x| 0))"))))))

(deftest a-query
  (let [q (smt/query {:ranges {"a" (r/int-range 0 9) "b" r/any-integer "z" (r/int-range 1 1)}
                      :goal (expr "a <= b")
                      :facts {(r/condition-key (expr "a < b")) true
                              (r/condition-key (expr "is_ok(a)")) true}})]
    (testing "the ranges, the facts it can translate, and the opposite of the goal"
      (is (= ["a" "b"] (:names q)))
      (is (str/includes? (:script q) "(declare-const |a| Int)"))
      (is (str/includes? (:script q) "(assert (<= 0 |a|))"))
      (is (str/includes? (:script q) "(assert (< |a| |b|))"))
      (is (str/includes? (:script q) "(assert (not (<= |a| |b|)))")))
    (testing "a fact it cannot translate is left out, and so is a name nothing reads"
      (is (not (str/includes? (:script q) "is_ok")))
      (is (not (str/includes? (:script q) "|z|")))))
  (testing "a condition known false"
    (is (str/includes? (:script (smt/query {:ranges {"a" r/any-integer}
                                            :goal (expr "a /= 0")
                                            :facts {(r/condition-key (expr "a = 0")) false}}))
                       "(assert (not (= |a| 0)))")))
  (testing "a known condition in the goal is its value"
    (is (str/includes? (:script (smt/query {:ranges {"a" r/any-integer}
                                            :goal (expr "a > 0 and is_ok(a)")
                                            :known {(r/condition-key (expr "is_ok(a)")) true}}))
                       "(assert (not (and (> |a| 0) true)))")))
  (testing "no query for a goal it cannot translate"
    (is (nil? (smt/query {:ranges {"a" r/any-integer} :goal (expr "is_ok(a)")})))))

(deftest string-ranges-as-facts
  (is (= ["(or (= |s| \"\") (= |s| \"ab\") false)"]
         (smt/range-facts "s" (r/string-values ["ab" ""]))))
  (is (= ["(<= 1 (str.len |s|))" "(<= (str.len |s|) 9223372036854775807)" "(<= (str.len |s|) 2147483647)"
          "(not (= |s| \"ab\"))"]
         (smt/range-facts "s" (r/string-range (r/int-range 1 Long/MAX_VALUE) ["ab"]))))
  (is (= ["(<= (- 3) |n|)" "(<= |n| 3)" "(not (= |n| 0))"]
         (smt/range-facts "n" (r/without (r/int-range -3 3) 0)))))

;; ---------------------------------------------------------------------------
;; Reading Z3's answers

(deftest reading-answers
  (let [out (str "nex-query-0\nunsat\n(error \"line 9 column 10: model is not available\")\n"
                 "nex-query-1\nsat\n((|a| 0) (|b| (- 3)) (|s| \"x\"\"y\\u{1f600}\") (|ok| false))\n"
                 "nex-query-2\nunknown\n"
                 "nex-query-3\n(error \"line 3 column 113: unknown constant def:sum_to (Int) \")\nunsat\n")]
    (is (= [{:status :unsat}
            {:status :sat :model {"a" 0 "b" -3 "s" "x\"y\uD83D\uDE00" "ok" false}}
            {:status :unknown}
            {:status :unknown}
            {:status :unknown}]
           (z3/read-answers out 5))
        "a query with no answer is unknown, and so is one with an error before its answer")))

(deftest an-error-in-a-query-is-never-a-proof
  ;; Z3 answers unsat here: it reads the definition's name, not its body
  (when-let [path (:path (z3/find-z3))]
    (is (= [{:status :unknown}]
           (z3/check path [{:script (str "(define-funs-rec ((|def:f| ((|n| Int)) Int)) ((|def:g| |n|)))\n"
                                         "(assert (not (= (|def:f| 3) 12)))")
                            :names []}])))))

(deftest a-batch-asks-each-query-on-its-own
  (let [script (z3/batch-script [{:script "(assert true)" :names ["a"]} {:script "(assert false)" :names []}])]
    (is (str/starts-with? script (str "(reset)\n(echo \"nex-query-0\")\n(set-option :rlimit " z3/rlimit ")\n" smt/preamble "\n(assert true)")) "no conversions where the query uses none")
    (is (= 2 (count (re-seq #"\(reset\)" script))))
    (is (not (str/includes? script "(push")) "each query starts afresh, not inside a push")
    (is (str/includes? script "(assert false)\n(check-sat)\n(echo \"nex-end\")\n(exit)")
        "no values are asked for when there are no names")
    (is (str/includes? (z3/batch-script [{:script "(assert (str.contains |s| \"a\"))" :names []}])
                       (str "(set-option :rlimit " z3/string-rlimit ")"))
        "a query over a String's features has a smaller limit")
    (let [real "(assert (fp.lt |x| |y|))"
          limit-of (fn [script] (parse-long (second (re-find #":rlimit (\d+)" (z3/batch-script [{:script script :names []}])))))]
      (is (= z3/rlimit (limit-of real)))
      (is (= z3/rlimit (limit-of (str real "(assert (str.contains |s| \"a\"))"))
             (limit-of (str real "(assert (= (nex-int-string |n|) |s|))"))
             (limit-of (str real "(assert (select |#keys:1| |s|))")))
          "but one about Reals has the full limit, whatever else it uses")
      (is (= z3/collection-rlimit (limit-of "(assert (select |#keys:1| |s|))")))
      (is (= z3/quantifier-rlimit (limit-of (str real "(assert (forall ((i Int)) (> i 0)))")))
          "except with a quantifier"))
    (let [script (z3/batch-script [{:script "(assert (= (nex-int-string |n|) |s|))" :names []}])]
      (is (str/includes? script (str "(set-option :rlimit " z3/conversion-rlimit ")"))
          "and one that converts, a limit of its own")
      (is (str/includes? script "(define-fun nex-int-string")
          "with the conversions defined"))))

;; ---------------------------------------------------------------------------
;; A stand-in for Z3

(defn- stand-in
  "A program that answers like Z3 would: ANSWER (unsat, sat or unknown) to
   every query, with the values in MODEL after sat. Removed after F runs."
  [answer model f]
  (let [file (java.io.File/createTempFile "z3-stand-in" ".sh")]
    (try
      (spit file (str "#!/bin/sh\n"
                      "if [ \"$1\" = --version ]; then echo 'Z3 version 0.0.0 - 64 bit'; exit 0; fi\n"
                      "grep -o 'nex-query-[0-9]*' | while read m; do echo \"$m\"; echo " answer "; "
                      (if model (str "echo '" model "'; ") "")
                      "done\necho nex-end\n"))
      (.setExecutable file true)
      (f (.getPath file))
      (finally (.delete file)))))

(def ^:private span
  "function span(low, high: Integer): Integer
  require
    ordered: low <= high
  do
    result := high - low
  end
")

(defn- verified
  "The clauses of the calls in SRC, verified with Z3 at Z3-PATH."
  [src z3-path]
  (let [result (tc-checker/type-check (p/ast src) {:call-sites? true})]
    (is (:success result) (str (mapv tc-checker/format-type-error (:errors result))))
    (mapcat :clauses (v/verify-call-sites (:call-sites result) (:purity result) (:effects result) z3-path))))

(def ^:private related
  (str span "
function f(a, b: Integer)
  do
    if a < b then
      print(span(a, b))
    end
  end
"))

(deftest what-nex-verify-does-with-the-answers
  (when-not (str/starts-with? (str/lower-case (System/getProperty "os.name")) "windows")
    (testing "without Z3, ranges alone"
      (is (= [:unknown] (map :result (verified related nil)))))
    (testing "unsat proves the call"
      (stand-in "unsat" nil
                (fn [path]
                  (let [[c] (verified related path)]
                    (is (= :proved (:result c)))
                    (is (= "proved by Z3" (v/reason-text c)))))))
    (testing "sat leaves it unknown, with the values Z3 found"
      (stand-in "sat" "((|a| 5) (|b| 3))"
                (fn [path]
                  (let [[c] (verified related path)]
                    (is (= :unknown (:result c)))
                    (is (str/includes? (v/reason-text c) "Z3 finds it fails when a is 5, b is 3"))))))
    (testing "unknown changes nothing"
      (stand-in "unknown" nil
                (fn [path] (is (= [:unknown] (map :result (verified related path)))))))
    (testing "a Z3 that cannot be run changes nothing"
      (is (= [:unknown] (map :result (verified related "/no/such/z3")))))
    (testing "nor one that ends without reading what it is asked"
      (let [file (java.io.File/createTempFile "z3-quits" ".sh")]
        (try
          (spit file "#!/bin/sh\nexit 3\n")
          (.setExecutable file true)
          (is (nil? (z3/check (.getPath file) (repeat 100 {:script (apply str (repeat 10000 ";"))})))
              "each batch more than a pipe holds, so writing it fails")
          (is (= [:unknown] (map :result (verified related (.getPath file)))))
          (finally (.delete file)))))
    (testing "a batch stopped for taking too long loses only its own queries"
      (let [file (java.io.File/createTempFile "z3-slow" ".sh")]
        (try
          (spit file (str "#!/bin/sh\n"
                          "input=$(cat)\n"
                          "case \"$input\" in *slow-query*) exec sleep 20;; esac\n"
                          "echo \"$input\" | grep -o 'nex-query-[0-9]*' | while read m; do echo \"$m\"; echo unsat; done\necho nex-end\n"))
          (.setExecutable file true)
          (with-redefs [nex.z3/batch-seconds 3]
            (let [answers (z3/check (.getPath file)
                                    (concat (repeat 40 {:script "(assert true)"})
                                            [{:script "; slow-query"}]))]
              (is (= 41 (count answers)))
              (is (every? #(= :unsat (:status %)) (take 40 answers)))
              (is (= :unknown (:status (last answers)))))
            (is (nil? (z3/check (.getPath file) [{:script "; slow-query"}]))
                "and when every batch is stopped, Z3 could not be run"))
          (finally (.delete file)))))
    (testing "a call ranges prove is not asked"
      (stand-in "sat" "((|a| 5))"
                (fn [path]
                  (is (= [:proved] (map :result (verified (str span "print(span(1, 2))") path)))))))))

;; ---------------------------------------------------------------------------
;; A Z3 that crashes

(def ^:private windows?
  (str/starts-with? (str/lower-case (System/getProperty "os.name")) "windows"))

(defn- with-program
  "F given the path of an executable shell script BODY, in a folder of its
   own, $dir in the script; a line is added to $dir/runs for each run that
   is asked something. The folder is removed after."
  [body f]
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory
                      "z3-crash" (make-array java.nio.file.attribute.FileAttribute 0)))
        file (java.io.File. dir "z3")]
    (try
      (spit file (str "#!/bin/sh\ndir=$(dirname \"$0\")\n"
                      "if [ \"$1\" = --version ]; then echo 'Z3 version 0.0.0 - 64 bit'; exit 0; fi\n"
                      "echo run >> \"$dir/runs\"\n"
                      body))
      (.setExecutable file true)
      (f (.getPath file))
      (finally
        (doseq [x (.listFiles dir)] (.delete ^java.io.File x))
        (.delete dir)))))

(defn- runs-of [path]
  (count (str/split-lines (slurp (java.io.File. (.getParentFile (java.io.File. ^String path)) "runs")))))

(def ^:private obeys
  "A stand-in that does what comments in its input say: `; say TEXT` prints
   it, `; crash` ends the program at once, and `; crash-once NAME` does the
   first time it is read."
  (str "while IFS= read -r line; do\n"
       "  case \"$line\" in\n"
       "    '(echo \"'*) m=${line#*\\\"}; echo \"${m%%\\\"*}\";;\n"
       "    '; say '*) echo \"${line#; say }\";;\n"
       "    '; crash') kill -9 $$;;\n"
       "    '; crash-once '*) f=\"$dir/once-${line#; crash-once }\"; if [ ! -e \"$f\" ]; then : > \"$f\"; kill -9 $$; fi;;\n"
       "  esac\n"
       "done\n"))

(defn- numbered
  "A query answered with its own number N, so that an answer given to
   another query is seen; BEFORE and AFTER are what else its script says."
  ([n] (numbered n "" ""))
  ([n before after] {:script (str before "; say sat\n; say ((|n| " n "))\n" after) :names []}))

(defn- number [n] {:status :sat :model {"n" n}})

(def ^:private crashed {:status :unknown :crashed? true})

(deftest what-a-crash-left-is-asked-again
  (when-not windows?
    (testing "a crash before, and after, the answer is printed"
      (doseq [[before after] [["; crash-once a\n" ""] ["" "; crash-once a\n"]]
              at [0 4 9]]
        (with-program obeys
          (fn [path]
            (is (= (map number (range 10))
                   (z3/check path (for [i (range 10)]
                                    (if (= i at) (numbered i before after) (numbered i))))))
            (is (= (if (= at 9) 2 3) (runs-of path))
                "the one it was at, and those after it, if any")))))
    (testing "a query it always crashes on is unknown, and the others are answered"
      (with-program obeys
        (fn [path]
          (is (= (for [i (range 90)] (if (#{0 1 50 89} i) crashed (number i)))
                 (z3/check path (for [i (range 90)]
                                  (if (#{0 1 50 89} i) (numbered i "; crash\n" "") (numbered i)))))))))
    (testing "an answer printed before each crash is not relied on"
      (with-program obeys
        (fn [path] (is (= [crashed (number 1)] (z3/check path [(numbered 0 "" "; crash\n") (numbered 1)]))))))
    (testing "a crash while it is still being told the rest, more than a pipe holds"
      (with-program obeys
        (fn [path]
          (let [filler (apply str (repeat 3000 "; nothing to do\n"))]
            (is (= (map number (range 12))
                   (z3/check path (for [i (range 12)]
                                    (numbered i (if (= i 1) "; crash-once a\n" "") filler)))))))))
    (testing "a run without a crash is not repeated, whatever the answers"
      (with-program obeys
        (fn [path]
          (is (= [:unknown :unknown (:status (number 2))]
                 (map :status (z3/check path [{:script "; say unknown" :names []}
                                              {:script "; say (error \"no\")\n; say unsat" :names []}
                                              (numbered 2)]))))
          (is (= 1 (runs-of path))))))
    (testing "one that ends before the first query, twice, is not asked for each"
      (with-program "exit 3\n"
        (fn [path]
          (is (nil? (z3/check path (map numbered (range 30)))))
          (is (= 2 (runs-of path))))))))

(deftest random-crashes-change-no-answer
  (when-not windows?
    (doseq [seed (range 25)]
      (let [rnd (java.util.Random. seed)
            kinds (vec (for [_ (range (inc (.nextInt rnd 60)))]
                         (case (.nextInt rnd 12) 0 :always 1 :once-before 2 :once-after :fine)))]
        (with-program obeys
          (fn [path]
            (is (= (map-indexed (fn [i kind] (if (= :always kind) crashed (number i))) kinds)
                   (z3/check path (map-indexed (fn [i kind]
                                                 (let [once (str "; crash-once " i "\n")]
                                                   (case kind
                                                     :always (numbered i "; crash\n" "")
                                                     :once-before (numbered i once "")
                                                     :once-after (numbered i "" once)
                                                     (numbered i))))
                                               kinds)))
                (str "seed " seed ": " kinds))))))))

(defn- cut-short
  "A stand-in that runs PROGRAM and passes on what it prints, but the first
   time only the first N bytes."
  [program n]
  (str "if [ -e \"$dir/cut\" ]; then exec " program " \"$@\"; fi\n"
       ": > \"$dir/cut\"\n"
       program " \"$@\" | head -c " n "\n"))

(deftest an-answer-cut-short-anywhere-is-asked-again
  (when-not windows?
    (let [answer "nex-query-0\nunsat\nnex-query-1\nsat\n((|a| 1234) (|b| (- 56)))\nnex-query-2\nunknown\nnex-end\n"
          queries [{:script "; say unsat" :names []}
                   {:script "; say sat\n; say ((|a| 1234) (|b| (- 56)))" :names []}
                   {:script "; say unknown" :names []}]
          expected [{:status :unsat} {:status :sat :model {"a" 1234 "b" -56}} {:status :unknown}]]
      (with-program obeys
        (fn [obeying]
          (is (= expected (z3/check obeying queries)))
          (doseq [n (range (inc (count answer)))]
            (with-program (cut-short obeying n)
              (fn [path] (is (= expected (z3/check path queries)) (str "after " n " bytes"))))))))))

(deftest a-crash-is-said-in-the-report
  (when-not windows?
    (let [file (java.io.File/createTempFile "crash" ".nex")]
      (try
        (spit file "function twice(n: Integer): Integer
  require
    small: n < 10 and n > 0
  do
    result := n + n
  ensure
    more: result > n
  end
")
        (with-program (str "while IFS= read -r line; do\n"
                           "  case \"$line\" in\n"
                           "    *nex-query-*) echo \"$line\" | grep -o 'nex-query-[0-9]*';;\n"
                           "    '(check-sat'*) kill -9 $$;;\n"
                           "  esac\ndone\n")
          (fn [path]
            (with-redefs [z3/find-z3 (constantly {:path path :from :env})]
              (let [report (with-out-str (v/verify-file (.getPath file) {}))]
                (is (str/includes? report "Z3 crashed on it, twice, and gave no answer") report)))))
        (finally (.delete file))))))

(deftest finding-z3
  (let [file (java.io.File/createTempFile "z3-test" "")]
    (try
      (.setExecutable file true)
      (is (= {:path (.getPath file) :from :env} (z3/find-z3 (.getPath file))))
      (testing "a path that is no program is passed over"
        (is (not= :env (:from (z3/find-z3 "/no/such/z3")))))
      (finally (.delete file)))))

;; ---------------------------------------------------------------------------
;; With Z3 itself

(def ^:private real-z3
  (delay (when-let [{:keys [path]} (z3/find-z3)]
           (when (z3/version path) path))))

(defmacro ^:private with-z3
  "BODY, with Z3's path bound to PATH-SYM, where Z3 is found."
  [[path-sym] & body]
  `(if-let [~path-sym @real-z3]
     (do ~@body)
     (println "Z3 was not found: skipping a test that needs it")))

(deftest z3-cut-short-answers-the-same
  (when-let [path (and (not windows?) @real-z3)]
    (let [queries (for [i (range 12)]
                    {:script (str "(declare-const |n| Int)\n(assert (= (* 7 |n|) " (* i 7) "))\n"
                                  (when (zero? (mod i 3)) "(assert (< |n| 0))"))
                     :names ["n"]})
          expected (z3/check path queries)]
      (is (= (for [i (range 12)] (if (zero? (mod i 3)) {:status :unsat} (number i))) expected))
      (doseq [n (range 0 700 23)]
        (with-program (cut-short path n)
          (fn [cut] (is (= expected (z3/check cut queries)) (str "after " n " bytes"))))))))

(deftest z3-proves-what-ranges-cannot
  (with-z3 [path]
    (testing "one variable related to another"
      (is (= [:proved] (map :result (verified related path)))))
    (testing "an argument that is an expression"
      (is (= [:proved] (map :result (verified (str span "
function f(a, b: Integer)
  require
    small: a >= 0 and b >= 0 and a <= 100 and b <= 100
  do
    print(span(a, a + b))
  end
") path)))))
    (testing "lengths"
      (is (= [:proved] (map :result (verified (str span "
function g(name, other: String)
  do
    if name.length > other.length then
      print(span(other.length, name.length))
    end
  end
") path)))))
    (testing "a call that may fail is not proved, and Z3 says when"
      (let [[c] (verified (str span "function f(a, b: Integer) do print(span(a, b)) end") path)]
        (is (= :unknown (:result c)))
        (is (str/includes? (v/reason-text c) "Z3 finds it fails when"))))
    (testing "overflow is not overlooked"
      (is (= [:unknown] (map :result (verified (str span "
function f(a, b: Integer)
  require
    positive: b > 0
  do
    print(span(a, a + b))
  end
") path)))))
    (testing "String features"
      (is (= [:proved :proved] (map :result (verified "
function initial(name: String): Char
  require
    starts_a: name.char_at(0) = #a
  do
    result := name.char_at(0)
  end

function tail(name: String): String
  require
    has_dot: name.index_of(\".\") >= 0
  do
    result := name
  end

function f(text: String)
  do
    if text.starts_with(\"ab\") then
      print(initial(text))
    end
    if text.ends_with(\"x.\") then
      print(tail(text))
    end
  end
" path))))
      (is (= [:unknown] (map :result (verified "
function initial(name: String): Char
  require
    starts_a: name.char_at(0) = #a
  do
    result := name.char_at(0)
  end

function f(text: String)
  do
    if text.contains(\"a\") then
      print(initial(text))
    end
  end
" path))))
      (testing "and Z3's values are shown whatever else the reason says"
        (let [[c] (verified "
function tail(name: String): String
  require
    has_dot: name.contains(\".\")
  do
    result := name
  end

function f(text: String)
  do
    print(tail(text))
  end
" path)]
          (is (str/includes? (v/reason-text c) "nothing here shows"))
          (is (str/includes? (v/reason-text c) "Z3 finds it fails when text is")))))
    (testing "conversions"
      (is (= [:proved :proved :proved :proved] (map :result (verified "
function show(s: String): String
  require
    not_empty: s.length > 0
  do
    result := s
  end

function within(x, limit: Integer): Boolean
  require
    close: x.abs <= limit
  do
    result := true
  end

function pick(low, high: Integer): Integer
  require
    ordered: low <= high
  do
    result := low
  end

function caller(n: Integer, t: String): Integer
  do
    print(show(n.to_string))
    print(show(true.to_string))
    if n > -5 and n < 5 then
      print(within(n, 5))
    end
    result := pick(n.min(3), n.max(3))
  end
" path))))
      (testing "and a negative number's text starts with `-`"
        (is (= [:proved] (map :result (verified "
function negative_text(s: String): String
  require
    signed: s.starts_with(\"-\")
  do
    result := s
  end

function caller(n: Integer)
  do
    if n < 0 then
      print(negative_text(n.to_string))
    end
  end
" path)))))
      (testing "and a String that is no number raises"
        (is (= [:unknown] (map :result (verified "
function parsed(s: String): String
  require
    any: s.to_integer >= 0 or s.to_integer < 0
  do
    result := s
  end

function caller(t: String)
  do
    print(parsed(t))
  end
" path)))))
      ;; In a contract `abs` is exact (docs/proposals/unbounded-contracts.md):
      ;; it raises only where its value is used as an Integer.
      (testing "and `abs` of the least Integer is not overlooked"
        (is (= [:unknown] (map :result (verified "
function within(x, limit: Integer): Boolean
  require
    close: x.abs.to_string /= \"\"
  do
    result := true
  end

function caller(n: Integer)
  do
    print(within(n, 5))
  end
" path))))
        (is (= [:proved] (map :result (verified "
function within(x, limit: Integer): Boolean
  require
    close: x.abs >= 0
  do
    result := true
  end

function caller(n: Integer)
  do
    print(within(n, 5))
  end
" path))))))
    (testing "division rounds toward zero"
      ;; -7 / 2 is -3 in Nex, -4 in SMT-LIB's own `div`.
      (is (= [:proved] (map :result (verified "
function f(n: Integer)
  require
    is_minus_three: n / 2 = -3
  do
  end

function g(m: Integer)
  require
    seven: m = -7
  do
    f(m)
  end
" path)))))))

;; Each answer Z3 gives is compared with running the condition for every
;; value in small ranges: a proof must hold for each, and raise for none.

(defn- run-node [state node]
  (case (:type node)
    (:integer :boolean) (:value node)
    :identifier (get state (:name node))
    :unary (i/apply-unary-op (:operator node) (run-node state (:expr node)))
    :binary (let [{:keys [operator left right]} node]
              (case operator
                "and" (and (run-node state left) (run-node state right))
                "or" (or (run-node state left) (run-node state right))
                "implies" (if (run-node state left) (run-node state right) true)
                (i/apply-binary-op operator (run-node state left) (run-node state right))))))

(defn- id [n] {:type :identifier :name n})
(defn- lit [v] {:type :integer :value v})
(defn- bin [op l rt] {:type :binary :operator op :left l :right rt})

(defn- int-expr [depth]
  (if (zero? depth)
    (gen/one-of [(gen/elements [(id "x") (id "y")])
                 (gen/fmap lit (gen/elements [-2 -1 0 1 2 Long/MAX_VALUE Long/MIN_VALUE]))])
    (let [sub (int-expr (dec depth))]
      (gen/frequency [[2 (int-expr 0)]
                      [3 (gen/let [op (gen/elements ["+" "-" "*" "/" "%"]) l sub rt sub] (bin op l rt))]
                      [1 (gen/fmap (fn [e] {:type :unary :operator "-" :expr e}) sub)]]))))

(defn- condition [depth]
  (let [ints (int-expr 2)]
    (if (zero? depth)
      (gen/let [op (gen/elements ["=" "/=" "<" "<=" ">" ">="]) l ints rt ints] (bin op l rt))
      (let [sub (condition (dec depth))]
        (gen/frequency [[2 (condition 0)]
                        [2 (gen/let [op (gen/elements ["and" "or" "implies"]) l sub rt sub] (bin op l rt))]])))))

(def ^:private small-ranges
  [(r/int-range -3 3) (r/int-range 0 2) (r/int-range -2 -1) (r/int-range 1 1)
   (r/int-range (- Long/MAX_VALUE 1) Long/MAX_VALUE) (r/int-range Long/MIN_VALUE (+ Long/MIN_VALUE 1))])

(defn- values-of [{:keys [lo hi]}] (map #(+ lo %) (range (inc (-' hi lo)))))

(deftest z3-proofs-hold-for-every-value
  (with-z3 [path]
    (let [cases (gen/sample (gen/tuple (gen/elements small-ranges) (gen/elements small-ranges) (condition 1))
                            300)
          queries (vec (keep (fn [[rx ry node]]
                               (when-let [q (smt/query {:ranges {"x" rx "y" ry} :goal node})]
                                 [[rx ry node] q]))
                             cases))
          answers (z3/check path (map second queries))]
      (is (= (count queries) (count answers)))
      (doseq [[[[rx ry node] _] {:keys [status]}] (map vector queries answers)
              :when (= :unsat status)
              x (values-of rx)
              y (values-of ry)]
        (is (= true (try (run-node {"x" x "y" y} node) (catch Exception _ :raised)))
            [node x y]))
      (testing "and some are proved, so the test tests something"
        (is (< 10 (count (filter #(= :unsat (:status %)) answers))))))))

(deftest what-is-not-asked
  (when-not (str/starts-with? (str/lower-case (System/getProperty "os.name")) "windows")
    (testing "a callee's name that is no parameter means something else in the caller"
      (is (contains? (set (tree-seq coll? seq (#'v/with-arguments (expr "n < limit") {"n" {:node (expr "a")}})))
                     [:type :nex.verify/not-translated]))
      (stand-in "unsat" nil
                (fn [path]
                  (is (= [:unknown] (map :result (verified "
let limit := 10

function f(n: Integer)
  require
    below: n < limit
  do
  end

function g(limit, a: Integer)
  do
    if a < limit then
      f(a)
    end
  end
" path)))))))
    (testing "a call that fails is never asked"
      (stand-in "unsat" nil
                (fn [path]
                  (is (= [:failed] (map :result (verified (str span "
function f()
  do
    let k := 5
    print(span(k, 3))
  end
") path)))))))))

(deftest a-known-false-condition-in-the-goal
  (is (str/includes? (:script (smt/query {:ranges {"a" r/any-integer}
                                          :goal (expr "a > 0 or is_ok(a)")
                                          :known {(r/condition-key (expr "is_ok(a)")) false}}))
                     "(assert (not (or (> |a| 0) false)))")))

(deftest an-argument-is-put-in-once
  ;; `ch.length` with `ch` given `ch.to_string`: the argument names `ch`
  ;; too, as the caller's `ch`, and must not be replaced again.
  (is (= (r/condition-key (expr "ch.to_string.length = 1"))
         (r/condition-key (#'v/with-arguments (expr "ch.length = 1") {"ch" {:node (expr "ch.to_string")}})))))
