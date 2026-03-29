(ns grass.runtime-test
    (:require [clojure.test :refer [deftest is testing]]
              [grass.runtime :as sut]))

(defn- temp-runtime
       []
       (sut/create-runtime {:workspace-dir (.toString (java.nio.file.Files/createTempDirectory "grass-runtime-test" (make-array java.nio.file.attribute.FileAttribute 0)))}))

(defn- adder-package-files
       []
       {"package.edn"
        (pr-str {:name "math.adder"
                 :version "0.1.0"
                 :description "Adder package"
                 :entry {:ns 'grass.testpkg.adder
                         :files ["src/grass/testpkg/adder.clj"]}
                 :tests {:namespaces ['grass.testpkg.adder-test]
                         :files ["test/grass/testpkg/adder_test.clj"]}
                 :exports [{:tool-name "adder"
                            :var 'grass.testpkg.adder/adder-tool
                            :description "Add two numbers"
                            :input-schema {:type "object"
                                           :properties {:a {:type "number"}
                                                        :b {:type "number"}}
                                           :required ["a" "b"]
                                           :additionalProperties false}}]})
        "src/grass/testpkg/adder.clj"
        "(ns grass.testpkg.adder)\n\n(defn adder-tool [ctx {:keys [a b]}]\n  (+ a b))\n"
        "test/grass/testpkg/adder_test.clj"
        "(ns grass.testpkg.adder-test\n  (:require [clojure.test :refer [deftest is]]\n            [grass.testpkg.adder :as sut]))\n\n(deftest adder-works\n  (is (= 3 (sut/adder-tool nil {:a 1 :b 2}))))\n"})

(deftest package-create-test-load-and-call-close-the-loop
         (let [runtime (temp-runtime)]
              (testing "package-create"
                       (is (= {:package "math.adder"
                               :version "0.1.0"
                               :description "Adder package"
                               :created true
                               :files ["package.edn" "src/grass/testpkg/adder.clj" "test/grass/testpkg/adder_test.clj"]}
                              (sut/package-create! runtime {:files (adder-package-files)}))))
              (testing "package-test"
                       (is (= {:package "math.adder"
                               :passed true
                               :summary {:test 1 :pass 1 :fail 0 :error 0}
                               :output ""}
                              (sut/package-test! runtime {:package "math.adder"}))))
              (testing "package-load"
                       (is (= {:package "math.adder"
                               :loaded true
                               :exports ["adder"]}
                              (sut/package-load! runtime {:package "math.adder"}))))
              (testing "tool-call"
                       (is (= 7
                              (sut/tool-call runtime {:tool-name "adder"
                                                      :arguments {:a 3 :b 4}}))))
              (testing "search and read"
                       (is (= ["math.adder"]
                              (mapv :package (:packages (sut/package-search runtime "adder")))))
                       (let [package-read (sut/package-read runtime {:package "math.adder"})]
                            (is (= {:package "math.adder"
                                    :version "0.1.0"
                                    :description "Adder package"
                                    :status :loaded
                                    :exports ["adder"]
                                    :files ["package.edn" "src/grass/testpkg/adder.clj" "test/grass/testpkg/adder_test.clj"]}
                                   (dissoc package-read :last-test)))
                            (is (= {:summary {:test 1 :pass 1 :fail 0 :error 0}
                                    :output ""}
                                   (update (:last-test package-read) :summary #(dissoc % :type))))))))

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

(deftest loaded-tools-can-call-other-loaded-tools
         (let [runtime (temp-runtime)
               files {"package.edn"
                      (pr-str {:name "math.combo"
                               :version "0.1.0"
                               :description "Nested tool package"
                               :entry {:ns 'grass.testpkg.combo
                                       :files ["src/grass/testpkg/combo.clj"]}
                               :tests {:namespaces []
                                       :files []}
                               :exports [{:tool-name "adder"
                                          :var 'grass.testpkg.combo/adder-tool
                                          :description "Add"
                                          :input-schema {:type "object"}}
                                         {:tool-name "double-add"
                                          :var 'grass.testpkg.combo/double-add-tool
                                          :description "Double add"
                                          :input-schema {:type "object"}}]})
                      "src/grass/testpkg/combo.clj"
                      "(ns grass.testpkg.combo)\n\n(defn adder-tool [ctx {:keys [a b]}]\n  (+ a b))\n\n(defn double-add-tool [ctx {:keys [a b]}]\n  (* 2 ((:call-tool ctx) \"adder\" {:a a :b b})))\n"}]
              (sut/package-create! runtime {:files files})
              (sut/package-test! runtime {:package "math.combo"})
              (sut/package-load! runtime {:package "math.combo"})
              (is (= 14
                     (sut/tool-call runtime {:tool-name "double-add"
                                             :arguments {:a 3 :b 4}})))))
