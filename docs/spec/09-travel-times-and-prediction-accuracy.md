# 09 — Travel times and prediction accuracy

> **Tie-breaker.** Where this section and the Java code disagree, the Java code
> decides, except where the section states a departure on purpose. See
> [00-conventions.md](00-conventions.md#the-tie-breaker-the-java-decides).

## 1. Scope

This section specifies four things that all work from *recorded history* rather
than from the live vehicle feed:

1. **`UpdateTravelTimes`** — the offline batch program that reads historical
   Matches and ArrivalDepartures, derives per-trip travel times and stop times
   from them, and writes them as a new travel-times revision.
2. **`ScheduleGenerator`** — the offline batch program that reads historical
   ArrivalDepartures and writes revised GTFS `stop_times` files.
3. **The statistics helpers** both programs use (integer mean, outlier-filtered
   mean, biased mean, sample standard deviation).
4. **The prediction accuracy modules** — optional Core modules that sample
   predictions, remember them, and compare each one with the arrival or
   departure that later actually happens, writing one `PredictionAccuracy` row
   per sampled prediction. Variants sample an external GTFS-realtime
   TripUpdates feed or a NextBus XML feed instead of, or as well as,
   TransitClock's own predictions.

Derived from (paths relative to `transitclock/src/main/java/org/transitclock/`):

| Path | Content |
|---|---|
| `applications/UpdateTravelTimes.java` | Batch entry point, assignment of travel times to trips, revision bump |
| `core/travelTimes/DataFetcher.java` | Reading and grouping history |
| `core/travelTimes/TravelTimesProcessor.java` | Deriving and aggregating travel and stop times |
| `core/travelTimes/TravelTimeInfo.java`, `TravelTimeInfoWithHowSet.java`, `TravelTimeInfoMap.java` | Per trip/stop-path results and the "borrow from another trip" lookup |
| `applications/ScheduleGenerator.java` | Batch entry point and command line |
| `statistics/ScheduleDataProcessor.java`, `statistics/ScheduleStatistics.java` | Schedule generation algorithm |
| `statistics/Statistics.java` | Statistics helpers |
| `gtfs/gtfsStructs/GtfsExtendedStopTime.java`, `gtfs/writers/GtfsStopTimesWriter.java`, `gtfs/writers/GtfsExtendedStopTimesWriter.java` | ScheduleGenerator output rows and files |
| `core/predAccuracy/PredictionAccuracyModule.java`, `PredAccuracyPrediction.java`, `PlaybackPredictionAccuracyModule.java` | Sampling and matching of internal predictions |
| `core/predAccuracy/gtfsrt/*` | GTFS-realtime variant |
| `core/predAccuracy/NextBusPredictionAccuracyModule.java` | NextBus variant |

Left to other sections:

- How travel times are *used* when predicting, and all prediction generators:
  `08-prediction-generation.md`.
- The schedule-based travel times created at GTFS import, and the carry-over of
  travel times from one configuration revision to the next:
  `04-gtfs-import.md`.
- The fields, column types and equality rules of `TravelTimesForTrip`,
  `TravelTimesForStopPath`, `PredictionAccuracy`, `ArrivalDeparture`, `Match`,
  `ActiveRevisions` and `Trip`: `01-domain-model-and-schema.md`.
- When Match and ArrivalDeparture rows are created: `06-matching.md` and
  `07-arrivals-departures-headways-holding.md`.
- Reports that read `PredictionAccuracy` rows, including the bucketing of
  predictions by prediction length: `13-web-ui-and-reports.md`.
- Date and time-of-day parsing and formatting helpers: `03-utilities.md`.
- How optional modules are started, the Core system clock (which is the time of
  the last AVL report in playback mode), and the asynchronous database writer:
  `02-configuration-and-runtime.md`.

## 2. Concepts

**Stop path.** The piece of a trip pattern that leads *to* a stop. Stop path
index 0 leads to the first stop of the trip. Travel times for stop path *i*
describe the travel from stop *i−1* to stop *i*; the stop time for stop path
*i* describes the wait at stop *i*.

**Travel time segment.** A stop path is divided into equal-length pieces, none
longer than a configured maximum. A travel time is stored per piece. The
boundaries between pieces are called *vertices* here.

**Stop time.** For every stop path except index 0: the dwell, in milliseconds,
between arriving at and departing from the stop. For stop path index 0 the
value has a different meaning: how long after the *scheduled* departure time
the vehicle usually leaves the first stop of the trip.

**Sample.** One observation from one vehicle running one trip on one day: a
list of segment travel times for a stop path, or one stop time.

**Vehicle-trip group.** All history rows that share a service ID, a day, a trip
ID and a vehicle ID. History is processed one group at a time.

**Travel-times revision (`travelTimesRev`).** An integer that labels one
complete set of travel times. `ActiveRevisions.travelTimesRev` names the
current one. Every `UpdateTravelTimes` run that finds data creates the next
one.

**HowSet.** A label stored on every `TravelTimesForStopPath` row saying where
its numbers came from. The values, from weakest to strongest, are `SPEED`
(default speed, no schedule), `SCHED` (interpolated from the schedule), `SERVC`
(history of a trip with a different service ID), `TRIP` (history of another
trip with the same service ID) and `AVL` (history of the trip itself). GTFS
import assigns `SCHED` (GTFS-270) and this section assigns the last three;
nothing in the Java assigns `SPEED`.

**Pending prediction.** A sampled prediction held in memory by a prediction
accuracy module until the predicted event happens or the prediction goes
stale.

**Prediction accuracy.** Actual event time minus predicted event time, in
milliseconds. Positive means the vehicle arrived or departed *later* than
predicted.

**Prediction length.** Predicted event time minus the time the prediction was
sampled.

## 3. Requirements

### 3.1 `UpdateTravelTimes`: invocation and run lifecycle

**[TT-001]** (Extended) `UpdateTravelTimes` MUST be a stand-alone batch program
that takes one or two positional arguments: a start date and an optional end
date. When the end date is omitted it equals the start date. There are no
options and no help text. The agency is taken from `transitclock.core.agencyId`
and the configuration files from `transitclock.configFiles` (see
`02-configuration-and-runtime.md`). Running with no arguments is an error.
*Source: `applications/UpdateTravelTimes.java` `main()`.*

**[TT-002]** (Extended) Each date argument MUST be parsed with the general date
parser described in `03-utilities.md` ("Date parsing"): first the locale's
short date format (`M/d/yy` in a US locale), then `MM-dd-yy`, which also
accepts a four-digit year, so `06-20-2016` is valid. If either date cannot be
parsed the program MUST print the error and exit with status −1 without
changing the database. The parser is lenient, so a date in another order is
not always an error: `2016-06-20` is read as 6 December 2187
(`03-utilities.md` UTIL-076, Quirk), for which there is no history.
*Source: `applications/UpdateTravelTimes.java` `main()`; `utils/Time.java` `parseDate()`.*

**[TT-003]** (Extended) Before the dates are parsed the program MUST read the
active `configRev` from `ActiveRevisions`, take the time zone of the first
`Agency` row of that `configRev`, and make it the process time zone. The
processing window is then `beginTime` = local midnight at the start of the
start date and `endTime` = local midnight at the start of the end date plus
exactly 86 400 000 ms.
*Source: `applications/UpdateTravelTimes.java` `main()`.*

> **Quirk.** `endTime` is the parsed end date plus a fixed 24 hours, not the
> next local midnight. On a day with a daylight-saving change the window is
> an hour short or an hour long. A reimplementation may use the next local
> midnight instead.

**[TT-004]** (Extended) A run MUST perform these steps in order, with every
database write in one transaction:

1. Read history for the window and derive samples (3.2–3.4).
2. If no Match rows were found, stop: see TT-005.
3. Read every `Trip` of the active `configRev`.
4. Aggregate the samples per trip and stop path (3.5).
5. Build new travel times for every trip (3.6) and bump the revision (3.7).
6. Flush and commit.

If any step fails the transaction MUST be rolled back, so that neither the new
rows nor the revision bump is visible, and the program MUST end with an error.
After a successful commit the program exits with status 0.
*Source: `applications/UpdateTravelTimes.java` `manageSessionAndProcessTravelTimes()`, `processTravelTimes()`.*

**[TT-005]** (Extended) When the window contains no Match row with
`atStop = false`, the run MUST NOT read ArrivalDepartures, MUST NOT create any
row and MUST NOT change `ActiveRevisions`. It still commits the (empty)
transaction and exits with status 0. Internally the "new revision" is reported
as −1.
*Source: `core/travelTimes/DataFetcher.java` `readData()`; `core/travelTimes/TravelTimesProcessor.java` `readAndProcessHistoricData()`; `applications/UpdateTravelTimes.java` `processTravelTimes()`.*

**[TT-006]** (Extended) The program MAY publish these monitoring metrics (the
Java system sends them to its CloudWatch service, see
`14-operations-and-tooling.md`); each is a single scalar:

| Metric | Value |
|---|---|
| `TravelTimeTotal` | Number of distinct (trip, stop path index, stop) keys that had samples; 0 when there were no matches |
| `TravelTimeMatched` | Keys that passed the checks of TT-060 |
| `TravelTimeInvalid` | Keys that failed the checks of TT-060 |
| `TravelTimeUnmatched` | Keys without any stop-time sample whose stop path is the *last* of the trip |
| `PredictionLatestTravelTimeRev` | The new `travelTimesRev` (−1 when there were no matches) |
| `PredictionTravelTimesForTripsCount` | `count(*)` of `TravelTimesForTrips` rows with the new `travelTimesRev`, or −1 if the count failed |

*Source: `core/travelTimes/TravelTimesProcessor.java` `reportStatus()`, `updateMetrics()`, `createTravelTimesFromMaps()`.*

### 3.2 Reading and grouping history

**[TT-010]** (Extended) The run MUST read every `Match` row whose `avlTime` is
in the window and whose `atStop` flag is false, in ascending `avlTime` order.
Matches made while a vehicle was at a stop are excluded because stop behaviour
comes from ArrivalDepartures.
*Source: `core/travelTimes/DataFetcher.java` `readMatches()`.*

**[TT-011]** (Extended) The run MUST read every `ArrivalDeparture` row whose
`time` is in the window, arrivals and departures alike, in ascending `time`
order.
*Source: `core/travelTimes/DataFetcher.java` `readArrivalsDepartures()`.*

> **Quirk.** The Java queries use SQL `BETWEEN`, which is inclusive at both
> ends, so a row whose time equals `endTime` exactly is included, while the
> row counts logged before reading use `time >= begin AND time < end`. With
> `transitclock.updates.pageDbReads = false` (TT-012) every 24-hour slice is
> read with its own `BETWEEN`, so a row whose time falls exactly on the
> boundary between two slices that are both read is returned twice and
> appears twice in its vehicle-trip group. The same applies to the Matches of
> TT-010. A reimplementation should use the half-open interval
> `begin <= time < end` for the window and for every slice, which reads each
> row once.

**[TT-012]** (Extended) `transitclock.updates.pageDbReads` and
`transitclock.updates.pageSize` control how the rows are fetched, not which
rows are fetched. With `pageDbReads = true` (default) rows are fetched in
offset/limit pages of `pageSize` rows until a page comes back short. With
`pageDbReads = false` rows are fetched one 24-hour slice of the window at a
time. In both modes the overall order within a vehicle-trip group MUST be
ascending time.
*Source: `core/travelTimes/DataFetcher.java` `readMatches()`, `readArrivalsDepartures()`.*

> **Quirk (likely bug).** With `pageDbReads = false` the Java loop stops before
> reading the last 24-hour slice whenever the window is two days or longer: a
> three-day window reads only the first two days. A one-day window is read
> correctly. A reimplementation should read the whole window.

**[TT-013]** (Extended) History MUST be grouped into vehicle-trip groups keyed
by the tuple (service ID, day of year, trip ID, vehicle ID) taken from each
row. The day of year is the calendar day-of-year (1–366) in the agency time
zone of the row's time minus three hours, so that events before 03:00 belong
to the previous day's trip. Matches and ArrivalDepartures use the same key
function. Within a group, rows keep the order in which they were read.
*Source: `core/travelTimes/DataFetcher.java` `dayOfYear()`, `getKey()`, `addArrivalDepartureToMap()`, `addMatchToMap()`.*

> **Quirk.** The key holds no year, so a window longer than a year merges the
> same calendar day of different years into one group. A trip that is still
> running at 03:00 is split into two groups. Neither needs to be copied.

### 3.3 Deriving samples from one vehicle-trip group

Samples are collected in two tables. Both are keyed by the tuple
(trip ID, stop path index, stop ID), called the *sample key* below:

- **stop-time samples**: sample key → list of integers (ms);
- **travel-time samples**: sample key → list of lists of integers (ms), one
  inner list per sample, one element per travel time segment.

The stop ID is part of the key so that history recorded against an older stop
sequence of the trip can be recognised and discarded later (TT-060).

**[TT-020]** (Extended) For each vehicle-trip group, with its ArrivalDepartures
in read order as `L[0..n-1]`, the run MUST do the following for each
`i` from 0 to `n−2` (the last element is never taken as `a`):

1. Let `a = L[i]`.
2. If `a.stopPathIndex == 0`:
   - if `a` is an arrival, continue with the next `i` (the arrival at the
     first stop of a trip is never used);
   - otherwise take a first-stop sample from `a` (TT-021).
3. Let `b = L[i+1]` and process the pair (`a`, `b`) (TT-023 to TT-026).

*Source: `core/travelTimes/TravelTimesProcessor.java` `aggregateTripDataIntoMaps()`.*

**[TT-021]** (Extended) First-stop sample, for a departure `a` at stop path
index 0:

1. `late = a.time − a.scheduledTime`, in ms.
2. If `|late| > 600 000` (10 minutes, constant
   `MAX_SCHED_ADH_FOR_FIRST_STOP_TIME`), take no sample.
3. If `transitclock.travelTimes.resetEarlyTerminalDepartures` is true and
   `late < 0`, set `late = 0`.
4. Append `late` to the stop-time samples under key
   (`a.tripId`, 0, `a.stopId`).

*Source: `core/travelTimes/TravelTimesProcessor.java` `processFirstStopOfTrip()`.*

> **Quirk.** With `resetEarlyTerminalDepartures = false` negative values are
> stored as samples, and they flow into the mean. With the default (true) the
> samples are never negative.

> **Quirk (likely bug).** A departure at stop path index 0 that has no
> scheduled time causes a null dereference here (and in TT-041), which aborts
> and rolls back the whole run. A reimplementation should skip such a
> departure instead.

**[TT-023]** (Extended) Schedule-adherence gate for a pair (`a`, `b`). Take the
schedule adherence of `a` if `a` has a scheduled time, otherwise that of `b`
if `b` has one; schedule adherence is `scheduledTime − time` in ms (positive =
early). If a value was obtained and it is greater than 1 800 000 or less than
−1 800 000 (30 minutes, constant `MAX_SCHED_ADH_SECS`), the pair MUST be
ignored. Exactly 30 minutes passes. A pair in which neither row has a
scheduled time is not gated.
*Source: `core/travelTimes/TravelTimesProcessor.java` `processDataBetweenTwoArrivalDepartures()`; `core/TemporalDifference.java` `isWithinBounds(int,int)`.*

**[TT-024]** (Extended) Dwell sample. If `a.stopPathIndex == b.stopPathIndex`
and `a` is an arrival and `b` is a departure, then
`dwell = b.time − a.time` (ms). If `dwell >= 0` it MUST be appended to the
stop-time samples under key (`b.tripId`, `b.stopPathIndex`, `b.stopId`); a
negative dwell is logged and dropped. Nothing else is done with this pair.
*Source: `core/travelTimes/TravelTimesProcessor.java` `processDataBetweenTwoArrivalDepartures()`.*

**[TT-025]** (Extended) Travel sample. Otherwise, if `a` is a departure and `b`
is an arrival and `a.stopPathIndex − b.stopPathIndex != 1`, the segment travel
times for the pair MUST be computed as in 3.4. If the computation yields no
result, or any element of the result is negative, the pair is dropped (and
logged). Otherwise the list is appended to the travel-time samples under key
(`b.tripId`, `b.stopPathIndex`, `b.stopId`).
*Source: `core/travelTimes/TravelTimesProcessor.java` `processDataBetweenTwoArrivalDepartures()`.*

> **Quirk (likely bug).** The comment in the code says "departure from one
> stop to the arrival at the very next stop", which would be
> `b.stopPathIndex − a.stopPathIndex == 1`. The condition actually written
> only rejects the case where the arrival is exactly one stop *before* the
> departure. So a departure at stop 2 followed by an arrival at stop 5 (the
> arrivals at 3 and 4 were never recorded) produces a sample for stop path 5
> whose time spans three stop paths, and a departure at stop 3 followed by an
> arrival at stop 3 produces a sample for stop path 3. Such samples are
> usually, but not always, removed later by the outlier filter. A
> reimplementation should require `b.stopPathIndex == a.stopPathIndex + 1`.

**[TT-026]** (Extended) Every other pair (arrival then arrival, departure then
departure, arrival then departure at different stops) yields nothing.
*Source: `core/travelTimes/TravelTimesProcessor.java` `processDataBetweenTwoArrivalDepartures()`.*

**[TT-027]** (Extended) The batch applies no minimum number of samples (one
sample is enough to replace a schedule-based value), no upper limit on a dwell
sample, and no special handling of layover or wait stops other than the
first-stop rule of TT-021 and TT-062. A reimplementation MUST NOT add such
rules if it is to reproduce the Java results.
*Source: `core/travelTimes/TravelTimesProcessor.java` (whole file).*

### 3.4 Travel times within one stop path

Inputs: a departure `a`, an arrival `b`, and the Matches of `b`'s vehicle-trip
group. `b.stopPathLength` is the length in metres of the stop path leading to
`b`'s stop, as recorded in the ArrivalDeparture row when it was created.
`maxLen` is `transitclock.traveltimes.maxTravelTimeSegmentLength`.

**[TT-040]** (Extended) The number of travel time segments of a stop path of
length `L` is `n(L) = trunc(L / maxLen + 1.0)` and the segment length is
`L / n(L)`. So `n` is 1 for `L < maxLen` and 2 for `L == maxLen`. Both are
computed in 64-bit floating point: the quotient `L / maxLen` first, then the
addition of 1.0, then truncation to a 32-bit integer; the segment length is
one division of `L` by that integer.

Two different lengths are used as `L`. When a sample is derived (TT-042 to
TT-045), `L` is `b.stopPathLength`, the length stored with the arrival: a
32-bit float, widened to 64 bits (600.0 stays 600.0; a stop path of
5554.1735019… m was stored as 5554.173340…). When samples are aggregated
(TT-061, TT-063), `L` is the current length of the trip's stop path, a
64-bit float. The two agree on `n` except when the length is within the
32-bit rounding error (about 0.0002 m at 5 km) of a multiple of `maxLen`, in
which case the sample has the wrong number of elements and is dropped by
TT-061.
*Source: `core/travelTimes/TravelTimesProcessor.java` `getNumTravelTimeSegments()`, `getTravelTimeSegmentLength()`; `db/structs/ArrivalDeparture.java` field `stopPathLength`.*

**[TT-041]** (Extended) The departure time `dep` used for the sample is
`a.time`, except that when
`transitclock.travelTimes.resetEarlyTerminalDepartures` is true,
`a.stopPathIndex == 0` and `a.time < a.scheduledTime`, it is
`a.scheduledTime`. (A vehicle recorded as leaving the first stop early is
assumed to have left on time.)
*Source: `core/travelTimes/TravelTimesProcessor.java` `determineTravelTimesForStopPath()`.*

**[TT-042]** (Extended) Single-segment stop path. If
`b.stopPathLength < maxLen` the result MUST be the one-element list
`[b.time − dep]` (ms). Matches are not consulted and the speed limits of
TT-045 are not applied.
*Source: `core/travelTimes/TravelTimesProcessor.java` `determineTravelTimesForStopPath()`.*

**Quirk** — here and in TT-024 Java narrows the difference to a signed 32-bit
integer. It wraps only for differences of about 24.8 days or more, which arise
when one group holds events of the same day of the year from two years (TT-013):
365 days, 31 536 000 000 ms, becomes 1 471 228 928 ms. A reimplementation SHOULD
drop such a pair instead.

**[TT-043]** (Extended) Multi-segment stop path: match points. Build the list
of (time, distance along stop path) points:

1. (`a.time`, 0) — the *unadjusted* departure time, even when TT-041 replaced
   `dep`;
2. for each Match of the group identified by `b`'s own key (TT-013), in read
   order: skip Matches whose `stopPathIndex` is less than `b.stopPathIndex`,
   include those whose `stopPathIndex` equals it as
   (`match.avlTime`, `match.distanceAlongStopPath`), and stop scanning at the
   first Match whose `stopPathIndex` is greater;
3. (`b.time`, `b.stopPathLength`).

Matches are not restricted to the interval between `a.time` and `b.time`.
*Source: `core/travelTimes/TravelTimesProcessor.java` `getMatchPoints()`, `getMatchesForStopPath()`.*

**[TT-044]** (Extended) Multi-segment stop path: vertex times. With
`segLen = b.stopPathLength / n(b.stopPathLength)`:

```
vertexTimes = [dep]
for each consecutive pair (p1, p2) of match points:
    if p2.time < p1.time:
        return NO RESULT                       # history is garbled
    seg1 = trunc(p1.distance / segLen)
    seg2 = trunc((p2.distance - 0.0000001) / segLen)
    if seg1 != seg2:
        speed    = (p2.distance - p1.distance) / (p2.time - p1.time)   # m per ms
        crossing = p1.time + trunc(((seg1 + 1) * segLen - p1.distance) / speed)
        append crossing to vertexTimes
        for seg = seg1 + 1 while seg < seg2:
            crossing = trunc(crossing + segLen / speed)
            append crossing to vertexTimes
append b.time to vertexTimes
```

`trunc` truncates toward zero (NaN gives 0). Vertex times are 64-bit integer
epoch milliseconds. The vehicle is assumed to move at constant speed between
two consecutive match points.

The numeric types decide the last millisecond, so they are part of the
requirement:

- The distance of a match point is a **32-bit float**: 0.0 for the departure,
  the stored `distanceAlongStopPath` of a Match, and `b.stopPathLength` for
  the arrival. `segLen` is a 64-bit float (TT-040).
- `seg1`: `p1.distance` widened to 64 bits, divided by `segLen`, truncated to
  a 32-bit integer. `seg2`: `p2.distance` widened, 0.0000001 subtracted in 64
  bits, divided by `segLen`, truncated.
- `speed`: the difference `p2.distance − p1.distance` is computed in 32-bit
  float; the time difference, a 64-bit integer, is converted to the nearest
  32-bit float; the division is a **32-bit float division**; and only its
  result is widened to 64 bits. (For 300 m in 37 500 ms the result is
  0.00800000037997961, not 0.008.)
- First crossing: `(seg1 + 1) × segLen` in 64 bits, minus `p1.distance`
  widened, divided by `speed` in 64 bits, truncated to a 64-bit integer, then
  added to `p1.time`.
- Each later crossing: the previous crossing time (an integer) is converted
  to 64-bit float, `segLen / speed` is added, and the sum is truncated back to
  a 64-bit integer. The truncation happens after every step, so fractions of
  a millisecond are lost at each vertex and do not carry over.

When the two points have the same time `speed` is infinite (or NaN when the
distances are also equal as 32-bit floats) and every crossing time equals
`p1.time`; no error is raised. A reimplementation that wants the same stored
travel times as Java MUST use these types; one that computes `speed` in 64
bits gets crossing times that differ from Java's by 1 or 2 ms in a large
share of cases (AT-TT-030), which is harmless for predictions but shows up
when outputs are compared.
*Source: `core/travelTimes/TravelTimesProcessor.java` `determineTravelTimesForStopPath()`, inner class `MatchPoint`; `db/structs/Match.java` field `distanceAlongStopPath`; `db/structs/ArrivalDeparture.java` field `stopPathLength`.*

> **Quirk.** A Match lying exactly on a vertex is assigned to the segment
> *before* the vertex when it is `p2` and to the segment *after* it when it is
> `p1`, so that vertex gets no crossing time and the result has one element
> too few. Likewise Matches that go backwards in distance, or lie beyond the
> end of the stop path, give a result with the wrong number of elements. All
> such samples are dropped later by TT-061 because their length does not match
> the expected number of segments.
>
> One case is worse. Two consecutive match points at the *same* distance that
> lies exactly on a vertex (a vehicle reported twice while standing there)
> have `seg1 = seg2 + 1`, a distance difference of 0 and, when their times
> differ, a `speed` of 0. The first-crossing quotient is then +infinity, which
> Java converts to the largest 64-bit integer, and adding it to `p1.time`
> wraps around to a large negative vertex time. The result can still have the
> expected number of elements, and the values can look plausible (the wrap
> cancels when differences are narrowed to 32 bits), so such a sample is not
> caught by the checks of TT-025 and TT-061. A reimplementation
> SHOULD drop a sample in which any pair of match points has `seg2 < seg1`.

**[TT-045]** (Extended) Multi-segment stop path: segment times and speed
limits. For each consecutive pair (`v1`, `v2`) of vertex times:

1. `t = v2 − v1`, a 64-bit difference narrowed to a 32-bit integer (ms);
2. `speed = (segLen × 1000) / t` in m/s, computed in 64-bit floating point,
   the multiplication first (so `t = 0` gives +infinity, or NaN when `segLen`
   is 0);
3. if `speed < transitclock.traveltimes.minSegmentSpeedMps`, set
   `t = trunc((segLen × 1000) / minSegmentSpeedMps)`;
4. if `speed > transitclock.traveltimes.maxSegmentSpeedMps` (using the speed
   from step 2, not a recomputed one), set
   `t = trunc((segLen × 1000) / maxSegmentSpeedMps)`;
5. append `t` to the result.

`trunc` here converts a 64-bit float to a 32-bit integer: toward zero, NaN to
0, and saturating at 2 147 483 647 and −2 147 483 648. Both speed parameters
are 64-bit floats. A NaN speed fails both comparisons and leaves `t` unchanged.

*Source: `core/travelTimes/TravelTimesProcessor.java` `determineTravelTimesForStopPath()`.*

> **Quirk (likely bug).** A negative `t` gives a negative speed, which is below
> the default minimum of 0.0, so step 3 divides by zero and Java converts the
> resulting infinity to 2 147 483 647 ms. The negative-value check of TT-025
> then does not catch the sample. Negative segment times arise when TT-041
> moved `dep` later than the first vertex crossing, or when Matches go
> backwards in distance. A reimplementation should drop a sample that has a
> negative segment time before applying the speed limits; copying the
> 2 147 483 647 value is not required.

### 3.5 Aggregating samples per trip and stop path

**[TT-060]** (Extended) After all groups are processed, each sample key that
appears in either table MUST be checked against the trips of the active
`configRev`, and skipped (with an error logged) when:

- no trip with that trip ID exists, or
- the key's stop path index is not less than the trip's number of stop paths,
  or
- the stop ID of the trip's stop path at that index differs from the key's
  stop ID.

*Source: `core/travelTimes/TravelTimesProcessor.java` `createTravelTimesFromMaps()`.*

> **Quirk (Java defect; do not copy).** Writing the error of either of the last two
> cases turns the trip into text, which constructs a whole Core object and a second
> connection pool. With schema mode `update` on PostgreSQL (the sample
> configuration) the second pool's schema change waits for the job's own open
> transaction, and `UpdateTravelTimes` hangs for ever (observed). Both fallback
> messages of TT-072 do the same. A first departure that is on time gives stop
> path 0 a stop time but no travel times (TT-072), so an ordinary run hangs
> with that configuration; with schema mode `validate` the same run completes
> (both observed). Logging MUST have no side effect.

**[TT-061]** (Extended) Averaged travel times for a key. Let `n` be `n(L)` of
TT-040 for the *current* length `L` of the trip's stop path. Only samples
whose list has exactly `n` elements are used. If there is at least one, the
averaged travel time of segment `j` is
`filteredMean(values of element j over the used samples, transitclock.traveltimes.fractionLimitForTravelTimes)`
(TT-103); each segment is filtered independently. If there is none, or the key
has no travel-time samples at all, the averaged travel times are the empty
list.
*Source: `core/travelTimes/TravelTimesProcessor.java` `bySegment()`, `createTravelTimesFromMaps()`.*

**[TT-062]** (Extended) Averaged stop time for a key, from its stop-time
samples `S`:

- no samples: −1 (constant `STOP_TIME_NOT_VALID`);
- stop path index 0:
  `max(0, biasedFilteredMean(S, transitclock.traveltimes.fractionLimitForStopTimes, 1.5) − 10 000)`
  (TT-104; constants `STD_DEV_BIAS_FOR_FIRST_STOP` = 1.5 and
  `STOP_TIME_BIAS_FOR_FIRST_STOP` = 10 000 ms);
- any other index:
  `filteredMean(S, transitclock.traveltimes.fractionLimitForStopTimes)`.

The first-stop rule deliberately under-estimates how late vehicles leave, so
that departure predictions err on the early side.
*Source: `core/travelTimes/TravelTimesProcessor.java` `createTravelTimesFromMaps()`.*

**[TT-063]** (Extended) Each surviving key yields one *travel time info*
record: (trip, stop path index, averaged stop time, averaged travel times,
segment length), where the segment length is `L / n(L)` for the current stop
path length `L`. The record is filed under (trip pattern ID of the trip, stop
path index); several trips of one pattern therefore share a list.
*Source: `core/travelTimes/TravelTimesProcessor.java` `createTravelTimesFromMaps()`; `core/travelTimes/TravelTimeInfoMap.java` `add()`.*

**[TT-064]** (Extended) In a travel time info record the travel times are
*valid* when the list is non-empty and no element is negative; the stop time
is *valid* when it is not negative.
*Source: `core/travelTimes/TravelTimeInfo.java` `areTravelTimesValid()`, `isStopTimeValid()`.*

### 3.6 Choosing travel times for every trip

**[TT-070]** (Extended) For every trip `T` of the active `configRev` and every
stop path index `i` of `T`, the best travel time info record MUST be chosen
from the list filed under (`T`'s trip pattern ID, `i`):

1. If there is no such list, there is no record (TT-073 applies).
2. Among records whose trip has the same service ID as `T`, choose the one
   with the smallest `timeDiff(record.trip.startTime, T.startTime)` (TT-071).
   A later record replaces the current choice only if its difference is
   strictly smaller. If the chosen difference is 0 the HowSet is `AVL`;
   otherwise it is `TRIP`.
3. If step 2 found nothing, choose among all records in the list, again by
   strictly smallest difference; the HowSet is `SERVC`, even when the
   difference is 0.

*Source: `core/travelTimes/TravelTimeInfoMap.java` `getBestMatch()`.*

> **Quirk.** `AVL` means "a trip with the same pattern, service ID and start
> time", which is normally the trip itself but need not be. When two records
> are equally close the first one in the list wins, and the list order follows
> the iteration order of a Java hash set, so the winner is not defined. There
> is no limit on how far apart in time the donor trip may be: a trip at 05:00
> may borrow from a trip at 17:00 if that is the only one with history.

**[TT-071]** (Extended) `timeDiff(t1, t2)`, for two times of day in seconds:
`d = |t1 − t2|`; the result is `86 400 − d` if `d > 43 200`, otherwise `d`.
*Source: `utils/Time.java` `getTimeDifference()`.*

> **Quirk.** For start times more than 24 hours apart (possible when one of
> them is past 24:00:00) the result is negative, which beats every other
> candidate and is labelled `TRIP` (or `SERVC` when it is chosen by step 3 of
> TT-070).

**[TT-072]** (Extended) When a record was chosen, the new
`TravelTimesForStopPath` for (`T`, `i`) MUST be built field by field:

| Field | Value |
|---|---|
| `configRev` | `T.configRev` |
| `travelTimesRev` | the new revision (TT-080) |
| `stopPathId` | ID of `T`'s stop path `i` |
| `travelTimeSegmentLength` | the record's segment length (stored as a 32-bit float) |
| `travelTimesMsec` | the record's travel times if valid; otherwise the travel times of `T`'s *current* `TravelTimesForStopPath` for index `i` |
| `stopTimeMsec` | the record's stop time if valid; otherwise the stop time of `T`'s current `TravelTimesForStopPath` for index `i` |
| `daysOfWeekOverride` | −1 |
| `howSet` | the HowSet chosen in TT-070 |

Each fallback to a current value is logged as an error (in Java that message
can hang the job: Quirk under TT-060).
*Source: `applications/UpdateTravelTimes.java` `setTravelTimesForAllTrips()`.*

> **Quirk.** The record chosen in TT-070 is not required to have valid travel
> times or a valid stop time. A record with only a stop time (the normal case
> for stop path index 0, and for any stop path where only the dwell was
> observed) is still the "best" one, its HowSet is stored, and the missing
> part is filled from the trip's current row rather than from another trip
> that does have it. A row labelled `AVL` can therefore carry schedule-based
> travel times.

> **Quirk (likely bug).** In the fallback case the row combines the *new*
> segment length with the *old* travel time list. The old list was cut with
> the segment-length limit in force when it was made — the GTFS import default
> is 200 m (see `04-gtfs-import.md`) while the default here is 250 m — so the
> list can have a different number of elements than the segment length
> implies (a 220 m stop path: two old elements, new segment length 220 m).
> The live predictor is not affected, because it derives the segment length
> from the stop path length and the number of list elements rather than from
> the stored field (see `08-prediction-generation.md`), but anything that
> trusts the stored `travelTimeSegmentLength` is. A reimplementation should
> keep the old segment length together with the old list.

**[TT-073]** (Extended) When no record was chosen, the new row MUST be a copy
of `T`'s current `TravelTimesForStopPath` for index `i` with only
`travelTimesRev` changed to the new revision. Its `howSet` is carried over
unchanged, whatever it was.
*Source: `applications/UpdateTravelTimes.java` `setTravelTimesForAllTrips()`; `db/structs/TravelTimesForStopPath.java` `clone(int)`.*

**[TT-074]** (Extended) The resulting order of preference per stop path is
therefore: history of the same trip (`AVL`) → history of the same-service trip
of the same pattern closest in start time (`TRIP`) → history of the
closest trip of the same pattern with any service ID (`SERVC`) → the trip's
existing values (`SCHED`, `SPEED`, or whatever an earlier run stored). Borrowing
never crosses trip patterns or stop path indexes.
*Source: `core/travelTimes/TravelTimeInfoMap.java` `getBestMatch()`; `applications/UpdateTravelTimes.java` `setTravelTimesForAllTrips()`.*

### 3.7 Writing the new revision

**[TT-080]** (Extended) The new revision number MUST be
`ActiveRevisions.travelTimesRev + 1`, and `ActiveRevisions.travelTimesRev`
MUST be set to it in the same transaction as the new rows. `configRev` is not
changed. New `TravelTimesForTrips` rows, and stop-path rows built by TT-072,
carry the trip's `configRev`. A stop-path row copied by TT-073 keeps, in Java,
the `configRev` of the row it was copied from, which is older than the trip's
when a GTFS import carried the travel times over (`04-gtfs-import.md`,
GTFS-268; observed). A reimplementation SHOULD use the trip's.
*Source: `applications/UpdateTravelTimes.java` `setTravelTimesForAllTrips()`.*

**[TT-081]** (Extended) For every trip of the active `configRev` a
`TravelTimesForTrip` MUST be assembled with `configRev` = the trip's,
`travelTimesRev` = the new revision, `tripPatternId` = the trip's pattern ID,
`tripCreatedForId` = the trip's ID, and one `TravelTimesForStopPath` per stop
path in stop path order (TT-072, TT-073).
*Source: `applications/UpdateTravelTimes.java` `setTravelTimesForAllTrips()`.*

> **Quirk.** Trips are held in a map keyed by trip ID. Where several `Trip`
> rows share a trip ID (frequency-based trips with exact times, see
> `04-gtfs-import.md`), only one of them is updated; the others keep pointing
> at travel times of the previous revision.

**[TT-082]** (Extended) `TravelTimesForStopPath` rows MUST be shared: if a row
equal in every field (`configRev`, `travelTimesRev`, `stopPathId`,
`travelTimeSegmentLength`, `travelTimesMsec`, `stopTimeMsec`,
`daysOfWeekOverride`, `howSet`) was already built during this run, that row is
referenced instead of creating another. Rows of earlier revisions are never
reused, because `travelTimesRev` is part of the comparison.
*Source: `applications/UpdateTravelTimes.java` `setTravelTimesForAllTrips()`; `db/structs/TravelTimesForStopPath.java` `equals()`.*

**[TT-083]** (Extended) `TravelTimesForTrip` rows MUST be shared likewise: two
are equal when `configRev`, `travelTimesRev`, `tripPatternId` and the whole
ordered list of stop path rows are equal. `tripCreatedForId` is not compared,
so the shared row names whichever of the trips was processed first.
*Source: `applications/UpdateTravelTimes.java` `setTravelTimesForAllTrips()`; `db/structs/TravelTimesForTrip.java` `equals()`.*

**[TT-084]** (Extended) Each trip's reference to its travel times
(`Trip.travelTimes`) MUST be updated to the new `TravelTimesForTrip`, and the
new `TravelTimesForTrips` rows, the new `TravelTimesForStopPaths` rows, the
rows joining them, the updated `Trips` rows and the updated `ActiveRevisions`
row MUST be committed together.
*Source: `applications/UpdateTravelTimes.java` `setTravelTimesForAllTrips()`, `writeNewTripDataToDb()`.*

**[TT-085]** (Extended) Rows of earlier travel-times revisions MUST be left in
place. Cleaning them up is not part of this program.
*Source: `applications/UpdateTravelTimes.java` (no delete anywhere).*

**[TT-086]** (Extended) A running Core is not told about the new revision.
Core reads each trip together with the travel times the trip references at
the moment it loads the trip, and keeps them; it reads
`ActiveRevisions.travelTimesRev` only at start-up, to check that it is valid.
To use the new travel times for all trips Core MUST be restarted. A
reimplementation MUST either do the same or provide an explicit reload; it
MUST NOT mix travel times of two revisions within one trip.
*Source: `applications/Core.java` constructor; `gtfs/DbConfig.java` `getTrip()`; absence of any reload path.*

> **Unverified.** Core loads some trips lazily (`gtfs/DbConfig.java`
> `getTrip()` reads a trip from the database the first time it is asked for).
> A trip first loaded after the batch commits would therefore come with the
> new travel times while trips loaded earlier keep the old ones, so a Core
> that is not restarted may run with a mixture of revisions across trips.
> This was inferred from the code and not observed.

### 3.8 Statistics helpers

All integer values here are 32-bit signed; "list" means an ordered list of
32-bit integers unless stated.

**[TT-100]** (Extended) `mean(list)` MUST return the only element when the list
has one element. Otherwise it MUST return the sum of the elements divided by
their count using integer division that truncates toward zero. The sum is
accumulated in a 32-bit integer and wraps on overflow. An empty list is an
error (Java throws `ArithmeticException` for the division by zero).
*Source: `statistics/Statistics.java` `mean(List<Integer>)`.*

**[TT-101]** (Extended) `mean(array of float64)` MUST return the floating-point
sum divided by the length, which is NaN for an empty array.
`mean(array of int32)` MUST return the 32-bit (wrapping) integer sum converted
to float64 and divided by the length; it too is NaN for an empty array.
*Source: `statistics/Statistics.java` `mean(double[])`, `mean(int[])`.*

**[TT-102]** (Extended) `sampleStandardDeviation(values, mean)` MUST return
`sqrt( Σ (mean − vᵢ)² / (N − 1) )` over the N float64 values — the *sample*
standard deviation, dividing by N−1. The mean is supplied by the caller and is
not recomputed or checked. With N = 1 the result is NaN when the value equals
the supplied mean (0/0) and +infinity when it does not (x/0).
*Source: `statistics/Statistics.java` `getSampleStandardDeviation()`.*

**[TT-103]** (Extended) `filteredMean(values, fractionalLimit)` MUST be computed
as:

```
m = mean(values)
loop:
    filtered = removeWorstOutlier(values, m, fractionalLimit)
    if filtered is values unchanged: return m
    values = filtered
    m = mean(values)

removeWorstOutlier(values, target, limit):
    if length(values) <= 2: return values unchanged
    worstDelta = 0; worstIndex = none
    for index, v in values, in order:
        delta    = |v − target|                       # integer
        fraction = float64(v) / float64(target)       # may be ±Inf or NaN
        if fraction > 1.0: fraction = 1.0 / fraction
        if delta > worstDelta and fraction < limit:
            worstDelta = delta; worstIndex = index
    if worstIndex is none: return values unchanged
    return values without the element at worstIndex
```

Properties that follow and MUST hold: at most one value is removed per pass,
and the mean is recomputed (with truncation) after each removal; filtering
never reduces a list below two values; with equal deltas the earliest element
is the one removed; a value equal to the target is never removed; with the
default limit 0.7 a value is an outlier candidate when it is below 70 % of the
current mean or above 1/0.7 ≈ 143 % of it; a value whose sign differs from the
mean's has a negative fraction and is always a candidate; a comparison with
NaN is false, so 0 against a mean of 0 is not a candidate.
*Source: `statistics/Statistics.java` `filteredMean()`, `filteredList()`.*

**[TT-104]** (Extended) `biasedFilteredMean(values, fractionalLimit, stdDevBias)`
MUST run the same loop as TT-103 and, when no more values are removed:

- if two or fewer values remain, return `mean(remaining)`;
- otherwise let `m` be `mean(remaining)` — the *truncated integer* mean —
  converted to float64, let `sd = sampleStandardDeviation(remaining, m)`, and
  return `floor(m − stdDevBias × sd + 0.5)` as a 32-bit integer.

The product `stdDevBias × sd` is rounded to float64 before it is subtracted
from `m` (no fused multiply-add). The final rounding is Java
`Math.round(double)`: the nearest integer, a tie going toward positive
infinity, NaN giving 0; its 64-bit result is then narrowed to 32 bits.
*Source: `statistics/Statistics.java` `biasedFilteredMean()`.*

> **Quirk.** The standard deviation is taken around the truncated integer mean
> rather than the exact mean, which slightly inflates it. Stored travel times
> depend on this, so a reimplementation that wants identical output must copy
> it.

**[TT-105]** (Extended) The conversion helpers MUST behave as follows:
`toArray(list)` returns the elements in order as an integer array and an empty
array for a null list; `toDoubleArray` converts an integer array or a list to
float64 values in order, and a null list to an empty array.
*Source: `statistics/Statistics.java` `toArray()`, `toDoubleArray()`.*

### 3.9 `ScheduleGenerator`

`ScheduleGenerator` proposes new GTFS stop times from observed arrivals and
departures. It never writes to the database and never overwrites
`stop_times.txt`.

**[TT-120]** (Extended) The program MUST accept these command-line options
(single-dash long names, in the style of Apache Commons CLI `BasicParser`):

| Option | Argument | Required | Default | Meaning |
|---|---|---|---|---|
| `-h` | none | no | | Print usage and exit |
| `-gtfsDirectoryName` | directory | yes | | Directory holding the unzipped GTFS feed; also where output is written |
| `-b` | date | yes | | First day of history to read (start of that day) |
| `-e` | date | no | the current time | Last day of history to read; the window ends 24 hours after the start of this day |
| `-f` | fraction | yes | | Desired fraction of observed times that should be earlier than the new schedule time; 0.0 to 0.5 inclusive |
| `-allowableFromMean` | integer seconds | no | 900 | Observations farther than this from the mean for their trip/stop are discarded |
| `-allowableFromOriginal` | integer seconds | no | 1800 | Observations farther than this from the original schedule time are discarded |
| `-allowableEarly` | decimal minutes | no | 1 | Earliness tolerance for the on-time summary; converted to whole seconds by truncation |
| `-allowableLate` | decimal minutes | no | 5 | Lateness tolerance for the on-time summary; converted the same way |
| `-updateFirstStopOfTrip` | none | no | off | Also revise the times of the first stop of each trip |

The agency comes from `transitclock.core.agencyId`. The database is
`transitclock.db.dbName`, else the agency ID (RUN-052 in
`02-configuration-and-runtime.md`). Dates are parsed as in TT-002.
*Source: `applications/ScheduleGenerator.java` `processCommandLineOptions()`.*

> **Quirk (Java defect; do not copy).** With `transitclock.db.dbName` unset, Java
> reads no history: it logs a connection error, writes both output files with the
> original times, and exits with status 0 (observed).

**[TT-121]** (Extended) Argument errors MUST be handled as follows. An
unparsable command line (including a missing required option), `-h`, or a
missing agency ID: print usage and exit with status 0. `-f` not a number or
outside 0.0–0.5; `-b` not a date or later than the current time; `-e` not a
date; `-allowableFromMean`, `-allowableFromOriginal`, `-allowableEarly` or
`-allowableLate` not a number: print a message to standard error and exit with
status −1. A reimplementation MUST also report an error with a non-zero status,
and write no output file, when `agency.txt` or `stop_times.txt` is missing or has
no data row, when `-f` is NaN, and when `-e` is before `-b`. (Observed in Java: the
first case ends with an uncaught error and status 1, for `stop_times.txt` after
output files with only a header were written; the other two run and exit with
status 0.)
*Source: `applications/ScheduleGenerator.java` `processCommandLineOptions()`.*

**[TT-122]** (Extended) The time zone used for every time-of-day conversion,
and for parsing `-b` and `-e`, MUST be the `agency_timezone` of the first row
of `agency.txt` in the GTFS directory, and it MUST be established before any
date is parsed.
*Source: `applications/ScheduleGenerator.java` `processCommandLineOptions()`; `gtfs/readers/GtfsAgencyReader.java` `readTimezoneString()`.*

**[TT-123]** (Extended) `stop_times.txt` MUST be read from the GTFS directory
(parsing rules: `04-gtfs-import.md`). The rows are kept in file order unless
an *order problem* is found, in which case they are sorted by `trip_id`
(ascending string comparison) and then `stop_sequence` (ascending), stably. An
order problem exists when, scanning rows from the second onward, a row belongs
to a trip already seen and either the previous row belongs to a different trip
or the row's `stop_sequence` is lower than the previous row's. The trip of the
first row does not count as seen until a later row of that trip has been
scanned (see the first Quirk). The rows are then stored in an insertion-ordered map keyed by (`trip_id`, `stop_id`).
*Source: `statistics/ScheduleDataProcessor.java` `getGtfsStopTimes()`.*

> **Quirk (likely bug).** The Java scan starts at the second row and records
> only the row it is looking at, never the first one. Two order problems
> therefore go unnoticed, and the file is not sorted: a `stop_sequence` that
> decreases between the first and second rows of the file, and a trip whose
> single row at the top of the file is followed by other trips and then by the
> rest of its own rows. A reimplementation SHOULD count the first row's trip as
> seen; the output row order then differs from Java for such files only.

> **Quirk (likely bug).** Because the key is (`trip_id`, `stop_id`), a trip
> that serves the same stop twice keeps only one row for it — the values of
> the later row at the position of the earlier one — and the output files
> have fewer rows than the input. A reimplementation should key by
> (`trip_id`, `stop_sequence`).

**[TT-124]** (Extended) `frequencies.txt` MUST be read (it is optional) and the
set of its `trip_id` values kept; trips in the set are *frequency-based*.
*Source: `statistics/ScheduleDataProcessor.java` `getFrequencyBasedTrips()`.*

**[TT-125]** (Extended) History MUST be read in two passes over the same
window, all departures first and then all arrivals. Each pass reads the
`ArrivalDeparture` rows of the wanted kind whose `time` lies in the window.
(Java reads them in successive 24-hour slices, each paged 500 000 rows at a
time, without an `ORDER BY`.) If reading fails part-way, the error is logged
and processing continues with the rows read so far.
*Source: `statistics/ScheduleDataProcessor.java` `readInArrivalsOrDeparturesFromDb()`, `process()`.*

> **Quirk.** Each slice is read with SQL `BETWEEN`, inclusive at both ends, so
> a row whose time is exactly on the boundary between two slices (a multiple
> of 24 hours after the start of the window) is read twice and counted as two
> observations in TT-126; a row exactly at the end of the window is included.
> The first slice always runs to 24 hours after the start of the window, even
> when the window is shorter (no `-e`, and `-b` less than 24 hours before the
> current time); this has no effect because no rows exist beyond the current
> time. Unlike TT-012, every slice of the window is read. A reimplementation
> should read `begin <= time < end` once.

**[TT-126]** (Extended) Each row is reduced to one integer: the wall-clock
seconds into the day (0–86 399, hours×3600 + minutes×60 + seconds) of its
`time` in the agency time zone. The integers are collected in lists keyed
first by the row's route ID and then by (trip ID, stop ID).
*Source: `statistics/ScheduleDataProcessor.java` `addArrivalDepartureToMap()`, `addArrivalDepartureToSubMap()`; `utils/Time.java` `getSecondsIntoDay()`.*

> **Quirk.** Observations after midnight on trips whose GTFS times run past
> 24:00:00 come out as small numbers (00:10:00 → 600) while the schedule says
> 87 000, so they are discarded by the "allowable from original" filter of
> TT-129. Such stops are never revised.

**[TT-127]** (Extended) For a frequency-based trip the value stored is relative
to the start of the run of the trip:

- While reading, every *departure* at stop path index 0 of a frequency-based
  trip records its seconds-into-day as the *terminal departure time* under key
  (vehicle ID, block ID, calendar day-of-year of the row in the agency time
  zone), replacing any earlier value for that key.
- For every row of a frequency-based trip, look up the terminal departure time
  for the row's own key. If there is none, or it is greater than the row's
  seconds-into-day, the row is discarded. Otherwise the stored value is the
  row's seconds-into-day minus the terminal departure time.

*Source: `statistics/ScheduleDataProcessor.java` `handleMapOfTerminalStartTimes()`, `addArrivalDepartureToSubMap()`, `getTerminalDeparturesKey()`.*

> **Quirk (likely bug).** The terminal departure table holds only the most
> recently read terminal departure per vehicle, block and day, the rows are
> read in no defined order, and the arrivals pass runs after the departures
> pass has finished. In the arrivals pass every arrival is therefore compared
> with the *last* terminal departure read for that vehicle, block and day, so
> arrivals of all earlier runs that day are discarded (or mis-measured). Do
> not copy this; pair each row with the terminal departure of its own run.

**[TT-128]** (Extended) Statistics MUST be computed route by route, for
departures and for arrivals separately, so each route gets two independent
sets of results.
*Source: `statistics/ScheduleDataProcessor.java` `determineStatsForRoutes()`.*

**[TT-129]** (Extended) Statistics for one (trip, stop) list of observed times
`X`, with `orig` the original scheduled time of that kind (arrival or
departure) for the (trip, stop) row of `stop_times.txt`, or 0 when
`stop_times.txt` has no such row:

1. `mean0` = float64 mean of `X` (TT-101).
2. Remove from `X` every value `x` with `|x − mean0| > allowableFromMean`,
   and of the rest every value with `|x − orig| > allowableFromOriginal`. This
   is a single pass; `mean0` is not recomputed during it. Call the result `F`.
3. If `F` is empty there are no statistics for this (trip, stop).
4. `mean` = `mean0` if nothing was removed, otherwise the float64 mean of `F`;
   stored as a 32-bit float.
5. `standardDeviation` = `sampleStandardDeviation(F, mean0)` (TT-102), stored
   as a 32-bit float.
6. `min`, `max` = smallest and largest value of `F`.
7. The unfiltered `X` is kept for the on-time summary (TT-135).

*Source: `statistics/ScheduleStatistics.java` `getStatisticsForTripStop()`.*

> **Quirk (likely bug).** Step 5 measures the deviation of the *filtered*
> values around the *unfiltered* mean. When something was removed the result
> is too large; and when exactly one value is left and it differs from
> `mean0`, the result is +infinity, which makes the best value of TT-131
> exactly 0. For an arrival that is written as `00:00:00`; for a departure
> step 3 of TT-132 then replaces both times by half the arrival time (observed:
> `04:30:30` for an arrival of 09:01:00). The deviation itself is written as
> `∞`. A reimplementation should use the filtered mean.

**[TT-130]** (Extended) For each route and kind, the number of standard
deviations `k` to subtract MUST be found by this fixed five-step bisection
over all the route's (trip, stop) statistics:

```
low = 0.0; high = 2.0; k = 1.0
repeat 5 times:
    early = 0; total = 0
    for each statistics record with at least 2 filtered values:
        total += number of filtered values
        early += number of filtered values x with x < mean − standardDeviation × k
    fractionEarly = early / total            # NaN when total is 0
    if fractionEarly < desiredFractionEarly:
        high = k; k = (k + low) / 2
    else:
        low = k;  k = (k + high) / 2
```

The value of `k` after the fifth update is used; it was never itself
evaluated. When the route has no (trip, stop) with two or more values,
`fractionEarly` is NaN, every comparison is false, and `k` ends at 1.96875.
*Source: `statistics/ScheduleStatistics.java` `determineStatsForRoute()`, `determineFractionEarly()`.*

**[TT-131]** (Extended) The *best value* for a (trip, stop) and kind is
`round(mean − standardDeviation × k)` when the standard deviation is not NaN,
and `round(mean)` when it is NaN (a single observation equal to the mean);
`round` is round-half-up to an integer.

In TT-130 and here, `mean` and `standardDeviation` are the 32-bit floats
stored by TT-129, each widened to float64; `k` is a float64. The product
`standardDeviation × k` is computed and rounded in float64 first and then
subtracted from `mean` (no fused multiply-add). `round` is Java
`Math.round(double)`, `floor(v + 0.5)` with NaN giving 0 and ±infinity
saturating at the 64-bit limits, and its result is then narrowed to a 32-bit
integer by keeping the low 32 bits: −infinity, which is what the infinite
standard deviation of TT-129 produces, becomes 0, and +infinity would become
−1. The comparison
`x < mean − standardDeviation × k` of TT-130 is between the integer `x`
converted to float64 and that float64 value.
*Source: `statistics/ScheduleStatistics.java` `determineStatsForRoute()`.*

**[TT-132]** (Extended) One output row MUST be produced for each entry of the
map of TT-123, in map order:

1. The row is a *first stop* when `-updateFirstStopOfTrip` is absent and the
   row's `trip_id` differs from that of the previous row in map order.
2. New arrival time = the arrival best value for (trip, stop), or the original
   arrival time when there are no arrival statistics or the row is a first
   stop. New departure time likewise from the departure statistics.
3. If the new arrival time is greater than the new departure time, both are
   set to `(arrival + departure) / 2` with integer division.
4. All other columns are copied from the original row.

*Source: `statistics/ScheduleDataProcessor.java` `writeNewGtfsStopTimesFiles()`; `gtfs/gtfsStructs/GtfsExtendedStopTime.java` constructor; `gtfs/gtfsStructs/GtfsStopTime.java` `GtfsStopTime(GtfsStopTime, Integer, Integer)`.*

> **Quirk (likely bug).** A `stop_times.txt` row with an empty `arrival_time`
> or `departure_time` (which GTFS allows for stops that are not timepoints)
> makes step 3 dereference a null and the program fails; the same happens in
> TT-129 and TT-135. A reimplementation should pass such rows through
> unchanged.

**[TT-133]** (Extended) The file `stop_times.txt_new` MUST be written to the
GTFS directory, UTF-8, replacing any existing file, with `\n` line ends, this
header line

```
trip_id,arrival_time,departure_time,stop_id,stop_sequence,stop_headsign,pickup_type,drop_off_type,shape_dist_traveled
```

and one line per output row with the nine values separated by commas and
formatted as:

| Column | Format |
|---|---|
| `trip_id`, `stop_headsign`, `pickup_type`, `drop_off_type` | The text as read; nothing when absent |
| `arrival_time`, `departure_time` | `HH:MM:SS` with two digits each (hours may exceed 23; a negative value is written with a leading `-`); eight spaces when absent |
| `stop_id` | Left-padded with spaces to at least 5 characters |
| `stop_sequence` | Decimal, left-padded with spaces to at least 2 characters |
| `shape_dist_traveled` | Two decimal places, left-padded with spaces to at least 6 characters; nothing when absent |

No quoting or escaping is applied.
*Source: `gtfs/writers/GtfsStopTimesWriter.java`; `utils/csv/CsvWriterBase.java`; `utils/Time.java` `timeOfDayStr()`; `utils/StringUtils.java` `padWithBlanks()`, `twoDigitFormat()`.*

**[TT-134]** (Extended) The file `stop_times.txt_extended` MUST be written
alongside, with this header line (note the space before
`original_arrival_time` and before `original_departure_time`)

```
trip_id,arrival_time,departure_time,stop_id,stop_sequence,stop_headsign,pickup_type,drop_off_type,shape_dist_traveled, original_arrival_time,min_arrival_time,max_arrival_time,arrivals_std_dev,number_arrivals, original_departure_time,min_departure_time,max_departure_time,departures_std_dev,number_departures
```

and per row the nine values of TT-133 followed by a comma and then two groups,
arrival then departure, each consisting of: a space; the original time; a
comma; the minimum filtered time; a comma; the maximum filtered time; a comma;
the standard deviation; a comma; the number of filtered values. The groups are
separated by a comma. Times are formatted as in TT-133. The original time is
the row's time in `stop_times.txt` whether or not statistics exist; the
minimum and maximum are eight spaces when there are no statistics. The
standard deviation is formatted like `shape_dist_traveled` and is `NaN` when
there are no statistics or a single observation (and infinite in the case
described under TT-129); the count is left-padded to at least 2 characters and is 0 when there
are no statistics. The statistics are reported even for first-stop rows whose
times were not changed.
*Source: `gtfs/writers/GtfsExtendedStopTimesWriter.java`; `gtfs/gtfsStructs/GtfsExtendedStopTime.java`.*

**[TT-135]** (Extended) After writing the files the program MUST log an
on-time summary for the original and for the new schedule. For each row in map
order: if it is the last row of its trip, use the arrival statistics and
original arrival time, otherwise the departure statistics and original
departure time. If statistics exist, every *unfiltered* observed time `x`
counts as early against a schedule time `s` when `x < s − allowableEarly` and
as late when `x > s + allowableLate`; `s` is the original time for the first
summary and the best value (TT-131, regardless of the first-stop rule and of
step 3 of TT-132) for the second. Each summary reports the number of data
points, the number early, the number late and the percentage on time,
`100 × (points − early − late) / points`, to two decimals.
*Source: `statistics/ScheduleStatistics.java` `processScheduleAdherence()`.*

### 3.10 Prediction accuracy: sampling TransitClock's own predictions

**[TT-170]** (Extended) Prediction accuracy measurement is optional. It runs
only when one of the module classes of this section is listed in
`transitclock.modules.optionalModulesList` (see
`02-configuration-and-runtime.md`, "Modules"). The base module is
`org.transitclock.core.predAccuracy.PredictionAccuracyModule`. When no such
module runs, no `PredictionAccuracy` rows are written, although TT-176 is
still invoked for every arrival and departure and finds nothing.
*Source: `core/predAccuracy/PredictionAccuracyModule.java`; `configData/CoreConfig.java` `optionalModules`.*

**[TT-171]** (Extended) The module MUST run this loop on its own thread:

1. Sleep `transitclock.predAccuracy.pollingRateMsec` (nothing is sampled at
   start-up, because no predictions exist yet).
2. Repeat forever:
   1. note the start of the cycle;
   2. choose routes and stops (TT-172) and sample predictions (TT-173),
      passing the Core system time read at this moment as the *prediction read
      time* of every prediction sampled in the cycle;
   3. discard stale pending predictions (TT-178);
   4. sleep for `pollingRateMsec` minus the wall-clock time the cycle took, if
      that is positive.

Any error raised inside a cycle MUST be logged and MUST NOT end the loop; step
2.4 still applies.
*Source: `core/predAccuracy/PredictionAccuracyModule.java` `run()`.*

**[TT-172]** (Extended) Each cycle the stops to sample MUST be chosen afresh:
for every route in the configuration, and for every distinct direction ID
among the route's trip patterns (in order of first appearance), take the trip
pattern of that direction with the most stop paths (the first such pattern
when several tie) and let `stops` be its stop IDs in order.

- If `transitclock.predAccuracy.stopsPerTrip >= length(stops)`, sample all of
  `stops`.
- Otherwise draw a uniformly random index into `stops` and add that stop ID to
  a set, repeating until the set holds `stopsPerTrip` distinct stop IDs or
  `transitclock.predAccuracy.maxRandomStopSelectionsPerTrip` draws have been
  made; sample the set.

*Source: `core/predAccuracy/PredictionAccuracyModule.java` `getRoutesAndStops()`; `db/structs/Route.java` `getLongestTripPatternForEachDirection()`.*

**[TT-173]** (Extended) For each chosen (route ID, direction ID, stop ID) the
module MUST take the predictions that the stop query of PRED-120
(`08-prediction-generation.md`) returns for that route, direction and stop, with
no limit on the number per group, and offer each to TT-174 as a pending prediction with:

| Field | Value |
|---|---|
| route ID, direction ID, stop ID | the values the stop was chosen under |
| trip ID, vehicle ID | from the prediction |
| predicted time | the prediction's time (epoch ms) |
| prediction read time | the cycle's read time (TT-171) |
| is arrival | from the prediction |
| affected by wait stop | from the prediction |
| source | the literal `TransitClock` |
| algorithm, scheduled time | none |

The query's expiry, horizon and terminal filter apply. With the default
`transitclock.prediction.returnArrivalPredictionForEndOfTrip` = false, a
group (one trip headsign) that holds only end-of-trip predictions is therefore
not sampled when the route also has a prediction at the stop that is not
end-of-trip (PRED-120 steps 5 and 6). An end-of-trip arrival whose group also
holds another kind of prediction is sampled (both observed).
*Source: `core/predAccuracy/PredictionAccuracyModule.java` `getAndProcessData()`.*

**[TT-174]** (Extended) A pending prediction MUST be discarded when its
predicted time is later than the Core system time plus
`transitclock.predAccuracy.maxPredTimeMinutes` minutes (exactly that far ahead
is kept). Otherwise it is appended to the list stored under the key
(vehicle ID, direction ID, stop ID); any of the three may be null. No
de-duplication is done: a prediction that is still current at the next cycle
is sampled and stored again as a separate pending prediction with a later read
time, which is how one arrival comes to be measured at several prediction
lengths.
*Source: `core/predAccuracy/PredictionAccuracyModule.java` `storePrediction()`.*

**[TT-175]** (Extended) Pending predictions exist only in memory. They are
shared by all prediction accuracy modules in the process, are lost when Core
stops, and produce no database row until TT-176 or TT-178 disposes of them.
*Source: `core/predAccuracy/PredictionAccuracyModule.java` `predictionMap`.*

**[TT-176]** (Extended) Whenever Core records an arrival or departure (after
it has been queued for storage; see
`07-arrivals-departures-headways-holding.md`), the pending predictions under
key (its vehicle ID, its direction ID, its stop ID) MUST be examined in the
order they were stored, and each one *matches* when all of these hold:

1. it is an arrival prediction and the event is an arrival, or it is a
   departure prediction and the event is a departure;
2. its trip ID equals the event's trip ID or the event's trip short name;
3. with `lateness = event time − predicted time` (ms):
   `lateness <= transitclock.predAccuracy.maxLatenessComparedToPredictionMsec`
   and
   `lateness >= −transitclock.predAccuracy.maxEarlynessComparedToPredictionMsec`.

Every matching pending prediction MUST produce one row (TT-177) and be removed
from memory. Non-matching ones stay. One event can therefore settle several
pending predictions, and an event with none pending does nothing.
*Source: `core/predAccuracy/PredictionAccuracyModule.java` `handleArrivalDeparture()`; `core/ArrivalDepartureGeneratorDefaultImpl.java` (call site).*

**[TT-177]** (Extended) The `PredictionAccuracy` row for a pending prediction
MUST contain:

| Column | Value |
|---|---|
| `routeId`, `directionId`, `stopId`, `tripId`, `vehicleId` | from the pending prediction |
| `routeShortName` | short name of the configured route whose ID is `routeId` |
| `arrivalDepartureTime` | the event time, or null when the prediction went stale (TT-178) |
| `predictedTime` | the predicted time |
| `predictionReadTime` | the prediction read time |
| `predictionAccuracyMsecs` | `arrivalDepartureTime − predictedTime` in ms as a 32-bit integer; 0 when `arrivalDepartureTime` is null |
| `predictionSource` | the pending prediction's source: `TransitClock`, `GTFS-rt` or `NextBus` |
| `affectedByWaitStop` | from the pending prediction; may be null |

A positive `predictionAccuracyMsecs` means the vehicle arrived or departed
later than predicted. The row is handed to the asynchronous database writer
(`02-configuration-and-runtime.md`). The prediction length is not stored; it
is `predictedTime − predictionReadTime`, and reports bucket by it
(`13-web-ui-and-reports.md`). The pending prediction's algorithm name and
scheduled time are not stored.
*Source: `core/predAccuracy/PredictionAccuracyModule.java` `storePredictionAccuracyInfo()`; `db/structs/PredictionAccuracy.java` constructor.*

**[TT-178]** (Extended) At the end of every cycle each pending prediction
whose predicted time is earlier than the Core system time minus
`transitclock.predAccuracy.maxPredStalenessMinutes` minutes MUST be removed
from memory and recorded as a row of TT-177 with a null
`arrivalDepartureTime` and `predictionAccuracyMsecs` = 0. These rows mark
predictions for which the vehicle never (detectably) arrived; consumers must
distinguish them from perfectly accurate predictions by the null time.
*Source: `core/predAccuracy/PredictionAccuracyModule.java` `clearStalePredictions()`.*

> **Quirk.** Matching (TT-176) allows an event up to 25 minutes after the
> predicted time by default, but staleness removes a prediction 15 minutes
> after its predicted time, at the next cycle. With the defaults an arrival
> 15 to 25 minutes late is matched only if it happens before the cycle that
> clears the prediction.

**[TT-179]** (Extended) TT-176 runs on the threads that process AVL reports,
while TT-173, TT-174 and TT-178 run on the module thread. The pending
prediction store MUST be safe under that concurrency.
*Source: `core/predAccuracy/PredictionAccuracyModule.java` `predictionMap`, `handleArrivalDeparture()`.*

> **Quirk.** In Java the map is concurrent but the per-key lists are plain
> array lists that the AVL threads iterate while the module thread appends,
> so a concurrent-modification failure is possible. Do not copy this.

**[TT-180]** (Extended)
`org.transitclock.core.predAccuracy.PlaybackPredictionAccuracyModule` is the
variant for playback (replaying recorded AVL data). It behaves as the base
module except for timing: it does not sleep first, and it runs a cycle
whenever the *Core system time* (the time of the last AVL report in playback)
has moved by more than `pollingRateMsec`, in either direction, since the
previous cycle.
*Source: `core/predAccuracy/PlaybackPredictionAccuracyModule.java` `run()`; `utils/PlaybackIntervalTimer.java`.*

### 3.11 Prediction accuracy: external GTFS-realtime feed

**[TT-200]** (Extended)
`org.transitclock.core.predAccuracy.gtfsrt.GTFSRealtimePredictionAccuracyModule`
uses the loop, the pending prediction store, the matching and the staleness
rule of 3.10, but each cycle it samples an external GTFS-realtime TripUpdates
feed *instead of* TransitClock's own predictions; the routes and stops chosen
by TT-172 are ignored and the whole feed is used. To measure both, both module
classes must be configured.
*Source: `core/predAccuracy/gtfsrt/GTFSRealtimePredictionAccuracyModule.java` `getAndProcessData()`.*

**[TT-201]** (Extended) Each cycle the module MUST fetch
`transitclock.predAccuracy.gtfsTripUpdateUrl` and parse the body as a binary
GTFS-realtime `FeedMessage`. If the fetch or the parse fails, the error is
logged and nothing is sampled in that cycle.
*Source: `core/predAccuracy/gtfsrt/GTFSRealtimePredictionAccuracyModule.java` `getExternalPredictions()`.*

**[TT-202]** (Extended) Only entities with a `trip_update` are used. For each:

- The *read time* is `trip_update.timestamp × 1000` when the timestamp is
  present, otherwise `header.timestamp × 1000`. (The cycle's Core time is not
  used for this source.)
- The trip is looked up in the loaded configuration by `trip.trip_id` (that
  lookup falls back to treating the text as a trip short name). If it is not
  found, an error is logged and the entity yields nothing.
- The direction ID, route ID and stop IDs of the pending predictions come from
  the configured trip, not from the feed. The trip ID is the feed's
  `trip.trip_id` text and the vehicle ID is `vehicle.id` (empty when absent).

*Source: `core/predAccuracy/gtfsrt/GTFSRealtimePredictionAccuracyModule.java` `processExternalPredictions()`.*

**[TT-203]** (Extended) Each `stop_time_update` `U` that has an `arrival` or a
`departure` is located on the trip: by `stop_sequence` when present (the stop
path whose GTFS stop sequence equals it), otherwise by `stop_id` (the trip's
stop path for that stop). If `stop_sequence` is present but matches no stop
path, `stop_id` is not tried. An update that cannot be located yields nothing.
*Source: `core/predAccuracy/gtfsrt/GTFSRealtimePredictionAccuracyModule.java` `processExternalPredictions()`, `getStopPathIndex()`.*

**[TT-204]** (Extended) An update located at stop path index `p` MUST be
applied to stop paths `p, p+1, p+2, …` in turn, stopping before the first stop
path that the *next* `stop_time_update` in the list refers to (compared by
`stop_sequence` if the next update has one, else by `stop_id`), or after the
last stop path of the trip when `U` is the last update. This is the
GTFS-realtime rule that a stop time update propagates downstream until the
next one.
*Source: `core/predAccuracy/gtfsrt/GTFSRealtimePredictionAccuracyModule.java` `processExternalPredictions()`, `stopTimeMatchesStopPath()`.*

> **Quirk (likely bug).** If the next update refers to a stop that is not
> downstream of `p` on the configured trip (or has neither `stop_sequence` nor
> `stop_id`), the walk runs off the end of the trip and fails; the failure
> aborts the processing of the rest of the feed for that cycle. A
> reimplementation should stop at the end of the trip.

**[TT-205]** (Extended) For each stop path `q` reached by TT-204 that has a
schedule time entry, an arrival pending prediction is produced if `U` has an
`arrival`, and a departure pending prediction if `U` has a `departure`. The
predicted time of each is the first of these that applies to the respective
`StopTimeEvent`:

1. the event's `time` present: `time × 1000`;
2. the event's `delay` present: local midnight of the current date plus
   (`delay` + `sched(q)`) seconds;
3. the trip update's own `delay` present: local midnight of the current date
   plus (trip `delay` + `sched(q)`) seconds;
4. otherwise no prediction.

`sched(q)` is the scheduled *departure* time of stop path `q` in seconds into
the day if it has one, otherwise its scheduled arrival time, otherwise 0 —
for arrival events as well as departure events. Stop paths without a schedule
time entry are skipped.
*Source: `core/predAccuracy/gtfsrt/GTFSRealtimePredictionAccuracyModule.java` `processExternalPredictions()`.*

> **Quirk.** (a) With rule 1 the same absolute time is used for `q = p` and
> for every downstream stop path the update propagates to, so downstream
> "predictions" equal the upstream time. (b) "Local midnight of the current
> date" is built from the real wall clock, not the Core system time, in the
> process time zone, with hours, minutes and seconds set to zero but the
> current millisecond-of-second left in place; and the seconds are added as
> elapsed time. Predictions are therefore wrong by a day for trips of the
> previous service day running after midnight, by an hour on daylight-saving
> change days, and carry a spurious sub-second part. (c) Arrival delays are
> applied to the scheduled departure time. A reimplementation that measures
> an external feed should resolve delays against the service date of the trip
> and apply rule 1 only to the update's own stop; it need not copy (a)–(c).

**[TT-206]** (Extended) A prediction from TT-205 MUST be kept only if its
predicted time is strictly after the read time of TT-202. It is then offered
to TT-174 (so the horizon limit applies, relative to the Core system time)
with source `GTFS-rt`, "affected by wait stop" = false, the read time of
TT-202, and the text form of the schedule time entry as its scheduled time.
*Source: `core/predAccuracy/gtfsrt/GTFSRealtimePredictionAccuracyModule.java` `processExternalPredictions()`.*

**[TT-207]** (Legacy) `transitclock.predAccuracy.RtTranslator` names a class
implementing a two-method translator: `parseStopId(text) → text` and
`parseFeedHeaderTimestamp(header) → time`. The only implementation,
`KCMTranslator`, strips a leading `100000`, `10000`, `1000` or `100` (the
first that matches, tried in that order) from a stop ID, and returns the
header timestamp plus three hours unless that differs from the current time by
more than one minute, in which case it returns the current time.
*Source: `core/predAccuracy/gtfsrt/GTFSRealtimeTranslator.java`, `KCMTranslator.java`.*

> **Quirk.** The module instantiates the configured translator but never calls
> it; neither stop IDs nor timestamps are translated. The parameter has no
> effect.

### 3.12 Prediction accuracy: external NextBus feed

**[TT-220]** (Legacy)
`org.transitclock.core.predAccuracy.NextBusPredictionAccuracyModule` samples
TransitClock's own predictions exactly as 3.10 and, in the same cycle and with
the same read time, also samples a NextBus public XML feed for the same routes
and stops. NextBus is a discontinued third-party prediction service.
*Source: `core/predAccuracy/NextBusPredictionAccuracyModule.java` `getAndProcessData()`.*

**[TT-221]** (Legacy) For each route chosen by TT-172 one HTTP GET is made to

```
<transitclock.predAccuracy.externalPredictionApiUrl>command=predictionsForMultiStops&a=<transitclock.predAccuracy.nextBusAgencyIdForApi>&stops=<route>|<stopId>&stops=<route>|<stopId>…
```

with one `stops` parameter per chosen stop of every direction, where `<route>`
is the route's short name, or its route ID when the short name is null or
empty. Values are not URL-encoded. The request sends
`Accept-Encoding: gzip,deflate` and uses a 20 000 ms connect timeout and a
20 000 ms read timeout. A status other than 200, an I/O error or an XML error
is logged and that route is skipped for the cycle. A response with
`Content-Encoding: gzip` is decompressed.
*Source: `core/predAccuracy/NextBusPredictionAccuracyModule.java` `getUrl()`, `getExternalPredictionsForRoute()`.*

**[TT-222]** (Legacy) The XML is read as: root element → child elements
`predictions` (attribute `stopTag` = stop ID) → child elements `direction` →
child elements `prediction`. Each `prediction` becomes a pending prediction
offered to TT-174 with:

| Field | Value |
|---|---|
| predicted time | attribute `epochTime`, epoch milliseconds |
| vehicle ID | attribute `vehicle` |
| trip ID | attribute `tripTag` (may be absent) |
| stop ID | the enclosing `stopTag` |
| is arrival | true only if attribute `isDeparture` is exactly `false`; an absent attribute means departure |
| affected by wait stop | true only if attribute `affectedByLayover` is exactly `true` |
| direction ID | the direction ID of the configured trip whose ID (or short name) is the trip ID; null when there is no trip ID or no such trip |
| route ID | the configured route ID the request was made for |
| source | the literal `NextBus` |

*Source: `core/predAccuracy/NextBusPredictionAccuracyModule.java` `processExternalPredictionsForRoute()`.*

> **Quirk.** A pending prediction without a trip ID makes the trip comparison
> of TT-176 fail with a null dereference if an event with the same key and
> the same arrival/departure kind ever arrives.

## 4. Configuration

The complete catalogue is in `02-configuration-and-runtime.md`. Note that the
property-name prefixes below differ in letter case (`traveltimes` versus
`travelTimes`) exactly as shown.

Used by `UpdateTravelTimes`:

| Parameter | Type | Default | Unit | Effect |
|---|---|---|---|---|
| `transitclock.updates.pageDbReads` | boolean | `true` | | Page history reads by offset/limit (true) or by 24-hour slice (false); TT-012 |
| `transitclock.updates.pageSize` | integer | `50000` | rows | Page size when `pageDbReads` is true; TT-012 |
| `transitclock.traveltimes.maxTravelTimeSegmentLength` | double | `250.0` | metres | Longest travel time segment; decides the number of segments per stop path; TT-040, TT-042 |
| `transitclock.traveltimes.minSegmentSpeedMps` | double | `0.0` | m/s | Segment times implying a lower speed are shortened to this speed; multi-segment stop paths only; TT-045 |
| `transitclock.traveltimes.maxSegmentSpeedMps` | double | `27.0` | m/s | Segment times implying a higher speed are lengthened to this speed; multi-segment stop paths only; TT-045 |
| `transitclock.traveltimes.fractionLimitForTravelTimes` | double | `0.7` | fraction | Outlier limit when averaging segment travel times; TT-061 |
| `transitclock.traveltimes.fractionLimitForStopTimes` | double | `0.7` | fraction | Outlier limit when averaging stop times; TT-062 |
| `transitclock.travelTimes.resetEarlyTerminalDepartures` | boolean | `true` | | Treat an early departure from the first stop of a trip as on time; TT-021, TT-041 |
| `transitclock.core.agencyId` | string | none | | Agency, and thereby database, to process; TT-001 |

Constants in the code, not configurable:

| Constant | Value | Used in |
|---|---|---|
| `MAX_SCHED_ADH_FOR_FIRST_STOP_TIME` | 600 000 ms | TT-021 |
| `MAX_SCHED_ADH_SECS` | 1 800 s | TT-023 |
| `STD_DEV_BIAS_FOR_FIRST_STOP` | 1.5 | TT-062 |
| `STOP_TIME_BIAS_FOR_FIRST_STOP` | 10 000 ms | TT-062 |
| `STOP_TIME_NOT_VALID` | −1 | TT-062, TT-064 |
| Day boundary shift for grouping | 3 hours | TT-013 |
| `NUMBER_ITERATIONS` (ScheduleGenerator bisection) | 5 | TT-130 |
| ScheduleGenerator read page | 500 000 rows | TT-125 |
| NextBus HTTP timeouts | 20 000 ms | TT-221 |

> **Quirk.** The comment on `STD_DEV_BIAS_FOR_FIRST_STOP` describes a value of
> 1.0; the constant is 1.5. An error message in the travel-time entity refers
> to a "default of 200 m" for the segment length; that is the GTFS import
> default, and the default here is 250 m.

`ScheduleGenerator` has no configuration parameters of its own beyond
`transitclock.core.agencyId` and the database settings; everything else is on
its command line (TT-120).

Used by the prediction accuracy modules:

| Parameter | Type | Default | Unit | Effect |
|---|---|---|---|---|
| `transitclock.predAccuracy.pollingRateMsec` | integer | `240000` | ms | Time between sampling cycles; TT-171, TT-180 |
| `transitclock.predAccuracy.maxPredTimeMinutes` | integer | `15` | minutes | Predictions farther ahead than this are not sampled; TT-174 |
| `transitclock.predAccuracy.maxPredStalenessMinutes` | integer | `15` | minutes | Pending predictions more than this long past their predicted time are written off; TT-178 |
| `transitclock.predAccuracy.stopsPerTrip` | integer | `5` | stops | Stops sampled per route direction per cycle; TT-172 |
| `transitclock.predAccuracy.maxRandomStopSelectionsPerTrip` | integer | `100` | draws | Cap on random draws when choosing stops; TT-172 |
| `transitclock.predAccuracy.maxLatenessComparedToPredictionMsec` | integer | `1500000` | ms | Latest an event may be after the predicted time and still match; TT-176 |
| `transitclock.predAccuracy.maxEarlynessComparedToPredictionMsec` | integer | `900000` | ms | Earliest an event may be before the predicted time and still match; TT-176 |
| `transitclock.predAccuracy.gtfsTripUpdateUrl` | string | `http://127.0.0.1:8091/trip-updates` | URL | GTFS-realtime TripUpdates feed to measure; TT-201 |
| `transitclock.predAccuracy.RtTranslator` | class name | none | | Translator class; instantiated but unused; TT-207 |
| `transitclock.predAccuracy.externalPredictionApiUrl` | string | `http://webservices.nextbus.com/service/publicXMLFeed?` | URL prefix | NextBus feed; TT-221 |
| `transitclock.predAccuracy.nextBusAgencyIdForApi` | string | none | | NextBus agency tag (`a=`); TT-221 |
| `transitclock.modules.optionalModulesList` | string list | empty | | Must name a prediction accuracy module class for any of 3.10–3.12 to run; TT-170 |

## 5. Porting notes

- **Porting note — batch shape.** `UpdateTravelTimes` holds all history of the
  window in memory (two hash maps of lists) and all trips of the
  configuration, and writes through Hibernate cascade from `Trip`. In Go, read
  the two history tables with ordered streaming queries, group in memory or
  process one day at a time, and write the new rows with explicit inserts and
  one `UPDATE` of the trip-to-travel-times reference per trip, all in one
  transaction. The offset/limit paging of TT-012 exists only to bound
  Hibernate memory use; with a streaming cursor it is unnecessary. If paging
  is kept, add a unique tie-breaker to the `ORDER BY`, because Java's ordering
  by time alone can repeat or skip rows that share a timestamp across pages.
- **Porting note — sharing rows.** The row sharing of TT-082 and TT-083 relies
  on Java `equals`/`hashCode` of the entity classes. In Go, build a comparable
  key (a struct or a string of the compared fields; for `TravelTimesForTrip`
  the ordered IDs or keys of its stop path rows) and use it as a map key.
- **Porting note — unordered iteration.** Java iterates hash maps and hash
  sets in several places (sample keys, trips, records within a pattern, routes
  in `ScheduleGenerator`). Results do not depend on the order except for the
  tie in TT-070 and the choice of `tripCreatedForId` in TT-083. A Go
  implementation should make both deterministic, for example by preferring the
  lexically smallest trip ID.
- **Porting note — numeric types.** Travel and stop times are 32-bit
  milliseconds; epoch times are 64-bit. `Statistics.mean` sums in 32 bits and
  can wrap for long lists of large values; TT-100 and TT-101 require that
  wrapping sum, so use `int32` arithmetic there. In TT-044 match-point distances are 32-bit floats and the
  Java speed is a 32-bit float quotient that is then used in 64-bit
  divisions. In Go that is
  `speed := float64(float32(p2.dist-p1.dist) / float32(p2.time-p1.time))`
  with `dist` declared `float32` and the times `int64`; using `float64`
  throughout changes crossing times by 1 or 2 ms in many cases (AT-TT-030).
  Converting NaN or ±infinity to an integer is defined in Java (0, or the
  largest/smallest integer) but implementation-specific in Go, so the cases in
  TT-044, TT-045 and TT-129 must be handled explicitly. Where a product feeds
  an addition or a subtraction — `m − stdDevBias × sd` in TT-104,
  `mean − standardDeviation × k` in TT-130 and TT-131, and the running sum
  of squares in TT-102 — wrap the product in an explicit `float64(...)`
  conversion, because the Go compiler may otherwise fuse the two operations
  on some architectures and change the last bit (`03-utilities.md`
  UTIL-018).
- **Porting note — rounding.** Java `Math.round(x)` is `floor(x + 0.5)`; Go's
  `math.Round` rounds halves away from zero and differs for negative halves.
  The two-decimal output of TT-133 uses Java `DecimalFormat("0.00")`, which
  rounds half-even on the decimal expansion of the binary value and uses the
  default locale's decimal separator.
- **Porting note — time zone.** Both batch programs set the JVM default time
  zone and rely on it implicitly. In Go, load the agency `*time.Location` and
  pass it explicitly to the day-of-year computation (TT-013), the date
  parsing (TT-003, TT-122) and the seconds-into-day conversion (TT-126).
- **Porting note — static state.** The sample tables of 3.3 and the pending
  prediction store of 3.10 are Java static fields. In Go, make the first a
  value owned by one run, and the second a struct guarded by a mutex that the
  arrival/departure generator is given a reference to (TT-179).
- **Porting note — busy loop.** `PlaybackPredictionAccuracyModule` spins
  without sleeping while it waits for the playback clock to advance. In Go,
  trigger the cycle from the playback clock's advance instead.
- **Porting note — random stops.** TT-172 uses an unseeded random generator, so
  the stops sampled differ from run to run. Tests should inject the random
  source.
- **Porting note — output files.** The `ScheduleGenerator` writers pad fields
  with spaces for human readability and do not quote. TT-133 and TT-134 fix
  that layout byte for byte (AT-TT-046), so a general CSV writer, which
  neither pads nor leaves these fields unquoted in every case, cannot be used
  for these two files.

## 6. Acceptance tests

The only existing unit tests in this section's scope are those of
`StatisticsTest` (AT-TT-001), two of `PredictionAccuracyTest` (AT-TT-066) and
the two equality tests named in AT-TT-026. Every other test is derived, with the arithmetic shown. Times
written `T+n` are `n` milliseconds after an arbitrary epoch time `T`.

These requirements have no acceptance test: TT-006 (optional metrics), TT-086
(describes Core, not the batch), TT-122 and TT-125 (covered only indirectly,
through any `ScheduleGenerator` run), TT-179 (a concurrency property), TT-180
(timing of the playback variant) and TT-220 (the NextBus variant's reuse of
the base behaviour). None of them is Core tier.

Unless a test says otherwise, the configuration is the defaults of section 4:
`maxTravelTimeSegmentLength = 250.0`, `minSegmentSpeedMps = 0.0`,
`maxSegmentSpeedMps = 27.0`, both fraction limits 0.7,
`resetEarlyTerminalDepartures = true`.

### 6.1 Statistics helpers

#### AT-TT-001 — Statistics functions, existing cases

- Covers: TT-100, TT-101, TT-102, TT-103, TT-104, TT-105
- Source: existing test `transitclock/src/test/java/org/transitclock/statistics/StatisticsTest.java` (method named per row)

| Method | Call | Expected |
|---|---|---|
| `mean_ofSingleValueReturnsThatValue` | `mean([42])` | 42 |
| `mean_ofMultipleValuesTruncates` | `mean([3, 3, 4])` | 3 |
| `mean_doubleArrayReturnsExactAverage` | `mean([1.0, 2.0, 3.0, 4.0])` (float64 array) | 2.5 ± 1e-9 |
| `mean_doubleArrayEmptyIsNaN` | `mean([])` (float64 array) | NaN |
| `mean_intArrayReturnsDoubleAverage` | `mean([1, 2, 3, 4])` (int array) | 2.5 ± 1e-9 |
| `toArray_nullReturnsEmpty` | `toArray(null)` | empty array |
| `toArray_convertsInOrder` | `toArray([5, 7, 9])` | [5, 7, 9] |
| `toDoubleArray_fromIntArrayConverts` | `toDoubleArray([1, 2, 3])` (int array) | [1.0, 2.0, 3.0] |
| `toDoubleArray_fromNullListReturnsEmpty` | `toDoubleArray(null list)` | empty array |
| `toDoubleArray_fromListConverts` | `toDoubleArray([4, 5])` (list) | [4.0, 5.0] |
| `getSampleStandardDeviation_matchesN_minus_1Formula` | values [2, 4, 4, 4, 5, 5, 7, 9]; `mean` | 5.0 ± 1e-9 |
| (same method) | `sampleStandardDeviation(values, 5.0)` | sqrt(32/7) ≈ 2.138090 ± 1e-9 |
| `getSampleStandardDeviation_singleValueIsNaN` | `sampleStandardDeviation([10.0], 10.0)` | NaN |
| `filteredMean_twoOrFewerValuesReturnsPlainMean` | `filteredMean([10, 1000000], 0.5)` | 500005 |
| `filteredMean_noOutliersReturnsUnfilteredMean` | `filteredMean([100, 110, 105, 95, 100], 0.5)` | equals `mean` of the same list (102) |
| `filteredMean_dropsWorstOutlier` | `filteredMean([100, 105, 110, 95, 1000000], 0.7)` | less than `mean` of the list (200082) and between 90 and 120 |
| `biasedFilteredMean_zeroBiasEqualsFilteredMean` | `biasedFilteredMean([100, 105, 110, 95, 1000000], 0.7, 0.0)` | equals `filteredMean` of the same list with 0.7 |
| `biasedFilteredMean_subtractsStandardDeviationTimesBias` | `biasedFilteredMean([10, 12, 14, 16, 18], 0.7, 1.0)` | round-half-up of (mean − sample standard deviation) of the list |
| `biasedFilteredMean_withFewValuesFallsBackToMean` | `biasedFilteredMean([100, 120], 0.5, 1.0)` | equals `mean([100, 120])` (110) |

#### AT-TT-002 — filteredMean, worked cases

- Covers: TT-100, TT-103
- Source: derived

| # | Values | Limit | Expected | Working |
|---|---|---|---|---|
| a | [100, 105, 110, 95, 1000000] | 0.7 | 102 | mean 1000410/5 = 200082; largest delta with fraction < 0.7 is 1000000 (delta 799918, fraction 200082/1000000 = 0.20); removed. Mean 410/4 = 102; fractions 0.98, 0.97, 0.93, 0.93; none removed |
| b | [56449, 45916, 33983, 1237582, 32739] | 0.7 | 42271 | mean 1406669/5 = 281333; 1237582 removed (delta 956249, fraction 0.23). Mean 169087/4 = 42271; fractions 0.749, 0.921, 0.804, 0.775; none removed |
| c | [100, 100, 100, 1000, 5000] | 0.7 | 100 | mean 6300/5 = 1260; 5000 removed (delta 3740; 1000 is not a candidate, fraction 0.79). Mean 1300/4 = 325; 1000 removed (delta 675, fraction 0.325; the 100s have delta 225). Mean 100; none removed |
| d | [10, 20, 1000] | 0.7 | 15 | mean 1030/3 = 343; 1000 removed (delta 657, fraction 0.343). Two values left: mean 30/2 = 15, no further filtering |
| e | [0, 100, 200] | 0.7 | 150 | mean 100; 0 (delta 100, fraction 0) and 200 (delta 100, fraction 0.5) tie; the earlier one, 0, is removed. Mean 300/2 = 150 |
| f | [−5, 5, 0] | 0.7 | 2 | mean 0; −5 has fraction −∞ (candidate, delta 5); 5 has fraction +∞ → 0 (candidate, delta 5, not strictly larger); 0 has fraction NaN (not a candidate). −5 removed. Mean 5/2 = 2 |

#### AT-TT-003 — biasedFilteredMean, worked cases

- Covers: TT-104
- Source: derived

| # | Values | Limit | Bias | Expected | Working |
|---|---|---|---|---|---|
| a | [10, 12, 14, 16, 18] | 0.7 | 1.0 | 11 | nothing removed (10/14 = 0.714); mean 14; sd = sqrt((16+4+0+4+16)/4) = sqrt(10) = 3.1623; 14 − 3.1623 = 10.84 → 11 |
| b | [10, 12, 14, 16, 18] | 0.7 | 1.5 | 9 | 14 − 1.5 × 3.1623 = 9.26 → 9 |
| c | [10, 11, 13] | 0.7 | 1.0 | 9 | nothing removed; integer mean 34/3 = 11; sd around 11 = sqrt((1+0+4)/2) = 1.5811; 11 − 1.5811 = 9.42 → 9. (Around the exact mean 11.33 the answer would be 10; that is not what Java returns) |
| d | [40000, 50000, 60000] | 0.7 | 1.5 | 35000 | nothing removed; mean 50000; sd = sqrt((1e8+0+1e8)/2) = 10000; 50000 − 15000 |
| e | [100, 105, 110, 95, 1000000] | 0.7 | 0.0 | 102 | as AT-TT-002 a; four values left, bias 0 |
| f | [30000, 50000] | 0.7 | 1.5 | 40000 | two values: plain mean |

#### AT-TT-004 — mean and standard deviation edge cases

- Covers: TT-100, TT-102
- Source: derived

| Call | Expected | Working |
|---|---|---|
| `mean([−3, −4])` | −3 | −7/2 truncated toward zero |
| `mean([2147483647, 1])` | −1073741824 | 32-bit sum wraps to −2147483648; halved |
| `mean([])` (list) | error | division by zero |
| `sampleStandardDeviation([10.0], 9.0)` | +infinity | 1/0 |

### 6.2 `UpdateTravelTimes`

#### AT-TT-010 — Number and length of travel time segments

- Covers: TT-040
- Source: derived (`n = trunc(L/250 + 1.0)`, length `L/n`)

| Stop path length L (m) | n | Segment length (m) |
|---|---|---|
| 0 | 1 | 0 |
| 180 | 1 | 180 |
| 249.9 | 1 | 249.9 |
| 250 | 2 | 125 |
| 400 | 2 | 200 |
| 600 | 3 | 200 |
| 749 | 3 | 249.67 (749/3) |
| 750 | 4 | 187.5 |

#### AT-TT-011 — Processing window from the date arguments

- Covers: TT-001, TT-002, TT-003
- Source: derived

Given the first agency of the active configuration has time zone `America/New_York`

| Arguments | beginTime | endTime |
|---|---|---|
| `06-20-2016` | 2016-06-20T00:00:00-04:00 (epoch ms 1466395200000) | 2016-06-21T00:00:00-04:00 (epoch ms 1466481600000) |
| `06-20-2016 06-22-2016` | 2016-06-20T00:00:00-04:00 | 2016-06-23T00:00:00-04:00 |
| `03-13-2016` | 2016-03-13T00:00:00-05:00 | 2016-03-14T01:00:00-04:00 (24 hours later; daylight saving began that day) |
| `yesterday` | the program exits with status −1 and changes nothing | |

#### AT-TT-012 — Day used in the vehicle-trip group key

- Covers: TT-013
- Source: derived (row time minus 3 hours, calendar day-of-year in the agency time zone; 20 June 2016 is day 172 of a leap year)

Given the agency time zone is `America/New_York`

| Row time | Day of year in key |
|---|---|
| 2016-06-20T23:59:59-04:00 | 172 |
| 2016-06-21T01:30:00-04:00 | 172 |
| 2016-06-21T02:59:59-04:00 | 172 |
| 2016-06-21T03:00:00-04:00 | 173 |
| 2016-01-01T02:00:00-05:00 | 365 (31 December 2015) |

And two rows with the same service ID, trip ID and day but different vehicle IDs fall in different groups.

#### AT-TT-013 — First-stop departure samples

- Covers: TT-020, TT-021
- Source: derived

Each row is one ArrivalDeparture `a` followed in its group by at least one more row.

| `a` | `a.time − a.scheduledTime` (ms) | `resetEarlyTerminalDepartures` | Stop-time sample added under (trip, 0, stop) |
|---|---|---|---|
| departure, index 0 | +30000 | true | 30000 |
| departure, index 0 | 0 | true | 0 |
| departure, index 0 | −20000 | true | 0 |
| departure, index 0 | −20000 | false | −20000 |
| departure, index 0 | +600000 | true | 600000 |
| departure, index 0 | +600001 | true | none |
| departure, index 0 | −600000 | true | 0 |
| departure, index 0 | −600001 | true | none |
| arrival, index 0 | any | true | none, and the pair starting at `a` is not processed either |
| departure, index 1 | any | true | none from this rule |

And a departure at index 0 that is the *last* row of its group adds no sample.

#### AT-TT-014 — Schedule-adherence gate on a pair

- Covers: TT-023
- Source: derived

| `a.scheduledTime − a.time` (ms) | `b.scheduledTime − b.time` (ms) | Pair processed? |
|---|---|---|
| +1800000 | any | yes |
| +1800001 | any | no |
| −1800000 | any | yes |
| −1800001 | any | no |
| `a` has no scheduled time | +1900000 | no |
| `a` has no scheduled time | +60000 | yes |
| `a` has no scheduled time | `b` has no scheduled time | yes |
| +60000 | +1900000 | yes (`b` is not consulted) |

#### AT-TT-015 — What a pair of consecutive rows produces

- Covers: TT-024, TT-025, TT-026
- Source: derived

All rows pass the gate of AT-TT-014 and all stop paths are shorter than 250 m.

| `a` | `b` | Result |
|---|---|---|
| arrival, index 3, at T | departure, index 3, at T+25000 | stop-time sample 25000 under index 3 |
| arrival, index 3, at T | departure, index 3, at T | stop-time sample 0 under index 3 |
| arrival, index 3 | departure, index 4 | nothing |
| departure, index 2, at T | arrival, index 3, at T+95000 | travel-time sample [95000] under index 3 |
| departure, index 2, at T | arrival, index 5, at T+300000 | travel-time sample [300000] under index 5 (quirk of TT-025) |
| departure, index 3, at T | arrival, index 3, at T+40000 | travel-time sample [40000] under index 3 (quirk of TT-025) |
| departure, index 3 | arrival, index 2 | nothing |
| arrival, index 2 | arrival, index 3 | nothing |
| departure, index 2 | departure, index 3 | nothing |
| arrival, index 0 | departure, index 0 | nothing (no dwell is taken at the first stop) |

#### AT-TT-016 — Travel time of a single-segment stop path

- Covers: TT-041, TT-042
- Source: derived

| `a` (departure) | `b` (arrival) | `b.stopPathLength` | `resetEarlyTerminalDepartures` | Result | Working |
|---|---|---|---|---|---|
| index 1, time T | index 2, time T+95000 | 180 | true | [95000] | b.time − a.time |
| index 0, scheduled T, time T−40000 | index 1, time T+180000 | 200 | true | [180000] | early first-stop departure replaced by its scheduled time |
| index 0, scheduled T, time T−40000 | index 1, time T+180000 | 200 | false | [220000] | actual departure used |
| index 0, scheduled T, time T+30000 | index 1, time T+180000 | 200 | true | [150000] | late departures are never replaced |
| index 1, scheduled T, time T−40000 | index 2, time T+180000 | 200 | true | [220000] | the replacement applies to index 0 only |
| index 1, time T | index 2, time T+1000 | 200 | true | [1000] | 200 m/s, yet no speed limit on a single segment |

#### AT-TT-017 — Travel times of a three-segment stop path

- Covers: TT-040, TT-043, TT-044, TT-045
- Source: derived

Given a departure `a` at stop path index 1 at time T
And an arrival `b` at stop path index 2 at time T+90000 with `stopPathLength` 600.0
And, in `b`'s vehicle-trip group, Matches at stop path index 2 with (time, distance) = (T+20000, 150.0) and (T+58400, 450.0)
And in the same group a Match at stop path index 1 at T−5000 and a Match at stop path index 3 at T+95000
When the travel times for the pair are computed
Then the result is [26400, 25600, 38000]

Working: n = trunc(600/250 + 1) = 3, segment length 200. Match points:
(T, 0), (T+20000, 150), (T+58400, 450), (T+90000, 600); the index-1 Match is
skipped and the index-3 Match ends the scan. First pair: both in segment 0.
Second pair: segments 0 and 2, speed 300 m / 38400 ms = 0.0078125 m/ms; first
vertex (200 m) crossed at T+20000 + 50/0.0078125 = T+26400; second vertex at
T+26400 + 200/0.0078125 = T+52000. Third pair: both in segment 2
((600 − 0.0000001)/200 truncates to 2). Vertex times T, T+26400, T+52000,
T+90000. Speeds 7.6, 7.8 and 5.3 m/s are within the limits.

#### AT-TT-018 — Speed limits on a multi-segment stop path

- Covers: TT-045
- Source: derived

Given the same `a` as AT-TT-017 and an arrival `b` at T+60000 with `stopPathLength` 600.0
And Matches at stop path index 2 at (T+2000, 150.0) and (T+4400, 450.0)

| `minSegmentSpeedMps` | `maxSegmentSpeedMps` | Result |
|---|---|---|
| 0.0 | 27.0 | [7407, 7407, 56000] |
| 5.0 | 27.0 | [7407, 7407, 40000] |

Working: speed between the Matches 300/2400 = 0.125 m/ms; vertices at
T+2000 + 50/0.125 = T+2400 and T+2400 + 200/0.125 = T+4000. Raw segment times
[2400, 1600, 56000], speeds 83.3, 125 and 3.57 m/s. Above 27 m/s:
trunc(200 × 1000 / 27) = 7407. Below 5 m/s: trunc(200 × 1000 / 5) = 40000.

#### AT-TT-019 — Samples that cannot be used

- Covers: TT-025, TT-044, TT-061
- Source: derived

Given `a` and `b` as in AT-TT-017 (`b` at T+90000, length 600.0)

| Matches at stop path index 2 | Result of the computation | Consequence |
|---|---|---|
| (T+20000, 150.0), (T+36000, 400.0) | [23200, 66800] — two elements | stored, but ignored at aggregation because three are expected |
| (T−1000, 150.0) | no result (the Match is earlier than the departure) | pair dropped |
| (T+95000, 550.0) | no result (the Match is later than the arrival, so time goes backwards at the last pair) | pair dropped |

Working for the first row: the second Match lies exactly on the vertex at 400 m.
As the later point of its pair it falls in segment 1
((400 − 0.0000001)/200), as the earlier point of the next pair in segment 2
(400/200), so only the vertex at 200 m gets a crossing time:
T+20000 + 50/(250/16000) = T+23200.

#### AT-TT-030 — Vertex times use a 32-bit speed and truncate at every vertex

- Covers: TT-044, TT-045
- Source: derived (32-bit and 64-bit floating-point arithmetic of TT-044)

Given a departure `a` at stop path index 1 at time T
And an arrival `b` at stop path index 2 at time T+87500 with `stopPathLength` 600.0
And, in `b`'s vehicle-trip group, Matches at stop path index 2 with (time, distance) = (T+20000, 150.0) and (T+57500, 450.0)
When the travel times for the pair are computed
Then the result is [26249, 24999, 36252]

Working: n = 3, segment length 200. Second pair of match points: segments 0
and 2. Distance difference 300.0 (32-bit); time difference 37500, exactly
representable as a 32-bit float; the 32-bit quotient 300.0 / 37500.0 is
0.00800000037997961 (the 32-bit float nearest 0.008). First vertex:
50 / 0.00800000037997961 = 6249.9997, truncated to 6249, so T+26249. Second
vertex: T+26249 + 200 / 0.00800000037997961 = T+26249 + 24999.9988 =
T+51248.9988, truncated to T+51248. Vertex times T, T+26249, T+51248,
T+87500. Speeds 7.6, 8.0 and 5.5 m/s are within the limits.

With `speed` computed in 64 bits (0.008) the vertices would be at T+26250 and
T+51250 and the result [26250, 25000, 36250]; that is not what Java stores.

#### AT-TT-020 — Averaging travel-time samples

- Covers: TT-061, TT-064
- Source: derived

| Current stop path length | Samples for the key | Averaged travel times | Working |
|---|---|---|---|
| 180 (n = 1) | [60000], [62000], [200000], [30000, 31000] | [61000] | the two-element sample is ignored; filteredMean([60000, 62000, 200000], 0.7): mean 107333, 200000 removed (delta 92667, fraction 0.54), mean of the rest 61000 |
| 600 (n = 3) | [26400, 25600, 38000], [26000, 26000, 40000] | [26200, 25800, 39000] | per-segment means of two values |
| 600 (n = 3) | [95000] | [] (not valid) | no sample has three elements |
| 180 (n = 1) | none (only stop-time samples exist) | [] (not valid) | |

#### AT-TT-021 — Averaging stop-time samples

- Covers: TT-027, TT-062, TT-064
- Source: derived

| Stop path index | Samples | Averaged stop time | Working |
|---|---|---|---|
| 0 | [40000, 50000, 60000] | 25000 | biasedFilteredMean = 35000 (AT-TT-003 d); minus 10000 |
| 0 | [30000, 50000] | 30000 | two values: mean 40000; minus 10000 |
| 0 | [0, 0, 0] | 0 | mean 0, sd 0; 0 − 10000 clamped to 0 |
| 0 | [5000] | 0 | 5000 − 10000 clamped to 0 |
| 3 | [20000, 22000, 24000, 90000] | 22000 | mean 39000; 90000 removed (delta 51000, fraction 0.43); mean 66000/3 = 22000; nothing more removed |
| 3 | [25000] | 25000 | |
| 3 | none | −1 (not valid) | |

#### AT-TT-022 — History that no longer fits the configuration is discarded

- Covers: TT-060
- Source: derived

Given the active configuration has trip `T1` with stop paths to stops `A`, `B`, `C` (indexes 0, 1, 2)

| Sample key (trip, index, stop) | Used? |
|---|---|
| (`T1`, 1, `B`) | yes |
| (`T9`, 1, `B`) — no such trip | no |
| (`T1`, 3, `D`) — index beyond the trip | no |
| (`T1`, 1, `X`) — stop at index 1 is now `B` | no |

Note: for the last two rows the Java job can hang while it logs the error (Quirk under TT-060); "not used" is the required result.

#### AT-TT-023 — Choosing the donor trip and the HowSet

- Covers: TT-070, TT-074
- Source: derived

Given trip pattern `P` and, filed under (`P`, stop path index 2), travel time info records for
trip `A` (service `WK`, start time 28800), trip `B` (service `WK`, start time 32400) and trip `C` (service `SAT`, start time 30000)

| Trip needing travel times (pattern `P`, index 2) | Chosen record | HowSet | Working |
|---|---|---|---|
| `A` itself | `A` | `AVL` | difference 0 |
| service `WK`, start 30000 | `A` | `TRIP` | differences 1200 (`A`), 2400 (`B`); `C` not considered |
| service `WK`, start 31000 | `B` | `TRIP` | 2200 (`A`), 1400 (`B`) |
| service `WK`, start 30600 | `A` or `B` (not defined which) | `TRIP` | both 1800 |
| another trip, service `WK`, start 28800 | `A` | `AVL` | difference 0 although it is a different trip |
| service `SUN`, start 30000 | `C` | `SERVC` | no `SUN` record; differences 1200, 2400, 0 |
| service `SUN`, start 29000 | `A` | `SERVC` | differences 200, 3400, 1000 |
| any trip, pattern `P`, index 1 (no records filed) | none | row copied (TT-073) | |
| any trip of another pattern | none | row copied (TT-073) | |

#### AT-TT-024 — Time-of-day difference

- Covers: TT-071
- Source: derived

| t1 (s) | t2 (s) | Result |
|---|---|---|
| 28800 | 30000 | 1200 |
| 82800 | 3600 | 7200 (86400 − 79200) |
| 0 | 43200 | 43200 |
| 0 | 43201 | 43199 |
| 1000 | 90000 | −2600 (86400 − 89000; the quirk of TT-071) |

#### AT-TT-025 — Building the new stop path row

- Covers: TT-072, TT-073
- Source: derived

Given the new revision is 8 and trip `T` (configRev 5) currently has, for stop path index 2 (stop path ID `B_to_C`), a row with `travelTimesMsec` [70000], `stopTimeMsec` 15000, `travelTimeSegmentLength` 180.0, `howSet` `SCHED`, `travelTimesRev` 7

| Chosen record | New row: `travelTimesMsec` | `stopTimeMsec` | `howSet` |
|---|---|---|---|
| travel times [61000], stop time 22000, HowSet `AVL` | [61000] | 22000 | `AVL` |
| travel times [61000], stop time −1, HowSet `AVL` | [61000] | 15000 | `AVL` |
| travel times [], stop time 22000, HowSet `TRIP` | [70000] | 22000 | `TRIP` |
| none | [70000] | 15000 | `SCHED` |

And in every case the new row has `configRev` 5, `travelTimesRev` 8, `stopPathId` `B_to_C` and `daysOfWeekOverride` −1 (in the "none" case `configRev` and `daysOfWeekOverride` are copied from the current row, which has 5 and −1)
And the row with `travelTimesRev` 7 is unchanged.

Note: for the second and third rows the Java job can hang while it logs the fallback (Quirk under TT-060); the values shown are the required result.

#### AT-TT-026 — A run creates and activates the next revision

- Covers: TT-004, TT-010, TT-011, TT-063, TT-080, TT-081, TT-082, TT-083, TT-084, TT-085
- Source: derived; the equality rules are also exercised by the existing tests `transitclock/src/test/java/org/transitclock/db/structs/TravelTimesForTripTest.java` `equalsIgnoresTripCreatedForId()` and `TravelTimesForStopPathTest.java` `equalsMatchesOnAllFields()`

Given `ActiveRevisions` is (configRev 5, travelTimesRev 7)
And configRev 5 has trip pattern `P` with three stop paths and trips `T1` (start 28800), `T2` (start 32400) and `T3` (start 36000), all with service `WK`, each referencing schedule-based travel times of revision 7 that are equal from trip to trip
And the window contains Matches and ArrivalDepartures for `T1` only, giving valid travel times and stop times for stop path indexes 1 and 2
When `UpdateTravelTimes` runs over the window
Then `ActiveRevisions` is (configRev 5, travelTimesRev 8)
And every one of `T1`, `T2`, `T3` references a `TravelTimesForTrip` with `travelTimesRev` 8, `configRev` 5 and `tripPatternId` `P`
And `T1`'s rows for indexes 1 and 2 have `howSet` `AVL`, and `T2`'s and `T3`'s have `howSet` `TRIP` with the same travel and stop times as `T1`'s
And `T2` and `T3` reference the *same* `TravelTimesForTrip` row (property: one row, whose `tripCreatedForId` is `T2` or `T3`)
And the `TravelTimesForTrip` and `TravelTimesForStopPath` rows of revision 7 still exist.

Note: if the history of `T1` also gives stop path 0 a stop time without travel times (an on-time first departure does), the Java job can hang before it finishes (Quirk under TT-060); the result above is the required one.

#### AT-TT-027 — A window without Matches changes nothing

- Covers: TT-005, TT-010
- Source: derived

Given `ActiveRevisions` is (configRev 5, travelTimesRev 7)
And the window contains ArrivalDepartures but no Match with `atStop = false`
When `UpdateTravelTimes` runs over the window
Then `ActiveRevisions` is still (configRev 5, travelTimesRev 7)
And no `TravelTimesForTrip` or `TravelTimesForStopPath` row has been added
And the exit status is 0.

#### AT-TT-028 — A failed run leaves no trace

- Covers: TT-004
- Source: derived (property)

Given `ActiveRevisions` is (configRev 5, travelTimesRev 7) and a window with usable history
When `UpdateTravelTimes` fails after building the new rows but before the commit
Then `ActiveRevisions` is still (configRev 5, travelTimesRev 7)
And no row with `travelTimesRev` 8 exists
And every trip still references its revision-7 travel times.

#### AT-TT-029 — Paging does not change the result

- Covers: TT-012
- Source: derived (property)

Given the database and window of AT-TT-026
When `UpdateTravelTimes` runs with `transitclock.updates.pageSize = 2`
Then the rows written are the same as with the default page size of 50000.

### 6.3 `ScheduleGenerator`

#### AT-TT-040 — Command-line handling

- Covers: TT-120, TT-121
- Source: derived

`OK` stands for `-gtfsDirectoryName /gtfs -b 06-20-2016 -f 0.2` with `transitclock.core.agencyId` set.

| Command line | Outcome |
|---|---|
| `OK` | runs with allowableFromMean 900 s, allowableFromOriginal 1800 s, allowableEarly 60 s, allowableLate 300 s, first stops not updated, window ending now |
| `OK -e 06-22-2016` | window ends at the start of 22 June 2016 plus 24 hours |
| `OK -allowableEarly 1.5 -allowableLate 0.99` | allowableEarly 90 s, allowableLate 59 s (59.4 truncated) |
| `OK -updateFirstStopOfTrip` | first stops are updated |
| `-b 06-20-2016 -f 0.2` | usage printed, exit status 0 |
| `-h` | usage printed, exit status 0 |
| `OK` with `-f 0.6` instead | message on standard error, exit status −1 |
| `OK` with `-f abc` instead | message on standard error, exit status −1 |
| `OK` with `-b` set to a date after today | message on standard error, exit status −1 |
| `OK -allowableFromMean ten` | message on standard error, exit status −1 |
| `OK` with `-f NaN` instead | error, non-zero exit status, no output file (Java runs and exits with status 0) |
| `OK -e 06-19-2016` | error, non-zero exit status, no output file (Java runs and exits with status 0) |
| `OK`, with `agency.txt` or `stop_times.txt` missing from `/gtfs` or holding only a header | error, non-zero exit status, no output file (Java ends with an uncaught error and status 1; for `stop_times.txt` it does so after writing output files that hold only a header) |

#### AT-TT-041 — Detecting that `stop_times.txt` needs sorting

- Covers: TT-123
- Source: derived

| Rows in file order (trip, stop_sequence) | Order problem? | Row order used |
|---|---|---|
| (T1,1) (T1,2) (T2,1) (T2,2) | no | as in the file |
| (T2,1) (T2,2) (T1,1) (T1,2) | no | as in the file |
| (T1,1) (T2,1) (T1,2) (T2,2) | yes — in Java found at (T2,2), which follows a row of another trip; with the correction already at (T1,2) | (T1,1) (T1,2) (T2,1) (T2,2) |
| (T2,1) (T1,2) (T1,1) | yes — sequence decreases within T1 | (T1,1) (T1,2) (T2,1) |
| (T1,2) (T1,1) (T2,1) | Java: no (T1 is not yet seen at the second row). With the correction of TT-123: yes | Java: as in the file. Corrected: (T1,1) (T1,2) (T2,1) |
| (T1,1) (T2,1) (T1,2) | Java: no. With the correction of TT-123: yes | Java: as in the file. Corrected: (T1,1) (T1,2) (T2,1) |

#### AT-TT-042 — Statistics for one trip and stop

- Covers: TT-129
- Source: derived

With `allowableFromMean` = 900 unless stated, and `allowableFromOriginal` as given:

| Observed times X | Original time | allowableFromOriginal | Filtered F | mean | standardDeviation | min, max |
|---|---|---|---|---|---|---|
| [28800, 28860, 28920] | 28800 | 1800 | all three | 28860 | 60 | 28800, 28920 |
| [28800, 28860, 28920, 32000] | 28800 | 1800 | [28800, 28860, 28920] | 28860 | ≈ 963.295 | 28800, 28920 |
| [28800, 29000] | 28800 | 100 | [28800] | 28800 | +infinity | 28800, 28800 |
| [28800] | 28800 | 1800 | [28800] | 28800 | NaN | 28800, 28800 |
| [28800, 28800, 40000] | 28800 | 1800 | empty: no statistics | | | |
| [28800] | no row in `stop_times.txt` (0 used) | 1800 | empty: no statistics | | | |

Working, row 2: unfiltered mean 118580/4 = 29645; 32000 is 2355 from it and is
removed, the others are 845, 785 and 725 away and stay. The standard deviation
is taken around 29645, not around 28860:
sqrt((845² + 785² + 725²)/2) = sqrt(927937.5) ≈ 963.295.
Row 3: unfiltered mean 28900; both values within 900 of it; 29000 is 200 from
the original time and is removed; the deviation of the single value 28800
around 28900 is sqrt(100²/0) = +infinity.
Row 5: unfiltered mean 32533.3; every value is more than 900 from it.

#### AT-TT-043 — Number of standard deviations and best value for a route

- Covers: TT-130, TT-131
- Source: derived

Given a route whose only (trip, stop) with departures has filtered values [28800, 28860, 28920] (mean 28860, standard deviation 60)

| desiredFractionEarly | k after five steps | Best value | Working |
|---|---|---|---|
| 0.2 | 0.96875 | 28802 | k = 1.0: threshold 28800, 0 of 3 early (0 < 0.2) → 0.5; threshold 28830, 1 of 3 early (0.333 ≥ 0.2) → 0.75; 28815, 0.333 → 0.875; 28807.5, 0.333 → 0.9375; 28803.75, 0.333 → 0.96875. 28860 − 60 × 0.96875 = 28801.875 → 28802 |
| 0.5 | 0.03125 | 28858 | 0 → 0.5; 0.333 < 0.5 → 0.25; 0.333 → 0.125; 0.333 → 0.0625; 0.333 → 0.03125. 28860 − 1.875 = 28858.125 → 28858 |
| 0.0 | 1.96875 | 28742 | no fraction is below 0.0, so k rises every step: 1.5, 1.75, 1.875, 1.9375, 1.96875. 28860 − 118.125 = 28741.875 → 28742 |

#### AT-TT-044 — Best value with one observation or an infinite deviation

- Covers: TT-130, TT-131
- Source: derived

| Route's statistics | k | Best value |
|---|---|---|
| a single (trip, stop) with filtered values [28800], mean 28800, standard deviation NaN | 1.96875 (no record has two values) | 28800 |
| a single (trip, stop) with filtered values [28800], mean 28800, standard deviation +infinity (row 3 of AT-TT-042) | 1.96875 | 0 (the quirk of TT-129) |

#### AT-TT-045 — New arrival and departure times of a row

- Covers: TT-132
- Source: derived

Given trip `T1` with rows, in map order, `S1` (arrival 28800, departure 28800) and `S2` (arrival 29100, departure 29130)
And best values: `S1` departure 28802, no `S1` arrival statistics; `S2` arrival 29130, `S2` departure 29110

| `-updateFirstStopOfTrip` | Row | New arrival | New departure | Working |
|---|---|---|---|---|
| absent | `S1` | 28800 | 28800 | first row of the trip: original times |
| absent | `S2` | 29120 | 29120 | 29130 > 29110, so both become (29130 + 29110)/2 |
| present | `S1` | 28800 | 28802 | no arrival statistics: original arrival; departure revised |
| present | `S2` | 29120 | 29120 | as above |

#### AT-TT-046 — Lines of the two output files

- Covers: TT-133, TT-134
- Source: derived

| Row values | Line in `stop_times.txt_new` | Line in `stop_times.txt_extended` |
|---|---|---|
| trip `T1`; new arrival 29120, new departure 29120; stop `S2`; sequence 2; no headsign; pickup `0`; drop-off `0`; shape distance 1234.5; arrival statistics: original 29100, min 29100, max 29160, deviation 30.0, 3 values; departure statistics: original 29130, min 29100, max 29120, deviation 10.0, 3 values | `T1,08:05:20,08:05:20,   S2, 2,,0,0,1234.50` | `T1,08:05:20,08:05:20,   S2, 2,,0,0,1234.50, 08:05:00,08:05:00,08:06:00, 30.00, 3, 08:05:30,08:05:00,08:05:20, 10.00, 3` |
| trip `T1`; arrival 28800, departure 28800; stop `S1`; sequence 1; no headsign; pickup `0`; drop-off `0`; no shape distance; no statistics of either kind | `T1,08:00:00,08:00:00,   S1, 1,,0,0,` | `T1,08:00:00,08:00:00,   S1, 1,,0,0,, 08:00:00,        ,        ,   NaN, 0, 08:00:00,        ,        ,   NaN, 0` |
| trip `LONGTRIP`; arrival 87000, departure 87030; stop `1234567`; sequence 12; headsign `Downtown`; no pickup or drop-off; shape distance 12.5 | `LONGTRIP,24:10:00,24:10:30,1234567,12,Downtown,,, 12.50` | (not shown) |

Each run of blanks between two commas in the second row is eight spaces.

#### AT-TT-047 — Times of a frequency-based trip are relative to its terminal departure

- Covers: TT-124, TT-126, TT-127
- Source: derived

Given trip `F1` is listed in `frequencies.txt` and the agency time zone is `America/New_York`
And the departures pass reads these rows in this order, all for trip `F1`, block `B1`, on 2016-06-20:

| # | Vehicle | Stop path index | Stop | Local time | Result |
|---|---|---|---|---|---|
| 1 | `V1` | 0 | `S1` | 08:00:00 | terminal departure for (`V1`, `B1`, day 172) = 28800; stored value for (`F1`, `S1`): 0 |
| 2 | `V1` | 2 | `S3` | 08:10:00 | stored value for (`F1`, `S3`): 600 |
| 3 | `V2` | 2 | `S3` | 08:12:00 | discarded: no terminal departure for (`V2`, `B1`, day 172) |
| 4 | `V1` | 0 | `S1` | 09:00:00 | terminal departure becomes 32400; stored value for (`F1`, `S1`): 0 |
| 5 | `V1` | 3 | `S4` | 08:20:00 | discarded: terminal departure 32400 is later than the row's 30000 |

Working, row 5: 08:20:00 is 30000 s; the table now holds 32400 (row 4), which is
greater, so the row is dropped although it belongs to the 08:00 run. This is
the Java result; the Quirk under TT-127 governs what a reimplementation does
instead.

#### AT-TT-048 — On-time summary

- Covers: TT-135
- Source: derived

Given `allowableEarly` = 60 s and `allowableLate` = 300 s
And trip `T1` with rows `S1` then `S2` in map order
And `S1` departure statistics: unfiltered values [28790, 28800, 28860, 29200], original departure 28800, best value 28802
And `S2` arrival statistics: unfiltered values [29000, 29100], original arrival 29100, best value 29050
When the summary is computed
Then for the original schedule: 6 data points, 1 early, 1 late, 66.67 % on time
And for the new schedule: 6 data points, 0 early, 1 late, 83.33 % on time

Working: `S1` is not the last row of its trip, so departures are used; against
28800 nothing is before 28740 and 29200 is after 29100 (late); against 28802
nothing is before 28742 and 29200 is after 29102 (late). `S2` is the last row,
so arrivals are used; against 29100 the value 29000 is before 29040 (early);
against 29050 nothing is before 28990 or after 29350.
The statistics records are supplied to the summary step directly; the best
values are inputs of this test, not results of TT-131.

#### AT-TT-049 — The number of standard deviations is found per route

- Covers: TT-128, TT-130, TT-131
- Source: derived

Given `desiredFractionEarly` = 0.2
And route `R1` whose only departure statistics have filtered values [28800, 28860, 28920] (mean 28860, standard deviation 60)
And route `R2` whose only departure statistics have filtered values [36000, 36000, 36000, 36120] (mean 36030, standard deviation 60)
When the departure statistics of both routes are processed
Then the best value for `R1` is 28802 and for `R2` is 36002

Working: `R1` as in AT-TT-043, k = 0.96875. `R2`: standard deviation
sqrt((3 × 30² + 90²)/3) = sqrt(3600) = 60. k = 1.0: threshold 35970, 0 of 4
early → 0.5; threshold 36000, 0 of 4 (the comparison is strict) → 0.25;
threshold 36015, 3 of 4 (0.75 ≥ 0.2) → 0.375; 36007.5, 0.75 → 0.4375;
36003.75, 0.75 → 0.46875. 36030 − 60 × 0.46875 = 36001.875 → 36002. (Pooling
the two routes would give k = 0.46875 for both and 28832 for `R1`.)

### 6.4 Prediction accuracy

#### AT-TT-060 — Stops sampled per route and direction

- Covers: TT-172
- Source: derived (second row is a property, because the choice is random)

Given `transitclock.predAccuracy.stopsPerTrip = 5`
And route `R1` has, for direction `0`, trip patterns with 4 and with 3 stop paths, and for direction `1` a trip pattern with 20 stop paths, no stop repeated

| Direction | Stops sampled |
|---|---|
| `0` | the 4 stop IDs of the 4-stop pattern, in order |
| `1` | 5 distinct stop IDs, all from the 20-stop pattern |

And with `transitclock.predAccuracy.maxRandomStopSelectionsPerTrip = 3`, direction `1` yields between 1 and 3 distinct stop IDs.

#### AT-TT-061 — Only predictions within the horizon are remembered

- Covers: TT-174, TT-175
- Source: derived

Given `transitclock.predAccuracy.maxPredTimeMinutes = 15` and the Core system time is 2016-06-20T16:00:00.000Z

| Predicted time | Stored as pending? |
|---|---|
| 2016-06-20T16:10:00.000Z | yes |
| 2016-06-20T16:15:00.000Z | yes |
| 2016-06-20T16:15:00.001Z | no |
| 2016-06-20T15:59:00.000Z | yes |

And sampling the same prediction in two consecutive cycles leaves two pending predictions under its key, with different read times.
And storing a pending prediction queues no `PredictionAccuracy` row.

#### AT-TT-062 — Matching an arrival or departure to a pending prediction

- Covers: TT-176
- Source: derived

Given the default limits (lateness 1 500 000 ms, earliness 900 000 ms)
And one pending prediction: vehicle `V1`, direction `0`, stop `S1`, trip `T1`, arrival, predicted time P = 2016-06-20T16:10:00.000Z

| Event | Matches? |
|---|---|
| arrival of `V1`, direction `0`, stop `S1`, trip `T1`, at P+90000 | yes |
| departure, otherwise the same | no |
| arrival of `V2`, otherwise the same | no |
| arrival with direction `1`, otherwise the same | no |
| arrival at stop `S2`, otherwise the same | no |
| arrival on trip `T2` whose trip short name is `T1`, at P+90000 | yes |
| arrival on trip `T2` whose trip short name is `X`, at P+90000 | no |
| arrival, trip `T1`, at P+1500000 | yes |
| arrival, trip `T1`, at P+1500001 | no |
| arrival, trip `T1`, at P−900000 | yes |
| arrival, trip `T1`, at P−900001 | no |

And after a matching event the pending prediction is gone; after a non-matching event it is still pending.

#### AT-TT-063 — The row written for a matched prediction

- Covers: TT-173, TT-177
- Source: derived

Given route `R1` has short name `5A`
And a pending prediction sampled from TransitClock's own predictions: route `R1`, direction `0`, stop `S1`, trip `T1`, vehicle `V1`, arrival, not affected by a wait stop, predicted time 2016-06-20T16:10:00.000Z, read time 2016-06-20T16:04:00.000Z
When `V1` arrives at `S1` on trip `T1`, direction `0`, at 2016-06-20T16:11:30.000Z
Then one `PredictionAccuracy` row is queued with
`routeId` `R1`, `routeShortName` `5A`, `directionId` `0`, `stopId` `S1`, `tripId` `T1`, `vehicleId` `V1`,
`arrivalDepartureTime` 2016-06-20T16:11:30.000Z, `predictedTime` 2016-06-20T16:10:00.000Z, `predictionReadTime` 2016-06-20T16:04:00.000Z,
`predictionAccuracyMsecs` 90000, `predictionSource` `TransitClock`, `affectedByWaitStop` false

Working: 16:11:30 − 16:10:00 = +90 000 ms (arrived later than predicted). The
prediction length, not stored, is 16:10:00 − 16:04:00 = 360 000 ms.

And had the arrival been at 2016-06-20T16:09:15.000Z, `predictionAccuracyMsecs` would be −45000.

- And, for the terminal filter: a stop holds, for the sampled route and
  direction, an arrival prediction of vehicle `V1` with `atEndOfTrip` true at
  +300 s and a departure prediction of vehicle `V2` with `atEndOfTrip` false at
  +480 s. The sampled predictions depend on the trip headsigns and on
  `transitclock.prediction.returnArrivalPredictionForEndOfTrip`:

  | Headsigns of the two trips | Parameter | Sampled |
  |---|---|---|
  | different | false | `V2` only (observed) |
  | different | true | `V1` and `V2` (observed) |
  | the same | false | `V1` and `V2` (observed) |
  | the same | true | `V1` and `V2` |

#### AT-TT-064 — One event settles every matching pending prediction

- Covers: TT-174, TT-176
- Source: derived

Given three pending predictions under key (`V1`, `0`, `S1`), all for trip `T1`:
an arrival predicted for 16:10:00Z read at 16:00:00Z, an arrival predicted for 16:10:20Z read at 16:04:00Z, and a departure predicted for 16:10:40Z read at 16:04:00Z (all 2016-06-20)
When `V1` arrives at `S1` on `T1`, direction `0`, at 16:11:00Z
Then two rows are queued, with `predictionAccuracyMsecs` 60000 and 40000
And only the departure prediction is still pending.

#### AT-TT-065 — Stale pending predictions are written off

- Covers: TT-178
- Source: derived

Given `transitclock.predAccuracy.maxPredStalenessMinutes = 15`
And a pending prediction with predicted time P = 2016-06-20T16:10:00.000Z

| Core system time when the cycle ends | Outcome |
|---|---|
| P+900000 (16:25:00.000Z) | still pending |
| P+900001 | removed; one row queued with `arrivalDepartureTime` null and `predictionAccuracyMsecs` 0, other columns as in AT-TT-063 |

#### AT-TT-066 — Prediction length of a stored row

- Covers: TT-177
- Source: existing test `transitclock/src/test/java/org/transitclock/db/structs/PredictionAccuracyTest.java` `getPredictionLengthMsecsIsPredictedMinusRead()`, `getPredictionLengthMsecsCanBeNegative()`

| `predictedTime` (epoch ms) | `predictionReadTime` (epoch ms) | Prediction length (ms) |
|---|---|---|
| 10000 | 3000 | 7000 |
| 3000 | 10000 | −7000 |

#### AT-TT-067 — A failing cycle does not stop the module

- Covers: TT-171
- Source: derived (property)

Given a prediction accuracy module whose sampling step fails in one cycle with an error the step does not catch itself (a failure to read the external feed is caught inside the step, TT-201, and is not such an error)
When the polling interval has passed again
Then the next cycle runs and samples normally.

#### AT-TT-068 — Nothing is measured when no module is configured

- Covers: TT-170
- Source: derived (property)

Given `transitclock.modules.optionalModulesList` names no prediction accuracy module
When Core generates predictions and vehicles arrive at and depart from stops
Then no `PredictionAccuracy` row is queued.

#### AT-TT-070 — GTFS-realtime feed with absolute times

- Covers: TT-200, TT-202, TT-203, TT-204, TT-205, TT-206
- Source: derived

Given the configuration has trip `G1` on route `R1` with direction `1` and four stop paths with GTFS stop sequences 1, 2, 3, 4 leading to stops `A`, `B`, `C`, `D`, each with a schedule time entry
And `transitclock.predAccuracy.maxPredTimeMinutes = 15` and the Core system time is 2016-06-20T15:51:00Z
And the feed has `header.timestamp` 1466437800 and one entity with `trip_update`:
`trip.trip_id` `G1`, `trip.direction_id` 0, `vehicle.id` `V9`, `timestamp` 1466437860, and two stop time updates:
{`stop_sequence` 2, `arrival.time` 1466438400, `departure.time` 1466438430} and {`stop_sequence` 4, `arrival.time` 1466438700}
When the module runs a cycle
Then exactly these pending predictions are stored, each with route `R1`, direction `1`, trip `G1`, vehicle `V9`, read time 1466437860000, source `GTFS-rt`, affected by wait stop false:

| Stop | Kind | Predicted time (epoch ms) |
|---|---|---|
| `B` | arrival | 1466438400000 |
| `B` | departure | 1466438430000 |
| `C` | arrival | 1466438400000 |
| `C` | departure | 1466438430000 |
| `D` | arrival | 1466438700000 |

Working: the direction comes from the configured trip (`1`), not from the feed
(0). The read time is the trip update's own timestamp. The first update is
located at index 1 and propagates to index 2, stopping at index 3 because the
second update names sequence 4; with absolute times `C` receives `B`'s times
(quirk (a) of TT-205). The second update is last, so it runs to the end of the
trip. All times are after the read time and at most 840 s ahead of the Core
time.

#### AT-TT-071 — GTFS-realtime feed with delays

- Covers: TT-204, TT-205
- Source: derived

Given trip `G1` as in AT-TT-070 with schedule time entries `B` (arrival 57570, departure 57600), `C` (arrival 57870, departure 57900), `D` (arrival 58200, no departure)
And the process time zone is `America/New_York`, the wall clock and the Core system time are 2016-06-20T15:50:00.250-04:00, and `transitclock.predAccuracy.maxPredTimeMinutes = 30`
And the feed has `header.timestamp` 1466452200 (2016-06-20T19:50:00Z) and one `trip_update` for `G1`, vehicle `V9`, without a timestamp, with the single stop time update {`stop_sequence` 2, `arrival.delay` 120}
When the module runs a cycle
Then three arrival pending predictions are stored, with read time 1466452200000:

| Stop | Predicted time | Working |
|---|---|---|
| `B` | 2016-06-20T16:02:00.250-04:00 (epoch ms 1466452920250) | midnight + (120 + 57600) s; the scheduled *departure* is used |
| `C` | 2016-06-20T16:07:00.250-04:00 | midnight + (120 + 57900) s |
| `D` | 2016-06-20T16:12:00.250-04:00 | midnight + (120 + 58200) s; no scheduled departure, so the arrival is used |

The 250 ms in each result is the wall clock's millisecond part (quirk (b) of
TT-205); a reimplementation that drops it is acceptable.

#### AT-TT-072 — GTFS-realtime updates that yield nothing

- Covers: TT-201, TT-202, TT-203, TT-206
- Source: derived

Given trip `G1` as in AT-TT-070 and a trip update with timestamp 1466437860

| Feed content | Pending predictions stored |
|---|---|
| the feed URL returns bytes that are not a `FeedMessage` | none; the cycle completes |
| an entity with only a `vehicle` position | none |
| `trip.trip_id` `NOPE` (not in the configuration) | none |
| a stop time update with `stop_sequence` 2 and neither `arrival` nor `departure` | none |
| a stop time update {`stop_sequence` 9, `stop_id` `B`, `arrival.time` 1466438400} | none (sequence 9 is not on the trip; the stop ID is not tried) |
| a stop time update {`stop_id` `B`, `arrival.time` 1466437860} as the only update | none (predicted time not after the read time), for `B`, `C` and `D` alike |
| a stop time update {`stop_sequence` 2, `arrival` present with neither `time` nor `delay`} and no trip-level `delay` | none |

#### AT-TT-073 — King County Metro stop ID translation

- Covers: TT-207
- Source: derived

| Input stop ID | `parseStopId` result |
|---|---|
| `100000456` | `456` |
| `10000123` | `123` |
| `1000789` | `789` |
| `10012` | `12` |
| `2345` | `2345` |
| `100` | (empty text) |

#### AT-TT-075 — NextBus request and response mapping

- Covers: TT-221, TT-222
- Source: derived

Given `transitclock.predAccuracy.nextBusAgencyIdForApi = sf-muni` and the default `externalPredictionApiUrl`
And route `R38` with short name `38`, whose chosen stops are `4567` and `4568` for direction `0`
And the configuration has trip `T77` with direction `0`
When a cycle requests predictions for the route
Then the URL requested is
`http://webservices.nextbus.com/service/publicXMLFeed?command=predictionsForMultiStops&a=sf-muni&stops=38|4567&stops=38|4568`

And given the response body

```xml
<body>
  <predictions stopTag="4567">
    <direction title="Outbound">
      <prediction epochTime="1466438400000" vehicle="5501" tripTag="T77" isDeparture="false" affectedByLayover="true"/>
      <prediction epochTime="1466438700000" vehicle="5502" tripTag="T99"/>
    </direction>
  </predictions>
</body>
```

Then two pending predictions are offered for storage, both with route `R38`, stop `4567` and source `NextBus`:

| Vehicle | Trip | Direction | Predicted time (epoch ms) | Is arrival | Affected by wait stop |
|---|---|---|---|---|---|
| `5501` | `T77` | `0` | 1466438400000 | true | true |
| `5502` | `T99` | null (no such trip) | 1466438700000 | false (`isDeparture` absent) | false |

## 7. Open questions

Everything tagged **Unverified** above, plus points that could not be settled
by reading the code:

1. **Lazy trip loading and the new revision (TT-086).** Whether a Core that is
   not restarted ends up using a mixture of revisions depends on which trips
   it had already loaded; inferred, not observed.
2. **`ActiveRevisions` when no row exists.** `ActiveRevisions.get(session)`
   creates and persists a default row (both revisions −1) when the table is
   empty; `UpdateTravelTimes` would then fail earlier, when it looks up the
   agency for configRev −1. Behaviour on an empty database was not traced
   further; see `01-domain-model-and-schema.md`.
3. **Locale of the date arguments (TT-002, TT-120).** The first format tried
   is the JVM locale's short date format, so what is accepted besides
   `MM-dd-yyyy` depends on the locale. Only `MM-dd-yyyy` should be relied on.
4. **Decimal separator in `stop_times.txt_extended` (TT-133, TT-134).** The
   two-decimal format uses the JVM default locale; in a locale with a decimal
   comma the standard deviation and `shape_dist_traveled` columns would contain
   commas and break the column layout. Not observed; a reimplementation should
   always write a period.
5. **Thread-safety failures in the pending prediction store (TT-179).** The
   concurrent-modification risk is evident from the code; whether it occurs in
   practice (and whether it has ever lost AVL reports, since the failure would
   surface on the AVL processing thread) is not known.
6. **Three-hour day shift versus the service day (TT-013).** Other parts of
    the system decide the service day differently (see `06-matching.md` and
    `03-utilities.md`). Whether the three-hour rule ever splits real trips for
    agencies with service past 03:00 was not checked against data.
