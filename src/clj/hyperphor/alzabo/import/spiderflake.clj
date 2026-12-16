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
  "Keyword from a table/column/concept name: camelCase and snake_case both become kebab-case."
  [s]
  (keyword (-> s
               (str/replace #"([a-z0-9])([A-Z])" "$1-$2")
               (str/replace #"([A-Z]+)([A-Z][a-z])" "$1-$2")
               str/lower-case
               (str/replace #"[^a-z0-9]+" "-")
               (str/replace #"^-+|-+$" ""))))

(defn- clean
  [s]
  (some-> s str/trim (str/replace #"\s+" " ")))

(defn- ddl-type
  "Snowflake column type (as it appears in DDL) to Alzabo primitive."
  [t]
  (let [t (str/upper-case t)]
    (cond (re-find #"^(VARCHAR|TEXT|STRING|CHAR)" t) :string
          (re-find #"^(NUMBER|DECIMAL|NUMERIC|INT|BIGINT|SMALLINT)" t)
          (if (re-find #"[(\[]\d+,\s*[1-9]\d*[)\]]" t) :float :long)
          (re-find #"^(FLOAT|DOUBLE|REAL)" t) :float
          (= t "BOOLEAN") :boolean
          (re-find #"^(DATE|TIME)" t) :instant
          :else :string)))                ;BINARY (the geography columns), VARIANT etc.

(defn- parse-ddl-raw
  "Ordered [[column-name type snowflake-type] ...]"
  [ddl]
  (vec (for [[_ col t] (re-seq #"(?m)^\s*\"([^\"]+)\"\s+([A-Z_]+(?:\([^)]*\))?)" (or ddl ""))]
         [col (ddl-type t) t])))

(defn parse-ddl
  "Ordered [[column-name type] ...] from a Snowflake `create table` statement."
  [ddl]
  (mapv (fn [[c t]] [c t]) (parse-ddl-raw ddl)))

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

(defn- variant-samples
  "{variant-column [parsed JSON value ...]} from a table's sample rows. VARIANT values arrive as JSON text."
  [variants rows]
  (when (seq variants)
    (into {}
          (for [c variants]
            [c (vec (for [r rows
                          :let [v (get r c)]
                          :when (some? v)
                          :let [v (if (and (string? v) (re-find #"^\s*[\[{]" v))
                                    (try (json/read-str v) (catch Exception _ ::bad))
                                    v)]
                          :when (not= v ::bad)]
                      v))]))))

(defn- physical-tables
  "{table-name {:schema :columns [[col type]...] :row-count :doc}} across all schemas."
  [db]
  (into {}
        (for [[sname sdef] (get db "schemas")
              [t tdef] (get sdef "tables")]
          [t (let [cols (get tdef "columns")
                   raw (if (get tdef "DDL")
                         (parse-ddl-raw (get tdef "DDL"))
                         (vec (for [k (keys cols)
                                    :let [[_ c ty] (re-find #"^(.*):([^:]+)$" k)]
                                    :when c]
                                [c (ddl-type ty) ty])))
                   col-docs (into {} (for [[k v] cols
                                           :let [[_ c] (re-find #"^(.*):([^:]+)$" k)
                                                 d (if (map? v) (get v "description") (when (string? v) v))]
                                           :when (and c d)]
                                       [c d]))
                   variants (set (for [[c _ t] raw :when (re-find #"^(VARIANT|OBJECT|ARRAY)" t)] c))]
               {:schema sname
                :columns (mapv (fn [[c t]] [c t]) raw)
                :variants variants
                :col-docs col-docs
                :samples (variant-samples variants (get tdef "sample_rows"))
                :row-count (get tdef "row_count")
                :doc (or (get-in tdef ["table_details" "description"])
                         (let [a (get tdef "analysis")] (when (string? a) a)))})])))

(defn- details-for
  "table_details entry for a partition key: exact, or keyed by a trailing part of it (CMS_INPATIENT_CHARGES -> INPATIENT_CHARGES)."
  [db pk]
  (when pk
    (let [d (get db "table_details")]
      (or (get d pk)
          (some (fn [[k v]] (when (str/ends-with? pk (str "_" k)) v)) d)))))

(defn- split-partition-key
  "FEC_CANDIDATE_MASTER -> [\"FEC\" \"CANDIDATE_MASTER\"], using the known schema names."
  [db k]
  (let [s (->> (keys (get db "schemas"))
               (filter #(str/starts-with? k (str % "_")))
               (sort-by count >)
               first)]
    [s (if s (subs k (inc (count s))) k)]))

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
  [db tables]
  (into {}
        (for [[sname sdef] (get db "schemas")]
          [sname (merge (apply merge (map :col-docs (vals (filter #(= sname (:schema (val %))) tables))))
                        (into {} (mapcat #(get % "columns") (vals (get sdef "overview")))))])))

(defn- concept-info
  "{concept-name {:text :columns #{backticked column names} :refs #{backticked TABLE or SCHEMA.TABLE}}}"
  [db]
  (into {}
        (for [[n text] (get db "concepts")
              :let [ticks (map second (re-seq #"`([^`]+)`" text))]]
          [n {:text text
              :columns (set (filter #(and (re-matches #"[A-Za-z][A-Za-z0-9_]*" %) (re-find #"[a-z]" %)) ticks))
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
        pool (column-doc-pool db tables)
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
                                     (get (details-for db partition) "description")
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
                                                                   (some #(get-in tables [% :col-docs col]) (cons rep-table ts))
                                                                   (get-in pool [schema col])))
                                                      d (cond-> d
                                                          (not= col (str/replace (clojure.core/name (kw col)) "-" "_"))
                                                          (str (when d " ") "SQL column: `" col "`.")
                                                          (< (present col) n)
                                                          (str (when d " ") "(Present in only some of the physical tables.)"))]]
                                            [(kw col) (cond-> {:type type} d (assoc :doc d))]))
                            :spiderflake/source (cond-> {:schema schema
                                                         :tables ts
                                                         :row-count (reduce + (keep (comp :row-count tables) ts))}
                                                  pattern (assoc :pattern pattern))}
                     doc (assoc :doc doc))}]))))


;;; ---------------------------------------------------------------- VARIANT columns -> nested kinds

;;; Snowflake VARIANT columns hold JSON (GA360's `totals`, `device`, `hits`, ...). The metadata gives the
;;; structure only through sample rows and through dotted paths in `relationships`
;;; ("... is found in GA_SESSIONS_{DATE}.hits.product.productSKU"). We infer a shape from the samples,
;;; and make a kind for each nested object (arrays of objects get :cardinality :many). Nested objects
;;; are identified by their key name, so `customDimensions` under the session, a hit and a product is one kind.

(declare merge-shape)

(defn- shape
  [v]
  (cond (nil? v) nil
        (map? v) {:t :object :fields (into {} (for [[k x] v] [k (shape x)]))}
        (sequential? v) {:t :array :of (reduce merge-shape nil (map shape v))}
        (string? v) {:t :prim :type :string}
        (integer? v) {:t :prim :type :long}
        (number? v) {:t :prim :type :float}
        (boolean? v) {:t :prim :type :boolean}
        :else {:t :prim :type :string}))

(defn- merge-shape
  [a b]
  (cond (nil? a) b
        (nil? b) a
        (and (= :object (:t a)) (= :object (:t b)))
        {:t :object :fields (merge-with merge-shape (:fields a) (:fields b))}
        (and (= :array (:t a)) (= :array (:t b)))
        {:t :array :of (merge-shape (:of a) (:of b))}
        (and (= :prim (:t a)) (= :prim (:t b)))
        (let [x (:type a) y (:type b)]
          {:t :prim :type (cond (= x y) x
                                (= #{x y} #{:long :float}) :float
                                :else :string)})
        :else {:t :prim :type :string}))

(defn- relationship-paths
  "{\"hits.product.productSKU\" \"The SKU of an e-commerce product.\"} from `relationships` whose text names
   a dotted path below a table (TABLE_{X}.a.b.c). Only paths of two or more segments."
  [db]
  (into {}
        (for [[k v] (get db "relationships")
              ;; only statements of the form "is/are found in TABLE.a.b.c", not conditions like "hits.type = 'EVENT'"
              :let [[_ path] (re-find #"^\s*(?:is|are)\s+found\s+in\s+[A-Z][A-Z0-9_]*(?:\{[A-Z]+\})?\.([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+)" v)]
              :when path]
          [(str/replace path #"\.$" "") (str (clean k) ".")])))

(defn- walk!
  "Register nested objects of `sh` (at `path`, a vector of keys) in the `nodes` atom, and return the field
   descriptor {:node key | :type prim, :card :one|:many}."
  [nodes path sh]
  (let [inner (if (= :array (:t sh)) (:of sh) sh)
        card (if (= :array (:t sh)) :many :one)]
    (case (:t inner)
      :object
      (let [kids (into {} (for [[k cs] (:fields inner)] [k (walk! nodes (conj path k) cs)]))
            key (peek path)]
        (swap! nodes update key
               (fn [n] (-> n
                           (update :fields #(merge-with (fn [o d] (if (= (dissoc o :card) (dissoc d :card))
                                                                    (assoc o :card (if (= :many (:card d)) :many (:card o)))
                                                                    {:type :string :card :one}))
                                                        % kids))
                           (update :paths (fnil conj []) path))))
        {:node key :card card})
      :prim {:type (:type inner) :card card}
      {:type :string :card card :unknown? true})))

(defn- expand-variants
  "Replace VARIANT columns of each kind by references to nested kinds inferred from sample rows.
   Concepts whose first backticked identifier is a nested object's key name that nested kind (and are
   removed from the ordinary concept pass). Returns [kinds claimed-concept-names]."
  [db tables kinds]
  (let [nodes (atom {})
        rel (relationship-paths db)
        top (into {}
                  (for [[k {ts :tables}] kinds
                        :let [cols (distinct (mapcat #(:variants (tables %)) ts))]
                        :when (seq cols)]
                    [k (into {}
                             (for [c cols
                                   :let [vals (mapcat #(get-in (tables %) [:samples c]) ts)
                                         sh (reduce merge-shape nil (map shape vals))]]
                               [c (when sh (walk! nodes [c] sh))]))]))]
    (if (empty? top)
      [kinds []]
      (let [info (concept-info db)
            ;; concept -> node key, by first backticked identifier that is a nested object's key
            claims (into {} (for [[n {:keys [text]}] info
                                  :let [ids (map second (re-seq #"`([^`]+)`" text))
                                        key (first (filter #(contains? @nodes %) ids))]
                                  :when key]
                              [key n]))
            used (atom (set (keys kinds)))
            kind-name (into {} (for [key (keys @nodes)
                                     :let [n (if-let [c (claims key)] (kw c) (kw key))
                                           n (if (@used n) (kw (str "nested-" key)) n)]]
                                 (do (swap! used conj n) [key n])))
            node-kind (fn [key] (kind-name key))
            field (fn [path-docs [fk d]]
                    (let [doc (some rel path-docs)]
                      [(kw fk) (cond-> {:type (cond (:node d) (node-kind (:node d))
                                                    ;; empty sample array: reuse the nested kind of the same key elsewhere
                                                    (and (:unknown? d) (contains? @nodes fk)) (node-kind fk)
                                                    :else (:type d))}
                                 (= :many (:card d)) (assoc :cardinality :many)
                                 doc (assoc :doc doc)
                                 (not= fk (str/replace (name (kw fk)) "-" "_"))
                                 (update :doc #(str (when % (str % " ")) "JSON key: `" fk "`.")))]))
            nested (into {}
                         (for [[key {:keys [fields paths]}] @nodes
                               :let [schema (:schema (kinds (first (keys top))))
                                     named (set (keys fields))
                                     ;; fields known only from relationship paths
                                     extra (for [path paths
                                                 [rp d] rel
                                                 :let [segs (str/split rp #"\.")]
                                                 :when (and (= (butlast segs) path) (not (named (last segs))))]
                                             [(last segs) {:type :string :card :one :doc d}])]]
                           [(node-kind key)
                            {:schema schema :tables [] :columns [] :nested? true
                             :def (cond-> {:category (kw schema)
                                           :fields (into (array-map)
                                                         (concat
                                                          (for [[fk d] fields]
                                                            (field (for [p paths] (str/join "." (conj p fk))) [fk d]))
                                                          (for [[fk d] (into {} extra)]
                                                            [(kw fk) (cond-> {:type :string :doc (:doc d)}
                                                                       (not= fk (str/replace (name (kw fk)) "-" "_"))
                                                                       (update :doc str " JSON key: `" fk "`."))])))}
                                    (claims key) (assoc :doc (clean (get-in info [(claims key) :text]))))}]))
            kinds (reduce (fn [ks [k cols]]
                            (reduce (fn [ks [c d]]
                                      (let [f (kw c)]
                                        (if d
                                          (update-in ks [k :def :fields f]
                                                     #(cond-> (assoc % :type (if (:node d) (node-kind (:node d)) (:type d)))
                                                        (= :many (:card d)) (assoc :cardinality :many)))
                                          (update-in ks [k :def :fields f :doc]
                                                     #(str (when % (str % " ")) "(VARIANT; no sample rows to show its structure.)")))))
                                    ks cols))
                          kinds top)]
        [(merge kinds nested) (vec (vals claims))]))))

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
           [kinds (conj report (if (and from (= from to)) {:skipped-self-join sql} {:unresolved sql}))]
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
  [db kinds exclude]
  (let [info (apply dissoc (concept-info db) exclude)
        n-members (into {} (for [[n c] info] [n (count (concept-members db kinds c))]))]
    (reduce
     (fn [[kinds report] [cname cinfo]]
       (let [all-members (sort (concept-members db kinds cinfo))
             ;; kinds already under another concept's parent aren't re-parented
             members (remove #(get-in kinds [% :def :extends]) all-members)
             text (clean (:text cinfo))]
         (cond
           (empty? all-members) [kinds (conj report {:concept cname :members []})]

           ;; same family as an earlier concept (e.g. "Geographic Area" and "... Metrics"): share its parent
           (and (< (count members) 2) (< 1 (count all-members))
                (= 1 (count (set (map #(get-in kinds [% :def :extends]) all-members))))
                (get-in kinds [(first all-members) :def :extends]))
           (let [parent (get-in kinds [(first all-members) :def :extends])]
             [(update-in kinds [parent :def :doc] #(str/join " " (remove nil? [% text])))
              (conj report {:concept cname :merged-into parent :members (vec all-members)})])

           (= 1 (count all-members))
           [(update-in kinds [(first all-members) :def :doc] #(str/join " " (remove nil? [text %])))
            (conj report {:concept cname :members (vec all-members)})]

           (< (count members) 2)
           [kinds (conj report {:concept cname :skipped "members already have parents" :members (vec all-members)})]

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
             (if (< (count common-cols) 2)
               [kinds (conj report {:concept cname :skipped "fewer than 2 shared columns" :members (vec members)})]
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
                            :common-columns (count common-cols)})])))))
     [kinds []]
     ;; bigger families first, so a more general concept becomes the parent; shorter name wins ties
     (sort-by (fn [[n _]] [(- (n-members n)) (count n) n]) info))))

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
        [kinds claimed] (expand-variants db tables kinds)
        [kinds join-report] (add-join-references db kinds)
        [kinds concept-report] (if concepts? (concept-kinds db kinds claimed) [kinds []])
        kinds (into (sorted-map) kinds)]
    (with-meta
      {:title (str (get db "name") (when-let [d (get db "description")] (str " (" d ")")))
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
