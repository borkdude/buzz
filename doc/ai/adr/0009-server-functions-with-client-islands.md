# 0009: Server functions with client islands

Date: 2026-12-08

Status: Implemented on the `server-default` branch.

## Context

A `defui` body was browser code with `(server ...)` forms cut out of it. The
component function ran in the browser, so it could take no server argument.
[0004](0004-the-request-is-the-only-ambient-thing.md) made the request the one
way to reach a database connection or a user from server code.

## Decision

`buzz/defn` defines a server function that returns Hiccup. `(client ...)` in
its body is an island: browser code that Squint compiles. `defui` and
`defpart` are removed.

| form | place | meaning |
|------|-------|---------|
| `(buzz/defn f [args] ...)` | top level | server function, called per connection per render |
| `(client ...)` | in `buzz/defn` | island, returns Hiccup |
| `(client (defn ...))` | top level | browser function, also compiled here for the first paint |
| server local | in an island | slot: its value is sent on every render |
| `(server expr)` | in an island | slot for an expression |
| `(server! expr)` | in a handler | closure over the server locals, kept per connection |
| browser local, `@local` | in `server!` | sent with the call |
| `(client expr)` | in `server!` | any other browser expression, sent with the call |

`client` is a macro, so `&env` gives it the server locals. `buzz/defn` binds a
marker local whose name holds the function name. An island finds the marker in
`&env` and takes the next ordinal, so its id is `ns/fn#n`. `buzz/defn` expands
into a second macro call that registers the islands found while the function
body was expanded. Both JVM Clojure and SCI analyze the two forms in order.

A render calls the server function and walks the result. An island becomes
`["buzz/island" id key slots]` and a seq in Hiccup becomes `["buzz/seq" ...]`,
because JSON has one array type. The browser puts both back before Reagami
renders. The handlers of a render replace the ones of the render before.

An instance is named by the island id and a key. `^{:key k} (client ...)`
gives the key. Without one, instances of one island are numbered in the order
of the walk. The browser keeps local state per instance and the server looks
up handlers per instance.

`(request)` is a function that reads a dynamic var, bound for a render and
for an action. The compiler no longer lifts it.

A page serves the JavaScript of the islands it has made. The browser fetches
the module again when a tree names an island the module lacks.

## Costs

- The server keeps the handler closures of the last render for each
  connection. They go when the connection closes.
- An action from an unkeyed island in a loop can reach the wrong item, when
  the list changed between the render the user saw and the click. A key
  prevents this.
- Server Hiccup is sent whole on every change of the tree. Markup in an island
  is sent once, as code.
- `for` expands its body twice. The two copies of an island share one id,
  found by the form and its position.

## Not done

- A `(server ...)` read that depends on a browser value, such as
  `(server (search conn (client @query)))`. `(client ...)` in a slot is still
  refused.
- A warning for a map with many keys sent to the browser as one server local.
