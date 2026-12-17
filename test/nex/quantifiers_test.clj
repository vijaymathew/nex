(ns nex.quantifiers-test
  "`across S as x all P end` and `some`, and `lo |..| hi` after `across`
   (docs/proposals/static-contracts.md, Quantifiers, step 12.2): what they
   give when run, on both backends; their type errors; how they are laid
   out; and, in `nex verify`, quantifiers as Z3's `forall` and `exists`, a
   loop over an interval, and a quantifier as a known condition. Each proof
   of random routines is checked by running them. The tests of what Z3
   proves run only where Z3 is found."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [nex.confirm :as confirm]
            [nex.eval :as e]
            [nex.fmt :as fmt]
            [nex.parser :as p]
            [nex.prove :as prove]
            [nex.typechecker :as tc]
            [nex.verify :as v]
            [nex.z3 :as z3]))

(defn- run-backend
  "Printed output of CODE, and the message of the error it stops with, if
   any, on one backend."
  [code interpret? opts]
  (let [f (java.io.File/createTempFile "quantifiers" ".nex")]
    (try
      (spit f code)
      (let [failure (atom nil)
            out (with-out-str
                  (try
                    (e/eval-file (.getPath f) (assoc opts :interpret? interpret?))
                    (catch Exception ex (reset! failure (ex-message ex)))))]
        (is (not (str/includes? out "falling back to the tree-walking interpreter"))
            (str "compiled backend declined this program:\n" out))
        {:out (str/split-lines (str/trim-newline out)) :error @failure})
      (finally (.delete f)))))

(defn- both
  "What CODE does on the compiled backend, asserted to be what it does on
   the interpreter."
  ([code] (both code {}))
  ([code opts]
   (let [compiled (run-backend code false opts)]
     (is (= (run-backend code true opts) compiled) "compiled and interpreted runs must agree")
     compiled)))

(defn- type-errors
  "The errors that stop CODE before it runs, as one string, or nil."
  [code]
  (let [f (java.io.File/createTempFile "quantifiers" ".nex")]
    (try
      (spit f code)
      (e/prepare-file (.getPath f) {})
      nil
      (catch Exception ex (ex-message ex))
      (finally (.delete f)))))

;; ---------------------------------------------------------------------------
;; When the program runs

(deftest a-quantifier-is-true-or-false
  (is (= {:out ["true" "false" "false" "true" "true" "false" "true" "false"] :error nil}
         (both "let xs := [3, 1, 2]
let none: Array[Integer] := []
print(across xs as x all x > 0 end)
print(across xs as x all x > 1 end)
print(across xs as x some x > 3 end)
print(across xs as x some x = 2 end)
print(across none as x all x > 0 end)
print(across none as x some x > 0 end)
print(across \"abc\" as c all c /= #z end)
print(across \"abc\" as c all c /= #b end)
"))))

(deftest an-interval-is-the-integers-from-lo-to-hi
  (is (= {:out ["1" "2" "3" "5" "\"done\"" "true" "false" "9223372036854775806" "9223372036854775807"] :error nil}
         (both "across 1 |..| 3 as i do
  print(i)
end
across 5 |..| 5 as i do
  print(i)
end
across 3 |..| 1 as i do
  print(i)
end
print(\"done\")
print(across 1 |..| 10 as i all i * i >= i end)
print(across -2 |..| 2 as i some i * i = 2 end)
across 9223372036854775806 |..| 9223372036854775807 as i do
  print(i)
end
"))))

(deftest it-stops-at-the-element-that-decides
  (testing "`all` stops at the first false, `some` at the first true"
    (is (= {:out ["false" "true"] :error nil}
           (both "print(across [1, 0] as d all 10 / d > 100 end)
print(across [1, 0] as d some 10 / d = 10 end)
"))))
  (testing "an element before the one that decides may raise"
    (is (re-find #"(?i)division by zero"
                 (str (:error (both "print(across [0, 1] as d some 10 / d = 10 end)\n")))))))

(deftest any-collection-an-across-goes-through
  (is (= {:out ["true" "true" "true" "true" "true"] :error nil}
         (both "class Evens inherit Iterable[Integer]
  feature
    cursor: Cursor[Integer]
      do
        result := [2, 4, 6].cursor
      end
end

print(across {\"a\": 1, \"b\": 2} as e some e.value = 2 end)
print(across #{1, 2, 3} as v all v < 4 end)
print(across create Evens as v all v % 2 = 0 end)
print(across [[1, 2], [3]] as row all across row as v some v > 0 end end)
let f := fn (n: Integer): Boolean => across 1 |..| n as i all i <= n end
print(f(4))
"))))

(def ^:private contracts-program
  "function largest(xs: Array[Integer]): Integer
  require
    not_empty: xs.length > 0
  do
    result := xs.get(0)
    across xs as x after seen
    invariant
      upper: across seen as y all y <= result end
    do
      if x > result then
        result := x
      end
    end
  ensure
    upper: across xs as x all x <= result end
    attained: across xs as x some x = result end
  end

function positives(xs: Array[Integer]): Integer
  require
    all_positive: across xs as x all x > 0 end
  do
    result := xs.length
  end

class Stack
  create
    make() do
      items := []
    end
  feature
    items: Array[Integer]
    push(v: Integer)
      require
        positive: v > 0
      do
        items.add(v)
      ensure
        kept: across 0 |..| old items.length - 1 as i all items.get(i) = (old items).get(i) end
      end
    sneak(v: Integer)
      do
        items.add(v)
      end
  invariant
    all_positive: across items as v all v > 0 end
end
")

(deftest a-quantifier-in-each-kind-of-contract
  (testing "every contract holds"
    (is (= {:out ["9" "2"] :error nil}
           (both (str contracts-program "
let s := create Stack.make
s.push(5)
s.push(7)
print(largest([3, 9, 4]))
print(positives([1, 2]))
")))))
  (testing "a precondition that does not hold"
    (is (re-find #"all_positive" (str (:error (both (str contracts-program "print(positives([1, 0]))\n")))))))
  (testing "a class invariant that does not hold"
    (is (re-find #"all_positive" (str (:error (both (str contracts-program "
let s := create Stack.make
s.sneak(-1)
"))))))))

(deftest without-contracts-a-quantifier-in-one-is-not-evaluated
  (is (= {:out ["2"] :error nil}
         (both "function f(xs: Array[Integer]): Integer
  require
    fine: across xs as x all 10 / x > 0 end
  do
    result := xs.length
  end

print(f([0, 1]))
" {:skip-contracts? true}))))

(deftest a-quantifier-s-variable-hides-a-parameter-in-an-inherited-contract
  (testing "a quantifier's variable named like a parameter is not renamed with it"
    (is (= {:out ["true"] :error nil}
           (both "class A
  feature
    f(n: Integer, xs: Array[Integer]): Boolean
      require
        big: n > 0 and across xs as n all n < 100 end
      do
        result := true
      end
end

class B inherit A
  feature
    f(m: Integer, ys: Array[Integer]): Boolean
      do
        result := true
      end
end

let b: A := create B
print(b.f(500, [1]))
"))))
  (is (= {:out ["true"] :error "Precondition violation: bigger"}
         (update (both "class A
  feature
    f(n: Integer, xs: Array[Integer]): Boolean
      require
        bigger: across xs as v all v < n end
      do
        result := true
      end
end

class B inherit A
  feature
    f(m: Integer, ys: Array[Integer]): Boolean
      do
        result := true
      end
end

let b: A := create B
print(b.f(5, [1, 2]))
print(b.f(1, [1, 2]))
") :error #(some-> % str/split-lines first))))
  (testing "a parameter named as a quantifier's variable would be captured"
    (is (re-find #"Parameter 'v' of 'f' in class 'B'"
                 (str (type-errors "class A
  feature
    f(n: Integer, xs: Array[Integer]): Boolean
      require
        bigger: across xs as v all v < n end
      do
        result := true
      end
end

class B inherit A
  feature
    f(v: Integer, ys: Array[Integer]): Boolean
      do
        result := true
      end
end
"))))))

;; ---------------------------------------------------------------------------
;; Syntax and types

(deftest all-and-some-are-names-elsewhere
  (is (= {:out ["1" "2"] :error nil}
         (both "let all := 1
let some := all + 1
print(all)
print(some)
"))))

(deftest type-errors-of-a-quantifier
  (testing "an interval's bounds are Integers"
    (is (re-find #"The (start|end) of an interval `lo \|\.\.\| hi` must be an Integer"
                 (str (type-errors "print(across 1 |..| \"a\" as i all i > 0 end)\n")))))
  (testing "what it says of each element is a Boolean"
    (is (re-find #"must be a Boolean"
                 (str (type-errors "print(across [1] as x all x + 1 end)\n")))))
  (testing "`all` or `some`, nothing else"
    (is (re-find #"Expected 'all' or 'some'"
                 (str (type-errors "print(across [1] as x every x > 0 end)\n")))))
  (testing "the variable is known only in the quantifier"
    (is (re-find #"Undefined variable: x"
                 (str (type-errors "print(across [1] as x all x > 0 end)\nprint(x)\n")))))
  (testing "`old` cannot read the quantifier's variable, which has no value on entry"
    (is (re-find #"'old' may not read 'i'"
                 (str (type-errors "class S
  create
    make() do
      items := []
    end
  feature
    items: Array[Integer]
    push(v: Integer)
      do
        items.add(v)
      ensure
        kept: across 0 |..| 0 as i all items.get(i) = old items.get(i) end
      end
end
"))))))

(defn- lines [& ls] (str (str/join "\n" ls) "\n"))

(deftest how-it-is-laid-out
  (testing "as an error message shows it"
    (is (= "across 1 |..| n - 1 as i all xs.get(i) > 0 and across ys as y some y = i end end"
           (fmt/format-expression
            (-> (p/ast "let b := across 1 |..| n - 1 as i all xs.get(i) > 0 and across ys as y some y = i end end")
                :statements first :value)))))
  (testing "by nex format, on one line or several"
    (let [formatted (lines "function is_sorted(xs: Array[Integer]): Boolean"
                           "do"
                           "  result := across 1 |..| xs.length - 1 as i all xs.get(i - 1) <= xs.get(i) end"
                           "ensure"
                           "  same: result = across 1 |..| xs.length - 1 as i all"
                           "    xs.get(i - 1) <= xs.get(i)"
                           "  end"
                           "  also: result implies"
                           "    across xs as x some"
                           "      x = x"
                           "    end"
                           "end"
                           ""
                           "across 1 |..| 3 as k do"
                           "  print(k)"
                           "end")]
      (is (= formatted (fmt/format-code (str/replace formatted #"(?m)^ +" ""))))
      (is (= formatted (fmt/format-code formatted))))))

;; ---------------------------------------------------------------------------
;; Calls, in nex verify

(defn- call-results
  "The result of each call of CODE with a precondition, in order."
  [code]
  (let [r (tc/type-check (p/ast code) {:call-sites? true})]
    (is (:success r) (str (mapv tc/format-type-error (:errors r))))
    (mapv :result (v/verify-call-sites (:call-sites r) (:purity r) (:effects r)))))

(deftest a-quantifier-checked-proves-a-call
  (is (= [:proved :unknown :proved :unknown]
         (call-results "function total(xs: Array[Integer]): Integer
  require
    positive: across xs as x all x > 0 end
  do
    result := 1
  end

function no_a(s: String): Integer
  require
    clean: across s as c all c /= #a end
  do
    result := 1
  end

function run(a: Array[Integer], t: String, n: Integer): Integer
  do
    if across a as v all v > 0 end then
      result := total(a)
    end
    if across a as x all x > 0 end then
      a.add(0)
      result := total(a)
    end
    if across t as ch all ch /= #a end then
      result := no_a(t)
    end
    if across a as x all x > n end then
      result := total(a)
    end
  end
"))))

;; ---------------------------------------------------------------------------
;; Routines, in nex verify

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

(defn- all-proved? [found] (and (seq found) (every? #(= :proved (second %)) found)))

(deftest quantifiers-are-for-every-and-for-some
  (with-z3 [path]
    (let [found (proofs "function all_positive(xs: Array[Integer]): Boolean
  do
    result := across xs as x all x > 0 end
  ensure
    same: result = across 0 |..| xs.length - 1 as i all xs.get(i) > 0 end
  end

function has_big(xs: Set[Integer]): Boolean
  do
    result := across xs as v some v > 10 end
  ensure
    same: result implies across xs as w some w >= 11 end
  end

function square(xs: Array[Integer]): Boolean
  do
    result := across xs as a all across xs as b some a <= b end end
  ensure
    has_max: xs.length > 0 implies result
  end

function wrong(xs: Array[Integer]): Boolean
  do
    result := across xs as x all x > 0 end
  ensure
    too_much: result = across xs as x some x > 0 end
  end

class Box
  create
    make do x := 5 end
  feature
    x: Integer
    holds(xs: Array[Integer]): Boolean
      do
        result := across xs as x all x > 0 end
      ensure
        own: result = across 0 |..| xs.length - 1 as i all xs.get(i) > 0 end
      end
end
" path)]
      (testing "over an array, an interval, a set, nested"
        (is (all-proved? (get found "all_positive")) found)
        (is (all-proved? (get found "has_big")) found)
        (is (all-proved? (get found "square")) found))
      (testing "a postcondition that does not follow is not proved"
        (is (= [:failed] (mapv second (get found "wrong"))) found))
      (testing "the variable hides a field of the same name"
        (is (all-proved? (get found "holds")) found)))))

(deftest loops-with-quantified-invariants
  (with-z3 [path]
    (let [found (proofs "function largest(xs: Array[Integer]): Integer
  require
    not_empty: xs.length > 0
  do
    result := xs.get(0)
    across xs as x after seen
    invariant
      upper: across seen as y all y <= result end
      inside: across xs as y some y = result end
    do
      if x > result then
        result := x
      end
    end
  ensure
    upper: across xs as x all x <= result end
    attained: across xs as x some x = result end
  end

function first_zero(xs: Array[Integer]): Integer
  require
    has_zero: across xs as x some x = 0 end
  do
    from
      result := 0
    invariant
      in_range: 0 <= result and result < xs.length
      none_before: across 0 |..| result - 1 as k all xs.get(k) /= 0 end
      ahead: across result |..| xs.length - 1 as k some xs.get(k) = 0 end
    until
      xs.get(result) = 0
    do
      result := result + 1
    end
  ensure
    found: xs.get(result) = 0
    first: across 0 |..| result - 1 as k all xs.get(k) /= 0 end
  end
" path)]
      (is (all-proved? (get found "largest")) found)
      (is (= #{:proved} (set (map second (remove #(= :variant-bound (first %)) (get found "first_zero")))))
          found))))

(deftest a-loop-over-an-interval-is-followed
  (with-z3 [path]
    (let [found (proofs "function count_up(n: Integer): Integer
  require
    small: 0 <= n and n <= 1000
  do
    across 1 |..| n as k after seen
    invariant
      counted: result = seen.length
    do
      result := result + 1
    end
  ensure
    all_counted: result = n
  end

function sum_to(n: Integer): Integer
  require
    small: 0 <= n and n <= 1000
  do
    across 1 |..| n as k after seen
    invariant
      partial: 2 * result = seen.length * (seen.length + 1)
      bounded: seen.length <= n
    do
      result := result + k
    end
  ensure
    gauss: 2 * result = n * (n + 1)
  end

function each_k(n: Integer): Integer
  require
    small: 0 <= n and n <= 1000
  do
    across 1 |..| n as k after seen
    invariant
      in_order: across 0 |..| seen.length - 1 as j all seen.get(j) = j + 1 end
      latest: result = seen.length
    do
      result := k
    end
  ensure
    last: n > 0 implies result = n
  end
" path)]
      (is (all-proved? (get found "count_up")) found)
      (is (all-proved? (get found "sum_to")) found)
      (is (all-proved? (get found "each_k")) found))))

(deftest what-may-raise-in-a-quantifier-is-for-each-element
  (with-z3 [path]
    (let [found (proofs "function ratio(xs: Array[Integer]): Boolean
  do
    result := across xs as d some 100 / d > 1 end
  end

function safe(xs: Array[Integer]): Boolean
  require
    no_zero: across xs as d all d /= 0 end
  do
    result := across xs as d some 100 / d > 1 end
  end

function bounded(n: Integer): Boolean
  require
    small: n <= 100
  do
    result := across 1 |..| n as i all i * i <= 10000 end
  end

function too_far(n: Integer): Boolean
  do
    result := across 1 |..| n as i all i * i >= 0 end
  end

function grows(n: Integer): Boolean
  do
    result := across 1 |..| n + 1 as i all i > 0 end
  end

class Evens inherit Iterable[Integer]
  feature
    cursor: Cursor[Integer]
      do
        result := [2, 0, 6].cursor
      end
end

class Box
  create
    make do x := 5 end
  feature
    x: Integer
    m(e: Evens): Boolean
      require
        pos: x > 0
      do
        result := across e as x some 10 / x > 1 end
      end
    n(e: Evens): Boolean
      require
        pos: x > 0
      do
        result := across e as x some 10 / x > 1 end
        result := across \"ab\" as x all x /= #c end
      end
end
" path)]
      (testing "found by Z3 and confirmed by a run"
        (is (= [[:division :failed]] (get found "ratio")) found))
      (testing "proved for every element"
        (is (all-proved? (get found "safe")) found)
        (is (all-proved? (get found "bounded")) found))
      (testing "an interval's bounds are evaluated, and checked"
        (is (= [[:overflow :failed]] (get found "grows")) found))
      (testing "over what is not followed, what may raise is still checked"
        (is (some #(= :division (first %)) (get found "m")) found)
        (is (not-any? #(= [:division :proved] %) (get found "m")) found))
      (testing "an element of a type not known is not read as a field of the same name"
        (is (not-any? #(= [:division :proved] %) (get found "n")) found))
      (testing "an overflow for a large element"
        (is (= [:overflow] (mapv first (get found "too_far"))) found)
        (is (not= [:proved] (mapv second (get found "too_far"))) found)))))

;; ---------------------------------------------------------------------------
;; Random routines: each proof checked by running them

(def ^:private array-name (gen/elements ["xs" "ys"]))

(def ^:private small (gen/elements ["0" "1" "2" "-1" "i" "n"]))

(def ^:private source
  (gen/one-of [array-name
               (gen/let [a small b small] (str a " |..| " b))
               (gen/let [a array-name] (str "0 |..| " a ".length - 1"))]))

(def ^:private comparison (gen/elements ["<" "<=" ">" ">=" "=" "/="]))

(defn- element-test
  "What a quantifier says of its variable V, over arrays XS and YS."
  [v]
  (gen/one-of
   [(gen/let [op comparison b small] (str v " " op " " b))
    (gen/let [b small] (str "10 / (" v " - " b ") > 0"))
    (gen/return (str "10 / (" v " * " v " + 1) >= 0"))
    (gen/let [a array-name] (str "(0 <= " v " and " v " < " a ".length) implies " a ".get(" v ") > " v))
    (gen/let [a array-name] (str a ".get(" v ") /= 0"))]))

(def ^:private quantifier
  (gen/let [q (gen/elements ["all" "some"]) s source v (gen/elements ["x" "k"])
            body (element-test v)]
    (str "across " s " as " v " " q " " body " end")))

(def ^:private condition
  (gen/one-of [quantifier
               (gen/let [a quantifier b quantifier op (gen/elements ["and" "or" "implies"])]
                 (str "(" a ") " op " (" b ")"))
               (gen/let [op comparison b small] (str "n " op " " b))]))

(def ^:private statement
  (gen/one-of
   [(gen/let [c condition] (str "if " c " then n := n + 1 end"))
    (gen/let [a array-name b small] (str a ".add(" b ")"))
    (gen/let [a small b small] (str "across " a " |..| " b " as j do n := n + j end"))
    (gen/let [c quantifier] (str "b := " c))]))

(def ^:private routine-gen
  (gen/let [pre condition body (gen/vector statement 1 3) posts (gen/vector condition 1 3)]
    (str "function r(xs, ys: Array[Integer], i: Integer): Integer
  require
    pre: " pre "
  do
    let n := 0
    let b := false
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
  "Every pair of arrays, a pair that is one array, and each i."
  (vec (for [xs arrays
             [ys same?] (concat (map vector arrays (repeat false)) [[xs true]])
             i [-1 0 1 2]]
         (merge (array-values "xs" xs 1)
                (array-values "ys" ys (if same? 1 2))
                {"i" i}))))

(deftest z3-proofs-with-across-quantifiers-hold-when-run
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
        (println "across quantifier proofs checked by running them:" @counted)
        (is (< 10 (get @counted :ensure 0)) @counted)
        (is (< 5 (get @counted :division 0)) @counted)))))
