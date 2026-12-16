(ns hyperphor.alzabo.render-test
  (:require [clojure.test :refer [deftest is]]
            [hyperphor.alzabo.render :as render]))

(deftest test-linkify
  (is (= ["see " [:a {:href "http://a.b/c"} "http://a.b/c"] ", and " [:a {:href "https://x.y"} "https://x.y"] "."]
         (render/linkify "see http://a.b/c, and https://x.y.")))
  (is (= ["no links, just http: and h"] (render/linkify "no links, just http: and h")))
  (is (nil? (render/linkify nil))))

(deftest test-type-html
  (let [ctx {:schema {:kinds {:Person {}}} :href #(str (name %) ".html")}]
    (is (= "string" (render/type-html ctx :string)))
    (is (= "Object" (render/type-html ctx :Object)) ":Object is not linked when no kind has that name")
    (is (= [:a.kind {:href "Person.html" :data-kind "Person"} nil "Person"] (render/type-html ctx :Person)))
    (is (= :a.kind (first (render/type-html (assoc-in ctx [:schema :kinds :Object] {}) :Object)))
        "a kind named :Object takes precedence")))
