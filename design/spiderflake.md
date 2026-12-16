# Plan: generating an Alzabo schema from Spider 2 / Snowflake metadata ("spiderflake")

Input studied: `~/Downloads/FEC.json` (73 MB). It is the enriched metadata for the Spider 2 "FEC"
Snowflake database. The goal is an importer, `import/spiderflake.clj`, that turns this kind of file
into an Alzabo schema, with FEC as the first test case. Other Spider 2 databases should work
unchanged, since they appear to share the format.

## What the file contains

Top-level keys (FEC):

| Key | Shape | Use |
|-----|-------|-----|
| `name`, `dialect`, `description`, `purpose`, `overview`, `database_summary` | strings | Schema `:title` and intro text |
| `concepts` | 9 entries, name → prose | **Candidate kinds** ("Political Candidate", "Political Committee", "Campaign Finance Transaction", …) |
| `relationships` | 15 entries, prose | Candidate references between kinds, in prose only. E.g. "is linked via `cand_id` and `cmte_id` in FEC.CANDIDATE_COMMITTEE_LINKS_{CYCLE}" |
| `vocabulary` | 43 entries, abbreviation → expansion | Docs/glossary (`CAND` = Candidate, `ICI` = Incumbent/Challenger/Open-seat) |
| `partitioning` | 23 entries: `naming_pattern`, `same_columns_as`, `fixed_dimensions` | Maps many physical tables to one logical table |
| `table_details` | 11 entries: `representation`, `description`, `key_columns` | Logical tables, with the key columns named |
| `joins` | 9 entries: `sql`, `sentence`, `description` | Foreign keys. They are written against specific shard tables (`CCL20.CAND_ID = CN20.CAND_ID`) and include cardinality ("many-to-one") |
| `questions` | 17 strings | Not schema. Keep as an optional "example questions" explanation |
| `schemas` | 5 Snowflake schemas | Physical tables (see below) |

`schemas.<S>` has `analysis` (doc text), `overview` (logical table → `description` + `columns`, a
map of column name → doc, with no types), `taxonomy of tables sharing columns` (groups of physical
tables with identical `name:TYPE` column lists), and `tables`. The `tables` map has 146 FEC tables,
278 ACS, 57 GEO, 3 HUD and 2 FDIC. Each table entry has:

- `DDL`: a Snowflake `create table` statement with real types, e.g. `VARCHAR(16777216)`,
  `NUMBER(38,0)`, `BOOLEAN`
- `row_count`
- `sample_rows`
- sometimes `insights`

The key property is that the database is heavily sharded. FEC has `CANDIDATE_2016`, `CN20`, `CN18`
and so on. ACS has `STATE_2018_5YR`, `COUNTY_2019_1YR`, … The geo schema has one table per US state.
A naive one-kind-per-table import would give 500+ near-duplicate kinds. The plan below collapses
them using `partitioning` and the column taxonomy.

## Target: how the pieces map onto Alzabo

Alzabo's model (`schema.cljc`) is `:kinds` → `:fields` (`:type`, `:cardinality`, `:doc`, `:unique?`,
`:required?`, …), plus `:enums`, `:extends`, `:categories`, `:explanation`. A field whose `:type` is
another kind keyword is a reference.

| Spider 2 | Alzabo |
|----------|--------|
| A logical table, i.e. one group of shard tables with identical columns | A kind. Name is kebab-case of the `schemas.*.overview` key with the partition suffix removed: `CANDIDATE_MASTER_CYCLE` → `:candidate-master` |
| Snowflake schema (`FEC`, `CENSUS_BUREAU_ACS`, …) | `:categories`, so the HTML docs group kinds by source. Also a prefix/tag in the kind's `:doc` |
| `overview.*.columns` doc | field `:doc` |
| DDL column type | field `:type` (mapping below) |
| `key_columns` / joins | `:unique?` on keys, and reference fields (see "Relationships") |
| `description` (one row represents …) | kind `:doc` |
| `vocabulary` | `:explanation` (glossary section). Also appended to docs where a column name contains the abbreviation |
| `concepts` | Kind `:doc` where the concept maps onto a kind, plus extra abstract kinds (see "Concept layer") |
| Shard-table list, `naming_pattern`, `row_count` | Kind-level annotation (see "Provenance") |

### Type mapping (from DDL)

| Snowflake | Alzabo |
|-----------|--------|
| `VARCHAR`, `TEXT`, `STRING`, `CHAR` | `:string` |
| `NUMBER(p,0)`, `INT`, `BIGINT` | `:long` (`:bigint` if p > 18) |
| `NUMBER(p,s>0)`, `FLOAT`, `DOUBLE` | `:double` (`:bigdec` if exactness matters; default `:double`) |
| `BOOLEAN` | `:boolean` |
| `DATE`, `TIMESTAMP_*` | `:instant` |
| `GEOGRAPHY`, `GEOMETRY` (tract polygons, internal points) | `:string` plus a doc note (WKT/GeoJSON). Not a new primitive |
| `VARIANT`, `ARRAY`, `OBJECT` | `:string` plus a doc note |

Snowflake has no cardinality, so every field is `:one` unless it is a computed reference
(see "Relationships"). Column names are lower-case in the file, so they map to keywords directly
(`cand_id` → `:cand-id`; decide whether to keep the underscore form, see "Open questions").

## Pipeline

1. **Parse** with `clojure.data.json` (already a dependency via `json.clj`). The file is 73 MB,
   mostly `sample_rows`, so strip `sample_rows` early and keep only counts and a few examples.
   Don't materialize the samples in the schema.
2. **Group shards into logical tables.** Three signals, in priority order:
   1. `partitioning` entries. `naming_pattern` and `same_columns_as` give the logical name
      (e.g. `COUNTY_{YEAR}_{PERIOD}` → `county`).
   2. The `taxonomy of tables sharing columns` groups. Tables with an identical column list
      are the same logical kind. This catches the aliases (`CN20`, `CANDIDATE_2020`, `CNN`).
   3. Fallback: normalize digits in the table name (`CMN`, `INDIVN`, `PASN` were visible in the
      pattern counts) and verify the column lists match.
   Where one logical kind has several column lists (columns added over the years), take the
   **union** and note which columns are absent in some shards in the field `:doc`.
3. **Merge docs.** For each kind, `schemas.<S>.overview.<LOGICAL>.columns` supplies field docs
   and `.description` supplies the kind doc. Where `overview` has no entry (e.g. FDIC tables,
   whose `table_details` live inside `tables`), fall back to `table_details.description` or
   `insights`. Where docs are missing, leave `:doc` out and flag it in the report.
4. **Parse the DDL** of one representative shard per kind for types, using a small regex over
   `"col" TYPE` lines. DDLs are machine-generated and uniform, so no SQL parser is needed.
5. **Infer references** (next section).
6. **Emit** an Alzabo EDN file, run `schema/validate-schema`, and write a short import report
   (counts, unmatched columns, undocumented fields, unresolved relationships).

### Relationships

Alzabo needs references typed as a kind. Spider 2 gives three sources, which should be combined
and then reviewed by a human:

1. **`joins`**: parse `A.COL = B.COL` from the `sql`. Map the shard alias (`CCL20`, `CN20`, `CM20`)
   back to its logical kind, giving `candidate-committee-link.cand-id → candidate-master.cand-id`.
   The `description` says "many-to-one", so the reference is `:cardinality :one` on the many
   side, and Alzabo's existing inverse-field machinery supplies the reverse direction.
2. **`relationships`**: prose, matched against known column names with a regex
   (`via 'cand_id' and 'cmte_id'`). These add pairs the SQL examples miss (e.g. a transaction
   linking to a committee).
3. **Same-named key columns.** Names like `cand_id`, `cmte_id`, `geo_id`, `census_tract_geoid`,
   `zip_code` that appear in `key_columns` of one table and as ordinary columns of others.
   Use this only as a *suggestion* list. Don't emit references automatically, to avoid false
   joins (`geo_id` means different things at different geographic levels).

Decision to make when a column is a foreign key: either change its `:type` from `:string` to the
target kind, or keep the raw key and add a second reference field. Recommendation: **replace the
type with the kind and add `:attribute`/doc noting the underlying column** is cleaner in the graph
view, but it loses the "this is a string ID" fact. A reasonable middle: keep the key column as
`:string`, add a derived reference field named without the `-id` suffix
(`cand-id` + `candidate` → `:candidate`). Pick one before implementing. This plan assumes the
second.

### Concept layer

`concepts` describe the domain ("Campaign Finance Transaction") rather than the tables. Several
tables are subtypes of one concept: individual contributions, committee-to-candidate,
committee-to-committee and operating expenditures all share `cmte_id`, amount, date and so on.
Alzabo already has `:extends` (see `design/alzabo-subtypes.md`), so:

- Create an abstract kind per concept that has more than one table: `:campaign-finance-transaction`.
- Put the **common columns** (intersection of the member kinds' column lists) on it.
- Have each member kind `:extends` it and keep only its extra columns.

This is optional and should sit behind a flag (`:concepts :extends`). It is a modeling guess,
not something the file states, and it makes inherited-field display matter. Phase 1 can skip it.
The geographic side has the same shape: the ACS kinds (`state`, `county`, `censustract`, `cbsa`,
…) are the same ~150-column list at different geographic levels, which makes a good `:extends`
base (`:acs-geography-level`) and would cut the ACS kinds' field count from ~240 each to the few
that differ. Check the taxonomy output first: ACS `CBSA_N_NYR` has 242 columns and
`BLOCKGROUP_N_5YR` 152, so the sets differ and a shared base would hold the intersection.

### Provenance

Keep the physical info, since the whole point of these schemas for text-to-SQL is mapping back to
tables. Kind-level keys the strict spec currently rejects (`::kind` is `s/keys`, so extra
unqualified keys on kinds are allowed; fields use `strict-keys`, so field-level extras are not):

```clojure
:candidate-master
{:doc "…"
 :snowflake {:schema "FEC"
             :pattern "CANDIDATE_{YEAR}"        ; from partitioning
             :tables ["CANDIDATE_2016" "CN20" …]
             :row-count {"CN20" 7396 …}}
 :fields {...}}
```

Use a namespaced key (`:spiderflake/source`) instead of `:snowflake`, so it doesn't collide with
future core keys. The HTML view should ignore it initially, and may later show a "Physical tables"
box.

## Size and scale concerns

- ACS kinds have 150–240 columns each and there are about 12 geographic levels. The HTML kind
  pages and the graph handle this poorly (node labels list every field). Use the `:extends`
  base above, or put the ACS data under a flag (`:include-schemas`) so the FEC-only schema is
  the default and renders nicely.
- GEO has 57 state tables with the same 13 columns. They collapse to one kind, `:census-tract`,
  with the state recorded in provenance.
- Expected output size for FEC, after collapsing: roughly 6 FEC kinds + ~13 ACS kinds + 1 geo +
  3 HUD + 2 FDIC ≈ 25 kinds. That is a good size for the graph view.

## Phases

1. **Core importer** (FEC only, no concepts, no references)
   - New file `src/clj/hyperphor/alzabo/import/spiderflake.clj`, following the shape of
     `import/openapi.clj` and `import/linkml.clj`.
   - Steps 1–4 and 6 of the pipeline. Output validated and rendered to HTML.
   - Test fixture: a trimmed copy of `FEC.json` with `sample_rows` stripped and a few tables per
     schema (a few hundred KB) in `test/resources/`. The full file shouldn't be checked in.
2. **Relationships** from `joins`, then `relationships` prose. Emit an import report listing
   suggestions that weren't accepted.
3. **Concepts and `:extends`**, behind a flag.
4. **CLI.** The `core.clj` multimethod `do-command`; check whether adding commands is still
   wanted given the comment that the CLI is deprecated. A library entry point
   `(spiderflake/import-file path opts)` is the primary interface, in line with `linkml.clj`.
5. **Other Spider 2 databases.** Run the importer on a second file to see which of the FEC
   assumptions (`partitioning`, `taxonomy` present, `table_details`) are universal. Make the
   missing ones optional.

## Open questions

- **Name style**: kebab-case keywords (`:cand-id`) matches the rest of Alzabo. Keeping snake_case
  keeps exact column names for SQL generation. Recommendation: kebab-case plus an explicit
  `:column "cand_id"` on the field, or derive the column name by the inverse transform
  (check that the transform is lossless for all columns first).
- **Where do shard-specific differences go?** Union of columns plus a doc note is simplest.
  An alternative is a kind per column list, which brings back the duplication.
- **Is the file's prose trustworthy?** It looks LLM-generated (e.g. "likely containing master
  details" on FDIC `INSTITUTIONS`). Treat docs as drafts and the DDL as ground truth, and have
  the import report flag any `key_columns` name that isn't an actual column.
- **Licensing/provenance**: Spider 2 is a public benchmark, but check its license before
  committing a derived schema (or test fixture) to this public repo.
- **Primary keys**: the file has no PK/FK constraints (Snowflake doesn't enforce them). `:unique?`
  can only come from `key_columns` and from sample-row uniqueness, and the latter is weak.
  Only use `key_columns`.

## Implementation notes (phase 1 + concepts)

Implemented in `src/clj/hyperphor/alzabo/import/spiderflake.clj`, with tests in
`test/clj/hyperphor/alzabo/import/spiderflake_test.clj` against a small synthetic fixture
(`test/resources/spiderflake/mini.json`). Use it as a library:

```clojure
(require '[hyperphor.alzabo.import.spiderflake :as sf])
(sf/spiderflake->alzabo "FEC.json")        ; schema; (:report (meta schema)) has groups, joins, concepts
(sf/write-site! "FEC.json" "output/fec")   ; alzabo-schema.edn plus the HTML doc site
```

Where it differs from the plan above:

- **Grouping uses `partitioning`, not the column taxonomy.** The taxonomy turned out to be nested
  and irregular. Each partition entry names a representative table (`same_columns_as`). A physical
  table joins a partition if it matches the partition's `naming_pattern`, shares a name family
  (digits removed), or has an identical column list. A merge never joins two different partitions,
  so ACS geography levels with identical columns stay separate kinds. For FEC.json: 486 physical
  tables become 31 kinds, plus 3 abstract concept kinds (33 total after concepts).
- **Joins became reference fields in this pass** (planned for phase 2), because without them the
  graph has no edges between the FEC kinds. They come from `joins` only; the `relationships` prose
  isn't parsed. A reference is added to the FROM table's kind, named for the target kind.
- **Concept rule.** Backticked table names in a concept anchor it to kinds. A concept that anchors
  exactly one kind adds its prose to that kind's doc. A concept that anchors none or several is a
  family: kinds in the mentioned schemas (any schema if none is named) that have at least 80% of the
  concept's backticked columns join it. The family becomes an abstract parent kind holding the columns
  all members share (same name and type), and each member `:extends` it. The membership is a heuristic,
  so check `(:concepts (:report (meta schema)))`. For FEC.json: "Geographic Area" gets 13 ACS kinds
  and 162 shared fields; "Campaign Finance Transaction" gets 6 FEC kinds and 15 shared fields.
- **Types:** `:float` is used for FLOAT and `NUMBER(p,s>0)`, since `:double` isn't in
  `schema/primitives`. Kind names come from the partition `naming_pattern` (`:census-tracts`,
  `:county`), prefixed with the schema only if two kinds collide.
- **No `:unique?`.** `key_columns` are keys only within one shard (a `cand_id` appears once per
  cycle), so marking them unique would be wrong for the unioned kind.

Known limits seen on FEC.json:

- `PAS220` is alone in `:committee-to-committee-contributions`. The file declares two partitions
  (`PAS214`, `PAS220`) that are really the same `PAS2yy` table family, a cycle apart, so the
  rest of the family lands in `:committee-to-candidate-contributions`.
- `INDIV16_CM16` stays a separate kind (`:indiv-cm`); it is a joined table with no partition.
- FDIC kinds have no column docs because the file has no `overview` for that schema.
- Column names that differ between years (`male_60_61` vs `male_60_to_61`) show up as separate
  fields flagged "present in only some of the physical tables".
- Provenance is stored under the namespaced key `:spiderflake/source` on each kind.

## Other Spider 2 databases (GA360, CENSUS_BUREAU_ACS_1, CMS_DATA)

The same importer handles all four files. Results: FEC 31 kinds (486 physical tables), GA360 21
kinds (366), CENSUS_BUREAU_ACS_1 33 kinds (351), CMS_DATA 37 kinds (52). What each needed:

- **GA360: VARIANT columns.** The whole database is one table family (`GA_SESSIONS_{DATE}`) whose
  structure lives in six VARIANT (JSON) columns. The importer infers a shape from the sample rows
  (`sample_rows` hold the JSON text), and makes a kind for each nested object. Arrays of objects get
  `:cardinality :many`. Nested objects are keyed by name, so `customDimensions` at session, hit and
  product level is one kind. A concept whose first backticked identifier is a nested key names that kind
  ("Hit" → `:hit`, "Session Totals" → `:session-totals`), and is then skipped in the ordinary concept
  pass. The `relationships` entries of the form "is found in TABLE.a.b.c" supply docs and add fields the
  samples didn't show (typed `:string`). Fields only reachable through an empty sample array reuse the
  nested kind of the same key elsewhere. VARIANT columns with no samples stay `:string`, with a note.
- **camelCase columns** (GA360) become kebab-case (`fullVisitorId` → `:full-visitor-id`). Where the
  keyword can't be turned back into the SQL name, the doc says `SQL column: ...` (or `JSON key: ...`).
- **CMS_DATA: older metadata format.** Tables have no `DDL`; instead `columns` is keyed
  `name:TYPE` with a description per column. Those give the types and docs. There is no `description`
  or `joins` at the top level, and `table_details` keys don't carry the schema prefix of the partition
  key (`INPATIENT_CHARGES` vs `CMS_INPATIENT_CHARGES`), so lookups match on a trailing part of the key.
- **CENSUS_BUREAU_ACS_1: overlapping concepts.** "Geographic Area" and "Demographic & Socio-economic
  Metrics" cover the same 15 ACS kinds. Concepts are now applied largest family first (shorter name
  wins ties). A kind already under a parent isn't re-parented, and a concept left with fewer than two
  free kinds is reported as skipped.
- **Abstract parents need at least 2 shared columns.** CMS_DATA's "OMOP Common Data Model" and
  "Prescribed Drug" anchored several tables with nothing in common, so no parent is made for them
  (they appear as `:skipped` in the report).
- **Self-joins are reported as `:skipped-self-join`**, not unresolved (GA360's only join is a
  daily-table self join).

Remaining limits: concept membership is still a heuristic; JSON keys that never appear in the sample
rows or in `relationships` are not modelled; ACS column docs exist only for columns that some
`overview` entry documents.
