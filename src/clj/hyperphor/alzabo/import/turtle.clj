(ns hyperphor.alzabo.import.turtle
  (:require [clojure.string :as str]
            [hyperphor.multitool.cljcore :as ju]
            [hyperphor.alzabo.schema :as schema])
  (:import [org.apache.jena.rdf.model Model Resource RDFNode Statement]
           [org.apache.jena.riot RDFDataMgr]
           [org.apache.jena.vocabulary RDF RDFS OWL OWL2 XSD]))

;;; Convert RDFS/OWL ontologies (Turtle, or anything else Jena reads) to Alzabo schemas.
;;; Requires org.apache.jena/jena-arq on the classpath (a :provided dependency of alzabo).
;;; Mapping:
;;;   rdfs:Class / owl:Class           -> kind; rdfs:subClassOf (to classes defined here) -> :extends
;;;                                       kind key is the local name, or prefix.LocalName (:sem.Test) when
;;;                                       classes in different namespaces share it
;;;   rdf:Property / owl:*Property     -> field on each rdfs:domain class (incl. owl:unionOf); no domain -> dropped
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

(defn- ontology-title
  [model]
  (some #(doc model %) (subjects-of-type model OWL/Ontology)))

(defn model->schema
  "Convert a Jena Model holding an RDFS/OWL ontology into an Alzabo schema map.
  Options: :instances? (default true) imports the resources typed with its classes as kind :instances."
  [^Model model & {:keys [instances?] :or {instances? true}}]
  (let [classes (classes model)
        class-keys (class-key-map model classes) ;Jena Resources compare by URI
        ann-props (annotation-properties model)
        kinds (into {}
                    (for [c classes
                          :let [k (class-keys c)
                                parents (->> (objects model c RDFS/subClassOf)
                                             named
                                             (keep class-keys)
                                             (remove #{k})
                                             distinct
                                             vec)]]
                      [k (cond-> {:fields {} :uri (.getURI ^Resource c)}
                           (doc model c) (assoc :doc (doc model c))
                           (seq (annotations model ann-props c)) (assoc :annotations (annotations model ann-props c))
                           (seq parents) (assoc :extends (if (= 1 (count parents)) (first parents) parents)))]))
        kinds (reduce (fn [kinds prop]
                        (let [field (property-field model prop class-keys)
                              domains (->> (objects model prop RDFS/domain)
                                           (expand-unions model)
                                           named
                                           (keep class-keys)
                                           distinct)]
                          (reduce #(assoc-in %1 [%2 :fields (->key prop)] field) kinds domains)))
                      kinds
                      (properties model))
        kinds (add-restriction-fields kinds model classes class-keys)
        kinds (if instances?
                (add-instances kinds model class-keys
                               (into (set (keys class-keys)) (concat (properties model) (annotation-properties model)
                                                       (subjects-of-type model OWL/Ontology))))
                kinds)
        title (ontology-title model)]
    (cond-> {:version "1.0" :kinds kinds}
      title (assoc :title title))))

(defn ttl->schema
  "Read an ontology file (Turtle, or any RDF syntax Jena recognizes by extension) into an Alzabo schema.
  Takes the options of model->schema."
  [file & opts]
  (-> (apply model->schema (RDFDataMgr/loadModel (str file)) opts)
      schema/validate-schema))

;;; Convert ontology file to Alzabo schema file
(defn convert
  [ttl alzabo]
  (->> ttl
       ttl->schema
       (ju/schppit alzabo)))

#_
(convert "test/resources/turtle/bible-mini.ttl" "/tmp/bible-mini.edn")
