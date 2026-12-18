(ns nex.prove-definitions-test
  "Functions used as definitions (nex.prove, nex.verify,
   docs/proposals/static-contracts.md, Functions as definitions, step
   12.3): a pure function with no loop, its recursion proved to end and
   every obligation in it proved, is given to Z3 as what it computes, so
   that proofs that call it know its result for any argument. Each proof is
   checked by running the routines. These tests run only where Z3 is found."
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
  (let [f (java.io.File/createTempFile "definitions" ".nex")]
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

(def ^:private sum-to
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
")

(deftest a-loop-specified-by-a-recursive-function
  (with-z3 [path]
    (let [found (proofs (str sum-to "
function total(n: Integer): Integer
  require
    in_range: 0 <= n and n <= 1000000
  do
    result := 0
    from
      let i := 0
    invariant
      bounded: 0 <= i and i <= n
      so_far: result = sum_to(i)
    variant
      n - i
    until
      i = n
    do
      i := i + 1
      result := result + i
    end
  ensure
    same: result = sum_to(n)
  end

function off_by_one(n: Integer): Integer
  require
    in_range: 0 <= n and n <= 1000000
  do
    result := 0
    from
      let i := 0
    invariant
      bounded: 0 <= i and i <= n
      so_far: result = sum_to(i)
    variant
      n - i
    until
      i = n
    do
      i := i + 1
      result := result + i + 1
    end
  end
") path)]
      (testing "the function is proved, and so used as a definition"
        (is (all-proved? (get found "sum_to")) (results (get found "sum_to"))))
      (testing "what it computes proves the loop"
        (is (all-proved? (get found "total")) (results (get found "total")))
        (is (= #{"sum_to"} (:defs-used (get found "total")))))
      (testing "and a wrong invariant is not proved, but found failing"
        (is (some #(= [:invariant-kept :failed] %) (results (get found "off_by_one")))
            (results (get found "off_by_one")))))))

(deftest a-definition-follows-every-branch
  (with-z3 [path]
    (let [found (proofs "function by_cases(n: Integer): Integer
  do
    if n > 10 then
      result := 1
    elseif n > 5 then
      result := 2
    else
      result := 3
    end
  end

function use_cases(): Integer
  do
    result := by_cases(7) + by_cases(20) + by_cases(0)
  ensure
    six: result = 6
  end

function for_any(n: Integer): Integer
  do
    result := by_cases(n)
  ensure
    one_of: result >= 1 and result <= 3
    large: n > 10 implies result = 1
  end

function use_cases_wrong(): Integer
  do
    result := by_cases(7)
  ensure
    wrong: result = 1
  end

function checked(k: Integer): Integer
  require
    small: k < 100
  do
    if k < 0 then
      raise \"negative\"
    end
    result := k + 1
  end

function uses_checked(k: Integer): Integer
  require
    small: k < 100
  do
    result := checked(k)
  ensure
    positive: result > 0
    exact: result = k + 1
  end
" path)]
      (is (all-proved? (get found "use_cases")) (results (get found "use_cases")))
      (is (all-proved? (get found "for_any")) (results (get found "for_any")))
      (is (= [[:ensure :failed]] (results (get found "use_cases_wrong"))))
      (testing "where a call returns, the function did not raise"
        (is (all-proved? (get found "uses_checked")) (results (get found "uses_checked")))
        (is (= #{"checked"} (:defs-used (get found "uses_checked"))))))))

(deftest a-definition-may-use-another
  (with-z3 [path]
    (let [found (proofs (str sum-to "
function doubled(n: Integer): Integer
  require
    in_range: 0 <= n and n <= 1000000
  do
    result := 2 * sum_to(n)
  end

function use_doubled(): Integer
  do
    result := doubled(3)
  ensure
    twelve: result = 12
  end
") path)]
      (is (all-proved? (get found "use_doubled")) (results (get found "use_doubled")))
      (is (= #{"doubled"} (:defs-used (get found "use_doubled")))))))

(deftest a-cycle-of-calls-is-used-as-a-whole
  (with-z3 [path]
    (let [found (proofs "function is_even(n: Integer): Boolean
  require
    natural: n >= 0
  variant
    n
  do
    if n = 0 then
      result := true
    else
      result := is_odd(n - 1)
    end
  end

function is_odd(n: Integer): Boolean
  require
    natural: n >= 0
  variant
    n
  do
    if n = 0 then
      result := false
    else
      result := is_even(n - 1)
    end
  end

function use_parity(): Boolean
  do
    result := is_even(4) and is_odd(3) and not is_even(5)
  ensure
    holds: result
  end
" path)]
      (is (all-proved? (get found "use_parity")) (results (get found "use_parity")))
      (is (contains? (:defs-used (get found "use_parity")) "is_even")))))

(deftest what-is-not-used-as-a-definition-and-why
  (with-z3 [path]
    (let [found (proofs "let limit := 10

function liar(b: Boolean): Boolean
  do
    result := not liar(b)
  end

function use_liar(): Boolean
  do
    result := liar(true)
  ensure
    absurd: false
  end

function ping(b: Boolean): Boolean
  do
    result := not pong(b)
  end

function pong(b: Boolean): Boolean
  do
    result := ping(b)
  end

function use_ping(): Boolean
  do
    result := ping(true)
  ensure
    absurd: false
  end

function looped(n: Integer): Integer
  require
    small: 0 <= n and n <= 100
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

function capped(n: Integer): Integer
  do
    result := n.min(limit)
  end

function overflowing(n: Integer): Integer
  do
    result := n + 1
  end

function caller(n: Integer): Integer
  require
    small: 0 <= n and n <= 100
  do
    result := looped(n) + capped(n) + overflowing(n)
  ensure
    sum: result >= 0
  end
" path)
          notes (into {} (:definition-notes (get found "caller")))]
      (testing "a function that calls itself with no variant is no definition: it could say anything"
        (is (= [[:ensure :unknown]] (results (get found "use_liar"))))
        (is (= [[:ensure :unknown]] (results (get found "use_ping"))))
        (is (empty? (:defs-used (get found "use_liar"))))
        (is (empty? (:defs-used (get found "use_ping")))))
      (testing "the reasons"
        (is (= "it has a loop" (get notes "looped")))
        (is (= "it is not pure" (get notes "capped")))
        (is (= "not every obligation in it is proved" (get notes "overflowing"))))
      (testing "and the report says them"
        (let [out (with-out-str (v/print-routines "f.nex" (vals found) true))]
          (is (str/includes? out "judges calls of `looped` by its contract only: it has a loop") out)
          (is (str/includes? out "judges calls of `liar` by its contract only: it calls itself, and has no variant") out))))))

(deftest a-routine-of-its-own-cycle-is-judged-by-its-contract
  ;; else its proof would assume what it is to prove
  (with-z3 [path]
    (let [found (proofs (str sum-to "
function wrong_sum(n: Integer): Integer
  require
    in_range: 0 <= n and n <= 1000000
  variant
    n
  do
    if n = 0 then
      result := 0
    else
      result := n + wrong_sum(n - 1)
    end
  ensure
    bounded: 0 <= result and result <= n * 1000000
    claim: result = sum_to(n) + 1
  end
") path)]
      (is (not (all-proved? (get found "wrong_sum"))) (results (get found "wrong_sum")))
      (testing "a function's own proof does not use its own definition"
        (is (not (contains? (:defs-used (get found "sum_to")) "sum_to")))
        (is (not (contains? (:defs-used (get found "wrong_sum")) "wrong_sum")))))))

(def ^:private max-of
  "function max_of(xs: Array[Integer], n: Integer): Integer
  require
    in_range: 1 <= n and n <= xs.length
  variant
    n
  do
    if n = 1 then
      result := xs.get(0)
    else
      result := max_of(xs, n - 1)
      if xs.get(n - 1) > result then
        result := xs.get(n - 1)
      end
    end
  end

function count_of(xs: Array[Integer], n, v: Integer): Integer
  require
    in_range: 0 <= n and n <= xs.length
  variant
    n
  do
    if n = 0 then
      result := 0
    elseif xs.get(n - 1) = v then
      result := count_of(xs, n - 1, v) + 1
    else
      result := count_of(xs, n - 1, v)
    end
  ensure
    bounded: 0 <= result and result <= n
  end

function first_of(xs: Array[Integer]): Integer
  require
    not_empty: xs.length >= 1
  do
    result := xs.get(0)
  end
")

(deftest a-function-may-read-arrays
  (with-z3 [path]
    (let [found (proofs (str max-of "
function largest(xs: Array[Integer]): Integer
  require
    not_empty: xs.length >= 1
  do
    result := xs.get(0)
    from
      let i := 1
    invariant
      counted: 1 <= i and i <= xs.length
      so_far: result = max_of(xs, i)
    variant
      xs.length - i
    until
      i = xs.length
    do
      if xs.get(i) > result then
        result := xs.get(i)
      end
      i := i + 1
    end
  ensure
    largest: result = max_of(xs, xs.length)
  end

function use_count(): Integer
  do
    result := count_of([1, 2, 1, 3], 4, 1)
  ensure
    two: result = 2
  end

function changed(xs: Array[Integer]): Integer
  require
    not_empty: xs.length >= 1
  do
    xs.set(0, 5)
    result := first_of(xs)
  ensure
    five: result = 5
    wrong: result = old first_of(xs)
  end

function shared(xs, ys: Array[Integer]): Integer
  require
    not_empty: xs.length >= 1 and ys.length >= 1
  do
    ys.set(0, 7)
    result := first_of(xs)
  ensure
    wrong: result = old first_of(xs)
  end

function emptied(xs: Array[Integer]): Integer
  require
    not_empty: xs.length >= 1
  do
    result := count_of(xs, xs.length, 0)
    xs.add(0)
  ensure
    one_more: count_of(xs, xs.length, 0) = result + 1
  end

function zeroed(xs: Array[Integer]): Integer
  require
    two: xs.length = 2
  do
    xs.set(0, 0)
    xs.set(1, 0)
    result := count_of(xs, xs.length, 0)
  ensure
    both: result = 2
  end
") path)]
      (testing "a loop specified by a recursive function over an array"
        (is (all-proved? (get found "largest")) (results (get found "largest")))
        (is (= #{"max_of"} (:defs-used (get found "largest")))))
      (testing "a new array passed to one is followed"
        (is (all-proved? (get found "use_count")) (results (get found "use_count"))))
      (testing "after an array changes, a definition is used with what it holds then"
        (is (= [[:index :proved] [:ensure :proved] [:ensure :failed]] (results (get found "changed"))))
        (is (all-proved? (get found "zeroed")) (results (get found "zeroed"))))
      (testing "but that `add` keeps what count_of says of the elements before, for any length, needs induction: a lemma"
        (is (= [:ensure :unknown] (last (results (get found "emptied")))) (results (get found "emptied"))))
      (testing "and through another name for the array"
        (is (= [:ensure :failed] (last (results (get found "shared")))) (results (get found "shared")))))))

(deftest a-function-that-changes-an-array-is-no-definition
  ;; a definition says what a function returns, not what it changes
  (with-z3 [path]
    (let [found (proofs "function shrink(xs: Array[Integer]): Integer
  require
    some: xs.length > 0
  do
    xs.remove(0)
    result := 1
  end

function emptied(xs: Array[Integer]): Integer
  require
    one: xs.length = 1
  do
    result := shrink(xs) + xs.get(0)
  end

function counted(xs: Array[Integer]): Integer
  require
    one: xs.length = 1
  do
    result := shrink(xs)
  ensure
    gone: xs.length = 0
  end
" path)]
      (is (= [:failed] (map second (filter #(= :index (first %)) (results (get found "emptied")))))
          "emptied([5]) breaks it: shrink removed the only element")
      (is (empty? (:defs-used (get found "emptied"))))
      (is (= [:ensure :unknown] (last (results (get found "counted")))))
      (is (= "it changes an array" (get (into {} (:definition-notes (get found "emptied"))) "shrink"))))))

(deftest no-definition-reads-arrays-a-task-may-change
  ;; a task may change an array between two calls: what one call's
  ;; definition read, the next may not
  (with-z3 [path]
    (let [found (proofs (str max-of "
function again(xs: Array[Integer]): Integer
  require
    not_empty: xs.length >= 1
  do
    result := first_of(xs)
  ensure
    same: result = first_of(xs)
  end

function answer(): Integer
  do
    let t: Task[Integer] := spawn do
      result := 42
    end
    result := 0
  end
") path)]
      (is (= [[:ensure :unknown]] (results (get found "again"))))
      (is (empty? (:defs-used (get found "again")))))))

;; Random functions with no loop, their calls checked by running them.

(def ^:private small (gen/fmap str (gen/choose -3 5)))

(def ^:private int-term
  (gen/one-of [small (gen/elements ["a" "b" "a + b" "a - b" "2 * a" "a / 2" "b % 3"])]))

(def ^:private comparison (gen/elements ["<" "<=" ">" ">=" "=" "/="]))

(def ^:private test-gen
  (gen/let [op comparison x int-term y int-term] (str x " " op " " y)))

(def ^:private body
  (gen/let [c1 test-gen c2 test-gen r1 int-term r2 int-term r3 int-term shape (gen/choose 0 2)]
    (case shape
      0 (str "    result := " r1 "\n")
      1 (str "    if " c1 " then\n      result := " r1 "\n    else\n      result := " r2 "\n    end\n")
      2 (str "    if " c1 " then\n      result := " r1 "\n    elseif " c2 " then\n      result := " r2
             "\n    else\n      result := " r3 "\n    end\n"))))

(def ^:private claim
  (gen/let [op comparison c small x (gen/elements ["result" "result - f(x, 1)" "f(y, x) + result"])]
    (str x " " op " " c)))

(def ^:private routine-gen
  (gen/let [b body claims (gen/vector claim 1 3)]
    (str "function f(a, b: Integer): Integer
  require
    small: -100 <= a and a <= 100 and -100 <= b and b <= 100
  do
" b "  end

function r(x, y: Integer): Integer
  require
    small: -10 <= x and x <= 10 and -10 <= y and y <= 10
  do
    result := f(x, y)
  ensure
"
         (str/join "" (map-indexed #(str "    claim_" %1 ": " %2 "\n") claims))
         "  end
")))

(def ^:private routine-count 60)

(def ^:private inputs
  (vec (for [x (range -10 11 2) y (range -10 11 3)] {"x" x "y" y})))

(deftest z3-proofs-with-definitions-hold-when-run
  (with-z3 [path]
    (let [counted (atom 0)
          used (atom 0)]
      (doseq [source (map #(gen/generate routine-gen 6 %) (range routine-count))
              :let [prep (try (prepared source) (catch Exception _ nil))]
              :when prep]
        (let [p (first (filter #(= "r" (:name (:routine %)))
                               (v/prove-routines (:routines prep) path nil (:context prep))))
              proved (filter #(and (= :ensure (:kind %)) (= :proved (:result %))) (:obligations p))
              runs (mapv #(confirm/run-function (:runner prep) "r" %) inputs)]
          (when (seq (:defs-used p)) (swap! used inc))
          (doseq [o proved]
            (swap! counted inc)
            (doseq [run runs]
              (is (not (confirm/breaks? o run)) [source (:text run) (:message (:outcome run))])))))
      (testing "and enough are proved for this to test something"
        (println "postconditions proved with definitions, checked by running them:" @counted
                 "in" @used "routines that used one")
        (is (< 20 @counted))
        (is (< 30 @used))))))

;; Random routines that change arrays between calls of functions that read
;; them, each proof checked by running them, with the two arrays apart and
;; the same.

(def ^:private array-statement
  (gen/elements ["    xs.set(0, k)\n" "    ys.set(ys.length - 1, k)\n" "    xs.add(k)\n"
                 "    result := result + count_of(xs, xs.length, k)\n"
                 "    result := max_of(ys, ys.length)\n"
                 "    result := first_of(xs)\n"]))

(def ^:private array-claim
  (gen/elements ["result = count_of(xs, xs.length, k)" "result >= count_of(ys, ys.length, k)"
                 "count_of(xs, xs.length, k) = old count_of(xs, xs.length, k)"
                 "max_of(xs, xs.length) >= first_of(xs)" "max_of(ys, ys.length) = old max_of(ys, ys.length)"
                 "first_of(xs) = k" "result <= max_of(ys, ys.length)" "result = first_of(xs)"
                 "count_of(ys, ys.length, k) <= old count_of(ys, ys.length, k)"]))

(def ^:private array-routine-gen
  (gen/let [stmts (gen/vector array-statement 1 3) claims (gen/vector array-claim 1 3)]
    (str max-of "
function r(xs, ys: Array[Integer], k: Integer): Integer
  require
    lens: 1 <= xs.length and xs.length <= 4 and 1 <= ys.length and ys.length <= 4
    small: -3 <= k and k <= 3
  do
" (str/join "" stmts) "  ensure
" (str/join "" (map-indexed #(str "    claim_" %1 ": " %2 "\n") claims)) "  end
")))

(def ^:private array-inputs
  (vec (for [xs [[1] [2 1] [0 3 3] [3 -1 3 0]]
             ys [:same [3] [1 1] [-2 0 3]]
             k [-1 1 3]
             :let [ys* (if (= :same ys) xs ys)]]
         (merge {"xs" 1 "ys" (if (= :same ys) 1 2) "k" k
                 "xs#length" (count xs) "ys#length" (count ys*)}
                (into {} (map-indexed (fn [i x] [(str "xs#" i) x]) xs))
                (into {} (map-indexed (fn [i x] [(str "ys#" i) x]) ys*))))))

(deftest z3-proofs-with-array-definitions-hold-when-run
  (with-z3 [path]
    (let [counted (atom 0)
          used (atom 0)]
      (doseq [source (map #(gen/generate array-routine-gen 6 %) (range routine-count))
              :let [prep (try (prepared source) (catch Exception _ nil))]
              :when prep]
        (let [p (first (filter #(= "r" (:name (:routine %)))
                               (v/prove-routines (:routines prep) path nil (:context prep))))
              proved (filter #(and (= :ensure (:kind %)) (= :proved (:result %))) (:obligations p))
              runs (mapv #(confirm/run-function (:runner prep) "r" %) array-inputs)]
          (when (seq (:defs-used p)) (swap! used inc))
          (doseq [run runs]
            (is (nil? (:skipped run)) (:skipped run)))
          (doseq [o proved]
            (swap! counted inc)
            (doseq [run runs]
              (is (not (confirm/breaks? o run)) [source (:text run) (:message (:outcome run))])))))
      (testing "and enough are proved for this to test something"
        (println "postconditions proved with array definitions, checked by running them:" @counted
                 "in" @used "routines that used one")
        (is (< 20 @counted))
        (is (< 30 @used))))))
