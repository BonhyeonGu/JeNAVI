# Design

## Source of truth
Status: Active. Date: 2026-09-24. Surface: `/fast`, the CityGML / IndoorGML dataset explorer. Evidence: FastView.vue, BrowserView.vue, App.vue, the staged IndoorGML Turtle and corrected CityGML RDF, and the two source dataset READMEs. A browser capture of the existing `/fast` at 1600px confirmed the GML-identifier list and narrow layout. No earlier design brief was present.

## Brand
JeNAVI is a research workspace for inspecting smart-city knowledge. Use graphite surfaces, paper-colored text, and precise architectural linework. Trust comes from real geometry and inspectable RDF links. Avoid invented building photographs, invented floor numbers, and decorative dashboard metrics.

## Product goals
Choose a building, understand its indoor spaces and connections, and follow their ontology relationships. Keep the general browser available. Success means every pictured selectable space leads to its real RDF resource and its CityGML reference when present. Full BIM rendering and route planning are outside this change.

## Personas and jobs
Researchers and smart-city data engineers inspect the loaded dataset on desktop, compare buildings, and verify how indoor navigation spaces connect to CityGML resources.

## Information architecture
`/fast` starts with a compact searchable building gallery and numeric dataset counts. No promotional hero box. Selecting a building opens a Unity-inspired workspace: a building → storey → space hierarchy on the left, spatial view in the center, and selected-resource inspector on the right. Selection controls live in the hierarchy rather than repeated floor chips, space cards, and model buttons. Related RDF resources are progressively disclosed. Existing browser, query, realtime, and administration routes remain available.

The room panel’s **그래프로 보기** opens a dialog showing the room’s RDF neighbourhood. Closing it returns to the same room.

## Design principles
Data comes before decoration. Building thumbnails must show solid volumes with side faces and roofs from dataset geometry, not only stacked floor outlines. Storeys must derive from the dataset's CityObjectGroup storey number and room Role membership, never rounded height bins. Unresolved membership remains explicitly unassigned. Empty or unsupported geometry remains inspectable through the hierarchy. Keep selection visible and navigation reversible.

## Visual language
Use graphite surfaces, gray context, and orange selection in both spatial views. Separate tools with thin rules and give the drawing more width than any tool. Use solid route lines and dashed window connections. Stack the plan and solid views under one selection label. Both views show the same range, with the active space emphasized within its surroundings. Put the floor-membership note below the workspace. SVG previews use geometry from the loaded model.

Graph columns follow hop count from the central CityGML room, with IndoorGML on the left and STA on the right. Nodes reuse Fast model colours with orange CityGML, purple IndoorGML and blue STA outlines. `rdf:type` links lead to outlined class boxes. Folded groups have dashed outlines.

## Components
Dataset API types/client, solid building thumbnail, keyboard-navigable HierarchyTree, spatial diagram, resource inspector, and FastView orchestration. Components live under `frontend/src/components/city/`; endpoint client under `frontend/src/api/city.ts`. Feature styles stay scoped. App.vue only widens `/fast` and handles responsive navigation.

`frontend/src/components/graph/` contains `GraphDialog`, `RoomDiagram`, `NodeInspector` and `layout.ts`. The graph client is `frontend/src/api/staGraph.ts`.

## Accessibility
Semantic buttons and headings, visible keyboard focus, labels on search/filter controls. The tree exposes level, expanded/selected state, and sibling position, with arrow keys, Home/End and Enter support. Space selection is available through both tree and SVG. SVG must have an accessible title; do not rely on color alone. Respect reduced motion.

## Responsive behavior
Use up to 1600px on desktop for `/fast`. Gallery adapts from four/three columns to two/one. Explorer uses hierarchy, diagram, and inspector on wide displays, stacked panels on narrow screens. Keep the hierarchy scrollable within its panel without page overflow.

## Interaction states
Explicit loading, retryable failure, empty dataset/search, and missing geometry states. Reset selected space when building changes. Ignore stale requests when selection changes. Resource navigation has back navigation and a clear current target. Do not poll static building data.

While open, the dialog refreshes only observation history every 10 seconds.

## Content voice
Korean, concrete, concise. Prefer 건물, 층 · 부위, 실내 공간, 연결, 속성. Preserve source names and distinguish unassigned spaces. Technical URIs belong in the inspector.

## Implementation constraints
Vue 3 + TypeScript + scoped CSS/SVG; Kotlin/Spring + Apache Jena. No new dependencies. Dedicated backend controller/service/repository/DTO in `jenavi.city`; existing Ontology.readTx is the Jena access boundary. Read current loaded model, not a separate file copy. Bound previews and avoid repeated full graph scans. Verify frontend typecheck/build, focused backend tests, API against the staged dataset, and browser interactions at desktop/mobile sizes.

## Open questions
The refreshed RDF represents storeys as CityObjectGroups with `storeyNo_*` / `F01` or `B01` labels; group members with Role `room` link through IndoorGML external references. Unmatched cells remain under 층 미지정. Thumbnails use actual IndoorGML solid faces because CityGML exterior geometry is distributed across many wall and installation resources. These are indoor volume schematics, not complete exterior models. No blocking questions remain.
