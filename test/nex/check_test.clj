(ns nex.check-test
  "`nex check`: testing a program's classes against their own contracts."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nex.check :as check]
            [nex.check.compiled :as compiled]
            [nex.check.gen :as gen]
            [nex.check.model :as model]
            [nex.check.run :as run]
            [nex.compiler.jvm.file :as jvm-file]
            [nex.eval :as e]
            [nex.interpreter :as interp]
            [nex.lower :as lower]
            [nex.parser :as p]))

(defn- temp-dir []
  (let [d (.toFile (java.nio.file.Files/createTempDirectory
                    "nex_check" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (.deleteOnExit d)
    d))

(defn- delete-tree [^java.io.File f]
  (when (.isDirectory f)
    (doseq [c (.listFiles f)] (delete-tree c)))
  (.delete f))

(defn- check
  "[failures printed-report] for checking CODE with OPTS."
  [code opts]
  (let [dir (temp-dir)
        f (io/file dir "subject.nex")]
    (try
      (spit f code)
      (let [out (java.io.StringWriter.)
            n (binding [*out* out]
                (check/check-file (.getPath f) (merge {:seed 1 :seconds 30 :save? false} opts)))]
        [n (str out)])
      (finally (delete-tree dir)))))

(def ^:private counter
  "class Counter
create
  make
  do
    count := 0
  end
feature
  count: Integer

  increment
  do
    count := count + 1
  ensure
    one_more: count = old count + 1
  end

  decrement
  require
    positive: count > 0
  do
    if count > 3 then
      count := count - 2
    else
      count := count - 1
    end
  ensure
    one_less: count = old count - 1
  end
invariant
  never_negative: count >= 0
end
")

(deftest finds-and-shrinks-a-broken-postcondition-test
  (let [[n report] (check counter {})]
    (is (= 1 n))
    (is (str/includes? report "Postcondition `one_less` of Counter.decrement does not hold"))
    (testing "shrunk to the shortest sequence that shows it"
      (is (str/includes? report (str "        let o1 := create Counter.make\n"
                                     "        o1.increment\n"
                                     "        o1.increment\n"
                                     "        o1.increment\n"
                                     "        o1.increment\n"
                                     "        o1.decrement    -- Postcondition violation: one_less"))))))

(deftest no-shrink-says-the-example-is-not-shortened-test
  (let [[n report] (check counter {:shrink? false})]
    (is (= 1 n))
    (is (str/includes? report "example found, not shortened ("))
    (is (not (str/includes? report "shortest example found")))))

(deftest the-backend-is-named-test
  (let [[_ compiled-report] (check counter {})
        [_ interpreted-report] (check counter {:interpret? true})]
    (is (str/includes? compiled-report "(seed 1, compiled)"))
    (is (str/includes? interpreted-report "(seed 1, interpreted)"))
    (testing "both find the same failure, shrunk the same way"
      (is (str/includes? interpreted-report "Postcondition `one_less` of Counter.decrement does not hold"))
      (is (str/includes? interpreted-report "o1.decrement    -- Postcondition violation: one_less")))
    (testing "the command that repeats the run names the backend"
      (is (str/includes? interpreted-report "--seed 1 --interpret"))
      (is (not (str/includes? compiled-report "--interpret"))))))

(deftest correct-class-has-no-failures-test
  (let [[n report] (check (str/replace counter "count := count - 2" "count := count - 1") {})]
    (is (zero? n))
    (is (str/includes? report "no failures"))
    (is (str/includes? report "No failures found."))))

(deftest unmet-precondition-is-not-a-failure-test
  (testing "decrement on a new counter is the checker's mistake, not the class's"
    (let [[_ report] (check (str/replace counter "count := count - 2" "count := count - 1") {})]
      (is (re-find #"\(\d+ rejected by preconditions\)" report)))))

(def ^:private calc
  "class Calc
create
  make
  do
  end
feature
  share(n: Integer): Integer
  do
    result := 100 / n
  end

  first_of(k: Integer): Integer
  require
    in_range: k >= 0
  do
    result := at(k + 1)
  end

  at(i: Integer): Integer
  require
    small: i <= 1
  do
    result := i
  end

  spin(n: Integer)
  do
    from
      let i := 0
    until
      i = 10
    do
      if n /= 3 then
        i := i + 1
      end
    end
  end
end
")

(defn- kinds-of-failure-are-found [report]
  (testing "a crash"
    (is (str/includes? report "Division_by_Zero in Calc.share"))
    (is (str/includes? report "let r1 := o1.share(0)")))
  (testing "a precondition broken by a call the routine makes"
    (is (str/includes? report "Precondition `small` of Calc.at is broken by a call made while running Calc.first_of")))
  (testing "a call that does not return"
    (is (str/includes? report "Calc.spin did not return within 500 ms"))
    (is (str/includes? report "o1.spin(3)"))))

(deftest kinds-of-failure-test
  (doseq [interpret? [false true]]
    (testing (if interpret? "interpreted" "compiled")
      (let [[_ report] (check calc {:timeout 500 :interpret? interpret?})]
        (kinds-of-failure-are-found report)))))

(deftest constructor-without-precondition-test
  (let [[n report] (check "class Box
create
  make(n: Integer)
  do
    size := n
  end
feature
  size: Integer
invariant
  positive: size > 0
end
" {})]
    (is (= 1 n))
    (is (str/includes? report "Class invariant `positive` does not hold after Box.make"))
    (is (str/includes? report "let o1 := create Box.make(0)"))))

(deftest effects-are-not-called-test
  (let [[_ report] (check "class Log
create
  make
  do
  end
feature
  pause
  do
    sleep(10)
  end

  pause_twice
  do
    pause
    pause
  end
end
" {})]
    (is (str/includes? report "pause: not called: it calls sleep"))
    (testing "nor routines that call them"
      (is (str/includes? report "pause_twice: not called: it calls pause, which may have effects")))))

(deftest free-functions-test
  (let [[n report] (check "function half(x: Integer): Integer
require
  even: x % 2 = 0
do
  result := x / 2 + 1
ensure
  halved: result * 2 = x
end
" {})]
    (is (= 1 n))
    (is (str/includes? report "Postcondition `halved` of half does not hold"))
    (is (str/includes? report "let r1 := half(0)"))))

(deftest failures-are-saved-and-tried-again-test
  (let [dir (temp-dir)
        f (io/file dir "counter.nex")
        saved (io/file dir ".nex-check" "counter.edn")
        run! (fn [] (let [out (java.io.StringWriter.)
                          n (binding [*out* out]
                              (check/check-file (.getPath f) {:seed 1 :seconds 20}))]
                      [n (str out)]))]
    (try
      (spit f counter)
      (let [[n _] (run!)]
        (is (= 1 n))
        (is (.exists saved)))
      (let [[n report] (run!)]
        (is (= 1 n))
        (is (str/includes? report "example saved by an earlier run (6 steps)")))
      (spit f (str/replace counter "count := count - 2" "count := count - 1"))
      (let [[n report] (run!)]
        (is (zero? n))
        (is (str/includes? report "fixed  Counter.decrement"))
        (is (not (.exists saved)))
        (is (not (.exists (.getParentFile saved)))))
      (finally (delete-tree dir)))))

(deftest parse-args-test
  (is (= ["a.nex" {:seed 3 :class "Stack" :shrink? false}]
         (check/parse-args ["a.nex" "--seed" "3" "--class" "Stack" "--no-shrink"])))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs a number"
                        (check/parse-args ["a.nex" "--seed" "x"])))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No file"
                        (check/parse-args ["--seed" "1"])))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown option"
                        (check/parse-args ["a.nex" "--fast"])))
  (is (= ["a.nex" {:interpret? true}] (check/parse-args ["a.nex" "--interpret"]))))

(deftest values-are-written-as-nex-test
  (is (= "[1, -2, 3]" (gen/render {:t :array :items [{:t :int :v 1} {:t :int :v -2} {:t :int :v 3}]})))
  (is (= "{\"a\": 1.5}" (gen/render {:t :map :entries [[{:t :str :v "a"} {:t :real :v 1.5}]]})))
  (is (= "#{#a, #space, #48}" (gen/render {:t :set :items [{:t :char :v \a} {:t :char :v \space}
                                                           {:t :char :v \0}]})))
  (is (= "\"say \\\"hi\\\"\"" (gen/render {:t :str :v "say \"hi\""})))
  (is (= "7u8" (gen/render {:t :byte :v 7})))
  (testing "simpler values come first"
    (is (= {:t :int :v 0} (first (gen/simpler {:t :int :v 9}))))
    (is (= {:t :str :v ""} (first (gen/simpler {:t :str :v "abc"}))))
    (is (empty? (gen/simpler {:t :int :v 0})))))

(deftest built-in-values-are-written-as-nex-test
  (is (= "create Channel[String].with_capacity(2)"
         (gen/render {:t :channel :elem "String" :capacity 2})))
  (is (= "create Atomic_Integer.make(-1)"
         (gen/render {:t :atomic :class "Atomic_Integer" :v {:t :int :v -1}})))
  (is (= "create Atomic_Reference[String].make(nil)"
         (gen/render {:t :atomic :class "Atomic_Reference" :elem "String" :v {:t :nil}})))
  (is (= "spawn do result := 3 end" (gen/render {:t :task :v {:t :int :v 3}})))
  (is (= "spawn do end" (gen/render {:t :task})))
  (testing "simpler: a channel of capacity 1, an atomic or a task holding a simpler value"
    (is (= [{:t :channel :elem "String" :capacity 1}]
           (gen/simpler {:t :channel :elem "String" :capacity 4})))
    (is (empty? (gen/simpler {:t :channel :elem "String" :capacity 1})))
    (is (= {:t :task :v {:t :int :v 0}} (first (gen/simpler {:t :task :v {:t :int :v 9}}))))
    (is (empty? (gen/simpler {:t :task}))))
  (testing "a task or an atomic mentions the pool variables its value does"
    (is (= #{"o1"} (gen/refs {:t :task :v {:t :ref :var "o1"}})))))

(def ^:private ledger
  "class Payment
create
  make(id: String, amount: Integer, reply: Channel[String])
  do
    this.id := id
    this.amount := amount
    this.reply := reply
  end
feature
  id: String
  amount: Integer
  reply: Channel[String]
end

class Ledger
create
  make
  do
    applied := {}
  end
feature
  balance: Integer
  applied: Map[String, String]

  apply(p: Payment): String
  require
    positive: p.amount > 0
  do
    balance := balance + p.amount
    applied.put(p.id, \"accepted\")
    result := applied.get(p.id)
  ensure
    applied_once: old applied.contains_key(p.id) implies balance = old balance
  end
end
")

(deftest classes-taking-built-in-values-are-tested-test
  (doseq [opts [{} {:interpret? true}]]
    (testing (str "a channel is made for Payment, so Ledger.apply is called: " opts)
      (let [[n report] (check ledger opts)]
        (is (= 1 n) report)
        (is (str/includes? report "Postcondition `applied_once` of Ledger.apply does not hold") report)
        (is (str/includes? report "create Channel[String].with_capacity(1)") report)
        (is (not (str/includes? report "no way to make")) report)))))

(def ^:private mailbox
  "class Mailbox
feature
  take(c: Channel[Integer]): Integer
  do
    result := c.receive
  end

  take_or_zero(c: Channel[Integer]): Integer
  do
    if ?c.receive(500) as v then
      result := v
    end
  ensure
    zero: result = 0
  end

  fill(c: Channel[String], n: Integer)
  require
    small: n >= 0 and n <= 6
  do
    repeat n do
      c.send(\"x\")
    end
  ensure
    holds_all: c.size = n
  end

  doubled(t: Task[Integer]): Integer
  do
    result := t.await * 2
  ensure
    even: result % 2 = 0
  end

  bump(a: Atomic_Integer): Integer
  do
    result := a.increment
  ensure
    grew: result = a.load
  end
end
")

(deftest channel-operations-that-would-wait-are-not-failures-test
  (doseq [opts [{} {:interpret? true}]]
    (testing (str opts)
      (let [start (System/nanoTime)
            [n report] (check mailbox opts)
            seconds (/ (- (System/nanoTime) start) 1e9)]
        (testing "a receive on an empty channel and a send on a full one are inputs it cannot test"
          (is (zero? n) report)
          (is (str/includes? report "would wait for ever on a channel") report)
          (is (str/includes? report "take: it would have waited for ever on a channel") report))
        (testing "without waiting: a timed receive gives nil at once"
          (is (< seconds 20) report))))))

(deftest with-effects-a-channel-wait-is-real-test
  (testing "--allow-effects calls a routine that starts a task; its channel waits for the task"
    (let [[n report] (check "class Worker
feature
  doubled(n: Integer): Integer
  require
    small: n.abs < 1000
  do
    let c: Channel[Integer] := create Channel[Integer]
    spawn do
      c.send(n * 2)
    end
    result := c.receive
  ensure
    twice: result = n * 2
  end
end
" {:allow-effects? true :sequences 5})]
      (is (zero? n) report)
      (is (not (str/includes? report "would wait")) report))))

(deftest no-way-to-make-has-its-article-test
  (let [[_ report] (check "deferred class Animal
feature
  name: String deferred
end

class Box
feature
  open(p: Process): Integer
  do
    result := 1
  end

  pet(a: Animal): Integer
  do
    result := 1
  end
end
" {})]
    (is (str/includes? report "no way to make a Process") report)
    (is (str/includes? report "no way to make an Animal") report)))

(deftest model-test
  (let [code "class Base [G]
create
  make
  do
  end
feature
  put(x: G)
  do
  end
private feature
  hidden
  do
  end
end

class Heir
inherit Base[String]
feature
  extra(n: Integer): Integer
  do
    result := n
  end
end
"
        f (doto (java.io.File/createTempFile "nex_check_model" ".nex") (spit code))
        {:keys [ast module-ast]} (try (e/prepare-file (.getPath f) {}) (finally (.delete f)))
        m (model/build ast module-ast)
        heir (first (filter #(= "Heir" (:name %)) (:classes m)))
        base (first (filter #(= "Base" (:name %)) (:classes m)))]
    (testing "a generic class is tested as one instantiation"
      (is (= {:base-type "Base" :type-args ["Integer"]} (:type base)))
      (is (= [{:name "x" :type "Integer"}] (:params (first (filter #(= "put" (:name %)) (:routines base)))))))
    (testing "inherited routines, with the heir's type arguments; private ones left out"
      (is (= #{"put" "extra"} (set (map :name (:routines heir)))))
      (is (= [{:name "x" :type "String"}] (:params (first (filter #(= "put" (:name %)) (:routines heir))))))
      (is (= "Base.put" (:routine-name (first (filter #(= "put" (:name %)) (:routines heir)))))))
    (testing "inherited constructors"
      (is (= ["make"] (map :name (:constructors heir)))))))

(deftest interpreter-hooks-test
  (testing ":on-routine-entered is called once a routine's precondition held"
    (let [ctx (interp/make-context)
          seen (atom [])
          prog (p/ast "class A
feature
  f(x: Integer): Integer
  require
    pos: x > 0
  do
    result := g(x)
  end
  g(x: Integer): Integer
  do
    result := x
  end
end
let a := create A")]
      (binding [*out* (java.io.StringWriter.)] (interp/eval-node ctx prog))
      (let [ctx (assoc ctx :on-routine-entered #(swap! seen conj [(:current-routine %) (:debug-depth %)]))
            call (fn [text] (doseq [s (:statements (p/ast text))] (interp/eval-node ctx s)))]
        (call "let r := a.f(3)")
        (is (= [["A.f" 1] ["A.g" 2]] @seen))
        (reset! seen [])
        (is (thrown? Exception (call "let r := a.f(0)")))
        (is (= [] @seen)))))
  (testing ":interruptible? makes a loop stop when its thread is interrupted"
    (let [ctx (assoc (interp/make-context) :interruptible? true)
          stmts (:statements (p/ast "from let i := 0 until false do i := i + 1 end"))
          result (promise)
          t (Thread. #(deliver result (try (doseq [s stmts] (interp/eval-node ctx s)) :finished
                                           (catch InterruptedException _ :interrupted))))]
      (.start t)
      (Thread/sleep 100)
      (.interrupt t)
      (is (= :interrupted (deref result 5000 :still-running))))))

(deftest step-text-test
  (is (= "let o1 := create Stack[Integer].make(3)"
         (run/step-text {:op :create :var "o1" :type {:base-type "Stack" :type-args ["Integer"]}
                         :ctor "make" :args [{:t :int :v 3}]})))
  (is (= "let o2 := create Point"
         (run/step-text {:op :create :var "o2" :type "Point" :ctor nil :args []})))
  (is (= "o1.push(4)" (run/step-text {:op :call :target "o1" :routine {:name "push"}
                                      :args [{:t :int :v 4}]})))
  (is (= "let r1 := o1.pop" (run/step-text {:op :call :target "o1" :routine {:name "pop"}
                                            :args [] :bind "r1"})))
  (is (= "let r1 := now()" (run/step-text {:op :call :routine {:name "now" :function? true}
                                           :args [] :bind "r1"}))))

(deftest raised-exceptions-test
  (let [code "class Reader
create
  make
  do
  end
feature
  digit(c: Char): Integer
  do
    if c < #0 or c > #9 then
      raise \"not a digit\"
    end
    result := c.to_integer - 48
  end
end
"]
    (testing "a routine that reports an error with `raise` is noted, not failed"
      (let [[n report] (check code {})]
        (is (zero? n))
        (is (str/includes? report "raised an exception for some inputs (not counted as failures; --strict counts them): digit"))))
    (testing "--strict counts it"
      (let [[n report] (check code {:strict? true})]
        (is (= 1 n))
        (is (str/includes? report "Reader.digit raised an exception: not a digit"))))))

(def ^:private tools
  "declare type Quantity = Integer where n: n > 0

class Tools
create
  make
  do
  end
feature
  apply_twice(f: Function(n: Integer): Integer, x: Integer): Integer
  do
    result := f(f(x))
  ensure
    grows: result >= x
  end

  count_matching(xs: Array[Integer], p: Function(Integer): Boolean): Integer
  do
    across xs as x do
      if p(x) then
        result := result + 1
      end
    end
  ensure
    bounded: result <= xs.length
  end

  each(xs: Array[Integer], action: Function(Integer))
  do
    across xs as x do
      action(x)
    end
  end

  twice(s: String, q: Quantity): String
  do
    result := s
    if q > 1 then
      result := s + s
    end
  ensure
    no_shorter: result.length >= s.length
  end
end
")

(deftest function-arguments-test
  (doseq [interpret? [false true]]
    (testing (if interpret? "interpreted" "compiled")
      (let [[n report] (check tools {:interpret? interpret?})]
        (testing "an `fn` is passed where a Function is expected, and shrunk to the simplest"
          (is (= 1 n))
          (is (str/includes? report "Postcondition `grows` of Tools.apply_twice does not hold"))
          (is (str/includes? report
                             "let r1 := o1.apply_twice(fn (a: Integer): Integer do result := 0 end, 1)")))
        (testing "procedures and functions returning Boolean are called too"
          (is (not (str/includes? report "not called"))))))))

(deftest function-values-test
  (let [m {:aliases {} :class-map {}}
        f (fn [params ret] {:base-type "Function"
                            :param-types (mapv (fn [t] {:name nil :type t}) params)
                            :return-type ret})]
    (is (= ["fn (a: Integer) do end"] (gen/function-values m (f ["Integer"] nil))))
    (is (= ["fn (a: Integer): Boolean do result := false end"
            "fn (a: Integer): Boolean do result := true end"
            "fn (a: Integer): Boolean do result := a > 0 end"
            "fn (a: Integer): Boolean do result := a % 2 = 0 end"]
           (gen/function-values m (f ["Integer"] "Boolean"))))
    (testing "a parameter of the result's type is returned as it is"
      (is (some #{"fn (a: String, b: Integer): Integer do result := b end"}
                (gen/function-values m (f ["String" "Integer"] "Integer")))))
    (testing "a comparison of two strings"
      (is (some #{"fn (a: String, b: String): Integer do result := a.length - b.length end"}
                (gen/function-values m (f ["String" "String"] "Integer")))))
    (testing "none when the result is of a class no parameter is"
      (is (empty? (gen/function-values m (f ["Integer"] "Point"))))
      (is (not (gen/supported-type? m (f ["Integer"] "Point")))))
    (testing "the type is written as Nex writes it"
      (is (= "Function(Integer, String): Boolean" (model/type-text (f ["Integer" "String"] "Boolean"))))
      (is (= "?Function(Integer)" (model/type-text (assoc (f ["Integer"] nil) :detachable true)))))
    (testing "simpler functions are the ones before"
      (let [v {:t :fn :text "c" :alts ["a" "b"]}]
        (is (= ["a" "b"] (map :text (gen/simpler v))))
        (is (= "c" (gen/render v)))))))

(deftest compiled-steps-test
  (is (= [:create "Stack[Integer]" "make" 1]
         (compiled/step-key {:op :create :type {:base-type "Stack" :type-args ["Integer"]}
                             :ctor "make" :args [{:t :int :v 1}]})))
  (is (= [:call "Stack[Integer]" "push" 1]
         (compiled/step-key {:op :call :target "o1" :routine {:name "push" :owner "Stack[Integer]"}
                             :args [{:t :int :v 1}]})))
  (is (= [:function "half" 1]
         (compiled/step-key {:op :call :routine {:name "half" :function? true} :args [{:t :int :v 1}]}))))

(deftest check-hooks-only-in-a-check-build-test
  (let [f (doto (java.io.File/createTempFile "nex_check_hooks" ".nex")
            (spit "class A
feature
  f(n: Integer): Integer
  require
    pos: n > 0
  do
    from
      let i := 0
    until
      i = n
    do
      i := i + 1
    end
    result := n
  end
end
"))
        uses-hooks? (fn [hooks?]
                      (let [{:keys [source-id module-ast]} (e/prepare-file (.getPath f) {})
                            {:keys [classes]} (binding [lower/*check-hooks?* hooks?]
                                                (jvm-file/compile-ast source-id module-ast
                                                                      {:skip-type-check true
                                                                       :interns-merged? true}))]
                        (boolean (some (fn [^bytes b]
                                         (let [text (String. b "ISO-8859-1")]
                                           (or (str/includes? text "check-entered")
                                               (str/includes? text "check-interrupt"))))
                                       (vals classes)))))]
    (try
      (is (false? (uses-hooks? false)) "an ordinary build calls neither hook")
      (is (true? (uses-hooks? true)))
      (finally (.delete f)))))
