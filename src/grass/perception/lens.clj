(ns grass.perception.lens)

(defn- resolve-lens-var
       [lens-entry]
       (let [var-sym (:lens/var lens-entry)
             ns-sym (symbol (namespace var-sym))
             local-sym (symbol (name var-sym))
             nspace (find-ns ns-sym)
             resolved (when nspace (ns-resolve nspace local-sym))]
            (when-not resolved
                      (throw (ex-info (str "Unable to resolve lens var " var-sym)
                                      {:kind :grass/unresolved-lens-var
                                       :lens (:lens/name lens-entry)
                                       :lens-var var-sym})))
            resolved))

(defn- supported-arities
       [resolved-var]
       (->> (:arglists (meta resolved-var))
            (map count)
            set))

(defn- invoke-lens
       [resolved-var snapshot]
       (let [lens-fn (var-get resolved-var)
             arities (supported-arities resolved-var)]
            (cond
             (contains? arities 1)
             (lens-fn snapshot)

             (contains? arities 2)
             (lens-fn nil snapshot)

             :else
             (throw (ex-info "Lens must accept 1 or 2 arguments"
                             {:kind :grass/invalid-lens-signature
                              :lens-var (symbol (str (ns-name (:ns (meta resolved-var))))
                                                (str (:name (meta resolved-var))))
                              :arglists (:arglists (meta resolved-var))})))))

(defn resolve-lens-entries
      [snapshot preset]
      (mapv (fn [lens-name]
                (let [registry-key (name lens-name)]
                     (or (get-in snapshot [:lens-registry registry-key])
                         (throw (ex-info (str "Preset references unknown lens: " lens-name)
                                         {:kind :grass/unknown-lens
                                          :preset (:id preset)
                                          :lens lens-name})))))
            (:lenses preset)))

(defn render-lens-fragments
      [snapshot lens-entries]
      (mapv (fn [lens-entry]
                {:name (:lens/name lens-entry)
                 :text (str (invoke-lens (resolve-lens-var lens-entry) snapshot))})
            lens-entries))
