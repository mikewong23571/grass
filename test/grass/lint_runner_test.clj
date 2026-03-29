(ns grass.lint-runner-test
    (:require [clojure.java.io :as io]
              [clojure.string :as str]
              [clojure.test :refer [deftest is]]
              [grass.lint-runner :as sut]))

(defn- temp-dir
       [prefix]
       (.toFile (java.nio.file.Files/createTempDirectory prefix (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- err-output
       [f]
       (let [writer (java.io.StringWriter.)]
            (binding [*err* writer]
                     (f))
            (str writer)))

(deftest parse-issue-line-extracts-structured-fields
         (is (= {:path "src/grass/grass.clj"
                 :row 89
                 :col 26
                 :level "error"
                 :message "Unresolved symbol: raw-client"
                 :raw "src/grass/grass.clj:89:26: error: Unresolved symbol: raw-client"}
                (#'sut/parse-issue-line
                 "src/grass/grass.clj:89:26: error: Unresolved symbol: raw-client"))))

(deftest advice-covers-common-kondo-messages
         (is (str/includes? (#'sut/advice-for-message "Unresolved symbol: raw-client")
                            "locally bound"))
         (is (str/includes? (#'sut/advice-for-message "Unresolved namespace codex.app-server. Are you missing a require?")
                            "ns form"))
         (is (str/includes? (#'sut/advice-for-message "#'clojure.test/testing is referred but never used")
                            "unused refer"))
         (is (str/includes? (#'sut/advice-for-message "unused binding x")
                            "start with _")))

(deftest overlong-files-detects-large-namespace-files
         (let [root (temp-dir "grass-lint-lines")
               src-dir (doto (io/file root "src") .mkdirs)
               ns-file (io/file src-dir "sample.clj")
               text-file (io/file src-dir "notes.txt")]
              (spit ns-file "(ns sample.core)\n(defn a [] 1)\n(defn b [] 2)\n")
              (spit text-file "not clojure")
              (with-redefs-fn {#'sut/ns-line-targets [(.getPath root)]
                               #'sut/max-ns-lines 2}
                              (fn []
                                  (is (= [{:path (.getPath ns-file)
                                           :line-count 3}]
                                         (#'sut/overlong-files)))))))

(deftest crowded-directories-detects-too-many-direct-entries
         (let [root (temp-dir "grass-lint-dir")
               docs-dir (doto (io/file root "doc") .mkdirs)]
              (doseq [name ["a.md" "b.md" "c.md"]]
                     (spit (io/file docs-dir name) name))
              (with-redefs-fn {#'sut/directory-targets [(.getPath docs-dir)]
                               #'sut/max-directory-entries 2}
                              (fn []
                                  (is (= [{:path (.getPath docs-dir)
                                           :entry-count 3}]
                                         (#'sut/crowded-directories)))))))

(deftest custom-rule-messages-include-repair-guidance
         (let [file-msg (err-output #(#'sut/print-overlong-file-errors!
                                      [{:path "src/grass/runtime.clj"
                                        :line-count 401}]))
               dir-msg (err-output #(#'sut/print-crowded-directory-errors!
                                     [{:path "doc"
                                       :entry-count 9}]))]
              (is (str/includes? file-msg "lint:file-length"))
              (is (str/includes? file-msg "Suggested fix"))
              (is (str/includes? dir-msg "lint:directory-size"))
              (is (str/includes? dir-msg "Suggested fix"))))
