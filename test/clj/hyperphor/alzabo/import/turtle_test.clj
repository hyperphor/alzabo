(ns hyperphor.alzabo.import.turtle-test
  (:require [hyperphor.alzabo.import.turtle :as sut]
            [hyperphor.alzabo.schema :as schema]
            [clojure.test :refer :all]))

(def schema (sut/ttl->schema "test/resources/turtle/bible-mini.ttl"))

(deftest test-kinds
  (is (= #{:Thing :Person :Prophet :Place :Event :Book :ex2.Person :Scribe :Judge :Tribe} (set (keys (:kinds schema)))))
  (is (= "Bible mini ontology" (:title schema)))
  (is (= "A person mentioned in the text." (get-in schema [:kinds :Person :doc])))
  (is (= "http://example.org/bible#Person" (get-in schema [:kinds :Person :uri]))))

(deftest test-extends
  ;; External superclass (foaf:Person) is dropped
  (is (= :Thing (get-in schema [:kinds :Person :extends])))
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
    (testing "class range outside the ontology gives :Object"
      (is (= :Object (:type (field :Person :homepage))))
      (is (= :Object (:type (field :Person :knows)))))
    (testing "no range: :Object for an object property, :string otherwise"
      (is (= :Object (:type (field :Event :foreshadows))))
      (is (= :string (:type (field :Event :note))))
      (is (= :string (:type (field :Event :epithet))) "rdfs:Literal is a literal range"))
    (testing "property without domain is dropped"
      (is (not-any? #(contains? (:fields %) :orphan) (vals (:kinds schema)))))))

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
