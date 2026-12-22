(ns nex.prove-test
  "Proving routines (nex.prove, docs/proposals/static-contracts.md, step 7):
   each body is run symbolically, and its obligations (overflow, division,
   assert, ensure) asked of Z3. The tests of what Z3 proves run only where
   Z3 is found; the rest look at the obligations themselves."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [nex.interpreter :as interp]
            [nex.parser :as p]
            [nex.prove :as prove]
            [nex.typechecker :as tc]
            [nex.verify :as v]
            [nex.z3 :as z3]))

(defn- routines
  "The routines of CODE, as the type checker records them."
  [code]
  (let [r (tc/type-check (p/ast code) {:call-sites? true})]
    (is (:success r) (str (mapv tc/format-type-error (:errors r))))
    (:routines r)))

(defn- contracts [rs]
  (into {} (keep (fn [r] (when (= :function (:kind r)) [(:name r) r]))) rs))

(defn- obligations-of
  "The obligations (nex.prove/obligations) of routine NAME in CODE."
  [code name]
  (let [rs (routines code)]
    (prove/obligations (first (filter #(= name (:name %)) rs)) (contracts rs))))

(defn- kinds [code name]
  (mapv :kind (:obligations (obligations-of code name))))

;; ---------------------------------------------------------------------------
;; The obligations

(deftest what-is-asked
  ;; a postcondition's own arithmetic does not overflow
  ;; (docs/proposals/unbounded-contracts.md): `a + 1` there is no obligation
  (testing "each operation that may raise, and each clause of the postcondition"
    (is (= [:overflow :division :ensure]
           (kinds "function f(a, b: Integer): Integer
  require
    positive: b > 0
  do
    result := (a + 1) / b
  ensure
    small: result <= a + 1 or a = 9223372036854775807
  end" "f"))
        "a postcondition's arithmetic does not overflow"))
  (testing "an assert"
    (is (= [:assert] (kinds "function f(a: Integer) do assert a = a end" "f"))))
  (testing "a negative literal is no operation"
    (is (= [] (kinds "function f(): Integer do result := -(5) end" "f")))))

(deftest the-precondition-does-not-raise-for-the-routine
  ;; A precondition that overflows means the routine never ran.
  (is (= [] (kinds "function f(a: Integer) require big: a + 1 > 0 do end" "f"))))

(deftest what-is-not-followed
  (testing "a block with a rescue: what it assigns is forgotten, and it is reported"
    (let [{:keys [unfollowed]} (obligations-of "function f(n: Integer): Integer
  do
    do
      result := n
    rescue
      result := 0
    end
  end" "f")]
      (is (= 1 (count unfollowed)))
      (is (= ["result"] (:forgotten (first unfollowed))))))
  (testing "a loop is followed, and what it assigns is noted"
    (let [{:keys [unfollowed loops] :as p} (obligations-of "function f(n: Integer): Integer
  do
    from
      let i := 0
    until i >= n do
      i := i + 1
      result := result + 2
    end
  end" "f")]
      (is (empty? unfollowed))
      (is (= [{:names ["result"] :invariant? false :variant? false :ends? false :ghost? false}]
             (map #(dissoc % :node) loops))
          "a name the loop declares is gone after it")
      (is (= ["line 3: this loop has no invariant, so after it nothing is known of result but that `until` holds"
              "line 3: this loop has no variant, so nothing shows it ends"]
             (v/loop-notes p)))))
  (testing "what a loop asks"
    (is (= [:invariant-entry :overflow :variant-bound :overflow :invariant-kept :variant-decreases]
           (kinds "function f(n: Integer): Integer
  require
    small: n >= 0 and n < 100
  do
    from
      let i := 0
    invariant
      bounded: i <= n
    variant
      n - i
    until i >= n do
      i := i + 1
    end
  end" "f"))
        "the variant's own `n - i` is asked once, where a pass starts"))
  (testing "a repeat's own count of passes asks nothing"
    (is (= [] (kinds "function f(n: Integer) do repeat n do print(1) end end" "f"))))
  (testing "a repeat and an across say nothing of a variant: they cannot have one"
    (is (= ["line 1: this loop has no invariant, so after it nothing is known of result but that `until` holds"]
           (v/loop-notes (obligations-of "function f(n: Integer): Integer do repeat n do result := 1 end end" "f"))))
    (is (= ["line 1: this loop has no invariant, so after it nothing is known of result but that `until` holds"]
           (v/loop-notes (obligations-of "function f(n: Integer): Integer do across \"ab\" as c do result := 1 end end" "f")))))
  (testing "a routine with a rescue is not proved"
    (is (not (prove/in-scope? (first (routines "function f(a: Integer): Integer do result := a rescue retry end"))))))
  (testing "nor one with a parameter of a type not followed"
    (is (not (prove/in-scope? (first (routines "function f(r: Any): Any do result := r end"))))))
  (testing "a routine of an interned file is not proved here"
    (is (every? :entry? (routines "function f(a: Integer) do end")))))

;; ---------------------------------------------------------------------------
;; With Z3

(def ^:private real-z3
  (delay (when-let [{:keys [path]} (z3/find-z3)]
           (when (z3/version path) path))))

(defmacro ^:private with-z3
  [[path-sym] & body]
  `(if-let [~path-sym @real-z3]
     (do ~@body)
     (println "Z3 was not found: skipping a test that needs it")))

(defn- proved
  "{obligation-kind [results]} for routine NAME of CODE, proved by Z3 at
   PATH."
  [code name path]
  (let [proof (first (filter #(= name (:name (:routine %))) (v/prove-routines (routines code) path)))]
    (mapv (juxt :kind :result) (:obligations proof))))

(defn- reasons [code name path]
  (let [proof (first (filter #(= name (:name (:routine %))) (v/prove-routines (routines code) path)))]
    (vec (keep #(when (= :unknown (:result %)) (#'v/obligation-reason %)) (:obligations proof)))))

(def ^:private clamp
  "function clamp(x, low, high: Integer): Integer
  require
    ordered: low <= high
  do
    if x < low then
      result := low
    elseif x > high then
      result := high
    else
      result := x
    end
  ensure
    in_range: low <= result and result <= high
    same_inside: (x >= low and x <= high) implies result = x
  end
")

(deftest z3-proves-routines
  (with-z3 [path]
    (testing "branches"
      (is (= [[:ensure :proved] [:ensure :proved]] (proved clamp "clamp" path))))
    (testing "a wrong postcondition is not proved, and Z3 says when it fails"
      (is (= [[:ensure :unknown]]
             (proved "function f(x: Integer): Integer do result := x ensure bigger: result > x end" "f" path)))
      (is (str/includes? (first (reasons "function f(x: Integer): Integer do result := x ensure bigger: result > x end" "f" path))
                         "Z3 finds it fails when x is")))
    (testing "overflow"
      (is (= [[:overflow :unknown] [:division :proved]]
             (proved "function average(a, b: Integer): Integer do result := (a + b) / 2 end" "average" path)))
      (is (= ["Z3 finds it fails when n is -9223372036854775808"]
             (reasons "function f(n: Integer): Integer do result := -n end" "f" path))))
    (testing "the precondition is known"
      (is (= [[:overflow :proved]]
             (proved "function f(n: Integer): Integer require small: n >= 0 and n < 1000 do result := n * n end" "f" path))))
    (testing "a guard that raises"
      (is (= [[:overflow :proved]]
             (proved "function f(n: Integer): Integer
  do
    if n < 0 or n > 1000 then
      raise \"out of range\"
    end
    result := n * n
  end" "f" path))))
    (testing "an assert, once proved, is known after it"
      (is (= [[:assert :proved] [:overflow :proved]]
             (proved "function f(n: Integer): Integer
  require
    small: n >= 0 and n < 1000
  do
    assert n < 2000
    result := n * 2
  end" "f" path))))
    (testing "a call is judged by the callee's contract"
      (is (= [[:overflow :proved] [:ensure :proved]]
             (proved (str clamp "
function twice(x: Integer): Integer
  do
    result := clamp(x, 0, 100) * 2
  ensure
    small: result <= 200
  end") "twice" path))))
    (testing "a recursive call too: what it ensures if it returns"
      (is (= [[:overflow :proved] [:overflow :proved] [:ensure :proved]]
             (proved "function down(n: Integer): Integer
  require
    not_negative: n >= 0
  do
    if n > 0 then
      result := down(n - 1) + 1
    end
  ensure
    same: result = n
  end" "down" path))))
    (testing "strings, whose length is at most a Java string's"
      (is (= [[:ensure :proved]]
             (proved "function greet(name: String): String
  require
    named: name /= \"\"
  do
    result := \"Hello, \" + name
  ensure
    longer: result.length > name.length + 6
  end" "greet" path))))
    (testing "the right side of `or` runs where the left is false"
      (is (= ["Z3 finds it fails when x is 0"]
             (reasons "function f(x: Integer): Boolean do result := x /= 0 or 10 / x > 1 end" "f" path))))
    (testing "an elseif runs only where the tests before it are false"
      (is (= [[:ensure :unknown]]
             (proved "function f(x: Integer): Integer
  do
    if x > 10 then
      result := 100
    elseif x > 0 then
      result := x
    else
      result := 0
    end
  ensure
    small: result < 50
  end" "f" path)))
      (is (= [[:ensure :proved]]
             (proved "function f(x: Integer): Integer
  do
    if x > 10 then
      result := 10
    elseif x > 0 then
      result := x
    else
      result := 0
    end
  ensure
    small: result <= 10
  end" "f" path))))
    (testing "a negative literal"
      (is (= [[:ensure :proved]]
             (proved "function f(): Integer do result := -(5) ensure negative: result = 0 - 5 end" "f" path))))
    (testing "a loop, through its invariant and variant"
      ;; the body's `left - b` and `result + 1`: the clauses' arithmetic
      ;; does not overflow
      (is (= [[:invariant-entry :proved] [:invariant-entry :proved]
              [:variant-bound :proved]
              [:overflow :proved] [:overflow :proved] [:invariant-kept :proved] [:invariant-kept :proved]
              [:variant-decreases :proved]
              [:ensure :proved]]
             (proved "function quotient(a, b: Integer): Integer
  require
    not_negative: a >= 0
    positive: b > 0
  do
    from
      let left := a
    invariant
      split: a = result * b + left
      enough: left >= 0
    variant
      left
    until
      left < b
    do
      left := left - b
      result := result + 1
    end
  ensure
    close: result * b <= a and a - result * b < b
  end" "quotient" path))
          "`left - b` needs `enough`, which a pass may assume"))
    (testing "after a loop, `until` holds"
      (is (= [[:overflow :proved] [:ensure :proved]]
             (proved "function count_up(n: Integer): Integer
  do
    let i := 0
    from
    until i >= n do
      i := i + 1
    end
    result := i
  ensure
    at_least: result >= n
  end" "count_up" path))))
    (testing "a loop may make no passes"
      (is (= [[:invariant-entry :proved] [:overflow :proved] [:invariant-kept :proved] [:ensure :unknown]]
             (proved "function f(n: Integer): Integer
  do
    let i := 0
    from
    invariant
      not_negative: i >= 0
    until i >= n do
      i := i + 1
    end
    result := i
  ensure
    some: result >= 1
  end" "f" path))))
    (testing "a variant need not decrease on the last pass"
      (is (= [[:invariant-entry :proved] [:overflow :proved] [:variant-bound :proved]
              [:overflow :proved] [:invariant-kept :proved] [:variant-decreases :proved]]
             (proved "function f() do
    from
      let i := 0
    invariant
      not_negative: i >= 0
    variant
      when i >= 3 then 50 else 3 - i end
    until i >= 3 do
      i := i + 1
    end
  end" "f" path))))
    (testing "why an obligation in a loop is not proved"
      (let [[why] (reasons "function f(n: Integer): Integer
  require
    small: n >= 0 and n <= 10
  do
    from
      let i := 0
    invariant
      not_negative: result >= 0
    until i >= n do
      i := i + 1
      result := result + i
    end
  end" "f" path)]
        (is (re-find #"^Z3 finds it fails when n is -?\d+; where a pass starts, i is -?\d+, result is \d+, unless the invariant of the loop at line 5 says too little$" why)
            "with the state a pass starts in, which the invariant allows"))
      (is (= ["it depends on `i` after some passes of the loop at line 1, which has no invariant: add one that says what each pass keeps true"]
             (reasons "function f(n: Integer): Integer do from let i := 0 until i = n do i := i + 1 end end" "f" path)))
      (let [[why] (reasons "function f(n: Integer): Integer
  require
    small: n >= 0 and n <= 10
  do
    let i := 0
    repeat n
    invariant
      bounded: i <= n
    do
      i := i + 1
    end
  end" "f" path)]
        (is (str/includes? why "the count of passes is")
            "repeat's own count, which the invariant cannot name")))
    (testing "after a loop with no invariant, only `until` is known"
      (is (= [[:overflow :proved] [:ensure :unknown]]
             (proved "function f(n: Integer): Integer
  do
    from
      let i := 0
    until i >= n do
      i := i + 1
      result := 5
    end
  ensure
    zero: result = 0
  end" "f" path))))
    (testing "a call's contract holds only where the call runs"
      (is (= [[:ensure :unknown]]
             (proved "function positive(n: Integer): Boolean
  require
    big: n > 0
  do
    result := true
  end

function f(n: Integer): Integer
  do
    if n = 0 or positive(n) then
      result := 1
    end
  ensure
    positive_always: n > 0
  end" "f" path))
          "for n = 0 the call does not run")
      (is (= [[:ensure :proved]]
             (proved "function positive(n: Integer): Boolean
  require
    big: n > 0
  do
    result := true
  end

function f(n: Integer): Integer
  do
    if positive(n) then
      result := 1
    end
  ensure
    positive_here: n > 0
  end" "f" path))
          "where the call ran, its precondition held"))
    (testing "a field, read by a method of its class (step 11.2)"
      (is (= [[:ensure :proved]]
             (proved "class Box
  create
    make(v: Integer) do value := v end
  feature
    value: Integer
    get(): Integer do result := value ensure same: result = value end
end" "get" path))))))

;; ---------------------------------------------------------------------------
;; Each proof checked by running the routine
;;
;; Routines are made at random, each for inputs in small ranges, and run
;; with the interpreter for every one. Where Z3 proves each operation
;; raises nothing, none may raise but by `raise`; where it proves the
;; postcondition, it must hold for each.

(def ^:private int-leaf
  (gen/elements ["a" "b" "x" "result" "0" "1" "2" "-1" "-2" "9223372036854775807"]))

(def ^:private loop-leaf
  "In a loop's invariant and variant, its count of passes `k` too."
  (gen/one-of [int-leaf (gen/return "k")]))

(defn- int-expr
  ([depth] (int-expr depth int-leaf))
  ([depth leaf]
  (if (zero? depth)
    leaf
    (let [sub (int-expr (dec depth) leaf)]
      (gen/frequency [[2 leaf]
                      [4 (gen/let [op (gen/elements ["+" "-" "*" "/" "%"]) l sub r sub]
                           (str "(" l " " op " " r ")"))]
                      ;; `(- e)`: `--` would start a comment
                      [1 (gen/fmap #(str "(- " % ")") sub)]])))))

(defn- condition
  ([depth] (condition depth int-leaf))
  ([depth leaf]
  (let [ints (int-expr 1 leaf)
        compare (gen/let [op (gen/elements ["=" "/=" "<" "<=" ">" ">="]) l ints r ints]
                  (str "(" l " " op " " r ")"))]
    (if (zero? depth)
      compare
      (let [sub (condition (dec depth) leaf)]
        (gen/frequency [[3 compare]
                        [2 (gen/let [op (gen/elements ["and" "or" "implies"]) l sub r sub]
                             (str "(" l " " op " " r ")"))]
                        [1 (gen/fmap #(str "(not " % ")") sub)]]))))))

(defn- a-loop
  "A loop of at most 3 passes, counted in `k`, with BODY, and an invariant
   and a variant made at random. A body that never assigns `k` cannot keep
   it from ending."
  [body]
  (gen/let [invariant (gen/one-of [(condition 1 loop-leaf)
                                   (gen/return "k >= 0 and k <= 3")
                                   (gen/let [c (condition 0 loop-leaf)] (str "k <= 3 and " c))])
            variant (gen/one-of [(int-expr 1 loop-leaf) (gen/return "3 - k")])
            stop (gen/one-of [(gen/return "k >= 3") (gen/let [c (condition 0 loop-leaf)] (str "k >= 3 or " c))])
            body body]
    (str "from\nlet k := 0\ninvariant\ni: " invariant "\nvariant\n" variant
         "\nuntil " stop " do\n" body "\nk := k + 1\nend")))

(defn- statements [depth]
  (let [assign (gen/let [target (gen/elements ["x" "result"]) e (int-expr 2)]
                 (str target " := " e))]
    (gen/fmap #(str/join "\n" %)
              (gen/vector
               (if (zero? depth)
                 assign
                 (gen/frequency
                  [[4 assign]
                   ;; Loops only at the top, so `k` is never declared twice.
                   [(if (= 2 depth) 2 0) (a-loop (statements (dec depth)))]
                   [2 (gen/let [c (condition 1) t (statements (dec depth)) e (statements (dec depth))]
                        (str "if " c " then\n" t "\nelse\n" e "\nend"))]
                   [1 (gen/let [c (condition 1)]
                        (str "if " c " then\nraise \"stop\"\nend"))]]))
               1 3))))

(def ^:private input-ranges [[-2 2] [0 3] [9223372036854775805 9223372036854775807]])

(def ^:private routine-gen
  (gen/let [[alo ahi] (gen/elements input-ranges)
            [blo bhi] (gen/elements input-ranges)
            body (statements 2)
            ensure (gen/one-of [(condition 1)
                                (gen/let [e (int-expr 1)] (str "result = " e))
                                (gen/return "result >= -9223372036854775807 or result < 0")])]
    {:ranges [[alo ahi] [blo bhi]]
     :source (str "function r(a, b: Integer): Integer
  require
    a_small: a >= " alo " and a <= " ahi "
    b_small: b >= " blo " and b <= " bhi "
  do
    let x := 0
    result := 0
" body "
  ensure
    e: " ensure "
  end
")}))

(defn- run-for-each-input
  "The lines printed running SOURCE for each input in RANGES."
  [source [[alo ahi] [blo bhi]]]
  (let [ctx (interp/make-context)]
    (interp/eval-node ctx (p/ast source))
    (vec (for [i (range alo (inc' ahi)) j (range blo (inc' bhi))]
           (try
             (with-out-str (interp/eval-node ctx (p/ast (str "print(r(" i ", " j "))"))))
             "ran"
             (catch Exception e (str "raised: " (ex-message e))))))))

(deftest z3-proofs-hold-when-run
  (with-z3 [path]
    (let [cases (map #(gen/generate routine-gen 30 %) (range 200))
          counted (atom {:ensure 0 :safe 0 :invariant 0 :variant 0})]
      (doseq [{:keys [ranges source]} cases
              :let [r (tc/type-check (p/ast source) {:call-sites? true})]
              :when (:success r)]
        (let [proof (first (v/prove-routines (:routines r) path))
              os (:obligations proof)
              safe? (every? #(= :proved (:result %)) (filter #(#{:overflow :division} (:kind %)) os))
              ensured? (every? #(= :proved (:result %)) (filter #(= :ensure (:kind %)) os))
              proved-all? (fn [kinds]
                            (let [these (filter #(kinds (:kind %)) os)]
                              (and (seq these) (every? #(= :proved (:result %)) these))))
              outcomes (run-for-each-input source ranges)]
          ;; An operation that overflows raises before any check it could
          ;; hide, so these need not wait for `safe?`.
          (when (proved-all? #{:invariant-entry :invariant-kept})
            (swap! counted update :invariant inc)
            (doseq [o outcomes]
              (is (not (re-find #"(?i)loop invariant" o)) [source o])))
          (when (proved-all? #{:variant-bound :variant-decreases})
            (swap! counted update :variant inc)
            (doseq [o outcomes]
              (is (not (re-find #"(?i)variant must" o)) [source o])))
          (when safe?
            (swap! counted update :safe inc)
            (doseq [o outcomes]
              (is (not (re-find #"(?i)overflow|division|divide" o)) [source o])))
          (when (and safe? ensured?)
            (swap! counted update :ensure inc)
            (doseq [o outcomes]
              (is (not (re-find #"(?i)postcondition" o)) [source o])))))
      (testing "and enough are proved for this to test something"
        (is (< 20 (:safe @counted)) @counted)
        (is (< 10 (:ensure @counted)) @counted)
        (is (< 5 (:invariant @counted)) @counted)
        (is (< 5 (:variant @counted)) @counted)))))
