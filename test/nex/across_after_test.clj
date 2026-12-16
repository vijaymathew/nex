(ns nex.across-after-test
  "`across xs as x after seen` (docs/proposals/static-contracts.md, step
   10d): SEEN holds, in order, the elements the body has finished with, for
   the loop's invariant, and can be used nowhere else. Run on both backends."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.walk :as walk]
            [nex.contracts :as contracts]
            [nex.eval :as e]
            [nex.fmt :as fmt]
            [nex.parser :as p]))

(defn- run-backend
  "Printed output of CODE, and the message of the error it stops with, if
   any, on one backend."
  [code interpret? opts]
  (let [f (java.io.File/createTempFile "across_after" ".nex")]
    (try
      (spit f code)
      (let [failure (atom nil)
            out (with-out-str
                  (try
                    (e/eval-file (.getPath f) (assoc opts :interpret? interpret?))
                    (catch Exception ex (reset! failure (ex-message ex)))))]
        (is (not (str/includes? out "falling back to the tree-walking interpreter"))
            (str "compiled backend declined this program:\n" out))
        {:out (str/split-lines (str/trim-newline out)) :error @failure})
      (finally (.delete f)))))

(defn- both
  "What CODE does on the compiled backend, asserted to be what it does on
   the interpreter."
  ([code] (both code {}))
  ([code opts]
   (let [compiled (run-backend code false opts)]
     (is (= (run-backend code true opts) compiled) "compiled and interpreted runs must agree")
     compiled)))

(defn- type-errors
  "The type errors that stop CODE, as one string, or nil."
  [code]
  (let [f (java.io.File/createTempFile "across_after" ".nex")]
    (try
      (spit f code)
      (with-out-str (e/eval-file (.getPath f)))
      nil
      (catch clojure.lang.ExceptionInfo ex
        (str (ex-message ex) " " (pr-str (ex-data ex))))
      (finally (.delete f)))))

(def ^:private only-in-invariant
  #"`seen` names the elements the `across` has finished with: it can be used only in the loop's invariant")

;; ---------------------------------------------------------------------------
;; What SEEN holds

(deftest seen-holds-the-finished-elements-in-order
  (testing "an invariant that holds at every pass"
    (is (= {:out ["9"] :error nil}
           (both "let largest := 0
let count := 0
across [3, 9, 4] as x after seen
invariant
  so_far: seen.all(fn (y: Integer): Boolean => y <= largest)
  counted: seen.length = count
  in_order: seen.is_empty or seen.get(0) = 3
do
  if x > largest then
    largest := x
  end
  count := count + 1
end
print(largest)"))))
  (testing "empty when the loop starts, and gains each element after its pass"
    (let [{:keys [out error]} (both "across [1, 2, 3] as x after seen
invariant
  fewer_than_two: seen.length < 2
do
  print(x)
end")]
      ;; checked before each pass: before the third, seen is [1, 2]
      (is (= ["1" "2"] out))
      (is (re-find #"Loop invariant violation: fewer_than_two" error))))
  (testing "the last element is the one the body last finished with"
    (is (= {:out ["30"] :error nil}
           (both "let last := 0
across [10, 20, 30] as x after seen
invariant
  last_one: seen.is_empty or seen.get(seen.length - 1) = last
do
  last := x
end
print(last)")))))

(deftest seen-works-with-whatever-across-does
  (testing "Strings, Sets, Maps and cursors"
    (is (= {:out ["#h" "#é" "3" "4" "\"a\"" "#x" "#y"] :error nil}
           (both "across \"hé\" as c after seen
invariant
  chars: seen.length <= 2 and (seen.is_empty or seen.get(0) = #h)
do
  print(c)
end
across #{3, 4} as e after done
invariant
  each: done.all(fn (v: Integer): Boolean => v > 2)
do
  print(e)
end
across {\"a\": 1} as entry after got
invariant
  one: got.length <= 1 and got.all(fn (m: Map_Entry[String, Integer]): Boolean => m.value = 1)
do
  print(entry.key)
end
let c: Cursor[Char] := \"xy\".cursor()
across c as ch after seen
invariant
  at_most: seen.length <= 2
do
  print(ch)
end"))))
  (testing "a class of the program's own, and a generic function"
    (is (= {:out ["1" "\"b\""] :error nil}
           (both "class Stack_Cursor [G]
inherit Cursor[G]
create
  make(data: Array[G])
    do
      items := data
      pos := data.length - 1
    end
feature
  items: Array[G]
  pos: Integer
  start()
    do
      pos := items.length - 1
    end
  item(): G
    do
      result := items.get(pos)
    end
  next()
    do
      pos := pos - 1
    end
  at_end(): Boolean
    do
      result := pos < 0
    end
end

class Stack [G]
inherit Iterable[G]
create
  make()
    do
      items := []
    end
feature
  items: Array[G]
  push(v: G)
    do
      items.add(v)
    end
  cursor(): Cursor[G]
    do
      result := create Stack_Cursor[G].make(items)
    end
end

function last_seen[T](xs: Iterable[T], fallback: T): T
  do
    result := fallback
    across xs as v after seen
    invariant
      result_is_last: seen.is_empty or seen.get(seen.length - 1) = result
    do
      result := v
    end
  end

let s: Stack[Integer] := create Stack[Integer].make()
s.push(1)
s.push(2)
s.push(3)
print(last_seen(s, 0))
print(last_seen([\"a\", \"b\"], \"\"))"))))
  (testing "SEEN is typed by what the loop goes over"
    (is (= {:out ["30"] :error nil}
           (both "let total := 0
across [10, 20] as x after seen
invariant
  first: seen.is_empty or seen.get(0) + 1 = 11
do
  total := total + x
end
across [\"ab\", \"c\"] as w after seen
invariant
  words: seen.all(fn (s: String): Boolean => s.to_upper.length = s.length)
do
  total := total + 0
end
print(total)")))))

(deftest a-pass-that-fails-adds-nothing
  (is (= {:out ["3" "1"] :error nil}
         (both "let tries := 0
let finished := 0
across [1, 2, 3] as x after seen
invariant
  each_once: seen.length = finished
do
  if x = 2 and tries = 0 then
    tries := tries + 1
    raise \"again\"
  end
  finished := finished + 1
rescue
  retry
end
print(finished)
print(tries)"))))

(deftest nested-loops-may-use-the-same-name
  (is (= {:out ["4" "5"] :error nil}
         (both "across [1, 2] as x after done
invariant
  outer: done.length <= 2
do
  across [3] as y after done
  invariant
    inner: done.length <= 1
  do
    print(x + y)
  end
end"))))

;; ---------------------------------------------------------------------------
;; Where SEEN can be used

(deftest seen-can-be-used-only-in-the-invariant
  (testing "in the body"
    (is (re-find only-in-invariant
                 (type-errors "across [1] as x after seen
do
  print(seen.length)
end"))))
  (testing "in a fn the body makes"
    (is (re-find only-in-invariant
                 (type-errors "across [1] as x after seen
do
  let f := fn (): Integer => seen.length
  print(f())
end"))))
  (testing "assigned in the body"
    (is (re-find only-in-invariant
                 (type-errors "across [1] as x after seen
do
  seen := [2]
end"))))
  (testing "a name it shadows is not seen in the body either"
    (is (re-find only-in-invariant
                 (type-errors "let seen := 5
across [1] as x after seen
invariant
  ok: seen.length >= 0
do
  print(seen + x)
end"))))
  (testing "an inner loop's invariant is in the outer loop's body"
    (is (re-find #"`done` names the elements"
                 (type-errors "across [1] as x after done
do
  across [2] as y
  invariant
    ok: done.length >= 0
  do
    print(y)
  end
end"))))
  (testing "after the loop it is gone, and what it shadowed is back"
    (is (re-find #"Undefined variable: seen"
                 (type-errors "across [1] as x after seen
invariant
  ok: seen.length >= 0
do
  print(x)
end
print(seen)")))
    (is (= {:out ["1" "5"] :error nil}
           (both "let seen := 5
across [1] as x after seen
invariant
  ok: seen.length >= 0
do
  print(x)
end
print(seen)"))))
  (testing "its elements are of the collection's type"
    (is (re-find #"Cannot compare Integer with String"
                 (type-errors "across [1] as x after seen
invariant
  wrong: seen.is_empty or seen.get(0) = \"a\"
do
  print(x)
end")))))

(deftest after-is-a-keyword-only-there
  (testing "an ordinary name elsewhere"
    (is (= {:out ["3" "1"] :error nil}
           (both "let after := 3
print(after)
across [1] as x do
  print(x)
end"))))
  (testing "another word in its place"
    (is (re-find #"Expected 'after' or 'do' after `across \.\.\. as <name>`, got 'before'"
                 (try (p/ast "across [1] as x before seen do print(x) end") nil
                      (catch Exception ex (str (ex-message ex) " " (pr-str (ex-data ex))))))))
  (testing "the element's own name"
    (is (re-find #"need a name other than the element's"
                 (try (p/ast "across [1] as x after x do print(x) end") nil
                      (catch Exception ex (str (ex-message ex) " " (pr-str (ex-data ex)))))))))

;; ---------------------------------------------------------------------------
;; --skip-contracts, and the formatter

(defn- contract-only? [ast]
  (let [found (atom false)]
    (walk/postwalk #(do (when (and (map? %) (:contract-only %)) (reset! found true)) %) ast)
    @found))

(deftest without-contracts-seen-is-not-built
  (let [code "across [1, 2] as x after seen
invariant
  never: seen.length > 5
do
  print(x)
end"]
    (is (contract-only? (p/ast code)))
    (is (not (contract-only? (contracts/without-contract-only (p/ast code)))))
    (testing "and the program runs as it would with them"
      (is (= {:out ["1" "2"] :error nil} (both code {:skip-contracts? true}))))))

(deftest the-formatter-keeps-after
  (let [code "across [3, 9, 4] as x after seen
invariant
  small: seen.all(fn (y: Integer): Boolean => y < 10)
do
  print(x)
end
"]
    (is (= code (fmt/format-code code))))
  (testing "printed from the tree, as in a fn a message shows"
    (let [f (-> (p/ast "let f := fn (xs: Array[Integer]): Integer do
  across xs as x after seen
  invariant
    ok: seen.length >= 0
  do
    result := result + x
  end
end")
                :statements first :value)
          printed (fmt/format-expression f)]
      (is (str/includes? printed "across xs as x after seen") printed)
      (is (not (str/includes? printed "seen.add")) printed)
      (is (not (str/includes? printed "__across")) printed))))
