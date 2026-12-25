# 08 — Prediction generation

> **Tie-breaker.** Where this section and the Java code disagree, the Java code
> decides, except where the section states a departure on purpose. See
> [00-conventions.md](00-conventions.md#the-tie-breaker-the-java-decides).

## 1. Scope

This section specifies how TransitClock turns a vehicle's current position on
its assignment into a list of arrival and departure predictions, how those
predictions are held in memory for clients, and the history caches and optional
algorithms that can replace the default travel-time and dwell-time estimates.

Derived from (paths relative to `transitclock/src/main/java/org/transitclock/`):

- `core/PredictionGenerator.java`, `core/PredictionGeneratorDefaultImpl.java`,
  `core/PredictionGeneratorFactory.java`
- `core/TravelTimes.java`, `core/TravelTimeDetails.java`, `core/DwellTimeDetails.java`
- `core/predictiongenerator/**` (kalman, scheduled, frequency, lastvehicle, bias,
  datafilter, performance)
- `core/schedBasedPreds/SchedBasedPredsModule.java`
- `core/dataCache/**` except `VehicleStateManager`, `VehicleDataCache`,
  `HoldingTimeCache*` and `ArrivalDeparturesToProcessHoldingTimesFor`
- `ipc/data/IpcPredictionsForRouteStopDest.java` (only the list-maintenance
  methods that `PredictionDataCache` relies on)
- `core/MatchProcessor.java` `processPredictions()` (the caller)

Left to other sections:

| Topic | Section |
|---|---|
| How the match (trip, stop path, distance along it) is produced; `VehicleState`; "delayed" detection; real-time schedule adherence and the effective schedule difference | `06-matching.md` |
| When arrival and departure events are created; headways; holding-time generators and the holding-time cache | `07-arrivals-departures-headways-holding.md` |
| Offline computation of `TravelTimesForStopPath` revisions; prediction-accuracy measurement | `09-travel-times-and-prediction-accuracy.md` |
| Field list and serialization of the prediction wire object; the RMI prediction, cache-query and prediction-analysis services | `10-service-interfaces.md` |
| The `Prediction`, `PredictionForStopPath`, `PredictionEvent`, `TravelTimesForStopPath`, `StopPath`, `Block`, `Trip` entities | `01-domain-model-and-schema.md` |
| Order in which caches are reloaded at startup; the system clock ("system time") in live and playback modes; the asynchronous database writer | `02-configuration-and-runtime.md` |
| `Time.getEpochTime`, `Geo.distance` | `03-utilities.md` |
| `Statistics.filteredMean` | `09-travel-times-and-prediction-accuracy.md` |
| `Indices` navigation and `SpatialMatch.lessThan` (restated here only as far as the walk needs them) | `06-matching.md`, "Indices" |
| The timeout module that calls the schedule-based timeout check | `06-matching.md`, "Timeouts" |

## 2. Concepts

- **Block, trip, stop path.** A block is the ordered list of trips one vehicle
  runs in a day. A trip follows a trip pattern, which is an ordered list of
  *stop paths*. Stop path *i* is the geometry leading from stop *i−1* to stop
  *i* and ends at stop *i*; stop path 0 ends at the first stop of the trip.
  "The stop of a stop path" always means the stop at its end.
- **Indices.** A cursor `(block, tripIndex, stopPathIndex, segmentIndex)` into a
  block. *Incrementing the stop path* moves to the next stop path, rolling over
  to stop path 0 of the next trip after the last stop path of a trip, and
  resets `segmentIndex` to 0 (see PRED-030).
- **Match.** The vehicle's current position on its block: an Indices value, the
  distance travelled along the current stop path in metres, and the time of the
  AVL report it came from (`avlTime`, epoch ms). Produced by `06-matching.md`.
- **Travel times for a stop path.** Each trip carries, for every stop path, a
  `TravelTimesForStopPath` record with (a) a list of *travel-time segment*
  durations in ms that together cover the stop path in equal-length pieces, and
  (b) a *stop time* in ms: how long a vehicle is expected to dwell at the stop
  at the end of the stop path.
- **Wait stop.** A stop where the vehicle must not leave before the scheduled
  departure time (`StopPath.waitStop`). **Layover stop**: a stop where the
  driver takes a break (`StopPath.layoverStop`). The **break time** of a stop
  path is its configured break time in seconds if it is a layover stop, or
  `transitclock.core.defaultBreakTimeSec` (int, default 0, seconds) when the
  layover stop has none, and 0 when it is not a layover stop.
- **No-schedule (frequency-based) block or trip.** A trip defined by GTFS
  `frequencies.txt` without exact times. The vehicle loops over the same trip;
  the last stop of the trip is the same physical stop as the first.
- **Schedule-based AVL report.** A synthetic vehicle-location report whose
  assignment type is `BLOCK_FOR_SCHED_BASED_PREDS`, created by the
  schedule-based predictions module (PRED-090) for a block that has no real
  vehicle.
- **System time.** The current time as the Core sees it: the wall clock in live
  operation, the time of the AVL data in playback (`02-configuration-and-runtime.md`).
- **Temporal difference.** A signed duration in ms; positive means early,
  negative means late. "Later than *n* seconds" means `−difference > n × 1000`;
  "earlier than *n* seconds" means `difference > n × 1000`; "within bounds
  (*e*, *l*)" means neither earlier than *e* nor later than *l*. The vehicle's
  real-time schedule adherence is a temporal difference in this sense.
- **Effective schedule difference** and **delay.** The effective schedule
  difference (`06-matching.md` MATCH-268) is the AVL time minus the scheduled
  time of the vehicle's current position, in ms. Its sign is the opposite of
  a temporal difference: **positive means late, negative means early**. The
  `delay` carried by every prediction (PRED-070) is that value in whole
  seconds, so a vehicle 6 minutes late has `delay = 360` and a vehicle
  14 min 57 s early has `delay = −897`.
- **Prediction horizon.** Prediction time minus AVL time.
- **Hook.** The default generator computes three quantities through
  overridable methods; alternative generators replace them:
  `travelTimeForPath(indices, avlReport, vehicleState)`,
  `stopTimeForPath(indices, avlReport, vehicleState)` and
  `travelTimeFromMatchToEndOfStopPath(avlReport, match)`. All return ms.

Java numeric conversions matter in this section. Converting a `double` to
`int` or `long` truncates toward zero, converts NaN to 0, and saturates at the
type's minimum or maximum. Integer division truncates toward zero. Where a
requirement says "truncated", this is what is meant. Narrowing a `long` to an
`int` is different: it keeps the low 32 bits, so an out-of-range value wraps
instead of saturating.

The numeric types are these, and a formula in this section is evaluated in
them, one operation at a time in the order written, unless it says otherwise.
Epoch times and the walk time are 64-bit integers (ms). Travel-time segment
durations, stop times, crow-flies times and the results of PRED-010, PRED-013,
PRED-014, PRED-017 and PRED-018 are 32-bit integers (ms). Stop-path lengths
and distances along a stop path are 64-bit floats (m). The three deadheading
parameters of PRED-010 are 32-bit floats, widened to 64-bit before use.
"Float" without a width means 64-bit. No requirement of sections 3.2 to 3.7
rounds to nearest: every conversion from floating point to an integer
truncates.

## 3. Requirements

### 3.1 Selecting and invoking the generator

**[PRED-001]** (Core) The system MUST have exactly one prediction generator per
process, chosen at first use by the class name in
`transitclock.core.predictionGeneratorClass` (string, default
`org.transitclock.core.PredictionGeneratorDefaultImpl`). The generator exposes
one operation: given a vehicle state, return the complete list of predictions
for that vehicle (possibly empty, never absent).
*Source: `core/PredictionGeneratorFactory.java` `getInstance()`; `core/PredictionGenerator.java`.*

**[PRED-002]** (Core) The values accepted for
`transitclock.core.predictionGeneratorClass` and the generator each selects are:

| Class name | Tier | Behavior |
|---|---|---|
| `org.transitclock.core.PredictionGeneratorDefaultImpl` | Core | §3.3–3.7 |
| `org.transitclock.core.predictiongenerator.lastvehicle.LastVehiclePredictionGeneratorImpl` | Extended | §3.15 |
| `org.transitclock.core.predictiongenerator.scheduled.average.HistoricalAveragePredictionGeneratorImpl` | Extended | §3.16 |
| `org.transitclock.core.predictiongenerator.scheduled.traveltime.kalman.KalmanPredictionGeneratorImpl` | Extended | §3.18 |
| `org.transitclock.core.predictiongenerator.scheduled.dwell.DwellTimePredictionGeneratorImpl` | Extended | §3.19 |
| `org.transitclock.core.predictiongenerator.frequency.traveltime.average.HistoricalAveragePredictionGeneratorImpl` | Extended | §3.16 |
| `org.transitclock.core.predictiongenerator.frequency.traveltime.kalman.KalmanPredictionGeneratorImpl` | Extended | §3.18 |
| `org.transitclock.core.predictiongenerator.frequency.dwell.rls.DwellTimePredictionGeneratorImpl` | Extended | §3.19 |

Every alternative generator runs the default walk of §3.3 unchanged and only
replaces one or more of the three hooks. The fallback chains are:

```
scheduled Kalman          -> default
scheduled dwell           -> scheduled Kalman -> default
last vehicle              -> default
scheduled average         -> last vehicle -> default
frequency average         -> last vehicle -> default
frequency Kalman          -> frequency average -> last vehicle -> default
frequency dwell (RLS)     -> frequency Kalman -> frequency average -> last vehicle -> default
```

*Source: class declarations under `core/predictiongenerator/`; existing tests `FrequencyKalmanPredictionGeneratorImplTest`, `ScheduledKalmanPredictionGeneratorImplTest`.*

**Porting note.** Java selects the generator by reflective class
instantiation. A Go port should keep the same configuration strings as a
registry of names so existing configuration files keep working.

**[PRED-003]** (Core) Predictions MUST be regenerated for a vehicle each time a
match is successfully processed for it, provided that (a) the vehicle is
predictable, (b) the AVL report is not flagged as a non-lead vehicle of a
consist, and (c) `transitclock.core.onlyNeedArrivalDepartures` (boolean,
default false) is false. When (c) is true no predictions are generated, stored
or cached at all. The steps, in order, are: generate the new list (§3.3);
persist it (PRED-080); replace the vehicle's predictions in the prediction
cache (PRED-112), passing the vehicle's previous list as the old list; store the
new list on the vehicle state as its current predictions. This happens before
the arrival and departure events of the same match are determined
(`07-arrivals-departures-headways-holding.md`), so the history caches read
during the walk do not yet contain those events.
*Source: `core/MatchProcessor.java` `generateResultsOfMatch()`, `processPredictions()`.*

### 3.2 Travel-time primitives (`TravelTimes`)

**[PRED-010]** (Core) *Crow-flies travel time.* Given a straight-line distance
`d` in metres, with `S` = `transitclock.core.deadheadingShortVersusLongDistance`
(float, default 1000.0, metres), `vs` =
`transitclock.core.shortDistanceDeadheadingSpeed` (float, default 4.0, m/s) and
`vl` = `transitclock.core.longDistanceDeadheadingSpeed` (float, default 10.0,
m/s):

```
short = d      if d <= S     else S
long  = 0      if d <= S     else d - S
result_ms = truncate((short / vs + long / vl) * 1000)      // int
```

`d` is a 64-bit float. `S`, `vs` and `vl` are read as 32-bit floats and
widened to 64-bit, so a configured value that is not exactly representable in
32 bits is used at its 32-bit value (4.4 becomes 4.400000095367432); the
defaults are exact. The two quotients are computed in 64-bit, added,
multiplied by 1000 and only then truncated to a 32-bit integer. A zero speed
gives an infinite quotient and a result of 2 147 483 647 (0 / 0, for a zero
distance and zero speed, gives NaN and a result of 0).
*Source: `core/TravelTimes.java` `travelTimeAsTheCrowFlies()`.*

**[PRED-011]** (Core) *Crow-flies time from the end of the previous trip.*
Given a spatial match and a location: return 0 when the match is not at a
layover; return 0 when there is no match at the previous stop (the match is at
the start of the block); otherwise return PRED-010 applied to the distance from
the end-of-path location of the previous stop's stop path to the given location.
"Is at a layover" and "match at the previous stop" are defined in
`06-matching.md`.
*Source: `core/TravelTimes.java` `travelTimeFromLayoverArrivalToNewLoc()`.*

**[PRED-012]** (Core) *Locating a match within the travel-time segments.* For a
match on a stop path of length `L` metres whose travel-time record has `N`
segments, at distance `x` metres along the stop path:

```
segLen   = L / N
k        = truncate(x / segLen);  if k >= N then k = N - 1
fraction = (x - k * segLen) / segLen
```

`L`, `x`, `segLen` and `fraction` are 64-bit floats; `N` and `k` are 32-bit
integers. The operations are, in order: `segLen = L / N` (one division);
`x / segLen` truncated to `k`; the product `k × segLen`, rounded; the
subtraction `x − (that product)`, rounded; and the division by `segLen`. The
product and the subtraction MUST be two separately rounded operations, not
one fused multiply-add. `fraction` is not clamped: for a match at the very
end of the stop path it is 1 only up to rounding and can be a few units in
the last place above or below 1 (see the quirk below).

The segment length is always derived from the current stop-path length, not
from any length stored with the travel times, so that travel times remain
usable after small geometry changes. For a zero-length stop path the divisions
yield NaN, which Java truncates to 0, so `k = 0` and both partial terms of
PRED-013 and PRED-014 are 0; a port must test for this case explicitly.
*Source: `core/TravelTimes.java` `travelTimeInfoForPartialPath()`.*

**Porting note.** In Go, `x - float64(k)*segLen` may be compiled to one fused
multiply-add (it is on arm64), which changes `fraction` in its last digits
and, at the end of a stop path, the truncated result of PRED-014. Write
`x - float64(float64(k)*segLen)`; the explicit conversion forces the product
to be rounded first (`03-utilities.md` UTIL-018). With the recorded stop path
3 of AT-PRED-080 (length 4391.074962539037 m, 22 segments of 34 681 ms), a
match at the end gives `fraction = 0.999999999999999` and
`truncate(34681 × fraction) = 34680` as Java computes it, and
`fraction = 1.0000000000000009` and 34681 with the fused form.

**[PRED-013]** (Core) *Travel time from a match to the end of its stop path.*
With `tt[i]` the segment durations and `k`, `fraction` from PRED-012:

```
remaining_ms = truncate(tt[k] * (1 - fraction)) + sum(tt[k+1 .. N-1])     // int
```

`1 − fraction` is computed first, in 64-bit float; `tt[k]` (a 32-bit integer)
is converted to 64-bit float and multiplied by it; the product is truncated to
a 32-bit integer; the later segments are then added as integers. Only the
partial segment is truncated. When `fraction` is slightly above 1 the product
is a tiny negative number and truncates to 0, never to −1.
The stop time of the stop at the end of the path is not included.
*Source: `core/TravelTimes.java` `expectedTravelTimeFromMatchToEndOfStopPath()`.*

**[PRED-014]** (Core) *Travel time from the beginning of a stop path to a match.*

```
elapsed_ms = sum(tt[0 .. k-1]) + truncate(tt[k] * fraction)               // int
```

`tt[k]` is converted to 64-bit float, multiplied by `fraction`, and the
product truncated to a 32-bit integer before the integer sum of the earlier
segments is added.
*Source: `core/TravelTimes.java` `expectedTravelTimeFromBeginningOfStopPathToMatch()`.*

**Quirk.** PRED-013 and PRED-014 do not add up to the whole stop path. For a
match in the middle of a segment the two truncations lose up to 1 ms between
them. For a match exactly at the end of the stop path, `fraction` is
`(L − (N−1) × (L/N)) / (L/N)`, which rounding leaves a few units in the last
place away from 1: when it comes out below 1, PRED-014 returns the whole-path
travel time **minus 1 ms**; when it comes out at or above 1, the whole-path
time. Which of the two happens depends on the last bits of `L`. In the
recording `golden/wmata-5a-golden.txt` stop path 1 (`L` = 5554.1735019025955,
`N` = 28, 16 785 ms per segment) gives `fraction = 1.000000000000003` and
469 980 ms, the whole path; stop path 2 (`L` = 27624.496845554084, `N` = 139,
11 561 ms per segment) gives `fraction = 0.9999999999999916` and 1 606 978 ms,
one less than the 1 606 979 ms of the whole path. Consequently PRED-018 can
return −1 for two matches at the same end-of-path position (AT-PRED-086), and
arrival and departure times derived from it
(`07-arrivals-departures-headways-holding.md`) can be 1 ms earlier than the
AVL time: in the recording the arrival of `golden-B` at stop 14078 is
1 466 439 299 999 for a report at 1 466 439 300 000. A reimplementation MUST
NOT clamp `fraction` to 1 or the result of PRED-018 to 0, and MUST NOT round.
Because `L` comes from the distance formula of `03-utilities.md` UTIL-011,
whose cosine is not bit-identical between Java and Go, a port can land on
the other side of 1 for a particular stop path; values that depend on this
quirk are therefore comparable with Java output only to within 1 ms.

**[PRED-015]** (Core) *Whole stop path.* The expected travel time of a stop
path is the sum of its travel-time segment durations. The expected stop time of
a stop path is the `stopTimeMsec` of its travel-time record. Both are looked up
on the trip the Indices point at.
*Source: `core/TravelTimes.java` `expectedTravelTimeForStopPath()`, `expectedStopTimeForStopPath()`; `db/structs/TravelTimesForStopPath.java`.*

**[PRED-016]** (Core) *Scheduled departure time of a wait stop as an epoch
time.* Given Indices and a reference epoch time: return −1 (and log an error)
when the stop is not a wait stop, when the stop has no schedule time, or when
the schedule time has no departure time. Otherwise convert the scheduled
departure (seconds into day) to an epoch time near the reference time using
`Time.getEpochTime` (`03-utilities.md`: the time of day is placed on the
reference time's calendar day in the agency time zone, then moved one day
earlier or later when it lands more than 20 hours after or before the
reference).
*Source: `core/TravelTimes.java` `scheduledDepartureTime()`.*

**[PRED-017]** (Core) *Wait-stop adjustment of an accumulated travel time.*
Given a start time of day `tod` (seconds), an accumulated travel time `t` (ms)
and Indices at a stop: when the stop has a schedule time with a departure time
`dep` (seconds into day) and `tod × 1000 + t < dep × 1000`, return
`(dep − tod) × 1000`; otherwise return `t` unchanged.
*Source: `core/TravelTimes.java` `adjustTravelTimeForWaitStop()`.*

**[PRED-018]** (Core) *Expected travel time between two matches.* Given a start
time of day `tod` in seconds (or an epoch time, converted to seconds into the
service day in the agency time zone), `match1` and `match2` on the same block:

1. If the block of `match2` has a schedule and `match2` is strictly before
   `match1` (lower trip index; or same trip and lower stop-path index; ordering
   within a stop path as defined by `SpatialMatch.lessThan` in `06-matching.md`),
   log an error and return 0.
2. `t` = PRED-013 for `match1`.
3. If both matches are on the same stop path (same block, trip index and
   stop-path index): `t = t −` (PRED-015 travel time of that stop path).
   Otherwise: `t = t +` (stop time of `match1`'s stop path).
4. If the two Indices are not identical (trip index, stop-path index and
   segment index all compared) and `match1`'s stop is a wait stop:
   `t =` PRED-017(`tod`, `t`, Indices of `match1`).
5. Let `special` be true when the block is no-schedule, both matches have the
   same stop-path index, and `match1`'s distance along the stop path is less
   than `match2`'s. When `special` is false: take a cursor at `match1`'s
   Indices, increment its stop path (PRED-030, using `tod`), and while the
   cursor is on an earlier stop path than `match2` — for a scheduled block:
   lower trip index, or same trip and lower stop-path index; for a no-schedule
   block: lower stop-path index only — do:
   `t += travel time of cursor's stop path`; `t += stop time of cursor's stop
   path`; if the cursor's stop is a wait stop, `t =` PRED-017(`tod`, `t`,
   cursor); increment the cursor's stop path.
6. `t +=` PRED-014 for `match2`.
7. Return `t` (int ms).

All of the arithmetic on `t` is 32-bit integer arithmetic. The result is not
clamped: it is 0 only in the error case of step 1, and it can be negative.
In particular, for two matches at the same position on the same stop path it
is PRED-013 − (whole path) + PRED-014, which is 0 or −1 by the quirk under
PRED-014, and −1 is a legitimate result that callers use as is.
*Source: `core/TravelTimes.java` `expectedTravelTimeBetweenMatches()` (both overloads).*

This function is also specified in `06-matching.md`, "Expected travel time
between two matches", because temporal matching is its main caller; the two
statements are meant to be identical.

**Quirk.** Step 4 compares full Indices, so two matches on the same wait-stop
stop path but on different geometry segments still receive the wait-stop
adjustment; the result is then `(dep − tod) × 1000 +` PRED-014(`match2`) when
the vehicle is ahead of the scheduled departure. Temporal matching
(`06-matching.md`) depends on this function, so a reimplementation MUST copy
the behavior.

**Quirk.** In step 5, for a no-schedule block whose `match2` has a *lower*
stop-path index than `match1` (the vehicle wrapped around the loop), the loop
body never runs, so the intermediate stop paths contribute nothing. Copy it.

### 3.3 The default algorithm: walking the block

**[PRED-030]** (Core) *Incrementing the stop path.* Incrementing an Indices
cursor's stop path at time of day `tod` (seconds) adds 1 to `stopPathIndex`;
when that passes the last stop path of the current trip, `stopPathIndex`
becomes 0 and `tripIndex` is incremented — except on a no-schedule block, where
`tripIndex` is incremented only if `tod` is greater than the current trip's end
time (seconds into day), so the vehicle otherwise loops on the same trip.
`segmentIndex` is always reset to 0. When the caller supplies an epoch time it
is converted to seconds into day only for no-schedule blocks (0 is used
otherwise).
*Source: `core/Indices.java` `incrementStopPath(int)`, `incrementStopPath(long)`.*

**[PRED-031]** (Core) *Past end of block.* A cursor is past the end of its
block at epoch time `t` when the trip index no longer names a trip of the
block; or, for a no-schedule trip, when the seconds-into-day of `t` is greater
than the trip's end time.
*Source: `core/Indices.java` `pastEndOfBlock()`.*

**[PRED-032]** (Core) *The walk.* Given a vehicle state with match `m`, AVL
report `a` and `avlTime = a.time`, the default generator MUST compute:

```
cursor        = Indices of m (a private copy; m is not modified)
schedBased    = a is a schedule-based AVL report
useArrival    = transitclock.core.useArrivalPredictionsForNormalStops
horizonEnd    = avlTime + transitclock.core.maxPredictionsTimeSecs * 1000
affected      = false
t             = avlTime + travelTimeFromMatchToEndOfStopPath(a, m)        // hook
lateness      = vehicle's real-time schedule adherence (may be absent)
lateFlag      = lateness present AND lateness is later than
                transitclock.core.maxLateCutoffPredsForNextTripsSecs
startTrip     = cursor.tripIndex
now           = system time
tripCounter   = vehicle state's trip counter
list          = []          // predictions for stops in the middle of a trip
edge          = {}          // predictions for first/last stops of a trip, de-duplicated

while schedBased OR t < horizonEnd:
    if cursor's stop is a wait stop: affected = true
    uncertain = lateFlag AND cursor.tripIndex > startTrip
    delay     = (effective schedule difference of the vehicle, int ms) / 1000    // MATCH-268; integer division
    p = predictionForStop(a, cursor, t, useArrival, affected,
                          vehicle.isDelayed, uncertain, tripCounter, delay)   // PRED-040
    holding-time side effect                                               // PRED-060
    if NOT schedBased AND p.predictionTime > horizonEnd: break
    lastStopNoSched = cursor.block is no-schedule AND cursor is at the last stop path of its trip
    if lastStopNoSched:
        tripCounter = tripCounter + 1
        record trip start time (tripCounter, p.predictionTime) on the vehicle state   // PRED-052
    if NOT lastStopNoSched AND p.predictionTime > now:
        if cursor is at the last stop path of its trip
           OR (cursor.stopPathIndex == 0 AND cursor.segmentIndex == 0):
            add p to edge                                                  // PRED-036
        else:
            append p to list
    t = p.actualPredictionTime
    if p is an arrival:
        t = t + stopTimeForPath(cursor, a, vehicle)                         // hook
        t = t + holding-time extension                                      // PRED-061
    increment cursor's stop path at time t                                  // PRED-030
    if cursor is past end of block at time t: break                         // PRED-031
    if NOT lastStopNoSched:
        t = t + travelTimeForPath(cursor, a, vehicle)                       // hook

append every value of edge to list (order among them unspecified)
return list
```

**Quirk.** On a no-schedule block the cursor wraps round to the start of the
trip, so the walk ends only when `t` reaches the horizon or its time of day
passes the trip's end time (PRED-031). Two cases have no such end:

- `t` does not advance, because every travel and stop time on the trip is zero.
  Whether an import can produce such a trip is not established. A
  reimplementation MUST stop the walk and log an error when a whole pass over
  the trip has not increased `t`.
- The AVL report is schedule-based, so the horizon is ignored, and the trip ends
  at 23:59:59 or later. A time of day is never more than 86 399 s, so PRED-031
  is never true and the walk does not end, although `t` advances. (This follows
  from the code; it was not run.) For a schedule-based report on a no-schedule
  block a reimplementation MUST also end the walk when `t` is later than the
  trip's end as an instant: `avlTime` + (trip end time − block start time) ×
  1000, both in seconds after midnight of the service day and not reduced modulo
  24 h. `avlTime` is the block's start time for such a report (PRED-091).

The default hooks are: `travelTimeFromMatchToEndOfStopPath` = PRED-013;
`stopTimeForPath` = stop time of PRED-015; `travelTimeForPath` = travel time of
PRED-015 (plus the optional logging of PRED-083).

`t`, `horizonEnd`, `now` and all prediction times are 64-bit integer epoch
milliseconds; the hooks return 64-bit integers that are added to `t` as they
are. `delay` is the effective schedule difference of `06-matching.md`
MATCH-268 (a 32-bit integer number of ms, positive = late) divided by 1000
with integer division, which truncates toward zero: +353 999 gives 353,
−7 500 gives −7 and −999 gives 0. It is computed from the vehicle's match and
AVL time only, so it has the same value in every iteration. `now` is read
once, before the loop. The product `maxPredictionsTimeSecs × 1000` is formed
in 32-bit integer arithmetic before it is added to `avlTime`, so a configured
value above 2 147 483 wraps; a port should reject such a value instead.
*Source: `core/PredictionGeneratorDefaultImpl.java` `generate()`, `getTravelTimeForPath()`, `getStopTimeForPath()`, `expectedTravelTimeFromMatchToEndOfStopPath()`.*

**[PRED-033]** (Core) *How far ahead.* For a real vehicle the walk stops at the
first stop whose expected arrival is at or beyond
`transitclock.core.maxPredictionsTimeSecs` (int, default 2700, seconds) after
the AVL time; additionally, a prediction whose own time (for example a
departure time that includes dwell or layover wait) is strictly greater than
that limit is discarded and ends the walk. There is no separate limit on the
number of trips: the walk continues through as many subsequent trips of the
block as fit in the horizon, and always stops at the end of the block. For a
schedule-based AVL report the horizon is ignored and the walk covers the entire
remainder of the block.
*Source: `core/PredictionGeneratorDefaultImpl.java` `generate()`.*

**[PRED-034]** (Core) *Predictions in the past.* A prediction whose prediction
time is not strictly later than the system time read at the start of the walk
MUST be left out of the returned list, but the walk continues from it. This
mainly affects schedule-based predictions, whose AVL time is the block's
scheduled start time and may be in the past.
*Source: `core/PredictionGeneratorDefaultImpl.java` `generate()`.*

**[PRED-035]** (Core) *Wait-stop influence is sticky.* `affectedByWaitStop`
MUST be true for the prediction at the first wait stop the walk reaches and for
every prediction after it, in the same and later trips.
*Source: `core/PredictionGeneratorDefaultImpl.java` `generate()`.*

**[PRED-036]** (Core) *De-duplication at trip boundaries.* When one trip ends
at the stop where the next begins, the walk can produce two predictions for
the same vehicle, stop and time on different trips. Predictions made while the
cursor is at the last stop path of a trip, or at stop path 0 with segment index
0, are therefore collected under the key (block id, vehicle id, stop id, route
id, prediction time). When a key is already present, the new prediction
replaces the stored one only if its trip's start time (seconds into day) is
strictly greater than the stored prediction's trip start time. All other
predictions bypass this step.
*Source: `core/PredictionGeneratorDefaultImpl.java` `generate()`, `lastStopPredictionHash()`.*

**Quirk.** Java computes the key as a 32-bit hash of the five values and uses
the hash itself as the map key, so two different (stop, time) combinations that
collide would be merged. A reimplementation SHOULD key on the tuple.

A vehicle waiting at the first stop is matched at segment index 0 of stop
path 0, so its predictions for that stop do pass through de-duplication
(AT-PRED-081). Only when stop path 0 has more than one segment and the match is
past segment 0 does the first-iteration prediction for that stop bypass it.

**Quirk.** The returned list is not ordered by time: mid-trip predictions come
first in walk order, followed by all trip-boundary predictions in Java
hash-map iteration order. Consumers that need order (the prediction cache,
PRED-113; the feeds in `12-realtime-feeds-and-commands.md`) sort for
themselves. A reimplementation MAY return the list in walk order.

**[PRED-037]** (Core) *Lateness and later trips.* When the vehicle's real-time
schedule adherence is later than
`transitclock.core.maxLateCutoffPredsForNextTripsSecs` (int, default
2147483647, seconds — effectively disabled), every prediction for a trip after
the vehicle's current trip MUST carry
`lateAndSubsequentTripSoMarkAsUncertain = true`. Predictions on the current
trip never carry it. Lateness is otherwise not applied as an explicit offset:
it is carried forward implicitly because the walk starts from the actual AVL
time, and it is absorbed at a wait stop only to the extent that the vehicle is
predicted to arrive before the scheduled departure (PRED-042).
*Source: `core/PredictionGeneratorDefaultImpl.java` `generate()`.*

**[PRED-038]** (Core) *Delayed vehicles.* The generator does not change any
time for a vehicle that `06-matching.md` has marked as delayed (not making
forward progress). It copies the flag into `isDelayed` on every prediction of
the list.
*Source: `core/PredictionGeneratorDefaultImpl.java` `generate()`.*

### 3.4 The prediction for one stop

**[PRED-040]** (Core) *Arrival or departure.* `predictionForStop` receives the
expected arrival time `t` at the cursor's stop and MUST first apply the bias
adjuster when one is configured (PRED-260):
`t = avlTime + adjust(t − avlTime)`. Then:

| Cursor's stop | Result |
|---|---|
| Not a wait stop, and (last stop path of the trip, or `useArrival` is true) | **Arrival** prediction; `predictionTime = actualPredictionTime = t` |
| Not a wait stop, not the last stop path of the trip, `useArrival` false | **Departure** prediction; `predictionTime = actualPredictionTime = t + int32(stopTimeForPath(cursor))` |
| Wait stop (including a wait stop that is the last stop of a trip) | **Departure** prediction per PRED-041 to PRED-044 |

`transitclock.core.useArrivalPredictionsForNormalStops` is a boolean, default
true. The consequences are: the last stop of a trip gets an arrival-only
prediction unless it is a wait stop; a wait stop — normally the first stop of a
trip and any timed layover, as decided at GTFS import (`04-gtfs-import.md`) —
always gets a departure-only prediction; a stop never gets both an arrival and
a departure prediction from one vehicle pass. A first stop of a trip that is
not a wait stop is treated like any other stop.

`adjust` receives and returns a 64-bit integer number of ms. In both
departure cases the value of the `stopTimeForPath` hook, a 64-bit integer, is
narrowed to a 32-bit integer (low 32 bits kept) before use; this differs from
the walk itself (PRED-032), which adds the hook's 64-bit value after an
arrival prediction. The two agree for any stop time below about 24.8 days.
*Source: `core/PredictionGeneratorDefaultImpl.java` `generatePredictionForStop()`.*

**Quirk.** Because the walk continues from `actualPredictionTime`, a
configured bias adjuster is applied again at every stop to a horizon that
already contains the previous adjustments, so the adjustment compounds along
the block. Copy it if bias adjusters are implemented.

**[PRED-041]** (Core) *Wait stop: earliest possible arrival.* With `t` the
expected arrival from the walk:

```
arrival     = t
deadheading = false
crow        = PRED-010(distance(AVL location, end-of-path location of the cursor's stop path))
if avlTime + crow > arrival:
    arrival     = avlTime + crow
    deadheading = true
```

`distance` is `03-utilities.md` UTIL-011. The second point is the
**end-of-path location** of the cursor's stop path — the last vertex of the
stop path's geometry (`01-domain-model-and-schema.md` DATA-065), which is
where matching places a vehicle that is at the stop. It is **not** the
latitude and longitude of the stop's own record (`stops.txt`). The two differ
whenever the stop is not exactly on the shape, and the choice changes
results: for the terminal of AT-PRED-081 the stop record is 27.44 m from the
end-of-path location, which would give `crow = 6860` ms for a vehicle
standing exactly at the end of the path and turn its departure prediction
into a deadheading one. `t` here is the value after the bias adjustment of
PRED-040. The comparison is strict.
*Source: `core/PredictionGeneratorDefaultImpl.java` `generatePredictionForStop()`; `db/structs/StopPath.java` `getStopLocation()` (returns the last location of the path).*

**[PRED-042]** (Core) *Wait stop: departure time.*

```
sched    = PRED-016(cursor, reference = arrival)        // -1 when there is no scheduled departure
stopTime = int32(stopTimeForPath(cursor))               // hook; 64-bit result narrowed to 32 bits (PRED-040)
expected = max(arrival + stopTime, sched)               // 64-bit
```

So a vehicle that will arrive with time to spare is predicted to leave at the
scheduled departure time, and a vehicle that arrives late is predicted to leave
as soon as its normal stop time has elapsed ("late, so leaving the terminal
immediately").
*Source: `core/PredictionGeneratorDefaultImpl.java` `generatePredictionForStop()`.*

**[PRED-043]** (Core) *Wait stop: driver break.* When `deadheading` is false
and `expected < t + breakTimeSec × 1000` (break time of the stop path, see
Concepts; `t` is the walk's arrival time, before the crow-flies adjustment),
`expected` MUST be raised to `t + breakTimeSec × 1000` (the product is formed
in 32-bit integer arithmetic). When `deadheading` is
true no break is applied: a vehicle limited by deadheading time is assumed to
be starting work or to have had its break elsewhere.
*Source: `core/PredictionGeneratorDefaultImpl.java` `generatePredictionForStop()`.*

**[PRED-044]** (Core) *Wait stop: time shown versus time used.* The
prediction's `actualPredictionTime` is `expected`; the walk continues from it.
When `transitclock.core.useExactSchedTimeForWaitStops` (boolean, default true)
is true the `predictionTime` shown to clients is `max(arrival, sched)` — the
schedule time when the vehicle will be on time, the arrival time when it will
be late — without the stop time. When it is false, `predictionTime = expected`.
*Source: `core/PredictionGeneratorDefaultImpl.java` `generatePredictionForStop()`.*

**Quirk.** In the exact-schedule-time branch Java also computes
`max(shown, breakTimeSec × 1000)` when not deadheading. The second operand is a
bare duration, not an epoch time, so it never wins: the shown time ignores the
driver break even when `actualPredictionTime` includes it. A reimplementation
MUST reproduce the resulting values (shown time = `max(arrival, sched)`).

**[PRED-045]** (Core) *After the prediction.* The walk continues from
`actualPredictionTime`. For an arrival prediction the stop's stop time (hook)
is added before travelling on; for a departure prediction nothing is added,
because the stop time or layover wait is already included. The travel time of
the next stop path (hook) is then added, including across the boundary into
the next trip, where the "next stop path" is stop path 0 of that trip.
*Source: `core/PredictionGeneratorDefaultImpl.java` `generate()`.*

### 3.5 Frequency-based (no-schedule) trips

**[PRED-050]** (Core) On a no-schedule block the prediction computed for the
last stop of the trip MUST NOT be returned (it duplicates the first stop of the
next loop), and the travel time of the following stop path 0 MUST NOT be added:
the next iteration predicts the first stop of the next loop from the same time
(plus the stop time when the suppressed prediction was an arrival).
*Source: `core/PredictionGeneratorDefaultImpl.java` `generate()`.*

**[PRED-051]** (Core) On a no-schedule trip the walk ends when the predicted
time's seconds-into-day exceed that trip's end time (PRED-031). On a no-schedule
block the cursor moves to the block's next trip only once the predicted time of day is
past the current trip's end time (PRED-030).
*Source: `core/Indices.java`.*

**[PRED-052]** (Core) *Trip counter and frequency start time.* The vehicle
state holds a trip counter (integer, initially 0, advanced by
`07-arrivals-departures-headways-holding.md` as the vehicle completes loops)
and a map from trip counter to trip start epoch time. During a walk, a local
copy of the counter is incremented each time the cursor reaches the last stop
of a trip of a no-schedule block, and the prediction time computed for that stop is
recorded in the map under the new counter value — but only if the map has no
entry for that value yet and the time is greater than 0. An entry is never
overwritten, because the value is published as the start time of the
frequency-based trip in feeds and must stay stable. Each prediction carries the
local counter value current when it was made (`tripCounter`) and, for a
no-schedule trip, the map's entry for that value as `freqStartTime`, or −1 when
there is none. For trips with a schedule `freqStartTime` is always −1.
*Source: `core/PredictionGeneratorDefaultImpl.java` `generate()`, `generatePredictionForStop()`; `core/VehicleState.java` `putTripStartTime()`, `getTripStartTime()`.*

### 3.6 Holding times

**[PRED-060]** (Extended) After each prediction is computed, when a holding-time
generator is configured (`07-arrivals-departures-headways-holding.md`) and
`0 < predictionTime − systemTime < transitclock.core.generateHoldingTimeWhenPredictionWithin`
(long, default 0, ms — so disabled by default), the generator is asked for a
holding time for (vehicle state, prediction); a non-absent result is put into
the holding-time cache and stored on the vehicle state.
*Source: `core/PredictionGeneratorDefaultImpl.java` `generate()`.*

**[PRED-061]** (Extended) When `useHoldingTimeInPrediction` (boolean, default
false; the property name has no `transitclock.` prefix) is true, a holding-time
generator is configured, and the prediction just made is an arrival: the
generator is asked for a holding time; when it returns one and
`holdingTime − arrivalTime` (both from the holding-time record, ms) is strictly
greater than the stop path's default stop time (PRED-015, not the hook), that
difference is added to the walk time *in addition to* the stop time already
added.
*Source: `core/PredictionGeneratorDefaultImpl.java` `generate()`.*

### 3.7 Values computed into each prediction

**[PRED-070]** (Core) Every prediction MUST carry the following values. The wire
representation is specified in `10-service-interfaces.md`.

| Field | Value |
|---|---|
| `vehicleId` | AVL report's vehicle id |
| `routeId` | route id of the cursor's trip |
| `stopId` | stop id of the cursor's stop path |
| `gtfsStopSeq` | GTFS stop sequence of the cursor's stop path |
| `tripId`, `tripPatternId`, `blockId` | from the cursor's trip |
| `isTripUnscheduled` | trip is no-schedule AND is not an exact-times frequency trip |
| `predictionTime` | epoch ms shown to clients (PRED-040, PRED-044) |
| `actualPredictionTime` | epoch ms used to continue the walk; server-side only |
| `atEndOfTrip` | cursor is at the last stop path of its trip |
| `schedBasedPred` | the AVL report is a schedule-based report |
| `avlTime` | AVL report's time, epoch ms |
| `creationTime` | the time the AVL report was processed (`timeProcessed`), epoch ms |
| `tripStartEpochTime` | `Time.getEpochTime(trip start time in seconds, system time)` |
| `affectedByWaitStop` | PRED-035 |
| `driverId` | AVL report's driver id (may be absent) |
| `passengerCount` | AVL report's passenger count narrowed to 16 bits; negative means "not valid" |
| `passengerFullness` | AVL report's fullness (float; NaN when unknown) |
| `isDelayed` | PRED-038 |
| `lateAndSubsequentTripSoMarkAsUncertain` | PRED-037 |
| `isArrival` | true for an arrival prediction, false for a departure prediction |
| `delay` | the effective schedule difference of the vehicle (`06-matching.md` MATCH-268, 32-bit integer ms) divided by 1000 with truncation toward zero, in whole seconds. **Positive = late, negative = early** — the opposite sign to real-time schedule adherence and to every other temporal difference. Identical on every prediction of one walk (PRED-032). Absent when MATCH-268 gives no result |
| `freqStartTime`, `tripCounter` | PRED-052 |
| `isCanceled` | the vehicle state's canceled flag (PRED-096) |
| `trip` | server-side reference to the trip, used for the route short name and headsign; not serialized |

Predictions have identity semantics: two predictions are the same only if they
are the same object (PRED-114 relies on this).
*Source: `ipc/data/IpcPrediction.java` constructor; `core/PredictionGeneratorDefaultImpl.java` `generate()`, `generatePredictionForStop()`; `core/RealTimeSchedAdhProcessor.java` `generateEffectiveScheduleDifference()`.*

**Quirk.** `delay` and the vehicle's real-time schedule adherence describe the
same thing with opposite signs and different rules, and they need not agree
in magnitude. In the recording `golden/wmata-5a-golden.txt`, `golden-B` step 3
has schedule adherence +897 000 ms (early) and `delay = −897`; `golden-C`
step 2 has schedule adherence −360 000 ms (late) and `delay = 360`; and
`golden-A` step 3 has schedule adherence −218 716 ms and `delay = 219`
(AT-PRED-082, AT-PRED-083). The value is published as the GTFS-realtime
`delay` (`12-realtime-feeds-and-commands.md`), where positive also means late,
so the sign MUST be kept. For a trip with untimed stops the rule of
MATCH-268 (`06-matching.md`) applies, and `delay` is absent when that rule gives
no result; the Java code fails there (Quirk under MATCH-260). For a
no-schedule trip the schedule times are whatever its `stop_times.txt` rows hold, and
the resulting `delay` has no meaning: with rows that start at 00:00:00 a report
at 08:00:00 gives 28800 (observed). A reimplementation SHOULD leave `delay`
absent for no-schedule trips.

### 3.8 Persisting and logging predictions

**[PRED-080]** (Core) When `transitclock.core.maxPredictionTimeForDbSecs`
(int, default 1800, seconds) is greater than 0, every prediction of a newly
generated list with `predictionTime − avlTime < maxPredictionTimeForDbSecs × 1000`
(strict) MUST be queued to the asynchronous database writer as one `Prediction`
row holding: the current configuration revision, prediction time, AVL time,
creation time, vehicle id, stop id, trip id, route id, `affectedByWaitStop`,
`isArrival`, `schedBasedPred` and `gtfsStopSeq`. A value of 0 or less disables
storing. Every regeneration stores a fresh set of rows; nothing is updated or
de-duplicated against earlier rows. Schedule-based predictions are stored on
the same rule.
*Source: `core/MatchProcessor.java` `processPredictions()`; `db/structs/Prediction.java` constructor.*

**[PRED-081]** (Core) Each generated prediction that passes the filters of
PRED-032 — that is, each prediction that is appended to the list or offered
to the trip-boundary de-duplication of PRED-036, whether or not it survives
it — MUST be logged at info level; the textual form is not normative.
Predictions dropped because they are not in the future (PRED-034), suppressed
at the last stop of a no-schedule trip (PRED-050) or discarded at the horizon
(PRED-033) are not logged at info level.
*Source: `core/PredictionGeneratorDefaultImpl.java` `generate()`.*

**Quirk.** Java writes two info lines per such prediction
(`Generated prediction <prediction> based on avlreport <report>.` before the
de-duplication step and `Generated prediction <prediction>` after it). One
line per prediction is enough.

**[PRED-083]** (Extended) *Per-stop-path prediction records.* When
`transitclock.core.storeTravelTimeStopPathPredictions` (boolean, default false)
is true, every layer of the generator chain that computes a travel time for a
stop path MUST queue a `PredictionForStopPath` row to the database writer and
add it to the stop-path prediction cache (PRED-185). The row holds: vehicle id;
creation time = system time; the predicted duration in ms as a floating-point
number (integer-valued except for the averages); trip id; stop-path index; an
algorithm label; `travelTime = true`; and a start time, which is absent except
on the records of the frequency historical-average generator, where it is the
time bucket of PRED-150. The labels are `TRANSITIME DEFAULT` (default hook), `LAST VEHICLE`,
`HISTORICAL AVERAGE`, `PARTIAL HISTORICAL AVERAGE` (frequency average,
remainder of the current stop path) and `KALMAN`. Because a layer that falls
through or compares against the layer below invokes it, one hook call can
produce several rows with different labels.
`transitclock.core.storeDwellTimeStopPathPredictions` (boolean, default false)
enables the same record with `travelTime = false` for dwell times; only the
frequency historical-average generator writes them.
*Source: `core/PredictionGeneratorDefaultImpl.java` `getTravelTimeForPath()`; the generator classes under `core/predictiongenerator/`.*

**[PRED-084]** (Extended) *Prediction events.* Two event types are written as
`PredictionEvent` rows (entity in `01-domain-model-and-schema.md`):
`Travel time exception` (PRED-201) and `Prediction variation` (PRED-233). Each
carries the AVL report, the vehicle's match, a description, the arrival stop
id, the departure stop id, the reference (other) vehicle's id, and the arrival
and departure times of the reference observation.
*Source: `db/structs/PredictionEvent.java`; `core/PredictionGenerator.java`; scheduled `KalmanPredictionGeneratorImpl`.*

### 3.9 Schedule-based predictions for blocks without a vehicle

**[PRED-090]** (Extended) The schedule-based predictions module is an optional
background task (enabled by listing
`org.transitclock.core.schedBasedPreds.SchedBasedPredsModule` among the
optional modules, `02-configuration-and-runtime.md`). On start it sleeps for
`transitclock.schedBasedPreds.pollingRateMsec` (int, default 240000, ms) unless
`transitclock.schedBasedPreds.processImmediatelyAtStartup` (boolean, default
false) is true. It then repeats forever: run PRED-091; sleep for the polling
rate minus the time the run took (no sleep if that is not positive). An error
in a run is logged (and flagged for e-mail notification) and does not stop the
loop.
*Source: `core/schedBasedPreds/SchedBasedPredsModule.java` `run()`.*

**[PRED-091]** (Extended) *One run.*

1. Collect the block ids of all vehicles currently in the vehicle cache,
   including schedule-based ones, ignoring vehicles with no block.
2. Determine the active blocks over all routes, skipping the block ids of
   step 1, with `before = transitclock.schedBasedPreds.beforeStartTimeMinutes`
   (int, default 60, minutes) and
   `after = transitclock.schedBasedPreds.afterStartTimeMinutes` (int, default 8,
   minutes), both converted to seconds. A block is active when its service is
   running and the time of day lies strictly between `blockStart − before` and
   `blockStart + after` — or, when `after` is negative, strictly between
   `blockStart − before` and the block's end time. The service-day and
   midnight handling is that of `BlocksInfo.getCurrentlyActiveBlocks` and
   `Block.isActive` (`06-matching.md`, "Active blocks").
3. For each active block for which the vehicle cache lists no vehicle and whose
   start location is known, create an AVL report with vehicle id
   `"block_" + blockId + "_schedBasedVehicle"`, time =
   `Time.getEpochTime(block start time, system time)`, location = the block's
   start location, source `"Schedule"`, assignment id = the block id and
   assignment type `BLOCK_FOR_SCHED_BASED_PREDS`, and submit it to the normal
   AVL-processing entry point (`06-matching.md`). Blocks without a start
   location are skipped silently.

There are no per-route settings: the module applies to every block. The
resulting synthetic vehicle is matched to the start of its block and the walk
of §3.3 produces predictions for the whole block (PRED-033) with
`schedBasedPred = true`. The synthetic report is not stored in the AVL table
and does not count as feed activity (`06-matching.md`).
*Source: `core/schedBasedPreds/SchedBasedPredsModule.java` `createSchedBasedPredsAsNecessary()`.*

**[PRED-093]** (Extended) *Replacement by a real vehicle.* When a real vehicle
is assigned to a block, any schedule-based vehicle on that block MUST be made
unpredictable, which removes its predictions (PRED-116), regardless of whether
the block is exclusive. The mechanics are in `06-matching.md`,
"Matching to a new assignment".
*Source: `core/AvlProcessor.java` (unassignment of vehicles already on the block).*

**[PRED-095]** (Extended) *Timeout check.* The timeout module
(`06-matching.md`) calls this check for every predictable schedule-based
vehicle with the current time `now`. The check returns either a description
(meaning: make the vehicle unpredictable with a timeout event and remove its
predictions) or nothing:

1. If the vehicle is not schedule-based, or has no block: log an error, return
   nothing.
2. If the block is no longer active at `now` — outside the open interval from
   `blockStart − beforeStartTimeMinutes` to the block's end time, service-day
   rules as in PRED-091 — return a description saying the block is no longer
   active.
3. Otherwise, if `afterStartTimeMinutes ≥ 0` and the vehicle's match has a
   scheduled wait-stop departure epoch time `d ≥ 0`
   (`06-matching.md`) and `now > d + afterStartTimeMinutes × 60000`: apply
   PRED-096.
4. Otherwise return nothing.

*Source: `core/schedBasedPreds/SchedBasedPredsModule.java` `shouldTimeoutVehicle()`.*

**[PRED-096]** (Extended) *Past the start time with no real vehicle.* When
`transitclock.schedBasedPreds.cancelTripOnTimeout` (boolean, default true) is
false, step 3 of PRED-095 returns a description and the synthetic vehicle is
removed. When it is true (the default) the vehicle is *not* removed: if its
state is not already marked canceled, the state is marked canceled, the
vehicle cache is updated, and the vehicle's existing synthetic AVL report is
processed again so that its predictions are regenerated with
`isCanceled = true`; the check returns nothing. The canceled synthetic vehicle
and its predictions then remain until PRED-095 step 2 removes them at the end
of the block, or a real vehicle takes the block (PRED-093).
*Source: `core/schedBasedPreds/SchedBasedPredsModule.java` `shouldTimeoutVehicle()`.*

**Quirk.** The module's Javadoc says the synthetic vehicle is timed out by
`transitclock.timeout.allowableNoAvlForSchedBasedPredictions`; the code uses
`afterStartTimeMinutes` and, by default, cancels instead of removing. Because
new synthetic vehicles are only created inside the
(`start − before`, `start + after`) window, a block whose synthetic vehicle was
removed after that window does not get another one.

### 3.10 The prediction cache (`PredictionDataCache`)

The prediction cache is the in-memory store of current predictions that every
client-facing interface reads.

**[PRED-110]** (Core) *Structure.* The cache is a map keyed by
(route short name, stop id). Each value is a list of *destination groups*. A
destination group holds: route id, route short name, route name, route order,
stop id, stop name, stop code (may be absent), headsign (may be absent),
direction id (may be absent), a distance-to-stop (NaN except in copies made for
location queries), and a list of predictions ordered by ascending
`predictionTime`. The cache has no per-vehicle index: the list of a vehicle's
own current predictions is kept on its vehicle state (PRED-003) and is what
"predictions by vehicle" reads. Routes are keyed by short name, not id, because
short names survive schedule changes.
*Source: `core/dataCache/PredictionDataCache.java`; `ipc/data/IpcPredictionsForRouteStopDest.java`.*

**[PRED-111]** (Core) *Finding the group for a prediction.* Look up the list for
(the prediction's trip's route short name, the prediction's stop id), creating
and registering an empty list if there is none. Return the first group in the
list whose headsign is absent or equals the trip's headsign. If none matches,
create a group from the trip (route id, short name, name, order; stop id, name
and code from the configuration; the trip's headsign and direction id; distance
NaN; no predictions), append it to the list and return it. Lookup-and-create
MUST be atomic per list.
*Source: `core/dataCache/PredictionDataCache.java` `getPredictionsForRouteStopDestination()`, `getPredictionsForRouteStop()`.*

**Quirk.** A group whose headsign is absent matches every trip, so once such a
group is first in a list, all later trips for that route and stop land in it
whatever their headsign. Copy unless the feeds are verified not to depend on it.

**[PRED-112]** (Core) *Replacing a vehicle's predictions.* Given the vehicle's
old list (may be absent) and new list (absent is treated as empty):

1. Partition the new predictions by (route short name, stop id, trip headsign).
2. For each partition apply PRED-113 to the group found by PRED-111 for the
   partition's first prediction.
3. For each old prediction whose (route short name, stop id, trip headsign)
   has no partition in step 1, remove that prediction object from the group
   found by PRED-111 (PRED-114).

A stop the vehicle no longer has a prediction for therefore loses its old
prediction, and a stop it still serves has old and new swapped in one atomic
step per group (PRED-113), so a concurrent reader never sees the stop without
the vehicle. The operation as a whole is not atomic across groups.
*Source: `core/dataCache/PredictionDataCache.java` `updatePredictions()`.*

**[PRED-113]** (Core) *Updating one group for one vehicle.* Atomically with
respect to readers of the group: (a) remove every prediction in the group whose
vehicle id equals the vehicle id of the first new prediction; (b) remove every
remaining prediction whose `predictionTime` is earlier than the system time;
(c) insert each new prediction, in the order given, immediately before the
first prediction in the group with a strictly greater `predictionTime`, or at
the end when there is none. Predictions with equal times therefore stay in
insertion order. A group can hold several predictions of one vehicle (a short
loop passes the same stop more than once within the horizon). No
de-duplication across vehicles or trips is performed here; the only
de-duplication is PRED-036.
*Source: `ipc/data/IpcPredictionsForRouteStopDest.java` `updatePredictionsForVehicle()`.*

**[PRED-114]** (Core) *Removing one prediction* removes the element that is the
same object as the given prediction; an equal-valued but different object is
not removed.
*Source: `ipc/data/IpcPredictionsForRouteStopDest.java` `removePrediction()`.*

**[PRED-116]** (Core) *Vehicle becomes unpredictable.* When a vehicle is made
unpredictable (`06-matching.md`) or an operator command removes its predictions
(`12-realtime-feeds-and-commands.md`), PRED-112 MUST be applied with the
vehicle's current list as the old list and an absent new list, which removes
all of them.
*Source: `core/dataCache/PredictionDataCache.java` `removePredictions()`; `core/AvlProcessor.java` `makeVehicleUnpredictable()`.*

**[PRED-120]** (Core) *Query by stop, optionally by route and direction.*
Inputs: route id or short name (absent = all routes serving the stop),
direction id (absent = all), stop id or stop code, maximum predictions per
group `n`, distance to stop (NaN unless a location query).

1. *Route.* If a route is given and a route with that id exists, use its short
   name. Otherwise, if no route with that short name exists, fail with an
   invalid-argument error `Route <value> not valid`.
2. *Stop.* If no stop has the given value as its id, parse the value as an
   integer stop code; fail with `Stop <value> not a valid integer` when it does
   not parse and `Stop <value> not valid` when no stop has that code; otherwise
   use that stop's id.
3. *Groups.* With a route: the list for (short name, stop id), registering an
   empty list if absent. Without: the concatenation, over every route serving
   the stop, of the lists that exist; the order of the routes is unspecified
   (Java iterates a hash set).
4. *Expire.* In each group, apply PRED-121 with the system time.
5. *Terminal filter.* Let `filter` be true when, across all these groups, there
   is at least one prediction with `atEndOfTrip` true and at least one with it
   false, and `transitclock.prediction.returnArrivalPredictionForEndOfTrip`
   (boolean, default false) is false.
6. For each group in order: skip it when a direction id was given and differs
   from the group's (a group with no direction id is skipped); skip it when
   `filter` is true, the group has predictions, and all of them are
   `atEndOfTrip`. Otherwise add a copy of the group carrying the given distance
   and the first `min(n, size)` predictions, stopping early at the first
   prediction whose `predictionTime` is greater than
   `system time + transitclock.core.maxPredictionsTimeSecs × 1000`.
7. If the result is empty, add one placeholder group built from the route short
   name, the given direction id, the stop value *as passed in* and the
   distance, with route id, name and order and stop name and code filled from
   the configuration, no headsign and no predictions.
8. If at least one group in the result has predictions, remove every group
   that has none.

The copies are independent of the cache, so the caller needs no locking. The
shorter forms default `n` to unlimited, the direction to absent and the
distance to NaN.
*Source: `core/dataCache/PredictionDataCache.java` `getPredictions(String, String, String, int, double)` and overloads; `ipc/data/IpcPredictionsForRouteStopDest.java` clone constructor.*

**Quirk.** Step 7 fails with an invalid-argument error when no route was given
(`routeShortName=null does not exist.`) and, when the stop was given as a stop
code, because the placeholder looks the stop up by id using the code
(`stopId=<code> does not exist.`). So "all routes at a stop with no predictions
at all" and "by stop code with no predictions" are errors, not empty results.
`11-rest-api.md` describes what the client sees. A reimplementation MAY fix
this if the REST behavior is preserved.

**[PRED-121]** (Core) *Expiring on read.* Walk the group's predictions from the
front; remove each whose `predictionTime` is earlier than the given time; stop
at the first that is not.
*Source: `ipc/data/IpcPredictionsForRouteStopDest.java` `removeExpiredPredictions()`.*

**[PRED-122]** (Legacy) An expired prediction for stop id `20097` or `93296`
is kept instead of removed while its vehicle has no holding time. This is a
hard-coded customization for one agency.
*Source: `ipc/data/IpcPredictionsForRouteStopDest.java` `removeExpiredPredictions()`.*

**[PRED-123]** (Core) *Query by a list of (route, stop) pairs.* Apply PRED-120
to each pair in order with no direction filter and the given `n`, and
concatenate the results.
*Source: `core/dataCache/PredictionDataCache.java` `getPredictions(List<RouteStop>, int)`.*

**[PRED-124]** (Core) *Query for one vehicle at a route and stop.* Apply
PRED-120 with no direction filter and `n = 5`, and return the first prediction,
in group order then time order, whose vehicle id matches; absent when none.
*Source: `core/dataCache/PredictionDataCache.java` `getPredictionForVehicle()`.*

**[PRED-125]** (Core) *All predictions.* Given `n` and an absolute latest time:
for every group of every (route, stop), make a copy holding its first
`min(n, size)` predictions, stopping at the first later than the latest time,
and include the copy only when it is not empty. No expiry (PRED-121), terminal
filter or placeholder is applied, so predictions that have passed but have not
yet been replaced can appear. The order of groups is unspecified. The service
interface calls this with `n` unlimited and latest time =
`system time + requested seconds × 1000`.
*Source: `core/dataCache/PredictionDataCache.java` `getAllPredictions()`; `ipc/servers/PredictionsServer.java` `getAllPredictions()`.*

**[PRED-126]** (Core) *Query by location.* For each nearby (route short name,
trip pattern, stop id, distance) found by the stop-by-location search
(`10-service-interfaces.md`), apply PRED-120 with that route, the trip
pattern's direction id, the stop id, the requested `n` and the distance. The
ordering of the combined result is specified in `10-service-interfaces.md`.
*Source: `ipc/servers/PredictionsServer.java` `get(Location, double, int)`.*

**[PRED-127]** (Core) The cache is not persisted and starts empty. It fills as
vehicles are matched after startup.
*Source: `core/dataCache/PredictionDataCache.java`.*

### 3.11 History caches: common rules

The history caches hold recent arrival and departure events ("events") and
statistics derived from them. They feed the optional generators only; the
default generator reads none of them. The stop history (PRED-146) is in
addition the place where recorded arrivals and departures can be read back
without the database, which is why it and PRED-139 are Core while the rest of
this subsection and the next three are Extended. An event has at least: vehicle id, time,
stop id, trip id, block id, service id, trip index, stop-path index, direction
id, arrival-or-departure flag, schedule adherence (may be absent) and, for
frequency-based trips, the trip's frequency start time (may be absent). Its
definition is in `07-arrivals-departures-headways-holding.md`.

**[PRED-139]** (Core) "Midnight of" an epoch time means 00:00:00.000 of
its calendar day in the process default time zone, which the Core sets to the
agency time zone at startup (`02-configuration-and-runtime.md`). Event lists in
the trip and stop history caches are kept sorted by time, newest first; "the
first event such that…" below means the newest such event.
*Source: `core/dataCache/IpcArrivalDepartureComparator.java`; `TripEvents.java`; `StopEvents.java`.*

**[PRED-140]** (Extended) Each time an arrival or departure event is created
the caches MUST be updated in this order: trip history (PRED-141/142), stop
history (PRED-146), dwell model (PRED-165, only when configured), scheduled
historical average (PRED-153), frequency historical average (PRED-155). An
error raised by either average cache is swallowed after being printed; the
others are not guarded by the caller.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java` `updateCache()`.*

### 3.12 Trip history and stop history

**[PRED-141]** (Extended) *Trip history, scheduled variant*
(`org.transitclock.core.dataCache.ehcache.scheduled.TripDataHistoryCache`).
Key: (trip id, midnight of the event time, the trip's scheduled start time in
seconds into day). Value: the list of that trip's events on that day. Every
event whose trip id exists in the current configuration is added. The start time
is that of the trip instance the event belongs to, which matters for frequency
trips with exact times, whose instances share a trip id. Reads return the list or
nothing.
*Source: `core/dataCache/ehcache/scheduled/TripDataHistoryCache.java`; `core/dataCache/TripKey.java`.*

**[PRED-142]** (Extended) *Trip history, frequency variant*
(`org.transitclock.core.dataCache.ehcache.frequency.TripDataHistoryCache`).
Key: (trip id, midnight of the event time, time bucket of the event's
frequency start time per PRED-150). Only events that have a frequency start
time and a known trip are added; others are logged as an error and dropped.
*Source: `core/dataCache/ehcache/frequency/TripDataHistoryCache.java`.*

**Quirk (probable bug).** In the frequency variant, adding the first event for
a key dereferences the absent cache entry and fails with a null-pointer error,
which propagates to the arrival/departure generator (observed). With the default
settings this ends the recording of arrivals and departures of vehicles on
no-schedule blocks (Quirk under ARRDEP-094 in
`07-arrivals-departures-headways-holding.md`). A reimplementation MUST create
the entry instead.

**Quirk.** `transitclock.core.cache.tripDataHistoryCache` (string) defaults to
the *frequency* variant. With that default no event of a scheduled trip is ever
stored, so the scheduled historical-average and Kalman generators never
activate. A deployment using them must set the property to the scheduled
variant. The reimplementation MUST keep the two behaviors selectable and SHOULD
document the default prominently.

**[PRED-143]** (Extended) *Previous-event lookups on a trip's event list.*
*Previous departure* of an arrival `c`: the first event that is a departure
with stop-path index `c.stopPathIndex − 1` (frequency variant: and the same
frequency start time as `c`; an element for which that comparison cannot be
made is skipped). *Previous arrival* of a departure `c`: the first event that
is an arrival at the same stop id. Either returns nothing when `c` is of the
wrong kind or no element qualifies. Neither checks the vehicle or that the
event precedes `c`.
*Source: `findPreviousDepartureEvent()`, `findPreviousArrivalEvent()` in both `TripDataHistoryCache` classes.*

**[PRED-144]** (Extended) *Trip history reload.* Given a start and end time,
read every stored arrival/departure with time between them inclusive (no
ordering required) and add each one whose route is not excluded by the GTFS
route filter (`04-gtfs-import.md`).
*Source: `populateCacheFromDb()` in both `TripDataHistoryCache` classes.*

**[PRED-145]** (Extended) *Trip history retention.* Entries idle (neither read
nor written) for 7 days are dropped; at most 63,000 entries are held in memory
with overflow to a persistent on-disk store of up to 5 GB, declared to survive
restarts (see Open questions for what was observed). `transitclock.tripdatacache.tripDataCacheMaxAgeSec` (int, default
1296000, seconds) is registered but has no effect.
*Source: `transitclock/src/main/resources/ehcache.xml` cache `arrivalDeparturesByTrip`.*

**[PRED-146]** (Core) *Stop history.* Key: (stop id, midnight of the event
time). Value: the list of all events at that stop that day, all vehicles and
trips. Every arrival or departure event that has a stop is added when it is
created (PRED-140). A read normalizes the key's time
to midnight and returns the list or nothing. This requirement and PRED-139
are Core, although the generators that consume the history are Extended,
because the stop history is also the read path by which arrivals and
departures are observed without the database
(`15-end-to-end-acceptance.md` E2E-024); the retention figures and the choice
of implementation that follow describe the Java cache library and are not
needed for that. Retention: entries expire 1 day
after they were last written; 15,000 entries in memory, persistent disk
overflow up to 10 GB. The implementation is chosen by
`transitclock.core.cache.stopArrivalDepartureCache` (string, default
`org.transitclock.core.dataCache.ehcache.StopArrivalDepartureCache`).
`transitime.tripdatacache.tripDataCacheMaxAgeSec` (int, default 345600; note
the old `transitime.` prefix) is registered but has no effect.
*Source: `core/dataCache/ehcache/StopArrivalDepartureCache.java`; `StopArrivalDepartureCacheKey.java`; `ehcache.xml` cache `arrivalDeparturesByStop`.*

**[PRED-147]** (Extended) *Stop history reload.* Read every stored
arrival/departure with time between start and end inclusive, in ascending time
order; add each to the stop history and, when a dwell model cache is
configured, offer each to it as a sample (PRED-166), ignoring errors.
*Source: `core/dataCache/ehcache/StopArrivalDepartureCache.java` `populateCacheFromDb()`.*

### 3.13 Historical averages

**[PRED-150]** (Extended) *Time bucket for frequency-based data.* For an epoch
time `x`: `s` = whole seconds (truncated toward zero) from 02:00:00.000 on
`x`'s calendar day (process default time zone) to `x`; the bucket is
`floor(s / inc) × inc` with `inc` =
`transitclock.core.frequency.cacheIncrementsForFrequencyService` (int, default
10800, seconds). Times before 02:00 give negative values.
*Source: `core/dataCache/frequency/FrequencyBasedHistoricalAverageCache.java` `secondsFromMidnight()`, `round()`.*

**[PRED-152]** (Extended) *Running average.* A historical average is a pair
(count: int, average: double), initially (0, 0). Updating with a value `x` sets
`average = (count × average + x) / (count + 1)` and then `count = count + 1`.
There is no decay and no cap on count.
*Source: `core/dataCache/HistoricalAverage.java` `update()`.*

**[PRED-153]** (Extended) *Scheduled historical-average cache.* Key: (trip id,
stop-path index, kind) where kind is travel time or dwell time. On each event
`e` whose trip exists and has a schedule, after the trip history has been
updated with `e`:

- Read the trip history under (trip id, midnight of `e`, the trip's start
  time). If the list is not empty and `e` is an arrival, find the previous
  departure `d` (PRED-143). If found and the pair passes the travel-time filter
  (PRED-191), update the average under (trip id, `e.stopPathIndex`, travel
  time) with `e.time − d.time` ms.
- If the list is not empty and `e` is a departure, find the previous arrival
  `a` (PRED-143). If found and `0 ≤ e.time − a.time ≤ transitclock.core.maxDwellTime`
  (PRED-193), update the average under (trip id, `e.stopPathIndex`, dwell time)
  with that difference in ms.

The average is therefore over all observations of the same trip id at that
stop path on any day; "count" is the number of observations, normally one per
service day the trip ran.
*Source: `core/dataCache/scheduled/ScheduleBasedHistoricalAverageCache.java` `putArrivalDeparture()`.*

**[PRED-154]** (Extended) *Scheduled average reload.* Read every stored
arrival/departure between start and end inclusive, sort newest first, and
apply PRED-153 to each. The trip history must already be loaded for the same
period.
*Source: `core/dataCache/scheduled/ScheduleBasedHistoricalAverageCache.java` `populateCacheFromDb()`.*

**Quirk.** The shipped cache configuration gives this cache a capacity of one
in-memory entry with no disk tier (and a 14-day idle expiry), so in practice it
retains a single average, usually but not always the one written last. A reimplementation SHOULD size
it for (trips × stop paths × 2) entries. Also, when the startup reload is
driven by an explicit period (`transitclock.core.cacheReloadStartTimeStr` /
`cacheReloadEndTimeStr`) this cache is not reloaded at all; it is reloaded
only in the "last N days" mode
(`transitclock.cache.core.daysPopulateHistoricalCache`; see
`02-configuration-and-runtime.md`).

**[PRED-155]** (Extended) *Frequency historical-average cache.* An unbounded
in-memory map from (trip id, stop-path index, kind) to an ordered map from
bucket start (PRED-150) to a running average. A read for a key with bucket
start `b` returns the average when exactly one bucket start lies in
`[b, b + inc)`, and nothing otherwise (including when the key has no start
time). On each event `e` of a known no-schedule trip, with `b` the bucket of
`e`'s own time and the trip history read under (trip id, midnight of `e`, the
trip's start time):

- if `e` is a departure, find the first arrival in the list with the same
  (present) frequency start time, the same stop id and the same vehicle id;
  when found and `|e.time − a.time|` is strictly between
  `transitclock.core.frequency.minDwellTimeFilterValue` (int, default 0, ms)
  and `transitclock.core.frequency.maxDwellTimeFilterValue` (int, default
  600000, ms), update the average under (trip id, `e.stopPathIndex`, dwell
  time, `b`);
- if `e` is an arrival, find the first departure with the same frequency start
  time, stop-path index `e.stopPathIndex − 1` and the same vehicle id; when
  found and the absolute time difference is strictly between
  `transitclock.core.frequency.minTravelTimeFilterValue` (int, default 0, ms)
  and `transitclock.core.frequency.maxTravelTimeFilterValue` (int, default
  600000, ms), update the average under (trip id, `e.stopPathIndex`, travel
  time, `b`).

Reload: read all stored events between start and end, sort newest first, apply
the above to each whose route passes the GTFS route filter.
*Source: `core/dataCache/frequency/FrequencyBasedHistoricalAverageCache.java`.*

**Quirk (probable bugs).** (1) The travel-time branch constructs a result
object that never stores the two events, so computing its duration fails with a
null-pointer error whenever a previous departure is found; the error is
swallowed by the caller and no frequency travel-time average is ever recorded
(observed). (2) The trip history is read with the trip's scheduled start time in
the key, while the frequency trip history (PRED-142) is written with a time
bucket in that position, so with that class the read normally finds nothing and
the dwell branch is not reached either. The scheduled trip-history class
(PRED-141) also accepts events of no-schedule trips and writes the key that is
read here; when it is configured, dwell averages are recorded and used
(observed). The requirement above states the evident intent; see Open
questions.

### 3.14 Kalman error, dwell models and the stop-path prediction cache

**[PRED-160]** (Extended) *Kalman error cache.* Key: (trip id, stop-path
index), derived from Indices as the id of the block's trip at the trip index.
Value: an error value (double) and an update counter. Writing a value to an
absent key stores it with counter 0 (a first write of NaN leaves the counter
absent, because the Java object counts only writes that change the value). Writing to a present key replaces the
value and increments the counter only when the new value differs from the
stored one. Reading an absent key returns nothing (the Kalman generators then
substitute the initial value of PRED-231 step 6 without storing it). Retention: entries
idle for 21 days are dropped; 100,000 in memory, persistent disk overflow up
to 1 GB. The implementation is chosen by
`transitclock.core.cache.errorCacheClass` (string, default
`org.transitclock.core.dataCache.ehcache.KalmanErrorCache`).
*Source: `core/dataCache/ehcache/KalmanErrorCache.java`; `KalmanError.java`; `KalmanErrorCacheKey.java`; `ehcache.xml`.*

**[PRED-165]** (Extended) *Dwell model cache.* Enabled only when
`transitclock.core.cache.dwellTimeModelCache` (string, default unset) names an
implementation; when unset no samples are taken and PRED-250 always falls
back. Reference implementation
`org.transitclock.core.dataCache.ehcache.scheduled.DwellTimeModelCache`: key
(trip id, stop-path index, kind = dwell); value: one dwell model (PRED-170 or
PRED-171) created by the class named in `transitclock.core.dwelltime.model`
(string, default
`org.transitclock.core.predictiongenerator.scheduled.dwell.DwellAverage`).
Retention: idle 7 days; 2,000 entries in memory, 200 MB disk. *Predict*: given
a key and a headway, return nothing when there is no model or no headway;
otherwise the model's prediction for the headway in ms (which may itself be
nothing).
*Source: `core/dataCache/ehcache/scheduled/DwellTimeModelCache.java`; `DwellTimeModelCacheFactory.java`; `DwellTimeModelFactory.java`.*

**[PRED-166]** (Extended) *Taking a dwell sample.* For a departure event `d`
(arrivals are ignored), with the stop history list for (`d.stopId`, midnight
of `d`) holding more than one event:

1. `a` = the first arrival in the list with the same stop id, vehicle id and
   trip id as `d`. Stop if none.
2. `p` = the first arrival in the list with a different vehicle id, a
   different trip id, the same stop id, a time earlier than `a`, and either on
   the same calendar day as `a` or less than the maximum headway before it.
   Stop if none.
3. `headway = a.time − p.time`; `dwell = d.time − a.time` (ms).
4. Take the sample only if all hold: `d` has a schedule adherence within
   bounds (`transitclock.prediction.dwell.minSceheduleAdherence` seconds early,
   `transitclock.prediction.dwell.maxSceheduleAdherence` seconds late; both
   int, default 600 — the misspelling is part of the property names); `p` has
   no schedule adherence or one within the same bounds;
   `min < dwell < max` with `transitclock.prediction.dwell.minDwellTimeAllowedInModel`
   (long, default 1000 in this class, ms) and
   `transitclock.prediction.dwell.maxDwellTimeAllowedInModel` (long, default
   120000, ms); and `min < headway < max` with
   `transitclock.prediction.dwell.minHeadwayAllowedInModel` (long, default
   1000, ms) and `transitclock.prediction.dwell.maxHeadwayAllowedInModel`
   (long, default 3600000, ms).
5. Under key (`a.tripId`, `d.stopPathIndex`, dwell): if no model exists, create
   one and give it the sample (dwell, headway) once; if one exists, give it the
   sample *twice*. Store the model.

Errors are printed and swallowed.
*Source: `core/dataCache/ehcache/scheduled/DwellTimeModelCache.java` `addSample()` (both overloads).*

**Quirk.** The double sample in step 5 is an evident slip (one call inside the
"exists" branch, one after it). It changes model output, so copy it for parity
or fix it knowingly. Also, `minDwellTimeAllowedInModel` is registered twice
with different defaults: 1000 here and 0 in the dwell data filter (PRED-192);
each use keeps its own default when the property is unset.

**[PRED-170]** (Extended) *Dwell model: running sample mean (`DwellAverage`).*
Keeps the most recent `transitclock.prediction.dwell.average.samplesize` (int,
default 5) dwell samples (integer ms), discarding the oldest. Headway is
ignored. Prediction: `Statistics.filteredMean(samples, limit)` with `limit` =
`transitclock.prediction.dwell.average.fractionlimit` (double, default 0.7):
compute the integer mean (sum divided by count, truncated; a single value is
its own mean); while more than two values remain, remove the one value with
the largest absolute distance from the mean among those whose ratio to the
mean (inverted if above 1) is below `limit`, and recompute; return the mean
when nothing is removed. The full definition of `filteredMean` is in
`09-travel-times-and-prediction-accuracy.md`.
*Source: `core/predictiongenerator/scheduled/dwell/DwellAverage.java`; `statistics/Statistics.java` `filteredMean()`.*

**[PRED-171]** (Extended) *Dwell model: recursive least squares (`DwellRLS`).*
A one-variable linear model of `y = log10(dwell ms)` on `x = headway ms` with
an intercept and forgetting factor `λ` = `transitclock.prediction.rls.lambda`
(double, default 0.75; must be in (0, 1]). Samples are fed as
`(x, y) = (headway, log10(dwell))`. The first sample is only remembered. The
second sample triggers the initial fit on the two remembered points
(PRED-172). Every later sample is a recursive update (PRED-173). Prediction
for headway `h`: nothing until the initial fit exists; then
`truncate-to-int(10 ^ (w0 × h + w1))`. There is no clamp inside the model; the
caller clamps negative results to 0 (PRED-250), and the sample filter of
PRED-166 bounds what is learned.
*Source: `core/predictiongenerator/scheduled/dwell/DwellRLS.java`; `scheduled/dwell/rls/TransitClockRLS.java`.*

**[PRED-172]** (Extended) *RLS initial fit.* With the design matrix `X` whose
rows are `[x_i, 1]` and the target vector `y`: `w = [w0, w1]` is the
least-squares solution of `X w = y` (computed by singular value
decomposition). `V` is **not** the textbook `(XᵀX)⁻¹`. It is `(T·Tᵀ)⁻¹`, where
`T` is the lower triangle, diagonal included, of `XᵀX`. For the two remembered
points, with `S1 = x0 + x1` and `S2 = x0² + x1²`:

```
V = [[ (1 + S1²/4) / S2²,  -S1 / (4·S2) ],
     [ -S1 / (4·S2),        1/4         ]]
```

When `x0 = x1` (the two samples have the same headway) the least-squares
solution is not unique. Use the minimum-norm one, which the singular value
decomposition gives: with `m = (y0 + y1) / 2`, `w0 = m·x0 / (x0² + 1)` and
`w1 = m / (x0² + 1)`. Do not divide by `x1 − x0`: the resulting infinity or
NaN would never leave the model.

*Source: Smile 1.5.1 `smile.regression.RLS` constructor, `smile.math.matrix.SVD.CholeskyOfAtA()` and `Cholesky` (the dependency declared in `transitclock/pom.xml`; library run).*

**Quirk (library bug).** Smile 1.5.1 hands the undecomposed `XᵀX` to a
`Cholesky` constructor that stores its argument as if it were already the
factor. The first fit is unaffected, but `V` sets how strongly later samples
move the model. With the textbook value the model reacts far more: for the
samples (headway, dwell) = (300000, 20000), (600000, 40000), (450000, 90000)
ms and λ = 0.75, the predicted dwell at headway 450000 is 28393 ms in Java and
would be 47311 ms with `(XᵀX)⁻¹`. A reimplementation MUST use the formula above
to match Java.

**[PRED-173]** (Extended) *RLS update with a sample `(x, y)`.* With
`x1 = [x, 1]`:

```
v   = 1 + x1ᵀ · V · x1
if 1/v is NaN: fail ("no longer invertible")
u   = V · x1
V   = (V - u·uᵀ / v) / λ          // every element
u'  = V · x1                       // with the updated V
err = y - (w0·x + w1)              // with the old w
w   = w + u' · err
```

*Source: Smile 1.5.1 `smile.regression.RLS.learn(double[], double)` (bytecode).*

**[PRED-185]** (Extended) *Stop-path prediction cache.* Holds the
`PredictionForStopPath` records of PRED-083 for analysis queries
(`10-service-interfaces.md`, prediction-analysis service). Key: (trip id,
stop-path index, kind = travel time); value: the list of records in insertion
order. Configured retention: 1 hour after write, one in-memory entry.
*Source: `core/dataCache/StopPathPredictionCache.java`; `ehcache.xml`.*

**Quirk (Java defects; do not copy).** The cache cannot be created in a running
Core: its class opens a second Ehcache manager on a persistence directory that
is already locked (as in the Quirk under ARRDEP-154), and the shipped
configuration also declares it with key and value types (`java.lang.Long`,
`java.lang.String`) that differ from the ones the code requests. Either raises
a Java `Error` the first time the cache is touched. If it could be created,
adding the first record for a key would still dereference the absent entry and
fail. The cache is touched only when PRED-083 is enabled
(`transitclock.core.storeTravelTimeStopPathPredictions`, which therefore breaks
prediction generation for every generator, the default one included, and with it
the arrivals and departures of the same report; observed) or an analysis query is
made. A reimplementation MUST implement the
cache as specified above, and MUST keep it independent of the other caches
(Security note under IPC-190 in `10-service-interfaces.md`).

### 3.15 Observed travel times, data filters and the last-vehicle generator

**[PRED-190]** (Extended) *Observed travel time.* For a (departure event,
arrival event) pair the observed travel time is `arrival.time − departure.time`
in ms when both are present, the first really is a departure and the second an
arrival, and the pair is accepted by the travel-time data filter (PRED-191);
otherwise it is −1 ("no usable observation").
`transitclock.core.maxTravelTime` (int, default 1800000, ms) is registered but
not used.
*Source: `core/TravelTimeDetails.java` `getTravelTime()`, `sanityCheck()`.*

**[PRED-191]** (Extended) *Travel-time data filter.* The filter is chosen by
`transitclock.core.predictiongenerator.datafilter.traveltime` (string, default
`org.transitclock.core.predictiongenerator.datafilter.TravelTimeDataFilterImpl`).
The default accepts a pair when all hold:

- both events are present;
- `min < arrival.time − departure.time < max` (both strict) with
  `transitclock.prediction.travel.minTravelTimeAllowedInModel` (long, default
  1000, ms) and `transitclock.prediction.travel.maxTravelTimeAllowedInModel`
  (long, default 1200000, ms);
- if the arrival has a schedule adherence: it is within bounds, *and* the
  departure has a schedule adherence that is within bounds. If the arrival has
  none, the departure's adherence is not examined.

Bounds are `transitclock.prediction.travel.minSceheduleAdherence` (int, default
600, seconds) as the allowed earliness and
`transitclock.prediction.travel.maxSceheduleAdherence` (int, default 600,
seconds) as the allowed lateness. Each rejection is logged as a warning.
*Source: `core/predictiongenerator/datafilter/TravelTimeDataFilterImpl.java` `filter()`; `TravelTimeFilterFactory.java`.*

**Quirk.** Events read from the histories have lost their schedule adherence
(IPC-285 in `10-service-interfaces.md`). In Java this has two effects, both
observed. In PRED-153 the arrival is new and the departure comes from the
history, so every pair that ends at the last stop of a trip, where the arrival
has a scheduled time, is rejected, and no average travel time is ever recorded
for the last stop path. In PRED-200 and PRED-220 both events come from the
history, so the adherence limits reject nothing; the same holds for `p` in
PRED-166. A reimplementation that keeps the adherence, as IPC-285 recommends,
records the former and applies the limits in the latter.

**[PRED-192]** (Extended) *Dwell-time data filter.* Chosen by
`transitclock.core.predictiongenerator.datafilter.dwelltime` (string, default
`org.transitclock.core.predictiongenerator.datafilter.DwellTimeDataFilterImpl`).
The default accepts an (arrival, departure) pair when both are present; the
departure has a schedule adherence within bounds
(`transitclock.prediction.dwell.minSceheduleAdherence` /
`maxSceheduleAdherence`, see PRED-166); the arrival has none or one within
bounds; and `min < departure.time − arrival.time < max` with
`transitclock.prediction.dwell.minDwellTimeAllowedInModel` (long, default 0 in
this class, ms) and `transitclock.prediction.dwell.maxDwellTimeAllowedInModel`
(long, default 120000, ms). In the reference configuration this filter is used
only by the memcached dwell-model backend (§5); the default dwell-model cache
applies the equivalent inline rules of PRED-166.
*Source: `core/predictiongenerator/datafilter/DwellTimeDataFilterImpl.java`; `DwellTimeFilterFactory.java`.*

**[PRED-193]** (Extended) *Observed dwell time.* For an (arrival, departure)
pair the observed dwell is `departure.time − arrival.time` ms when both are
present, of the right kinds, and the difference lies in
`[0, transitclock.core.maxDwellTime]` (int, default 600000, ms; inclusive);
otherwise −1.
*Source: `core/DwellTimeDetails.java`.*

**[PRED-200]** (Extended) *Travel time of the last vehicle over a stop path.*
Given the current vehicle's state and a cursor:

1. If the cursor is at stop path 0 with segment index 0, there is no result.
2. Let `to` be the cursor's stop id and `from` the stop id of the *previous
   stop path* of the cursor. When the cursor's stop-path index is greater than
   0 that is the stop path before it in the same trip. When the cursor is at
   stop path 0 (which, after step 1, means with a non-zero segment index —
   the vehicle is part-way along the first stop path of its trip, and this
   can only be the first iteration of the walk) it is: on a block with a
   schedule, the **last stop path of the previous trip of the block** (trip
   index − 1); on a no-schedule block, the last stop path of the same trip
   (the loop closes on itself). Read the stop histories (PRED-146) of both
   stops for the calendar day of the current match's AVL time. If either is
   missing, there is no result.
3. Scan the `from` list newest first for the first event that is a departure,
   belongs to a different vehicle, and — when the *current vehicle's current
   trip* has a direction id — has that same direction id.
4. For that departure only, find in the `to` list (newest first) the first
   arrival with the same vehicle id and trip id. If none, there is no result;
   older departures are not tried.
5. If the observed travel time (PRED-190) of the pair is greater than 0, the
   result is the pair. Otherwise apply PRED-201 and there is no result.

Because only the current calendar day's lists are read, the first vehicle of a
day never has a last-vehicle result, and the route is not checked: any other
vehicle that served both stops in the right direction qualifies.
*Source: `core/PredictionGenerator.java` `getLastVehicleTravelTime()`, `findMatchInList()`.*

**Quirk.** When the cursor is at stop path 0 with a non-zero segment index on
the **first trip of a block that has a schedule** (trip index 0), step 2 has
no previous stop path and Java raises a null-pointer error; every caller
catches it and falls back. Treat it as "no result". On any later trip of the
block the previous trip supplies the `from` stop, as step 2 says, and a
result is possible.

**[PRED-201]** (Extended) When step 5 of PRED-200 finds a pair whose observed
travel time is not greater than 0 (rejected by the filter, or non-positive), a
`Travel time exception` prediction event (PRED-084) MUST be written with the
description `<arrival> : <departure>` and the pair's stop ids, vehicle id and
times.
*Source: `core/PredictionGenerator.java` `getLastVehicleTravelTime()`.*

**[PRED-202]** (Extended) *Last-vehicle generator.* `travelTimeForPath` returns
the observed travel time of PRED-200 for the cursor when there is a result
(label `LAST VEHICLE` for PRED-083); otherwise, or on any error, the default
travel time. The other two hooks are the defaults.
*Source: `core/predictiongenerator/lastvehicle/LastVehiclePredictionGeneratorImpl.java`.*

### 3.16 Historical-average generators

**[PRED-210]** (Extended) *Scheduled historical average.* With `minDays` =
`transitclock.prediction.data.average.mindays` (int, default 1):

- `travelTimeForPath`: read the scheduled average cache (PRED-153) under
  (cursor's trip id, cursor's stop-path index, travel time). When an average
  exists and its count ≥ `minDays`, return the average (a 64-bit float)
  truncated to a 64-bit integer number of ms (label `HISTORICAL AVERAGE`).
  Otherwise fall back to PRED-202.
- `stopTimeForPath`: the same with kind dwell time; fall back to the default
  stop time.
- `travelTimeFromMatchToEndOfStopPath`: the default (PRED-013).

*Source: `core/predictiongenerator/scheduled/average/HistoricalAveragePredictionGeneratorImpl.java`.*

**Quirk.** When the average is used, Java still evaluates the fallback — the
whole of PRED-202 and, below it, the default hook — only to print its value
in a debug message, and then discards it. The evaluation has side effects:
with `transitclock.core.storeTravelTimeStopPathPredictions` enabled it queues
and caches a second PRED-083 record for the same stop path with the
fallback's label (`LAST VEHICLE` or `TRANSITIME DEFAULT`), and it can write
the `Travel time exception` event of PRED-201. The same happens in
`stopTimeForPath`, where the fallback (the default stop time) has no side
effect. The frequency variant (PRED-211) does not evaluate its fallback when
the average is used. A reimplementation SHOULD NOT evaluate the fallback when
its value is not used; the returned times are the same either way.

**[PRED-211]** (Extended) *Frequency historical average.* Same as PRED-210 with
these differences: the cache is the frequency average cache (PRED-155); the
key also carries the time bucket (PRED-150) of the AVL report's time; the
average is used only when the vehicle state has a recorded trip start time for
its current trip counter (PRED-052), otherwise the generator falls back
immediately; the property `transitclock.prediction.data.average.mindays` is
shared with PRED-210.
*Source: `core/predictiongenerator/frequency/traveltime/average/HistoricalAveragePredictionGeneratorImpl.java`.*

**[PRED-212]** (Extended) *Frequency average, remainder of the current stop
path.* `travelTimeFromMatchToEndOfStopPath`: read the frequency average under
(match's trip id, stop-path index, travel time, bucket of the match's AVL
time). When usable (count ≥ `minDays`; the trip-start-time condition of
PRED-211 is *not* applied here), compute, in 64-bit floating point and in
this order,

```
remainingFraction = (L - x) / L
value             = average * remainingFraction
result            = truncate(value)                 // 64-bit integer ms
```

with `L` the stop-path length and `x` the match's distance along it. The
division comes before the multiplication; `(average × (L − x)) / L` can
differ in the last bit and therefore in the truncated result. The untruncated
`value` is what the PRED-083 record holds (label
`PARTIAL HISTORICAL AVERAGE`). Otherwise the default (PRED-013).
*Source: same class, `expectedTravelTimeFromMatchToEndOfStopPath()`.*

### 3.17 History of one trip over previous days

**[PRED-220]** (Extended) *Previous days' travel times for a stop path.* Inputs:
trip id, stop-path index, a start day (midnight), a trip start time (seconds;
scheduled start for scheduled trips, time bucket for frequency trips), a
look-back limit `D` in days and a wanted count `n`. For `i = 1, 2, …, D`,
stopping as soon as `n` observations have been collected:

1. Read the trip history (PRED-141/142) under (trip id, start day − `i` days
   at midnight, trip start time). Skip the day if there is none.
2. Take the first event in the list that is an arrival with the given
   stop-path index; skip the day if none.
3. Find its previous departure (PRED-143); skip the day if none.
4. Collect the pair if its observed travel time (PRED-190) is not −1 and the
   travel-time filter accepts it.

The result is ordered most recent day first. Days on which the trip did not
run simply contribute nothing; service calendars are not consulted.
*Source: `core/PredictionGenerator.java` `lastDaysTimes()`, `getArrival()`.*

### 3.18 Kalman-filter generators

**[PRED-230]** (Extended) *Filter equations.* Inputs: the last vehicle's travel
time `last` (ms), a non-empty array `h[0..n−1]` of historical travel times
(ms, integers) and the previous error value `e` (double).

```
average    = (h[0] + ... + h[n-1]) / n            // 64-bit integer sum and integer division, then converted to double
variance   = sum((h[i] - average)^2) / n          // population variance, floating point
gain       = (e + variance) / (e + (2 * variance))
loopGain   = 1 - gain
historical = average      if transitclock.prediction.kalman.useaverage (boolean, default true)
             h[n-1]       otherwise
prediction = (loopGain * last) + (gain * historical)
newError   = variance * gain
```

`n = 0` is an error. The outputs are `prediction` and `newError` (doubles).
Everything after the first line is 64-bit floating point, evaluated one
operation at a time with the grouping shown. In the variance each difference
`h[i] − average` is squared by multiplying it by itself and the squares are
added to a running total in index order, starting from 0.0; the total is then
divided by `n`. `last`, `h[n−1]` and `n` are integers converted to double
where they are used. The two products of `prediction` are each rounded before
they are added (in Go, `float64(loopGain*last) + float64(gain*historical)`;
see the porting note on numeric conversions in §5).
*Source: `core/predictiongenerator/kalman/KalmanPrediction.java` `predict()`, `historicalAverage()`, `historicalVariance()`, `gain()`, `filterError()`.*

**Quirk.** (1) The average is truncated by integer division before the
variance is computed. (2) The new error multiplies the variance by `gain`,
although the code's parameter is named for the loop gain. (3) When
`variance = 0` and `e = 0` (identical history, and an error value that has
decayed to 0, which happens after one such step because `newError = 0`) the
gain is 0/0 = NaN; the prediction is NaN, which truncates to a travel time of
0 ms, and NaN is stored as the new error and poisons later predictions that
read it. A reimplementation MUST reproduce (1) and (2) for numeric parity and
SHOULD guard (3) by falling back when the gain is not finite; see Open
questions.

**[PRED-231]** (Extended) *Scheduled Kalman generator, `travelTimeForPath`.*

1. `alt` = the default travel time for the cursor (PRED-015; this also emits
   the `TRANSITIME DEFAULT` record of PRED-083 when enabled).
2. `lastObs` = PRED-200 for the cursor. If none, return `alt`.
3. `hist` = PRED-220 with: trip id and scheduled start time of the *vehicle's
   current trip* (not the cursor's trip); the cursor's stop-path index; start
   day = midnight of the AVL report's time; `D` =
   `transitclock.prediction.data.kalman.maxdaystoseach` (int, default 21,
   days); `n` = `transitclock.prediction.data.kalman.maxdays` (int, default 3).
4. If `hist` has fewer than `transitclock.prediction.data.kalman.mindays` (int,
   default 3) entries, return `alt`.
5. Build `h` from `hist` in reverse, so `h` runs oldest to newest.
6. `e` = the Kalman error (PRED-160) stored under (trip id, stop-path index),
   where the stop-path index is that of `lastObs`'s arrival event and the trip
   is the **first trip of the block** named by that event's block id (Quirk
   below), or, when none is stored,
   `transitclock.prediction.data.kalman.initialerrorvalue` (double, default
   100).
7. Apply PRED-230 with `last` = observed travel time of `lastObs`.
   `result = truncate(prediction)`.
8. Store `newError` in the Kalman error cache under the *cursor's* (trip id,
   stop-path index).
9. Apply PRED-233. Emit the `KALMAN` record of PRED-083 when enabled. Return
   `result`.

Any error in steps 2–9 returns `alt`.
*Source: `core/predictiongenerator/scheduled/traveltime/kalman/KalmanPredictionGeneratorImpl.java` `getTravelTimeForPath()`, `lastVehiclePredictionError()`.*

**Quirk.** Step 3 uses the vehicle's current trip even when the cursor has
moved into a later trip of the block, so for later trips the history looked up
is that of the current trip at the same stop-path index (or nothing, if that
index does not exist there). Copy for parity, or fix knowingly.

**Quirk (probable bug).** The intent of step 6 is to read the error left by the
previous vehicle's trip. Events read from the history have trip index 0 and no
service id (IPC-285 in `10-service-interfaces.md`), so Java takes the trip at
index 0 of the block instead (observed). It finds the block by its id alone,
among the service ids in effect at the system time; when there is none the step
fails and the result is `alt`. On a block of several trips the error is
therefore usually that of an earlier trip, or absent. A reimplementation SHOULD
use the trip id of the arrival event; the resulting times then differ from
Java's (AT-PRED-068 gives both).

**[PRED-233]** (Extended) *Prediction-variation event (scheduled).* With
`pct = |100 × ((result − alt) / alt)|` — the integer difference `result − alt`
is converted to double and divided by `alt` first, the quotient is multiplied
by 100, and the absolute value is taken last — when
`(pct × alt) / 100 >` `transitclock.prediction.data.kalman.tresholdForDifferenceEventLog`
(int, default 60000, ms) and `pct >`
`transitclock.prediction.data.kalman.percentagePredictionMethodDifferencene`
(int, default 50), log a warning and write a `Prediction variation` prediction
event (PRED-084) with description
`Kalman predicts : <result> Super predicts : <alt>` and the stop ids, vehicle
id and times of `lastObs`. The prediction itself is not changed.
*Source: same method.*

**[PRED-234]** (Extended) *Kalman, remainder of the current stop path.* When
`transitclock.prediction.data.kalman.usekalmanforpartialstoppaths` (boolean,
default true) is true, `travelTimeFromMatchToEndOfStopPath` computes

```
full              = travelTimeForPath(match's Indices)       // 64-bit integer ms
remainingFraction = (L - x) / L                              // 64-bit float
result            = truncate(full * remainingFraction)       // full converted to double; 64-bit integer ms
```

The division comes before the multiplication. Obtaining `full` runs the
whole of PRED-231 (including storing the error and events) for the current
stop path. When the parameter is false, the fallback chain's value is used.
`stopTimeForPath` is inherited unchanged from the fallback chain.
*Source: `expectedTravelTimeFromMatchToEndOfStopPath()` in both Kalman classes.*

**Quirk.** After computing `result`, Java also evaluates the fallback chain's
`travelTimeFromMatchToEndOfStopPath` only to print it in a debug message. In
the scheduled variant that is the default hook (PRED-013), which has no side
effect. In the frequency variant it is PRED-212, which with
`transitclock.core.storeTravelTimeStopPathPredictions` enabled queues and
caches a `PARTIAL HISTORICAL AVERAGE` record (PRED-083) whose value is not
used. A reimplementation SHOULD NOT evaluate the fallback here.

**[PRED-235]** (Extended) *Frequency Kalman generator.* As PRED-231 and
PRED-234, including both Quirks under PRED-231, with these differences: `alt` comes from the frequency chain
(PRED-211); the trip start time passed to PRED-220 is the time bucket
(PRED-150) of the AVL report's time; the look-back limit defaults to 30 days
(same property name as step 3; see §4); `h` is *not* reversed, so it runs
newest to oldest; and instead of PRED-233, when `pct` (computed exactly as in
PRED-233, division first) `>` the percentage threshold (no ms threshold) a
*vehicle event* of type `Prediction variation` is written (`06-matching.md`
owns vehicle events) with `predictable = true`, `becameUnpredictable = false`
and the description
`Predictions for <cursor> have more that a <threshold> difference. Kalman predicts : <result> Super predicts : <alt>`,
where `<threshold>` is the percentage threshold and `<cursor>` is Java's
debugging text for the cursor,
`Indices [blockId=…, tripId=…, tripIndex=…, stopPathIndex=…, segmentIndex=…]`.
*Source: `core/predictiongenerator/frequency/traveltime/kalman/KalmanPredictionGeneratorImpl.java`.*

**Quirk.** Because `h` is not reversed in the frequency variant, setting
`useaverage = false` there uses the *oldest* of the collected days as the
historical value, whereas the scheduled variant uses the most recent.

### 3.19 Dwell-time generators

**[PRED-250]** (Extended) *Dwell-time generator (scheduled and frequency).*
`stopTimeForPath`:

1. `base` = the fallback chain's stop time (scheduled: default stop time;
   frequency: PRED-211).
2. If the vehicle state has no headway (`07-arrivals-departures-headways-holding.md`),
   return `base`.
3. If `base ≤ 0`, return `base`. (A stop with zero configured stop time never
   gets a modelled dwell.)
4. If a dwell model cache is configured (PRED-165), ask it to predict for key
   (cursor's trip id, stop-path index, dwell[, time bucket of the AVL time in
   the frequency variant]) and the headway's value in ms. No prediction →
   `base`. A negative prediction → 0. Otherwise the prediction.

The travel-time hooks are inherited (scheduled: PRED-231/234; frequency:
PRED-235).
*Source: `core/predictiongenerator/scheduled/dwell/DwellTimePredictionGeneratorImpl.java`; `core/predictiongenerator/frequency/dwell/rls/DwellTimePredictionGeneratorImpl.java`.*

When no dwell model cache is configured, step 4 returns `base`.

**Quirk.** An error raised inside steps 1–4 (for example by the model) is
logged, after which Java fails with a null-pointer error while returning the
unset result, which aborts prediction generation for that vehicle and AVL
report. A reimplementation SHOULD return `base` instead.
Also, the frequency variant asks with a key that includes a time bucket while
the reference cache (PRED-166) stores models under keys without one, so the
frequency variant finds a model only with a cache backend that buckets by time
(§5).
Also, on every path except the one where the model returns a prediction, the
frequency variant asks the fallback chain for `base` twice. When dwell
records are stored (PRED-083) each call queues one, so Java writes two
identical records. A reimplementation SHOULD ask once.

### 3.20 Bias adjusters

**[PRED-260]** (Extended) `transitclock.core.predictiongenerator.biasabjuster`
(string, default unset; the misspelling is part of the name) optionally names a
bias adjuster, a function from a prediction horizon in ms to an adjusted
horizon in ms, applied as described in PRED-040. When unset no adjustment is
made.
*Source: `core/predictiongenerator/bias/BiasAdjusterFactory.java`.*

**[PRED-261]** (Extended) *Linear adjuster*
(`org.transitclock.core.predictiongenerator.bias.LinearBiasAdjuster`). With
`rate` = `org.transitclock.core.predictiongenerator.bias.linear.rate` (double,
default 0.0006) and `updown` =
`org.transitclock.core.predictiongenerator.bias.linear.updown` (int, default
−1), for horizon `p` (integer ms):

```
percentage = (p / 100) * rate                              // p / 100 is 64-bit integer division; the product is double
result     = truncate(p + (((percentage / 100) * p) * updown))   // double; truncated to a 64-bit integer
```

*Source: `core/predictiongenerator/bias/LinearBiasAdjuster.java` `adjustPrediction()`.*

**[PRED-262]** (Extended) *Exponential adjuster*
(`org.transitclock.core.predictiongenerator.bias.ExponentialBiasAdjuster`).
With `b` = `org.transitclock.core.predictiongenerator.bias.exponential.b`
(double, default 1.1), `a` = `….exponential.a` (double, default 0.5), `c` =
`….exponential.c` (double, default −0.5) and `updown` = `….exponential.updown`
(int, default −1):

```
x          = (p / 1000) / 60                               // two 64-bit integer divisions: whole minutes; then converted to double
percentage = ((b ^ x) * a) - c                             // double; b ^ x is Java Math.pow(b, x)
result     = truncate(p + (updown * ((percentage / 100) * p)))   // double; truncated to a 64-bit integer
```

The product `(b ^ x) × a` is rounded before `c` is subtracted (in Go,
`float64(math.Pow(b, x)*a) - c`). Java's `Math.pow` and Go's `math.Pow` are
different implementations and can differ in the last bit, so a result that
falls within a few units in the last place of a whole number of ms can differ
by 1 ms between the two.

*Source: `core/predictiongenerator/bias/ExponentialBiasAdjuster.java` `adjustPrediction()`.*

**Quirk.** The class comment gives the formula as `y = a·bˣ + c`; the code
subtracts `c`. With the default `c = −0.5` the percentage at a horizon of 0 is
1.0, not 0.0. Specify the code. Both adjusters keep the last computed
percentage in a shared field, so `getPercentage` is not safe under concurrent
use; nothing in the prediction path reads it.

### 3.21 Unused code in scope

**[PRED-270]** (Legacy) The following exist but are not called anywhere in the
prediction path and need not be reimplemented: a helper named "mean absolute
percentage error" that actually returns `sum(|actual − prediction_i|) / n`
with integer division (`predictiongenerator/performance/MeanAbsolutePercentageError.java`);
and `PredictionGenerator.getLastVehicleIndices()` and `getClosetVechicle()`
with their configuration parameter
`transitclock.prediction.closestvehiclestopsahead` (int, default 2).
*Source: as named.*

## 4. Configuration

Property names are exact, including misspellings. "Reqs" lists where the
parameter takes effect.

### 4.1 Default generator and prediction cache (Core)

| Property | Type | Default | Unit | Effect | Reqs |
|---|---|---|---|---|---|
| `transitclock.core.predictionGeneratorClass` | string | `org.transitclock.core.PredictionGeneratorDefaultImpl` | — | Selects the generator | PRED-001, PRED-002 |
| `transitclock.core.maxPredictionsTimeSecs` | int | 2700 | s | How far ahead of the AVL time real-vehicle predictions extend; also the cut-off applied when predictions are read by stop | PRED-033, PRED-120 |
| `transitclock.core.useArrivalPredictionsForNormalStops` | boolean | true | — | Arrival (true) or departure (false) predictions at ordinary mid-trip stops | PRED-040 |
| `transitclock.core.useExactSchedTimeForWaitStops` | boolean | true | — | Show the schedule time, not the stop-time-padded time, at wait stops | PRED-044 |
| `transitclock.core.maxLateCutoffPredsForNextTripsSecs` | int | 2147483647 | s | Lateness beyond which predictions for later trips are flagged uncertain | PRED-037 |
| `transitclock.core.deadheadingShortVersusLongDistance` | float | 1000.0 | m | Boundary between the two crow-flies speeds | PRED-010 |
| `transitclock.core.shortDistanceDeadheadingSpeed` | float | 4.0 | m/s | Crow-flies speed up to the boundary | PRED-010 |
| `transitclock.core.longDistanceDeadheadingSpeed` | float | 10.0 | m/s | Crow-flies speed beyond the boundary | PRED-010 |
| `transitclock.core.defaultBreakTimeSec` | int | 0 | s | Break time of a layover stop that has none configured | PRED-043 |
| `transitclock.core.onlyNeedArrivalDepartures` | boolean | false | — | When true, no predictions are generated | PRED-003 |
| `transitclock.core.maxPredictionTimeForDbSecs` | int | 1800 | s | Horizon below which predictions are persisted; ≤ 0 disables | PRED-080 |
| `transitclock.prediction.returnArrivalPredictionForEndOfTrip` | boolean | false | — | When false, hide groups that hold only end-of-trip predictions at a stop that also has a prediction that is not end-of-trip (arrival or departure) | PRED-120 |
| `transitclock.core.generateHoldingTimeWhenPredictionWithin` | long | 0 | ms | Horizon within which a holding time is generated per prediction | PRED-060 |
| `useHoldingTimeInPrediction` | boolean | false | — | Extend the walk by the holding time after arrivals | PRED-061 |
| `transitclock.core.storeTravelTimeStopPathPredictions` | boolean | false | — | Write per-stop-path travel-time records | PRED-083 |
| `transitclock.core.storeDwellTimeStopPathPredictions` | boolean | false | — | Write per-stop-path dwell records (frequency average only) | PRED-083 |

### 4.2 Schedule-based predictions (Extended)

| Property | Type | Default | Unit | Effect | Reqs |
|---|---|---|---|---|---|
| `transitclock.schedBasedPreds.pollingRateMsec` | int | 240000 | ms | Interval between runs | PRED-090 |
| `transitclock.schedBasedPreds.processImmediatelyAtStartup` | boolean | false | — | Skip the initial sleep | PRED-090 |
| `transitclock.schedBasedPreds.beforeStartTimeMinutes` | int | 60 | min | How long before block start a synthetic vehicle is created | PRED-091, PRED-095 |
| `transitclock.schedBasedPreds.afterStartTimeMinutes` | int | 8 | min | How long after block start creation is still allowed and after which the synthetic vehicle is canceled or removed; negative = until block end and never canceled | PRED-091, PRED-095 |
| `transitclock.schedBasedPreds.cancelTripOnTimeout` | boolean | true | — | Cancel (true) or remove (false) once past the after-start limit | PRED-096 |

### 4.3 History caches (Extended)

| Property | Type | Default | Unit | Effect | Reqs |
|---|---|---|---|---|---|
| `transitclock.core.cache.tripDataHistoryCache` | string | `org.transitclock.core.dataCache.ehcache.frequency.TripDataHistoryCache` | — | Trip history implementation | PRED-141, PRED-142 |
| `transitclock.core.cache.stopArrivalDepartureCache` | string | `org.transitclock.core.dataCache.ehcache.StopArrivalDepartureCache` | — | Stop history implementation | PRED-146 |
| `transitclock.core.cache.errorCacheClass` | string | `org.transitclock.core.dataCache.ehcache.KalmanErrorCache` | — | Kalman error cache implementation | PRED-160 |
| `transitclock.core.cache.dwellTimeModelCache` | string | unset | — | Dwell model cache implementation; unset disables dwell modelling | PRED-165 |
| `transitclock.core.dwelltime.model` | string | `org.transitclock.core.predictiongenerator.scheduled.dwell.DwellAverage` | — | Dwell model type (`…DwellAverage` or `…DwellRLS`) | PRED-165 |
| `transitclock.core.frequency.cacheIncrementsForFrequencyService` | int | 10800 | s | Time-bucket width for frequency data | PRED-150 |
| `transitclock.core.frequency.minTravelTimeFilterValue` | int | 0 | ms | Lower bound (exclusive) for frequency travel-time samples | PRED-155 |
| `transitclock.core.frequency.maxTravelTimeFilterValue` | int | 600000 | ms | Upper bound (exclusive) | PRED-155 |
| `transitclock.core.frequency.minDwellTimeFilterValue` | int | 0 | ms | Lower bound (exclusive) for frequency dwell samples | PRED-155 |
| `transitclock.core.frequency.maxDwellTimeFilterValue` | int | 600000 | ms | Upper bound (exclusive) | PRED-155 |
| `transitclock.core.maxDwellTime` | int | 600000 | ms | Upper bound (inclusive) for scheduled dwell observations | PRED-193 |
| `transitclock.core.maxTravelTime` | int | 1800000 | ms | Registered, unused | PRED-190 |
| `transitclock.tripdatacache.tripDataCacheMaxAgeSec` | int | 1296000 | s | Registered, unused | PRED-145 |
| `transitime.tripdatacache.tripDataCacheMaxAgeSec` | int | 345600 | s | Registered, unused | PRED-146 |
| `transitclock.prediction.dwell.minDwellTimeAllowedInModel` | long | 1000 (model cache) / 0 (data filter) | ms | Lower bound (exclusive) for dwell samples | PRED-166, PRED-192 |
| `transitclock.prediction.dwell.maxDwellTimeAllowedInModel` | long | 120000 | ms | Upper bound (exclusive) | PRED-166, PRED-192 |
| `transitclock.prediction.dwell.minHeadwayAllowedInModel` | long | 1000 | ms | Lower bound (exclusive) for the headway of a dwell sample | PRED-166 |
| `transitclock.prediction.dwell.maxHeadwayAllowedInModel` | long | 3600000 | ms | Upper bound (exclusive); also the look-back for a previous arrival across midnight | PRED-166 |
| `transitclock.prediction.dwell.minSceheduleAdherence` | int | 600 | s | Allowed earliness for dwell samples | PRED-166, PRED-192 |
| `transitclock.prediction.dwell.maxSceheduleAdherence` | int | 600 | s | Allowed lateness for dwell samples | PRED-166, PRED-192 |
| `transitclock.prediction.dwell.average.samplesize` | int | 5 | samples | Window of the `DwellAverage` model | PRED-170 |
| `transitclock.prediction.dwell.average.fractionlimit` | double | 0.7 | ratio | Outlier limit of the `DwellAverage` model | PRED-170 |
| `transitclock.prediction.rls.lambda` | double | 0.75 | — | Forgetting factor of the `DwellRLS` model | PRED-171 |

Startup reload of these caches is driven by
`transitclock.core.cacheReloadStartTimeStr`,
`transitclock.core.cacheReloadEndTimeStr` and
`transitclock.cache.core.daysPopulateHistoricalCache`, which are specified in
`02-configuration-and-runtime.md`.

### 4.4 Alternative generators, filters and bias (Extended)

| Property | Type | Default | Unit | Effect | Reqs |
|---|---|---|---|---|---|
| `transitclock.core.predictiongenerator.datafilter.traveltime` | string | `org.transitclock.core.predictiongenerator.datafilter.TravelTimeDataFilterImpl` | — | Travel-time data filter | PRED-191 |
| `transitclock.core.predictiongenerator.datafilter.dwelltime` | string | `org.transitclock.core.predictiongenerator.datafilter.DwellTimeDataFilterImpl` | — | Dwell-time data filter | PRED-192 |
| `transitclock.prediction.travel.minTravelTimeAllowedInModel` | long | 1000 | ms | Lower bound (exclusive) for travel-time observations | PRED-191 |
| `transitclock.prediction.travel.maxTravelTimeAllowedInModel` | long | 1200000 | ms | Upper bound (exclusive) | PRED-191 |
| `transitclock.prediction.travel.minSceheduleAdherence` | int | 600 | s | Allowed earliness | PRED-191 |
| `transitclock.prediction.travel.maxSceheduleAdherence` | int | 600 | s | Allowed lateness | PRED-191 |
| `transitclock.prediction.data.average.mindays` | int | 1 | observations | Minimum count before a historical average is used | PRED-210, PRED-211 |
| `transitclock.prediction.kalman.useaverage` | boolean | true | — | Use the mean of the history (true) or its last element (false) | PRED-230 |
| `transitclock.prediction.data.kalman.mindays` | int | 3 | days | Minimum history size for Kalman | PRED-231 |
| `transitclock.prediction.data.kalman.maxdays` | int | 3 | days | History size wanted | PRED-231 |
| `transitclock.prediction.data.kalman.maxdaystoseach` | int | 21 (scheduled) / 30 (frequency) | days | Look-back limit | PRED-231, PRED-235 |
| `transitclock.prediction.data.kalman.initialerrorvalue` | double | 100 | — | Error value when none is cached | PRED-231 |
| `transitclock.prediction.data.kalman.usekalmanforpartialstoppaths` | boolean | true | — | Use Kalman for the remainder of the current stop path | PRED-234 |
| `transitclock.prediction.data.kalman.percentagePredictionMethodDifferencene` | int | 50 | % | Difference from the fallback above which an event is written | PRED-233, PRED-235 |
| `transitclock.prediction.data.kalman.tresholdForDifferenceEventLog` | int | 60000 | ms | Absolute difference also required (scheduled only) | PRED-233 |
| `transitclock.core.predictiongenerator.biasabjuster` | string | unset | — | Bias adjuster class | PRED-260 |
| `org.transitclock.core.predictiongenerator.bias.linear.rate` | double | 0.0006 | — | Linear adjuster rate | PRED-261 |
| `org.transitclock.core.predictiongenerator.bias.linear.updown` | int | −1 | sign | −1 shortens, +1 lengthens | PRED-261 |
| `org.transitclock.core.predictiongenerator.bias.exponential.a` | double | 0.5 | — | Exponential adjuster multiplier | PRED-262 |
| `org.transitclock.core.predictiongenerator.bias.exponential.b` | double | 1.1 | — | Exponential adjuster base | PRED-262 |
| `org.transitclock.core.predictiongenerator.bias.exponential.c` | double | −0.5 | — | Exponential adjuster constant (subtracted) | PRED-262 |
| `org.transitclock.core.predictiongenerator.bias.exponential.updown` | int | −1 | sign | −1 shortens, +1 lengthens | PRED-262 |
| `transitclock.prediction.closestvehiclestopsahead` | int | 2 | stops | Registered, unused | PRED-270 |

**Quirk.** Two property names are registered by more than one class with
different defaults: `…kalman.maxdaystoseach` (21 and 30) and
`…dwell.minDwellTimeAllowedInModel` (1000 and 0). In Java each registration
keeps its own default and all see the same configured value. A Go port MUST
preserve the per-use defaults.

## 5. Porting notes

**Porting note — generator polymorphism.** The Java design is a class
hierarchy with three overridable methods. In Go, model the generator as one
walk function parameterized by an interface with the three hooks, and build
each alternative as a wrapper that holds its fallback (the chains in
PRED-002).

**Porting note — numeric conversions.** Every `truncate` in §3 is a Java
narrowing cast. Go's `int64(f)` on NaN or out-of-range values is
implementation-defined, so guard explicitly: NaN → 0, saturate at the limits.
Integer divisions (PRED-230 average, PRED-261, PRED-262, `Statistics.filteredMean`)
must stay integer divisions. `delay` (PRED-070) uses truncation toward zero,
which Go's `/` on integers also does. Narrowing a 64-bit integer to 32 bits
(PRED-040, PRED-042) keeps the low 32 bits in both languages. The Go compiler
may fuse a floating-point multiply and a following add or subtract into one
instruction (it does on arm64, ppc64, s390x and riscv64), which changes the
last bit of a result and therefore a truncation that lands on an integer
boundary (AT-PRED-075, AT-PRED-086). Wrap the product in an explicit
`float64(...)` conversion wherever a product feeds an addition or
subtraction: `x − k × segLen` in PRED-012, the two products of `prediction`
in PRED-230, `(b ^ x) × a − c` in PRED-262, and the interpolation
`from + (to − from) × ratio` of the effective schedule difference
(`06-matching.md` MATCH-268) that `delay` is derived from. Expressions made
only of divisions, additions and a final multiplication (PRED-010, PRED-013,
PRED-014, PRED-212, PRED-234) cannot be fused. Stop-path lengths come from
`03-utilities.md` UTIL-011, whose porting note explains why they can differ
from Java's in the last bit even when all of this is done; the consequence
for this section is the 1 ms of the quirk under PRED-014.

**Porting note — concurrency.** AVL reports for different vehicles are
processed on several threads (`06-matching.md`), so the prediction cache and
every history cache are accessed concurrently. Java guards each destination
group (update, expire, remove, copy), the per-(route, stop) list during
lookup-or-create, and the read and write methods of the history, average,
Kalman error and dwell model caches with monitors; `updatePredictions` as a
whole is not atomic, only each group update is. The guarantees a port must
keep are those stated in PRED-111 and PRED-113; readers work on copies
(PRED-120). The vehicle state used by a walk is locked by the caller for the
duration of AVL processing.

**Porting note — time zone.** Midnight truncation (PRED-139) and the time
bucket (PRED-150) use the process default time zone through `Calendar` and
commons-lang `DateUtils.truncate`. Use the agency time zone explicitly. On
the day clocks go back, only times before 02:00 are an hour off the wall-clock
difference from 02:00. On the day they go forward 02:00 does not exist: Java uses
03:00 daylight time, so 08:15 is 18900 s after it; Go's
`time.Date` gave 01:00 standard time in a test, and so 22500 s. A reimplementation
MAY use either.

**Porting note — cache backends.** The history caches are implemented three
times in Java: Ehcache 3 (the defaults, configured in
`transitclock/src/main/resources/ehcache.xml`, persistence directory
`/usr/local/transitclock/cache/`), Apache JCS (`cache.ccf`, disk swap under
`${user.home}/jcs_swap`) and memcached (`transitclock.cache.memcached.host`,
string, default `127.0.0.1`; `transitclock.cache.memcached.port`, int, default
11211). Only the Ehcache behavior is normative (§3.11–3.14). A Go port needs
one backend: an in-process map with the retention rules of PRED-145, PRED-146,
PRED-160 and PRED-165, optionally persisted so history survives restarts;
without persistence, the startup reload (PRED-144, PRED-147, PRED-154) is the
only source of history after a restart, and Kalman errors and dwell models
start empty. The JCS and memcached variants differ from the normative
behavior in ways a port does not need to copy: the JCS frequency trip history
buckets by the event's own time; the JCS dwell caches use their own
`transitclock.prediction.rls.*` and `org.transitclock.core.dataCache.jcs.*`
parameters and one of them discards a model whose prediction exceeds the
maximum dwell; the memcached trip history key omits the trip start time and
entries expire after 28 days (stop history 1 day, dwell models 7 days, Kalman
errors 28 days).

**Porting note — Ehcache expiry semantics.** "Idle for N days" (time-to-idle)
restarts on every read or write of the entry; "N after write" (time-to-live)
does not restart on reads. Entry counts are limits of the in-memory tier;
older entries overflow to disk up to the stated size and are evicted beyond
it.

**Porting note — RLS.** Java uses Smile 1.5.1 `smile.regression.RLS`. PRED-172
and PRED-173 are the complete algorithm for the one-regressor case; no library
is needed. Headways are large numbers (10⁵–10⁶ ms) while the response is a
base-10 logarithm (about 3–5), so `XᵀX` is badly conditioned; use float64
throughout and expect agreement with Java to several significant digits, not
bit-for-bit. A general-purpose RLS library will not reproduce Java, because
of the initial `V` of PRED-172. The model objects are serialized into the cache in Java; a port
must persist `w`, `V`, the sample count and the first remembered sample if it
persists models.

**Porting note — identity removal.** PRED-114 removes by object identity. In
Go, store pointers in the group lists and compare pointers.

**Porting note — reflective configuration.** Cache, filter, model and adjuster
implementations are chosen by Java class name. Keep the class-name strings as
accepted configuration values mapped to the corresponding Go implementations,
and reject unknown names at startup rather than at first use.

## 6. Acceptance tests

Paths of existing tests are relative to `transitclock/src/test/java/org/transitclock/`.
Unless a test says otherwise, all configuration parameters have their defaults.

Three fixtures are used by several tests. A fourth, Fixture G, holds values
recorded from the Java system and is defined with the tests that use it, in
subsection 6.9.

**Fixture W (walk).** The agency time zone is `UTC`. Epoch
`A = 1700000000000` (2023-11-14 22:13:20 UTC, 80 000 s into the day). Block
`B1` has a schedule and exactly one trip `T1` on route `R1`, with start time
79 900 s and four stop paths. No stop is a wait stop or a layover stop. Every
stop has a schedule time.

| Stop path | Ends at stop | Length (m) | Travel-time segments (ms) | Stop time (ms) | Schedule time (s into day) |
|---|---|---|---|---|---|
| 0 | `S0` | 50 | [5000] | 10000 | departure 79 900 |
| 1 | `S1` | 300 | [10000, 20000, 30000] | 15000 | departure 80 020 |
| 2 | `S2` | 200 | [40000] | 20000 | departure 80 060 (= `A + 60000`) |
| 3 | `S3` | 400 | [50000, 50000] | 0 | arrival 80 200 |

Vehicle `V1` is matched on stop path 1 at 150 m along it, not at a stop, from
an AVL report with time `A` that is not schedule-based. System time is
`A + 1000`. The vehicle has no real-time schedule adherence, is not delayed
and is not canceled.

With these values every prediction of a walk from the fixture has
`delay = 40` and `tripStartEpochTime = A − 100000`. Arithmetic
(`06-matching.md` MATCH-268, interpolation case): ratio 150 / 300 = 0.5;
effective schedule time `truncate(79900 + (80020 − 79900) × 0.5)` = 79 960 s
= `A − 40000`; difference `A − (A − 40000)` = +40 000 ms; 40000 / 1000 = 40,
positive because the vehicle is 40 s behind the schedule. The trip start
79 900 s is `A − 100000`.

**Fixture N (cache).** `N = 1709641800000`. Route with short name `10`, id
`r10`. Stops `S3` (stop code 3003) and `S9` are served by route `10`.

**Fixture H (history).** Agency time zone `America/New_York`. Day
`D = 2024-03-05`; midnight of `D` is `1709614800000`. Times written `D hh:mm:ss`
are local wall-clock times on that day (`D 08:00:00` = `1709643600000`).
Scheduled trip `T1` has start time 28800 s and stop paths 0–3 ending at stops
`S0`–`S3`.

### 6.1 Travel-time primitives

#### AT-PRED-001 — Crow-flies travel time
- Covers: PRED-010
- Source: existing test `core/TravelTimesTest.java` `travelTimeAsTheCrowFlies_shortDistanceUsesShortSpeed`, `_longDistanceCombinesBothSpeeds`, `_exactCutoffTreatsAsShort`, `_zeroDistanceReturnsZero` (the tests compute expectations from the configured values; with defaults they are the numbers below)
- Given: boundary 1000.0 m, short speed 4.0 m/s, long speed 10.0 m/s

| Distance (m) | Arithmetic | Result (ms) |
|---|---|---|
| 0 | 0 / 4 × 1000 | 0 |
| 500 | 500 / 4 × 1000 | 125000 |
| 1000 | 1000 / 4 × 1000 (boundary counts as short) | 250000 |
| 3000 | (1000 / 4 + 2000 / 10) × 1000 | 450000 |

#### AT-PRED-002 — Crow-flies time from a layover
- Covers: PRED-011
- Source: existing test `core/TravelTimesTest.java` `travelTimeFromLayoverArrivalToNewLoc_nonLayoverReturnsZero`, `_noPreviousStopReturnsZero`, `_computesCrowFliesFromPreviousStop`
- Given: a match and a new location (47.6100, −122.3000)
- Then:
  - match not at a layover → 0;
  - match at a layover with no match at the previous stop → 0;
  - match at a layover whose previous stop path ends at (47.6000, −122.3000) → equals AT-PRED-001's function applied to the distance between the two points, and is greater than 0.

#### AT-PRED-003 — Position within travel-time segments
- Covers: PRED-012, PRED-013, PRED-014
- Source: derived; first row is existing test `core/PredictionGeneratorDefaultImplTest.java` `expectedTravelTimeFromMatchToEndOfStopPath_delegatesToTravelTimes`
- Given: a stop path of length `L` with segments `tt`, match at `x` metres

| L | tt (ms) | x | k | fraction | To end (ms) | From start (ms) |
|---|---|---|---|---|---|---|
| 100 | [10000] | 0 | 0 | 0 | 10000 | 0 |
| 300 | [10000, 20000, 30000] | 0 | 0 | 0 | 10000 + 20000 + 30000 = 60000 | 0 |
| 300 | [10000, 20000, 30000] | 150 | 1 | 0.5 | 20000 × 0.5 + 30000 = 40000 | 10000 + 20000 × 0.5 = 20000 |
| 300 | [10000, 20000, 30000] | 250 | 2 | 0.5 | 30000 × 0.5 = 15000 | 30000 + 30000 × 0.5 = 45000 |
| 300 | [10000, 20000, 30000] | 300 | 3 → clamped to 2 | 1.0 | 0 | 30000 + 30000 = 60000 |

#### AT-PRED-004 — Whole-stop-path lookups
- Covers: PRED-015
- Source: existing test `core/TravelTimesTest.java` `expectedTravelTimeForStopPath_returnsStopPathTravelTimeFromTrip`, `expectedStopTimeForStopPath_returnsStopTimeFromTrip`; `core/PredictionGeneratorDefaultImplTest.java` `getTravelTimeForPath_returnsIndicesTravelTimeWhenStoreFlagOff`, `getStopTimeForPath_delegatesToTravelTimes`
- Then:
  - a trip whose stop path 3 has travel time 60000 ms → expected travel time for Indices at stop path 3 is 60000;
  - a trip whose stop path 0 has stop time 15000 ms → expected stop time at stop path 0 is 15000;
  - the default `travelTimeForPath` hook with `storeTravelTimeStopPathPredictions` false, for Indices whose stop-path travel time is 12345 → 12345;
  - the default `stopTimeForPath` hook for Indices at stop path 2 with stop time 30000 → 30000.

#### AT-PRED-005 — Wait-stop adjustment
- Covers: PRED-017
- Source: derived
- Given: a stop whose scheduled departure is 28800 s (08:00:00)

| Start time of day (s) | Accumulated t (ms) | Comparison | Result (ms) |
|---|---|---|---|
| 28500 | 33000 | 28500000 + 33000 < 28800000 | (28800 − 28500) × 1000 = 300000 |
| 28790 | 33000 | 28790000 + 33000 ≥ 28800000 | 33000 |
| 28500 | 300000 | 28500000 + 300000 = 28800000, not less | 300000 |

A stop with no schedule time returns `t` unchanged.

#### AT-PRED-006 — Travel time between matches on different stop paths
- Covers: PRED-018
- Source: derived
- Given: Fixture W's trip; `match1` on stop path 1 at 150 m; `match2` on stop path 3 at 100 m; time of day 30000 s
- When: the expected travel time between the matches is computed
- Then: 140000 ms.
  Arithmetic: to end of stop path 1 = 40000; + stop time of stop path 1 =
  15000 → 55000; stop path 2 is earlier than stop path 3: + 40000 travel
  + 20000 stop → 115000; from start of stop path 3 to 100 m (segment length
  200, `k` = 0, fraction 0.5) = 25000 → 140000.

#### AT-PRED-007 — Travel time between matches on the same stop path, and backwards
- Covers: PRED-018
- Source: derived
- Given: Fixture W's trip; neither stop is a wait stop
- Then:
  - `match1` at stop path 1, 50 m; `match2` at stop path 1, 250 m → 40000 ms.
    Arithmetic: to end from 50 m = 10000 × 0.5 + 20000 + 30000 = 55000;
    − 60000 (whole path) = −5000; + from start to 250 m = 45000 → 40000.
  - `match1` at stop path 2; `match2` at stop path 1 (earlier on a scheduled block) → 0.

#### AT-PRED-008 — Travel time between matches across a wait stop
- Covers: PRED-017, PRED-018
- Source: derived
- Given: a scheduled trip whose stop path 0 has length 60 m, segments [6000], stop time 30000 and ends at a wait stop with scheduled departure 28800 s; stop path 1 as in Fixture W. `match1` on stop path 0 at 30 m; `match2` on stop path 1 at 150 m.

| Time of day (s) | Arithmetic | Result (ms) |
|---|---|---|
| 28500 | 3000 + 30000 = 33000; wait-stop adjustment → 300000; + 20000 | 320000 |
| 28790 | 3000 + 30000 = 33000; no adjustment; + 20000 | 53000 |

#### AT-PRED-009 — Scheduled departure time of a wait stop as an epoch time
- Covers: PRED-016
- Source: derived (day handling per `Time.getEpochTime`, `03-utilities.md`)
- Given: Fixture H's time zone and day (midnight of `D` = 1709614800000)

| Stop | Scheduled departure (s) | Reference time | Result |
|---|---|---|---|
| not a wait stop | 28800 | `D 07:55:00` (1709643300000) | −1 |
| wait stop without a schedule time | — | `D 07:55:00` | −1 |
| wait stop | 28800 | `D 07:55:00` | 1709614800000 + 28800000 = 1709643600000 |
| wait stop | 600 | `D 23:30:00` (1709699400000) | 1709701800000: `D 00:10:00` is more than 20 h before the reference, so one day (86400000 ms) is added |

### 6.2 Default generator

#### AT-PRED-010 — Default generator and horizon
- Covers: PRED-001, PRED-033
- Source: existing test `core/PredictionGeneratorDefaultImplTest.java` `getMaxPredictionsTimeSecs_defaultIs45Minutes`; the generator selection is derived from the default of `transitclock.core.predictionGeneratorClass`
- Then: with no configuration, the generator in use is the default generator and its prediction horizon is 2700 seconds.

#### AT-PRED-011 — Basic walk produces arrivals to the end of the block
- Covers: PRED-030, PRED-031, PRED-032, PRED-035, PRED-038, PRED-040, PRED-045, PRED-052, PRED-070
- Source: derived
- Given: Fixture W
- When: predictions are generated
- Then: exactly three predictions, all with `isArrival = true`, `isDelayed = false`, `vehicleId = V1`, `routeId = R1`, `tripId = T1`, `blockId = B1`, `avlTime = A`, `schedBasedPred = false`, `affectedByWaitStop = false`, `freqStartTime = −1`, `tripCounter = 0`, `delay = 40`, `tripStartEpochTime = A − 100000`, and `actualPredictionTime = predictionTime`:

| Stop | predictionTime | atEndOfTrip | Arithmetic |
|---|---|---|---|
| `S1` | A + 40000 | false | remaining travel on stop path 1 (AT-PRED-003 row 3) |
| `S2` | A + 95000 | false | 40000 + stop time 15000 + travel 40000 |
| `S3` | A + 215000 | true | 95000 + stop time 20000 + travel 100000 |

The walk ends because the block has no further trip.
- And: if the vehicle state is marked delayed, the same three predictions are returned with the same times and `isDelayed = true`.

#### AT-PRED-012 — Departure predictions for ordinary stops
- Covers: PRED-040, PRED-045
- Source: derived
- Given: Fixture W with `transitclock.core.useArrivalPredictionsForNormalStops = false`
- Then:

| Stop | isArrival | predictionTime | Arithmetic |
|---|---|---|---|
| `S1` | false | A + 55000 | 40000 + stop time 15000 |
| `S2` | false | A + 115000 | 55000 + travel 40000 + stop time 20000 (no stop time added twice) |
| `S3` | true | A + 215000 | 115000 + travel 100000; last stop of the trip is always an arrival |

#### AT-PRED-013 — Horizon cut-off
- Covers: PRED-033
- Source: derived
- Given: Fixture W with `transitclock.core.maxPredictionsTimeSecs = 100` (limit `A + 100000`)
- Then:
  - with arrival predictions: `S1` (A + 40000) and `S2` (A + 95000) only; the walk time after `S2` is A + 215000, which is not below the limit;
  - with `useArrivalPredictionsForNormalStops = false`: `S1` (A + 55000) only; the `S2` departure at A + 115000 exceeds the limit, is discarded and ends the walk.

#### AT-PRED-014 — Predictions not in the future are dropped
- Covers: PRED-034
- Source: derived
- Given: Fixture W but system time `A + 95000`
- Then: only `S3` at A + 215000 is returned (`S1` at A + 40000 is past; `S2` at A + 95000 is not strictly later than the system time).

#### AT-PRED-015 — Schedule-based AVL report ignores the horizon
- Covers: PRED-033, PRED-070
- Source: derived
- Given: Fixture W with `maxPredictionsTimeSecs = 100` and the AVL report flagged schedule-based
- Then: all three predictions of AT-PRED-011 are returned, each with `schedBasedPred = true`.

#### AT-PRED-016 — Wait-stop departure prediction
- Covers: PRED-041, PRED-042, PRED-043, PRED-044
- Source: derived
- Given: AVL time `A = 1700000000000`; the cursor is at a wait stop; `t` is the walk's arrival time; `crow` is the crow-flies time from the AVL location to the end-of-path location of the cursor's stop path (PRED-041); `sched` is the scheduled departure as an epoch time (−1 = none). All times in the table are offsets from `A` in ms.

| # | t | crow | sched | Stop time | Break (s) | Exact-time flag | arrival | deadheading | predictionTime | actualPredictionTime |
|---|---|---|---|---|---|---|---|---|---|---|
| 1 | 120000 | 30000 | 600000 | 20000 | 0 | true | 120000 | no | 600000 | 600000 |
| 2 | 700000 | 30000 | 600000 | 20000 | 0 | true | 700000 | no | 700000 | 720000 |
| 3 | 700000 | 30000 | 600000 | 20000 | 0 | false | 700000 | no | 720000 | 720000 |
| 4 | 500000 | 30000 | 600000 | 20000 | 300 | true | 500000 | no | 600000 | 800000 |
| 5 | 10000 | 125000 | 60000 | 20000 | 300 | true | 125000 | yes | 125000 | 145000 |
| 6 | 120000 | 0 | −1 | 20000 | 0 | true | 120000 | no | 120000 | 140000 |

  Arithmetic: row 1 `max(120000 + 20000, 600000)`; row 2 `max(720000, 600000)`,
  shown `max(700000, 600000)`; row 4 `max(520000, 600000) = 600000 < 500000 +
  300000`, so 800000, while the shown time stays `max(500000, 600000)`; row 5
  `A + 125000 > A + 10000` so deadheading, `max(145000, 60000)`, no break;
  row 6 shown `max(A + 120000, −1)`.
- Then: every row yields a departure prediction (`isArrival = false`) with `affectedByWaitStop = true`, and the walk continues from `actualPredictionTime` without adding the stop time again.

#### AT-PRED-022 — Wait-stop influence carries to later stops
- Covers: PRED-035, PRED-042, PRED-044, PRED-045
- Source: derived
- Given: Fixture W, except that stop `S2` is a wait stop (not a layover stop) whose scheduled departure, as an epoch time, is `A + 60000`, and the crow-flies time from the AVL location to the end of the stop path leading to `S2` (PRED-041) is 20000 ms
- When: predictions are generated
- Then:

| Stop | isArrival | predictionTime | actualPredictionTime | affectedByWaitStop |
|---|---|---|---|---|
| `S1` | true | A + 40000 | A + 40000 | false |
| `S2` | false | A + 95000 | A + 115000 | true |
| `S3` | true | A + 215000 | A + 215000 | true |

  Arithmetic for `S2`: arrival A + 95000 (later than A + 20000, so not
  deadheading); `max(95000 + 20000, 60000) = 115000`; shown time
  `max(95000, 60000) = 95000`. `S3` = 115000 + travel 100000, with no stop
  time added after a departure prediction.

#### AT-PRED-017 — De-duplication where one trip ends and the next begins
- Covers: PRED-036, PRED-045
- Source: derived
- Given: Fixture W extended with a second trip `T2` (same route, start time 81 700 s; `T1` starts at 79 900 s) whose stop path 0 ends at `S3`, has segments [0] and stop time 0 and is not a wait stop, followed by a stop path 1 to stop `S4` with segments [60000]
- When: predictions are generated
- Then: there is exactly one prediction for `S3`, with `predictionTime = A + 215000`, `tripId = T2` and `atEndOfTrip = false`; and one for `S4` at `A + 275000` on `T2`.
  Arithmetic: the `T1` arrival at `S3` and the `T2` prediction at `S3` are both at A + 215000 (stop time 0, travel 0), so they share a key; `T2` starts later, so it replaces `T1`'s.

#### AT-PRED-018 — Frequency-based loop
- Covers: PRED-050, PRED-051, PRED-052
- Source: derived
- Given: `A = 1700000000000`; a no-schedule block with one trip `F1` whose end time is later than every time of day in the test; stop paths: 0 → stop `LA`, segments [0], stop time 10000; 1 → stop `LB`, length 200 m, segments [60000], stop time 10000; 2 → stop `LA`, segments [60000], stop time 10000; no wait stops. Every stop path has a schedule time (for example 0, 70 and 140 s, the offsets a frequency-based trip carries in `stop_times.txt`); they are needed only so that the effective schedule difference can be computed, and `delay` is not asserted in this test (PRED-070, quirk). Vehicle matched on stop path 1 at 100 m; AVL time `A`; system time `A + 1000`; vehicle trip counter 0 with no recorded trip start times; `transitclock.core.maxPredictionsTimeSecs = 200`.
- When: predictions are generated
- Then: exactly three predictions are returned (order not significant):

| Stop | predictionTime | tripCounter | freqStartTime |
|---|---|---|---|
| `LB` | A + 30000 | 0 | −1 |
| `LA` | A + 110000 | 1 | A + 100000 |
| `LB` | A + 180000 | 1 | A + 100000 |

  and the vehicle state now records trip start time `A + 100000` for trip counter 1 and nothing for counter 2.
  Arithmetic: `LB` at 30000; + stop 10000 + travel 60000 = 100000 at the last
  stop (suppressed; becomes the start time of loop 1); + stop 10000 = 110000 at
  stop path 0 with no travel added; + stop 10000 + travel 60000 = 180000; the
  next walk time, 250000, is beyond the 200000 limit.
- And: generating again from the same state does not change the recorded start time for counter 1.

#### AT-PRED-019 — Late vehicle marks later trips as uncertain
- Covers: PRED-037
- Source: derived
- Given: the two-trip block of AT-PRED-017; `transitclock.core.maxLateCutoffPredsForNextTripsSecs = 300`
- Then:
  - vehicle 400 s late (schedule adherence −400000 ms): predictions on `T1` have `lateAndSubsequentTripSoMarkAsUncertain = false`; predictions on `T2` have it `true`;
  - vehicle 300 s late: all `false` (not strictly later than the cut-off);
  - vehicle with no schedule adherence: all `false`.

#### AT-PRED-020 — Which predictions are persisted
- Covers: PRED-080
- Source: derived
- Given: the three predictions of AT-PRED-011 (horizons 40000, 95000 and 215000 ms)

| `maxPredictionTimeForDbSecs` | Rows queued |
|---|---|
| 1800 (default) | `S1`, `S2`, `S3` |
| 95 | `S1` only (95000 is not strictly below 95000) |
| 0 | none |

#### AT-PRED-021 — Generation is skipped when only arrivals/departures are needed
- Covers: PRED-003
- Source: derived
- Given: Fixture W with `transitclock.core.onlyNeedArrivalDepartures = true`
- When: the match is processed
- Then: no prediction is generated, persisted or placed in the prediction cache.

#### AT-PRED-023 — Holding time extends the walk
- Covers: PRED-060, PRED-061
- Source: derived
- Given: Fixture W; `useHoldingTimeInPrediction = true`; a holding-time generator that, for the `S1` prediction, returns a holding record with arrival time `A + 40000` and holding time `A + 70000`, and returns nothing for other stops
- Then: `S1` is at A + 40000, `S2` at A + 125000 and `S3` at A + 245000.
  Arithmetic: holding 70000 − 40000 = 30000 > stop time 15000, so the walk
  adds the stop time *and* the holding: 40000 + 15000 + 30000 + 40000 =
  125000; 125000 + 20000 + 100000 = 245000.
- And: if the holding time is `A + 50000` (10000 ms, not greater than the stop time 15000), the times are those of AT-PRED-011.
- And: with `transitclock.core.generateHoldingTimeWhenPredictionWithin = 60000` and system time `A + 1000`, the generator is also consulted once per prediction whose time is within 60000 ms of the system time (only `S1`, at 39000 ms), and a returned record is put in the holding-time cache and on the vehicle state (the required result; a running Java Core fails at that step, Quirk under ARRDEP-154 in `07-arrivals-departures-headways-holding.md`); with the default 0 this never happens.

#### AT-PRED-085 — Returned predictions are logged
- Covers: PRED-081
- Source: derived
- Given: Fixture W but system time `A + 95000` (the situation of AT-PRED-014), and a log capture at info level
- When: predictions are generated
- Then: the log holds at least one info-level entry for the `S3` prediction (stop `S3`, time `A + 215000`), and no info-level "generated prediction" entry for `S1` or `S2`, which are not returned. (Java writes two such entries for `S3`; the number and the text are not normative.)
- And: with Fixture W unchanged (system time `A + 1000`), there is at least one such entry for each of `S1`, `S2` and `S3`.

### 6.3 Schedule-based predictions

#### AT-PRED-025 — Creating a synthetic vehicle for an unassigned block
- Covers: PRED-090, PRED-091
- Source: derived
- Given: Fixture H's time zone and day; block `B7` in service on `D`, start time 28800 s (08:00:00), with a known start location; default `beforeStartTimeMinutes = 60`, `afterStartTimeMinutes = 8`

| System time | Other condition | Result |
|---|---|---|
| `D 06:59:00` (1709639940000) | — | nothing submitted |
| `D 07:30:00` (1709641800000) | no vehicle on `B7` | AVL report submitted (below) |
| `D 07:30:00` | a vehicle is already assigned to `B7` | nothing submitted |
| `D 08:09:00` (1709644140000) | no vehicle on `B7` | nothing submitted |

- Then: the submitted report has vehicle id `block_B7_schedBasedVehicle`, time 1709643600000 (`D 08:00:00`), the block's start location, source `Schedule`, assignment id `B7` and assignment type `BLOCK_FOR_SCHED_BASED_PREDS`.
- And (PRED-090): with default settings the first run happens 240000 ms after the module starts; with `processImmediatelyAtStartup = true` it happens at once; a run that takes 10000 ms is followed by a sleep of 230000 ms.

#### AT-PRED-026 — Timeout check for a synthetic vehicle
- Covers: PRED-095, PRED-096
- Source: derived
- Given: the synthetic vehicle of AT-PRED-025, matched with scheduled wait-stop departure `d = 1709643600000`; the block ends at 10:00:00; `afterStartTimeMinutes = 8` (limit `d + 480000 = 1709644080000`)

| now | cancelTripOnTimeout | Canceled before | Outcome |
|---|---|---|---|
| 1709644080000 | true | no | nothing (not strictly past the limit) |
| 1709644140000 | false | no | description returned → vehicle made unpredictable, predictions removed |
| 1709644140000 | true | no | state marked canceled; AVL report re-processed; nothing returned; regenerated predictions all have `isCanceled = true` |
| 1709644800000 | true | yes | nothing; no re-processing |
| `D 10:00:01` | either | either | description saying the block is no longer active |

- And: with `afterStartTimeMinutes = −1`, rows 2–4 all yield "nothing".

### 6.4 Prediction cache

#### AT-PRED-030 — Updating a destination group for one vehicle
- Covers: PRED-113
- Source: derived
- Given: a group holding, in order, predictions (vehicle @ predictionTime): `v4 @ 500`, `v1 @ 2000`, `v2 @ 3000`, `v3 @ 4000`
- When: it is updated for the new list [`v2 @ 4000`, `v2 @ 2500`] with current time 1000
- Then: the group holds `v1 @ 2000`, `v2 @ 2500`, `v3 @ 4000`, `v2 @ 4000`.
  Reasoning: `v2 @ 3000` is removed (same vehicle), `v4 @ 500` is removed
  (before 1000); `v2 @ 4000` finds no strictly later prediction and goes last,
  after the existing `v3 @ 4000`; `v2 @ 2500` goes before `v3 @ 4000`.

#### AT-PRED-031 — Replacing a vehicle's predictions across stops
- Covers: PRED-110, PRED-111, PRED-112, PRED-113, PRED-114, PRED-116, PRED-127
- Source: derived
- Given: Fixture N; a cache that was empty at startup; vehicle `V1` on a trip of route `10` with headsign `Downtown`; its old list is [`p1`: stop `S3` @ N + 60000, `p2`: stop `S9` @ N + 120000], both in the cache; system time `N`
- When: the cache is updated with old = [`p1`, `p2`] and new = [`q1`: stop `S9` @ N + 100000]
- Then: the group for (`10`, `S3`, `Downtown`) has no prediction; the group for (`10`, `S9`, `Downtown`) holds exactly `q1`.
- When: the vehicle is then made unpredictable (old = [`q1`], new absent)
- Then: no group holds a prediction for `V1`.

#### AT-PRED-032 — Query by route and stop: expiry, count limit and horizon
- Covers: PRED-120, PRED-121, PRED-123
- Source: derived
- Given: Fixture N; system time `N`; `maxPredictionsTimeSecs = 2700` (limit `N + 2700000`); the single group for (`10`, `S3`) holds predictions at `N − 5000`, `N + 60000`, `N + 120000`, `N + 3000000`

| Query | Returned prediction times |
|---|---|
| route `10`, stop `S3`, n = 5 | N + 60000, N + 120000 |
| route `r10` (the route id), stop `3003` (the stop code), n = 5 | the same |
| route `10`, stop `S3`, n = 1 | N + 60000 |

- And: after any of these queries the cached group no longer contains the `N − 5000` prediction, and still contains the `N + 3000000` one.
- And (PRED-123): the query for the list [(`10`, `S3`), (`10`, `S9`)] with n = 5, when nothing is cached for `S9`, returns two groups in that order: the `S3` group with N + 60000 and N + 120000, then a placeholder group for `S9` with no predictions.

#### AT-PRED-033 — End-of-trip arrivals are hidden when the stop also has other predictions
- Covers: PRED-120
- Source: derived
- Given: Fixture N; (`10`, `S3`) has group `G1` (headsign `Downtown`, direction `0`) with one prediction at N + 60000 with `atEndOfTrip = true`, and group `G2` (headsign `Uptown`, direction `1`) with one prediction at N + 120000 with `atEndOfTrip = false`

| `returnArrivalPredictionForEndOfTrip` | Direction filter | Groups returned |
|---|---|---|
| false | none | `G2` |
| true | none | `G1`, `G2` |
| false | `0` | one placeholder group with direction `0` and no predictions (`G1` is hidden, `G2` is the wrong direction) |
| false, and `G2` removed from the cache | none | `G1` (nothing to hide it in favor of) |

#### AT-PRED-034 — Placeholder and invalid arguments
- Covers: PRED-120
- Source: derived
- Given: Fixture N; no predictions cached for (`10`, `S9`)
- Then:
  - route `10`, stop `S9` → one group with route short name `10`, stop id `S9`, no headsign, zero predictions;
  - route `zz` (neither an id nor a short name) → invalid-argument error `Route zz not valid`;
  - route `10`, stop `nosuch` → invalid-argument error `Stop nosuch not a valid integer`;
  - route `10`, stop `424242` (no stop has this id or code) → invalid-argument error `Stop 424242 not valid`.

#### AT-PRED-035 — All predictions
- Covers: PRED-125
- Source: derived
- Given: Fixture N; group for (`10`, `S3`) holds predictions at N − 5000 and N + 60000; group for (`10`, `S9`) holds none; system time `N`
- When: all predictions are requested with n unlimited and latest time `N + 900000`
- Then: one group is returned, for `S3`, containing both predictions (no expiry on this path); no group is returned for `S9`.

#### AT-PRED-036 — Vehicle lookup at a route and stop
- Covers: PRED-124
- Source: derived
- Given: the cache of AT-PRED-032 where the prediction at N + 120000 belongs to vehicle `V2`
- Then: the lookup for (`V2`, `10`, `S3`) returns that prediction; the lookup for a vehicle with no prediction there returns nothing.

#### AT-PRED-037 — Query for a nearby stop
- Covers: PRED-126
- Source: derived
- Given: the cache of AT-PRED-032, where the group for (`10`, `S3`) has direction id `0`; the stop-by-location search yields (route `10`, a trip pattern with direction `0`, stop `S3`, distance 123.4 m)
- Then: the result for that stop is one group with `distanceToStop = 123.4` and predictions N + 60000 and N + 120000 (n = 5). For a trip pattern with direction `1` the result is one placeholder group with direction `1`, distance 123.4 and no predictions.

### 6.5 History caches and models

#### AT-PRED-040 — Running average
- Covers: PRED-152
- Source: derived
- Given: a new historical average (count 0, average 0)

| Update with | Arithmetic | count | average |
|---|---|---|---|
| 60000 | (0 × 0 + 60000) / 1 | 1 | 60000.0 |
| 66000 | (1 × 60000 + 66000) / 2 | 2 | 63000.0 |
| 63000 | (2 × 63000 + 63000) / 3 | 3 | 63000.0 |

#### AT-PRED-041 — Time bucket for frequency data
- Covers: PRED-150
- Source: derived
- Given: bucket width 10800 s; local times on one day

| Local time | Seconds since 02:00 | Bucket |
|---|---|---|
| 08:15:00 | 22500 | floor(22500 / 10800) × 10800 = 21600 |
| 14:00:00 | 43200 | 43200 |
| 01:00:00 | −3600 | floor(−3600 / 10800) × 10800 = −10800 |

#### AT-PRED-042 — Scheduled trip history and previous-event lookups
- Covers: PRED-139, PRED-141, PRED-143
- Source: derived
- Given: Fixture H; the scheduled trip-history variant; these events of `T1` by vehicle `V2` are added in this order: departure at stop path 1 (`S1`) `D 08:10:00`; arrival at stop path 2 (`S2`) `D 08:11:30`; departure at stop path 2 (`S2`) `D 08:11:50`
- Then:
  - the history under (`T1`, 1709614800000, 28800) lists the three events newest first: the `S2` departure, the `S2` arrival, the `S1` departure;
  - the history under (`T1`, midnight of the next day, 28800) and under (`T1`, 1709614800000, 30600) is absent;
  - the previous departure of the `S2` arrival is the `S1` departure;
  - the previous arrival of the `S2` departure is the `S2` arrival;
  - the previous departure of the `S1` departure is absent (wrong kind).

#### AT-PRED-043 — Frequency trip history rejects scheduled events
- Covers: PRED-142
- Source: derived
- Given: the frequency trip-history variant (the default)
- When: an event with no frequency start time is added
- Then: nothing is stored and an error is logged.
- When: an event of trip `F1` at `D 08:20:00` with frequency start time `D 08:15:00` is added
- Then: it is stored under (`F1`, 1709614800000, 21600) (bucket of 08:15:00, AT-PRED-041). This is the intended behavior stated in PRED-142; the Java implementation fails on the first event of a key (see the Quirk there), so this expectation cannot be checked against the Java system.

#### AT-PRED-044 — Stop history
- Covers: PRED-146
- Source: derived
- Given: Fixture H; events at stop `S2`: arrival of `V2` at `D 08:11:30`, departure of `V2` at `D 08:11:50`, arrival of `V3` at `D 08:21:00`
- Then: reading (`S2`, any time on `D`) returns the three events newest first (`V3` arrival, `V2` departure, `V2` arrival); reading (`S2`, any time on the next day) returns nothing.

#### AT-PRED-045 — Scheduled historical averages from events
- Covers: PRED-140, PRED-153
- Source: derived
- Given: Fixture H; scheduled trip-history variant; no event has a schedule adherence. The events of AT-PRED-042 are processed in order (trip history first, then the average cache, per PRED-140). On the next day `T1` is observed again: departure at stop path 1 at 08:10:00, arrival at stop path 2 at 08:11:36, departure at stop path 2 at 08:12:06.
- Then:

| After | Key | count | average (ms) | Arithmetic |
|---|---|---|---|---|
| day `D` | (`T1`, 2, travel) | 1 | 90000.0 | 08:11:30 − 08:10:00 |
| day `D` | (`T1`, 2, dwell) | 1 | 20000.0 | 08:11:50 − 08:11:30 |
| next day | (`T1`, 2, travel) | 2 | 93000.0 | (90000 + 96000) / 2 |
| next day | (`T1`, 2, dwell) | 2 | 25000.0 | (20000 + 30000) / 2 |

- And: no average exists under (`T1`, 1, travel), because there is no arrival at stop path 1, or under (`T1`, 1, dwell), because the departure at stop path 1 has no preceding arrival in the history.
- Note: these values assume an average cache that holds every key, which is the sizing the Quirk under PRED-154 recommends. The Java system as shipped gives this cache one entry, so there at most one of the two averages exists at a time and the count-2 rows are not reached; this expectation cannot be checked against the Java system as shipped.

#### AT-PRED-046 — Kalman error cache
- Covers: PRED-160
- Source: derived
- Given: an empty error cache; key (`T1`, 2)
- Then: reading the key returns nothing; after writing 133.5 the value is 133.5 with update counter 0; after writing 133.5 again the counter is still 0; after writing 160.0 the value is 160.0 and the counter is 1.

#### AT-PRED-047 — Taking dwell samples
- Covers: PRED-165, PRED-166, PRED-170
- Source: derived
- Given: Fixture H; dwell model cache enabled with the `DwellAverage` model; stop `S5` is at stop path 4 of trip `T2`. Stop history of `S5` on `D`: arrival of `V1` on trip `T1` at 08:00:00; arrival of `V2` on trip `T2` at 08:10:00 (no schedule adherence). Then the departure of `V2` on `T2` at 08:10:30 with schedule adherence 60 s late is offered as a sample.
- Then: a model is created under (`T2`, 4, dwell) with one sample: dwell 30000 ms, headway 600000 ms; predicting with any headway returns 30000.
- When: on the next day the same pattern occurs with the departure at 08:10:40 (dwell 40000 ms)
- Then: the model holds three samples (40000 twice, then 30000) and predicts 36666 (= 110000 / 3 truncated; no value is filtered because 30000 / 36666 ≈ 0.82 ≥ 0.7).
- And: a departure is *not* sampled when any of these holds: it has no schedule adherence; its adherence is 601 s late; the dwell is exactly 1000 ms; the headway is exactly 3600000 ms; there is no earlier arrival by a different vehicle on a different trip.

- An implementation that gives the second sample once (the fix described under PRED-166) holds two samples (40000, 30000) and predicts 35000.

#### AT-PRED-048 — `DwellAverage` window and outlier filter
- Covers: PRED-170
- Source: derived from the inputs of `DwellAverage.main()` in `core/predictiongenerator/scheduled/dwell/DwellAverage.java` (which prints, without asserting)
- Given: sample size 5, fraction limit 0.7
- When: the samples 1, 2, …, 12 are added
- Then: the model holds 12, 11, 10, 9, 8 and predicts 10 (= 50 / 5; nearest ratios 8 / 10 and 10 / 12 are not below 0.7).
- When: the samples 2, 2, 2, 2, 2, 9, 2, 2, 11, 2, 2, 2 are then added
- Then: the model holds, newest first, 2, 2, 2, 11, 2; the first mean is 19 / 5 = 3; 11 is removed as the worst outlier (ratio 3 / 11 ≈ 0.27); the mean of 2, 2, 2, 2 is 2 and nothing more is removed; the prediction is 2.

#### AT-PRED-049 — RLS update arithmetic
- Covers: PRED-172, PRED-173
- Source: derived (checked by running Smile 1.5.1 `smile.regression.RLS`)
- Given: initial fit on the points (1, 1) and (2, 3): `w = [2, −1]`, `XᵀX = [[5, 3], [3, 2]]`, `T = [[5, 0], [3, 2]]`, `T·Tᵀ = [[25, 15], [15, 13]]`, `V = [[0.13, −0.15], [−0.15, 0.25]]`
- When: the sample (3, 4) is learned
- Then (tolerance 1e-9): `u = V·[3, 1] = [0.24, −0.2]`, `v = 1 + (3 × 0.24 + 1 × (−0.2)) = 1.52`, `err = 4 − (2 × 3 − 1) = −1`, and

| λ | V after | w after | prediction at x = 3 |
|---|---|---|---|
| 1.0 | [[0.092105263, −0.118421053], [−0.118421053, 0.223684211]] | [1.842105263, −0.868421053] | 4.657894737 |
| 0.75 | [[0.122807018, −0.157894737], [−0.157894737, 0.298245614]] | [1.789473684, −0.824561404] | 4.543859649 |

  A prediction of 4.166666667 (λ = 1) or 3.888888889 (λ = 0.75) means that `V` was started from `(XᵀX)⁻¹`.

#### AT-PRED-050 — `DwellRLS` model
- Covers: PRED-171
- Source: derived
- Given: a new `DwellRLS` model
- Then:
  - with no sample, and with one sample (dwell 10000, headway 300000), predict returns nothing;
  - after a second sample (dwell 100000, headway 600000), predicting for headway 450000 returns 31622. Arithmetic: the fit passes through (300000, 4) and (600000, 5), so `y(450000) = 4.5` and `10^4.5 = 31622.78`, truncated;
  - predicting for headway 300000 returns a value within 1 of 10000.
- And given: a new model with the samples (dwell 20000, headway 300000) and (dwell 40000, headway 300000), whose headways are equal (PRED-172)
- Then: predicting for headway 300000 returns a value within 1 of 28284 (the minimum-norm fit gives `y = m = (log10 20000 + log10 40000) / 2`).

#### AT-PRED-051 — A stored RLS model predicts the same after a cache round trip
- Covers: PRED-165, PRED-171
- Source: existing test `core/predictiongenerator/kalman/dwell/RLSCache.java` (fits x = [0, 2, 3, 4], y = [0, 2, 3, 4], stores the model in a cache, reads it back)
- Then: the prediction for x = 5 from the model read back equals the prediction before storing. (Derived: the fit is the line y = x, so both are 5 within 1e-9.)

#### AT-PRED-052 — Reloading history gives the same averages as live operation
- Covers: PRED-144, PRED-147, PRED-154
- Source: derived
- Given: Fixture H; the scheduled trip-history variant; empty caches; the database holds the six events of AT-PRED-045 (both days)
- When: the trip history, then the stop history, then the scheduled average cache are reloaded for a period covering both days
- Then: the trip history and stop history contents equal those produced by processing the same six events live (by the rules exercised in AT-PRED-042 and AT-PRED-044), and the averages are (`T1`, 2, travel) = (2, 93000.0) and (`T1`, 2, dwell) = (2, 25000.0).
  Reasoning: the average reload processes events newest first, but every
  event's partner is already in the trip history, and the mean of {96000,
  90000} and of {30000, 20000} does not depend on order.
- Note: as in AT-PRED-045, the two averages assume an average cache that holds every key (Quirk under PRED-154); with the one-entry cache the Java system ships, at most one of them exists and this expectation cannot be checked against it.

#### AT-PRED-053 — Reading a frequency average by time bucket
- Covers: PRED-155
- Source: derived (read path only; see the Quirk under PRED-155 for why the write path cannot be exercised on the Java system)
- Given: bucket width 10800; the frequency average cache holds, for (`F1`, 1, dwell), one average (count 2, 25000.0) at bucket start 21600
- Then: reading (`F1`, 1, dwell, start 21600) returns (2, 25000.0); reading with start 10800 returns nothing (21600 is outside [10800, 21600)); reading with no start time returns nothing; reading (`F1`, 1, travel, start 21600) returns nothing.

### 6.6 Data filters and observations

#### AT-PRED-055 — Travel-time data filter and observed travel time
- Covers: PRED-190, PRED-191
- Source: derived
- Given: default limits (1000 ms, 1200000 ms, 600 s early, 600 s late); a departure and an arrival `Δ` ms later. Schedule adherence: positive = early, in ms; "—" = absent.

| Δ (ms) | Departure adherence | Arrival adherence | Accepted | Observed travel time |
|---|---|---|---|---|
| 90000 | — | — | yes | 90000 |
| 90000 | −900000 | — | yes (departure not examined when the arrival has none) | 90000 |
| 90000 | — | −60000 | no (arrival has one, departure has none) | −1 |
| 90000 | −60000 | −60000 | yes | 90000 |
| 90000 | −60000 | −600000 | yes (exactly at the bound) | 90000 |
| 90000 | −60000 | −600001 | no | −1 |
| 90000 | 600001 | −60000 | no | −1 |
| 1000 | — | — | no (not strictly above the minimum) | −1 |
| 1200000 | — | — | no (not strictly below the maximum) | −1 |

- And: a pair in which the "departure" is actually an arrival, or either event is absent, has observed travel time −1.

#### AT-PRED-056 — Observed dwell time and dwell-time data filter
- Covers: PRED-192, PRED-193
- Source: derived
- Given: an arrival and a departure `Δ` ms later; `transitclock.core.maxDwellTime = 600000`
- Then (observed dwell, PRED-193): Δ = 0 → 0; Δ = 600000 → 600000; Δ = 600001 → −1; Δ = −1 → −1.
- Then (default dwell filter, PRED-192, limits 0 and 120000 ms, 600 s): Δ = 30000 with departure adherence −60000 and no arrival adherence → accepted; the same with no departure adherence → rejected; Δ = 0 → rejected; Δ = 120000 → rejected; Δ = 30000 with departure adherence −60000 and arrival adherence 600001 → rejected.

### 6.7 Alternative generators

#### AT-PRED-060 — Generator fallback chains
- Covers: PRED-002
- Source: existing tests `core/predictiongenerator/frequency/traveltime/kalman/FrequencyKalmanPredictionGeneratorImplTest.java`, `core/predictiongenerator/scheduled/traveltime/kalman/ScheduledKalmanPredictionGeneratorImplTest.java`
- Then:
  - the frequency Kalman generator falls back, in order, to the frequency historical average, the last-vehicle and the default generators, and its default horizon is 2700 s;
  - the scheduled Kalman generator falls back directly to the default generator, and its `stopTimeForPath` for Indices at stop path 1 with stop time 25000 is 25000.

#### AT-PRED-061 — Travel time of the last vehicle
- Covers: PRED-084, PRED-200, PRED-201, PRED-202
- Source: derived
- Given: Fixture H; current vehicle `V1` on a trip with direction id `0`, match AVL time `D 08:25:00`; the cursor is at stop path 2 (`S2`), previous stop `S1`. No event has a schedule adherence.

| Stop history of `S1` (departures) | Stop history of `S2` (arrivals) | Result |
|---|---|---|
| `V1` 08:20:00; `V2` trip `T9` dir `0` 08:10:00 | `V2` trip `T9` 08:11:30 | pair found; travel time 90000 (own departure skipped) |
| `V3` trip `T8` dir `0` 08:15:00; `V2` trip `T9` dir `0` 08:10:00 | `V2` trip `T9` 08:11:30 | none (newest qualifying departure, `V3`'s, has no arrival; `V2` is not tried) |
| `V2` trip `T9` dir `1` 08:10:00 | `V2` trip `T9` 08:11:30 | none (direction differs) |
| `V2` trip `T9` dir `0` 08:10:00 | `V2` trip `T9` 08:10:00.500 | none, and one `Travel time exception` event (500 ms is below the filter minimum) |
| (no history for `S1`) | any | none |

- Then: with the last-vehicle generator, `travelTimeForPath` returns 90000 in the first row and the default travel time of the stop path in every other row.
- And (which stop is `from` when the cursor is at stop path 0): the block has a schedule and two trips; the first trip's last stop path ends at stop `S9`; the cursor is at stop path 0 of the second trip (ending at stop `S0b`).
  - Cursor segment index 0 → no result, whatever the histories hold.
  - Cursor segment index 1, stop history of `S9` holding the departure `V2` trip `T9` dir `0` 08:10:00 and stop history of `S0b` holding the arrival `V2` trip `T9` 08:11:30 → pair found; travel time 90000 (`from` is `S9`, the last stop of the previous trip of the block).
  - Cursor segment index 1 at stop path 0 of the *first* trip of the block → no result (there is no previous trip; Java raises and catches a null-pointer error).

#### AT-PRED-062 — Historical-average generator threshold
- Covers: PRED-210
- Source: derived
- Given: the scheduled historical-average generator; cursor on trip `T1`, stop path 2, whose default travel time is 40000 and default stop time 20000; no last-vehicle data

| Cached travel average (count, average) | `mindays` | `travelTimeForPath` |
|---|---|---|
| none | 1 | 40000 |
| (1, 93000.7) | 1 | 93000 |
| (1, 93000.7) | 2 | 40000 |
| (2, 93000.7) | 2 | 93000 |

- And: with a cached dwell average (1, 25000.0) and `mindays = 1`, `stopTimeForPath` returns 25000; with none it returns 20000.

#### AT-PRED-063 — Previous days' travel times
- Covers: PRED-220
- Source: derived
- Given: Fixture H; scheduled trip history holding, for `T1` (start 28800) at stop path 2, a filter-acceptable departure/arrival pair with travel time 400000 on `D − 1`, nothing on `D − 2`, 420000 on `D − 3`, 5000000 on `D − 4` (above the filter maximum), 380000 on `D − 5`, 390000 on `D − 6`
- When: the history is requested for (`T1`, stop path 2, start day `D`, start time 28800) with look-back 21 and wanted count 3
- Then: the result is [400000, 420000, 380000] in that order (`D − 6` is not reached).
- And: with look-back 3 the result is [400000, 420000]; with start time 30600 the result is empty.

#### AT-PRED-064 — Frequency historical-average generator
- Covers: PRED-211, PRED-212
- Source: derived
- Given: the frequency historical-average generator; no-schedule trip `F1`; stop path 1 has length 200 m, default travel time 60000 and default stop time 10000; the AVL time is `D 08:15:00` (bucket 21600); the frequency average cache holds (`F1`, 1, travel, 21600) = (2, 120000.0); no last-vehicle data; `mindays = 1`
- Then:
  - vehicle state has a recorded trip start time for its current trip counter → `travelTimeForPath` at stop path 1 returns 120000;
  - no recorded trip start time → 60000;
  - match 50 m along stop path 1 → `travelTimeFromMatchToEndOfStopPath` returns 120000 × ((200 − 50) / 200) = 120000 × 0.75 = 90000, with or without a recorded trip start time;
  - `mindays = 3` → the three results are 60000, 60000 and the default remainder of the stop path (PRED-013: `truncate(60000 × (1 − 0.25))` = 45000).
- Note: the cache entry is set directly by the test. A running Java Core never records a frequency travel-time average (Quirk (1) under PRED-155).

#### AT-PRED-065 — Kalman filter: reference example
- Covers: PRED-230
- Source: derived (the inputs and the two ranges are those checked by the `main()` method of the production class `core/predictiongenerator/kalman/KalmanPrediction.java`, which is not a unit test)
- Given: history [380, 420, 400], last vehicle 300, previous error 72.40, `useaverage` true
- Then: 355 < prediction < 356 and 149 < new error < 150.
  Derived exact values: average 1200 / 3 = 400; variance (400 + 400 + 0) / 3 =
  266.6667; gain (72.4 + 266.6667) / (72.4 + 533.3333) = 0.559762; prediction
  0.440238 × 300 + 0.559762 × 400 = 355.9762; new error 266.6667 × 0.559762 =
  149.2699.

#### AT-PRED-066 — Kalman filter: chained errors
- Covers: PRED-230
- Source: inputs from existing test `core/predictiongenerator/kalman/TestKalman.java` `test1`–`test6` (the tests print results without asserting; each feeds the previous test's new error into the next); expected values derived
- Given: `useaverage` true; the error for step 1 is 0; each later step uses the previous step's new error

| Step | History | Last vehicle | Error in | Gain | Prediction | New error |
|---|---|---|---|---|---|---|
| 1 | [380, 420, 400] | 400 | 0 | 0.5 | 400.0 | 133.3333 |
| 2 | [420, 400, 380] | 400 | 133.3333 | 0.6 | 400.0 | 160.0 |
| 3 | [400, 380, 420] | 400 | 160.0 | 0.615385 | 400.0 | 164.1026 |
| 4 | [380, 420, 400] | 400 | 164.1026 | 0.617647 | 400.0 | 164.7059 |
| 5 | [420, 400, 380] | 300 | 164.7059 | 0.617978 | 361.7978 | 164.7940 |
| 6 | [400, 380, 420] | 500 | 164.7940 | 0.618026 | 438.1974 | 164.8069 |

  Every history has average 400 and variance 266.6667; gain = (e + 266.6667) /
  (e + 533.3333); prediction = (1 − gain) × last + gain × 400; new error =
  266.6667 × gain. Tolerance 1e-4.

#### AT-PRED-067 — Kalman filter: integer average, last-element mode and degenerate history
- Covers: PRED-230
- Source: derived
- Then (tolerance 1e-4 unless exact):

| History | Last | Error in | `useaverage` | Average | Variance | Gain | Prediction | New error |
|---|---|---|---|---|---|---|---|---|
| [100, 101, 101] | 90 | 100 | true | 100 (302 / 3 truncated) | 0.666667 | 0.993421 | 99.9342 | 0.662281 |
| [380000, 420000, 430000] | 300000 | 100 | true | 410000 | 466666666.6667 | 0.50000005 | 355000.0059 | 233333358.3333 |
| [380000, 420000, 430000] | 300000 | 100 | false | 410000 | 466666666.6667 | 0.50000005 | 365000.0070 | 233333358.3333 |
| [120, 120, 120] | 90 | 100 | true | 120 | 0 | 1 (exact) | 120 (exact) | 0 (exact) |

  Row 1 variance: ((0)² + 1² + 1²) / 3. Row 3 uses the last element, 430000,
  as the historical value: 0.49999995 × 300000 + 0.50000005 × 430000.
- And: an empty history is an error. History [120, 120, 120] with error 0 gives a gain of 0 / 0; in Java the prediction truncates to 0 and the stored error is NaN (see the Quirk under PRED-230 and Open questions).

#### AT-PRED-068 — Scheduled Kalman generator end to end
- Covers: PRED-231, PRED-233, PRED-234
- Source: derived
- Given: the scheduled Kalman generator; scheduled trip-history variant; vehicle `V1` currently on trip `T1`; cursor at stop path 2 of `T1`, whose default travel time is 320000 ms and length 200 m; last-vehicle travel time over that stop path (AT-PRED-061 mechanics) 300000 ms, observed on a trip `T9` at stop path 2; previous days' travel times (AT-PRED-063 mechanics) [400000, 420000, 380000] most recent first; the Kalman error cache is empty
- When: `travelTimeForPath` is called
- Then: it returns 350000, and the error cache holds 133333358.3333 (tolerance 1e-3) under (`T1`, 2) and nothing under (`T9`, 2).
  Arithmetic: `h` = [380000, 420000, 400000]; average 400000; variance
  (20000² + 20000² + 0) / 3 = 266666666.6667; error in = 100 (initial); gain =
  266666766.6667 / 533333433.3333 = 0.50000009375; prediction = 0.49999990625 ×
  300000 + 0.50000009375 × 400000 = 350000.0094 → 350000; new error =
  266666666.6667 × 0.50000009375.
- And: with an error of 266666666.6667 stored before the call, where `T9` is the second trip of block `B9` and `T8` the first (`h`, `last` and the average are unchanged; with this error the gain is 2/3 and the prediction 366666.67):

  | Error stored under | Java | With the trip id of the arrival event |
  |---|---|---|
  | (`T9`, 2) | 350000 | 366666 |
  | (`T8`, 2) | 366666 | 350000 |

- And: no event is written (difference from the default 9.375 %; 14.6 % for 366666).
- And: with a match 50 m along the 200 m stop path, `travelTimeFromMatchToEndOfStopPath` returns 350000 × 150 / 200 = 262500.
- And: if only two previous days are available, or there is no last-vehicle travel time, `travelTimeForPath` returns 320000 and the error cache is unchanged.

#### AT-PRED-069 — Prediction-variation event thresholds (scheduled Kalman)
- Covers: PRED-084, PRED-233
- Source: derived
- Given: thresholds 50 % and 60000 ms

| Kalman result | Default (alt) | pct | pct × alt / 100 | Event written |
|---|---|---|---|---|
| 350000 | 200000 | 75 | 150000 | yes |
| 200000 | 100000 | 100 | 100000 | yes |
| 350000 | 320000 | 9.375 | 30000 | no |
| 90000 | 50000 | 80 | 40000 | no (below 60000 ms) |
| 150000 | 100000 | 50 | 50000 | no |

- Then: when written, the description is `Kalman predicts : 350000 Super predicts : 200000` (first row) and the returned travel time is still the Kalman result.

#### AT-PRED-070 — Frequency Kalman history order
- Covers: PRED-235
- Source: derived
- Given: the frequency Kalman generator with `transitclock.prediction.kalman.useaverage = false`; last-vehicle travel time 300000; previous days' travel times, most recent first, [430000, 420000, 380000]; no cached error
- Then: the historical value used is 380000 (the oldest), and the result is 340000. Arithmetic: gain 0.50000005 (AT-PRED-067 row 2); 0.49999995 × 300000 + 0.50000005 × 380000 = 340000.004 → 340000. The scheduled generator given the same inputs uses 430000 and returns 365000.

#### AT-PRED-071 — Dwell-time generator
- Covers: PRED-250
- Source: derived
- Given: the scheduled dwell-time generator; cursor (`T2`, stop path 4)

| Vehicle headway | Fallback stop time | Model prediction for the key | Result |
|---|---|---|---|
| absent | 20000 | 35000 | 20000 |
| 600000 ms | 0 | 35000 | 0 |
| 600000 ms | 20000 | 35000 | 35000 |
| 600000 ms | 20000 | −5 | 0 |
| 600000 ms | 20000 | none (no model for the key) | 20000 |
| 600000 ms | 20000 | (no dwell model cache configured) | 20000 |

#### AT-PRED-087 — Remainder of the current stop path: order of operations
- Covers: PRED-212, PRED-234
- Source: derived (64-bit floating-point arithmetic of the two formulas)
- Given: a stop path of length `L` = 700 m and a match `x` = 230 m along it
- Then:

| Hook | Input | `(L − x) / L` | Product | Result |
|---|---|---|---|---|
| frequency average (PRED-212) | cached average 70000.0, usable | 0.6714285714285714 | 46999.99999999999 | 46999 |
| Kalman (PRED-234) | `travelTimeForPath` returns 70000 | 0.6714285714285714 | 46999.99999999999 | 46999 |
| frequency average (PRED-212) | cached average 120000.0, `L` = 200, `x` = 50 | 0.75 | 90000.0 | 90000 |

  The first two rows separate the specified order from `(value × (L − x)) / L`,
  which gives 32900000 / 700 = 47000.0 and a result of 47000.

### 6.8 Bias adjusters

#### AT-PRED-075 — Linear bias adjuster
- Covers: PRED-261
- Source: existing test `core/predictiongenerator/bias/BiasAdjusterTest.java` `linearConstructorStoresRate`, `linearDefaultConstructorPicksUpConfiguredRate`, `linearAdjustmentOfZeroIsZero`, `linearAdjustmentReducesPositiveHorizon`, `linearAdjustmentGrowsWithHorizon`, `linearGetPercentageReflectsLastCall`; exact values derived
- Given: rate 0.0006, updown −1
- Then (existing assertions): the default rate is 0.0006; adjust(0) = 0; 0 < adjust(1200000) < 1200000; `1200000 − adjust(1200000) > 300000 − adjust(300000)`; the percentage after adjusting 1200000 is greater than after adjusting 300000.
- Then (derived):

| Horizon p (ms) | p / 100 (integer) | percentage | Reduction = percentage / 100 × p | Result |
|---|---|---|---|---|
| 333333 | 3333 | 1.9998 | 6665.99 | 326667 |
| 654321 | 6543 | 3.9258 | 25687.33 | 628633 |
| 1234567 | 12345 | 7.407 | 91444.38 | 1143122 |
| 300000 | 3000 | 1.7999999999999998 | 5400 | 294600 |
| 1200000 | 12000 | 7.199999999999999 | 86400 | 1113600 |

  The last two rows land on integer boundaries: evaluated in 64-bit floating
  point with the grouping of PRED-261, `p + (((percentage / 100) × p) × updown)`
  is exactly 294600.0 and 1113600.0. The formula uses only multiplication,
  division and addition, so every IEEE-754 platform gives these values as
  long as the grouping is kept; the expected results are exact.

#### AT-PRED-076 — Exponential bias adjuster
- Covers: PRED-262
- Source: existing test `core/predictiongenerator/bias/BiasAdjusterTest.java` `exponentialAdjustmentOfZeroIsZero`, `exponentialAdjustmentReducesPositiveHorizon`, `exponentialAdjustmentGrowsSuperLinearlyWithHorizon`, `exponentialBaseNumberMatchesConfiguredDefault`; exact values derived
- Given: a 0.5, b 1.1, c −0.5, updown −1
- Then (existing assertions): the base is 1.1; adjust(0) = 0; 0 < adjust(1200000) < 1200000; `(1200000 − adjust(1200000)) / 1200000 > (300000 − adjust(300000)) / 300000`.
- Then (derived):

| Horizon p (ms) | x (whole minutes) | percentage = 1.1ˣ × 0.5 + 0.5 | Result |
|---|---|---|---|
| 0 | 0 | 1.0 | 0 |
| 59999 | 0 | 1.0 | 59999 − 599.99 = 59399 |
| 333333 | 5 | 1.305255 | 333333 − 4350.85 = 328982 |
| 654321 | 10 | 1.796871 | 654321 − 11757.31 = 642563 |
| 1234567 | 20 | 3.863750 | 1234567 − 47700.58 = 1186866 |

#### AT-PRED-077 — A bias adjuster is applied at every stop and compounds
- Covers: PRED-040, PRED-260, PRED-262
- Source: derived
- Given: Fixture W with `transitclock.core.predictiongenerator.biasabjuster = org.transitclock.core.predictiongenerator.bias.ExponentialBiasAdjuster` and default adjuster parameters
- Then:

| Stop | Horizon before adjustment (ms) | x | percentage | predictionTime |
|---|---|---|---|---|
| `S1` | 40000 | 0 | 1.0 | A + 39600 |
| `S2` | 39600 + 15000 + 40000 = 94600 | 1 | 1.05 | A + 93606 (94600 − 993.3, truncated) |
| `S3` | 93606 + 20000 + 100000 = 213606 | 3 | 1.1655 | A + 211116 (213606 − 2489.58, truncated) |

  For comparison, adjusting the unadjusted horizons of AT-PRED-011 once each
  would give 39600, 94002 and 212494; the differences at `S2` and `S3` are the
  compounding described in the Quirk under PRED-040.
- And: with the property unset the times are those of AT-PRED-011.

### 6.9 Recorded values for the default generator

The tests of this subsection use values printed by the Java system and kept
in `golden/wmata-5a-golden.txt` (described in `15-end-to-end-acceptance.md`,
subsection 6.19). Each test states the inputs it needs — the travel times of
the `CONFIG` part of that file and the position of the match — so it can be
run against the prediction generator alone, without importing GTFS and
without matching.

**Fixture G (recorded 5A trip).** Agency time zone `America/New_York`. Block
`SE-08` has a schedule and two trips. Trip index 0 is `868590100`; its end
time is 42 436 s, epoch 1466437636000 on the day of the recording. Trip index
1 is `868588900` on route `5A`; its start time is 42 900 s, epoch
`G = 1466438100000` (2016-06-20 11:55:00 EDT). The stop paths of trip
`868588900`, with its schedule-based travel times, are:

| Stop path | Ends at stop | GTFS stop sequence | Length (m) | Travel-time segments (ms) | Whole path (ms) | Stop time (ms) | Schedule time (s into day) | As epoch | End-of-path location |
|---|---|---|---|---|---|---|---|---|---|
| 0 | `14253` | 1 | 0.000 | 1 × 0 | 0 | 0 | departure 42 900 | `G` | (38.953651, −77.447189) |
| 1 | `13056` | 4 | 5554.174 | 28 × 16 785 | 469 980 | 10 000 | departure 43 380 | `G + 480000` | (38.951704, −77.383009) |
| 2 | `14078` | 6 | 27624.497 | 139 × 11 561 | 1 606 979 | 10 000 | departure 44 997 | `G + 2097000` | (38.896633, −77.071622) |
| 3 | `15241` | 9 | 4391.075 | 22 × 34 681 | 762 982 | 10 000 | departure 45 770 | `G + 2870000` | (38.884752, −77.023237) |
| 4 | `17201` | 11 | 151.304 | 1 × 10 000 | 10 000 | 0 | arrival 45 780 | `G + 2880000` | (38.884763, −77.021489) |

The lengths are shown as recorded, to three decimals; their full-precision
values are 0.0, 5554.1735019025955, 27624.496845554084, 4391.074962539037 and
151.30354337332722 (`03-utilities.md` AT-UTIL-009). Stop path 0 is a wait
stop and a layover stop with break time 0; no other stop path is either. Stop
path 4 is the last of the trip and the trip is the last of the block. All
parameters have their defaults: horizon 2700 s, arrival predictions for
ordinary stops, the exact schedule time shown at wait stops, no bias adjuster
and no holding-time generator. A *step* is one AVL report with time `T`; the
system time equals `T`, the report is not schedule-based, and the vehicle is
neither delayed nor canceled. Every prediction of a step has `avlTime = T`,
`creationTime = T`, `tripStartEpochTime = G`, `tripId = 868588900`,
`freqStartTime = −1`, and `actualPredictionTime = predictionTime`.

#### AT-PRED-080 — Recorded walk along a trip
- Covers: PRED-012, PRED-013, PRED-015, PRED-032, PRED-033, PRED-034, PRED-040, PRED-045, PRED-070
- Source: recorded (`golden/wmata-5a-golden.txt`, sequence `golden-A`, steps 2 to 8; travel times from its `CONFIG` part)
- Given: Fixture G and, for each step, a vehicle whose match is on the stop path and at the distance shown
- When: predictions are generated for the step
- Then: the predictions are exactly those listed (all arrivals; `atEndOfTrip` is true for stop `17201` and false otherwise):

| Step | `T` | Match: stop path, distance along it (m) | Stop: `predictionTime` | Count |
|---|---|---|---|---|
| `golden-A.2` | 1466438100000 | 0, 0.000 (at stop `14253`) | `13056`: 1466438569980; `14078`: 1466440186959 | 2 |
| `golden-A.3` | 1466438340000 | 1, 251.288 | `13056`: 1466438788716; `14078`: 1466440405695 | 2 |
| `golden-A.4` | 1466438580000 | 1, 5554.174 (the end; at stop `13056`) | `14078`: 1466440196979; `15241`: 1466440969961; `17201`: 1466440989961 | 3 |
| `golden-A.5` | 1466439300000 | 2, 12428.500 | `14078`: 1466440183985; `15241`: 1466440956967; `17201`: 1466440976967 | 3 |
| `golden-A.6` | 1466440197000 | 2, 27624.497 (the end; at stop `14078`) | `15241`: 1466440969982; `17201`: 1466440989982 | 2 |
| `golden-A.7` | 1466440560000 | 3, 2195.454 | `15241`: 1466440941505; `17201`: 1466440961505 | 2 |
| `golden-A.8` | 1466440970000 | 3, 4391.075 (the end; at stop `15241`) | `17201`: 1466440990000 | 1 |

  Arithmetic, as offsets from `T`:
  - A.2: the wait stop `14253` gives a departure at `T` (AT-PRED-081), which
    is not later than the system time and is left out; `13056` at 0 + 469980
    = 469980; `14078` at 469980 + stop time 10000 + 1606979 = 2086959; the
    next walk time, 2086959 + 10000 + 762982 = 2859941, is not below the
    horizon of 2700000, so the walk ends.
  - A.3: segment length 5554.174 / 28 = 198.363; `k = truncate(251.288 /
    198.363)` = 1; `fraction` = (251.288 − 198.363) / 198.363 = 0.26681;
    remaining = `truncate(16785 × (1 − 0.26681))` + 26 × 16785 =
    `truncate(12306.6)` + 436410 = 448716; `14078` at 448716 + 10000 + 1606979
    = 2065695; the next walk time 2838677 is beyond the horizon.
  - A.4: remaining 0, so the arrival at `13056` is at `T` and is left out;
    `14078` at 0 + 10000 + 1606979 = 1616979; `15241` at 1616979 + 10000 +
    762982 = 2389961; `17201` at 2389961 + 10000 + 10000 = 2409961; the block
    ends.
  - A.5: segment length 27624.497 / 139 = 198.737; `k = truncate(12428.500 /
    198.737)` = 62; `fraction` = (12428.500 − 62 × 198.737) / 198.737 =
    0.53730; remaining = `truncate(11561 × (1 − 0.53730))` + 76 × 11561 =
    `truncate(5349.2)` + 878636 = 883985; `15241` at 883985 + 10000 + 762982 =
    1656967; `17201` at 1656967 + 20000 = 1676967.
  - A.6: the arrival at `14078` is at `T` and is left out; `15241` at 10000 +
    762982 = 772982; `17201` at 772982 + 20000 = 792982.
  - A.7: segment length 4391.075 / 22 = 199.594; `k = truncate(2195.454 /
    199.594)` = 10; `fraction` = (2195.454 − 10 × 199.594) / 199.594 =
    0.99958; remaining = `truncate(34681 × (1 − 0.99958))` + 11 × 34681 =
    `truncate(14.5)` + 381491 = 381505; `17201` at 381505 + 20000 = 401505.
  - A.8: the arrival at `15241` is at `T` and is left out; `17201` at 10000 +
    10000 = 20000.

  In steps A.3, A.5 and A.7 the three-decimal distance is enough: the product
  that is truncated is at least 0.2 from a whole number, and 1 mm of distance
  changes it by less than 0.2.
- And: `affectedByWaitStop` is true for both predictions of A.2 (the walk starts at the wait stop) and false in every other step.
- And: `delay` is 0, 219, 0, −7, 0, −23 and 0 in steps A.2 to A.8 (AT-PRED-082, AT-PRED-083).

#### AT-PRED-081 — Recorded wait-stop departure prediction at the terminal
- Covers: PRED-016, PRED-034, PRED-035, PRED-036, PRED-040, PRED-041, PRED-042, PRED-043, PRED-044
- Source: recorded (`golden/wmata-5a-golden.txt`, `golden-A` step 1 against step 2, and `golden-C` step 2)
- Given: Fixture G; the vehicle is matched on stop path 0 at distance 0.000, segment index 0, at stop `14253`, and its AVL location is (38.953651, −77.447189), the end-of-path location of stop path 0

| Step | `T` | Prediction for `14253` | Other predictions | Count |
|---|---|---|---|---|
| `golden-A.1` (5 min before the scheduled departure) | 1466437800000 = `G − 300000` | a **departure** (`isArrival = false`), `predictionTime` = `actualPredictionTime` = 1466438100000 = `G`, `gtfsStopSeq = 1`, `atEndOfTrip = false` | `13056`: 1466438569980; `14078`: 1466440186959 (arrivals) | 3 |
| `golden-A.2` (at the scheduled departure) | 1466438100000 = `G` | none | `13056`: 1466438569980; `14078`: 1466440186959 | 2 |
| `golden-C.2` (6 min after it) | 1466438460000 = `G + 360000` | none | `13056`: 1466438929980; `14078`: 1466440546959 | 2 |

  Every prediction of the three steps has `affectedByWaitStop = true`.
  Arithmetic:
  - A.1: the walk reaches the wait stop at `t = T + 0`. The distance from the
    AVL location to the end-of-path location is 0, so `crow = 0`, `T + 0` is
    not greater than `t`, and `deadheading` is false. `sched = G`.
    `expected = max(T + 0 + stop time 0, G) = G`; the break time is 0;
    shown time `max(T, G) = G`. `G` is later than the system time `T`, so the
    prediction is kept. The walk continues from `G`: `13056` at `G + 469980`,
    `14078` at `G + 469980 + 10000 + 1606979 = G + 2086959`; the next walk
    time `G + 2859941` = `T + 3159941` is beyond the horizon. The vehicle is
    predicted to leave on schedule, so the downstream predictions are the
    same as in step 2.
  - A.2: `expected = max(T, G) = T = G`. The shown time `G` is not strictly
    later than the system time `G`, so no prediction for `14253` is returned,
    but the walk continues from it.
  - C.2: `expected = max(T + 0, G) = T`; the shown time `max(T, G) = T` is
    not later than the system time. The walk continues from `T`: the vehicle
    is late and is predicted to leave immediately. `13056` at `T + 469980`,
    `14078` at `T + 2086959`.
- And: in step A.1 the departure prediction for `14253` is made at stop path 0 with segment index 0, so it passes through the trip-boundary de-duplication of PRED-036 and Java returns it after the two arrivals; the order of the list is not significant.

#### AT-PRED-082 — Recorded `delay` of a late vehicle is positive
- Covers: PRED-032, PRED-070
- Source: recorded (`golden/wmata-5a-golden.txt`, `golden-C` steps 2, 3 and 4 and `golden-A` step 3)
- Given: Fixture G and the match shown; "schedule adherence" is the vehicle's real-time schedule adherence as recorded, shown only to contrast its sign
- Then: every prediction of the step carries the `delay` shown.

| Step | `T` | Match | Effective schedule difference (ms) | `delay` | Recorded schedule adherence (ms) |
|---|---|---|---|---|---|
| `golden-C.2` | 1466438460000 | stop path 0, at stop `14253` | +360 000 | **360** | −360 000 (late) |
| `golden-C.3` | 1466438940000 | stop path 1, at its end, at stop `13056` | +360 000 | **360** | −360 000 (late) |
| `golden-C.4` | 1466439660000 | stop path 2, 12428.500 m along, not at a stop | +353 000 | **353** | −356 984 (late) |
| `golden-A.3` | 1466438340000 | stop path 1, 251.288 m along, not at a stop | +219 000 | **219** | −218 716 (late) |

  Arithmetic (`06-matching.md` MATCH-268; the difference is always AVL time
  minus scheduled time):
  - C.2 (stop path 0): `T − G` = 1466438460000 − 1466438100000 = +360000,
    which is not negative, so it is the result; 360000 / 1000 = 360.
  - C.3 (at a stop): the scheduled departure of `13056` is 43 380 s =
    1466438580000; 1466438940000 − 1466438580000 = +360000; 360.
  - C.4 (between stops): ratio = 12428.500 / 27624.497 = 0.449909; effective
    schedule time = `truncate(43380 + (44997 − 43380) × 0.449909)` =
    `truncate(44107.5)` = 44 107 s = 1466439307000;
    1466439660000 − 1466439307000 = +353000; 353.
  - A.3 (between stops): ratio = 251.288 / 5554.174 = 0.045243; effective
    schedule time = `truncate(42900 + 480 × 0.045243)` = `truncate(42921.7)` =
    42 921 s = 1466438121000; 1466438340000 − 1466438121000 = +219000; 219.

#### AT-PRED-083 — Recorded `delay` of an early vehicle is negative
- Covers: PRED-032, PRED-070
- Source: recorded (`golden/wmata-5a-golden.txt`, `golden-B` step 3 and `golden-A` steps 5 and 7); the last table is derived
- Given: Fixture G and the match shown
- Then: every prediction of the step carries the `delay` shown.

| Step | `T` | Match | Effective schedule difference (ms) | `delay` | Recorded schedule adherence (ms) |
|---|---|---|---|---|---|
| `golden-B.3` | 1466439300000 | stop path 2, at its end, at stop `14078` | −897 000 | **−897** | +897 000 (early) |
| `golden-A.5` | 1466439300000 | stop path 2, 12428.500 m along, not at a stop | −7 000 | **−7** | +3 016 (early) |
| `golden-A.7` | 1466440560000 | stop path 3, 2195.454 m along, not at a stop | −23 000 | **−23** | +18 496 (early) |

  Arithmetic:
  - B.3 (at a stop): the scheduled departure of `14078` is 44 997 s =
    1466440197000; 1466439300000 − 1466440197000 = −897000; −897. The two
    predictions of the step are `15241` at 1466440072982 (`T + 772982`) and
    `17201` at 1466440092982 (`T + 792982`), both with `delay = −897`.
  - A.5: effective schedule time 44 107 s = 1466439307000 as in AT-PRED-082
    (C.4 is the same position 6 minutes later);
    1466439300000 − 1466439307000 = −7000; −7.
  - A.7: ratio = 2195.454 / 4391.075 = 0.499981; effective schedule time =
    `truncate(44997 + (45770 − 44997) × 0.499981)` = `truncate(45383.5)` =
    45 383 s = 1466440583000; 1466440560000 − 1466440583000 = −23000; −23.

- And (derived; the division truncates toward zero and does not round or floor):

| Effective schedule difference (ms) | `delay` |
|---|---|
| +353 999 | 353 |
| +999 | 0 |
| −999 | 0 |
| −7 500 | −7 |
| −7 000 | −7 |

#### AT-PRED-084 — The crow-flies check at a wait stop uses the end of the stop path
- Covers: PRED-010, PRED-041
- Source: recorded (`golden/wmata-5a-golden.txt`, `golden-A` step 2) for the expected result; the rejected alternative is derived from the stop's coordinates in the fixture feed (`transitclockIntegration/src/test/resources/gtfs/5A/stops.txt`)
- Given: Fixture G, step `golden-A.2` (`T = G`, AVL location (38.953651, −77.447189)). The record of stop `14253` in `stops.txt` has latitude 38.953562 and longitude −77.447485, which is 27.442 m from the end-of-path location of stop path 0.
- Then: the distance used by PRED-041 is 0 (AVL location to end-of-path location), `crow = 0`, `deadheading` is false, and the predictions are those recorded: none for `14253`, `13056` at 1466438569980 and `14078` at 1466440186959.
- And: an implementation that measures to the stop record instead computes `crow = truncate((27.442 / 4.0) × 1000) = 6860`, finds `T + 6860 > T`, sets `deadheading`, and returns three predictions — a departure from `14253` at 1466438106860, `13056` at 1466438576840 and `14078` at 1466440193819. That result is wrong.

#### AT-PRED-086 — Travel time at the exact end of a stop path
- Covers: PRED-012, PRED-013, PRED-014, PRED-018
- Source: derived from the full-precision stop path lengths of Fixture G; the −1 is corroborated by the recorded arrival of `golden-B` at stop `14078` (1466439299999 for a report at 1466439300000, `DATABASE` part of `golden/wmata-5a-golden.txt`)
- Given: the travel times of Fixture G, the stop-path length `L` given as an exact 64-bit float, and a match at `x = L`

| Stop path | `L` (bit pattern) | N | `k` | `fraction` | PRED-013 (to end) | PRED-014 (from start) | PRED-018 for two matches both at `x = L` |
|---|---|---|---|---|---|---|---|
| 1 | 5554.1735019025955 (`40b5b22c6a9ee571`) | 28 | 27 | 1.000000000000003 | `truncate(16785 × (1 − fraction))` = 0 | 27 × 16785 + `truncate(16785 × fraction)` = 453195 + 16785 = 469980 | 0 − 469980 + 469980 = 0 |
| 2 | 27624.496845554084 (`40dafa1fcc514b7d`) | 139 | 138 | 0.9999999999999916 | 0 | 138 × 11561 + `truncate(11560.99…)` = 1595418 + 11560 = 1606978 | 0 − 1606979 + 1606978 = **−1** |
| 3 | 4391.074962539037 (`40b1271330beb597`) | 22 | 21 | 0.999999999999999 | 0 | 21 × 34681 + `truncate(34680.99…)` = 728301 + 34680 = 762981 | 0 − 762982 + 762981 = **−1** |
| 4 | 151.30354337332722 (`4062e9b6a097ab74`) | 1 | 0 | 1.0 | 0 | 10000 | 0 |

- Then: the values are exactly as shown when `L` has the bit pattern given and PRED-012 is evaluated as specified (`segLen = L / N`; `k = truncate(L / segLen)` clamped to `N − 1`; `fraction = (L − k × segLen) / segLen` with the product rounded before the subtraction).
- And: with the product and subtraction fused into one operation, stop path 3 gives `fraction = 1.0000000000000009` and 762982 instead of 762981; that is the error the porting note under PRED-012 warns about.

## 7. Open questions

**Unverified.** *Frequency-based history end to end* (PRED-142, PRED-155,
PRED-211, PRED-235). The frequency trip history fails on the first event of every key, and the
frequency average cache never records a travel time (both observed). By reading,
the frequency historical-average and frequency Kalman generators therefore
never leave their fallbacks with the default (Ehcache) backends, except for the
dwell averages recorded when the scheduled trip-history class is configured
(Quirk under PRED-155). Whether any
deployment relies on them (possibly with the JCS backend, which behaves
differently) is unknown. Confirm by replaying a frequency-based feed.

**Unverified.** *Scheduled history with default settings* (PRED-141, PRED-142).
The default trip-history class is the frequency variant, which drops events of
scheduled trips. With that default the scheduled historical-average generator returned the
default time for every stop path (observed). That the scheduled Kalman generator
is equally inert follows from the code.

**Unverified.** *Kalman degenerate case* (PRED-230). The NaN outcome for zero
variance with zero error follows from IEEE arithmetic and Java's cast rules;
it was observed by running the Java generator, and it is unknown whether owners
want it preserved. Recommended: fall back to the default travel time and do
not store an error when the gain is not finite.

**Unverified.** *Numeric agreement of the RLS port* (PRED-172). The initial
fit uses Smile's singular value decomposition. A port using a closed-form
two-point fit and the `V` of PRED-172 agreed with the library to at least nine
significant digits after one update (AT-PRED-049), but bit-level agreement over long sample sequences is not guaranteed because the
update is ill-conditioned for headways of 10⁵–10⁶ ms.

**Unverified.** *Order of the returned prediction list* (PRED-036). Trip
boundary predictions are appended in Java hash-map order. No consumer was
found that depends on the order of the generator's list, but the consumers in
`12-realtime-feeds-and-commands.md` were not audited from this section.

**Unverified.** *Persistence of Ehcache tiers across restarts* (PRED-145,
PRED-146, PRED-160). The Kalman error cache was observed to survive a restart
only when the Java process closed its cache manager first (a clean stop,
`02-configuration-and-runtime.md` RUN-075); after an unclean stop the entries
were gone. The trip and stop history caches and the dwell-model cache use the
same configuration mechanism but were not tested.

**Unverified.** *Placeholder failure for "all routes" queries* (PRED-120
Quirk). The lookup of a route by an absent short name is assumed to return
"not found" (leading to an invalid-argument error) and not to fail earlier in
a different way. Either way the query fails; the exact message was not
observed.

**Unverified.** *Time zone of day truncation* (PRED-139, PRED-150). The code
uses the JVM default time zone; the claim that this equals the agency time
zone rests on the Core setting the default zone at startup, which belongs to
`02-configuration-and-runtime.md`.

