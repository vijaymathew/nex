(ns nex.loop-contract-violations-test
  (:require [clojure.test :refer [deftest is testing]]
            [nex.parser :as p]
            [nex.interpreter :as interp]))

(defn- execute-first-method-body
  [code]
  (let [ast (p/ast code)
        class-def (first (:classes ast))
        method-def (-> class-def :body first :members first)
        ctx (interp/make-context)
        _ (interp/register-class ctx class-def)
        env (interp/make-env (:globals ctx))
        ctx' (assoc ctx :current-env env)]
    (doseq [stmt (:body method-def)]
      (interp/eval-node ctx' stmt))
    @(:output ctx')))

(deftest loop-invariant-violation-test
  (testing "Loop invariant violations fail execution"
    (let [code "class Test
  feature
    demo() do
      from
        let x := 10
      invariant
        must_be_large: x > 5
      until
        x = 0
      do
        x := x - 1
      end
    end
end"]
      (is (thrown-with-msg?
           Exception
           #"Loop invariant violation"
           (execute-first-method-body code))))))

(deftest loop-variant-must-decrease-test
  (testing "Loop variant must strictly decrease"
    (let [code "class Test
  feature
    demo() do
      from
        let i := 0
      variant
        5
      until
        i > 3
      do
        i := i + 1
      end
    end
end"]
      (is (thrown-with-msg?
           Exception
           #"Loop variant must decrease"
           (execute-first-method-body code))))))

(deftest loop-variant-must-be-non-negative-test
  (testing "Loop variant must not go below zero, even while strictly decreasing"
    (let [code "class Test
  feature
    demo() do
      from
        let i := 2
      variant
        i
      until
        i = -3
      do
        i := i - 1
      end
    end
end"]
      (is (thrown-with-msg?
           Exception
           #"Loop variant must be non-negative"
           (execute-first-method-body code))))))

(deftest valid-loop-contracts-pass-test
  (testing "Valid loop with invariant+variant runs successfully"
    (let [code "class Test
  feature
    demo() do
      from
        let x := 5
      invariant
        positive: x >= 0
      variant
        x
      until
        x = 0
      do
        print(x)
        x := x - 1
      end
    end
end"]
      (is (= ["5" "4" "3" "2" "1"]
             (execute-first-method-body code))))))

;; ---------------------------------------------------------------------------
;; `repeat` and `across` take an invariant too, checked as in `from`: before
;; each pass, and after the body. On both backends.

(defn- run-both
  "What CODE prints, or the message it raises with, on each backend."
  [code]
  (let [f (java.io.File/createTempFile "loop-invariant" ".nex")]
    (try
      (spit f code)
      (vec (for [interpret? [false true]]
             (try
               (with-out-str ((requiring-resolve 'nex.eval/eval-file) (.getPath f) {:interpret? interpret?}))
               (catch Exception e (str "raised: " (ex-message e))))))
      (finally (.delete f)))))

(def ^:private sums
  "function sum_to(n: Integer): Integer
  do
    let i := 0
    repeat n
    invariant
      counted: result = i * (i + 1) / 2
    do
      i := i + 1
      result := result + i
    end
  end

function total(xs: Array[Integer]): Integer
  do
    across xs as x
    invariant
      not_negative: result >= 0
    do
      result := result + x
    end
  end
")

(deftest repeat-and-across-invariants
  (testing "an invariant that holds"
    (is (= ["10\n6\n" "10\n6\n"] (run-both (str sums "print(sum_to(4))\nprint(total([1, 2, 3]))\n")))))
  (testing "one that is broken after a pass"
    (is (every? #(re-find #"Loop invariant violation: not_negative" %)
                (run-both (str sums "print(total([1, -5, 3]))\n")))))
  (testing "one broken before the first pass"
    (is (every? #(re-find #"Loop invariant violation: wrong" %)
                (run-both "function f(n: Integer): Integer
  do
    repeat n
    invariant
      wrong: result = 1
    do
      result := 1
    end
  end
print(f(3))
"))))
  (testing "an across invariant cannot name the element: it is bound in the body"
    (is (every? #(re-find #"(?i)undefined.*\bx\b|\bx\b.*undefined" %)
                (run-both "function f(xs: Array[Integer]): Integer
  do
    across xs as x
    invariant
      positive: x > 0
    do
      result := result + x
    end
  end
print(f([1]))
")))))
