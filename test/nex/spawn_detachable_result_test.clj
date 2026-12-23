(ns nex.spawn-detachable-result-test
  "A task whose result may be nil: `Task[?String]`. A `spawn` body's
   `result` was typed `Any`, which takes no detachable value, so
   `result := s` for a `?String` s was a type error, and the task's type
   fell back to `Any`. A body giving `nil` on one path and a value on
   another, in either order, is a task of the detachable type."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nex.eval :as e]
            [nex.parser :as p]
            [nex.typechecker :as tc]))

(defn- errors
  "The type errors of CODE, or [] when it checks."
  [code]
  (mapv :message (:errors (tc/type-check (p/ast code)))))

(defn- run-backend
  [code interpret?]
  (let [f (java.io.File/createTempFile "spawn_detachable" ".nex")]
    (try
      (spit f code)
      (let [out (with-out-str (e/eval-file (.getPath f) {:interpret? interpret?}))]
        (is (not (str/includes? out "falling back to the tree-walking interpreter"))
            (str "compiled backend declined this program:\n" out))
        (str/split-lines (str/trim-newline out)))
      (finally (.delete f)))))

(defn- both
  "Printed output lines of CODE, asserted identical on both backends."
  [code]
  (let [compiled (run-backend code false)
        interpreted (run-backend code true)]
    (is (= compiled interpreted))
    compiled))

(def ^:private point
  "class Point
create
  make(a: Integer)
  do
    x := a
  end
feature
  x: Integer
end
")

(deftest detachable-results-check-and-run
  (doseq [[t value shown read] [["?String" "\"hi\"" "2" "v.length"]
                                ["?Integer" "41" "42" "v + 1"]
                                ["?Point" "create Point.make(7)" "7" "v.x"]
                                ["?Array[Integer]" "[1, 2, 3]" "3" "v.length"]]]
    (testing t
      (doseq [[how decl] [["declared" (str ": Task[" t "]")] ["inferred" ""]]]
        (testing how
          (let [code (str point
                          "let s: " t " := " value "\n"
                          "let none: " t " := nil\n"
                          "let t" decl " := spawn do\n  result := s\nend\n"
                          "let u" decl " := spawn do\n  result := none\nend\n"
                          "let a: " t " := t.await\n"
                          "let b: " t " := u.await(1000)\n"
                          "if a /= nil then\n  let v := a\n  print(" read ")\nend\n"
                          "print(b)\n")]
            (is (= [] (errors code)))
            (is (= [shown "nil"] (both code)))))))))

(deftest nil-and-a-value-make-a-detachable-task
  (doseq [[first-value second-value] [["nil" "\"x\""] ["\"x\"" "nil"]]]
    (testing (str first-value " then " second-value)
      (let [body (str "let flag: Boolean := true\n"
                      "let t := spawn do\n"
                      "  if flag then\n    result := " first-value "\n"
                      "  else\n    result := " second-value "\n  end\nend\n")]
        (testing "is a ?String"
          (let [code (str body "let r: ?String := t.await\nprint(r)\n")]
            (is (= [] (errors code)))
            (is (= [(if (= first-value "nil") "nil" "\"x\"")] (both code)))))
        (testing "is not a String"
          (is (some #(str/includes? % "Cannot assign ?String to variable 'x' of type String")
                    (errors (str body "let x: String := t.await\n")))))))))

(deftest a-detachable-result-is-not-attached
  (testing "await of a Task[?String] needs a nil check"
    (is (some #(str/includes? % "Cannot assign ?String to variable 'x' of type String")
              (errors "let s: ?String := nil
let t := spawn do
  result := s
end
let x: String := t.await
"))))
  (testing "result in the body is detachable too"
    (is (some #(str/includes? % "Cannot call feature 'length' on detachable")
              (errors "let s: ?String := nil
let t := spawn do
  result := s
  print(result.length)
end
"))))
  (testing "a String and an Integer are still no one type"
    (is (some #(str/includes? % "Spawn body assigns incompatible result types: Integer and String")
              (errors "let flag: Boolean := true
let t := spawn do
  if flag then
    result := 1
  else
    result := \"x\"
  end
end
")))))
