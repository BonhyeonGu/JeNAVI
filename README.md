<div align="center">

<h1>Jenavi</h1>
KBMS supporting web API-based queries and commands<br/><br/>

<picture><img src="https://img.shields.io/badge/-Kotlin-7F52FF?style=flat-square&logo=kotlin&logoColor=FFFFFF" alt="..."></picture>
<picture><img src="https://img.shields.io/badge/SpringBoot-6DB33F?style=flat-square&logo=springboot&logoColor=FFFFFF" alt="..."></picture>
<picture><img src="https://img.shields.io/badge/-ApacheJena-61a6f0?style=flat-square&logo=1&logoColor=FFFFFF" alt="..."></picture>

</div>

## Acknowledgment

This repository is intended solely for development purposes and not for deployment. The deployment repository is managed under the authority of the [DT-DL Lab](https://aidtlab-dau.github.io/) at Dong-A University.

## Demo

<div align="center">

![Demo](https://github.com/user-attachments/assets/4994e7a3-a8d9-4c64-94c6-f0248041d67f)

</div>

## Description

Jenavi is a custom API web service built entirely on Apache Jena, operating independently without relying on Fuseki. This service provides web-based functionality to facilitate the use of ontologies with Knowledge Base Management Systems (KBMS). Its web interface supports SPARQL queries and storing and updating RDF data.

## Features

- **Storage Mode Selection (Experimental)**
  - Choose between **TDB** (disk-based storage for large datasets) or **On-Memory** (for fast processing and experimental testing).
- **RDF Data Management**
  - **Upload:** Easily upload external RDF files into the system.
  - **Initialization:** Clear and reset all currently loaded information in the storage to a clean state. `GET /api/init` answers HTTP 403 unless called from the server host itself.
  - **Aggregation & Reasoning:** Aggregates pre-prepared OWL and instance RDF at runtime, passes them through a reasoner, verifies, and then loads them.
  - **Functional Operations:** Store and update instance RDF data as needed.
- **SPARQL Query Execution**
  - Executes queries mapped to specific routes or supports a webpage form using SELECT to retrieve and return data.
- **Data Browser**
  - A built-in instance browser to intuitively check the currently loaded triples and graph structures.
- **Building Explorer (`/fast`)**
  - Select a building using solid previews derived from IndoorGML geometry, then browse a building → CityGML storey CityObjectGroup → indoor space hierarchy. The center diagram and right inspector follow the selection; the general browser remains available.
  - Read-only dataset APIs: `GET /api/city/buildings`, `GET /api/city/buildings/{id}`, and `GET /api/city/resource?uri=...`. The resource inspector limits each relationship direction to 100 statements and literals to 2,000 characters; the general browser remains available. The dedicated `jenavi.city` package separates HTTP, Jena traversal, presentation mapping, and the dataset's limited WKT reader.
  - Storey labels use CityObjectGroup `storeyNo_*` plus its `F01` / `B01` alias; rooms are joined through `CityObjectGroup.groupMember` → Role `room` → `Role.groupMember` and IndoorGML `externalReference/uri`. Unmatched cells remain under “층 미지정”. Floor numbers are never inferred from height.
  - Building previews show sampled indoor solid faces, not a complete exterior BIM model. The plan uses outer footprint rings; holes and unsupported geometry are not rendered. Every space remains available in the hierarchy.

## Local IndoorGML and CityGML data

The project is staged for in-memory startup (`USE_TDB` unset or `false`). On startup,
Jenavi loads local RDF files from `_OWL/` and `_RDF/` into the Jena model without
following remote `owl:imports` during startup or reset.
The local dataset contains `_OWL/indoorgml.ttl` and `_OWL/citylink.ttl`,
32 IndoorGML Turtle files in `_RDF/3_indoorgml-rdf/`, 32 corrected CityGML
RDF/XML files in `_RDF/5_citygml-rdf-corrected/`, and 32 CityLink Turtle files
in `_RDF/6_indoor-citygml-links/`. Snowdon Towers is excluded from all three
sets. The alternative RDF/XML or Turtle serializations are omitted where they
duplicate the imported data.
Run the application from the project root so these relative paths resolve.
These large local data files are ignored by Git and are not bundled into the JAR.

## Smart City Lab observations

The Quick Start plan projects STA 2.0 Thing Location points onto the EPSG:5186
floor plan for rooms linked by CityLink in `_RDF/8_sta-smartcitylab/`. Circles mark
sensors and triangles mark actuators. Selecting a room shows each device's latest
observation result, units, and phenomenon time or its declared tasking capabilities through
`GET /api/city/sensors?room=<CityGML URI>`.

The room panel's actuator tab lists each tasking capability with a parameter
form. Sending asks for confirmation in the browser and posts the command through
the Command API below. If the server rejects it, the panel shows the reason.

**그래프로 보기** opens a dialog with the selected room's RDF neighbourhood, read
through `/api/query`. The CityGML room sits in the middle with its building,
CityObjectGroup role and floor group (orange). IndoorGML cells, states and
boundaries linked by `citylink:correspondsToCityObject` are on the left
(purple). STA Things and Features linked by `citylink:locatedInCityObject` and
`citylink:representsCityObject`, with their Datastreams, Sensors,
ObservedProperties, Locations, TaskingCapabilities, Actuators and FeatureTypes,
are on the right (blue). `rdf:type` links lead to class nodes in the top row.
Nodes show prefixed IRIs and the node's own `sensorthings:name` or `igml:name`.
When more than four neighbours share one predicate, three are shown and a `+N`
marker expands the rest. Each Datastream shows its three latest archived
observations and the stored count, refreshed every 10 seconds while the dialog
is open. Selecting a node lists its RDF triples (the first 200) and, for STA
entities, the FROST source JSON from `GET /api/sta2/source?uri=<entity IRI>`.
That endpoint accepts only canonical IRIs
(`http://aidtlab.com:49711/FROST-Server/v2.0/<Collection>(<id>)`) of Things,
Datastreams, Sensors, ObservedProperties, Observations, TaskingCapabilities,
Actuators, Locations, Features and FeatureTypes. It sends one GET without query
options to the configured STA endpoint. Other IRIs return 400 and a missing
entity returns 404.

Jenavi starts STA 2.0 collection in the background by default. Use the Real-time
tab to pause or resume it, or set `STA2_START_ON_BOOT=false` for manual startup.
`STA2_HISTORY_FROM` accepts a date in `YYYY-MM-DD` interpreted at midnight in
Asia/Seoul. It defaults to `2026-11-19`.

The collector discovers the numeric Datastream IDs visible to the FROST read
account. It reads the newest observation for new streams, then polls greater
IDs from the saved cursor. It also walks the historical pages from the
configured date in the background, reusing already stored observations and
committing the historical checkpoint with each page. The local RDF archive
is `_db/sta2-observations/`. The live ontology holds a rolling 24 hours of
observations by phenomenon time, including after startup and ontology reset.
Default SPARQL reads join the live ontology and the full archive, with
duplicate triples removed from the default graph. Use `GRAPH
<urn:jenavi:ontology>` for the live graph and `GRAPH <urn:jenavi:archive>` for
archived observations. The query page also offers an archive-only target.
`STA2_ARCHIVE_INTERVAL_SECONDS=60` retains the latest observation per stream
in each minute for both new observations and backfill.

Keep the read account in the Git-ignored `.sta2-local.properties` at the project
root as `STA2_USERNAME` and `STA2_PASSWORD`. Configure `STA2_REST_BASE` there for
a secured STA 2.0 endpoint or local SSH tunnel.
The default endpoint is `http://aidtlab.com:49711/FROST-Server/v2.0`. With
remote HTTP Basic authentication, credentials are sent only when
`STA2_ALLOW_INSECURE_HTTP=true` is explicitly set. HTTP sends those credentials
without transport encryption. `STA2_POLL_SECONDS` defaults to 15. Stored values
remain available when collection is disabled.

The same collector periodically reads FROST Actuator and TaskingCapability
definitions and Tasks created on or after `STA2_HISTORY_FROM`. Pending Tasks
are refreshed by ID. Their current status and `runLog` are preserved in RDF.
These are read-only requests to FROST.

To collect device-reported state, configure an authorized STA Plane console
endpoint as `STA2_PLANE_BASE`, with its separate console credentials as
`STA2_PLANE_USERNAME` and `STA2_PLANE_PASSWORD`. Use HTTPS or a loopback tunnel.
The collector reads `GET /api/actuators` and keeps the latest state and snapshots
when the state changes. The endpoint exposes the latest report only, so reports
before collection began cannot be backfilled. `dct:created` records Jenavi's
collection time, and `dct:date` records device report time when available.
The `actuation` field of `GET /api/sta2/status` shows whether each source is
connected, unavailable, waiting, or unconfigured.

### Command API

`GET /api/v1/tasks/{id}` returns the Task status, requested parameters, and
log from the FROST RDF archive. An accepted command becomes visible here after
the collector polls. Quick Start shows the last command and, after an unfinished
or unsuccessful command, the latest completed command separately.

`POST /api/v1/tasks` accepts a numeric `capabilityId` and a `parameters` object.
It returns HTTP 202 with the Task ID and dispatch status. STA Plane validates
the parameters and dispatches the Task. Check Task history before resending a
command whose response was lost.

To enable submission set `STA2_COMMANDS_ENABLED=true`. With a server-side
`STA2_COMMAND_TOKEN` of at least 32 characters, clients present it as an
`Authorization: Bearer` token over HTTPS or from loopback. Without a token,
every REST and MCP caller may submit commands; this demo mode has no access
control. Configure the Plane console with `STA2_COMMAND_BASE`,
`STA2_COMMAND_USERNAME`, and `STA2_COMMAND_PASSWORD`. Its transport must be
HTTPS unless `STA2_COMMAND_ALLOW_HTTP=true`, which sends the console
credentials unencrypted.

## Smart Village API pilot

Fetch `GET /api/openapi.json` from the running Jenavi server for REST routes,
parameters, request and response schemas, and examples. The source document
is [openapi.json](src/main/resources/static/api/openapi.json).
MCP clients also receive this path in the server's connection instructions.
Use the IDs returned by the REST entity endpoint when making REST requests.

Use the read-only pilot API at `http://localhost:8080`. Entity IDs in responses
can be passed to other pilot endpoints. Response provenance identifies the
underlying RDF resources.

| Endpoint | Example use |
| --- | --- |
| `GET /api/v1/entities?q=...&type=space` | Find a room by name and get its ID, building, and floor. The same search supports devices and observed properties. |
| `POST /api/v1/observations/query` | Get latest values, rank like measurements, read recent series, or evaluate a supplied threshold. |
| `POST /api/v1/routes/plan` | Calculate a candidate route between spaces or to an exit candidate, with optional closure constraints. |
| `POST /api/v1/spatial/nearby` | Find modeled windows, doors, rooms, sensors or buildings by distance from an entity or a point. |

For example, send the following JSON body to the observation endpoint with
`Content-Type: application/json`. This ranks sensors measuring CO₂. Several
sensors may be located in the same room.

```json
{"mode":"ranking","metric":"co2","limit":3}
```

The default freshness limit is five minutes and can be overridden with
`maxAgeSeconds`. Time-series queries default to the last 30 minutes. The API
uses SPARQL to join live stream definitions with observations from TDB2 for
any range without fetching FROST. `from` must be at or after
the configured history start and `from < to <= now`. Archive series reads
also accept `lookbackSeconds` for a relative interval ending at the server's
current time. Use `lookbackSeconds: 300` for the last five minutes in `ranking`,
`series`, `assessment`, or `aggregate`, and omit `from`, `to` and `pageFrom`.
In ranking it sets the age limit for the latest reading and takes precedence
over `maxAgeSeconds`. Existing ranking calls can still use `maxAgeSeconds`.
Series reads return a time page from `pageFrom` through `pageTo`. When `nextFrom`
is present, use it as `pageFrom` and pass the resolved `from` and `to`.
MCP also returns the continuation arguments in `reuseHint.nextArguments`.
Archive reads cap output at 10,000 observations and check a ten-second work
budget. Each series field returns up to 1,000 samples per page. Narrow
the device scope if the work budget is reached. `historyCoverage` is
`unverified` (collection/backfill gaps may remain), or `truncated` when a
read limit is reached. Archive assessments remain `unknown` while coverage
is unverified; comparison counts describe available samples only.
Assessment accepts a `threshold` with `operator`,
`value`, `unit`, and `source`. An omitted threshold returns an unknown
assessment. `assessment.exceedingSamples` counts matching samples in the interval.
Each item's `value` and `time` are its latest sample in that interval.
Pass `expectedIntervalSeconds` to count gaps between samples.

Use `mode: "aggregate"` with a single `metric`, time bounds and
`aggregation: { "bucketSeconds": 60, "groups": [{ "space": "<space ID>" }] }`
to average numeric observations over common UTC buckets. Each group can use
one `space` or a list of `things`. The calculation keeps the latest numeric
value of each selected field in each bucket, keeps buckets with a value for
every selected field, then averages the fields in each group within each
bucket. The response reports the common bucket count and mean of those
bucket averages per group. The interval includes `from` and excludes `to`.
Truncated reads return no partial aggregates.

Search with `type=actuator&space=<room ID>` to find a room's installed control
devices. For routes, pass the building's dataset ID as `building`, the origin
ID as `from`, and either a `to` ID or `destination: "outside"`. Use
`blockedSpaces` and `blockedTransitions` for known closures. A candidate
depends on the IndoorGML graph and the supplied closures. Verified exits and
current obstruction data are needed to confirm an evacuation route.

For geometric proximity, send a REST entity ID as `originId`, or supply
`coordinates` with `crs`. `EPSG:5186` takes easting, northing in metres in
Jenavi and `OGC:CRS84` takes longitude, latitude in degrees. In 3D, the
third coordinate uses metres and the dataset's vertical datum. Choose
`targetType` (`window`, `door`, `room`, `sensor`, or `building`) and optionally
scope by `building`. The operation measures straight-line proximity to the
stored geometry. Use the route endpoint for IndoorGML passage routes.

Use `GET /api/v1/spatial/surfaces?entityId=<entity IRI>` to page through the
MultiSurfaces directly linked by `geo:hasGeometry` to any RDF entity. This works
for rooms, walls, windows and other objects with that relation, regardless of
their class. Supply exactly one of `entityId` or `building`. The `building`
selection traverses a building's exterior geometry and accepts its catalog ID
or full CityGML Building or CityModel IRI. REST and MCP accept full entity IRIs
or compact MCP identifiers such as `citygml:…`.
Supply a returned `id` as `geometryId` to read its complete polygons and their
exterior and interior rings. `limit`
defaults to 5 and accepts 1–20 surfaces or polygons. Pass `nextCursor` unchanged
as `cursor` with the same entity or building and geometry selection to continue. A null
`nextCursor` marks the final page. Polygon coordinates use `EPSG:5186` easting,
northing and optional Z in metres. Each polygon page carries at most 1,500
positions. The service reports HTTP 422 if a single polygon exceeds that limit.
Check closure and topology before using these surfaces to calculate a volume.

## Model Context Protocol (MCP)

Connect a Streamable HTTP client to `http://127.0.0.1:8080/mcp` using the
same port as Jenavi. The server lists these read-only tools:

| Tool | Use |
| --- | --- |
| `find_entities` | Resolve building, room, device or metric names to IDs. Use `type=door` or `type=window` to resolve doors or windows. |
| `describe_entity` | Discover direct RDF properties, links, datatypes and CityGML named attributes for an entity ID. |
| `get_latest_observations` | Read the latest value and freshness of matching sensor fields. |
| `rank_observations` | Rank one metric's fresh latest values within `lookbackSeconds`. Use `groupBy: "space"` to rank rooms by their mean value. |
| `get_observation_series` | Read archived samples over an interval, with gaps and an optional threshold count. |
| `aggregate_observations` | Average one metric over sensor groups in common UTC buckets. |
| `find_nearby` | Find windows, doors, rooms, sensors or buildings by distance between the nearest parts of both geometries. Use `originIds` to compare many origins in one call, with one nearest target per origin. Use `targetIds` to specify targets. You can also supply 2D or 3D `coordinates` with `crs`. |
| `list_surfaces` | Page through an entity's directly linked MultiSurfaces using `entityId`, or building exterior surfaces using `building`. Add `geometryId` for complete polygon pages and `cursor` to continue. Use `mode: "measure"` with `entityIds` to compare total surface area (m²) and closed-shell volume (m³) for up to 50 entities. |
| `plan_route` | Compute IndoorGML route candidates, with optional blockage constraints. |
| `list_room_actuators` | Read installed actuators and their latest command and latest completed command. |
| `get_task_status` | Read a FROST Task's parameters, processing status and run log by ID. |

For example, ask the client to find `모니터룸1`, then use the returned space
ID to fetch CO₂ readings or list the room's latest actuator commands. For a
route, use the space ID and `building.id` from the entity result. Route
results are candidates. Task status reports command processing only.

Tools that take building, room, device, metric or geometry references return
`status: "unresolved"` for unknown IDs or names, with up to three canonical
suggestions. `status: "empty"`
means every reference resolved but no data matched. You can use a CityGML
room ID or any of its IndoorGML cell aliases. Results use the CityGML room ID.
MCP results omit the legacy `epsg5186` key from Thing properties because those
coordinates do not give the device position. The RDF data, web UI and REST API
keep the key.

With the command submission settings above, MCP exposes `submit_task`. Resolve
the actuator with `find_entities`, pass its `capabilities[].id` as `capability`,
and supply an object of `parameters` following the capability definition. Read
the returned Task ID with `get_task_status` after the collector polls.
`submit_task` is listed and callable only for requests that carry the
`STA2_COMMAND_TOKEN` bearer over HTTPS or loopback. `JENAVI_MCP_TOKEN` grants
the read tools only, so the two secrets stay different. A command-token
request is also accepted where `JENAVI_MCP_TOKEN` is required.

For an ad hoc question, use `find_entities` to resolve names, then use the
selected item's `describe` call. Jenavi shortens known resource namespaces to
`citygml:`, `indoorgml:` and `sta:` in MCP results, and vocabulary namespaces to
`citylink:`, `igml:`, `sensorthings:`, `bridge:`, `core:`, `bldg:`, `gen:`,
`grp:`, `app:` and `tran:`, so results carry fewer fetchable-looking `https://` IRIs. Pass those
identifiers unchanged to follow-up tools or REST. Named CityGML attributes such as `Dimensions.Area`,
`Dimensions.Perimeter`, and `Dimensions.Unbounded_Height` are in `genericAttributes`.
Use `attributeName` to look up an exact attribute once its name is known.
Use `view: "properties"` to list predicates and named attributes with their
stored datatypes and explicit units before fetching a value.
Use `includeIris: true` in `describe_entity` to see full RDF IRIs.

Enable `JENAVI_MCP_ENABLE_SPARQL=true` on an advanced MCP instance to expose
`query_sparql` for read-only `SELECT` and `ASK`. Pass compact IDs in `bindings`,
for example `[{"variable":"room","id":"citygml:example_pre#GML_1"}]` for `?room`.
The vocabulary prefixes are predeclared, so `citylink:locatedInCityObject` works
without a `PREFIX` line. Entity prefixes (`citygml:`, `indoorgml:`, `sta:`) are not:
pass entity IDs through `bindings`.
The combined default graph and `urn:jenavi:ontology` and `urn:jenavi:archive`
are available. Check `truncated` and `valuesTruncated` before using results.
REST SPARQL queries remain available through `/api/query`.

Each observation tool returns a `reuseHint` with the tool name and resolved
arguments. Keep the hint in the client conversation for repeated questions
about the same scope. Call the tool again using those arguments instead of
looking up the room again. Reuse explicit timestamps for fixed intervals and
`lookbackSeconds` to resolve a fresh relative interval on the server.

By default `/mcp` accepts native clients over loopback. Other devices can
use an authenticated SSH tunnel to the existing port, or connect to the
same `/mcp` path over HTTPS with a bearer token. Set `JENAVI_MCP_TOKEN` to
a secret of at least 32 characters to require `Authorization: Bearer <token>`
on every MCP request. Direct non-loopback connections also require HTTPS as
seen by Spring. With a reverse proxy, route only `/mcp`, preserve the
authentication header, and configure trusted TLS forwarding. Browser-origin
requests are rejected. The endpoint is stateless and uses JSON responses.

For a temporary demo, set `JENAVI_MCP_ALLOW_REMOTE=true` and connect directly
to `http://<Jenavi-host-IP>:8080/mcp` from another device. This permits plain
HTTP and accepts requests without a bearer token when no token is configured.
Enable it on a trusted demo network. The existing port also serves Jenavi's
other web and API routes.
