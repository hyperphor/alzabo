# Extend UI and Schema representation to include OWL named instances

Or, any kind of named instance but OWL is motivating case.

## Schema extensions

New field for kinds: :instances

Value is a sequence of either keywords, strings, or maps (if instance has any attributes). For a map {:id .., etc}


## UI extensions

## make page per instance

Points to class, of course, and showas any properties
Seems excessive...maybe skip if not interesting?


## include instances in views
### Graph

Add instance nodes to graph. Need to be visually distibguished somehow, as are links.

Nodes: try smaller font, no border?
Links: color and dash (already using that for subclass relns, I guess dash with different color makes sense)

Might need to be optional.
Might need to trim them down to manageable number, you can imagine 100s or 1000s. Say if there are more than 15, use some kind of ellipses.


### Index
Let's say, list instances under their classes (which coulld be multiple, include under most specific only

Under a collapar otherwise its too much


## include instances in search index
should be straigtforward
