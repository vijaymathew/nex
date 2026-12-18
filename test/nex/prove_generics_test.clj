(ns nex.prove-generics-test
  "Generic routines and classes in proofs (nex.prove, nex.verify,
   docs/proposals/static-contracts.md, Generic routines and classes, step
   13.1): a value of a type parameter is of a Z3 sort of its own, of which
   nothing is known, not even that its `=` is reflexive; a generic routine
   is proved once, for every type; a call of one is judged by its contract
   read with the types its arguments give. Proofs are checked by running
   the routines with Integers, Strings and Reals, NaN among them. These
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

(defn- prepared
  "SOURCE written to a file and prepared as nex verify prepares it, with
   its runner, whose one context serves every run, and its context."
  [source]
  (let [f (java.io.File/createTempFile "generics" ".nex")]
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
  "{[class name] proof} for SOURCE, its functions run with what Z3 finds."
  [source path]
  (let [prep (prepared source)]
    (into {} (for [p (v/prove-routines (:routines prep) path (:runner prep) (:context prep))]
               [[(:class (:routine p)) (:name (:routine p))] p]))))

(defn- function [found n]
  (some (fn [[[_ m] p]] (when (= n m) p)) found))

(defn- results [p] (mapv (juxt :kind :result) (:obligations p)))

(defn- all-proved? [p] (and (seq (:obligations p)) (every? #(= :proved (:result %)) (:obligations p))))

(def ^:private first-or
  "function first_or[T](xs: Array[T], fallback: T): T
  do
    if xs.length > 0 then
      result := xs.get(0)
    else
      result := fallback
    end
  ensure
    from_xs: xs.length > 0 implies result = xs.get(0)
  end

function index_of[T](xs: Array[T], x: T): Integer
  do
    result := -1
    across 0 |..| xs.length - 1 as i
    invariant
      range: -1 <= result and result < xs.length
    do
      if result = -1 and xs.get(i) = x then
        result := i
      end
    end
  ensure
    in_range: -1 <= result and result < xs.length
  end
")

(deftest a-generic-function-is-proved-for-every-type
  (with-z3 [path]
    (let [found (proofs first-or path)]
      (testing "what holds whatever T is"
        (is (all-proved? (function found "index_of")) (results (function found "index_of")))
        (is (= [[:index :proved] [:index :proved]]
               (filterv #(= :index (first %)) (results (function found "first_or"))))))
      (testing "`=` on T is not known to be reflexive: for a Real it may not be"
        (is (= [:ensure :unknown] (last (results (function found "first_or")))))))))

(deftest equality-of-a-type-parameter-has-no-properties
  (with-z3 [path]
    (let [found (proofs "function same[T](x: T): Boolean
  do
    result := x = x
  ensure
    reflexive: result
  end

function swapped[T](x, y: T): Boolean
  do
    result := (x = y) = (y = x)
  ensure
    symmetric: result
  end

function nan_is_not_itself(): Boolean
  do
    result := not same(0.0 / 0.0)
  end
" path)]
      (is (= [[:ensure :unknown]] (results (function found "same"))))
      (is (= [[:ensure :unknown]] (results (function found "swapped")))))))

(deftest a-call-is-judged-with-the-types-its-arguments-give
  (with-z3 [path]
    (let [found (proofs (str first-or "
function first_int(xs: Array[Integer], n: Integer): Integer
  require
    some: xs.length > 0
  do
    result := first_or(xs, n)
  ensure
    is_first: result = xs.get(0)
  end

function first_text(xs: Array[String]): String
  require
    some: xs.length > 0
  do
    result := first_or(xs, \"\")
  ensure
    is_first: result = xs.get(0)
  end

function position(xs: Array[String], s: String): Integer
  do
    result := index_of(xs, s) + 1
  ensure
    natural: result >= 0
  end

function first_real(xs: Array[Real]): Real
  do
    result := first_or(xs, 1.5)
  end

function wrong(xs: Array[Integer], n: Integer): Integer
  do
    result := first_or(xs, n)
  ensure
    not_shown: result = n
  end
") path)]
      (testing "an Integer's or a String's `=` is equality"
        (is (all-proved? (function found "first_int")) (results (function found "first_int")))
        (is (all-proved? (function found "first_text")) (results (function found "first_text")))
        (is (all-proved? (function found "position")) (results (function found "position"))))
      (testing "what the contract does not say is not proved: a run, with Integers, breaks it"
        (is (= [:ensure :failed] (last (results (function found "wrong")))))))))

(deftest a-generic-class-is-proved-for-every-type
  (with-z3 [path]
    (let [found (proofs "class Stack[G]
  create
    make()
      do
        items := []
      end
  feature
    items: Array[G]
    pushes: Integer

    push(v: G)
      require
        room: pushes < 1000000
      do
        items.add(v)
        pushes := pushes + 1
      ensure
        longer: items.length = old items.length + 1
        on_top: items.get(items.length - 1) = v or true
      end

    pop(): G
      require
        some: not items.is_empty
      do
        result := items.get(items.length - 1)
        items.remove(items.length - 1)
      ensure
        shorter: items.length = old items.length - 1
      end

    peek(): G
      do
        result := items.get(items.length - 1)
      end
  invariant
    counted: pushes >= 0
end
" path)]
      (is (all-proved? (get found ["Stack" "push"])) (results (get found ["Stack" "push"])))
      (is (all-proved? (get found ["Stack" "pop"])) (results (get found ["Stack" "pop"])))
      (is (all-proved? (get found ["Stack" "make"])) (results (get found ["Stack" "make"])))
      (testing "a read with nothing to show it is within the array"
        (is (some #{[:index :unknown]} (results (get found ["Stack" "peek"]))))))))

(deftest a-class-that-gives-the-type-parameter-a-type
  (with-z3 [path]
    (let [found (proofs "class Box[T]
  feature
    value: T
    count: Integer
    put(v: T)
      require
        small: count < 1000
      do
        value := v
        count := count + 1
      ensure
        counted: count = old count + 1
      end
  invariant
    non_negative: count >= 0
end

class Int_Box
inherit Box[Integer]
  feature
    doubled(): Integer
      do
        result := value + value
      end
end
" path)]
      (testing "the class's own routines, for every type"
        (is (all-proved? (get found ["Box" "put"])) (results (get found ["Box" "put"]))))
      (testing "the field is the subclass's Integer, which a proof of Box's does not follow"
        (is (some #{[:overflow :unknown]} (results (get found ["Int_Box" "doubled"])))
            (results (get found ["Int_Box" "doubled"])))))))

(deftest a-generic-function-is-never-run
  (with-z3 [path]
    (let [found (proofs "function at0[T](xs: Array[T]): T
  do
    result := xs.get(0)
  end
" path)]
      (is (= [[:index :unknown]] (results (function found "at0")))))))

;; Random generic routines, each proof checked by running them with
;; Integers, Strings and Reals, 0 a NaN among the Reals.

(def ^:private generic-statement
  (gen/elements ["    result := k\n"
                 "    if xs.get(k) = x then\n      result := result + 1\n    end\n"
                 "    if x = y then\n      result := 1\n    else\n      result := 2\n    end\n"
                 "    if x = x then\n      result := 5\n    end\n"
                 "    xs.set(k, y)\n"
                 "    xs.add(x)\n"
                 "    result := index_of(xs, x)\n"
                 "    let z: T := xs.get(0)\n    if z = y then\n      result := 0\n    end\n"
                 "    if xs.get(xs.length - 1) = y then\n      result := 3\n    end\n"
                 "    if x /= y then\n      result := 4\n    end\n"]))

(def ^:private generic-claim
  (gen/elements ["x = x" "xs.get(k) = y" "result >= -1" "result <= 5" "result = k"
                 "xs.length = old xs.length" "xs.length >= old xs.length"
                 "-1 <= result and result < xs.length" "(x = y) implies result = 1"
                 "xs.get(0) = old xs.get(0)" "result = 5" "result /= 3"
                 "(x /= y) = not (x = y)" "(x /= y) implies result /= 1"]))

(def ^:private generic-routine-gen
  (gen/let [stmts (gen/vector generic-statement 1 4) claims (gen/vector generic-claim 1 3)]
    (str (second (str/split first-or #"\n\n" 2)) "
function g[T](xs: Array[T], x, y: T, k: Integer): Integer
  require
    lens: 1 <= xs.length and xs.length <= 4
    small: 0 <= k and k < xs.length
  do
" (str/join "" stmts) "  ensure
" (str/join "" (map-indexed #(str "    claim_" %1 ": " %2 "\n") claims)) "  end

function nanified(v: Integer): Real
  do
    if v = 0 then
      result := 0.0 / 0.0
    else
      result := v.to_real
    end
  end

function r_int(xs: Array[Integer], x, y, k: Integer): Integer
  do
    result := g(xs, x, y, k)
  end

function r_str(xs: Array[Integer], x, y, k: Integer): Integer
  do
    let ss: Array[String] := []
    across xs as v do
      ss.add(v.to_string)
    end
    result := g(ss, x.to_string, y.to_string, k)
  end

function r_real(xs: Array[Integer], x, y, k: Integer): Integer
  do
    let rs: Array[Real] := []
    across xs as v do
      rs.add(nanified(v))
    end
    result := g(rs, nanified(x), nanified(y), k)
  end
")))

(def ^:private generic-inputs
  (vec (for [xs [[0] [1 0] [2 2 0] [0 1 2 3]]
             x [0 1 2]
             y [0 2]
             k [0 1]
             :when (< k (count xs))]
         (merge {"xs" 1 "x" x "y" y "k" k "xs#length" (count xs)}
                (into {} (map-indexed (fn [i v] [(str "xs#" i) v]) xs))))))

(def ^:private routine-count 60)

(deftest z3-proofs-of-generic-routines-hold-when-run
  (with-z3 [path]
    (let [counted (atom 0)
          unproved-reflexive (atom 0)]
      (doseq [source (map #(gen/generate generic-routine-gen 6 %) (range routine-count))
              :let [prep (try (prepared source) (catch Exception _ nil))]
              :when prep]
        (let [p (first (filter #(= "g" (:name (:routine %)))
                               (v/prove-routines (:routines prep) path nil (:context prep))))
              proved (filter #(and (#{:ensure :index :overflow} (:kind %)) (= :proved (:result %)))
                             (:obligations p))
              runs (vec (for [w ["r_int" "r_str" "r_real"] values generic-inputs]
                          (confirm/run-function (:runner prep) w values)))]
          (doseq [run runs]
            (is (nil? (:skipped run)) (:skipped run)))
          (when (str/includes? source "claim_0: x = x")
            (is (not-any? #(and (= :ensure (:kind %)) (= :proved (:result %))
                                (str/includes? (pr-str (:node %)) "\"claim_0\""))
                          (:obligations p)))
            (swap! unproved-reflexive inc))
          (doseq [o proved]
            (swap! counted inc)
            (doseq [run runs]
              (is (not (confirm/breaks? o run)) [source (:text run) (:message (:outcome run))])))))
      (testing "and enough are proved for this to test something"
        (println "generic proofs checked by running them with Integers, Strings and Reals:" @counted)
        (is (< 100 @counted))
        (is (< 3 @unproved-reflexive))))))
