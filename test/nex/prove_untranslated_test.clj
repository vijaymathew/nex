(ns nex.prove-untranslated-test
  "What may raise is an obligation even where nex verify cannot translate
   a part of it (docs/proposals/static-contracts.md, Bugs found while
   writing this, 5): an arithmetic operation on Integers with an operand
   not translated, `^`, `abs` of an Integer not translated, and `char_at`
   and `substring` with a position or a String not translated. Such an
   obligation was dropped, so that a routine could be reported proved in
   full. Each proof is checked by running the routines on values at the
   edges. These tests run only where Z3 is found."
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

(defn- prepared
  "SOURCE written to a file and prepared as nex verify prepares it, with
   its runner, whose one context serves every run, and its context."
  [source]
  (let [f (java.io.File/createTempFile "untranslated" ".nex")]
    (try
      (spit f source)
      (let [prep (e/prepare-file (.getPath f) {:call-sites? true})
            runner (confirm/runner prep (:routines prep))
            ctx ((:load runner))]
        (assoc prep
               :runner (assoc runner :load (constantly ctx))
               :context (#'v/context (or (:purity prep) {}) (:effects prep))))
      (finally (.delete f)))))

(defn- proved
  "{routine-name [obligation ...]} for SOURCE, its functions run with what
   Z3 finds."
  [source path]
  (let [prep (prepared source)]
    (into {} (for [p (v/prove-routines (:routines prep) path (:runner prep) (:context prep))]
               [(:name (:routine p)) (:obligations p)]))))

(defn- kinds [os] (mapv (juxt :kind :result) os))

;; `n.to_real.round` is n for the values here, but nex verify does not
;; translate it: a part of the program it does not follow.
(deftest what-may-raise-is-an-obligation-where-a-part-is-not-translated
  (with-z3 [path]
    (let [found (proved "function divides(xs: Array[Integer], r: Integer): Integer
  require
    two: xs.length = 2
  do
    result := xs.get(1) + 100 / r.bitwise_and(-1)
  end

function negated(r: Integer): Integer
  do
    result := -(r.bitwise_and(-1))
  end

function absolute(r: Integer): Integer
  do
    result := (r.bitwise_and(-1)).abs
  end

function at(s: String, r: Integer): Char
  do
    result := s.char_at(r.bitwise_and(-1))
  end

function part(s: String, r: Integer): String
  do
    result := s.substring(0, r.bitwise_and(-1))
  end

function shouted(s: String): Char
  do
    result := s.to_upper.char_at(0)
  end

function first_up(s: String): Char
  require
    some: s.length > 0
  do
    result := s.to_upper.char_at(0)
  end

function real_ops(x: Integer): Real
  do
    result := x.to_real / 0.0 + x.to_real.sqrt * 2.0
  end
" path)]
      (testing "an operation on Integers with an operand not translated"
        (is (= [[:index :proved] [:division :failed] [:overflow :unknown]]
               (kinds (get found "divides")))
            (get found "divides"))
        (testing "with that part as the reason"
          (is (re-find #"depends on `r.bitwise_and\(-1\)`"
                       (#'v/obligation-reason (last (get found "divides"))))))
        (is (= [[:overflow :unknown]] (kinds (get found "negated")))))
      (testing "`abs` of an Integer not translated"
        (is (= [[:overflow :unknown]] (kinds (get found "absolute")))))
      (testing "a String's position not translated"
        (is (= [[:index :failed]] (kinds (get found "at"))))
        (is (= [[:index :unknown]] (kinds (get found "part")))))
      (testing "a String not translated"
        (is (= [[:index :failed]] (kinds (get found "shouted"))))
        (is (= [[:index :unknown]] (kinds (get found "first_up"))))
        (is (re-find #"depends on `s.to_upper`"
                     (#'v/obligation-reason (first (get found "first_up"))))))
      (testing "an operation on Reals is not one: it does not raise"
        (is (empty? (get found "real_ops")) (get found "real_ops"))))))

(deftest a-power-is-an-obligation
  (with-z3 [path]
    (let [found (proved "function negative(a: Integer): Integer
  require
    neg: a < 0
  do
    result := 2 ^ a
  end

function large(a: Integer): Integer
  require
    big: a > 100
  do
    result := 2 ^ a
  end

function constant(): Integer
  do
    result := 2 ^ 10 + 3
  end

function too_large(): Integer
  do
    result := 3 ^ 50
  end

function exact(): Integer
  do
    result := 2 ^ 10
  ensure
    kilo: result = 1024
  end

function largest_fits(): Integer
  do
    result := 2 ^ 62
  end

function just_over(): Integer
  do
    result := 2 ^ 63
  end

function any(a, b: Integer): Integer
  do
    result := a ^ b
  end
" path)]
      (testing "a negative exponent raises, and a run confirms it"
        ;; once it holds, the result cannot overflow: it raised first
        (is (= [[:power :failed] [:overflow :proved]] (kinds (get found "negative")))))
      (testing "a power too large, which a run confirms"
        (is (= [[:power :proved] [:overflow :failed]] (kinds (get found "large")))))
      (testing "two literals are worked out"
        (is (= [[:power :proved] [:overflow :proved]] (kinds (get found "constant"))))
        (is (= [[:power :proved] [:overflow :failed]] (kinds (get found "too_large"))))
        (is (= [[:power :proved] [:ensure :proved]] (kinds (get found "exact"))))
        (is (= [[:power :proved]] (kinds (get found "largest_fits"))))
        (is (= [[:power :proved] [:overflow :failed]] (kinds (get found "just_over")))))
      (testing "else what it gives is not followed, but a run may confirm it"
        (is (= [[:power :failed] [:overflow :unknown]] (kinds (get found "any")))
            (mapv #(#'v/obligation-reason %) (get found "any")))
        (is (re-find #"depends on `a \^ b`" (#'v/obligation-reason (second (get found "any")))))))))

(deftest a-quantifier-over-what-is-not-followed-checks-its-condition
  (with-z3 [path]
    (let [found (proved "function risky(m: Map[String, Integer]): Boolean
  do
    result := across m as e some 100 / e.value > 1 end
  end
" path)]
      (is (= [:division] (mapv :kind (get found "risky"))) (get found "risky"))
      (is (not= :proved (:result (first (get found "risky"))))))))

;; Random routines whose operations mix values nex verify translates with
;; ones it does not: each proof is checked by running them.

(def ^:private leaf
  (gen/one-of [(gen/elements ["a" "b" "a" "b"])
               (gen/fmap str (gen/choose -2 3))
               (gen/elements ["a.to_real.round" "b.to_real.round"])]))

(defn- int-expr [depth]
  (if (zero? depth)
    leaf
    (gen/frequency
     [[2 leaf]
      [5 (gen/let [op (gen/elements ["+" "-" "*" "/" "%" "^"])
                   l (int-expr (dec depth)) r (int-expr (dec depth))]
           (str "(" l " " op " " r ")"))]
      [1 (gen/fmap #(str "-(" % ")") (int-expr (dec depth)))]
      [1 (gen/fmap #(str "(" % ").abs") (int-expr (dec depth)))]])))

(def ^:private statement
  (gen/one-of
   [(gen/fmap #(str "result := " %) (int-expr 3))
    (gen/fmap #(str "c := s.char_at(" % ")") (int-expr 2))
    (gen/let [x (int-expr 2) y (int-expr 2)] (str "t := s.substring(" x ", " y ")"))
    (gen/let [x (int-expr 2) y (int-expr 2)] (str "if " x " > " y " then result := " x " end"))]))

(def ^:private requirement
  (gen/elements ["true" "b > 0" "b > 0 and b < 10" "a >= 0 and a < 100 and b /= 0"
                 "s.length > 3" "b >= 0 and b < 5 and a > -100 and a < 100"]))

(def ^:private routine-gen
  (gen/let [pre requirement body (gen/vector statement 1 3)]
    (str "function r(a, b: Integer, s: String): Integer
  require
    pre: " pre "
  do
    let c := #x
    let t := \"\"
"
         (str/join "" (map #(str "    " % "\n") body))
         "  end
")))

(def ^:private routine-count 60)

(def ^:private inputs
  (vec (for [a [Long/MIN_VALUE -7 -1 0 1 2 7 63 64 Long/MAX_VALUE]
             b [Long/MIN_VALUE -1 0 1 2 3 9 Long/MAX_VALUE]
             s ["" "abcd"]]
         {"a" a "b" b "s" s})))

(deftest z3-proofs-with-parts-not-translated-hold-when-run
  (with-z3 [path]
    (let [counted (atom {})]
      (doseq [source (map #(gen/generate routine-gen 6 %) (range routine-count))
              :let [prep (try (prepared source) (catch Exception _ nil))]
              :when prep]
        (let [os (:obligations (first (filter #(= "r" (:name (:routine %)))
                                              (v/prove-routines (:routines prep) path nil (:context prep)))))
              proved (filter #(= :proved (:result %)) os)
              runs (mapv #(confirm/run-function (:runner prep) "r" %) inputs)]
          (doseq [o proved]
            (swap! counted update (:kind o) (fnil inc 0))
            (doseq [run runs]
              (is (not (confirm/breaks? o run)) [source (:kind o) (:text run) (:message (:outcome run))])))))
      (testing "and enough are proved for this to test something"
        (println "proofs with parts not translated checked by running them:" @counted)
        (is (< 10 (get @counted :overflow 0)) @counted)
        (is (< 5 (get @counted :division 0)) @counted)
        (is (< 3 (get @counted :power 0)) @counted)))))
