(ns nex.prove-function-values-test
  "Function values in proofs (nex.prove, nex.verify,
   docs/proposals/static-contracts.md, Function values, step 13.2): a
   routine that takes or returns a function is proved, a function value
   being one nothing is known of; a call of one may change what any `fn`
   literal or free function of the program that fits its type may change,
   of any object. Proofs are checked by running the routines. These tests
   run only where Z3 is found."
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
  (let [f (java.io.File/createTempFile "function-values" ".nex")]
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
  "{name proof} for SOURCE, its functions run with what Z3 finds."
  [source path]
  (let [prep (prepared source)]
    (into {} (for [p (v/prove-routines (:routines prep) path (:runner prep) (:context prep))]
               [(:name (:routine p)) p]))))

(defn- results [p] (mapv (juxt :kind :result) (:obligations p)))

(defn- all-proved? [p] (and (seq (:obligations p)) (every? #(= :proved (:result %)) (:obligations p))))

(def ^:private higher-order
  "function sum_with(xs: Array[Integer], f: Function(Integer): Integer): Integer
  require
    short: xs.length <= 10
  do
    result := 0
    across xs as x
    invariant
      kept: xs.length <= 10
    do
      result := f(x)
    end
  ensure
    same_length: xs.length = old xs.length
  end

function map_into(xs: Array[Integer], f: Function(Integer): Integer): Array[Integer]
  do
    result := []
    from
      let i := 0
    invariant
      grown: result.length = i and 0 <= i and i <= xs.length
    variant
      xs.length - i
    until
      i >= xs.length
    do
      result.add(f(xs.get(i)))
      i := i + 1
    end
  ensure
    same: result.length = xs.length
  end

function square(n: Integer): Integer
  do
    result := n.abs.min(1000) * n.abs.min(1000)
  end

function clear(xs: Array[Integer]): Integer
  do
    from
    until
      xs.is_empty
    do
      xs.remove(0)
    end
  end

function use(xs: Array[Integer]): Integer
  do
    let ys := map_into(xs, fn (v: Integer): Integer do
      result := v.min(5)
    end)
    result := sum_with(ys, square)
  end
")

(deftest a-routine-that-takes-a-function-is-proved
  (with-z3 [path]
    (let [found (proofs higher-order path)]
      (testing "the calls of f change nothing: no `fn` or function of its type does"
        (is (all-proved? (get found "sum_with")) (results (get found "sum_with")))
        (is (all-proved? (get found "map_into")) (results (get found "map_into"))))
      (testing "`clear`, which takes an array, is no value of Function(Integer): Integer"
        (is (some? (get found "clear")))))))

(deftest a-call-may-change-what-any-fn-of-its-type-may
  (with-z3 [path]
    (let [found (proofs "function kept(xs: Array[Integer], f: Function(Integer): Integer): Integer
  require
    some: xs.length > 0
  do
    result := f(1)
  ensure
    same: xs.length = old xs.length
  end

class Counter
  create
    make()
      do
        count := 0
      end
  feature
    count: Integer
    bumper(): Function(Integer): Integer
      do
        result := fn (v: Integer): Integer do
          count := count + 1
          result := v
        end
      end
end

function observe(c: Counter, f: Function(Integer): Integer): Integer
  do
    let before := c.count
    let x := f(1)
    result := c.count - before
  ensure
    zero: result = 0
  end

function shrinking(): Integer
  do
    let ys := [1, 2]
    result := kept(ys, fn (v: Integer): Integer do
      ys.remove(0)
      result := v
    end)
  end
" path)]
      (testing "a `fn` that removes from the array it was written with"
        (is (= [[:ensure :unknown]] (results (get found "kept")))))
      (testing "a `fn` written in a method, that changes its object's field"
        (is (some #{[:ensure :unknown]} (results (get found "observe"))))))))

(deftest a-fn-may-take-a-parent-of-what-its-type-says
  (with-z3 [path]
    (let [found (proofs "class Animal
  feature
    legs: Integer
end

class Dog
  inherit Animal
end

function keeps(d: Dog, xs: Array[Integer], f: Function(Dog): Integer): Integer
  do
    result := f(d)
  ensure
    same: xs.length = old xs.length
  end

function grower(xs: Array[Integer]): Integer
  do
    result := keeps(create Dog, xs, fn (a: Animal): Integer do
      xs.add(a.legs)
      result := 1
    end)
  end
" path)]
      (is (= [[:ensure :unknown]] (results (get found "keeps")))))))

(deftest what-a-fn-changes-of-its-object-is-of-any-object-to-callers
  (with-z3 [path]
    (let [found (proofs "class Counter
  create
    make()
      do
        count := 0
      end
  feature
    count: Integer
    bumper(): Function(Integer): Integer
      do
        result := fn (v: Integer): Integer do
          count := count + 1
          result := v
        end
      end
end

class Holder
  feature
    run(f: Function(Integer): Integer)
      do
        let x := f(1)
      end
end

function observe(c: Counter, f: Function(Integer): Integer): Integer
  do
    let before := c.count
    let h := create Holder
    h.run(f)
    result := c.count - before
  ensure
    zero: result = 0
  end
" path)]
      (is (some #{[:ensure :unknown]} (results (get found "observe")))
          (results (get found "observe"))))))

(deftest a-function-named-as-a-value
  (with-z3 [path]
    (let [found (proofs "function grow(xs: Array[Integer], k: Integer): Integer
  do
    xs.add(k)
  end

function twice_on(xs: Array[Integer], f: Function(Array[Integer], Integer): Integer): Integer
  require
    room: xs.length < 100
  do
    let a := f(xs, 1)
  ensure
    same: xs.length = old xs.length
  end

function user(xs: Array[Integer]): Integer
  require
    room: xs.length < 100
  do
    result := twice_on(xs, grow)
  end
" path)]
      (testing "`grow`, a value of f's type, changes the array"
        (is (= [[:ensure :unknown]] (filterv #(= :ensure (first %)) (results (get found "twice_on")))))))))

(deftest a-function-value-in-a-lemma-may-not-return
  (with-z3 [path]
    (let [found (proofs "lemma applied(f: Function(Integer): Integer)
  do
    let x := f(1)
  ensure
    trivially: true
  end
" path)]
      (is (some #{[:returns :unknown]} (results (get found "applied")))
          (results (get found "applied"))))))

;; Random routines that call a function value they are given, each proof
;; checked by running them with `fn` literals that change the array they
;; are given too, or change nothing.

(def ^:private body-statement
  (gen/elements ["    result := f(k)\n" "    result := f(xs.get(0))\n" "    let t := f(1)\n"
                 "    xs.add(k)\n" "    result := result + f(xs.length)\n" "    xs.set(0, k)\n"]))

(def ^:private claim
  (gen/elements ["xs.length = old xs.length" "xs.length >= old xs.length" "xs.get(0) = old xs.get(0)"
                 "xs.length >= 1" "xs.length <= old xs.length + 3" "result >= 0" "xs.get(0) = k"]))

(def ^:private fn-body
  (gen/elements ["      result := v.abs.min(100)\n"
                 "      xs.add(v)\n      result := 1\n"
                 "      if xs.length > 1 then\n        xs.remove(0)\n      end\n      result := 2\n"
                 "      xs.set(0, v)\n      result := 0\n"
                 "      result := xs.length\n"]))

(def ^:private routine-gen
  (gen/let [stmts (gen/vector body-statement 1 3) claims (gen/vector claim 1 3) body fn-body]
    (str "function r(xs: Array[Integer], k: Integer, f: Function(Integer): Integer): Integer
  require
    lens: 1 <= xs.length and xs.length <= 4
    small: -3 <= k and k <= 3
  do
" (str/join "" stmts) "  ensure
" (str/join "" (map-indexed #(str "    claim_" %1 ": " %2 "\n") claims)) "  end

function w(xs: Array[Integer], k: Integer): Integer
  do
    result := r(xs, k, fn (v: Integer): Integer do
" body "    end)
  end
")))

(def ^:private inputs
  (vec (for [xs [[0] [2 1] [0 3 3] [3 -1 3 0]]
             k [-1 0 3]]
         (merge {"xs" 1 "k" k "xs#length" (count xs)}
                (into {} (map-indexed (fn [i x] [(str "xs#" i) x]) xs))))))

(def ^:private routine-count 60)

(deftest z3-proofs-with-function-values-hold-when-run
  (with-z3 [path]
    (let [counted (atom 0)
          kept-proved (atom 0)]
      (doseq [source (map #(gen/generate routine-gen 6 %) (range routine-count))
              :let [prep (try (prepared source) (catch Exception _ nil))]
              :when prep]
        (let [p (first (filter #(= "r" (:name (:routine %)))
                               (v/prove-routines (:routines prep) path nil (:context prep))))
              proved (filter #(and (#{:ensure :index :overflow} (:kind %)) (= :proved (:result %)))
                             (:obligations p))
              runs (mapv #(confirm/run-function (:runner prep) "w" %) inputs)]
          (doseq [run runs]
            (is (nil? (:skipped run)) (:skipped run)))
          (doseq [o proved]
            (swap! counted inc)
            (when (= :ensure (:kind o)) (swap! kept-proved inc))
            (doseq [run runs]
              (is (not (confirm/breaks? o run)) [source (:text run) (:message (:outcome run))])))))
      (testing "and enough are proved for this to test something"
        (println "proofs with function values, checked by running them:" @counted
                 "of which postconditions:" @kept-proved)
        (is (< 60 @counted))
        (is (< 15 @kept-proved))))))
