(ns hyperphor.alzabo.import.turtle-test
  (:require [hyperphor.alzabo.import.turtle :as sut]
            [hyperphor.alzabo.schema :as schema]
            [clojure.test :refer :all]))

(def schema (sut/ttl->schema "test/resources/turtle/bible-mini.ttl"))

(deftest test-kinds
  ;; foaf:Person and foaf:Document are used but not defined, so they are undefined stubs; :NoDomain holds the orphan property
  (is (= #{:Thing :Person :Prophet :Place :Event :Book :ex2.Person :Scribe :Judge :Tribe :foaf.Person :Document :NoDomain}
         (set (keys (:kinds schema)))))
  (is (= "Bible mini ontology" (:title schema)))
  (is (= "A person mentioned in the text." (get-in schema [:kinds :Person :doc])))
  (is (= "http://example.org/bible#Person" (get-in schema [:kinds :Person :uri]))))

(deftest test-extends
  ;; An undefined superclass (foaf:Person) is a stub parent
  (is (= #{:Thing :foaf.Person} (set (get-in schema [:kinds :Person :extends]))))
  (is (= :Person (get-in schema [:kinds :Prophet :extends])))
  (is (nil? (get-in schema [:kinds :Book :extends])))
  (is (contains? (schema/all-fields schema :Prophet) :father)))

(deftest test-fields
  (let [field #(get-in schema [:kinds %1 :fields %2])]
    (is (= {:type :string :cardinality :one :doc "Primary name."} (field :Thing :name)))
    (is (= {:type :long :cardinality :one} (field :Person :age)))
    (is (= {:type :float :cardinality :many} (field :Place :latitude)))
    (is (= {:type :Person :cardinality :one} (field :Person :father)))
    (is (= {:type :Person :cardinality :many} (field :Event :participant)))
    (testing "union domain attaches to each member"
      (is (= :Book (:type (field :Person :mentionedIn))))
      (is (= :Book (:type (field :Place :mentionedIn)))))
    (testing "a class range that is not defined in the ontology refers to an undefined stub kind"
      (is (= :Document (:type (field :Person :homepage))))
      (is (= :foaf.Person (:type (field :Person :knows)))))
    (testing "no range: :Object for an object property, :string otherwise"
      (is (= :Object (:type (field :Event :foreshadows))))
      (is (= :string (:type (field :Event :note))))
      (is (= :string (:type (field :Event :epithet))) "rdfs:Literal is a literal range"))
    (testing "a property without a domain applies to anything, so it is on :NoDomain"
      (is (contains? (get-in schema [:kinds :NoDomain :fields]) :orphan))
      (is (not-any? #(contains? (:fields %) :orphan) (vals (dissoc (:kinds schema) :NoDomain)))))))

(deftest test-valid
  (is (schema/validate-schema schema)))

(deftest test-annotations
  (let [place (get-in schema [:kinds :Place])]
    (is (= "A location on the earth." (:doc place)) "skos:definition is preferred for :doc")
    (is (= {:rdfs/comment "Includes cities and regions."
            :skos/scopeNote ["Modern names are altLabels." "Not heavenly places."]
            :rdfs/seeAlso "http://www.geonames.org/"}
           (:annotations place))))
  (is (nil? (get-in schema [:kinds :Person :annotations])) "the statement used as :doc is not repeated"))

(deftest test-instances
  (let [insts #(set (map :id (get-in schema [:kinds % :instances])))]
    (is (= #{:Moses} (insts :Prophet)))
    (is (= #{:Amram} (insts :Person)) "an instance is listed under its most specific class only")
    (is (= #{:Jerusalem} (insts :Place)))
    (is (= #{:Exodus} (insts :Book))))
  (is (= {:id :Moses :label "Moses" :doc "Led the Exodus."
          :values {:father :Amram :mentionedIn :Exodus}}
         (first (get-in schema [:kinds :Prophet :instances]))))
  (is (= {:name "Jerusalem" :latitude "31.77"}
         (:values (first (get-in schema [:kinds :Place :instances])))))
  (is (every? empty? (map :instances (vals (:kinds (sut/ttl->schema "test/resources/turtle/bible-mini.ttl" :instances? false)))))))

(deftest test-local-name-clash
  (testing "a class sharing a local name is keyed prefix.LocalName, and references follow"
    (is (= "http://example.org/other#Person" (get-in schema [:kinds :ex2.Person :uri])))
    (is (= "A person in another vocabulary." (get-in schema [:kinds :ex2.Person :doc])))
    (is (= "http://example.org/bible#Person" (get-in schema [:kinds :Person :uri])) "the default namespace keeps the plain name")
    (is (= :ex2.Person (get-in schema [:kinds :Scribe :extends])))
    (is (= :ex2.Person (get-in schema [:kinds :Book :fields :copiedBy :type])))
    (is (= [{:id :Baruch}] (get-in schema [:kinds :Scribe :instances])))))

(deftest test-restriction-fields
  (let [field #(get-in schema [:kinds :Judge :fields %])]
    (is (= {:type :Place :cardinality :many :doc "Where a judge held court."} (field :judges))
        "someValuesFrom outranks allValuesFrom; the property's doc comes along")
    (is (= {:type :Prophet :cardinality :one} (field :father))
        "the filler narrows the domain field's type; functional stays :one")
    (is (= {:type :long :cardinality :one} (field :term)) "maxCardinality 1 gives :one; no filler, so the range")
    (is (= {:type :Tribe :cardinality :many} (field :tribe)) "hasValue takes the property's range"))
  (is (= :Person (get-in schema [:kinds :Person :fields :father :type])) "the domain field itself is unchanged"))

(deftest test-undefined-stubs
  (let [k #(get-in schema [:kinds %])]
    (is (true? (:undefined? (k :Document))))
    (is (= "http://xmlns.com/foaf/0.1/Document" (:uri (k :Document))))
    (is (= {} (:fields (k :Document))))
    (is (string? (:doc (k :Document))))
    (testing "defined classes are not marked"
      (is (every? #(not (:undefined? (k %))) [:Thing :Person :Prophet :Place :Event :Book])))
    (testing "owl:Thing and the like are never stubbed"
      (is (not-any? #{:Literal :Resource :integer :string} (keys (:kinds schema)))))))

;;; Several files merged: a class defined in one file is not undefined in another.

(def multi (sut/ttl->schema ["test/resources/turtle/multi-a.ttl" "test/resources/turtle/multi-b.ttl"]))

(deftest test-multi-file
  (let [k #(get-in multi [:kinds %])]
    (testing "each file is a category"
      (is (= :multi-a (:category (k :A))))
      (is (= :multi-b (:category (k :B))))
      (is (= #{:multi-a :multi-b} (set (keys (:categories multi)))))
      (is (= "A ontology + B ontology" (:title multi))))
    (testing "B, defined in the other file, is a real kind that A refers to"
      (is (not (:undefined? (k :B))))
      (is (= :B (get-in (k :A) [:fields :toB :type]))))
    (testing "Missing is defined in neither, so it is an undefined stub, with no category"
      (is (true? (:undefined? (k :Missing))))
      (is (nil? (:category (k :Missing))))
      (is (= :Missing (get-in (k :A) [:fields :toMissing :type])))
      (is (contains? (:fields (k :Missing)) :fromMissing)))
    (testing "a missing parent is a stub parent"
      (is (= :Missing (:extends (k :B)))))
    (testing "a datatype property's custom range is not stubbed"
      (is (not (contains? (:kinds multi) :Money)))
      (is (= :string (get-in (k :A) [:fields :price :type]))))
    (testing "docs come from skos:definition and skos:prefLabel"
      (is (= "The A class." (:doc (k :A))))
      (is (= "B thing" (:doc (k :B)))))))

(deftest test-single-file-has-stub
  (let [only-a (sut/ttl->schema "test/resources/turtle/multi-a.ttl")]
    (is (true? (get-in only-a [:kinds :B :undefined?])))))

(deftest test-annotation-properties
  (let [k #(get-in multi [:kinds %])
        aps (:annotation-properties multi)]
    (testing "declared annotation properties are not fields of any kind"
      (is (not-any? #(or (contains? (:fields %) :note) (contains? (:fields %) :confidence)) (vals (:kinds multi))))
      (is (not (contains? (:kinds multi) :NoDomain)) "so :NoDomain is not needed here"))
    (testing "they are in :annotation-properties, keyed like :annotations keys"
      (is (= {:uri "http://example.org/a#note" :doc "A note on A." :label "note" :domain [:A]}
             (:a/note aps)))
      (is (= "How sure we are." (:doc (:a/confidence aps))))
      (is (= :Object (:range (:a/confidence aps))) "its range is a class defined nowhere")
      (is (nil? (:declared? (:a/note aps))) "declared ones carry no :declared? key"))
    (testing "a declared property that is never used is still listed"
      (is (contains? aps :a/note)))
    (testing "used but not declared: standard vocabulary and any other"
      (is (= {:uri "http://www.w3.org/2004/02/skos/core#scopeNote" :declared? false} (:skos/scopeNote aps)))
      (is (= {:uri "http://example.org/ext#reviewedBy" :declared? false} (:ext/reviewedBy aps)))
      (is (= "Only for tests." (get-in (k :A) [:annotations :skos/scopeNote]))))
    (testing "a used and declared property is just declared"
      (is (= "high" (get-in (k :A) [:annotations :a/confidence])))
      (is (nil? (:declared? (:a/confidence aps)))))
    (testing "the doc, which is not an annotation, is not listed as used"
      (is (not (contains? aps :skos/definition))))))

(deftest test-undeclared-annotation-properties-in-bible-mini
  (let [aps (:annotation-properties schema)]
    (is (= #{:skos/scopeNote :rdfs/seeAlso :rdfs/comment} (set (keys aps))) "every key used in :annotations")
    (is (every? #(false? (:declared? %)) (vals aps)))
    (is (= "http://www.w3.org/2000/01/rdf-schema#seeAlso" (:uri (:rdfs/seeAlso aps))))))

(deftest test-schema-with-registry-is-valid
  (is (schema/validate-schema multi))
  (is (= {:skos/scopeNote {:kinds [:A]} :ext/reviewedBy {:kinds [:A]} :a/confidence {:kinds [:A]}}
         (schema/annotation-usage multi))))
