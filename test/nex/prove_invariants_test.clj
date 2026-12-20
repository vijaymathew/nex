(ns nex.prove-invariants-test
  "Constructors and class invariants in proofs (nex.prove,
   docs/proposals/static-contracts.md, step 11.4): a constructor is proved
   from its object's defaults; an object's invariant is assumed where Nex
   checks it, and an obligation where it is checked next: where a routine
   or constructor ends, and before a qualified call. Random methods'
   proofs are checked by running them, on objects that are sometimes one.
   The tests of what Z3 proves run only where Z3 is found."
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
  [source]
  (let [f (java.io.File/createTempFile "invariants" ".nex")]
    (try
      (spit f source)
      (let [prep (e/prepare-file (.getPath f) {:call-sites? true})
            runner (confirm/runner prep (:routines prep))
            ctx ((:load runner))]
        (assoc prep
               :runner (assoc runner :load (constantly ctx))
               :context (#'v/context (or (:purity prep) {}) (:effects prep))))
      (finally (.delete f)))))

(defn- key-of
  "How an obligation is named in a test: its label, its kind with its
   label for an invariant, or its kind."
  [o]
  (case (:kind o)
    (:class-invariant :call-invariant) [(:kind o) (:label o)]
    (or (:label o) (:kind o))))

(defn- proofs
  "{\"routine\", \"routine (Class)\" or \"make (new Class)\" proof} for SOURCE."
  [source path]
  (let [prep (prepared source)]
    (into {} (for [p (v/prove-routines (:routines prep) path (:runner prep) (:context prep))
                   :let [r (:routine p)]]
               [(case (:kind r)
                  :method (str (:name r) " (" (:class r) ")")
                  :constructor (str (:name r) " (new " (:class r) ")")
                  (:name r))
                p]))))

(defn- results
  [proofs]
  (into {} (for [[k p] proofs]
             [k (into {} (map (fn [o] [(key-of o) (:result o)])) (:obligations p))])))

(def ^:private account
  "class Account
  feature
    balance: Integer
    deposit(n: Integer)
      require
        pos: n > 0 and n < 1000 and balance < 1000000
      do
        balance := balance + n
      end
    careless
      do
        balance := balance - 1
      end
    peek: Integer
      do
        result := balance
      ensure
        non_negative_result: result >= 0
      end
    break_then_call
      do
        balance := -1
        this.deposit(1)
      end
  create
    make
      do
        balance := 0
      end
    starting(n: Integer)
      require
        pos: n >= 0
      do
        balance := n
      end
    wrong
      do
        balance := -5
      end
  invariant
    non_negative: balance >= 0
end
")

(deftest constructors-and-methods-keep-the-invariant
  (with-z3 [path]
    (let [r (results (proofs (str account "
function made(): Integer
  do
    let a := create Account.make
    result := a.balance
  ensure
    from_invariant: result >= 0
  end

function after_call(a: Account): Integer
  do
    a.deposit(5)
    result := a.balance
  ensure
    from_invariant: result >= 0
  end

function passed_in(a: Account): Integer
  do
    result := a.balance
  ensure
    from_invariant: result >= 0
  end
") path))]
      (testing "a constructor starts from the defaults"
        (is (= :proved (get-in r ["make (new Account)" [:class-invariant "non_negative"]])))
        (is (= :proved (get-in r ["starting (new Account)" [:class-invariant "non_negative"]])))
        (is (not= :proved (get-in r ["wrong (new Account)" [:class-invariant "non_negative"]]))))
      (testing "a method assumes the invariant and keeps it"
        (is (= :proved (get-in r ["deposit (Account)" [:class-invariant "non_negative"]])))
        (is (not= :proved (get-in r ["careless (Account)" [:class-invariant "non_negative"]])))
        (is (= :proved (get-in r ["peek (Account)" "non_negative_result"]))))
      (testing "a qualified call checks the invariant first"
        (is (not= :proved (get-in r ["break_then_call (Account)" [:call-invariant "non_negative"]]))))
      (testing "and it holds after it, after `create`, and for what is passed in"
        (is (= :proved (get-in r ["after_call" [:call-invariant "non_negative"]])))
        (is (= :proved (get-in r ["after_call" "from_invariant"])))
        (is (= :proved (get-in r ["made" "from_invariant"])))
        (is (= :proved (get-in r ["passed_in" "from_invariant"])))))))

(deftest an-unqualified-call-checks-nothing
  (with-z3 [path]
    (let [r (results (proofs "class Account
  feature
    balance: Integer
    peek: Integer
      do
        result := balance
      ensure
        non_negative_result: result >= 0
      end
    shown: Integer
      do
        balance := -1
        result := peek
        balance := 0
      end
    helper(other: Account): Integer
      do
        result := other.balance
      ensure
        other_non_negative: result >= 0
      end
    uses_helper(other: Account): Integer
      do
        result := helper(other)
      end
    look: Integer
      do
        result := balance
      ensure
        look_non_negative: result >= 0
      end
    set_balance(x: Integer)
      do
        balance := x
      end
  create
    make
      do
        balance := 0
      end
  invariant
    non_negative: balance >= 0
end

class Sub inherit Account
  feature
    look: Integer
      do
        set_balance(-1)
        result := super.look
        set_balance(0)
      end
end
" path))]
      (testing "`super.m` is unqualified"
        (is (= :unknown (get-in r ["look (Account)" "look_non_negative"]))))
      (testing "a routine called unqualified somewhere assumes no invariant of `this`"
        (is (= :unknown (get-in r ["peek (Account)" "non_negative_result"]))))
      (testing "nor of a parameter that may be `this`"
        (is (= :unknown (get-in r ["helper (Account)" "other_non_negative"]))))
      (testing "and its end is checked by no one"
        (is (nil? (get-in r ["peek (Account)" [:class-invariant "non_negative"]])))))))

(deftest a-constructor-starts-from-defaults-on-a-new-object
  (with-z3 [path]
    (let [r (results (proofs "class Counter
  feature
    hits: Integer
    flag: Boolean
    name: String
  create
    make
      do
      end
    make_from(other: Counter)
      require
        three: other.hits = 3
      do
        hits := 7
      ensure
        kept: other.hits = 3
      end
    make_old(other: Counter)
      do
        hits := 7
      ensure
        kept_old: other.hits = old other.hits
      end
  invariant
    zero_or_seven: hits = 0 or hits = 7
    off: not flag
    unnamed: name.length = 0
end
" path))]
      (is (= :proved (get-in r ["make (new Counter)" [:class-invariant "zero_or_seven"]])))
      (is (= :proved (get-in r ["make (new Counter)" [:class-invariant "off"]])))
      (is (= :proved (get-in r ["make (new Counter)" [:class-invariant "unnamed"]])))
      (is (= :proved (get-in r ["make_from (new Counter)" "kept"])))
      (is (= :proved (get-in r ["make_old (new Counter)" "kept_old"])) "the new object is not `other`"))))

(deftest what-an-invariant-calls-checks-nothing
  (with-z3 [path]
    (let [r (results (proofs "class Account
  feature
    balance: Integer
    ok: Boolean
      do
        result := balance >= 0
      ensure
        known: result
      end
  create
    make
      do
        balance := 0
      end
  invariant
    non_negative: balance >= 0
    checked: this.ok
end
" path))]
      (is (= :unknown (get-in r ["ok (Account)" "known"]))
          "ok runs while the invariant is checked, so nothing checks it on entry"))))

(deftest a-class-below-may-check-more
  (with-z3 [path]
    (let [r (results (proofs "class Account
  feature
    balance: Integer
    deposit(n: Integer)
      require
        pos: n > 0 and n < 1000 and balance < 1000000
      do
        balance := balance + n
      end
  create
    make
      do
        balance := 0
      end
    starting(n: Integer)
      require
        pos: n >= 0
      do
        balance := n
      ensure
        set: balance = n
      end
  invariant
    non_negative: balance >= 0
end

class Capped inherit Account
  feature
    capped: Boolean
  create
    make_capped
      do
        Account.make
        capped := true
      end
    make_five
      do
        Account.starting(5)
        capped := true
      end
  invariant
    small: balance < 100
end

function pay(a: Account)
  do
    a.deposit(5)
  end
" path))]
      (testing "a routine a class below runs must keep that class's invariant too"
        (is (= :proved (get-in r ["deposit (Account)" [:class-invariant "non_negative"]])))
        (is (= :unknown (get-in r ["deposit (Account)" [:class-invariant "small"]]))))
      (testing "and a qualified call checks what the object's class may check"
        (is (= :unknown (get-in r ["pay" [:call-invariant "small"]]))))
      (testing "a constructor that calls its parent's"
        (is (= :unknown (get-in r ["make_capped (new Capped)" [:class-invariant "small"]]))
            "Account.make says nothing of what it assigns")
        (is (= :proved (get-in r ["make_five (new Capped)" [:class-invariant "small"]]))
            "what the parent's constructor ensures holds after it"))
      (testing "a constructor that is also its child's parent's"
        (is (= :proved (get-in r ["make (new Account)" [:class-invariant "non_negative"]])))))))

(deftest a-clause-not-followed-is-noted-once
  (with-z3 [path]
    (let [ps (proofs "class Pen
  feature
    label: String
    count: Integer
    bump
      do
        if count < 100 then
          count := count + 1
        end
      end
  create
    make
      do
        label := \"A\"
      end
  invariant
    non_negative: label.to_upper = label
    small: count <= 100
end

function use(p: Pen)
  do
    p.bump
    p.bump
  end
" path)
          r (results ps)]
      (testing "an obligation where a routine ends"
        (is (= :unknown (get-in r ["bump (Pen)" [:class-invariant "non_negative"]]))))
      (testing "and a note, not one, before each call"
        (is (nil? (get-in r ["use" [:call-invariant "non_negative"]])))
        (is (= :proved (get-in r ["use" [:call-invariant "small"]])))
        (is (= [["Pen" "non_negative"]] (:unchecked-clauses (get ps "use"))))))))

(deftest the-report-says-what-is-assumed
  (with-z3 [path]
    (let [p (get (proofs (str account "
function passed_in(a: Account): Integer
  do
    result := a.balance
  ensure
    from_invariant: result >= 0
  end
") path) "passed_in")]
      (is (= ["a"] (:assumed-invariants p))))))

(deftest call-names-are-found
  (let [prep (prepared "class A
  feature
    x: Integer
    q: Boolean
      do
        result := x >= 0
      end
    r
      do
        s
      end
    s
      do
        x := 1
      end
    t
      do
        let f := fn () do s end
        let g := fn () do u end
        this.s
      end
    u
      do
        x := 2
      end
  invariant
    ok: q
end
")
        names (prove/call-names (:routines prep) (:classes (first (:routines prep))))]
    (is (contains? (:bare names) "s"))
    (is (contains? (:qualified names) "s") "a call in a `fn` and `this.s` are checked")
    (is (not (contains? (:bare names) "u")) "a call in a `fn` is checked")
    (is (contains? (:validating names) "q"))
    (is (not (contains? (:validating names) "s")))))

;; ---------------------------------------------------------------------------
;; Random methods, checked by running them

(def ^:private cell
  "class Cell
  feature
    v: Integer
    w: Integer
    set_v(x: Integer)
      require
        positive: x > 0
      do
        v := x
      end
    bump
      do
        if v < 1000 then
          v := v + 1
        end
      end
")

(def ^:private obj (gen/elements ["this" "b"]))

(def ^:private statement
  (gen/one-of
   [(gen/elements ["v := i" "if i > 0 then v := i end" "if v < 1000 then v := v + 1 end"
                   "v := 0" "if v <= 0 then v := 1 end" "w := v" "v := w" "n := b.v"
                   "bump" "if i > 0 then set_v(i) end"])
    (gen/let [o obj x (gen/elements ["1" "2" "i"])]
      (if (= "i" x)
        (str "if i > 0 then " o ".set_v(i) end")
        (str o ".set_v(" x ")")))
    (gen/let [o obj] (str o ".bump"))]))

(def ^:private method-gen
  (gen/let [body (gen/vector statement 1 4)]
    (str cell "
    r(b: Cell, i: Integer): Integer
      do
        let n := 0
"
         (str/join "" (map #(str "        " % "\n") body))
         "        result := n
      end
  create
    make(x: Integer)
      do
        if x > 0 then
          v := x
        else
          v := 1
        end
      end
  invariant
    positive: v > 0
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
  (vec (for [x [0 1 5] y [0 2] i [-1 0 1] same [true false]]
         {"x" x "y" y "i" i "same" same})))

(deftest z3-invariant-proofs-hold-when-run
  (with-z3 [path]
    (let [counted (atom {})]
      (doseq [source (map #(gen/generate method-gen 6 %) (range method-count))
              :let [prep (try (prepared source) (catch Exception _ nil))]
              :when prep]
        (let [os (filter #(#{:class-invariant :call-invariant} (:kind %))
                         (:obligations (first (filter #(= "r" (:name (:routine %)))
                                                      (v/prove-routines (:routines prep) path nil (:context prep))))))
              runs (mapv #(confirm/run-function (:runner prep) "w" %) inputs)]
          (is (not-any? :skipped runs) (first (keep :skipped runs)))
          (doseq [o os] (swap! counted update [(:kind o) (:result o)] (fnil inc 0)))
          ;; every invariant check r makes, or ends with, proved: none fails
          (when (and (seq os) (every? #(= :proved (:result %)) os))
            (doseq [run runs]
              (is (not= :invariant (get-in run [:outcome :kind]))
                  [source (:text run) (get-in run [:outcome :message])])))))
      (testing "and enough are proved for this to test something"
        (println "invariant proofs checked by running them:" @counted)
        (is (< 20 (get @counted [:class-invariant :proved] 0)) @counted)
        (is (< 10 (get @counted [:call-invariant :proved] 0)) @counted)))))
