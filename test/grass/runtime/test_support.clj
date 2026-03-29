(ns grass.runtime.test-support
    (:require [grass.runtime :as runtime]))

(defn temp-runtime
      ([] (temp-runtime {}))
      ([opts]
       (runtime/create-runtime
        (merge {:workspace-dir (.toString
                                (java.nio.file.Files/createTempDirectory
                                 "grass-runtime-test"
                                 (make-array java.nio.file.attribute.FileAttribute 0)))}
               opts))))

(defn package-files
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

(defn adder-package-files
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
