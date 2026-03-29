(ns grass.control.notification-test
    (:require [clojure.string :as str]
              [clojure.test :refer [deftest is]]
              [grass.control.notification :as notification]
              [grass.perception.prompt :as prompt]
              [grass.runtime :as runtime]
              [grass.runtime.test-support :as support]))

(defn- notifications-fragment
       [runtime]
       (->> (prompt/assemble-prompt-model runtime {:max-fragment-chars 4000})
            :lens-fragments
            (filter #(= "notifications" (:name %)))
            first
            :text))

(deftest notification-mark-tool-updates-status-and-removes-terminal-items-from-unread-lens
         (let [host-runtime (support/temp-runtime)
               notification-record (runtime/enqueue-notification! host-runtime {:content "Handle me"})
               before-fragment (notifications-fragment host-runtime)
               updated (runtime/tool-call host-runtime
                                          {:tool-id "grass.core/notification-mark"
                                           :arguments {:notification (:notification/id notification-record)
                                                       :status "handled"}})
               after-fragment (notifications-fragment host-runtime)
               event-types (->> (:events (runtime/runtime-snapshot host-runtime))
                                (take-last 3)
                                (mapv :event/type))]
              (is (str/includes? before-fragment (:notification/id notification-record)))
              (is (str/includes? before-fragment "unread"))
              (is (= :handled (:notification/status updated)))
              (is (not (str/includes? after-fragment (:notification/id notification-record))))
              (is (empty? (runtime/unread-notifications host-runtime)))
              (is (empty? (notification/active-notifications (runtime/runtime-snapshot host-runtime))))
              (is (= [:notification-enqueued :notification-marked :tool-called]
                     event-types))))

(deftest notification-mark-supports-read-without-removing-the-item-from-active-set
         (let [host-runtime (support/temp-runtime)
               notification-record (runtime/enqueue-notification! host-runtime {:content "Read me"})
               updated (runtime/mark-notification! host-runtime
                                                   {:notification (:notification/id notification-record)
                                                    :status "read"})]
              (is (= :read (:notification/status updated)))
              (is (empty? (runtime/unread-notifications host-runtime)))
              (is (= [(:notification/id notification-record)]
                     (mapv :notification/id
                           (notification/active-notifications (runtime/runtime-snapshot host-runtime)))))))
