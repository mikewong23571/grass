(ns grass.runtime.dependency-test
    (:require [clojure.test :refer [deftest is]]
              [grass.runtime :as runtime]
              [grass.runtime.test-support :as support]))

(deftest package-load-requires-declared-runtime-dependencies-to-be-loaded
         (let [host-runtime (support/temp-runtime)
               files (support/package-files
                      {:package-name "math.dependent"
                       :description "Dependent package"
                       :entry-ns 'grass.testpkg.dependent
                       :entry-file "src/grass/testpkg/dependent.clj"
                       :entry-source "(ns grass.testpkg.dependent)\n\n(defn dependent-tool [ctx {:keys [value]}]\n  value)\n"
                       :dependencies ["math.provider"]
                       :exports [{:type :tool
                                  :name "dependent"
                                  :var 'grass.testpkg.dependent/dependent-tool
                                  :description "Dependent"
                                  :input-schema {:type "object"}}]})]
              (runtime/package-create! host-runtime {:files files})
              (runtime/package-test! host-runtime {:package "math.dependent"})
              (let [error (try
                           (runtime/package-load! host-runtime {:package "math.dependent"})
                           nil
                           (catch clojure.lang.ExceptionInfo error
                                  error))]
                   (is (= {:kind :grass/package-dependencies-not-loaded
                           :package "math.dependent"
                           :missing [{:package "math.provider"
                                      :status nil}]}
                          (ex-data error))))))

(deftest package-load-rejects-undeclared-cross-package-runtime-dependencies
         (let [host-runtime (support/temp-runtime)
               provider-files (support/package-files
                               {:package-name "math.provider"
                                :description "Provider package"
                                :entry-ns 'grass.testpkg.provider
                                :entry-file "src/grass/testpkg/provider.clj"
                                :entry-source "(ns grass.testpkg.provider)\n\n(defn provider-tool [ctx {:keys [value]}]\n  (str \"provided:\" value))\n"
                                :exports [{:type :tool
                                           :name "provider"
                                           :var 'grass.testpkg.provider/provider-tool
                                           :description "Provider"
                                           :input-schema {:type "object"}}]})
               consumer-files (support/package-files
                               {:package-name "math.consumer"
                                :description "Consumer package"
                                :entry-ns 'grass.testpkg.consumer
                                :entry-file "src/grass/testpkg/consumer.clj"
                                :entry-source "(ns grass.testpkg.consumer\n  (:require [grass.testpkg.provider :as provider]))\n\n(defn consumer-tool [ctx {:keys [value]}]\n  (provider/provider-tool ctx {:value value}))\n"
                                :exports [{:type :tool
                                           :name "consumer"
                                           :var 'grass.testpkg.consumer/consumer-tool
                                           :description "Consumer"
                                           :input-schema {:type "object"}}]})]
              (runtime/package-create! host-runtime {:files provider-files})
              (runtime/package-test! host-runtime {:package "math.provider"})
              (runtime/package-load! host-runtime {:package "math.provider"})
              (runtime/package-create! host-runtime {:files consumer-files})
              (runtime/package-test! host-runtime {:package "math.consumer"})
              (let [error (try
                           (runtime/package-load! host-runtime {:package "math.consumer"})
                           nil
                           (catch clojure.lang.ExceptionInfo error
                                  error))]
                   (is (= {:kind :grass/undeclared-package-dependencies
                           :package "math.consumer"
                           :undeclared ["math.provider"]
                           :declared []}
                          (ex-data error))))))
