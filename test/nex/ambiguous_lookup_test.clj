(ns nex.ambiguous-lookup-test
  "What an ambiguous inherited name means on an object, by the type it is
   used as (Definition §4.9, §5.4). `class C inherit A, B`, where A and B
   each declare an `f` of their own, holds both: `c.f` is a compile error
   (nex.name-clash-test), and with `let b: B := c`, `b.f` is B's `f` and
   `b.x` B's `x`. Both used to be A's, the first parent's, which could even
   be of another type.

   1. The rule itself, on both backends: calls, field reads and writes, in
      each place a receiver's type can come from.
   2. An heir that redefines the name still wins, and a diamond is still
      resolved through the first parent.
   3. nex.clashes, which says which names are ambiguous where a program
      runs, agrees with the type checker over random hierarchies.
   4. Random hierarchies run on both backends give what a model of the rule
      says."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [nex.check :as check]
            [nex.clashes :as clashes]
            [nex.eval :as e]
            [nex.parser :as p]
            [nex.repl :as repl]
            [nex.typechecker :as tc]))

(defn- run-file [path opts]
  (str/split-lines (str/trim-newline (with-out-str (e/eval-file path opts)))))

(defn- run [code opts]
  (let [f (java.io.File/createTempFile "ambiguous_lookup" ".nex")]
    (try
      (spit f code)
      (run-file (.getPath f) opts)
      (finally (.delete f)))))

(defn- both
  "Printed output of CODE, asserted identical on both backends."
  [code]
  (let [compiled (run code {})]
    (is (= (run code {:interpret? true}) compiled) "compiled and interpreted output must agree")
    compiled))

(def ^:private a-and-b
  "class A
  feature
    x: Integer
    f(): Integer do result := 1 end
    add(n: Integer): Integer do result := n + 100 end
  create
    make() do this.x := 10 end
end

class B
  feature
    x: Integer
    f(): String do result := \"two\" end
    add(n: Integer): Integer do result := n + x end
    own(): String do result := f + this.f + x.to_string end
    raise_x(o: B) do o.x := o.x + 1 end
    me(): B do result := this end
  create
    make() do this.x := 20 end
end

class C inherit A, B
  create
    build()
      do
        A.make()
        B.make()
      end
end

")

(deftest the-type-an-object-is-used-as-says-which
  (testing "a call, of any result type, with and without arguments, and a field"
    (is (= ["1" "\"two\"" "\"two!\"" "101" "21" "10" "20" "\"twotwo20\""]
           (both (str a-and-b "
let c := create C.build()
let a: A := c
let b: B := c
print(a.f)
print(b.f)
let s: String := b.f
print(s + \"!\")
print(a.add(1))
print(b.add(1))
print(a.x)
print(b.x)
print(b.own)
")))))
  (testing "whichever parent comes first"
    (is (= ["1" "\"two\"" "10" "20"]
           (both (str (str/replace a-and-b "inherit A, B" "inherit B, A") "
let c := create C.build()
let a: A := c
let b: B := c
print(a.f)
print(b.f)
print(a.x)
print(b.x)
")))))
  (testing "a field written through another object is the one of the writer's class"
    (is (= ["21" "10"]
           (both (str a-and-b "
function a_x(a: A): Integer do result := a.x end
function b_x(b: B): Integer do result := b.x end
let c := create C.build()
(create B.make()).raise_x(c)
print(b_x(c))
print(a_x(c))
"))))))

(deftest wherever-the-type-comes-from
  (is (= ["\"two\"" "20" "\"two\"" "\"two\"" "[\"two\", \"two\"]" "\"two20\"" "\"two\"" "\"two\"" "20" "\"two\"" "\"two\""]
         (both (str a-and-b "
class Box [T -> B]
  feature
    v: T
    show(): String do result := v.f + v.x.to_string end
  create
    make(v: T) do this.v := v end
end

class Holder
  feature
    b: B
    text(): String do result := b.f end
  create
    make(b: B) do this.b := b end
end

function call_f(b: B): String
  do
    result := b.f
  end

function get_x(b: B): Integer
  do
    result := b.x
  end

let c := create C.build()
let b: B := c
print(call_f(c))
print(get_x(c))
print(b.me.f)
print((create Holder.make(c)).b.f)
let xs: Array[B] := [c, b]
print(xs.map(fn (o: B): String => o.f))
print((create Box[C].make(c)).show)
print((create Holder.make(c)).text)
let q: ?B := c
print(q?.f)
match b of
  B(x as v) then print(v)
end
across xs as y do print(y.f) end
")))))

(deftest contracts-hold-on-the-routine-that-runs
  (is (= ["\"Precondition violation: pos\"" "4" "\"Postcondition violation: small\""
          "\"Class invariant violation: z_ok\""]
         (both "class A
  feature
    f(n: Integer): Integer do result := 0 end
end

class B
  feature
    f(n: Integer): Integer
      require
        pos: n > 0
      do
        result := n + 1
        spoil(n)
      ensure
        small: result < 10
      end
    spoil(n: Integer) do let m := n end
end

class C inherit A, B
  feature
    z: Integer
    spoil(n: Integer) do if n = 5 then z := 1 end end
  invariant
    z_ok: z = 0
end

let c := create C
let b: B := c
do print(b.f(0)) rescue print(exception.to_string) end
print(b.f(3))
do print(b.f(20)) rescue print(exception.to_string) end
do print(b.f(5)) rescue print(exception.to_string) end
"))))

(deftest a-redefinition-between-still-wins
  (is (= ["\"B2\"" "\"B2\"" "1" "\"C2\"" "\"C2\"" "\"C2\""]
         (both "class A
  feature f(): String do result := \"A\" end
  n(): Integer do result := 1 end
end
class B
  feature f(): String do result := \"B\" end
  n(): Integer do result := 2 end
end
class B2 inherit B
  feature f(): String do result := \"B2\" end
end
class C inherit A, B2
end
class C2 inherit C
  feature f(): String do result := \"C2\" end
end
let c := create C
let b: B := c
let b2: B2 := c
let a: A := c
print(b.f)
print(b2.f)
print(a.n)
let c2 := create C2
b := c2
b2 := c2
print(b.f)
print(b2.f)
print(c2.f)
"))))

(deftest a-diamond-is-one-routine
  (testing "the first parent's version, however the object is used: one origin"
    (is (= ["1" "1" "1"]
           (both "class R
  feature f(): Integer do result := 1 end
end
class X inherit R
end
class Y inherit R
  feature f(): Integer do result := 2 end
end
class C inherit X, Y
end
let c := create C
let y: Y := c
let r: R := c
print(c.f)
print(y.f)
print(r.f)
")))))

(deftest a-deferred-routine-s-stand-in
  (testing "B's `f` is deferred, so A's stands in for it, for B's own code too"
    (is (= ["1" "1" "1"]
           (both "class A
  feature f(): Integer do result := 1 end
end
deferred class B
  feature
    f(): Integer deferred
    g(): Integer do result := f end
end
class C inherit A, B
end
let c := create C
let a: A := c
let b: B := c
print(a.f)
print(b.f)
print(b.g)
")))))

(deftest both-fields-count-in-equality
  (is (= ["false" "2" "true" "1"]
         (both "class A
  feature x: Integer
end
class B
  feature
    x: Integer
    up() do x := x + 1 end
end
class C inherit A, B
end
let c := create C
let d := create C
d.up
print(c = d)
print(#{c, d}.size)
c.up
print(c = d)
print(#{c, d}.size)
"))))

(deftest parents-with-constructors-of-one-name
  (testing "a class with its own constructor may inherit two `make`s: the compiled class would not load"
    (is (= ["\"a\"" "\"b\""]
           (both "class A
  create make() do print(\"a\") end
end
class B
  create make() do print(\"b\") end
end
class C inherit A, B
  create
    build()
      do
        A.make()
        B.make()
      end
end
let c := create C.build()
")))))

(deftest in-an-interned-file
  (let [dir (io/file (System/getProperty "java.io.tmpdir") (str "nex-ambiguous-" (System/nanoTime)))
        parts (str/split a-and-b #"(?=\nclass )")]
    (.mkdirs dir)
    (try
      (spit (io/file dir "A.nex") (nth parts 0))
      (spit (io/file dir "B.nex") (str (nth parts 1) "
class Reader
  feature
    read(b: B): String do result := b.f + b.x.to_string end
end

function read_b(b: B): String
  do
    result := b.f + b.add(1).to_string
  end
"))
      (spit (io/file dir "main.nex") (str "intern A
intern B as Bee
" (nth parts 2) "
let c := create C.build()
let b: Bee := c
print(b.f)
print(read_b(c))
"))
      (spit (io/file dir "main.nex") (str/replace (slurp (io/file dir "main.nex")) #"inherit A, B|  B\.make" {"inherit A, B" "inherit A, Bee" "  B.make" "  Bee.make"}))
      (let [path (.getPath (io/file dir "main.nex"))
            compiled (run-file path {})]
        (is (= ["\"two\"" "\"two21\""] compiled))
        (is (= compiled (run-file path {:interpret? true}))))
      (finally
        (doseq [f (reverse (file-seq dir))] (.delete ^java.io.File f))))))

(deftest in-the-repl
  (doseq [backend [:compiled :interpreter]]
    (testing backend
      (let [ctx (repl/init-repl-context)
            before @repl/*repl-backend*]
        (reset! repl/*type-checking-enabled* true)
        (reset! repl/*repl-backend* backend)
        (try
          (let [parts (str/split a-and-b #"(?=\nclass )")
                out (mapv #(with-out-str (repl/eval-code ctx %))
                          [(nth parts 0) (nth parts 1)
                           ;; written before any class inherits both
                           "function call_f(b: B): String\ndo\n  result := b.f\nend"
                           (nth parts 2)
                           "let c := create C.build()"
                           "let b: B := c"
                           "b.f" "b.x" "call_f(c)"])]
            (is (= ["String \"two\"" "Integer 20" "String \"two\""] (mapv str/trim (take-last 3 out))) out))
          (finally
            (reset! repl/*repl-backend* before)
            (reset! repl/*type-checking-enabled* false)
            (reset! repl/*repl-var-types* {})))))))

(deftest nex-check-leaves-ambiguous-routines-out
  (testing "`c.f`, which no program can write, made the program it runs a type error"
    (let [f (java.io.File/createTempFile "ambiguous_check" ".nex")]
      (try
        (spit f "class A
  feature f(n: Integer): Integer do result := n end
  create make() do let a := 1 end
end
class B
  feature f(n: Integer): Integer do result := n end
  create make() do let b := 1 end
end
class C inherit A, B
  feature g(n: Integer): Integer do result := n end
  create build() do A.make() B.make() end
end
")
        (doseq [interpret? [false true]]
          (let [failures (atom nil)
                out (with-out-str
                      (reset! failures (check/check-file (.getPath f) {:seed 1 :sequences 20 :save? false
                                                                       :interpret? interpret?})))]
            (is (= 0 @failures) out)
            (is (str/includes? out "class C") out)))
        (finally (.delete f))))))

;; ---------------------------------------------------------------------------
;; Random hierarchies

(def ^:private class-count 7)

(def ^:private hierarchy-gen
  "Classes K0..K6, each with up to three of the ones before it as parents:
   [{:name :parents :f :x}], :f whether it declares `f` (:deferred, or
   :body) and :x whether it declares `x`, which no ancestor has."
  (gen/fmap
   (fn [rows]
     (reduce (fn [acc [i {:keys [picks f x deferred?]}]]
               (let [parents (vec (distinct (map #(:name (nth acc (mod % i))) (if (zero? i) [] picks))))
                     by-name (into {} (map (juxt :name identity)) acc)
                     ;; a parent that another one already inherits is still fine
                     has-x? (fn has-x? [n] (or (:x (by-name n)) (some has-x? (:parents (by-name n)))))]
                 (conj acc {:name (str "K" i) :parents parents
                            :f (when f (if (and deferred? (empty? parents)) :deferred :body))
                            :x (and x (not-any? has-x? parents))})))
             []
             (map-indexed vector rows)))
   (gen/vector (gen/hash-map :picks (gen/vector (gen/choose 0 100) 0 3)
                             :f (gen/frequency [[3 (gen/return true)] [2 (gen/return false)]])
                             :x gen/boolean
                             :deferred? (gen/frequency [[1 (gen/return true)] [6 (gen/return false)]]))
               class-count)))

(defn- class-text [{:keys [name parents f x]} deferred?]
  (str (when deferred? "deferred ") "class " name
       (when (seq parents) (str " inherit " (str/join ", " parents))) "\n"
       "  feature\n    id_" name "(): Integer do result := 0 end\n"
       (case f
         :body (str "    f(): String do result := \"" name "\" end\n")
         :deferred "    f(): String deferred\n"
         nil "")
       (when x
         (str "    x: Integer\n"
              "    set_" name "() do x := " (inc (parse-long (subs name 1))) " end\n"))
       "end\n\n"))

(defn- tc-ambiguous?
  "Whether the type checker says the use of MEMBER on a CLASS is ambiguous."
  [classes class-name member]
  (let [src (str (apply str (map #(class-text % (= :deferred (:f %))) classes))
                 "function probe(o: " class-name "): Any\n  do\n    result := o." member "\n  end\n")]
    (boolean (some #(and (str/includes? (str (:message %)) "is ambiguous on")
                         (str/includes? (str (:message %)) (str "'" class-name "'")))
                   (:errors (tc/type-check (p/ast src)))))))

(defn- has? [by-name k n]
  (or (get (by-name n) k) (some #(has? by-name k %) (:parents (by-name n)))))

(deftest agrees-with-the-type-checker
  (let [seen (atom {})]
    (doseq [seed (range 60)
            :let [classes (gen/generate hierarchy-gen 10 seed)
                  by-name (into {} (map (juxt :name identity)) classes)
                  defs (into {} (map (juxt :name identity))
                             (:classes (p/ast (apply str (map #(class-text % (= :deferred (:f %))) classes)))))]
            c classes
            [k member] [[:f "f"] [:x "x"]]
            :when (and (next (:parents c)) (has? by-name k (:name c)))]
      (let [expected (tc-ambiguous? classes (:name c) member)]
        (swap! seen update expected (fnil inc 0))
        (is (= expected (contains? (clashes/ambiguous-keys defs (:name c)) [member 0]))
            [seed (:name c) member classes])))
    (is (every? #(< 20 (get @seen % 0)) [true false]) @seen)))

(deftest what-is-not-ambiguous
  (let [keys-of (fn [src] (let [defs (into {} (map (juxt :name identity)) (:classes (p/ast src)))]
                            (clashes/ambiguous-keys defs "C")))]
    (testing "a member of another number of parameters, and only one of several names"
      (is (= #{["f" 0]}
             (keys-of "class A feature f(): Integer do result := 1 end g(): Integer do result := 1 end end
class B feature f(): Integer do result := 1 end g(n: Integer): Integer do result := 1 end end
class C inherit A, B end"))))
    (testing "a field and a routine of no parameters match"
      (is (= #{["f" 0]}
             (keys-of "class A feature f: Integer end
class B feature f(): Integer do result := 1 end end
class C inherit A, B end"))))
    (testing "two deferred routines join into one"
      (is (= #{} (keys-of "deferred class A feature f(): Integer deferred end
deferred class B feature f(): Integer deferred end
deferred class C inherit A, B end"))))
    (testing "a private member takes no part"
      (is (= #{} (keys-of "class A private feature f(): Integer do result := 1 end end
class B feature f(): Integer do result := 1 end end
class C inherit A, B end"))))
    (testing "nor does what an ancestor it does not know may have declared"
      (is (= #{} (keys-of "class A inherit Comparable feature compare(a: Any): Integer do result := 1 end end
class B inherit Comparable feature compare(a: Any): Integer do result := 1 end end
class C inherit A, B end"))))
    (testing "Any's routines are one"
      (is (= #{} (keys-of "class A feature to_string(): String do result := \"\" end end
class B feature to_string(): String do result := \"\" end end
class C inherit A, B end"))))))

(defn- lookup
  "The way from class N to the first class that has K, as Nex looks a name
   up: [N ...]; nil when none does."
  [by-name k n]
  (if (get (by-name n) k)
    [n]
    (some #(when-let [w (lookup by-name k %)] (into [n] w)) (:parents (by-name n)))))

(defn- way [by-name n target]
  (if (= n target)
    [n]
    (some #(when-let [w (way by-name % target)] (into [n] w)) (:parents (by-name n)))))

(defn- used-as
  "The way from class N, used as a TARGET, to the class whose K it has."
  [by-name ambiguous? k n target]
  (if-not (ambiguous? n)
    (lookup by-name k n)
    (let [w (way by-name n target)
          i (first (keep-indexed #(when-not (ambiguous? %2) %1) w))]
      (into (subvec w 0 i) (lookup by-name k (nth w i))))))

(defn- program
  "[source expected-lines] of a program that uses an object of each class of
   CLASSES, which declare no deferred `f`, as each class it inherits from."
  [classes]
  (let [by-name (into {} (map (juxt :name identity)) classes)
        text (apply str (map #(class-text % false) classes))
        defs (into {} (map (juxt :name identity)) (:classes (p/ast text)))
        ambiguous (fn [k] (memoize (fn [n] (contains? (clashes/ambiguous-keys defs n) [(name k) 0]))))
        f? (ambiguous :f)
        x? (ambiguous :x)
        uses (for [{n :name} classes
                   s (map :name classes)
                   :when (way by-name n s)
                   k [:f :x]
                   :when (and (has? by-name k s) (not ((if (= k :f) f? x?) s)))]
               [n s k])]
    [(str text
          (apply str (for [[n s k] (distinct uses)]
                       (str "function get_" n "_" s "_" (name k) "(o: " s "): " (if (= k :f) "String" "Integer")
                            "\n  do\n    result := o." (name k) "\n  end\n")))
          (apply str (for [{n :name} classes]
                       (str "let o_" n " := create " n "\n"
                            (apply str (for [s (map :name classes)
                                             :when (and (:x (by-name s)) (way by-name n s))]
                                         (str "o_" n ".set_" s "\n"))))))
          (apply str (for [[n s k] uses] (str "print(get_" n "_" s "_" (name k) "(o_" n "))\n"))))
     (vec (for [[n s k] uses]
            (let [w (used-as by-name (if (= k :f) f? x?) k n s)
                  c (peek w)]
              (if (= k :f)
                (str "\"" c "\"")
                ;; set_K sets the copy on the first way to K
                (str (if (= w (way by-name n c)) (inc (parse-long (subs c 1))) 0))))))
     (count (filter (fn [[n _ k]] ((if (= k :f) f? x?) n)) uses))]))

(deftest random-hierarchies-run-as-the-model-says
  (let [tested (atom 0)]
    (doseq [batch (partition-all 10 (range 60))
            ;; a run takes a while to start, so ten hierarchies are one program
            :let [programs (for [seed batch]
                             (program (mapv #(cond-> % (= :deferred (:f %)) (assoc :f :body))
                                            (gen/generate hierarchy-gen 10 seed))))
                  renamed (map-indexed
                           (fn [i [src expected n]]
                             (let [r #(str/replace % #"K(\d)" (str "K" "$1" "_" i))]
                               [(-> (r src)
                                    (str/replace #"\"K(\d)_\d+\"" "\"K$1\""))
                                expected n]))
                           programs)
                  source (apply str (map first renamed))
                  expected (vec (mapcat second renamed))]]
      (swap! tested + (reduce + (map #(nth % 2) renamed)))
      (is (= expected (run source {})) "compiled")
      (is (= expected (run source {:interpret? true})) "interpreted"))
    (is (< 60 @tested) "enough of the uses are of an ambiguous name")))
