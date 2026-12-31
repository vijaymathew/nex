(ns nex.lsp-verify
  "What `nex lsp` shows of a file's proofs: `nex verify --json`, run on the
   saved file, as diagnostics and code lenses.

   It runs in a process of its own. The checks as you type go on meanwhile,
   a run that is no longer wanted can be stopped, and nothing of the
   verifier or of the program, whose routines it may call, runs in the
   server. A file takes about as long as `nex verify` does: a second for
   most."
  (:require [clojure.data.json :as json]
            [clojure.string :as str])
  (:import [java.lang.management ManagementFactory]
           [java.util.concurrent ExecutorService Executors]))

(def command
  "The command a client sends (workspace/executeCommand), with a document's
   uri and, if it likes, {:quiet true}."
  "nex.server.verify")

;; ---------------------------------------------------------------------------
;; Running it

(defn- java-command
  "This program's own java, with the options it was started with, running
   `nex` with ARGS."
  [args]
  (let [options (remove #(re-find #"^-(XX:(AOTCacheOutput|AOTMode|ArchiveClassesAtExit)|agentlib|agentpath|javaagent)" %)
                        (.getInputArguments (ManagementFactory/getRuntimeMXBean)))]
    (vec (concat [(str (System/getProperty "java.home") "/bin/java")]
                 options
                 ["-cp" (System/getProperty "java.class.path") "clojure.main" "-m" "nex.cli"]
                 args))))

(defn- stop! [^Process p]
  (doseq [^java.lang.ProcessHandle h (iterator-seq (.iterator (.descendants p)))] (.destroyForcibly h))
  (.destroyForcibly p))

(def ^:private ^ExecutorService runs
  "One at a time, so that saving many files does not start as many."
  (Executors/newSingleThreadExecutor
   (reify java.util.concurrent.ThreadFactory
     (newThread [_ r] (doto (Thread. ^Runnable r "nex-lsp-verify") (.setDaemon true))))))

(def ^:private wanted
  "uri -> what stands for the last run asked for."
  (atom {}))

(def ^:private running
  "{:uri :process} of the run under way, or nil."
  (atom nil))

(defn cancel!
  "Stop the run for URI (or another key it was given), if there is one: its
   report will be nil."
  [uri]
  (swap! wanted dissoc uri)
  (let [{:keys [process] :as r} @running]
    (when (= uri (:uri r)) (stop! process))))

(defn cancel-all! []
  (reset! wanted {})
  (some-> @running :process stop!))

(defn run-nex!
  "Run `nex` with ARGS, a command that writes a JSON report, for URI, or
   another key, and call DONE, on another thread, with the report, or with
   nil when a later run or cancel! took its place. A run that gives no report
   gives one of status \"crashed\"."
  [uri args done]
  (cancel! uri)
  (let [token (Object.)
        wanted? #(identical? token (get @wanted uri))]
    (swap! wanted assoc uri token)
    (.submit runs
             ^Runnable
             (fn []
               (let [report
                     (when (wanted?)
                       (try
                         (let [p (.start (doto (ProcessBuilder. ^java.util.List (java-command args))
                                           (.redirectError java.lang.ProcessBuilder$Redirect/DISCARD)))]
                           (reset! running {:uri uri :process p})
                           (try
                             ;; cancelled while it was being started
                             (when-not (wanted?) (stop! p))
                             (.close (.getOutputStream p))
                             (let [out (slurp (.getInputStream p) :encoding "UTF-8")]
                               (.waitFor p)
                               (json/read-str out :key-fn keyword))
                             (finally (reset! running nil))))
                         (catch Throwable _ {:status "crashed"})))]
                 (done (when (wanted?) report)))))))

(defn verify!
  "run-nex!, for `nex verify --json` on the file at PATH, URI's."
  [uri path done]
  (run-nex! uri ["verify" "--json" path] done))

;; ---------------------------------------------------------------------------
;; What is shown of a report

(defn- not-proved [{:keys [result line column]} text reason]
  {:line line
   :col (some-> column dec)
   ;; a run broke it, so it is wrong; else it is only not known to be right
   :severity (if (= "failed" result) 2 3)
   :code result
   :message (str (if (= "failed" result) "Fails: " "Not proved: ") text (when reason (str "\n" reason)))})

(defn items
  "What is not proved in REPORT, as nex.lsp's diagnostics:
   [{:line :col :severity :code :message}]."
  [{:keys [calls routines]}]
  (vec
   (concat
    (for [{:keys [obligations]} routines
          o obligations
          :when (not= "proved" (:result o))]
      (not-proved o (:text o) (:text (:reason o))))
    (for [{:keys [gaps]} routines, g gaps]
      {:line (:line g) :severity 3 :code (:kind g) :message (str "Not proved: " (:text g))})
    (for [{:keys [clauses text] :as c} calls
          :when (not= "proved" (:result c))]
      (not-proved c (str "the call " text)
                  (str/join "\n" (for [k clauses :when (not= "proved" (:result k))]
                                   (str "require " (:source k)
                                        (when-let [t (:text (:reason k))] (str ": " t))))))))))

(defn- routine-title [{:keys [obligations gaps]} calls]
  (let [n (frequencies (concat (map :result obligations) (map :result calls)))
        part (fn [k word] (when-let [c (get n k)] (str c " " word)))
        open (remove nil? [(part "failed" (if (= 1 (get n "failed")) "fails" "fail"))
                           (part "unknown" "not proved")
                           (when (seq gaps) (str (count gaps) (if (next gaps) " gaps" " gap")))])]
    (cond
      (get n "failed") (str "✗ " (str/join ", " (concat open (remove nil? [(part "proved" "proved")]))))
      (seq open) (str "? " (str/join ", " (concat open (remove nil? [(part "proved" "proved")]))))
      :else (str "✓ " (or (part "proved" "proved") "proved")))))

(defn lenses
  "One line for each routine of REPORT: [{:line :title}]."
  [{:keys [routines calls]}]
  (let [by-caller (group-by :caller calls)]
    (vec (for [{:keys [id line] :as r} routines :when line]
           {:line line :title (routine-title r (get by-caller id))}))))

(defn summary
  "What a client is told when a run is over: {:status :message} and, when
   the file could be verified, :proved, :failed, :unknown and :gaps."
  [{:keys [status prover] {:keys [calls obligations gaps]} :summary}]
  (cond
    (nil? status) {:status "cancelled" :message nil}
    (= "crashed" status) {:status status :message "nex verify stopped without a report"}
    (= "error" status) {:status status :message "not verified: the file has errors"}
    (not= "used" (:state prover))
    {:status "no-prover" :message "nothing can be proved without Z3 (nex verify --install-z3)"}
    :else
    (let [{:keys [proved failed unknown] :as n} (merge-with + calls obligations)]
      (assoc n :status status :gaps gaps
             :message (str/join ", " (remove nil? [(when (pos? failed) (str failed " failed"))
                                                   (when (pos? unknown) (str unknown " not proved"))
                                                   (when (pos? gaps) (str gaps (if (= 1 gaps) " gap" " gaps")))
                                                   (str proved " proved")]))))))

;; ---------------------------------------------------------------------------
;; After an edit

(defn- in-common [xs ys] (count (take-while true? (map = xs ys))))

(defn moved
  "Where each line (1-based) of OLD, the lines verified, is in NEW, the lines
   now: a function that gives nil for one in the part that was edited."
  [old new]
  (if (= old new)
    identity
    (let [before (in-common old new)
          after (min (in-common (rseq old) (rseq new))
                     (- (min (count old) (count new)) before))]
      (fn [line]
        (cond
          (nil? line) nil
          (<= line before) line
          (> line (- (count old) after)) (+ line (- (count new) (count old))))))))

(defn- at-new-lines [move xs]
  (vec (for [{:keys [line] :as x} xs
             :let [l (move line)]
             :when (or l (nil? line))]
         (assoc x :line l))))

(defn shown
  "What to show in a document whose lines are NOW: {:items :lenses}, for
   RESULTS, {:lines those verified, :items (items) :lenses (lenses) :stale?
   whether something else was saved since, :live? whether they keep up with
   the edits by themselves}. What is not in the edited part stays where its
   line went, and, unless live, says that it is from before."
  [{:keys [lines stale? live?] :as results} now]
  (when results
    (let [move (moved lines now)
          old? (and (not live?) (or stale? (not= lines now)))]
      {:items (cond->> (at-new-lines move (:items results))
                old? (mapv #(update % :message str "\n(before the last edits: save and verify again)")))
       :lenses (cond->> (at-new-lines move (:lenses results))
                 old? (mapv #(update % :title str " before the last edits")))})))
