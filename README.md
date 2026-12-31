# Navigation Service

A read-through cache for the parts of the SpaceTraders universe that barely change.

Waypoints and shipyards are read constantly — by the browser UI drawing a system
map, and by the autopilot planning routes — but SpaceTraders enforces a rate budget the
whole fleet shares through **st-gateway**. Spending that budget re-fetching a waypoint
whose coordinates have not moved since the universe was generated is the problem this
service exists to remove. It stores what it fetches in MongoDB and serves it back without
touching the budget again.

Two consequences follow from that, and they explain most of the design:

- **Reads are public.** A cache hit needs no identity at all, so anything in the fleet can
  read a known waypoint anonymously. Only a *live fetch* needs a signed-in caller, and only
  an explicit *refresh* needs the `universe:refresh` scope (the construction refresh also takes `fleet:control`).
- **Nothing expires by default.** Waypoints and shipyards are kept until a caller
  explicitly asks for a refresh. Market prices are not here: market-service owns them.

Java 21 / Spring Boot 3 / MongoDB (database `navigation`). Rewritten from an earlier Kotlin/Ktor service.

---

## Architecture

```mermaid
flowchart LR
    UI["command-interface<br/>browser UI"]
    AUTO["automation-service<br/>autopilot"]
    MCP["MCP server"]

    NAV["<b>navigation-service</b><br/>Spring Boot 3, port 8080"]
    DB[("MongoDB navigation<br/>waypoints,<br/>shipyards, systems,<br/>construction_sites,<br/>universe_state")]
    GW["st-gateway<br/>shared rate budget"]
    ST["SpaceTraders API v2"]
    AUTH["auth-service<br/>POST /auth/v1/introspect"]

    UI -->|"Authorization: Clerk session<br/>(optional on GET)"| NAV
    AUTO --> NAV
    MCP --> NAV

    NAV -->|"only when a bearer is presented:<br/>what does this token carry?"| AUTH
    NAV <-->|"cache hit / store"| DB
    NAV -->|"cache miss only<br/>caller's Clerk session forwarded verbatim<br/>no game token, no priority hint"| GW
    GW --> ST
```

The service never calls SpaceTraders directly. Every upstream request goes through
st-gateway, which owns the rate budget, injects the fleet's agent token itself
(auth-design.md decision 5) and derives queue priority from the identity it verifies
(decision 2).

That last part is why an outbound request carries the caller's `Authorization` header,
byte for byte, exactly as it arrived: st-gateway establishes the caller's identity from
those bytes for itself and puts a human operator's call in the `interactive` queue and
everything else in `background`. A backend that verified the session and then forwarded
nothing would silently drop every one of its calls into `background` — no error, just a
dashboard waiting behind the autopilot. Nothing a caller sends can be *spoofed* into a
promotion, because the gateway trusts a verified identity rather than the fact that a
header arrived.

An anonymous caller has no session to forward, so its request goes out bare and lands in
`background`, which is the correct lane for it.

## The read path

Every endpoint follows the same shape. The only identity check happens on the branch
that actually spends the rate budget.

```mermaid
flowchart TD
    A[Request] --> B{"Symbol well formed?"}
    B -- no --> B1["400 Bad Request"]
    B -- yes --> C{"forceRefresh?"}
    C -- yes --> F
    C -- no --> D{"Usable cached row?"}
    D -- yes --> D1["200 from MongoDB"]
    D -- no --> F{"Signed-in caller?"}
    F -- no --> F1["401 Unauthorized"]
    F -- yes --> G["Fetch via st-gateway"]
    G --> H{"Upstream result"}
    H -- "any error status" --> H1["Same status and message,<br/>plus pacing headers"]
    H -- "no answer" --> H3["504 Gateway Timeout"]
    H -- "unreadable body" --> H2["502 Bad Gateway"]
    H -- ok --> I["Store, then 200"]
```

"Usable cached row" differs per resource, and that is the whole of the cache policy:

| Resource  | Cached row is usable when                        | Refreshed by                             |
|-----------|--------------------------------------------------|------------------------------------------|
| Waypoint  | it exists                                        | `forceRefresh=true` or the refresh route |
| Shipyard  | it exists                                        | `forceRefresh=true` or the refresh route |
| System listing | a *complete* walk of that system is recorded | `forceRefresh=true` or the refresh route |

### Why a system listing is special

A row in `waypoints` may have arrived from a single-waypoint lookup, which says nothing
about whether the rest of the system is cached. So a completed walk of a system is recorded
separately, in `system_fetches`, and only that marker lets the listing endpoint answer from
disk.

```mermaid
stateDiagram-v2
    [*] --> Empty: no rows for the system
    Empty --> Partial: GET /waypoints/{symbol} caches one waypoint
    Empty --> Complete: GET or POST on the system listing walks every page
    Partial --> Complete: GET or POST on the system listing walks every page
    Complete --> Complete: forceRefresh - rows replaced in one write transaction

    note right of Partial
        Listing requests still go upstream here.
        Only Complete may be served from the store.
    end note
```

The replacement in the `Complete` state is transactional: the delete of the old rows, the
insert of the new ones and the marker update either all land or none do. Only that write runs
in a transaction; every upstream read of a walk happens before it, outside any transaction.


### What a first walk costs: the known-systems list

`GET /api/navigation/v1/systems` never calls SpaceTraders. What it lists is filled by the
walk of a system (its write phase, in the same transaction as the walk's own rows), on exactly two events: a session read of a system
that has no `system_fetches` row (its first walk), and `POST .../waypoints/refresh`; since meta#351 also the operator's `POST .../gate/refresh`, which re-reads only the system's gate (see the end of this section). A
`forceRefresh` read of a system that is already walked stays a plain walk. Everything else
(a second read, a second ship, a poll of the list, a retry) costs the game nothing, and there
is no timer.

One such walk makes, besides the walk pages:

- one read of the system itself (type and position), skipped when its record is stored and
  the call is not an explicit refresh;
- one read of the system's jump gate, only when the system has a gate that is neither
  `UNCHARTED` nor under construction. Gates of a newly reached system are mostly uncharted,
  so the usual extra cost is the one system read. `connections: []` then means "not read",
  not "no gate"; it stays empty until an explicit refresh finds the gate charted;
- one read per unseen system the gate lists, at most 10 per walk (a constant). The rest are
  stored as connections and listed by symbol only; an explicit refresh reads the next ones.
  A refresh replaces the stored connections only when its gate was actually read: a gate that
  is uncharted, under construction, gone, or answers 400 or 404 leaves them as they were.
  The same answer also stores the gate waypoint symbol of the system and of every system it
  lists (`gate_waypoints`, no extra request): `KnownSystem.gate` is what a jump to that
  system takes, or null when it is not stored.

So: a typical system is pages + 1 requests; a gate with 8 unseen ends is pages + 1 + 1 + 8;
the worst case is pages + 1 + 1 + 10. A gate answering 400 or 404 is not retried. Any other
failure of the own record or the gate on a **first walk** is logged and costs that one request
once: the walk still commits and nothing reads it again (only an explicit refresh, or another
system's gate listing it). A failed own record leaves a null position (the far ends of a readable
gate are still read); a failed gate leaves `connections: []` and reads no far end. An **explicit
refresh** is all or nothing: a failing record, walk or gate read fails
the request and changes nothing. A failing far end only stops the far-end reads. The walk holds
no database connection while it reads, so a slow walk blocks no other request; roughly 16
requests at st-gateway's pace in the worst case.

Concurrent walks share these reads (meta#274). Callers of one system that arrive together (GET
and POST alike) cost one walk of pages; callers of the same kind (all the GETs, or all the
POSTs) share one whole walk and its outcome, including its error. The one place the reads of two kinds add up: a
first-walk GET and a POST of the same *unwalked* system arriving together make the pages once, the
gate once per walk (so at most twice) and each far end once, and the own record twice when the GET
reads it first (the POST always reads its own) or once when the POST got there first. One POST
alone costs pages + own record + gate + far ends; together the worst case is 2 requests over that
(pinned by `WalkCoalescingIntegrationTest`). Both requests succeed or fail as they would alone: a
gate failing fails the POST only. A GET never takes a POST's
outcome and a POST never takes a GET's, because the first is best effort and the second all or
nothing. A system whose record another walk in flight has already taken is skipped, not read
twice and not waited for: that walk's commit stores it (if that walk fails, the record stays
unread until the next event that reads it).

### The gate re-read (meta#351)

The gate of a freshly reached system is usually uncharted, so its `connections` stay `[]` until
something reads it again. `POST /api/navigation/v1/systems/{systemSymbol}/gate/refresh`
(`universe:refresh`) is that something, for one system, at a fixed cost per request of this
service: **2 game calls** when the stored gate waypoint is charted and finished (the waypoint, then
the gate), **1** when it is still uncharted or under construction (outcome `UNCHARTED` /
`UNDER_CONSTRUCTION`, connections untouched), **0** when no gate is stored (`NO_GATE`). It never
walks the system, never reads the system record and never reads a far end: the far ends are
stored and listed by symbol only. (st-gateway may retry a 429 itself, as for every call.) A gate
answering 400 or 404 is `UNREADABLE`, nothing stored; any other failure is relayed and nothing
is stored. It waits for a walk of the same system, and concurrent clicks share one pair of calls.
Reads happen outside any transaction, then one short write; if the universe was reset between
the two, nothing is stored and the answer is `409`. Pinned by `GateRereadIntegrationTest`.

## Authentication

This service verifies no token itself. When a request carries a bearer token it asks
**auth-service** what that token carries — `POST /auth/v1/introspect`, shaped after
RFC 7662 — and decides only what its own route needs (auth-design.md decision 21,
meta#80 step 7). Before that it verified Clerk JWTs locally against `CLERK_JWT_KEY`; that
code, and the `nimbus-jose-jwt` dependency, are gone.

Every handler declares what it needs, on the handler method, in the fleet's vocabulary:

| Route | Declaration | No `Authorization` header | Bearer token presented |
|-------|-------------|---------------------------|------------------------|
| `GET /api/navigation/v1/…` (the 3 live-capable reads; the construction read is store only) | `@AllowPublic` | visitor; the stored row whatever its age, a miss is `401`; auth-service **not** asked | auth-service asked; the verified session may live-fetch on a miss |
| `GET /api/navigation/v1/systems` | `@AllowPublic` | visitor and session alike: the store only, never `401`, never a call to SpaceTraders (CLAUDE.md invariant 15); auth-service **not** asked | same answer |
| `POST /api/navigation/v1/…/refresh` (3 refreshes) and `POST /api/navigation/v1/systems/{systemSymbol}/gate/refresh` | `@RequireScope("universe:refresh")` | `401` | auth-service asked; `403` without the scope |
| `POST /api/navigation/v1/waypoints/{symbol}/construction/refresh` | `@RequireScope({"universe:refresh", "fleet:control"})` | `401` | auth-service asked; `403` with neither scope |
| `POST /api/navigation/v1/universe/observations` | `@RequireScope("fleet:control")` | `401` | auth-service asked; `403` without the scope |
| `GET /health`, `GET /api/navigation/health` | `@IgnoreCredentials` | answers | header never read, auth-service never asked |
| `GET /api-docs`, Swagger UI | ignore credentials (springdoc's own handlers) | answers | header never read |

The rules, in the order they are applied:

| Situation | Status | Message | auth-service asked |
|---|---|---|---|
| A mutating method on a route declaring no scope | `500` | `this route declares no required scope` | no |
| No `Authorization`, public read | — proceeds as a visitor | | no |
| No `Authorization`, or anything but exactly `Bearer <token>`, on a refresh | `401` | `a bearer token is required` | no |
| auth-service says `active: false` | `401` | `invalid or expired session` | yes |
| Active, but without a scope the refresh takes | `403` | `this action requires a scope this session does not carry` | yes |
| auth-service unreachable, slower than 1 s, non-2xx, unreadable, or rejecting our secret | `503` | `the authentication service could not process this request` | yes, once |

A presented token that does not verify is `401` on every route, public reads included — a
bad credential is never quietly downgraded to anonymous. `fleet:control` does not imply
`universe:refresh` (decision 20); only the construction refresh takes either (meta#589). The `403` names no scope. `Bearer abc def`,
`Bearer `, a non-Bearer scheme, a header holding any non-ASCII character, and more than
one `Authorization` line (whatever the lines hold, an empty one included) are all *no
credential*: a visitor on a read, `401` on a refresh, and auth-service is not asked.

**Every handler must declare.** At startup the service walks every `@RequestMapping`
handler method — its own and the libraries' — and refuses to start if one carries no
declaration, more than one, or declares a read-only intent (`@AllowPublic`,
`@IgnoreCredentials`) on a mutating method; the message names the mapping and the handler.
The walk does not see other handler types (static resources, the CORS preflight handler,
Spring's built-in `OPTIONS` responder): those are declared by type in `Declarations` and
resolved per request, and a handler type it does not name answers `500`. An undeclared
handler is never read as "public".

How Spring's own dispatch lines up with the fleet's rules:

- **`HEAD`** is dispatched by Spring to the `GET` handler of the same path, so it carries
  that handler's declaration: a visitor on a public read, a `401` on a guarded one.
- **`OPTIONS`** on a path whose handlers do not map it is answered by Spring itself, with
  an `Allow` header and no handler run. It takes the path's own intent: where every handler
  ignores credentials (health, API docs, `/error`) its `OPTIONS` ignores them too and never
  asks auth-service; elsewhere it is public, so a visitor proceeds and a bad token is still
  a `401`. A handler that maps `OPTIONS` explicitly is governed by its
  own declaration. The path's existence and methods are disclosed this way, as Express
  discloses them.
- **CORS preflights** are terminated by Spring's CORS handling (`CorsConfig`); no
  controller runs and no header is read.
- A **trailing slash**, a **case-variant path** or an unknown path matches no handler at
  all and is a plain `404`; Spring Boot's catch-all static-resource handler is switched
  off so nothing else answers it.

Auth failures use the fleet-wide `{"error":{"message":…}}` envelope with the same five
sentences as every other backend, so command-interface needs one parser for all of them.
This is the one place this service does not emit RFC 9457 problem details, and the
envelope is written before any controller runs, so the RFC 9457 handler never sees it.

A verified session is used twice: once here, to decide whether this caller may cause a
live fetch, and once again upstream, because the header it arrived on is forwarded to
st-gateway byte for byte so the gateway can pick the queue lane (decision 2). Only a header
auth-service vouched for is relayed; anything else reads as anonymous and is not passed on.

The behaviour is pinned by meta's `fixtures/introspection.json`, vendored into
`src/test/resources/introspection/` and driven case by case through the real interceptor
and HTTP client against a stub auth-service.

No SpaceTraders game credential is ever presented to this service: st-gateway holds the
only copy and injects it upstream (decision 5). The old `X-SpaceTraders-Token` and
`X-Priority` headers are gone; a stray one is ignored, never an error.

---

## Running it

Requirements: Java 21+. The Gradle wrapper is included.

```bash
./gradlew bootRun          # http://localhost:8080
./gradlew test             # tests only
./gradlew build            # compile, test, and build the executable jar
```

It needs a MongoDB that is a replica set (a one-node one is enough), because writes are transactions:
`docker run -d -p 27017:27017 mongo:8.0 --replSet rs0`, then `rs.initiate()` once in `mongosh`. The tests
start their own containers and need Docker.

Without MongoDB the service starts and stays up, `/api/navigation/v1` answers `503`, health says
`"store":"down"`, and it tries again every 10 s.

Upstream calls need st-gateway on `ST_GATEWAY_URL` (default `http://localhost:3002`).
Without it the service still starts and still serves everything already cached; live
fetches answer `504`.

### Configuration

| Environment variable  | Default                 | Description                                            |
|-----------------------|-------------------------|--------------------------------------------------------|
| `MONGODB_SRV_HOST`    | —                       | Production: the SRV host of the Atlas cluster. The service signs in as the host's AWS role (no password; never set `AWS_*` variables). Wins over `MONGODB_URI`. |
| `MONGODB_URI`         | `mongodb://localhost:27017` | Local and tests. |
| `SQLITE_DB_PATH`      | `./data/navigation.db`  | The file of the SQLite version, read once by the copy below and never written or deleted. |
| `SERVER_PORT`         | `8080`                  | HTTP port.                                              |
| `ST_GATEWAY_URL`      | `http://localhost:3002` | st-gateway base URL; `/proxy` is appended.              |
| `CORS_ALLOWED_ORIGIN` | `http://localhost:3000` | Comma-separated browser origins allowed on `/api/**`.   |
| `navigation.reset-watch.enabled` | `true` | Tests only (a property, not an environment variable): `false` switches the 60 s universe reset poll off. Never set it in a deployment. |
| `AUTH_INTROSPECTION_URL` | —                    | **Required.** The **full** introspection endpoint, `/auth/v1/introspect` included, POSTed to verbatim — never a base URL. It must end in `/introspect`: the universe reset check reads the sibling `/status`, and any other URL refuses to start. Production: `http://localhost:3005/auth/v1/introspect`. |
| `AUTH_INTROSPECTION_SECRET` | —                 | **Required.** Sent as `X-Introspection-Secret`. Printable ASCII, read raw: a `${…}` in it is part of the secret, never a Spring placeholder. Never the vault's `AUTH_SERVICE_SHARED_SECRET`. |

Without either introspection variable the service refuses to start, naming the one that
is missing; there is no auth-optional mode. `CLERK_JWT_KEY`, `CLERK_JWT_KEY_FILE` and
`CLERK_ISSUER` are no longer read and, since meta#80 step 10, are no longer set by the
stack or by compose; a value that is still present is ignored.

Locally, point it at a running auth-service, e.g.
`AUTH_INTROSPECTION_URL=http://localhost:3005/auth/v1/introspect` and the secret your
compose file gives auth-service.

### Container

`.github/workflows/container.yml`:

| Trigger                    | What runs                                                     |
|----------------------------|---------------------------------------------------------------|
| `pull_request` → `main`    | `./gradlew test`                                              |
| `push` → `main`, tags `v*` | Build and push a `linux/arm64` image on a native arm64 runner (the host is Graviton); SSM redeploy only for the tip of `main` |

Images are `ghcr.io/v-m-pioneer-trading/navigation-service:latest` and
`:sha-<full_commit_sha>`. `latest` is only tagged on the default branch. The
images are `linux/arm64` only (the host is Graviton); on an x86 machine, build
locally instead of pulling.

```bash
docker run -d --name navigation-service --restart unless-stopped \
  -p 8080:8080 \
  -e MONGODB_URI="$MONGODB_URI" \
  -e SQLITE_DB_PATH=/data/nav.db \
  -e ST_GATEWAY_URL=http://st-gateway:3002 \
  -e SPRING_PROFILES_ACTIVE=prod \
  -e AUTH_INTROSPECTION_URL=http://auth-service:3005/auth/v1/introspect \
  -e AUTH_INTROSPECTION_SECRET="$AUTH_INTROSPECTION_SECRET" \
  -v nav-data:/data \
  ghcr.io/v-m-pioneer-trading/navigation-service:latest
```

### The one-off copy from SQLite

At start, when the store is empty, was never copied into and the `SQLITE_DB_PATH` file exists, the service
copies it: one transaction, so a copy that breaks off leaves nothing and is tried again. It makes no game
request and leaves the file as it was. Requests answer `503` while it runs. It logs one line,
`Universe data copied from SQLite in N ms: waypoints sqlite=a mongodb=a, ...` (also shipyards,
constructionSites, systems, walkedSystems, connections, gateWaypoints); unequal counts copy nothing. Later
starts log `already copied`. Market rows in the file are not copied: market-service owns markets.

---

## API

Interactive docs at `GET /swagger-ui.html`, spec at `GET /api-docs`. The same spec is
committed as [`openapi.json`](openapi.json); see [OpenAPI spec](#openapi-spec).

| Method | Path                                                  | Description                                    |
|--------|-------------------------------------------------------|------------------------------------------------|
| `GET`  | `/health`, `/api/navigation/health`                    | Liveness. Unversioned; never reads a credential and never asks auth-service, so it stays up when auth-service is down. Answers `200` `{"status":"ok","store":"up"}`, or `"store":"down"` while MongoDB is not reached or the one-off copy has not finished. |
| `GET`  | `/api/navigation/v1/waypoints/{symbol}`                | One waypoint.                                  |
| `POST` | `/api/navigation/v1/waypoints/{symbol}/refresh`        | Re-fetch that waypoint.                        |
| `GET`  | `/api/navigation/v1/systems/{systemSymbol}/waypoints`  | Every waypoint in a system.                    |
| `POST` | `/api/navigation/v1/systems/{systemSymbol}/waypoints/refresh` | Re-walk the system.                     |
| `GET`  | `/api/navigation/v1/systems`                           | Every known system, from the local store only: never calls SpaceTraders. `x`, `y`, `type` null = "not read yet"; `connections: []` = no gate, or a gate not read yet (a gate is read on a first walk, on an explicit refresh and on the operator's gate re-read). `gate` = the system's jump gate waypoint symbol (the value a jump takes), null = not stored. |
| `POST` | `/api/navigation/v1/systems/{systemSymbol}/gate/refresh` | `universe:refresh`. Re-reads the system's stored jump gate (meta#351): at most 2 game calls (the gate waypoint, then the gate when charted and finished), 1 when it is uncharted or under construction, 0 when no gate is stored. Never walks the system, never reads a system record. Body `{outcome: READ\|UNCHARTED\|UNDER_CONSTRUCTION\|NO_GATE\|UNREADABLE, gate}`; `409` when the universe was reset during the read. See [What a first walk costs](#what-a-first-walk-costs-the-known-systems-list). |
| `POST` | `/api/navigation/v1/universe/observations`             | `fleet:control`. Stores what a scan, chart or construction supply call answered (body `{kind: scan-systems\|scan-waypoints\|chart\|construction-supply, data, receivedAt}`, answer 204); see [Observations](#observations). |
| `GET`  | `/api/navigation/v1/waypoints/{symbol}/construction`   | The stored construction site; see [Construction sites](#construction-sites). |
| `POST` | `/api/navigation/v1/waypoints/{symbol}/construction/refresh` | `universe:refresh` or `fleet:control` (meta#589: automation-service re-reads the site it has ships on). One game call. |
| `GET`  | `/api/navigation/v1/waypoints/{symbol}/shipyard`       | Shipyard data.                                 |
| `POST` | `/api/navigation/v1/waypoints/{symbol}/shipyard/refresh` | Re-fetch shipyard data.                      |

The shipyard routes answer with `X-Read-At` (meta#518): the instant the body was read from the game, the stored
row's time or now for a live read, for visitors too. It is absent if the stored time is unreadable.

Market data is market-service's (`/api/market/v1`, meta#480); this service has no market route and no market table.

### Observations

fleet-service hands over what a ship's scan, chart or construction supply ([Construction sites](#construction-sites)) answered, right after its own game call, with the operator's token (`fleet:control`). This service makes no game call for it and never writes `system_fetches`, so a system still gets its first walk. One short write transaction, after every check passed; any bad element (symbol, system match, integer position, more than 1000 elements, a body over 1 MiB) rejects the whole answer with `400` (`413` for size).

- `scan-systems`: adds each system not yet stored; a stored system is kept.
- `scan-waypoints`: overlays a waypoint that is already stored (type, position, orbitals, traits, and chart or faction when the scan carries them); modifiers, orbits and construction state stay. An absent waypoint is not inserted. A stored `UNCHARTED` trait stays when the scan carries no `chart`.
- `chart`: upserts the full waypoint.
- An answer received before the stored universe's reset date is dropped (still `204`).

Charting a jump gate does not fill its connections; only a gate read does (meta#351).

Every live-capable `GET` above (not the construction site or the system list) accepts `?forceRefresh=true`. It fetches live like the matching
`POST …/refresh`, but it is a `GET`: any verified session may use it, and an anonymous
caller gets `401`. Scopes guard only the `POST` routes.

```bash
# Cached read, no credential needed
curl http://localhost:8080/api/navigation/v1/waypoints/X1-FQ86-B29

# Live fetch on a miss: any session auth-service verifies
curl -H "Authorization: Bearer $CLERK_JWT" \
     http://localhost:8080/api/navigation/v1/systems/X1-FQ86/waypoints

# Forced re-walk: a session carrying universe:refresh (locally: node meta/scripts/mint-dev-token.mjs)
curl -X POST -H "Authorization: Bearer $CLERK_JWT" \
     http://localhost:8080/api/navigation/v1/systems/X1-FQ86/waypoints/refresh
```

Single resources return the raw SpaceTraders object. System listings wrap it:

```json
{ "data": [ { "symbol": "X1-FQ86-B29", "type": "ASTEROID", "...": "..." } ], "total": 24 }
```

`total` is the number of waypoints in this response, not SpaceTraders' page count.

### Construction sites

`GET .../construction` answers from the store alone, for everyone:
`{symbol, site: null | {isComplete, readAt, materials: [{tradeSymbol, required, fulfilled}]}}`.
`site: null` means "not stored"; it never calls the game. Two things write a site: a supply's
answer handed over to `/universe/observations` (kind `construction-supply`, only
`data.construction` is read, no game call; dropped when the stored site is already further, since
two answers can cross) and the refresh (one game call, shared by concurrent clicks, may lower a
number; 409 without a call when the stored waypoint is not under construction). A system walk reads
no sites. A complete site sets the stored waypoint's `isUnderConstruction` to `false`, and a later
walk cannot set it back; the jump list still needs the gate re-read. The other way round, a
waypoint stored as finished makes its site read as complete.

### Errors

[RFC 9457 problem details](https://www.rfc-editor.org/rfc/rfc9457), `application/problem+json`
— except the authentication rejections, which use the fleet's `{"error":{"message":…}}`
envelope and `application/json` (see [Authentication](#authentication)).

| Status | When                                                                              |
|--------|-----------------------------------------------------------------------------------|
| `400`  | Malformed waypoint or system symbol.                                              |
| `401`  | Invalid session anywhere; no session on a refresh (both the auth envelope); or an anonymous read with no stored row (problem details). |
| `403`  | A verified session without a scope the refresh route takes (auth envelope). |
| `503 the authentication service could not process this request` | A bearer token was presented and auth-service could not be asked (auth envelope). Distinct from st-gateway's relayed `503` below. |
| `4xx`/`5xx` from st-gateway | Relayed unchanged, with the gateway's own message and its `Retry-After` / `X-RateLimit-*` headers. That includes `404` for a waypoint that does not exist, `429` when the shared rate budget is spent, and `503 SpaceTraders credential not configured` when auth-service holds no agent token. |
| `504`  | st-gateway did not answer at all — unreachable, DNS failure, or no answer within the 300 s read timeout (per request; st-gateway's own retry ceiling is 5 × 30 s, plus an allowance for queue wait). |
| `502`  | st-gateway answered with something this service could not read.                    |
| `500`  | A cached row that can no longer be parsed (refresh the resource to clear it) — or a relayed gateway `500`. The message says which. `500 this route declares no required scope` (auth envelope) is a routing-table defect in this service, not something the caller did. |

Everything except the relayed row is this service's own verdict. The relayed row is
st-gateway's: it is the only party that talked to SpaceTraders and the only one that can
see whether a credential exists, so re-deciding its answer here would be a guess
overwriting a fact. A `401` can therefore arrive either way — from this service, meaning
your session — or relayed, meaning the agent token st-gateway injects was rejected; the
message says which. The rule and its conformance cases are
[specified in meta](https://github.com/V-M-Pioneer-Trading/meta/blob/main/docs/design/upstream-errors.md)
and driven from a vendored copy of its fixtures.

### OpenAPI spec

[`openapi.json`](openapi.json) is the OpenAPI 3.0.1 document `/api-docs` serves, committed
so the contract can be read, diffed and consumed without running the service.

```bash
./gradlew openapi
```

regenerates it: the whole application context through MockMvc, with no store
and the test stub of auth-service, so no external network and no real database (the stub binds a loopback port). The
output is the same bytes on Windows and Linux: keys sorted
(`springdoc.writer-with-order-by-keys`), tags sorted and the server pinned to `/`
(`OpenApiConfig`), LF line endings with a trailing newline (`.gitattributes` keeps a
Windows checkout LF too).

The 200 bodies of the waypoint, system-listing and shipyard routes (refresh POSTs
included) are typed `application/json` models from `api/schema`, open
(`additionalProperties: true`) and documentation only: the routes still pass the upstream
object through unchanged. `OpenApiBodiesTest` fails if one of them goes back to free-form.

CI's `test` job regenerates it on every pull request and push and fails if
`git diff openapi.json` shows anything, so a change to a route or an annotation commits
the regenerated file in the same PR. Pushes to main also sync it to meta's
`openapi/navigation-service.json` (meta#26, CI's `sync-openapi` job).

---

## Known limitations

- **No TTL on waypoints or shipyards.** If SpaceTraders ever mutates one — construction
  completing, a new shipyard appearing — the cached copy is wrong until someone refreshes
  it. Callers that care must pass `forceRefresh=true`.
- **A game reset empties the store, with a lag (meta#309).** The service reads auth-service's public
  `/auth/v1/status` (derived from `AUTH_INTROSPECTION_URL`, which must end in `/introspect`) at startup and
  every 60 s, with a 2 s timeout, and compares its `resetDate` with the one in `universe_state`. A newer date
  drops waypoints, shipyards, construction sites, systems, system walks, gate connections and gate waypoints in one transaction, and
  logs one `Universe reset seen` line; the next walk refills them from the game, so the refill costs the usual
  first-walk calls again (nothing else is spent: the check never calls the game). Limits: detection lags
  auth-service's own (up to 1 h near a predicted reset, up to 24 h otherwise); the date moves only after
  auth-service re-registered; `resetDate` is a date, so two resets on one day look like one; an older date is
  ignored. A walk already reading the game when the drop lands stores nothing. A failing status call is one
  WARN per failure streak and keeps the store. Other stores of old-universe data are out of scope.
- **A system listing is all-or-nothing.** There is no partial fill: the first listing
  request for a system walks every page before answering, which on a large system is
  several upstream calls in one request.
- **Single writer.** Writes go one at a time through a lock in the process, each in a transaction; reads run
  beside them. A walk's upstream reads run outside it. A second instance would not be covered by the lock.
- **Concurrent misses are coalesced, with a shared fate.** Simultaneous live fetches for the same uncached
  waypoint share one upstream call: followers wait for the leader's result, so they ride its lane (an
  operator joining an automation leader waits in `background`) and receive its error, including a
  429 `Retry-After`. A leader that hangs ends with `504` after the 300 s read timeout, which clears the entry and
  releases its followers with the same `504`; the next request starts a fresh upstream call. The timeout is per request: a single-resource flight is cut after one read timeout, a system walk may take one per page, and a waypoint miss that waits on a running walk of its system may wait one read timeout per page of that walk, then its own call. System listings are
  coalesced the same way (see "What a first walk costs"), within one instance only, with these
  consequences: the flight leader's `Authorization` header is used for every upstream call of the
  flight, and followers ride its lane and its error (including a 429 `Retry-After`); a joiner may
  get pages that began a few seconds before it arrived (bounded by one walk); a plain GET of a
  walked system during a refresh answers the old listing at once instead of waiting for the new
  one; a first-walk GET and a POST of the same unwalked system make the charting reads of both
  (a far end is read once; a gate, and the POST's own record, may be read twice: at most 2 requests over one POST); a single-waypoint miss waits for a walk of
  its system that is running. Other instances do not coalesce.
- **A store that loses a system's walked mark** re-walks that system on its next listing. Correct, just not
  free.
- **`shipyards` are never evicted.** Nothing prunes rows; the store grows with
  the number of distinct waypoints ever visited.
- **The container runs as root** and writes to a root-owned volume. Changing this needs a
  coordinated `chown` of existing deployment volumes, so it has not been done.
- **CI does not build the image on pull requests** — only tests run. A Dockerfile-only
  change is not verified until it reaches `main`.

## Related services

- **auth-service** — the only component that verifies a Clerk token. This service asks
  its `POST /auth/v1/introspect` about every bearer token it is shown, once, with a 1 s
  budget, no retries and no cache; when it cannot be asked, credentialed requests answer
  `503` and anonymous reads and health keep working.
- **st-gateway** — owns the SpaceTraders rate budget, the agent token, and the
  `interactive`/`background` priority queue. All upstream traffic goes through it, with
  the caller's Clerk session forwarded so the gateway can pick the lane.
- **SpaceTraders API** — `GET /systems/{system}/waypoints/{waypoint}`,
  `GET /systems/{system}/waypoints` (paginated, 20 per page),
  plus the `/shipyard` sub-resource.
  [Docs](https://spacetraders.stoplight.io/docs/spacetraders/11f2735b75b02-space-traders-api).

Contributing to this service? See [CLAUDE.md](CLAUDE.md) for the module map, invariants and
testing harness.
