(ns grass.runtime.package-store
    (:require [clojure.java.io :as io]))

(defn package-dir
      [runtime package-name version]
      (io/file (:workspace-dir runtime) "packages" package-name version))

(defn- ensure-parent-dir!
       [file]
       (let [parent (.getParentFile file)]
            (when parent
                  (.mkdirs parent))))

(defn write-package-files!
      [runtime package-name version files]
      (doseq [[path content] files]
             (let [target (io/file (package-dir runtime package-name version) path)]
                  (ensure-parent-dir! target)
                  (spit target content))))

(defn package-file
      [runtime package-name version relative-path]
      (io/file (package-dir runtime package-name version) relative-path))
