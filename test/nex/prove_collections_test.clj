(ns nex.prove-collections-test
  "Proving routines over maps and sets (nex.prove, docs/proposals/
   static-contracts.md, step 11.5): a map or a set is a reference, as an
   array is, and which keys each holds, their values and how many are part
   of the state; a map's `get` of a key it lacks is an obligation; an
   `across` over a set gives its elements, each once, in an order not
   known. Each proof of random routines is checked by running them on small
   maps and sets, two parameters sometimes being one map. The tests of what
   Z3 proves run only where Z3 is found."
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
   its runner, whose one context serves every run, and its context."
  [source]
  (let [f (java.io.File/createTempFile "collections" ".nex")]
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
;; What is asked

(deftest each-get-is-an-obligation
  (let [os (:obligations (obligations "function f(m: Map[String, Integer], k: String): Integer
  do
    result := m.get(k) + m.try_get(k, 0)
    m.put(k, 1)
    m.remove(k)
  end
" "f"))]
    (is (= [:key :overflow] (mapv :kind os)) "get; not try_get, put or remove"))
  (testing "a map or set of a type not followed is no parameter followed"
    (let [prep (prepared "function f(m: Map[String, Real], s: Set[Any], t: ?Set[Integer]): Integer
  do
    result := 1
  end

function g(m: Map[String, Array[String]], n: Map[Integer, Boolean], s: Set[Char]): Integer
  do
    result := 1
  end
")
          in? (fn [n] (prove/in-scope? (first (filter #(= n (:name %)) (:routines prep)))))]
      (is (not (in? "f")))
      (is (in? "g")))))

(deftest what-maps-hold
  (with-z3 [path]
    (let [found (proofs "function counted(m: Map[String, Integer], w: String)
  require
    small: m.try_get(w, 0) < 1000
  do
    m.put(w, m.try_get(w, 0) + 1)
  ensure
    has: m.contains_key(w)
    one_more: m.get(w) = old m.try_get(w, 0) + 1
    grew: m.size = old m.size or m.size = old m.size + 1
  end

function guarded(m: Map[String, Integer], k: String): Integer
  do
    if m.contains_key(k) then
      result := m.get(k)
    end
  end

function unguarded(m: Map[String, Integer], k: String): Integer
  do
    result := m.get(k)
  end

function removed(m: Map[Integer, Integer], k: Integer)
  require
    has: m.contains_key(k)
  do
    m.remove(k)
  ensure
    gone: not m.contains_key(k)
    smaller: m.size = old m.size - 1
  end

function emptied(m: Map[Integer, Integer], k: Integer)
  require
    only: m.size = 1 and m.contains_key(k)
  do
    m.remove(k)
  ensure
    empty: m.is_empty
  end

function wrong_size(m: Map[Integer, Integer], k: Integer)
  do
    m.put(k, 1)
  ensure
    grew: m.size = old m.size + 1
  end

function literal(): Integer
  do
    let m: Map[String, Integer] := {\"a\": 1, \"b\": 2, \"a\": 3}
    m.put(\"c\", 4)
    result := m.get(\"a\") + m.size
  ensure
    six: result = 6
  end

function defaulted(m: Map[String, Integer], k: String): Integer
  require
    absent: not m.contains_key(k)
  do
    result := m.try_get(k, 7)
  ensure
    seven: result = 7
  end

function empty_ones(): Integer
  do
    let m: Map[Char, Boolean] := {}
    let n := create Map[Integer, Integer]
    result := m.size + n.size
  ensure
    zero: result = 0
  end
" path)]
      (is (every? #{:proved} (results (get found "counted"))) (get found "counted"))
      (is (= [:proved] (results (get found "guarded"))))
      (is (= [:unknown] (results (get found "unguarded"))) "a map parameter is not run")
      (is (every? #{:proved} (results (get found "removed"))))
      (is (every? #{:proved} (results (get found "emptied"))))
      (is (= [[:ensure :unknown]] (of-kind :ensure (get found "wrong_size"))) "the key may be one it holds")
      (is (every? #{:proved} (results (get found "literal"))) "a key given twice is held once, with the last value")
      (is (every? #{:proved} (results (get found "defaulted"))) "try_get of a key not held gives the default")
      (is (every? #{:proved} (results (get found "empty_ones")))))))

(deftest a-missing-key-is-confirmed-by-a-run
  (with-z3 [path]
    (let [found (proofs "function miss(k: String): Integer
  do
    let m: Map[String, Integer] := {\"a\": 1}
    result := m.get(k)
  end

function hit(k: String): Integer
  require
    known: k = \"a\"
  do
    let m: Map[String, Integer] := {\"a\": 1}
    result := m.get(k)
  end
" path)]
      (is (= [[:key :failed]] (get found "miss")))
      (is (= [[:key :proved]] (get found "hit"))))))

(deftest two-names-for-one-map
  (with-z3 [path]
    (let [found (proofs "function both(a, b: Map[String, Integer])
  do
    a.put(\"k\", 1)
    b.put(\"k\", 2)
  ensure
    first: a.get(\"k\") = 1
  end

function apart(a: Map[String, Integer])
  do
    let b: Map[String, Integer] := {}
    a.put(\"k\", 1)
    b.put(\"k\", 2)
  ensure
    first: a.get(\"k\") = 1
  end

function aliased(a: Map[String, Integer])
  do
    let b := a
    b.put(\"k\", 2)
  ensure
    seen: a.get(\"k\") = 2
  end

function copied(a: Map[String, Integer])
  do
    let b := a.clone
    b.put(\"k\", 2)
  ensure
    kept: a.size = old a.size
  end

function equal_is_not_same(a, b: Map[String, Integer])
  require
    equal: a = b
  do
    a.put(\"k\", 2)
  ensure
    wrong: b.contains_key(\"k\")
  end
" path)]
      (is (= [:proved :unknown] (results (get found "both"))) "b may be a")
      (is (every? #{:proved} (results (get found "apart"))) "a new map is no other")
      (is (every? #{:proved} (results (get found "aliased"))))
      (is (every? #{:proved} (results (get found "copied"))) "a clone is a new map")
      (is (= [:unknown] (results (get found "equal_is_not_same")))
          "`=` compares what they hold, not which they are"))))

(deftest what-sets-hold
  (with-z3 [path]
    (let [found (proofs "function added(s: Set[String], x: String)
  do
    s.add(x)
  ensure
    has: s.contains(x)
    not_empty: not s.is_empty
  end

function operations(a, b: Set[Integer], x: Integer): Boolean
  require
    in_a: a.contains(x)
  do
    let u := a.union(b).contains(x)
    let i := a.intersection(b).contains(x) = b.contains(x)
    let d := a.difference(b).contains(x) /= b.contains(x)
    let sd := a.symmetric_difference(b).contains(x) /= b.contains(x)
    result := u and i and d and sd
  ensure
    holds: result
  end

function sizes(a, b: Set[Integer]): Integer
  do
    result := a.union(b).size - a.size
  ensure
    at_least: result >= 0
    at_most: result <= b.size
  end

function from_array(xs: Array[String]): Integer
  do
    result := create Set[String].from_array(xs).size
  ensure
    at_most: result <= xs.length
    some: xs.length > 0 implies result > 0
  end

function listed(s: Set[Char]): Integer
  do
    let xs := s.to_array
    result := xs.length
  ensure
    all: result = s.size
  end

function self_difference(a: Set[Integer]): Integer
  do
    result := a.difference(a).size
  ensure
    zero: result = 0
  end

function wrong(s: Set[Integer], x: Integer)
  do
    s.remove(x)
  ensure
    smaller: s.size < old s.size
  end
" path)]
      (doseq [n ["added" "operations" "sizes" "from_array" "listed" "self_difference"]]
        (is (every? #{:proved} (results (get found n))) [n (get found n)]))
      (is (= [:unknown] (results (get found "wrong"))) "x may not be in s"))))

(deftest across-a-set
  (with-z3 [path]
    (let [found (proofs "function members(s: Set[Integer]): Boolean
  do
    result := true
    across s as x
    invariant
      kept: result
    do
      if not s.contains(x) then
        result := false
      end
    end
  ensure
    holds: result
  end

function counted(s: Set[String]): Integer
  do
    across s as x after seen
    invariant
      same: result = seen.length
    do
      result := result + 1
    end
  ensure
    all: result = s.size
  end

function found(s: Set[Integer], y: Integer): Boolean
  require
    has: s.contains(y)
  do
    across s as x after seen
    invariant
      tracks: result = seen.any(fn (z: Integer): Boolean => z = y)
    do
      if x = y then
        result := true
      end
    end
  ensure
    found: result
  end

function just_once(s: Set[Integer], y: Integer): Boolean
  do
    let hit := false
    across s as x after seen
    invariant
      never_twice: not result
      tracks: hit = seen.any(fn (z: Integer): Boolean => z = y)
    do
      if x = y then
        if hit then
          result := true
        end
        hit := true
      end
    end
  ensure
    at_most_once: not result
  end

function puts(s: Set[Integer], m: Map[Integer, Integer])
  require
    absent: not m.contains_key(1)
  do
    across s as x do
      m.put(1, x)
    end
  ensure
    wrong: not m.contains_key(1)
  end

function changed(s: Set[Integer]): Boolean
  do
    result := true
    across s as x
    invariant
      kept: result
    do
      if not s.contains(x) then
        result := false
      end
      s.add(x + 0)
    end
  ensure
    holds: result
  end
" path)]
      (is (every? #{:proved} (results (get found "members"))) (get found "members"))
      (is (every? #{:proved} (results (get found "counted"))) "each element once, as many as it holds")
      (is (every? #{:proved} (results (get found "found"))) "every element is given")
      (is (every? #{:proved} (results (get found "just_once"))) "each element once")
      (is (= [[:ensure :unknown]] (of-kind :ensure (get found "puts")))
          "a body that puts in a map changes what the maps hold")
      (is (= [[:invariant-kept :unknown]] (of-kind :invariant-kept (get found "changed")))
          "a body that may change a set is followed with what its invariant says"))))

(deftest what-calls-change
  (with-z3 [path]
    (let [found (proofs "function grow(m: Map[String, Integer])
  do
    m.put(\"new\", 0)
  end

function look(m: Map[String, Integer]): Integer
  do
    result := m.size
  end

function after_grow(m: Map[String, Integer])
  require
    has: m.contains_key(\"a\")
  do
    grow(m)
  ensure
    kept: m.contains_key(\"a\")
  end

function after_look(m: Map[String, Integer]): Integer
  require
    has: m.contains_key(\"a\")
  do
    result := look(m)
  ensure
    kept: m.contains_key(\"a\")
  end
" path)]
      (is (= [:unknown] (results (get found "after_grow"))) "a call that may change a map forgets them")
      (is (= [:proved] (results (get found "after_look"))) "one that changes nothing does not"))))

;; ---------------------------------------------------------------------------
;; Proofs of random routines, checked by running them

(def ^:private map-name (gen/elements ["m" "n" "o"]))
(def ^:private key (gen/elements ["i" "0" "1" "i + 1"]))
(def ^:private value (gen/elements ["0" "1" "i" "x"]))

(def ^:private statement
  (gen/one-of
   [(gen/let [m map-name k key v value] (str m ".put(" k ", " v ")"))
    (gen/let [m map-name k key] (str m ".remove(" k ")"))
    (gen/let [m map-name k key] (str "x := " m ".get(" k ")"))
    (gen/let [m map-name k key v value] (str "x := " m ".try_get(" k ", " v ")"))
    (gen/let [m map-name k key] (str "if " m ".contains_key(" k ") then x := " m ".get(" k ") end"))
    (gen/let [m map-name] (str "x := " m ".size"))
    (gen/let [k key] (str "s.add(" k ")"))
    (gen/let [k key] (str "s.remove(" k ")"))
    (gen/let [k key] (str "if s.contains(" k ") then x := 1 end"))
    (gen/let [m map-name] (str "grow(" m ")"))
    (gen/let [m map-name] (str "x := peek(" m ")"))
    (gen/let [m (gen/elements ["o"]) b (gen/elements ["m" "n" "{1: 2}" "m.clone" "{}"])] (str m " := " b))
    (gen/elements ["s := s.union(#{1, 2})" "s := s.difference(#{0})" "s := s.intersection(#{0, 1})"
                   "x := s.size" "across s as e do x := e end"])]))

(def ^:private condition
  (gen/one-of
   [(gen/let [m map-name k key] (str m ".contains_key(" k ")"))
    (gen/let [m map-name k key] (str m ".try_get(" k ", 7) = 1"))
    (gen/let [m map-name] (str m ".size >= old m.size"))
    (gen/let [m map-name] (str m ".is_empty"))
    (gen/let [k key] (str "s.contains(" k ")"))
    (gen/elements ["x >= 0" "s.size <= old s.size" "m.size = n.size" "true"])]))

(def ^:private precondition
  (gen/elements ["m.contains_key(i)" "not m.is_empty" "m.size = n.size" "s.contains(i)" "i >= 0" "true"]))

(def ^:private routine-gen
  (gen/let [pre precondition body (gen/vector statement 1 4) posts (gen/vector condition 1 3)]
    (str "function grow(a: Map[Integer, Integer])
  do
    a.put(5, 5)
  ensure
    has: a.contains_key(5)
  end

function peek(a: Map[Integer, Integer]): Integer
  do
    result := a.size
  end

function r(m, n: Map[Integer, Integer], s: Set[Integer], i: Integer): Integer
  require
    pre: " pre "
  do
    let x := 0
    let o := n
"
         (str/join "" (map #(str "    " % "\n") body))
         "    result := x
  ensure
"
         (str/join "" (map-indexed #(str "    post_" %1 ": " %2 "\n") posts))
         "  end
")))

(def ^:private routine-count 40)

(def ^:private inputs
  "Calls of r: each pair of maps, a pair that is one map, each set and
   each i."
  (let [maps ["{}" "{1: 1}" "{0: 2, 1: 3}"]
        sets ["#{}" "#{1}" "#{0, 2}"]]
    (vec (for [m maps
               [n same?] (concat (map vector maps (repeat false)) [[m true]])
               s sets
               i [-1 0 1]]
           (str "let mm: Map[Integer, Integer] := " m "\n"
                "let nn: Map[Integer, Integer] := " (if same? "mm" n) "\n"
                "let ss: Set[Integer] := " s "\n"
                "r(mm, nn, ss, " i ")")))))

(deftest z3-proofs-over-maps-and-sets-hold-when-run
  (with-z3 [path]
    (let [counted (atom {})]
      (doseq [source (map #(gen/generate routine-gen 6 %) (range routine-count))
              :let [prep (try (prepared source) (catch Exception _ nil))]
              :when prep]
        (let [os (:obligations (first (filter #(= "r" (:name (:routine %)))
                                              (v/prove-routines (:routines prep) path nil (:context prep)))))
              proved (filter #(= :proved (:result %)) os)
              runs (mapv #(#'confirm/run-text (:runner prep) "r" %) inputs)]
          (doseq [o proved]
            (swap! counted update (:kind o) (fnil inc 0))
            (doseq [run runs]
              (is (not (confirm/breaks? o run)) [source (:kind o) (:text run) (:message (:outcome run))])))))
      (testing "and enough are proved for this to test something"
        (println "map and set proofs checked by running them:" @counted)
        (is (< 10 (get @counted :key 0)) @counted)
        (is (< 10 (get @counted :ensure 0)) @counted)))))
