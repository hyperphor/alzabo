(ns hyperphor.alzabo.import.owl-test
  (:require [hyperphor.alzabo.import.owl :as sut]
            [hyperphor.alzabo.schema :as schema]
            [clojure.test :refer :all]))

(def schema (sut/owl->alzabo "test/resources/owl/mini.ofn"))

(deftest test-annotations
  (is (= {:dc11/identifier "MINI:001" :rdfs/seeAlso "Shape"}
         (get-in schema [:kinds :Color :annotations]))
      "annotations not folded into :doc; IRIs compacted")
  (is (nil? (get-in schema [:kinds :Shape :annotations]))))

(deftest test-instances
  (is (= [{:id :green}
          {:id :red :label "red" :doc "Like blood." :values {:complement :green}}]
         (get-in schema [:kinds :Color :instances])))
  (is (schema/validate-schema schema)))
