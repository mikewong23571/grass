(ns grass.runtime-test
    (:require [clojure.test :refer [deftest is testing]]
              [grass.runtime :as sut]))

(defn- temp-runtime
       []
       (sut/create-runtime {:workspace-dir (.toString (java.nio.file.Files/createTempDirectory "grass-runtime-test" (make-array java.nio.file.attribute.FileAttribute 0)))}))

(defn- package-files
       [{:keys [package-name
                description
                entry-ns
                entry-file
                entry-source
                test-ns
                test-file
                test-source
                dependencies
                exports]
         :or {description "Package"
              dependencies []
              exports []}}]
       (cond-> {"package.edn"
                (pr-str {:name package-name
                         :version "0.1.0"
                         :description description
                         :entry {:ns entry-ns
                                 :files [entry-file]}
                         :tests {:namespaces (cond-> []
                                                     test-ns (conj test-ns))
                                 :files (cond-> []
                                                test-file (conj test-file))}
                         :dependencies dependencies
                         :exports exports})
                entry-file entry-source}
               test-file
               (assoc test-file test-source)))

(defn- adder-package-files
       []
       (package-files
        {:package-name "math.adder"
         :description "Adder package"
         :entry-ns 'grass.testpkg.adder
         :entry-file "src/grass/testpkg/adder.clj"
         :entry-source "(ns grass.testpkg.adder)\n\n(defn adder-tool [ctx {:keys [a b]}]\n  (+ a b))\n"
         :test-ns 'grass.testpkg.adder-test
         :test-file "test/grass/testpkg/adder_test.clj"
         :test-source "(ns grass.testpkg.adder-test\n  (:require [clojure.test :refer [deftest is]]\n            [grass.testpkg.adder :as sut]))\n\n(deftest adder-works\n  (is (= 3 (sut/adder-tool nil {:a 1 :b 2}))))\n"
         :exports [{:type :tool
                    :name "adder"
                    :var 'grass.testpkg.adder/adder-tool
                    :description "Add two numbers"
                    :input-schema {:type "object"
                                   :properties {:a {:type "number"}
                                                :b {:type "number"}}
                                   :required ["a" "b"]
                                   :additionalProperties false}}]}))

(defn- assert-successful-test-result
       [result package-name]
       (is (= {:package package-name
               :passed true
               :summary {:test 1 :pass 1 :fail 0 :error 0}
               :failures []}
              (dissoc result :output)))
       (is (string? (:output result))))

(deftest package-create-test-load-read-search-and-call-close-the-loop
         (let [runtime (temp-runtime)]
              (testing "package-create"
                       (is (= {:package "math.adder"
                               :version "0.1.0"
                               :description "Adder package"
                               :created true
                               :files ["package.edn" "src/grass/testpkg/adder.clj" "test/grass/testpkg/adder_test.clj"]}
                              (sut/package-create! runtime {:files (adder-package-files)}))))
              (testing "package-test"
                       (assert-successful-test-result
                        (sut/package-test! runtime {:package "math.adder"})
                        "math.adder"))
              (testing "package-load"
                       (is (= {:package "math.adder"
                               :loaded true
                               :exports {:tools ["math.adder/adder"]
                                         :lenses []
                                         :hook-handlers []}}
                              (sut/package-load! runtime {:package "math.adder"}))))
              (testing "tool-call"
                       (is (= 7
                              (sut/tool-call runtime {:tool-id "math.adder/adder"
                                                      :arguments {:a 3 :b 4}})))
                       (is (= 9
                              (sut/tool-call runtime {:tool-name "adder"
                                                      :arguments {:a 4 :b 5}}))))
              (testing "search and read"
                       (is (= ["math.adder"]
                              (mapv :package (:packages (sut/package-search runtime "adder")))))
                       (let [package-read (sut/package-read runtime {:package "math.adder"})]
                            (is (= {:package "math.adder"
                                    :version "0.1.0"
                                    :description "Adder package"
                                    :status :loaded
                                    :exports {:tools [{:tool-id "math.adder/adder"
                                                       :name "adder"
                                                       :description "Add two numbers"}]
                                              :lenses []
                                              :hook-handlers []}
                                    :files ["package.edn" "src/grass/testpkg/adder.clj" "test/grass/testpkg/adder_test.clj"]}
                                   (dissoc package-read :last-test)))
                            (is (= {:passed true
                                    :summary {:test 1 :pass 1 :fail 0 :error 0}
                                    :failures []}
                                   (dissoc (:last-test package-read) :output)))
                            (is (string? (get-in package-read [:last-test :output])))))))

(deftest package-load-requires-a-successful-test-pass
         (let [runtime (temp-runtime)]
              (sut/package-create! runtime {:files (adder-package-files)})
              (is (thrown-with-msg?
                   clojure.lang.ExceptionInfo
                   #"Package must pass package-test before package-load"
                   (sut/package-load! runtime {:package "math.adder"})))))

(deftest package-create-accepts-keywordized-file-paths
         (let [runtime (temp-runtime)
               files (into {}
                           (map (fn [[path content]]
                                    [(keyword path) content]))
                           (adder-package-files))]
              (is (= {:package "math.adder"
                      :version "0.1.0"
                      :description "Adder package"
                      :created true
                      :files ["package.edn" "src/grass/testpkg/adder.clj" "test/grass/testpkg/adder_test.clj"]}
                     (sut/package-create! runtime {:files files})))))

(deftest loaded-tools-can-call-other-loaded-tools-by-fully-qualified-id
         (let [runtime (temp-runtime)
               files (package-files
                      {:package-name "math.combo"
                       :description "Nested tool package"
                       :entry-ns 'grass.testpkg.combo
                       :entry-file "src/grass/testpkg/combo.clj"
                       :entry-source "(ns grass.testpkg.combo)\n\n(defn adder-tool [ctx {:keys [a b]}]\n  (+ a b))\n\n(defn double-add-tool [ctx {:keys [a b]}]\n  (* 2 ((:call-tool ctx) \"math.combo/adder\" {:a a :b b})))\n"
                       :exports [{:type :tool
                                  :name "adder"
                                  :var 'grass.testpkg.combo/adder-tool
                                  :description "Add"
                                  :input-schema {:type "object"}}
                                 {:type :tool
                                  :name "double-add"
                                  :var 'grass.testpkg.combo/double-add-tool
                                  :description "Double add"
                                  :input-schema {:type "object"}}]})]
              (sut/package-create! runtime {:files files})
              (sut/package-test! runtime {:package "math.combo"})
              (sut/package-load! runtime {:package "math.combo"})
              (is (= 14
                     (sut/tool-call runtime {:tool-id "math.combo/double-add"
                                             :arguments {:a 3 :b 4}})))))

(deftest tool-name-ambiguity-requires-fully-qualified-tool-id
         (let [runtime (temp-runtime)
               csv-files (package-files
                          {:package-name "csv-tools"
                           :description "CSV parser"
                           :entry-ns 'grass.testpkg.csv
                           :entry-file "src/grass/testpkg/csv.clj"
                           :entry-source "(ns grass.testpkg.csv)\n\n(defn parse-tool [ctx {:keys [value]}]\n  (str \"csv:\" value))\n"
                           :exports [{:type :tool
                                      :name "parse"
                                      :var 'grass.testpkg.csv/parse-tool
                                      :description "Parse csv"
                                      :input-schema {:type "object"}}]})
               json-files (package-files
                           {:package-name "json-tools"
                            :description "JSON parser"
                            :entry-ns 'grass.testpkg.json
                            :entry-file "src/grass/testpkg/json.clj"
                            :entry-source "(ns grass.testpkg.json)\n\n(defn parse-tool [ctx {:keys [value]}]\n  (str \"json:\" value))\n"
                            :exports [{:type :tool
                                       :name "parse"
                                       :var 'grass.testpkg.json/parse-tool
                                       :description "Parse json"
                                       :input-schema {:type "object"}}]})]
              (doseq [[package-name files] [["csv-tools" csv-files]
                                            ["json-tools" json-files]]]
                     (sut/package-create! runtime {:files files})
                     (sut/package-test! runtime {:package package-name})
                     (sut/package-load! runtime {:package package-name}))
              (is (= "csv:data"
                     (sut/tool-call runtime {:tool-id "csv-tools/parse"
                                             :arguments {:value "data"}})))
              (is (= "json:data"
                     (sut/tool-call runtime {:tool-id "json-tools/parse"
                                             :arguments {:value "data"}})))
              (let [error (try
                           (sut/tool-call runtime {:tool-name "parse"
                                                   :arguments {:value "data"}})
                           nil
                           (catch clojure.lang.ExceptionInfo error
                                  error))]
                   (is (instance? clojure.lang.ExceptionInfo error))
                   (is (= {:kind :grass/ambiguous-tool-name
                           :tool-name "parse"
                           :matches ["csv-tools/parse" "json-tools/parse"]}
                          (ex-data error))))))

(deftest package-create-overwrite-supports-repair-loop-on-same-version
         (let [runtime (temp-runtime)
               broken-files (package-files
                             {:package-name "math.repair"
                              :description "Repair loop package"
                              :entry-ns 'grass.testpkg.repair
                              :entry-file "src/grass/testpkg/repair.clj"
                              :entry-source "(ns grass.testpkg.repair)\n\n(defn adder-tool [ctx {:keys [a b]}]\n  (+ a b 1))\n"
                              :test-ns 'grass.testpkg.repair-test
                              :test-file "test/grass/testpkg/repair_test.clj"
                              :test-source "(ns grass.testpkg.repair-test\n  (:require [clojure.test :refer [deftest is]]\n            [grass.testpkg.repair :as sut]))\n\n(deftest adder-works\n  (is (= 3 (sut/adder-tool nil {:a 1 :b 2}))))\n"
                              :exports [{:type :tool
                                         :name "adder"
                                         :var 'grass.testpkg.repair/adder-tool
                                         :description "Add"
                                         :input-schema {:type "object"}}]})
               fixed-files (package-files
                            {:package-name "math.repair"
                             :description "Repair loop package"
                             :entry-ns 'grass.testpkg.repair
                             :entry-file "src/grass/testpkg/repair.clj"
                             :entry-source "(ns grass.testpkg.repair)\n\n(defn adder-tool [ctx {:keys [a b]}]\n  (+ a b))\n"
                             :test-ns 'grass.testpkg.repair-test
                             :test-file "test/grass/testpkg/repair_test.clj"
                             :test-source "(ns grass.testpkg.repair-test\n  (:require [clojure.test :refer [deftest is]]\n            [grass.testpkg.repair :as sut]))\n\n(deftest adder-works\n  (is (= 3 (sut/adder-tool nil {:a 1 :b 2}))))\n"
                             :exports [{:type :tool
                                        :name "adder"
                                        :var 'grass.testpkg.repair/adder-tool
                                        :description "Add"
                                        :input-schema {:type "object"}}]})]
              (sut/package-create! runtime {:files broken-files})
              (is (= false (:passed (sut/package-test! runtime {:package "math.repair"}))))
              (sut/package-create! runtime {:files fixed-files})
              (assert-successful-test-result
               (sut/package-test! runtime {:package "math.repair"})
               "math.repair")
              (sut/package-load! runtime {:package "math.repair"})
              (is (= 7
                     (sut/tool-call runtime {:tool-id "math.repair/adder"
                                             :arguments {:a 3 :b 4}})))))

(deftest package-reload-cleans-up-renamed-namespaces
         (let [runtime (temp-runtime)
               old-files (package-files
                          {:package-name "math.rename"
                           :description "Namespace rename package"
                           :entry-ns 'grass.testpkg.rename.old
                           :entry-file "src/grass/testpkg/rename/old.clj"
                           :entry-source "(ns grass.testpkg.rename.old)\n\n(defn adder-tool [ctx {:keys [a b]}]\n  (+ a b))\n"
                           :test-ns 'grass.testpkg.rename.old-test
                           :test-file "test/grass/testpkg/rename/old_test.clj"
                           :test-source "(ns grass.testpkg.rename.old-test\n  (:require [clojure.test :refer [deftest is]]\n            [grass.testpkg.rename.old :as sut]))\n\n(deftest old-adder-works\n  (is (= 3 (sut/adder-tool nil {:a 1 :b 2}))))\n"
                           :exports [{:type :tool
                                      :name "adder"
                                      :var 'grass.testpkg.rename.old/adder-tool
                                      :description "Add"
                                      :input-schema {:type "object"}}]})
               new-files (package-files
                          {:package-name "math.rename"
                           :description "Namespace rename package"
                           :entry-ns 'grass.testpkg.rename.new
                           :entry-file "src/grass/testpkg/rename/new.clj"
                           :entry-source "(ns grass.testpkg.rename.new)\n\n(defn adder-tool [ctx {:keys [a b]}]\n  (- (+ a b) 0))\n"
                           :test-ns 'grass.testpkg.rename.new-test
                           :test-file "test/grass/testpkg/rename/new_test.clj"
                           :test-source "(ns grass.testpkg.rename.new-test\n  (:require [clojure.test :refer [deftest is]]\n            [grass.testpkg.rename.new :as sut]))\n\n(deftest new-adder-works\n  (is (= 3 (sut/adder-tool nil {:a 1 :b 2}))))\n"
                           :exports [{:type :tool
                                      :name "adder"
                                      :var 'grass.testpkg.rename.new/adder-tool
                                      :description "Add"
                                      :input-schema {:type "object"}}]})]
              (sut/package-create! runtime {:files old-files})
              (sut/package-test! runtime {:package "math.rename"})
              (sut/package-create! runtime {:files new-files})
              (sut/package-test! runtime {:package "math.rename"})
              (sut/package-load! runtime {:package "math.rename"})
              (is (nil? (find-ns 'grass.testpkg.rename.old)))
              (is (nil? (find-ns 'grass.testpkg.rename.old-test)))
              (is (= 7
                     (sut/tool-call runtime {:tool-id "math.rename/adder"
                                             :arguments {:a 3 :b 4}})))))

(deftest package-load-registers-lens-and-hook-handler-exports
         (let [runtime (temp-runtime)
               files (package-files
                      {:package-name "csv.tools"
                       :description "CSV package"
                       :entry-ns 'grass.testpkg.csv.bundle
                       :entry-file "src/grass/testpkg/csv/bundle.clj"
                       :entry-source "(ns grass.testpkg.csv.bundle)\n\n(defn parse-tool [ctx {:keys [value]}]\n  (str \"csv:\" value))\n\n(defn preview-lens [ctx state]\n  state)\n\n(defn log-hook [ctx event]\n  ((:notify ctx) {:message (str \"hook saw \" (:tool-id event))})\n  event)\n"
                       :exports [{:type :tool
                                  :name "parse"
                                  :var 'grass.testpkg.csv.bundle/parse-tool
                                  :description "Parse csv"
                                  :input-schema {:type "object"}}
                                 {:type :lens
                                  :name "csv-preview"
                                  :var 'grass.testpkg.csv.bundle/preview-lens
                                  :description "Preview csv state"}
                                 {:type :hook-handler
                                  :name "log-csv-ops"
                                  :hook-point :after-tool-execute
                                  :var 'grass.testpkg.csv.bundle/log-hook
                                  :description "Log csv events"}]})]
              (sut/package-create! runtime {:files files})
              (sut/package-test! runtime {:package "csv.tools"})
              (is (= {:package "csv.tools"
                      :loaded true
                      :exports {:tools ["csv.tools/parse"]
                                :lenses ["csv-preview"]
                                :hook-handlers [{:hook-point :after-tool-execute
                                                 :name "csv.tools/log-csv-ops"}]}}
                     (sut/package-load! runtime {:package "csv.tools"})))
              (let [snapshot (sut/runtime-snapshot runtime)]
                   (is (contains? (:tool-registry snapshot) "csv.tools/parse"))
                   (is (contains? (:tool-registry snapshot) "grass.core/runtime-inspect"))
                   (is (contains? (:lens-registry snapshot) "csv-preview"))
                   (is (contains? (:lens-registry snapshot) "notifications"))
                   (is (= ["csv.tools/log-csv-ops"]
                          (mapv :hook-handler/name (get (:hook-handler-registry snapshot) :after-tool-execute)))))
              (is (= "csv:data"
                     (sut/tool-call runtime {:tool-id "csv.tools/parse"
                                             :arguments {:value "data"}})))
              (is (= ["hook saw csv.tools/parse"]
                     (mapv :outbox/message (:outbox (sut/runtime-snapshot runtime)))))
              (is (= :hook-fired
                     (:event/type (last (:events (sut/runtime-snapshot runtime))))))))

(deftest runtime-inspect-returns-summary-by-default-and-precise-paths-on-demand
         (let [runtime (temp-runtime)]
              (sut/enqueue-notification! runtime {:content "Inspect me"})
              (let [summary (sut/runtime-inspect runtime {})
                    preset-value (sut/runtime-inspect runtime {:path [:preset]})
                    packages-value (sut/runtime-inspect runtime {:path [:packages "grass.core" :package/status]})]
                   (is (= :home (:preset summary)))
                   (is (= nil (:current-package summary)))
                   (is (= 1 (:unread-notifications summary)))
                   (is (= 8 (:hook-point-count summary)))
                   (is (= 0 (:hook-handler-count summary)))
                   (is (= [{:package "grass.core"
                            :status :loaded
                            :version "0.1.0"}]
                          (:packages summary)))
                   (is (= :home preset-value))
                   (is (= :loaded packages-value)))))

(deftest package-create-rejects-conflicting-namespace-ownership
         (let [runtime (temp-runtime)
               files-a (package-files
                        {:package-name "pkg.a"
                         :description "Package A"
                         :entry-ns 'grass.testpkg.shared
                         :entry-file "src/grass/testpkg/shared.clj"
                         :entry-source "(ns grass.testpkg.shared)\n\n(defn tool-a [ctx args]\n  :a)\n"
                         :exports [{:type :tool
                                    :name "tool-a"
                                    :var 'grass.testpkg.shared/tool-a
                                    :description "Tool A"
                                    :input-schema {:type "object"}}]})
               files-b (package-files
                        {:package-name "pkg.b"
                         :description "Package B"
                         :entry-ns 'grass.testpkg.shared
                         :entry-file "src/grass/testpkg/shared.clj"
                         :entry-source "(ns grass.testpkg.shared)\n\n(defn tool-b [ctx args]\n  :b)\n"
                         :exports [{:type :tool
                                    :name "tool-b"
                                    :var 'grass.testpkg.shared/tool-b
                                    :description "Tool B"
                                    :input-schema {:type "object"}}]})]
              (sut/package-create! runtime {:files files-a})
              (let [error (try
                           (sut/package-create! runtime {:files files-b})
                           nil
                           (catch clojure.lang.ExceptionInfo error
                                  error))]
                   (is (instance? clojure.lang.ExceptionInfo error))
                   (is (= {:kind :grass/package-namespace-conflict
                           :package "pkg.b"
                           :declared-namespaces ['grass.testpkg.shared]
                           :conflicts [{:package "pkg.a"
                                        :namespaces ['grass.testpkg.shared]}]}
                          (ex-data error))))))
