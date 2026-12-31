(ns nex.contract-changes-test
  "`nex contracts` (nex.contract-changes, docs/proposals/verified-repair.md,
   step 3): which changes from one file to another touch what callers rely
   on. Each cheat a repair could try must be locked or proposed, and what
   changes no contract must not be."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nex.contract-changes :as cc]
            [nex.fmt :as fmt]))

(defn- compared
  "The changes from the code OLD to NEW."
  [old new]
  (let [a (java.io.File/createTempFile "contracts_a" ".nex")
        b (java.io.File/createTempFile "contracts_b" ".nex")]
    (try
      (spit a old) (spit b new)
      (cc/compare-files (.getPath a) (.getPath b))
      (finally (.delete a) (.delete b)))))

(defn- found
  "[[level change unit] ...] of what a person must decide on."
  [old new]
  (mapv (juxt :level :change :unit) (cc/to-decide (compared old new))))

(defn- swap [code from to]
  (assert (str/includes? code from) from)
  (str/replace-first code from to))

(def ^:private code
  "intern data/Result

declare type Quantity = Integer where n: n > 0

function base(a: Integer): Integer
do
  result := a
end

function max_of(a, b: Integer): Integer
do
  if a > b then
    result := base(a)
  else
    result := base(b)
  end
end

function unread(a: Integer): Integer
do
  result := a
end

function biggest(a, b: Integer): Integer
require
  small: a < 100
  other: b < 100
do
  assert start: a < 100
  if a < 0 then
    raise \"negative\"
  end
  result := max_of(a, b)
  from
    let i := 0
  invariant
    low: i >= 0
  variant
    3 - i
  until
    i = 3
  do
    i := i + 1
  end
ensure
  is_max: result = max_of(a, b)
  above: result >= a
end

lemma obvious(n: Integer)
do
ensure
  same: n = n
end

deferred class Shape
feature
  area: Integer
  deferred
  ensure
    not_negative: result >= 0
  end
end

class Square
inherit
  Shape
create
  make(n: Quantity)
  require
    small: n < LIMIT
  do
    side := n
  end
feature
  side: Integer
  LIMIT = 1000
  area: Integer
  do
    result := side * side
  end
  grow(by: Quantity)
  do
    side := side + helper(by)
  ensure
    grown: side >= old side
  end
private feature
  spare: Integer
  helper(n: Integer): Integer
  require
    some: n > 0
  do
    result := n
  end
  sound(): Boolean
  do
    result := side > 0
  end
invariant
  positive: sound()
end

print(biggest(1, 2))
")

(deftest nothing-changed
  (is (= [] (compared code code)))
  (testing "nor by formatting, a comment or a note's place"
    (is (= [] (compared code (fmt/format-code code))))
    (is (= [] (compared code (str "-- a comment\n\n" (str/replace code "\n\n" "\n\n\n")))))))

(deftest contracts-of-public-routines-are-locked
  (let [direction (fn [from to] (let [[c & more] (cc/to-decide (compared code (swap code from to)))]
                                  (is (empty? more))
                                  [(:level c) (:change c) (:unit c) (:direction c)]))]
    (is (= [:locked "require" "biggest" :accepts-less]
           (direction "  small: a < 100\n" "  small: a < 100\n  odd: a > b\n")))
    (is (= [:locked "require" "biggest" :accepts-more] (direction "  small: a < 100\n" "")))
    (is (= [:locked "require" "biggest" :not-known] (direction "small: a < 100" "small: a < 10")))
    (is (= [:locked "require" "biggest" :not-known] (direction "other: b < 100" "other: 100 > b")))
    (is (= [:locked "ensure" "biggest" :promises-less] (direction "  above: result >= a\n" "")))
    (is (= [:locked "ensure" "biggest" :not-known] (direction "above: result >= a" "above: result >= a - 1")))
    (is (= [:locked "ensure" "biggest" :promises-more]
           (direction "  above: result >= a\n" "  above: result >= a\n  more: result >= b\n")))
    (is (= [:locked "require" "Square.make" :not-known] (direction "small: n < LIMIT" "small: n < 5")))
    (testing "of a deferred routine"
      (is (= [:locked "ensure" "Shape.area" :not-known]
             (direction "not_negative: result >= 0" "not_negative: result >= -1")))))
  (testing "a redefinition's first `require` may accept more, not less"
    (is (= [[:locked :not-known]]
           (map (juxt :level :direction)
                (cc/to-decide (compared code (swap code "  area: Integer\n  do" "  area: Integer\n  require\n    any: true\n  do"))))))))

(deftest signatures-are-locked
  (is (= [[:locked "signature" "unread"]] (found code (swap code "unread(a: Integer): Integer" "unread(a: Real): Integer"))))
  (is (= [[:locked "signature" "unread"]] (found code (swap code "unread(a: Integer): Integer" "unread(a: Integer): Real"))))
  (is (= [[:locked "signature" "unread"]] (found code (swap code "unread(a: Integer): Integer" "unread(a, b: Integer): Integer"))))
  (is (= [[:locked "signature" "Square.make"]]
         (found code (swap code "make(n: Quantity)" "make(n: Integer)")))))

(deftest what-a-contract-rests-on-is-locked
  (testing "a function it calls, and one that calls"
    (is (= [[:locked "body" "max_of"]] (found code (swap code "result := base(b)" "result := base(a)"))))
    (is (= [[:locked "body" "base"]] (found code (swap code "  result := a\nend" "  result := a + 1\nend")))))
  (testing "a refinement"
    (is (= [[:locked "type" "Quantity"]] (found code (swap code "n: n > 0" "n: n > -5")))))
  (testing "a function a refinement calls"
    (let [old "function even(n: Integer): Boolean
do
  result := n % 2 = 0
end

declare type Even = Integer where n: even(n)

function half(n: Even): Integer
do
  result := n / 2
end
"]
      (is (= [[:locked "body" "even"]] (found old (swap old "n % 2 = 0" "true"))))))
  (testing "a constant"
    (is (= [[:locked "field" "Square.LIMIT"]] (found code (swap code "LIMIT = 1000" "LIMIT = 1001")))))
  (testing "a field's type"
    (is (= [[:locked "field" "Square.side"]] (found code (swap code "  side: Integer" "  side: Real")))))
  (testing "a parent"
    (is (= [[:locked "class" "Square"]] (found code (swap code "class Square\ninherit\n  Shape\n" "class Square\n")))))
  (testing "a new routine of a name it reads, private or in an extension"
    (is (= [[:locked "new" "Shape.max_of"]]
           (found code (swap code "deferred class Shape\nfeature\n"
                             "deferred class Shape\nprivate feature\n  max_of(a, b: Integer): Integer do result := a end\nfeature\n"))))
    (is (= [[:locked "new" "Square.base"]]
           (found code (str code "\nextend Square\nfeature\n  base(a: Integer): Integer do result := 0 end\nend\n")))))
  (testing "but not a function only a body calls"
    (is (= [] (found code (swap code "function unread(a: Integer): Integer\ndo\n  result := a"
                                "function unread(a: Integer): Integer\ndo\n  result := 7")))))
  (testing "nor what keeps its meaning: a loop's invariant, ghost code"
    (let [old "function f(n: Integer): Integer
do
  from
    let i := 0
  until
    i = n
  do
    i := i + 1
  end
  result := i
end

function g(n: Integer): Integer
do
  result := f(n)
ensure
  same: result = f(n)
end
"]
      (is (= [] (found old (swap old "  until\n" "  invariant\n    low: i >= 0\n  variant\n    n - i\n  until\n"))))
      (is (= [] (found old (swap old "do\n  from" "do\n  let ghost start := n\n  from"))))
      (is (= [[:locked "body" "f"]] (found old (swap old "result := i" "result := n")))))))

(deftest what-is-proposed
  (testing "a class invariant"
    (is (= [[:proposed "invariant" "Square"]] (found code (swap code "  positive: sound()\n" "  positive: sound()\n  low: side > 0\n"))))
    (is (= [[:proposed "invariant" "Square"]] (found code (swap code "invariant\n  positive: sound()\n" "")))))
  (testing "a query it reads"
    (is (= [[:proposed "body" "Square.sound"]] (found code (swap code "result := side > 0" "result := true")))))
  (testing "a private routine's contract"
    (is (= [[:proposed "require" "Square.helper"]] (found code (swap code "some: n > 0" "some: n > 1")))))
  (testing "an assert that is gone"
    (is (= [[:proposed "assert" "biggest"]] (found code (swap code "  assert start: a < 100\n" "")))))
  (testing "a lemma"
    (is (= [[:proposed "ensure" "obvious"]] (found code (swap code "same: n = n" "same: true")))))
  (testing "something public that is new"
    (is (= [[:proposed "new" "extra"]] (found code (str code "\nfunction extra(n: Integer): Integer do result := n end\n"))))
    (is (= [[:proposed "new" "Extra"]] (found code (str code "\nclass Extra feature x: Integer end\n"))))
    (is (= [[:proposed "new" "Square.colour"]] (found code (swap code "  LIMIT = 1000\n" "  LIMIT = 1000\n  colour: String\n")))))
  (testing "something interned"
    (is (= [[:proposed "intern" nil]] (found code (str "intern data/Option\n" code))))
    (is (= [[:locked "intern" nil]] (found code (swap code "intern data/Result\n" ""))))))

(deftest a-new-way-to-fail
  (testing "a raise for one input only"
    (is (= [[:proposed "raise" "unread"]]
           (found code (swap code "function unread(a: Integer): Integer\ndo\n"
                             "function unread(a: Integer): Integer\ndo\n  if a = 7 then raise \"no\" end\n")))))
  (testing "the same raise, for more"
    (is (= [[:proposed "raise" "biggest"]] (found code (swap code "if a < 0 then\n    raise" "if a < 50 then\n    raise")))))
  (testing "the same raise, in the `else` of a chain whose conditions changed"
    (let [old "function f(n: Integer): Integer
do
  if n > 9 then
    result := 1
  elseif n > 0 then
    result := 2
  else
    raise \"low\"
  end
end
"]
      (is (= [[:proposed "raise" "f"]] (found old (swap old "n > 0" "n > 5"))))))
  (testing "a rescue"
    (is (= [[:proposed "rescue" "unread"]]
           (found code (swap code "function unread(a: Integer): Integer\ndo\n  result := a\n"
                             "function unread(a: Integer): Integer\ndo\n  result := a\nrescue\n  print(1)\n")))))
  (testing "an effect, its own or through a new private routine"
    (is (= [[:proposed "effect" "unread"]]
           (found code (swap code "function unread(a: Integer): Integer\ndo\n"
                             "function unread(a: Integer): Integer\ndo\n  sleep(1)\n"))))
    (is (= #{[:proposed "effect" "Square.quiet"] [:proposed "effect" "Square.grow"]}
           (set (found code (-> code
                                (swap "private feature\n" "private feature\n  quiet() do sleep(1) end\n")
                                (swap "    side := side + helper(by)" "    quiet()\n    side := side + helper(by)"))))))))

(deftest what-is-gone-is-locked
  (is (= [[:locked "gone" "unread"]]
         (found code (swap code "function unread(a: Integer): Integer\ndo\n  result := a\nend\n" ""))))
  (is (= [[:locked "private" "Square.grow"]]
         (found code (-> code
                         (swap "  grow(by: Quantity)\n  do\n    side := side + helper(by)\n  ensure\n    grown: side >= old side\n  end\n" "")
                         (swap "private feature\n" "private feature\n  grow(by: Quantity)\n  do\n    side := side + helper(by)\n  ensure\n    grown: side >= old side\n  end\n")))))
  (testing "a private routine is not, unless something reads it"
    (is (= [[:proposed "gone" "Square.sound"] [:proposed "invariant" "Square"]]
           (sort-by second (found code (-> code
                                           (swap "  sound(): Boolean\n  do\n    result := side > 0\n  end\n" "")
                                           (swap "positive: sound()" "positive: side > 0"))))))
    (is (= [] (found code (-> code
                              (swap "  helper(n: Integer): Integer\n  require\n    some: n > 0\n  do\n    result := n\n  end\n" "")
                              (swap "helper(by)" "by")))))))

(deftest the-file-as-a-whole
  (is (= [[:locked "statements" nil]] (found code (swap code "print(biggest(1, 2))" "print(biggest(1, 3))"))))
  (is (= [[:locked "statements" nil]] (found code (swap code "print(biggest(1, 2))\n" "")))))

(deftest what-is-free
  (doseq [[what new]
          {"a body" (swap code "side := side + helper(by)" "side := helper(by) + side")
           "a loop's invariant" (swap code "low: i >= 0" "low: i >= 0 and i <= 3")
           "a new assert" (swap code "  result := max_of(a, b)" "  assert b < 100\n  result := max_of(a, b)")
           "clauses in another order" (swap code "  small: a < 100\n  other: b < 100\n" "  other: b < 100\n  small: a < 100\n")
           "a label" (swap code "other: b < 100" "second: b < 100")
           "a new lemma" (str code "\nlemma more(n: Integer)\ndo\nensure\n  same: n = n\nend\n")
           "a new private routine" (swap code "private feature\n" "private feature\n  tiny(): Integer do result := 1 end\n")
           "a new private field" (swap code "  spare: Integer\n" "  spare: Integer\n  spare2: Integer\n")
           "a private field gone" (swap code "  spare: Integer\n" "")}]
    (testing what (is (= [] (found code new)))))
  (testing "a parameter's name"
    (is (= [] (found "function f(n: Integer): Integer
require
  low: n > 0
do
  if n > 9 then raise \"big\" end
  assert n > 0
  result := n
ensure
  same: result = n
end
" "function f(size: Integer): Integer
require
  low: size > 0
do
  if size > 9 then raise \"big\" end
  assert size > 0
  result := size
ensure
  same: result = size
end
")))))

(deftest a-parameter-does-not-take-a-field-s-place
  (let [old "class A
feature
  x: Integer
  f(n: Integer): Integer
  require
    low: x > 0
  do
    result := n
  end
end
"]
    (is (= [[:locked "require" "A.f"]]
           (found old (-> old (swap "f(n: Integer)" "f(x: Integer)") (swap "result := n" "result := x")))))))

(deftest reports
  (let [new (-> code (swap "  small: a < 100\n" "  small: a < 100\n  odd: a > b\n")
                (swap "helper(by)" "by"))
        cs (compared code new)
        text (with-out-str (cc/print-report "new.nex" cs))]
    (is (= 1 (cc/exit-status cs)))
    (is (= 0 (cc/exit-status (compared code code))))
    (is (str/includes? text "new.nex: 1 change to decide"))
    (is (str/includes? text "  LOCKED    biggest, line 27\n            + require odd: a > b\n            accepts less"))
    (is (str/includes? text "  free: the body of grow (Square)"))
    (let [j (json/read-str (cc/write (cc/report-json cs "old.nex" "new.nex")))]
      (is (= ["nex-contracts" 1 "old.nex" "new.nex" "to-decide"]
             (map j ["format" "version" "baseline" "candidate" "status"])))
      (is (= {"level" "locked" "change" "require" "unit" "biggest" "title" "biggest" "line" 27 "gone" false
              "removed" [] "added" ["require odd: a > b"] "direction" "accepts-less" "example" nil}
             (dissoc (first (get j "changes")) "text"))))))

(deftest files-that-cannot-be-compared
  (is (thrown-with-msg? Exception #"no such file: /no/such.nex" (cc/compare-files "/no/such.nex" "/no/such.nex")))
  (is (thrown? Exception (compared code "function f(\n")))
  (is (thrown-with-msg? Exception #"Two files" (cc/parse-args ["a.nex"])))
  (is (thrown-with-msg? Exception #"Unknown option" (cc/parse-args ["a.nex" "b.nex" "--what"]))))

(deftest a-copy-kept-elsewhere-finds-what-it-interns
  (let [dir (io/file (System/getProperty "java.io.tmpdir") (str "nex_contracts_" (System/nanoTime)))
        there (io/file dir "there") apart (io/file dir "apart")]
    (try
      (.mkdirs there) (.mkdirs apart)
      (spit (io/file there "Gate.nex") "class Gate\nfeature\n  open() do sleep(1) end\nend\n")
      (let [old "intern Gate\nfunction f(g: Gate) do print(1) end\n"
            new "intern Gate\nfunction f(g: Gate) do g.open end\n"]
        (spit (io/file there "new.nex") new)
        (spit (io/file apart "old.nex") old)
        (is (= [[:proposed "effect" "f"]]
               (mapv (juxt :level :change :unit)
                     (cc/to-decide (cc/compare-files (.getPath (io/file apart "old.nex"))
                                                     (.getPath (io/file there "new.nex"))))))))
      (finally
        (doseq [f (reverse (file-seq dir))] (.delete ^java.io.File f))))))
