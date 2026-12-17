(ns nex.recursion-variant-test
  "A recursive routine's `variant` (docs/proposals/static-contracts.md,
   Termination, step 12.1): checked when the program runs, at each call in
   a cycle of routines calling one another, on both backends; a type error
   for a cycle where only some routines have one; and, in `nex verify`, an
   obligation `the recursion ends` at each such call. The tests of what Z3
   proves run only where Z3 is found."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nex.confirm :as confirm]
            [nex.eval :as e]
            [nex.parser :as p]
            [nex.verify :as v]
            [nex.z3 :as z3]))

(defn- run-backend
  "Printed output of CODE, and the message of the error it stops with, if
   any, on one backend."
  [code interpret? opts]
  (let [f (java.io.File/createTempFile "recursion" ".nex")]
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
  "The type errors that stop CODE, as one string, or nil."
  [code]
  (let [f (java.io.File/createTempFile "recursion" ".nex")]
    (try
      (spit f code)
      (e/prepare-file (.getPath f) {})
      nil
      (catch Exception ex (ex-message ex))
      (finally (.delete f)))))

(def ^:private functions
  "function sum_to(n: Integer): Integer
  require
    natural: n >= 0
  variant
    n
  do
    if n = 0 then
      result := 0
    else
      result := n + sum_to(n - 1)
    end
  end

function is_even(n: Integer): Boolean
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
")

;; ---------------------------------------------------------------------------
;; Syntax and types

(deftest a-variant-is-read-for-each-kind-of-routine
  (let [ast (p/ast "function f(n: Integer): Integer
  require
    ok: n >= 0
  variant
    n
  do
    result := n
  end

class C
  create
    make(d: Integer)
      variant
        d + 1
      do
      end
  feature
    m(k: Integer)
      variant
        k
      do
      end
end
")
        members (filter #(and (map? %) (#{:method :constructor} (:type %)))
                        (tree-seq coll? seq (:classes ast)))]
    (is (= {:type :identifier :name "n"} (select-keys (:variant (first (:functions ast))) [:type :name])))
    (is (= #{"make" "m" "call1"} (set (map :name (filter :variant members))))
        "call1 is the method f runs")
    (is (= "call1" (:name (first (filter :variant (tree-seq coll? seq (:class-def (first (:functions ast))))))))
        "a function's variant is on the method that runs it, as its `require` is"))
  (testing "a function declared inside a block cannot have one"
    (is (thrown-with-msg? Exception #"only a top-level function, a method or a constructor may have a variant"
                          (p/ast "do
  function f(n: Integer): Integer
    variant
      n
    do
      result := n
    end
end
")))))

(deftest a-variant-is-an-integer
  (is (re-find #"The variant of function 'f' must be an Integer, got String"
               (str (type-errors "function f(s: String): Integer
  variant
    s
  do
    result := 1
  end
")))))

(deftest every-routine-in-a-cycle-has-a-variant-when-one-has
  (let [errors (type-errors "function is_even(n: Integer): Boolean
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
  do
    if n = 0 then
      result := false
    else
      result := is_even(n - 1)
    end
  end
")]
    (is (re-find #"line 12.*is_odd calls itself through is_even, and is_even has a variant, so is_odd needs one too" (str errors))))
  (testing "through a method's overrides"
    (is (re-find #"B.walk calls itself through A.walk"
                 (str (type-errors "class A
  feature
    walk(n: Integer, other: A)
      variant
        n
      do
        if n > 0 then
          other.walk(n - 1, other)
        end
      end
end

class B inherit A
  feature
    walk(n: Integer, other: A)
      do
        other.walk(n - 1, other)
      end
end
")))))
  (testing "a cycle with no variant at all, and a variant on no cycle, are fine"
    (is (nil? (type-errors "function f(n: Integer): Integer
  do
    if n > 0 then
      result := f(n - 1)
    end
  end

function g(n: Integer): Integer
  variant
    n
  do
    result := n
  end
")))))

;; ---------------------------------------------------------------------------
;; When the program runs

(deftest a-recursion-whose-variant-decreases-runs
  (is (= {:out ["10" "false" "true"] :error nil}
         (both (str functions "print(sum_to(4))\nprint(is_even(7))\nprint(is_odd(7))\n")))))

(deftest a-variant-that-does-not-decrease-raises
  (testing "directly"
    (is (= "Recursion variant must decrease: bad was called with variant 3, from a call whose variant was 3"
           (:error (both "function bad(n: Integer): Integer
  variant
    n
  do
    if n > 0 then
      result := bad(n)
    end
  end

print(bad(3))
")))))
  (testing "from one routine of a cycle to another"
    (is (= "Recursion variant must decrease: is_odd was called with variant 3, from a call whose variant was 3"
           (:error (both "function is_even(n: Integer): Boolean
  variant
    n
  do
    result := is_odd(n)
  end

function is_odd(n: Integer): Boolean
  variant
    n
  do
    if n = 0 then
      result := false
    else
      result := is_even(n - 1)
    end
  end

print(is_even(3))
")))))
  (testing "a constructor, and a method"
    (is (= "Recursion variant must decrease: Tree.make was called with variant 2, from a call whose variant was 2"
           (:error (both "class Tree
  create
    make(d: Integer)
      variant
        d
      do
        if d > 0 then
          child := create Tree.make(d)
        end
      end
  feature
    child: ?Tree
end

let t := create Tree.make(2)
"))))
    (is (= "Recursion variant must decrease: Counter.count was called with variant 2, from a call whose variant was 2"
           (:error (both "class Counter
  feature
    count(k: Integer): Integer
      variant
        k
      do
        if k > 0 then
          result := 1 + count(k)
        end
      end
end

let c: Counter := create Counter
print(c.count(2))
"))))))

(deftest a-variant-below-zero-raises
  (is (= "Recursion variant must be non-negative: below was called with variant -1"
         (:error (both "function below(n: Integer): Integer
  variant
    n
  do
    if n > -3 then
      result := below(n - 1)
    end
  end

print(below(2))
")))))

(deftest a-rescue-puts-back-the-variants-in-force
  (testing "the variants of the calls an exception left are not compared with"
    (is (= {:out ["-1" "3"] :error nil}
           (both "function deep(n: Integer): Integer
  variant
    n
  do
    if n = 0 then
      raise \"bottom\"
    end
    result := deep(n - 1)
  end

function deep_or(n: Integer, fallback: Integer): Integer
  variant
    n
  do
    result := deep(n)
  rescue
    result := fallback
  end

function again(n: Integer): Integer
  variant
    n + 100
  do
    if n > 0 then
      result := deep_or(n, -1)
    end
  end

print(again(3))
let total := 0
do
  total := deep(3)
rescue
  total := 3
end
print(total)
"))))
  (testing "a block's rescue too, whose body raised in a recursion"
    (is (= {:out ["13" "\"done\""] :error nil}
           (both "function deep(n: Integer): Integer
  variant
    n
  do
    if n = 0 then
      raise \"bottom\"
    end
    result := deep(n - 1)
  end

function count_down(n: Integer): Integer
  variant
    n
  do
    if n > 0 then
      result := 1 + count_down(n - 1)
    end
  end

let r := 0
do
  r := deep(3)
rescue
  r := count_down(13)
end
print(r)
print(\"done\")
")))))

(deftest a-call-that-returns-puts-back-the-variant-in-force
  (testing "a function, a method and a constructor recursing twice in a row"
    (is (= {:out ["7" "15" "7"] :error nil}
           (both "function nodes(d: Integer): Integer
  require
    natural: d >= 0
  variant
    d
  do
    result := 1
    if d > 0 then
      result := result + nodes(d - 1) + nodes(d - 1)
    end
  end

class Counter
  feature
    nodes(d: Integer): Integer
      require
        natural: d >= 0
      variant
        d
      do
        result := 1
        if d > 0 then
          result := result + nodes(d - 1) + nodes(d - 1)
        end
      end
end

class Tree
  create
    make(d: Integer)
      require
        natural: d >= 0
      variant
        d
      do
        size := 1
        if d > 0 then
          let left := create Tree.make(d - 1)
          let right := create Tree.make(d - 1)
          size := size + left.size + right.size
        end
      end
  feature
    size: Integer
end

print(nodes(2))
let c: Counter := create Counter
print(c.nodes(3))
let t := create Tree.make(2)
print(t.size)
")))))

(deftest a-rescue-then-a-call-in-the-same-cycle
  (let [down "function down(n: Integer, fail: Boolean): Integer
  variant
    n
  do
    if n = 0 then
      if fail then
        raise \"bottom\"
      end
    else
      result := 1 + down(n - 1, fail)
    end
  end
"]
    (testing "a routine's rescue"
      (is (= {:out ["5"] :error nil}
             (both (str down "
function wrapper(n: Integer): Integer
  do
    result := down(n, true)
  rescue
    result := down(n + 2, false)
  end

print(wrapper(3))
")))))
    (testing "a block's rescue"
      (is (= {:out ["5"] :error nil}
             (both (str down "
let r := 0
do
  r := down(3, true)
rescue
  r := down(5, false)
end
print(r)
")))))))

(deftest without-contracts-a-variant-is-not-checked
  (is (= {:out ["0"] :error nil}
         (both "function bad(n: Integer): Integer
  variant
    n
  do
    if n > 0 then
      result := bad(n - 0 - 1 + 1 - 1)
    end
  end

function also(n: Integer): Integer
  variant
    0
  do
    if n > 0 then
      result := also(n - 1)
    end
  end

print(also(3))
" {:skip-contracts? true}))))

;; ---------------------------------------------------------------------------
;; In nex verify

(def ^:private real-z3
  (delay (when-let [{:keys [path]} (z3/find-z3)]
           (when (z3/version path) path))))

(defmacro ^:private with-z3
  [[path-sym] & body]
  `(if-let [~path-sym @real-z3]
     (do ~@body)
     (println "Z3 was not found: skipping a test that needs it")))

(defn- recursion-results
  "{routine-name [result ...]} of the `the recursion ends` obligations in
   SOURCE, its functions run with what Z3 finds."
  [source path]
  (let [f (java.io.File/createTempFile "recursion" ".nex")]
    (try
      (spit f source)
      (let [prep (e/prepare-file (.getPath f) {:call-sites? true})
            runner (confirm/runner prep (:routines prep))
            ctx ((:load runner))]
        (into {} (for [pr (v/prove-routines (:routines prep) path
                                            (assoc runner :load (constantly ctx))
                                            (#'v/context (or (:purity prep) {}) (:effects prep)))
                       :let [rs (keep #(when (= :recursion (:kind %)) (:result %)) (:obligations pr))]
                       :when (seq rs)]
                   [(:name (:routine pr)) (vec rs)])))
      (finally (.delete f)))))

(deftest each-call-in-a-cycle-is-an-obligation
  (with-z3 [path]
    (let [found (recursion-results (str functions "
function bad(n: Integer): Integer
  variant
    n
  do
    if n > 0 then
      result := bad(n)
    end
  end

function even(n: Integer): Boolean
  require
    natural: n >= 0
  variant
    n
  do
    if n = 0 then
      result := true
    else
      result := odd(n - 1)
    end
  end

function odd(n: Integer): Boolean
  require
    natural: n >= 0
  variant
    n + 1
  do
    if n = 0 then
      result := false
    else
      result := even(n)
    end
  end

function below(n: Integer): Integer
  variant
    n
  do
    if n > -5 then
      result := below(n - 1)
    end
  end

function unbounded(n: Integer): Integer
  variant
    n
  do
    if n /= 0 then
      result := unbounded(n - 1)
    end
  end
") path)]
      (is (= [:proved] (get found "sum_to")))
      (is (= [:proved] (get found "is_even")))
      (is (= [:proved] (get found "is_odd")))
      (is (= [:failed] (get found "bad")) "the variant does not decrease, and a run shows it")
      (is (= [:failed] (get found "even")) "odd's variant, n + 1, is not less than even's, n")
      (is (= [:proved] (get found "odd")))
      (is (= [:failed] (get found "below")) "the variant goes below 0")
      (is (= [:failed] (get found "unbounded")) "nothing keeps n from being negative"))))

(deftest methods-and-constructors-in-a-cycle
  (with-z3 [path]
    (let [found (recursion-results "class Counter
  create
    make(d: Integer)
      require
        natural: d >= 0
      variant
        d
      do
        if d > 0 then
          next := create Counter.make(d - 1)
        end
      end
  feature
    next: ?Counter
    count(k: Integer): Integer
      require
        natural: k >= 0
      variant
        k
      do
        if k > 0 then
          result := count(k - 1)
        end
      end
    stuck(k: Integer): Integer
      variant
        k
      do
        if k > 0 then
          result := stuck(k)
        end
      end
end
" path)]
      (is (= [:proved] (get found "make")))
      (is (= [:proved] (get found "count")))
      (is (= [:unknown] (get found "stuck")) "a method is not run, so Z3's values are not confirmed"))))

(deftest a-routine-outside-the-cycle-is-no-obligation
  (with-z3 [path]
    (let [found (recursion-results "function twice(n: Integer): Integer
  variant
    n
  do
    result := n + n
  end

function sum_to(n: Integer): Integer
  require
    natural: n >= 0 and n <= 1000
  variant
    n
  do
    if n > 0 then
      result := twice(n) + sum_to(n - 1)
    end
  end
" path)]
      (is (nil? (get found "twice")))
      (is (= [:proved] (get found "sum_to")) "only the call of sum_to, in its cycle"))))
