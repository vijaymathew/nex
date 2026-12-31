(ns nex.verify-json
  "`nex verify --json`: what nex.verify's report says, as data for a program
   to read (docs/proposals/verified-repair.md, The JSON report; the format is
   described for its readers in docs/cmd/verify.md).

   Everything here is made from nex.verify/verify-data, as the text report
   is, and the sentences are the text report's own. What is added is a
   name for each obligation, its id, which holds no line number: it stays
   the same while other code is edited, so two reports can be compared."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [nex.refinements :as refs]
            [nex.verify :as verify]))

(def format-version
  "Goes up when a field is removed or renamed, or one changes its meaning;
   not when a field, a kind, a `why` or a gap is added."
  1)

(defn- obj
  "A JSON object of KVS, its fields in this order. A field whose value is
   ::none is left out."
  [& kvs]
  (apply array-map (mapcat (fn [[k v]] (when-not (= ::none v) [k v])) (partition 2 kvs))))

(defn- number-ids
  "IDS, each after the first of its name with #2, #3... added."
  [ids]
  (loop [[id & more :as left] ids, seen {}, taken (set ids), out []]
    (if (empty? left)
      out
      (if-not (contains? seen id)
        (recur more (assoc seen id 1) taken (conj out id))
        ;; not one that something else is named already
        (let [n (first (remove #(contains? taken (str id "#" %)) (iterate inc (inc (get seen id)))))
              numbered (str id "#" n)]
          (recur more (assoc seen id n) (conj taken numbered) (conj out numbered)))))))

;; ---------------------------------------------------------------------------
;; Values

(def ^:private exact-limit
  "The largest Integer that every JSON reader keeps as it is: a double's
   last exact one."
  9007199254740991)

(defn- json-value
  "V, a value Z3 found, for JSON: a number many readers would change, or that
   JSON cannot write, as a string."
  [v]
  (cond
    (vector? v) (mapv json-value v)
    (integer? v) (if (<= (- exact-limit) v exact-limit) v (str v))
    (and (float? v) (or (Double/isNaN v) (Double/isInfinite v))) (str v)
    (or (nil? v) (boolean? v) (string? v) (number? v)) v
    :else (str v)))

(defn- values-object
  "{name value} of MODEL, the values Z3 found: an object that is nil is null,
   an array too long to show is {\"length\" n}. Arrays that are one, and
   objects that are, are in same-objects."
  [model]
  (into (sorted-map)
        (mapcat (fn [[n v]]
                  (cond
                    (str/includes? n " == ") nil
                    (str/ends-with? n " = nil") (when (true? v) [[(subs n 0 (- (count n) 6)) nil]])
                    (str/ends-with? n " length") (for [p (str/split (subs n 0 (- (count n) 7)) #" and ")]
                                                   [p {"length" (json-value v)}])
                    :else (for [p (str/split n #" and ")] [p (json-value v)]))))
        (verify/with-arrays model)))

(defn- same-objects
  "The names in MODEL that are one array or object, [[a b] ...]."
  [model]
  (vec (keep (fn [[n v]]
               (cond
                 (str/includes? n " == ") (when (true? v) (str/split n #" == "))
                 (str/includes? n " and ") (str/split (str/replace n #" length$" "") #" and ")))
             (sort-by key (verify/with-arrays model)))))

(defn- run-object
  "What running the routine with Z3's values did, RUN (nex.confirm/summary);
   nil when nothing was run."
  [run]
  (when run
    (obj "result" (name (:result run))
         "text" (:text run ::none)
         "message" (:message run ::none)
         "why" (:why run ::none))))

(defn- depends-object
  "ORIGIN, where a value nothing is known of came from (nex.prove/fresh!)."
  [{:keys [loop unfollowed call element changed captured] :as origin}]
  (let [node (cond loop loop unfollowed unfollowed (map? changed) changed)]
    (obj "kind" (cond call "call" captured "captured" changed "change" element "element"
                      loop "loop" unfollowed "statement" :else "expression")
         "text" (verify/origin-text origin)
         "line" (:dbg/line node)
         ;; a loop with an invariant that may say too little
         "invariant" (if loop (boolean (:invariant? origin)) ::none))))

;; ---------------------------------------------------------------------------
;; Calls

(defn- clause-reason
  "Why clause C of a call is not proved."
  [{:keys [reason model run] :as c}]
  (let [found? (seq model)]
    (obj "why" (case (:why reason)
                 (:never-holds :only-an-override) "never-holds"
                 (:impure :tasks :implicit :changing-query :outside-query :no-effects) "not-kept"
                 :changed "changed"
                 (cond
                   found? "counterexample"
                   (= :unsupported (:why reason)) "not-followed"
                   (= :not-shown (:why reason)) "not-shown"
                   :else "undecided"))
         "text" (verify/reason-text c)
         "part" (if-let [p (:part reason)] (verify/source p) ::none)
         "condition" (if-let [k (:condition reason)] (verify/source k) ::none)
         "line" (if (= :changed (:why reason)) (:line reason) ::none)
         "model" (if found? (values-object model) ::none)
         "run" (run-object run))))

(defn- call-object
  "Call C (nex.verify/calls), named ID, in the routine named CALLER."
  [{:keys [result clauses]} id caller]
  (let [{:keys [line column callee node reached?]} (first clauses)
        texts (map #(or (:label %) (verify/source (or (:written %) (:condition %))) "...") clauses)]
    (obj "id" id
         "caller" caller
         "callee" callee
         "line" line
         "column" column
         "text" (or (verify/source node) (str callee "(...)"))
         "result" (name result)
         "reached" (boolean reached?)
         "clauses" (mapv (fn [c cid]
                           (obj "id" cid
                                "label" (:label c)
                                "source" (verify/source (or (:written c) (:condition c)))
                                "result" (name (:result c))
                                "reason" (if (= :proved (:result c)) ::none (clause-reason c))))
                         clauses
                         (number-ids (map #(str id "/" %) texts))))))

;; ---------------------------------------------------------------------------
;; Routines

(defn- base-id [[_ cls n :as key]]
  ;; a caller is [:function name], where a routine has its class too
  (cond
    (= 2 (count key)) cls
    (= :function (first key)) n
    :else (str cls "." n)))

(defn- obligation-name
  "What obligation O is about, for its id: its clause's label, or its source."
  [{:keys [kind node label clause clause-text called from]}]
  (let [clause? (#{:lemma-require :callee-require :call-invariant} kind)
        text (or label
                 (when clause? (or clause-text (verify/source clause)))
                 (verify/source node)
                 "...")]
    (cond
      (and clause? called) (str called "." text)
      from (str from "." text)
      :else text)))

(defn- obligation-reason
  [{:keys [reason origins loop-values because] :as o}]
  (let [{:keys [why model run]} reason
        params (apply dissoc model (keys loop-values))
        same (same-objects params)]
    (obj "why" (case why :z3 "counterexample" :crashed "crashed" "undecided")
         "text" (or because (verify/obligation-reason o))
         "model" (if (= :z3 why) (values-object params) ::none)
         "same" (if (seq same) same ::none)
         "loop" (if-let [ls (seq (verify/loop-model model loop-values))]
                  (vec (for [[at vs] ls] (obj "at" (name at) "values" (values-object vs))))
                  ::none)
         "run" (run-object run)
         "depends_on" (vec (distinct (map depends-object origins))))))

(defn- obligation-object [o id]
  (obj "id" id
       "kind" (name (:kind o))
       "result" (name (:result o))
       "line" (or (:line o) (:dbg/line (:node o)))
       ;; of the node, so only when that is where the obligation is
       "column" (when (= (:dbg/line (:node o)) (:line o)) (:dbg/col (:node o)))
       "label" (:label o)
       "from" (:from o ::none)
       "ghost" (if (:ghost? o) true ::none)
       "text" (verify/obligation-text o)
       "source" (verify/source (:node o))
       "reason" (if (= :proved (:result o)) ::none (obligation-reason o))))

(defn- worst
  "The worst of RESULTS, with GAPS? making it at best unknown."
  [results gaps?]
  (let [rs (set results)]
    (cond (rs :failed) "failed"
          (or gaps? (rs :unknown)) "unknown"
          :else "proved")))

(defn- gap-object [{:keys [kind line text]}]
  (obj "kind" (name kind) "line" line "text" text))

(defn- routine-object
  "The routine R, named ID, with its OBLIGATIONS, GAPS
   (nex.verify/routine-gaps) and P, its proof, if it has one."
  [{:keys [kind lemma? line] :as r} id obligations gaps p]
  (obj "id" id
       "kind" (if lemma? "lemma" (name kind))
       "class" (when-not (= :function kind) (:class r))
       "name" (:name r)
       "line" line
       "status" (worst (map :result obligations) (seq gaps))
       "obligations" (mapv obligation-object obligations
                           (number-ids (map #(str id "/" (name (:kind %)) ":" (obligation-name %))
                                            obligations)))
       "gaps" (mapv gap-object gaps)
       "assumes" (vec (concat (for [n (:assumed-invariants p)] (obj "kind" "invariants" "name" n))
                              (for [n (sort (:defs-used p))] (obj "kind" "definition" "name" n))
                              (for [n (sort (:lemmas-used p))
                                    :when (not= n (:name r))]
                                (obj "kind" "lemma" "name" n))))))

;; ---------------------------------------------------------------------------
;; The report

(defn- counts [results]
  (let [n (frequencies results)]
    (obj "proved" (get n :proved 0) "failed" (get n :failed 0) "unknown" (get n :unknown 0))))

(defn- written
  "X with each name in it as the program wrote it, not as Nex keeps it. Its
   objects keep the order of their fields."
  [x]
  (cond
    (string? x) (refs/written-names x)
    (map? x) (apply array-map (mapcat (fn [[k v]] [(written k) (written v)]) x))
    (sequential? x) (mapv written x)
    :else x))

(defn- head [{:keys [display-path nex-version]} path status]
  ["format" "nex-verify"
   "version" format-version
   "nex" nex-version
   "file" (or display-path path)
   "status" status])

(defn data->json
  "DATA (nex.verify/verify-data) on the file at PATH as the JSON object, a
   map. OPTS: :display-path, the name to show, and :nex-version."
  [{:keys [calls routines unchecked has-routines? z3]} path opts]
  (let [checked (sort-by #(or (:line (:routine %)) 0)
                         (concat (map (fn [p] {:routine (:routine p) :proof p :gaps (verify/routine-gaps p)}) routines)
                                 (map (fn [u] {:routine (:routine u) :gaps [(:gap u)]}) unchecked)))
        ids (number-ids (map #(base-id (verify/routine-key (:routine %))) checked))
        by-key (into {} (map (fn [{:keys [routine]} id]
                               (let [[k _ n :as key] (verify/routine-key routine)]
                                 [(if (= :function k) [k n] key) id]))
                             checked ids))
        callers (map (fn [c] (when-let [k (:caller (first (:clauses c)))]
                               (get by-key k (base-id k))))
                     calls)
        call-ids (number-ids (map (fn [c caller]
                                    (let [{:keys [node callee]} (first (:clauses c))]
                                      (str caller "/call:" (or (verify/source node) callee))))
                                  calls callers))
        obligations (mapcat :obligations routines)
        gaps (mapcat :gaps checked)
        ;; without Z3, no routine's body was checked
        unasked? (and has-routines? (not= :used (:state z3)))]
    (written
     (apply obj
            (concat (head opts path (worst (map :result (concat calls obligations)) (or unasked? (seq gaps))))
                    ["prover" (obj "name" "z3" "state" (name (:state z3)) "version" (or (:version z3) ::none))
                     "summary" (obj "calls" (counts (map :result calls))
                                    "obligations" (counts (map :result obligations))
                                    "gaps" (count gaps))
                     "calls" (mapv call-object calls call-ids callers)
                     "routines" (mapv (fn [{:keys [routine proof gaps]} id]
                                        (routine-object routine id (:obligations proof) gaps proof))
                                      checked ids)])))))

(defn- file-errors
  "The errors that keep the file at PATH from being verified, which failed
   with E: where they are too, when it does not parse or type-check."
  [path ^Throwable e]
  (let [found (try
                (->> ((requiring-resolve 'nex.lsp/analyze-text) (.getCanonicalPath (io/file path)) (slurp path))
                     :diagnostics
                     (remove #(= 2 (:severity %))))
                (catch Exception _ nil))]
    (if (seq found)
      (mapv (fn [{:keys [line col message]}]
              (obj "line" line "column" (some-> col inc) "message" message))
            found)
      [(obj "line" nil "column" nil "message" (or (ex-message e) (str e)))])))

(defn- error-report [errors path opts]
  {:exit 2
   :json (written (apply obj (concat (head opts path "error") ["errors" errors])))})

(defn report
  "Verify the Nex file at PATH: {:json the report, a map, :exit the exit
   status `nex verify` ends with}. OPTS: data->json's, nex.verify/verify-data's
   and :strict?."
  [path opts]
  (if-not (.isFile (io/file path))
    (error-report [(obj "line" nil "column" nil
                        "message" (str "no such file: " (or (:display-path opts) path)))]
                  path opts)
    (try
      (let [data (verify/verify-data path opts)]
        {:json (data->json data path opts)
         :exit (verify/data-exit-status data (:strict? opts))})
      (catch Exception e
        (error-report (file-errors path e) path opts)))))

(defn write
  "JSON, a map (report), as text: in ASCII, so that no encoding changes it."
  [json]
  (json/write-str json :indent true :escape-slash false))
