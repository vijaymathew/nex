(ns nex.check-interrupt-test
  "A call that `nex check` (and `nex verify`, confirming a failure) runs
   with a time limit stops once the limit has passed, whether it is held up
   by a loop, a recursion, a quantifier or a `rescue` that retries: its
   thread does not go on running, using a processor, for the rest of the
   run."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nex.check :as check]))

(def ^:private never-returns
  "class Slow
create
  make()
  do
  end
feature
  -- 2 ^ 64 calls.
  doubling(k: Integer): Integer
  do
    if k <= 0 then
      result := 1
    else
      result := doubling(k - 1) + doubling(k - 1) - doubling(k - 1)
    end
  end

  by_recursion(n: Integer): Integer
  do
    result := doubling(64)
  end

  by_quantifier(n: Integer): Boolean
  do
    result := across 1 |..| Integer.MAX as i all i > 0 end
  end

  by_retry(n: Integer): Integer
  do
    raise \"again\"
  rescue
    retry
  end

  by_loop(n: Integer): Integer
  do
    from
    until
      false
    do
    end
  end
end
")

(defn- check-threads
  "The threads `nex check` runs calls on (nex.check.run/run-with-timeout)
   that are alive."
  []
  (set (filter #(and (= "nex-check" (.getName ^Thread %)) (.isAlive ^Thread %))
               (keys (Thread/getAllStackTraces)))))

(defn- check
  "The printed report of checking CODE with OPTS, and the threads it left
   running: those alive a few seconds after it ended that were not before."
  [code opts]
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory
                      "nex_check_interrupt" (make-array java.nio.file.attribute.FileAttribute 0)))
        f (io/file dir "subject.nex")
        before (check-threads)]
    (try
      (spit f code)
      (let [out (java.io.StringWriter.)]
        (binding [*out* out]
          (check/check-file (.getPath f) (merge {:seed 1 :seconds 60 :save? false} opts)))
        ;; A stopped call unwinds within run-with-timeout's 2 s grace, or
        ;; just after.
        (let [deadline (+ (System/currentTimeMillis) 5000)]
          (loop []
            (let [left (remove before (check-threads))]
              (if (and (seq left) (< (System/currentTimeMillis) deadline))
                (do (Thread/sleep 100) (recur))
                [(str out) (count left)])))))
      (finally
        (.delete f)
        (.delete dir)))))

(deftest calls-that-never-return-are-stopped
  (doseq [interpret? [false true]]
    (testing (if interpret? "interpreted" "compiled")
      (let [[report left] (check never-returns {:timeout 300 :interpret? interpret?})]
        (doseq [routine ["by_recursion" "by_quantifier" "by_retry" "by_loop"]]
          (is (str/includes? report (str "Slow." routine " did not return within 300 ms"))
              routine))
        (testing "and none goes on running"
          (is (zero? left)))))))
