(ns nex.z3
  "Running Z3 for `nex verify` (docs/proposals/static-contracts.md, step 6).

   Z3 runs as a separate program, given SMT-LIB on its input: a crash in it
   cannot stop Nex, a query that runs too long is stopped by ending the
   process, and another solver can be used by naming another program.

   Nex looks for Z3 in this order: the path in NEX_Z3; the copy Nex
   installed, in the user's Nex folder; `z3` on the PATH. When there is
   none, `nex verify` proves what the ranges prove, as before.

   Each query has a limit on Z3's count of its own work (rlimit), not on
   time, so a slow machine gives the same answers as a fast one. A limit on
   time for the whole batch only guards against a Z3 that hangs.

   Z3 itself crashes now and then. What it had not answered by then is asked
   again (ask-batch), so that a crash does not change what is proved."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [nex.smt :as smt])
  (:import (java.util.concurrent TimeUnit)))

(def rlimit
  "Z3's work limit for each query."
  5000000)

(def string-rlimit
  "Z3's work limit for a query that uses a String feature beyond its
   length. Z3's string solver can take tens of seconds over a limit as
   large as rlimit for a query it cannot decide, while those it decides
   have needed well under this."
  1000000)

(def conversion-rlimit
  "Z3's work limit for a query that converts between Integers and Strings
   (and uses no String feature that string-rlimit is for). Over the full
   limit, Z3 can spend half a minute on one it cannot decide; the round
   trip `n.to_string.to_integer = n` for a small n needs about 1.5 million."
  2000000)

(def quantifier-rlimit
  "Z3's work limit for a query with a quantifier (`all` or `any`). Over
   arrays that change, Z3 can run for minutes on one it cannot decide, far
   past rlimit in time, while those it decides have needed well under
   this."
  300000)

(def collection-rlimit
  "Z3's work limit for a query about maps or sets (and with no quantifier).
   Of maps keyed by Strings, Z3 can take seconds over rlimit for a query it
   cannot decide, while those it decides have needed well under this."
  1000000)

(defn- reals?
  "Whether SCRIPT does something with a Real."
  [script]
  (boolean (re-find #"\(fp[ .]" script)))

(def reach-rlimit
  "Z3's work limit for whether any state gets to a place at all, asked of
   each routine: looking for one can take Z3 longer than all the routine's
   obligations, while a contradiction in what holds there is found at once.
   Of those in the examples and tests, none needed over 10,000; twenty
   times this limit finds no more, and takes seconds where this takes a
   tenth of one."
  50000)

(defn- query-rlimit
  "The work limit for the query with SCRIPT. One about Reals has the full
   limit whatever else it uses, but a quantifier: turning floating point
   into circuits takes much of it before the rest is looked at. Of those in
   the examples that Z3 proves, one in ten needs over 1.9 million, and all
   but one under 5 million."
  [script]
  (cond
    (re-find #"\((forall|exists) " script) quantifier-rlimit
    (reals? script) rlimit
    (re-find #"\(str\.(indexof|substr|at|contains|prefixof|suffixof) " script) string-rlimit
    (re-find #"\|#(keys|vals|size):" script) collection-rlimit
    ;; the conversions are defined in the preamble, and named in the script
    (re-find #"\((str\.(from_int|to_int|in_re)|nex-(int-string|to-integer|plain-integer|digit-count)) " script)
    conversion-rlimit
    :else rlimit))

(def ^:private real-check
  "How Z3 is asked a query about Reals: floating point turned into
   bit-vectors, and those into propositions, before its usual solver
   starts. Left to that solver, floating point is turned into circuits only
   as it is needed, which can take it four times the work limit to prove
   that a field's value grows when a positive amount is added; so, a tenth
   of it. What it proves is the same: each step keeps what holds."
  "(check-sat-using (then simplify fpa2bv simplify bit-blast smt))")

(defn check-command
  "The command that asks Z3 about SCRIPT."
  [script]
  (if (reals? script) real-check "(check-sat)"))

(def ^:private batch-seconds
  "How long a whole batch may run before Z3 is stopped."
  300)

(defn- windows? []
  (str/starts-with? (str/lower-case (System/getProperty "os.name" "")) "windows"))

(defn- executable [^java.io.File f]
  (when (and f (.isFile f) (.canExecute f)) (.getPath f)))

(defn installed-path
  "Where Nex keeps its own copy of Z3."
  []
  (io/file (System/getProperty "user.home") ".nex" "z3" "bin" (if (windows?) "z3.exe" "z3")))

(defn- on-path []
  (some (fn [dir]
          (executable (io/file dir (if (windows?) "z3.exe" "z3"))))
        (str/split (or (System/getenv "PATH") "") (re-pattern java.io.File/pathSeparator))))

(defn find-z3
  "{:path p :from f} for the Z3 to use, F being :env, :installed or :path;
   nil when there is none. ENV-VALUE is NEX_Z3's value."
  ([] (find-z3 (System/getenv "NEX_Z3")))
  ([env-value]
   (or (when-let [p (some-> env-value str/trim not-empty)]
         (when-let [p (executable (io/file p))] {:path p :from :env}))
       (when-let [p (executable (installed-path))] {:path p :from :installed})
       (when-let [p (on-path)] {:path p :from :path}))))

(defn- run
  "Run PATH with ARGS, INPUT on its standard input: what it wrote, or nil
   when it could not start or did not finish within SECONDS."
  [path args input seconds]
  (try
    (let [p (.start (doto (ProcessBuilder. ^java.util.List (into [path] args))
                      (.redirectErrorStream true)))
          writer (future (with-open [w (io/writer (.getOutputStream p) :encoding "UTF-8")]
                           (.write w ^String input)))
          output (future (slurp (.getInputStream p) :encoding "UTF-8"))]
      (if (.waitFor p seconds TimeUnit/SECONDS)
        (do
          ;; A program that ends before reading its input, as a crash can,
          ;; fails the writer. What it wrote before still counts.
          (try @writer (catch java.util.concurrent.ExecutionException _ nil))
          @output)
        (do (.destroyForcibly p)
            (future-cancel writer)
            nil)))
    (catch java.io.IOException _ nil)
    (catch java.util.concurrent.ExecutionException _ nil)))

(defn version
  "The version Z3 at PATH says it is, as `4.13.0`, or nil."
  [path]
  (when-let [out (run path ["--version"] "" 30)]
    (second (re-find #"version\s+(\S+)" out))))

;; ---------------------------------------------------------------------------
;; Reading Z3's answers

(defn read-sexprs
  "The S-expressions in TEXT, Z3's output: a list is a vector, an atom a
   string. A quoted symbol `|x|` is read as x; a string literal keeps its
   quotes, so that it can be told from a symbol."
  [^String text]
  (let [n (count text)]
    (loop [i 0 stack [[]]]
      (if (>= i n)
        ;; Close what is still open.
        (loop [stack stack]
          (if (> (count stack) 1)
            (let [done (peek stack) stack (pop stack)]
              (recur (conj (pop stack) (conj (peek stack) done))))
            (first stack)))
        (let [c (.charAt text i)]
          (cond
            (Character/isWhitespace c) (recur (inc i) stack)
            (= c \() (recur (inc i) (conj stack []))
            (= c \)) (if (> (count stack) 1)
                       (let [done (peek stack) stack (pop stack)]
                         (recur (inc i) (conj (pop stack) (conj (peek stack) done))))
                       (recur (inc i) stack))
            (= c \|) (let [j (str/index-of text "|" (inc i))
                           j (or j n)]
                       (recur (inc j) (conj (pop stack) (conj (peek stack) (subs text (inc i) j)))))
            (= c \") (let [j (loop [j (inc i)]
                               (cond
                                 (>= j n) n
                                 (and (= \" (.charAt text j)) (< (inc j) n) (= \" (.charAt text (inc j))))
                                 (recur (+ j 2))
                                 (= \" (.charAt text j)) j
                                 :else (recur (inc j))))]
                       (recur (inc j) (conj (pop stack) (conj (peek stack) (subs text i (min n (inc j)))))))
            :else (let [j (loop [j i]
                            (if (and (< j n)
                                     (let [d (.charAt text j)]
                                       (not (or (Character/isWhitespace d) (#{\( \) \| \"} d)))))
                              (recur (inc j))
                              j))]
                    (recur j (conj (pop stack) (conj (peek stack) (subs text i j)))))))))))

(defn- unescape
  "The text of SMT-LIB string literal LIT (with its quotes)."
  [^String lit]
  (-> (subs lit 1 (max 1 (dec (count lit))))
      (str/replace "\"\"" "\"")
      (str/replace #"\\u\{([0-9a-fA-F]{1,5})\}"
                   (fn [[_ hex]] (String. (Character/toChars (Integer/parseInt hex 16)))))))

(defn- bits-value
  "The number SMT-LIB bit literal LIT (#b... or #x...) is, or nil."
  [lit]
  (when (string? lit)
    (cond
      (str/starts-with? lit "#b") (BigInteger. (subs lit 2) 2)
      (str/starts-with? lit "#x") (BigInteger. (subs lit 2) 16))))

(defn- real-value
  "The double Z3 value V is, a 64-bit floating-point one, or nil: (fp s e
   m) or (_ NaN 11 53), (_ +zero 11 53) and the like."
  [v]
  (when (vector? v)
    (cond
      (and (= "fp" (first v)) (= 4 (count v)))
      (let [[s e m] (map bits-value (rest v))]
        (when (and s e m)
          (Double/longBitsToDouble
           (.longValue (.or (.or (.shiftLeft ^BigInteger s 63) (.shiftLeft ^BigInteger e 52)) ^BigInteger m)))))
      (and (= "_" (first v)) (= ["11" "53"] (subvec v 2)))
      (case (second v)
        "NaN" Double/NaN
        "+zero" 0.0
        "-zero" -0.0
        "+oo" Double/POSITIVE_INFINITY
        "-oo" Double/NEGATIVE_INFINITY
        nil))))

(defn- value-of
  "The Nex value of Z3 value V (read-sexprs), or nil when it is not one."
  [v]
  (cond
    (real-value v) (real-value v)
    (and (string? v) (re-matches #"\d+" v)) (bigint v)
    (and (vector? v) (= "-" (first v)) (= 2 (count v)) (re-matches #"\d+" (str (second v))))
    (- (bigint (second v)))
    (= "true" v) true
    (= "false" v) false
    (and (string? v) (str/starts-with? v "\"")) (unescape v)
    ;; a String Z3 gives as a formula: (str.++ "a" (str.power "b" 3))
    (and (vector? v) (= "str.++" (first v)))
    (let [parts (map value-of (rest v))]
      (when (every? string? parts) (apply str parts)))
    (and (vector? v) (= "str.power" (first v)) (= 3 (count v)))
    (let [s (value-of (second v)) k (value-of (nth v 2))]
      (when (and (string? s) (integer? k) (<= 0 (* (count s) k) 100000))
        (apply str (repeat k s))))
    :else nil))

(defn- model-of
  "{name value} from a get-value answer: ((|x| 5) (|y| (- 3)))."
  [answer]
  (when (and (vector? answer) (every? vector? answer))
    (into {} (keep (fn [[n v]] (let [x (value-of v)] (when (some? x) [n x])))) answer)))

(defn- marker [i] (str "nex-query-" i))

(def ^:private end-marker
  "What Z3 is told to write last: without it, Z3 did not get that far. Its
   exit code does not say so, since it is 1 after any error, as asking for
   values after unsat."
  "nex-end")

(defn batch-script
  "The SMT-LIB for QUERIES (nex.smt/query), each asked on its own after a
   marker, with the values of the names it reads asked for after it.

   Each query starts from a `(reset)`, not inside a `push`: after a push,
   Z3 uses its incremental solver, which can give up after many seconds on
   a String query that it answers at once from a reset. Each sets its own
   work limit (query-rlimit). The marker comes first, so that what Z3 says
   of a query's script, as an error, is read with its answer. After the
   last query comes end-marker."
  [queries]
  (str/join
   "\n"
   (concat
    (for [[i {:keys [script names reach?]}] (map-indexed vector queries)]
      (str/join
       "\n"
       (concat
        ["(reset)"
         (str "(echo \"" (marker i) "\")")
         (str "(set-option :rlimit " (cond-> (query-rlimit script) reach? (min reach-rlimit)) ")")
         (smt/preamble-for script)
         script
         (check-command script)]
        (when (seq names)
          [(str "(get-value (" (str/join " " (map smt/symbol-for names)) "))")]))))
    [(str "(echo \"" end-marker "\")")
     "(exit)"])))

(defn read-answers
  "Z3's answer to each of N queries in OUTPUT, Z3's output for batch-script:
   {:status s :model m}, S being :unsat, :sat or :unknown, M the values Z3
   gave for a :sat one. A query with no answer is :unknown, and so is one
   whose script Z3 found an error in: Z3 goes on without the command it
   could not read, and may answer unsat to what is left, which is not what
   was asked. (An error after the answer, as asking for values after
   unsat, is no matter.)"
  [output n]
  (let [items (read-sexprs output)
        by-marker (loop [[x & more] items current nil acc {}]
                    (cond
                      (nil? x) (if (seq more) (recur more current acc) acc)
                      (and (string? x) (str/starts-with? x "nex-query-"))
                      (recur more (parse-long (subs x (count "nex-query-"))) acc)
                      (some? current) (recur more current (update acc current (fnil conj []) x))
                      :else (recur more current acc)))]
    (vec (for [i (range n)
               :let [items (get by-marker i)
                     [before [status & rest]] (split-with #(not (#{"sat" "unsat" "unknown"} %)) items)]]
           (if (some #(and (vector? %) (= "error" (first %))) before)
             {:status :unknown}
             (case status
               "unsat" {:status :unsat}
               "sat" {:status :sat :model (model-of (first rest))}
               {:status :unknown}))))))

(def ^:private batch-size
  "How many queries one run of Z3 is asked: each run has its own time
   limit, so a run stopped for taking too long loses only its own."
  40)

(defn- run-batch
  "Ask Z3 at PATH each of QUERIES in one run: {:answers (read-answers)}, with
   :crashed-at too when Z3 ended before it had got through them all: the
   index of the query it was at, or :start when it had not got to the first.
   Nil when Z3 could not start, or was stopped for taking too long."
  [path queries]
  (when-let [output (run path [(str "rlimit=" rlimit) "-in" "-smt2"]
                         (batch-script queries) batch-seconds)]
    (let [reached (map (comp parse-long second) (re-seq #"(?m)^nex-query-(\d+)$" output))]
      (cond-> {:answers (read-answers output (count queries))}
        (not (re-find (re-pattern (str "(?m)^" end-marker "$")) output))
        (assoc :crashed-at (if (seq reached) (apply max reached) :start))))))

(defn- ask-batch
  "Z3's answers to QUERIES, asked in one run, and after a crash in more: the
   query Z3 was at is asked again on its own, and those after it in a new
   run. The one it was at is asked again even when an answer was read, since
   that may be cut short. When Z3 crashes on it again, it is :unknown, with
   :crashed? true, and the others are still asked.

   Nil when Z3 answered none since it could not be run, was stopped for
   taking too long, or twice ended before the first query. The same after a
   crash leaves the rest :unknown."
  [path queries]
  (loop [queries (vec queries) answers []]
    (let [stop (fn [answer]
                 (when (seq answers)
                   (into answers (repeat (count queries) answer))))
          {:keys [crashed-at] :as ran} (run-batch path queries)
          k (if (= :start crashed-at) 0 crashed-at)]
      (cond
        (nil? ran) (stop {:status :unknown})
        (nil? crashed-at) (into answers (:answers ran))
        :else
        (let [again (run-batch path [(nth queries k)])
              done (into answers (take k (:answers ran)))
              rest-of (subvec queries (inc k))]
          (cond
            (and (= :start crashed-at) (= :start (:crashed-at again)))
            (stop {:status :unknown :crashed? true})

            ;; Too long for one query: the rest are not tried either.
            (nil? again) (into done (repeat (inc (count rest-of)) {:status :unknown}))

            :else
            (let [done (conj done (if (:crashed-at again)
                                    {:status :unknown :crashed? true}
                                    (first (:answers again))))]
              (if (seq rest-of) (recur rest-of done) done))))))))

(defn check
  "Ask Z3 at PATH each of QUERIES (nex.smt/query): a vector of its answers
   (read-answers), or nil when Z3 could not be run. The queries of a run
   stopped for taking too long are each :unknown, and so is one Z3 crashes
   on twice, with :crashed? true (ask-batch)."
  [path queries]
  (if (empty? queries)
    []
    (let [answers (for [batch (partition-all batch-size queries)]
                    (ask-batch path batch))
          sizes (map count (partition-all batch-size queries))]
      (when (some some? answers)
        (vec (mapcat (fn [a n] (or a (repeat n {:status :unknown}))) answers sizes))))))
