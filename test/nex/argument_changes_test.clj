(ns nex.argument-changes-test
  "Which arguments a routine may change (nex.argument-changes), as `nex
   contracts` reports it: a routine that did not and now does is proposed."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nex.contract-changes :as cc]))

(def ^:private classes
  "class Box
create
  make(items: Array[Integer]) do
    this.items := items
    v := 0
  end
feature
  v: Integer
  items: Array[Integer]
  put(x: Integer) do v := x end
  fill(x: Integer) do items.add(x) end
  copy_to(other: Box) do other.put(v) end
  own(): Array[Integer] do result := items end
end

union Shape
  Circle(points: Array[Integer])
  Dot
end

function helper(ys: Array[Integer]) do ys.add(1) end
function same(ys: Array[Integer]): Array[Integer] do result := ys end
function fresh(ys: Array[Integer]): Array[Integer] do result := ys.clone end

")

(defn- compared [old new]
  (let [a (java.io.File/createTempFile "arguments_a" ".nex")
        b (java.io.File/createTempFile "arguments_b" ".nex")]
    (try
      (spit a old) (spit b new)
      (cc/compare-files (.getPath a) (.getPath b))
      (finally (.delete a) (.delete b)))))

(defn- argument-lines [changes]
  (vec (for [c changes :when (= "argument" (:change c)) l (:lines c)] (:text l))))

(defn- newly-changed
  "What is said to change its argument once a function with signature SIG
   that did nothing has BODY."
  [sig body]
  (let [f #(str classes "function f" sig " do\n" % "\nend\n")]
    (argument-lines (compared (f "print(1)") (f body)))))

(deftest what-changes-an-argument
  (doseq [[sig body line]
          [["(xs: Array[Integer])" "xs.set(0, 1)" "xs.set(0, 1)"]
           ["(m: Map[String, Integer])" "m.put(\"a\", 1)" "m.put(\"a\", 1)"]
           ["(xs: Array[Integer]): Array[Integer]" "result := xs\nresult.remove(0)" "result.remove(0)"]
           ["(b: Box)" "b.put(1)" "b.put(1)"]
           ["(b: Box)" "b.items.add(1)" "b.items.add(1)"]
           ["(b: Box)" "b.own().add(2)" "b.own().add(2)"]
           ["(b: ?Box)" "if ?b as c then c.put(1) end" "c.put(1)"]
           ["(b: Box)" "let c: Box := create Box.make([])\nc.copy_to(b)" "c.copy_to(b)"]
           ["(bs: Array[Box])" "across bs as b do b.put(1) end" "b.put(1)"]
           ["(bs: Array[Box])" "bs.slice(0, 1).get(0).put(1)" "bs.slice(0, 1).get(0).put(1)"]
           ["(bs: Array[Box])" "case bs.length of\n1 then bs.get(0).fill(3)\nelse print(1)\nend" "bs.get(0).fill(3)"]
           ["(rows: Array[Array[Integer]])" "rows.get(0).add(1)" "rows.get(0).add(1)"]
           ["(s: Shape)" "match s of\nCircle(points) then points.add(1)\nDot then print(1)\nend" "points.add(1)"]
           ["(xs: Array[Integer])" "helper(xs)" "helper(xs)"]
           ["(xs: Array[Integer])" "let ys := same(xs)\nys.add(1)" "ys.add(1)"]
           ["(xs: Array[Integer])" "let g := fn () do xs.add(1) end\ng()" "xs.add(1)"]
           ["(xs: Array[Integer], c: Boolean)" "let ys := when c then xs else [] end\nys.add(1)" "ys.add(1)"]
           ["(xs: Array[Integer])" "let ys: Array[Integer] := []\nif xs.is_empty then ys := xs end\nys.add(1)" "ys.add(1)"]
           ;; on the second pass
           ["(xs: Array[Integer])" "let ys: Array[Integer] := []\nrepeat 2 do\nys.add(1)\nys := xs\nend" "ys.add(1)"]
           ;; the rescue can start anywhere in the block
           ["(xs: Array[Integer])" "let ys: Array[Integer] := []\ndo\nys := xs\nraise \"a\"\nrescue\nys.add(1)\nend" "ys.add(1)"]]]
    (testing (str sig " " body)
      (let [found (newly-changed sig body)]
        (is (= 1 (count found)))
        (is (str/ends-with? (str (first found)) (str "by `" line "`")))
        (is (str/starts-with? (str (first found)) (str "it changes `" (second (re-find #"\((\w+):" sig)) "`")))))))

(deftest what-does-not
  (doseq [[sig body]
          [["(xs: Array[Integer]): Array[Integer]" "result := []\nacross xs as x do result.add(x) end"]
           ["(xs: Array[Integer]): Array[Integer]" "result := xs.clone\nresult.add(1)"]
           ["(xs: Array[Integer]): Array[Integer]" "result := fresh(xs)\nresult.add(1)"]
           ["(xs: Array[Integer]): Array[Integer]" "result := xs.sort\nresult.set(0, 1)"]
           ["(xs: Array[Integer]): Array[Integer]" "result := xs"]
           ["(bs: Array[Box]): Array[Box]" "result := bs.slice(0, 1)\nresult.remove(0)"]
           ["(bs: Array[Box])" "let found: Array[Box] := []\nacross bs as b do found.add(b) end"]
           ["(b: Box): Integer" "let n := b.v\nn := n + 1\nresult := n"]
           ;; the argument itself in one branch, a new array in the other
           ["(xs: Array[Integer]): Array[Integer]"
            "if xs.is_empty then\nresult := xs\nelse\nresult := []\nresult.add(1)\nend"]
           ["(xs: Array[Integer])" "let ys := xs\nys := []\nys.add(1)"]]]
    (testing (str sig " " body)
      (is (= [] (newly-changed sig body))))))

(deftest only-what-is-new
  (let [f #(str "function f(" %1 ": Array[Integer], b: Array[Integer]) do " %2 " end\n")]
    (testing "one that did before, under another name"
      (is (= [] (argument-lines (compared (f "a" "a.add(1)") (f "xs" "xs.remove(0)"))))))
    (testing "another argument"
      (is (= ["it changes `b`, by `b.add(1)`"]
             (argument-lines (compared (f "a" "a.add(1)") (f "a" "a.add(1)\n b.add(1)"))))))
    (testing "no longer"
      (is (= [] (argument-lines (compared (f "a" "a.add(1)") (f "a" "print(a)"))))))
    (testing "through a routine that is changed itself"
      (let [g #(str "function g(xs: Array[Integer]) do " % " end\nfunction h(xs: Array[Integer]) do g(xs) end\n")
            cs (filter #(= "argument" (:change %)) (compared (g "print(xs)") (g "xs.add(1)")))]
        (is (= ["g" "h"] (map :unit cs)))
        (is (every? #(= :proposed (:level %)) cs))))
    (testing "a new public routine"
      (is (= [:proposed "f"]
             ((juxt :level :unit) (first (filter #(= "argument" (:change %)) (compared "print(1)\n" (str (f "a" "a.add(1)") "print(1)\n"))))))))))
