(ns hyperphor.alzabo.import.turtle
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [hyperphor.multitool.cljcore :as ju]
            [hyperphor.alzabo.generate.schema-gen :as sg]
            [hyperphor.alzabo.schema :as schema])
  (:import [org.apache.jena.rdf.model Model ModelFactory Resource RDFNode Statement]
           [org.apache.jena.riot RDFDataMgr]
           [org.apache.jena.vocabulary RDF RDFS OWL OWL2 XSD]))

;;; Convert RDFS/OWL ontologies (Turtle, or anything else Jena reads) to Alzabo schemas.
;;; Requires org.apache.jena/jena-arq on the classpath (a :provided dependency of alzabo).
;;; Mapping:
;;;   rdfs:Class / owl:Class           -> kind; rdfs:subClassOf (to classes defined here) -> :extends
;;;                                       kind key is the local name, or prefix.LocalName (:sem.Test) when
;;;                                       classes in different namespaces share it
;;;   rdf:Property / owl:*Property     -> field on each rdfs:domain class (incl. owl:unionOf); no domain (or
;;;                                       only owl:Thing etc.) -> a field of the :NoDomain kind, which is
;;;                                       kept out of the graph (:graph? false) but is listed and searchable.
;;;                                       (owl:AnnotationProperty is not a field: see :annotation-properties.)
;;;   owl:AnnotationProperty            -> an entry of :annotation-properties (doc, label, uri, range, domain), keyed
;;;                                       like :annotations keys (:skos/scopeNote). Properties that are used in
;;;                                       :annotations or instance :values but not declared get an entry marked
;;;                                       :declared? false.
;;;   a class that is a domain, range or superclass but is not defined (typed as a class) in the loaded
;;;     file(s)                        -> a stub kind marked :undefined? true, drawn as missing. Not for rdf/rdfs/
;;;                                       owl/xsd terms, literal or datatype ranges, or the range of a datatype
;;;                                       or annotation property. (owl:Thing and the like stay :Object.)
;;; Several files can be loaded together (ttl->schema takes a seq); each file's classes get their own category.
;;;   rdfs:range                       -> xsd primitive, or a kind; classes not defined here (and
;;;                                       object properties with no range) -> :Object (schema/object-type)
;;;   owl:FunctionalProperty           -> :cardinality :one, otherwise :many (RDF properties are multi-valued)
;;;   rdfs:subClassOf an owl:Restriction on p -> field p on the class, typed by the restriction's filler
;;;                                       (someValuesFrom, allValuesFrom, onClass, onDataRange; else p's range),
;;;                                       :one if the restriction caps it at 1; it replaces a domain field p
;;;   skos:definition, else rdfs:comment, else rdfs:label -> :doc
;;;   other literal-valued statements on a class, and annotation-property values -> :annotations
;;;   a resource typed with a class here (not itself a class or property) -> an instance of its most
;;;     specific such class, under :instances; its other statements -> :values

(defn- local-name
  [^Resource r]
  (let [uri (.getURI r)]
    (or (second (re-find #"[#/:]([^#/:]+)$" uri)) uri)))

(defn- ->key
  [^Resource r]
  (keyword (local-name r)))

(defn- objects
  [^Model model ^Resource subject property]
  (map (fn [^Statement st] (.getObject st))
       (iterator-seq (.listStatements model subject property nil))))

(defn- subjects-of-type
  [^Model model type]
  (map (fn [^Statement st] (.getSubject st))
       (iterator-seq (.listStatements model nil RDF/type ^RDFNode type))))

(defn- named
  "Filter to URI resources (drops blank nodes and literals)."
  [nodes]
  (filter #(.isURIResource ^RDFNode %) nodes))

(defn- rdf-list
  [^RDFNode node]
  (when (.canAs node org.apache.jena.rdf.model.RDFList)
    (iterator-seq (.iterator ^org.apache.jena.rdf.model.RDFList
                   (.as node org.apache.jena.rdf.model.RDFList)))))

(defn- expand-unions
  "Expand blank-node owl:unionOf class expressions into their member classes."
  [model nodes]
  (mapcat (fn [^RDFNode n]
            (if (.isAnon n)
              (mapcat rdf-list (objects model (.asResource n) OWL/unionOf))
              [n]))
          nodes))

(def ^:private skos "http://www.w3.org/2004/02/skos/core#")

(defn- prop
  [^Model model uri]
  (.createProperty model uri))

(defn- doc-statement
  "The statement supplying `subject`'s doc: its first skos:definition, else rdfs:comment, else rdfs:label literal."
  [^Model model subject]
  (first (for [p [(prop model (str skos "definition")) RDFS/comment RDFS/label]
               ^Statement st (iterator-seq (.listProperties ^Resource subject ^org.apache.jena.rdf.model.Property p))
               :when (.isLiteral (.getObject st))]
           st)))

(defn- lexical
  [^RDFNode lit]
  (.getLexicalForm (.asLiteral lit)))

(defn- doc
  [model subject]
  (some-> (doc-statement model subject) .getObject lexical))

(def ^:private xsd-primitives
  (merge
   (zipmap ["string" "normalizedString" "token" "language" "anyURI" "Name" "NCName"] (repeat :string))
   (zipmap ["integer" "int" "long" "short" "byte" "nonNegativeInteger" "positiveInteger"
            "negativeInteger" "nonPositiveInteger" "unsignedInt" "unsignedLong"
            "unsignedShort" "unsignedByte"]
           (repeat :long))
   (zipmap ["decimal" "double" "float"] (repeat :float))
   (zipmap ["date" "dateTime" "dateTimeStamp" "time" "gYear" "gYearMonth"] (repeat :instant))
   {"boolean" :boolean}))

(def ^:private literal-ranges
  "Non-xsd ranges whose values are literals."
  #{(.getURI RDFS/Literal) (str RDF/uri "langString") (str RDF/uri "PlainLiteral")
    (str RDF/uri "XMLLiteral") (str RDF/uri "HTML") (str RDF/uri "JSON")})

(defn- range-type
  "The kind or primitive for range `r`. A class not defined here (owl:Thing, rdfs:Resource, another
  ontology's class) still ranges over entities, so it gives schema/object-type rather than a primitive."
  [^Resource r class-keys]
  (cond (.startsWith (.getURI r) XSD/NS) (get xsd-primitives (local-name r) :string)
        (contains? class-keys r) (class-keys r)
        (or (contains? literal-ranges (.getURI r))
            (.hasProperty r RDF/type ^RDFNode RDFS/Datatype)) :string
        :else schema/object-type))

(defn- unranged-type
  "Type of a property with no usable range: an object property's values are entities, other properties' literals."
  [^Model model prop]
  (if (.contains model ^Resource prop RDF/type ^RDFNode OWL/ObjectProperty)
    schema/object-type
    :string))

(defn- classes
  [model]
  (->> [RDFS/Class OWL/Class]
       (mapcat #(subjects-of-type model %))
       named
       distinct))

(defn- properties
  [model]
  (->> [RDF/Property OWL/ObjectProperty OWL/DatatypeProperty OWL/FunctionalProperty]
       (mapcat #(subjects-of-type model %))
       named
       distinct))

(defn- property-field
  [model ^Resource prop class-keys]
  (let [ranges (named (expand-unions model (objects model prop RDFS/range)))
        ;; Prefer a kind reference over a primitive when there are multiple ranges
        type (or (some class-keys ranges)
                 (some-> (first ranges) (range-type class-keys))
                 (unranged-type model prop))
        ;; a datatype property's values are literals, whatever its range says
        type (if (and (= type schema/object-type)
                      (.contains ^Model model prop RDF/type ^RDFNode OWL/DatatypeProperty))
               :string
               type)
        functional? (.contains ^Model model prop RDF/type ^RDFNode OWL/FunctionalProperty)]
    (cond-> {:type type
             :cardinality (if functional? :one :many)}
      (doc model prop) (assoc :doc (doc model prop)))))

(defn- qname-key
  "Keyword for property `p`: :prefix/localName when the model has a prefix for its namespace, else :localName."
  [^Model model ^Resource p]
  (if-let [qn (.qnameFor model (.getURI p))]
    (let [[pre local] (str/split qn #":" 2)]
      (if (seq pre) (keyword pre local) (keyword local)))
    (->key p)))

(defn- class-key-map
  "{class kind-key}: the local name, or prefix.LocalName for classes whose local name another class shares
  (keys of the form the grouped Merlyn build uses, e.g. :core.Test and :sem.Test). A class in the default
  (empty-prefix) namespace keeps its plain name."
  [^Model model classes]
  (let [shared (set (for [[n cs] (group-by local-name classes) :when (> (count cs) 1)] n))]
    (into {} (for [^Resource c classes
                   :let [n (local-name c)
                         qn (when (shared n) (.qnameFor model (.getURI c)))
                         pre (some-> qn (str/split #":" 2) first)]]
               [c (cond (not (shared n)) (->key c)
                        (seq pre) (keyword (str pre "." n))
                        (some? pre) (->key c)
                        :else (do (prn :local-name-collision-without-prefix (.getURI c)) (->key c)))]))))

(defn- collect
  "{key value-or-vector}, sorted values made a vector only when there are several."
  [pairs]
  (into (sorted-map)
        (for [[k vs] (group-by first pairs)
              :let [vs (sort (distinct (map second vs)))]]
          [k (if (= 1 (count vs)) (first vs) (vec vs))])))

(def ^:private structural
  "Properties that the importer turns into structure, or that say nothing worth showing as an annotation."
  #{(.getURI RDF/type) (.getURI RDFS/subClassOf) (.getURI RDFS/domain) (.getURI RDFS/range)
    (.getURI OWL/equivalentClass) (.getURI OWL/disjointWith) (.getURI OWL/unionOf)
    (.getURI OWL/intersectionOf) (.getURI OWL/complementOf) (.getURI OWL/oneOf)})

(defn- annotation-properties
  [model]
  (set (named (subjects-of-type model OWL/AnnotationProperty))))

(def ^:private annotation-namespaces
  #{skos (RDFS/getURI) "http://purl.org/dc/terms/" "http://purl.org/dc/elements/1.1/"})

(defn- annotation-property?
  [ann-props ^Resource p]
  (or (contains? ann-props p)
      (contains? annotation-namespaces (.getNameSpace p))))

(defn- annotations
  "Descriptive statements about class `c` other than its doc: every literal value, and the resources that
  annotation properties (declared, or from rdfs, skos or dc) point at, as prefixed names or URIs."
  [^Model model ann-props ^Resource c]
  (let [doc-st (doc-statement model c)]
    (collect
     (for [^Statement st (iterator-seq (.listProperties c))
           :let [p (.getPredicate st) o (.getObject st)]
           :when (and (not= st doc-st)
                      (not (contains? structural (.getURI p)))
                      (or (.isLiteral o)
                          (and (.isURIResource o) (annotation-property? ann-props p))))]
       [(qname-key model p)
        (if (.isLiteral o)
          (lexical o)
          (or (.qnameFor model (.getURI (.asResource o))) (.getURI (.asResource o))))]))))

;;; Instances

(defn- ancestors-of
  "Classes in `class-set` that `c` is a strict subclass of."
  [model class-set c]
  (loop [todo [c] seen #{}]
    (if-let [[x & more] (seq todo)]
      (let [ps (->> (objects model x RDFS/subClassOf) named (filter class-set) (remove seen))]
        (recur (concat more ps) (into seen ps)))
      (disj seen c))))

(defn- most-specific
  "Those of `types` that are not ancestors of another of them."
  [model class-set types]
  (let [ancestors (into #{} (mapcat #(ancestors-of model class-set %)) types)]
    (remove ancestors types)))

(defn- instance-resources
  "[resource [class...]] for each resource typed with a class in `class-set`, except classes and properties."
  [model class-set excluded]
  (->> (iterator-seq (.listStatements ^Model model nil RDF/type ^RDFNode (identity nil)))
       (filter #(contains? class-set (.getObject ^Statement %)))
       (map #(.getSubject ^Statement %))
       named
       distinct
       (remove excluded)
       (map (fn [r] [r (->> (objects model r RDF/type) named (filter class-set) distinct
                            (most-specific model class-set))]))))

(defn- instance-def
  "Instance map for resource `r`: :id, :doc, :label (rdfs:label or skos:prefLabel, if not its doc), :values.
  `id-of` gives the id of an instance resource, `referents` the resources that are kinds or instances."
  [^Model model referents id-of ^Resource r]
  (let [doc-st (doc-statement model r)
        label-st (first (for [p [RDFS/label (prop model (str skos "prefLabel"))]
                              ^Statement st (iterator-seq (.listProperties r ^org.apache.jena.rdf.model.Property p))
                              :when (and (.isLiteral (.getObject st)) (not= st doc-st))]
                          st))
        values (collect
                (for [^Statement st (iterator-seq (.listProperties r))
                      :let [p (.getPredicate st) o (.getObject st)]
                      :when (and (not (contains? (set [doc-st label-st]) st))
                                 (not= (.getURI p) (.getURI RDF/type))
                                 (not (.isAnon o)))]
                  [(qname-key model p)
                   (cond (.isLiteral o) (lexical o)
                         (contains? referents o) (id-of o)
                         :else (let [u (.getURI (.asResource o))] (or (.qnameFor model u) u)))]))]
    (cond-> {:id (id-of r)}
      label-st (assoc :label (lexical (.getObject ^Statement label-st)))
      doc-st (assoc :doc (lexical (.getObject ^Statement doc-st)))
      (seq values) (assoc :values values))))

(defn- add-instances
  "Put each instance in the :instances of its most specific classes."
  [kinds model class-keys excluded]
  (let [found (instance-resources model class-keys excluded)
        referents (into (set (keys class-keys)) (map first) found)
        ;; Instances sharing a local name (across namespaces) are told apart by prefix: :viz/column, :lex/column
        clashing (set (for [[_ rs] (group-by (comp ->key first) found) :when (> (count rs) 1)
                            [r _] rs]
                        r))
        id-of (fn [^Resource r]
                (cond (contains? class-keys r) (class-keys r)
                      (contains? clashing r) (qname-key model r)
                      :else (->key r)))]
    (reduce (fn [kinds [r types]]
              (let [inst (instance-def model referents id-of r)]
                (reduce #(update-in %1 [(class-keys %2) :instances] (fnil conj []) inst) kinds types)))
            kinds
            (sort-by #(.getURI ^Resource (first %)) found))))

(defn- restriction-filler-type
  "Kind or primitive a restriction's filler names: a class or datatype, or the first named class of a union."
  [model ^RDFNode filler class-keys]
  (if (.isAnon filler)
    (some class-keys (named (expand-unions model [filler])))
    (range-type (.asResource filler) class-keys)))

(defn- restriction-field
  "[property-key field] for restriction `r`, or nil if it is not on a named property."
  [^Model model ^Resource r class-keys]
  (when-let [p (first (named (objects model r OWL/onProperty)))]
    (let [p (.as ^Resource p org.apache.jena.rdf.model.Property)
          filler (first (mapcat #(objects model r %)
                                [OWL/someValuesFrom OWL/allValuesFrom OWL2/onClass OWL2/onDataRange]))
          base (property-field model p class-keys)
          caps-at-one? (some #(when (.isLiteral ^RDFNode %) (= 1 (.getInt (.asLiteral ^RDFNode %))))
                             (mapcat #(objects model r %)
                                     [OWL/cardinality OWL/maxCardinality OWL2/qualifiedCardinality OWL2/maxQualifiedCardinality]))]
      [(->key p)
       (cond-> base
         filler (assoc :type (or (restriction-filler-type model filler class-keys) (:type base)))
         caps-at-one? (assoc :cardinality :one))])))

(def ^:private filler-precedence
  "When a class has several restrictions on one property, the field takes the first of these kinds."
  [OWL/someValuesFrom OWL2/onClass OWL/allValuesFrom OWL2/onDataRange])

(defn- restriction-rank
  [model ^Resource r]
  (or (first (keep-indexed (fn [i p] (when (seq (objects model r p)) i)) filler-precedence))
      (count filler-precedence)))

(defn- add-restriction-fields
  "Fields from the owl:Restriction superclasses of each class."
  [kinds model classes class-keys]
  (reduce (fn [kinds c]
            (let [restrictions (->> (objects model c RDFS/subClassOf)
                                    (filter #(.isAnon ^RDFNode %))
                                    (map #(.asResource ^RDFNode %))
                                    (filter #(seq (objects model % OWL/onProperty)))
                                    (sort-by #(restriction-rank model %))
                                    reverse)]  ;so the highest-precedence restriction is assoc'd last
              (reduce (fn [kinds r]
                        (if-let [[k field] (restriction-field model r class-keys)]
                          (assoc-in kinds [(class-keys c) :fields k] field)
                          kinds))
                      kinds
                      restrictions)))
          kinds
          classes))

(defn- label
  [model subject]
  (some #(when (.isLiteral ^RDFNode %) (lexical %))
        (concat (objects model subject RDFS/label)
                (objects model subject (prop model (str skos "prefLabel"))))))

(defn- class-annotations
  "The class's :annotations, without a skos:prefLabel that is already its doc (see class-doc)."
  [model ann-props c]
  (cond-> (annotations model ann-props c)
    (nil? (doc model c)) (dissoc (qname-key model (prop model (str skos "prefLabel"))))))

(defn- class-doc
  "A class's doc, else its label (rdfs:label or skos:prefLabel)."
  [model c]
  (or (doc model c) (label model c)))

(defn- ontology-title
  "An ontology's label, else its description (an ontology's definition is usually far too long for a title)."
  [model]
  (some #(or (label model %) (doc model %)) (subjects-of-type model OWL/Ontology)))

(defn- builtin?
  "Terms of the RDF/RDFS/OWL/XSD vocabularies are never stubbed: they have built-in meaning."
  [^Resource r]
  (let [uri (.getURI r)]
    (some #(.startsWith uri ^String %) [XSD/NS (str RDF/uri) (str RDFS/uri) (str OWL/NS)])))

(defn- literal-range?
  [^Resource r]
  (or (contains? literal-ranges (.getURI r))
      (.hasProperty r RDF/type ^RDFNode RDFS/Datatype)))

(defn- undefined-classes
  "Classes used as a domain, range or superclass of a defined term but not defined (as classes) in `model`."
  [^Model model defined props]
  (let [value-prop? #(or (.contains model ^Resource % RDF/type ^RDFNode OWL/DatatypeProperty)
                         (.contains model ^Resource % RDF/type ^RDFNode OWL/AnnotationProperty))
        refs (concat
              (for [c defined, p (named (objects model c RDFS/subClassOf))] p)
              (for [p props
                    r (concat (named (expand-unions model (objects model p RDFS/domain)))
                              (when-not (value-prop? p)
                                (named (expand-unions model (objects model p RDFS/range)))))]
                r))]
    (->> refs (remove builtin?) (remove literal-range?) (remove (set defined)) distinct)))

(defn- annotation-property-registry
  "{property-key entry} for `:annotation-properties`: every declared annotation property, plus the properties
  used in `kinds`' :annotations or instances' :values that are not declared (:declared? false). Only
  annotation properties (declared, or from rdfs, skos, dc) count among instance values, which also hold data."
  [^Model model ann-props class-keys kinds]
  (let [pred-by-key (into {} (for [^Statement st (iterator-seq (.listStatements model))
                                   :let [p (.getPredicate st)]]
                               [(qname-key model p) p]))
        used (into (set (mapcat (comp keys :annotations) (vals kinds)))
                   (for [kdef (vals kinds), inst (:instances kdef)
                         k (keys (:values inst))
                         :let [p (pred-by-key k)]
                         :when (and p (annotation-property? ann-props p))]
                     k))
        declared (for [^Resource p ann-props
                       :let [d (doc model p) l (label model p)
                             rs (named (objects model p RDFS/range))
                             domain (->> (objects model p RDFS/domain) (expand-unions model) named
                                         (keep class-keys) distinct vec)]]
                   [(qname-key model p)
                    (cond-> {:uri (.getURI p)}
                      d (assoc :doc d)
                      (and l (not= l d)) (assoc :label l)
                      (seq rs) (assoc :range (or (some class-keys rs) (range-type (first rs) class-keys)))
                      (seq domain) (assoc :domain domain))])
        declared (into (sorted-map) declared)]
    (into declared
          (for [k (sort (remove declared used))
                :let [p (pred-by-key k)]
                :when p]
            [k {:uri (.getURI ^Resource p) :declared? false}]))))

(def ^:private no-domain-kind
  "Kind holding properties that have no rdfs:domain."
  :NoDomain)

(defn model->schema
  "Convert a Jena Model holding an RDFS/OWL ontology into an Alzabo schema map.
  Options: :instances? (default true) imports the resources typed with its classes as kind :instances.
  :category-of is a function from a defined class (Resource) to a category keyword, or nil."
  [^Model model & {:keys [instances? category-of] :or {instances? true}}]
  (let [classes (classes model)
        props (properties model)
        stubs (undefined-classes model classes props)
        ;; keys for defined and undefined classes together, so a clash between them is prefixed too
        class-keys (class-key-map model (concat classes stubs))
        defined-keys (select-keys class-keys classes)
        ann-props (annotation-properties model)
        kinds (into {}
                    (for [c classes
                          :let [k (class-keys c)
                                parents (->> (objects model c RDFS/subClassOf)
                                             named
                                             (keep class-keys)
                                             (remove #{k})
                                             distinct
                                             vec)
                                cat (when category-of (category-of c))]]
                      [k (cond-> {:fields {} :uri (.getURI ^Resource c)}
                           (class-doc model c) (assoc :doc (class-doc model c))
                           cat (assoc :category cat)
                           (seq (class-annotations model ann-props c)) (assoc :annotations (class-annotations model ann-props c))
                           (seq parents) (assoc :extends (if (= 1 (count parents)) (first parents) parents)))]))
        kinds (into kinds
                    (for [^Resource r stubs]
                      [(class-keys r) {:fields {}
                                       :uri (.getURI r)
                                       :undefined? true
                                       :doc (or (class-doc model r) "Referenced, but not defined in the loaded ontology.")}]))
        kinds (reduce (fn [kinds prop]
                        (let [field (property-field model prop class-keys)
                              domains (->> (objects model prop RDFS/domain)
                                           (expand-unions model)
                                           named
                                           (keep class-keys)
                                           distinct)
                              ;; no usable domain (none, or only owl:Thing etc.) means it applies to anything
                              domains (if (seq domains) domains [no-domain-kind])]
                          (reduce #(assoc-in %1 [%2 :fields (->key prop)] field) kinds domains)))
                      kinds
                      props)
        kinds (if (seq (get-in kinds [no-domain-kind :fields]))
                (update kinds no-domain-kind assoc
                        :graph? false
                        :doc "Properties declared without an rdfs:domain, which therefore apply to any subject. Not drawn in the graph.")
                (dissoc kinds no-domain-kind))
        kinds (add-restriction-fields kinds model classes class-keys)
        kinds (if instances?
                (add-instances kinds model defined-keys
                               (into (set (keys class-keys)) (concat (properties model) (annotation-properties model)
                                                       (subjects-of-type model OWL/Ontology))))
                kinds)
        title (ontology-title model)
        aps (annotation-property-registry model ann-props class-keys kinds)]
    (cond-> {:version "1.0" :kinds kinds}
      title (assoc :title title)
      (seq aps) (assoc :annotation-properties aps))))

(defn- file-key
  [file]
  (keyword (str/replace (.getName (io/file (str file))) #"\.[^.]*$" "")))

(defn ttl->schema
  "Read an ontology file (Turtle, or any RDF syntax Jena recognizes by extension) into an Alzabo schema.
  Takes the options of model->schema.
  `file` may also be a seq of files, which are merged into one model so that a class defined in one is not
  undefined in another. Each file then becomes a category (named for the file, labelled with its ontology
  title), and the schema title joins the files' titles."
  [file & opts]
  (if-not (sequential? file)
    (-> (apply model->schema (RDFDataMgr/loadModel (str file)) opts)
        schema/validate-schema)
    (let [models (mapv #(RDFDataMgr/loadModel (str %)) file)
          merged (ModelFactory/createDefaultModel)
          _ (doseq [^Model m models] (.add merged m) (.setNsPrefixes merged (.getNsPrefixMap m)))
          category-of (into {} (for [[f m] (map vector file models), c (classes m)] [c (file-key f)]))
          titles (mapv ontology-title models)
          ks (map file-key file)]
      (-> (apply model->schema merged :category-of category-of opts)
          (assoc :title (str/join " + " (map #(or %1 (name %2)) titles ks))
                 :categories (into (array-map)
                                   (map (fn [k t color] [k {:label (or t (name k)) :color color}])
                                        ks titles (cycle sg/category-palette))))
          schema/validate-schema))))

;;; Convert ontology file to Alzabo schema file
(defn convert
  [ttl alzabo]
  (->> ttl
       ttl->schema
       (ju/schppit alzabo)))

#_
(convert "test/resources/turtle/bible-mini.ttl" "/tmp/bible-mini.edn")
