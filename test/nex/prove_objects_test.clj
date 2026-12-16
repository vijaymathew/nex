(ns nex.prove-objects-test
  "Proving routines over objects (nex.prove, docs/proposals/static-contracts.md,
   step 11.2): an object is a reference, nil being 0, and each field a map
   from objects to values, part of the state; a call that may change
   something forgets what every field holds. A method's call is judged by
   its contract, its precondition only where no redefinition may run in
   its place. Each proof of random methods is checked by running them on
   objects, the two sometimes being one. The tests of what Z3 proves run
   only where Z3 is found."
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
  (let [f (java.io.File/createTempFile "objects" ".nex")]
    (try
      (spit f source)
      (let [prep (e/prepare-file (.getPath f) {:call-sites? true})
            runner (confirm/runner prep (:routines prep))
            ctx ((:load runner))]
        (assoc prep
               :runner (assoc runner :load (constantly ctx))
               :context (#'v/context (or (:purity prep) {}) (:effects prep))))
      (finally (.delete f)))))

(defn- proved
  "{\"routine\" or \"routine (Class)\" {label-or-kind result}} for SOURCE:
   each obligation by its label, an `ensure`'s, or else its kind."
  [source path]
  (let [prep (prepared source)]
    (into {} (for [p (v/prove-routines (:routines prep) path (:runner prep) (:context prep))
                   :let [r (:routine p)]]
               [(if (= :method (:kind r)) (str (:name r) " (" (:class r) ")") (:name r))
                (into {} (map (fn [o] [(or (:label o) (:kind o)) (:result o)])) (:obligations p))]))))

(def ^:private account
  "class Account
  feature
    LIMIT = 100
    balance: Integer
    owner: ?Account
    deposit(amount: Integer)
      require
        positive: amount > 0
        small: amount < 1000 and balance < 1000
      do
        balance := balance + amount
      ensure
        more: balance = old balance + amount
      end
    set_balance(b: Integer)
      do
        balance := b
      ensure
        set: balance = b
      end
    set_owner(o: ?Account)
      do
        owner := o
      ensure
        set: owner == o
      end
  create
    make(b: Integer)
      do
        balance := b
      ensure
        set: balance = b
      end
end
")

;; ---------------------------------------------------------------------------
;; Fields

(deftest fields-are-read-and-written
  (with-z3 [path]
    (let [p (proved (str account "
class Use
  feature
    a: Account
    count: Integer
    reset
      do
        count := 0
      ensure
        zero: count = 0
      end
    careless
      do
        count := count + 1
      ensure
        up: count > old count
      end
  create
    make(x: Account) do a := x end
end

function attached(u: Use): Boolean
  do
    result := u.a /= nil
  ensure
    set: result
  end

function richest(a, b: Account): Account
  do
    if a.balance >= b.balance then
      result := a
    else
      result := b
    end
  ensure
    one_of_them: result == a or result == b
    largest: result.balance >= a.balance and result.balance >= b.balance
  end

function limit(): Integer
  do
    result := Account.LIMIT
  ensure
    hundred: result = 100
  end
") path)]
      (is (= :proved (get-in p ["deposit (Account)" "more"])) p)
      (is (= :proved (get-in p ["set_balance (Account)" "set"])))
      (is (= :proved (get-in p ["set_owner (Account)" "set"])))
      (is (= :proved (get-in p ["reset (Use)" "zero"])))
      (testing "a field may hold the largest Integer"
        (is (= :unknown (get-in p ["careless (Use)" :overflow])))
        (is (= :proved (get-in p ["careless (Use)" "up"])) "where it does not overflow"))
      (testing "an object field that is not `?` is not nil"
        (is (= :proved (get-in p ["attached" "set"]))))
      (is (= :proved (get-in p ["richest" "one_of_them"])))
      (is (= :proved (get-in p ["richest" "largest"])))
      (testing "a class's constant is its value"
        (is (= :proved (get-in p ["limit" "hundred"])))))))

(deftest nil-and-the-same-object
  (with-z3 [path]
    (let [p (proved (str account "
function owned(a: Account): Boolean
  do
    result := a.owner /= nil
  ensure
    same: result = (a.owner /= nil)
    not_nil: a /= nil
  end

function maybe_owned(a: Account): Boolean
  do
    result := true
  ensure
    wrong: a.owner /= nil
  end

function guarded(a: ?Account): Integer
  do
    if a /= nil then
      result := 100 / (a.balance * a.balance + 1)
    end
  ensure
    zero_for_nil: a = nil implies result = 0
  end

function apart(a, b: Account): Boolean
  do
    a.set_balance(1)
    b.set_balance(2)
    result := a.balance = 1
  ensure
    wrong: result
  end

function apart_when_not_same(a, b: Account): Boolean
  require
    different: a != b
  do
    a.set_balance(1)
    b.set_balance(2)
    result := true
  ensure
    wrong: a.balance = 1
  end

function equal_is_not_the_same(a, b: Account): Boolean
  do
    result := a = b
  ensure
    not_followed: result = (a == b)
  end
") path)]
      (is (= :proved (get-in p ["owned" "same"])))
      (testing "an attached object is not nil"
        (is (= :proved (get-in p ["owned" "not_nil"]))))
      (is (= :proved (get-in p ["guarded" "zero_for_nil"])))
      (testing "a `?` field may be nil"
        (is (= :unknown (get-in p ["maybe_owned" "wrong"]))))
      (testing "two names may be one object"
        (is (= :unknown (get-in p ["apart" "wrong"]))))
      (testing "what a call changes of one object is not forgotten of another (step 11.3)"
        (is (= :proved (get-in p ["apart_when_not_same" "wrong"]))))
      (testing "`=` on objects is their `equals`, not followed"
        (is (= :unknown (get-in p ["equal_is_not_the_same" "not_followed"])))))))

(deftest new-objects
  (with-z3 [path]
    (let [p (proved (str account "
function fresh_one(a: Account): Account
  do
    result := create Account.make(5)
  ensure
    new_one: result != a
    five: result.balance = 5
    others_kept: a.balance = old a.balance
  end
") path)]
      (is (= {"new_one" :proved "five" :proved "others_kept" :proved} (get p "fresh_one"))))))

;; ---------------------------------------------------------------------------
;; Calls of methods

(deftest methods-are-judged-by-their-contracts
  (with-z3 [path]
    (let [p (proved "class Base
  feature
    n: Integer
    level: Integer
      do
        result := 1
      ensure
        positive: result > 0
      end
    take(k: Integer)
      require
        small: k < 5
      do
        n := k
      end
    either(k: Integer)
      require
        small: k < 5
      do
      end
    wide(k: Integer)
      require
        small: k < 5
      do
      end
    same_rule(k: Integer)
      require
        small: k < 5
      do
      end
    twice(k: Integer): Integer
      require
        small: k < 100 and k > -100
      do
        result := 3 * k
      ensure
        thrice: result = 3 * k
      end
    use_twice: Integer
      do
        result := twice(1)
      ensure
        three: result = 3
      end
    via_fn(xs: Array[Integer])
      require
        zero: n = 0
      do
        let c := xs.count(fn (x: Integer): Boolean do n := 5 result := true end)
      ensure
        still_zero: n = 0
      end
end

class Flat inherit Base
  feature
    level: Integer
    wide(k: Integer)
      require
        big: k > 100
      do
      end
    either(k: Integer)
      require
        big: k > 100
      do
      ensure
        one_or_other: k < 5 or k > 100
        own_only: k > 100
      end
    same_rule(j: Integer)
      require
        small: j < 5
      do
      ensure
        below: j < 5
      end
    take(k: Integer)
      require
        any: true
      do
      ensure
        below: k < 5
      end
end

class Deeper inherit Base
  feature
    plain(k: Integer)
      require
        small: k < 5
      do
      ensure
        below: k < 5
      end
end

function twice(n: Integer): Integer
  do
    result := 2 * n
  end

function lvl(b: Base): Integer
  do
    result := b.level
  ensure
    positive: result > 0
  end

function took(b: Base, k: Integer): Boolean
  do
    b.take(k)
    result := true
  ensure
    small: k < 5
  end

function either_call(f: Flat, k: Integer): Boolean
  do
    f.wide(k)
    result := true
  ensure
    own_only: k > 100
  end

function plain_call(d: Deeper, k: Integer): Boolean
  do
    d.plain(k)
    result := true
  ensure
    small: k < 5
  end
" path)]
      (testing "in a class, a bare call is of its routine, not a free function's"
        (is (= :proved (get-in p ["use_twice (Base)" "three"]))))
      (testing "a precondition holds after the call when no redefinition may run instead"
        (is (= :proved (get-in p ["plain_call" "small"])))
        (is (= :proved (get-in p ["plain (Deeper)" "below"]))))
      (testing "but not when a redefinition, with a weaker one, may"
        (is (= :unknown (get-in p ["took" "small"]))))
      (testing "nor when the method called is a redefinition"
        (is (= :unknown (get-in p ["either_call" "own_only"]))))
      (testing "nor in the redefinition itself: what holds is what Nex checks in its place"
        (is (= :unknown (get-in p ["take (Flat)" "below"])) "k < 5 or true")
        (is (= :proved (get-in p ["either (Flat)" "one_or_other"])) "k < 5 or k > 100")
        (is (= :unknown (get-in p ["either (Flat)" "own_only"])))
        (is (= :proved (get-in p ["same_rule (Flat)" "below"])) "k < 5 or j < 5, renamed"))
      (testing "a query a subclass makes a field is judged by nothing"
        (is (= :unknown (get-in p ["lvl" "positive"]))))
      (testing "a `fn` that assigns a field changes it where it may be run"
        (is (= :unknown (get-in p ["via_fn (Base)" "still_zero"])))))))

(deftest queries-are-followed-into-their-bodies
  (with-z3 [path]
    (let [p (proved "class Pair
  feature
    a: Integer
    b: Integer
    sum: Integer
      require
        small: a < 1000 and a > -1000 and b < 1000 and b > -1000
      do
        result := a + b
      end
    larger: Integer
      do
        if a > b then
          result := a
        else
          result := b
        end
      end
    set_both(x, y: Integer)
      do
        a := x
        b := y
      ensure
        set: a = x and b = y
      end
  create
    make(x, y: Integer)
      do
        a := x
        b := y
      end
end

class Wide inherit Pair
  feature
    larger: Integer
      do
        result := 0
      end
end

function total(p: Pair): Integer
  require
    small: p.a = 1 and p.b = 2
  do
    result := p.sum
  ensure
    three: result = 3
  end

function biggest(p: Pair): Integer
  do
    result := p.larger
  ensure
    at_least_a: result >= p.a
  end

function after_change(p: Pair): Integer
  do
    p.set_both(1, 2)
    result := p.sum
  ensure
    three: result = 3
  end
" path)]
      (testing "a query that changes nothing, and that no class redefines, is followed"
        (is (= :proved (get-in p ["total" "three"])))
        (is (= :proved (get-in p ["after_change" "three"]))))
      (testing "one a subclass redefines is judged by its contract alone"
        (is (= :unknown (get-in p ["biggest" "at_least_a"])))))))

(deftest a-target-not-followed-forgets-the-field
  (with-z3 [path]
    (let [p (proved "class Slot
  feature
    v: Integer
    reset_other(s: Slot, flag: Boolean)
      require
        start: s.v = 5
      do
        if flag then
          let o: Slot := s
          o.v := 0
        else
          let o: Integer := 1
        end
      ensure
        kept: s.v = 5
      end
    reset_known(s: Slot)
      do
        s.v := 0
      ensure
        zero: s.v = 0
      end
end
" path)]
      (is (= :proved (get-in p ["reset_known (Slot)" "zero"])))
      (testing "a name with two types is not followed, and the field it assigns is forgotten"
        (is (= :unknown (get-in p ["reset_other (Slot)" "kept"])))))))

(deftest loops-forget-the-fields-they-assign
  (with-z3 [path]
    (let [p (proved (str account "
class Counter
  feature
    n: Integer
    m: Integer
    run(k: Integer)
      require
        small: k >= 0 and k < 10
        start: n = 0 and m = 0
      do
        from
          let i := 0
        invariant
          bounded: i >= 0 and i <= k and n <= i
        variant
          k - i
        until
          i = k
        do
          n := n + 1
          i := i + 1
        end
      ensure
        m_kept: m = 0
        n_unknown: n = 0
      end
end
") path)]
      (is (= :proved (get-in p ["run (Counter)" "m_kept"])))
      (is (= :unknown (get-in p ["run (Counter)" "n_unknown"]))))))

;; ---------------------------------------------------------------------------
;; What is reported

(deftest values-of-fields-are-shown
  (with-z3 [path]
    (let [prep (prepared (str account "
function both(a, b: Account): Integer
  require
    small: a.balance < 10 and b.balance < 10 and a.balance >= 0
  do
    result := 100 / a.balance
  end
"))
          p (first (filter #(= "both" (:name (:routine %)))
                           (v/prove-routines (:routines prep) path (:runner prep) (:context prep))))
          o (first (:obligations p))
          text (#'v/obligation-reason o)]
      (is (= :unknown (:result o)))
      (is (str/includes? text "a.balance is 0") text)
      (testing "a reference's own number is not shown"
        (is (not (re-find #"\ba is\b" text)) text))
      (testing "a function with objects is not run"
        (is (not (str/includes? text "both(")) text)))))

;; ---------------------------------------------------------------------------
;; Random methods, checked by running them

(def ^:private cell
  "class Cell
  feature
    v: Integer
    other: ?Cell
    set_v(x: Integer)
      do
        v := x
      ensure
        set: v = x
      end
    copy_from(c: Cell)
      do
        v := c.v
      ensure
        copied: v = c.v
      end
    doubled: Integer
      require
        small: v < 1000 and v > -1000
      do
        result := 2 * v
      ensure
        twice: result = 2 * v
      end
    link(c: ?Cell)
      do
        other := c
      ensure
        linked: other == c
      end
")

(def ^:private small-int (gen/elements ["0" "1" "2" "i" "-1"]))
(def ^:private obj (gen/elements ["this" "b"]))

(def ^:private statement
  (gen/one-of
   [(gen/let [x small-int] (str "v := " x))
    (gen/let [o obj x small-int] (str o ".set_v(" x ")"))
    (gen/let [x small-int] (str "set_v(" x ")"))
    (gen/let [o obj] (str "n := " o ".v"))
    (gen/return "v := b.v")
    (gen/let [o obj p obj] (str o ".copy_from(" p ")"))
    (gen/return "if this == b then n := 1 end")
    (gen/return "if this != b then n := 2 end")
    (gen/let [x small-int] (str "if v > " x " then b.set_v(0) end"))
    (gen/let [x small-int] (str "let c := create Cell.make(" x ")\n      c.set_v(5)\n      n := c.v"))
    (gen/let [o obj] (str "link(" o ")"))
    (gen/return "if other /= nil then n := other.v end")
    (gen/return "n := v + b.v")
    (gen/return "if v < 1000 and v > -1000 then n := doubled end")]))

(def ^:private condition
  (gen/one-of
   [(gen/elements ["v = old v" "b.v = old b.v" "v = b.v" "result = v" "result >= 0"
                   "this == b implies v = b.v" "other == b" "other = nil" "result = old v"])
    (gen/let [o obj x small-int] (str o ".v = " x))]))

(def ^:private precondition
  (gen/elements ["i > 0" "v = 0" "b.v > i" "this != b" "true" "v = b.v"]))

(def ^:private method-gen
  (gen/let [pre precondition body (gen/vector statement 1 4) posts (gen/vector condition 1 3)]
    (str cell "
    r(b: Cell, i: Integer): Integer
      require
        pre: " pre "
      do
        let n := 0
"
         (str/join "" (map #(str "        " % "\n") body))
         "        result := n
      ensure
"
         (str/join "" (map-indexed #(str "        post_" %1 ": " %2 "\n") posts))
         "      end
  create
    make(x: Integer)
      do
        v := x
      end
end

function w(x, y, i: Integer, same: Boolean): Integer
  do
    let a := create Cell.make(x)
    let b := a
    if not same then
      b := create Cell.make(y)
    end
    result := a.r(b, i)
  end
")))

(def ^:private method-count 40)

(def ^:private inputs
  (vec (for [x [0 1 5] y [0 1] i [-1 0 1 3] same [true false]]
         {"x" x "y" y "i" i "same" same})))

(deftest z3-proofs-over-objects-hold-when-run
  (with-z3 [path]
    (let [counted (atom {})]
      (doseq [source (map #(gen/generate method-gen 6 %) (range method-count))
              :let [prep (try (prepared source) (catch Exception _ nil))]
              :when prep]
        (let [os (:obligations (first (filter #(= "r" (:name (:routine %)))
                                              (v/prove-routines (:routines prep) path nil (:context prep)))))
              proved (filter #(= :proved (:result %)) os)
              runs (mapv #(confirm/run-function (:runner prep) "w" %) inputs)]
          (is (not-any? :skipped runs) (first (keep :skipped runs)))
          (doseq [o proved]
            (swap! counted update (:kind o) (fnil inc 0))
            (doseq [run runs]
              (is (not (confirm/breaks? o run)) [source (:kind o) (:text run) (:message (:outcome run))])))))
      (testing "and enough are proved for this to test something"
        (println "object proofs checked by running them:" @counted)
        (is (< 15 (get @counted :ensure 0)) @counted)))))
