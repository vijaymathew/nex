(ns nex.ghost-test
  "Ghost code (docs/proposals/static-contracts.md, Ghost code, step 12.5):
   `let ghost x := e` declares a variable a run never has. Ghost code (what
   assigns or reads one, an invariant clause or assertion that reads one, a
   call of a lemma with one) is removed from the program on both backends
   and in the REPL; the type checker keeps its values out of everything
   else. `nex verify` proves it as code that must end, raise nothing and
   change nothing, and says so of a routine that relies on ghost code that
   is not proved. The tests of what Z3 proves run only where Z3 is found."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [nex.confirm :as confirm]
            [nex.eval :as e]
            [nex.ghost :as ghost]
            [nex.parser :as p]
            [nex.repl :as repl]
            [nex.verify :as v]
            [nex.z3 :as z3]))

(defn- run-backend
  "Printed output of CODE, and the message of the error it stops with, if
   any, on one backend."
  [code interpret?]
  (let [f (java.io.File/createTempFile "ghost" ".nex")]
    (try
      (spit f code)
      (let [failure (atom nil)
            out (with-out-str
                  (try
                    (e/eval-file (.getPath f) {:interpret? interpret?})
                    (catch Exception ex (reset! failure (ex-message ex)))))]
        (is (not (str/includes? out "falling back to the tree-walking interpreter"))
            (str "compiled backend declined this program:\n" out))
        {:out (str/split-lines (str/trim-newline out)) :error @failure})
      (finally (.delete f)))))

(defn- both
  "What CODE does on the compiled backend, asserted to be what it does on
   the interpreter."
  [code]
  (let [compiled (run-backend code false)]
    (is (= (run-backend code true) compiled) "compiled and interpreted runs must agree")
    compiled))

(defn- type-errors
  "The type errors that stop CODE, as one string, or nil."
  [code]
  (let [f (java.io.File/createTempFile "ghost" ".nex")]
    (try
      (spit f code)
      (e/prepare-file (.getPath f) {})
      nil
      (catch Exception ex (str (ex-message ex) " " (pr-str (ex-data ex))))
      (finally (.delete f)))))

(def ^:private largest
  "The proposal's example: which element is the largest is ghost."
  "function largest(xs: Array[Integer]): Integer
require
  not_empty: not xs.is_empty
do
  let ghost found_at := 0
  result := xs.get(0)
  across 1 |..| xs.length - 1 as i
  invariant
    known: 0 <= found_at and found_at < xs.length and result = xs.get(found_at)
  do
    if xs.get(i) > result then
      result := xs.get(i)
      found_at := i
    end
  end
ensure
  an_element: across xs as x some x = result end
end
")

;; ---------------------------------------------------------------------------
;; The language

(deftest ghost-is-a-word-only-between-let-and-a-name
  (let [body (fn [src] (:body (first (:functions (p/ast src)))))]
    (testing "let ghost x := e and let ghost x: T := e"
      (let [[a b] (body "function f(): Integer
do
  let ghost k := 1
  let ghost m: Integer := 2
  result := 0
end
")]
        (is (= [:let "k" true nil] [(:type a) (:name a) (:ghost? a) (:var-type a)]))
        (is (= ["m" true "Integer"] [(:name b) (:ghost? b) (:var-type b)]))))
    (testing "elsewhere it is a name"
      (is (= {:out ["4"] :error nil}
             (both "let ghost := 3
function ghost_count(): Integer
do
  result := 1
end
print(ghost + ghost_count())
")))
      (let [[c l] (body "function f(): Integer
do
  ghost_count
  let k := 1
  result := k
end
")]
        (is (= :call (:type c)))
        (is (and (= :let (:type l)) (not (:ghost? l))))))
    (testing "and no other word may be there"
      (is (thrown? Exception (p/ast "function f(): Integer
do
  let spooky x := 1
  result := x
end
"))))))

(deftest a-run-never-runs-ghost-code
  (testing "a ghost assignment, a ghost if, an invariant clause and an assertion that read a ghost variable"
    (is (= {:out ["9" "6"] :error nil}
           (both (str largest "
function counted(n: Integer): Integer
do
  let ghost steps := 0
  let ghost bad := 1 / 0
  from
    let i := 0
  invariant
    sure: i >= 0
    wrong: steps < 0
  variant
    n - i
  until
    i >= n
  do
    i := i + 1
    steps := steps + 1 / 0
    if steps > 0 then
      steps := steps - 1
    end
    assert never: steps = -7
  end
  result := 2 * n
end

print(largest([3, 9, 2, 7]))
print(counted(3))
")))))
  (testing "while the program's own invariant clauses are still checked"
    (let [{:keys [error]} (both "function counted(n: Integer): Integer
do
  let ghost steps := 0
  from
    let i := 0
  invariant
    wrong: i < 0 and steps = steps
    real: i < 2
  until
    i >= n
  do
    i := i + 1
    steps := steps + 1
  end
  result := n
end

print(counted(3))
")]
      (is (str/includes? (str error) "real") error)))
  (testing "a call of a lemma with a ghost value is removed with it"
    (is (= {:out ["5"] :error nil}
           (both "lemma pos(n: Integer)
require
  positive: n > 0
do
end

function f(n: Integer): Integer
do
  let ghost k := 0 - n
  pos(k)
  result := n
end

print(f(5))
")))))

(deftest nor-does-the-repl
  (let [backend @repl/*repl-backend*]
    (try
      (doseq [b [:interpreter :compiled]]
        (reset! repl/*repl-backend* b)
        (let [ctx (repl/init-repl-context)
              out (with-out-str
                    (repl/eval-code ctx largest)
                    (repl/eval-code ctx "print(largest([4, 8, 1]) + 100)"))]
          (is (str/includes? out "108") [b out])
          (is (not (str/includes? out "Error")) [b out]))
        (let [ctx (repl/init-repl-context)
              out (with-out-str (repl/eval-code ctx "let ghost k := 1"))]
          (is (str/includes? out "ghost variable") [b out])))
      (finally (reset! repl/*repl-backend* backend)))))

(deftest ghost-values-never-reach-the-program
  (let [in-f (fn [stmts] (str "lemma pos(n: Integer)
do
end

function f(n: Integer): Integer
do
  let ghost k := n
" stmts "
  result := n
end
"))]
    (testing "the program may not read one"
      (is (str/includes? (str (type-errors (in-f "  result := k"))) "`k` is a ghost variable"))
      (is (str/includes? (str (type-errors (in-f "  let m := k + 1"))) "`k` is a ghost variable")))
    (testing "nor be under a condition that reads one"
      (is (str/includes? (str (type-errors (in-f "  if k > 0 then\n    result := 1\n  end")))
                         "under a condition that reads `k`"))
      (is (str/includes? (str (type-errors (in-f "  from\n  until\n    k > 0\n  do\n    print(1)\n  end")))
                         "under a condition that reads `k`")))
    (testing "only a lemma may be called with one"
      (is (str/includes? (str (type-errors (in-f "  print(k)"))) "only a lemma may be called with it"))
      (is (nil? (type-errors (in-f "  pos(k)")))))
    (testing "ghost code may assign ghost variables, under ghost conditions"
      (is (nil? (type-errors (in-f "  if k > 0 then\n    k := k - 1\n  end\n  across 1 |..| k as j do\n    k := k + j\n  end")))))
    (testing "but no variable of the program"
      (is (str/includes? (str (type-errors (in-f "  if k > 0 then\n    result := 1\n    k := 0\n  end")))
                         "under a condition that reads `k`")))
    (testing "a ghost variable is declared only in a routine's body"
      (is (str/includes? (str (type-errors "let ghost k := 1\nprint(1)\n")) "belongs in a routine"))
      (is (str/includes? (str (type-errors (in-f "  let g := fn (x: Integer): Integer do\n    let ghost h := x\n    result := x\n  end")))
                         "anonymous function"))
      (is (str/includes? (str (type-errors (in-f "  case n of\n    1 then let ghost h := 1\n  else\n    result := 2\n  end")))
                         "cannot be in a `case`")))
    (testing "a lemma's body is ghost whole"
      (is (nil? (type-errors "lemma l(n: Integer)
do
  let ghost k := n
  if k > 0 then
    l(k - 1)
  end
end
"))))))

(deftest mark-and-strip
  (let [body (:body (first (:functions (p/ast largest))))
        marked (ghost/mark body)
        stripped (ghost/strip marked)
        texts (fn [x] (set (keep #(when (map? %) (or (:name %) (:target %) (:label %)))
                                 (tree-seq coll? seq x))))]
    (is (contains? (texts body) "found_at"))
    (is (not (contains? (texts stripped) "found_at")))
    (is (not (contains? (texts stripped) "known")) "the clause that reads it")
    (testing "and a routine with no ghost variable is left as it is, the same node"
      (let [f (first (:functions (p/ast "function f(n: Integer): Integer\ndo\n  result := n\nend\n")))]
        (is (identical? f (ghost/runnable f)))))))

;; ---------------------------------------------------------------------------
;; nex verify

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
  (let [f (java.io.File/createTempFile "ghost" ".nex")]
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
  "{routine-name proof} for SOURCE, its functions run with what Z3 finds."
  [source path]
  (let [prep (prepared source)]
    (into {} (for [p (v/prove-routines (:routines prep) path (:runner prep) (:context prep))]
               [(:name (:routine p)) p]))))

(defn- results [p] (mapv (juxt :kind :result :ghost?) (:obligations p)))

(defn- all-proved? [p] (and (seq (:obligations p)) (every? #(= :proved (:result %)) (:obligations p))))

(deftest a-ghost-variable-proves-what-the-program-cannot-say
  (with-z3 [path]
    (let [p (get (proofs largest path) "largest")]
      (is (all-proved? p) (results p))
      (is (some :ghost? (:obligations p)) "the invariant that reads found_at is ghost")
      (is (nil? (:ghost-unproved p))))))

(deftest ghost-code-must-end-raise-nothing-and-change-nothing
  (with-z3 [path]
    (let [found (proofs "function popped(xs: Array[Integer]): Integer
require
  some: xs.length > 0
do
  result := xs.get(xs.length - 1)
  xs.remove(xs.length - 1)
end

function raising(xs: Array[Integer]): Integer
do
  let ghost k := xs.get(99)
  result := 1
end

function looping(n: Integer): Integer
do
  let ghost i := 0
  from
  until
    i > n
  do
    i := i + 1
  end
  result := 1
end

function changing(xs: Array[Integer]): Integer
require
  some: xs.length > 0
do
  let ghost k := popped(xs)
  result := xs.length
end

function fine(n: Integer): Integer
require
  small: 0 <= n and n <= 100
do
  let ghost k := 0
  from
  invariant
    counted: 0 <= k and k <= n
  variant
    n - k
  until
    k = n
  do
    k := k + 1
  end
  across 1 |..| n as i
  invariant
    still: k = n
  do
    k := k - 1 + 1
  end
  result := 2 * n
end
" path)
          note (fn [n] (:ghost-unproved (get found n)))]
      (testing "a ghost obligation not proved is not confirmed by a run, which never runs it"
        (let [o (first (filter :ghost? (:obligations (get found "raising"))))]
          (is (= :unknown (:result o)))
          (is (nil? (get-in o [:reason :run])) "no run was made")
          (is (str/includes? (str (#'v/obligation-reason o)) "which no run runs") (#'v/obligation-reason o))))
      (is (str/includes? (str (note "raising")) "not every obligation in it is proved"))
      (is (str/includes? (str (note "looping")) "has no variant"))
      (is (str/includes? (str (note "changing")) "may change something"))
      (is (nil? (note "fine")) (results (get found "fine")))
      (is (all-proved? (get found "fine")) (results (get found "fine"))))))

(deftest a-routine-with-ghost-code-not-proved-is-no-definition
  (with-z3 [path]
    (let [found (proofs "function twice(n: Integer): Integer
require
  small: 0 <= n and n <= 100
do
  let ghost k := 100 / n
  result := 2 * n
end

function twice_proved(n: Integer): Integer
require
  small: 0 <= n and n <= 100
do
  let ghost k := 100 / (n + 1)
  result := 2 * n
end

function user(n: Integer): Integer
require
  small: 0 <= n and n <= 100
do
  result := twice(n) + twice_proved(n)
ensure
  even: result = 4 * n
end
" path)
          user (get found "user")]
      (is (contains? (into {} (:definition-notes user)) "twice") (:definition-notes user))
      (is (not (contains? (into {} (:definition-notes user)) "twice_proved")) (:definition-notes user))
      ;; but a run of it does what its body without ghost code does, which
      ;; is followed
      (is (all-proved? user) (results user)))))

(deftest a-followed-callee-is-followed-without-its-ghost-code
  ;; what a run of it does, which its ghost code never changes
  (with-z3 [path]
    (let [found (proofs "function twice(n: Integer): Integer
require
  small: 0 <= n and n <= 100
do
  let ghost k := 100 / n
  result := 2 * n
  if n = 0 then
    result := 7
  end
end

function user(n: Integer): Integer
require
  small: 0 <= n and n <= 100
do
  result := twice(n)
ensure
  not_seven: result /= 7
end
" path)]
      (is (= [[:ensure :failed false]] (mapv (juxt :kind :result :ghost?)
                                           (filter #(= :ensure (:kind %)) (:obligations (get found "user")))))))))

(deftest a-lemma-or-ghost-code-may-go-across-an-interval
  ;; the calls an `across` makes of a built-in cursor raise nothing, and
  ;; an interval and its cursor change nothing, so such a lemma is pure
  (with-z3 [path]
    (let [found (proofs "lemma counts(n: Integer)
require
  small: 0 <= n and n <= 100
do
  across 1 |..| n as i
  do
  end
ensure
  same: n = n
end

lemma over(xs: Array[Integer])
do
  across xs as x
  do
  end
ensure
  same: xs.length = xs.length
end

lemma splits(s: String)
do
  let parts := s.split(\",\")
ensure
  same: s = s
end
" path)]
      (testing "but other calls of built-ins nex verify does not follow may raise"
        (is (some? (:lemma-unproved (get found "splits"))))
        (is (some #(= [:returns :unknown] ((juxt :kind :result) %)) (:obligations (get found "splits")))
            (results (get found "splits"))))
      (is (nil? (:lemma-unproved (get found "counts"))) (results (get found "counts")))
      (is (nil? (:lemma-unproved (get found "over"))) (results (get found "over"))))))

;; Random routines with a ghost variable that a loop keeps, and ghost
;; invariant clauses about it, some false. Where a routine's ghost code is
;; proved, runs never break what is proved in it, and run with its ghost
;; code made real, nothing in it fails at all when everything is proved.

(def ^:private ghost-routine-gen
  (gen/let [rinit (gen/elements ["0" "x" "y"])
            ginit (gen/elements ["0" "x" "x + y" "result"])
            n (gen/elements ["3" "x" "y"])
            k (gen/elements ["1" "2"])
            gstep (gen/elements ["g := g + 1" "g := g + K" "g := result"
                                 "if g > 2 then\n      g := g - 1\n    end" "g := g + 2"])
            claim (gen/elements ["g = G + i" "g - result = G - R" "g <= result + 100" "g >= 0"
                                 "result = g" "g >= x" "g = g and result >= 100" "g = g and result <= R"])
            post (gen/elements ["result >= R" "result >= 100" "result = R + K * N" "result >= 0" "result <= 20"
                                "result < R + K * N"])]
    (let [fill #(-> % (str/replace "G" (str "(" ginit ")")) (str/replace "R" (str "(" rinit ")"))
                    (str/replace "K" k) (str/replace "N" (str "(" n ")")))]
      (str "function r(x, y: Integer): Integer
require
  small: 0 <= x and x <= 10 and 0 <= y and y <= 10
do
  result := " rinit "
  let ghost g := " ginit "
  from
    let i := 0
  invariant
    bounds: 0 <= i and i <= " n " and result = " rinit " + " k " * i
    gi: " (fill claim) "
  variant
    " n " - i
  until
    i >= " n "
  do
    i := i + 1
    result := result + " k "
    " (fill gstep) "
  end
ensure
  post: " (fill post) "
end
"))))

(def ^:private routine-count 80)

(def ^:private inputs
  (vec (for [x (range 0 11 2) y (range 0 11 3)] {"x" x "y" y})))

(deftest proved-ghost-code-holds-when-run
  (with-z3 [path]
    (let [ghost-proved (atom 0)
          counted (atom 0)
          made-real (atom 0)
          broken (atom 0)]
      (doseq [source (map #(gen/generate ghost-routine-gen 6 %) (range routine-count))
              :let [prep (try (prepared source) (catch Exception _ nil))]
              :when prep]
        (let [p (first (v/prove-routines (:routines prep) path nil (:context prep)))
              runs (mapv #(confirm/run-function (:runner prep) "r" %) inputs)
              proved-real (filter #(and (= :proved (:result %)) (not (:ghost? %))) (:obligations p))]
          (if (:ghost-unproved p)
            ;; a routine relying on ghost code not proved may be broken
            (swap! broken + (count (for [o proved-real run runs :when (confirm/breaks? o run)] o)))
            (do
              (swap! ghost-proved inc)
              (doseq [o proved-real run runs]
                (swap! counted inc)
                (is (not (confirm/breaks? o run)) [source (:kind o) (:text run) (:message (:outcome run))]))
              (when (all-proved? p)
                ;; the ghost code, made real, is checked by the run
                (let [real (prepared (str/replace source "let ghost g" "let g"))]
                  (doseq [x inputs
                          :let [run (confirm/run-function (:runner real) "r" x)]]
                    (swap! made-real inc)
                    (is (not= :fail (:status (:outcome run))) [source (:text run) (:message (:outcome run))]))))))))
      (testing "and enough are proved for this to test something"
        (println "routines with ghost code proved:" @ghost-proved "of" routine-count
                 "; obligations checked by running them:" @counted
                 "; runs with the ghost code made real:" @made-real
                 "; runs breaking a routine whose ghost code is not proved:" @broken)
        (is (< 10 @ghost-proved))
        (is (< 100 @counted))
        (is (< 100 @made-real))
        ;; the note on a routine whose ghost code is not proved matters
        (is (< 10 @broken))))))
