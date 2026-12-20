(ns nex.prove-arrays-test
  "Proving routines over arrays (nex.prove, docs/proposals/static-contracts.md,
   step 10b): an array is a reference, and what the arrays hold is part of
   the state, so a change made through one name is seen through every other;
   a call that may change something forgets what they hold. Each proof of
   random routines is checked by running them on small arrays, two
   parameters sometimes being one array. The tests of what Z3 proves run
   only where Z3 is found."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [nex.confirm :as confirm]
            [nex.eval :as e]
            [nex.parser :as p]
            [nex.prove :as prove]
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

(defn- prepared
  "SOURCE written to a file and prepared as nex verify prepares it, with
   its runner, whose one context serves every run (the routines tested
   read and change nothing outside themselves), and its context."
  [source]
  (let [f (java.io.File/createTempFile "arrays" ".nex")]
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

(defn- obligations
  "The obligations of routine NAME in SOURCE, without Z3."
  [source name]
  (let [prep (prepared source)
        rs (:routines prep)
        contracts (into {} (keep (fn [r] (when (= :function (:kind r)) [(:name r) r]))) rs)]
    (prove/obligations (first (filter #(= name (:name %)) rs)) contracts
                       (v/prove-options (:context prep)))))

;; ---------------------------------------------------------------------------
;; What is asked

(deftest each-position-is-an-obligation
  (let [os (:obligations (obligations "function f(xs: Array[Integer], i: Integer)
  do
    xs.set(i, xs.get(i))
    xs.add_at(i, 1)
    xs.remove(i)
    xs.add(2)
  end
" "f"))]
    (is (= [[:index :array] [:index :array] [:index :array] [:index :array]]
           (mapv (juxt :kind :in) os))
        "get, set, add_at and remove; not add"))
  (testing "an array of a type not followed is not a parameter followed"
    (is (not (prove/in-scope? (first (filter #(= "f" (:name %))
                                             (:routines (prepared "function f(xs: Array[Array[Integer]]) do end"))))))))
  (testing "nor is an array that may be nil"
    (is (not (prove/in-scope? (first (filter #(= "f" (:name %))
                                             (:routines (prepared "function f(xs: ?Array[Integer]) do end")))))))))

;; ---------------------------------------------------------------------------
;; What is proved

(deftest positions-in-the-array
  (with-z3 [path]
    (let [found (proofs "function first_of(xs: Array[Integer]): Integer
  require
    some: xs.length > 0
  do
    result := xs.get(0)
  end

function careless(xs: Array[Integer]): Integer
  do
    result := xs.get(0)
  end

function last_of(xs: Array[String]): String
  do
    if not xs.is_empty then
      result := xs.get(xs.length - 1)
    end
  end

function insert_at_end(xs: Array[Char])
  do
    xs.add_at(xs.length, #a)
  end

function past_end(xs: Array[Integer])
  do
    xs.add_at(xs.length + 1, 0)
  end
" path)]
      (is (= [[:index :proved]] (get found "first_of")))
      (is (= [[:index :failed]] (get found "careless")) "careless([]) raises")
      (is (= [:proved] (map second (of-kind :index (get found "last_of")))))
      (is (= [[:index :proved]] (get found "insert_at_end")) "add_at may add at the end")
      (is (= [[:index :failed]] (of-kind :index (get found "past_end"))) "but not past it: past_end([])"))))

(deftest what-a-change-does
  (with-z3 [path]
    (let [found (proofs "function put_last(xs: Array[Integer], v: Integer)
  require
    some: not xs.is_empty
  do
    xs.set(xs.length - 1, v)
  ensure
    same_length: xs.length = old xs.length
    stored: xs.get(xs.length - 1) = v
  end

function push(xs: Array[Integer], v: Integer)
  do
    xs.add(v)
  ensure
    longer: xs.length = old xs.length + 1
    last: xs.get(xs.length - 1) = v
    kept: old xs.length = 0 or xs.get(0) = old xs.get(0)
  end

function drop_first(xs: Array[Integer])
  require
    two: xs.length >= 2
  do
    xs.remove(0)
  ensure
    shorter: xs.length = old xs.length - 1
    moved: xs.get(0) = old xs.get(1)
  end

function wrong_push(xs: Array[Integer], v: Integer)
  do
    xs.add(v)
  ensure
    wrong: xs.get(0) = v
  end
" path)]
      (is (every? #(= :proved (second %)) (get found "put_last")) (get found "put_last"))
      (is (every? #(= :proved (second %)) (get found "push")) (get found "push"))
      (is (every? #(= :proved (second %)) (get found "drop_first")) (get found "drop_first"))
      (is (= [[:ensure :failed]] (of-kind :ensure (get found "wrong_push")))))))

(deftest a-length-is-known-only-where-it-is-read
  (with-z3 [path]
    (let [found (proofs "function f(xs: Array[Integer]): Integer
  do
    if xs.length > 0 then
      xs.remove(0)
      result := xs.length
    end
  ensure
    wrong: old xs.length > 0
  end
" path)]
      (testing "that a length is not negative holds where the code that reads it runs, not on other paths"
        (is (= [[:ensure :failed]] (of-kind :ensure (get found "f"))) "f([]) breaks it")))
    (let [found (proofs "function g(xs: Array[Integer], a: Integer, c: Boolean): Integer
  do
    if c then
      xs.add(a + 1)
      result := xs.get(xs.length - 1)
    end
  ensure
    wrong: a < 9223372036854775807
  end
" path)]
      (testing "nor that an element fits in an Integer"
        (is (= [[:ensure :failed]] (of-kind :ensure (get found "g"))) "g([], MAX, false) breaks it")))))

(deftest two-names-for-one-array
  (with-z3 [path]
    (let [found (proofs "function through_another(xs: Array[Integer])
  require
    some: xs.length > 0
  do
    let ys := xs
    ys.set(0, 5)
  ensure
    seen: xs.get(0) = 5
  end

function maybe_one(xs, ys: Array[Integer])
  require
    both: xs.length > 0 and ys.length > 0
  do
    xs.set(0, 1)
    ys.set(0, 2)
  ensure
    still_one: xs.get(0) = 1
  end

function new_one(xs: Array[Integer])
  require
    some: xs.length > 0
  do
    let ys := [0]
    ys.set(0, xs.get(0) + 1)
  ensure
    untouched: xs.get(0) = old xs.get(0)
  end
" path)]
      (is (= [:proved] (map second (of-kind :ensure (get found "through_another")))))
      (is (= [:failed] (map second (of-kind :ensure (get found "maybe_one"))))
          "maybe_one(xs, xs) breaks it")
      (is (= [:proved] (map second (of-kind :ensure (get found "new_one"))))
          "a new array is none of those there were"))))

(deftest equal-arrays-are-not-one-array
  (with-z3 [path]
    (let [found (proofs "function two(): Boolean
  do
    let a := [1]
    let b := [1]
    result := a = b
  ensure
    equal: result
  end

function not_two(): Boolean
  do
    let a := [1]
    let b := [1]
    result := a /= b
  ensure
    wrong: result
  end
" path)]
      (testing "`=` compares what they hold, which is not followed: neither is proved"
        (is (not= [:proved] (map second (of-kind :ensure (get found "two")))))
        (is (not= [:proved] (map second (of-kind :ensure (get found "not_two")))))))))

(deftest new-arrays
  (with-z3 [path]
    (let [found (proofs "function made(): Array[Integer]
  do
    result := [1, 2, 3]
    result.add(4)
  ensure
    four: result.length = 4
    third: result.get(2) = 3
  end

function empty(): Array[Integer]
  do
  ensure
    nothing: result.length = 0
  end

function filled(n: Integer): Array[Integer]
  do
    result := create Array.filled(n, 7)
  ensure
    long: result.length = n
    sevens: n = 0 or result.get(0) = 7
  end

function copies(xs: Array[Integer]): Integer
  require
    some: xs.length > 0
  do
    let r := xs.reverse
    let c := xs.clone
    let t := xs.take(1)
    let d := xs.drop(1)
    let both := xs.concat(r)
    result := r.get(0) + c.get(0) + t.get(0)
  ensure
    sizes: r.length = xs.length and t.length = 1 and d.length = xs.length - 1
      and both.length = 2 * xs.length
    last_first: r.get(0) = xs.get(xs.length - 1)
  end

function clamped(xs: Array[Integer]): Boolean
  do
    result := true
  ensure
    drop_all: xs.drop(xs.length + 3).length = 0
    drop_none: xs.drop(-2).length = xs.length
    take_none: xs.take(-1).length = 0
    take_all: xs.take(xs.length + 2).length = xs.length
    reversed: xs.is_empty or xs.reverse.get(0) = xs.get(xs.length - 1)
  end

function near_1(xs: Array[Integer]): Boolean
  do
    result := true
  ensure
    drop_all: xs.drop(xs.length + 3).length = 1
  end

function near_2(xs: Array[Integer]): Boolean
  do
    result := true
  ensure
    drop_none: xs.drop(-2).length = xs.length + 1
  end

function near_3(xs: Array[Integer]): Boolean
  do
    result := true
  ensure
    take_none: xs.take(-1).length = 1
  end

function near_4(xs: Array[Integer]): Boolean
  do
    result := true
  ensure
    take_all: xs.take(xs.length + 2).length = xs.length + 1
  end

function near_5(xs: Array[Integer]): Boolean
  do
    result := true
  ensure
    reversed: xs.length < 2 or xs.reverse.get(0) = xs.get(0)
  end
" path)]
      (is (every? #(= :proved (second %)) (get found "made")) (get found "made"))
      (is (= [[:ensure :proved]] (get found "empty")) "`result` starts as a new empty array")
      (is (every? #(= :proved (second %)) (get found "filled")) (get found "filled"))
      (is (every? #(= :proved (second %)) (remove #(= :overflow (first %)) (get found "copies")))
          (get found "copies"))
      (is (every? #(= :proved (second %)) (get found "clamped"))
          "take and drop clamp what they are given to the array")
      (testing "and nothing is proved of a path no length could take"
        (doseq [i (range 1 6)]
          (is (= [:failed] (map second (of-kind :ensure (get found (str "near_" i)))))
              (str "near_" i)))))))

(deftest what-calls-change
  (with-z3 [path]
    (let [found (proofs "function grow(xs: Array[Integer])
  do
    xs.add(0)
  ensure
    longer: xs.length = old xs.length + 1
  end

function grow_quietly(xs: Array[Integer])
  do
    xs.add(0)
  end

function size_of(xs: Array[Integer]): Integer
  do
    result := xs.length
  end

function zero_first(xs: Array[Integer])
  require
    some: xs.length > 0
  do
    xs.set(0, 0)
  ensure
    same_length: xs.length = old xs.length
  end

function after_zero_first(xs: Array[Integer])
  require
    some: xs.length > 0
  do
    zero_first(xs)
  ensure
    same_length: xs.length = old xs.length
    wrong: xs.get(0) = old xs.get(0)
  end

function pop(a: Array[Integer]): Integer
  require
    some: a.length > 0
  do
    result := a.get(a.length - 1)
    a.remove(a.length - 1)
  end

function via_callback(xs: Array[Integer]): Integer
  require
    one: xs.length = 1
  do
    let ys := xs.map(fn (x: Integer): Integer => pop(xs))
    result := xs.get(0)
  end

function after_contract(xs: Array[Integer]): Integer
  do
    grow(xs)
    result := xs.get(0)
  end

function after_no_contract(xs: Array[Integer]): Integer
  require
    some: xs.length > 0
  do
    grow_quietly(xs)
    result := xs.get(0)
  end

function after_print(xs: Array[Integer]): Integer
  require
    some: xs.length > 0
  do
    print(xs)
    let n := size_of(xs)
    result := xs.get(0) + n
  end
" path)]
      (is (= [[:index :proved]] (get found "after_contract")) "grow's postcondition says it is longer")
      (is (= [:proved :failed] (map second (of-kind :ensure (get found "after_zero_first"))))
          "what a call's postcondition does not say is not known: after_zero_first([1]) breaks it")
      (is (= [[:index :unknown]] (get found "after_no_contract")) "grow_quietly may have changed it")
      (is (= [[:index :failed]] (get found "via_callback"))
          "map runs the `fn` it is given, which empties xs: via_callback([1]) breaks it")
      (is (= [:proved] (map second (of-kind :index (get found "after_print"))))
          "print and size_of change nothing"))))

(deftest a-call-s-target-and-arguments
  (with-z3 [path]
    (let [found (proofs "function shrink(xs: Array[String]): String
  require
    some: xs.length > 0
  do
    xs.remove(0)
    result := \"a\"
  ensure
    shorter: xs.length = old xs.length - 1
  end

function both(xs: Array[String]): Boolean
  require
    one: xs.length = 1
  do
    result := xs.get(0).contains(shrink(xs))
  end

function other_way(xs: Array[String]): Boolean
  require
    one: xs.length = 1
  do
    result := shrink(xs).contains(xs.get(0))
  end

function grow_s(xs: Array[String]): String
  do
    xs.add(\"b\")
    result := \"a\"
  ensure
    longer: xs.length = old xs.length + 1
  end

function grown_first(xs: Array[String]): Boolean
  require
    one: xs.length = 1
  do
    result := grow_s(xs).contains(xs.get(1))
  end

function maybe_popped(xs: Array[String])
  do
    let b := xs.is_empty or shrink(xs) = \"a\"
  ensure
    wrong: xs.length = old xs.length - 1
  end
" path)]
      (testing "the interpreter runs shrink(xs) before xs.get(0), the compiled code after it"
        (is (= [:failed] (map second (of-kind :index (get found "both"))))
            "on the interpreter, shrink(xs) runs before xs.get(0): both([\"\"]) breaks it")
        (is (= [:unknown] (map second (of-kind :index (get found "other_way")))))
        (is (= [:failed] (map second (of-kind :index (get found "grown_first"))))
            "on the interpreter, xs.get(1) runs before grow_s(xs): grown_first([\"\"]) breaks it"))
      (testing "the right side of `or` may not run"
        (is (= [:failed] (map second (of-kind :ensure (get found "maybe_popped"))))
            "maybe_popped([]) breaks it")))))

(deftest loops-and-statements-not-followed
  (with-z3 [path]
    (let [found (proofs "function grows(xs: Array[Integer], n: Integer)
  require
    some: xs.length > 0
  do
    repeat n do
      xs.add(1)
    end
    print(xs.get(0))
  end

function grows_kept(xs: Array[Integer], n: Integer)
  require
    some: xs.length > 0
  do
    from
      let i := 0
    invariant
      kept: xs.length >= 1
    until i >= n do
      xs.remove(0)
      xs.add(1)
      i := i + 1
    end
    print(xs.get(0))
  end

function rescued(xs: Array[Integer]): Integer
  require
    some: xs.length > 1
  do
    do
      xs.remove(0)
    rescue
      print(\"no\")
    end
    result := xs.get(0)
  end
" path)]
      (is (= [:unknown] (map second (of-kind :index (get found "grows"))))
          "a loop with no invariant that changes an array: nothing is known of it after")
      (is (= [:proved :proved] (map second (of-kind :index (get found "grows_kept")))))
      (is (= [:unknown] (map second (of-kind :index (get found "rescued"))))
          "a statement not followed may change it"))))

(deftest when-arrays-can-change-at-any-time
  (let [source "function f(xs: Array[Integer]): Integer
  require
    some: xs.length > 0
  do
    result := xs.get(0)
  end
"
        prep (prepared source)
        r (first (filter #(= "f" (:name %)) (:routines prep)))
        os (:obligations (prove/obligations r {} {:chaotic? true}))]
    (testing "with tasks, nothing an array holds is known: its length is a value nothing is known of"
      (is (= 1 (count os)))
      (is (not (str/includes? (:goal (first os)) "#length"))))))

;; ---------------------------------------------------------------------------
;; Running what Z3 finds

(deftest runs-with-arrays
  (with-z3 [path]
    (let [prep (prepared "function both_ends(xs: Array[Integer]): Integer
  require
    some: xs.length > 0
  do
    result := xs.get(0) + xs.get(xs.length - 1)
  end

function at(xs: Array[Integer], i: Integer): Integer
  require
    short: xs.length < 3
  do
    result := xs.get(i)
  end
")
          ps (v/prove-routines (:routines prep) path (:runner prep) (:context prep))
          text (with-out-str (v/print-routines "f.nex" ps false))]
      (testing "Z3's array is run, and named in the report"
        (is (str/includes? text "FAILED") text)
        (is (re-find #"at\(\[[-0-9, ]*\], -?\d+\) breaks it" text) text)))))

;; ---------------------------------------------------------------------------
;; Random routines

(def ^:private index
  (gen/elements ["0" "1" "i" "n" "xs.length - 1" "ys.length - 1" "xs.length" "zs.length - 1"]))

(def ^:private element
  (gen/elements ["0" "1" "i" "n" "xs.length"]))

(def ^:private array-name (gen/elements ["xs" "ys" "zs"]))

(def ^:private statement
  (gen/one-of
   [(gen/let [a array-name i index e element] (str a ".set(" i ", " e ")"))
    (gen/let [a array-name e element] (str a ".add(" e ")"))
    (gen/let [a array-name i index] (str a ".remove(" i ")"))
    (gen/let [a array-name i index e element] (str a ".add_at(" i ", " e ")"))
    (gen/let [a array-name i index] (str "n := " a ".get(" i ")"))
    (gen/let [a array-name] (str "n := " a ".length"))
    (gen/let [a array-name] (str "grow(" a ")"))
    (gen/let [a array-name] (str "grow_quietly(" a ")"))
    (gen/let [a array-name b (gen/elements ["xs" "ys" "[1, 2]" "xs.reverse" "ys.take(1)" "xs.concat(ys)"])]
      (str a " := " b))
    (gen/let [a array-name i index s array-name e element]
      (str "if " a ".length > " i " then " s ".set(0, " e ") end"))
    (gen/let [a array-name i index]
      (str "if " i " >= 0 and " i " < " a ".length then n := " a ".get(" i ") end"))
    (gen/let [a array-name e element]
      (str a ".add(" e ")\n    n := " a ".get(" a ".length - 1)"))
    (gen/let [a array-name]
      (str "if not " a ".is_empty then " a ".remove(0) end"))
    (gen/let [a array-name b array-name]
      (str "n := " a ".map(fn (x: Integer): Integer => pop_or_zero(" b ")).length"))]))

(def ^:private condition
  (gen/one-of
   [(gen/let [a array-name i index] (str a ".length > " i))
    (gen/let [a array-name i index e element] (str a ".get(" i ") = " e))
    (gen/let [a array-name b array-name] (str a ".length = " b ".length"))
    (gen/let [a array-name] (str a ".length = old xs.length + 1"))
    (gen/let [a array-name] (str a ".is_empty"))
    (gen/elements ["n >= 0" "xs.get(0) = old xs.get(0)" "true"])]))

(def ^:private precondition
  "A condition on the parameters alone."
  (gen/one-of
   [(gen/let [a (gen/elements ["xs" "ys"]) i (gen/elements ["0" "1" "i"])] (str a ".length > " i))
    (gen/let [a (gen/elements ["xs" "ys"])] (str "i >= 0 and i < " a ".length"))
    (gen/elements ["xs.length = ys.length" "not xs.is_empty" "true"])]))

(def ^:private routine-gen
  (gen/let [pre precondition body (gen/vector statement 1 4) posts (gen/vector condition 1 3)]
    (str "function grow(a: Array[Integer])
  do
    a.add(5)
  ensure
    longer: a.length = old a.length + 1
  end

function grow_quietly(a: Array[Integer])
  do
    a.add(6)
  end

function pop_or_zero(a: Array[Integer]): Integer
  do
    if a.length > 0 then
      result := a.get(0)
      a.remove(0)
    end
  end

function r(xs, ys: Array[Integer], i: Integer): Integer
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

(def ^:private routine-count 40)

(def ^:private arrays [[] [0] [1 2] [2 1 0]])

(defn- array-values
  "Z3-style values (nex.prove/query) of the array parameter P holding
   ITEMS, at reference REF."
  [p items ref]
  (into {p ref (prove/array-value-name p nil) (count items)}
        (map-indexed (fn [i x] [(prove/array-value-name p i) x]) items)))

(def ^:private inputs
  "Every pair of arrays, a pair that is one array, and each i."
  (vec (for [xs arrays
             [ys same?] (concat (map vector arrays (repeat false)) [[xs true]])
             i [-1 0 1 2 3]]
         (merge (array-values "xs" xs 1)
                (array-values "ys" ys (if same? 1 2))
                {"i" i}))))

(deftest z3-proofs-over-arrays-hold-when-run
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
        (println "array proofs checked by running them:" @counted)
        (is (< 30 (get @counted :index 0)) @counted)
        (is (< 10 (get @counted :ensure 0)) @counted)))))
