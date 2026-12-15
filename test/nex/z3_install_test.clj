(ns nex.z3-install-test
  "Getting Z3 for nex verify (src/nex/z3_install.clj). A fake wheel stands
   in for the download, read from a file: URL, so nothing is downloaded."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nex.z3 :as z3]
            [nex.z3-install :as inst])
  (:import (java.io File)
           (java.security MessageDigest)
           (java.util.zip ZipEntry ZipOutputStream)))

(defn- temp-dir []
  (doto (File/createTempFile "z3-install" "")
    (.delete)
    (.mkdirs)))

(defn- sha256 [^File f]
  (let [d (MessageDigest/getInstance "SHA-256")]
    (.update d (java.nio.file.Files/readAllBytes (.toPath f)))
    (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest d)))))

(defn- fake-wheel
  "A zip at DIR/NAME holding ENTRIES, {entry-name text}."
  [^File dir name entries]
  (let [f (io/file dir name)]
    (with-open [out (ZipOutputStream. (io/output-stream f))]
      (doseq [[n text] entries]
        (.putNextEntry out (ZipEntry. ^String n))
        (.write out (.getBytes ^String text "UTF-8"))
        (.closeEntry out)))
    f))

(def ^:private fake-z3
  "#!/bin/sh\necho 'Z3 version 5.5.0 - 64 bit'\n")

(defn- serve
  "A build for the fake wheel FILE, with its checksum, and the base URL it
   is read from."
  [^File file build]
  [(assoc build :file (.getName file) :sha256 (sha256 file))
   (str (.toURI (.getParentFile file)))])

(def ^:private unix-build
  {:files {"z3" "z3_solver-5.5.0.0.data/data/bin/z3"}})

(deftest which-build
  (testing "each system Nex has a build for"
    (doseq [[sys k] [[{:os :linux :arch :x64 :glibc "2.39"} :linux-x64]
                     [{:os :linux :arch :x64 :glibc "2.27"} :linux-x64]
                     [{:os :linux :arch :arm64 :glibc "2.38"} :linux-arm64]
                     [{:os :macos :arch :x64 :os-version "13.0"} :macos-x64]
                     [{:os :macos :arch :arm64 :os-version "15.1.1"} :macos-arm64]
                     [{:os :windows :arch :x64 :os-version "10.0"} :windows-x64]
                     [{:os :windows :arch :arm64 :os-version "10.0"} :windows-arm64]]]
      (is (= k (:key (inst/build-for sys))) (pr-str sys))))
  (testing "a system with none says why, and how to get Z3 another way"
    (doseq [[sys why] [[{:os :linux :arch :x64 :glibc nil} "musl"]
                       [{:os :linux :arch :x64 :glibc "2.17"} "glibc 2.27 or later, and this system has 2.17"]
                       [{:os :linux :arch :arm64 :glibc "2.36"} "glibc 2.38 or later"]
                       [{:os :macos :arch :arm64 :os-version "12.7"} "macOS 13 or later"]
                       [{:os :linux :arch nil :glibc "2.39"} "no build of Z3 for this system"]
                       [{:os nil :arch :x64} "no build of Z3 for this system"]]]
      (let [{:keys [none key]} (inst/build-for sys)]
        (is (nil? key) (pr-str sys))
        (is (str/includes? (str none) why) (pr-str sys))
        (is (str/includes? (str none) "NEX_Z3") (pr-str sys)))))
  (testing "versions compare as numbers"
    (is (:key (inst/build-for {:os :linux :arch :x64 :glibc "2.100"})))
    (is (:key (inst/build-for {:os :macos :arch :x64 :os-version "13"})))))

(deftest the-builds
  (testing "each build names a checksum, and the program to take"
    (doseq [[k b] inst/builds]
      (is (re-matches #"[0-9a-f]{64}" (:sha256 b)) (str k))
      (is (str/ends-with? (:file b) ".whl") (str k))
      (is (= (if (str/starts-with? (name k) "windows") ["z3.exe"] ["z3"])
             (keys (:files b)))
          (str k))))
  (testing "the license goes with Z3"
    (is (str/includes? inst/license "MIT License"))))

(deftest installing
  (let [work (temp-dir)
        dir (io/file work "nex" "z3")
        wheel (fake-wheel work "fake.whl" {"z3_solver-5.5.0.0.data/data/bin/z3" fake-z3
                                           "z3/lib/libz3.so" "not wanted"})
        [build base] (serve wheel unix-build)]
    (testing "the program, its license and the version, in DIR"
      (let [path (inst/install! build dir base)]
        (is (= (.getPath (io/file dir "bin" "z3")) path))
        (is (.canExecute (io/file path)))
        (is (= fake-z3 (slurp path)))
        (is (= inst/license (slurp (io/file dir "LICENSE.txt"))))
        (is (= inst/version (inst/installed-version dir)))
        (is (= ["z3"] (vec (.list (io/file dir "bin")))) "only what the build names")
        (when-not (str/starts-with? (str/lower-case (System/getProperty "os.name")) "windows")
          (is (= "5.5.0" (z3/version path)) "the program runs"))))
    (testing "a download that does not match its checksum is not used"
      (let [other (fake-wheel work "other.whl" {"z3_solver-5.5.0.0.data/data/bin/z3" "#!/bin/sh\necho changed\n"})
            e (try (inst/install! (assoc build :file "other.whl") dir base) nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (some? e))
        (is (str/includes? (ex-message e) "does not match the checksum"))
        (is (str/includes? (ex-message e) (sha256 other)))
        (is (= fake-z3 (slurp (io/file dir "bin" "z3"))) "what was there stays")
        (is (= inst/version (inst/installed-version dir)))))
    (testing "a download that fails leaves DIR as it was"
      (let [e (try (inst/install! (assoc build :file "missing.whl") dir base) nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (str/includes? (ex-message e) "Could not download"))
        (is (= fake-z3 (slurp (io/file dir "bin" "z3"))))))
    (testing "a download without the program is not used"
      (let [empty-wheel (fake-wheel work "empty.whl" {"README" "nothing"})
            [b base] (serve empty-wheel unix-build)
            e (try (inst/install! b dir base) nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (str/includes? (ex-message e) "has no z3_solver-5.5.0.0.data/data/bin/z3"))
        (is (= fake-z3 (slurp (io/file dir "bin" "z3"))))))
    (testing "a folder that cannot be written is named"
      (let [blocked (io/file work "blocked")
            _ (spit blocked "a file, not a folder")
            e (try (inst/install! build (io/file blocked "z3") base) nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (str/includes? (ex-message e) (str "Cannot write in " blocked)))))
    (testing "nothing is left beside DIR"
      (is (= ["z3"] (vec (.list (io/file work "nex"))))))
    (testing "Nex finds the copy it installed"
      (with-redefs [z3/installed-path (constantly (io/file dir "bin" "z3"))]
        (when-not (str/starts-with? (str/lower-case (System/getProperty "os.name")) "windows")
          (is (= :installed (:from (z3/find-z3 nil)))))))))

(deftest installing-for-windows
  (let [work (temp-dir)
        dir (io/file work "z3")
        wheel (fake-wheel work "win.whl" {"z3_solver-5.5.0.0.data/data/bin/z3.exe" "exe"
                                          "z3_solver-5.5.0.0.data/data/bin/z3" "another system's"
                                          "z3/lib/libz3.dll" "not wanted"
                                          "z3/lib/msvcp140.dll" "a"
                                          "z3/lib/msvcp140_1.dll" "b"
                                          "z3/lib/vcruntime140.dll" "c"
                                          "z3/lib/vcruntime140_1.dll" "d"
                                          "z3/lib/vcomp140.dll" "e"})
        [build base] (serve wheel (select-keys (:windows-x64 inst/builds) [:files :runtime]))]
    (inst/install! build dir base)
    (is (= #{"z3.exe" "msvcp140.dll" "msvcp140_1.dll" "vcruntime140.dll" "vcruntime140_1.dll" "vcomp140.dll"}
           (set (.list (io/file dir "bin"))))
        "the program and the runtime it needs, not libz3.dll")))
