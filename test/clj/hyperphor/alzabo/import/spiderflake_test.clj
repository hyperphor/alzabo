(ns hyperphor.alzabo.import.spiderflake-test
  (:require [hyperphor.alzabo.import.spiderflake :as sut]
            [hyperphor.alzabo.schema :as schema]
            [clojure.test :refer :all]))

(def s (sut/spiderflake->alzabo "test/resources/spiderflake/mini.json"))
(def import-report (:report (meta s)))
(defn- kind [k] (get-in s [:kinds k]))
(defn- tables [k] (get-in s [:kinds k :spiderflake/source :tables]))

(deftest test-ddl
  (is (= [["a" :string] ["b" :long] ["c" :float] ["d" :instant] ["e" :string] ["f" :boolean] ["g" :float]]
         (sut/parse-ddl "create or replace TABLE T (\n\t\"a\" VARCHAR(16777216),\n\t\"b\" NUMBER(38,0),\n\t\"c\" NUMBER(38,9),\n\t\"d\" DATE,\n\t\"e\" BINARY(8388608),\n\t\"f\" BOOLEAN,\n\t\"g\" FLOAT\n);"))))

(deftest test-valid
  (is (schema/validate-schema s)))

(deftest test-grouping
  (testing "aliases with identical columns fold into the partition"
    (is (= ["CANDIDATE_2020" "CN16" "CN18" "CN20"] (tables :candidate-master))))
  (is (= ["INDIV18" "INDIV20"] (tables :individual-contributions)))
  (testing "tables matching the naming pattern join even when their columns differ"
    (is (= ["CENSUS_TRACTS_ALASKA" "US_CENSUS_TRACTS_NATIONAL"] (tables :census-tracts))))
  (testing "identical columns don't merge distinct partitions"
    (is (= ["STATE_2018_5YR" "STATE_2019_5YR"] (tables :state)))
    (is (= ["COUNTY_2018_5YR"] (tables :county)))))

(deftest test-fields
  (let [f #(get-in (kind :candidate-master) [:fields %])]
    (is (= :long (:type (f :cand-election-yr))))
    (is (= "Full name." (:doc (f :cand-name))))
    (testing "columns missing from some shards are flagged"
      (is (re-find #"only some" (:doc (f :cand-legacy))))))
  (is (= :instant (get-in s [:kinds :geographic-area :fields :do-date :type])))
  (is (= :string (get-in (kind :census-tracts) [:fields :tract-geom :type]))))

(deftest test-docs
  (is (re-find #"Each row is a candidate\.$" (:doc (kind :candidate-master))))
  (testing "a single-table concept is added to that kind's doc"
    (is (re-find #"^Represents a candidate" (:doc (kind :candidate-master))))))

(deftest test-concepts
  (testing "multi-table concepts become abstract parents"
    (is (= :campaign-finance-transaction (:extends (kind :individual-contributions))))
    (is (= :campaign-finance-transaction (:extends (kind :operating-expenditures))))
    (is (= #{:sub-id :cmte-id :transaction-amt :image-num}
           (set (keys (:fields (kind :campaign-finance-transaction))))))
    (is (= [:purpose] (keys (:fields (kind :operating-expenditures)))))
    (is (= [:committee-master] (keys (:fields (kind :individual-contributions))))
        "only the join reference is left locally"))
  (testing "family membership is by column coverage across schemas"
    (is (= :geographic-area (:extends (kind :state))))
    (is (= :geographic-area (:extends (kind :county))))
    (is (nil? (:extends (kind :census-tracts)))))
  (testing "inherited fields are visible through the schema API"
    (is (contains? (schema/all-fields s :individual-contributions) :transaction-amt)))
  (testing "concepts can be turned off"
    (let [plain (sut/spiderflake->alzabo "test/resources/spiderflake/mini.json" :concepts? false)]
      (is (not (contains? (:kinds plain) :geographic-area)))
      (is (seq (get-in plain [:kinds :individual-contributions :fields]))))))

(deftest test-joins
  (is (= {:type :committee-master}
         (select-keys (get-in (kind :individual-contributions) [:fields :committee-master]) [:type])))
  (is (= 1 (count (filter :unresolved (:joins import-report))))))

;;; VARIANT columns, camelCase names, and the older metadata format (no DDL)

(def ga (sut/spiderflake->alzabo "test/resources/spiderflake/mini-ga.json"))
(defn- gk [k] (get-in ga [:kinds k]))

(deftest test-camel-case
  (is (= #{:full-visitor-id :visit-number :totals :device :hits :notes}
         (set (keys (:fields (gk :ga-sessions))))))
  (is (re-find #"SQL column: `fullVisitorId`" (get-in (gk :ga-sessions) [:fields :full-visitor-id :doc]))))

(deftest test-variant-expansion
  (testing "nested objects and arrays of objects become kinds"
    (is (= {:type :hit :cardinality :many} (select-keys (get-in (gk :ga-sessions) [:fields :hits]) [:type :cardinality])))
    (is (= :device (get-in (gk :ga-sessions) [:fields :device :type])))
    (is (= :boolean (get-in (gk :device) [:fields :is-mobile :type]))))
  (testing "concepts that name a nested key name that kind, and aren't applied again"
    (is (= :session-totals (get-in (gk :ga-sessions) [:fields :totals :type])))
    (is (re-find #"nested JSON object" (:doc (gk :session-totals))))
    (is (= :e-commerce-product (get-in (gk :hit) [:fields :product :type])))
    (is (not-any? #(= "Hit" (:concept %)) (:concepts (:report (meta ga))))))
  (testing "mixed int/float samples widen to :float"
    (is (= :float (get-in (gk :session-totals) [:fields :pageviews :type]))))
  (testing "an empty sample array reuses the nested kind of the same key seen elsewhere"
    (is (= :custom-dimensions (get-in (gk :hit) [:fields :custom-dimensions :type]))))
  (testing "VARIANT with no samples stays a string and says so"
    (is (= :string (get-in (gk :ga-sessions) [:fields :notes :type])))
    (is (re-find #"no sample rows" (get-in (gk :ga-sessions) [:fields :notes :doc])))))

(deftest test-relationship-paths
  (testing "\"is found in TABLE.a.b\" documents and adds nested fields"
    (is (= "The page path of a hit. JSON key: `pagePath`." (get-in (gk :page) [:fields :page-path :doc])))
    (is (= :string (get-in (gk :e-commerce-product) [:fields :product-brand :type]))))
  (testing "conditions that merely mention a path are not docs"
    (is (= "The hit type." (get-in (gk :hit) [:fields :type :doc])))))

(deftest test-self-join-skipped
  (is (= 1 (count (filter :skipped-self-join (:joins (:report (meta ga))))))))

(deftest test-columns-format
  (let [f (get-in ga [:kinds :icd :fields])]
    (is (= {:type :string :doc "The code."} (:code f)))
    (is (= :float (get-in f [:charge :type])))
    (is (= :boolean (get-in f [:is-header :type])))
    (is (= "Diagnosis codes." (get-in ga [:kinds :icd :doc])))))
