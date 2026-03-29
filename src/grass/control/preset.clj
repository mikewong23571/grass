(ns grass.control.preset
    (:require [grass.runtime.lifecycle.hooks :as hooks]
              [grass.runtime.state :as state]))

(def ^:private default-preset-key :home)

(defn default-presets
      []
      {:home {:id :home
              :description "Default standby preset"
              :lenses [:notifications
                       :runtime-health
                       :recent-activity]
              :tools ["grass.core/tool-call"
                      "grass.core/notification-mark"
                      "grass.core/package-search"
                      "grass.core/runtime-inspect"
                      "grass.core/switch-preset"]}
       :coding {:id :coding
                :description "Build and maintain packages"
                :lenses [:notifications
                         :package-index
                         :focus-package
                         :test-results]
                :tools ["grass.core/package-create"
                        "grass.core/package-test"
                        "grass.core/package-load"
                        "grass.core/package-read"
                        "grass.core/package-search"
                        "grass.core/tool-call"
                        "grass.core/notification-mark"
                        "grass.core/runtime-inspect"
                        "grass.core/switch-preset"
                        "grass.core/notify"]}
       :research {:id :research
                  :description "Research and synthesize information"
                  :lenses [:notifications
                           :task-context
                           :findings]
                  :tools ["grass.core/tool-call"
                          "grass.core/notification-mark"
                          "grass.core/runtime-inspect"
                          "grass.core/switch-preset"
                          "grass.core/notify"]}
       :planning {:id :planning
                  :description "Plan and sequence next steps"
                  :lenses [:notifications
                           :runtime-overview
                           :pending-tasks]
                  :tools ["grass.core/tool-call"
                          "grass.core/notification-mark"
                          "grass.core/runtime-inspect"
                          "grass.core/switch-preset"
                          "grass.core/notify"]}})

(defn default-preset-id
      []
      default-preset-key)

(defn resolve-preset
      [snapshot preset-id]
      (or (get (:preset-registry snapshot) preset-id)
          (throw (ex-info (str "Unknown preset: " preset-id)
                          {:kind :grass/unknown-preset
                           :preset preset-id
                           :known-presets (sort (keys (:preset-registry snapshot)))}))))

(defn switch-preset!
      [runtime preset-id]
      (let [snapshot (state/runtime-snapshot runtime)
            preset (resolve-preset snapshot preset-id)
            previous-preset (:preset snapshot)
            switched-at (state/now)]
           (swap! (:state runtime)
                  assoc
                  :preset (:id preset))
           (state/append-event! runtime
                                :preset-switched
                                {:preset (:id preset)})
           (hooks/run-hooks! runtime
                             {:hook-point :preset-switched
                              :payload {:from previous-preset
                                        :to (:id preset)
                                        :switched-at switched-at}})
           {:preset (:id preset)
            :switched true}))
