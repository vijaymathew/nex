(ns nex.prove-conversions-test
  "Proving routines with conversions (nex.prove, nex.smt,
   docs/proposals/static-contracts.md, step 11.1): an Integer's
   `to_string`, `abs`, `min` and `max`, a String's `to_integer`, `trim` and
   `to_string`, a Boolean's and a Char's `to_string`, and a Char's
   `to_integer`. Each proof is checked by running the routine on values at
   the edges: the least and greatest Integer, strings Nex parses in ways
   nex verify does not follow, and whitespace that is not ASCII. These
   tests run only where Z3 is found."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [nex.confirm :as confirm]
            [nex.eval :as e]
            [nex.verify :as v]
            [nex.z3 :as z3]))

(def ^:private real-z3
  (delay (when-let [{:keys [path]} (z3/find-z3)]
           (when (z3/version path) path))))

(defmacro ^:private with-z3
  [[path-sym] & body]
  `(if-let [~path-sym @real-z3]
     (do ~@body)
     (println "Z3 was not found: skipping a test that needs it")))

(def ^:private integers
  [Long/MIN_VALUE (inc Long/MIN_VALUE) -1000 -10 -9 -1 0 1 9 10 99 100 999 1000
   (dec Long/MAX_VALUE) Long/MAX_VALUE])

(def ^:private strings
  "Strings `to_integer` and `trim` treat in every way they can: digits,
   a sign, leading zeros, `_`, `0x`, spaces, a number too large, the least
   Integer (which Nex does not parse), digits of another script, and
   whitespace that is not ASCII."
  ["" " " "7" "-7" "007" " 12 " "1_000" "0x1f" "-" "--5" "x"
   "99999999999999999999" "9223372036854775807" "-9223372036854775808"
   "٣" "\t a  " " b "])

(defn- prepared [source]
  (let [f (java.io.File/createTempFile "conversions" ".nex")]
    (try
      (spit f source)
      (let [prep (e/prepare-file (.getPath f) {:call-sites? true})
            runner (confirm/runner prep (:routines prep))
            ;; r reads and changes nothing outside itself: one context
            ;; serves every run
            ctx ((:load runner))]
        (assoc prep :runner (assoc runner :load (constantly ctx))))
      (finally (.delete f)))))

(defn- obligations
  "The obligations of routine r in SOURCE, with what Z3 finds run."
  [source path]
  (let [prep (prepared source)]
    {:prep prep
     :obligations (:obligations (first (filter #(= "r" (:name (:routine %)))
                                               (v/prove-routines (:routines prep) path (:runner prep)))))}))

(defn- runs
  "Every run of r(n, s) over the edge values."
  [prep]
  (for [n integers s strings]
    (confirm/run-function (:runner prep) "r" {"n" n "s" s})))

(defn- routine [pre law]
  (str "function r(n: Integer, s: String): Boolean
  require
    pre: " pre "
  do
    result := true
  ensure
    law: " law "
  end
"))

(def ^:private laws
  [["n > -1000000" "n.abs >= 0 and (n.abs = n or n.abs = -n)"]
   ["true" "n.min(5) <= n.max(5) and (n.min(5) = n or n.min(5) = 5)"]
   ["true" "n.max(5) >= 5 and n.max(5) >= n"]
   ["true" "n.min(5) <= 5 and n.min(5) <= n"]
   ["true" "n.to_string.length >= 1"]
   ["true" "n.to_string.starts_with(\"-\") = (n < 0)"]
   ["true" "(n >= 0 and n < 10) implies n.to_string.length = 1"]
   ["true" "(n >= 0 and n < 1000) implies (\"#\" + n.to_string).length <= 4"]
   ["true" "n < 1000000000000000000 or n.to_string.length = 19"]
   ["n > -1000 and n < 1000" "n.to_string.to_integer = n"]
   ["true" "s.to_string = s"]
   ["true" "s.trim.length <= s.length"]
   ["true" "not s.trim.starts_with(\" \") and not s.trim.ends_with(\" \")"]
   ["true" "s.contains(s.trim)"]
   ["true" "not s.trim.ends_with(\"\\u{2003}\") and not s.trim.starts_with(\"\\u{9}\")"]
   ["true" "true.to_string.length = 4 and false.to_string = \"false\""]
   ["true" "#a.to_integer = 97 and #a.to_string = \"a\""]
   ["true" "\"42\".to_integer = 42 and \"-7\".to_integer = -7"]])

(deftest laws-are-proved-and-hold
  (with-z3 [path]
    (doseq [[pre law] laws
            :let [source (routine pre law)
                  {:keys [prep obligations]} (obligations source path)]]
      (testing law
        (is (seq obligations))
        (is (every? #(= :proved (:result %)) obligations)
            (mapv (juxt :kind :result :reason) obligations))
        (doseq [run (runs prep) o obligations]
          (is (not (confirm/breaks? o run)) [(:text run) (:message (:outcome run))]))))))

(deftest near-misses-are-not-proved
  (with-z3 [path]
    (doseq [law ["n.to_string.length >= 2"
                 "s.trim.length < s.length"
                 "(n >= 0 and n < 100) implies n.to_string.length = 1"
                 "s.trim = s"
                 "n.min(5) = 5"
                 ;; a no-break space is not whitespace to Java
                 "not s.trim.starts_with(\"\\u{a0}\")"
                 ;; each String and Integer has its own
                 "s.trim = \"x\".trim"
                 "n.to_string = (5).to_string"
                 "n.abs.to_string = (5).to_string"
                 "\"1_000\".to_integer = 1000 and false"]
            :let [{:keys [obligations]} (obligations (routine "true" law) path)]]
      (testing law
        (is (some #(= :ensure (:kind %)) obligations))
        (is (not-any? #(and (= :ensure (:kind %)) (= :proved (:result %))) obligations)
            (mapv (juxt :kind :result) obligations))))))

(deftest what-nex-does-not-parse-is-not-assumed
  (with-z3 [path]
    (testing "the least Integer's text does not parse back: Nex raises"
      (let [{:keys [prep obligations]} (obligations (routine "true" "n.to_string.to_integer = n") path)
            at-min (confirm/run-function (:runner prep) "r" {"n" Long/MIN_VALUE "s" ""})]
        (is (not-any? #(= :proved (:result %)) (filter #(= :ensure (:kind %)) obligations)))
        (is (= :fail (:status (:outcome at-min))))))
    (testing "nor does the text of one past the greatest"
      (let [{:keys [obligations]} (obligations (routine "true" "\"-9223372036854775808\".to_integer < 0") path)]
        (is (not-any? #(= :proved (:result %)) obligations))))
    (testing "a string with `_` or `0x` parses, but to a value nex verify does not follow"
      (doseq [text ["\"1_000\"" "\"0x10\"" "\" 5\""]]
        (let [{:keys [obligations]} (obligations (routine "true" (str text ".to_integer = 0")) path)]
          (is (not-any? #(= :proved (:result %)) obligations) text))))))

(deftest abs-of-the-least-integer-overflows
  (with-z3 [path]
    (let [source "function r(n: Integer, s: String): Integer
  do
    result := n.abs
  end

function q(a, b: Integer): Integer
  do
    result := (a - b).abs
  end
"
          prep (prepared source)
          found (into {} (for [p (v/prove-routines (:routines prep) path (:runner prep))]
                           [(:name (:routine p)) (mapv (juxt :kind :result :reason) (:obligations p))]))]
      (is (= [[:overflow :failed]] (mapv #(subvec % 0 2) (found "r"))))
      (is (str/includes? (nth (first (found "r")) 2) "-9223372036854775808"))
      (testing "an overflow in `a - b` is told from one in the `abs` of it"
        (is (= [[:overflow :failed] [:overflow :failed]] (mapv #(subvec % 0 2) (found "q"))))
        (is (not= (nth (first (found "q")) 2) (nth (second (found "q")) 2))))
      (testing "a run that overflows inside it does not break it"
        (let [{:keys [prep obligations]} (obligations "function r(n: Integer, s: String): Integer
  require
    positive: n > 0
  do
    result := (n + 1).abs
  end
" path)
              at-max (confirm/run-function (:runner prep) "r" {"n" Long/MAX_VALUE "s" ""})
              abs-o (first (filter #(= "abs" (:method (:node %))) obligations))]
          (is (= :proved (:result abs-o)))
          (is (= :fail (:status (:outcome at-max))))
          (is (not (confirm/breaks? abs-o at-max)))))
      (testing "of two written alike, the one that runs first"
        (let [{:keys [prep obligations]} (obligations "function r(n: Integer, s: String): Boolean
  do
    result := n.abs.to_string = n.abs.to_string
  end
" path)
              at-min (confirm/run-function (:runner prep) "r" {"n" Long/MIN_VALUE "s" ""})]
          (is (= [:failed :proved] (mapv :result obligations)))
          (is (confirm/breaks? (first obligations) at-min))
          (is (not (confirm/breaks? (second obligations) at-min)))))
      (testing "and is proved where it cannot happen"
        (let [{:keys [obligations]} (obligations (routine "n > -5 and n < 5" "n.abs < 1000000") path)]
          (is (every? #(= :proved (:result %)) obligations)))))))

;; ---------------------------------------------------------------------------
;; Random routines, each proof checked by running them

(def ^:private int-expr
  (gen/frequency
   [[3 (gen/elements ["n" "0" "1" "-1" "9" "10" "100"])]
    [4 (gen/elements ["n.abs" "n.min(10)" "n.max(-10)" "n.min(-n)" "n.to_string.length"
                      "s.trim.length" "s.length" "#a.to_integer" "s.index_of(n.to_string)"
                      "n.abs.to_string.length" "(n % 1000).to_string.to_integer"])]
    [1 (gen/elements ["n + 1" "n - n.abs" "n.max(0) - n.min(0)"])]]))

(def ^:private str-expr
  (gen/elements ["s" "s.trim" "n.to_string" "true.to_string" "s + n.to_string" "\"x\""
                 "n.abs.to_string" "#b.to_string"]))

(def ^:private condition
  (gen/recursive-gen
   (fn [inner]
     (gen/one-of [(gen/let [a inner] (str "not (" a ")"))
                  (gen/let [a inner b inner op (gen/elements ["and" "or" "implies"])]
                    (str "(" a ") " op " (" b ")"))]))
   (gen/one-of [(gen/let [a int-expr b int-expr op (gen/elements ["<" "<=" "=" ">="])]
                  (str a " " op " " b))
                (gen/let [a str-expr b str-expr op (gen/elements ["=" "/="])] (str a " " op " " b))
                (gen/let [a str-expr b str-expr f (gen/elements ["starts_with" "contains" "ends_with"])]
                  (str a "." f "(" b ")"))])))

(def ^:private routine-gen
  (gen/let [pre condition body condition post condition]
    (str "function r(n: Integer, s: String): Boolean
  require
    pre: " pre "
  do
    result := " body "
  ensure
    post: " post " or result = (" body ")
  end
")))

(def ^:private routine-count 40)

(deftest z3-proofs-with-conversions-hold-when-run
  (with-z3 [path]
    (let [counted (atom {})]
      (doseq [source (map #(gen/generate routine-gen 6 %) (range routine-count))
              :let [prep (try (prepared source) (catch Exception _ nil))]
              :when prep]
        (let [os (:obligations (first (filter #(= "r" (:name (:routine %)))
                                              (v/prove-routines (:routines prep) path))))
              proved (filter #(= :proved (:result %)) os)
              rs (runs prep)]
          (doseq [o proved]
            (swap! counted update (:kind o) (fnil inc 0))
            (doseq [run rs]
              (is (not (confirm/breaks? o run)) [source (:kind o) (:text run) (:message (:outcome run))])))))
      (testing "and enough are proved for this to test something"
        (println "conversion proofs checked by running them:" @counted)
        (is (< 10 (get @counted :ensure 0)) @counted)
        (is (< 10 (get @counted :overflow 0)) @counted)))))
