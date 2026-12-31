(ns nex.empty-rescue-test
  "A `rescue`, or the body it is of, with nothing in it, or nothing that is
   compiled to code (a comment, a call of a lemma). The compiled backend
   made an exception range of no instructions for it, which the JVM rejects:
   the program did not start (nex.compiler.jvm.emit/emit-try!)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [nex.eval :as e]))

(def ^:private code
  "function skip(): Integer
do
  result := 1
  raise \"x\"
rescue
end
function nothing(): Integer
do
rescue
  result := 5
end
function both(): Integer
do
rescue
end
function ghosted(n: Integer): Integer
do
  result := n
  do
    raise \"y\"
  rescue
    -- only a comment
  end
  result := result + 1
end
lemma l(n: Integer)
do
ensure
  t: n = n
end
function erased(n: Integer): Integer
do
  result := n
  raise \"z\"
rescue
  l(n)
end
print(skip())
print(nothing())
print(both())
print(ghosted(6))
print(erased(9))
")

(deftest empty-bodies-and-rescues
  (let [f (java.io.File/createTempFile "empty_rescue" ".nex")]
    (try
      (spit f code)
      (doseq [options [{} {:interpret? true}]]
        (is (= ["1" "0" "0" "7" "9"]
               (str/split-lines (str/trim-newline (with-out-str (e/eval-file (.getPath f) options)))))
            (str options)))
      (finally (.delete f)))))
