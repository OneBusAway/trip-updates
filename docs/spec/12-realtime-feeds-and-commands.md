# 12 — Real-time feeds and commands

> **Tie-breaker.** Where this section and the Java code disagree, the Java code
> decides, except where the section states a departure on purpose. See
> [00-conventions.md](00-conventions.md#the-tie-breaker-the-java-decides).

## 1. Scope

This section specifies the machine-to-machine interfaces through which
real-time data leaves and enters a running TransitClock:

- the **GTFS-realtime TripUpdates feed** — the primary product of this fork;
- the **GTFS-realtime VehiclePositions feed**;
- the in-process **feed cache** that sits in front of both;
- the **SIRI** VehicleMonitoring and StopMonitoring outputs;
- the **Commands API** (`pushAvl`, `resetVehicle`, `cancelTrip`,
  `reenableTrip`), which is an input path into Core;
- the **Cache API**, a set of diagnostic read-outs of Core's internal caches;
- one stand-alone legacy GTFS-realtime writer.

Derived from (paths starting `api/` are in module `transitclockApi`, all others
in module `transitclock`):

| Area | Java source |
|---|---|
| GTFS-realtime endpoints | `api/rootResources/GtfsRealtimeApi.java`; response headers added to every response: `servlet/swagger/ApiOriginFilter.java` and its mapping in `transitclockApi/src/main/webapp/WEB-INF/web.xml` |
| GTFS-realtime builders | `api/gtfsRealtime/GtfsRtTripFeed.java`, `GtfsRtVehicleFeed.java`, `DataCache.java`; `api/data/IpcPredictionComparator.java`; `api/utils/AgencyTimezoneCache.java`; `feed/gtfsRt/OctalDecoder.java` |
| Data read from Core | `ipc/data/IpcPrediction.java`, `IpcPredictionsForRouteStopDest.java`, `IpcVehicle.java`, `IpcVehicleGtfsRealtime.java`, `IpcVehicleComplete.java`; `ipc/servers/PredictionsServer.java` `getAllPredictions()`; `ipc/servers/VehiclesServer.java` `getGtfsRealtime()`; `core/dataCache/PredictionDataCache.java`, `VehicleDataCache.java` |
| SIRI | `api/rootResources/SiriApi.java`, `api/data/siri/*` |
| Commands | `api/rootResources/CommandsApi.java`, `api/rootResources/DateTimeParam.java`, `api/data/ApiCommandAck.java`, `ipc/servers/CommandsServer.java` |
| Cache API | `api/rootResources/CacheApi.java`, `api/rootResources/DateParam.java`, `api/data/ApiCacheDetails.java`, `ApiKalmanErrorCacheKey(s).java`, `ApiHistoricalAverage*.java`, `ApiHoldingTime*.java`, `ApiPredictionForStopPath.java`, `ApiPredictionsForStopPath.java`, `ApiArrivalDeparture(s).java`, `ipc/servers/CacheQueryServer.java` |
| Legacy writer | `worldbank/gtfsRtExample/*` |
| Tests transcribed | `transitclockApi/src/test/java/org/transitclock/api/gtfsRealtime/*`, `.../api/rootResources/{GtfsRealtimeApiResourceTest,CommandsApiSmokeTest,CacheApiSmokeTest,SiriApiSmokeTest}.java`, fixtures in `transitclockApi/src/test/resources/gtfsrt/` |

Left to other sections:

- The URL scheme, API-key validation, usage limiting, the `format`/`Accept`
  negotiation for JSON and XML, the JSON conventions of the XML-annotated
  response classes, and the error response format: `11-rest-api.md`. This
  section only states where an endpoint deviates.
- How predictions are computed, including when a prediction is an arrival or a
  departure, wait-stop handling, the "delayed" and "late so uncertain" flags,
  and schedule-based predictions: `08-prediction-generation.md`.
- The service operations (`getAllPredictions`, `getGtfsRealtime`, `pushAvl`,
  …) as Core-side contracts: `10-service-interfaces.md`.
- What happens to an AVL report after it enters the AVL pipeline, and the
  GTFS-realtime *reader*: `05-avl-ingestion.md`.
- The GTFS-realtime reader used for prediction-accuracy comparison
  (`core/predAccuracy/gtfsrt/*`): `09-travel-times-and-prediction-accuracy.md`.

A repository-wide search for `FeedMessage.newBuilder` finds exactly three
GTFS-realtime producers: `GtfsRtTripFeed`, `GtfsRtVehicleFeed`, and
`worldbank/gtfsRtExample/GtfsRealtimeExample`. Nothing under `custom/**`
produces GTFS-realtime.

## 2. Concepts

**Core and the API server.** In the Java system the feeds are built in the web
tier (`transitclockApi`, a servlet application) from data it fetches from the
Core process over RMI. Two clocks and two sets of configuration are therefore
involved: Core's and the API server's. Where it matters, the requirements say
which one is used. *API clock* means the wall clock of the process that builds
the feed; *Core time* means Core's system time, which equals wall-clock time in
live operation but follows the AVL data in playback mode (see
`02-configuration-and-runtime.md`).

**Agency time zone.** The time zone of the first agency in Core's GTFS
configuration. The API server fetches it once per agency ID and caches it for
the life of the process.

**Prediction.** One predicted arrival *or* departure of one vehicle at one stop
of one trip. Core never produces both an arrival and a departure prediction for
the same stop visit. The feed reads these fields of a prediction:

| Field | Type | Meaning |
|---|---|---|
| `vehicleId` | string, never null | Vehicle the prediction is for. For a schedule-based prediction this is the synthetic ID `block_<blockId>_schedBasedVehicle`. |
| `routeId` | string | GTFS `route_id` of the trip. |
| `tripId` | string, never null | GTFS `trip_id`. |
| `stopId` | string | GTFS `stop_id`. |
| `gtfsStopSeq` | int32 | GTFS `stop_sequence` of the stop within the trip. |
| `predictionTime` | epoch ms | The predicted time to show to riders. |
| `isArrival` | bool | True for an arrival prediction, false for a departure prediction. |
| `avlTime` | epoch ms | Time of the AVL report the prediction was generated from. |
| `tripStartEpochTime` | epoch ms | Start of the trip as an absolute time; see FEED-033. |
| `freqStartTime` | epoch ms, or a value ≤ 0 for "none" | For a no-schedule trip, the time the vehicle started (or is predicted to start) this run of the trip. Core uses −1 for "none"; the feed treats any value ≤ 0 as "none". |
| `isTripUnscheduled` | bool | True when the trip is a no-schedule trip that is not an exact-times headway trip. |
| `schedBasedPred` | bool | True when the prediction comes from a schedule-based vehicle. |
| `isDelayed` | bool | True when the vehicle is not making forward progress. |
| `lateAndSubsequentTripSoMarkAsUncertain` | bool | True when the vehicle is very late and the prediction is for a later trip of its block. |
| `isCanceled` | bool | Copy of the vehicle's cancellation flag at the time the prediction was generated. |
| `delay` | int32 or null | The vehicle's schedule deviation at the AVL time: (AVL report time − scheduled time) in whole seconds, truncated toward zero; positive = late, negative = early. |

**Prediction list.** Core holds predictions in lists, one per
(route short name, stop, headsign), each sorted by ascending `predictionTime`.

**GTFS-realtime vehicle record.** Core's per-vehicle snapshot, replaced each
time the vehicle's state changes. The VehiclePositions feed reads:

| Field | Type | Meaning |
|---|---|---|
| `id` | string | Vehicle ID from the AVL report. |
| `licensePlate` | string or null | From the AVL report. |
| `latitude`, `longitude` | float32 | From the last AVL report, narrowed from float64. |
| `speed` | float32, NaN = none | From the last AVL report, m/s. |
| `heading` | float32, NaN = none | Core's best heading, as MATCH-357 (`06-matching.md`) defines it. Degrees clockwise from north. |
| `gpsTime` | epoch ms | Time of the last AVL report. |
| `routeId`, `tripId` | string or null | Null when the vehicle has no match. |
| `tripStartEpochTime` | epoch ms | As for a prediction; 0 when the vehicle has no match. |
| `freqStartTime` | epoch ms, 0 = none | As for a prediction. |
| `isTripUnscheduled`, `isCanceled` | bool | As for a prediction; false when the vehicle has no match. |
| `predictable` | bool | True when Core is currently generating predictions for the vehicle. |
| `atStop` | bool | True when the vehicle's match is at a stop. |
| `atOrNextStopId` | string or null | The stop the vehicle is at, or else the stop at the end of the stop path it is on. Null when the vehicle has no match. |
| `atOrNextGtfsStopSeq` | int32 or null | GTFS `stop_sequence` of that stop. |

**Schedule-based vehicle.** A synthetic vehicle that Core creates for a block
that is about to start (or has started) with no real vehicle assigned, so that
riders see schedule times as predictions. It has a fabricated AVL report whose
time is the block's scheduled start. See `08-prediction-generation.md`.

**No-schedule trip.** A trip defined by GTFS `frequencies.txt` without exact
times, rather than by fixed stop times (see `04-gtfs-import.md`). A vehicle runs such a trip
repeatedly; each run is distinguished by its `freqStartTime`.

**Wait stop.** A stop where the vehicle is expected to wait for its scheduled
departure time (normally the first stop of a trip). See
`08-prediction-generation.md`.

**Feed build.** One execution of the algorithm that turns Core's current
predictions (or vehicles) into a `FeedMessage`. Several HTTP responses can
carry the result of the same build because of the feed cache.

## 3. Requirements

Requirement numbers are grouped by topic and are not contiguous; the gaps are
intentional and leave room for additions. A range such as "FEED-030 to
FEED-046" means the requirements that exist within it.

### 3.1 GTFS-realtime schema and wire encoding

**[FEED-001]** (Core) Both feeds MUST be `transit_realtime.FeedMessage`
messages as defined by the GTFS-realtime protocol-buffer schema. The Java
system is compiled against `com.google.transit:gtfs-realtime-bindings:0.0.4`
(February 2015; proto2; generated for protobuf-java 2.6.1). A reimplementation
MAY use newer bindings, because the wire format is backward compatible, but
MUST populate only the fields this section names. The messages and fields that
exist in the 0.0.4 schema are:

| Message | Fields (field number) |
|---|---|
| `FeedMessage` | `header` (1), `entity` (2, repeated) |
| `FeedHeader` | `gtfs_realtime_version` (1), `incrementality` (2: `FULL_DATASET`=0, `DIFFERENTIAL`=1), `timestamp` (3) |
| `FeedEntity` | `id` (1), `is_deleted` (2), `trip_update` (3), `vehicle` (4), `alert` (5) |
| `TripUpdate` | `trip` (1), `stop_time_update` (2, repeated), `vehicle` (3), `timestamp` (4), `delay` (5) |
| `TripUpdate.StopTimeUpdate` | `stop_sequence` (1), `arrival` (2), `departure` (3), `stop_id` (4), `schedule_relationship` (5: `SCHEDULED`=0, `SKIPPED`=1, `NO_DATA`=2) |
| `TripUpdate.StopTimeEvent` | `delay` (1), `time` (2), `uncertainty` (3) |
| `TripDescriptor` | `trip_id` (1), `start_time` (2), `start_date` (3), `schedule_relationship` (4: `SCHEDULED`=0, `ADDED`=1, `UNSCHEDULED`=2, `CANCELED`=3), `route_id` (5), `direction_id` (6) |
| `VehicleDescriptor` | `id` (1), `label` (2), `license_plate` (3) |
| `VehiclePosition` | `trip` (1), `position` (2), `current_stop_sequence` (3), `current_status` (4: `INCOMING_AT`=0, `STOPPED_AT`=1, `IN_TRANSIT_TO`=2), `timestamp` (5), `congestion_level` (6), `stop_id` (7), `vehicle` (8), `occupancy_status` (9) |
| `Position` | `latitude` (1), `longitude` (2), `bearing` (3), `odometer` (4), `speed` (5) |

Anything added to the GTFS-realtime schema after that release is unavailable
to the Java system and MUST NOT be assumed by consumers of this specification:
for example `StopTimeUpdate.stop_time_properties`,
`StopTimeUpdate.departure_occupancy_status`, `StopTimeEvent.scheduled_time`,
`TripUpdate.trip_properties`, `VehiclePosition.occupancy_percentage`,
`VehiclePosition.multi_carriage_details`, `VehicleDescriptor.wheelchair_accessible`,
the `TripDescriptor.ScheduleRelationship` values `REPLACEMENT`, `DUPLICATED`,
`DELETED` and `NEW`, and the `FeedEntity` kinds `shape`, `stop` and
`trip_modifications`.
*Source: `transitclock/pom.xml` dependency `gtfs-realtime-bindings` 0.0.4;
field lists read from the classes in that artifact.*

**[FEED-002]** (Core) Field presence is explicit (proto2 semantics). A field
that this section says is "set" MUST be present on the wire even when its value
equals the schema default: `incrementality: FULL_DATASET`,
`schedule_relationship: SCHEDULED` (on both `TripDescriptor` and
`StopTimeUpdate`) and `speed: 0` are all serialized. A field that this section
says is "not set" MUST be absent. Fields MUST be serialized in ascending
field-number order, with repeated elements in the order this section gives.
The golden fixtures (AT-FEED-020, AT-FEED-021) pin this byte for byte.
*Source: `GtfsRtTripFeed.createMessage()`, `GtfsRtVehicleFeed.createMessage()`;
`transitclockApi/src/test/resources/gtfsrt/*.pb`.*

> **Porting note.** With the Go protobuf runtime, generate the bindings from a
> proto2 `gtfs-realtime.proto` so that optional scalars are pointers and enums
> have presence. The Go marshaller already emits known fields in field-number
> order. Bindings generated from a proto3 rewrite of the schema would drop
> zero-valued fields and fail the fixture tests.

### 3.2 GTFS-realtime endpoints

**[FEED-003]** (Core) The API MUST serve, by HTTP GET under the agency-scoped
API root described in `11-rest-api.md` (`…/v1/key/{key}/agency/{agency}`):

| Path | Content |
|---|---|
| `/command/gtfs-rt/tripUpdates` | TripUpdates feed for the agency (3.3) |
| `/command/gtfs-rt/vehiclePositions` | VehiclePositions feed for the agency (3.4) |

Each response is the complete current data set for the agency. There are no
filtering parameters (no route, trip, stop or vehicle selection) and no paging.
*Source: `GtfsRealtimeApi.getGtfsRealtimeTripFeed()`,
`getGtfsRealtimeVehiclePositionsFeed()`.*

**[FEED-004]** (Core) Before building anything, both endpoints MUST apply the
standard request validation of `11-rest-api.md` (usage limiting, then API-key
check). An invalid key yields HTTP 401, as for every other endpoint.
*Source: `GtfsRealtimeApi` → `StandardParameters.validate()`.*

**[FEED-005]** (Core) The only parameter is the optional query parameter
`format`. When its value is exactly the lower-case string `human` the response
is the human-readable form (FEED-008); for every other value, or when it is
absent, the response is the binary form (FEED-007). The comparison is
case-sensitive: `format=HUMAN`, `format=json` and `format=xml` all yield the
binary form and are not errors. The JSON/XML `format` and `Accept` rules of
`11-rest-api.md` do not apply to these two endpoints.
*Source: `GtfsRealtimeApi` — `"human".equals(format)`.*

**[FEED-006]** (Core) A successful response MUST have status 200 and
`Content-Type: application/octet-stream` (binary form) or `Content-Type:
text/plain` (human form). Every response of these two endpoints — the 200
and every error response (401, 406, 500) — MUST carry the header
`Access-Control-Allow-Origin: *`, exactly once, and SHOULD carry, exactly
once each, `Access-Control-Allow-Methods: GET, POST, DELETE, PUT` and
`Access-Control-Allow-Headers: Content-Type`. These are the same headers,
with the same values, that every other response of the API server carries
(`11-rest-api.md`, API-014 and API-015); the feed endpoints are not an
exception. No `Cache-Control`, `ETag`, `Expires` or `Last-Modified` header is
sent.
*Source: `GtfsRealtimeApi` — `Response.ok(stream).type(mediaType)` (the
handler sets no header of its own); `servlet/swagger/ApiOriginFilter.java`
`doFilter()` with the `web.xml` filter-mapping `/*` (adds the three headers
to every response of the web application). Observed by running the packaged
web application in an embedded Tomcat: on the 200 (binary and human), 401,
406 and 500 responses of both feed endpoints each of the three headers
appeared exactly once.*

> **Quirk.** The existing resource tests (`GtfsRealtimeApiResourceTest`) run
> the resource class without the servlet filter, so they see no CORS header.
> That is an artefact of the test set-up, not the behaviour of the deployed
> system. Browser-based consumers of the feeds rely on the header.

> **Quirk.** Because the Java handler declares that it produces only
> `text/plain` and `application/octet-stream`, the JAX-RS runtime answers a
> request whose `Accept` header admits neither (for example
> `Accept: application/json`) with 406 before the handler runs (no key check
> is made). Requests with no `Accept` header or with `*/*` are unaffected.
> `Accept` never selects the form: `Accept: text/plain` without
> `format=human` still returns the binary form with `Content-Type:
> application/octet-stream`. A reimplementation MAY ignore `Accept` on these
> endpoints; it need not reproduce the 406.

**[FEED-007]** (Core) The binary form is the protocol-buffer serialization of
one `FeedMessage`, with no length prefix and no wrapper.
*Source: `GtfsRealtimeApi` — `message.writeTo(outputStream)`.*

**[FEED-008]** (Core) The human form is the protocol-buffer *text format*
of the same `FeedMessage` (the worked examples in 3.3 and 3.4 are in this
format), post-processed so that non-ASCII characters in string fields appear
as themselves rather than as octal escapes, and written as UTF-8. It is a
debugging aid; its exact whitespace and number formatting are not normative,
and consumers MUST NOT parse it.
*Source: `GtfsRealtimeApi` — `OctalDecoder.convertOctalEscapedString(message.toString())`.*

> **Quirk.** The Java implementation prints the message with protobuf-java's
> text formatter, which escapes every byte ≥ 0x7F as `\ooo` (three octal
> digits) and also escapes `"`, `'`, `\` and control characters as `\"`, `\'`,
> `\\`, `\n` and so on. It then replaces *every* backslash and the three bytes
> after it by the byte whose octal value those three characters spell, and
> decodes the result as UTF-8 (BMP characters only). That is correct for the
> octal escapes but corrupts the output when an ID contains a quote, a
> backslash or a control character: the two-character escape and the two
> characters after it are replaced by one meaningless byte, and if that byte
> happens to be zero the rest of the output is cut off.
> Two further cosmetic differences from other protobuf text printers: Java
> prints whole floats with a trailing `.0` (`bearing: 95.0`, where the C++ and
> Go printers give `bearing: 95`), and writes the bytes in the JVM default
> charset. A reimplementation SHOULD simply emit standard text format with
> UTF-8 strings unescaped; it need not copy the corruption.

**[FEED-009]** (Core) If the data for the feed cannot be obtained — the read
of the predictions (FEED-020) or of the vehicle records (FEED-070) fails with
a transport error, or no service connection exists for the agency ID (the
agency is unknown to the API server, `11-rest-api.md` API-046) — the response
MUST be an HTTP 5xx error (the Java system returns 500) and MUST NOT be a 200
with an empty or partial `FeedMessage`. A failed build MUST NOT be stored in
the feed cache. The error response is framework-generated: its status is
normative and its body and `Content-Type` are not (`11-rest-api.md`,
API-065; the Java system in Tomcat sends the container's HTML status page,
without a stack trace in this case).
*Source: `GtfsRtVehicleFeed.getVehicles()` and
`GtfsRtTripFeed.getPredictionsPerTrip()` return null on a remote failure and
the subsequent null dereference escapes `createMessage()`, as does the null
dereference on a missing service connection; `GtfsRealtimeApi` wraps it in a
status-500 error with no body; `getPossiblyCachedMessage()` stores only a
message that was built; existing test
`GtfsRealtimeApiResourceTest.rmiFailureSurfacesServerError()`. Observed in
an embedded Tomcat: 500 for a failing data read and for an unknown agency,
on both endpoints.*

> **Quirk.** In Java the 500 is the accidental result of a null-pointer
> failure, not a designed error path, and the test that pins it says an empty
> feed would be "preferable". For GTFS-realtime consumers an HTTP error is the
> safer signal (an empty `FULL_DATASET` feed tells the consumer that every
> trip has lost its real-time data), so this specification keeps the error. A
> reimplementation SHOULD use 503 when the cause is that Core is unavailable.

> **Quirk (agency time zone unavailable).** The Java system does **not**
> answer 5xx when only the agency time zone is missing. The feed builder asks
> for the time zone first (`11-rest-api.md`, API-086). What happens next
> depends on how that fails:
>
> | Time-zone look-up | Java result |
> |---|---|
> | Transport error, or the first agency record has no time zone | The look-up yields nothing and the builder continues with a date formatter that has no time zone. Every entity that needs `start_date` then fails individually and is dropped by the per-entity rule (FEED-025, FEED-026, FEED-072). **TripUpdates: status 200, a header and no entity** for any trip with a trip ID. **VehiclePositions: status 200 with only the vehicles that have no trip** (FEED-073); every matched vehicle is missing. The degraded message is stored in the feed cache and served for the cache period (FEED-100). Nothing is cached for the time zone, so the first build after the cache period tries again. |
> | No service connection for the agency | 500 (the case of FEED-009 above). |
> | Core returns an empty list of agencies | 500. |
>
> A reimplementation MUST NOT copy the first row. When the agency time zone
> cannot be obtained it MUST answer 5xx and MUST NOT cache the result, as for
> any other build failure: a 200 with the trip entities missing tells every
> consumer that all trips have lost their real-time data. This is a
> deliberate deviation from the Java system.
> *Source: `AgencyTimezoneCache.get()`; `GtfsRtTripFeed` and
> `GtfsRtVehicleFeed` constructors (`setTimeZone(AgencyTimezoneCache.get(…))`)
> and the per-entity `try`/`catch` in `createMessage(…)`. Observed in an
> embedded Tomcat with the agency-list call failing and the data calls
> succeeding: TripUpdates returned 200 with the header only; VehiclePositions
> returned 200 with the one unmatched vehicle and without the matched one.*

### 3.3 TripUpdates feed

#### Obtaining and grouping predictions

**[FEED-020]** (Core) A feed build MUST start from every prediction Core
currently holds whose `predictionTime` is not later than *Core time* +
`transitclock.api.predictionMaxFutureSecs` (int, default 3600, seconds). The
limit is applied per prediction list: each list is read in ascending
`predictionTime` order and reading stops at the first prediction beyond the
limit. A prediction exactly at the limit is included.
*Source: `GtfsRtTripFeed.getPredictionsPerTrip()`;
`PredictionsServer.getAllPredictions()`;
`IpcPredictionsForRouteStopDest` clone constructor.*

**[FEED-021]** (Core) No other filter is applied. In particular the build
MUST include, when Core holds them:

- schedule-based predictions (see FEED-049);
- arrival predictions for the last stop of a trip (the filter that hides these
  from the JSON/XML predictions endpoints is not applied here);
- predictions for later trips of a vehicle's block, not only its current trip;
- predictions whose `predictionTime` is already in the past. Core removes an
  expired prediction from a list only when that list is next updated or is
  queried through the per-stop prediction operations, so the bulk read used by
  the feed can return predictions a few seconds to a few minutes old.

*Source: `PredictionDataCache.getAllPredictions()` (compare
`getPredictions()`, which calls `removeExpiredPredictions()` and applies
`transitclock.prediction.returnArrivalPredictionForEndOfTrip`).*

> **Quirk.** How far ahead a trip is reported is the smaller of two horizons
> configured in different places: `transitclock.api.predictionMaxFutureSecs`
> (API server, measured from Core time, default 60 min) and
> `transitclock.core.maxPredictionsTimeSecs` (Core, measured from the AVL
> time, default 45 min; see `08-prediction-generation.md`). Schedule-based
> predictions are not limited by the Core parameter, so for them the API
> parameter is the only limit. `transitclock.api.predictionMaxFutureSecs` and
> `transitclock.api.includeTripUpdateDelay` are read once, when the feed code
> is first loaded; changing them requires a restart of the API server.

**[FEED-022]** (Core) The predictions MUST be grouped by `tripId`, across all
vehicles and all stops. Each group MUST then be sorted by ascending
`gtfsStopSeq` using a stable sort.
*Source: `GtfsRtTripFeed.getPredictionsPerTrip()`, `createMessage(Map)`,
`IpcPredictionComparator`.*

**[FEED-023]** (Core) A group is *frequency-based* when at least one of its
predictions has `freqStartTime` > 0. A group that is not frequency-based
produces exactly one feed entity (FEED-025). A frequency-based group is
subdivided by the exact `freqStartTime` value of each prediction (all
predictions with `freqStartTime` ≤ 0 that share the same value form one
subgroup), each subgroup is re-sorted by ascending `predictionTime` (stable,
so ties keep stop-sequence order), and each non-empty subgroup produces one
feed entity (FEED-026).
*Source: `GtfsRtTripFeed.isFrequencyBasedTrip()`,
`createFreqStartTimePredictionMap()`, `PredictionTimeComparator`.*

**[FEED-024]** (Core) The order of entities in the message is unspecified
(the Java system iterates hash maps), and consumers MUST NOT rely on it. A
reimplementation SHOULD emit entities in a deterministic order, for example
sorted by entity `id`.
*Source: `GtfsRtTripFeed.createMessage(Map)` — iteration over
`HashMap.values()` / `keySet()`.*

**[FEED-025]** (Core) For a group that is not frequency-based the entity is
`FeedEntity{ id = <tripId>, trip_update = T }`, where `T` is built from the
whole sorted group as described below. `is_deleted` and `alert` are not set.
If building `T` fails, the entity is omitted, the failure is logged, and the
build continues with the next trip.
*Source: `GtfsRtTripFeed.createMessage(Map)`.*

**[FEED-026]** (Core) For each subgroup of a frequency-based group the entity
is `FeedEntity{ id = <vehicleId of the subgroup's first prediction>,
trip_update = T }`, where `T` is built from the subgroup. If building any
subgroup fails, the remaining subgroups of that trip are skipped; entities
already added stay in the message.
*Source: `GtfsRtTripFeed.createMessage(Map)`.*

> **Quirk — duplicate entity IDs.** GTFS-realtime requires entity IDs to be
> unique within a message. For frequency-based trips the Java feed uses the
> vehicle ID, so a vehicle with predictions for two runs of the same trip (two
> `freqStartTime` values — routine on a short loop), or for two different
> no-schedule trips, yields two entities with the same `id`. A
> reimplementation SHOULD make the ID unique, for example
> `<vehicleId>_<tripId>_<start_time>`; no consumer is known to depend on the
> Java value, since the ID is opaque.

> **Quirk — several vehicles on one trip.** Because grouping is by `tripId`
> alone, two vehicles that both hold predictions for the same scheduled trip
> (possible when two vehicles are assigned to the same block) are merged into
> a single `TripUpdate`: it names the vehicle of the lowest-sequence
> prediction and contains two `stop_time_update`s for each shared stop. The
> same happens for a no-schedule trip none of whose predictions has a
> `freqStartTime` yet. A reimplementation SHOULD group by (trip, vehicle) and
> emit one entity per pair, with distinct IDs; `TripDescriptor` equality is
> then resolved by the consumer through `vehicle.id`.

#### FeedHeader

**[FEED-027]** (Core) The header MUST be exactly:

| Field | Value |
|---|---|
| `gtfs_realtime_version` | the string `1.0` |
| `incrementality` | `FULL_DATASET` (set explicitly) |
| `timestamp` | the API clock at the start of message assembly, in whole seconds since the epoch (milliseconds ÷ 1000, truncated) |

*Source: `GtfsRtTripFeed.createMessage(Map)`.*

> **Quirk.** `gtfs_realtime_version` is `1.0` although the feed uses
> `TripUpdate.delay` and `UNSCHEDULED`/`CANCELED` semantics formalised in
> later versions. Consumers do not gate on it; keep `1.0` unless the project
> owner decides to raise it. The header timestamp comes from the API server's
> wall clock, whereas every other time in the message derives from Core time;
> in playback mode the two are unrelated.

#### TripDescriptor

`first` below denotes the first prediction of the (sub)group after sorting:
the lowest `gtfsStopSeq` for a scheduled trip, the earliest `predictionTime`
for a frequency-based subgroup. All trip-level fields are taken from `first`
alone.

**[FEED-030]** (Core) `trip.route_id` MUST be set to `first.routeId` when that
is not null, and not set otherwise.
*Source: `GtfsRtTripFeed.createTripUpdate()`.*

**[FEED-031]** (Core) `trip.trip_id` MUST be set to `first.tripId`.
*Source: `GtfsRtTripFeed.createTripUpdate()`.*

**[FEED-032]** (Core) `trip.start_time` MUST be set only when
`first.freqStartTime` > 0, to that instant formatted as `HH:mm:ss` (24-hour
clock, two digits each, hours 00–23). It is not set for scheduled trips.
*Source: `GtfsRtTripFeed.createTripUpdate()` — `gtfsRealtimeTimeFormatter`.*

> **Quirk.** The Java formatter for `start_time` is never given the agency
> time zone, so it formats in the **API server's default time zone**. The
> value is right only when the server runs in the agency's zone (the tests
> force this). A reimplementation MUST format in the agency time zone.
> Separately, because the hour is a wall-clock hour, a run that starts after
> midnight of the service day is reported as `00:xx:xx`, not `24:xx:xx` as
> GTFS-realtime expects relative to `start_date`; this is consistent with the
> `start_date` quirk below (both describe the calendar day), so the two fields
> agree with each other but not with the GTFS service day.

**[FEED-033]** (Core) `trip.start_date` MUST be set to
`first.tripStartEpochTime` formatted as `yyyyMMdd` in the agency time zone.
`tripStartEpochTime` is computed by Core when the prediction is generated: the
trip's scheduled start time-of-day (seconds after midnight, taken modulo 24 h)
is placed on the calendar day of Core time in the agency time zone, and the
result is moved 86 400 000 ms (24 elapsed hours, not a calendar day) earlier if
it is more than 20 hours after Core time, or the same amount later if it is more
than 20 hours before Core time (the
time-of-day-to-epoch conversion of `03-utilities.md`).
*Source: `GtfsRtTripFeed.createTripUpdate()`; `IpcPrediction` constructor;
`utils/Time.java` `getEpochTime(int, Date)`.*

> **Quirk — `start_date` is the calendar date of departure, not the GTFS
> service date.** For a trip whose scheduled start is before 24:00:00 the two
> coincide until midnight. After midnight they coincide only while Core time
> is less than 4 hours after the scheduled start (the start on the new
> calendar day is then more than 20 hours ahead and is moved back). From 4
> hours on, the feed reports the *next* calendar date: a trip that started at
> 19:30 has the wrong date at 00:30. Next to a daylight-saving change the
> adjustment, a fixed 24 hours, can also land on the wrong date (last row of
> AT-FEED-004). For a
> trip whose GTFS start time is 24:00:00 or later (it belongs to the previous
> service day but departs after midnight), the feed reports the *next*
> calendar date, whereas GTFS-realtime defines `start_date` as the service
> date. Consumers that key trips on (`trip_id`, `start_date`) — OneBusAway
> does — can fail to match such trips. See AT-FEED-004. Recommendation: a
> reimplementation SHOULD emit the GTFS service date and treat the Java
> behaviour as a bug, after confirming with the project owner that no deployed
> consumer compensates for it. It SHOULD take the service date from the service
> day on which the vehicle's block was matched and carry it with the prediction.
> Deriving it from `tripStartEpochTime` (minus one day for a start time of
> 24:00:00 or later) gives the wrong date in the daylight-saving case and from
> 4 hours after the scheduled start once midnight has passed.

**[FEED-034]** (Core) `trip.schedule_relationship` MUST be set, to:

1. `CANCELED` if `first.isCanceled`; otherwise
2. `UNSCHEDULED` if `first.isTripUnscheduled`; otherwise
3. `SCHEDULED`.

`ADDED` is never produced.
*Source: `GtfsRtTripFeed.createTripUpdate()`.*

**[FEED-035]** (Core) `trip.direction_id` MUST NOT be set.
*Source: `GtfsRtTripFeed.createTripUpdate()`.*

#### Vehicle, timestamp and delay

**[FEED-036]** (Core) `trip_update.vehicle` MUST be set, containing only
`id = first.vehicleId`. `label` and `license_plate` are not set.
*Source: `GtfsRtTripFeed.createTripUpdate()`.*

**[FEED-037]** (Core) `trip_update.timestamp` MUST be set to `first.avlTime`
in whole seconds (milliseconds ÷ 1000, truncated).
*Source: `GtfsRtTripFeed.createTripUpdate()`.*

**[FEED-038]** (Core) `trip_update.delay` MUST be set to `first.delay` when
`transitclock.api.includeTripUpdateDelay` (boolean, default false) is true and
`first.delay` is not null; otherwise it is not set. The value is copied
unchanged. It is (AVL report time − scheduled time) in whole seconds,
truncated toward zero, so positive = late and negative = early (the
GTFS-realtime sign convention). This is the opposite sign of a vehicle's
schedule adherence (`schAdh` in `11-rest-api.md`, `realTimeSchedAdh` in
`10-service-interfaces.md`), which is scheduled − actual, positive = early.
Which scheduled time is used in each situation is in
`08-prediction-generation.md`.
*Source: `GtfsRtTripFeed.createTripUpdate()`;
`core/PredictionGeneratorDefaultImpl.java`
(`generateEffectiveScheduleDifference(…).getTemporalDifference()/1000`);
`core/RealTimeSchedAdhProcessor.java` `generateEffectiveScheduleDifference()`
(`avlTime − <scheduled epoch time>`).*

#### StopTimeUpdates

**[FEED-040]** (Core) Unless the trip is cancelled (FEED-048),
`trip_update.stop_time_update` MUST contain exactly one element per prediction
of the (sub)group, in the sorted order of FEED-022 / FEED-023: ascending
`stop_sequence` for a scheduled trip, ascending predicted time for a
frequency-based subgroup. Stops the vehicle has already served have no
prediction and therefore no element; the list normally starts at the
vehicle's next stop and can end before the last stop of the trip when the
horizon cuts it off.
*Source: `GtfsRtTripFeed.createTripUpdate()`.*

**[FEED-041]** (Core) Each element MUST set `stop_sequence =
prediction.gtfsStopSeq` (the GTFS `stop_times.txt` value, not a 0-based
index) and `stop_id = prediction.stopId`.
*Source: `GtfsRtTripFeed.createTripUpdate()`.*

**[FEED-042]** (Core) Each element MUST contain exactly one `StopTimeEvent`:
`arrival` when `prediction.isArrival`, otherwise `departure`. The other is
not set. Which kind Core generates for a stop is decided in
`08-prediction-generation.md`; with default configuration it is a departure
for a wait stop and an arrival for every other stop.
*Source: `GtfsRtTripFeed.createTripUpdate()`.*

**[FEED-043]** (Core) The event's `time` MUST be `prediction.predictionTime`
in whole seconds (milliseconds ÷ 1000, truncated). The event's `delay` MUST
NOT be set: the feed is expressed entirely in absolute times.
*Source: `GtfsRtTripFeed.createTripUpdate()`.*

**[FEED-045]** (Core) The event's `uncertainty` is a flag encoded as a magic
number, not a statistical error estimate. It MUST be:

| Condition, evaluated in this order | `uncertainty` |
|---|---|
| `prediction.isDelayed` | 301 |
| else `prediction.lateAndSubsequentTripSoMarkAsUncertain` | 302 |
| else `prediction.schedBasedPred` | 300 |
| otherwise | not set |

*Source: `GtfsRtTripFeed.createTripUpdate()` — three successive overwrites;
constants `SCHED_BASED_PRED_UNCERTAINTY_VALUE` = 300,
`DELAYED_UNCERTAINTY_VALUE` = 301,
`LATE_AND_SUBSEQUENT_TRIP_UNCERTAINTY_VALUE` = 302.*

> **Quirk.** GTFS-realtime defines `uncertainty` as the expected error of the
> prediction in seconds. The values 300–302 are sentinels that happen to read
> as "about five minutes". The class comment says "late and subsequent trip"
> takes precedence over "schedule based" and the code agrees, but a code
> comment claiming 302 has the highest precedence is wrong: "delayed" (301)
> overwrites it. Downstream consumers of existing deployments may test for
> these exact numbers, so a reimplementation MUST reproduce them.

**[FEED-046]** (Core) Each element MUST set `schedule_relationship:
SCHEDULED` explicitly. `SKIPPED` and `NO_DATA` are never produced: the feed
has no representation of a skipped stop, and a trip without real-time data is
either absent from the feed or carried by schedule-based predictions.
*Source: `GtfsRtTripFeed.createTripUpdate()`.*

#### Special cases

**[FEED-048]** (Core) *Cancelled trips.* When `first.isCanceled` is true the
`TripUpdate` MUST contain `trip` (with `schedule_relationship: CANCELED`),
`vehicle` and `timestamp` (and `delay` under FEED-038) and **no**
`stop_time_update` elements, whatever the other predictions of the group say.
The flag is a property of the vehicle state: it is set by the `cancelTrip`
command (FEED-150) and, with default configuration, automatically for a
schedule-based vehicle once its block's scheduled start is more than
`transitclock.schedBasedPreds.afterStartTimeMinutes` in the past with no real
vehicle assigned (`transitclock.schedBasedPreds.cancelTripOnTimeout`, boolean,
default true; see `08-prediction-generation.md`). A trip stays in the feed as
`CANCELED` only for as long as Core still holds at least one prediction for it
within the horizon. For a cancelled schedule-based vehicle that is until its
block ends or a real vehicle takes the block (`08-prediction-generation.md`,
PRED-096): the entity stays after its predicted times have passed, and later
trips of the block appear as `CANCELED` when their predictions come within the
horizon (observed).
*Source: `GtfsRtTripFeed.createTripUpdate()`; `CommandsServer.cancelTrip()`;
`SchedBasedPredsModule.shouldTimeoutVehicle()`; existing test
`GtfsRtTripFeedTest.canceledTripSuppressesStopTimeUpdates()`.*

> **Quirk.** Only the first prediction of the group is consulted. Every
> prediction generated for a vehicle while its flag is set carries
> `isCanceled` = true, including those for later trips of the same block, so
> those trips are reported `CANCELED` too until the vehicle's match moves to
> another trip (which clears the flag). Conversely, if a merged group
> (see "several vehicles on one trip" above) starts with a prediction from a
> non-cancelled vehicle, the cancellation is not reported.

**[FEED-049]** (Core) *Schedule-based predictions.* Predictions from a
schedule-based vehicle MUST be emitted like any other, with these observable
differences: every event has `uncertainty: 300` (unless FEED-045 gives 301 or
302); `vehicle.id` is the synthetic ID `block_<blockId>_schedBasedVehicle`;
and `trip_update.timestamp` is the block's scheduled start time, which lies in
the *future* until the block starts.
*Source: `GtfsRtTripFeed.createTripUpdate()`;
`SchedBasedPredsModule` — fabricated AVL report.*

> **Quirk.** A `VehicleDescriptor` for a vehicle that does not exist, and a
> `timestamp` later than the header timestamp, both stretch the GTFS-realtime
> specification, and the synthetic vehicle never appears in the
> VehiclePositions feed (FEED-070). A consumer cannot tell a schedule-based
> trip update from a real one except by the `uncertainty` sentinel or the ID
> pattern. A reimplementation MUST keep the `uncertainty: 300` marker and
> SHOULD keep the synthetic ID by default for compatibility; offering an
> option to omit `vehicle` and to use the header timestamp for such trip
> updates is recommended.

**[FEED-050]** (Core) *Wait stops and layovers.* A prediction for a wait stop
is emitted as a `departure` whose `time` is the rider-facing departure
prediction — by default the later of the scheduled departure and the earliest
time the vehicle can get there (`08-prediction-generation.md`). Core's
"affected by wait stop" marker, which flags that prediction and every later
one as depending on an on-time departure (PRED-035), is not represented in the
feed.
*Source: `GtfsRtTripFeed.createTripUpdate()` (no use of
`isAffectedByWaitStop()`).*

**[FEED-051]** (Core) The feed MUST NOT emit alerts, `is_deleted`,
`StopTimeEvent.delay`, or any entity for a trip for which Core holds no
prediction within the horizon. A vehicle that becomes unpredictable simply
disappears from the next build.
*Source: `GtfsRtTripFeed.createMessage(Map)`.*

#### Worked example

Core state at build time. Agency time zone and API server time zone are
`America/New_York` (UTC−5 on the day in question). API clock =
1700000000000 ms (2023-11-14T22:13:20Z, 17:13:20 local).
`transitclock.api.includeTripUpdateDelay` = false.

| # | tripId | routeId | vehicleId | stopId | seq | kind | predictionTime (ms) | avlTime (ms) | tripStartEpochTime (ms) | flags |
|---|---|---|---|---|---|---|---|---|---|---|
| 1 | T100 | 5A | 4012 | S5 | 5 | arrival | 1700000300000 | 1699999990000 | 1699999200000 | — |
| 2 | T100 | 5A | 4012 | S3 | 3 | arrival | 1700000060000 | 1699999990000 | 1699999200000 | — |
| 3 | T100 | 5A | 4012 | S4 | 4 | arrival | 1700000185500 | 1699999990000 | 1699999200000 | — |
| 4 | T101 | 5A | 4012 | S5 | 1 | departure | 1700000700000 | 1699999990000 | 1700000700000 | — |
| 5 | T101 | 5A | 4012 | S6 | 2 | arrival | 1700000820000 | 1699999990000 | 1700000700000 | — |
| 6 | T200 | 7 | block_B7_schedBasedVehicle | S8 | 8 | arrival | 1700000400000 | 1699999500000 | 1699999500000 | schedBasedPred, isCanceled |
| 7 | T300 | 9 | block_B9_schedBasedVehicle | S1 | 1 | departure | 1700001800000 | 1700001800000 | 1700001800000 | schedBasedPred |
| 8 | T300 | 9 | block_B9_schedBasedVehicle | S2 | 2 | arrival | 1700001920000 | 1700001800000 | 1700001800000 | schedBasedPred |
| 9 | F1 | LOOP | 7001 | L4 | 4 | arrival | 1700000090000 | 1699999985000 | 1699999200000 | isTripUnscheduled, isDelayed, freqStartTime = 1699999800000 |
| 10 | F1 | LOOP | 7001 | L5 | 5 | arrival | 1700000210000 | 1699999985000 | 1699999200000 | isTripUnscheduled, isDelayed, freqStartTime = 1699999800000 |

Derivations: 1699999200000 ms is 2023-11-14 17:00:00 local and 1700000700000
ms is 17:25:00 local, both giving `start_date` 20231114; row 3 truncates
1700000185.5 s to 1700000185; row 4 is a wait-stop departure for the vehicle's
next trip; rows 9–10 have `freqStartTime` 1699999800000 ms = 17:10:00 local,
so the entity ID is the vehicle ID and `start_time` is `17:10:00`; T200 is
cancelled, so its prediction produces no `stop_time_update`.

The feed, in text format (entity order is not normative):

```
header {
  gtfs_realtime_version: "1.0"
  incrementality: FULL_DATASET
  timestamp: 1700000000
}
entity {
  id: "T100"
  trip_update {
    trip {
      trip_id: "T100"
      start_date: "20231114"
      schedule_relationship: SCHEDULED
      route_id: "5A"
    }
    stop_time_update {
      stop_sequence: 3
      arrival {
        time: 1700000060
      }
      stop_id: "S3"
      schedule_relationship: SCHEDULED
    }
    stop_time_update {
      stop_sequence: 4
      arrival {
        time: 1700000185
      }
      stop_id: "S4"
      schedule_relationship: SCHEDULED
    }
    stop_time_update {
      stop_sequence: 5
      arrival {
        time: 1700000300
      }
      stop_id: "S5"
      schedule_relationship: SCHEDULED
    }
    vehicle {
      id: "4012"
    }
    timestamp: 1699999990
  }
}
entity {
  id: "T101"
  trip_update {
    trip {
      trip_id: "T101"
      start_date: "20231114"
      schedule_relationship: SCHEDULED
      route_id: "5A"
    }
    stop_time_update {
      stop_sequence: 1
      departure {
        time: 1700000700
      }
      stop_id: "S5"
      schedule_relationship: SCHEDULED
    }
    stop_time_update {
      stop_sequence: 2
      arrival {
        time: 1700000820
      }
      stop_id: "S6"
      schedule_relationship: SCHEDULED
    }
    vehicle {
      id: "4012"
    }
    timestamp: 1699999990
  }
}
entity {
  id: "T200"
  trip_update {
    trip {
      trip_id: "T200"
      start_date: "20231114"
      schedule_relationship: CANCELED
      route_id: "7"
    }
    vehicle {
      id: "block_B7_schedBasedVehicle"
    }
    timestamp: 1699999500
  }
}
entity {
  id: "T300"
  trip_update {
    trip {
      trip_id: "T300"
      start_date: "20231114"
      schedule_relationship: SCHEDULED
      route_id: "9"
    }
    stop_time_update {
      stop_sequence: 1
      departure {
        time: 1700001800
        uncertainty: 300
      }
      stop_id: "S1"
      schedule_relationship: SCHEDULED
    }
    stop_time_update {
      stop_sequence: 2
      arrival {
        time: 1700001920
        uncertainty: 300
      }
      stop_id: "S2"
      schedule_relationship: SCHEDULED
    }
    vehicle {
      id: "block_B9_schedBasedVehicle"
    }
    timestamp: 1700001800
  }
}
entity {
  id: "7001"
  trip_update {
    trip {
      trip_id: "F1"
      start_time: "17:10:00"
      start_date: "20231114"
      schedule_relationship: UNSCHEDULED
      route_id: "LOOP"
    }
    stop_time_update {
      stop_sequence: 4
      arrival {
        time: 1700000090
        uncertainty: 301
      }
      stop_id: "L4"
      schedule_relationship: SCHEDULED
    }
    stop_time_update {
      stop_sequence: 5
      arrival {
        time: 1700000210
        uncertainty: 301
      }
      stop_id: "L5"
      schedule_relationship: SCHEDULED
    }
    vehicle {
      id: "7001"
    }
    timestamp: 1699999985
  }
}
```

A second, test-backed example — the exact bytes of which are checked in — is
AT-FEED-020.

### 3.4 VehiclePositions feed

**[FEED-070]** (Core) A feed build MUST contain one entity for every vehicle
in Core's vehicle cache that is not a schedule-based vehicle. Membership does
not depend on predictability or freshness: every vehicle for which Core holds
a snapshot is included, even if it was never matched to a trip, has become
unpredictable, or last reported hours ago. MATCH-002 and step 6 of MATCH-011
(`06-matching.md`) create and refresh the snapshot. A report that names a lead
vehicle does not get as far as step 6, so a vehicle with only one such report
is not in the feed. Core removes a
vehicle from the cache on time-out only when
`transitclock.timeout.removeTimedOutVehiclesFromVehicleDataCache` (boolean,
default false) is true (time-outs: `06-matching.md`; the vehicle store:
`10-service-interfaces.md`, "Vehicles service").
*Source: `GtfsRtVehicleFeed.getVehicles()`; `VehiclesServer.getGtfsRealtime()`;
`VehicleDataCache.getVehicles()` (filters schedule-based vehicles only),
`TimeoutHandlerModule`.*

> **Quirk.** The 15-minute staleness filter that Core applies to the
> per-route vehicle queries is not applied here, so the feed advertises
> positions of vehicles parked in the yard since the morning unless the
> removal parameter is turned on. Consumers are expected to use
> `VehiclePosition.timestamp`. A reimplementation MUST keep the default
> behaviour and the parameter.

**[FEED-071]** (Core) The header MUST be as in FEED-027:
`gtfs_realtime_version: "1.0"`, `incrementality: FULL_DATASET`, `timestamp` =
API clock in whole seconds.
*Source: `GtfsRtVehicleFeed.createMessage(Collection)`.*

**[FEED-072]** (Core) Each entity is `FeedEntity{ id = <vehicle id>, vehicle
= V }`. Entities appear in the order Core returned the vehicles, which is
unspecified (hash-map iteration); a reimplementation SHOULD sort by vehicle
ID. If building `V` for one vehicle fails, that entity is omitted, the failure
is logged, and the build continues.
*Source: `GtfsRtVehicleFeed.createMessage(Collection)`; existing test
`GtfsRtVehicleFeedTest.multipleVehiclesProduceMultipleEntitiesInOrder()`.*

**[FEED-073]** (Core) `vehicle.trip` MUST be set if and only if the vehicle's
`routeId` is non-null and non-empty — that is, when the vehicle currently has
a match to a trip. When set it contains:

| Field | Value |
|---|---|
| `route_id` | the vehicle's `routeId` |
| `trip_id` | the vehicle's `tripId` |
| `start_date` | `tripStartEpochTime` formatted `yyyyMMdd` in the agency time zone (same derivation and same Quirk as FEED-033) |
| `start_time` | only when `freqStartTime` > 0: that instant as `HH:mm:ss` (same rule and same time-zone Quirk as FEED-032) |
| `schedule_relationship` | `UNSCHEDULED` if `isTripUnscheduled`, otherwise `SCHEDULED` |
| `direction_id` | not set |

*Source: `GtfsRtVehicleFeed.createVehiclePosition()`.*

> **Quirk.** The Java code first sets `CANCELED` when the vehicle's
> cancellation flag is set and then unconditionally overwrites it with
> `SCHEDULED` or `UNSCHEDULED`, so a cancelled trip is never visible in this
> feed. The existing test
> `GtfsRtVehicleFeedTest.canceledTripSetsCanceledScheduleRelationship()` pins
> the overwritten value (`SCHEDULED`) and calls it a latent bug. The effect is
> observable: `cancelTrip` (FEED-150) sets the cancellation flag on the first
> vehicle it finds on the trip, real or schedule-based, so a real vehicle that
> is running a cancelled trip appears here with `schedule_relationship:
> SCHEDULED` while the TripUpdates feed reports `CANCELED` for the same trip
> (FEED-034). A reimplementation MUST emit what the table says.

**[FEED-077]** (Core) `vehicle.vehicle` MUST be set, with `id` = the vehicle
ID and `license_plate` = the vehicle's `licensePlate` when that is not null.
`label` is not set.
*Source: `GtfsRtVehicleFeed.createVehiclePosition()`.*

**[FEED-078]** (Core) `vehicle.position` MUST be set, with:

| Field | Value |
|---|---|
| `latitude`, `longitude` | the last AVL report's coordinates as 32-bit floats, WGS 84 degrees |
| `bearing` | Core's best heading (see Concepts), degrees clockwise from north, when it is not NaN; otherwise not set |
| `speed` | the last AVL report's speed in metres per second when it is not NaN; otherwise not set. A reported speed of 0 is set as `speed: 0`. |
| `odometer` | not set |

*Source: `GtfsRtVehicleFeed.createVehiclePosition()`; `IpcVehicle`
`getLatitude()`, `getLongitude()`, `getSpeed()`, `getHeading()`.*

> **Quirk.** `bearing` is normally the direction of the route geometry at the
> matched point, not the GPS heading; MATCH-357 gives the full order of
> fallbacks, in which an AVL heading is used only when the vehicle is
> unmatched or at a layover. This makes vehicles point along
> the route on maps, and is intended.

**[FEED-081]** (Core) `vehicle.timestamp` MUST be the time of the last AVL
report in whole seconds (milliseconds ÷ 1000, truncated).
*Source: `GtfsRtVehicleFeed.createVehiclePosition()`.*

**[FEED-082]** (Core) `vehicle.stop_id` MUST be set to `atOrNextStopId` when
that is not null — the stop the vehicle is at or, when between stops, the
next stop it will reach — and not set otherwise. This rule does not depend on
`predictable`.
*Source: `GtfsRtVehicleFeed.createVehiclePosition()`;
`IpcVehicleGtfsRealtime` constructor.*

**[FEED-083]** (Core) `vehicle.current_status` MUST be set only when the
vehicle is `predictable`: `STOPPED_AT` when `atStop`, otherwise
`IN_TRANSIT_TO`. `INCOMING_AT` is never produced. When the vehicle is not
predictable the field is not set (consumers will read the schema default,
`IN_TRANSIT_TO`).
*Source: `GtfsRtVehicleFeed.createVehiclePosition()`.*

**[FEED-084]** (Core) `vehicle.current_stop_sequence` MUST be set only when
the vehicle is `predictable` and `atOrNextGtfsStopSeq` is not null, to that
value (the GTFS `stop_sequence` of the stop named by `stop_id`).
*Source: `GtfsRtVehicleFeed.createVehiclePosition()`.*

**[FEED-085]** (Core) `congestion_level` and `occupancy_status` MUST NOT be
set. Core carries a passenger count and a passenger-fullness fraction on AVL
reports and predictions, but neither feed publishes them.
*Source: `GtfsRtVehicleFeed.createVehiclePosition()`.*

#### Worked example

Core's vehicle cache at build time (same clock and time zones as the
TripUpdates example):

| id | lat, lon (float32) | heading | speed | gpsTime (ms) | routeId / tripId | tripStartEpochTime (ms) | freqStartTime (ms) | unscheduled | predictable | atStop | atOrNextStopId / seq | licensePlate |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 4012 | 38.9012, −77.0369 | 95.0 | 12.5 | 1699999990000 | 5A / T100 | 1699999200000 | 0 | no | yes | no | S3 / 3 | null |
| 7001 | 38.8951, −77.0364 | NaN | NaN | 1699999985000 | LOOP / F1 | 1699999200000 | 1699999800000 | yes | yes | yes | L3 / 3 | null |
| 4020 | 38.8895, −77.0353 | NaN | 0.0 | 1699996400000 | null / null | 0 | 0 | no | no | no | null / null | null |
| block_B9_schedBasedVehicle | (schedule-based) | | | | 9 / T300 | | | | yes | | | |

Vehicle 4020 reported an hour ago and was never matched; it is still listed.
The schedule-based vehicle is not.

```
header {
  gtfs_realtime_version: "1.0"
  incrementality: FULL_DATASET
  timestamp: 1700000000
}
entity {
  id: "4012"
  vehicle {
    trip {
      trip_id: "T100"
      start_date: "20231114"
      schedule_relationship: SCHEDULED
      route_id: "5A"
    }
    position {
      latitude: 38.9012
      longitude: -77.0369
      bearing: 95
      speed: 12.5
    }
    current_stop_sequence: 3
    current_status: IN_TRANSIT_TO
    timestamp: 1699999990
    stop_id: "S3"
    vehicle {
      id: "4012"
    }
  }
}
entity {
  id: "7001"
  vehicle {
    trip {
      trip_id: "F1"
      start_time: "17:10:00"
      start_date: "20231114"
      schedule_relationship: UNSCHEDULED
      route_id: "LOOP"
    }
    position {
      latitude: 38.8951
      longitude: -77.0364
    }
    current_stop_sequence: 3
    current_status: STOPPED_AT
    timestamp: 1699999985
    stop_id: "L3"
    vehicle {
      id: "7001"
    }
  }
}
entity {
  id: "4020"
  vehicle {
    position {
      latitude: 38.8895
      longitude: -77.0353
      speed: 0
    }
    timestamp: 1699996400
    vehicle {
      id: "4020"
    }
  }
}
```

A second, test-backed example whose exact bytes are checked in is AT-FEED-021.

### 3.5 Feed cache

Building a feed means copying every prediction or vehicle out of Core, so the
API server keeps the last message it built for a short time.

**[FEED-100]** (Core) There MUST be two independent caches, one for
TripUpdates and one for VehiclePositions. Each holds at most one built
`FeedMessage` per agency ID, together with the API-clock time at which it was
stored. The human and binary forms are rendered from the same cached message.
*Source: `GtfsRtTripFeed.tripFeedDataCache`,
`GtfsRtVehicleFeed.vehicleFeedDataCache`, `DataCache`.*

**[FEED-101]** (Core) A request MUST be answered from the cache when an entry
for the agency exists and its age (API clock now − time stored) is at most
`transitclock.api.gtfsRtCacheSeconds` × 1000 ms (int, default 15, seconds).
An entry is stale only when it is *strictly* older than that. A stale entry is
removed when it is looked up. The parameter is read on every request.
*Source: `DataCache.get()`; `GtfsRealtimeApi.gtfsRtCacheSeconds`.*

**[FEED-102]** (Core) When there is no fresh entry, exactly one request
builds the feed and stores it; the entry's time is the API clock *after* the
build completes. Requests that arrive during the build MUST wait for it and
then be served the newly stored message rather than start a second build
(double-checked locking). Requests that find a fresh entry are served without
waiting. A waiting request looks the entry up again, so with a cache period of 0
it may find the new entry already stale (FEED-101) and build once more, as Java
does; a reimplementation MAY serve it the message it waited for.
*Source: `GtfsRtTripFeed.getPossiblyCachedMessage()`,
`GtfsRtVehicleFeed.getPossiblyCachedMessage()`.*

**[FEED-103]** (Core) Consequences that consumers observe and a
reimplementation MUST preserve: within a cache period every response in the
same format is byte-identical, including `header.timestamp`, which is the build time and can
therefore lag the response time by up to the cache period; and with a cache
period of 0 an entry stored in the same millisecond is still fresh, so the
cache cannot be disabled completely, only reduced to that window.
*Source: `DataCache.get()` — `timeCreated < now − maxCacheSeconds × 1000`.*

> **Quirk.** In Java the build lock is one lock per feed type shared by all
> agencies, so a slow build for one agency delays first requests for every
> other agency on the same API server; and the unlocked first look-up reads
> and removes from a plain hash map that another thread may be writing, which
> is a data race. Neither is required behaviour.
>
> **Porting note.** Use one mutex-protected entry (or a `singleflight` group)
> per (feed type, agency). Cache the serialized bytes as well as the message
> if profiling shows repeated marshalling. A single Go process that embeds
> Core may be fast enough to drop the cache, but keep the parameter: it also
> rate-limits the load consumers can put on Core.

### 3.6 SIRI output

SIRI (Service Interface for Real Time Information) is a CEN XML standard. The
Java system emits two SIRI-shaped documents modelled on the MTA Bus Time
variant of SIRI 1.3. They are produced from the same response-class mechanism
as the JSON/XML endpoints of `11-rest-api.md`, so they are available as XML
and as JSON, are not validated against the SIRI schema, and are not cached.
The Quirk in `11-rest-api.md`, "XML serialization" — the packaged Java build
lacks the XML provider and answers every XML request with status 500 —
applies to these endpoints and to the Commands and Cache APIs as well: the
missing provider is a property of the web application, not of a resource
(observed: `cacheinfo?cachename=x&format=xml` → 500). The XML shapes in this
section are the specified contract; the acceptance tests that request XML say
so.

Error responses of the SIRI, Commands and Cache endpoints follow
`11-rest-api.md`, "Error responses". Two points from there matter throughout
this section. (1) A response for which no endpoint code writes a body — 404
for a malformed numeric parameter or an unknown path, 405, 406, every 500,
400 for an unparseable `date`/`at` value, and 400 for a failure that has no
message — is *framework-generated*: its **status is normative, its body and
`Content-Type` are not** (API-065). (2) Which 400 message a client receives
depends on which failures the handler catches (API-061); each endpoint below
states its own. All responses carry the headers of API-014 and API-015.

**[FEED-110]** (Extended) The API MUST serve, by HTTP GET under the
agency-scoped API root:

| Path | Query parameters |
|---|---|
| `/command/siri/vehicleMonitoring` | `r` (repeatable): route IDs or route short names. `v` (repeatable): vehicle IDs. |
| `/command/siri/stopMonitoring` | `r`: one route ID or route short name. `s`: one stop ID or stop code. `numPreds` (int, default 3): maximum predictions per destination. |

Both apply the standard validation, the standard `format`/`Accept` selection
between `application/json` (default) and `application/xml`, and the standard
`Access-Control-Allow-Origin: *` header of `11-rest-api.md`. Both handlers
catch every failure that occurs after validation — while obtaining the
service connection, obtaining data, building the document or choosing the
media type — and turn it into HTTP 400. The Java body follows API-061: the
failure's message as `text/plain`; the fixed text `HTTP 400 Bad Request` when
the failure is the endpoint's own 400 (unknown agency, bad `format` or
`Accept`); and no application body when the failure has no message.
*Source: `SiriApi.getVehicles()` (both overloads: `catch (Exception e) {
throw WebUtils.badRequestException(e); }`).*

**[FEED-111]** (Extended) `vehicleMonitoring` selects vehicles as follows: if
at least one `r` is given, the vehicles currently on those routes (`v` is then
ignored); otherwise if at least one `v` is given, those vehicles; otherwise
all vehicles. The three cases use, respectively, the "vehicles for routes",
"vehicles by ID" and "all vehicles" look-ups of `10-service-interfaces.md`,
"Vehicles service", with the filtering each of those applies. The document
contains one `VehicleActivity` per selected vehicle, in the order returned.
*Source: `SiriApi.getVehicles()`.*

**[FEED-112]** (Extended) `stopMonitoring` obtains the predictions for the
route and stop with at most `numPreds` predictions per destination
(`10-service-interfaces.md`, "Predictions for one route and stop"), then
fetches the vehicle record of every vehicle named by those predictions, and
emits one `MonitoredStopVisit` per prediction, destinations in the order
returned and predictions in time order within each destination. `r` and `s` are
passed on as received: without `r`, every route at the stop is used (IPC-021),
and a request without `s` is answered with 400.
*Source: `SiriApi.getVehicles()` (stop-monitoring overload);
`SiriStopMonitoring`.*

**[FEED-113]** (Extended) The XML document structure MUST be as follows.
Element and attribute names are exact; elements appear in the order listed;
an element whose value is null is omitted. `{VM}` marks parts present only in
vehicle monitoring and `{SM}` only in stop monitoring.

```
Siri  @version="1.3"  @xmlns="http://www.siri.org.uk/siri"
└─ ServiceDelivery
   ├─ ResponseTimestamp                      time the document was built
   └─ VehicleMonitoringDelivery {VM} | StopMonitoringDelivery {SM}   @version="1.3"
      ├─ ResponseTimestamp                   time the document was built
      ├─ ValidUntil                          that time + 2 minutes
      └─ VehicleActivity* {VM} | MonitoredStopVisit* {SM}
         ├─ RecordedAtTime                   vehicle's last AVL time
         └─ MonitoredVehicleJourney          (FEED-114)
```

All times are formatted `yyyy-MM-dd'T'HH:mm:ssXXX` in the agency time zone,
for example `2023-11-14T17:13:20-05:00` (a zero offset prints as `Z`). The
build time is the API clock.
*Source: `SiriVehiclesMonitoring`, `SiriStopMonitoring` and their nested
classes.*

> **Quirk.** In the Java source the element names of the two delivery elements
> are written with a trailing space (`"VehicleMonitoringDelivery "`,
> `"StopMonitoringDelivery "`). In XML this is invisible to a parser — white
> space after the name inside a tag is legal. In JSON the property key
> carries the space (observed). A reimplementation SHOULD
> emit the names without the space. Also, `xmlns` is emitted as an ordinary
> attribute rather than declared as the namespace of the elements; the
> serialized XML is the same either way.

**[FEED-114]** (Extended) `MonitoredVehicleJourney` MUST contain, in this
order (`veh` is the vehicle record, `pred` the prediction in stop monitoring):

| Element | Value |
|---|---|
| `VehicleRef` | `veh.id` |
| `VehicleLocation` | children `Longitude` then `Latitude`, each the float32 coordinate formatted with exactly five decimal places |
| `Bearing` | 90 − `veh.heading`, plus 360 if negative, printed as a decimal with at least one fractional digit (heading 95 → `355.0`). Java subtracts in 32-bit floating point, then widens to 64-bit, adds 360 and prints the shortest 64-bit decimal (95.3 → `354.6999969482422`); digits beyond the first are not normative and a reimplementation MAY round; `NaN` when the heading is NaN. This is the SIRI/MTA convention of degrees counter-clockwise from east. |
| `BlockRef` | `veh.blockId` |
| `LineRef` | the route short name |
| `DirectionRef` | the trip's GTFS `direction_id` |
| `FramedVehicleJourneyRef` | children `DataFrameRef` = the date of the vehicle's last AVL time, `yyyy-MM-dd` in the agency time zone, and `DatedVehicleJourneyRef` = `veh.tripId` |
| `PublishedLineName` | the route name |
| `OperatorRef` | the agency ID from the request path |
| `OriginRef` | first stop ID of the trip's stop pattern |
| `DestinationRef` | last stop ID of the trip's stop pattern |
| `DestinationName` | the trip headsign |
| `OriginAimedDepartureTime` | `veh.tripStartEpochTime` as a time string |
| `Monitored` | the literal `true` |
| `ProgressRate` | the literal `normalProgress` |
| `ProgressStatus` | the literal `true` when the vehicle is at a layover; otherwise omitted |
| `MonitoredCall` | see below |
| `OnwardCalls` | always present and empty |

`MonitoredCall` contains: `StopPointRef` = the vehicle's next stop ID;
`VisitNumber` = `1`; in stop monitoring, `ExpectedArrivalTime` when `pred` is
an arrival or `ExpectedDepartureTime` when it is a departure, =
`pred.predictionTime` as a time string; then `Extensions` → `Distances` →
`CallDistanceAlongRoute` (distance from the start of the trip to the vehicle's
next stop) and `DistanceFromCall` (distance from the vehicle to its next
stop), both in metres with exactly one decimal place. `AimedArrivalTime` and
`AimedDepartureTime` are declared but never populated.
*Source: `SiriMonitoredVehicleJourney`, `SiriMonitoredCall`,
`SiriFramedVehicleJourneyRef`, `SiriLocation`; `IpcVehicleComplete`.*

> **Quirk — unassigned vehicles break vehicle monitoring.** A vehicle with no
> trip has null distances, and formatting them fails. With no `r` filter the
> "all vehicles" look-up includes unassigned vehicles, so an unfiltered
> `vehicleMonitoring` request returns HTTP 400 whenever Core's vehicle cache
> contains even one vehicle that is not currently matched to a trip — which is
> the normal state of a live system. Requests filtered by route work, because
> the per-route look-up only returns assigned vehicles. A reimplementation
> SHOULD omit `Extensions` (and the other trip-derived elements) for an
> unassigned vehicle instead of failing.
>
> **Quirk — other departures from SIRI.** (a) In stop monitoring,
> `StopPointRef` and the distances describe the vehicle's *next* stop, not the
> monitored stop the prediction is for. (b) `DataFrameRef` is the date of the
> AVL report, not the service date, as a comment in the source admits. (c)
> For a vehicle without a match `OriginAimedDepartureTime` is the epoch
> (`1969-12-31T19:00:00-05:00` in New York). (d) `ProgressStatus` carries
> `true` where SIRI expects a status word such as `layover`. (e) In stop
> monitoring a prediction whose vehicle record cannot be found fails the whole
> request with 400. A reimplementation that keeps SIRI at all SHOULD fix (a)
> and (d); the others are harmless to copy.

### 3.7 Commands API

Commands are requests that change Core's state. All are served under the
agency-scoped API root, apply the standard validation of `11-rest-api.md`, and
answer with an *acknowledgment* (FEED-140) in JSON or XML chosen by the
standard `format`/`Accept` rules. The Core-side effect of each is specified in
`10-service-interfaces.md`, "Commands service"; this section specifies the
HTTP side.

**[FEED-140]** (Core) An acknowledgment is an element named `acknowledgment`
with two attributes: `success` (boolean) and `message` (string). In XML:
`<acknowledgment success="true" message="AVL processed"/>`. In JSON it is the
object with the properties `success` and `message`, rendered by the general
JSON conventions of `11-rest-api.md` (no wrapper key, attributes as plain
keys): `{"success":true,"message":"AVL processed"}`. The response has status
200 and the
`Access-Control-Allow-Origin: *` header. Every acknowledgment the Java system
sends has `success` = true; failures are reported by HTTP status instead
(except as noted for `cancelTrip`).
*Source: `ApiCommandAck`; `StandardParameters.createResponse()`.*

#### pushAvl

`pushAvl` lets an external system feed vehicle locations to Core over HTTP
instead of Core polling a feed. It works whatever AVL modules are configured.

**[FEED-141]** (Core) `GET /command/pushAvl` submits one AVL report given by
query parameters:

| Parameter | Type | Required | Meaning |
|---|---|---|---|
| `v` | string | yes | Vehicle ID. |
| `t` | integer | yes | GPS fix time, epoch **milliseconds**. |
| `lat` | decimal | no (see Quirk) | Latitude, WGS 84 degrees. |
| `lon` | decimal | no (see Quirk) | Longitude, WGS 84 degrees. |
| `s` | decimal | no; default `NaN` = unknown | Speed, metres per second. |
| `h` | decimal | no; default `NaN` = unknown | Heading, degrees clockwise from north. |
| `assignmentId` | string | no | Assignment identifier; its meaning is given by `assignmentType`. |
| `assignmentType` | string | no; in Java, omitting it when `assignmentId` is given is an error (see Quirk) | `ROUTE_ID`, `TRIP_ID` or `TRIP_SHORT_NAME`; any other value, including `BLOCK_ID`, means block ID. Ignored when `assignmentId` is absent. |

Validation performed by the API: `v` missing or empty → 400 with the message
`Must specify vehicle ID using "v=vehicleId"`; `t` missing or `0` → 400 with
the message `Must specify GPS epoch time in msec using for example
"t=14212312333"`. Nothing else is checked here: coordinates are not
range-checked, and the time is not compared with the clock. Plausibility
filtering happens in the AVL pipeline (`05-avl-ingestion.md`).
*Source: `CommandsApi.pushAvlData()` (GET overload).*

> **Quirk.** A missing or empty `lat` or `lon` (`lat=`) silently becomes 0.0,
> so the report is submitted for latitude 0, longitude 0; an empty `s=` or
> `h=` takes the default `NaN`; an empty `t=` is 0 and gives the `t` message
> above. A numeric parameter that is present, not empty and does not parse
> (`t=abc`, `lat=x`) is rejected by the JAX-RS runtime with **404**, not 400,
> before the handler runs — a framework-generated response
> (`11-rest-api.md`, API-063, API-065). `assignmentId` without
> `assignmentType` fails with a null dereference that is caught and returned
> as 400; the Java body is the runtime's text `Cannot invoke
> "String.equals(Object)" because "assignmentTypeStr" is null`. A
> reimplementation SHOULD return 400 with a descriptive message when a
> numeric parameter does not parse, SHOULD reject a missing `lat` or `lon`
> with 400 as well, and SHOULD treat a missing `assignmentType` as block ID
> (status 200, one report submitted), as the POST form does.

**[FEED-142]** (Core) `POST /command/pushAvl` submits a batch. The request
body is a JSON object with one member, `avl`, an array of report objects; the
request `Content-Type` is not examined: a body sent as a form type (which
`curl -d` does by default), as plain text or without a type is read as JSON all
the same, and MUST NOT be rejected or parsed as form fields (observed). Each report object has:

| Member | JSON type | Required | Meaning |
|---|---|---|---|
| `v` | string | yes | Vehicle ID. Must be a JSON string; a bare number is rejected. |
| `t` | number (or numeric string) | yes | GPS fix time, epoch milliseconds. |
| `lat` | number (or numeric string) | yes | Latitude, degrees. |
| `lon` | number (or numeric string) | yes | Longitude, degrees. |
| `s` | number (or numeric string) | no | Speed, m/s. Absent = unknown. JSON `null` is **not** "absent": it is rejected (400). |
| `h` | number (or numeric string) | no | Heading, degrees clockwise from north. Absent = unknown. JSON `null` is rejected (400). |
| `assignmentId` | string | no | Assignment identifier. Must be a JSON string. |
| `assignmentType` | string | no | `ROUTE_ID`, `TRIP_ID` or `TRIP_SHORT_NAME`; absent or any other value means block ID. Ignored when `assignmentId` is absent. |

**Quirk.** Unlike the GET form (FEED-141), the POST form accepts an empty `v`
and a `t` of 0: the report is submitted and the answer is 200. A
reimplementation SHOULD reject both with the GET form's messages.

Example with one fully specified and one minimal report:

```json
{"avl": [
  {"v": "4012", "t": 1700000000000, "lat": 38.9012, "lon": -77.0369,
   "s": 12.5, "h": 95.0, "assignmentId": "T100", "assignmentType": "TRIP_ID"},
  {"v": "4020", "t": 1700000001000, "lat": 38.8895, "lon": -77.0353}
]}
```

Unknown members are ignored. An empty array is accepted and submits nothing.
"Numeric string" means a JSON string whose text parses as a number: the Java
system accepts `"lat": "38.9"` and `"t": "1700000000000"` exactly like the
bare numbers. A string that is not numeric (`"lat": "north"`), `true`/`false`,
`null`, an object or an array in a numeric member is rejected with 400. A
reimplementation MUST accept bare numbers and SHOULD accept numeric strings.
*Source: `CommandsApi.pushAvlData()` (POST overload), `getJsonObject()`;
`org.json` 20140107 `JSONObject.getLong()`, `getDouble()` (a `Number` is used
as is, anything else is converted to text and parsed), `getString()`,
`has()`; confirmed with requests against the built classes.*

> **Quirk.** The Java comment documenting this format shows
> `assignmentId: 4321` as a bare number; the JSON library in use
> (`org.json` 20140107) rejects a non-string there, so that example fails with
> 400. The same library is lenient about syntax (unquoted member names and
> single-quoted strings parse). A reimplementation MAY accept a number for `v`
> and `assignmentId` by converting it to its decimal string, and need not
> accept non-standard JSON.

**[FEED-143]** (Core) The batch is all-or-nothing at the parsing stage: the
whole body is parsed and every report converted before anything is submitted.
If the body is not valid JSON, has no `avl` array, or any report lacks a
required member or has one of the wrong type, the response is 400 with the
parser's message as a `text/plain` body and **no** report from the batch is
submitted. Otherwise the reports are submitted to Core in array order as one
call. The status is normative; the message text is the JSON library's and is
not. For reference the Java texts are:

| Body | Java message |
|---|---|
| empty | `A JSONObject text must begin with '{' at 1 [character 2 line 1]` |
| `{}` (no `avl`) | `JSONObject["avl"] not found.` |
| a report without `lat` | `JSONObject["lat"] not found.` |
| `"lat": "north"` | `JSONObject["lat"] is not a number.` |
| `"s": null` | `JSONObject["s"] is not a number.` |
| `"v": 4012` | `JSONObject["v"] not a string.` |

*Source: `CommandsApi.pushAvlData()` (POST overload); messages observed with
requests against the built classes.*

**[FEED-144]** (Core) Each report, from either form, MUST be handed to Core's
`pushAvl` command with: the vehicle ID, time and coordinates as given; speed
and heading "unknown" when NaN/absent; heading also "unknown" when the report
has a speed below `transitclock.avl.minSpeedForValidHeading` (AVL-041 in
`05-avl-ingestion.md`; the heading is dropped before the report is handed over,
so it is neither validated nor stored); source label `API`; assignment ID and
type as given, or no assignment; and no driver, licence plate, passenger count
or lead vehicle. Core appends it to the AVL processing queue — the same entry
point the polling AVL modules use (`05-avl-ingestion.md`, "Direct path:
executor and queue") — and from there it is matched and predicted like any
other report (`06-matching.md`, `08-prediction-generation.md`).
*Source: `CommandsApi.pushAvlData()`; `CommandsServer.pushAvl()`;
`AvlExecutor.processAvlReport()`.*

**[FEED-145]** (Core) On success both forms answer with the acknowledgment
`success` = true, `message` = `AVL processed`. The acknowledgment means
*queued*, not processed: it is sent as soon as Core has accepted the reports
into its queue. A report that Core later discards — because the queue is
full, a newer report for the same vehicle superseded it, or it fails
plausibility checks — is not reported to the caller.
*Source: `CommandsApi.pushAvlData()`; `CommandsServer.pushAvl()` (returns
before processing); existing tests in `CommandsApiSmokeTest`.*

**[FEED-146]** (Core) If Core for the agency cannot be reached, or the agency
ID is unknown to the API server (`11-rest-api.md`, API-046), both forms MUST
answer 400. The Java bodies differ between the two forms because their
handlers catch different failures:

| Failure | GET form | POST form |
|---|---|---|
| No service connection for the agency ID | 400, `text/plain`, `HTTP 400 Bad Request` (the specific message is masked) | 400, `text/plain`, `Agency ID <agency> is not valid` |
| The call to Core fails with a transport error | 400, `text/plain`, the transport error's text (`11-rest-api.md`, API-062) | the same |
| Bad `format` or `Accept` | 400, `text/plain`, `HTTP 400 Bad Request` | 400, `text/plain`, the specific message of API-010 |
| Any other unexpected failure | 400 (body per API-061) | 500 (framework-generated) |

In the POST form an unknown agency is detected only after the whole body has
been parsed, so a body that is invalid JSON gets the parser's 400 even for an
unknown agency. In both forms the format is checked only after the reports
have been submitted, so a request with `format=foo` submits its report or
reports and then answers 400.
*Source: `StandardParameters.getCommandsInterface()`;
`CommandsApi.pushAvlData()` — GET: `catch (Exception e)`; POST: `catch
(JSONException | IOException e)` with the acknowledgment built after the
`try` block. Confirmed with requests against the built classes.*

> **Quirk.** The coordinates of a pushed report pass through a 32-bit float on
> the way to Core (about one metre of rounding), as described in
> `10-service-interfaces.md`, "Commands service". The two forms guard
> different failures: the GET form turns *every* failure after validation into
> 400, while the POST form turns only JSON errors and I/O errors (which
> include remote-call failures) into 400 and lets any other unexpected
> failure escape as HTTP 500. Apart from the fixed texts in the table, the
> body text of these 400s is not normative; a reimplementation SHOULD send
> `Agency ID <agency> is not valid` from both forms.

#### Other commands

**[FEED-149]** (Extended) `GET /command/resetVehicle?v=<id>[&v=<id>…]` makes
each named vehicle unpredictable, in the order given, by calling Core's
`setVehicleUnpredictable` once per `v` value, one call after another. That
operation clears the vehicle's match and removes its predictions; it does
**not** clear the assignment information the vehicle's AVL feed supplies
(`10-service-interfaces.md`, IPC-152), so the vehicle's next AVL report is
matched from scratch and normally makes it predictable again. The endpoint
answers with the acknowledgment `message` = `Vehicle reset`. With no `v` it
calls nothing and still acknowledges. Its purpose is to let an operator force
a mis-matched vehicle to be re-matched by its next AVL report.

Failures: an unknown agency ID gives 400 with the body `Agency ID <agency> is
not valid`; a transport error on a call to Core gives 400 with the transport
error's text; a bad `format` or `Accept` gives 400 with the specific message
of API-010, **after** the vehicles have been reset. Only transport errors are
caught, so any other error raised by Core gives 500 (next Quirk). The calls
are not atomic: when the call for one `v` fails, the vehicles before it in
the list have already been reset and those after it are not processed.
*Source: `CommandsApi.getVehicles()` (`catch (RemoteException e)` only; the
acknowledgment is built after the `try` block);
`CommandsServer.setVehicleUnpredictable()`.*

> **Quirk — unknown vehicle.** For a vehicle ID that Core has never received
> a report for, the Java system answers **500**, not 400 and not an
> acknowledgment: Core creates an empty state record for the ID and then
> fails with a null dereference while recording the vehicle event
> (IPC-152 Quirk); the error is not a transport error, so the endpoint does
> not catch it (`11-rest-api.md`, API-065). The empty state record remains in Core. A
> reimplementation SHOULD answer 400 with a message naming the vehicle and
> create nothing, and MUST NOT answer 200.
> *Source: `CommandsServer.setVehicleUnpredictable()`,
> `VehicleStateManager.getVehicleState()`, `VehicleEvent.create()`; observed
> with a Core stub raising the same error: status 500.*

> **Quirk.** The Java description of this endpoint says it sets the vehicle
> "unpredictable and unassigned". Only the match is cleared.

**[FEED-150]** (Extended) `GET /command/cancelTrip/{tripId}[?at=<date-time>]`
marks the trip as cancelled so that the TripUpdates feed reports it as
`CANCELED` (FEED-048). Steps:

1. Parse `at`, if present and not empty, with the syntax of `DateTimeParam`
   (`11-rest-api.md`, API-072): an ISO-8601 local date-time without zone
   (`yyyy-MM-ddTHH:mm`, optionally `:ss` and a fraction, for example
   `2018-02-02T18:02:00`). If it does not parse, answer 400
   (framework-generated: the body is not normative, API-065). An empty `at=`
   is treated as absent. The parsed value is passed to Core as a local
   date-time, unconverted — the UTC conversion of API-072 is not used here;
   Core interprets it in its own default time zone
   (`10-service-interfaces.md`, IPC-153).
2. Look the trip up through the config service (`10-service-interfaces.md`,
   "Config service": by trip ID, falling back to trip short name). If there is
   none, answer 400 with the message `TripId=<tripId> does not exist.`
3. Call Core's `cancelTrip(tripId, at)`. `at` is only needed to pick the run
   of a no-schedule trip; it is ignored for scheduled trips.
4. Answer 200 with an acknowledgment whose `success` is true and whose
   `message` is `Processed` when Core reported no problem, or otherwise Core's
   text: `TripId id is not currently available` (no vehicle, real or
   schedule-based, is currently matched to that trip) or `vehicle with this
   trip id does not have avl report`.

Failures: an unknown agency ID gives 400 with the body `Agency ID <agency> is
not valid` (the message is not masked here, because the handler catches only
transport errors); a transport error on the trip look-up or on the command
gives 400 with the message `Could not send request to Core server. ` followed
by the transport error's text; a bad `format` or `Accept` gives 400 with the
specific message of API-010, **after** the command has been carried out; any
other error raised by Core gives 500.
*Source: `CommandsApi.cancelTrip()` (`catch (RemoteException e)` only),
`DateTimeParam`; `CommandsServer.cancelTrip()`, `getVehicleStateForTrip()`.*

**[FEED-151]** (Extended) `GET /command/reenableTrip/{tripId}[?at=<date-time>]`
is identical to FEED-150 except that it calls Core's `reenableTrip`, which
clears the cancellation flag.
*Source: `CommandsApi.reenableTrip()`; `CommandsServer.reenableTrip()`.*

> **Quirk.** (a) These two commands change state but use GET; the source says
> so itself ("SHOULD BE POST"). A reimplementation SHOULD accept POST and MAY
> keep GET for compatibility. (b) A refused cancellation still returns HTTP
> 200 with `success="true"`; the caller has to compare `message` with
> `Processed`. A reimplementation SHOULD set `success` to false in that case.
> (c) Step 2 accepts a trip short name but step 3 matches vehicles on trip ID
> only, so cancelling by short name passes validation and then reports
> "not currently available". (d) The API documentation string calls the
> feature experimental. (e) A cancellation exists only in Core's memory: it
> is lost on restart and cannot be set for a trip that no vehicle is yet
> matched to.

### 3.8 Cache API

Diagnostic endpoints that expose the contents of Core's prediction-related
caches to developers and to the prediction-quality pages of the web UI. All
are GET requests under the agency-scoped API root, return JSON or XML by the
standard rules, and map one-to-one onto operations of
`10-service-interfaces.md` ("CacheQuery service", "HoldingTime service",
"PredictionAnalysis service"), which define what Core returns — including
several operations that fail under the default cache configuration.

**[FEED-170]** (Extended) The endpoints, their parameters and their response
shapes MUST be:

| Path under `/command/` | Query parameters | Core operation | Response root → children (attributes) |
|---|---|---|---|
| `kalmanerrorcachekeys` | — | `getKalmanErrorCacheKeys` | `KalmanErrorCacheKeys` → `KalmanErrorCacheKey`* (`tripId`, `stopPathIndex`) |
| `scheduledbasedhistoricalaveragecachekeys` | — | `getScheduledBasedHistoricalAverageCacheKeys` | `HistoricalAverageCacheKeys` → `HistoricalAverageCacheKey`* (`tripId`, `stopPathIndex`) |
| `frequencybasedhistoricalaveragecachekeys` | — | `getFrequencyBasedHistoricalAverageCacheKeys` | same shape; in practice always fails (Core returns nothing) |
| `holdingtimecachekeys` | — | `getHoldingTimeCacheKeys` | `HoldingTimeCacheKeys` → `HoldingTimeCacheKey`* (`stopid`, `vehicleId`, `tripId`) |
| `cacheinfo` | `cachename` | `entriesInCache` | `apiCacheDetails` → child elements `name` (the requested name) and `size` (the Java Core always returns −1, so the Java response is always `{"name":"<cachename>","size":-1}`). If Core reports no such cache (returns nothing), the response is 400 with the body `No cache named:<cachename>` (no space after the colon) |
| `stoparrivaldeparturecachedata` | `stopid`; `date` — the value is never used, but it is still converted: it must be absent or an HTTP-date such as `Tue, 14 Nov 2023 22:13:20 GMT`; any other value, including `2023-11-14` and the empty string, gives 404 (FEED-171) | `getStopArrivalDepartures` | `arrivalDepartures` → `arrivalDeparture`* (`stopId`, `vehicleId`, `time`, `isArrival`, `tripId`, `routeId` — see below, `stopPathIndex`) |
| `triparrivaldeparturecachedata` | `tripId`, `date` (ISO date `yyyy-MM-dd`), `starttime` (int, seconds into day) — all optional | `getTripArrivalDepartures` | as the previous row |
| `historicalaveragecachedata` | `tripId`, `stopPathIndex` (int) | `getHistoricalAverage` | `HistoricalAverage` (`count`, `average`) |
| `getkalmanerrorvalue` | `tripId`, `stopPathIndex` (int) | `getKalmanErrorValue` | intended: the bare number. The Java endpoint never returns it — see the Quirk after FEED-171 |
| `getstoppathpredictions` | `tripId`, `stopPathIndex` (int), `algorithm` (optional filter), `date` (ISO date; computed into a one-day range that Core ignores) | `getCachedTravelTimePredictions` | `predictions` → `prediction`* (`tripId`, `stopPathIndex`, `creationTime`, `predictionTime`, `algorithm`) |
| `getholdingtime` | `stopId`, `vehicleId` | `getHoldTime` | `holdingtime` (`holdingTime`, `creationTime`, `currentTime`, `vehicleId`, `stopId`, `tripId`, `routeId`, `arrivalPredictionUsed`, `arrivalUsed`, `arrivalTime`, `hasN1`, `hasN2`, `hasD1`, `numberPredictionsUsed`) |

Attribute values are copied unchanged from the corresponding Core data
(`10-service-interfaces.md`); null attributes are omitted. Attributes holding
an instant (`time`, `creationTime`, `holdingTime`, `currentTime`,
`arrivalTime`) are date values rendered by the date rule of `11-rest-api.md`,
API-026 (XML Schema `dateTime` in the API server process's default time
zone — `2016-06-20T15:50:00.123Z` when that zone is UTC,
`2016-06-20T11:50:00.123-04:00` when it is `America/New_York`);
`predictionTime` of `prediction` is a decimal number (a predicted travel time
in milliseconds, not an instant). In `holdingtime`
the attributes `hasN1` and `hasN2` are never populated and are always false.
The `arrivalDeparture` element also declares a `scheduledTime` attribute that
is never populated. Its `routeId` attribute is **never present** in the
deployed Java system: Core's arrival/departure record does not carry the
route ID across the service interface (`10-service-interfaces.md`: the field
is not transmitted), so the API always receives none and omits the
attribute. A reimplementation MAY include it. Path names are all lower case
as shown; parameter names are case-sensitive as shown (`stopid` and `stopId`
both occur).
*Source: `CacheApi` (all methods); the `Api*` classes listed in Scope;
`ipc/data/IpcArrivalDeparture.java` (`routeId` is declared `transient`).*

**[FEED-171]** (Extended) Every handler catches every failure that occurs
inside it — Core unreachable, a Core-side error, a null result where the
response class needs a value — and answers HTTP 400. The Java body is the
failure's message as `text/plain`; when the failure has no message there is
no application body and the response is framework-generated
(`11-rest-api.md`, API-065). Specific cases:

| Failure | Status | Java body |
|---|---|---|
| No service connection for the agency ID | 400 | `HTTP 400 Bad Request` (the specific message is masked) |
| Bad `format` or `Accept` | 400 | `HTTP 400 Bad Request` |
| Transport error on the call to Core | 400 | the transport error's text |
| Core returns nothing where a list or record is needed (for example `stoparrivaldeparturecachedata` for a stop with no events) | 400 | the runtime's null-reference text, for example `Cannot invoke "java.util.Collection.iterator()" because "arrivalDepartures" is null` |
| A null-reference error raised inside Core | 400 | none (framework-generated) |
| `cacheinfo` for a cache Core does not know | 400 | `No cache named:<cachename>` |

Parameter conversion happens before the handler runs, so these are **not**
caught by it and are framework-generated responses whose body is not
normative:

| Parameter value | Status |
|---|---|
| `date` of `triparrivaldeparturecachedata` or `getstoppathpredictions` that is not empty and not an ISO date (`date=09-03-2016`) | 400 |
| the same parameter present but empty (`date=`) | no error; treated as absent |
| `date` of `stoparrivaldeparturecachedata` that is not an HTTP-date (`date=2023-11-14`, `date=`) | 404 |
| `stopPathIndex` or `starttime` that is not empty and not an integer (`stopPathIndex=abc`) | 404 |
| `stopPathIndex` or `starttime` present but empty | no error; treated as absent |

The following always or usually fail in the Java system:
`frequencybasedhistoricalaveragecachekeys` (always); the three other key
listings and most forms of `triparrivaldeparturecachedata` under the default
cache implementations; `stoparrivaldeparturecachedata` for a stop with no
events today; `getstoppathpredictions` (always) and `getholdingtime` once Core has used a
history cache (Quirks under IPC-190 and IPC-201 in `10-service-interfaces.md`),
and `getholdingtime` otherwise when there is no holding time for the pair;
`getkalmanerrorvalue` always (next Quirk).
*Source: `CacheApi` catch blocks (`catch (Exception e) { throw
WebUtils.badRequestException(e.getMessage()); }`); `DateParam`; the JAX-RS
conversion of `java.util.Date` and `Integer` query parameters;
`CacheQueryServer`. Every row was observed with requests against the built
classes.*

> **Quirk — `getkalmanerrorvalue` never returns a value.** The handler passes
> the bare number to the response builder, and the packaged web application
> has no serializer for a bare number in either format. Observed: when Core
> returns a value the response is **500** (framework-generated; serialization
> fails after the handler has returned, so its `catch` does not apply); when
> Core returns nothing the response is **200** with `Content-Type:
> application/json` and an **empty body**. A reimplementation SHOULD return
> the number as a JSON number (for example `12.5`) with status 200, and 404
> or 400 when there is no value; no client can depend on the Java
> behaviour.

> **Security note.** A reimplementation MUST apply the standard request
> validation, including the key check, to every Cache API endpoint, as to
> every other endpoint family (`11-rest-api.md`).

### 3.9 Stand-alone GTFS-realtime example writer

**[FEED-190]** (Legacy) `worldbank/gtfsRtExample` is a self-contained
command-line program from a World Bank training project, unrelated to Core
and to the API. It reads rows (vehicle ID, licence plate, latitude, longitude,
time, route ID, speed, heading) from a hard-coded MySQL query — or generates
100 fixed test rows with `-useTestData` — and writes them as a
VehiclePositions `FeedMessage` to a hard-coded file path, once or every
`-polling <seconds>`, in binary or (`-outputHumanReadable`) in text format.
Its database connection settings, output path and operating-system flag are
compile-time constants. Its output differs from the API feed: `incrementality`
is not set, and both the header timestamp and each vehicle timestamp are in
**milliseconds**, which violates GTFS-realtime. A reimplementation MAY omit
it; nothing references it.
*Source: `worldbank/gtfsRtExample/GtfsRealtimeExample.java`,
`DataFetcher.java`, `ConfigurableParameters.java`, `VehicleData.java`.*

## 4. Configuration

All parameters in this table are read by the **API server** process, not by
Core, except where stated.

| Parameter | Type, default, unit | Effect |
|---|---|---|
| `transitclock.api.gtfsRtCacheSeconds` | int, 15, seconds | Maximum age of a cached GTFS-realtime message (FEED-101). Read on every request. |
| `transitclock.api.predictionMaxFutureSecs` | int, 3600, seconds | How far beyond Core time a prediction may lie and still be included in the TripUpdates feed (FEED-020). Read once at start-up. |
| `transitclock.api.includeTripUpdateDelay` | boolean, false | Whether `TripUpdate.delay` is populated (FEED-038). Read once at start-up. |

Parameters owned by other sections that change what the feeds contain:

| Parameter (process) | Type, default | Effect here | Specified in |
|---|---|---|---|
| `transitclock.core.maxPredictionsTimeSecs` (Core) | int, 2700 s | Upper bound on how far ahead AVL-based predictions exist at all | `08-prediction-generation.md` |
| `transitclock.core.useArrivalPredictionsForNormalStops` (Core) | boolean, true | Whether ordinary stops get `arrival` or `departure` events | `08-prediction-generation.md` |
| `transitclock.core.useExactSchedTimeForWaitStops` (Core) | boolean, true | The rider-facing time of wait-stop departures | `08-prediction-generation.md` |
| `transitclock.schedBasedPreds.cancelTripOnTimeout` (Core) | boolean, true | Automatic `CANCELED` trip updates for blocks no vehicle took up (FEED-048) | `08-prediction-generation.md` |
| `transitclock.schedBasedPreds.afterStartTimeMinutes` (Core) | int, 8 min | When that happens | `08-prediction-generation.md` |
| `transitclock.timeout.removeTimedOutVehiclesFromVehicleDataCache` (Core) | boolean, false | Whether timed-out vehicles leave the VehiclePositions feed (FEED-070) | `06-matching.md` |
| `transitclock.avl.queueSize`, `transitclock.avl.numThreads` (Core) | int, 2000; int, 1 | Capacity and concurrency of the queue `pushAvl` feeds | `05-avl-ingestion.md` |

The time zone used for `start_date` and for SIRI times is not a parameter: it
is the time zone of the first agency in the GTFS configuration.

## 5. Porting notes

- **Process boundary.** In Java the feed builders live in the web tier and
  call Core over RMI; the "null on remote failure" paths exist only because of
  that. A Go implementation that links the feed builder into the same process
  as the prediction engine reads the prediction and vehicle stores directly.
  Keep the two-step shape anyway — take a consistent copy of the stores, then
  build the message without holding engine locks — because a build touches
  every prediction.
- **Two clocks.** FEED-027 stamps the header with the API clock, and the
  acceptance tests expect that. Using the engine's clock for the header as
  well would make playback output self-consistent, but it is a deviation
  from Java in playback mode; record it if you choose it.
- **Time zone handling.** Load the agency zone with `time.LoadLocation` and
  use it for `start_date`, `start_time` and SIRI. Java's `yyyyMMdd` and
  `HH:mm:ss` are Go layouts `20060102` and `15:04:05`; the SIRI pattern
  `yyyy-MM-dd'T'HH:mm:ssXXX` is `2006-01-02T15:04:05Z07:00`.
- **Integer conversions.** Millisecond-to-second conversions are truncating
  integer divisions (toward zero). Do not round. The epoch times are all
  positive; `delay` can be negative and is already in seconds when the feed
  reads it.
- **Hash-order output.** Entity order, and which vehicle "wins" when several
  share a trip, come from Java hash-map iteration and cannot be reproduced.
  Tests therefore compare entities as a set keyed by `id` (or by trip and
  vehicle), except for the fixture tests, whose input order is fixed.
- **Text format.** `prototext.MarshalOptions{Multiline: true}` gives an
  equivalent human form; Go's output is deliberately unstable in whitespace,
  which is acceptable because the human form is not normative (FEED-008).
- **JSON/XML response classes.** The SIRI, acknowledgment and cache responses
  are JAXB-annotated classes serialized by the JAX-RS runtime (XML) and MOXy
  (JSON). In Go, define structs with `xml` and `json` tags; XML attributes
  need `xml:",attr"`. Follow `11-rest-api.md` for how attributes, single-item
  lists and nulls appear in JSON.
- **`pushAvl` body.** Decode with `encoding/json` into a struct whose
  optional numeric members are pointers, so "absent" and "0" stay distinct.
  To accept numeric strings as the Java system does (FEED-142), give the
  numeric members a type whose `UnmarshalJSON` accepts both a JSON number and
  a JSON string containing one (`json.Number` with the `,string` option does
  not accept both). A pointer member also decodes JSON `null` as "absent",
  which the Java system rejects; reject it explicitly or document the
  difference.
- **Error responses.** Follow `11-rest-api.md`, API-065: for the 404, 405,
  406 and 500 responses and the parameter-conversion failures only the status
  is part of the contract; send a short plain-text or JSON message and never
  a stack trace. Send the three CORS headers of FEED-006 from one place
  (middleware), on every response, so that each appears exactly once.
- **Golden fixtures.** The two `.pb` files are the strongest compatibility
  check available without a running Java system; wire them into the Go test
  suite first.

## 6. Acceptance tests

Paths of existing tests are relative to
`transitclockApi/src/test/java/org/transitclock/api/`.

### Common test setup

Unless a test says otherwise:

- The agency ID is `wmata`, the agency time zone is `America/New_York`, and
  the API server's default time zone is also `America/New_York`.
- The API clock is fixed at `T` = 1700000000000 ms (2023-11-14T22:13:20Z,
  17:13:20 local, UTC−5).
- `transitclock.api.includeTripUpdateDelay` = false and
  `transitclock.api.predictionMaxFutureSecs` = 3600.
- The **base prediction** `P(tripId, stopId, seq, predictionTime, avlTime)`
  has `routeId` = `5A`, `vehicleId` = `V-<tripId>`, `tripStartEpochTime` =
  `avlTime`, `freqStartTime` = 0, `isArrival` = false, `delay` = null, and
  `isTripUnscheduled`, `schedBasedPred`, `isDelayed`,
  `lateAndSubsequentTripSoMarkAsUncertain`, `isCanceled` all false.
- The **base vehicle** `V(id, gpsTime)` has `licensePlate` = `PLATE-<id>`,
  latitude 38.9, longitude −77.0 (float32), `heading` = NaN, `speed` = NaN,
  `routeId` = `5A`, `tripId` = `trip-<id>`, `tripStartEpochTime` = `gpsTime`,
  `freqStartTime` = 0, `isTripUnscheduled` = false, `isCanceled` = false,
  `predictable` = true, `atStop` = false, `atOrNextStopId` = `STOP-1`,
  `atOrNextGtfsStopSeq` = 7.

These definitions are those of `gtfsRealtime/GtfsRtTestSupport.java`. Tests in
6.1 to 6.3 exercise the feed build directly, given a set of predictions or
vehicles; tests in 6.5 onward exercise HTTP endpoints with the valid API key
`test-key`, so that the API root is `/key/test-key/agency/wmata` (written `…`
where the test abbreviates it).

### 6.1 TripUpdates feed build

#### AT-FEED-001 — No predictions gives a header and no entities

- Covers: FEED-002, FEED-027
- Source: existing test `gtfsRealtime/GtfsRtTripFeedTest.java` `emptyMapProducesValidHeaderAndNoEntities()`

Given Core holds no predictions
When the TripUpdates feed is built
Then `header.gtfs_realtime_version` is `1.0`
And `header.incrementality` is present and equals `FULL_DATASET`
And `header.timestamp` is 1700000000
And the message has 0 entities

#### AT-FEED-002 — One prediction, one field varied at a time

- Covers: FEED-025, FEED-031, FEED-032, FEED-034, FEED-037, FEED-038, FEED-041, FEED-042, FEED-043, FEED-045, FEED-046, FEED-048
- Source: existing tests in `gtfsRealtime/GtfsRtTripFeedTest.java`, one per row, named in the last column

Given Core holds exactly one prediction, `P("trip-1", "S1", 3, T + 60000, T)`
with the change stated in the row
When the TripUpdates feed is built
Then the message has 1 entity whose `trip_update` satisfies the row

| # | Change to the base prediction | Expected | Existing test method |
|---|---|---|---|
| 1 | none | 1 `stop_time_update` with `stop_sequence` 3, `stop_id` `S1`, `departure.time` 1700000060, no `departure.uncertainty`; `trip.schedule_relationship` = `SCHEDULED` | `scheduledPredictionHasNoUncertaintyAndScheduledRelationship` |
| 2 | `schedBasedPred` = true | `departure.uncertainty` = 300 | `schedBasedPredictionGetsUncertainty300` |
| 3 | `isDelayed` = true | `departure.uncertainty` = 301 | `delayedPredictionGetsUncertainty301` |
| 4 | `lateAndSubsequentTripSoMarkAsUncertain` = true | `departure.uncertainty` = 302 | `lateAndSubsequentPredictionGetsUncertainty302WhenNotDelayed` |
| 5 | `lateAndSubsequentTripSoMarkAsUncertain` = true and `isDelayed` = true | `departure.uncertainty` = 301 | `delayedTakesPrecedenceOverLateAndSubsequent` |
| 6 | `isCanceled` = true | `trip.schedule_relationship` = `CANCELED`; 0 `stop_time_update`s | `canceledTripSuppressesStopTimeUpdates` |
| 7 | `isTripUnscheduled` = true | `trip.schedule_relationship` = `UNSCHEDULED` | `unscheduledTripSetsUnscheduledRelationship` |
| 8 | `freqStartTime` = 1700000000000 | `trip.start_time` = `17:13:20` | `frequencyBasedTripSetsStartTime` |
| 9 | `isArrival` = true | the `stop_time_update` has `arrival` and has no `departure` | `arrivalPredictionUsesArrivalEvent` |
| 10 | none | `trip_update.timestamp` = 1700000000 | `avlTimestampIsConvertedToSeconds` |
| 11 | `delay` = 120 | `trip_update.delay` is not present | `delayIsNotIncludedByDefault` |

#### AT-FEED-003 — Stop time updates are ordered by stop sequence; one entity per trip

- Covers: FEED-022, FEED-025, FEED-040
- Source: existing tests `gtfsRealtime/GtfsRtTripFeedTest.java` `multipleStopTimeUpdatesAreSortedByGtfsStopSeq()`, `multipleTripsProduceMultipleEntities()`

Given Core holds, for trip `trip-1`, the predictions `P("trip-1", "S3", 3, T + 60000, T)`, `P("trip-1", "S1", 1, T + 60000, T)` and `P("trip-1", "S2", 2, T + 60000, T)`, supplied in that order
When the TripUpdates feed is built
Then the single `trip_update` has 3 `stop_time_update`s whose `stop_id`s are, in order, `S1`, `S2`, `S3`

Given instead Core holds `P("trip-1", "S1", 1, T + 60000, T)` and `P("trip-2", "S1", 1, T + 60000, T)`
When the TripUpdates feed is built
Then the message has 2 entities

#### AT-FEED-004 — start_date follows the calendar date of the trip start, not the service date

- Covers: FEED-033, FEED-073
- Source: derived. Local midnight of 2023-11-14 in `America/New_York` is epoch second 1699938000 (1700000000 − 17 h 13 min 20 s = 1700000000 − 62000); local midnight of 2023-11-15 is 1700024400. No daylight-saving change occurs in the interval. The last row is on 2025-11-02, when daylight saving time ends at 02:00; local midnight is 1762056000.

Given a trip whose scheduled start time-of-day is the first column
And Core time, when the prediction is generated, is the second column
When `tripStartEpochTime` is computed and the feed is built
Then `trip.start_date` is the last column

| Trip start (s after midnight) | Core time (local; epoch s) | Step 1: start placed on Core time's calendar day (epoch s) | Step 2: ±20 h adjustment | `tripStartEpochTime` (ms) | `start_date` |
|---|---|---|---|---|---|
| 61800 (17:10:00) | Nov 14 17:13:20; 1700000000 | 1699938000 + 61800 = 1699999800 | 200 s behind: none | 1699999800000 | `20231114` |
| 85800 (23:50:00) | Nov 15 00:30:00; 1700026200 | 1700024400 + 85800 = 1700110200 | 84000 s (23 h 20 min) ahead, more than 20 h: minus 86400 → 1700023800 | 1700023800000 | `20231114` |
| 90600 (25:10:00), service day Nov 14 | Nov 15 00:30:00; 1700026200 | hour 25 mod 24 = 1: 1700024400 + 4200 = 1700028600 | 2400 s ahead: none | 1700028600000 | `20231115` |
| 90600 (25:10:00), service day Nov 14 | Nov 14 23:40:00; 1700023200 | 1699938000 + 4200 = 1699942200 | 81000 s (22 h 30 min) behind, more than 20 h: plus 86400 → 1700028600 | 1700028600000 | `20231115` |
| 85800 (23:50:00), service day Nov 1, 2025 | Nov 2 00:30:00 EDT; 1762057800 | 23:50:00 EST on Nov 2 = 1762145400 | 87600 s (24 h 20 min) ahead, more than 20 h: minus 86400 → 1762059000 (Nov 2 00:50:00 EDT) | 1762059000000 | `20251102` |

The last row follows from the fixed 24-hour step on the 25-hour day; the service
date is `20251101`, and a reimplementation that reports service dates expects
that. Rows 3 and 4 are the Quirk of FEED-033: the GTFS service date of that trip is
`20231114`. A reimplementation that adopts the recommendation there expects
`20231114` in rows 3 and 4 and MUST document the deviation.

#### AT-FEED-005 — A frequency-based trip yields one entity per run, identified by vehicle

- Covers: FEED-023, FEED-026, FEED-032, FEED-040
- Source: derived from `GtfsRtTripFeed.createMessage(Map)`. Times of day: 1699999800000 ms = 17:10:00 local; 1700001000000 ms = 1699938000 s + 63000 s = 17:30:00 local.

Given Core holds these predictions for no-schedule trip `F1` on route `LOOP`, all for vehicle `7001` with `avlTime` 1699999985000, `tripStartEpochTime` 1699999200000, `isTripUnscheduled` = true and `isArrival` = true:

| stopId | seq | predictionTime (ms) | freqStartTime (ms) |
|---|---|---|---|
| L4 | 4 | 1700000090000 | 1699999800000 |
| L5 | 5 | 1700000210000 | 1699999800000 |
| L1 | 1 | 1700001000000 | 1700001000000 |
| L2 | 2 | 1700001120000 | 1700001000000 |

When the TripUpdates feed is built
Then the message has 2 entities, and both have `id` = `7001`
And one has `trip.trip_id` = `F1`, `trip.start_time` = `17:10:00`, `trip.schedule_relationship` = `UNSCHEDULED`, and `stop_time_update`s for `L4` (`arrival.time` 1700000090) then `L5` (`arrival.time` 1700000210)
And the other has `trip.trip_id` = `F1`, `trip.start_time` = `17:30:00`, and `stop_time_update`s for `L1` (`arrival.time` 1700001000) then `L2` (`arrival.time` 1700001120)
And no entity has `id` = `F1`

A reimplementation that adopts the recommendation of FEED-026 expects two
distinct entity IDs instead, and the same two `trip_update`s.

#### AT-FEED-006 — Uncertainty sentinel for every combination of flags

- Covers: FEED-045
- Source: derived from `GtfsRtTripFeed.createTripUpdate()`: the value starts unset, is set to 300 if `schedBasedPred`, then overwritten with 302 if `lateAndSubsequentTripSoMarkAsUncertain`, then overwritten with 301 if `isDelayed`. Rows 1, 2, 3, 5 and 7 are also asserted by the existing tests listed in AT-FEED-002.

| `schedBasedPred` | `lateAndSubsequent…` | `isDelayed` | `uncertainty` |
|---|---|---|---|
| false | false | false | not set |
| true | false | false | 300 |
| false | true | false | 302 |
| true | true | false | 302 |
| false | false | true | 301 |
| true | false | true | 301 |
| false | true | true | 301 |
| true | true | true | 301 |

#### AT-FEED-007 — Only the first prediction decides trip-level fields

- Covers: FEED-030, FEED-034, FEED-036, FEED-037, FEED-048
- Source: derived from `GtfsRtTripFeed.createTripUpdate()`, which reads `preds.get(0)` after the sort by stop sequence.

Given Core holds `P("trip-1", "S2", 2, T + 120000, T − 5000)` with `isCanceled` = true and `vehicleId` = `X`
And `P("trip-1", "S1", 1, T + 60000, T − 9000)` with `isCanceled` = false and `vehicleId` = `Y`
When the TripUpdates feed is built
Then the entity `trip-1` has `trip.schedule_relationship` = `SCHEDULED`
And `vehicle.id` = `Y`
And `timestamp` = 1699999991 (1700000000000 − 9000 = 1699999991000 ms)
And 2 `stop_time_update`s, for `S1` then `S2`

Given instead the `isCanceled` values are swapped (true on the `S1` prediction, false on `S2`)
When the TripUpdates feed is built
Then the entity `trip-1` has `trip.schedule_relationship` = `CANCELED` and 0 `stop_time_update`s

#### AT-FEED-008 — Millisecond times are truncated to seconds

- Covers: FEED-027, FEED-037, FEED-043, FEED-081
- Source: derived; integer division by 1000.

| Input (ms) | Output (s) |
|---|---|
| 1700000185500 | 1700000185 |
| 1700000060999 | 1700000060 |
| 1700000060000 | 1700000060 |

The table applies to `header.timestamp`, `trip_update.timestamp`,
`arrival.time`, `departure.time` and `vehicle.timestamp`.

#### AT-FEED-009 — TripUpdate.delay is emitted only when enabled

- Covers: FEED-038
- Source: derived from `GtfsRtTripFeed.createTripUpdate()`; the disabled case is the existing test `delayIsNotIncludedByDefault()`.

| `transitclock.api.includeTripUpdateDelay` | `first.delay` | `trip_update.delay` |
|---|---|---|
| false | 120 | not set |
| true | 120 | 120 |
| true | −45 | −45 |
| true | null | not set |
| true | 0 | 0 (present) |

In every row no `StopTimeEvent` has `delay`.

#### AT-FEED-010 — Horizon and the absence of other filters

- Covers: FEED-020, FEED-021
- Source: derived from `PredictionsServer.getAllPredictions()` and the clone constructor of `IpcPredictionsForRouteStopDest` (`if (prediction.getPredictionTime() > maxSystemTimeForPrediction) break`).

Given Core time is 1700000000000 ms and `transitclock.api.predictionMaxFutureSecs` = 3600, so the limit is 1700003600000 ms
And Core holds one prediction list with predictions, in ascending time order, for trips `A`, `B`, `C` and `D` at 1699999970000, 1700000600000, 1700003600000 and 1700003600001 ms
When the TripUpdates feed is built
Then there are entities for `A` (30 s in the past), `B` and `C` (exactly at the limit)
And there is no entity for `D`

Given the prediction for `A` is the arrival at the last stop of its trip
Then it is still present

#### AT-FEED-011 — Predictions of two vehicles for the same trip are merged

- Covers: FEED-022, FEED-025
- Source: derived from `GtfsRtTripFeed.getPredictionsPerTrip()` (grouping key is the trip ID only). This pins a Quirk; a reimplementation that adopts the recommendation under FEED-026 expects two entities instead.

Given Core holds, for scheduled trip `trip-1`, `P(…, "S4", 4, T + 60000, T)` and `P(…, "S5", 5, T + 180000, T)` with `vehicleId` = `1001`
And `P(…, "S5", 5, T + 900000, T)` and `P(…, "S6", 6, T + 1020000, T)` with `vehicleId` = `1002`
When the TripUpdates feed is built
Then there is exactly 1 entity, with `id` = `trip-1` and `vehicle.id` = `1001`
And it has 4 `stop_time_update`s with `stop_sequence` 4, 5, 5, 6
And the two elements with `stop_sequence` 5 have times 1700000180 and 1700000900 (their relative order is not specified)

#### AT-FEED-012 — Worked example

- Covers: FEED-022 to FEED-051
- Source: derived; the arithmetic is given with the example in section 3.3.

Given Core holds exactly the ten predictions of the table in section 3.3, "Worked example"
When the TripUpdates feed is built at API clock 1700000000000 ms
Then the message, parsed, equals the text-format message shown there, comparing entities as an unordered collection
And every field not shown there is absent

### 6.2 Golden fixtures

#### AT-FEED-020 — TripUpdates golden fixture

- Covers: FEED-001, FEED-002, FEED-025, FEED-027, FEED-030 to FEED-046
- Source: existing test `gtfsRealtime/GoldenFixtureTest.java` `tripUpdatesMatchGoldenFixture()`; fixture `transitclockApi/src/test/resources/gtfsrt/trip_updates_baseline.pb` (299 bytes, SHA-256 `0d13ff7806a261a950a51b5ba8aa856c9b6346015211138e7bf112e683a8c5ec`)

Given Core holds these predictions, with trips supplied to the build in the order `trip-A`, `trip-B`, `trip-C`:

| Prediction | Change to base |
|---|---|
| `P("trip-A", "STOP-1", 1, T + 60000, T)` | none |
| `P("trip-A", "STOP-2", 2, T + 180000, T)` | none |
| `P("trip-A", "STOP-3", 3, T + 300000, T)` | `isArrival` = true |
| `P("trip-B", "STOP-1", 1, T + 90000, T)` | `isDelayed` = true |
| `P("trip-C", "STOP-1", 1, T + 120000, T)` | `schedBasedPred` = true |

When the TripUpdates feed is built and serialized in binary form
Then the bytes are identical to the fixture file, which decodes to:

```
header {
  gtfs_realtime_version: "1.0"
  incrementality: FULL_DATASET
  timestamp: 1700000000
}
entity {
  id: "trip-A"
  trip_update {
    trip {
      trip_id: "trip-A"
      start_date: "20231114"
      schedule_relationship: SCHEDULED
      route_id: "5A"
    }
    stop_time_update {
      stop_sequence: 1
      departure {
        time: 1700000060
      }
      stop_id: "STOP-1"
      schedule_relationship: SCHEDULED
    }
    stop_time_update {
      stop_sequence: 2
      departure {
        time: 1700000180
      }
      stop_id: "STOP-2"
      schedule_relationship: SCHEDULED
    }
    stop_time_update {
      stop_sequence: 3
      arrival {
        time: 1700000300
      }
      stop_id: "STOP-3"
      schedule_relationship: SCHEDULED
    }
    vehicle {
      id: "V-trip-A"
    }
    timestamp: 1700000000
  }
}
entity {
  id: "trip-B"
  trip_update {
    trip {
      trip_id: "trip-B"
      start_date: "20231114"
      schedule_relationship: SCHEDULED
      route_id: "5A"
    }
    stop_time_update {
      stop_sequence: 1
      departure {
        time: 1700000090
        uncertainty: 301
      }
      stop_id: "STOP-1"
      schedule_relationship: SCHEDULED
    }
    vehicle {
      id: "V-trip-B"
    }
    timestamp: 1700000000
  }
}
entity {
  id: "trip-C"
  trip_update {
    trip {
      trip_id: "trip-C"
      start_date: "20231114"
      schedule_relationship: SCHEDULED
      route_id: "5A"
    }
    stop_time_update {
      stop_sequence: 1
      departure {
        time: 1700000120
        uncertainty: 300
      }
      stop_id: "STOP-1"
      schedule_relationship: SCHEDULED
    }
    vehicle {
      id: "V-trip-C"
    }
    timestamp: 1700000000
  }
}
```

The first bytes of the file are `0a 0d 0a 03 31 2e 30 10 00 18 80 e2 cf aa
06`: the header, including the explicitly present `incrementality` (`10 00`).
The byte comparison requires the entity order `trip-A`, `trip-B`, `trip-C`;
the Java test obtains it by passing an insertion-ordered map. A
reimplementation that sorts entities by ID (FEED-024) produces the same
order.

#### AT-FEED-021 — VehiclePositions golden fixture

- Covers: FEED-001, FEED-002, FEED-071 to FEED-085
- Source: existing test `gtfsRealtime/GoldenFixtureTest.java` `vehiclePositionsMatchGoldenFixture()`; fixture `transitclockApi/src/test/resources/gtfsrt/vehicle_positions_baseline.pb` (401 bytes, SHA-256 `8cb6b80b65550d4e9a874f432ec5cf32563a6001cf31c9a4b67f81e0915fc512`)

Given Core returns these vehicles in this order, each a base vehicle with `gpsTime` = `T` and the stated changes:

| id | predictable | atStop | latitude, longitude (float32) | speed | heading | atOrNextGtfsStopSeq | atOrNextStopId |
|---|---|---|---|---|---|---|---|
| `V-AT-STOP` | true | true | 38.9012, −77.0369 | 12.5 | 95.0 | 7 | `STOP-7` |
| `V-IN-TRANSIT` | true | false | 38.8951, −77.0364 | 18.2 | 180.0 | 8 | `STOP-8` |
| `V-UNPREDICTABLE` | false | false | 38.8895, −77.0353 | 0.0 | NaN | null | `STOP-X` |

When the VehiclePositions feed is built and serialized in binary form
Then the bytes are identical to the fixture file, which decodes to:

```
header {
  gtfs_realtime_version: "1.0"
  incrementality: FULL_DATASET
  timestamp: 1700000000
}
entity {
  id: "V-AT-STOP"
  vehicle {
    trip {
      trip_id: "trip-V-AT-STOP"
      start_date: "20231114"
      schedule_relationship: SCHEDULED
      route_id: "5A"
    }
    position {
      latitude: 38.9012
      longitude: -77.0369
      bearing: 95
      speed: 12.5
    }
    current_stop_sequence: 7
    current_status: STOPPED_AT
    timestamp: 1700000000
    stop_id: "STOP-7"
    vehicle {
      id: "V-AT-STOP"
      license_plate: "PLATE-V-AT-STOP"
    }
  }
}
entity {
  id: "V-IN-TRANSIT"
  vehicle {
    trip {
      trip_id: "trip-V-IN-TRANSIT"
      start_date: "20231114"
      schedule_relationship: SCHEDULED
      route_id: "5A"
    }
    position {
      latitude: 38.8951
      longitude: -77.0364
      bearing: 180
      speed: 18.2
    }
    current_stop_sequence: 8
    current_status: IN_TRANSIT_TO
    timestamp: 1700000000
    stop_id: "STOP-8"
    vehicle {
      id: "V-IN-TRANSIT"
      license_plate: "PLATE-V-IN-TRANSIT"
    }
  }
}
entity {
  id: "V-UNPREDICTABLE"
  vehicle {
    trip {
      trip_id: "trip-V-UNPREDICTABLE"
      start_date: "20231114"
      schedule_relationship: SCHEDULED
      route_id: "5A"
    }
    position {
      latitude: 38.8895
      longitude: -77.0353
      speed: 0
    }
    timestamp: 1700000000
    stop_id: "STOP-X"
    vehicle {
      id: "V-UNPREDICTABLE"
      license_plate: "PLATE-V-UNPREDICTABLE"
    }
  }
}
```

Note what the third entity pins: `speed: 0` is present, `bearing` is absent,
`stop_id` is present although the vehicle is not predictable, and
`current_status` and `current_stop_sequence` are absent.

### 6.3 VehiclePositions feed build

#### AT-FEED-022 — No vehicles gives a header and no entities

- Covers: FEED-071
- Source: existing test `gtfsRealtime/GtfsRtVehicleFeedTest.java` `emptyCollectionProducesValidHeaderAndNoEntities()`

Given Core returns no vehicles
When the VehiclePositions feed is built
Then `header.gtfs_realtime_version` is `1.0`, `header.incrementality` is `FULL_DATASET`, `header.timestamp` is 1700000000
And the message has 0 entities

#### AT-FEED-023 — One vehicle, one field varied at a time

- Covers: FEED-072, FEED-073, FEED-077, FEED-078, FEED-081, FEED-082, FEED-083, FEED-084
- Source: existing tests in `gtfsRealtime/GtfsRtVehicleFeedTest.java`, one per row

Given Core returns exactly one vehicle, the base vehicle `V("V1", T)` with the change stated in the row
When the VehiclePositions feed is built
Then the message has 1 entity whose `vehicle` satisfies the row

| # | Change to the base vehicle | Expected | Existing test method |
|---|---|---|---|
| 1 | `atStop` = true | `current_status` = `STOPPED_AT`; `current_stop_sequence` = 7; `stop_id` = `STOP-1` | `predictableAtStopProducesStoppedAtStatus` |
| 2 | none | `current_status` = `IN_TRANSIT_TO`; `current_stop_sequence` = 7 | `predictableInTransitProducesInTransitToStatus` |
| 3 | `predictable` = false | `current_status` not present; `current_stop_sequence` not present | `unpredictableVehicleHasNoCurrentStatusAndNoStopSequence` |
| 4 | `isCanceled` = true | `trip.schedule_relationship` = `SCHEDULED` (Quirk under FEED-073) | `canceledTripSetsCanceledScheduleRelationship` |
| 5 | `isTripUnscheduled` = true | `trip.schedule_relationship` = `UNSCHEDULED` | `unscheduledTripSetsUnscheduledScheduleRelationship` |
| 6 | `freqStartTime` = 1700000000000 | `trip.start_time` = `17:13:20`; `trip.start_date` = `20231114` | `frequencyBasedTripSetsStartTime` |
| 7 | none (heading and speed NaN) | `position.bearing` not present; `position.speed` not present | `headingAndSpeedAreOmittedWhenNaN` |
| 8 | `heading` = 123.4, `speed` = 8.5 (float32) | `position.bearing` = 123.4; `position.speed` = 8.5 (float32 equality) | `headingAndSpeedAreSetWhenFinite` |
| 9 | id `V9` | `vehicle.license_plate` = `PLATE-V9` | `licensePlatePropagatesToVehicleDescriptor` |
| 10 | none | `timestamp` = 1700000000 | `gpsTimestampIsConvertedToSeconds` |

#### AT-FEED-024 — Entities follow the order Core returned the vehicles

- Covers: FEED-072
- Source: existing test `gtfsRealtime/GtfsRtVehicleFeedTest.java` `multipleVehiclesProduceMultipleEntitiesInOrder()`

Given Core returns the base vehicles `VA`, `VB`, `VC` in that order
When the VehiclePositions feed is built
Then the message has 3 entities with `id`s `VA`, `VB`, `VC` in that order

#### AT-FEED-025 — A vehicle without a match has no trip, stop or status

- Covers: FEED-073, FEED-077, FEED-082, FEED-083, FEED-084
- Source: derived from `GtfsRtVehicleFeed.createVehiclePosition()` and the no-match branch of the `IpcVehicleGtfsRealtime` constructor.

| `routeId` | `licensePlate` | `atOrNextStopId` | `predictable` | Expected |
|---|---|---|---|---|
| null | null | null | false | no `trip`; `vehicle` has only `id`; no `stop_id`; no `current_status`; no `current_stop_sequence`; `position` and `timestamp` present |
| empty string | `ABC123` | null | false | no `trip`; `vehicle.license_plate` = `ABC123` |

#### AT-FEED-026 — Which vehicles are listed

- Covers: FEED-070
- Source: derived from `VehicleDataCache.getVehicles()` (excludes only vehicles whose AVL report is schedule-based) and `TimeoutHandlerModule` (removal only when the parameter is true).

Given Core's vehicle cache holds vehicle `4012` (predictable, last report 10 s ago), vehicle `4020` (never matched, last report 1 hour ago) and the schedule-based vehicle `block_B9_schedBasedVehicle`
And `transitclock.timeout.removeTimedOutVehiclesFromVehicleDataCache` = false
When the VehiclePositions feed is built
Then the entity `id`s are exactly `4012` and `4020`

#### AT-FEED-027 — Worked example

- Covers: FEED-070 to FEED-085
- Source: derived; see section 3.4, "Worked example".

Given Core's vehicle cache is the table in section 3.4, "Worked example"
When the VehiclePositions feed is built at API clock 1700000000000 ms
Then the message, parsed, equals the text-format message shown there, comparing entities as an unordered collection

### 6.4 Feed cache

#### AT-FEED-040 — Cache look-up, expiry and keying

- Covers: FEED-100, FEED-101
- Source: existing tests in `gtfsRealtime/DataCacheTest.java`, named per row. Times are API-clock milliseconds; `T0` = 1000000; the cache period is 15 s.

| # | Steps | Expected | Existing test method |
|---|---|---|---|
| 1 | Look up `wmata` in an empty cache | nothing | `getReturnsNullWhenEmpty` |
| 2 | At `T0` store message M for `wmata`; at `T0` look up `wmata` | M (the same message) | `putThenGetReturnsCachedValue` |
| 3 | At `T0` store M; at `T0` + 14000 look up | M | `getWithinTtlReturnsCachedValue` |
| 4 | At `T0` store M; at `T0` + 16000 look up twice | nothing, both times | `getAfterTtlEvictsAndReturnsNull` |
| 5 | At `T0` store M1; at `T0` + 16000 store M2 and look up | M2 | `putOverwritesExpiredEntry` |
| 6 | At `T0` store MA for `agency-a` and MB for `agency-b`; look up `agency-a`, `agency-b`, `agency-c` | MA, MB, nothing | `cacheIsKeyedByAgency` |

#### AT-FEED-041 — The expiry boundary is inclusive

- Covers: FEED-101, FEED-103
- Source: derived from `DataCache.get()`: the entry is discarded when `timeCreated < now − maxCacheSeconds × 1000`.

Given a message stored for `wmata` at API clock 1000000 ms

| Look-up time (ms) | Cache period (s) | `now − period × 1000` | Result |
|---|---|---|---|
| 1015000 | 15 | 1000000; 1000000 < 1000000 is false | hit |
| 1015001 | 15 | 1000001; 1000000 < 1000001 is true | miss; entry removed |
| 1000000 | 0 | 1000000; false | hit |
| 1000001 | 0 | 1000001; true | miss |

#### AT-FEED-042 — Requests within the cache period get the same build

- Covers: FEED-100, FEED-101, FEED-102, FEED-103
- Source: derived from `GtfsRtTripFeed.getPossiblyCachedMessage()`.

Given `transitclock.api.gtfsRtCacheSeconds` = 15 and an empty cache
And Core holds `P("trip-1", "S1", 1, 1700000060000, 1700000000000)`
When `GET /command/gtfs-rt/tripUpdates` is requested at API clock 1700000000000
And Core's predictions are then replaced by `P("trip-2", "S1", 1, 1700000070000, 1700000005000)`
And the same URL is requested at API clock 1700000010000
Then both responses have identical bodies, with `header.timestamp` = 1700000000 and the single entity `trip-1`
And a request for `…/gtfs-rt/tripUpdates?format=human` at API clock 1700000010000 renders the cached message (it contains `trip-1`) without a new build
And Core was asked for predictions once
And a request for `…/gtfs-rt/vehiclePositions` at API clock 1700000010000 triggers its own build, because the two feeds have separate caches

When the same URL is then requested at API clock 1700000015001
Then the body has `header.timestamp` = 1700000015 and the single entity `trip-2`

#### AT-FEED-043 — Concurrent first requests share one build

- Covers: FEED-102
- Source: derived from the double-checked locking in `getPossiblyCachedMessage()`. The expected result is a property, not a transcript.

Given an empty cache and a Core whose "all predictions" operation takes 2 seconds
When 10 requests for `…/gtfs-rt/tripUpdates` arrive within the first second
Then Core's "all predictions" operation is invoked exactly once
And all 10 responses have identical bodies

### 6.5 GTFS-realtime endpoints over HTTP

For these tests Core is replaced by a stub that returns the vehicles of
AT-FEED-021 and the predictions of AT-FEED-020.

#### AT-FEED-050 — Binary responses

- Covers: FEED-003, FEED-005, FEED-006, FEED-007
- Source: existing tests `rootResources/GtfsRealtimeApiResourceTest.java` `vehiclePositionsBinaryIsParseableFeedMessage()`, `tripUpdatesBinaryIsParseableFeedMessage()`

When `GET /key/test-key/agency/wmata/command/gtfs-rt/vehiclePositions` is requested
Then the status is 200 and the `Content-Type` is `application/octet-stream`
And the body parses as a `FeedMessage` whose first entity has a `vehicle` whose `vehicle.id` starts with `V-`

When `GET /key/test-key/agency/wmata/command/gtfs-rt/tripUpdates` is requested
Then the status is 200 and the `Content-Type` is `application/octet-stream`
And the body parses as a `FeedMessage` with at least 1 entity, the first of which has a `trip_update` with at least 1 `stop_time_update`

#### AT-FEED-051 — Human-readable responses

- Covers: FEED-005, FEED-006, FEED-008
- Source: existing tests `rootResources/GtfsRealtimeApiResourceTest.java` `vehiclePositionsHumanIsTextWithExpectedSubstring()`, `tripUpdatesHumanIsTextWithExpectedSubstring()`

When `GET …/command/gtfs-rt/vehiclePositions?format=human` is requested
Then the status is 200 and the `Content-Type` is `text/plain`
And the body contains the substrings `vehicle` and `V-AT-STOP`

When `GET …/command/gtfs-rt/tripUpdates?format=human` is requested
Then the status is 200 and the `Content-Type` is `text/plain`
And the body contains the substrings `trip_update` and `trip-A`

#### AT-FEED-052 — Only the exact value "human" selects text

- Covers: FEED-005
- Source: derived from `GtfsRealtimeApi` (`"human".equals(format)`).

| Query string | `Content-Type` | Status |
|---|---|---|
| (none) | `application/octet-stream` | 200 |
| `format=human` | `text/plain` | 200 |
| `format=HUMAN` | `application/octet-stream` | 200 |
| `format=json` | `application/octet-stream` | 200 |
| `format=binary` | `application/octet-stream` | 200 |

#### AT-FEED-053 — An invalid API key is rejected

- Covers: FEED-004
- Source: existing test `rootResources/GtfsRealtimeApiResourceTest.java` `invalidApiKeyIsRejected()`

When `GET /key/wrong-key/agency/wmata/command/gtfs-rt/vehiclePositions` is requested
Then the status is 401

#### AT-FEED-054 — Failure to reach Core is a server error, not an empty feed

- Covers: FEED-009
- Source: existing test `rootResources/GtfsRealtimeApiResourceTest.java` `rmiFailureSurfacesServerError()`

Given Core's vehicle operation fails with a remote error
When `GET /key/test-key/agency/wmata/command/gtfs-rt/vehiclePositions` is requested
Then the status is 500

And (derived) a second request made after Core recovers returns 200 with the vehicles, showing that the failure was not cached.

And (derived; observed against the packaged web application) the same holds for `…/gtfs-rt/tripUpdates` when Core's "all predictions" operation fails with a remote error: status 500.

And (derived; observed) `GET /key/test-key/agency/nosuch/command/gtfs-rt/tripUpdates` and `…/agency/nosuch/command/gtfs-rt/vehiclePositions`, where no service connection can be obtained for `nosuch`, both answer 500 — not 400 as the JSON/XML endpoints do.

In every case only the status is asserted; the body and `Content-Type` of the error response are not normative (`11-rest-api.md`, API-065). A reimplementation may answer 503 instead of 500.

#### AT-FEED-055 — Non-ASCII identifiers in the human form

- Covers: FEED-008
- Source: derived from `OctalDecoder.convertOctalEscapedString()`: the text formatter writes `é` (UTF-8 bytes C3 A9) as `\303\251`, and the decoder turns that back into the two bytes.

Given Core holds one prediction with `stopId` = `Café-1`
When `GET …/command/gtfs-rt/tripUpdates?format=human` is requested
Then the body contains `stop_id: "Café-1"` encoded as UTF-8
And the body does not contain `\303`

#### AT-FEED-056 — CORS headers on every feed response

- Covers: FEED-006
- Source: recorded by running the packaged web application (with its servlet filter) in an embedded Tomcat 10.1; derived from `ApiOriginFilter.doFilter()` and the `web.xml` filter-mapping `/*`.

For each request below the response has **exactly one** header `Access-Control-Allow-Origin` and its value is `*`. In the Java system it also has exactly one `Access-Control-Allow-Methods: GET, POST, DELETE, PUT` and exactly one `Access-Control-Allow-Headers: Content-Type` (SHOULD for a reimplementation).

| Request | Status | `Content-Type` |
|---|---|---|
| `GET /key/test-key/agency/wmata/command/gtfs-rt/tripUpdates` | 200 | `application/octet-stream` |
| `GET …/gtfs-rt/tripUpdates?format=human` | 200 | `text/plain` |
| `GET …/gtfs-rt/vehiclePositions` | 200 | `application/octet-stream` |
| `GET …/gtfs-rt/vehiclePositions?format=human` | 200 | `text/plain` |
| `GET /key/wrong-key/agency/wmata/command/gtfs-rt/tripUpdates` | 401 | `text/plain`; body `Application key "wrong-key" is not valid.` |
| `GET …/gtfs-rt/tripUpdates` with `Accept: application/json` | 406 in Java (FEED-006 Quirk; a reimplementation may answer 200) | not normative |
| `GET …/gtfs-rt/tripUpdates` with `Accept: text/plain` and no `format` | 200 | `application/octet-stream` |
| `GET …/gtfs-rt/tripUpdates`, Core's "all predictions" operation failing | 500 | not normative |

#### AT-FEED-057 — Agency time zone unavailable

- Covers: FEED-009
- Source: derived from `AgencyTimezoneCache.get()` and the feed constructors; the Java column was recorded by running the packaged web application in an embedded Tomcat 10.1.

Given the agency-list operation of Core's config service fails with a remote error, the time zone of the agency has not been obtained before, Core's "all predictions" operation returns one prediction for trip `T1` (vehicle `V1`), and Core's GTFS-realtime vehicle operation returns vehicle `V1` with `routeId` = `R1`, `tripId` = `T1` and vehicle `V2` with no route
When `GET …/command/gtfs-rt/tripUpdates` and `GET …/command/gtfs-rt/vehiclePositions` are requested

| | Required of a reimplementation | Java system (not to be copied) |
|---|---|---|
| `tripUpdates` | status 5xx; nothing cached | status 200; a `FeedMessage` with a header and **0** entities; cached |
| `vehiclePositions` | status 5xx; nothing cached | status 200; a `FeedMessage` with exactly 1 entity, `V2`; `V1` is missing; cached |

And when the agency-list operation works again, the next build (in Java: the first request after the cache period) returns both feeds complete.

### 6.6 Commands

For the existing tests, Core is replaced by a stub whose command operations
accept everything.

#### AT-FEED-060 — pushAvl by GET is acknowledged in JSON and XML

- Covers: FEED-140, FEED-141, FEED-145
- Source: existing tests `rootResources/CommandsApiSmokeTest.java` `pushAvlGetAsJson()`, `pushAvlGetAsXml()`

When `GET /key/test-key/agency/wmata/command/pushAvl?v=V1&t=1700000000000&lat=38.9&lon=-77.0` is requested with `Accept: application/json`
Then the status is 200, the `Content-Type` is `application/json`, and the body contains `AVL processed`

When the same URL is requested with `Accept: application/xml`
Then the status is 200, the `Content-Type` is `application/xml`, the body starts with `<?xml` and contains `AVL processed`

(The XML step describes the specified contract; the packaged Java build answers it with status 500 — Quirk "XML serialization" in `11-rest-api.md`. The existing test passes only because the test framework supplies the XML provider.)

#### AT-FEED-061 — pushAvl by POST is acknowledged

- Covers: FEED-142, FEED-145
- Source: existing test `rootResources/CommandsApiSmokeTest.java` `pushAvlPostAsJson()` for the status and the media type (the test does not read the body); the body text is derived from `CommandsApi.pushAvlData()` (POST overload) and was observed against the built classes.

When `POST /key/test-key/agency/wmata/command/pushAvl` is requested with `Accept: application/json` and the body `{"avl":[{"v":"V1","t":1700000000000,"lat":38.9,"lon":-77.0}]}`
Then the status is 200, the `Content-Type` is `application/json`, and the body is `{"success":true,"message":"AVL processed"}`

#### AT-FEED-062 — pushAvl by GET: the report handed to Core

- Covers: FEED-141, FEED-144
- Source: derived from `CommandsApi.pushAvlData()` (GET overload).

| Query string | Report submitted to Core |
|---|---|
| `v=4012&t=1700000000000&lat=38.9012&lon=-77.0369` | vehicle `4012`, time 1700000000000, position (38.9012, −77.0369), speed unknown, heading unknown, no assignment, source `API` |
| `v=4012&t=1700000000000&lat=38.9012&lon=-77.0369&s=12.5&h=95` | as above with speed 12.5 m/s, heading 95° |
| `…&assignmentId=T100&assignmentType=TRIP_ID` | assignment `T100` of type trip ID |
| `…&assignmentId=5A&assignmentType=ROUTE_ID` | assignment `5A` of type route ID |
| `…&assignmentId=868&assignmentType=TRIP_SHORT_NAME` | assignment `868` of type trip short name |
| `…&assignmentId=B7&assignmentType=BLOCK_ID` | assignment `B7` of type block ID |
| `…&assignmentId=B7&assignmentType=anything` | assignment `B7` of type block ID |
| `…&assignmentType=TRIP_ID` (no `assignmentId`) | no assignment |
| `v=4012&t=1700000000000` | position (0.0, 0.0) (Quirk under FEED-141) |
| `v=4012&t=1700000000000&lat=&lon=&s=&h=` | position (0.0, 0.0), speed unknown, heading unknown (empty values are treated as absent) |

In every row the response is the acknowledgment with `success` = true and
`message` = `AVL processed`, and exactly one report is submitted.

An implementation that rejects a missing `lat` or `lon` (recommended under
FEED-141) answers the last two rows with status 400 and submits nothing.

#### AT-FEED-063 — pushAvl by GET: rejected requests

- Covers: FEED-141, FEED-146
- Source: derived from `CommandsApi.pushAvlData()` (GET overload). The two `Must specify …` texts are literals in the code; every row except the last was observed against the built classes, and the last follows from the handler's `catch (Exception e)`.

| Query string | Status | Body | Reports submitted |
|---|---|---|---|
| `t=1700000000000&lat=38.9&lon=-77.0` | 400 | `text/plain`: `Must specify vehicle ID using "v=vehicleId"` | 0 |
| `v=&t=1700000000000&lat=38.9&lon=-77.0` | 400 | `Must specify vehicle ID using "v=vehicleId"` | 0 |
| `v=V1&lat=38.9&lon=-77.0` | 400 | `Must specify GPS epoch time in msec using for example "t=14212312333"` | 0 |
| `v=V1&t=0&lat=38.9&lon=-77.0` | 400 | same as the previous row | 0 |
| `v=V1&t=&lat=38.9&lon=-77.0` | 400 | same as the previous row (an empty `t` is 0) | 0 |
| `v=V1&t=abc&lat=38.9&lon=-77.0` | 404 in Java (a reimplementation may answer 400) | not normative (framework-generated) | 0 |
| `v=V1&t=1700000000000&lat=38.9&lon=-77.0&assignmentId=B7` | 400 in Java (Quirk under FEED-141); 200 where the Quirk's SHOULD is followed | not normative; Java: `Cannot invoke "String.equals(Object)" because "assignmentTypeStr" is null` | 0 in Java; 1 (assignment `B7` of type block ID) where the SHOULD is followed |
| any valid query, to an agency ID for which no service connection can be obtained | 400 | Java: `HTTP 400 Bad Request`; a reimplementation SHOULD send `Agency ID <agency> is not valid` | 0 |
| any valid query, Core's `pushAvl` failing with a transport error whose message is `boom` | 400 | not normative; Java: `boom` | 0 |

#### AT-FEED-064 — pushAvl by POST: batch mapping

- Covers: FEED-142, FEED-143, FEED-144
- Source: derived from `CommandsApi.pushAvlData()` (POST overload).

When `POST …/command/pushAvl` is requested with the body

```json
{"avl": [
  {"v": "4012", "t": 1700000000000, "lat": 38.9012, "lon": -77.0369,
   "s": 12.5, "h": 95.0, "assignmentId": "T100", "assignmentType": "TRIP_ID"},
  {"v": "4020", "t": 1700000001000, "lat": 38.8895, "lon": -77.0353},
  {"v": "4021", "t": 1700000002000, "lat": 38.89, "lon": -77.03,
   "assignmentId": "B7", "extra": true}
]}
```

Then Core receives one batch of 3 reports, in this order:

| vehicle | time | position | speed | heading | assignment | source |
|---|---|---|---|---|---|---|
| `4012` | 1700000000000 | (38.9012, −77.0369) | 12.5 | 95.0 | `T100`, trip ID | `API` |
| `4020` | 1700000001000 | (38.8895, −77.0353) | unknown | unknown | none | `API` |
| `4021` | 1700000002000 | (38.89, −77.03) | unknown | unknown | `B7`, block ID | `API` |

And the response is 200 with the acknowledgment `AVL processed`

When the body is `{"avl": []}`
Then Core receives an empty batch (or no call) and the response is 200 with the acknowledgment `AVL processed`

When the body is `{"avl": [{"v": "4012", "t": "1700000000000", "lat": "38.9012", "lon": "-77.0369", "s": "12.5", "h": "95"}]}` (numbers given as JSON strings)
Then the Java system answers 200 and Core receives one report: vehicle `4012`, time 1700000000000, position (38.9012, −77.0369), speed 12.5, heading 95.0 (FEED-142; a reimplementation SHOULD accept this form)

#### AT-FEED-065 — pushAvl by POST: a bad body rejects the whole batch

- Covers: FEED-143
- Source: derived from `CommandsApi.pushAvlData()` (POST overload): parsing completes before the single call to Core, and `JSONException` is mapped to 400. The response body is the JSON library's message and is not specified.

| Body | Status | Reports submitted |
|---|---|---|
| (empty) | 400 | 0 |
| `not json` | 400 | 0 |
| `{"reports": []}` | 400 | 0 |
| `{"avl": {"v": "V1"}}` (`avl` is not an array) | 400 | 0 |
| `{"avl": [{"t": 1700000000000, "lat": 38.9, "lon": -77.0}]}` (no `v`) | 400 | 0 |
| `{"avl": [{"v": "V1", "lat": 38.9, "lon": -77.0}]}` (no `t`) | 400 | 0 |
| `{"avl": [{"v": "V1", "t": 1700000000000, "lon": -77.0}]}` (no `lat`) | 400 | 0 |
| `{"avl": [{"v": "V1", "t": 1700000000000, "lat": 38.9, "lon": -77.0}, {"v": "V2"}]}` (second report incomplete) | 400 | 0 — the valid first report is not submitted either |
| `{"avl": [{"v": "V1", "t": 1700000000000, "lat": "north", "lon": -77.0}]}` | 400 | 0 |
| `{"avl": [{"v": "V1", "t": 1700000000000, "lat": 38.9, "lon": -77.0, "s": null}]}` (`null` is not "absent") | 400 | 0 |
| `{"avl": [{"v": 4012, "t": 1700000000000, "lat": 38.9, "lon": -77.0}]}` (`v` is not a string) | 400 in Java (FEED-142 Quirk: a reimplementation may accept it) | 0 |

#### AT-FEED-066 — A pushed report reaches the feeds

- Covers: FEED-144, FEED-145, FEED-070, FEED-081
- Source: derived. The expected result is stated as properties, because matching is specified elsewhere.

Given a running system whose Core time is 1700000000000 ms, with no vehicle `9001` in the vehicle cache and `transitclock.api.gtfsRtCacheSeconds` = 0
When `GET …/command/pushAvl?v=9001&t=1700000000000&lat=38.9012&lon=-77.0369&s=5&h=90` is requested
And the AVL queue has drained
And `GET …/command/gtfs-rt/vehiclePositions` is requested at least 1 ms later
Then the feed contains an entity with `id` = `9001`, `vehicle.vehicle.id` = `9001`, `vehicle.timestamp` = 1700000000 and `vehicle.position.speed` = 5
And `vehicle.position.latitude` and `longitude` equal 38.9012 and −77.0369 to float32 precision

#### AT-FEED-067 — resetVehicle

- Covers: FEED-149
- Source: derived from `CommandsApi.getVehicles()`.

| Request | Calls made to Core, in order | Response |
|---|---|---|
| `GET …/command/resetVehicle?v=4012` | `setVehicleUnpredictable("4012")` | 200, acknowledgment `success` = true, `message` = `Vehicle reset` |
| `GET …/command/resetVehicle?v=4012&v=4020` | `setVehicleUnpredictable("4012")`, then `("4020")` | same |
| `GET …/command/resetVehicle` | none | same |
| `GET …/command/resetVehicle?v=4012`, Core's operation failing with a transport error whose message is `remote-down` | `setVehicleUnpredictable("4012")` | 400, `text/plain`; the body is not normative (Java: `remote-down`) |
| `GET /key/test-key/agency/nosuch/command/resetVehicle?v=4012`, no service connection obtainable for `nosuch` | none | 400, `text/plain`, body `Agency ID nosuch is not valid` |
| `GET …/command/resetVehicle?v=4012&v=NEVER-SEEN&v=4020`, where Core fails for `NEVER-SEEN` with an internal (non-transport) error, as the Java Core does for a vehicle it has never seen | `setVehicleUnpredictable("4012")`, then `("NEVER-SEEN")`; `("4020")` is **not** called | Java: 500 (framework-generated; FEED-149 Quirk). A reimplementation SHOULD answer 400; it MUST NOT answer 200 |
| `GET …/command/resetVehicle?v=4012&format=foo` | `setVehicleUnpredictable("4012")` | 400, `text/plain`, the format message of `11-rest-api.md` API-010 — the vehicle has been reset |

And (property) after the first row, when the feeds are next built, vehicle `4012` has no entity in the TripUpdates feed, and its VehiclePositions entity has no `trip`, no `current_status` and no `current_stop_sequence`.

#### AT-FEED-068 — cancelTrip and reenableTrip responses

- Covers: FEED-150, FEED-151
- Source: derived from `CommandsApi.cancelTrip()`, `reenableTrip()` and `CommandsServer.cancelTrip()`. Message texts are literals in the code.

Given trip `T200` exists in the configuration and the schedule-based vehicle `block_B7_schedBasedVehicle` is currently matched to it; trip `T900` exists but no vehicle is matched to it; trip `NOPE` does not exist

| Request | Call made to Core | Status | Acknowledgment / body |
|---|---|---|---|
| `GET …/command/cancelTrip/T200` | `cancelTrip("T200", none)` | 200 | `success` = true, `message` = `Processed` |
| `GET …/command/cancelTrip/T900` | `cancelTrip("T900", none)` | 200 | `success` = true, `message` = `TripId id is not currently available` |
| `GET …/command/cancelTrip/NOPE` | none | 400 | `TripId=NOPE does not exist.` |
| `GET …/command/cancelTrip/T200?at=2018-02-02T18:02:00` | `cancelTrip("T200", 2018-02-02 18:02:00 local)` | 200 | `message` = `Processed` (`at` is ignored for a scheduled trip) |
| `GET …/command/cancelTrip/T200?at=yesterday` | none | 400 | not normative (framework-generated, `11-rest-api.md` API-065) |
| `GET …/command/cancelTrip/T200?at=` | `cancelTrip("T200", none)` | 200 | `message` = `Processed` (an empty `at` is treated as absent) |
| `GET …/command/reenableTrip/T200` | `reenableTrip("T200", none)` | 200 | `message` = `Processed` |
| `GET …/command/cancelTrip/T200`, the trip look-up or the command failing with a transport error | — | 400 | `text/plain`; begins `Could not send request to Core server. ` followed by the transport error's text |
| `GET /key/test-key/agency/nosuch/command/cancelTrip/T200`, no service connection obtainable for `nosuch` | none | 400 | `text/plain`: `Agency ID nosuch is not valid` |

An implementation that follows the recommendation under FEED-151 has `success`
= false in the `T900` row.

#### AT-FEED-069 — A cancelled trip is reported CANCELED until re-enabled

- Covers: FEED-048, FEED-150, FEED-151
- Source: derived. The expected result is stated as properties.

Given `transitclock.api.gtfsRtCacheSeconds` = 0
And exactly one vehicle has predictions for trip `T200` (with several, FEED-048's Quirk applies)
And the TripUpdates feed contains an entity for trip `T200` with `trip.schedule_relationship` = `SCHEDULED` and at least 1 `stop_time_update`
When `GET …/command/cancelTrip/T200` returns the acknowledgment `Processed`
And the TripUpdates feed is requested again at least 1 ms later
Then the entity for `T200` has `trip.schedule_relationship` = `CANCELED`, 0 `stop_time_update`s, and still has `vehicle` and `timestamp`

When `GET …/command/reenableTrip/T200` returns the acknowledgment `Processed`
And the TripUpdates feed is requested again at least 1 ms later
Then the entity for `T200` has `trip.schedule_relationship` = `SCHEDULED` and at least 1 `stop_time_update`

### 6.7 SIRI

#### AT-FEED-080 — vehicleMonitoring with no vehicles

- Covers: FEED-110, FEED-111
- Source: existing tests `rootResources/SiriApiSmokeTest.java` `vehicleMonitoringAsJson()`, `vehicleMonitoringAsXml()`

Given Core's "all vehicles" look-up returns no vehicles
When `GET /key/test-key/agency/wmata/command/siri/vehicleMonitoring` is requested with `Accept: application/json`
Then the status is 200 and the `Content-Type` is `application/json`

When the same URL is requested with `Accept: application/xml`
Then the status is 200, the `Content-Type` is `application/xml`, and the body starts with `<?xml`

(The XML step describes the specified contract; the packaged Java build answers it with status 500 — Quirk "XML serialization" in `11-rest-api.md`. The existing test passes only because the test framework supplies the XML provider.)

#### AT-FEED-081 — Which look-up vehicleMonitoring uses

- Covers: FEED-111
- Source: derived from `SiriApi.getVehicles()`.

| Query string | Core look-up |
|---|---|
| (none) | all vehicles |
| `v=4012&v=4020` | vehicles by ID: `4012`, `4020` |
| `r=5A` | vehicles for routes: `5A` |
| `r=5A&r=7&v=4012` | vehicles for routes: `5A`, `7` (`v` ignored) |

#### AT-FEED-082 — Bearing conversion and coordinate formatting

- Covers: FEED-114
- Source: derived from `SiriMonitoredVehicleJourney` (`90 − heading`, `+ 360` if negative, `Double.toString`) and `SiriLocation` (`Geo.format`, pattern `0.00000`). Only headings whose result is exactly representable are listed.

| Heading (degrees clockwise from north) | `Bearing` |
|---|---|
| 0 | `90.0` |
| 45 | `45.0` |
| 90 | `0.0` |
| 95 | `355.0` (90 − 95 = −5; −5 + 360 = 355) |
| 180 | `270.0` |
| 270 | `180.0` |
| NaN | `NaN` |

| Coordinate (float32) | Text |
|---|---|
| 38.9012 | `38.90120` |
| −77.0369 | `-77.03690` |
| 38.9 | `38.90000` |

#### AT-FEED-083 — MonitoredVehicleJourney for an assigned vehicle

- Covers: FEED-113, FEED-114
- Source: derived from the `api/data/siri` classes. Time arithmetic: 1699999990000 ms = 1700000000 s − 10 s = 17:13:10 local on 2023-11-14; 1699999200000 ms = 17:00:00 local; build time 1700000000000 ms = 17:13:20 local; plus 2 minutes = 17:15:20.

Given the vehicle record: id `4012`; position (38.9012, −77.0369); heading 95; last AVL time 1699999990000; block `B5`; route short name `5A`; route name `5A - Dulles`; direction `0`; trip `T100` with headsign `L'Enfant Plaza`, first stop `S1`, last stop `S9`; `tripStartEpochTime` 1699999200000; not at a layover; next stop `S3`; distance of next stop along the trip 1234.56 m; distance to next stop 78.04 m
When `GET …/command/siri/vehicleMonitoring?v=4012` is requested as XML at API clock 1700000000000
(This test describes the specified XML contract; the packaged Java build answers an XML request with status 500 — Quirk "XML serialization" in `11-rest-api.md`.)
Then the document has these values at these element paths below `Siri/ServiceDelivery`:

| Path | Value |
|---|---|
| `ResponseTimestamp` | `2023-11-14T17:13:20-05:00` |
| `VehicleMonitoringDelivery/@version` | `1.3` |
| `VehicleMonitoringDelivery/ResponseTimestamp` | `2023-11-14T17:13:20-05:00` |
| `VehicleMonitoringDelivery/ValidUntil` | `2023-11-14T17:15:20-05:00` |
| `…/VehicleActivity/RecordedAtTime` | `2023-11-14T17:13:10-05:00` |
| `…/MonitoredVehicleJourney/VehicleRef` | `4012` |
| `…/VehicleLocation/Longitude` | `-77.03690` |
| `…/VehicleLocation/Latitude` | `38.90120` |
| `…/Bearing` | `355.0` |
| `…/BlockRef` | `B5` |
| `…/LineRef` | `5A` |
| `…/DirectionRef` | `0` |
| `…/FramedVehicleJourneyRef/DataFrameRef` | `2023-11-14` |
| `…/FramedVehicleJourneyRef/DatedVehicleJourneyRef` | `T100` |
| `…/PublishedLineName` | `5A - Dulles` |
| `…/OperatorRef` | `wmata` |
| `…/OriginRef` | `S1` |
| `…/DestinationRef` | `S9` |
| `…/DestinationName` | `L'Enfant Plaza` |
| `…/OriginAimedDepartureTime` | `2023-11-14T17:00:00-05:00` |
| `…/Monitored` | `true` |
| `…/ProgressRate` | `normalProgress` |
| `…/ProgressStatus` | absent |
| `…/MonitoredCall/StopPointRef` | `S3` |
| `…/MonitoredCall/VisitNumber` | `1` |
| `…/MonitoredCall/Extensions/Distances/CallDistanceAlongRoute` | `1234.6` |
| `…/MonitoredCall/Extensions/Distances/DistanceFromCall` | `78.0` |
| `…/OnwardCalls` | present, empty |

And the root element has the attributes `version="1.3"` and `xmlns="http://www.siri.org.uk/siri"`
And `MonitoredCall` has no `ExpectedArrivalTime` or `ExpectedDepartureTime`

#### AT-FEED-084 — stopMonitoring emits one visit per prediction

- Covers: FEED-112, FEED-114
- Source: derived from `SiriStopMonitoring` and `SiriMonitoredCall`. 1700000300000 ms = 17:18:20 local; 1700000700000 ms = 17:25:00 local.

Given the predictions for route `5A` at stop `S5` are, for one destination: an arrival of vehicle `4012` at 1700000300000 and a departure of vehicle `4013` at 1700000700000
And both vehicles have complete vehicle records with a trip
When `GET …/command/siri/stopMonitoring?r=5A&s=S5` is requested as XML
(This test describes the specified XML contract; the packaged Java build answers an XML request with status 500 — Quirk "XML serialization" in `11-rest-api.md` — and its JSON names the delivery element with a trailing space, Quirk under FEED-113.)
Then Core's prediction look-up was called with route `5A`, stop `S5` and 3 predictions per destination
And the document has `StopMonitoringDelivery` with 2 `MonitoredStopVisit` elements, in that order
And the first has `MonitoredCall/ExpectedArrivalTime` = `2023-11-14T17:18:20-05:00` and no `ExpectedDepartureTime`
And the second has `MonitoredCall/ExpectedDepartureTime` = `2023-11-14T17:25:00-05:00` and no `ExpectedArrivalTime`

When `numPreds=1` is added
Then Core's prediction look-up was called with 1 prediction per destination

#### AT-FEED-085 — Unfiltered vehicleMonitoring fails when a vehicle is unassigned

- Covers: FEED-114 (Quirk)
- Source: derived from `SiriMonitoredCall.Distances` (formats two possibly-null distances). A reimplementation that follows the recommendation expects 200 with `Extensions` omitted for the unassigned vehicle, and MUST document the deviation.

Given Core's "all vehicles" look-up returns vehicle `4012` (assigned) and vehicle `4020` (no trip; distances null)
When `GET …/command/siri/vehicleMonitoring` is requested
Then the status is 400

### 6.8 Cache API

#### AT-FEED-090 — Key listing with an empty result

- Covers: FEED-170
- Source: existing tests `rootResources/CacheApiSmokeTest.java` `kalmanErrorCacheKeysAsJson()`, `kalmanErrorCacheKeysAsXml()`

Given Core's Kalman error cache key listing returns an empty list
When `GET /key/test-key/agency/wmata/command/kalmanerrorcachekeys` is requested with `Accept: application/json`
Then the status is 200, the `Content-Type` is `application/json`, and the body is not empty

When the same URL is requested with `Accept: application/xml`
Then the status is 200, the `Content-Type` is `application/xml`, and the body starts with `<?xml`

(The XML step describes the specified contract; the packaged Java build answers it with status 500 — Quirk "XML serialization" in `11-rest-api.md`. The existing test passes only because the test framework supplies the XML provider.)

#### AT-FEED-091 — Response shapes

- Covers: FEED-170
- Source: derived from the JAXB annotations of the `Api*` classes named in FEED-170. XML shown; attribute order is not significant. The XML bodies are the specified contract; the packaged Java build answers every XML request with status 500 (Quirk "XML serialization" in `11-rest-api.md`). The JSON body of the last row, which the packaged Java build does return, is `{"name":"arrivalDeparturesByStop","size":-1}`.

| Request | Core returns | XML body after the declaration |
|---|---|---|
| `…/command/kalmanerrorcachekeys` | keys (`T100`, 3) and (`T100`, 4) | `<KalmanErrorCacheKeys><KalmanErrorCacheKey tripId="T100" stopPathIndex="3"/><KalmanErrorCacheKey tripId="T100" stopPathIndex="4"/></KalmanErrorCacheKeys>` |
| `…/command/holdingtimecachekeys` | key (stop `S5`, vehicle `4012`, trip `T100`) | `<HoldingTimeCacheKeys><HoldingTimeCacheKey stopid="S5" vehicleId="4012" tripId="T100"/></HoldingTimeCacheKeys>` |
| `…/command/historicalaveragecachedata?tripId=T100&stopPathIndex=3` | count 12, average 45.5 | `<HistoricalAverage count="12" average="45.5"/>` |
| `…/command/cacheinfo?cachename=arrivalDeparturesByStop` | −1 | `<apiCacheDetails><name>arrivalDeparturesByStop</name><size>-1</size></apiCacheDetails>` |

#### AT-FEED-092 — Failures are reported as 400

- Covers: FEED-171
- Source: derived from the `catch (Exception e)` blocks of `CacheApi`, the parameter types of its handlers, and the Core behaviour described in `10-service-interfaces.md`, "CacheQuery service". The rows marked *observed* were recorded with requests against the built classes (a Core stub supplying the stated result).

Only the status is normative unless a body is given in the last column.

| Request | Condition | Status | Body |
|---|---|---|---|
| `…/command/frequencybasedhistoricalaveragecachekeys` | always (Core returns no list) | 400 | not normative |
| `…/command/getholdingtime?stopId=S5&vehicleId=4012` | no holding time for that pair | 400 | not normative |
| `…/command/stoparrivaldeparturecachedata?stopid=S5` | Core returns nothing (no events cached for that stop today) — *observed* | 400 | not normative; Java: `Cannot invoke "java.util.Collection.iterator()" because "arrivalDepartures" is null` |
| `…/command/holdingtimecachekeys` | Core's operation fails with a transport error whose message is `boom` — *observed* | 400 | not normative; Java: `boom` |
| `…/command/kalmanerrorcachekeys` | Core's operation fails with an error that has no message — *observed* | 400 | not normative (framework-generated) |
| `/key/test-key/agency/nosuch/command/kalmanerrorcachekeys` | no service connection obtainable for `nosuch` — *observed* | 400 | Java: `HTTP 400 Bad Request` |
| `…/command/cacheinfo?cachename=nope` | Core reports no such cache (returns nothing) — *observed* | 400 | `text/plain`: `No cache named:nope` |
| `…/command/cacheinfo?cachename=x` | Core returns −1 — *observed* | 200 | `{"name":"x","size":-1}` |
| `…/command/triparrivaldeparturecachedata?tripId=x&date=09-03-2016` | — *observed* | 400 | not normative (framework-generated); Core is not called |
| `…/command/triparrivaldeparturecachedata?tripId=x&date=&starttime=` | — *observed* | no conversion error | as for a request without `date` and `starttime`: Core is called with (`x`, none, none) |
| `…/command/triparrivaldeparturecachedata?tripId=x&date=2016-09-03%2B01:00&starttime=5` | — *observed* | no conversion error | Core is called with (`x`, 2016-09-03, 5); the offset is ignored |
| `…/command/stoparrivaldeparturecachedata?stopid=S5&date=2023-11-14` | — *observed* | 404 in Java (a reimplementation may answer 400, or ignore the parameter and answer 200) | not normative |
| `…/command/stoparrivaldeparturecachedata?stopid=S5&date=Tue,%2014%20Nov%202023%2022:13:20%20GMT` | Core returns an empty list — *observed* | 200 | `{"arrivalDeparture":[]}` |
| `…/command/getkalmanerrorvalue?tripId=T&stopPathIndex=abc` | — *observed* | 404 in Java (or 400) | not normative |
| `…/command/getkalmanerrorvalue?tripId=T&stopPathIndex=1` | Core returns 12.5 — *observed* | Java: 500 (Quirk under FEED-171) | a reimplementation SHOULD answer 200 with the body `12.5` |
| `…/command/getkalmanerrorvalue?tripId=T&stopPathIndex=1` | Core returns nothing — *observed* | Java: 200 | Java: empty body, `Content-Type: application/json`; a reimplementation SHOULD answer 404 or 400 |

#### AT-FEED-093 — The Cache API validates the key

- Covers: FEED-170 (Security note under FEED-171)
- Source: derived from the Security note; a test of the reimplementation

Given no API key `wrong-key` exists
When `GET /key/wrong-key/agency/wmata/command/kalmanerrorcachekeys` is requested
Then the status is 401
And Core receives no call

## 7. Open questions

Each numbered item is **Unverified**: it could not be settled by reading the
code and should be checked against a running Java system before a
reimplementation relies on it.

1. **Servlet container version.** The header counts of FEED-006, the status
   codes of FEED-009, FEED-149 and FEED-171 and the Java columns of the
   acceptance tests that cite an embedded Tomcat were recorded with the
   packaged web application in Tomcat 10.1, with Core replaced by stubs. The
   Docker image runs Tomcat 11, which was not run. Nothing normative depends
   on the difference.

Decisions for the project owner (not unverified facts):

- FEED-009 requires 5xx when the agency time zone cannot be obtained, where
  the Java system answers 200 with the trip entities missing. Confirm the
  deviation.
- The packaged Java build answers every XML request with 500
  (`11-rest-api.md`, "XML serialization"), so SIRI is in practice available
  only as JSON, which no SIRI client consumes. Decide whether SIRI and XML
  are part of the reimplementation's contract before investing in them.
- `resetVehicle` for an unknown vehicle (500 in Java, FEED-149) and
  `getkalmanerrorvalue` (never returns a value in Java, FEED-171) are
  specified with a recommended behaviour that differs from Java.
