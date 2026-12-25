# 10 — Service interfaces

> **Tie-breaker.** Where this section and the Java code disagree, the Java code
> decides, except where the section states a departure on purpose. See
> [00-conventions.md](00-conventions.md#the-tie-breaker-the-java-decides).

## 1. Scope

This section specifies the boundary between Core (the long-running process that
turns vehicle locations into predictions) and everything that queries or
commands it: the REST API, the web UI, the GTFS-realtime feeds and a command
line client. In the Java system this boundary is eight Java RMI interfaces. The
section specifies:

- the eight services as language-neutral contracts: every operation, its
  parameters, result, ordering, error conditions and exact semantics
  (requirements IPC-001 to IPC-213);
- the data-transfer objects the operations return: every field, how it is
  derived from Core's internal state, and what a consumer sees when the value
  is missing (IPC-220 to IPC-291);
- the transport that carries the calls in the Java system — registry, ports,
  naming, routing of a call to the Core of the right agency, time-outs, retry
  and the cap on concurrent calls (IPC-300 to IPC-311);
- the command line client `RmiQuery` (IPC-340 and IPC-341).

Derived from, under `transitclock/src/main/java/org/transitclock/`:
`ipc/interfaces/**`, `ipc/servers/**`, `ipc/data/**`, `ipc/rmi/**`,
`ipc/clients/**`, `applications/RmiQuery.java`, `configData/RmiConfig.java`.
Where an operation's observable result is decided by a few lines in a class
outside those packages, that logic is specified here too, because the service
contract is incomplete without it: the query methods of
`core/dataCache/PredictionDataCache.java` and
`core/dataCache/VehicleDataCache.java`, `gtfs/StopsByLoc.java`,
`core/BlocksInfo.java`, the time-of-day tests in `db/structs/Block.java`, the
stop-ordering and route look-up methods of `db/structs/Route.java` and
`gtfs/DbConfig.java`, and `utils/OrderedCollection.java`.

Left to other sections:

- `ipc/jms` — see `05-avl-ingestion.md`.
- How predictions and vehicle snapshots get *into* the caches the services
  read — see `08-prediction-generation.md` and `06-matching.md`.
- How HTTP requests map to these operations and the JSON/XML shapes returned —
  see `11-rest-api.md` and `12-realtime-feeds-and-commands.md`.
- The persistent entities named here (Route, Trip, Block, TripPattern,
  StopPath, Stop, Calendar, Agency, VehicleConfig, WebAgency) — see
  `01-domain-model-and-schema.md`.
- What each monitor checks — see `14-operations-and-tooling.md`.
- The caches read by the cache-query and prediction-analysis services: the
  trip history, stop history, historical average and Kalman error caches and
  the stop-path prediction cache — see `08-prediction-generation.md`, sections
  3.11 to 3.14; the holding time cache — see
  `07-arrivals-departures-headways-holding.md`.

## 2. Concepts

**Core** — one process per agency. It holds the agency's GTFS configuration in
memory and the live state of every vehicle. All eight services are served by
Core.

**Web tier** — the REST API and web UI. One web tier process can serve several
agencies; each call names the agency and is routed to that agency's Core.

**Service, operation** — a service is a named group of operations (one Java RMI
interface). An operation is one request/response call. Operations are named in
this section as `Service.operation`.

**Data-transfer object (DTO)** — an immutable value returned by an operation.
The Java classes are named `Ipc…`; this section keeps those names.

**Absent** — the Java code returns `null`. This section says "absent" for a
missing single value and says so explicitly when an operation returns an absent
*collection* rather than an empty one, because the two are handled differently
by the REST layer.

**System time** — Core's notion of "now". It is the wall clock in normal
operation and the time of the most recent vehicle report when Core replays
recorded data (see `02-configuration-and-runtime.md`, "3.3 Agency identity,
time zone and clock"). Unless a requirement
says "wall clock", "now" means system time.

**Route identifier or short name** — most operations accept either the GTFS
`route_id` or the route's short name in one string parameter. A route's short
name is its GTFS `route_short_name`, or its display name when that is missing.
The two are tried in an order that differs between services (IPC-006).

**Stop identifier or code** — the predictions service accepts either the GTFS
`stop_id` or the integer `stop_code` in one string parameter (IPC-022).

**Prediction group** — the predictions for one route, one stop and one
destination (trip headsign), held as a list ordered by predicted time. The DTO
is `IpcPredictionsForRouteStopDest`. A stop served by one route with two
destinations has two groups.

**Schedule-based vehicle** — a synthetic vehicle Core creates for a block that
has no real vehicle, so that schedule-based predictions can be produced (see
`08-prediction-generation.md`). Its snapshot has `schedBasedPred = true`.

**Predictable** — a vehicle is predictable when Core has matched it to a trip
of a block (see `06-matching.md`).

**Active block** — a block whose time-of-day window contains "now" and whose
service runs today (or yesterday or tomorrow for windows that cross midnight);
defined exactly by IPC-071.

**UI trip pattern, UI stop, UI shape** — when a route is drawn on a map for a
rider who has chosen a stop, the part of the route still ahead of that stop is
drawn prominently and the rest is drawn faintly. The trip patterns chosen to
supply the prominent part are the UI trip patterns; stops and shapes carry an
`isUiStop` / `isUiShape` flag (IPC-244 to IPC-249).

## 3. Requirements

### 3.1 Rules common to all services

**[IPC-001]** (Core) Core MUST offer the eight services listed below for
exactly one agency, the agency it was started for. Every operation is implicitly
scoped to that agency; no operation takes an agency parameter on the Core side.
*Source: `applications/Core.java` `startRmiServers()`; each `ipc/servers/*Server.java` `start()`.*

| Service | Java interface | Purpose |
|---|---|---|
| Predictions | `PredictionsInterface` | Read current arrival/departure predictions |
| Vehicles | `VehiclesInterface` | Read vehicle snapshots, vehicle configuration, active blocks |
| Config | `ConfigInterface` | Read the agency's GTFS-derived configuration |
| Commands | `CommandsInterface` | Push vehicle locations; cancel/re-enable trips; reset a vehicle |
| CacheQuery | `CacheQueryInterface` | Inspect history and error caches |
| HoldingTime | `HoldingTimeInterface` | Read computed holding times |
| PredictionAnalysis | `PredictionAnalysisInterface` | Read stored per-segment travel-time predictions |
| ServerStatus | `ServerStatusInterface` | Run and read monitors; read Core's clock |

**[IPC-002]** (Core) Every value returned by an operation MUST be a snapshot:
later changes inside Core MUST NOT alter a value already returned, and a
returned collection MUST be internally consistent (a prediction group is copied
while no writer is modifying it).
*Source: `ipc/data/IpcPredictionsForRouteStopDest.java` clone constructor; `core/dataCache/VehicleDataCache.java` class comment.*

**[IPC-003]** (Core) An operation that looks up a single object by identifier
MUST return "absent" — not an error — when no such object exists, unless the
operation's own requirement says otherwise. An operation that returns a
collection MUST return an empty collection when nothing matches, unless its own
requirement says it returns an absent collection.
*Source: `ipc/servers/ConfigServer.java`, `ipc/servers/VehiclesServer.java` `getSerializableCollection()`.*

**[IPC-004]** (Core) When an operation fails inside Core, the caller MUST
receive an error that carries the failure's message text, and the failure MUST
NOT terminate Core or affect other calls. This section distinguishes three kinds
of failure: *invalid argument* (the caller named a route or stop that does not
exist; Java `IllegalArgumentException`), *internal error* (any other exception
raised while serving the call) and *unavailable* (the transport could not reach
Core; IPC-309). How each becomes an HTTP status is specified in
`11-rest-api.md`.
*Source: `ipc/rmi/RmiCallInvocationHandler.java` `lowLevelInvoke()`.*

**[IPC-005]** (Core) Operations MUST use system time for "now", except where a
requirement in this section says the Java code uses the wall clock.
*Source: `core/dataCache/PredictionDataCache.java` `getSystemTime()`.*

**[IPC-006]** (Core) A "route identifier or short name" parameter MUST be
resolved in the order given for the service that receives it:

| Service / operation | First try | Then |
|---|---|---|
| Predictions (all) | route with that `route_id` | route with that short name; if neither exists the call fails with invalid argument `Route <value> not valid` |
| Config (all) | route with that short name | route with that `route_id`; if neither exists the result is absent (or the entry is skipped in a list) |
| Vehicles `getForRoute` | the by-route vehicle index, keyed by short name | route with that `route_id`, then that route's short name in the index; if neither yields an index entry the result is empty |

The order only matters when one route's `route_id` equals another route's short
name.
*Source: `core/dataCache/PredictionDataCache.java` `getPredictions(String,String,String,int,double)`; `ipc/servers/ConfigServer.java` `getRoute(String)`; `core/dataCache/VehicleDataCache.java` `getVehiclesForRoute(String)`.*

**Quirk** — the three look-up orders are inconsistent. A reimplementation
SHOULD copy them, because a client that passes an ambiguous value gets
different routes from different endpoints today; it MAY unify them if the
agency data is known to have no route whose identifier is another route's short
name.

### 3.2 Predictions service

The predictions service reads the prediction store that the prediction
generator maintains (see `08-prediction-generation.md`, "Prediction cache").
For this section the store is a map from (route short name, stop identifier) to
a list of prediction groups, one group per destination, in the order the groups
were first created. Inside a group the predictions are ordered by
`predictionTime` ascending.

| Operation | Parameters | Result |
|---|---|---|
| `get` (route/stop) | `routeIdOrShortName` (string, may be absent = all routes at the stop), `stopIdOrCode` (string), `predictionsPerStop` (int) | list of `IpcPredictionsForRouteStopDest` |
| `get` (several) | `routeStops` (ordered list of pairs `routeIdOrShortName`, `stopIdOrCode`), `predictionsPerStop` (int) | list of `IpcPredictionsForRouteStopDest` |
| `get` (location) | `loc` (latitude, longitude), `maxDistance` (metres), `predictionsPerStop` (int) | list of `IpcPredictionsForRouteStopDest` |
| `getAllPredictions` | `predictionMaxFutureSecs` (int, seconds) | list of `IpcPredictionsForRouteStopDest` |

#### Predictions for one route and stop

**[IPC-020]** (Core) `Predictions.get(routeIdOrShortName, stopIdOrCode,
predictionsPerStop)` MUST return the result of the procedure in IPC-021 with no
direction filter and with `distanceToStop` = NaN.
*Source: `ipc/servers/PredictionsServer.java` `get(String,String,int)`.*

**[IPC-021]** (Core) The *route/stop procedure* takes `routeIdOrShortName`
(may be absent), `directionId` (may be absent), `stopIdOrCode`, `maxPerGroup`
and `distanceToStop`, and MUST run these steps in order:

1. Resolve the route (IPC-006, Predictions row). If `routeIdOrShortName` is
   absent, no route is selected and step 3 uses every route serving the stop.
   Otherwise the result of this step is the route's short name.
2. Resolve the stop (IPC-022).
3. Collect the stored groups. With a route: the groups stored under (route
   short name, stop identifier), possibly none. Without a route: for each route
   that serves the stop, the groups stored under (that route's short name, stop
   identifier), concatenated; the order of routes is unspecified.
4. In every collected group, remove expired predictions from the stored group
   itself (IPC-023).
5. Compute `horizon` = now + `transitclock.core.maxPredictionsTimeSecs` × 1000.
6. Decide whether to hide end-of-trip arrivals (IPC-024). The decision is made
   over all groups collected in step 3, before the direction filter.
7. For each collected group, in order:
   a. if `directionId` is given and differs from the group's `directionId`,
      skip the group;
   b. if step 6 decided to hide end-of-trip arrivals, and the group has at
      least one prediction, and every prediction in it has
      `atEndOfTrip = true`, skip the group;
   c. otherwise add a copy of the group made by IPC-025 with `maxPerGroup`,
      `horizon` and `distanceToStop`.
8. If the result is empty, add one placeholder group (IPC-026).
9. If at least one group in the result has a prediction, remove every group
   that has none.

The result is never absent and, when the call does not fail, never empty (except
for a stop served by no route in an implementation that repairs case (a) and the
second Quirk of IPC-026).
*Source: `core/dataCache/PredictionDataCache.java` `getPredictions(String,String,String,int,double)`, `getPredictionsForRouteStop()`.*

**[IPC-022]** (Core) A "stop identifier or code" MUST be resolved as follows.
If a stop with that `stop_id` exists, it is the stop. Otherwise the value is
parsed as a signed 32-bit decimal integer (a value outside that range counts as
not an integer) and looked up as a `stop_code`. If the value is not
an integer the call fails with invalid argument
`Stop <value> not a valid integer`; if it is an integer but no stop has that
code the call fails with invalid argument `Stop <value> not valid`.
*Source: `core/dataCache/PredictionDataCache.java` `getPredictions(String,String,String,int,double)`.*

**Quirk** — an unknown stop identifier that is not numeric (for example
`"Main&1st"`) is reported as "not a valid integer", which is misleading: the
caller never claimed it was a stop code. Copy the two messages if the REST
layer exposes them (see `11-rest-api.md`).

**[IPC-023]** (Core) Removing expired predictions from a group MUST walk the
group from its earliest prediction and remove each prediction whose
`predictionTime` is earlier than now, stopping at the first prediction that is
not expired. The removal changes the stored group, so it is visible to every
later reader.
*Source: `ipc/data/IpcPredictionsForRouteStopDest.java` `removeExpiredPredictions()`.*

**Quirk** (Legacy) — the Java method contains a customer-specific exception:
an expired prediction for stop `20097` or stop `93296` is kept while the
vehicle that it belongs to has no holding time. A reimplementation SHOULD NOT
copy it. The same method also keeps an expired prediction when the vehicle has
no state record at all; because looking up vehicle state creates the record,
that branch is never taken.

**[IPC-024]** (Core) End-of-trip arrivals MUST be hidden when all three hold:
at least one prediction in the collected groups has `atEndOfTrip = true`; at
least one has `atEndOfTrip = false`; and
`transitclock.prediction.returnArrivalPredictionForEndOfTrip` is false. The
purpose: at a terminal a rider should see departures, and should see arrivals
only when there is nothing else.
*Source: `core/dataCache/PredictionDataCache.java` `getPredictions(String,String,String,int,double)`.*

**[IPC-025]** (Core) Copying a group with (`maxPerGroup`, `horizon`,
`distanceToStop`) MUST produce a new group with the same route, stop, headsign
and direction fields, the given `distanceToStop`, and the first *n* predictions
of the source, where *n* is the smaller of `maxPerGroup` and the source's size,
cut short at the first prediction whose `predictionTime` is later than
`horizon`. The limit therefore applies per destination, not per stop: a stop
with two destinations and `maxPerGroup` = 3 can return six predictions.
*Source: `ipc/data/IpcPredictionsForRouteStopDest.java` private clone constructor.*

**[IPC-026]** (Core) The placeholder group gives a client the route and stop
names to display when there are no predictions. It MUST have: `routeShortName`
= the short name from step 1; `routeId`, `routeName`, `routeOrder` from the
route with that short name; `stopId` = the `stopIdOrCode` value exactly as the
caller passed it; `stopName` and `stopCode` from the stop with that `stop_id`;
`headsign` absent; `directionId` = the direction filter (absent when none);
`distanceToStop` as given; and no predictions.
*Source: `ipc/data/IpcPredictionsForRouteStopDest.java` constructor `(String,String,String,double)`.*

**Quirk** — building the placeholder fails with invalid argument in two cases
that are otherwise valid requests: (a) the route was absent ("all routes at
this stop") — message `routeShortName=null does not exist.`; (b) the stop was
given by `stop_code` — the placeholder looks the code up as a `stop_id`, message
`stopId=<value> does not exist.` So "all routes at stop X" and "stop by code"
succeed only when at least one group survives step 7. A reimplementation that
wants the same REST behaviour MUST reproduce the failure; one that wants to fix
it should return one empty group per route serving the stop, with `stopId` set
to the resolved identifier.

**Quirk** — in step 3 without a route, a stop that exists but is served by no
route causes an internal error (the routes-for-stop look-up returns nothing and
the Java code dereferences it). A reimplementation MAY return an empty
collection of groups instead and then proceed to step 8, where the placeholder
fails as in case (a) above unless that is repaired too. An imported
configuration never holds such a stop, because import removes stops that no trip
pattern uses (GTFS-260); it can come only from rows written another way.

**[IPC-027]** (Core) `Predictions.get(routeStops, predictionsPerStop)` MUST run
the route/stop procedure (IPC-021) once per pair, in list order, with no
direction filter and `distanceToStop` = NaN, and return the concatenation of
the results. If any pair fails the whole call fails with that pair's error.
*Source: `core/dataCache/PredictionDataCache.java` `getPredictions(List<RouteStop>,int)`.*

#### All predictions

**[IPC-028]** (Core) `Predictions.getAllPredictions(predictionMaxFutureSecs)`
MUST return a copy (IPC-025) of every stored group, made with no limit on the
number of predictions and `horizon` = now + `predictionMaxFutureSecs` × 1000,
omitting groups whose copy has no predictions. `distanceToStop` is NaN. The
order of groups is unspecified. This operation feeds the GTFS-realtime
TripUpdates feed (see `12-realtime-feeds-and-commands.md`).
*Source: `ipc/servers/PredictionsServer.java` `getAllPredictions()`; `core/dataCache/PredictionDataCache.java` `getAllPredictions()`.*

**Quirk** — the Java code computes `predictionMaxFutureSecs` × 1000 in 32-bit
signed arithmetic before adding it to now, so a value above 2 147 483 seconds
(about 24.8 days) wraps around: 2 147 484 gives −2 147 483 296 ms, a horizon
about 24.8 days in the past, and the result is then empty. A reimplementation
MUST do the multiplication in 64 bits. The only caller, the GTFS-realtime
TripUpdates feed, passes `transitclock.api.predictionMaxFutureSecs` (default
3600).

**[IPC-029]** (Core) `getAllPredictions` MUST NOT apply the steps of IPC-021
that the per-stop operations apply: it does not remove expired predictions, it
does not apply `transitclock.core.maxPredictionsTimeSecs`, and it does not hide
end-of-trip arrivals. A prediction whose time has passed stays in the result
until the generator replaces or removes it.
*Source: `core/dataCache/PredictionDataCache.java` `getAllPredictions()`.*

#### Predictions near a location

**[IPC-030]** (Extended) `Predictions.get(loc, maxDistance, predictionsPerStop)`
MUST:

1. choose the nearby stops (IPC-031), each a tuple (trip pattern, route short
   name, stop identifier, distance in metres);
2. for each tuple, in order, run the route/stop procedure (IPC-021) with the
   tuple's route short name, the trip pattern's `directionId` as direction
   filter, the stop identifier, `predictionsPerStop` and the tuple's distance;
3. append the groups returned; if the procedure returned no groups, append an
   empty group built from the tuple's trip pattern (IPC-032);
4. sort the combined list with the comparator of IPC-033 and return it.

*Source: `ipc/servers/PredictionsServer.java` `get(Location,double,int)`.*

Because the route/stop procedure never returns an empty list (IPC-021 step 8),
the fallback in step 3 is unreachable in the Java code; it is specified so that
a reimplementation that fixes the placeholder quirk still has a defined result.

**[IPC-031]** (Extended) The nearby stops MUST be chosen as follows. For each
route, in route-list order (IPC-100), skip the route unless its extent is within
`maxDistance` of `loc` (see `01-domain-model-and-schema.md`, "Extent"). For each
direction identifier of the route, in first-seen order over the route's trip
patterns (see `01-domain-model-and-schema.md`, "3.6 Route"), and each trip
pattern of that direction:

1. Walk the trip pattern's stop paths in order, keeping a best distance
   (initially infinite). A stop's distance is measured (DATA-021) from `loc` to
   the end-of-path location of its stop path (DATA-065), **not** to the
   coordinates of the stop's own record; this is also the distance carried in
   the tuple. A stop becomes the new best when its distance from
   `loc` is less than best distance + 40 m. If the stop that becomes best is the
   last stop of the trip pattern, the trip pattern yields nothing.
2. After the walk, if the best distance is greater than `maxDistance` the trip
   pattern yields nothing; otherwise it yields (trip pattern, route short name,
   best stop identifier, best distance).

Then, for the direction: if all yielded tuples name the same stop, the first
tuple is selected; otherwise, among the tuples whose stop currently has a
non-empty result from the route/stop procedure (run with that route short name,
no direction filter, no limit), the one with the smallest distance is selected
(the first of those at an equal distance);
if there is none, the direction contributes nothing.
*Source: `gtfs/StopsByLoc.java` `getStops()`, `determineClosestStop()`, `determineBestStopBasedOnPredictions()`.*

The 40 m allowance biases the choice toward the later of two stops that are
about equally far away, so a rider between two stops is sent to the one that
gives more time to walk and a shorter ride.

**Quirk** — in step 1 the comparison is repeated for every stop, so a *later*
stop less than 40 m farther than the current best replaces it, and the recorded
best distance can therefore increase along the walk. The "last stop" test is
applied whenever the last stop passes that comparison, even if an earlier stop
is nearer by less than 40 m. Copy the walk exactly; the selected stop depends
on it.

**Quirk** — "non-empty result" in the tie-break is always true, because the
route/stop procedure returns a placeholder group when there are no predictions.
The tie-break therefore reduces to "the nearest of the candidate stops". A
reimplementation that fixes the placeholder MUST test for groups that contain
at least one prediction, which is what the code intends.

**[IPC-032]** (Extended) An empty group built from a trip pattern MUST have
`routeId`, `routeShortName`, `headsign` and `directionId` from the trip pattern,
`routeName` and `routeOrder` from the trip pattern's route, `stopId` as given,
`stopName` and `stopCode` from that stop (absent if the stop is unknown), the
given `distanceToStop`, and no predictions. If the trip pattern's route does not
exist the construction fails with invalid argument
`RouteId=<id> does not exist.`
*Source: `ipc/data/IpcPredictionsForRouteStopDest.java` constructor `(TripPattern,String,double)`.*

**[IPC-033]** (Extended) The comparator for location results orders two groups
`a` and `b` by:

1. if `a.routeOrder` < `b.routeOrder`: `a` first, unless
   `a.distanceToStop` > `b.distanceToStop` + 80, in which case `b` first;
2. if the route orders are equal: by `directionId` as strings, ascending;
3. if `a.routeOrder` > `b.routeOrder`: `b` first, unless
   `b.distanceToStop` > `a.distanceToStop` + 80, in which case `a` first.

The effect: stops are listed in route order, except that a stop more than 80 m
nearer than another is listed first regardless of route.
*Source: `ipc/servers/PredictionsServer.java` `predsByLocComparator`, `DISTANCE_AT_WHICH_ROUTES_GROUPED`.*

**Quirk** — the comparator is not a consistent ordering: it is not transitive
(A can sort before B by route order, B before C by route order, and C before A
by distance). Java's sort may reject such a comparator with an error on some
inputs, and case 2 fails with an internal error when a `directionId` is absent.
A reimplementation SHOULD use a stable sort with this comparator and treat an
absent `directionId` as the empty string; the output order for inputs on which
the comparator is inconsistent is not defined.

### 3.3 Vehicles service

The vehicles service reads the vehicle snapshot store. Core replaces a
vehicle's snapshot (an `IpcVehicleComplete`, IPC-222 to IPC-228) wherever a
requirement says that the vehicle data cache is refreshed (mostly in
`06-matching.md`; also IPC-152, IPC-153 and PRED-096): for a processed report this is step 6 of MATCH-011, which a report that names a lead vehicle
does not reach. The snapshots are held in three indexes: by vehicle
identifier; by route short name (vehicles with no route are indexed under "no
route"); and by block identifier (a block can have more than one vehicle).
Schedule-based vehicles are stored in the same indexes, except that one that is
not predictable is removed from the index by vehicle identifier (MATCH-385 in
`06-matching.md`).

`IpcVehicle`, `IpcVehicleGtfsRealtime` and `IpcVehicleComplete` are three views
of one snapshot, each adding fields to the previous one. Operations that differ
only in the view they return are listed together.

| Operation | Parameters | Result |
|---|---|---|
| `get` / `getComplete` / `getGtfsRealtime` | none | all vehicles |
| `get` / `getComplete` | `vehicleId` | one vehicle or absent |
| `get` / `getComplete` | `vehicleIds` (collection) | the vehicles found |
| `getForRoute` / `getCompleteForRoute` | `routeIdOrShortName` | vehicles on the route |
| `getForRoute` / `getCompleteForRoute` | `routeIdsOrShortNames` (collection) | vehicles on the routes |
| `getVehicleConfigs` | none | collection of `IpcVehicleConfig` |
| `getActiveBlocks` | `routeIds` (collection, may be absent or empty), `allowableBeforeTimeSecs` (int) | collection of `IpcActiveBlock` |
| `getNumActiveBlocks` | same | int |
| `getActiveBlocksWithoutVehicles` | same | collection of `IpcActiveBlock` |
| `getActiveBlocksAndVehiclesByRouteId` | `routeId` (string), `allowableBeforeTimeSecs` | collection of `IpcActiveBlock` |
| `getActiveBlocksAndVehiclesByRouteName` | `routeName` (string), `allowableBeforeTimeSecs` | collection of `IpcActiveBlock` |
| `getVehiclesForBlocks` | none | collection of `IpcVehicle` |

#### Vehicle look-ups

**[IPC-050]** (Core) `Vehicles.get()`, `getComplete()` and `getGtfsRealtime()`
MUST return the snapshot of every vehicle in the store except schedule-based
vehicles (`schedBasedPred = true`). No age filter is applied: a vehicle that
last reported days ago is included until Core restarts or removes it. The order
is unspecified.
*Source: `ipc/servers/VehiclesServer.java` `get()`, `getComplete()`, `getGtfsRealtime()`; `core/dataCache/VehicleDataCache.java` `getVehicles()`, `filterSchedBasedVehicle()`.*

**[IPC-051]** (Core) `Vehicles.get(vehicleId)` and `getComplete(vehicleId)` MUST
return the snapshot stored for that identifier, or absent. No filter is applied,
so a schedule-based vehicle is returned when asked for by identifier.
*Source: `ipc/servers/VehiclesServer.java` `get(String)`; `core/dataCache/VehicleDataCache.java` `getVehicle()`.*

**Quirk** — an absent `vehicleId` is an internal error in the Java system, not
an absent result: the by-identifier index is a concurrent hash map, which
rejects an absent key. The same applies to an absent element of the collection
in IPC-052, to `Commands.setVehicleUnpredictable` (IPC-152) and to
`HoldingTime.getHoldTime` in the cases listed in IPC-190. A reimplementation
SHOULD return absent (skip the element; for the command, fail with invalid
argument).

**[IPC-052]** (Core) `Vehicles.get(vehicleIds)` and `getComplete(vehicleIds)`
MUST return the stored snapshot for each identifier in the order given,
omitting identifiers with no snapshot. No filter is applied. An identifier that
appears twice in the input appears twice in the result. An absent collection is
an internal error.
*Source: `core/dataCache/VehicleDataCache.java` `getVehicles(Collection)`.*

**[IPC-053]** (Core) `Vehicles.getForRoute(routeIdOrShortName)` and
`getCompleteForRoute(routeIdOrShortName)` MUST:

1. treat an empty string as "no route"; an absent value also means "no route";
2. find the by-route index entry (IPC-006, Vehicles row); "no route" selects
   the vehicles that are not matched to any route;
3. if there is no entry, return an empty collection;
4. drop every vehicle whose last report is too old: a vehicle is kept only if
   it is at a layover (`isLayover = true`) or its report time is later than
   now − 15 minutes;
5. drop schedule-based vehicles;
6. return the rest, in unspecified order.

*Source: `core/dataCache/VehicleDataCache.java` `getVehiclesForRoute(String)`, `filterOldAvlReports()`, `MAX_AGE_MSEC`; `ipc/servers/VehiclesServer.java` `getSerializableCollection()`.*

The layover exemption exists because a vehicle waiting at a terminal may
legitimately not report for a long time. The 15 minutes is a constant, not a
configuration parameter.

**[IPC-054]** (Core) `Vehicles.getForRoute(routeIdsOrShortNames)` and
`getCompleteForRoute(routeIdsOrShortNames)` MUST return the concatenation, in
input order, of the single-route result (IPC-053) for each element. An empty
collection gives an empty result. A route named twice (for example once by
identifier and once by short name) contributes its vehicles twice. An absent
collection is an internal error.
*Source: `core/dataCache/VehicleDataCache.java` `getVehiclesForRoute(Collection)`.*

**[IPC-055]** (Extended) `Vehicles.getVehicleConfigs()` MUST return one
`IpcVehicleConfig` (IPC-284) for every vehicle Core knows the static
configuration of: the rows of the vehicle configuration table, read from the
database the first time they are needed, plus every vehicle identifier seen in
a real (not schedule-based) vehicle report since, each of which is also queued
to be written to that table with only its identifier set. The order is
unspecified.
*Source: `ipc/servers/VehiclesServer.java` `getVehicleConfigs()`; `core/dataCache/VehicleDataCache.java` `getVehicleConfigs()`, `cacheVehicleConfig()`.*

#### Active blocks

**[IPC-070]** (Extended) The *active block list* for (`routeIds`,
`allowableBeforeTimeSecs`) MUST be computed as:

1. Let `secs` be the seconds into the day of now, in the agency time zone.
   Build a set of service identifiers: those in effect on the day of now; plus
   those in effect on the day of now − 24 h if `secs` < 4 × 3600; plus those in
   effect on the day of now + 24 h if `secs` > 86 400 −
   `allowableBeforeTimeSecs`. (Which service identifiers are in effect on a
   day is specified with `ServiceUtils` in `06-matching.md`.)
2. For every service identifier in the set and every block of that service,
   include the block when both hold:
   - `routeIds` is absent or empty, or the block's set of route identifiers
     contains at least one element of `routeIds` (these are `route_id` values;
     short names do not match);
   - the block is active at now with `allowableBeforeTimeSecs` (IPC-071).

The order of the list is unspecified.
*Source: `core/BlocksInfo.java` `getCurrentlyActiveBlocks(Collection,Set,int,int)`.*

**[IPC-071]** (Extended) A block with start time `S` and end time `E` (seconds
after midnight of its service day; `E` can exceed 86 400) is *active* at
instant `t` with allowance `b` seconds when, with `secs` the seconds into the
day of `t`, at least one of these holds (all comparisons strict):

- the block's service is in effect on the day of `t`, and
  `S − b` < `secs` < `E`;
- the block's service is in effect on the day of `t` − 24 h, and
  `S − b` < `secs` + 86 400 < `E`;
- the block's service is in effect on the day of `t` + 24 h, and
  `S − b` < `secs` − 86 400 < `E`.

This is the block activity test of `01-domain-model-and-schema.md`, "3.11
Block", with no after-start limit; it is restated here because the service
results depend on its strict comparisons.
*Source: `db/structs/Block.java` `isActive(Date,int,int)` with third argument −1.*

**[IPC-072]** (Extended) The *active trip index* of a block for
`allowableBeforeTimeSecs` MUST be computed, with `secs` the seconds into the day
of the **wall clock**, as the first of:

1. the index of the first trip, in block order, whose end time is greater than
   `x`, provided `x` is greater than the start time of the block's first trip —
   tried with `x` = `secs`, then `secs` + 86 400, then `secs` − 86 400;
2. 0, if none of those matched and the block is active (IPC-071) at the wall
   clock time with `allowableBeforeTimeSecs`;
3. −1.

*Source: `db/structs/Block.java` `activeTripIndex(Date,int)`, private `activeTripIndex(int)`; `ipc/servers/VehiclesServer.java` `getActiveBlocks()` (`new Date()`).*

**Quirk** — the block list uses system time but the active trip index uses the
wall clock. They agree in normal operation and disagree during playback of
recorded data, where the index is usually −1. A reimplementation SHOULD use
system time for both.

**Quirk** — the Java comment on the private helper says a trip matches when the
time lies between the end of the previous trip and the end of the trip, but the
"previous end" variable is initialised to the first trip's start time and never
updated. Because trips are in time order the result is the same.

**[IPC-073]** (Extended) `Vehicles.getActiveBlocks(routeIds,
allowableBeforeTimeSecs)` MUST return one `IpcActiveBlock` per block of the
active block list (IPC-070), containing the block as an `IpcBlock` (IPC-260),
its active trip index (IPC-072) and the `IpcVehicle` view of every vehicle in
the by-block index for the block's identifier (IPC-052; no age or
schedule-based filter, and the index is keyed by block identifier alone, so a
vehicle on the same block identifier of another service is included). The
result MUST be sorted by IPC-074.
*Source: `ipc/servers/VehiclesServer.java` `getActiveBlocks()`.*

**[IPC-074]** (Extended) Active blocks MUST be sorted with a stable sort by:
(1) entries whose active trip index is −1, or whose active trip's route or
route order is unknown, first; (2) the route order of the active trip's route,
ascending (route order is defined in `01-domain-model-and-schema.md`, "3.6
Route");
(3) the block's start time, ascending.
*Source: `ipc/data/IpcActiveBlock.java` `blockComparator`, `sort()`.*

**Quirk** — the Java comparator is not a consistent ordering for rule (1):
when both entries are "unknown" it reports the first argument as smaller
whichever way round they are given (it tests the first argument, returns −1,
and never looks at the second). The relative order of two or more unknown
entries in the Java output is therefore whatever the sort happens to produce,
not their input order, and Java's list sort may reject the comparator
("Comparison method violates its general contract") on lists of 32 or more
entries that contain several unknown ones. A reimplementation MUST treat two
unknown entries as equal, which with a stable sort keeps them in input order
ahead of every known entry.

**[IPC-075]** (Extended) `Vehicles.getNumActiveBlocks(routeIds,
allowableBeforeTimeSecs)` MUST return the length of the active block list
(IPC-070). It does not compute trip indexes or vehicles.
*Source: `ipc/servers/VehiclesServer.java` `getNumActiveBlocks()`.*

**[IPC-076]** (Extended) `Vehicles.getActiveBlocksWithoutVehicles(routeIds,
allowableBeforeTimeSecs)` MUST return the same as `getActiveBlocks` except that
every entry's vehicle collection is empty, and a block whose conversion fails
is logged as a warning and left out instead of failing the call.
*Source: `ipc/servers/VehiclesServer.java` `getActiveBlocksWithoutVehicles()`.*

**[IPC-077]** (Extended) `Vehicles.getActiveBlocksAndVehiclesByRouteId(routeId,
allowableBeforeTimeSecs)` MUST compute the active block list (IPC-070) for the
one-element collection [`routeId`], then keep only the blocks whose *active
trip* (IPC-072) is on that route, and return them as in IPC-073, sorted by
IPC-074. The second test removes interlined blocks that serve the route only
earlier or later in the day.
*Source: `ipc/servers/VehiclesServer.java` `getActiveBlocksAndVehiclesByRouteId(String,int)` and private overload.*

**Quirk** — an absent or empty `routeId` yields an empty result (no block's
route set contains it), although the interface comment says it means "all
routes". A block whose active trip index is −1 causes an internal error in this
operation. Copy the first; a reimplementation SHOULD skip such blocks instead
of failing.

**[IPC-078]** (Extended)
`Vehicles.getActiveBlocksAndVehiclesByRouteName(routeName,
allowableBeforeTimeSecs)` MUST query the database for the distinct `route_id`
values of all route rows whose display name equals `routeName` (in every
configuration revision, not only the active one) and return the result of
IPC-077's procedure for that collection of identifiers.
*Source: `ipc/servers/VehiclesServer.java` `getActiveBlocksAndVehiclesByRouteName()`.*

**Quirk** — when no route has that name the collection of identifiers is empty,
an empty collection means "no route filter" (IPC-070), and the operation
returns **every** active block. A reimplementation SHOULD return an empty result
for an unknown route name, and SHOULD resolve the name against the in-memory
configuration of the active revision instead of querying the database.

**[IPC-079]** (Extended) `Vehicles.getVehiclesForBlocks()` MUST compute the
active block list with no route filter, with the before-allowance
`transitclock.core.blockactiveForTimeBeforeSecs` and — unlike every other
operation here — an after-start limit
`transitclock.core.blockactiveForTimeAfterSecs`: when that limit is zero or
positive, the upper bound `E` in IPC-071 is replaced by `S` + limit. It MUST
return the `IpcVehicle` view of every vehicle in the by-block index of those
blocks (IPC-052). Blocks with no vehicle contribute nothing.
*Source: `ipc/servers/VehiclesServer.java` `getVehiclesForBlocks()`; `core/BlocksInfo.java` `getCurrentlyActiveBlocks()`.*

### 3.4 Config service

The config service reads the in-memory copy of the agency's configuration for
the active configuration revision (see `01-domain-model-and-schema.md`,
"Revisions"). Nothing in this service changes state. The vehicle identifier
list is the one exception to "configuration": it comes from the vehicle
configuration store (IPC-055).

| Operation | Parameters | Result |
|---|---|---|
| `getRoutes` | none | collection of `IpcRouteSummary` |
| `getRoute` | `routeIdOrShortName`, `directionId`?, `stopId`?, `tripPatternId`? | `IpcRoute` or absent |
| `getRoutes` | `routeIdsOrShortNames` (list, may be absent or empty) | list of `IpcRoute` |
| `getStops` | `routeIdOrShortName` | `IpcDirectionsForRoute` or absent |
| `getBlock` | `blockId`, `serviceId`? | `IpcBlock` or absent |
| `getBlocks` | `blockId` | collection of `IpcBlock` |
| `getTrip` | `tripId` (trip identifier or trip short name) | `IpcTrip` or absent |
| `getTripPatterns` | `routeIdOrShortName` | list of `IpcTripPattern`, or absent |
| `getSchedules` | `routeIdOrShortName` | list of `IpcSchedule`, or absent |
| `getAgencies` | none | list of Agency |
| `getCurrentCalendars` / `getAllCalendars` | none | list of `IpcCalendar` |
| `getVehicleIds` | none | list of string |
| `getServiceIds` / `getCurrentServiceIds` | none | list of string |
| `getTripIds` | none | list of string |
| `getBlockIds` | none, or `serviceId`? | list of string |

A `?` marks a parameter that may be absent.

**[IPC-100]** (Core) `Config.getRoutes()` MUST return an `IpcRouteSummary`
(IPC-240) for every route of the active configuration revision, in route-list
order: the order in which Core loaded the routes, which is by route order
ascending and then short name ascending (see `01-domain-model-and-schema.md`,
"3.6 Route", for the load order and its treatment of routes without a
configured route order).
*Source: `ipc/servers/ConfigServer.java` `getRoutes()`; `gtfs/DbConfig.java` `getRoutes()`.*

**[IPC-101]** (Core) `Config.getRoute(routeIdOrShortName, directionId, stopId,
tripPatternId)` MUST resolve the route (IPC-006, Config row) and return absent
if there is none; otherwise it returns an `IpcRoute` built from the route and
the three optional selectors (IPC-241 to IPC-249).
*Source: `ipc/servers/ConfigServer.java` `getRoute(String,String,String,String)`.*

**[IPC-102]** (Core) `Config.getRoutes(routeIdsOrShortNames)` MUST return, when
the list is absent or empty, an `IpcRoute` for every route in route-list order;
otherwise an `IpcRoute` for each list element that resolves to a route (IPC-006,
Config row), in list order, silently skipping elements that do not. Every
`IpcRoute` is built with all three selectors absent.
*Source: `ipc/servers/ConfigServer.java` `getRoutes(List)`.*

**[IPC-103]** (Core) `Config.getStops(routeIdOrShortName)` MUST return absent
if the route does not resolve; otherwise an `IpcDirectionsForRoute` (IPC-243)
in which every stop has `isUiStop = true`.
*Source: `ipc/servers/ConfigServer.java` `getStops()`.*

**[IPC-104]** (Core) `Config.getBlock(blockId, serviceId)` MUST return the
block with that identifier in that service, as an `IpcBlock` (IPC-260), or
absent. When `serviceId` is absent, the *current services* (IPC-115) are tried
in their order and the first one that has a block with that identifier
supplies the result.
*Source: `ipc/servers/ConfigServer.java` `getBlock()`; `gtfs/DbConfig.java` `getBlock(String,String)`.*

**[IPC-105]** (Core) `Config.getBlocks(blockId)` MUST return an `IpcBlock` for
the block with that identifier in every service that has one. The order is
unspecified. The result is empty, not absent, when there is none.
*Source: `ipc/servers/ConfigServer.java` `getBlocks()`; `gtfs/DbConfig.java` `getBlocksForAllServiceIds()`.*

**[IPC-106]** (Core) `Config.getTrip(tripId)` MUST return, as an `IpcTrip`
(IPC-261): the trip with that `trip_id`; otherwise, among the trips whose
`trip_short_name` equals the value, the first one (in the order the trips
were read from the database) whose service is one of the current services
(IPC-115); otherwise absent. A trip short name that exists only on services
that are not current therefore gives absent.
*Source: `ipc/servers/ConfigServer.java` `getTrip()`; `gtfs/DbConfig.java` `getTrip()`, `getTripUsingTripShortName()`, `getTripForCurrentService()`.*

**[IPC-107]** (Core) `Config.getTripPatterns(routeIdOrShortName)` MUST return
an absent list when the route does not resolve or has no trip patterns;
otherwise an `IpcTripPattern` (IPC-263) for each of the route's trip patterns,
in the order Core holds them.
*Source: `ipc/servers/ConfigServer.java` `getTripPatterns()`.*

**[IPC-108]** (Extended) `Config.getSchedules(routeIdOrShortName)` MUST return
an absent list when the route does not resolve; otherwise the schedule tables
built from every block, of every service, that serves the route (IPC-270 to
IPC-274).
*Source: `ipc/servers/ConfigServer.java` `getSchedules()`.*

**Quirk** — a route that resolves but has no blocks causes an internal error
(the block list is absent and is iterated). A reimplementation SHOULD return an
empty list.

**[IPC-109]** (Core) `Config.getAgencies()` MUST return the agency records of
the active configuration revision in stored order (IPC-291). The first is the
agency whose time zone Core uses.
*Source: `ipc/servers/ConfigServer.java` `getAgencies()`; `gtfs/DbConfig.java` `getAgencies()`.*

**[IPC-110]** (Extended) `Config.getAllCalendars()` MUST return an
`IpcCalendar` (IPC-281) for every calendar row of the active configuration
revision, in stored order. `Config.getCurrentCalendars()` MUST return, for each
of the current services (IPC-115), in their order, the first calendar row with
that service identifier; a service that is current only because of a
calendar-date exception and has no calendar row contributes nothing.
*Source: `ipc/servers/ConfigServer.java` `getAllCalendars()`, `getCurrentCalendars()`; `core/ServiceUtils.java` `getCurrentCalendars()`.*

**[IPC-111]** (Extended) `Config.getServiceIds()` MUST return the service
identifier of every calendar row, in stored order (one entry per row).
`Config.getCurrentServiceIds()` MUST return the service identifiers of
`getCurrentCalendars()` in the same order.
*Source: `gtfs/DbConfig.java` `getServiceIds()`, `getCurrentServiceIds()`.*

**Quirk** — both lists are derived from calendar rows, so a service defined
only in `calendar_dates.txt` never appears, even on a day it runs, although
blocks of that service are active (IPC-070 uses the service calendar directly).
A reimplementation SHOULD copy this unless the REST layer's consumers are known
not to depend on it.

**[IPC-112]** (Extended) `Config.getVehicleIds()` MUST return the identifier
of every vehicle in the vehicle configuration store (IPC-055), in unspecified
order.
*Source: `ipc/servers/ConfigServer.java` `getVehicleIds()`.*

**[IPC-113]** (Extended) `Config.getTripIds()` MUST return the identifier of
every trip of the active configuration revision, in unspecified order. In the
Java system the first call loads all trips from the database and can take
seconds.
*Source: `ipc/servers/ConfigServer.java` `getTripIds()`; `gtfs/DbConfig.java` `getTrips()`.*

**[IPC-114]** (Extended) `Config.getBlockIds()` MUST return each distinct block
identifier once (a block identifier used by several services appears once), in
unspecified order. `Config.getBlockIds(serviceId)` MUST return the same when
`serviceId` is absent; otherwise the identifiers of the blocks of that service,
in unspecified order, and an empty list for an unknown service.
*Source: `ipc/servers/ConfigServer.java` `getBlockIds()`, `getBlockIds(String)`.*

**[IPC-115]** (Core) The *current services* used by IPC-104, IPC-106, IPC-110
and IPC-111 MUST be computed from system time `t` as follows. Let `today` be
the service identifiers in effect on the day of `t`, in this order: the
calendar rows that are valid on that day and run on its day of the week, in
stored order, then each service added for that date by a calendar-date
exception, in stored order, with services removed by a calendar-date exception
taken out (which service identifiers are in effect on a day is specified with
`ServiceUtils` in `06-matching.md`). Let `secs` be the seconds into the day of
`t` in the agency time zone.

- If `secs` is greater than
  `transitclock.service.minutesIntoMorningToIncludePreviousServiceIds` × 60
  (default 240 minutes, so 14 400 s): the current services are `today`, in
  that order.
- Otherwise (at or before that time of day): the current services are the
  union of `today` and the services in effect on the day of `t` − 24 h, as a
  set without duplicates.

*Source: `core/ServiceUtils.java` `getServiceIds(Date)`, `getServiceIdsForDayNoCache()`.*

**Quirk** — in the second case the Java code builds a hash set, so the order
of the current services is unspecified. It decides which service supplies the
block in `getBlock` without a service when the block identifier exists in
both yesterday's and today's services, and the order of
`getCurrentCalendars` and `getCurrentServiceIds`. A reimplementation SHOULD
use today's services in order followed by yesterday's services not already
listed.

### 3.5 Commands service

| Operation | Parameters | Result |
|---|---|---|
| `pushAvl` | one `IpcAvl` | absent (the declared result is an error string that is never set) |
| `pushAvl` | collection of `IpcAvl` | absent |
| `setVehicleUnpredictable` | `vehicleId` | none |
| `cancelTrip` | `tripId`, `startTripTime`? (local date-time) | absent on success, or an error string |
| `reenableTrip` | `tripId`, `startTripTime`? (local date-time) | absent on success, or an error string |

**[IPC-150]** (Core) `Commands.pushAvl(avl)` MUST convert the `IpcAvl` to a
vehicle report (IPC-151) and submit it to the same queue that the vehicle-feed
modules submit to (see `05-avl-ingestion.md`, "3.3 Direct path: executor and
queue"), then return
without waiting for the report to be processed. The collection form does the
same for each element in iteration order. Both return absent whether or not the
report is later accepted, filtered or discarded.
*Source: `ipc/servers/CommandsServer.java` `pushAvl(IpcAvl)`, `pushAvl(Collection)`.*

**[IPC-151]** (Core) The conversion of an `IpcAvl` to a vehicle report MUST
copy `vehicleId`, `time`, `latitude`, `longitude`, `assignmentId` and
`assignmentType`; set speed to "no value" when `speed` is NaN and likewise
heading when `heading` is NaN; and truncate `source` to its first 10
characters. `driverId`, `licensePlate` and `passengerCount` are **not** copied:
the report has no driver, licence plate, passenger count or passenger fullness.
The processed-time of the report is unset until it is processed.
*Source: `db/structs/AvlReport.java` constructor `AvlReport(IpcAvl)`, `sized()`.*

**Quirk** — dropping driver, licence plate and passenger count means a report
pushed through this service carries less than the same report received from a
feed module. It looks like an omission. A reimplementation MAY carry them
through; nothing downstream depends on their absence.

**Quirk** — `IpcAvl` stores latitude and longitude as 32-bit floats (IPC-221),
so a pushed position is rounded to roughly one metre before matching. A
reimplementation SHOULD use 64-bit values at this boundary; expect last-digit
differences against Java output if it does.

**[IPC-152]** (Extended) `Commands.setVehicleUnpredictable(vehicleId)` MUST, in
order:

1. record a vehicle event (see `01-domain-model-and-schema.md`, "VehicleEvent")
   with event type and description both equal to the literal text
   `Command called to make vehicleId unpredicable. ` (including the misspelling
   and the trailing space), `predictable` = false, `becameUnpredictable` = the
   vehicle's predictable flag before the call, no supervisor, and the vehicle's
   last report and last match supplying time, location, route, block, service,
   trip and stop;
2. clear the vehicle's match, which makes it not predictable (see
   `06-matching.md`, "Making a vehicle unpredictable");
3. remove the vehicle's predictions from the prediction store;
4. replace the vehicle's snapshot in the vehicle store.

Only the match is cleared; the operation does not touch the assignment
information the vehicle's feed supplies, so the vehicle's next report is
matched from scratch (see `06-matching.md`) and can make it predictable
again. Clearing the match also clears the vehicle's `canceled` flag.
*Source: `ipc/servers/CommandsServer.java` `setVehicleUnpredictable()`.*

**Quirk** — for a vehicle identifier Core has never seen, the call creates an
empty state record for that identifier and then fails with an internal error
(there is no last report). A reimplementation SHOULD fail with invalid argument
and create nothing.

**[IPC-153]** (Extended) `Commands.cancelTrip(tripId, startTripTime)` and
`Commands.reenableTrip(tripId, startTripTime)` MUST locate the target vehicle
by scanning every snapshot in the vehicle store, including schedule-based
vehicles, in unspecified order, and choosing the first whose `tripId` equals
the parameter and for which either (a) the trip has a schedule, or (b) the
trip has no schedule (a frequency-based trip) and the snapshot's
`tripStartEpochTime` equals `startTripTime` converted to epoch milliseconds in
the Core process's default time zone with seconds precision (0 when
`startTripTime` is absent). Then:

- no vehicle found: return the string `TripId id is not currently available`
  and change nothing;
- the vehicle has no last report: return the string
  `vehicle with this trip id does not have avl report` and change nothing;
- otherwise: set the vehicle's `canceled` flag to true (`cancelTrip`) or false
  (`reenableTrip`), replace its snapshot in the vehicle store, process the
  vehicle's last report again through the normal report-processing path,
  synchronously, and return absent.

Re-processing regenerates the vehicle's predictions with the new flag, which
is how the cancellation reaches the prediction DTOs (`isCanceled`, IPC-230) and
the GTFS-realtime feed (see `12-realtime-feeds-and-commands.md`). The flag is
cleared automatically the next time the vehicle is given a match whose trip
differs from that of its previous match, and whenever its match is cleared —
including by `setVehicleUnpredictable`.
*Source: `ipc/servers/CommandsServer.java` `cancelTrip()`, `reenableTrip()`, `getVehicleStateForTrip()`; `core/VehicleState.java` `setMatch()`.*

**Quirk** — a trip can only be cancelled while some vehicle (real or
schedule-based) is currently matched to it; a trip later in the day cannot be
cancelled in advance. The conversion of `startTripTime` uses the process's
default time zone, not the agency time zone. A reimplementation SHOULD use the
agency time zone.

### 3.6 CacheQuery service

This service exposes, for debugging and for the prediction-quality pages of the
web UI, the contents of caches that the prediction algorithms use. The trip
history, stop history, historical average and Kalman error caches are
specified in `08-prediction-generation.md` (sections 3.11 to 3.14); the
holding time cache is specified in
`07-arrivals-departures-headways-holding.md`. Several operations do not work
with the default cache implementations; each requirement states the intended
contract and a Quirk states what the Java system does.

| Operation | Parameters | Result |
|---|---|---|
| `getStopArrivalDepartures` | `stopId` | list of `IpcArrivalDeparture`, or absent |
| `getTripArrivalDepartures` | `tripId`?, `date`? (local date), `starttime`? (int, seconds into day) | list of `IpcArrivalDeparture` |
| `getHistoricalAverage` | `tripId`, `stopPathIndex` | `IpcHistoricalAverage` |
| `getKalmanErrorValue` | `tripId`, `stopPathIndex` | number |
| `getScheduledBasedHistoricalAverageCacheKeys` | none | list of `IpcHistoricalAverageCacheKey` |
| `getFrequencyBasedHistoricalAverageCacheKeys` | none | list of `IpcHistoricalAverageCacheKey` |
| `getKalmanErrorCacheKeys` | none | list of `IpcKalmanErrorCacheKey` |
| `getHoldingTimeCacheKeys` | none | list of `IpcHoldingTimeCacheKey` |
| `entriesInCache` | `cacheName` | int |

**[IPC-170]** (Extended) `CacheQuery.getStopArrivalDepartures(stopId)` MUST
return the arrival and departure events recorded in the stop history cache for
that stop on the current day — the day that contains the **wall clock** now,
starting at local midnight in the Core process's default time zone — in the
order the cache holds them, or absent when the cache has no entry for that stop
and day. Any failure is reported as an internal error carrying the failure's
text (but see the Quirk after IPC-171 for how the Java system delivers it).
*Source: `ipc/servers/CacheQueryServer.java` `getStopArrivalDepartures()`; `core/dataCache/StopArrivalDepartureCacheKey.java` `setDate()`.*

**[IPC-171]** (Extended) `CacheQuery.getTripArrivalDepartures(tripId, date,
starttime)` MUST collect events from the trip history cache, whose entries are
keyed by (trip identifier, start of the service day, trip start time in seconds
into the day), according to which parameters are present:

| `tripId` | `date` | `starttime` | Events collected |
|---|---|---|---|
| present | present | present | the entry with exactly that key |
| present | present | absent | every entry for that trip on that day |
| present | absent | absent | every entry for that trip |
| absent | present | absent | every entry on that day |
| any other combination | | | none |

`date` is converted to an instant as local midnight in the Core process's
default time zone. The collected events MUST be returned sorted by event time
**descending** (latest first).
*Source: `ipc/servers/CacheQueryServer.java` `getTripArrivalDepartures()`; `core/dataCache/IpcArrivalDepartureComparator.java`.*

**Quirk** — with the default cache implementation
(`transitclock.core.cache.tripDataHistoryCache` =
`org.transitclock.core.dataCache.ehcache.frequency.TripDataHistoryCache`, and
equally the Ehcache `scheduled` variant) the cache cannot list its keys, so
rows 2 to 4 of the table fail with an internal error; and row 1 fails with an
internal error when the entry does not exist. "Exact key, entry exists" succeeds,
but only the `scheduled` variant ever holds an entry (PRED-142 in
`08-prediction-generation.md`), so with the default every form of the table's
first four rows fails. The other combinations return an empty list (observed). A
reimplementation SHOULD implement the table and return an empty
list where the Java system fails.

**Quirk** — `getStopArrivalDepartures` and `getTripArrivalDepartures` are the
only two operations of any service that catch every exception inside Core and
re-raise it as a Java `RemoteException` (message: the original exception's
`toString()` text). The client transport cannot tell that from a transport
failure, so — unlike other exceptions raised inside Core (IPC-309) — the call is sent a
second time, and when it fails again the caller receives the "Gave up after
second attempt" transport error of IPC-309 instead of the internal error. The
failing rows of the table above are therefore each executed twice per request
and reported to the REST layer as "unavailable". A reimplementation SHOULD
report an internal error and MUST NOT retry it.

**[IPC-172]** (Extended) `CacheQuery.getHistoricalAverage(tripId,
stopPathIndex)` MUST return the count and average held in the schedule-based
historical average cache for the travel time of that stop path of that trip.
When there is no entry it MUST return an `IpcHistoricalAverage` with `count` =
0 and `average` = 0.0, not absent.
*Source: `ipc/servers/CacheQueryServer.java` `getHistoricalAverage()`; `ipc/data/IpcHistoricalAverage.java`.*

**[IPC-173]** (Extended) `CacheQuery.getKalmanErrorValue(tripId,
stopPathIndex)` MUST return the error value held in the Kalman error cache for
that trip and stop path.
*Source: `ipc/servers/CacheQueryServer.java` `getKalmanErrorValue()`.*

**Quirk** — when there is no entry the Java system fails with an internal
error. A reimplementation SHOULD return absent.

**[IPC-174]** (Extended) `getScheduledBasedHistoricalAverageCacheKeys()`,
`getKalmanErrorCacheKeys()` and `getHoldingTimeCacheKeys()` MUST return one key
DTO (IPC-288) per entry of, respectively, the schedule-based historical average
cache, the Kalman error cache and the holding time cache, in unspecified order.
*Source: `ipc/servers/CacheQueryServer.java` `getScheduledBasedHistoricalAverageCacheKeys()`, `getKalmanErrorCacheKeys()`, `getHoldingTimeCacheKeys()`.*

**Quirk** — in the Java system all three fail with an internal error under the
default configuration, because the default cache classes return no key list
(`ScheduleBasedHistoricalAverageCache.getKeys()`,
`ehcache.KalmanErrorCache.getKeys()` and `HoldingTimeCache.getKeys()` return
`null`). The alternative JCS-based Kalman error cache does not
list its keys either: it returns an empty list or fails with a class-cast error
(observed). The
holding time listing usually fails earlier, as described under IPC-190.

**[IPC-175]** (Legacy) `getFrequencyBasedHistoricalAverageCacheKeys()` always
returns an absent list, and `entriesInCache(cacheName)` always returns −1 for
any name. Neither is implemented. A reimplementation MAY omit both.
*Source: `ipc/servers/CacheQueryServer.java` `getFrequencyBasedHistoricalAverageCacheKeys()`, `entriesInCache()`.*

### 3.7 HoldingTime service

A holding time is an instruction to keep a vehicle at a control stop until a
given instant so that headways even out (see
`07-arrivals-departures-headways-holding.md`).

**[IPC-190]** (Extended) `HoldingTime.getHoldTime(stopId, vehicleId, tripId)`
MUST, when `tripId` is absent, substitute the `tripId` of the vehicle's current
snapshot (absent if the vehicle is unknown or unassigned). If `stopId`,
`vehicleId` or the resulting `tripId` is absent the result is absent. Otherwise
the result is the entry of the holding time cache for (stop, vehicle, trip) as
an `IpcHoldingTime` (IPC-286), or absent when there is no entry.
`HoldingTime.getHoldTime(stopId, vehicleId)` is the same call with `tripId`
absent.
*Source: `ipc/servers/HoldingTimeServer.java` `getHoldTime(String,String,String)`, `getHoldTime(String,String)`.*

**Quirk** — in the Java system an absent `vehicleId` gives an absent result
only when `tripId` is present (the vehicle is then never looked up). When the
vehicle has to be looked up to find the trip — `getHoldTime(stopId, absent)`
and `getHoldTime(stopId, absent, absent)` — the look-up of an absent
identifier fails with an internal error (IPC-051 Quirk). A reimplementation
SHOULD return absent in all three cases, as the requirement says.

**Quirk (Java defect; do not copy)** — once Core has used one of its history
caches, every call of this operation that reaches the cache, and
`getHoldingTimeCacheKeys()`, fails with a transport error (`Gave up after second
attempt`, IPC-309), because the holding time cache cannot be created then (Quirk
under ARRDEP-154 in `07-arrivals-departures-headways-holding.md`; observed).

**Security note** — a reimplementation MUST keep its caches independent of one
another. Reading one, or failing to create one, MUST NOT affect another cache or
the processing of AVL reports.

### 3.8 PredictionAnalysis service

A *stop-path prediction* is one algorithm's predicted travel time (or dwell
time) for one stop path of one trip, recorded when the prediction was made so
that algorithms can be compared afterwards (see `08-prediction-generation.md`,
"3.8 Persisting and logging predictions" and "3.14 Kalman error, dwell models
and the stop-path prediction cache").

**[IPC-200]** (Extended)
`PredictionAnalysis.getRecordedTravelTimePredictions(tripId, stopPathIndex,
startdate, enddate, algorithm)` MUST query the stored stop-path predictions in
the database and return, as `IpcPredictionForStopPath` (IPC-289), every row
that satisfies all of the conditions whose parameter is present: `tripId`
equal; `stopPathIndex` equal; creation time strictly later than `startdate`;
creation time strictly earlier than `enddate`; `algorithm` equal (an empty
string counts as absent). With every parameter absent it returns the whole
table. There is no ordering and no limit, and rows for dwell time are not
excluded despite the operation's name.
*Source: `ipc/servers/PredictionAnalysisServer.java` `getRecordedTravelTimePredictions()`; `db/structs/PredictionForStopPath.java` `getPredictionForStopPathFromDB()`.*

**Quirk** — the Java method never closes the database session it opens. A
reimplementation MUST release the connection, and SHOULD add an explicit order
(creation time ascending) and an upper bound on rows.

**[IPC-201]** (Extended)
`PredictionAnalysis.getCachedTravelTimePredictions(tripId, stopPathIndex,
startdate, enddate, algorithm)` MUST return the stop-path predictions held in
the in-memory stop-path prediction cache under the travel-time key (`tripId`,
`stopPathIndex`), keeping only those whose algorithm equals `algorithm` when
`algorithm` is present and not empty. `startdate` and `enddate` are ignored.
The result is empty, not absent, when the cache has no entry.
*Source: `ipc/servers/PredictionAnalysisServer.java` `getCachedTravelTimePredictions()`.*

**Quirk (Java defect; do not copy)** — in a running Core every call fails with a
transport error, because this cache cannot be created (Quirk under PRED-185 in
`08-prediction-generation.md`; observed).

### 3.9 ServerStatus service

**[IPC-210]** (Extended) `ServerStatus.get()` MUST run every monitor of the
agency (IPC-212) — including sending any notification a monitor decides to
send — and then return an `IpcServerStatus` holding one result per monitor, in
monitor order, each with the monitor's type name, its current message and its
statistics map (IPC-290).
*Source: `ipc/servers/ServerStatusServer.java` `get()`; `monitoring/AgencyMonitor.java` `getMonitorResults()`.*

**[IPC-211]** (Extended) `ServerStatus.monitor()` MUST run every monitor of the
agency, including notifications, and return the concatenation, in monitor
order, of a space followed by the message of each monitor that reported a
problem; or absent when no monitor reported a problem. For example two
triggered monitors with messages `A` and `B` give ` A B`.
*Source: `ipc/servers/ServerStatusServer.java` `monitor()`; `monitoring/AgencyMonitor.java` `checkAll()`.*

**[IPC-212]** (Extended) The monitors, in order, are: AVL feed, predictability,
database queue, active blocks; followed, only when the process-level property
`transitclock.enableSystemMonitoring` equals `true` (case-insensitive), by
system memory, system CPU, system disk space and database. One set of monitor
objects exists per agency for the life of the process, so a monitor remembers
whether it has already sent a notification. What each monitor checks, its type
name and its message format are specified in `14-operations-and-tooling.md`.
*Source: `monitoring/AgencyMonitor.java` constructor, `getInstance()`.*

**[IPC-213]** (Extended) `ServerStatus.getCurrentServerTime()` MUST return
system time as an instant. Clients use it to detect clock differences and, in
playback, to learn the simulated time.
*Source: `ipc/servers/ServerStatusServer.java` `getCurrentServerTime()`.*

### 3.10 Data-transfer objects

In the field tables, **Type** uses `string`, `bool`, `int` (32-bit), `long`
(64-bit), `float` (32-bit), `double` (64-bit) and `instant` (a point in time;
Java `Date`). **Null** says whether the field can be absent. "NaN" means the
Java value is a floating-point not-a-number used as "no value".

**[IPC-220]** (Core) A DTO MUST be immutable once returned and MUST carry only
the fields listed for it in this section. Where a field is marked as able to be
absent or NaN, a reimplementation MUST preserve the distinction between "absent"
and a zero or empty value, because the REST layer omits absent fields and
prints zero ones (see `11-rest-api.md`).
*Source: `ipc/data/package-info.java`; field declarations throughout `ipc/data/`.*

#### IpcAvl — a vehicle report

**[IPC-221]** (Core) `IpcAvl` has the fields below. When built from a vehicle
report, each field is copied from the report with the stated conversion.
*Source: `ipc/data/IpcAvl.java`.*

| Field | Type | Null | Meaning and derivation |
|---|---|---|---|
| `vehicleId` | string | no | Vehicle identifier |
| `time` | long | no | Epoch ms of the GPS fix |
| `latitude`, `longitude` | float | no | Position; the report's 64-bit values narrowed to 32 bits |
| `speed` | float | NaN | Metres per second; NaN when the report has no speed |
| `heading` | float | NaN | Degrees clockwise from north; NaN when the report has no heading, or has a speed below the minimum for a heading to be trusted (see `05-avl-ingestion.md`) |
| `source` | string | yes | Name of the feed that supplied the report |
| `assignmentId` | string | yes | Block, route or trip identifier from the feed |
| `assignmentType` | enum | yes | One of `UNSET`, `BLOCK_ID`, `BLOCK_FOR_SCHED_BASED_PREDS`, `ROUTE_ID`, `TRIP_ID`, `TRIP_SHORT_NAME`, `PREVIOUS` |
| `driverId` | string | yes | Driver identifier |
| `licensePlate` | string | yes | Licence plate |
| `passengerCount` | int | no | Passengers on board; −1 when unknown |

#### The vehicle snapshot: IpcVehicle, IpcVehicleGtfsRealtime, IpcVehicleComplete

A vehicle snapshot is built from the vehicle's state at the moment Core
finishes processing one of its reports. "The match" below is the vehicle's
current match (see `06-matching.md`); "the adjusted match" is the result of
`getMatchBeforeStopIfAtStop()` there (MATCH-150, MATCH-151): the match moved
back to the end of the previous stop path when the vehicle is at the stop at
the beginning of its stop path, which means its at-stop record names the same
trip and the previous stop path (the vehicle is less than
`transitclock.core.afterStopDistance` past that stop). A vehicle standing at
a stop, or just leaving it, is then described by that stop rather than the
one after it.

**[IPC-222]** (Core) `IpcVehicle` has these fields.
*Source: `ipc/data/IpcVehicle.java` constructor `IpcVehicle(VehicleState)`.*

| Field | Type | Null | Derivation |
|---|---|---|---|
| `id` | string | no | `avl.vehicleId` |
| `avl` | `IpcAvl` | no | The vehicle's last report (IPC-221) |
| `heading` | float | NaN | The heading of the path segment the vehicle is matched to; if the vehicle is not matched or is at a layover, the most recent trustworthy GPS heading; failing that, the heading of the first segment after the layover; else NaN (see `06-matching.md`) |
| `blockAssignmentMethod` | enum | yes | How the vehicle got or lost its block: `AVL_FEED_BLOCK_ASSIGNMENT`, `AVL_FEED_ROUTE_ASSIGNMENT`, `BLOCK_FEED`, `AUTO_ASSIGNER`, `ASSIGNMENT_TERMINATED`, `ASSIGNMENT_GRABBED`, `COULD_NOT_MATCH` |
| `predictable` | bool | no | The vehicle is matched to a trip |
| `schedBasedPred` | bool | no | The last report was generated by Core for schedule-based predictions |
| `realTimeSchedAdh` | duration in ms (int) | yes | Vehicle schedule adherence = scheduled time − actual time, in milliseconds: positive = early (ahead of schedule), negative = late (see `06-matching.md`). The sign is the opposite of `IpcPrediction.delay` (IPC-230). Absent when not predictable, and for a predictable vehicle with no further scheduled stop (MATCH-260). On a block without a schedule it is not computed, so it is whatever was stored before, none for a fresh state (MATCH-261) |
| `isDelayed` | bool | no | Core has flagged the vehicle as stuck (see `06-matching.md`) |
| `routeId`, `routeShortName`, `routeName` | string | yes | From the vehicle's current trip; absent when there is none |
| `blockId`, `tripId`, `tripPatternId`, `directionId`, `headsign` | string | yes | From the current block and trip; absent when there is no trip |
| `isLayover` | bool | no | The adjusted match is at a layover; false when there is no trip |
| `layoverDepartureTime` | long | no | IPC-223; 0 when not at a layover |
| `nextStopId`, `nextStopName` | string | yes | The stop at the end of the adjusted match's stop path — the stop the vehicle is at when it is at a stop, otherwise the next stop |
| `vehicleType` | string | yes | The GTFS `route_type` of the matched route, as text |
| `freqStartTime` | long | no | For frequency-based service, the epoch ms at which the vehicle started its current trip (see `08-prediction-generation.md`); 0 otherwise |
| `isAtStop` | bool | no | The vehicle is at a stop (IPC-226 `atStop`) |
| `holdingTime` | `IpcHoldingTime` | yes | The vehicle's current holding time (IPC-286) with its `currentTime` set to system time; absent when there is none |
| `predictedLatitude`, `predictedLongitude` | double | no | The location of the match on the route path; 0.0, 0.0 when the vehicle has no match |

Convenience accessors `speed`, `latitude`, `longitude`, `licensePlate` and
`gpsTime` read the corresponding `avl` field.

**[IPC-223]** (Core) When a snapshot is built for a vehicle at a layover,
`layoverDepartureTime` MUST be the `predictionTime` of the vehicle's own
prediction for the layover stop, found by running the route/stop procedure
(IPC-021) for the vehicle's route short name and that stop with a limit of 5
predictions per group and taking the first prediction, in result order, whose
`vehicleId` is the vehicle's. If there is none it is 0. The scheduled departure
is deliberately not used: a late vehicle or a driver break makes the predicted
departure later than the schedule.
*Source: `ipc/data/IpcVehicle.java` constructor; `core/dataCache/PredictionDataCache.java` `getPredictionForVehicle()`.*

**Quirk** — because of the limit of 5, a vehicle that is sixth or later in the
queue to leave a terminal gets `layoverDepartureTime` = 0 even though it has a
prediction.

**[IPC-224]** (Core) For a vehicle with no current trip the snapshot MUST have
`blockId`, `tripId`, `tripPatternId`, `directionId`, `headsign`, `nextStopId`,
`nextStopName`, `vehicleType`, `routeId`, `routeShortName` and `routeName`
absent; `isLayover` = false; `layoverDepartureTime` = 0; `freqStartTime` = 0;
`atStop` = false; `atOrNextStopId` and `atOrNextGtfsStopSeq` absent;
`tripStartEpochTime` = 0; `isTripUnscheduled` = false; `isCanceled` = false;
`originStopId`, `destinationId` and the three distances absent; and `headway`
= 0.0.
*Source: `ipc/data/IpcVehicle.java`, `ipc/data/IpcVehicleGtfsRealtime.java`, `ipc/data/IpcVehicleComplete.java` constructors, `else` branches.*

**[IPC-226]** (Core) `IpcVehicleGtfsRealtime` adds these fields to `IpcVehicle`.
They are what the GTFS-realtime VehiclePositions feed needs (see
`12-realtime-feeds-and-commands.md`).
*Source: `ipc/data/IpcVehicleGtfsRealtime.java` constructor.*

| Field | Type | Null | Derivation (vehicle with a match) |
|---|---|---|---|
| `atStop` | bool | no | The adjusted match records a stop the vehicle is at |
| `atOrNextStopId` | string | yes | The stop identifier of the stop path of the at-stop record when `atStop`, otherwise of the adjusted match's stop path |
| `atOrNextGtfsStopSeq` | int | yes | The GTFS `stop_sequence` of that same stop path |
| `tripStartEpochTime` | long | no | The trip's scheduled start time of day converted to epoch ms by UTIL-067 (`03-utilities.md`) with Core system time (at creation) as the reference: placed on that calendar day and moved by 24 h only when more than 20 h away, so not always the nearest occurrence |
| `isCanceled` | bool | no | The vehicle's `canceled` flag (IPC-153) |
| `isTripUnscheduled` | bool | no | The trip has no schedule and is not an exact-times frequency trip |

**[IPC-227]** (Core) `IpcVehicleComplete` adds these fields to
`IpcVehicleGtfsRealtime`.
*Source: `ipc/data/IpcVehicleComplete.java` constructor.*

| Field | Type | Null | Derivation (vehicle with a trip) |
|---|---|---|---|
| `originStopId` | string | yes | First stop of the trip's trip pattern |
| `destinationId` | string | yes | Last stop of the trip's trip pattern |
| `distanceToNextStop` | double | yes | Metres from the adjusted match to the end of its stop path |
| `distanceOfNextStopFromTripStart` | double | yes | Sum of the lengths of the trip's stop paths from index 0 up to and including the adjusted match's stop path index |
| `distanceAlongTrip` | double | yes | `distanceOfNextStopFromTripStart` − `distanceToNextStop` |
| `headway` | double | no | The vehicle's last computed headway in ms (see `07-arrivals-departures-headways-holding.md`); −1 when it has a trip but no headway |

**Quirk** — `headway` is 0.0 for a vehicle with no trip (IPC-224) and −1 for a
vehicle with a trip but no headway. Consumers that test "headway > 0" are
unaffected; a reimplementation SHOULD use −1 in both cases or make the field
optional.

**[IPC-228]** (Core) The vehicle store holds one `IpcVehicleComplete` per
vehicle, and operations that return the `IpcVehicle` or `IpcVehicleGtfsRealtime`
view return that same object. A reimplementation MAY use one type with three
projections; it MUST NOT compute the views separately at different times.
*Source: `ipc/servers/VehiclesServer.java` `getSerializableCollection()`, `getGtfsRealtimeSerializableCollection()`.*

**Quirk** — `IpcVehicle` computes `isAtStop` from the unadjusted match and
`IpcVehicleGtfsRealtime` computes `atStop` from the adjusted match; the
subclass value is the one every caller sees. Each of the three vehicle classes
has a serialization proxy. The proxies' hand-written `writeObject` and
`readObject` methods are declared `protected`, so Java ignores them and writes
the proxy's fields by default field serialization; their mismatched read and
write sequences therefore never run. The substitution itself does run:
`IpcVehicle` and `IpcVehicleComplete` declare a private `writeReplace`, and
each proxy a private `readResolve`, which Java honours, so an
`IpcVehicleComplete` crosses the boundary as its proxy and is rebuilt from the
proxy's fields. The proxy of `IpcVehicleGtfsRealtime` passes
`predictedLongitude` and `predictedLatitude` to the constructor in swapped
order, but that code is unreachable: `IpcVehicleGtfsRealtime` declares no
`writeReplace` of its own, and the system never creates an object of exactly
that class (the store holds only `IpcVehicleComplete`). None of this is to be
reproduced.

#### IpcPrediction and IpcPredictionsForRouteStopDest

**[IPC-230]** (Core) `IpcPrediction` is one predicted arrival or departure of
one vehicle at one stop. It has the fields below; they are set by the
prediction generator (see `08-prediction-generation.md`) and are listed here
because they are the contract with the REST layer and the feeds.
*Source: `ipc/data/IpcPrediction.java` public constructor.*

| Field | Type | Null | Meaning and derivation |
|---|---|---|---|
| `vehicleId` | string | no | From the report that produced the prediction |
| `routeId` | string | no | The trip's route |
| `stopId` | string | no | Stop the prediction is for |
| `gtfsStopSeq` | int | no | GTFS `stop_sequence` of that stop in the trip |
| `tripId` | string | no | The trip's identifier |
| `tripPatternId` | string | no | The trip's trip pattern |
| `blockId` | string | yes | The trip's block |
| `isTripUnscheduled` | bool | no | The trip has no schedule and is not an exact-times frequency trip |
| `predictionTime` | long | no | Epoch ms shown to riders |
| `atEndOfTrip` | bool | no | The stop is the last stop of the trip |
| `schedBasedPred` | bool | no | The report came from a schedule-based vehicle |
| `avlTime` | long | no | Epoch ms of the report's GPS fix |
| `creationTime` | long | no | Epoch ms at which Core processed the report |
| `tripStartEpochTime` | long | no | The trip's scheduled start time of day converted to epoch ms by UTIL-067 (`03-utilities.md`) with Core system time (at creation) as the reference: placed on that calendar day and moved by 24 h only when more than 20 h away, so not always the nearest occurrence |
| `affectedByWaitStop` | bool | no | The prediction passes through a stop where the vehicle waits for its scheduled departure, so it is less certain |
| `driverId` | string | yes | From the report |
| `passengerCount` | int (16-bit) | no | From the report; −1 = unknown. `isPassengerCountValid` is `passengerCount ≥ 0` |
| `passengerFullness` | float | NaN | From the report; NaN = unknown |
| `isDelayed` | bool | no | The vehicle was flagged as stuck when predicted |
| `lateAndSubsequentTripSoMarkAsUncertain` | bool | no | The vehicle is late and the prediction is for a later trip of its block |
| `isArrival` | bool | no | True for an arrival prediction, false for a departure |
| `delay` | int | yes | The vehicle's delay when predicted = (time of the report − scheduled time) in whole seconds, the millisecond difference divided by 1000 and truncated toward zero: positive = late (behind schedule), negative = early, as in GTFS-realtime. The sign is the opposite of `realTimeSchedAdh` (IPC-222). How the scheduled time is chosen, and when the value is absent, is specified in `08-prediction-generation.md`, "3.7 Values computed into each prediction" |
| `freqStartTime` | long | no | Epoch ms at which the vehicle started its current run of a frequency-based trip without exact times; −1 for every other prediction (a scheduled trip, or a frequency-based trip whose start has not been recorded). Note that the vehicle snapshot uses 0, not −1, for "none" (IPC-222) |
| `tripCounter` | int | no | Which run of a frequency-based trip this is |
| `isCanceled` | bool | no | The vehicle's `canceled` flag when predicted (IPC-153) |

**[IPC-231]** (Core) Two more values belong to a prediction inside Core only
and MUST NOT be part of the DTO seen by clients: `actualPredictionTime` (epoch
ms including wait-stop time, used by the generator; clients read 0) and a
reference to the trip (used to find the prediction's group and its
`routeShortName`; clients read absent).
*Source: `ipc/data/IpcPrediction.java` `SerializationProxy`, `readResolve()`.*

**[IPC-232]** (Core) `IpcPredictionsForRouteStopDest` (a prediction group) has
these fields.
*Source: `ipc/data/IpcPredictionsForRouteStopDest.java`.*

| Field | Type | Null | Meaning |
|---|---|---|---|
| `routeId` | string | yes | GTFS `route_id` |
| `routeShortName` | string | yes | Route short name |
| `routeName` | string | yes | Route display name |
| `routeOrder` | int | no | Route order; −1 when the group was created without a trip |
| `stopId` | string | no | Stop identifier |
| `stopName` | string | yes | Stop name; absent when the stop is unknown |
| `stopCode` | int | yes | Stop code |
| `headsign` | string | yes | Destination; absent in a placeholder (IPC-026) |
| `directionId` | string | yes | GTFS direction |
| `distanceToStop` | double | NaN | Metres from the caller's location; NaN unless the group was returned by the location operation (IPC-030) |
| `predictionsForRouteStop` | list of `IpcPrediction` | no | Ordered by `predictionTime` ascending; may be empty |

**[IPC-233]** (Core) When the generator stores a prediction it MUST place it
in the group, among those stored under (the trip's route short name, the stop),
whose `headsign` is absent or equals the trip's headsign — the first such group
in creation order — creating a new group at the end when there is none. A new
group takes `routeId`, `routeShortName`, `routeName`, `routeOrder`, `headsign`
and `directionId` from the trip and `stopName`, `stopCode` from the stop.
Replacing a vehicle's predictions in a group removes that vehicle's existing
predictions and every expired prediction, then inserts each new prediction
before the first existing prediction with a later `predictionTime` (after all
predictions with an equal or earlier time).
*Source: `core/dataCache/PredictionDataCache.java` `getPredictionsForRouteStopDestination()`; `ipc/data/IpcPredictionsForRouteStopDest.java` constructor `(Trip,String,double)`, `updatePredictionsForVehicle()`.*

#### IpcRouteSummary and IpcRoute

**[IPC-240]** (Core) `IpcRouteSummary` has these fields, copied from the route
(see `01-domain-model-and-schema.md`, "3.6 Route").
*Source: `ipc/data/IpcRouteSummary.java`.*

| Field | Type | Null | Meaning |
|---|---|---|---|
| `id` | string | no | GTFS `route_id` |
| `name` | string | no | Display name, combining short and long name |
| `shortName` | string | no | `route_short_name`, or `name` when the route has none |
| `longName` | string | no | `route_long_name`, or `name` when the route has none |
| `extent` | Extent | no | Bounding box of the route: `minLat`, `maxLat`, `minLon`, `maxLon` (double) |
| `type` | string | yes | GTFS `route_type` |
| `color`, `textColor` | string | yes | GTFS `route_color`, `route_text_color` |

**[IPC-241]** (Core) `IpcRoute` is an `IpcRouteSummary` plus `stops` (an
`IpcDirectionsForRoute`, IPC-245), `shapes` (a collection of `IpcShape`,
IPC-247 to IPC-249) and `locationOfNextPredictedVehicle` (a latitude/longitude
pair, may be absent; IPC-242). It is built from a route and three optional
selectors: `directionId`, `stopId`, `tripPatternId`.
*Source: `ipc/data/IpcRoute.java` constructor.*

**[IPC-242]** (Extended) `locationOfNextPredictedVehicle` MUST be absent when
`stopId` is absent. Otherwise the route/stop procedure (IPC-021) is run for the
route's short name, `directionId` as direction filter, `stopId`, and no limit;
if the first group returned has at least one prediction, the result is the
reported position (`avl.latitude`, `avl.longitude`) of the vehicle of that
group's first prediction; otherwise it is absent.
*Source: `ipc/data/IpcRoute.java` `getLocationOfNextPredictedVehicle()`.*

**Quirk** — only the first group is examined, so with two destinations at the
stop the result is the next vehicle for the first-created destination, not the
next vehicle overall. An invalid `stopId` makes the whole `getRoute` call fail
with invalid argument (IPC-022), and a vehicle missing from the vehicle store
causes an internal error.

**[IPC-243]** (Core) `IpcDirectionsForRoute` is a list of `IpcDirection`, one
per direction identifier of the route in first-seen order over the route's
trip patterns. `IpcDirection` has `directionId` (string, may be absent),
`directionTitle` (string) and `stops` (ordered collection of `IpcStop`).
`directionTitle` MUST be the literal `To ` followed by the headsign of the
direction's longest trip pattern (the one with the most stop paths; the first
on a tie); when that trip pattern has no headsign the Java result is the text
`To null`, which a reimplementation SHOULD replace by an empty title. The stops MUST be the route's ordered stop list for the direction
(see `01-domain-model-and-schema.md`, "3.6 Route", ordered stops by direction,
and `03-utilities.md`, section 3.8, for the merge algorithm). `IpcStop` has:

| Field | Type | Null | Meaning |
|---|---|---|---|
| `id` | string | no | GTFS `stop_id` |
| `name` | string | no | Stop name |
| `code` | int | yes | Stop code |
| `loc` | latitude/longitude (double) | no | Stop location |
| `isUiStop` | bool | no | IPC-245; always true from `Config.getStops` |
| `directionId` | string | yes | The direction the stop is listed under |
| `stopPathLength` | double | yes | IPC-246; always absent from `Config.getStops` |

*Source: `ipc/data/IpcDirectionsForRoute.java`, `ipc/data/IpcDirection.java`, `ipc/data/IpcStop.java`.*

**[IPC-244]** (Core) The *UI trip patterns* for (`directionId`, `stopId`,
`tripPatternId`) MUST be:

1. if `tripPatternId` is present: the route's trip pattern with that
   identifier, or none if it has no such trip pattern;
2. else if `directionId` is absent and `stopId` is present: the first, in
   direction order, of the longest trip patterns of each direction that serves
   `stopId`; none if no longest trip pattern serves it;
3. else if `directionId` is present: the longest trip pattern of that
   direction;
4. else: the longest trip pattern of every direction, in direction order.

*Source: `ipc/data/IpcRoute.java` `getUiTripPatterns()`.*

**Quirk** — in case 3 an unknown `directionId` puts an absent trip pattern in
the list and the call then fails with an internal error. In case 2 a stop
served only by a shorter trip pattern gives no UI trip pattern at all, so no
stop is a UI stop. A reimplementation SHOULD treat an unknown direction as "no
UI trip patterns".

**[IPC-245]** (Core) `IpcRoute.stops` MUST list the same directions, titles
and stops as IPC-243, with `isUiStop` set as follows. When `stopId` is absent
every stop is a UI stop. When `stopId` is present a stop is a UI stop if, for
at least one UI trip pattern, the stop is `stopId` itself or occurs in that
trip pattern at or after the first occurrence of `stopId`. The stop equal to
`stopId` is therefore a UI stop in every direction that lists it, as long as
there is at least one UI trip pattern.
*Source: `ipc/data/IpcRoute.java` `createStops()`; `db/structs/TripPattern.java` `isStopAtOrAfterStop()`.*

**Quirk** — the test does not look at the direction being listed. A stop that
lies after `stopId` in the UI trip pattern is flagged as a UI stop in the
listing of the *opposite* direction too, when both directions share the stop
identifier (AT-IPC-046). Also, the directions of `IpcRoute.stops` are produced
by iterating a hash map keyed by direction identifier, so their order is
unspecified, whereas `Config.getStops` uses first-seen order; for the usual
identifiers `0` and `1` both give `0` then `1`. A reimplementation SHOULD use
first-seen order for both and MAY restrict the flag to the UI trip pattern's
own direction.

**[IPC-246]** (Core) In `IpcRoute.stops`, `stopPathLength` MUST be the length
in metres of the stop path that leads to the stop in the UI trip pattern whose
`directionId` equals the direction being listed, or absent when there is no
such UI trip pattern or that trip pattern does not include the stop. When
`stopId` is present, the UI trip patterns are examined in order only up to and
including the first one that makes the stop a UI stop, and the last examined
trip pattern of the matching direction is used. "The stop path that leads to
the stop" is found by stop identifier: when the trip pattern visits the stop
more than once (a loop), it is the **last** stop path of the trip pattern that
ends at that stop.
*Source: `ipc/data/IpcRoute.java` `createStops()`; `db/structs/TripPattern.java` `getStopPath(String)`, `onLoad()` (the by-stop map is filled in stop path order, later entries replacing earlier ones).*

**Quirk** — comparing directions fails with an internal error when exactly one
of the UI trip pattern's `directionId` and the listed direction is absent.

**[IPC-247]** (Core) `IpcRoute.shapes` MUST begin with one UI shape per UI
trip pattern, in UI trip pattern order, each with `isUiShape = true`. Its
locations are built by appending (IPC-249) the locations of the trip pattern's
stop paths in order: all of them when `stopId` is absent; otherwise only the
stop paths *after* the first stop path whose stop is `stopId`, leaving out any
later stop path whose stop is again `stopId` (the path that leads up to the
rider's stop is not part of the ride). When `stopId` is present
but not in the trip pattern, or is its last stop, the UI shape is still present
and has no locations. Every stop path placed in a UI shape is remembered by its
stop path identifier.
*Source: `ipc/data/IpcRoute.java` `createShapes()`.*

**[IPC-248]** (Core) After the UI shapes, `IpcRoute.shapes` MUST contain the
non-UI shapes: for each trip pattern of the route, in the order Core holds
them, walk its stop paths in order; each maximal run of consecutive stop paths
that were not remembered in IPC-247 becomes one shape with `isUiShape = false`,
whose locations are those stop paths appended in order (IPC-249). A stop path
shared by several trip patterns and not remembered is therefore drawn once per
trip pattern.
*Source: `ipc/data/IpcRoute.java` `createShapes()`.*

**[IPC-249]** (Core) `IpcShape` has `tripPatternId` (string), `headsign`
(string, may be absent), `directionId` (string, may be absent), `length`
(double, the length in metres of the **whole** trip pattern, not of this
shape), `isUiShape` (bool) and `locations` (ordered list of latitude/longitude).
Appending a stop path's locations `p[0..n]` to a shape MUST:

1. if the shape has no locations yet, add `p[0]`;
2. if the shape now has at least two locations: let `q` be the shape's
   second-to-last location; if the distance from `p[0]` to the line segment
   from `q` to `p[1]` is less than 3.0 m, remove the shape's last location
   (the junction between the two stop paths lies on a straight line and is
   redundant);
3. add `p[1]` … `p[n]`.

A stop path's first location is the previous stop path's last, which is why
`p[0]` is added only once.
*Source: `ipc/data/IpcShape.java` `add()`, `MAX_VERTEX_DISTANCE`.*

#### IpcBlock, IpcTrip, IpcTripPattern, IpcStopPath

**[IPC-260]** (Core) `IpcBlock` has `configRev` (int), `id` (string),
`serviceId` (string), `startTime` and `endTime` (int, seconds after midnight of
the service day), `trips` (list of `IpcTrip` in block order) and
`routeSummaries` (list of `IpcRouteSummary`, one per route identifier in the
block's route set, in unspecified order). Building an `IpcBlock` builds every
trip of the block, so it is large.
*Source: `ipc/data/IpcBlock.java`.*

**[IPC-261]** (Core) `IpcTrip` has these fields, copied from the trip (see
`01-domain-model-and-schema.md`, "3.10 Trip and ScheduleTime").
*Source: `ipc/data/IpcTrip.java`.*

| Field | Type | Null | Meaning |
|---|---|---|---|
| `configRev` | int | no | Configuration revision |
| `id` | string | no | GTFS `trip_id` |
| `shortName` | string | yes | GTFS `trip_short_name` |
| `startTime`, `endTime` | int | yes | Seconds after midnight of the service day |
| `directionId` | string | yes | GTFS direction |
| `routeId`, `routeShortName`, `routeName` | string | no | The trip's route |
| `tripPattern` | `IpcTripPattern` | no | IPC-263 |
| `serviceId` | string | no | GTFS `service_id` |
| `headsign` | string | yes | Trip headsign |
| `blockId` | string | no | Block identifier |
| `shapeId` | string | yes | GTFS `shape_id` |
| `noSchedule` | bool | no | Frequency-based trip without exact times |
| `scheduleTimes` | list of `IpcSchedTimes` | no | One per stop path of the trip, in order (IPC-262) |
| `travelTimes` | travel times for the trip | yes | The trip's expected travel and dwell times (see `01-domain-model-and-schema.md`, "3.13 Travel times") |

**[IPC-262]** (Core) `IpcSchedTimes` has `arrivalTime` and `departureTime`
(int, seconds after midnight, each may be absent), `stopId` and `stopName`. The
*i*-th element is built from the trip's *i*-th schedule time and the *i*-th
stop of the trip's trip pattern.
*Source: `ipc/data/IpcSchedTimes.java`; `ipc/data/IpcTrip.java` constructor.*

**Quirk (Java defect; do not copy)** — for a trip with an untimed stop, Java
fails with an internal error when it builds the trip, its block, its active
block or its timetable, so `getTrip`, `getSchedules` and the active-block calls
with vehicles fail, and the REST endpoints built on them answer 400 (observed;
cause under MATCH-260 in `06-matching.md`). `getActiveBlocksWithoutVehicles`
leaves the block out (IPC-076). A reimplementation MUST return the
`IpcSchedTimes` entry with both times absent. In a timetable the entry's
`timeOfDay` is absent, and IPC-273 then removes the stop when no trip of the
schedule has a time for it.

**[IPC-263]** (Core) `IpcTripPattern` has `configRev` (int), `id`, `headsign`
(may be absent), `directionId` (may be absent), `routeId`, `routeShortName`,
`extent` (bounding box), `shapeId` (may be absent) and `stopPaths` (list of
`IpcStopPath` in order).
*Source: `ipc/data/IpcTripPattern.java`.*

**[IPC-264]** (Core) `IpcStopPath` has `configRev` (int), `stopPathId`,
`stopId`, `stopName`, `gtfsStopSeq` (int), `layoverStop`, `waitStop`,
`scheduleAdherenceStop` (bool), `breakTime` (int seconds, never absent: for a layover stop the stored break
time, or `transitclock.core.defaultBreakTimeSec` when none is stored; 0 for
every other stop),
`locations` (ordered list of latitude/longitude from the previous stop to this
one) and `pathLength` (double, metres). See `01-domain-model-and-schema.md`,
"3.8 StopPath", for the meaning of each.
*Source: `ipc/data/IpcStopPath.java`.*

#### Schedule tables: IpcSchedule, IpcSchedTrip, IpcSchedTime

A schedule table is a timetable for one route, one direction and one service:
rows are stops, columns are trips.

**[IPC-270]** (Extended) The schedules for a route MUST be built from the
blocks that serve it as follows. Walk the blocks, and each block's trips in
order; ignore trips of other routes (interlining). Each remaining trip belongs
to the schedule keyed by (the block's `serviceId`, the trip's `directionId`);
the schedule is created when its first trip is met and each trip is added to it
once. A schedule has `routeId`, `routeName` (the route's display name),
`directionId`, `directionName` (the headsign of the first trip met for the
schedule), `serviceId`, `serviceName` (equal to `serviceId`) and
`ipcSchedTrips` (list of `IpcSchedTrip`).
*Source: `ipc/data/IpcSchedule.java` `createSchedules()`.*

**[IPC-271]** (Extended) The trips of a schedule MUST be sorted by comparing
two trips at a common stop: take the first stop of trip 1, in stop order, that
has a schedule time (departure time if present, else arrival time) and for
which trip 2 has a stop with the same identifier and a schedule time; compare
those two times, earlier first. If the first such stop of trip 1 with a time
has no counterpart in trip 2, continue with trip 1's next stop. If no common
timed stop exists the trips compare equal.
*Source: `ipc/data/IpcSchedule.java` `sortTrips()`.*

**Quirk** — because trips without a common timed stop compare equal, this is not a
consistent ordering when a direction has trips that serve different parts of the
route. The order of the trips is then not defined, and a test MUST NOT assert it.

**[IPC-272]** (Extended) An `IpcSchedTrip` has `blockId`, `tripId`,
`tripShortName` (may be absent), `tripHeadsign` (may be absent) and
`schedTimes`, a list of `IpcSchedTime` (`stopId`, `stopName`, `timeOfDay` as
int seconds after midnight, may be absent). `schedTimes` MUST have one entry
per stop of the route's ordered stop list for the trip's direction (IPC-243),
in that order, built by walking the trip's stops and a cursor into the ordered
list: for each stop of the trip, search the ordered list from the cursor
onward for that stop identifier; when found, emit an entry with absent
`timeOfDay` for every ordered stop between the cursor and the found position,
then an entry for the found stop with the trip's schedule time there (departure
time if present, else arrival time), and move the cursor past it; when not
found, emit nothing for that stop of the trip. After the trip's last stop, emit
an entry with absent `timeOfDay` for every remaining ordered stop.
*Source: `ipc/data/IpcSchedTrip.java` constructor.*

**Quirk** — a trip stop that cannot be found at or after the cursor (possible
on routes that loop) is silently dropped from the table.

**[IPC-273]** (Extended) After all trips of a schedule are built, every stop
position at which no trip of the schedule has a `timeOfDay` MUST be removed
from every trip of that schedule, so the table has no empty rows. All trips of
one schedule therefore have `schedTimes` of equal length and stop order.
*Source: `ipc/data/IpcSchedule.java` `processTrips()`.*

**[IPC-274]** (Extended) The list of schedules MUST be sorted with a stable
sort by this comparison of schedules `a` and `b`: if their `serviceId` are
equal, by `directionId` as strings ascending; otherwise the schedule with more
trips first; otherwise, if `b.serviceId` in lower case contains `sun`, `a`
first; otherwise equal. The intent is weekday, then Saturday, then Sunday.
*Source: `ipc/data/IpcSchedule.java` `sortSchedules()`.*

**Quirk** — the comparison is not a consistent ordering (the `sun` rule is
one-sided), the order before sorting is that of a hash map, and an absent
`directionId` causes an internal error. The relative order of two schedules of
different services with the same number of trips is therefore not defined. A
reimplementation SHOULD sort by: trip count descending; then service
identifiers containing `sun` last; then `serviceId`; then `directionId` with
absent first.

#### Other DTOs

**[IPC-280]** (Extended) `IpcActiveBlock` has `block` (`IpcBlock`),
`activeTripIndex` (int; −1 when no trip is active, IPC-072) and `vehicles`
(collection of `IpcVehicle`). The trip used for sorting (IPC-074) is not part
of the DTO.
*Source: `ipc/data/IpcActiveBlock.java`.*

**[IPC-281]** (Extended) `IpcCalendar` has `serviceId` (string), seven bools
`monday` … `sunday`, and `startDate` and `endDate` as strings formatted
`MM-dd-yyyy` (for example `06-20-2016`) in the Core process's default time
zone.
*Source: `ipc/data/IpcCalendar.java`; `db/structs/Calendar.java` `getStartDateStr()`, `getEndDateStr()`.*

**[IPC-284]** (Extended) `IpcVehicleConfig` has `id` (string) and, all able to
be absent, `type` (int), `description` (string), `capacity` (int),
`crushCapacity` (int) and `nonPassengerVehicle` (bool). The tracker identifier
of the stored configuration is not exposed.
*Source: `ipc/data/IpcVehicleConfig.java`.*

**[IPC-285]** (Extended) `IpcArrivalDeparture` is one recorded arrival at or
departure from a stop. Built from a stored arrival/departure record it has:
`vehicleId`, `time` (instant), `stopId`, `isArrival` (bool; `isDeparture` is
its negation), `tripId`, `blockId`, `directionId`, `stopPathIndex` (int),
`freqStartTime` (instant, may be absent), and — held inside Core only and lost
whenever the object is serialized, including to the history caches — `avlTime`
(instant), `scheduledAdherence` (duration, may be absent), `routeId` and
`serviceId`. Three further fields exist but are never set from a record and
read as 0 or absent: `gtfsStopSeq`, `routeShortName` and `tripIndex`, and
`stopPathLength` reads as 0.0.
*Source: `ipc/data/IpcArrivalDeparture.java` constructor, `transient` field declarations.*

**Quirk** — because `routeId`, `serviceId`, `avlTime` and schedule adherence
are dropped on serialization, events read back from the history caches lack
them. A reimplementation SHOULD keep them.

**[IPC-286]** (Extended) `IpcHoldingTime` has `holdingTime` (instant: hold the
vehicle until then), `creationTime` (instant), `currentTime` (instant: the
wall clock when the DTO was built, replaced by system time when the DTO is
embedded in a vehicle snapshot), `vehicleId`, `stopId`, `tripId`, `routeId`,
`arrivalTime` (instant, may be absent), `arrivalPredictionUsed`, `arrivalUsed`,
`hasD1` (bools) and `numberPredictionsUsed` (int). See
`07-arrivals-departures-headways-holding.md` for how each is computed.
*Source: `ipc/data/IpcHoldingTime.java`.*

**[IPC-287]** (Extended) `IpcHistoricalAverage` has `count` (int) and `average`
(double), both 0 when built from a missing cache entry (IPC-172).
*Source: `ipc/data/IpcHistoricalAverage.java`.*

**[IPC-288]** (Extended) `IpcHistoricalAverageCacheKey` and
`IpcKalmanErrorCacheKey` each have `tripId` (string) and `stopPathIndex` (int).
`IpcHoldingTimeCacheKey` has `stopid`, `vehicleId` and `tripId` (strings).
*Source: `ipc/data/IpcHistoricalAverageCacheKey.java`, `ipc/data/IpcKalmanErrorCacheKey.java`, `ipc/data/IpcHoldingTimeCacheKey.java`.*

**[IPC-289]** (Extended) `IpcPredictionForStopPath` has `creationTime`
(instant), `predictionTime` (double; the predicted duration for the stop path
in milliseconds — see `08-prediction-generation.md`, "3.8 Persisting and
logging predictions"), `tripId` (string), `algorithm` (string) and
`stopPathIndex` (int). Two are equal when
all five fields are equal.
*Source: `ipc/data/IpcPredictionForStopPath.java`.*

**[IPC-290]** (Extended) `IpcServerStatus` has `monitorResults`, a list of
monitor results each with `type` (string), `message` (string, may be absent)
and `stats` (map from string to string, never absent, empty when the monitor
exposes no statistics, iteration order preserved).
*Source: `ipc/data/IpcServerStatus.java`; `monitoring/MonitorResult.java`.*

**[IPC-291]** (Core) `Config.getAgencies` returns the agency record itself, not
a dedicated DTO. Its fields are specified in `01-domain-model-and-schema.md`,
"3.4 Agency": configuration revision, agency identifier, name, URL, time zone
name, language, phone, fare URL and extent.
*Source: `ipc/interfaces/ConfigInterface.java` `getAgencies()`.*

### 3.11 Transport (Java RMI)

This subsection describes how the Java system carries the calls. Every
requirement in it is Extended: a reimplementation needs the *properties* listed
in the Porting notes (section 5), not Java RMI itself.

**[IPC-300]** (Extended) At start-up Core MUST start the eight services in
this order: Predictions, Vehicles, Config, ServerStatus, Commands, CacheQuery,
PredictionAnalysis, HoldingTime. Each service is a process-wide singleton bound
to one agency; asking to start a service that already exists for a different
agency logs an error and yields nothing. A failure while a service is being
made reachable (exporting it on the secondary port, locating the registry) is
caught inside the service's constructor, logged as an error flagged for e-mail
notification, and does not stop Core or the remaining services: Core keeps
running with that service unreachable, and — because the re-publish timer of
IPC-303 is started only after those steps succeed — it stays unreachable until
Core is restarted.
*Source: `applications/Core.java` `startRmiServers()`; `ipc/servers/*Server.java` `start()`; `ipc/rmi/AbstractServer.java` constructor.*

**[IPC-301]** (Extended) Each service MUST be published in a name registry
under the name `<agencyId>-<InterfaceName>`, where `InterfaceName` is the
unqualified Java interface name — for agency `sfmta`:
`sfmta-PredictionsInterface`, `sfmta-VehiclesInterface`,
`sfmta-ConfigInterface`, `sfmta-ServerStatusInterface`,
`sfmta-CommandsInterface`, `sfmta-CacheQueryInterface`,
`sfmta-PredictionAnalysisInterface`, `sfmta-HoldingTimeInterface`. Because the
agency is part of the name, several Cores on one host share one registry.
*Source: `ipc/rmi/AbstractServer.java` constructor, `getBindName()`.*

**[IPC-302]** (Extended) Two TCP ports are used. The registry listens on
`transitclock.rmi.rmiPort`; a Core that finds no registry there creates one
inside its own process. Calls themselves are served on
`transitclock.rmi.secondaryRmiPort`, one listening port per Core process, so
two Cores on the same host need different secondary ports and a firewall must
admit both ports.
*Source: `ipc/rmi/AbstractServer.java` constructor; `ipc/rmi/RmiParams.java`; `configData/RmiConfig.java`.*

**[IPC-303]** (Extended) Each service MUST re-publish its name every 30
seconds, starting immediately, so that a registry that was restarted (for
example because the Core that hosted it stopped) learns the name again. If
re-publishing fails the service tries to create the registry itself and
publish again. The first consecutive failure is logged as an error flagged for
e-mail notification; later consecutive failures are logged as warnings; the
first success after a notified failure is logged as an error-level "resolved"
message, also flagged for e-mail.
*Source: `ipc/rmi/AbstractServer.java` `rebind()`, `REBIND_RATE_SEC`.*

**[IPC-304]** (Extended) A client obtains a service for an agency by: (1)
choosing the host — `transitclock.rmi.rmiHost` when set, otherwise the
`hostName` column of that agency's row in the `WebAgencies` table (see
`01-domain-model-and-schema.md` DATA-241 and `13-web-ui-and-reports.md`
WEB-015), otherwise — when the agency has no row, or the row's `hostName` is
null — no host name at all, which the Java registry client treats as **the
local host**; (2) looking the name of IPC-301 up in the registry on that host
and `transitclock.rmi.rmiPort`; (3) wrapping the result so that every call
passes through IPC-306 to IPC-309. If step 2 fails (no registry reachable on
that host and port, or the name is not published there) the client gets no
service object (absent) and the failure is logged; the REST layer turns that
into an error response (see `11-rest-api.md`). The result is the same when
step 1 needs the `WebAgencies` table and reading it fails: an unreadable table
is **not** treated like a missing row, and there is no local-host fallback.
*Source: `ipc/rmi/ClientFactory.java` `getInstance()`, `getRmiStub()`; `ipc/rmi/RmiStubInfo.java` `getHostName()`; `db/webstructs/WebAgency.java` `getCachedWebAgency()`.*

A missing `WebAgencies` row is therefore not an error in the Java system: it is
logged (`Did not find agencyId=<id> in WebAgencies table …`) and the look-up
proceeds against the registry on the client's own host. A web tier running on
the same host as the agency's Core reaches that Core with no row and no
`transitclock.rmi.rmiHost`; the existing transport tests (AT-IPC-090 to
AT-IPC-093) run exactly that way. The request fails only when the local
registry does not publish the agency's names.

**Porting note** — what a reimplementation does for an agency that has no
directory entry is a design decision, not something to copy blindly. The two
defensible choices are: (a) keep the Java behaviour — fall back to a Core in
the same process or on the same host — which keeps single-host deployments
and the existing tests working with an empty `WebAgencies` table; or (b) treat
the agency as unknown and fail the request. A single-binary design gets (a)
for free when the agency is hosted in the process and (b) otherwise. Whichever
is chosen MUST be documented, and MUST give the same client-visible result as
IPC-304 for an agency that is neither in the directory nor served locally: no
service object.

**[IPC-305]** (Extended) The `WebAgencies` rows are cached in the client
process, all agencies together with one read time. Every time a host name is
needed — when a service object is created (IPC-304, IPC-306) and when a failed
call reconnects (IPC-309) — the whole table is re-read from the database first
if it has never been read or the cached copy is more than 30 seconds old;
otherwise the cached copy is used. An agency that is not in the table after
that is logged as an error and yields no host name (IPC-304). The effect:
moving an agency's Core to another host requires only updating its row; a
client follows on its first failed call made more than 30 seconds after it
last read the table, and a newly added row is seen on the first attempt to
create the service object made more than 30 seconds after the last read. When
the re-read fails during a reconnect, the Java call fails with the database
error and the older copy is not used; service objects whose Core is still up
are unaffected. A reimplementation SHOULD keep using the last good copy and log
the failure.
*Source: `ipc/rmi/RmiStubInfo.java` `getHostNameViaUpdatedCache()`, `getHostName(int)`; `ipc/rmi/ClientFactory.java` `getRmiStub()` callers (`updateHostName` is always true); `db/webstructs/WebAgency.java` `getCachedWebAgency(String,long)`, `updateCacheIfShould()`.*

**Quirk** — the cache look-up has a second rule: when the agency is not found
and the caller's age limit is greater than one minute, the table is re-read
if the copy is more than one minute old, and the agency looked up again. The
transport always passes an age limit of 30 seconds, so this rule never runs
for it. It runs for the other readers of the cache, which pass no age limit —
in the REST layer, the look-ups of an agency's display name and time zone
(see `11-rest-api.md`, API-047).

**[IPC-306]** (Extended) Each per-service client factory keeps one service
object per agency for the life of the process and creates it on first use. A
failed creation is not remembered: the next request for that agency tries
again.
*Source: `ipc/clients/PredictionsInterfaceFactory.java` `get()` and the seven sibling factories.*

**[IPC-307]** (Extended) Every call MUST be subject to a network time-out of
`transitclock.rmi.timeoutSec` seconds, applied both to establishing the
connection and to waiting for the reply. The time-out is installed once per
client process, the first time any service object is requested.
*Source: `ipc/rmi/ClientFactory.java` `getInstance()`, `enableRmiTimeout()`.*

**[IPC-308]** (Extended) The client process MUST count, per agency, the calls
currently in progress and the total calls started. Before a call is sent, if
the number in progress for that agency is already
`transitclock.usage.maxRmiCalls` or more, the call MUST fail at once, without
being sent and without retry, with a transport error whose message is
`Reached MAX_CURRENT_CALLS_PER_PROJECT=<max> of concurrent RMI calls when calling remote method <InterfaceName>.<method>() for project <agencyId> so throwing exception.`
The purpose is to stop one unresponsive Core from tying up every
request-handling thread of the web tier. The rejected call still counts toward
the total. Each attempt counts: a call retried under IPC-309 adds 2 to the total,
and the limit is checked again before the retry.
*Source: `ipc/rmi/RmiCallInvocationHandler.java` `invokeIfNotTooMuchConcurrentAccess()`, `invoke()`.*

**[IPC-309]** (Extended) A call that fails with a transport error (connection
refused, time-out, a reference to a Core that has since restarted) MUST be
retried exactly once, after repeating steps 1 and 2 of IPC-304 (with the
re-read rule of IPC-305) so that a Core that has restarted or moved is found;
when that repeated look-up itself fails there is nothing to retry against and
the call fails at once (see the Quirk below for what the Java caller then
receives). If the second attempt also fails the caller receives a transport
error whose message is
`Remote method <InterfaceName>.<method>() for agency <agencyId> encountered exception. <message of the second failure>. <message of that failure's cause>. Gave up after second attempt. Does security allow access to the secondary RMI port? Is the Java system property java.rmi.server.hostname set to the proper host name? Is the Java system property transitclock.rmi.timeoutSec timeout time of <timeoutSec> seconds adequate?`
The worst-case time before the caller sees the error is about twice
`transitclock.rmi.timeoutSec` for the two attempts, plus the time of the
registry look-ups in between. An error raised by the operation itself inside
Core (IPC-004, invalid argument or internal error) is **not** retried and is
delivered to the caller as raised — its class and message text survive, with
one exception in the Java system: the descriptive text the Java 21 runtime
generates for a null-reference error (`Cannot invoke "…" because "…" is
null`) is not transmitted, so such an error arrives with no message at all.
(A Java `Error`, such as a stack overflow, raised inside an operation is
delivered by the Java transport as a transport-class error, so that call is
retried once and ends in the "Gave up" message. A reimplementation treats it as
an internal error.)
*Source: `ipc/rmi/RmiCallInvocationHandler.java` `invoke()`, `lowLevelInvoke()`; the last sentence was confirmed by serializing a `NullPointerException` on Temurin 21.*

**Quirk** — because a time-out is retried, a slow but working non-idempotent
call can be executed twice. For `Commands.pushAvl` the duplicate report is
discarded as a duplicate (see `05-avl-ingestion.md`, "3.4 Ingestion filter");
for
`cancelTrip` the repeat is harmless.

**Quirk** — the Java client repeats the registry look-up inside the handler of
the failed attempt, before it checks the attempt number, and does not guard
it. The caller of a call to a Core that is down therefore sees one of four
things, depending on where the registry is:

| Situation | Attempts sent to Core | What the caller receives |
|---|---|---|
| The registry cannot be reached either (the usual case: the registry lived in the Core process that stopped) | 1 | The registry look-up's own transport error, unwrapped — for a refused connection the text starts `Connection refused to host: <host>; nested exception is:` |
| The registry answers but no longer publishes the name (it was restarted by another Core, IPC-303) | 1 | A "not bound" error that is not a transport error; through the Java proxy it surfaces as an undeclared-exception wrapper with no message |
| The registry answers and still publishes the name (it lives in another process and keeps the stale entry) | 2 | The "Gave up after second attempt" message above |
| As the previous row, but the second failure has no cause | 2 | A null-reference error raised while building the message, with no useful text |

A reimplementation MUST deliver one *unavailable* error in all of these cases
and MAY use a single message; the REST layer does not distinguish them (it
returns the text it is given; see `11-rest-api.md`, API-062).

**[IPC-310]** (Extended) The client process MUST expose, for monitoring, the
set of agencies it has called, and per agency the number of calls in progress
and the total started.
*Source: `ipc/rmi/RmiCallInvocationHandler.java` `getAgencies()`, `getCount()`, `getTotalCount()`.*

**[IPC-311]** (Legacy) The Java system also contains a debugging override,
`transtime.rmi.debug.rmi.server` (note the spelling), that forces every
registry look-up and every call connection to one named host regardless of
what the registry returns, and a `Hello` test service
(`ipc/rmi/Hello.java`, `HelloServer.java`, `HelloClient.java`) that
concatenates two strings after a two-second pause. Neither needs porting.
*Source: `ipc/rmi/ClientFactory.java`; `ipc/rmi/RmiCallInvocationHandler.java` `getRmiStub()`; `ipc/rmi/HelloServer.java`.*

### 3.12 RmiQuery command line client

`RmiQuery` is a diagnostic program that calls a running Core through the
client side of the transport and prints the results with each DTO's debug text
form. Its output format is not a contract.

**[IPC-340]** (Extended) `RmiQuery` MUST accept these options:

| Option | Argument | Repeatable | Meaning |
|---|---|---|---|
| `-h` | none | no | Print usage and stop |
| `-a` | agency identifier | no | Required. Which Core to call |
| `-c` | command | no | Required. One of `preds`, `vehicles`, `routeConfig`, `config`, `activeBlocks`, `resetVehicle` |
| `-r` | route identifier or short name | yes | Routes |
| `-s` | stop identifier or code | yes | Stops |
| `-v` | vehicle identifier | yes | Vehicles |
| `-lat`, `-lon` | decimal degrees | no | A location |
| `-blockId` | block identifier | no | For `config` |
| `-serviceId` | service identifier | no | For `config` |
| `-tripId` | trip identifier | no | For `config` |

A missing required option, an unparsable command line, `-h`, or an unknown
command (reported as `Command "<value>" is not valid.`) prints the usage text
and exits with status 0. Before parsing, the program loads the configuration
files named by `transitclock.configFiles` (see
`02-configuration-and-runtime.md`).
*Source: `applications/RmiQuery.java` `processCommandLineOptions()`, `main()`, static initializer.*

**[IPC-341]** (Extended) The commands MUST perform these calls:

| Command | Condition | Call |
|---|---|---|
| `preds` | `-lat` and `-lon` given | `Predictions.get(location, 1500.0, 3)` |
| `preds` | one `-s` | `Predictions.get(first -r or absent, stop, 3)` |
| `preds` | several `-s` | `Predictions.get(pairs, 3)`, pairing the *i*-th `-r` with the *i*-th `-s`; no `-r` at all means absent route for every stop |
| `preds` | neither | prints `Error: must specify stop(s) to get predictions.` to standard error |
| `vehicles` | one `-v` | `Vehicles.getComplete(vehicleId)` |
| `vehicles` | several `-v` | `Vehicles.getComplete(vehicleIds)` |
| `vehicles` | exactly one `-r`, no `-v` | `Vehicles.getCompleteForRoute(route)` |
| `vehicles` | otherwise | `Vehicles.getComplete()` |
| `routeConfig` | — | `Config.getRoutes()`, then for each route `Config.getRoute(shortName, absent, absent, absent)` and `Config.getStops(shortName)` |
| `config` | `-blockId` and `-serviceId` | `Config.getBlock(blockId, serviceId)` |
| `config` | else `-tripId` | `Config.getTrip(tripId)` |
| `config` | else at least one `-r` | `Config.getTripPatterns(first -r)` |
| `activeBlocks` | — | `Vehicles.getActiveBlocks(the -r values or absent, 0)` |
| `resetVehicle` | — | `Commands.setVehicleUnpredictable(v)` for each `-v` |

`vehicles` prints `Vehicles are:` followed by one line per vehicle, or
`No vehicles found`. `resetVehicle` prints `Cannot connect to Command server.`
when it cannot obtain the service. An exception from any call is printed as a
stack trace.
*Source: `applications/RmiQuery.java` `getPredictions()`, `getVehicles()`, `getRouteConfig()`, `getConfig()`, `getActiveBlocks()`, `resetVehicles()`.*

**Quirk** — several argument combinations crash instead of reporting usage:
`preds` with more `-s` than `-r` (when at least one `-r` is given), `config`
with none of the three selectors, `resetVehicle` without `-v`, and
`activeBlocks` when a block's active trip index is −1. A reimplementation
SHOULD report a usage error and exit with a non-zero status for all usage
errors.

## 4. Configuration

| Name | Type | Default | Unit | Effect |
|---|---|---|---|---|
| `transitclock.rmi.rmiHost` | string | none | host name | When set, clients connect to this host for every agency instead of reading `WebAgencies.hostName` (IPC-304) |
| `transitclock.rmi.rmiPort` | int | 2099 | TCP port | Port of the name registry (IPC-302) |
| `transitclock.rmi.secondaryRmiPort` | int | 2098 | TCP port | Port on which a Core serves calls; must differ between Cores on one host (IPC-302) |
| `transitclock.rmi.timeoutSec` | int | 4 | seconds | Connect and reply time-out for each attempt of a call (IPC-307, IPC-309) |
| `transitclock.usage.maxRmiCalls` | int | 100000 | calls | Cap on concurrent calls per agency in a client process (IPC-308). Read once, when the client transport is first used; a later change has no effect. The value is not range-checked: with 0 or a negative value every call is rejected, because the number in progress (0) already equals or exceeds the cap. (The Java class has a setter that raises values below 1 to 1, but nothing calls it.) A reimplementation SHOULD reject a value below 1 at start-up |
| `transitclock.service.minutesIntoMorningToIncludePreviousServiceIds` | int | 240 | minutes after midnight | At or before this time of day the previous day's services count as current services as well (IPC-115). Owned by `06-matching.md` |
| `transtime.rmi.debug.rmi.server` | string | none | host name | Debug override of the host for all look-ups and connections (IPC-311) |
| `transitclock.core.maxPredictionsTimeSecs` | int | 2700 | seconds | Per-stop prediction operations return no prediction later than now plus this (IPC-021 step 5). Also limits generation; see `08-prediction-generation.md` |
| `transitclock.prediction.returnArrivalPredictionForEndOfTrip` | bool | false | — | When false, end-of-trip arrivals are hidden if other predictions exist for the stop (IPC-024) |
| `transitclock.core.blockactiveForTimeBeforeSecs` | int | 0 | seconds | Before-start allowance used by `Vehicles.getVehiclesForBlocks` (IPC-079) |
| `transitclock.core.blockactiveForTimeAfterSecs` | int | −1 | seconds | After-start limit used by `Vehicles.getVehiclesForBlocks`; negative = until the block ends (IPC-079) |
| `transitclock.enableSystemMonitoring` | process property, string | unset | — | `true` (any case) adds the four system monitors to the monitor list (IPC-212). Read directly from the process properties, not through the configuration framework |
| `transitclock.core.cache.tripDataHistoryCache` | string (class name) | `org.transitclock.core.dataCache.ehcache.frequency.TripDataHistoryCache` | — | Which trip history cache `CacheQuery.getTripArrivalDepartures` reads (IPC-171) |
| `transitclock.core.cache.stopArrivalDepartureCache` | string (class name) | `org.transitclock.core.dataCache.ehcache.StopArrivalDepartureCache` | — | Which stop history cache `CacheQuery.getStopArrivalDepartures` reads (IPC-170) |
| `transitclock.core.cache.errorCacheClass` | string (class name) | `org.transitclock.core.dataCache.ehcache.KalmanErrorCache` | — | Which Kalman error cache the CacheQuery operations read (IPC-173, IPC-174) |

Constants that are not configurable in the Java system, and SHOULD become
configuration parameters with these defaults in a reimplementation:

| Constant | Value | Used by |
|---|---|---|
| Stale-vehicle age for by-route look-ups | 15 minutes | IPC-053 |
| Distance at which nearer stops override route order | 80 m | IPC-033 |
| Bias toward the later stop | 40 m | IPC-031 |
| Predictions per group when finding a layover departure | 5 | IPC-223 |
| Redundant-vertex distance when joining shapes | 3.0 m | IPC-249 |
| Registry re-publish interval | 30 s | IPC-303 |
| `WebAgencies` cache age before re-read on connect and reconnect | 30 s | IPC-305 |
| Hours after midnight during which yesterday's services are considered | 4 h | IPC-070 |
| `RmiQuery` location radius and predictions per stop | 1500 m, 3 | IPC-341 |

## 5. Porting notes

**Porting note — replace RMI, keep five properties.** Java RMI, the registry,
the re-publish timer, the two ports and Java serialization are artefacts of
the Java system. A Go reimplementation has two reasonable shapes:

1. *Single binary.* Core and the REST layer in one process per agency (or one
   process hosting several agencies). The eight services become Go interfaces
   implemented by Core and called in-process. Multi-agency routing is a
   `map[agencyID]*Core`. This removes IPC-300 to IPC-311 entirely and is the
   recommended default; it is sufficient for the Core tier.
2. *Separate processes.* Keep Core and the web tier apart and use gRPC (or
   HTTP with JSON) between them, one gRPC service per service in this section,
   one message type per DTO.

Either way the following properties of the Java transport MUST be preserved,
because the REST layer's observable behaviour depends on them:

- **Routing by agency.** Every request names an agency; an unknown agency, or
  one whose Core cannot be reached, is an error for that request only
  (IPC-304). With separate processes, keep the `WebAgencies` table as the
  directory (host per agency; add a port column) and keep the property that a
  changed row is picked up without restarting the web tier, on the first
  failed call made more than 30 seconds after the table was last read
  (IPC-305). Decide explicitly what an agency with no directory entry means
  (Porting note under IPC-304).
- **Bounded call time.** Every call has a deadline (default 4 s per attempt;
  IPC-307). Use a context deadline. In-process, apply the deadline to
  operations that can block on the database (`Config.getTripIds`,
  `PredictionAnalysis.getRecordedTravelTimePredictions`,
  `Vehicles.getActiveBlocksAndVehiclesByRouteName`, `ServerStatus.get`).
- **Bounded concurrency per agency.** At most `transitclock.usage.maxRmiCalls`
  calls in progress per agency; excess calls fail immediately rather than
  queue (IPC-308). A buffered channel used as a semaphore with a non-blocking
  acquire reproduces this. Note the default of 100 000 is effectively "no
  cap"; a deployment that wants protection must set it.
- **One retry on transport failure, none on application failure** (IPC-309).
  With gRPC, retry only status `UNAVAILABLE` and `DEADLINE_EXCEEDED`, and only
  once; do not retry `INVALID_ARGUMENT` or `INTERNAL`. Consider not retrying
  `DEADLINE_EXCEEDED` for the Commands service.
- **Error classes survive the boundary** (IPC-004). The REST layer
  turns almost every failure, of any class, into status 400; the exceptions
  are listed in `11-rest-api.md`, API-061 and API-062. Map to gRPC `INVALID_ARGUMENT`, `INTERNAL`,
  `UNAVAILABLE`. When Core is down the client must get an *unavailable* error
  within twice the call time-out, never a hang.

**Porting note — absent versus empty.** Go's zero values erase the
distinction the Java code makes between `null` and empty or zero. Use pointer
or explicit optional fields for every field marked "yes" under Null in section
3.10, and for the operations that return an absent result (`Config.getRoute`,
`getStops`, `getBlock`, `getTrip`, `getTripPatterns`, `getSchedules`;
`Vehicles.get(vehicleId)`; `HoldingTime.getHoldTime`;
`CacheQuery.getStopArrivalDepartures`; and the others that section 3 says can
return nothing, such as IPC-150, IPC-153 and IPC-211). Use `math.NaN()` or an optional for the
float fields marked NaN; JSON cannot carry NaN, so an optional is safer across
a process boundary.

**Porting note — snapshots without copying.** The Java code copies a
prediction group on every read while holding the group's lock (IPC-025), and
stores vehicle snapshots as immutable objects. In Go, store immutable
snapshots behind an `atomic.Pointer` or a `sync.RWMutex` and hand out slices
that are never modified after publication; copy only when truncating to
`maxPerGroup`. Removing expired predictions on read (IPC-023) is a write under
a read path, so take the write lock for it and publish a new snapshot of the
group. Filtering the copy that is returned is not enough: the removal has to be
visible to later readers (AT-IPC-005). Do not remove expired predictions in a
periodic sweep either: until a per-stop read or the generator removes them,
`getAllPredictions`, and through it the TripUpdates feed, still returns them
(IPC-029).

**Porting note — do not reproduce Java serialization.** The Java DTOs carry
serialization proxies, version numbers and transient fields. The only
observable consequences are listed as requirements or quirks: `IpcPrediction`
loses `actualPredictionTime` and its trip reference (IPC-231);
`IpcArrivalDeparture` loses four fields (IPC-285); `IpcActiveBlock` loses its
sorting trip (IPC-280). In an in-process design none of these losses happen
unless reproduced deliberately; the REST layer does not rely on them.

**Porting note — unordered results.** Many results are in Java hash-map order
("unspecified" above): all vehicles, all predictions, vehicle configurations,
block and trip identifier lists, `getBlocks`, route summaries inside a block.
Go map iteration is randomised per run, which makes output unstable between
identical requests. A reimplementation SHOULD impose a deterministic order
(vehicle identifier; route order then stop identifier then headsign for
prediction groups; identifier for the lists). No consumer depends on the Java
order.

**Porting note — fix-or-copy decisions.** The quirks in this section fall
into two groups. Those that change what a REST client receives for a
well-formed request, and so need an owner decision before being fixed: the
three route look-up orders (IPC-006); the placeholder failures for "all routes
at a stop" and for stop codes (IPC-026); the end-of-trip filter being decided
before the direction filter (IPC-021 step 6); `getServiceIds` ignoring
calendar-date-only services (IPC-111); an unknown route name returning all
active blocks (IPC-078); `headway` 0.0 versus −1 (IPC-227). Those that are
crashes or dead ends and can simply be fixed: every "internal error" quirk,
the CacheQuery key listings, the leaked database session, and the `RmiQuery`
argument crashes.

**Porting note — 32-bit positions.** `IpcAvl` narrows latitude and longitude
to 32-bit floats, and the vehicle DTOs report position through it. Near 38° N,
77° W a 32-bit float resolves about 0.4 m in latitude and 0.7 m in longitude.
A reimplementation using 64-bit values will differ from Java output in the
sixth decimal place of reported vehicle positions; compare positions with a
tolerance of 1e-5 degrees.

## 6. Acceptance tests

Only two existing tests exercise this boundary directly; they are transcribed
as AT-IPC-090 to AT-IPC-093 and AT-IPC-075. Everything else is derived from the
code, with the reasoning shown. Derived tests state the contents of Core's
stores directly ("the prediction store holds …") rather than producing them by
feeding vehicle reports; a test harness needs a way to seed those stores.

**Fixture F1** (synthetic, used by the derived tests unless they say
otherwise). Agency `demo`, time zone `America/New_York`. System time
and the wall clock both read `T0` = 1466437800000 (Monday 2016-06-20 11:50:00 local; 42 600 seconds into the
day). All parameters at their defaults.

| Route `route_id` | Short name | Display name | Route order |
|---|---|---|---|
| `r1` | `1` | `1 - Main` | 1000 |
| `r2` | `2` | `2 - Oak` | 1001 |

| Stop `stop_id` | Code | Name |
|---|---|---|
| `S1` | 101 | First St |
| `S2` | 102 | Second St |
| `S3` | 103 | Third St |
| `S4` | 104 | Fourth St |
| `SX` | 105 | Cross St |
| `S9` | 109 | Depot (served by no route) |

| Trip pattern | Route | Direction | Headsign | Stops in order |
|---|---|---|---|---|
| `tp1a` | `r1` | `0` | Downtown | S1, S2, S3, S4 |
| `tp1c` | `r1` | `0` | Midtown | S1, SX, S3 |
| `tp1b` | `r1` | `1` | Uptown | S4, S3, S2, S1 |
| `tp2a` | `r2` | `0` | Harbor | S1, S3 |

Core holds the trip patterns of `r1` in the order `tp1a`, `tp1c`, `tp1b`.
"A prediction (v, t)" means an `IpcPrediction` with `vehicleId` = v and
`predictionTime` = `T0` + t milliseconds, `atEndOfTrip` = false unless stated.

### Predictions

#### AT-IPC-001 — The same string resolves to different routes in different services
- Covers: IPC-006
- Source: derived
- Fixture: a configuration with exactly two routes: route A with `route_id`
  `10`, short name `X`; route B with `route_id` `b`, short name `10`. Stop `S1`
  is served by both. The prediction store holds one group under (`X`, `S1`)
  with prediction (va, 60000) and one under (`10`, `S1`) with prediction
  (vb, 60000). The vehicle store holds `va` on route A and `vb` on route B,
  both with report time `T0` − 1000.
- Given the fixture
- When a client calls `Predictions.get("10", "S1", 3)`, `Config.getRoute("10",
  absent, absent, absent)` and `Vehicles.getForRoute("10")`
- Then the predictions result is the group of route A (`routeId` = `10`,
  prediction of `va`), because Predictions tries `route_id` first; the config
  result is route B (`id` = `b`), because Config tries the short name first;
  and the vehicles result is [`vb`], because the vehicle index is keyed by
  short name.

#### AT-IPC-002 — Limit applies per destination and the horizon cuts the list
- Covers: IPC-020, IPC-021, IPC-025, IPC-232
- Source: derived
- Given the prediction store holds, under (`1`, `S2`), one group with headsign
  `Downtown`, direction `0`, and predictions (v1, 60000), (v2, 600000),
  (v3, 1200000), (v4, 3000000); `transitclock.core.maxPredictionsTimeSecs` =
  2700, so the horizon is `T0` + 2 700 000
- When a client calls `Predictions.get("1", "S2", n)`
- Then for n = 2 the result is one group with predictions of v1, v2; for
  n = 3, v1, v2, v3; for n = 10, still v1, v2, v3, because v4 is 3 000 000 ms
  ahead, past the horizon. In every case the group has `routeShortName` = `1`,
  `routeId` = `r1`, `stopId` = `S2`, `headsign` = `Downtown`, `directionId` =
  `0` and `distanceToStop` = NaN.

#### AT-IPC-003 — Route by identifier and stop by code give the same result
- Covers: IPC-006, IPC-022
- Source: derived
- Given the store of AT-IPC-002
- When a client calls `Predictions.get("r1", "102", 2)`
- Then the result equals that of `Predictions.get("1", "S2", 2)`: one group
  with `stopId` = `S2` (the stored identifier, not `102`) and predictions of
  v1, v2.

#### AT-IPC-004 — Two destinations at one stop each get the full limit
- Covers: IPC-021, IPC-025
- Source: derived
- Given the prediction store holds under (`1`, `S1`) two groups created in
  this order: headsign `Downtown` with (v1, 60000), (v2, 120000), (v3, 180000);
  headsign `Midtown` with (v4, 90000), (v5, 150000)
- When a client calls `Predictions.get("1", "S1", 2)`
- Then the result is two groups in creation order: `Downtown` with v1, v2 and
  `Midtown` with v4, v5 — four predictions for a limit of 2.

#### AT-IPC-005 — Expired predictions are removed on a per-stop read and stay removed
- Covers: IPC-023, IPC-029
- Source: derived
- Given the prediction store holds under (`1`, `S2`) one group with
  (v0, −1000) and (v1, 60000)
- When a client first calls `Predictions.getAllPredictions(3600)`, then
  `Predictions.get("1", "S2", 5)`, then `Predictions.getAllPredictions(3600)`
  again
- Then the first result contains both predictions (v0, already past, is not
  filtered by `getAllPredictions`); the second contains only v1; the third
  contains only v1, because the per-stop read removed v0 from the store.

#### AT-IPC-006 — End-of-trip arrivals are hidden only when there is something else to show
- Covers: IPC-024, IPC-021
- Source: derived
- Given the prediction store holds under (`1`, `S4`) two groups: headsign
  `Downtown`, direction `0`, with one prediction (v1, 60000) having
  `atEndOfTrip` = true; and headsign `Uptown`, direction `1`, with one
  prediction (v2, 300000) having `atEndOfTrip` = false
- When a client calls `Predictions.get("1", "S4", 3)`
- Then with `transitclock.prediction.returnArrivalPredictionForEndOfTrip` =
  false the result is the `Uptown` group only; with it set to true the result
  is both groups. If instead the `Uptown` group is present but has no
  predictions, the result (with the parameter false) is the `Downtown` group
  only: nothing else exists to show, so the arrival is kept, and the empty
  group is dropped by IPC-021 step 9.

#### AT-IPC-007 — A stop with no predictions yields one placeholder group
- Covers: IPC-026, IPC-021, IPC-232
- Source: derived
- Given the prediction store holds nothing under (`1`, `S2`)
- When a client calls `Predictions.get("1", "S2", 3)`
- Then the result is one group with `routeShortName` = `1`, `routeId` = `r1`,
  `routeName` = `1 - Main`, `routeOrder` = 1000, `stopId` = `S2`, `stopName` =
  `Second St`, `stopCode` = 102, `headsign` absent, `directionId` absent,
  `distanceToStop` = NaN and an empty prediction list.

#### AT-IPC-008 — Invalid route and stop arguments, and the placeholder failures
- Covers: IPC-006, IPC-022, IPC-026
- Source: derived
- Given the prediction store is empty
- When a client makes each call in the table
- Then it fails with invalid argument and exactly the message shown, except
  the last row

| Call | Outcome |
|---|---|
| `get("zzz", "S2", 3)` | `Route zzz not valid` |
| `get("1", "nostop", 3)` | `Stop nostop not a valid integer` |
| `get("1", "999", 3)` | `Stop 999 not valid` |
| `get(absent, "S2", 3)` | `routeShortName=null does not exist.` (Quirk: the request is valid) |
| `get("1", "102", 3)` | `stopId=102 does not exist.` (Quirk: the stop code is valid) |
| `get(absent, "S9", 3)` | internal error (Quirk: stop served by no route) |

The last row needs `S9` written directly to the configuration. The importer
removes it (GTFS-260), and the call then fails with `Stop S9 not a valid
integer`. An implementation that uses the option of the second Quirk of IPC-026
fails in the last row as in the fourth, with `routeShortName=null does not
exist.`; one that also repairs case (a) of the first Quirk returns an empty
collection of groups in the last row, and one empty group per route serving
`S2` in the fourth.

#### AT-IPC-009 — All routes at a stop
- Covers: IPC-021
- Source: derived
- Given the prediction store holds under (`1`, `S1`) a group `Downtown` with
  (v1, 60000) and under (`2`, `S1`) a group `Harbor` with (v5, 120000)
- When a client calls `Predictions.get(absent, "S1", 3)`
- Then the result has exactly two groups, one with `routeShortName` = `1` and
  the prediction of v1, one with `routeShortName` = `2` and the prediction of
  v5. Their relative order is not specified.

#### AT-IPC-010 — Several route/stop pairs are answered in request order
- Covers: IPC-027
- Source: derived
- Given the prediction store holds under (`1`, `S2`) a group with (v1, 60000)
  and under (`2`, `S1`) a group with (v5, 120000)
- When a client calls `Predictions.get([("2", "S1"), ("1", "S2")], 1)` and
  then `Predictions.get([("2", "S1"), ("zzz", "S2")], 1)`
- Then the first result is [group for route `2` stop `S1`, group for route `1`
  stop `S2`]; the second call fails with invalid argument
  `Route zzz not valid` and returns nothing for the first pair.

#### AT-IPC-011 — getAllPredictions applies only its own horizon
- Covers: IPC-028, IPC-029
- Source: derived
- Given the prediction store holds group G1 under (`1`, `S2`) with
  (v1, 30000), (v2, 90000); group G2 under (`1`, `S3`) with (v1, 120000),
  (v3, 3000000); and group G3 under (`2`, `S1`) with no predictions
- When a client calls `Predictions.getAllPredictions(60)` and
  `Predictions.getAllPredictions(3600)`
- Then the first result is G1 with only the v1 prediction (horizon `T0` +
  60 000; G2's copy is empty and is omitted; G3 is omitted); the second is G1
  with both predictions and G2 with both, including the v3 prediction that
  lies 3 000 000 ms ahead — beyond the 2 700 000 ms limit that the per-stop
  operations apply — in unspecified group order.
  `Predictions.getAllPredictions(2147484)` returns the same as the second
  call in a reimplementation (horizon `T0` + 2 147 484 000 ms, computed in 64
  bits); the Java system returns an empty list, because 2 147 484 × 1000
  wraps to −2 147 483 296 in 32-bit arithmetic and the horizon lies in the
  past (Quirk under IPC-028).

#### AT-IPC-012 — Choosing the stop of a trip pattern nearest a location
- Covers: IPC-031
- Source: derived
- Given a trip pattern with stops P1 … Pn whose distances in metres from the
  caller's location are as listed, and `maxDistance` = 1500
- When the stop for that trip pattern is chosen
- Then the outcome is as shown

| Distances P1 … Pn | Chosen | Reasoning |
|---|---|---|
| 500, 120, 170, 400 | P2 at 120 | 170 is not < 120 + 40; 400 is not < 160 |
| 500, 120, 150, 400 | P3 at 150 | 150 < 120 + 40, so the later stop replaces the nearer one |
| 500, 120, 150, 185, 900 | P4 at 185 | 150 < 160 then 185 < 190: the bias chains, 65 m beyond the nearest stop |
| 500, 300, 200, 230 | none | the last stop passes the comparison (230 < 240), so the trip pattern yields nothing |
| 2000, 1800, 1700, 5000 | none | best distance 1700 exceeds `maxDistance` |

#### AT-IPC-013 — Ordering of results near a location
- Covers: IPC-033
- Source: derived
- Given pairs of groups (`a`, `b`) with the route order, direction and
  distance shown
- When the comparator is applied
- Then the group listed first is as shown

| `a` (order, direction, m) | `b` (order, direction, m) | First | Reasoning |
|---|---|---|---|
| 1000, `0`, 300 | 1001, `0`, 250 | `a` | 300 is not > 250 + 80; route order decides |
| 1000, `0`, 300 | 1001, `0`, 200 | `b` | 300 > 200 + 80; much nearer stop wins |
| 1001, `0`, 100 | 1000, `0`, 180 | `b` | 180 is not > 100 + 80 (not strictly greater); route order decides |
| 1000, `1`, 50 | 1000, `0`, 900 | `b` | same route order: direction `0` before `1`, distance ignored |

  and for the three groups A (order 1, 200 m), B (order 2, 150 m), C (order 3,
  100 m) the comparator puts A before B, B before C and C before A (200 >
  100 + 80), so no order of the three satisfies it; a test MUST NOT assert the
  order of such a triple.

#### AT-IPC-014 — Location results carry distance and the trip pattern's direction
- Covers: IPC-030
- Source: derived
- Given fixture F1 with the stops placed so that a location `L` is 100 m from
  `S2` (from the end of every stop path that ends there, IPC-031), more than 300 m from every other stop, and within 1500 m of the
  extents of both routes; the prediction store holds under (`1`, `S2`) a group
  `Downtown` (direction `0`) with (v1, 60000) and a group `Uptown` (direction
  `1`) with (v2, 90000)
- When a client calls `Predictions.get(L, 1500.0, 3)`
- Then the result contains a group for route `1`, stop `S2`, direction `0`
  with the v1 prediction and one for direction `1` with the v2 prediction,
  each with `distanceToStop` = 100 (to within the precision of the distance
  calculation); no group has `distanceToStop` = NaN; and no group in the
  result has a `distanceToStop` greater than 1500.

#### AT-IPC-015 — A returned result is a snapshot
- Covers: IPC-002
- Source: derived
- Given the prediction store holds under (`1`, `S2`) one group with
  (v1, 60000), and a client has received result R from
  `Predictions.get("1", "S2", 3)` and snapshot V from `Vehicles.get("v1")`
- When Core then stores a new prediction (v2, 30000) in that group and
  processes a new report for `v1`
- Then R still contains exactly the v1 prediction and V still has its
  original `avl.time`; a new call returns the v2 prediction first and a
  snapshot with the new report time.

#### AT-IPC-016 — Which group a prediction is stored in, and where
- Covers: IPC-233, IPC-232
- Source: derived
- Given the prediction store holds under (`1`, `S1`) one group with headsign
  `Downtown` and predictions (v1, 60000), (v2, 180000)
- When the generator stores, in turn: for vehicle `v3` on a trip with headsign
  `Downtown`, the prediction (v3, 120000); for vehicle `v4` on a trip of route
  `r1` with headsign `Midtown`, the prediction (v4, 90000); and for vehicle
  `v1` again, on a trip with headsign `Downtown`, the prediction (v1, 180000)
- Then after the first step the `Downtown` group holds v1, v3, v2 in that
  order; after the second there is a second group, created after `Downtown`,
  with headsign `Midtown` holding v4; after the third the `Downtown` group
  holds v3 (120000), v2 (180000), v1 (180000): the old v1 prediction is
  removed and the new one goes after the existing prediction of equal time.

#### AT-IPC-017 — Derived fields of a prediction
- Covers: IPC-230, IPC-231
- Source: derived
- Given a prediction created at system time `T0` for a trip whose scheduled
  start time is 42900 (11:55:00), from a report that has no passenger count
  and no driver
- When a client receives it
- Then `tripStartEpochTime` = 1466438100000 (11:55:00 on 2016-06-20
  `America/New_York`, which is `T0` + 300 000); `passengerCount` = −1 and is
  reported as not valid; `driverId` is absent; and the received value exposes
  no trip object and no `actualPredictionTime` (a Java client reads 0).

### Vehicles

#### AT-IPC-020 — All vehicles, by identifier and by route apply different filters
- Covers: IPC-050, IPC-051, IPC-052, IPC-053, IPC-054
- Source: derived
- Given the vehicle store holds these snapshots (age = `T0` − report time):

| Vehicle | Route short name | Age | `isLayover` | `schedBasedPred` |
|---|---|---|---|---|
| `v1` | `1` | 60 s | false | false |
| `v2` | `1` | 1000 s | false | false |
| `v3` | `1` | 1000 s | true | false |
| `v4` | `1` | 900 s exactly | false | false |
| `sb1` | `1` | 1 s | false | true |
| `v5` | none | 5 s | false | false |

- When a client makes each call
- Then the vehicle identifiers returned are (as sets unless an order is given)

| Call | Result | Reasoning |
|---|---|---|
| `Vehicles.get()` | v1, v2, v3, v4, v5 | no age filter; schedule-based excluded |
| `Vehicles.get("v2")` | v2 | no filter |
| `Vehicles.get("sb1")` | sb1 | look-up by identifier does not exclude schedule-based |
| `Vehicles.get("nope")` | absent | |
| `Vehicles.get(["v2", "nope", "sb1", "v2"])` | v2, sb1, v2 in that order | unknown skipped; duplicates kept |
| `Vehicles.getForRoute("1")` | v1, v3 | v2 too old; v3 kept as layover; v4 is not later than `T0` − 900 s; sb1 schedule-based |
| `Vehicles.getForRoute("r1")` | v1, v3 | index has no key `r1`; falls back to route identifier |
| `Vehicles.getForRoute("")` | v5 | vehicles with no route |
| `Vehicles.getForRoute("zzz")` | empty | |
| `Vehicles.getForRoute(["1", "r1"])` | v1 and v3, each twice | concatenation; the route is named twice |

#### AT-IPC-021 — Block activity window
- Covers: IPC-071
- Source: derived
- Given blocks and instants as listed; "valid" names the only day on which the
  block's service is in effect
- When block activity is evaluated with allowance `b`
- Then the result is as shown

| Block start, end (s) | Valid | Instant (local) | `secs` | `b` | Active | Reasoning |
|---|---|---|---|---|---|---|
| 42000, 45000 | Mon 20 Jun | Mon 11:50:00 | 42600 | 0 | yes | 42000 < 42600 < 45000 |
| 42000, 45000 | Mon 20 Jun | Mon 11:40:00 | 42000 | 0 | no | comparison is strict |
| 42000, 45000 | Mon 20 Jun | Mon 11:23:20 | 41000 | 0 | no | before start |
| 42000, 45000 | Mon 20 Jun | Mon 11:23:20 | 41000 | 1200 | yes | 40800 < 41000 |
| 42000, 45000 | Mon 20 Jun | Mon 12:30:00 | 45000 | 0 | no | comparison is strict |
| 42000, 45000 | Mon 20 Jun | Tue 11:50:00 | 42600 | 0 | no | service not in effect on Tuesday; through Monday's service, 42600 + 86400 = 129000 is not < 45000 |
| 84600, 90000 | Mon 20 Jun | Tue 00:30:00 | 1800 | 0 | yes | yesterday's service: 84600 < 1800 + 86400 = 88200 < 90000 |
| 84600, 90000 | Mon 20 Jun | Tue 01:10:00 | 4200 | 0 | no | 4200 + 86400 = 90600 is not < 90000 |
| 600, 3600 | Tue 21 Jun | Mon 23:55:00 | 86100 | 1200 | yes | tomorrow's service: 600 − 1200 = −600 < 86100 − 86400 = −300 < 3600 |
| 600, 3600 | Tue 21 Jun | Mon 23:55:00 | 86100 | 0 | no | 600 is not < −300 |

#### AT-IPC-022 — Which services are searched for active blocks
- Covers: IPC-070
- Source: derived
- Given the last two blocks of AT-IPC-021, each the only block of its service
- When the active block list is computed with no route filter
- Then at Tue 00:30:00 with `b` = 0 it contains the 84600–90000 block (1800 <
  4 × 3600, so Monday's services are searched); at Mon 23:55:00 with `b` =
  1200 it contains the 600–3600 block (86100 > 86400 − 1200, so Tuesday's
  services are searched); at Mon 23:55:00 with `b` = 0 it does not (86100 is
  not > 86400, Tuesday's services are not searched).

#### AT-IPC-023 — Active trip index
- Covers: IPC-072
- Source: derived
- Given a block in service today with three trips: 43200–45000, 45600–47400,
  48000–49800 (block start 43200, end 49800)
- When the active trip index is computed at the given seconds into the day
- Then

| `secs` | `b` | Index | Reasoning |
|---|---|---|---|
| 44000 | 0 | 0 | 44000 > 43200 and first trip ends after it |
| 45300 | 0 | 1 | between trips: the first trip ending after 45300 is the second |
| 48500 | 0 | 2 | |
| 43000 | 600 | 0 | no trip matches (43000 is not > 43200), but the block is active with the allowance (42600 < 43000) |
| 43000 | 0 | −1 | no trip matches and the block is not yet active |
| 50000 | 0 | −1 | after the block |

#### AT-IPC-024 — Route filter, counts and vehicles of active blocks
- Covers: IPC-070, IPC-073, IPC-075, IPC-076, IPC-280
- Source: derived
- Given three blocks active at `T0`: `B1` with route set {`r1`}, `B2` with
  {`r2`}, `B3` with {`r1`, `r2`}; the vehicle store's by-block index holds
  `v1` for `B1` and nothing for the others
- When a client makes each call with `allowableBeforeTimeSecs` = 0
- Then

| Call | Blocks in result |
|---|---|
| `getActiveBlocks(["r1"], 0)` | B1, B3 |
| `getActiveBlocks(["1"], 0)` | none — short names do not match |
| `getActiveBlocks(absent, 0)` | B1, B2, B3 |
| `getActiveBlocks([], 0)` | B1, B2, B3 |
| `getNumActiveBlocks(["r1"], 0)` | the number 2 |
| `getActiveBlocksWithoutVehicles(["r1"], 0)` | B1, B3 |

  and in the `getActiveBlocks` results the entry for `B1` has `vehicles` =
  [`v1`] and the others have none, while in `getActiveBlocksWithoutVehicles`
  every entry, including `B1`, has an empty `vehicles`.

#### AT-IPC-025 — Order of active blocks
- Covers: IPC-074
- Source: derived
- Given four active-block entries: `B1` whose active trip is on `r2` (route
  order 1001), block start 40000; `B2` active trip on `r1` (1000), block start
  43000; `B3` active trip on `r1`, block start 41000; `B4` with active trip
  index −1
- When they are sorted
- Then the order is B4, B3, B2, B1.
- And given a fifth entry `B5`, also with active trip index −1, and the input
  order B5, B1, B4, B2, B3: a reimplementation returns B5, B4, B3, B2, B1 (the
  two unknown entries first, in input order). The Java system guarantees only
  that B3, B2, B1 follow both unknown entries; the order of B5 and B4 is not
  defined (Quirk under IPC-074).

#### AT-IPC-026 — Active blocks by route identifier and by route name
- Covers: IPC-077, IPC-078
- Source: derived
- Given the blocks of AT-IPC-024, where the active trip of `B1` is on `r1` and
  the active trip of the interlined block `B3` is currently on `r2`
- When a client makes each call with `allowableBeforeTimeSecs` = 0
- Then

| Call | Blocks | Reasoning |
|---|---|---|
| `getActiveBlocksAndVehiclesByRouteId("r1", 0)` | B1 | B3 serves `r1` but not with its active trip |
| `getActiveBlocksAndVehiclesByRouteId("r2", 0)` | B2, B3 | |
| `getActiveBlocksAndVehiclesByRouteId("", 0)` | none | Quirk |
| `getActiveBlocksAndVehiclesByRouteName("1 - Main", 0)` | B1 | name resolves to [`r1`] |
| `getActiveBlocksAndVehiclesByRouteName("No Such Route", 0)` | B1, B2, B3 | Quirk: no identifiers means no filter |

An implementation that follows the recommendation under IPC-078 returns none
for the last row.

#### AT-IPC-027 — Snapshot of a vehicle with no assignment
- Covers: IPC-222, IPC-224, IPC-226, IPC-227
- Source: derived
- Given Core has processed one report for vehicle `u1` (time `T0`, latitude
  38.9, longitude −77.4, speed 5.0 m/s, no assignment) and could not match it
  to any block
- When a client calls `Vehicles.getComplete("u1")`
- Then the snapshot has `id` = `u1`; `predictable` = false; `schedBasedPred` =
  false; `realTimeSchedAdh` absent; `routeId`, `routeShortName`, `routeName`,
  `blockId`, `tripId`, `tripPatternId`, `directionId`, `headsign`,
  `nextStopId`, `nextStopName`, `vehicleType`, `atOrNextStopId`,
  `atOrNextGtfsStopSeq`, `originStopId`, `destinationId`,
  `distanceToNextStop`, `distanceOfNextStopFromTripStart` and
  `distanceAlongTrip` all absent; `isLayover`, `atStop`, `isCanceled` and
  `isTripUnscheduled` false; `layoverDepartureTime`, `freqStartTime` and
  `tripStartEpochTime` 0; `predictedLatitude` and `predictedLongitude` 0.0;
  `headway` 0.0; `avl.time` = 1466437800000 and `avl.speed` = 5.0.

#### AT-IPC-028 — Distances along the trip
- Covers: IPC-227
- Source: derived
- Given a vehicle matched to a trip whose stop paths have lengths 0.0, 400.0,
  350.0 and 500.0 m (indexes 0 to 3), with its adjusted match on stop path
  index 2 and 120.0 m remaining to the end of that stop path
- When its snapshot is built
- Then `distanceToNextStop` = 120.0, `distanceOfNextStopFromTripStart` =
  0.0 + 400.0 + 350.0 = 750.0 and `distanceAlongTrip` = 750.0 − 120.0 = 630.0.

#### AT-IPC-029 — Layover departure time comes from the vehicle's own prediction
- Covers: IPC-223
- Source: derived
- Given vehicle `v1` is at a layover on route `1` at stop `S1`, and the
  prediction store holds under (`1`, `S1`) one group with (v7, 60000) and
  (v1, 300000)
- When the snapshot of `v1` is built
- Then `isLayover` = true and `layoverDepartureTime` = 1466438100000 (`T0` +
  300 000). If the group holds no prediction for `v1`, `layoverDepartureTime`
  = 0. If five predictions of other vehicles precede that of `v1` in the
  group, `layoverDepartureTime` = 0 (Quirk).

#### AT-IPC-030 — The three vehicle views agree
- Covers: IPC-228, IPC-220
- Source: derived
- Given vehicle `v1` is predictable on trip `t100` and has reported once
- When a client calls `Vehicles.get("v1")`, `Vehicles.getComplete("v1")` and
  takes the entry for `v1` from `Vehicles.getGtfsRealtime()`, with no report
  processed in between
- Then every field that two of the results have in common has the same value
  in both; in particular `avl.time`, `tripId`, `nextStopId` and `predictable`
  are equal across all three.

#### AT-IPC-031 — Report values that are missing become NaN or −1
- Covers: IPC-221
- Source: derived
- Given Core has processed a report for vehicle `u2` with no speed, no
  heading, no passenger count, no driver and no licence plate
- When a client calls `Vehicles.get("u2")`
- Then `avl.speed` is NaN, `avl.heading` is NaN, `avl.passengerCount` = −1,
  and `avl.driverId` and `avl.licensePlate` are absent.

#### AT-IPC-032 — Vehicle configurations include vehicles first seen in the feed
- Covers: IPC-055, IPC-112, IPC-284
- Source: derived
- Given the vehicle configuration table holds one row (`id` = `bus1`, `type`
  = 3, `description` = `40 ft`, `capacity` = 40, `crushCapacity` = 60,
  `nonPassengerVehicle` = false), and Core has since processed a real report
  from a vehicle `bus2` that has no row
- When a client calls `Vehicles.getVehicleConfigs()` and
  `Config.getVehicleIds()`
- Then the first result has two entries, in either order: `bus1` with the
  values above, and `bus2` with every field but `id` absent; the second
  result is {`bus1`, `bus2`} in either order.

#### AT-IPC-033 — Vehicles of active blocks
- Covers: IPC-079
- Source: derived
- Given `transitclock.core.blockactiveForTimeBeforeSecs` = 0 and
  `transitclock.core.blockactiveForTimeAfterSecs` = −1; blocks `B1` and `B2`
  are active at `T0` and block `B5` (start 50000) is not; the by-block index
  holds `v1` for `B1`, nothing for `B2`, and `v8` for `B5`
- When a client calls `Vehicles.getVehiclesForBlocks()`
- Then the result is [`v1`]. With `blockactiveForTimeAfterSecs` = 300 and
  `B1` starting at 42000, `B1` is no longer active at 42 600 seconds into the
  day (42600 is not < 42000 + 300) and the result is empty.

### Config

#### AT-IPC-040 — Route list order and summary fields
- Covers: IPC-100, IPC-240
- Source: derived
- Given fixture F1
- When a client calls `Config.getRoutes()`
- Then the result is two summaries in this order: (`id` = `r1`, `shortName` =
  `1`, `name` = `1 - Main`) and (`id` = `r2`, `shortName` = `2`, `name` =
  `2 - Oak`).

#### AT-IPC-041 — Selecting routes by a list
- Covers: IPC-102, IPC-006
- Source: derived
- Given fixture F1
- When a client calls `Config.getRoutes(["2", "zzz", "r1"])`,
  `Config.getRoutes([])` and `Config.getRoutes(absent)`
- Then the first result is [route `r2`, route `r1`] (the unknown element is
  skipped, input order kept, identifier accepted after short name fails); the
  second and third are [route `r1`, route `r2`].

#### AT-IPC-042 — Unknown identifiers give absent or empty, never an error
- Covers: IPC-003, IPC-101, IPC-103, IPC-104, IPC-105, IPC-106, IPC-107, IPC-108, IPC-114
- Source: derived
- Given fixture F1
- When a client makes each call with an identifier that does not exist
- Then `Config.getRoute("zzz", absent, absent, absent)`, `getStops("zzz")`,
  `getBlock("zzz", absent)`, `getBlock("zzz", "WK")` and `getTrip("zzz")`
  return absent; `getTripPatterns("zzz")` and `getSchedules("zzz")` return an
  absent list; `getBlocks("zzz")` and `getBlockIds("zzz")` return an empty
  collection.

#### AT-IPC-043 — Blocks by identifier with and without a service
- Covers: IPC-104, IPC-105, IPC-114
- Source: derived
- Given a block `B1` exists in service `WK` (in effect on Monday 20 June 2016)
  and in service `SAT` (not in effect that day), and no other block exists
- When a client calls, at `T0`
- Then `Config.getBlock("B1", absent)` returns the block with `serviceId` =
  `WK`; `getBlock("B1", "SAT")` returns the one with `serviceId` = `SAT`;
  `getBlock("B1", "SUN")` returns absent; `getBlocks("B1")` returns both, in
  either order; `getBlockIds()` returns [`B1`] (once); `getBlockIds("SAT")`
  returns [`B1`]; `getBlockIds(absent)` returns [`B1`].

#### AT-IPC-044 — Trip by identifier or by short name
- Covers: IPC-106
- Source: derived
- Given trip `t100` with short name `100` in service `WK` (in effect at `T0`)
  and trip `t200` with short name `200` in service `SAT` (not in effect)
- When a client calls `Config.getTrip` with each value
- Then `t100` → trip `t100`; `100` → trip `t100`; `t200` → trip `t200` (a
  look-up by identifier ignores the service); `200` → absent (the short name
  exists only on a service not in effect now).

#### AT-IPC-045 — Stops of a route by direction
- Covers: IPC-103, IPC-243
- Source: derived
- Given fixture F1
- When a client calls `Config.getStops("1")`
- Then the result has two directions in the order `0`, `1`. Direction `0` has
  `directionTitle` = `To Downtown` (`tp1a` has four stop paths, `tp1c` three)
  and stops S1, SX, S2, S3, S4: the lists [S1, S2, S3, S4] and [S1, SX, S3] are
  merged longest first, and SX, not found in the first list, is inserted at the
  position following the last matched stop S1. Direction `1` has
  `directionTitle` = `To Uptown` and stops S4, S3, S2, S1. Every stop has
  `isUiStop` = true and `stopPathLength` absent; S2 has `code` = 102 and `name`
  = `Second St`.

#### AT-IPC-046 — UI stops and shapes for a chosen stop
- Covers: IPC-101, IPC-241, IPC-244, IPC-245, IPC-246, IPC-247, IPC-248
- Source: derived
- Given fixture F1, where no stop path identifier is shared between trip
  patterns
- When a client calls `Config.getRoute("1", absent, "S3", absent)`
- Then:
  - the UI trip patterns are [`tp1a`]: the longest trip patterns per direction
    are `tp1a` and `tp1b`, and `tp1a` is the first that serves S3;
  - in direction `0` (stops S1, SX, S2, S3, S4) `isUiStop` is false for S1, SX
    and S2 and true for S3 and S4; `stopPathLength` is the length of the
    `tp1a` stop path ending at the stop for S1, S2, S3 and S4, and absent for
    SX, which `tp1a` does not serve;
  - in direction `1` (stops S4, S3, S2, S1) `isUiStop` is true for S4 and S3
    and false for S2 and S1 — S4 is flagged because it follows S3 in `tp1a`,
    the Quirk of IPC-245 — and `stopPathLength` is absent for all four;
  - `shapes` has four elements: first a UI shape for `tp1a` built from its
    last stop path only (S3 to S4); then non-UI shapes for `tp1a` (its first
    three stop paths as one run), `tp1c` (all three stop paths) and `tp1b`
    (all four), in that order;
  - every shape for `tp1a` has `length` equal to the full length of `tp1a`.

An implementation that restricts the flag to the UI trip pattern's own
direction (allowed under IPC-245) has `isUiStop` true in direction `1` for S3
only: S3 is the requested stop, and S4 is no longer flagged.

#### AT-IPC-047 — Selecting UI trip patterns
- Covers: IPC-244
- Source: derived
- Given fixture F1
- When the UI trip patterns of route `r1` are selected
- Then

| `directionId` | `stopId` | `tripPatternId` | UI trip patterns |
|---|---|---|---|
| absent | absent | absent | `tp1a`, `tp1b` |
| `1` | absent | absent | `tp1b` |
| `1` | `S3` | absent | `tp1b` |
| absent | `SX` | absent | none — only the shorter `tp1c` serves SX |
| absent | absent | `tp1c` | `tp1c` |
| `0` | `S2` | `tp1c` | `tp1c` — the trip pattern identifier wins |
| absent | absent | `tp2a` | none — not a trip pattern of `r1` |

#### AT-IPC-048 — Joining stop paths into a shape drops redundant junctions
- Covers: IPC-249
- Source: derived
- Given an empty shape and three stop paths with locations (latitude,
  longitude): P = [(38.0000, −77.0000), (38.0010, −77.0000)]; Q = [(38.0010,
  −77.0000), (38.0020, −77.0000)], which continues P in a straight line; and
  R = [(38.0010, −77.0000), (38.0010, −76.9990)], which turns a right angle
- When P then Q are appended to one shape, and P then R to another
- Then the first shape has 2 locations, (38.0000, −77.0000) and (38.0020,
  −77.0000): the junction lies on the segment between them (distance 0 < 3 m)
  and is removed. The second shape has 3 locations: the junction is roughly
  69 m from the segment between (38.0000, −77.0000) and (38.0010, −76.9990),
  far more than 3 m, and is kept. In both cases the first location of the
  second stop path is not duplicated.

#### AT-IPC-049 — Building a schedule table
- Covers: IPC-108, IPC-270, IPC-271, IPC-272, IPC-273
- Source: derived
- Given fixture F1 and, in service `WK`, block `B1` with trip `tA` on `tp1a`
  (S1 28800, S2 29100, S3 29400, S4 29700) followed by trip `tZ` on route `r2`;
  block `B2` with trip `tB` on `tp1a` (S1 27000, S2 27300, S3 27600, S4 27900);
  and block `B3` with trip `tC` on `tp1c` (S1 32400, SX 32700, S3 33000). Times
  are seconds after midnight and are given in the GTFS feed as equal arrival
  and departure times, so the importer stores a departure only at every stop
  but the last of a trip and an arrival only at the last (see
  `04-gtfs-import.md`, GTFS-157); the schedule table uses whichever of the two
  is stored (IPC-272)
- When a client calls `Config.getSchedules("1")`
- Then the result has one schedule with `serviceId` = `WK`, `serviceName` =
  `WK`, `directionId` = `0`, `routeId` = `r1`, `routeName` = `1 - Main`, and
  three trips in the order `tB`, `tA`, `tC` (times at the first common stop S1:
  27000 < 28800 < 32400); `tZ` is not included. Each trip has five
  `schedTimes` for stops S1, SX, S2, S3, S4:

| Trip | `blockId` | S1 | SX | S2 | S3 | S4 |
|---|---|---|---|---|---|---|
| `tB` | `B2` | 27000 | absent | 27300 | 27600 | 27900 |
| `tA` | `B1` | 28800 | absent | 29100 | 29400 | 29700 |
| `tC` | `B3` | 32400 | 32700 | absent | 33000 | absent |

  If `tC` is removed from the fixture, every trip has four `schedTimes`, for
  S1, S2, S3, S4: the SX row has no time in any trip and is removed.

#### AT-IPC-050 — Order of schedules
- Covers: IPC-274
- Source: derived
- Given three schedules for a route: (`WK`, direction `1`) with 3 trips,
  (`SAT`, direction `0`) with 1 trip, (`WK`, direction `0`) with 3 trips
- When they are sorted
- Then the order is (`WK`, `0`), (`WK`, `1`), (`SAT`, `0`): the same service
  sorts by direction, and the service with more trips sorts first.

#### AT-IPC-051 — Service identifiers come from calendar rows only
- Covers: IPC-110, IPC-111, IPC-281
- Source: derived
- Given calendar rows for service `WK` (Monday to Friday, 2016-06-01 to
  2016-12-31) and service `SAT` (Saturday only, same dates), and a service
  `EVENT` that exists only as a calendar-date addition for 2016-06-20
- When a client calls, at `T0`, `Config.getServiceIds()`,
  `getCurrentServiceIds()`, `getAllCalendars()` and `getCurrentCalendars()`
- Then `getServiceIds()` contains exactly `WK` and `SAT`, in the stored order
  of the calendar rows; `getCurrentServiceIds()` = [`WK`] (not `EVENT`,
  although it runs today); `getAllCalendars()` has two entries, the one for
  `WK` having `monday` … `friday` true, `saturday` and `sunday` false,
  `startDate` = `06-01-2016` and `endDate` = `12-31-2016`;
  `getCurrentCalendars()` has only the `WK` entry.

#### AT-IPC-052 — Block, trip and trip pattern values
- Covers: IPC-104, IPC-260, IPC-261, IPC-262, IPC-263, IPC-264
- Source: derived
- Given the fixture of AT-IPC-049
- When a client calls `Config.getBlock("B1", "WK")`
- Then the result has `id` = `B1`, `serviceId` = `WK`, and `trips` = [`tA`,
  `tZ`] in block order; `routeSummaries` has one entry for `r1` and one for
  `r2`, in either order. The `tA` entry has `routeId` = `r1`, `routeShortName`
  = `1`, `blockId` = `B1`, `serviceId` = `WK`, `noSchedule` = false; four
  `scheduleTimes` whose `stopId` are S1, S2, S3, S4, of which the first three
  have `arrivalTime` absent and `departureTime` = 28800, 29100, 29400
  respectively, and the last has `arrivalTime` = 29700 and `departureTime`
  absent (GTFS-157 of `04-gtfs-import.md`: equal arrival and departure times
  are stored as a departure only, except at the last stop of the trip, where
  they are stored as an arrival only); and a
  `tripPattern` with `id` = `tp1a`, `headsign` = `Downtown`, `directionId` =
  `0`, `routeId` = `r1` and four `stopPaths` whose `stopId` are S1, S2, S3,
  S4 in order.

#### AT-IPC-053 — Location of the next predicted vehicle
- Covers: IPC-242
- Source: derived
- Given the prediction store holds under (`1`, `S3`) one group with
  predictions (v2, 60000), (v1, 120000), and the snapshot of `v2` has
  `avl.latitude` = 38.95 and `avl.longitude` = −77.44
- When a client calls `Config.getRoute("1", absent, "S3", absent)` and
  `Config.getRoute("1", absent, absent, absent)`
- Then the first result has `locationOfNextPredictedVehicle` within 0.00001
  degrees of (38.95, −77.44); the second has it absent. If the group has no
  predictions the first result also has it absent.

#### AT-IPC-054 — Trip identifier list
- Covers: IPC-113
- Source: derived
- Given the fixture of AT-IPC-049
- When a client calls `Config.getTripIds()`
- Then the result, as a set, is {`tA`, `tB`, `tC`, `tZ`}.

#### AT-IPC-055 — Current services shortly after midnight
- Covers: IPC-115, IPC-104, IPC-106, IPC-111
- Source: derived
- Given agency time zone `America/New_York`, which is also the Core process's
  default time zone;
  `transitclock.service.minutesIntoMorningToIncludePreviousServiceIds` = 240
  (14 400 s); calendar rows for service `WK` (Monday to Friday) and service
  `SAT` (Saturday only), in that stored order, both valid from 2016-06-01 to
  2016-12-31, and no calendar-date exceptions; block `B1` exists only in service
  `WK`; trip `t100` with short name `100` belongs to service `WK`
- When a client calls `Config.getCurrentServiceIds()`,
  `Config.getBlock("B1", absent)` and `Config.getTrip("100")` at each system
  time (all on Saturday 25 June 2016; Friday's service is `WK`)
- Then

| System time (epoch ms) | Local time | Seconds into day | `getCurrentServiceIds()` | `getBlock("B1", absent)` | `getTrip("100")` |
|---|---|---|---|---|---|
| 1466834400000 | 02:00:00 | 7200 | `SAT` and `WK`, as a set | the `WK` block | `t100` |
| 1466841600000 | 04:00:00 | 14 400 | `SAT` and `WK`, as a set (14 400 is not greater than 14 400) | the `WK` block | `t100` |
| 1466841601000 | 04:00:01 | 14 401 | [`SAT`] | absent | absent |

### Commands

#### AT-IPC-060 — Converting a pushed report
- Covers: IPC-150, IPC-151
- Source: derived
- Given an `IpcAvl` with `vehicleId` = `v9`, `time` = 1466437800000,
  `latitude` = 38.953562, `longitude` = −77.447485, `speed` = NaN, `heading` =
  NaN, `source` = `MyCustomFeedName`, `assignmentId` = `SE-08`,
  `assignmentType` = `BLOCK_ID`, `driverId` = `d1`, `licensePlate` = `ABC123`,
  `passengerCount` = 12
- When a client calls `Commands.pushAvl` with it
- Then the call returns absent, and the vehicle report queued for processing
  has `vehicleId` = `v9`, time 1466437800000, latitude within 0.00001 of
  38.953562, longitude within 0.00001 of −77.447485, no speed, no heading,
  `source` = `MyCustomFe` (10 characters), `assignmentId` = `SE-08`,
  `assignmentType` = `BLOCK_ID`, and no driver, licence plate or passenger
  count.

#### AT-IPC-061 — Pushing a report does not wait for or report its outcome
- Covers: IPC-150
- Source: derived
- Given a running Core
- When a client calls `Commands.pushAvl` with a report whose `assignmentId`
  names a block that does not exist
- Then the call returns absent without error; the report is processed later
  like a report from any feed.

#### AT-IPC-062 — Cancelling and re-enabling a trip
- Covers: IPC-153
- Source: derived
- Given vehicle `v1` is matched to scheduled trip `t100` and has predictions
  in the prediction store, and no vehicle is matched to trip `t999`
- When a client calls `Commands.cancelTrip("t100", absent)`, then
  `Commands.reenableTrip("t100", absent)`, then
  `Commands.cancelTrip("t999", absent)`
- Then the first call returns absent, after which `Vehicles.getGtfsRealtime()`
  shows `v1` with `isCanceled` = true and every prediction of `v1` returned by
  `Predictions.getAllPredictions` has `isCanceled` = true; the second returns
  absent, after which both are false; the third returns the string
  `TripId id is not currently available` and changes nothing.

#### AT-IPC-063 — Making a vehicle unpredictable
- Covers: IPC-152
- Source: derived
- Given vehicle `v1` is predictable on trip `t100` of block `B1` and has
  predictions for stops S2 and S3
- When a client calls `Commands.setVehicleUnpredictable("v1")` twice
- Then after the first call `Vehicles.getComplete("v1")` has `predictable` =
  false and `tripId` and `blockId` absent; no group returned by
  `Predictions.getAllPredictions(3600)` contains a prediction with `vehicleId`
  = `v1`; and one vehicle event was recorded for `v1` with description
  `Command called to make vehicleId unpredicable. `, `predictable` = false and
  `becameUnpredictable` = true. The second call, made after the system time has
  advanced by 1 s, records another event with `becameUnpredictable` = false. (At
  the same millisecond its key would equal the first event's, and it would be
  lost.)

### CacheQuery, HoldingTime, PredictionAnalysis, ServerStatus

#### AT-IPC-070 — Trip history look-up by parameter combination
- Covers: IPC-171
- Source: derived
- Given the trip history cache holds, for trip `t100` on 2016-06-20 with start
  time 28800, events at 08:00:00, 08:05:00 and 08:10:00 local time, and for
  trip `t100` on 2016-06-19 with start time 28800 one event at 08:00:30
- When a client calls `CacheQuery.getTripArrivalDepartures`
- Then with (`t100`, 2016-06-20, 28800) the result is the three events of the
  20th in the order 08:10:00, 08:05:00, 08:00:00 (latest first). A
  reimplementation that follows the SHOULD of IPC-171 returns the same for
  (`t100`, 2016-06-20, absent); four events, latest first, for (`t100`,
  absent, absent); three for (absent, 2016-06-20, absent); and none for
  (absent, absent, 28800) and (absent, absent, absent). (In Java the second, third
  and fourth look-ups fail with either Ehcache variant, and the first succeeds
  only with the `scheduled` variant; the last two return an empty list.)

#### AT-IPC-071 — Historical average for a missing entry
- Covers: IPC-172, IPC-287
- Source: derived
- Given the schedule-based historical average cache has no entry for trip
  `t100`, stop path index 2
- When a client calls `CacheQuery.getHistoricalAverage("t100", 2)`
- Then the result is not absent and has `count` = 0 and `average` = 0.0.

#### AT-IPC-072 — Holding time look-up
- Covers: IPC-190, IPC-286
- Source: derived
- Given the holding time cache has an entry for (stop `S2`, vehicle `v1`, trip
  `t100`), and `v1`'s current snapshot has `tripId` = `t100`; vehicle `u1` is
  unassigned
- When a client makes each call
- Then `HoldingTime.getHoldTime("S2", "v1", "t100")` and
  `getHoldTime("S2", "v1")` both return that entry, with `stopId` = `S2`,
  `vehicleId` = `v1`, `tripId` = `t100`; `getHoldTime("S3", "v1")` returns
  absent (no entry); `getHoldTime("S2", "u1")` returns absent (no trip to
  substitute); `getHoldTime("S2", "nope")` returns absent;
  `getHoldTime(absent, "v1")` returns absent;
  `getHoldTime("S2", absent, "t100")` returns absent. For
  `getHoldTime("S2", absent)` and `getHoldTime("S2", absent, absent)` the Java
  system fails with an internal error (Quirk under IPC-190) and a
  reimplementation following the SHOULD returns absent.
- Note: the results for the calls that reach the holding-time cache are the
  required ones. In a running Java Core that cache cannot be created once a
  history cache has been used, which happens during start-up, so those calls
  fail with a transport error (second Quirk under IPC-190); the Java rows can
  be reproduced only with the server object on its own.

#### AT-IPC-073 — Cached stop-path predictions filter on algorithm and ignore dates
- Covers: IPC-201, IPC-289
- Source: derived
- Given the stop-path prediction cache holds, under the travel-time key
  (`t100`, 2), two predictions: one with `algorithm` = `KALMAN` created at
  `T0` − 60 000 and one with `algorithm` = `LAST VEHICLE` created at `T0` −
  30 000
- When a client calls `PredictionAnalysis.getCachedTravelTimePredictions`
- Then with (`t100`, 2, absent, absent, absent) the result is both; with
  `algorithm` = `KALMAN` it is the first only; with `algorithm` = empty string
  it is both; with `startdate` = `T0` and `enddate` = `T0` + 1 (an interval
  containing neither) it is still both; with (`t100`, 3, …) it is an empty
  list.
- Note: these are the required results. The Java system cannot reach this
  state: its stop-path prediction cache cannot be created, so every call
  fails with a transport error (Quirk under IPC-201).

#### AT-IPC-074 — Monitor summary string
- Covers: IPC-210, IPC-211, IPC-212, IPC-290
- Source: derived
- Given `transitclock.enableSystemMonitoring` is unset, and of the four
  monitors only the AVL feed monitor and the database queue monitor currently
  report a problem, with messages `M1` and `M3` (the active blocks monitor
  never reports one, OPS-022)
- When a client calls `ServerStatus.monitor()` and `ServerStatus.get()`
- Then `monitor()` returns the string ` M1 M3` (each message preceded by one
  space); `get()` returns four monitor results in the order AVL feed,
  predictability, database queue, active blocks, each with a non-absent
  `stats` map. When no monitor reports a problem `monitor()` returns absent.

#### AT-IPC-075 — Recorded arrival/departure carries block, trip, stop and direction
- Covers: IPC-285, IPC-170
- Source: existing test `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/ArrivalDepartureBehaviorTest.java` `generatedRecordsCarryCorrectBlockAndTripMetadata()`
- Fixture: the WMATA route 5A fixture of the pipeline tests (see
  `15-end-to-end-acceptance.md`); trip `868588900` of block `SE-08` is
  scheduled at stop `14253` (sequence 1) at 11:55:00 and at stop `13056`
  (sequence 4) at 12:03:00
- Given Core has processed, for vehicle `v-ad-meta` assigned to block `SE-08`
  by block identifier, a report at stop `14253` (38.953562, −77.447485) at
  2016-06-20 11:50:00 `America/New_York` (1466437800000) or later, and a second
  report eight minutes later at stop `13056` (38.951704, −77.383009)
- When the stop history for stop `14253` on that day is read
- Then it contains an event for `v-ad-meta` with `blockId` = `SE-08`, `stopId`
  = `14253`, `tripId` = `868588900` and `directionId` = `0`. (In the Java
  system `routeId`, `routeShortName` and `serviceId` of that event are absent
  after the cache round trip; the test deliberately does not assert them.)

#### AT-IPC-076 — Server time
- Covers: IPC-213, IPC-005
- Source: derived
- Given Core is replaying recorded data, the most recent report it processed has
  time 1466437800000, and the wall clock reads 1466524200000 (one day later)
- When a client calls `ServerStatus.getCurrentServerTime()`
- Then the result is the instant 1466437800000, not the wall clock.

#### AT-IPC-077 — Unimplemented and failing cache operations
- Covers: IPC-173, IPC-174, IPC-175, IPC-288
- Source: derived
- Given a running Core with default cache configuration, a Kalman error cache
  entry for (`t100`, 2) and none for (`t100`, 3)
- When a client calls each operation
- Then `CacheQuery.entriesInCache("anything")` returns −1;
  `getFrequencyBasedHistoricalAverageCacheKeys()` returns an absent list;
  `getKalmanErrorValue("t100", 2)` returns the stored error value. For
  `getKalmanErrorValue("t100", 3)` the Java system fails with an internal
  error and a reimplementation following the SHOULD returns absent. For
  `getKalmanErrorCacheKeys()` the Java system fails with an internal error and
  a reimplementation following IPC-174 returns a list containing the key
  (`tripId` = `t100`, `stopPathIndex` = 2).

#### AT-IPC-078 — Recorded stop-path predictions are filtered by the given parameters
- Covers: IPC-200, IPC-289
- Source: derived
- Given the stored stop-path predictions are these three rows: (trip `t100`,
  stop path 2, algorithm `KALMAN`, created `T0` − 60 000), (trip `t100`, stop
  path 2, algorithm `LAST VEHICLE`, created `T0` − 30 000), (trip `t200`, stop
  path 0, algorithm `KALMAN`, created `T0` − 10 000)
- When a client calls
  `PredictionAnalysis.getRecordedTravelTimePredictions(tripId, stopPathIndex, startdate, enddate, algorithm)`
- Then, comparing results as sets:

| Arguments | Rows returned |
|---|---|
| all absent | all three |
| `t100`, 2, absent, absent, absent | the first two |
| `t100`, 2, absent, absent, `KALMAN` | the first |
| `t100`, 2, absent, absent, empty string | the first two |
| absent, absent, `T0` − 30 000, absent, absent | the third only — the bound is strict, so the row created exactly at `T0` − 30 000 is excluded |
| absent, absent, absent, `T0` − 30 000, absent | the first only |

### Transport and command line client

#### AT-IPC-090 — Vehicles service round trip with no vehicles
- Covers: IPC-300, IPC-301, IPC-304, IPC-050
- Source: existing test `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/rmi/RmiSmokeTest.java` `vehiclesInterfaceRoundTrip()`
- Fixture: the WMATA route 5A fixture; the eight services started for the
  configured agency; no vehicle report processed. Client and Core run in one
  process on one host; the `WebAgencies` table has **no row** for the agency
  and `transitclock.rmi.rmiHost` is not set, so the client finds Core through
  the local-host rule of IPC-304
- Given the fixture
- When a client obtains the Vehicles service for the agency and calls
  `Vehicles.get()`
- Then the service object is not absent, the call does not fail, and the
  result is a collection (not absent).

#### AT-IPC-091 — Predictions service round trip
- Covers: IPC-304, IPC-028
- Source: existing test `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/rmi/RmiSmokeTest.java` `predictionsInterfaceRoundTrip()`
- Fixture: as AT-IPC-090
- Given the fixture
- When a client obtains the Predictions service and calls
  `Predictions.getAllPredictions(60)`
- Then the service object is not absent and the result is a list (not absent).

#### AT-IPC-092 — Config service round trip
- Covers: IPC-304, IPC-109, IPC-291
- Source: existing test `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/rmi/RmiSmokeTest.java` `configInterfaceRoundTrip()`
- Fixture: as AT-IPC-090
- Given the fixture
- When a client obtains the Config service and calls `Config.getAgencies()`
- Then the service object is not absent and the result is not empty.

#### AT-IPC-093 — Commands service can be obtained
- Covers: IPC-304
- Source: existing test `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/rmi/RmiSmokeTest.java` `commandsInterfaceRoundTrip()`
- Fixture: as AT-IPC-090
- Given the fixture
- When a client obtains the Commands service for the agency
- Then the service object is not absent.

#### AT-IPC-094 — Published names
- Covers: IPC-001, IPC-300, IPC-301
- Source: derived
- Given a Core started for agency `demo`
- When the registry on `transitclock.rmi.rmiPort` is listed
- Then it contains exactly these eight names for the agency:
  `demo-PredictionsInterface`, `demo-VehiclesInterface`,
  `demo-ConfigInterface`, `demo-ServerStatusInterface`,
  `demo-CommandsInterface`, `demo-CacheQueryInterface`,
  `demo-PredictionAnalysisInterface`, `demo-HoldingTimeInterface`.

#### AT-IPC-095 — Concurrency cap rejects the excess call at once
- Covers: IPC-308, IPC-310
- Source: derived
- Given `transitclock.usage.maxRmiCalls` = 2 in the client process, and two
  calls to agency `demo` in progress (Core is not answering yet)
- When a third call, `Predictions.getAllPredictions(60)` for agency `demo`, is
  made, and a call for another agency `other` is made
- Then the third call fails immediately, without contacting Core, with the
  message `Reached MAX_CURRENT_CALLS_PER_PROJECT=2 of concurrent RMI calls when calling remote method PredictionsInterface.getAllPredictions() for project demo so throwing exception.`;
  the monitoring counters for `demo` show 2 in progress and 3 started; the
  call for `other` is not rejected.

#### AT-IPC-096 — Core unreachable
- Covers: IPC-307, IPC-309, IPC-004
- Source: derived
- Given a client holds a service object for agency `demo`,
  `transitclock.rmi.timeoutSec` = 4, and the Core for `demo` has been stopped
- When the client calls `Vehicles.get()`
- Then the call fails with an "unavailable" error after at most about 8
  seconds, and no more than two attempts were sent to Core; the client process
  and calls for other agencies are unaffected. When Core is started again on
  the same host, the next call succeeds without restarting the client (in the
  Java system its first attempt fails on the stale reference and the retry
  succeeds).
- Java detail (not required of a reimplementation; Quirk under IPC-309): when
  the registry ran inside the stopped Core, exactly **one** attempt is made
  and the error is the registry look-up's own, with no "Gave up" text; when
  the registry runs in another process and still lists the name, exactly two
  attempts are made and the error message begins
  `Remote method VehiclesInterface.get() for agency demo encountered exception.`
  and contains `Gave up after second attempt.`

#### AT-IPC-097 — Application errors are not retried
- Covers: IPC-309, IPC-004
- Source: derived
- Given a running Core with fixture F1
- When a client calls `Predictions.get("zzz", "S2", 3)` through the transport
- Then the client receives an invalid-argument error with message
  `Route zzz not valid`, and Core received the call exactly once.

#### AT-IPC-099 — A restarted registry learns the names again
- Covers: IPC-302, IPC-303
- Source: derived
- Given two Cores, for agencies `a1` and `a2`, on one host with different
  values of `transitclock.rmi.secondaryRmiPort`; the registry on
  `transitclock.rmi.rmiPort` was created by the Core of `a1`
- When the Core of `a1` is stopped
- Then within about 30 seconds the Core of `a2` has created a registry on the
  same port and published its eight names in it, and a client's next call for
  `a2` succeeds, at worst after one failed attempt that the retry of IPC-309
  hides.

#### AT-IPC-100 — Clients follow an agency to a new host
- Covers: IPC-304, IPC-305, IPC-306
- Source: derived
- Given `transitclock.rmi.rmiHost` is unset, the `WebAgencies` row for `demo`
  names host `h1`, and a client process has been calling the Core on `h1`
- When the Core on `h1` is stopped, a Core for `demo` is started on host `h2`,
  and the row's `hostName` is changed to `h2`
- Then once more than 30 seconds have passed since the client last read the
  table, a call for `demo` succeeds against `h2` without restarting the
  client: the first attempt fails, the reconnect re-reads the row, and the
  retry reaches `h2`. A call made within those 30 seconds still uses `h1` and
  fails.
- And given an agency `other` that has no row, whose Core runs on host `h3`,
  and no registry on the client's own host publishes names for `other`: a
  request for `other` yields no service object (in the Java system the
  look-up goes to the local host and fails there); after a row naming `h3` is
  added, the first request made more than 30 seconds after the client last
  read the table obtains the service and succeeds.

#### AT-IPC-098 — RmiQuery command dispatch
- Covers: IPC-340, IPC-341
- Source: derived
- Given a running Core for agency `demo` with fixture F1
- When `RmiQuery` is run with each argument list
- Then it makes the call shown

| Arguments | Call or outcome |
|---|---|
| `-a demo -c preds -s S2` | `Predictions.get(absent, "S2", 3)` |
| `-a demo -c preds -r 1 -s S2` | `Predictions.get("1", "S2", 3)` |
| `-a demo -c preds -r 1 -s S2 -r 2 -s S1` | `Predictions.get([("1","S2"), ("2","S1")], 3)` |
| `-a demo -c preds -lat 38.9 -lon -77.4` | `Predictions.get((38.9, −77.4), 1500.0, 3)` |
| `-a demo -c preds` | prints `Error: must specify stop(s) to get predictions.` on standard error |
| `-a demo -c vehicles` | `Vehicles.getComplete()` |
| `-a demo -c vehicles -v v1` | `Vehicles.getComplete("v1")` |
| `-a demo -c vehicles -v v1 -v v2` | `Vehicles.getComplete(["v1", "v2"])` |
| `-a demo -c vehicles -r 1` | `Vehicles.getCompleteForRoute("1")` |
| `-a demo -c config -blockId B1 -serviceId WK` | `Config.getBlock("B1", "WK")` |
| `-a demo -c config -tripId t100` | `Config.getTrip("t100")` |
| `-a demo -c config -r 1` | `Config.getTripPatterns("1")` |
| `-a demo -c activeBlocks -r r1` | `Vehicles.getActiveBlocks(["r1"], 0)` |
| `-a demo -c resetVehicle -v v1 -v v2` | `Commands.setVehicleUnpredictable("v1")` then `("v2")` |
| `-a demo -c bogus` | prints `Command "bogus" is not valid.` and the usage text; exit status 0 |
| `-c preds -s S2` (no `-a`) | prints the usage text; exit status 0 |

The exit status 0 of the last two rows is Java's; an implementation that
follows IPC-341 exits with a non-zero status there.

#### AT-IPC-101 — A trip with an untimed stop
- Covers: IPC-262, IPC-273
- Source: derived; the Java system fails on every call of this test (Quirk under
  IPC-262), so the values are the required behaviour, not Java's
- Given trip `t1` with stops S1 (08:00:00), S2 (08:05:00), S3 (no times) and S4
  (08:20:00), and no other trip on its route
- When a client calls `Config.getTrip("t1")`
- Then the result has four schedule times, and the third has `stopId` = S3 with
  `arrivalTime` and `departureTime` absent
- And `Config.getSchedules` for the route gives `t1` the stops S1, S2 and S4
- And when a second trip `t2` of the same service and direction has times at all
  four stops, both trips have the stops S1, S2, S3 and S4, and `timeOfDay` of `t1`
  at S3 is absent

## 7. Open questions

**Unverified** items, to settle against the running Java system or with the
project owner:

1. **Sorting with inconsistent comparators (IPC-033, IPC-074, IPC-271,
   IPC-274).** The comparators for location results, for active blocks with an
   unknown route order, for the trips of a schedule, and for schedules are not consistent orderings. Java's list sort can
   raise "Comparison method violates its general contract" for such
   comparators, but only for some inputs of 32 or more elements. Whether
   production deployments ever hit this, and therefore whether any client
   relies on a particular order for the ambiguous cases, is not established.
   The requirements leave those orders undefined, except that IPC-074 fixes
   the order of unknown entries for a reimplementation.
2. **Reachability of the placeholder failures (IPC-026).** Reading the code,
   `Predictions.get(absent, stop, n)` and a request by stop code fail with
   invalid argument whenever no group for the stop exists yet (for example
   just after Core starts). It is not established whether Core, in normal
   operation, creates groups for every route and stop early enough that
   clients never see this, or whether REST clients do see intermittent errors.
3. **Empty stored groups.** A stored group stays in the prediction store after
   its last prediction is removed. Whether the generator ever deletes groups
   (which decides how often the placeholder path of IPC-021 step 8 runs) is
   specified in `08-prediction-generation.md`, not here; this section assumes
   they persist until Core restarts.
4. **`Config.getTripPatterns` order (IPC-107) and the non-UI shape order
   (IPC-248).** Both use "the order Core holds the trip patterns of a route",
   which is the order they were read from the database; whether that order is
   stable across restarts is specified, if at all, in
   `01-domain-model-and-schema.md`.
5. **Client factory behaviour after a failed first connection (IPC-306).** The
   factories store whatever the connection attempt returned and test for
   "absent" on the next request, so a failed attempt is retried on every
   request. They use an unsynchronized map; under concurrent first requests
   two service objects may be created for one agency. The consequence
   (duplicate counters are not possible, since counters are keyed by agency)
   appears harmless but was not exercised.
6. **Exact text of the "Gave up" error (IPC-309).** The message embeds the
   underlying Java exception texts, which differ by failure cause and JVM
   version. Only the fixed parts given in IPC-309 are stable. The four
   outcomes in the Quirk under IPC-309 were observed against a live registry.

Items in scope that this section deliberately does not turn into
requirements: the Java serialization proxies and version numbers of the DTOs
(see the Porting note "do not reproduce Java serialization"); the debug text
form (`toString`) of each DTO, which only `RmiQuery` prints; and the `Hello`
test service (IPC-311).

