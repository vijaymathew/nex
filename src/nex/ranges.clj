(ns nex.ranges
  "Contracts checked at compile time, step 2: conditions evaluated over the
   range of values each variable may have, rather than over constants
   (docs/proposals/static-contracts.md).

   An *environment* maps a variable's name to its range: an `Integer` is
   every value from a lower to an upper bound, a `Boolean` is true, false
   or either, and a `String` is one of a few values, or any string whose
   length is in a range. A name the environment does not hold is unknown.

   `evaluate` gives an expression's possible values, and whether evaluating
   it might raise (an overflow, a zero divisor). `assume` narrows an
   environment to the values for which a condition is true, or false: the
   facts an `if` or a `require` gives. `answer` says whether a condition is
   true for every value, false for every value, or neither.

   Every answer must hold for every value in the environment, so a range may
   be too wide but never too narrow: too wide only misses an error, which the
   run-time check still catches, but too narrow would reject a program that
   works. The tests in nex.ranges-test compare each answer with trying every
   value."
  (:require [nex.types.runtime :as rt]))

;; ---------------------------------------------------------------------------
;; Ranges
;;
;; A range is never empty. An operation that would make one empty gives nil
;; instead, and an environment with an empty range is nil: no values reach
;; that point of the program.
;;
;; In a contract, arithmetic does not overflow (nex.exact), and the result
;; of an operation there is a range of the exact values, whose bounds may be
;; outside the Integer range (exact-range). Such a range only reaches what
;; takes an exact value: arithmetic and comparisons in the contract. Every
;; other use of an Integer in a contract, as a feature's argument, is not
;; followed here.
;;
;; An Integer range may leave out a few values from its middle, its
;; :excluded set, so that `b /= 0` can be known of a `b` that may be
;; negative or positive. Arithmetic ignores them, which is never too
;; narrow; comparisons, narrowing and the check for a zero divisor use them.

(def ^:private MIN Long/MIN_VALUE)
(def ^:private MAX Long/MAX_VALUE)

(defn int-range
  "The Integers from LO to HI, or nil when there are none. Bounds outside
   the Integer range are cut to it."
  [lo hi]
  (let [lo (max lo MIN)
        hi (min hi MAX)]
    (when (<= lo hi)
      {:kind :int :lo (long lo) :hi (long hi)})))

(def any-integer (int-range MIN MAX))

(def ^:private max-excluded
  "The most values a range leaves out. Forgetting one only widens it."
  8)

(defn- with-excluded
  "The Integers from LO to HI but those in EXCLUDED, or nil when there are
   none. An excluded value at an end moves the end in; one outside the
   range is dropped."
  [lo hi excluded]
  (let [excluded (set excluded)
        lo (loop [lo (max lo MIN)] (if (and (contains? excluded lo) (< lo MAX)) (recur (inc' lo)) lo))
        hi (loop [hi (min hi MAX)] (if (and (contains? excluded hi) (> hi MIN)) (recur (dec' hi)) hi))]
    (when (and (<= lo hi) (not (and (= lo hi) (contains? excluded lo))))
      (let [inside (into (sorted-set) (filter #(< lo % hi)) excluded)]
        (cond-> {:kind :int :lo (long lo) :hi (long hi)}
          (seq inside) (assoc :excluded (set (take max-excluded inside))))))))

(defn in-range?
  "Whether Integer V is one of the values of Integer range R."
  [r v]
  (and (<= (:lo r) v (:hi r))
       (not (contains? (:excluded r) v))))

(defn without
  "Integer range R without V, or nil when nothing is left."
  [r v]
  (with-excluded (:lo r) (:hi r) (conj (or (:excluded r) #{}) v)))

(defn boolean-values
  "A Boolean that is one of VALUES (true, false or both), or nil when VALUES
   is empty."
  [values]
  (when (seq values)
    {:kind :bool :values (set values)}))

(def any-boolean (boolean-values [true false]))

;; A Real range is every double from :lo to :hi, as `<=` orders them, so
;; that 0.0 and -0.0 are both in it or neither, and NaN when :nan? is true.
;; Its ends may be the infinities. One that holds no number, only NaN, has
;; no :lo and :hi. Each operation on doubles rounds, and rounding never
;; reverses an order, so an operation's extremes are those of the doubles
;; at the ends: computed in doubles, they are exact.

(defn real-range
  "The doubles from LO to HI (nil: none), and NaN when NAN?, or nil when
   that is no value."
  [lo hi nan?]
  (let [num? (and (some? lo) (some? hi) (not (Double/isNaN lo)) (not (Double/isNaN hi))
                  (<= (double lo) (double hi)))]
    (when (or num? nan?)
      (cond-> {:kind :real :nan? (boolean nan?)}
        num? (assoc :lo (double lo) :hi (double hi))))))

(def any-real (real-range Double/NEGATIVE_INFINITY Double/POSITIVE_INFINITY true))

(defn real-in?
  "Whether the double V is one of the values of Real range R."
  [r v]
  (if (Double/isNaN v)
    (:nan? r)
    (boolean (and (:lo r) (<= (:lo r) v (:hi r))))))

(defn any-of
  "Every value of KIND (:int, :bool, :str or :real)."
  [kind]
  (case kind
    :int any-integer
    :bool any-boolean
    :str {:kind :str :length (int-range 0 MAX)}
    :real any-real))

(def any-string (any-of :str))

(defn- char-value [code-point]
  {:kind :char :code-point (long code-point)})

(defn- singleton? [{:keys [lo hi]}] (= lo hi))

;; A String range is either one of a few :values, or every string whose
;; length is in the Integer range :length but those in :excluded. Its
;; :length always holds the length of each string it holds; "" is left out
;; by leaving 0 out of it. Lengths are counted as Nex counts them, in
;; characters.

(def ^:private max-values
  "The most strings a range lists. A longer list is widened to its lengths."
  8)

(defn string-length
  "The length of string S, as Nex's `length` gives it."
  [s]
  (rt/str-length (rt/->nex-string s)))

(defn- string-admits?
  "Whether String range R holds string S."
  [r s]
  (if-let [vs (:values r)]
    (contains? vs s)
    (and (in-range? (:length r) (string-length s))
         (not (contains? (:excluded r) s)))))

(defn string-range
  "Every string whose length is in Integer range LENGTH but those in
   EXCLUDED, or nil when there is none."
  [length excluded]
  (when-let [length (and length (with-excluded (max 0 (:lo length)) (:hi length) (:excluded length)))]
    (let [excluded (filter #(in-range? length (string-length %)) excluded)
          ;; "" is the only string of length 0
          length (if (some #{""} excluded) (without length 0) length)
          excluded (remove #{""} excluded)]
      (cond
        (nil? length) nil
        ;; "" is the only string of length 0
        (= 0 (:lo length) (:hi length)) {:kind :str :values #{""} :length length}
        :else (cond-> {:kind :str :length length}
                (seq excluded) (assoc :excluded (set (take max-excluded (sort excluded)))))))))

(defn string-values
  "A String that is one of VALUES, or nil when VALUES is empty."
  [values]
  (when (seq values)
    (let [vs (set values)
          lengths (map string-length vs)
          hull (int-range (apply min lengths) (apply max lengths))]
      (if (> (count vs) max-values)
        (string-range hull nil)
        {:kind :str :values vs :length hull}))))

(defn- string-with-length
  "String range X with only the strings whose length is in LENGTH."
  [x length]
  (if-let [vs (:values x)]
    (string-values (filter #(in-range? length (string-length %)) vs))
    (string-range length (:excluded x))))

(defn- string-without
  "String range X without string S."
  [x s]
  (if-let [vs (:values x)]
    (string-values (disj vs s))
    (string-range (:length x) (conj (or (:excluded x) #{}) s))))

(defn meet
  "The values in both ranges A and B, or nil when there are none."
  [a b]
  (case (:kind a)
    :int (with-excluded (max (:lo a) (:lo b)) (min (:hi a) (:hi b))
           (into (or (:excluded a) #{}) (:excluded b)))
    ;; Not `(filter (:values b) ...)`: the set returns false for false.
    :bool (boolean-values (filter #(contains? (:values b) %) (:values a)))
    :char (when (= a b) a)
    :real (if (and (:lo a) (:lo b))
            (real-range (max (:lo a) (:lo b)) (min (:hi a) (:hi b)) (and (:nan? a) (:nan? b)))
            (real-range nil nil (and (:nan? a) (:nan? b))))
    :str (cond
           (:values a) (string-values (filter #(string-admits? b %) (:values a)))
           (:values b) (string-values (filter #(string-admits? a %) (:values b)))
           :else (when-let [length (meet (:length a) (:length b))]
                   (string-range length (concat (:excluded a) (:excluded b)))))))

(defn join
  "A range that holds every value of A and every value of B. :none (no
   value) and :unknown (any value) are accepted too."
  [a b]
  (cond
    (= :none a) b
    (= :none b) a
    (or (= :unknown a) (= :unknown b) (not= (:kind a) (:kind b))) :unknown
    :else (case (:kind a)
            ;; A value stays out only when it is in neither. An exact range
            ;; past the Integer range (exact-range) is kept whole.
            :int (let [lo (min (:lo a) (:lo b)) hi (max (:hi a) (:hi b))]
                   (if (or (< lo MIN) (> hi MAX))
                     {:kind :int :lo lo :hi hi}
                     (with-excluded lo hi
                       (remove #(or (in-range? a %) (in-range? b %))
                               (concat (:excluded a) (:excluded b))))))
            :bool (boolean-values (into (:values a) (:values b)))
            :char (if (= a b) a :unknown)
            :real (let [nums (filter :lo [a b])]
                    (real-range (when (seq nums) (apply min (map :lo nums)))
                                (when (seq nums) (apply max (map :hi nums)))
                                (or (:nan? a) (:nan? b))))
            :str (if (and (:values a) (:values b))
                   (string-values (into (:values a) (:values b)))
                   (string-range (join (:length a) (:length b))
                                 (remove #(or (string-admits? a %) (string-admits? b %))
                                         (concat (:excluded a) (:excluded b))))))))

(defn join-envs
  "An environment that holds every state of A and of B. Either may be nil."
  [a b]
  (cond
    (nil? a) b
    (nil? b) a
    :else (merge-with join a b)))

;; ---------------------------------------------------------------------------
;; Evaluation
;;
;; A result is {:value v :raises? r}. V is a range, :none when no evaluation
;; gives a value (each one raises), or :unknown when nothing is known. It
;; holds every value an evaluation that does not raise may give. R is true
;; when some evaluation might raise.

(defn- result [value raises?] {:value value :raises? (boolean raises?)})

(def ^:private unknown (result :unknown true))

(defn bound-name
  "The name NODE reads, when it is a bare name: an identifier, or the
   paren-less, argument-less call a bare name can also parse as."
  [node]
  (case (:type node)
    :identifier (:name node)
    :call (when (and (nil? (:target node)) (not (:has-parens node)) (empty? (:args node)))
            (:method node))
    nil))

(def ^:private ^:dynamic *in-contract*
  "True while evaluate follows an operation in a contract clause, which
   computes without overflow (nex.exact). Each of its operands is one too,
   or a name or literal: so its parent, in the clause, takes its exact value."
  false)

(defn- exact-range
  "The result of an Integer operation whose results, computed without
   overflow, lie from LO to HI. Results outside the Integer range raise,
   except in a contract, where they are values: the range is then of those
   values, with bounds outside the Integer range."
  [lo hi raises?]
  (let [overflows? (or (< lo MIN) (> hi MAX))]
    (if (and overflows? *in-contract*)
      (result {:kind :int :lo lo :hi hi} raises?)
      (result (or (int-range lo hi) :none) (or raises? overflows?)))))

(defn- divisor-parts
  "The negative and the positive part of divisor range D, without 0, each
   with its end nearest 0 moved past the values D leaves out."
  [{:keys [lo hi] :as d}]
  (let [neg-hi (loop [v (min hi -1)] (if (and (>= v lo) (not (in-range? d v))) (recur (dec v)) v))
        pos-lo (loop [v (max lo 1)] (if (and (<= v hi) (not (in-range? d v))) (recur (inc v)) v))]
    (cond-> []
      (<= lo neg-hi) (conj [lo neg-hi])
      (<= pos-lo hi) (conj [pos-lo hi]))))

(defn- divide
  "A / B, truncating toward zero. While the divisor keeps one sign, the
   quotient only grows or only shrinks with each operand, so its extremes
   are at the corners."
  [a b]
  (let [quotients (for [[dlo dhi] (divisor-parts b)
                        x [(:lo a) (:hi a)]
                        d [dlo dhi]]
                    (quot (bigint x) (bigint d)))]
    (if (empty? quotients)
      (result :none true)
      (exact-range (apply min quotients) (apply max quotients)
                   (in-range? b 0)))))

(defn- remainder
  "A % B, with the sign of the dividend. MIN % -1 is 0, so only a zero
   divisor raises."
  [a b]
  (let [parts (divisor-parts b)
        raises? (in-range? b 0)
        beyond? #(or (< (:lo %) MIN) (> (:hi %) MAX))]
    (cond
      (empty? parts) (result :none true)
      ;; An exact operand (exact-range): the remainder is no larger than
      ;; the dividend, and has its sign.
      (or (beyond? a) (beyond? b))
      (result {:kind :int
               :lo (if (neg? (:lo a)) (:lo a) 0)
               :hi (if (pos? (:hi a)) (:hi a) 0)}
              raises?)
      (and (singleton? a) (singleton? b))
      (result (let [r (rem (bigint (:lo a)) (bigint (:lo b)))] (int-range r r)) false)
      :else
      (let [;; Each remainder is smaller than its divisor, and no larger than
            ;; its dividend.
            largest (dec (apply max (map (fn [[dlo dhi]] (max (abs (bigint dlo)) (abs (bigint dhi)))) parts)))
            smallest (apply min (map (fn [[dlo dhi]] (if (neg? dlo) (- (bigint dhi)) dlo)) parts))]
        (cond
          ;; Every dividend is below every divisor: it is its own remainder.
          (and (>= (:lo a) 0) (< (:hi a) smallest)) (result a raises?)
          (and (<= (:hi a) 0) (< (- (bigint (:lo a))) smallest)) (result a raises?)
          :else (result (int-range (if (neg? (:lo a)) (max (:lo a) (- largest)) 0)
                                   (if (pos? (:hi a)) (min (:hi a) largest) 0))
                        raises?))))))

(defn- arithmetic [op a b]
  (case op
    "+" (exact-range (+' (:lo a) (:lo b)) (+' (:hi a) (:hi b)) false)
    "-" (exact-range (-' (:lo a) (:hi b)) (-' (:hi a) (:lo b)) false)
    "*" (let [ps (for [x [(:lo a) (:hi a)] y [(:lo b) (:hi b)]] (*' x y))]
          (exact-range (apply min ps) (apply max ps) false))
    "/" (divide a b)
    "%" (remainder a b)))

(defn- real-arithmetic
  "A OP B, for Real ranges A and B. Nothing raises: an operation that has
   no number gives NaN, and one too large an infinity."
  [op a b]
  (let [inf? (fn [r] (or (Double/isInfinite (:lo r)) (Double/isInfinite (:hi r))))
        nan? (or (:nan? a) (:nan? b)
                 ;; an infinity times a zero within the other range
                 (and (= "*" op) (:lo a) (:lo b)
                      (or (and (inf? a) (real-in? b 0.0)) (and (inf? b) (real-in? a 0.0)))))
        ;; Java's double division: Clojure's `/` raises for a zero divisor
        f (case op "+" + "-" - "*" * "/" (fn [x y] (/ (double x) (double y))))]
    (cond
      ;; NaN with anything is NaN
      (not (and (:lo a) (:lo b))) (real-range nil nil true)
      ;; a divisor that may be zero: any number, of either sign; NaN for
      ;; 0 / 0, and for NaN and the infinities as ever
      (and (= "/" op) (<= (:lo b) 0.0 (:hi b)))
      (let [zero? (fn [r] (and (== 0.0 (:lo r)) (== 0.0 (:hi r))))
            ;; a zero over a zero is NaN, and over any other number a zero
            [lo hi] (cond
                      (and (zero? a) (zero? b)) [nil nil]
                      (zero? a) [0.0 0.0]
                      :else [Double/NEGATIVE_INFINITY Double/POSITIVE_INFINITY])]
      (real-range lo hi
                  (or nan? (real-in? a 0.0)
                      (and (some #(Double/isInfinite %) [(:lo a) (:hi a)])
                           (some #(Double/isInfinite %) [(:lo b) (:hi b)])))))
      :else
      ;; `+` and `-` only grow or only shrink with each operand; `*`, and
      ;; `/` by one sign, only do so where each keeps its sign: either way
      ;; the extremes are at the ends
      (let [ends (for [x [(:lo a) (:hi a)] y [(:lo b) (:hi b)]] (double (f x y)))]
        (if (some #(Double/isNaN %) ends)
          ;; infinity minus infinity, zero times infinity, infinity over
          ;; infinity: NaN, and any number
          (real-range Double/NEGATIVE_INFINITY Double/POSITIVE_INFINITY true)
          (real-range (apply min ends) (apply max ends) nan?))))))

(defn- order-reals
  "Whether the numbers of X can be less than (or, with OR-EQUAL?, at most)
   those of Y: [true], [false] or both."
  [x y or-equal?]
  (let [xlo (double (:lo x)) xhi (double (:hi x)) ylo (double (:lo y)) yhi (double (:hi y))]
    (if or-equal?
      (cond (<= xhi ylo) [true] (> xlo yhi) [false] :else [true false])
      (cond (< xhi ylo) [true] (>= xlo yhi) [false] :else [true false]))))

(defn- equal-reals
  "Whether the numbers of A and B can be equal: [true], [false] or both."
  [a b]
  (let [alo (double (:lo a)) ahi (double (:hi a)) blo (double (:lo b)) bhi (double (:hi b))]
    (cond
      (or (< ahi blo) (< bhi alo)) [false]
      (and (== alo ahi) (== blo bhi) (== alo blo)) [true]
      :else [true false])))

(defn- compare-reals
  "The values A OP B may have, for Real ranges A and B. NaN is ordered
   with nothing, and equal to nothing, itself included; -0.0 = 0.0."
  [op a b]
  (let [nums? (and (:lo a) (:lo b))
        nan (when (or (:nan? a) (:nan? b)) [false])]
    (cond
      (= "/=" op) (set (map not (compare-reals "=" a b)))
      (= "=" op) (set (concat nan (when nums? (equal-reals a b))))
      (= "<" op) (set (concat nan (when nums? (order-reals a b false))))
      (= "<=" op) (set (concat nan (when nums? (order-reals a b true))))
      (= ">" op) (set (concat nan (when nums? (order-reals b a false))))
      (= ">=" op) (set (concat nan (when nums? (order-reals b a true)))))))

(defn- compare-ints
  "The values A OP B may have, for Integer ranges A and B."
  [op a b]
  (let [both #{true false}]
    (case op
      "<" (cond (< (:hi a) (:lo b)) #{true} (>= (:lo a) (:hi b)) #{false} :else both)
      "<=" (cond (<= (:hi a) (:lo b)) #{true} (> (:lo a) (:hi b)) #{false} :else both)
      ">" (compare-ints "<" b a)
      ">=" (compare-ints "<=" b a)
      "=" (cond (and (singleton? a) (= a b)) #{true}
                (or (< (:hi a) (:lo b)) (< (:hi b) (:lo a))) #{false}
                (and (singleton? b) (not (in-range? a (:lo b)))) #{false}
                (and (singleton? a) (not (in-range? b (:lo a)))) #{false}
                :else both)
      "/=" (set (map not (compare-ints "=" a b))))))

(defn- compare-values
  "The values A OP B may have, for ranges A and B, or nil when it is not
   known."
  [op a b]
  (case [(:kind a) (:kind b)]
    [:int :int] (compare-ints op a b)
    ;; Few enough values to try them all.
    [:bool :bool] (case op
                    "=" (set (for [x (:values a) y (:values b)] (= x y)))
                    "/=" (set (for [x (:values a) y (:values b)] (not= x y)))
                    nil)
    [:real :real] (compare-reals op a b)
    [:char :char] (case op
                    "=" #{(= a b)}
                    "/=" #{(not= a b)}
                    nil)
    [:str :str] (case op
                  "=" (cond
                        (and (= 1 (count (:values a))) (= (:values a) (:values b))) #{true}
                        (nil? (meet a b)) #{false}
                        :else #{true false})
                  "/=" (set (map not (compare-values "=" a b)))
                  nil)
    nil))

(def ^:private comparisons #{"=" "/=" "<" "<=" ">" ">="})

(declare evaluate assume)

(defn length-target
  "The target of NODE when it is `t.length`: a node, a bare name made an
   identifier."
  [node]
  (when (and (= :call (:type node)) (= "length" (:method node))
             (empty? (:args node)) (some? (:target node)))
    (let [t (:target node)]
      (if (string? t) {:type :identifier :name t} t))))

(defn- concatenation
  "`A + B` where either is a String."
  [a b]
  (if (= :str (:kind a) (:kind b))
    (if (and (:values a) (:values b) (<= (* (count (:values a)) (count (:values b))) max-values))
      (string-values (for [x (:values a) y (:values b)] (str x y)))
      (string-range (int-range (+' (:lo (:length a)) (:lo (:length b)))
                               (+' (:hi (:length a)) (:hi (:length b))))
                    nil))
    ;; the other side is written as text, of some length
    (let [known (if (= :str (:kind a)) a b)]
      (string-range (int-range (:lo (:length known)) MAX) nil))))

(defn- as-boolean
  "Result R of a condition, with any value that is not a Boolean range read
   as an unknown Boolean."
  [r]
  (if (or (= :none (:value r)) (= :bool (:kind (:value r))))
    r
    (result any-boolean true)))

(defn- may-be? [r v]
  (contains? (:values (:value r)) v))

(defn- logical
  "`and`, `or` or `implies`. The right side runs only when the left does not
   settle the answer, and it runs knowing the left's value."
  [env op left right]
  (let [l (as-boolean (evaluate env left))
        ;; The left value with which the right side runs, and the answer when
        ;; the left settles it.
        [runs-right-when settled] (case op
                                    "and" [true false]
                                    "or" [false true]
                                    "implies" [true true])
        right-env (when (may-be? l runs-right-when) (assume env left runs-right-when))
        r (when right-env (as-boolean (evaluate right-env right)))
        settled-value (when (may-be? l (not runs-right-when)) (boolean-values [settled]))]
    (result (reduce join :none (remove nil? [settled-value (:value r)]))
            (or (:raises? l) (:raises? r)))))

(defn- conditional
  "`when c then a else b`. Each branch runs knowing the condition's value."
  [env {:keys [condition consequent alternative]}]
  (let [c (as-boolean (evaluate env condition))
        branch (fn [v node]
                 (when-let [e (and (may-be? c v) (assume env condition v))]
                   (evaluate e node)))
        rs (remove nil? [(branch true consequent) (branch false alternative)])]
    (result (reduce join :none (map :value rs))
            (or (:raises? c) (some :raises? rs)))))

(defn rename-bound
  "NODE with the name FROM read as TO, but where a quantifier or a `fn`
   binds FROM anew."
  [node from to]
  (cond
    (map? node)
    (cond
      (and (= :identifier (:type node)) (= from (:name node))) (assoc node :name to)
      (and (= :call (:type node)) (nil? (:target node)) (not (:has-parens node))
           (empty? (:args node)) (= from (:method node)))
      (assoc node :method to)
      (and (= :quantifier (:type node)) (= from (:name node)))
      (assoc node :source (rename-bound (:source node) from to))
      (and (= :anonymous-function (:type node)) (some #(= from (:name %)) (:params node))) node
      :else (let [n (update-vals node #(rename-bound % from to))]
              (if (= from (:target node)) (assoc n :target to) n)))
    (sequential? node) (mapv #(rename-bound % from to) node)
    :else node))

(defn- canonical-binders
  "NODE with each quantifier's variable named by how deep it is, `#q0`
   outermost: names no program can write, so that two quantifiers that
   differ only in their variable's name are the same."
  [node level]
  (cond
    (map? node)
    (if (= :quantifier (:type node))
      (let [to (str "#q" level)]
        (assoc node
               :name to
               :source (canonical-binders (:source node) level)
               :body (canonical-binders (rename-bound (:body node) (:name node) to) (inc level))))
      (update-vals node #(canonical-binders % level)))
    (sequential? node) (mapv #(canonical-binders % level) node)
    :else node))

(declare condition-key*)

(defn condition-key
  "NODE as a key for *known*: without where it was written, a bare name
   always as an identifier, `a > b` as `b < a`, `not (a = b)` as `a /= b`,
   and a quantifier's variable by how deep it is. Two conditions with one
   key are the same."
  [node]
  (condition-key* (canonical-binders node 0)))

(defn- condition-key*
  [node]
  (cond
    (map? node)
    (let [n (into {} (remove (fn [[k _]] (or (= "dbg" (namespace k))
                                              ;; :exact marks a contract's
                                              ;; arithmetic (nex.exact): the
                                              ;; same condition in a body is
                                              ;; the same fact
                                              (#{:value-str :text :has-parens :exact} k))))
                  node)
          n (update-vals n condition-key*)
          ;; a call's target, a name either way
          n (if (and (= :call (:type n)) (= :identifier (:type (:target n))))
              (assoc n :target (:name (:target n)))
              n)]
      (cond
        (some? (bound-name node)) {:type :identifier :name (bound-name node)}
        (and (= :binary (:type n)) (#{">" ">="} (:operator n)))
        (assoc n :operator ({">" "<" ">=" "<="} (:operator n)) :left (:right n) :right (:left n))
        (and (= :unary (:type n)) (= "not" (:operator n))
             (= :binary (:type (:expr n))) (#{"=" "/="} (:operator (:expr n))))
        (update (:expr n) :operator {"=" "/=" "/=" "="})
        :else n))
    (sequential? node) (mapv condition-key* node)
    :else node))

(def ^:dynamic *known*
  "nil, or {condition-key true-or-false}: conditions known to have that
   value where the evaluation happens (docs/proposals/static-contracts.md,
   Known conditions). evaluate gives such a condition its value."
  nil)

(defn evaluate
  "What NODE may evaluate to in ENV: {:value v :raises? r} (see above). In a
   nil ENV, which no state reaches, nothing is evaluated."
  [env node]
  (cond
    (nil? env) (result :none false)
    (not (map? node)) unknown
    (and *known* (contains? *known* (condition-key node)))
    (result (boolean-values [(get *known* (condition-key node))]) false)
    :else
    (case (:type node)
      :integer (let [v (:value node)]
                 (if (and (integer? v) (<= MIN v MAX)) (result (int-range v v) false) unknown))
      :boolean (let [v (:value node)]
                 (if (boolean? v) (result (boolean-values [v]) false) unknown))
      ;; `#a` parses to its code point.
      :char (let [v (:value node)]
              (if (integer? v) (result (char-value v) false) unknown))
      :string (let [v (:value node)]
                (if (string? v) (result (string-values [v]) false) unknown))
      :real (let [v (:value node)]
              (if (and (double? v) (not (Double/isNaN v))) (result (real-range v v false) false) unknown))
      (:identifier :call) (if-let [t (length-target node)]
                            (let [r (evaluate env t)
                                  v (:value r)]
                              (cond
                                (= :none v) r
                                (= :str (:kind v)) (result (:length v) (:raises? r))
                                :else unknown))
                            (if-let [v (get env (bound-name node))]
                              (result v false)
                              unknown))
      :unary (let [r (evaluate env (:expr node))
                   v (:value r)]
               (cond
                 (= :none v) r
                 (and (= "-" (:operator node)) (= :int (:kind v)))
                 (binding [*in-contract* (true? (:exact node))]
                   (exact-range (- (bigint (:hi v))) (- (bigint (:lo v))) (:raises? r)))
                 (and (= "-" (:operator node)) (= :real (:kind v)))
                 (result (real-range (some-> (:hi v) -) (some-> (:lo v) -) (:nan? v)) (:raises? r))
                 (= "not" (:operator node))
                 (let [b (as-boolean r)]
                   (if (= :none (:value b))
                     b
                     (result (boolean-values (map not (:values (:value b)))) (:raises? b))))
                 :else unknown))
      :binary (let [op (:operator node)]
                (if (#{"and" "or" "implies"} op)
                  (logical env op (:left node) (:right node))
                  ;; Both sides run, the left first.
                  (let [l (evaluate env (:left node))
                        r (evaluate env (:right node))
                        raises? (or (:raises? l) (:raises? r))
                        lv (:value l)
                        rv (:value r)]
                    (cond
                      (or (= :none lv) (= :none rv)) (result :none raises?)
                      (comparisons op)
                      (if-let [vs (compare-values op lv rv)]
                        (result (boolean-values vs) raises?)
                        (result any-boolean true))
                      (and (#{"+" "-" "*" "/" "%"} op) (= :int (:kind lv) (:kind rv)))
                      (let [a (binding [*in-contract* (true? (:exact node))]
                                (arithmetic op lv rv))]
                        (update a :raises? #(or % raises?)))
                      (and (#{"+" "-" "*" "/"} op) (= :real (:kind lv) (:kind rv)))
                      (result (real-arithmetic op lv rv) raises?)
                      (and (= "+" op) (or (= :str (:kind lv)) (= :str (:kind rv))))
                      ;; nil only for lengths past the limit, which no
                      ;; string has
                      (result (or (concatenation lv rv) any-string) raises?)
                      :else unknown))))
      :when (conditional env node)
      unknown)))

;; ---------------------------------------------------------------------------
;; Facts

(def ^:private negated {"<" ">=" "<=" ">" ">" "<=" ">=" "<" "=" "/=" "/=" "="})
(def ^:private mirrored {"<" ">" "<=" ">=" ">" "<" ">=" "<=" "=" "=" "/=" "/="})

(defn- int-constraint
  "The Integers x for which `x OP y` can hold, for some y in range B."
  [op x b]
  (case op
    "<" (int-range MIN (dec' (:hi b)))
    "<=" (int-range MIN (:hi b))
    ">" (int-range (inc' (:lo b)) MAX)
    ">=" (int-range (:lo b) MAX)
    "=" b
    "/=" (if (singleton? b) (without x (:lo b)) x)))

(defn- narrow-name
  "ENV knowing that `NODE OP other` holds, for an `other` whose values are
   in range B: narrowed when NODE is a name ENV holds. nil when no value of
   NODE can hold."
  [env node op b]
  (let [name (bound-name node)
        x (get env name)]
    (if (and x (map? b) (= (:kind x) (:kind b)))
      (let [allowed (case (:kind x)
                      :int (int-constraint op x b)
                      :bool (case op
                              "=" b
                              "/=" (boolean-values (map not (:values b)))
                              x)
                      :str (case op
                             "=" b
                             "/=" (if (= 1 (count (:values b)))
                                    (string-without x (first (:values b)))
                                    x)
                             x)
                      x)
            narrowed (some->> allowed (meet x))]
        (when narrowed (assoc env name narrowed)))
      env)))

(defn- narrow-length
  "ENV knowing that `NODE OP other` holds, for an `other` whose values are
   in range B: when NODE is `s.length`, for a name `s` ENV holds a String
   range of, that range narrowed to those lengths. nil when no value can
   hold."
  [env node op b]
  (let [name (some-> (length-target node) bound-name)
        x (get env name)]
    (if (and (= :str (:kind x)) (map? b) (= :int (:kind b)))
      (when-let [narrowed (some->> (int-constraint op (:length x) b)
                                   (meet (:length x))
                                   (string-with-length x))]
        (assoc env name narrowed))
      env)))

(declare narrow-comparison*)

(defn- real-constraint
  "The doubles x for which `x OP y` can hold for some number y of Real
   range B, for OP one of < <= > >= =; nil when B holds no number."
  [op b]
  (when (:lo b)
    (let [inf Double/POSITIVE_INFINITY]
      (case op
        "<" (real-range (- inf) (Math/nextDown (double (:hi b))) false)
        "<=" (real-range (- inf) (:hi b) false)
        ">" (real-range (Math/nextUp (double (:lo b))) inf false)
        ">=" (real-range (:lo b) inf false)
        "=" (real-range (:lo b) (:hi b) false)))))

(defn- narrow-real
  "ENV knowing that `NODE OP other` gives POLARITY, for an `other` whose
   values are in Real range B, when NODE is a name ENV holds a Real range
   of. A comparison that holds has no NaN on either side; one that does not
   may, so it says nothing of NODE when B may be NaN, and leaves NODE's
   NaN. nil when no value of NODE can give POLARITY."
  [env node op b polarity]
  (let [name (bound-name node)
        x (get env name)
        [op polarity] (if (= "/=" op) ["=" (not polarity)] [op polarity])]
    (if (and (= :real (:kind x)) (= :real (:kind b)))
      (let [allowed (if polarity
                      (real-constraint op b)
                      (cond
                        (:nan? b) x
                        (= "=" op) x
                        :else (some-> (real-constraint (negated op) b)
                                      (assoc :nan? true))))]
        (when-let [narrowed (some->> allowed (meet x))]
          (assoc env name narrowed)))
      env)))

(defn- narrow-comparison
  [env op left right polarity]
  (let [rv0 (:value (evaluate env right))]
    (if (= :real (:kind rv0))
      ;; on Reals, not `x < y` is not `x >= y`: either may be NaN
      (when-let [env (narrow-real env left op rv0 polarity)]
        (let [lv (:value (evaluate env left))]
          (narrow-real env right (mirrored op) lv polarity)))
      (narrow-comparison* env op left right polarity))))

(defn- narrow-comparison*
  [env op left right polarity]
  (let [op (if polarity op (negated op))
        rv (:value (evaluate env right))
        env (some-> env (narrow-name left op rv) (narrow-length left op rv))]
    (when env
      (let [lv (:value (evaluate env left))]
        (some-> env
                (narrow-name right (mirrored op) lv)
                (narrow-length right (mirrored op) lv))))))

(defn- narrow
  "ENV knowing that NODE gives POLARITY, by the shape of NODE."
  [env node polarity]
  (case (:type node)
    :unary (if (= "not" (:operator node))
             (assume env (:expr node) (not polarity))
             env)
    :binary
    (let [{:keys [operator left right]} node]
      (case operator
        "and" (if polarity
                (-> env (assume left true) (assume right true))
                (join-envs (assume env left false)
                           (-> env (assume left true) (assume right false))))
        "or" (if polarity
               (join-envs (assume env left true)
                          (-> env (assume left false) (assume right true)))
               (-> env (assume left false) (assume right false)))
        "implies" (if polarity
                    (join-envs (assume env left false)
                               (-> env (assume left true) (assume right true)))
                    (-> env (assume left true) (assume right false)))
        ("=" "/=" "<" "<=" ">" ">=") (narrow-comparison env operator left right polarity)
        env))
    :when (let [{:keys [condition consequent alternative]} node]
            (join-envs (-> env (assume condition true) (assume consequent polarity))
                       (-> env (assume condition false) (assume alternative polarity))))
    (:identifier :call) (let [name (bound-name node)
                              x (get env name)]
                          (if (= :bool (:kind x))
                            (when-let [narrowed (meet x (boolean-values [polarity]))]
                              (assoc env name narrowed))
                            env))
    env))

(defn assume
  "ENV narrowed to the states in which condition NODE evaluates to POLARITY
   (true or false) without raising, or nil when there are none. The result
   may hold more than those states, never fewer."
  [env node polarity]
  (when (and env (may-be? (as-boolean (evaluate env node)) polarity))
    (narrow env node polarity)))

(defn answer
  "Whether condition NODE holds in ENV: :false when no state in which it
   gives a value gives true, :true when every state gives true without
   raising, else :unknown. Also :unknown in a nil ENV, which no state
   reaches, and when every evaluation raises."
  [env node]
  (if (nil? env)
    :unknown
    (let [{:keys [value raises?]} (as-boolean (evaluate env node))]
      (cond
        (= #{false} (:values value)) :false
        (and (= #{true} (:values value)) (not raises?)) :true
        :else :unknown))))

(defn unsupported-part
  "The first part of condition NODE that evaluate cannot follow, so that
   nothing about it is known even when the names in NAMES are: a name not
   in NAMES, a feature call, a literal or an operation it does not handle.
   nil when there is none."
  [names node]
  (if-not (map? node)
    node
    (case (:type node)
      (:integer :boolean :char :string :real) nil
      (:identifier :call) (if-let [t (length-target node)]
                            ;; the whole `items.length` says more than `items`
                            (when (unsupported-part names t) node)
                            (when-not (contains? names (bound-name node)) node))
      :unary (if (#{"-" "not"} (:operator node))
               (unsupported-part names (:expr node))
               node)
      :binary (if (or (comparisons (:operator node))
                      (#{"+" "-" "*" "/" "%" "and" "or" "implies"} (:operator node)))
                (or (unsupported-part names (:left node))
                    (unsupported-part names (:right node)))
                node)
      :when (some #(unsupported-part names (% node)) [:condition :consequent :alternative])
      node)))
