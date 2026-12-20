(ns nex.prove-detachable-test
  "Values that may be nil in proofs (nex.prove, nex.verify): a `?Integer`,
   `?String`, `?Boolean`, `?Char` or `?T` is nil or a value of its type; a
   proof reads the value only where the type checker allows it, where it is
   not nil. And type parameters constrained by Comparable, whose `<` is
   followed as nothing known. Proofs are checked by running the routines
   with nil and with values. These tests run only where Z3 is found."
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
  (let [f (java.io.File/createTempFile "detachable" ".nex")]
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
  "{name proof} for the routines of SOURCE, run with what Z3 finds: a
   method's or a constructor's under `Class.name`."
  [source path]
  (let [prep (prepared source)]
    (into {} (for [p (v/prove-routines (:routines prep) path (:runner prep) (:context prep))
                   :let [r (:routine p)]]
               [(if (= :function (:kind r)) (:name r) (str (:class r) "." (:name r))) p]))))

(defn- results [p] (mapv (juxt :kind :result) (:obligations p)))

(defn- all-proved? [p] (and (seq (:obligations p)) (every? #(= :proved (:result %)) (:obligations p))))

(deftest values-that-may-be-nil-are-followed
  (with-z3 [path]
    (let [found (proofs "function inc(x: ?Integer): Integer
do
  if x /= nil and x < 100 then
    result := x + 1
  end
ensure
  nil_zero: x = nil implies result = 0
end

function pick(a: ?String, b: String): String
do
  result := b
  if a /= nil and a.length > b.length then
    result := a
  end
ensure
  longest: result.length >= b.length
end

function wrap(n: Integer): ?Integer
do
  if n > 0 then
    result := n
  end
ensure
  kept: n > 0 implies result = n
  none: n <= 0 implies result = nil
end

function flag(b: ?Boolean): Integer
do
  result := 0
  if b /= nil then
    if b then
      result := 1
    end
  end
ensure
  set: result = 1 implies b /= nil
end

function letter(c: ?Char): Integer
do
  result := 0
  if c /= nil and c = #a then
    result := 1
  end
ensure
  only_a: result = 1 implies c = #a
end

function passed(): Integer
do
  result := inc(nil) + inc(5)
ensure
  six: result = 6
end

function bad(x: ?Integer): Integer
do
  if x /= nil then
    result := x + 1
  end
end
" path)]
      (doseq [n ["inc" "pick" "wrap" "flag" "letter"]]
        (is (all-proved? (get found n)) [n (results (get found n))]))
      (testing "a call with nil and with a value, following inc's body"
        (is (all-proved? (get found "passed")) (results (get found "passed"))))
      (testing "an overflow on the value where it is not nil remains"
        (is (= [[:overflow :unknown]] (results (get found "bad"))) (results (get found "bad")))))))

(deftest only-a-nil-check-shows-a-value
  (with-z3 [path]
    (let [found (proofs "function f(x: ?Integer): Integer
do
  if x /= nil then
    result := x
  end
ensure
  same: x = 5 implies result = 5
  zero: result = 0
end

function g(x: ?String): Integer
do
  result := 0
  if x = nil then
    result := 1
  end
ensure
  empty_is_not_nil: x = \"\" implies result = 0
  never: result = 0
end
" path)]
      (is (= [[:ensure :proved] [:ensure :unknown]] (results (get found "f"))) (results (get found "f")))
      (is (= [[:ensure :proved] [:ensure :unknown]] (results (get found "g"))) (results (get found "g"))))))

(def ^:private holder
  "class Holder[V]
create
  make()
  do
  ensure
    empty: value = nil
  end
feature
  value: ?V
  count: Integer

  put(v: V)
  require
    room: count < 1000
  do
    value := v
    count := count + 1
  ensure
    held: value /= nil
  end

  clear()
  do
    value := nil
  ensure
    gone: value = nil
  end

  mirrored(): Boolean
  do
    result := value = value
  ensure
    yes: result
  end
invariant
  counted: count >= 0
end
")

(deftest a-field-of-a-type-parameter-that-may-be-nil
  (with-z3 [path]
    (let [found (proofs (str holder "
function first_or(h: Holder[Integer], d: Integer): Integer
do
  result := d
  let v: ?Integer := h.value
  if v /= nil then
    result := v
  end
ensure
  default: h.value = nil implies result = d
end

function boxed(): Integer
do
  let h := create Holder[Integer].make
  h.put(5)
  result := 0
  let v: ?Integer := h.value
  if v /= nil then
    result := v
  end
ensure
  five: result = 5
end

function emptied(h: Holder[String]): Boolean
do
  h.clear
  result := h.value = nil
ensure
  yes: result
end
") path)]
      (doseq [n ["Holder.make" "Holder.put" "Holder.clear" "first_or" "emptied"]]
        (is (all-proved? (get found n)) [n (results (get found n))]))
      (testing "two values of ?V are not compared: `=` on V may not be reflexive"
        (is (= [[:ensure :unknown]] (filterv #(= :ensure (first %)) (results (get found "Holder.mirrored"))))
            (results (get found "Holder.mirrored"))))
      (testing "that put holds the very value is not shown: `=` on V is not followed"
        (is (= :unknown (:result (first (filter #(= :ensure (:kind %)) (:obligations (get found "boxed")))))))
        (is (not (all-proved? (get found "boxed"))))))))

(deftest a-type-parameter-constrained-by-comparable
  (with-z3 [path]
    (let [found (proofs "function count_less[T -> Comparable](xs: Array[T], x: T): Integer
do
  result := 0
  across xs as y
  invariant
    bounded: result >= 0 and result <= xs.length
  do
    if y < x and result < xs.length then
      result := result + 1
    end
  end
ensure
  at_most: result <= xs.length
end

function smaller[T -> Comparable](a: T, b: T): T
do
  result := b
  if a < b then
    result := a
  end
ensure
  ordered: a < b implies result = a
end
" path)]
      (is (all-proved? (get found "count_less")) (results (get found "count_less")))
      (testing "what `<` on T says is not followed: a user's compare may say anything"
        (is (= [[:ensure :unknown]] (results (get found "smaller"))) (results (get found "smaller")))))))

(deftest calls-that-pass-nil-or-a-value
  (with-z3 [path]
    (let [found (proofs (str holder "
class Item
create
  make()
  do
  end
end

function nz(x: ?Integer, xs: Array[Integer]): Integer
do
  xs.add(0)
  if x /= nil then
    result := 1
  end
ensure
  given: x /= nil implies result = 1
end

function one(): Integer
do
  result := nz(5, [1])
ensure
  is_one: result = 1
end

function count_of[T](x: ?T, d: T): Integer
do
  if x /= nil then
    result := 1
  end
ensure
  none: x = nil implies result = 0
end

function zero(): Integer
do
  result := count_of(nil, 5)
ensure
  is_zero: result = 0
end

function maybe[T](d: T, b: Boolean, xs: Array[Integer]): ?T
do
  xs.add(0)
  if b then
    result := d
  end
end

function found(i: Item): Boolean
do
  let r: ?Item := maybe(i, false, [1])
  result := r /= nil
ensure
  claim: result
end

function filled(): Boolean
do
  let h := create Holder[Item].make
  result := h.value /= nil
ensure
  claim: result
end
") path)]
      (testing "a value passed where one that may be nil is taken"
        (is (all-proved? (get found "one")) (results (get found "one"))))
      (testing "nil passed for a ?T, T given by another argument"
        (is (all-proved? (get found "zero")) (results (get found "zero"))))
      (testing "a ?T that is an object's may be nil: nothing shows it is not"
        (is (not (all-proved? (get found "found"))) (results (get found "found")))
        (is (not (all-proved? (get found "filled"))) (results (get found "filled")))))))

;; Random routines on an Integer that may be nil, each proof checked by
;; running them with nil and with several values.

(def ^:private stmt-gen
  (gen/elements ["result := x" "result := x - n" "result := n" "result := 7"
                 "if x > n then\n      result := 1\n    end"
                 "let y: ?Integer := x\n    if y /= nil then\n      result := y\n    end"]))

(def ^:private claim-gen
  (gen/elements ["x = nil implies result = 0" "result >= 0" "result = 0" "x /= nil implies result /= 0"
                 "result <= 100" "result = 7" "x = 1 implies result = 1" "x = nil or result = x or result = 7"
                 "x = nil implies result = 7"]))

(def ^:private routine-gen
  (gen/let [s1 stmt-gen
            s2 (gen/elements ["result := 0" "result := 7" "result := n"])
            claims (gen/vector claim-gen 1 2)]
    (str "function g(x: ?Integer, n: Integer): Integer
require
  small: n >= 0 and n < 3
do
  if x /= nil and x > -100 and x < 100 then
    " s1 "
  elseif x = nil then
    " s2 "
  end
ensure
" (str/join "" (map-indexed #(str "  claim_" %1 ": " %2 "\n") claims)) "end

function r_nil(n: Integer): Integer
require
  small: n >= 0 and n < 3
do
  result := g(nil, n)
end

function r_val(v, n: Integer): Integer
require
  small: n >= 0 and n < 3
do
  result := g(v, n)
end
")))

(def ^:private inputs
  (vec (concat (for [n [0 1 2]] ["r_nil" {"n" n}])
               (for [v [-1 0 1 5 200] n [0 1 2]] ["r_val" {"v" v "n" n}]))))

(def ^:private routine-count 60)

(deftest z3-proofs-on-values-that-may-be-nil-hold-when-run
  (with-z3 [path]
    (let [counted (atom 0)]
      (doseq [source (map #(gen/generate routine-gen 6 %) (range routine-count))
              :let [prep (try (prepared source) (catch Exception _ nil))]
              :when prep]
        (let [p (first (filter #(= "g" (:name (:routine %)))
                               (v/prove-routines (:routines prep) path nil (:context prep))))
              proved (filter #(= :proved (:result %)) (:obligations p))
              runs (vec (for [[w values] inputs] (confirm/run-function (:runner prep) w values)))]
          (doseq [run runs]
            (is (nil? (:skipped run)) (:skipped run)))
          (doseq [o proved]
            (swap! counted inc)
            (doseq [run runs]
              (is (not (confirm/breaks? o run)) [source (:text run) (:message (:outcome run))])))))
      (testing "and enough are proved for this to test something"
        (println "proofs on values that may be nil checked by running them:" @counted)
        (is (< 40 @counted))))))
