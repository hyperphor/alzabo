(ns hyperphor.alzabo.html-test
  (:require [clojure.test :refer :all]
            [hyperphor.alzabo.schema :as schema]
            [me.raynes.fs :as fs]
            [clojure.string :as s]
            [hyperphor.alzabo.render :as render]
            [hyperphor.alzabo.html :refer :all]))

;;; Basic smoke test
(deftest test-html-gen
  (let [schema (schema/read-schema "test/resources/schema/rawsugar.edn")
        output-path (str (fs/temp-dir "alzabo") "/")]
    (schema->html schema output-path)
    (let [files (map fs/split-ext (fs/list-dir output-path))]
      (is (= #{["index" ".html"]
               ["operation" ".html"]
               ["row" ".html"]
               ["column" ".html"]
               ["file" ".html"]
               ["project" ".html"]
               ["sheet" ".html"]
               ["cell" ".html"]
               ["schema" ".edn"]
               ["schema" ".dot"]
               ["schema.dot" ".svg"]
               ["schema" ".js"]
               ["alzabo" ".css"]
               ["client" ".js"]
               }
             (set files)))
      ;; TODO file contents
      )))

(deftest test-tuples
  (let [schema (schema/read-schema "test/resources/schema/gxp.edn")
        output-path (str (fs/temp-dir "alzabo") "/")]
    (schema->html schema output-path)
    (let [experiment (slurp (str output-path "experiment.html"))]
      ;; Test that type link rendered properly
      (is (re-find (re-pattern "[<a href=\"gene.html\"> float]") experiment)))))


(deftest test-category-clusters
  (let [schema {:title "t" :version "1"
                :categories {:a {:color "#a9cce3" :label "Alpha"} :b {:color "moccasin"}}
                :render {:clusters? true}
                :kinds {:x {:category :a :fields {:y {:type :y}}}
                        :y {:category :b :fields {:name {:type :string}}}
                        :z {:fields {:x {:type :x}}}}}
        output-path (str (fs/temp-dir "alzabo") "/")]
    (schema->html schema output-path)
    (let [dot (slurp (str output-path "schema.dot"))]
      (is (re-find #"subgraph \"cluster_a\" \{\ngraph \[label=\"Alpha\"[^\]]*fillcolor=\"#a9cce340\"" dot))
      (is (re-find #"subgraph \"cluster_b\" \{\ngraph \[label=\"B\"[^\]]*fillcolor=\"white\"[^\n]*\n\"y\";" dot))
      ;; uncategorized kind stays out of every cluster
      (is (not (re-find #"\n\"z\";\n\}" dot))))
    (schema->html (assoc-in schema [:render :clusters?] false) output-path)
    (is (not (re-find #"subgraph" (slurp (str output-path "schema.dot")))))))

(deftest test-category-node-order
  (let [schema {:title "t" :version "1"
                :categories {:b {:color "#ffffff"} :a {:color "#000000"}}
                :kinds {:p {:category :a :fields {}}
                        :q {:category :b :fields {}}
                        :r {:fields {}}
                        :s {:category :b :fields {}}
                        :o {:category :a :fields {}}}}
        output-path (str (fs/temp-dir "alzabo") "/")]
    (schema->html schema output-path)
    (is (= ["r" "q" "s" "o" "p"]                ;uncategorized (:default) first, as in the index
           (map second (re-seq #"(?m)^\"(\w+)\" \[URL" (slurp (str output-path "schema.dot"))))))))

(deftest test-escaping
  (let [schema {:title "t <b>" :version "1"
                :kinds {:x {:doc "<script>alert(1)</script> see https://example.com/a."
                            :fields {:y {:type :y :doc "<img src=x onerror=alert(1)>"}}}
                        :y {:fields {}}}
                :enums {:e {:doc "<script>e</script>" :values {:a "<i>a</i>"}}}}
        output-path (str (fs/temp-dir "alzabo") "/")]
    (schema->html schema output-path)
    (doseq [f ["x.html" "y.html" "e.html" "index.html"]]
      (let [page (slurp (str output-path f))]
        (is (not (re-find #"<script>alert|<img src=x|<script>e<|<i>a</i>|<b>" page)) f)))
    (let [page (slurp (str output-path "x.html"))]
      (is (s/includes? page "&lt;script&gt;alert(1)&lt;/script&gt;"))
      (is (s/includes? page "<a href=\"https://example.com/a\">https://example.com/a</a>.")))
    (is (not (s/includes? (slurp (str output-path "schema.js")) "</script>")))))

(deftest test-graph-dom-contract
  (let [schema {:title "t" :version "1"
                :categories {:c {:color "#ffffff"}}
                :kinds {:a {:category :c :fields {:b {:type :b} :bs {:type [:b :b]}}}
                        :b {:extends :a :fields {}}}}
        output-path (str (fs/temp-dir "alzabo") "/")]
    (schema->html schema output-path)
    (let [index (slurp (str output-path "index.html"))]
      (is (re-find #"<g id=\"k__a\" class=\"node kind cat__c\"" index))
      (is (re-find #"<g id=\"r__a__b__b\" class=\"edge rel\"" index))
      (is (re-find #"<g id=\"r__a__bs1__b\" class=\"edge rel\"" index))
      (is (re-find #"<g id=\"isa__b__a\" class=\"edge isa\"" index))
      (is (re-find #"<svg id=\"az-graph\"\s+viewBox=" index))
      (is (not (re-find #"<\?xml|<!DOCTYPE svg" index))))
    (is (= {:kinds #{:b} :edges #{"r__a__b__b" "r__a__bs0__b" "r__a__bs1__b" "isa__b__a"}}
           (get (render/adjacency schema) :a)))))

(defn- graph-aspect
  "Width / height of the graph in `index`."
  [index]
  (let [[_ w h] (re-find #"viewBox=\"[\d.]+ [\d.]+ ([\d.]+) ([\d.]+)\"" index)]
    (/ (parse-double w) (parse-double h))))

(deftest test-packed-layout
  (let [kinds (merge {:root {:fields {:link {:type :k0}}}}
                     (into {} (for [i (range 40)] [(keyword (str "k" i)) {:extends :root :fields {}}]))
                     (into {} (for [i (range 40)] [(keyword (str "loner" i)) {:fields {}}])))
        schema {:title "t" :version "1" :kinds kinds :render {:taxonomy? true}}
        render (fn [s] (let [out (str (fs/temp-dir "alzabo") "/")]
                         (schema->html s out)
                         (slurp (str out "index.html"))))
        flat (render schema)
        packed (render (assoc-in schema [:render :pack?] true))]
    (is (< (* 4 (graph-aspect packed)) (graph-aspect flat)))
    (is (re-find #"<g id=\"k__loner7\" class=\"node kind cat__default\"" packed))
    (is (re-find #"<g id=\"r__root__link__k0\" class=\"edge rel\"" packed))
    (is (re-find #"<g id=\"isa__k3__root\" class=\"edge isa\"" packed))))

;;; Grouped schemas: a graph page per group, kind pages and search schema for everything
(deftest test-groups
  (let [schema {:title "Grouped"
                :groups {:a {:label "Group A" :doc "The first group" :order 0 :section "S"}
                         :b {:label "Group B" :order 1 :section "S"}}
                :kinds {:Thing {:group :a :fields {}}
                        :Widget {:group :a :extends :Thing :fields {:madeBy {:type :Maker}}}
                        :Maker {:group :b :fields {}}
                        :Gadget {:group :b :extends :Thing :fields {}}
                        :Gizmo {:group :b :fields {:usedBy {:type :Widget} :secret {:type :string}}}}}
        output-path (str (fs/temp-dir "alzabo") "/")]
    (schema->html schema output-path)
    (let [files (set (map fs/base-name (fs/list-dir output-path)))
          a (slurp (str output-path "a.html"))
          b (slurp (str output-path "b.html"))
          widget (slurp (str output-path "Widget.html"))]
      (is (every? files ["index.html" "a.html" "b.html" "a.dot" "b.dot" "Thing.html" "Maker.html" "schema.js"]))
      (testing "a group page draws its own kinds, and kinds of other groups it is linked to as ghosts"
        (is (re-find #"data-group=\"a\"" a))
        (is (re-find #"k__Widget" a))
        (is (re-find #"k__Maker" a))                    ;Widget's madeBy points at it
        (is (re-find #"r__Widget__madeBy__Maker" a))
        (is (not (re-find #"<tr data-kind=\"Maker\"" a)) "ghosts are not listed")
        (is (re-find #"r__Gizmo__usedBy__Widget" a) "a link into the group from another group's kind")
        (is (not (re-find #"secret" a)) "a ghost keeps only its fields into the group")
        (is (re-find #"k__Thing" b))                    ;Gadget's parent, drawn as a ghost
        (is (not (re-find #"<tr data-kind=\"Thing\"" b)) "ghosts are not listed"))
      (testing "kind pages name their group and link back to its page"
        (is (re-find #"Group: </b><a href=\"a.html\">Group A" widget))
        (is (re-find #"href=\"a.html\">← schema" widget))))))

(deftest test-overview-legend
  (let [schema {:title "Grouped"
                :categories {:default {:color "#111111"} :x {:label "Layer X" :color "#111111"}}
                :groups {:a {:label "Group A" :order 0 :color "#111111"}
                         :b {:label "Group B" :order 1 :color "#111111"}
                         :c {:label "Group C" :order 2 :color "#222222"}}
                :kinds {:A {:group :a :fields {}} :B {:group :b :fields {}} :C {:group :c :fields {}}}}
        output-path (str (fs/temp-dir "alzabo") "/")]
    (schema->html schema output-path)
    (let [index (slurp (str output-path "index.html"))
          items (map second (re-seq #"legend-swatch[^>]*></span>([^<]*)</span>" index))]
      (is (re-find #"id=\"az-overview-graph\"" index))
      (is (= ["Layer X" "Group C"] items) "one swatch per color: a category's color by its label, else the groups'"))))

;;; Annotations and named instances
(deftest test-annotations-and-instances
  (let [schema {:title "t" :version "1"
                :kinds {:Planet {:doc "A planet."
                                 :annotations {:skos/scopeNote ["Not dwarf planets." "See https://iau.org/x"]
                                               :dc/source "IAU"}
                                 :fields {}
                                 :instances [:Mercury
                                             {:id :Earth :label "Earth" :doc "Home."
                                              :values {:orbits :Sun :moons ["Moon"] :neighbor :Mercury}}]}
                        :Star {:fields {} :instances (vec (for [i (range 20)] (keyword (str "star" i))))}
                        :Sun-like {:fields {}}}}
        output-path (str (fs/temp-dir "alzabo") "/")]
    (schema->html (assoc-in schema [:kinds :Star :instances 0] :Sun) output-path)
    (let [planet (slurp (str output-path "Planet.html"))
          star (slurp (str output-path "Star.html"))
          index (slurp (str output-path "index.html"))]
      (testing "kind page shows annotations, with URLs linked"
        (is (re-find #"<th class=\"nowrap\">skos:scopeNote</th><td><span><span>Not dwarf planets.</span><br><span>See <a href=\"https://iau.org/x\">" planet))
        (is (s/includes? planet "dc:source")))
      (testing "kind page lists instances; values naming instances or kinds are links"
        (is (re-find #"<tr id=\"i-Earth\">" planet))
        (is (re-find #"<tr id=\"i-Mercury\">" planet))
        (is (re-find #"<a class=\"az-instance-ref\" href=\"Star.html#i-Sun\"[^>]*>Sun</a>" planet))
        (is (re-find #"<a class=\"az-instance-ref\" href=\"Planet.html#i-Mercury\"" planet))
        (is (not (re-find #"<details>" planet)) "a few instances are listed open")
        (is (re-find #"<details><summary>Show all 20</summary>" star) "many are collapsed"))
      (testing "index lists instances under their kind, collapsed"
        (is (re-find #"<details class=\"az-instance-list\"><summary>2 instances</summary>Mercury, Earth</details>" index)))
      (testing "graph draws instance nodes, capped with a 'more' node"
        (is (re-find #"<g id=\"i__Planet__1\" class=\"node instance\"" index))
        (is (re-find #"<g id=\"inst__Planet__1\" class=\"edge inst\"" index))
        (is (re-find #"<g id=\"i__Star__14\" class=\"node instance\"" index))
        (is (not (re-find #"i__Star__15\"" index)))
        (is (re-find #"<g id=\"i__Star__more\" class=\"node instance more\"" index))
        (is (s/includes? index "… 5 more")))
      (is (= #{"i__Planet__0" "inst__Planet__0" "i__Planet__1" "inst__Planet__1"}
             (:edges (get (render/adjacency schema) :Planet)))
          "a kind's instance nodes light up with it"))
    (testing ":instances? false leaves them out of the graph"
      (schema->html (assoc-in schema [:render :instances?] false) output-path)
      (is (not (s/includes? (slurp (str output-path "index.html")) "i__Planet__0"))))
    (is (schema/validate-schema schema))))

(deftest test-undefined-kind
  (let [schema {:title "t" :version "1"
                :kinds {:a {:fields {:b {:type :b}}}
                        :b {:undefined? true :doc "Referenced only." :fields {}}}}
        output-path (str (fs/temp-dir "alzabo") "/")]
    (schema->html schema output-path)
    (let [index (slurp (str output-path "index.html"))
          dot (slurp (str output-path "schema.dot"))]
      (testing "undefined kinds are marked in the graph: extra class, dashed grey italic"
        (is (re-find #"<g id=\"k__b\" class=\"node kind cat__default undefined\"" index))
        (is (re-find #"<g id=\"k__a\" class=\"node kind cat__default\"" index))
        (is (re-find #"(?s)\"b\" \[[^\]]*style=\"dashed,filled\"" dot))
        (is (re-find #"Helvetica-Oblique" dot))))
    (testing "the kind page says so; defined kinds' pages don't"
      (is (re-find #"az-undefined" (slurp (str output-path "b.html"))))
      (is (not (re-find #"az-undefined" (slurp (str output-path "a.html"))))))))

(deftest test-kind-left-out-of-graph
  (let [schema {:title "t" :version "1"
                :kinds {:a {:fields {:n {:type :string}}}
                        :hidden {:graph? false :fields {:h {:type :a}}}
                        :child {:extends :hidden :fields {}}}}
        output-path (str (fs/temp-dir "alzabo") "/")]
    (schema->html schema output-path)
    (let [index (slurp (str output-path "index.html"))
          dot (slurp (str output-path "schema.dot"))]
      (testing "no node and no edges for a :graph? false kind"
        (is (re-find #"id=\"k__a\"" index))
        (is (not (re-find #"k__hidden" index)))
        (is (not (re-find #"hidden" dot)))
        (is (not (re-find #"r__hidden|isa__child__hidden" index))))
      (testing "but it still has a page, and is searchable"
        (is (.exists (clojure.java.io/file output-path "hidden.html")))
        (is (re-find #"hidden" (slurp (str output-path "schema.js"))))))))

(deftest test-annotation-properties-page
  (let [schema {:title "t" :version "1"
                :annotation-properties {:a/note {:doc "A note." :label "note" :uri "http://x/a#note" :domain [:k]}
                                        :skos/scopeNote {:uri "http://x/skos#scopeNote" :declared? false}}
                :kinds {:k {:annotations {:skos/scopeNote "Scope." :other/thing "x"}
                            :instances [{:id :i1 :values {:skos/scopeNote "inst" :ordinary "v"}}]
                            :fields {:n {:type :string}}}}}
        output-path (str (fs/temp-dir "alzabo") "/")]
    (schema->html schema output-path)
    (let [page (slurp (str output-path "annotation-properties.html"))
          kind (slurp (str output-path "k.html"))
          index (slurp (str output-path "index.html"))]
      (testing "a page lists them, with anchors; undeclared ones are marked"
        (is (re-find #"id=\"ap-a/note\"" page))
        (is (re-find #"<tr[^>]*id=\"ap-skos/scopeNote\"[^>]*>" page))
        (is (re-find #"<tr[^>]*az-undeclared[^>]*id=\"ap-skos/scopeNote\"|<tr[^>]*id=\"ap-skos/scopeNote\"[^>]*az-undeclared" page))
        (is (not (re-find #"<tr[^>]*id=\"ap-a/note\"[^>]*az-undeclared|<tr[^>]*az-undeclared[^>]*id=\"ap-a/note\"" page)))
        (is (re-find #"used, not declared" page))
        (is (re-find #"A note\." page))
        (is (re-find #"1 instance" page) "usage counts the instance that has the value"))
      (testing "a kind's annotation keys link to their entry, if they have one"
        (is (re-find #"href=\"annotation-properties.html#ap-skos/scopeNote\"" kind))
        (is (not (re-find #"annotation-properties.html#ap-other/thing" kind))))
      (testing "a kind page lists annotation properties whose domain includes it"
        (is (re-find #"Annotation properties for this kind" kind))
        (is (re-find #"annotation-properties.html#ap-a/note" kind)))
      (testing "the home page links to the page and lists the properties"
        (is (re-find #"href=\"annotation-properties.html\"" index))
        (is (re-find #"annotation-properties.html#ap-a/note" index)))
      (testing "they are in the search data, not in the graph"
        (is (re-find #"a/note" (slurp (str output-path "schema.js"))))
        (is (not (re-find #"k__a|ap-a" (slurp (str output-path "schema.dot")))))))
    (testing "a schema with none writes no page"
      (let [out (str (fs/temp-dir "alzabo") "/")]
        (schema->html {:title "t" :version "1" :kinds {:k {:fields {}}}} out)
        (is (not (.exists (clojure.java.io/file out "annotation-properties.html"))))))))

(deftest test-schema->svg
  (let [schema {:kinds {:Animal {:doc "a thing"}
                        :Dog {:extends :Animal :node-attrs {:penwidth "3" :color "#1a7f37"}}}
                :render {:orientation :vertical :taxonomy? true :instances? false}}
        svg (schema->svg schema)]
    (testing "an SVG string, with a node per kind and no file written"
      (is (s/starts-with? svg "<?xml"))
      (is (re-find #"<svg" svg))
      (is (every? #(s/includes? svg %) ["Animal" "Dog"])))
    (testing "the node attributes of a kind reach the drawing"
      (is (s/includes? svg "#1a7f37")))))

(deftest test-terms
  (let [schema {:title "Termed"
                :terms {:kind "concept" :kinds "concepts"}
                :groups {:a {:label "Group A" :order 0}}
                :kinds {:Thing {:group :a :fields {}}}}
        output-path (str (fs/temp-dir "alzabo") "/")]
    (schema->html schema output-path)
    (is (re-find #"<h2>Concepts</h2>" (slurp (str output-path "a.html"))))
    (is (re-find #"reach every concept in every group" (slurp (str output-path "index.html"))))))

(deftest test-field-label
  (let [schema {:title "Labelled" :render {:edge-labels? true}
                :kinds {:A {:fields {:makes-B {:type :B :label "makes"} :owns {:type :B}}}
                        :B {:fields {}}}}
        output-path (str (fs/temp-dir "alzabo") "/")]
    (schema->html schema output-path)
    (let [dot (slurp (str output-path "schema.dot"))]
      (is (re-find #"xlabel=\" makes\"" dot) "a field's :label is its edge label")
      (is (re-find #"xlabel=\" owns\"" dot) "without one, the field's name is"))))
