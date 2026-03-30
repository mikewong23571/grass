(ns grass.runtime.dispatch-test
    (:require [clojure.test :refer [deftest is]]
              [grass.runtime :as runtime]
              [grass.runtime.lifecycle.api :as api]
              [grass.runtime.state :as state]
              [grass.runtime.test-support :as support]))

(deftest tool-callbacks-receive-only-the-supported-tool-api
         (let [host-runtime (support/temp-runtime)
               files (support/package-files
                      {:package-name "tool.ctx"
                       :description "Tool callback API inspector"
                       :entry-ns 'grass.testpkg.tool.ctx
                       :entry-file "src/grass/testpkg/tool/ctx.clj"
                       :entry-source "(ns grass.testpkg.tool.ctx)\n\n(defn inspect-tool [ctx _]\n  {:ctx-keys (->> (keys ctx) (sort-by str) vec)\n   :runtime (:runtime ctx)\n   :runtime-keys (->> (keys (:runtime ctx)) (sort-by str) vec)\n   :has-enqueue-notification (contains? ctx :enqueue-notification)\n   :runtime-has-state (contains? (:runtime ctx) :state)\n   :runtime-has-scheduler (contains? (:runtime ctx) :scheduler)\n   :runtime-has-persist (contains? (:runtime ctx) :persist!)})\n"
                       :exports [{:type :tool
                                  :name "inspect"
                                  :var 'grass.testpkg.tool.ctx/inspect-tool
                                  :description "Inspect tool callback API"
                                  :input-schema {:type "object"}}]})]
              (runtime/package-create! host-runtime {:files files})
              (runtime/package-test! host-runtime {:package "tool.ctx"})
              (runtime/package-load! host-runtime {:package "tool.ctx"})
              (let [snapshot (runtime/runtime-snapshot host-runtime)
                    result (runtime/tool-call host-runtime {:tool-id "tool.ctx/inspect"
                                                            :arguments {}})]
                   (is (= [:call-tool
                           :mark-notification
                           :notify
                           :package-create
                           :package-load
                           :package-read
                           :package-search
                           :package-test
                           :runtime
                           :runtime-inspect
                           :session
                           :switch-preset]
                          (:ctx-keys result)))
                   (is (= {:runtime/id (:runtime/id snapshot)
                           :runtime/workspace-dir (:workspace-dir host-runtime)
                           :preset (:preset snapshot)}
                          (:runtime result)))
                   (is (= [:preset :runtime/id :runtime/workspace-dir]
                          (:runtime-keys result)))
                   (is (false? (:has-enqueue-notification result)))
                   (is (false? (:runtime-has-state result)))
                   (is (false? (:runtime-has-scheduler result)))
                   (is (false? (:runtime-has-persist result))))))

(deftest tool-api-rejects-malformed-runtime-state-at-the-callback-boundary
         (let [error (try
                      (api/build-tool-api {:workspace-dir "/tmp/grass-runtime-test"
                                           :state (atom {:runtime/id 42})
                                           :scheduler (atom nil)
                                           :persist! (fn [] nil)}
                                          nil)
                      nil
                      (catch clojure.lang.ExceptionInfo error
                             error))]
              (is (= :grass/invalid-runtime-state (:kind (ex-data error))))
              (is (= [:runtime/id] (:path (ex-data error))))))

(deftest runtime-state-updates-reject-malformed-core-shapes
         (let [host-runtime (support/temp-runtime)
               error (try
                      (state/update-runtime! host-runtime assoc :packages [])
                      nil
                      (catch clojure.lang.ExceptionInfo error
                             error))]
              (is (= :grass/invalid-runtime-state (:kind (ex-data error))))
              (is (= [:packages] (:path (ex-data error))))
              (is (map? (:packages (runtime/runtime-snapshot host-runtime))))))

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
                   (is (= {:boundary :dispatch/tool-resolve
                           :class "clojure.lang.ExceptionInfo"
                           :message "dispatch resolve exploded"
                           :data {:kind :test/dispatch-resolve-exploded}}
                          (:failure (ex-data error))))
                   (is (= :test/dispatch-resolve-exploded
                          (:kind (ex-data (.getCause error))))))))
