(ns nex.prove-match-test
  "`match` in proofs (nex.prove, nex.verify): each object is of a class
   that never changes, one below the type it is held as; a clause is taken
   where the object is of the clause's class, its guard holds and no earlier
   clause was taken; with no `else`, that some clause is taken is an
   obligation, which a run confirms when Nex raises No_Matching_Clause.
   Proofs are checked by running the routines on objects of every class.
   These tests run only where Z3 is found."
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
  (let [f (java.io.File/createTempFile "match" ".nex")]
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
  "{name proof} for the free functions of SOURCE, run with what Z3 finds."
  [source path]
  (let [prep (prepared source)]
    (into {} (for [p (v/prove-routines (:routines prep) path (:runner prep) (:context prep))
                   :when (= :function (:kind (:routine p)))]
               [(:name (:routine p)) p]))))

(defn- results [p] (mapv (juxt :kind :result) (:obligations p)))

(defn- all-proved? [p] (and (seq (:obligations p)) (every? #(= :proved (:result %)) (:obligations p))))

(def ^:private shapes
  "deferred class Shape
feature
  sides(): Integer deferred
end

class Circle inherit Shape
feature
  sides(): Integer
  do
    result := 0
  end
end

class Square inherit Shape
feature
  sides(): Integer
  do
    result := 4
  end
end

class Tile inherit Square
end
")

(deftest a-match-is-followed-clause-by-clause
  (with-z3 [path]
    (let [found (proofs (str shapes "
function every_case(s: Shape): Integer
do
  match s of
    Circle then result := 0
    Square then result := 4
  end
ensure
  known: result = 0 or result = 4
end

function guarded(s: Shape, n: Integer): Integer
do
  match s of
    Circle if n > 0 then result := 1
    Circle then result := 2
    Square then result := 3
  end
ensure
  in_range: result >= 1 and result <= 3
end

function below(s: Square): Integer
do
  match s of
    Tile then result := 1
    Square then result := 2
  end
ensure
  either: result = 1 or result = 2
end

function made(): Integer
do
  let s: Shape := create Tile
  match s of
    Circle then result := 0
    Tile then result := 1
  end
ensure
  tile: result = 1
end

function with_else(s: Shape): Integer
do
  match s of
    Circle then result := 0
  else
    result := 9
  end
ensure
  known: result = 0 or result = 9
end
") path)]
      (doseq [n ["every_case" "guarded" "below" "made" "with_else"]]
        (testing n
          (is (all-proved? (get found n)) (results (get found n))))))))

(deftest a-match-no-clause-of-which-is-taken
  (with-z3 [path]
    (let [found (proofs (str shapes "
function missing(s: Shape): Integer
do
  match s of
    Circle then result := 0
  end
end

function guard_only(s: Shape, n: Integer): Integer
do
  match s of
    Circle if n > 0 then result := 1
    Square then result := 3
  end
end

function picked(n: Integer): Integer
do
  let s: Shape := create Circle
  if n > 0 then
    s := create Square
  end
  match s of
    Circle then result := 0
  end
end

function after_change(n: Integer): Integer
do
  let s: Shape := create Square
  s := create Circle
  match s of
    Circle then result := 0
  end
end
") path)]
      (is (= [[:match :unknown]] (results (get found "missing"))))
      (is (= [[:match :unknown]] (results (get found "guard_only"))))
      (testing "a run with what Z3 finds confirms it"
        (is (= [[:match :failed]] (results (get found "picked")))))
      (is (= [[:match :proved]] (results (get found "after_change")))))))

(deftest a-guard-that-changes-something
  (with-z3 [path]
    (let [found (proofs (str shapes "
function bump(xs: Array[Integer]): Boolean
do
  xs.add(1)
  result := false
end

function after_guard(s: Shape, xs: Array[Integer]): Integer
require
  empty: xs.length = 0
do
  match s of
    Circle if bump(xs) then result := 0
    Shape then result := xs.length
  end
ensure
  zero: result = 0
end
") path)]
      (testing "a later clause starts where the guard left the array"
        (is (not (all-proved? (get found "after_guard"))) (results (get found "after_guard")))))))

(deftest the-clause-variable-is-the-object
  (with-z3 [path]
    (let [found (proofs "sealed deferred class Result[T, E]
end

class Ok[T, E] inherit Result[T, E]
create
  make(v: T)
  do
    value := v
  ensure
    set: value = v
  end
feature
  value: T
end

class Err[T, E] inherit Result[T, E]
create
  make(e: E)
  do
    error := e
  end
feature
  error: E
end

function unwrapped(): Integer
do
  let r: Result[Integer, String] := create Ok[Integer, String].make(5)
  match r of
    Ok as ok then result := ok.value
    Err(error) then result := error.length
  end
ensure
  five: result = 5
end
" path)]
      (is (all-proved? (get found "unwrapped")) (results (get found "unwrapped"))))))

(deftest a-run-confirms-only-the-match-it-breaks
  (with-z3 [path]
    (let [found (proofs (str shapes "
function always(n: Integer): Boolean
do
  from
    let i := 0
  until
    i >= 1
  do
    result := true
    i := i + 1
  end
end

function mixed(n: Integer): Integer
require
  positive: n > 0
do
  let s: Shape := create Circle
  match s of
    Circle if always(n) then result := 0
  end
  let t: Shape := create Circle
  if n > 0 then
    t := create Square
  end
  match t of
    Circle then result := 1
  end
end
") path)]
      (testing "the first is unknown: the run with what Z3 finds breaks the second"
        (is (= [[:match :unknown] [:match :failed]]
               (filterv #(= :match (first %)) (results (get found "mixed"))))
            (results (get found "mixed")))))))

;; Random matches, each proof checked by running them on a Circle, a
;; Square and a Tile, with several n and k.

(def ^:private clause-gen
  (gen/let [c (gen/elements ["Circle" "Square" "Tile" "Shape"])
            g (gen/elements ["" "" " if n > 0" " if n = k" " if k < 2"])
            v (gen/choose 0 5)]
    (str "    " c g " then result := " v "\n")))

(def ^:private claim-gen
  (gen/elements ["result >= 0" "result <= 5" "result = 0" "result /= 3" "result = 9"
                 "result <= 9" "result < 4 or result = 9"]))

(def ^:private match-routine-gen
  (gen/let [clauses (gen/vector clause-gen 1 4)
            else? gen/boolean
            claims (gen/vector claim-gen 1 2)]
    (str shapes "
function g(s: Shape, n, k: Integer): Integer
do
  match s of
" (str/join "" clauses) (when else? "  else\n    result := 9\n") "  end
ensure
" (str/join "" (map-indexed #(str "  claim_" %1 ": " %2 "\n") claims)) "end

function r_circle(n, k: Integer): Integer
do
  result := g(create Circle, n, k)
end

function r_square(n, k: Integer): Integer
do
  result := g(create Square, n, k)
end

function r_tile(n, k: Integer): Integer
do
  result := g(create Tile, n, k)
end
")))

(def ^:private inputs
  (vec (for [n [-1 0 1 2] k [0 1 2]] {"n" n "k" k})))

(def ^:private routine-count 60)

(deftest z3-proofs-of-matches-hold-when-run
  (with-z3 [path]
    (let [counted (atom 0)]
      (doseq [source (map #(gen/generate match-routine-gen 6 %) (range routine-count))
              :let [prep (try (prepared source) (catch Exception _ nil))]
              :when prep]
        (let [p (first (filter #(= "g" (:name (:routine %)))
                               (v/prove-routines (:routines prep) path nil (:context prep))))
              proved (filter #(= :proved (:result %)) (:obligations p))
              runs (vec (for [w ["r_circle" "r_square" "r_tile"] values inputs]
                          (confirm/run-function (:runner prep) w values)))]
          (doseq [run runs]
            (is (nil? (:skipped run)) (:skipped run)))
          (doseq [o proved]
            (swap! counted inc)
            (doseq [run runs]
              (is (not (confirm/breaks? o run)) [source (:text run) (:message (:outcome run))])))))
      (testing "and enough are proved for this to test something"
        (println "match proofs checked by running them:" @counted)
        (is (< 30 @counted))))))
