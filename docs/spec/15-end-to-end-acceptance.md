# 15 — End-to-end acceptance suite

> **Tie-breaker.** Where this section and the Java code disagree, the Java code
> decides, except where the section states a departure on purpose. See
> [00-conventions.md](00-conventions.md#the-tie-breaker-the-java-decides).

## 1. Scope

This section is the system-level acceptance suite for a reimplementation of
TransitClock. The other sections specify one subsystem each and carry
unit-level acceptance tests. This section specifies:

- the checked-in data files (the *fixtures*) that the system-level tests use,
  precisely enough that the Go project can copy them and reuse them unchanged;
- what a Go test harness must provide so that the scenarios can run;
- every system-level test that exists in the Java repository, transcribed as a
  language-neutral scenario (`AT-E2E-nnn`);
- one golden-path scenario that spans the whole product, from an empty
  database to a GTFS-realtime feed;
- exact values recorded from the running Java system for scripted reports on
  one trip (subsection 6.19 and the directory [`golden/`](golden/README.md));
- a plan for validating the Go implementation against the running Java system
  where this specification has no exact expected values;
- a coverage matrix that shows which behaviour areas have a system-level
  scenario and which do not.

This section owns no production behaviour. Every behavioural rule it relies on
is specified in another section, and is cross-referenced by file name and
topic.

It was derived from:

| Source | What it is |
|---|---|
| `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/**` | The *pipeline tests*: 16 JUnit test classes (78 test methods) and two support classes that boot a real processing engine against an in-memory database and inject vehicle-location reports one at a time. |
| `transitclockPipelineTests/src/test/resources/**` | The configuration the pipeline tests run with. |
| `transitclockIntegration/src/main/java/org/transitclock/playback/PlaybackModule.java` | The *trace replayer*: imports a GTFS directory and replays a CSV file of vehicle-location reports through the engine. |
| `transitclockIntegration/src/test/java/org/transitclock/integration_tests/**` | The *integration tests*: 4 JUnit classes (one test method each; one is disabled) that replay a whole recorded trace. |
| `transitclockIntegration/src/test/resources/**`, `transitclockIntegration/src/main/resources/**` | GTFS fixtures, recorded traces, and replay configuration. |
| `docs/integration-tests.md`, `tools/wmata_capture/**` | How the fixtures were captured, subsetted and promoted. |
| `transitclock/src/test/java/org/transitclock/testutil/TransitFixtures.java` | Builders for small synthetic schedule objects used by unit tests. |
| `.github/workflows/ci.yml`, root `pom.xml` profiles | Which suites run, and when. |
| `docs/spec/golden/GoldenRecorderTest.java`, `docs/spec/golden/wmata-5a-golden.txt` | The recorder written for this specification and its output, the source of subsection 6.19. Not part of the Java test suites. |

Deliberately left to other sections: the rules for importing GTFS
(`04-gtfs-import.md`), for matching a vehicle to its schedule
(`06-matching.md`), for generating arrivals, departures and predictions
(`07-arrivals-departures-headways-holding.md`, `08-prediction-generation.md`),
the REST API (`11-rest-api.md`) and the GTFS-realtime feeds
(`12-realtime-feeds-and-commands.md`).

## 2. Concepts

- **AVL report** — one Automatic Vehicle Location report: a vehicle ID, an
  epoch-millisecond timestamp, a latitude and longitude, optionally a speed and
  heading, and optionally an *assignment*.
- **Assignment** — the identifier that tells the system what the vehicle is
  supposed to be doing, with a type that says how to interpret it: `BLOCK_ID`,
  `TRIP_ID`, `TRIP_SHORT_NAME`, `ROUTE_ID`, `BLOCK_FOR_SCHED_BASED_PREDS`,
  `PREVIOUS`, or `UNSET` for none. See `05-avl-ingestion.md`.
- **Block** — the sequence of trips one vehicle operates in one day. In
  TransitClock a block is identified by the pair (GTFS `block_id`, GTFS
  `service_id`), so the same `block_id` is a different block on a weekday and
  on a Saturday.
- **Stop path** — the piece of a trip that ends at one stop: the geometry from
  the previous stop to this stop. A trip with *n* stops has *n* stop paths,
  numbered from 0. The *stop path index* is that number. Stop path 0 ends at
  the first stop of the trip.
- **Match** — the result of placing a vehicle on its block: a trip, a stop
  path index, a distance along that stop path, and whether the vehicle is at a
  stop. A *spatial match* is a candidate position on the geometry; the
  *temporal match* is the candidate chosen by comparing against the schedule.
- **Predictable** — a vehicle is predictable when it has a match. Only a
  predictable vehicle has predictions.
- **Schedule adherence** — how far the vehicle is from its schedule, in
  milliseconds. Positive means ahead of schedule (early); negative means
  behind schedule (late).
- **Arrival / departure** — a record that a vehicle arrived at, or departed
  from, a stop at a given time. Generated when successive matches show that a
  stop was passed.
- **Prediction** — a predicted arrival or departure time of a vehicle at a
  future stop.
- **Engine** — the long-running process that turns AVL reports into matches,
  arrivals/departures and predictions. In Java this is the class `Core`, a
  process-wide singleton.
- **Harness** — test-only code that boots an engine with a fixture and gives
  tests control over its clock and inputs. In Java this is the JUnit rule
  `CoreHarness`.
- **Engine clock** — the engine's notion of "now". In production it is the
  system clock. In tests and in trace replay it is a settable value that does
  not advance on its own.
- **Async writer** — the component that writes generated records to the
  database from a queue on background threads. In Java this is `DataDbLogger`.
  Rows appear in the database some time after the engine produced them.
- **Trace** — a CSV file of AVL reports recorded from one real vehicle.
- **Config revision** — the integer version under which one import of GTFS
  data is stored. The *active* revision is the one the engine loads. See
  `01-domain-model-and-schema.md`.
- **Service day** — the calendar day, in the agency's time zone, that a
  timestamp belongs to for the purpose of deciding which `service_id`s are
  running.

All local times in this section are in `America/New_York`. The fixture dates
fall in Eastern Daylight Time, which is UTC−4.

## 3. Requirements

### 3.1 Fixtures

The repository contains four GTFS fixtures and four traces. All of them are
subsets of data published by the Washington Metropolitan Area Transit
Authority (WMATA).

**[E2E-001]** (Core) The Go project MUST contain the fixture files listed in
the table below, copied byte for byte from this repository. The suggested
location is `testdata/gtfs/<name>/` and `testdata/avl/<name>.csv`. A test MUST
NOT edit a checked-in fixture file; any rewriting a test needs is done on a
temporary copy (E2E-011).
*Source: `transitclockIntegration/src/test/resources/gtfs/**`,
`transitclockIntegration/src/test/resources/avl/**`.*

| Fixture | Source path (relative to `transitclockIntegration/`) | Suggested Go path | Used by |
|---|---|---|---|
| WMATA 5A GTFS | `src/test/resources/gtfs/5A/` | `testdata/gtfs/5A/` | Every pipeline test; two integration tests |
| WMATA A40 GTFS | `src/test/resources/gtfs/A40/` | `testdata/gtfs/A40/` | `RecoverFromDetourTest` |
| WMATA D40 GTFS | `src/test/resources/gtfs/D40/` | `testdata/gtfs/D40/` | `PredictionAccuracyIntegrationTest` (ignored) |
| WMATA D20 GTFS | `src/test/resources/gtfs/D20/` | `testdata/gtfs/D20/` | Nothing yet (spare) |
| Trace 5A / vehicle 8062 | `src/test/resources/avl/5A_8062.csv` | `testdata/avl/5A_8062.csv` | `GenerateEffectiveScheduleDifferenceTest`, `EffectiveScheduleDifferenceDuringLayoverTest` |
| Trace A40 / vehicle 3151 | `src/test/resources/avl/A40_3151.csv` | `testdata/avl/A40_3151.csv` | `RecoverFromDetourTest` |
| Trace D40 / vehicle 5506 | `src/test/resources/avl/D40_5506.csv` | `testdata/avl/D40_5506.csv` | `PredictionAccuracyIntegrationTest` (ignored) |
| Trace D20 / vehicle 7198 | `src/test/resources/avl/D20_7198.csv` | `testdata/avl/D20_7198.csv` | Nothing yet (spare) |

File sizes and the first 16 hexadecimal digits of each file's SHA-256 digest,
so that a verbatim copy can be checked:

| File | Bytes | SHA-256 (first 16 hex digits) |
|---|---|---|
| `gtfs/5A/agency.txt` | 136 | `c198fb4f328b85a5` |
| `gtfs/5A/calendar.txt` | 332 | `90974b1eadb90cbf` |
| `gtfs/5A/calendar_dates.txt` | 85432 | `cf52b493ff323eb6` |
| `gtfs/5A/routes.txt` | 126 | `5a50b0a02b032c22` |
| `gtfs/5A/shapes.txt` | 257458 | `77814eb709339af3` |
| `gtfs/5A/stop_times.txt` | 82492 | `5e24ac8aa66892ab` |
| `gtfs/5A/stops.txt` | 484 | `943e1ca602f6d417` |
| `gtfs/5A/trips.txt` | 21217 | `696c2e38a3e7cf3a` |
| `gtfs/A40/agency.txt` (identical in D20, D40) | 212 | `879193224cbabb57` |
| `gtfs/A40/calendar.txt` (identical in D20, D40) | 370 | `3f543f286465cf2d` |
| `gtfs/A40/calendar_dates.txt` (identical in D20, D40) | 679 | `21927f2e86cfaece` |
| `gtfs/A40/feed_info.txt` (identical in D20, D40) | 245 | `1aadb32fa5a9b4e0` |
| `gtfs/A40/routes.txt` | 174 | `060f6ddc790d8c25` |
| `gtfs/A40/shapes.txt` | 147502 | `16023504f9071c1e` |
| `gtfs/A40/stop_times.txt` | 2230768 | `402b1274fa258ed3` |
| `gtfs/A40/stops.txt` | 4407 | `f3aee645dd67cb7b` |
| `gtfs/A40/trips.txt` | 88159 | `9b13acb426fb363a` |
| `gtfs/D20/routes.txt` | 148 | `ded676935d5af390` |
| `gtfs/D20/shapes.txt` | 126864 | `fd3140549b45913e` |
| `gtfs/D20/stop_times.txt` | 1855385 | `440b3e431bcedaa4` |
| `gtfs/D20/stops.txt` | 3147 | `b45602175ecd632f` |
| `gtfs/D20/trips.txt` | 93211 | `391223f78c7758b5` |
| `gtfs/D40/routes.txt` | 159 | `5816538c9237cf6c` |
| `gtfs/D40/shapes.txt` | 165028 | `0b002136b2f9d1e4` |
| `gtfs/D40/stop_times.txt` | 3530770 | `ff7f74559446a397` |
| `gtfs/D40/stops.txt` | 6632 | `495522beca0cdaba` |
| `gtfs/D40/trips.txt` | 81971 | `e04f06522325c3d3` |
| `avl/5A_8062.csv` | 10016 | `ae358ab1b60c560d` |
| `avl/A40_3151.csv` | 36819 | `3e3a45efa75cf02e` |
| `avl/D20_7198.csv` | 53933 | `731891f3c7adfa57` |
| `avl/D40_5506.csv` | 47134 | `952c418f1b2ecc28` |

Files that exist in the repository but are **not** part of the fixture set:

- `transitclockIntegration/src/main/resources/wmata_gtfs/5A/` is a second copy
  of the 5A GTFS. It differs from the test copy only in `calendar.txt`, where
  every `end_date` is `20160618` instead of `20180618`. No test reads it. The
  trace replayer's command-line entry point (`PlaybackModule.main`) does not
  read it either when run without arguments: its default GTFS directory is the
  parent, `src/main/resources/wmata_gtfs`, whose only entry is the
  subdirectory `5A`, and staging skips entries that are not regular files; its
  default trace is `src/main/resources/avl/03142016_SE-04.csv`, which is not
  in the repository. `main` is usable only with both paths given as
  arguments.
- `transitclockIntegration/src/main/resources/avl/AvlReports_4-22-16_8087.csv`
  (184 data rows, vehicle `8087`, block `SE-18`) writes its `time` column as
  `2016-04-21 18:30:05`. That is not the `MM-dd-yyyy HH:mm:ss` layout the
  trace reader expects (E2E-005). No test reads it.
- `transitclockIntegration/src/test/resources/database/transitime_test.zip`
  (45.9 MB) is a 2015 HSQL database dump. Nothing in the integration or
  pipeline modules reads it.
- `transitclockIntegration/src/test/resources/pred/` is named by
  `PredictionAccuracyIntegrationTest` but does not exist in the repository
  (see AT-E2E-133).

#### 3.1.1 The WMATA 5A GTFS fixture

Eight files, all with LF line endings, 447 677 bytes in total. It is one bus
route, Washington DC to Dulles Airport, from a feed published in June 2016.

`agency.txt` (1 agency):

```
agency_id,agency_name,agency_url,agency_timezone,agency_lang,agency_phone
1,WMATA,http://www.wmata.com,America/New_York,EN,202.962.2589
```

`routes.txt` (1 route; route ID and route short name are both `5A`):

```
agency_id,route_id,route_short_name,route_long_name,route_type,route_color,route_text_color
1,5A,5A,DC-DULLES,3,010101,000000
```

`stops.txt` (7 stops):

```
stop_id,stop_name,stop_lat,stop_lon,stop_code
13056,HERNDON-MONROE PK & RD + BUS BAY A,38.951704,-77.383009,5001925
13060,AVIATION DR + AUTOPILOT DR,38.958289,-77.449456,5001927
14078,N MOORE ST + 19TH ST,38.896633,-77.071622,6000818
14253,DULLES AIRPORT MAIN TERMINAL + ARRIVALS/DOOR,38.953562,-77.447485,5002017
15241,D ST + 9TH ST TUNNEL ENTR,38.884752,-77.023237,1003424
17201,D ST SW + 7TH ST SW,38.884763,-77.021489,1003665
4632,E ST SW + 7TH ST SW,38.883351,-77.021577,1003666
```

`calendar.txt` (7 services):

```
service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,end_date
13,0,0,0,0,0,0,0,20160327,20180618
14,0,0,0,0,0,0,0,20160327,20180618
15,0,0,0,0,0,0,0,20160327,20180618
16,0,0,0,0,0,0,0,20160327,20180618
21,0,0,0,0,0,1,0,20160327,20180618
22,0,0,0,0,0,0,1,20160327,20180618
8,1,1,1,1,1,0,0,20160327,20180618
```

Service `8` is the ordinary Monday-to-Friday service. Services `13`, `14`,
`15` and `16` run on no weekday by `calendar.txt` and are switched on for
individual dates by `calendar_dates.txt`.

`calendar_dates.txt` (6 326 data rows; columns `service_id,date,exception_type`):

| service_id | exception_type | Rows | First date | Last date |
|---|---|---|---|---|
| 13 | 1 (added) | 1 889 | 20030602 | 20160616 |
| 14 | 1 (added) | 433 | 20040102 | 20160610 |
| 15 | 1 (added) | 654 | 20040101 | 20160523 |
| 16 | 1 (added) | 186 | 20041231 | 20160617 |
| 22 | 1 (added) | 1 | 20160530 | 20160530 |
| 8 | 2 (removed) | 3 163 | 20030602 | 20160617 |

There is no row for `20160620`. The file contains both `13,20160505,1` and
`8,20160505,2`: as published, Thursday 2016-05-05 runs service `13` and not
service `8`. Whether those rows take effect in a test depends on the import
clock; see E2E-013.

`trips.txt` (372 trips; columns
`route_id,trip_id,service_id,trip_headsign,direction_id,block_id,shape_id`).
There is no `trip_short_name` column, so the trip short name of every trip is
its `trip_id` (`04-gtfs-import.md`, trips). There are 186 trips in direction
`0` (shape `5A:01`, headsign `EAST to L'ENFANT PLAZA STATION`) and 186 in
direction `1` (shape `5A:02`, headsign `WEST to DULLES AIRPORT`). Trips per
service: 60 each for services `8`, `13`, `14`, `15`, `16`; 36 each for `21`
and `22`. There are 32 distinct `block_id` values: `FE-01` to `FE-11` and
`SE-01` to `SE-21`.

The rows for `block_id` `SE-08`:

```
5A,868588900,8,EAST to L'ENFANT PLAZA STATION,0,SE-08,5A:01
5A,868588910,16,EAST to L'ENFANT PLAZA STATION,0,SE-08,5A:01
5A,868588920,13,EAST to L'ENFANT PLAZA STATION,0,SE-08,5A:01
5A,868588930,14,EAST to L'ENFANT PLAZA STATION,0,SE-08,5A:01
5A,868588940,15,EAST to L'ENFANT PLAZA STATION,0,SE-08,5A:01
5A,868590100,8,WEST to DULLES AIRPORT,1,SE-08,5A:02
5A,868590110,16,WEST to DULLES AIRPORT,1,SE-08,5A:02
5A,868590120,13,WEST to DULLES AIRPORT,1,SE-08,5A:02
5A,868590130,14,WEST to DULLES AIRPORT,1,SE-08,5A:02
5A,868590140,15,WEST to DULLES AIRPORT,1,SE-08,5A:02
5A,868593800,21,EAST to L'ENFANT PLAZA STATION,0,SE-08,5A:01
5A,868595000,21,WEST to DULLES AIRPORT,1,SE-08,5A:02
```

So block `SE-08` on service `8` consists of exactly two trips: westbound
`868590100` and then eastbound `868588900`.

`stop_times.txt` (2 046 data rows; columns
`trip_id,stop_id,arrival_time,departure_time,timepoint,stop_sequence,pickup_type,drop_off_type`).
Every eastbound trip visits the same 5 stops with `stop_sequence` values
1, 4, 6, 9, 11. Every westbound trip visits the same 6 stops with
`stop_sequence` values 1, 3, 5, 10, 13, 15. The sequence numbers are not
consecutive. The two trips of block `SE-08`, service `8`:

```
868590100,17201,10:45:16,10:45:16,0,1,,
868590100,4632,10:46:04,10:46:04,0,3,,
868590100,14078,11:03:09,11:03:09,0,5,,
868590100,13056,11:37:16,11:37:16,0,10,,
868590100,13060,11:45:43,11:45:43,0,13,,
868590100,14253,11:47:16,11:47:16,0,15,,
868588900,14253,11:55:00,11:55:00,0,1,,
868588900,13056,12:03:00,12:03:00,0,4,,
868588900,14078,12:29:57,12:29:57,0,6,,
868588900,15241,12:42:50,12:42:50,0,9,,
868588900,17201,12:43:00,12:43:00,0,11,,
```

The pipeline tests use trip `868588900`. The values they rely on:

| Stop | `stop_sequence` | Name | Latitude, longitude | Scheduled time | Epoch ms on 2016-06-20 |
|---|---|---|---|---|---|
| `14253` | 1 | Dulles Airport Main Terminal | 38.953562, −77.447485 | 11:55:00 | 1466438100000 |
| `13056` | 4 | Herndon-Monroe Park & Ride | 38.951704, −77.383009 | 12:03:00 | 1466438580000 |
| `14078` | 6 | N Moore St + 19th St | 38.896633, −77.071622 | 12:29:57 | 1466440197000 |
| `15241` | 9 | D St + 9th St tunnel entrance | 38.884752, −77.023237 | 12:42:50 | not used by tests |
| `17201` | 11 | D St SW + 7th St SW | 38.884763, −77.021489 | 12:43:00 | not used by tests |

Monday 2016-06-20 is the service day the pipeline tests use. On that day
service `8` runs by `calendar.txt` and `calendar_dates.txt` has no exception.
The preceding trip of the block, `868590100`, is scheduled to arrive at stop
`14253` at 11:47:16, so a vehicle standing at stop `14253` between 11:47 and
11:55 is on the layover between the two trips of the block.

`shapes.txt` (7 795 data rows; columns
`shape_id,shape_pt_sequence,shape_pt_lat,shape_pt_lon`). Shape `5A:01` has
3 742 points with `shape_pt_sequence` from 20001 to 70017, starting at
`5A:01,20001,38.953651,-77.447189`. Shape `5A:02` has 4 053 points with
`shape_pt_sequence` from 20001 to 110109, starting at
`5A:02,20001,38.884842,-77.021149` and ending at
`5A:02,110109,38.953503,-77.447548`.

#### 3.1.2 The A40, D20 and D40 GTFS fixtures

These three were cut from the WMATA feed with `feed_version` `S1000249`
(`feed_start_date` 20260315, `feed_end_date` 20260613) by the tooling in
`tools/wmata_capture/` (section 5.3). `agency.txt` and `feed_info.txt` have
LF line endings; the other seven files have CRLF. Each fixture
has the eight files of the 5A fixture plus `feed_info.txt`. `agency.txt`,
`calendar.txt`, `calendar_dates.txt` and `feed_info.txt` are byte-identical in
all three.

`agency.txt`:

```
agency_id,agency_name,agency_url,agency_timezone,agency_lang,agency_phone,agency_fare_url,agency_email
1,WMATA,https://www.wmata.com,America/New_York,en,(202) 637-7000,https://www.wmata.com/fares/,csvc@wmata.com
```

`calendar.txt` (8 services):

```
service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,end_date
1,0,0,0,0,0,0,0,20260315,20260613
2,0,0,0,0,0,0,1,20260315,20260613
3,0,0,0,0,0,0,0,20260315,20260613
4,0,0,0,0,0,0,0,20260315,20260613
6,0,0,0,0,1,0,0,20260315,20260613
8,0,0,0,0,0,1,0,20260315,20260613
9,1,1,0,1,0,0,0,20260315,20260613
10,0,0,1,0,0,0,0,20260315,20260613
```

`calendar_dates.txt` has 46 data rows dated from 20251222 to 20260525. None is
dated 20260423 or 20260424, the two days the traces cover, so Thursday
2026-04-23 runs service `9` and Friday 2026-04-24 runs service `6`.

Column orders differ from the 5A fixture. An importer must locate columns by
header name:

- `routes.txt`: `route_id,agency_id,route_short_name,route_long_name,route_desc,route_type,route_url,route_color,route_text_color`
- `trips.txt`: `route_id,service_id,trip_id,trip_headsign,direction_id,block_id,shape_id`
- `stop_times.txt`: `trip_id,arrival_time,departure_time,stop_id,stop_sequence,stop_headsign,pickup_type,drop_off_type,shape_dist_traveled,timepoint`
- `stops.txt`: `stop_id,stop_code,stop_name,stop_desc,stop_lat,stop_lon,zone_id,stop_url`
- `shapes.txt`: `shape_id,shape_pt_lat,shape_pt_lon,shape_pt_sequence,shape_dist_traveled`

| | A40 | D20 | D40 |
|---|---|---|---|
| `routes.txt` data row | `A40,1,A40,Columbia Pike-National Landing,,3,,d83a1f,ffffff` | `D20,1,D20,H St,,3,,d83a1f,ffffff` | `D40,1,D40,7 St-Georgia Av,,3,,005594,ffffff` |
| Trips | 1 731 | 1 846 | 1 609 |
| Trips in direction 0 / 1 | 863 / 868 | 917 / 929 | 806 / 803 |
| Distinct `block_id` values | 47 | 70 | 66 |
| Distinct `shape_id` values | 4 | 6 | 5 |
| Stops | 70 | 52 | 104 |
| `stop_times.txt` data rows | 51 538 | 42 999 | 81 733 |
| `shapes.txt` data rows | 4 052 | 3 499 | 4 515 |
| Blocks named by the trace | `F027` (20 trips on each of services 1, 3, 6, 9, 10) | `A186` (2 trips on each of services 1, 3, 6, 9, 10), `A602` (6 trips on each of the 8 services) | `M610` (14 trips on service 2; 13 on each of services 1, 3, 6, 9, 10), `M001` (4 trips on each of services 2, 4, 8; 6 on each of services 1, 3, 6, 9, 10) |

#### 3.1.3 The traces

**[E2E-005]** (Core) A trace is a CSV file with a header row and the columns
`vehicleId,time,assignmentId,assignmentType,heading,latitude,longitude`.
Values may be quoted with double quotes. `time` is a local date and time
written `MM-dd-yyyy HH:mm:ss` with no time zone, or an integer of epoch
milliseconds when the value contains no colon. `assignmentType` is one of
`BLOCK_ID`, `ROUTE_ID`, `TRIP_ID`, `TRIP_SHORT_NAME`; any other value means
`UNSET`. `heading` is degrees clockwise from north. There is no speed column,
so the speed of every report is "no value" (Java `Float.NaN`). The Go trace
reader MUST interpret a `time` value that has no zone in the time zone of the
fixture's agency (`America/New_York` for every checked-in trace), regardless
of the time zone of the host. The full CSV reader is specified in
`05-avl-ingestion.md`, batch CSV feed.
*Source: `avl/AvlCsvRecord.java` `getAvlReport()`;
`tools/wmata_capture/capture.py` `format_timestamp()`.*

**Quirk.** The Java reader parses a zone-less `time` with a formatter that
captured the JVM's default time zone when the `Time` class was first loaded.
In the trace replayer that happens during GTFS import, before the engine
switches the JVM default to the agency's time zone. The Java replay therefore
depends on the time zone of the host. On a UTC host (such as the CI runners)
every trace time is taken four hours early, the vehicle of `5A_8062.csv` is never
predictable, and the Java tests behind AT-E2E-131 and AT-E2E-132 pass without
running a single check (observed). A reimplementation MUST NOT copy this.

| Trace | Vehicle | Data rows | First row | Last row | Assignments | Line endings |
|---|---|---|---|---|---|---|
| `5A_8062.csv` | `8062` | 145 | `8062,"05-05-2016 10:45:09","SE-08","BLOCK_ID",102,38.88489,-77.02115` | `8062,"05-05-2016 11:59:48","SE-08","BLOCK_ID",115,38.96084,-77.41628` | `SE-08` / `BLOCK_ID` on all 145 rows | LF, text values quoted |
| `A40_3151.csv` | `3151` | 575 | `3151,04-24-2026 05:03:52,F027,BLOCK_ID,0,38.841610,-77.053978` | `3151,04-24-2026 09:58:13,F027,BLOCK_ID,0,38.865452,-77.059196` | `F027` / `BLOCK_ID` on all 575 rows | CRLF, unquoted |
| `D40_5506.csv` | `5506` | 736 | `5506,04-23-2026 21:58:24,M610,BLOCK_ID,348,38.943829,-77.026016` | `5506,04-24-2026 06:41:45,M001,BLOCK_ID,0,38.993839,-77.029701` | `M610` on the first 44 rows, then `M001` on 692 rows from `04-24-2026 00:35:33` | CRLF, unquoted |
| `D20_7198.csv` | `7198` | 843 | `7198,04-23-2026 22:58:34,A186,BLOCK_ID,0,38.827942,-76.882362` | `7198,04-24-2026 09:55:30,A602,BLOCK_ID,0,38.898380,-76.946877` | `A186` on the first 233 rows, then `A602` on 610 rows from `04-24-2026 04:38:36` | CRLF, unquoted |

Read as `America/New_York` local time, the first and last timestamps are:

| Trace | First report, epoch ms | Last report, epoch ms | Interval between reports |
|---|---|---|---|
| `5A_8062.csv` | 1462459509000 | 1462463988000 | 8 s to 92 s, median 32 s |
| `A40_3151.csv` | 1777021432000 | 1777039093000 | 2 s to 80 s, median 30 s |
| `D40_5506.csv` | 1776995904000 | 1777027305000 | 5 s to 8 111 s, median 30 s |
| `D20_7198.csv` | 1776999514000 | 1777038930000 | 3 s to 13 094 s, median 30 s |

Timestamps are strictly increasing within every trace.

What each trace contains:

- `5A_8062.csv` covers Thursday 2016-05-05 from 10:45:09 to 11:59:48. The
  vehicle runs the westbound trip of block `SE-08` (scheduled 10:45:16 to
  11:47:16), reaches the Dulles terminal at about 11:45:30, stands there until
  about 11:55:52, and then starts the eastbound trip (scheduled to depart at
  11:55:00). Rows from the standing period look like
  `8062,"05-05-2016 11:50:13","SE-08","BLOCK_ID",95,38.95359,-77.44733`.
- `A40_3151.csv` covers Friday 2026-04-24 from 05:03:52 to 09:58:13.
  `docs/integration-tests.md` records that it contains an off-route excursion
  of 2 430 m over 26 AVL points and that the vehicle ends on the route about
  7.5 minutes behind schedule. That figure came from a replay on a host in
  Pacific time; read in agency time, the vehicle ends about 1.5 minutes behind
  (−89 653 ms, observed).
- `D40_5506.csv` and `D20_7198.csv` each start on the evening of Thursday
  2026-04-23 and run into Friday morning, changing block once.

#### 3.1.4 Synthetic fixtures for unit tests

`TransitFixtures` is a set of builders that unit tests in the engine module
use to make a small schedule graph in memory, with no import and no database.
It is test support, not product behaviour.

**[E2E-006]** (Core) The Go project SHOULD provide an equivalent package of
builders for unit tests, with these capabilities and defaults:

| Builder | Result | Defaults |
|---|---|---|
| GTFS trip from (trip ID, route ID) | A GTFS trip record | service ID `weekday`; headsign `Downtown`; trip short name `<tripId>-short`; direction ID `0`; block ID `block-<tripId>`; shape ID `shape-<tripId>` |
| Trip from a GTFS trip | A trip | config revision `7`; route short name `<routeId>-short`; headsign copied from the GTFS trip; start and end time absent until schedule times are added |
| Trip with stops | A trip plus a list of schedule times | Start time and end time are derived from the schedule times when they are added |
| Schedule time | (arrival, departure) in seconds after midnight | Three forms: departure only, arrival only, both |
| Block of trips | A block | config revision `7`; start time is the smallest trip start time; end time is the largest trip end time; if only one bound is known the other takes the same value; if neither is known both are `0` |
| Stop path | A stop path | config revision `7`; route ID `route1`; not the last stop of the trip; not a layover stop; not a wait stop; not a schedule-adherence stop; no break time; no maximum distance; no maximum speed; no shape distance |
| Stop path with locations | The stop path with an ordered list of points | — |

*Source: `transitclock/src/test/java/org/transitclock/testutil/TransitFixtures.java`.*

**Porting note.** `TransitFixtures.newViaNoArgConstructor` exists to reproduce
objects in the partly initialised state Hibernate creates them in. A Go port
has no equivalent need.

### 3.2 What the Java harness does

This subsection is explanatory. It describes `CoreHarness`, the JUnit rule
that every pipeline test class uses, so that the requirements in 3.3 can be
read against it.

When a test class starts, `CoreHarness` does the following, in order.

1. It refuses to continue if an engine already exists in the process. The
   Java engine is a process-wide singleton with no reset, so the build runs
   every test class in its own JVM (`reuseForks=false`).
2. It sets two JVM system properties, `transitclock.configFiles` to
   `src/test/resources/transitclockConfigHsql.xml` and
   `transitclock.core.agencyId` to `1`, and loads the configuration file
   (section 4).
3. It *stages* the GTFS fixture: it creates a new temporary directory and
   copies every file of `gtfs/5A/` into it. It fails if the fixture directory
   contains anything that is not a regular file. `calendar.txt` is not copied
   but rewritten: the tenth comma-separated field of every data row, which is
   `end_date` in the canonical column order, is replaced by `20500101`.
4. It imports the staged directory into the database as config revision `1`
   and makes that revision the active one. The database is an empty in-memory
   HSQL database (`jdbc:hsqldb:mem:xdb`); its tables are created
   automatically from the entity definitions the first time a connection is
   opened.
5. It creates the engine. Engine construction reads the active config
   revision, sets the process default time zone to the agency's time zone
   (`America/New_York`), discards and rebuilds the database connection
   factory, loads the whole imported configuration into memory, creates the
   async writer, and starts the timeout handler thread (`06-matching.md`,
   timeouts). Creating the async writer starts threads too: each of its ten
   queues (`02-configuration-and-runtime.md`, asynchronous database write
   pipeline) starts one writer thread and one throughput-logging thread.
   None of these threads is ever stopped.
6. Nothing else is started. The harness does not call the engine's `main`
   method, so the historical caches are not loaded from the database, no
   optional module is started (the configuration file's module list is empty,
   so no AVL feed module, no schedule-based-predictions module, no
   auto-assigner), and the remote service interface is not started.

When the class finishes, the harness restores the two system properties.
There is no other teardown: the JVM exits. The staged directory is left
behind: the harness asks for it to be deleted at JVM exit, but that request
only removes an empty directory, and this one holds the copied files. (The
trace replayer registers a shutdown hook that deletes its staged directory
recursively.) E2E-011 requires the Go harness to remove it.

Why the calendar is rewritten. During import the Java code decides which
`service_id`s to keep by comparing calendar dates with the *real* system
clock, not the engine clock: a `calendar.txt` row is kept only if the end of
its `end_date` day (midnight plus 24 hours) is later than now, or if
`calendar_dates.txt` adds that service on a date later than now (GTFS-109). Trips of a service that is not kept are not imported,
and if no service is kept the import terminates the process. The fixture's
end dates are in 2018 (5A) and June 2026 (A40, D20, D40), so without the
rewrite nothing would be imported. Rewriting `end_date` to 2050 makes every
service pass.

Why the tests then set the engine clock to 2016. At run time a block
assignment is resolved with the services running at the report's time
(MATCH-280), and the
clock-based rules of E2E-016 must see that report as current, so the tests
set the engine clock and the report times to the same moment. 2016-06-20
11:50 makes Monday service `8` the running service and is five minutes before
trip `868588900` departs.

**Quirk.** The Java harness's own comments say that `calendar_dates.txt` is
left alone so that run-time lookups can use the original exceptions. That is
not what happens. The import also discards every `calendar_dates.txt` row
whose date is more than one day before the real system clock
(`GtfsData.processCalendarDates()`). Every row in every checked-in fixture is
now in the past, so no calendar exception is imported at all, and the running
services in a test are determined by `calendar.txt` alone. The consequences
are that services `13`, `14`, `15` and `16` of the 5A fixture never run in a
test, and that on Thursday 2016-05-05 the running service is `8`, although
the published feed says `13`. The two services have identical trip times for
block `SE-08`, so the existing assertions are unaffected. E2E-013 makes this
explicit for the Go harness.

The trace replayer (`PlaybackModule.runTrace`) does the same staging, import
and engine creation, with three differences: it uses the configuration file
of the integration module (section 4), it imports with a maximum distance
between stops of 6000.0 m instead of 1000.0 m, and it silently skips entries
that are not regular files instead of failing. It then reads the whole trace
and, for each report in file order, sets the engine clock to the report's
timestamp, processes the report synchronously on the calling thread, and
calls an optional test-supplied callback with the report.

### 3.3 Harness requirements

These requirements are on the Go *test harness* and on the seams the Go
engine exposes to it. They are numbered so that scenarios can cite them.

#### Boot

**[E2E-010]** (Core) The harness MUST be able to build a running engine from
a GTFS fixture directory with no network access and no pre-existing state, in
this order: create an empty database; create the schema
(`01-domain-model-and-schema.md`); stage the fixture (E2E-011); import the
staged directory as config revision `1` with the parameters of E2E-014 and
make it the active revision (`04-gtfs-import.md`, storing and activating a
revision); construct an engine for agency ID `1` that loads the active
revision; return a handle to the test.
*Source: `transitclockPipelineTests/.../CoreHarness.java` `before()`,
`setupGtfs()`.*

**[E2E-011]** (Core) Staging MUST copy the fixture into a new temporary
directory and leave the checked-in files untouched. Staging MUST fail with an
error that names the offending path if the fixture directory contains an
entry that is not a regular file. Every file other than `calendar.txt` is
copied unchanged. `calendar.txt` is rewritten by E2E-012. The temporary
directory MUST be removed when the test finishes.
*Source: `CoreHarness.java` `stageGtfsWithFutureCalendarEndDates()`.*

**[E2E-012]** (Core) The calendar rewrite takes the lines of `calendar.txt`
and produces lines as follows. The first line (the header) is copied
unchanged. An empty line is copied unchanged. Any other line is split on
every comma, keeping trailing empty fields; if it has fewer than 10 fields
the rewrite MUST fail with an error whose message contains the text
`calendar.txt` and the text `line N`, where N is the 1-based line number; if
it has 10 or more, field 10 is replaced by `20500101` and the fields are
joined with commas.
*Source: `CoreHarness.java` `rewriteCalendarWithFutureEndDates()`.*

**Porting note.** The Java rewrite assumes the canonical column order, in
which `end_date` is the tenth column, and does not understand quoted fields.
All four checked-in fixtures satisfy both assumptions. A Go harness MAY
locate `end_date` by header name instead, provided AT-E2E-004 to AT-E2E-006
still pass for canonical input.

**[E2E-013]** (Core) The GTFS import MUST take the instant it treats as "now"
from an injectable *import clock*, separate from the engine clock. For every
scenario in this section the import clock MUST be an instant later than
2026-06-14T00:00:00Z, so that the import behaves as the Java import does
today: after the rewrite of E2E-012 every `calendar.txt` service is kept, and
every `calendar_dates.txt` row of every fixture is discarded because its date
is more than one day in the past. The suggested fixed value is
2026-12-01T00:00:00Z.
*Source: `gtfs/GtfsData.java` `isCalendarActiveInTheFuture()`,
`processCalendarDates()`, `processServiceIds()`.*

**Porting note.** The Java import reads `System.currentTimeMillis()`
directly, which is the only reason the harness has to rewrite a file at all.
With an injectable import clock a Go harness could instead set the import
clock to 2016-06-01 and skip the rewrite, but that would import the calendar
exceptions and change which service runs on some fixture dates. Do not do
that for the scenarios transcribed here; they were observed with the
exceptions discarded.

**[E2E-014]** (Core) The import in E2E-010 MUST use these parameters. They
are the defaults of the GTFS import command (`04-gtfs-import.md`, parameters)
with four exceptions: the config revision (given as 1; the command would
choose 0 on an empty database), the maximum distance between stops in the
pipeline harness (1000 m; the command's default is 6000 m), storing the import
as the active revision, and not first deleting existing rows of the target
revision. All four MUST be set explicitly:

| Parameter | Pipeline harness | Trace replayer |
|---|---|---|
| Config revision | 1 | 1 |
| Store as new active revision | yes | yes |
| Delete existing rows of the target revision first | no | no |
| Notes | none | none |
| Supplement directory | none | none |
| Title-formatting rules file | none | none |
| Path offset distance | 0.0 m | 0.0 m |
| Maximum stop-to-path distance | 60.0 m | 60.0 m |
| Maximum distance for eliminating vertices | 3.0 m | 3.0 m |
| Default wait time at stop | 10 000 ms | 10 000 ms |
| Maximum speed | 97.0 km/h | 97.0 km/h |
| Maximum travel-time segment length | 200.0 m | 200.0 m |
| Trim path before first stop of trip | no | no |
| Maximum distance between stops | 1000.0 m | 6000.0 m |
| Disable special loop-back-to-beginning case | no | no |

*Source: `CoreHarness.java` constants and `setupGtfs()`;
`transitclockIntegration/.../PlaybackModule.java` constants and
`setupGtfs()`.*

**[E2E-015]** (Core) The engine the harness builds MUST NOT start any AVL
feed module or open any network connection. It MUST NOT run the
schedule-based-predictions module or the automatic block assigner. It MUST
NOT load historical caches from the database at boot. The remote service
interface is started only by scenarios that ask for it (E2E-031).
*Source: `transitclockConfigHsql.xml` (`<modules>` is empty);
`CoreHarness.java` `before()` calls `Core.getInstance()` and never
`Core.main()`.*

**[E2E-016]** (Core) Every run-time lookup of "now" that the owning sections
describe as the system time (for example the time a report is stamped as
processed, time-outs, expiry of predictions and of vehicle snapshots, and the
services running now for the block lists) MUST read the engine clock, and the
harness MUST be able to set the engine clock to an arbitrary
epoch-millisecond value. After it is set, the engine clock MUST return exactly that value until it is
set again; it does not advance. Rules that the owning sections tie to another
time keep that time: a block-type assignment is resolved with the services
active at the report's time (MATCH-280), while a trip short name (also the
fallback for a trip ID that no trip has) is looked up among the services
active at the engine clock (GTFS-329); the day key of the
arrival/departure cache is the day of the event (PRED-146).
*Source: `applications/Core.java` `setSystemTime()`, `getSystemTime()`;
`CoreHarness.java` `setNow()`.*

**[E2E-017]** (Core) The harness MUST NOT depend on the time zone of the
host. Service days, schedule times and trace timestamps are evaluated in the
agency's time zone taken from the fixture (`America/New_York`).
*Source: `applications/Core.java` constructor
(`TimeZone.setDefault(Agency.getTimeZoneFromDb(agencyId))`).*

**Porting note.** Java achieves this by changing the JVM-wide default time
zone at engine boot. A Go engine should carry a `*time.Location` loaded from
the agency record and pass it explicitly.

#### Injecting input

**[E2E-018]** (Core) The harness MUST offer synchronous AVL injection: a call
that hands one AVL report to the engine and returns only after matching,
arrival/departure generation, prediction generation and the update of every
in-memory cache for that report are complete, so that the test can observe
the resulting state before it injects the next report. Records destined for
the database need only have been queued (E2E-025).
*Source: every pipeline test calls
`AvlProcessor.getInstance().processAvlReport(report)` on the test thread.*

**[E2E-019]** (Core) Injection through E2E-018 enters the pipeline at the
same point as the Java `AvlProcessor.processAvlReport`. That is *after* the
per-vehicle filtering that the production queue applies to incoming reports
(`05-avl-ingestion.md`, AVL queue and filtering). A scenario therefore
bypasses the checks made in the queue, and the harness MUST NOT apply them.
*Source: `core/AvlProcessor.java` `processAvlReport()`.*

The scenarios depend on this. One of the queue's checks discards a report
whose time is more than 10 × 365 days before the *real* clock
(`05-avl-ingestion.md`, ingestion filter). The 5A scenarios use report times
in May and June 2016, so from 2026-06-18 onwards the production queue would
discard every one of them. They are processed, in Java and in a conforming
harness, only because injection enters after the queue.

**[E2E-020]** (Core) The harness MUST also expose these three operations,
each of which a scenario invokes directly:

| Operation | Java entry point | Meaning |
|---|---|---|
| Cache a report without processing | `AvlProcessor.cacheAvlReportWithoutProcessing(report)` | Attach the report to the vehicle's state and refresh the vehicle cache, with no matching. |
| Make a vehicle unpredictable | `AvlProcessor.makeVehicleUnpredictable(vehicleId, description, eventType)` | Record an event, clear the match, and remove the vehicle's predictions from the prediction cache (the per-stop lookup of E2E-023). The prediction list held on the vehicle's state is not cleared (E2E-022; AT-E2E-154). |
| Run one timeout sweep | `TimeoutHandlerModule.handlePossibleTimeouts()` | Check every vehicle against the timeout rules using the engine clock. |

In a harness-built engine the timeout sweep MUST run only when the test asks
for it, never on a wall-clock timer.
*Source: `core/AvlProcessor.java`; `core/TimeoutHandlerModule.java`
`handlePossibleTimeouts()`; `PlaybackModule.java` `checkPredictionsCache()`.*

**Quirk.** In the Java harness the timeout handler thread *is* running. It
sleeps 30 real seconds (`transitclock.timeout.pollingRateSecs`) and then
sweeps using the engine clock. A pipeline test class whose methods together
take more than 30 real seconds could have a vehicle timed out between two of
its own reports, because the tests move the engine clock forward by up to 35
minutes. No test class currently runs that long. A reimplementation must not
copy this hazard.

**[E2E-021]** (Core) The harness MUST provide a trace replay driver
equivalent to `PlaybackModule.runTrace(gtfsDirectory, traceFile, callback)`:
build an engine from the GTFS directory (E2E-010, with the trace replayer
column of E2E-014 and the trace replayer configuration of section 4), read
the trace (E2E-005), and then for each report in file order (a) set the
engine clock to the report's timestamp, (b) inject the report synchronously
(E2E-018), (c) call the test's callback, if any, with the report. The replay
runs on one goroutine.
*Source: `PlaybackModule.java` `runTrace()`; `avl/BatchCsvAvlFeedModule.java`
`run()`.*

#### Observing output

**[E2E-022]** (Core) After any injection the harness MUST let a test read,
for a vehicle ID, a snapshot with at least these fields:

| Field | Java accessor | Notes |
|---|---|---|
| Predictable | `VehicleState.isPredictable()` | |
| Latest AVL report | `VehicleState.getAvlReport()` | Vehicle ID, time, location. Present for every vehicle that has reported, predictable or not. |
| Assignment ID | `VehicleState.getAssignmentId()` | The block ID once the report's assignment has been resolved to a block, whatever its assignment type was. For a route assignment it is the route ID (MATCH-065). |
| Match | `VehicleState.getMatch()` | Absent when the vehicle is not predictable. |
| Match: trip ID, block ID, route ID, route short name | `getTrip().getId()`, `getBlock().getId()`, `getRoute().getId()`, `getRoute().getShortName()` | |
| Match: stop path index | `getStopPathIndex()` | 0 for the first stop of the trip. |
| Match: distance from the AVL location to the matched segment | `getDistanceToSegment()` | Metres. |
| Match: projected location | `getLocation()` | The point on the path the vehicle was snapped to. |
| Match: at-stop indicator and stop ID | `isAtStop()`, `getAtStop().getStopId()` | |
| Previous match | `VehicleState.getPreviousMatch()` | The entry behind the current one in the match history (MATCH-347). Absent until two entries exist; an entry can itself be "no match". |
| Real-time schedule adherence | `VehicleState.getRealTimeSchedAdh().getTemporalDifference()` | Milliseconds; positive is early. Absent when not predictable. |
| Effective schedule difference | `RealTimeSchedAdhProcessor.generateEffectiveScheduleDifference(state)` | Milliseconds. See `06-matching.md`, schedule adherence. |
| Predictions | `VehicleState.getPredictions()` | The list last generated for the vehicle, in the order generated. Absent for a vehicle that has never been predictable. It is not cleared when the vehicle becomes unpredictable, and it is not regenerated when a report produces no new match, so it can be older than the latest report (AT-E2E-154 step 4, AT-E2E-156 step 2). |
| Headway | `VehicleState.getHeadway()` | Absent unless a headway has been computed. |
| Layover indicator | `IpcVehicleComplete.isLayover()` via `VehicleDataCache.getVehicle(id)` | |

A snapshot for a vehicle ID the engine has seen MUST always be available,
including for a vehicle that never matched.
*Source: `core/VehicleState.java`, `core/TemporalMatch.java`,
`core/dataCache/VehicleStateManager.java`, `core/dataCache/VehicleDataCache.java`.*

**[E2E-023]** (Core) Each prediction a test reads MUST expose: vehicle ID,
route short name, trip ID, block ID, stop ID, GTFS stop sequence, whether it
is an arrival or a departure, the predicted time in epoch milliseconds, and
the timestamp of the AVL report it was generated from. The harness MUST also
offer the per-stop lookup the public API uses: given a route (ID or short
name), an optional direction, and a stop (ID or code), return the current
predictions grouped by destination.
*Source: `ipc/data/IpcPrediction.java`;
`core/dataCache/PredictionDataCache.java` `getPredictions(routeIdOrShortName,
directionId, stopIdOrCode)`.*

**[E2E-024]** (Core) The harness MUST let a test read the arrivals and
departures recorded for a stop on the service day containing a given instant.
Each record exposes vehicle ID, stop ID, trip ID, block ID, direction ID,
whether it is an arrival, and its time.
*Source: `core/dataCache/StopArrivalDepartureCacheInterface.java`
`getStopHistory()`; `core/dataCache/StopArrivalDepartureCacheKey.java`;
`ipc/data/IpcArrivalDeparture.java`.*

In Java these records are read from the stop arrival/departure history
cache of `08-prediction-generation.md` (stop history). A reimplementation
that does not build that cache MUST still satisfy this requirement, for
example by keeping the records generated in the current process where the
harness can read them.

**Quirk.** The Java cache key truncates the instant to midnight in the
process default time zone, and the cache returns a null list, not an empty
one, when it has nothing for the key. In Java a record read back from the
cache (`IpcArrivalDeparture`) carries only vehicle ID, time, stop ID, the
arrival flag, trip ID, block ID, direction ID, stop path index and the
frequency start time. Its other eight fields are empty, for two reasons:

- `avlTime`, `scheduledAdherence`, `routeId` and `serviceId` are copied
  from the arrival/departure when the record is created, but they are
  marked transient and the cache's serializer (section 4, cache
  configuration) does not write transient fields. Read back, they are null.
- `gtfsStopSeq`, `routeShortName`, `tripIndex` and `stopPathLength` are
  never set by the constructor that builds the record from an
  arrival/departure. They are 0, null, 0 and 0.0 even before the record
  enters the cache; the last three are also transient.

The tests assert only on fields that are present. A Go port should return
an empty list and may populate all fields.

**[E2E-025]** (Core) The harness MUST provide a *flush* operation that
returns when every record queued to the async writer so far has been
committed to the database, and a way to query the tables of
`01-domain-model-and-schema.md` afterwards. The scenarios read AVL reports,
arrivals/departures and predictions filtered by vehicle ID.
*Source: `DbPersistenceBehaviorTest.java` `waitForDbRows()`;
`MatchProcessorBehaviorTest.java` `waitForDbRows()`.*

**Porting note.** `DataDbLogger` has no flush. The Java tests poll the
database every 100 ms for up to 10 000 ms and then assert on whatever they
found. Where a scenario says "after the async writer is flushed", the Java
test polled.

**[E2E-026]** (Core) Vehicle events (`01-domain-model-and-schema.md`,
vehicle events) MUST be observable through E2E-025. No existing Java
system-level test reads them; the recorded AT-E2E-159 does. See the coverage
matrix.
*Source: `db/structs/VehicleEvent.java` `create()` (every event is queued to
the async writer); `docs/spec/golden/GoldenRecorderTest.java`
`recordSequence()`.*

**[E2E-027]** (Core) The harness MUST expose the read-only query that
resolves an AVL report's assignment to a block without processing the
report, and the query that returns the route ID of a route assignment.
*Source: `core/BlockAssigner.java` `getBlockAssignment()`,
`getRouteIdAssignment()`.*

**[E2E-028]** (Core) The harness MUST expose the engine's effective
configuration values to tests. AT-E2E-033 and AT-E2E-035 read
`transitclock.core.maxDistanceFromSegment`.
*Source: `MatchingBehaviorTest.java`
`matchDistanceIsWithinMaxDistanceFromSegmentConfig()`,
`matchLocationProjectsCloseToReportedLocation()`
(`CoreConfig.getMaxDistanceFromSegment()`).*

#### Isolation and teardown

**[E2E-029]** (Core) Scenarios that share one engine MUST use a distinct
vehicle ID each. The vehicle IDs given in the scenarios are distinct across
the whole suite.
*Source: every pipeline test method passes its own vehicle ID;
`VehicleProgressionBehaviorTest.java` `progressThroughThreeStops()` comment.*

**[E2E-030]** (Core) Scenarios that share one engine MUST inject AVL reports
with timestamps that never decrease from one scenario to the next when the
scenario reads the engine-wide "last AVL report" value (AT-E2E-020,
AT-E2E-028), because that value only moves forward. A harness that builds a
fresh engine per scenario satisfies this trivially, and then every "+ k ms"
offset in the scenarios is 0 (section 6, conventions).

Scenarios that share one engine MUST assert on a vehicle only immediately
after injecting that vehicle's own reports. Most scenarios assign their
vehicle to block `SE-08`, and block assignments are exclusive
(`transitclock.core.exclusiveBlockAssignments = true`): when a second vehicle
is assigned to the block, the first one loses it (`06-matching.md`, exclusive
block assignment).
*Source: `AvlProcessorBehaviorTest.java` comments on `nextTime`;
`ScheduleAdherenceBehaviorTest.java` class comment.*

**[E2E-031]** (Core) The harness MUST be able to start the engine's
service interface (`10-service-interfaces.md`) on demand and hand the test a
client for it.
*Source: `transitclockPipelineTests/.../rmi/RmiSmokeTest.java`
`startRmiServers()`.*

**[E2E-032]** (Core) An engine built by the harness MUST be fully disposable:
closing it stops every goroutine it started, flushes and stops the async
writer, closes the database, and leaves no process-wide state behind, so that
any number of engines can be built one after another, or side by side, in one
test process.
*Source: `CoreHarness.java` class comment and `after()`.*

**Porting note.** This is the largest structural difference from Java, where
the engine, every cache, the configuration and the default time zone are
process-wide statics and isolation is bought by starting a new JVM per test
class. A Go engine should be an ordinary value constructed from a
configuration, a database handle, a clock and a logger.

#### Component-level seams

A few existing tests do not go through AVL injection at all. They call one
component of a booted engine directly. The Go engine MUST make the same
components reachable from tests.

**[E2E-033]** (Extended) A test MUST be able to construct an instance of the
standard holding-time generator (Java `HoldingTimeGeneratorDefaultImpl`;
`07-arrivals-departures-headways-holding.md`, holding times) inside a booted
engine, ask it for the holding time for a given arrival/departure event with
no vehicle state, and ask it for its list of control stops. The engine does
not install this generator by default:
`transitclock.core.holdingTimeGeneratorClass` has a null default, so an
engine with the test configuration has no holding-time generator at all. The
tests construct one themselves. The requirement is Extended because holding
times are Extended in section 07; an implementation without them omits
AT-E2E-080 to AT-E2E-082.
*Source: `HoldingTimeGeneratorBehaviorTest.java`;
`core/holdingmethod/HoldingTimeGeneratorFactory.java`.*

**[E2E-034]** (Extended) A test SHOULD be able to run the results stage
(section 6.9) for a vehicle on demand, separately from AVL injection.
*Source: `MatchProcessorBehaviorTest.java`.*

**[E2E-035]** (Core) A test MUST be able to save and load rows of every
entity of `01-domain-model-and-schema.md` that the implementation creates (all
Core ones, and the Extended ones it chose to build) through the same data-access code
the engine uses, against the harness database, and to call the engine's
data-access query functions directly.
*Source: `persistence/EntityRoundTripTest.java`,
`persistence/CriteriaPinningTest.java`, `persistence/PersistenceTestSupport.java`.*

**[E2E-036]** (Core) Reading the engine's loaded configuration (routes,
blocks, the trips of a block, the schedule times of a trip, a trip by ID)
MUST be safe from any number of goroutines at once, with no preparation by
the caller.
*Source: `GlobalSessionConcurrencyTest.java`.*

#### Places where the Java tests reach into internals

| The Java test does this | Why | Public seam the Go design should offer |
|---|---|---|
| Calls `AvlProcessor.getInstance().processAvlReport()` on the test thread | Synchronous injection, bypassing the queue | `engine.ProcessAVL(ctx, report)` (E2E-018) |
| Reads the mutable `VehicleState` object from `VehicleStateManager` and asserts that two reads return the *same object* | To show that a vehicle has one state record | An immutable snapshot per call (E2E-022); assert that the snapshot reflects the newer report |
| Constructs a bare `VehicleState` and passes it to `MatchProcessor.generateResultsOfMatch()` | To show the results stage is a no-op for an unpredictable vehicle | Covered by observing an unpredictable vehicle after injection; or an exported `GenerateResults(vehicleID)` for tests |
| Sets `state.setPredictions(null)` and calls `generateResultsOfMatch()` again | To show the results stage, not the AVL stage, produced the predictions | The same exported test entry point, or omit the reset and assert after injection |
| Reads `PredictionDataCache.getInstance()` and `StopArrivalDepartureCacheFactory.getInstance()` | To observe predictions and arrivals/departures | The query functions behind the REST API (E2E-023, E2E-024) |
| Opens Hibernate sessions, runs HQL, and polls for rows | To observe the async writer | `Flush` plus repository queries (E2E-025) |
| Inserts rows with raw SQL into `ArrivalsDepartures` and `TravelTimesForTrips` | The entity constructors need a live engine | Repository insert functions, or plain struct literals |
| Calls `BlockAssigner.getInstance()` | To test assignment resolution alone | E2E-027 |
| Calls `new HoldingTimeGeneratorDefaultImpl().generateHoldingTime(null, event)` with a hand-built event | To test the holding generator's guard clauses | A constructor for the holding generator that takes its configuration explicitly |
| Calls `Core.startRmiServers()` | The harness does not start them | E2E-031 |
| Calls `Core.getInstance().getTimeoutHandlerModule().handlePossibleTimeouts()` | To run a timeout sweep at a chosen engine time | E2E-020 |
| Uses a per-report callback and static calls such as `RealTimeSchedAdhProcessor.generateEffectiveScheduleDifference(state)`, `state.getBlock().getTrip(i)`, `Core.getInstance().getTime().getEpochTime(secondsIntoDay, reference)` | To check invariants during a replay | The replay callback of E2E-021, receiving the snapshot of E2E-022 plus read access to the block's trips and the service-day time conversion of `03-utilities.md` |
| Iterates `DbConfig.getBlocks()`, `Block.getTrips()`, `Trip.getScheduleTime(0)` from 32 threads | To provoke a race in lazy loading | Concurrent readers of the loaded configuration (AT-E2E-110) |
| Sets JVM system properties and relies on one JVM per class | Configuration and engine are global | Configuration passed to the engine constructor (E2E-032) |

### 3.4 Test tiers and continuous integration

**[E2E-040]** (Core) The Go project MUST keep the system-level scenarios
separable from the unit tests, in three tiers that can each be run alone:

| Tier | Java home | Java command | Content |
|---|---|---|---|
| Unit | every module's `src/test` | `mvn verify` | No engine, no database. Includes the GTFS-realtime golden-file tests and REST smoke tests of the API module and the Vitest front-end tests. |
| Pipeline | `transitclockPipelineTests` | `mvn -pl transitclockPipelineTests -am -P include-pipeline-tests test` | One engine per test class on an in-memory database; AVL reports injected one at a time. AT-E2E-001 to AT-E2E-123. For Go also AT-E2E-150 to AT-E2E-159; the Java command does not run these, whose values come from the recorder in `golden/`. |
| Integration | `transitclockIntegration` | `mvn -pl transitclockIntegration -am -P include-integration-tests test` | Whole-trace replay, AT-E2E-130 to AT-E2E-133. For Go also the whole system with its outward interfaces, AT-E2E-140, which has no Java test. |

The Java build excludes the pipeline and integration tiers by default
(Maven profile `skip-integration-tests` is active by default;
`include-pipeline-tests`, `include-integration-tests` and `run-all-tests`
opt in).
*Source: root `pom.xml` profiles; `transitclockPipelineTests/pom.xml`;
`transitclockIntegration/pom.xml`.*

**[E2E-041]** (Core) Continuous integration MUST run all three tiers on every
push and pull request to the main branches, as separate steps so that a
failure is attributed to its tier. The Java workflow runs, in order: the unit
tier; the pipeline tier; the integration tier; then a smoke test that builds
the deployable web image, starts it with no engine behind it, waits up to 60
seconds for both web applications to deploy, and requests
`/api/v1/key/ci-smoke/agency/1/command/routes`, failing only if a web
application does not deploy in time, the server does not respond, or the
response or the container log shows that the API application failed to
initialise or to load its classes. A Go port MUST keep an equivalent last step: build the release
artefact, start it, and make one HTTP request.
*Source: `.github/workflows/ci.yml`.*

**Porting note.** In Go the natural layout is `go test ./...` for the unit
tier and build tags or `-run` patterns for the other two (for example
`//go:build pipeline` and `//go:build integration`). In-memory SQLite, or
PostgreSQL in a container, replaces HSQL; see `01-domain-model-and-schema.md`
for which database behaviours the schema depends on.

## 4. Configuration

The pipeline tests and the trace replayer each load one configuration file.
The two files set the same values except for the database connection file.
Each XML element path maps to a parameter name by joining the element names
with dots under the prefix `transitclock.` (`02-configuration-and-runtime.md`,
configuration files).

| Parameter | Value in the test configuration | Default |
|---|---|---|
| `transitclock.core.agencyId` (string) | `1` | none |
| `transitclock.modules.optionalModulesList` (list) | empty | see `02-configuration-and-runtime.md` |
| `transitclock.schedBasedPreds.pollingRateMsec` (int, ms) | 30000 | 240000 |
| `transitclock.schedBasedPreds.beforeStartTimeMins` | 5 | not a registered parameter; see below |
| `transitclock.autoBlockAssigner.autoAssignerEnabled` (boolean) | false | false |
| `transitclock.autoBlockAssigner.ignoreAvlAssignments` (boolean) | false | false |
| `transitclock.autoBlockAssigner.allowableEarlySeconds` (int, s) | 180 | 180 |
| `transitclock.autoBlockAssigner.allowableLateSeconds` (int, s) | 180 | 300 |
| `transitclock.core.maxPredictionTimeForDbSecs` (int, s) | 900 | 1800 |
| `transitclock.core.exclusiveBlockAssignments` (boolean) | true | true |
| `transitclock.core.integrationTest` | `true` | not a registered parameter; see below |
| `transitclock.core.matchHistoryMaxSize` (int) | 40 | 20 |
| `transitclock.core.allowableLateSecondsForInitialMatching` (int, s) | 2700 | 1200 |
| `transitclock.avl.csvAvlFeedFileName` (string) | `sample.csv`; the trace replayer overrides it with the trace path | `/Users/Mike/cvsAvlData/testAvlData.csv` |
| `transitclock.avl.maxSpeed` (double, m/s) | 40 | 31.3 |
| `transitclock.find.dwelltime` | 30000 | not a registered parameter; see below |
| `transitclock.find.fuzzytime` | 180000 | not a registered parameter; see below |
| `transitclock.hibernate.configFile` (string) | `hsql_pipeline_test_hibernate.cfg.xml` (pipeline) or `src/main/resources/hsql_integration_test_hibernate.cfg.xml` (replayer) | `hsql_hibernate.cfg.xml` |

Parameters the scenarios depend on that the test configuration leaves at
their defaults:

| Parameter | Default | Where it matters |
|---|---|---|
| `transitclock.core.maxDistanceFromSegment` (double, m) | 60.0 | AT-E2E-033, AT-E2E-035 |
| `transitclock.core.maxPredictionsTimeSecs` (int, s) | 2700 | AT-E2E-074: stops 45 minutes or more ahead get no prediction (PRED-033) |
| `transitclock.core.allowableEarlySeconds` (int, s) | 900 | Section 6.5 preamble |
| `transitclock.db.storeDataInDatabase` (boolean) | true | AT-E2E-079, AT-E2E-090 to AT-E2E-093 |
| `transitclock.timeout.allowableNoAvlSecs` (int, s) | 360 | AT-E2E-140 |
| `transitclock.timeout.allowableNoAvlAfterSchedDepartSecs` (int, s) | 360 | AT-E2E-140 |
| `transitclock.timeout.pollingRateSecs` (int, s) | 30 | E2E-020 quirk |
| `transitclock.timeout.removeTimedOutVehiclesFromVehicleDataCache` (boolean) | false | AT-E2E-140 |
| `transitclock.holding.controlStops` (list) | unset | AT-E2E-081, AT-E2E-082 |
| `transitclock.api.gtfsRtCacheSeconds` (int, s) | 15 | AT-E2E-140 |
| `transitclock.api.predictionMaxFutureSecs` (int, s) | 3600 | AT-E2E-140 |

Three entries in the test configuration files are not parameters the code
registers:

- `transitclock.core.integrationTest` is read as a raw system property by the
  batch CSV feed and by the GTFS import command: when it is present, each of
  them skips the `System.exit` it would otherwise perform when it finishes
  and sets a system property instead (`transitclock.core.csvImported` or
  `transitclock.core.gtfsImported`), which nothing in the repository reads.
  It has no other effect. A Go port needs no equivalent, because a library
  call that returns does not need a flag to stop it exiting the process.
- `transitclock.schedBasedPreds.beforeStartTimeMins` is a misspelling. The
  registered parameter is `transitclock.schedBasedPreds.beforeStartTimeMinutes`
  (int, default 60), so the value 5 in the file is ignored. The module that
  would read it is not started in any test.
- `transitclock.find.dwelltime` and `transitclock.find.fuzzytime` are not
  read by any code in the repository.

A Go test configuration MUST NOT carry these three forward.

The database connection files select an in-memory HSQL database
(`jdbc:hsqldb:mem:xdb` for the pipeline tests, `jdbc:hsqldb:mem://localhost/xdb`
for the replayer), JDBC batch size 1, autocommit on, and schema management
mode `update`. The mode is `update` rather than `create` because the engine
rebuilds its connection factory during boot, and `create` would drop the
tables the import had just filled.

The integration module also ships `named_queries.hbm.xml`, three
HSQL-specific SQL statements used by the replayer's optional post-processing
(section 5.3).

Cache configuration. The pipeline-test module and the integration module
each put their own `ehcache.xml` on the classpath ahead of the engine's
(`transitclockPipelineTests/src/test/resources/ehcache.xml`,
`transitclockIntegration/src/main/resources/ehcache.xml`). They declare the
same caches as the engine's file with two differences: the cache directory is
under the module's `target/` directory (`target/ehcache-pipeline-store`,
`target/ehcache-integration-store`) instead of `/usr/local/transitclock/cache/`,
and the disk tiers of the trip history, the stop history and the Kalman error
cache are not persistent. The history caches of
`08-prediction-generation.md` therefore start empty in every test JVM and
carry nothing from one run to the next; E2E-015 already forbids loading them
from the database. The stop history and trip history caches are declared with
a memory tier and a disk tier and with a serializer that omits transient
fields, which is one reason why a record read back from the stop history
lacks the fields listed under E2E-024. A Go harness needs only the first
property: every history cache starts empty and is private to the engine.

## 5. Porting notes

Everything in this section is a recommendation, not a requirement.

### 5.1 A shape for the Go harness

A harness that satisfies E2E-010 to E2E-032 can be small. One possible shape:

```go
// Package e2e is test support. It is not part of the product.
type Harness struct{ /* engine, db, clock, tempdir */ }

func New(t testing.TB, fixture string, opts ...Option) *Harness // E2E-010 to E2E-015; registers t.Cleanup for E2E-032
func (h *Harness) SetNow(epochMs int64)                          // E2E-016
func (h *Harness) Now() int64
func (h *Harness) Inject(r avl.Report)                           // E2E-018
func (h *Harness) CacheOnly(r avl.Report)                        // E2E-020
func (h *Harness) MakeUnpredictable(vehicleID, why, eventType string)
func (h *Harness) SweepTimeouts()
func (h *Harness) Vehicle(id string) VehicleSnapshot             // E2E-022
func (h *Harness) Predictions(route, direction, stop string) []PredictionsForStop // E2E-023
func (h *Harness) StopHistory(stopID string, atEpochMs int64) []ArrivalDeparture   // E2E-024
func (h *Harness) Flush()                                        // E2E-025
func (h *Harness) DB() *sql.DB
func (h *Harness) ResolveBlock(r avl.Report) (blockID string, ok bool)             // E2E-027
func (h *Harness) Replay(tracePath string, each func(avl.Report, VehicleSnapshot)) // E2E-021
```

Booting the 5A fixture takes the Java harness about 1.5 seconds. If the Go
import is similarly quick, build a fresh harness per test function; that
removes every ordering concern of E2E-030. If it is not, share one harness
per test file and keep the "+ k ms" offsets (section 6, conventions).

The Java scenarios set the engine clock and the report timestamp to the same
value before every injection. A helper that does both, `InjectAt(vehicle,
epochMs, lat, lon, assignment)`, makes the transcribed scenarios one line
per report.

### 5.2 Differential (conformance) testing against the Java reference

The scenarios in sections 6.1 to 6.17 assert properties, not exact
prediction times, because the Java tests they come from assert properties.
Section 6.19 adds exact values recorded from the Java system, but only for a
few short scripted sequences on one trip of one fixture. To find out whether
a Go engine computes the *same* matches and predictions as the Java engine
on real traces, replay identical input through both and compare the outputs.

**What to replay.** The four checked-in GTFS fixtures with their traces
(section 3.1.3), each imported with the trace replayer parameters of E2E-014
and the trace replayer configuration of section 4.

**What to compare.** Compare the state after *each* AVL report, not totals at
the end. One record per report, written as one JSON object per line:

| Field group | Fields | Comparison |
|---|---|---|
| Report | index in the trace, vehicle ID, time | Exact; used as the join key |
| Predictability | predictable flag, assignment ID | Exact |
| Match | trip ID, block ID, stop path index, segment index, at-stop stop ID or none, layover flag | Exact |
| Match geometry | distance along the stop path, distance from the report to the segment | Within 1.0 m |
| Schedule adherence | real-time schedule adherence, effective schedule difference | Within 1 000 ms |
| Arrivals and departures generated by this report | set of (trip ID, stop ID, GTFS stop sequence, arrival or departure); time of each | The set exactly; each time within 1 000 ms |
| Predictions after this report | set of (trip ID, stop ID, GTFS stop sequence, arrival or departure); predicted time of each | The set exactly; each time within 1 000 ms |
| Events generated by this report | list of event types | Exact |

Start with these tolerances and tighten them. Matching decisions are
discrete, so one wrong choice shows up as an exact-field mismatch at a
specific report index, which is easy to investigate. Times are sums of
integer milliseconds and should be reproducible exactly once the geometry
agrees; the 1 000 ms allowance exists for floating-point differences in
distance calculations that the times are computed from.

For the TripUpdates feed, decode both feeds and compare them as data: the
same set of entity IDs; for each entity the same trip ID, route ID, start
date, vehicle ID and schedule relationship; the same sequence of
(stop sequence, stop ID, arrival or departure); each time within 1 second.
Ignore the header timestamp. Byte-for-byte comparison is appropriate only for
the canned-input golden files that `12-realtime-feeds-and-commands.md`
describes (`transitclockApi/src/test/resources/gtfsrt/*.pb`).

**Dealing with the Java replay's non-determinism.** `docs/integration-tests.md`
records that replaying the same trace in separate JVMs produced 2 155, 2 696
and 2 118 stored predictions, and arrival/departure counts that differed by
more than a factor of two. The cause was not established. Candidates that can
be seen in the code:

1. *The database is read before the async writer has finished.*
   `PredictionAccuracyIntegrationTest.setUp()` queries the `Predictions` and
   `ArrivalsDepartures` tables immediately after the replay returns. Nothing
   waits for the writer's queue to drain, so the row counts depend on thread
   timing. This alone could explain varying counts.
2. *Wall-clock inputs.* The import filters calendars against the real clock
   (E2E-013). A stored prediction's creation time is not such an input: it is
   the engine clock, which the replayer sets to each report's time
   (PRED-070). The replayer's optional prediction-accuracy step, however,
   selects predictions whose creation time lies between the real start and
   end of the replay, so for a recorded trace it selects none.
3. *The timeout handler thread* sweeps on a 30-second real-time timer using
   the engine clock (E2E-020 quirk). Two of the traces contain gaps of more
   than two hours, during which a sweep may or may not run before the next
   report is processed.
4. *The host time zone* may change how trace timestamps are read (E2E-005
   quirk).
5. *Unordered collections* in the engine, which `docs/integration-tests.md`
   suspects but did not confirm.

Recommended procedure:

1. Add a *golden recorder* to the Java integration module: an
   `AvlPostProcessor` (the per-report callback the replayer already supports)
   that writes the record described above after every report, reading only
   in-memory state (`VehicleStateManager`, `PredictionDataCache`,
   `StopArrivalDepartureCacheFactory`). It must not read the database. The
   recorder of section 6.19 (`golden/GoldenRecorderTest.java`) prints the
   same kinds of state for scripted reports and can serve as a model.
   Records read from the stop history have no GTFS stop sequence and no
   AVL time in Java (E2E-024 quirk); take the stop sequence from the trip's
   stop path at the record's stop path index.
2. Run it with the JVM option `-Duser.timezone=America/New_York` and note the
   real date of the run, because of candidate 2.
3. Run the same trace five times in separate JVMs and compare the five
   record files. If they are identical, the engine is deterministic at the
   level that matters and the variance was candidate 1; the files are the
   goldens. If they differ, the first differing report index and field
   identify the source; fix it in the Java reference, or exclude that field
   from comparison and say so next to the golden.
4. Check the goldens in under `testdata/golden/<trace>.jsonl` and have the Go
   replay driver (E2E-021) produce the same records and compare them with the
   tolerances above.
5. For feeds, extend the recorder to build a TripUpdates message from the
   prediction cache at a few chosen report indices and store the decoded
   form.

The Go engine itself should be deterministic by construction: one goroutine
processes reports in order during a replay, the clock is injected, and any
iteration over a map that can affect output is done in sorted key order.

### 5.3 Tooling that exists, and what would need to be added

Tooling in the repository today:

| Tool | Path | What it does |
|---|---|---|
| Capture | `tools/wmata_capture/capture.py` | Downloads WMATA's static GTFS once, then polls the GTFS-realtime VehiclePositions feed (default every 30 s). Writes one trace per vehicle, `avl/<route>_<vehicle>.csv`, in the layout of E2E-005. The assignment is the trip's `block_id` from `trips.txt` with type `BLOCK_ID`, or the trip ID with type `TRIP_ID` when the trip has no block. Vehicles with no trip are skipped. Observations are de-duplicated on (vehicle ID, feed timestamp) within one run. Timestamps are written in `America/New_York`. Needs a WMATA API key in the environment variable `WMATA_API_KEY`. |
| Subset | `tools/wmata_capture/subset_gtfs.py` | Cuts a full feed down to one route chosen by `route_short_name`: that route, its trips, their stop times, the stops those reference (and parent stations), the shapes and the calendar rows those trips reference; `agency.txt` and `feed_info.txt` are copied whole. Refuses to overwrite an existing output directory. |
| Detour finder | `tools/wmata_capture/find_detour_candidates.py` | Ranks traces by how detour-like they are: for each point, the smallest great-circle distance to any shape point of the route; a point is off-route beyond 150 m (configurable); a trace is a candidate if it has an off-route run with on-route points before and after it and ends on-route. |
| Replayer | `transitclockIntegration/.../PlaybackModule.java` | E2E-021. Its `main` also prints prediction-accuracy statistics; see candidate 2 in 5.2 for why its accuracy step selects nothing for a recorded trace. |
| Accuracy post-processing | `PlaybackModule.runTrace(..., addPredictionAccuracy = true, ...)` with `named_queries.hbm.xml` | After a replay, joins stored predictions to stored arrivals/departures into the prediction-accuracy table and runs the offline travel-time update over all time (`09-travel-times-and-prediction-accuracy.md`). No test enables it. |
| AVL export | `applications/AvlReportsFromDbToCsv.java` | Writes AVL reports from a database to a trace CSV (`14-operations-and-tooling.md`). |
| Feed golden files | `transitclockApi/src/test/java/.../gtfsRealtime/GoldenFixtureTest.java` | Builds feeds from canned inputs and compares bytes; regenerates the files when run with `-Dgtfsrt.regen=true`. |

The fixture workflow those tools support, as recorded in
`docs/integration-tests.md`:

1. *Capture.* Run the capture for about 12 hours across the morning peak for
   a few routes. The run of 2026-04-23 collected 26 646 rows for 85 vehicles
   on routes D40, A40 and D20 in 1 441 polls.
2. *Select.* Pick one vehicle per purpose: the densest trace with block
   assignments throughout for prediction accuracy (`D40_5506`); a trace with
   a real off-route excursion that ends on-route for the detour test
   (`A40_3151`); `D20_7198` was kept as a spare.
3. *Subset and promote.* Subset the GTFS to the route and copy the subset and
   the chosen trace under `transitclockIntegration/src/test/resources/`.
4. *Update the tests'* path constants.
5. *Record a baseline.* This step is blocked for the prediction-accuracy test
   (AT-E2E-133).

What would need to be added to record goldens from the Java system:

- the golden recorder of 5.2, step 1;
- either a flush operation on the Java async writer, or the discipline of
  recording only from memory;
- a way to pin the import clock in Java, or a note of the recording date
  next to each golden;
- a recorder for the areas the coverage matrix (section 6.18) lists as gaps:
  REST responses, feed contents, events, timeouts, headways and holding
  times.

## 6. Acceptance tests

Conventions for this section:

- Unless a scenario says otherwise, the fixture is WMATA 5A, staged and
  imported as in E2E-010 to E2E-014, and the engine is built as in E2E-015.
- "Inject a report" means: set the engine clock to the report's timestamp,
  then inject the report synchronously (E2E-018). Speed and heading are
  absent on every injected report. The Java tests set the report's source
  label to `test`.
- "+ k ms" is a non-negative offset that exists only because the Java test
  methods of one class share an engine and keep their timestamps distinct.
  Its size depends on the group:
  - In 6.4, 6.5, 6.6 and 6.8 the class adds 1 ms per method, so k is 0 to
    5 ms.
  - In 6.3 k is 0 for the first happy-path method to run. For a later one
    it is 60 000 ms or more for each method run since then, plus 100 ms for
    each happy-path method. In the Java run order it is 0, 180 100 and
    300 200 ms (preamble of 6.3).
  - In 6.7 and 6.11 (the two-stop advance) k is n × 480 001 ms, where n is
    the number of methods of the class that ran earlier: 0, 480 001,
    960 002 or 1 440 003 ms. The preamble of 6.7 says which scenario Java
    observed at which n.

  The assertions hold for every value of k that the Java class can produce.
  With a fresh engine per scenario, k is 0.
- E2E-006, E2E-029, E2E-040 and E2E-041 are requirements on the test suite
  and the build, not on the system under test, and have no scenario of
  their own.
- A scenario asserts exactly what its Java test asserts. Where the Java test
  asserts a property rather than a value, the scenario states the property.
- Every Java pipeline test has a one-sentence note on the regression it
  guards against where the Java source gives one.

### 6.1 Harness and fixtures

#### AT-E2E-001 — The harness produces a running engine

- Covers: E2E-010, E2E-015
- Source: existing test `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/CoreHarnessSmokeTest.java` `coreSingletonIsNotNullAfterBoot()`
- Fixture: WMATA 5A

Given a harness built from the WMATA 5A fixture
When the test asks the harness for its engine
Then the engine exists.

Why it matters: if this fails, no other pipeline scenario can be trusted;
debug here first.

#### AT-E2E-002 — The engine has loaded the imported GTFS

- Covers: E2E-010, E2E-013
- Source: existing test `.../pipelinetests/CoreHarnessSmokeTest.java` `dbConfigExposesLoadedGtfsData()`
- Fixture: WMATA 5A

Given a harness built from the WMATA 5A fixture
When the test reads the engine's loaded configuration
Then the configuration exists
And it contains at least one route
And it contains at least one block.

#### AT-E2E-003 — Setting the engine clock is read back exactly

- Covers: E2E-016
- Source: existing test `.../pipelinetests/CoreHarnessSmokeTest.java` `setNowRoundTripsThroughClock()`
- Fixture: WMATA 5A

Given a harness built from the WMATA 5A fixture
When the engine clock is set to 1713974400000 (2024-04-24T16:00:00Z)
Then reading the engine clock returns 1713974400000.

Note: the Java comment beside the constant says `2024-04-24T12:00:00Z`. The
constant is 16:00:00Z, which is 12:00:00 in `America/New_York`. The number
is what the test uses.

#### AT-E2E-004 — Calendar rewrite replaces the end date on every data row

- Covers: E2E-012
- Source: existing test `.../pipelinetests/CoreHarnessCalendarRewriteTest.java` `canonicalFormatRewritesEndDateOnEveryDataRow()`

Given a file `calendar.txt` with exactly these three lines:

```
service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,end_date
13,0,0,0,0,0,0,0,20160327,20180618
14,1,1,1,1,1,0,0,20160327,20180618
```

When the calendar rewrite is applied
Then the output has exactly these three lines:

```
service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,end_date
13,0,0,0,0,0,0,0,20160327,20500101
14,1,1,1,1,1,0,0,20160327,20500101
```

#### AT-E2E-005 — Calendar rewrite fails loudly on a short row

- Covers: E2E-012
- Source: existing test `.../pipelinetests/CoreHarnessCalendarRewriteTest.java` `malformedRowWithTooFewColumnsCausesLoudFailure()`

Given a file `calendar.txt` with exactly these two lines, the second having 9
fields:

```
service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,end_date
13,0,0,0,0,0,0,0,20160327
```

When the calendar rewrite is applied
Then it fails with an input/output error
And the error message contains `calendar.txt`
And the error message contains `line 2`.

Why it matters: a row passed through unchanged would keep its stale end date,
the import would drop its trips, and the failure would surface far from its
cause.

#### AT-E2E-006 — Calendar rewrite tolerates a trailing empty line

- Covers: E2E-012
- Source: existing test `.../pipelinetests/CoreHarnessCalendarRewriteTest.java` `emptyDataRowsArePreservedVerbatim()`

Given a file `calendar.txt` with these three lines, the third being empty:

```
service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,end_date
13,0,0,0,0,0,0,0,20160327,20180618

```

When the calendar rewrite is applied
Then it does not fail
And the output contains the line `13,0,0,0,0,0,0,0,20160327,20500101`.

#### AT-E2E-007 — The imported 5A fixture has the identities the scenarios rely on

- Covers: E2E-001, E2E-010, E2E-013, E2E-017
- Source: fixture `transitclockIntegration/src/test/resources/gtfs/5A/` (`agency.txt`, `routes.txt`, `stops.txt`, `trips.txt`, `calendar.txt`); each line is also implied by a later scenario, named in brackets
- Fixture: WMATA 5A

Given a harness built from the WMATA 5A fixture
When the test reads the engine's loaded configuration
Then the agency time zone is `America/New_York`
And there is exactly one route, with ID `5A` and short name `5A` [AT-E2E-032, AT-E2E-055]
And a stop with ID `14253` exists at (38.953562, -77.447485) [AT-E2E-030]
And trip `868588900` exists and belongs to a block with ID `SE-08` [AT-E2E-011]
And with the engine clock at 1466437800000 (2016-06-20 11:50:00 EDT, a Monday) the running service IDs include `8` [AT-E2E-010].

### 6.2 Resolving an assignment to a block

Source class: `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/BlockAssignerBehaviorTest.java`.
Behaviour specified in `06-matching.md`, resolving an assignment to a block.

These scenarios do not process the report. They ask the engine which block,
if any, the report's assignment resolves to (E2E-027). Every report in this
group has vehicle time 1466437800000 (2016-06-20 11:50:00 EDT) and location
(38.953562, -77.447485).

Why the group matters: assignment resolution runs for every AVL report. If
it broke, every vehicle would silently become unpredictable while a single
happy-path check could still pass.

#### AT-E2E-010 — A block ID assignment resolves to that block

- Covers: E2E-027
- Source: existing test `BlockAssignerBehaviorTest.java` `blockIdAssignmentResolvesToKnownBlock()`

Given the engine clock is 1466437800000
And an AVL report for vehicle `v-bid` with assignment `SE-08` of type `BLOCK_ID`
When the report's assignment is resolved
Then a block is returned
And its ID is `SE-08`.

#### AT-E2E-011 — A trip ID assignment resolves to the trip's block

- Covers: E2E-027
- Source: existing test `BlockAssignerBehaviorTest.java` `tripIdAssignmentResolvesToContainingBlock()`

Given the engine clock is 1466437800000
And an AVL report for vehicle `v-tid` with assignment `868588900` of type `TRIP_ID`
When the report's assignment is resolved
Then a block is returned
And its ID is `SE-08`.

#### AT-E2E-012 — A trip short name assignment resolves to the trip's block

- Covers: E2E-027
- Source: existing test `BlockAssignerBehaviorTest.java` `tripShortNameAssignmentResolvesToContainingBlock()`

Given the engine clock is 1466437800000
And an AVL report for vehicle `v-tsn` with assignment `868588900` of type `TRIP_SHORT_NAME`
When the report's assignment is resolved
Then a block is returned
And its ID is `SE-08`.

The 5A `trips.txt` has no `trip_short_name` column, so the short name of
trip `868588900` is `868588900`.

#### AT-E2E-013 — A route ID assignment does not resolve to a block

- Covers: E2E-027
- Source: existing test `BlockAssignerBehaviorTest.java` `routeIdAssignmentDoesNotResolveToBlock()`

Given the engine clock is 1466437800000
And an AVL report for vehicle `v-rid` with assignment `5A` of type `ROUTE_ID`
When the report's assignment is resolved
Then no block is returned.

Why it matters: if a route assignment produced a block, vehicles assigned to
a route would be matched to a block and prediction semantics would change.

#### AT-E2E-014 — A report with no assignment resolves to no block

- Covers: E2E-027
- Source: existing test `BlockAssignerBehaviorTest.java` `unassignedReportProducesNoBlock()`

Given an AVL report for vehicle `v-unset` with no assignment (type `UNSET`)
When the report's assignment is resolved
Then no block is returned.

The Java test does not set the engine clock in this scenario.

#### AT-E2E-015 — An unknown block ID resolves to no block, without an error

- Covers: E2E-027
- Source: existing test `BlockAssignerBehaviorTest.java` `invalidBlockIdProducesNoBlock()`

Given the engine clock is 1466437800000
And an AVL report for vehicle `v-bad-bid` with assignment `DOES-NOT-EXIST` of type `BLOCK_ID`
When the report's assignment is resolved
Then no block is returned
And no error is raised.

#### AT-E2E-016 — An unknown trip ID resolves to no block, without an error

- Covers: E2E-027
- Source: existing test `BlockAssignerBehaviorTest.java` `invalidTripIdProducesNoBlock()`

Given the engine clock is 1466437800000
And an AVL report for vehicle `v-bad-tid` with assignment `DOES-NOT-EXIST` of type `TRIP_ID`
When the report's assignment is resolved
Then no block is returned
And no error is raised.

#### AT-E2E-017 — The route-assignment query returns an ID only for route assignments

- Covers: E2E-027
- Source: existing test `BlockAssignerBehaviorTest.java` `getRouteIdAssignmentReturnsIdOnlyForRouteIdType()`

Given an AVL report for vehicle `v-ret-route` with assignment `5A` of type `ROUTE_ID`
And an AVL report for vehicle `v-ret-block` with assignment `SE-08` of type `BLOCK_ID`
When the route-assignment query is applied to each report
Then for `v-ret-route` it returns `5A`
And for `v-ret-block` it returns nothing.

Why it matters: a block ID must not be reported as if it were a route ID.
The Java test does not set the engine clock in this scenario.

### 6.3 AVL processing and vehicle state

Source class: `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/AvlProcessorBehaviorTest.java`.
Behaviour specified in `06-matching.md`, entry point and housekeeping, the
top-level decision for one report, and making a vehicle unpredictable.

Locations used in this group:

| Name | Latitude, longitude | What it is |
|---|---|---|
| Near route | 38.953562, -77.447485 | The coordinates of stop `14253` |
| Far off route | 47.6062, -122.3321 | Seattle; nowhere near any 5A path |

Times used in this group. The Java class keeps one counter for all its
methods. It starts at 1462459500000 (2016-05-05 10:45:00 EDT) and a setup
step adds 60 000 ms before each method; some methods add a further 1 000 ms
or 30 000 ms, as their scenarios show. A method that needs the happy path
then moves the counter to the larger of its current value and
1466437800000 (2016-06-20 11:50:00 EDT), plus 100 ms. A method that does not
need the happy path therefore runs either on 2016-05-05 shortly after 10:46
EDT or on 2016-06-20 a few minutes after 11:50 EDT, depending on what ran
before it. Its assertions hold in both cases.

JUnit 4 runs the methods of a class in a fixed order derived from a hash of
each method's name. For this class the order is AT-E2E-023, 026, 028, 025,
020, 021, 024, 022, 027. In that order the first three run on 2016-05-05;
AT-E2E-025 is the first happy-path method and runs at 1466437800100 (k = 0);
AT-E2E-020, 021 and 022 run on 2016-06-20 at 1466437860100, 1466437920100
and 1466438040200; and AT-E2E-024 and AT-E2E-027 run with k = 180 100 ms and
k = 300 200 ms. The scenarios below give the time for the case where the
method runs first: T0 = 1462459560000 (2016-05-05 10:46:00 EDT) for the
methods that do not need the happy path, and k = 0 for those that do.

#### AT-E2E-020 — The engine remembers the most recent AVL report

- Covers: E2E-018, E2E-030
- Source: existing test `AvlProcessorBehaviorTest.java` `lastAvlReportIsUpdatedAfterProcessing()`

Given the engine clock is 1462459560000
And no report with a later timestamp has been processed by this engine
When a report is injected for vehicle `v-lastavl` at (38.953562, -77.447485) with time 1462459560000 and no assignment
Then the engine's "last AVL report" exists
And its vehicle ID is `v-lastavl`.

#### AT-E2E-021 — An unassigned report far from every route leaves the vehicle unpredictable

- Covers: E2E-018, E2E-022
- Source: existing test `AvlProcessorBehaviorTest.java` `unassignedReportFarFromAnyRouteProducesUnpredictableVehicle()`

Given the engine clock is 1462459560000
When a report is injected for vehicle `v-offroute` at (47.6062, -122.3321) with time 1462459560000 and no assignment
Then a state snapshot exists for `v-offroute`
And the vehicle is not predictable
And the vehicle has no match
And the vehicle ID of the latest AVL report on the snapshot is `v-offroute`.

Why it matters: the report must still be remembered so that timeout handling
works, and "no match" must be distinguishable from "never attempted".

#### AT-E2E-022 — A report with an unknown block ID leaves the vehicle unpredictable

- Covers: E2E-018, E2E-022
- Source: existing test `AvlProcessorBehaviorTest.java` `reportWithInvalidBlockAssignmentProducesUnpredictableVehicle()`

Given the engine clock is 1462459560000
When a report is injected for vehicle `v-badblock` at (38.953562, -77.447485) with time 1462459560000 and assignment `DOES-NOT-EXIST` of type `BLOCK_ID`
Then processing completes without an error
And a state snapshot exists for `v-badblock`
And the vehicle is not predictable.

#### AT-E2E-023 — Two reports for one vehicle update one state

- Covers: E2E-018, E2E-022
- Source: existing test `AvlProcessorBehaviorTest.java` `processingTwoReportsForSameVehicleUpdatesTheSameState()`

Given the engine clock is 1462459560000
And a report has been injected for vehicle `v-sequence` at (38.953562, -77.447485) with time 1462459560000 and no assignment
When the engine clock is set to 1462459590000 (30 000 ms later)
And a report is injected for vehicle `v-sequence` at (38.953662, -77.447385) with time 1462459590000 and no assignment
Then the vehicle still has a single state record
And the time of the latest AVL report on its snapshot is 1462459590000.

The Java test asserts that the state object returned after the second report
is the identical object returned after the first. In Go, assert that there
is one state per vehicle ID and that it reflects the second report.

#### AT-E2E-024 — A report at the first stop of an active block makes the vehicle predictable

- Covers: E2E-018, E2E-019, E2E-022
- Source: existing test `AvlProcessorBehaviorTest.java` `reportAtFirstStopOfActiveBlockProducesPredictableVehicle()`

Given the engine clock is 1466437800100 + k ms (2016-06-20 11:50:00.100 EDT)
When a report is injected for vehicle `v-happy` at (38.953562, -77.447485) with that time and assignment `SE-08` of type `BLOCK_ID`
Then a state snapshot exists for `v-happy`
And the vehicle is predictable
And the vehicle has a match
And the vehicle's assignment ID is `SE-08`.

Why it matters: this is the scenario that exercises the full predictable
branch of AVL processing. If it fails, the matching pipeline has regressed,
and scenarios that only assert "not predictable" would silently pass. It
also fails if the harness applies the queue's checks to an injected report
(E2E-019): since 2026-06-18 the report has been more than 10 × 365 days
older than the real clock.

#### AT-E2E-025 — A trip ID assignment also makes the vehicle predictable

- Covers: E2E-018, E2E-022
- Source: existing test `AvlProcessorBehaviorTest.java` `reportWithTripIdAssignmentProducesPredictableVehicle()`

Given the engine clock is 1466437800100 + k ms
When a report is injected for vehicle `v-happy-tid` at (38.953562, -77.447485) with that time and assignment `868588900` of type `TRIP_ID`
Then a state snapshot exists for `v-happy-tid`
And the vehicle is predictable
And the vehicle has a match
And the vehicle's assignment ID is `SE-08`.

The assignment ID on the state is the block ID that the trip resolved to,
not the trip ID the report carried.

#### AT-E2E-026 — Caching a report without processing updates state and does not match

- Covers: E2E-020, E2E-022
- Source: existing test `AvlProcessorBehaviorTest.java` `cacheAvlReportWithoutProcessingUpdatesStateButDoesNotMatch()`

Given the engine clock is 1462459561000 (T0 + 1 000 ms)
When a report for vehicle `v-cache-only` at (38.953562, -77.447485) with time 1462459561000 and no assignment is cached without processing
Then a state snapshot exists for `v-cache-only`
And the snapshot has a latest AVL report
And that report's vehicle ID is `v-cache-only`
And that report's time is 1462459561000
And the vehicle is not predictable
And the vehicle has no match.

#### AT-E2E-027 — Making a predictable vehicle unpredictable clears its match

- Covers: E2E-020, E2E-022
- Source: existing test `AvlProcessorBehaviorTest.java` `makeVehicleUnpredictableClearsMatchOnPredictableVehicle()`

Given the engine clock is 1466437800100 + k ms
And a report has been injected for vehicle `v-unwind` at (38.953562, -77.447485) with that time and assignment `SE-08` of type `BLOCK_ID`
And the vehicle is predictable (setup assumption, asserted)
When the vehicle `v-unwind` is made unpredictable with description `behavior-test-triggered unwind` and event type `Assignment Changed`
Then the vehicle still has the same single state record
And the vehicle is not predictable
And the vehicle has no match.

#### AT-E2E-028 — A schedule-based-predictions report does not advance the "last AVL report" time

- Covers: E2E-018, E2E-030
- Source: existing test `AvlProcessorBehaviorTest.java` `schedBasedPredsReportDoesNotUpdateLastRegularReport()`

Given the engine clock is 1462459561000 (T0 + 1 000 ms)
And a report has been injected for vehicle `v-regular` at (38.953562, -77.447485) with time 1462459561000 and no assignment
And the engine's "last AVL report" time is 1462459561000 (asserted)
When the engine clock is set to 1462459591000 (30 000 ms later)
And a report is injected for vehicle `v-schedbased` at (38.953562, -77.447485) with time 1462459591000 and assignment `SE-08` of type `BLOCK_FOR_SCHED_BASED_PREDS`
Then the engine's "last AVL report" time is still 1462459561000.

Why it matters: schedule-based reports are synthetic. They exist to produce
predictions for runs with no real vehicle. The "last AVL report" time drives
the monitor that checks whether the AVL feed is up
(`14-operations-and-tooling.md`, AVL feed monitor), so they must not move it.

### 6.4 Matching

Source class: `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/MatchingBehaviorTest.java`.
Behaviour specified in `06-matching.md`, spatial matching, temporal
matching, and real-time schedule adherence.

Every scenario in this group has the same setup, called *the happy-path
report* below: the engine clock is set to 1466437800000 + k ms (2016-06-20
11:50:00 EDT; the Java class uses k = 0 to 5, one per method, in run order),
and one report is injected for the scenario's vehicle at
(38.953562, -77.447485), the coordinates of stop `14253`, with that time and
assignment `SE-08` of type `BLOCK_ID`.

Why the group matters: "the vehicle is predictable" is a coarse signal. A
matcher that snaps to the wrong segment, picks the wrong trip, or loses
adherence information would leave that signal true while breaking
predictions.

#### AT-E2E-030 — A vehicle at the first stop's coordinates is matched as at that stop

- Covers: E2E-022
- Source: existing test `MatchingBehaviorTest.java` `matchAtFirstStopReportsAtStopIndicator()`

Given the happy-path report for vehicle `v-match-atstop`
When the test reads the vehicle's match
Then the match exists
And the match is marked at-stop
And the at-stop information exists
And its stop ID is `14253`.

Why it matters: if the at-stop threshold drifted, the system would predict a
future arrival at a stop where the vehicle is still standing.

#### AT-E2E-031 — The stop path index is 0 at the beginning of the trip

- Covers: E2E-022
- Source: existing test `MatchingBehaviorTest.java` `matchStopPathIndexIsZeroAtBeginningOfTrip()`

Given the happy-path report for vehicle `v-match-spi0`
When the test reads the vehicle's match
Then the match exists
And its stop path index is 0.

Why it matters: an off-by-one in trip iteration would skip the first stop.

#### AT-E2E-032 — The match carries its trip, block and route

- Covers: E2E-022
- Source: existing test `MatchingBehaviorTest.java` `matchCarriesTripAndBlockReferences()`

Given the happy-path report for vehicle `v-match-refs`
When the test reads the vehicle's match
Then the match exists
And the match has a trip whose ID is `868588900`
And the match has a block whose ID is `SE-08`
And the match has a route whose ID is `5A`.

Why it matters: every later stage uses these references; if they were
missing the vehicle would be formally predictable and nothing else would
work.

#### AT-E2E-033 — The distance to the matched segment is within the configured maximum

- Covers: E2E-022, E2E-028
- Source: existing test `MatchingBehaviorTest.java` `matchDistanceIsWithinMaxDistanceFromSegmentConfig()`

Given the happy-path report for vehicle `v-match-dist`
When the test reads the vehicle's match
Then the match exists
And the match's distance from the AVL location to the matched segment is less than or equal to the effective value of `transitclock.core.maxDistanceFromSegment` (60.0 m by default; the Java test asserts ≤; the matcher's own rules are MATCH-101, MATCH-104 and MATCH-105).

#### AT-E2E-034 — A matched vehicle has a schedule adherence value

- Covers: E2E-022
- Source: existing test `MatchingBehaviorTest.java` `vehicleStateCarriesScheduleAdherenceAfterMatch()`

Given the happy-path report for vehicle `v-match-adh`
When the test reads the vehicle's state
Then the vehicle's real-time schedule adherence exists.

Why it matters: without it the user interface cannot show on-time or late
status, and API clients that filter on adherence get wrong results.

#### AT-E2E-035 — The projected location is close to the reported location

- Covers: E2E-022, E2E-028
- Source: existing test `MatchingBehaviorTest.java` `matchLocationProjectsCloseToReportedLocation()`

Given the happy-path report for vehicle `v-match-proj`
When the test reads the vehicle's match and latest AVL report
Then the match exists
And the match has a projected location
And the distance between the projected location and the reported location, computed with the engine's own distance function (`03-utilities.md`, geometry), is less than or equal to the effective value of `transitclock.core.maxDistanceFromSegment` (as above).

### 6.5 Schedule adherence

Source class: `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/ScheduleAdherenceBehaviorTest.java`.
Behaviour specified in `06-matching.md`, real-time schedule adherence.

Each scenario injects one report at stop `14253`, (38.953562, -77.447485),
with assignment `SE-08` of type `BLOCK_ID`, at an offset from 1466438100000
(2016-06-20 11:55:00 EDT), the scheduled departure of trip `868588900` from
that stop. The Java class adds k = 0, 1 or 2 ms in run order.

Sign convention: positive adherence is ahead of schedule, negative is
behind. A vehicle waiting at the first stop of its trip before the scheduled
departure is treated as on time, not early.

The slack in these scenarios is 90 000 ms. The Java source gives the reason:
the scheduled-time lookup rounds, and the projected position on the path can
differ from the published stop coordinates by several seconds of travel, so
exact equality is not reliable.

The Java class comment says it covers only the on-time and late cases
because a mid-trip early case "collides with `allowableEarlySeconds=180`"
without several warm-up reports, and comparing two vehicles collides with
exclusive block assignment. The only parameter set to 180 in the test
configuration is `transitclock.autoBlockAssigner.allowableEarlySeconds`;
`transitclock.core.allowableEarlySeconds` is at its default of 900. Which
limit the comment's author hit is not established (Open questions, item 4).

#### AT-E2E-040 — A vehicle at the origin at the scheduled departure time is on time

- Covers: E2E-022
- Source: existing test `ScheduleAdherenceBehaviorTest.java` `onTimeVehicleAtOriginReportsNearZeroAdherence()`

Given the engine clock is 1466438100000 + k ms
When a report is injected for vehicle `v-sched-ontime` at (38.953562, -77.447485) with that time and assignment `SE-08` of type `BLOCK_ID`
Then the vehicle is predictable (precondition, asserted)
And the vehicle's real-time schedule adherence exists
And its absolute value is less than or equal to 90 000 ms.

#### AT-E2E-041 — A vehicle still at the origin 2 minutes after scheduled departure is late

- Covers: E2E-022
- Source: existing test `ScheduleAdherenceBehaviorTest.java` `mildlyLateVehicleAtOriginReportsNegativeAdherence()`

Given the engine clock is 1466438220000 + k ms (2016-06-20 11:57:00 EDT; 1466438100000 + 120 000)
When a report is injected for vehicle `v-sched-late-2` at (38.953562, -77.447485) with that time and assignment `SE-08` of type `BLOCK_ID`
Then the vehicle is predictable (precondition, asserted)
And the vehicle's real-time schedule adherence exists
And it is negative
And its absolute value is greater than 90 000 ms.

#### AT-E2E-042 — Late adherence approximates the size of the delay

- Covers: E2E-022
- Source: existing test `ScheduleAdherenceBehaviorTest.java` `lateAdherenceApproximatesDelayMagnitude()`

Given the engine clock is 1466438400000 + k ms (2016-06-20 12:00:00 EDT; 1466438100000 + 300 000)
When a report is injected for vehicle `v-sched-late-5` at (38.953562, -77.447485) with that time and assignment `SE-08` of type `BLOCK_ID`
Then the vehicle is predictable (precondition, asserted)
And the vehicle's real-time schedule adherence exists
And it is between -390 000 ms and -210 000 ms inclusive (-300 000 ± 90 000).

### 6.6 Progression along a trip

Source class: `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/VehicleProgressionBehaviorTest.java`.
Behaviour specified in `06-matching.md`, continuing an existing match, and
in `07-arrivals-departures-headways-holding.md` and
`08-prediction-generation.md`.

Every scenario in this group has the same setup, called *the three-stop
progression* below. With B = 1466438100000 + k ms (2016-06-20 11:55:00 EDT;
the Java class uses a distinct small k per method), three reports are
injected for the scenario's vehicle, all with assignment `SE-08` of type
`BLOCK_ID`, the engine clock being set to each report's time first:

| Report | Time | Local time | Location | Stop there | GTFS stop sequence |
|---|---|---|---|---|---|
| 1 | B | 11:55:00 | 38.953562, -77.447485 | `14253` | 1 |
| 2 | B + 480 000 | 12:03:00 | 38.951704, -77.383009 | `13056` | 4 |
| 3 | B + 2 097 000 | 12:29:57 | 38.896633, -77.071622 | `14078` | 6 |

The times are the scheduled times of trip `868588900` at those stops, so the
vehicle is on schedule throughout. After each report the test records the
match's stop path index and trip ID. The setup itself asserts that the
vehicle has a state and a match after each of the three reports.

Why the first report is at 11:55 and not 11:50: at 11:50 the vehicle would
be five minutes early at the origin, and the matcher's handling of a vehicle
waiting at a terminal would enter the result. Starting at the scheduled
departure makes the scenarios independent of that policy.

Why the group matters: single-report scenarios cannot show that the matcher
keeps following one vehicle along one trip.

#### AT-E2E-050 — The vehicle stays predictable across three reports

- Covers: E2E-018, E2E-022
- Source: existing test `VehicleProgressionBehaviorTest.java` `vehicleRemainsPredictableAcrossAllThreeReports()`

Given the three-stop progression for vehicle `v-prog-pred`
When the test reads the vehicle's state after the third report
Then the vehicle is predictable
And a stop path index was recorded after each of the three reports.

#### AT-E2E-051 — The stop path index never decreases and ends beyond the first stop

- Covers: E2E-022
- Source: existing test `VehicleProgressionBehaviorTest.java` `stopPathIndexAdvancesMonotonicallyAcrossReports()`

Given the three-stop progression for vehicle `v-prog-spi`
When the test compares the stop path indices recorded after reports 1, 2 and 3
Then the index after report 1 is 0
And the index after report 3 is greater than the index after report 1
And the index after report 2 is greater than or equal to the index after report 1
And the index after report 3 is greater than or equal to the index after report 2.

Why it matters: a matcher that jumped backwards, or stayed at index 0, would
fail here. The Java test does not assert the exact indices after reports 2
and 3. Stops `13056` and `14078` end stop paths 1 and 2 of the trip
(AT-E2E-150); see Open questions, item 2.

#### AT-E2E-052 — The vehicle stays on one trip

- Covers: E2E-022
- Source: existing test `VehicleProgressionBehaviorTest.java` `tripReferenceStaysOnSingleTripThroughProgression()`

Given the three-stop progression for vehicle `v-prog-trip`
When the test reads the trip IDs recorded after reports 1, 2 and 3
Then each of the three is `868588900`.

Why it matters: a matcher that hopped to a different trip mid-progression
would corrupt arrival/departure and prediction data with wrong trip IDs.

#### AT-E2E-053 — Arrival and departure records accumulate

- Covers: E2E-024
- Source: existing test `VehicleProgressionBehaviorTest.java` `multipleArrivalDepartureRecordsAccumulateAsVehicleProgresses()`

Given the three-stop progression for vehicle `v-prog-ad`
When the test reads the stop histories of stops `14253`, `13056` and `14078` for the service day containing the time of report 3
Then the number of records across the three histories whose vehicle ID is `v-prog-ad` is at least 2.

#### AT-E2E-054 — No prediction remains for the first stop after the vehicle has passed it

- Covers: E2E-022, E2E-023
- Source: existing test `VehicleProgressionBehaviorTest.java` `predictionsDoNotIncludeAlreadyPassedFirstStop()`

Given the three-stop progression for vehicle `v-prog-prune`
When the test reads the vehicle's predictions after the third report
Then none of them has both trip ID `868588900` and stop ID `14253`.

The Java test reads the prediction list without checking that it exists, so
an absent list fails the test: after the third report the list MUST be
present. Why it matters: predictions for stops already passed must be
dropped.

#### AT-E2E-055 — The route is still 5A at the end of the progression

- Covers: E2E-022
- Source: existing test `VehicleProgressionBehaviorTest.java` `routeShortNameStaysStableAcrossProgression()`

Given the three-stop progression for vehicle `v-prog-route`
When the test reads the vehicle's match after the third report
Then the match exists
And the match has a route
And the route's short name is `5A`.

### 6.7 Arrivals and departures

Source class: `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/ArrivalDepartureBehaviorTest.java`.
Behaviour specified in `07-arrivals-departures-headways-holding.md`.

Every scenario in this group has the same setup, called *the two-stop
advance* below. With T1 = 1466437800000 + k ms (2016-06-20 11:50:00 EDT when
k is 0) and T2 = T1 + 480 000 ms (11:58:00 EDT when k is 0), two reports are
injected for the scenario's vehicle, both with assignment `SE-08` of type
`BLOCK_ID`, the engine clock being set to each report's time first:

| Report | Time | Location | Stop there |
|---|---|---|---|
| 1 | T1 | 38.953562, -77.447485 | `14253` |
| 2 | T2 | 38.951704, -77.383009 | `13056` |

The first report alone produces no arrival or departure: with no earlier
match, the rule for a first match (`07-arrivals-departures-headways-holding.md`)
applies, and its conditions are not met here. The second report makes the engine compare the two
matches and record a departure from `14253` and an arrival at `13056`.

The offset k. The Java helper takes T1 from a counter shared by the class
and then moves the counter to T2 + 1, so each method starts 480 001 ms after
the one before it: k = n × 480 001 ms for the n-th method to run (n from 0).
Only the first method runs at 11:50:00; the others have their first report
at 11:58:00.001, 12:06:00.002 and 12:14:00.003, when the vehicle is 3, 11 and
19 minutes past its scheduled departure from stop `14253` and the previous
method's vehicle still holds block `SE-08`. JUnit 4 runs the methods of a
class in a fixed order derived from a hash of each method's name. For this
class that order is AT-E2E-063, AT-E2E-062, AT-E2E-061, AT-E2E-060 (n = 0, 1,
2, 3), and for the class of section 6.11 it is AT-E2E-091, AT-E2E-092,
AT-E2E-090, AT-E2E-093. So the Java system was observed at k = 0 only for
AT-E2E-063 and AT-E2E-091. The other six scenarios are expected to hold at
k = 0 as well, since the same two reports are processed, but that follows
from the rules of `07-arrivals-departures-headways-holding.md`, not from a
Java observation. A Go suite that shares one engine per group SHOULD use the
Java order and offsets; a suite with a fresh engine per scenario uses k = 0.

Note: the Java class comment calls `868588900` "block SE-08's first trip".
On service `8` it is the block's second trip (section 3.1.1). The assertions
do not depend on that.

#### AT-E2E-060 — After advancing, the vehicle is predictable and has a previous match

- Covers: E2E-022
- Source: existing test `ArrivalDepartureBehaviorTest.java` `advancingVehicleRemainsPredictableWithNewerMatch()`

Given the two-stop advance for vehicle `v-ad-pre`
When the test reads the vehicle's state
Then the vehicle is predictable
And the vehicle has a previous match.

Why it matters: arrival/departure generation compares the previous match
with the current one; without a previous match nothing is generated.

#### AT-E2E-061 — A departure from the first stop is recorded

- Covers: E2E-024
- Source: existing test `ArrivalDepartureBehaviorTest.java` `advancingVehicleLogsDepartureAtFirstStop()`

Given the two-stop advance for vehicle `v-ad-depart`
When the test reads the stop history of stop `14253` for the service day containing T2
Then the history is not empty
And it contains a record whose vehicle ID is `v-ad-depart` and which is a departure.

#### AT-E2E-062 — An arrival at the next stop is recorded

- Covers: E2E-024
- Source: existing test `ArrivalDepartureBehaviorTest.java` `advancingVehicleLogsArrivalAtNextStop()`

Given the two-stop advance for vehicle `v-ad-arrive`
When the test reads the stop history of stop `13056` for the service day containing T2
Then the history is not empty
And it contains a record whose vehicle ID is `v-ad-arrive` and which is an arrival.

#### AT-E2E-063 — Records carry the block, stop, trip and direction

- Covers: E2E-024
- Source: existing test `ArrivalDepartureBehaviorTest.java` `generatedRecordsCarryCorrectBlockAndTripMetadata()`

Given the two-stop advance for vehicle `v-ad-meta`
When the test takes, from the stop history of stop `14253` for the service day containing T2, the first record whose vehicle ID is `v-ad-meta`
Then such a record exists
And its block ID is `SE-08`
And its stop ID is `14253`
And its trip ID is `868588900`
And its direction ID is `0`.

The Java test does not assert the route ID, route short name or service ID
of the record (E2E-024 quirk).

### 6.8 Predictions

Source class: `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/PredictionGeneratorBehaviorTest.java`.
Behaviour specified in `08-prediction-generation.md`.

Every scenario in this group uses the happy-path report of section 6.4: one
report at (38.953562, -77.447485) with time 1466437800000 + k ms (2016-06-20
11:50:00 EDT) and assignment `SE-08` of type `BLOCK_ID`.

"Predictions for the vehicle at a stop" means: the result of the per-stop
lookup of E2E-023 for route `5A`, no direction, and that stop, flattened
across destinations and filtered to the scenario's vehicle ID.

The prediction horizon is 45 minutes
(`transitclock.core.maxPredictionsTimeSecs`, default 2700). Trip `868588900`
is scheduled at stops `15241` and `17201` at 12:42:50 and 12:43:00, more than
45 minutes after 11:50, so the scenarios assert only on stops `14253` and
`14078`.

#### AT-E2E-070 — A predictable vehicle has predictions on its state

- Covers: E2E-022, E2E-023
- Source: existing test `PredictionGeneratorBehaviorTest.java` `happyPathMatchPopulatesVehicleStatePredictions()`

Given the happy-path report for vehicle `v-preds-vs`
When the test reads the vehicle's state
Then the vehicle is predictable
And the vehicle's prediction list exists
And it is not empty.

#### AT-E2E-071 — The per-stop lookup returns a prediction for the first stop

- Covers: E2E-023
- Source: existing test `PredictionGeneratorBehaviorTest.java` `happyPathMatchPopulatesPredictionDataCacheForFirstStop()`

Given the happy-path report for vehicle `v-preds-cache-first`
When the test reads the predictions for the vehicle at stop `14253`
Then there is at least one.

Why it matters: the per-stop lookup is the store the public API reads. A
vehicle could have predictions on its own state while the public store
stayed empty.

#### AT-E2E-072 — No prediction is earlier than the report it came from

- Covers: E2E-022, E2E-023
- Source: existing test `PredictionGeneratorBehaviorTest.java` `predictionTimesAreInTheFutureRelativeToAvlClock()`

Given the happy-path report for vehicle `v-preds-future`, with time T
When the test reads the vehicle's predictions
Then the list is not empty
And every prediction's predicted time is greater than or equal to T.

#### AT-E2E-073 — Predictions carry the block, route and vehicle

- Covers: E2E-023
- Source: existing test `PredictionGeneratorBehaviorTest.java` `predictionsCarryExpectedTripAndRouteMetadata()`

Given the happy-path report for vehicle `v-preds-meta`
When the test reads the vehicle's predictions
Then the list is not empty
And every prediction's block ID is `SE-08`
And every prediction's route short name is `5A`
And every prediction's vehicle ID is `v-preds-meta`.

#### AT-E2E-074 — Predictions cover the in-horizon stops of the current trip

- Covers: E2E-023
- Source: existing test `PredictionGeneratorBehaviorTest.java` `predictionsCoverInHorizonStopsOfCurrentTrip()`

Given the happy-path report for vehicle `v-preds-coverage`
When the test collects the distinct stop IDs of the vehicle's predictions whose trip ID is `868588900`
Then the collection contains `14253`
And the collection contains `14078`.

Why it matters: an off-by-one or early termination in the generator's walk
along the trip would drop a stop. The Java test does not assert on stop
`13056`, and does not assert the absence of `15241` and `17201`.

#### AT-E2E-075 — Both arrival and departure predictions are produced

- Covers: E2E-023
- Source: existing test `PredictionGeneratorBehaviorTest.java` `bothArrivalAndDeparturePredictionsArePresentOnActiveTrip()`

Given the happy-path report for vehicle `v-preds-arrdep`
When the test reads the vehicle's predictions whose trip ID is `868588900`
Then at least one of them is an arrival prediction
And at least one of them is a departure prediction.

Why it matters: a regression that emitted only one kind would leave "next
departure" or "next arrival" displays empty.

### 6.9 The results stage

Source class: `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/MatchProcessorBehaviorTest.java`.
Behaviour specified in `07-arrivals-departures-headways-holding.md`,
post-match sequence.

The *results stage* is the step that runs after a report has been matched.
It generates predictions, arrivals and departures, and headways from the
vehicle's current match and stores them. In Java it is
`MatchProcessor.generateResultsOfMatch(vehicleState)`, and these tests call
it directly, a second time, on a state they have altered. A Go port may
expose an equivalent test entry point, or may fold AT-E2E-078 and AT-E2E-079
into assertions made directly after injection (section 3.3, table of
reach-ins).

The setup called *a matched vehicle* below is: with W = the larger of the
test class's own time counter (the last W it used; 0 at first) and
1466437800000, plus 1 000 ms (1466437801000,
2016-06-20 11:50:01 EDT, when run first), set the engine clock to W and
inject a report at (38.953562, -77.447485) with time W and assignment
`SE-08` of type `BLOCK_ID`; the setup asserts that the vehicle has a state,
is predictable and has a match.

#### AT-E2E-076 — The results stage is a single shared component

- Covers: E2E-034
- Source: existing test `MatchProcessorBehaviorTest.java` `getInstance_returnsSameSingleton()`

Given a harness built from the WMATA 5A fixture
When the test obtains the results-stage component twice
Then it exists
And both times it is the same instance.

This asserts a Java singleton. It has no meaning in a Go design that
satisfies E2E-032. Keep the scenario only if the Go engine exposes the
results stage as an object; then assert that one engine has one.

#### AT-E2E-077 — The results stage does nothing for an unpredictable vehicle

- Covers: E2E-022, E2E-025, E2E-034
- Source: existing test `MatchProcessorBehaviorTest.java` `generateResultsOfMatch_unpredictableVehicleIsNoOp()`

Given a newly created state for vehicle `v-mp-unpred` that has never received a report and is not predictable (asserted)
When the results stage is run on that state
Then the vehicle's prediction list is absent
And the vehicle's headway is absent
And the database contains no prediction row whose vehicle ID is `v-mp-unpred`.

Why it matters: the predictable check at the top of the results stage guards
all the generators behind it. The Java test queries the database once,
without waiting.

#### AT-E2E-078 — The results stage fills the vehicle's predictions

- Covers: E2E-022, E2E-023, E2E-034
- Source: existing test `MatchProcessorBehaviorTest.java` `generateResultsOfMatch_predictableVehiclePopulatesPredictions()`

Given a matched vehicle `v-mp-populates`
And the vehicle's prediction list has been cleared to absent
When the results stage is run on the vehicle's state
Then the vehicle's prediction list exists
And it is not empty
And every prediction in it has vehicle ID `v-mp-populates`.

#### AT-E2E-079 — The results stage queues predictions for the database

- Covers: E2E-025, E2E-034
- Source: existing test `MatchProcessorBehaviorTest.java` `generateResultsOfMatch_predictableVehicleQueuesPredictionsToDb()`

Given a matched vehicle `v-mp-dbrows`
And the vehicle's prediction list has been cleared to absent
When the results stage is run on the vehicle's state
And the async writer is flushed (Java: polled every 100 ms for up to 10 000 ms)
Then the database contains at least one prediction row whose vehicle ID is `v-mp-dbrows`.

Predictions are stored only if they are less than
`transitclock.core.maxPredictionTimeForDbSecs` ahead, which the test
configuration sets to 900 seconds (`08-prediction-generation.md`, persisting
and logging predictions). At 11:50:01 the predictions for stop `14253`
(scheduled 11:55:00) and `13056` (scheduled 12:03:00) fall inside that
window if they are near schedule.

### 6.10 Holding times

Source class: `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/HoldingTimeGeneratorBehaviorTest.java`.
Behaviour specified in `07-arrivals-departures-headways-holding.md`, holding
times.

A *holding time* is an instruction to keep a vehicle at a *control stop*
until a computed time, in order to even out headways. Control stops are
listed in `transitclock.holding.controlStops`, which is unset in the test
configuration. These scenarios construct an instance of the standard
holding-time generator (`HoldingTimeGeneratorDefaultImpl`, which the engine
does not install unless configured to; E2E-033)
and call it directly with a hand-built arrival/departure event and no
vehicle state. They cover only the paths that return early. The event in
each scenario has stop ID `14253`, route ID `5A`, trip ID `868588900`, and
both its time and its AVL time equal to 1466437800000.

#### AT-E2E-080 — A departure event produces no holding time

- Covers: E2E-033
- Source: existing test `HoldingTimeGeneratorBehaviorTest.java` `generateHoldingTime_nonArrivalEventReturnsNull()`

Given a newly constructed standard holding-time generator in an engine with no control stops configured
And a departure event for vehicle `v-ht-depart` as described above
When a holding time is requested for the event, with no vehicle state
Then no holding time is returned.

#### AT-E2E-081 — An arrival at a stop that is not a control stop produces no holding time

- Covers: E2E-033
- Source: existing test `HoldingTimeGeneratorBehaviorTest.java` `generateHoldingTime_arrivalAtNonControlStopReturnsNull()`

Given a newly constructed standard holding-time generator in an engine with no control stops configured
And an arrival event for vehicle `v-ht-arr-nonctrl` as described above
When a holding time is requested for the event, with no vehicle state
Then no holding time is returned.

#### AT-E2E-082 — The control stop list is empty by default

- Covers: E2E-033
- Source: existing test `HoldingTimeGeneratorBehaviorTest.java` `getControlPointStops_defaultsToEmptyList()`

Given a newly constructed standard holding-time generator in an engine with no control stops configured
When the test asks for the list of control stops
Then a list is returned
And it is empty.

Why it matters: callers iterate the list without checking for absence.

### 6.11 Persistence through the async writer

Source class: `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/DbPersistenceBehaviorTest.java`.
Behaviour specified in `02-configuration-and-runtime.md` (async writer) and
`01-domain-model-and-schema.md` (AvlReport; ArrivalDeparture).

Every scenario in this group uses the two-stop advance of section 6.7,
including its offset k = n × 480 001 ms (the class has its own counter and
its own run order, given in 6.7), and
then reads the database after the async writer has been flushed (Java:
polled every 100 ms for up to 10 000 ms, E2E-025).

Why the group matters: the in-memory caches can be correct while nothing
reaches the database, for example if the writer's worker has stopped or a
mapping is broken. Reports and history then silently lose data.

#### AT-E2E-090 — Processed AVL reports are stored

- Covers: E2E-025
- Source: existing test `DbPersistenceBehaviorTest.java` `avlReportsAreWrittenToDbAfterProcessing()`

Given the two-stop advance for vehicle `v-db-avl`
When the async writer is flushed
And the test reads the AVL report rows whose vehicle ID is `v-db-avl`
Then there are at least 2.

#### AT-E2E-091 — Arrival and departure records are stored

- Covers: E2E-025
- Source: existing test `DbPersistenceBehaviorTest.java` `arrivalDepartureRecordsAreWrittenToDbAfterAdvancement()`

Given the two-stop advance for vehicle `v-db-ad`
When the async writer is flushed
And the test reads the arrival/departure rows whose vehicle ID is `v-db-ad`
Then there is at least 1.

#### AT-E2E-092 — Stored records carry the vehicle, block, trip and stop

- Covers: E2E-025
- Source: existing test `DbPersistenceBehaviorTest.java` `persistedArrivalDepartureRecordsCarryExpectedMetadata()`

Given the two-stop advance for vehicle `v-db-meta`
When the async writer is flushed
And the test takes the first arrival/departure row whose vehicle ID is `v-db-meta`
Then such a row exists
And its vehicle ID is `v-db-meta`
And its block ID is `SE-08`
And its trip ID is `868588900`
And its stop ID is either `14253` or `13056`.

The Java query has no ordering, so "first" is whichever row the database
returns first; the assertions hold for either.

#### AT-E2E-093 — Both an arrival and a departure are stored

- Covers: E2E-025
- Source: existing test `DbPersistenceBehaviorTest.java` `bothArrivalAndDepartureVariantsArePersistedForTheAdvancement()`

Given the two-stop advance for vehicle `v-db-variants`
When the async writer is flushed
And the test reads the arrival/departure rows whose vehicle ID is `v-db-variants`
Then there are at least 2
And at least one is an arrival
And at least one is a departure.

Why it matters: arrivals and departures are two kinds of row in one table,
told apart by a discriminator column. A mapping error could store one kind
and drop the other.

### 6.12 Entity round trips

Source class: `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/persistence/EntityRoundTripTest.java`.
Entities specified in `01-domain-model-and-schema.md`.

Each scenario saves one row in a committed transaction and reads it back in
a new session. "Now" in this group is the real time at which the test runs;
no assertion depends on its value.

Why the group matters: these four entities are not written by any scenario
in sections 6.3 to 6.11, so a mapping error in them would otherwise go
unnoticed. The Java tests were added to catch mapping and query-translation
changes across a major upgrade of the persistence library.

#### AT-E2E-094 — An API key row round-trips

- Covers: E2E-025, E2E-035
- Source: existing test `EntityRoundTripTest.java` `apiKeyRoundTrip()`

Given an API key record with application name `test-app`, a key K that is unique to this test run (Java: `k-` followed by a hexadecimal number), application URL `https://example.com`, email `owner@example.com`, phone `555-1234` and description `description`
When the record is saved and committed
And the test reads the API key rows whose key is K
Then there is exactly 1
And its application name is `test-app`
And its key is K
And its application URL is `https://example.com`
And its email is `owner@example.com`
And its phone is `555-1234`
And its description is `description`.

#### AT-E2E-095 — A headway row round-trips

- Covers: E2E-025, E2E-035
- Source: existing test `EntityRoundTripTest.java` `headwayRoundTrip()`
- Applies: when the implementation creates this table (Extended in `01-domain-model-and-schema.md`)

Given a headway record with headway 12345 (milliseconds), creation time now, vehicle ID `v-headway`, other vehicle ID `v-other`, stop ID `stop-1`, trip ID `trip-1`, route ID `route-1`, first departure time now and second departure time now
When the record is saved and committed
And the test loads the headway row by the generated identifier
Then the row exists
And its headway is 12345
And its vehicle ID is `v-headway`
And its other vehicle ID is `v-other`
And its stop ID is `stop-1`
And its trip ID is `trip-1`
And its route ID is `route-1`.

#### AT-E2E-096 — A holding-time row round-trips

- Covers: E2E-025, E2E-035
- Source: existing test `EntityRoundTripTest.java` `holdingTimeRoundTrip()`
- Applies: when the implementation creates this table (Extended in `01-domain-model-and-schema.md`)

Given a holding-time record with holding time now, creation time now, vehicle ID `v-hold`, stop ID `stop-1`, trip ID `trip-1`, route ID `route-1`, "arrival prediction used" false, "arrival used" true, arrival time now, "has D1" false and number of predictions used 2
When the record is saved and committed
And the test reads the holding-time rows whose vehicle ID is `v-hold`
Then there is exactly 1
And its stop ID is `stop-1`
And its "arrival prediction used" flag is false
And its "arrival used" flag is true
And its number of predictions used is 2.

#### AT-E2E-097 — A stop-path prediction row round-trips

- Covers: E2E-025, E2E-035
- Source: existing test `EntityRoundTripTest.java` `predictionForStopPathRoundTrip()`
- Applies: when the implementation creates this table (Extended in `01-domain-model-and-schema.md`)

Given a stop-path prediction record with vehicle ID `v-rt`, creation time now, prediction time 60.0, trip ID `trip-1`, stop path index 0, algorithm `PHA`, "is travel time" false and start time 1
When the record is saved and committed
And the test reads the stop-path prediction rows whose vehicle ID is `v-rt`
Then there is exactly 1
And its trip ID is `trip-1`
And its stop path index is 0
And its algorithm is `PHA`
And its prediction time is 60.0.

### 6.13 Query filters

Source class: `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/persistence/CriteriaPinningTest.java`.
Queries specified in `01-domain-model-and-schema.md` (ArrivalDeparture;
travel times) and `10-service-interfaces.md` (prediction analysis service).

These scenarios pin the filtering behaviour of five data-access functions
and one SQL idiom. They use a fixed time window:

| Name | Value | Instant |
|---|---|---|
| BEGIN | 1466400000000 | 2016-06-20T05:20:00Z |
| END | 1466500000000 | 2016-06-21T09:06:40Z |

The Java comments beside these constants give different instants
(`2016-06-20T08:00:00Z` and `2016-06-21T11:46:40Z`). The numbers are what
the tests use.

*Seeding an arrival* below means inserting one row directly into the
arrivals/departures table with the given vehicle ID, time, stop ID, trip ID
and service ID, marked as an arrival, with GTFS stop sequence 0, config
revision 0, trip index 0, stop path index 0 and stop path length 0.0. The
Java test uses raw SQL because the entity's constructor needs a live engine.

The five functions are:

| Short name | Java method | Filters |
|---|---|---|
| A/D by trip and service | `ArrivalDeparture.getArrivalsDeparturesFromDb(session, begin, end, tripId, serviceId)` | trip ID equal; time strictly after begin and strictly before end; service ID equal, only if a service ID is given |
| A/D by trip and stop path index | `ArrivalDeparture.getArrivalsDeparturesFromDb(session, begin, end, tripId, stopPathIndex)` | time strictly after begin and strictly before end; trip ID equal, only if given; stop path index equal, only if both a trip ID and an index are given |
| Stop-path predictions | `PredictionForStopPath.getPredictionForStopPathFromDB(begin, end, algorithm, tripId, stopPathIndex)` | each of the five applied only if given: algorithm equal (and not empty), trip ID equal, stop path index equal, creation time after begin, creation time before end |
| Travel times by revision | `TravelTimesForTrip.getTravelTimesForTrips(session, travelTimesRev)` | travel-times revision equal; result is a map from trip pattern ID to the list of rows |
| Time-of-day cast | SQL `cast(time as time)` | none; see AT-E2E-109 |

#### AT-E2E-100 — A/D by trip and service returns only the requested trip

- Covers: E2E-025, E2E-035
- Source: existing test `CriteriaPinningTest.java` `arrivalDepartureTripIdFilterIsApplied()`

Given a seeded arrival with vehicle `v-ad-1`, time 1466400001000, trip `trip-ad-match`, service `svc-1`, stop `stop-A`
And a seeded arrival with vehicle `v-ad-2`, time 1466400001000, trip `trip-ad-other`, service `svc-1`, stop `stop-B`
When "A/D by trip and service" is called with BEGIN, END, trip `trip-ad-match` and service `svc-1`
Then the result has at least 1 record
And every record in it has trip ID `trip-ad-match`.

Why it matters: a filter lost in a query rewrite would return rows for
other trips with no error.

#### AT-E2E-101 — A/D by trip and service returns a list for a trip with no rows in range

- Covers: E2E-025, E2E-035
- Source: existing test `CriteriaPinningTest.java` `arrivalDepartureByTripAndService()`

Given a harness built from the WMATA 5A fixture
When "A/D by trip and service" is called with BEGIN, END, trip `868588900` and service `1`
Then a list is returned (it may be empty).

#### AT-E2E-102 — A/D by trip and service accepts an absent service ID

- Covers: E2E-025, E2E-035
- Source: existing test `CriteriaPinningTest.java` `arrivalDepartureByTripAndServiceTreatsServiceIdAsOptional()`

Given a harness built from the WMATA 5A fixture
When "A/D by trip and service" is called with BEGIN, END, trip `868588900` and no service ID
Then a list is returned (it may be empty).

#### AT-E2E-103 — A/D by trip and stop path index returns a list

- Covers: E2E-025, E2E-035
- Source: existing test `CriteriaPinningTest.java` `arrivalDepartureByTripAndStopPathIndex()`

Given a harness built from the WMATA 5A fixture
When "A/D by trip and stop path index" is called with BEGIN, END, trip `868588900` and stop path index 0
Then a list is returned (it may be empty).

#### AT-E2E-104 — A/D by trip and stop path index accepts both filters absent

- Covers: E2E-025, E2E-035
- Source: existing test `CriteriaPinningTest.java` `arrivalDepartureByTripAndStopPathIndexTreatsBothAsOptional()`

Given a harness built from the WMATA 5A fixture
When "A/D by trip and stop path index" is called with BEGIN, END, no trip ID and no stop path index
Then a list is returned (it may be empty).

#### AT-E2E-105 — Stop-path predictions are filtered by trip

- Covers: E2E-025, E2E-035
- Source: existing test `CriteriaPinningTest.java` `predictionForStopPathFilterIsApplied()`
- Applies: when the implementation creates this table (Extended in `01-domain-model-and-schema.md`)

Given a saved stop-path prediction with vehicle `v-c1`, creation time 1466400001000, prediction time 60.0, trip `trip-criteria-match`, stop path index 0, algorithm `PHA`, "is travel time" false, start time 1
And a saved stop-path prediction with vehicle `v-c2`, the same creation time, prediction time 60.0, trip `trip-criteria-other`, stop path index 0, algorithm `PHA`, "is travel time" false, start time 1
When "stop-path predictions" is called with BEGIN, END, algorithm `PHA`, trip `trip-criteria-match` and stop path index 0
Then the result has exactly 1 record
And its trip ID is `trip-criteria-match`.

#### AT-E2E-106 — Stop-path predictions accept every filter absent

- Covers: E2E-025, E2E-035
- Source: existing test `CriteriaPinningTest.java` `predictionForStopPathAllFiltersOptional()`
- Applies: when the implementation creates this table (Extended in `01-domain-model-and-schema.md`)

Given a harness built from the WMATA 5A fixture
When "stop-path predictions" is called with no begin, no end, no algorithm, no trip ID and no stop path index
Then a list is returned (it may be empty).

#### AT-E2E-107 — Travel times are filtered by travel-times revision

- Covers: E2E-025, E2E-035
- Source: existing test `CriteriaPinningTest.java` `travelTimesForTripsByRevisionFiltersByRev()`

Given a row inserted directly into the travel-times-for-trips table with identifier 999991, travel-times revision 9991, config revision 0, trip pattern ID `pattern-pin-match` and "trip created for" ID `trip-ttft-match`
And a row inserted likewise with identifier 999992, travel-times revision 9992, config revision 0, trip pattern ID `pattern-pin-other` and "trip created for" ID `trip-ttft-other`
When "travel times by revision" is called with revision 9991
Then the returned map has the key `pattern-pin-match`
And it does not have the key `pattern-pin-other`.

#### AT-E2E-108 — Travel times for an unknown revision are an empty map

- Covers: E2E-025, E2E-035
- Source: existing test `CriteriaPinningTest.java` `travelTimesForTripsByRevisionReturnsEmptyMapForUnknownRev()`

Given a harness built from the WMATA 5A fixture
When "travel times by revision" is called with revision -1
Then the returned map is empty.

#### AT-E2E-109 — The database accepts the standard time-of-day cast

- Covers: E2E-025, E2E-035
- Source: existing test `CriteriaPinningTest.java` `castTimeAsTimeIsAcceptedByHsql()`

Given a seeded arrival with vehicle `v-time-1`, time 1466400005000, trip `trip-time-1`, service `svc-time-1`, stop `stop-T`
When the test runs the SQL `select count(*) from ArrivalsDepartures where cast(time as time) between cast('00:00:00' as time) and cast('23:59:59' as time)`
Then the count is at least 1.

This pins one SQL idiom. Several Java report queries filter on the time of
day of a timestamp column, and were changed from a MySQL-only function to
the standard cast so that they also run on PostgreSQL and HSQL. The Go port
should instead have a test, per supported database, that each report query
of `13-web-ui-and-reports.md` that filters on time of day executes.

### 6.14 Concurrency

#### AT-E2E-110 — Concurrent readers of the loaded configuration do not fail

- Covers: E2E-036
- Source: existing test `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/GlobalSessionConcurrencyTest.java` `concurrentGlobalSessionReadersDoNotRaceUnderLoad()`
- Fixture: WMATA 5A

Given a harness built from the WMATA 5A fixture
And a sample of up to 16 blocks and up to 40 trip IDs taken from the loaded configuration, without first touching the blocks' trips
And the sample of blocks is not empty (asserted)
When 32 concurrent workers, numbered 0 to 31, each loop for 8 000 ms of real time with an index that starts at the worker's own number and increases by 1 per iteration, each iteration (a) taking the trip ID at position (index modulo the number of sampled trip IDs) and looking the trip up by ID, and (b) taking the block at position (index modulo the number of sampled blocks), reading its list of trips and, if the list is not empty, reading the first trip's first schedule time
And the test waits up to a further 30 000 ms for all workers to stop
Then all workers stopped in time
And no worker observed an error
And the total number of successful lookups, counted across all workers, is greater than 32.

Nothing is chosen at random. A successful lookup is a trip found in step (a)
or a schedule time found in step (b), so one iteration counts at most 2. A
worker stops at its first error. An out-of-range error on the first schedule
time is tolerated only for a trip whose schedule is empty.

Why it matters: in Java, a block's trips, and other parts of the
configuration, are loaded from the database on first use, through one
database session shared by all threads. Unsynchronised use of that session
from two threads fails with errors such as a concurrent-modification
exception or "ResultSet is closed". The engine reads the configuration from
many threads at once (AVL processing, the timeout handler, the service
interface). A Go port that loads the whole configuration eagerly into
immutable structures satisfies this trivially; run the scenario under the
race detector (`go test -race`).

### 6.15 Service interface smoke tests

Source class: `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/rmi/RmiSmokeTest.java`.
Interfaces specified in `10-service-interfaces.md`.

In Java the engine exposes its data to the REST API process through remote
method invocation (RMI). These scenarios start the servers inside the test
process (E2E-031), obtain a client for agency `1`, and make one call per
interface. They prove that server start-up, the registry and the client
path work; they do not check payloads. No AVL report is injected.

#### AT-E2E-120 — The vehicles interface answers

- Covers: E2E-031
- Source: existing test `RmiSmokeTest.java` `vehiclesInterfaceRoundTrip()`
- Applies: when the operation it calls is implemented

Given a harness built from the WMATA 5A fixture with the service interface started
When the test obtains a client for the vehicles interface and asks for all vehicles
Then the client exists
And a collection is returned (it may be empty).

#### AT-E2E-121 — The predictions interface answers

- Covers: E2E-031
- Source: existing test `RmiSmokeTest.java` `predictionsInterfaceRoundTrip()`
- Applies: when the operation it calls is implemented

Given a harness built from the WMATA 5A fixture with the service interface started
When the test obtains a client for the predictions interface and asks for all predictions up to 60 seconds ahead
Then the client exists
And a list is returned (it may be empty).

#### AT-E2E-122 — The config interface returns the agency

- Covers: E2E-031
- Source: existing test `RmiSmokeTest.java` `configInterfaceRoundTrip()`
- Applies: when the operation it calls is implemented

Given a harness built from the WMATA 5A fixture with the service interface started
When the test obtains a client for the config interface and asks for the agencies
Then the client exists
And the returned list is not empty.

#### AT-E2E-123 — A commands interface client can be obtained

- Covers: E2E-031
- Source: existing test `RmiSmokeTest.java` `commandsInterfaceRoundTrip()`
- Applies: when the operation it calls is implemented

Given a harness built from the WMATA 5A fixture with the service interface started
When the test obtains a client for the commands interface
Then the client exists.

The Java test makes no call on the commands interface.

### 6.16 Whole-trace replay

Source classes: `transitclockIntegration/src/test/java/org/transitclock/integration_tests/`.
The replay driver is E2E-021. The traces are described in section 3.1.3.

Two terms are used in this group.

The *effective schedule difference* is a second measure of how far a vehicle
is from its schedule, computed from where the vehicle is on its trip
(`06-matching.md`, real-time schedule adherence). Its sign is the opposite of
schedule adherence: it is negative when the vehicle is early. When the
vehicle's match is on the first stop path of a trip and the trip's first
scheduled time has not yet been reached, it is 0, unless the trip is not the
first of its block, in which case it is the smaller of 0 and (report time
minus the scheduled end of the previous trip).

*Epoch time of a schedule time near a report* converts a schedule time given
in seconds after midnight into epoch milliseconds with the report's timestamp
as the reference (the 20-hour rule of UTIL-067, `03-utilities.md`).

**Quirk.** In all three active tests the callback returns without checking
anything when the vehicle is not predictable. A replay in which the vehicle
never became predictable would pass AT-E2E-131 and AT-E2E-132 with no
assertion having run. The Go versions of those two scenarios MUST also
assert that the checks ran at least once (stated in each scenario as an
added guard, marked as such).

#### AT-E2E-130 — A vehicle that left its route and came back is matched again and close to schedule

- Covers: E2E-005, E2E-014, E2E-021, E2E-022
- Source: existing test `transitclockIntegration/src/test/java/org/transitclock/integration_tests/RecoverFromDetourTest.java` `test()`
- Fixture: GTFS `gtfs/A40`, trace `avl/A40_3151.csv`

Given the A40 fixture imported with the trace replayer parameters
When the trace `A40_3151.csv` (575 reports for vehicle `3151`, block `F027`, 2026-04-24 05:03:52 to 09:58:13 local time) is replayed with no callback
And the test reads the engine's cached view of vehicle `3151` after the last report
Then the vehicle's layover indicator is false
And the vehicle has a real-time schedule adherence value
And the absolute value of that adherence is less than 600 000 ms (10 minutes).

The Java test reads the adherence without checking that it exists, so a
vehicle that ended the replay unpredictable fails the test with an error
rather than an assertion. `docs/integration-tests.md` records that this
trace leaves the route for 2 430 m over 26 reports. Read in agency time, the
vehicle ends about 1.5 minutes behind schedule (−89 653 ms, observed).

Why it matters: after a detour the matcher must find the route again rather
than leave the vehicle unpredictable, or matched to a layover, for the rest
of its block.

#### AT-E2E-131 — Schedule adherence and effective schedule difference agree, with opposite signs

- Covers: E2E-021, E2E-022
- Source: existing test `.../integration_tests/GenerateEffectiveScheduleDifferenceTest.java` `test()`
- Fixture: GTFS `gtfs/5A`, trace `avl/5A_8062.csv`

Given the 5A fixture imported with the trace replayer parameters
When the trace `5A_8062.csv` (145 reports for vehicle `8062`, block `SE-08`, 2016-05-05 10:45:09 to 11:59:48 local time) is replayed
And after each report the callback does the following for the report's vehicle:
  1. If the vehicle is not predictable, it checks nothing for this report.
  2. It reads the vehicle's real-time schedule adherence A and its effective schedule difference E.
  3. It finds the trip before the vehicle's current trip in the block, if there is one. If there is one, and the epoch time of that trip's scheduled end near the report is later than the report's timestamp, it checks nothing for this report.
  4. If A exists, it checks that |A − (−E)| is less than 10 000 ms.
Then every check in step 4 holds
And (added guard, not in the Java test) step 4 ran for at least one report.

Why it matters: the two measures are computed by different code paths and
are shown side by side to operators; they must not disagree by more than
ten seconds except while the previous trip is still scheduled to be
running.

#### AT-E2E-132 — Effective schedule difference during a layover

- Covers: E2E-021, E2E-022
- Source: existing test `.../integration_tests/EffectiveScheduleDifferenceDuringLayoverTest.java` `test()`
- Fixture: GTFS `gtfs/5A`, trace `avl/5A_8062.csv`

Given the 5A fixture imported with the trace replayer parameters
And a variable L, initially 0
When the trace `5A_8062.csv` is replayed
And after each report the callback does the following for the report's vehicle:
  1. If the vehicle is not predictable, it checks nothing for this report and leaves L unchanged.
  2. It reads the vehicle's effective schedule difference D.
  3. It finds the trip before the vehicle's current trip in the block. If there is one, it computes S, the epoch time of the current trip's scheduled start near the report, and P, the epoch time of the previous trip's scheduled end near the report. If the report's timestamp is earlier than S, then:
     - if the report's timestamp is earlier than P, it checks that D is less than 0; and, if this report gave the vehicle a new match and the vehicle was matched to the same trip after the previous report for which it was predictable, it also checks that D is greater than L;
     - otherwise it checks that D equals 0.
  4. It sets L to D.
Then every check in step 3 holds
And (added guard, not in the Java test) a check in step 3 ran for at least one report.

In this trace the vehicle finishes the westbound trip (scheduled to end at
11:47:16) about two minutes early and then stands at the terminal until
about 11:55:52. While the previous trip is still scheduled to be running,
the vehicle is early, and becomes less early with every report that gives a new
match; from the
previous trip's scheduled end until the next trip's scheduled start at
11:55:00 it is neither early nor late.

Note: the Java comment on this test says the value "should be negative
(early) if previous trip is still active and positive otherwise". The code
asserts that it equals 0 otherwise. The code is what is transcribed here, with one
exception: the Java test compares D with L whenever the report is earlier than P.
Read in agency time, the Java system fails that comparison at the reports of
11:38:13, 11:38:45 and 11:39:15 (observed): D is −543 000 ms at each of them, after
−68 000 ms on the previous trip. The first of them moves the vehicle to the next
trip, so L belongs to another trip; the other two give no new match, and D uses the
time of the match, so it does not change. The conditions in step 3 leave these three
out, and the Java system satisfies the test as written here.

#### AT-E2E-133 — Prediction accuracy does not regress (disabled in Java)

- Covers: E2E-021, E2E-025
- Source: existing test `.../integration_tests/prediction/PredictionAccuracyIntegrationTest.java` `testPredictions()`. The test is annotated `@Ignore` and does not run.
- Fixture: GTFS `gtfs/D40`, trace `avl/D40_5506.csv`; baseline `src/test/resources/pred/D40_5506.csv`, which does not exist in the repository

What the Java test would do if enabled:

Given the D40 fixture imported with the trace replayer parameters
And the trace `D40_5506.csv` replayed with no callback
And a baseline file of *old* predictions with the columns `id,affectedByWaitStop,avlTime,configRev,creationTime,gtfsStopSeq,isArrival,predictionTime,routeId,schedBasedPred,stopId,tripId,vehicleId`
When the test groups three data sets by the key (GTFS stop sequence, arrival-or-departure, AVL time): every stored arrival/departure (giving the actual time, and the prediction length = actual time − AVL time), every old prediction from the baseline, and every *new* prediction stored by this replay
And for each key that has an actual time it computes, for the old and for the new prediction if present, the signed error (predicted time − actual time) divided by the prediction length, and counts how many keys have an old prediction, how many have a new one, how many have both, and among those with both, for how many the old signed error is strictly less than the new signed error (the test calls these "old better"; no absolute value is taken)
Then the number of keys with an old prediction is less than or equal to the number with a new prediction
And the mean of the new signed relative errors is less than or equal to the mean of the old signed relative errors
And the fraction (keys where the old prediction was better) ÷ (keys with both) is less than or equal to 0.5.

Why it is disabled. The `@Ignore` text says: replaying the same trace in
separate JVMs produced prediction counts that varied by more than 20 %
(2 155, 2 696 and 2 118 in three runs) and arrival/departure counts that
varied by more than a factor of two, so any comparison with a frozen
baseline is unreliable. `docs/integration-tests.md` gives the same account
and says that the baseline for the current trace was never recorded for
that reason.

Other problems with the Java test as written, which a port should not copy:

- The mean error is signed, so large early and late errors cancel.
- "Old better" compares the signed errors too, so a prediction that was far
  too early (a large negative error) counts as better than one that was
  slightly late.
- The source comment on the last assertion says "no more than 5 %"; the
  code allows 50 %.
- The key does not include the vehicle or trip. It is unique only because
  the trace has one vehicle.
- It reads the database directly after the replay with no flush
  (section 5.2).

The deterministic form the Go port should use:

Given the D40 fixture imported with the trace replayer parameters
When the trace `D40_5506.csv` is replayed on one goroutine with the engine clock set to each report's timestamp, the timeout sweep run only by the test, and the async writer flushed at the end
Then two replays in the same process, and in separate processes, store identical sets of predictions and arrivals/departures (compared by trip ID, stop ID, GTFS stop sequence, arrival-or-departure, AVL time and time)
And the per-report records match the golden file recorded from the Java reference within the tolerances of section 5.2
And, as an absolute quality bar that does not depend on a baseline, the mean absolute prediction error and its 90th percentile over all keys with both a prediction and an actual time are below thresholds chosen when the goldens are recorded.

No threshold values are given here because none has been measured.
`docs/integration-tests.md` suggests this form ("mean absolute error < X,
p90 < Y") without numbers.

### 6.17 Golden path through the whole system

No existing Java test runs the whole system. This scenario is the
acceptance test for a complete Go port: one vehicle, from an empty database
to published feeds and back to silence. It reuses the inputs of sections
6.4 and 6.7. Each expected result is marked with where it comes from:
`[AT-E2E-nnn]` means an existing Java test asserts the same thing for the
same input; `[derived: file]` means it follows from the requirements in the
named section file and is not asserted by any existing Java test. The
recorded values of section 6.19 do not confirm the derived expectations:
they stop at the engine's in-memory state and its database rows, and
include no REST response, feed or timeout. The derived expectations still
need confirming against the Java reference (Open questions, item 5).

No prediction time is given as a number anywhere in this scenario. No
existing test establishes one, and the times recorded in section 6.19 are
for reports at the end of stop path 0, which is 27.44 m from the `stops.txt`
position of stop `14253` used here (AT-E2E-150).

#### AT-E2E-140 — One vehicle on block SE-08, from empty database to feeds and timeout

- Covers: E2E-010, E2E-011, E2E-013, E2E-014, E2E-016, E2E-018, E2E-020, E2E-022, E2E-023, E2E-024, E2E-025, E2E-026, E2E-031, E2E-032
- Source: derived. Inputs are those of `MatchingBehaviorTest`, `PredictionGeneratorBehaviorTest`, `ArrivalDepartureBehaviorTest` and `DbPersistenceBehaviorTest`. The timeout instant is derived in step 12.
- Fixture: WMATA 5A

Setup

1. Start from an empty database. Create the schema
   (`01-domain-model-and-schema.md`).
2. Stage the WMATA 5A fixture (E2E-011, E2E-012) and import it as config
   revision 1 with the pipeline harness parameters of E2E-014 and an import
   clock later than 2026-06-14 (E2E-013). Make revision 1 active
   (`04-gtfs-import.md`, revisions).
   - Then the active config revision is 1 `[derived: 04-gtfs-import.md]`.
   - And the route list is exactly one route, `5A` `[AT-E2E-007]`.
3. Register the agency for the web tier with agency ID `1`, and create an
   API key; call it K (`14-operations-and-tooling.md`, command-line
   programs: create web agency, create API key).
4. Start the service: an engine for agency `1` with the configuration of
   section 4, no AVL feed module, an engine clock the test controls, the
   timeout sweep under test control (E2E-020), and the service interface,
   REST API and GTFS-realtime endpoints listening on a local port
   (`10-service-interfaces.md`, `11-rest-api.md`,
   `12-realtime-feeds-and-commands.md`). Every feed request in this scenario
   is made without the feed cache, for example by using a new cache for each
   request: the cache would otherwise answer steps 9 and 10 with the empty
   feeds of this step (FEED-101).
   - Then `GET /api/v1/key/K/agency/1/command/predictions?rs=5A%7C14253` has
     status 200 `[derived: 11-rest-api.md]`. When API-120 is implemented,
     `GET /api/v1/key/K/agency/1/command/routes` also succeeds and lists route
     `5A`.
   - And the TripUpdates feed and the VehiclePositions feed each decode to a
     message with zero entities `[derived: 12-realtime-feeds-and-commands.md]`.

First report: the vehicle becomes predictable

5. Set the engine clock to 1466437800000 (2016-06-20 11:50:00 EDT). Inject
   one AVL report: vehicle `v-golden`, time 1466437800000, location
   (38.953562, -77.447485), no speed, no heading, assignment `SE-08` of type
   `BLOCK_ID`.
6. Read the vehicle's state.
   - Then the vehicle is predictable `[AT-E2E-024]`.
   - And its assignment ID is `SE-08` `[AT-E2E-024]`.
   - And its match has trip `868588900`, block `SE-08` and route `5A`
     `[AT-E2E-032]`.
   - And the match's stop path index is 0 `[AT-E2E-031]`.
   - And the match is at stop `14253` `[AT-E2E-030]`.
   - And the distance from the report to the matched segment is at most
     60.0 m `[AT-E2E-033]`.
   - And the vehicle has a schedule adherence value `[AT-E2E-034]`.
7. Read the vehicle's predictions.
   - Then the list is not empty `[AT-E2E-070]`.
   - And every predicted time is at least 1466437800000 `[AT-E2E-072]`.
   - And every prediction has block `SE-08`, route short name `5A` and
     vehicle `v-golden` `[AT-E2E-073]`.
   - And the stops predicted for trip `868588900` include `14253` and
     `14078` `[AT-E2E-074]`.
   - And the predictions for trip `868588900` include at least one arrival
     and at least one departure `[AT-E2E-075]`.
   - And, when the predictions for trip `868588900` are ordered by GTFS
     stop sequence, their predicted times never decrease
     `[derived: 08-prediction-generation.md, walking the block]`.
   - And every GTFS stop sequence among them is one of 1, 4, 6, 9, 11, the
     stop sequences of the trip in `stop_times.txt` `[derived: fixture]`.

The same predictions through the public interfaces

8. Request `GET /api/v1/key/K/agency/1/command/predictions?rs=5A|14253`
   (the `|` percent-encoded as `%7C`), and the same for stop `14078`.
   - Then each response succeeds and contains at least one prediction for
     vehicle `v-golden` on trip `868588900` `[AT-E2E-071 for stop 14253 at
     the cache level; derived: 11-rest-api.md for the HTTP layer]`.
   - And the predicted time of each equals the predicted time read in step 7
     for the same stop, expressed in the unit the endpoint uses
     `[derived: 11-rest-api.md]`.
9. Request the TripUpdates feed,
   `GET /api/v1/key/K/agency/1/command/gtfs-rt/tripUpdates`, and decode it
   as a GTFS-realtime `FeedMessage`.
   - Then exactly one entity has a trip update whose trip ID is
     `868588900` `[derived: 12-realtime-feeds-and-commands.md, one entity
     per trip]`.
   - And the feed has no other entity, because the engine holds one vehicle
     and `868588900` is the last trip of its block `[derived]`.
   - And that trip update's trip descriptor has route ID `5A` and start
     date `20160620` `[derived: 12-realtime-feeds-and-commands.md]`.
   - And its vehicle ID is `v-golden` `[derived]`.
   - And its timestamp is 1466437800, the AVL time in seconds `[derived]`.
   - And it has one stop-time update per prediction read in step 7 for trip
     `868588900` that falls within the feed's horizon
     (`transitclock.api.predictionMaxFutureSecs`, 3600 s; every prediction
     does, since the engine's own horizon is 2700 s) `[derived]`.
   - And the stop-time updates are in order of stop sequence: the sequence
     of `stop_sequence` values never decreases `[derived:
     12-realtime-feeds-and-commands.md; also unit-tested in Java by
     `GtfsRtTripFeedTest.multipleStopTimeUpdatesAreSortedByGtfsStopSeq`]`.
   - And each stop-time update's stop ID and stop sequence agree with
     `stop_times.txt` for trip `868588900`: (`14253`, 1), (`13056`, 4),
     (`14078`, 6), (`15241`, 9) or (`17201`, 11) `[derived: fixture]`.
   - And each stop-time update carries an arrival time or a departure time
     equal to the corresponding predicted time from step 7 divided by 1000,
     rounded down `[derived]`.
10. Request the VehiclePositions feed,
    `GET /api/v1/key/K/agency/1/command/gtfs-rt/vehiclePositions`, and
    decode it.
    - Then exactly one entity has vehicle ID `v-golden` `[derived:
      12-realtime-feeds-and-commands.md]`.
    - And its position is latitude 38.953562, longitude -77.447485, as
      32-bit floats `[derived]`.
    - And its timestamp is 1466437800 `[derived]`.
    - And its trip descriptor has trip ID `868588900` and route ID `5A`
      `[derived]`.
    - And its current status is "stopped at", because the vehicle is
      predictable and at a stop `[derived]`.

Second report: arrivals and departures

11. Set the engine clock to 1466438280000 (2016-06-20 11:58:00 EDT). Inject
    a second report for `v-golden`: time 1466438280000, location
    (38.951704, -77.383009), assignment `SE-08` of type `BLOCK_ID`.
    - Then the vehicle is predictable and has a previous match
      `[AT-E2E-060]`.
    - And the stop history of stop `14253` for that day has a departure for
      `v-golden` with block `SE-08`, trip `868588900` and direction `0`
      `[AT-E2E-061, AT-E2E-063]`.
    - And the stop history of stop `13056` for that day has an arrival for
      `v-golden` `[AT-E2E-062]`.
    - And after the async writer is flushed the database has at least 2 AVL
      report rows and at least 2 arrival/departure rows for `v-golden`,
      including at least one arrival and one departure
      `[AT-E2E-090, AT-E2E-093]`.
    - And the TripUpdates feed, fetched again without the feed cache
      (`transitclock.api.gtfsRtCacheSeconds`), still has exactly one entity
      for trip `868588900`, now with timestamp 1466438280 `[derived]`.

No AVL: timeout

12. Without injecting anything further, set the engine clock to
    1466439180000 (2016-06-20 12:13:00 EDT) and run one timeout sweep.
    Derivation of the instant: the last report was at 1466438280000. The
    general rule times a vehicle out when now is later than the last report
    plus `transitclock.timeout.allowableNoAvlSecs` (360 s): 1466438280000 +
    360 000 = 1466438640000 (12:04:00). If the engine treats the vehicle's
    current stop as a wait stop, the rule is instead that now is not earlier
    than that instant and is also later
    than the scheduled departure there plus
    `transitclock.timeout.allowableNoAvlAfterSchedDepartSecs` (360 s); the
    latest scheduled departure that could apply is 12:03:00 at stop `13056`,
    giving 1466438580000 + 360 000 = 1466438940000 (12:09:00). 12:13:00 is
    later than both (MATCH-404 and MATCH-405 in `06-matching.md`).
    - Then the vehicle is not predictable and has no match
      `[derived: 06-matching.md; same end state as AT-E2E-027]`.
    - And the per-stop lookup for route `5A` at stops `14253`, `13056` and
      `14078` returns no prediction for `v-golden`
      `[derived: 06-matching.md, making a vehicle unpredictable]`.
    - And after a flush the database has a vehicle event of type `Timeout`
      for `v-golden` `[derived: 06-matching.md]`.
13. Fetch the TripUpdates feed again without the feed cache.
    - Then it has no entity for trip `868588900`, and no entity at all
      `[derived: 12-realtime-feeds-and-commands.md]`.
14. Fetch the VehiclePositions feed again without the feed cache.
    - Then, with
      `transitclock.timeout.removeTimedOutVehiclesFromVehicleDataCache` at
      its default of false, the entity for `v-golden` is still present,
      with the position and timestamp of the second report and with no
      current status `[derived: 12-realtime-feeds-and-commands.md,
      VehiclePositions feed]`.
15. Close the service.
    - Then every background goroutine has stopped and the temporary
      directory is gone (E2E-032, E2E-011).

**Porting note.** In Java the REST and feed layer runs in a different
process from the engine and has no access to the engine clock: the feed
header timestamp and the feed cache use the wall clock. In a Go port the
whole service should take one injected clock, so that this scenario can run
with a fixed clock and the header timestamp can be asserted too.

**Porting note.** Steps 8 to 10 and 13 to 14 can run in-process against an
`httptest.Server`. A second, slower variant of the scenario should start the
real binary and use real HTTP, replacing the Java CI step that only checks
that the web tier starts (E2E-041).

### 6.18 Coverage matrix

The matrix lists, for each behaviour area, the system-level scenarios in
this section and what is *not* covered at system level. Scenarios marked
"recorded" are those of section 6.19: no existing Java test asserts their
values, which were recorded from the Java system for one trip of the 5A
fixture, imported with the pipeline harness parameters. Where a recorded
scenario partly closes a gap left by the existing Java tests, the cell says
so. "Unit tests" refers to tests specified in the other section files; they
are mentioned only where they are the sole coverage.

| Behaviour area | Section file | System-level scenarios | Gaps at system level |
|---|---|---|---|
| GTFS import | `04-gtfs-import.md` | AT-E2E-001, 002, 007; AT-E2E-150, 151 (recorded); implicitly every scenario | Existing Java tests assert only "routes and blocks are not empty". The recorded scenarios add, for the 1000 m import only: the trip patterns of the route, the number of blocks, the trips of one block, and the stop paths, path geometry and schedule-based travel times of one trip. Nothing checks the 6000 m import, calendar handling, the supplement directory, a second revision, or an invalid feed. The A40 import is checked only by the replay not failing; D40 is imported only by the disabled AT-E2E-133 and D20 by no test. |
| Calendar and service days | `04-gtfs-import.md`, `06-matching.md` | AT-E2E-004 to 006 (harness rewrite only) | No test with calendar exceptions in force (the import drops them, E2E-013). No test across midnight or of a service day longer than 24 hours, although two traces cross midnight. No weekend service. |
| Block assignment | `06-matching.md` | AT-E2E-010 to 017, 024, 025; AT-E2E-158, 159 (recorded) | No existing Java test asserts exclusive assignment (one vehicle taking a block from another); AT-E2E-159 records the event it writes, three times. No assignment change for a vehicle (the D40 and D20 traces change block, but nothing asserts on it). No route assignment that leads to a match. No automatic assignment. |
| Spatial matching | `06-matching.md` | AT-E2E-021, 030, 031, 033, 035, 130; AT-E2E-152 to 157 (recorded) | In the existing Java tests only a point exactly on a stop is injected, apart from the traces. The recorded scenarios add matches at three positions in the middle of a stop path with their distances along it (each position lies on the path itself), a first report in the middle of a stop path that is not matched, and one report far from the route. No match near the 60 m limit, no ambiguity between the two directions of the route, no loop. |
| Temporal matching | `06-matching.md` | AT-E2E-024, 040 to 042, 050 to 052; AT-E2E-152 to 158 (recorded temporal differences) | No vehicle that is too early or too late to be matched. No comparison of candidate trips. No layover or wait-stop case with an asserted outcome other than AT-E2E-132 and the terminal layover of the recorded scenarios. |
| Schedule adherence | `06-matching.md` | AT-E2E-034, 040 to 042, 130 to 132; AT-E2E-153 to 155 (recorded) | No existing Java test asserts a value for an early vehicle or a value in the middle of a trip; the recorded scenarios have both (AT-E2E-154 step 3; AT-E2E-153 steps 3, 5 and 7). No value after a trip change. |
| Loss of match and recovery | `06-matching.md` | AT-E2E-021, 022, 027, 130; AT-E2E-153, 154, 156 (recorded) | Only the end state of the detour trace is asserted, not when the vehicle lost and regained its match. The recorded scenarios add one "no progress" case, one end-of-block case, and one report far from the route during a terminal layover, after which the vehicle keeps its match. No "delayed" case. No vehicle that loses its match in the middle of a trip and regains it with asserted values. |
| Arrivals and departures | `07-arrivals-departures-headways-holding.md` | AT-E2E-053, 060 to 063, 091 to 093; AT-E2E-159 (recorded) | No existing Java test asserts an arrival or departure *time*; AT-E2E-159 records 19. No assertion on stops passed between two reports: the three-stop progression visits consecutive stops and only counts records, and no recorded scenario passes a stop between two reports. No trip change within a block. |
| Headways | `07-arrivals-departures-headways-holding.md` | AT-E2E-077 (absence), AT-E2E-095 (row round trip) | Headway generation is never exercised: it needs two vehicles on one route. |
| Holding | `07-arrivals-departures-headways-holding.md` | AT-E2E-080 to 082, 096 | Only the early returns. No scenario configures a control stop, so no holding time is ever computed. |
| Predictions | `08-prediction-generation.md` | AT-E2E-054, 070 to 075, 078, 079; AT-E2E-152 to 158 (recorded) | No existing Java test asserts a prediction *time* beyond "not before the report", or the ordering along the trip (AT-E2E-140 adds one, derived). The recorded scenarios give every prediction of the default generator for the vehicles of one trip, including those made while the vehicle waits at the terminal. No prediction across a trip boundary, no horizon boundary, no schedule-based predictions, no frequency-based trip, no alternative generator (Kalman, historical average, dwell models). |
| Prediction accuracy and travel times | `09-travel-times-and-prediction-accuracy.md` | AT-E2E-133 (disabled), AT-E2E-107, 108 (query only) | Nothing runs. The offline travel-time update and the prediction-accuracy join are reachable from the replayer but no test enables them. |
| Persistence | `01-domain-model-and-schema.md`, `02-configuration-and-runtime.md` | AT-E2E-079, 090 to 097, 100 to 109; AT-E2E-159 (recorded) | Rows of matches, vehicle states, vehicle configurations, prediction accuracy and monitoring events are never read back. Existing Java tests check no stored value other than identifiers; AT-E2E-159 records the stored arrival, departure and vehicle-event rows of its scenarios. Behaviour when the database is unavailable or the queue is full is not tested. Only HSQL is used; nothing runs against PostgreSQL or MySQL. |
| Vehicle events | `01-domain-model-and-schema.md`, `06-matching.md` | AT-E2E-159 (recorded) | No existing Java test reads an event. AT-E2E-159 records six event types: Predictable, End of block, No progress, Assignment Grabbed, Not leaving terminal and Left terminal late. No other event type is covered. AT-E2E-140 adds one derived check (Timeout). |
| Timeouts | `06-matching.md` | none | No test runs a timeout sweep and asserts on the result. AT-E2E-140 adds one derived case; the wait-stop rule and the schedule-based rule remain uncovered. |
| Concurrency | `02-configuration-and-runtime.md` | AT-E2E-110 | Covers concurrent reads of the configuration only. No test processes AVL for several vehicles at once, or reads predictions while they are being written. |
| AVL ingestion | `05-avl-ingestion.md` | AT-E2E-020, 023, 026, 028; the trace reader in AT-E2E-130 to 132 | The AVL queue and its filtering are bypassed by every scenario (E2E-019). No feed module (GTFS-realtime polling and the others) is run against a live engine. |
| Service interfaces | `10-service-interfaces.md` | AT-E2E-120 to 123 | Calls are made against an engine with no vehicles and return values are checked only for presence. |
| REST API | `11-rest-api.md` | none | No test calls the REST API with an engine behind it. The API module's own tests use stubs, and CI makes one request to a web tier with no engine. AT-E2E-140 adds derived checks for two endpoints. |
| GTFS-realtime feeds | `12-realtime-feeds-and-commands.md` | none | Feed building is unit-tested against canned predictions and golden files (`GoldenFixtureTest`, `GtfsRtTripFeedTest`, `GtfsRtVehicleFeedTest`), never against predictions an engine produced. AT-E2E-140 adds derived checks. SIRI output and the command endpoints that push AVL into the engine have no system-level test. |
| Web UI and reports | `13-web-ui-and-reports.md` | AT-E2E-109 (one SQL idiom) | No report query is run against data produced by an engine. |
| Operations and tooling | `14-operations-and-tooling.md` | none | Schema generation, the import command line, key creation and the monitors are not exercised by any system-level test. AT-E2E-140 uses the first three as setup. |
| Multiple vehicles | several | AT-E2E-159 (recorded: one block passing from vehicle to vehicle) | Every pipeline scenario, every recorded scenario and every trace has exactly one vehicle acting at a time. The recorded scenarios run seven vehicles one after another on one block, and three of them take the block from the vehicle before. No two vehicles are ever in service together. |
| Multiple agencies | `02-configuration-and-runtime.md` | none | Every test uses agency ID `1`. |

How strong the existing assertions are. Of the 82 scenarios transcribed
from existing Java tests (all but AT-E2E-007, AT-E2E-140 and the recorded
AT-E2E-150 to AT-E2E-159), none asserts an exact prediction time, arrival
time, departure time, distance along a path or stop path index other than 0. The strongest numeric assertions are
the three schedule-adherence ranges (AT-E2E-040 to 042) and the two
trace-replay invariants (AT-E2E-131, 132). A Go engine could pass every
one of those scenarios and still predict poorly.

Subsection 6.19 closes part of that gap with values recorded from the Java
system for one trip of the 5A fixture (AT-E2E-150 to AT-E2E-159). They pin
down, with exact numbers: the imported patterns, stop paths and schedule-based
travel times; a mid-segment match with its distance along the path; schedule
adherence for on-time, early and late vehicles; arrival and departure times
at stops reached by consecutive reports; prediction times with the default
generator; the "no progress" and end-of-block outcomes; one vehicle taking a
block from another; assignment by trip ID; and the vehicle events written.
No recorded scenario passes a stop between two reports, so the times the
engine gives to such stops are not pinned by any value.
Everything else in the "Gaps" column above is still open, and the differential
plan of section 5.2 is how to close it.

### 6.19 Recorded reference values

The scenarios in 6.1 to 6.16 assert properties. The tests in this subsection
assert exact values. The values were **recorded from the Java system**: a
recorder test booted the same harness the pipeline tests use (3.2), imported
the WMATA 5A fixture, pushed scripted AVL reports through
`AvlProcessor.processAvlReport` one at a time, and printed the resulting state.

- Recorded at commit `2eaef5aa` on 2026-12-24 with OpenJDK 21 on a host whose
  default time zone was `America/Los_Angeles`.
- The recorder was run six times in separate JVMs (see
  [`golden/README.md`](golden/README.md)); the recorded results were the same
  every time.
- Input positions are printed exactly: every latitude and longitude in the
  golden file and in the tables below is the shortest decimal that converts
  back to the 64-bit value the recorder sent.
- A position "at stop N" is the last vertex of the stop path that ends at
  that stop (AT-E2E-150), which is the position the engine uses for the stop.
  For stops 13056, 14078, 15241 and 17201 it equals the `stops.txt`
  coordinates. For stop 14253 it is the first shape point (38.953651,
  -77.447189), 27.44 m from the `stops.txt` position.
- A position in the middle of stop path 2 or 3 was made by the recorder as
  `lat1 + (lat2 − lat1) × f` and `lon1 + (lon2 − lon1) × f` between the last
  vertices of two consecutive stop paths, with f = 0.45 between stops 13056
  and 14078 and f = 0.5 between stops 14078 and 15241, which is why those
  positions have more than six decimals. `golden-A` step 3 (38.95364,
  -77.444283) is the second vertex of stop path 1. `golden-D` step 2 (39.05,
  -77.4) is a literal position about 10 km from the route (9.9 km from the
  fixture's shape, 10.9 km from the nearest stop path of the recorded run).
- The raw output is checked in as
  [`golden/wmata-5a-golden.txt`](golden/wmata-5a-golden.txt), one `key=value`
  line per fact, so a Go test can parse it instead of transcribing the tables
  below. The recorder source is
  [`golden/GoldenRecorderTest.java`](golden/GoldenRecorderTest.java); see
  [`golden/README.md`](golden/README.md) for how to re-run it.

**[E2E-045]** (Core) A reimplementation MUST reproduce the recorded values in
AT-E2E-150 to AT-E2E-159 when it is configured as the Java harness is (3.2, and
section 4 of this file) and is given the same reports in the same order.
Identifiers, flags, counts, indices and texts MUST match exactly. Distances
MUST match to within 0.01 m. Epoch times and durations in milliseconds
(temporal difference, schedule adherence) MUST match to within 2 ms. A
delay in whole seconds MUST match the value that PRED-070 derives from the
effective schedule difference (MATCH-268, not the schedule adherence), when that
difference is within the same allowance. The allowance is for differences in the last
bit of floating-point library functions (Go's cosine and Java's are not
bit-identical), which can move a truncated millisecond value by 1 ms. It is
not for different algorithms or a different order of arithmetic: a
transcription of this specification that used the stated order of operations
and Java's library results reproduced every recorded value exactly. The
conversion from degrees to radians and fused multiply-add are the commonest
sources of avoidable 1 ms differences; see UTIL-018 in 03-utilities.md.
The allowance can hide two rule errors that move a value by only 1 ms: clamping
a negative expected travel time to 0, and leaving out the "last arrival + 1 ms"
ordering rule. A reimplementation MUST therefore also pass AT-ARRDEP-023,
AT-ARRDEP-073 and AT-PRED-086, whose values are exact.
*Source: recorded from the Java system; `golden/wmata-5a-golden.txt`.*

How to read the scenario tables:

- The order of a prediction list is not part of the expected result. The tables
  show the order Java returned; PRED-036 (`08-prediction-generation.md`) allows
  another. Match rows by trip, trip counter and stop path. Every row MUST be
  present and there MUST be no others.
- Every scenario uses its own vehicle ID and sends every report with
  assignment ID `SE-08` and assignment type `BLOCK_ID`, speed and heading
  absent (NaN), unless the scenario says otherwise.
- All scenarios run in one engine instance, in the order given, without a
  restart. They share block `SE-08`, so a later scenario's first report takes
  the block away from the vehicle that held it. Those hand-overs are part of
  the recorded results (AT-E2E-159).
- The engine clock is set to the report's time before each report is
  processed, so the clock moves backwards between scenarios. A harness MUST
  allow that (see 3.3).
- Local times are America/New_York on 2016-06-20 (UTC−4). "Sched. adh." is the
  vehicle's real-time schedule adherence in milliseconds; positive is early,
  negative is late. "Temporal diff." is the temporal difference stored on the
  match. A prediction's "Delay (s)" has the opposite sign: positive is late.
  A dash means the value is null.
- "State after the report" is read from the in-memory vehicle state
  immediately after `processAvlReport` returns.

#### AT-E2E-150 — The imported 5A configuration has the recorded patterns, block and stop paths

- Covers: E2E-045
- Source: recorded from the Java system (`golden/wmata-5a-golden.txt`, section `CONFIG`)
- Fixture: WMATA 5A, imported as in 3.2

Given the WMATA 5A fixture imported with the harness import parameters of 3.2
When the configuration snapshot is read
Then there is exactly one route, with ID `5A`, short name `5A` and name `5A - DC-DULLES`
And the snapshot holds 126 blocks in total
And route `5A` has exactly these trip patterns:

| Trip pattern ID | Headsign | Direction | Stop paths | Length (m) |
|---|---|---|---|---|
| `shape_5A:01_14253_to_17201_a2cf332e` | EAST to L'ENFANT PLAZA STATION | 0 | 5 | 37721.049 |
| `shape_5A:02_17201_to_14253_689bc454` | WEST to DULLES AIRPORT | 1 | 6 | 182257.621 |

And trip `868588900` has service ID `8`, start time 42900 s, end time 45780 s, direction `0`, shape `5A:01`, block `SE-08` and trip pattern `shape_5A:01_14253_to_17201_a2cf332e`
And block `SE-08` for service `8` has start time 38716 s, end time 45780 s and these trips in order:

| Trip index | Trip ID | Start (s) | End (s) | Trip pattern |
|---|---|---|---|---|
| 0 | `868590100` | 38716 | 42436 | `shape_5A:02_17201_to_14253_689bc454` |
| 1 | `868588900` | 42900 | 45780 | `shape_5A:01_14253_to_17201_a2cf332e` |

And trip `868588900` has these stop paths:

| Index | Stop path ID | Stop | GTFS stop sequence | Length (m) | Segments | Layover | Wait stop | Sched. adherence stop | Last in trip | Sched. arrival (s) | Sched. departure (s) |
|---|---|---|---|---|---|---|---|---|---|---|---|
| 0 | `to_14253` | `14253` | 1 | 0.000 | 1 | true | true | true | false | — | 42900 |
| 1 | `14253_to_13056` | `13056` | 4 | 5554.174 | 2 | false | false | false | false | — | 43380 |
| 2 | `13056_to_14078` | `14078` | 6 | 27624.497 | 1 | false | false | false | false | — | 44997 |
| 3 | `14078_to_15241` | `15241` | 9 | 4391.075 | 1 | false | false | false | false | — | 45770 |
| 4 | `15241_to_17201` | `17201` | 11 | 151.304 | 1 | false | false | true | true | 45780 | — |

And the vertices of each stop path, as (latitude, longitude), are:

| Index | Vertices |
|---|---|
| 0 | (38.953651,-77.447189) (38.953651,-77.447189) |
| 1 | (38.953651,-77.447189) (38.95364,-77.444283) (38.951704,-77.383009) |
| 2 | (38.951704,-77.383009) (38.896633,-77.071622) |
| 3 | (38.896633,-77.071622) (38.884752,-77.023237) |
| 4 | (38.884752,-77.023237) (38.884763,-77.021489) |

Notes on these values. The fixture's `stop_times.txt` gives this trip stop
sequences 1, 4, 6, 9 and 11. Its shape `5A:01` has 3,742 points and covers the
whole route, but the harness imports with a maximum distance between stops of
1000 m (3.2). With that setting the import looks only 1000 m along the shape
from the previous stop's match when it searches for the next stop. The second
stop, 13056, is 5.5 km from the first, so it is not found on the shape. The
search position moves only about 395 m along the shape, to the point nearest
stop 13056 within those 1000 m (GTFS-225: it moves even when the stop is too
far), and stays there, so stops 14078, 15241 and 17201 are not found either,
although the last two are only 151 m apart. The import logs an error
containing "MUCH further" for each and builds stop paths 2, 3 and 4 as single
straight segments from stop to stop. See 04-gtfs-import.md, on matching stops
to the shape. An import with a larger maximum distance between stops produces
different stop paths; none was recorded. The first vertex of stop path 0 is
the first shape point, which is not the `stops.txt` position of stop 14253
(38.953562, -77.447485) used by the scenarios in 6.3 to 6.8. The last vertex
of each stop path is the position the engine uses for that stop (the golden
file prints it as `endOfPathLoc`); for stop 14253 it is 27.44 m from the
`stops.txt` position.

#### AT-E2E-151 — The schedule-based travel times created at import have the recorded values

- Covers: E2E-045
- Source: recorded from the Java system (`golden/wmata-5a-golden.txt`, section `CONFIG`)
- Fixture: WMATA 5A, imported as in 3.2

Given the WMATA 5A fixture imported with the harness import parameters of 3.2
When the travel times of trip `868588900` are read
Then each stop path has these travel times, all with "how set" equal to `SCHED`:

| Stop path index | Travel-time segment length (m) | Number of segments | First segment (ms) | Sum of segments (ms) | Stop time (ms) |
|---|---|---|---|---|---|
| 0 | 0.000 | 1 | 0 | 0 | 0 |
| 1 | 198.363 | 28 | 16785 | 469980 | 10000 |
| 2 | 198.737 | 139 | 11561 | 1606979 | 10000 |
| 3 | 199.594 | 22 | 34681 | 762982 | 10000 |
| 4 | 151.304 | 1 | 10000 | 10000 | 0 |

#### AT-E2E-152 — A first report in the middle of a stop path is not matched; the next report at a stop is

- Covers: E2E-045
- Source: recorded from the Java system (`golden/wmata-5a-golden.txt`, sequence `golden-E0`)
- Fixture: WMATA 5A, imported as in 3.2

Given the engine state left by the preceding scenarios of this subsection
And vehicle `golden-E0`, which the engine has not seen before
And the block is held by no vehicle when this scenario starts.
When these reports are processed in order, each with assignment ID `SE-08` and assignment type `BLOCK_ID`:

| Step | Epoch time (ms) | Local time | Latitude | Longitude |
|---|---|---|---|---|
| 1 | 1466439300000 | 12:15:00 | 38.92692205 | -77.24288485 |
| 2 | 1466440197000 | 12:29:57 | 38.896633 | -77.071622 |

Then the state after each report is:

| Step | Predictable | Assignment ID | Block | Trip | Trip index | Stop path index | Segment index | Distance along stop path (m) | Distance remaining (m) | At stop | Layover | Wait stop | Temporal diff. (ms) | Sched. adh. (ms) | Predictions |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | false | — | — | — | — | — | — | — | — | — | — | — | — | — | 0 |
| 2 | true | SE-08 | SE-08 | `868588900` | 1 | 2 | 0 | 27624.497 | 0.000 | 14078 | false | false | -10042 | 0 | 2 |

And the predictions held on the vehicle state after each report are (compare them as a set, see above):

| Step | Stop | GTFS stop sequence | Kind | Prediction time (ms) | Local time | Affected by wait stop | At end of trip | Delay (s) |
|---|---|---|---|---|---|---|---|---|
| 2 | `15241` | 9 | arrival | 1466440969982 | 12:42:49.982 | false | false | 0 |
| 2 | `17201` | 11 | arrival | 1466440989982 | 12:43:09.982 | false | true | 0 |

And every one of those predictions has trip `868588900`, is not schedule-based, is not delayed, is not marked "late and subsequent trip", has AVL time and creation time equal to the time of the report that produced it (the report of the same step, except where stated below), has "actual prediction time" equal to its prediction time, and has trip start epoch time 1466438100000

#### AT-E2E-153 — An on-time vehicle is followed over the whole trip to the end of its block

- Covers: E2E-045
- Source: recorded from the Java system (`golden/wmata-5a-golden.txt`, sequence `golden-A`)
- Fixture: WMATA 5A, imported as in 3.2

Given the engine state left by the preceding scenarios of this subsection
And vehicle `golden-A`, which the engine has not seen before
And the first report is five minutes before the scheduled departure from the terminal.
When these reports are processed in order, each with assignment ID `SE-08` and assignment type `BLOCK_ID`:

| Step | Epoch time (ms) | Local time | Latitude | Longitude |
|---|---|---|---|---|
| 1 | 1466437800000 | 11:50:00 | 38.953651 | -77.447189 |
| 2 | 1466438100000 | 11:55:00 | 38.953651 | -77.447189 |
| 3 | 1466438340000 | 11:59:00 | 38.95364 | -77.444283 |
| 4 | 1466438580000 | 12:03:00 | 38.951704 | -77.383009 |
| 5 | 1466439300000 | 12:15:00 | 38.92692205 | -77.24288485 |
| 6 | 1466440197000 | 12:29:57 | 38.896633 | -77.071622 |
| 7 | 1466440560000 | 12:36:00 | 38.8906925 | -77.04742949999999 |
| 8 | 1466440970000 | 12:42:50 | 38.884752 | -77.023237 |
| 9 | 1466440980000 | 12:43:00 | 38.884763 | -77.021489 |
| 10 | 1466441040000 | 12:44:00 | 38.884763 | -77.021489 |

Then the state after each report is:

| Step | Predictable | Assignment ID | Block | Trip | Trip index | Stop path index | Segment index | Distance along stop path (m) | Distance remaining (m) | At stop | Layover | Wait stop | Temporal diff. (ms) | Sched. adh. (ms) | Predictions |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | true | SE-08 | SE-08 | `868588900` | 1 | 0 | 0 | 0.000 | 0.000 | 14253 | true | true | 300000 | 0 | 3 |
| 2 | true | SE-08 | SE-08 | `868588900` | 1 | 0 | 0 | 0.000 | 0.000 | 14253 | true | true | 0 | 0 | 2 |
| 3 | true | SE-08 | SE-08 | `868588900` | 1 | 1 | 0 | 251.288 | 5302.885 | — | false | false | -218737 | -218716 | 2 |
| 4 | true | SE-08 | SE-08 | `868588900` | 1 | 1 | 1 | 5554.174 | 0.000 | 13056 | false | false | 208716 | 0 | 3 |
| 5 | true | SE-08 | SE-08 | `868588900` | 1 | 2 | 0 | 12428.500 | 15195.996 | — | false | false | 12993 | 3016 | 3 |
| 6 | true | SE-08 | SE-08 | `868588900` | 1 | 2 | 0 | 27624.497 | 0.000 | 14078 | false | false | -13016 | 0 | 2 |
| 7 | true | SE-08 | SE-08 | `868588900` | 1 | 3 | 0 | 2195.454 | 2195.621 | — | false | false | 28476 | 18496 | 2 |
| 8 | true | SE-08 | SE-08 | `868588900` | 1 | 3 | 0 | 4391.075 | 0.000 | 15241 | false | false | -28496 | 0 | 1 |
| 9 | false | SE-08 | — | — | — | — | — | — | — | — | — | — | — | — | 0 |
| 10 | false | SE-08 | — | — | — | — | — | — | — | — | — | — | — | — | 0 |

And the predictions held on the vehicle state after each report are (compare them as a set, see above):

| Step | Stop | GTFS stop sequence | Kind | Prediction time (ms) | Local time | Affected by wait stop | At end of trip | Delay (s) |
|---|---|---|---|---|---|---|---|---|
| 1 | `13056` | 4 | arrival | 1466438569980 | 12:02:49.980 | true | false | 0 |
| 1 | `14078` | 6 | arrival | 1466440186959 | 12:29:46.959 | true | false | 0 |
| 1 | `14253` | 1 | departure | 1466438100000 | 11:55:00 | true | false | 0 |
| 2 | `13056` | 4 | arrival | 1466438569980 | 12:02:49.980 | true | false | 0 |
| 2 | `14078` | 6 | arrival | 1466440186959 | 12:29:46.959 | true | false | 0 |
| 3 | `13056` | 4 | arrival | 1466438788716 | 12:06:28.716 | false | false | 219 |
| 3 | `14078` | 6 | arrival | 1466440405695 | 12:33:25.695 | false | false | 219 |
| 4 | `14078` | 6 | arrival | 1466440196979 | 12:29:56.979 | false | false | 0 |
| 4 | `15241` | 9 | arrival | 1466440969961 | 12:42:49.961 | false | false | 0 |
| 4 | `17201` | 11 | arrival | 1466440989961 | 12:43:09.961 | false | true | 0 |
| 5 | `14078` | 6 | arrival | 1466440183985 | 12:29:43.985 | false | false | -7 |
| 5 | `15241` | 9 | arrival | 1466440956967 | 12:42:36.967 | false | false | -7 |
| 5 | `17201` | 11 | arrival | 1466440976967 | 12:42:56.967 | false | true | -7 |
| 6 | `15241` | 9 | arrival | 1466440969982 | 12:42:49.982 | false | false | 0 |
| 6 | `17201` | 11 | arrival | 1466440989982 | 12:43:09.982 | false | true | 0 |
| 7 | `15241` | 9 | arrival | 1466440941505 | 12:42:21.505 | false | false | -23 |
| 7 | `17201` | 11 | arrival | 1466440961505 | 12:42:41.505 | false | true | -23 |
| 8 | `17201` | 11 | arrival | 1466440990000 | 12:43:10 | false | true | 0 |

And every one of those predictions has trip `868588900`, is not schedule-based, is not delayed, is not marked "late and subsequent trip", has AVL time and creation time equal to the time of the report that produced it (the report of the same step, except where stated below), has "actual prediction time" equal to its prediction time, and has trip start epoch time 1466438100000

#### AT-E2E-154 — A vehicle that does not move for 14.9 minutes is made unpredictable for lack of progress

- Covers: E2E-045
- Source: recorded from the Java system (`golden/wmata-5a-golden.txt`, sequence `golden-B`)
- Fixture: WMATA 5A, imported as in 3.2

Given the engine state left by the preceding scenarios of this subsection
And vehicle `golden-B`, which the engine has not seen before
And the vehicle reaches stop 14078 fifteen minutes early and is still there at the scheduled time.
When these reports are processed in order, each with assignment ID `SE-08` and assignment type `BLOCK_ID`:

| Step | Epoch time (ms) | Local time | Latitude | Longitude |
|---|---|---|---|---|
| 1 | 1466438100000 | 11:55:00 | 38.953651 | -77.447189 |
| 2 | 1466438580000 | 12:03:00 | 38.951704 | -77.383009 |
| 3 | 1466439300000 | 12:15:00 | 38.896633 | -77.071622 |
| 4 | 1466440197000 | 12:29:57 | 38.896633 | -77.071622 |

Then the state after each report is:

| Step | Predictable | Assignment ID | Block | Trip | Trip index | Stop path index | Segment index | Distance along stop path (m) | Distance remaining (m) | At stop | Layover | Wait stop | Temporal diff. (ms) | Sched. adh. (ms) | Predictions |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | true | SE-08 | SE-08 | `868588900` | 1 | 0 | 0 | 0.000 | 0.000 | 14253 | true | true | 0 | 0 | 2 |
| 2 | true | SE-08 | SE-08 | `868588900` | 1 | 1 | 1 | 5554.174 | 0.000 | 13056 | false | false | -10020 | 0 | 3 |
| 3 | true | SE-08 | SE-08 | `868588900` | 1 | 2 | 0 | 27624.497 | 0.000 | 14078 | false | false | 896978 | 897000 | 2 |
| 4 | false | SE-08 | SE-08 | — | — | — | — | — | — | — | — | — | — | — | 2 |

And the predictions held on the vehicle state after each report are (compare them as a set, see above):

| Step | Stop | GTFS stop sequence | Kind | Prediction time (ms) | Local time | Affected by wait stop | At end of trip | Delay (s) |
|---|---|---|---|---|---|---|---|---|
| 1 | `13056` | 4 | arrival | 1466438569980 | 12:02:49.980 | true | false | 0 |
| 1 | `14078` | 6 | arrival | 1466440186959 | 12:29:46.959 | true | false | 0 |
| 2 | `14078` | 6 | arrival | 1466440196979 | 12:29:56.979 | false | false | 0 |
| 2 | `15241` | 9 | arrival | 1466440969961 | 12:42:49.961 | false | false | 0 |
| 2 | `17201` | 11 | arrival | 1466440989961 | 12:43:09.961 | false | true | 0 |
| 3 | `15241` | 9 | arrival | 1466440072982 | 12:27:52.982 | false | false | -897 |
| 3 | `17201` | 11 | arrival | 1466440092982 | 12:28:12.982 | false | true | -897 |
| 4 | `15241` | 9 | arrival | 1466440072982 | 12:27:52.982 | false | false | -897 |
| 4 | `17201` | 11 | arrival | 1466440092982 | 12:28:12.982 | false | true | -897 |

And every one of those predictions has trip `868588900`, is not schedule-based, is not delayed, is not marked "late and subsequent trip", has AVL time and creation time equal to the time of the report that produced it (the report of the same step, except where stated below), has "actual prediction time" equal to its prediction time, and has trip start epoch time 1466438100000
And at step 4 the vehicle is unpredictable and has no match, but its vehicle state still lists the predictions of step 3 unchanged (their AVL time and creation time are that earlier report's time); they are no longer in the prediction cache

#### AT-E2E-155 — A vehicle that leaves the terminal six minutes late stays about six minutes late

- Covers: E2E-045
- Source: recorded from the Java system (`golden/wmata-5a-golden.txt`, sequence `golden-C`)
- Fixture: WMATA 5A, imported as in 3.2

Given the engine state left by the preceding scenarios of this subsection
And vehicle `golden-C`, which the engine has not seen before
And the second report finds the vehicle still at the terminal six minutes after its scheduled departure.
When these reports are processed in order, each with assignment ID `SE-08` and assignment type `BLOCK_ID`:

| Step | Epoch time (ms) | Local time | Latitude | Longitude |
|---|---|---|---|---|
| 1 | 1466438100000 | 11:55:00 | 38.953651 | -77.447189 |
| 2 | 1466438460000 | 12:01:00 | 38.953651 | -77.447189 |
| 3 | 1466438940000 | 12:09:00 | 38.951704 | -77.383009 |
| 4 | 1466439660000 | 12:21:00 | 38.92692205 | -77.24288485 |

Then the state after each report is:

| Step | Predictable | Assignment ID | Block | Trip | Trip index | Stop path index | Segment index | Distance along stop path (m) | Distance remaining (m) | At stop | Layover | Wait stop | Temporal diff. (ms) | Sched. adh. (ms) | Predictions |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | true | SE-08 | SE-08 | `868588900` | 1 | 0 | 0 | 0.000 | 0.000 | 14253 | true | true | 0 | 0 | 2 |
| 2 | true | SE-08 | SE-08 | `868588900` | 1 | 0 | 0 | 0.000 | 0.000 | 14253 | true | true | -360000 | -360000 | 2 |
| 3 | true | SE-08 | SE-08 | `868588900` | 1 | 1 | 1 | 5554.174 | 0.000 | 13056 | false | false | -10020 | -360000 | 3 |
| 4 | true | SE-08 | SE-08 | `868588900` | 1 | 2 | 0 | 12428.500 | 15195.996 | — | false | false | 12993 | -356984 | 3 |

And the predictions held on the vehicle state after each report are (compare them as a set, see above):

| Step | Stop | GTFS stop sequence | Kind | Prediction time (ms) | Local time | Affected by wait stop | At end of trip | Delay (s) |
|---|---|---|---|---|---|---|---|---|
| 1 | `13056` | 4 | arrival | 1466438569980 | 12:02:49.980 | true | false | 0 |
| 1 | `14078` | 6 | arrival | 1466440186959 | 12:29:46.959 | true | false | 0 |
| 2 | `13056` | 4 | arrival | 1466438929980 | 12:08:49.980 | true | false | 360 |
| 2 | `14078` | 6 | arrival | 1466440546959 | 12:35:46.959 | true | false | 360 |
| 3 | `14078` | 6 | arrival | 1466440556979 | 12:35:56.979 | false | false | 360 |
| 3 | `15241` | 9 | arrival | 1466441329961 | 12:48:49.961 | false | false | 360 |
| 3 | `17201` | 11 | arrival | 1466441349961 | 12:49:09.961 | false | true | 360 |
| 4 | `14078` | 6 | arrival | 1466440543985 | 12:35:43.985 | false | false | 353 |
| 4 | `15241` | 9 | arrival | 1466441316967 | 12:48:36.967 | false | false | 353 |
| 4 | `17201` | 11 | arrival | 1466441336967 | 12:48:56.967 | false | true | 353 |

And every one of those predictions has trip `868588900`, is not schedule-based, is not delayed, is not marked "late and subsequent trip", has AVL time and creation time equal to the time of the report that produced it (the report of the same step, except where stated below), has "actual prediction time" equal to its prediction time, and has trip start epoch time 1466438100000

#### AT-E2E-156 — A report far from the route while at the terminal layover leaves the match at the terminal

- Covers: E2E-045
- Source: recorded from the Java system (`golden/wmata-5a-golden.txt`, sequence `golden-D`)
- Fixture: WMATA 5A, imported as in 3.2

Given the engine state left by the preceding scenarios of this subsection
And vehicle `golden-D`, which the engine has not seen before
And the second report is about 10 km north of the route.
When these reports are processed in order, each with assignment ID `SE-08` and assignment type `BLOCK_ID`:

| Step | Epoch time (ms) | Local time | Latitude | Longitude |
|---|---|---|---|---|
| 1 | 1466438100000 | 11:55:00 | 38.953651 | -77.447189 |
| 2 | 1466438340000 | 11:59:00 | 39.05 | -77.4 |
| 3 | 1466438580000 | 12:03:00 | 38.951704 | -77.383009 |

Then the state after each report is:

| Step | Predictable | Assignment ID | Block | Trip | Trip index | Stop path index | Segment index | Distance along stop path (m) | Distance remaining (m) | At stop | Layover | Wait stop | Temporal diff. (ms) | Sched. adh. (ms) | Predictions |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | true | SE-08 | SE-08 | `868588900` | 1 | 0 | 0 | 0.000 | 0.000 | 14253 | true | true | 0 | 0 | 2 |
| 2 | true | SE-08 | SE-08 | `868588900` | 1 | 0 | 0 | 0.000 | 0.000 | 14253 | true | true | 0 | 0 | 2 |
| 3 | true | SE-08 | SE-08 | `868588900` | 1 | 1 | 1 | 5554.174 | 0.000 | 13056 | false | false | -10020 | 0 | 3 |

And the predictions held on the vehicle state after each report are (compare them as a set, see above):

| Step | Stop | GTFS stop sequence | Kind | Prediction time (ms) | Local time | Affected by wait stop | At end of trip | Delay (s) |
|---|---|---|---|---|---|---|---|---|
| 1 | `13056` | 4 | arrival | 1466438569980 | 12:02:49.980 | true | false | 0 |
| 1 | `14078` | 6 | arrival | 1466440186959 | 12:29:46.959 | true | false | 0 |
| 2 | `13056` | 4 | arrival | 1466438569980 | 12:02:49.980 | true | false | 0 |
| 2 | `14078` | 6 | arrival | 1466440186959 | 12:29:46.959 | true | false | 0 |
| 3 | `14078` | 6 | arrival | 1466440196979 | 12:29:56.979 | false | false | 0 |
| 3 | `15241` | 9 | arrival | 1466440969961 | 12:42:49.961 | false | false | 0 |
| 3 | `17201` | 11 | arrival | 1466440989961 | 12:43:09.961 | false | true | 0 |

And every one of those predictions has trip `868588900`, is not schedule-based, is not delayed, is not marked "late and subsequent trip", has AVL time and creation time equal to the time of the report that produced it (the report of the same step, except where stated below), has "actual prediction time" equal to its prediction time, and has trip start epoch time 1466438100000
And at step 2 no new predictions are generated: the vehicle state lists the predictions of step 1 unchanged (their AVL time and creation time are that earlier report's time), and the match, temporal difference and schedule adherence are those of step 1

#### AT-E2E-157 — A single report in the middle of a stop path is not matched, whoever holds the block

- Covers: E2E-045
- Source: recorded from the Java system (`golden/wmata-5a-golden.txt`, sequence `golden-E`)
- Fixture: WMATA 5A, imported as in 3.2

Given the engine state left by the preceding scenarios of this subsection
And vehicle `golden-E`, which the engine has not seen before
And the scenario is one report, with no heading. `golden-D` holds block `SE-08` when it runs; the outcome is the same as step 1 of AT-E2E-152, where no vehicle held the block, because the cause is the missing heading (06-matching.md, MATCH-130), not the other vehicle.
When these reports are processed in order, each with assignment ID `SE-08` and assignment type `BLOCK_ID`:

| Step | Epoch time (ms) | Local time | Latitude | Longitude |
|---|---|---|---|---|
| 1 | 1466439300000 | 12:15:00 | 38.92692205 | -77.24288485 |

Then the state after each report is:

| Step | Predictable | Assignment ID | Block | Trip | Trip index | Stop path index | Segment index | Distance along stop path (m) | Distance remaining (m) | At stop | Layover | Wait stop | Temporal diff. (ms) | Sched. adh. (ms) | Predictions |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | false | — | — | — | — | — | — | — | — | — | — | — | — | — | 0 |

#### AT-E2E-158 — A trip assignment resolves to the trip's block and matches like a block assignment

- Covers: E2E-045
- Source: recorded from the Java system (`golden/wmata-5a-golden.txt`, sequence `golden-F`)
- Fixture: WMATA 5A, imported as in 3.2

Given the engine state left by the preceding scenarios of this subsection
And vehicle `golden-F`, which the engine has not seen before
And reports carry assignment ID `868588900` with assignment type `TRIP_ID`.
When these reports are processed in order, each with assignment ID `868588900` and assignment type `TRIP_ID`:

| Step | Epoch time (ms) | Local time | Latitude | Longitude |
|---|---|---|---|---|
| 1 | 1466438100000 | 11:55:00 | 38.953651 | -77.447189 |
| 2 | 1466438580000 | 12:03:00 | 38.951704 | -77.383009 |

Then the state after each report is:

| Step | Predictable | Assignment ID | Block | Trip | Trip index | Stop path index | Segment index | Distance along stop path (m) | Distance remaining (m) | At stop | Layover | Wait stop | Temporal diff. (ms) | Sched. adh. (ms) | Predictions |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | true | SE-08 | SE-08 | `868588900` | 1 | 0 | 0 | 0.000 | 0.000 | 14253 | true | true | 0 | 0 | 2 |
| 2 | true | SE-08 | SE-08 | `868588900` | 1 | 1 | 1 | 5554.174 | 0.000 | 13056 | false | false | -10020 | 0 | 3 |

And the predictions held on the vehicle state after each report are (compare them as a set, see above):

| Step | Stop | GTFS stop sequence | Kind | Prediction time (ms) | Local time | Affected by wait stop | At end of trip | Delay (s) |
|---|---|---|---|---|---|---|---|---|
| 1 | `13056` | 4 | arrival | 1466438569980 | 12:02:49.980 | true | false | 0 |
| 1 | `14078` | 6 | arrival | 1466440186959 | 12:29:46.959 | true | false | 0 |
| 2 | `14078` | 6 | arrival | 1466440196979 | 12:29:56.979 | false | false | 0 |
| 2 | `15241` | 9 | arrival | 1466440969961 | 12:42:49.961 | false | false | 0 |
| 2 | `17201` | 11 | arrival | 1466440989961 | 12:43:09.961 | false | true | 0 |

And every one of those predictions has trip `868588900`, is not schedule-based, is not delayed, is not marked "late and subsequent trip", has AVL time and creation time equal to the time of the report that produced it (the report of the same step, except where stated below), has "actual prediction time" equal to its prediction time, and has trip start epoch time 1466438100000

#### AT-E2E-159 — The arrival, departure and vehicle-event rows written for the recorded scenarios

- Covers: E2E-045, E2E-026
- Source: recorded from the Java system (`golden/wmata-5a-golden.txt`, section `DATABASE`)
- Fixture: WMATA 5A, imported as in 3.2

Given scenarios AT-E2E-152 to AT-E2E-158 have run in order in one engine instance
When the asynchronous database writer has drained
Then the arrival and departure rows for the scenario vehicles, ordered by vehicle, time and stop path index, are exactly:

| Vehicle | Kind | Stop | GTFS stop sequence | Stop path index | Time (ms) | Local time | AVL time (ms) | Scheduled time (ms) | Sched. adh. (ms) | Stop path length (m) |
|---|---|---|---|---|---|---|---|---|---|---|
| `golden-A` | departure | `14253` | 1 | 0 | 1466438318737 | 11:58:38.737 | 1466438340000 | 1466438100000 | -218737 | 0.000 |
| `golden-A` | arrival | `13056` | 4 | 1 | 1466438580000 | 12:03:00 | 1466438580000 | — | — | 5554.173 |
| `golden-A` | departure | `13056` | 4 | 1 | 1466438580001 | 12:03:00.001 | 1466439300000 | 1466438580000 | -1 | 5554.173 |
| `golden-A` | arrival | `14078` | 6 | 2 | 1466440183984 | 12:29:43.984 | 1466440197000 | — | — | 27624.496 |
| `golden-A` | departure | `14078` | 6 | 2 | 1466440196999 | 12:29:56.999 | 1466440560000 | 1466440197000 | 1 | 27624.496 |
| `golden-A` | arrival | `15241` | 9 | 3 | 1466440941504 | 12:42:21.504 | 1466440970000 | — | — | 4391.075 |
| `golden-A` | departure | `15241` | 9 | 3 | 1466440970000 | 12:42:50 | 1466440980000 | 1466440970000 | 0 | 4391.075 |
| `golden-A` | arrival | `17201` | 11 | 4 | 1466440980000 | 12:43:00 | 1466440980000 | 1466440980000 | 0 | 151.304 |
| `golden-B` | departure | `14253` | 1 | 0 | 1466438110020 | 11:55:10.020 | 1466438580000 | 1466438100000 | -10020 | 0.000 |
| `golden-B` | arrival | `13056` | 4 | 1 | 1466438580000 | 12:03:00 | 1466438580000 | — | — | 5554.173 |
| `golden-B` | departure | `13056` | 4 | 1 | 1466438580001 | 12:03:00.001 | 1466439300000 | 1466438580000 | -1 | 5554.173 |
| `golden-B` | arrival | `14078` | 6 | 2 | 1466439299999 | 12:14:59.999 | 1466439300000 | — | — | 27624.496 |
| `golden-C` | departure | `14253` | 1 | 0 | 1466438470020 | 12:01:10.020 | 1466438940000 | 1466438100000 | -370020 | 0.000 |
| `golden-C` | arrival | `13056` | 4 | 1 | 1466438940000 | 12:09:00 | 1466438940000 | — | — | 5554.173 |
| `golden-C` | departure | `13056` | 4 | 1 | 1466438940001 | 12:09:00.001 | 1466439660000 | 1466438580000 | -360001 | 5554.173 |
| `golden-D` | departure | `14253` | 1 | 0 | 1466438340000 | 11:59:00 | 1466438580000 | 1466438100000 | -240000 | 0.000 |
| `golden-D` | arrival | `13056` | 4 | 1 | 1466438580000 | 12:03:00 | 1466438580000 | — | — | 5554.173 |
| `golden-F` | departure | `14253` | 1 | 0 | 1466438110020 | 11:55:10.020 | 1466438580000 | 1466438100000 | -10020 | 0.000 |
| `golden-F` | arrival | `13056` | 4 | 1 | 1466438580000 | 12:03:00 | 1466438580000 | — | — | 5554.173 |

And every one of those rows has trip `868588900` and trip index 1
And the vehicle-event rows for the scenario vehicles, ordered by vehicle, time and event type, are exactly:

| Vehicle | Time (ms) | Event type | Predictable | Became unpredictable | Stop | Description |
|---|---|---|---|---|---|---|
| `golden-A` | 1466437800000 | Predictable | true | false | `14253` | Vehicle successfully matched to block assignment and is now predictable. |
| `golden-A` | 1466440980000 | End of block | false | true | `17201` | Block assignment SE-08 ended for vehicle so it was made unpredictable. |
| `golden-B` | 1466438100000 | Predictable | true | false | `14253` | Vehicle successfully matched to block assignment and is now predictable. |
| `golden-B` | 1466440197000 | No progress | false | true | `14078` | Vehicle only traveled 0.0m over the last 14.9 min which is below minDistanceForNoProgress of 60.0m so was made unpredictable. |
| `golden-C` | 1466438100000 | Assignment Grabbed | false | true | `14078` | Assigning vehicleId=golden-D to blockId=SE-08 but vehicleId=golden-C already assigned to that block so removing assignment from vehicleId=golden-C. |
| `golden-C` | 1466438100000 | Predictable | true | false | `14253` | Vehicle successfully matched to block assignment and is now predictable. |
| `golden-C` | 1466438460000 | Not leaving terminal | true | false | `14253` | Vehicle golden-C still at stop 14253 "DULLES AIRPORT MAIN TERMINAL + ARRIVALS/DOOR" for route "5A - DC-DULLES" -6.0 min (late). Scheduled departure time was 11:55:00 |
| `golden-C` | 1466438940000 | Left terminal late | true | false | `13056` | Vehicle golden-C left stop 14253 "DULLES AIRPORT MAIN TERMINAL + ARRIVALS/DOOR" for route "5A - DC-DULLES" -6.2 min (late). Scheduled departure time was *(time text; see note)* |
| `golden-D` | 1466438100000 | Assignment Grabbed | false | true | `13056` | Assigning vehicleId=golden-F to blockId=SE-08 but vehicleId=golden-D already assigned to that block so removing assignment from vehicleId=golden-D. |
| `golden-D` | 1466438100000 | Predictable | true | false | `14253` | Vehicle successfully matched to block assignment and is now predictable. |
| `golden-E0` | 1466437800000 | Assignment Grabbed | false | true | `14078` | Assigning vehicleId=golden-A to blockId=SE-08 but vehicleId=golden-E0 already assigned to that block so removing assignment from vehicleId=golden-E0. |
| `golden-E0` | 1466440197000 | Predictable | true | false | `14078` | Vehicle successfully matched to block assignment and is now predictable. |
| `golden-F` | 1466438100000 | Predictable | true | false | `14253` | Vehicle successfully matched to block assignment and is now predictable. |

And every one of those rows has trip `868588900` and block `SE-08`

Notes on these values.

- Stop path lengths are stored as 32-bit floats, so 5554.174 m is stored as
  5554.173 and 27624.497 m as 27624.496.
- An arrival at an intermediate stop has no scheduled time and no schedule
  adherence; a departure does. See 07-arrivals-departures-headways-holding.md.
- `golden-A` step 6 is at stop 14078 at 12:29:57.000, but its arrival there is
  recorded 13.016 s earlier, and its departure from stop 14253 is recorded at
  11:58:38.737 although the vehicle was last seen there at 11:55:00. Neither
  time is interpolated. The departure time is the new report's time minus the
  expected travel time from the stop to the new match (11:59:00 minus
  21.263 s). The arrival time is the previous report's time plus the expected
  travel time from the previous match to the stop. Both are subject to the
  limits in 07-arrivals-departures-headways-holding.md.
- No recorded scenario passes a stop between two consecutive reports, so the
  rules for intermediate stops in 07 are not covered by these values.
- The "previous report" in those rules is the report before the current one
  in the vehicle's history, whether or not it matched. `golden-D` shows it:
  its departure from stop 14253 is at 11:59:00.000, the time of its unmatched
  step 2 report, where `golden-F`, which sends the same reports without that
  one, departs at 11:55:10.020.
- An "Assignment Grabbed" event is written for the vehicle that loses the
  block. Its time is the engine clock, which in these scenarios equals the
  time of the report of the vehicle that takes the block. Because the
  scenarios move the clock backwards, those times are earlier than the losing
  vehicle's own events.
- The "Left terminal late" description ends with a scheduled departure time
  that the Java system formats in the host's default time zone with a zone
  abbreviation: on the recording host it read `08:55:00 PDT` for an agency in
  New York. It is therefore not reproduced in the table. A reimplementation
  SHOULD format it in the agency time zone (`11:55:00 EDT`). The "Not leaving
  terminal" description formats seconds after midnight with no zone and reads
  `11:55:00` on every host. The full recorded text is in the golden file.
- `golden-E0` and `golden-E` produce no arrival or departure rows. `golden-E`
  produces no vehicle event.

## 7. Open questions

1. **Why do the pipeline harness and the trace replayer import with
   different maximum distances between stops (1000.0 m and 6000.0 m)?** No
   comment in the Java says. The effect at 1000.0 m is known: the import
   does not find four of the five stops of trip `868588900` on the shape
   and joins them with straight segments (AT-E2E-150 and its notes). What
   the 6000.0 m import produces, for the 5A fixture and for the three trace
   fixtures, was not recorded. The pipeline scenarios were observed with
   1000.0 and the replay scenarios with 6000.0, so E2E-014 keeps both, and
   the values of section 6.19 hold only for 1000.0.
2. **Should AT-E2E-051 assert exact stop path indices?** The Java tests
   assert only 0, "not smaller" and "greater than the first". The recorded
   scenarios give the values for the 1000.0 m import: stops `14253`,
   `13056`, `14078`, `15241` and `17201` of trip `868588900` end stop paths
   0, 1, 2, 3 and 4 (AT-E2E-150), and a vehicle reported at each of the
   first four in turn is matched to indices 0 to 3 (AT-E2E-153; the report
   at the last stop ends the block). AT-E2E-051 is left as the Java test
   has it; its reports are at the `stops.txt` positions, which for stop
   `14253` is not the position the recorded scenarios use.
3. **What makes the Java replay non-deterministic?** Section 5.2 lists five
   candidates found by reading. None was confirmed. The project's own
   document suspects unordered collections.
4. **Which "allowable early" limit did the schedule-adherence tests hit?**
   The Java comment names `allowableEarlySeconds=180`, but the only
   parameter with that value in the test configuration belongs to the
   automatic block assigner, which is disabled (section 6.5).
5. **Derived expectations in AT-E2E-140.** These are not backed by an
   existing test and need confirming against the Java reference: prediction
   times never decrease along the trip (true of every list recorded in
   section 6.19, which does not make it a rule); the TripUpdates feed has
   exactly one entity; which timeout rule applies after the second report
   (AT-E2E-150 records that stop `13056` is not a wait stop, so the general
   rule should apply alone; the chosen instant satisfies both rules); the
   contents of the VehiclePositions entity after a timeout; the `Timeout`
   event row.
6. **Latent race in the Java harness.** The timeout handler thread runs on
   a 30-second wall-clock timer while tests move the engine clock forward
   by up to 35 minutes (E2E-020 quirk). No failure has been attributed to
   it, but it is a plausible source of rare failures in a slow run.
7. **Which database should the Go pipeline tier run on?** The Java tiers
   use in-memory HSQL only; production uses PostgreSQL. This section
   requires only that the harness database starts empty and is private to
   the test.
8. **Files in the fixture directories that no test uses** (section 3.1):
    `transitime_test.zip`, the copy of the 5A feed under the integration
    module's main resources, `AvlReports_4-22-16_8087.csv`, and the spare
    trace `D20_7198.csv` with its GTFS. Whether to carry them into the Go
    repository is the owner's decision. E2E-001 requires only the ones
    listed as used; `D20_7198.csv` is worth keeping as a second
    block-change trace for the differential plan.
