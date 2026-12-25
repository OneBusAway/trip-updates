# Recorded reference values

This directory holds values printed by the Java system, used by the acceptance
tests AT-E2E-150 to AT-E2E-159 in
[`../15-end-to-end-acceptance.md`](../15-end-to-end-acceptance.md), subsection
6.19.

| File | What it is |
|---|---|
| `wmata-5a-golden.txt` | The raw output: the imported configuration of the WMATA 5A fixture, the state after each report of seven scripted vehicle scenarios, and the arrival, departure and vehicle-event rows written to the database. |
| `GoldenRecorderTest.java` | The JUnit test that printed it. It is kept here, outside every Maven source root, so that it is not part of any test suite. |

## Provenance

- Commit `2eaef5aa`, recorded on 2026-12-24 with OpenJDK 21.0.10.
- Host default time zone: `America/Los_Angeles`.
- Recorded twice that day. Each time the recorder was run three times in
  separate JVMs and the three outputs were byte-identical. The second
  recording, which is the file checked in, differs from the first only in how
  the input coordinates are printed (exactly, where the first rounded them to
  six decimals) and in the names of two labels (`endOfPathLoc` and
  `stopHistoryCacheEntries`). Every recorded value is the same in both.

## How the scenarios were run

- The recorder boots the pipeline-test harness once (subsection 3.2 of
  section 15): the WMATA 5A fixture imported with a maximum distance between
  stops of 1000 m, an in-memory database, and the pipeline-test configuration.
- All seven scenarios run in that one engine, in this order: `golden-E0`,
  `golden-A`, `golden-B`, `golden-C`, `golden-D`, `golden-E`, `golden-F`.
  Nothing is reset between them. They share block `SE-08`, so the state a
  scenario starts from includes which earlier vehicle still holds the block.
- Before each report the engine clock is set to the report's time. The clock
  therefore moves backwards at the start of most scenarios.
- Every report has no speed and no heading (NaN), source label `test`, and
  the assignment named on its `## SEQUENCE` line.
- Report positions are taken from the imported trip `868588900`, not from
  `stops.txt`:
  - "At a stop" is the last vertex of that stop's stop path, printed as
    `endOfPathLoc` in the `CONFIG` part. For stops 13056, 14078, 15241 and
    17201 it equals the `stops.txt` position. For stop 14253 it is
    (38.953651, -77.447189), the first point of the shape, 27.44 m from the
    `stops.txt` position (38.953562, -77.447485).
  - (38.95364, -77.444283) is the second vertex of stop path 1.
  - (38.92692205, -77.24288485) is 45 % of the way from the end of stop path 1
    to the end of stop path 2, and (38.8906925, -77.04742949999999) is 50 % of
    the way from the end of stop path 2 to the end of stop path 3. Both were
    computed as `a + (b − a) × f`, separately for latitude and longitude, in
    64-bit arithmetic.
  - (39.05, -77.4) in `golden-D` is a literal, about 10 to 11 km from the route.

## File format

The file is plain text, one fact per line, as `key=value` pairs separated by
spaces. Lines that start with `##` open a part (`CONFIG`, one `SEQUENCE` per
scenario vehicle, `DATABASE`); lines that start with `###` open a step of a
scenario. Indented lines belong to the line above them. Times are epoch
milliseconds, distances are metres, and schedule times are seconds after
midnight. `null` means the Java value was null.

Numbers. Distances and lengths are rounded to three decimals. Latitudes and
longitudes are printed exactly: each is the shortest decimal that converts
back to the same 64-bit value, so a test can parse the text and send the
number the recorder sent. Do not round them. Rounding the two interpolated
positions to six decimals moves distances by more than the 0.01 m that
E2E-045 allows.

### The `CONFIG` part

| Line | Meaning |
|---|---|
| `route`, `tripPattern` | Every route of the imported configuration and its trip patterns. `length` is the sum of the lengths of the pattern's stop paths after the first. |
| `blocks total=` | Number of blocks in the configuration snapshot, over all service IDs. |
| `trip`, `block`, `blockTrip` | Trip `868588900`, its block for its service ID, and that block's trips in order. |
| `stopPath` | One line per stop path of the trip. `stopId` is the stop at the end of the path. `schedArr` and `schedDep` are the trip's schedule times at that stop. |
| `travelTimes` | The travel times of that stop path: the length of one travel-time segment, the number of segments, the first segment's time, the sum of all segment times, and the stop (dwell) time. `howSet=SCHED` means they were derived from the schedule at import. |
| `endOfPathLoc` | The last vertex of the stop path. This is the position the engine uses for the stop when it matches a vehicle. It is not read from `stops.txt` and can differ from it (stop 14253 above). |
| `stopPathVertices` | All vertices of the stop path, in order, as (latitude,longitude). The last one equals `endOfPathLoc`. |

### The `SEQUENCE` parts

Each `### STEP` line gives the report that was sent: vehicle and step number,
time, latitude and longitude. The lines under it are the engine's state, read
from memory immediately after the report was processed.

| Line | Meaning |
|---|---|
| `predictable=` … `block=` | Fields of the vehicle's state. `layover` and `waitStop` are the state's own flags. `block` is the block the state holds; it can stay set after the vehicle becomes unpredictable (`golden-B` step 4). |
| `match` | The vehicle's current match. `distAlongSegment` and `distAlongStopPath` are measured from the start of the segment and from the start of the stop path. `atStop` is the stop the match is at, or `null`. `temporalDiffMs` is the temporal difference stored on the match. The whole line is `match=null` when the vehicle has no match. |
| `realTimeSchedAdhMs=N (text)` | The vehicle's real-time schedule adherence in milliseconds, positive when early. The text in parentheses is the same value as the Java object prints it, for example `0.0 sec (ontime)` or `-3.6 min (late)`; it adds no information. `null (null)` means the vehicle has none. |
| `predictions count=`, `pred` | The prediction list held on the vehicle's state, printed in the order Java returned it. That order is not significant (PRED-036): compare the list as a set. `arrival=false` is a departure prediction. `delay` is in seconds, positive when late. The list is not cleared when the vehicle becomes unpredictable and is not replaced by a report that generates no predictions, so it can be older than the step: compare `avlTime` with the step's time. |
| `stopHistoryCacheEntries count=`, `ad` | See below. |

`stopHistoryCacheEntries`. After each report the recorder reads the stop
arrival/departure history cache (section 08, stop history) for each of the
five stops of the trip, for the day of the report. It keeps the entries of the
scenario's own vehicle and prints them sorted by time, then stop path index,
then arrival before departure. The list is cumulative: it holds every arrival
and departure the engine has generated for the vehicle so far, not only those
of the current step. It is read from memory, so it does not wait for the
database writer.

An `ad` line has only four fields: stop, stop path index, arrival flag and
time. An entry read from this cache (Java `IpcArrivalDeparture`) also carries
the vehicle, trip, block and direction, which are the same on every line of a
scenario, and nothing else that can be used:

- The AVL time, the schedule adherence, the route ID and the service ID are
  null. They are marked transient in the Java class, and the cache's
  serializer does not write transient fields.
- The GTFS stop sequence, the trip index, the stop path length and the route
  short name are never filled in when the entry is created from an arrival or
  departure. They read 0, 0, 0.0 and null.

The complete records, with those fields, are the `dbAD` lines of the
`DATABASE` part.

### The `DATABASE` part

Printed once, after all scenarios: the recorder waits until the expected
numbers of rows have been written (up to 60 seconds) and then four seconds
more.

| Line | Meaning |
|---|---|
| `event` | Vehicle-event rows of the scenario vehicles, ordered by vehicle, time and event type. `desc` runs to the end of the line and contains spaces. |
| `dbAD` | Arrival and departure rows of the scenario vehicles, ordered by vehicle, time and stop path index. `schedTime` and `schedAdhMs` are `null` where the row has no scheduled time. `stopPathLength` is stored as a 32-bit float, so it can differ from the `CONFIG` value in the third decimal. |

Rows are ordered by vehicle ID, so the vehicles appear as `golden-A` to
`golden-D`, then `golden-E0`, then `golden-F`. That is not the order they ran
in.

One event description, "Left terminal late", ends with a scheduled departure
time that Java formats in the host's default time zone (`08:55:00 PDT` in
this file). It should not be compared literally; subsection 6.19 explains
why. The "Not leaving terminal" description ends with a time of day computed
from seconds after midnight (`11:55:00`) and is the same on every host.

## Recording again

The recorder uses the pipeline-test harness, so it has to be compiled inside
that module.

```bash
cp docs/spec/golden/GoldenRecorderTest.java \
   transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/

mvn -q -pl transitclockPipelineTests -am -P include-pipeline-tests test \
    -Dtest=GoldenRecorderTest -Dsurefire.failIfNoSpecifiedTests=false \
    -Dgolden.out="$PWD/docs/spec/golden/wmata-5a-golden.txt"

rm transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/GoldenRecorderTest.java
```

`-am` is needed: without it Maven compiles the module against the Core JAR in
the local repository instead of the one in the working tree.

The recorder sets the JVM's default time zone to `America/Los_Angeles` and its
locale to US English, because some recorded text depends on them. The output is
therefore the same on every host.

If the output changes, the Java behavior changed. Regenerate subsection 6.19
from the new file and say in the commit which values moved and why. If the
recorder fails with "Missing database rows", either the database writer did not
finish in time or the Java system now writes fewer rows.

## Adding scenarios

Each scenario is one call to `run(vehicleId, steps)` in `recordSequence()`.
Scenarios run in order in one engine instance and share block `SE-08`, so
adding one in the middle changes which vehicle holds the block for the
scenarios after it. Add new scenarios at the end, and
raise `EXPECTED_EVENTS` and `EXPECTED_ARRIVALS_DEPARTURES` by the rows they add.
