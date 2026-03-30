(ns grass.runtime.lifecycle.contracts)

(defn- contract-error
       [kind path expected value]
       (throw (ex-info (str "Contract violation at " path ", expected " expected)
                       {:kind kind
                        :path path
                        :expected expected
                        :value value})))

(defn- assert-predicate!
       [kind path expected pred value]
       (when-not (pred value)
                 (contract-error kind path expected value))
       value)

(defn- require-key!
       [kind m path]
       (let [sentinel ::missing
             value (get-in m path sentinel)]
            (when (= sentinel value)
                  (contract-error kind path "present" sentinel))
            value))

(defn- derefable?
       [value]
       (instance? clojure.lang.IDeref value))

(defn- ifn-or-nil?
       [value]
       (or (nil? value)
           (ifn? value)))

(defn- string-or-nil?
       [value]
       (or (nil? value)
           (string? value)))

(defn- integer-or-nil?
       [value]
       (or (nil? value)
           (integer? value)))

(defn- assert-heartbeat-state!
       [heartbeat]
       (assert-predicate! :grass/invalid-runtime-state [:heartbeat] "map" map? heartbeat)
       (doseq [[path expected pred] [[[:heartbeat :status] "keyword" keyword?]
                                     [[:heartbeat :interval-ms] "integer or nil" integer-or-nil?]
                                     [[:heartbeat :last-started-at] "string or nil" string-or-nil?]
                                     [[:heartbeat :last-finished-at] "string or nil" string-or-nil?]
                                     [[:heartbeat :next-run-at] "string or nil" string-or-nil?]
                                     [[:heartbeat :failure-count] "integer" integer?]
                                     [[:heartbeat :last-error] "string or nil" string-or-nil?]]]
              (assert-predicate! :grass/invalid-runtime-state
                                 path
                                 expected
                                 pred
                                 (require-key! :grass/invalid-runtime-state heartbeat (rest path))))
       heartbeat)

(defn assert-runtime-state!
      [state]
      (assert-predicate! :grass/invalid-runtime-state [] "map" map? state)
      (doseq [[path expected pred] [[[:runtime/id] "string" string?]
                                    [[:runtime/workspace-dir] "string" string?]
                                    [[:packages] "map" map?]
                                    [[:tool-registry] "map" map?]
                                    [[:tool-short-name-index] "map" map?]
                                    [[:lens-registry] "map" map?]
                                    [[:hook-point-registry] "map" map?]
                                    [[:hook-handler-registry] "map" map?]
                                    [[:event-seq] "integer" integer?]
                                    [[:events] "vector" vector?]
                                    [[:preset] "keyword" keyword?]
                                    [[:preset-registry] "map" map?]
                                    [[:notifications] "vector" vector?]
                                    [[:policies] "vector" vector?]
                                    [[:outbox] "vector" vector?]]]
             (assert-predicate! :grass/invalid-runtime-state
                                path
                                expected
                                pred
                                (require-key! :grass/invalid-runtime-state state path)))
      (assert-heartbeat-state! (require-key! :grass/invalid-runtime-state state [:heartbeat]))
      state)

(defn assert-runtime-handle!
      [runtime]
      (assert-predicate! :grass/invalid-runtime-handle [] "map" map? runtime)
      (assert-predicate! :grass/invalid-runtime-handle
                         [:workspace-dir]
                         "string"
                         string?
                         (require-key! :grass/invalid-runtime-handle runtime [:workspace-dir]))
      (let [state-ref (require-key! :grass/invalid-runtime-handle runtime [:state])
            scheduler-ref (require-key! :grass/invalid-runtime-handle runtime [:scheduler])
            persist! (require-key! :grass/invalid-runtime-handle runtime [:persist!])
            notification-sink (get runtime :notification-sink)]
           (assert-predicate! :grass/invalid-runtime-handle
                              [:state]
                              "IDeref"
                              derefable?
                              state-ref)
           (assert-predicate! :grass/invalid-runtime-handle
                              [:state]
                              "map when dereferenced"
                              map?
                              @state-ref)
           (assert-predicate! :grass/invalid-runtime-handle
                              [:scheduler]
                              "IDeref"
                              derefable?
                              scheduler-ref)
           (assert-predicate! :grass/invalid-runtime-handle
                              [:persist!]
                              "function"
                              ifn?
                              persist!)
           (assert-predicate! :grass/invalid-runtime-handle
                              [:notification-sink]
                              "function or nil"
                              ifn-or-nil?
                              notification-sink))
      runtime)

(defn runtime-view
      [runtime]
      (let [validated-runtime (assert-runtime-handle! runtime)
            snapshot (assert-runtime-state! @(:state validated-runtime))]
           {:runtime/id (:runtime/id snapshot)
            :runtime/workspace-dir (:runtime/workspace-dir snapshot)
            :preset (:preset snapshot)}))
