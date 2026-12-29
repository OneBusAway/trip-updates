# Refreshing the WMATA integration-test fixtures

This doc is a working plan for refreshing the aging 2016 WMATA fixtures
that back the `transitclockIntegration` module. It's written for both
developers and future Claude sessions — if you're picking this up cold, start
at "Current state" and read through.

Related:
- `tools/wmata_capture/README.md` — the capture tool itself.
- GitHub issues `OneBusAway/thetransitclock#7` (detour test) and `#8`
  (prediction accuracy baseline).

## Progress so far

- **Step 1 capture — DONE.** Output at `tools/wmata_capture/output/fixtures-20260423/`.
  1,441 polls / 0 failures / 26,646 rows / 85 vehicles across D40, A40, D20.
- **Step 2 vehicle selection — DONE.** Picks:
  - `D40_5506` (736 rows, 100% BLOCK_ID) for the prediction accuracy test
  - `A40_3151` (575 rows, 2,430 m off-route excursion over 26 AVL points,
    ends on-route) for the detour test. Initial pick A40_3115 exited
    layover correctly but ended >10 min behind schedule at the end of
    AM-rush traffic, failing the test's adherence assertion; A40_3151
    ended at −7.5 min, within the 10-min threshold.
  - `D20_7198` (843 rows) kept as a spare for future tests
- **Step 3 promotion — DONE.** Subsetted GTFS + chosen AVL traces landed under
  `transitclockIntegration/src/test/resources/{gtfs,avl}/`. Old S2 and 3T
  fixtures removed. 5A fixtures left in place (their tests still pass).
- **Step 4 test edits — DONE.** `RecoverFromDetourTest` is un-ignored and
  points at `A40_3151`, passing. `PredictionAccuracyIntegrationTest` has
  its path constants updated and `@Ignore` removed — live and passing
  against the regenerated baseline (see Step 4b).
- **Step 4b pred baseline — DONE (root cause: async DB writer race).**
  Early attempts to dump `Prediction` rows right after
  `PlaybackModule.runTrace` saw prediction counts jump around across
  runs (2155, 2696, 2118) and AD counts vary by >2x. That was **not**
  predictor non-determinism: `DataDbLogger` hands rows to per-type
  `DbQueue` writer threads and `runTrace` returned before those queues
  drained, so each dump raced the writers to a different point. A
  `DbQueue.flush()` / `DataDbLogger.flush()` barrier now waits until
  every enqueued row has been committed (or individually attempted),
  and `PlaybackModule.runTrace` calls it before returning. With the
  barrier, two separate JVM replays produce the exact same counts
  (**9,815 predictions / 671 arrival-departures**) and byte-identical
  sorted prediction CSVs (in `America/New_York`). The baseline was
  regenerated as `pred/D40_5506.csv` with millisecond timestamps.
  To keep replay independent of the developer machine's locale,
  `PredictionAccuracyIntegrationTest` and `RecoverFromDetourTest` each
  pin the JVM timezone to `America/New_York` before replaying: the
  fixtures contain local wall-clock timestamps and
  `BatchCsvAvlFeedModule` parses them before `Core` sets the agency
  timezone. (Pinning it globally in surefire instead exposes an
  unrelated pre-existing assumption in the 5A layover test, which is
  left untouched here.)
- **Step 5 validate — DONE.** `mvn -pl transitclockIntegration -am test
  -P include-integration-tests` passes all four tests (prediction
  accuracy, detour, and two 5A).

## Re-enabling testPredictions (resolved)

`PredictionAccuracyIntegrationTest` is un-ignored and consumes
`src/test/resources/pred/D40_5506.csv`. The replay harness itself is
deterministic once `PlaybackModule.runTrace` flushes `DataDbLogger`, so
the original frozen-CSV comparison works as designed. No statistical
tolerance rewrite was needed.

Post-capture utilities now live in `tools/wmata_capture/`:
- `subset_gtfs.py` — slice the full feed to one route with referential closure
- `find_detour_candidates.py` — rank AVL traces by detour-likeness against GTFS shapes

---

## Current state of the integration module

Four tests under `transitclockIntegration/src/test/java/org/transitclock/integration_tests/`
consume WMATA fixtures. Post-refresh: all four pass (the prediction accuracy
test is live again after fixing the async-writer race, see Step 4b):

| Test | Route / vehicle fixture | Status | Issue |
|---|---|---|---|
| `prediction/PredictionAccuracyIntegrationTest` | `D40_5506` + `pred/D40_5506.csv` baseline | passes | #8 |
| `RecoverFromDetourTest` | `A40_3151` | passes | [#7](https://github.com/OneBusAway/trip-updates/issues/7) |
| `GenerateEffectiveScheduleDifferenceTest` | `5A_8062` | passes | — |
| `EffectiveScheduleDifferenceDuringLayoverTest` | `5A_8062` | passes | — |

Fixture layout:

- `transitclockIntegration/src/test/resources/gtfs/{A40,D20,D40,5A}/` — unpacked
  static GTFS per route. `D20` is a spare (no test consumes it yet) kept from
  the same capture window.
- `transitclockIntegration/src/test/resources/avl/{A40_3151,D20_7198,D40_5506,5A_8062}.csv`
  — AVL traces.
- `transitclockIntegration/src/test/resources/pred/` — **predictor output
  baseline** for the accuracy test. Contains `D40_5506.csv` (9,815 prediction
  rows from the deterministic replay of the D40_5506 trace).

The tests all call `PlaybackModule.runTrace(GTFS, AVL)`, which boots a
real Core against an in-memory database, replays the AVL CSV, and lets
the matcher/prediction pipeline run end-to-end. No mocks.

## Why the fixtures can't be regenerated in place

**None of `S2`, `3T`, or `5A` exist in today's WMATA GTFS.** WMATA's
"Better Bus Network" redesign (effective June 2025) renamed every
route to a `<zone-letter><number>` scheme. Current short names are all
in `A*`, `C*`, `D*`, `F*`, `M*`, `P*` ranges — 127 routes total, none
matching the 2016 fixture names.

So the refresh can't just re-capture the same route IDs. We have to
pick *current* routes, capture fresh traces, and rename fixtures +
update the route-ID constants in the tests.

## Route selection

Picking routes that (a) exist today, (b) have enough trips/vehicles
during the capture window to produce dense traces, and (c) give us a
shot at exercising the pinned test scenarios.

**Block-id coverage is no longer a selection worry** — the old README
caveat about patchy `block_id` in `trips.txt` is obsolete post-redesign.
Spot check: 100% of trips in the current GTFS carry a `block_id`.

**Routes used for the fixture refresh** (#7 and #8)

| Replaces | New route | Rationale |
|---|---|---|
| S2 (16th St DC trunk) | **D40** "7 St–Georgia Av" | High-frequency DC N-S trunk; 1,600+ trips/day; plenty of predictor signal |
| 3T (VA crosstown) | **A40** "Columbia Pike–National Landing" | Busy VA arterial; dense urban section maximizes odds of finding a detour event for the detour test |

If you want variety for future tests, D20 ("H Street") is a good third
pick at zero extra capture cost — one process can filter multiple
routes. The detour and prediction tests only need A40 and D40.

## Step 1 — Capture overnight

Set `WMATA_API_KEY` in your environment or in the local, ignored
`tools/wmata_capture/.env` file before capturing new data.

```sh
cd tools/wmata_capture

nohup uv run capture.py \
    --output-dir ./output/fixtures-$(date +%Y%m%d) \
    --duration-hours 12 \
    --poll-interval 30 \
    --routes D20,D40,A40 \
    > /dev/null 2>&1 &
```

Why these flags:

- `--duration-hours 12` — starting evening PT, 12h captures past DC AM
  rush (06:00–10:00 ET), which is the richest window per the capture
  tool's README.
- `--poll-interval 30` — WMATA's GTFS-RT updates roughly every 60s;
  the script de-dups overlapping observations within a run.
- `--routes D40,A40` — both in one process (cheaper than two, dedup is
  shared). Add `,D20` if you want an extra route for variety.

Monitor live:

```sh
tail -f tools/wmata_capture/output/fixtures-*/capture.log
```

## Step 2 — Inspect the capture and pick vehicles

In the morning, survey output:

```sh
cd tools/wmata_capture/output/fixtures-<date>

# Fattest traces per route (more rows = more predictor signal)
ls -S avl/ | head -20

# Sanity: row counts per vehicle
wc -l avl/*.csv | sort -n -r | head -20

# Confirm block_id assignments came through (should be mostly BLOCK, not TRIP_ID)
awk -F, 'NR>1 {print $4}' avl/D40_*.csv | sort | uniq -c
```

Pick one vehicle per route to promote. Criteria:

- **For the prediction accuracy test (replaces S2_2113):** pick the
  longest/densest D40 trace — more prediction horizons = stronger
  signal. Cover the AM rush window if possible.
- **For the detour test (replaces 3T_3757):** this is the hard one.
  The test asserts a vehicle exits layover state after going off-route
  and returning. Not every vehicle contains a detour event. Options,
  in order of preference:
    1. Manually scan A40 traces for vehicles whose lat/lon briefly
       departs and rejoins the route shape — those are detour
       candidates. `transitclockIntegration/src/test/resources/avl/A40_3151.csv`
       is the reference for what a "good" detour trace looks like.
    2. If no clean detour is found, this test may need to be re-scoped
       to a more generally observable scenario (e.g. "vehicle recovers
       schedule adherence after an AVL gap") rather than one-for-one
       replaced. Flag this as a finding in the PR; don't silently loosen
       the assertions.

## Step 3 — Promote fixtures

Use one GTFS subset per route. From the repository root, set `run`
to your capture directory and choose the route and vehicle from Step 2.
This example stages an A40 replacement in a new directory for review.

```sh
run=tools/wmata_capture/output/fixtures-20260423
route=A40
vehicle=3151
uv run tools/wmata_capture/subset_gtfs.py \
    --input "$run/gtfs" --output "$run/gtfs-subsets/$route" --route "$route"
```

Check that the subset includes the trip and service date from the trace.
Replace the contents of `transitclockIntegration/src/test/resources/gtfs/A40/`
with that route's subset and copy the matching CSV from
`$run/avl/${route}_${vehicle}.csv` into `transitclockIntegration/src/test/resources/avl/`.
Remove obsolete fixture files only after checking which other tests use them.
Repeat with the D40 subset and its selected vehicle for the prediction test.

## Step 4 — Update test constants and regenerate the pred baseline

### Route/vehicle constants

Java files to edit (these are the exact occurrences as of this writing):

- `transitclockIntegration/src/test/java/org/transitclock/integration_tests/prediction/PredictionAccuracyIntegrationTest.java`
  - `GTFS = "src/test/resources/gtfs/S2"` → new path (done in this refresh: `gtfs/D40`)
  - `AVL = "src/test/resources/avl/S2_2113.csv"` → new path (done: `avl/D40_5506.csv`)
  - `PREDICTIONS_CSV = "src/test/resources/pred/S2_2113.csv"` → new path
    (done: `pred/D40_5506.csv`, regenerated via Step 4b)
  - `@Ignore(...)` — remove (done: the test is live and passing once
    `PlaybackModule.runTrace` flushes `DataDbLogger`)
- `transitclockIntegration/src/test/java/org/transitclock/integration_tests/RecoverFromDetourTest.java`
  - `GTFS`, `AVL`, `VEHICLE` → new values (done: `A40`, `A40_3151.csv`, `3151`)
  - `@Ignore(...)` — remove (done: the test is live and passing)

Do **not** touch the two `5A` tests unless you're intentionally
expanding scope — they currently pass and changing their fixtures means
re-validating their assertions.

### Regenerating `pred/*.csv` (prediction accuracy baseline)

The baseline is the *output* of the current predictor replayed against
the AVL trace. It's not produced by the capture tool. Replay is now
deterministic because `PlaybackModule.runTrace` calls
`DataDbLogger.flush()` after processing the trace, so regenerate the
baseline by:

1. Add a temporary `@Test` that calls
   `PlaybackModule.runTrace("src/test/resources/gtfs/D40",
   "src/test/resources/avl/D40_5506.csv")`, queries
   `from Prediction` / `from ArrivalDeparture` via `HibernateUtils.getSession()`,
   and prints the counts (expected: **9,815 predictions, 671 ADs**).
2. Sort predictions by `(gtfsStopSeq, isArrival, avlTime, predictionTime, stopId)`
   and write them with the same header:
   ```csv
   id,affectedByWaitStop,avlTime,configRev,creationTime,gtfsStopSeq,isArrival,predictionTime,routeId,schedBasedPred,stopId,tripId,vehicleId
   ```
   Format timestamps as `MM-dd-yyyy HH:mm:ss.SSS` in `America/New_York`
   (the test pins the JVM default timezone to that zone before replaying).
3. Run the dumper twice in separate Maven invocations and confirm the
   counts and file hashes match before saving as
   `transitclockIntegration/src/test/resources/pred/D40_5506.csv`.
4. Delete the temporary dumper and run
   `PredictionAccuracyIntegrationTest`; on first pass old and new
   predictions should be identical (total error equal), proving the
   baseline is stable. The assertions (`newTotalPreds >= oldTotalPreds`,
   `newTotalError <= oldTotalError`, `oldBetter/bothTotalPreds <= 0.5`)
   then flag future predictor regressions.

## Step 5 — Validate

```sh
# Run just the two previously-ignored tests
mvn -pl transitclockIntegration test -P include-integration-tests \
    -Dtest=PredictionAccuracyIntegrationTest,RecoverFromDetourTest

# Then run the whole integration suite to ensure 5A tests still pass
mvn -pl transitclockIntegration -am test -P include-integration-tests

# Then the full reactor with everything enabled
mvn install -P run-all-tests
```

## Pitfalls / things Claude should double-check

- **Don't commit the WMATA API key.** `.env` is gitignored; verify with
  `git status` before committing fixture changes.
- **Don't re-add `@Ignore`** after regenerating the pred baseline. The
  whole point of the refresh is to make those tests live signal again.
  If the test fails on first live run, investigate — don't silence it.
- **Don't break the passing 5A tests.** They use fixtures named `5A` on
  disk. If you're tempted to rename `5A` → something current for tidy
  consistency, stop — that means re-validating the 5A tests' assertions
  against new data, which is out of scope for the "fix broken tests"
  goal. Leave 5A alone unless the user explicitly expands scope.
- **Verify block-assignment type in the captured AVL.** Column 4
  (`assignmentType`) should be mostly `BLOCK`, with `TRIP_ID` fallback
  only for the minority of trips where WMATA didn't populate `block_id`.
  Current GTFS shows 100% `block_id` coverage, so `TRIP_ID` fallbacks
  should be rare. Heavy `TRIP_ID` usage means something changed and the
  promotion should pause.
- **The capture's timezone is `America/New_York`** regardless of the
  host clock. `BatchCsvAvlFeedModule` parses with the JVM default TZ,
  so tests must run with `-Duser.timezone=America/New_York` or
  equivalent — check how the existing suite sets this before assuming
  it'll "just work" on a Pacific-time dev box.
- **Don't resume into the same `--output-dir`.** The capture's dedup
  state isn't persisted across runs; resuming produces duplicates.
  Always start a new timestamped dir.
- **The detour test may need more than a fixture swap.** Real detour
  events are rare in any 12-hour capture. If you can't find one,
  document that in the PR and propose either (a) a longer/targeted
  capture, or (b) re-scoping the test — don't paper over it by
  weakening assertions.
