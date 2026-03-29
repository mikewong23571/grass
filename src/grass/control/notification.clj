(ns grass.control.notification
    (:require [grass.runtime.lifecycle.hooks :as hooks]
              [grass.runtime.state :as state]))

(def terminal-statuses
     #{:handled :dismissed})

(defn- notification-id
       []
       (str "n_" (random-uuid)))

(defn- coerce-status
       [status]
       (let [status (cond
                     (keyword? status) status
                     (string? status) (keyword status)
                     (nil? status) :unread
                     :else status)]
            (when-not (contains? #{:unread :read :handled :dismissed} status)
                      (throw (ex-info (str "Unsupported notification status: " status)
                                      {:kind :grass/invalid-notification-status
                                       :status status})))
            status))

(defn notification-status-terminal?
      [status]
      (contains? terminal-statuses (coerce-status status)))

(defn enqueue-notification!
      [runtime {:keys [type source content status metadata]
                :or {type :human-message
                     source "human"}}]
      (let [notification {:notification/id (notification-id)
                          :notification/type type
                          :notification/source source
                          :notification/content content
                          :notification/metadata metadata
                          :notification/ts (state/now)
                          :notification/status (coerce-status status)}]
           (swap! (:state runtime)
                  update :notifications conj notification)
           (state/append-event! runtime
                                :notification-enqueued
                                {:notification/id (:notification/id notification)
                                 :notification/type (:notification/type notification)
                                 :notification/source (:notification/source notification)})
           (hooks/run-hooks! runtime
                             {:hook-point :notification-arrive
                              :payload notification})
           notification))

(defn unread-notifications
      [snapshot]
      (->> (:notifications snapshot)
           (filter #(= :unread (:notification/status %)))
           vec))

(defn active-notifications
      [snapshot]
      (->> (:notifications snapshot)
           (remove #(notification-status-terminal? (:notification/status %)))
           vec))

(defn mark-notification!
      [runtime notification-id new-status]
      (let [new-status (coerce-status new-status)
            updated (atom nil)]
           (swap! (:state runtime)
                  update :notifications
                  (fn [notifications]
                      (mapv (fn [notification]
                                (if (= notification-id (:notification/id notification))
                                    (let [next-notification (assoc notification :notification/status new-status)]
                                         (reset! updated next-notification)
                                         next-notification)
                                    notification))
                            notifications)))
           (when-not @updated
                     (throw (ex-info (str "Unknown notification: " notification-id)
                                     {:kind :grass/unknown-notification
                                      :notification notification-id})))
           (state/append-event! runtime
                                :notification-marked
                                {:notification/id notification-id
                                 :notification/status new-status})
           @updated))

(defn emit-outbox!
      [runtime {:keys [message level metadata]
                :or {level :info}}]
      (let [outgoing {:outbox/id (str "out_" (random-uuid))
                      :outbox/message message
                      :outbox/level level
                      :outbox/metadata metadata
                      :outbox/ts (state/now)}]
           (swap! (:state runtime)
                  update :outbox conj outgoing)
           (state/persist-runtime! runtime)
           (when-let [notification-sink (:notification-sink runtime)]
                     (notification-sink outgoing))
           (state/append-event! runtime
                                :notification-sent
                                {:outbox/id (:outbox/id outgoing)
                                 :level level})
           outgoing))
