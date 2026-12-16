(ns nex.prove-changes-test
  "What a routine may change (nex.prove, docs/proposals/static-contracts.md,
   step 11.3): each routine's summary, worked out from its body and those
   of the routines it calls, says which fields of which objects it may
   change, and whether arrays; after a call, only that is forgotten. Each
   proof of random methods is checked by running them on objects, the two
   sometimes being one. The tests of what Z3 proves run only where Z3 is
   found."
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
  (let [f (java.io.File/createTempFile "changes" ".nex")]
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
  "{\"routine\" or \"routine (Class)\" {label-or-kind result}} for SOURCE."
  [source path]
  (let [prep (prepared source)]
    (into {} (for [p (v/prove-routines (:routines prep) path (:runner prep) (:context prep))
                   :let [r (:routine p)]]
               [(if (= :method (:kind r)) (str (:name r) " (" (:class r) ")") (:name r))
                (into {} (map (fn [o] [(or (:label o) (:kind o)) (:result o)])) (:obligations p))]))))

(defn- summaries
  "{\"routine\" or \"routine (Class)\" summary} for SOURCE, field names
   shortened to `C.f`."
  [source]
  (let [prep (prepared source)
        rs (:routines prep)
        opts (assoc (v/prove-options (:context prep))
                    :routines (reduce (fn [m r]
                                        (if (#{:method :constructor} (:kind r))
                                          (assoc-in m [(:kind r) (:class r) (:name r)] r)
                                          m))
                                      {} rs)
                    :classes (or (:classes (first rs)) {}))
        ss (prove/summaries rs opts)]
    (into {} (for [r rs :when (:entry? r)]
               [(if (#{:method :constructor} (:kind r)) (str (:name r) " (" (:class r) ")") (:name r))
                (set (map (fn [e] (if (vector? e) [(prove/field-name (second e)) (nth e 2)] e))
                          (get ss [(:kind r) (:class r) (:name r)])))]))))

(def ^:private account
  "class Account
  feature
    balance: Integer
    count: Integer
    log: Array[Integer]
    keeper: ?Account
    deposit(amount: Integer)
      require
        positive: amount > 0 and amount < 1000 and balance < 1000 and balance >= 0
      do
        balance := balance + amount
      ensure
        more: balance = old balance + amount
      end
    record(x: Integer)
      do
        log.add(x)
      end
    reset
      do
        balance := 0
      end
    take_from(other: Account)
      do
        other.reset
      end
    reset_keeper
      do
        if ?keeper as k then
          k.reset
        end
      end
    reset_second(x, y: Account)
      do
        y.reset
      end
    zero_keeper
      do
        if ?keeper as k then
          k.balance := 0
        end
      end
    swap_then_reset(other: Account)
      do
        other := this
        other.reset
      end
    count_down(n: Integer)
      do
        if n > 0 then
          count := count + 1
          count_down(n - 1)
        end
      end
    shout
      do
        print(balance)
      end
  create
    make
      do
        log := []
      end
end
")

;; ---------------------------------------------------------------------------
;; Summaries

(deftest what-each-routine-may-change
  (let [s (summaries account)]
    (is (= #{["Account.balance" :this]} (get s "deposit (Account)")))
    (testing "an array's command changes arrays, not fields"
      (is (= #{:arrays} (get s "record (Account)"))))
    (testing "a call adds its callee's summary, said of the caller's objects"
      (is (= #{["Account.balance" [:param 0]]} (get s "take_from (Account)"))))
    (testing "an object held in a field is any object"
      (is (= #{["Account.balance" :any]} (get s "reset_keeper (Account)")))
      (is (= #{["Account.balance" :any]} (get s "zero_keeper (Account)"))))
    (testing "each parameter is its own"
      (is (= #{["Account.balance" [:param 1]]} (get s "reset_second (Account)"))))
    (testing "a parameter the routine assigns is any object"
      (is (= #{["Account.balance" :any]} (get s "swap_then_reset (Account)"))))
    (testing "a routine that calls itself"
      (is (= #{["Account.count" :this]} (get s "count_down (Account)"))))
    (testing "output changes nothing followed"
      (is (= #{} (get s "shout (Account)"))))
    (testing "a constructor's changes to its own object are no one else's"
      (is (= #{} (get-in (summaries (str account "
function make_one(): Account
  do
    result := create Account.make
  end
")) ["make_one"]))))))

(deftest redefinitions-are-in-the-summary
  (let [s (summaries "class Base
  feature
    a: Integer
    b: Integer
    set_b(x: Integer)
      do
        b := x
      end
    step
      do
        a := 1
      end
    run
      do
        step
      end
end

class Other inherit Base
  feature
    step
      do
        set_b(2)
      end
end
")]
    (is (= #{["Base.a" :this] ["Base.b" :this]} (get s "run (Base)"))
        "a call of `step` may run Other's")))

(deftest a-deferred-routine-may-run-any-implementation
  (let [s (summaries "deferred class Counter
feature
  bump
  deferred
end

class Ones inherit Counter
  feature
    n: Integer
    bump
      do
        n := n + 1
      end
end

class Twos inherit Counter
  feature
    m: Integer
    bump
      do
        m := m + 2
      end
end

function bump_it(c: Counter)
  do
    c.bump
  end
")]
    (is (= #{["Ones.n" [:param 0]] ["Twos.m" [:param 0]]} (get s "bump_it")))))

(deftest a-function-value-may-change-anything
  (let [s (summaries "class Box
  feature
    n: Integer
    apply(f: Function)
      do
        f()
      end
end
")]
    (is (= #{:all} (get s "apply (Box)")))))

;; ---------------------------------------------------------------------------
;; Proofs

(deftest after-a-call-only-what-it-may-change-is-forgotten
  (with-z3 [path]
    (let [p (proved (str account "
function kept_count(a: Account): Boolean
  require
    zero: a.count = 0
  do
    a.deposit(5)
    result := true
  ensure
    count_kept: a.count = 0
  end

function other_kept(a, b: Account): Boolean
  require
    apart: a != b
    five: b.balance = 5
  do
    a.reset
    result := true
  ensure
    b_kept: b.balance = 5
    a_unknown: a.balance = 0
  end

function same_may_change(a, b: Account): Boolean
  require
    five: b.balance = 5
  do
    a.reset
    result := true
  ensure
    may_fail: b.balance = 5
  end

function array_only(a: Account): Boolean
  require
    zero: a.count = 0
  do
    a.record(3)
    result := true
  ensure
    count_kept: a.count = 0
  end

function through_param(a, b: Account): Boolean
  require
    apart: a != b
    five: a.balance = 5
  do
    a.take_from(b)
    result := true
  ensure
    a_kept: a.balance = 5
  end

function second_param(a, b, c: Account): Boolean
  require
    apart: b != c
    five: b.balance = 5
  do
    a.reset_second(b, c)
    result := true
  ensure
    b_kept: b.balance = 5
  end

function second_param_changed(a, b, c: Account): Boolean
  require
    apart: b != c
    five: c.balance = 5
  do
    a.reset_second(b, c)
    result := true
  ensure
    may_fail: c.balance = 5
  end

function through_param_same(a: Account): Boolean
  require
    five: a.balance = 5
  do
    a.take_from(a)
    result := true
  ensure
    may_fail: a.balance = 5
  end

function new_one(a: Account): Boolean
  require
    five: a.balance = 5
  do
    let c := create Account.make
    c.deposit(1)
    result := true
  ensure
    a_kept: a.balance = 5
  end

function after_output(a: Account): Boolean
  require
    five: a.balance = 5
  do
    a.shout
    result := true
  ensure
    a_kept: a.balance = 5
  end

function loop_kept(a, b: Account, n: Integer): Boolean
  require
    small: n >= 0 and n < 10
    zero: b.count = 0
  do
    from
      let i := 0
    invariant
      bounded: i >= 0 and i <= n
    variant
      n - i
    until
      i = n
    do
      a.reset
      i := i + 1
    end
    result := true
  ensure
    count_kept: b.count = 0
  end

function loop_forgets(a: Account, n: Integer): Boolean
  require
    small: n >= 0 and n < 10
    five: a.balance = 5
  do
    from
      let i := 0
    invariant
      bounded: i >= 0 and i <= n
    variant
      n - i
    until
      i = n
    do
      a.reset
      i := i + 1
    end
    result := true
  ensure
    may_fail: a.balance = 5
  end

function loop_forgets_arrays(a: Account, xs: Array[Integer], n: Integer): Boolean
  require
    small: n >= 0 and n < 10
    empty: xs.length = 0
  do
    from
      let i := 0
    invariant
      bounded: i >= 0 and i <= n
    variant
      n - i
    until
      i = n
    do
      a.record(i)
      i := i + 1
    end
    result := true
  ensure
    may_fail: xs.length = 0
  end
") path)]
      (is (= :proved (get-in p ["kept_count" "count_kept"])))
      (is (= :proved (get-in p ["other_kept" "b_kept"])))
      (is (= :unknown (get-in p ["other_kept" "a_unknown"])) "reset has no postcondition")
      (is (= :unknown (get-in p ["same_may_change" "may_fail"])) "a and b may be one")
      (is (= :proved (get-in p ["array_only" "count_kept"])))
      (is (= :proved (get-in p ["through_param" "a_kept"])))
      (is (= :unknown (get-in p ["through_param_same" "may_fail"])))
      (is (= :proved (get-in p ["second_param" "b_kept"])))
      (is (= :unknown (get-in p ["second_param_changed" "may_fail"])))
      (is (= :proved (get-in p ["new_one" "a_kept"])))
      (is (= :proved (get-in p ["after_output" "a_kept"])))
      (is (= :proved (get-in p ["loop_kept" "count_kept"])))
      (is (= :unknown (get-in p ["loop_forgets" "may_fail"])))
      (is (= :unknown (get-in p ["loop_forgets_arrays" "may_fail"])) "a.log may be xs"))))

(deftest a-redefinition-may-change-more
  (with-z3 [path]
    (let [p (proved "class Base
  feature
    a: Integer
    b: Integer
    set_b(x: Integer)
      do
        b := x
      end
    step
      do
        a := 1
      end
end

class Other inherit Base
  feature
    step
      do
        set_b(2)
      end
end

function b_kept(x: Base): Boolean
  require
    zero: x.b = 0
  do
    x.step
    result := true
  ensure
    may_fail: x.b = 0
  end

function b_kept_in_base(x: Base): Boolean
  require
    zero: x.a = 0
  do
    x.step
    result := true
  ensure
    may_fail: x.a = 0
  end
" path)]
      (is (= :unknown (get-in p ["b_kept" "may_fail"])) "Other's step changes b")
      (is (= :unknown (get-in p ["b_kept_in_base" "may_fail"]))))))

;; ---------------------------------------------------------------------------
;; Random methods, checked by running them

(def ^:private cell
  "class Cell
  feature
    v: Integer
    w: Integer
    xs: Array[Integer]
    set_v(x: Integer)
      do
        v := x
      end
    set_w(x: Integer)
      do
        w := x
      end
    poke(c: Cell)
      do
        c.set_v(7)
      end
    nudge(c: Cell)
      do
        c.w := c.w + 1
      end
    grow
      do
        xs.add(1)
      end
    either(c: Cell, flag: Boolean)
      do
        if flag then
          set_w(3)
        else
          c.set_v(4)
        end
      end
")

(def ^:private obj (gen/elements ["this" "b"]))
(def ^:private small-int (gen/elements ["0" "1" "i"]))

(def ^:private statement
  (gen/one-of
   [(gen/let [o obj x small-int] (str o ".set_v(" x ")"))
    (gen/let [o obj x small-int] (str o ".set_w(" x ")"))
    (gen/let [o obj p obj] (str o ".poke(" p ")"))
    (gen/let [o obj p obj] (str "if " p ".w < 1000 then " o ".nudge(" p ") end"))
    (gen/let [o obj] (str o ".grow"))
    (gen/let [o obj p obj f (gen/elements ["true" "false" "i > 0"])] (str o ".either(" p ", " f ")"))
    (gen/let [o obj] (str "n := " o ".v"))
    (gen/let [o obj] (str "n := " o ".xs.length"))]))

(def ^:private condition
  (gen/elements ["v = old v" "w = old w" "b.v = old b.v" "b.w = old b.w"
                 "xs.length = old xs.length" "b.xs.length = old b.xs.length"
                 "v = 7" "b.v = 7" "w = 3" "result = old v"]))

(def ^:private precondition
  (gen/elements ["true" "this != b" "i > 0" "v = 0 and w = 0"]))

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
        xs := []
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
  (vec (for [x [0 1] y [0 2] i [-1 0 1] same [true false]]
         {"x" x "y" y "i" i "same" same})))

(deftest z3-proofs-across-calls-hold-when-run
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
        (println "proofs across calls checked by running them:" @counted)
        (is (< 20 (get @counted :ensure 0)) @counted)))))
