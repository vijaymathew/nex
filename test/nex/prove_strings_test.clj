(ns nex.prove-strings-test
  "Proving routines over strings and characters (nex.prove, nex.smt,
   docs/proposals/static-contracts.md, step 10a): a String's `index_of`,
   `contains`, `starts_with`, `ends_with`, `substring` and `char_at` are
   Z3's, and a Char is a string of one character. Each proof is checked by
   running the routine on every string of up to two characters from an
   alphabet that holds a character Z3 itself cannot (U+30000), since Z3's
   characters stop at U+2FFFF. These tests run only where Z3 is found."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [nex.confirm :as confirm]
            [nex.eval :as e]
            [nex.interpreter :as interp]
            [nex.parser :as p]
            [nex.typechecker :as tc]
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

(def ^:private alphabet
  "a, an emoji (inside Z3's alphabet, outside Java's 16-bit chars), and
   U+30000 (outside Z3's)."
  ["a" "\\u{1F600}" "\\u{30000}"])

(def ^:private inputs
  "Every string of up to two characters from the alphabet, as Nex literals."
  (let [one alphabet]
    (vec (concat [""] one (for [x one y one] (str x y))))))

(defn- results
  "[[kind result] ...] of the obligations of routine r in SOURCE."
  [source path]
  (let [r (tc/type-check (p/ast source) {:call-sites? true})]
    (is (:success r) (str source (mapv tc/format-type-error (:errors r))))
    (mapv (juxt :kind :result)
          (:obligations (first (filter #(= "r" (:name (:routine %))) (v/prove-routines (:routines r) path)))))))

(defn- outcomes
  "What running r(s, t) in SOURCE does for every pair of inputs: \"ran\",
   or \"raised: ...\". With PRE, a function p(s, t) of SOURCE that
   evaluates r's precondition, an input for which it is false or raises is
   left out: r never runs for it."
  ([source] (outcomes source nil))
  ([source pre]
   (let [ctx (interp/make-context)
         run (fn [text]
               (try
                 (with-out-str (interp/eval-node ctx (p/ast text)))
                 (catch Exception e (str "raised: " (ex-message e)))))]
     (interp/eval-node ctx (p/ast source))
     (vec (for [s inputs t inputs
                :let [args (str "(\"" s "\", \"" t "\")")]
                :when (or (nil? pre) (= "true\n" (run (str "print(p" args ")"))))
                :let [o (run (str "print(r" args ")"))]]
            (if (str/starts-with? o "raised: ") o "ran"))))))

(defn- routine [ensure]
  (str "function r(s, t: String): Boolean
  do
    result := true
  ensure
    law: " ensure "
  end
"))

(def ^:private laws
  ["s.contains(t) = (s.index_of(t) >= 0)"
   "s.starts_with(t) = (t.length <= s.length and s.substring(0, t.length) = t)"
   "s.ends_with(t) = (t.length <= s.length and s.substring(s.length - t.length, s.length) = t)"
   "(s + t).length = s.length + t.length"
   "(s + t).starts_with(s) and (s + t).ends_with(t)"
   "s.index_of(t) = -1 or s.index_of(t) + t.length <= s.length"
   "s.length = 0 or s.substring(0, 1) = s.char_at(0).to_string or true"
   "s.length < 1 or (s.char_at(0) = #a) = s.starts_with(\"a\")"
   "s.length < 2 or s.char_at(0) <= s.char_at(1) or s.char_at(1) < s.char_at(0)"
   "#a < #128512"])

(deftest laws-are-proved-and-hold
  (with-z3 [path]
    (doseq [law laws
            :let [source (routine law)]]
      (testing law
        (is (every? #(= :proved (second %)) (results source path)) (results source path))
        (is (every? #{"ran"} (outcomes source)))))))

(deftest near-misses-are-not-proved
  (with-z3 [path]
    (doseq [law ["s.contains(t) = (s.index_of(t) > 0)"
                 "s.starts_with(t) = (t.length < s.length and s.substring(0, t.length) = t)"
                 "(s + t).length = s.length + t.length + 1"
                 "s.index_of(t) + t.length < s.length or s.index_of(t) = -1"
                 "s.length < 2 or s.char_at(0) < s.char_at(1)"]
            :let [source (routine law)]]
      (testing law
        (is (some #(not= :proved (second %)) (results source path)))
        (is (some #(str/includes? % "Postcondition") (outcomes source)))))))

(deftest positions-outside-the-string
  (with-z3 [path]
    (testing "proved where the precondition or a guard keeps them in"
      (is (= [[:index :proved] [:index :proved] [:index :proved]]
             (results "function r(s, t: String): Boolean
  require
    long: s.length >= 2
  do
    result := s.char_at(1) = s.substring(1, 2).char_at(0)
  end
" path))))
    (testing "a check in a call's target is not assumed by one in its
              arguments, nor the other way round: the compiled code runs the
              target first, the interpreter the arguments"
      (is (= [[:index :unknown] [:index :unknown]]
             (filterv #(= :index (first %))
                      (results "function r(s, t: String): Boolean
  do
    result := s.substring(0, 2).contains(s.substring(1, 2))
  end
" path))))
      (is (= [[:index :unknown] [:index :unknown]]
             (filterv #(= :index (first %))
                      (results "function r(s, t: String): Boolean
  do
    result := s.substring(1, 2).contains(s.substring(0, 2))
  end
" path)))))
    (testing "and not where nothing does"
      (is (= [[:index :unknown]]
             (filterv #(= :index (first %))
                      (results "function r(s, t: String): Boolean
  do
    result := s.substring(0, 2) = t
  end
" path)))))))

;; ---------------------------------------------------------------------------
;; Random routines

(def ^:private int-expr
  (gen/frequency [[3 (gen/elements ["s.length" "t.length" "s.index_of(t)" "t.index_of(s)"
                                    "s.index_of(\"a\")" "0" "1" "2"])]
                  [1 (gen/elements ["s.length - 1" "t.length - 1" "s.length - t.length"])]]))

(def ^:private str-expr
  (gen/one-of [(gen/elements ["s" "t" "\"a\"" "\"\"" "s + t" "t + \"a\""])
               (gen/let [i int-expr j int-expr] (str "s.substring(" i ", " j ")"))]))

(def ^:private char-expr
  (gen/one-of [(gen/elements ["#a" "#128512" "#b"])
               (gen/let [i int-expr] (str "s.char_at(" i ")"))
               (gen/let [i int-expr] (str "t.char_at(" i ")"))]))

(def ^:private condition
  (gen/recursive-gen
   (fn [inner]
     (gen/one-of [(gen/let [a inner] (str "not (" a ")"))
                  (gen/let [a inner b inner op (gen/elements ["and" "or" "implies"])]
                    (str "(" a ") " op " (" b ")"))]))
   (gen/one-of [(gen/let [a str-expr b str-expr op (gen/elements ["=" "/="])] (str a " " op " " b))
                (gen/let [a str-expr b str-expr f (gen/elements ["contains" "starts_with" "ends_with"])]
                  (str a "." f "(" b ")"))
                (gen/let [a char-expr b char-expr op (gen/elements ["=" "<" "<=" ">="])] (str a " " op " " b))
                (gen/let [a int-expr b int-expr op (gen/elements ["<" "<=" "="])] (str a " " op " " b))])))

(def ^:private routine-gen
  (gen/let [pre condition body condition post condition]
    (str "function p(s, t: String): Boolean
  do
    result := " pre "
  end

function r(s, t: String): Boolean
  require
    pre: " pre "
  do
    result := " body "
  ensure
    post: " post " or result = (" body ")
  end
")))

(def ^:private routine-count 30)

(def ^:private raw-inputs
  "The inputs as strings."
  (let [one ["a" "\uD83D\uDE00" (String. (Character/toChars 0x30000))]]
    (vec (concat [""] one (for [x one y one] (str x y))))))

(defn- prepared [source]
  (let [f (java.io.File/createTempFile "strings" ".nex")]
    (try
      (spit f source)
      (let [prep (e/prepare-file (.getPath f) {:call-sites? true})
            runner (confirm/runner prep (:routines prep))
            ;; r reads and changes nothing outside itself: one context
            ;; serves every run
            ctx ((:load runner))]
        (assoc prep :runner (assoc runner :load (constantly ctx))))
      (finally (.delete f)))))

(deftest z3-proofs-over-strings-hold-when-run
  (with-z3 [path]
    (let [counted (atom {})]
      (doseq [source (map #(gen/generate routine-gen 6 %) (range routine-count))
              :let [prep (try (prepared source) (catch Exception _ nil))]
              :when prep]
        (let [os (:obligations (first (filter #(= "r" (:name (:routine %)))
                                              (v/prove-routines (:routines prep) path))))
              proved (filter #(= :proved (:result %)) os)
              runs (for [s raw-inputs t raw-inputs]
                     (confirm/run-function (:runner prep) "r" {"s" s "t" t}))]
          (doseq [o proved]
            (swap! counted update (:kind o) (fnil inc 0))
            (doseq [run runs]
              (is (not (confirm/breaks? o run)) [source (:kind o) (:text run) (:message (:outcome run))])))))
      (testing "and enough are proved for this to test something"
        (println "string proofs checked by running them:" @counted)
        (is (< 30 (get @counted :index 0)) @counted)
        (is (< 10 (get @counted :ensure 0)) @counted)))))

;; ---------------------------------------------------------------------------
;; Characters, and runs

(defn- proofs
  "{routine-name [[kind result] ...]} for SOURCE, its functions run with
   what Z3 finds."
  [source path]
  (let [prep (prepared source)]
    (into {} (for [p (v/prove-routines (:routines prep) path (:runner prep))]
               [(:name (:routine p)) (mapv (juxt :kind :result) (:obligations p))]))))

(deftest characters
  (with-z3 [path]
    (let [found (proofs "function above_a(c: Char): Boolean
  require
    above: c > #a
  do
    result := true
  ensure
    no_char_between: c >= #b
  end

function nul(): Char
  do
  ensure
    starts_at_0: result < #a
  end

function not_nul(): Char
  do
  ensure
    wrong: result = #a
  end
" path)]
      (testing "a Char is one character, so none lies between #a and #b"
        (is (= [[:ensure :proved]] (get found "above_a"))))
      (testing "a Char result starts as the character with code 0"
        (is (= [[:ensure :proved]] (get found "nul")))
        (is (= [[:ensure :failed]] (get found "not_nul")))))))

(deftest runs-confirm-positions-outside-the-string
  (with-z3 [path]
    (let [found (proofs "function tail(text: String): String
  do
    result := text.substring(1, text.length)
  end

function pick(c: Char): String
  do
    if c = #b then
      result := \"x\".substring(0, 2)
    end
  end

function careful_tail(text: String): String
  do
    if text.length > 0 then
      result := text.substring(1, text.length)
    end
  end
" path)]
      (is (= [[:index :failed]] (get found "tail")) "tail(\"\") raises")
      (is (= [[:index :failed]] (get found "pick")) "pick(#b), the Char Z3 finds, raises")
      (is (= [[:index :proved]] (get found "careful_tail"))))))
