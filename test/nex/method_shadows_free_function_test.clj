(ns nex.method-shadows-free-function-test
  "Inside a class, a bare call `query(key)` to one of the class's own methods
   is an implicit call on `this`, even when a top-level function of the same
   name and arity exists. The compiler already dispatched it that way, but
   inferred the call's type from the top-level function, so a Void free
   function made `query(key).add(...)` fail to lower with \"Unsupported
   target call expression for lowering (target-type \\\"Void\\\")\". See
   nex.lower/infer-call-type's bare-call branch."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [nex.eval :as e]))

(defn- both
  "Printed output of CODE, asserted identical on both backends, and returned."
  [code]
  (let [f (java.io.File/createTempFile "method_shadows_fn" ".nex")]
    (try
      (spit f code)
      (let [run #(str/split-lines (str/trim-newline (with-out-str (e/eval-file (.getPath f) %))))
            compiled (run {})]
        (is (= (run {:interpret? true}) compiled) "compiled and interpreted output must agree")
        compiled)
      (finally (.delete f)))))

(deftest own-method-wins-over-free-function-test
  (is (= ["[\"x\", \"y\"]"]
         (both "class Db
feature
  rows: Array[String]

  query(key: String): Array[String]
  do
    result := rows
  end

  push(key: String, entry: String)
  do
    let r := query(key)
    r.add(entry)
  end
end

function query(predic: String)
do
  print(predic)
end

let db := create Db
db.push(\"k\", \"x\")
db.push(\"k\", \"y\")
print(db.query(\"k\"))"))))

(deftest inherited-method-wins-over-free-function-test
  (is (= ["3"]
         (both "class Base
feature
  size(): Integer
  do
    result := 3
  end
end

class Heir
inherit Base
feature
  twice_plus(n: Integer): Integer
  do
    result := size() + n
  end
end

function size()
do
  print(\"free\")
end

let h := create Heir
print(h.twice_plus(0))"))))
