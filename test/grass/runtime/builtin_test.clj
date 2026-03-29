(ns grass.runtime.builtin-test
    (:require [clojure.test :refer [deftest is]]
              [grass.core :as core]
              [grass.runtime :as runtime]))

(deftest create-runtime-fails-fast-when-a-builtin-export-cannot-resolve
         (let [workspace-dir (.toString
                              (java.nio.file.Files/createTempDirectory
                               "grass-builtin-test"
                               (make-array java.nio.file.attribute.FileAttribute 0)))
               broken-tool-export (assoc (first core/tool-exports)
                                         :var 'grass.core/missing-builtin-tool)
               error (try
                      (with-redefs [core/tool-exports (assoc (vec core/tool-exports) 0 broken-tool-export)]
                                   (runtime/create-runtime {:workspace-dir workspace-dir}))
                      nil
                      (catch clojure.lang.ExceptionInfo error
                             error))]
              (is (= :grass/invalid-builtin-export (:kind (ex-data error))))
              (is (= :resolve-failed (:reason (ex-data error))))
              (is (= 'grass.core/missing-builtin-tool
                     (:export-var (ex-data error))))
              (is (= "switch-preset"
                     (:name (:export (ex-data error)))))))

(deftest create-runtime-rejects-foreign-namespace-builtin-before-resolve
         (let [workspace-dir (.toString
                              (java.nio.file.Files/createTempDirectory
                               "grass-builtin-foreign-test"
                               (make-array java.nio.file.attribute.FileAttribute 0)))
               touched (atom nil)
               foreign-lens-export (assoc (first core/lens-exports)
                                          :var 'grass.other/not-allowed)
               error (try
                      (with-redefs [core/lens-exports (assoc (vec core/lens-exports) 0 foreign-lens-export)
                                    clojure.core/requiring-resolve (fn [sym]
                                                                       (reset! touched sym)
                                                                       (throw (ex-info "should not resolve" {:kind :test/unexpected-resolve})))]
                                   (runtime/create-runtime {:workspace-dir workspace-dir}))
                      nil
                      (catch clojure.lang.ExceptionInfo error
                             error))]
              (is (= :grass/invalid-builtin-export (:kind (ex-data error))))
              (is (= :foreign-namespace (:reason (ex-data error))))
              (is (nil? @touched))))
