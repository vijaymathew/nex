(ns nex.prove-generic-objects-test
  "Objects of a generic class outside the class, in proofs (nex.prove,
   nex.verify, docs/proposals/static-contracts.md, Generic routines and
   classes): an object of `Box[Integer]` is followed as of a class of its
   own, whose fields of a type parameter's are Integers; its routines'
   contracts are read with the class's type parameters replaced by the
   instance's type arguments; a subclass that gives the type parameter a
   type, `Int_Box inherit Box[Integer]`, reads the field as that instance
   does. The views of one field, `Box.value` in the class's own code and
   `Box[Integer].value` outside it, are one field: what changes one changes
   the others. Proofs are checked by running the routines on real objects,
   two names sometimes one object. These tests run only where Z3 is
   found."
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
  (let [f (java.io.File/createTempFile "generic-objects" ".nex")]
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
  "{[class name] proof} for SOURCE."
  [source path]
  (let [prep (prepared source)]
    (into {} (for [p (v/prove-routines (:routines prep) path (:runner prep) (:context prep))]
               [[(:class (:routine p)) (:name (:routine p))] p]))))

(defn- function
  "The proof of the free function named N, in FOUND."
  [found n]
  (some (fn [[[c m] p]] (when (and (= n m) (not (#{"Box" "Int_Box"} c))) p)) found))

(defn- results [p] (mapv (juxt :kind :result) (:obligations p)))

(defn- ensures [p] (filterv #(= :ensure (first %)) (results p)))

(defn- all-proved? [p] (and (seq (:obligations p)) (every? #(= :proved (:result %)) (:obligations p))))

(def ^:private box
  "class Box[T]
create
  make(v: T)
  do
    value := v
  ensure
    set: value = v
  end
feature
  value: T
  count: Integer
  put(v: T)
  do
    value := v
  ensure
    set: value = v
    kept: count = old count
  end
  get(): T
  do
    result := value
  end
  bump()
  require
    small: count < 100
  do
    count := count + 1
  ensure
    up: count = old count + 1
  end
invariant
  bounded: count >= 0
end
")

(deftest an-object-of-a-generic-class-outside-it
  (with-z3 [path]
    (let [found (proofs (str box "
function twice(b: Box[Integer]): Integer
require
  small: b.value >= 0 and b.value < 1000
do
  result := b.value + b.value
ensure
  doubled: result = 2 * b.value
end

function fresh(): Integer
do
  let b := create Box[Integer].make(5)
  result := b.value + 1
ensure
  six: result = 6
end

function put_then_read(b: Box[Integer]): Integer
do
  b.put(7)
  result := b.value * 2
ensure
  fourteen: result = 14
end

function through_get(b: Box[Integer]): Integer
do
  result := b.get()
ensure
  same: result = b.value
end

function text_length(b: Box[String]): Integer
do
  result := b.value.length
ensure
  non_negative: result >= 0
end

function unbounded(b: Box[Integer]): Integer
do
  result := b.value + 1
end

class Pair[A, B]
create
  make(a: A, b: B)
  do
    first := a
    second := b
  end
feature
  first: A
  second: B
end

function second_length(p: Pair[Integer, String]): Integer
require
  small: 0 <= p.first and p.first < 10
do
  result := p.second.length + p.first
ensure
  non_negative: result >= 0
end
") path)]
      (testing "a call on an instance checks its invariant once"
        (is (= 1 (count (filter #(= :call-invariant (first %)) (results (function found "put_then_read")))))
            (results (function found "put_then_read"))))
      (doseq [n ["twice" "fresh" "put_then_read" "through_get" "text_length" "second_length"]]
        (testing n
          (is (all-proved? (function found n)) (results (function found n)))))
      (testing "the class's invariant is obliged once, not again for each instance"
        (is (= 1 (count (filter #(= :class-invariant (first %)) (results (get found ["Box" "put"])))))
            (results (get found ["Box" "put"]))))
      (testing "an Integer field is an Integer of any value"
        (is (= [[:overflow :unknown]] (results (function found "unbounded"))))))))

(deftest two-names-may-be-one-object
  (with-z3 [path]
    (let [found (proofs (str box "
function alias(a: Box[Integer], b: Box[Integer]): Integer
do
  a.put(1)
  b.put(2)
  result := a.value
ensure
  one: result = 1
end

function other(a: Box[Integer], b: Box[String]): Integer
do
  a.put(1)
  b.put(\"x\")
  result := a.value
ensure
  one: result = 1
end
") path)]
      (is (= [[:ensure :unknown]] (ensures (function found "alias"))))
      (testing "a Box[String] is never a Box[Integer], but a call on it may change any Box's field"
        (is (= [[:ensure :unknown]] (ensures (function found "other"))))))))

(deftest a-subclass-that-gives-the-type-parameter-a-type
  (with-z3 [path]
    (let [found (proofs (str box "
class Int_Box inherit Box[Integer]
create
  make_zero()
  do
    Box.make(0)
  ensure
    zero: value = 0
  end
feature
  double()
  require
    small: 0 <= value and value < 1000
  do
    put(value * 2)
  ensure
    doubled: value = 2 * old value
  end
end

function after_double(b: Int_Box): Integer
require
  three: b.value = 3
do
  b.double()
  result := b.value
ensure
  six: result = 6
end
") path)]
      (doseq [k [["Int_Box" "make_zero"] ["Int_Box" "double"]]]
        (testing (pr-str k)
          (is (all-proved? (get found k)) (results (get found k)))))
      (testing "after_double"
        (is (all-proved? (function found "after_double")) (results (function found "after_double")))))))

(deftest a-loop-forgets-every-view
  (with-z3 [path]
    (let [found (proofs (str box "
function looped(b: Box[Integer], n: Integer): Integer
require
  small: 0 <= b.value and b.value < 10
do
  let before := b.value
  across 1 |..| n as i do
    b.put(i)
  end
  result := b.value - before
ensure
  same: result = 0
end
") path)]
      (is (= [[:ensure :unknown]] (ensures (function found "looped")))
          (results (function found "looped"))))))

(deftest a-generic-subclass-may-run-in-its-place
  (with-z3 [path]
    (let [found (proofs "class Cell[T]
feature
  item: T
  hits: Integer
  set(v: T)
  do
    item := v
  end
  touch()
  require
    small: hits < 1000
  do
    hits := hits + 1
  end
  hits_now(): Integer
  do
    result := hits
  end
end

class Counting_Cell[T] inherit Cell[T]
feature
  set(v: T)
  do
    touch()
  end
  hits_now(): Integer
  do
    result := 0
  end
end

function untouched(c: Cell[Integer]): Integer
require
  small: 0 <= c.hits and c.hits < 10
do
  let before := c.hits
  c.set(1)
  result := c.hits - before
ensure
  same: result = 0
end

function read_hits(c: Cell[Integer]): Integer
do
  result := c.hits_now()
ensure
  same: result = c.hits
end
" path)]
      (testing "Counting_Cell's set changes hits"
        (is (= [[:ensure :unknown]] (ensures (function found "untouched")))
            (results (function found "untouched"))))
      (testing "Counting_Cell's hits_now returns 0"
        (is (= [[:ensure :unknown]] (ensures (function found "read_hits")))
            (results (function found "read_hits")))))))

(deftest the-class-own-assignment-changes-every-view
  (with-z3 [path]
    (let [found (proofs "class Box[T]
create
  make(v: T)
  do
    value := v
  end
feature
  value: T
  count: Integer
  put(v: T)
  do
    value := v
  end
  give(o: Box[T])
  do
    o.put(value)
  end
  reset_to(v: T, o: Box[Integer]): Integer
  require
    small: 0 <= o.value and o.value < 1000
  do
    let before := o.value
    value := v
    result := o.value - before
  ensure
    unchanged: result = 0
  end
invariant
  counted: count >= 0
end
" path)]
      (testing "a call checks the class's invariant once, not again for each instance"
        (is (= 1 (count (filter #(= :call-invariant (first %)) (results (get found ["Box" "give"])))))
            (results (get found ["Box" "give"]))))
      (testing "o may be this object, whose field the assignment changes"
        (is (some #{[:ensure :unknown]} (results (get found ["Box" "reset_to"])))
            (results (get found ["Box" "reset_to"])))))))

;; Random routines on objects of a generic class, each proof checked by
;; running them on real objects: two Box[Integer] parameters that are two
;; objects, or one, and an Int_Box.

(def ^:private int-box
  "
class Int_Box inherit Box[Integer]
create
  make_int(v: Integer)
  do
    Box.make(v)
  ensure
    set: value = v
  end
feature
  add(d: Integer)
  require
    small: 0 <= value and value < 100 and 0 <= d and d < 100
  do
    put(value + d)
  ensure
    added: value = old value + d
  end
end
")

(def ^:private object-statement
  (gen/elements ["    a.put(x)\n"
                 "    b.put(k)\n"
                 "    result := a.value\n"
                 "    result := b.get()\n"
                 "    if a.value = b.value then\n      result := 1\n    end\n"
                 "    s.put(x.to_string)\n"
                 "    result := s.value.length\n"
                 "    a.bump()\n"
                 "    let t := create Box[Integer].make(x)\n    result := t.value\n"
                 "    result := result + b.value\n"
                 "    c.add(x)\n"
                 "    result := c.value\n"
                 "    c.put(a.value)\n"]))

(def ^:private object-claim
  (gen/elements ["a.value = x" "result = a.value" "b.value = k" "result >= 0" "a.value = old a.value"
                 "s.value.length >= 0" "result = x" "result <= 200" "c.value = old c.value + x"
                 "b.value = old b.value" "a.count = old a.count" "c.value >= 0" "result /= 1"]))

(def ^:private object-routine-gen
  (gen/let [stmts (gen/vector object-statement 1 4) claims (gen/vector object-claim 1 3)]
    (str box int-box "
function g(a: Box[Integer], b: Box[Integer], c: Int_Box, s: Box[String], x, k: Integer): Integer
  require
    xs: 0 <= x and x < 10
    ks: 0 <= k and k < 10
    vals: 0 <= a.value and a.value < 10 and 0 <= b.value and b.value < 10
    cs: 0 <= c.value and c.value < 10
  do
" (str/join "" stmts) "  ensure
" (str/join "" (map-indexed #(str "    claim_" %1 ": " %2 "\n") claims)) "  end

function r_two(x, k, u, w: Integer): Integer
  do
    let a := create Box[Integer].make(u)
    let b := create Box[Integer].make(w)
    result := g(a, b, create Int_Box.make_int(u), create Box[String].make(\"ab\"), x, k)
  end

function r_same(x, k, u, w: Integer): Integer
  do
    let a := create Box[Integer].make(u)
    result := g(a, a, create Int_Box.make_int(w), create Box[String].make(\"\"), x, k)
  end

function r_sub(x, k, u, w: Integer): Integer
  do
    let c := create Int_Box.make_int(u)
    result := g(c, create Box[Integer].make(w), c, create Box[String].make(\"abc\"), x, k)
  end
")))

(def ^:private object-inputs
  (vec (for [x [0 1 9] k [0 2] u [0 1 9] w [0 3]]
         {"x" x "k" k "u" u "w" w})))

(def ^:private routine-count 40)

(deftest z3-proofs-on-generic-objects-hold-when-run
  (with-z3 [path]
    (let [counted (atom 0)]
      (doseq [source (map #(gen/generate object-routine-gen 6 %) (range routine-count))
              :let [prep (try (prepared source) (catch Exception _ nil))]
              :when prep]
        (let [p (first (filter #(= "g" (:name (:routine %)))
                               (v/prove-routines (:routines prep) path nil (:context prep))))
              proved (filter #(= :proved (:result %)) (:obligations p))
              runs (vec (for [w ["r_two" "r_same" "r_sub"] values object-inputs]
                          (confirm/run-function (:runner prep) w values)))]
          (doseq [run runs]
            (is (nil? (:skipped run)) (:skipped run)))
          (doseq [o proved]
            (swap! counted inc)
            (doseq [run runs]
              (is (not (confirm/breaks? o run)) [source (:text run) (:message (:outcome run))])))))
      (testing "and enough are proved for this to test something"
        (println "proofs on generic objects checked by running them:" @counted)
        (is (< 40 @counted))))))
