# 05 — AVL ingestion

> **Tie-breaker.** Where this section and the Java code disagree, the Java code
> decides, except where the section states a departure on purpose. See
> [00-conventions.md](00-conventions.md#the-tie-breaker-the-java-decides).

## 1. Scope

This section specifies how vehicle-location data enters a Core process: every
supported input source, the conversion of each source's records into AVL
reports, the queueing and filtering applied to those reports, and the point at
which a report is handed to the matching pipeline.

The section ends at the call `AvlProcessor.processAvlReport(report)`. It was
derived from these parts of the Java source (paths relative to
`transitclock/src/main/java/org/transitclock/` unless a module name is given):

- `avl/**`, including `avl/calAmp`, `avl/via`, `avl/socket`, `avl/amigocloud`
- `feed/**` (the GTFS-realtime VehiclePositions reader and `OctalDecoder`)
- `ipc/jms/**`
- the AVL-source modules under `custom/**`
- `transitclockTraccarClient/**` and `transitclockBarefootClient/**`
- `transitclockIntegration/src/main/java/org/transitclock/playback/PlaybackModule.java`
- the parts of `db/structs/AvlReport.java` (`validateData()`, `setAssignment()`,
  the constructors), `configData/AvlConfig.java`, `utils/csv/*` and
  `utils/threading/BoundedExecutor.java` that the ingestion path calls

Left to other sections:

| Topic | Section |
|---|---|
| The AVL report entity: columns, primary key, persistence | `01-domain-model-and-schema.md` |
| The configuration framework, the list of modules to start, the settable system clock, the e-mail log marker | `02-configuration-and-runtime.md` |
| `Time.parse`, `MathUtils.round`, `Geo` number formats | `03-utilities.md` |
| Everything that happens inside `AvlProcessor.processAvlReport` (storing the report, comparing with the vehicle's previous match, matching, use of the assignment) | `06-matching.md` |
| The `pushAvl` command that injects reports over the service interface | `12-realtime-feeds-and-commands.md` |
| The rest of `custom/**` | `14-operations-and-tooling.md` |
| Use of the playback harness by end-to-end tests | `15-end-to-end-acceptance.md` |

## 2. Concepts

**AVL report.** One observation of one vehicle: vehicle ID, GPS time, latitude,
longitude, and optionally speed, heading, an assignment, and a few descriptive
fields. AVL stands for Automatic Vehicle Location. The stored shape is defined
in `01-domain-model-and-schema.md`; this section says how each source fills it.

**Source tag.** A short string naming the input that produced a report
(`"GTFS-rt"`, `"CSV"`, `"NextBus"` …). It is truncated to 10 characters when the
report is built.

**Assignment.** What the source says the vehicle is doing: an identifier plus an
assignment type, one of `UNSET`, `BLOCK_ID`, `ROUTE_ID`, `TRIP_ID`,
`TRIP_SHORT_NAME` (two further types, `BLOCK_FOR_SCHED_BASED_PREDS` and
`PREVIOUS`, are created only inside Core and never by a source). A report with
type `UNSET` has no assignment.

**AVL module.** A long-running task, started by name from configuration, that
obtains records from one source and turns them into AVL reports. Each module
runs on its own thread.

**Hand-off.** The step in which a module gives a finished report to the rest of
Core. There are three hand-off styles:

- the *direct path* — an in-process bounded queue feeding worker threads
  (the default for live feeds);
- the *JMS path* — the report is published to a message broker topic and read
  back by a separate consumer module (optional, Legacy);
- the *synchronous path* — the module sets the system clock to the report's
  time and calls `AvlProcessor.processAvlReport` itself, on its own thread
  (used by batch and playback modules).

**Ingestion filter.** The per-report checks applied on the direct and JMS paths
before the report reaches the matching pipeline: field validation, rejection of
out-of-order reports, and rate limiting per vehicle. The synchronous path skips
all of them.

**Wall-clock time and system time.** Wall-clock time is the operating system's
clock. System time is Core's own clock, which equals wall-clock time in live
operation and is set explicitly by batch and playback modules (see
`02-configuration-and-runtime.md`). Each requirement below says which one it
uses, because the two differ during playback.

**Default time zone.** Date strings without a zone are interpreted in the
process default time zone, which Core sets to the agency's time zone at startup
(see `02-configuration-and-runtime.md`).

**E-mail marker.** A logging marker that causes an error-level log event to be
e-mailed to operators (see `02-configuration-and-runtime.md`). "Logged with the
e-mail marker" below means an error-level event carrying that marker.

## 3. Requirements

### 3.1 Building an AVL report

These rules apply to every source. Field definitions are in
`01-domain-model-and-schema.md`.

**[AVL-001]** (Core) A report MUST carry a vehicle ID (string), a GPS time
(epoch milliseconds), a latitude and a longitude (64-bit floats). Speed
(metres per second) and heading (degrees clockwise from north) are optional
32-bit floats: a source that has no value passes "not a number" (NaN), and the
report stores "no value" (Java `null`), never NaN. A source that supplies a
passenger fullness of NaN likewise stores "no value".
*Source: `db/structs/AvlReport.java` constructors.*

**[AVL-002]** (Core) The source tag MUST be truncated to its first 10
characters when the report is built or when the tag is replaced later. A tag of
10 characters or fewer, or an absent tag, is stored unchanged.
*Source: `db/structs/AvlReport.java` `sized()`, `setSource()`.*

**[AVL-003]** (Core) A new report MUST start with no assignment (identifier
absent, type `UNSET`), no processed time, and no lead-vehicle ID, driver ID,
licence plate, passenger count or passenger fullness unless the source supplies
them. *Source: `db/structs/AvlReport.java` constructors.*

**[AVL-004]** (Core) Setting an assignment with an absent identifier and a type
other than `UNSET` MUST be ignored (an error is logged and the report's
existing assignment is kept). Any other combination replaces both the
identifier and the type; in particular an absent identifier with type `UNSET`
clears the assignment, and a present identifier with type `UNSET` stores the
identifier with type `UNSET`.
*Source: `db/structs/AvlReport.java` `setAssignment()`.*

**[AVL-005]** (Core) Sources MUST NOT set the processed time. It is set inside
`AvlProcessor.processAvlReport` (see `06-matching.md`).
*Source: `db/structs/AvlReport.java` `setTimeProcessed()`, `core/AvlProcessor.java` `processAvlReport()`.*

### 3.2 AVL modules and the choice of hand-off

**[AVL-010]** (Core) An AVL module MUST be started by class name from the
module list in configuration (`transitclock.modules.optionalModulesList`, see
`02-configuration-and-runtime.md`). Starting a module constructs it with the
agency ID and runs it on a dedicated thread named after the module. If
construction fails, the failure is logged and the remaining modules still
start. If a module's main loop ends or throws, the module is not restarted.
*Source: `modules/Module.java` `start()`.*

**[AVL-011]** (Core) A live-feed module MUST hand each report off through one
function that selects the path from the boolean parameter
`transitclock.avl.shouldUseJms` (default `false`), read at the time of each
hand-off: `false` selects the direct path (AVL-020), `true` the JMS path
(AVL-140). A batch of reports is handed off one at a time in the order the
source produced them.
*Source: `avl/AvlModule.java` `processAvlReport()`, `processAvlReports()`.*

**[AVL-012]** (Core) Batch and playback modules (`BatchCsvAvlFeedModule`,
`BatchGtfsRealtimeModule`, `PlaybackModule`) MUST use the synchronous path: for
each report, set the system time to the report's GPS time and then call
`AvlProcessor.processAvlReport` on the module's own thread. They MUST NOT pass
reports through the direct-path queue or the ingestion filter.
*Source: `avl/BatchCsvAvlFeedModule.java` `run()`, `avl/BatchGtfsRealtimeModule.java` `run()`, `avl/PlaybackModule.java` `run()`.*

**Quirk.** Because of AVL-012 the batch and playback modules apply none of the
checks in 3.4: no bounding box, no future/old-time check, no speed or heading
range check, no out-of-order rejection and no rate limit. A reimplementation
MUST copy this for the end-to-end fixtures to behave the same (the fixtures
contain reports closer together than the rate limit allows).

The inputs to the hand-off, by module:

| Module | Tier | Hand-off |
|---|---|---|
| `GtfsRealtimeModule` | Core | AVL-011 |
| every other poller built on AVL-050 (sections 3.11, 3.12), except the modules of AVL-187, which hand nothing off | Extended or Legacy | AVL-011 |
| `BatchCsvAvlFeedModule`, `PlaybackModule` | Core | synchronous |
| `BatchGtfsRealtimeModule` | Extended | synchronous |
| `via/BatchCsvAvlFeedModule`, `GTTCsvAvlModule` | Legacy | synchronous |
| `CalAmpAvlModule` | Extended | direct path always (ignores `shouldUseJms`) |
| `AmigoCloudAvlModule`, `GeorgiaTechAvlModule` | Legacy | AVL-011 |
| `AvlJmsClientModule`, `DbAvlReader`, `AvlSqsClientModule`, `SiriLikeModule` | Legacy | ingestion filter on their own worker pool (AVL-142) |
| `pushAvl` command (`12-realtime-feeds-and-commands.md`) | — | direct path always |

### 3.3 Direct path: executor and queue

The direct path is a process-wide worker pool with a bounded queue. Its purpose
is to decouple the thread that reads a feed from the threads that process
reports, and to shed work when processing falls behind.

**[AVL-020]** (Core) The direct path MUST be a single process-wide instance,
created on first use, shared by every module and by the `pushAvl` command.
*Source: `avl/AvlExecutor.java` `getInstance()`.*

**[AVL-021]** (Core) The queue capacity MUST be
`transitclock.avl.queueSize` (integer, default 2000, reports). The maximum
number of worker threads MUST be `transitclock.avl.numThreads` (integer, default
1), clamped to the range 1 to 25; a value outside the range is logged as an
error and the nearer bound is used. Both are read once, when the instance is
created. *Source: `avl/AvlExecutor.java` constructor.*

**[AVL-022]** (Core) Submitting a report MUST NOT block the submitting thread.
Submission behaves as follows, in order:

1. If no worker thread exists yet, start one and give it the report directly,
   without placing the report in the queue.
2. Otherwise, if the queue has free capacity, append the report to the tail of
   the queue and record it as the *latest submitted report* for its vehicle ID
   (AVL-024).
3. Otherwise (queue full), if fewer than the maximum number of worker threads
   exist, start another worker and give it the report directly.
4. Otherwise reject the report (AVL-026).

*Source: `avl/AvlExecutor.java` `processAvlReport()`; the order is that of `java.util.concurrent.ThreadPoolExecutor.execute()` with core size 1, maximum size `numThreads` and `AvlQueue` as work queue.*

**Quirk.** Step 3 means that with `transitclock.avl.numThreads` greater than 1,
the second and later workers are started only once the queue has filled to
capacity; until then a single worker processes everything. While more than one
worker exists, any worker that has had no work for one hour exits; the last
remaining worker never exits. A reimplementation MAY instead start all workers
eagerly; doing so changes throughput but no result that a single vehicle's
reports depend on.

**[AVL-023]** (Core) A worker MUST take reports from the head of the queue
(first in, first out) and run the ingestion filter (AVL-035) on each.
*Source: `avl/AvlQueue.java` `take()`, `poll()`; `avl/AvlClient.java` `run()`.*

**[AVL-024]** (Core) *Newer report replaces queued older one.* The queue MUST
remember, per vehicle ID, the report most recently appended to it (step 2 of
AVL-022 only; reports given directly to a worker in steps 1 and 3 are not
recorded). When a worker takes a report from the head of the queue, the report
MUST be discarded without processing, and the next one taken, if the remembered
report for the same vehicle ID has a GPS time strictly greater than the taken
report's GPS time. A report whose GPS time equals the remembered one is not
discarded here. The discard is logged at debug level.
*Source: `avl/AvlQueue.java` `offer()`, `isObsolete()`, `take()`, `poll(timeout, unit)`.*

Consequences a reimplementer should note:

- The older report is not removed when the newer one arrives; it keeps its
  queue slot until it reaches the head. A full queue can therefore consist
  largely of reports that will be discarded.
- "Remembered" means most recently appended, not greatest GPS time. If a source
  delivers an older report after a newer one, the older one becomes the
  remembered report; the queued newer one is then not obsolete and is processed
  first, and the older one is rejected later by AVL-037.
- The per-vehicle memory is never pruned.

**Quirk — absent vehicle ID on the queued path.** The per-vehicle memory
cannot hold an absent vehicle ID (the Java map rejects a null key). When a
report whose vehicle ID is absent is submitted and step 2 of AVL-022 applies,
Java first appends the report to the queue and then fails while recording it,
raising a null-reference error in the submitting thread. In a module that
hands off a batch (AVL-011) the remaining reports of that batch are not handed
off, and the polling loop logs the error as a failed poll (step 3 of AVL-050).
The report itself stays in the queue; when a worker reaches it, the comparison
of this requirement fails with the same error, that worker thread dies (the
pool starts a replacement at once) and the report is lost without the
`VehicleId is null.` log line of AVL-040. Check 1 of AVL-040 is therefore
reached only by reports given directly to a worker (steps 1 and 3 of AVL-022)
and on the paths that do not use this queue (AVL-142). The GTFS-realtime
reader never produces an absent vehicle ID (AVL-076), so this arises only with
other sources. A reimplementation SHOULD instead reject a report with an
absent vehicle ID at submission, log the AVL-040 message for it, and continue
with the rest of the batch.

**[AVL-025]** (Core) With one worker thread (the default), the reports of all
vehicles are processed strictly in the order they were appended, minus the
discards of AVL-024. With more than one worker there is no ordering guarantee
between two reports, including two reports of the same vehicle; the only
protection is AVL-037, which rejects a report that reaches the filter after a
newer one for the same vehicle has been accepted.
*Source: `avl/AvlExecutor.java`, `avl/AvlClient.java` `run()`.*

**[AVL-026]** (Core) When a report is rejected (step 4 of AVL-022) it MUST be
dropped and an error logged that names the agency, the queue capacity and the
report. The first rejection in the life of the process is logged with the
e-mail marker; later rejections are logged without it, and the flag is never
reset. *Source: `avl/AvlExecutor.java` `rejectedHandler`.*

**Quirk.** The Java source comments on `AvlQueue` say that `take()` is not used
by the worker pool. It is: each time a worker asks for its next report it uses
`take()` if it is the only worker at that moment and `poll(timeout)` (one
hour) if more than one worker exists. Both apply AVL-024, so the behavior is
the same.

### 3.4 Ingestion filter

The ingestion filter runs on a worker thread for each report that arrives by
the direct path or the JMS path.

**[AVL-035]** (Core) The filter MUST apply the following steps in order and
stop at the first that disposes of the report:

1. *Validate* the report (AVL-040). If validation returns a message, log
   "throwing away" with the report and the message at error level and drop the
   report.
2. Look up the *previous accepted report* for the vehicle ID (AVL-036).
3. *Out of order or duplicate* (AVL-037): drop.
4. *Too soon* (AVL-038): update the vehicle's displayed position only, then
   drop.
5. Otherwise record the report as the previous accepted report for its vehicle
   and call `AvlProcessor.processAvlReport(report)` (see `06-matching.md`).

*Source: `avl/AvlClient.java` `run()`.*

**[AVL-036]** (Core) The filter MUST keep, per vehicle ID and for the life of
the process, the last report that reached step 5. Steps 2 to 5 (up to but not
including the call into `AvlProcessor`) MUST be atomic across worker threads.
The call into `AvlProcessor` is made outside that critical section.
*Source: `avl/AvlClient.java` `avlReports` map and `synchronized` block.*

**[AVL-037]** (Core) If a previous accepted report exists and the new report's
GPS time is less than or equal to its GPS time, the new report MUST be dropped
and a warning logged that shows both reports.
*Source: `avl/AvlClient.java` `run()`.*

**[AVL-038]** (Core) If a previous accepted report exists, compute
`gapSecs = (new GPS time − previous GPS time) / 1000` using integer division
that truncates. If `gapSecs` is less than
`transitclock.avl.minTimeBetweenAvlReportsSecs` (integer, default 5, seconds),
the report MUST NOT be processed, and the previous accepted report MUST NOT be
replaced. The report MUST instead be passed to
`AvlProcessor.cacheAvlReportWithoutProcessing(report)`, which replaces the
vehicle's current report in the in-memory vehicle state and refreshes the
vehicle cache so that maps show the new position (see `06-matching.md` and
`10-service-interfaces.md`). The event is logged at debug level.
*Source: `avl/AvlClient.java` `run()`; `core/AvlProcessor.java` `cacheAvlReportWithoutProcessing()`.*

Because the previous accepted report is not replaced in step 4, the gap is
always measured from the last *processed* report. With the default of 5, a
vehicle reporting every 2 seconds is processed at 0 s, 6 s, 12 s, and so on.

**[AVL-039]** (Core) Any exception raised while filtering or processing one
report MUST be caught, logged with the e-mail marker together with the agency
ID and the report, and MUST NOT stop the worker. Out-of-memory conditions are
not caught. *Source: `avl/AvlClient.java` `run()`.*

#### Validation

**[AVL-040]** (Core) Validation MUST check all of the following and return the
concatenation, in the order of the table, of the messages for every check that
fails. If no check fails it returns no value (Java `null`, not a string);
step 1 of AVL-035 tests for exactly that. "Now" is wall-clock time, not system
time.

| # | Condition that fails the report | Message begins |
|---|---|---|
| 1 | vehicle ID absent | `VehicleId is null. ` |
| 2 | vehicle ID is the empty string | `VehicleId is empty string. ` |
| 3 | GPS time < now − 10 × 365 days | `Time of <time> is more than 10 years old. ` |
| 4 | GPS time > now + 60 000 ms | `Time of <time> is more than 1 minute into the future. ` |
| 5 | latitude < `transitclock.avl.minLatitude` | `Latitude of <lat> is less than the parameter …` |
| 6 | latitude > `transitclock.avl.maxLatitude` | `Latitude of <lat> is greater than the parameter …` |
| 7 | longitude < `transitclock.avl.minLongitude` | `Longitude of <lon> is less than the parameter …` |
| 8 | longitude > `transitclock.avl.maxLongitude` | `Longitude of <lon> is greater than the parameter …` |
| 9 | speed present and < 0 | `Speed of <speed> is less than zero. ` |
| 10 | speed present and > `transitclock.avl.maxSpeed` | `Speed of <speed>m/s is greater than maximum allowable speed of …` |
| 11 | heading present and < 0 | `Heading of <heading> degrees is less than 0.0 degrees. ` |
| 12 | heading present and > 360 | `Heading of <heading> degrees is greater than 360.0 degrees. ` |

All comparisons are strict: a value equal to a bound passes. The bounding-box
parameters are 32-bit floats (defaults: latitude 15.0 to 55.0, longitude −135.0
to −60.0, which covers North America) and are widened to 64-bit for the
comparison. `transitclock.avl.maxSpeed` is a 64-bit float, default 31.3 m/s.
"10 years" is exactly 10 × 365 × 86 400 000 ms.
*Source: `db/structs/AvlReport.java` `validateData()`; `configData/AvlConfig.java`.*

**Quirk.** A latitude or longitude of NaN passes checks 5 to 8, because every
comparison with NaN is false. A reimplementation SHOULD reject NaN coordinates.

**Quirk.** The default bounding box rejects every report outside North
America. An agency elsewhere gets no data until it sets the four parameters.
A reimplementation MUST keep the defaults (existing configurations rely on
them) and SHOULD log the rejection reason clearly, as the Java code does.

**[AVL-041]** (Core) *Heading validity at low speed.* Wherever a report's
heading is read, it MUST be treated as absent when the report has a speed and
that speed is less than `transitclock.avl.minSpeedForValidHeading` (64-bit
float, default 1.5 m/s). A report with a heading but no speed keeps its
heading. The stored heading is not changed; the rule applies on read. (It also
applies when the CSV writer of AVL-110 formats a heading.)
*Source: `db/structs/AvlReport.java` `getHeading()`; existing tests in `transitclock/src/test/java/org/transitclock/db/structs/AvlReportTest.java`.*

#### Where the other pre-processing rules live

The task of "cleaning" AVL data is split across three places. For orientation:

| Rule | Where it is applied | Specified in |
|---|---|---|
| Bounding box, time sanity, speed and heading range | ingestion filter, step 1 | AVL-040 |
| Duplicate and out-of-order suppression | queue (AVL-024) and ingestion filter (AVL-037) | here |
| Per-vehicle rate limit | ingestion filter (AVL-038) | here |
| Low-speed heading suppression | on read of the heading | AVL-041 |
| Unpredictable-assignment pattern | on use of the assignment by the matcher | AVL-042 and `06-matching.md` |
| Ignoring all assignments from the feed (`transitclock.autoBlockAssigner.ignoreAvlAssignments`) | first step inside `AvlProcessor.processAvlReport` | `06-matching.md` |
| Vehicle ID filtering or mapping | none in the generic path; some modules have their own (AVL-181, AVL-185, AVL-205, AVL-212) | here |
| Speed implied by distance from the previous report, and all other comparisons with the vehicle's history | inside `AvlProcessor` | `06-matching.md` |

**[AVL-042]** (Core) *Unpredictable-assignment pattern.* The parameter
`transitclock.avl.unpredictableAssignmentsRegEx` (string, default empty) holds a
regular expression. A report *has a valid assignment* when its assignment type
is not `UNSET` and either the parameter is empty or the assignment identifier
does not match the expression in full (the whole identifier must match, not a
substring). The expression is compiled once, the first time it is needed; later
changes to the parameter have no effect. Ingestion does not drop or alter a
report on this basis; the matcher asks the question (see `06-matching.md`).
*Source: `db/structs/AvlReport.java` `matchesUnpredictableAssignment()`, `hasValidAssignment()`.*

### 3.5 Polling framework

Most live sources are polled. A polling module supplies two things — where to
fetch and how to parse — and inherits the loop.

**[AVL-050]** (Core) A polling module MUST run this loop forever:

1. Note the start time.
2. Fetch and process once (AVL-052, or the module's own replacement).
3. If step 2 raised a read or connect time-out, log an error with the e-mail
   marker naming the agency, the URL and the time-out value. If it raised any
   other exception, log an error naming the URL. In both cases continue.
4. Compute `sleep = transitclock.avl.feedPollingRateSecs × 1000 − elapsed`,
   where `elapsed` is the wall-clock milliseconds since step 1.
5. If `sleep` is negative, log a warning and start the next iteration
   immediately. Otherwise sleep for `sleep` milliseconds (a zero sleep is
   allowed).

`transitclock.avl.feedPollingRateSecs` is an integer, default 5, seconds, and is
re-read on every iteration. There is no back-off: after a failure the next
attempt happens at the normal cadence. An interrupted sleep ends early without
error. *Source: `avl/PollUrlAvlModule.java` `run()`.*

**[AVL-051]** (Core) The module MUST log, at info level, one line when it
starts (module class and agency ID) and one line per fetch giving the URL.
*Source: `avl/PollUrlAvlModule.java` `run()`, `getAndProcessData()`.*

**Security note.** Some sources take a password or key in the URL (AVL-073,
AVL-192). A reimplementation SHOULD remove credentials from every URL it logs:
in this line, in the messages of AVL-073, and in the text of errors raised by
the HTTP client, which often repeats the URL. It SHOULD NOT log session
identifiers or tokens.

**[AVL-052]** (Extended) The default fetch, used by every polling module that
does not replace it, MUST:

1. Take the URL from the module (default: the string parameter
   `transitclock.avl.url`, no default value).
2. Open a connection with both the connect time-out and the read time-out set
   to `transitclock.avl.feedTimeoutInMSecs` (integer, default 10000, ms).
3. Send the request header `Accept-Encoding: gzip,deflate`, unless the module
   has turned compression off.
4. If both `transitclock.avl.authenticationUser` and
   `transitclock.avl.authenticationPassword` (strings, no default) are set,
   send `Authorization: Basic <b64>` where `<b64>` is the Base64 encoding of
   `user:password`.
5. Let the module add its own request headers.
6. Read the response body; if the response header `Content-Encoding` is exactly
   `gzip`, decompress it.
7. Give the body to the module's parser, which returns a collection of reports.
8. If `transitclock.avl.shouldProcessAvl` (boolean, default `true`) is true,
   hand off every report in collection order (AVL-011); if false, discard them.

A parser exception aborts the fetch, so no report from that response is handed
off. *Source: `avl/PollUrlAvlModule.java` `getAndProcessData()`.*

**Quirk.** The request advertises `deflate` but only `gzip` responses are
decompressed. A server that answers with `Content-Encoding: deflate` produces a
parse failure. A reimplementation SHOULD either decode deflate or stop
advertising it.

**Quirk.** Parsers receive the HTTP status only implicitly. A response with
status 400 or above raises an I/O error when the body is opened and is handled
by step 3 of AVL-050. A redirect to the same protocol is followed. A redirect
that changes protocol (for example `http` to `https`) is not followed and
raises nothing: the body of the redirect response itself is given to the
parser as if it were the feed. A reimplementation SHOULD treat every final
status outside 200–299 as a failed poll.

**[AVL-053]** (Extended) Helper for JSON sources: the body is read as UTF-8
text line by line and the lines are concatenated *without* their line
terminators before parsing.
*Source: `avl/PollUrlAvlModule.java` `getJsonString()`.*

**[AVL-054]** (Extended) Helper for XML sources: the body is parsed into a
document tree and the module extracts reports from the tree. A number-format
error in any vehicle element aborts the whole response.
*Source: `avl/XmlPollingAvlModule.java` `processData()`.*

**Security note.** A reimplementation MUST NOT resolve external entities or load
external DTDs when it parses XML from a feed.

### 3.6 GTFS-realtime VehiclePositions

This is the primary live input. The module is
`org.transitclock.avl.GtfsRealtimeModule`; it uses the polling loop of AVL-050
and replaces the fetch of AVL-052 entirely.

#### Fetching

**[AVL-070]** (Core) The feed locations come from the string parameter
`transitclock.avl.gtfsRealtimeFeedURI` (default
`file:///C:/Users/Mike/gtfsRealtimeData`, which is a placeholder and must be
overridden). The value MUST be split on the comma character into one or more
URIs. The pieces are used as they are: they are not trimmed (a space after a
comma makes that URI invalid), an empty piece between two commas is attempted
and fails like any other bad URI, and trailing empty pieces are dropped.
Because the parameter is a plain string parameter, in Java its value has
already been cut at the first `;` before the comma split (the string-value
quirk of `02-configuration-and-runtime.md`, "Typed parameters"): a URI that
contains a semicolon, such as `https://host/vp;key=abc`, is truncated there
and any URIs listed after it are lost.
*Source: `avl/GtfsRealtimeModule.java` `getAndProcessData()`; `config/ConfigValue.java` `readValue()`; `config/StringConfigValue.java` `convertFromString()`.*

**[AVL-071]** (Core) On each poll the module MUST process the URIs in the order
listed. For each URI it reads the whole feed, converts it to reports
(AVL-075 onward), and hands off every report in feed order (AVL-011) before
moving to the next URI. A failure on one URI is logged at error level and MUST
NOT prevent the remaining URIs from being processed in the same poll.
*Source: `avl/GtfsRealtimeModule.java` `getAndProcessData()`.*

**[AVL-072]** (Core) A URI MUST be accepted with any scheme the platform can
open as a stream; `http`, `https` and `file` are the ones in use. The body is a
protocol-buffer encoded GTFS-realtime `FeedMessage` and is parsed in one piece.
Messages up to 200 000 000 bytes MUST be accepted.
*Source: `feed/gtfsRt/GtfsRtVehiclePositionsReaderBase.java` `process()`.*

**[AVL-073]** (Core) Any error while opening, reading or decoding a feed MUST
be caught and logged at error level with the URI (Java logs
`Exception when reading GTFS-realtime data from URL <uri>` with the error and
its stack trace); the feed then yields zero reports for that poll. The message
is decoded and checked in full (AVL-074) before any entity is converted, so a
truncated, corrupt or incomplete body yields no reports rather than some. The
module then carries on exactly as for a feed that contains no vehicles: it
logs at info level that 0 reports were processed for that URI, goes on to the
next URI of the list (AVL-071), and polls again at the normal cadence
(AVL-050). Nothing is logged with the e-mail marker and nothing is retried
before the next poll.
*Source: `feed/gtfsRt/GtfsRtVehiclePositionsReaderBase.java` `process()`; `feed/gtfsRt/GtfsRtVehiclePositionsReader.java` `getAvlReports()`; `avl/GtfsRealtimeModule.java` `getAndProcessData()`.*

**Quirk — no authentication, no time-out, no compression negotiation.** The
GTFS-realtime fetch opens the URI with the platform defaults. It does *not*
send the Basic-authentication header of AVL-052, does not send any API-key
header, does not apply `transitclock.avl.feedTimeoutInMSecs` (the Java default
is to wait indefinitely, so a stalled server stalls the module), ignores
`transitclock.avl.url`, and ignores `transitclock.avl.shouldProcessAvl`. The
checked-in example configuration (`docs/examples/transitclockConfig.xml`)
suggests that `authenticationUser`, `authenticationPassword` and
`feedTimeoutInMSecs` apply to this module; they do not. A feed that needs a
key can only be reached by putting the key in the URI.
A reimplementation MUST accept keys embedded in the URI, SHOULD apply
`transitclock.avl.feedTimeoutInMSecs` as connect and read time-out, and MAY
apply the Basic-authentication parameters; the latter two are deliberate
improvements over the Java behavior and should be recorded as such.

**[AVL-074]** (Core) *Required fields.* Decoding MUST reject a message in
which a field that the GTFS-realtime schema declares `required` is missing
anywhere in the message, including inside entities that AVL-075 otherwise
ignores. The schema is the proto2 `gtfs-realtime.proto` compiled into the
`gtfs-realtime-bindings` 0.0.4 library, and its required fields are exactly
these:

| Message | Required field |
|---|---|
| `FeedMessage` | `header` |
| `FeedHeader` | `gtfs_realtime_version` |
| `FeedEntity` | `id` |
| `TripUpdate` | `trip` |
| `Position` | `latitude`, `longitude` |
| `TranslatedString.Translation` | `text` |

A message that lacks any of them is a decoding error under AVL-073. Java
raises `InvalidProtocolBufferException` with the text
`Message missing required fields: <path>` (for example
`entity[2].vehicle.position.longitude`); the reader catches it, logs it, and
the feed yields zero reports for that poll, including for every well-formed
entity of the same message. A body of zero bytes fails the same way, because
`header` is missing. Fields that the schema does not define (additions made by
later versions of GTFS-realtime) are skipped without error, and no check is
made on the value of `gtfs_realtime_version`.
*Source: `feed/gtfsRt/GtfsRtVehiclePositionsReaderBase.java` `process()` (`FeedMessage.parseFrom`); `transitclock/pom.xml` (dependency `com.google.transit:gtfs-realtime-bindings` 0.0.4).*

**Quirk — one incomplete entity discards the whole feed.** Because of AVL-074,
a single VehiclePosition whose `position` has a latitude but no longitude, a
single entity without an `id`, or a single TripUpdate without a `trip` in a
feed that mixes entity types, costs every vehicle of that feed for that poll.
The same happens on every later poll for as long as the producer keeps sending
the incomplete entity. A reimplementation MUST copy the rule (it is the
default behavior of a proto2 decoder, and the two systems must accept the same
feeds) and SHOULD make the logged error name the offending field path, as the
Java text does.

#### Converting one entity

**[AVL-075]** (Core) The module MUST visit the entities of the `FeedMessage` in
order and produce at most one report per entity, as follows. "Present" means
the optional field is set in the message (protocol-buffer `has…`), which is not
the same as "non-empty".

1. If the entity has no `vehicle` (VehiclePosition) message, skip it.
2. Determine the vehicle ID (AVL-076). If there is none, skip the entity. (In
   Java there always is one, possibly the empty string; see AVL-076.)
3. Determine the GPS time (AVL-077).
4. If the entity's `vehicle` has no `position`, skip the entity. (A `position`
   that is present but lacks `latitude` or `longitude` never reaches this
   step: the whole message has already failed decoding, AVL-074.)
5. Round latitude and longitude to 5 decimal places (AVL-078).
6. Speed is `vehicle.position.speed` if present, otherwise absent. It is taken
   as metres per second with no conversion.
7. Heading is `vehicle.position.bearing` if present, otherwise absent. It is
   taken as degrees clockwise from north with no conversion.
8. Build the report with source tag `GTFS-rt`, no lead-vehicle ID, no driver
   ID, no passenger count, no passenger fullness, and the licence-plate field
   of AVL-079.
9. Set the assignment (AVL-080).

No other field of the feed is used to build a report. In particular the values
of the following are not used: the feed header (including its timestamp and
incrementality), the entity `id` and `is_deleted`, `trip.start_time`,
`trip.start_date`, `trip.direction_id`, `trip.schedule_relationship`,
`current_stop_sequence`, `stop_id`, `current_status`, `congestion_level`,
`occupancy_status`, `position.odometer`, and all TripUpdate and Alert
entities. Not being used does not make a field optional: the header, its
`gtfs_realtime_version` and every entity `id` must still be present, and
TripUpdate and Alert entities must still carry their own required fields, or
the whole message is rejected (AVL-074).
*Source: `feed/gtfsRt/GtfsRtVehiclePositionsReaderBase.java` `processMessage()`.*

**[AVL-076]** (Core) *Vehicle ID.* If `vehicle.vehicle.id` is present, the
vehicle ID is its value. Otherwise the vehicle ID is the value of
`vehicle.vehicle.label`, read with a getter that gives the empty string when
the label, or the whole `vehicle.vehicle` descriptor, is absent. The vehicle
ID is therefore never absent: an entity with neither `id` nor `label` yields a
report whose vehicle ID is the empty string, and so does an entity whose `id`
is present but empty.
*Source: `feed/gtfsRt/GtfsRtVehiclePositionsReaderBase.java` `getVehicleId()`, `getVehicleLabel()`, `processMessage()`.*

**Quirk.** Because of that getter the "no vehicle ID" test in step 2 of
AVL-075 never succeeds in Java. On the direct path a report with an empty
vehicle ID is then rejected by check 2 of AVL-040, with one error-level log
line per entity per poll. On the synchronous path (`BatchGtfsRealtimeModule`)
it reaches `AvlProcessor` with an empty vehicle ID. A reimplementation SHOULD
instead skip an entity whose resulting vehicle ID is empty; the observable
difference on the direct path is only the absence of the error log line, and
on the synchronous path the absence of the report.

**[AVL-077]** (Core) *GPS time.* If `vehicle.timestamp` is present, take its
value `t`, read as a signed 64-bit integer (the field is unsigned on the wire;
Java holds it in a signed `long`). If `t < 14 396 727 760`, the GPS time is
`t × 1000` milliseconds (the feed is assumed to be in seconds, as the
GTFS-realtime specification requires). Otherwise the GPS time is `t` unchanged
(the feed is assumed to be sending milliseconds). If `vehicle.timestamp` is not
present, the GPS time is the wall-clock time at the moment the entity is
converted. The feed header timestamp is never used as a fallback.
*Source: `feed/gtfsRt/GtfsRtVehiclePositionsReaderBase.java` `processMessage()`.*

Notes: the constant is the literal in the Java source. Read as seconds it is a
date in the year 2426; read as milliseconds it is 16 June 1970, so the rule
classifies every realistic value correctly. A present timestamp of 0 gives GPS
time 0, which check 3 of AVL-040 then rejects. A wire value of 2^63 or more is
negative when read as signed, so it takes the "seconds" branch and is
multiplied by 1000 with 64-bit wrap-around; an implementation that compares
the unsigned value takes the other branch. Both results are meaningless and
are rejected by AVL-040 on the direct path; the difference is visible only on
the synchronous path.

**Quirk.** When a feed omits per-vehicle timestamps, every poll stamps every
vehicle with a new, strictly increasing time even if the position has not
changed, so AVL-037 never suppresses the repeats and the reported latency is
zero. A reimplementation MUST copy the fallback (feeds without timestamps
exist) and SHOULD log a warning once per feed.

**[AVL-078]** (Core) *Coordinate rounding.* `position.latitude` and
`position.longitude` are 32-bit floats in the feed. Each MUST be widened to a
64-bit float and rounded to 5 decimal places by the rule
`trunc(v × 100000 + (v < 0 ? −0.5 : 0.5)) / 100000` (round half away from zero;
see `03-utilities.md`, `MathUtils.round`).
*Source: `feed/gtfsRt/GtfsRtVehiclePositionsReaderBase.java` `processMessage()`; `utils/MathUtils.java` `round()`.*

**[AVL-079]** (Core) *Licence-plate field.* The report's licence-plate field is
`vehicle.vehicle.license_plate` if present; otherwise `vehicle.vehicle.label` if
present; otherwise absent. (When `id` is absent the label therefore ends up in
both the vehicle ID and the licence-plate field.)
*Source: `feed/gtfsRt/GtfsRtVehiclePositionsReaderBase.java` `getLicensePlate()`.*

**Quirk.** The licence-plate column is 10 characters wide and the value is not
truncated here or by the report entity. A feed whose vehicle labels are longer
than 10 characters and that has no `license_plate` therefore produces reports
whose database insert fails (see `01-domain-model-and-schema.md`, AvlReport,
for the column widths, and `02-configuration-and-runtime.md`, "Asynchronous
database write pipeline", for what happens to a failed insert: the batch is
retried record by record and the offending row is dropped). Only storage is
affected; the report is still matched and predictions are still generated
from it, because storage is asynchronous. A reimplementation SHOULD truncate
the licence-plate value to 10 characters when it builds the report.

**[AVL-080]** (Core) *Assignment.* If the entity has a `vehicle.trip`
descriptor:

1. if `trip.route_id` is present, set the assignment to that value with type
   `ROUTE_ID`;
2. then, if `trip.trip_id` is present, set the assignment to that value with
   type `TRIP_ID`, replacing the result of step 1.

If there is no `trip` descriptor, or it has neither field, the report has no
assignment. A GTFS-realtime source never produces a `BLOCK_ID` or
`TRIP_SHORT_NAME` assignment; how a trip or route assignment is turned into a
block is the matcher's business (`06-matching.md`). A present but empty
`trip_id` yields an assignment whose identifier is the empty string with type
`TRIP_ID`. *Source: `feed/gtfsRt/GtfsRtVehiclePositionsReaderBase.java` `processMessage()`.*

**[AVL-081]** (Core) The reader MUST log at info level the number of reports
produced from each feed and the time taken, and at debug level each report.
*Source: `feed/gtfsRt/GtfsRtVehiclePositionsReaderBase.java` `processMessage()`.*

Summary of how a VehiclePosition populates a report:

| Report field | From |
|---|---|
| vehicle ID | `vehicle.vehicle.id`, else `vehicle.vehicle.label` |
| GPS time | `vehicle.timestamp` (seconds or milliseconds, AVL-077), else wall clock |
| latitude, longitude | `vehicle.position.latitude`, `.longitude`, rounded to 5 places |
| speed | `vehicle.position.speed` (m/s), else absent |
| heading | `vehicle.position.bearing` (degrees), else absent |
| source tag | `GTFS-rt` |
| assignment | `trip.trip_id` → `TRIP_ID`; else `trip.route_id` → `ROUTE_ID`; else none |
| licence plate | `vehicle.vehicle.license_plate`, else `vehicle.vehicle.label`, else absent |
| lead vehicle, driver, passenger count, passenger fullness | absent |

#### Batch reading of GTFS-realtime files

**[AVL-085]** (Extended) `org.transitclock.avl.BatchGtfsRealtimeModule` MUST read
the list parameter `transitclock.avl.gtfsRealtimeFeedURIs` (list of strings
separated by semicolons, no default), and for each URI in order read and
convert the feed with AVL-072 to AVL-080 and process each report on the synchronous path
(AVL-012) in feed order. When all URIs are done it MUST wait 5 seconds and then
terminate the process with exit status 0. Reports are not sorted by time.
*Source: `avl/BatchGtfsRealtimeModule.java` `run()`.*

**Quirk.** If the list parameter is not set the module fails with a null
reference when it starts iterating, and the process does not exit. The class
also contains a debugging routine that runs only when the agency ID is exactly
`zhengzhouXX`; it has no effect on results and need not be reimplemented.

The same reader and the CSV writer of AVL-110 are used by the command-line tool
`ConvertGtfsRtToCsvFile` (see `14-operations-and-tooling.md`).

### 3.7 AVL CSV files and the batch CSV module

The AVL CSV format is the fixture format for the end-to-end tests
(`transitclockIntegration/src/test/resources/avl/*.csv`) and the output format
of the export tools. It has a reader and a writer whose column sets differ.

#### Reading

**[AVL-100]** (Core) An AVL CSV file MUST be read as UTF-8 text in the standard
comma-separated format with double-quote quoting. A byte-order mark at the
start of the file is skipped. The first record is the header and names the
columns; columns may appear in any order, names are case-sensitive, and
unknown columns are ignored. A line whose first character is `-` is a comment
and is skipped. Empty lines (lines of zero characters) are skipped; a line
that contains only white space is not an empty line but a record with one
field. Every value is trimmed of surrounding white space, and an empty value is
treated as absent. A value is also absent when its column is not named in the
header or when the record is too short to reach the column.
*Source: `utils/csv/CsvBaseReader.java` `parse()`; `utils/csv/CsvBase.java` `getValue()`.*

**Quirk.** The comment rule means a data line that begins with a minus sign —
for example one whose first column is a negative number — is silently skipped.
Put `vehicleId` first, as all fixtures do.

**[AVL-101]** (Core) The columns are:

| Column | Required | Type | Report field |
|---|---|---|---|
| `vehicleId` | yes | string | vehicle ID |
| `time` | yes | see AVL-102 | GPS time |
| `latitude` | yes | decimal degrees | latitude (not rounded) |
| `longitude` | yes | decimal degrees | longitude (not rounded) |
| `speed` | no | decimal, m/s | speed; absent if missing |
| `heading` | no | decimal, degrees | heading; absent if missing |
| `assignmentId` | no | string | assignment identifier (AVL-103) |
| `assignmentType` | no | string | assignment type (AVL-103) |
| `leadVehicleId` | no | string | lead-vehicle ID |
| `driverId` | no | string | driver ID |
| `licensePlate` | no | string | licence plate |
| `passengerCount` | no | integer | passenger count |
| `passengerFullness` | no | decimal, 0.0–1.0 | passenger fullness |

The source tag is `CSV`. *Source: `avl/AvlCsvRecord.java` `getAvlReport()`.*

**[AVL-102]** (Core) *Time column.* If the value contains a colon it is a date
and time and MUST be parsed with the general date parser (`Time.parse`, see
`03-utilities.md`), which tries these patterns in order and uses the first that
parses: `MM-dd-yyyy HH:mm:ss.SSS z`, `MM-dd-yyyy HH:mm:ss.SSS`,
`MM-dd-yyyy HH:mm:ss z`, `MM-dd-yyyy HH:mm:ss`, `MM-dd-yyyy HH:mm`,
`MM-dd-yyyy`, then the platform's default short date-time pattern (which
UTIL-075 lets a reimplementation leave out). Patterns
without a zone are interpreted in the default time zone. If the value contains
no colon it MUST be parsed as a decimal integer of epoch milliseconds.
*Source: `avl/AvlCsvRecord.java` `getAvlReport()`; `utils/Time.java` `parse()`.*

**[AVL-103]** (Core) *Assignment columns.* An assignment is set only when both
`assignmentId` and `assignmentType` have values. `assignmentType` maps by exact,
case-sensitive match: `BLOCK_ID`, `ROUTE_ID`, `TRIP_ID`, `TRIP_SHORT_NAME`; any
other text maps to `UNSET` (the identifier is still stored).
*Source: `avl/AvlCsvRecord.java` `getAvlReport()`.*

**Quirk.** The Java documentation calls `assignmentType` optional, but a row
with an `assignmentId` and no `assignmentType` gets no assignment at all. A
reimplementation MUST copy this.

**[AVL-104]** (Core) Records MUST be returned in file order. A record whose
`time` fails to parse as a date, or whose `time`, `longitude`, `speed`,
`heading`, `passengerCount` or `passengerFullness` fails to parse as a number,
MUST be logged at error level with its record number and skipped; reading
continues. A missing file is logged at error level and yields an empty list.
*Source: `utils/csv/CsvBaseReader.java` `parse()`.*

**Quirk.** Five malformed-input cases behave differently in Java, and a
reimplementation SHOULD instead treat (a), (b), (c) and (e) like AVL-104 (log
the record and skip it) and (d) as an unreadable file (log and return an empty
list):
(a) an unparseable or absent `latitude` is not an error — the stack trace is
printed and the report is created with latitude NaN;
(b) an absent `time` or `longitude` (AVL-100 says when a value is absent)
raises a null-reference error that the reader does not catch, aborting the
whole read, so that no report of the file is returned, and ending the module's
thread without exiting the process;
(c) an absent `vehicleId` yields a report with an absent vehicle ID;
(d) a header that names the same column twice raises an error that the reader
does not catch, with the same result as (b);
(e) a line containing only white space is a one-field record whose `time` is
absent, so it behaves as (b).

#### Writing

**[AVL-110]** (Extended) The AVL CSV writer MUST create the target file's
directory if needed, replace any existing file, and write UTF-8 text with `\n`
line endings. The header line is exactly:

```
vehicleId,time,justTime,latitude,longitude,speed,heading,assignmentId,assignmentType
```

Each report is one line with these fields, separated by commas, with no
quoting or escaping:

| Field | Content |
|---|---|
| `vehicleId` | the vehicle ID |
| `time` | GPS time formatted `MM-dd-yyyy HH:mm:ss.SSS z` in the writer's time zone |
| `justTime` | GPS time formatted `HH:mm:ss` in the writer's time zone |
| `latitude`, `longitude` | fixed 5 decimal places (`Geo.format`, see `03-utilities.md`); optionally transformed first by the China map offset (see `03-utilities.md`) |
| `speed` | fixed 1 decimal place, or empty when absent |
| `heading` | fixed 1 decimal place, or empty when absent or suppressed by AVL-041 |
| `assignmentId` | the identifier, or empty |
| `assignmentType` | the type name (`UNSET` when there is no assignment) |

The writer's time zone is the one named at construction, or the default time
zone when none is named. *Source: `avl/AvlCsvWriter.java`; `utils/csv/CsvWriterBase.java`.*

A file written by AVL-110 can be read by AVL-100: the `time` column matches
the first pattern of AVL-102 and `justTime` is ignored as an unknown column.
The writer does not emit the optional descriptive columns.

#### The batch CSV module

**[AVL-115]** (Core) `org.transitclock.avl.BatchCsvAvlFeedModule` MUST read the
file named by `transitclock.avl.csvAvlFeedFileName` (string, default
`/Users/Mike/cvsAvlData/testAvlData.csv`, a placeholder) with AVL-100 to
AVL-104, in full, before processing anything. It MUST then, for each report in
file order:

1. log the report at info level;
2. apply the real-time delay of AVL-116;
3. set the system time to the report's GPS time;
4. call `AvlProcessor.processAvlReport(report)` and wait for it to return;
5. invoke the optional post-processing callback with the report, if one was
   registered (used by tests to inspect state after each report).

Reports are not sorted; the file's order is the processing order.
*Source: `avl/BatchCsvAvlFeedModule.java` `run()`.*

**[AVL-116]** (Core) *Real-time pacing.* When `transitclock.avl.processInRealTime`
(boolean, default `false`) is true, before processing a report the module
sleeps for `report GPS time − previous report GPS time` milliseconds if that
difference is positive. There is no sleep before the first report, after a
report whose GPS time is 0 or negative, or for a zero or negative difference. When the parameter is false there is no sleep at
all. The sleep uses the wall clock; the system time is not advanced during it.
*Source: `avl/BatchCsvAvlFeedModule.java` `delayIfRunningInRealTime()`.*

**[AVL-117]** (Core) After the last report, the module MUST check the system
property `transitclock.core.integrationTest`. If it is set to any value, the
module sets the system property `transitclock.core.csvImported` to `true` and
returns, leaving the process running. Otherwise it terminates the process with
exit status 0 immediately, without waiting for queued database writes.
*Source: `avl/BatchCsvAvlFeedModule.java` `run()`.*

### 3.8 Playback from the database

**[AVL-120]** (Core) `org.transitclock.avl.PlaybackModule` replays AVL reports
previously stored in the database. Its parameters:

| Parameter | Type, default | Meaning |
|---|---|---|
| `transitclock.avl.playbackStartTime` | string, empty | first instant to replay; parsed by `Time.parse` (AVL-102 patterns) |
| `transitclock.avl.playbackEndTime` | string, empty | instant at which to stop; empty means "up to now" |
| `transitclock.avl.playbackVehicleId` | string, empty | replay only this vehicle; empty means all vehicles |
| `transitclock.avl.playbackRealtime` | boolean, `false` | pace the replay (AVL-124) instead of running as fast as possible |
| `transitclock.avl.playbackSkipIntervalMinutes` | integer, 120 | gaps at least this long are not waited for when pacing |
| `transitclock.avl.playbackStartDelayMinutes` | integer, 3 | wall-clock minutes to wait before starting |

*Source: `avl/PlaybackModule.java`.*

**[AVL-121]** (Core) At construction the module MUST parse the start time. If
it cannot be parsed (which includes the empty default) or is later than the
wall clock, the module logs an error and terminates the process with exit
status −1. The end time is parsed each time the loop condition is evaluated,
with the same two fatal checks. An empty vehicle ID or start time also logs a
warning. *Source: `avl/PlaybackModule.java` constructor, `parsePlaybackStartTime()`, `parsePlaybackEndTime()`.*

**[AVL-122]** (Core) The run MUST proceed as follows.

1. Sleep `playbackStartDelayMinutes` minutes of wall-clock time.
2. Let `begin` be the start time. While `begin` is earlier than the wall clock
   and (the end time is empty or `begin` is earlier than the end time):
   1. read from the database all AVL reports with
      `begin ≤ GPS time < begin + 5 minutes`, restricted to the playback
      vehicle if one is configured, ordered by GPS time ascending;
   2. set `begin` to `begin + 5 minutes`;
   3. for each report in order: apply pacing (AVL-124), log it at info level,
      set the system time to its GPS time, and call
      `AvlProcessor.processAvlReport(report)` synchronously.
3. Log the elapsed time.
4. While the database writer reports a non-empty queue, sleep 10 seconds.
5. Terminate the process with exit status 0.

*Source: `avl/PlaybackModule.java` `run()`, `getBatchOfAvlReportsFromDb()`; `db/structs/AvlReport.java` `getAvlReportsFromDb()`.*

**Quirk.** The end time is only compared with the start of each 5-minute
window, so the last window is read in full: with a start of 10:45:00 and an end
of 10:52:00 the reports up to 10:54:59.999 are replayed. A reimplementation
MAY clamp the final window to the end time.

**Quirk.** The order of two reports with the same GPS time (necessarily from
different vehicles) is whatever the database returns. A reimplementation
SHOULD add vehicle ID as a secondary sort key so that replay order is
deterministic.

**Quirk.** The default start delay is 3 minutes, intended to give a developer
time to attach a debugger. It is real behavior and applies to every run.

**Quirk.** Step 4 asks the database writer for its queue size, and that
figure covers only the prediction queue of the asynchronous database writer
(`db/hibernate/DataDbLogger.java` `queueSize()`). Other record types may still
be unwritten when the process exits.

**[AVL-123]** (Core) During playback the replayed reports are objects loaded
from the `AvlReports` table and are submitted to `AvlProcessor` unchanged;
`AvlProcessor` overwrites their processed time and queues them for storage
again under their existing primary key. Playback is therefore intended to run
with database storage disabled (`transitclock.db.storeDataInDatabase=false`,
see `02-configuration-and-runtime.md`). When storage is left
enabled, the insert of each replayed report fails on its existing primary key:
the report is dropped with one error log line and the stored row, including its
processed time, is unchanged (RUN-132 of `02-configuration-and-runtime.md`;
observed on HSQLDB). By the same rule other records of the replay, such as
arrivals and departures, are stored in addition to those already there.
*Source: `avl/PlaybackModule.java` `run()`; `avl/package-info.java`.*

**Quirk.** If the database query in step 2.1 fails, the query helper returns
no list and the module's thread ends with a null-reference error; the process
keeps running and never exits. A reimplementation SHOULD treat a failed query
as fatal and exit with a non-zero status.

**[AVL-124]** (Core) *Pacing.* When `playbackRealtime` is true, the module
keeps the GPS time of the last report it handled. For the first report (or when
the recorded time is negative) it only records the time. For each later report, let `gap` be its GPS time minus the
recorded time:

- if `gap < playbackSkipIntervalMinutes × 60 000`, sleep in increments of 10
  seconds while the accumulated sleep is less than `gap`, and after each
  increment set the system time to (the system time at the start of the wait +
  the accumulated sleep). The total sleep is therefore `gap` rounded up to a
  multiple of 10 seconds, and zero for a non-positive `gap`;
- otherwise do not sleep.

Then record the report's GPS time. The subsequent step of AVL-122 sets the
system time to the report's exact GPS time. Unlike AVL-116, the recorded time
persists across database windows.
*Source: `avl/PlaybackModule.java` `run()`, `sleepInIncrements()`.*

#### The integration-test harness

`transitclockIntegration/src/main/java/org/transitclock/playback/PlaybackModule.java`
has the same class name as the module above but is not a module: it is a set
of static entry points (`runTrace`) used by the end-to-end tests. It is
described here because it is the path by which the AVL CSV fixtures are
ingested; its use in tests belongs to `15-end-to-end-acceptance.md`.

**[AVL-128]** (Core) `runTrace(gtfsDirectory, avlCsvFile, addPredictionAccuracy,
log, postProcessor)` MUST, in order:

1. set `transitclock.avl.csvAvlFeedFileName` to `avlCsvFile`,
   `transitclock.configFiles` to the harness configuration file
   (`transitclockIntegration/src/main/resources/transitclockConfigHsql.xml`),
   and `transitclock.core.agencyId` to `1`, then load configuration (a value
   already set as a system property wins over the file). That file sets
   `transitclock.core.integrationTest` to `true`, so AVL-117 returns instead
   of exiting, and sets `transitclock.avl.maxSpeed` to 40;
2. copy the GTFS directory to a temporary directory, rewriting the tenth
   column (`end_date`) of every data row of `calendar.txt` to `20500101`, and
   import it as the active configuration revision (see `04-gtfs-import.md`);
3. construct a `BatchCsvAvlFeedModule` for agency `1`, register
   `postProcessor` if given, and call its run method on the calling thread
   (AVL-115), so that `runTrace` returns only after every report has been
   processed;
4. if `addPredictionAccuracy` is true, compute prediction accuracy for the
   wall-clock interval spanned by step 3 and run the travel-time update (see
   `09-travel-times-and-prediction-accuracy.md`). **Quirk:** the predictions
   are selected by creation time, which in a replay is the report's time, not
   the wall clock (PRED-070), so for a recorded trace the interval selects
   none. A reimplementation SHOULD use the interval of the replayed report
   times.

*Source: `transitclockIntegration/src/main/java/org/transitclock/playback/PlaybackModule.java` `runTrace()`, `setupGtfs()`.*

Differences between the two playback mechanisms:

| | `avl/PlaybackModule` | harness `runTrace` |
|---|---|---|
| Report source | `AvlReports` table, 5-minute windows | AVL CSV file, read in full |
| Start and end | configured times | whole file |
| Start delay | 3 minutes by default | none |
| Pacing | optional, 10-second steps, clock advanced during waits | optional (`processInRealTime`), clock not advanced during waits |
| Ordering | by GPS time | file order |
| At the end | waits for the writer queue, exits the process | returns to the caller |
| Common | system time set to each report's GPS time; `AvlProcessor` called synchronously; ingestion filter bypassed | same |

**[AVL-129]** (Core) *Determinism of replay.* The ingestion side of both
mechanisms is deterministic: one thread, a fixed order, the system time set
before each call. A reimplementation MUST preserve that, and SHOULD make the
whole replay deterministic, so that replaying one trace twice gives identical
stored predictions and arrival/departure records.
*Source: `avl/BatchCsvAvlFeedModule.java` `run()`; `avl/PlaybackModule.java` `run()`; `transitclockIntegration/src/main/java/org/transitclock/playback/PlaybackModule.java` `runTrace()`; `docs/integration-tests.md`.*

**Quirk — known non-determinism.** In the Java system, replaying the same
trace with `runTrace` in separate processes produces different numbers of
stored predictions (observed 2155, 2696 and 2118 for one trace) and counts of
arrival/departure records differing by more than a factor of two
(`docs/integration-tests.md`). The cause has not been identified. It is not in
the ingestion code specified here; candidates downstream are components that
read the wall clock instead of the system time, timer-driven modules that keep
running during the replay, asynchronous database writing at exit (AVL-117
does not wait), and iteration over unordered collections. Acceptance tests
that replay a trace therefore assert properties, not exact counts. A
reimplementation MUST NOT copy the non-determinism.

### 3.9 JMS path

JMS (Java Message Service) is a message-broker API. The JMS path lets the
process that reads a feed differ from the process that predicts. It is off by
default and is classed Legacy: its connection bootstrap is written for the
HornetQ broker's JNDI naming service (`jnp://` URLs), which the Artemis client
now on the class path does not provide, and no test exercises a working
connection.

**[AVL-140]** (Legacy) When `transitclock.avl.shouldUseJms` is true, a hand-off
(AVL-011) MUST publish the report as a serialized object message on the topic
named `<agencyId>-AVLTopic`. The producer is created on first use, on the
publishing thread. If it cannot be created, each hand-off logs an error and the
report is lost. If a send fails the producer is re-created and the send retried
once; a second failure is logged and the report is lost.
*Source: `avl/AvlModule.java` `processAvlReportUsingJms()`; `ipc/jms/RestartableMessageProducer.java` `sendObjectMessage()`; `avl/AvlJmsClientModule.java` `getTopicName()`.*

**[AVL-141]** (Legacy) The broker location is `transitclock.ipc.jmsServerURL`
(string, default `jnp://localhost:1099`). A connection is one unshared,
non-transacted, auto-acknowledge session; every producer and consumer opens its
own. A topic that does not exist is created through the broker's management
queue `activemq.management` (operation `createTopic` on resource `jms.server`
with the topic name as both name and JNDI binding) and then looked up again.
*Source: `ipc/jms/JMSWrapper.java`.*

**[AVL-142]** (Legacy) `org.transitclock.avl.AvlJmsClientModule` MUST be listed
as a module in the consuming process. It subscribes to the topic of AVL-140
and, for each object message received, runs the ingestion filter (AVL-035) on
a fixed pool of `transitclock.avl.jmsNumThreads` workers (integer, default 1,
clamped to 1–100). At most `transitclock.avl.jmsQueueSize` reports (integer,
default 350) may be running or waiting at once; when that many are
outstanding, the receiving thread blocks until one finishes. This path has no
"newer replaces older" rule and never drops a report for being late.
*Source: `avl/AvlJmsClientModule.java`; `utils/threading/BoundedExecutor.java`.*

**[AVL-143]** (Legacy) If the consumer cannot be created when the module
starts, the module MUST log one error with the e-mail marker whose text
contains the topic name and the broker URL, and stop. A message that is not an
AVL report is logged and skipped. A receive error is logged (message text
only), followed by a 2-second sleep and an attempt to re-create the consumer.
*Source: `avl/AvlJmsClientModule.java` `run()`, `createMessageConsumer()`, `processAVLDataFromJMSTopic()`; existing test `AvlJmsClientModuleTest`.*

**Quirk.** The source comments say that a failed re-creation of the consumer
ends the module. It does not: the failure is caught by the inner loop, logged
with the e-mail marker, and the receive is retried — every 2 seconds if the old
consumer object survived, or in a tight loop with no sleep if the consumer
reference was cleared (topic lookup returned nothing). Do not copy.

**Porting note.** Go has no JMS and the payload is a Java-serialized object,
so this path cannot interoperate anyway. Omit it; if a split deployment is
needed, publish reports on any broker in a language-neutral encoding and feed
the consumer side into AVL-035.

### 3.10 NMEA and TAIP position parsers

Two small parsers turn GPS receiver sentences into positions. They are used
only by Legacy modules (`GeorgiaTechAvlModule`, `MbtaCommuterRailAvlModule`) but
are pure functions and are specified exactly.

#### NMEA `$GPRMC`

**[AVL-150]** (Legacy) The NMEA parser accepts one sentence as a string and
returns a position (latitude, longitude, speed, heading, epoch time) or
"nothing". It MUST return nothing unless the string starts with `$GPRMC`.
*Source: `avl/NmeaGpsLocation.java` `isValid()`.*

**[AVL-151]** (Legacy) *Checksum.* In checking mode, if the string contains
`*` at an index greater than 0, the two characters after the first `*` are the
stated checksum. The computed checksum is the exclusive-or of the character
codes of every character after the leading `$` and before the first `*`,
written as two upper-case hexadecimal digits. The sentence is rejected unless
the two strings are equal (the comparison is case-sensitive). A sentence with
no `*` is accepted without a check. In ignore-checksum mode this step is
skipped. *Source: `avl/NmeaGpsLocation.java` `calculateChecksum()`, `checksumOk()`.*

**[AVL-152]** (Legacy) The string is split on commas (the checksum is not
removed first; trailing empty fields are dropped) and fields are taken by
position:

| Index | Field | Conversion |
|---|---|---|
| 1 | time of day `hhmmss` or `hhmmss.f…` (UTC) | see AVL-153 |
| 3 | latitude `ddmm.mmmm` | `deg = trunc(value / 100)`; `deg + (value − deg × 100) / 60` |
| 4 | latitude hemisphere | `S` negates; anything else leaves it positive |
| 5 | longitude `dddmm.mmmm` | as latitude |
| 6 | longitude hemisphere | `W` negates |
| 7 | speed in knots | × 0.51444 (32-bit float arithmetic) → m/s |
| 8 | course in degrees | empty → heading absent (NaN) |
| 9 | date `ddmmyy` (UTC) | see AVL-153 |

Field 2 (status `A`/`V`) is not examined: a sentence flagged void is accepted.
Any error while converting (missing field, non-numeric text) makes the parser
return nothing, logged at debug level.
*Source: `avl/NmeaGpsLocation.java` `parse()`, `getLatitude()`, `getLongitude()`, `getSpeed()`, `getHeading()`.*

**[AVL-153]** (Legacy) *Time.* Epoch time is midnight UTC of the date in field
9 plus the time of day in field 1. Hours, minutes and seconds are the first
three pairs of digits. If field 1 contains a `.`, the digits after it are
parsed as an integer and added as that many **milliseconds**. The two-digit
year is resolved to the year within 80 years before and 20 years after the
moment the parser was initialized.
*Source: `avl/NmeaGpsLocation.java` `getTime()`.*

**Quirk.** The fraction is read as an integer count of milliseconds, so `.5`
adds 5 ms and `.50` adds 50 ms; only three-digit fractions are right. A
reimplementation MAY fix this.

**Quirk.** In checking mode a string that has a `*` followed by fewer than two
characters raises an index error out of the parser instead of returning
nothing. A reimplementation SHOULD return nothing.

#### TAIP `RPV`

TAIP is the Trimble ASCII Interface Protocol. Only the position/velocity
response is handled.

**[AVL-160]** (Legacy) The TAIP parser accepts one string and returns a
position or nothing. It MUST return nothing (with a warning) when the string is
absent, is empty, does not start with `>`, does not end with `<`, does not
start with `>RPV`, or is shorter than 35 characters.
*Source: `avl/TaipGpsLocation.java` `validate()`.*

**[AVL-161]** (Legacy) After the leading `>` and trailing `<` are removed, the
fields are taken by character offset (start inclusive, end exclusive):

| Offsets | Field | Conversion |
|---|---|---|
| 0–3 | `RPV` | — |
| 3–8 | seconds into the UTC day, 5 digits | see AVL-162 |
| 8–16 | latitude, sign and 7 digits | ÷ 100000 → degrees |
| 16–25 | longitude, sign and 8 digits | ÷ 100000 → degrees |
| 25–28 | speed in miles per hour | × 0.44704 (32-bit float) → m/s |
| 28–31 | heading in degrees | as is |
| 31–32 | GPS source code | kept as text |
| 32–33 | age-of-data code | kept as text |

A latitude or a longitude of exactly 0.0 makes the parser return nothing and
log an error. Characters beyond offset 33 are ignored. There is no checksum
handling: a sentence carrying the optional `;ID=…;*cc` suffix is parsed by the
same offsets and the suffix is ignored. A numeric field that is not a number
raises a parse error to the caller, which for AVL-207 loses the whole poll.
*Source: `avl/TaipGpsLocation.java` `get()`.*

**[AVL-162]** (Legacy) *Time.* The fix time is midnight UTC of the current
wall-clock day plus the seconds field × 1000. If that result is more than 30
minutes later than the wall clock, 24 hours are subtracted. The parser
therefore gives a wrong day for data older than a day.
*Source: `avl/TaipGpsLocation.java` `get()`.*

### 3.11 Vendor-specific sources in `avl/**`

Each module below is a polling module (AVL-050, AVL-052) unless stated. "No
assignment" means the report is left `UNSET`. Fields not listed are absent.

#### NextBus XML — `org.transitclock.avl.NextBusAvlModule`

**[AVL-170]** (Extended) The request URL MUST be
`<base>?command=vehicleLocations&a=<agency>&details=true&t=<previousTime>` where
`<base>` is `transitclock.avl.nextbus.url` (string, default
`http://webservices.nextbus.com/service/publicXMLFeed`), `<agency>` is
`transitclock.avl.nextbus.agencyNameForFeed` (string, no default) if set and
otherwise the agency ID, and `<previousTime>` is an epoch-millisecond value
initialized to the wall clock minus 60 000 ms when the module is constructed.
*Source: `avl/NextBusAvlModule.java` `getUrl()`.*

**[AVL-171]** (Extended) The response is an XML document. If the root has a
child `Error`, its text is logged at error level and no reports are produced.
If the root has a child `lastTime`, its `time` attribute (epoch milliseconds
on the vendor's clock) replaces `<previousTime>` before the vehicles are read.
*Source: `avl/NextBusAvlModule.java` `extractAvlData()`.*

**[AVL-172]** (Extended) Each `vehicle` child of the root yields one report
from its attributes:

| Attribute | Report field | Conversion |
|---|---|---|
| `id` | vehicle ID | |
| `lat`, `lon` | latitude, longitude | parsed as 32-bit float, widened, rounded to 5 places (AVL-078 rule) |
| `secsSinceReport` | GPS time | `previousTime − secs × 1000 − transitclock.avl.nextbus.apiClockSkewMsecs` (integer, default 0) |
| `speedKmHr` (optional) | speed | × 0.277778 → m/s |
| `heading` (optional) | heading | a negative value means absent |
| `leadingVehicleId` (optional) | lead-vehicle ID | |
| `driverId` (optional) | driver ID | empty string means absent |
| `passengerCount` (optional) | passenger count | a negative value becomes 0 |
| `block` (optional) | assignment, see AVL-173 | passed through a per-agency hook first |
| `tripTag` (optional) | assignment, see AVL-173 | |

Source tag `NextBus`. *Source: `avl/NextBusAvlModule.java` `extractAvlData()`.*

**[AVL-173]** (Extended) *Assignment.* With
`transitclock.avl.nextbus.useTripShortNameForAssignment` (boolean, default
`false`) false: a present `block` gives `BLOCK_ID`. With it true: a present
`tripTag` gives `TRIP_SHORT_NAME`. In every other case there is no assignment.
The block hook is the identity here; agency subclasses override it (AVL-200).
*Source: `avl/NextBusAvlModule.java` `extractAvlData()`, `processBlockId()`.*

**Quirk.** A source comment says the first request covers the last 10 minutes;
the code uses 1 minute.

#### CalAmp UDP — `org.transitclock.avl.calAmp.CalAmpAvlModule`

This module is a listener, not a poller. It receives the binary LM Direct
protocol of CalAmp GPS trackers.

**[AVL-177]** (Extended) The module MUST bind a UDP socket on port
`transitclock.avl.calAmpFeedPort` (integer, default 20500). Failure to bind
terminates the process with exit status −1. Each datagram (buffer 256 bytes)
is parsed as one message. An exception while parsing a datagram is logged and
the datagram dropped; the socket stays open. An exception while receiving, or
while processing a parsed report, is logged, after which the socket is closed
and bound again.
*Source: `avl/calAmp/CalAmpAvlModule.java`; `avl/calAmp/Report.java` `parseReport()`.*

**[AVL-178]** (Extended) *Options header.* If byte 0 is `0x83`: byte 1 is the
length `n` of the mobile ID; the next `n` bytes are the mobile ID, rendered as
two upper-case hexadecimal digits per byte; the next byte is the length of the
mobile-ID type (assumed 1 and not used); the next byte is the mobile-ID type.
The message header starts after it. If byte 0 is anything else there is no
options header and the message header starts at byte 0.
*Source: `avl/calAmp/OptionsHeader.java` `getOptionsHeader()`.*

**[AVL-179]** (Extended) *Message header.* One byte service type, one byte
message type, two bytes sequence number (big-endian). Only message type 10
(Mini Event Report) is processed; any other type is logged at info level and
ignored. *Source: `avl/calAmp/MessageHeader.java`; `avl/calAmp/Report.java` `parseReport()`.*

**[AVL-180]** (Extended) *Mini Event Report body*, all integers big-endian:

| Bytes | Field | Conversion |
|---|---|---|
| 4 | message time | signed, epoch seconds → × 1000 = GPS time |
| 4 | latitude | signed, ÷ 10 000 000 → degrees |
| 4 | longitude | signed, ÷ 10 000 000 → degrees |
| 2 | heading | signed, degrees |
| 1 | speed | signed byte, km/h → × 0.277778 → m/s |
| 1 | fix status | low 4 bits: satellite count; high 4 bits: error flags |
| 1 | communication state | not used |
| 1 | inputs | not used |
| 1 | event code | not used |

If any of the high 4 bits of fix status is set (`0x10` invalid time, `0x20`
invalid fix, `0x40` last known, `0x80` historic) the report is logged as an
error and dropped. Otherwise a report is built with source tag `CalAmp`, no
assignment. *Source: `avl/calAmp/MiniEventReport.java`.*

**[AVL-181]** (Extended) *Vehicle ID mapping.* The vehicle ID is the ID of the
vehicle configuration whose tracker ID equals the mobile ID (see
`01-domain-model-and-schema.md`, vehicle configuration; the lookup re-reads the
table if the tracker is unknown and it was last read more than 5 minutes ago; while the
table is empty Java re-reads it on every such lookup). If there is none,
the mobile ID itself is the vehicle ID.
*Source: `avl/calAmp/MiniEventReport.java` `process()`; `core/dataCache/VehicleDataCache.java` `getVehicleConfigByTrackerId()`.*

**[AVL-182]** (Extended) CalAmp reports MUST be handed off on the direct path
(AVL-020) regardless of `transitclock.avl.shouldUseJms`.
*Source: `avl/calAmp/MiniEventReport.java` `process()`.*

**Quirk.** The speed byte is read as signed, so speeds of 128 km/h and above
become negative and the report is rejected by check 9 of AVL-040. A message
without an options header causes a null-reference error when the mobile ID is
read, which resets the socket. The parser does not check the datagram length,
so a short datagram is completed with bytes left in the buffer by the previous
one. A reimplementation SHOULD read the speed as unsigned, ignore messages
without a mobile ID, and reject short datagrams.

#### Traccar REST — `org.transitclock.custom.traccar.TraccarAVLModule`

Traccar is an open-source GPS tracking server. The module uses a REST client
generated at build time from the API description checked in at
`transitclockTraccarClient/src/main/resources/swagger.json` (Traccar API 4.8);
the module `transitclockTraccarClient` contains nothing else but a
command-line smoke test.

**[AVL-184]** (Extended) At construction the module MUST log in with
`POST <base>/session` (form fields `email`, `password`) using
`transitclock.avl.traccar.baseurl` (string, default `http://127.0.0.1:8082/api`),
`transitclock.avl.traccar.email` (default `admin`) and
`transitclock.avl.traccar.password` (default `admin`), with the same credentials
as HTTP Basic authentication on every call. A failed login prevents the module
from starting. *Source: `custom/traccar/TraccarAVLModule.java` constructor.*

**[AVL-185]** (Extended) On each poll (AVL-050) the module MUST call
`GET <base>/devices?all=true&userId=<id of the logged-in user>` and
`GET <base>/positions`, and build one report per position:

| Report field | From |
|---|---|
| vehicle ID | the `name` of the device whose `id` equals the position's `deviceId`, if that device exists and its name is non-empty; otherwise `deviceId` as decimal text |
| GPS time | `deviceTime` |
| latitude, longitude | `latitude`, `longitude` |
| source tag | `transitclock.avl.traccar.source` (string, default `Traccar`) |

Speed, course and every other position attribute are ignored. No assignment.
Reports are handed off in response order (AVL-011).
*Source: `custom/traccar/TraccarAVLModule.java` `getAndProcessData()`.*

**Quirk.** The Java code compares the two device IDs as boxed integers by
reference, which is true only for values from −128 to 127. For a device ID
above 127 the name is never found and the numeric ID is used as the vehicle
ID. A reimplementation SHOULD compare by value; an operator migrating from the
Java system with more than 127 devices will then see vehicle IDs change from
numbers to names and must be told.

#### Barefoot map matching

Barefoot is an open-source map-matching server. Four classes use it. Together
they form a detour: raw positions are sent to a Barefoot tracker, and the
snapped positions are read back as the AVL feed. The module
`transitclockBarefootClient` contains only a command-line subscriber that
prints what it receives.

**[AVL-187]** (Legacy) *Sending.* A position is sent by opening a TCP
connection to the tracker, writing one line of JSON
`{"id": <vehicle ID>, "time": "<yyyy-MM-dd HH:mm:ssZ>", "point": "POINT(<lon> <lat>)"}`
and reading one line, which must be `SUCCESS`. Three modules send instead of
handing reports off, so the positions they read are not processed locally:

| Module | Positions from | Tracker address |
|---|---|---|
| `custom/traccar/TraccarBarefootAVLModule` | Traccar (AVL-185) | `transitclock.avl.barefoot.server` (default `127.0.0.1`), `transitclock.avl.barefoot.port` (default 1235) |
| `avl/NextBusBarefootAvlModule` | NextBus (AVL-172) | local host, port 1234, fixed |
| `avl/BarefootPlaybackModule` | the database, as AVL-122 but with no start delay, a fixed 10-minute skip threshold, plain sleeps of exactly the gap, the system time set before pacing, and the pacing time of AVL-124 forgotten at every 5-minute window boundary (so the first report of each window is never waited for) | local host, port 1234, fixed |

All three modules make one attempt per position. After address resolution,
the sender allows one second for the TCP connection, write and complete
reply together. It closes the socket on every path. A failed position is
skipped so the next one can proceed. Traccar warns on the first failure
and reports how many samples it dropped when the tracker recovers.

*Source: `custom/traccar/TraccarBarefootAVLModule.java`; `avl/BarefootSampleSender.java`; `avl/NextBusBarefootAvlModule.java`; `avl/BarefootPlaybackModule.java`.*

**[AVL-188]** (Legacy) *Receiving.* `custom/barefoot/BarefootAVLModule` opens a
ZeroMQ subscribe socket to
`tcp://<transitclock.avl.barefoot.subscribe.server>:<transitclock.avl.barefoot.subscribe.port>`
(defaults `127.0.0.1`, 1235) with an empty topic filter and reads messages
forever. Each message is JSON with `id` (vehicle ID), `time` (epoch
milliseconds) and `candidates`, an array of objects with `prob` and `point` (a
WKT point). The candidates are scanned in order; a candidate is taken when its
point differs from the point last taken for that vehicle (or none was taken)
and its `prob` is greater than
`transitclock.avl.barefoot.subscribe.minprobability` (64-bit float, default
0.1). The last candidate taken in the scan supplies the location (latitude =
y, longitude = x). If one was taken, a report is handed off (AVL-011) with
source tag `Barefoot`, no speed, no heading, no assignment.
*Source: `custom/barefoot/BarefootAVLModule.java`.*

**Quirk.** Despite a variable named for it, the code does not pick the most
probable candidate; it picks the last one that passes the threshold.

#### Other hosted vendor feeds

These four integrate with third-party services at fixed hosts. A paragraph and
a field table each; all are Legacy.

**[AVL-191]** (Legacy) **Transloc JSON** — `avl/TranslocAvlModule`. Polls
`<transitclock.avl.transloc.url>vehicles.json?agencies=<transitclock.avl.transloc.agencyId>`
(defaults `https://transloc-api-1-2.p.mashape.com/` and `255`) with request
headers `X-Mashape-Key: <transitclock.avl.transloc.apiKey>` and
`Accept: application/json`. The reports are the elements of
`data.<agencyId>`; an element whose `location` is null is skipped; a JSON
error yields no reports.

| JSON | Report field | Conversion |
|---|---|---|
| `vehicle_id` | vehicle ID | |
| `location.lat`, `location.lng` | latitude, longitude | not rounded |
| `heading` | heading | absent if missing or null |
| `speed` | speed | km/h × 0.277778 |
| `last_updated_on` | GPS time | pattern `yyyy-MM-dd'T'HH:mm:ssX` |

Source tag `Transloc`. No assignment. `route_id` and `call_name` are read only
when debug logging is enabled, and then only to be logged; with debug logging
on, an element that lacks either one is a JSON error and the response yields
no reports. A reimplementation MUST give `transitclock.avl.transloc.apiKey` no
default.
*Source: `avl/TranslocAvlModule.java`.*

**[AVL-192]** (Legacy) **Zonar XML** — `avl/ZonarAvlModule`. Polls
`https://<transitclock.avl.zonarAccount>.zonarsystems.net/interface.php?username=<transitclock.avl.zonarUserName>&password=<transitclock.avl.zonarPassword>&action=showposition&operation=current&logvers=3.2&format=xml`
(three string parameters, no defaults). Each `asset` child of the root yields
a report:

| XML | Report field | Conversion |
|---|---|---|
| attribute `id` | vehicle ID | |
| `lat`, `long` | latitude, longitude | rounded to 5 places |
| `heading` | heading | |
| `speed` with attribute `unit` | speed | parsed as a 32-bit float; when `unit` is `Km/Hour`, widened to 64 bits, multiplied by the 64-bit constant 0.27777777777778 and narrowed back to 32 bits (`float32(float64(speed) * 0.27777777777778)`); any other unit is logged as an error and the value used unconverted |
| `time` | GPS time | epoch seconds × 1000 |

`power` and `odometer` must be present but are unused. Source tag `Zonar`. No
assignment. *Source: `avl/ZonarAvlModule.java`.*

**[AVL-193]** (Legacy) **Workwave JSON** — `avl/WorkwaveAvlModule`. At
construction, and again whenever a response has `success` false, the module
requests `http://gps.workwave.com/map/view-only?api-key=<transitclock.avl.workwaveApiKey>`
and keeps the value of the `PHPSESSID` cookie. It polls
`http://gps.workwave.com/php/points.php` with header
`Cookie: PHPSESSID=<value>`. The reports are the elements of
`points.features`:

| JSON | Report field | Conversion |
|---|---|---|
| `properties.deviceId` | vehicle ID | |
| `geometry.coordinates[1]`, `[0]` | latitude, longitude | strings parsed as decimals |
| `properties.heading` | heading | string parsed as decimal |
| `properties.velocity` | speed | string parsed as decimal, **no unit conversion** |
| `properties.timestamp` | GPS time | pattern `MM/dd/yy hh:mm:ss a`, default time zone |

Source tag `WorkWave`. No assignment. *Source: `avl/WorkwaveAvlModule.java`.*

**[AVL-194]** (Legacy) **AmigoCloud web socket** — `avl/AmigoCloudAvlModule`
with `avl/amigocloud/*`. Not a poller. It obtains a session token with
`GET https://www.amigocloud.com/api/v1/users/<userId>/projects/<projectId>/datasets/<datasetId>/start_websocket_session?token=<apiToken>`
(field `websocket_session` of the JSON reply), connects to
`ws://www.amigocloud.com:5005/socket.io/1/websocket/<random integer>`,
answers the server's bare connect frame (`1::`) with `1::/amigosocket:`, and
once the server confirms the endpoint sends the socket.io frame
`5::/amigosocket:{"name":"authenticate","args":[{"userid":<userId>,"datasetid":<datasetId>,"websocket_session":"<token>"}]}`.
Frames of type `5` carry JSON whose `args[*].data[*]` objects are positions:

| JSON (all strings) | Report field | Conversion |
|---|---|---|
| `object_id` | vehicle ID | text before the first `-`, trimmed |
| `timestamp` | GPS time | epoch seconds × 1000 |
| `latitude`, `longitude` | latitude, longitude | |
| `track` | heading | a value of 0 means absent |
| `speed` | speed | miles per hour × 0.44704 |

Source tag `AmigoCloud`. No assignment. Each position object must also contain
the strings `satellite_fix`, `satellites` and `altitude`, which are only
logged. All the reports of one frame are collected and then handed off
together by AVL-011; a position object that lacks any of the nine fields, or
has a non-numeric value where a number is expected, discards every report of
that frame (the error is logged). If
obtaining the token fails with a JSON error the module retries every 10
seconds (the third consecutive failure is logged with the e-mail marker); when
the socket closes it reconnects after 10 seconds. Parameters:
`transitclock.avl.amigocloud.apiToken` (string), `.userId` (64-bit integer,
default 1194), `.projectId` (64-bit integer, default 661), `.datasetId`
(64-bit integer, default 12556). A
reimplementation MUST give the token no default. *Source: `avl/AmigoCloudAvlModule.java`; `avl/amigocloud/AmigoWebsockets.java`; `avl/amigocloud/AmigoRest.java`.*

#### One-off code in `avl/via` and `avl/socket`

**[AVL-195]** (Legacy) `avl/via` holds three copies of generic classes adapted
for a 2017 trial at VIA (San Antonio) and one module:

- `via/AvlCsvRecord`, `via/AvlCsvReader`, `via/BatchCsvAvlFeedModule` differ
  from AVL-100 to AVL-117 only in that the vehicle column is named `vehicleid`
  (lower case), the `time` column is always parsed with the pattern
  `yyyy-MM-dd hh:mm:ss` in the default time zone, there is no post-processing
  callback, and the process always exits at the end.
- `via/ViaRoute100Trial_GTFSRealtimeModule` reads the single URI in
  `transitclock.avl.gtfsRealtimeFeedURI` as AVL-072 to AVL-080, keeps only reports whose
  assignment identifier is one of about 1 500 trip IDs listed in the source
  file, replaces their assignment with route `100` (`ROUTE_ID`), and hands them
  off.

*Source: `avl/via/*.java`.*

**[AVL-196]** (Legacy) `avl/socket/Client` and `avl/socket/Server` are two
stand-alone test programs that send and print text lines on TCP port 4444.
They do not produce AVL reports and nothing refers to them. There is no
socket-based AVL module in `avl/**` other than CalAmp (UDP, AVL-177); the TCP
readers are the Georgia Tech module (AVL-204) and the Barefoot sender
(AVL-187). *Source: `avl/socket/Client.java`, `avl/socket/Server.java`.*

### 3.12 AVL sources under `custom/**`

All of these are Legacy: each was written for one agency or one trial. They
are listed so that the decision to drop them is informed. Unless stated they
are polling modules using AVL-050 and AVL-052 and hand off with AVL-011.

**[AVL-200]** (Legacy) **NextBus variants.** Four subclasses of the NextBus
module (AVL-170) change one thing each. `custom/sfmta/MuniNextBusAvlModule` and
`custom/lametro/LametroNextBusAvlModule` strip all leading `0` characters from
the block. `custom/mbta/MbtaNextBusAvlModule` replaces every `_` in the block
with `-`. `custom/lametro/LametroRailNextBusAvlModule` takes the feed's agency
name from `transitclock.custom.lametro.agencyNameForLametroRailFeed` instead.
`custom/missionBay/MissionBayAvlModule` hands each report off normally and
then also passes it to the SFMTA reporting uploader (see
`14-operations-and-tooling.md`).
*Source: `custom/sfmta/MuniNextBusAvlModule.java`, `custom/lametro/LametroNextBusAvlModule.java`, `custom/lametro/LametroRailNextBusAvlModule.java`, `custom/mbta/MbtaNextBusAvlModule.java` `processBlockId()`; `custom/missionBay/MissionBayAvlModule.java` `processAvlReport()`.*

**[AVL-201]** (Legacy) **Irish Rail GTFS-realtime** —
`custom/irishrail/GtfsRtAvlModule`. Identical to `GtfsRealtimeModule`
(AVL-070 to AVL-080) except that each report's source tag is changed to
`gtfsrt`. It registers the parameter `transitclock.avl.gtfsRealtimeFeedURI` a
second time with a different default
(`http://developer.onebusaway.org/wmata-gtfsr/vehiclePositions`).
*Source: `custom/irishrail/GtfsRtAvlModule.java` `getAndProcessData()`.*

**[AVL-202]** (Legacy) **MBTA BusLoc JSON** — `custom/mbta/BusLocAvlModule`.
Polls `transitclock.avl.mbtaBusLocFeedUrl` (default an S3 URL). For each
element of `entity` whose `vehicle.trip.route_id` equals
`transitclock.avl.testroute` (default `77` in this class): vehicle ID
`vehicle.vehicle.id`; GPS time `vehicle.timestamp` × 1000; latitude and
longitude from `vehicle.position`; heading `vehicle.position.bearing` (integer);
no speed; assignment `vehicle.block_id` as `BLOCK_ID`; source tag `BusLoc`.
*Source: `custom/mbta/BusLocAvlModule.java` `processData()`.*

**[AVL-203]** (Legacy) **MBTA v3 API JSON** — `custom/mbta/HighFreqAvlModule`.
Polls `transitclock.avl.feedUrl` (default a `https://api-v3.mbta.com/vehicles/`
query for six vehicles). For each element of `data`, optionally filtered by
`relationships.route.data.id` equal to `transitclock.avl.testroute`: vehicle ID
`id`; GPS time `attributes.updated_at` (pattern `yyyy-MM-dd'T'HH:mm:ssXXX`);
`attributes.latitude`, `.longitude`, `.bearing`; no speed; assignment
`relationships.trip.data.id` as `TRIP_ID`; source tag `HighFreq`.
*Source: `custom/mbta/HighFreqAvlModule.java` `processData()`.*

**[AVL-204]** (Legacy) **Georgia Tech TCP** —
`custom/georgiaTech/GeorgiaTechAvlModule`. Not a poller. Connects to
`transitclock.avl.georgiaTechFeedDomainName` :
`transitclock.avl.georgiaTechFeedPort` (no defaults) and reads text records:
one `$GPRMC` line (parsed by AVL-150 in ignore-checksum mode) followed by
`NAME=value` lines up to an empty line. `VID` is the vehicle ID and `J` the
assignment (`BLOCK_ID`); source tag `GeorgiaT`. Any error, including an
unparseable sentence or end of stream, closes the connection, which is
re-opened after 5 seconds.
*Source: `custom/georgiaTech/GeorgiaTechAvlModule.java` `readLoop()`, `readVehicleDataFromSocket()`.*

**[AVL-205]** (Legacy) **Georgia Tech trolley JSON** — `custom/gtt/GTTAvlModule`.
Polls the fixed URL `http://m.gatech.edu/api/buses/position`, a JSON array of
`{id, lat, lng, route, ts}`. Only elements with `route` equal to `red`, or
whose `id` is in the list `transitclock.gtt.vehiclesonredroute`, are used. GPS
time is today's date in the default time zone combined with `ts` (`HH:mm:ss`).
Source tag `GTT`, no assignment. The module remembers the GPS time of each
vehicle's first report. An element whose GPS time equals that remembered time is
left out; the other elements of the poll are handed off normally.
**Quirk:** the remembered time is never updated. A vehicle that has reported a
second time and then stops reporting is therefore handed off again on every poll
(on the direct path AVL-037 drops the repeats).
*Source: `custom/gtt/GTTAvlModule.java` `processData()`.*

**[AVL-206]** (Legacy) **Georgia Tech trolley archive** —
`custom/gtt/GTTCsvAvlModule`. Synchronous path. Reads every file in the
directory `transitclock.gtt.csvfolder` (default `/data`) in file-name order;
each line is split on commas with no header: field 1 is the time
(`yyyy-MM-dd HH:mm:ss`), field 2 the vehicle ID, field 3 the longitude, field 4
the latitude (fields counted from 0). Source tag `GTT`, no assignment. Honors
`transitclock.avl.processInRealTime` as AVL-116. Does not exit at the end.
*Source: `custom/gtt/GTTCsvAvlModule.java` `run()`.*

**[AVL-207]** (Legacy) **MBTA commuter rail text** —
`custom/mbta/MbtaCommuterRailAvlModule`. Polls
`transitclock.avl.mbtaCommuterRailFeedUrl`. The body is text; a line is used
when it contains both `Vehicle ID:` and `Location[`. From the line: vehicle ID
(digits after `Vehicle ID:`), workpiece (digits after `Workpiece:`), pattern
(digits after `Pattern:`), and a TAIP sentence (from `>` to the last `<` after
`GPS:`), parsed by AVL-160. Workpiece and pattern are normalized: one or two
digits are left-padded with `0` to three; four digits ending `00` are cut to
their first two. The assignment is the pattern as `TRIP_SHORT_NAME`, and the
report's extra name/value pair is set to (`workpiece`, workpiece). Source tag
`MBTA`. Within one poll only the last line for each vehicle ID is kept.
*Source: `custom/mbta/MbtaCommuterRailAvlModule.java` `parseAvlReport()`, `adjustAssignment()`.*

**[AVL-208]** (Legacy) **Keolis commuter rail JSON** —
`custom/mbta/KeolisAvlModule`. Polls the same URL parameter as AVL-207. The
body is a JSON object whose keys are trip names. For each value: vehicle ID
`vehicle_id` (integer as text); `vehicle_lat`, `vehicle_lon`; speed
`vehicle_speed` in miles per hour × 0.44704; heading `vehicle_bearing`; GPS
time `vehicle_timestamp` × 1000 **plus**
`transitclock.mbta.keolisFeedAvlTimeOffset` hours (integer, default 5);
assignment the text after the last `-` of the key, as `TRIP_SHORT_NAME`;
source tag `Keolis`.
*Source: `custom/mbta/KeolisAvlModule.java` `processData()`.*

**[AVL-209]** (Legacy) **MTA Bus Time SIRI XML** —
`custom/nyc/BusTimeSiriAvlModule`. Polls a fixed MTA vehicle-monitoring URL,
which takes an API key (a reimplementation MUST read the key from
configuration). For each `VehicleActivity/MonitoredVehicleJourney`: vehicle
ID is the text after the last `_` of `VehicleRef`; GPS time is
`RecordedAtTime` (ISO 8601 with milliseconds and a zone offset); latitude and
longitude from `VehicleLocation` (32-bit floats, not rounded); heading is
`90 − Bearing`, plus 360 if negative (the feed's bearing is counter-clockwise
from east); no speed; assignment is derived from
`FramedVehicleJourneyRef/DatedVehicleJourneyRef` by taking the text after its
last `-` and then the text after the first `_` of that, as `BLOCK_ID`; source
tag `SIRI`.
*Source: `custom/nyc/BusTimeSiriAvlModule.java` `extractAvlData()`.*

**[AVL-210]** (Legacy) **Small JSON feeds.**
`custom/swordsexpress/SwordsExpressAvlModule` polls a fixed URL returning an
array of arrays `[vehicleId, lat, lon, "yyyy-MM-dd HH:mm:ss", …]` (an entry with
fewer than three elements is skipped; in Java an entry with exactly three, or
with a value that cannot be parsed, loses the whole poll, and a reimplementation
SHOULD skip only that entry); source tag `Swords Express`, stored as
`Swords Exp`. `custom/wexfordcoach/WexfordCoachAvlModule` polls a fixed URL
returning an array of `{Name, Latitude, Longitude, Time}` with the same time
pattern; source tag `Wexford Coach`, stored as `Wexford Co`. Neither supplies
speed, heading or an assignment; times are in the default time zone.
*Source: `custom/swordsexpress/SwordsExpressAvlModule.java`, `custom/wexfordcoach/WexfordCoachAvlModule.java` `processData()`.*

**[AVL-211]** (Legacy) **VTA ACS text** — `custom/vta/VtaAcsAvlModule`. Polls
`transitclock.avl.vta.url`. Each line is split on commas with no header: field
0 vehicle ID, field 3 block (`BLOCK_ID`), fields 9 and 10 latitude and
longitude, field 11 epoch seconds. Source tag `VTA_ACS`. One malformed line
discards the whole poll.
*Source: `custom/vta/VtaAcsAvlModule.java` `processData()`.*

**[AVL-212]** (Legacy) **Amazon SQS queue (WMATA)** —
`custom/aws/AvlSqsClientModule` with `WmataAvlTypeUnmarshaller`. Not a poller.
Receives messages from the SQS queue `transitclock.avl.sqsUrl` in region
`us-east-1` using `transitclock.avl.sqsKey` / `sqsSecret`, deletes the first
message of each receive call from the queue on a separate thread without
waiting for it to be processed (the receive call uses the service default of
one message per call, so this is every message, and delivery is at most once),
optionally
republishes the raw body to the SNS topic `transitclock.avl.snsArn`, and
converts each body with the class named by `transitclock.avl.unmarshaller`.
The default converter accepts a JSON object, a JSON array of objects, or an
SNS envelope whose `Message` field holds either; per object:

| JSON | Report field | Conversion |
|---|---|---|
| `vehicleid` (number) | vehicle ID | decimal text |
| `avlDate` | GPS time | epoch milliseconds |
| `latitude`, `longitude` | latitude, longitude | |
| `heading` | heading | |
| `averageSpeed` | speed | × 0.3048 (feet per second → m/s) |
| `blockAlpha` (optional) | assignment | `BLOCK_ID` |

Source tag `sqs`. An object lacking any of the first four is logged and
skipped. If `transitclock.avl.filterVehicleIdList` (comma-separated) is set,
only reports for those vehicle IDs continue. Reports go to the ingestion
filter (AVL-035) on the module's own worker pool, sized like AVL-142. Queue
depths and latencies derived from the optional `received` and `processed`
fields are published as monitoring metrics (see
`14-operations-and-tooling.md`). **Quirk:** an object without `heading` or
`averageSpeed` causes a null-reference error and is lost.
*Source: `custom/aws/AvlSqsClientModule.java`; `custom/aws/WmataAvlTypeUnmarshaller.java` `toAvlReports()`, `toAvlReport()`.*

**[AVL-213]** (Legacy) **External AVL database** — `custom/DbAvlReader`. Every
`transitclock.avl.pollingRateMsec` (integer, default 30000) runs the SQL in
`transitclock.avl.dbQuery` against the JDBC URL `transitclock.avl.dbUrl` and
builds a report per row from columns 2 (vehicle ID), 3 (timestamp), 4
(latitude) and 5 (longitude); source tag `db`; no assignment. Reports go to
the ingestion filter on the module's own worker pool, sized by the same
parameters as AVL-142 but without the clamp to 1–100. **Quirk:** after a failed
poll Java tries again at once; a reimplementation SHOULD wait for the polling
interval. *Source: `custom/DbAvlReader.java` constructor, `run()`, `readRow()`.*

**[AVL-214]** (Legacy) **Bullrunner archive** —
`custom/bullrunner/BullrunnerPlaybackModule`. A poller that replays history:
each poll requests `<transitclock.avl.bullrunnerbasePlaybackUrl>?timestamp=<t>`,
where `t` starts at `transitclock.avl.bullrunner.playbackStartTime` and
advances by 30 seconds after each response that parses completely. A response
with a JSON error, including an entity that lacks a required field, gives no
reports, and the same `t` is requested again. The body is GTFS-realtime rendered as JSON.
For each entity with a `trip.routeId` (optionally equal to
`transitclock.avl.testroute`): the system time is set to `t`, and a report is
built with vehicle ID `vehicle.vehicle.id`, GPS time `t` (not the feed's
time), `position.latitude`, `.longitude`, heading `position.bearing` truncated to
an integer, no speed,
assignment `routeId` as `ROUTE_ID`, source tag `BullrunnerArchive` (stored as
`Bullrunner`). Reports are handed off by AVL-011, so with wall-clock validation
(AVL-040) they are subject to the 10-year limit.
*Source: `custom/bullrunner/BullrunnerPlaybackModule.java` `processData()`.*

**[AVL-215]** (Legacy) **UTA SIRI XML** — `custom/SiriLikeModule`. Despite its
name this is an input. It does not use the polling loop: once per second (plus
the time the requests take) it requests
`http://api.rideuta.com/SIRI/SIRI.svc/VehicleMonitor/ByRoute?route=<route>&usertoken=<key>`
for each of about 250 route names listed in the source (a reimplementation
MUST read the key from configuration). For each
`/Siri/VehicleMonitoringDelivery/VehicleActivity/MonitoredVehicleJourney`:
vehicle ID `VehicleRef`; latitude and longitude from `VehicleLocation`; speed
`Extensions/Speed` (no unit conversion); heading `Extensions/Bearing`;
assignment `FramedVehicleJourneyRef/DatedVehicleJourneyRef` as `TRIP_ID`;
source tag `UTASIRI`. The GPS time of every vehicle in a response is the
*first* `VehicleActivity/RecordedAtTime` of that response. Reports go to the
ingestion filter (AVL-035) on the module's own single worker with at most 100
outstanding (as AVL-142). Any error, such as a missing speed, abandons the rest
of the cycle, and the next cycle starts at the first route without the
one-second wait. Nothing in the repository refers to this class.
*Source: `custom/SiriLikeModule.java` `refresh()`, `parse()`, `parseVehicles()`.*

**Quirk.** Several of these classes register a parameter name that another
class also registers, with a different default: `transitclock.avl.testroute`
(AVL-202, AVL-203, AVL-214), `transitclock.avl.jmsNumThreads` and
`transitclock.avl.jmsQueueSize` (AVL-142, AVL-212, AVL-213),
`transitclock.avl.gtfsRealtimeFeedURI` (AVL-070, AVL-201),
`transitclock.avl.processInRealTime` (AVL-116, AVL-206),
`transitclock.avl.mbtaCommuterRailFeedUrl` (AVL-207, AVL-208). Each class
reads its own registration, so the effective default depends on which class is
asking.

### 3.13 Octal-escape decoder

Protocol-buffer text format prints non-ASCII bytes of a string as
backslash-octal escapes. `feed/gtfsRt/OctalDecoder` turns such text back into
readable characters. It is not used during ingestion; its only callers are the
human-readable variants of the GTFS-realtime output endpoints (see
`11-rest-api.md` and `12-realtime-feeds-and-commands.md`). It is specified
here because the file is in this section's packages.

**[AVL-220]** (Extended) `convertOctalEscapedString(text)` MUST convert its
input to bytes (the platform default encoding in Java, which is UTF-8 on the
Java 21 runtime the project targets), then scan the bytes: a backslash consumes itself and
the next three bytes, which are read as octal digits `d1 d2 d3` and replaced by
the single byte `d1 × 64 + d2 × 8 + d3` (low 8 bits); any other byte is copied.
The resulting byte sequence MUST then be decoded as UTF-8 limited to one-,
two- and three-byte sequences (code points up to U+FFFF), and decoding stops at
the first zero byte.
*Source: `feed/gtfsRt/OctalDecoder.java` `convertOctalEscapedString()`, `decode()`.*

**Quirk.** Every backslash is assumed to start a three-digit octal escape. The
other escapes of protocol-buffer text format (`\n`, `\"`, `\\`, `\'`, `\t`,
`\r`) are mis-decoded, and a backslash within the last three bytes of the
input raises an index error. Four-byte UTF-8 sequences (characters outside the
Basic Multilingual Plane, such as emoji) are decoded wrongly. A
reimplementation that emits text format with a library that already writes
UTF-8 does not need this function at all; one that keeps it SHOULD handle the
other escapes and four-byte sequences.

## 4. Configuration

Parameters that affect Core and Extended behavior in this section. The
complete catalogue, and the rules for how values are supplied, are in
`02-configuration-and-runtime.md`.

### Hand-off, queue and filter

| Parameter | Type | Default | Unit | Effect |
|---|---|---|---|---|
| `transitclock.avl.shouldUseJms` | boolean | `false` | — | Selects the JMS path instead of the direct path (AVL-011) |
| `transitclock.avl.queueSize` | integer | 2000 | reports | Capacity of the direct-path queue (AVL-021) |
| `transitclock.avl.numThreads` | integer | 1 | threads | Maximum direct-path workers, clamped to 1–25 (AVL-021) |
| `transitclock.avl.minTimeBetweenAvlReportsSecs` | integer | 5 | s | Per-vehicle rate limit (AVL-038) |
| `transitclock.avl.minLatitude` | float (32-bit) | 15.0 | degrees | Bounding box (AVL-040) |
| `transitclock.avl.maxLatitude` | float (32-bit) | 55.0 | degrees | Bounding box |
| `transitclock.avl.minLongitude` | float (32-bit) | −135.0 | degrees | Bounding box |
| `transitclock.avl.maxLongitude` | float (32-bit) | −60.0 | degrees | Bounding box |
| `transitclock.avl.maxSpeed` | double | 31.3 | m/s | Largest reported speed accepted (AVL-040). Also used by the matcher, see `06-matching.md` |
| `transitclock.avl.minSpeedForValidHeading` | double | 1.5 | m/s | Below this speed the heading is treated as absent (AVL-041) |
| `transitclock.avl.unpredictableAssignmentsRegEx` | string | empty | — | Assignments matching in full are not valid (AVL-042) |

`configData/AvlConfig.java` also defines `transitclock.avl.alternativemaxspeed`
(double, 15.0), `transitclock.avl.maxStopPathsAhead` (integer, 999) and
`transitclock.avl.shouldLogToStdOut` (boolean, `false`). None is read by the
code in this section; the catalogue in `02-configuration-and-runtime.md` says
what each does.

### Polling and GTFS-realtime

| Parameter | Type | Default | Unit | Effect |
|---|---|---|---|---|
| `transitclock.avl.feedPollingRateSecs` | integer | 5 | s | Poll period, start to start (AVL-050) |
| `transitclock.avl.feedTimeoutInMSecs` | integer | 10000 | ms | Connect and read time-out of the default fetch (AVL-052); not applied to GTFS-realtime in Java |
| `transitclock.avl.url` | string | none | — | URL for the default fetch when the module does not supply one |
| `transitclock.avl.authenticationUser` | string | none | — | Basic-authentication user for the default fetch |
| `transitclock.avl.authenticationPassword` | string | none | — | Basic-authentication password for the default fetch |
| `transitclock.avl.shouldProcessAvl` | boolean | `true` | — | When false the default fetch parses but does not hand off |
| `transitclock.avl.gtfsRealtimeFeedURI` | string | `file:///C:/Users/Mike/gtfsRealtimeData` | — | Comma-separated VehiclePositions URIs (AVL-070) |
| `transitclock.avl.gtfsRealtimeFeedURIs` | list, `;`-separated | none | — | URIs for the batch GTFS-realtime module (AVL-085) |

### Batch and playback

| Parameter | Type | Default | Unit | Effect |
|---|---|---|---|---|
| `transitclock.avl.csvAvlFeedFileName` | string | `/Users/Mike/cvsAvlData/testAvlData.csv` | — | AVL CSV file to replay (AVL-115) |
| `transitclock.avl.processInRealTime` | boolean | `false` | — | Pace the CSV replay (AVL-116) |
| `transitclock.avl.playbackStartTime` | string | empty | — | Start of database playback (AVL-121) |
| `transitclock.avl.playbackEndTime` | string | empty | — | End of database playback |
| `transitclock.avl.playbackVehicleId` | string | empty | — | Restrict playback to one vehicle |
| `transitclock.avl.playbackRealtime` | boolean | `false` | — | Pace the playback (AVL-124) |
| `transitclock.avl.playbackSkipIntervalMinutes` | integer | 120 | min | Gaps this long or longer are not waited for |
| `transitclock.avl.playbackStartDelayMinutes` | integer | 3 | min | Wall-clock wait before playback starts |

Two names are read directly as system properties rather than through the
configuration framework: `transitclock.core.integrationTest` (presence only)
and `transitclock.core.csvImported` (written, AVL-117).

### Extended and Legacy sources

The parameters of the NextBus, CalAmp, Traccar, Barefoot, JMS and vendor
modules are given with their requirements in sections 3.9, 3.11 and 3.12.

## 5. Porting notes

**Porting note — module registry.** Java starts modules by reflection on a
class name. Existing configuration files name classes such as
`org.transitclock.avl.GtfsRealtimeModule`. Keep a table from those names to Go
constructors so that existing configurations keep working, and reject an
unknown name with a clear error.

**Porting note — direct path.** The executor and queue map to a buffered
channel of capacity `queueSize` plus `numThreads` goroutines. Use a
non-blocking send (`select` with `default`) to reproduce "never block the
feed, reject when full" (AVL-022, AVL-026). Keep a mutex-protected map from
vehicle ID to the GPS time of the last report sent on the channel, and have
each receiver compare before processing (AVL-024). Do not replace the queue
with a coalescing map keyed by vehicle: that would change the order in which
vehicles are processed.

**Porting note — per-vehicle ordering.** With more than one worker the Java
system gives no per-vehicle ordering. A Go implementation can do better at no
cost by routing each report to a worker chosen by a hash of the vehicle ID;
AVL-025 permits this.

**Porting note — singletons and static maps.** `AvlExecutor`, the filter's
"previous accepted report" map and the queue's "latest submitted" map are
process-wide statics in Java. Make them fields of one ingestion object owned
by Core, so tests can create a fresh one. Neither map is ever pruned in Java,
and a reimplementation SHOULD NOT prune the "previous accepted report" map by
age: a vehicle that comes back with an older timestamp would then pass AVL-037
as if it were new, because AVL-040 rejects only very old reports. One entry per
vehicle is small.

**Porting note — clocks.** Validation (AVL-040), the GTFS-realtime timestamp
fallback (AVL-077), TAIP (AVL-162), NextBus (AVL-170) and the playback loop
conditions (AVL-122) read the wall clock; the synchronous path sets the system
clock. Inject both as interfaces so the acceptance tests can fix "now".

**Porting note — process exit.** Batch and playback modules call
`System.exit` from a worker thread. In Go, return a completion signal to
`main` and exit there, after flushing the database writer (which Java does not
do reliably, see AVL-117 and the quirk under AVL-122).

**Porting note — HTTP.** `net/http` decodes gzip transparently when the caller
does not set `Accept-Encoding` itself; that satisfies steps 3 and 6 of AVL-052
without advertising `deflate`. For a module that has turned compression off,
disable the transparent decoding so that no `Accept-Encoding` is sent, and
decompress a response marked `Content-Encoding: gzip` in the caller (step 6
still applies). Set `http.Client.Timeout` or a dialer and
response-header time-out for AVL-052 step 2, and apply the same client to the
GTFS-realtime fetch (see the quirk under AVL-073). `file:` URIs need a
separate code path.

**Porting note — protocol buffers.** Generate Go bindings from
`gtfs-realtime.proto`. The message is proto2, so optional scalars are pointers
and "present" (AVL-075) is a nil check; do not use the `Get…` accessors to
test presence, which is exactly the Java mistake described under AVL-076.
Decode with required-field checking on, which is what a proto2 decoder does
unless it is told to accept partial messages; do not enable partial decoding,
or feeds that Java rejects whole would be accepted in part (AVL-074).
Bindings generated from a later revision of `gtfs-realtime.proto` may declare
further required fields inside messages that the 0.0.4 schema does not define
(Java skips those as unknown fields); to accept exactly the feeds Java
accepts, check the generated schema against the table in AVL-074 and, if it
differs, decode partially and enforce the table explicitly. Enforce the 200 MB
limit with a limited reader.

**Porting note — CSV.** `encoding/csv` handles quoting. Set `Comment = '-'`,
strip a leading byte-order mark, set `FieldsPerRecord = -1`, build a
header-name index from the first record, and trim each value.

**Porting note — regular expressions.** AVL-042 uses a whole-string match
(Java `Matcher.matches`). Go's `regexp.MatchString` finds a substring; wrap the
configured expression as `^(?:` … `)$`. Java and Go (RE2) syntax differ for
back-references and look-around, which RE2 does not support; reject such an
expression at start-up with a clear error.

**Porting note — date patterns.** The Java patterns map to Go layouts as
`MM-dd-yyyy HH:mm:ss` → `01-02-2006 15:04:05`, and so on. Java's parser is
lenient (it accepts one-digit months and days, ignores trailing text, and
rolls over out-of-range fields) and zone abbreviations such as `EDT` are
resolved by Java's own tables; `03-utilities.md` specifies the exact behavior
required of `Time.parse`.

**Porting note — 32-bit floats.** Speed and heading are 32-bit throughout, and
unit conversions (km/h, mph, knots) are done in 32-bit arithmetic. Use
`float32` for the multiplication if stored values must match the Java system
digit for digit. The one exception is Zonar (AVL-192), which multiplies in
64 bits and then narrows.

**Porting note — JMS, Barefoot, AmigoCloud, SQS.** These need client libraries
(JMS, ZeroMQ, socket.io 0.9, AWS) for services that are obsolete or
agency-specific. Omit them unless a deployment needs one.

## 6. Acceptance tests

Unless a test says otherwise: the default time zone is `America/New_York`; the
bounding-box, speed and rate-limit parameters have their defaults; "the
handler" is a test double standing in for `AvlProcessor.processAvlReport`;
"the wall clock" is an injected clock; and every GTFS-realtime `FeedMessage`
has a `header` with `gtfs_realtime_version: "1.0"` and every entity has an
`id` (AVL-074).

#### AT-AVL-001 — Optional numeric fields and the source tag

- Covers: AVL-001, AVL-002, AVL-003
- Source: existing test `transitclock/src/test/java/org/transitclock/db/structs/AvlReportTest.java` `constructorNormalizesNaNSpeedAndHeadingToInvalid()`, `sourceLongerThanTenCharsIsTruncated()`, `shortSourceIsUntouched()`, `defaultAssignmentTypeIsUnset()`

Given a report built for vehicle `v1` at (37.7749, −122.4194) with speed NaN and heading NaN
Then the report has no speed and no heading, and reading either gives NaN
And its assignment type is `UNSET`

| Source tag given | Source tag stored |
|---|---|
| `source-is-way-too-long` | `source-is-` |
| `svc` | `svc` |

#### AT-AVL-002 — Setting an assignment

- Covers: AVL-004
- Source: existing test `transitclock/src/test/java/org/transitclock/db/structs/AvlReportTest.java` `setAssignmentRejectsNullIdWithNonUnsetType()`, `setAssignmentAllowsNullWithUnsetType()`

Given a report whose assignment is (`good`, `BLOCK_ID`)
When the assignment is set to (absent, `BLOCK_ID`)
Then the assignment is still (`good`, `BLOCK_ID`)
When the assignment is set to (absent, `UNSET`)
Then the report has no assignment identifier and its type is `UNSET`

#### AT-AVL-003 — A newer queued report makes older queued reports for the same vehicle obsolete

- Covers: AVL-020, AVL-022, AVL-023, AVL-024, AVL-025
- Source: derived from the scenario in `avl/AvlExecutor.java` `main()` and the rules of `avl/AvlQueue.java`

Given `transitclock.avl.numThreads = 1` and `transitclock.avl.queueSize = 2000`
And a handler that blocks on its first call until released
When these reports are submitted in this order while the handler is blocked:
(`v1`, 0), (`v2`, 1000), (`v3`, 2000), (`v1`, 3000), (`v2`, 4000), (`v3`, 5000), (`v1`, 6000), (`v1`, 7000), (`v1`, 8000) — each (vehicle ID, GPS time in ms)
And the handler is released
Then the handler is called exactly four times, in this order: (`v1`, 0), (`v2`, 4000), (`v3`, 5000), (`v1`, 8000)

Reasoning: (`v1`, 0) goes straight to the first worker. The other eight are
queued; the latest submitted times are v1 → 8000, v2 → 4000, v3 → 5000. Taken
from the head: (`v2`, 1000) < 4000, (`v3`, 2000) < 5000 and (`v1`, 3000) < 8000
are discarded; (`v2`, 4000) and (`v3`, 5000) are equal to the latest and run;
(`v1`, 6000) and (`v1`, 7000) are discarded; (`v1`, 8000) runs. The handler
here replaces the whole ingestion filter, so AVL-037 and AVL-038 do not apply.

#### AT-AVL-004 — A full queue rejects the incoming report without blocking

- Covers: AVL-021, AVL-022, AVL-026
- Source: derived from `avl/AvlExecutor.java` constructor and `rejectedHandler`

Given `transitclock.avl.numThreads = 1` and `transitclock.avl.queueSize = 2`
And a handler that blocks until released (as in AT-AVL-003 it replaces the whole ingestion filter), which has begun processing (`a`, 1000), in a process that has not yet rejected any report
When (`b`, 1000), (`c`, 1000), (`d`, 1000) and (`e`, 1000) are submitted in that order
Then every submission returns without blocking
And an error naming queue capacity 2 is logged for (`d`, 1000) with the e-mail marker
And an error is logged for (`e`, 1000) without the e-mail marker
When the handler is released
Then the handler is called for `a`, `b`, `c` in that order and never for `d` or `e`

#### AT-AVL-005 — Thread count is clamped

- Covers: AVL-021
- Source: derived from `avl/AvlExecutor.java` constructor (`MAX_THREADS = 25`)

| `transitclock.avl.numThreads` | Maximum workers used | Error logged |
|---|---|---|
| 0 | 1 | yes |
| 1 | 1 | no |
| 25 | 25 | no |
| 26 | 25 | yes |

#### AT-AVL-006 — Ingestion filter: duplicates, out-of-order reports and the rate limit

- Covers: AVL-035, AVL-036, AVL-037, AVL-038
- Source: derived from `avl/AvlClient.java` `run()`; gap arithmetic shown

Given the wall clock reads 2016-05-05T14:46:00Z (epoch 1462459560000)
And `transitclock.avl.minTimeBetweenAvlReportsSecs = 5`
And every report is for vehicle `8062` at (38.88489, −77.02115)
When reports with these GPS times pass through the filter one after another

| # | GPS time (ms) | Previous accepted | Gap ms → `gapSecs` | Outcome |
|---|---|---|---|---|
| 1 | 1462459509000 | none | — | processed |
| 2 | 1462459509000 | 1462459509000 | equal time | dropped, warning |
| 3 | 1462459508000 | 1462459509000 | older | dropped, warning |
| 4 | 1462459513999 | 1462459509000 | 4999 → 4 | position cached only |
| 5 | 1462459514000 | 1462459509000 | 5000 → 5 | processed |
| 6 | 1462459518999 | 1462459514000 | 4999 → 4 | position cached only |
| 7 | 1462459519000 | 1462459514000 | 5000 → 5 | processed |

Then the handler is called for reports 1, 5 and 7 only
And the cache-only call is made for reports 4 and 6 only
And a report for vehicle `8063` with GPS time 1462459509000 submitted afterwards is processed

#### AT-AVL-007 — Validation

- Covers: AVL-040
- Source: existing tests `transitclock/src/test/java/org/transitclock/db/structs/AvlReportTest.java` `validateDataReturnsNullForGoodReport()`, `validateDataFlagsNullVehicleId()`, `validateDataFlagsEmptyVehicleId()`, `validateDataFlagsOutOfRangeLatitude()`, `validateDataFlagsNegativeSpeed()`, `validateDataFlagsHeadingOutOfRange()` (rows marked E); the other rows derived from `db/structs/AvlReport.java` `validateData()` with the default parameters

Given the wall clock reads epoch 1705320000000 (2024-01-15T12:00:00Z)
And the base report is vehicle `v1`, GPS time 1705320000000, (37.7749, −122.4194), speed 10.0, heading 90.0
When one field of the base report is changed as shown and the report is validated

| Changed field | Value | Result | |
|---|---|---|---|
| (none) | | no error | E |
| vehicle ID | absent | message contains `VehicleId is null` | E |
| vehicle ID | empty string | message contains `VehicleId is empty string` | E |
| latitude | 0.0 | message contains `Latitude` | E |
| speed | −5.0 | message contains `Speed` | E |
| heading | 361.0 | message contains `Heading` | E |
| latitude | 15.0 | no error (equal to the bound) | |
| latitude | 55.0 | no error | |
| latitude | 55.00001 | message contains `Latitude` | |
| longitude | −135.0 | no error | |
| longitude | −59.99999 | message contains `Longitude` | |
| speed | 31.25 | no error (31.25 < 31.3) | |
| speed | 31.5 | message contains `Speed` | |
| speed | absent | no error | |
| heading | 360.0 | no error | |
| heading | −0.5 | message contains `Heading` | |
| GPS time | 1705320060000 (now + 60 000) | no error | |
| GPS time | 1705320060001 | message contains `more than 1 minute into the future` | |
| GPS time | 1389960000000 (now − 315 360 000 000) | no error | |
| GPS time | 1389959999999 | message contains `more than 10 years old` | |
| latitude and speed | 0.0 and −5.0 | message contains both `Latitude` and `Speed` | |

Arithmetic: 10 × 365 × 86 400 000 = 315 360 000 000;
1705320000000 − 315360000000 = 1389960000000.

#### AT-AVL-008 — Heading is suppressed at low speed

- Covers: AVL-041
- Source: existing tests `transitclock/src/test/java/org/transitclock/db/structs/AvlReportTest.java` `getHeadingReturnsNaNWhenSpeedBelowMinForValidHeading()`, `getHeadingReturnsValueWhenSpeedAboveThreshold()`, `getHeadingReturnsValueWhenSpeedIsUnknown()`

Given `transitclock.avl.minSpeedForValidHeading = 1.5`

| Speed | Stored heading | Heading read |
|---|---|---|
| 1.4 | 90 | absent (NaN) |
| 6.5 | 90 | 90 |
| absent | 45 | 45 |

#### AT-AVL-009 — Unpredictable-assignment pattern matches the whole identifier

- Covers: AVL-042
- Source: derived from `db/structs/AvlReport.java` `matchesUnpredictableAssignment()`, `hasValidAssignment()`

Given `transitclock.avl.unpredictableAssignmentsRegEx = 9999|TRAIN.*`

| Assignment identifier | Assignment type | Has valid assignment |
|---|---|---|
| `9999` | `BLOCK_ID` | no |
| `99990` | `BLOCK_ID` | yes |
| `TRAINING1` | `BLOCK_ID` | no |
| `XTRAIN` | `BLOCK_ID` | yes |
| (absent) | `UNSET` | no |

And with the parameter empty, `9999` with type `BLOCK_ID` has a valid assignment.

#### AT-AVL-010 — Poll period is measured start to start

- Covers: AVL-050
- Source: derived from `avl/PollUrlAvlModule.java` `run()`: `sleep = rate × 1000 − elapsed`

Given `transitclock.avl.feedPollingRateSecs = 5`

| Fetch-and-process took (ms) | Sleep before next poll (ms) | Warning logged |
|---|---|---|
| 1200 | 3800 | no |
| 5000 | 0 | no |
| 6000 | none; poll again immediately | yes |

#### AT-AVL-011 — A failed poll does not stop the module

- Covers: AVL-050, AVL-052
- Source: derived from `avl/PollUrlAvlModule.java` `run()`

Given a polling module using the default fetch against a test server
And `transitclock.avl.feedTimeoutInMSecs = 200`
When the first request is answered after 1000 ms, the second with HTTP status 500, and the third with a valid body containing one report
Then an error with the e-mail marker is logged for the first poll
And an error without the e-mail marker is logged for the second poll
And the report from the third poll is handed off
And no report is handed off for the first two polls

#### AT-AVL-012 — Request headers and gzip decoding of the default fetch

- Covers: AVL-052
- Source: derived from `avl/PollUrlAvlModule.java` `getAndProcessData()`; Base64 of `feed_user:feed_pass` is `ZmVlZF91c2VyOmZlZWRfcGFzcw==`

Given `transitclock.avl.authenticationUser = feed_user` and `transitclock.avl.authenticationPassword = feed_pass`
When a polling module using the default fetch makes a request
Then the request carries `Authorization: Basic ZmVlZF91c2VyOmZlZWRfcGFzcw==`
And when the response has `Content-Encoding: gzip` the parser receives the decompressed body
And when only one of the two parameters is set the request carries no `Authorization` header

#### AT-AVL-013 — A VehiclePosition entity becomes an AVL report

- Covers: AVL-005, AVL-075, AVL-076, AVL-077, AVL-078, AVL-079, AVL-080
- Source: derived from `feed/gtfsRt/GtfsRtVehiclePositionsReaderBase.java` `processMessage()` and the `AvlReport` constructor it calls (which leaves the processed time unset); rounding arithmetic shown

Given a `FeedMessage` with one entity whose `vehicle` is:
`vehicle { id: "8062" label: "Bus 8062" }`,
`timestamp: 1462459509`,
`position { latitude: 38.884888 longitude: -77.021152 bearing: 102 }`,
`trip { trip_id: "868588900" route_id: "5A" }`
When the feed is converted
Then exactly one report is produced with:

| Field | Value |
|---|---|
| vehicle ID | `8062` |
| GPS time | 1462459509000 |
| latitude | 38.88489 |
| longitude | −77.02115 |
| speed | absent |
| heading | 102.0 |
| source tag | `GTFS-rt` |
| assignment | `868588900`, `TRIP_ID` |
| licence plate | `Bus 8062` |
| lead vehicle, driver, passenger count, passenger fullness | absent |
| processed time | absent |

Rounding: 38.884888 as a 32-bit float is 38.8848876953125;
× 100000 = 3888488.77; + 0.5 = 3888489.27; truncated 3888489; → 38.88489.
−77.021152 as a 32-bit float is −77.02114868164062; × 100000 = −7702114.87;
− 0.5 = −7702115.37; truncated −7702115; → −77.02115.

#### AT-AVL-014 — Timestamps in seconds and in milliseconds

- Covers: AVL-077
- Source: derived from the literal `14396727760` in `feed/gtfsRt/GtfsRtVehiclePositionsReaderBase.java` `processMessage()`

Given the wall clock reads epoch 1462459600000

| `vehicle.timestamp` | GPS time of the report (ms) |
|---|---|
| 1462459509 | 1462459509000 |
| 1462459509000 | 1462459509000 |
| 14396727759 | 14396727759000 |
| 14396727760 | 14396727760 |
| 0 | 0 |
| not present | 1462459600000 |

#### AT-AVL-015 — Vehicle ID and licence-plate field

- Covers: AVL-076, AVL-079
- Source: derived from `feed/gtfsRt/GtfsRtVehiclePositionsReaderBase.java` `getVehicleId()`, `getVehicleLabel()`, `getLicensePlate()`

| `vehicle.vehicle` | Vehicle ID | Licence plate |
|---|---|---|
| `id: "8062"` | `8062` | absent |
| `id: "8062" label: "L1"` | `8062` | `L1` |
| `label: "L1"` | `L1` | `L1` |
| `id: "8062" label: "L1" license_plate: "ABC123"` | `8062` | `ABC123` |
| `license_plate: "ABC123"` | the empty string | `ABC123` |
| descriptor absent | the empty string | absent |

The last two rows give the Java result: a report is produced and its vehicle
ID is the empty string. An implementation that adopts the SHOULD of the quirk
under AVL-076 produces no report for those two rows; that is the only
permitted difference, and such an implementation states it.

#### AT-AVL-016 — Assignment from the trip descriptor

- Covers: AVL-080
- Source: derived from `feed/gtfsRt/GtfsRtVehiclePositionsReaderBase.java` `processMessage()`

| `vehicle.trip` | Assignment identifier | Assignment type |
|---|---|---|
| absent | absent | `UNSET` |
| present, no fields set | absent | `UNSET` |
| `route_id: "5A"` | `5A` | `ROUTE_ID` |
| `trip_id: "868588900"` | `868588900` | `TRIP_ID` |
| `trip_id: "868588900" route_id: "5A"` | `868588900` | `TRIP_ID` |
| `route_id: "5A" start_date: "20160505" direction_id: 1` | `5A` | `ROUTE_ID` |

#### AT-AVL-017 — Entities that produce no report

- Covers: AVL-075, AVL-081
- Source: derived from `feed/gtfsRt/GtfsRtVehiclePositionsReaderBase.java` `processMessage()`

Given a `FeedMessage` with these four entities in order, each with its entity `id` and, where it has a `vehicle`, its `vehicle.vehicle.id` set to the name shown:

| Name | Entity | Report produced |
|---|---|---|
| `1` | has only a `trip_update`, which contains `trip { trip_id: "t" }` | no |
| `2` | `vehicle` with no `position` | no |
| `4` | `vehicle.position` with `latitude: 0 longitude: 0` | yes, at (0.0, 0.0) |
| `5` | `vehicle.position` with `latitude: 38.9 longitude: -77.0`, `is_deleted: true` on the entity | yes |

When the feed is converted
Then two reports are produced, for vehicles `4` and `5`, in that order.
And one info-level log line states that 2 AVL reports were processed from the feed (Java text: `Successfully processed 2 AVL reports from GTFS-realtime feed in <n> msec`)

(A `position` that has a latitude but no longitude is not a skipped entity; it
fails the whole message. See AT-AVL-034.)

#### AT-AVL-018 — Several feed URIs, one of them failing

- Covers: AVL-070, AVL-071, AVL-073
- Source: derived from `avl/GtfsRealtimeModule.java` `getAndProcessData()`

Given `transitclock.avl.gtfsRealtimeFeedURI = <A>,<B>,<C>?key=abc` where `<A>` serves a feed with vehicles `a1`, `a2`, `<B>` serves bytes that are not a `FeedMessage`, and `<C>` serves a feed with vehicle `c1`
When one poll runs
Then the reports handed off are `a1`, `a2`, `c1`, in that order
And an error naming `<B>` is logged
And the request to `<C>` carries the query string `key=abc` unchanged

#### AT-AVL-019 — Reading the checked-in AVL CSV fixtures

- Covers: AVL-100, AVL-101, AVL-102, AVL-103, AVL-104
- Source: fixture `transitclockIntegration/src/test/resources/avl/5A_8062.csv` (header and first data lines) and `transitclockIntegration/src/test/resources/avl/A40_3151.csv` (lines 160 and 161); epoch values derived from the local times in `America/New_York` (UTC−4 on both dates)

Given the file `5A_8062.csv`, which begins:

```
"vehicleId","time","assignmentId","assignmentType","heading","latitude","longitude"
8062,"05-05-2016 10:45:09","SE-08","BLOCK_ID",102,38.88489,-77.02115
8062,"05-05-2016 10:45:22","SE-08","BLOCK_ID",102,38.88489,-77.02115
8062,"05-05-2016 10:45:58","SE-08","BLOCK_ID",102,38.88489,-77.02115
```

When the file is read
Then 145 reports are returned, in file order, and the first three are:

| Vehicle | GPS time (ms) | Latitude | Longitude | Speed | Heading | Assignment | Source |
|---|---|---|---|---|---|---|---|
| `8062` | 1462459509000 | 38.88489 | −77.02115 | absent | 102.0 | `SE-08`, `BLOCK_ID` | `CSV` |
| `8062` | 1462459522000 | 38.88489 | −77.02115 | absent | 102.0 | `SE-08`, `BLOCK_ID` | `CSV` |
| `8062` | 1462459558000 | 38.88489 | −77.02115 | absent | 102.0 | `SE-08`, `BLOCK_ID` | `CSV` |

Given the file `A40_3151.csv`, whose header is unquoted and which contains the consecutive lines:

```
3151,04-24-2026 06:24:31,F027,BLOCK_ID,252,38.860310,-77.095749
3151,04-24-2026 06:24:34,F027,BLOCK_ID,250,38.860222,-77.096100
```

When the file is read
Then 575 reports are returned and those two lines give:

| Vehicle | GPS time (ms) | Latitude | Longitude | Heading | Assignment |
|---|---|---|---|---|---|
| `3151` | 1777026271000 | 38.86031 | −77.095749 | 252.0 | `F027`, `BLOCK_ID` |
| `3151` | 1777026274000 | 38.860222 | −77.0961 | 250.0 | `F027`, `BLOCK_ID` |

(Coordinates are not rounded to 5 places by the CSV reader.)

#### AT-AVL-020 — CSV time forms, assignment types and optional columns

- Covers: AVL-101, AVL-102, AVL-103
- Source: derived from `avl/AvlCsvRecord.java` `getAvlReport()`

Given the header `vehicleId,time,latitude,longitude,speed,heading,assignmentId,assignmentType,passengerCount`

| Data line | GPS time (ms) | Speed | Heading | Assignment | Passenger count |
|---|---|---|---|---|---|
| `v1,1462459509000,38.9,-77.0,,,,,` | 1462459509000 | absent | absent | none | absent |
| `v1,05-05-2016 10:45:09,38.9,-77.0,7.5,90,SE-08,BLOCK_ID,12` | 1462459509000 | 7.5 | 90.0 | `SE-08`, `BLOCK_ID` | 12 |
| `v1,05-05-2016 10:45:09.250,38.9,-77.0,,,5A,ROUTE_ID,` | 1462459509250 | absent | absent | `5A`, `ROUTE_ID` | absent |
| `v1, 1462459509000 ,38.9,-77.0,,,T1,TRIP_ID,` | 1462459509000 | absent | absent | `T1`, `TRIP_ID` | absent |
| `v1,1462459509000,38.9,-77.0,,,507,TRIP_SHORT_NAME,` | 1462459509000 | absent | absent | `507`, `TRIP_SHORT_NAME` | absent |
| `v1,1462459509000,38.9,-77.0,,,SE-08,block_id,` | 1462459509000 | absent | absent | `SE-08`, `UNSET` | absent |
| `v1,1462459509000,38.9,-77.0,,,SE-08,,` | 1462459509000 | absent | absent | none | absent |

#### AT-AVL-021 — Comments, blank lines, byte-order mark and bad rows

- Covers: AVL-100, AVL-104
- Source: derived from `utils/csv/CsvBaseReader.java` `parse()` and `avl/AvlCsvRecord.java` `getAvlReport()`

Given a UTF-8 file that starts with a byte-order mark and contains:

```
vehicleId,time,latitude,longitude
v1,1462459509000,38.9,-77.0
-- v2,1462459510000,38.9,-77.0

v3,not-a-time:00,38.9,-77.0
v4,1462459512000,38.9,abc
v5,1462459513000,38.9,-77.0
```

When the file is read
Then two reports are returned, for `v1` and `v5`, in that order
And one error is logged for the `v3` line and one for the `v4` line

And reading a file that does not exist returns an empty list and logs an error.

#### AT-AVL-022 — CSV writer output

- Covers: AVL-110, AVL-041
- Source: derived from `avl/AvlCsvWriter.java` `writeHeader()`, `write()`. The zone abbreviation `EDT` is what Java prints for pattern letter `z` in `America/New_York` in May.

Given a writer constructed with time zone `America/New_York`
When it writes a report for vehicle `8062`, GPS time 1462459509000, (38.88489, −77.02115), no speed, heading 102, assignment (`SE-08`, `BLOCK_ID`)
And then a report for vehicle `8063`, GPS time 1462459509000, (38.9, −77.0), speed 1.0, heading 45, no assignment
Then the file content is exactly:

```
vehicleId,time,justTime,latitude,longitude,speed,heading,assignmentId,assignmentType
8062,05-05-2016 10:45:09.000 EDT,10:45:09,38.88489,-77.02115,,102.0,SE-08,BLOCK_ID
8063,05-05-2016 10:45:09.000 EDT,10:45:09,38.90000,-77.00000,1.0,,,UNSET
```

(The second report's heading is empty because its speed, 1.0, is below
`transitclock.avl.minSpeedForValidHeading`.)

#### AT-AVL-023 — Batch CSV replay bypasses the ingestion filter and drives the system clock

- Covers: AVL-012, AVL-115, AVL-117
- Source: fixture `transitclockIntegration/src/test/resources/avl/A40_3151.csv` lines 160–161 (3 seconds apart); behavior derived from `avl/BatchCsvAvlFeedModule.java` `run()`

Given `transitclock.avl.csvAvlFeedFileName` names `A40_3151.csv`
And the system property `transitclock.core.integrationTest` is set to `true`
And the wall clock reads a time more than 60 seconds before or after the fixture's times
When the batch CSV module runs to completion
Then the handler is called 575 times, once per data line, in file order
And at each call the system time equals the GPS time of the report being handled
And the handler is called for both the report at 1777026271000 and the report at 1777026274000, although they are 3 seconds apart
And afterwards the system property `transitclock.core.csvImported` is `true` and the process is still running

#### AT-AVL-024 — Real-time pacing of the batch CSV replay

- Covers: AVL-116
- Source: derived from `avl/BatchCsvAvlFeedModule.java` `delayIfRunningInRealTime()`; GPS times from the first three data lines of `5A_8062.csv`

Given `transitclock.avl.processInRealTime = true`
And reports with GPS times 1462459509000, 1462459522000, 1462459558000, 1462459558000, 1462459550000, in that order

| Report | Sleep before processing (ms) |
|---|---|
| 1 | 0 |
| 2 | 13000 |
| 3 | 36000 |
| 4 | 0 |
| 5 | 0 (difference is −8000) |

And with `transitclock.avl.processInRealTime = false` every sleep is 0.

#### AT-AVL-025 — Database playback windows

- Covers: AVL-120, AVL-121, AVL-122, AVL-123
- Source: derived from `avl/PlaybackModule.java` `run()`, `getBatchOfAvlReportsFromDb()` (window length 5 minutes)

Given `transitclock.avl.playbackStartTime = 05-05-2016 10:45:00` and `transitclock.avl.playbackEndTime = 05-05-2016 10:52:00`
And `transitclock.avl.playbackStartDelayMinutes = 0` and `transitclock.avl.playbackVehicleId` is empty
And the wall clock reads a time later than 05-05-2016 10:55:00 local time
And the `AvlReports` table holds reports for vehicle `8062` at 10:44:59, 10:45:09, 10:50:00, 10:54:59 and 10:55:00 local time
When playback runs
Then the database is queried for exactly two windows: [1462459500000, 1462459800000) and [1462459800000, 1462460100000)
And the handler is called for the reports at 10:45:09, 10:50:00 and 10:54:59, in that order
And at each call the system time equals that report's GPS time
And each report passed to the handler has the vehicle ID, GPS time, latitude, longitude and assignment of its stored row, unchanged
And the process then exits with status 0

And with `transitclock.avl.playbackStartTime` empty, or set to a time later than the wall clock, the process exits with status −1 before any query.

#### AT-AVL-026 — Database playback pacing

- Covers: AVL-120, AVL-124
- Source: derived from `avl/PlaybackModule.java` `sleepInIncrements()` (increment 10 000 ms)

Given `transitclock.avl.playbackRealtime = true` and `transitclock.avl.playbackSkipIntervalMinutes = 120`
And reports with GPS times T, T + 13 000, T + 43 000, T + 43 000 + 7 200 000 (ms)

| Report | Gap (ms) | Total sleep (ms) | System time after each increment |
|---|---|---|---|
| 1 | — | 0 | — |
| 2 | 13 000 | 20 000 | T + 10 000, T + 20 000 |
| 3 | 30 000 | 30 000 | T + 23 000, T + 33 000, T + 43 000 |
| 4 | 7 200 000 | 0 (gap is not less than 120 minutes) | — |

And immediately before each handler call the system time equals that report's GPS time.

#### AT-AVL-027 — Replay ingestion order is deterministic

- Covers: AVL-129
- Source: derived (property test); the Java system is known not to satisfy the stronger whole-pipeline form, see the quirk under AVL-129

Given the fixture `transitclockIntegration/src/test/resources/avl/D40_5506.csv`
When it is replayed twice by the batch CSV module in two separate processes
Then both runs call the handler with the same 736 reports in the same order with the same system time at each call

#### AT-AVL-028 — JMS consumer fails cleanly when the broker is unreachable

- Covers: AVL-141, AVL-143
- Source: existing test `transitclock/src/test/java/org/transitclock/avl/AvlJmsClientModuleTest.java` `createMessageConsumerThrowsWhenBrokerUnreachable()`, `jmsServerUrlConfigKeyUsesCurrentName()`

Given `transitclock.ipc.jmsServerURL` has its default and no broker is listening
And an `AvlJmsClientModule` constructed for agency `test-agency`
When it tries to create its message consumer
Then it fails with an error whose text contains `test-agency-AVLTopic` and the configured broker URL
And the configured broker URL is present (it has a value; the test does not require it to be non-empty)

#### AT-AVL-029 — NMEA `$GPRMC` parsing

- Covers: AVL-150, AVL-151, AVL-152, AVL-153
- Source: derived from `avl/NmeaGpsLocation.java`; the three sentences are those in its `main()`; checksums and conversions computed as shown

| # | Sentence | Mode | Result |
|---|---|---|---|
| 1 | `$GPRMC,123519,A,4807.038,N,01131.000,E,022.4,084.4,230394,003.1,W*6A` | checking | position A |
| 2 | `$GPRMC,221813.000,A,3346.89942,N,8423.75712,W,8.15,265.24,030315,,*0C,TABLET` | checking | nothing (computed checksum is `22`, stated `0C`) |
| 3 | same as 2 | ignore checksum | position B |
| 4 | `$GPRMC,061605.000,A,3347.24214,N,8424.34422,W,0.01,,040315,,*0C,TABLET` | ignore checksum | position C |
| 5 | `$GPGGA,123519,4807.038,N,01131.000,E,1,08,0.9,545.4,M,46.9,M,,*47` | either | nothing (not `$GPRMC`) |
| 6 | `$GPRMC,123519,A,4807.038,N` | ignore checksum | nothing (fields missing) |

| Position | Latitude | Longitude | Speed (m/s) | Heading | Epoch time (ms) |
|---|---|---|---|---|---|
| A | 48.1173 | 11.516667 | 11.52346 | 84.4 | 764426119000 (1994-03-23T12:35:19Z) |
| B | 33.781657 | −84.395952 | 4.19269 | 265.24 | 1425421093000 (2015-03-03T22:18:13Z) |
| C | 33.787369 | −84.405737 | 0.00514 | absent | 1425449765000 (2015-03-04T06:16:05Z) |

Latitudes and longitudes are to be compared with a tolerance of 1e−6 and
speeds with 1e−5. Arithmetic for A: 48 + 7.038 / 60 = 48.1173;
11 + 31.000 / 60 = 11.516667; 22.4 × 0.51444 = 11.52346. For B:
33 + 46.89942 / 60 = 33.781657; 84 + 23.75712 / 60 = 84.395952, negated for
`W`; 8.15 × 0.51444 = 4.19269. For C: 33 + 47.24214 / 60 = 33.787369;
84 + 24.34422 / 60 = 84.405737; 0.01 × 0.51444 = 0.00514. The checksum of
sentence 1 is the exclusive-or of the characters between `$` and `*`, which is
`6A`.

#### AT-AVL-030 — TAIP `RPV` parsing

- Covers: AVL-160, AVL-161, AVL-162
- Source: derived from `avl/TaipGpsLocation.java`; the sentences are those in its `main()`

| Sentence | Latitude | Longitude | Speed (m/s) | Heading | Source code | Age code |
|---|---|---|---|---|---|---|
| `>RPV64100+4233322-0710597600017412<` | 42.33322 | −71.05976 | 0.0 | 174.0 | `1` | `2` |
| `>RPV64100+4198118-0706901200012312<` | 41.98118 | −70.69012 | 0.0 | 123.0 | `1` | `2` |
| `>RPV64101+4224070-0711295400017912<` | 42.2407 | −71.12954 | 0.0 | 179.0 | `1` | `2` |
| `>RPV64100+4233322-0710597601517412<` | 42.33322 | −71.05976 | 6.7056 | 174.0 | `1` | `2` |
| `>RPV64100+0000000-0710597600017412<` | nothing (latitude 0.0) | | | | | |
| `RPV64100+4233322-0710597600017412<` | nothing (no leading `>`) | | | | | |
| `>RPV64100+4233322-07105976<` | nothing (shorter than 35 characters) | | | | | |
| `>RLN64100+4233322-0710597600017412<` | nothing (not `RPV`) | | | | | |

(15 mph × 0.44704 = 6.7056 m/s.)

Fix time for the first sentence (64100 s = 17:48:20 into the UTC day):

| Wall clock | Fix time (ms) | Reason |
|---|---|---|
| 2016-05-05T18:00:00Z | 1462470500000 (2016-05-05T17:48:20Z) | not more than 30 minutes ahead |
| 2016-05-05T12:00:00Z | 1462384100000 (2016-05-04T17:48:20Z) | same-day value is 5 h 48 min ahead, so one day is subtracted |

#### AT-AVL-031 — NextBus vehicle element

- Covers: AVL-170, AVL-171, AVL-172, AVL-173
- Source: derived from `avl/NextBusAvlModule.java` `getUrl()`, `extractAvlData()`

Given agency ID `sf-muni`, `transitclock.avl.nextbus.agencyNameForFeed` not set, `transitclock.avl.nextbus.apiClockSkewMsecs = 0`, and the module constructed when the wall clock read 1462459560000
Then the first request URL is `http://webservices.nextbus.com/service/publicXMLFeed?command=vehicleLocations&a=sf-muni&details=true&t=1462459500000`

When the response is:

```xml
<body>
  <vehicle id="1401" lat="37.774899" lon="-122.419403" secsSinceReport="9"
           speedKmHr="36" heading="-4" block="0912" tripTag="7001" driverId=""
           passengerCount="-1"/>
  <lastTime time="1462459509000"/>
</body>
```

Then one report is produced: vehicle `1401`, GPS time 1462459500000 (1462459509000 − 9 × 1000), latitude 37.7749, longitude −122.4194, speed 10.00001 m/s (36 × 0.277778, tolerance 1e−4), heading absent, driver absent, passenger count 0, assignment (`0912`, `BLOCK_ID`), source `NextBus`
And the next request URL ends with `&t=1462459509000`

And with `transitclock.avl.nextbus.useTripShortNameForAssignment = true` the assignment is (`7001`, `TRIP_SHORT_NAME`).

And when the response is `<body><Error shouldRetry="false">Agency parameter "a=x" is not valid.</Error></body>`, no report is produced and the next request still uses the previous `t` value.

#### AT-AVL-032 — CalAmp Mini Event Report datagram

- Covers: AVL-178, AVL-179, AVL-180, AVL-181, AVL-182
- Source: derived from `avl/calAmp/OptionsHeader.java`, `MessageHeader.java`, `MiniEventReport.java`; byte values computed as shown

Given no vehicle configuration has tracker ID `0102030405`
When this 32-byte datagram (hexadecimal) is received:

```
83 05 01 02 03 04 05 01 01    options header: mobile ID 0102030405, type 1
01 0A 00 2A                   service type 1, message type 10, sequence 42
57 2B 5C 75                   time      1462459509 s
17 2D 5D 04                   latitude   388848900 → 38.88489
D2 17 81 54                   longitude −770211500 → −77.02115
00 66                         heading 102
24                            speed 36 km/h
07                            fix status: 7 satellites, no error flags
00 00 00                      communication state, inputs, event code
```

Then one report is submitted to the direct path: vehicle `0102030405`, GPS time 1462459509000, (38.88489, −77.02115), speed 10.00001 m/s (tolerance 1e−4), heading 102.0, source `CalAmp`, no assignment

And when the fix-status byte is `27` instead of `07`, no report is submitted and an error mentioning `Invalid Fix` is logged.
And when the message-type byte is `02` instead of `0A`, no report is submitted.
And when a vehicle configuration with ID `bus7` has tracker ID `0102030405`, the report's vehicle ID is `bus7`.

#### AT-AVL-033 — Octal-escape decoding

- Covers: AVL-220
- Source: derived from `feed/gtfsRt/OctalDecoder.java`; UTF-8 encodings: U+00E9 is `C3 A9` (octal 303 251), U+4E2D is `E4 B8 AD` (octal 344 270 255)

| Input text (backslashes are literal characters) | Output |
|---|---|
| `Main St` | `Main St` |
| `caf\303\251` | `café` |
| `\344\270\255 Road` | `中 Road` |
| `A\101B` | `AAB` |
| (empty) | (empty) |

#### AT-AVL-034 — A message with a missing required field yields no reports at all

- Covers: AVL-073, AVL-074
- Source: derived from `feed/gtfsRt/GtfsRtVehiclePositionsReaderBase.java` `process()` (`FeedMessage.parseFrom` rejects a message with a missing `required` field, and the `catch` logs and returns) and the `required` fields of the schema listed in AVL-074

Given a base `FeedMessage` with a `header` and two entities, `a` and `b`, each a complete VehiclePosition (`vehicle.vehicle.id` equal to the entity name, `position { latitude: 38.9 longitude: -77.0 }`)
When the base message is converted
Then two reports are produced, for vehicles `a` and `b`

When the base message is changed in exactly one of the following ways and converted

| Change | Reports produced | Java error text ends with |
|---|---|---|
| a third entity `c` is added between `a` and `b` whose `vehicle.position` has `latitude: 38.9` and no `longitude` | 0 | `Message missing required fields: entity[1].vehicle.position.longitude` |
| the `id` of entity `b` is removed | 0 | `Message missing required fields: entity[1].id` |
| the `header` is removed | 0 | `Message missing required fields: header` |
| `gtfs_realtime_version` is removed from the `header` | 0 | `Message missing required fields: header.gtfs_realtime_version` |
| a third entity `c` is added at the end that has a `trip_update` with no `trip` | 0 | `Message missing required fields: entity[2].trip_update.trip` |
| the body is replaced by zero bytes | 0 | `Message missing required fields: header` |

Then in every row no report is produced, not even for the well-formed entities `a` and `b`
And one error naming the feed URI is logged for the feed
And the module reports 0 reports processed for that URI, continues with the next URI of the list, and polls again at the normal cadence

(The field path in the error text uses zero-based entity positions. A
reimplementation need not reproduce the text, only the outcome and an error
that names the URI.)

#### AT-AVL-035 — An error while handling one report does not stop the worker

- Covers: AVL-039
- Source: derived from `avl/AvlClient.java` `run()` (one `try` around validation, filtering and the call into `AvlProcessor`; the `catch` logs with the e-mail marker and returns)

Given `transitclock.avl.numThreads = 1` and agency ID `1`
And a handler that raises a runtime error with message `boom` when called for vehicle `v1` and returns normally for any other vehicle
And the wall clock reads epoch 1462459560000
When the reports (`v1`, 1462459509000) and then (`v2`, 1462459510000), both at (38.9, −77.0), are submitted to the direct path
Then the handler is called for `v1` and then for `v2`
And one error is logged with the e-mail marker; it contains `agencyId=1`, `boom` and the `v1` report
And no error is logged for `v2`
And a third report (`v1`, 1462459520000) submitted afterwards reaches the handler (the failed report still counts as the previous accepted report for `v1`, because it was recorded before the handler was called, and 11 s ≥ 5 s)

#### AT-AVL-036 — An AVL module is started by class name; a bad name does not stop the others

- Covers: AVL-010
- Source: derived from `modules/Module.java` `start(String, String)` (reflection inside a `try` that logs `Could not run module {}` and returns false) and `start()` (one dedicated thread per module)

Given the module list `org.transitclock.avl.NoSuchAvlModule;org.transitclock.avl.GtfsRealtimeModule` and agency ID `1`
When the modules are started in list order
Then an error containing `Could not run module org.transitclock.avl.NoSuchAvlModule` is logged
And `org.transitclock.avl.GtfsRealtimeModule` is constructed with agency ID `1` and its polling loop (AVL-050) runs on its own thread, whose name begins with `GtfsRealtimeModule`
And the process keeps running

#### AT-AVL-037 — The hand-off path is chosen per report and keeps the source order

- Covers: AVL-011, AVL-051
- Source: derived from `avl/AvlModule.java` `processAvlReport()`, `processAvlReports()` and `avl/PollUrlAvlModule.java` `run()`, `getAndProcessData()` (the two info-level log statements)

Given `transitclock.avl.shouldUseJms = false`
And a polling module of class `M` for agency ID `1` that uses the default fetch, whose URL is `http://feed.example/positions` and whose parser returns reports for vehicles `a`, `b`, `c` in that order
When the module starts and one poll completes
Then an info-level line containing the class name of `M` and `agencyId=1` is logged once, before the first fetch (Java text: `Started module <class name> for agencyId=1`)
And an info-level line containing `http://feed.example/positions` is logged for the fetch (Java text: `Getting data from feed using url=http://feed.example/positions`)
And the three reports are submitted to the direct path (AVL-022) in the order `a`, `b`, `c`
And nothing is published to a message broker

#### AT-AVL-038 — A feed can be read from a `file:` URI

- Covers: AVL-072
- Source: derived from `feed/gtfsRt/GtfsRtVehiclePositionsReaderBase.java` `process()` (`new URI(urlString).toURL().openStream()`, size limit 200 000 000)

Given a local file `/tmp/vp.pb` whose content is the serialized `FeedMessage` of AT-AVL-013
And `transitclock.avl.gtfsRealtimeFeedURI = file:///tmp/vp.pb`
When one poll runs
Then exactly one report is handed off and it equals the report of AT-AVL-013

And a valid `FeedMessage` whose serialized size is 70 000 000 bytes (more than the 64 MiB default limit of older versions of the protocol-buffer library, less than 200 000 000) is converted without a size error.

#### AT-AVL-039 — The trace harness replays a CSV file through the batch module

- Covers: AVL-128
- Source: derived from `transitclockIntegration/src/main/java/org/transitclock/playback/PlaybackModule.java` `runTrace()`, `setupGtfs()`, `rewriteCalendarWithFutureEndDates()`; fixture `transitclockIntegration/src/test/resources/avl/5A_8062.csv` (145 data lines, AT-AVL-019)
- Fixture: WMATA 5A (see `15-end-to-end-acceptance.md`, "Fixtures")

Given the GTFS directory `transitclockIntegration/src/test/resources/gtfs/5A` and the AVL file `transitclockIntegration/src/test/resources/avl/5A_8062.csv`
And a post-processing callback that records each report it is given together with the system time at that moment
When `runTrace` is called with that directory, that file, `addPredictionAccuracy` false and the callback
Then `runTrace` returns and the process is still running
And the callback was called 145 times, once per data line, in file order, the first three calls being for GPS times 1462459509000, 1462459522000 and 1462459558000
And at each call the system time equalled the GPS time of the report
And the system property `transitclock.core.csvImported` is `true`
And the agency ID in effect is `1`
And the imported calendar rows all have the end date 2050-01-01, while the files in the source GTFS directory are unchanged

## 7. Open questions

Everything tagged Unverified, plus behavior that could not be settled by
reading the code.

1. **Unverified — does the JMS path work at all?** `ipc/jms/JMSWrapper.java`
   bootstraps through a JNDI naming context factory
   (`org.jnp.interfaces.NamingContextFactory`) and a `jnp://` URL, both from
   the HornetQ era, while the dependency is now the Artemis client. The only
   tests assert that connecting fails cleanly. Whether any deployment still
   sets `transitclock.avl.shouldUseJms=true` should be checked before the path
   is dropped (AVL-140 to AVL-143).
2. **Unverified — cause of replay non-determinism.** See the quirk under
   AVL-129. The ingestion code is single-threaded and ordered, so the cause is
   downstream; it has not been identified.
3. **Unverified — zone abbreviations.** AT-AVL-022 expects `EDT` for pattern
   letter `z`. Java takes abbreviations from its own locale data; a Go
   implementation using the system zone database prints the same for
   `America/New_York` but may differ for zones where Java uses a different
   short name (or `GMT+hh:mm`). Decide in `03-utilities.md` whether the
   writer's `time` column must match Java byte for byte.
4. **Unverified — exact text of `Time.parse` fall-through.** AVL-102 lists the
   patterns in order, but Java's lenient, prefix-matching parser accepts many
   strings a strict parser rejects (for example `05-05-2016 10:45:09.250`
   matches the second pattern, and trailing text is ignored). The exact
   acceptance set is left to `03-utilities.md`.
5. **Unverified — NextBus public feed availability.** The default URL in
   AVL-170 is a vendor endpoint that may no longer be served; the tier
   (Extended) assumes agencies still expose the same XML at another base URL.
6. **Decision needed — GTFS-realtime fetch options.** The Java fetch has no
   time-out and no authentication (quirk under AVL-073) although the example
   configuration documents both. The specification recommends adding a
   time-out and permits Basic authentication; the project owner should confirm
   that this deliberate difference is wanted, and whether an API-key header
   parameter should be added at the same time.
7. **Decision needed — empty vehicle IDs.** The specification recommends
   skipping GTFS-realtime entities with no usable vehicle ID instead of
   emitting a report with an empty ID (quirk under AVL-076). On the live path
   the only visible change is one fewer error log line per entity per poll.

