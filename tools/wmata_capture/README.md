# tools/wmata_capture

Capture live WMATA bus data into the exact fixture format the
`transitclockIntegration` suite already ingests, so we can refresh the
aging 2016 fixtures with fresh, realistic traces.

The capture is a single-file Python script (`capture.py`) with
[PEP 723](https://peps.python.org/pep-0723/) inline dependency metadata.
It's designed to run for hours in the background and produce:

1. `<output-dir>/gtfs/` — an unpacked static GTFS feed (the feed WMATA
   publishes at the instant you start the capture).
2. `<output-dir>/avl/<route_id>_<vehicle_id>.csv` — one CSV per vehicle,
   formatted for `BatchCsvAvlFeedModule` with header
   `vehicleId,time,assignmentId,assignmentType,heading,latitude,longitude`.
3. `<output-dir>/capture.log` — run log (appended across repeated runs
   against the same output dir).

## Why this exists

The [detour test](https://github.com/OneBusAway/trip-updates/issues/7)
replays vehicle 3151 on A40. The prediction accuracy test replays
vehicle 5506 on D40. Both tests are enabled. Use this tool to capture
replacement traces when the fixtures need refreshing. The prediction
baseline comes from replaying the captured trace.

## Prerequisites

- `uv` installed (`brew install uv` or see
  [astral.sh/uv](https://docs.astral.sh/uv/)).
- A WMATA developer API key from
  [developer.wmata.com](https://developer.wmata.com). The free tier is
  sufficient.
- `WMATA_API_KEY` available to the script. Copy `.env.example` to `.env`
  and drop your key in — the script auto-loads `tools/wmata_capture/.env`
  at startup, so you don't need `source .env` or any shell gymnastics.
  If you prefer an explicit `export WMATA_API_KEY=...`, that still wins
  over the file. **Never** commit the key, and never pass it as a CLI
  flag (it would show up in shell history and in `ps` output).

The script declares its own Python dependencies (`requests`,
`gtfs-realtime-bindings`) via PEP 723, so `uv run capture.py ...` will
resolve them into an ephemeral venv the first time.

## Run recipes

### Quick smoke test (5 minutes, one route)

```sh
# .env is auto-loaded from tools/wmata_capture/.env — no `source` needed.
uv run capture.py \
    --output-dir ./output/smoke-$(date +%Y%m%d-%H%M%S) \
    --duration-hours 0.083 \
    --routes A40
```

Expected output:

- `./output/smoke-.../gtfs/trips.txt` etc. present
- `./output/smoke-.../avl/A40_<vehicleId>.csv` for every A40 vehicle the
  feed reported
- `./output/smoke-.../capture.log` with `polls ok: ~10` and a row count

### Realistic fixture capture (AM rush, small route set)

```sh
uv run capture.py \
    --output-dir ./output/fixtures-$(date +%Y%m%d) \
    --duration-hours 4 \
    --poll-interval 30 \
    --routes D40,A40,D20
```

Run against Eastern weekday AM peak (~06:00–10:00 ET) for the most data
per vehicle. Background it with `nohup ... &` or run under `tmux`.

### Single-vehicle targeted capture

```sh
uv run capture.py \
    --output-dir ./output/target-$(date +%Y%m%d) \
    --duration-hours 2 \
    --vehicles 2113
```

## Promoting captures to fixtures

See `docs/integration-tests.md` for the full end-to-end plan. The short version:

1. **Subset the GTFS.** The unpacked feed under `output/<run>/gtfs/` is
   the whole WMATA system (~220 MB). Existing fixture dirs are
   single-route subsets (a few MB each). Use `subset_gtfs.py` to slice:
   ```sh
   uv run subset_gtfs.py \
       --input output/<run>/gtfs \
       --output output/<run>/gtfs-subsets/<ROUTE> \
       --route <ROUTE>
   ```
2. **Swap fixtures** into `transitclockIntegration/src/test/resources/`:
   ```sh
   rm -rf transitclockIntegration/src/test/resources/gtfs/<OLD>
   cp -R output/<run>/gtfs-subsets/<ROUTE> \
         transitclockIntegration/src/test/resources/gtfs/<ROUTE>

   rm transitclockIntegration/src/test/resources/avl/<OLD>_<vehicleId>.csv
   cp output/<run>/avl/<ROUTE>_<vehicleId>.csv \
      transitclockIntegration/src/test/resources/avl/<ROUTE>_<vehicleId>.csv
   ```
3. **Update the test's path constants** to the new route / vehicle.
4. **For the detour test**, pick a trace containing a real off-route
   excursion. Use `find_detour_candidates.py` to rank vehicles by
   detour-likeness against the route shape — fattest trace doesn't
   mean most detour-y:
   ```sh
   uv run find_detour_candidates.py \
       --gtfs output/<run>/gtfs-subsets/<ROUTE> \
       --avl-dir output/<run>/avl \
       --route-prefix <ROUTE>
   ```
5. **Prediction accuracy baseline (`pred/*.csv`)**. Replay the selected
   trace and export predictions after `PlaybackModule.runTrace` has
   flushed pending writes. Follow the [baseline instructions](../../docs/integration-tests.md#regenerating-predcsv-prediction-accuracy-baseline).

## Known caveats

- **The GTFS-RT feed repeats observations.** The script de-duplicates on
  `(vehicle_id, feed-reported timestamp)` within a single run, so a
  30-second poll interval against a feed that only updates every 60s
  won't double up. De-dup state is not persisted across runs — don't
  resume into the same output dir and expect continuity; start a new
  output dir.
- **Clock.** Timestamps are emitted in `America/New_York` local time
  formatted `MM-dd-yyyy HH:mm:ss` (the format `BatchCsvAvlFeedModule`
  parses using the JVM default timezone). The capture host's TZ does
  not matter.
- **Outages happen.** WMATA's API can return 5xx and can stall for
  minutes. The script retries with a bounded exponential backoff (up to
  ~2 minutes between attempts) rather than dying.
- **Route IDs changed.** WMATA's "Better Bus Network" redesign
  (effective June 2025) renamed every route to a `<zone-letter><number>`
  scheme (A\*, C\*, D\*, F\*, M\*, P\*). The 2016-era S2 / 3T / 5A
  short names no longer exist. Check `routes.txt` in a fresh capture
  before assuming any historical route still runs.

## Files

- `capture.py` — the capture script (PEP 723, single file).
- `subset_gtfs.py` — slice a full GTFS feed to one route with referential
  closure (routes → trips → stop_times → stops → shapes → calendar).
- `find_detour_candidates.py` — rank captured AVL traces by detour-
  likeness against a route's GTFS shape.
- `.env.example` — template for `WMATA_API_KEY`. Real `.env` is
  gitignored.
- `output/` — default capture destination. Gitignored.
