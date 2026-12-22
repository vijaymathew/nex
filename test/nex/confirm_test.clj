(ns nex.confirm-test
  "Running what Z3 suggests (nex.confirm, docs/proposals/static-contracts.md,
   step 9): a routine is run with the values Z3 found, and an obligation has
   failed only when the run breaks it at the very place it is about. The
   runs and what they break are tested with values chosen here, without Z3;
   the report, with Z3, where it is found."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nex.confirm :as confirm]
            [nex.eval :as e]
            [nex.prove :as prove]
            [nex.verify :as v]
            [nex.z3 :as z3]))

(defn- prepared
  "CODE written to a file and prepared as nex verify prepares it, with its
   runner."
  [code]
  (let [f (java.io.File/createTempFile "confirm" ".nex")]
    (try
      (spit f code)
      (let [prep (e/prepare-file (.getPath f) {:call-sites? true})]
        (assoc prep :runner (confirm/runner prep (:routines prep)) :path (.getPath f)))
      (finally (.delete f)))))

(defn- routine [prep name]
  (first (filter #(= name (:name %)) (:routines prep))))

(defn- obligations
  "The obligations of routine NAME, of KIND."
  [prep name kind]
  (let [contracts (into {} (keep (fn [r] (when (= :function (:kind r)) [(:name r) r]))) (:routines prep))]
    (filterv #(= kind (:kind %)) (:obligations (prove/obligations (routine prep name) contracts)))))

(defn- breaks
  "Which of the obligations of routine NAME of KIND running it with VALUES
   breaks: a vector of booleans, in order."
  [prep name kind values]
  (let [run (confirm/run-function (:runner prep) name values)]
    (mapv #(confirm/breaks? % run) (obligations prep name kind))))

;; ---------------------------------------------------------------------------
;; What a run breaks

(deftest a-run-breaks-the-operation-that-raises
  (let [prep (prepared "function f(a, b, c: Integer): Integer
  do
    result := a * b + c
  end

function g(a, b: Integer): Integer
  do
    result := a / b
  end
")]
    (testing "of two operations on one line (`*`, then `+`), only the one that overflows"
      (is (= [true false] (breaks prep "f" :overflow {"a" 4611686018427387904 "b" 2 "c" 0})))
      (is (= [false true] (breaks prep "f" :overflow {"a" 1 "b" 9223372036854775807 "c" 1})))
      (is (= [false false] (breaks prep "f" :overflow {"a" 2 "b" 3 "c" 4}))))
    (testing "division by zero, and MIN / -1"
      (is (= [true] (breaks prep "g" :division {"a" 5 "b" 0})))
      (is (= [true] (breaks prep "g" :division {"a" -9223372036854775808 "b" -1})))
      (is (= [false] (breaks prep "g" :division {"a" 5 "b" 2}))))))

(deftest a-run-is-placed-in-a-program-with-ambiguous-names
  (testing "the interpreter's nodes note what each receiver is used as (nex.clashes),
            and are still the ones an obligation is about"
    (let [prep (prepared "class A
  feature f(): Integer do result := 1 end
end

class B
  feature f(): Integer do result := 2 end
end

class C inherit A, B
end

function minutes(seconds: Real): Integer
  do
    result := (seconds / 60.0).round
  end
")]
      (is (= [true] (breaks prep "minutes" :conversion {"seconds" ##Inf})))
      (is (= [false] (breaks prep "minutes" :conversion {"seconds" 120.0}))))))

(deftest a-run-breaks-a-clause
  (let [prep (prepared "function f(n: Integer): Integer
  require
    small: n >= 0 and n < 100
  do
    result := n * 2
    assert below: result < 150
  ensure
    exact: result = n + n
    odd: result /= 10
  end

function helper(n: Integer): Integer
  do
    result := n
  ensure
    odd: result /= 10
  end

function calls_helper(n: Integer): Integer
  do
    result := helper(n)
  ensure
    any: result = n
  end
")]
    (testing "an assert"
      (is (= [true] (breaks prep "f" :assert {"n" 80})))
      (is (= [false] (breaks prep "f" :assert {"n" 10}))))
    (testing "the clause of the postcondition that does not hold, not another"
      (is (= [false true] (breaks prep "f" :ensure {"n" 5})))
      (is (= [false false] (breaks prep "f" :ensure {"n" 6}))))
    (testing "a precondition the values do not meet is no failure"
      (is (= [false] (breaks prep "f" :assert {"n" 1000})))
      (is (= :invalid (:status (:outcome (confirm/run-function (:runner prep) "f" {"n" 1000}))))))
    (testing "a callee's postcondition, though it reads the same, is not the routine's"
      (is (= [false] (breaks prep "calls_helper" :ensure {"n" 10}))))))

(deftest a-run-breaks-a-loop
  (let [prep (prepared "function entry(n: Integer): Integer
  do
    from
      let i := n
    invariant
      not_negative: i >= 0
    until
      i <= 0
    do
      i := i - 2
    end
  end

function bound(n: Integer): Integer
  do
    from
      let i := 0
    invariant
      counted: i >= 0 and i <= 1
    variant
      n - i
    until
      i = 1
    do
      i := i + 1
    end
  end

function stuck(n: Integer): Integer
  require
    small: n >= 0 and n < 10
  do
    from
      let i := 0
    variant
      10 - i
    until
      i >= n
    do
      if i /= 3 then
        i := i + 1
      end
    end
  end
")]
    (testing "an invariant that fails where the loop starts, not after a pass"
      (is (= [true] (breaks prep "entry" :invariant-entry {"n" -1})))
      (is (= [false] (breaks prep "entry" :invariant-kept {"n" -1}))))
    (testing "an invariant that fails after a pass, not where the loop starts"
      (is (= [false] (breaks prep "entry" :invariant-entry {"n" 3})))
      (is (= [true] (breaks prep "entry" :invariant-kept {"n" 3})))
      (is (= [false] (breaks prep "entry" :invariant-kept {"n" 4}))))
    (testing "a variant that is negative, and one that does not decrease"
      (is (= [true] (breaks prep "bound" :variant-bound {"n" -1})))
      (is (= [false] (breaks prep "bound" :variant-decreases {"n" -1})))
      (is (= [false] (breaks prep "bound" :variant-bound {"n" 3})))
      (is (= [true] (breaks prep "stuck" :variant-decreases {"n" 5})))
      (is (= [false] (breaks prep "stuck" :variant-bound {"n" 5})))
      (is (= [false] (breaks prep "stuck" :variant-decreases {"n" 2}))))))

(deftest a-run-breaks-the-loop-it-is-about
  (let [prep (prepared "function two(n: Integer): Integer
  require
    small: n >= 0 and n < 10
  do
    from
      let i := 0
    variant
      10 - i
    until
      i >= 3
    do
      i := i + 1
    end
    from
      let j := 0
    variant
      10 - j
    until
      j >= n
    do
      if j /= 2 then
        j := j + 1
      end
    end
  end
")]
    (testing "the second loop's variant, not the first's"
      (is (= [false true] (breaks prep "two" :variant-decreases {"n" 5}))))))

(deftest a-failure-a-rescue-caught-is-not-the-one
  (let [prep (prepared "function guarded(a: Integer): Integer
  do
    result := a * a
  rescue
    result := 0
  end

function f(a, b: Integer): Integer
  do
    result := guarded(a) + a / b
  end
")]
    (testing "an overflow caught on the way, then a division by zero"
      (is (= [true] (breaks prep "f" :division {"a" 4294967296 "b" 0}))))))

(deftest a-run-breaks-a-call
  (let [prep (prepared "function percent(part, whole: Integer): Integer
  require
    whole_positive: whole > 0
  do
    result := part * 100 / whole
  end

function share(a, b: Integer): Integer
  require
    ordered: a <= b and b < 1000 and a > -1000
  do
    result := percent(a, b - a) + percent(b, b - a + 1)
  end
")
        [first-call second-call] (sort-by :column (filter #(= "percent" (:callee %)) (:call-sites prep)))
        clause (fn [site] (assoc site :condition (:condition (first (:assertions site)))))
        run (confirm/run-function (:runner prep) "share" {"a" 3 "b" 3})]
    (testing "the call whose precondition the run breaks, not another of the same routine"
      (is (= [:function "share"] (:caller first-call)))
      (is (confirm/breaks-call? (clause first-call) run))
      (is (not (confirm/breaks-call? (clause second-call) run))))
    (testing "a run that meets it"
      (is (not (confirm/breaks-call? (clause first-call)
                                     (confirm/run-function (:runner prep) "share" {"a" 1 "b" 3})))))))

(deftest what-is-not-run
  (let [prep (prepared "function waits(n: Integer): Integer
  do
    sleep(0)
    result := n + 1
  end

function by_name(r: Any): Integer
  do
    result := 1
  end

function loops(n: Integer): Integer
  do
    from
      let i := 0
    until
      i = n
    do
      i := i + 1
    end
  end
")
        runner (:runner prep)]
    (testing "a function that may reach outside the program"
      (is (= "waits is not run, since it calls sleep" (:skipped (confirm/run-function runner "waits" {"n" 1})))))
    (testing "a parameter of a type nex verify does not run"
      (is (:skipped (confirm/run-function runner "by_name" {}))))
    (testing "a run that does not finish is stopped"
      (let [run (confirm/run-function runner "loops" {"n" -1})]
        (is (= :hang (:kind (:outcome run))))
        (is (= :hang (:result (confirm/summary run false))))))
    (testing "a run asked twice runs once"
      (let [before (count @(:runs runner))]
        (confirm/run-function runner "loops" {"n" 3})
        (confirm/run-function runner "loops" {"n" 3})
        (is (= (inc before) (count @(:runs runner))))))))

(deftest what-a-run-did
  (let [prep (prepared "function f(n: Integer): Integer
  require
    small: n < 10
  do
    if n = 5 then
      raise \"five\"
    end
    result := n
  end
")
        run #(confirm/run-function (:runner prep) "f" {"n" %})]
    (is (= {:text "f(1)" :result :ok} (confirm/summary (run 1) false)))
    (is (= {:text "f(1)" :result :failed} (confirm/summary (run 1) true)))
    (is (= :invalid (:result (confirm/summary (run 20) false))))
    (is (= {:text "f(5)" :result :other :message "five"} (confirm/summary (run 5) false)))))

(deftest a-failure-is-told-as-nex-check-tells-it
  (testing "an overflow, with the hook on"
    (let [prep (prepared "function f(a: Integer): Integer do result := a * a end")
          runner (:runner prep)]
      (is (= "Arithmetic_Overflow"
             (:class (:outcome (confirm/run-function runner "f" {"a" 4294967296}))))))))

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

(defn- verified
  "nex verify's {:calls :routines} for CODE, with Z3 at PATH, and its report."
  [code path]
  (let [prep (prepared code)
        calls (v/verify-call-sites (:call-sites prep) (:purity prep) (:effects prep) path (:runner prep))
        proofs (v/prove-routines (:routines prep) path (:runner prep))]
    {:calls calls
     :routines proofs
     :report (with-out-str
               (v/print-report "f.nex" calls false)
               (v/print-routines "f.nex" proofs false))}))

(def ^:private quotient
  "function quotient(a, b: Integer): Integer
  require
    a_non_negative: a >= 0
    b_positive: b > 0
  do
    from
      let r := a
    invariant
      split: a = result * b + r
      %s
    variant
      r
    until
      r < b
    do
      r := r - b
      result := result + 1
    end
  ensure
    %s
  end
")

(def ^:private share
  "function percent(part, whole: Integer): Integer
  require
    whole_positive: whole > 0
  do
    result := part * 100 / whole
  end

function share(a, b: Integer): Integer
  require
    ordered: a <= b and b < 1000 and a > -1000
  do
    result := percent(a, b - a)
  end
")

(deftest z3-values-are-run
  (with-z3 [path]
    ;; Arithmetic in a postcondition does not overflow
    ;; (docs/proposals/unbounded-contracts.md): `(result + 1) * b` there is
    ;; no obligation, and the routine is proved.
    (testing "a postcondition's arithmetic does not overflow"
      (let [{:keys [routines report]}
            (verified (format quotient "not_negative: r >= 0" "exact: a < (result + 1) * b") path)]
        (is (every? #(= :proved (:result %)) (:obligations (first routines))))
        (is (not-any? #(= :overflow (:kind %))
                      (filter #(re-find #"result \+ 1" (str (:text %) (:source %)))
                              (:obligations (first routines)))))
        (is (str/includes? report "  proved   9"))))
    (testing "values a run does not break are a sign the invariant says too little"
      (let [{:keys [routines report]} (verified (format quotient "" "rest: a - result * b >= 0") path)]
        (is (= [[:ensure :unknown]]
               (keep #(when (not= :proved (:result %)) [(:kind %) (:result %)])
                     (:obligations (first routines)))))
        (is (re-find #"but quotient\(\d+, \d+\) does not break it: the invariant of the loop at line 6 may say too little"
                     report))))
    (testing "small values are looked for first, so that the run ends"
      ;; Z3's first values made huge, as it often gives them: the run is
      ;; then made with the small ones it finds when asked again.
      (let [check z3/check
            huge (fn [answers]
                   (mapv #(cond-> % (and (= :sat (:status %)) (contains? (:model %) "a"))
                            (assoc-in [:model "a"] 9223372036854775806))
                         answers))
            {:keys [report]}
            (with-redefs [z3/check (fn [p qs]
                                     (cond-> (check p qs)
                                       (not-any? #(str/includes? (:script %) "; small values first") qs) huge))]
              (verified (format quotient "" "rest: a - result * b >= 0") path))
            [_ a] (re-find #"quotient\((\d+), \d+\) does not break it" report)]
        (is (some? a) report)
        (is (<= (parse-long (or a "0")) 1000))))
    (testing "a call Z3 finds values for, which the run breaks"
      (let [{:keys [calls report]} (verified share path)]
        (is (= [:failed] (mapv :result calls)))
        (is (re-find #"Z3 finds it fails when a is (-?\d+), b is \1, and share\(\1, \1\) breaks it" report))
        (is (= 1 (v/exit-status calls nil false)))
        (testing ", with small values looked for first"
          ;; Z3's first values made ones the caller's precondition rules out.
          (let [check z3/check
                {:keys [calls]}
                (with-redefs [z3/check (fn [p qs]
                                         (cond->> (check p qs)
                                           (not-any? #(str/includes? (:script %) "; small values first") qs)
                                           (mapv #(cond-> % (= :sat (:status %))
                                                    (update :model assoc "a" 5000 "b" 5000)))))]
                  (verified share path))]
            (is (= [:failed] (mapv :result calls)))))))
    (testing "a method is not run"
      (let [{:keys [routines]} (verified "class Box
feature
  twice(n: Integer): Integer
    do
      result := n * 2
    end
end
" path)]
        (is (= [:unknown] (mapv :result (:obligations (first routines)))))
        (is (nil? (:run (:reason (first (:obligations (first routines)))))))))))
