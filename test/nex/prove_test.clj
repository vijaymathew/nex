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
  (testing "each operation that may raise, and each clause of the postcondition"
    (is (= [:overflow :division :overflow :ensure]
           (kinds "function f(a, b: Integer): Integer
  require
    positive: b > 0
  do
    result := (a + 1) / b
  ensure
    small: result <= a + 1 or a = 9223372036854775807
  end" "f"))
        "a postcondition that overflows raises too, though result is right"))
  (testing "an assert"
    (is (= [:assert] (kinds "function f(a: Integer) do assert a = a end" "f"))))
  (testing "a negative literal is no operation"
    (is (= [] (kinds "function f(): Integer do result := -(5) end" "f")))))

(deftest the-precondition-does-not-raise-for-the-routine
  ;; A precondition that overflows means the routine never ran.
  (is (= [] (kinds "function f(a: Integer) require big: a + 1 > 0 do end" "f"))))

(deftest what-is-not-followed
  (testing "a loop: what it assigns is forgotten, and it is reported"
    (let [{:keys [unfollowed]} (obligations-of "function f(n: Integer): Integer
  do
    from
      let i := 0
    until i >= n do
      i := i + 1
      result := result + 2
    end
  end" "f")]
      (is (= 1 (count unfollowed)))
      (is (= ["result"] (:forgotten (first unfollowed))))))
  (testing "a routine with a rescue is not proved"
    (is (not (prove/in-scope? (first (routines "function f(a: Integer): Integer do result := a rescue retry end"))))))
  (testing "nor one with a parameter of a type not followed"
    (is (not (prove/in-scope? (first (routines "function f(r: Real): Real do result := r end"))))))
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
      (is (= [[:overflow :proved] [:ensure :proved]]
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
      (is (= [[:overflow :proved] [:ensure :proved]]
             (proved "function f(): Integer do result := -(5) ensure negative: result = 0 - 5 end" "f" path))))
    (testing "a loop forgets what it assigns"
      (is (= [[:ensure :unknown]]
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
    (testing "a value nothing is known of: a field, through a method"
      (is (= [[:ensure :unknown]]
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

(defn- int-expr [depth]
  (if (zero? depth)
    int-leaf
    (let [sub (int-expr (dec depth))]
      (gen/frequency [[2 int-leaf]
                      [4 (gen/let [op (gen/elements ["+" "-" "*" "/" "%"]) l sub r sub]
                           (str "(" l " " op " " r ")"))]
                      ;; `(- e)`: `--` would start a comment
                      [1 (gen/fmap #(str "(- " % ")") sub)]]))))

(defn- condition [depth]
  (let [ints (int-expr 1)
        compare (gen/let [op (gen/elements ["=" "/=" "<" "<=" ">" ">="]) l ints r ints]
                  (str "(" l " " op " " r ")"))]
    (if (zero? depth)
      compare
      (let [sub (condition (dec depth))]
        (gen/frequency [[3 compare]
                        [2 (gen/let [op (gen/elements ["and" "or" "implies"]) l sub r sub]
                             (str "(" l " " op " " r ")"))]
                        [1 (gen/fmap #(str "(not " % ")") sub)]])))))

(defn- statements [depth]
  (let [assign (gen/let [target (gen/elements ["x" "result"]) e (int-expr 2)]
                 (str target " := " e))]
    (gen/fmap #(str/join "\n" %)
              (gen/vector
               (if (zero? depth)
                 assign
                 (gen/frequency
                  [[4 assign]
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
    (let [cases (gen/sample routine-gen 120)
          counted (atom {:ensure 0 :safe 0})]
      (doseq [{:keys [ranges source]} cases
              :let [r (tc/type-check (p/ast source) {:call-sites? true})]
              :when (:success r)]
        (let [proof (first (v/prove-routines (:routines r) path))
              os (:obligations proof)
              safe? (every? #(= :proved (:result %)) (filter #(#{:overflow :division} (:kind %)) os))
              ensured? (every? #(= :proved (:result %)) (filter #(= :ensure (:kind %)) os))
              outcomes (run-for-each-input source ranges)]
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
        (is (< 10 (:ensure @counted)) @counted)))))
