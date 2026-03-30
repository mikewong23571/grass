(ns grass.runtime.lifecycle.api
    (:require [grass.runtime.lifecycle.contracts :as contracts]))

(defn- call-tool-fn
       [runtime session]
       (fn [tool-ref arguments]
           ((requiring-resolve 'grass.runtime/tool-call)
            runtime
            {:tool-id (when (and (string? tool-ref) (re-find #"/" tool-ref)) tool-ref)
             :tool-name (when (and (string? tool-ref) (not (re-find #"/" tool-ref))) tool-ref)
             :arguments arguments
             :session session})))

(defn build-tool-api
      [runtime session]
      (contracts/assert-runtime-handle! runtime)
      {:runtime (contracts/runtime-view runtime)
       :session session
       :call-tool (call-tool-fn runtime session)
       :package-create #((requiring-resolve 'grass.runtime/package-create!) runtime %)
       :package-test #((requiring-resolve 'grass.runtime/package-test!) runtime %)
       :package-load #((requiring-resolve 'grass.runtime/package-load!) runtime %)
       :package-read #((requiring-resolve 'grass.runtime/package-read) runtime %)
       :package-search #((requiring-resolve 'grass.runtime/package-search) runtime (:query %))
       :switch-preset #((requiring-resolve 'grass.runtime/switch-preset!) runtime %)
       :runtime-inspect #((requiring-resolve 'grass.runtime/runtime-inspect) runtime %)
       :notify #((requiring-resolve 'grass.runtime/notify!) runtime %)
       :mark-notification #((requiring-resolve 'grass.runtime/mark-notification!) runtime %)})

(defn build-hook-api
      [runtime session hook-point]
      (contracts/assert-runtime-handle! runtime)
      {:runtime (contracts/runtime-view runtime)
       :session session
       :hook-point hook-point
       :runtime-inspect #((requiring-resolve 'grass.runtime/runtime-inspect) runtime (or % {}))
       :notify #((requiring-resolve 'grass.runtime/notify!) runtime %)})
