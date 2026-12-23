(ns hyperphor.alzabo.search.core
  (:require [reagent.core :as reagent]
            [re-frame.core :as rf]
            [cljs.reader :as reader]
            [goog.object :as gobj]
            [hyperphor.alzabo.render :as render]
            [hyperphor.alzabo.schema :as schema]
            [hyperphor.alzabo.search.graph :as graph]
            [hyperphor.alzabo.search.lexicon :as lex]))

;; Set by schema.js, see hyperphor.alzabo.html/schema-js
(defn get-schema []
  (reader/read-string (gobj/get js/window "alzaboSchema")))

(defn- single-page? []
  (some? (graph/by-id "az-detail")))

(defn- current-group
  "The group this page draws, if the schema is grouped (see hyperphor.alzabo.html/index->html)."
  []
  (some-> (.querySelector js/document ".az-index[data-group]") (.getAttribute "data-group")))

(defn- other-group-page
  "URL of the group page holding `kind`, when that is not the page showing now; else nil."
  [schema kind]
  (let [g (get-in schema [:kinds kind :group])]
    (when (and g (current-group) (not= (name g) (current-group)))
      (str (name g) ".html#" (name kind)))))

(defn- href
  "Link to a kind or enum: hash route on the index (or a group page, for a kind in another group), static page elsewhere."
  [schema kind]
  (cond (not (single-page?)) (str (name kind) ".html")
        (other-group-page schema kind) (other-group-page schema kind)
        :else (str "#" (name kind))))

(defn- navigate! [schema kind]
  (cond (not (single-page?)) (set! (.-href js/location) (str (name kind) ".html"))
        (other-group-page schema kind) (set! (.-href js/location) (other-group-page schema kind))
        :else (set! (.-hash js/location) (name kind))))

(defn- choice-target
  "Kind or enum a search result refers to."
  [[_ target]]
  target)

;;; Highlighting follows hover, then search focus, then the selected kind

(defn- highlight-fx [{:keys [schema adjacency hover focus selected] :as db}]
  (let [kind? #(get-in schema [:kinds %])]
    {:db db
     ::highlight [adjacency (first (filter kind? [hover focus selected])) (when (kind? selected) selected)]}))

(rf/reg-fx
 ::highlight
 (fn [[adjacency center selected]]
   (graph/highlight! adjacency center selected)))

(rf/reg-fx
 ::show-detail
 (fn [kind]
   (when-let [side (.querySelector js/document ".az-side")]
     (if kind
       (.add (.-classList side) "az-has-detail")
       (.remove (.-classList side) "az-has-detail"))
     (set! (.-scrollTop side) 0))
   (when kind
     (graph/set-side-collapsed! false)
     (graph/reveal! kind))))

(rf/reg-event-db
 :initialize
 (fn [_ _]
   (let [schema (get-schema)]
     {:user-string ""
      :schema schema
      :lexicon (lex/merged-dict schema)
      :adjacency (render/adjacency schema)
      :choices []})))

(rf/reg-event-db
 :user-string-change
 (fn [db [_ user-string]]
   (assoc db
          :user-string user-string
          :choices (lex/lookup user-string (:lexicon db))
          :cursor nil)))

(rf/reg-event-fx
 :hover
 (fn [{:keys [db]} [_ kind]]
   (highlight-fx (assoc db :hover kind))))

(rf/reg-event-fx
 :focus
 (fn [{:keys [db]} [_ kind]]
   (highlight-fx (assoc db :focus kind))))

(rf/reg-event-fx
 :move-cursor
 (fn [{:keys [db]} [_ delta]]
   (let [n (count (:choices db))]
     (if (zero? n)
       {:db db}
       (let [cursor (mod (+ (or (:cursor db) (if (pos? delta) -1 0)) delta) n)]
         (highlight-fx (assoc db
                              :cursor cursor
                              :focus (choice-target (nth (:choices db) cursor)))))))))

(rf/reg-event-fx
 :clear-search
 (fn [{:keys [db]} _]
   (highlight-fx (assoc db :user-string "" :choices [] :cursor nil :focus nil))))

(rf/reg-event-fx
 :select
 (fn [{:keys [db]} [_ kind]]
   (-> (highlight-fx (assoc db :selected kind))
       (assoc ::show-detail kind))))

(rf/reg-sub :user-string (fn [db _] (:user-string db)))
(rf/reg-sub :schema (fn [db _] (:schema db)))
(rf/reg-sub :choices (fn [db _] (:choices db)))
(rf/reg-sub :cursor (fn [db _] (:cursor db)))
(rf/reg-sub :selected (fn [db _] (:selected db)))

(defn re-substitute
  "Modeled on re-seq, but returns a list based on substrings, with subfn applied to substrings that match re"
  [re s subfn]
  (let [match-data (re-find re s)
        match-idx (.search s re)
        match-str (if (coll? match-data) (first match-data) match-data)
        post-idx (+ match-idx (max 1 (count match-str)))
        post-match (subs s post-idx)]
    (if match-data
      (lazy-seq (cons (subs s 0 match-idx)
                      (cons (subfn match-data)
                            (when (<= post-idx (count s))
                              (re-substitute re post-match subfn)))))
      (list post-match))))

(defn- regex-quote [s]
  (.replace s (js/RegExp. "[.*+?^${}()|[\\]\\\\]" "g") "\\$&"))

(defn- caseless
  "Regex source matching s in either case, without the i flag (which would spoil camelCase boundaries)."
  [s]
  (apply str (for [c s
                   :let [l (.toLowerCase c) u (.toUpperCase c)]]
               (if (= l u) (regex-quote c) (str "[" l u "]")))))

(defn highlight-name
  "name as hiccup, with each match of typed at a word or camelCase boundary in bold."
  [name typed]
  (when name
    (into [] (cons :span (re-substitute (re-pattern (str "(?:\\b|(?<=[a-z0-9])(?=[A-Z]))" (caseless typed)))
                                        name (fn [match] [:b match]))))))

;;; Also used for enum links, so slightly misnamed
(defn kind-link
  [kind & [body]]
  [:a {:href (href @(rf/subscribe [:schema]) kind)
       :on-click #(rf/dispatch [:clear-search])}
   (or body
       (name kind))])

(defn render-item
  [[type & params] user-string]
  (case type
    kind [:div (render/capitalized-term @(rf/subscribe [:schema]) :kind) " " (kind-link (first params) (highlight-name (name (first params)) user-string))]
    prop [:div "Property " (highlight-name (name (second params)) user-string) " of " (render/term @(rf/subscribe [:schema]) :kind) " "
          (kind-link (first params))
          [:div.doc (highlight-name (get-in @(rf/subscribe [:schema]) [:kinds (first params) :fields (second params) :doc]) user-string)]]
    enum [:div "Enumeration " (kind-link (first params) (highlight-name (name (first params)) user-string))]
    annotation-prop (let [k (first params)
                          ap (get-in @(rf/subscribe [:schema]) [:annotation-properties k])]
                      [:div "Annotation property "
                       [:a {:href (render/annotation-property-href k)
                            :on-click #(rf/dispatch [:clear-search])}
                        (highlight-name (name k) user-string)]
                       (when (false? (:declared? ap)) " (used, not declared)")
                       (when-let [doc (or (:doc ap) (:label ap))] [:div.doc (highlight-name doc user-string)])])
    instance (let [[kind id] params
                   inst (some #(when (= id (:id %)) %) (schema/instances @(rf/subscribe [:schema]) kind))]
               [:div "Instance " (highlight-name (schema/instance-name inst) user-string) " of " (render/term @(rf/subscribe [:schema]) :kind) " "
                (kind-link kind)
                (when-let [doc (:doc inst)] [:div.doc (highlight-name doc user-string)])])
    enum-value [:div "Value "
                (highlight-name (name (second params)) user-string)
                " (" (highlight-name (str (nth params 2)) user-string)
                ") of enumeration "
                (kind-link (first params))]))

(defn- on-search-key [e]
  (case (.-key e)
    "ArrowDown" (do (.preventDefault e) (rf/dispatch [:move-cursor 1]))
    "ArrowUp" (do (.preventDefault e) (rf/dispatch [:move-cursor -1]))
    "Escape" (rf/dispatch [:clear-search])
    "Enter" (let [choices @(rf/subscribe [:choices])
                  choice (nth choices (or @(rf/subscribe [:cursor]) 0) nil)]
              (when choice
                (rf/dispatch [:clear-search])
                (if (= 'annotation-prop (first choice))
                  (set! (.-href js/location) (render/annotation-property-href (choice-target choice)))
                  (navigate! @(rf/subscribe [:schema]) (choice-target choice)))))
    nil))

(defn ui
  []
  [:div.az-search
   [:div
    "search: "
    [:input {:value @(rf/subscribe [:user-string])
             :on-key-down on-search-key
             :on-change (fn [e]
                          (rf/dispatch
                           [:user-string-change (-> e .-target .-value)]))}]]
   (let [user-string @(rf/subscribe [:user-string])
         choices @(rf/subscribe [:choices])
         cursor @(rf/subscribe [:cursor])]
     [:div.popup
      [:div.popuptext {:style {:visibility (if (empty? user-string) "hidden" "visible")}
                       :on-mouse-leave #(rf/dispatch [:focus nil])}
       (if (empty? choices)
         [:div [:h3 "No results"]]
         [:table
          [:tbody
           (for [[i def] (map-indexed vector choices)]
             ^{:key def}
             [:tr {:class (when (= i cursor) "az-cursor")
                   :on-mouse-enter #(rf/dispatch [:focus (choice-target def)])}
              [:td (render-item def user-string)]])]])]])])

(defn detail-pane
  []
  (let [selected @(rf/subscribe [:selected])
        schema @(rf/subscribe [:schema])
        ctx {:schema schema :href #(href schema %) :index-href "#"}]
    (cond (get-in schema [:kinds selected]) (render/kind-page ctx selected)
          (get-in schema [:enums selected]) (render/enum-page ctx selected)
          :else nil)))

(defn- hash-kind
  "Kind or enum named by the location hash, if it names one."
  [schema]
  (let [h (subs (.-hash js/location) 1)
        k (when (seq h) (keyword (js/decodeURIComponent h)))]
    (when (or (get-in schema [:kinds k]) (get-in schema [:enums k]))
      k)))

(defn- plain-click?
  "True unless a modifier or non-primary button asks for the browser's own handling (e.g. new tab)."
  [e]
  (not (or (.-metaKey e) (.-ctrlKey e) (.-shiftKey e) (.-altKey e) (pos? (.-button e)))))

(defn- install-index!
  "Wire the graph and kind lists on the index page to re-frame: hover highlighting, hash-routed clicks."
  []
  (let [svg (graph/by-id "az-graph")
        lists (.querySelector js/document ".az-lists")
        hovered (atom nil)
        hover! (fn [kind] (when (not= kind @hovered)
                            (reset! hovered kind)
                            (rf/dispatch [:hover kind])))
        route! #(rf/dispatch [:select (hash-kind @(rf/subscribe [:schema]))])]
    (when svg
      (graph/install-pan-zoom! svg)
      (.addEventListener svg "mouseover" #(hover! (graph/element-kind (.-target %))))
      (.addEventListener svg "mouseleave" #(hover! nil))
      ;; A click on a node selects its kind; anywhere else (background, edges) clears the selection, undimming
      ;; the graph. A drag-pan never gets here (see graph/install-pan-zoom!).
      (.addEventListener svg "click"
                         (fn [e]
                           (when (plain-click? e)
                             (if-let [kind (graph/element-kind (.-target e))]
                               (do (.preventDefault e)
                                   (navigate! @(rf/subscribe [:schema]) kind))
                               (when (seq (.-hash js/location))
                                 (set! (.-hash js/location) "")))))))
    (graph/install-side-toggle!)
    (when lists
      (.addEventListener lists "mouseover"
                         (fn [e]
                           (let [kind (graph/element-kind (.-target e))]
                             (when (and kind (not= kind @hovered)) (graph/reveal! kind))
                             (hover! kind))))
      (.addEventListener lists "mouseleave" #(hover! nil))
      (.addEventListener lists "click"
                         (fn [e]
                           (when-let [a (and (plain-click? e) (.closest (.-target e) "a.kind[data-kind]"))]
                             (.preventDefault e)
                             (navigate! @(rf/subscribe [:schema]) (keyword (.getAttribute a "data-kind")))))))
    (.addEventListener js/window "hashchange" route!)
    (reagent/render [detail-pane] (graph/by-id "az-detail"))
    (route!)))

(defn- reveal-hash-target!
  "On a static kind page, open the collapsed instance list holding the row the location hash names, and scroll to it."
  []
  (let [h (subs (.-hash js/location) 1)
        el (when (seq h) (.getElementById js/document (js/decodeURIComponent h)))]
    (when-let [details (and el (.closest el "details"))]
      (set! (.-open details) true)
      (.scrollIntoView el))))

(defn ^:export run
  []
  (rf/dispatch-sync [:initialize])
  (reagent/render [ui] (graph/by-id "app"))
  ;; The grouped home page's graph of groups: pan/zoom only (its nodes are plain links)
  (when-let [overview (graph/by-id "az-overview-graph")]
    (graph/install-pan-zoom! overview))
  (if (single-page?)
    (install-index!)
    (do (reveal-hash-target!)
        (.addEventListener js/window "hashchange" reveal-hash-target!))))
