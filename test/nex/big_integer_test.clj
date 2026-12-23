(ns nex.big-integer-test
  "math/Big_Integer (lib/math/big_integer.nex): whole numbers of any size
   over java.math.BigInteger (docs/proposals/unbounded-contracts.md, step 3).
   Behaviour is asserted on both backends.

   1. The proposal's example, and each feature.
   2. Random numbers of up to 80 digits, each operation checked against
      Clojure's own BigInteger arithmetic.
   3. The preconditions: a zero divisor, text that is no number, an
      Integer that does not fit, a power too large.
   4. Comparable, equals and hash: sorting, a Set, a Map key.
   5. Bugs found on the way, each fixed in Nex itself:
      - a class interned by path (`intern math/Big_Integer`) could not read
        another object's private field;
      - inside `with \"java\"`, the interpreter ran Integer's `abs` for a
        Java BigInteger's own `abs()`;
      - `nex check` stopped on an object with a field that is a Java
        BigInteger, or that holds Integer.MIN."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nex.check :as check]
            [nex.eval :as e]))

(defn- run-backend
  [code interpret?]
  (let [f (java.io.File/createTempFile "big_integer" ".nex")]
    (try
      (spit f code)
      (let [out (with-out-str (e/eval-file (.getPath f) {:interpret? interpret?}))]
        (is (not (str/includes? out "falling back to the tree-walking interpreter"))
            (str "compiled backend declined this program:\n" out))
        (str/split-lines (str/trim-newline out)))
      (finally (.delete f)))))

(defn- both
  "Printed output lines of CODE (after `intern math/Big_Integer`), asserted
   identical on both backends."
  [code]
  (let [code (str "intern math/Big_Integer\n\n" code)
        compiled (run-backend code false)
        interpreted (run-backend code true)]
    (is (= interpreted compiled) "compiled and interpreted output must agree")
    compiled))

(defn- unquote-line [s]
  (if (and (str/starts-with? s "\"") (str/ends-with? s "\""))
    (subs s 1 (dec (count s)))
    s))

;; ---------------------------------------------------------------------------
;; 1. Features

(deftest the-proposals-example
  (is (= ["265252859812191058636308480000000"]
         (both "let f := create Big_Integer.from_integer(1)
across 1 |..| 30 as i do
  f := f * create Big_Integer.from_integer(i)
end
print(f)"))))

(deftest each-feature
  (is (= ["-123456789012345678901234567883"
          "-123456789012345678901234567897"
          "-864197523086419752308641975230"
          "-17636684144620811271604938270"
          "0"
          "-1881676372353657772546716040589641726257477229849409426207693797722198701224860897069000"
          "123456789012345678901234567890"
          "123456789012345678901234567890"
          "-1" "7" "97"
          "true" "false" "false" "true" "8"
          "-1.2345678901234568E29"
          "\"-123456789012345678901234567890\""
          "true" "true" "false"]
         (both "let a := create Big_Integer.from_string(\"-123456789012345678901234567890\")
let b := create Big_Integer.from_integer(7)
print(a + b)
print(a - b)
print(a * b)
print(a / b)
print(a % b)
print(a ^ 3)
print(a.negated)
print(a.abs)
print(a.sign)
print(a.gcd(b))
print(a.bit_length)
print(a < b)
print(a > b)
print(a.fits_integer)
print(b.fits_integer)
print(b.to_integer + 1)
print(a.to_real)
print(a.to_string)
print(a = create Big_Integer.from_string(\"-123456789012345678901234567890\"))
print(a.is_zero = false and (a - a).is_zero)
print(is_integer_text(\"12a\"))"))))

(deftest the-constants
  (is (= ["0" "1" "2" "10" "true" "true" "false" "100"]
         (both "print(Big_Integer.ZERO)
print(Big_Integer.ONE)
print(Big_Integer.TWO)
print(Big_Integer.TEN)
print(Big_Integer.ONE == Big_Integer.ONE)
print(Big_Integer.ONE = create Big_Integer.from_integer(1))
print(Big_Integer.ONE == create Big_Integer.from_integer(1))
print(Big_Integer.TEN * Big_Integer.TEN)"))))

(deftest integer-limits-and-rounding
  (testing "past the Integer limits, and back"
    (is (= ["9223372036854775808" "false" "-9223372036854775808" "true" "-9223372036854775808"]
           (both "let max := create Big_Integer.from_integer(Integer.MAX)
let one := create Big_Integer.from_integer(1)
print(max + one)
print((max + one).fits_integer)
print((max + one).negated)
print((max + one).negated.fits_integer)
print((max + one).negated.to_integer)"))))
  (testing "`/` and `%` round toward zero, as Integer's do"
    (is (= ["-3" "-1" "3" "-1" "-3" "1"]
           (both "let seven := create Big_Integer.from_integer(7)
let two := create Big_Integer.from_integer(2)
print(seven.negated / two)
print(seven.negated % two)
print(seven.negated / two.negated)
print(seven.negated % two.negated)
print(seven / two.negated)
print(seven % two.negated)")))))

(deftest java-values
  (is (= ["true" "12345678901234567890"]
         (both "import java.math.BigInteger

let raw: Any := nil
with \"java\" do
  raw := BigInteger.new(\"12345678901234567890\")
end
print(is_java_big_integer(raw))
let b := create Big_Integer.from_java(raw)
print(create Big_Integer.from_java(b.to_java))"))))

;; ---------------------------------------------------------------------------
;; 2. Random numbers, against Clojure's BigInteger

(defn- random-big [^java.util.Random r]
  (case (.nextInt r 6)
    0 (biginteger 0)
    1 (biginteger (- (.nextInt r 21) 10))
    2 (biginteger (if (.nextBoolean r) Long/MAX_VALUE Long/MIN_VALUE))
    (let [digits (inc (.nextInt r 80))
          s (apply str (inc (.nextInt r 9)) (repeatedly (dec digits) #(.nextInt r 10)))]
      (biginteger (if (.nextBoolean r) (str "-" s) s)))))

(deftest random-numbers-follow-biginteger
  (let [r (java.util.Random. 11)
        pairs (vec (repeatedly 60 #(vector (random-big r) (random-big r) (.nextInt r 6))))
        expected (vec (mapcat (fn [[^BigInteger a ^BigInteger b n]]
                                (concat
                                 [(.add a b) (.subtract a b) (.multiply a b)]
                                 (if (zero? (.signum b))
                                   ["-" "-"]
                                   [(.divide a b) (.remainder a b)])
                                 [(.pow a n) (.gcd a b) (.negate a) (.abs a)
                                  (.signum a) (Integer/signum (.compareTo a b)) (.equals a b)
                                  (< (.bitLength a) 64) (.bitLength (.abs a))]))
                              pairs))
        ;; The numbers in arrays and one loop: a statement for each made
        ;; the compiled program's method too large for the JVM.
        quoted (fn [xs] (str "[" (str/join ", " (map #(str "\"" % "\"") xs)) "]"))
        program (str "let xs := " (quoted (map first pairs)) "\n"
                     "let ys := " (quoted (map second pairs)) "\n"
                     "let ns := [" (str/join ", " (map #(nth % 2) pairs)) "]\n"
                     "across 0 |..| xs.length - 1 as i do
  let a := create Big_Integer.from_string(xs.get(i))
  let b := create Big_Integer.from_string(ys.get(i))
  print(a + b)
  print(a - b)
  print(a * b)
  if b.is_zero then
    print(\"-\")
    print(\"-\")
  else
    print(a / b)
    print(a % b)
  end
  print(a ^ ns.get(i))
  print(a.gcd(b))
  print(a.negated)
  print(a.abs)
  print(a.sign)
  print(a.compare(b))
  print(a = b)
  print(a.fits_integer)
  print(a.bit_length)
end")
        got (mapv unquote-line (both program))]
    (is (= (count expected) (count got)))
    (doseq [[e g] (map vector expected got)]
      (is (= (str e) g)))))

;; ---------------------------------------------------------------------------
;; 3. Preconditions

(deftest preconditions
  (doseq [[code label] [["let z := create Big_Integer.from_integer(0)\nprint(z.negated / z)" "divisor_not_zero"]
                        ["let z := create Big_Integer.from_integer(0)\nprint(z % z)" "divisor_not_zero"]
                        ["print(create Big_Integer.from_string(\"12a\"))" "digits"]
                        ["print(create Big_Integer.from_string(\"+12\"))" "digits"]
                        ["print(create Big_Integer.from_string(\"\"))" "digits"]
                        ["let b := create Big_Integer.from_string(\"9223372036854775808\")\nprint(b.to_integer)" "fits"]
                        ["let b := create Big_Integer.from_integer(2)\nprint(b ^ 500001)" "not_too_large"]
                        ["let b := create Big_Integer.from_integer(2)\nprint(b ^ (-1))" "not_negative"]
                        ["print(create Big_Integer.from_java(5))" "big_integer"]]]
    (is (= [(str "\"" label "\"")]
           (both (str "do\n  " (str/replace code "\n" "\n  ")
                      "\nrescue\n  print(exception.to_string.substring(exception.to_string.index_of(\": \") + 2, exception.to_string.length))\nend")))
        code))
  (testing "a power at the limit, and of 1 and -1, which never grow"
    (is (= ["500001" "1" "-1"]
           (both "let b := create Big_Integer.from_integer(2)
print((b ^ 500000).bit_length)
print((create Big_Integer.from_integer(1)) ^ 2147483647)
print((create Big_Integer.from_integer(-1)) ^ 2147483647)")))))

;; ---------------------------------------------------------------------------
;; 4. Comparable, equals and hash

(deftest ordering-and-equality
  (is (= ["[-123456789012345678901234567890, -2, 3]"
          "2"
          "\"big\""
          "true"]
         (both "let a := create Big_Integer.from_string(\"-123456789012345678901234567890\")
let xs := [create Big_Integer.from_integer(3), create Big_Integer.from_integer(-2), a]
print(xs.sort)
let s := create Set[Big_Integer].from_array([create Big_Integer.from_integer(5), create Big_Integer.from_string(\"5\")])
s.add(create Big_Integer.from_integer(6))
print(s.size)
let m := create Map[Big_Integer, String]
m.put(create Big_Integer.from_string(\"99999999999999999999\"), \"big\")
print(m.get(create Big_Integer.from_string(\"99999999999999999999\")))
print(a.hash = (create Big_Integer.from_string(\"-123456789012345678901234567890\")).hash)"))))

;; ---------------------------------------------------------------------------
;; 5. Bugs found on the way

(deftest a-class-interned-by-path-reads-its-own-private-fields
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory "intern_path" (make-array java.nio.file.attribute.FileAttribute 0)))
        lib (io/file dir "lib" "geo")
        main (io/file dir "main.nex")]
    (try
      (.mkdirs lib)
      (spit (io/file lib "box.nex") "class Box
  private feature
    v: Integer
create
  make(n: Integer)
  do
    v := n
  end
feature
  same(other: Box): Boolean
  do
    result := v = other.v
  end

  moved(other: Box): Box
  do
    result := create Box.make(v + other.v)
  end

  shown(): Integer
  do
    result := v
  end
end
")
      (spit main "intern geo/Box

let a := create Box.make(3)
print(a.same(create Box.make(3)))
print(a.moved(a).shown)
")
      (doseq [interpret? [false true]]
        (is (= "true\n6\n" (with-out-str (e/eval-file (.getPath main) {:interpret? interpret?})))
            (if interpret? "interpreted" "compiled")))
      (testing "a client still cannot read it"
        (spit main "intern geo/Box

let a := create Box.make(3)
print(a.v)
")
        (is (thrown-with-msg? Exception #"`v` is not a feature of Box"
                              (e/eval-file (.getPath main) {}))))
      (finally
        (doseq [f (reverse (file-seq dir))] (.delete ^java.io.File f))))))

(deftest a-java-big-integer-in-with-java-is-java
  (is (= ["\"java.math.BigInteger 5 7\""]
         (both "import java.math.BigInteger

let shown: String := \"\"
with \"java\" do
  let x: Any := BigInteger.valueOf(-5)
  let y: Any := x.abs()
  shown := y.getClass().getName() + \" \" + y.toString() + \" \" + y.max(BigInteger.valueOf(7)).toString()
end
print(shown)"))))

(deftest nex-check-reads-any-integer-field
  (let [f (java.io.File/createTempFile "check_fields" ".nex")]
    (try
      (spit f "import java.math.BigInteger

class Holder
  feature
    big: Any
    least: Integer
create
  make()
  do
    least := Integer.MIN
    with \"java\" do
      big := BigInteger.new(\"123456789012345678901234567890\")
    end
  end
feature
  twice(n: Integer): Integer
  require
    small: n > -1000 and n < 1000
  do
    result := n * 2
  ensure
    doubled: result = n + n
  end
end
")
      (let [out (with-out-str
                  (is (zero? (check/check-file (.getPath f) {:allow-effects? true :seed 1 :sequences 10}))))]
        (is (str/includes? out "class Holder")))
      (finally (.delete f)))))
