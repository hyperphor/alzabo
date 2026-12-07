(ns hyperphor.alzabo.core
  (:require [hyperphor.alzabo.import.candel :as candel]
            [hyperphor.alzabo.import.linkml :as linkml]
            [hyperphor.alzabo.import.owl :as owl]
            [hyperphor.alzabo.schema :as schema]
            [hyperphor.alzabo.config :as config]
            [hyperphor.alzabo.html :as html]
            [hyperphor.alzabo.output :as output]
            [hyperphor.alzabo.export.datomic :as datomic]
            [hyperphor.alzabo.datagen :as datagen]
            [hyperphor.alzabo.generate.schema-gen :as sg]
            [hyperphor.multitool.core :as u]
            [hyperphor.multitool.cljcore :as ju]
            [me.raynes.fs :as fs]
            [clojure.data.json :as json]
            )
  (:gen-class))

;;; Note: CLI use is somewhat deprecated; it's expected that Alzabo will be used
;;; more as a library.

(defn- browse-file
  [file]
  (.browse (java.awt.Desktop/getDesktop)
           (.toURI (java.io.File. file))))

;;; :candel special casing removed
(defn- schema
  [schema-file]
  (let [schema-file (or schema-file (config/realize-path (config/config :source)))
        schema (condp re-find (str schema-file)
                 #"\.ya?ml$" (linkml/linkml->alzabo schema-file)
                 #"\.ofn$" (owl/owl->alzabo schema-file)
                 ;; resolved lazily: Jena is a :provided dependency
                 #"\.(ttl|rdf|owl|nt|jsonld)$" ((requiring-resolve 'hyperphor.alzabo.import.turtle/ttl->schema) schema-file)
                 (schema/read-schema schema-file))]
    (config/set! :version (:version schema)) ;?
    schema))

;;; New config-file machinery

(defmulti do-command (fn [command args] (keyword command)))

(defmethod do-command :server
  [_ _]
  (schema)                              ;sets version
  (browse-file (config/output-path "index.html")))

(defn write-alzabo
  [schema ]
  (output/write-schema schema (config/output-path "alzabo-schema.edn")))

(defmethod do-command :documentation
  [_ {:keys [schema-file]}]
  (let [output-path (config/output-path "")]
    (if (= (config/config :source) :candel)
      ;; write out derived Alzabo schemas
      (let [schema (candel/produce-schema)]
        (write-alzabo schema)
        (html/schema->html schema output-path))
      (let [schema (schema schema-file)]
        (html/schema->html schema output-path)))))

;;; New command structure, only partly built out
(defmulti do-command-new (fn [command args] (keyword command)))

(defn output-file
  [output-path file]
  (str (fs/file output-path file)))

(defmethod do-command-new :documentation
  [_ [schema-input-path & args]]
  (let [schema (schema/read-schema schema-input-path)
        output-path (ju/temp-dir-path)]                ;TODO
    (html/schema->html schema output-path)
    (browse-file (output-file output-path "index.html"))))

(defmethod do-command :datomic
  [_ _]
  (let [schema (schema nil)]
    (write-alzabo schema)
    (output/write-schema (datomic/datomic-schema schema)
                         (config/output-path "datomic-schema.edn"))
    ;; ?
    #_
    (output/write-schema (candel/metamodel schema)
                         (config/output-path "metamodel.edn"))

    ))

(defmethod do-command :generate-data
  [_ args]
  (let [schema-data (schema)
        entity-counts (or (:entity-counts args) {})
        llm-enabled? (get args :llm-enabled? true)
        output-format (get args :output-format "edn")]
    (println "Generating sample data for schema...")
    (let [generated-data (datagen/generate-sample-data schema-data
                                                       :entity-counts entity-counts
                                                       :llm-enabled? llm-enabled?)]
      (case output-format
        "edn" (output/write-schema generated-data (config/output-path "sample-data.edn"))
        "json" (spit (config/output-path "sample-data.json")
                     (json/write-str generated-data))
        (println "Unknown output format:" output-format))
      (println (str "Generated sample data written to "
                    (config/output-path (str "sample-data." output-format)))))))

;;; Split out for testing
(defn main-guts
  [config command]
  (config/set-config! config)
  (do-command command {})
  )
  
;;; Note: this isn't currently used, all the params are in config
(defn keywordize-keys
  [m]
  (u/map-keys read-string m))

(defn -main
  [config command & args]
  (main-guts config command)
  (System/exit 0))

(defn main
  [config command & args]
  (main-guts config command)
  )

(defn main-new
  [command & args]
  (config/set-config! {})
  (do-command-new command args)
  )

;;; Build and show schema doc
(defn demo
  [schema-file sname]
  (let [output-dir (u/tx "resources/public/schema/{{sname}}/")
        base (ju/wd)
        config {:source schema-file
                :output-path output-dir}]
    (config/set-config! config)
    (do-command :documentation {:schema-file schema-file})
    (ju/open-url (u/tx "file://{{base}}/{{output-dir}}index.html"))))

;;; Generaste a schema from a domain description (and display it)
(defn full-demo
  [domain & [extra]]
  (let [schema (sg/sgen domain :extra (or extra ""))
        schema-file (u/tx "resources/generated/{{domain}}.edn")]
    (output/write-schema schema schema-file)
    (demo schema-file domain))) 


(comment 
  (demo "resources/generated/rockets.edn" "rockets")
  (full-demo "scientists" "scientists"))


(comment
  (doseq [f (ju/content-files "resources/generated/")]
    (demo (str f) (fs/base-name f))))

(defn demo-entities
  [schema-file kind extra]
  (let [schema (schema/read-schema schema-file)]
    (hyperphor.alzabo.datagen/generate-entities
     kind schema :kind-modifier extra)))

(comment
  (demo-entities "/opt/mt/repos/hyperphor/alzabo/resources/generated/drugs.edn" :PyschoactiveDrug "fictional"))


