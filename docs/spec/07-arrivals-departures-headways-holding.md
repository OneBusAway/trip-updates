# 07 — Arrivals, departures, headways and holding times

> **Tie-breaker.** Where this section and the Java code disagree, the Java code
> decides, except where the section states a departure on purpose. See
> [00-conventions.md](00-conventions.md#the-tie-breaker-the-java-decides).

## 1. Scope

This section specifies what the Core does with a vehicle each time an AVL
report has been matched successfully to the vehicle's block:

- the fixed sequence of generators that runs after every match
  (`MatchProcessor`);
- how arrival and departure times at stops are worked out from two consecutive
  matches, and what is done with each generated record;
- the three headway generators;
- the two holding-time generators, the holding-time cache, and the points at
  which holding times are produced and cleared.

Derived from (paths relative to
`transitclock/src/main/java/org/transitclock/`):

| File | Topic |
|---|---|
| `core/MatchProcessor.java` | Post-match sequence |
| `core/ArrivalDepartureGenerator.java`, `core/ArrivalDepartureGeneratorFactory.java`, `core/ArrivalDepartureGeneratorDefaultImpl.java` | Arrival/departure generation |
| `core/VehicleAtStopInfo.java` | "Vehicle is at a stop" value |
| `core/HeadwayGenerator.java`, `core/HeadwayGeneratorFactory.java`, `core/HeadwayGeneratorDefaultImpl.java`, `core/HeadwayDetails.java`, `core/headwaygenerator/*` | Headways |
| `core/holdingmethod/*`, `core/dataCache/HoldingTimeCache.java`, `core/dataCache/HoldingTimeCacheKey.java`, `core/dataCache/ArrivalDeparturesToProcessHoldingTimesFor.java` | Holding times |
| `custom/missionBay/ArrDepGeneratorMissionBayImpl.java` | Legacy subclass of the arrival/departure generator |

Left to other sections:

- How a match is found, when a match counts as valid, vehicle state history,
  and what happens when a block ends: `06-matching.md`.
- The expected-travel-time function used throughout this section
  (`core/TravelTimes.java`): summarised in "Concepts" below because the
  arithmetic here depends on it; its normative definition belongs to the
  section that owns `TravelTimes.java` (see `06-matching.md`, temporal
  matching, and `08-prediction-generation.md`).
- Prediction generation and the history caches that arrivals and departures
  feed (trip history, stop arrival/departure history, dwell-time model,
  historical averages): `08-prediction-generation.md`. This section says *when*
  each cache is given a record, not what the cache does with it.
- The fields and keys of the `Arrival`, `Departure`, `Match`, `Headway`,
  `HoldingTime`, `Prediction` and `VehicleEvent` records:
  `01-domain-model-and-schema.md`.
- The asynchronous database writer ("DB logger"):
  `02-configuration-and-runtime.md`.
- Prediction-accuracy bookkeeping triggered by an arrival or departure:
  `09-travel-times-and-prediction-accuracy.md`.
- The holding-time and cache query service interfaces:
  `10-service-interfaces.md`.

## 2. Concepts

**Block, trip, stop path.** A block is the ordered list of trips one vehicle
runs in a day. A trip is an ordered list of *stop paths*. Stop path `i` of a
trip is the stretch of route that ends at stop `i` of that trip; it is made of
one or more straight *segments*. Indices are zero-based. A position in a block
is `(tripIndex, stopPathIndex, segmentIndex, distanceAlongSegment)`.

**Match.** The result of matching one AVL report to the block: a position in
the block, the distance from the GPS fix to the matched segment
(`distanceToSegment`), and the AVL time. The vehicle state keeps a history of
matches, newest first. In this section **new match** means the newest match and
**old match** means the one before it (history element 1). The old match is
absent when the history has fewer than two entries or when element 1 is the
"no match" marker stored while the vehicle was unpredictable.

**T and P.** `T` is the epoch time of the AVL report that produced the new
match: the newest entry (position 0) of the vehicle state's AVL history.

`P` is the epoch time of the AVL history entry at **position 1**: the report
the vehicle state received immediately before the current one. `P_date` is
that report's time as a date. `P` is absent when the history holds only the
current report.

`P` is **not** "the report that produced the old match". The Java reads it
with `getPreviousAvlReportFromSuccessfulMatch()`, which returns history
position `1 + numberOfBadMatches` (`06-matching.md`, MATCH-346). But the
generator runs after the new match has been stored, and storing a match resets
`numberOfBadMatches` to 0 (MATCH-343), so here the position is always 1. Every
entry pushed onto the AVL history counts, whether or not it produced a match:

| Report received just before the current one | `P` |
|---|---|
| It produced the old match (the usual case) | The AVL time of the old match |
| It produced no match, and the vehicle kept its older match (MATCH-030) | That unmatched report's time, which is **later** than the old match's AVL time |
| It was only cached, not processed, because it came too soon after the one before it (MATCH-002) | That cached report's time |
| The current report was pushed twice: the copy made when a predictable vehicle keeps its previous assignment (MATCH-081), or the second pass after an end of block (MATCH-011 step 4f) | `T` itself, so `T - P = 0` |

The consequence of the second and third rows: the old match's position is
treated as the vehicle's position at time `P`, although the report at `P` did
not match there. A vehicle that sat at a stop, sent one report that could not
be matched and then moved on gets a departure time no earlier than `depOld`
of ARRDEP-031, which is computed from the time of that unmatched report: that
time itself, or 1 ms less, when the old match is exactly at the stop
(AT-ARRDEP-072); earlier than it by the travel time from the stop to the old
match when the old match is already past the stop.

The second row was observed in the recorded run (AT-ARRDEP-072), the third and
fourth in separate runs of the Java system.
*Source: `core/VehicleState.java` `getPreviousAvlReportFromSuccessfulMatch()`,
`setMatch()`, `setAvlReport()`; `core/ArrivalDepartureGeneratorDefaultImpl.java`
(all five call sites); `core/AvlProcessor.java` `lowLevelProcessAvlReport()`,
`cacheAvlReportWithoutProcessing()`,
`handlePredictableVehicleWithoutAvlAssignment()`.*

**Schedule-based and no-schedule blocks.** A block whose first trip is
frequency-based without exact times is a *no-schedule* block: the vehicle loops
around the same trip. Every other block is *schedule-based*.

**Layover stop, wait stop.** Flags on a stop path set at GTFS import (see
`04-gtfs-import.md`). A *layover stop* is one where the vehicle may leave the
route while the driver takes a break. A *wait stop* is one the vehicle is not
supposed to leave before its scheduled departure time. A match "is a layover"
when its stop path is a layover stop and the block is schedule-based; a match
on a no-schedule block is never a layover.

**At a stop.** A match is *at a stop* when it lies in a zone around a stop
(ARRDEP-010). The stop is identified by a `(block, tripIndex, stopPathIndex)`
triple called the *at-stop info*. A match that is not in any zone has no
at-stop info.

**Travel time and stop time of a stop path.** Each stop path of a trip has, in
the active travel-times revision, a list of travel times in milliseconds for
`n` equal-length *travel-time segments* (their sum is the *path travel time*)
and one *stop time* in milliseconds: the expected dwell at the stop at the end
of the path.

**Expected travel time between two matches — `ETT(ref, m1, m2)`** (summary of
`core/TravelTimes.java` `expectedTravelTimeBetweenMatches()`; integer
milliseconds). `ref` is a date; only its time of day in seconds
(`todSecs`) is used.

1. If the block is schedule-based and `m2` is strictly before `m1` (compare
   trip index, then stop path index, then segment index, then distance along
   segment), the result is 0.
2. `tt = toEnd(m1)`.
3. If `m1` and `m2` are on the same stop path (same trip index and stop path
   index): `tt -= pathTravelTime(m1's path)`. Otherwise:
   `tt += stopTime(m1's path)`.
4. If the indices of `m1` and `m2` differ (trip, stop path or segment) and
   `m1`'s stop path is a wait stop: `tt = waitAdjust(tt, m1's path)`.
5. Unless the block is no-schedule and both matches have the same stop path
   index and `m1` is nearer the start of the path than `m2`: step to the next
   stop path (ARRDEP-065, stepping time `ref`); while that path is earlier
   than `m2`'s path (ARRDEP-064 defines "earlier"):
   `tt += pathTravelTime + stopTime` of that path; if it is a wait
   stop, `tt = waitAdjust(tt, path)`; step again.
6. `tt += fromBegin(m2)`.

`waitAdjust(tt, path)`: if the path's stop has a scheduled departure time
`dep` (seconds into day) and `todSecs*1000 + tt < dep*1000`, the result is
`(dep - todSecs) * 1000`; otherwise `tt` unchanged.

`toEnd(m)` and `fromBegin(m)`: let `segLen = pathLength / n`,
`idx = min(trunc(distanceAlongStopPath / segLen), n - 1)`,
`frac = (distanceAlongStopPath - idx*segLen) / segLen`. Then
`toEnd = trunc(tt[idx] * (1 - frac)) + sum(tt[i] for i > idx)` and
`fromBegin = sum(tt[i] for i < idx) + trunc(tt[idx] * frac)`. Neither includes
a stop time. `trunc` drops the fraction (rounds toward zero). The owning
requirements are MATCH-238, MATCH-240 and MATCH-241 of `06-matching.md`.

**`ETT` can be 0 or −1 between two positions that are the same.** The
generator often asks for `ETT(old match, endAtStop)` or
`ETT(new match, endAtStop)` when the match already *is* at the end of the stop
path (a report located exactly at a stop). Steps 2, 3 and 6 then give
`toEnd − pathTravelTime + fromBegin`, with `toEnd = 0`. At the exact end of a
path `frac` is 1 or a hair below or above 1 because of floating-point rounding
of `segLen`, so `fromBegin` is either the full `pathTravelTime` or
`pathTravelTime − 1`, and `ETT` is either **0** or **−1**. Which one depends
only on the stop path's length and number of travel-time segments, so it is
the same every time for a given stop path. The result is used as it is: the
Java does not clamp a negative `ETT` to 0, and a reimplementation MUST NOT
either, or its times differ by 1 ms from the Java system's on such stop paths
(AT-ARRDEP-073). On a stop path of length 0 (stop path 0 can be; GTFS-226) `segLen`
is 0 and the divisions give NaN; `idx` and both partial terms are then 0 (see
the Porting note under MATCH-238), so `toEnd` is the path travel time less
its first segment's time and `ETT` between two positions on it is minus the
first segment's time. That is 0 when that time is 0, as it is
for the zero-length stop path 0 of the recorded fixture
(`golden/wmata-5a-golden.txt`, `CONFIG`: one segment of 0 ms).

**Derived matches.** Several steps build a synthetic match from a real one:

- *start of the path after the stop* (`afterStop`) — for a match that is at a
  stop: the position at distance 0 of segment 0 of a stop path chosen by this
  test, which MUST be implemented as written:
  - if the at-stop info has the **same trip index** as the match and a
    **different stop path index** (the match is just past a stop of its own
    trip): the match's own stop path;
  - in every other case: the stop path after the match's own (stop path
    index + 1, rolling over to stop path 0 of the next trip after the last
    stop path of a trip; on a no-schedule block the trip is chosen with the
    system time, ARRDEP-065).

  When the match is on the path that ends at the stop, the second case gives
  the path that begins at that stop, as the name says.

  **Quirk.** The second case also catches a match that is just past the
  **last stop of the previous trip**: a match on stop path 0 of trip `k+1`
  whose at-stop info is the last stop path of trip `k` (ARRDEP-010 step 2
  across a trip boundary on a schedule-based block). The trip indices differ,
  so the test steps forward and `afterStop` is the start of stop path **1** of
  trip `k+1`, not the start of stop path 0, which is where the vehicle is.
  This cannot happen when stop path 0 of trip `k+1` is a layover stop (the
  import default), because ARRDEP-010 step 1 then puts the match at its own
  stop. A reimplementation MUST copy the test to produce the same times where
  it does happen (observed by calling the Java method with such a match).
- *end of the path at the stop* (`endAtStop`) — for a match that is at a
  stop: the position at the far end of the last segment of the stop path that
  ends at that stop. If the at-stop info is the match's own
  `(tripIndex, stopPathIndex)` that is the match's own stop path; otherwise it
  is the stop path before the match's (the last stop path of the previous
  trip when the match is on stop path 0 of a schedule-based block). This one
  is right in the trip-boundary case too.
- *just before the next stop* — for any match: the end of the last segment of
  the match's stop path; except that when the match is at the stop at the end
  of its own stop path, the end of the *following* stop path.

*Source: `core/SpatialMatch.java` `getMatchAdjustedToBeginningOfPath()`,
`getMatchAdjustedToEndOfPath()`, `getMatchAtJustBeforeNextStop()`,
`atBeginningOfPathStop()`, `atEndOfPathStop()`.*

**Records.** An *arrival* and a *departure* are the two kinds of
arrival/departure record. Each carries the vehicle, the event time (epoch
milliseconds), the AVL time of the report being processed when it was created,
and the stop identified by block, trip index and stop path index.

**History caches.** The in-memory stores of past arrivals and departures that
prediction generation reads: the trip history cache, the stop
arrival/departure cache, the dwell-time model cache, the schedule-based
historical average cache and the frequency-based historical average cache (all
in `08-prediction-generation.md`).

**Control stop.** A stop at which vehicles may be held to even out headways,
listed in `transitclock.holding.controlStops`.

**Holding time.** A recommendation that a vehicle should not leave a control
stop before a given epoch time.

## 3. Requirements

### 3.1 Post-match sequence (`MatchProcessor`)

`06-matching.md` defines when this sequence is invoked: once per processed AVL
report, after matching, and only if the vehicle is predictable, its last match
is valid, and it is still predictable after real-time schedule adherence has
been checked.

**[ARRDEP-001]** (Core) When invoked for a vehicle that is not predictable, the
post-match sequence MUST log an error and do nothing else.
*Source: `core/MatchProcessor.java` `generateResultsOfMatch()`.*

**[ARRDEP-002]** (Core) When the AVL report names a lead vehicle (the vehicle
is a non-lead car of a multi-car consist; `leadVehicleId` is not null), the
post-match sequence MUST do nothing: no predictions, headway, match record or
arrivals/departures are produced for that report.
*Source: `core/MatchProcessor.java` `generateResultsOfMatch()`;
`db/structs/AvlReport.java` `ignoreBecauseInConsist()`.*

**[ARRDEP-003]** (Core) Otherwise the sequence MUST run these steps in this
order:

1. generate predictions (ARRDEP-005) — skipped when
   `transitclock.core.onlyNeedArrivalDepartures` is true;
2. generate a headway (ARRDEP-006) — skipped when
   `transitclock.core.onlyNeedArrivalDepartures` is true;
3. record the match (ARRDEP-007) — skipped when
   `transitclock.core.onlyNeedArrivalDepartures` is true;
4. generate arrivals and departures (sections 3.3–3.11) — always.

*Source: `core/MatchProcessor.java` `generateResultsOfMatch()`.*

**[ARRDEP-004]** (Core) Because predictions are generated before arrivals and
departures, the predictions produced for an AVL report MUST be based on the
history caches as they stood *before* the arrivals and departures of that same
report were added. The records produced for report *k* first influence the
predictions for report *k+1* (of any vehicle).
*Source: `core/MatchProcessor.java` `generateResultsOfMatch()`.*

**[ARRDEP-005]** (Core) The prediction step MUST:

1. obtain the new list of predictions for the vehicle from the configured
   prediction generator (see `08-prediction-generation.md`);
2. if `transitclock.core.maxPredictionTimeForDbSecs` is greater than 0, queue
   for database storage every new prediction for which
   `predictionTime - avlTime < maxPredictionTimeForDbSecs * 1000` (strictly
   less; both in epoch milliseconds; the product is formed in 32 bits, so
   values above 2 147 483 s are outside what this rule defines); predictions
   further ahead are not stored;
   if the parameter is 0 or negative, no prediction is stored;
3. replace the vehicle's old predictions with the new list in the shared
   prediction cache (see `08-prediction-generation.md`);
4. store the new list as the vehicle's current predictions in the vehicle
   state.

*Source: `core/MatchProcessor.java` `processPredictions()`.*

**[ARRDEP-006]** (Core) The headway step MUST call the configured headway
generator (section 3.12). If it returns a headway, the step MUST store it as
the vehicle's current headway in the vehicle state and queue it for database
storage. If it returns nothing, the step MUST leave the vehicle state's
headway as the generator left it and store nothing.
*Source: `core/MatchProcessor.java` `processHeadways()`.*

**[ARRDEP-007]** (Core) The match-recording step MUST build a `Match` record
from the vehicle state (fields in `01-domain-model-and-schema.md`), write it to
the match log, and queue it for database storage **only if the new match is
not at a stop**. Matches at stops are logged but never stored: stored matches
exist to compute travel times between stops, and at-stop positions are covered
by arrival and departure records instead.
*Source: `core/MatchProcessor.java` `processSpatialMatch()`;
`db/structs/Match.java` constructor.*

**[ARRDEP-008]** (Core) The arrival/departure step MUST call the configured
arrival/departure generator (ARRDEP-020) with the vehicle state. The generator
returns nothing; its results are the side effects in section 3.10.
*Source: `core/MatchProcessor.java` `processArrivalDepartures()`.*

**Porting note.** `MatchProcessor` and the three generator factories are Java
static singletons. In Go, make the sequence a method on the per-agency engine
value and inject the generators as interfaces chosen at start-up.

### 3.2 At a stop

**[ARRDEP-010]** (Core) Whether a match is at a stop MUST be decided once, when
the match is created, by these checks in order:

1. If the match's stop path is a layover stop, **or** the distance remaining
   from the match to the end of its stop path is strictly less than
   `transitclock.core.beforeStopDistance`: the match is at the stop at the end
   of its own stop path — at-stop info `(tripIndex, stopPathIndex)` of the
   match.
2. Otherwise, take the previous stop path (the last stop path of the previous
   trip when the match is on stop path 0; on a no-schedule block the trip
   index is not decremented, so the previous path of stop path 0 is the last
   stop path of the same trip). If that does not fall before the start of the
   block and the distance from the start of the match's stop path to the match
   is strictly less than `transitclock.core.afterStopDistance`: the match is
   at the previous stop — at-stop info is the previous path's
   `(tripIndex, stopPathIndex)`.
3. Otherwise the match is not at a stop.

A consequence of step 1: every match on a layover stop path is at that layover
stop, however far along the path it is.
*Source: `core/SpatialMatch.java` `atStop()`; `db/structs/StopPath.java`
`getBeforeStopDistance()`, `getAfterStopDistance()`.*

**[ARRDEP-011]** (Core) A synthetic match derived from a real match by moving
it to the start or end of a stop path (the first two "derived matches" in
Concepts) MUST keep the at-stop info of the match it was derived from; it is
not re-evaluated. A "just before the next stop" match is built from scratch
and is evaluated by ARRDEP-010.
*Source: `core/SpatialMatch.java` copy constructor
`SpatialMatch(SpatialMatch, Indices, double)`, `getMatchAtJustBeforeNextStop()`.*

**[ARRDEP-012]** (Core) At-stop info MUST always have segment index 0,
whatever the segment index of the position it was built from.
*Source: `core/VehicleAtStopInfo.java` constructors.*

**[ARRDEP-013]** (Core) Two at-stop infos are equal when their block, trip
index and stop path index are equal. An at-stop info is never equal to a plain
block position (Java `Indices`) even when all four indices match.
*Source: `core/Indices.java` `equals()` (class-identity check).*

**[ARRDEP-014]** (Core) The stop ID of an at-stop info is the stop ID of the
stop path it names.
*Source: `core/VehicleAtStopInfo.java` `getStopId()`.*

**[ARRDEP-015]** (Core) An at-stop info is *at the end of the block* as
follows:

- schedule-based block: the trip index is the last trip of the block and the
  stop path index is the last stop path of that trip;
- no-schedule block: the block is **not** active at the current system time,
  where "active" is the block-activity test (Java `Block.isActive(date,
  allowableBeforeTimeSecs, allowableAfterStartTimeSecs)`, specified with the
  block model: the time of day lies strictly between `block start −
  allowableBeforeTimeSecs` and `block start + allowableAfterStartTimeSecs`,
  with the service-day handling described there) called with
  `allowableBeforeTimeSecs = transitclock.core.allowableEarlySeconds` and
  `allowableAfterStartTimeSecs = (block end − block start) + (trip end − trip
  start) + transitclock.core.allowableLateSeconds`, all in seconds, the trip
  being the one the at-stop info names.

`06-matching.md` uses this test after the post-match sequence to end the
block assignment. For a no-schedule block it is in practice true only before the
block starts (Quirk under MATCH-092).
*Source: `core/VehicleAtStopInfo.java` `atEndOfBlock()`.*

### 3.3 Arrival/departure generation: selection and entry checks

**[ARRDEP-020]** (Core) The arrival/departure generator is chosen once, on
first use, by `transitclock.core.arrivalDepartureGeneratorClass`. The default
names the algorithm specified in sections 3.3–3.11. A reimplementation MUST
provide that algorithm and MAY expose the choice as a named strategy instead of
a class name.
*Source: `core/ArrivalDepartureGeneratorFactory.java`.*

**[ARRDEP-021]** (Legacy) `org.transitclock.custom.missionBay.ArrDepGeneratorMissionBayImpl`
is the default algorithm plus a side effect: for the hard-coded stop ID
`calcream` it pairs each departure with the same vehicle's earlier arrival at
that stop (arrivals more than 10 minutes older than the departure are
dropped) and posts the pair to an SFMTA web service. A reimplementation MAY
omit it.
*Source: `custom/missionBay/ArrDepGeneratorMissionBayImpl.java`.*

**[ARRDEP-022]** (Core) The generator MUST apply these checks in order and stop
at the first that applies:

1. Vehicle not predictable → log an error; produce nothing. The new match is
   not read.
2. No new match → log an error; produce nothing. The old match is not read.
3. No old match → run the no-previous-match procedure (section 3.8) and stop.
4. The old match is a layover and its `distanceToSegment` is strictly greater
   than `transitclock.core.layoverDistance`, **or** the same is true of the
   new match → log a warning; produce nothing. (A layover match can be placed
   at the layover although the vehicle is far away from it.)
5. The too-many-stops-for-the-elapsed-time check (ARRDEP-023) is true →
   produce nothing.
6. The stop-change check (ARRDEP-024) is false → produce nothing.
7. Otherwise, in this order: determine the departure from the stop the vehicle
   was at (section 3.4), which yields `beginTime`; determine the arrival at
   the stop the vehicle is now at (section 3.6), which takes `beginTime` and
   yields `endTime`; then generate the stops passed in between (section 3.7)
   from `beginTime` and `endTime`.

*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java` `generate()`.*

**[ARRDEP-023]** (Core) Too-many-stops-for-the-elapsed-time check. If `P` is
absent (Concepts, "T and P"), the check is false. Otherwise
count `n`: starting from the old match's stop path, step forward one stop path
at a time (using `T` to choose the trip on a no-schedule block) while the
position is not past the end of the block at time `T` and its stop path is
earlier than the new match's stop path (ARRDEP-064). The check is true, and an
error is logged, when

```
n >= 4  and  n > trunc((T - P) / 15) * 1000
```

with `T - P` in milliseconds and integer division.

**Quirk.** The comment in the code says the intent is "more than one stop
every 15 seconds", which would be `n > (T - P) / 1000 / 15`. Operator
precedence makes the code compute `((T - P) / 15) * 1000` instead, so the
right-hand side is 1 000 000 times too large and the check is true only
when `T - P` is under 15 ms (right-hand side 0). Two different reports are
hardly ever that close, so in practice the check does not fire for them. The
usual way to reach it is `P = T` (the last row of the table in Concepts, "T and P"): then
the right-hand side is 0 and the check is true whenever `n >= 4`.
A reimplementation MUST reproduce the formula as written to produce the
same records as the Java system; fixing it would suppress records that the
Java system produces today and is a behavior change to be decided by the
project owner.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`tooManyStopsTraversed()`.*

**[ARRDEP-024]** (Core) Stop-change check. Compute

```
stopsBetween = newMatch.stopPathIndex - oldMatch.stopPathIndex
             + sum(number of stop paths of trip i,
                   for i from oldMatch.tripIndex to newMatch.tripIndex - 1)
```

1. If `stopsBetween > transitclock.arrivalsDepartures.maxStopsBetweenMatches`
   (strictly greater): log an error; the check is false. No arrivals or
   departures at all are produced for this pair of matches, including for the
   stops the vehicle was at or is at.
2. Else if both matches are at a stop: the check is true exactly when the two
   at-stop infos differ in trip index or stop path index.
3. Else if exactly one match is at a stop: true.
4. Else (neither at a stop): true exactly when the two matches differ in trip
   index or stop path index.

On a no-schedule block a vehicle that wraps from a late stop path to an early
one on the same trip index gives a negative `stopsBetween`, which passes
step 1.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`shouldProcessArrivedOrDepartedStops()`; `core/SpatialMatch.java`
`numberStopsBetweenMatches()`.*

**[ARRDEP-025]** (Core) Arrival and departure records MUST be generated for
every stop the algorithm reaches, regardless of the stop's or stop path's
other attributes: hidden stops, stops that are not schedule-adherence stops
and stops without schedule times are treated like any other stop. Whether a
record carries a scheduled time is decided by ARRDEP-091.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java` (no such filter
exists).*

### 3.4 Departure from the stop the vehicle was at

**[ARRDEP-030]** (Core) If the old match is not at a stop, no departure is
generated in this step and `beginTime = P`. `P` is the time of AVL history
position 1 (Concepts, "T and P"), which is later than the old match's AVL time
when a report without a match, or a cached-only report, came in between.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`handleVehicleDepartingStop()`.*

**[ARRDEP-031]** (Core) If the old match is at a stop, the departure time from
that stop MUST be computed as follows. Let `afterStop` be the start of the
path after the stop (Concepts, "Derived matches") and `P` and `P_date` the
time of AVL history position 1 (Concepts, "T and P").

1. `depNew = T - ETT(P_date, afterStop, newMatch)` — working backward from the
   new report.
2. `depOld`, working forward from the old report:
   - if `afterStop` is at or before the old match (the old match is already
     past the stop): `depOld = P - ETT(P_date, afterStop, oldMatch)`;
   - otherwise (the old match is before the stop):
     `depOld = P + ETT(P_date, oldMatch, endAtStop)`, where `endAtStop` is the
     end of the path at the stop.
3. `dep = depNew`; if `depOld > depNew` then `dep = depOld` (the vehicle is
   known to have still been at the stop at `depOld`).
4. If `dep >= T` then `dep = T - 1`.
5. `dep` = the result of the ordering adjustment of ARRDEP-040 applied to
   `dep` and `depNew`.

"At or before" in step 2 compares trip index, stop path index, segment index
and distance along segment in that order, with equality counting as "at or
before".

In step 2, second case, `ETT(P_date, oldMatch, endAtStop)` is 0 or −1 when the
old match is exactly at the end of its stop path (Concepts, "`ETT` can be 0 or
−1"), so `depOld` is `P` or `P - 1`: the vehicle is taken to have still been
at the stop when the report at `P` arrived. Because `P` is the report
immediately before the current one, not necessarily the report of the old
match, `depOld` moves forward with every report that arrives while the vehicle
keeps its old match, matched or not.

Worked examples with recorded values (`golden/wmata-5a-golden.txt`; the stop
paths and their travel times are listed in section 6 under "Fixture WMATA-5A
(recorded)"; AT-ARRDEP-072 and AT-ARRDEP-073 give the full arithmetic):

| Recorded step | Old match | `P` | `T` | `depNew` | `depOld` | Step 3 | After ARRDEP-040 | Recorded departure |
|---|---|---|---|---|---|---|---|---|
| `golden-F.2` | at terminal 14253 (end of stop path 0) | 1 466 438 100 000 | 1 466 438 580 000 | `T − 469 980` = 1 466 438 110 020 | `P + 0` = 1 466 438 100 000 | 1 466 438 110 020 | unchanged | 1 466 438 110 020 |
| `golden-D.3` | the same match, but an unmatched report at 1 466 438 340 000 came in between | 1 466 438 340 000 | 1 466 438 580 000 | 1 466 438 110 020 | `P + 0` = 1 466 438 340 000 | 1 466 438 340 000 | unchanged | 1 466 438 340 000 |
| `golden-A.5` | at stop 13056 (exact end of stop path 1) | 1 466 438 580 000 | 1 466 439 300 000 | `T − 722 993` = 1 466 438 577 007 | `P + 0` = 1 466 438 580 000 | 1 466 438 580 000 | `dep <= lastArrivalTime` (1 466 438 580 000), so `lastArrivalTime + 1` | 1 466 438 580 001 |
| `golden-A.7` | at stop 14078 (exact end of stop path 2) | 1 466 440 197 000 | 1 466 440 560 000 | `T − 381 476` = 1 466 440 178 524 | `P + (−1)` = 1 466 440 196 999 | 1 466 440 196 999 | unchanged (`lastArrivalTime` is 1 466 440 183 984) | 1 466 440 196 999 |

*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`handleVehicleDepartingStop()`; `core/SpatialMatch.java` `lessThanOrEqualTo()`;
worked examples recorded.*

**[ARRDEP-032]** (Core) A departure record MUST then be created (ARRDEP-090)
for the old match's at-stop info `(block, tripIndex, stopPathIndex)` with time
`dep`, passed to the store step (ARRDEP-096), and checked for a terminal
departure event (section 3.11). `beginTime = dep`.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`handleVehicleDepartingStop()`.*

**[ARRDEP-033]** (Core) No rule in the generator compares a departure time with
the scheduled departure time of a wait stop or layover: a vehicle that leaves
a wait stop early gets a departure time before the scheduled time, and one
that leaves late gets its actual estimated time. The scheduled time affects
the result only through `waitAdjust` inside `ETT` when a wait stop lies
*between* the two positions given to `ETT`.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`;
`core/TravelTimes.java` `adjustTravelTimeForWaitStop()`.*

**Quirk.** If the vehicle moves *backward* out of the before-stop zone (old
match at the stop at the end of its path, new match earlier on the same path
and not at a stop), the checks of ARRDEP-024 pass and a departure is generated
for the stop even though the vehicle never passed it: `ETT(afterStop,
newMatch)` is 0 because the new match is behind, so `depNew = T` and step 4
gives `dep = T - 1`. A reimplementation need not preserve this; it is listed
so that a difference in output is recognised.

### 3.5 Ordering adjustment between an arrival and the following departure

The vehicle state carries two values used here: `lastArrivalTime` (epoch
milliseconds, initially 0, the latest arrival time created so far for the
vehicle — ARRDEP-093) and the *deferred arrival* (an arrival record that has
been created but not yet passed to the store step — ARRDEP-053).

**[ARRDEP-040]** (Core) Given a candidate departure time `dep` and `depNew`
from ARRDEP-031:

1. If there is a deferred arrival with time `A`:
   1. If `A >= dep`, both times are recomputed. Let `a = A - P`,
      `d = T - depNew`, `span = T - P` and
      `ratio = span / (a + d)` (floating point). Then
      `newArrival = P + round(ratio * a)` and `dep = newArrival + 1`. The
      deferred arrival is replaced by a copy that is identical except for its
      time, which is `newArrival`.
   2. The deferred arrival (replaced or not) is passed to the store step
      (ARRDEP-096) and the vehicle state's deferred arrival is cleared.
2. Otherwise, if `dep <= lastArrivalTime`, then `dep = lastArrivalTime + 1`.
3. If the resulting `dep >= T`, nothing more is done (the Java code only logs
   this, and only when debug logging is enabled).

The result is `dep`.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`adjustDepartureSoAfterArrival()`.*

**[ARRDEP-041]** (Core) The replacement copy in step 1.1 MUST be built directly
as a new arrival record with the same vehicle, AVL time, block, trip index,
stop path index and frequency start time. It MUST NOT go through the creation
step of ARRDEP-090, so the history caches keep the arrival with its original
time `A` while the database receives `newArrival`.

**Quirk.** This means the caches and the database can disagree by up to the
size of the adjustment for such arrivals. A reimplementation that wants
identical cache contents must copy this; one that updates the caches too is
more consistent but its predictions can differ slightly from the Java
system's.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`adjustDepartureSoAfterArrival()`; `db/structs/Arrival.java`
`withUpdatedTime()`.*

**[ARRDEP-042]** (Core) The deferred arrival MUST be cleared without being
stored whenever the vehicle's match is set to "no match" (the vehicle becomes
unpredictable). Such an arrival has reached the history caches (ARRDEP-092)
but never reaches the database.
*Source: `core/VehicleState.java` `setMatch()`.*

**Quirk.** A deferred arrival is flushed only inside ARRDEP-040, which runs
only when the old match is at a stop. If the pair of matches following the
deferral is rejected by ARRDEP-022 steps 4–6, the deferred arrival stays
pending until the first of these is processed:

- a departure from the stop the vehicle is at: ARRDEP-040 adjusts the pending
  arrival against that departure if necessary and stores it. The stop is
  normally the one of the pending arrival, where the vehicle still is. It is
  another stop only when the rejected pair ended at that other stop;
- an arrival at another stop (ARRDEP-052): ARRDEP-053 replaces the pending
  arrival or clears it, and it is never stored. This is what happens when the
  rejected pair left the vehicle between stops.

**Porting note.** `round` is Java `Math.round(double)`: `floor(x + 0.5)`, with
NaN giving 0. Go's `math.Round` rounds halves away from zero and converting NaN
to an integer is implementation-defined; write the Java rule out explicitly.
`a + d` is 0 only if the deferred arrival equals `P` and `depNew` equals `T`;
Java then yields `ratio = +Infinity` and `round(Infinity * 0) = round(NaN) = 0`,
that is `newArrival = P`.

### 3.6 Arrival at the stop the vehicle is now at

**[ARRDEP-050]** (Core) If the new match is not at a stop, no arrival is
generated in this step and `endTime = T`.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`handleVehicleArrivingAtStop()`.*

**[ARRDEP-051]** (Core) If the new match is at a stop, the arrival time at
that stop MUST be computed as follows. Let `endAtStop` be the end of the path
at the stop and `T_date` the date of the new AVL report.

1. `arrOld = beginTime + ETT(T_date, oldMatch, endAtStop)` — working forward
   from `beginTime` (ARRDEP-030/032). The *unmodified* old match is used as the
   start position even when `beginTime` is a departure time.
2. `arrNew`, working from the new report:
   - if the new match is at or before `endAtStop` (the vehicle has not reached
     the stop position yet): `arrNew = T + ETT(T_date, newMatch, endAtStop)`;
   - otherwise (the new match is just past the stop):
     `arrNew = T - ETT(T_date, afterStop, newMatch)`, where `afterStop` is the
     start of the path after the stop.
3. `arr = arrOld`; if `arrNew < arrOld` then `arr = arrNew` (the vehicle is
   known to be at the stop by `arrNew`).
4. If `arr <= P` then `arr = P + 1`.

*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`handleVehicleArrivingAtStop()`.*

**[ARRDEP-052]** (Core) An arrival record MUST then be created (ARRDEP-090)
for the new match's at-stop info `(block, tripIndex, stopPathIndex)` with time
`arr`. `endTime = arr`.
*Source: same.*

**[ARRDEP-053]** (Core) The arrival of ARRDEP-052 MUST be *deferred* — saved
in the vehicle state as the deferred arrival instead of being passed to the
store step — when both of these hold:

- `arr > T` (the estimated arrival is later than the AVL report being
  processed), and
- the at-stop info's stop path index is not `N - 1`, where `N` is the number
  of stop paths of the **new match's trip**.

Otherwise the vehicle state's deferred arrival MUST be cleared and the arrival
passed to the store step immediately. Deferral keeps a future-dated arrival
from being stored ahead of later matches; the arrival at the last stop of a
trip is never deferred because there may be no later match on that trip.
*Source: same.*

### 3.7 Stops passed between the two matches

**[ARRDEP-060]** (Core) After sections 3.4 and 3.6, arrivals and departures
for the stops strictly between the two matches MUST be generated by scaling
the expected travel and stop times to the time actually available.

1. `b = beginTime + 1`, `e = endTime - 1`.
2. `zeros` = the count from ARRDEP-061.
3. `total = ETT(P_date, oldMatch, newMatch)`.
4. `elapsed = e - b - zeros`.
5. `speedRatio = elapsed / total` (floating point) if `total > 5`; otherwise
   `speedRatio = 1.0`.
6. Start position `cur`: if the old match is at a stop, the stop path *after*
   that at-stop info (stepping with time `e` to choose the trip on a
   no-schedule block); otherwise the old match's stop path.
7. End position `end`: the new match's at-stop info if it is at a stop;
   otherwise the new match's stop path.
8. `t = ETT(T_date, oldMatch, justBeforeNextStop(oldMatch))` as a floating
   point number; `arrival = b + round(t * speedRatio)`.
9. While `cur` is earlier than `end` (ARRDEP-064):
   1. create an arrival (ARRDEP-090) for `cur`'s `(tripIndex, stopPathIndex)`
      with time `arrival` and pass it to the store step;
   2. `stop = stopTime(cur)`; if `stop * speedRatio < 1.0` then
      `stop = 1.0 / speedRatio`; `t += stop`;
      `departure = b + round(t * speedRatio)`; create a departure for `cur`
      with that time and pass it to the store step;
   3. step `cur` to the next stop path (ARRDEP-065);
      `travel = pathTravelTime(cur)`; if `travel * speedRatio < 1.0` then
      `travel = 1.0 / speedRatio`; `t += travel`;
      `arrival = b + round(t * speedRatio)`.

The block given to the created records is the new match's block; the stop
times and path travel times are read from the block of `cur`.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`handleIntermediateStops()`.*

**[ARRDEP-061]** (Core) `zeros` is counted by starting at the old match's stop
path and, while that path is earlier than the new match's stop path
(ARRDEP-064): add 1 if the path travel time is 0, add 1 if the stop time is 0,
then step to the next stop path (ARRDEP-065).
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`numberOfZeroTravelOrStopTimes()`.*

**[ARRDEP-062]** (Core) The `1.0 / speedRatio` substitutions in ARRDEP-060 make
every generated time normally at least 1 ms later than the one before it when
`speedRatio` is positive (rounding can occasionally make two equal), so that a vehicle's records sort correctly by time
even when a travel time or stop time is zero. The `+1`/`-1` on `b` and `e` and
the subtraction of `zeros` keep the generated times strictly inside
`(beginTime, endTime)` in the normal case.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`handleIntermediateStops()` comments and code.*

**[ARRDEP-063]** (Core) The intermediate-stop step does not apply ARRDEP-040,
does not consult `lastArrivalTime`, and does not clamp its results to `T`,
`P`, `beginTime` or `endTime`. In particular, when `elapsed <= 0` and
`total > 5` (ARRDEP-060 step 5) the `speedRatio` is zero or negative and the
generated times are not ordered.

**Quirk.** With `speedRatio == 0`, Java evaluates `1.0 / 0` as `+Infinity` and
`Infinity * 0` as NaN, and `round(NaN)` is 0, so every time generated in step
9.2 onward equals `b`. A reimplementation SHOULD produce the same values for
`speedRatio > 0` and MAY choose any defined behavior (for example, skipping
the step) for `speedRatio <= 0`; this situation requires `endTime - beginTime`
to be at most `2 + zeros` milliseconds.
*Source: same.*

**[ARRDEP-064]** (Core) "Stop path X is earlier than stop path Y":

- schedule-based block: X's trip index is less than Y's, or the trip indices
  are equal and X's stop path index is less than Y's;
- no-schedule block: X's stop path index is less than Y's (trip index
  ignored).

*Source: `core/Indices.java` `isEarlierStopPathThan()`.*

**[ARRDEP-065]** (Core) "Step to the next stop path": add 1 to the stop path
index and set the segment index to 0. If the stop path index is now past the
last stop path of the trip, set it to 0 and: on a schedule-based block add 1
to the trip index; on a no-schedule block add 1 to the trip index only if the
time of day (seconds) of the *stepping time* is strictly greater than the
trip's end time, otherwise stay on the same trip. The stepping time is the
time named by the requirement that steps; where none is named (ARRDEP-060
step 9.3 and ARRDEP-061) it is the current system time.
*Source: `core/Indices.java` `incrementStopPath()` overloads.*

**Quirk.** The no-schedule loop in ARRDEP-060 can only walk forward within one
pass of the trip: when the vehicle wraps from the last stop paths to the first
ones, `cur` (large stop path index) is not "earlier" than `end` (small index)
and no intermediate stops are generated for that pair of matches.

### 3.8 First match of an assignment (no old match)

**[ARRDEP-070]** (Core) When there is no old match, nothing MUST be generated
if the vehicle is being re-assigned to the block it was recently unassigned
from, that is, when all of these hold: the block the vehicle had when it was
last made unassigned is the same block it has now, and
`T < unassignedTime + 20 minutes`, where `unassignedTime` is the AVL time at
which it was unassigned. (Its early stops were presumably recorded during the
earlier assignment.)
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`estimateArrivalsDeparturesWithoutPreviousMatch()`; `core/VehicleState.java`
`vehicleNewlyAssignedToSameBlock()`, `setBlock()`.*

**[ARRDEP-071]** (Core) Otherwise records are estimated backward from the new
match only when all of these hold; if any fails, nothing is generated:

- the new match is on the first trip of the block (`tripIndex == 0`);
- `newMatch.stopPathIndex > 0`;
- `newMatch.stopPathIndex < transitclock.arrivalsDepartures.maxStopsWhenNoPreviousMatch`.

A vehicle that first matches on a later trip ("assigned mid-block") therefore
never gets back-filled records; neither does a vehicle that first matches on
stop path 0.

**Quirk.** The default value of the parameter is 1, and no integer is both
greater than 0 and less than 1, so **with the default configuration nothing is
ever generated for a first match**. Back-filling starts only when the
parameter is set to 2 or more, and then covers first matches on stop paths 1
to `value - 1`. The parameter's description ("still want to determine
arrival/departure times for earlier stops") suggests this is not what the
author meant, but it is what the code does and the reimplementation MUST
default to the same behavior.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`estimateArrivalsDeparturesWithoutPreviousMatch()`,
`maxStopsWhenNoPreviousMatch`.*

**[ARRDEP-072]** (Core) When ARRDEP-071 passes, with `k =
newMatch.stopPathIndex` and `start` the position at distance 0 of segment 0 of
stop path 0 of trip 0:

1. `dep = T - ETT(T_date, start, newMatch)`.
2. If the new match is not at stop `(0, 0)`: create a departure for stop path
   0 of trip 0 with time `dep` and pass it to the store step.
3. For `i` from 1 to `k - 1`:
   1. `arr = dep + pathTravelTime(0, i)`; create an arrival for `(0, i)` with
      time `arr` and pass it to the store step;
   2. if the new match is not at stop `(0, i)`: `dep = arr + stopTime(0, i)`;
      create a departure for `(0, i)` with time `dep` and pass it to the store
      step.
4. If the new match is at stop `(0, k)`: create an arrival for `(0, k)` with
   time `T` and pass it to the store step.

None of ARRDEP-040, the deferral of ARRDEP-053 or the terminal departure event
of section 3.11 applies to these records. Note that `ETT` from `start`
includes the full travel time and stop time of stop path 0 and, if stop path 0
is a wait stop, `waitAdjust` evaluated at the time of day of `T`.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`estimateArrivalsDeparturesWithoutPreviousMatch()`.*

**Quirk (likely bug).** The store step's trip-counter update (ARRDEP-098)
reads the old match for every record whose stop path index is not 0. In this
procedure there is no old match, so in the Java system the first such record
(any arrival in steps 3 or 4, any departure in step 3.2) is queued for the
database and logged, and then a `NullPointerException` is thrown. The
exception (observed) escapes the generator and the post-match sequence and is caught by
the AVL worker (`avl/AvlClient.java` `run()`), which logs it and abandons the
rest of the processing of that AVL report (including the end-of-block check
and the vehicle cache update of `06-matching.md`). Only a departure for stop
path 0 (step 2) is unaffected. The reimplementation SHOULD NOT reproduce the
crash: treat a missing old match as "do not increment the counter" and
continue with the remaining records.

### 3.9 Trips, blocks and loops

**[ARRDEP-080]** (Core) The generator has no special case for the boundary
between two trips of a schedule-based block; ARRDEP-060 walks across it. The
consequences, which a reimplementation MUST preserve, are:

- the last stop of trip `k` gets an arrival **and** a departure (as an
  intermediate stop, or through sections 3.4/3.6 when the vehicle was seen
  there);
- stop path 0 of trip `k+1` gets an arrival **and** a departure;
- when the last stop of trip `k` and the first stop of trip `k+1` are the same
  physical stop, four records with the same stop ID are produced (two trips ×
  arrival and departure); nothing is merged or suppressed.

*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`handleIntermediateStops()`; `core/Indices.java` `incrementStopPath()`.*

**[ARRDEP-081]** (Core) The arrival at the last stop of a trip MUST be passed
to the store step immediately even when its time is later than `T`
(ARRDEP-053). For the last trip of a block this is the final record of the
assignment: `06-matching.md` ends the assignment right after the post-match
sequence when the new match is at the end of the block (ARRDEP-015), so no
departure from the last stop of a block is ever generated.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`handleVehicleArrivingAtStop()`; `core/AvlProcessor.java`
`handlePossibleEndOfBlock()`.*

**[ARRDEP-082]** (Core) On a no-schedule block, a record for the last stop
path of its trip MUST NOT be stored, logged or counted (ARRDEP-096 step 2):
on a loop the last stop is the same place as the first stop, whose records are
kept. The record has nevertheless been through the creation step, so the
history caches and the holding-time generator have seen it (ARRDEP-092).
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`storeInDbAndLog()`.*

**[ARRDEP-083]** (Core) An arrival is generated for a stop only if some match
falls in that stop's zone (section 3.6), the stop lies between two matches
(section 3.7), or the back-fill of section 3.8 reaches it. If the last AVL
report of a block is received before the vehicle enters the zone of the last
stop, no arrival for that stop is ever generated; nothing is synthesised when
the assignment ends.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java` (absence of such a
step); `core/AvlProcessor.java` `handlePossibleEndOfBlock()`.*

### 3.10 Creating and storing a record

Every arrival and departure in sections 3.4–3.8 goes through two steps: the
*creation step*, then (immediately, later, or never) the *store step*. The
adjusted copy of ARRDEP-041 is the only record that skips the creation step.

**[ARRDEP-090]** (Core) The creation step MUST build the record with:

| Field | Value |
|---|---|
| vehicle ID | the vehicle being processed |
| time | the computed arrival or departure time |
| AVL time | the time of the AVL report being processed (`T`), for every record, including back-filled and intermediate ones |
| block, trip index, stop path index | as given by the requirement that creates the record |
| frequency start time | ARRDEP-094 |
| kind | arrival or departure |

then run the cache update of ARRDEP-092 and, for an arrival, ARRDEP-093.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`createArrivalTime()`, `createDepartureTime()`.*

**[ARRDEP-091]** (Core) The remaining stored fields are derived from the
block, trip and stop path when the record is built (column definitions in
`01-domain-model-and-schema.md`): configuration revision (the active one),
block ID, trip ID, direction ID, stop ID, GTFS stop sequence of the stop path,
stop path length (stored as a 32-bit float), route ID, route short name,
service ID of the block, the stop's order within the route direction, and the
scheduled time. The scheduled time MUST be set only on a schedule-based trip,
and then:

- for an **arrival** at the **last** stop of the trip, when the schedule has
  an arrival time for it: that arrival time;
- for a **departure** from any stop that is **not the last** stop of the trip,
  when the schedule has a departure time for it: that departure time;
- in every other case (arrival at a non-last stop, departure from the last
  stop, missing schedule time, no-schedule trip): null. (Java fails
  with a null-pointer error for a stop with neither time (observed); see the Quirk on
  untimed stops under MATCH-260 in `06-matching.md`.)

The schedule value (seconds into the day) is converted to an epoch time with
the seconds-into-day-to-epoch conversion of `03-utilities.md` (UTIL-067, the
20-hour rule), with the record's own time as the reference.
Schedule adherence is not stored; it is computed on demand as
`scheduledTime - time` in milliseconds (positive = early, negative = late) and
is undefined when the scheduled time is null.
*Source: `db/structs/ArrivalDeparture.java` constructor,
`getScheduleAdherence()`.*

**[ARRDEP-092]** (Core) The cache update MUST offer the new record to each of
the following, in this order:

1. the trip history cache;
2. the stop arrival/departure cache;
3. the dwell-time model cache, if one is configured
   (`transitclock.core.cache.dwellTimeModelCache`; none by default);
4. the schedule-based historical average cache;
5. the frequency-based historical average cache;
6. the holding-time generator, if one is configured (ARRDEP-150): ask it for a
   holding time for the record (sections 3.13.2 and 3.13.4); if it returns
   one, put it in the holding-time cache (ARRDEP-154) and set it as the
   vehicle's current holding time in the vehicle state; then, whether or not a
   holding time was returned, call the generator's departure handler
   (ARRDEP-166) with the record.

What each cache does with the record is in `08-prediction-generation.md`. An
error raised in step 4, 5 or 6 MUST be caught and reported and MUST NOT stop
the later steps or the record's creation. (The Java code prints a stack trace
to standard error. It does so for exceptions only: the holding-time cache
failure described in the Quirk under ARRDEP-154 escapes it.) An error in steps 1–3 propagates and aborts the processing
of the AVL report.

Step 6 is one guarded unit: producing the holding time, putting it in the
cache, setting it on the vehicle state and calling the departure handler share
a single error guard. An error raised while the holding time is produced or
stored therefore also **skips the departure handler** for that record; "whether
or not a holding time was returned" covers only the case where the generator
returns nothing without an error.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java` `updateCache()`.*

**Quirk.** The cache update happens at creation, before the store step's
checks. The caches therefore also receive: deferred arrivals with their
unadjusted times (ARRDEP-041), deferred arrivals that are later dropped
(ARRDEP-042 and its Quirk), records rejected by the plausibility check
(ARRDEP-097), and last-stop records of no-schedule trips (ARRDEP-082). The
database receives none of those as created. A reimplementation MUST keep this order
(caches first, then the store checks) to reproduce the Java system's
predictions.

**[ARRDEP-093]** (Core) After an arrival is created, if its time is strictly
greater than the vehicle state's `lastArrivalTime`, `lastArrivalTime` MUST be
set to it. `lastArrivalTime` starts at 0 for a new vehicle state and is never
reset, including across assignments.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`createArrivalTime()`; `core/VehicleState.java`.*

**[ARRDEP-094]** (Core) The frequency start time of a record is looked up in
the vehicle state's map of trip start times under the vehicle's current *trip
counter* (ARRDEP-098) at the moment of creation: the mapped epoch time if
there is one, otherwise null. The map is filled by prediction generation for
no-schedule trips (see `08-prediction-generation.md`, frequency-based trips);
for schedule-based blocks the value is normally null. The lookup is the same
for every block type.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`createArrivalTime()`, `createDepartureTime()`; `core/VehicleState.java`
`getTripStartTime()`.*

**Quirk (Java defect; do not copy).** With the default trip-history class every
record that has a frequency start time fails in step 1 of ARRDEP-092 (Quirk
under PRED-142 in `08-prediction-generation.md`). A vehicle on a no-schedule
block therefore stops producing arrivals and departures once such a start time
exists, usually in its first or second loop. The stop history, the vehicle
cache update and the vehicle-state row of that report are lost as well.
Predictions continue, because they are generated first. In the observed run
five records were stored and then none. A reimplementation MUST store the
records.

**[ARRDEP-096]** (Core) The store step MUST do the following, in order,
stopping where stated:

1. Plausibility check (ARRDEP-097): if it fails, stop.
2. If the record's block is a no-schedule block and the record's stop path is
   the last stop path of its trip, stop.
3. Queue the record for database storage through the asynchronous writer.
4. Write the record to the arrivals/departures log (see section 3.10 of
   `02-configuration-and-runtime.md`).
5. Update the vehicle's trip counter (ARRDEP-098).
6. Hand the record to prediction-accuracy bookkeeping (see
   `09-travel-times-and-prediction-accuracy.md`).

*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`storeInDbAndLog()`.*

**[ARRDEP-097]** (Core) Plausibility check. A record passes when
`|avlTime - time| < transitclock.arrivalsDepartures.allowableDifferenceBetweenAvlTimeSecs * 1000`
(strictly less). A record that fails MUST NOT be stored; an error is logged
with the e-mail marker (see RUN-162 in `02-configuration-and-runtime.md`). The
method's Java
comment says "within 30 minutes"; the default is one day.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java` `timeReasonable()`.*

**[ARRDEP-098]** (Core) Trip counter. Each vehicle state has an integer trip
counter starting at 0. For each record that reaches step 5 of the store step:

- if the record's stop path index is 0: add 1 if the record is an arrival; do
  nothing if it is a departure;
- otherwise: add 1 if the **old match's** stop path index is strictly greater
  than the record's stop path index.

"The old match" here is the match-history entry at position 1 at the moment
the record is stored, and only its stop path index is compared: trip indices
are not looked at. For a deferred arrival (ARRDEP-053) that is the old match
of the pair during which it is finally stored, not of the pair that created
it.

**Quirk.** The second rule also fires **inside a single trip**. When the old
match is just past a stop — on stop path `k+1` with at-stop info for stop
path `k` (ARRDEP-010 step 2) — the departure of ARRDEP-032 is a record for
stop path `k`, and the old match's stop path index `k+1` is greater than `k`.
So for every `k >= 1` such a departure adds 1 to the counter, although no trip
boundary was crossed. (For `k = 0` the first rule applies and a departure adds
nothing.) Example on fixture LINE-5: old match at `(2, 31.25)` (just past
`S1`), new match at `(2, 500)`; the departure from `S1` is a record for stop
path 1, the old match's stop path index is 2, and the counter goes from 0
to 1 (AT-ARRDEP-079). Whether this happens for a given stop depends only on
where the AVL reports happen to fall, so on a trip with many stops the counter
can advance several times.

**Quirk.** The second rule fires for *every* record of the new trip while the
old match is still on the previous trip: a pair of matches that spans a trip
boundary and passes stop paths 0, 1 and 2 of the new trip increments the
counter once for the arrival at stop path 0 and once each for the arrival and
departure at stop paths 1 and 2 (when the old match's stop path index is
larger than 2). The counter is only used as the key for frequency start times
(ARRDEP-094), so the effect is that such a vehicle's subsequent records carry
a null frequency start time until prediction generation registers a start time
under the new counter value. Copy the rule as written if frequency-based
output must match the Java system. The no-old-match case is covered by the
quirk under ARRDEP-072.
*Source: `core/VehicleState.java` `incrementTripCounter(ArrivalDeparture)`.*

### 3.11 Terminal departure events

**[ARRDEP-110]** (Core) After the departure of ARRDEP-032 has been through
the store step, and only for that departure (never for intermediate or
back-filled departures), its time MUST be checked against the schedule. The
check applies only when the departure's stop path index is 0 and the departure
has a scheduled time. Let `adh = scheduledTime - time` (milliseconds).

- If `adh > transitclock.core.allowableEarlyDepartureTimeForLoggingEvent * 1000`
  (strictly), create a vehicle event of type `Left terminal early`.
- If `-adh > transitclock.core.allowableLateDepartureTimeForLoggingEvent * 1000`
  (strictly), create a vehicle event of type `Left terminal late`.

The check runs even when the store step rejected the departure.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`logEventIfVehicleDepartedEarlyOrLate()`; `core/TemporalDifference.java`
`isEarlierThan()`, `isLaterThan()`.*

**[ARRDEP-111]** (Core) The vehicle event MUST be created with: event time
= current system time; AVL time and location from the AVL report being
processed; vehicle ID; `predictable = true`; `becameUnpredictable = false`;
supervisor null; and route ID, route short name, block ID, service ID, trip ID
and stop ID taken from the vehicle's **new match** (so the stop ID is the stop
at the end of the new match's stop path, not the terminal that was left). The
description is

```
Vehicle <vehicleId> left stop <stopId> "<stop name>" for route "<route name>" <adh>. Scheduled departure time was <time>
```

where `<stopId>`, the stop name and the route name are those of the departure
record, `<adh>` is the schedule-adherence string of `03-utilities.md`
(elapsed-time text followed by ` (early)`, ` (ontime)` or ` (late)`), and
`<time>` is the scheduled time (an epoch time, ARRDEP-091) formatted by
`timeStr` of `03-utilities.md` (UTIL-078): layout `HH:mm:ss z`, 24-hour clock,
followed by a space and the short zone name, in the **default zone** of
UTIL-061. A reimplementation SHOULD format it in the agency's time zone, which
is what the default zone is meant to be. The event is logged and queued for
database storage (see `01-domain-model-and-schema.md`, vehicle events).

**Quirk.** In the Java system the zone of `<time>` is whatever the JVM default
zone was when the `Time` class was first initialised, which can be the host's
zone instead of the agency's (Quirk under UTIL-061). In the recording
`golden/wmata-5a-golden.txt` (`event` row of `golden-C`, type
`Left terminal late`) the scheduled departure 1 466 438 100 000 of an
`America/New_York` agency was written as `08:55:00 PDT` on a host in
`America/Los_Angeles`; in the agency zone it is `11:55:00 EDT`. A test that
compares this description with Java output MUST NOT compare the text after
`Scheduled departure time was ` literally. The rest of the recorded
description is zone-independent:
`Vehicle golden-C left stop 14253 "DULLES AIRPORT MAIN TERMINAL + ARRIVALS/DOOR" for route "5A - DC-DULLES" -6.2 min (late). Scheduled departure time was `
followed by the time (AT-ARRDEP-075).

The `Not leaving terminal` event of `06-matching.md` (MATCH-045) ends with a
similar phrase but formats its time differently (time of day without a zone
name); the two MUST NOT share a formatter.
*Source: `core/ArrivalDepartureGeneratorDefaultImpl.java`
`logEventIfVehicleDepartedEarlyOrLate()`; `db/structs/VehicleEvent.java`
`create()`; `utils/Time.java` `timeStr()` and the static `timeFormat24`.*

### 3.12 Headways

A *headway* here is the time between two vehicles passing the same stop.

**[ARRDEP-120]** (Core) The headway generator is chosen once, on first use, by
`transitclock.core.headwayGeneratorClass`. The default generator
(`org.transitclock.core.HeadwayGeneratorDefaultImpl`) MUST return nothing for
every call, so with the default configuration no headway is ever produced or
stored.
*Source: `core/HeadwayGeneratorFactory.java`;
`core/HeadwayGeneratorDefaultImpl.java` `generate()`.*

**[ARRDEP-121]** (Extended) Two further generators exist,
`org.transitclock.core.headwaygenerator.LastArrivalsHeadwayGenerator`
(compares **arrivals**) and
`org.transitclock.core.headwaygenerator.LastDepartureHeadwayGenerator`
(compares **departures**). Both use the procedure of ARRDEP-122 with their
own *kind* of event, then differ as in ARRDEP-125 and ARRDEP-126. Any error
raised inside either generator MUST result in "nothing returned" (the Java
code catches every exception and prints a stack trace).
*Source: `core/headwaygenerator/LastArrivalsHeadwayGenerator.java`,
`core/headwaygenerator/LastDepartureHeadwayGenerator.java` `generate()`.*

**[ARRDEP-122]** (Extended) Common procedure, for a vehicle `V` with new match
`m` and AVL time `T`:

1. **Reference stop.** If `m` is at the stop at the start of its own stop path
   (it is just past that stop) and that stop belongs to the same trip index
   as `m`, move to the stop path before it. Then go back
   one more stop path. If that is before the start of the block, return
   nothing. The reference stop `S` is the stop at the end of the resulting
   stop path (Java takes it from the at-stop information of a match placed at
   the end of that path, ARRDEP-010, which is that stop whenever
   `transitclock.core.beforeStopDistance` is greater than 0). In words: the last stop the vehicle has fully left behind, not
   counting a stop whose zone it is still in.
2. **History.** Read the stop arrival/departure cache for stop `S` and the
   calendar day containing `T` (see `08-prediction-generation.md`). The result
   is a list of events ordered newest first. If there is no list, return
   nothing.
3. **Scan.** An event *qualifies* when it is of the generator's kind, its stop
   ID is `S`, and either the vehicle's current trip has no direction ID or the
   event's direction ID equals it. Walk the list from the newest event,
   keeping two indices `own` and `other`, both initially unset; stop as soon
   as `other` is set:
   - if the event qualifies and its vehicle is `V`, set `own` to this index
     (overwriting any earlier value);
   - if `own` is set and the event qualifies and its vehicle is not `V`, set
     `other` to this index.
4. If either index is unset, return nothing.
5. `headway = |time(own) - time(other)|` in milliseconds.

The **vehicle ahead** is therefore the vehicle of the newest qualifying event
that is older than at least one of `V`'s own qualifying events, and `V`'s
event is the oldest of `V`'s events that are newer than it. Qualifying events
of other vehicles newer than all of `V`'s are skipped.

**Quirk.** Events are not filtered by route, only by stop and direction ID. At
a stop shared by several routes the vehicle ahead can be on another route.
*Source: both generators' `generate()`; `core/SpatialMatch.java`
`getMatchAtPreviousStop()`.*

**[ARRDEP-123]** (Extended) The headway record MUST be populated as:

| Field | Value |
|---|---|
| `headway` | the value from ARRDEP-122 step 5, milliseconds, stored as a double |
| `creationTime` | `T` (the AVL time, not the system time) |
| `vehicleId` | `V` |
| `otherVehicleId` | vehicle of event `other` |
| `stopId` | `S` |
| `tripId`, `routeId` | the vehicle's current trip and its route ID |
| `firstDeparture` | time of event `own` |
| `secondDeparture` | time of event `other` |
| `configRev` | the active configuration revision |
| `average`, `variance`, `coefficientOfVariation` | 0 until ARRDEP-124 sets them |
| `numVehicles` | 0 until ARRDEP-124 sets it |

`firstDeparture` and `secondDeparture` hold arrival times when the arrival
generator is used.
*Source: both generators' `generate()`; `db/structs/Headway.java`
constructor.*

**[ARRDEP-124]** (Extended) System statistics. Let `vehicles` be every
vehicle in the vehicle cache (Java `VehicleDataCache`: the in-memory table of
the latest published state of each vehicle) excluding schedule-based
pseudo-vehicles, and `H` the list of current
headways held in the vehicle states of those vehicles that have one. Then:

- `mean = sum(h.headway) / |H|`;
- `variance = sum((h.headway - mean)^2) / |H|` (population variance);
- `coefficientOfVariation = variance / (mean * mean)`.

| | Every vehicle has a headway (`|H| == |vehicles|`) | Otherwise |
|---|---|---|
| Arrival generator | set `average`, `variance`, `coefficientOfVariation` as above and `numVehicles = |H|` | leave all four at 0 |
| Departure generator | same | set `average = variance = coefficientOfVariation = -1` and `numVehicles = |H|` |

**Quirk.** The value called coefficient of variation is variance divided by
the squared mean — the *square* of the usual coefficient of variation
(standard deviation over mean). Stored data and any consumer depend on the
formula as written.

**Quirk.** The Java comment says "only set if have values for all vehicles on
route", but the population is every vehicle in the system, not the vehicles
on the route. With an empty vehicle cache both counts are 0, the "every
vehicle" branch is taken and the statistics are `0/0` (NaN).
*Source: both generators' `setSystemVariance()`, `average()`, `variance()`,
`coefficientOfVariance()`.*

**[ARRDEP-125]** (Extended) Arrival generator: after ARRDEP-123 it applies
ARRDEP-124 and returns the record, every time. Because the record is stored on
the vehicle state only after the generator returns (ARRDEP-006), the
statistics use this vehicle's *previous* headway, not the new one, and the
same headway is returned and stored again for every AVL report until the
events at the reference stop change.
*Source: `core/headwaygenerator/LastArrivalsHeadwayGenerator.java`.*

**[ARRDEP-126]** (Extended) Departure generator: after ARRDEP-123,

1. if `|creationTime - firstDeparture| > 1 200 000` ms (20 minutes) **or**
   the index `own` is greater than 5: clear the vehicle state's current
   headway and return nothing;
2. else if the vehicle state has no current headway, or its current headway
   differs from the new one in any of `headway`, `vehicleId`,
   `otherVehicleId`, `stopId`, `tripId` or `routeId`: set the new record as
   the vehicle state's current headway, apply ARRDEP-124 (which now includes
   the new record), and return it;
3. else (identical to the current headway): return nothing, leaving the
   vehicle state unchanged.

*Source: `core/headwaygenerator/LastDepartureHeadwayGenerator.java`;
`db/structs/Headway.java` `equals()`.*

**[ARRDEP-127]** (Extended) `HeadwayDetails` is a value used by prediction
generators (see `08-prediction-generation.md`, Kalman and dwell-time
predictors) to describe a *predicted* headway at a stop. It is built from a
predicted arrival time of the vehicle (epoch milliseconds) and either the
vehicle ahead's prediction or the vehicle ahead's actual arrival. Its headway
is `predictedArrival - (ahead's prediction time or ahead's arrival time)`, in
milliseconds, or "none" if the predicted arrival is absent. Its "other vehicle
ID" is the vehicle ahead's. It is "based on a prediction" exactly when it was
built from the vehicle ahead's prediction.
*Source: `core/HeadwayDetails.java`.*

### 3.13 Holding times

#### 3.13.1 Selection, control stops, storage

**[ARRDEP-150]** (Extended) The holding-time generator is chosen once, on
first use, by `transitclock.core.holdingTimeGeneratorClass`. When the
parameter is null or empty (the default) there is **no** generator: every
holding-time hook in this section and in `08-prediction-generation.md` is
skipped, no holding time is ever produced, and the vehicle state's holding
time stays null.
*Source: `core/holdingmethod/HoldingTimeGeneratorFactory.java`.*

**[ARRDEP-151]** (Extended) A holding-time generator has four operations:

- list the control stops;
- produce a holding time for an arrival/departure record just created
  (called from ARRDEP-092 step 6);
- produce a holding time for a prediction (called from prediction generation,
  ARRDEP-180);
- handle a departure (called from ARRDEP-092 step 6 for every record, arrival
  or departure).

Two generators exist:
`org.transitclock.core.holdingmethod.HoldingTimeGeneratorDefaultImpl`
(sections 3.13.2–3.13.4) and
`org.transitclock.core.holdingmethod.SimpleHoldingTimeGeneratorImpl`
(section 3.13.5). Neither reads the vehicle state passed to the two "produce"
operations.
*Source: `core/holdingmethod/HoldingTimeGenerator.java`.*

**[ARRDEP-152]** (Extended) `transitclock.holding.controlStops` is a list of
strings. An entry containing `:` is split on `:`; the first part is the stop
ID and the second the stop path index (kept as text). An entry without `:` is
a stop ID with no stop path index.
*Source: `core/holdingmethod/ControlStop.java`.*

**[ARRDEP-153]** (Extended) A holding-time record produced in this section
has (columns in `01-domain-model-and-schema.md`):

| Field | Meaning as populated here |
|---|---|
| `holdingTime` | epoch time before which the vehicle should not leave the stop |
| `creationTime` | system time when the record was produced |
| `vehicleId`, `stopId`, `tripId`, `routeId` | from the arrival event or the arrival prediction |
| `arrivalTime` | the arrival time the calculation started from (actual or predicted) |
| `arrivalPredictionUsed` | true when produced from a prediction |
| `arrivalUsed` | true when produced from an actual arrival (but see the quirk in ARRDEP-171) |
| `hasD1` | true when a reference departure of the vehicle ahead was found |
| `numberPredictionsUsed` | number of arrival predictions of following vehicles available to the calculation (0 when the planned-headway formula was used) |
| `configRev` | the active configuration revision |

The *hold duration* is `holdingTime - arrivalTime` and is never negative.
There is no parameter that caps the hold duration.
*Source: `db/structs/HoldingTime.java`; both generators.*

**[ARRDEP-154]** (Extended) The holding-time cache maps a key to the most
recent holding-time record put under it. The key is made of stop ID, vehicle
ID and trip ID, but **two keys are equal when their stop ID and vehicle ID are
equal; the trip ID is ignored**. An entry expires one hour after it was put.
The cache is read only by the holding-time service interface (see
`10-service-interfaces.md`); nothing in the Core removes an entry.

**Quirk (Java defect; do not copy).** In a running Java Core this cache cannot
be created. Its class opens a second Ehcache manager on the persistence
directory that the manager of the history caches has already locked. The first
holding time produced for a record therefore raises a Java `Error`
("Persistence directory already locked by this process"), and every later one
raises another. The guard of ARRDEP-092 step 6 catches only `Exception`, so the
arrival or departure record is not created, the rest of the processing of the
AVL report is abandoned (later arrivals and departures, the vehicle cache update
and the vehicle-state row), and the
vehicle state never receives a holding time (ARRDEP-155). Only the database row that the generator queued
remains. The report's predictions already exist (ARRDEP-004), unless
`transitclock.core.generateHoldingTimeWhenPredictionWithin` is greater than 0:
then the error can arise inside prediction generation, and the report produces
no predictions either. This happens only when a holding-time generator is configured; none
is by default. A reimplementation MUST implement this section as written,
keeping one entry per (stop, vehicle) for one hour. This is a deliberate
difference: the Java system is no working reference for holding times in the
cache, the vehicle state or the holding-time service. (The cache is also
configured with a capacity of one entry, which would matter if it could be
created, and its key-listing operation returns null, not an empty list.)
Observed by running the generator and caches of the Java build with the shipped
`ehcache.xml`.
*Source: `core/dataCache/HoldingTimeCache.java`,
`core/dataCache/HoldingTimeCacheKey.java`;
`transitclock/src/main/resources/ehcache.xml`.*

**[ARRDEP-155]** (Extended) Each vehicle state holds at most one current
holding time. It is set whenever a hook obtains a holding time for the vehicle
(ARRDEP-092 step 6, ARRDEP-180) and cleared only by ARRDEP-166. It is the
value published with the vehicle through the service interfaces, and the
source for "which vehicles are currently being held at stop S" in ARRDEP-163.
*Source: `core/VehicleState.java` `getHoldingTime()`, `setHoldingTime()`.*

**[ARRDEP-156]** (Extended) A produced holding-time record is queued for
database storage when `transitclock.holding.storeHoldingTimes` is true, with
the exceptions stated in ARRDEP-175. Each call of a "produce" operation that
returns a record queues a new row; nothing is updated in place.
*Source: both generators.*

**[ARRDEP-157]** (Extended) Helper functions of a holding-time record, used
below and by clients:

- *time to leave* at time `now`: `now` if `now` is strictly after
  `holdingTime`, otherwise `holdingTime`;
- *may leave* at time `now`: true exactly when `holdingTime` is strictly
  before `now`.

*Source: `db/structs/HoldingTime.java` `getTimeToLeave()`, `leaveStop()`.*

#### 3.13.2 Default generator: formulas and look-ups

**[ARRDEP-160]** (Extended) For the default generator a stop is a control stop
when its stop ID equals the stop ID of any entry of
`transitclock.holding.controlStops`; stop path indices in the entries are
ignored. When the list is unset there are no control stops, and the generator
logs one warning when it is constructed.
*Source: `core/holdingmethod/HoldingTimeGeneratorDefaultImpl.java`
constructor, `isControlStop()`, `getControlPointStops()`.*

**[ARRDEP-161]** (Extended) *Look-ahead formula.* Inputs: the vehicle's
arrival time `arr`, a reference departure time `dep` of the vehicle ahead, the
ascending list `N[0..]` of predicted arrival times of the vehicles behind, and
`max = transitclock.holding.maxPredictionsForHoldingTimeCalculation`. All are
epoch milliseconds; division is integer division truncating toward zero.

```
best = -1
for i in 0 .. min(len(N), max) - 1:
    best = max(best, (N[i] - dep) / (i + 2))
hold = max(best - (arr - dep), 0)
```

`(N[i] - dep) / (i + 2)` is the headway that would result if the `i + 2`
gaps between the vehicle ahead and the `(i+1)`-th follower were made equal;
the vehicle is held until its own gap to the vehicle ahead reaches the largest
of those.
*Source: `core/holdingmethod/HoldingTimeGeneratorDefaultImpl.java`
`calculateHoldingTime(Long, Long, Long[], int)`.*

**[ARRDEP-162]** (Extended) *Planned-headway formula.*
`hold = max(transitclock.holding.plannedHeadwayMsec - |arr - dep|, 0)`.
*Source: `core/holdingmethod/HoldingTimeGeneratorDefaultImpl.java`
`calculateHoldingTime(long, long)`.*

**[ARRDEP-163]** (Extended) Look-ups used by the default generator:

- *Last departure of another vehicle* at stop `S` for a time `t` and a vehicle
  `V`: read the stop arrival/departure cache for `S` and the day of `t`; among
  the departure events whose vehicle is not `V`, take the one with the
  greatest time (the first in the newest-first list). Events are not filtered
  by route, direction or trip, and are not required to be earlier than `t`.
  None if there is no such event.
- *Vehicles currently held* at stop `S`: the current holding times
  (ARRDEP-155) of all vehicles in the vehicle cache whose stop ID is `S`.
- *Next departure by holding time* at `S` for vehicle `V`: among the vehicles
  currently held at `S`, excluding `V` and excluding holding times with
  `arrivalPredictionUsed == true`, the record with the earliest `holdingTime`.
  None if there is none.
- *First arrival after* time `t` of vehicle `W` at stop `S`: among the arrival
  events of `W` at `S` in the stop arrival/departure cache for the day of `t`
  whose time is strictly after `t`, the one closest to `t`. None if there is
  none.

*Source: `core/holdingmethod/HoldingTimeGeneratorDefaultImpl.java`
`getLastVehicleDepartureTime()`, `getCurrentHoldingTimesForStop()`,
`getNextDepartureByHoldingTime()`, `getLastVehicleArrivalEvent()`.*

#### 3.13.3 Default generator: holding time for an arrival event

**[ARRDEP-165]** (Extended) Given a just-created record `e`:

1. If `transitclock.holding.usearrivalevents` is false, return nothing.
2. If `e` is not an arrival, or its stop is not a control stop (ARRDEP-160),
   return nothing.
3. Collect predictions: for each vehicle in the vehicle cache, the first
   prediction of that vehicle for `e`'s route and stop in the prediction cache
   (searching at most 5 predictions per route/stop/destination), if any. This is
   the query of PRED-124 in `08-prediction-generation.md`, so predictions earlier
   than the system time have been removed (PRED-121). Sort
   ascending by prediction time. If the first element belongs to `e`'s
   vehicle, remove it (only the first element is checked). Let `N` be the
   prediction times of the remaining list.
4. `byHold` = next departure by holding time at the stop for `e`'s vehicle;
   `lastDep` = last departure of another vehicle at the stop for `e.time`
   (ARRDEP-163).
5. Choose the reference departure and formula:

   | Case | More than one prediction in `N` | Otherwise |
   |---|---|---|
   | `byHold` exists | look-ahead with `dep = timeToLeave(byHold, e.time)` (ARRDEP-157) | planned-headway with `dep = byHold.holdingTime` |
   | else `lastDep` exists | look-ahead with `dep = lastDep.time` | planned-headway with `dep = lastDep.time` |
   | neither | `hold = 0`, `hasD1 = false` | same |

   `arr = e.time` in every case.
6. Return a record with `holdingTime = e.time + hold`, `arrivalTime = e.time`,
   `arrivalPredictionUsed = false`, `arrivalUsed = true`, `hasD1 = true`
   unless the last row applied, and `numberPredictionsUsed = len(N)` when the
   look-ahead formula was used (the whole list length, even when it exceeds
   `max`), otherwise 0. Queue it per ARRDEP-156.

A single remaining prediction is not enough for the look-ahead formula: the
threshold is "more than one".
*Source: `core/holdingmethod/HoldingTimeGeneratorDefaultImpl.java`
`generateHoldingTime(VehicleState, IpcArrivalDeparture)`.*

**[ARRDEP-166]** (Extended) Departure handler of the default generator. When
the record is a **departure** from a control stop:

1. clear the vehicle state's current holding time (the vehicle has left the
   stop). The holding-time cache entry is not removed;
2. if `transitclock.holding.regenerateondeparture` is true: for each vehicle
   currently held at that stop (ARRDEP-163; the departing vehicle is no longer
   among them), find its first arrival at the stop after the departure
   record's AVL time, produce a holding time for that arrival event
   (ARRDEP-165, through the configured generator), put it in the holding-time
   cache and set it as that vehicle's current holding time.

For any other record the handler does nothing.

**Quirk.** Step 2 looks for an arrival *after* the AVL time of the departing
vehicle's report, but a vehicle being held arrived *before* it, so the look-up
normally finds nothing; Java then dereferences null, the error is swallowed by
ARRDEP-092, and the remaining held vehicles are not processed. With the
default (`false`) this code does not run. A reimplementation MAY treat "no
arrival found" as "leave that vehicle's holding time unchanged".
*Source: `core/holdingmethod/HoldingTimeGeneratorDefaultImpl.java`
`handleDeparture()`.*

#### 3.13.4 Default generator: holding time for an arrival prediction

**[ARRDEP-170]** (Extended) Given a prediction `p`:

1. If `transitclock.holding.usearrivalpredictions` is false, return nothing.
2. If `p` is not an arrival prediction, or its stop is not a control stop,
   return nothing.
3. Let `all` be the predictions that the query of PRED-120 in
   `08-prediction-generation.md` returns for `p`'s route and stop, with no
   direction and no limit on their number, sorted ascending by prediction time.
   (The query removes expired predictions and, at a stop that also has other
   predictions, hides a destination that has only end-of-trip predictions.) When this
   is called from prediction generation (ARRDEP-180) the cache still holds the
   predictions from the vehicle's *previous* AVL report (ARRDEP-005 replaces
   them only after generation finishes), so `p` itself is not in `all`; an
   earlier prediction for the same trip and stop usually is.
   - `fwd` (the "forward departure prediction"): scan `all`; remember the
     index of each arrival prediction with `p`'s stop and trip ID; return the
     first element *after* a remembered index that is a departure prediction
     for the same stop and a different trip ID. None if there is none.
   - `back`: the elements of `all` that are arrival predictions, have a
     prediction time strictly greater than `p`'s, and belong to a different
     vehicle; `N` = their prediction times.
   - `lastDep` = last departure of another vehicle at the stop for
     `p.predictionTime` (ARRDEP-163).
4. With `arr = p.predictionTime`, `F = fwd.predictionTime`,
   `L = lastDep.time`:

   | `fwd` | `lastDep` | `back` non-empty | `back` empty |
   |---|---|---|---|
   | yes | yes | look-ahead with `dep = min(L, F)` | planned-headway with **`arr = min(L, F)`** and `dep = L` |
   | yes | no | look-ahead with `dep = F` | planned-headway with `dep = F` |
   | no | yes | look-ahead with `dep = L` | planned-headway with `dep = L` |
   | no | no | `hold = 0`, `hasD1 = false`, `arrivalUsed = true` | same |

5. Return a record with `holdingTime = p.predictionTime + hold`,
   `arrivalTime = p.predictionTime`, `arrivalPredictionUsed = true`,
   `arrivalUsed = false`, `hasD1 = true`, and `numberPredictionsUsed =
   len(N)` for look-ahead or 0 for planned-headway — except for the last row
   of the table, which sets the flags shown there. Queue it per ARRDEP-156.

*Source: `core/holdingmethod/HoldingTimeGeneratorDefaultImpl.java`
`generateHoldingTime(VehicleState, IpcPrediction)`,
`getForwardVehicleDeparturePrediction()`, `getBackwardArrivalPredictions()`.*

**[ARRDEP-171]** (Extended) Quirks of ARRDEP-170 that a reimplementation
MUST reproduce to get the same holding times, each of which the project owner
may prefer to fix:

- `fwd` is named "forward vehicle" but is a departure predicted *later* than
  `p` for a different trip, that is, normally the vehicle *behind* at that
  stop, or `p`'s own vehicle on a later trip.
- In the "both exist, `back` empty" cell the planned-headway formula is given
  `min(L, F)` in place of the predicted arrival, so
  `hold = max(plannedHeadwayMsec - |min(L, F) - L|, 0)`, which does not depend
  on when the vehicle is predicted to arrive.
- The "neither" row sets `arrivalUsed = true` although the record comes from a
  prediction.

*Source: same.*

#### 3.13.5 Simple generator

**[ARRDEP-175]** (Extended) `SimpleHoldingTimeGeneratorImpl` behaves as
follows.

- *Control stop test:* the record's stop ID **and** its stop path index
  (as decimal text) must both equal an entry of
  `transitclock.holding.controlStops`. Only entries written
  `stopId:stopPathIndex` can match; an entry that is a bare stop ID never
  matches. If the list is unset the Java code fails with a null dereference,
  which ARRDEP-092 swallows; the effect is "no holding time".
- *Arrival event:* if the record is an arrival at a control stop, find the
  departure event with the greatest time at that stop on the day of the
  arrival, from **any** vehicle including the arriving one. If found:
  `hold` = planned-headway formula (ARRDEP-162) with `arr` = the arrival time
  and `dep` = that departure's time; return a record with
  `holdingTime = arr + hold`, `arrivalPredictionUsed = false`,
  `arrivalUsed = true`, `hasD1 = true`, `numberPredictionsUsed = 0`, queued
  per ARRDEP-156. If not found: return a record with `holdingTime = arr`,
  `hasD1 = false`, the other fields the same, and **do not** queue it for the
  database. Any other record: return nothing.
- *Prediction:* always return nothing.
- *Departure handler:* does nothing. With this generator a vehicle state's
  holding time is therefore never cleared; it is only replaced by the next
  one.

*Source: `core/holdingmethod/SimpleHoldingTimeGeneratorImpl.java`.*

#### 3.13.6 Interaction with predictions

**[ARRDEP-180]** (Extended) Prediction generation calls the "produce for a
prediction" operation at two points while walking the stops ahead of a
vehicle. They are specified in `08-prediction-generation.md` and summarised
here because they determine when holding times appear:

1. For each stop's prediction `p`, if a generator is configured and
   `0 < p.predictionTime - systemTime <
   transitclock.core.generateHoldingTimeWhenPredictionWithin`: produce a
   holding time for `p`; if one is returned, put it in the holding-time cache
   and set it as the vehicle's current holding time. With the default of 0
   this never happens.
2. If the parameter `useHoldingTimeInPrediction` (this is the full property
   name; it has no `transitclock.` prefix) is true, a generator is configured
   and `p` is an arrival prediction: produce a holding time for `p` again; if
   its hold duration (`holdingTime - arrivalTime`) is strictly greater than
   the stop path's expected stop time, add the hold duration to the running
   prediction time used for the departure from that stop and for all stops
   after it. The stop time has already been added, so both are counted.

Because every AVL report regenerates the vehicle's predictions, holding times
derived from predictions are recomputed on every report for which the window
of point 1 is open, and each recomputation queues a new database row when
`transitclock.holding.storeHoldingTimes` is true (twice per stop when both
points are active).
*Source: `core/PredictionGeneratorDefaultImpl.java` (prediction loop).*

**[ARRDEP-181]** (Extended) Order of events for one AVL report, given
ARRDEP-003: prediction-based holding times (ARRDEP-180) are produced first;
then, during arrival/departure generation, an arrival at a control stop
replaces the vehicle's prediction-based holding time with an arrival-based one
(ARRDEP-165), and a departure from a control stop clears it (ARRDEP-166). An
arrival-based holding time is distinguished by `arrivalPredictionUsed ==
false`; only those are used as the reference departure of a held vehicle in
ARRDEP-163.
*Source: `core/MatchProcessor.java`;
`core/ArrivalDepartureGeneratorDefaultImpl.java` `updateCache()`.*

**[ARRDEP-185]** (Legacy) The following exist in the Java code and have no
caller; a reimplementation MAY omit them:
`ArrivalDeparturesToProcessHoldingTimesFor` (a process-wide list of records
with add, clear and read operations);
`HoldingTimeGeneratorDefaultImpl.getOrderedListOfVehicles()` (orders the
predictable vehicles of a route by following each vehicle's headway record to
its `otherVehicleId`); `addArrivalTimesForVehiclesAtStop()`;
`predictionsToLongArrayList()`; the four-argument formula and the two
prediction look-ups in `SimpleHoldingTimeGeneratorImpl`; and the `main()`
method of `HoldingTimeGeneratorDefaultImpl`, whose sample inputs are
transcribed in AT-ARRDEP-061.
*Source: the named files.*

## 4. Configuration

Parameters read by the code in this section. The full catalogue is in
`02-configuration-and-runtime.md`.

| Parameter | Type, default, unit | Effect here |
|---|---|---|
| `transitclock.core.onlyNeedArrivalDepartures` | boolean, default false | When true the post-match sequence skips predictions, headways and match records and only generates arrivals/departures (ARRDEP-003). Meant for batch reprocessing of AVL data. |
| `transitclock.core.maxPredictionTimeForDbSecs` | integer, default 1800, seconds | A prediction is stored in the database only if it is less than this far ahead of its AVL time; 0 or negative stores none (ARRDEP-005). |
| `transitclock.core.arrivalDepartureGeneratorClass` | string, default `org.transitclock.core.ArrivalDepartureGeneratorDefaultImpl` | Selects the arrival/departure generator (ARRDEP-020). |
| `transitclock.core.headwayGeneratorClass` | string, default `org.transitclock.core.HeadwayGeneratorDefaultImpl` | Selects the headway generator (ARRDEP-120). |
| `transitclock.core.holdingTimeGeneratorClass` | string, default null | Selects the holding-time generator; null or empty means none (ARRDEP-150). |
| `transitclock.core.beforeStopDistance` | double, default 50.0, metres | Depth of the at-stop zone before a stop (ARRDEP-010). |
| `transitclock.core.afterStopDistance` | double, default 50.0, metres | Depth of the at-stop zone after a stop (ARRDEP-010). |
| `transitclock.core.layoverDistance` | double, default 2000.0, metres | A layover match farther than this from its segment suppresses arrival/departure generation for the pair of matches (ARRDEP-022). |
| `transitclock.arrivalsDepartures.maxStopsBetweenMatches` | integer, default 12 | More stop paths than this between two matches suppresses generation for the pair (ARRDEP-024). |
| `transitclock.arrivalsDepartures.maxStopsWhenNoPreviousMatch` | integer, default 1 | Back-fill on a first match happens only for a stop path index strictly between 0 and this value; the default disables it (ARRDEP-071). |
| `transitclock.arrivalsDepartures.allowableDifferenceBetweenAvlTimeSecs` | integer, default 86400, seconds | A record whose time differs from its AVL time by this much or more is not stored (ARRDEP-097). |
| `transitclock.core.allowableEarlyDepartureTimeForLoggingEvent` | integer, default 60, seconds | Departure from stop path 0 earlier than this raises `Left terminal early` (ARRDEP-110). |
| `transitclock.core.allowableLateDepartureTimeForLoggingEvent` | integer, default 240, seconds | Departure from stop path 0 later than this raises `Left terminal late` (ARRDEP-110). |
| `transitclock.core.allowableEarlySeconds` | integer, default 900, seconds | Used in the no-schedule end-of-block test (ARRDEP-015). Its main use is in `06-matching.md`. |
| `transitclock.core.allowableLateSeconds` | integer, default 5400, seconds | Used in the no-schedule end-of-block test (ARRDEP-015). Its main use is in `06-matching.md`. |
| `transitclock.core.cache.dwellTimeModelCache` | string, default null | When set, a dwell-time model cache exists and receives every created record (ARRDEP-092). Defined in `08-prediction-generation.md`. |
| `transitclock.holding.controlStops` | list of strings, default null (unset) | Control stops, each `stopId` or `stopId:stopPathIndex` (ARRDEP-152). Items are separated by `;` when given as a system property. |
| `transitclock.holding.plannedHeadwayMsec` | integer, default 540000, milliseconds | Planned headway for the planned-headway formula (ARRDEP-162). |
| `transitclock.holding.maxPredictionsForHoldingTimeCalculation` | integer, default 3 | Number of following vehicles' predictions considered by the look-ahead formula (ARRDEP-161). |
| `transitclock.holding.usearrivalevents` | boolean, default true | Default generator: produce holding times from arrival events (ARRDEP-165). |
| `transitclock.holding.usearrivalpredictions` | boolean, default true | Default generator: produce holding times from arrival predictions (ARRDEP-170). |
| `transitclock.holding.regenerateondeparture` | boolean, default false | Default generator: recompute the holding times of vehicles still at a control stop when another leaves (ARRDEP-166). |
| `transitclock.holding.storeHoldingTimes` | boolean, default true | Queue produced holding times for database storage (ARRDEP-156). |
| `transitclock.core.generateHoldingTimeWhenPredictionWithin` | long, default 0, milliseconds | Window before a predicted time, still in the future, in which prediction generation asks for a holding time (ARRDEP-180). Defined in `08-prediction-generation.md`. |
| `useHoldingTimeInPrediction` | boolean, default false | Add the hold duration to downstream predictions (ARRDEP-180). The property name has no prefix. Defined in `08-prediction-generation.md`. |

`transitclock.holding.storeHoldingTimes`, `transitclock.holding.plannedHeadwayMsec`
and `transitclock.holding.controlStops` are each registered twice in the Java
code, once by each holding-time generator, with identical defaults; they are
single parameters.

The 20-minute window of ARRDEP-070, the 15-second divisor and the minimum of 4
in ARRDEP-023, the 5 ms threshold in ARRDEP-060, the 20-minute and
index-5 limits in ARRDEP-126, the limit of 5 predictions in ARRDEP-165 and the
one-hour lifetime in ARRDEP-154 are constants in the code (the last one in
the bundled `ehcache.xml`), not parameters.

## 5. Porting notes

- **Strategy selection.** The three factories instantiate a class by name
  through reflection. In Go, register named implementations in a map and
  select by the configured string; accept the Java class names as aliases so
  existing configuration files keep working.
- **Integer and floating-point arithmetic.** All times are 64-bit signed
  integers of milliseconds. `ETT` results are 32-bit integers in Java; nothing
  in this section depends on overflow. `speedRatio`, `ratio` and the running
  sum `t` in ARRDEP-060 are IEEE-754 doubles; compute them in `float64` in the
  same order of operations so that rounding agrees. `round` is
  `floor(x + 0.5)` (see the note under ARRDEP-042). The look-ahead formula
  uses integer division truncating toward zero, which is what Go's `/` does
  for integers.
- **Vehicle state.** The generator reads and writes per-vehicle state:
  the match history, the AVL history, `lastArrivalTime`, the deferred arrival,
  the trip counter, the trip start-time map, the current headway and the
  current holding time. In Java, processing of one vehicle's AVL reports is
  serialised (see `05-avl-ingestion.md`), but the headway statistics and the
  default holding-time generator read *other* vehicles' states and the shared
  caches without locking. In Go, guard each vehicle state with a mutex and
  publish an immutable snapshot of the fields other vehicles need (for example
  through an `atomic.Pointer`) at the end of each report. Read the other
  vehicles from their snapshots. Never lock another vehicle's mutex while
  holding one: two workers doing that to each other deadlock.
- **Caches first, database second.** Keep the split between the creation step
  and the store step (ARRDEP-090, ARRDEP-096). Collapsing them changes which
  records the history caches see.
- **Swallowed errors.** Java catches and prints exceptions around the
  historical-average caches, the holding-time hook and both optional headway
  generators. In Go, return errors from those calls and log them at the call
  site; do not let them abort the processing of the AVL report.
- **The store step reads global state.** `storeInDbAndLog()` looks the vehicle
  state up again by vehicle ID in a global registry. Pass the vehicle state in
  explicitly.
- **Legacy generator.** `ArrDepGeneratorMissionBayImpl` overrides the two
  creation functions. If any such extension is wanted in Go, expose
  "record created" as a hook rather than through inheritance.

## 6. Acceptance tests

### Fixture LINE-5 (synthetic)

Used by the derived tests of arrival/departure generation.

- One schedule-based block `B1` with a single trip `TR1` (trip index 0).
- Five stop paths, index 0 to 4, ending at stops `S0` to `S4`. Each stop path
  is one straight segment 1000 m long.
- Each stop path has one travel-time segment of 100 000 ms (so the path travel
  time is 100 000 ms) and a stop time of 10 000 ms.
- No stop path is a layover stop or a wait stop. (Real imported data marks
  stop path 0 as both; this fixture does not, to keep the arithmetic free of
  schedule times.)
- `transitclock.core.beforeStopDistance = 50.0`,
  `transitclock.core.afterStopDistance = 50.0`; all other parameters at their
  defaults unless a test says otherwise.
- A position is written `(i, d)`: stop path index `i`, `d` metres from the
  start of that stop path. Every match has `distanceToSegment = 0`.
- `P` is the time of the AVL report received immediately before the one being
  processed (Concepts, "T and P"). In these tests every report is processed
  and matched unless a test says otherwise, so "the old match is at X with
  `P = …`" means that the report before the current one had that time and
  produced that match.
- `T0 = 1466438400000` (2016-06-20T16:00:00Z). Times are written `T0+n`,
  meaning epoch millisecond `T0 + n`.
- Unless stated, the vehicle `V1` starts with `lastArrivalTime = 0`, no
  deferred arrival, and trip counter 0.

With this fixture `ETT` between two positions on the same stop path `i` is
`100 000 × (d2 − d1) / 1000`; from `(i, d1)` to `(j, d2)` with `j > i` it is
`100 000 × (1000 − d1)/1000 + 10 000 + 110 000 × (j − i − 1) + 100 000 × d2/1000`.
The distances used below (0, 31.25, 500, 968.75, 1000) give exact results.

### Fixture WMATA-5A (recorded)

Used by AT-ARRDEP-072, AT-ARRDEP-073 and AT-ARRDEP-075, whose expected values
were printed by the Java system and are checked in as
`golden/wmata-5a-golden.txt`. How the recording was made, the harness
configuration, the order of the recorded sequences and the full state after
every report are in `15-end-to-end-acceptance.md`, subsection 6.19. The tests
here single out the records that pin a rule of this section and show the
arithmetic.

- Block `SE-08`, schedule-based, two trips. All recorded matches are on the
  trip at trip index 1 (`868588900`), scheduled from 42 900 s (11:55:00 local,
  epoch 1 466 438 100 000) to 45 780 s (12:43:00, epoch 1 466 440 980 000).
- Its stop paths (from the `CONFIG` part of the recording):

  | Stop path | Ends at stop | Length (m) | Layover | Wait stop | Travel-time segments | Path travel time (ms) | Stop time (ms) | Scheduled time (epoch ms) |
  |---|---|---|---|---|---|---|---|---|
  | 0 | 14253 | 0.000 | yes | yes | 1 × 0 | 0 | 0 | departure 1 466 438 100 000 |
  | 1 | 13056 | 5 554.174 | no | no | 28 × 16 785 | 469 980 | 10 000 | departure 1 466 438 580 000 |
  | 2 | 14078 | 27 624.497 | no | no | 139 × 11 561 | 1 606 979 | 10 000 | departure 1 466 440 197 000 |
  | 3 | 15241 | 4 391.075 | no | no | 22 × 34 681 | 762 982 | 10 000 | departure 1 466 440 970 000 |
  | 4 | 17201 | 151.304 | no | no | 1 × 10 000 | 10 000 | 0 | arrival 1 466 440 980 000 |

- Every report carries assignment ID `SE-08` with type `BLOCK_ID` (except those
  of `golden-F`: `868588900` with type `TRIP_ID`), no speed and no heading. Each sequence (`golden-A`, `golden-B`, …) is a different
  vehicle. A step is written `golden-D.3`: the third report of sequence
  `golden-D`.
- A report "at stop X" is located exactly at the last vertex of the
  stop path that ends at X (for stop 14253 not its `stops.txt` position) and is
  matched at the exact end of the stop path that ends at X. For such a match
  `ETT` to the end of its own stop path is 0 on stop paths 0, 1 and 4 and −1
  on stop paths 2 and 3 (Concepts, "`ETT` can be 0 or −1").
- Defaults apply for every parameter of this section, in particular
  `transitclock.core.allowableLateDepartureTimeForLoggingEvent = 240` and
  `transitclock.core.allowableEarlyDepartureTimeForLoggingEvent = 60`.

#### AT-ARRDEP-001 — Unpredictable vehicle: the generator does nothing

- Covers: ARRDEP-022
- Source: existing test `transitclock/src/test/java/org/transitclock/core/ArrivalDepartureGeneratorDefaultImplTest.java` `generate_unpredictableVehicleIsANoOp()`, `generate_doesNotTouchTrivialCollaboratorsWhenUnpredictable()`, `implementsArrivalDepartureGenerator()`

Given a vehicle state that reports it is not predictable
And the default arrival/departure generator, used through the generator interface
When the generator is run for that vehicle state
Then the predictable flag is read exactly once
And the vehicle state's new match is never read
And no arrival or departure is created.

#### AT-ARRDEP-002 — Predictable vehicle without a match: the generator does nothing

- Covers: ARRDEP-022
- Source: existing test `transitclock/src/test/java/org/transitclock/core/ArrivalDepartureGeneratorDefaultImplTest.java` `generate_nullMatchIsANoOp()`

Given a vehicle state that reports it is predictable and has no new match
When the default arrival/departure generator is run for that vehicle state
Then the new match is read
And the old match is never read
And no arrival or departure is created.

#### AT-ARRDEP-003 — Order and conditions of the post-match sequence

- Covers: ARRDEP-001, ARRDEP-002, ARRDEP-003, ARRDEP-004, ARRDEP-008
- Source: derived from `core/MatchProcessor.java` `generateResultsOfMatch()`

Given recording stand-ins for the prediction generator, the headway generator, the match recorder and the arrival/departure generator
When the post-match sequence is run for each row
Then the stand-ins are called in exactly the order shown.

| Vehicle predictable | AVL report has a lead vehicle ID | `onlyNeedArrivalDepartures` | Calls, in order |
|---|---|---|---|
| no | no | false | none |
| yes | yes | false | none |
| yes | no | false | predictions, headway, match record, arrivals/departures |
| yes | no | true | arrivals/departures |

#### AT-ARRDEP-004 — Which predictions are stored

- Covers: ARRDEP-005
- Source: derived from `core/MatchProcessor.java` `processPredictions()`: a prediction is stored when `predictionTime − avlTime < maxPredictionTimeForDbSecs × 1000`

Given a prediction generator that returns three predictions for an AVL report at `T0`, with prediction times `T0+60000`, `T0+1799999` and `T0+1800000`
When the post-match sequence runs with each value of `transitclock.core.maxPredictionTimeForDbSecs`
Then the predictions queued for the database are as shown
And in every row all three predictions become the vehicle's current predictions and replace its previous ones in the prediction cache.

| `maxPredictionTimeForDbSecs` | Queued for the database |
|---|---|
| 1800 | `T0+60000`, `T0+1799999` (1 800 000 is not less than 1 800 000) |
| 60 | none (60 000 is not less than 60 000) |
| 61 | `T0+60000` |
| 0 | none |

#### AT-ARRDEP-005 — A match is stored only when the vehicle is not at a stop

- Covers: ARRDEP-007, ARRDEP-010
- Source: derived from `core/MatchProcessor.java` `processSpatialMatch()`
- Fixture: LINE-5

Given the vehicle's new match is at position `(2, 500)` (not at a stop)
When the post-match sequence runs
Then one match record is written to the match log and queued for the database.

Given instead the new match is at `(2, 968.75)` (31.25 m before `S2`)
When the post-match sequence runs
Then one match record is written to the match log and none is queued for the database.

#### AT-ARRDEP-006 — At-stop zones

- Covers: ARRDEP-010
- Source: derived from `core/SpatialMatch.java` `atStop()`: at the stop ahead when `remaining < 50`; at the stop behind when `distance along < 50` and a previous stop path exists
- Fixture: LINE-5, plus a variant in which stop path 3 is a layover stop

| Position | Remaining in path (m) | At-stop info |
|---|---|---|
| `(2, 949)` | 51 | none |
| `(2, 950)` | 50 | none (50 is not less than 50) |
| `(2, 950.5)` | 49.5 | stop path 2 |
| `(2, 1000)` | 0 | stop path 2 |
| `(2, 49.5)` | 950.5 | stop path 1 |
| `(2, 50)` | 950 | none (50 is not less than 50) |
| `(0, 10)` | 990 | none (no stop path before the start of the block) |
| `(3, 10)`, variant with stop path 3 a layover stop | 990 | stop path 3 (rule 1 wins over rule 2) |
| `(3, 500)`, same variant | 500 | stop path 3 |

#### AT-ARRDEP-007 — At-stop info value semantics

- Covers: ARRDEP-012, ARRDEP-013
- Source: existing test `transitclock/src/test/java/org/transitclock/core/VehicleAtStopInfoTest.java`, all eight methods (named per row)

All rows use no block (a null block reference). "Position" means a plain
block position with the four indices `(trip, stopPath, segment)`.

| Test method | Given | Then |
|---|---|---|
| `blockConstructorForcesSegmentIndexToZero` | at-stop info built from trip index 2, stop path index 5 | trip index 2, stop path index 5, segment index 0, block absent |
| `indicesConstructorCopiesFieldsAndForcesSegmentIndexToZero` | at-stop info built from position (2, 5, segment 7) | trip index 2, stop path index 5, segment index 0, block absent |
| `segmentIndexIgnoredInSource` | at-stop info built from position (0, 0, segment 999) | segment index 0 |
| `bothConstructorFormsProduceEquivalentInstances` | at-stop info from (3, 4) and at-stop info from position (3, 4, segment 0) | equal |
| `twoVehicleAtStopInfosWithSameFieldsAreEqual` | two at-stop infos, both (1, 2) | equal |
| `differentStopPathIndexMakesInstancesUnequal` | at-stop infos (1, 2) and (1, 3) | not equal |
| `differentTripIndexMakesInstancesUnequal` | at-stop infos (1, 2) and (5, 2) | not equal |
| `vehicleAtStopInfoNotEqualToPlainIndicesWithSameFields` | at-stop info (1, 2) and plain position (1, 2, segment 0) | not equal in either direction |

#### AT-ARRDEP-008 — Stop-change check

- Covers: ARRDEP-024
- Source: derived from `core/ArrivalDepartureGeneratorDefaultImpl.java` `shouldProcessArrivedOrDepartedStops()`
- Fixture: LINE-5

| Old match | New match | Old at-stop | New at-stop | Check |
|---|---|---|---|---|
| `(2, 100)` | `(2, 600)` | none | none | false (same stop path) |
| `(2, 600)` | `(3, 100)` | none | none | true (different stop path) |
| `(2, 600)` | `(2, 968.75)` | none | stop path 2 | true (exactly one at a stop) |
| `(2, 968.75)` | `(2, 990)` | stop path 2 | stop path 2 | false (same stop) |
| `(2, 968.75)` | `(3, 31.25)` | stop path 2 | stop path 2 | false (same stop, seen from both sides) |
| `(2, 968.75)` | `(3, 500)` | stop path 2 | none | true |
| `(1, 968.75)` | `(2, 968.75)` | stop path 1 | stop path 2 | true (different stops) |

#### AT-ARRDEP-009 — Too many stop paths between matches

- Covers: ARRDEP-024
- Source: derived from `core/SpatialMatch.java` `numberStopsBetweenMatches()` and the `>` comparison with `transitclock.arrivalsDepartures.maxStopsBetweenMatches = 12`

Given a schedule-based block whose trips 0 and 1 each have 20 stop paths, and neither match at a stop

| Old (trip, stop path) | New (trip, stop path) | `stopsBetween` | Result |
|---|---|---|---|
| (0, 3) | (0, 15) | 15 − 3 = 12 | allowed; check true |
| (0, 3) | (0, 16) | 16 − 3 = 13 | rejected; no records for this pair |
| (0, 18) | (1, 2) | 2 − 18 + 20 = 4 | allowed; check true |
| (0, 5) | (1, 0) | 0 − 5 + 20 = 15 | rejected; no records for this pair |

#### AT-ARRDEP-010 — The elapsed-time check as coded

- Covers: ARRDEP-023
- Source: derived from `core/ArrivalDepartureGeneratorDefaultImpl.java` `tooManyStopsTraversed()`: true when `n >= 4 and n > trunc((T − P)/15) × 1000`

| Stop paths stepped `n` | `T − P` (ms) | Right-hand side | Check |
|---|---|---|---|
| 3 | 0 | 0 | false (`n < 4`) |
| 4 | 14 | trunc(14/15) × 1000 = 0 | true |
| 4 | 15 | 1 × 1000 = 1000 | false |
| 12 | 30000 | 2000 × 1000 = 2 000 000 | false |
| 12 | 1000 | 66 × 1000 = 66 000 | false |

And when `P` is absent (the AVL history holds only the current report), the check is false whatever `n` is.

`P` is the time of the report at AVL history position 1. The row with `T − P = 0` is reachable in practice only when the current report was pushed onto the history twice (Concepts, "T and P").

#### AT-ARRDEP-011 — Layover match far from its segment suppresses generation

- Covers: ARRDEP-022
- Source: derived from `core/ArrivalDepartureGeneratorDefaultImpl.java` `generate()`: suppressed when a layover match has `distanceToSegment > transitclock.core.layoverDistance` (2000.0)
- Fixture: LINE-5 extended with a second trip (trip index 1) whose stop path 0 is a layover stop

Given the old match is at `(4, 500)` on trip 0 and the new match is on stop path 0 of trip 1 with the `distanceToSegment` shown

| New match `distanceToSegment` (m) | Result |
|---|---|
| 2000.0 | generation proceeds (2000 is not greater than 2000) |
| 2000.5 | nothing is generated |

And when the *old* match is the layover match with `distanceToSegment = 2000.5` and the new match is at `(1, 500)` on trip 1, nothing is generated.

#### AT-ARRDEP-012 — Stop ID and end of block of an at-stop info

- Covers: ARRDEP-014, ARRDEP-015
- Source: derived from `core/VehicleAtStopInfo.java` `getStopId()`, `atEndOfBlock()` (schedule-based branch: last trip of the block and last stop path of that trip)
- Fixture: LINE-5, and a two-trip variant in which block `B2` has trips with trip index 0 and 1, each with 5 stop paths

| Block | At-stop info (trip index, stop path index) | Stop ID | At the end of the block |
|---|---|---|---|
| `B1` (one trip) | (0, 2) | `S2` | no |
| `B1` | (0, 4) | `S4` | yes |
| `B2` (two trips) | (0, 4) | stop at the end of stop path 4 of trip 0 | no |
| `B2` | (1, 3) | stop at the end of stop path 3 of trip 1 | no |
| `B2` | (1, 4) | stop at the end of stop path 4 of trip 1 | yes |

#### AT-ARRDEP-020 — Departure from a stop, time taken from the new report

- Covers: ARRDEP-030, ARRDEP-031, ARRDEP-032, ARRDEP-050, ARRDEP-060
- Source: derived (arithmetic below)
- Fixture: LINE-5

Given the old match of `V1` is at `(1, 968.75)` with `P = T0+0` (at `S1`, 31.25 m before it)
And the new match is at `(2, 500)` with `T = T0+60000` (not at a stop)
When arrivals and departures are generated
Then exactly one record is created and stored: a departure from stop path 1 (`S1`) at `T0+10000` with AVL time `T0+60000`.

Arithmetic: `afterStop = (2, 0)`. `depNew = T − ETT((2,0),(2,500)) = 60000 − 50000 = 10000`. The old match is before the stop, so `depOld = P + ETT((1,968.75),(1,1000)) = 0 + 3125 = 3125`. `depOld` is not greater than `depNew`, so `dep = 10000`; it is less than `T`; there is no deferred arrival and `lastArrivalTime` is 0. `beginTime = 10000`, `endTime = T`. Intermediate stops: `cur` = stop path 2 (after `S1`), `end` = stop path 2, so none.

#### AT-ARRDEP-021 — Departure time taken from the old report when it is later

- Covers: ARRDEP-031
- Source: derived (arithmetic below)
- Fixture: LINE-5

Given the old match is at `(1, 968.75)` with `P = T0+0`
And the new match is at `(2, 500)` with `T = T0+20000`
When arrivals and departures are generated
Then one departure from stop path 1 is stored at `T0+3125`.

Arithmetic: `depNew = 20000 − 50000 = −30000`; `depOld = 3125 > depNew`, so `dep = 3125`, which is less than `T`.

#### AT-ARRDEP-022 — Departure is forced before the new AVL time

- Covers: ARRDEP-031
- Source: derived (arithmetic below)
- Fixture: LINE-5

Given the old match is at `(1, 968.75)` with `P = T0+0`
And the new match is at `(2, 500)` with `T = T0+2000`
When arrivals and departures are generated
Then one departure from stop path 1 is stored at `T0+1999`.

Arithmetic: `depNew = 2000 − 50000 = −48000`; `depOld = 3125`; `dep = 3125 >= T`, so `dep = T − 1 = 1999`.

#### AT-ARRDEP-023 — Departure is moved after the vehicle's last arrival

- Covers: ARRDEP-040, ARRDEP-093
- Source: derived (arithmetic below)
- Fixture: LINE-5

Given `V1` has `lastArrivalTime = T0+15000` and no deferred arrival
And the old match is at `(1, 968.75)` with `P = T0+0`
And the new match is at `(2, 500)` with `T = T0+60000`
When arrivals and departures are generated
Then one departure from stop path 1 is stored at `T0+15001`.

Arithmetic: as AT-ARRDEP-020 `dep = 10000`; `10000 <= 15000`, so `dep = 15000 + 1`.

#### AT-ARRDEP-024 — Arrival at a stop, stored immediately

- Covers: ARRDEP-030, ARRDEP-051, ARRDEP-052, ARRDEP-053, ARRDEP-093
- Source: derived (arithmetic below)
- Fixture: LINE-5

Given the old match is at `(2, 500)` with `P = T0+0` (not at a stop)
And the new match is at `(2, 968.75)` with `T = T0+60000` (at `S2`)
When arrivals and departures are generated
Then exactly one record is created and stored: an arrival at stop path 2 (`S2`) at `T0+50000`
And `V1`'s `lastArrivalTime` is `T0+50000`
And `V1` has no deferred arrival.

Arithmetic: `beginTime = P = 0`. `endAtStop = (2, 1000)`. `arrOld = 0 + ETT((2,500),(2,1000)) = 50000`. The new match is before `endAtStop`, so `arrNew = T + ETT((2,968.75),(2,1000)) = 60000 + 3125 = 63125`. `arrNew` is not less than `arrOld`, so `arr = 50000`; it is greater than `P`; it is not greater than `T`, so it is stored at once. Intermediate stops: `cur` = stop path 2 (the old match's), `end` = stop path 2 (the at-stop info), so none.

#### AT-ARRDEP-025 — Future-dated arrival is deferred, then stored unchanged at the departure

- Covers: ARRDEP-040, ARRDEP-051, ARRDEP-053, ARRDEP-092
- Source: derived (arithmetic below)
- Fixture: LINE-5

Given the old match is at `(2, 500)` with `P = T0+0`
And the new match is at `(2, 968.75)` with `T = T0+40000`
When arrivals and departures are generated
Then an arrival at stop path 2 at `T0+43125` is created and offered to the history caches
And it is not queued for the database
And it is `V1`'s deferred arrival
And `V1`'s `lastArrivalTime` is `T0+43125`.

When the next report, at `T = T0+100000`, is matched at `(3, 500)` (the report before it is the one at `T0+40000`, so now `P = T0+40000`)
And arrivals and departures are generated
Then the deferred arrival is stored with its time unchanged, `T0+43125`
And then a departure from stop path 2 is stored at `T0+50000`
And `V1` has no deferred arrival.

Arithmetic, first report: `arrOld = 50000`; `arrNew = 40000 + 3125 = 43125 < arrOld`, so `arr = 43125 > T`, and stop path 2 is not the last stop path (4), so it is deferred. Second report: `depNew = 100000 − ETT((3,0),(3,500)) = 50000`; `depOld = 40000 + 3125 = 43125`; `dep = 50000`. The deferred arrival `43125` is not `>= 50000`, so neither time changes.

#### AT-ARRDEP-026 — Deferred arrival and departure are recomputed when they would be out of order

- Covers: ARRDEP-040, ARRDEP-041
- Source: derived (arithmetic below)
- Fixture: LINE-5

Given `V1` has the deferred arrival of AT-ARRDEP-025: stop path 2, time `T0+43125`, created while processing the report at `T0+40000`
And the old match is at `(2, 968.75)` with `P = T0+40000`
And the new match is at `(3, 500)` with `T = T0+80000`
When arrivals and departures are generated
Then an arrival at stop path 2 is stored at `T0+42353` with AVL time `T0+40000`
And a departure from stop path 2 is stored at `T0+42354` with AVL time `T0+80000`
And the history caches still hold the arrival at `T0+43125` and are not given the arrival at `T0+42353`.

Arithmetic: `depNew = 80000 − 50000 = 30000`; `depOld = 43125 > depNew`, so `dep = 43125 < T`. Deferred arrival `A = 43125 >= dep`, so: `a = A − P = 3125`; `d = T − depNew = 50000`; `span = 40000`; `ratio = 40000 / 53125 = 0.752941…`; `newArrival = 40000 + round(0.752941… × 3125) = 40000 + round(2352.94…) = 42353`; `dep = 42354`.

#### AT-ARRDEP-027 — Arrival at the last stop of a trip is never deferred

- Covers: ARRDEP-053, ARRDEP-081
- Source: derived (arithmetic below)
- Fixture: LINE-5

Given the old match is at `(4, 500)` with `P = T0+0`
And the new match is at `(4, 968.75)` with `T = T0+40000` (at `S4`, the last stop of the trip)
When arrivals and departures are generated
Then an arrival at stop path 4 at `T0+43125` is stored immediately, although it is later than `T`
And `V1` has no deferred arrival.

Arithmetic: identical to the first report of AT-ARRDEP-025 on stop path 4; the stop path index equals `N − 1 = 4`.

#### AT-ARRDEP-028 — Arrival is forced after the previous AVL time

- Covers: ARRDEP-051
- Source: derived (arithmetic below)
- Fixture: LINE-5

Given the old match is at `(2, 500)` with `P = T0+0`
And the new match is at `(3, 31.25)` with `T = T0+3000` (at `S2`, 31.25 m past it)
When arrivals and departures are generated
Then exactly one record is stored: an arrival at stop path 2 at `T0+1`.

Arithmetic: `endAtStop = (2, 1000)`; `arrOld = 0 + 50000`. The new match is past `endAtStop`, so `arrNew = T − ETT((3,0),(3,31.25)) = 3000 − 3125 = −125 < arrOld`; `arr = −125 <= P`, so `arr = P + 1 = 1`; it is not greater than `T`. Intermediate stops: `cur` = stop path 2, `end` = stop path 2 (the at-stop info), so none.

#### AT-ARRDEP-029 — A deferred arrival is dropped when the vehicle loses its match

- Covers: ARRDEP-042, ARRDEP-092
- Source: derived from `core/VehicleState.java` `setMatch()` (a null match clears the deferred arrival)
- Fixture: LINE-5

Given `V1` holds the deferred arrival produced by the first report of AT-ARRDEP-025 (stop path 2, time `T0+43125`)
When `V1`'s match is set to "no match" (for example because the next AVL report cannot be matched and the vehicle is made unpredictable)
Then `V1` has no deferred arrival
And no arrival for stop path 2 has been queued for the database
And the history caches still hold the arrival at `T0+43125`.

When `V1` is later matched again and arrivals and departures are generated
Then the arrival at `T0+43125` is still not queued for the database.

#### AT-ARRDEP-030 — Stops passed between two matches

- Covers: ARRDEP-025, ARRDEP-060, ARRDEP-061, ARRDEP-064, ARRDEP-065
- Source: derived (arithmetic below)
- Fixture: LINE-5

Given the old match is at `(1, 500)` with `P = T0+0` (not at a stop)
And the new match is at `(3, 500)` with `T = T0+330002` (not at a stop)
When arrivals and departures are generated
Then exactly these four records are created and stored, in this order, each with AVL time `T0+330002`:

| Kind | Stop path | Time |
|---|---|---|
| arrival | 1 | `T0+75001` |
| departure | 1 | `T0+90001` |
| arrival | 2 | `T0+240001` |
| departure | 2 | `T0+255001` |

And exactly the same four records are produced when `S1` and `S2` are hidden stops, when they are not schedule-adherence stops, and when the schedule has no times for them (only the scheduled time on the records can differ, per ARRDEP-091). For stops without schedule times this is the required result; the Java system fails for such a stop once the trip has been read back from the database (ARRDEP-091 and the Quirk on untimed stops under MATCH-260).

Arithmetic: `beginTime = 0`, `endTime = 330002`; `b = 1`, `e = 330001`; `zeros = 0`; `total = ETT((1,500),(3,500)) = 50000 + 10000 + 110000 + 50000 = 220000`; `elapsed = 330001 − 1 − 0 = 330000`; `speedRatio = 1.5`. `cur` = stop path 1, `end` = stop path 3. `t = ETT((1,500),(1,1000)) = 50000` → arrival `1 + round(75000)`. `t = 60000` → departure `1 + 90000`. `t = 160000` → arrival `1 + 240000`. `t = 170000` → departure `1 + 255000`. Then `cur` = stop path 3, which is not earlier than `end`.

#### AT-ARRDEP-031 — Zero stop time still yields a departure 1 ms after the arrival

- Covers: ARRDEP-060, ARRDEP-061, ARRDEP-062
- Source: derived (arithmetic below)
- Fixture: LINE-5, except that the stop time of stop path 1 is 0 ms

Given the old match is at `(1, 500)` with `P = T0+0`
And the new match is at `(3, 500)` with `T = T0+315003`
When arrivals and departures are generated
Then exactly these four records are stored, in this order:

| Kind | Stop path | Time |
|---|---|---|
| arrival | 1 | `T0+75001` |
| departure | 1 | `T0+75002` |
| arrival | 2 | `T0+225002` |
| departure | 2 | `T0+240002` |

Arithmetic: `b = 1`, `e = 315002`; `zeros = 1` (the stop time of stop path 1); `total = 50000 + 0 + 110000 + 50000 = 210000`; `elapsed = 315002 − 1 − 1 = 315000`; `speedRatio = 1.5`. `t = 50000` → arrival `1 + 75000`. Stop time `0 × 1.5 < 1`, so the stop time becomes `1/1.5`; `t × 1.5 = 75001` → departure `1 + 75001`. Travel `100000` → `t × 1.5 = 225001` → arrival `1 + 225001`. Stop `10000` → `240001` → departure `1 + 240001`.

#### AT-ARRDEP-032 — Departure, deferred arrival and an intermediate stop from one pair of matches

- Covers: ARRDEP-022, ARRDEP-031, ARRDEP-051, ARRDEP-053, ARRDEP-060, ARRDEP-090
- Source: derived (arithmetic below)
- Fixture: LINE-5

Given the old match is at `(1, 968.75)` with `P = T0+0` (at `S1`)
And the new match is at `(3, 968.75)` with `T = T0+300000` (at `S3`)
When arrivals and departures are generated
Then these records are created in this order:

| Order | Kind | Stop path | Time | Disposition |
|---|---|---|---|---|
| 1 | departure | 1 | `T0+93125` | stored |
| 2 | arrival | 3 | `T0+303125` | offered to the history caches; deferred, not stored |
| 3 | arrival | 2 | `T0+201108` | stored |
| 4 | departure | 2 | `T0+210653` | stored |

Arithmetic. Departure: `depNew = 300000 − ETT((2,0),(3,968.75)) = 300000 − (100000 + 10000 + 96875) = 93125`; `depOld = 0 + 3125`; `dep = 93125`. Arrival: `arrOld = 93125 + ETT((1,968.75),(3,1000)) = 93125 + (3125 + 10000 + 110000 + 100000) = 316250`; `arrNew = 300000 + 3125 = 303125 < arrOld`; `arr = 303125 > T` and stop path 3 is not the last, so deferred. Intermediate: `b = 93126`, `e = 303124`, `zeros = 0`, `total = ETT((1,968.75),(3,968.75)) = 3125 + 10000 + 110000 + 96875 = 220000`, `elapsed = 209998`, `speedRatio = 209998/220000 = 0.954536…`. `cur` = stop path 2, `end` = stop path 3. `t = ETT((1,968.75),(2,1000)) = 3125 + 10000 + 100000 = 113125` → `round(113125 × 0.954536…) = round(107981.93) = 107982` → arrival `93126 + 107982`. `t = 123125` → `round(117527.29) = 117527` → departure `93126 + 117527`.

#### AT-ARRDEP-033 — Records across a trip boundary

- Covers: ARRDEP-080, ARRDEP-091
- Source: derived from `core/ArrivalDepartureGeneratorDefaultImpl.java` `handleIntermediateStops()` and `core/Indices.java` `incrementStopPath()`; the times are not computed, so this test states properties
- Fixture: LINE-5 extended with a second trip `TR2` (trip index 1) of the same shape, whose stop path 0 is 1000 m long, is neither a layover stop nor a wait stop, and ends at stop `S4` (the same stop as the end of `TR1`)

Given the old match is at `(4, 500)` on trip 0 and the new match is at `(1, 500)` on trip 1, neither at a stop, with `T − P = 400000`
When arrivals and departures are generated
Then exactly four records are stored, in this order: arrival at (trip 0, stop path 4), departure from (trip 0, stop path 4), arrival at (trip 1, stop path 0), departure from (trip 1, stop path 0)
And all four have stop ID `S4`; the first two have trip ID `TR1` and the last two `TR2`
And their times are strictly increasing and lie strictly between `P` and `T`
And, the trips being schedule-based with schedule times at every stop, only the first record (arrival at the last stop of `TR1`) and the fourth (departure from a non-last stop of `TR2`) carry a scheduled time.

#### AT-ARRDEP-034 — First match of an assignment generates nothing by default

- Covers: ARRDEP-022, ARRDEP-071
- Source: derived from `core/ArrivalDepartureGeneratorDefaultImpl.java` `estimateArrivalsDeparturesWithoutPreviousMatch()`: the condition `0 < stopPathIndex < 1` cannot hold
- Fixture: LINE-5

Given `transitclock.arrivalsDepartures.maxStopsWhenNoPreviousMatch = 1` (the default)
And `V1` has no old match
When arrivals and departures are generated for a new match at each of `(0, 500)`, `(1, 500)`, `(2, 500)` and `(4, 968.75)`
Then no record is created in any case.

#### AT-ARRDEP-035 — Back-fill on a first match when enabled

- Covers: ARRDEP-071, ARRDEP-072
- Source: derived (arithmetic below)
- Fixture: LINE-5

Given `transitclock.arrivalsDepartures.maxStopsWhenNoPreviousMatch = 3`
And `V1` has no old match and has not been assigned to `B1` before
And the new match is at `(2, 500)` with `T = T0+5000000`
When arrivals and departures are generated
Then the procedure of ARRDEP-072 yields these records in this order:

| Kind | Stop path | Time |
|---|---|---|
| departure | 0 | `T0+4730000` |
| arrival | 1 | `T0+4830000` |
| departure | 1 | `T0+4840000` |

And no record is created for stop path 2 (the vehicle is not at `S2`).

Arithmetic: `ETT((0,0),(2,500)) = 100000 + 10000 + 110000 + 50000 = 270000`; `dep = 5000000 − 270000`. `arr = dep + pathTravelTime(1) = +100000`. `dep = arr + stopTime(1) = +10000`.

Java behavior to be aware of (quirk under ARRDEP-072): the departure for stop path 0 is stored; the arrival for stop path 1 is queued and logged and the processing of the AVL report then aborts with an error, so the departure for stop path 1 is never created. A reimplementation that follows the recommendation there produces all three records.

With the same configuration, a new match at `(3, 500)` (stop path index 3 is not less than 3) or on trip index 1 produces no record.

#### AT-ARRDEP-036 — No back-fill when re-assigned to the same block within 20 minutes

- Covers: ARRDEP-070
- Source: derived from `core/VehicleState.java` `vehicleNewlyAssignedToSameBlock()`: suppressed when `T < unassignedTime + 20 × 60000`
- Fixture: LINE-5

Given `transitclock.arrivalsDepartures.maxStopsWhenNoPreviousMatch = 3`
And `V1` was unassigned from block `B1` by the AVL report at `T0+0`
And `V1` is assigned to `B1` again, has no old match, and its new match is at `(2, 500)`

| `T` | Result |
|---|---|
| `T0+1199999` | no record is created |
| `T0+1200000` | back-fill runs as in AT-ARRDEP-035 (1 200 000 is not less than 1 200 000) |

#### AT-ARRDEP-037 — Records far from their AVL time are not stored

- Covers: ARRDEP-096, ARRDEP-097
- Source: derived from `core/ArrivalDepartureGeneratorDefaultImpl.java` `timeReasonable()`: stored when `|avlTime − time| < 86400 × 1000`

Given the default `transitclock.arrivalsDepartures.allowableDifferenceBetweenAvlTimeSecs = 86400`
And a record whose AVL time is `T0`

| Record time | Stored |
|---|---|
| `T0+86399999` | yes |
| `T0+86400000` | no |
| `T0−86399999` | yes |
| `T0−86400000` | no |

And a record that is not stored does not change the trip counter and is not handed to prediction-accuracy bookkeeping, but it has already been offered to the history caches.

#### AT-ARRDEP-038 — Last-stop records of a no-schedule trip are not stored

- Covers: ARRDEP-082, ARRDEP-092, ARRDEP-096
- Source: derived from `core/ArrivalDepartureGeneratorDefaultImpl.java` `storeInDbAndLog()`

Given a no-schedule block whose trip has 5 stop paths (index 0 to 4)
When an arrival and a departure are created for stop path 4 and passed to the store step
Then neither is queued for the database, written to the arrivals/departures log, counted by the trip counter, or handed to prediction-accuracy bookkeeping
And both have been offered to the history caches.

When an arrival and a departure are created for stop path 3 of the same trip and passed to the store step
Then both are queued for the database.

#### AT-ARRDEP-039 — Which records carry a scheduled time

- Covers: ARRDEP-091
- Source: derived from `db/structs/ArrivalDeparture.java` constructor

Given a trip with 5 stop paths

| Trip | Record | Stop path | Schedule has | Scheduled time on the record |
|---|---|---|---|---|
| schedule-based | arrival | 4 (last) | arrival time | that arrival time |
| schedule-based | arrival | 4 (last) | no arrival time | null |
| schedule-based | departure | 4 (last) | arrival and departure time | null |
| schedule-based | departure | 2 | departure time | that departure time |
| schedule-based | departure | 2 | no departure time | null |
| schedule-based | arrival | 2 | arrival and departure time | null |
| schedule-based | arrival | 0 | arrival and departure time | null |
| no-schedule | any | any | — | null |

And for a record with scheduled time 2016-06-20T12:00:00-04:00 and time 2016-06-20T11:58:30-04:00 the schedule adherence is `+90000` ms (early); with time 2016-06-20T12:03:00-04:00 it is `−180000` ms (late).

#### AT-ARRDEP-040 — Trip counter

- Covers: ARRDEP-094, ARRDEP-098
- Source: derived from `core/VehicleState.java` `incrementTripCounter(ArrivalDeparture)`

Each row is applied to a vehicle whose trip counter is 5.

| Stored record | Old match stop path index | Counter afterwards |
|---|---|---|
| arrival, stop path 0 | any | 6 |
| departure, stop path 0 | any | 5 |
| arrival, stop path 3 | 2 | 5 |
| arrival, stop path 3 | 3 | 5 |
| arrival, stop path 1 | 20 | 6 |
| departure, stop path 1 | 20 | 6 |

And a record created while the trip counter is 6, when the vehicle's trip start-time map has an entry `6 → T0+120000`, has frequency start time `T0+120000`; when the map has no entry for 6 it has a null frequency start time. (With the default trip-history class the Java system fails on a record that has a frequency start time, Quirk under ARRDEP-094; the record described is the required result, and is what Java produces with the scheduled trip-history class.)

#### AT-ARRDEP-041 — Terminal departure events

- Covers: ARRDEP-110, ARRDEP-111
- Source: derived from `core/ArrivalDepartureGeneratorDefaultImpl.java` `logEventIfVehicleDepartedEarlyOrLate()`: early when `scheduled − time > 60 × 1000`, late when `time − scheduled > 240 × 1000`

Given the defaults `transitclock.core.allowableEarlyDepartureTimeForLoggingEvent = 60` and `transitclock.core.allowableLateDepartureTimeForLoggingEvent = 240`
And a departure produced by ARRDEP-032 with scheduled time 2016-06-20T12:00:00.000-04:00 unless stated

| Stop path index | Departure time (‑04:00) | Vehicle event |
|---|---|---|
| 0 | 11:58:59.999 | `Left terminal early` |
| 0 | 11:59:00.000 | none (60 000 is not greater than 60 000) |
| 0 | 12:00:00.000 | none |
| 0 | 12:04:00.000 | none (240 000 is not greater than 240 000) |
| 0 | 12:04:00.001 | `Left terminal late` |
| 1 | 11:50:00.000 | none (not stop path 0) |
| 0, record has no scheduled time | 11:50:00.000 | none |

And a departure from stop path 0 created as an intermediate stop (ARRDEP-060) or by back-fill (ARRDEP-072) at 11:50:00.000 raises no event.
And each event raised has `predictable = true`, `becameUnpredictable = false`, a null supervisor, the AVL time and location of the report being processed, and the trip ID and stop ID of the vehicle's new match.

#### AT-ARRDEP-042 — Order of the cache update and its error handling

- Covers: ARRDEP-090, ARRDEP-092, ARRDEP-096
- Source: derived from `core/ArrivalDepartureGeneratorDefaultImpl.java` `updateCache()`, `storeInDbAndLog()`

Given recording stand-ins for the five history caches, a holding-time generator, the database writer and prediction-accuracy bookkeeping
When one arrival is created and stored
Then the calls occur in this order: trip history cache, stop arrival/departure cache, dwell-time model cache, schedule-based historical average cache, frequency-based historical average cache, holding-time generator "produce for record", holding-time generator "handle departure", database writer, prediction-accuracy bookkeeping.

Given instead no dwell-time model cache and no holding-time generator are configured
Then the same order holds with those three calls omitted.

Given the schedule-based historical average cache stand-in raises an error
Then every later call in the list still occurs.

Given instead the holding-time generator stand-in raises an error from "produce for record"
Then "handle departure" is not called for that record (the two share one error guard)
And the record is still created, and the database writer and prediction-accuracy bookkeeping calls still occur.

Given instead the holding-time generator returns nothing from "produce for record", without an error
Then the holding-time cache and the vehicle state's holding time are not changed, and "handle departure" is called.

#### AT-ARRDEP-043 — Nothing is synthesised when an assignment ends before the last stop

- Covers: ARRDEP-081, ARRDEP-083
- Source: derived from `core/ArrivalDepartureGeneratorDefaultImpl.java` `generate()` (records are produced only from a pair of matches or the back-fill) and `core/AvlProcessor.java` `handlePossibleEndOfBlock()`
- Fixture: LINE-5

Given `V1`'s last matched report on block `B1` is at `(4, 500)` (not at a stop)
When no further AVL report is matched to the block and the assignment is ended (for example by a time-out)
Then no arrival for stop path 4 is ever created.

Given instead `V1`'s next report matches at `(4, 968.75)`
Then an arrival for stop path 4 is stored (AT-ARRDEP-027), the assignment ends because the match is at the end of the block, and no departure from stop path 4 is ever created.

#### AT-ARRDEP-050 — Default configuration produces no headway

- Covers: ARRDEP-006, ARRDEP-120
- Source: derived from `core/HeadwayGeneratorDefaultImpl.java` `generate()` (always returns null) and `core/MatchProcessor.java` `processHeadways()`

Given `transitclock.core.headwayGeneratorClass` is not set
And vehicle `V1`'s state holds a current headway `H0`
When the post-match sequence runs for `V1`
Then no headway is queued for the database
And `V1`'s current headway is still `H0`.

#### AT-ARRDEP-051 — Optional headway generators return nothing on an internal error

- Covers: ARRDEP-121
- Source: existing tests `transitclock/src/test/java/org/transitclock/core/headwaygenerator/LastArrivalsHeadwayGeneratorTest.java` `implementsHeadwayGenerator()`, `generate_swallowsExceptionAndReturnsNull()`; `transitclock/src/test/java/org/transitclock/core/headwaygenerator/LastDepartureHeadwayGeneratorTest.java` `implementsHeadwayGenerator()`, `generate_swallowsExceptionAndReturnsNull()`

Given the arrival-based headway generator, used through the headway generator interface
And a vehicle state stand-in whose every accessor returns nothing (no match, no trip, no vehicle ID)
When a headway is requested for it
Then nothing is returned and no error escapes.

And the same holds for the departure-based headway generator.

#### AT-ARRDEP-052 — Headway statistics formulas

- Covers: ARRDEP-124
- Source: existing tests `transitclock/src/test/java/org/transitclock/core/headwaygenerator/LastArrivalsHeadwayGeneratorTest.java` `average_variance_cov_matchHandComputedValues()`; `transitclock/src/test/java/org/transitclock/core/headwaygenerator/LastDepartureHeadwayGeneratorTest.java` `average_isArithmeticMeanOfHeadways()`, `variance_isMeanSquaredDeviation()`, `coefficientOfVariance_isVarianceOverSquaredMean()`

Results are compared with a tolerance of 1e-9.

| Generator | Headway values | Mean | Variance | "Coefficient of variation" |
|---|---|---|---|---|
| arrival-based | 60, 120, 180 | 120 | 2400 | 2400 / (120 × 120) = 0.1666… |
| departure-based | 100, 200, 300 | 200 | 20000 / 3 = 6666.66… | (20000 / 3) / (200 × 200) = 0.1666… |

Arithmetic: for 60, 120, 180 the squared deviations are 3600, 0, 3600, sum 7200, divided by 3. For 100, 200, 300 they are 10000, 0, 10000, sum 20000, divided by 3.

#### AT-ARRDEP-053 — Reference stop of a headway

- Covers: ARRDEP-122
- Source: derived from `core/SpatialMatch.java` `getMatchAtPreviousStop()`, `getMatchBeforeStopIfAtStop()`, `atBeginningOfPathStop()`
- Fixture: LINE-5

| New match | At-stop info | Reference stop `S` |
|---|---|---|
| `(3, 500)` | none | `S2` |
| `(3, 31.25)` | stop path 2 (just past `S2`) | `S1` |
| `(2, 968.75)` | stop path 2 (just before `S2`) | `S1` |
| `(1, 500)` | none | `S0` |
| `(0, 500)` | none | none; both optional generators return nothing |

#### AT-ARRDEP-054 — Arrival-based headway

- Covers: ARRDEP-122, ARRDEP-123, ARRDEP-124, ARRDEP-125
- Source: derived (scan and arithmetic below)
- Fixture: LINE-5; every event below has direction ID `0`, as does trip `TR1`

Given `transitclock.core.headwayGeneratorClass = org.transitclock.core.headwaygenerator.LastArrivalsHeadwayGenerator`
And the stop arrival/departure cache holds these events for stop `S2` on the day of `T0`, newest first:

| Index | Time | Kind | Vehicle |
|---|---|---|---|
| 0 | `T0+630000` | departure | `V9` |
| 1 | `T0+600000` | arrival | `V9` |
| 2 | `T0+500000` | departure | `V1` |
| 3 | `T0+480000` | arrival | `V1` |
| 4 | `T0+70000` | departure | `V7` |
| 5 | `T0+60000` | arrival | `V7` |
| 6 | `T0−480000` | arrival | `V3` |

And the vehicle cache contains `V1` and `V7`; `V7`'s current headway has value 300000; `V1` has no current headway
And `V1`'s new match is at `(3, 500)` with AVL time `T0+540000`
When a headway is generated for `V1`
Then a headway is returned with `headway = 420000`, `creationTime = T0+540000`, `vehicleId = V1`, `otherVehicleId = V7`, `stopId = S2`, `tripId = TR1`, `firstDeparture = T0+480000`, `secondDeparture = T0+60000`
And its `average`, `variance`, `coefficientOfVariation` and `numVehicles` are all 0
And the post-match sequence then stores it as `V1`'s current headway and queues it for the database.

Scan: index 1 is an arrival of another vehicle but `own` is not yet set, so it is skipped; index 3 sets `own = 3`; index 5 sets `other = 5`. `headway = |480000 − 60000|`. Statistics: one of the two vehicles (`V1`) has no current headway when the generator runs, so the four fields stay 0.

Given instead `V1` already has a current headway of value 500000 when the generator runs
Then the returned headway has `average = 400000`, `variance = 10 000 000 000`, `coefficientOfVariation = 0.0625`, `numVehicles = 2`.

Arithmetic: the population is `V1`'s previous headway 500000 and `V7`'s 300000 (the new value 420000 is not included): mean 400000; variance `(100000² + 100000²) / 2 = 1e10`; `1e10 / 400000² = 1e10 / 1.6e11 = 0.0625`.

And when the same request is repeated with unchanged cache contents, an equal headway is returned again (the arrival-based generator does not suppress repeats).

#### AT-ARRDEP-055 — Departure-based headway, repeats and the staleness rule

- Covers: ARRDEP-122, ARRDEP-123, ARRDEP-124, ARRDEP-126
- Source: derived (scan and arithmetic below)
- Fixture: LINE-5 and the event table of AT-ARRDEP-054

Given `transitclock.core.headwayGeneratorClass = org.transitclock.core.headwaygenerator.LastDepartureHeadwayGenerator`
And the vehicle cache contains `V1` and `V7`; `V7`'s current headway has value 300000; `V1` has no current headway
And `V1`'s new match is at `(3, 500)` with AVL time `T0+540000`
When a headway is generated for `V1`
Then a headway is returned with `headway = 430000`, `creationTime = T0+540000`, `otherVehicleId = V7`, `stopId = S2`, `firstDeparture = T0+500000`, `secondDeparture = T0+70000`, `average = 365000`, `variance = 4 225 000 000`, `coefficientOfVariation = 4 225 000 000 / 365000²` (≈ 0.0317133), `numVehicles = 2`
And it is `V1`'s current headway before the generator returns.

Scan: index 2 sets `own = 2`; index 4 sets `other = 4`. `headway = |500000 − 70000|`. Staleness: `|540000 − 500000| = 40000`, not greater than 1 200 000, and `own = 2`, not greater than 5. Statistics: `V1` now holds 430000 and `V7` 300000: mean 365000; variance `(65000² + 65000²) / 2`.

When a headway is generated again for `V1` with AVL time `T0+570000` and unchanged cache contents
Then nothing is returned and `V1`'s current headway is unchanged (the new value equals the current one in all compared fields).

When a headway is generated for `V1` with AVL time `T0+1700000` and unchanged cache contents
Then nothing is returned and `V1`'s current headway is unchanged (`|1700000 − 500000| = 1 200 000` is not greater than 1 200 000).

When a headway is generated for `V1` with AVL time `T0+1700001`
Then nothing is returned and `V1` has no current headway.

Given instead `V7` has no current headway at the first request
Then the returned headway has `average = −1`, `variance = −1`, `coefficientOfVariation = −1` and `numVehicles = 1`.

#### AT-ARRDEP-056 — Departure-based headway rejected when the vehicle's own event is deep in the list

- Covers: ARRDEP-126
- Source: derived from `core/headwaygenerator/LastDepartureHeadwayGenerator.java` `generate()`: rejected when the index of the vehicle's own event is greater than 5
- Fixture: LINE-5

Given the departure-based generator
And the stop arrival/departure cache for `S2`, newest first, holds: index 0 to 5, six arrival events of vehicles `V2` to `V6` and `V8` at `T0+530000` down to `T0+505000`; index 6, a departure of `V1` at `T0+500000`; index 7, a departure of `V7` at `T0+70000`
And `V1` holds a current headway and its new match is at `(3, 500)` with AVL time `T0+540000`
When a headway is generated for `V1`
Then nothing is returned and `V1` has no current headway (`own = 6`).

Given instead index 0 is removed, so that `V1`'s departure is at index 5 and `V1` has no current headway
Then a headway of 430000 is returned.

#### AT-ARRDEP-057 — Predicted-headway value

- Covers: ARRDEP-127
- Source: derived from `core/HeadwayDetails.java` `getHeadway()`, `basedOnPrediction()`, `getOtherVehicleId()`

| Built from | Headway (ms) | Other vehicle | Based on a prediction |
|---|---|---|---|
| predicted arrival `T0+900000`; vehicle ahead `V7` arrived at `T0+400000` | 500000 | `V7` | no |
| predicted arrival `T0+900000`; vehicle ahead `V7` predicted at `T0+650000` | 250000 | `V7` | yes |

#### AT-ARRDEP-060 — Look-ahead formula

- Covers: ARRDEP-161
- Source: existing test `transitclock/src/test/java/org/transitclock/core/holdingmethod/HoldingTimeGeneratorDefaultImplTest.java` `calculateHoldingTime_threePredictionsPickWorstAverage()`, `calculateHoldingTime_clampsNegativeResultToZero()`, `calculateHoldingTime_respectsMaxPredictions()`, `calculateHoldingTime_singlePredictionMatchesHandCalc()`, `implementsHoldingTimeGenerator()`

| Test method | `N` | `arr` | `dep` | `max` | Per-follower values | Result |
|---|---|---|---|---|---|---|
| `…threePredictionsPickWorstAverage` | 11, 18, 28 | 5 | 0 | 3 | 11/2 = 5, 18/3 = 6, 28/4 = 7 | 7 − 5 = 2 |
| `…clampsNegativeResultToZero` | 10 | 10 | 0 | 1 | 10/2 = 5 | max(5 − 10, 0) = 0 |
| `…respectsMaxPredictions` | 11, 18, 28 | 5 | 0 | 1 | 11/2 = 5 | 5 − 5 = 0 |
| `…singlePredictionMatchesHandCalc` | 10, 14, 19 | 3 | 0 | 3 | 5, 14/3 = 4, 19/4 = 4 | 5 − 3 = 2 |

And the default holding-time generator can be used through the holding-time generator interface.

#### AT-ARRDEP-061 — Look-ahead formula, sample inputs from the Java source

- Covers: ARRDEP-161
- Source: derived; the inputs are those of `core/holdingmethod/HoldingTimeGeneratorDefaultImpl.java` `main()`, which prints results without asserting them; the results below are computed from ARRDEP-161 with `max = 3`

| `N` | `arr` | `dep` | Per-follower values | Result |
|---|---|---|---|---|
| 11, 18, 28 | 5 | 0 | 5, 6, 7 | 2 |
| 9, 21, 26 | 5 | 0 | 9/2 = 4, 7, 26/4 = 6 | 7 − 5 = 2 |
| 10 | 4 | 0 | 5 | 1 |
| 12, 18, 25 | 7 | 0 | 6, 6, 25/4 = 6 | max(6 − 7, 0) = 0 |
| 10, 14, 19 | 3 | 0 | 5, 4, 4 | 2 |
| 13, 20, 28 | 4 | 0 | 13/2 = 6, 20/3 = 6, 7 | 7 − 4 = 3 |

#### AT-ARRDEP-062 — Planned-headway formula

- Covers: ARRDEP-162
- Source: derived: `max(540000 − |arr − dep|, 0)` with the default `transitclock.holding.plannedHeadwayMsec = 540000`

| `arr` | `dep` | Result (ms) |
|---|---|---|
| `T0+600000` | `T0+400000` | 540000 − 200000 = 340000 |
| `T0+600000` | `T0+60000` | 540000 − 540000 = 0 |
| `T0+600000` | `T0+0` | max(540000 − 600000, 0) = 0 |
| `T0+600000` | `T0+700000` | 540000 − 100000 = 440000 (the absolute difference is used) |

#### AT-ARRDEP-063 — No holding-time generator by default

- Covers: ARRDEP-092, ARRDEP-150
- Source: derived from `core/holdingmethod/HoldingTimeGeneratorFactory.java` `getInstance()` and `core/ArrivalDepartureGeneratorDefaultImpl.java` `updateCache()`

Given `transitclock.core.holdingTimeGeneratorClass` is not set
And `transitclock.holding.controlStops = S2`
When an arrival of `V1` at `S2` is created
Then no holding time is produced, the holding-time cache is unchanged, `V1`'s current holding time is still absent, and no holding-time row is queued for the database.

And the same holds when the parameter is set to the empty string.

#### AT-ARRDEP-064 — Default generator, arrival event

- Covers: ARRDEP-153, ARRDEP-156, ARRDEP-160, ARRDEP-163, ARRDEP-165
- Source: derived (arithmetic per row)

Given `transitclock.core.holdingTimeGeneratorClass = org.transitclock.core.holdingmethod.HoldingTimeGeneratorDefaultImpl`, `transitclock.holding.controlStops = S2`, and the other holding parameters at their defaults
And an arrival event `e` of vehicle `V1` on route `R`, trip `TR1`, at stop `S2`, with time `T0+600000`
And, per row, the departures by other vehicles at `S2` in the stop arrival/departure cache, the first predictions per vehicle for route `R` at `S2` in the prediction cache, and the current holding times of other vehicles at `S2`
And the system time is `T0+570000`, so no prediction in the table has expired
When a holding time is produced for `e`
Then the record has `vehicleId = V1`, `stopId = S2`, `tripId = TR1`, `routeId = R`, `arrivalTime = T0+600000`, `arrivalPredictionUsed = false`, `arrivalUsed = true`, and the values in the row; and it is queued for the database.

| # | Departures at `S2` | Predictions (vehicle: time) | Held at `S2` | `holdingTime` | `hasD1` | `numberPredictionsUsed` |
|---|---|---|---|---|---|---|
| 1 | none | none | none | `T0+600000` | false | 0 |
| 2 | `V7` at `T0+400000` | none | none | `T0+940000` | true | 0 |
| 3 | `V7` at `T0+0` | none | none | `T0+600000` | true | 0 |
| 4 | `V6` at `T0+100000`, `V7` at `T0+400000` | `V1`: `T0+590000`, `V8`: `T0+900000`, `V9`: `T0+1500000` | none | `T0+766666` | true | 2 |
| 5 | `V7` at `T0+400000` | `V8`: `T0+900000` | none | `T0+940000` | true | 0 |
| 6 | `V7` at `T0+400000` | `V8`: `T0+580000`, `V1`: `T0+590000`, `V9`: `T0+1500000` | none | `T0+675000` | true | 3 |
| 7 | `V7` at `T0+400000` | none | `V5`: `holdingTime = T0+700000`, `arrivalPredictionUsed = false` | `T0+1040000` | true | 0 |
| 8 | `V7` at `T0+400000` | `V8`: `T0+900000`, `V9`: `T0+1500000` | `V5`: `holdingTime = T0+700000`, `arrivalPredictionUsed = false` | `T0+966666` | true | 2 |
| 9 | `V7` at `T0+400000` | none | `V5`: `holdingTime = T0+700000`, `arrivalPredictionUsed = true` | `T0+940000` | true | 0 |

The "Held at `S2`" state of rows 7 to 9 is set directly by the test: a running Java Core never gives a vehicle a holding time (Quirk under ARRDEP-154). The same holds for the holding times of other vehicles in AT-ARRDEP-066.

Arithmetic (offsets from `T0`):

1. No reference departure: hold 0.
2. Planned: `540000 − |600000 − 400000| = 340000`.
3. Planned: `max(540000 − 600000, 0) = 0`; a reference was found, so `hasD1` is true.
4. The latest departure of another vehicle is `V7`'s. The first sorted prediction is `V1`'s own and is removed; `N = {900000, 1500000}`. `(900000 − 400000)/2 = 250000`; `(1500000 − 400000)/3 = 366666`; `366666 − (600000 − 400000) = 166666`.
5. One prediction is not "more than one": planned, as row 2.
6. `V1`'s own prediction is second, so it is not removed: `N = {580000, 590000, 1500000}`. `180000/2 = 90000`; `190000/3 = 63333`; `1100000/4 = 275000`; `275000 − 200000 = 75000`.
7. A held vehicle takes precedence over the last departure. Planned with `dep = 700000`: `540000 − |600000 − 700000| = 440000`.
8. Look-ahead with `dep = timeToLeave(V5's holding time, 600000) = 700000`: `(900000 − 700000)/2 = 100000`; `(1500000 − 700000)/3 = 266666`; `266666 − (600000 − 700000) = 366666`.
9. A holding time derived from a prediction is ignored, so the last departure is used: as row 2.

And with the system time at `T0+600000` instead, row 6 gives `holdingTime = T0+940000`, `hasD1 = true` and `numberPredictionsUsed = 0`, because the predictions of `V8` and `V1` have expired and one is not "more than one".

#### AT-ARRDEP-065 — Default generator: when an arrival event produces nothing

- Covers: ARRDEP-160, ARRDEP-165
- Source: derived from `core/holdingmethod/HoldingTimeGeneratorDefaultImpl.java` `generateHoldingTime(VehicleState, IpcArrivalDeparture)`, `isControlStop()`

Given the default holding-time generator and the data of row 2 of AT-ARRDEP-064

| Variation | Result |
|---|---|
| the record is a departure from `S2` | nothing |
| the record is an arrival at `S3` | nothing |
| `transitclock.holding.controlStops` is unset | nothing |
| `transitclock.holding.usearrivalevents = false` | nothing |
| `transitclock.holding.controlStops = S2:7` and the arrival is on stop path index 2 | a record as in row 2 (the stop path index of the entry is ignored) |
| `transitclock.holding.storeHoldingTimes = false` | a record as in row 2, not queued for the database |

#### AT-ARRDEP-066 — Default generator, arrival prediction

- Covers: ARRDEP-153, ARRDEP-170, ARRDEP-171
- Source: derived (arithmetic per row)

Given the default holding-time generator with `transitclock.holding.controlStops = S2` and defaults otherwise
And an arrival prediction `p` for vehicle `V1`, route `R`, trip `TR1`, stop `S2`, with prediction time `T0+600000`
And, per row, the prediction cache content for route `R` and stop `S2` and the departures by other vehicles at `S2` in the stop arrival/departure cache
And the system time is `T0+570000`, so no prediction in the table has expired
And every prediction has `atEndOfTrip` false
When a holding time is produced for `p`
Then the record has `arrivalTime = T0+600000`, `arrivalPredictionUsed = true`, and the values in the row.

| # | Prediction cache (vehicle, trip, kind: time) | Departures at `S2` | `holdingTime` | `arrivalUsed` | `hasD1` | `numberPredictionsUsed` |
|---|---|---|---|---|---|---|
| 1 | `V1` `TR1` arrival: `T0+590000` | none | `T0+600000` | true | false | 0 |
| 2 | `V1` `TR1` arrival: `T0+590000`; `V8` `TR8` arrival: `T0+900000`; `V9` `TR9` arrival: `T0+1500000` | `V7` at `T0+400000` | `T0+766666` | false | true | 2 |
| 3 | `V1` `TR1` arrival: `T0+590000`; `V8` `TR8` arrival: `T0+900000` | `V7` at `T0+400000` | `T0+650000` | false | true | 1 |
| 4 | `V1` `TR1` arrival: `T0+590000`; `V8` `TR8` arrival: `T0+900000`; `V8` `TR8` departure: `T0+930000` | `V7` at `T0+400000` | `T0+650000` | false | true | 1 |
| 5 | `V1` `TR1` arrival: `T0+590000`; `V8` `TR8` departure: `T0+930000` | `V7` at `T0+400000` | `T0+1140000` | false | true | 0 |
| 6 | as row 5 | `V7` at `T0+950000` | `T0+1120000` | false | true | 0 |
| 7 | as row 5 | none | `T0+810000` | false | true | 0 |
| 8 | `V1` `TR1` arrival: `T0+590000` | `V7` at `T0+400000` | `T0+940000` | false | true | 0 |
| 9 | `V8` `TR8` departure: `T0+930000` (no arrival prediction for `TR1`) | none | `T0+600000` | true | false | 0 |

Arithmetic (offsets from `T0`):

1. No forward prediction, no last departure: hold 0, with `arrivalUsed = true` (ARRDEP-171).
2. `back = {900000, 1500000}`; look-ahead with `dep = 400000`: `250000`, `366666`; `366666 − 200000 = 166666`.
3. `back = {900000}`; a single follower is enough here: `500000/2 = 250000`; `250000 − 200000 = 50000`.
4. `fwd = 930000` (first departure prediction of another trip after `TR1`'s arrival prediction); `dep = min(400000, 930000) = 400000`; as row 3.
5. `fwd = 930000`, `L = 400000`, `back` empty: planned with `arr = min(L, F) = 400000` and `dep = 400000`: `540000 − 0 = 540000`; `600000 + 540000`.
6. `L = 950000`: planned with `arr = min(950000, 930000) = 930000`, `dep = 950000`: `540000 − 20000 = 520000`; `600000 + 520000`.
7. Only `fwd`: planned `540000 − |600000 − 930000| = 210000`.
8. Only the last departure: planned `540000 − 200000 = 340000`.
9. Without an arrival prediction for `p`'s trip and stop in the cache no forward prediction is found, so this is the "neither" case.

And with `transitclock.holding.usearrivalpredictions = false`, or when `p` is a departure prediction, or when `p`'s stop is not a control stop, nothing is produced.

#### AT-ARRDEP-067 — A departure from a control stop clears the vehicle's holding time

- Covers: ARRDEP-092, ARRDEP-155, ARRDEP-166, ARRDEP-181
- Source: derived from `core/holdingmethod/HoldingTimeGeneratorDefaultImpl.java` `handleDeparture()` and `core/ArrivalDepartureGeneratorDefaultImpl.java` `updateCache()`

Given the default holding-time generator with `transitclock.holding.controlStops = S2` and `transitclock.holding.regenerateondeparture = false`
And the creation of an arrival of `V1` at `S2` produced holding time `H` (row 2 of AT-ARRDEP-064)
Then `H` is `V1`'s current holding time and the holding-time cache returns `H` for stop `S2` and vehicle `V1`.

When a departure of `V1` from `S3` (not a control stop) is created
Then `V1`'s current holding time is still `H`.

When a departure of `V1` from `S2` is created
Then `V1` has no current holding time
And the holding-time cache still returns `H` for stop `S2` and vehicle `V1`.

Note: the cache contents and the vehicle's current holding time are the required results. In a running Java Core the holding-time cache cannot be created, so the step that would store `H` fails and the vehicle never receives a holding time (Quirk under ARRDEP-154).

#### AT-ARRDEP-068 — Simple generator

- Covers: ARRDEP-152, ARRDEP-175
- Source: derived from `core/holdingmethod/SimpleHoldingTimeGeneratorImpl.java` `generateHoldingTime()`, `isControlStop()`, `getLastVehicleDepartureTime()`

Given `transitclock.core.holdingTimeGeneratorClass = org.transitclock.core.holdingmethod.SimpleHoldingTimeGeneratorImpl`
And `transitclock.holding.controlStops = S2:2;S3` (two entries)
And the stop arrival/departure cache holds, for `S2`, a departure of `V1` itself at `T0+400000` and a departure of `V7` at `T0+100000`; and nothing for `S4`

| Record | Result |
|---|---|
| arrival of `V1` at `S2`, stop path index 2, time `T0+600000` | record with `holdingTime = T0+940000`, `arrivalUsed = true`, `arrivalPredictionUsed = false`, `hasD1 = true`, `numberPredictionsUsed = 0`; queued for the database |
| arrival of `V1` at `S2`, stop path index 5 | nothing (the stop path index does not match) |
| arrival of `V1` at `S3`, stop path index 3 | nothing (an entry without a stop path index never matches) |
| departure of `V1` from `S2`, stop path index 2 | nothing |

Arithmetic, first row: the latest departure at `S2` is `V1`'s own at `T0+400000` (the vehicle itself is not excluded); `540000 − |600000 − 400000| = 340000`.

Given instead `transitclock.holding.controlStops = S4:4`
When an arrival of `V1` at `S4`, stop path index 4, time `T0+600000` is created
Then a record with `holdingTime = T0+600000` and `hasD1 = false` is returned, put in the holding-time cache and set as `V1`'s current holding time
And it is not queued for the database.

And for any prediction the simple generator produces nothing; and a departure of `V1` from `S4` leaves `V1`'s current holding time in place.

Note: as in AT-ARRDEP-067, putting the record in the holding-time cache and on the vehicle state is the required result; a running Java Core fails at that step (Quirk under ARRDEP-154).

#### AT-ARRDEP-069 — Control stop entries

- Covers: ARRDEP-152
- Source: derived from `core/holdingmethod/ControlStop.java`

| Entry | Stop ID | Stop path index |
|---|---|---|
| `S2` | `S2` | none |
| `S2:7` | `S2` | `7` |
| `1001:12` | `1001` | `12` |

And the entries `S2` and `S2:7` are not equal to each other; two entries `S2:7` are equal.

#### AT-ARRDEP-070 — Holding-time cache key

- Covers: ARRDEP-154
- Source: derived from `core/dataCache/HoldingTimeCacheKey.java` `equals()`, `hashCode()`

| Key A (stop, vehicle, trip) | Key B (stop, vehicle, trip) | Equal |
|---|---|---|
| `S2`, `V1`, `TR1` | `S2`, `V1`, `TR1` | yes |
| `S2`, `V1`, `TR1` | `S2`, `V1`, `TR9` | yes (the trip is ignored) |
| `S2`, `V1`, `TR1` | `S2`, `V7`, `TR1` | no |
| `S2`, `V1`, `TR1` | `S3`, `V1`, `TR1` | no |

Given a holding time for stop `S2`, vehicle `V1`, trip `TR1` is put in the cache
When the cache is read for stop `S2`, vehicle `V1`, trip `TR9`
Then that holding time is returned.

When a second holding time for stop `S2`, vehicle `V1`, trip `TR9` is put
Then a read for stop `S2`, vehicle `V1` and either trip returns the second one.

Note: these are the required results, and what the Java cache and key classes give when used on their own. In a running Java Core the holding-time cache cannot be created (Quirk under ARRDEP-154).

#### AT-ARRDEP-071 — Time to leave

- Covers: ARRDEP-157
- Source: derived from `db/structs/HoldingTime.java` `getTimeToLeave()`, `leaveStop()`

Given a holding time with `holdingTime = T0+700000`

| `now` | Time to leave | May leave |
|---|---|---|
| `T0+600000` | `T0+700000` | no |
| `T0+700000` | `T0+700000` | no (not strictly before) |
| `T0+700001` | `T0+700001` | yes |

#### AT-ARRDEP-072 — `P` is the report received just before the current one, matched or not

- Covers: ARRDEP-030, ARRDEP-031, ARRDEP-032, ARRDEP-051
- Source: recorded (`golden/wmata-5a-golden.txt`, sequence `golden-D` steps 1–3 and sequence `golden-F` steps 1–2, and their `dbAD` rows); arithmetic shown
- Fixture: WMATA-5A

Given vehicle `golden-F`, matched at the terminal stop 14253 (stop path 0) by a report at 1 466 438 100 000
When its next report, at `T` = 1 466 438 580 000 and located at stop 13056, is matched at the end of stop path 1
Then `P` = 1 466 438 100 000
And a departure from stop 14253 (stop path 0) is stored with time **1 466 438 110 020**, scheduled time 1 466 438 100 000 and schedule adherence −10 020
And an arrival at stop 13056 (stop path 1) is stored with time 1 466 438 580 000 and no scheduled time.

Given vehicle `golden-D`, matched at the same terminal stop by a report at 1 466 438 100 000
And a second report at 1 466 438 340 000, about 10 km from the route, which produces no match and leaves the terminal match as the vehicle's current match
When its third report, at `T` = 1 466 438 580 000 and located at stop 13056, is matched at the end of stop path 1
Then `P` = 1 466 438 340 000, the time of the unmatched report
And a departure from stop 14253 (stop path 0) is stored with time **1 466 438 340 000**, scheduled time 1 466 438 100 000 and schedule adherence −240 000
And an arrival at stop 13056 (stop path 1) is stored with time 1 466 438 580 000
And no other arrival or departure is created for either vehicle.

Arithmetic (ARRDEP-031). In both cases the old match is the terminal match, `afterStop` is the start of stop path 1 and
`depNew = T − ETT(afterStop, newMatch) = 1 466 438 580 000 − 469 980 = 1 466 438 110 020` (`ETT` on one stop path from its start to its end: `469 980 − 469 980 + 469 980`).
`depOld = P + ETT(oldMatch, endAtStop) = P + 0`.

| | `P` | `depOld` | `depNew` | `dep` = the later of the two |
|---|---|---|---|---|
| `golden-F` | 1 466 438 100 000 | 1 466 438 100 000 | 1 466 438 110 020 | 1 466 438 110 020 |
| `golden-D` | 1 466 438 340 000 | 1 466 438 340 000 | 1 466 438 110 020 | 1 466 438 340 000 |

Neither `dep` is `>= T`, there is no deferred arrival and `lastArrivalTime` is 0, so ARRDEP-040 changes nothing. Arrival (ARRDEP-051): `arrNew = T + ETT(newMatch, endAtStop) = T + 0`; `arrOld = beginTime + 469 980`, which is 1 466 438 580 000 for `golden-F` and 1 466 438 809 980 for `golden-D`; `arr` is the earlier, 1 466 438 580 000 in both.

An implementation that takes `P` from the report that produced the old match (1 466 438 100 000) stores the `golden-D` departure at 1 466 438 110 020 and fails this test.

#### AT-ARRDEP-073 — An expected travel time of −1 at the exact end of a stop path reaches the stored times

- Covers: ARRDEP-031, ARRDEP-040, ARRDEP-051, ARRDEP-093
- Source: recorded (`golden/wmata-5a-golden.txt`, sequences `golden-A` steps 3–7 and `golden-B` steps 2–3, and their `dbAD` rows); arithmetic shown
- Fixture: WMATA-5A

Given vehicle `golden-B`, matched at the exact end of stop path 1 (stop 13056) by a report at 1 466 438 580 000, with an arrival at that stop already stored at 1 466 438 580 000 (so `lastArrivalTime` = 1 466 438 580 000)
When its next report, at `T` = 1 466 439 300 000 and located at stop 14078, is matched at the exact end of stop path 2
Then a departure from stop 13056 is stored with time 1 466 438 580 001
And an arrival at stop 14078 is stored with time **1 466 439 299 999**, which is `T − 1`.

Arithmetic. `P` = 1 466 438 580 000. Departure: `depNew = T − ETT((2, start), newMatch) = 1 466 439 300 000 − 1 606 978 = 1 466 437 693 022`; `depOld = P + ETT(oldMatch, end of stop path 1) = P + 0`; `dep = depOld = 1 466 438 580 000`; it is `<= lastArrivalTime`, so `dep = lastArrivalTime + 1`. Arrival: `arrOld = 1 466 438 580 001 + (0 + 10 000 + 1 606 978) = 1 466 440 196 979`; `arrNew = T + ETT(newMatch, end of stop path 2) = T + (0 − 1 606 979 + 1 606 978) = T − 1`; `arr = arrNew`.

Given vehicle `golden-A`, matched 251.288 m along stop path 1 (not at a stop) by a report at 1 466 438 340 000
When its next report, at `T` = 1 466 438 580 000 and located at stop 13056, is matched at the exact end of stop path 1
Then an arrival at stop 13056 is stored with time **1 466 438 580 000**, which is `T` itself: on stop path 1 `ETT(newMatch, end of stop path 1)` is 0, and `arrOld = 1 466 438 340 000 + 448 716` is later.

Given `golden-A` continues: a report at 1 466 439 300 000 matched 12 428.500 m along stop path 2 (not at a stop), then a report at 1 466 440 197 000 located at stop 14078 and matched at the exact end of stop path 2, then a report at `T` = 1 466 440 560 000 matched 2 195.454 m along stop path 3 (not at a stop)
Then the stored records include, in this order:

| Kind | Stop | Time | How |
|---|---|---|---|
| departure | 13056 | 1 466 438 580 001 | `depOld = P + 0 = 1 466 438 580 000` is later than `depNew = 1 466 438 577 007`; it is `<= lastArrivalTime`, so `lastArrivalTime + 1` |
| arrival | 14078 | 1 466 440 183 984 | `arrOld = 1 466 439 300 000 + 883 984` is earlier than `arrNew = 1 466 440 197 000 − 1` |
| departure | 14078 | **1 466 440 196 999** | `depOld = P + ETT(oldMatch, end of stop path 2) = 1 466 440 197 000 − 1` is later than `depNew = 1 466 440 178 524`; `lastArrivalTime` is 1 466 440 183 984, so no change |

The departure from 14078 is `P − 1`. It is not produced by step 4 of ARRDEP-031 (`T − 1` would be 1 466 440 559 999).

An implementation that clamps a negative `ETT` to 0 stores 1 466 439 300 000 and 1 466 440 197 000 where 1 466 439 299 999 and 1 466 440 196 999 were recorded.

#### AT-ARRDEP-074 — A departure from a wait stop is not held to the scheduled departure time

- Covers: ARRDEP-033, ARRDEP-031, ARRDEP-110
- Source: derived (arithmetic below)
- Fixture: LINE-5, except that stop path 0 is a wait stop (not a layover stop) whose scheduled departure time is the epoch time `T0+600000`

Given the old match is at `(0, 968.75)` with `P = T0+0` (at `S0`, 31.25 m before it), ten minutes before the scheduled departure
And the new match is at `(1, 500)` with `T = T0+60000` (not at a stop)
When arrivals and departures are generated
Then exactly one record is created and stored: a departure from stop path 0 (`S0`) at `T0+10000`, with scheduled time `T0+600000`
And its schedule adherence is `600000 − 10000 = +590000` (early), which is greater than 60 000, so a `Left terminal early` vehicle event is created.

Arithmetic: `afterStop = (1, 0)`. `depNew = T − ETT((1,0),(1,500)) = 60000 − 50000 = 10000`; stop path 1 is not a wait stop, so nothing is adjusted. `depOld = P + ETT((0,968.75),(0,1000)) = 0 + 3125`: both positions are on stop path 0 and on the same segment, so the wait-stop adjustment of `ETT` (step 4) does not apply although stop path 0 is a wait stop. `dep = 10000`. Nothing compares `dep` with `T0+600000`.

#### AT-ARRDEP-075 — Recorded departures from a terminal wait stop, and the late-departure event

- Covers: ARRDEP-033, ARRDEP-031, ARRDEP-091, ARRDEP-110, ARRDEP-111
- Source: recorded (`golden/wmata-5a-golden.txt`, `dbAD` and `event` rows of `golden-A`, `golden-B`, `golden-C`, `golden-D`, `golden-F`); arithmetic shown
- Fixture: WMATA-5A

Given a vehicle whose old match is at the terminal stop 14253 (stop path 0, a layover and wait stop with scheduled departure 1 466 438 100 000), and whose new match is on stop path 1
Then the departure from stop 14253 has scheduled time 1 466 438 100 000 and these recorded values:

| Step | `P` | `T` | New match | `depNew` | `depOld = P + 0` | Stored departure time | Schedule adherence | Vehicle event |
|---|---|---|---|---|---|---|---|---|
| `golden-A.3` | 1 466 438 100 000 | 1 466 438 340 000 | 251.288 m along stop path 1 | `T − 21 263` = 1 466 438 318 737 | 1 466 438 100 000 | 1 466 438 318 737 | −218 737 | none |
| `golden-B.2`, `golden-F.2` | 1 466 438 100 000 | 1 466 438 580 000 | end of stop path 1 | `T − 469 980` = 1 466 438 110 020 | 1 466 438 100 000 | 1 466 438 110 020 | −10 020 | none |
| `golden-D.3` | 1 466 438 340 000 | 1 466 438 580 000 | end of stop path 1 | 1 466 438 110 020 | 1 466 438 340 000 | 1 466 438 340 000 | −240 000 | none (240 000 is not greater than 240 000) |
| `golden-C.3` | 1 466 438 460 000 | 1 466 438 940 000 | end of stop path 1 | `T − 469 980` = 1 466 438 470 020 | 1 466 438 460 000 | 1 466 438 470 020 | −370 020 | `Left terminal late` |

And every one of these departures is later than the scheduled departure and is stored as computed: none is moved to the scheduled time
And the `Left terminal late` event of `golden-C` has event time 1 466 438 940 000, predictable = true, becameUnpredictable = false, trip `868588900`, block `SE-08` and stop **`13056`** (the stop of the new match, not the terminal)
And its description is `Vehicle golden-C left stop 14253 "DULLES AIRPORT MAIN TERMINAL + ARRIVALS/DOOR" for route "5A - DC-DULLES" -6.2 min (late). Scheduled departure time was ` followed by the scheduled time 1 466 438 100 000 formatted `HH:mm:ss z` (`11:55:00 EDT` in the agency zone; the recording host wrote `08:55:00 PDT`, see the Quirk under ARRDEP-111).

And the recorded rows of `golden-A` carry scheduled times as ARRDEP-091 requires:

| Record | Time | Scheduled time | Schedule adherence |
|---|---|---|---|
| arrival at 13056 (not the last stop) | 1 466 438 580 000 | none | none |
| departure from 13056 | 1 466 438 580 001 | 1 466 438 580 000 | −1 |
| departure from 14078 | 1 466 440 196 999 | 1 466 440 197 000 | +1 |
| departure from 15241 | 1 466 440 970 000 | 1 466 440 970 000 | 0 |
| arrival at 17201 (the last stop of the trip) | 1 466 440 980 000 | 1 466 440 980 000 | 0 |

#### AT-ARRDEP-076 — A derived match keeps the at-stop info of the match it came from

- Covers: ARRDEP-011, ARRDEP-010
- Source: derived from `core/SpatialMatch.java` `SpatialMatch(SpatialMatch, Indices, double)`, `getMatchAdjustedToBeginningOfPath()`, `getMatchAdjustedToEndOfPath()`, `getMatchAtJustBeforeNextStop()`
- Fixture: LINE-5; for the second row stop path 3 is 30 m long instead of 1000 m

| Real match | Its at-stop info | Derived match | Position of the derived match | At-stop info of the derived match |
|---|---|---|---|---|
| `(3, 31.25)` | stop path 2 | end of the path at the stop | `(2, 1000)` | stop path 2 (kept) |
| `(2, 968.75)` | stop path 2 | start of the path after the stop | `(3, 0)` | stop path 2 (kept; evaluating `(3, 0)` afresh by ARRDEP-010 would give stop path 3, because the 30 m remaining is less than `beforeStopDistance`) |
| `(2, 500)` | none | just before the next stop | `(2, 1000)` | stop path 2 (evaluated afresh) |
| `(2, 968.75)` | stop path 2 | just before the next stop | `(3, 1000)` | stop path 3 (evaluated afresh) |

And the two "just before the next stop" matches have AVL time 0 and no `distanceToSegment` value (NaN).

#### AT-ARRDEP-077 — The default arrival/departure generator

- Covers: ARRDEP-020, ARRDEP-008
- Source: derived from `core/ArrivalDepartureGeneratorFactory.java` (default class name `org.transitclock.core.ArrivalDepartureGeneratorDefaultImpl`) and `core/MatchProcessor.java` `processArrivalDepartures()`
- Fixture: LINE-5

Given `transitclock.core.arrivalDepartureGeneratorClass` is not set
And the matches of AT-ARRDEP-020
When the post-match sequence runs
Then the record of AT-ARRDEP-020 is created and stored (the algorithm of sections 3.3–3.11 is the one in use)
And the same holds when the parameter is set explicitly to `org.transitclock.core.ArrivalDepartureGeneratorDefaultImpl`, or to whatever name the reimplementation gives the default strategy.

#### AT-ARRDEP-078 — Intermediate-stop times are not adjusted against the last arrival

- Covers: ARRDEP-063, ARRDEP-060, ARRDEP-093
- Source: derived (arithmetic in AT-ARRDEP-030)
- Fixture: LINE-5

Given the matches of AT-ARRDEP-030 (old match at `(1, 500)` with `P = T0+0`, new match at `(3, 500)` with `T = T0+330002`)
And `V1`'s `lastArrivalTime` is `T0+200000` before the report (left from earlier processing)
When arrivals and departures are generated
Then the same four records as in AT-ARRDEP-030 are stored with the same times: arrival at stop path 1 `T0+75001`, departure `T0+90001`, arrival at stop path 2 `T0+240001`, departure `T0+255001`
And the departure from stop path 1 at `T0+90001` is not moved after `lastArrivalTime` (ARRDEP-040 is not applied to intermediate stops)
And `V1`'s `lastArrivalTime` is `T0+240001` afterwards (ARRDEP-093 still applies when an arrival is created).

The following is what the Java system does when no time is available; a reimplementation MAY differ here (ARRDEP-063).
Given instead the new match is at `(3, 500)` with `T = T0+2`
Then `b = 1`, `e = 1`, `elapsed = 0`, `speedRatio = 0`, and the Java system stores all four records with time `T0+1`.

#### AT-ARRDEP-079 — The trip counter advances when the vehicle was last seen just past a stop

- Covers: ARRDEP-098, ARRDEP-031, ARRDEP-096
- Source: derived from `core/VehicleState.java` `incrementTripCounter(ArrivalDeparture)`; arithmetic below
- Fixture: LINE-5

Given `V1`'s trip counter is 0
And the old match is at `(2, 31.25)` with `P = T0+0` (just past `S1`: its at-stop info is stop path 1)
And the new match is at `(2, 500)` with `T = T0+60000` (not at a stop)
When arrivals and departures are generated
Then exactly one record is created and stored: a departure from stop path 1 (`S1`) at `T0+10000`
And `V1`'s trip counter is 1, because the record's stop path index 1 is not 0 and the old match's stop path index 2 is greater than 1.

Arithmetic: the at-stop info has the match's trip index and a different stop path index, so `afterStop = (2, 0)`, the match's own stop path. `depNew = 60000 − ETT((2,0),(2,500)) = 10000`. `afterStop` is at or before the old match, so `depOld = P − ETT((2,0),(2,31.25)) = −3125`. `dep = 10000`. The new match is not at a stop, and `cur` (stop path 2, the one after `S1`) is not earlier than `end` (stop path 2), so there is nothing else.

Given instead the old match is at `(1, 968.75)` (at `S1`, before it), as in AT-ARRDEP-020
Then the same departure from stop path 1 at `T0+10000` is stored and the trip counter stays 0 (the old match's stop path index 1 is not greater than 1).

#### AT-ARRDEP-080 — A wait stop between the matches: which report's time of day is used

- Covers: ARRDEP-031, ARRDEP-051, ARRDEP-060
- Source: derived; arithmetic below
- Fixture: LINE-5, except that stop path 2 (`S2`) is a wait stop scheduled to depart at the time in the table

In every row `P = T0+0` and `T = T0+700000`. Times are offsets from `T0`.

| Row | Old match | New match | `S2` departs | Records, in time order |
|---|---|---|---|---|
| 1 | `(1, 1000)`, at `S1` | `(3, 500)`, not at a stop | 600000 | departure 1 at 50000; arrival 2 at 160001; departure 2 at 170001 |
| 2 | `(1, 500)`, not at a stop | `(3, 968.75)`, at `S3` | 600000 | arrival 1 at 19373; departure 1 at 23247; arrival 2 at 61992; departure 2 at 65866; arrival 3 at 270000 |
| 3 | `(1, 1000)`, at `S1` | `(3, 500)`, not at a stop | 300000 | departure 1 at 350000; arrival 2 at 460000; departure 2 at 470000 |
| 4 | `(2, 1000)`, at `S2` | `(4, 500)`, not at a stop | 300000 | departure 2 at 540000; arrival 3 at 578261; departure 3 at 581740 |

Arithmetic, showing the term each row pins:

- Row 1, ARRDEP-031 uses `P`: `ETT(P, (2,0), (3,500))` = 600000 (held at `S2`) + 50000 = 650000, so `depNew` = 50000. With `T` it would be 160000 and the departure 540000.
- Row 2, ARRDEP-051 uses `T`: at `T` the departure of `S2` has passed, so `arrOld` = 0 + 50000 + 10000 + 110000 + 100000 = 270000. With `P` it would be 700000. Then `b` = 1, `e` = 269999, `total` = `ETT(P, …)` = 600000 + 96875 = 696875 and `speedRatio` = 269998 / 696875.
- Row 3, ARRDEP-060 step 3 uses `P`: `total` = 300000 + 50000 = 350000, `elapsed` = 699999 − 350001 = 349998. With `T`, `total` would be 170000 and the arrival at stop path 2 would be 576470.
- Row 4, ARRDEP-060 step 8 uses `T`: `t` = 10000 + 100000 = 110000, `total` = 460000, `elapsed` = 699999 − 540001 = 159998, arrival = 540001 + round(110000 × 159998 / 460000) = 578261. With `P`, `t` would be 400000 and the arrival 679130.

#### AT-ARRDEP-081 — Very short expected times are not scaled

- Covers: ARRDEP-060
- Source: derived
- Fixture: LINE-5, except that stop paths 1 to 3 have a travel time of 1 ms and a stop time of 1 ms

Given the old match is at `(1, 500)` with `P = T0+0` and the new match is at `(3, 500)` with `T = T0+50000`
When arrivals and departures are generated
Then `total` = 0 + 1 + (1 + 1) + 0 = 3 (each half path truncates to 0), which is not greater than 5, so `speedRatio` = 1.0
And the records are: arrival 1 at `T0+1`, departure 1 at `T0+2`, arrival 2 at `T0+3`, departure 2 at `T0+4`. (Scaling would put the last one at `T0+49999`.)

## 7. Open questions

Every item marked Unverified in this section, plus points that need a decision
by the project owner.

1. **Decision: holding times.** The Java holding-time path fails in a running
   Core as soon as a generator returns a value (Quirk under ARRDEP-154), so it
   has probably never been used in that form. Confirm that holding is wanted
   before building section 3.13.
2. **Unverified: headway statistics with an empty vehicle cache.** By reading,
   `0 == 0` selects the "every vehicle has a headway" branch and the mean is
   `0.0 / 0`, giving NaN in `average`, `variance` and
   `coefficientOfVariation`; whether the database accepts NaN for those
   columns was not checked. A reimplementation should leave the fields at 0
   (arrival-based) or −1 (departure-based) in this case.
3. **Unverified: `transitclock.holding.regenerateondeparture = true`.** The
   description under ARRDEP-166 (the look-up normally finds nothing and the
   remaining vehicles are skipped) is derived by reading. In addition, events
   read back from the stop arrival/departure cache have lost their route ID
   (the field is not serialised by the cache), so even when an arrival is
   found the prediction look-up of ARRDEP-165 step 3 would be made with a null
   route ID. No test is given for this option.
4. **Decision: the elapsed-time check** (ARRDEP-023) practically never fires
   between two different reports because of an operator-precedence error (it
   can fire only when `T - P` is under 15 ms, in practice when `P = T`). Keep as is, or implement the intended "more
   than one stop per 15 seconds" rule?
5. **Decision: back-fill on a first match** (ARRDEP-071) is disabled by the
   default value 1. Is that intended?
6. **Decision: cache contents versus database contents.** Records that fail
    the plausibility check, deferred arrivals that are later adjusted or
    dropped, and last-stop records of no-schedule trips are in the history
    caches but not (or not with the same time) in the database (ARRDEP-092).
    After a restart the caches are rebuilt from the database (see
    `08-prediction-generation.md`), so predictions can differ before and after
    a restart.
7. **Decision: trip counter** (ARRDEP-098) increments once per record, not
    once per trip, at a trip boundary, and also increments inside a trip
    whenever a departure is stored for a stop the old match was just past
    (AT-ARRDEP-079).
8. **Decision: holding-time quirks** listed in ARRDEP-166, ARRDEP-171 and
    ARRDEP-175, and the definition of `coefficientOfVariation` and the
    system-wide population in ARRDEP-124.
9. **Decision: which report is `P`.** The Java system takes `P` from the
    report received immediately before the current one, even when that report
    produced no match or was only cached (Concepts, "T and P";
    AT-ARRDEP-072). Parity with the recorded values requires this. Taking `P`
    from the report that produced the old match is arguably more correct but
    moves departure and arrival times, and through them travel-time learning.
    The same decision appears as open question 3 of `06-matching.md`.
10. **Decision: negative expected travel time.** `ETT` between two positions
    at the exact end of some stop paths is −1 (Concepts, "`ETT` can be 0 or
    −1"; AT-ARRDEP-073). Parity requires leaving it unclamped.
