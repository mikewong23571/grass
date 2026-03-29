(ns grass.runtime.package-store
    (:require [clojure.java.io :as io]))

(defn workspace-dir
      [runtime]
      (io/file (:workspace-dir runtime)))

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

(defn package-dir-exists?
      [runtime package-name version]
      (.exists (package-dir runtime package-name version)))

(defn read-package-files
      [runtime package-name version]
      (let [root (package-dir runtime package-name version)]
           (when-not (.exists root)
                     (throw (ex-info "Package directory does not exist"
                                     {:kind :grass/package-store-missing
                                      :package package-name
                                      :version version
                                      :path (.getAbsolutePath root)})))
           (->> (file-seq root)
                (filter #(.isFile %))
                (map (fn [file]
                         [(.replace (.toString (.relativize (.toPath root) (.toPath file)))
                                    java.io.File/separator
                                    "/")
                          (slurp file)]))
                (into {}))))
