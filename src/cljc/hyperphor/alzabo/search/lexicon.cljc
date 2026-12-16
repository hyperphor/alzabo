(ns hyperphor.alzabo.search.lexicon
  (:require [clojure.string :as str]
            [hyperphor.multitool.nlp :as nlp]))
  
(defn add-def-word [dict word def]
  (let [word (str/lower-case word)]
    (assoc dict word (cons def (get dict word '())))))

(defn name-words
  "Words of a name, split at - and _ and camelCase boundaries, plus the whole name."
  [s]
  (distinct (cons s (remove str/blank? (str/split s #"[-_]|(?<=[a-z0-9])(?=[A-Z])")))))

(defn add-def-key [dict key def]
  (reduce (fn [dict word]
            (add-def-word dict word def))
          dict
          (name-words (name key))))

(defn add-def-text [dict text def]
  (if text
    (reduce (fn [dict word]
              (add-def-word dict word def))
            dict
            (nlp/tokens text))
    dict))

(defn- annotation-texts
  "The strings of a kind's :annotations."
  [annotations]
  (mapcat (fn [v] (if (vector? v) v [v])) (vals annotations)))

(defn- instance-dict
  "Index `kindname`'s instances by id and label words and doc text, as ('instance kindname id)."
  [dict kindname instances]
  (reduce (fn [dict inst]
            (let [{:keys [id label doc]} (if (map? inst) inst {:id inst})
                  def (list 'instance kindname id)]
              (-> dict
                  (add-def-key id def)
                  (add-def-text label def)
                  (add-def-text doc def))))
          dict
          instances))

(defn kind-dict [kinds dict]
  (reduce (fn [dict [kindname kinddef]]
            (reduce (fn [dict prop]
                      (-> dict
                          (add-def-key prop (list 'prop kindname prop))
                          (add-def-text (get-in kinddef [:fields prop :doc]) (list 'prop kindname prop))))
                    (as-> dict dict
                      (add-def-key dict kindname (list 'kind kindname))
                      (add-def-text dict (:doc kinddef) (list 'kind kindname))
                      (reduce #(add-def-text %1 %2 (list 'kind kindname)) dict (annotation-texts (:annotations kinddef)))
                      (instance-dict dict kindname (:instances kinddef)))
                    (keys (:fields kinddef))))
          dict
          kinds))

(defn enum-dict [enums dict]
  (reduce (fn [dict [enum {:keys [values]}]]
            (reduce (fn [dict [v doc]]
                      (-> dict
                          (add-def-key v (list 'enum-value enum v doc))
                          (add-def-text doc (list 'enum-value enum v doc)))) 
                    (add-def-key dict enum (list 'enum enum))
                    values))
          dict
          enums))

(defn annotation-property-dict
  "Index each annotation property by name words, label and doc, as ('annotation-prop key)."
  [annotation-properties dict]
  (reduce (fn [dict [k {:keys [doc label]}]]
            (let [def (list 'annotation-prop k)]
              (-> dict
                  (add-def-key k def)
                  (add-def-text label def)
                  (add-def-text doc def))))
          dict
          annotation-properties))

(defn merged-dict [{:keys [kinds enums annotation-properties]}]
  (->> {}
       (kind-dict kinds)
       (enum-dict enums)
       (annotation-property-dict annotation-properties)))

(defn- def-name
  "The name a lexicon entry is for: the kind, field, enum or enum value."
  [[type & params]]
  (name (case type
          (kind enum annotation-prop) (first params)
          (prop enum-value instance) (second params))))

(defn- match-rank
  "0 if def's name starts with prefix, 1 if a word of it does, 2 if only its doc text matched."
  [prefix def]
  (let [n (def-name def)]
    (cond (str/starts-with? (str/lower-case n) prefix) 0
          (some #(str/starts-with? (str/lower-case %) prefix) (name-words n)) 1
          :else 2)))

(def ^:private type-order
  '{kind 0 enum 1 instance 2 prop 3 annotation-prop 4 enum-value 5})

;;; This is a slow algorithm; if the lexicon gets bigger, use a trie or similar data structure
(defn lookup [prefix lexicon]
  (if (empty? prefix)
    []
    (let [prefix (str/lower-case prefix)
          raw (filter (fn [[word defs]]
                        (= prefix (subs word 0 (min (count word) (count prefix)))))
                      lexicon)]
      ;; Entries whose own name matches before those matched only by doc text; then by type, then by name.
      (take 20 (sort-by (juxt #(match-rank prefix %) #(type-order (first %) 9) def-name)
                        (distinct (mapcat identity (vals raw))))))))
