# 06 — Matching: from an AVL report to a match on a block

> **Tie-breaker.** Where this section and the Java code disagree, the Java code
> decides, except where the section states a departure on purpose. See
> [00-conventions.md](00-conventions.md#the-tie-breaker-the-java-decides).

## 1. Scope

This section specifies how one vehicle-location report (an *AVL report*) is
turned into a *match*: a position on a specific segment of a specific stop path
of a specific trip of a specific block, plus the bookkeeping that says whether
the vehicle is *predictable*. It starts where an AVL report is handed to
`AvlProcessor.processAvlReport` and ends where the match has been stored on the
in-memory vehicle state and `MatchProcessor.generateResultsOfMatch` is invoked.

Derived from (paths relative to `transitclock/src/main/java/org/transitclock/`):

- `core/AvlProcessor.java`, `core/SpatialMatcher.java`, `core/SpatialMatch.java`,
  `core/TemporalMatcher.java`, `core/TemporalMatch.java`,
  `core/TemporalDifference.java`, `core/Indices.java`, `core/VehicleState.java`,
  `core/BlockAssigner.java`, `core/BlockAssignmentMethod.java`,
  `core/BlocksInfo.java`, `core/ServiceUtils.java`,
  `core/RealTimeSchedAdhProcessor.java`, `core/TimeoutHandlerModule.java`
- `core/autoAssigner/AutoBlockAssigner.java`
- `core/dataCache/VehicleStateManager.java`, `core/dataCache/VehicleDataCache.java`
- the parameters of `configData/CoreConfig.java` and `configData/AvlConfig.java`
  that the above read
- three helpers that the matchers cannot be understood without, although other
  sections own the data they read: `core/TravelTimes.java` (expected travel
  time between two matches), `core/VehicleAtStopInfo.java` (end-of-block test)
  and the activity tests of `db/structs/Block.java` (`isActive`,
  `getTripsCurrentlyActive`). They are specified here to the extent matching
  depends on them.

Left to other sections:

| Topic | Section |
|---|---|
| Block, Trip, TripPattern, StopPath, ScheduleTime, AvlReport, VehicleEvent, the persisted `VehicleStates` and `Matches` rows | `01-domain-model-and-schema.md` |
| `Geo` distance functions, `Time` conversions (`getSecondsIntoDay`, `getEpochTime`, `getMsecsIntoDay`), string formatters | `03-utilities.md` |
| Which stops are layover stops and wait stops, how stop paths and segments are built, per-route and per-stop-path overrides read from GTFS | `04-gtfs-import.md` |
| The AVL queue, and the filters applied before a report reaches `processAvlReport` | `05-avl-ingestion.md` |
| `MatchProcessor`, arrivals/departures, headways, holding | `07-arrivals-departures-headways-holding.md` |
| Prediction generation, the prediction cache, the schedule-based-predictions module | `08-prediction-generation.md` |
| Travel-time data (`TravelTimesForStopPath`) and how it is produced | `09-travel-times-and-prediction-accuracy.md` |
| The serialized vehicle objects (`IpcVehicle*`) | `10-service-interfaces.md` |

## 2. Concepts

**Block, trip, stop path, segment.** A *block* is the ordered list of trips one
vehicle performs in a service day. A *trip* follows a *trip pattern*, which is
an ordered list of *stop paths*. Stop path *i* is the piece of route geometry
that ends at stop *i*; stop path 0 is the path that ends at the first stop of
the trip (its length can be zero or substantial; GTFS-226). Each stop path is a list of straight *segments*
(vectors with a heading).

**Indices.** A position in a block is addressed by a triple
(`tripIndex`, `stopPathIndex`, `segmentIndex`), all zero-based.

**Spatial match.** Indices plus `distanceAlongSegment` (metres from the start
of the segment), `distanceToSegment` (metres from the AVL location to the
segment; may be NaN for synthesized matches), the AVL time, and a derived
`atStop` value (see MATCH-150).

**Temporal match.** A spatial match plus a *temporal difference*.

**Temporal difference.** A signed number of milliseconds. **Positive means the
vehicle is early / ahead of where it is expected; negative means late /
behind.** This sign convention is used for match scoring and for real-time
schedule adherence. One function in scope uses the opposite sign; it is
called out in MATCH-268.

**Predictable.** A vehicle is predictable when it has a block and a current
match. Only predictable vehicles get arrivals, departures and predictions.

**Layover stop / wait stop.** A *layover stop* is a stop (normally the first
stop of a trip) where the vehicle may leave the route geometry while the
driver takes a break. A *wait stop* is a stop the vehicle must not leave before
its scheduled departure time. They are two separate flags on a stop path, set
at import; GTFS-146 and GTFS-147 in `04-gtfs-import.md` give the exact rules.
Typically the first stop of a trip that has a schedule has both flags and
other stops have neither, but each flag can be set or cleared on its own by
supplemental data, so a stop can be a layover stop without being a wait stop
and a wait stop without being a layover stop.
Every rule in this section names the flag it tests; neither flag implies the
other.

**No-schedule block.** A block whose first trip is frequency-based without
exact times (`Trip.isNoSchedule()`). The vehicle loops around one trip; many
rules have a special branch for these blocks.

**Schedule-based vehicle.** A fake vehicle created by the schedule-based
predictions module to produce predictions for a block nobody is assigned to.
Its AVL reports carry assignment type `BLOCK_FOR_SCHED_BASED_PREDS`.

**Assignment types** carried by an AVL report: `UNSET`, `BLOCK_ID`,
`BLOCK_FOR_SCHED_BASED_PREDS`, `ROUTE_ID`, `TRIP_ID`, `TRIP_SHORT_NAME`,
`PREVIOUS`. "Block-type" below means `BLOCK_ID` or
`BLOCK_FOR_SCHED_BASED_PREDS`.

**System time.** `Core.getSystemTime()`: the wall clock in live operation, a
settable clock in playback. "AVL time" is the timestamp of the report.

**Time of day.** Seconds (or milliseconds) after local midnight in the agency
time zone, obtained with `Time.getSecondsIntoDay` / `getMsecsIntoDay`
(see `03-utilities.md`).

## 3. Requirements

### 3.1 Entry point and housekeeping

**[MATCH-001]** (Core) Filtering of duplicate, out-of-order and too-frequent
reports is done *before* `processAvlReport` (see `05-avl-ingestion.md`,
"Ingestion filter"). `processAvlReport` itself MUST NOT reject a report for being old
or a duplicate; it processes whatever it is given.
*Source: `core/AvlProcessor.java` `processAvlReport()`; `avl/AvlClient.java` `run()`.*

**[MATCH-002]** (Core) For a report that was received too soon after the
previous one (the ingestion layer decides this), the ingestion layer calls
`cacheAvlReportWithoutProcessing(report)`. That operation MUST, while holding
the vehicle's lock (MATCH-010): push the report onto the vehicle's AVL history
(MATCH-342) and refresh the vehicle's entry in the vehicle data cache
(MATCH-385). It MUST NOT do any matching, MUST NOT update the timeout handler's
last-report map, and MUST NOT write anything to the database.
*Source: `core/AvlProcessor.java` `cacheAvlReportWithoutProcessing()`.*

> **Quirk.** Because the cached-only report is pushed onto the same AVL history
> that matching uses, it becomes "the previous AVL report" for later
> computations that index the history by position (MATCH-346), and it shortens
> the time span the 20-entry history covers. A reimplementation needs to copy
> this to reproduce matches exactly.

**[MATCH-003]** (Core) `processAvlReport(report)` MUST perform these steps in
order:

1. If `transitclock.autoBlockAssigner.ignoreAvlAssignments` is true and the
   report is not for a schedule-based vehicle, clear the report's assignment
   (assignment ID null, type `UNSET`).
2. Set the report's `timeProcessed` to the system time.
3. Remember the report as the *last regular report* if it is not for a
   schedule-based vehicle and either no report is remembered or its AVL time is
   strictly greater than the remembered one's. `lastAvlReportTime()` returns
   the remembered report's AVL time, or 0 if none.
4. Ensure a vehicle-config record exists for the vehicle (MATCH-388).
5. Unless `transitclock.core.onlyNeedArrivalDepartures` is true or the report
   is for a schedule-based vehicle, queue the report for storage in the
   database (see `01-domain-model-and-schema.md`, "AvlReport").
6. Store the report in the timeout handler's last-report map, keyed by vehicle
   ID (MATCH-400). Schedule-based reports are stored too.
7. Run the low-level procedure of MATCH-011 with `recursive = false`.

*Source: `core/AvlProcessor.java` `processAvlReport()`, `setLastAvlReport()`.*

**[MATCH-004]** (Extended) After step 7 two metrics are reported, both averaged
per minute: `PredictionProcessingTimeInMillis` (elapsed time of the call) and
`PredictionTotalLatencyInMillis` (wall-clock now minus AVL time). See
`14-operations-and-tooling.md`.
*Source: `core/AvlProcessor.java` `processAvlReport()`.*

### 3.2 The top-level decision for one report

**[MATCH-010]** (Core) All reads and writes of one vehicle's state made while
processing a report, while handling a timeout, and while caching a report
without processing MUST be serialized per vehicle. Different vehicles MAY be
processed concurrently. The lock MUST be re-entrant, because MATCH-011 step 4f
calls itself.
*Source: `core/AvlProcessor.java` `lowLevelProcessAvlReport()` (`synchronized (vehicleState)`); `core/TimeoutHandlerModule.java` `handlePossibleTimeouts()`.*

> **Quirk.** When vehicle A grabs a block from vehicle B (MATCH-075), B's state
> is modified while holding only A's lock. A reimplementation may fix this, but
> must not introduce a lock-ordering deadlock.

**[MATCH-011]** (Core) The low-level procedure, given `report` and a boolean
`recursive`, MUST do the following while holding the vehicle's lock. `state` is
the vehicle's state, created empty on first use (MATCH-380).

1. Push `report` onto the AVL history (MATCH-342).
2. If the report has a non-null lead-vehicle ID (the vehicle is a trailing car
   of a consist), stop. Nothing else is updated.
3. Evaluate, in this order, exactly one of:
   - **(a) continue.** If `state.predictable` and not
     `hasNewAssignment(report)` (MATCH-350): match the report against the
     current block (MATCH-030).
   - **(b) new assignment.** Otherwise, if `report.hasValidAssignment()`
     (MATCH-012) and (`state` is not predictable or `hasNewAssignment(report)`)
     and not `previousAssignmentProblematic(report)` (MATCH-352): match the
     vehicle to the assignment in the report (MATCH-050).
   - **(c) problem assignment.** Otherwise: MATCH-080.
4. If `state.predictable` and `state.lastMatchIsValid()` (MATCH-345):
   - a. Set `badAssignmentsInARow` to 0.
   - b. Run the delay check (MATCH-040).
   - c. If the block is not a no-schedule block, compute real-time schedule
     adherence (MATCH-260) and store it on the state.
     Then, on every kind of block, test `state.predictable` again: steps d–f
     run only if it is still true; if it is false, go to step 5. (Steps b and
     c as specified never
     make the vehicle unpredictable, so the test always passes. It is stated
     because the Java has it, and an implementation that adds a rule to step
     b or c that can make the vehicle unpredictable must honour it.)
   - d. Invoke `MatchProcessor.generateResultsOfMatch(state)` (see
     `07-arrivals-departures-headways-holding.md`).
   - e. Run the end-of-block check (MATCH-090).
   - f. If the end of the block was reached: if `recursive` is true, log an
     error and do nothing more for this step; otherwise run this whole
     procedure again with the same report and `recursive = true`.
5. If `recursive` is true and the vehicle is not predictable, stop.
6. Refresh the vehicle's entry in the vehicle data cache (MATCH-385).
7. Queue a persisted vehicle-state row built from `state` (see
   `01-domain-model-and-schema.md`, "VehicleState").

*Source: `core/AvlProcessor.java` `lowLevelProcessAvlReport()`.*

> **Quirk.** The recursive run in step 4f executes step 1 again, so the same
> report appears twice in the AVL history. If the recursive run makes the
> vehicle predictable again, steps 6–7 run in both the inner and the outer
> invocation, so two vehicle-state rows are queued for one report. Copying this
> is not required by any consumer; reproducing exact match sequences after an
> end-of-block does require the duplicated history entry.

> **Quirk.** In step 2 the report of a trailing consist vehicle is stored in
> the AVL history but the vehicle data cache is not refreshed, so the position
> served to clients for that vehicle never changes.

**[MATCH-012]** (Core) `report.hasValidAssignment()` is true when the
assignment type is not `UNSET` and the assignment ID does not fully match the
regular expression `transitclock.avl.unpredictableAssignmentsRegEx` (string,
default empty; an empty or unset expression matches nothing). The expression is
compiled once, on first use. A report that has an assignment type but no
assignment ID is malformed; a reimplementation SHOULD treat it as having no
assignment (type `UNSET`).
*Source: `db/structs/AvlReport.java` `hasValidAssignment()`, `matchesUnpredictableAssignment()`.*

The following table summarizes which branch of MATCH-011 step 3 is taken.
"new" is `hasNewAssignment(report)`.

| Predictable | Report assignment | new | Branch |
|---|---|---|---|
| yes | `UNSET` | false (always) | (a) continue |
| yes | same as current | false | (a) continue |
| yes | different, valid | true | (b) new assignment |
| yes | different, matches the unpredictable regex | true | (c) problem assignment |
| no | valid | — | (b), unless `previousAssignmentProblematic` |
| no | `UNSET` or matches the unpredictable regex | — | (c) problem assignment |

### 3.3 Continuing an existing match

**[MATCH-030]** (Core) Matching a new report for an already predictable vehicle
MUST do, in order:

1. If the vehicle is not predictable or has no current match, fail with an
   internal error (the Java throws `RuntimeException`; the ingestion layer
   catches and logs it).
2. Compute the candidate spatial matches by searching forward from the current
   match (MATCH-120).
3. Choose the best temporal match among them (MATCH-220). The result may be
   "none".
4. If the result is none, increment `numberOfBadMatches`.
5. Run the no-progress check (MATCH-035) with the result. If it reports that
   the vehicle is not making progress, stop.
6. Then:
   - If the result is a match: store it with `setMatch` (MATCH-343), which also
     resets `numberOfBadMatches` to 0.
   - Else if `numberOfBadMatches > transitclock.core.allowableNumberOfBadMatches`
     (int, default 2): make the vehicle unpredictable (MATCH-095) with event
     type `No match` and description
     `"Vehicle had " + numberOfBadMatches + " bad spatial matches in a row and so was made unpredictable."`,
     then clear the block with assignment method `COULD_NOT_MATCH` (MATCH-341).
   - Else: leave the state unchanged. The vehicle stays predictable with its
     old match, but `lastMatchIsValid()` is false, so MATCH-011 step 4 is
     skipped for this report: no predictions or arrivals are generated from it.
7. If the vehicle is predictable and `lastMatchIsValid()`, verify schedule
   adherence (MATCH-045).

*Source: `core/AvlProcessor.java` `matchNewFixForPredictableVehicle()`.*

With the default limit of 2, the first and second consecutive reports without a
match are tolerated and the third makes the vehicle unpredictable.

**[MATCH-035]** (Core) **No-progress check.** Inputs: the new best match `m`
(not yet stored) and the state. It returns false, changing nothing, when any of
these holds:

- `m` is none;
- `transitclock.core.timeForDeterminingNoProgress` (int, default 480 000,
  **milliseconds**) is ≤ 0;
- there is no earlier match strictly older than that: `getPreviousMatch(age)`
  (MATCH-347) returns none;
- `d = previous.distanceBetweenMatches(m)` (MATCH-160) is not less than
  `transitclock.core.minDistanceForNoProgress` (double, default 60.0, metres);
- `previous.traversedWaitStop(m)` (MATCH-161) is true.

Otherwise it MUST make the vehicle unpredictable (MATCH-095) with event type
`No progress` and description

```
"Vehicle only traveled " + StringUtils.distanceFormat(d) + " over the last "
+ Time.elapsedTimeStr(reportTime - previous.avlTime)
+ " which is below minDistanceForNoProgress of "
+ StringUtils.distanceFormat(minDistance) + " so was made unpredictable."
```

and return true. The block is **not** cleared, and `m` is never stored.
*Source: `core/AvlProcessor.java` `handleIfVehicleNotMakingProgress()`.*

> **Quirk.** Because the block and assignment ID are kept, the next report
> takes branch (b) of MATCH-011 if it carries a valid assignment, and the
> vehicle is typically re-matched immediately. No-progress therefore produces a
> `No progress` event followed by a `Predictable` event on the next report,
> unless the vehicle no longer matches.

> **Quirk.** On a no-schedule block `distanceBetweenMatches` compares stop-path
> indices without regard to wrap-around (MATCH-184), so after the vehicle wraps
> from the last stop path to the first the "distance travelled" can be negative
> and is treated as no progress (observed). The delay check (MATCH-040) has the
> same defect and reaches it sooner.

**[MATCH-040]** (Core) **Delay check.** Run after the match for the current
report has been stored. It MUST:

1. Remember `wasDelayed = state.isDelayed`, then set `state.isDelayed = false`.
2. Return if there is no current match, or
   `transitclock.core.timeForDeterminingDelayedSecs` (int, default 240,
   **seconds**) is ≤ 0, or `getPreviousMatch(secs × 1000)` returns none.
3. Compute `d = previous.distanceBetweenMatches(current)`. If
   `d < transitclock.core.minDistanceForDelayed` (double, default 60.0, metres)
   and not `previous.traversedWaitStop(current)`: set `state.isDelayed = true`
   and, only if `wasDelayed` was false, create a vehicle event of type
   `Delayed` (predictable = true, becameUnpredictable = false) with description

```
"Vehicle vehicleId=" + vehicleId + " is delayed. Over " + (reportTime - previous.avlTime)
+ " msec it traveled only " + Geo.distanceFormat(d) + " while "
+ "transitclock.core.timeForDeterminingDelayedSecs=" + secs + " and "
+ "transitclock.core.minDistanceForDelayed=" + Geo.distanceFormat(minDistance)
```

The vehicle stays predictable. The flag is passed on to prediction generation
(see `08-prediction-generation.md`) and to the vehicle data cache.
*Source: `core/AvlProcessor.java` `handlePossibleVehicleDelay()`.*

> **Quirk.** On a no-schedule block the wrap-around described under MATCH-035
> makes this check flag a moving vehicle as delayed. Observed for a vehicle
> driving a loop at a constant 5 m/s: `Over 270000 msec it traveled only
> -450.01m`. The flag reaches riders as `isDelayed` and as the uncertainty
> value of the TripUpdates feed. A reimplementation SHOULD measure the distance
> along the loop, in both checks.

**[MATCH-045]** (Core) **Schedule-adherence verification.** Skipped when the
state has no block or the block is a no-schedule block. Otherwise compute
`sa` with MATCH-260 and:

1. **Not leaving terminal.** If the current match's stop path is a wait stop,
   and `sa` is not none, and `sa.isLaterThan(transitclock.core.allowableLateAtTerminalForLoggingEvent)`
   (int, default 60, seconds), and the match's `atStop` is not none: create a
   vehicle event of type `Not leaving terminal` (predictable = true,
   becameUnpredictable = false) with description

   ```
   "Vehicle " + vehicleId + " still at stop " + stopId + " \"" + stopName
   + "\" for route \"" + routeName + "\" " + sa.toString()
   + ". Scheduled departure time was " + Time.timeOfDayStr(scheduledDepartureSecs)
   ```

   where `stopId`/`stopName` are those of the match's own stop path and
   `scheduledDepartureSecs` is the scheduled departure time of the `atStop`
   stop. The event is created for *every* report for which the condition holds;
   it is not de-duplicated. The vehicle stays predictable.
2. **Out of bounds.** If `sa` is not none and not `sa.isWithinBounds()`
   (MATCH-204; by default 15 minutes early or 90 minutes late, or worse): make
   the vehicle unpredictable (MATCH-095) with event type `No match` and
   description
   `"Vehicle had schedule adherence of " + sa.toString() + " which is beyond acceptable limits. Therefore vehicle made unpredictable."`,
   then immediately try to match the vehicle to its assignment again from
   scratch (MATCH-050), using the assignment carried by the current report.

*Source: `core/AvlProcessor.java` `verifyRealTimeSchAdh()`.*

> **Quirk.** The re-match in step 2 uses the assignment in the *report*, not
> the assignment remembered on the state. If the report carries no assignment
> (for example the vehicle was auto-assigned, or the feed only sends the
> assignment occasionally), block and route lookup fail, the auto-assigner is
> tried, and if that fails the block is cleared (MATCH-050 step 5).

> **Porting note.** In step 1, if the `atStop` stop has no schedule time or no
> departure time the Java dereferences a null. In that case create no event.

### 3.4 Matching to a new assignment

**[MATCH-050]** (Core) Matching a vehicle to the assignment in its current
report MUST do, in order, and return whether the vehicle became predictable:

1. If the vehicle is predictable and `hasNewAssignment(report)`: make it
   unpredictable and terminate its assignment (MATCH-096) with event type
   `Assignment Changed` and description
   `"For vehicleId=" + vehicleId + " the vehicle assignment is being changed to assignmentId=" + state.assignmentId`.
2. Resolve the report's assignment to a block (MATCH-280). If a block is
   found: match to that block (MATCH-055) and return its result.
3. Otherwise, if the report has a route assignment (MATCH-283): match to that
   route (MATCH-065) and return its result.
4. Otherwise try the auto-assigner (MATCH-082). If it assigned the vehicle,
   return true.
5. Otherwise clear the block with a null assignment method (MATCH-341) and
   return false.

*Source: `core/AvlProcessor.java` `matchVehicleToAssignment()`.*

> **Quirk.** The description in step 1 says "changed to assignmentId=" but
> prints the *old* assignment ID, because it reads the state before it is
> updated. Reports and tools that parse event descriptions see the old ID.

**[MATCH-055]** (Core) **Matching to a block.** Given a block:

1. `trips = block.getTripsCurrentlyActive(report)` (MATCH-290).
2. `candidates =` spatial matches for those trips with matching type
   `STANDARD_MATCHING` (MATCH-110).
3. `best =` best temporal match compared to the schedule (MATCH-210).
4. If `problemMatchDueToLackOfHeadingInfo(best)` (MATCH-130): return false
   **without changing the state** — the vehicle keeps whatever assignment
   fields and (absent) match it had, and waits for another report.
5. If `best` is none, try the deadhead fallback: find the first trip in
   `trips` that the vehicle can reach before it starts (MATCH-230). If there is
   one, synthesize a match at the very beginning of that trip:
   stop path 0, segment 0, `distanceAlongSegment = 0.0`,
   `distanceToSegment =` straight-line distance from the AVL location to the
   last vertex of the trip's stop path 0 (`01-domain-model-and-schema.md`
   DATA-065; not the `stops.txt` coordinates), temporal difference 0.
6. If `best` is not none and the match is problematic because another vehicle
   has the assignment (MATCH-060): log an error and return false without
   changing the state.
7. Update the state from the assignment (MATCH-070) with method
   `AVL_FEED_BLOCK_ASSIGNMENT`, assignment ID = the block's ID, and the word
   `block`.
8. Return whether `best` is not none.

*Source: `core/AvlProcessor.java` `matchVehicleToBlockAssignment()`.*

A trip-ID or trip-short-name assignment only selects the *block*. The vehicle
is then matched against every currently active trip of that block, not just the
named trip, and the assignment ID recorded on the state is the block ID.

**[MATCH-060]** (Core) A candidate match is *problematic because another
vehicle has the assignment* when all of these hold:

1. block assignments are exclusive (`transitclock.core.exclusiveBlockAssignments`,
   boolean, default true);
2. the vehicle data cache lists at least one vehicle for the block
   (MATCH-386);
3. none of those vehicles is a schedule-based vehicle, every one of them is
   predictable, and the vehicle being matched is not flagged delayed;
4. the candidate's `distanceToSegment` is greater than
   `transitclock.core.maxDistanceForAssignmentGrab` (double, default 10000.0,
   metres).

The vehicles of condition 3 are examined in list order and the first one that
is schedule-based or unpredictable ends the test with "not problematic".
*Source: `core/AvlProcessor.java` `matchProblematicDueOtherVehicleHavingAssignment()`.*

> **Quirk.** Condition 3 tests the delayed flag of the vehicle *being matched*,
> where the comment says the intent was to test whether the vehicle that
> currently holds the block is having trouble. Probably a bug; a
> reimplementation may test the holder instead.

**[MATCH-061]** (Legacy) When MATCH-060 rejects a match and
`transitclock.core.emailMessagesWhenAssignmentGrabImproper` (boolean, default
false) is true, an additional error is logged with the e-mail marker, at most
once per vehicle per 30 minutes of AVL time (only for a report strictly more
than 30 minutes after the one that last caused it).
*Source: `core/AvlProcessor.java` `shouldSendMessage()`.*

**[MATCH-065]** (Extended) **Matching to a route.** Given a route ID:

1. Collect the blocks returned by the configuration for (service ID, route ID)
   for every service ID active at the AVL time (MATCH-287).
2. For each block: skip it if `transitclock.core.ignoreInactiveBlocks`
   (boolean, default true) is true and `block.isActive(reportTime)` is false
   (MATCH-291 with no leeway). Compute its currently active trips; skip the
   block if there are none. Compute spatial matches with matching type
   `AUTO_ASSIGNING_MATCHING` (MATCH-110). Keep a spatial match only if
   `problemMatchDueToLackOfHeadingInfo` is false for it **and** it is
   `awayFromTerminals(transitclock.core.terminalDistanceForRouteMatching)`
   (double, default 100.0, metres; MATCH-158).
3. `best =` best temporal match compared to the schedule (MATCH-210) over the
   concatenated list of kept matches, in block order.
4. Update the state from the assignment (MATCH-070) with method
   `AVL_FEED_ROUTE_ASSIGNMENT`, assignment ID = the route ID, and the word
   `route`.
5. Return whether `best` is not none.

*Source: `core/AvlProcessor.java` `matchVehicleToRouteAssignment()`, `matchOkForRouteMatching()`.*

> **Quirk.** A block can contain trips of several routes. Step 2 does not
> filter the block's active trips by the assigned route, so a route assignment
> can produce a match on a trip of a different route that shares a block.

**[MATCH-070]** (Core) **Updating the state from an assignment.** Inputs: the
best match (possibly none), the assignment method, the assignment ID, and a
word (`block` or `route`).

1. If there is a match: remove the assignment from other vehicles on that
   block (MATCH-075).
2. If there is a match: create a vehicle event of type `Predictable`
   (predictable = true, becameUnpredictable = false) with description
   `"Vehicle successfully matched to " + word + " assignment and is now predictable."`.
3. `setMatch(match)` (MATCH-343). With no match this pushes "none" onto the
   match history and marks the vehicle unpredictable.
4. `setBlock(match's block or none, method or none, assignmentId, predictable)`
   (MATCH-340), where the method is none and predictable is false when there is
   no match. Note that the assignment ID is recorded even when matching
   failed.
5. If there is a match: run the conflict check (MATCH-072).

*Source: `core/AvlProcessor.java` `updateVehicleStateFromAssignment()`.*

**[MATCH-072]** (Extended) **Conflict check.** Compute the location of the
match (the point `distanceAlongSegment` along the matched segment). If the
matched trip's start time lies in the future, do nothing (the vehicle is
deadheading). Otherwise, if the vehicle is predictable and the straight-line
distance from the AVL location to the match location is greater than
`transitclock.core.maxMatchDistanceFromAVLRecord` (double, default 500.0,
metres), create a vehicle event of type `AVL Conflict` (predictable = true,
becameUnpredictable = false) with description
`"Vehicle match conflict from AVL report of " + Geo.distanceFormat(distance) + " from match " + matchLocation`.
The vehicle is not made unpredictable.
*Source: `core/AvlProcessor.java` `logConflictingSpatialAssigment()`.*

> **Quirk.** "Start time in the future" is computed as
> `trip.startTime × 1000 + startOfDay(wall-clock now, JVM default zone)`
> compared with the *system* time. It uses the wall clock even in playback and
> does not handle trips that start after midnight of the service day. A
> reimplementation may use the AVL time and the agency zone.

**[MATCH-075]** (Core) **Removing the assignment from other vehicles.** For
every vehicle ID that the vehicle data cache lists for the block (MATCH-386):
if block assignments are exclusive, or that vehicle is a schedule-based
vehicle, make that vehicle unpredictable and mark its assignment as grabbed
(MATCH-097) with event type `Assignment Grabbed` and description

```
"Assigning vehicleId=" + newVehicleId + " to blockId=" + blockId + " but "
+ "vehicleId=" + otherId + " already assigned to that block so "
+ "removing assignment from vehicleId=" + otherId + "."
```

This MUST happen before the new vehicle's own entry in the vehicle data cache
is refreshed. The code does not exclude the new vehicle itself from the list;
in every path that reaches this point the new vehicle has already been removed
from the block's list.

Consequences: with exclusive assignments (the default), the newest vehicle to
match a block always wins it. With non-exclusive assignments, only
schedule-based vehicles are displaced. A schedule-based vehicle is always
displaced by a real one.
*Source: `core/AvlProcessor.java` `unassignOtherVehiclesFromBlock()`.*

### 3.5 Reports without a usable assignment

**[MATCH-080]** (Core) **Problem assignment.** If the vehicle was predictable
and its state has a non-null assignment ID, apply MATCH-081. Otherwise try the
auto-assigner (MATCH-082); if it does not assign the vehicle the state is left
unchanged (the block is not cleared).
*Source: `core/AvlProcessor.java` `handleProblemAssignment()`.*

**[MATCH-081]** (Extended) **Keeping the previous assignment.** Reached only
when a predictable vehicle receives a *different* assignment that matches the
unpredictable-assignment regex.

- If `state.badAssignmentsInARow < transitclock.core.allowableBadAssignments`
  (int, default 0): build a copy of the current report whose assignment ID is
  the state's assignment ID and whose type is `PREVIOUS`, push it onto the AVL
  history (it becomes the current report), run MATCH-030, then increment
  `badAssignmentsInARow`.
- Otherwise: make the vehicle unpredictable (MATCH-095; the block is not
  cleared) with event type `Assignment Changed` and description

  ```
  "VehicleId=" + vehicleId + " was assigned to blockId=" + oldAssignmentId
  + " but received " + badAssignmentsInARow + " null assignments in a row, which is configured by "
  + "transitclock.core.allowableBadAssignments to be too many, "
  + "so making vehicle unpredictable."
  ```

*Source: `core/AvlProcessor.java` `handlePredictableVehicleWithoutAvlAssignment()`.*

> **Quirk.** (1) The counter is reset to 0 by MATCH-011 step 4a whenever the
> match succeeded, so with `allowableBadAssignments ≥ 1` a vehicle that keeps
> matching keeps its old assignment indefinitely. (2) The copied report and the
> original are both in the AVL history with the same timestamp, so "time since
> the previous successfully matched report" (MATCH-346) is 0 for this match:
> the forward search distance collapses to 200 m (MATCH-120) and the elapsed
> time used by the temporal matcher is 0. (3) With the default of 0 the vehicle
> becomes unpredictable on the first such report. Parameter is rarely used; a
> reimplementation may treat this requirement as Legacy.

**[MATCH-082]** (Extended) **Auto-assignment attempt.** Returns false without
doing anything when the vehicle's current report is for a schedule-based
vehicle or when the auto-assigner is disabled. Otherwise it runs the
auto-assigner (MATCH-310). If that returns a match, update the state from the
assignment (MATCH-070) with method `AUTO_ASSIGNER`, assignment ID = the matched
block's ID and the word `block`, and return true.
*Source: `core/AvlProcessor.java` `automaticalyMatchVehicleToAssignment()`.*

### 3.6 End of block

**[MATCH-090]** (Core) **End-of-block check.** If the current match has an
`atStop` value and that value is at the end of the block (MATCH-091): make the
vehicle unpredictable and terminate its assignment (MATCH-096) with event type
`End of block` and description
`"Block assignment " + blockId + " ended for vehicle so it was made unpredictable."`,
and report that the end was reached. This runs *after* the match processor has
generated the arrival at the final stop.
*Source: `core/AvlProcessor.java` `handlePossibleEndOfBlock()`.*

**[MATCH-091]** (Core) An at-stop position (trip index, stop-path index) is *at
the end of the block* when:

- for a block with a schedule: it is the last stop path of the last trip;
- for a no-schedule block: the block is **not** active at the *system* time
  when tested with MATCH-291 using
  `allowableBefore = transitclock.core.allowableEarlySeconds` and
  `allowableAfterStart = (block.endTime − block.startTime) + (trip.endTime − trip.startTime) + transitclock.core.allowableLateSeconds`.

*Source: `core/VehicleAtStopInfo.java` `atEndOfBlock()`.*

**[MATCH-092]** (Core) After an end of block, MATCH-011 step 4f re-processes
the same report once so that a vehicle whose feed already names the next block
(or that can be auto-assigned) is matched to it without waiting for another
report. The second pass takes branch (b) or (c) of MATCH-011 step 3 because the
vehicle is no longer predictable. No rule remembers that the block has just
ended (see the Quirk under MATCH-352). For a block with a schedule, matching
the same block again is prevented only because no candidate survives: the rule that discards
candidates near the end of the block (MATCH-116) removes them, and once the
time of day has reached the last trip's end time the block has no currently
active trip at all (MATCH-290). When the second pass resolves the
block but finds no match, MATCH-070 step 4 records the assignment ID again and
sets the assignment method to none, replacing `ASSIGNMENT_TERMINATED`.
*Source: `core/AvlProcessor.java` `lowLevelProcessAvlReport()`.*

> **Quirk.** For a no-schedule block the test of MATCH-091 is true *before* the
> block starts: from 3600 s before the start, when its trip becomes active
> (MATCH-290), until `allowableEarlySeconds` (900 s) before it. A vehicle
> matched at a stop in that period is ended, matched to the same block again by
> the second pass (MATCH-116 does not filter no-schedule blocks), and ended
> again, and step 4f logs its error; the vehicle is predictable only on reports
> from between stops. When the block's time is over the test does not fire:
> matching finds no candidate (MATCH-185), and the vehicle becomes
> unpredictable with a `No match` event (MATCH-030). Observed (AT-MATCH-186). A
> reimplementation MAY skip the second pass when the ended block is a
> no-schedule block and the one the report names. For a block with a schedule the
> second pass MUST be kept (AT-MATCH-182).

### 3.7 Making a vehicle unpredictable

**[MATCH-095]** (Core) **Make unpredictable.** Given a vehicle ID, a
description and an event type string:

1. Create a vehicle event with that type and description, built from the
   vehicle's current AVL report and current match (which may be none), with
   predictable = false and becameUnpredictable = (the vehicle was predictable).
2. `setMatch(none)` (MATCH-343): predictable becomes false.
3. Remove the vehicle's predictions from the prediction cache (see
   `08-prediction-generation.md`).
4. Refresh the vehicle's entry in the vehicle data cache (MATCH-385), which
   also removes the vehicle from the block's vehicle list.

The state's block, assignment ID, assignment method and assignment time are
**not** changed by this operation. The event is created even if the vehicle was
already unpredictable.
*Source: `core/AvlProcessor.java` `makeVehicleUnpredictable()`.*

**[MATCH-096]** (Core) **Make unpredictable and terminate assignment** is
MATCH-095 followed by clearing the block with assignment method
`ASSIGNMENT_TERMINATED` (MATCH-341).
*Source: `core/AvlProcessor.java` `makeVehicleUnpredictableAndTerminateAssignment()`.*

**[MATCH-097]** (Core) **Make unpredictable and grab assignment** is MATCH-095
followed by clearing the block with assignment method `ASSIGNMENT_GRABBED`.
*Source: `core/AvlProcessor.java` `makeVehicleUnpredictableAndGrabAssignment()`.*

> **Quirk.** In MATCH-096 and MATCH-097 the block is cleared *after* the
> vehicle data cache was refreshed, so the cached vehicle object keeps the old
> assignment method until the vehicle's next report.

**[MATCH-098]** (Core) Every vehicle event created in this section is built
with: event time = system time; AVL time, vehicle ID and location from the
vehicle's current AVL report; route ID, route short name, block ID, service ID,
trip ID and stop ID from the match passed in (all null when there is no
match; the stop ID is that of the match's stop path); supervisor = null. The
event is logged and queued for storage (see `01-domain-model-and-schema.md`,
"VehicleEvent").
*Source: `db/structs/VehicleEvent.java` `create(AvlReport, TemporalMatch, ...)`.*

**[MATCH-099]** (Core) The vehicle events emitted by the code in this section
are exactly the following. The type strings are stored and compared verbatim
(including the capitalisation of `Assignment Grabbed`, `Assignment Changed`
and `AVL Conflict`).

| Type string | Trigger | predictable | becameUnpredictable | Description | Req. |
|---|---|---|---|---|---|
| `Predictable` | vehicle matched to a block, route or auto assignment | true | false | `Vehicle successfully matched to {block\|route} assignment and is now predictable.` | MATCH-070 |
| `No match` | more than the allowed number of consecutive bad matches | false | was predictable | `Vehicle had {n} bad spatial matches in a row and so was made unpredictable.` | MATCH-030 |
| `No match` | schedule adherence out of bounds | false | was predictable | `Vehicle had schedule adherence of {adherence} which is beyond acceptable limits. Therefore vehicle made unpredictable.` | MATCH-045 |
| `No progress` | travelled too little over the no-progress interval | false | was predictable | see MATCH-035 | MATCH-035 |
| `Delayed` | travelled too little over the delay interval, and was not already delayed | true | false | see MATCH-040 | MATCH-040 |
| `Not leaving terminal` | at a wait stop later than allowed after scheduled departure | true | false | see MATCH-045 | MATCH-045 |
| `End of block` | match at the last stop of the block | false | was predictable | `Block assignment {blockId} ended for vehicle so it was made unpredictable.` | MATCH-090 |
| `Assignment Changed` | predictable vehicle got a different valid assignment | false | was predictable | `For vehicleId={id} the vehicle assignment is being changed to assignmentId={old id}` | MATCH-050 |
| `Assignment Changed` | too many invalid assignments in a row | false | was predictable | see MATCH-081 | MATCH-081 |
| `Assignment Grabbed` | another vehicle was matched to this vehicle's block | false | was predictable | see MATCH-075 | MATCH-075 |
| `AVL Conflict` | new match is far from the AVL location | true | false | see MATCH-072 | MATCH-072 |
| `Timeout` | no AVL report for too long (three description forms) | false | was predictable | see MATCH-404, MATCH-405, MATCH-406 | MATCH-407 |

`{adherence}` is the temporal difference's string form (MATCH-207). The event
types `Left terminal early`, `Left terminal late` and `Prediction variation`
exist but are emitted by other sections.
*Source: `db/structs/VehicleEvent.java` (the type-string constants);
`core/AvlProcessor.java` `updateVehicleStateFromAssignment()`,
`matchNewFixForPredictableVehicle()`, `verifyRealTimeSchAdh()`,
`handleIfVehicleNotMakingProgress()`, `handlePossibleVehicleDelay()`,
`handlePossibleEndOfBlock()`, `matchVehicleToAssignment()`,
`handlePredictableVehicleWithoutAvlAssignment()`,
`unassignOtherVehiclesFromBlock()`, `logConflictingSpatialAssigment()`;
`core/TimeoutHandlerModule.java`.*

### 3.8 Spatial matching

Spatial matching scans segments in travel order and emits a candidate wherever
the distance from the AVL location to the route geometry reaches a *local
minimum* that is close enough and whose heading is acceptable. A route that
loops or doubles back therefore yields several candidates for one location;
temporal matching (3.11) picks among them. Layover stops are also emitted as
candidates under looser rules, because a vehicle on layover need not be on the
route geometry.

**[MATCH-100]** (Core) There are two *matching types*, in this order:
`STANDARD_MATCHING` and `AUTO_ASSIGNING_MATCHING`. The type only affects the
maximum allowed distance from a segment (MATCH-104).
*Source: `core/SpatialMatcher.java` `MatchingType`.*

**[MATCH-101]** (Core) **The per-segment step.** A scan keeps four pieces of
state, fresh for every scan: `previousDistance` (initially +∞), `pending`
(a candidate that might turn out to be a local minimum; initially none),
`startOfSearch` (a spatial match, or none) and `smallest` (for logging only).
For each segment visited, with indices `I` (trip, stop path, segment), the step
MUST do, in order:

1. `d =` distance from the AVL location to the segment (see
   `03-utilities.md`, distance from a location to a segment: the perpendicular
   distance if the perpendicular falls within the segment, else the distance to
   the nearer end point).
2. `a =` distance along the segment of the closest point, clamped to
   `[0, segment length]`; 0 for a zero-length segment.
3. `layover = I.isLayover()` — the segment is the last segment of a stop path
   whose stop is a layover stop (MATCH-186).
4. If `startOfSearch` is set:
   - If `I` is before `startOfSearch`'s indices (MATCH-183) and
     `startOfSearch` is not on the last stop path of its trip: log an error and
     skip this segment entirely (no state is updated).
   - Else if `I` equals `startOfSearch`'s indices and
     `a < startOfSearch.distanceAlongSegment`: set
     `a = startOfSearch.distanceAlongSegment` and set `pending` to none. `d` is
     left unchanged.
5. If `layover`: set `a =` the segment's length (the match is placed at the
   stop itself).
6. Build candidate `c = (AVL time, block, I, distanceToSegment = d, distanceAlongSegment = a)`.
7. If `d < previousDistance` (strictly closer than the previous segment):
   if the heading is acceptable (MATCH-103) **and** `d <` the maximum allowed
   distance (MATCH-104), set `pending = c`. Otherwise leave `pending` as it
   was.
8. Else (not closer): if `pending` is set, append it to the result list and
   clear it.
9. Set `previousDistance = d`.
10. If `layover` and the AVL location is within the allowable distance of the
    layover (MATCH-105): append `c` to the result list, regardless of heading,
    of the maximum distance and of whether it is a local minimum.
11. If `smallest` is none or `d < smallest.distanceToSegment`, set
    `smallest = c`.

After the last segment of a scan, if `pending` is set it MUST be appended to
the result list.
*Source: `core/SpatialMatcher.java` `processPossiblePotentialMatch()`, `getSpatialMatchesForTrip()`.*

Notes that follow from the steps and that a reimplementation must preserve:

- A run of segments each closer than the last keeps only the closest as
  `pending`; it is emitted when the distance stops decreasing or the scan ends.
- Equal distances count as "not closer" (step 7 uses strict `<`), so a pending
  candidate is emitted when the next segment is exactly as far.
- The "previous distance" carries across stop-path and trip boundaries within
  one scan.
- A layover segment can be emitted twice: once by step 10 and once as the
  pending local minimum. The result list is in emission order and may contain
  such duplicates.

**[MATCH-103]** (Core) **Heading check.** The vehicle heading is the report's
heading, or "no heading" (NaN) when the report has no heading or when it has a
speed and that speed is below `transitclock.avl.minSpeedForValidHeading`
(double, default 1.5, m/s). With no heading the check passes. Otherwise let
`delta = |vehicleHeading − segmentHeading|`, reduce it by 360 while it exceeds
360, and replace it by `360 − delta` if it exceeds 180. The check passes when
`delta < transitclock.core.maxHeadingOffsetFromSegment` (float, default 360.0,
degrees).
*Source: `utils/Geo.java` `headingOK()`; `db/structs/AvlReport.java` `getHeading()`.*

> **Quirk.** With the default of 360 the heading check always passes, because
> `delta` is at most 180. Heading only influences matching when an agency
> lowers the parameter.

**[MATCH-104]** (Core) **Maximum allowed distance from a segment**, in order of
precedence:

1. the stop path's own maximum distance, if set (the `max_distance` extension
   column of `stop_times.txt`; see `04-gtfs-import.md`) — for both matching
   types;
2. for `AUTO_ASSIGNING_MATCHING`:
   `transitclock.core.maxDistanceFromSegmentForAutoAssigning` (double, default
   60.0, metres);
3. for `STANDARD_MATCHING`: the route's maximum distance if set (the
   `max_distance` extension column of `routes.txt`), else
   `transitclock.core.maxDistanceFromSegment` (double, default 60.0, metres).

The comparison is strict: a location exactly at the limit does not match.
*Source: `core/SpatialMatcher.java` `getMaxAllowableDistanceFromSegment()` (both overloads).*

**[MATCH-105]** (Core) **Allowable distance of a layover.** For indices `I`
that are a layover (MATCH-186):

- If there is no previous stop path (the layover is the first stop of the
  block; MATCH-188): always within the allowable distance. This is what lets a
  vehicle deadheading from the garage match the first trip of its block from
  anywhere.
- Otherwise let `L` be the location of the layover stop (end of the stop
  path), `P` the location of the previous stop (end of the previous stop path,
  normally the last stop of the previous trip), and
  `allowable = max(1.5 × distance(L, P), transitclock.core.layoverDistance)`
  (double, default 2000.0, metres). Within the allowable distance when
  `distance(AVL location, L) < allowable`.

*Source: `core/SpatialMatcher.java` `withinAllowableDistanceOfLayover()`.*

**[MATCH-108]** (Core) **Scanning one trip.** The candidates for one trip are
obtained by a fresh scan (no `startOfSearch`) that starts at
(trip, stop path 0, segment 0) and applies MATCH-101 to each segment, advancing
with `increment(AVL time)` (MATCH-180) until the indices are again at the
beginning of a trip (stop path 0, segment 0), then flushing `pending`.
*Source: `core/SpatialMatcher.java` `getSpatialMatchesForTrip()`.*

**[MATCH-110]** (Core) **Candidates for a new assignment.** Given a report, a
block, a list of trips to investigate (in block order) and a matching type:

1. If the trip list is null or empty, return an empty list.
2. For each trip, in order:
   - If no earlier trip in the list had the same trip-pattern ID: scan the
     trip (MATCH-108) and append its candidates.
   - Otherwise: do not scan again. Take a snapshot of the result list so far,
     find in it the first run of consecutive candidates that have this
     trip-pattern ID and all belong to one trip, and append a copy of each,
     re-targeted to the current trip (MATCH-111).
3. Apply the end-of-block filter (MATCH-116).

The result is never null.
*Source: `core/SpatialMatcher.java` `getSpatialMatches(AvlReport, Block, List<Trip>, MatchingType)`.*

**[MATCH-111]** (Core) Re-targeting a candidate to another trip of the same
trip pattern keeps the AVL time, stop-path index, segment index,
`distanceToSegment` and `distanceAlongSegment`; replaces the block and trip
index with those of the new trip; rebuilds `atStop` with the new block and trip
index (keeping the at-stop stop-path index); and keeps the computed location.
*Source: `core/SpatialMatch.java` `SpatialMatch(SpatialMatch, Trip)`.*

> **Quirk.** The layover decision of MATCH-105 is made for the first trip with
> the pattern and inherited by the copies. A first-trip-of-block layover is
> always allowed (deadheading), so later trips of the same pattern inherit a
> layover candidate even when the vehicle is farther from the layover than
> MATCH-105 would allow for them — and conversely. A reimplementation that
> evaluates MATCH-105 per trip will produce different candidates.

**[MATCH-116]** (Core) **End-of-block filter.** For a block with a schedule,
remove every candidate that is on the last trip of the block and within
`transitclock.core.distanceFromEndOfBlockForInitialMatching` (double, default
250.0, metres) of the end of that trip (MATCH-159). This keeps a vehicle that
has just finished its block from being matched to it again. No-schedule blocks
are not filtered.
*Source: `core/SpatialMatcher.java` `getSpatialMatches(AvlReport, Block, List<Trip>, MatchingType)`; `db/structs/Block.java` `nearEndOfBlock()`.*

**[MATCH-118]** (Extended) **Candidates for auto-assignment** are the
candidates of MATCH-110 with matching type `AUTO_ASSIGNING_MATCHING`, minus
every candidate that is a layover (MATCH-152), unless
`transitclock.core.spatialMatchToLayoversAllowedForAutoAssignment` (boolean,
default false) is true.
*Source: `core/SpatialMatcher.java` `getSpatialMatchesForAutoAssigning()`.*

**[MATCH-120]** (Core) **Candidates for a vehicle that already has a match.**
Let `prev` be the current match, `report` the current report and `prevReport`
the previous successfully matched report (MATCH-346).

1. `dt = report.time − prevReport.time` (milliseconds).
2. Search distance:
   - if the stop path of `prev` has a maximum speed set (the `max_speed`
     extension column of `stop_times.txt`):
     `search = maxSpeed × dt / 1000`;
   - otherwise `search = transitclock.avl.maxSpeed × 1.2 × dt / 1000 + 200.0`
     (`transitclock.avl.maxSpeed`: double, default 31.3, m/s).
3. `searched = −prev.distanceAlongSegment`.
4. Start a scan with `startOfSearch = prev` at `prev`'s indices. While **all**
   of the following hold, apply MATCH-101 to the current segment with matching
   type `STANDARD_MATCHING`, add the segment's length to `searched`, and
   advance with `increment(report.time)`:
   - the indices are not past the end of the block (MATCH-185, evaluated with
     the report time);
   - the vehicle's current match is a layover (MATCH-152), **or**
     `searched < search`;
   - `|stopPathIndex − prev.stopPathIndex| ≤ transitclock.avl.maxStopPathsAhead`
     (int, default 999).
5. Flush `pending`.
6. **End-of-block candidate.** If the block has a schedule, `prev` is on the
   last trip of the block, and `prev` is within
   `transitclock.core.distanceFromLastStopForEndMatching` (double, default
   250.0, metres) of the end of that trip (MATCH-159): append a synthesized
   candidate at the very end of the block — last stop path of `prev`'s trip,
   its last segment, `distanceAlongSegment =` that segment's length,
   `distanceToSegment = NaN`.

The result is never null. If it is empty a warning is logged with the closest
segment seen.
*Source: `core/SpatialMatcher.java` `getSpatialMatches(VehicleState)`.*

Consequences that a reimplementation must preserve:

- **There is no look-back.** The search starts at the segment of the previous
  match. A location that projects earlier on that same segment is pulled
  forward to the previous match's distance (MATCH-101 step 4); earlier
  segments are never examined. A vehicle can therefore never be matched behind
  its previous match on a block with a schedule.
- The first segment examined always counts as "closer" (previous distance is
  +∞).
- While the vehicle is at a layover the distance limit is not applied and the
  scan continues to the end of the block (bounded only by
  `maxStopPathsAhead`, which compares stop-path indices without regard to the
  trip and so rarely stops the scan).
- The synthesized end-of-block candidate is appended last and is always
  `atStop` the final stop, so if the temporal matcher selects it the
  end-of-block check (MATCH-090) fires.

> **Quirk.** The source comment says "30% more than the max speed"; the code
> multiplies by 1.2. The per-stop-path `max_speed` override has neither the
> multiplier nor the 200 m allowance.

> **Quirk.** On a no-schedule block the scan wraps from the last stop path back
> to stop path 0 of the same trip (MATCH-180). After the wrap the indices are
> "before" the start of the search, so MATCH-101 step 4 skips those segments
> unless the previous match was on the last stop path of the trip.

**[MATCH-130]** (Core) **A match that cannot be trusted for lack of heading.**
`problemMatchDueToLackOfHeadingInfo(match, state, type)` returns:

1. false if `match` is none;
2. false if the match is a layover (MATCH-152);
3. false if the current report has a heading (MATCH-103, including the
   minimum-speed rule);
4. true if there is no earlier report in the AVL history that is more than
   `transitclock.core.distanceBetweenAvlsForInitialMatchingWithoutHeading`
   (double, default 100.0, metres) from the current one and at most 20 minutes
   older (MATCH-348);
5. otherwise scan the match's trip (MATCH-108) for that earlier report with the
   same matching type and take the first candidate that is not a layover; true
   if there is none;
6. false if that earlier candidate is at or before `match`
   (`lessThanOrEqualTo`, MATCH-162) — the vehicle moved forward along the
   trip; otherwise true.

*Source: `core/SpatialMatcher.java` `problemMatchDueToLackOfHeadingInfo()`.*

The effect: a feed without headings needs two reports more than 100 m apart
before a vehicle can be matched to the middle of a trip; a layover match needs
only one.

### 3.9 The spatial match and its navigation helpers

**[MATCH-150]** (Core) **At-stop determination.** When a spatial match is
constructed its `atStop` value is computed once:

1. If the stop of the match's stop path is a layover stop (the stop-path flag
   itself, even on a no-schedule block), **or** the distance remaining in the
   stop path (MATCH-155) is less than `transitclock.core.beforeStopDistance`
   (double, default 50.0, metres): `atStop =` (block, trip index, stop-path
   index) of the match — the vehicle is at the stop at the *end* of its stop
   path.
2. Otherwise step back one stop path (MATCH-182). If that does not go before
   the beginning of the block and the distance along the match's stop path
   (MATCH-154) is less than `transitclock.core.afterStopDistance` (double,
   default 50.0, metres): `atStop =` the previous stop path's (block, trip
   index, stop-path index) — the vehicle is just *past* that stop.
3. Otherwise `atStop` is none.

Rule 1 takes precedence over rule 2. Comparisons are strict.
*Source: `core/SpatialMatch.java` `atStop()`.*

**[MATCH-151]** (Core) Derived predicates on a match with `atStop` set:
`atEndOfPathStop` is true when `atStop` names the match's own trip and stop
path; `atBeginningOfPathStop` is true when `atStop` names the match's trip but
a different stop path. `getAtEndStop()` returns `atStop` when its stop-path
index equals the match's, else none; `getAtBeginningStop()` is the complement.
`isAtStop(tripIndex, stopPathIndex)` is true when `atStop` names exactly that
stop of the block.
*Source: `core/SpatialMatch.java`.*

> **Quirk.** `atBeginningOfPathStop` requires the same trip index, so a match
> just past the last stop of the *previous trip* (on stop path 0 of the next
> trip) has `atStop` set but is neither "at end of path stop" nor "at beginning
> of path stop". `getAtBeginningStop()` compares only stop-path indices and
> does return it.

**[MATCH-152]** (Core) A match *is a layover* when its block has a schedule and
its stop path's stop is a layover stop. On a no-schedule block it is never a
layover. A match *is a wait stop* when its stop path's stop is a wait stop.
*Source: `core/SpatialMatch.java` `isLayover()`, `isWaitStop()`.*

**[MATCH-153]** (Core) `getScheduledWaitStopTimeSecs()` returns the scheduled
departure time (seconds into day) of the match's stop, or −1 if the stop has no
schedule time or any error occurs. `getScheduledWaitStopTime()` converts that
to an epoch time near the match's AVL time (`Time.getEpochTime(secs, avlTime)`,
see `03-utilities.md`), or returns −1 if the seconds value is negative.
*Source: `core/SpatialMatch.java`.*

**[MATCH-154]** (Core) `getDistanceAlongStopPath()` = the sum of the lengths of
the segments before the match's segment, plus `distanceAlongSegment`.
*Source: `core/SpatialMatch.java`.*

**[MATCH-155]** (Core) `getDistanceRemainingInStopPath()` = the sum of the
lengths of the match's segment and all later segments of the stop path, minus
`distanceAlongSegment`.
*Source: `core/SpatialMatch.java`.*

**[MATCH-157]** (Core) `distanceFromBeginningOfTrip()` = the sum of the lengths
of stop paths 1 … `stopPathIndex − 1`, plus `getDistanceAlongStopPath()` when
`stopPathIndex ≠ 0`. Stop path 0 contributes nothing: any match on stop path 0
is at distance 0. A trip's length (`Trip.getLength()`) likewise sums stop paths
1 … last.
*Source: `core/SpatialMatch.java` `distanceFromBeginningOfTrip()`; `db/structs/TripPattern.java` `getLength()`.*

**[MATCH-158]** (Core) `awayFromTerminals(x)` is false when
`distanceFromBeginningOfTrip() < x` or
`tripLength − distanceFromBeginningOfTrip() < x`; otherwise true.
*Source: `core/SpatialMatch.java`.*

**[MATCH-159]** (Core) `withinDistanceOfEndOfTrip(x)` is
`tripLength − distanceFromBeginningOfTrip() < x`. `isLastTripOfBlock()` is
`tripIndex == number of trips − 1`.
*Source: `core/SpatialMatch.java`.*

**[MATCH-160]** (Core) `a.distanceBetweenMatches(b)` =
(sum of the full lengths of the stop paths from `a`'s stop path up to but not
including `b`'s, walking forward with MATCH-181 while the walker
`isEarlierStopPathThan` `b`, MATCH-184) − `a.getDistanceAlongStopPath()` +
`b.getDistanceAlongStopPath()`.
*Source: `core/SpatialMatch.java` `distanceBetweenMatches()`.*

**[MATCH-161]** (Core) `a.traversedWaitStop(b)` is true when `a.atStop` is a
wait stop, or `b.atStop` is a wait stop, or any stop path from `a`'s up to but
not including `b`'s (same walk as MATCH-160) is a wait stop.
*Source: `core/SpatialMatch.java` `traversedWaitStop()`.*

**[MATCH-162]** (Core) Ordering of matches: compare trip index, then stop-path
index, then segment index, then `distanceAlongSegment`. `lessThan` is strict;
`lessThanOrEqualTo` also accepts equality.
*Source: `core/SpatialMatch.java`.*

**[MATCH-163]** (Core) `numberStopsBetweenMatches(m1, m2)` =
`m2.stopPathIndex − m1.stopPathIndex +` the sum of the number of stop paths of
every trip with index from `m1.tripIndex` (inclusive) to `m2.tripIndex`
(exclusive).
*Source: `core/SpatialMatch.java`.*

**[MATCH-165]** (Core) Derived matches. Each returns a new match; the original
is immutable. "Copy at indices `J`, distance `x`" keeps the original's AVL
time, block, `distanceToSegment` and `atStop`, and recomputes the location.

| Helper | Result |
|---|---|
| `getMatchAdjustedToEndOfPath()` | Requires `atStop`; else logs an error and returns none. If not `atEndOfPathStop`, step back one stop path. Copy at the last segment of that stop path, distance = that segment's length. |
| `getMatchAdjustedToBeginningOfPath()` | Requires `atStop`; else error and none. If not `atBeginningOfPathStop`, step forward one stop path (MATCH-181, system time). Copy at segment 0, distance 0. |
| `getMatchBeforeStopIfAtStop()` | If `atBeginningOfPathStop`: copy at the last segment of the previous stop path, distance = that segment's length. Otherwise the match itself. |
| `getMatchAtJustBeforeNextStop()` | If `atEndOfPathStop`, first move to segment 0 of the next stop path. Then a **new** match (AVL time 0, `distanceToSegment` NaN) at the last segment of that stop path, distance = that segment's length. |
| `getMatchAtPreviousStop()` | Start from `getMatchBeforeStopIfAtStop()`, step back one stop path. None if that goes before the beginning of the block. Else a new match (AVL time 0, `distanceToSegment` NaN) at the last segment of that stop path, distance = that segment's length. |
| `getMatchAtNextStopWithScheduleTime()` | Starting at the match's own stop-path index and going to the end of the trip, the first stop whose schedule time (departure, else arrival) is set. None if there is none in this trip. Else a copy at the last segment of that stop path, distance = that segment's length. |
| `getIndicesForDistanceBeforeMatch(x)` | Walk segments backwards (MATCH-182) accumulating `distanceAlongSegment` then full segment lengths until at least `x` has been covered; none if the walk goes before the beginning of the block. |

`getSegmentVector()` returns the **last** segment of the match's stop path, not
the segment the match is on.
*Source: `core/SpatialMatch.java`.*

**[MATCH-166]** (Core) A temporal match is a spatial match plus one temporal
difference; it is otherwise identical and immutable.
*Source: `core/TemporalMatch.java`.*

### 3.10 Indices

**[MATCH-180]** (Core) `increment(epochTime)` advances to the next segment. If
that passes the last segment of the stop path, the segment index becomes 0 and
the stop-path index advances. If that passes the last stop path of the trip,
the stop-path index becomes 0 and: for a block with a schedule the trip index
advances by one (possibly to one past the last trip); for a no-schedule block
the trip index advances only if the time of day of `epochTime` is greater than
the trip's end time, otherwise it stays, so the vehicle loops on the same trip.
*Source: `core/Indices.java` `increment()`.*

**[MATCH-181]** (Core) `incrementStopPath(timeOfDaySecs)` advances the
stop-path index with the same trip roll-over rule as MATCH-180 and always sets
the segment index to 0. The overload taking an epoch time converts it to time
of day (only needed for no-schedule blocks); the overload with no argument uses
the system time.
*Source: `core/Indices.java` `incrementStopPath()`.*

**[MATCH-182]** (Core) `decrement()` moves to the previous segment;
`decrementStopPath()` moves to the last segment of the previous stop path.
Going before stop path 0: for a block with a schedule the trip index decreases
by one and, if it is still ≥ 0, the stop-path index becomes the last stop path
of that trip; for a no-schedule block the trip index is unchanged and the
stop-path index wraps to the last stop path of the same trip. A trip index of
−1 means "before the beginning of the block" (`beforeBeginningOfBlock()`).
*Source: `core/Indices.java` `decrement()`, `decrementStopPath()`.*

**[MATCH-183]** (Core) `lessThan(other)` compares trip index, then stop-path
index, then segment index, strictly. `equals` requires the same block and all
three indices equal. `equalStopPath` requires the same block, trip index and
stop-path index and ignores the segment index.
*Source: `core/Indices.java`.*

**[MATCH-184]** (Core) `isEarlierStopPathThan(other)`: for a block with a
schedule, compare trip index then stop-path index, strictly; for a no-schedule
block, compare **only** the stop-path indices (`this.stopPathIndex < other.stopPathIndex`).
*Source: `core/Indices.java`.*

**[MATCH-185]** (Core) `pastEndOfBlock(epochTime)` is true when the trip index
is out of range. For a no-schedule trip it is otherwise true when the time of
day of `epochTime` is greater than the trip's end time. For a trip with a
schedule it is otherwise false.
*Source: `core/Indices.java` `pastEndOfBlock()`.*

**[MATCH-186]** (Core) Position predicates: `atBeginningOfTrip()` — stop-path
index 0 and segment index 0; `atEndOfTrip()` — on the last stop path of the
trip (any segment); `atEndOfStopPath()` — on the last segment of the stop path;
`atEndOfBlock()` — last trip, last stop path, last segment; `isLayover()` —
`atEndOfStopPath()` and the stop is a layover stop (**without** the
no-schedule exception of MATCH-152); `isWaitStop()` — the stop is a wait stop.
*Source: `core/Indices.java`.*

**[MATCH-188]** (Core) `getPreviousStopPath()` returns the stop path before the
current one, crossing into the previous trip when needed, or none when that
would go before the first trip of a block with a schedule. On a no-schedule
block it wraps to the last stop path of the same trip and so is never none.
*Source: `core/Indices.java` `getPreviousStopPath()`.*

**[MATCH-189]** (Core) Constructing indices for a block MUST fail (index out of
bounds) when the trip, stop-path or segment index does not exist in the block.
Indices constructed from an existing spatial match are not re-validated.
*Source: `core/Indices.java` constructors.*

### 3.11 Temporal difference and temporal matching

**[MATCH-200]** (Core) A temporal difference holds one signed 32-bit integer of
milliseconds, `d`. Positive = early (ahead of expectation); zero = on time;
negative = late. Constructing it from a 64-bit value narrows to 32 bits (Java
`(int)` cast: values outside the 32-bit range wrap). `early()` and
`getTemporalDifference()` both return `d`.
*Source: `core/TemporalDifference.java`.*

**[MATCH-201]** (Core) **Score.** Being early is penalised relative to being
late by `transitclock.core.earlyToLateRatio` (double, default 3.0):

```
score(d) = round(d × earlyToLateRatio)   if d > 0     (round half up, then to 32-bit int)
         = −d                            if d ≤ 0
```

`a.betterThan(b)` is `score(a) < score(b)`; `a.betterThanOrEqualTo(b)` is
`score(a) ≤ score(b)`. Both return true when `b` is none.
*Source: `core/TemporalDifference.java` `temporalDifferenceAbsoluteValue()`, `betterThan()`, `betterThanOrEqualTo()`.*

With the default ratio, 60 s late (score 60 000) is better than 60 s early
(score 180 000) and equal to 20 s early.

**[MATCH-202]** (Core) `addTime(latenessMsec)` worsens the difference: if
`d < 0`, `d = d − latenessMsec`; otherwise
`d = truncate(d + latenessMsec / earlyToLateRatio)` (floating-point division,
truncation toward zero). In both cases the score increases by `latenessMsec`
(up to truncation).
*Source: `core/TemporalDifference.java` `addTime()`.*

**[MATCH-203]** (Core) `isEarlierThan(s)` is `d > s × 1000`; `isLaterThan(s)`
is `−d > s × 1000`; both strict, with the product computed in 64 bits.
`isWithinBounds(earlySecs, lateSecs)` is
`not isEarlierThan(earlySecs) and not isLaterThan(lateSecs)` — the bounds
themselves are **inside**.
*Source: `core/TemporalDifference.java`.*

**[MATCH-204]** (Core) The no-argument `isWithinBounds()` is
`d < transitclock.core.allowableEarlySeconds × 1000 and −d < transitclock.core.allowableLateSeconds × 1000`
(ints, defaults 900 and 5400, seconds) — the bounds themselves are
**outside**.
*Source: `core/TemporalDifference.java` `isWithinBounds()`.*

**[MATCH-205]** (Core) `isWithinBoundsForInitialMatching()` is
`d < transitclock.core.allowableEarlySecondsForInitialMatching × 1000 and −d < transitclock.core.allowableLateSecondsForInitialMatching × 1000`
(ints, defaults 600 and 1200, seconds) — bounds outside.
*Source: `core/TemporalDifference.java`.*

**[MATCH-207]** (Core) The string form is `Time.elapsedTimeStr(d)` followed by
`" (early)"` when `d > 0`, `" (ontime)"` when `d = 0`, `" (late)"` when
`d < 0`. It appears in event descriptions and in the persisted vehicle state.
*Source: `core/TemporalDifference.java` `toString()`.*

**[MATCH-210]** (Core) **Best temporal match compared to the schedule** (used
for every new assignment). Given the report and a list of spatial candidates:

1. If the list has exactly one candidate and its trip is a no-schedule trip,
   return it with temporal difference 0.
2. For each candidate at list position `i`, compute `td` with MATCH-211,
   passing `isFirst = (i == 0)`. Keep the candidate if `td` is not none and
   either nothing is kept yet or `td.betterThan(kept td)` (strict: on equal
   scores the earlier candidate in the list wins).
3. Return the kept candidate with its `td`, or none.

*Source: `core/TemporalMatcher.java` `getBestTemporalMatchComparedToSchedule()`.*

**[MATCH-211]** (Core) **How far off the schedule a candidate is.**

1. If the candidate's trip is a no-schedule trip, return 0.
2. `travel =` expected travel time (MATCH-240) from the very beginning of the
   candidate's trip (stop path 0, segment 0, distance 0) to the candidate,
   using the trip's scheduled start time as the time of day.
3. `expected = trip.startTime × 1000 + travel` (milliseconds into day).
4. `early = expected − (AVL time of day in milliseconds)`.
5. Among `early`, `early − 86 400 000` and `early + 86 400 000`, take the one
   with the best score: start with `early`; replace it by the "minus a day"
   value if that is strictly better; then replace by the "plus a day" value if
   that is strictly better than the current choice. This handles trips that
   start before or run past midnight.
6. If the result is not within the bounds for initial matching (MATCH-205),
   return none.
7. If the candidate is a layover (MATCH-152) and `isFirst` is false, apply
   `addTime(allowableLateSecondsForInitialMatching × 1000)` to the result.
8. Return the result.

*Source: `core/TemporalMatcher.java` `determineHowFarOffScheduledTime()`.*

Step 7 makes a mid-trip candidate beat a layover candidate when the system is
started while vehicles are already running; the first candidate in the list is
exempt so that a vehicle waiting at the first layover of its block is still
matched there. The penalty is applied after the bounds check, so it never
causes a rejection.

**[MATCH-220]** (Core) **Best temporal match for a vehicle that already has a
match.** Let `prev` be the current match, `prevTime` the time of the previous
successfully matched report (MATCH-346) and `elapsed = report.time − prevTime`.

1. If the list has exactly one candidate and its trip is a no-schedule trip,
   return it with temporal difference 0.
2. `best =` none. For each candidate `c` in list order:
   - a. If `c` is a problematic layover (MATCH-222), skip it.
   - b. `expected =` expected travel time (MATCH-240) from `prev` to `c`, using
     the time of day of `prevTime`.
   - c. If `c` is a layover and is not on the same stop path as `prev`:
     `expected +=` the crow-flies travel time (MATCH-232) from the end of the
     stop path before `c`'s (the last stop of the previous trip) to the AVL
     location; 0 if there is no previous stop.
   - d. If `c` is not a layover, or `elapsed ≤ expected`:
     `td = expected − elapsed`. Otherwise (a layover the vehicle had time to
     reach) `td` is given by MATCH-221.
   - e. If `expected > 120 000` and `td` is not within bounds (MATCH-204),
     `td =` none.
   - f. If `c` is better than `best` (MATCH-223), set `best = (c, td)`.
     Otherwise, if `best` is already set, stop examining candidates.
3. Return `best`.

*Source: `core/TemporalMatcher.java` `getBestTemporalMatch()`.*

Notes: the search is greedy — once a candidate has been accepted, the first
later candidate that is not better ends the search. Step e only rejects
candidates whose expected travel time exceeds two minutes; short hops are never
rejected for being temporally implausible.

> **Quirk.** The Java also computes the expected travel time *backward* (from
> the candidate to `prev`) and discards it. The only observable effect is an
> error-level log line from MATCH-240 step 1 for each candidate ahead of the
> previous match. A reimplementation should not compute it.

**[MATCH-221]** (Core) **Layover the vehicle had time to reach.** If
`expected == 0` (the vehicle was already at this layover): let
`dep = Time.getEpochTime(c.getScheduledWaitStopTimeSecs(), report.time)` — the
seconds-into-day value of MATCH-153 converted to an epoch time near the AVL
time of the report being processed (`03-utilities.md`). If
`report.time > dep` (strictly), `td = dep − report.time` (negative: the
vehicle should have left and is late). Otherwise `td = 0`. If `expected ≠ 0`,
`td = 0`.
*Source: `core/TemporalMatcher.java` `temporalDifferenceForSpecialLayover()`.*

> **Quirk.** This rule calls the seconds function and converts the result
> itself. It does not use `getScheduledWaitStopTime()`, so the "−1 means no
> scheduled time" case of MATCH-153 is **not** tested here: for a layover stop
> without a scheduled departure time, `dep` is `getEpochTime(−1, report.time)`.
> By UTIL-067 of `03-utilities.md` that is 23:59:59 of the day before the
> report's calendar day when the report's time of day is 19:59:59 or earlier
> (so `td = dep − report.time`, a large negative number), and 23:59:59 of the
> report's own day when it is later (so `td = 0`). Import sets the layover
> flag only on a stop that has a departure time (`04-gtfs-import.md`), so the
> case is not expected with consistent data.

**[MATCH-222]** (Core) **Problematic layover.** Candidate `c` at list position
`i` is skipped when all of these hold:

1. `prev` (the vehicle's current match) is a layover;
2. `c` is on the same stop path as `prev` (same trip index and stop-path
   index);
3. the AVL time is at or after the layover's scheduled departure:
   `c.avlTime ≥ c.getScheduledWaitStopTime()` (MATCH-153; when that function
   returns −1 the test is true);
4. it is **not** the case that
   `c.distanceToSegment ≤ prev.distanceToSegment`;
5. some candidate after position `i` is not a layover.

Condition 4 MUST be written as the negation of `≤`, not as `>`. The two differ
when either distance is NaN: `NaN ≤ x` and `x ≤ NaN` are both false, so
condition 4 **holds** whenever either `distanceToSegment` is NaN. For two
ordinary numbers it means the vehicle is farther from the layover's segment
than it was (it is moving away). The rule stops a vehicle that has left a
layover from being held at it while a real on-route candidate exists.
*Source: `core/TemporalMatcher.java` `isProblematicLayover()`.*

**[MATCH-223]** (Core) **Is the current candidate better?** With candidate `c`
and its `td`:

1. false if `td` is none;
2. true if `best` is none;
3. true if `td.betterThanOrEqualTo(best.td)` (ties go to the **later**
   candidate);
4. otherwise true only for an *early departure*: `best` is a layover, and
   `c.distanceFromBeginningOfTrip() > transitclock.core.distanceFromLayoverForEarlyDeparture`
   (double, default 180.0, metres), and
   `0 ≤ td.early() < transitclock.core.allowableEarlyTimeForEarlyDepartureSecs × 1000`
   (int, default 300, seconds).

*Source: `core/TemporalMatcher.java` `currentMatchIsBetter()`.*

**[MATCH-230]** (Core) **Deadhead fallback.** Given the report and the list of
currently active trips, return the first trip (in list order) for which all of
these hold, or none:

1. `tripStart = trip.startTime × 1000`; `now =` the AVL time of day in
   milliseconds, shifted by ±24 h if that brings it closer to `tripStart`
   (`Time.getMsecsIntoDay(date, reference)`, see `03-utilities.md`);
2. `now < tripStart` (the trip has not started);
3. the crow-flies travel time (MATCH-232) from the AVL location to the end of
   the trip's stop path 0 is strictly less than `tripStart − now`.

*Source: `core/TemporalMatcher.java` `matchToLayoverStopEvenIfOffRoute()`, `canDeadheadToBeginningOfTripInTime()`.*

**[MATCH-232]** (Core) **Crow-flies travel time** for a straight-line distance
`x` metres:

```
short = min(x, S)            S = transitclock.core.deadheadingShortVersusLongDistance (float, default 1000.0, m)
long  = max(x − S, 0)
secs  = short / transitclock.core.shortDistanceDeadheadingSpeed   (float, default 4.0, m/s)
      + long  / transitclock.core.longDistanceDeadheadingSpeed    (float, default 10.0, m/s)
result = truncate(secs × 1000)   milliseconds
```

*Source: `core/TravelTimes.java` `travelTimeAsTheCrowFlies()`, `travelTimeFromLayoverArrivalToNewLoc()`.*

### 3.12 Expected travel time between two matches

Temporal matching and schedule adherence both rest on one function. The travel
time data it reads (per stop path: a list of equal-length *travel-time
segments* each with a time in milliseconds, plus a stop time in milliseconds)
is owned by `09-travel-times-and-prediction-accuracy.md`.

**[MATCH-238]** (Core) **Position of a match within a stop path's travel
times.** With `n` travel-time segments for the stop path:
`segLen = stopPathLength / n`;
`idx = truncate(distanceAlongStopPath / segLen)`, capped at `n − 1`;
`frac = (distanceAlongStopPath − idx × segLen) / segLen`.

- time *from the match to the end of the stop path* =
  `truncate(t[idx] × (1 − frac)) + t[idx+1] + … + t[n−1]`;
- time *from the beginning of the stop path to the match* =
  `t[0] + … + t[idx−1] + truncate(t[idx] × frac)`.

Neither includes the stop time.
*Source: `core/TravelTimes.java` `travelTimeInfoForPartialPath()`, `expectedTravelTimeFromMatchToEndOfStopPath()`, `expectedTravelTimeFromBeginningOfStopPathToMatch()`.*

> **Porting note.** For a zero-length stop path (possible for stop path 0)
> `segLen` is 0 and the divisions give NaN. Java converts NaN to the integer 0,
> so `idx = 0` and both partial terms are 0: the time to the end of the stop
> path is `t[1] + … + t[n−1]` and the time from the beginning is 0. In Go the
> conversion of NaN to an integer is implementation-defined; test for a
> zero-length stop path explicitly.

> **Porting note.** *A match at the exact end of a stop path.* Here
> `distanceAlongStopPath` equals `stopPathLength` up to floating-point error,
> `idx` is capped at `n − 1`, and `frac` is 1 or a hair below or above 1,
> depending on how `segLen = stopPathLength / n` rounded. Truncation toward
> zero then gives:
>
> | `frac` | to end of stop path | from beginning of stop path |
> |---|---|---|
> | exactly 1 or just above | 0 | the full sum `t[0] + … + t[n−1]` |
> | just below 1 | 0 | the full sum **minus 1** |
>
> The Java does not round or clamp, and neither may a reimplementation that
> wants the recorded values: the expected travel time (MATCH-240) from such a
> match to another match at the same position is 0 in the first case and
> **−1** in the second, and that −1 reaches stored arrival and departure times
> (`07-arrivals-departures-headways-holding.md`, AT-ARRDEP-073). Both cases
> occur in the recorded run (`golden/wmata-5a-golden.txt`; the stop paths are
> in `CONFIG`, the effects in sequences `golden-A` and `golden-B`, see
> AT-MATCH-185): on stop path 1 (length 5554.174 m, 28 travel-time
> segments of 16 785 ms) the last partial term is 16 785, so the time from
> the beginning is the full 469 980; on stop path 2 (27 624.497 m, 139
> segments of 11 561 ms) it is 11 560, so the time from the beginning is
> 1 606 979 − 1 = 1 606 978. Follow the stated order of operations in 64-bit
> IEEE arithmetic (`segLen` first, then `distance − idx × segLen`, then the
> division) to get the same result. Two things decide the last bit and with it
> the 1 ms: the stop path length itself, which comes from the distance formula
> of `03-utilities.md` and depends on how degrees are converted to radians
> there; and, in Go, fused multiply-add. The Go compiler may fuse
> `distance − idx × segLen` into one operation on some architectures (arm64
> among them), which rounds differently from Java. Write the product with an
> explicit conversion, `float64(float64(idx) * segLen)`, so that it is rounded
> before the subtraction.

**[MATCH-240]** (Core) **Expected travel time** from match `m1` to match `m2`
at time of day `tod` (seconds), in milliseconds:

1. If the block has a schedule and `m2.lessThan(m1)` (MATCH-162): log an error
   and return 0.
2. `t =` time from `m1` to the end of its stop path (MATCH-238).
3. If `m1` and `m2` are on the same stop path: `t −=` the total travel time of
   that stop path. Otherwise: `t +=` the stop time of `m1`'s stop path.
4. If `m1`'s indices (including segment) differ from `m2`'s and `m1`'s stop is
   a wait stop: `t = waitAdjust(tod, t, m1's stop)` (MATCH-241).
5. Unless (the block is a no-schedule block, and `m1` and `m2` have the same
   stop-path index, and `m1.distanceAlongStopPath < m2.distanceAlongStopPath`):
   step a walker forward one stop path from `m1` (MATCH-181 with `tod`). While
   the walker `isEarlierStopPathThan` `m2` (MATCH-184): `t +=` the stop path's
   total travel time; `t +=` its stop time; if its stop is a wait stop,
   `t = waitAdjust(tod, t, that stop)`; step forward.
6. `t +=` time from the beginning of `m2`'s stop path to `m2` (MATCH-238).
7. Return `t`.

The overload taking a date converts it to time of day first.
*Source: `core/TravelTimes.java` `expectedTravelTimeBetweenMatches()`.*

**[MATCH-241]** (Core) `waitAdjust(tod, t, stop)`: if the stop has a scheduled
departure time `dep` (seconds into day) and `tod × 1000 + t < dep × 1000`,
return `(dep − tod) × 1000`; otherwise return `t`. In words: a vehicle that
would reach a wait stop before its scheduled departure is held there until
that departure.
*Source: `core/TravelTimes.java` `adjustTravelTimeForWaitStop()`.*

### 3.13 Real-time schedule adherence

**[MATCH-260]** (Core) **Real-time schedule adherence** of a vehicle is a
temporal difference (positive = early, negative = late), or none. It is
computed from the current match and the current report's time `T`:

1. None if the vehicle is not predictable.
2. If the match has an `atStop` value, and that stop has a schedule time with a
   scheduled **departure** time: let `dep` be that departure as an epoch time
   near `T`.
   - If the stop is a wait stop and `T < dep`: 0.
   - Otherwise: `dep − T`.
3. Otherwise find the next stop with a schedule time in the current trip,
   starting with the match's own stop path
   (`getMatchAtNextStopWithScheduleTime`, MATCH-165). None if there is none.
4. `travel =` expected travel time (MATCH-240) from the match to the end of
   that stop path, at the time of day of `T`. If that stop has a scheduled
   departure time, add the stop time of its stop path.
5. `sched =` that stop's schedule time (departure if present, else arrival) as
   an epoch time near `T`. Result: `sched − (T + travel)`.

*Source: `core/RealTimeSchedAdhProcessor.java` `generate()`.*

Trips whose intermediate stops have no schedule times are handled by step 3:
adherence is projected to the next timed stop. `atStop` may name the stop the
vehicle has just passed (MATCH-150 rule 2); adherence is then measured against
that stop's departure time.

> **Quirk (Java defect; do not copy) — untimed stops.** GTFS allows stops
> without times between the timed ones. The importer stores such a stop as a
> schedule time with both values absent, and the persistence layer reads that
> back as a null reference. The Java code then fails with a null-pointer error,
> here in step 3 when it reaches an untimed stop, and in steps 2 and 3 of
> MATCH-268. The error escapes the processing of the report: the new match is
> kept, but the vehicle gets no new predictions, arrivals, departures or
> snapshot. Observed on a trip whose third of four stops is untimed: every
> report failed from the time the vehicle left the second stop to the end of the
> trip, while the published position and predictions stayed those of the second
> stop. With a time at the third stop, every report was processed. A
> reimplementation MUST implement the requirements as written (AT-MATCH-187).

**[MATCH-261]** (Core) The stored adherence is exposed only while the vehicle
is predictable: `getRealTimeSchedAdh()` returns none for an unpredictable
vehicle even if a value was stored earlier. It is not computed at all for
no-schedule blocks, so such vehicles keep whatever value was stored before
(none for a fresh state).
*Source: `core/VehicleState.java` `getRealTimeSchedAdh()`; `core/AvlProcessor.java` `determineAndSetRealTimeSchAdh()`.*

**[MATCH-268]** (Core) **Effective schedule difference.** A second measure,
used by prediction generation as the "delay" of a prediction (see
`08-prediction-generation.md`), locates the vehicle's current position in the
schedule. **Its sign is the opposite of every other temporal difference:
positive = late, negative = early**, although it is returned in the same type.
With `T` = the match's AVL time and `sp` = the match's stop-path index:

1. If `sp == 0`: `diff = T − (schedule time of stop 0 of the match's trip as
   epoch near T)`.
   - If `diff ≥ 0` (the scheduled start has passed), `diff` is the result.
     Nothing else in this step applies.
   - If `diff < 0` (the trip has not started yet): the result is 0 when the
     match's trip is the first trip of the block (trip index 0). Otherwise
     the result is `min(0, T − (end time of the trip at trip index − 1, as
     epoch near T))`: 0 when the previous trip's scheduled end has passed,
     and a negative number (early) while the previous trip is still scheduled
     to be running.

   The previous trip is consulted **only** inside the `diff < 0` case. It
   never replaces a positive `diff`.
2. Else if the match is at a stop: `diff = T − (schedule time of the atStop stop as epoch near T)`.
3. Else interpolate: `from =` schedule time of stop `sp − 1`, `to =` schedule
   time of stop `sp`, `ratio = distanceAlongStopPath / stopPathLength`,
   `effective = truncate(from + (to − from) × ratio)` seconds into day;
   `diff = T − (effective as epoch near T)`.

"Schedule time" is the departure time if present, else the arrival time.

*Untimed stops.* If the stop of step 2 has no schedule time, use step 3 with the
vehicle's position. If stop `sp − 1` or stop `sp` of step 3 has none, take
instead the nearest timed stop of the trip before it, or after it, and let
`ratio` be the distance along the trip from the earlier of the two timed stops
to the vehicle, divided by the distance between them. If there is no such timed
stop on one side, or stop 0 has no schedule time in step 1, there is no result
and the prediction's `delay` is absent. (Java fails here; see the Quirk on
untimed stops under MATCH-260.)
*Source: `core/RealTimeSchedAdhProcessor.java` `generateEffectiveScheduleDifference()`.*

> **Quirk.** Besides the reversed sign, step 2 logs "schedDev at stop of 0"
> when the vehicle is before its departure time but still returns the negative
> value. A reimplementation must keep the sign as is, because
> the value is published as the prediction delay.

Worked example of step 1, with the recorded values of
`golden/wmata-5a-golden.txt` (block `SE-08`; the match is on stop path 0 of
the trip at trip index 1, whose stop 0 is scheduled at 42 900 s =
epoch 1 466 438 100 000; the trip at index 0 ends at 42 436 s =
epoch 1 466 437 636 000). The prediction delay is this value in whole seconds.

| Step | `T` | `diff` | Branch | Result (ms) | Recorded delay (s) |
|---|---|---|---|---|---|
| `golden-C.2` | 1 466 438 460 000 | +360 000 | `diff ≥ 0` | 360 000 | 360 |
| `golden-A.1` | 1 466 437 800 000 | −300 000 | `diff < 0`, trip index 1: `min(0, 1 466 437 800 000 − 1 466 437 636 000) = min(0, 164 000)` | 0 | 0 |

For `golden-C.2`, applying the previous-trip rule to the positive `diff` would
give `min(0, 824 000) = 0`, which is not what was recorded.

### 3.14 Resolving an assignment to a block; service IDs; active blocks

**[MATCH-280]** (Core) **Block for a report.** Returns none if the report is
null or has no assignment ID. Otherwise, by assignment type:

- **Block-type**: for each service ID active at the AVL time (MATCH-287), in
  the order MATCH-287 yields them, look up the block with the report's
  assignment ID for that service ID. Keep the first block found; replace the
  kept block by any later one that is active at the AVL time with 90 minutes
  (5400 s) of leeway before its start (MATCH-291 with
  `allowableBefore = 5400`, `allowableAfterStart = −1`). Return the kept block,
  or none (with an error logged) if no service ID has such a block.
- **`TRIP_ID`**: look up the trip with the trip lookup of GTFS-329
  (`04-gtfs-import.md`): by trip ID and, if no trip has that ID, by trip short
  name among the trips of the currently active service IDs. Return its block,
  or none if no trip is found or it has no block.
- **`TRIP_SHORT_NAME`**: look up the trip by short name among trips of the
  currently active service IDs (see `04-gtfs-import.md`, "The
  configuration snapshot (`DbConfig`)"); return its block, or none if no trip
  is found or it has no block. (For a trip without a block Java fails with a
  null-pointer error in a log statement of this branch; return none.)
- **Any other type** (`ROUTE_ID`, `UNSET`, `PREVIOUS`): none.

*Source: `core/BlockAssigner.java` `getBlockAssignment()`.*

So when several service IDs define the block, the *last active* one wins, and
if none is active the *first found* is returned even though it is inactive.

**[MATCH-283]** (Extended) **Route for a report.** The report's assignment ID
if the report is non-null, has an assignment ID and its type is `ROUTE_ID`;
otherwise none.
*Source: `core/BlockAssigner.java` `getRouteIdAssignment()`.*

**[MATCH-285]** (Core) **Service IDs for a day.** For an instant `t`:

1. *Active calendars* are the `calendar.txt` rows with
   `startDate ≤ t ≤ endDate + 1 day` (the end date is inclusive of its whole
   day). If there are none, use instead every calendar whose end date equals
   the latest end date of all calendars (so an expired feed keeps working); in
   that case log an error unless `t` is before the earliest start date of
   those calendars.
2. Take the day of week of `t` in the agency time zone (the first agency's
   zone; the JVM default zone if there is no agency). For each active calendar
   whose flag for that day is set, append its service ID.
3. Look up the `calendar_dates.txt` exceptions for the day containing `t`. For
   each, in order: an "add" exception appends its service ID; a "remove"
   exception removes the first occurrence of its service ID.
4. Return the list.

*Source: `core/ServiceUtils.java` `getServiceIdsForDayNoCache()`, `getActiveCalendars()`.*

**[MATCH-286]** (Core) Results of MATCH-285 are cached per day, without bound
or expiry, and the same list instance is returned for the same cache key.
*Source: `core/ServiceUtils.java` `getServiceIdsForDay()`.*

> **Quirk.** The cache key is built by zeroing the *12-hour* hour field,
> minutes, seconds and milliseconds of `t` in the JVM default zone, so the key
> is local midnight for morning instants and local noon for afternoon instants:
> two cache entries per day, and MATCH-285 is evaluated at that midnight or
> noon rather than at `t`. When calendars start at midnight and the JVM default
> zone equals the agency zone (Core sets it so), this gives the same result as
> evaluating at `t`, with one exception: on the day after a calendar's end
> date. The end test of MATCH-285 includes the instant `endDate + 1 day`, which
> is the morning key of that day, so the ended calendar still counts as active
> until local noon (if its flag for that weekday is set) and then stops. For
> example, with a calendar `old` ending on Sunday 2024-06-02 and a calendar
> `new` starting on Monday 2024-06-03, both running on Mondays, the service IDs
> are `[old, new]` at 08:00 on that Monday and `[new]` at 13:00. A
> reimplementation may key on the local date; it SHOULD then treat a calendar
> as active when `startDate ≤ local date ≤ endDate`, compared as dates. Keying
> on the local date but evaluating MATCH-285 at local midnight would keep the
> ended calendar active for the whole extra day.

**[MATCH-287]** (Core) **Service IDs active at an instant** (used when
resolving assignments): the service IDs of the day containing `t`
(MATCH-286). If the time of day of `t` is **not greater than**
`transitclock.service.minutesIntoMorningToIncludePreviousServiceIds × 60`
(int, default 240, minutes), return instead the set union of those and the
service IDs of the day containing `t − 24 h`. The union has no defined order.
*Source: `core/ServiceUtils.java` `getServiceIds()`.*

**[MATCH-288]** (Extended) `getCurrentCalendars(t)` returns, for each service
ID of MATCH-287, the first calendar with that service ID.
*Source: `core/ServiceUtils.java` `getCurrentCalendars()`.*

**[MATCH-290]** (Core) **Currently active trips of a block** for a report: the
trips of the block, in block order, for which
`trip.startTime − transitclock.core.allowableEarlyForLayoverSeconds < x < trip.endTime`
(int, default 3600, seconds; strict comparisons) holds for `x =` the AVL time
of day in seconds, or failing that for `x − 86 400`, or failing that for
`x + 86 400`. There is no leeway after the trip's end time and no check of the
service calendar. For a trip without an end time see GTFS-158 in
`04-gtfs-import.md`.
*Source: `db/structs/Block.java` `getTripsCurrentlyActive()`, `addTripIfActive()`.*

**[MATCH-291]** (Core) **Block activity.**
`isActive(t, allowableBefore, allowableAfterStart)`: let `x` be the time of day
of `t` in seconds, `lo = block.startTime − allowableBefore`, and
`hi = block.endTime` if `allowableAfterStart < 0`, else
`block.startTime + allowableAfterStart`. The block is active when any of:

- its service ID is among the service IDs of the day containing `t`
  (MATCH-286) and `lo < x < hi`;
- its service ID is among those of the day containing `t − 24 h` and
  `lo < x + 86 400 < hi`;
- its service ID is among those of the day containing `t + 24 h` and
  `lo < x − 86 400 < hi`.

`isActive(t)` uses `allowableBefore = 0`, `allowableAfterStart = −1`.
*Source: `db/structs/Block.java` `isActive()`, `serviceClassIsValidForDay()`.*

> **Quirk.** The Javadoc of `isActive` says it does not look at the service
> calendar. The code does, as specified above.

**[MATCH-295]** (Extended) **Currently active blocks** (used by the
auto-assigner and by reporting interfaces). With `now` = system time and `x`
its time of day:

1. Service IDs = those of today (MATCH-286); plus yesterday's if
   `x < 14 400` (a fixed 4 hours, independent of MATCH-287's parameter); plus
   tomorrow's if `x > 86 400 − allowableBefore`.
2. For each such service ID and each block of that service ID: skip it if its
   ID is in the caller's ignore set; skip it unless the caller's route filter
   is empty or the block serves at least one of the routes; include it if
   `isActive(now, allowableBefore, allowableAfterStart)` (MATCH-291).

The no-argument form uses
`transitclock.core.blockactiveForTimeBeforeSecs` (int, default 0) and
`transitclock.core.blockactiveForTimeAfterSecs` (int, default −1, meaning
"until the block's end time").
*Source: `core/BlocksInfo.java` `getCurrentlyActiveBlocks()`.*

**[MATCH-296]** (Extended) **Blocks about to start** within `s` seconds: for
each service ID of MATCH-287 at the system time, the blocks for which
`start − s < x < start` or `start + 86 400 − s < x < start + 86 400`.
*Source: `core/BlocksInfo.java` `getBlocksAboutToStart()`; `db/structs/Block.java` `isBeforeStartTime()`.*

### 3.15 Auto-assignment

The auto-assigner tries to find, among blocks nobody is serving, the single
block that a moving vehicle without a usable assignment is evidently running.
It is disabled by default.

**[MATCH-310]** (Extended) **Entry.** The auto-assigner is invoked only from
MATCH-082, that is: when a report's assignment cannot be resolved to a block
or route (MATCH-050 step 4), and when an unpredictable vehicle (or one without
a remembered assignment) has no valid assignment in its report (MATCH-080). It
returns a temporal match or none:

1. None if `transitclock.autoBlockAssigner.autoAssignerEnabled` (boolean,
   default false) is false.
2. None if it ran too recently for this vehicle (MATCH-311).
3. Compute the list of valid matches, one per candidate block (MATCH-312).
4. None if the list is empty. None if it has more than one entry (ambiguous).
   Otherwise the single entry.

*Source: `core/autoAssigner/AutoBlockAssigner.java` `autoAssignVehicleToBlockIfEnabled()`.*

**[MATCH-311]** (Extended) **Rate limit.** A process-wide map holds, per
vehicle ID, the AVL time of the last accepted attempt. If there is no entry,
store the current report's time and proceed. Otherwise
`elapsedSecs = (reportTime − last) / 1000` (integer division); if
`elapsedSecs < transitclock.autoBlockAssigner.minTimeBetweenAutoAssigningSecs`
(int, default 30) the attempt is refused and the stored time is left
unchanged; otherwise store the report's time and proceed.
*Source: `core/autoAssigner/AutoBlockAssigner.java` `tooRecent()`.*

**[MATCH-312]** (Extended) **Candidate blocks and their matches.**

1. Find the *previous distant report*: the most recent report in the AVL
   history more than
   `transitclock.autoBlockAssigner.minDistanceFromCurrentReport` (double,
   default 100.0, metres) from the current one and at most 20 minutes older
   (MATCH-348). If there is none, return an empty list: stationary vehicles
   are never auto-assigned.
2. Blocks to examine: if block assignments are exclusive
   (`transitclock.core.exclusiveBlockAssignments`), the currently active
   blocks (MATCH-295, no-argument form) that are *unassigned* — the vehicle
   data cache lists no vehicle for the block, or only schedule-based vehicles;
   otherwise all currently active blocks.
3. For each block, compute the best match with MATCH-313 (block with a
   schedule) or MATCH-315 (no-schedule block); collect the non-none results.

*Source: `core/autoAssigner/AutoBlockAssigner.java` `determineTemporalMatches()`, `unassignedActiveBlocks()`, `isBlockUnassigned()`.*

**[MATCH-313]** (Extended) **Block with a schedule.**

1. `best =` MATCH-314 for the current report, using the per-attempt cache.
   None → none.
2. `prevBest =` MATCH-314 for the previous distant report, without the cache.
3. Return `best` if `prevBest` is not none and `prevBest.lessThanOrEqualTo(best)`
   (MATCH-162: the vehicle moved forward along the block); otherwise none.

*Source: `core/autoAssigner/AutoBlockAssigner.java` `bestScheduleMatch()`.*

**[MATCH-314]** (Extended) **Best auto-assign match of one report to one
block.** Compute the auto-assignment candidates (MATCH-118) for the block's
currently active trips (MATCH-290); choose the best compared to the schedule
(MATCH-210); return none if there is none or if its temporal difference is not
within `isWithinBounds(transitclock.autoBlockAssigner.allowableEarlySeconds, transitclock.autoBlockAssigner.allowableLateSeconds)`
(ints, defaults 180 and 300, seconds; inclusive bounds, MATCH-203).

*The per-attempt cache.* One auto-assign attempt keeps a map from trip-pattern
ID to a single spatial candidate or "no match". When the cache is used, each
active trip whose pattern is in the map contributes a copy of the cached
candidate re-targeted to that trip (MATCH-111), or nothing if the map says "no
match"; the remaining trips are scanned together with MATCH-118, their
candidates are added to the result, each is stored in the map under its pattern
ID (a later candidate for the same pattern overwrites an earlier one), and
every scanned pattern that produced no candidate is stored as "no match".
*Source: `core/autoAssigner/AutoBlockAssigner.java` `bestTemporalMatch()`, `getSpatialMatches()`, `getSpatialMatchesWithoutCache()`.*

> **Quirk.** The cache holds one candidate per pattern, so the first block
> examined sees every candidate for a pattern while later blocks see only the
> last one. Cached candidates have also been through the first block's
> end-of-block filter (MATCH-116), which is not re-applied for later blocks. A
> reimplementation that caches all candidates per pattern may select different
> blocks on looping routes.

**[MATCH-315]** (Extended) **No-schedule block.** Compute the auto-assignment
candidates (MATCH-118) for the current report and, with the same trip list,
for the previous distant report; none if either list is empty. For every pair
(previous candidate `p`, current candidate `c`), in that nesting order:
`td = expectedTravelTime(p → c, time of day of the previous report) − (reportTime − previousReportTime)`;
skip the pair unless `td` is within the inclusive auto-assign bounds
(MATCH-314); keep `c` with `td` if `td.betterThan` the kept one (strict).
Return the kept candidate, or none.
*Source: `core/autoAssigner/AutoBlockAssigner.java` `bestNoScheduleMatch()`.*

**[MATCH-318]** (Extended) When
`transitclock.autoBlockAssigner.ignoreAvlAssignments` (boolean, default false)
is true, assignments are stripped from every non-schedule-based report before
processing (MATCH-003 step 1), so every vehicle goes through the
auto-assigner. Intended for testing.
*Source: `core/AvlProcessor.java` `processAvlReport()`.*

### 3.16 Vehicle state

One in-memory vehicle-state object exists per vehicle ID seen since start-up.
It is the only mutable state of matching. It is distinct from the persisted
`VehicleStates` row, which is a snapshot written per processed report.

**[MATCH-330]** (Core) A vehicle state holds the fields below. All are
initially as shown.

| Field | Type | Initial | Meaning |
|---|---|---|---|
| `vehicleId` | string | (given) | immutable |
| `block` | block or none | none | the block the vehicle is assigned to |
| `assignmentMethod` | enum or none (MATCH-331) | none | how the block was assigned, or why it was removed |
| `assignmentId` | string or none | none | the ID from the feed (block ID, route ID) or the block ID for trip and auto assignments |
| `assignmentTime` | instant or none | none | AVL time of the report current when the block was last set or cleared |
| `predictable` | bool | false | |
| match history | list of temporal match or none, newest first | empty | bounded by `transitclock.core.matchHistoryMaxSize` (int, default 20); entries may be "none" |
| AVL history | list of AVL report, newest first | empty | bounded by `transitclock.core.avlHistoryMaxSize` (int, default 20) |
| `numberOfBadMatches` | int | 0 | consecutive reports of a predictable vehicle that produced no match |
| `badAssignmentsInARow` | int | 0 | MATCH-081 |
| `realTimeSchedAdh` | temporal difference or none | none | MATCH-260 |
| `isDelayed` | bool | false | MATCH-040 |
| `previousBlockBeforeUnassigned` | block or none | none | MATCH-340 |
| `unassignedTime` | instant or none | none | MATCH-340 |
| `predictions` | list or none | none | owned by `08-prediction-generation.md` |
| `arrivalToStoreToDb`, `lastArrivalTime` (0) | | none | owned by `07-arrivals-departures-headways-holding.md` |
| `headway`, `holdingTime` | | none | owned by `07-arrivals-departures-headways-holding.md` |
| `tripCounter` (0), trip-start-time map (empty) | | | frequency-based trips; MATCH-355 |
| `isCanceled` | bool | false | set by the schedule-based predictions module (PRED-096) and by the cancel-trip command, cleared by the re-enable command (IPC-153) and by MATCH-343 |

*Source: `core/VehicleState.java`.*

**[MATCH-331]** (Core) The assignment methods are, with these exact names:
`AVL_FEED_BLOCK_ASSIGNMENT`, `AVL_FEED_ROUTE_ASSIGNMENT`, `BLOCK_FEED` (never
set by any code), `AUTO_ASSIGNER`, `ASSIGNMENT_TERMINATED`,
`ASSIGNMENT_GRABBED`, `COULD_NOT_MATCH`. The last three describe why a vehicle
has *no* block.
*Source: `core/BlockAssignmentMethod.java`.*

**[MATCH-340]** (Core) `setBlock(newBlock, method, assignmentId, predictable)`:
if the state currently has a block and `newBlock` is none, first remember
`previousBlockBeforeUnassigned =` the current block and `unassignedTime =` the
current report's AVL time. Then set the four fields as given and set
`assignmentTime` to the current report's AVL time. It requires a current AVL
report.
*Source: `core/VehicleState.java` `setBlock()`.*

**[MATCH-341]** (Core) `unsetBlock(method)` is
`setBlock(none, method, none, false)`: the block **and the assignment ID** are
cleared and the vehicle is not predictable.
*Source: `core/VehicleState.java` `unsetBlock()`.*

**[MATCH-342]** (Core) `setAvlReport(report)` inserts the report at the front
of the AVL history and drops entries from the back while the history is longer
than the maximum. The *current report* is the front entry (none if empty).
*Source: `core/VehicleState.java` `setAvlReport()`, `getAvlReport()`.*

**[MATCH-343]** (Core) `setMatch(match)`, in order: (1) if `isCanceled` is set
and the previous match is none, or `match` is none, or the two are on trips
with different trip IDs, clear `isCanceled`; (2) insert `match` (possibly
none) at the front of the match history; (3) if `match` is none, set
`predictable = false` and clear `arrivalToStoreToDb`; (4) set
`numberOfBadMatches = 0`; (5) trim the history to its maximum. The *current
match* is the front entry of the history, so it is none after `setMatch(none)`
even though older matches remain behind it. `setMatch` with a real match does
**not** set `predictable`; only `setBlock` does.
*Source: `core/VehicleState.java` `setMatch()`, `getMatch()`.*

**[MATCH-345]** (Core) `incrementNumberOfBadMatches()` adds one.
`overLimitOfBadMatches()` is
`numberOfBadMatches > transitclock.core.allowableNumberOfBadMatches`.
`lastMatchIsValid()` is `numberOfBadMatches == 0`.
*Source: `core/VehicleState.java`.*

**[MATCH-346]** (Core) **Previous successfully matched report**: the AVL
history entry at position `1 + numberOfBadMatches` (position 0 is the current
report), or none if the history is shorter. It is purely positional: the
function reads `numberOfBadMatches` at the moment it is called and does not
look at the match history.
*Source: `core/VehicleState.java` `getPreviousAvlReportFromSuccessfulMatch()`.*

The function has two groups of callers, and the answer differs between them
because `setMatch` resets `numberOfBadMatches` to 0 (MATCH-343) in between:

- **While matching** (MATCH-120 search distance, MATCH-220 elapsed time):
  called before the new match is stored, so `numberOfBadMatches` counts the
  reports since the current match that produced no match (MATCH-030 step 4),
  and the function skips them.
- **After the match is stored** (the arrival/departure generator of
  `07-arrivals-departures-headways-holding.md`, where the result is called
  `P`): `numberOfBadMatches` is 0, so the function returns AVL history
  position 1 — the report received immediately before the current one,
  **whether or not it produced a match**.

> **Quirk.** A report that produced no match, followed by one that does, is
> the commonest case in which the two groups disagree. In the recorded run
> (`golden/wmata-5a-golden.txt`, sequence `golden-D`) the reports are D.1 at
> 1 466 438 100 000 (matched at the terminal), D.2 at 1 466 438 340 000 (far
> from the route, no match) and D.3 at 1 466 438 580 000 (matched at the next
> stop). While D.3 is being matched `numberOfBadMatches` is 1 and the function
> returns D.1, so the elapsed time is 480 000 ms and the recorded temporal
> difference is 469 980 − 480 000 = −10 020. When the arrival/departure
> generator then runs for D.3 the counter is 0 and the function returns D.2
> (AT-MATCH-183; AT-ARRDEP-072 shows the effect on the departure time).

> **Quirk.** Any extra entry pushed onto the AVL history (the cached-only
> reports of MATCH-002, the copy of MATCH-081, the second push of a recursive
> pass in MATCH-011) shifts the positions, so in either group this can return
> a report that was not the one last matched. A reimplementation that instead
> records the report alongside each match will differ in those cases.

> **Unverified.** Callers (MATCH-120, MATCH-220) dereference the result
> without a null check. A predictable vehicle whose AVL history holds only
> the current report would fail there; reading the code, the history always
> has at least `2 + numberOfBadMatches` entries when those callers run, unless
> `avlHistoryMaxSize` is configured smaller than
> `allowableNumberOfBadMatches + 2`.

**[MATCH-347]** (Core) `getPreviousMatch(minAgeMsec)`: none if there is no
current report. Walk the match history from newest to oldest (starting with
the current match): if an entry is none, return none; return the first entry
whose AVL time is `< currentReport.time − minAgeMsec`. If none qualifies return
none (and log an error if the history is full, since it is then too short for
the requested age). `getPreviousMatch()` with no argument is the history entry
at position 1, or none.
*Source: `core/VehicleState.java` `getPreviousMatch()`.*

So the no-progress check (default 8 minutes) and the delay check (default 4
minutes) need an uninterrupted run of matches spanning that age **within the
last 20 matches**. With reports every 10 seconds the history spans only about
3 minutes and neither check ever fires unless `matchHistoryMaxSize` is raised.

**[MATCH-348]** (Core) `getPreviousAvlReport(minDistance)`: walk the AVL
history from newest to oldest, starting with the current report. If an entry
is more than 20 minutes older than the current report, return none
immediately. Return the first entry whose location is more than `minDistance`
metres (straight line) from the current report's location. None if no entry
qualifies. `getPreviousAvlReport(minAgeMsec)` (integer overload) returns the
first entry with `time < current.time − minAgeMsec`, or none.
*Source: `core/VehicleState.java` `getPreviousAvlReport()` (both overloads).*

**[MATCH-350]** (Core) `hasNewAssignment(report)`:

- assignment type `UNSET` → false (keep the current assignment);
- block-type → true when the report's assignment ID differs from
  `state.assignmentId` (either may be none; two nones are equal);
- `TRIP_ID` or `TRIP_SHORT_NAME` → true when the block the report resolves to
  (MATCH-280) is not the state's block (identity comparison; none vs none is
  "same");
- `ROUTE_ID` → true when the report's assignment ID differs from
  `state.assignmentId`;
- anything else (`PREVIOUS`) → false, with an error logged.

*Source: `core/VehicleState.java` `hasNewAssignment()`.*

> **Quirk.** A vehicle matched through a `TRIP_ID` report has
> `assignmentId =` the block ID (MATCH-055). If a later report for the same
> vehicle carries the same block as a `BLOCK_ID` assignment this compares
> equal, but a vehicle matched through a *route* assignment that then receives
> a block assignment always compares different, and vice versa.

**[MATCH-352]** (Core) `previousAssignmentProblematic(report)`: false unless
`state.assignmentMethod` is `ASSIGNMENT_GRABBED` or `ASSIGNMENT_TERMINATED`;
false if `hasNewAssignment(report)`; otherwise true when
`report.time − unassignedTime < 2 hours`.
*Source: `core/VehicleState.java` `previousAssignmentProblematic()`.*

> **Quirk (likely bug).** The intent is that a vehicle whose block was grabbed
> by another vehicle, or whose block ended, is not put back on the same
> assignment for two hours even though the feed keeps sending it. But
> MATCH-341 clears `assignmentId` and `block` when the assignment is grabbed
> or terminated, so `hasNewAssignment` is true for any block or route
> assignment (ID ≠ none) and for any trip assignment that resolves to a block
> (block ≠ none). Among reports with a valid assignment, the function therefore
> returns true only for a trip assignment that resolves to no block. In practice: after a grab, the losing
> vehicle is re-matched on its very next report carrying the assignment and
> grabs the block back (the two vehicles alternate, each emitting
> `Assignment Grabbed` and `Predictable` events); after an end of block, only
> the end-of-block filter (MATCH-116) keeps the vehicle from re-matching its
> finished block. A reimplementation must decide deliberately: copy the
> behaviour for parity, or implement the stated intent by remembering the
> removed assignment ID. See Open questions.

**[MATCH-353]** (Core) `vehicleNewlyAssignedToSameBlock()` is true when the
match-history entry at position 1 is none (or absent), the current match is
not none, `previousBlockBeforeUnassigned` is the state's current block, and
`currentReport.time < unassignedTime + 20 minutes`. It is consumed by
arrival/departure generation (see
`07-arrivals-departures-headways-holding.md`).
*Source: `core/VehicleState.java` `vehicleNewlyAssignedToSameBlock()`.*

**[MATCH-354]** (Core) Derived getters: `isLayover()` / `isWaitStop()` are
those of the current match (false with no match). `getTrip()`,
`getRouteId()`, `getRouteShortName()`, `getRouteName()` come from the current
match's trip (none with no match). `isForSchedBasedPreds()` is true when the
current report exists and has assignment type `BLOCK_FOR_SCHED_BASED_PREDS`.
*Source: `core/VehicleState.java`.*

**[MATCH-355]** (Extended) Frequency-based bookkeeping: `tripCounter` starts
at 0. It is incremented by the store step of the arrival/departure generator
for every record it stores that is either an arrival at stop-path index 0, or
any record (arrival or departure) at a non-zero stop-path index that is lower
than the stop-path index of the match-history entry at position 1. The rule
and its consequences are specified in
`07-arrivals-departures-headways-holding.md` (ARRDEP-098).
`putTripStartTime(counter, epochMs)`
stores the value only if none is stored for that counter and `epochMs > 0`;
`getTripStartTime(counter)` returns it or none.
*Source: `core/VehicleState.java` `putTripStartTime()`, `incrementTripCounter()`.*

**[MATCH-357]** (Core) **Heading shown for a vehicle** (float degrees, NaN for
unknown), first that is not NaN of:

1. the heading of the matched segment, unless there is no match or the match's
   stop path ends at a layover stop;
2. the heading of the newest AVL-history entry that has a heading (MATCH-103),
   considering only entries not older than 2 minutes by the **wall clock**
   (entry time ≥ wall clock − 120 000 ms; the scan stops at the first older
   entry);
3. if the current match is a layover and the AVL location is within 200.0 m of
   the layover stop and the trip has a next stop path: the heading of the
   first segment of the next stop path.

*Source: `core/VehicleState.java` `getHeading()`, `getPathHeading()`, `recentValidHeading()`, `getNextPathHeadingIfAtLayover()`.*

> **Quirk.** Rule 2 uses the wall clock, not the system time, so in playback
> of historical data it never yields a heading.

### 3.17 Vehicle state registry and vehicle data cache

**[MATCH-380]** (Core) The vehicle-state registry maps vehicle ID → vehicle
state. `getVehicleState(id)` returns the existing state or atomically creates
an empty one; it never returns none. `getVehiclesState()` returns all states.
States are never removed.
*Source: `core/dataCache/VehicleStateManager.java`.*

**[MATCH-381]** (Core) The vehicle data cache holds an immutable *snapshot*
per vehicle, built from the vehicle state at the moment of each refresh, and
three indexes over the snapshots:

| Index | Key | Value |
|---|---|---|
| by vehicle | vehicle ID | snapshot |
| by route | route short name (may be none for unassigned vehicles) | map vehicle ID → snapshot |
| by block | block ID (may be none) | list of vehicle IDs, in insertion order |

It also holds vehicle-config records by vehicle ID and by tracker ID
(MATCH-388). The contents of a snapshot are specified in
`10-service-interfaces.md` ("IpcVehicle"); what matters here is that a snapshot
carries the block ID, trip ID, route ID and route short name **only when the
vehicle has a current match**, plus the predictable flag, the schedule-based
flag, the layover flag, schedule adherence, the delayed flag and the AVL
report.
*Source: `core/dataCache/VehicleDataCache.java`; `ipc/data/IpcVehicle.java` constructor.*

**[MATCH-385]** (Core) `updateVehicle(state)` builds a new snapshot and then,
with `old` = the snapshot currently in the by-vehicle index (or none):

1. **By route.** If `old` exists and its route short name differs from the new
   one, remove the vehicle from `old`'s route map. Put the new snapshot in the
   map of the new route short name (creating the map if needed).
2. **By block.** If `old` exists and has the same block ID as the new snapshot
   (both none counts as same), do nothing. Otherwise remove the vehicle ID
   from the list of `old`'s block ID (if `old` exists and that list exists)
   and append it to the list of the new block ID (creating the list if
   needed).
3. **By vehicle.** If the vehicle is a schedule-based vehicle and is not
   predictable, remove it from the by-vehicle index; otherwise store the new
   snapshot.

Because an unpredictable vehicle's snapshot has no block ID, making a vehicle
unpredictable moves it to the "none" block list and frees its block.
*Source: `core/dataCache/VehicleDataCache.java` `updateVehicle()`, `updateVehiclesByRouteMap()`, `updateVehicleIdsByBlockMap()`, `updateVehiclesMap()`.*

**[MATCH-386]** (Core) `getVehiclesByBlockId(blockId)` returns a copy of the
block's vehicle-ID list; an empty list if there is none. This is the lookup
used for exclusive assignment (MATCH-060, MATCH-075) and by the auto-assigner
(MATCH-312).
*Source: `core/dataCache/VehicleDataCache.java` `getVehiclesByBlockId()`.*

**[MATCH-387]** (Core) Read operations for clients:

- `getVehicle(id)`: the snapshot or none.
- `getVehicles()`: all snapshots except schedule-based vehicles.
  `getVehiclesIncludingSchedBasedOnes()`: all snapshots.
- `getVehicles(ids)`: the snapshots that exist for the given IDs; no
  filtering.
- `getVehiclesForRoute(routeIdOrShortName)`: an empty string means the "none"
  key (unassigned vehicles). Look up by route short name; if nothing is found,
  treat the argument as a route ID, translate it to its short name and look up
  again. Returns none if there is no map for the route. Otherwise returns the
  snapshots that are (at a layover **or** whose AVL time is newer than system
  time − 15 minutes) and are not schedule-based.
- `getVehiclesForRoute(collection)`: for one element, as above (may be none);
  for several, the concatenation of the non-none results.

*Source: `core/dataCache/VehicleDataCache.java`.*

**[MATCH-388]** (Core) **Vehicle configs.** On each processed
non-schedule-based report: if the config map is empty, load all vehicle-config
rows from the database; then, if the vehicle ID has no config, create one with
only the vehicle ID, add it to the map and queue it for storage.
`getVehicleConfigByTrackerId(trackerId)` looks up a config by tracker ID and,
on a miss, re-reads the database at most once every 5 minutes. (Java records
the read time only when at least one row was read, so with an empty table it
re-reads on every miss; a reimplementation SHOULD record it after every read.)
Only the Extended CalAmp module (AVL-181) uses the look-up by tracker ID; an
implementation without that module MAY omit it.
*Source: `core/dataCache/VehicleDataCache.java` `cacheVehicleConfig()`, `getVehicleConfigByTrackerId()`.*

**[MATCH-389]** (Extended) `removeVehicle(id)` removes the vehicle from the
by-vehicle index only.
*Source: `core/dataCache/VehicleDataCache.java` `removeVehicle()`.*

> **Quirk.** The by-route and by-block indexes keep the removed vehicle. When
> the vehicle reports again, `old` is none in MATCH-385 step 2, so its ID is
> appended to a block list again; if it was already in that list (the "none"
> list, typically) the list now holds the ID twice. The duplicates are
> harmless to MATCH-060/075 but grow without bound in a long-running process
> when `removeTimedOutVehiclesFromVehicleDataCache` is true.

### 3.18 Timeouts

A vehicle that stops reporting must stop producing predictions. A background
task checks for this; it is the only source of `Timeout` events.

**[MATCH-400]** (Core) The timeout handler keeps a map vehicle ID → the last
report passed to `processAvlReport` (MATCH-003 step 6). It is a mandatory
component started with Core (see `02-configuration-and-runtime.md`), not an
optional module. It sleeps `transitclock.timeout.pollingRateSecs` (int, default
30, seconds) before its first pass, then runs a pass every polling period
(period measured from the start of one pass to the start of the next). An
error in a pass is logged and does not stop the task.
*Source: `core/TimeoutHandlerModule.java` `storeAvlReport()`, `run()`; `applications/Core.java` constructor.*

**Quirk.** After an error Java starts the next pass at once, without waiting
for the polling period, so a persistent error becomes a busy loop that logs an
e-mail-marked error on every pass. A reimplementation SHOULD wait.

**[MATCH-401]** (Core) **One pass.** With `now` = system time, for every
vehicle in the map, holding that vehicle's lock (MATCH-010), apply the first
rule whose condition holds. "Age" is `now −` the AVL time of the vehicle
state's **current** report (which may be newer than the mapped one, see
MATCH-002). `maxNoAvl = transitclock.timeout.allowableNoAvlSecs × 1000`
(int, default 360, seconds).

1. The vehicle is not predictable → MATCH-402.
2. The vehicle is a schedule-based vehicle → MATCH-403.
3. The vehicle's current match is at a wait stop → MATCH-404.
4. Otherwise → MATCH-405.

*Source: `core/TimeoutHandlerModule.java` `handlePossibleTimeouts()`.*

**[MATCH-402]** (Core) **Not predictable.** If
`transitclock.timeout.removeTimedOutVehiclesFromVehicleDataCache` (boolean,
default false) is false: remove the vehicle from the map (nothing more to
watch). If it is true: only when `now > reportTime + maxNoAvl`, remove the
vehicle from the map and from the vehicle data cache (MATCH-389). No event is
created in either case.
*Source: `core/TimeoutHandlerModule.java` `handleNotPredictablePossibleTimeout()`.*

**[MATCH-403]** (Extended) **Schedule-based vehicle.** Ask the schedule-based
predictions module whether the vehicle should time out (see
`08-prediction-generation.md`, "schedule-based predictions"); it returns a
description or none. If a description is returned, apply MATCH-407 with it.
*Source: `core/TimeoutHandlerModule.java` `handleSchedBasedPredsPossibleTimeout()`.*

**[MATCH-404]** (Core) **At a wait stop.** A vehicle waiting at a terminal for
its departure may legitimately be switched off, so it is not timed out merely
for silence:

1. If the block is a no-schedule block: never time out.
2. If `now < reportTime + maxNoAvl`: do nothing.
3. `dep =` the match's scheduled wait-stop departure as an epoch time
   (MATCH-153). If `dep < 0` (no departure time): do nothing.
4. If `now > dep + transitclock.timeout.allowableNoAvlAfterSchedDepartSecs × 1000`
   (int, default 360, seconds): apply MATCH-407 with the description

```
"Vehicle timed out because it has not reported AVL location in "
+ Time.elapsedTimeStr(now − reportTime) + " and it is "
+ Time.elapsedTimeStr(now − dep) + " since the scheduled departure time "
+ Time.dateTimeStr(dep) + " for the wait stop ID " + stopId
+ " while allowable time without an AVL report is " + Time.elapsedTimeStr(maxNoAvl)
+ " and maximum allowed time after scheduled departure time without AVL is "
+ Time.elapsedTimeStr(allowableNoAvlAfterSchedDepart) + ". Therefore vehicle was made unpredictable."
```

   where `stopId` is the stop ID of the match's `atStop` if the match is at
   the stop at the end of its stop path (`getAtEndStop()` not none), else the
   literal `none (vehicle not matched)`.

*Source: `core/TimeoutHandlerModule.java` `handleWaitStopPossibleTimeout()`.*

> **Quirk.** Rules 1 and 3 mean a vehicle on a no-schedule block at a wait
> stop, or at a wait stop without a departure time, is never timed out and
> keeps its block (and with exclusive assignments, blocks auto-assignment of
> that block) until another vehicle takes it.

**[MATCH-405]** (Core) **Predictable, not at a wait stop.** If
`now > reportTime + maxNoAvl`: apply MATCH-407 with the description

```
"Vehicle timed out because it has not reported in " + Time.elapsedTimeStr(now − reportTime)
+ " while allowable time without an AVL report is " + Time.elapsedTimeStr(maxNoAvl)
+ " and so was made unpredictable."
```

*Source: `core/TimeoutHandlerModule.java` `handlePredictablePossibleTimeout()`.*

**[MATCH-406]** (Extended) The third description form of a `Timeout` event is
the text returned by the schedule-based predictions module in MATCH-403.
*Source: `core/schedBasedPreds/SchedBasedPredsModule.java` `shouldTimeoutVehicle()`.*

**[MATCH-407]** (Core) **Timing a vehicle out**: make the vehicle
unpredictable (MATCH-095) with event type `Timeout` and the given description;
remove it from the timeout map; and, if
`removeTimedOutVehiclesFromVehicleDataCache` is true, remove it from the
vehicle data cache (MATCH-389). The block and assignment ID stay on the
vehicle state (MATCH-095), so when the vehicle reports again with the same
assignment it takes branch (b) of MATCH-011 and is matched afresh.
*Source: `core/TimeoutHandlerModule.java`.*

> **Quirk.** A source comment in `AvlProcessor` says timeouts are evaluated on
> each AVL report so that they work in playback. They are not: the report is
> only stored, and timeouts are evaluated solely by the polling task, which
> sleeps in wall-clock time. In playback (system time driven by the data,
> wall clock much faster) timeouts effectively do not occur at the times they
> would live. A reimplementation that wants reproducible playback should
> drive the pass from the system clock.

## 4. Configuration

All parameters are read through the configuration framework of
`02-configuration-and-runtime.md`. Those marked † are defined by other
sections' classes and listed here because matching reads them.

### 4.1 Spatial matching

| Parameter | Type | Default | Unit | Effect |
|---|---|---|---|---|
| `transitclock.core.maxDistanceFromSegment` | double | 60.0 | m | A standard match must be closer than this to its segment, unless overridden per route or per stop path (MATCH-104). |
| `transitclock.core.maxDistanceFromSegmentForAutoAssigning` | double | 60.0 | m | Same, for route matching and auto-assignment. |
| `transitclock.core.maxHeadingOffsetFromSegment` | float | 360.0 | degrees | Vehicle and segment heading must differ by less than this (MATCH-103). The default disables the check. |
| `transitclock.core.layoverDistance` | double | 2000.0 | m | Minimum radius within which a vehicle matches a layover that is not the first stop of the block (MATCH-105). |
| `transitclock.core.distanceFromEndOfBlockForInitialMatching` | double | 250.0 | m | New-assignment candidates closer than this to the end of the block are discarded (MATCH-116). |
| `transitclock.core.distanceFromLastStopForEndMatching` | double | 250.0 | m | When the previous match is closer than this to the end of the block, an end-of-block candidate is added (MATCH-120). |
| `transitclock.core.distanceBetweenAvlsForInitialMatchingWithoutHeading` | double | 100.0 | m | Two reports must be more than this far apart to infer direction when there is no heading (MATCH-130). |
| `transitclock.core.spatialMatchToLayoversAllowedForAutoAssignment` | boolean | false | — | Whether auto-assignment may match to a layover (MATCH-118). |
| `transitclock.core.terminalDistanceForRouteMatching` | double | 100.0 | m | Route-assignment candidates closer than this to either end of the trip are discarded (MATCH-065). |
| `transitclock.core.beforeStopDistance` | double | 50.0 | m | A match with less than this remaining to the stop is at the stop (MATCH-150). |
| `transitclock.core.afterStopDistance` | double | 50.0 | m | A match less than this past a stop is still at that stop (MATCH-150). |
| `transitclock.avl.maxSpeed` † | double | 31.3 | m/s | Bounds the forward search distance (MATCH-120). |
| `transitclock.avl.maxStopPathsAhead` † | int | 999 | stop paths | Bounds the forward search by stop-path index difference (MATCH-120). |
| `transitclock.avl.minSpeedForValidHeading` † | double | 1.5 | m/s | Below this speed a report's heading is ignored (MATCH-103). |

### 4.2 Temporal matching and schedule adherence

| Parameter | Type | Default | Unit | Effect |
|---|---|---|---|---|
| `transitclock.core.earlyToLateRatio` | double | 3.0 | ratio | Penalty for being early relative to being late (MATCH-201). |
| `transitclock.core.allowableEarlySecondsForInitialMatching` | int | 600 | s | Early bound when matching to a new assignment (MATCH-205). |
| `transitclock.core.allowableLateSecondsForInitialMatching` | int | 1200 | s | Late bound when matching to a new assignment; also the layover penalty of MATCH-211. |
| `transitclock.core.allowableEarlySeconds` | int | 900 | s | Early bound for an ongoing match and for schedule adherence (MATCH-204, MATCH-045). |
| `transitclock.core.allowableLateSeconds` | int | 5400 | s | Late bound for the same. |
| `transitclock.core.allowableEarlyForLayoverSeconds` | int | 3600 | s | How long before its start a trip counts as currently active (MATCH-290). |
| `transitclock.core.distanceFromLayoverForEarlyDeparture` | double | 180.0 | m | Early-departure rule of MATCH-223. |
| `transitclock.core.allowableEarlyTimeForEarlyDepartureSecs` | int | 300 | s | Early-departure rule of MATCH-223. |
| `transitclock.core.deadheadingShortVersusLongDistance` | float | 1000.0 | m | Crow-flies travel time (MATCH-232). |
| `transitclock.core.shortDistanceDeadheadingSpeed` | float | 4.0 | m/s | Crow-flies travel time. |
| `transitclock.core.longDistanceDeadheadingSpeed` | float | 10.0 | m/s | Crow-flies travel time. |
| `transitclock.core.allowableLateAtTerminalForLoggingEvent` | int | 60 | s | Lateness at a wait stop that triggers a `Not leaving terminal` event (MATCH-045). |

`transitclock.core.allowableEarlyDepartureTimeForLoggingEvent` (int, 60, s) and
`transitclock.core.allowableLateDepartureTimeForLoggingEvent` (int, 240, s) are
defined alongside these but are read by arrival/departure generation (see
`07-arrivals-departures-headways-holding.md`).

### 4.3 Vehicle state, progress and assignment

| Parameter | Type | Default | Unit | Effect |
|---|---|---|---|---|
| `transitclock.core.allowableNumberOfBadMatches` | int | 2 | reports | Consecutive unmatched reports tolerated before the vehicle is made unpredictable (MATCH-030). |
| `transitclock.core.matchHistoryMaxSize` | int | 20 | entries | Length of the match history (MATCH-330). |
| `transitclock.core.avlHistoryMaxSize` | int | 20 | entries | Length of the AVL history. |
| `transitclock.core.timeForDeterminingNoProgress` | int | 480000 | **ms** | Look-back for the no-progress check; ≤ 0 disables (MATCH-035). |
| `transitclock.core.minDistanceForNoProgress` | double | 60.0 | m | Distance below which the vehicle is not making progress. |
| `transitclock.core.timeForDeterminingDelayedSecs` | int | 240 | **s** | Look-back for the delay check; ≤ 0 disables (MATCH-040). The parameter's own description text says "msec"; the code multiplies by 1000. |
| `transitclock.core.minDistanceForDelayed` | double | 60.0 | m | Distance below which the vehicle is delayed. |
| `transitclock.core.exclusiveBlockAssignments` | boolean | true | — | Only one vehicle per block (MATCH-060, MATCH-075, MATCH-312). |
| `transitclock.core.maxDistanceForAssignmentGrab` | double | 10000.0 | m | A vehicle farther than this from its match may not take a block from a healthy vehicle (MATCH-060). |
| `transitclock.core.emailMessagesWhenAssignmentGrabImproper` | boolean | false | — | MATCH-061. |
| `transitclock.core.maxMatchDistanceFromAVLRecord` | double | 500.0 | m | Threshold for the `AVL Conflict` event (MATCH-072). |
| `transitclock.core.allowableBadAssignments` | int | 0 | reports | MATCH-081. |
| `transitclock.core.ignoreInactiveBlocks` | boolean | true | — | Route matching skips inactive blocks (MATCH-065). |
| `transitclock.core.onlyNeedArrivalDepartures` | boolean | false | — | When true AVL reports are not stored (MATCH-003). |
| `transitclock.avl.unpredictableAssignmentsRegEx` † | string | "" | regex | Assignment IDs that mean "not in service" (MATCH-012). |
| `transitclock.service.minutesIntoMorningToIncludePreviousServiceIds` | int | 240 | min | How far into the day the previous day's service IDs still apply (MATCH-287). |
| `transitclock.core.blockactiveForTimeBeforeSecs` | int | 0 | s | Default leeway before a block's start in MATCH-295. |
| `transitclock.core.blockactiveForTimeAfterSecs` | int | −1 | s | Default limit after a block's start in MATCH-295; negative means the block's end time. |

### 4.4 Auto-assigner

| Parameter | Type | Default | Unit | Effect |
|---|---|---|---|---|
| `transitclock.autoBlockAssigner.autoAssignerEnabled` | boolean | false | — | Enables MATCH-310. |
| `transitclock.autoBlockAssigner.ignoreAvlAssignments` | boolean | false | — | Strips assignments from the feed (MATCH-318). |
| `transitclock.autoBlockAssigner.minDistanceFromCurrentReport` | double | 100.0 | m | Distance to the earlier report used to confirm direction (MATCH-312). |
| `transitclock.autoBlockAssigner.allowableEarlySeconds` | int | 180 | s | Early bound for an auto-assign match (MATCH-314). |
| `transitclock.autoBlockAssigner.allowableLateSeconds` | int | 300 | s | Late bound for an auto-assign match. |
| `transitclock.autoBlockAssigner.minTimeBetweenAutoAssigningSecs` | int | 30 | s | Rate limit per vehicle (MATCH-311). |

### 4.5 Timeouts

| Parameter | Type | Default | Unit | Effect |
|---|---|---|---|---|
| `transitclock.timeout.pollingRateSecs` | int | 30 | s | Period of the timeout pass (MATCH-400). |
| `transitclock.timeout.allowableNoAvlSecs` | int | 360 | s | Silence after which a vehicle is timed out (MATCH-405). |
| `transitclock.timeout.allowableNoAvlAfterSchedDepartSecs` | int | 360 | s | For a vehicle at a wait stop: time after scheduled departure before it is timed out (MATCH-404). |
| `transitclock.timeout.removeTimedOutVehiclesFromVehicleDataCache` | boolean | false | — | Whether a timed-out vehicle disappears from the vehicle data cache (MATCH-402, MATCH-407). |

## 5. Porting notes

> **Porting note.** *Singletons.* `AvlProcessor`, `TemporalMatcher`,
> `BlockAssigner`, `VehicleStateManager`, `VehicleDataCache` and `BlocksInfo`
> are process-wide singletons reaching each other and `Core` through static
> accessors. In Go, build them as structs with injected dependencies (clock,
> configuration snapshot, service-ID resolver, caches, event sink, database
> writer) so that matching can be tested without a running Core. Several of
> the existing unit tests need static mocking purely because of this.

> **Porting note.** *Per-vehicle locking.* Java uses the re-entrant monitor of
> the vehicle-state object. Go's `sync.Mutex` is not re-entrant: structure the
> code so the lock is taken once at the three entry points (process report,
> cache-only report, timeout pass) and the internals — including the recursive
> end-of-block pass and the re-match of MATCH-045 — assume it is held. Grabbing
> another vehicle's block (MATCH-075) touches a second vehicle's state; either
> copy the Java (no lock on the second vehicle) or lock in a fixed order.

> **Porting note.** *Histories with holes.* The match history contains "none"
> entries and MATCH-347 depends on them. Use a slice of pointers (nil = none),
> newest first, not a slice of values.

> **Porting note.** *Integer arithmetic.* Temporal differences are 32-bit
> signed milliseconds, travel times are 32-bit `int` with truncation toward
> zero at the points shown (MATCH-202, MATCH-232, MATCH-238). Use `int32`/`int`
> with explicit `int(x)` truncation of `float64`, and `math.Floor(x + 0.5)` for
> Java's `Math.round` in MATCH-201. Distances are `float64`; headings and the
> three deadheading parameters are `float32` in Java. Read the parameters as
> `float32` and widen them to `float64`, as PRED-010 requires; this matters
> only for a configured value that 32 bits cannot hold exactly.

> **Porting note.** *NaN.* A missing heading is NaN and a synthesized
> end-of-block match has `distanceToSegment = NaN`. Every ordered comparison
> with NaN is false in both languages, so it matters which way round a test is
> written. MATCH-060's test is `distanceToSegment > limit`: with NaN it is
> false and the match is not problematic. MATCH-222's test is the negation of
> `c.distanceToSegment ≤ prev.distanceToSegment`: with NaN on either side the
> `≤` is false, so the condition holds and the candidate can be skipped. Do
> not "simplify" `!(a ≤ b)` to `a > b`.

> **Porting note.** *None as a map key.* The by-route and by-block indexes of
> the vehicle data cache use a null key for unassigned vehicles. In Go use the
> empty string, which is also what `getVehiclesForRoute("")` means.

> **Porting note.** *Clocks.* Three different clocks appear: AVL time, system
> time (injectable, used for event time, block activity in MATCH-091/295 and
> timeouts) and the raw wall clock (MATCH-072, MATCH-357 and the timeout
> task's sleep). The wall-clock uses are flagged as Quirks; pass a clock
> interface everywhere and decide per use.

> **Porting note.** *Time zones.* Times of day are computed in the agency
> zone, but `ServiceUtils` builds its day keys in the JVM default zone
> (MATCH-286) and Core sets the JVM default zone to the agency zone at
> start-up. In Go, carry a `*time.Location` for the agency explicitly and use
> it for both.

> **Porting note.** *Errors as control flow.* MATCH-030 step 1 throws, and
> several paths marked Unverified would throw a null-pointer exception; the
> ingestion worker catches and logs any exception per report and carries on.
> A Go implementation must not let one bad report panic the process: recover
> per report, or return errors.

## 6. Acceptance tests

Unless stated otherwise, tests use the default configuration of section 4.
Tests marked "existing test" name the JUnit method they transcribe, under
`transitclock/src/test/java/org/transitclock/core/`.

### 6.1 Entry point and decision tree

#### AT-MATCH-001 — Last report time is zero before any report

- Covers: MATCH-003
- Source: existing test `transitclock/src/test/java/org/transitclock/core/AvlProcessorTest.java` `lastAvlReportTime_isZeroBeforeAnyReportIsProcessed()`

Given an AVL processor that has processed no report
When `lastAvlReportTime()` is called
Then the result is 0
And if a report has been remembered, the result equals that report's AVL time.

#### AT-MATCH-002 — Last regular report only moves forward and ignores schedule-based vehicles

- Covers: MATCH-003
- Source: derived (MATCH-003 step 3)

Given an AVL processor that has processed a report for vehicle `A` with AVL time 1 700 000 060 000
When it processes a report for vehicle `B` with AVL time 1 700 000 030 000
And then a report with assignment type `BLOCK_FOR_SCHED_BASED_PREDS` and AVL time 1 700 000 090 000
Then `lastAvlReportTime()` is 1 700 000 060 000 after each of the two.

#### AT-MATCH-003 — Valid assignment

- Covers: MATCH-012
- Source: derived (full-match semantics of `Pattern.matcher(id).matches()`)

| `unpredictableAssignmentsRegEx` | Assignment type | Assignment ID | `hasValidAssignment` |
|---|---|---|---|
| (empty) | `UNSET` | none | false |
| (empty) | `BLOCK_ID` | `9999` | true |
| `99.*` | `BLOCK_ID` | `9999` | false |
| `99.*` | `BLOCK_ID` | `1099` | true (the expression must match the whole ID) |
| `99.*` | `ROUTE_ID` | `99` | false |

#### AT-MATCH-004 — Which branch a report takes

- Covers: MATCH-011
- Source: derived (MATCH-011 step 3, MATCH-350)

Given a vehicle state with `assignmentId = "B1"` matched through a `BLOCK_ID` assignment, and `unpredictableAssignmentsRegEx = "OUT"`

| Predictable | Report assignment | Branch taken |
|---|---|---|
| true | `UNSET` | continue (MATCH-030) |
| true | `BLOCK_ID` `B1` | continue (MATCH-030) |
| true | `BLOCK_ID` `B2` | new assignment (MATCH-050) |
| true | `BLOCK_ID` `OUT` | problem assignment (MATCH-080 → MATCH-081) |
| false (never assigned, `assignmentId` none) | `BLOCK_ID` `B1` | new assignment (MATCH-050) |
| false | `UNSET` | problem assignment (MATCH-080 → auto-assigner) |
| false | `BLOCK_ID` `OUT` | problem assignment (MATCH-080 → auto-assigner) |

#### AT-MATCH-005 — A trailing consist vehicle is recorded but not matched

- Covers: MATCH-011, DATA-225
- Source: derived (MATCH-011 steps 1–2)

Given a vehicle `C2` with an empty state
When a report for `C2` with lead-vehicle ID `C1` and block assignment `B1` is processed
Then the report is the current report of `C2`'s state
And `C2` is not predictable and its match history is empty
And no vehicle event is created, no vehicle-state row is queued (DATA-225) and the vehicle data cache has no snapshot for `C2`.

#### AT-MATCH-006 — Cached-only report

- Covers: MATCH-002
- Source: derived

Given a predictable vehicle `V` whose AVL history has 3 entries and whose match history has 3 entries
When `cacheAvlReportWithoutProcessing` is called with a new report for `V`
Then the AVL history has 4 entries with the new report first
And the match history still has 3 entries
And the vehicle data cache snapshot for `V` carries the new report
And nothing is queued for the database and the timeout handler's entry for `V` is unchanged.

#### AT-MATCH-007 — Third consecutive bad match makes the vehicle unpredictable

- Covers: MATCH-030, MATCH-095, MATCH-341, MATCH-345, MATCH-099
- Source: derived (limit: `numberOfBadMatches > 2`)

Given `transitclock.core.allowableNumberOfBadMatches = 2`
And a vehicle predictable on block `B1` with `assignmentId = "B1"` and a current match `M`
And `M` is not at a layover, no layover stop is in the range searched, and `M` is more than 250 m from the end of the block (so neither a layover candidate nor the end-of-block candidate of MATCH-120 arises)
When three reports in a row carry no assignment and are farther than every maximum distance from every segment searched
Then after the first, `numberOfBadMatches` is 1, the vehicle is predictable, the current match is still `M`, and `MatchProcessor` is not invoked
And after the second, `numberOfBadMatches` is 2 and the same holds
And after the third, one vehicle event of type `No match` is created with description `Vehicle had 3 bad spatial matches in a row and so was made unpredictable.`, predictable = false, becameUnpredictable = true
And the vehicle is not predictable, its block is none, `assignmentId` is none, `assignmentMethod` is `COULD_NOT_MATCH`, and `numberOfBadMatches` is 0.

#### AT-MATCH-008 — A good match after bad ones resets the counter

- Covers: MATCH-030, MATCH-343, MATCH-346
- Source: derived

Given the vehicle of AT-MATCH-007 after its second bad report, with AVL history `[r2, r1, r0]` (newest first) where `r0` is the last matched report
When report `r3` arrives
Then the previous successfully matched report used for the search is `r0` (history position 1 + 2 = 3 of `[r3, r2, r1, r0]`)
And if `r3` produces a match, `numberOfBadMatches` becomes 0 and `MatchProcessor` is invoked.

#### AT-MATCH-009 — No-progress check

- Covers: MATCH-035, MATCH-347, MATCH-099
- Source: derived (thresholds 480 000 ms and 60.0 m, strict comparisons)

Given a predictable vehicle whose match history holds, newest first, matches at AVL times `T − 60 000`, `T − 300 000`, `T − 480 000` and `T − 500 000`, none of them a wait stop
And a new best match `m` for a report at time `T` that is not at a wait stop

| Distance from the match at `T − 500 000` to `m` | Result |
|---|---|
| 59.9 m | `No progress` event (predictable = false, becameUnpredictable = true); vehicle not predictable; `m` not stored; block and `assignmentId` unchanged |
| 60.0 m | no `No progress` event; the vehicle stays predictable; `m` is stored |

The match used is the one at `T − 500 000`, because `T − 480 000` is not strictly less than `T − 480 000`.
Once `m` is stored, the delay check (MATCH-040) runs as well and may create a
`Delayed` event, depending on the position of the match at `T − 300 000`. This
test does not assert that.

Given instead that the match at `T − 500 000` and `m` are both at the end of stop path 2, whose stop is a wait stop (a vehicle on a layover longer than 8 minutes)
Then there is no `No progress` event, the vehicle stays predictable and `m` is stored, although the distance is 0 m.

#### AT-MATCH-010 — No-progress check is skipped across a hole in the match history

- Covers: MATCH-035, MATCH-347
- Source: derived

Given a match history, newest first, of `[match at T − 60 000, none, match at T − 600 000]`
When the no-progress check runs for a report at `T`
Then `getPreviousMatch(480 000)` is none and the check returns false.

#### AT-MATCH-011 — Delayed event is raised once per delay

- Covers: MATCH-040, MATCH-099
- Source: derived (thresholds 240 s and 60.0 m)

Given a predictable vehicle whose match of 250 s ago is 10 m behind its current match, with no wait stop between them, and `isDelayed = false`
When the delay check runs
Then `isDelayed` is true and one `Delayed` event is created with predictable = true and becameUnpredictable = false
And when the next report again finds less than 60 m travelled over more than 240 s, `isDelayed` is true and no further event is created
And when a later report finds 60 m or more travelled, `isDelayed` is false and no event is created.

#### AT-MATCH-012 — Schedule adherence out of bounds makes the vehicle unpredictable and re-matches it

- Covers: MATCH-045, MATCH-204, MATCH-099
- Source: derived (late bound 5400 s, strict)

Given a predictable vehicle on a block with a schedule whose newly stored match gives a real-time schedule adherence of −5 400 000 ms
When schedule adherence is verified
Then a `No match` event is created whose description starts with `Vehicle had schedule adherence of ` and ends with ` which is beyond acceptable limits. Therefore vehicle made unpredictable.`
And MATCH-050 is run with the current report
And with an adherence of −5 399 999 ms instead, no `No match` event is created and the vehicle stays predictable.
If the match is at a wait stop with `atStop` set, a `Not leaving terminal` event is created in both cases (AT-MATCH-013).

#### AT-MATCH-013 — Not leaving terminal

- Covers: MATCH-045, MATCH-099
- Source: derived (threshold 60 s, strict)

Given a predictable vehicle whose current match is at a wait stop with `atStop` set

| Schedule adherence | `Not leaving terminal` event |
|---|---|
| −60 000 ms | no |
| −60 001 ms | yes, predictable = true, becameUnpredictable = false |
| 0 ms | no |

And the vehicle stays predictable in all three cases
And a second report with adherence −90 000 ms creates a second event.

Given vehicle `V1` matched 20 m into stop path 2, whose stop `S2` is a wait stop, so that `atStop` is the stop just passed, `S1`, scheduled to depart at 08:01:40
When a report at 08:03:10 is processed (adherence −90 000 ms)
Then the event's description begins `Vehicle V1 still at stop S2 "` (the stop of the match's own stop path)
And it ends `Scheduled departure time was 08:01:40` (the departure of the `atStop` stop).

#### AT-MATCH-014 — Assignment change

- Covers: MATCH-050, MATCH-096, MATCH-099
- Source: derived

Given vehicle `V7` predictable on block `B1` with `assignmentId = "B1"`
When a report with `BLOCK_ID` assignment `B2` is processed
Then an `Assignment Changed` event is created with description `For vehicleId=V7 the vehicle assignment is being changed to assignmentId=B1`, predictable = false, becameUnpredictable = true
And the event's block ID is `B1`
And matching to block `B2` is then attempted.

#### AT-MATCH-015 — Assignment that resolves to nothing clears the block

- Covers: MATCH-050, MATCH-341
- Source: derived

Given an unpredictable vehicle and the auto-assigner disabled
When a report with `BLOCK_ID` assignment `NOSUCH` is processed and no service ID has a block `NOSUCH`
Then the vehicle is not predictable, its block is none, `assignmentId` is none and `assignmentMethod` is none
And no vehicle event is created.

#### AT-MATCH-016 — Failed block match still records the assignment ID

- Covers: MATCH-055, MATCH-070
- Source: derived

Given an unpredictable vehicle with an empty state
When a report with `BLOCK_ID` assignment `B1` is processed, block `B1` exists, no spatial candidate is found and no trip can be reached by deadheading
Then the vehicle is not predictable, its block is none, `assignmentMethod` is none
And `assignmentId` is `B1`
And the match history's newest entry is none
And no vehicle event is created.

#### AT-MATCH-017 — Successful block match

- Covers: MATCH-055, MATCH-070, MATCH-099, MATCH-340
- Source: derived

Given an unpredictable vehicle and a report at AVL time `T` with `TRIP_ID` assignment `t1`, where trip `t1` belongs to block `B1`
When matching finds a best temporal match on block `B1`
Then a `Predictable` event is created with description `Vehicle successfully matched to block assignment and is now predictable.`, predictable = true, becameUnpredictable = false
And the vehicle is predictable with block `B1`, `assignmentMethod = AVL_FEED_BLOCK_ASSIGNMENT`, `assignmentId = "B1"` (the block ID, not the trip ID) and `assignmentTime = T`.

#### AT-MATCH-018 — Deadhead fallback synthesizes a match at the start of the trip

- Covers: MATCH-055, MATCH-230
- Source: derived

Given block `B1` whose first active trip starts at 08:00:00 and whose stop path 0 ends at location `S`
And a report at 07:50:00 from a location 1500 m from `S` that is not within the maximum distance of any segment, with no layover stop in the active trips
When the vehicle is matched to block `B1`
Then, because the crow-flies time for 1500 m is 300 000 ms (AT-MATCH-052) and 300 000 < 600 000 ms available, the vehicle becomes predictable
And its match is at trip index of that trip, stop path 0, segment 0, `distanceAlongSegment` 0.0, `distanceToSegment` 1500 (the distance to `S`), with temporal difference 0.

#### AT-MATCH-019 — A far-away vehicle may not grab a block from a healthy one

- Covers: MATCH-060, MATCH-055
- Source: derived (threshold 10 000 m, strict)

Given exclusive block assignments
And vehicle `V1` predictable on block `B1`, not schedule-based
And vehicle `V2` unpredictable and not flagged delayed, whose best match to `B1` is the deadhead fallback

| `V2`'s match `distanceToSegment` | Result |
|---|---|
| 10 000.0 m | `V2` takes the block (AT-MATCH-020) |
| 10 000.1 m | `V2`'s state is unchanged; `V1` keeps the block; no event |
| 10 000.1 m, but `V2` is flagged delayed | `V2` takes the block, as in the first row (MATCH-060 condition 3 fails) |

#### AT-MATCH-020 — Newest vehicle wins an exclusive block

- Covers: MATCH-075, MATCH-097, MATCH-099, MATCH-385
- Source: derived

Given exclusive block assignments, vehicle `V1` predictable on block `B1`
When vehicle `V2` is matched to block `B1` on the route
Then an `Assignment Grabbed` event is created for `V1` with description `Assigning vehicleId=V2 to blockId=B1 but vehicleId=V1 already assigned to that block so removing assignment from vehicleId=V1.`, predictable = false, becameUnpredictable = true
And `V1` is not predictable, has no block, `assignmentId` none and `assignmentMethod = ASSIGNMENT_GRABBED`
And `V1`'s predictions are removed
And then a `Predictable` event is created for `V2`
And after `V2`'s processing completes, `getVehiclesByBlockId("B1")` is `[V2]`.

#### AT-MATCH-021 — Non-exclusive blocks displace only schedule-based vehicles

- Covers: MATCH-075
- Source: derived

Given `transitclock.core.exclusiveBlockAssignments = false`
And block `B1` held by real vehicle `V1` and by schedule-based vehicle `S1`
When vehicle `V2` is matched to `B1`
Then `S1` is made unpredictable with an `Assignment Grabbed` event
And `V1` stays predictable on `B1`.

#### AT-MATCH-022 — Grabbed vehicle is re-matched on its next report (documented quirk)

- Covers: MATCH-352, MATCH-350, MATCH-341
- Source: derived (see the Quirk under MATCH-352)

Given vehicle `V1` whose block `B1` was grabbed when `V1`'s own latest report had time `T` (`assignmentMethod = ASSIGNMENT_GRABBED`, `assignmentId` none, `unassignedTime = T`)
When `V1` reports at `T + 30 000` with `BLOCK_ID` assignment `B1`
Then `hasNewAssignment` is true, because `"B1"` differs from none
And `previousAssignmentProblematic` is false
And `V1` is matched to its assignment again (branch (b) of MATCH-011).

A reimplementation that chooses to implement the intended two-hour memory instead must replace this test with its negation and record the decision.

#### AT-MATCH-023 — End of block

- Covers: MATCH-090, MATCH-091, MATCH-092, MATCH-096, MATCH-099, MATCH-011
- Source: derived

Given vehicle `V1` predictable on block `B1` (with a schedule), whose feed sends `BLOCK_ID` `B1` on every report
When a report is matched within 50 m before the last stop of the last trip of `B1`
Then `MatchProcessor` is invoked for that match first
And then an `End of block` event is created with description `Block assignment B1 ended for vehicle so it was made unpredictable.`, predictable = false, becameUnpredictable = true
And at that point `V1` has no block, `assignmentId` none, `assignmentMethod = ASSIGNMENT_TERMINATED`
And the same report is processed a second time
And in that second pass every candidate on the last trip within 250 m of its end is discarded, so `V1` is not matched to `B1` again unless it can be matched elsewhere on the block
And when the second pass finds no match, `V1` ends with no block, `assignmentId = "B1"` and `assignmentMethod` none (MATCH-070 step 4 overwrites the terminated marker)
And the report appears twice at the front of `V1`'s AVL history
And, when the second pass finds no match, it does not refresh the vehicle data cache at its end and queues no vehicle-state row; the outer pass queues one row and refreshes the cache at its end (MATCH-095 has refreshed it once before).

Given instead that `V1`'s feed carries no assignment (`UNSET`) and the auto-assigner is disabled
Then the second pass pushes the report onto `V1`'s AVL history a second time, as above, and changes nothing else; `V1` ends with `assignmentId` none and `assignmentMethod = ASSIGNMENT_TERMINATED`.

#### AT-MATCH-024 — Invalid assignment for a predictable vehicle with the default limit

- Covers: MATCH-080, MATCH-081, MATCH-099
- Source: derived (`0 < 0` is false)

Given `transitclock.core.allowableBadAssignments = 0` and `transitclock.avl.unpredictableAssignmentsRegEx = "OUT"`
And vehicle `V1` predictable with `assignmentId = "B1"`
When a report with `BLOCK_ID` assignment `OUT` is processed
Then an `Assignment Changed` event is created with description `VehicleId=V1 was assigned to blockId=B1 but received 0 null assignments in a row, which is configured by transitclock.core.allowableBadAssignments to be too many, so making vehicle unpredictable.`
And `V1` is not predictable
And `V1`'s block is still `B1` and `assignmentId` is still `B1`.

#### AT-MATCH-025 — AVL conflict event

- Covers: MATCH-072, MATCH-099
- Source: derived (threshold 500 m, strict)

Given a vehicle that has just been matched to a trip whose start time is in the past (as MATCH-072 and its Quirk compute it), at a match location 500.1 m from the AVL location (with the default distance limits, possible only for a layover or deadhead match)
When the state has been updated from the assignment
Then an `AVL Conflict` event is created with predictable = true and becameUnpredictable = false, and the vehicle stays predictable
And at 500.0 m no `AVL Conflict` event is created
And if the trip's start time is in the future no `AVL Conflict` event is created at any distance
And in every case MATCH-070 step 2 has already created one `Predictable` event.

#### AT-MATCH-026 — The processor itself does not reject old reports

- Covers: MATCH-001, MATCH-003
- Source: derived

Given a vehicle whose current report has AVL time `T`
When `processAvlReport` is called directly with a report for the same vehicle at `T − 10 000`
Then that report becomes the vehicle's current report, is stored in the timeout handler's map, is queued for the database, and goes through MATCH-011
And `lastAvlReportTime()` is unchanged.

#### AT-MATCH-027 — Fields of a vehicle event

- Covers: MATCH-098, MATCH-095
- Source: derived

Given vehicle `V1` whose current report has AVL time `T` and location (38.9, −77.4), and whose current match is on trip `t1` of block `B1` (service ID `wk`, route ID `r5`, route short name `5A`) on the stop path ending at stop `s9`
When the vehicle is made unpredictable at system time `N` with event type `No progress`
Then the event has time `N`, AVL time `T`, vehicle ID `V1`, the report's location, route ID `r5`, route short name `5A`, block ID `B1`, service ID `wk`, trip ID `t1`, stop ID `s9`, supervisor none, predictable = false and becameUnpredictable = true
And when an already unpredictable vehicle with no match is made unpredictable again, an event is still created, with route, block, service, trip and stop all none and becameUnpredictable = false.

#### AT-MATCH-028 — Reports for one vehicle are processed one at a time

- Covers: MATCH-010
- Source: derived (property; no numeric expectation)

Given two reports `r1` and `r2` for the same vehicle submitted from two threads at once, and a timeout pass running concurrently
Then the resulting vehicle state equals the state produced by running the three operations one after another in some order
And the AVL history contains `r1` and `r2` exactly once each
And two reports for different vehicles may be processed at the same time.

### 6.2 Spatial matching

#### AT-MATCH-030 — No trips, no candidates

- Covers: MATCH-110
- Source: existing test `transitclock/src/test/java/org/transitclock/core/SpatialMatcherTest.java` `getSpatialMatches_nullTripListReturnsEmpty()`, `getSpatialMatches_emptyTripListReturnsEmpty()`

Given any report and block
When candidates for a new assignment are requested with a null trip list, or with an empty trip list
Then the result is an empty list (not null) in both cases.

#### AT-MATCH-031 — Matching types

- Covers: MATCH-100
- Source: existing test `transitclock/src/test/java/org/transitclock/core/SpatialMatcherTest.java` `matchingType_enumValuesAreStable()`

Then the matching types are exactly `STANDARD_MATCHING`, `AUTO_ASSIGNING_MATCHING`, in that order.

#### AT-MATCH-032 — Local minima become candidates

- Covers: MATCH-101, MATCH-108
- Source: derived (trace of MATCH-101 steps 7–9 with limit 60 m, heading check passing)

Given a trip with one stop path of six segments, no layover stop, and an AVL location whose distances to segments 0…5 are 80, 40, 20, 50, 30, 100 m

| Segment | d | closer than previous? | within 60? | pending after | emitted |
|---|---|---|---|---|---|
| 0 | 80 | yes (∞) | no | none | — |
| 1 | 40 | yes | yes | seg 1 | — |
| 2 | 20 | yes | yes | seg 2 | — |
| 3 | 50 | no | — | none | seg 2 |
| 4 | 30 | yes | yes | seg 4 | — |
| 5 | 100 | no | — | none | seg 4 |

Then the candidates are, in order, segment 2 and segment 4, with `distanceToSegment` 20 and 30.

#### AT-MATCH-033 — Equal distance ends a run; a trailing minimum is flushed

- Covers: MATCH-101, MATCH-108
- Source: derived

Given a trip with one stop path and no layover stop

| Distances to segments 0… | Candidates |
|---|---|
| 30, 30 | segment 0 only (segment 1 is not strictly closer, so segment 0 is emitted; nothing is pending at the end) |
| 50, 40, 30 | segment 2 only (emitted by the final flush) |
| 70, 65 | none |
| 60 | none (60 is not strictly less than the limit 60) |
| 59.9 | segment 0 |

#### AT-MATCH-034 — A closer segment that fails the heading check does not discard the pending candidate

- Covers: MATCH-101, MATCH-103
- Source: derived

Given `transitclock.core.maxHeadingOffsetFromSegment = 30`, a report with heading 90 and speed 10 m/s
And a trip with no layover stop and three segments at distances 40, 30, 90 m with headings 90, 270, 90
Then segment 0 becomes pending; segment 1 is closer but its heading differs by 180, so pending stays segment 0; segment 2 is not closer, so segment 0 is emitted
And the only candidate is segment 0.

#### AT-MATCH-035 — Heading check

- Covers: MATCH-103
- Source: derived (delta = |v − s|, folded to [0, 180], strict `<`)

| Vehicle heading | Segment heading | Limit | delta | Passes |
|---|---|---|---|---|
| NaN | 123 | 10 | — | yes |
| 350 | 10 | 30 | 340 → 20 | yes |
| 350 | 10 | 20 | 20 | no |
| 90 | 270 | 360 | 180 | yes |
| 90 | 270 | 180 | 180 | no |
| 45 | 45 | 0 | 0 | no |

And a report with heading 200 and speed 1.4 m/s has no heading (below `minSpeedForValidHeading` 1.5); with speed 1.5 m/s, or with no speed, its heading is 200.

#### AT-MATCH-036 — Maximum distance precedence

- Covers: MATCH-104
- Source: derived

| Matching type | Stop path max | Route max | Result (m) |
|---|---|---|---|
| standard | unset | unset | 60.0 (`maxDistanceFromSegment`) |
| standard | unset | 120.0 | 120.0 |
| standard | 30.0 | 120.0 | 30.0 |
| auto-assigning | unset | 120.0 | 60.0 (`maxDistanceFromSegmentForAutoAssigning`; the route value is ignored) |
| auto-assigning | 30.0 | 120.0 | 30.0 |

#### AT-MATCH-037 — Layover allowance

- Covers: MATCH-105, MATCH-101
- Source: derived (`max(1.5 × distance(L, P), 2000)`, strict `<`)

| Layover is first stop of block | distance(L, P) | distance(AVL, L) | Within allowance |
|---|---|---|---|
| yes | — | 50 000 m | yes |
| no | 500 m | 1999 m | yes (allowance 2000) |
| no | 500 m | 2000 m | no |
| no | 2000 m | 2500 m | yes (allowance 3000) |
| no | 2000 m | 3000 m | no |

And when within the allowance the layover candidate has `distanceAlongSegment =` the length of the stop path's last segment and `distanceToSegment =` the actual distance to that segment, whatever the heading.

#### AT-MATCH-038 — Trips with the same pattern share candidates

- Covers: MATCH-110, MATCH-111
- Source: derived

Given a block whose active trips at index 2 and 4 have the same trip-pattern ID and the trip at index 3 has a different one
And the scan of trip 2 yields candidates at (stop path 3, segment 1) and (stop path 7, segment 0)
And trip 4 is not the last trip of the block (so the end-of-block filter of MATCH-116 does not apply)
When candidates are computed for trips 2, 3, 4
Then trip 4 is not scanned
And the result contains, after trip 3's candidates, two candidates with trip index 4 and the same stop-path index, segment index, `distanceToSegment` and `distanceAlongSegment` as trip 2's.

#### AT-MATCH-039 — End-of-block filter

- Covers: MATCH-116, MATCH-159
- Source: derived (threshold 250 m, strict)

Given a block with a schedule whose last trip has length 1200 m

| Candidate | Kept |
|---|---|
| last trip, 951 m from its beginning (249 m remaining) | no |
| last trip, 950 m from its beginning (250 m remaining) | yes |
| any other trip, 1199 m from its beginning | yes |

And for a no-schedule block all three are kept.

#### AT-MATCH-040 — Forward search distance

- Covers: MATCH-120
- Source: derived

| Time since previous matched report | Stop path `max_speed` | Search distance |
|---|---|---|
| 30 s | unset | 31.3 × 1.2 × 30 + 200 = 1326.8 m |
| 0 s | unset | 200.0 m |
| 30 s | 15.0 m/s | 15.0 × 30 = 450.0 m |

Given a previous match 40 m along a 100 m segment and following segments of 100 m each, and a search distance of 200 m
Then `searched` starts at −40 and is −40, 60, 160, 260 before the 1st, 2nd, 3rd, 4th segment; the first three segments are examined and the fourth is not.

#### AT-MATCH-041 — A location behind the previous match is clamped, not matched backwards

- Covers: MATCH-101, MATCH-120
- Source: derived (MATCH-101 step 4)

Given a previous match at (trip 0, stop path 2, segment 1) with `distanceAlongSegment = 80.0`, more than 250 m from the end of the block (MATCH-120 step 6)
And no layover stop in the range searched after that segment
When the next report projects onto that same segment at 30.0 m along and 5 m from it, and is more than 60 m from every later segment searched
Then the single candidate is at (trip 0, stop path 2, segment 1) with `distanceAlongSegment = 80.0` and `distanceToSegment = 5`.

#### AT-MATCH-042 — End-of-block candidate

- Covers: MATCH-120
- Source: derived (threshold 250 m, strict)

Given a block with a schedule and a previous match on its last trip with 249 m remaining to the end of the trip
When candidates are computed for the next report, wherever it is
Then the last candidate in the list is at the last stop path of that trip, on its last segment, with `distanceAlongSegment =` that segment's length and `distanceToSegment = NaN`
And with 250 m remaining no such candidate is added
And on a no-schedule block no such candidate is ever added.

#### AT-MATCH-043 — Match without heading information

- Covers: MATCH-130
- Source: existing test `transitclock/src/test/java/org/transitclock/core/SpatialMatcherTest.java` `problemMatch_nullMatchReturnsFalse()`, `problemMatch_layoverShortCircuitsToFalse()`, `problemMatch_validHeadingShortCircuitsToFalse()`, `problemMatch_noHeadingAndNoPreviousAvlReportIsAProblem()`

| Match | Report heading | Earlier report more than 100 m away | Result |
|---|---|---|---|
| none | any | any | false |
| a layover | any | any | false |
| not a layover | 180.0 | any | false |
| not a layover | NaN | none | true |

#### AT-MATCH-044 — Direction inferred from two reports

- Covers: MATCH-130, MATCH-348
- Source: derived

Given a report without heading matched at (stop path 4, 50 m along) of a trip, not a layover
And an earlier report 150 m away and 60 s older whose first non-layover candidate on the same trip is at (stop path 3, 200 m along)
Then the result is false (the earlier candidate is at or before the match)
And if the earlier report's candidate is instead at (stop path 5, 10 m along) the result is true
And if the earlier report is 25 minutes older the result is true.

### 6.3 Spatial match helpers

The tests in this subsection transcribed from `SpatialMatchTest.java` use one
fixture: block `block-1` with one trip (unless stated) of N stop paths, each a
single segment of the same length `L` (from (0.0, 0.0) to (0.0, 0.002),
roughly 222 m; the tests only use `L` symbolically), no layover stops unless
stated, `beforeStopDistance = afterStopDistance = 50`, AVL time
1 700 000 000 000 and `distanceToSegment = 0`.

#### AT-MATCH-050 — Distances within a stop path

- Covers: MATCH-154, MATCH-155
- Source: existing test `transitclock/src/test/java/org/transitclock/core/SpatialMatchTest.java` `getters_reflectConstructorArgs()`, `distanceAlongStopPath_equalsDistanceAlongSegmentWhenOnFirstSegment()`, `distanceRemainingInStopPath_isSegmentLengthMinusProgress()`

| Match | Expected |
|---|---|
| stop path 0, segment 0, along 50.0 | getters return trip 0, stop path 0, segment 0, 50.0, 0.0 and the AVL time |
| stop path 0, segment 0, along 60.0 | distance along stop path = 60.0 |
| stop path 0, segment 0, along 30.0 | distance remaining in stop path = `L − 30.0` |

#### AT-MATCH-051 — At-stop determination

- Covers: MATCH-150, MATCH-151
- Source: existing test `transitclock/src/test/java/org/transitclock/core/SpatialMatchTest.java` `atStop_nearEndOfPathIsAtStop()`, `atStop_justAfterPreviousStopIsAtBeginningStop()`, `atStop_inMiddleOfPathIsNotAtStop()`, `atStop_layoverStopAlwaysCountsAsAtStop()`, `isAtStopByTripAndPath_matchesWhenAtSpecifiedStop()`

| Match | `atStop` | `atEndOfPathStop` | `getAtEndStop` | `getAtBeginningStop` |
|---|---|---|---|---|
| stop path 0, along `L − 10` | (trip 0, stop path 0) | true | set | none |
| stop path 1, along 10.0 | (trip 0, stop path 0) | false; `atBeginningOfPathStop` true | none | set |
| stop path 1, along `L / 2` | none | false | none | none |
| stop path 0 ending at a layover stop, along `L / 2` | (trip 0, stop path 0) | true | set | none |

And for the first row `isAtStop(0, 0)` is true and `isAtStop(0, 1)` is false.

#### AT-MATCH-052 — Crow-flies travel time

- Covers: MATCH-232
- Source: derived (1000 m at 4 m/s, remainder at 10 m/s)

| Distance (m) | Seconds | Result (ms) |
|---|---|---|
| 0 | 0 | 0 |
| 400 | 400 / 4 = 100 | 100 000 |
| 1000 | 250 | 250 000 |
| 1500 | 250 + 500 / 10 = 300 | 300 000 |
| 3000 | 250 + 200 = 450 | 450 000 |
| 10 | 2.5 | 2 500 |

#### AT-MATCH-053 — Last trip of block

- Covers: MATCH-159
- Source: existing test `transitclock/src/test/java/org/transitclock/core/SpatialMatchTest.java` `isLastTripOfBlock_trueOnlyOnFinalTrip()`, `isLastTripOfBlock_falseWhenMoreTripsFollow()`

Given a block with one trip, then a match on trip 0 is on the last trip of the block
And given a block with two trips, a match on trip 0 is not.

#### AT-MATCH-054 — Ordering of matches

- Covers: MATCH-162
- Source: existing test `transitclock/src/test/java/org/transitclock/core/SpatialMatchTest.java` `lessThan_comparesByTripStopSegmentThenDistance()`, `lessThan_comparesByDistanceAlongSegmentWhenIndicesEqual()`

| a | b | `a.lessThan(b)` | `a.lessThanOrEqualTo(b)` |
|---|---|---|---|
| stop path 0, along 50 | stop path 1, along 10 | true | true |
| stop path 1, along 10 | stop path 0, along 50 | false | false |
| stop path 0, along 50 | stop path 0, along 50 | false | true |
| stop path 0, along 30 | stop path 0, along 60 | true | true |
| stop path 0, along 60 | stop path 0, along 30 | false | false |

#### AT-MATCH-055 — Number of stops between matches

- Covers: MATCH-163
- Source: existing test `transitclock/src/test/java/org/transitclock/core/SpatialMatchTest.java` `numberStopsBetweenMatches_singleTripCountsStopPathsTraversed()`, `numberStopsBetweenMatches_crossingTripIncludesIntermediateStops()`

| m1 | m2 | Result |
|---|---|---|
| trip 0, stop path 1 | trip 0, stop path 3 | 2 |
| trip 0, stop path 2 (trip 0 has 5 stop paths) | trip 1, stop path 3 | (3 − 2) + 5 = 6 |

#### AT-MATCH-056 — Layover and wait stop

- Covers: MATCH-152
- Source: existing test `transitclock/src/test/java/org/transitclock/core/SpatialMatchTest.java` `isLayoverAndWaitStop_delegateToBlock()`, `isLayover_falseForNoScheduleBlocks()`

Given a block with a schedule that reports stop path 1 of trip 0 as a layover and a wait stop
Then a match on that stop path is a layover and is a wait stop
And given a no-schedule block that reports the same, the match is not a layover.

#### AT-MATCH-057 — Indices, stop path and segment accessors

- Covers: MATCH-165
- Source: existing test `transitclock/src/test/java/org/transitclock/core/SpatialMatchTest.java` `getIndices_returnsIndependentIndicesInstance()`, `getStopPath_delegatesToTrip()`, `getSegmentVector_returnsLastSegmentOfCurrentStopPath()`

Given a match on (trip 0, stop path 1, segment 0)
Then `getIndices()` returns indices equal to (0, 1, 0), and a second call returns a distinct object
And `getStopPath()` is the trip's stop path 1
And, for a match on stop path 0, whose only segment is segment 0, `getSegmentVector()` is that segment.

#### AT-MATCH-058 — Scheduled wait-stop time when the schedule cannot be read

- Covers: MATCH-153
- Source: existing test `transitclock/src/test/java/org/transitclock/core/SpatialMatchTest.java` `getScheduledWaitStopTimeSecs_returnsMinusOneOnException()`

Given a match whose stop's schedule time cannot be obtained
Then `getScheduledWaitStopTimeSecs()` is −1 and `getScheduledWaitStopTime()` is −1.

#### AT-MATCH-059 — Distance from the beginning of a trip

- Covers: MATCH-157, MATCH-158, MATCH-159
- Source: derived (stop path 0 is excluded from all sums)

Given a trip whose stop paths 0…3 have lengths 10, 500, 300, 400 m (trip length 500 + 300 + 400 = 1200 m)

| Match | Distance from beginning | `awayFromTerminals(100)` | `withinDistanceOfEndOfTrip(250)` |
|---|---|---|---|
| stop path 0, 5 m along | 0 | false | false |
| stop path 1, 99 m along | 99 | false | false |
| stop path 1, 100 m along | 100 | true | false |
| stop path 2, 120 m along | 500 + 120 = 620 | true | false |
| stop path 3, 150 m along | 800 + 150 = 950 (250 left) | true | false |
| stop path 3, 151 m along | 951 (249 left) | true | true |
| stop path 3, 301 m along | 1101 (99 left) | false | true |

#### AT-MATCH-060 — Distance between matches

- Covers: MATCH-160
- Source: derived

Given the trip of AT-MATCH-059

| a | b | Result |
|---|---|---|
| stop path 1, 100 m along | stop path 1, 160 m along | 0 − 100 + 160 = 60 |
| stop path 1, 100 m along | stop path 3, 50 m along | (500 + 300) − 100 + 50 = 750 |
| stop path 2, 0 m along | stop path 2, 0 m along | 0 |

#### AT-MATCH-061 — Traversed wait stop

- Covers: MATCH-161
- Source: derived

Given a trip where only stop path 2 ends at a wait stop

| a | b | Result |
|---|---|---|
| stop path 1, mid-path (not at a stop) | stop path 3, mid-path | true (stop path 2 lies between) |
| stop path 3, mid-path | stop path 4, mid-path | false |
| stop path 2, within 50 m of its end | stop path 2, same place | true (`a.atStop` is the wait stop) |
| stop path 1, mid-path | stop path 2, mid-path | false (stop path 2 is `b`'s and is not walked; `b` is not at the stop) |

### 6.4 Indices

#### AT-MATCH-070 — Ordering and equality of indices

- Covers: MATCH-183, MATCH-182, MATCH-186
- Source: existing test `transitclock/src/test/java/org/transitclock/core/IndicesTest.java` `lessThanComparesTripIndexFirst()`, `lessThanBreaksTiesByStopPathThenSegment()`, `equalsConsidersAllIndices()`, `cloneProducesDistinctButEqualInstance()`, `equalStopPathIgnoresSegmentIndex()`, `beforeBeginningOfBlockChecksTripIndexSignOnly()`, `atBeginningOfTripRequiresBothStopPathAndSegmentZero()`, `gettersReflectConstructorArgs()`

Given indices written (trip, stop path, segment) with no block

| Expression | Result |
|---|---|
| (0, 5, 5) `lessThan` (1, 0, 0) | true |
| (1, 0, 0) `lessThan` (0, 5, 5) | false |
| (0, 1, 9) `lessThan` (0, 2, 0) | true |
| (0, 2, 1) `lessThan` (0, 2, 2) | true |
| (0, 2, 2) `lessThan` (0, 2, 2) | false |
| (1, 2, 3) `equals` (1, 2, 3) | true |
| (1, 2, 3) `equals` (1, 2, 4), (1, 3, 3) or (2, 2, 3) | false |
| a copy of (1, 2, 3) | equal to, and distinct from, the original |
| (1, 2, 3) `equalStopPath` (1, 2, 9) | true |
| (1, 2, 3) `equalStopPath` (1, 3, 3) | false |
| (−1, 0, 0) `beforeBeginningOfBlock` | true |
| (0, 0, 0) `beforeBeginningOfBlock` | false |
| (3, 0, 0) `atBeginningOfTrip` | true |
| (3, 0, 1) and (3, 1, 0) `atBeginningOfTrip` | false |
| getters of (4, 7, 2) | trip 4, stop path 7, segment 2 |

#### AT-MATCH-071 — Increment rolls over segments, stop paths and trips

- Covers: MATCH-180, MATCH-185, MATCH-189
- Source: derived

Given a block with a schedule of two trips, each with two stop paths of two segments
When indices (0, 0, 0) are incremented repeatedly
Then they take the values (0, 0, 1), (0, 1, 0), (0, 1, 1), (1, 0, 0), (1, 0, 1), (1, 1, 0), (1, 1, 1), (2, 0, 0)
And at (2, 0, 0) `pastEndOfBlock` is true, while at every earlier value it is false
And constructing indices (0, 2, 0) or (0, 0, 2) for this block fails.

#### AT-MATCH-072 — Increment on a no-schedule block loops until the trip's end time

- Covers: MATCH-180, MATCH-182, MATCH-184, MATCH-185
- Source: derived

Given a no-schedule block with one trip that ends at 10:00:00 (36 000 s) and has two stop paths of one segment each
When indices (0, 1, 0) are incremented with an epoch time whose time of day is 09:59:59
Then the result is (0, 0, 0)
And when incremented with a time of day of 10:00:01 the result is (1, 0, 0) and `pastEndOfBlock` is true
And `pastEndOfBlock` of (0, 0, 0) is false at 10:00:00 and true at 10:00:01
And `decrementStopPath` of (0, 0, 0) is (0, 1, 0)
And (0, 1, 0) `isEarlierStopPathThan` (0, 0, 0) is false, and (0, 0, 0) `isEarlierStopPathThan` (0, 1, 0) is true.

#### AT-MATCH-073 — Stepping by stop path

- Covers: MATCH-181, MATCH-182, MATCH-188
- Source: derived

Given the two-trip block with a schedule of AT-MATCH-071

| Start | Operation | Result |
|---|---|---|
| (0, 0, 1) | `incrementStopPath` | (0, 1, 0) |
| (0, 1, 1) | `incrementStopPath` | (1, 0, 0) |
| (1, 0, 0) | `decrementStopPath` | (0, 1, 1) (last segment of the previous stop path) |
| (0, 0, 1) | `decrementStopPath` | trip index −1: before the beginning of the block |
| (1, 0, 0) | `getPreviousStopPath` | stop path 1 of trip 0 |
| (0, 0, 0) | `getPreviousStopPath` | none |

And for the one-trip no-schedule block of AT-MATCH-072, `getPreviousStopPath` of (0, 0, 0) is stop path 1 of trip 0.

### 6.5 Temporal difference

#### AT-MATCH-080 — Construction

- Covers: MATCH-200
- Source: existing test `transitclock/src/test/java/org/transitclock/core/TemporalDifferenceTest.java` `intConstructorRoundTrips()`, `longConstructorNarrowsToInt()`

| Constructed from | `getTemporalDifference()` |
|---|---|
| int 60 000 | 60 000 |
| int −60 000 | −60 000 |
| int 0 | 0 |
| 64-bit 3 600 000 | 3 600 000 |

#### AT-MATCH-081 — addTime

- Covers: MATCH-202
- Source: existing test `transitclock/src/test/java/org/transitclock/core/TemporalDifferenceTest.java` `addTimeWhenLateMakesMoreLate()`, `addTimeWhenEarlyScalesByEarlyToLateRatio()`, `addTimeWhenOnTimeScalesByEarlyToLateRatio()`; last row derived

Given `earlyToLateRatio = 3.0`

| Start | `addTime` | Result |
|---|---|---|
| −60 000 | 30 000 | −90 000 |
| 60 000 | 30 000 | 60 000 + 30 000 / 3.0 = 70 000 |
| 0 | 30 000 | 10 000 |
| 10 000 | 10 000 | truncate(10 000 + 3333.33…) = 13 333 (derived) |

#### AT-MATCH-082 — Early and late tests are strict

- Covers: MATCH-203
- Source: existing test `transitclock/src/test/java/org/transitclock/core/TemporalDifferenceTest.java` `isEarlierThanIsStrict()`, `isLaterThanIsStrict()`, `isWithinBoundsWithExplicitArgsIsInclusiveAtBoundary()`

| d (ms) | `isEarlierThan(30)` | `isLaterThan(30)` | `isWithinBounds(30, 30)` |
|---|---|---|---|
| 30 000 | false | false | true |
| 30 001 | true | false | false |
| 29 999 | false | false | true |
| −30 000 | false | false | true |
| −30 001 | false | true | false |
| −60 000 | false | true | false |

#### AT-MATCH-083 — Default bounds are exclusive

- Covers: MATCH-204, MATCH-205
- Source: existing test `transitclock/src/test/java/org/transitclock/core/TemporalDifferenceTest.java` `noArgIsWithinBoundsUsesStrictLessThan()`; initial-matching rows derived from the same code shape

| d (ms) | `isWithinBounds()` (900 s early, 5400 s late) |
|---|---|
| 900 000 | false |
| 899 999 | true |
| −5 400 000 | false |
| −5 399 999 | true |

| d (ms) | `isWithinBoundsForInitialMatching()` (600 s early, 1200 s late) |
|---|---|
| 600 000 | false |
| 599 999 | true |
| −1 200 000 | false |
| −1 199 999 | true |

#### AT-MATCH-084 — Scoring

- Covers: MATCH-201
- Source: existing test `transitclock/src/test/java/org/transitclock/core/TemporalDifferenceTest.java` `betterThanNullIsAlwaysTrue()`, `betterThanPenalizesEarlinessByRatio()`, `betterThanIsStrict()`, `betterThanOrEqualToNullIsTrue()`; last two rows derived

Given `earlyToLateRatio = 3.0`

| a | b | `a.betterThan(b)` | `a.betterThanOrEqualTo(b)` |
|---|---|---|---|
| any | none | true | true |
| −60 000 (score 60 000) | 60 000 (score 180 000) | true | true |
| 60 000 | −60 000 | false | false |
| −60 000 | −60 000 | false | true |
| 20 000 (score 60 000) | −60 000 (score 60 000) | false | true (derived) |
| 0 | −1 | true | true (derived) |

#### AT-MATCH-085 — String form

- Covers: MATCH-207
- Source: existing test `transitclock/src/test/java/org/transitclock/core/TemporalDifferenceTest.java` `toStringTagsEarlyOnTimeLate()`

Then the string form of a positive difference contains `(early)`, of zero contains `(ontime)`, and of a negative difference contains `(late)`.

### 6.6 Temporal matching and travel time

#### AT-MATCH-090 — Time along a stop path

- Covers: MATCH-238
- Source: derived

Given a stop path 400 m long with four travel-time segments of 10 000, 20 000, 30 000 and 40 000 ms (`segLen` = 100 m)

| Distance along stop path | idx | frac | To end of stop path | From beginning |
|---|---|---|---|---|
| 0 | 0 | 0 | 10 000 + 20 000 + 30 000 + 40 000 = 100 000 | 0 |
| 150 | 1 | 0.5 | 10 000 + 30 000 + 40 000 = 80 000 | 10 000 + 10 000 = 20 000 |
| 250 | 2 | 0.5 | 15 000 + 40 000 = 55 000 | 30 000 + 15 000 = 45 000 |
| 400 | 4 → capped 3 | 1.0 | 0 | 60 000 + 40 000 = 100 000 |

#### AT-MATCH-091 — Expected travel time between matches

- Covers: MATCH-240
- Source: derived

Given a block with a schedule and a trip whose stop paths 1, 2 and 3 each have the travel times of AT-MATCH-090, with stop times 15 000 ms (stop path 1) and 20 000 ms (stop path 2), and no wait stops

| m1 | m2 | Arithmetic | Result (ms) |
|---|---|---|---|
| stop path 1, 150 m | stop path 1, 250 m | 80 000 − 100 000 + 45 000 | 25 000 |
| stop path 1, 150 m | stop path 1, 150 m | 80 000 − 100 000 + 20 000 | 0 |
| stop path 1, 150 m | stop path 2, 150 m | 80 000 + 15 000 + 20 000 | 115 000 |
| stop path 1, 150 m | stop path 3, 150 m | 80 000 + 15 000 + (100 000 + 20 000) + 20 000 | 235 000 |
| stop path 2, 150 m | stop path 1, 150 m | m2 is before m1 | 0 |

#### AT-MATCH-092 — Wait stop holds the vehicle until scheduled departure

- Covers: MATCH-240, MATCH-241
- Source: derived

Given the trip of AT-MATCH-091 except that stop path 1 ends at a wait stop with scheduled departure 08:05:00 (29 100 s)
And `m1` at stop path 1, 150 m and `m2` at stop path 2, 150 m

| Time of day | After steps 2–3 | Wait adjustment | Result (ms) |
|---|---|---|---|
| 08:00:00 (28 800 s) | 95 000 | 28 800 000 + 95 000 < 29 100 000, so t = (29 100 − 28 800) × 1000 = 300 000 | 300 000 + 20 000 = 320 000 |
| 08:04:00 (29 040 s) | 95 000 | 29 040 000 + 95 000 = 29 135 000 ≥ 29 100 000, unchanged | 95 000 + 20 000 = 115 000 |

#### AT-MATCH-093 — Schedule comparison for a new assignment

- Covers: MATCH-211, MATCH-210
- Source: derived

Given a trip starting at 08:00:00 (28 800 s), with a schedule

| Travel time to candidate | AVL time of day | early = start + travel − now | Result |
|---|---|---|---|
| 600 000 | 08:12:00 (29 520 000 ms) | 28 800 000 + 600 000 − 29 520 000 = −120 000 | −120 000 |
| 0 | 07:50:00 (28 200 000 ms) | 600 000 | none (not strictly below the 600 s early bound) |
| 0 | 07:50:00.001 | 599 999 | 599 999 |
| 0 | 08:20:00 (30 000 000 ms) | −1 200 000 | none |
| 0 | 08:19:59.999 | −1 199 999 | −1 199 999 |

And for a no-schedule trip the result is 0 whatever the time.

#### AT-MATCH-094 — Schedule comparison across midnight

- Covers: MATCH-211
- Source: derived

Given a trip starting at 23:50:00 (85 800 s) and a candidate at its beginning (travel 0)
When the AVL time of day is 00:05:00 (300 000 ms)
Then early = 85 800 000 − 300 000 = 85 500 000 (score 256 500 000); minus a day = −900 000 (score 900 000); plus a day = 171 900 000
And the result is −900 000 (15 minutes late), which is within the initial-matching bounds.

#### AT-MATCH-095 — Layover candidates are penalised unless first

- Covers: MATCH-210, MATCH-211, MATCH-202
- Source: derived

Given two candidates for a new assignment at AVL time of day 08:12:00: `A`, not a layover, with difference −120 000; and `B`, a layover with travel 0 on a trip starting at 08:14:00 (difference +120 000, score 360 000)

| List order | `B` after penalty | Winner |
|---|---|---|
| `[A, B]` | 120 000 + 1 200 000 / 3.0 = 520 000 (score 1 560 000) | `A` (score 120 000) |
| `[B, A]` | no penalty; score 360 000 | `A` (120 000 is strictly better) |

And given two candidates with equal scores, the one earlier in the list wins.

#### AT-MATCH-096 — Single candidate on a no-schedule trip

- Covers: MATCH-210, MATCH-220
- Source: derived

Given a list holding exactly one spatial candidate whose trip is a no-schedule trip
Then both the schedule comparison and the ongoing comparison return that candidate with temporal difference 0, without consulting travel times.

#### AT-MATCH-097 — Ongoing match: greedy selection

- Covers: MATCH-220, MATCH-223
- Source: derived

Given a predictable vehicle, 60 000 ms since its previous matched report, and non-layover candidates in list order with expected travel times from the previous match as shown

| Candidates (expected ms) | Differences | Selected |
|---|---|---|
| 50 000, 70 000 | −10 000 (score 10 000), +10 000 (score 30 000) | first; the second is not better, and the search stops |
| 70 000, 55 000 | +10 000 (score 30 000), −5 000 (score 5 000) | second |
| 50 000, 50 000 | −10 000, −10 000 | second (ties go to the later candidate) |
| 30 000, 90 000, 58 000 | −30 000, +30 000 (score 90 000), −2 000 | first; the search stops at the second and never examines the third |

#### AT-MATCH-098 — Ongoing match: temporally implausible candidates are rejected only beyond two minutes

- Covers: MATCH-220, MATCH-204
- Source: derived

Every candidate is a match that is not at a layover, so the difference is expected − elapsed (MATCH-220 step 2d).

| Expected (ms) | Elapsed (ms) | Difference | Outcome |
|---|---|---|---|
| 130 000 | 6 000 000 | −5 870 000 (later than 5 400 000) | rejected |
| 100 000 | 6 000 000 | −5 900 000 | accepted (expected ≤ 120 000) |
| 1 200 000 | 200 000 | +1 000 000 (earlier than 900 000) | rejected |
| 120 000 | 6 000 000 | −5 880 000 | accepted (120 000 is not > 120 000) |

#### AT-MATCH-099 — Waiting at a layover

- Covers: MATCH-220, MATCH-221
- Source: derived

Given a previous match at a layover, made from a report at AVL time `T − 30 000`
And the report being processed has AVL time `T`
And a candidate at the same layover (expected travel time 0)

| Scheduled departure of the layover (epoch) | Difference |
|---|---|
| `T + 60 000` | 0 |
| `T` | 0 (the test is `T > departure`, strict) |
| `T − 1` | −1 |
| `T − 90 000` | −90 000 |

The comparison uses the AVL time of the report being processed, not that of the previous report.

And for a layover candidate on a *different* stop path with expected time (including the crow-flies term) 20 000 and elapsed 30 000, the difference is 0
And with expected 40 000 and elapsed 30 000 the difference is +10 000.

*The crow-flies term is added by the rule itself (MATCH-220 step 2c).*
Given the previous match is at the exact end of the last stop path of trip `a` (stop time 0), from a report 60 000 ms before `T`
And the candidate is on stop path 0 of the next trip `b`, a layover stop scheduled to depart at `T + 960 000`, with travel time 0
And the AVL location is at a distance from the last stop of trip `a` whose crow-flies travel time (MATCH-232) is 125 000 ms (500 m)
Then the expected time is 0 + 125 000 and the difference is +65 000. (Without the term it would be 0.)

*A wait stop between the matches uses the time of day of the previous report (MATCH-220 step 2b).*
Given stop paths of 1000 m, 100 000 ms travel time and 10 000 ms stop time, where the stop of stop path 2 is a wait stop scheduled to depart at 08:10:00
And the previous match is at 500 m on stop path 2, from a report at 08:05:00
And the candidate is at 500 m on stop path 3, not a layover, for a report at 08:12:00
Then the expected time is 300 000 (held from 08:05:00 until 08:10:00) + 50 000 = 350 000, elapsed is 420 000, and the difference is −70 000. (Using 08:12:00 as the time of day would give 110 000 − 420 000 = −310 000.)

#### AT-MATCH-100 — Problematic layover is skipped

- Covers: MATCH-222
- Source: derived

Given a previous match at a layover with `distanceToSegment = 10`
And candidates `[layover on the same stop path with distanceToSegment = 40, non-layover candidate]`, at an AVL time after the layover's scheduled departure
Then the layover candidate is skipped and only the second candidate is evaluated
And if the candidate list holds only the layover candidate, it is not skipped
And if the AVL time is before the scheduled departure, it is not skipped
And if the layover candidate's `distanceToSegment` is 10 or less, it is not skipped
And if the layover candidate's `distanceToSegment` is NaN, it **is** skipped (`NaN ≤ 10` is false)
And if the previous match's `distanceToSegment` is NaN and the candidate's is 0, it **is** skipped (`0 ≤ NaN` is false).

#### AT-MATCH-101 — Early departure from a layover

- Covers: MATCH-223
- Source: derived (thresholds 180 m, 300 s)

Given the best candidate so far is a layover with difference 0, and the next candidate `c` is not a layover and has difference `td` with a worse score

| `c` distance from beginning of trip | `td` | `c` becomes best |
|---|---|---|
| 180.1 m | +299 999 | yes |
| 180.0 m | +299 999 | no |
| 500 m | +300 000 | no |
| 500 m | +120 000 | yes |

#### AT-MATCH-102 — Deadhead reachability

- Covers: MATCH-230
- Source: existing test `transitclock/src/test/java/org/transitclock/core/TemporalMatcherTest.java` `matchToLayoverStopEvenIfOffRoute_emptyPotentialTripsReturnsNull()`, `matchToLayoverStopEvenIfOffRoute_returnsTripReachableByDeadhead()`, `matchToLayoverStopEvenIfOffRoute_tripAlreadyStartedReturnsNull()`; last two rows derived

Given a trip starting at 1000 s into the day whose first stop is at (47.6001, −122.3000), and a report at (47.6000, −122.3000), about 11 m away

| Trips | AVL time of day (ms) | Result |
|---|---|---|
| empty list | any | none |
| the trip | 940 000 (60 s before start) | the trip |
| the trip | 1 060 000 (60 s after start) | none |

And for a report 1500 m from the first stop (crow-flies time 300 000 ms): with 300 000 ms until the start the result is none; with 300 001 ms it is the trip (derived).

### 6.7 Schedule adherence

#### AT-MATCH-110 — Adherence at a stop

- Covers: MATCH-260, MATCH-261
- Source: existing test `transitclock/src/test/java/org/transitclock/core/RealTimeSchedAdhProcessorTest.java` `generate_returnsNullWhenNotPredictable()`, `generate_atWaitStopBeforeDepartureReturnsZero()`, `generate_atWaitStopAfterDepartureReturnsLateness()`, `generate_atRegularStopWithDepartureReturnsDifference()`, `generate_notAtStopAndNoUpcomingScheduledStopReturnsNull()`, `generate_atStopButScheduleTimeNullFallsThroughToUpcomingStop()`

Given a report at AVL time `T` = 1 700 000 000 000

| Vehicle | Scheduled departure (epoch) | Result (ms) |
|---|---|---|
| not predictable | — | none |
| at a wait stop | `T + 60 000` | 0 |
| at a wait stop | `T − 30 000` | −30 000 |
| at a stop that is not a wait stop | `T + 45 000` | +45 000 |
| not at a stop, and no later stop in the trip has a schedule time | — | none |
| at a stop that has no schedule time, and no later stop has one | — | none |

The last two rows are the required result (MATCH-260) and what the Java unit tests, which replace the lookup, assert. With a trip loaded from the database the Java fails there with a null-pointer error (Quirk under MATCH-260; AT-MATCH-187).

#### AT-MATCH-111 — Adherence between stops is projected to the next timed stop

- Covers: MATCH-260
- Source: derived

Given a predictable vehicle not at a stop, a report at 12:05:00, a next timed stop scheduled (arrival only, no departure time) at 12:10:00, and an expected travel time to the end of that stop path of 240 000 ms
Then adherence = (12:10:00 − 12:05:00) − 240 000 = 300 000 − 240 000 = +60 000 (one minute early)
And if that stop has a departure time of 12:10:00 and its stop path's stop time is 20 000 ms, adherence = 300 000 − (240 000 + 20 000) = +40 000.

#### AT-MATCH-112 — Stored adherence is hidden while unpredictable

- Covers: MATCH-261
- Source: existing test `transitclock/src/test/java/org/transitclock/core/CoreVehicleStateTest.java` `realTimeSchedAdh_isOnlyVisibleWhenPredictable()`

Given a vehicle state that is not predictable
When a schedule adherence of 15 000 ms is stored
Then `getRealTimeSchedAdh()` returns none.

#### AT-MATCH-113 — Effective schedule difference has the opposite sign

- Covers: MATCH-268
- Source: derived

Given a match on stop path 3, not at a stop, 100 m along a 400 m stop path (ratio 0.25), with schedule times 12:00:00 (43 200 s) at stop 2 and 12:05:00 (43 500 s) at stop 3
When the match's AVL time of day is 12:01:40 (43 300 s)
Then the effective schedule time is truncate(43 200 + 300 × 0.25) = 43 275 s
And the result is (43 300 − 43 275) × 1000 = +25 000, meaning 25 s **late**.

Given a match on stop path 0 of the first trip of a block, whose first stop is scheduled at 12:00:00

| AVL time of day | Result (ms) |
|---|---|
| 11:58:00 | 0 |
| 12:03:00 | +180 000 |

Given a match on stop path 0 of the trip at trip index 1 of a block, whose first stop is scheduled at 12:00:00, where the trip at trip index 0 ends at 11:50:00

| AVL time of day | `diff` | Result (ms) |
|---|---|---|
| 11:45:00 | −900 000 | `min(0, 11:45:00 − 11:50:00) = min(0, −300 000)` = −300 000 (early: the previous trip is still scheduled to be running) |
| 11:50:00 | −600 000 | `min(0, 0)` = 0 |
| 11:58:00 | −120 000 | `min(0, +480 000)` = 0 |
| 12:00:00 | 0 | 0 (`diff ≥ 0`; the previous trip is not consulted) |
| 12:03:00 | +180 000 | +180 000 (`diff ≥ 0`; the previous trip is not consulted — applying `min(0, +780 000)` here would wrongly give 0) |

Given a match 960 m along a 1000 m stop path 1, at that path's stop (`atStop` set), with schedule times 08:00:00 at stop 0 and 08:10:00 at stop 1
When the match's AVL time of day is 08:10:00
Then the result is 0 (step 2: measured against the stop). Interpolating as in step 3 would wrongly give +24 000.

#### AT-MATCH-187 — Untimed stops between timed stops

- Covers: MATCH-260, MATCH-268
- Source: derived; the arithmetic is shown. The Java system fails on every report
  of this test (Quirk on untimed stops under MATCH-260), so the values are the
  required behaviour, not Java's.

Given a trip on a schedule-based block with stops S1 (08:00:00), S2 (08:05:00), S3 (no arrival or departure time) and S4 (08:20:00)
And stop paths of 1000 m from S2 to S3 and of 500 m from S3 to S4

And row 1 is a run of its own, while rows 2 and 3 are consecutive reports of one vehicle; in both runs the vehicle was matched to the trip at S2 before, and no timeout pass (MATCH-401) runs between the reports

| Vehicle | Report time | Effective schedule difference | Arithmetic |
|---|---|---|---|
| 400 m past S2 | 08:12:00 | +180 000 ms (late) | 29 100 + 900 × 400 / 1500 = 29 340 = 08:09:00 |
| at stop S3 (1000 m past S2) | 08:12:00 | −180 000 ms (early) | 29 100 + 900 × 1000 / 1500 = 29 700 = 08:15:00 |
| 250 m past S3, not at a stop | 08:20:00 | +150 000 ms (late) | 29 100 + 900 × 1250 / 1500 = 29 850 = 08:17:30 |

And in all three rows the real-time schedule adherence is measured at S4: 08:20:00 minus (the report time plus the expected travel time to S4)
And every report produces predictions, and the vehicle's snapshot has the position of the report
And the arrival and the departure recorded at S3 in the second run have no scheduled time

### 6.8 Assignments, service IDs and block activity

#### AT-MATCH-120 — Block for a report

- Covers: MATCH-280
- Source: existing test `transitclock/src/test/java/org/transitclock/core/BlockAssignerTest.java` `getBlockAssignment_nullReportReturnsNull()`, `getBlockAssignment_nullAssignmentIdReturnsNull()`, `getBlockAssignment_routeTypeReturnsNull()`, `getBlockAssignment_blockTypeFindsActiveBlockForServiceId()`, `getBlockAssignment_blockTypeNoMatchReturnsNull()`, `getBlockAssignment_blockTypeChoosesActiveOverInactiveForMultipleServiceIds()`, `getBlockAssignment_tripIdTypeReturnsTripsBlock()`, `getBlockAssignment_tripIdTypeUnknownTripReturnsNull()`, `getBlockAssignment_tripShortNameTypeReturnsTripsBlock()`

| Report | Configuration | Result |
|---|---|---|
| null | — | none |
| assignment ID none | — | none |
| `ROUTE_ID` `route-1` | — | none |
| `BLOCK_ID` `block-42` at AVL time 1 700 000 000 000 | active service IDs `[weekday]`; (`weekday`, `block-42`) exists and is active at that time with 5400 s leeway | that block |
| `BLOCK_ID` `block-unknown` | active service IDs `[weekday]`; no such block | none |
| `BLOCK_ID` `block-42` | active service IDs `[yesterday, today]`; both define the block; `yesterday`'s is not active with 5400 s leeway, `today`'s is | `today`'s block |
| `TRIP_ID` `trip-1` | trip `trip-1` belongs to block `block-99` | block `block-99` |
| `TRIP_ID` of an unknown trip | no trip has that ID, and none has it as its short name | none |
| `TRIP_SHORT_NAME` `short-A` | the trip with that short name belongs to block `block-7` | block `block-7` |

#### AT-MATCH-121 — An inactive block is still returned when it is the only one

- Covers: MATCH-280
- Source: derived (first block found is kept as fallback)

Given active service IDs `[a, b]` in that order, both defining block `X`, neither active at the AVL time with 5400 s leeway
Then the result is service `a`'s block `X`
And if both are active the result is service `b`'s block `X`.

#### AT-MATCH-122 — Route for a report

- Covers: MATCH-283
- Source: existing test `transitclock/src/test/java/org/transitclock/core/BlockAssignerTest.java` `getRouteIdAssignment_returnsAssignmentWhenRouteType()`, `getRouteIdAssignment_returnsNullWhenNotRouteType()`, `getRouteIdAssignment_returnsNullForNullReport()`

| Report | Result |
|---|---|
| `ROUTE_ID` `route-9` | `route-9` |
| a block-type assignment | none |
| null | none |

#### AT-MATCH-123 — Service IDs for a day

- Covers: MATCH-285
- Source: existing test `transitclock/src/test/java/org/transitclock/core/ServiceUtilsTest.java` `getDayOfWeek_returnsAgencyLocalDayOfWeek()`, `getServiceIdsForDayNoCache_returnsIdsMatchingDayOfWeek()`, `getServiceIdsForDayNoCache_fallsBackToMostRecentWhenAllExpired()`, `getServiceIdsForDayNoCache_calendarDateAddsService()`, `getServiceIdsForDayNoCache_calendarDateRemovesService()`, `getServiceIdsForDay_longOverloadDelegates()`

Given an agency in time zone UTC and the instant `M` = 1 717 416 000 000 (Monday 2024-06-03 12:00:00 UTC)
Then the day of week of `M` is Monday and of 1 717 502 400 000 is Tuesday

| Calendars (service ID, days, valid from … to) | Calendar-date exceptions for the day | Service IDs at `M` |
|---|---|---|
| `weekday` Mon–Fri, `M − 1 d` … `M + 1 d`; `weekend` Sat–Sun, same range | none | `[weekday]` |
| `old` all days, `M − 30 d` … `M − 20 d`; `recent` all days, `M − 10 d` … `M − 1 d` | none | `[recent]` |
| `weekday` Mon–Fri, `M − 1 d` … `M + 1 d` | add `holiday-extra` | `weekday` and `holiday-extra` |
| `weekday` Mon–Fri, `M − 1 d` … `M + 1 d` | remove `weekday` | empty |

#### AT-MATCH-124 — Service IDs are cached per day

- Covers: MATCH-286
- Source: existing test `transitclock/src/test/java/org/transitclock/core/ServiceUtilsTest.java` `getServiceIdsForDay_cachesBySameServiceDate()`

Given the first calendar row of AT-MATCH-123
When service IDs are requested for `M` and then for `M + 3 600 000`
Then the first result is `[weekday]` and the second is the same list instance.

Because of the Quirk under MATCH-286 this holds only when both instants fall in the same half-day of the process's default time zone. A reimplementation that keys on the local date should assert equality of contents instead.

#### AT-MATCH-125 — Service utilities work without an agency

- Covers: MATCH-285
- Source: existing test `transitclock/src/test/java/org/transitclock/core/ServiceUtilsTest.java` `constructor_withNoAgencyStillWorks()`

Given a configuration with no agency
Then the day of week of `M` can still be computed (using the process's default time zone).

#### AT-MATCH-126 — Early-morning reports also use the previous day's service IDs

- Covers: MATCH-287
- Source: derived (240 min × 60 = 14 400 s; the test is "time of day > 14 400")

Given service IDs `[sat]` for Saturday and `[sun]` for Sunday

| Sunday time of day | Service IDs |
|---|---|
| 03:00:00 (10 800 s) | `sat` and `sun` |
| 04:00:00 (14 400 s) | `sat` and `sun` |
| 04:00:01 (14 401 s) | `[sun]` |

#### AT-MATCH-127 — Currently active trips

- Covers: MATCH-290
- Source: derived (`start − 3600 < x < end`, strict)

Given a trip from 08:00:00 (28 800 s) to 09:00:00 (32 400 s)

| AVL time of day | Active |
|---|---|
| 07:00:00 (25 200 s) | no |
| 07:00:01 | yes |
| 08:59:59 | yes |
| 09:00:00 | no |

Given a trip from 24:30:00 (88 200 s) to 25:15:00 (90 900 s)
Then it is active at 00:40:00 (2400 s), because 2400 + 86 400 = 88 800 lies in (84 600, 90 900)
And it is active at 23:45:00 (85 500 s) of the previous calendar day.

#### AT-MATCH-128 — Block activity

- Covers: MATCH-291
- Source: derived

Given a block from 06:00:00 (21 600 s) to 10:00:00 (36 000 s) whose service ID is valid today and not yesterday or tomorrow

| Time of day | allowableBefore | allowableAfterStart | Active |
|---|---|---|---|
| 21 600 | 0 | −1 | no |
| 21 601 | 0 | −1 | yes |
| 35 999 | 0 | −1 | yes |
| 36 000 | 0 | −1 | no |
| 21 000 | 600 | −1 | no |
| 21 001 | 600 | −1 | yes |
| 23 399 | 0 | 1800 | yes |
| 23 400 | 0 | 1800 | no |

Given a block from 23:00:00 (82 800 s) to 25:00:00 (90 000 s) whose service ID is valid only on the day before the instant tested
Then at 00:30:00 (1800 s) it is active, because 1800 + 86 400 = 88 200 lies in (82 800, 90 000)
And if its service ID is valid only on the day of the instant tested, it is not active at 00:30:00.

#### AT-MATCH-129 — New-assignment test

- Covers: MATCH-350
- Source: derived

Given a vehicle state with `assignmentId = "B1"` and block object `B1`

| Report | `hasNewAssignment` |
|---|---|
| `UNSET` | false |
| `BLOCK_ID` `B1` | false |
| `BLOCK_ID` `B2` | true |
| `BLOCK_FOR_SCHED_BASED_PREDS` `B1` | false |
| `TRIP_ID` of a trip in block `B1` | false |
| `TRIP_ID` of a trip in block `B2` | true |
| `TRIP_ID` of an unknown trip | true |
| `ROUTE_ID` `B1` | false |
| `ROUTE_ID` `R5` | true |
| `PREVIOUS` `B1` | false |

Given a vehicle state with `assignmentId` none and no block
Then `BLOCK_ID` `B1` gives true, and `TRIP_ID` of an unknown trip gives false.

### 6.9 Auto-assignment

#### AT-MATCH-135 — Disabled by default

- Covers: MATCH-082, MATCH-310
- Source: derived

Given the default configuration and an unpredictable vehicle
When a report with no assignment is processed
Then the vehicle stays unpredictable, its state is unchanged apart from the AVL history, and no vehicle event is created.

#### AT-MATCH-136 — Rate limit

- Covers: MATCH-311
- Source: derived (integer seconds, limit 30)

Given the auto-assigner enabled and no previous attempt for vehicle `V`

| Report AVL time | Stored time before | Attempt proceeds | Stored time after |
|---|---|---|---|
| `T` | none | yes | `T` |
| `T + 29 999` | `T` | no (29 < 30) | `T` |
| `T + 30 000` | `T` | yes (30 is not < 30) | `T + 30 000` |

#### AT-MATCH-137 — Exactly one candidate block is required

- Covers: MATCH-310, MATCH-312, MATCH-082
- Source: derived

Given the auto-assigner enabled and a vehicle with a previous report more than 100 m away and less than 20 minutes old

| Blocks that yield a valid match | Result |
|---|---|
| none | not assigned |
| `B1` only | assigned to `B1`: `Predictable` event with description `Vehicle successfully matched to block assignment and is now predictable.`; `assignmentMethod = AUTO_ASSIGNER`; `assignmentId = "B1"` |
| `B1` and `B2` | not assigned |

And given a vehicle whose earlier reports are all within 100 m of the current one, it is not assigned whatever the blocks.

#### AT-MATCH-138 — Assigned blocks are not candidates when assignments are exclusive

- Covers: MATCH-312
- Source: derived

Given exclusive block assignments and currently active blocks `B1`, `B2`, `B3`, where the vehicle data cache lists `[V9]` for `B1` (a real vehicle), `[S1]` for `B2` (a schedule-based vehicle) and nothing for `B3`
Then the blocks examined are `B2` and `B3`
And with `transitclock.core.exclusiveBlockAssignments = false` all three are examined.

#### AT-MATCH-139 — Auto-assign bounds and direction

- Covers: MATCH-313, MATCH-314, MATCH-203
- Source: derived (inclusive bounds 180 s early, 300 s late)

| Current report's best difference | Previous report's best match | Accepted |
|---|---|---|
| +180 000 | at or before the current match | yes |
| +180 001 | at or before | no |
| −300 000 | at or before | yes |
| −300 001 | at or before | no |
| 0 | after the current match | no |
| 0 | none | no |

#### AT-MATCH-140 — No layover matches for auto-assignment by default

- Covers: MATCH-118
- Source: derived

Given a vehicle within the layover allowance of a trip's layover stop and farther than 60 m from every segment
Then the auto-assignment candidates for that trip are empty
And with `transitclock.core.spatialMatchToLayoversAllowedForAutoAssignment = true` they contain the layover candidate.

### 6.10 Vehicle state

#### AT-MATCH-150 — A new vehicle state

- Covers: MATCH-330, MATCH-380
- Source: existing test `transitclock/src/test/java/org/transitclock/core/CoreVehicleStateTest.java` `newVehicleState_hasVehicleIdAndSensibleDefaults()`

Given a new vehicle state for `veh-42`
Then its vehicle ID is `veh-42`, it is not predictable, its current match, current report, headway and holding time are none, `numberOfBadMatches` is 0 and it is not over the limit of bad matches.

#### AT-MATCH-151 — Report and match history basics

- Covers: MATCH-342, MATCH-343, MATCH-345
- Source: existing test `transitclock/src/test/java/org/transitclock/core/CoreVehicleStateTest.java` `setAvlReport_pushesOntoHistoryAndIsReturnedAsCurrent()`, `incrementNumberOfBadMatches_walksTowardLimit()`, `setMatch_nullMakesVehicleUnpredictableAndResetsBadMatches()`, `setMatch_nonNullIsRetrievable()`

Given a new vehicle state
When report `r1` and then report `r2` are set
Then the current report is `r2`
And when `incrementNumberOfBadMatches` is called twice, `numberOfBadMatches` is 2 and `lastMatchIsValid` is false
And when `setMatch(none)` is then called, the vehicle is not predictable, `numberOfBadMatches` is 0 and the current match is none
And when `setMatch(m)` is called with a match `m`, the current match is `m`.

#### AT-MATCH-152 — Over the limit of bad matches

- Covers: MATCH-345
- Source: derived (`numberOfBadMatches > 2`)

| `numberOfBadMatches` | `overLimitOfBadMatches` | `lastMatchIsValid` |
|---|---|---|
| 0 | false | true |
| 1 | false | false |
| 2 | false | false |
| 3 | true | false |

#### AT-MATCH-153 — Headway, holding time, trip counter, trip start time, pending arrival

- Covers: MATCH-330, MATCH-355
- Source: existing test `transitclock/src/test/java/org/transitclock/core/CoreVehicleStateTest.java` `setHeadway_andHoldingTimeRoundtrip()`, `incrementTripCounter_startsAtZeroAndIncrements()`, `putAndGetTripStartTime_roundtripsOnTripCounter()`, `arrivalToStoreToDb_setAndGet()`

Given a new vehicle state
Then a headway and a holding time that are set are returned by their getters
And the trip counter is 0, and 2 after two increments
And after `putTripStartTime(5, 123 456 789)`, `getTripStartTime(5)` is 123 456 789 and `getTripStartTime(999)` is none
And an arrival set as the arrival to store is returned by its getter.

#### AT-MATCH-154 — Trip start time is written once

- Covers: MATCH-355
- Source: derived

Given `putTripStartTime(1, 1000)` has been called
When `putTripStartTime(1, 2000)` and `putTripStartTime(2, 0)` are called
Then `getTripStartTime(1)` is 1000 and `getTripStartTime(2)` is none.

#### AT-MATCH-155 — setBlock bookkeeping

- Covers: MATCH-340, MATCH-341, MATCH-353
- Source: derived

Given a vehicle state on block `B1` whose current report has AVL time `T1`
When `unsetBlock(ASSIGNMENT_TERMINATED)` is called
Then the block is none, `assignmentId` is none, predictable is false, `assignmentMethod = ASSIGNMENT_TERMINATED`, `previousBlockBeforeUnassigned = B1`, `unassignedTime = T1` and `assignmentTime = T1`
And when a later report at `T2 = T1 + 1 199 999` is matched to `B1` again (match history `[m, none, …]`), `vehicleNewlyAssignedToSameBlock()` is true
And at `T2 = T1 + 1 200 000` it is false
And when `unsetBlock` is called on a state that already has no block, `previousBlockBeforeUnassigned` and `unassignedTime` are unchanged.

#### AT-MATCH-156 — History bounds

- Covers: MATCH-342, MATCH-343, MATCH-330
- Source: derived (maximum 20 each)

Given a vehicle state
When 25 reports are set and `setMatch` is called 25 times
Then the AVL history holds the 20 newest reports, newest first, and the match history holds the 20 newest entries, newest first.

#### AT-MATCH-157 — Previous report at a distance

- Covers: MATCH-348
- Source: derived

Given an AVL history, newest first, of reports at times `T`, `T − 60 000`, `T − 120 000`, `T − 1 260 000` at distances 0, 40, 150 and 900 m from the current location

| `minDistance` | Result |
|---|---|
| 100 | the report at `T − 120 000` |
| 30 | the report at `T − 60 000` |
| 200 | none (the report at `T − 1 260 000` is more than 20 minutes older, which ends the walk) |

#### AT-MATCH-158 — Previous-assignment memory as implemented

- Covers: MATCH-352
- Source: derived

| `assignmentMethod` | State `assignmentId` / block | Report | `report.time − unassignedTime` | Result |
|---|---|---|---|---|
| `AVL_FEED_BLOCK_ASSIGNMENT` | `B1` / `B1` | `BLOCK_ID` `B1` | — | false |
| `COULD_NOT_MATCH` | none / none | `BLOCK_ID` `B1` | 60 000 | false |
| `ASSIGNMENT_GRABBED` | none / none | `BLOCK_ID` `B1` | 60 000 | false (new assignment) |
| `ASSIGNMENT_TERMINATED` | none / none | `TRIP_ID` of an unknown trip | 7 199 999 | true |
| `ASSIGNMENT_TERMINATED` | none / none | `TRIP_ID` of an unknown trip | 7 200 000 | false |
| `ASSIGNMENT_GRABBED` | none / none | `UNSET` | 60 000 | true (but the report has no valid assignment, so branch (b) of MATCH-011 is not reachable anyway) |

An implementation of the stated intent (the choice described under MATCH-352)
has true in the third row. The other rows are unchanged.

#### AT-MATCH-159 — Heading shown for a vehicle

- Covers: MATCH-357
- Source: derived

| Current match | Newest report with a heading | Result |
|---|---|---|
| on a segment with heading 87, stop path not ending at a layover stop | heading 120, 10 s old | 87 |
| none | heading 120, 10 s old by the wall clock | 120 |
| none | heading 120, 3 minutes old by the wall clock | NaN |
| at a layover, AVL location 150 m from the layover stop, next stop path's first segment heading 200 | none | 200 |
| at a layover, AVL location 250 m from the layover stop | none | NaN |

#### AT-MATCH-160 — Assignment methods and derived getters

- Covers: MATCH-331, MATCH-354, MATCH-166
- Source: derived

Then the assignment methods are exactly `AVL_FEED_BLOCK_ASSIGNMENT`, `AVL_FEED_ROUTE_ASSIGNMENT`, `BLOCK_FEED`, `AUTO_ASSIGNER`, `ASSIGNMENT_TERMINATED`, `ASSIGNMENT_GRABBED`, `COULD_NOT_MATCH`

Given a vehicle state with no current match
Then `isLayover()` and `isWaitStop()` are false and `getTrip()`, `getRouteId()`, `getRouteShortName()` and `getRouteName()` are none
And given a current temporal match built from a spatial match on trip `t1` of route `r5` at a wait stop that is not a layover, with temporal difference −45 000
Then `isWaitStop()` is true, `isLayover()` is false, `getTrip()` is `t1`, `getRouteId()` is `r5`
And the temporal match reports the same indices, distances, AVL time and `atStop` as the spatial match, and a temporal difference of −45 000
And `isForSchedBasedPreds()` is true exactly when the current report's assignment type is `BLOCK_FOR_SCHED_BASED_PREDS`, and false when there is no current report.

### 6.11 Vehicle data cache

#### AT-MATCH-165 — Block index follows the vehicle's match

- Covers: MATCH-381, MATCH-385, MATCH-386, MATCH-387
- Source: derived

Given an empty cache
When vehicle `V1` is refreshed while unpredictable
Then `getVehiclesByBlockId("B1")` is empty and the list under the "none" block key is `[V1]`
And when `V1` is refreshed after being matched to block `B1` on route short name `5A`, `getVehiclesByBlockId("B1")` is `[V1]`, the "none" list is empty, and `getVehiclesForRoute("5A")` contains `V1`
And when `V1` is refreshed again with the same block, `getVehiclesByBlockId("B1")` is still `[V1]` (one entry)
And when `V1` is made unpredictable and refreshed, `getVehiclesByBlockId("B1")` is empty, `getVehiclesForRoute("5A")` is an empty collection, and `getVehiclesForRoute("")` contains `V1` (its report being less than 15 minutes old)
And the returned lists are copies: modifying one does not change the cache.

#### AT-MATCH-166 — Schedule-based vehicles in the cache

- Covers: MATCH-385, MATCH-387
- Source: derived

Given schedule-based vehicle `S1` predictable on block `B2` and real vehicle `V1`
Then `getVehicles()` contains `V1` and not `S1`, `getVehiclesIncludingSchedBasedOnes()` contains both, and `getVehiclesByBlockId("B2")` is `[S1]`
And when `S1` is made unpredictable and refreshed, `getVehicle("S1")` is none.

#### AT-MATCH-167 — Stale vehicles are hidden from route queries unless at a layover

- Covers: MATCH-387
- Source: derived (15 minutes = 900 000 ms, strict)

Given system time `N` and three vehicles on route `5A`

| Vehicle | AVL time | At layover | Returned by `getVehiclesForRoute("5A")` |
|---|---|---|---|
| `V1` | `N − 899 999` | no | yes |
| `V2` | `N − 900 000` | no | no |
| `V3` | `N − 3 600 000` | yes | yes |

And `getVehicles(["V1", "V2", "V3"])` returns all three
And `getVehiclesForRoute("no-such-route")` returns none (not an empty list).

#### AT-MATCH-168 — Removal leaves the indexes stale

- Covers: MATCH-389
- Source: derived (see the Quirk under MATCH-389)

Given unpredictable vehicle `V1` in the cache (the "none" block list is `[V1]`)
When `removeVehicle("V1")` is called
Then `getVehicle("V1")` is none and the "none" block list is still `[V1]`
And when `V1` is refreshed again while unpredictable, the "none" block list is `[V1, V1]`.

A reimplementation that fixes the quirk must replace the last two assertions with "does not contain `V1`" and "`[V1]`".

#### AT-MATCH-186 — Before the start and after the end of a no-schedule block

- Covers: MATCH-091, MATCH-092, MATCH-116, MATCH-185, MATCH-030, MATCH-290
- Source: observed by running the Java system on this fixture with default
  settings.

Given a no-schedule trip `F1`, the only trip of block `BF`, on a loop of the stops L0, L1, L2, L3, L0, each 600 m from the next, with stop times 00:00:00, 00:02:00, 00:04:00, 00:06:00, 00:08:00
And a `frequencies.txt` row for `F1` from 06:00:00 to 10:00:00, headway 600, `exact_times` = 0
And vehicle `V`, whose reports carry block assignment `BF` and a heading equal to its direction of travel (without a heading its first report is not matched, MATCH-130)

When `V` reports from L0 at 05:20:00
Then it is unpredictable, has no block, and has assignment method `ASSIGNMENT_TERMINATED`
When it drives the loop at 5 m/s and reports 300 m after L0 at 05:21:00, at L1 at 05:22:00, and 300 m after L1 at 05:23:00
Then it is predictable on `BF` after the first and third of these reports, and unpredictable with no block after the second

When, on another run, `V` drives the loop at 5 m/s from 09:56:00, starting at L0, and reports every 30 s until after 10:01:30
Then it is predictable after the report of 10:00:00
And the reports of 10:00:30, 10:01:00 and 10:01:30 have no match
And at 10:01:30 it becomes unpredictable with a `No match` event, and no `End of block` event is created

An implementation that uses the option under MATCH-092 (no second pass) has the same results.

### 6.12 Timeouts

#### AT-MATCH-175 — Predictable vehicle that stops reporting

- Covers: MATCH-401, MATCH-405, MATCH-407, MATCH-095, MATCH-099
- Source: derived (360 s, strict)

Given vehicle `V1` predictable on block `B1` with `assignmentId = "B1"`, not at a wait stop, whose last report has AVL time `T`

| System time of the pass | Result |
|---|---|
| `T + 360 000` | nothing happens |
| `T + 360 001` | a `Timeout` event is created (predictable = false, becameUnpredictable = true) whose description starts with `Vehicle timed out because it has not reported in ` and ends with ` and so was made unpredictable.` |

And after the timeout `V1` is not predictable, its predictions are removed, its block is still `B1` and `assignmentId` is still `B1`, `getVehiclesByBlockId("B1")` is empty, and `V1` is no longer in the timeout map
And `getVehicle("V1")` still returns a snapshot (default `removeTimedOutVehiclesFromVehicleDataCache = false`)
And a later pass creates no further event for `V1`.

#### AT-MATCH-176 — Vehicle waiting at a terminal

- Covers: MATCH-404
- Source: derived (both limits 360 s)

Given vehicle `V1` predictable on a block with a schedule, matched at a wait stop whose scheduled departure is at epoch `D`, with last report at `T`

| `T` | System time | Result |
|---|---|---|
| `D − 3 600 000` | `D − 60 000` | none (departure not yet passed, although silent for 59 minutes) |
| `D − 3 600 000` | `D + 360 000` | none |
| `D − 3 600 000` | `D + 360 001` | `Timeout` event whose description starts with `Vehicle timed out because it has not reported AVL location in ` |
| `D + 300 000` | `D + 600 000` | none (silent for only 300 s) |
| `D + 300 000` | `D + 660 000` | `Timeout` event (silent 360 s, which is not less than the limit, and 660 s past departure) |

And for a vehicle on a no-schedule block at a wait stop, no pass ever times it out
And for a wait stop without a scheduled departure time, no pass ever times it out.

#### AT-MATCH-177 — Unpredictable vehicles

- Covers: MATCH-402
- Source: derived

Given an unpredictable vehicle `V1` in the timeout map with last report at `T`

| `removeTimedOutVehiclesFromVehicleDataCache` | System time | Result |
|---|---|---|
| false | any | removed from the timeout map; no event; still in the vehicle data cache |
| true | `T + 360 000` | nothing |
| true | `T + 360 001` | removed from the timeout map and from the vehicle data cache; no event |

#### AT-MATCH-178 — A report resets the timeout

- Covers: MATCH-400, MATCH-401
- Source: derived

Given vehicle `V1` predictable with last report at `T`
When a report at `T + 300 000` is processed and a pass runs at system time `T + 400 000`
Then no timeout occurs
And when instead a report at `T + 300 000` is only cached without processing (MATCH-002) and a pass runs at `T + 400 000`, no timeout occurs either, because the age is measured from the state's current report.

### 6.13 Recorded values

The tests in this subsection take their expected values from
`golden/wmata-5a-golden.txt`, which was printed by the Java system. The
fixture (WMATA route 5A), the harness configuration, the order in which the
recorded sequences run and the full per-step state tables are in
`15-end-to-end-acceptance.md`, subsection 6.19; the tests here single out the
steps that pin a rule of this section and show the arithmetic.

Facts used below, all from the `CONFIG` part of the recording: block `SE-08`
has two trips; the trip at trip index 1 (`868588900`) is scheduled from
42 900 s (11:55:00, epoch 1 466 438 100 000) to 45 780 s (12:43:00, epoch
1 466 440 980 000) and has five stop paths:

| Stop path | Ends at stop | Length (m) | Layover | Wait stop | Travel-time segments | Path travel time (ms) | Stop time (ms) |
|---|---|---|---|---|---|---|---|
| 0 | 14253 | 0.000 | yes | yes | 1 × 0 | 0 | 0 |
| 1 | 13056 | 5 554.174 | no | no | 28 × 16 785 | 469 980 | 10 000 |
| 2 | 14078 | 27 624.497 | no | no | 139 × 11 561 | 1 606 979 | 10 000 |
| 3 | 15241 | 4 391.075 | no | no | 22 × 34 681 | 762 982 | 10 000 |
| 4 | 17201 | 151.304 | no | no | 1 × 10 000 | 10 000 | 0 |

Every report carries assignment ID `SE-08` with type `BLOCK_ID` (except those of
`golden-F`: `868588900` with type `TRIP_ID`) and has no speed and no heading. Each sequence uses a vehicle the engine has not seen
before.

#### AT-MATCH-180 — A first report without heading in the middle of a stop path is not matched

- Covers: MATCH-130, MATCH-055
- Source: recorded (`golden/wmata-5a-golden.txt`, sequences `golden-E0` steps 1–2 and `golden-E` step 1)

Given vehicle `golden-E0` with an empty state, and no vehicle holding block `SE-08`
When a report at 1 466 439 300 000 at (38.92692205, −77.24288485) is processed (12 428.5 m along stop path 2, not at a stop)
Then the vehicle is not predictable, has no match and no block, and its assignment ID and assignment method are none (MATCH-055 step 4 returns before the state is updated)
And no vehicle event is created for the report
When a second report at 1 466 440 197 000 at (38.896633, −77.071622), the location of stop 14078, is processed
Then the vehicle is predictable on block `SE-08` with assignment ID `SE-08` and method `AVL_FEED_BLOCK_ASSIGNMENT`, matched at trip index 1, stop path 2, 27 624.497 m along the stop path, at stop 14078
And a `Predictable` event is created.

The second report is accepted by MATCH-130 because the first one is more than 100 m away and 897 s (less than 20 minutes) older, and its own candidate on the trip (stop path 2, 12 428.5 m) is before the match.

Given vehicle `golden-E` with an empty state, while another vehicle is predictable on block `SE-08`
When the same single report (1 466 439 300 000 at (38.92692205, −77.24288485)) is processed
Then the result is the same as for the first report of `golden-E0`: not predictable, no match, no block, assignment ID none
And the vehicle that holds the block keeps it (no `Assignment Grabbed` event at that time).

#### AT-MATCH-181 — A vehicle that has not moved for longer than the no-progress interval

- Covers: MATCH-035, MATCH-095, MATCH-098
- Source: recorded (`golden/wmata-5a-golden.txt`, sequence `golden-B` steps 3–4 and the `event` rows of `golden-B`)

Given vehicle `golden-B`, predictable on block `SE-08`, whose match from the report at 1 466 439 300 000 is at stop 14078 (stop path 2, 27 624.497 m along)
And default `transitclock.core.timeForDeterminingNoProgress` (480 000 ms) and `transitclock.core.minDistanceForNoProgress` (60.0 m)
When a report at 1 466 440 197 000 at the same location (38.896633, −77.071622) is processed
Then the previous match is 897 000 ms old, which is more than 480 000; the distance between the matches is 0.0 m, which is less than 60.0; no wait stop lies between them
And a vehicle event is created with type `No progress`, predictable = false, becameUnpredictable = true, trip `868588900`, block `SE-08`, stop `14078` and description `Vehicle only traveled 0.0m over the last 14.9 min which is below minDistanceForNoProgress of 60.0m so was made unpredictable.`
And afterwards the vehicle is not predictable and has no current match
And its block is still `SE-08`, its assignment ID is still `SE-08` and its assignment method is still `AVL_FEED_BLOCK_ASSIGNMENT`.

#### AT-MATCH-182 — The end of the block, and no re-match to the finished block

- Covers: MATCH-090, MATCH-091, MATCH-092, MATCH-096, MATCH-070, MATCH-290
- Source: recorded (`golden/wmata-5a-golden.txt`, sequence `golden-A` steps 8–10 and the `event` rows of `golden-A`)

Given vehicle `golden-A`, predictable on block `SE-08`, matched at stop 15241 (end of stop path 3) by the report at 1 466 440 970 000
When a report at 1 466 440 980 000 at (38.884763, −77.021489), the location of the last stop 17201, is processed
Then an arrival at stop 17201 (stop path 4) with time 1 466 440 980 000 is generated before the assignment is ended
And a vehicle event is created with type `End of block`, predictable = false, becameUnpredictable = true, trip `868588900`, block `SE-08`, stop `17201` and description `Block assignment SE-08 ended for vehicle so it was made unpredictable.`
And no `Predictable` event is created by the second pass over the same report
And afterwards the vehicle is not predictable, has no match and no block, its assignment ID is `SE-08` and its assignment method is none.

The last line is the second pass of MATCH-092: the report's assignment resolves to block `SE-08` again, the time of day 45 780 s is not strictly less than the trip's end time 45 780 s so the block has no currently active trip (MATCH-290) and there is no candidate, and MATCH-070 step 4 stores the assignment ID with method none over the `ASSIGNMENT_TERMINATED` that MATCH-096 had set.

When a further report at 1 466 441 040 000 at the same location is processed
Then the vehicle is still not predictable, with no match, no block, assignment ID `SE-08` and assignment method none
And no vehicle event is created.

#### AT-MATCH-183 — A report with no match keeps the old match, and is skipped when the next report is matched

- Covers: MATCH-030, MATCH-346, MATCH-220, MATCH-240
- Source: recorded (`golden/wmata-5a-golden.txt`, sequence `golden-D` steps 1–3; compare `golden-F` step 2)

Given vehicle `golden-D`, matched by a report at 1 466 438 100 000 at the terminal stop 14253 (trip index 1, stop path 0, a layover and wait stop), with temporal difference 0
When a report at 1 466 438 340 000 at (39.05, −77.4), about 10 km from the route, is processed
Then the matcher returns no match (MATCH-030 step 3); `numberOfBadMatches` becomes 1, which is not over the limit of 2
And the vehicle is still predictable on block `SE-08`; its current match is still the terminal match (AVL time 1 466 438 100 000, temporal difference 0)
And no vehicle event is created, and no predictions, arrivals or departures are generated for this report
When a report at 1 466 438 580 000 at (38.951704, −77.383009), the location of stop 13056, is processed
Then while it is matched, the previous successfully matched report is the one at 1 466 438 100 000 (AVL history position 1 + 1), so the elapsed time is 480 000 ms
And the expected travel time from the terminal match to the end of stop path 1, at time of day 11:55:00, is 0 + 0 + 469 980 = 469 980 ms (nothing to wait for at the terminal: 11:55:00 is not before the scheduled departure 11:55:00)
And the stored match is at trip index 1, stop path 1, segment 1, 5 554.174 m along the stop path, at stop 13056, with temporal difference 469 980 − 480 000 = **−10 020**
And `numberOfBadMatches` is 0 again.

Had the elapsed time been measured from the report at 1 466 438 340 000, the temporal difference would be 469 980 − 240 000 = +229 980. Sequence `golden-F`, which sends the first and third reports without the second, records the same match and the same −10 020.

#### AT-MATCH-184 — Effective schedule difference before and after the scheduled start of a trip

- Covers: MATCH-268
- Source: recorded (`golden/wmata-5a-golden.txt`, `delay` of the predictions of `golden-A` step 1, `golden-C` steps 1–2 and `golden-B` step 3); arithmetic shown

Given a match on stop path 0 of the trip at trip index 1 of block `SE-08` (stop 0 scheduled at epoch 1 466 438 100 000; the trip at trip index 0 ends at 42 436 s = epoch 1 466 437 636 000)

| Step | Match AVL time `T` | `diff = T − 1 466 438 100 000` | Result (ms) | Recorded prediction delay (s) |
|---|---|---|---|---|
| `golden-A.1` | 1 466 437 800 000 | −300 000 | `min(0, T − 1 466 437 636 000) = min(0, +164 000)` = 0 | 0 |
| `golden-C.1` | 1 466 438 100 000 | 0 | 0 | 0 |
| `golden-C.2` | 1 466 438 460 000 | +360 000 | +360 000 | 360 |

Given the match of `golden-B` step 3: at stop 14078 (end of stop path 2, scheduled at 44 997 s = epoch 1 466 440 197 000) with `T` = 1 466 439 300 000
Then the result is 1 466 439 300 000 − 1 466 440 197 000 = −897 000 (early), and the recorded prediction delay is −897
And the vehicle's real-time schedule adherence (MATCH-260) for the same step is recorded as +897 000: the opposite sign.

#### AT-MATCH-185 — Travel time to a match at the exact end of a stop path

- Covers: MATCH-238, MATCH-240, MATCH-220
- Source: recorded (`golden/wmata-5a-golden.txt`, temporal difference of `golden-B` steps 2 and 3); arithmetic shown

Given the previous match at the end of stop path 0 (the terminal), made from a report at 1 466 438 100 000, and a candidate at the end of stop path 1 (5 554.174 m along) for a report at 1 466 438 580 000
Then the time from the beginning of stop path 1 to the candidate is the full 469 980 ms
And the expected travel time is 0 + 0 + 469 980 = 469 980 and the temporal difference is 469 980 − 480 000 = −10 020 (recorded).

Given the previous match at the end of stop path 1, made from that report, and a candidate at the end of stop path 2 (27 624.497 m along) for a report at 1 466 439 300 000
Then the time from the beginning of stop path 2 to the candidate is 138 × 11 561 + 11 560 = 1 606 978 ms, one less than the path travel time 1 606 979
And the expected travel time is 0 (to the end of stop path 1) + 10 000 (stop time of stop path 1) + 1 606 978 = 1 616 978 and the temporal difference is 1 616 978 − 720 000 = **896 978** (recorded).

An implementation that rounds or clamps the partial term gets 896 979 for the second case.

## 7. Open questions

Decisions the reimplementation team must take, and statements in this section
that were derived by reading the code and not observed running.

1. **Two-hour memory of a grabbed or terminated assignment (MATCH-352).** As
   coded it never blocks a block, route or resolvable trip assignment. Decide
   whether to copy that (parity with the Java system, including two vehicles
   alternately grabbing one block when a feed assigns both to it) or to
   implement the stated intent. AT-MATCH-022 and AT-MATCH-158 pin the coded
   behaviour.
2. **Which vehicle's delayed flag gates a grab (MATCH-060).** The code tests
   the vehicle being matched; the comment describes the vehicle holding the
   block.
3. **Positional "previous successfully matched report" (MATCH-346).** Copying
   the positional rule reproduces the Java matches exactly, including after
   cached-only reports and recursive passes; recording the report with each
   match is cleaner but changes search distances in those cases. It also
   changes arrival and departure times: after a report that produced no
   match, the arrival/departure generator's `P` is that unmatched report, not
   the report of the old match (AT-MATCH-183, AT-ARRDEP-072). Parity with the
   recorded values requires the positional rule in both places.
4. **Timeouts in playback (MATCH-407).** The Java evaluates timeouts on a
   wall-clock timer only.
5. **Wall-clock uses (MATCH-072, MATCH-357).** Decide whether to switch them
   to the system clock.
6. **Trip-pattern candidate sharing (MATCH-110, MATCH-314).** The shared
   layover decision and the one-candidate-per-pattern auto-assign cache change
   results on looping routes; decide whether parity matters there.

Unverified items:

- MATCH-346: that the AVL history always has enough entries when MATCH-120 and
  MATCH-220 run.
- MATCH-280: the service-ID selection inside the trip-ID and trip-short-name
  lookups is specified by `01-domain-model-and-schema.md` and was not traced
  here.
- AT-MATCH-102 and the `SpatialMatchTest` fixture use coordinates whose exact
  metric distances depend on the distance formula of `03-utilities.md`; the
  tests are written so that only "about 11 m" and the symbolic length `L` are
  needed.
- The scenario tests of 6.1, 6.9, 6.11 and 6.12 are derived from the code and
  have no Java counterpart; `transitclockPipelineTests` exercises some of the
  same paths end to end and is owned by `15-end-to-end-acceptance.md`. It was
  not consulted for expected values. The tests of 6.13 are the exception:
  their values were printed by the Java system.
- MATCH-221: the behaviour for a layover stop without a scheduled departure
  time (the Quirk under MATCH-221) follows from the code and UTIL-067 and was
  not observed.
- MATCH-222: the NaN cases of condition 4 follow from the code and were not
  observed. Among candidates, only the synthesized end-of-block candidate of
  MATCH-120 has `distanceToSegment = NaN`; it is on the last stop path of the
  block, so the NaN cases need that stop path to be a layover.

