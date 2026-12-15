(ns nex.z3-install
  "Getting Z3 for `nex verify` (docs/proposals/static-contracts.md,
   Installing Z3).

   Nex uses one release of Z3, so that every user gets the same answers.
   It downloads the build of that release for the user's system, checks it
   against a SHA-256 checksum written here, and keeps it in the user's Nex
   folder (nex.z3/installed-path). A checksum never comes from where Z3 is
   downloaded: whoever could change the download could change it too.

   The builds come from the Python packages (wheels) of Z3's release, which
   are zip files holding a `z3` program that runs on its own. For Linux on
   x64 they need an older glibc than the release's own zip, which needs
   glibc 2.43. Z3 is under the MIT license, whose text Nex keeps next to
   it: the wheels do not hold it.

   The installers run `nex verify --install-z3`, and `nex verify` gets Z3
   the first time it runs when there is none."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [nex.z3 :as z3])
  (:import (java.io File)
           (java.security DigestInputStream MessageDigest)
           (java.util.zip ZipFile)))

(def version
  "The release of Z3 Nex uses."
  "5.5.0")

(def ^:private release-url
  (str "https://github.com/Z3Prover/z3/releases/download/z3-" version "/"))

(def ^:private wheel-bin "z3_solver-5.5.0.0.data/data/bin/")

(def ^:private windows-runtime
  "The Microsoft C++ runtime z3.exe needs, which the wheel holds."
  #"z3/lib/(msvcp140[^/]*|vcruntime140[^/]*|vcomp140)\.dll")

(def builds
  "The build of Z3 for each system: the file to download, its size in MB,
   its checksum, and what to take from it: {name-in-bin entry-in-zip}, and
   for Windows the runtime its program needs."
  {:linux-x64 {:file "z3_solver-5.5.0.0-py3-none-manylinux_2_27_x86_64.whl"
               :sha256 "fd14a8733748c4e5a6f8aa458ab592753436c97ee0900a17bcfd6f618bc7d060"
               :mb 40 :glibc "2.27"
               :files {"z3" (str wheel-bin "z3")}}
   :linux-arm64 {:file "z3_solver-5.5.0.0-py3-none-manylinux_2_38_aarch64.whl"
                 :sha256 "c5b8e9128dc835a341ab603541e8439af2c8643ee90900f77dc37e8edd6442f4"
                 :mb 34 :glibc "2.38"
                 :files {"z3" (str wheel-bin "z3")}}
   :macos-x64 {:file "z3_solver-5.5.0.0-py3-none-macosx_13_0_x86_64.whl"
               :sha256 "a48f023c77cbd15a9b1a91289e72a4cf186670478a06434e1bc77c98c76b2374"
               :mb 51 :macos "13"
               :files {"z3" (str wheel-bin "z3")}}
   :macos-arm64 {:file "z3_solver-5.5.0.0-py3-none-macosx_13_0_arm64.whl"
                 :sha256 "e891d3a0e31f5899d3beed8345b4565787cb59d9e2bb205ec86a776674096e89"
                 :mb 47 :macos "13"
                 :files {"z3" (str wheel-bin "z3")}}
   :windows-x64 {:file "z3_solver-5.5.0.0-py3-none-win_amd64.whl"
                 :sha256 "da263914d924fae7893d4c85a6fcecfe5fd114a6db44919d38ed7b7ff7efef5c"
                 :mb 18
                 :files {"z3.exe" (str wheel-bin "z3.exe")}
                 :runtime windows-runtime}
   :windows-arm64 {:file "z3_solver-5.5.0.0-py3-none-win_arm64.whl"
                   :sha256 "bbd26dcdadf3e40f234fa51680298602831746741edb5346a55b6ee898d2834a"
                   :mb 18
                   :files {"z3.exe" (str wheel-bin "z3.exe")}
                   :runtime windows-runtime}})

(def license
  "Z3's license, from its release."
  "Z3
Copyright (c) Microsoft Corporation
All rights reserved.
MIT License

Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the \"Software\"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED *AS IS*, WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
")

;; ---------------------------------------------------------------------------
;; Which build

(defn- version-at-least?
  "Whether version string HAVE (2.39, 14.5) is at least WANT."
  [have want]
  (let [nums #(mapv parse-long (re-seq #"\d+" %))
        h (nums have) w (nums want)
        n (max (count h) (count w))
        pad #(into % (repeat (- n (count %)) 0))]
    (>= (compare (pad h) (pad w)) 0)))

(def ^:private how-to-install
  "Install Z3 another way, such as with the system's package manager, and
put it on the PATH or set NEX_Z3 to its path.")

(defn system
  "What decides the build for this system: {:os :arch :os-version :glibc},
   :glibc being glibc's version, or nil when the C library is another, such
   as musl."
  []
  (let [os-name (str/lower-case (System/getProperty "os.name" ""))
        os (cond (str/starts-with? os-name "linux") :linux
                 (str/starts-with? os-name "mac") :macos
                 (str/starts-with? os-name "windows") :windows)
        arch (case (str/lower-case (System/getProperty "os.arch" ""))
               ("amd64" "x86_64") :x64
               ("aarch64" "arm64") :arm64
               nil)]
    {:os os
     :arch arch
     :os-version (System/getProperty "os.version")
     :glibc (when (= :linux os)
              (try
                (let [p (.start (doto (ProcessBuilder. ["getconf" "GNU_LIBC_VERSION"])
                                  (.redirectErrorStream true)))
                      out (slurp (.getInputStream p))]
                  (when (zero? (.waitFor p))
                    (second (re-find #"glibc\s+(\d+(?:\.\d+)+)" out))))
                (catch Exception _ nil)))}))

(defn build-for
  "{:key k :build b} for the build of Z3 that runs on SYS (system), or
   {:none reason} when there is none."
  [{:keys [os arch os-version glibc]}]
  (let [k (when (and os arch) (keyword (str (name os) "-" (name arch))))
        b (get builds k)]
    (cond
      (nil? b)
      {:none (str "Nex has no build of Z3 for this system ("
                  (System/getProperty "os.name") ", " (System/getProperty "os.arch") "). "
                  how-to-install)}

      (and (:glibc b) (nil? glibc))
      {:none (str "Z3's build for Linux needs glibc, and this system uses another C library,"
                  " such as musl on Alpine Linux (there: apk add z3). " how-to-install)}

      (and (:glibc b) (not (version-at-least? glibc (:glibc b))))
      {:none (str "Z3's build for Linux needs glibc " (:glibc b) " or later, and this system has "
                  glibc ". " how-to-install)}

      (and (:macos b) os-version (not (version-at-least? os-version (:macos b))))
      {:none (str "Z3's build for macOS needs macOS " (:macos b) " or later, and this is "
                  os-version ". " how-to-install)}

      :else {:key k :build b})))

;; ---------------------------------------------------------------------------
;; Downloading and unpacking

(defn- hex [^bytes bs]
  (apply str (map #(format "%02x" (bit-and % 0xff)) bs)))

(defn- download!
  "Copy URL into the file TO, and return the SHA-256 of what was copied."
  [^String url ^File to]
  (let [digest (MessageDigest/getInstance "SHA-256")
        conn (doto (.openConnection (java.net.URL. url))
               (.setConnectTimeout 30000)
               (.setReadTimeout 60000))]
    (with-open [in (DigestInputStream. (.getInputStream conn) digest)]
      (io/copy in to))
    (hex (.digest digest))))

(defn- delete-tree! [^File f]
  (when (.isDirectory f)
    (doseq [c (.listFiles f)] (delete-tree! c)))
  (.delete f))

(defn- unpack!
  "Put what BUILD names from the zip file ZIP into the folder BIN."
  [^File zip build ^File bin]
  (.mkdirs bin)
  (with-open [zf (ZipFile. zip)]
    (doseq [[n entry] (:files build)]
      (let [e (or (.getEntry zf entry)
                    (throw (ex-info (str "The Z3 download has no " entry) {})))]
        (with-open [in (.getInputStream zf e)]
          (io/copy in (io/file bin n)))
        (.setExecutable (io/file bin n) true false)))
    (when-let [runtime (:runtime build)]
      (doseq [e (enumeration-seq (.entries zf))
              :let [[_ n] (re-matches runtime (.getName e))]
              :when n]
        (with-open [in (.getInputStream zf e)]
          (io/copy in (io/file bin (str n ".dll"))))))))

(defn install!
  "Download BUILD (builds) from BASE-URL, check its checksum, and put Z3
   in DIR, replacing what is there: DIR/bin/z3, DIR/LICENSE.txt and
   DIR/VERSION. Returns the path of the program. Throws with a message when
   the download fails or its checksum is not BUILD's, and leaves DIR as it
   was."
  ([build] (install! build (.getParentFile (.getParentFile (z3/installed-path))) release-url))
  ([build ^File dir base-url]
   (let [parent (doto (.getAbsoluteFile (.getParentFile (.getAbsoluteFile dir))) (.mkdirs))
         _ (when-not (and (.isDirectory parent) (.canWrite parent))
             (throw (ex-info (str "Cannot write in " parent ", where Nex keeps Z3") {})))
         download (File/createTempFile "z3-" ".download" parent)
         staging (io/file parent (str (.getName dir) ".new-" (System/nanoTime)))
         url (str base-url (:file build))]
     (try
       (let [sum (try (download! url download)
                      (catch java.io.IOException e
                        (throw (ex-info (str "Could not download " url ": " (or (ex-message e) e)) {}))))]
         (when-not (= sum (:sha256 build))
           (throw (ex-info (str "The download of " url " does not match the checksum Nex has for it,"
                                " so it was not used.\n  expected " (:sha256 build) "\n  got      " sum)
                           {:checksum sum})))
         (unpack! download build (io/file staging "bin"))
         (spit (io/file staging "LICENSE.txt") license)
         (spit (io/file staging "VERSION") (str version "\n"))
         (delete-tree! dir)
         (when-not (.renameTo staging dir)
           (throw (ex-info (str "Could not put Z3 in " dir) {})))
         (.getPath (io/file dir "bin" (first (keys (:files build))))))
       (finally
         (.delete download)
         (delete-tree! staging))))))

(defn installed-version
  "The version of the copy of Z3 Nex installed in DIR, or nil."
  ([] (installed-version (.getParentFile (.getParentFile (z3/installed-path)))))
  ([^File dir]
   (let [f (io/file dir "VERSION")]
     (when (and (.isFile f) (.canExecute (io/file dir "bin" (.getName (z3/installed-path)))))
       (str/trim (slurp f))))))

;; ---------------------------------------------------------------------------
;; For the command

(defn- problem
  "What went wrong, in E, for the user: the message install! gives, or the
   error from the system, such as a folder that cannot be written."
  [^Exception e]
  (if (instance? clojure.lang.ExceptionInfo e)
    (ex-message e)
    (str (or (ex-message e) (.getName (class e))) " (" (.getSimpleName (class e)) ")")))

(defn- say [& parts]
  (binding [*out* *err*]
    (println (apply str parts))
    (flush)))

(defn install-command!
  "`nex verify --install-z3`: install Nex's copy of Z3 unless it is there.
   Returns true when it is there afterwards."
  []
  (let [dir (.getParentFile (.getParentFile (z3/installed-path)))]
    (if (= version (installed-version dir))
      (do (println (str "Z3 " version " is already installed in " dir)) true)
      (let [{:keys [build none]} (build-for (system))]
        (if none
          (do (say none) false)
          (try
            (println (str "Downloading Z3 " version " (" (:mb build) " MB) for nex verify..."))
            (flush)
            (install! build)
            (println (str "Installed Z3 " version " in " dir))
            true
            (catch Exception e
              (say "Error: " (problem e))
              false)))))))

(defn ensure-z3!
  "Before `nex verify` runs: get Nex's copy of Z3 when NEX_Z3 names no Z3
   and Nex's copy is missing or another version. Says on the error output
   what it does, and why it could not; nex verify then uses the Z3 on the
   PATH, or ranges only."
  []
  (let [env (some-> (System/getenv "NEX_Z3") str/trim not-empty)
        dir (.getParentFile (.getParentFile (z3/installed-path)))]
    (when-not (or (and env (= :env (:from (z3/find-z3 env))))
                  (= version (installed-version dir)))
      (let [{:keys [build none]} (build-for (system))]
        (if none
          (when-not (z3/find-z3 env)
            (say none))
          (try
            (say "Getting Z3 " version " for nex verify (" (:mb build) " MB, once)...")
            (install! build)
            (say "Installed Z3 in " dir)
            ;; Never stops nex verify: it goes on without Z3.
            (catch Exception e
              (say "Could not get Z3: " (problem e)
                   "\nnex verify will try again next time."))))))))
