## Alzabo schema format

Schemas are represented as EDN maps. See [an example](test/resources/schema/rawsugar.edn) or the [schema spec](src/cljc/hyperphor/alzabo/schema.cljc).

- `:title` a string
- `:version` a string
- `:include` an array of pathnames to schemas to merge in
- `:kinds` a map of kind names (keywords) to kind definitions (see below)
- `:groups` (optional) a map of group names (keywords) to `{:label :doc :section :order :color}`; see Groups below
- `:terms` (optional) the words the documentation uses for a kind: `{:kind "concept" :kinds "concepts"}`, in its headings, search results and overview. The defaults are "kind" and "kinds" (and "Entities" for the list heading)
- `:enums` A map of enum names (keywords) to sequence of enum values (also keywords, generally namespaced)

A kind definition is a map with attributes:
- `:group` (optional) the name of the group the kind belongs to
- `:annotations` (optional) descriptive metadata beyond `:doc`, a map of arbitrary keywords to a string or vector of strings (importers use `:prefix/localName`, e.g. `:skos/scopeNote`); shown on the kind page and searchable
- `:instances` (optional) named instances of the kind (e.g. OWL individuals): a sequence of keywords, strings, or maps `{:id :label :doc :values}`, where `:values` maps property keywords to a value or vector of values (a keyword value naming another instance or kind links to it). List an instance under its most specific kind only
- `:fields`: a map of field names (keywords) to field definitions
- `:description` a string

A field definition is a map with attributes:
- `:type` can be:
 - a keyword, either a kind name, a primitive
 - a vector of types (defines a Datomic heterogenous tuple)
 - a map of the form `{:* <type>}` (defines a Datomic homogenous tuple)
   Default is `:string`
-`:doc` a string
-`:label` text for the field's edge in the graph, instead of its name (names are unique within a kind, labels need not be)
-`:cardinality` Either `:one` (default) or `:many`
- `:unique?` Either `:identity` or `:value`, see [Datomic doc](https://docs.datomic.com/on-prem/schema.html#operational-schema-attributes) for details.
-`:unique-id` (deprecated) `true` means the same as `:unique :identity`
- `:attribute` the datomic or sparql attribute corresponding to the field 

The defined primitives are `#{:string :boolean :float :double :long :bigint :bigdec :instant :keyword :uuid}`. 

`:Object` (unless a kind of that name is defined) is a reference to an entity of unspecified kind, like `owl:Thing`. Importers use it for object properties whose range names no kind in the schema. It is not a primitive: exports treat it as a reference.

### Groups

For a schema too big for one graph (an ontology split into modules, say), give kinds a `:group` and the
schema a `:groups` map. The HTML output then has one graph page per group (`<group>.html`), with each
group's parents, and the kinds it links to or is linked from, in other groups drawn as dashed grey nodes, plus an `index.html` overview of the groups
and the links between them. Search, kind pages and links still cover every kind: a link to a kind in another
group goes to that group's page, with the kind selected. `:section` headings the group in the nav and overview,
and `:order` sorts groups (a map's own key order is not reliable beyond a few entries).

### Annotations and instances

A kind page shows the kind's `:annotations` and a table of its `:instances` (collapsed when there are more than 15),
and the index lists each kind's instances collapsed under it. The graph draws up to `:max-instances` (default 15)
of each kind's instances as small unboxed labels hung below it on dotted purple edges, the rest summed up in one
"… N more" node; set `:render {:instances? false}` to leave them out. Search finds instances by id, label and doc,
and kinds by their annotation text.

The Turtle importer (`hyperphor.alzabo.import.turtle`) takes a class's doc from `skos:definition`, else `rdfs:comment`,
else `rdfs:label`, puts its other literal-valued statements and annotation-property values in `:annotations`, and
makes each resource typed with one of the ontology's classes an instance of the most specific of them
(`:instances? false` to skip). The OWL functional-syntax importer does the same with `ClassAssertion` axioms.
