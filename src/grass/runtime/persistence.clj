(ns grass.runtime.persistence
    (:require [clojure.edn :as edn]
              [clojure.java.io :as io]
              [grass.runtime.builtin :as builtin]
              [grass.runtime.lifecycle.restore :as restore]
              [grass.runtime.state :as state])
    (:import (java.nio.file AtomicMoveNotSupportedException Files StandardCopyOption StandardOpenOption)))

(def snapshot-format-version 2)

(defn snapshot-file
      [workspace-dir]
      (io/file workspace-dir "runtime.edn"))

(defn state-file
      [workspace-dir]
      (io/file workspace-dir "state.edn"))

(defn notifications-file
      [workspace-dir]
      (io/file workspace-dir "notifications.edn"))

(defn events-file
      [workspace-dir]
      (io/file workspace-dir "events.edn"))

(defn- ensure-parent-dir!
       [file]
       (when-let [parent (.getParentFile file)]
                 (.mkdirs parent)))

(defn- write-edn-file-atomically!
       [file value]
       (ensure-parent-dir! file)
       (let [target-path (.toPath file)
             temp-path (.toPath (io/file (.getParentFile file)
                                         (str "." (.getName file) ".tmp-" (random-uuid))))
             payload (.getBytes (pr-str value) "UTF-8")]
            (Files/write temp-path
                         payload
                         (into-array StandardOpenOption
                                     [StandardOpenOption/CREATE
                                      StandardOpenOption/TRUNCATE_EXISTING
                                      StandardOpenOption/WRITE]))
            (try
             (Files/move temp-path
                         target-path
                         (into-array StandardCopyOption
                                     [StandardCopyOption/ATOMIC_MOVE
                                      StandardCopyOption/REPLACE_EXISTING]))
             (catch AtomicMoveNotSupportedException _
                    (Files/move temp-path
                                target-path
                                (into-array StandardCopyOption
                                            [StandardCopyOption/REPLACE_EXISTING]))))))

(defn- read-edn-file
       [file default-value]
       (if (.exists file)
           (edn/read-string
            {:readers {}
             :default (fn [tag value]
                          (throw (ex-info (str "Unsupported tagged literal while reading persisted runtime state: " tag)
                                          {:kind :grass/invalid-persisted-edn-tag
                                           :file-path (.getAbsolutePath file)
                                           :tag tag
                                           :value value})))}
            (slurp file))
           default-value))

(defn load-runtime-data
      [workspace-dir]
      (let [snapshot-path (snapshot-file workspace-dir)
            state-path (state-file workspace-dir)]
           (cond
            (.exists snapshot-path)
            (let [snapshot (read-edn-file snapshot-path nil)]
                 {:state (:state snapshot)
                  :notifications (vec (:notifications snapshot))
                  :events (vec (:events snapshot))})

            (.exists state-path)
            {:state (read-edn-file state-path {})
             :notifications (read-edn-file (notifications-file workspace-dir) [])
             :events (read-edn-file (events-file workspace-dir) [])}

            :else nil)))

(defn- persistable-package-state
       [package-state]
       (-> package-state
           (select-keys [:package/name
                         :package/version
                         :package/description
                         :package/manifest
                         :package/declared-namespaces
                         :package/loaded-namespaces
                         :package/restore-failure
                         :package/status
                         :package/last-test
                         :package/created-at
                         :package/updated-at])
           (assoc :package/file-paths (->> (:package/files package-state)
                                           keys
                                           sort
                                           vec))))

(defn- persistable-runtime-state
       [snapshot]
       {:runtime/id (:runtime/id snapshot)
        :runtime/workspace-dir (:runtime/workspace-dir snapshot)
        :current-package (:current-package snapshot)
        :preset (:preset snapshot)
        :preset-registry (:preset-registry snapshot)
        :event-seq (:event-seq snapshot)
        :policies (vec (:policies snapshot))
        :outbox (vec (:outbox snapshot))
        :heartbeat (state/normalize-heartbeat-state (:heartbeat snapshot))
        :packages (into {}
                        (keep (fn [[package-name package-state]]
                                  (when-not (builtin/reserved-package-name? package-name)
                                            [package-name (persistable-package-state package-state)])))
                        (:packages snapshot))})

(defn- snapshot-payload
       [persisted-state notifications events]
       {:format-version snapshot-format-version
        :state persisted-state
        :notifications notifications
        :events events})

(defn save-runtime!
      [runtime]
      (let [snapshot (state/runtime-snapshot runtime)
            workspace-dir (:workspace-dir runtime)
            persisted-state (persistable-runtime-state snapshot)
            notifications (vec (:notifications snapshot))
            events (->> (:events snapshot)
                        (take-last state/recent-event-limit)
                        vec)]
           (write-edn-file-atomically! (snapshot-file workspace-dir)
                                       (snapshot-payload persisted-state notifications events))
           {:saved true
            :workspace-dir workspace-dir
            :packages (count (:packages persisted-state))
            :notifications (count notifications)
            :events (count events)}))

(defn restore-runtime-state
      [runtime blank-state persisted-data]
      (restore/restore-runtime-state runtime blank-state persisted-data))
