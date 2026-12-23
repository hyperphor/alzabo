(ns hyperphor.alzabo.render
  "Kind/enum page bodies as hiccup data, shared by static pages (clj) and the single-page pane (cljs).
  Also the graph DOM contract (element ids) and graph edges/adjacency derived from a schema."
  (:require [hyperphor.alzabo.schema :as schema]
            [clojure.string :as s]))

;;; Graph DOM contract, see design/alzabo-ui-revamp.md §4.1

(defn node-id [kind] (str "k__" (name kind)))
(defn rel-id [from field to] (str "r__" (name from) "__" (name field) "__" (name to)))
(defn isa-id [child parent] (str "isa__" (name child) "__" (name parent)))
(defn category-class [category] (str "cat__" (name category)))

(defn term
  "The word the UI uses for `which` (:kind or :kinds) in `schema`: its :terms entry, else \"kind\" or \"kinds\"."
  [schema which]
  (or (get-in schema [:terms which]) (case which :kind "kind" :kinds "kinds")))

(defn capitalized-term
  "`term` with its first letter in upper case."
  [schema which]
  (let [word (term schema which)]
    (str (.toUpperCase (subs word 0 1)) (subs word 1))))

(defn kind-relations
  "[field target cardinality] for each field of `kind` whose type is a kind; tuple components become field0, field1..."
  [kind {:keys [kinds]}]
  (filter (fn [[_ type _]]
            (get kinds type))
          (mapcat (fn [[fname {:keys [cardinality type]}]]
                    (if (vector? type)
                      (map (fn [tuple-component idx]
                             [(keyword (str (name fname) idx)) tuple-component cardinality])
                           type (range))
                      (list [fname type cardinality])))
                  (get-in kinds [kind :fields]))))

(defn in-graph?
  "False for a kind that asks to be left out of the graph (:graph? false)."
  [kinds kind]
  (not (false? (get-in kinds [kind :graph?]))))

(defn graph-edges
  "Graph edges of `schema` as maps of :id :class (\"rel\" or \"isa\") :from :to, plus :field :cardinality on relations."
  [{:keys [kinds] :as schema}]
  (concat
   (for [kind (keys kinds)
         :when (in-graph? kinds kind)
         [field ref cardinality] (kind-relations kind schema)
         :when (in-graph? kinds ref)]
     {:id (rel-id kind field ref) :class "rel" :from kind :to ref :field field :cardinality cardinality})
   (for [kind (keys kinds)
         :when (in-graph? kinds kind)
         parent (schema/get-parents schema kind)
         :when (in-graph? kinds parent)]
     {:id (isa-id kind parent) :class "isa" :from kind :to parent})))

;;; Instance nodes: each kind's named instances drawn beside it, at most :max-instances of them, the rest
;;; summed up in one "more" node. Render options :instances? (default true) and :max-instances (default 15).

(def default-max-instances 15)

(defn instance-node-id [kind i] (str "i__" (name kind) "__" i))
(defn instance-edge-id [kind i] (str "inst__" (name kind) "__" i))

(defn instance-node-kind
  "The kind an instance node id (see instance-node-id) belongs to."
  [id]
  (some-> (re-matches #"i__(.*)__(?:\d+|more)" id) second keyword))

(defn graph-instances
  "Instance nodes of `schema`'s graph, as maps of :id :edge-id :kind :label :doc (:instance, unless it is a
  \"more\" node), for each kind with instances; none if the schema's :render has :instances? false."
  [{:keys [kinds render] :as schema}]
  (let [{:keys [instances? max-instances] :or {instances? true max-instances default-max-instances}} render]
    (when instances?
      (for [[kind {:keys [ghost?]}] kinds
            :when (and (not ghost?) (in-graph? kinds kind))
            :let [insts (schema/instances schema kind)
                  shown (take max-instances insts)
                  more (- (count insts) (count shown))]
            node (concat (map-indexed (fn [i inst]
                                        {:id (instance-node-id kind i) :edge-id (instance-edge-id kind i)
                                         :kind kind :instance inst
                                         :label (schema/instance-name inst) :doc (:doc inst)})
                                      shown)
                         (when (pos? more)
                           [{:id (instance-node-id kind "more") :edge-id (instance-edge-id kind "more")
                             :kind kind :label (str "… " more " more")
                             :doc (str more " more instances of " (name kind))}]))]
        node))))

(defn adjacency
  "{kind {:kinds #{neighbor...} :edges #{element-id...}}} over `graph-edges`; a kind's :edges also hold the
  ids of its instance nodes and their edges, so they light up with it."
  [schema]
  (let [add (fn [m k other id]
              (-> m
                  (update-in [k :kinds] (fnil conj #{}) other)
                  (update-in [k :edges] (fnil conj #{}) id)))
        kind-adjacency (reduce (fn [acc {:keys [id from to]}]
                                 (-> acc (add from to id) (add to from id)))
                               {}
                               (graph-edges schema))]
    (reduce (fn [acc {:keys [id edge-id kind]}]
              (update-in acc [kind :edges] (fnil into #{}) [id edge-id]))
            kind-adjacency
            (graph-instances schema))))

;;; Rendering. `ctx` is {:schema :href (fn [kind-or-enum] url) :index-href url}.

(defn- txt
  [x]
  (if (keyword? x) (name x) (str x)))

(def ^:private url-re #"https?:\S*[^\s.,;:)]")
(def ^:private linkify-re #"https?:\S*[^\s.,;:)]|(?:(?!https?:\S*[^\s.,;:)])[\s\S])+")

(defn linkify
  "Seq of strings and [:a] elements for the URLs in `s`."
  [s]
  (when s
    (for [tok (re-seq linkify-re (str s))]
      (if (re-matches url-re tok) [:a {:href tok} tok] tok))))

(defn kind-link
  [{:keys [schema href]} kind]
  [:a.kind {:href (href kind) :data-kind (name kind)}
   (when-let [icon (get-in schema [:kinds kind :icon])] (str icon " "))
   (name kind)])

(defn type-html
  [ctx type]
  (cond (vector? type) (-> [:span "["]
                           (into (interpose " " (map #(type-html ctx %) type)))
                           (conj "]"))
        (keyword? type) (if (or (get schema/primitives type)
                                (and (= type schema/object-type)
                                     (not (get-in ctx [:schema :kinds type]))))
                          (name type)
                          (kind-link ctx type))
        :else (pr-str type)))

(defn field-spec-html
  [ctx {:keys [type min max]}]
  (if (schema/numeric-primitives type)
    (str (name type) (when min (str [min max])))
    (type-html ctx type)))

(defn- boold [b] (if b "yes" ""))

(def kind-columns
  [{:heading "attribute" :display (fn [_ p] [:span.nowrap (txt (:id p))])}
   {:heading "type" :display field-spec-html}
   {:heading "cardinality" :display (fn [_ p] (some-> (:cardinality p) txt))}
   {:heading "unique?" :display (fn [_ p] (boold (:unique? p)))}
   {:heading "required?" :display (fn [_ p] (boold (:required? p)))}
   {:heading "doc" :display (fn [_ p] (into [:span] (linkify (:doc p))))}
   {:heading "examples" :display (fn [_ p]
                                   (when-let [examples (seq (:examples p))]
                                     [:span.examples (s/join ", " examples)]))}])

(def inverse-columns
  [{:heading "from" :display field-spec-html}
   {:heading "attribute" :display (fn [_ p] [:span.nowrap (txt (:id p))])}
   {:heading "cardinality" :display (fn [_ p] (some-> (:cardinality p) txt))}
   {:heading "required?" :display (fn [_ p] (boold (:required? p)))}
   {:heading "doc" :display (fn [_ p] (into [:span] (linkify (:doc p))))}])

(defn- field-table
  [ctx columns fields]
  [:table.table
   [:thead (into [:tr] (for [col columns] [:th (:heading col)]))]
   (into [:tbody]
         (for [[field props] (sort-by (comp txt first) fields)]
           (into [:tr] (for [col columns]
                         [:td ((:display col) ctx (assoc props :id field))]))))])

(defn- backlink
  [{:keys [index-href]}]
  [:a.az-back {:href index-href} "← schema"])

(defn group-label
  [schema group]
  (or (get-in schema [:groups group :label]) (name group)))

(defn- group-line
  "Which group (a subslice, for ontologies) `kind` is in, linked to that group's graph page."
  [{:keys [schema group-href]} kind]
  (when-let [g (get-in schema [:kinds kind :group])]
    [:div.az-group [:b "Group: "]
     [:a {:href ((or group-href #(str (name %) ".html")) g)} (group-label schema g)]]))

(defn- key-text
  "Annotation or instance-value key as written in the ontology: prefix:localName."
  [k]
  (if (and (keyword? k) (namespace k)) (str (namespace k) ":" (name k)) (txt k)))

(defn- values-list
  "Hiccup for a value or vector of values, separated by `sep`."
  [sep render v]
  (into [:span] (interpose sep (map render (if (vector? v) v [v])))))

(def annotation-properties-file "annotation-properties.html")

(defn annotation-property-href
  "Link to annotation property `k` (a keyword like :skos/scopeNote) on the annotation properties page."
  [k]
  (str annotation-properties-file "#ap-" (subs (str k) 1)))

(defn- annotations-table
  "`known`: the keys that are annotation properties of the schema, which get a link to their entry."
  [annotations known]
  (when (seq annotations)
    [:table.table.table-sm.az-annotations
     (into [:tbody]
           (for [[k v] (sort-by (comp key-text key) annotations)]
             [:tr [:th.nowrap (if (contains? known k)
                                [:a {:href (annotation-property-href k)} (key-text k)]
                                (key-text k))]
              [:td (values-list [:br] #(into [:span] (linkify %)) v)]]))]))

(defn- id-text
  "An instance id as text, keeping a keyword's namespace (viz/column)."
  [id]
  (if (keyword? id) (subs (str id) 1) (str id)))

(defn instance-anchor
  "Element id of an instance's row on its kind's page."
  [id]
  (str "i-" (id-text id)))

(defn instance-link
  "Link to instance `id`: its row on its kind's page (with :instance-href in ctx), else the kind page."
  [{:keys [schema href instance-href]} id]
  (let [kind (get (schema/instance-index schema) id)]
    [:a.az-instance-ref {:href (if instance-href (instance-href kind id) (href kind))
                         :title (str "instance of " (name kind))}
     (id-text id)]))

(defn- instance-value
  "A value of an instance: a link if it is a keyword naming a kind or instance, else text."
  [{:keys [schema] :as ctx} v]
  (cond (not (keyword? v)) (into [:span] (linkify (str v)))
        (get-in schema [:kinds v]) (kind-link ctx v)
        (get (schema/instance-index schema) v) (instance-link ctx v)
        :else (txt v)))

(def ^:private instances-open-max
  "More instances than this are listed collapsed."
  default-max-instances)

(defn instances-table
  [ctx instances]
  [:table.table.table-sm.az-instances
   [:thead [:tr [:th "instance"] [:th "doc"] [:th "values"]]]
   (into [:tbody]
         (for [{:keys [id doc values] :as inst} instances]
           [:tr {:id (instance-anchor id)}
            [:td.nowrap [:b (schema/instance-name inst)]
             (when (:label inst) [:div.az-instance-id (id-text id)])]
            [:td (into [:span] (linkify doc))]
            [:td (for [[k v] (sort-by (comp key-text key) values)]
                   [:div.az-instance-value [:span.az-key (key-text k)] " "
                    (values-list ", " #(instance-value ctx %) v)])]]))])

(defn- instances-section
  [{:keys [schema] :as ctx} kind]
  (let [insts (schema/instances schema kind)
        n (count insts)]
    (when (pos? n)
      (list [:h3 "Instances " [:span.az-count n]]
            (if (> n instances-open-max)
              [:details [:summary (str "Show all " n)] (instances-table ctx insts)]
              (instances-table ctx insts))))))

(defn- used-not-declared? [props k] (false? (get-in props [k :declared?])))

(defn- kind-links
  [ctx kinds]
  (into [:span] (interpose ", " (map #(kind-link ctx %) kinds))))

(defn annotation-properties-summary
  "Compact list of annotation property names, each linking to its entry; undeclared ones in italics."
  [{:keys [schema]}]
  (let [props (:annotation-properties schema)]
    (when (seq props)
      (into [:p.az-annotation-summary]
            (interpose ", "
                       (for [k (sort-by key-text (keys props))]
                         [:a {:href (annotation-property-href k)
                              :class (when (used-not-declared? props k) "az-undeclared")}
                          (key-text k)]))))))

(defn annotation-properties-page
  [{:keys [schema] :as ctx}]
  (let [props (:annotation-properties schema)
        usage (schema/annotation-usage schema)]
    [:div.container.az-page
     (backlink ctx)
     [:h1 "Annotation properties"]
     [:p "Properties that annotate classes and instances (notes, provenance, profiling figures) rather than describe data, "
      "so they are not fields of any kind. Ones marked "
      [:i "used, not declared"]
      " appear in the data, but the loaded ontology does not declare them."]
     [:table.table.table-sm.az-annotation-properties
      [:thead [:tr [:th "property"] [:th "doc"] [:th "domain / range"] [:th "used on"]]]
      (into [:tbody]
            (for [k (sort-by key-text (keys props))
                  :let [{:keys [doc label uri domain range]} (get props k)
                        undeclared? (used-not-declared? props k)
                        {:keys [kinds instances]} (get usage k)]]
              [:tr {:id (str "ap-" (subs (str k) 1)) :class (when undeclared? "az-undeclared")}
               [:th.nowrap (key-text k)
                (when undeclared? [:div.az-note "used, not declared"])]
               [:td (when label [:div [:i label]])
                (into [:span] (linkify doc))
                (when uri [:div.az-uri (txt uri)])]
               [:td (when (seq domain) [:div "domain: " (kind-links ctx domain)])
                (when range [:div "range: " (if (get-in schema [:kinds range]) (kind-link ctx range) (txt range))])]
               [:td (when (seq kinds) [:div "kinds: " (kind-links ctx kinds)])
                (when (seq instances) [:div (count instances) " instance" (when (> (count instances) 1) "s")])]]))]]))

(defn kind-page
  [{:keys [schema] :as ctx} kind]
  (let [{:keys [unique-id label doc icon annotations undefined?]} (get-in schema [:kinds kind])
        parents (schema/get-parents schema kind)
        inherited (schema/inherited-fields schema kind)
        all-fields (schema/all-fields schema kind)]
    [:div.container.az-page
     (backlink ctx)
     [:h1 (when icon [:span.az-icon icon]) (name kind)]
     (when undefined?
       [:div.az-undefined "Not defined in this schema; it is referenced by other kinds."])
     (when doc (into [:div.kind_doc] (linkify doc)))
     (when (seq parents)
       (-> [:div.az-extends [:b "Extends: "]]
           (into (interpose ", " (map #(kind-link ctx %) parents)))))
     (group-line ctx kind)
     (when (seq annotations)
       (list [:h3 "Annotations"] (annotations-table annotations (set (keys (:annotation-properties schema))))))
     (when-let [aps (seq (for [[k {:keys [domain]}] (sort-by (comp key-text key) (:annotation-properties schema))
                               :when (some (set (cons kind (schema/get-ancestors schema kind))) domain)]
                           k))]
       (list [:h3 "Annotation properties for this kind"]
             (into [:p] (interpose ", " (for [k aps] [:a {:href (annotation-property-href k)} (key-text k)])))))
     [:h3 "Fields"]
     (field-table ctx kind-columns
                  (for [[field props] all-fields]
                    [field (if (contains? inherited field)
                             (update props :doc #(str (or % "") " [inherited]"))
                             props)]))
     [:h3 "Inverse Relations"]
     (field-table ctx inverse-columns (get (schema/inverse-fields schema) kind))
     (instances-section ctx kind)
     (when unique-id [:div [:b "Unique ID"] ": " (txt unique-id)])
     (when label [:div [:b "Label"] ": " (txt label)])]))

(defn enum-page
  [{:keys [schema] :as ctx} enum]
  (let [{:keys [values doc]} (get-in schema [:enums enum])]
    [:div.container.az-page
     (backlink ctx)
     [:h1 (name enum)]
     (when doc (into [:div.kind_doc] (linkify doc)))
     [:table.table
      [:thead [:tr [:th "values"] [:th "doc"]]]
      (into [:tbody] (for [[v vdoc] values] [:tr [:td (txt v)] [:td (some-> vdoc txt)]]))]]))
