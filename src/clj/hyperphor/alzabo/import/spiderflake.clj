(ns hyperphor.alzabo.import.spiderflake
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [hyperphor.alzabo.generate.schema-gen :as sg]))

;;; Convert Spider 2 (Snowflake) database metadata files, e.g. FEC.json, to Alzabo schemas.
;;; See design/spiderflake.md.
;;;
;;; The metadata describes heavily sharded databases (CN20, CANDIDATE_2020, one table per state, ...).
;;; Logical tables are given by the file's `partitioning` entries; each names a representative
;;; physical table (`same_columns_as`). Other physical tables join a logical table when they share its
;;; name family or an exact column list. Types come from the DDL. Docs come from `schemas.*.overview`,
;;; `partitioning`, `table_details` and `concepts`. `joins` become reference fields.
;;; `concepts` that cover several logical tables become abstract parent kinds (see `concept-kinds`).

;;; ---------------------------------------------------------------- helpers

(defn- kw
  [s]
  (keyword (-> s str/lower-case (str/replace #"[^a-z0-9]+" "-") (str/replace #"^-+|-+$" ""))))

(defn- clean
  [s]
  (some-> s str/trim (str/replace #"\s+" " ")))

(defn- ddl-type
  "Snowflake column type (as it appears in DDL) to Alzabo primitive."
  [t]
  (let [t (str/upper-case t)]
    (cond (re-find #"^(VARCHAR|TEXT|STRING|CHAR)" t) :string
          (re-find #"^(NUMBER|DECIMAL|NUMERIC|INT|BIGINT|SMALLINT)" t)
          (if (re-find #"\(\d+,\s*[1-9]\d*\)" t) :float :long)
          (re-find #"^(FLOAT|DOUBLE|REAL)" t) :float
          (= t "BOOLEAN") :boolean
          (re-find #"^(DATE|TIME)" t) :instant
          :else :string)))                ;BINARY (the geography columns), VARIANT etc.

(defn parse-ddl
  "Ordered [[column-name type] ...] from a Snowflake `create table` statement."
  [ddl]
  (vec (for [[_ col t] (re-seq #"(?m)^\s*\"([^\"]+)\"\s+([A-Z_]+(?:\([^)]*\))?)" (or ddl ""))]
         [col (ddl-type t)])))

(defn- family
  "A physical table's name with year/cycle/period digits removed: CN20 -> CN, STATE_2018_5YR -> STATE."
  [table]
  (str/replace table #"_?\d+(YR)?" ""))

(defn- pattern-key
  "Normalizes an overview key or a naming_pattern so the two can be compared."
  [s]
  (-> s
      (str/replace #"\{[^}]*\}|STATE_OR_TERRITORY|YYYY|CYCLE|PERIOD|YEAR" "")
      (str/replace #"_+" "_")
      (str/replace #"^_|_$" "")))

;;; ---------------------------------------------------------------- logical tables

(defn- physical-tables
  "{table-name {:schema :columns [[col type]...] :row-count :doc}} across all schemas."
  [db]
  (into {}
        (for [[sname sdef] (get db "schemas")
              [t tdef] (get sdef "tables")]
          [t {:schema sname
              :columns (parse-ddl (get tdef "DDL"))
              :row-count (get tdef "row_count")
              :doc (get-in tdef ["table_details" "description"])}])))

(defn- split-partition-key
  "FEC_CANDIDATE_MASTER -> [\"FEC\" \"CANDIDATE_MASTER\"], using the known schema names."
  [db k]
  (let [s (->> (keys (get db "schemas"))
               (filter #(str/starts-with? k (str % "_")))
               (sort-by count >)
               first)]
    [s (subs k (inc (count s)))]))

(defn- group-tables
  "Partition physical tables into logical groups: [{:partition key-or-nil :tables [names]}].
   Union-find over (1) same schema and name family, then (2) identical column list. A merge never joins
   two different partitions, so ACS geography levels with identical columns stay separate."
  [db tables]
  (let [parts (get db "partitioning")
        parent (atom (into {} (map (fn [t] [t t]) (keys tables))))
        part-of (atom (into {} (for [[pk {:strs [same_columns_as]}] parts
                                     :when (contains? tables same_columns_as)]
                                 [same_columns_as pk])))
        find* (fn find* [t] (let [p (@parent t)] (if (= p t) t (find* p))))
        union! (fn [a b]
                 (let [ra (find* a) rb (find* b)
                       pa (@part-of ra) pb (@part-of rb)]
                   (when (and (not= ra rb) (not (and pa pb (not= pa pb))))
                     (swap! parent assoc rb ra)
                     (when pb (swap! part-of assoc ra pb)))))
        names (sort (keys tables))
        merge-by (fn [f] (doseq [g (vals (group-by f names)), t (rest g)] (union! (first g) t)))]
    ;; tables matching a partition's naming pattern (CENSUS_TRACTS_{STATE_OR_TERRITORY}) belong to it
    (doseq [[_ {:strs [naming_pattern same_columns_as]}] parts
            :when (and naming_pattern (contains? tables same_columns_as))
            :let [re (->> (str/split naming_pattern #"\{[^}]*\}" -1)
                          (map #(java.util.regex.Pattern/quote %))
                          (str/join "[A-Z0-9_]+")
                          (#(re-pattern (str "^" % "$"))))
                  schema (:schema (tables same_columns_as))]
            t names
            :when (and (= schema (:schema (tables t))) (re-find re t))]
      (union! same_columns_as t))
    (merge-by (fn [t] [(:schema (tables t)) (family t)]))
    (merge-by (fn [t] [(:schema (tables t)) (mapv first (:columns (tables t)))]))
    (for [[root ts] (group-by find* names)]
      {:partition (@part-of (find* root)) :tables (vec ts)})))

;;; ---------------------------------------------------------------- docs

(defn- overview-entries
  "{[schema normalized-key] {:doc :columns {col doc}}}"
  [db]
  (into {}
        (for [[sname sdef] (get db "schemas")
              [k v] (get sdef "overview")]
          [[sname (pattern-key k)] {:doc (get v "description") :columns (get v "columns")}])))

(defn- column-doc-pool
  "{schema {col doc}}: a documented column documents same-named columns elsewhere in its schema."
  [db]
  (into {}
        (for [[sname sdef] (get db "schemas")]
          [sname (into {} (mapcat #(get % "columns") (vals (get sdef "overview"))))])))

(defn- concept-info
  "{concept-name {:text :columns #{backticked column names} :refs #{backticked TABLE or SCHEMA.TABLE}}}"
  [db]
  (into {}
        (for [[n text] (get db "concepts")
              :let [ticks (map second (re-seq #"`([^`]+)`" text))]]
          [n {:text text
              :columns (set (filter #(re-matches #"[a-z][a-z0-9_]*" %) ticks))
              :refs (set (filter #(re-matches #"[A-Z][A-Z0-9_.{}]*" %) ticks))}])))

;;; ---------------------------------------------------------------- kinds

(defn- union-columns
  "Columns of all tables in the group, first-seen order, representative first. [[col type]...]"
  [tables rep-table names]
  (->> (cons rep-table (remove #{rep-table} names))
       (mapcat #(:columns (tables %)))
       (reduce (fn [[seen out] [c :as col]]
                 (if (seen c) [seen out] [(conj seen c) (conj out col)]))
               [#{} []])
       second))

(defn- build-kinds
  "One kind per logical table. Returns {kind-name {:kind def :tables [...] :schema s :partition pk}}."
  [db tables]
  (let [parts (get db "partitioning")
        overviews (overview-entries db)
        pool (column-doc-pool db)
        details (get db "table_details")
        groups (for [{:keys [partition] :as g} (group-tables db tables)
                     :let [rep-table (or (get-in parts [partition "same_columns_as"]) (first (:tables g)))
                           schema (:schema (tables rep-table))]]
                 (assoc g
                        :rep-table rep-table
                        :schema schema
                        :name (if partition
                                (let [pat (get-in parts [partition "naming_pattern"])]
                                  (if pat
                                    (str/replace (pattern-key pat) #"_\d+YR$" "")
                                    (second (split-partition-key db partition))))
                                (->> (:tables g) (map family) (sort-by count >) first))))
        freq (frequencies (map :name groups))]
    (into (sorted-map)
          (for [{:keys [partition rep-table schema name] ts :tables} groups
                :let [kind (if (> (freq name) 1) (kw (str schema "_" name)) (kw name))
                      pattern (get-in parts [partition "naming_pattern"])
                      ov (get overviews [schema (some-> pattern pattern-key)])
                      cols (union-columns tables rep-table ts)
                      n (count ts)
                      present (frequencies (mapcat #(map first (:columns (tables %))) ts))
                      doc (clean (or (:doc ov)
                                     (get-in parts [partition "description"])
                                     (get-in details [partition "description"])
                                     (some (comp :doc tables) ts)))]]
            [kind
             {:schema schema
              :partition partition
              :tables ts
              :columns cols
              :def (cond-> {:category (kw schema)
                            :fields (into (array-map)
                                          (for [[col type] cols
                                                :let [d (clean (or (get (:columns ov) col)
                                                                   (get-in pool [schema col])))
                                                      d (cond-> d
                                                          (< (present col) n)
                                                          (str (when d " ") "(Present in only some of the physical tables.)"))]]
                                            [(kw col) (cond-> {:type type} d (assoc :doc d))]))
                            :spiderflake/source (cond-> {:schema schema
                                                         :tables ts
                                                         :row-count (reduce + (keep (comp :row-count tables) ts))}
                                                  pattern (assoc :pattern pattern))}
                     doc (assoc :doc doc))}]))))

;;; ---------------------------------------------------------------- joins -> references

(defn- parse-join
  "[from-table from-col to-table to-col] from `... FROM A JOIN B ON A.X = B.Y`, or nil."
  [sql]
  (when-let [[_ a b a2 ac b2 bc] (re-find #"(?i)FROM\s+(\w+)\s+JOIN\s+(\w+)\s+ON\s+(\w+)\.(\w+)\s*=\s*(\w+)\.(\w+)" sql)]
    (let [flip? (= (str/upper-case a2) (str/upper-case b))]
      (if flip?
        [b bc a ac]   ;ON clause lists the right table first; keep FROM table as the source
        [a ac b bc]))))

(defn- add-join-references
  "Add a reference field to the source kind for each parseable entry of `joins`. Returns [kinds report]."
  [db kinds]
  (let [table->kind (into {} (for [[k {:keys [tables]}] kinds, t tables] [(str/upper-case t) k]))]
    (reduce
     (fn [[kinds report] {:strs [sql description]}]
       (let [[ft fc tt tc :as j] (some-> sql parse-join)
             from (some-> ft str/upper-case table->kind)
             to (some-> tt str/upper-case table->kind)]
         (if-not (and j from to (not= from to))
           [kinds (conj report {:unresolved sql})]
           (let [fname (let [n (kw (str/replace fc #"_(id|geoid)$" ""))]
                         (if (contains? (get-in kinds [from :def :fields]) to) n to))
                 fname (if (contains? (get-in kinds [from :def :fields]) fname) (kw (str (name fname) "-ref")) fname)]
             [(assoc-in kinds [from :def :fields fname]
                        {:type to
                         :doc (str "Reference to " (name to) ", joining " (str/lower-case fc) " to "
                                   (str/lower-case tc) "."
                                   (when-let [d (clean description)] (str " " d)))})
              (conj report {:reference [from fname to]})]))))
     [kinds []]
     (get db "joins"))))

;;; ---------------------------------------------------------------- concepts

(defn- concept-members
  "Which kinds belong to a concept.
   (a) Anchored: kinds whose naming pattern (or whole schema, or schema.table) the concept text names.
   (b) If a concept anchors 0 or >= 2 kinds, it is a family: any kind in the anchored kinds' schemas
       (or in any schema if none anchored) that has >= 80% of the concept's backticked columns joins.
   A concept anchoring exactly one kind just documents that kind."
  [db kinds {:keys [columns refs]}]
  (let [parts (get db "partitioning")
        schema-names (set (keys (get db "schemas")))
        patterns (set (for [r refs, :when (not (schema-names r))]
                        (pattern-key (last (str/split r #"\.")))))
        schemas (set (filter schema-names refs))
        anchored (set (for [[k {:keys [partition schema tables]}] kinds
                            :let [pat (some-> (get-in parts [partition "naming_pattern"]) pattern-key)]
                            :when (or (and pat (patterns pat))
                                      (some patterns tables))]
                        k))
        ;; a bare schema mention ("various `FEC` tables") only limits where family members are sought
        eligible (let [ss (into schemas (map #(:schema (kinds %)) anchored))]
                   (if (seq ss) ss (set (map :schema (vals kinds)))))
        coverage (fn [k] (let [have (set (map first (:columns (kinds k))))]
                           (/ (count (set/intersection columns have)) (max 1 (count columns)))))]
    (if (= 1 (count anchored))
      anchored
      (into anchored
            (for [[k {:keys [schema]}] kinds
                  :when (and (eligible schema) (seq columns) (>= (coverage k) 4/5))]
              k)))))

(defn- concept-kinds
  "Apply concepts. Single-member concepts add their prose to the kind's doc. Multi-member concepts become an
   abstract parent kind holding the columns (same name and type) common to all members; members `:extends` it.
   Returns [kinds report]."
  [db kinds]
  (let [info (concept-info db)]
    (reduce
     (fn [[kinds report] [cname cinfo]]
       (let [members (sort (concept-members db kinds cinfo))
             text (clean (:text cinfo))]
         (cond
           (empty? members) [kinds (conj report {:concept cname :members []})]

           (= 1 (count members))
           [(update-in kinds [(first members) :def :doc] #(str/join " " (remove nil? [text %])))
            (conj report {:concept cname :members (vec members)})]

           :else
           (let [common (->> members
                             (map #(set (map first (:columns (kinds %)))))
                             (apply set/intersection))
                 parent (kw (str/replace cname #"\s*\([^)]*\)" ""))
                 first-fields (get-in kinds [(first members) :def :fields])
                 common-cols (filter (comp common first) (:columns (kinds (first members))))
                 ;; keep a column common only if every member agrees on its type
                 agree? (fn [[col type]]
                          (every? #(= type (get (into {} (:columns (kinds %))) col)) members))
                 common-cols (filter agree? common-cols)
                 common-kws (set (map (comp kw first) common-cols))
                 schemas (set (map #(:schema (kinds %)) members))]
             [(as-> kinds ks
                (assoc ks parent {:schema (first schemas) :abstract? true :tables [] :columns (vec common-cols)
                                  :def (cond-> {:doc text
                                                :fields (into (array-map)
                                                              (for [[col _] common-cols
                                                                    :let [f (get first-fields (kw col))]]
                                                                [(kw col) f]))}
                                         (= 1 (count schemas)) (assoc :category (kw (first schemas))))})
                (reduce (fn [ks m]
                          (-> ks
                              (update-in [m :def :fields] #(apply dissoc % common-kws))
                              (assoc-in [m :def :extends] parent)))
                        ks members))
              (conj report {:concept cname :parent parent :members (vec members)
                            :common-columns (count common-cols)})]))))
     [kinds []]
     info)))

;;; ---------------------------------------------------------------- top level

(defn- categories
  [db kinds]
  (let [used (distinct (map :schema (vals kinds)))]
    (into (array-map)
          (map (fn [s color]
                 [(kw s) {:label s
                          :doc (clean (get-in db ["schemas" s "analysis"]))
                          :color color}])
               used (cycle sg/category-palette)))))

(defn- explanation
  [db]
  (vec (concat
        (for [k ["overview" "purpose"] :let [t (get db k)] :when t] [:p (clean t)])
        [[:h3 "Glossary"]
         (into [:dl]
               (mapcat (fn [[abbr full]] [[:dt abbr] [:dd full]]))
               (sort (get db "vocabulary")))])))

(defn read-db [file]
  (with-open [r (io/reader file)]
    (json/read r)))

(defn spiderflake->alzabo
  "Read a Spider 2 database metadata file (e.g. FEC.json) and return an Alzabo schema.
   The import report (concept membership, unresolved joins) is attached as metadata, key :report.
   Options: :concepts? (default true) make abstract kinds from concepts."
  [file & {:keys [concepts?] :or {concepts? true}}]
  (let [db (read-db file)
        tables (physical-tables db)
        kinds (build-kinds db tables)
        [kinds join-report] (add-join-references db kinds)
        [kinds concept-report] (if concepts? (concept-kinds db kinds) [kinds []])
        kinds (into (sorted-map) kinds)]
    (with-meta
      {:title (str (get db "name") " (" (get db "description") ")")
       :version "1.0"
       :kinds (into (sorted-map) (map (fn [[k v]] [k (:def v)])) kinds)
       :categories (categories db kinds)
       :explanation (explanation db)}
      {:report {:groups (into (sorted-map) (for [[k v] kinds :when (seq (:tables v))] [k (:tables v)]))
                :joins join-report
                :concepts concept-report
                :physical-tables (count tables)
                :kinds (count kinds)}})))

(defn write-site!
  "Import `file` and write the Alzabo schema (alzabo-schema.edn) and an HTML doc site into `out-dir`.
   Returns the schema."
  [file out-dir]
  (let [write-schema (requiring-resolve 'hyperphor.alzabo.output/write-schema)
        schema->html (requiring-resolve 'hyperphor.alzabo.html/schema->html)
        schema (spiderflake->alzabo file)]
    (write-schema schema (str (io/file out-dir "alzabo-schema.edn")))
    (schema->html schema (str out-dir "/"))
    schema))
