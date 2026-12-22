(ns nex.prove-inherited-test
  "A redefinition is proved against every postcondition it inherits, as Nex
   checks it, and callers may rely on them (nex.prove/as-inherited). A
   routine that comes from another parent inherits nothing from the one it
   stands in for, and Nex checks nothing of that one there, so nothing is
   assumed of it (nex.prove/replaced?). Proofs over random hierarchies are
   checked by running them. The tests of what Z3 proves run only where Z3
   is found."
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
  (let [f (java.io.File/createTempFile "inherited" ".nex")]
    (try
      (spit f source)
      (let [prep (e/prepare-file (.getPath f) {:call-sites? true})
            runner (confirm/runner prep (:routines prep))
            ctx ((:load runner))]
        (assoc prep
               :runner (assoc runner :load (constantly ctx))
               :context (#'v/context (or (:purity prep) {}) (:effects prep))))
      (finally (.delete f)))))

(defn- proofs [source path]
  (let [prep (prepared source)]
    (v/prove-routines (:routines prep) path (:runner prep) (:context prep))))

(defn- routine-name [{:keys [routine]}]
  (if (= :method (:kind routine))
    (str (:class routine) "." (:name routine))
    (:name routine)))

(defn- proved
  "{\"routine\" or \"Class.routine\" {label-or-kind result}} for SOURCE."
  [source path]
  (into {} (for [p (proofs source path)]
             [(routine-name p)
              (into {} (map (fn [o] [(or (:label o) (:kind o)) (:result o)])) (:obligations p))])))

(def ^:private base
  "class Base
  feature
    half(n: Integer): Integer
      require
        positive: n > 0
      do
        result := n / 2
      ensure
        smaller: result < n
      end
end
")

(deftest an-inherited-postcondition-is-an-obligation
  (with-z3 [path]
    (let [p (proved (str base "
class Right inherit Base
  feature
    half(n: Integer): Integer
      do
        result := n - 1
      end
end

class Wrong inherit Base
  feature
    half(m: Integer): Integer
      do
        result := m
      ensure
        same: result = m
      end
end

deferred class Shape
  feature
    area(): Integer
      deferred
      ensure
        not_negative: result >= 0
      end
end

class Hole inherit Shape
  feature
    area(): Integer
      do
        result := -1
      end
end
") path)]
      (is (= :proved (get-in p ["Right.half" "smaller"])))
      (is (= {"same" :proved "smaller" :unknown} (get p "Wrong.half"))
          "its own clause and the one it inherits, whose parameter has another name")
      (is (= {"not_negative" :unknown} (get p "Hole.area")) "from a deferred routine"))))

(deftest a-postcondition-is-inherited-through-every-class-above
  (with-z3 [path]
    (let [p (proved "class A
  feature
    f(n: Integer): Integer
      do
        result := 1
      ensure
        pos: result > 0
      end
end

class B inherit A
  feature
    f(n: Integer): Integer
      do
        result := 7
      ensure
        big: result > 5
      end
end

class Keeps inherit B
  feature
    f(k: Integer): Integer
      do
        result := super.f(k)
      end
end

class Breaks inherit B
  feature
    f(k: Integer): Integer
      do
        result := 3
      end
end

function use(b: B): Integer
  do
    result := b.f(0)
  ensure
    both: result > 5 and result > 0
  end
" path)]
      (is (= {"pos" :proved "big" :proved} (get p "B.f")))
      (is (= {"pos" :proved "big" :proved} (get p "Keeps.f")) "`super.f` keeps what it inherits too")
      (is (= {"pos" :proved "big" :unknown} (get p "Breaks.f")))
      (is (= :proved (get-in p ["use" "both"]))))))

(deftest a-caller-may-rely-on-what-a-redefinition-inherits
  (with-z3 [path]
    (let [p (proved (str base "
class Other inherit Base
  feature
    half(m: Integer): Integer
      do
        result := m - 1
      end
end

function use(o: Other): Integer
  do
    result := o.half(4)
  ensure
    small: result < 4
    exact: result = 3
    wrong: result < 3
  end
") path)]
      (is (= :proved (get-in p ["use" "small"])))
      (is (= :unknown (get-in p ["use" "wrong"]))))))

(deftest a-clause-reads-the-declaration-s-names
  (testing "a local or parameter of the redefinition is not the parent's parameter, or field, of that name"
    (with-z3 [path]
      (let [p (proved "class A
  feature
    count: Integer
    set_count(c: Integer)
      do
        count := c
      ensure
        set: count = c
      end
    f(n, m: Integer): Integer
      do
        result := n
        set_count(m)
      ensure
        same: result = n
        counted: count = m
        started: old (count = m) implies old count = count
      end
end

class Swapped inherit A
  feature
    f(m, n: Integer): Integer
      do
        result := m
        set_count(n)
      end
end

class Swapped_Wrong inherit A
  feature
    f(m, n: Integer): Integer
      do
        result := n
        set_count(m)
      end
end

class Local inherit A
  feature
    f(a, b: Integer): Integer
      do
        let n := 5
        let m := 6
        result := a
        set_count(b)
      end
end

class Local_Wrong inherit A
  feature
    f(a, b: Integer): Integer
      do
        let n := 5
        let m := 6
        result := n
        set_count(m)
      end
end

class Local_Half inherit A
  feature
    f(a, b: Integer): Integer
      do
        let m := 6
        result := a
        set_count(m)
      end
end
" path)
            clauses #(select-keys (get p %) ["same" "counted"])]
        (is (= #{:proved} (set (map #(get-in p [% "started"]) ["Swapped.f" "Local.f"]))) "`old` of one")
        (is (= {"same" :proved "counted" :proved} (clauses "Swapped.f")))
        ;; each clause is proved where those before it hold, so only the first
        ;; broken one is unknown
        (is (= :unknown (get-in p ["Swapped_Wrong.f" "same"])))
        (is (= {"same" :proved "counted" :proved} (clauses "Local.f")))
        (is (= :unknown (get-in p ["Local_Wrong.f" "same"])))
        (is (= {"same" :proved "counted" :unknown} (clauses "Local_Half.f")))))))

(deftest old-values-and-type-parameters
  (with-z3 [path]
    (let [p (proved "class Box[T]
  feature
    n: Integer
    grow(by: Integer)
      do
        n := n + by
      ensure
        by_that: n = old n + by
      end
    id(v: T): T
      do
        result := v
        grow(1)
      ensure
        grew: n = old n + 1
        same: result = v
      end
end

class Good inherit Box[Integer]
  feature
    id(w: Integer): Integer
      do
        result := w
        grow(1)
      end
end

class Bad inherit Box[Integer]
  feature
    id(w: Integer): Integer
      do
        result := w
        grow(2)
      end
end

class Bad_Result inherit Box[Integer]
  feature
    id(w: Integer): Integer
      do
        result := w - w
        grow(1)
      end
end
" path)]
      (is (= {"grew" :proved "same" :proved} (select-keys (get p "Good.id") ["grew" "same"])))
      (is (= :unknown (get-in p ["Bad.id" "grew"])))
      (is (= {"grew" :proved "same" :unknown} (select-keys (get p "Bad_Result.id") ["grew" "same"]))))))

(deftest a-private-routine-s-postcondition-is-inherited-too
  (with-z3 [path]
    (is (= {"one" :unknown}
           (get (proved "class A
  private feature
    g(n: Integer): Integer
      do
        result := 1
      ensure
        one: result = 1
      end
end

class C inherit A
  feature
    g(n: Integer): Integer
      do
        result := 2
      end
end
" path) "C.g")))))

(deftest an-operation-in-an-inherited-clause-is-checked
  (with-z3 [path]
    (let [os (->> (proofs "class A
  feature
    f(n: Integer): Integer
      require
        small: n < 10 and n > -10
      do
        result := n
      ensure
        twice: (result * 2).to_string = (n * 2).to_string
      end
end

class B inherit A
  feature
    f(m: Integer): Integer
      require
        any: true
      do
        result := m
      end
end
" path)
                  (filter #(= "B.f" (routine-name %)))
                  first :obligations)]
      (is (some #(and (= :overflow (:kind %)) (= :unknown (:result %)) (= "A" (:from %))) os)
          "B accepts more, for which the clause it inherits overflows where it is used as an Integer"))))

(def ^:private stand-in
  "class A
  feature
    f(n: Integer): Integer
      do
        result := n
      end
end

class B
  feature
    f(n: Integer): Integer
      require
        pos: n > 0
      do
        result := n - 1
      ensure
        less: result < n
      end
end

class C inherit %s
end

function use(b: B, n: Integer): Integer
  require
    pos: n > 0
  do
    result := b.f(n)
  ensure
    less: result < n
  end
")

(def ^:private stand-in-diamond
  "class A
  feature
    f(): Integer
      do
        result := 1
      end
end

class X inherit A
end

class B inherit A
  feature
    f(): Integer
      do
        result := 7
      ensure
        big: result > 5
      end
end

class C inherit %s
end

function use(b: B): Integer
  do
    result := b.f
  ensure
    big: result > 5
  end
")

(deftest a-routine-of-another-parent-promises-nothing
  (with-z3 [path]
    (testing "C's f is ambiguous: used as a B, it is B's, whichever parent comes first"
      (is (= :proved (get-in (proved (format stand-in "A, B") path) ["use" "less"])))
      (is (= :proved (get-in (proved (format stand-in "B, A") path) ["use" "less"]))))
    (testing "unless B's is deferred, when A's stands in for it"
      (let [source (fn [parents]
                     (str (str/replace (format stand-in parents)
                                       #"(?s)class B.*?end\nend"
                                       "deferred class B
  feature
    f(n: Integer): Integer
      require
        pos: n > 0
      deferred
      ensure
        less: result < n
      end
end")))]
        (is (not= :proved (get-in (proved (source "A, B") path) ["use" "less"])))))
    (testing "also where B makes one it inherits deferred"
      (is (= :unknown (get-in (proved "class A
  feature f(n: Integer): Integer do result := n end
end

class B0
  feature
    f(n: Integer): Integer
      do
        result := n - 1
      ensure
        less: result < n
      end
end

deferred class B inherit B0
  feature f(n: Integer): Integer deferred
end

class C inherit A, B
end

function use(b: B): Integer
  do
    result := b.f(5)
  ensure
    less: result < 5
  end
" path) ["use" "less"]))))
    (testing "through a class between, a first parent's inherited routine comes before a second's own"
      (is (= :unknown (get-in (proved (format stand-in-diamond "X, B") path) ["use" "big"])))
      (is (= :proved (get-in (proved (format stand-in-diamond "B, X") path) ["use" "big"]))))))

(deftest the-report-says-where-a-clause-is-from
  (with-z3 [path]
    (let [o (->> (proofs (str base "
class Wrong inherit Base
  feature
    half(m: Integer): Integer
      do
        result := m
      end
end
") path)
                 (filter #(= "Wrong.half" (routine-name %))) first :obligations first)]
      (is (= "smaller: result < m (inherited from Base)" (#'v/obligation-text o)))
      (is (= 15 (:line o)) "at the redefinition, not where the clause is written"))
    (let [o (->> (proofs (format stand-in-diamond "X, B") path)
                 (filter #(= "use" (routine-name %))) first :obligations first)]
      (is (str/includes? (str (:because o) (#'v/obligation-reason o)) "from another parent")))))

;; ---------------------------------------------------------------------------
;; Random hierarchies, checked by running them

(def ^:private value-gen
  (gen/elements ["n" "n + 1" "n - 1" "0" "1" "5" "2 * n" "-n" "f0(n)"]))

(def ^:private claim-gen
  (gen/elements ["result >= n" "result <= n" "result > 0" "result >= 0" "result = n"
                 "result /= n" "result < 6" "n > 0 implies result > 0" "result <= 2 * n or n < 0"]))

(defn- with-param
  "TEXT, written of `n`, of the parameter P."
  [text p]
  (str/replace text #"\bn\b" p))

(defn- class-gen
  "A class NAME with the parents PARENTS, which may declare `f`, its
   parameter named P."
  [name parents p]
  (gen/let [declares? (if (seq parents) (gen/frequency [[2 (gen/return true)] [1 (gen/return false)]]) (gen/return true))
            body value-gen
            super? (if (= 1 (count parents)) (gen/frequency [[1 (gen/return true)] [3 (gen/return false)]]) (gen/return false))
            claims (gen/vector claim-gen 0 2)]
    (str "class " name (when (seq parents) (str " inherit " (str/join ", " parents))) "\n"
         (when declares?
           (str "  feature\n    f(" p ": Integer): Integer\n      do\n        result := "
                (if super? (str "super.f(" p ")") (with-param (str/replace body "f0(n)" "n * 1") p)) "\n"
                (when (seq claims)
                  (str "      ensure\n"
                       (str/join (map-indexed #(str "        " (str/lower-case name) "_" %1 ": " (with-param %2 p) "\n")
                                              claims))))
                "      end\n"))
         "end\n\n")))

(def ^:private hierarchy-gen
  (gen/let [a (class-gen "A" [] "n")
            z (class-gen "Z" [] "z")
            bp (gen/elements [["A"] ["A"] []])
            b (class-gen "B" bp "k")
            x (class-gen "X" ["A"] "x")
            cp (gen/elements [["B"] ["B" "Z"] ["Z" "B"] ["X" "B"] ["B" "X"]])
            c (class-gen "C" cp "n")
            claims (gen/vector claim-gen 2 3)]
    (str a z b x c
         "function use(b: B, n: Integer): Integer\n  do\n    result := b.f(n)\n  ensure\n"
         (str/join (map-indexed #(str "    use_" %1 ": " %2 "\n") claims))
         "  end\n\n"
         "function w_b(n: Integer): Integer\n  do\n    result := use(create B, n)\n  end\n\n"
         "function w_c(n: Integer): Integer\n  do\n    result := use(create C, n)\n  end\n")))

(def ^:private hierarchy-count 80)

(deftest z3-proofs-over-hierarchies-hold-when-run
  (with-z3 [path]
    (let [counted (atom {})]
      (doseq [source (map #(gen/generate hierarchy-gen 6 %) (range hierarchy-count))
              :let [prep (try (prepared source) (catch Exception _ nil))]
              :when prep]
        (let [os (for [p (v/prove-routines (:routines prep) path nil (:context prep))
                       o (:obligations p)
                       :when (= :ensure (:kind o))]
                   (assoc o :routine (routine-name p)))
              by-label (group-by :label os)
              runs (vec (for [w ["w_b" "w_c"] n [-7 -1 0 1 2 5 9]]
                          (confirm/run-function (:runner prep) w {"n" n})))]
          (is (not-any? :skipped runs) (first (keep :skipped runs)))
          (doseq [o os :when (= :proved (:result o))]
            (swap! counted update (cond (:from o) :inherited (= "use" (:routine o)) :caller :else :own) (fnil inc 0)))
          ;; a clause proved of every routine that has it is broken by no run
          (doseq [[label os] by-label
                  :when (every? #(= :proved (:result %)) os)
                  run runs]
            (is (not (str/includes? (str (:message (:outcome run))) (str "Postcondition violation: " label)))
                [source label (:text run) (:message (:outcome run))]))))
      (testing "and enough are proved for this to test something"
        (println "proofs over hierarchies checked by running them:" @counted)
        (is (< 20 (get @counted :inherited 0)) @counted)
        (is (< 20 (get @counted :caller 0)) @counted)))))
