# TransitClock reimplementation specification

This directory specifies the behavior of TransitClock — the Java system in this
repository — in enough detail to reimplement it in another language. Go is the
intended target. The specification is a combination of English-language
requirements and acceptance tests with concrete inputs and expected results.

**The Java code is the tie-breaker.** It remains the reference implementation:
where this specification and the Java code disagree, the Java code is right and
the specification has a bug; please fix the specification. The one exception is
where the specification says on purpose that a reimplementation should differ.
The full rule, which applies to every section, is in
[00-conventions.md](00-conventions.md#the-tie-breaker-the-java-decides).

## What TransitClock does

TransitClock turns two inputs into arrival predictions:

1. a **GTFS** static feed — the agency's routes, stops, trips, schedules and
   shapes;
2. a stream of **AVL** (automatic vehicle location) reports — a vehicle
   identifier, a position and a time, usually polled from a GTFS-realtime
   VehiclePositions feed.

For each AVL report it works out which trip the vehicle is running and how far
along that trip it is (*matching*), records when the vehicle arrived at and
departed from each stop, and predicts when it will arrive at and depart from
every stop ahead. The predictions are published as a **GTFS-realtime
TripUpdates** feed and through a REST API. A web UI offers maps, status pages
and reports over the historical data the system stores.

## How the system fits together

```mermaid
flowchart LR
    gtfs[GTFS zip] --> imp[GTFS import<br/>04]
    imp --> db[(Database<br/>01)]
    feed[AVL feed] --> avl[AVL ingestion<br/>05]
    db --> cfg[In-memory config snapshot<br/>04]
    cfg --> match
    avl --> match[Matching<br/>06]
    match --> arr[Arrivals, departures,<br/>headways, holding<br/>07]
    match --> pred[Prediction generation<br/>08]
    arr --> hist[History caches<br/>08]
    hist --> pred
    db -. reload at start-up .-> hist
    arr --> writer[Async DB writer<br/>02]
    pred --> writer
    arr --> acc[Prediction accuracy<br/>09]
    pred --> acc
    acc --> writer
    writer --> db
    pred --> svc[Service interfaces<br/>10]
    match --> svc
    cfg --> svc
    svc --> api[REST API<br/>11]
    svc --> rt[GTFS-realtime and SIRI feeds,<br/>commands<br/>12]
    rt -. pushAvl .-> avl
    api --> ui[Web UI<br/>13]
    db --> reports[Reports<br/>13]
    db --> tt[Offline travel-time update<br/>09]
    tt --> db
```

The numbers are the section files below. The dotted arrows are two paths
that are easy to miss. The commands API accepts AVL reports over HTTP
(`pushAvl`) and passes them, through the commands service of section 10, to
the same queue the AVL modules use. At start-up Core can refill the history
caches from arrivals and departures already in the database. Prediction
accuracy runs inside Core as a module: it samples the current predictions,
compares them with the arrivals and departures that follow, and writes the
result through the same writer.

In the Java system these boxes are spread over several processes:

- **Core** — one long-running JVM per agency. It loads the configuration
  snapshot, runs the AVL modules, matching, arrival/departure generation and
  prediction generation, keeps current vehicle state and predictions in memory,
  and writes generated data to the database through an asynchronous batched
  writer. It exposes its state over Java RMI.
- **API** — a web application (`api.war`) that turns HTTP requests into RMI
  calls against the Core for the requested agency, and renders JSON, XML,
  GTFS-realtime protobuf or SIRI.
- **Web UI** — a second web application (`web.war`) that calls the API from the
  browser and runs report queries directly against the database.
- **Command-line jobs** — GTFS import, schema generation, API-key and agency
  registration, and the offline travel-time update.

A reimplementation does not have to keep that process split. It does have to
keep the *boundaries*: the service interfaces in section 10 are the complete
list of questions that can be asked of the prediction engine, and the REST API
and feeds are defined in terms of them.

## Sections

| # | File | What it specifies |
|---|---|---|
| 00 | [00-conventions.md](00-conventions.md) | How requirements and acceptance tests are written. Read this first. |
| 01 | [01-domain-model-and-schema.md](01-domain-model-and-schema.md) | Every persisted entity and table; domain behavior on the entities; revisions. |
| 02 | [02-configuration-and-runtime.md](02-configuration-and-runtime.md) | The configuration system and the full parameter catalogue; Core startup; modules; the asynchronous database writer. |
| 03 | [03-utilities.md](03-utilities.md) | Geometry, time and string functions whose results affect output. |
| 04 | [04-gtfs-import.md](04-gtfs-import.md) | Reading GTFS, building trip patterns, stop paths and blocks, writing a configuration revision; the in-memory configuration snapshot. |
| 05 | [05-avl-ingestion.md](05-avl-ingestion.md) | AVL sources, the polling loop, the bounded AVL queue (which discards a waiting report, when its turn comes, if a newer one has arrived for the same vehicle) and its filter, playback. |
| 06 | [06-matching.md](06-matching.md) | Assigning vehicles to blocks; spatial and temporal matching; schedule adherence; vehicle state; timeouts. |
| 07 | [07-arrivals-departures-headways-holding.md](07-arrivals-departures-headways-holding.md) | What happens after each match: arrival and departure times, headways, holding times. |
| 08 | [08-prediction-generation.md](08-prediction-generation.md) | The prediction algorithms, the history caches they read, and the store of current predictions. |
| 09 | [09-travel-times-and-prediction-accuracy.md](09-travel-times-and-prediction-accuracy.md) | The offline travel-time update, schedule generation, statistics, and prediction-accuracy measurement. |
| 10 | [10-service-interfaces.md](10-service-interfaces.md) | The query and command contracts between the prediction engine and everything else, and their data shapes. |
| 11 | [11-rest-api.md](11-rest-api.md) | The HTTP API: URL scheme, keys, every endpoint and response shape. |
| 12 | [12-realtime-feeds-and-commands.md](12-realtime-feeds-and-commands.md) | GTFS-realtime TripUpdates and VehiclePositions output, SIRI, the commands API (including pushing AVL), the cache API. |
| 13 | [13-web-ui-and-reports.md](13-web-ui-and-reports.md) | Every page of the web UI and the exact semantics of every report query. |
| 14 | [14-operations-and-tooling.md](14-operations-and-tooling.md) | Monitoring, maintenance, command-line programs, agency-specific code, build and deployment. |
| 15 | [15-end-to-end-acceptance.md](15-end-to-end-acceptance.md) | Fixtures, test-harness requirements, system-level scenarios, reference values recorded from the Java system, and a plan for testing a reimplementation against the Java system. |
| — | [golden/](golden/README.md) | The recorded reference values as a machine-readable file, and the recorder that produced them. See "Recorded reference values" below. |

## Size and contents

Section files 01 to 15 hold about 1,550 requirements and a little over
1,000 acceptance tests in about 50,000 lines. Roughly 820 requirements are
Core, 660 Extended and 75 Legacy (the tiers are defined in
[00-conventions.md](00-conventions.md)); sections 09 and 13 have no Core
requirements. These are rounded figures. To count again:

```bash
grep -hoE '^\*\*\[[A-Z0-9]+-[0-9]{3}\]\*\* \((Core|Extended|Legacy)\)' docs/spec/[01][0-9]-*.md \
  | sed -E 's/.*\((.*)\)/\1/' | sort | uniq -c      # requirements per tier
grep -h '^#### AT-' docs/spec/[01][0-9]-*.md | wc -l    # acceptance tests
```

Each count includes the one example in `00-conventions.md`.

## Recorded reference values

Most acceptance tests take their expected values from an existing Java test,
from a fixture file, or from arithmetic shown in the test. Those sources say
little about exact prediction times, because the Java tests assert properties
("the prediction is not before the report"), not numbers. The directory
[`golden/`](golden/README.md) fills part of that gap with values printed by
the running Java system:

- `golden/wmata-5a-golden.txt` is the raw output. It pins, for one trip of
  the WMATA 5A fixture: the imported trip patterns, stop paths, path geometry
  and schedule-based travel times; and, for seven scripted vehicles, the
  match, schedule adherence and every prediction after each AVL report, and
  the arrival, departure and vehicle-event rows written to the database.
- `golden/GoldenRecorderTest.java` is the recorder. It is kept outside every
  Maven source root, so it is not part of any Java test suite.
- [`golden/README.md`](golden/README.md) defines every line of the file and
  gives the commands that record it again. Repeated runs in separate
  JVMs produced the same output (details there).

The values are presented as acceptance tests AT-E2E-150 to AT-E2E-159 in
[subsection 6.19 of section 15](15-end-to-end-acceptance.md#619-recorded-reference-values),
which is generated from the golden file. Requirement E2E-045 (Core) states
how closely a reimplementation must reproduce them. When the Java behavior
changes, record again and regenerate that subsection; do not edit it by hand.

## Reading order

To understand the system, read 00, then this file, then 06, 07 and 08 — they
are the prediction engine. Sections 01, 03 and 04 define the data those three
operate on, and are best read alongside them.

To plan a reimplementation, read section 15 next: it defines the fixtures and
test harness, and the harness shapes the design.

## Suggested build order for a Go reimplementation

This order is advice, not a requirement. Each step depends only on the steps
before it and can be accepted on its own using the acceptance tests named.

In every step, turn the acceptance tests into Go tests first and, where
possible, run the same inputs through the Java system as well (the pipeline
tests in `transitclockPipelineTests` boot a real Core for this). That finds the
remaining errors in this specification more cheaply than another reading of it.
Where the two disagree, the
[tie-breaker rule](00-conventions.md#the-tie-breaker-the-java-decides) applies.

"The Core part of" a section means its Core-tier requirements.

1. **Foundations** — geometry, time and CSV functions (03); the
   configuration system, the agency time zone and the settable clock, and the
   database connection (02); the entities and the schema, with a way to
   create the schema from nothing (01; schema creation in 14). Accept with
   the Core acceptance tests of 03, and with those of 02 and 01 that need neither
   an imported feed nor a running Core. The others belong to the step that builds
   what they use.
2. **GTFS import** (04), with its command line, and the in-memory
   configuration snapshot. Accept it when the WMATA 5A fixture imports and
   the snapshot has the recorded patterns, stop paths and travel times
   (AT-E2E-150, AT-E2E-151). This needs the first part of the harness of
   section 15: staging a fixture and importing it (E2E-010 to E2E-014).
3. **The engine shell and the test harness** — Core start-up, the module
   framework and the asynchronous database writer, with a flush operation for
   tests (02); building an AVL report, the ingestion filter, the executor and
   queue, and the AVL CSV reader (05); the rest of the harness of section 15:
   boot from a staged fixture, set the clock, inject one report synchronously, flush and
   query. Nothing is matched yet. Accept with section 6.1 of section 15
   and, for the tables that exist so far, sections 6.12 to 6.14.
4. **Matching** (06, all of it: block assignment, spatial and temporal
   matching, schedule adherence, vehicle state, vehicle events, timeouts),
   together with the travel-time primitives of 08 that temporal matching
   calls. The steps that follow a match (07) are empty hooks for now. Accept
   with sections 6.2 to 6.6 of section 15, except AT-E2E-053 and AT-E2E-054,
   which read arrivals, departures and predictions and wait for step 5.
5. **Arrivals and departures** (the Core part of 07) and **default prediction
   generation with the prediction cache** (the Core part of 08). Keep the
   arrivals and departures generated in the current process where the
   harness can read them by stop and day (E2E-024, PRED-146); the other
   history caches of 08 are Extended. Accept with AT-E2E-053 and
   AT-E2E-054, with sections 6.7, 6.8 and 6.11 of section 15 (and 6.9 if the harness can run the results stage on demand, E2E-034), with the trace replays AT-E2E-130 to AT-E2E-132, and then with every
   recorded value of subsection 6.19 (E2E-045).
6. **The outward interfaces** — the service interfaces (the Core part of
   10); the REST API (the Core part of 11) with API keys, web agencies and
   the two commands that create them (14); the TripUpdates and
   VehiclePositions feeds, the feed cache and the commands API with
   `pushAvl`, which feeds the queue of step 3 (the Core part of 12). Accept
   with the whole-system scenario AT-E2E-140, and with AT-E2E-120 to
   AT-E2E-123 for the operations that are implemented.
7. **Running unattended** — the polling framework, the GTFS-realtime
   VehiclePositions module and playback from the database (the rest of the
   Core part of 05); shutdown (02); the list of programs, the deployment
   topology and the runbooks (the Core part of 14). At the end of this step
   every Core-tier requirement is in place.
8. **Offline travel-time update** and **prediction accuracy** (09).
9. Extended-tier features as wanted: the history caches and the alternative
   prediction generators (08), headways and holding (07), SIRI and the cache
   API (12), monitoring (14), the web UI and reports (13).

## Mapping the Java architecture to Go

These are non-normative. Each section's "Porting notes" goes into detail.

| Java mechanism | What it is for | Suggested Go replacement |
|---|---|---|
| Core, API and web UI as separate processes joined by RMI | Keep prediction state in one place per agency; let a web tier serve several agencies | One binary; the service interfaces of section 10 as Go interfaces called in-process. Add a network transport only if the web tier must run separately. |
| Static singletons (`Core.getInstance()`, caches, managers) | Global access to per-agency state | One explicit per-agency engine value passed to its components; this also allows several agencies in one process and parallel tests. |
| Hibernate entities and HQL | Object-relational mapping | Plain SQL against the schema of section 01. Serialized-Java-object columns need a defined replacement; section 01 lists them. |
| The asynchronous batched database writer | Keep database latency off the matching path | A bounded channel per record type drained by a batching goroutine, with the same drop and back-pressure rules (02). |
| `Module` threads named in configuration | Pluggable long-running tasks | Goroutines started from a registry keyed by the configured name. |
| Class names in configuration selecting prediction, headway and holding generators | Pluggable algorithms | A registry of named implementations behind interfaces. Accepting the Java class names as aliases keeps existing configuration files working. |
| `synchronized` on the vehicle state | Serialize processing per vehicle | A per-vehicle mutex or a per-vehicle worker. Reports for one vehicle SHOULD be processed in time order. The Java system guarantees that only with its default of one worker thread; with more, its only protection is to discard a report that is older than the one most recently submitted for the same vehicle (at the queue, AVL-024) or not newer than the one last accepted for it (at the filter, AVL-037). |
| Settable system time | Playback and tests | A clock interface injected everywhere that reads the time. |
| Ehcache, JCS and memcached history caches | Keep recent arrival/departure history for the alternative generators | In-memory maps with the retention rules of section 08. |
| JSP pages | Server-rendered UI | Any server-side templates or a static front end over the REST API (13). |
| JAXB-annotated response classes | JSON and XML shapes | Structs with `json` and `xml` tags; the field names in section 11 are normative. |

## Known defects of the Java system

The specification describes what the Java system does, including where it
does something wrong. Such behavior is tagged **Quirk** at the requirement
it belongs to, with what the code does and whether a reimplementation has to
copy it. There are about 550 Quirk tags. To list them:

```bash
grep -n '\*\*Quirk' docs/spec/*.md
```

Most are small: an odd rounding, a misleading log line, a field that is
always empty. The ones below are the most consequential. Each was checked in
the Java source when this list was written. Read the requirement before
deciding whether to reproduce or fix the behavior.

| Defect | Where specified | What happens |
|---|---|---|
| Metrics pile up in memory when CloudWatch is not configured | OPS-029 (14) | Core records two timing values for every AVL report it processes. The lists are emptied only by the task that publishes to CloudWatch, and that task is started only when CloudWatch is configured. In the default configuration memory use grows for as long as Core runs. A second, bounded metrics queue raises an error on every submission once it is full. |
| Vehicles freeze on trips that have stops without times | Quirk on untimed stops under MATCH-260 (06), IPC-262 (10) | GTFS allows `stop_times.txt` to give times only at some stops. When a vehicle leaves a timed stop and the next stop has no time, every report raises an error until the vehicle reaches the next timed stop, or for the rest of the trip when that is the last stop. Its published position and predictions stay as they were, and no arrivals or departures are recorded. The REST endpoints for the trip, the timetable and the active blocks answer 400. If the last stop of a trip has no arrival time, the trip can have no end time. The import then fails and stores nothing, or every report that names the trip's block fails (GTFS-158, 04). A feed with an arrival and a departure time at every stop is not affected. |
| Arrivals and departures of frequency-based vehicles stop being recorded | Quirk under ARRDEP-094 (07), PRED-142 (08) | With the default settings, the first record that has a frequency start time raises an error in the trip-history cache, and so does every later one. In the observed run the vehicle's first five arrivals and departures were stored and then none. Predictions continue. |
| Moving vehicles on frequency-based loops are flagged as delayed | Quirks under MATCH-035 and MATCH-040 (06) | When a vehicle passes from the end of the loop to its start, the distance it travelled is computed as negative. It is then reported as delayed, and after eight minutes it can become unpredictable for one report. |
| Holding times cannot work | Quirk under ARRDEP-154 (07) | With a holding-time generator configured (none is by default), the first holding time produced raises an error that no guard catches. Each time, the arrival or departure record is lost and the rest of the processing of that report is abandoned. With the default settings of the generator the report's predictions are not affected. |
| `start_date` in TripUpdates is not always the service date | FEED-033 (12) | The date is taken from the clock time at which the trip starts. For a trip whose GTFS start time is 24:00:00 or later it is the next calendar day, not the service day the trip belongs to, so a consumer that joins on `trip_id` and `start_date` does not find the trip. The date is also wrong for an earlier start time once midnight has passed and the trip started 4 hours or more ago, and it can be wrong when the clocks change (last row of AT-FEED-004). |
| Every XML response of the REST API is an error | Quirk in "XML" of section 3.4 (11) | The packaged API lacks the library that writes XML, so a request that asks for XML is answered with status 500. JSON works. |
| An import without `-storeNewRevs` writes configuration revision 0 | GTFS-076 (04) | Without that option, and without an explicit revision number, the import does not start from the active revision. It always targets revision 0, whatever the database contains. If revision 0 already holds trips the import fails (next row). |
| Importing into a revision that already holds trips fails | GTFS-293 (04), DATA-038 (01) | The step that deletes the revision's old rows leaves two dependent tables, so the database rejects it. Nothing is changed, and the exit status is still 0. |
| A failed import reports success | GTFS-008 (04) | The import command logs an exception and exits with status 0, so a scheduled job cannot tell that the import failed. |
| Records are lost when the database goes down | Quirk under RUN-133 (02) | After a connection loss the writer opens a new connection pool at once. If the database is still down that fails, and the batch it was writing (up to `transitclock.db.batchSize` records per queue) is lost instead of being retried. |
| A Core that fails to start looks like a clean exit | Quirk under RUN-050 (02) | If the database cannot be reached at start-up, the process ends with status 0, so a supervisor that restarts only failed processes leaves it down. |
| The launch command in `docs/setup.md` section 8 does not work | Quirk under RUN-052 (02) | It does not set `transitclock.db.dbName`. The name does not fall back to the agency ID at that point, so Core tries to open a database called `null` and stops. |
| The checked-in DDL files cannot be used with the current code | DATA-263 (01) | One column of the trip-pattern join table has a different name there, so every import into a database made from those files fails. Databases made with `SchemaGenerator`, as the setup guide says, are not affected. |
| A running Core never notices a new revision | GTFS-332 (04), OPS-136 (14) | Core reads the active revision once, at start-up. After an import activates a new revision, Core keeps serving the old one until it is restarted. |
| The two-hour memory of a bad assignment does not work | MATCH-352 (06) | The code means to keep a vehicle off an assignment for two hours after another vehicle took its block or the block ended. Removing the block also clears the remembered assignment ID, so the next report with the same assignment counts as a new assignment and is matched at once. Two vehicles reporting the same block take it from each other on alternate reports. |
| Departure times are computed from an unmatched report | "T and P" in the Concepts of 07; ARRDEP-031 (07) | The arrival/departure generator asks for the report of the last successful match. The counter that would skip unmatched reports is reset before the generator runs, so it gets the report before the current one even if that report matched nothing. A departure can then be timed minutes late. The recorded values show it: AT-E2E-159, `golden-D` against `golden-F`. |
| Some times in event text are in the host's time zone | ARRDEP-111 (07); notes of AT-E2E-159 (15) | The "Left terminal late" vehicle event ends with a time formatted by a formatter that can be created before Core sets the agency time zone. On the recording host, in California, an 11:55 EDT departure of a Washington agency was written as `08:55:00 PDT`. |

Security is not covered by this table. Where a reimplementation has to do
something to be safe, the requirement or a **Security note** next to it says
what (`grep -n 'Security note' docs/spec/*.md`). Questions about the security
of the Java system itself go to the project's maintainers, in private, not to
a public issue.

### Surprising but intended

These look like defects and are not. Do not "fix" them without reading the
requirement.

| Behavior | Where specified | Why |
|---|---|---|
| A vehicle whose first report is in the middle of a trip, with no heading, is not matched | MATCH-130 (06); AT-E2E-152, AT-E2E-157 (15) | Without a heading the engine cannot tell the two directions of a route apart. It waits for a second report more than 100 m from the first, or for a report at a layover. A feed without headings therefore needs two reports before a vehicle that is already under way becomes predictable. |
| An AVL report more than ten years (10 × 365 days) old is discarded by the queue | AVL-040 (05); E2E-019 (15) | The ingestion filter compares the report's time with the real clock, not the engine clock, to reject reports with a broken timestamp. The fixtures are from 2016 and the tests inject their reports after the filter. A harness that sends them through the queue instead loses every one. |
| The test harness imports the 5A fixture with stop paths that are mostly straight lines | E2E-014 and the notes of AT-E2E-150 (15) | The pipeline tests import with a maximum distance between stops of 1000 m. That is how far along the shape the import looks for the next stop, and the first two stops of the recorded trip are 5.5 km apart. The import does not find the second stop on the shape, so its search stays within the first few hundred metres of the shape and it joins every later stop to the one before with a straight segment. The recorded values hold for that import only. |

## Decisions for the project owner

The specification describes what the Java system does. Before a reimplementation
starts, these choices need an owner's answer, because they change how much of
the specification applies:

1. **Which tiers.** Core only (a TripUpdates generator), or Core plus chosen
   Extended features. Legacy requirements are documented so that dropping them
   is a deliberate choice.
2. **Database compatibility.** Whether the Go system must read and write the
   existing PostgreSQL schema, so that it can replace a running Java Core and
   keep the existing web UI and reports working, or may define its own schema.
   Section 01 says which parts of the schema would have to stay identical.
3. **Configuration compatibility.** Whether existing `transitclock.*`
   configuration files must keep working unchanged.
4. **Quirks.** Each section marks behavior that looks like a bug. For each one
   the section says whether clients or stored data depend on it. The default
   recommendation is to reproduce a quirk when it changes feed or API output,
   and to fix it otherwise. "Known defects of the Java system" above lists
   the ones that most need a decision.
5. **Bit-for-bit or behavior-for-behavior.** Predictions depend on
   floating-point arithmetic and on the order in which reports are processed.
   Section 15 proposes comparing a reimplementation with the Java system within
   stated tolerances, not for identical output.
6. **One writer or two.** Whether a Java process will ever insert into a
   database after the Go system has inserted into it, as happens when the two
   run side by side during a gradual cut-over or when a cut-over is rolled
   back. If it will, the Go system has to allocate generated
   row IDs exactly as the Java persistence layer does, in blocks taken from
   the same sequences (DATA-006 in section 01), or the two will collide. If
   the Java system never writes again once the Go system has started, that convention does not
   matter and any ID scheme that respects the existing rows will do.
