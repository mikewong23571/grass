(ns grass.core
    (:require [clojure.string :as str]))

(defn- bullet-lines
       [items]
       (if (seq items)
           (str/join "\n" (map #(str "- " %) items))
           "- none"))

(defn- summarize-event
       [event]
       (str (name (:event/type event))
            " "
            (pr-str (:event/payload event))))

(defn- summarize-package
       [package-state]
       (str (:package/name package-state)
            " status="
            (name (:package/status package-state))
            " version="
            (:package/version package-state)))

(defn- summarize-notification
       [notification]
       (str (:notification/id notification)
            " "
            (name (:notification/status notification))
            " "
            (name (:notification/type notification))
            " "
            (:notification/source notification)
            ": "
            (:notification/content notification)))

(defn notifications-lens
      [snapshot]
      (let [unread (->> (:notifications snapshot)
                        (filter #(= :unread (:notification/status %)))
                        (map summarize-notification)
                        vec)]
           (str "[notifications]\n"
                (bullet-lines unread))))

(defn runtime-health-lens
      [snapshot]
      (let [packages (vals (:packages snapshot))
            loaded (count (filter #(= :loaded (:package/status %)) packages))
            tested (count (filter #(= :tested (:package/status %)) packages))
            failed (count (filter #(= :test-failed (:package/status %)) packages))]
           (str "[runtime-health]\n"
                "- packages: " (count packages) "\n"
                "- loaded: " loaded "\n"
                "- tested: " tested "\n"
                "- test-failed: " failed "\n"
                "- events: " (count (:events snapshot)))))

(defn recent-activity-lens
      [snapshot]
      (let [events (->> (:events snapshot)
                        (take-last 5)
                        (map summarize-event)
                        vec)]
           (str "[recent-activity]\n"
                (bullet-lines events))))

(defn package-index-lens
      [snapshot]
      (let [packages (->> (:packages snapshot)
                          vals
                          (sort-by :package/name)
                          (map summarize-package)
                          vec)]
           (str "[package-index]\n"
                (bullet-lines packages))))

(defn focus-package-lens
      [snapshot]
      (if-let [package-name (:current-package snapshot)]
              (let [package-state (get-in snapshot [:packages package-name])]
                   (str "[focus-package]\n"
                        "- current-package: " package-name "\n"
                        "- status: " (name (:package/status package-state)) "\n"
                        "- exports: "
                        (count (get-in package-state [:package/manifest :exports]))))
              "[focus-package]\n- current-package: none"))

(defn test-results-lens
      [snapshot]
      (let [results (->> (:packages snapshot)
                         vals
                         (keep (fn [package-state]
                                   (when-let [last-test (:package/last-test package-state)]
                                             (str (:package/name package-state)
                                                  " last-test: "
                                                  (if (:passed last-test) "passed" "failed")
                                                  " "
                                                  (pr-str (:summary last-test))))))
                         vec)]
           (str "[test-results]\n"
                (bullet-lines results))))

(defn runtime-overview-lens
      [snapshot]
      (str "[runtime-overview]\n"
           "- preset: " (name (:preset snapshot)) "\n"
           "- current-package: " (or (:current-package snapshot) "none") "\n"
           "- packages: " (count (:packages snapshot)) "\n"
           "- unread-notifications: "
           (count (filter #(= :unread (:notification/status %)) (:notifications snapshot))) "\n"
           "- outbox: " (count (:outbox snapshot))))

(defn pending-tasks-lens
      [snapshot]
      (let [tasks (->> (:notifications snapshot)
                       (filter #(= :unread (:notification/status %)))
                       (map (fn [notification]
                                (str (:notification/type notification)
                                     " "
                                     (:notification/content notification))))
                       vec)]
           (str "[pending-tasks]\n"
                (bullet-lines tasks))))

(defn task-context-lens
      [snapshot]
      (let [current-package (:current-package snapshot)
            latest-note (some->> (:notifications snapshot)
                                 last
                                 :notification/content)]
           (str "[task-context]\n"
                "- current-package: " (or current-package "none") "\n"
                "- latest-notification: " (or latest-note "none"))))

(defn findings-lens
      [snapshot]
      (let [findings (->> (:outbox snapshot)
                          (take-last 5)
                          (map (fn [entry]
                                   (str (:outbox/level entry) ": " (:outbox/message entry))))
                          vec)]
           (str "[findings]\n"
                (bullet-lines findings))))

(defn switch-preset-tool
      [ctx {:keys [preset]}]
      ((:switch-preset ctx) {:preset preset}))

(defn runtime-inspect-tool
      [ctx {:keys [path]}]
      ((:runtime-inspect ctx) {:path path}))

(defn notify-tool
      [ctx {:keys [message level metadata]}]
      ((:notify ctx) {:message message
                      :level level
                      :metadata metadata}))

(defn notification-mark-tool
      [ctx {:keys [notification status]}]
      ((:mark-notification ctx) {:notification notification
                                 :status status}))

(defn package-create-tool
      [ctx {:keys [files]}]
      ((:package-create ctx) {:files files}))

(defn package-test-tool
      [ctx {:keys [package]}]
      ((:package-test ctx) {:package package}))

(defn package-load-tool
      [ctx {:keys [package]}]
      ((:package-load ctx) {:package package}))

(defn package-read-tool
      [ctx {:keys [package]}]
      ((:package-read ctx) {:package package}))

(defn package-search-tool
      [ctx {:keys [query]}]
      ((:package-search ctx) {:query query}))

(defn tool-call-tool
      [ctx {:keys [tool-id tool-name arguments]}]
      ((:call-tool ctx)
       (or tool-id tool-name)
       (or arguments {})))

(def lens-exports
     [{:type :lens
       :name "notifications"
       :var 'grass.core/notifications-lens
       :description "Render unread notifications into a prompt fragment."}
      {:type :lens
       :name "runtime-health"
       :var 'grass.core/runtime-health-lens
       :description "Summarize runtime health and package counts."}
      {:type :lens
       :name "recent-activity"
       :var 'grass.core/recent-activity-lens
       :description "Show the most recent runtime events."}
      {:type :lens
       :name "package-index"
       :var 'grass.core/package-index-lens
       :description "List known packages and their statuses."}
      {:type :lens
       :name "focus-package"
       :var 'grass.core/focus-package-lens
       :description "Describe the current focused package."}
      {:type :lens
       :name "test-results"
       :var 'grass.core/test-results-lens
       :description "Summarize recent package test results."}
      {:type :lens
       :name "runtime-overview"
       :var 'grass.core/runtime-overview-lens
       :description "Summarize high-level runtime state."}
      {:type :lens
       :name "pending-tasks"
       :var 'grass.core/pending-tasks-lens
       :description "List pending tasks inferred from unread notifications."}
      {:type :lens
       :name "task-context"
       :var 'grass.core/task-context-lens
       :description "Render the current task context."}
      {:type :lens
       :name "findings"
       :var 'grass.core/findings-lens
       :description "Show recently emitted findings or outbound notes."}])

(def tool-exports
     [{:type :tool
       :name "switch-preset"
       :var 'grass.core/switch-preset-tool
       :description "Switch the runtime to another preset for the next heartbeat."
       :input-schema {:type "object"
                      :properties {:preset {:type "string"}}
                      :required ["preset"]
                      :additionalProperties false}}
      {:type :tool
       :name "runtime-inspect"
       :var 'grass.core/runtime-inspect-tool
       :description "Inspect a compact runtime summary or a nested path inside the runtime snapshot."
       :input-schema {:type "object"
                      :properties {:path {:description "Nil for whole snapshot, or a top-level key/vector path."}}
                      :additionalProperties false}}
      {:type :tool
       :name "notify"
       :var 'grass.core/notify-tool
       :description "Send a message to the human/operator via the runtime outbox."
       :input-schema {:type "object"
                      :properties {:message {:type "string"}
                                   :level {:type "string"}}
                      :required ["message"]
                      :additionalProperties true}}
      {:type :tool
       :name "notification-mark"
       :var 'grass.core/notification-mark-tool
       :description "Mark a notification as read, handled, or dismissed."
       :input-schema {:type "object"
                      :properties {:notification {:type "string"}
                                   :status {:type "string"
                                            :enum ["read" "handled" "dismissed"]}}
                      :required ["notification" "status"]
                      :additionalProperties false}}
      {:type :tool
       :name "package-create"
       :var 'grass.core/package-create-tool
       :description "Create or overwrite a package in the runtime workspace."
       :input-schema {:type "object"
                      :properties {:files {:type "object"
                                           :additionalProperties {:type "string"}}}
                      :required ["files"]
                      :additionalProperties false}}
      {:type :tool
       :name "package-test"
       :var 'grass.core/package-test-tool
       :description "Run tests for a package already stored in the runtime."
       :input-schema {:type "object"
                      :properties {:package {:type "string"}}
                      :required ["package"]
                      :additionalProperties false}}
      {:type :tool
       :name "package-load"
       :var 'grass.core/package-load-tool
       :description "Load a tested package and rebuild runtime registries."
       :input-schema {:type "object"
                      :properties {:package {:type "string"}}
                      :required ["package"]
                      :additionalProperties false}}
      {:type :tool
       :name "package-read"
       :var 'grass.core/package-read-tool
       :description "Read one package, including status, exports, tests, and files."
       :input-schema {:type "object"
                      :properties {:package {:type "string"}}
                      :required ["package"]
                      :additionalProperties false}}
      {:type :tool
       :name "package-search"
       :var 'grass.core/package-search-tool
       :description "Search runtime packages and exports."
       :input-schema {:type "object"
                      :properties {:query {:type "string"}}
                      :additionalProperties false}}
      {:type :tool
       :name "tool-call"
       :var 'grass.core/tool-call-tool
       :description "Call an exported runtime tool by fully-qualified tool-id."
       :input-schema {:type "object"
                      :properties {:tool-id {:type "string"}
                                   :tool-name {:type "string"}
                                   :arguments {:type "object"}}
                      :anyOf [{:required ["tool-id"]}
                              {:required ["tool-name"]}]
                      :additionalProperties false}}])
