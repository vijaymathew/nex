(ns nex.lsp-contracts
  "What `nex lsp` shows of a document's contract changes (nex.contract-changes):
   which of its differences from a baseline, the version approved before,
   touch what callers rely on.

   What the baseline is, the client says: the text of the last commit, or a
   file. Nex itself knows nothing of git. NAME.candidate.nex, which
   nex-repair leaves, is compared with NAME.nex when nothing is said.

   Which way a rewritten clause goes is asked of Z3, which takes a second or
   two: so `nex contracts` is run for that in a process of its own
   (ask-directions!), and what it says is added when it comes."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [nex.contract-changes :as changes]
            [nex.lsp-verify :as lsp-verify]))

(def command
  "The command a client sends (workspace/executeCommand), with a document's
   uri and {:text t :name n}, the baseline's text and what to call it, or
   {:path p}, a file; or {:off true}, to show nothing any more."
  "nex.server.contracts")

(defn baseline
  "The baseline OPTIONS (command) name for the document at PATH: {:text t} or
   {:path p}, with a :name; nil when there is none."
  [path {:keys [text name] :as options}]
  (let [file (or (:path options)
                 (when-let [[_ stem] (and path (nil? text) (re-matches #"(.*)\.candidate\.nex" path))]
                   (str stem ".nex")))]
    (cond
      text {:text text :name (or name "the baseline")}
      (and file (.isFile (io/file file))) {:path file :name (or name (.getName (io/file file)))})))

(defn baseline-text
  "BASELINE's text now: a file may have changed. nil when it is gone."
  [{:keys [text path]}]
  (or text (try (slurp path) (catch java.io.IOException _ nil))))

(def ^:private last-read
  "[text path other] of the baseline last read, and what it was read as:
   typing changes only the other side."
  (atom nil))

(defn forget-baseline!
  "Read the baseline again next time: a file it interns may have changed."
  []
  (reset! last-read nil))

(defn- read-baseline [text path other]
  (let [k [text path other]
        [known value] @last-read]
    (if (= k known)
      value
      (let [value (changes/read-text text path other)]
        (reset! last-read [k value])
        value))))

(defn compare-with
  "The changes from BASELINE to TEXT, the document at PATH, that a person has
   to decide on. Throws when either does not parse, {:baseline? true} in the
   ex-data when it is the baseline."
  [baseline path text]
  (let [old-path (or (:path baseline) path)
        old (try (read-baseline (or (baseline-text baseline) (throw (ex-info "it cannot be read" {}))) old-path path)
                 (catch Throwable e
                   (throw (ex-info (str (:name baseline) ": " (or (ex-message e) e)) {:baseline? true} e))))]
    (mapv #(changes/written (dissoc % :ask))
          (changes/to-decide (changes/changes old (changes/read-text text path old-path))))))

(defn same-change
  "What CHANGE is, wherever its line has moved, to find it in another report."
  [{:keys [level change unit lines removed added]}]
  [(name level) change unit
   (or removed (mapv :text (filter #(= "-" (:sign %)) lines)))
   (or added (mapv :text (filter #(= "+" (:sign %)) lines)))])

(defn with-directions
  "CHANGES, each with the :text and :example that DIRECTIONS
   (ask-directions!) has for it."
  [changes directions]
  (mapv #(merge % (get directions (same-change %))) changes))

(defn ask-directions!
  "Run `nex contracts --json` from BASELINE to TEXT, the document at PATH, and
   call DONE, on another thread, with {(same-change) {:text t :example e}}, or
   with nil when a later run took its place or it said nothing. KEY is what
   the run is cancelled by (nex.lsp-verify/cancel!)."
  [key baseline path text done]
  (let [temporary (fn [suffix content]
                    (doto (java.io.File/createTempFile "nex_lsp" suffix)
                      (spit content)))
        old (temporary ".old.nex" (or (baseline-text baseline) ""))
        new (temporary ".new.nex" text)]
    (lsp-verify/run-nex! key ["contracts" "--json" "--beside" path (str old) (str new)]
                         (fn [{:keys [changes]}]
                           (run! #(.delete ^java.io.File %) [old new])
                           (done (not-empty
                                  (into {} (for [{:keys [direction text example] :as c} changes
                                                 :when direction]
                                             [(same-change c) (cond-> {:text text} example (assoc :example example))]))))))))

(defn- plain [change] (update change :level #(some-> % name)))

(defn items
  "CHANGES as nex.lsp's diagnostics. What is gone has no line any more, and is
   shown on the first."
  [changes baseline-name]
  (vec (for [{:keys [level title line lines text example gone?]} (map plain changes)]
         {:line (if gone? 1 line)
          ;; what callers rely on already, or what they may come to
          :severity (if (= "locked" level) 2 3)
          :code level
          :message (str (str/upper-case level) "  " title
                        (when gone? (str ", was line " line)) ", since " baseline-name
                        (apply str (for [{:keys [sign text]} lines] (str "\n" sign " " text)))
                        "\n" text (when example (str "\n" example)))})))

(defn lenses
  "One line for each place CHANGES touch: [{:line :title}]."
  [changes]
  (vec (for [[line cs] (sort-by key (group-by :line (remove :gone? (filter :line (map plain changes)))))]
         {:line line
          :title (str/join "; " (distinct (map #(str (str/upper-case (:level %)) " " (:text %)) cs)))})))

(defn summary
  "What a client is told: {:status \"ok\" or \"to-decide\" :locked n :proposed n
   :message m}."
  [changes baseline-name]
  (let [n (frequencies (map :level (map plain changes)))
        locked (get n "locked" 0)
        proposed (get n "proposed" 0)]
    {:status (if (seq changes) "to-decide" "ok")
     :locked locked
     :proposed proposed
     :message (if (seq changes)
                (str (str/join " and " (remove nil? [(when (pos? locked) (str locked " locked"))
                                                     (when (pos? proposed) (str proposed " proposed"))]))
                     (if (= 1 (+ locked proposed)) " change" " changes") " to contracts since " baseline-name)
                (str "no changes to contracts since " baseline-name))}))
