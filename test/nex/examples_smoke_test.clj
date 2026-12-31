(ns nex.examples-smoke-test
  "Smoke test: every example under examples/ that is self-checking (i.e. not a
   live network program) must parse, type-check, and run without error through
   the real `nex run` path (`nex.eval/eval-file`). This guards the examples
   against drift as the language and standard library evolve.

   The handful of network programs (servers/clients that bind ports or make live
   connections) are excluded — they are meant to run against a live peer, not in
   a non-interactive test. examples/contracts_at_work/ is a work-in-progress
   sample-app series with real CLI tools that call System.exit on a
   missing-argument error path (fatal to an in-process smoke test that gives
   every example zero args), live server/GUI mains meant to be launched by hand,
   and known-incomplete spikes (spike_swing/) — none of those run here. But each
   project's own checks.nex is a self-contained, self-checking regression suite
   (verified individually: pure computation in 01-04, loopback-only sockets/HTTP
   in 06/07, a headless Swing check in 08, and scratch-directory I/O under
   program.working_directory in 05/09), so those run alongside everything
   else. An example that reads NEX_USER_DIR itself can't run in-process like
   the rest — see run-failure-with-nex-user-dir below — because environment
   variables are the real OS environment, fixed for this JVM's whole
   lifetime; there is no way to make eval-file itself see a NEX_USER_DIR the
   test's own caller never set. (program.working_directory needs no such
   care: without NEX_USER_DIR it is this JVM's own folder, the repository
   root, which is what the subprocess would be given anyway.)"
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [nex.eval :as e]))

(def ^:private excluded-network-examples
  #{"echo_server.nex"
    "echo_client.nex"
    "http_server.nex"
    "http_client_to_server.nex"})

(defn- excluded-contracts-at-work-path?
  "True for anything under contracts_at_work/ except a checks.nex — CLI mains,
   server/GUI mains, and spike_swing/'s known-incomplete spikes."
  [^java.io.File f]
  (and (str/includes? (.getPath f) (str java.io.File/separator "contracts_at_work" java.io.File/separator))
       (not= (.getName f) "checks.nex")))

(def ^:private excluded-neural-network-mains
  "neural_network/'s two command-line programs, which its checks.nex covers:
   play.nex loads a trained model.json from the folder it is run in and
   train.nex trains on a word list (/usr/share/dict/words by default),
   writing one; each calls `exit(1)` when it finds neither, which would end
   this test's JVM, and train.nex takes minutes when it does."
  #{"play.nex" "train.nex"})

(defn- excluded-neural-network-path?
  "neural_network/'s command-line mains."
  [^java.io.File f]
  (and (str/includes? (.getPath f) (str java.io.File/separator "neural_network" java.io.File/separator))
       (contains? excluded-neural-network-mains (.getName f))))

(defn- excluded-coding-agent-path?
  "coding_agent/'s command-line program, code.nex, which its checks.nex
   covers: without an API key it prints how to get one and calls `exit(1)`,
   which would end this test's JVM, and with one it would talk to Claude.
   Also its sample_project/, a small project whose checks fail on purpose
   (it is what the agent is asked to fix), and the copies of it the agent
   works on, workspace/ and tmp_checks/."
  [^java.io.File f]
  (let [sep java.io.File/separator
        path (.getPath f)
        dir (str sep "coding_agent" sep)]
    (and (str/includes? path dir)
         (or (= (.getName f) "code.nex")
             (some #(str/includes? path (str dir % sep))
                   ["sample_project" "workspace" "tmp_checks"])))))

(defn- excluded-spreadsheet-main?
  "programming_in_nex/spreadsheet/'s command-line program, spreadsheet.nex,
   which reads commands from the console until end of input; its tests.nex
   and the chapter files beside it cover the same code."
  [^java.io.File f]
  (let [sep java.io.File/separator]
    (and (str/includes? (.getPath f) (str sep "spreadsheet" sep))
         (= (.getName f) "spreadsheet.nex"))))

(defn- excluded-tiny-prover-main?
  "tiny_prover/'s command-line program, tiny_prove.nex, which its checks.nex
   covers: with no file to prove it prints its usage and calls `exit(2)`,
   which would end this test's JVM."
  [^java.io.File f]
  (let [sep java.io.File/separator]
    (and (str/includes? (.getPath f) (str sep "tiny_prover" sep))
         (= (.getName f) "tiny_prove.nex"))))

(defn- excluded-ledger-main?
  "ledger/'s command-line program, server.nex, which serves until it is
   stopped and needs a database driver; its checks.nex covers the same code,
   when it has the driver."
  [^java.io.File f]
  (let [sep java.io.File/separator]
    (and (str/includes? (.getPath f) (str sep "ledger" sep))
         (= (.getName f) "server.nex"))))

(defn- tutorial-build-path?
  "Anything under a tutorial's build/ folder (neural_network/, digital_map/):
   the git-ignored output of tutorial/build.py, one copy of the project per
   stage of the tutorial, present only where it has been built and checked
   by that build itself."
  [^java.io.File f]
  (let [sep java.io.File/separator]
    (str/includes? (.getPath f) (str sep "tutorial" sep "build" sep))))

(defn- runs-in-its-own-folder?
  "digital_map/'s programs read kestrel_island.map from the folder they are
   started in (via NEX_USER_DIR, as `nex` sets it), so they run in a
   subprocess started there; see run-failure-with-nex-user-dir. Its library
   files, which only define things, run in-process like any other example.
   coding_agent/checks.nex is the same: it copies sample_project/ from the
   folder it is started in. So is tiny_prover/checks.nex, which reads the
   files of samples/."
  [^java.io.File f]
  (let [sep java.io.File/separator
        in-dir? #(str/includes? (.getPath f) (str sep % sep))]
    (or (and (in-dir? "digital_map")
             (str/includes? (slurp f) "kestrel_island.map"))
        (and (in-dir? "coding_agent")
             (str/includes? (slurp f) "sample_project"))
        (and (in-dir? "tiny_prover")
             (= (.getName f) "checks.nex")))))

;; Files examples write into the folder they run in: navigate.nex, run with
;; no display, draws its window into navigate.png instead.
(def ^:private example-written-files ["examples/digital_map/navigate.png"])

;; Relative directories the file-I/O examples create; they normally clean up
;; after themselves (delete_tree), but we remove these defensively in case an
;; example fails part-way through. tmp_dupcheck/tmp_radar_check come from
;; contracts_at_work/05_dup_finder and .../09_radar's checks.nex, created
;; under program.working_directory, the repository root here.
(def ^:private example-temp-dirs ["tmp_io" "tmp_bin_io" "tmp_dupcheck" "tmp_radar_check"])

;; Files examples write into the folder they run in, which is the repository
;; root here: graphics_example.nex saves the picture it draws as scene.png,
;; and the spreadsheet's tests.nex saves and loads test_sheet.txt.
(def ^:private example-temp-files ["scene.png" "mandelbrot.png" "test_sheet.txt"])

(defn- example-files []
  (->> (file-seq (io/file "examples"))
       (filter #(.isFile ^java.io.File %))
       (filter #(str/ends-with? (.getName ^java.io.File %) ".nex"))
       (remove #(contains? excluded-network-examples (.getName ^java.io.File %)))
       (remove excluded-contracts-at-work-path?)
       (remove excluded-neural-network-path?)
       (remove excluded-coding-agent-path?)
       (remove excluded-spreadsheet-main?)
       (remove excluded-tiny-prover-main?)
       (remove excluded-ledger-main?)
       (remove tutorial-build-path?)
       (sort-by #(.getPath ^java.io.File %))))

(defn- root-cause [^Throwable t]
  (loop [x t] (if-let [c (.getCause x)] (recur c) x)))

(defn- run-failure
  "Run an example through eval-file (suppressing its stdout). Returns nil on
   success, or a short failure description on error."
  [^java.io.File f]
  (try
    (binding [*out* (java.io.StringWriter.)]
      (e/eval-file (.getPath f)))
    nil
    (catch Throwable t
      (let [c (root-cause t)]
        (str (.getSimpleName (class c)) ": "
             (first (str/split-lines (or (.getMessage c) ""))))))))

(defn- needs-nex-user-dir?
  "Whether an example's own source reads NEX_USER_DIR (none does today:
   program.working_directory has replaced it) — detected from the source
   itself, not a hardcoded path list, so a future example gains the same
   treatment automatically instead of failing for want of it."
  [^java.io.File f]
  (str/includes? (slurp f) "NEX_USER_DIR"))

(defn- run-failure-with-nex-user-dir
  "Like run-failure, but for an example that reads NEX_USER_DIR: run it in a
   fresh subprocess with that env var set explicitly to DIR (mirroring what
   `bin/nex` exports before running a script), reusing this JVM's
   already-resolved classpath so it doesn't re-run dependency resolution.
   Headless, so that a program that would open a window takes its
   no-display path instead of waiting for someone to close it."
  [^java.io.File f ^String dir]
  (let [pb (ProcessBuilder. ^"[Ljava.lang.String;"
            (into-array String
                        ["java" "-Djava.awt.headless=true"
                         "-cp" (System/getProperty "java.class.path")
                         "clojure.main" "-m" "nex.eval" (.getPath f)]))]
    (.put (.environment pb) "NEX_USER_DIR" dir)
    (.redirectErrorStream pb true)
    (let [proc (.start pb)
          output (slurp (.getInputStream proc))
          code (.waitFor proc)]
      (when-not (zero? code)
        (str "subprocess exited " code ": " (first (str/split-lines output)))))))

(defn- delete-recursively [^java.io.File f]
  (when (.exists f)
    (when (.isDirectory f)
      (doseq [child (.listFiles f)] (delete-recursively child)))
    (.delete f)))

(deftest all-self-checking-examples-run
  (testing "every non-network example parses, type-checks, and runs without error"
    (try
      (let [files (example-files)]
        (is (<= 100 (count files))
            "sanity check: the example corpus was found")
        (doseq [^java.io.File f files]
          (let [failure (cond
                          (runs-in-its-own-folder? f)
                          (run-failure-with-nex-user-dir f (.getAbsolutePath (.getParentFile f)))

                          (needs-nex-user-dir? f)
                          (run-failure-with-nex-user-dir f (System/getProperty "user.dir"))

                          :else
                          (run-failure f))]
            (is (nil? failure)
                (str "example failed: " (.getPath f)
                     (when failure (str "\n  " failure)))))))
      (finally
        (doseq [d example-temp-dirs]
          (delete-recursively (io/file d)))
        (doseq [f (concat example-temp-files example-written-files)]
          (.delete (io/file f)))))))
