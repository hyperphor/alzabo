# Extend to support more OWL metadata

Any descriptive field on classes should be rendered in doc (eg skos:note). Also indexed for search.

Also see instances.md

## Schema changes

To avoid too much sloppiness: New field on kinds, :annotations, whose value is a map with aritrary keys.

## Non-goal for now

Full OWL, I'm sure someone will want to see all the slotRestrictions and stuff.

Probably not hard to do



## Annotation properties

`owl:AnnotationProperty` terms are not fields: they describe things rather than hold data, and a field would
make them look like attributes to the Datomic/GraphQL/datagen exports and draw edges in the graph. They live
in a separate top-level `:annotation-properties` map:

    {:dbs/uncoveredParentCount {:uri "..." :doc "..." :label "..." :range :Kind-or-primitive :domain [:Kind ...]}
     :skos/scopeNote           {:uri "..." :declared? false}}

- Keys are the same prefixed keys that `:annotations` (on kinds) and `:values` (on instances) use, so a key can be
  looked up.
- Every declared annotation property gets an entry. A property that is *used* (in some kind's `:annotations`, or
  in an instance's `:values` when it is a declared annotation property or one from rdfs/skos/dc) but not declared
  gets `{:uri ... :declared? false}`.
- The HTML has an `annotation-properties.html` page (anchors `#ap-<key>`; undeclared ones in italics, marked "used,
  not declared"), a list on the home page, links from a kind's Annotations table, and, for properties with a
  `:domain`, a list on that kind's page. The search indexes them by name, label and doc.
- Exports and the graph ignore the map. Properties with no `rdfs:domain` that are *not* annotation properties still
  go on a `:NoDomain` kind, which has `:graph? false`.
