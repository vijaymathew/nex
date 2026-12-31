(ns nex.contract-directions-test
  "Which way a changed clause goes, asked of Z3 (nex.contract-directions,
   docs/proposals/verified-repair.md, step 4)."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nex.contract-changes :as cc]
            [nex.contract-directions :as cd]
            [nex.z3 :as z3]))

(defn- compared [old new]
  (let [a (java.io.File/createTempFile "directions_a" ".nex")
        b (java.io.File/createTempFile "directions_b" ".nex")]
    (try
      (spit a old) (spit b new)
      (cd/compare-files (.getPath a) (.getPath b) "old.nex" "new.nex" nil)
      (finally (.delete a) (.delete b)))))

(defn- directions
  "[[unit change direction example] ...] of the changed clauses."
  [old new]
  (mapv (juxt :unit :change :direction :example) (filter :direction (compared old new))))

(defn- function-with [require ensure]
  (str "function f(a, b: Integer): Integer\nrequire\n  p: " require
       "\ndo\n  result := a\nensure\n  q: " ensure "\nend\n"))

(defn- of-require [old new]
  (rest (rest (first (directions (function-with old "result = a") (function-with new "result = a"))))))

(defn- of-ensure [old new]
  (rest (rest (first (directions (function-with "a > 0" old) (function-with "a > 0" new))))))

(deftest a-require
  (when (z3/find-z3)
    (is (= [:accepts-less "a call this no longer allows: f(10, 0)"] (of-require "a < 100" "a < 10")))
    (is (= [:accepts-more "a call this now allows: f(10, 0)"] (of-require "a < 10" "a < 100")))
    (is (= [:same nil] (of-require "a < 100" "100 > a")))
    (is (= :accepts-other (first (of-require "a > 0" "b > 0"))))
    (testing "all the clauses count together"
      (is (= [[:accepts-less]]
             (map (comp vector #(nth % 2))
                  (directions (function-with "a > 0\n  r: b > a" "result = a")
                              (function-with "a > 1\n  r: b > a" "result = a")))))
      (is (= :same (first (of-require "a > 0\n  r: b > a" "b > a and a > 0\n  r: b > 1")))))
    (testing "one that can never be met accepts less, not something else"
      (is (= :accepts-less (first (of-require "a > 0" "a > 5 and a < 5")))))))

(deftest an-ensure
  (when (z3/find-z3)
    (is (= :promises-less (first (of-ensure "result = a" "result >= a"))))
    (is (= [:promises-more "no longer allowed: f(1, 0) = 1"] (of-ensure "result >= a" "result > a")))
    (is (= :promises-other (first (of-ensure "result = a" "result = b"))))
    (testing "where the `require` holds"
      (is (= :same (first (of-ensure "result = a" "result = a and a > 0")))))
    (testing "but not when the body gives the parameter another value"
      (let [plain (partial function-with "a > 0")
            code (fn [q] (str/replace (plain q) "do\n" "do\n  a := 0 - 5\n"))]
        (doseq [[before after] [[code code] [plain code] [code plain]]]
          (is (not= :same (nth (first (directions (before "result = a") (after "result = a and a > 0"))) 2))))))))

(def ^:private box
  "class Box
create
  make(top: Integer)
  do
    size := 0
    max := top
  end
feature
  size: Integer
  max: Integer
  is_empty(): Boolean
  do
    result := size = 0
  ensure
    def: result = (size = 0)
  end
  push(x: Integer)
  require
    room: size < max
  do
    size := size + 1
  ensure
    more: size = old size + 1
  end
  pop()
  require
    some: not is_empty
  do
    size := size - 1
  end
invariant
  pos: size >= 0
end
")

(defn- of-box [from to]
  (assert (str/includes? box from) from)
  (vec (first (directions box (str/replace box from to)))))

(deftest what-reads-an-object
  (when (z3/find-z3)
    (testing "its fields are part of the example"
      (is (= ["Box.push" "require" :accepts-less "a call this no longer allows: push(0) where max is 1 and size is 0"]
             (of-box "room: size < max" "room: size + 1 < max"))))
    (testing "`old`"
      (is (= [:promises-less :same]
             (map #(nth % 2) [(of-box "more: size = old size + 1" "more: size > old size")
                              (of-box "more: size = old size + 1" "more: size - 1 = old size")]))))
    (testing "a query, and the class invariant that is known with it"
      (is (= :same (nth (of-box "some: not is_empty" "some: size > 0") 2))))
    (testing "an invariant"
      (is (= ["Box" "invariant" :invariant-more "an object this no longer allows: one where size is 0"]
             (of-box "pos: size >= 0" "pos: size > 0")))
      (is (= :invariant-less (nth (of-box "pos: size >= 0" "pos: size > -5") 2))))))

(deftest a-generic-class
  (when (z3/find-z3)
    (let [code (fn [p q] (str "class Bag[T]\ncreate\n  make(top: Integer)\n  require\n    p: " p
                              "\n  do\n    max := top\n    items := []\n  end\nfeature\n  max: Integer\n  items: Array[T]\n"
                              "  add(x: T)\n  require\n    q: " q "\n  do\n    items.add(x)\n  end\nend\n"))]
      (is (= [["Bag.make" "require" :accepts-less "a call this no longer allows: make(0)"]]
             (directions (code "top >= 0" "max > 0") (code "top > 0" "max > 0"))))
      (is (= [["Bag.add" "require" :accepts-less "a call this no longer allows: add(...) where max is 1 and items.length is 0"]]
             (directions (code "top >= 0" "items.length < max") (code "top >= 0" "items.length + 1 < max")))))))

(deftest what-a-check-cannot-be-given
  (when (z3/find-z3)
    (let [code (fn [p q] (str "class Rec\nfeature\n  k: Integer\nend\n"
                              "function g(r: Rec, rs: Array[Rec], n: Integer): Integer\nrequire\n  p: " p
                              "\ndo\n  result := n\nensure\n  q: " q "\nend\n"))
          of (fn [a b] (vec (drop 2 (first (directions a b)))))]
      (testing "an array of objects, when its length is all that is read"
        (is (= [:accepts-less "a call this no longer allows: g(..., ..., 0) where rs.length is 1"]
               (of (code "rs.length > 0" "result = n") (code "rs.length > 1" "result = n"))))
        (testing "which is never less than 0"
          (is (= :same (first (of (code "rs.length > 0" "result = n") (code "rs.length /= 0" "result = n"))))))
        (is (= :not-known (first (of (code "rs.length > 0 and rs.get(0).k > 0" "result = n")
                                     (code "0 < rs.length and rs.get(0).k > 0" "result = n"))))))
      (testing "an object that no clause reads"
        (is (= [:promises-less "now allowed: g(..., ..., 0) = 1"]
               (of (code "n >= 0" "result = n") (code "n >= 0" "result >= n"))))))))

(deftest what-is-not-claimed
  (when (z3/find-z3)
    (testing "a function the clause calls is another now"
      (let [code (fn [q body] (str "function g(n: Integer): Integer do result := " body " end\n"
                                   (function-with "a > 0" q)))]
        (is (= [:not-known] (map #(nth % 2) (directions (code "g(a) > 1" "n") (code "1 < g(a)" "n + 1")))))
        (is (= [:same] (map #(nth % 2) (directions (code "g(a) > 1" "n") (code "1 < g(a)" "n")))))))
    (testing "what is interned is another"
      (is (= :not-known (nth (first (directions (function-with "a > 0" "result = a")
                                                (str "intern data/Result\n" (function-with "0 < a" "result = a")))) 2))))
    (testing "the file does not type-check: what the clauses show still stands"
      (is (= :not-known (nth (first (directions (function-with "a > 0" "result = a")
                                                (str (function-with "0 < a" "result = a") "let z: Integer := \"\"\n"))) 2)))
      (is (= :accepts-less (nth (first (directions (function-with "a > 0" "result = a")
                                                   (str (function-with "a > 0\n  r: b > 0" "result = a") "let z: Integer := \"\"\n"))) 2)))))
  (testing "without Z3"
    (with-redefs [z3/find-z3 (constantly nil)]
      (is (= [:not-known nil] (of-require "a < 100" "100 > a"))))))

(deftest it-is-still-decided-on
  (when (z3/find-z3)
    (let [changes (compared (function-with "a < 100" "result = a") (function-with "100 > a" "result = a"))]
      (is (= [[:locked :same]] (map (juxt :level :direction) (cc/to-decide changes))))
      (is (= 1 (cc/exit-status changes))))
    (let [changes (compared (function-with "a < 100" "result = a") (function-with "a < 10" "result = a"))
          report (json/read-str (cc/write (cc/report-json changes "old.nex" "new.nex")))]
      (is (= ["accepts-less" "a call this no longer allows: f(10, 0)"]
             ((juxt #(get % "direction") #(get % "example")) (first (get report "changes")))))
      (is (str/includes? (with-out-str (cc/print-report "new.nex" changes))
                         "\n            a call this no longer allows: f(10, 0)\n")))))
