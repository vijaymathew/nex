(ns nex.nex-repair-test
  "tools/nex-repair, the program that asks a model to repair a file until it
   is proved (docs/proposals/verified-repair.md, step 5), through its own
   checks.nex: with scripted answers, a pretend API and the real `nex`.

   Four groups of its checks run here, at once: what needs no `nex`, the
   repair of a Stack from start to end, the cheats, and which contracts are
   looked at for being weak. The others, `guide`, `weak`,
   `not_done`, `keeping` and `routine`, take minutes in a source checkout,
   where each `nex` it runs loads Nex from source: run
   `bin/nex tools/nex-repair/checks.nex` for all."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- run-program
  "{:exit :out} of the program FILE of tools/nex-repair, run with ARGS in the
   folder DIR."
  [^java.io.File dir file & args]
  (let [nex (.getAbsolutePath (io/file "bin/nex"))
        builder (doto (ProcessBuilder.
                       ^java.util.List
                       (into [nex (.getAbsolutePath (io/file "tools/nex-repair" file))] args))
                  (.directory dir)
                  (.redirectErrorStream true))]
    (doto (.environment builder)
      (.put "NEX" nex)
      ;; no check may reach the real API
      (.remove "ANTHROPIC_API_KEY")
      (.remove "ANTHROPIC_AUTH_TOKEN")
      (.remove "ANTHROPIC_BASE_URL")
      (.remove "OPENAI_API_KEY"))
    (let [process (.start builder)]
      (.close (.getOutputStream process))
      (let [out (slurp (.getInputStream process))]
        {:exit (.waitFor process) :out out}))))

(deftest the-benchmark-runs
  (if (str/starts-with? (System/getProperty "os.name") "Windows")
    (println "SKIP nex-repair: bin/nex is a bash script")
    (let [dir (.toFile (java.nio.file.Files/createTempDirectory
                        "nex_bench" (make-array java.nio.file.attribute.FileAttribute 0)))
          task (.getAbsolutePath (io/file "tools/nex-repair/bench/tasks/without_zeros.task"))]
      (try
        (let [{:keys [out]} (run-program dir "bench.nex" task (.getPath dir) "--reference")]
          (is (str/includes? out "VERDICT right: HIDDEN TESTS PASS") out))
        (finally
          (doseq [f (reverse (file-seq dir))] (.delete ^java.io.File f)))))))

(deftest nex-repair-checks
  (if (str/starts-with? (System/getProperty "os.name") "Windows")
    (println "SKIP nex-repair: bin/nex is a bash script")
    (let [dir (.toFile (java.nio.file.Files/createTempDirectory
                        "nex_repair" (make-array java.nio.file.attribute.FileAttribute 0)))]
      (try
        (doseq [[group result] (mapv (fn [[g f]] [g @f])
                                     (mapv (fn [g] [g (future (run-program dir "checks.nex" g))])
                                           ["basics" "stack" "cheats" "touched"]))]
          (testing group
            (is (zero? (:exit result)) (:out result))))
        (testing "nothing is left behind"
          (is (empty? (.list dir))))
        (finally
          (doseq [f (reverse (file-seq dir))] (.delete ^java.io.File f)))))))
