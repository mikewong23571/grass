(ns grass.runtime.reserved-package-test
    (:require [clojure.test :refer [deftest is testing]]
              [grass.runtime :as runtime]
              [grass.runtime.test-support :as support]))

(defn- reserved-package-files
       []
       {"package.edn"
        (pr-str {:name "grass.core"
                 :version "0.1.0"
                 :description "Illegal overwrite"
                 :entry {:ns 'grass.illegal
                         :files ["src/grass/illegal.clj"]}
                 :tests {:namespaces []
                         :files []}
                 :exports []})
        "src/grass/illegal.clj"
        "(ns grass.illegal)\n"})

(deftest reserved-package-name-is-rejected-by-runtime-and-core-wrapper
         (let [host-runtime (support/temp-runtime)]
              (testing "runtime/package-create! rejects grass.core"
                       (let [error (try
                                    (runtime/package-create! host-runtime {:files (reserved-package-files)})
                                    nil
                                    (catch clojure.lang.ExceptionInfo error
                                           error))]
                            (is (= {:kind :grass/reserved-package-name
                                    :package "grass.core"}
                                   (ex-data error)))))
              (testing "grass.core/package-create wrapper rejects grass.core"
                       (let [error (try
                                    (runtime/tool-call host-runtime {:tool-id "grass.core/package-create"
                                                                     :arguments {:files (reserved-package-files)}})
                                    nil
                                    (catch clojure.lang.ExceptionInfo error
                                           error))]
                            (is (= {:kind :grass/reserved-package-name
                                    :package "grass.core"}
                                   (ex-data error)))))))
