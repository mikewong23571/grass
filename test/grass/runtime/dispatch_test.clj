(ns grass.runtime.dispatch-test
    (:require [clojure.test :refer [deftest is]]
              [grass.runtime :as runtime]
              [grass.runtime.test-support :as support]))

(deftest package-load-preserves-export-resolution-root-cause
         (let [host-runtime (support/temp-runtime)
               files (support/package-files
                      {:package-name "broken.resolve"
                       :description "Broken export resolution package"
                       :entry-ns 'grass.testpkg.broken.resolve
                       :entry-file "src/grass/testpkg/broken/resolve.clj"
                       :entry-source "(ns grass.testpkg.broken.resolve)\n\n(defn placeholder-tool [ctx args]\n  :ok)\n"
                       :exports [{:type :tool
                                  :name "broken"
                                  :var 'grass.testpkg.broken.resolve/placeholder-tool
                                  :description "Broken tool"
                                  :input-schema {:type "object"}}]})
               real-requiring-resolve clojure.core/requiring-resolve]
              (runtime/package-create! host-runtime {:files files})
              (runtime/package-test! host-runtime {:package "broken.resolve"})
              (let [error (try
                           (with-redefs [clojure.core/requiring-resolve
                                         (fn [sym]
                                             (if (= 'grass.testpkg.broken.resolve/placeholder-tool sym)
                                                 (throw (ex-info "resolve exploded" {:kind :test/resolve-exploded}))
                                                 (real-requiring-resolve sym)))]
                                        (runtime/package-load! host-runtime {:package "broken.resolve"}))
                           nil
                           (catch clojure.lang.ExceptionInfo error
                                  error))]
                   (is (= :grass/export-resolve-failed (:kind (ex-data error))))
                   (is (= "broken.resolve" (:package (ex-data error))))
                   (is (= 'grass.testpkg.broken.resolve/placeholder-tool
                          (:export-var (ex-data error))))
                   (is (= "resolve exploded" (:cause-message (ex-data error))))
                   (is (= {:type :tool
                           :name "broken"
                           :var 'grass.testpkg.broken.resolve/placeholder-tool
                           :description "Broken tool"
                           :input-schema {:type "object"}}
                          (:export (ex-data error))))
                   (is (= :test/resolve-exploded
                          (:kind (ex-data (.getCause error))))))))

(deftest tool-call-preserves-dispatch-resolution-root-cause
         (let [host-runtime (support/temp-runtime)
               real-requiring-resolve clojure.core/requiring-resolve]
              (runtime/package-create! host-runtime {:files (support/adder-package-files)})
              (runtime/package-test! host-runtime {:package "math.adder"})
              (runtime/package-load! host-runtime {:package "math.adder"})
              (let [error (try
                           (with-redefs [clojure.core/requiring-resolve
                                         (fn [sym]
                                             (if (= 'grass.testpkg.adder/adder-tool sym)
                                                 (throw (ex-info "dispatch resolve exploded" {:kind :test/dispatch-resolve-exploded}))
                                                 (real-requiring-resolve sym)))]
                                        (runtime/tool-call host-runtime
                                                           {:tool-id "math.adder/adder"
                                                            :arguments {:a 3 :b 4}}))
                           nil
                           (catch clojure.lang.ExceptionInfo error
                                  error))]
                   (is (= :grass/tool-resolve-failed (:kind (ex-data error))))
                   (is (= "math.adder" (:package (ex-data error))))
                   (is (= "math.adder/adder" (:tool-id (ex-data error))))
                   (is (= "adder" (:tool-name (ex-data error))))
                   (is (= 'grass.testpkg.adder/adder-tool
                          (:tool-var (ex-data error))))
                   (is (= "dispatch resolve exploded" (:cause-message (ex-data error))))
                   (is (= :test/dispatch-resolve-exploded
                          (:kind (ex-data (.getCause error))))))))
