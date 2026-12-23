(ns hyperphor.alzabo.schema
  (:require [clojure.spec.alpha :as s]
            [hyperphor.multitool.core :as u]
            [camel-snake-kebab.core :as csk]
            [clojure.string :as str]
            [clojure.set :as set]
            [clojure.walk :as walk]
            [clojure.edn :as edn]
            ))

;;; Note: :include keyword is processed out during read so not validated

(def numeric-primitives #{:long :float :number :bigint})
(def primitives (set/union
                 numeric-primitives
                 #{:string :boolean :instant :keyword}))

;;; A reference to an entity of unspecified kind (owl:Thing), for fields whose values are entities
;;; but whose range names no kind. Not a primitive: exports treat it as a reference. A schema may
;;; still define a kind of this name, which then takes precedence.
(def object-type :Object)

;;; Schema spec

(s/def ::type (s/or :key keyword?       ;TODO check that these are actual types (kinds or primitives)
                    :vec (s/coll-of ::type  :kind vector?) ;for heterogenous tuples
                    :map (s/keys :req-un [*])              ;for homogenous tuples
                    ))

(s/def ::cardinality #{:one :many})
(s/def ::doc string?)
(s/def ::examples (s/coll-of string?))

;;; Note: this insane rigamarole is so schema can actually detect undefined keys in a map. Should use it eslewhere.
(defmacro strict-keys [& {:keys [req req-un opt opt-un]}]
  (let [;; Extract the actual keyword names for validation
        req-key-names (when req (set req))
        opt-key-names (when opt (set opt))
        req-un-key-names (when req-un (set (map #(keyword (name %)) req-un)))
        opt-un-key-names (when opt-un (set (map #(keyword (name %)) opt-un)))
        
        ;; Combine all allowed keys
        all-keys (set/union (or req-key-names #{})
                           (or opt-key-names #{})
                           (or req-un-key-names #{})
                           (or opt-un-key-names #{}))
        
        ;; Required keys for validation
        required-keys (set/union (or req-key-names #{})
                                (or req-un-key-names #{}))]
    
    `(s/and
       (s/keys ~@(when req [:req req])
               ~@(when req-un [:req-un req-un])
               ~@(when opt [:opt opt])
               ~@(when opt-un [:opt-un opt-un]))
       ;; Only allow specified keys
       #(set/subset? (set (keys %)) ~all-keys)
       ;; Ensure all required keys are present
       ~@(when (seq required-keys)
           [`#(set/subset? ~required-keys (set (keys %)))]))))

(s/def ::label string?)
(s/def ::field (strict-keys :req-un []
                            :opt-un [::type ::cardinality ::required? ::unique? ::component?
                                     ::doc ::label ::examples
                                     ::index ::attribute
                                     ::min ::max]))


(s/def ::fields (s/map-of keyword? ::field))

(s/def ::extends (s/or :single keyword?
                       :multiple (s/coll-of keyword? :kind vector?)))

;;; Display icon for a kind, e.g. an emoji ("🎯"); consumers decide how to render it.
(s/def ::icon string?)

;;; Optional partition of a schema's kinds into named groups (e.g. the subslices of a large ontology).
;;; A kind says which group it is in with :group; the schema's :groups map gives each group's
;;; :label, :doc, :color and :section (a heading to file groups under). The HTML generator draws one
;;; graph per group while search and links span the whole schema.
(s/def ::group keyword?)
(s/def ::groups (s/map-of keyword? map?))
(s/def ::terms (s/map-of #{:kind :kinds} string?))

;;; Descriptive metadata beyond :doc, e.g. an ontology class's skos:scopeNote or rdfs:seeAlso. Keys are
;;; arbitrary keywords (importers use prefix/localName, e.g. :skos/scopeNote); a value is a string or a
;;; vector of strings. Rendered on the kind page and indexed for search, never interpreted.
(s/def ::annotation-value (s/or :one string? :many (s/coll-of string? :kind vector?)))
(s/def ::annotations (s/map-of keyword? ::annotation-value))

;;; Named instances of a kind, e.g. OWL named individuals. Each is a keyword or string naming it, or a map
;;; with :id and optionally :label, :doc and :values (property keyword -> value or vector of values; a
;;; keyword value naming another instance or kind is a reference to it).
;;; An instance is listed under its most specific kind only.
(s/def :hyperphor.alzabo.schema.instance/id (s/or :key keyword? :string string?))
(s/def :hyperphor.alzabo.schema.instance/label string?)
(s/def :hyperphor.alzabo.schema.instance/values (s/map-of keyword? any?))
(s/def ::instance (s/or :name (s/or :key keyword? :string string?)
                        :map (s/keys :req-un [:hyperphor.alzabo.schema.instance/id]
                                     :opt-un [::doc
                                              :hyperphor.alzabo.schema.instance/label
                                              :hyperphor.alzabo.schema.instance/values])))
(s/def ::instances (s/coll-of ::instance :kind sequential?))

;;; True for a placeholder kind: referenced (as a type, parent...) but not defined in this schema.
;;; The graph draws these distinctively.
(s/def ::undefined? boolean?)

;;; false keeps a kind out of the graph (it still has a page, and is listed and searchable).
(s/def ::graph? boolean?)

(s/def ::kind (s/keys :req-un [::fields]
                      :opt-un [::doc ::group
                               ::uri
                               ::reference?  ;TODO reference is too CANDEL-specific, replace with a kind-labels or tags or something
                               ::extends
                               ::icon
                               ::annotations
                               ::instances
                               ::undefined?
                               ::graph?]))
                      
(s/def ::kinds (s/map-of keyword? ::kind :conform-keys? true))

;;; Enum :values is a map of keywords (db/ident) to a doc string
(s/def ::values (s/map-of keyword? string?))

(s/def ::enum (s/keys :req-un [::values]
                      :opt-un [::doc]))

(s/def ::enums (s/map-of keyword? ::enum :conform-keys? true))

(s/def ::version string?)

(s/def ::uri (s/or :string string? :key keyword?))

;;; HTML/graph rendering options; presentation details of a schema rather
;;; than deployment config, so they live on the schema itself.
(s/def ::categories (s/map-of keyword? map?))
(s/def ::explanation coll?)
(s/def ::orientation #{:horizontal :vertical})
(s/def ::width number?)
(s/def ::height number?)
(s/def ::edge-labels? #{true false :minimal})
;;; Raw Graphviz attributes
(s/def ::graph-attrs (s/map-of keyword? any?))
(s/def ::node-attrs (s/map-of keyword? any?))
(s/def ::edge-attrs (s/map-of keyword? any?))
(s/def ::render (s/keys :opt-un [::orientation ::width ::height ::edge-labels?
                                 ::graph-attrs ::node-attrs ::edge-attrs]))

;;; Annotation properties (OWL's metadata-about-things: skos:scopeNote, a profiling count...) are not data fields,
;;; so they are kept apart from the kinds: {property-key {:doc :label :uri :range :domain [kind...] :declared?}}.
;;; Keys are those of kinds' :annotations and instances' :values (e.g. :skos/scopeNote). :declared? false marks a
;;; property that is used but that the source ontology does not declare. Exports ignore them.
(s/def :hyperphor.alzabo.schema.annotation-property/doc string?)
(s/def :hyperphor.alzabo.schema.annotation-property/label string?)
(s/def :hyperphor.alzabo.schema.annotation-property/uri string?)
(s/def :hyperphor.alzabo.schema.annotation-property/range keyword?)
(s/def :hyperphor.alzabo.schema.annotation-property/domain (s/coll-of keyword?))
(s/def :hyperphor.alzabo.schema.annotation-property/declared? boolean?)
(s/def ::annotation-property
  (s/keys :opt-un [:hyperphor.alzabo.schema.annotation-property/doc
                   :hyperphor.alzabo.schema.annotation-property/label
                   :hyperphor.alzabo.schema.annotation-property/uri
                   :hyperphor.alzabo.schema.annotation-property/range
                   :hyperphor.alzabo.schema.annotation-property/domain
                   :hyperphor.alzabo.schema.annotation-property/declared?]))
(s/def ::annotation-properties (s/map-of keyword? ::annotation-property))

(s/def ::schema (s/keys :req-un [::kinds]
                        :opt-un [::enums ::annotation-properties ::version ::title ::groups ::terms
                                 ::categories ::explanation ::render]))

;; Forward declaration for inheritance validation (defined later in file)
(declare validate-inheritance)

(defn validate-schema [schema]
  (if (s/valid? ::schema schema)
    (validate-inheritance schema)
    (if (nil? (s/explain-data ::schema schema)) ;TODO for some reason even when schema valid, s/valid? fails, but this woorks
      (validate-inheritance schema)
      (throw (ex-info "Schema invalid" {:explanation (s/explain-str ::schema schema)})))))

(defn clean-string
  [s]
  (u/strip-chars "()," s))

;;; Kebab, but handle some strings separately
(defn safe-kebab-case
  [s]
  (if (= \- (last s))
    s
    (csk/->kebab-case s)))

(defn reduce-old-candel-shit
  [s]
  (if-let [m (re-matches #"\:.*/(.*)" s)]
    (second m)
    s))

(defn clean-enum-value
  [v]
  (-> v
      name
      clean-string
      reduce-old-candel-shit
      safe-kebab-case
      #_ keyword))

(defn humanize
  [term]
  (when term
    (-> term
        name
        (str/replace "_" " "))))

;;;  this is the cheap-ass way to do BK's 2-way structs. Not efficient of course
(defn struct-parent
  [struct thing]
  (u/walk-find-path 
   #(= % thing) struct))

(defn infer-enums
  [s]
  (let [new-enums (atom [])
        ns
        (walk/postwalk
         (fn [thing]
           (if (and (map-entry? thing)
                    (= :enumerated (:type (second thing))))
             (let [[field fd] thing
                   values (:values fd)
                   kind (let [[_ path] (struct-parent s thing)]
                          (second (reverse path)))
                   enum (u/keyword-conc kind field "enum")]
               (swap! new-enums
                      conj
                      [enum {:values (zipmap (map (comp keyword clean-enum-value) values)
                                             (map humanize values))}])
               [field (-> fd
                          (assoc :type enum)
                          (dissoc :values))])
             thing))
         s)]
    (update ns :enums merge (into {} @new-enums))))



;;; in multitool now
(defn merge*
  [mcar & mcdr]
  (if (empty? mcdr)
    mcar
    (apply merge* (cons (u/merge-recursive mcar (first mcdr))
                        (rest mcdr)))))

#?
(:clj

(do
(declare read-schema)

(def ^:dynamic *dir* "")

(defn handle-include
  [s]
  (if (:include s)
    (let [merges (mapv #(read-schema (str *dir* "/" %)) ;TODO path resolution
                       (:include s))]
      (apply merge* (conj merges (dissoc s :include))))
    s))

;;; → Multitool
(defn path-dir
  [p]
  (second (re-find #"(.*)/(.*)" p)))

;;; LLM-generated schemas often say :description where Alzabo expects :doc
(defn- description->doc
  [def]
  (if (and (map? def) (string? (:description def)) (not (:doc def)))
    (assoc def :doc (:description def))
    def))

(defn normalize-docs
  "Use :description as :doc on kinds, fields, and enums, and a top-level :description as :explanation, when those are absent."
  [{:keys [kinds enums description explanation] :as schema}]
  (cond-> schema
    kinds (update :kinds update-vals
                  (fn [kdef]
                    (cond-> (description->doc kdef)
                      (map? (:fields kdef)) (update :fields update-vals description->doc))))
    (map? enums) (update :enums update-vals description->doc)
    (and description (not explanation)) (assoc :explanation [[:p description]])))

(defn read-schema
  [source]
  (prn :read-schema source)
  (binding [*dir* (path-dir source)]
    (-> source
        slurp
        edn/read-string
        handle-include
        normalize-docs
        infer-enums
        #_ validate-schema
        ))
  )))

;;; Schema introspection utilities

(defn kinds
  "Get all kind names from a schema"
  [schema]
  (keys (get schema :kinds)))

(defn enums
  "Get all enum names from a schema"
  [schema]
  (keys (:enums schema)))

(defn kind-def
  [schema kind]
  (assoc (get-in schema [:kinds kind]) :id kind))

;;; Instances

(defn instance-map
  "An instance (see ::instance) as a map with at least :id."
  [inst]
  (if (map? inst) inst {:id inst}))

(defn instances
  "The instances of `kind`, as maps."
  [schema kind]
  (map instance-map (get-in schema [:kinds kind :instances])))

(defn instance-name
  [{:keys [id label]}]
  (or label (if (keyword? id) (subs (str id) 1) (str id))))

(u/defn-memoized instance-index
  "{instance-id kind}: which kind lists each instance."
  [schema]
  (into {} (for [[kind kdef] (:kinds schema)
                 inst (:instances kdef)]
             [(:id (instance-map inst)) kind])))

(defn annotation-usage
  "{property-key {:kinds [kind...] :instances [[kind id]...]}}: where each of the schema's :annotation-properties
  appears, in kinds' :annotations and in instances' :values."
  [schema]
  (let [known (set (keys (:annotation-properties schema)))]
    (reduce (fn [acc [kind kdef]]
              (as-> acc acc
                (reduce #(update-in %1 [%2 :kinds] (fnil conj []) kind)
                        acc (filter known (sort (keys (:annotations kdef)))))
                (reduce (fn [acc inst]
                          (let [{:keys [id values]} (instance-map inst)]
                            (reduce #(update-in %1 [%2 :instances] (fnil conj []) [kind id])
                                    acc (filter known (sort (keys values))))))
                        acc (:instances kdef))))
            {}
            (sort-by key (:kinds schema)))))

(defn is-reference-type?
  "Check if a type is a reference to another kind"
  [type-name schema]
  (contains? (set (kinds schema)) type-name))

(defn is-enum-type?
  "Check if a type is an enum"
  [type-name schema]
  (contains? (set (enums schema)) type-name))

(u/defn-memoized inverse-fields
  [schema]
  (reduce-kv (fn [acc kind kdf]
               (reduce-kv (fn [acc field fdf]
                            (assoc-in acc [(:type fdf) field] #_kind (assoc fdf :type kind)))
                          acc
                          (:fields kdf)))
             {}
             (:kinds schema)))

;;; Inheritance utilities

(defn normalize-extends
  "Convert :extends to a vector for consistent handling.
   Accepts single keyword or vector of keywords."
  [extends]
  (cond
    (nil? extends) []
    (keyword? extends) [extends]
    (vector? extends) extends
    :else []))

(defn get-parents
  "Get direct parent kinds of a kind"
  [schema kind-name]
  (let [kind-def (get-in schema [:kinds kind-name])]
    (normalize-extends (:extends kind-def))))

(defn get-ancestors
  "Get all ancestors of a kind (transitive closure of parents).
   Returns a sequence in breadth-first order.
   Detects and throws on circular inheritance."
  [schema kind-name]
  (loop [to-visit [kind-name]
         visited #{}
         ancestors []]
    (if (empty? to-visit)
      ancestors
      (let [current (first to-visit)
            rest-to-visit (rest to-visit)]
        (if (contains? visited current)
          (if (= current kind-name)
            (throw (ex-info "Circular inheritance detected"
                           {:kind kind-name
                            :cycle (conj ancestors current)}))
            (recur rest-to-visit visited ancestors))
          (let [parents (get-parents schema current)
                new-ancestors (if (= current kind-name)
                               []
                               (conj ancestors current))]
            (recur (concat rest-to-visit parents)
                   (conj visited current)
                   new-ancestors)))))))

(defn deep-merge-field
  "Deep merge field definitions. Child field properties override parent,
   but :doc strings are concatenated."
  [parent-field child-field]
  (let [parent-doc (:doc parent-field)
        child-doc (:doc child-field)
        merged-doc (cond
                     (= parent-doc child-doc)
                     child-doc

                     (and parent-doc child-doc)
                     (str child-doc " (extends: " parent-doc ")")

                     child-doc child-doc
                     parent-doc parent-doc
                     :else nil)
        base-merge (merge parent-field child-field)]
    (if merged-doc
      (assoc base-merge :doc merged-doc)
      base-merge)))

(defn inherited-fields
  "Get all fields inherited from parent kinds with deep merge.
   Fields from later parents override earlier ones, and local fields override all."
  [schema kind-name]
  (let [ancestors (reverse (get-ancestors schema kind-name))] ; Reverse so closest ancestors override
    (reduce (fn [acc ancestor]
              (let [ancestor-fields (get-in schema [:kinds ancestor :fields])]
                (merge-with deep-merge-field acc ancestor-fields)))
            {}
            ancestors)))

(defn all-fields
  "Get all fields for a kind including inherited fields merged with local fields"
  [schema kind-name]
  (let [inherited (inherited-fields schema kind-name)
        local (get-in schema [:kinds kind-name :fields])]
    (merge-with deep-merge-field inherited local)))

;;; Inheritance validation

(defn validate-parent-exists
  "Check that all parent kinds exist in the schema"
  [schema kind-name]
  (let [parents (get-parents schema kind-name)
        all-kinds (set (keys (:kinds schema)))
        missing (remove all-kinds parents)]
    (when (seq missing)
      (throw (ex-info "Parent kind(s) do not exist"
                     {:kind kind-name
                      :missing-parents missing})))))

(defn validate-no-cycles
  "Check for circular inheritance in a kind"
  [schema kind-name]
  (try
    (get-ancestors schema kind-name)
    (catch #?(:clj Exception :cljs js/Error) e
      (throw (ex-info "Circular inheritance detected"
                     {:kind kind-name
                      :message #?(:clj (.getMessage e) :cljs (.-message e))})))))

(defn validate-inheritance
  "Validate all inheritance relationships in a schema"
  [schema]
  (doseq [kind-name (keys (:kinds schema))]
    (validate-parent-exists schema kind-name)
    (validate-no-cycles schema kind-name))
  schema)

