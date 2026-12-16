(ns nex.prove-across-test
  "Proving `across` loops (nex.prove, docs/proposals/static-contracts.md,
   step 10d): over an array or a String whose body changes no array, the
   element is the one at the cursor's position, the loop ends where the
   collection does, and `after`'s SEEN holds the elements before it. Each
   proof of random routines is checked by running them. The tests of what Z3
   proves run only where Z3 is found."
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
  (let [f (java.io.File/createTempFile "across" ".nex")]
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

(defn- result-of [kind found] (second (first (filter #(= kind (first %)) found))))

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
    some: not xs.is_empty
  do
    result := xs.get(0)
    across xs as x after seen
    invariant
      so_far: none_above(seen, result)
    do
      if x > result then
        result := x
      end
    end
  ensure
    at_least_all: none_above(xs, result)
  end
") path)]
      (is (all-proved? (get found "largest")) (get found "largest")))))

(deftest the-loop-ends-where-the-collection-does
  (with-z3 [path]
    (let [found (proofs (str none-above "
function count(xs: Array[Integer]): Integer
  do
    across xs as x after seen
    invariant
      counted: result = seen.length
    do
      result := result + 1
    end
  ensure
    all: result = xs.length
  end

function count_a(s: String): Integer
  do
    across s as c after seen
    invariant
      at_most: result <= seen.length
      at_least: result >= 0
    do
      if c = #a then
        result := result + 1
      end
    end
  ensure
    bounded: result <= s.length
  end

function positives(xs: Array[Integer]): Integer
  do
    across xs as x after seen
    invariant
      not_more: result <= seen.length
      so_far: seen.all(fn (y: Integer): Boolean => y > 0) implies result = seen.length
    do
      if x > 0 then
        result := result + 1
      end
    end
  ensure
    all_positive: xs.all(fn (y: Integer): Boolean => y > 0) implies result = xs.length
  end

function first_kept(xs: Array[Integer]): Integer
  require
    some: not xs.is_empty
  do
    across xs as x after seen
    invariant
      first: seen.is_empty or seen.get(0) = xs.get(0)
    do
      result := x
    end
  end
") path)]
      (doseq [r ["count" "count_a" "positives" "first_kept"]]
        (is (all-proved? (get found r)) [r (get found r)])))))

(deftest what-is-not-known
  (with-z3 [path]
    (let [found (proofs "
function too_strong(xs: Array[Integer]): Integer
  do
    across xs as x after seen
    invariant
      short: seen.length < 2
    do
      result := result + 1
    end
  end

function says_too_little(xs: Array[Integer]): Integer
  do
    across xs as x
    invariant
      not_negative: result >= 0
    do
      result := result + 1
    end
  ensure
    at_most: result <= xs.length
  end

function changes_another(xs, ys: Array[Integer]): Integer
  require
    room: not ys.is_empty
  do
    across xs as x after seen
    invariant
      counted: result = seen.length
    do
      ys.set(0, x)
      result := result + 1
    end
  ensure
    all: result = xs.length
  end

function empty(xs: Array[Integer])
  do
    from
    until
      xs.is_empty
    do
      xs.remove(0)
    end
  end

function calls_a_changer(xs, ys: Array[Integer]): Integer
  do
    across xs as x after seen
    invariant
      counted: result = seen.length
    do
      empty(ys)
      result := result + 1
    end
  ensure
    all: result = xs.length
  end
" path)]
      (testing "an invariant that does not hold is confirmed broken"
        (is (= :failed (result-of :invariant-kept (get found "too_strong"))) (get found "too_strong")))
      (testing "what the invariant does not say"
        (is (= :unknown (result-of :ensure (get found "says_too_little"))) (get found "says_too_little")))
      (testing "a body that may change an array: only what the invariant says"
        (is (= :unknown (result-of :ensure (get found "changes_another"))) (get found "changes_another"))
        (is (= :unknown (result-of :ensure (get found "calls_a_changer"))) (get found "calls_a_changer"))))))

;; ---------------------------------------------------------------------------
;; Random routines, each proof checked by running them

(def ^:private int-invariant
  (gen/elements ["n = seen.length" "n <= seen.length" "n >= 0" "n >= seen.length"
                 "seen.length <= xs.length" "none_above(seen, n)" "n = 0" "seen.length < 2"
                 "seen.is_empty or seen.get(0) = xs.get(0)"
                 "seen.is_empty or seen.get(seen.length - 1) <= n"
                 "seen.all(fn (y: Integer): Boolean => y >= 0)" "seen.length <= ys.length"]))

(def ^:private int-statement
  (gen/elements [(fn [_] "n := n + 1")
                 (fn [_] "if x > n then n := x end")
                 (fn [_] "if x >= 0 then n := n + 1 end")
                 (fn [_] "n := n + x")
                 (fn [_] "if not ys.is_empty then ys.set(0, x) end")
                 (fn [_] "if not ys.is_empty then n := n + ys.get(0) end")
                 (fn [i] (str "let t" i " := [x, x]\n      n := n + t" i ".length - 2"))]))

(def ^:private int-post
  (gen/elements ["result = xs.length" "result <= xs.length" "result >= 0" "none_above(xs, result)"
                 "result = 0" "xs.is_empty or result >= xs.get(0)" "result <= ys.length"
                 "xs.all(fn (y: Integer): Boolean => y >= 0) implies result >= 0"]))

(def ^:private char-invariant
  (gen/elements ["n = seen.length" "n <= seen.length" "n >= 0" "seen.length <= s.length"
                 "seen.is_empty or seen.get(0) = s.char_at(0)" "n = 0"
                 "seen.all(fn (d: Char): Boolean => d /= #z)" "n <= 2 * seen.length"]))

(def ^:private char-statement
  (gen/elements [(fn [_] "n := n + 1")
                 (fn [_] "if c = #a then n := n + 1 end")
                 (fn [_] "if c /= #b then n := n + 2 end")]))

(def ^:private char-post
  (gen/elements ["result = s.length" "result <= s.length" "result >= 0" "result <= 2 * s.length"
                 "s.all(fn (d: Char): Boolean => d = #a) implies result = s.length"]))

(defn- routine-gen
  [coll item invariant statement post]
  (gen/let [invs (gen/vector invariant 1 3) body (gen/vector statement 1 3) posts (gen/vector post 1 2)]
    (str none-above "
function r(xs, ys: Array[Integer], s: String): Integer
  do
    let n := 0
    across " coll " as " item " after seen
    invariant
"
         (str/join "" (map-indexed #(str "      inv_" %1 ": " %2 "\n") invs))
         "    do
"
         (str/join "" (map-indexed #(str "      " (%2 %1) "\n") body))
         "    end
    result := n
  ensure
"
         (str/join "" (map-indexed #(str "    post_" %1 ": " %2 "\n") posts))
         "  end
")))

(def ^:private arrays [[] [0] [1 2] [2 -1 0]])

(defn- array-values
  [p items ref]
  (into {p ref (prove/array-value-name p nil) (count items)}
        (map-indexed (fn [i x] [(prove/array-value-name p i) x]) items)))

(def ^:private inputs
  "Every pair of arrays, a pair that is one array, and each s."
  (vec (for [xs arrays
             [ys same?] (concat (map vector arrays (repeat false)) [[xs true]])
             s ["" "ab" "a1a" "zb"]]
         (merge (array-values "xs" xs 1)
                (array-values "ys" ys (if same? 1 2))
                {"s" s}))))

(deftest z3-proofs-of-across-loops-hold-when-run
  (with-z3 [path]
    (let [counted (atom {})
          sources (concat (map #(gen/generate (routine-gen "xs" "x" int-invariant int-statement int-post) 6 %)
                               (range 50))
                          (map #(gen/generate (routine-gen "s" "c" char-invariant char-statement char-post) 6 %)
                               (range 25)))]
      (doseq [source sources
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
        (println "across proofs checked by running them:" @counted)
        (is (< 20 (get @counted :invariant-kept 0)) @counted)
        (is (< 10 (get @counted :ensure 0)) @counted)))))
