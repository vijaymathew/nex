(ns nex.verify-json-test
  "`nex verify --json` (nex.verify-json, docs/proposals/verified-repair.md,
   step 1): the report as data, with an id for each obligation, and the gaps
   a proof leaves, each of which makes --strict fail."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nex.cli]
            [nex.fmt :as fmt]
            [nex.verify :as v]
            [nex.verify-json :as vj]
            [nex.z3 :as z3]))

(def ^:private z3? (delay (boolean (some-> (z3/find-z3) :path z3/version))))

(defn- report
  "CODE verified as `nex verify --json` does: its JSON, read back, with the
   exit status as :exit."
  ([code] (report code {}))
  ([code opts]
   (let [f (java.io.File/createTempFile "verify_json" ".nex")]
     (try
       (spit f code)
       (let [{:keys [json exit]} (binding [*err* (java.io.StringWriter.)]
                                   (vj/report (.getPath f) (merge {:display-path "t.nex" :nex-version "0"} opts)))]
         (assoc (json/read-str (vj/write json)) :exit exit))
       (finally (.delete f))))))

(defn- routine [r id] (first (filter #(= id (get % "id")) (get r "routines"))))
(defn- all-obligations [r] (mapcat #(get % "obligations") (get r "routines")))
(defn- obligation [r id] (first (filter #(= id (get % "id")) (all-obligations r))))
(defn- ids [r]
  (concat (map #(get % "id") (get r "routines"))
          (map #(get % "id") (all-obligations r))
          (map #(get % "id") (get r "calls"))
          (mapcat #(map (fn [c] (get c "id")) (get % "clauses")) (get r "calls"))))
(defn- gap-kinds [r] (vec (mapcat #(map (fn [g] (get g "kind")) (get % "gaps")) (get r "routines"))))

(defmacro ^:private when-z3 [& body]
  `(if @z3? (do ~@body) (println "Z3 was not found: skipping a test that needs it")))

(def ^:private stack
  "class Stack
create
  make(capacity: Integer) do
    items := []
    max_size := capacity
    top := -1
  end
feature
  items: Array[Integer]
  max_size: Integer
  top: Integer

  peek(): Integer
  require
    not_empty: top >= 0
  do
    result := items.get(top)
  end
invariant
  valid_top: top >= -1 and top < max_size
  positive: max_size > 0
end
")

(deftest a-method-obligation
  (when-z3
   (let [r (report stack)
         o (obligation r "Stack.peek/index:items.get(top)")]
     (is (= ["nex-verify" 1 "0" "t.nex" "unknown"] (map r ["format" "version" "nex" "file" "status"])))
     (is (= "used" (get-in r ["prover" "state"])))
     (is (= 0 (:exit r)))
     (is (= 1 (:exit (report stack {:strict? true}))))
     (is (= ["index" "unknown" 17 15 nil "items.get(top)" "`items.get(top)` is within the array"]
            (map o ["kind" "result" "line" "column" "label" "source" "text"])))
     (is (= "counterexample" (get-in o ["reason" "why"])))
     (is (= #{"max_size" "top"} (set (keys (get-in o ["reason" "model"])))))
     (is (nil? (get-in o ["reason" "run"])) "a method is not run")
     (is (= "method" (get (routine r "Stack.peek") "kind")))
     (is (= "constructor" (get (routine r "Stack.make") "kind")))
     (is (= "positive" (get (obligation r "Stack.make/class-invariant:positive") "label")))
     (testing "a proved obligation is there, with no reason"
       (let [p (obligation r "Stack.peek/class-invariant:positive")]
         (is (= "proved" (get p "result")))
         (is (not (contains? p "reason"))))))))

(deftest a-run-that-breaks-it
  (when-z3
   (let [r (report "function use(x: Integer): Integer
do
  let p := x + 1
  let q := x + 1
  result := 10 / x
end
")
         o (obligation r "use/division:10 / x")]
     (is (= ["failed" 1] [(get r "status") (:exit r)]))
     (is (= {"result" "failed" "text" "use(0)"} (get-in o ["reason" "run"])))
     (is (= {"x" 0} (get-in o ["reason" "model"])))
     (testing "an Integer many readers would change is a string"
       (is (= "9223372036854775807"
              (get-in (obligation r "use/overflow:x + 1") ["reason" "model" "x"]))))
     (testing "the second of a name is numbered"
       (is (= 4 (get (obligation r "use/overflow:x + 1#2") "line")))))))

(def ^:private calls
  "function percent(part, whole: Integer): Integer
require
  whole_positive: whole > 0
do
  result := part / whole
end

function report(total, count: Integer)
do
  print(percent(total, count))
  if count > 0 then
    print(percent(total, count))
  end
end

print(percent(1, 2))
")

(deftest calls-and-clauses
  (when-z3
   (let [r (report calls)
         [a b c] (get r "calls")]
     (is (= {"proved" 2 "failed" 1 "unknown" 0} (get-in r ["summary" "calls"])))
     (is (= ["report/call:percent(total, count)" "report/call:percent(total, count)#2" "/call:percent(1, 2)"]
            (map #(get % "id") [a b c])))
     (is (= ["report" "report" nil] (map #(get % "caller") [a b c])))
     (is (= ["failed" "proved" "proved"] (map #(get % "result") [a b c])))
     (let [clause (first (get a "clauses"))]
       (is (= ["whole_positive" "whole > 0" "counterexample" "failed"]
              [(get clause "label") (get clause "source") (get-in clause ["reason" "why"])
               (get-in clause ["reason" "run" "result"])]))))))

(deftest ids-hold-no-position
  (when-z3
   (let [code (str stack "\n" calls)
         before (ids (report code))]
     (is (apply distinct? before))
     (testing "a comment, a blank line, an unrelated routine"
       (is (= before (filter (set before)
                             (ids (report (str "-- a comment\n\n" code)))) ))
       (is (= before (ids (report (str "-- a comment\n\n" code)))))
       (is (every? (set (ids (report (str "function other(n: Integer): Integer do result := n end\n" code))))
                   before)))
     (testing "nex format"
       (is (= before (ids (report (fmt/format-code code)))))))))

(deftest a-constructor-and-a-method-of-one-name
  (when-z3
   (let [r (report "class A
create
  make(n: Integer) do x := n + 1 end
feature
  x: Integer
  make(n: Integer) do x := n + 2 end
end
")]
     (when-not (= "error" (get r "status"))
       (is (apply distinct? (ids r)))))))

;; ---------------------------------------------------------------------------
;; Gaps

(def ^:private gap-programs
  {"no-variant" "function f(n: Integer): Integer
do
  from
    let i := 0
  invariant
    low: i = 0
  until
    i = 0
  do
    i := 0
  end
  result := 1
end
"
   "not-followed" "function f(n: Integer): Integer
do
  do
    print(n)
  rescue
    print(0)
  end
  result := 1
end
"
   "not-checked" "function f(n: Integer): Integer
do
  result := 1
rescue
  print(0)
end
"
   "unproved-ghost" "function f(n: Integer): Integer
do
  let ghost g := 0
  from
    let ghost i := 0
  invariant
    low: i = 0
  until
    i = 0
  do
    i := 0
  end
  result := 1
end
"
   "never-ends" "function f(n: Integer): Integer
do
  raise \"todo\"
ensure
  more: result > n
end
"
   "never-called" "function f(a, b: Integer): Integer
require
  odd: a > b and b > a
do
  result := 0
ensure
  more: result > a
end
"
   "unproved-lemma" "lemma ends(n: Integer)
do
  if n > 0 then
    ends(n)
  end
ensure
  same: n = n
end

function f(n: Integer): Integer
do
  ends(n)
  result := 1
end
"})

(deftest each-gap-fails-strict
  (when-z3
   (doseq [[kind code] gap-programs]
     (testing kind
       (let [r (report code) strict (report code {:strict? true})]
         (is (some #{kind} (gap-kinds r)) (str (get r "errors") (gap-kinds r)))
         (is (= [0 1] [(:exit r) (:exit strict)]))
         (is (every? #(= "proved" (get % "result")) (all-obligations r)) "only the gap is at fault")
         (is (= "unknown" (get r "status")))
         (is (= (count (gap-kinds r)) (get-in r ["summary" "gaps"]))))))))

(deftest a-clause-not-checked-before-a-call
  (is (= [{:kind :unchecked-clause
           :text "does not check `A.f`'s ok before its calls: nex verify does not follow a part of it"}]
         (v/routine-gaps {:unchecked-clauses [["A.f" "ok"]]})))
  (is (= 1 (v/exit-status [] [{:unchecked-clauses [["A.f" "ok"]]}] true)))
  (is (= 0 (v/exit-status [] [{:unchecked-clauses [["A.f" "ok"]]}] false))))

(deftest a-complete-proof-has-no-gap
  (when-z3
   (let [r (report "function f(n: Integer): Integer
require
  small: 0 <= n and n <= 100
do
  result := 0
  from
    let i := 0
  invariant
    counted: 0 <= i and i <= n and result = i
  variant
    n - i
  until
    i = n
  do
    result := result + 1
    i := i + 1
  end
ensure
  same: result = n
end
" {:strict? true})]
     (is (= ["proved" 0 []] [(get r "status") (:exit r) (gap-kinds r)])))))

(deftest an-unproved-loop-says-where-to-look
  (when-z3
   (let [r (report "function f(n: Integer): Integer
require
  small: 0 <= n and n <= 100
do
  result := 0
  from
    let i := 0
  invariant
    counted: 0 <= i and i <= n
  variant
    n - i
  until
    i = n
  do
    result := i
    i := i + 1
  end
ensure
  same: result = n
end
")
         why (get (obligation r "f/ensure:same") "reason")]
     (is (some #(= ["loop" 6 true] [(get % "kind") (get % "line") (get % "invariant")]) (get why "depends_on"))
         (str why)))))

;; ---------------------------------------------------------------------------
;; No Z3, errors, and the command

(defn- unreached [code] (filterv #{"never-ends" "never-called"} (gap-kinds (report code))))

(deftest what-never-ends-or-is-never-called
  (when-z3
   (testing "a loop that never stops, whatever its invariant"
     (is (= ["never-ends"] (unreached "function f(n: Integer): Integer
do
  from
    let i := 0
  invariant
    still: i = 0
  until
    i > 0
  do
    i := 0
  end
ensure
  more: result > n
end
"))))
   (testing "each branch raises; a routine with nothing to prove"
     (is (= ["never-ends"] (unreached "function f(n: Integer)
do
  if n > 0 then
    raise \"more\"
  else
    raise \"less\"
  end
end
"))))
   (testing "Reals"
     (is (= ["never-called"] (unreached "function f(x: Real): Integer
require
  odd: x > 1.0 and x < 0.0
do
  result := 0
end
"))))
   (testing "a refinement no value of the precondition meets"
     (is (= ["never-called"] (unreached "declare type Natural = Integer where n: n >= 0

function f(n: Natural): Integer
require
  below: n < 0
do
  result := n
end
"))))
   (testing "an invariant that can never hold"
     (is (= ["never-called"] (unreached "class A
create
  make() do x := 1 end
feature
  x: Integer
  get(): Integer do result := x end
invariant
  odd: x > 1 and x < 1
end
"))))))

(deftest what-ends-for-some-input-has-no-gap
  (when-z3
   (doseq [[what code]
           {"raises for some" "function f(n: Integer): Integer
do
  if n < 0 then
    raise \"negative\"
  end
  result := n
end
"
            "raises for all but one" "function f(n: Integer): Integer
do
  if n /= 7 then
    raise \"not 7\"
  end
  result := n
ensure
  seven: result = 7
end
"
            "one input allowed" "function f(n: Integer): Integer
require
  one: n > 6 and n < 8
do
  result := n
end
"
            "a loop that may make no pass" "function f(n: Integer): Integer
do
  from
    let i := 0
  invariant
    still: i = 0
  variant
    0
  until
    n > 0
  do
    raise \"stop\"
  end
end
"
            "a loop in a branch never taken" "function f(n: Integer): Integer
do
  if n > 0 and n < 0 then
    raise \"never\"
  end
end
"
            "a postcondition not met" "function f(n: Integer): Integer
do
  result := 0
ensure
  more: result > n
end
"}]
     (testing what (is (= [] (unreached code)))))))

(deftest a-loop-with-no-invariant-is-a-note-not-a-gap
  (when-z3
   (let [code "function f(n: Integer): Integer
do
  let last := 0
  across 1 |..| 3 as i do
    last := i
  end
  result := 1
end
"
         r (report code {:strict? true})]
     (is (= ["proved" 0 []] [(get r "status") (:exit r) (gap-kinds r)]))
     (let [f (java.io.File/createTempFile "verify_json" ".nex")]
       (try
         (spit f code)
         (is (str/includes? (with-out-str (v/verify-file (.getPath f) {})) "this loop has no invariant"))
         (finally (.delete f)))))))

(deftest strict-needs-z3-unless-told-otherwise
  (let [routine "function f(n: Integer): Integer do result := 1 end\n"
        exits (fn [code opts] (mapv #(:exit (report code (assoc opts :strict? %))) [false true]))]
    (testing "missing"
      (with-redefs [z3/find-z3 (fn [& _] nil)]
        (is (= [0 1] (exits routine {})))
        (is (= ["missing" "unknown"] ((juxt #(get-in % ["prover" "state"]) #(get % "status")) (report routine))))
        (is (= [0 0] (exits routine {:no-z3? true})))
        (testing "a file with no routine asks nothing of it"
          (is (= [0 0] (exits "print(1)\n" {}))))
        (testing "and the text report says why"
          (let [f (java.io.File/createTempFile "verify_json" ".nex")]
            (try
              (spit f routine)
              (is (str/includes? (with-out-str (v/verify-file (.getPath f) {}))
                                 "No routine was checked against its contract"))
              (is (not (str/includes? (with-out-str (v/verify-file (.getPath f) {:no-z3? true}))
                                      "No routine was checked")))
              (finally (.delete f)))))))
    (testing "found, and cannot be run"
      (with-redefs [z3/find-z3 (fn [& _] {:path "/no/z3" :from :env})
                    z3/version (fn [_] nil)]
        (is (= [0 1] (exits routine {})))
        (is (= [0 0] (exits routine {:no-z3? true})))))))

(deftest without-z3
  (let [r (report calls {:no-z3? true})]
    (is (= "off" (get-in r ["prover" "state"])))
    (is (= "unknown" (get r "status")) "no routine was checked")
    (is (= [] (get r "routines")))))

(deftest a-file-with-errors
  (testing "syntax"
    (let [r (report "function f(\n")]
      (is (= ["error" 2] [(get r "status") (:exit r)]))
      (is (every? #(and (integer? (get % "line")) (seq (get % "message"))) (get r "errors")))
      (is (seq (get r "errors")))))
  (testing "types"
    (let [r (report "let a: Integer := 1\nlet b: Integer := \"x\"\n")]
      (is (= [2 "error"] [(:exit r) (get r "status")]))
      (is (= [2] (map #(get % "line") (get r "errors"))))))
  (testing "no such file"
    (let [{:keys [json exit]} (vj/report "/no/such.nex" {:display-path "such.nex"})]
      (is (= 2 exit))
      (is (= "no such file: such.nex" (get (first (get json "errors")) "message"))))))

(deftest fields-keep-their-order
  (let [json (:json (vj/report "/no/such.nex" {}))]
    (is (= ["format" "version" "nex" "file" "status" "errors"] (keys json))))
  (when-z3
   (let [f (java.io.File/createTempFile "verify_json" ".nex")]
     (try
       (spit f stack)
       (let [{:keys [json]} (vj/report (.getPath f) {})]
         (is (= ["format" "version" "nex" "file" "status" "prover" "summary" "calls" "routines"]
                (keys json)))
         (is (= ["id" "kind" "class" "name" "line" "status" "obligations" "gaps" "assumes"]
                (keys (first (get json "routines"))))))
       (finally (.delete f))))))

(deftest values
  (let [value @#'vj/json-value]
    (is (= [1 "9007199254740992" "-9007199254740992" "NaN" "Infinity" 1.5 "a" nil true [1 "9007199254740992"]]
           (map value [1 9007199254740992 -9007199254740992 Double/NaN Double/POSITIVE_INFINITY 1.5 "a" nil true
                       [1 9007199254740992]]))))
  (testing "nil, arrays, and one object under two names"
    (let [model {"p = nil" true "q = nil" false "p == q" false "b == c" true
                 "xs" 1 "xs#length" 1 "xs#0" 7 "ys" 2 "ys#length" 5000}]
      (is (= {"p" nil "xs" [7] "ys" {"length" 5000}} (#'vj/values-object model)))
      (is (= [["b" "c"]] (#'vj/same-objects model))))))

(deftest numbered-ids
  (is (= ["a" "a#2" "b" "a#3"] (#'vj/number-ids ["a" "a" "b" "a"])))
  (testing "never a name taken already"
    (is (apply distinct? (#'vj/number-ids ["a" "a#2" "a" "a#2"])))))

(deftest the-text-report-names-an-unchecked-routine
  (when-z3
   (let [f (java.io.File/createTempFile "verify_json" ".nex")]
     (try
       (spit f (get gap-programs "not-checked"))
       (let [out (with-out-str (v/verify-file (.getPath f) {}))]
         (is (str/includes? out "nex verify does not follow a routine with a rescue yet")))
       (finally (.delete f))))))
