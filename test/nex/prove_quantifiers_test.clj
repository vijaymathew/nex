(ns nex.prove-quantifiers-test
  "Proving routines with `all` and `any` and pure functions (nex.prove,
   docs/proposals/static-contracts.md, step 10c): `all` and `any` given a
   `fn` are Z3's `forall` and `exists`, a call of a pure function is
   followed into its body, and a variable a `fn` assigns is known nowhere.
   Each proof of random routines is checked by running them. The tests of
   what Z3 proves run only where Z3 is found."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [nex.confirm :as confirm]
            [nex.eval :as e]
            [nex.prove :as prove]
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
   its runner, whose one context serves every run (the routines tested
   read and change nothing outside themselves), and its context."
  [source]
  (let [f (java.io.File/createTempFile "quantifiers" ".nex")]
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
  "{routine-name [[kind result] ...]} for SOURCE, its functions run with
   what Z3 finds."
  [source path]
  (let [prep (prepared source)]
    (into {} (for [p (v/prove-routines (:routines prep) path (:runner prep) (:context prep))]
               [(:name (:routine p)) (mapv (juxt :kind :result) (:obligations p))]))))

(defn- of-kind [kind found] (filterv #(= kind (first %)) found))

(defn- results [found] (mapv second found))

(defn- obligations
  "The obligations of routine NAME in SOURCE, without Z3."
  [source name]
  (let [prep (prepared source)
        rs (:routines prep)
        contracts (into {} (keep (fn [r] (when (= :function (:kind r)) [(:name r) r]))) rs)]
    (prove/obligations (first (filter #(= name (:name %)) rs)) contracts
                       (v/prove-options (:context prep)))))

;; ---------------------------------------------------------------------------
;; `all` and `any`

(def ^:private none-above
  "function none_above(xs: Array[Integer], limit: Integer): Boolean
  do
    result := xs.all(fn (x: Integer): Boolean => x <= limit)
  end
")

(deftest the-proposal-s-example
  (with-z3 [path]
    (let [found (proofs (str none-above "
function largest(xs: Array[Integer]): Integer
  require
    some: xs.length > 0
  do
    result := xs.get(0)
    from
      let i := 1
    invariant
      in_range: 1 <= i and i <= xs.length
      so_far: none_above(xs.slice(0, i), result)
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
    at_least_all: none_above(xs, result)
  end
") path)]
      (is (every? #(= :proved (second %)) (get found "largest")) (get found "largest")))))

(deftest all-and-any-are-for-every-and-for-some
  (with-z3 [path]
    (let [found (proofs (str none-above "
function has(xs: Array[Integer], v: Integer): Boolean
  do
    result := xs.any(fn (x: Integer): Boolean => x = v)
  end

function first_counts(xs: Array[Integer], limit: Integer): Boolean
  require
    some: not xs.is_empty
  do
    result := none_above(xs, limit)
  ensure
    first_too: result implies xs.get(0) <= limit
  end

function first_found(xs: Array[Integer]): Boolean
  require
    some: not xs.is_empty
  do
    result := has(xs, xs.get(0))
  ensure
    found: result
  end

function wrong_way(xs: Array[Integer], limit: Integer): Boolean
  require
    some: not xs.is_empty
  do
    result := none_above(xs, limit)
  ensure
    all_too: xs.get(0) <= limit implies result
  end

function none_in_empty(xs: Array[Integer], v: Integer): Boolean
  require
    empty: xs.is_empty
  do
    result := has(xs, v)
  ensure
    nothing: not result
  end

function after_a_change(xs: Array[Integer]): Boolean
  require
    some: not xs.is_empty
  do
    xs.set(0, 7)
    result := has(xs, 7)
  ensure
    seen: result
  end
") path)]
      (is (= [:proved] (results (of-kind :ensure (get found "first_counts")))))
      (is (= [:proved] (results (of-kind :ensure (get found "first_found")))))
      (is (= [:failed] (results (of-kind :ensure (get found "wrong_way"))))
          "one element at most the limit says nothing of the others: wrong_way([0, 1], 0)")
      (is (= [:proved] (results (of-kind :ensure (get found "none_in_empty")))))
      (is (= [:proved] (results (of-kind :ensure (get found "after_a_change"))))
          "what `any` asks of is what the array holds then"))))

(deftest a-fn-s-obligations-are-for-each-element
  (with-z3 [path]
    (let [found (proofs "
function inverses(xs: Array[Integer]): Boolean
  do
    result := xs.all(fn (x: Integer): Boolean => 100 / x > 0)
  end

function guarded(xs: Array[Integer]): Boolean
  do
    result := xs.all(fn (x: Integer): Boolean => x /= 0 and 100 / x > 0)
  end

function assumed(xs: Array[Integer]): Integer
  require
    no_zero: xs.all(fn (x: Integer): Boolean => 100 / x /= 0)
  do
    result := 1
  end
" path)]
      (is (= [:failed] (results (of-kind :division (get found "inverses")))) "inverses([0])")
      (is (= [:proved] (results (of-kind :division (get found "guarded")))))
      (is (empty? (of-kind :division (get found "assumed")))
          "a precondition is assumed, not checked: it raised, or the routine runs"))))

(deftest a-string-s-characters
  (with-z3 [path]
    (let [found (proofs "
function is_digit(c: Char): Boolean
  do
    result := c >= #0 and c <= #9
  end

function digits(s: String): Boolean
  do
    result := s.all(fn (c: Char): Boolean do result := is_digit(c) end)
  ensure
    first_digit: result and s.length > 0 implies is_digit(s.char_at(0))
  end

function has_a(s: String): Boolean
  do
    result := s.any(fn (c: Char): Boolean => c = #a)
  ensure
    not_empty: result implies s.length > 0
    wrong: result implies s.starts_with(\"a\")
  end
" path)]
      (is (every? #(= :proved (second %)) (get found "digits")) (get found "digits"))
      (is (= [:proved :failed] (results (of-kind :ensure (get found "has_a"))))
          "has_a(\"ba\")"))))

(deftest what-a-fn-is-not-followed-for
  (with-z3 [path]
    (let [found (proofs (str none-above "
function sign(k: Integer): Integer
  do
    if k > 0 then
      result := 1
    elseif k < 0 then
      result := -1
    end
  end

function joined(xs: Array[Integer]): Boolean
  require
    positive: xs.all(fn (x: Integer): Boolean => x > 0)
  do
    result := xs.all(fn (x: Integer): Boolean => sign(x) = 1)
  ensure
    all_signed: result
  end

let offset := 0

function same(k: Integer): Integer
  do
    result := k + offset
  ensure
    same: result = k
  end

function all_same(xs: Array[Integer]): Boolean
  require
    two: xs.length = 2 and xs.get(0) = 1 and xs.get(1) = 2
  do
    result := xs.all(fn (x: Integer): Boolean => same(x) = x)
  ensure
    not_all: not result
  end

function changing(xs, ys: Array[Integer]): Boolean
  require
    some: not ys.is_empty
  do
    result := xs.all(fn (x: Integer): Boolean do
      ys.remove(0)
      result := true
    end)
  ensure
    still: not ys.is_empty
  end
") path)]
      ;; sign is used as a definition (step 12.3): what it returns, for
      ;; each element, is a term
      (is (= [:proved] (results (of-kind :ensure (get found "joined"))))
          "what sign returns is known for each element")
      (is (= [:failed] (results (of-kind :ensure (get found "all_same"))))
          "what same returns is one value for each element, not one for all: all_same([1, 2])")
      ;; unknown, or failed when the values Z3 suggests make a run remove
      ;; ys's only element
      (is (contains? #{[:unknown] [:failed]} (results (of-kind :ensure (get found "changing"))))
          "a `fn` that changes an array is not followed, and ys may have changed"))))

;; ---------------------------------------------------------------------------
;; A variable a `fn` assigns

(deftest a-variable-a-fn-assigns-is-known-nowhere
  (with-z3 [path]
    (let [found (proofs "
function counted(xs: Array[Integer]): Integer
  do
    let n := 0
    let ys := xs.map(fn (x: Integer): Integer do n := n + 1 result := x end)
    result := n
  ensure
    zero: result = 0
  end

function own_parameter(xs: Array[Integer]): Boolean
  require
    positive: xs.all(fn (x: Integer): Boolean => x > 0)
  do
    let x := 0
    let ys := xs.map(fn (y: Integer): Integer do x := x + y result := y end)
    result := xs.all(fn (x: Integer): Boolean => x > 0)
  ensure
    yes: result
  end

function its_own(xs: Array[Integer]): Integer
  do
    let n := 0
    let ys := xs.map(fn (x: Integer): Integer do
      let n := x
      n := n + 1
      result := n
    end)
    result := n
  ensure
    zero: result = 0
  end
" path)]
      (is (= [:failed] (results (of-kind :ensure (get found "counted"))))
          "counted([1]) is 1: the `fn` changed n")
      (is (= [:proved] (results (of-kind :ensure (get found "its_own"))))
          "a `fn`'s own `let n` is not the routine's")
      (is (= [:proved] (results (of-kind :ensure (get found "own_parameter"))))
          "nor is a `fn`'s parameter x the routine's x that another `fn` assigns"))))

(deftest a-captured-variable-s-reason
  (let [os (:obligations (obligations "
function counted(xs: Array[Integer]): Integer
  do
    let n := 0
    let ys := xs.map(fn (x: Integer): Integer do n := n + 1 result := x end)
    result := n
  ensure
    zero: result = 0
  end
" "counted"))]
    (is (= [{:captured "n"}] (:origins (first (filter #(= :ensure (:kind %)) os))))
        os)))

;; ---------------------------------------------------------------------------
;; Pure functions

(deftest a-pure-function-is-followed-into
  (with-z3 [path]
    (let [found (proofs "
let limit := 3

function twice(k: Integer): Integer
  do
    result := k + k
  end

function sign(k: Integer): Integer
  do
    if k > 0 then
      result := 1
    elseif k < 0 then
      result := -1
    end
  end

function under(k: Integer): Boolean
  do
    result := k < limit
  end

function fact(k: Integer): Integer
  do
    if k <= 1 then
      result := 1
    else
      result := k * fact(k - 1)
    end
  end

function even(k: Integer): Boolean
  require
    small: k >= -1000 and k <= 1000
  do
    result := twice(k) % 2 = 0
  ensure
    always: result
  end

function signs(k: Integer): Integer
  require
    positive: k > 0
  do
    result := sign(k)
  ensure
    one: result = 1
  end

function below(k: Integer): Boolean
  require
    small: k < 0
  do
    result := under(k)
  ensure
    yes: result
  end

function checked(k: Integer): Integer
  do
    if k < 0 then
      raise \"negative\"
    end
    result := k
  end

function uses_checked(k: Integer): Integer
  do
    result := checked(k)
  ensure
    not_negative: result >= 0
  end

function pair(a, b: Integer): Array[Integer]
  do
    result := [a, b]
  end

function uses_pair(xs: Array[Integer], a: Integer): Integer
  do
    result := pair(a, 2).get(1)
  ensure
    two: result = 2
  end

function square_plus(k: Integer): Integer
  require
    small: k >= -1000 and k <= 1000
  do
    let t := k * k
    result := t + 1
  end

function uses_square(k: Integer): Integer
  require
    small: k >= -1000 and k <= 1000
  do
    result := square_plus(k)
  ensure
    positive: result > 0
  end

function fact_one(k: Integer): Integer
  require
    small: k = 1
  do
    result := fact(k)
  ensure
    one: result = 1
  end

function fact_two(k: Integer): Integer
  require
    small: k = 2
  do
    result := fact(k)
  ensure
    two: result = 2
  end
" path)]
      (is (= [:proved] (results (of-kind :ensure (get found "even")))))
      (is (= [:proved] (results (of-kind :ensure (get found "signs"))))
          "an `if` in the function is followed too")
      (is (= [:unknown] (results (of-kind :ensure (get found "below"))))
          "under reads a top-level variable: it is not pure, and judged by its contract")
      (is (= [:proved] (results (of-kind :ensure (get found "uses_checked"))))
          "where the call runs, it returned: k was not negative")
      (is (every? #(= :proved (second %)) (get found "uses_pair"))
          "a new array the function returns is known")
      (is (= [:proved] (results (of-kind :ensure (get found "uses_square"))))
          "a `let` in the function is followed")
      (is (= [:proved] (results (of-kind :ensure (get found "fact_one"))))
          "fact is followed one level down")
      (is (= [:unknown] (results (of-kind :ensure (get found "fact_two"))))
          "but where it calls itself, it is judged by its contract"))))

;; ---------------------------------------------------------------------------
;; `slice`

(deftest slices
  (with-z3 [path]
    (let [found (proofs "
function middle(xs: Array[Integer], a, b: Integer): Integer
  do
    result := xs.slice(a, b).length
  ensure
    fits: result <= xs.length
  end

function last_one(xs: Array[Integer]): Array[Integer]
  require
    some: not xs.is_empty
  do
    result := xs.slice(-1, xs.length)
  ensure
    one: result.length = 1
    last: result.get(0) = xs.get(xs.length - 1)
  end

function clamped(xs: Array[Integer]): Boolean
  require
    short: xs.length <= 50
  do
    result := true
  ensure
    all: xs.slice(-100, 100).length = xs.length
    none: xs.slice(100, 100).is_empty
  end
" path)]
      (is (= [:failed :proved] (results (get found "middle")))
          "middle([0], 1, 0): a start after the end raises")
      (is (every? #(= :proved (second %)) (get found "last_one")) (get found "last_one"))
      (is (every? #(= :proved (second %)) (get found "clamped")) (get found "clamped")))))

;; ---------------------------------------------------------------------------
;; Random routines

(defn- test-of-x
  "A Boolean of `x`, an element, and of BOUND."
  [bound]
  (gen/let [b bound]
    (gen/elements [(str "x <= " b) (str "x = " b) (str "x > " b)
                   (str "twice(x) >= " b) (str "x /= 0 and 6 / x > " b)
                   (str "x /= 0 and 6 / x > " b) (str "6 / x > " b)
                   "is_small(x)" "sign(x) = 1"])))

(defn- condition-of
  "A condition over ARRAY-NAME and BOUND."
  [array-name bound]
  (gen/one-of
   [(gen/let [a array-name t (test-of-x bound) q (gen/elements ["all" "any"])]
      (str a "." q "(fn (x: Integer): Boolean => " t ")"))
    (gen/let [a array-name t (test-of-x bound) q (gen/elements ["all" "any"])]
      (str a "." q "(fn (x: Integer): Boolean => " t ")"))
    (gen/let [a array-name b bound q (gen/elements ["all" "any"]) guard (gen/elements ["x /= 0 and " ""])]
      (str a "." q "(fn (x: Integer): Boolean => " guard "6 / x > " b ")"))
    (gen/let [a array-name b bound] (str "none_above(" a ", " b ")"))
    (gen/let [a array-name b bound] (str "none_above(" a ".slice(0, i), " b ")"))
    (gen/let [a array-name b bound] (str "has(" a ", " b ")"))
    (gen/let [b bound c bound] (str "twice(" b ") > " c))
    (gen/let [b bound] (str "sign(" b ") >= 0"))
    (gen/let [a array-name] (str a ".length > i"))
    (gen/elements ["true" "s.all(fn (c: Char): Boolean => c >= #a)"
                   "s.any(fn (c: Char): Boolean => c = #b)"])]))

(def ^:private condition
  "A condition over the routine's variables."
  (condition-of (gen/elements ["xs" "ys" "zs"])
                (gen/elements ["n" "i" "0" "1" "xs.length" "twice(i)"])))

(def ^:private precondition
  "A condition over the routine's parameters."
  (gen/one-of
   [(condition-of (gen/elements ["xs" "ys"]) (gen/elements ["i" "0" "1" "xs.length" "twice(i)"]))
    (gen/elements ["true" "i >= 0" "not xs.is_empty" "xs.length = ys.length"])]))

(def ^:private array-name (gen/elements ["xs" "ys" "zs"]))

(def ^:private bound (gen/elements ["n" "i" "0" "1" "xs.length" "twice(i)"]))

(def ^:private statement
  (gen/one-of
   [(gen/let [a array-name b bound] (str a ".add(" b ")"))
    (gen/let [a array-name] (str "if not " a ".is_empty then " a ".remove(0) end"))
    (gen/let [a array-name b bound] (str "if not " a ".is_empty then " a ".set(0, " b ") end"))
    (gen/let [a array-name] (str "n := " a ".length"))
    (gen/let [b bound] (str "n := twice(" b ")"))
    (gen/let [b bound] (str "n := sign(" b ")"))
    (gen/let [c condition] (str "if " c " then n := n + 1 end"))
    (gen/let [a array-name] (str "zs := " a ".map(fn (x: Integer): Integer do n := n + x result := x end)"))
    (gen/let [a array-name] (str "zs := " a ".slice(1, " a ".length)"))]))

(def ^:private routine-gen
  (gen/let [pre precondition body (gen/vector statement 1 4) posts (gen/vector condition 1 3)]
    (str "function twice(k: Integer): Integer
  do
    result := k + k
  end

function sign(k: Integer): Integer
  do
    if k > 0 then
      result := 1
    elseif k < 0 then
      result := -1
    end
  end

function is_small(k: Integer): Boolean
  do
    result := k >= -1 and k <= 1
  end

function none_above(a: Array[Integer], limit: Integer): Boolean
  do
    result := a.all(fn (x: Integer): Boolean => x <= limit)
  end

function has(a: Array[Integer], v: Integer): Boolean
  do
    result := a.any(fn (x: Integer): Boolean => x = v)
  end

function r(xs, ys: Array[Integer], i: Integer, s: String): Integer
  require
    pre: " pre "
  do
    let n := 0
    let zs := ys
"
         (str/join "" (map #(str "    " % "\n") body))
         "    result := n
  ensure
"
         (str/join "" (map-indexed #(str "    post_" %1 ": " %2 "\n") posts))
         "  end
")))

(def ^:private routine-count 60)

(def ^:private arrays [[] [0] [1 2] [2 -1 0]])

(defn- array-values
  [p items ref]
  (into {p ref (prove/array-value-name p nil) (count items)}
        (map-indexed (fn [i x] [(prove/array-value-name p i) x]) items)))

(def ^:private inputs
  "Every pair of arrays, a pair that is one array, each i and each s."
  (vec (for [xs arrays
             [ys same?] (concat (map vector arrays (repeat false)) [[xs true]])
             i [-1 0 1 2]
             s ["" "ab" "b1"]]
         (merge (array-values "xs" xs 1)
                (array-values "ys" ys (if same? 1 2))
                {"i" i "s" s}))))

(deftest z3-proofs-with-quantifiers-hold-when-run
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
        (println "quantifier proofs checked by running them:" @counted)
        (is (< 10 (get @counted :ensure 0)) @counted)
        (is (< 5 (get @counted :division 0)) @counted)))))
