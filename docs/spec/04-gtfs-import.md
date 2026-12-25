# 04 — GTFS import and the in-memory configuration snapshot

> **Tie-breaker.** Where this section and the Java code disagree, the Java code
> decides, except where the section states a departure on purpose. See
> [00-conventions.md](00-conventions.md#the-tie-breaker-the-java-decides).

## 1. Scope

This section specifies two things.

1. **The GTFS importer.** A batch program that reads a GTFS static feed (a
   directory of CSV files), transforms it into TransitClock's own configuration
   objects (routes, stops, trips, trip patterns, stop paths, blocks, calendars,
   schedule-based travel times), and writes them to the database under a new
   *configuration revision*.
2. **The configuration snapshot.** The in-memory copy of one configuration
   revision that the long-running prediction process loads at start-up and
   answers lookups from (`DbConfig`).

It also covers the small helpers that live in the same Java package: the title
formatter, the periodic GTFS download module, the nearest-stop finder and the
GTFS CSV writers.

Java sources covered, relative to `transitclock/src/main/java/org/transitclock/`:

- `applications/GtfsFileProcessor.java`
- `gtfs/GtfsData.java`, `gtfs/StopPathProcessor.java`, `gtfs/BlocksProcessor.java`,
  `gtfs/TravelTimesProcessorForGtfsUpdates.java`, `gtfs/DbWriter.java`,
  `gtfs/TitleFormatter.java`, `gtfs/DbConfig.java`, `gtfs/GtfsUpdatedModule.java`,
  `gtfs/HttpGetGtfsFile.java`, `gtfs/StopsByLoc.java`, `gtfs/GtfsLoggingAppender.java`,
  `gtfs/Test.java`
- `gtfs/gtfsStructs/*`, `gtfs/readers/*`, `gtfs/writers/*`

Not covered here:

- The persistent entities and their tables: see `01-domain-model-and-schema.md`.
  This section states only the values the importer computes for them.
- The CSV reader base class, time-of-day parsing, the geometry primitives
  (`Geo`, `Location`, `Vector`), zip extraction and the HTTP file fetcher: see
  `03-utilities.md`. This section states which primitive is used at each step.
- The configuration-file framework and logging set-up: see
  `02-configuration-and-runtime.md`.
- The offline recomputation of travel times from historical data
  (`UpdateTravelTimes`): see `09-travel-times-and-prediction-accuracy.md`. This
  section covers only the travel times created or carried over at import time.

## 2. Concepts

**GTFS feed.** A directory of CSV text files (`routes.txt`, `stops.txt`, …)
defined by the GTFS static specification. The importer accepts a directory, a
zip file, or a URL of a zip file.

**Extension column.** A column that is not part of standard GTFS but that the
importer reads when present, for example `route_order` in `routes.txt` or
`wait_stop` in `stops.txt`. Extension columns normally appear in supplemental
files but are read from the main files too.

**Supplemental directory.** An optional second directory holding files with the
same names as GTFS files. Each row *overrides*, *adds to* or *deletes from* the
main feed. It lets an operator correct a feed without editing the agency's
files.

**Configuration revision (`configRev`).** An integer that labels one complete
import. Every configuration row in the database carries it. Several revisions
coexist in the same tables.

**Travel-times revision (`travelTimesRev`).** An integer that labels one
complete set of travel times. An import always produces a new one.

**Active revisions.** A single database row (`ActiveRevisions`) that names the
`configRev` and `travelTimesRev` the prediction process should load.

**Stop time.** One row of `stop_times.txt`: a trip visiting a stop.

**Stop path.** The piece of a trip pattern that leads *to* one stop: the stop,
its position in the pattern, and the polyline (a list of latitude/longitude
points) from the previous stop to this stop. The first stop path of a pattern
leads to the first stop. By default it runs from the first point of the shape
to that stop and can have substantial length; it has zero length when the
shape starts at the stop, when the first stop is too far from the shape, or
with `-trimPathBeforeFirstStopOfTrip` (GTFS-224, GTFS-226).

**Trip pattern.** A distinct ordered list of stop paths on one shape. Many trips
share one trip pattern. In GTFS terms: all trips with the same `shape_id`, the
same route, the same stop sequence and the same `stop_sequence` numbering.

**Schedule time.** The arrival and/or departure time of a trip at one stop,
in seconds after midnight of the service day. Values may exceed 86400.

**Block.** The work one vehicle does in one service day: an ordered list of
trips sharing a `block_id` and a `service_id`. Vehicles are assigned to blocks.

**Unscheduled block.** A block invented by the importer for a route that has no
real vehicle assignments, so that a vehicle can be assigned to "the route"
all day.

**Frequency-based trip.** A trip listed in `frequencies.txt`. With
`exact_times` true the importer expands it into one concrete trip per departure;
with `exact_times` false the trip is kept once per frequency row and flagged as
having no schedule.

**Wait stop.** A stop at which a vehicle is expected to hold until its scheduled
departure time. **Layover stop.** A stop at which a vehicle may sit for a long
break before the trip starts. **Schedule-adherence stop.** A stop at which
schedule adherence is measured. All three are flags on a stop path.

**Schedule-based travel times.** Travel times and stop dwell times derived only
from the timetable, used until real travel times have been measured.

**Title formatter.** A text filter applied to route, stop and headsign names:
optional capitalisation followed by a list of regular-expression replacements.

**Proper route ID.** The route ID a trip is filed under after applying the
`parent_route_id` extension column. Without that column it equals `route_id`.

## 3. Requirements

### 3.1 Command line and process lifecycle

**[GTFS-001]** (Core) The importer MUST be a stand-alone batch program that
performs one import and exits. Its inputs are the command-line options in the
table below, the configuration parameters in section 4, and the database
connection. *Source: `applications/GtfsFileProcessor.java` `main()`.*

Options use a single dash and the long name shown (the Java program uses
Apache commons-cli with a `BasicParser`).

| Option | Argument | Default | Meaning |
|---|---|---|---|
| `-h` | none | | Print usage to standard output and exit with status 0. |
| `-c`, `--config` | file name | none | Configuration file to load before anything else. |
| `-n`, `--notes` | text | none | Free text stored with the configuration revision. |
| `-gtfsUrl` | URL | none | Download the feed zip from this URL. |
| `-gtfsZipFileName` | file name | none | Use this local zip file. |
| `-unzipSubdirectory` | directory | none | Where to put unzipped files; see [GTFS-004]. |
| `-gtfsDirectoryName` | directory | none | Use this directory of already-unzipped files. |
| `-supplementDir` | directory | none | Supplemental directory; see 3.4. |
| `-regexReplaceFile` | file name | none | Title-formatter replacement file; see 3.6. |
| `-pathOffsetDistance` | metres (double) | 0.0 | Shift every shape this far to the right of its direction of travel; negative shifts left. |
| `-maxStopToPathDistance` | metres (double) | 60.0 | A stop farther than this from its shape is reported and the path is bent through the stop. |
| `-maxDistanceForEliminatingVertices` | metres (double) | 3.0 | Vertex-elimination tolerance; see [GTFS-232]. |
| `-defaultWaitTimeAtStopMsec` | milliseconds (int) | 10000 | Dwell time per stop assumed when deriving travel times from the schedule. |
| `-maxSpeedKph` | km/h (double) | 97.0 | Speed cap when deriving travel times from the schedule. |
| `-maxTravelTimeSegmentLength` | metres (double) | 200.0 | Longest travel-time segment; longer stop paths are divided. |
| `-maxDistanceBetweenStops` | metres (double) | 6000.0 | How far along a shape to look for the next stop; see [GTFS-222]. |
| `-disableSpecialLoopBackToBeginningCase` | none | off | See [GTFS-221]. |
| `-storeNewRevs` | none | off | Make the new revisions the active ones; see 3.7. |
| `-skipDeleteRevs` | none | off | Do not delete existing rows of the target revision before writing; see [GTFS-293]. |
| `-trimPathBeforeFirstStopOfTrip` | none | off | See [GTFS-226]. |
| `-integrationTest` | none | off | Accepted and ignored. |

**[GTFS-002]** (Core) A numeric option whose argument cannot be parsed MUST be
reported as an error and replaced by its default; the import continues. An
unknown option or a missing argument MUST print the problem and the usage text
and exit with status 0 without importing. *Source:
`applications/GtfsFileProcessor.java` `processCommandLineOptions()`,
`getDoubleCommandLineOption()`, `getIntegerCommandLineOption()`.*

> **Quirk.** The usage text for `-maxDistanceForEliminatingVertices` says the
> default is 0.0; the code uses 3.0. A reimplementation MUST use 3.0 and SHOULD
> print the correct number.

> **Quirk.** The Java program reads an option named `-configRev` (integer,
> default −1) but never registers it with the option parser, so passing it on
> the command line is rejected as an unknown option. An explicit configuration
> revision can therefore be supplied only by code that calls the importer
> programmatically (the test harnesses do). A reimplementation SHOULD register
> the option; see [GTFS-076] for its meaning.

**[GTFS-003]** (Core) Exactly one of `-gtfsUrl`, `-gtfsZipFileName` and
`-gtfsDirectoryName` MUST be given. Otherwise the import fails with an
illegal-argument error before any file is read or downloaded. The Java
program has one message per case; the wording is not part of the contract:

| Case | Java message |
|---|---|
| none of the three | `For GtfsFileProcessor must specify the addOptionGtfsUrl(), the addOptionGtfsZipFileName(), or the addOptionGtfsDirName() option.` |
| `-gtfsUrl` and `-gtfsZipFileName` | `For GtfsFileProcessor both the addOptionGtfsUrl() and the addOptionGtfsZipFileName() options were specified but only allowed to specify one or the other` |
| `-gtfsDirectoryName` with either of the others | `For GtfsFileProcessor both the addOptionGtfsDirName() and the addOptionGtfsUrl() or addOptionGtfsZipFileName() options were specified but only allowed to specify one or the other` |

The cases are tested in that order, so all three options together give the
second message. The error is one of the exceptions of [GTFS-008]: it is
logged and the Java program still exits with status 0. *Source:
`applications/GtfsFileProcessor.java` `obtainGtfsFiles()`.*

**[GTFS-004]** (Core) Obtaining the files MUST work as follows.

1. If `-gtfsUrl` is given, download the URL to a local file ([GTFS-365]) and
   treat that file as if it had been given with `-gtfsZipFileName`.
   `-unzipSubdirectory`, when given, is used as the download directory.
2. If a zip file is in use, extract every entry. The target directory is the
   directory containing the zip file; if `-unzipSubdirectory` is given and
   starts with the path separator it replaces the target directory, otherwise
   it is appended to it. The extraction result becomes the GTFS directory. The
   zip file's last-modified time is remembered for [GTFS-297].
3. Otherwise the GTFS directory is `-gtfsDirectoryName`.

With `-gtfsUrl`, steps 1 and 2 both use `-unzipSubdirectory`, so the value is
applied twice:

| Options | Zip file saved as | Files extracted into |
|---|---|---|
| `-gtfsUrl http://h/f/gtfs.zip` | `<home>/gtfs/<agencyId>/<MM-dd-yyyy>/gtfs.zip` ([GTFS-365]) | `<home>/gtfs/<agencyId>/<MM-dd-yyyy>` |
| `-gtfsUrl http://h/f/gtfs.zip -unzipSubdirectory rel` | `rel/gtfs.zip` | `rel/rel` (appended to the zip file's directory) |
| `-gtfsUrl http://h/f/gtfs.zip -unzipSubdirectory /abs` | `/abs/gtfs.zip` | `/abs` (replaces the zip file's directory) |
| `-gtfsZipFileName /d/gtfs.zip -unzipSubdirectory rel` | — | `/d/rel` |

If the download fails ([GTFS-365] reports "no file"), there is no zip file
and no GTFS directory; no `agency.txt` is found and the run ends as in
[GTFS-005].

*Source: `applications/GtfsFileProcessor.java` `obtainGtfsFiles()`;
`utils/Zip.java` `unzip()`.*

> **Security note.** A reimplementation MUST reject an archive entry whose name
> resolves outside the target directory.
> It MAY also skip entries in subdirectories, since only top-level `.txt`
> files are read.

**[GTFS-005]** (Core) Before any database access the importer MUST read
`agency.txt` from the GTFS directory and set the process-wide default time zone
to the `agency_timezone` of its **first** row. If `agency.txt` cannot be read or
has no rows the process MUST log an error and exit with status −1 (255 on
POSIX). *Source: `applications/GtfsFileProcessor.java` `setTimezone()`;
`gtfs/GtfsData.java` `getDateFormatter()`.*

> **Porting note.** Java sets `TimeZone.setDefault`, which changes how every
> date is formatted and how the database driver converts timestamps. In Go,
> carry an explicit `*time.Location` instead of mutating global state, and use
> it wherever this section says "the agency time zone".

**[GTFS-006]** (Core) The steps of one run MUST be, in order: obtain the files
([GTFS-004]); set the time zone ([GTFS-005]); build the title formatter (3.6);
run the transformation and write the database (3.8 onward); log the title
replacements that had no effect ([GTFS-072]); clean up ([GTFS-007]). A step
that fails ends the run at that point: when the transformation or the
database write fails, or a fatal condition of [GTFS-312] is met, the
unused-rule report is not logged and the clean-up of [GTFS-007] does not
happen, so the extracted `.txt` files remain. *Source:
`applications/GtfsFileProcessor.java` `process()` (no `finally`), `main()`.*

**[GTFS-007]** (Core) If a zip file was used, the importer MUST afterwards
delete every file whose name ends in `.txt` from the directory the files were
extracted to. Failures to delete are logged and ignored. A directory given with
`-gtfsDirectoryName` is never touched. *Source:
`applications/GtfsFileProcessor.java` `cleanupGtfsFiles()`.*

> **Quirk.** The clean-up deletes *every* `.txt` file in that directory, not
> only the ones it extracted. With no `-unzipSubdirectory` that is the directory
> holding the zip file. A reimplementation SHOULD delete only what it extracted.

**[GTFS-008]** (Core) Exit status. The Java program exits with status 0 after
the run whether or not the import succeeded: any exception thrown by the run is
logged and swallowed. It exits with −1 only from the explicit fatal checks
listed in [GTFS-312] and when the `-c` configuration file cannot be read.
*Source: `applications/GtfsFileProcessor.java` `main()`.*

> **Quirk.** A failed database write therefore reports success to the shell.
> A reimplementation SHOULD exit non-zero on any failure. Scripts written for
> the Java program cannot be relying on a non-zero status for these failures,
> so this change is safe.

**[GTFS-009]** (Legacy) When the JVM system property
`transitclock.core.integrationTest` is set (to any value) the Java `main` does
not exit; it sets the system property `transitclock.core.gtfsImported` to
`true` and returns, so that a test can run the importer in-process. A
reimplementation needs an equivalent "run as a library call" entry point but
need not use properties. *Source: `applications/GtfsFileProcessor.java`
`main()`.*

### 3.2 Input files

**[GTFS-020]** (Core) The importer MUST read the following files from the GTFS
directory. A missing *required* file is logged as an error; a missing optional
file is logged at info level. Neither is fatal by itself: the reader returns an
empty list, and the fatal checks in [GTFS-312] decide whether the run can
continue. *Source: `gtfs/readers/*`; `utils/csv/CsvBaseReader.java`.*

| File | Required | Row filter | Used for |
|---|---|---|---|
| `agency.txt` | yes | none | time zone, agencies |
| `routes.txt` | yes | route filter | routes |
| `stops.txt` | yes | none | stops |
| `trips.txt` | yes | trip filter and route filter | trips |
| `stop_times.txt` | yes | trip filter | schedule, trip patterns |
| `calendar.txt` | no | none | service calendars |
| `calendar_dates.txt` | no | none | service exceptions |
| `shapes.txt` | no | none | stop-path geometry |
| `frequencies.txt` | no | trip filter | frequency-based trips |
| `fare_attributes.txt` | no | none | copied to the database |
| `fare_rules.txt` | no | none | copied to the database |
| `transfers.txt` | no | none | copied to the database |
| `feed_info.txt` | no | none | **not imported** |

The filters are defined in 3.5.

> **Quirk.** A reader and a row structure exist for `feed_info.txt`, but the
> importer never calls them (only the debugging program `gtfs/Test.java` does).
> Nothing from `feed_info.txt` reaches the database. A reimplementation MAY
> skip the file entirely.

**[GTFS-021]** (Core) CSV conventions that the rest of this section relies on
(the full rules are in `03-utilities.md`):

- files are UTF-8 (invalid bytes become U+FFFD), a leading byte-order mark is
  skipped, the first record is
  the header, and a record whose first character is `-` is a comment;
- every value is trimmed; an empty value is treated as absent (null);
- a column that is absent from the header yields null for every row;
- a *required* column or value that is absent logs an error naming the file,
  line and column, and yields null; the row is still created, unless the value
  has to be a number or a time, in which case the next rule applies;
- a row in which a required number or time is absent or cannot be parsed is
  logged as an error and skipped (for some values Java aborts the import
  instead, see the Quirk);
- a Boolean is true only for the exact values `1`, `t` or `true`; any other
  non-empty value is false; an absent value is null;
- an optional integer or double that fails to parse logs an error and is null.

*Source: `utils/csv/CsvBase.java`; `utils/csv/CsvBaseReader.java`.*

> **Quirk (Java defect; do not copy).** Java skips a row only for a
> number-format or date-parse error. Any other error while a row is being
> constructed ends the whole import before anything is written, and the
> program still exits with status 0. This happens for a time without a colon
> (`1243`) and for a latitude without a longitude in `shapes.txt` or an absent
> `price` in `fare_attributes.txt` (all three observed), and by the same code
> for an absent `start_time` or `end_time` in `frequencies.txt`. A
> reimplementation MUST skip the row, as the rule above says.

> **Quirk.** The filter readers read `trip_id` and `route_id` directly from the
> record. If `trips.txt`, `stop_times.txt` or `frequencies.txt` has no `trip_id`
> column, or `routes.txt`/`trips.txt` has no `route_id` column, the CSV library
> throws and the file fails to load instead of producing a "missing column"
> message. A reimplementation MAY report this more clearly.

### 3.3 Columns

In the tables below "Req." means the column is required in the main file. In a
supplemental file only the columns marked **key** are required (which missing
keys Java logs there differs by file and need not be copied). "Ext." marks a
TransitClock extension column. Types: *string*; *int* (decimal integer);
*double*; *bool* ([GTFS-021]); *time* (seconds after midnight, see
[GTFS-031]).

**[GTFS-022]** (Core) `agency.txt`. *Source: `gtfs/gtfsStructs/GtfsAgency.java`.*

| Column | Type | Req. | Notes |
|---|---|---|---|
| `agency_id` | string | no (key) | May be absent in a single-agency feed. |
| `agency_name` | string | yes | |
| `agency_url` | string | yes | |
| `agency_timezone` | string | yes | IANA zone name; see [GTFS-005]. |
| `agency_lang` | string | no | |
| `agency_phone` | string | no | |
| `agency_fare_url` | string | no | |

**[GTFS-023]** (Core) `routes.txt`. *Source: `gtfs/gtfsStructs/GtfsRoute.java`.*

| Column | Type | Req. | Notes |
|---|---|---|---|
| `route_id` | string | yes (key) | |
| `agency_id` | string | no | |
| `route_short_name` | string | no | Also a supplemental key; see [GTFS-052]. |
| `route_long_name` | string | no | |
| `route_desc` | string | no | |
| `route_type` | string | yes | Stored as text, not validated. |
| `route_url` | string | no | Read, not stored. |
| `route_color` | string | no | |
| `route_text_color` | string | no | |
| `route_order` | int | no, Ext. | Explicit position in the route list; see [GTFS-097]. |
| `hidden` | bool | no, Ext. | Route is hidden in user interfaces. |
| `remove` | bool | no, Ext. | Route is dropped from the import; see [GTFS-095]. |
| `unscheduled_block_suffix` | string | no, Ext. | When present, create unscheduled blocks; see [GTFS-208]. |
| `parent_route_id` | string | no, Ext. | See [GTFS-092]. |
| `break_time` | int (seconds) | no, Ext. | Minimum layover break for the route's layover stops. |
| `max_distance` | double (metres) | no, Ext. | Per-route override of how far a vehicle may be from the route. |

**[GTFS-024]** (Core) `stops.txt`. *Source: `gtfs/gtfsStructs/GtfsStop.java`.*

| Column | Type | Req. | Notes |
|---|---|---|---|
| `stop_id` | string | yes (key) | |
| `stop_code` | int | no | A non-numeric code is silently treated as absent (nothing is logged); [GTFS-101] then falls back to the stop ID. |
| `stop_name` | string | yes | |
| `stop_desc` | string | no | Read, not stored. |
| `stop_lat` | double | yes | In a supplemental row an absent value is NaN, meaning "no override". |
| `stop_lon` | double | yes | Same. |
| `zone_id` | string | no | Read, not stored. |
| `stop_url` | string | no | Read, not stored. |
| `location_type` | string | no | Read, not stored; stations and entrances are **not** filtered out. |
| `parent_station` | string | no | Read, not stored. |
| `stop_timezone` | string | no | Read, not stored. |
| `wheelchair_boarding` | string | no | Read, not stored. |
| `timepoint` | bool | no, Ext. | Stop is a schedule-adherence stop for every trip. |
| `layover_stop` | bool | no, Ext. | Overrides the layover rule in [GTFS-146]. |
| `wait_stop` | bool | no, Ext. | Overrides the wait-stop rule in [GTFS-147]. |
| `hidden` | bool | no, Ext. | Stop is hidden in user interfaces. |
| `deleteFromRoutes` | string | no, Ext. | See [GTFS-138]. |
| `deleteFirstStopFromRoutes` | string | no, Ext. | See [GTFS-138]. |

**[GTFS-025]** (Core) `trips.txt`. *Source: `gtfs/gtfsStructs/GtfsTrip.java`.*

| Column | Type | Req. | Notes |
|---|---|---|---|
| `route_id` | string | yes | |
| `service_id` | string | yes | |
| `trip_id` | string | yes (key) | |
| `trip_headsign` | string | no | |
| `trip_short_name` | string | no | Defaulted; see [GTFS-121]. Also a supplemental key. |
| `direction_id` | string | no | Stored as text (`0`, `1` or absent). |
| `block_id` | string | no | Rewritten by [GTFS-122]; defaulted by [GTFS-156]. |
| `shape_id` | string | no | |
| `wheelchair_accessible` | int | no | Read, not stored. |
| `bikes_allowed` | int | no | Read, not stored. |

**[GTFS-026]** (Core) `stop_times.txt`. *Source:
`gtfs/gtfsStructs/GtfsStopTime.java`.*

| Column | Type | Req. | Notes |
|---|---|---|---|
| `trip_id` | string | yes (key) | |
| `stop_id` | string | yes (key) | |
| `stop_sequence` | int | yes | Rows of a trip are ordered by this value. |
| `arrival_time` | time | no | |
| `departure_time` | time | no | |
| `stop_headsign` | string | no | Used only as a fallback trip headsign; see [GTFS-155]. |
| `pickup_type` | string | no | Read, not used. |
| `drop_off_type` | string | no | Read, not used. |
| `shape_dist_traveled` | double | no | Used only as an early-exit hint in shape matching; see [GTFS-222]. |
| `timepoint` | bool | no | True makes the stop a schedule-adherence stop for this trip. |
| `delete` | bool | no, Ext. | Supplemental only: remove this stop time. |
| `max_distance` | double (metres) | no, Ext. | Per-stop-path override of the allowed distance from the path. |
| `max_speed` | double (m/s) | no, Ext. | Per-stop-path speed limit. |

> **Quirk.** In GTFS, `timepoint` = 0 means "times are approximate" and an
> empty value means "exact". The importer treats the column purely as a Boolean
> flag: `1` marks a schedule-adherence stop, and `0` and empty both mean "not
> flagged". Copy this.

**[GTFS-027]** (Core) `shapes.txt`. *Source: `gtfs/gtfsStructs/GtfsShape.java`.*

| Column | Type | Req. | Notes |
|---|---|---|---|
| `shape_id` | string | yes (key) | |
| `shape_pt_sequence` | int | yes (key) | Points of a shape are ordered by this value. |
| `shape_pt_lat` | double | yes | |
| `shape_pt_lon` | double | yes | |
| `shape_dist_traveled` | double | no | Read, not used. |
| `delete` | bool | no, Ext. | Supplemental only: remove this point. |

> **Quirk.** The longitude is parsed only when the *latitude* text is present:
> `lon = (latText != null) ? parse(lonText) : NaN`. A supplemental row that
> gives a longitude without a latitude loses the longitude. Copy or fix; no
> known feed depends on it. A latitude without a longitude aborts the import
> (Quirk under [GTFS-021]).

**[GTFS-028]** (Core) `calendar.txt` and `calendar_dates.txt`. *Source:
`gtfs/gtfsStructs/GtfsCalendar.java`, `GtfsCalendarDate.java`.*

| File | Column | Type | Req. | Notes |
|---|---|---|---|---|
| `calendar.txt` | `service_id` | string | yes | |
| | `monday` … `sunday` | string | yes | The day is in service only if the value is exactly `1`. |
| | `start_date`, `end_date` | string `yyyyMMdd` | yes | Parsed in the agency time zone; see [GTFS-106]. |
| `calendar_dates.txt` | `service_id` | string | yes | |
| | `date` | string `yyyyMMdd` | yes | |
| | `exception_type` | string | yes | `1` adds service; anything else removes it. |

**[GTFS-029]** (Extended) `frequencies.txt`. *Source:
`gtfs/gtfsStructs/GtfsFrequency.java`.*

| Column | Type | Req. | Notes |
|---|---|---|---|
| `trip_id` | string | yes | |
| `start_time` | time | yes | |
| `end_time` | time | yes | |
| `headway_secs` | int | yes | |
| `exact_times` | bool | no | Absent means false. |

**[GTFS-030]** (Extended) `fare_attributes.txt`, `fare_rules.txt`,
`transfers.txt`. These are copied to the database with the configuration
revision added and are not otherwise used by the importer. *Source:
`gtfs/gtfsStructs/GtfsFareAttribute.java`, `GtfsFareRule.java`,
`GtfsTransfer.java`.*

| File | Column | Type | Req. |
|---|---|---|---|
| `fare_attributes.txt` | `fare_id` | string | yes |
| | `price` | float | yes |
| | `currency_type` | string | yes |
| | `payment_method` | string | yes |
| | `transfers` | string | no |
| | `transfer_duration` | int | no |
| `fare_rules.txt` | `fare_id` | string | yes |
| | `route_id`, `origin_id`, `destination_id`, `contains_id` | string | no |
| `transfers.txt` | `from_stop_id`, `to_stop_id`, `transfer_type` | string | yes |
| | `min_transfer_time` | int | no |

**[GTFS-031]** (Core) Times of day MUST be parsed as `[-]H…H:MM[:SS]`: an
optional leading minus sign, hours of any number of digits with no upper bound,
minutes, and optional seconds (absent seconds are 0). The result is
`hours × 3600 + minutes × 60 + seconds`, negated if the minus sign is present.
`25:10:00` is 90600. Text that does not match makes the row fail to parse
([GTFS-021]; for text without a colon see the Quirk there). *Source: `utils/Time.java` `parseTimeOfDay()`.*

### 3.4 Supplemental directory

**[GTFS-050]** (Extended) When `-supplementDir` is given, the importer MUST
look in that directory for `agency.txt`, `routes.txt`, `stops.txt`,
`trips.txt`, `stop_times.txt` and `shapes.txt`. Every one is optional. Other
file names are ignored. Supplemental files are read with the same column
definitions as the main files except that only the key columns are required,
and **the route and trip filters of 3.5 are not applied to them**. *Source:
`gtfs/readers/Gtfs*SupplementReader.java`.*

**[GTFS-051]** (Extended) Combining a main row with a supplemental row MUST
produce a row in which every column takes the supplemental value when that
value is present (non-null; for stop latitude and longitude, not NaN) and the
main value otherwise. Exceptions: a route's `route_id` and a stop's `stop_id`
always come from the main row. *Source: two-argument constructors of
`gtfs/gtfsStructs/GtfsAgency.java`, `GtfsRoute.java`, `GtfsStop.java`,
`GtfsTrip.java`, `GtfsStopTime.java`, `GtfsShape.java`.*

**[GTFS-052]** (Extended) Matching rules per file:

| File | A supplemental row matches the main row with… | No match |
|---|---|---|
| `agency.txt` | the same `agency_id` (both absent counts as the same) | error, row ignored |
| `routes.txt` | the same `route_id` (after [GTFS-092]); or, when the supplemental `route_id` is absent, the first main row in file order with the same `route_short_name` | warning, row ignored |
| `stops.txt` | the same `stop_id` | error, row ignored |
| `trips.txt` | the same `trip_id`; or, **only when the supplemental `trip_id` is absent**, the first main row in file order with the same `trip_short_name`. A supplemental row that has a `trip_id` no main row has is not retried by short name. A row with neither value is an error | error, row ignored |
| `stop_times.txt` | the same (`trip_id`, `stop_id`) pair | the row is **added** |
| `shapes.txt` | the same (`shape_id`, `shape_pt_sequence`) pair | the row is **added** |

*Source: `gtfs/GtfsData.java` `processRouteData()`, `processStopData()`,
`processTripsData()`, `processStopTimesData()`, `processPaths()`,
`processAgencyData()`.*

**[GTFS-053]** (Extended) For `stop_times.txt` and `shapes.txt` a supplemental
row whose `delete` column is true MUST remove the matching main row; if there is
no matching row an error is logged. Supplemental rows are applied in file
order. *Source: `gtfs/GtfsData.java` `processStopTimesData()`,
`processPaths()`.*

> **Quirk.** A supplemental trip row may carry a different `trip_id` than the
> main row it matched by short name; the combined trip is then stored under the
> supplemental `trip_id` *in addition to* the original entry. Matching by short
> name searches the unfiltered main list, so it can match a trip whose route
> was filtered out. Copy only if supplemental trip files are needed.

> **Quirk.** When a non-empty supplemental `stop_times.txt` exists, all stop
> times are first placed in a map keyed by (`trip_id`, `stop_id`). A trip that
> visits the same stop twice (a loop) loses the earlier visit. Without a
> supplemental `stop_times.txt` this step is skipped and loops are preserved.
> A reimplementation SHOULD keep every visit and still match on (`trip_id`,
> `stop_id`) as GTFS-052 says. Only when that pair matches more than one visit
> does the row's `stop_sequence` choose between them; a row that has no
> `stop_sequence`, or one that none of those visits has, is then ambiguous and
> SHOULD be logged as an error and skipped. Do not match on `stop_sequence`
> alone: a row that adds a stop, or gives a stop a new sequence number, would
> replace a different stop. Rows that delete or change a stop time are
> legitimate without a `stop_sequence` (AT-GTFS-047).

> **Quirk.** A supplemental `stop_times.txt` row that is *added* (no main row
> has its `trip_id` and `stop_id`) and has no `stop_sequence` cannot be placed
> in order. In Java, sorting the stop times of its trip then fails with a
> null-pointer error, which aborts the import, whenever the trip has another
> stop time. A reimplementation SHOULD log an error naming the trip and stop
> and skip the row.

> **Quirk.** Matching a supplemental route by short name dereferences the short
> name of every main route; a main route without a short name aborts the import
> with a null-pointer failure. A reimplementation MUST skip such routes instead.

### 3.5 Filters and identifier rewriting

**[GTFS-060]** (Extended) Route filter. When
`transitclock.gtfs.routeIdFilterRegEx` is set, a row of `routes.txt` or
`trips.txt` is kept only if its trimmed `route_id` matches the regular
expression **in full** (anchored at both ends). When it is not set every row
passes. *Source: `gtfs/readers/GtfsRoutesReader.java`, `GtfsTripsReader.java`;
`gtfs/GtfsData.java` `routeNotFiltered()`.*

**[GTFS-061]** (Extended) Trip filter. When
`transitclock.gtfs.tripIdFilterRegEx` is set, a row of `trips.txt`,
`stop_times.txt` or `frequencies.txt` is kept only if its trimmed `trip_id`
matches the regular expression in full. *Source: `gtfs/readers/GtfsTripsReader.java`,
`GtfsStopTimesReader.java`, `GtfsFrequenciesReader.java`; `gtfs/GtfsData.java`
`tripNotFiltered()`.*

**[GTFS-062]** (Extended) Rows removed by a filter are dropped silently, as if
they were not in the file. Rows in other files that refer to them are handled
by the ordinary "unknown reference" rules ([GTFS-120], [GTFS-136]).
`stop_times.txt` and `frequencies.txt` are filtered by the trip filter only,
so with a route filter set they still hold the rows of trips whose route was
filtered out; those rows meet the Quirk under [GTFS-139]. *Source:
`gtfs/readers/GtfsRoutesReader.java`, `GtfsTripsReader.java`,
`GtfsStopTimesReader.java`, `GtfsFrequenciesReader.java` (`handleRecord()`);
`gtfs/GtfsData.java` `routeNotFiltered()`, `tripNotFiltered()`.*

### 3.6 Title formatter

**[GTFS-065]** (Core) The title formatter is a function from text to text,
`processTitle`. Given absent input (null) it MUST return null. Otherwise it
applies, in order, capitalisation ([GTFS-066]) if enabled, then every
replacement rule ([GTFS-068]) in file order, each to the output of the previous
one. With capitalisation off and no rules the text is returned unchanged.
*Source: `gtfs/TitleFormatter.java` `processTitle()`.*

**[GTFS-066]** (Extended) Capitalisation runs only when
`transitclock.gtfs.capitalize` is true. It walks the text one character at a
time with a flag `capitalizeNext`, initially true:

1. If the character is whitespace or one of `-` `/` `.` `&` `@` `(` `:` `;`,
   copy it unchanged and set `capitalizeNext`.
2. Otherwise, if `capitalizeNext` is set, copy the character converted to title
   case and clear the flag.
3. Otherwise copy the character converted to lower case.

There is no list of words exempt from capitalisation; acronyms are restored
with replacement rules. *Source: `gtfs/TitleFormatter.java` `capitalize()`.*

**[GTFS-067]** (Core) The replacement file named by `-regexReplaceFile` is a
text file read line by line. A line that starts with `--` or `//` is a comment.
A line that is empty or only whitespace is skipped. Every other line is split
on the delimiter `=>`; it MUST yield exactly two parts, the regular expression
and the replacement text, otherwise an error naming the line number is logged
and the line is skipped. Neither part is trimmed, so a replacement may end in a
space. If the file cannot be opened an error is logged and the formatter has no
rules. No file name means no rules. A line whose first part is not a valid
regular expression aborts the import before anything is written, with an error
that names the expression. *Source: `gtfs/TitleFormatter.java`
`processRegexFile()`.*

> **Quirk.** Java's `String.split` discards trailing empty parts, so a line
> such as `foo=>` (replace with nothing) yields one part and is rejected. A
> replacement that deletes text cannot be expressed. Copy this, or accept the
> empty replacement as a documented improvement.

> **Quirk.** The file is read in the platform default character set, not
> explicitly UTF-8. A reimplementation SHOULD read UTF-8.

**[GTFS-068]** (Core) Each rule replaces **every** match of its regular
expression in the text with its replacement text. The expressions use Java
`java.util.regex` syntax, and the replacement text uses Java conventions: `$1`
refers to a capture group and `\` escapes the next character. *Source:
`gtfs/TitleFormatter.java` `processRegexReplacements()`.*

> **Porting note.** Rule files in the field use look-ahead and look-behind,
> for example `&(?! )` and `(?<! )&` (see AT-GTFS-004). Go's standard `regexp`
> package implements RE2 syntax, which has neither. The Go implementation needs
> a backtracking regular-expression engine that accepts Java/Perl syntax for
> this one feature, and MUST translate `$1` replacement references to that
> engine's form.

**[GTFS-069]** (Core) `isReplaceTitle(text)` MUST return true exactly when
`text` equals the replacement text of some rule, compared exactly and
case-sensitively. It is used by [GTFS-191]. *Source: `gtfs/TitleFormatter.java`
`isReplaceTitle()`.*

**[GTFS-072]** (Extended) At the end of the run the importer MUST log, at info
level, the rules whose regular expression never changed any text during the
run. This helps operators prune stale rules. The report is one line:
`Regexs that did not affect any titles and could be removed to possibly speed up processing are: ` followed by each unused expression in double quotes, each followed by `, `, in rule order; or, when every rule changed something (or there are no rules),
`All regexs that were configured made a difference. None need to be removed.`

Keeping track of which rules changed something is an option given when the
formatter is constructed; the importer always passes true. On a formatter
constructed with the option off, the report logs the **error**
`Cannot list regexs that made a difference because when the TitleFormatter was constructed this feature was not enabled.`
and returns. *Source: `gtfs/TitleFormatter.java` constructor (`logUnusedRegexs`),
`logRegexesThatDidNotMakeDifference()`; `applications/GtfsFileProcessor.java`
(`new TitleFormatter(regexReplaceListFileName, true)`).*

**[GTFS-073]** (Core) The title formatter is applied to exactly these values:
route long name (and, through it, route name; [GTFS-096]), stop name
([GTFS-102]) and trip headsign ([GTFS-155]). It is not applied to route short
names (except in the fallback of [GTFS-096]), agency names or identifiers.
*Source: the three callers of `TitleFormatter.processTitle()` in the import:
`db/structs/Route.java` constructor (long name; the short name when it stands
in for a missing long name), `db/structs/Stop.java` constructor,
`db/structs/Trip.java` `processedHeadsign()`.*

### 3.7 Revisions

**[GTFS-075]** (Core) At the start of the transformation the importer MUST open
one database session that it uses for the whole run and read the
`ActiveRevisions` row. If no row exists one is created with `configRev = −1`
and `travelTimesRev = −1`. Call the values read `activeConfigRev` and
`activeTravelTimesRev`. *Source: `gtfs/GtfsData.java` constructor;
`db/structs/ActiveRevisions.java` `get()`.*

**[GTFS-076]** (Core) The revisions of the new data MUST be chosen as follows.

| | `-storeNewRevs` given | `-storeNewRevs` not given |
|---|---|---|
| explicit `configRev ≥ 0` supplied | new `configRev` = the explicit value | new `configRev` = the explicit value |
| no explicit `configRev` | new `configRev` = `activeConfigRev + 1` | new `configRev` = **0** |
| new `travelTimesRev` | `activeTravelTimesRev + 1` | `activeTravelTimesRev + 1` |
| `ActiveRevisions` row afterwards | updated to the new pair, in the same transaction as the data | unchanged |

*Source: `gtfs/GtfsData.java` constructor.*

> **Quirk.** Without `-storeNewRevs` the Java code starts from a *fresh*
> revisions object whose `configRev` is −1 and adds one, so the import always
> lands in configuration revision 0 regardless of what is in the database, and
> if revision 0 already holds trips the import then fails (Quirk under
> [GTFS-293]). The
> Javadoc suggests the intent was "write a new revision but do not activate
> it". A reimplementation MUST either copy this or, preferably, use
> `activeConfigRev + 1` in both columns and record the deviation; note that an
> un-activated import then leaves `activeConfigRev + 1` occupied, and the next
> `-storeNewRevs` import targets the same number: it replaces the data in a
> reimplementation, and fails in Java.

> **Quirk.** The new `travelTimesRev` is `activeTravelTimesRev + 1` even when
> the new revisions are not stored, so two successive un-stored imports write
> travel times under the same `travelTimesRev`.

**[GTFS-077]** (Core) Every object the importer creates carries the new
`configRev`. Travel times carry both the new `configRev` and the new
`travelTimesRev`, except those carried over from the previous revision
([GTFS-268]). *Source: `gtfs/GtfsData.java` constructor (`revs`) and every
entity construction in it (each takes `revs.getConfigRev()`);
`gtfs/TravelTimesProcessorForGtfsUpdates.java`
`determineTravelTimesBasedOnSchedule()` (`activeRevisions.getConfigRev()`,
`getTravelTimesRev()`), `processTrips()`.*

### 3.8 Order of processing

**[GTFS-085]** (Core) The transformation MUST perform the following steps in
this order. Later steps depend on the results of earlier ones.

1. Read routes ([GTFS-090], [GTFS-092]).
2. Read stops and create stop objects ([GTFS-100]–[GTFS-102]).
3. Read calendar dates ([GTFS-108]).
4. Read calendars ([GTFS-105]–[GTFS-107]).
5. Determine the set of valid service IDs ([GTFS-109]).
6. Read trips ([GTFS-120]–[GTFS-122]).
7. Read frequencies ([GTFS-130]).
8. Read stop times, clean them per trip, then create trips and trip patterns,
   then disambiguate headsigns ([GTFS-135]–[GTFS-191]).
9. Create route objects and assign route order ([GTFS-094]–[GTFS-097]).
10. Create blocks ([GTFS-200]–[GTFS-209]).
11. Read shapes and compute stop-path geometry ([GTFS-215]–[GTFS-234]).
12. Read agencies ([GTFS-250]).
13. Read fare attributes, fare rules and transfers ([GTFS-251]).
14. Remove unused stops, then unused calendars ([GTFS-260], [GTFS-261]).
15. Optional debugging output ([GTFS-262]).
16. Assign travel times to every trip ([GTFS-265]–[GTFS-279]).
17. Write everything to the database in one transaction ([GTFS-290]–[GTFS-297]).
18. Close the session and publish metrics ([GTFS-298]).

*Source: `gtfs/GtfsData.java` `processData()`.*

### 3.9 Routes

**[GTFS-090]** (Core) Reading routes MUST build a map from route ID to the raw
route row for every row of `routes.txt` that passes the route filter, then
apply supplemental rows ([GTFS-052]). *Source: `gtfs/GtfsData.java`
`processRouteData()`.*

**[GTFS-092]** (Legacy) `parent_route_id`. The Java code intends this column to
merge several GTFS routes into one: the *proper route ID* of a route is its
`parent_route_id` when present and its own `route_id` otherwise, the raw-route
map is keyed by proper route ID, trips are created with the proper route ID,
and no route object is created for a row that has a `parent_route_id`.
*Source: `gtfs/GtfsData.java` `processRouteData()`, `getProperIdOfRoute()`,
`processRouteMaps()`.*

> **Quirk — likely bug.** The mechanism does not work as intended. (a) The map
> is keyed by proper route ID, so a sub-route row and its parent row collide and
> whichever appears later in the file wins; if the sub-route wins, no route
> object is created for the parent at all. (b) Trips are accepted only when
> their own `route_id` is a key of that map ([GTFS-120]); a sub-route's ID is
> never a key, so every trip of a sub-route is discarded. (c) When
> `parent_route_id` comes from a supplemental file the proper-ID map is not
> updated, so trips keep the sub-route ID and no route object exists for it.
> A reimplementation SHOULD treat the column as unsupported (log an error when
> it is present) unless the project owner asks for the feature to be designed
> properly.

**[GTFS-094]** (Core) Route objects are created after trip patterns exist. For
each raw route, in map order:

1. Skip it if `remove` is true ([GTFS-095]) or if it has a `parent_route_id`.
2. Skip it, with a warning ("Route … does not have any associated trips…"), if
   no trip pattern was created for its route ID.
3. Otherwise create the route ([GTFS-096]) from the raw route and its list of
   trip patterns.

After the loop one summary warning lists the routes skipped in step 2. *Source:
`gtfs/GtfsData.java` `processRouteMaps()`.*

**[GTFS-095]** (Extended) A route whose `remove` column is true produces no
route object. Its trips, trip patterns and blocks are still created and
written. *Source: `gtfs/GtfsData.java` `processRouteMaps()`
(`if (gtfsRoute.shouldRemove()) continue`); nothing else reads the flag.*

> **Quirk.** `remove` therefore leaves trips whose route ID has no route row.
> A reimplementation MAY additionally drop those trips; the Java code does not.

**[GTFS-096]** (Core) Route fields MUST be derived as follows. Let `S` be
`route_short_name` and `L` be `route_long_name`, either possibly absent.

| Field | Value |
|---|---|
| id | `route_id` |
| color, text color, type, description | `route_color`, `route_text_color`, `route_type`, `route_desc` unchanged |
| hidden | `hidden`, absent treated as false |
| max distance | `max_distance` (may be absent) |
| long name | `processTitle(L)` |
| short name | `S` if present and not empty, otherwise the **unprocessed** `L` |
| name | see below |
| route order | `route_order` (may be absent at this point; see [GTFS-097]) |
| extent | the bounding box of the extents of the route's trip patterns |

Name: if `L` is present and not empty, the name is `processTitle(L)`, prefixed
with `S + " - "` when all of these hold: `S` is present, `S` has at most 9
characters, and `processTitle(L)` does not contain `S` as a substring. If `L`
is absent or empty the name is `processTitle(short name)`. *Source:
`db/structs/Route.java` constructor.*

**[GTFS-097]** (Core) Route order. After all route objects exist they MUST be
sorted with the comparison in [GTFS-098] and then every route MUST be given a
definite integer order by walking the sorted list with a counter starting
at 0: a route with no order receives the counter value and the counter is
incremented; a route with an explicit order keeps it and the counter becomes
that order plus 1. *Source: `gtfs/GtfsData.java` `processRouteMaps()`.*

**[GTFS-098]** (Core) Route comparison. Classify each route: *at beginning* if
it has an explicit order below 1000; *at end* if it has an explicit order of
1000 or more; *middle* if it has no explicit order. At-beginning routes sort
first, by ascending order. At-end routes sort last, by ascending order. Middle
routes sort between them by *padded name*: the route name with its first run of
decimal digits left-padded with zeros to 8 digits, compared as text. *Source:
`db/structs/Route.java` `routeComparator`; `utils/StringUtils.java`
`paddedName()`.*

> **Quirk.** The Java test for "at end" is written as
> `routeOrder != null && END_OF_LIST_ROUTE_ORDER >= 1000000`, which compares a
> constant with itself and is true for every route that has an explicit order.
> Because the at-beginning test is evaluated first, the net effect is the
> classification above (explicit order ≥ 1000 means "at end") rather than the
> documented threshold of 1,000,000. The comparator is also not a consistent
> total order when two routes have equal explicit orders. A reimplementation
> MUST use the classification above and MUST break ties by padded name so that
> the result is deterministic.

> **Quirk.** A route with neither a short nor a long name has no name
> ([GTFS-096]), and the Java import fails with a null-pointer error when it
> compares that route by padded name (observed). GTFS does not allow such a
> route. A reimplementation SHOULD log a warning and use the route ID as short
> name and name.

### 3.10 Stops

**[GTFS-100]** (Core) Reading stops MUST build a map from `stop_id` to the raw
stop row for every row of `stops.txt`, apply supplemental rows ([GTFS-052]),
and create one stop object per raw stop. Rows are not filtered by
`location_type`. *Source: `gtfs/GtfsData.java` `processStopData()`.*

**[GTFS-101]** (Core) Stop code. The stop's integer code is `stop_code` when
present and numeric. Otherwise, if `stop_id` parses as a decimal integer, the
code is that integer, plus `transitclock.gtfs.stopCodeBaseValue` when that
parameter is set. Otherwise the stop has no code. The base value is **not**
added to a code taken from `stop_code`. *Source: `db/structs/Stop.java`
constructor.*

**[GTFS-102]** (Core) Other stop fields: id = `stop_id`; name =
`processTitle(stop_name)`; location = (`stop_lat`, `stop_lon`); timepoint flag
and hidden flag = the extension columns with absent treated as false; layover
flag and wait flag = the extension columns, kept as three-valued (true, false,
absent) because absent means "use the default rule". *Source:
`db/structs/Stop.java` constructor.*

### 3.11 Calendars and valid service IDs

**[GTFS-105]** (Core) Each row of `calendar.txt` becomes one calendar object
with the seven day flags ([GTFS-028]) and the parsed start and end dates
([GTFS-106]). The stored end date is midnight at the **start** of `end_date`;
the extra day of validity is added only where validity is tested
([GTFS-109]). *Source: `gtfs/GtfsData.java` `processCalendars()`;
`db/structs/Calendar.java` constructor.*

> **Quirk.** When `end_date` cannot be parsed, the Java error message prints
> the row's `start_date` text in place of the `end_date` text. A
> reimplementation SHOULD print the value that failed.

**[GTFS-106]** (Core) Calendar and calendar-date dates MUST be parsed with the
pattern `yyyyMMdd` as midnight at the start of that day in the time zone of the
**first** agency in `agency.txt`. If a date cannot be parsed an error is logged
and the current time is used in its place. *Source: `gtfs/GtfsData.java`
`getDateFormatter()`; `db/structs/Calendar.java`, `CalendarDate.java`
constructors.*

**[GTFS-107]** (Core) If `calendar.txt` is missing or has no rows, the importer
MUST generate one calendar per distinct `service_id` found in `trips.txt` (after
the trip and route filters), with all seven days in service, start date =
today and end date = today plus six calendar months. *Source:
`gtfs/GtfsData.java` `processCalendars()`.*

**[GTFS-108]** (Core) Each row of `calendar_dates.txt` becomes one calendar-date
object, except that rows whose date is more than one day in the past
(`date + 24 h < now`) are dropped. *Source: `gtfs/GtfsData.java`
`processCalendarDates()`.*

**[GTFS-109]** (Core) The set of **valid service IDs** is the union of:

- the `service_id` of every calendar whose end of validity is in the future,
  where end of validity is `end_date` midnight plus 24 hours; and
- the `service_id` of every calendar that has a (retained) calendar date with
  `exception_type` `1` and a date after now; and
- the `service_id` of every (retained) calendar date with `exception_type` `1`
  and a date after now, whether or not a calendar row exists for it.

A calendar that qualifies under neither of the first two rules logs a warning.
"Now" is the wall-clock time of the import. The day-of-week flags are not
consulted: a calendar with every day set to 0 and a future end date is valid.
*Source: `gtfs/GtfsData.java` `processServiceIds()`,
`isCalendarActiveInTheFuture()`, `isCalendarDateActiveInTheFuture()`.*

> **Porting note.** Because validity depends on the wall clock, importing an
> old fixture discards every trip (see AT-GTFS-031). Tests must either inject
> the clock or rewrite the fixture's `end_date` values, as the Java pipeline
> test harness does. A Go implementation SHOULD take "now" as a parameter.

### 3.12 Trips

**[GTFS-120]** (Core) Reading trips MUST build a map from `trip_id` to the raw
trip row. A row of `trips.txt` (after the filters) is kept only if its
`route_id` is a key of the raw-route map; otherwise a warning is logged and the
trip is discarded. Supplemental rows are then applied ([GTFS-052]). If the
resulting map is empty the later steps terminate the run ([GTFS-312]). *Source:
`gtfs/GtfsData.java` `processTripsData()`.*

**[GTFS-121]** (Core) Trip short name. For a row of the main `trips.txt`:

1. if `trip_short_name` is present, use it;
2. otherwise, if `transitclock.gtfs.tripShortNameRegEx` is set and the regular
   expression is found anywhere in `trip_id` and has at least one capture
   group, use capture group 1 of the first match;
3. otherwise use `trip_id`.

*Source: `gtfs/gtfsStructs/GtfsTrip.java` constructor.*

**[GTFS-122]** (Extended) Block ID rewriting. When
`transitclock.gtfs.blockIdRegEx` is set, `block_id` is present, and the regular
expression is found anywhere in `block_id` with at least one capture group, the
block ID becomes capture group 1 of the first match. Otherwise it is unchanged.
*Source: `gtfs/gtfsStructs/GtfsTrip.java` constructor.*

### 3.13 Frequencies

**[GTFS-130]** (Extended) Reading frequencies MUST build a map from `trip_id` to
the list of its frequency rows in file order. A row whose `trip_id` is not in
the raw-trip map logs an error and is ignored. Each kept row becomes a frequency
object (trip ID, start time, end time, headway in seconds, exact-times flag
with absent treated as false). *Source: `gtfs/GtfsData.java`
`processFrequencies()`.*

**[GTFS-131]** (Extended) A trip is *frequency-based with exact times* when it
has at least one frequency row and its **first** row has `exact_times` true. It
is *frequency-based without exact times* when it has at least one row and its
first row has `exact_times` false. Later rows of the same trip do not affect
the classification. *Source: `gtfs/GtfsData.java`
`isTripFrequencyBasedWithExactTimes()`, `isTripFrequencyBasedWithoutExactTimes()`.*

### 3.14 Stop times

**[GTFS-135]** (Core) Reading stop times MUST:

1. read `stop_times.txt` (trip filter applied);
2. apply supplemental rows ([GTFS-052], [GTFS-053]);
3. group the rows by `trip_id`;
4. for each trip, sort its rows by ascending `stop_sequence` and clean them
   ([GTFS-136]–[GTFS-142]);
5. log a warning for every trip in the raw-trip map that has no stop times, and
   one summary line with the count;
6. create trips and trip patterns (3.15, 3.16).

*Source: `gtfs/GtfsData.java` `processStopTimesData()`.*

**[GTFS-136]** (Core) A stop time whose `stop_id` is not in the raw-stop map
MUST be dropped. The Java code drops it silently. A reimplementation SHOULD log
an error naming the trip and stop. *Source: `gtfs/GtfsData.java`
`processStopTimesForTrip()`.*

> **Quirk.** The Java method contains an error message for this case ("refers
> to stop_id … not defined") but an earlier `continue` makes it unreachable.

**[GTFS-138]** (Extended) Stop removal by route. `deleteFromRoutes` and
`deleteFirstStopFromRoutes` on a stop are lists of route short names separated
by `:`, compared exactly with no trimming. While cleaning a trip:

- if the stop has a `deleteFromRoutes` value, the stop time MUST be dropped
  when the trip's route short name is one of its entries, and
  `deleteFirstStopFromRoutes` is not consulted for that stop;
- otherwise, if no stop time has yet been kept for the trip and the stop has a
  `deleteFirstStopFromRoutes` value, the stop time MUST be dropped when the
  trip's route short name is one of its entries.

A route with no short name never matches. The route is found through the raw
trip row of the stop time's trip ID and the raw route row of that trip's
`route_id`; see the Quirk under [GTFS-139] for a trip or route that is not
there. *Source: `gtfs/GtfsData.java` `processStopTimesForTrip()`;
`gtfs/gtfsStructs/GtfsStop.java`.*

**[GTFS-139]** (Core) Missing end times. If the first kept stop time has no
departure time, or the last stop time of the trip has no arrival time, an error
is logged. The stop time is kept unchanged. "Last" here means the last row of
the sorted list before any rows were dropped. *Source: `gtfs/GtfsData.java`
`processStopTimesForTrip()`.*

> **Quirk.** For a first stop with an arrival but no departure the Java code
> logs "Using arrival time as departure" and assigns the arrival time to a local
> variable, but the stored stop time is not changed. Downstream the trip start
> time then falls back as described in [GTFS-158]. Copy the observable result:
> the stored departure stays absent.

> **Quirk.** The three error messages of this requirement say "The problem is
> in the stop_times.txt file at line *n*", but *n* is the record number of the
> trip's row in `trips.txt`, not of the stop time.

> **Quirk — stop times of a trip that is not in the raw-trip map.**
> `stop_times.txt` is filtered only by the trip filter, and stop times are
> cleaned before trips are created, so the stop-times map can hold a trip ID
> that the raw-trip map does not: a trip ID that `trips.txt` never had, or one
> whose trip row was removed by the route filter ([GTFS-062]). For such stop
> times the Java code fails with a null-pointer error, which aborts the
> import, in three places: the route lookup of [GTFS-138] (reached only when
> the stop has a `deleteFromRoutes` value, or is the first kept stop and has a
> `deleteFirstStopFromRoutes` value), and both checks of this requirement
> (reached only when the first kept stop has no departure time or the last
> stop has no arrival time), because each looks up the trip's row to print
> its line number. The route lookup fails in the same way when the trip's
> `route_id` is not in the raw-route map. When none of those conditions holds,
> the stop times are cleaned normally and discarded later by [GTFS-155]. A
> reimplementation MUST NOT fail: it MUST treat the route as unknown in
> [GTFS-138] (the stop time is not removed) and MUST log the messages of this
> requirement without a line number.
> *Source: `gtfs/GtfsData.java` `processStopTimesForTrip()`
> (`getGtfsTrip(gtfsStopTime.getTripId())` followed by `gtfsTrip.getRouteId()`
> and `gtfsRoute.getRouteShortName()`; `getGtfsTrip(tripId).getLineNumber()`).*

**[GTFS-140]** (Core) Repeated stop. When a stop time has the same `stop_id` as
the previously kept stop time of the trip:

- if its arrival time is absent or equal to the *previous time* (defined in
  [GTFS-142]), log a warning and drop it;
- otherwise remove the previously kept stop time and keep, in its place, a
  merged stop time that copies the current row but takes its **arrival time from
  the previous row**, keeps the current row's departure time, and is flagged as
  a *wait stop* ([GTFS-147]). A warning is logged.

*Source: `gtfs/GtfsData.java` `processStopTimesForTrip()`;
`gtfs/gtfsStructs/GtfsStopTime.java` constructor
`GtfsStopTime(GtfsStopTime, Integer)`.*

**[GTFS-141]** (Core) Time-order checks. For each kept stop time an error is
logged when its departure is earlier than its arrival, or when its arrival or
departure is earlier than the previous time. The stop time is kept unchanged:
the importer does **not** repair, interpolate or reject out-of-order times.
For a merged stop time ([GTFS-140]) these checks, and the update of
[GTFS-142], use the arrival and departure of the current input row (after
[GTFS-139]), not the arrival taken over from the previous row.
*Source: `gtfs/GtfsData.java` `processStopTimesForTrip()`.*

**[GTFS-142]** (Core) The *previous time* is 0 before the first stop time of a
trip. It is updated after each kept stop time
to its departure time if present, else its arrival time if present, else left
unchanged. Stop times with neither time are legal: they are stops whose times
the schedule does not give. *Source: `gtfs/GtfsData.java`
`processStopTimesForTrip()`.*

### 3.15 Trips, schedule times and stop-path flags

**[GTFS-145]** (Core) Trips and trip patterns are created together, one trip ID
at a time, for every trip ID that has at least one row in `stop_times.txt`
that passed the trip filter — counted **before** cleaning. A trip whose rows
were all removed by cleaning ([GTFS-136]–[GTFS-142]) is still visited, with
an empty list of stop times (see the Quirk below). For each trip ID:

1. Create the trip ([GTFS-155], [GTFS-156]). If that yields nothing, log a
   warning and continue with the next trip ID.
2. Record the trip's service ID as a *service ID with trips*.
3. Build the trip's schedule times and stop paths ([GTFS-157], [GTFS-146]–
   [GTFS-149], [GTFS-170]) and find or create its trip pattern ([GTFS-172]).
4. Set the trip's start and end times ([GTFS-158]).
5. Add the trip, or its frequency expansions ([GTFS-160], [GTFS-161]), to the
   list of trips to be written.

> **Quirk (bug).** In Java a trip left with no stop times aborts the whole
> import with an index error, with or without a `trip_headsign` (observed). A
> reimplementation MUST discard such a trip with an error message and continue.

After all trip IDs: disambiguate headsigns ([GTFS-190]). If the set of valid
service IDs is empty a warning is logged before the loop. *Source:
`gtfs/GtfsData.java` `createTripsAndTripPatterns()`.*

> **Porting note — iteration order.** The Java code iterates trip IDs in the
> order of a `HashMap` key set, which is unspecified. The order matters in three
> places: which trip's headsign and direction a trip pattern takes
> ([GTFS-174]); which of two colliding patterns gets the `_variationN` suffix
> ([GTFS-173]); and which pattern is "first" in headsign disambiguation
> ([GTFS-190]). A Go implementation MUST use a defined order and SHOULD use
> the order in which trip IDs first appear in `stop_times.txt`. Outputs that
> depend on this order cannot be compared exactly with the Java program's.

**[GTFS-155]** (Core) Creating a trip yields nothing when the trip ID is not in
the raw-trip map, or when its `service_id` is not a valid service ID (a warning
is logged). Otherwise the trip's fields are:

| Field | Value |
|---|---|
| trip ID | `trip_id` |
| trip short name | per [GTFS-121] |
| direction ID | `direction_id` (text, may be absent) |
| route ID | the proper route ID of `route_id` ([GTFS-092]) |
| route short name | the raw route's `route_short_name` (may be absent) |
| service ID | `service_id` |
| shape ID | `shape_id` (may be absent) |
| headsign | see below |
| block ID | per [GTFS-156] |
| no-schedule flag | false |
| exact-times-headway flag | false |

Headsign. The raw headsign is `trip_headsign`; if absent, the `stop_headsign`
of the trip's first cleaned stop time; if that is absent too, the literal
`Loop` (an error is logged). The stored headsign is computed from the raw
headsign: if it starts with the trip's route ID, remove that prefix and trim;
then if the remainder starts with `:` or `-`, remove that one character and
trim; then apply `processTitle`; then truncate to 255 characters. *Source:
`gtfs/GtfsData.java` `createNewTrip()`; `db/structs/Trip.java` constructor,
`processedHeadsign()`.*

**[GTFS-156]** (Core) The trip's block ID is `block_id` (after [GTFS-122]); if
absent, the trip short name; if that is absent, the trip ID. Because of
[GTFS-121] a main-file trip always has a short name, so a trip without a
`block_id` becomes a one-trip block named after its short name. *Source:
`db/structs/Trip.java` constructor.*

**[GTFS-157]** (Core) Schedule times. For each cleaned stop time of the trip,
in order, one schedule time (arrival, departure) is produced:

- if arrival and departure are both present and equal: for the **last** stop
  keep only the arrival (departure absent); for every other stop keep only the
  departure (arrival absent);
- otherwise keep both as given (either or both may be absent; the importer does
  not fill in times for untimed stops).

*Source: `gtfs/GtfsData.java` `getScheduleTimesForTrip()`.*

**[GTFS-158]** (Core) Trip start and end time. The start time is the smallest
departure among the trip's schedule times; the end time is the largest arrival
among them. Both are computed from the schedule times **after** [GTFS-157], so
for an ordinary feed where arrival equals departure at every stop the start
time is the first stop's time and the end time is the last stop's time. Either
may be absent when no schedule time supplies it. *Source: `db/structs/Trip.java`
`addScheduleTimes()`.*

> **Quirk.** The Java loop sets the start time to the *current* departure
> whenever the start time is still absent, including when that departure is
> itself absent, and likewise for the end time. The result is the minimum and
> maximum described above. Do not read the loop as "the first stop's
> departure".

> **Quirk (Java defect; do not copy).** A trip whose last stop has no
> arrival time can have no end time. If the trip is the last to start in its
> block, or is the template of an exact-times frequency trip, the Java import
> fails with a null-pointer error and stores nothing. Otherwise the import
> succeeds, and Java fails on every vehicle report that names the trip's block, at
> any time of day, so the vehicle is never matched (all observed). The stored and
> published end time stays absent. Wherever a requirement uses the end time
> of such a trip, a reimplementation MUST use the trip's latest schedule time,
> arrival or departure, instead.

**[GTFS-146]** (Core) Layover flag of a stop path. False when the trip is
frequency-based without exact times, or when the stop time has no departure
time (the unfiltered value, before [GTFS-157]). Otherwise: the stop's
`layover_stop` value when present; when absent, true for the first stop of the
trip and false for all others. *Source: `gtfs/GtfsData.java`
`getScheduleTimesForTrip()`.*

**[GTFS-147]** (Core) Wait flag of a stop path. False when the trip is
frequency-based without exact times, or when the stop time has no departure
time. Otherwise: the stop's `wait_stop` value when present; when absent, true
for the first stop of the trip and for a merged stop time produced by
[GTFS-140], false for all others. *Source: same.*

**[GTFS-148]** (Core) Schedule-adherence flag of a stop path. False when the
trip is frequency-based without exact times. Otherwise true when either:

- the stop time has a departure time **and** (it is the first stop of the trip,
  or its `timepoint` column is true, or the stop's `timepoint` extension column
  is true); or
- the stop time has an arrival time and it is the last stop of the trip.

*Source: same.*

**[GTFS-149]** (Core) Other stop-path fields: stop ID; GTFS `stop_sequence`;
last-stop-in-trip flag; route ID (the trip's); break time = the raw route's
`break_time` (may be absent); maximum distance and maximum speed = the stop
time's `max_distance` and `max_speed` (may be absent); `shape_dist_traveled`
(kept in memory only, for [GTFS-222]). "First" and "last" refer to positions in
the cleaned list. *Source: same; `db/structs/StopPath.java` constructor.*

**[GTFS-160]** (Extended) Frequency-based trip with exact times ([GTFS-131]).
The trip built from `stop_times.txt` is a template and is **not** written
itself. For each of its frequency rows, and for each start time
`t = start_time, start_time + headway_secs, …` while `t < end_time`, one trip
is written that copies the template except:

| Field | Value |
|---|---|
| start time | template start time + `t` |
| end time | template end time + `t` |
| each schedule time | template value + `t` (absent stays absent) |
| block ID | template block ID + `_` + the new start time formatted `HH:MM:SS` (hours are at least two digits and may exceed 23) |
| exact-times-headway flag | true |

All copies share the template's trip ID and trip pattern. *Source:
`gtfs/GtfsData.java` `createTripsAndTripPatterns()`; `db/structs/Trip.java`
constructor `Trip(Trip, int)`.*

> **Quirk.** The start time is the *sum* of the template's own start time and
> `t`. This is correct only when the template's stop times begin at `00:00:00`
> (relative times). A template that starts at `06:00:00` with a frequency
> starting at `06:00:00` yields trips starting at `12:00:00`. GTFS allows
> either convention. A reimplementation SHOULD subtract the template's first
> departure so that both conventions work, and MUST document it as a deviation.

> **Quirk.** `headway_secs` of 0 with exact times never terminates. A
> reimplementation MUST reject a non-positive headway with an error.

**[GTFS-161]** (Extended) Frequency-based trip without exact times. The
template is not written itself. For each frequency row one trip is written that
copies the template (same trip ID, block ID, schedule times and trip pattern)
except: start time = the row's `start_time`; end time = the row's `end_time`;
no-schedule flag = true. *Source: `db/structs/Trip.java` constructor
`Trip(Trip, int, int)`.*

**[GTFS-162]** (Core) A trip that is not frequency-based is written once, as
built. *Source: `gtfs/GtfsData.java` `createTripsAndTripPatterns()` (the
branch taken when neither `isTripFrequencyBasedWithExactTimes()` nor
`isTripFrequencyBasedWithoutExactTimes()` holds).*

### 3.16 Trip patterns and stop-path identifiers

**[GTFS-170]** (Core) Stop-path ID. Within a trip, the stop path leading to the
first stop has ID `to_<stopId>`; every later one has ID
`<previousStopId>_to_<stopId>`. If that ID has already been used earlier in the
same trip, the suffix `_loop` is appended, repeatedly, until the ID is unique
within the trip. *Source: `gtfs/GtfsData.java` `getScheduleTimesForTrip()`;
`db/structs/StopPath.java` `determinePathId()`.*

**[GTFS-171]** (Core) Trip-pattern key. Two trips share a trip pattern exactly
when they have equal shape IDs (both absent counts as equal), the same number
of stop paths, and at every position stop paths with equal configuration
revision, stop-path ID, stop ID, GTFS `stop_sequence` and route ID. The
layover, wait and schedule-adherence flags, headsign, direction and schedule
times are **not** part of the key. *Source: `db/structs/TripPatternKey.java`;
`db/structs/StopPath.java` `basicEquals()`.*

> **Quirk.** Because `stop_sequence` is part of the key, two trips that visit
> the same stops on the same shape but number them differently (1,2,3 versus
> 10,20,30) get two trip patterns, the second with a `_variation1` ID. Copy
> this: the stored `stop_sequence` is later published in GTFS-realtime output
> and must match each trip's own numbering.

**[GTFS-172]** (Core) For each trip: if a trip pattern with the same key exists,
the trip is added to it and the trip's own freshly built stop paths are
discarded. Otherwise a new trip pattern is created from the trip's shape ID and
stop paths ([GTFS-173], [GTFS-174]), registered under its key, added to the
list of patterns of its route (in creation order), and each of its stop paths
is recorded with the pattern's ID. *Source: `gtfs/GtfsData.java`
`updateTripPatterns()`.*

**[GTFS-173]** (Core) Trip-pattern ID. Computed when the pattern is created:

1. Start with the empty string. If the shape ID is present append
   `shape_<shapeId>_`.
2. If the pattern has fewer than two stop paths, stop here and use what has
   been built (an info message is logged; no uniqueness check is made).
3. Append `<firstStopId>_to_<lastStopId>_`.
4. Concatenate the stop IDs of all stop paths in order, with no separator.
   Compute the 32-bit hash `h = Σ c[i] × 31^(n−1−i)` over the UTF-16 code units
   `c` of that string, with wrap-around 32-bit arithmetic (Java
   `String.hashCode`). Append `h` as an unsigned 32-bit number in lower-case
   hexadecimal with no leading zeros.
5. If the ID is now longer than 108 characters, keep only its **last** 108
   characters (the column holds 120; 12 are reserved for step 6).
6. While the ID is already used by another pattern in this import, replace it
   with the ID from step 5 followed by `_variation1`, then `_variation2`, and so
   on. An info message is logged when a suffix was needed.

*Source: `db/structs/TripPattern.java` `generateTripPatternId()`.*

> **Quirk.** Step 2 gives every one-stop pattern on a shape the same ID with no
> collision handling. The import fails on the duplicate key when trips of two
> such patterns are written, which needs a stop time whose arrival and
> departure differ. With equal times the trip has no start time and is not
> written at all ([GTFS-157], [GTFS-292]); with a departure only, the import
> fails with a null-pointer error while blocks are created (all observed). A
> reimplementation SHOULD discard a trip with fewer than two stop times, with
> an error message, or else apply step 6 here too.

**[GTFS-174]** (Core) Other trip-pattern fields, all taken from the trip that
caused the pattern to be created:

| Field | Value |
|---|---|
| shape ID | the trip's shape ID |
| headsign | the trip's headsign; if absent, the name of the last stop; truncated to 255 characters |
| direction ID | the trip's direction ID |
| route ID | the trip's route ID |
| route short name | the raw route's `route_short_name`, or its `route_long_name` when the short name is absent |
| extent | the bounding box of the locations of the pattern's stops |
| stop paths | the trip's stop paths, each stamped with the pattern ID |

*Source: `db/structs/TripPattern.java` constructor.*

**[GTFS-175]** (Core) The stop-path flags of a pattern ([GTFS-146]–[GTFS-148])
are those computed for the trip that created it. Trips that join the pattern
later do not change them, even if their own `timepoint` values differ.
*Source: `gtfs/GtfsData.java` `updateTripPatterns()` (an existing pattern
keeps its own stop-path objects; the joining trip's are dropped);
`db/structs/StopPath.java` `basicEquals()` (the flags are not compared).*

### 3.17 Headsign disambiguation

**[GTFS-190]** (Core) After all trips and patterns exist, for each route the
importer groups the route's trip patterns by headsign. Within each group let
`F` be the first pattern. For every pattern `P` of the group, in order
(including `F`, which never qualifies), the headsign is changed when all hold:

- the last stop ID of `P` differs from the last stop ID of `F`;
- [GTFS-191] does not exempt the headsign;
- the straight-line distance between the two last stops is greater than
  `transitclock.gtfs.minDistanceBetweenStopsToDisambiguateHeadsigns`.

The pattern changed is `F` if `F` has strictly fewer stop paths than `P`, and
`P` otherwise. Its new headsign is its current headsign followed by ` to `
and the (title-processed) name of its own last stop. The new headsign is also
set on every trip that belongs to the changed pattern. A warning is logged for
each change. *Source: `gtfs/GtfsData.java`
`makeHeadsignsUniqueIfDifferentLastStop()`.*

**[GTFS-191]** (Core) A headsign that equals the replacement text of a title
rule ([GTFS-069]) is never changed by [GTFS-190]. This lets an operator pin a
headsign. *Source: `gtfs/GtfsData.java`
`makeHeadsignsUniqueIfDifferentLastStop()`; `gtfs/TitleFormatter.java`
`isReplaceTitle()`.*

> **Quirk.** When `F` is the pattern changed and a later pattern in the same
> group also qualifies against it, `F` is changed again, giving
> `H to X to X`. A reimplementation SHOULD change `F` at most once.

> **Quirk.** For a frequency-based trip the trips that are written are copies
> made before this step ([GTFS-160], [GTFS-161]); only the template receives
> the new headsign, so the written trips keep the old one while their pattern
> has the new one. A reimplementation SHOULD run disambiguation before
> expanding frequencies.

> **Quirk.** Patterns are grouped per key of the raw-route map and grouped by
> headsign in hash order; see the iteration-order porting note under
> [GTFS-145].

### 3.18 Blocks

**[GTFS-200]** (Core) Blocks are built from the list of trips to be written
(including frequency expansions). Trips are grouped by service ID and then by
block ID ([GTFS-156]). Each (service ID, block ID) group becomes one block.
*Source: `gtfs/BlocksProcessor.java` `process()`.*

**[GTFS-201]** (Core) Within a group the trips MUST be sorted by ascending start
time; a trip with no start time sorts before all others. The sort SHOULD be
stable. *Source: `gtfs/BlocksProcessor.java`.*

**[GTFS-202]** (Core) If the first trip of the sorted group has no start time
the group produces no block. *Source: same.*

**[GTFS-203]** (Core) Block fields: block ID; service ID; start time = the first
trip's start time; end time = the **last** trip's end time; the ordered list of
trips; the set of the trips' route IDs. *Source: same; `db/structs/Block.java`
constructor.*

> **Quirk.** The end time is the end time of the trip that *starts* last, not
> the latest end time. They differ only when trips of a block overlap. A
> reimplementation SHOULD use the latest end time of the block's trips. For a trip
> without an end time, here too, the substitute of [GTFS-158] MUST be used.

**[GTFS-204]** (Core) The importer performs no validation of blocks: overlapping
trips, gaps and trips that end after the next one starts are all accepted
silently. *Source: `gtfs/BlocksProcessor.java` `process()` (group, sort by
start time, construct; no comparison of one trip with the next).*

**[GTFS-208]** (Extended) Unscheduled blocks. For every raw route that has an
`unscheduled_block_suffix`:

1. Block ID = (`route_short_name` if present, else `route_id`) followed by the
   suffix. Start time 0, end time 86400.
2. Among the route's trip patterns choose the one with the most stop paths
   whose direction ID is `0` or absent, and the one with the most stop paths
   whose direction ID is `1`. On a tie the pattern created first wins.
3. If either direction has no pattern, the route gets no unscheduled blocks.
4. The block's trips are the first trip of the direction-0 pattern followed by
   the first trip of the direction-1 pattern.
5. Create one such block for every service ID that has trips.

*Source: `gtfs/BlocksProcessor.java` `process()`.*

> **Quirk.** The two trips are ordinary scheduled trips reused as they are; the
> code carries a note that they ought to be converted to no-schedule trips. If a
> chosen trip has no start time the whole import fails and nothing is written
> (observed); a reimplementation SHOULD choose only trips that have one. A
> route with the suffix but no trip patterns causes a null-pointer failure. The
> feature appears unfinished; tier it Extended and confirm with the project
> owner before porting.

**[GTFS-209]** (Core) The resulting list of blocks (scheduled, then
unscheduled) is what the writer persists ([GTFS-291]). *Source:
`gtfs/BlocksProcessor.java` `process()`, `addUnscheduledBlocks()`;
`gtfs/GtfsData.java` `processBlocks()`, `getBlocks()`.*

### 3.19 Stop-path geometry

This step gives every stop path of every trip pattern its polyline and length.
All distances are in metres and use the equirectangular approximation
`Geo.distance` on a sphere of radius 6 371 000 m; "distance from a point to a
segment", "distance along a segment of the closest point" and "the point a
given distance along a segment" are the primitives `Geo.distance(Location,
Vector)` and `Geo.matchDistanceAlongVector`, defined in `03-utilities.md`
(and, with the exact order of floating-point operations, in
`01-domain-model-and-schema.md`, DATA-021 and DATA-024), and
`Vector.locAlongVector`, defined in `01-domain-model-and-schema.md`
(DATA-026).

**[GTFS-215]** (Core) Shape points are grouped by `shape_id` and each group is
sorted by ascending `shape_pt_sequence`. *Source: `gtfs/StopPathProcessor.java`
constructor.*

**[GTFS-216]** (Core) For each trip pattern: if there is no shape with the
pattern's shape ID (including a pattern with no shape ID), use [GTFS-217];
otherwise compute the working polyline ([GTFS-218]) and match stops to it
([GTFS-219]–[GTFS-227]). *Source: `gtfs/StopPathProcessor.java`
`processPathSegments()`.*

**[GTFS-217]** (Core) Without a shape, stops are joined by straight lines: the
first stop path's polyline is the first stop's location twice; every other stop
path's polyline is [previous stop location, this stop location]. *Source:
`gtfs/StopPathProcessor.java` `connectStopsSinceNoShapes()`.*

**[GTFS-218]** (Extended) Working polyline. When `-pathOffsetDistance` is 0 it
is the shape's points unchanged. Otherwise every point is displaced to the
right of the direction of travel by that distance (left when negative): the
first point perpendicular to the first segment
(`Geo.rightOffsetBeginningLoc`), the last point perpendicular to the last
segment (`Geo.rightOffsetEndLoc`), and each interior point along the bisector
of its two segments (`Geo.rightOffsetVertex`), computed by UTIL-017
(`03-utilities.md`) including its limits. As the Quirk there says, only some
U-turns leave the point in place; others move it by 1.5 times the offset
distance. *Source: `gtfs/StopPathProcessor.java`
`getOffsetLocations()`; `utils/Geo.java`.*

**[GTFS-219]** (Core) Stops are matched to the working polyline one at a time,
in pattern order, carrying four values from one stop to the next:
`prevSegment` (index of the polyline segment the previous stop matched to,
initially 0), `prevAlongSegment` (how far along that segment, initially 0),
`prevAlongPattern` (distance along the whole polyline of the previous match,
initially 0) and `prevEndPoint` (the last point of the previous stop path's
polyline, initially absent). Segment `i` joins polyline points `i` and `i+1`.
*Source: `gtfs/StopPathProcessor.java`
`determinePathSegmentsMatchingStopsToShapes()`.*

**[GTFS-220]** (Core) Finding the best match for a stop. Let `crow` be the
straight-line distance from the previous stop to this stop (infinite for the
first stop). Set `best = +∞`, `examined = −prevAlongSegment`,
`along = prevAlongPattern`. For each segment `i` from `prevSegment` to the last:

1. `len` = length of segment `i`. `along += len`; on the first iteration only,
   `along −= prevAlongSegment`.
2. `d` = distance from the stop to segment `i`.
3. If `d < best − 0.0001`, then unless the loop-back exception ([GTFS-221])
   applies, this segment becomes the best match: `best = d`;
   `matchSegment = i`; `matchAlongSegment` = distance along segment `i` of the
   point closest to the stop; `matchPoint` = that point;
   `matchAlongPattern = along − (len − matchAlongSegment)`.
4. Early exit on `shape_dist_traveled`: if the stop path has a
   `shape_dist_traveled` value and a best match exists and
   `|matchAlongPattern − shape_dist_traveled| < 10`, stop the loop.
5. `examined += len`. If `examined > limit` ([GTFS-222]), stop the loop.

The 0.0001 m margin means that of two equally close segments the **earlier**
one wins. *Source: `gtfs/StopPathProcessor.java` `determineBestMatch()`.*

> **Quirk.** A stop may match to the same segment as the previous stop at a
> point *before* the previous stop's match; nothing forces matches to advance
> within a segment. Copy this.

> **Quirk.** Step 4 compares a distance in metres with `shape_dist_traveled`,
> whose unit GTFS leaves to the feed. For feeds that use other units the early
> exit simply never or wrongly fires. Copy this; it only shortens the search.

**[GTFS-221]** (Core) Loop-back exception. For the **first** stop of a pattern
only, once some best match exists, a later segment replaces it only if it is
closer by 50 m or more; that is, a candidate with
`best − 50 < d < best − 0.0001` is ignored. This keeps the first stop of a loop
route matched to the start of the shape rather than to the end, where the shape
returns to the same place. The exception is disabled by
`-disableSpecialLoopBackToBeginningCase`. *Source: same.*

**[GTFS-222]** (Core) Look-ahead limit. `limit` is `-maxDistanceBetweenStops`
when that value is 600 or more. When it is below 600, `limit` is
`3 × crow + 600` (which is infinite for the first stop, so the whole shape is
searched). *Source: same.*

> **Quirk.** With the default of 6000 the look-ahead is a flat 6000 m from the
> previous match for every stop **including the first**, so a first stop that
> lies more than about 6 km along the shape is not found. The comments in the
> code describe the `3 × crow + 600` rule as the normal case; in fact it is
> reachable only by passing a value below 600. Copy the behaviour as coded.

**[GTFS-223]** (Core) A stop is *too far* when its best distance `best` is
greater than `-maxStopToPathDistance`. For each such stop one message is
logged naming the stop, its coordinates, route, 1-based position in the
pattern, the distance, and the shape: at warning level when `best < 250` m and
at error level otherwise. After the pattern, one warning gives the count of
such stops. A too-far stop does not fail the import. *Source: same.*

**[GTFS-224]** (Core) The polyline of each stop path is built from the best
match as follows.

1. First stop and too far: [stop location, stop location].
2. First stop, not too far, and `-trimPathBeforeFirstStopOfTrip` given:
   [`matchPoint`, `matchPoint`].
3. Otherwise:
   1. start with `prevEndPoint`, or polyline point 0 for the first stop;
   2. if `matchSegment ≠ prevSegment`, append polyline points
      `prevSegment + 1` through `matchSegment` inclusive;
   3. append the stop's own location if the stop is too far, otherwise
      `matchPoint`.

*Source: `gtfs/StopPathProcessor.java`
`determinePathSegmentsMatchingStopsToShapes()`.*

**[GTFS-225]** (Core) After building a polyline: `prevEndPoint` becomes its last
point (taken before vertex elimination); vertex elimination ([GTFS-232]) is
applied; the result is stored as the stop path's polyline; and `prevSegment`,
`prevAlongSegment` and `prevAlongPattern` are set from the best match, **even
when the stop was too far**. *Source: same.*

**[GTFS-226]** (Core) Consequently, without `-trimPathBeforeFirstStopOfTrip`
the first stop path runs from the start of the shape to the first stop and can
have substantial length; with it, the first stop path has zero length. The
default is off. *Source: `gtfs/StopPathProcessor.java`
`determinePathSegmentsMatchingStopsToShapes()` (the first-stop branch tests
`trimPathBeforeFirstStopOfTrip`).*

**[GTFS-227]** (Core) Stop-path length is the sum of the `Geo.distance` lengths
of the segments of its final polyline. *Source: `db/structs/StopPath.java`
`setLocations()`.*

**[GTFS-232]** (Core) Vertex elimination removes interior points of a polyline
that lie within `-maxDistanceForEliminatingVertices` (call it `tol`) of the
straight line that would replace them. The first and last points are never
removed. The algorithm, on a list `p` that is modified in place:

```
begin = 0
while begin < len(p) - 2:
    end = begin + 2
    while end < len(p):
        chord = segment(p[begin], p[end])
        done = false
        for v = begin+1 .. end-1:
            d = distance from p[v] to chord        # point-to-segment distance
            if d >= tol or v == len(p) - 2:
                if d >= tol:  eraseUpTo = end - 2  # keep p[end-1] as next vertex
                else:         eraseUpTo = len(p) - 2  # everything up to the last point
                remove p[begin+1] (eraseUpTo - begin) times
                done = true
                break
        if done: break
        end = end + 1
    begin = begin + 1
```

In words: from each kept vertex, extend a chord to later and later points until
some skipped point would be `tol` or more away from it, then keep the point just
before the chord's end and continue from there; if the chord reaches the last
point without that happening, remove every point in between. With `tol = 0`
nothing is removed. *Source: `gtfs/StopPathProcessor.java`
`filterShortSegments()`.*

**[GTFS-233]** (Core) The importer does **not** split long polyline segments
into shorter ones, although the Javadoc of the class says it does. Long stop
paths are divided only in the travel-time data ([GTFS-274]). *Source:
`gtfs/StopPathProcessor.java` (class comment; `processPathSegments()` and
`filterShortSegments()` only remove vertices).*

**[GTFS-234]** (Core) Failure cases. A shape with fewer than two points yields
no best match; the Java code then fails with a null-pointer error. A
reimplementation MUST treat such a shape as absent ([GTFS-217]) and log an
error. *Source: `gtfs/StopPathProcessor.java` `determineBestMatch()` (returns
null when no segment was examined),
`determinePathSegmentsMatchingStopsToShapes()` (`bestMatch.stopToShapeDistance`
without a null check).*

### 3.20 Agencies, fares and transfers

**[GTFS-250]** (Core) Each row of `agency.txt`, after supplemental rows are
applied ([GTFS-052]), becomes one agency object carrying the row's columns, the
configuration revision and an extent that is the bounding box of the extents of
all route objects. Agencies keep the order of the main file; the first one is
"the agency" wherever a single time zone is needed. This step requires at least
one route object ([GTFS-312]). *Source: `gtfs/GtfsData.java`
`processAgencyData()`; `db/structs/Agency.java` constructor.*

**[GTFS-251]** (Extended) Each row of `fare_attributes.txt` and `transfers.txt`
becomes one object unchanged. Each row of `fare_rules.txt` becomes one object
with its `route_id` replaced by the proper route ID ([GTFS-092]); rows are
intended to be de-duplicated. Each kept frequency row ([GTFS-130]) is written
as a frequency object. *Source: `gtfs/GtfsData.java` `processFareAttributes()`,
`processFareRules()`, `processTransfers()`.*

> **Quirk.** Fare-rule de-duplication uses a hash set of raw rows whose class
> defines equality but not a matching hash, so duplicates are not actually
> removed and can violate the primary key on write. A reimplementation MUST
> de-duplicate on all five columns.

### 3.21 Trimming

**[GTFS-260]** (Core) After geometry, every stop that is not the stop of some
stop path of some trip pattern MUST be removed from the set of stops to be
written. *Source: `gtfs/GtfsData.java` `trimStops()`.*

**[GTFS-261]** (Core) Every calendar and calendar date whose service ID is not a
service ID with trips ([GTFS-145] step 2) MUST be removed from the sets to be
written. *Source: `gtfs/GtfsData.java` `trimCalendars()`.*

**[GTFS-262]** (Legacy) When
`transitclock.gtfs.outputPathsAndStopsForGraphingRouteIds` is set, the importer
writes the stop-path polylines and stops of the listed routes to standard error
in a format accepted by gpsvisualizer.com. This is a debugging aid and need not
be ported. *Source: `gtfs/GtfsData.java` `outputRoutesForGraphing()`.*

### 3.22 Travel times for the new revision

Every trip needs a travel-times record: for each stop path of its pattern, a
list of per-segment travel times in milliseconds, the segment length, and a
stop (dwell) time in milliseconds. At import time these are either carried over
from the previously active travel-times revision or derived from the schedule.
The entity definitions are in `01-domain-model-and-schema.md`.

**[GTFS-265]** (Core) The importer MUST load every travel-times-for-trip record
whose travel-times revision is `activeTravelTimesRev` ([GTFS-075]) and group
them by trip-pattern ID, in the order returned by the database. The count
loaded is the *original count*. *Source:
`gtfs/TravelTimesProcessorForGtfsUpdates.java` `process()`.*

**[GTFS-266]** (Core) For each trip to be written, in list order, with `L` the
list for the trip's pattern ID, the first of these that yields a record is
used:

1. the first record in `L` that was created for this trip ID, *matches*
   ([GTFS-267]), is not purely schedule-based, and is *valid*;
2. the first record in `L` that matches, is not purely schedule-based, and is
   valid;
3. the first record in `L` that was created for this trip ID, matches and is
   valid, provided it is *close enough* to the schedule ([GTFS-269]);
4. the first record in `L` that matches and is valid, provided it is close
   enough;
5. a new schedule-based record ([GTFS-270]), which is then appended to `L` so
   that later trips of the same pattern can reuse it through rules 3 and 4.

"Purely schedule-based" means every stop-path entry was set from the schedule
or a default speed (`HowSet` `SCHED` or `SPEED`). "Valid" means every travel
time and every stop time is non-negative. *Source: same, `processTrips()`,
`travelTimesForTripFromDb()`, `travelTimesForTripPatternFromDb()`,
`scheduleBasedTravelTimes()`.*

**[GTFS-267]** (Core) A record *matches* a trip when it has the same number of
stop-path entries as the trip's pattern has stop paths and the stop-path ID at
every position is equal. A count mismatch logs a warning; an ID mismatch logs
an error. *Source: same, `stopPathsMatch()`.*

**[GTFS-268]** (Core) A record chosen by rules 1–4 that came from the database
is attached to the new trip **as the existing row**: it keeps its old
configuration revision and travel-times revision and is not copied. Records
created by rule 5 carry the new revisions. *Source: same; `db/structs/Trip.java`
`setTravelTimes()`.*

> **Quirk.** The new travel-times revision therefore does not contain a
> complete set of rows: trips of the new configuration point at rows labelled
> with older revisions. Anything that selects travel times "where
> travelTimesRev = active" misses them, and deleting an old revision's travel
> times ([GTFS-293]) can remove rows the active revision uses. A
> reimplementation SHOULD copy carried-over records into the new revision; if
> it does, record the deviation, because row counts per revision will differ
> from the Java system's.

**[GTFS-269]** (Core) *Close enough.* Derive the schedule-based record for the
trip ([GTFS-270]). Walk both records by stop-path index, accumulating for each
the sum of the stop path's travel times (segment times only, not stop time).
If at any index the two running sums differ by 60 000 ms or more, the record is
not close enough. *Source: same, `scheduleCloseEnough()`.*

**[GTFS-270]** (Core) Deriving a schedule-based record for a trip.
Let `maxSpeed = maxSpeedKph × 0.277778 / 1000` metres per millisecond (the
constant is a 32-bit float in Java; see the porting note below), `wait` =
`-defaultWaitTimeAtStopMsec`, `maxSeg` = `-maxTravelTimeSegmentLength`, and `n`
the number of stop paths.

1. Entry for stop path 0: travel times `[0]`, segment length = the stop path's
   length, stop time 0.
2. The *time* of a stop path is taken from the trip's cleaned GTFS stop time
   with the same `stop_sequence`: its departure time if present, else its
   arrival time; a stop with neither has no time. Let `prev = 0` and `prevTime`
   = the time of stop path 0.
3. For each `idx` from 1 to `n − 1` whose stop path has a time `t`:
   1. `elapsed = (t − prevTime) × 1000` ms.
   2. `dist` = sum of the lengths of stop paths `prev + 1 … idx`.
   3. `stops = idx − prev`, minus 1 if `idx = n − 1` (no dwell is assigned at
      the last stop).
   4. `stopped = min(stops × wait, elapsed)`; `travel = elapsed − stopped`.
   5. If `travel = 0` or `dist / travel > maxSpeed` (too fast):
      - if `elapsed > 0` and `dist / elapsed ≤ maxSpeed`: set
        `stopped = elapsed − trunc(dist / maxSpeed)` and log a warning
        (`travel` is left unchanged);
      - otherwise set `travel = trunc(dist / maxSpeed)` and log an error
        ("clamping").
   6. For each stop path `p` from `prev + 1` to `idx` with length `len`:
      - if `len > maxSeg`: `segments = trunc(len / maxSeg + 1.0)` and
        `segLen = len / segments`; otherwise `segments = 1`, `segLen = len`;
      - each segment's travel time is `trunc((segLen / dist) × travel)` ms;
      - stop time is `stopped / stops` (integer division) when `p < n − 1`, and
        0 for the last stop path;
      - add an entry with stop-path ID, `segLen`, the list of `segments` equal
        travel times, and the stop time.
   7. `prev = idx`; `prevTime = t`.
4. For each stop path `p` after the last one that has a time, with length
   `len`: `segments` and `segLen` as in step 3.6; each segment's travel time is
   `trunc((segLen / dist) × travel)` ms with the `dist` and `travel` of the last
   timed interval, or `trunc(segLen / maxSpeed)` when there is no such interval or
   its `dist` or `travel` is 0; stop time `wait`, or 0 for the last stop path; add
   the entry as in step 3.6.

Every entry has how-set `SCHED` and days-of-week override −1. If the trip has no stop path 0 an
error is logged and the record is empty. *Source: same,
`determineTravelTimesBasedOnSchedule()`, `getGtfsScheduleTime()`.*

> **Quirk (Java defect; do not copy).** Java has no step 4: stop paths after the
> last one that has a time get no entry (observed). Every reader indexes the list
> by stop path, so a reader that reaches such a stop path fails; one such trip
> makes `UpdateTravelTimes` end with an error for the whole agency, without a new
> revision (observed).

> **Quirk.** In step 3.5, first branch, the dwell is reduced so that the vehicle
> would not exceed the speed cap, but `travel` is not recomputed, so the
> segment travel times still imply the too-fast speed and the travel plus dwell
> no longer add up to the scheduled interval. Copy this for parity or recompute
> `travel = elapsed − stopped`; note the choice.

> **Quirk.** A zero `dist`, whatever `travel` is, produces a division of zero by
> zero in step 3.6 (NaN, truncated to 0 in Java). The segment's travel time is
> then 0. Guard it explicitly in Go.

> **Porting note.** Java computes `maxSpeed` with the 32-bit float constant
> `0.277778f`, which widens to 0.2777779996395111. For 97 km/h this gives
> 0.02694446596503258 m/ms rather than 0.026944466. Use the widened value to
> reproduce truncation results exactly.

**[GTFS-274]** (Core) The division of a long stop path into equal travel-time
segments in step 3.6 is the only place the importer subdivides a stop path. The
segments are a property of the travel-times record, not of the stop path's
polyline. *Source: `gtfs/TravelTimesProcessorForGtfsUpdates.java`
`determineTravelTimesBasedOnSchedule()`.*

**[GTFS-275]** (Core) The time of the first stop path MUST exist; the Java code
fails with a null-pointer error when the first stop of a trip has neither an
arrival nor a departure time, and the import stores nothing (observed). A
reimplementation MUST log an error and still write an entry for every stop path:

- stop path 0 as in step 1 of [GTFS-270];
- each later stop path up to and including the first one that has a time (all of
  them when none has): `segments` and `segLen` as in step 3.6, each segment's
  travel time `trunc(segLen / maxSpeed)` ms, stop time `wait`, or 0 for the last
  stop path;
- the rest as in steps 3 and 4, with `prev` = that first timed stop path and
  `prevTime` = its time.

*Source:
`gtfs/TravelTimesProcessorForGtfsUpdates.java`
`determineTravelTimesBasedOnSchedule()`, `getGtfsScheduleTime()`.*

**[GTFS-276]** (Core) A travel-times entry whose list of segment times exceeds
the storage limit of its column (more than 5 elements and a serialised size
over 100 000 bytes in Java) is rejected with an exception that aborts the
import. The message MUST name the stop path and the trip, and say that a larger
`-maxTravelTimeSegmentLength` is needed. The Go implementation MUST enforce whatever limit its storage format
has in the same way. *Source: `db/structs/TravelTimesForStopPath.java`
constructor.*

**[GTFS-279]** (Extended) The processor records two counts used by
[GTFS-298]: the original count ([GTFS-265]) and the number of distinct record
identifiers among the records chosen for the trips. Newly created records have
no identifier yet and count as one in total. *Source: same, `processTrips()`.*

### 3.23 Writing to the database

**[GTFS-290]** (Core) All writes of one import, including the deletes of
[GTFS-293], [GTFS-294] and the update of the active revisions ([GTFS-076]),
MUST happen in a single database transaction that is committed at the end. If
any statement fails the error is logged, nothing is committed, and the import
fails. *Source: `gtfs/DbWriter.java` `write()`.*

**[GTFS-291]** (Core) Objects MUST be written in this order: blocks; routes;
stops; agencies; calendars; calendar dates; fare rules; fare attributes;
frequencies; transfers; and last the configuration-revision record
([GTFS-297]). Writing a block writes everything reachable from it that has not
yet been written: its trips, their trip patterns, the patterns' stop paths, and
the trips' travel-times records with their per-stop-path entries. *Source:
`gtfs/DbWriter.java` `actuallyWriteData()`.*

**[GTFS-292]** (Core) Consequently a trip is written only if it belongs to a
block, and a trip pattern only if some written trip uses it. A trip without a
start time is never written, and neither are the other trips of its
(service ID, block ID) group: such a trip sorts first ([GTFS-201]) and a
group whose first trip has no start time produces no block ([GTFS-202]).
Exception: a trip chosen for an unscheduled block ([GTFS-208]) is written with
that block. *Source: `gtfs/DbWriter.java`
`actuallyWriteData()` (trips and trip patterns are not written directly; they
are saved by cascade from the blocks); `gtfs/BlocksProcessor.java` `process()`.*

**[GTFS-293]** (Core) Unless `-skipDeleteRevs` is given, before writing the
importer MUST delete all existing rows **of the target configuration revision**
from, in this order: the block-to-trip join table, trips and blocks; trips
(again); the trip-pattern-to-stop-path join table, stop paths and trip
patterns; and the travel-times join table, travel-times-for-stop-path rows and
travel-times-for-trip rows whose configuration revision is the target. Other
revisions are never deleted. A reimplementation MUST also delete the target
revision's `Trip_scheduledTimesList` rows before `Trips` and its
`StopPath_locations` rows before `StopPaths` (Quirk below). *Source: `gtfs/DbWriter.java`; `deleteFromRev()`
in `db/structs/Block.java`, `Trip.java`, `TripPattern.java`,
`TravelTimesForTrip.java`.*

> **Quirk (bug).** Java deletes neither of those two tables, although their
> foreign keys refer to `Trips` and `StopPaths` (`01-domain-model-and-schema.md`,
> DATA-038). So an import, with deletes enabled, into a revision that already
> holds trips fails with a foreign-key error on `DELETE FROM Trips`. Nothing is
> committed, the old rows stay, and the exit status is still 0 ([GTFS-008]).
> Observed on HSQLDB and PostgreSQL; the MySQL DDL declares the same foreign
> keys. Even with those rows removed by hand, re-importing into the
> *active* revision fails, because the new trips refer to carried-over
> travel-times rows ([GTFS-268]) that this step has just deleted. An
> implementation that copies carried-over records does not have that problem.

**[GTFS-294]** (Core) Regardless of `-skipDeleteRevs`, immediately before
writing each of routes, stops, agencies, calendars, calendar dates, fare rules,
fare attributes, frequencies and transfers, the importer MUST delete the
existing rows of that table for the target configuration revision. *Source:
`gtfs/DbWriter.java` `actuallyWriteData()`.*

**[GTFS-295]** (Core) With `-skipDeleteRevs` and a target revision that already
holds blocks, trips or patterns, the write fails on primary-key conflicts. The
option is meant for a target revision known to be empty, where it saves the
delete scans. *Source: `applications/GtfsFileProcessor.java`
(`shouldDeleteRevs = !hasOption("skipDeleteRevs")`); `gtfs/DbWriter.java`
`actuallyWriteData()` (the deletes of [GTFS-293] run only when the flag is
set); the primary keys in `01-domain-model-and-schema.md`.*

**[GTFS-296]** (Core) Writes SHOULD be batched; the Java writer flushes and
clears its session every `transitclock.db.batchSize` objects and logs progress
at info level every 1000 blocks. Per-object messages MUST NOT be logged at info
level. *Source: `gtfs/DbWriter.java` `writeObject()`; existing test
`GtfsImportLoggingTest`.*

**[GTFS-297]** (Core) The configuration-revision record has: the target
`configRev`; the processing time (the wall-clock time at which the record is
built, at the end of the import); the last-modified time of the zip file when a
zip file was used, otherwise absent; and the `-n` notes text (the column holds
512 characters). If the target revision already has a record, the import MUST
overwrite it: `ConfigRevision` is not among the tables cleared by [GTFS-293] and
[GTFS-294], and its primary key is `configRev` alone. *Source:
`gtfs/GtfsData.java` `getConfigRevision()`; `gtfs/DbWriter.java`
`writeObject()` (`saveOrUpdate`); `db/structs/ConfigRevision.java`.*

**[GTFS-298]** (Legacy) After the commit the session is closed and five gauges
are published to the metrics sink (Amazon CloudWatch in Java):
`PredictionLatestConfigRev`, `PredictionLatestTravelTimesRev`,
`PredictionTravelTimesForTripsCount` (rows of travel-times-for-trip for the new
travel-times revision, −1 when unknown),
`PredictionTravelTimesForTripsExpectedCount` and
`PredictionTravelTimesForTripsOriginalCount` ([GTFS-279]). *Source:
`gtfs/GtfsData.java` `updateMetrics()`.*

### 3.24 Validation and error reporting

**[GTFS-310]** (Core) The importer is deliberately tolerant. It reports
problems through the log at three levels and keeps going wherever it can:

| Level | Meaning | Examples |
|---|---|---|
| error | Data is wrong and something was dropped or left wrong | missing required column or value; unparseable row; stop time before the previous one; first stop without departure; stop farther than the allowed distance and 250 m or more from its shape; supplemental row with no target |
| warning | Data is suspicious and was adjusted | trip on an unknown route; trip on an expired service; same stop twice in a row; stop farther than the allowed distance but less than 250 m from its shape; route with no trips; headsign changed |
| info | Progress and statistics | one line per phase with elapsed time |

There is no summary count and no "strict" mode. *Source: throughout
`gtfs/GtfsData.java`, `gtfs/StopPathProcessor.java`.*

**[GTFS-311]** (Core) Error and warning messages MUST identify the file, the
"line number" and the identifiers involved, so that an operator can find the
row. The "line number" is the record number of `03-utilities.md` (UTIL-223):
data records are numbered from 1 and the header is **not** counted, so in a
file without blank lines, comment lines or multi-line quoted fields it is the
physical line number minus one. Skipped blank and comment lines are not
counted. *Source: `utils/csv/CsvBase.java` constructor
(`record.getRecordNumber()`), `getLineNumber()`; the log calls of
`gtfs/GtfsData.java`. The numbering was confirmed by running Commons CSV 1.1
(the version in the build) on a file with a header, a blank line and a
comment line: the first data record reports 1.*

**[GTFS-312]** (Core) The following conditions are fatal: the importer logs an
error and terminates with status −1 without writing anything.

| Condition | Detected at |
|---|---|
| `agency.txt` unreadable or empty | [GTFS-005] |
| no routes after filtering | reading trips |
| no stops | reading stop times, geometry |
| no trips after filtering and the route check | reading frequencies, reading stop times |
| no trip pattern was created (for example every trip was discarded because no service is valid) | creating blocks |
| trip patterns exist but no route object was created | reading agencies |
| a database error while loading or writing | [GTFS-290] (status 0 in Java, see [GTFS-008]) |

*Source: the `System.exit(-1)` guards in `gtfs/GtfsData.java` and the
`gtfs/BlocksProcessor.java` constructor.*

> **Porting note.** In Java these guards are written as "method X must be
> called before method Y" checks, but because the order of calls is fixed they
> fire only when the data is empty. In Go, return an error from the
> transformation and let `main` choose the exit status.

**[GTFS-313]** (Extended) A log sink MAY collect every warning and error
message produced during an import so that a caller can present them after the
run. The Java class is a logback appender that stores formatted warning and
error messages in two process-wide lists; it is active only if the logging
configuration names it, and the call that would print the lists at the end of
an import is commented out. *Source: `gtfs/GtfsLoggingAppender.java`.*

**[GTFS-314]** (Core) Library code in the importer MUST report through the
logger only; it MUST NOT print to standard output or standard error (the
command-line front end and the debugging output of [GTFS-262] excepted).
*Source: existing test `GtfsImportLoggingTest`.*

### 3.25 The configuration snapshot (`DbConfig`)

The prediction process holds one configuration revision in memory for its
whole life. This subsection specifies what is loaded, how it is indexed, and
what each lookup returns. The process that owns the snapshot is described in
`02-configuration-and-runtime.md`.

**[GTFS-320]** (Core) Which revision. At start-up the prediction process uses
the configuration revision given on its command line if any, otherwise the
`configRev` of the `ActiveRevisions` row. If that row is not valid (either
value negative) an error is logged and loading proceeds with the invalid value,
producing an empty snapshot, so that the process can still be used to test an
AVL feed. Before loading, the process-wide time zone is set from the first
agency of the **active** revision in the database (not of a revision given on
the command line); when that revision has no agency the time zone is left at
the system default. *Source: `applications/Core.java`
constructor.*

**[GTFS-321]** (Core) Loading reads, for the chosen revision and in this order:
blocks; routes; trip patterns; stops; agencies; calendars; calendar dates; fare
attributes; fare rules; frequencies; transfers. A database error during loading
is fatal: it is logged, printed to standard error, and the process exits with
status −1. *Source: `gtfs/DbConfig.java` `read()`, `actuallyReadData()`.*

**[GTFS-322]** (Core) Lazy loading. By default only the block rows are loaded
up front; each block's trips (and through them schedule times, travel times,
trip patterns and stop paths) are loaded from the database the first time they
are needed, over a database session that stays open for the life of the
process. When `transitclock.blockLoading.agressive` is true the blocks are
loaded together with their trips, travel times, trip patterns and stop paths in
one pass. *Source: `gtfs/DbConfig.java` `read()`; `db/structs/Block.java`
`getBlocks()`, `getTrips()`.*

> **Porting note.** Lazy loading exists to make start-up fast with Hibernate.
> A Go implementation is free to load the whole revision eagerly, provided
> start-up time and memory are acceptable; if it loads lazily it MUST make the
> first load of a block's trips safe under concurrent access (Java serialises
> all lazy loads on one process-wide lock) and MUST recover from a lost
> database connection by reconnecting and retrying (Java replaces its
> long-lived session when a lazy load fails with a socket error).

**[GTFS-323]** (Extended) Keep-alive. A background task runs the statement
named by `transitclock.db.validateQuery` on the long-lived session every 60
seconds, under the lazy-loading lock; failures are logged only. A Go
implementation using a connection pool does not need this. *Source:
`gtfs/DbConfig.java` constructor.*

**[GTFS-324]** (Core) Indexes built at load time:

| Index | Key | Value |
|---|---|---|
| blocks by service | service ID, then block ID | block |
| blocks by route | (service ID, route ID), and also (absent, route ID) | list of blocks whose route-ID set contains the route |
| routes by ID | route ID | route |
| routes by short name | route short name | route |
| ordered route list | | all routes, see [GTFS-325] |
| trip patterns by route | route ID | list of trip patterns |
| stops by ID | stop ID | stop |
| stops by code | integer stop code | stop (stops without a code are not indexed) |
| routes by stop | stop ID | the routes that have a trip pattern serving the stop |
| calendar dates by day | epoch milliseconds of local midnight | list of calendar dates |

*Source: `gtfs/DbConfig.java` `actuallyReadData()`.*

> **Quirk (bug).** A route can be stored although none of its trip patterns is
> ([GTFS-292]), for example when its only trip has no start time. Building the
> routes-by-stop index then fails in Java with a null-pointer error, and Core
> does not start (observed). A reimplementation MUST treat such a route as
> serving no stop.

**[GTFS-325]** (Core) The ordered route list is read ordered by stored route
order and then short name. *Source: `db/structs/Route.java` `getRoutes()`.*

> **Quirk.** After reading, the Java code renumbers in memory the routes that
> are neither "at beginning" nor "at end" ([GTFS-098]) starting from 1000.
> Because the importer stores a definite order for every route ([GTFS-097]) and
> every stored order is then classified as one or the other, this renumbering
> never applies to data written by the importer. Do not port it.

**[GTFS-326]** (Core) Block lookups.

- `block(serviceId, blockId)`: the block, or absent. When `serviceId` is
  absent: the block with that ID under the first of the *currently active
  service IDs* that has one. The currently active service IDs are computed for
  the system's current time by the service-calendar logic
  (`core/ServiceUtils.java`), which is specified outside this section.
- `blocksForAllServiceIds(blockId)`: every block with that ID across service
  IDs.
- `blocks(serviceId)`: all blocks of the service; an empty collection when the
  service has none.
- `blocks()`: all blocks of the revision.
- `blocksForRoute(serviceId, routeId)`: the blocks of that service whose trips
  touch the route; with `serviceId` absent, the blocks of all services; absent
  when there are none.
- `blockCount()`: the number of blocks.

*Source: `gtfs/DbConfig.java` `getBlock()`, `getBlocksForAllServiceIds()`,
`getBlocks()`, `getBlocksForRoute()`, `getBlockCount()`.*

**[GTFS-327]** (Core) Route lookups. `routeById(id)` and
`routeByShortName(name)` are separate exact-match lookups returning the route
or absent; neither falls back to the other. Callers that accept "ID or short
name" try both themselves, in an order that differs by caller. `routes()`
returns the ordered list, read-only. `routesForStop(stopId)` returns the routes
serving a stop. `tripPatternsForRoute(routeId)` returns the route's patterns or
absent. *Source: `gtfs/DbConfig.java`.*

**[GTFS-328]** (Core) Stop lookups. `stop(id)` by stop ID and `stop(code)` by
integer stop code; each returns the stop or absent. *Source: `gtfs/DbConfig.java`
`getStop()`.*

**[GTFS-329]** (Core) Trip lookup `trip(key)`, where `key` is a trip ID or a
trip short name:

1. Return the trip cached under `key`, if any.
2. Query the database for the trip with trip ID `key` in this revision. If
   found, cache it under `key` and return it.
3. Otherwise treat `key` as a trip short name: load (once, then cache per short
   name) all trips of this revision with that short name; return the first one
   whose service ID is among the currently active service IDs, caching it under
   its trip ID; if none is active, return absent.

A failed lookup by ID is not cached, so each repeat queries the database again.
*Source: `gtfs/DbConfig.java` `getTrip()`, `getTripUsingTripShortName()`;
`db/structs/Trip.java` `getTrip()`, `getTripByShortName()`.*

> **Quirk.** Step 2 expects at most one row. When several trips of the revision
> share the trip ID (exact-times frequency expansions, [GTFS-160]) the Java
> query raises a "did not return a unique result" error that reaches the caller
> (observed). This includes every arrival and departure of a vehicle on such a
> trip, because the trip history cache looks the trip up by its ID, so Java
> records none for it (observed). A reimplementation SHOULD return the one with
> the earliest start time, and MUST NOT look up by ID the trip of a record whose
> trip instance it already has.


**[GTFS-330]** (Core) `trips()` loads every trip of the revision on first call
and returns a map from trip ID to trip; trips that share an ID collapse to one
entry. *Source: `gtfs/DbConfig.java` `getTrips()`.*

**[GTFS-331]** (Core) Calendar lookups: all calendars; the calendars whose
service is active now; all calendar dates; the calendar dates for the day
containing a given instant (keyed by local midnight of that day); all service
IDs (taken from the calendars only); the currently active service IDs. Agency
lookups: all agencies in stored order; the first agency, or absent when the
revision has none. `configRev()` returns the loaded revision. *Source:
`gtfs/DbConfig.java`.*

**[GTFS-332]** (Core) No hot reload. The snapshot is loaded once. The
prediction process does not watch the `ActiveRevisions` row and does not notice
an import that activates a new revision; it serves the revision it started
with until it is restarted. Activating a new configuration therefore means:
import with `-storeNewRevs`, then restart the prediction process. *Source:
`applications/Core.java` constructor (the only caller of `DbConfig.read()`).*

> **Porting note.** A Go implementation MAY add an atomic snapshot swap, but
> every cache keyed by trip, block or stop path (see `08-prediction-generation.md`)
> would have to be rebuilt at the same moment, and vehicle assignments
> re-established. Restart-on-import is the specified behaviour.

### 3.26 Periodic download of the GTFS feed

**[GTFS-360]** (Extended) An optional module, run inside the prediction process
when listed in its module configuration, MUST loop forever: sleep
`transitclock.gtfs.intervalMsec`, then check the feed ([GTFS-361]); any failure
is logged (and e-mailed through the error-notification channel) and the loop
continues. The first check happens one interval after start-up. *Source:
`gtfs/GtfsUpdatedModule.java` `run()`.*

**[GTFS-361]** (Extended) One check:

1. The local file is `transitclock.gtfs.dirName` + `/` + the part of
   `transitclock.gtfs.url` after its last `/`.
2. Send an HTTP GET for the URL. If the local file exists, add the header
   `If-Modified-Since` with the file's modification time **plus 10 minutes**,
   in RFC 1123 format in GMT.
3. On status 200, when the local file's modification time is greater than 0
   and the response's `Last-Modified` is earlier than it, treat the response
   as 304. Otherwise save the body to the local file (creating directories),
   and set the file's modification time to the response's `Last-Modified`. A
   response without a `Last-Modified` header counts as last modified at time
   0 (the epoch) in both places.
4. On 200 after saving: log at info level; send an e-mail to the addresses in
   `transitclock.monitoring.emailRecipients` with subject
   `GTFS file was updated for <agencyId>` and body
   `For <agencyId> the GTFS file <url> was updated so was downloaded to <file>`;
   then copy the file, preserving its modification time, to
   `<parent of dirName>/<yyyy-MM-dd of the file's modification time>/<file name>`.
   An archive file that already exists there is not overwritten: the copy
   fails and an error is logged.
5. On 304: log at info level. On any other status or an I/O error: log an
   error.

*Source: `gtfs/GtfsUpdatedModule.java` `get()`; `utils/HttpGetFile.java`
`getFile()` (`connection.getLastModified()`, which is 0 when the header is
missing; `file.lastModified() > 0 && remote < file.lastModified()`;
`file.setLastModified(connection.getLastModified())`).*

> **Quirk (Java defect; do not copy).** When
> `transitclock.monitoring.emailRecipients` is not set, which is the default, the
> e-mail of step 4 fails with a null-pointer error, so the new file is in place but
> is never archived (observed). A failure to reach the mail server does not have
> this effect. A reimplementation MUST archive the file whether or not an e-mail
> can be sent, and SHOULD skip the e-mail when there is no recipient.

> **Quirk — servers that send no `Last-Modified`.** Two things follow from
> step 3. A local file that already has an ordinary modification time is
> **never** replaced from such a server: every 200 response is treated as
> 304. A file that the module itself saved from such a server has its
> modification time set to 0; the test "greater than 0" then fails, so every
> later check that receives 200 saves the body again and sends the e-mail
> again. Only the first save is archived (under the date of the epoch in the
> process time zone); each later copy fails because that file exists. A reimplementation SHOULD, for a response without the header,
> compare the body with the local file, treat an identical body as a 304, and
> otherwise save it and leave the file's modification time at the time of the
> download.

**[GTFS-362]** (Extended) The module only downloads and notifies. It does
**not** run the importer or restart anything; a person or an external script
acts on the e-mail. *Source: `gtfs/GtfsUpdatedModule.java` `run()`, `get()`,
`archive()`; `utils/HttpGetFile.java` `getFile()` (the request header).*

> **Quirk.** The request carries the header `User-Agency: Transitime` (a
> misspelling of `User-Agent`). It need not be copied.

**[GTFS-365]** (Extended) Download for `-gtfsUrl` ([GTFS-004]). The file is
saved into the given directory, or by default into
`<home directory>/gtfs/<agencyId>/<MM-dd-yyyy of today>/`, under the name taken
from the URL after its last `/` (or `DEFAULT_FILE` if the URL has no `/`). The
download, including when an existing local file is kept, follows UTIL-191
(`03-utilities.md`). A file that is kept is then used. An exception (for example, the host cannot be reached) is
logged and reported as "no file". *Source:
`gtfs/HttpGetGtfsFile.java` `getFile()`; `utils/HttpGetFile.java`.*

> **Quirk.** The HTTP status is not checked here. After an error status such as
> 404 nothing is written, but the import goes on with the local file name. If an
> older file is there it is imported, and activated with `-storeNewRevs`. A
> reimplementation MUST use the existing file after a 304, and SHOULD end with an
> error after any other status than 200.

### 3.27 Nearest stops to a location

**[GTFS-370]** (Extended) `stopsByLocation(loc, maxDistance)` returns, for each
route and direction near a location, the stop a rider standing there would most
likely use. It runs against the snapshot.

1. Consider each route whose extent is within `maxDistance` metres of `loc`.
2. For each direction ID of the route and each trip pattern of that direction,
   find the pattern's candidate stop: walk the pattern's stop paths in order,
   and take a stop as the new best when its distance to `loc` (measured to the
   end-of-path location of its stop path, not to the stop's own coordinates;
   IPC-031) is less than the
   best so far **plus 40 m** (so a later stop wins over an earlier one unless it
   is 40 m or more farther). If the pattern's **last** stop qualifies as the
   new best under that rule, the pattern has no candidate (riders cannot board
   there). If the best is farther than `maxDistance`, the pattern has no
   candidate.
3. For the direction: if every pattern's candidate is the same stop, use it.
   Otherwise use the nearest candidate (IPC-031 in
   `10-service-interfaces.md`; Java first tests that the candidate's
   prediction result is not empty, which is always true, Quirk under IPC-031).
4. Each result carries the trip pattern, the route short name, the stop ID and
   the distance to the stop.

*Source: `gtfs/StopsByLoc.java` `getStops()`, `determineClosestStop()`.*

### 3.28 GTFS writers

**[GTFS-375]** (Extended) The package contains writers that produce GTFS CSV
files from the raw row structures. They are used by offline tools described in
`14-operations-and-tooling.md` (for example the schedule generator), not by the
importer. Formats:

| Writer | Header |
|---|---|
| routes | `route_id,agency_id,route_short_name,route_long_name,route_type,route_color,route_text_color` |
| stops | the twelve standard `stops.txt` columns; latitude and longitude with six decimals |
| trips | the ten standard `trips.txt` columns |
| shapes | the five standard `shapes.txt` columns; latitude and longitude with six decimals |
| stop times | `trip_id,arrival_time,departure_time,stop_id,stop_sequence,stop_headsign,pickup_type,drop_off_type,shape_dist_traveled` |
| extended stop times | the stop-times columns followed by original, minimum and maximum arrival time, arrival standard deviation and count, and the same five for departures |

In the stop-times writers times are `HH:MM:SS` (eight spaces when absent),
`stop_id` is padded to five characters, `stop_sequence` to two and
`shape_dist_traveled` is written with two decimals padded to six characters.
*Source: `gtfs/writers/*`.*

## 4. Configuration

Command-line options are listed in [GTFS-001]. The configuration parameters
read by the code in this section are:

| Parameter | Type and default | Meaning |
|---|---|---|
| `transitclock.gtfs.routeIdFilterRegEx` | string, default none | Keep only routes whose ID fully matches ([GTFS-060]). |
| `transitclock.gtfs.tripIdFilterRegEx` | string, default none | Keep only trips whose ID fully matches ([GTFS-061]). |
| `transitclock.gtfs.tripShortNameRegEx` | string, default none | Derive a trip short name from the trip ID ([GTFS-121]). |
| `transitclock.gtfs.blockIdRegEx` | string, default none | Rewrite block IDs ([GTFS-122]). |
| `transitclock.gtfs.stopCodeBaseValue` | integer, default none | Added to a stop code derived from a numeric stop ID ([GTFS-101]). |
| `transitclock.gtfs.minDistanceBetweenStopsToDisambiguateHeadsigns` | double, default 1000.0, metres | Threshold in [GTFS-190]. |
| `transitclock.gtfs.capitalize` | boolean, default false | Enable capitalisation in the title formatter ([GTFS-066]). |
| `transitclock.gtfs.outputPathsAndStopsForGraphingRouteIds` | string, default none | Comma-separated route IDs for the debugging dump ([GTFS-262]). |
| `transitclock.gtfs.url` | string, no default | Feed URL for the periodic download ([GTFS-361]). |
| `transitclock.gtfs.dirName` | string, no default | Directory for the periodic download. |
| `transitclock.gtfs.intervalMsec` | long, default 14 400 000, milliseconds | Period of the download check (4 hours). |
| `transitclock.blockLoading.agressive` | boolean, default false | Load blocks with all their trips up front ([GTFS-322]). The misspelling is part of the name. |
| `transitclock.db.validateQuery` | string, default `SELECT 1` | Keep-alive statement ([GTFS-323]). |
| `transitclock.db.batchSize` | integer, default 100 | Objects per write batch ([GTFS-296]). |
| `transitclock.monitoring.emailRecipients` | string, default none | Comma-separated addresses notified in [GTFS-361]. |
| `transitclock.core.agencyId` | string | Agency identifier used in file paths and e-mail text; defined in `02-configuration-and-runtime.md`. |
| `transitclock.core.integrationTest` | JVM system property | See [GTFS-009]. |

The following names begin with `transitclock.gtfs.` but belong to other
components and are specified elsewhere: `agencyId`, `gtfsDirectory`,
`gtfsRouteType`, `nextBusAgencyId`, `nextbusFeedUrl`, `serviceId`,
`validBlockIds`.

## 5. Porting notes

- **Determinism.** The Java importer's output depends on hash-map iteration
  order in several places (see the note under [GTFS-145]) and on the wall
  clock ([GTFS-109], [GTFS-107], [GTFS-297]). The Go implementation MUST be
  deterministic given the same files, options and injected clock, and tests
  MUST NOT assert on values that Java derives from hash order.
- **String hash.** [GTFS-173] needs Java's `String.hashCode` over UTF-16 code
  units. In Go, convert the string with `utf16.Encode([]rune(s))` and fold with
  `h = 31*h + uint32(unit)` in `uint32`; format with `%x`. For ASCII stop IDs
  iterating over bytes gives the same result.
- **Regular expressions.** Filters ([GTFS-060], [GTFS-061]) are full matches;
  the trip-short-name and block-ID expressions ([GTFS-121], [GTFS-122]) are
  searches. The title rules need look-around ([GTFS-068]).
- **Integer truncation.** `trunc` in [GTFS-270] is Java's `(int)` cast of a
  double: toward zero, NaN becomes 0, and out-of-range values saturate. Go's
  `int(x)` on NaN or out-of-range input is implementation-defined, so guard
  those cases.
- **Null versus zero.** Many fields are three-valued in Java (`Integer`,
  `Boolean`, `Double` that may be null): schedule arrival and departure, trip
  start and end time, stop code, `layover_stop`, `wait_stop`, route order
  before [GTFS-097], break time, maximum distance and maximum speed. Use
  pointer or `sql.Null*` types; do not collapse absent to 0 or false.
- **Geometry in double precision.** Stop-path polylines and lengths are
  computed in 64-bit floating point with the formulas in `03-utilities.md`.
  Use the same formulas, not a geodesic library, or lengths will differ in the
  centimetres and matching ties may resolve differently.
- **Memory.** `stop_times.txt` for a large agency has millions of rows. The
  Java importer holds all rows in memory at once; a Go implementation may do
  the same but SHOULD group by trip while reading rather than building
  intermediate lists.
- **One session.** Java uses a single Hibernate session and relies on cascade
  to write the object graph. In Go write tables explicitly in dependency
  order inside one transaction: travel times, stop paths and trip patterns
  before the trips that refer to them, trips before blocks, then the join
  tables.
- **Exit paths.** Replace every `System.exit` with a returned error
  ([GTFS-312]).

## 6. Acceptance tests

Fixtures referred to below:

- **5A** — `transitclockIntegration/src/test/resources/gtfs/5A/` (one WMATA
  route; files `agency.txt`, `calendar.txt`, `calendar_dates.txt`,
  `routes.txt`, `shapes.txt`, `stop_times.txt`, `stops.txt`, `trips.txt`). A
  second copy at `transitclockIntegration/src/main/resources/wmata_gtfs/5A/`
  differs only in `calendar.txt` (`end_date` 20160618 instead of 20180618).
- **A40** — `transitclockIntegration/src/test/resources/gtfs/A40/` (a newer
  WMATA route with `feed_info.txt`, `shape_dist_traveled` and `timepoint`
  columns).

Every calendar in 5A ends on 2018-06-18. Tests that import 5A and expect trips
MUST either run with an injected clock earlier than 2018-06-19 00:00
America/New_York or first rewrite the `end_date` column to a future date, as
the Java pipeline harness does
(`transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/CoreHarness.java`).
Below, "5A with live calendars" means one of those two arrangements, imported
with the default options of [GTFS-001] and no supplemental directory.

The values in 6.10 were recorded from a run of the Java importer; that run
used a look-ahead of 1000 m, not the default, and its parameters are listed
there. The other counts stated for 5A were obtained by reading the fixture
files with a script and applying the rules of this section; they were not
obtained by running the Java importer (see section 7).

### 6.1 Title formatter

#### AT-GTFS-001 — Absent title stays absent
- Covers: [GTFS-065]
- Source: existing test `transitclock/src/test/java/org/transitclock/gtfs/TitleFormatterTest.java` `processTitle_nullStaysNull`
- Given a title formatter with no rule file.
- When `processTitle` is called with an absent value.
- Then the result is absent.

#### AT-GTFS-002 — No rules and no capitalisation leaves text unchanged
- Covers: [GTFS-065], [GTFS-067]
- Source: existing test `transitclock/src/test/java/org/transitclock/gtfs/TitleFormatterTest.java` `processTitle_withoutRegexFileReturnsOriginalUnchanged`
- Given a title formatter with no rule file and `transitclock.gtfs.capitalize` false.

| Input | Output |
|---|---|
| `MAIN ST` | `MAIN ST` |
| (empty string) | (empty string) |

#### AT-GTFS-003 — Rules are applied in order
- Covers: [GTFS-067], [GTFS-068]
- Source: existing test `transitclock/src/test/java/org/transitclock/gtfs/TitleFormatterTest.java` `processTitle_appliesConfiguredRegexReplacements`
- Given a rule file with the two lines `Bart=>BART` and `Us=>US`.

| Input | Output |
|---|---|
| `Bart Station` | `BART Station` |
| `Us Bank` | `US Bank` |

#### AT-GTFS-004 — Look-around rules normalise spacing around `&`
- Covers: [GTFS-068]
- Source: existing test `transitclock/src/test/java/org/transitclock/gtfs/TitleFormatterTest.java` `processTitle_enforcesSpacingAroundAmpersand`
- Given a rule file with the two lines `&(?! )=>& ` (the replacement is `&`
  followed by one space) and `(?<! )&=> &` (the replacement is one space
  followed by `&`).

| Input | Output |
|---|---|
| `Main&Elm` | `Main & Elm` |
| `Main & Elm` | `Main & Elm` |

#### AT-GTFS-005 — `isReplaceTitle` matches replacement text exactly
- Covers: [GTFS-069]
- Source: existing test `transitclock/src/test/java/org/transitclock/gtfs/TitleFormatterTest.java` `isReplaceTitle_matchesConfiguredReplacement`
- Given a rule file with the line `Bart=>BART`.

| Input | Result |
|---|---|
| `BART` | true |
| `Bart` | false |

#### AT-GTFS-006 — Comments and blank lines in the rule file are ignored
- Covers: [GTFS-067]
- Source: existing test `transitclock/src/test/java/org/transitclock/gtfs/TitleFormatterTest.java` `regexFile_ignoresCommentsAndBlankLines`
- Given a rule file with these five lines: `-- dash comment`, `// slash comment`,
  an empty line, a line of three spaces, and `Bart=>BART`.
- When `processTitle("Bart Station")` is called.
- Then the result is `BART Station`.

- Given a rule file with the lines `Foo=>Bar` and `[bad=>X`.
- When an import uses it.
- Then the import fails with an error that names `[bad`, and nothing is written.

#### AT-GTFS-007 — A line without the delimiter is skipped
- Covers: [GTFS-067]
- Source: existing test `transitclock/src/test/java/org/transitclock/gtfs/TitleFormatterTest.java` `regexFile_skipsLinesWithoutDelimiter`
- Given a rule file with the lines `no delimiter on this line` and `Bart=>BART`.
- When `processTitle("Bart")` is called.
- Then the result is `BART`, and an error naming line 1 has been logged.

#### AT-GTFS-008 — A missing rule file is not fatal
- Covers: [GTFS-067]
- Source: existing test `transitclock/src/test/java/org/transitclock/gtfs/TitleFormatterTest.java` `missingRegexFile_constructorDoesNotThrow`
- Given the rule file name `/does/not/exist/regex-does-not-exist.txt`.
- When the formatter is constructed and `processTitle("unchanged")` is called.
- Then construction succeeds and the result is `unchanged`.

#### AT-GTFS-009 — Reporting unused rules never fails
- Covers: [GTFS-072]
- Source: existing tests `transitclock/src/test/java/org/transitclock/gtfs/TitleFormatterTest.java` `logRegexesThatDidNotMakeDifference_withFlagDisabledIsNoOp`, `logRegexesThatDidNotMakeDifference_withFlagEnabledCompletes`. The tests assert only that the calls return; the log lines below are derived from [GTFS-072].
- Given formatter `F1` built from a rule file with the single line
  `Bart=>BART` and with unused-rule tracking **off**.
- When the unused-rule report is requested on `F1`.
- Then the call returns normally and one error is logged:
  `Cannot list regexs that made a difference because when the TitleFormatter was constructed this feature was not enabled.`
- Given formatter `F2` built from a rule file with the lines `Bart=>BART` and
  `Neverseen=>NOPE`, with tracking **on**, after `processTitle("Bart Station")`
  has returned `BART Station`.
- When the unused-rule report is requested on `F2`.
- Then the call returns normally and one info line is logged:
  `Regexs that did not affect any titles and could be removed to possibly speed up processing are: "Neverseen", `
  (the line names `Neverseen` and does not name `Bart`).
- Given `F2` after `processTitle("Neverseen Bart")` has also been called.
- Then the report logs
  `All regexs that were configured made a difference. None need to be removed.`

#### AT-GTFS-010 — Capitalisation
- Covers: [GTFS-066]
- Source: derived from the rules of [GTFS-066], applied to `stop_name` and
  `route_long_name` values in fixture 5A. Each character after whitespace or
  one of `-/.&@(:;` is title-cased; all others are lower-cased; `+` is not a
  delimiter but follows a space, so it is "capitalised" to itself.
- Given `transitclock.gtfs.capitalize` true and no rule file.

| Input | Output |
|---|---|
| `DC-DULLES` | `Dc-Dulles` |
| `N MOORE ST + 19TH ST` | `N Moore St + 19th St` |
| `HERNDON-MONROE PK & RD + BUS BAY A` | `Herndon-Monroe Pk & Rd + Bus Bay A` |
| `DULLES AIRPORT MAIN TERMINAL + ARRIVALS/DOOR` | `Dulles Airport Main Terminal + Arrivals/Door` |

### 6.2 Parsing and field derivation

#### AT-GTFS-015 — Time-of-day parsing
- Covers: [GTFS-031]
- Source: derived; arithmetic `H×3600 + M×60 + S`. The first two inputs are
  values from fixture 5A `stop_times.txt`.

| Input | Seconds | Arithmetic |
|---|---|---|
| `15:10:00` | 54600 | 15×3600 + 10×60 |
| `16:08:47` | 58127 | 57600 + 480 + 47 |
| `00:00:00` | 0 | |
| `25:10:00` | 90600 | 25×3600 + 600 |
| `8:05` | 29100 | 8×3600 + 300, seconds absent |
| `-0:30:00` | −1800 | negated |

#### AT-GTFS-016 — Route fields for 5A and A40
- Covers: [GTFS-096]
- Source: derived from fixture rows. 5A `routes.txt` (header
  `agency_id,route_id,route_short_name,route_long_name,route_type,route_color,route_text_color`):
  `1,5A,5A,DC-DULLES,3,010101,000000`. A40 `routes.txt` (header
  `route_id,agency_id,route_short_name,route_long_name,route_desc,route_type,route_url,route_color,route_text_color`):
  `A40,1,A40,Columbia Pike-National Landing,,3,,d83a1f,ffffff`. The id,
  short name and name of 5A are also recorded (AT-GTFS-093).
- Given no rule file and capitalisation off, and a route that has at least one
  trip pattern.
- Then the route objects have:

| Field | 5A | A40 |
|---|---|---|
| id | `5A` | `A40` |
| short name | `5A` | `A40` |
| long name | `DC-DULLES` | `Columbia Pike-National Landing` |
| name | `5A - DC-DULLES` | `A40 - Columbia Pike-National Landing` |
| type | `3` | `3` |
| color | `010101` | `d83a1f` |
| text color | `000000` | `ffffff` |
| hidden | false | false |

  The prefix is added because the short name has at most 9 characters and the
  long name does not contain it.

#### AT-GTFS-017 — Route name edge cases
- Covers: [GTFS-096]
- Source: derived from the rule in [GTFS-096].

| `route_short_name` | `route_long_name` | short name | name |
|---|---|---|---|
| `7` | `Route 7 Crosstown` | `7` | `Route 7 Crosstown` (long name contains `7`) |
| `EXPRESS-10X` | `Airport` | `EXPRESS-10X` | `Airport` (short name has 11 characters) |
| absent | `Blue Line` | `Blue Line` | `Blue Line` |
| `12` | absent | `12` | `12` |

#### AT-GTFS-018 — Stop code
- Covers: [GTFS-101]
- Source: derived. First row is from 5A `stops.txt` (header
  `stop_id,stop_name,stop_lat,stop_lon,stop_code`):
  `13056,HERNDON-MONROE PK & RD + BUS BAY A,38.951704,-77.383009,5001925`.

| `stop_id` | `stop_code` | `stopCodeBaseValue` | Resulting code |
|---|---|---|---|
| `13056` | `5001925` | not set | 5001925 |
| `13056` | `5001925` | 1000000 | 5001925 (base not added to an explicit code) |
| `4632` | absent | not set | 4632 |
| `4632` | absent | 1000000 | 1004632 |
| `A12` | absent | 1000000 | none |

#### AT-GTFS-019 — Headsign clean-up
- Covers: [GTFS-155]
- Source: derived from the rule in [GTFS-155]; first row is the headsign of 5A
  trip 868586300.

| Raw headsign | Route ID | Stored headsign |
|---|---|---|
| `EAST to L'ENFANT PLAZA STATION` | `5A` | `EAST to L'ENFANT PLAZA STATION` |
| `5A - Downtown` | `5A` | `Downtown` |
| `5A:Airport` | `5A` | `Airport` |
| `5Airport Express` | `5A` | `irport Express` (the prefix test is purely textual) |
| absent, first stop time has `stop_headsign` `Mall` | `5A` | `Mall` |
| absent, no `stop_headsign` | `5A` | `Loop` |

#### AT-GTFS-020 — Trip short name and block ID defaults
- Covers: [GTFS-121], [GTFS-156]
- Source: derived. 5A `trips.txt` (header
  `route_id,trip_id,service_id,trip_headsign,direction_id,block_id,shape_id`) has
  no `trip_short_name` column; row
  `5A,868586300,8,EAST to L'ENFANT PLAZA STATION,0,SE-13,5A:01`.

| `trip_id` | `trip_short_name` | `block_id` | `tripShortNameRegEx` | short name | block ID |
|---|---|---|---|---|---|
| `868586300` | absent | `SE-13` | not set | `868586300` | `SE-13` |
| `868586300` | absent | absent | not set | `868586300` | `868586300` |
| `868586300` | `101` | absent | not set | `101` | `101` |
| `868586300` | absent | absent | `^8685(\d+)` | `86300` | `86300` |

#### AT-GTFS-021 — Boolean extension columns
- Covers: [GTFS-021], [GTFS-023], [GTFS-024]
- Source: derived from [GTFS-021].
- Given a `routes.txt` or `stops.txt` row whose `hidden` column has the value
  shown.

| Value | Parsed as |
|---|---|
| `1` | true |
| `t` | true |
| `true` | true |
| `0` | false |
| `TRUE` | false (the comparison is case-sensitive) |
| `yes` | false |
| empty, or column absent | absent (treated as false for `hidden` and `timepoint`; "use the default rule" for `layover_stop` and `wait_stop`) |

#### AT-GTFS-022 — Past calendar dates are dropped
- Covers: [GTFS-106], [GTFS-108]
- Source: derived. Fixture 5A `calendar_dates.txt` (header
  `service_id,date,exception_type`) has 6326 rows, for example `13,20030602,1`;
  its latest `date` is 20160617.
- Given fixture 5A and an import time of 2018-06-18 12:00 America/New_York.
- Then no calendar-date object is created, because every date plus 24 hours is
  earlier than the import time.
- Given instead a `calendar_dates.txt` row `8,20180618,2` and the same import
  time.
- Then one calendar-date object is created, with date 2018-06-18 00:00
  America/New_York (epoch 1529294400000 ms) and exception type `2`.

#### AT-GTFS-023 — Removing a stop from a route's trips
- Covers: [GTFS-138], [GTFS-051]
- Source: derived from [GTFS-138]; base rows as in AT-GTFS-025 and AT-GTFS-028.
- Given 5A with live calendars and a supplemental `stops.txt`:

  ```
  stop_id,deleteFromRoutes,deleteFirstStopFromRoutes
  13056,7X:5A,
  14253,,5A
  ```
- Then trip 868586300 (shape `5A:01`, originally 14253, 13056, 14078, 15241,
  17201) has stop paths `to_14078`, `14078_to_15241`, `15241_to_17201`: stop
  14253 is dropped as the first stop, and stop 13056 is dropped everywhere.
- And its start time is 57116 (15:51:56) and its end time is 58140.
- And a `5A:02` trip (originally 17201, 4632, 14078, 13056, 13060, 14253) has
  stops 17201, 4632, 14078, 13060, 14253: stop 14253 is kept because it is not
  the first stop.

#### AT-GTFS-024 — First stop without a departure time
- Covers: [GTFS-139], [GTFS-142], [GTFS-146], [GTFS-147], [GTFS-148], [GTFS-158]
- Source: derived from [GTFS-139], [GTFS-157] and [GTFS-158].
- Given a trip with stop times (stop, arrival, departure, sequence):
  (`A`, 08:00:00, absent, 1), (`B`, 08:10:00, 08:10:00, 2),
  (`C`, 08:20:00, 08:20:00, 3).
- Then an error is logged for the first stop and all three stop times are kept.
- And the schedule times are (arrival 28800, departure absent),
  (absent, 29400), (30000, absent).
- And the trip's start time is 29400 and its end time is 30000.
- And the stop path to `A` has layover false, wait false and schedule adherence
  false, because its stop time has no departure.

#### AT-GTFS-100 — Rows of fixture 5A as read
- Covers: [GTFS-022], [GTFS-025], [GTFS-027], [GTFS-028], [GTFS-090], [GTFS-105], [GTFS-106], [GTFS-121]
- Source: fixture `transitclockIntegration/src/test/resources/gtfs/5A`
  (`agency.txt`, `routes.txt`, `trips.txt`, `shapes.txt`, `calendar.txt`).
  The epoch values are derived: midnight of 27 March 2016 and of 18 June 2018
  in `America/New_York` (both in daylight-saving time, UTC−4).
- Given fixture 5A unmodified, no supplemental directory and no filters.
- When the files are read.
- Then the raw rows are:

| File | Data rows | First data row, as fields |
|---|---|---|
| `agency.txt` | 1 | agency ID `1`, name `WMATA`, URL `http://www.wmata.com`, time zone `America/New_York`, language `EN`, phone `202.962.2589`, fare URL absent |
| `routes.txt` | 1 | route ID `5A`, agency ID `1`, short name `5A`, long name `DC-DULLES`, type `3`, color `010101`, text color `000000` |
| `trips.txt` | 372 | route ID `5A`, trip ID `868586300`, service ID `8`, headsign `EAST to L'ENFANT PLAZA STATION`, direction ID `0` (text), block ID `SE-13`, shape ID `5A:01`, short name `868586300` (the default of [GTFS-121]) |
| `shapes.txt` | 7795 (3742 for `5A:01`, 4053 for `5A:02`) | shape ID `5A:01`, sequence 20001, latitude 38.953651, longitude −77.447189, distance travelled absent |

- And the raw-route map has exactly one key, `5A`.
- And seven calendar objects exist. All have start date 1459051200000 and end
  date 1529294400000 (epoch milliseconds), and these day flags:

| Service ID | Mon | Tue | Wed | Thu | Fri | Sat | Sun |
|---|---|---|---|---|---|---|---|
| `8` | true | true | true | true | true | false | false |
| `21` | false | false | false | false | false | true | false |
| `22` | false | false | false | false | false | false | true |
| `13`, `14`, `15`, `16` | false | false | false | false | false | false | false |

- And a `calendar.txt` value of `01`, `true` or `2` in a day column gives
  false for that day (only the text `1` is true).

#### AT-GTFS-101 — Where title rules are applied
- Covers: [GTFS-073], [GTFS-072], [GTFS-096], [GTFS-155]
- Source: derived from [GTFS-073] and fixture 5A (route long name
  `DC-DULLES`; stop 14253 named
  `DULLES AIRPORT MAIN TERMINAL + ARRIVALS/DOOR`; headsign
  `WEST to DULLES AIRPORT` on the `5A:02` trips).
- Given 5A with live calendars, capitalisation off, and a rule file with the
  two lines `DULLES=>Dulles` and `WMATA=>Metro`.
- When the import runs.
- Then:

| Object | Field | Value |
|---|---|---|
| route `5A` | long name | `DC-Dulles` |
| route `5A` | name | `5A - DC-Dulles` |
| route `5A` | short name, ID | `5A`, `5A` |
| stop `14253` | name | `Dulles AIRPORT MAIN TERMINAL + ARRIVALS/DOOR` |
| stop `14253` | ID | `14253` |
| every `5A:02` trip, and trip pattern `shape_5A:02_17201_to_14253_689bc454` | headsign | `WEST to Dulles AIRPORT` |
| agency | name | `WMATA` (agency names are not processed) |

- And the unused-rule report is the info line
  `Regexs that did not affect any titles and could be removed to possibly speed up processing are: "WMATA", `.

#### AT-GTFS-102 — Problems are logged with record numbers and the import continues
- Covers: [GTFS-310], [GTFS-311], [GTFS-120], [GTFS-141]
- Source: derived from [GTFS-311]; message text from `gtfs/GtfsData.java`
  `processTripsData()`. Fixture 5A `trips.txt` has a header and 372 data
  rows, so an appended row is on physical line 374 and is record 373.
- Given 5A with live calendars, with the row
  `ZZ,X1,8,NOWHERE,0,SE-99,5A:01` appended to `trips.txt`.
- When the import runs.
- Then one warning is logged with the text
  `The trip id=X1 in the trips.txt file at line # 373 refers to route id=ZZ but that route is not in the routes.txt file. Therefore that trip is being discarded.`
- And the import completes with the results of AT-GTFS-028 and AT-GTFS-034.
- Given instead that a blank line is inserted between the header and the
  first data row of `trips.txt` before the same row is appended.
- Then the warning still says `line # 373` (blank lines are not counted).
- Given instead 5A with the `stop_times.txt` row of trip 868586300 and
  `stop_sequence` 4 changed to arrival and departure `15:05:00` (before the
  15:10:00 of the previous stop).
- Then two errors are logged for that row ([GTFS-141]), the row is kept, the
  import completes, and the same 126 blocks and 2 trip patterns are written.

### 6.3 Trips, patterns and blocks from fixture 5A

#### AT-GTFS-025 — Schedule times and trip times for one trip
- Covers: [GTFS-026], [GTFS-135], [GTFS-145], [GTFS-157], [GTFS-158], [GTFS-162]
- Source: derived from fixture 5A `stop_times.txt` (header
  `trip_id,stop_id,arrival_time,departure_time,timepoint,stop_sequence,pickup_type,drop_off_type`):

  ```
  868586300,14253,15:10:00,15:10:00,0,1,,
  868586300,13056,15:18:00,15:18:00,0,4,,
  868586300,14078,15:51:56,15:51:56,0,6,,
  868586300,15241,16:08:47,16:08:47,0,9,,
  868586300,17201,16:09:00,16:09:00,0,11,,
  ```
- Given 5A with live calendars.
- Then trip 868586300 has these schedule times (arrival equals departure on
  every row, so only the last stop keeps an arrival):

| Position | Stop | GTFS seq | Arrival | Departure |
|---|---|---|---|---|
| 0 | 14253 | 1 | absent | 54600 |
| 1 | 13056 | 4 | absent | 55080 |
| 2 | 14078 | 6 | absent | 57116 |
| 3 | 15241 | 9 | absent | 58127 |
| 4 | 17201 | 11 | 58140 | absent |

- And its start time is 54600 and its end time is 58140.

#### AT-GTFS-026 — Stop-path IDs and flags for the same trip
- Covers: [GTFS-170], [GTFS-146], [GTFS-147], [GTFS-148]
- Source: derived from the rows in AT-GTFS-025. The `timepoint` column is 0 on
  every row and 5A `stops.txt` has no extension columns.

| Position | Stop-path ID | Layover | Wait | Schedule adherence | Last stop |
|---|---|---|---|---|---|
| 0 | `to_14253` | true | true | true | false |
| 1 | `14253_to_13056` | false | false | false | false |
| 2 | `13056_to_14078` | false | false | false | false |
| 3 | `14078_to_15241` | false | false | false | false |
| 4 | `15241_to_17201` | false | false | true | true |

#### AT-GTFS-027 — Repeated stops within a trip get `_loop` IDs
- Covers: [GTFS-170]
- Source: derived from the rule in [GTFS-170].
- Given a trip whose cleaned stop times visit stops `A`, `B`, `A`, `B`, `A`,
  `B` in that order.
- Then the stop-path IDs are `to_A`, `A_to_B`, `B_to_A`, `A_to_B_loop`,
  `B_to_A_loop`, `A_to_B_loop_loop`.

#### AT-GTFS-028 — Trip patterns of 5A
- Covers: [GTFS-171], [GTFS-172], [GTFS-173], [GTFS-174]
- Source: recorded (`golden/wmata-5a-golden.txt`, section `CONFIG`; produced as described in `15-end-to-end-acceptance.md`, subsection 6.19) for the two pattern IDs and their headsigns, directions and
  stop-path counts, which equal the recording (AT-GTFS-093). The shape
  column, the trip counts and the explanation are derived from fixture 5A:
  `trips.txt` has 372 trips: 186 with
  `shape_id` `5A:01`, `direction_id` 0 and headsign
  `EAST to L'ENFANT PLAZA STATION`, and 186 with `shape_id` `5A:02`,
  `direction_id` 1 and headsign `WEST to DULLES AIRPORT`. Every `5A:01` trip has
  the five stops and sequence numbers of AT-GTFS-025; every `5A:02` trip has
  stops 17201, 4632, 14078, 13056, 13060, 14253 with sequence numbers 1, 3, 5,
  10, 13, 15. Hashes: Java `String.hashCode` of `1425313056140781524117201` is
  `0xa2cf332e`, and of `17201463214078130561306014253` is `0x689bc454`.
- Given 5A with live calendars.
- Then exactly two trip patterns exist:

| Pattern ID | Shape | Direction | Headsign | Stop paths | Trips |
|---|---|---|---|---|---|
| `shape_5A:01_14253_to_17201_a2cf332e` | `5A:01` | `0` | `EAST to L'ENFANT PLAZA STATION` | 5 | 186 |
| `shape_5A:02_17201_to_14253_689bc454` | `5A:02` | `1` | `WEST to DULLES AIRPORT` | 6 | 186 |

- And both have route ID `5A` and route short name `5A`.
- And neither headsign is changed by [GTFS-190], because each headsign group
  holds a single pattern.

#### AT-GTFS-029 — Java string hash used in pattern IDs
- Covers: [GTFS-173]
- Source: derived; `h = 31×h + c` over the characters, 32-bit wrap-around.

| String | Hash (decimal) | Lower-case hex | Arithmetic |
|---|---|---|---|
| `abc` | 96354 | `17862` | 97×961 + 98×31 + 99 |
| `ABC` | 64578 | `fc42` | 65×961 + 66×31 + 67 |
| `1425313056140781524117201` | 2731488046 (unsigned) | `a2cf332e` | computed by the same recurrence |

#### AT-GTFS-030 — Different `stop_sequence` numbering makes a variation pattern
- Covers: [GTFS-171], [GTFS-173]
- Source: derived from [GTFS-171] and [GTFS-173]; hash of `ABC` from AT-GTFS-029.
- Given two trips on the same route with `shape_id` `S`, both visiting stops
  `A`, `B`, `C`; trip `T1` numbers them 1, 2, 3 and trip `T2` numbers them 10,
  20, 30; `T1` is processed first.
- Then two trip patterns exist: `shape_S_A_to_C_fc42` containing `T1`, and
  `shape_S_A_to_C_fc42_variation1` containing `T2`.

#### AT-GTFS-031 — An expired feed produces nothing and fails
- Covers: [GTFS-109], [GTFS-155], [GTFS-094], [GTFS-312]
- Source: derived. Fixture 5A `calendar.txt` rows all have `end_date`
  20180618; the latest date in `calendar_dates.txt` is 20160617.
- Given fixture 5A unmodified and an import time later than 2018-06-19 00:00
  America/New_York.
- When the import runs.
- Then a warning is logged for each of the seven calendars (service IDs 8, 13,
  14, 15, 16, 21, 22), every one of the 372 trips is discarded with a warning,
  no trip pattern is created, route 5A is skipped because it has no trips, and
  the import terminates with a fatal error at the block creation step.
- And nothing is written to the database and the `ActiveRevisions` row is
  unchanged.

#### AT-GTFS-032 — Service validity ignores the day-of-week flags
- Covers: [GTFS-109]
- Source: derived. Fixture 5A `calendar.txt` (header
  `service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,end_date`)
  has service 13 with all seven day flags 0 and service 8 with Monday to Friday
  1; both have `start_date` 20160327 and `end_date` 20180618.
- Given an import time of 2018-06-18 12:00 America/New_York.
- Then the valid service IDs are 8, 13, 14, 15, 16, 21 and 22, and all 372
  trips are kept (60 each for services 8, 13, 14, 15 and 16, and 36 each for
  services 21 and 22).

#### AT-GTFS-033 — Calendars are generated when `calendar.txt` is absent
- Covers: [GTFS-107]
- Source: derived from [GTFS-107].
- Given fixture 5A with `calendar.txt` removed and an import date `D`.
- Then seven calendars exist, one per service ID in `trips.txt` (8, 13, 14, 15,
  16, 21, 22), each with all seven days in service, start date `D` and end date
  `D` plus six calendar months, and all 372 trips are kept.

#### AT-GTFS-034 — Blocks of 5A
- Covers: [GTFS-200], [GTFS-201], [GTFS-203]
- Source: recorded (`golden/wmata-5a-golden.txt`, section `CONFIG`; produced as described in `15-end-to-end-acceptance.md`, subsection 6.19) for the count of 126 blocks (AT-GTFS-093). The breakdown of
  that count and the values of block `SE-13` are derived from fixture 5A
  `trips.txt` and `stop_times.txt` (a recorded block is in AT-GTFS-096). Distinct
  (`service_id`, `block_id`) pairs: 21 each for services 8, 13, 14, 15 and 16,
  11 for service 22 and 10 for service 21; 5×21 + 11 + 10 = 126. Block `SE-13`
  of service 8 has trips 868589900 (first stop 13:55:16), 868586300 (15:10:00),
  868589800 (16:25:00) and 868586500 (17:45:00, last stop 18:44:00).
- Given 5A with live calendars.
- Then 126 blocks exist.
- And the block with service ID `8` and block ID `SE-13` has trips, in order,
  868589900, 868586300, 868589800, 868586500; start time 50116
  (13×3600 + 55×60 + 16); end time 67440 (18×3600 + 44×60); and route IDs
  {`5A`}.

#### AT-GTFS-035 — Block end time is the last-starting trip's end time
- Covers: [GTFS-203], [GTFS-158]
- Source: derived from [GTFS-203] and [GTFS-158].
- Given a block with two trips: `T1` from 28800 to 36000 and `T2` from 30000 to
  32000.
- Then the block's trips are `T1`, `T2`, its start time is 28800 and its end
  time is 32000 (not 36000).

- An implementation that uses the latest end time (recommended under
  [GTFS-203]) gives 36000.
- Given instead a block with two trips: `T1` from 28800 to 30000, and `T2` from
  31000 whose last stop has no time and whose latest schedule time is 35000. Then
  the block's end time is 35000 ([GTFS-158]; the Java import fails).

#### AT-GTFS-036 — Same stop twice in a row
- Covers: [GTFS-140], [GTFS-147], [GTFS-157]
- Source: derived from [GTFS-140].
- Given a trip with stop times (stop, arrival, departure, sequence):
  (`A`, 08:00:00, 08:00:00, 1), (`B`, 08:10:00, 08:10:00, 2),
  (`B`, 08:15:00, 08:15:00, 3), (`C`, 08:30:00, 08:30:00, 4), and no extension
  columns.
- Then the cleaned stop times are `A` (seq 1), `B` (seq 3, arrival 29400,
  departure 29700, wait-stop mark set) and `C` (seq 4), and a warning has been
  logged.
- And the schedule time at `B` is arrival 29400, departure 29700, and the stop
  path to `B` has the wait flag true.
- Given instead that the third row is (`B`, 08:10:00, 08:10:00, 3).
- Then the third row is dropped with a warning and `B` keeps sequence 2.

#### AT-GTFS-037 — Out-of-order times are reported, not repaired
- Covers: [GTFS-141]
- Source: derived from [GTFS-141].
- Given a trip with stop times (`A`, 08:00:00, 08:00:00, 1),
  (`B`, 07:55:00, 07:55:00, 2), (`C`, 08:30:00, 08:30:00, 3).
- Then two errors are logged for the second row (arrival before the previous
  time and departure before the previous time), all three stop times are kept
  unchanged, and the schedule times are departure 28800, departure 28500,
  arrival 30600.

#### AT-GTFS-038 — Unknown references
- Covers: [GTFS-120], [GTFS-130], [GTFS-136]
- Source: derived.
- Given fixture 5A with live calendars plus: a `trips.txt` row with `route_id`
  `ZZ` and `trip_id` `X1`; a `stop_times.txt` row for trip 868586300 with
  `stop_id` `99999` and `stop_sequence` 2; and a `frequencies.txt` row with
  `trip_id` `NOPE`.
- Then trip `X1` is not created and a warning names it; trip 868586300 still
  has exactly the five stop paths of AT-GTFS-026; the frequency row is ignored
  with an error; and the import succeeds.

#### AT-GTFS-039 — Frequency expansion
- Covers: [GTFS-131], [GTFS-160], [GTFS-161]
- Source: derived from [GTFS-160] and [GTFS-161].
- Given a trip `F1` with `block_id` `B7` and stop times (`A`, 00:00:00,
  00:00:00, 1), (`B`, 00:10:00, 00:10:00, 2), and one `frequencies.txt` row
  `F1,06:00:00,07:00:00,1200,1`.
- Then three trips are written, all with trip ID `F1`, for
  `t` = 21600, 22800, 24000 (the next value, 25200, is not below `end_time`):

| Start time | End time | Departure at `A` | Arrival at `B` | Block ID | Exact-times-headway | No schedule |
|---|---|---|---|---|---|---|
| 21600 | 22200 | 21600 | 22200 | `B7_06:00:00` | true | false |
| 22800 | 23400 | 22800 | 23400 | `B7_06:20:00` | true | false |
| 24000 | 24600 | 24000 | 24600 | `B7_06:40:00` | true | false |

- And three blocks exist, one per block ID.
- Given instead the row `F1,06:00:00,07:00:00,1200,0`.
- Then one trip is written with trip ID `F1`, block ID `B7`, start time 21600,
  end time 25200, departure at `A` 0, arrival at `B` 600, no-schedule true, and
  its stop paths have layover, wait and schedule-adherence all false.

#### AT-GTFS-040 — Headsign disambiguation
- Covers: [GTFS-190], [GTFS-191]
- Source: derived from [GTFS-190]. The distance between 5A stops 17201
  (38.884763, −77.021489) and 14253 (38.953562, −77.447485) is about 37 640 m by
  the formula in `03-utilities.md`, which is above the 1000 m default.
- Given a route with two trip patterns that both have headsign `Downtown`:
  `F` (created first) with 10 stop paths ending at stop 17201, named
  `D ST SW + 7TH ST SW`, and `P` with 5 stop paths ending at stop 14253, named
  `DULLES AIRPORT MAIN TERMINAL + ARRIVALS/DOOR`.
- Then `P` and all its trips get the headsign
  `Downtown to DULLES AIRPORT MAIN TERMINAL + ARRIVALS/DOOR`, `F` is unchanged,
  and a warning is logged.
- Given instead that `F` has 5 stop paths and `P` has 10.
- Then `F` and all its trips get `Downtown to D ST SW + 7TH ST SW` and `P` is
  unchanged.
- Given instead a rule file containing `Dwntwn=>Downtown`.
- Then neither headsign changes.
- Given instead
  `transitclock.gtfs.minDistanceBetweenStopsToDisambiguateHeadsigns` = 50000.
- Then neither headsign changes.

#### AT-GTFS-041 — Route order assignment
- Covers: [GTFS-097], [GTFS-098]
- Source: derived from [GTFS-097] and [GTFS-098]. Padded names: `2` →
  `00000002`, `10` → `00000010`, `A` → `A`; compared as text,
  `00000002` < `00000010` < `A`.
- Given five routes with trips: names `10`, `A` and `2` with no `route_order`;
  name `Late` with `route_order` 2000; name `First` with `route_order` 5.
- Then the sorted order is `First`, `2`, `10`, `A`, `Late`.
- And the stored route orders are `First` 5, `2` 6, `10` 7, `A` 8, `Late` 2000.

#### AT-GTFS-042 — Unused stops and calendars are not written
- Covers: [GTFS-260], [GTFS-261]
- Source: derived. Fixture 5A `stops.txt` has seven stops (13056, 13060, 14078,
  14253, 15241, 17201, 4632) and all seven are used by the two patterns of
  AT-GTFS-028.
- Given 5A with live calendars plus one extra `stops.txt` row
  `99998,UNUSED,38.9,-77.0,` and one extra `calendar.txt` row for service ID
  `99` with a future `end_date`.
- Then exactly seven stops and seven calendars are written, and no
  calendar-date row for a service other than 8, 13, 14, 15, 16, 21, 22 is
  written.

#### AT-GTFS-043 — Unscheduled blocks
- Covers: [GTFS-208], [GTFS-209]
- Source: derived from [GTFS-208]; block count from AT-GTFS-034.
- Given 5A with live calendars and a supplemental `routes.txt`:

  ```
  route_id,unscheduled_block_suffix
  5A,-unsched
  ```
- Then 133 blocks exist: the 126 of AT-GTFS-034 plus one block with ID
  `5A-unsched` for each of the seven service IDs 8, 13, 14, 15, 16, 21, 22.
- And each `5A-unsched` block has start time 0, end time 86400 and exactly two
  trips: the first trip of pattern `shape_5A:01_14253_to_17201_a2cf332e`
  followed by the first trip of pattern `shape_5A:02_17201_to_14253_689bc454`.

#### AT-GTFS-103 — Break time, maximum distance and maximum speed of a stop path
- Covers: [GTFS-149], [GTFS-023], [GTFS-026], [GTFS-170]
- Source: derived from [GTFS-149].
- Given a feed with one valid service, stops `A`, `B`, `C`, no shapes, and:

  `routes.txt`

  ```
  route_id,route_short_name,route_long_name,route_type,break_time
  R,R,Ring,3,300
  ```

  `trips.txt`

  ```
  route_id,service_id,trip_id
  R,S,T
  ```

  `stop_times.txt`

  ```
  trip_id,stop_id,arrival_time,departure_time,stop_sequence,max_distance,max_speed
  T,A,08:00:00,08:00:00,10,,
  T,B,08:10:00,08:10:00,20,120.5,25.0
  T,C,08:20:00,08:20:00,30,,
  ```
- Then the trip pattern of `T` has these stop paths:

| Position | Stop-path ID | Stop | GTFS seq | Last stop in trip | Route | Break time | Max distance | Max speed |
|---|---|---|---|---|---|---|---|---|
| 0 | `to_A` | `A` | 10 | false | `R` | 300 | absent | absent |
| 1 | `A_to_B` | `B` | 20 | false | `R` | 300 | 120.5 | 25.0 |
| 2 | `B_to_C` | `C` | 30 | true | `R` | 300 | absent | absent |

- Given the same feed without the `break_time` column.
- Then the break time of every stop path is absent.

#### AT-GTFS-104 — A pattern keeps the flags of the trip that created it
- Covers: [GTFS-175], [GTFS-171], [GTFS-172], [GTFS-148]
- Source: derived from [GTFS-175].
- Given a feed with one route, one shape and stops `A`, `B`, `C`; trips `T1`
  and `T2` on the same service and shape, both visiting `A`, `B`, `C` with
  `stop_sequence` 1, 2, 3 and times 08:00:00, 08:10:00, 08:20:00 (`T1`) and
  09:00:00, 09:10:00, 09:20:00 (`T2`); the `timepoint` column of the row for
  `B` is `1` for `T1` and `0` for `T2`; the rows of `T1` come first in
  `stop_times.txt`; and an implementation that processes trip IDs in the
  order in which they first appear there, as the note under [GTFS-145]
  recommends (the order of the Java program is unspecified).
- Then exactly one trip pattern exists and both trips belong to it.
- And its stop path `A_to_B` has the schedule-adherence flag true.
- Given the same feed with the rows of `T2` first.
- Then exactly one trip pattern exists and its stop path `A_to_B` has the
  schedule-adherence flag false.

#### AT-GTFS-105 — Block groups: missing start time, gaps and overlaps
- Covers: [GTFS-202], [GTFS-204], [GTFS-201], [GTFS-292], [GTFS-158]
- Source: derived from [GTFS-202] and [GTFS-204].
- Given a feed with one route, one valid service `S` and stops `A`, `B`, and
  these trips (stop, arrival, departure):

| Trip | Block | Stop times | Start | End |
|---|---|---|---|---|
| `T1` | `B1` | (`A`, 08:00:00, absent), (`B`, 08:10:00, absent) | absent | 29400 |
| `T2` | `B1` | (`A`, 09:00:00, 09:00:00), (`B`, 09:30:00, 09:30:00) | 32400 | 34200 |
| `T3` | `B2` | (`A`, 08:00:00, 08:00:00), (`B`, 09:00:00, 09:00:00) | 28800 | 32400 |
| `T4` | `B2` | (`A`, 08:30:00, 08:30:00), (`B`, 08:45:00, 08:45:00) | 30600 | 31500 |
| `T5` | `B2` | (`A`, 12:00:00, 12:00:00), (`B`, 12:30:00, 12:30:00) | 43200 | 45000 |

- Then an error is logged for the first stop of `T1` ([GTFS-139]).
- And no block exists for (`S`, `B1`), and neither `T1` nor `T2` is written.
- And one block exists for (`S`, `B2`) with trips `T3`, `T4`, `T5` in that
  order, start time 28800 and end time 45000.
- And nothing is logged about `T4` starting before `T3` ends or about the gap
  before `T5`.

#### AT-GTFS-117 — A trip without stop times and a route without a written trip
- Covers: [GTFS-145], [GTFS-136], [GTFS-094], [GTFS-292], [GTFS-324]
- Source: derived. The Java program fails twice here: the import aborts because
  of `T1`, and without `T1` Core does not start because of `R2` (Quirks under
  [GTFS-145] and [GTFS-324]). The result below is the required behaviour.
- Given a feed with routes `R1`, `R2`, `R3`, one valid service `S`, stops `A`
  and `B`, and these trips (stop, arrival, departure):

| Trip | Route | Block | Stop times |
|---|---|---|---|
| `T1` | `R1` | `B1` | (`X`, 08:00:00, 08:00:00), where `X` is not in `stops.txt` |
| `T2` | `R2` | `B2` | (`A`, 08:00:00, absent), (`B`, 08:10:00, absent) |
| `T3` | `R3` | `B3` | (`A`, 08:00:00, 08:00:00), (`B`, 08:10:00, 08:10:00) |

- When the feed is imported and a snapshot of the new revision is loaded.
- Then the import succeeds and logs an error for `T1`.
- And no trip, trip pattern, block or route is written for `R1`.
- And route `R2` is written, but no trip, trip pattern or block of it.
- And trip `T3`, its trip pattern, block `B3` and route `R3` are written.
- And the snapshot loads; stops `A` and `B` are each served by `R3` only; and
  route `R2` is found by its route ID and has no trip patterns.

### 6.4 Supplemental data and filters

#### AT-GTFS-045 — Supplemental route row overrides selected columns
- Covers: [GTFS-050], [GTFS-051], [GTFS-052], [GTFS-097]
- Source: derived from [GTFS-051].
- Given 5A with live calendars and a supplemental directory whose `routes.txt`
  is:

  ```
  route_id,route_order,hidden,route_long_name
  5A,3,1,Dulles Express
  ```
- Then route `5A` has route order 3, hidden true, long name `Dulles Express`,
  name `5A - Dulles Express`, and color `010101`, text color `000000` and type
  `3` as in the main file.

#### AT-GTFS-046 — Supplemental route matched by short name
- Covers: [GTFS-052]
- Source: derived from [GTFS-052].
- Given the same feed and a supplemental `routes.txt`:

  ```
  route_short_name,hidden
  5A,1
  ```
- Then route `5A` is hidden.
- Given instead a supplemental row `route_id` = `ZZ`.
- Then a warning is logged and no route changes.

#### AT-GTFS-047 — Supplemental stop time delete
- Covers: [GTFS-052], [GTFS-053]
- Source: derived from [GTFS-053]; base rows as in AT-GTFS-025.
- Given 5A with live calendars and a supplemental `stop_times.txt`:

  ```
  trip_id,stop_id,delete
  868586300,15241,1
  ```
- Then trip 868586300 has four stop paths with IDs `to_14253`,
  `14253_to_13056`, `13056_to_14078`, `14078_to_17201`, and it belongs to a
  trip pattern different from the other 185 `5A:01` trips.

#### AT-GTFS-048 — Route filter
- Covers: [GTFS-060], [GTFS-062]
- Source: derived from [GTFS-060].
- Given 5A with live calendars and
  `transitclock.gtfs.routeIdFilterRegEx` = `5`.
- Then `routes.txt` yields no routes (the expression must match `5A` in full)
  and the import terminates with a fatal error.
- Given instead the value `5.*`.
- Then route `5A` and its 372 trips are imported.

#### AT-GTFS-106 — Stop times of a trip removed by the route filter
- Covers: [GTFS-062], [GTFS-139], [GTFS-136], [GTFS-145]
- Source: derived from the Quirk under [GTFS-139]. The Java program fails
  with a null-pointer error in the second and third cases; the results below are the
  required behaviour.
- Given a feed with routes `R1` and `R2` (short names `R1` and `R2`), one
  valid service, stops `A`, `B`, trip `T1` on `R1` and trip `T2` on `R2`, each
  with stop times (`A`, 08:00:00, 08:00:00, 1), (`B`, 08:10:00, 08:10:00, 2),
  and `transitclock.gtfs.routeIdFilterRegEx` = `R1`.
- Then route `R1`, trip `T1`, one trip pattern and one block are written;
  no trip `T2` exists; one warning names `T2` as a trip ID found in
  `stop_times.txt` that cannot be configured; and the import succeeds.
- Given the same feed with the departure time of `T2`'s first row removed.
- Then the result is the same, plus one error for the first stop of `T2`
  without a departure time; that message carries no line number.
- Given the same feed, `T2`'s first row restored, and `stops.txt` giving stop
  `A` the extension column `deleteFromRoutes` = `R2`.
- Then the result is the same as in the first case: the route of `T2` is
  unknown, so its stop time at `A` is not removed by [GTFS-138], and the trip
  is discarded later.

### 6.5 Stop-path geometry

In these tests coordinates are (latitude, longitude) in degrees. One degree of
latitude is `π/180 × 6371000` = 111 194.93 m. Lengths are to be compared with a
tolerance of 0.01 m. Options are the defaults of [GTFS-001] unless stated:
offset 0, maximum stop-to-path distance 60 m, vertex tolerance 3 m, no
trimming, look-ahead 6000 m.

#### AT-GTFS-050 — Empty inputs
- Covers: [GTFS-216]
- Source: existing test `transitclock/src/test/java/org/transitclock/gtfs/StopPathProcessorTest.java` `processPathSegments_withEmptyInputsIsANoOp`
- Given no shape points, no stops and no trip patterns, with offset 0.0,
  maximum stop-to-path distance 50.0, vertex tolerance 5.0, no trimming,
  look-ahead 1000.0 and the loop-back exception enabled.
- When geometry processing runs.
- Then it completes without error.

#### AT-GTFS-051 — Shape points may arrive out of order
- Covers: [GTFS-215]
- Source: existing test `transitclock/src/test/java/org/transitclock/gtfs/StopPathProcessorTest.java` `constructor_handlesDuplicateShapeIdsAndSortsThem`
- Given two shape points for shape `shape-A`: (47.6, −122.3) with sequence 2 and
  (47.6001, −122.3001) with sequence 1, and no trip patterns.
- When the geometry processor is constructed.
- Then construction succeeds; the working polyline for `shape-A` is
  [(47.6001, −122.3001), (47.6, −122.3)].

#### AT-GTFS-052 — Pattern without a shape
- Covers: [GTFS-217], [GTFS-227]
- Source: derived from [GTFS-217]. 5A stops 14253 (38.953562, −77.447485) and
  13056 (38.951704, −77.383009) are 5579.23 m apart by the formula in
  `03-utilities.md`.
- Given a trip pattern with no shape whose stops are 14253 then 13056.
- Then stop path 0 has polyline [(38.953562, −77.447485), (38.953562,
  −77.447485)] and length 0.
- And stop path 1 has polyline [(38.953562, −77.447485), (38.951704,
  −77.383009)] and length 5579.23 m.

#### AT-GTFS-053 — Stops on a straight shape
- Covers: [GTFS-219], [GTFS-220], [GTFS-224], [GTFS-226], [GTFS-227]
- Source: derived. The shape is the single segment `S0` = (38.000, −77.0) to
  `S1` = (38.010, −77.0), length 0.010° × 111 194.93 = 1111.95 m. Stop `A` =
  (38.002, −77.0) lies on it 0.002° × 111 194.93 = 222.39 m from `S0`; stop `B`
  = (38.008, −77.0) lies on it 889.56 m from `S0`; 889.56 − 222.39 = 667.17.
- Given a trip pattern on that shape with stops `A` then `B`.
- Then stop path 0 has polyline [`S0`, `A`] and length 222.39 m.
- And stop path 1 has polyline [`A`, `B`] and length 667.17 m.
- And no warning about stops far from the shape is logged.
- Given instead `-trimPathBeforeFirstStopOfTrip`.
- Then stop path 0 has polyline [`A`, `A`] and length 0, and stop path 1 is
  unchanged.

#### AT-GTFS-054 — A stop too far from the shape bends the path through the stop
- Covers: [GTFS-223], [GTFS-224], [GTFS-225]
- Source: derived. Same shape and stops as AT-GTFS-053 plus stop `C` = (38.005,
  −77.001), which is 87.62 m from the shape (0.001° of longitude at latitude
  38.005°), more than 60 m and less than 250 m. Distances `A`–`C` and `C`–`B`
  are each 344.90 m.
- Given a trip pattern on that shape with stops `A`, `C`, `B`.
- Then stop path 1 (to `C`) has polyline [`A`, `C`] and length 344.90 m.
- And stop path 2 (to `B`) has polyline [`C`, `B`] and length 344.90 m.
- And one warning-level message names stop `C` as 87.6 m from the shape, and
  one summary warning reports 1 stop farther than the allowable distance.
- Given instead that `C` = (38.005, −77.004) (about 350 m from the shape).
- Then the per-stop message is at error level and the polylines are built the
  same way.

#### AT-GTFS-055 — Look-ahead limit applies to the first stop
- Covers: [GTFS-220], [GTFS-222]
- Source: derived. The shape has 11 points at (38.00 + 0.01×k, −77.0) for
  k = 0…10; each segment is 1111.95 m. With limit 6000 the running total after
  segments 0…5 is 1111.95, 2223.90, 3335.85, 4447.80, 5559.75, 6671.70; the loop
  stops after segment 5 because 6671.70 > 6000. The stop `X` = (38.08, −77.0)
  is 0.02° = 2223.90 m beyond the end of segment 5.
- Given a trip pattern on that shape whose first stop is `X`, with
  `-maxDistanceBetweenStops` 6000.
- Then the best match for `X` is on segment 5 at a distance of 2223.90 m, an
  error-level "far from shape" message is logged, and stop path 0 has polyline
  [`X`, `X`].
- Given instead `-maxDistanceBetweenStops` 500.
- Then the whole shape is searched, `X` matches segment 7 at distance 0, and
  stop path 0 has polyline [point 0, points 1…7, `X`] before vertex elimination
  and [point 0, `X`] after it (all points are collinear), with length
  8 × 1111.95 = 8895.59 m.

#### AT-GTFS-056 — Vertex elimination
- Covers: [GTFS-232]
- Source: derived from [GTFS-232]. `P0` = (38.000, −77.0), `P1` = (38.001,
  −77.0), `P2` = (38.002, −77.0) are collinear; `Q` = (38.001, −77.0002) is
  17.52 m from the segment `P0`–`P2`.

| Input polyline | Tolerance | Output polyline |
|---|---|---|
| [`P0`, `P1`, `P2`] | 3.0 | [`P0`, `P2`] |
| [`P0`, `P1`, `P2`] | 0.0 | [`P0`, `P1`, `P2`] |
| [`P0`, `Q`, `P2`] | 3.0 | [`P0`, `Q`, `P2`] |
| [`P0`, `Q`, `P2`] | 20.0 | [`P0`, `P2`] |
| [`P0`, `P2`] | 3.0 | [`P0`, `P2`] |

#### AT-GTFS-057 — Loop-back exception for the first stop
- Covers: [GTFS-221], [GTFS-220]
- Source: derived. The shape is `P0` = (38.000, −77.0), `P1` = (38.010, −77.0),
  `P2` = (38.010, −77.0003), `P3` = (38.000, −77.0003): out along one meridian
  and back along another 26.28 m to the west. Segment lengths are 1111.95,
  26.28 and 1111.95 m. The first stop `X` = (38.0005, −77.0002) is 17.52 m from
  segment 0 (55.60 m along it), 1056.35 m from segment 1, and 8.76 m from
  segment 2 (1056.35 m along it). Segment 2 is closer than segment 0 by only
  8.76 m, which is less than 50 m.
- Given a trip pattern on that shape whose first stop is `X`.
- Then `X` matches segment 0, and stop path 0 has polyline
  [`P0`, (38.0005, −77.0)] and length 55.60 m.
- Given instead `-disableSpecialLoopBackToBeginningCase`.
- Then `X` matches segment 2, and stop path 0 has polyline
  [`P0`, `P1`, `P2`, (38.0005, −77.0003)] and length
  1111.95 + 26.28 + 1056.35 = 2194.58 m (vertex elimination removes nothing:
  `P1` and `P2` are each about 26.28 m from the chords that would replace them).

#### AT-GTFS-107 — A shape with fewer than two points is treated as absent
- Covers: [GTFS-234], [GTFS-217]
- Source: derived from [GTFS-234]. The Java program fails with a
  null-pointer error; the result below is the required behaviour.
- Given a trip pattern with shape ID `S1` and stops `A` (38.000, −77.0) and
  `B` (38.010, −77.0), and a `shapes.txt` whose only row for `S1` is the point
  (38.000, −77.0).
- Then one error is logged naming the shape, and the stop paths are those of
  a pattern without a shape: `to_A` with polyline [`A`, `A`] and length 0, and
  `A_to_B` with polyline [`A`, `B`] and length 1111.95 m.

### 6.6 Travel times

Throughout: default wait 10 000 ms, maximum speed 97 km/h (`maxSpeed` =
0.02694446596503258 m/ms), maximum segment length 200 m.

#### AT-GTFS-060 — Schedule-based travel times
- Covers: [GTFS-270], [GTFS-274]
- Source: derived from [GTFS-270].
- Given a trip with three stop paths of lengths 50 m, 1000 m and 300 m and
  stop times 08:00:00, 08:02:00 and 08:05:00.
- Then the record has three entries:

| Stop path | Segment length (m) | Segment travel times (ms) | Stop time (ms) | Arithmetic |
|---|---|---|---|---|
| 0 | 50 | [0] | 0 | fixed |
| 1 | 166.67 | six values of 18333 | 10000 | elapsed 120 000; stops 1; stopped 10 000; travel 110 000; segments trunc(1000/200 + 1) = 6; trunc((166.67/1000) × 110 000) = trunc(18 333.33) |
| 2 | 150 | two values of 90000 | 0 | elapsed 180 000; stops 1 − 1 = 0; stopped 0; travel 180 000; segments trunc(300/200 + 1) = 2; (150/300) × 180 000 |

- And every entry has how-set `SCHED`.

#### AT-GTFS-061 — Speed clamp
- Covers: [GTFS-270]
- Source: derived from [GTFS-270] step 3.5, second branch.
- Given a trip with three stop paths of lengths 0 m, 1000 m and 300 m and stop
  times 08:00:00, 08:00:20 and 08:05:00.
- Then for stop path 1: elapsed 20 000; stopped 10 000; travel 10 000;
  1000/10 000 = 0.1 > `maxSpeed`; 1000/20 000 = 0.05 > `maxSpeed`, so travel is
  clamped to trunc(1000 / 0.02694446596503258) = trunc(37 113.37) = 37 113; six
  segments of trunc((166.67/1000) × 37 113) = trunc(6185.5) = 6185 ms; stop time
  10 000 ms. An error containing "clamping" is logged.

#### AT-GTFS-118 — A last stop without a time still gets travel times
- Covers: [GTFS-270], [GTFS-158]
- Source: derived from [GTFS-270] step 4. The Java system writes no entry for
  stop path 2, so the value is the required behaviour, not Java's.
- Given a trip with three stop paths of lengths 0 m, 1000 m and 300 m, stop times
  08:00:00 and 08:05:00 at the first two stops and none at the third, and default
  parameters.
- Then stop path 1 has elapsed 300 000, stopped 10 000 and travel 290 000: six
  segments of trunc((166.67/1000) × 290 000) = 48 333 ms and stop time 10 000 ms.
- And stop path 2 has two segments of 150 m, each trunc((150/1000) × 290 000) =
  43 500 ms, and stop time 0.
- And where a requirement needs the trip's end time, 08:05:00 is used.

#### AT-GTFS-062 — Dwell reduced to respect the speed cap
- Covers: [GTFS-270]
- Source: derived from [GTFS-270] step 3.5, first branch.
- Given a trip with three stop paths of lengths 0 m, 600 m and 300 m and stop
  times 08:00:00, 08:00:30 and 08:05:00.
- Then for stop path 1: elapsed 30 000; stopped 10 000; travel 20 000;
  600/20 000 = 0.03 > `maxSpeed`; 600/30 000 = 0.02 ≤ `maxSpeed`, so stopped
  becomes 30 000 − trunc(600 / 0.02694446596503258) = 30 000 − 22 268 = 7732 and
  travel stays 20 000; segments trunc(600/200 + 1) = 4 of length 150 m, each
  trunc((150/600) × 20 000) = 5000 ms; stop time 7732 ms. A warning is logged.

#### AT-GTFS-063 — Stops without times share the interval
- Covers: [GTFS-270]
- Source: derived from [GTFS-270].
- Given a trip with four stop paths of lengths 0 m, 100 m, 100 m and 200 m,
  where the stop times of positions 0 and 3 are 08:00:00 and 08:02:00 and
  positions 1 and 2 have neither arrival nor departure.
- Then one interval covers stop paths 1 to 3: elapsed 120 000; distance 400;
  stops 3 − 0 − 1 = 2; stopped 20 000; travel 100 000.
- And the entries are: stop path 1, one segment of trunc((100/400) × 100 000) =
  25 000 ms, stop time 10 000; stop path 2, one segment of 25 000 ms, stop time
  10 000; stop path 3, one segment of trunc((200/400) × 100 000) = 50 000 ms
  (200 is not greater than 200, so it is not divided), stop time 0.

#### AT-GTFS-064 — Choosing travel times for a trip
- Covers: [GTFS-266], [GTFS-267], [GTFS-268], [GTFS-269]
- Source: derived from [GTFS-266].
- Given the previous travel-times revision holds, for the trip's pattern ID, a
  valid record `R` created for another trip, with the same stop-path IDs as the
  pattern.

| `R` is | Running-sum difference from the schedule-based record | Record used for the trip |
|---|---|---|
| not purely schedule-based (some entry set from AVL data) | any | `R` itself (rule 2) |
| purely schedule-based | below 60 000 ms at every stop path | `R` itself (rule 4) |
| purely schedule-based | 60 000 ms or more at some stop path | a new schedule-based record (rule 5) |
| any, but with one stop-path ID different | any | a new schedule-based record (rule 5) |

- And when `R` is used, the trip refers to the existing row, whose
  configuration revision and travel-times revision are unchanged.

- An implementation that copies carried-over records (recommended under
  [GTFS-268]) instead refers to a new row with the same travel and stop times
  and the new revision numbers.

#### AT-GTFS-065 — Counts kept by the travel-times processor
- Covers: [GTFS-265], [GTFS-279]
- Source: existing tests `transitclock/src/test/java/org/transitclock/gtfs/TravelTimesProcessorForGtfsUpdatesTest.java` `constructor_storesInputsAndIsAccessibleViaGetters`, `setNumberOfTravelTimes_nullIsIgnoredButValuesRoundTrip`, `numberOfTravelTimes_sumsListSizesAcrossTripPatterns`
- Given a newly constructed processor.
- Then its original count and its chosen count are both 0.
- Given previous-revision records grouped by pattern ID in lists of sizes 3, 1
  and 0.
- Then the original count is 4.
- Given the chosen count has been set to 42 and is then "set" to an absent
  value.
- Then the chosen count is still 42.

#### AT-GTFS-108 — First stop without any time
- Covers: [GTFS-275], [GTFS-139], [GTFS-270]
- Source: derived from [GTFS-275]. The Java program fails with a
  null-pointer error; the result below is the required behaviour.
- Given a trip with stop times (stop, arrival, departure)
  (`A`, absent, absent), (`B`, 08:10:00, 08:10:00), (`C`, 08:20:00, 08:20:00),
  stop paths of 0 m, 500 m and 300 m, and default parameters.
- Then an error is logged for the first stop ([GTFS-139]).
- And when schedule-based travel times are derived for the trip, an error is
  logged and its travel-times record has three entries: stop path 0 with `[0]` and
  stop time 0; stop path 1 with three segments of trunc(166.67 /
  0.02694446596503258) = 6185 ms and stop time 10 000 ms; stop path 2 with two
  segments of trunc((150/300) × 600 000) = 300 000 ms and stop time 0.
- And the import continues with the other trips.

#### AT-GTFS-109 — Storage limit of a travel-times entry
- Covers: [GTFS-276]
- Source: derived from [GTFS-276]. The element counts were measured by
  serialising `ArrayList<Integer>` objects with OpenJDK 21: the serialised
  size is 125 + 10 × n bytes when the n elements are distinct objects, which
  is the case for values outside −128 … 127 (`01-domain-model-and-schema.md`,
  DATA-122).
- Given an implementation that stores the segment times in the Java
  serialised format with the 100 000-byte limit.

| Segment times | Serialised size | Result |
|---|---|---|
| 5 values of 20000 | 175 | accepted (never checked: not more than 5 elements) |
| 6 values of 20000 | 185 | accepted |
| 9987 values of 20000 | 99 995 | accepted |
| 9988 values of 20000 | 100 005 | rejected |

- And when an entry is rejected during an import, the import ends with an
  error that names the stop path, the trip and the
  `-maxTravelTimeSegmentLength` option, and nothing is written to the
  database.
- An implementation with another storage format substitutes its own
  documented limit and tests one entry at the limit and one just over it.

### 6.7 Revisions and persistence

#### AT-GTFS-070 — Choice of revisions
- Covers: [GTFS-075], [GTFS-076], [GTFS-077]
- Source: derived from [GTFS-076].

| `ActiveRevisions` before | `-storeNewRevs` | Explicit `configRev` | Data written under | `ActiveRevisions` after |
|---|---|---|---|---|
| no row (created as −1, −1) | yes | none | config 0, travel times 0 | 0, 0 |
| 0, 0 | yes | none | config 1, travel times 1 | 1, 1 |
| 3, 5 | no | none | config 0, travel times 6 (Java fails instead if revision 0 already holds trips, Quirk under [GTFS-076]) | 3, 5 |
| no row | yes | 1 | config 1, travel times 0 | 1, 0 |
| 3, 5 | no | 7 | config 7, travel times 6 | 3, 5 |

- An implementation that uses `activeConfigRev + 1` in both columns (the
  preferred behaviour of [GTFS-076]) writes the third row's data under config
  4, travel times 6; the other rows are unchanged.

#### AT-GTFS-071 — Re-importing into the same revision replaces it
- Covers: [GTFS-085], [GTFS-291], [GTFS-292], [GTFS-293], [GTFS-294], [GTFS-297]
- Source: derived from [GTFS-293], [GTFS-294] and [GTFS-297].
- Given 5A with live calendars has been imported with explicit `configRev` 1
  and **without** `-storeNewRevs`, into a database whose `ActiveRevisions` row
  is (−1, −1), so that no previous travel times are carried over.
- When the same import is run again with the same options and without
  `-skipDeleteRevs`.
- Then it succeeds, and revision 1 holds 126 blocks, 372 trips, 2 trip
  patterns, 11 stop paths (5 + 6), 1 route, 7 stops and 1 agency, the same as
  after the first import. There is exactly one configuration-revision record
  for revision 1, and it has the processing time of the second run.
- The Java program does not pass this test: its second import fails, commits
  nothing and leaves the rows of the first import (Quirk under [GTFS-293]).

#### AT-GTFS-072 — Other revisions are untouched
- Covers: [GTFS-293]
- Source: derived from [GTFS-293].
- Given revision 1 holds an import of 5A.
- When 5A is imported again with `-storeNewRevs` and no explicit revision while
  `ActiveRevisions` is (1, t).
- Then revision 2 is created and every row of revision 1 is still present.

#### AT-GTFS-073 — Configuration-revision record
- Covers: [GTFS-297], [GTFS-004]
- Source: derived from [GTFS-297].
- Given an import from `-gtfsZipFileName /d/feed.zip` whose modification time is
  `M`, with `-n "spring service"`, targeting revision 4.
- Then one configuration-revision record exists for revision 4 with notes
  `spring service`, zip-file time `M`, and a processing time between the start
  and the end of the run.
- Given instead an import from `-gtfsDirectoryName`.
- Then the zip-file time is absent.

#### AT-GTFS-074 — A failed write leaves the database unchanged
- Covers: [GTFS-290]
- Source: derived from [GTFS-290].
- Given `ActiveRevisions` is (1, 1) and an import with `-storeNewRevs` whose
  write fails part-way (for example a primary-key conflict forced with
  `-skipDeleteRevs` into an occupied revision).
- Then no row written by the failed import is visible afterwards, any rows that
  the attempted revision held before are unchanged, and `ActiveRevisions` is
  still (1, 1).

#### AT-GTFS-075 — Source options
- Covers: [GTFS-003], [GTFS-004], [GTFS-007]
- Source: derived from [GTFS-003] and [GTFS-004]. The wording of the failure
  message is not asserted.

| Options given | Result |
|---|---|
| none of the three source options | failure before any file is read or downloaded: an error is logged, nothing is written to the database, and no file is deleted |
| `-gtfsZipFileName` and `-gtfsDirectoryName` | the same failure |
| `-gtfsUrl` and `-gtfsZipFileName` | the same failure; nothing is downloaded |
| all three | the same failure |
| `-gtfsDirectoryName d` | files are read from `d`; no file in `d` is deleted afterwards |
| `-gtfsZipFileName /d/z.zip -unzipSubdirectory u` (relative) | files are extracted to `/d/u` and the `.txt` files there are deleted afterwards |
| `-gtfsZipFileName /d/z.zip -unzipSubdirectory /abs` | files are extracted to `/abs` |
| `-gtfsUrl http://example.test/f/gtfs.zip -unzipSubdirectory rel` | the zip file is saved as `rel/gtfs.zip` and its entries are extracted to `rel/rel` |
| `-gtfsUrl http://example.test/f/gtfs.zip -unzipSubdirectory /abs` | the zip file is saved as `/abs/gtfs.zip` and its entries are extracted to `/abs` |

#### AT-GTFS-076 — Import logging is quiet
- Covers: [GTFS-296], [GTFS-314]
- Source: existing test `transitclock/src/test/java/org/transitclock/gtfs/GtfsImportLoggingTest.java` (source-level checks that `StopPathProcessor` contains no `System.out`/`System.err` printing or `printStackTrace`, and that `DbWriter` does not log "Saving block #", "flushing with" or "flushed with" at info level)
- Given 5A with live calendars and the log level set to info.
- When the import runs.
- Then nothing is written to standard output or standard error by the geometry
  step, and the number of info-level lines produced by the writer does not grow
  with the number of blocks except for one progress line per 1000 blocks.

#### AT-GTFS-077 — Fatal input conditions
- Covers: [GTFS-005], [GTFS-020], [GTFS-312]
- Source: derived from [GTFS-005] and [GTFS-312].

| Feed | Result |
|---|---|
| 5A with `agency.txt` removed | fatal error before any database access; nothing written |
| 5A with `agency.txt` containing only its header | the same |
| 5A with `stops.txt` removed | an error for the missing required file, then a fatal error when stop times are read; nothing written |
| 5A with `shapes.txt` removed (live calendars) | import succeeds; stop paths are straight lines between stops ([GTFS-217]) |
| 5A with `calendar_dates.txt` removed (live calendars) | import succeeds with the results of AT-GTFS-028 and AT-GTFS-034 |

#### AT-GTFS-078 — Unparseable numeric option falls back to the default
- Covers: [GTFS-001], [GTFS-002]
- Source: derived from [GTFS-002].
- Given the options `-gtfsDirectoryName d -maxStopToPathDistance abc`.
- Then an error is logged, the import runs with a maximum stop-to-path distance
  of 60.0 m, and the other defaults are those of the table in [GTFS-001]
  (in particular the vertex tolerance is 3.0 m).
- Given instead the option `-noSuchOption`.
- Then the usage text is printed and no import is attempted.

#### AT-GTFS-110 — Order of the steps of a run
- Covers: [GTFS-006], [GTFS-007], [GTFS-072], [GTFS-005]
- Source: derived from [GTFS-006].
- Given 5A with live calendars packed as `/work/5a.zip`, a rule file with the
  line `Neverseen=>NOPE`, and the options
  `-gtfsZipFileName /work/5a.zip -regexReplaceFile <rule file> -storeNewRevs`.
- When the import runs.
- Then, in this order: the eight `.txt` files exist in `/work`; the default
  time zone used for dates is `America/New_York`; the database holds the new
  revision; the unused-rule report naming `Neverseen` is logged; and no file
  ending in `.txt` remains in `/work`.
- And `/work/5a.zip` still exists.
- Given the same run against a database whose write fails.
- Then the unused-rule report is **not** logged and the eight `.txt` files
  are still in `/work`.

#### AT-GTFS-111 — Exit status
- Covers: [GTFS-008], [GTFS-002], [GTFS-003], [GTFS-005], [GTFS-312]
- Source: derived from [GTFS-008]. The column "Java" is the status of the
  Java program; a reimplementation SHOULD return a non-zero status in every
  row marked "failure".

| Run | Outcome | Java status |
|---|---|---|
| a successful import | success | 0 |
| `-h` | usage printed, nothing imported | 0 |
| an unknown option, or an option missing its argument | usage printed, nothing imported | 0 |
| none of the three source options | failure, logged | 0 |
| the database write fails | failure, logged | 0 |
| any other exception during the transformation | failure, logged | 0 |
| the `-c` configuration file cannot be read | failure | −1 (255 on POSIX) |
| `agency.txt` missing or empty | failure | −1 |
| a fatal condition of [GTFS-312] (for example the expired feed of AT-GTFS-031) | failure | −1 |

#### AT-GTFS-112 — `-skipDeleteRevs`
- Covers: [GTFS-295], [GTFS-293], [GTFS-294], [GTFS-290]
- Source: derived from [GTFS-295]. The first case is what the Java
  pipeline-test harness does on every run (head of 6.10).
- Given an empty database and an import of 5A with live calendars, explicit
  `configRev` 1, `-storeNewRevs` and `-skipDeleteRevs`.
- Then the import succeeds and revision 1 holds the same rows as the same
  import without `-skipDeleteRevs` (AT-GTFS-071).
- Given that database, and the same import run again with `-skipDeleteRevs`.
- Then the write fails on a primary-key conflict, nothing of the second run
  is committed, and revision 1 and the `ActiveRevisions` row are as the first
  run left them.

### 6.8 Configuration snapshot

#### AT-GTFS-080 — Snapshot exposes the imported data
- Covers: [GTFS-321], [GTFS-324]
- Source: existing test `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/CoreHarnessSmokeTest.java` `dbConfigExposesLoadedGtfsData` (the harness imports 5A with live calendars under explicit `configRev` 1, storing the new revisions, with the deletes of the target revision disabled as by `-skipDeleteRevs`, look-ahead 1000.0 and otherwise default options; the full list is at the head of 6.10)
- Given that import and a snapshot loaded for revision 1.
- Then the ordered route list is not empty and the collection of all blocks is
  not empty.

#### AT-GTFS-081 — Snapshot lookups on 5A
- Covers: [GTFS-100], [GTFS-102], [GTFS-250], [GTFS-326], [GTFS-327], [GTFS-328], [GTFS-329], [GTFS-331]
- Source: derived from fixture 5A and AT-GTFS-016, AT-GTFS-018, AT-GTFS-028,
  AT-GTFS-034.
- Given the snapshot of AT-GTFS-080.

| Lookup | Result |
|---|---|
| `routeById("5A")` | the route named `5A - DC-DULLES` |
| `routeByShortName("5A")` | the same route |
| `routeById("nope")` | absent |
| `routes()` | one route |
| `stop("13056")` | the stop named `HERNDON-MONROE PK & RD + BUS BAY A` at (38.951704, −77.383009) |
| `stop(5001925)` (by code) | the same stop |
| `stop("99999")` | absent |
| `routesForStop("14078")` | {route `5A`} |
| `tripPatternsForRoute("5A")` | the two patterns of AT-GTFS-028 |
| `block("8", "SE-13")` | the block of AT-GTFS-034, with four trips |
| `block("8", "nope")` | absent |
| `blocks("8")` | 21 blocks |
| `blocks("no-such-service")` | empty collection |
| `blockCount()` | 126 |
| `blocksForRoute(absent, "5A")` | 126 blocks |
| `trip("868586300")` | the trip with block ID `SE-13`, service ID `8`, start time 54600 |
| `trip("nope")` | absent |
| `firstAgency()` | name `WMATA`, time zone `America/New_York` |
| `configRev()` | 1 |

#### AT-GTFS-082 — The snapshot does not follow the active revision
- Covers: [GTFS-332]
- Source: derived from [GTFS-332].
- Given a prediction process started while `ActiveRevisions` is (1, t), holding
  the snapshot of revision 1.
- When an import with `-storeNewRevs` creates revision 2 and commits.
- Then `configRev()` on the running process still returns 1 and its lookups
  still answer from revision 1.
- And after the process is restarted, `configRev()` returns 2.

#### AT-GTFS-083 — Trip lookup by short name prefers the active service
- Covers: [GTFS-329]
- Source: derived from [GTFS-329].
- Given a revision with two trips that share trip short name `101`: trip `T-wk`
  with service ID `WK` and trip `T-sa` with service ID `SA`; no trip has trip
  ID `101`; and the currently active service IDs are {`SA`}.
- When `trip("101")` is called.
- Then the result is `T-sa`.
- Given instead that the currently active service IDs are {`SU`}.
- Then the result is absent.

#### AT-GTFS-084 — Start-up without a valid active revision
- Covers: [GTFS-320]
- Source: derived from [GTFS-320].
- Given a database whose `ActiveRevisions` row is (−1, −1) and no revision on
  the command line.
- When the prediction process starts.
- Then an error about invalid active revisions is logged, the process does not
  exit for that reason, and loading the snapshot for revision −1 completes with
  no routes, no stops and no blocks. Whether the remainder of start-up then
  succeeds is outside this section.

#### AT-GTFS-113 — Ordered route list
- Covers: [GTFS-325], [GTFS-324]
- Source: derived from [GTFS-325].
- Given a revision whose stored routes are (ID, stored order, short name):
  (`R1`, 5, `B`), (`R2`, 5, `A`), (`R3`, 2, `Z`), (`R4`, 1000, `C`).
- Then the ordered route list is `R3`, `R2`, `R1`, `R4`, and each route still
  reports the order that was stored for it.

#### AT-GTFS-114 — All trips by ID
- Covers: [GTFS-330]
- Source: derived from fixture 5A (372 rows in `trips.txt`, every one in a
  block) and AT-GTFS-094.
- Given the snapshot of AT-GTFS-080.
- Then `trips()` returns a map with 372 keys, and the entry for `868588900`
  is the trip of AT-GTFS-094 (block ID `SE-08`, start time 42900).
- Given a revision in which three trips produced by an exact-times frequency
  expansion ([GTFS-160]) share the trip ID `F1`.
- Then the map has exactly one entry for `F1`; which of the three it holds
  is not specified.

#### AT-GTFS-115 — Lazy and eager loading give the same snapshot
- Covers: [GTFS-322]
- Source: derived from [GTFS-322].
- Given the import of AT-GTFS-080 and two snapshots of revision 1, one loaded
  with `transitclock.blockLoading.agressive` false and one with it true.
- Then every lookup of AT-GTFS-081 gives the same result on both.
- And on the lazily loaded snapshot, when 16 concurrent callers ask for the
  trips of block (`8`, `SE-08`) before anything else has touched that block,
  every caller receives the same two trips, 868590100 then 868588900, each
  with its five or six stop paths, schedule times and travel times present.

### 6.9 Periodic download and nearest stops

#### AT-GTFS-090 — Feed download check
- Covers: [GTFS-361], [GTFS-362]
- Source: derived from [GTFS-361].
- Given `transitclock.gtfs.url` = `http://example.test/feeds/gtfs.zip`,
  `transitclock.gtfs.dirName` = `/data/gtfs/latest`,
  `transitclock.monitoring.emailRecipients` = `ops@example.test`, a reachable mail
  server, and a local file `/data/gtfs/latest/gtfs.zip` last modified at
  2024-03-01 12:00:00 GMT.
- When a check runs.
- Then the request carries `If-Modified-Since: Fri, 01 Mar 2024 12:10:00 GMT`.
- And if the server answers 304, the local file is unchanged and no e-mail is
  sent.
- And if the server answers 200 with `Last-Modified: Tue, 05 Mar 2024 08:00:00
  GMT`, the body replaces the local file, the file's modification time becomes
  that instant, an e-mail with subject `GTFS file was updated for <agencyId>`
  is sent, and a copy is written to `/data/gtfs/2024-03-05/gtfs.zip` (the date
  is formatted in the process time zone).
- And if the server answers 200 with `Last-Modified: Thu, 29 Feb 2024 08:00:00
  GMT`, the local file is unchanged and the check is treated as 304.
- And in no case is an import started.
- And with `transitclock.monitoring.emailRecipients` not set, the second answer
  still replaces the local file and writes the copy, and no e-mail is sent. (Java
  writes no copy: Quirk under [GTFS-361].)

#### AT-GTFS-091 — Nearest stop favours the next stop
- Covers: [GTFS-370]
- Source: derived from [GTFS-370].
- Given a trip pattern with stops `S1`, `S2`, `S3` in order, a location that is
  100 m from `S1`, 130 m from `S2` and 500 m from `S3`, and `maxDistance` 300.
- Then the pattern's candidate is `S2` (130 < 100 + 40), with distance 130 m.
- Given instead that the location is 100 m from `S1`, 150 m from `S2` and 500 m
  from `S3`.
- Then the candidate is `S1` (150 is not below 140; 500 is not below 140).
- Given instead that the location is 400 m from `S1`, 100 m from `S2` and 120 m
  from `S3`.
- Then the pattern has no candidate: `S3` is the last stop and qualifies as
  best under the bias (120 < 100 + 40).
- Given instead that the location is 350 m from `S1`, 400 m from `S2` and 900 m
  from `S3`.
- Then the pattern has no candidate, because the best distance 350 m exceeds
  `maxDistance`.

#### AT-GTFS-092 — Default download location for `-gtfsUrl`
- Covers: [GTFS-004], [GTFS-365]
- Source: derived from [GTFS-365].
- Given agency ID `wmata`, home directory `/home/tc`, the option
  `-gtfsUrl http://example.test/feeds/gtfs.zip`, no `-unzipSubdirectory`, and
  a run on 5 March 2024.
- Then the zip file is saved as `/home/tc/gtfs/wmata/03-05-2024/gtfs.zip`, its
  entries are extracted into `/home/tc/gtfs/wmata/03-05-2024/`, and after the
  import the `.txt` files in that directory are deleted.

#### AT-GTFS-116 — Download check when the server sends no `Last-Modified`
- Covers: [GTFS-361]
- Source: derived from the Quirk under [GTFS-361].
- Given `transitclock.gtfs.url` = `http://example.test/feeds/gtfs.zip`,
  `transitclock.gtfs.dirName` = `/data/gtfs/latest`, process time zone
  `America/New_York`, `transitclock.monitoring.emailRecipients` =
  `ops@example.test`, a reachable mail server, and a server that always answers
  200 with a body and no `Last-Modified` header.
- Given a local file `/data/gtfs/latest/gtfs.zip` last modified at 2024-03-01
  12:00:00 GMT.
- When a check runs.
- Then the local file and its modification time are unchanged, no e-mail is
  sent and nothing is archived.
- Given instead that no local file exists.
- When a check runs.
- Then the request has no `If-Modified-Since` header; the body is saved as
  `/data/gtfs/latest/gtfs.zip`; its modification time is set to 0 (1 January
  1970 00:00:00 GMT); the e-mail is sent; and a copy is written to
  `/data/gtfs/1969-12-31/gtfs.zip`.
- When a second check runs.
- Then the request carries `If-Modified-Since: Thu, 01 Jan 1970 00:10:00 GMT`,
  and the body is saved and the e-mail sent a second time.
- And the archive copy fails because `/data/gtfs/1969-12-31/gtfs.zip` exists: an
  error is logged and that file keeps the first body.

- An implementation that follows the recommendation under [GTFS-361] behaves as
  follows instead. In the first case the local file is replaced, the e-mail
  sent and the file archived if the body differs from it, and nothing happens
  if the body is identical. In the second case the saved file's modification
  time is the time of the download and the archive directory is named after
  that date; the second check changes nothing if the body is identical.

### 6.10 Recorded import of fixture 5A

The tests in this subsection pin values that were recorded from the Java
system. The recording is `golden/wmata-5a-golden.txt`, section `CONFIG`; how
it was produced is described in `15-end-to-end-acceptance.md`, subsection
6.19. The import that was recorded is the one the Java pipeline-test harness
performs (`15-end-to-end-acceptance.md`, subsection 3.2). It is restated
here so that these tests stand alone. It is called *the recorded import*
below.

| Input | Value |
|---|---|
| Feed | fixture `transitclockIntegration/src/test/resources/gtfs/5A` (`agency.txt`, `calendar.txt`, `calendar_dates.txt`, `routes.txt`, `shapes.txt`, `stop_times.txt`, `stops.txt`, `trips.txt`), copied to a temporary directory and read from there as a directory, not a zip file |
| Calendar rewrite | in the copy, the tenth field (`end_date`) of every data row of `calendar.txt` is replaced by `20500101`, so that all seven services are valid ([GTFS-109]) |
| Supplemental directory | none |
| Rule file | none (title formatter with no rules, unused-rule tracking on); `transitclock.gtfs.capitalize` false |
| Filters | none |
| Agency ID (`transitclock.core.agencyId`) | `1` |
| Database | empty schema; `ActiveRevisions` absent before the import |
| Configuration revision | explicit, 1 |
| Notes; zip file time | absent; absent |
| Store new revisions | yes (as `-storeNewRevs`) |
| Delete existing rows of the target revision | no (as `-skipDeleteRevs`) |
| Path offset distance | 0.0 m |
| Maximum stop-to-path distance | 60.0 m |
| Vertex-elimination tolerance | 3.0 m |
| Default wait time at a stop | 10 000 ms |
| Maximum speed | 97.0 km/h |
| Maximum travel-time segment length | 200.0 m |
| Trim path before the first stop of a trip | off |
| Look-ahead (`maxDistanceBetweenStops`) | **1000.0 m** (not the command-line default of 6000.0) |
| Loop-back special case | enabled (not disabled) |

Lengths are compared after rounding to three decimals, as the recording
prints them. Coordinates are compared exactly as the shortest decimal form of
the 64-bit value.

#### AT-GTFS-093 — Recorded: route, trip patterns and block count
- Covers: [GTFS-096], [GTFS-171], [GTFS-172], [GTFS-173], [GTFS-174], [GTFS-200], [GTFS-227]
- Source: recorded (`golden/wmata-5a-golden.txt`, section `CONFIG`; produced as described in `15-end-to-end-acceptance.md`, subsection 6.19)
- Given the recorded import, loaded as a snapshot of revision 1.
- Then there is one route, with ID `5A`, short name `5A` and name
  `5A - DC-DULLES`.
- And the route has exactly these two trip patterns (their order within the
  route's list is not asserted):

| Pattern ID | Headsign | Direction ID | Stop paths | Length (m) |
|---|---|---|---|---|
| `shape_5A:01_14253_to_17201_a2cf332e` | `EAST to L'ENFANT PLAZA STATION` | `0` | 5 | 37721.049 |
| `shape_5A:02_17201_to_14253_689bc454` | `WEST to DULLES AIRPORT` | `1` | 6 | 182257.621 |

- And the snapshot holds 126 blocks.
- The length of a pattern is the sum of the lengths of its stop paths after
  the first (DATA-075). In both patterns here the first stop path is 0 m long.
  For the first pattern the five lengths are those of AT-GTFS-095
  (0 + 5554.174 + 27624.497 + 4391.075 + 151.304, before rounding). For the
  second pattern the six stop-path lengths are not in the recording; computed
  from 3.19 with the parameters above they are 0.000, 427.463, 5060.478,
  35934.995, 68102.607 and 72732.079, which sum, before rounding, to the
  recorded total.

#### AT-GTFS-094 — Recorded: trip 868588900, its schedule times and stop-path flags
- Covers: [GTFS-135], [GTFS-145], [GTFS-146], [GTFS-147], [GTFS-148], [GTFS-149], [GTFS-155], [GTFS-156], [GTFS-157], [GTFS-158], [GTFS-162], [GTFS-170]
- Source: recorded (`golden/wmata-5a-golden.txt`, section `CONFIG`; produced as described in `15-end-to-end-acceptance.md`, subsection 6.19). The fixture rows the values come from are
  `trips.txt` record 131, `5A,868588900,8,EAST to L'ENFANT PLAZA STATION,0,SE-08,5A:01`,
  and these rows of `stop_times.txt` (header
  `trip_id,stop_id,arrival_time,departure_time,timepoint,stop_sequence,pickup_type,drop_off_type`):

  ```
  868588900,14253,11:55:00,11:55:00,0,1,,
  868588900,13056,12:03:00,12:03:00,0,4,,
  868588900,14078,12:29:57,12:29:57,0,6,,
  868588900,15241,12:42:50,12:42:50,0,9,,
  868588900,17201,12:43:00,12:43:00,0,11,,
  ```
- Given the recorded import, loaded as a snapshot of revision 1.
- Then trip `868588900` has service ID `8`, start time 42900, end time 45780,
  headsign `EAST to L'ENFANT PLAZA STATION`, direction ID `0`, shape ID
  `5A:01`, trip pattern `shape_5A:01_14253_to_17201_a2cf332e` and block ID
  `SE-08`.
- And it has five stop paths and five schedule times:

| Position | Stop-path ID | Stop | GTFS seq | Layover | Wait | Schedule adherence | Last stop in trip | Scheduled arrival | Scheduled departure |
|---|---|---|---|---|---|---|---|---|---|
| 0 | `to_14253` | `14253` | 1 | true | true | true | false | absent | 42900 |
| 1 | `14253_to_13056` | `13056` | 4 | false | false | false | false | absent | 43380 |
| 2 | `13056_to_14078` | `14078` | 6 | false | false | false | false | absent | 44997 |
| 3 | `14078_to_15241` | `15241` | 9 | false | false | false | false | absent | 45770 |
| 4 | `15241_to_17201` | `17201` | 11 | false | false | true | true | 45780 | absent |

- And the break time reported by every one of the five stop paths is 0
  seconds (the route has no `break_time`, so the stored value is absent; the
  accessor of DATA-067 reports 0 for a stop path that is not a layover and the
  value of `transitclock.core.defaultBreakTimeSec`, 0 by default, for one
  that is).

#### AT-GTFS-095 — Recorded: stop-path geometry of trip 868588900
- Covers: [GTFS-219], [GTFS-220], [GTFS-222], [GTFS-223], [GTFS-224], [GTFS-225], [GTFS-227], [GTFS-232], [GTFS-233]
- Source: recorded (`golden/wmata-5a-golden.txt`, section `CONFIG`; produced as described in `15-end-to-end-acceptance.md`, subsection 6.19). The explanation in the last column was
  obtained by following 3.19 on the fixture with the parameters of the
  recorded import; it is not part of the recording.
- Given the recorded import, loaded as a snapshot of revision 1.
- Then the stop paths of trip `868588900` have these polylines (latitude,
  longitude), lengths and numbers of segments:

| Position | Vertices, in order | Length (m) | Segments | How it arises |
|---|---|---|---|---|
| 0 | (38.953651, −77.447189), (38.953651, −77.447189) | 0.000 | 1 | Stop 14253 (38.953562, −77.447485) is 27.4 m from the first shape segment, within 60 m, and the closest point of that segment is its first point. Without trimming, the first stop path runs from the first shape point to the match, which here is the same point. |
| 1 | (38.953651, −77.447189), (38.95364, −77.444283), (38.951704, −77.383009) | 5554.174 | 2 | The look-ahead of 1000 m ends the search long before the shape reaches stop 13056; the best match found is 5159.7 m from the stop, so the stop is too far and the path is bent through the stop's own location. Vertex elimination reduces the 36 points to 3. |
| 2 | (38.951704, −77.383009), (38.896633, −77.071622) | 27624.497 | 1 | Too far again: a straight line from the previous stop's location to stop 14078's location. |
| 3 | (38.896633, −77.071622), (38.884752, −77.023237) | 4391.075 | 1 | The same, to stop 15241. |
| 4 | (38.884752, −77.023237), (38.884763, −77.021489) | 151.304 | 1 | The same, to stop 17201. |

- And the last vertex of each stop path is what the stop path reports as its
  end location: (38.953651, −77.447189), (38.951704, −77.383009),
  (38.896633, −77.071622), (38.884752, −77.023237), (38.884763, −77.021489).
  For positions 1 to 4 that is the stop's own location from `stops.txt`; for
  position 0 it is the first point of shape `5A:01`, not the stop's location.
- And stop path 2, which is 27.6 km long, has a single segment: long stop
  paths are not subdivided ([GTFS-233]).
- The two segments of stop path 1 are 251.288 m and 5302.885 m long
  (`01-domain-model-and-schema.md`, AT-DATA-110).

#### AT-GTFS-096 — Recorded: block SE-08
- Covers: [GTFS-156], [GTFS-200], [GTFS-201], [GTFS-203], [GTFS-209]
- Source: recorded (`golden/wmata-5a-golden.txt`, section `CONFIG`; produced as described in `15-end-to-end-acceptance.md`, subsection 6.19). The times come from these fixture rows:
  trip `868590100` (`5A,868590100,8,WEST to DULLES AIRPORT,1,SE-08,5A:02`) has
  first stop time `10:45:16` and last `11:47:16`; trip `868588900` has first
  `11:55:00` and last `12:43:00`.
- Given the recorded import, loaded as a snapshot of revision 1.
- Then the block with service ID `8` and block ID `SE-08` has start time
  38716 (10×3600 + 45×60 + 16), end time 45780 (12×3600 + 43×60) and exactly
  two trips, in this order:

| Index | Trip ID | Start time | End time | Trip pattern |
|---|---|---|---|---|
| 0 | `868590100` | 38716 | 42436 | `shape_5A:02_17201_to_14253_689bc454` |
| 1 | `868588900` | 42900 | 45780 | `shape_5A:01_14253_to_17201_a2cf332e` |

#### AT-GTFS-097 — Recorded: schedule-based travel times of trip 868588900
- Covers: [GTFS-266], [GTFS-270], [GTFS-274], [GTFS-077]
- Source: recorded (`golden/wmata-5a-golden.txt`, section `CONFIG`; produced as described in `15-end-to-end-acceptance.md`, subsection 6.19). The arithmetic column was computed from
  [GTFS-270] and reproduces every recorded value; it is not part of the
  recording.
- Given the recorded import (no earlier travel-times revision exists, so
  every trip gets schedule-based travel times; default wait 10 000 ms,
  maximum speed 97.0 km/h, maximum segment length 200.0 m), loaded as a
  snapshot of revision 1.
- Then the travel-times record of trip `868588900` has five entries, every
  one with how-set `SCHED`. Within an entry all segment times are equal:

| Position | Stop-path ID | Segment length (m) | Segments | Each segment (ms) | Sum (ms) | Stop time (ms) | Arithmetic |
|---|---|---|---|---|---|---|---|
| 0 | `to_14253` | 0.000 | 1 | 0 | 0 | 0 | fixed entry for the first stop path |
| 1 | `14253_to_13056` | 198.363 | 28 | 16785 | 469980 | 10000 | elapsed (43380 − 42900) × 1000 = 480 000; one stop × 10 000 stopped; travel 470 000; segments trunc(5554.174 / 200 + 1) = 28; length 5554.174 / 28; time trunc(470 000 / 28 = 16 785.71) |
| 2 | `13056_to_14078` | 198.737 | 139 | 11561 | 1606979 | 10000 | elapsed 1 617 000; travel 1 607 000; segments trunc(27624.497 / 200 + 1) = 139; time trunc(11 561.15) |
| 3 | `14078_to_15241` | 199.594 | 22 | 34681 | 762982 | 10000 | elapsed 773 000; travel 763 000; segments trunc(4391.075 / 200 + 1) = 22; time trunc(34 681.82) |
| 4 | `15241_to_17201` | 151.304 | 1 | 10000 | 10000 | 0 | elapsed 10 000; last stop path, so no stop is counted and nothing is stopped; 151.304 ≤ 200, one segment |

- No interval exceeds the speed cap of 97.0 × 0.2777779996395111 / 1000 =
  0.026944 m/ms (the fastest, stop path 2, is 27624.497 / 1 607 000 =
  0.01719 m/ms), so neither branch of [GTFS-270] step 3.5 applies.
- And the entries carry configuration revision 1 and travel-times revision 0
  (derived from [GTFS-076], fourth row of AT-GTFS-070; the revisions are not
  in the recording).
- The record a trip receives may be one that was created for another trip of
  the same pattern ([GTFS-266], rules 3 to 5), so in general it depends on
  the order in which trips are processed. It does not here: 69 other `5A:01`
  trips have the same four intervals between stops as trip `868588900`, and
  no other schedule-based record of the pattern is within the 60 000 ms
  tolerance of [GTFS-269], so every record this trip can receive has the
  values in the table.

## 7. Open questions

Items marked **Unverified** were established by reading the code or the
fixture files but not confirmed by running the Java system.

1. **Unverified — fixture-derived counts.** The two pattern IDs, their
   stop-path counts (5 and 6) and the count of 126 blocks are confirmed by
   the recording (6.10). The other numbers in AT-GTFS-028, AT-GTFS-034,
   AT-GTFS-042, AT-GTFS-071, AT-GTFS-081 and AT-GTFS-114 (372 trips, 186 per
   pattern, 7 stops, the trips of block `SE-13`) come from analysing the 5A
   files with a script and are not in the recording.
2. **Unverified — geometry and travel-time numbers.** The lengths in
   AT-GTFS-052 to AT-GTFS-057 and the millisecond values in AT-GTFS-060 to
   AT-GTFS-063 were computed from the formulas, not observed. The same
   formulas, applied to fixture 5A, reproduce every recorded length, vertex
   and millisecond value of AT-GTFS-093, AT-GTFS-095 and AT-GTFS-097, which
   confirms them on that data but not on the synthetic cases. In AT-GTFS-055
   the claim that vertex elimination reduces the collinear polyline to two
   points depends on floating-point residue staying below 3 m, which it does by
   many orders of magnitude.
3. **Unverified — hash-order outcomes.** Which trip defines a pattern's
   headsign, direction and flags ([GTFS-174], [GTFS-175]), which pattern gets
   a `_variationN` ID, and which pattern is "first" in headsign disambiguation
   depend on Java `HashMap` order and were not reproduced. This section
   prescribes a deterministic order instead (note under [GTFS-145]).
4. **`parent_route_id`.** The feature does not work as written ([GTFS-092]).
   Should it be dropped, or specified properly?
5. **Un-stored imports land in revision 0.** Is the behaviour in the Quirk
   under [GTFS-076] relied on by any deployment script, or may the Go
   implementation use `activeConfigRev + 1`?
6. **`-configRev` on the command line.** The option is read but not
    registered ([GTFS-002]). Should the Go program expose it?
7. **Carried-over travel times keep old revision numbers** ([GTFS-268]).
    Should the Go implementation copy them into the new revision? Section
    `09-travel-times-and-prediction-accuracy.md` and any query that filters by
    `travelTimesRev` are affected by the answer.
8. **Unscheduled blocks** ([GTFS-208]) look unfinished. Is any agency using
    `unscheduled_block_suffix`?
9. **`remove` leaves trips without a route** ([GTFS-095]). Intended?
10. **Exact-times frequencies add the template's own start time**
    ([GTFS-160]). Is the relative-time convention the only one that must be
    supported?
11. **End of calendar validity** is computed as `end_date` midnight plus 24
    hours ([GTFS-109]), which is off by one hour on days when daylight-saving
    time changes. Harmless in practice; a Go implementation may use the start
    of the next calendar day.
12. **`feed_info.txt`** is ignored ([GTFS-020]). The feed version and validity
    dates it carries might be worth storing with the configuration revision.

