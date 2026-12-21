(ns nex.lemmas-test
  "Lemmas (docs/proposals/static-contracts.md, Lemmas, step 12.4): a lemma
   states a fact and proves it. A run never runs one: a call evaluates its
   arguments and nothing else, on both backends and in the REPL. `nex
   verify` proves a lemma as a routine that must also end, raise nothing and
   change nothing; at a call, its precondition is an obligation and its
   postcondition is assumed where that holds. The tests of what Z3 proves
   run only where Z3 is found."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [nex.check :as check]
            [nex.confirm :as confirm]
            [nex.eval :as e]
            [nex.lemmas :as lemmas]
            [nex.parser :as p]
            [nex.repl :as repl]
            [nex.verify :as v]
            [nex.z3 :as z3]))

(defn- run-backend
  "Printed output of CODE, and the message of the error it stops with, if
   any, on one backend."
  [code interpret?]
  (let [f (java.io.File/createTempFile "lemmas" ".nex")]
    (try
      (spit f code)
      (let [failure (atom nil)
            out (with-out-str
                  (try
                    (e/eval-file (.getPath f) {:interpret? interpret?})
                    (catch Exception ex (reset! failure (ex-message ex)))))]
        (is (not (str/includes? out "falling back to the tree-walking interpreter"))
            (str "compiled backend declined this program:\n" out))
        {:out (str/split-lines (str/trim-newline out)) :error @failure})
      (finally (.delete f)))))

(defn- both
  "What CODE does on the compiled backend, asserted to be what it does on
   the interpreter."
  [code]
  (let [compiled (run-backend code false)]
    (is (= (run-backend code true) compiled) "compiled and interpreted runs must agree")
    compiled))

(defn- type-errors
  "The type errors that stop CODE, as one string, or nil."
  [code]
  (let [f (java.io.File/createTempFile "lemmas" ".nex")]
    (try
      (spit f code)
      (e/prepare-file (.getPath f) {})
      nil
      (catch Exception ex (str (ex-message ex) " " (pr-str (ex-data ex))))
      (finally (.delete f)))))

(def ^:private never
  "A lemma whose body, precondition and postcondition all fail."
  "lemma never(n: Integer)
require
  impossible: n < 0
variant
  n
do
  print(\"lemma body ran\")
  never(n + 1)
  raise \"lemma raised\"
ensure
  absurd: false
end
")

(deftest a-lemma-is-a-function-with-no-result
  (let [ast (p/ast (str never "
function f(n: Integer): Integer
do
  result := n
end
"))
        by-name (into {} (map (juxt :name identity)) (:functions ast))]
    (is (:lemma? (get by-name "never")))
    (is (:lemma? (get-in (get by-name "never") [:class-def :body 0 :members 0])))
    (is (nil? (:return-type (get by-name "never"))))
    (is (not (:lemma? (get by-name "f"))))))

(deftest lemma-is-a-word-only-before-a-name-and-a-parenthesis
  (is (= {:out ["3" "4"] :error nil}
         (both "let lemma := 3
print(lemma)

function lemma_of(lemma: Integer): Integer
do
  result := lemma + 1
end

print(lemma_of(lemma))
")))
  (is (str/includes? (str (try (p/ast "foo bar(n: Integer)\ndo\nend\n") nil
                               (catch Exception ex (pr-str (ex-data ex)))))
                     "Unexpected \\\"foo\\\" before")))

(deftest a-run-never-runs-a-lemma
  (testing "neither its body nor its contracts, but its arguments are evaluated"
    (is (= {:out ["2"] :error nil}
           (both (str never "
function bump(xs: Array[Integer]): Integer
do
  xs.add(1)
  result := xs.length
end

let xs: Array[Integer] := []
never(bump(xs))
never(bump(xs))
print(xs.length)
")))))
  (testing "so an argument that raises still raises"
    (let [{:keys [error]} (both (str never "
let xs: Array[Integer] := []
never(xs.get(5))
print(1)
"))]
      (is (some? error))
      (is (not (str/includes? (str error) "lemma"))))))

(deftest nor-does-the-repl
  (let [backend @repl/*repl-backend*]
    (try
      (doseq [b [:interpreter :compiled]]
        (reset! repl/*repl-backend* b)
        (let [ctx (repl/init-repl-context)
              out (with-out-str
                    (repl/eval-code ctx never)
                    (repl/eval-code ctx "let xs: Array[Integer] := []")
                    (repl/eval-code ctx "never(xs.length)")
                    (repl/eval-code ctx "print(xs.length + 7)"))]
          (is (str/includes? out "7") [b out])
          (is (not (str/includes? out "lemma body ran")) [b out])
          (is (not (str/includes? out "Error")) [b out])))
      (finally (reset! repl/*repl-backend* backend)))))

(deftest a-lemma-is-called-only-as-a-statement
  (is (str/includes? (str (type-errors "lemma ok(n: Integer)
do
end

let x := ok(1)
")) "Void"))
  (is (str/includes? (str (type-errors "lemma ok(n: Integer)
do
end

ok(\"a\")
")) "should be Integer")))

;; ---------------------------------------------------------------------------
;; nex check

(deftest nex-check-tests-what-a-lemma-states
  ;; called itself, and wherever it is called: its body still never runs
  (doseq [interpret? [false true]]
    (let [f (java.io.File/createTempFile "lemmas" ".nex")]
      (try
        (spit f "function sum_to(n: Integer): Integer
require
  in_range: 0 <= n and n <= 100
variant
  n
do
  if n = 0 then
    result := 0
  else
    result := n + sum_to(n - 1)
  end
end

lemma sum_formula(n: Integer)
require
  in_range: 0 <= n and n <= 100
variant
  n
do
  print(\"lemma body ran\")
ensure
  closed_form: 2 * sum_to(n) = n * (n + 1)
end

lemma off_by_one(n: Integer)
require
  in_range: 1 <= n and n <= 100
do
ensure
  wrong: 2 * sum_to(n) = n * (n - 1)
end

function careless(n: Integer): Integer
require
  small: 0 <= n and n <= 100
do
  sum_formula(n - 1)
  result := n
end
")
        (let [out (with-out-str
                    (check/check-file (.getPath f) {:seed 1 :seconds 20 :save? false
                                                    :interpret? interpret? :routine nil}))]
          (is (str/includes? out "Postcondition `wrong` of off_by_one does not hold") [interpret? out])
          (is (str/includes? out "Precondition `in_range` of sum_formula is broken") [interpret? out])
          (is (not (str/includes? out "closed_form")) [interpret? out])
          (is (not (str/includes? out "lemma body ran")) [interpret? out]))
        (finally (.delete f))))))

;; ---------------------------------------------------------------------------
;; nex verify

(def ^:private real-z3
  (delay (when-let [{:keys [path]} (z3/find-z3)]
           (when (z3/version path) path))))

(defmacro ^:private with-z3
  [[path-sym] & body]
  `(if-let [~path-sym @real-z3]
     (do ~@body)
     (println "Z3 was not found: skipping a test that needs it")))

(defn- prepared
  [source]
  (let [f (java.io.File/createTempFile "lemmas" ".nex")]
    (try
      (spit f source)
      (let [prep (e/prepare-file (.getPath f) {:call-sites? true})
            runner (confirm/runner prep (:routines prep))
            ctx ((:load runner))]
        (assoc prep
               :runner (assoc runner :load (constantly ctx))
               :context (#'v/context (or (:purity prep) {}) (:effects prep))))
      (finally (.delete f)))))

(defn- proofs
  "{routine-name proof} for SOURCE, its functions run with what Z3 finds."
  [source path]
  (let [prep (prepared source)]
    (into {} (for [p (v/prove-routines (:routines prep) path (:runner prep) (:context prep))]
               [(:name (:routine p)) p]))))

(defn- results [p] (mapv (juxt :kind :result) (:obligations p)))

(defn- all-proved? [p] (and (seq (:obligations p)) (every? #(= :proved (:result %)) (:obligations p))))

(def ^:private triangle
  "function sum_to(n: Integer): Integer
require
  in_range: 0 <= n and n <= 1000000
variant
  n
do
  if n = 0 then
    result := 0
  else
    result := n + sum_to(n - 1)
  end
ensure
  bounded: 0 <= result and result <= n * 1000000
end

lemma sum_formula(n: Integer)
require
  in_range: 0 <= n and n <= 1000000
variant
  n
do
  if n > 0 then
    sum_formula(n - 1)
  end
ensure
  closed_form: 2 * sum_to(n) = n * (n + 1)
end

function triangle(n: Integer): Integer
require
  in_range: 0 <= n and n <= 1000000
do
  sum_formula(n)
  result := n * (n + 1) / 2
ensure
  same: result = sum_to(n)
end
")

(deftest a-lemma-proved-by-induction-proves-what-unfolding-cannot
  (with-z3 [path]
    (let [found (proofs triangle path)]
      (is (all-proved? (get found "sum_formula")) (results (get found "sum_formula")))
      (is (all-proved? (get found "triangle")) (results (get found "triangle")))
      (is (= #{"sum_formula"} (:lemmas-used (get found "triangle"))))
      (is (nil? (:lemma-unproved (get found "sum_formula"))))
      (is (empty? (:lemma-notes (get found "triangle"))))
      (testing "and without it, triangle is not proved"
        (let [found (proofs (str/replace triangle "  sum_formula(n)\n  result" "  result") path)]
          (is (not (all-proved? (get found "triangle"))) (results (get found "triangle"))))))))

(deftest a-lemma-must-end-raise-nothing-and-change-nothing
  ;; what it ensures is assumed where it is called, but a run never runs it
  (with-z3 [path]
    (let [found (proofs "function counted(n: Integer): Integer
require
  small: 0 <= n and n <= 10
do
  let i := 0
  from
  invariant
    ok: 0 <= i and i <= n
  variant
    n - i
  until
    i = n
  do
    i := i + 1
  end
  result := i
end

lemma raising(n: Integer)
do
  raise \"no\"
ensure
  absurd: false
end

lemma looping(n: Integer)
do
  looping(n)
ensure
  absurd: false
end

lemma changing(xs: Array[Integer])
require
  some: xs.length >= 1
do
  xs.set(0, 7)
ensure
  seven: xs.get(0) = 7
end

lemma calling(n: Integer)
require
  small: 0 <= n and n <= 10
do
  let k := counted(n)
ensure
  claim: n >= 0
end

lemma parsing(s: String)
do
  let k := s.to_integer
ensure
  claim: true
end

lemma wrong(n: Integer)
do
ensure
  absurd: n > n
end

function use_raising(): Integer
do
  raising(1)
  result := 1
ensure
  absurd: false
end

function use_looping(): Integer
do
  looping(1)
ensure
  absurd: false
end

function use_changing(xs: Array[Integer]): Integer
require
  some: xs.length >= 1
do
  changing(xs)
  result := xs.get(0)
ensure
  seven: result = 7
end

function use_wrong(): Integer
do
  wrong(1)
ensure
  absurd: false
end
" path)
          why #(:lemma-unproved (get found %))
          note #(into {} (:lemma-notes (get found %)))]
      (testing "a lemma that may raise"
        ;; its postcondition holds where it ends, which it never does
        (is (= [[:raises :unknown] [:ensure :proved]] (results (get found "raising"))))
        (is (= "not every obligation in it is proved" (why "raising")))
        (is (some #{[:returns :unknown]} (results (get found "calling"))) (results (get found "calling")))
        (is (= "not every obligation in it is proved" (why "calling")))
        (is (some #{[:raises :unknown]} (results (get found "parsing"))) (results (get found "parsing"))))
      (testing "a lemma that may not end"
        (is (= "it calls itself, and has no variant" (why "looping"))))
      (testing "a lemma that may change something"
        (is (= "it may change something" (why "changing"))))
      (testing "a lemma that is false"
        (is (= "not every obligation in it is proved" (why "wrong"))))
      (testing "a proof that calls one says so"
        (is (= {"raising" "not every obligation in it is proved"} (note "use_raising")))
        (is (= {"looping" "it calls itself, and has no variant"} (note "use_looping")))
        (is (= {"changing" "it may change something"} (note "use_changing")))
        (is (= {"wrong" "not every obligation in it is proved"} (note "use_wrong")))
        (let [out (with-out-str (v/print-routines "f.nex" (vals found) true))]
          (is (str/includes? out "assumes the lemma `wrong`, which is not proved") out)
          (is (str/includes? out "is not proved as a lemma: it calls itself, and has no variant") out)
          (is (str/includes? out "this `raise` is not reached: a lemma must raise nothing") out))))))

(deftest at-a-call-the-precondition-is-checked-not-assumed
  ;; a run does not check it: what follows must not rest on it
  (with-z3 [path]
    (let [found (proofs "lemma positive(n: Integer)
require
  pos: n > 0 and n <= 1000
do
ensure
  square: n * n > 0
end

function divided(n: Integer): Integer
do
  positive(n)
  result := 10 / n
end

function squared(n: Integer): Integer
require
  small: -1000 <= n and n <= 1000
do
  positive(n)
  result := n * n
ensure
  claim: result > 0
end

function guarded(n: Integer): Integer
require
  small: 1 <= n and n <= 1000
do
  positive(n)
  result := n * n
ensure
  claim: result > 0
end
" path)]
      (is (all-proved? (get found "positive")))
      (testing "the precondition is an obligation, and not assumed after"
        (is (= [:lemma-require :unknown] (first (results (get found "divided")))))
        (is (= [:division :failed] (second (results (get found "divided"))))
            "divided(0) divides by zero: the lemma's call checks nothing"))
      (testing "the postcondition is assumed only where the precondition holds"
        (is (= [:ensure :failed] (last (results (get found "squared"))))
            "squared(0) breaks it"))
      (testing "where it holds, both are proved"
        (is (all-proved? (get found "guarded")) (results (get found "guarded")))))))

;; Random lemmas about a random function, called by a routine: where a lemma
;; is proved, runs that check what it states (nex check's way, *checked?*)
;; never break it, nor anything proved in the routine that calls it.

(def ^:private small (gen/fmap str (gen/choose -3 5)))

(def ^:private int-term
  (gen/one-of [small (gen/elements ["a" "b" "a + b" "a - b" "2 * a" "a / 2" "b % 3"])]))

(def ^:private comparison (gen/elements ["<" "<=" ">" ">=" "=" "/="]))

(def ^:private f-body
  (gen/let [op comparison x int-term y int-term r1 int-term r2 int-term shape (gen/choose 0 1)]
    (case shape
      0 (str "  result := " r1 "\n")
      1 (str "  if " x " " op " " y " then\n    result := " r1 "\n  else\n    result := " r2 "\n  end\n"))))

(def ^:private lemma-require
  (gen/elements ["true" "a > 0" "a /= b" "a <= b" "b >= 2"]))

(def ^:private lemma-claim
  (gen/let [op comparison c small x (gen/elements ["f(a, b)" "f(a, b) - a" "f(b, a) + f(a, b)" "f(a, b) - f(a, 0)"])]
    (str x " " op " " c)))

(def ^:private lemma-routine-gen
  (gen/let [b f-body req lemma-require claim lemma-claim
            uses (gen/elements ["result := f(x, y)" "result := f(x, y) - x" "result := f(y, x) + f(x, y)"])]
    (str "function f(a, b: Integer): Integer
require
  small: -100 <= a and a <= 100 and -100 <= b and b <= 100
do
" b "end

lemma l(a, b: Integer)
require
  small: -10 <= a and a <= 10 and -10 <= b and b <= 10
  given: " req "
do
ensure
  claim: " claim "
end

function r(x, y: Integer): Integer
require
  small: -10 <= x and x <= 10 and -10 <= y and y <= 10
do
  l(x, y)
  " uses "
ensure
  same: " (str/replace (str/replace (str/replace claim "f(a, b)" "f(x, y)") "f(b, a)" "f(y, x)")
                       #"\ba\b" "x") "
end
")))

(def ^:private routine-count 60)

(def ^:private inputs
  (vec (for [x (range -10 11 2) y (range -10 11 3)] {"x" x "y" y})))

(deftest proved-lemmas-hold-when-run
  (with-z3 [path]
    (let [lemmas-proved (atom 0)
          counted (atom 0)
          broken (atom 0)
          broke-claim? (fn [run] (and (= :fail (:status (:outcome run)))
                                      (str/includes? (str (:message (:outcome run))) "claim")))]
      (doseq [source (map #(gen/generate lemma-routine-gen 6 %) (range routine-count))
              :let [prep (binding [lemmas/*checked?* true]
                           (try (prepared source) (catch Exception _ nil)))]
              :when prep]
        (let [found (into {} (for [p (v/prove-routines (:routines prep) path nil (:context prep))]
                               [(:name (:routine p)) p]))
              lemma-proved? (nil? (:lemma-unproved (get found "l")))
              runs (binding [lemmas/*checked?* true]
                     (mapv #(confirm/run-function (:runner prep) "r" %) inputs))]
          (when-not lemma-proved?
            (swap! broken + (count (filter broke-claim? runs))))
          (when lemma-proved?
            (swap! lemmas-proved inc)
            (doseq [run runs]
              ;; what the lemma states holds wherever it is called
              (is (not (broke-claim? run)) [source (:text run) (:message (:outcome run))]))
            (doseq [o (:obligations (get found "r"))
                    :when (= :proved (:result o))
                    run runs]
              (swap! counted inc)
              (is (not (confirm/breaks? o run)) [source (:kind o) (:text run) (:message (:outcome run))])))))
      (testing "and enough are proved for this to test something"
        (println "lemmas proved:" @lemmas-proved "of" routine-count
                 "; obligations of their callers checked by running them:" @counted
                 "; runs breaking a lemma not proved:" @broken)
        (is (< 10 @lemmas-proved))
        (is (< 100 @counted))
        ;; the runs do check what a lemma states
        (is (< 10 @broken))))))

(deftest what-a-lemma-cannot-be-relied-on-for
  (with-z3 [path]
    (let [found (proofs "lemma wrong(n: Integer)
do
ensure
  absurd: n > n
end

lemma resting(n: Integer)
do
  wrong(n)
ensure
  absurd: false
end

lemma stuck(n: Integer)
require
  natural: n >= 0
variant
  n
do
  stuck(n)
ensure
  absurd: false
end

lemma about_nested(xs: Array[Array[Integer]])
do
  raise \"never\"
ensure
  absurd: false
end

lemma unfollowed(n: Integer)
require
  odd: n.bitwise_and(1) = 1
do
ensure
  absurd: false
end

function via_nested(n: Integer): Integer
do
  about_nested([[1]])
  result := n
ensure
  absurd: false
end

function via_unfollowed(n: Integer): Integer
do
  unfollowed(n)
  result := n
ensure
  absurd: false
end

function leaning(n: Integer): Integer
require
  small: 0 <= n and n <= 10
do
  wrong(n)
  result := n + 1
end

function user(n: Integer): Integer
require
  small: 0 <= n and n <= 10
do
  result := leaning(n)
ensure
  next: result = n + 1
end
" path)
          why #(:lemma-unproved (get found %))]
      (testing "a lemma that rests on one not proved is not proved"
        (is (= "it assumes the lemma `wrong`, which is not proved" (why "resting"))))
      (testing "a call of a lemma in its own cycle must make the variant smaller"
        (is (some #{[:recursion :unknown]} (results (get found "stuck"))) (results (get found "stuck")))
        (is (some? (why "stuck"))))
      (testing "a lemma whose arguments are not followed gives nothing, and its body is not followed"
        (is (not= :proved (:result (last (:obligations (get found "via_nested")))))
            (results (get found "via_nested"))))
      (testing "nor does one whose precondition is not followed"
        (is (not= :proved (:result (last (:obligations (get found "via_unfollowed")))))
            (results (get found "via_unfollowed"))))
      (testing "a function that rests on a lemma not proved is no definition"
        (is (empty? (:defs-used (get found "user"))))
        (is (= {"leaning" "it assumes the lemma `wrong`, which is not proved"}
               (into {} (:definition-notes (get found "user")))))))))
