# 11 — REST API

> **Tie-breaker.** Where this section and the Java code disagree, the Java code
> decides, except where the section states a departure on purpose. See
> [00-conventions.md](00-conventions.md#the-tie-breaker-the-java-decides).

## 1. Scope

This section specifies the TransitClock JSON/XML REST API: the URL scheme, how
the response format is chosen, API-key validation, error responses, every
endpoint of the general-purpose ("Transitime") API, and the exact shape of each
response document. Existing clients — the TransitClock web UI, OneBusAway, and
third-party applications — parse these responses, so **field names, nesting,
value types and the omission rules are normative**.

Derived from module `transitclockApi` (paths relative to
`transitclockApi/src/main/java/org/transitclock/`):

- `api/ApiApplication.java`, `api/package-info.java`
- `api/rootResources/TransitimeApi.java`, `TransitimeNonAgencyApi.java`,
  `DateParam.java`, `DateTimeParam.java`
- `api/utils/StandardParameters.java`, `UsageValidator.java`,
  `ApiLoggingFilter.java`, `AgencyTimezoneCache.java`, `WebUtils.java`
- `api/predsByLoc/PredsByLoc.java`
- `api/data/Api*.java` (all classes reachable from the two resources above)
- `servlet/swagger/ApiOriginFilter.java`
- `transitclockApi/src/main/webapp/WEB-INF/web.xml`, `doc.html`, `index.jsp`
- `transitclockApi/pom.xml`, `transitclockApi/README.md`
- `transitclockApi/src/test/java/org/transitclock/api/rootResources/TransitimeApiSmokeTest.java`,
  `TransitimeNonAgencyApiSmokeTest.java`, `JaxRsResourceSmokeBase.java`

and from module `transitclock` (paths relative to
`transitclock/src/main/java/org/transitclock/`):

- `db/webstructs/ApiKey.java`, `ApiKeyManager.java`, `WebAgency.java`
- `applications/CreateAPIKey.java`, `CreateWebAgency.java`
- `web/ReadConfigListener.java`
- helper methods that determine output text: `utils/Time.java`
  (`timeOfDayStr`, `timeOfDayShortStr`, `timeStrForTimezone`,
  `elapsedTimeStr`), `utils/MathUtils.java` (`round`),
  `utils/StringUtils.java` (`paddedName`, `sortIdsNumerically`),
  `utils/ChinaGpsOffset.java`, `core/TemporalDifference.java` (`toString`),
  `db/structs/Location.java` (`toString`), `db/structs/Extent.java`
  (`isWithinDistance`).

The serialization rules in "JSON serialization" and "XML serialization" were
read from the JAXB annotations and then confirmed by serializing the compiled
`Api*` classes with exactly the libraries packaged in `api.war`.

Left to other sections:

- `GtfsRealtimeApi`, `SiriApi`, `CommandsApi`, `CacheApi` and the data classes
  only they use (`api/data/siri/**`, `ApiArrivalDeparture(s)`,
  `ApiCacheDetails`, `ApiCommandAck`, `ApiHistoricalAverage*`,
  `ApiHoldingTimeCacheKey(s)`, `ApiKalmanErrorCacheKey(s)`,
  `ApiPredictionForStopPath`, `ApiPredictionsForStopPath`): see
  `12-realtime-feeds-and-commands.md`. Those resources share the URL prefix,
  the standard parameters, key validation and error handling specified here.
- What each service operation computes (which vehicles are returned, how
  predictions are selected and ordered, what "active block" means): see
  `10-service-interfaces.md`. This section names the operation each endpoint
  invokes and specifies only the HTTP mapping and the response shape.
- Column definitions of the `ApiKeys` and `WebAgencies` tables: see
  `01-domain-model-and-schema.md`.
- The web UI pages that call this API: see `13-web-ui-and-reports.md`.

Tiers in this section: the requirements that the GTFS-realtime feed endpoints
share (URL scheme, key validation and key tooling, error responses) are Core,
as are the `predictions` endpoint and the serialization and formatting rules
it needs. The other endpoints are Extended. XML output is Extended.

## 2. Concepts

- **API server** — the process that serves this REST API. In the Java system
  it is the `api.war` web application running in Tomcat, separate from the
  Core process.
- **Core** — the per-agency prediction engine. The API server holds no transit
  data of its own; every data endpoint calls a *service operation* on the Core
  of the agency named in the URL.
- **Service interface / service operation** — a named remote interface exposed
  by a Core (`VehiclesInterface`, `PredictionsInterface`, `ConfigInterface`,
  `ServerStatusInterface`) and one of its methods. In Java these are RMI
  interfaces; `10-service-interfaces.md` defines them. This section writes
  them as `Interface.method(args)`.
- **Agency ID** — the TransitClock identifier of one Core instance (the
  `{agency}` URL segment). It is not the GTFS `agency_id`; one TransitClock
  agency can contain several GTFS agencies.
- **Web agency** — a row of the `WebAgencies` table in the web database. It
  records where an agency's Core can be reached and what the web pages show
  for it; API-046 says when the API server needs the row.
- **Web database** — the database (conventionally named `web`) that holds the
  `ApiKeys` and `WebAgencies` tables, selected by `transitclock.db.dbName`.
- **Application key (API key)** — the `{key}` URL segment. A request is
  accepted only if the key is present in the `ApiKeys` table.
- **Command** — the last part of the URL path after `/command/`; it selects
  the endpoint.
- **Route specifier** — a string that is either a GTFS `route_id` or a
  `route_short_name`. The Core resolves it (see `10-service-interfaces.md`).
  **Stop specifier** — a string that is either a GTFS `stop_id` or a
  `stop_code`.
- **Attribute / element** — the Java response classes are annotated for XML
  binding. A field annotated as an XML attribute becomes an attribute in XML
  and an ordinary key in JSON; a field annotated as an XML element becomes a
  child element in XML and a key (holding a value, an object or an array) in
  JSON.
- **Omitted** — a field whose Java value is `null` does not appear in the
  output at all (no key, no attribute, no element). It is never written as
  JSON `null`.

## 3. Requirements

### 3.1 Deployment and URL scheme

**[API-001]** (Core) The API MUST be served under the base path `/api/v1`.
In the Java system `/api` is the web-application context (the WAR is named
`api.war`) and `v1` is the JAX-RS application path.
*Source: `api/ApiApplication.java` `@ApplicationPath("v1")`;
`transitclockApi/pom.xml` `<finalName>api</finalName>`.*

**[API-002]** (Core) Agency-scoped endpoints MUST have the path
`/api/v1/key/{key}/agency/{agency}/command/{command}` and endpoints that span
all agencies MUST have the path `/api/v1/key/{key}/command/{command}`, where
`{key}` is the application key and `{agency}` is the agency ID. Command names
are case-sensitive.
*Source: `TransitimeApi.java` `@Path("/key/{key}/agency/{agency}")`;
`TransitimeNonAgencyApi.java` `@Path("/key/{key}")`.*

**[API-003]** (Core) Every endpoint in this section MUST accept the HTTP
method `GET` only. Parameters are passed in the query string; there are no
request bodies. A request for a path that matches no endpoint MUST get status
404; a request for an existing path with a method other than `GET`, `HEAD` or
`OPTIONS` MUST get status 405. Both are framework-generated error responses:
only the status is normative (API-065).
*Source: `TransitimeApi.java`, `TransitimeNonAgencyApi.java` (every method is
`@GET`); 404/405 are produced by the JAX-RS runtime.*

The Java system also accepts exactly one trailing slash after the command
(`…/command/vehicleIds/` answers like `…/command/vehicleIds`); a
reimplementation SHOULD accept it too. Path matching is otherwise exact and
case-sensitive (`…/command/VehicleIds` is 404).

**Porting note** — The JAX-RS runtime also answers `HEAD` and `OPTIONS`
automatically. `HEAD` runs the `GET` handler and returns its status and
headers (including `Content-Type`) with no body. `OPTIONS` on an endpoint of
`/api/v1` returns status 200 with a machine-generated WADL description of the
resource (`Content-Type: application/vnd.sun.wadl+xml`) and the headers of
API-014 and API-015; no known client reads that body. Go's `net/http` method
patterns already match `HEAD` for a `GET` route; `OPTIONS` is only needed if
cross-origin browser clients send pre-flight requests, which simple `GET`
requests do not, and a reimplementation that supports it SHOULD answer 204
(or 200) with the headers of API-014 and API-015 and no body.

**[API-004]** (Extended) The complete list of commands is given in the table
below. A reimplementation MUST implement each one it claims, at the stated
path, with the response document specified in section 3.10.

Agency-scoped (`/api/v1/key/{key}/agency/{agency}/command/...`):

| Command | Requirement | Response document |
|---|---|---|
| `vehicles` | API-100 | Vehicles |
| `vehicleIds` | API-103 | Ids |
| `vehicleLocation` | API-104 | plain text |
| `vehiclesDetails` | API-105 | VehiclesDetails |
| `vehicleConfigs` | API-108 | VehicleConfigs |
| `predictions` | API-110 | Predictions |
| `predictionsByLoc` | API-116 | Predictions |
| `routes` | API-120 | Routes |
| `routesDetails` | API-123 | RoutesDetails |
| `stops` | API-126 | Directions |
| `block` | API-128 | Block |
| `blocksTerse` | API-130 | BlocksTerse |
| `blocks` | API-131 | Blocks |
| `blockIds` | API-132 | Ids |
| `activeBlocks` | API-134 | ActiveBlocks |
| `activeBlocksByRoute` | API-136 | ActiveBlocksRoutes |
| `activeBlocksByRouteWithoutVehicles` | API-137 | ActiveBlocksRoutes |
| `activeBlockByRouteWithVehicles` | API-138 | ActiveBlocksRoutes |
| `activeBlockByRouteNameWithVehicles` | API-139 | ActiveBlocksRoutes |
| `vehicleAdherenceSummary` | API-140 | AdherenceSummary |
| `trip` | API-142 | Trip |
| `tripWithTravelTimes` | API-143 | TripWithTravelTimes |
| `tripIds` | API-145 | Ids |
| `tripPatterns` | API-146 | TripPatterns |
| `scheduleVertStops` | API-148 | SchedulesVertStops |
| `scheduleHorizStops` | API-150 | SchedulesHorizStops |
| `agencyGroup` | API-152 | Agencies |
| `currentCalendars` | API-154 | Calendars |
| `allCalendars` | API-155 | Calendars |
| `serviceIds` | API-156 | Ids |
| `currentServiceIds` | API-157 | Ids |
| `serverStatus` | API-158 | ServerStatus |
| `rmiStatus` | API-159 | RmiServerStatus |
| `currentServerTime` | API-160 | CurrentServerDate |

All agencies (`/api/v1/key/{key}/command/...`):

| Command | Requirement | Response document |
|---|---|---|
| `agencies` | API-162 | Agencies |
| `predictionsByLoc` | API-164 | NearbyPredictionsForAgencies |

The same URL prefix also carries the commands `gtfs-rt/vehiclePositions`,
`gtfs-rt/tripUpdates`, `siri/vehicleMonitoring`, `siri/stopMonitoring`,
`pushAvl`, `resetVehicle`, `cancelTrip/{tripId}`, `reenableTrip/{tripId}` and
the cache-inspection commands; they are specified in
`12-realtime-feeds-and-commands.md`.

*Source: `TransitimeApi.java`, `TransitimeNonAgencyApi.java` `@Path`
annotations.*

**Quirk** — There is no endpoint that returns historical vehicle locations or
historical arrivals/departures in this resource class, although the class
`ApiArrivalDepartures` exists; it is used only by the cache-inspection
commands. The two command names `activeBlockByRouteWithVehicles` and
`activeBlockByRouteNameWithVehicles` say `activeBlock` (singular) while the
others say `activeBlocks`. Clients use these exact names; copy them.

**Quirk** — The Java web application registers the same resource classes a
second time under `/api/doc/*` (a second servlet whose main purpose is to
serve the OpenAPI document, API-200). Consequently every endpoint is also
reachable at `/api/doc/key/{key}/...` (observed: the same response as under
`/api/v1`). No known client uses that alias; a reimplementation need not
provide it.
*Source: `web.xml` servlet `jersey`, init-param
`jersey.config.server.provider.packages`.*

**Quirk** — `transitclockApi/README.md` says the WAR needs Tomcat 9 and the
`javax.servlet` namespace. The code and `docker/Dockerfile` use the
`jakarta.servlet` namespace and Tomcat 11. The package Javadoc
(`api/package-info.java`) says that the default output is XML and that the
`Accept` header must be set; in the code the default is JSON and the header
is optional (API-010).

### 3.2 Response format selection

**[API-010]** (Core) The response media type of every endpoint in this section
MUST be chosen by the following steps, evaluated when the response is built:

1. Start with `application/json`.
2. Take the value of the request's `Accept` header; if the header is absent
   use `application/json`. If the value does not contain the substring `*/*`:
   - if it contains the substring `application/json`, choose
     `application/json`;
   - otherwise, if it contains the substring `application/xml`, choose
     `application/xml`;
   - otherwise fail with status 400 and the message
     `Accept header "Accept: <value>" is not valid. Must be "application/json" or "application/xml"`.
3. If the query parameter `format` is present, lower-case it, and:
   - `json` selects `application/json`;
   - `xml` selects `application/xml`;
   - `human` selects `text/plain`;
   - any other value fails with status 400 and the message
     `Format "format=<lower-cased value>" from query string not valid. Format must be "json" or "xml"`.

The `format` parameter therefore overrides the `Accept` header, but only if the
`Accept` header passed step 2.
*Source: `StandardParameters.java` `getMediaType()`.*

**Quirk** — The tests in step 2 are substring tests, not content negotiation:
quality values are ignored and `application/json` wins whenever both types are
listed. `Accept: application/xml, application/json;q=0.1` yields JSON. A
typical browser `Accept` header contains `*/*` and therefore yields JSON. A
reimplementation SHOULD copy this, because clients that send both types
currently receive JSON.

**[API-011]** (Core) Before step 2 of API-010 is reached, a request whose
`Accept` header is present and is not satisfiable by either `application/json`
or `application/xml` under ordinary HTTP content negotiation (for example
`Accept: text/html`) MUST be rejected with status 406. This is a
framework-generated error response: only the status is normative (API-065).
The rejection happens before the endpoint code runs, so no key check is made
and no service is called.
*Source: `@Produces({ MediaType.APPLICATION_JSON, MediaType.APPLICATION_XML })`
on every resource method; the JAX-RS runtime performs this check before the
method runs.*

**Quirk** — Because of API-011, the 400 "Accept header … is not valid" message
of API-010 is reachable only for `Accept` values that negotiate successfully
but contain neither literal substring, such as `Accept: application/*`. Such a
request fails with 400 even when `format=json` is given.

**[API-012]** (Extended) `format=human` MUST be accepted only by endpoints
whose body is already text (`vehicleLocation`, API-104, and the GTFS-realtime
commands of `12-realtime-feeds-and-commands.md`). For every other endpoint in
this section the Java system answers `format=human` with status 500, because
no serializer exists for `text/plain` (a framework-generated error response,
API-065). A reimplementation MAY instead return status 400 with a text
message.
*Source: `StandardParameters.java` `getMediaType()`, `createResponse()`.*

**[API-013]** (Core) A successful response MUST have status 200, the header
`Content-Type` set to exactly the chosen media type (`application/json` or
`application/xml`, with no `charset` parameter), and a body encoded in UTF-8.
*Source: `StandardParameters.java` `createResponse()`.*

**[API-014]** (Core) Every HTTP response of the API server MUST carry the
header `Access-Control-Allow-Origin: *`, **exactly once**. "Every response"
means: every endpoint of this section and of
`12-realtime-feeds-and-commands.md` — including the two GTFS-realtime feed
endpoints, whose own code sets no such header — with every status code, and
both application-written and framework-generated error responses (API-065).
*Source: `servlet/swagger/ApiOriginFilter.java` `doFilter()` with `web.xml`
filter-mapping `/*` (adds the header to every response of the web application
before the request is dispatched); `StandardParameters.java`
`createResponse()` and `WebUtils.java` `badRequestException(int, String)` set
the same header again on the responses they build.*

Two places set the header on most endpoint responses, but one header line
reaches the client: the JAX-RS runtime writes a response header that already
exists by replacing it, not by adding a second line. Observed with the
packaged web application in Tomcat on 200, 400, 401, 404, 405, 406 and 500
responses and on both GTFS-realtime feeds: one
`Access-Control-Allow-Origin: *` in every case. A browser rejects a response
that carries the header twice, so a reimplementation that also sets it in two
places (middleware and handler) MUST make sure only one is sent.

**[API-015]** (Extended) Every response covered by API-014 SHOULD additionally
carry, each exactly once, the headers
`Access-Control-Allow-Methods: GET, POST, DELETE, PUT` and
`Access-Control-Allow-Headers: Content-Type`. The Java system sends both on
every response. The values are fixed text: they do not depend on the request,
no `Origin` header is needed to trigger them, and no `Vary`,
`Access-Control-Max-Age` or `Access-Control-Allow-Credentials` header is sent.
*Source: `servlet/swagger/ApiOriginFilter.java` `doFilter()`; `web.xml`
filter-mapping `/*`.*

**Quirk** — The method list names `DELETE` and `PUT`, which no endpoint
accepts, and omits `OPTIONS` and `HEAD`. Copy the two values as they are if
wire compatibility with the Java system matters; they only affect browsers'
cross-origin pre-flight checks.

**[API-016]** (Core) The API MUST NOT emit caching headers (`Cache-Control`,
`ETag`, `Expires`, `Last-Modified`), MUST NOT support JSONP (there is no
`callback` parameter), and MUST NOT pretty-print: JSON and XML bodies are
written without insignificant whitespace or line breaks.
*Source: `StandardParameters.java` `createResponse()` (no such headers set;
default serializer configuration).*

### 3.3 JSON serialization

The Java system serializes the annotated response classes to JSON with
EclipseLink MOXy as configured by Jersey. The rules below describe its output
exactly; a Go implementation reproduces them with ordinary structs and
`encoding/json` plus `omitempty`-style handling.

**[API-020]** (Core) The JSON body MUST be a single JSON object that is the
response document itself. There is no wrapper key carrying the root element
name.
*Source: Jersey `MoxyJsonConfig` default (`JSON_INCLUDE_ROOT = false`);
confirmed with `ApiIds` → `{"ids":[...]}`.*

**[API-021]** (Core) XML attributes and XML elements both MUST be written as
plain JSON keys with the names given in the tables of section 3.10, with no
prefix (no `@`).
*Source: `api/data/*.java` `@XmlAttribute` / `@XmlElement`.*

**[API-022]** (Core) A field whose value is absent (Java `null`) MUST be
omitted from the JSON object. An object all of whose fields are absent is
written as `{}`.
*Source: `api/data/*.java`; confirmed with `ApiVehicles` holding an empty
vehicle → `{"vehicles":[{}]}`.*

**[API-023]** (Core) A list-valued field MUST always be written as a JSON
array, including when it has exactly one member (`[x]`) or none (`[]`). A list
field whose Java value is `null` (as opposed to an empty list) is omitted.
*Source: confirmed with `ApiRmiServerStatus` with no agencies →
`{"agency":[]}` and `ApiIds` with one id → `{"ids":["id0"]}`.*

**[API-024]** (Core) Values MUST have these JSON types:

| Java type of the field | JSON |
|---|---|
| `String` | string |
| `int`, `long`, `Integer`, `Long` | number without fraction |
| `double`, `Double` | number, formatted as in API-025 |
| `boolean`, `Boolean` | `true` / `false` |
| enum | string holding the enum constant name |
| `java.util.Date` | string, formatted as in API-026 |

Fields that the tables of section 3.10 mark as *string* hold strings even when
their content looks numeric or boolean (for example `vehicleType`,
`passengerCount`, `isDeparture`, `affectedByLayover`, route `type`).
*Source: `api/data/*.java` field declarations.*

**[API-025]** (Extended) Floating-point numbers are written with Java's
`Double.toString` algorithm: the shortest decimal that round-trips, always with
at least one fractional digit (`5.0`, not `5`), and in exponent notation when
the magnitude is ≥ 10^7 or < 10^-3 (`1.23456785E7`, `1.0E-5`). A
reimplementation MAY write any valid JSON number with the same numeric value
(`5`, `12345678.5`, `0.00001`); clients parse these fields as numbers.
*Source: confirmed with `ApiVehicleDetails.headway = 12345678.5` →
`"headway":1.23456785E7` and `distanceAlongTrip = 0.00001` → `1.0E-5`.*

**Quirk** — A `double` field holding NaN is written as the bare token `NaN`,
which is not valid JSON. The fields that can carry NaN are the unrounded
primitives `distanceAlongTrip` and `headway` of VehicleDetails and `length` of
Shape; all other floating-point fields are converted to *absent* when NaN. A
reimplementation MUST NOT emit `NaN`; it SHOULD omit the field.

**[API-026]** (Extended) A `java.util.Date` value MUST be written as an XML
Schema `dateTime` string of the form `yyyy-MM-ddTHH:mm:ss[.fff]zone`, built as
follows:

1. *Time zone.* The local date and time are those of the **API server
   process's default time zone** (the JVM default: the `user.timezone`
   property, else the `TZ` environment variable, else the operating system's
   zone), at the instant being written, so daylight-saving time is honoured.
   The agency time zone is **not** used. The packaged Docker image sets no
   time zone, so in that deployment the zone is UTC.
2. *Fraction.* `.fff` is the millisecond part (three digits) with trailing
   zeros removed; when the milliseconds are 0 the fraction, including the
   dot, is omitted. Seconds are always written.
3. *Zone designator.* When the zone's offset from UTC at that instant is zero
   the designator is the single letter `Z`; `+00:00` is never written.
   Otherwise it is `+hh:mm` or `-hh:mm`.

This applies to `CurrentServerDate.currentTime` and to the four `Date` fields
of HoldingTime in this section, and to the date-valued fields of the cache
endpoints in `12-realtime-feeds-and-commands.md`.
*Source: MOXy default conversion of `java.util.Date` to `xsd:dateTime`;
confirmed by requesting `currentServerTime` from the classes and libraries of
the built `api.war` under each default time zone:*

| Instant (epoch ms) | Default time zone | Output |
|---|---|---|
| 1466437800123 | `UTC` | `2016-06-20T15:50:00.123Z` |
| 1466437800120 | `UTC` | `2016-06-20T15:50:00.12Z` |
| 1466437800100 | `UTC` | `2016-06-20T15:50:00.1Z` |
| 1466437800005 | `UTC` | `2016-06-20T15:50:00.005Z` |
| 1466437800000 | `UTC` | `2016-06-20T15:50:00Z` |
| 1466437800000 | `Etc/GMT` | `2016-06-20T15:50:00Z` |
| 1452000000005 | `Europe/London` (winter, offset zero) | `2016-01-05T13:20:00.005Z` |
| 1466437800123 | `Europe/London` (summer) | `2016-06-20T16:50:00.123+01:00` |
| 1466437800123 | `America/New_York` (summer) | `2016-06-20T11:50:00.123-04:00` |
| 1466437800120 | `America/New_York` | `2016-06-20T11:50:00.12-04:00` |
| 1466437800000 | `America/New_York` | `2016-06-20T11:50:00-04:00` |
| 1452000000005 | `America/New_York` (winter) | `2016-01-05T08:20:00.005-05:00` |
| 1466437800000 | `Asia/Kolkata` | `2016-06-20T21:20:00+05:30` |

**Porting note** — The Go layout `2006-01-02T15:04:05.999Z07:00` produces
exactly this text (`.999` drops trailing zeros and the whole fraction when it
is zero; `Z07:00` writes `Z` for a zero offset). `time.RFC3339Nano` differs
only for sub-millisecond values, which do not occur. Format the time in the
process's local zone (`t.In(time.Local)`), or — better — make the zone an
explicit configuration value that defaults to the local zone, and document
it. Clients that parse these strings MUST accept both `Z` and a numeric
offset.

**[API-027]** (Extended) JSON keys SHOULD be written in the order listed in
the tables of section 3.10: first all attribute fields in the listed order,
then all element fields in the listed order. Clients MUST NOT depend on key
order, so this is a SHOULD.
*Source: `@XmlType(propOrder = …)` and field declaration order in
`api/data/*.java`; confirmed by serialization.*

### 3.4 XML serialization

**[API-030]** (Extended) When the chosen media type is `application/xml` the
body MUST be an XML 1.0 document that starts with the declaration
`<?xml version="1.0" encoding="UTF-8"?>`, followed directly by the root
element named in section 3.10. No namespace is declared and no schema is
referenced, with the single exception of API-144.
*Source: `api/data/*.java` `@XmlRootElement`; confirmed by serialization with
the XML provider present.*

**[API-031]** (Extended) In XML, each field marked *attr* in section 3.10 MUST
be an attribute of its object's element, each field marked *elem* MUST be a
child element, and each list field MUST be written as one repeated child
element per member, named as in the table, with no wrapping container element.
An empty list produces no child elements; an absent field produces nothing; an
object with no present fields produces an empty element (`<vehicles/>`).
Scalar values use the same text as the JSON value without quotes (`true`,
`5.0`, `AVL_FEED_BLOCK_ASSIGNMENT`, `2016-06-20T15:50:00.123Z`).
*Source: `api/data/*.java`; confirmed by serialization.*

**[API-032]** (Extended) A response class whose `@XmlRootElement` has no
explicit name uses the Java class name with its first letter lower-cased as the
root element name. These are: `apiVehicles`, `apiVehiclesDetails`, `apiIds`,
`apiRoutes`, `apiRoutesDetails`, `apiTripPatterns`. They are part of the
contract.
*Source: `ApiVehicles.java`, `ApiVehiclesDetails.java`, `ApiIds.java`,
`ApiRoutes.java`, `ApiRoutesDetails.java`, `ApiTripPatterns.java`.*

**Quirk (probable bug)** — In the current build, **every XML response fails
with status 500** (a framework-generated error response, API-065). The module
declares only the MOXy JSON provider (`jersey-media-moxy`); the JAXB XML
provider (`jersey-media-jaxb`) used to arrive transitively through
`jersey-server`, which stopped exporting it during the Jersey 2.3x series
(compile scope in the 2.31 POM, test scope from 2.35 on, including the 3.1.7
used here). The unit tests `vehicleIdsAsXml`, `routesAsXml` and
`agenciesAsXml` pass only because the Jersey test framework puts
`jersey-media-jaxb` on the test class path. The XML shapes in this section are
what the code produces when that provider is present. A reimplementation
SHOULD implement XML as specified (it is the documented contract and the
existing tests assert it) but MAY omit XML if it documents that it does.
*Source: `transitclockApi/pom.xml` dependencies; `web.xml`; confirmed by
requesting `format=xml` against the classes and libraries of the built
`api.war` → "MessageBodyWriter not found for media type=application/xml",
status 500.*

### 3.5 Request validation, API keys and web agencies

**[API-040]** (Core) Every endpoint MUST,
before doing anything else, (1) run the usage check of API-055 and (2) check
the application key from the URL. If the key is not valid the endpoint MUST
respond with status 401, `Content-Type: text/plain`, and the body
`Application key "<key>" is not valid.` (the key as received, inside double
quotes).
*Source: `StandardParameters.java` `validate()`.*

**[API-041]** (Core) A key is valid when it equals, by exact case-sensitive
string comparison, the `applicationKey` column of some row of the `ApiKeys`
table in the web database. Validation MUST use an in-memory cache keyed by key
string, with this algorithm (the whole algorithm is mutually exclusive across
threads):

1. If the key is in the cache, return valid.
2. If the current time is earlier than `lastRead + L` — where `lastRead` is
   the time of the last reload attempt (initially 0) and `L` is
   `transitclock.api.apiKeyLastUpdateLimitSec` seconds — return invalid
   without touching the database.
3. Set `lastRead` to the current time, empty the cache, read **all** rows of
   `ApiKeys`, and put each into the cache.
4. Return whether the key is now in the cache.
5. If any step throws (for example the database is unreachable), log the
   error and return invalid.

The cache is not loaded at start-up; the first request triggers step 3.
*Source: `db/webstructs/ApiKeyManager.java` `isKeyValid()`.*

**Quirk** — Consequences of API-041 that a reimplementation needs to know:

- A newly created key becomes usable at most `L` seconds after the previous
  reload attempt, with no restart.
- A key deleted directly in the database stays valid in a running API server
  until some request presents an unknown key (which triggers a reload).
  A reimplementation MAY improve on this by reloading periodically.
- The cache is emptied *before* the database read. If the read fails, every
  key is invalid (all requests get 401) until a later reload succeeds; the
  next attempt happens on the first request at least `L` seconds later. A
  reimplementation SHOULD keep the old cache when the reload fails.
- There is no configuration flag that disables key validation and no built-in
  default key. The web UI obtains its key from the system property
  `transitclock.apikey` (see `13-web-ui-and-reports.md`).

**[API-042]** (Core) A new key MUST be generated from the application name
alone as follows, so that keys minted by a reimplementation are
indistinguishable from existing ones: append the literal text `some salt` to
the application name; compute the Java `String.hashCode` of the result, that
is, over the UTF-16 code units `c[0..n-1]`, `h = 0; h = 31*h + c[i]` in 32-bit
wrapping arithmetic; write `h` as an unsigned 32-bit value in lower-case
hexadecimal without leading zeros (1 to 8 characters).
*Source: `ApiKeyManager.java` `generateKey()`.*

**Quirk** — Two application names with the same hash get the same key; both rows
are stored and either validates.

**Security note** — a reimplementation MAY, and unless it has to mint the same
keys as Java SHOULD, generate random keys for new applications. Keys already in
the table keep working, because validation is by table lookup, never by
recomputation.

**[API-043]** (Core) Creating a key MUST fail, without writing anything, when
a row with the same `applicationName` already exists; the error message is
`Already have key for application name "<name>"`. Otherwise it stores one row
(`applicationName`, `applicationKey`, `applicationUrl`, `email`, `phone`,
`description`) in the web database and returns it. `applicationName` is the
primary key of the table.
*Source: `ApiKeyManager.java` `generateApiKey()`; `ApiKey.java`.*

**[API-044]** (Extended) Deleting a key by key string MUST delete the matching
row from the web database and remove the key from the cache of the process
that performed the deletion. If no row has that key, an error is logged and
nothing else happens.
*Source: `ApiKeyManager.java` `deleteKey()`.*

**[API-045]** (Core) The command-line tool `CreateAPIKey` MUST accept these
options and create a key per API-043:

| Option | Long form | Argument | Meaning |
|---|---|---|---|
| `-n` | `--name` | required | application name |
| `-u` | `--url` | required | application URL |
| `-e` | `--email` | required | e-mail address |
| `-p` | `--phone` | required | phone number |
| `-d` | `--description` | required | description |
| `-c` | `--config` | optional | configuration file to load first |
| `-h` | `--help` | none | (declared; see quirk) |

On success it prints the stored row to standard output in the form
`ApiKey [applicationName=<n>, key=<k>, applicationUrl=<u>, email=<e>, phone=<p>, description=<d>]`.
If any of `-n -u -e -p -d` is missing, or creation fails, it prints the
exception stack trace and a usage summary to standard output. The Java exit
status is 0 in both cases; a reimplementation MUST exit non-zero on failure.
*Source: `applications/CreateAPIKey.java` `main()`; `ApiKey.java`
`toString()`.*

**Quirk** — `-h` is declared but never tested; it prints help only because the
required options are then missing. The tool writes to
the database named by `transitclock.db.dbName`. When that property is unset
and the Hibernate configuration defines no connection URL, the URL is built
from its parts with the database name `null` and the connection fails
(`docs/setup.md` documents passing `-Dtransitclock.db.dbName=web`); when the
Hibernate configuration defines `hibernate.connection.url`, that URL is used
and the name plays no part.

**[API-046]** (Core) The API server MUST treat an agency ID as known only if
it can obtain a service interface for it. When no interface can be obtained,
the helper raises status 400 with the message `Agency ID <agency> is not
valid` (but see API-061 for what the client actually receives).
*Source: `StandardParameters.java` `getVehiclesInterface()`,
`getPredictionsInterface()`, `getConfigInterface()`,
`getServerStatusInterface()`; `ipc/rmi/ClientFactory.java` `getInstance()`;
`ipc/rmi/RmiStubInfo.java` `getHostName()`.*

In the Java system "can obtain a service interface" means: a registry answers
on the chosen host and publishes the agency's service names
(`10-service-interfaces.md`, IPC-304). The host is the host override
`transitclock.rmi.rmiHost` when set, otherwise the `hostName` of the agency's
`WebAgencies` row, otherwise — **when the agency has no `WebAgencies` row** —
no host name, which means the API server's own host. A `WebAgencies` row is
therefore *not* required: an API server on the same host as an agency's Core
serves that agency with an empty `WebAgencies` table (the missing row is
logged as an error each time a connection to the Core is created or
re-created). An agency ID is rejected as not valid when no registry
publishing its names is found on the chosen host, or when the host has to come
from the `WebAgencies` table and that table cannot be read; the attempt is repeated on
every request for that agency ID until it succeeds, so an agency becomes
valid as soon as its Core is up. An interface, once obtained, is kept for
the life of the process (IPC-306), so an agency does not become "not valid"
again when its Core stops; calls then fail per API-062.

**Porting note** — What a reimplementation does for an agency ID with no
directory entry is a design decision (`10-service-interfaces.md`, IPC-304
Porting note): either serve it when the agency is hosted in the same process
or on the same host, as Java does, or treat it as unknown. Both satisfy this
requirement; the choice MUST be documented. Note that three response builders
need the `WebAgencies` row itself and fail without it even when the interface
exists: `vehiclesDetails` (API-107), the active-block endpoints (API-085) and
`agencies` (which lists only agencies that have rows, API-162).

**[API-047]** (Core) The API server MUST keep an in-memory copy of the
`WebAgencies` table, loaded on first use and reloaded from the web database
when it is older than the caller's freshness limit:

- listing all web agencies (used by `agencies` and all-agency
  `predictionsByLoc`): reload when older than 5 minutes; the list is ordered
  by the agency's display name ascending (Java `String.compareTo`, null as
  empty string);
- looking up one web agency for response building (`vehiclesDetails`, the
  active-block endpoints, all-agency `predictionsByLoc`): in practice never
  reload on age (the Java limit is 2 147 483 647 ms, about 24.8 days), but if
  the agency ID is missing and the copy is older than 1 minute, reload once
  and look again;
- looking up an agency's host name for a service connection (API-046): reload
  when older than 30 seconds (`10-service-interfaces.md`, IPC-305).

All three use the same copy and the same read time, so a reload triggered by
one resets the age seen by the others.

> **Quirk.** The ordered list returned by the first look-up is a separate
> snapshot. Java rebuilds it from the copy only when the listing call itself
> performs the reload (the copy is older than 5 minutes at that call) or when
> no list has been built yet. A reload triggered by either of the other two
> look-ups replaces the copy and resets the read time but leaves the list as
> it was. `agencies` and all-agency `predictionsByLoc` then keep using the old
> list, and the old web-agency objects with their cached display names and
> agency records, until a listing call next finds the copy more than 5 minutes
> old; while host-name look-ups keep reloading the copy more often than that,
> the list is never rebuilt. A reimplementation SHOULD rebuild the ordered
> list on every reload of the copy.

A web agency's display name and its first GTFS agency record are fetched from
the agency's Core with `ConfigInterface.getAgencies()` on first use and then
cached in the web-agency object until the table is reloaded; if the Core
cannot be reached the display name falls back to the agency ID and is cached
as such.
*Source: `db/webstructs/WebAgency.java` `getCachedOrderedListOfWebAgencies()`,
`getCachedWebAgency()`, `updateCacheIfShould()`, `getAgency()`,
`getAgencyName()`.*

**[API-048]** (Core) The command-line tool `CreateWebAgency` MUST take seven
positional arguments — `agencyId hostName dbName dbType dbHost dbUserName
dbPassword` — and store one `WebAgencies` row with `active = true` and the
password encrypted (see `01-domain-model-and-schema.md`) in the web database,
after printing `Storing <row>`. The web database is chosen exactly as for the
readers: the database named by `transitclock.db.dbName` when that property is
set; only when it is unset does the tool fall back to the name `web`. In
either case, when the Hibernate configuration defines
`hibernate.connection.url`, that URL is used and the name plays no part. With
five or fewer arguments it prints a usage line to standard error and exits
with status -1 (255).
*Source: `applications/CreateWebAgency.java` `main()`;
`db/webstructs/WebAgency.java` `store()`; `db/hibernate/HibernateUtils.java`
`getSessionFactory()` (`dbName = DbSetupConfig.getDbName(); if (dbName ==
null) dbName = agencyId;`), `createSessionFactory()`.*

**Quirk** — The argument-count check is `args.length <= 5`, so six arguments
pass the check and then fail with an array-index error, and extra arguments
are ignored. A reimplementation MUST reject any count other than seven
(`14-operations-and-tooling.md`, OPS-073). The usage text lists
the argument positions incorrectly (`dbName = args[1]`). The fallback name
`web` exists only in this tool: the readers (the API server, `CreateAPIKey`)
have no fallback, so with `transitclock.db.dbName` unset and no connection
URL in the Hibernate configuration this tool writes to `web` while the
readers fail to connect. The `active` column is stored but no code in this
section reads it: inactive web agencies are still listed and queried.

### 3.6 Rate limiting and request logging

**[API-055]** (Extended) The usage check that runs at the start of every
validated request MUST always pass. The Java system has no rate limiting: the
method is an empty placeholder (its comment says the previous per-IP
implementation was removed because it was not thread-safe). There is no 429
response.
*Source: `api/utils/UsageValidator.java` `validateUsage()`.*

**Quirk** — Two parameters, `transitclock.usage.maxRequests` and
`transitclock.usage.maxRequestsTimeMsec`, and a per-IP map are still declared
but never read. If a reimplementation adds rate limiting, the intended design
was: at most `maxRequests` requests per client IP address within a sliding
window of `maxRequestsTimeMsec` milliseconds, answered with status 429. That is
a new feature, not existing behavior.

**[API-056]** (Extended) The API server does not record API calls. The servlet
filter `ApiLoggingFilter` only logs `ApiLoggingFilter init` / `destroy` at
info level and, if request processing throws, logs
`Filter caught exception: ` with the stack trace and rethrows. It writes
nothing to the database and nothing per request.
*Source: `api/utils/ApiLoggingFilter.java`.*

**Quirk** — The filter is mapped to the URL pattern `/api/*` *inside* the
`/api` context, that is, to `/api/api/*`, which no endpoint uses; it never
runs for real requests. The "API Calls" pages of the web UI
(`13-web-ui-and-reports.md`) are an interactive catalogue of endpoints with
parameter forms; they do not read any call log. `web.xml` also declares an
error page `/error/messageOnlyError.jsp` for status 416 that does not exist in
this module.
*Source: `web.xml`.*

**[API-057]** (Extended) When an endpoint converts an exception into an error
response (API-061) it MUST log the exception at error level with the message
`Bad Request`. In Java the cache endpoints, `resetVehicle`, `cancelTrip` and
`reenableTrip` log nothing; a reimplementation SHOULD log those too.
*Source: `WebUtils.java` `badRequestException(Throwable)` (logs) and
`badRequestException(String)` (does not).*

### 3.7 Error responses

**[API-060]** (Core) Every error response that endpoint code builds **with a
message** (an *application-written* error response) MUST have
`Content-Type: text/plain`, the header `Access-Control-Allow-Origin: *`
(once, API-014), and a body that is the bare message text (no JSON or XML
envelope, no trailing line break), regardless of the requested format. These
are the 401 of API-040 and every 400 for which this section or
`12-realtime-feeds-and-commands.md` states a message. Their status **and**
body are normative, except where a body is explicitly said not to be.
*Source: `WebUtils.java` `badRequestException(int, String)`.*

**[API-061]** (Core) Each data endpoint runs its work — obtaining the service
interface, calling the service operation(s), building the response document
and choosing the media type — inside one guarded block. Any failure inside
that block MUST produce status 400. The Java body is the failure's message:

| Failure inside the guarded block | Status | Java body |
|---|---|---|
| A service operation fails with a message (transport failure, API-062; an error raised in the Core that has message text) | 400 | the exception message, verbatim |
| The endpoint itself raised a 400 with a specific message (for example "route … does not exist", "Agency ID … is not valid", "Format … not valid") | 400 | the literal text `HTTP 400 Bad Request` |
| A null dereference in the API server process, for example while building the response | 400 | the Java 21 runtime's descriptive text, for example `Cannot invoke "java.lang.Double.doubleValue()" because "lat" is null` |
| A failure that has no message text: a null-reference error raised inside the Core (its descriptive text is not transmitted — `10-service-interfaces.md`, IPC-309), or the "not bound" failure of IPC-309 | 400 | none; the response is framework-generated (API-065) |

The second row is the surprising one: the specific message is lost, because
the guard catches every exception — including the 400 the endpoint has just
built — re-wraps it, and uses its generic description. Of the Java bodies only
`HTTP 400 Bad Request` is stable text; the others are exception messages and
are not normative.
*Source: `TransitimeApi.java` (`catch (Exception e) { throw
WebUtils.badRequestException(e); }`); `WebUtils.java`
`badRequestException(Throwable)` (uses `getMessage()`);
`jakarta.ws.rs.WebApplicationException` message computation; confirmed
against the built classes.*

**Which specific 400 messages reach the client.** Whether a message survives
depends only on which exception types the endpoint's handler catches, and on
whether the message is raised inside the handler's guarded block:

| Endpoints | Handler catches | Specific messages that reach the client | Messages replaced by `HTTP 400 Bad Request` |
|---|---|---|---|
| Every agency endpoint of section 3.11 except those in the next three rows | every exception | only those raised **before** the guarded block: `Must specify serviceId` (`block`, API-128) and the `maxDistance` message (`predictionsByLoc`, API-116) | `Agency ID … is not valid`, the format/`Accept` messages of API-010, and every "… does not exist" / "Invalid specifier …" message |
| `vehicleLocation` | every exception | none | as the row above |
| `vehiclesDetails` | every exception; the response-building step additionally swallows its own failures | none | `Agency ID … is not valid`, "Invalid specifier …"; a bad `format`/`Accept` gives **204** (API-107 Quirk) |
| `rmiStatus`, `currentServerTime` | nothing (no guarded block) | all: the format/`Accept` messages of API-010; for `currentServerTime` also `Agency ID … is not valid` | none; any other failure is a 500 (API-064) |
| `agencies` (non-agency) | transport failures only | the format/`Accept` messages of API-010 | none; any other failure is a 500 |
| `predictionsByLoc` (non-agency) | every exception | the `maxDistance` message (raised before the guarded block, API-164) | the format/`Accept` messages |
| SIRI endpoints, cache endpoints, `GET pushAvl` (`12-realtime-feeds-and-commands.md`) | every exception | only those raised before the guarded block (stated there) | `Agency ID … is not valid`, format/`Accept` messages |
| `resetVehicle`, `cancelTrip`, `reenableTrip` (`12-realtime-feeds-and-commands.md`) | transport failures only | all: `Agency ID … is not valid`, the format/`Accept` messages, the command's own messages | none; any other failure is a 500 |
| `POST pushAvl` (`12-realtime-feeds-and-commands.md`) | JSON and input/output errors (which include transport failures) only | `Agency ID … is not valid` (raised inside the guarded block but not caught), the format/`Accept` messages (raised after it), the JSON parser's messages | none; any other failure is a 500 |

The 401 of API-040 MUST be raised before any guarded block and reach the
client intact, on every endpoint.
*Source: the `catch` clauses of each method in `TransitimeApi.java`,
`TransitimeNonAgencyApi.java`, `SiriApi.java`, `CacheApi.java`,
`CommandsApi.java`; confirmed by requests against the built classes.*

**Quirk** — A reimplementation MAY return the specific message instead of
`HTTP 400 Bad Request`, and SHOULD do so uniformly; the status code (400) and
the `text/plain` type are what clients rely on. The message SHOULD be a short,
stable text per failure (Security note under API-065).
The web UI displays the body of failed requests in some places but does not
parse it.

**[API-062]** (Core) When the Core of the requested agency cannot be reached,
the client MUST receive status 400 (not 502/503) from every endpoint whose
handler catches the failure (API-061; `rmiStatus` does not call the Core, and
`currentServerTime` answers 500 — API-160). The body text is **not
normative**. In the Java system it is one of:

- `HTTP 400 Bad Request` — no interface could be created since the API server
  started (API-046), on the endpoints that mask that message (API-061);
- the transport's own error text, when the reconnection attempt after the
  failed call fails too — the usual case for a Core that is down, because its
  registry is down with it; for a refused connection the text begins
  `Connection refused to host: <host>; nested exception is:`;
- a long diagnostic sentence beginning `Remote method <Interface>.<method>()
  for agency <agency> encountered exception.` and containing `Gave up after
  second attempt.` — when the registry still answered and the retried call
  failed as well;
- no application body (a framework-generated response, API-065) — when the
  failure carries no message text;
- the runtime's null-reference text, in the last case of the table under
  IPC-309.

`10-service-interfaces.md`, IPC-309, states which occurs when. A
reimplementation SHOULD send one short fixed message such as
`Agency <agency> is not available`.
*Source: `TransitimeApi.java`; `ipc/rmi/RmiCallInvocationHandler.java`
`invoke()`; `ipc/rmi/ClientFactory.java` `getRmiStub()`. The outcomes of
IPC-309 were observed against a live registry.*

**[API-063]** (Core) A query parameter that is present, not empty, and cannot
be converted to its declared numeric type (`numPreds=abc`, `lat=x`, `t=1.5`)
MUST produce status 404 (a framework-generated error response, API-065; the
endpoint code does not run). Boolean parameters never fail: any value other
than `true` (case-insensitive) is `false`. A numeric parameter that is
present but empty is not an error (API-070).
*Source: JAX-RS rule for `@QueryParam` conversion failures, as applied to the
`int`, `double`, `Double`, `boolean`, `Boolean` parameters in
`TransitimeApi.java`; confirmed against the built classes.*

**Quirk** — 404 for a malformed number is a JAX-RS convention that surprises
clients. A reimplementation MAY return 400 with a text message instead; no
known client depends on the 404.

**[API-064]** (Core) Failures not covered above — an exception that no
handler catches (API-061 lists which handlers catch what), or a response that
cannot be serialized — MUST produce status 500 (a framework-generated error
response, API-065).
*Source: JAX-RS runtime default.*

**[API-065]** (Core) *Framework-generated error responses.* An error response
is *framework-generated* when no endpoint code wrote a body for it. These
are: 404 for an unknown path and for a malformed numeric parameter
(API-003, API-063); 405 (API-003); 406 (API-011); every 500 (API-064); 400
for an unparseable `DateParam` / `DateTimeParam` value (API-071, API-072);
and 400 for a failure that has no message text (API-061, last row). For
these responses:

- the **status code is normative**;
- the **body and the `Content-Type` are not normative**, and clients MUST NOT
  parse them;
- the headers of API-014 (and API-015) are present, as on every response;
- a reimplementation SHOULD send a short `text/plain` body naming the
  problem (for example `Not Found`, `Method Not Allowed`,
  `numPreds must be an integer`) — a small JSON object is equally acceptable —
  and MUST NOT include a stack trace, source-file names, class names or other
  internals of the server.

*Source: `org.glassfish.jersey.servlet.internal.ResponseWriter` (calls
`HttpServletResponse.sendError` for a response with status ≥ 400 and no
entity); Tomcat's default error report; observed by running the packaged web
application in an embedded Tomcat 10.1 (the Docker image uses Tomcat 11 with
its default error-report settings; `web.xml` declares no error page for these
statuses).*

What the Java system sends, for information: the servlet container's default
error page — `Content-Type: text/html;charset=utf-8` and an HTML document
titled `HTTP Status <code> – <reason phrase>` that gives a type (`Status
Report`), a message and a description. The
same code run outside a servlet container (as the unit tests run it)
produces an empty body with no `Content-Type` instead, which is why neither
form can be relied on.

**Security note** — the last clause of the list above applies to every
response. A reimplementation MUST write the details of a failure to its log and
send the client only the short text.

Summary of the responses (a `Content-Type` of "—" means framework-generated,
API-065):

| Condition | Status | Content-Type | Body |
|---|---|---|---|
| Success | 200 | `application/json` or `application/xml` | document |
| Unknown path / command | 404 | — | not normative |
| Malformed numeric query parameter | 404 | — | not normative |
| Method other than GET, HEAD, OPTIONS | 405 | — | not normative |
| `Accept` not satisfiable | 406 | — | not normative |
| Invalid application key | 401 | `text/plain` | `Application key "<key>" is not valid.` |
| Bad `format` / `Accept` (inside guarded block) | 400 | `text/plain` | `HTTP 400 Bad Request` |
| Bad `format` / `Accept` on `rmiStatus`, `currentServerTime`, `agencies` | 400 | `text/plain` | the message of API-010 |
| Bad `format` / `Accept` on `vehiclesDetails` | 204 | none | none |
| Unknown agency (no interface, API-046) | 400 | `text/plain` | `HTTP 400 Bad Request`; on `currentServerTime`, `Agency ID <agency> is not valid` |
| Core unreachable | 400 | `text/plain`, or — | see API-062; not normative |
| Requested object does not exist | 400 | `text/plain` | `HTTP 400 Bad Request` |
| Unparseable `DateParam` / `DateTimeParam` | 400 | — | not normative |
| Rate limit exceeded | — | — | never happens (API-055) |
| `format=human` on a document endpoint; any XML request in the current build; a failure no handler catches | 500 | — | not normative |

### 3.8 Parameter conventions

**[API-070]** (Core) The following conventions apply to every endpoint in
section 3.11:

- `r` — a route specifier (route ID or route short name). Where the endpoint
  declares it *repeated*, it may be given several times (`r=1&r=2`) and the
  values form a list in request order.
- `s` — a stop specifier (stop ID or stop code); repeated only for
  `predictions`.
- `rs` — a route/stop pair written `<route specifier>|<stop specifier>`; see
  API-111.
- `v` — a vehicle ID; repeated where stated.
- `numPreds` — maximum number of predictions per route/stop/destination
  requested from the predictions service.
- `t` — "allowable before time" in seconds for the active-block endpoints.
- `format` — see API-010. It is accepted by every endpoint.
- Unknown query parameters are ignored.
- A repeated parameter that is absent is an empty list, never null. A
  non-repeated string parameter that is absent is null; one that is present
  but empty (`tripId=`) is the empty string.
- A non-string parameter that is present but **empty** (`numPreds=`, `lat=`,
  `date=`, `at=`) is never a conversion error. It takes its declared default
  when it has one; otherwise it is treated exactly as absent: null for the
  nullable types (`Double`, `Integer`, `Boolean`, `DateParam`,
  `DateTimeParam`), and `0` / `0.0` / `false` for a primitive type declared
  without a default.
- Parameter names are case-sensitive.

*Source: `TransitimeApi.java` `@QueryParam` / `@DefaultValue` declarations.*

**[API-071]** (Extended) The date parameter type used by some commands of
`12-realtime-feeds-and-commands.md` (`DateParam`) MUST parse its text as an ISO
8601 calendar date `yyyy-MM-dd`, optionally followed by a UTC offset
(`2016-09-03`, `2016-09-03+01:00`); the offset is ignored. Its string form is
`yyyy-MM-dd`. Non-empty text that does not parse MUST produce status 400 (a
framework-generated error response, API-065). An absent or empty parameter
(`date=`) is null.
*Source: `api/rootResources/DateParam.java` (`DateTimeFormatter.ISO_DATE`);
the JAX-RS runtime's handling of a parameter class whose constructor fails
(400 for a non-empty value, null for an empty one); confirmed against the
built classes.*

**[API-072]** (Extended) The date-time parameter type (`DateTimeParam`) MUST
parse its text as an ISO 8601 local date-time without offset:
`yyyy-MM-ddTHH:mm`, optionally `:ss`, optionally a fractional second
(`2018-02-02T18:02:00`). The value is a local date-time with no zone. The
only endpoints that take this type, `cancelTrip` and `reenableTrip`
(`12-realtime-feeds-and-commands.md`), pass that local date-time to the Core
unconverted, and the Core interprets it in its own default time zone
(`10-service-interfaces.md`, IPC-153). The class also has an epoch-value
accessor that interprets the local date-time **as UTC**, truncates to whole
seconds and multiplies by 1000; **no endpoint calls it**.
Non-empty text that does not parse MUST produce status 400 (a
framework-generated error response, API-065). An absent or empty parameter
(`at=`) is null.
*Source: `api/rootResources/DateTimeParam.java`
(`DateTimeFormatter.ISO_LOCAL_DATE_TIME`, `getTimeStamp()`); confirmed
against the built classes.*

**Quirk** — Neither interpretation uses the agency time zone: for the two
endpoints `18:02` means 18:02 in the Core process's default zone, and for the
unused epoch accessor it means 18:02 UTC. Both classes declare a
`SimpleDateFormat` field that no endpoint uses.

### 3.9 Number, time and location formatting

**[API-080]** (Core) "Rounded to *p* places" in this section means the
function `round(v, p)`: if `v` is NaN return NaN; compute `u = v × 10^p`; if
`u` is outside the signed 64-bit range return `v` unchanged; otherwise return
`trunc(u + 0.5) / 10^p` for `v ≥ 0` and `trunc(u − 0.5) / 10^p` for `v < 0`
(round half away from zero, in binary floating point). The result is a number;
trailing zeros are not preserved (`38.96`, not `38.96000`).
*Source: `utils/MathUtils.java` `round()`.*

**[API-081]** (Core) Every latitude and longitude in a response document
(locations, stops, shapes, stop-path points, extents) MUST be rounded to 5
places (about 1 m).
*Source: `ApiTransientLocation.java` constructor; `ApiExtent.java`
constructor.*

**[API-082]** (Legacy) Before rounding, a latitude/longitude pair used for a
*location* (vehicle `loc`, stop, shape point, stop-path point,
`locationOfNextPredictedVehicle` — not extents) MUST be passed through the
China GPS offset: if the point lies inside the rectangle 0.8293 ≤ lat ≤
55.8271 and 72.004 ≤ lon ≤ 137.8347 it is shifted from WGS 84 to the GCJ-02
("Mars") datum; otherwise it is unchanged. The transformation is
`ChinaGpsOffset.transform`, given below (also specified in `03-utilities.md`).
The rectangle also covers Korea,
Japan, Mongolia, most of India and South-East Asia, where the shift is wrong.

```
a  = 6378245.0                      # Krasovsky 1940 semi-major axis
ee = 0.00669342162296594323
x = lon - 105.0;  y = lat - 35.0;  PI = 3.141592653589793

dLat = -100.0 + 2.0*x + 3.0*y + 0.2*y*y + 0.1*x*y + 0.2*sqrt(|x|)
     + (20.0*sin(6.0*x*PI) + 20.0*sin(2.0*x*PI)) * 2.0/3.0
     + (20.0*sin(y*PI)     + 40.0*sin(y/3.0*PI)) * 2.0/3.0
     + (160.0*sin(y/12.0*PI) + 320*sin(y*PI/30.0)) * 2.0/3.0
dLon = 300.0 + x + 2.0*y + 0.1*x*x + 0.1*x*y + 0.1*sqrt(|x|)
     + (20.0*sin(6.0*x*PI) + 20.0*sin(2.0*x*PI)) * 2.0/3.0
     + (20.0*sin(x*PI)     + 40.0*sin(x/3.0*PI)) * 2.0/3.0
     + (150.0*sin(x/12.0*PI) + 300.0*sin(x/30.0*PI)) * 2.0/3.0

radLat = lat/180.0*PI;  magic = 1 - ee*sin(radLat)^2;  sqrtMagic = sqrt(magic)
dLat = (dLat*180.0) / ((a*(1-ee)) / (magic*sqrtMagic) * PI)
dLon = (dLon*180.0) / (a/sqrtMagic * cos(radLat) * PI)
result = (lat + dLat, lon + dLon)
```
*Source: `ApiTransientLocation.java` constructor; `utils/ChinaGpsOffset.java`
`transform()`, `transformLat()`, `transformLon()`, `outOfChina()`.*

**Quirk** — The shift is applied unconditionally by geography with no
configuration switch, and it is not applied to extents, so within the
rectangle a route's extent and its stops disagree by up to ~500 m. A
reimplementation serving agencies only outside the rectangle may omit it; one
serving agencies inside the rectangle but outside mainland China should
consider it a bug.

**[API-083]** (Core) A time of day is written by `timeOfDayStr(secs)` as
`HH:MM:SS`: hours = secs ÷ 3600, minutes = (secs mod 3600) ÷ 60, seconds =
secs mod 60, each zero-padded to at least two digits; hours are not wrapped at
24 (`25:00:00`, `100:00:00`); a negative value is formatted from its absolute
value with a leading `-`. `timeOfDayShortStr(secs)` is the same without the
seconds part (`HH:MM`, seconds truncated, not rounded).
*Source: `utils/Time.java` `timeOfDayStr()`, `timeOfDayShortStr()`.*

**[API-084]** (Core) Epoch times in response documents are **seconds** since
1970-01-01T00:00:00Z, obtained from the service's millisecond value by integer
division by 1000 (truncation), except where a field is stated to be
milliseconds or a formatted string.
*Source: `ApiGpsLocation.java`, `ApiPrediction.java`,
`ApiVehicleDetails.java`.*

**[API-085]** (Extended) The only wall-clock string rendered in the agency's
time zone is VehicleDetails `layoverDepTimeStr`, formatted `HH:mm:ss`
(24-hour). The time zone is that of the first GTFS agency of the web agency
(API-047). If the web agency is registered but its Core's agency record cannot
be obtained, `vehiclesDetails` uses the API server's default time zone, while
the active-block endpoints fail with status 400 as soon as the document
contains one block (the Java body is the runtime's null-reference text,
API-061; with no active blocks the request succeeds). If the agency has no
`WebAgencies` row at all, both fail with status 400 in the same way
(`vehiclesDetails` always — API-107; the active-block endpoints when there is
at least one block).
*Source: `ApiVehiclesDetails.java` constructor; `ApiActiveBlock.java`
constructor; `utils/Time.java` `timeStrForTimezone()`.*

**[API-086]** (Extended) The helper `AgencyTimezoneCache.get(agencyId)` MUST
return the time zone of the first GTFS agency returned by
`ConfigInterface.getAgencies()` for that agency ID, caching it for the life of
the process; it returns nothing (and caches nothing) when the call fails with
a transport error or the first agency has no time zone. It is used by the
SIRI and GTFS-realtime resources (`12-realtime-feeds-and-commands.md`), not by
the endpoints of this section.
*Source: `api/utils/AgencyTimezoneCache.java` `get()`.*

**Quirk** — Two further cases do not "return nothing" in the Java helper; they
raise an error that propagates to the calling endpoint, whose own error
handling then applies: (1) no service interface can be obtained for the
agency (API-046) — a null dereference; (2) the Core returns an empty list of
agencies — an index-out-of-range error. Only the transport error is caught.
A reimplementation SHOULD treat both as "no time zone" unless the calling
endpoint's specified behaviour depends on the error (see
`12-realtime-feeds-and-commands.md`, FEED-009).

**Quirk** — `AgencyTimezoneCache` never refreshes, so a changed agency time
zone needs an API server restart; its map is not synchronized.

**[API-087]** (Core) Lists of identifiers returned in an Ids document MUST be
sorted "numerically": each ID is mapped to a sort key by locating its first
run of decimal digits and left-padding that run with zeros to 8 digits (IDs
without digits, and runs of 8 or more digits, are unchanged), and the IDs are
ordered by comparing the sort keys as strings by UTF-16 code unit. Only the
first digit run is padded. The IDs themselves are output unchanged. The sort
is stable, so IDs with equal sort keys (`7` and `00000007`) keep the order in
which the service returned them. (Java tests digits with `Character.isDigit`,
which also accepts non-ASCII decimal digits.)
*Source: `ApiIds.java` constructor; `utils/StringUtils.java`
`sortIdsNumerically()`, `paddedName()`.*

**[API-088]** (Core) Units in response documents are: distances in metres,
speeds in metres per second unless the field name says otherwise, headings in
degrees clockwise from north, schedule adherence in milliseconds (positive =
early), times of day in seconds after midnight of the service day.
*Source: `api/data/*.java`.*

### 3.10 Response documents

Each table lists the fields of one object in output order. Columns:

- **Key** — the JSON key and the XML attribute or element name.
- **XML** — `attr` (XML attribute) or `elem` (child element; `elem*` means one
  repeated element per list member, a JSON array).
- **Type** — `string`, `int` (number without fraction), `number`
  (floating point), `bool`, `dateTime` (API-026), an object name, or
  `[Object]` for an array.
- **Present** — `always`, or the condition under which the field appears;
  otherwise it is omitted (API-022). "if set" means "when the value supplied
  by the service is not null".
- **Value** — where the value comes from. "Service" values are fields of the
  record returned by the service operation; their meaning is defined in
  `10-service-interfaces.md`.

**[API-170]** (Core) A response document MUST contain exactly the fields
listed for it in this section — no additional keys — with the stated names,
types and presence rules. Root element names apply to XML only (API-020).
*Source: `api/data/*.java`.*

#### Ids

**[API-171]** (Core) Root element `apiIds`.

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `ids` | elem* | [string] | always | the IDs, sorted per API-087 |

```json
{"ids":["9","10","V1","V2","V10"]}
```
*Source: `ApiIds.java`.*

#### Location, GpsLocation, Extent

**[API-172]** (Core) These three objects appear inside other documents.

Location:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `lat` | attr | number | always | latitude, API-082 then API-081 |
| `lon` | attr | number | always | longitude, API-082 then API-081 |

GpsLocation (a vehicle's last reported position):

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `lat` | attr | number | always | reported latitude, API-082 then API-081 |
| `lon` | attr | number | always | reported longitude, API-082 then API-081 |
| `time` | attr | int | always | GPS fix time, epoch seconds (API-084) |
| `speed` | attr | number | if the reported speed is not NaN | speed in m/s rounded to 1 place |
| `heading` | attr | number | if the reported heading is not NaN | heading in degrees rounded to 1 place |

Extent (a bounding box; no China offset):

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `minLat` | attr | number | always | rounded to 5 places |
| `minLon` | attr | number | always | rounded to 5 places |
| `maxLat` | attr | number | always | rounded to 5 places |
| `maxLon` | attr | number | always | rounded to 5 places |

*Source: `ApiTransientLocation.java`, `ApiLocation.java`,
`ApiGpsLocation.java`, `ApiExtent.java`.*

#### Vehicles

**[API-173]** (Extended) Root element `apiVehicles`.

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `vehicles` | elem* | [Vehicle] | always | one per vehicle, in the order the service returned them |

Vehicle:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `id` | attr | string | always | vehicle ID |
| `routeId` | attr | string | if set | route ID of the vehicle's assignment |
| `routeShortName` | attr | string | if set | route short name |
| `headsign` | attr | string | if set | headsign of the current trip |
| `direction` | attr | string | if set | direction ID of the current trip |
| `vehicleType` | attr | string | always | the service's vehicle type (the GTFS `route_type` of the matched route); the string `3` when the service gives none |
| `uiType` | attr | string | only when not "normal" | `secondary` or `minor` (API-101) |
| `scheduleBased` | attr | bool | only when true | `true` when the vehicle record is a schedule-based placeholder rather than a real vehicle |
| `loc` | elem | GpsLocation | always | last reported position |

```json
{"vehicles":[
  {"id":"7102","routeId":"5A","routeShortName":"5A","headsign":"L'Enfant Plaza",
   "direction":"0","vehicleType":"3",
   "loc":{"lat":38.96001,"lon":-77.44749,"time":1466437800,"speed":11.2,"heading":87.0}},
  {"id":"7110","vehicleType":"3","uiType":"minor",
   "loc":{"lat":38.9,"lon":-77.03,"time":1466437795}}
]}
```
*Source: `ApiVehicles.java`, `ApiVehicle.java`, `ApiVehicleAbstract.java`.*

#### VehiclesDetails

**[API-174]** (Extended) Root element `apiVehiclesDetails`.

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `vehicles` | elem* | [VehicleDetails] | always | in service order, after the `onlyAssigned` filter (API-106) |

VehicleDetails (also used inside ActiveBlock, API-187):

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `id` | attr | string | always | as Vehicle |
| `routeId` | attr | string | if set | as Vehicle |
| `routeShortName` | attr | string | if set | as Vehicle |
| `routeName` | attr | string | if set | route name |
| `headsign` | attr | string | if set | as Vehicle |
| `direction` | attr | string | if set | as Vehicle |
| `vehicleType` | attr | string | always | as Vehicle |
| `uiType` | attr | string | only when not "normal" | as Vehicle |
| `scheduleBased` | attr | bool | only when true | as Vehicle |
| `schAdh` | attr | int | if the vehicle has a real-time schedule adherence | adherence in milliseconds: scheduled time − actual time, so positive = early and negative = late (`10-service-interfaces.md`, IPC-222; the opposite sign of a prediction's `delay`) |
| `schAdhStr` | attr | string | with `schAdh` | text form, see below |
| `block` | attr | string | if set | block ID |
| `blockMthd` | attr | string | if set | how the block was assigned: one of `AVL_FEED_BLOCK_ASSIGNMENT`, `AVL_FEED_ROUTE_ASSIGNMENT`, `BLOCK_FEED`, `AUTO_ASSIGNER`, `ASSIGNMENT_TERMINATED`, `ASSIGNMENT_GRABBED`, `COULD_NOT_MATCH` |
| `trip` | attr | string | if set | trip ID |
| `tripPattern` | attr | string | if set | trip pattern ID |
| `delayed` | attr | bool | only when true | vehicle is flagged delayed |
| `layover` | attr | bool | only when true | vehicle is at a layover |
| `layoverDepTime` | attr | int | only when at a layover | **predicted** departure from the layover, epoch seconds (IPC-223); 0 when Core has no prediction for it |
| `layoverDepTimeStr` | attr | string | only when at a layover | the same instant as `HH:mm:ss` in the agency time zone (API-085) |
| `nextStopId` | attr | string | if set | next stop ID |
| `nextStopName` | attr | string | if set | next stop name |
| `isScheduledService` | attr | bool | always | `true` unless the service's frequency start time is > 0 |
| `freqStartTime` | attr | int | only when `isScheduledService` is false | epoch **milliseconds** at which the vehicle started its current frequency-based trip (`10-service-interfaces.md`, IPC-222), copied without conversion |
| `isAtStop` | attr | bool | always | whether the vehicle is matched at a stop |
| `distanceAlongTrip` | attr | number | always | metres from trip start, not rounded; `0.0` unless the record is a complete vehicle record with a trip |
| `licensePlate` | attr | string | if set | licence plate from the AVL report |
| `isCanceled` | attr | bool | always | `false` unless the record is a complete vehicle record with a trip and the trip is cancelled |
| `headway` | attr | number | always | the vehicle's last computed headway in **milliseconds** (`10-service-interfaces.md`, IPC-227; `07-arrivals-departures-headways-holding.md`), not rounded; `-1.0` when there is none or the record has no trip |
| `loc` | elem | GpsLocation | always | last reported position |
| `driver` | elem | string | if set | driver ID from the AVL report |
| `holdingTime` | elem | HoldingTime | if set | API-175 |

`schAdhStr` is built from the adherence `ms`: if |ms| < 120 000 the text is
`ms/1000` with exactly one fractional digit followed by ` sec`, otherwise
`ms/60000` with exactly one fractional digit followed by ` min`; then
` (early)` if ms > 0, ` (ontime)` if ms = 0, ` (late)` if ms < 0. Examples:
`45.0 sec (early)`, `-2.5 min (late)`, `0.0 sec (ontime)`. The division is done
in 32-bit floating point and the single digit is rounded half-even.

```json
{"vehicles":[
  {"id":"7102","routeId":"5A","routeShortName":"5A","routeName":"5A - DC-Dulles",
   "headsign":"L'Enfant Plaza","direction":"0","vehicleType":"3",
   "schAdh":-45000,"schAdhStr":"-45.0 sec (late)","block":"SE-08",
   "blockMthd":"AVL_FEED_BLOCK_ASSIGNMENT","trip":"868588900","tripPattern":"shape_5A_0",
   "nextStopId":"2365","nextStopName":"Herndon-Monroe Park & Ride",
   "isScheduledService":true,"isAtStop":false,"distanceAlongTrip":10432.7,
   "isCanceled":false,"headway":-1.0,
   "loc":{"lat":38.96001,"lon":-77.44749,"time":1466437800,"speed":11.2,"heading":87.0},
   "driver":"D123"}
]}
```
*Source: `ApiVehiclesDetails.java`, `ApiVehicleDetails.java`,
`ApiVehicleAbstract.java`, `core/TemporalDifference.java` `toString()`,
`utils/Time.java` `elapsedTimeStr()`.*

**Quirk** — `freqStartTime` is copied from the service without unit
conversion, so it is in epoch milliseconds, while `layoverDepTime` and every
other epoch time of this document are in seconds (API-084); `headway` is in
milliseconds too. `distanceAlongTrip` and
`headway` are unrounded primitives and can therefore serialize as `NaN`
(API-025 quirk). The names `isScheduledService`, `isAtStop`, `isCanceled` keep
the `is` prefix while `delayed` and `layover` do not. Clients use these names;
copy them.

**[API-175]** (Extended) HoldingTime (root element name `holdingtime` when it
is a document of its own in `12-realtime-feeds-and-commands.md`; here it is the
element `holdingTime`):

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `holdingTime` | attr | dateTime | if set | time until which the vehicle should hold |
| `creationTime` | attr | dateTime | if set | when the holding time was computed |
| `currentTime` | attr | dateTime | if set | Core system time when the vehicle snapshot was built, or the wall clock when a `getholdingtime` reply was built (IPC-286); not the time the holding time was computed |
| `vehicleId` | attr | string | if set | |
| `stopId` | attr | string | if set | |
| `tripId` | attr | string | if set | |
| `routeId` | attr | string | if set | |
| `arrivalPredictionUsed` | attr | bool | always | |
| `arrivalUsed` | attr | bool | always | |
| `arrivalTime` | attr | dateTime | if set | |
| `hasN1` | attr | bool | always | always `false` (never assigned) |
| `hasN2` | attr | bool | always | always `false` (never assigned) |
| `hasD1` | attr | bool | always | |
| `numberPredictionsUsed` | attr | int | always | |

*Source: `ApiHoldingTime.java`. Meaning of the values:
`07-arrivals-departures-headways-holding.md`.*

#### VehicleConfigs

**[API-176]** (Extended) Root element `vehicleConfigs`.

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `vehicleConfig` | elem* | [VehicleConfig] | always | sorted by `id` ascending in plain string order (UTF-16 code units; `10` sorts before `9`) |

VehicleConfig:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `id` | attr | string | always | vehicle ID |
| `type` | attr | int | if set | vehicle type |
| `description` | attr | string | if set | |
| `capacity` | attr | int | if set | passenger capacity |
| `crushCapacity` | attr | int | if set | crush-load capacity |
| `nonPassengerVehicle` | attr | bool | if set | |

```json
{"vehicleConfig":[{"id":"7102","type":3,"description":"New Flyer","capacity":40,
  "crushCapacity":60,"nonPassengerVehicle":false}]}
```
*Source: `ApiVehicleConfigs.java`, `ApiVehicleConfig.java`.*

**Quirk** — The JSON key is the singular `vehicleConfig` (the list uses the
member's element name), unlike `vehicles`, `routes` and `predictions`.

#### Predictions

**[API-177]** (Core) Root element `preds`.

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `agencyId` | attr | string | only inside NearbyPredictionsForAgencies | agency ID |
| `agencyName` | attr | string | only inside NearbyPredictionsForAgencies | agency display name (API-047) |
| `predictions` | elem* | [PredictionRouteStop] | always | one per route/stop, built per API-112 |

PredictionRouteStop:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `routeShortName` | attr | string | if set | |
| `routeName` | attr | string | if set | |
| `routeId` | attr | string | if set | |
| `stopId` | attr | string | if set | |
| `stopName` | attr | string | if set | |
| `stopCode` | attr | int | if set | GTFS `stop_code` as an integer |
| `distanceToStop` | attr | number | if the service's distance is not NaN | metres from the requested location to the end of the stop's stop path (IPC-031), rounded to 1 place; only location-based queries supply it |
| `dest` | elem* | [PredictionDestination] | always, except in the empty placeholder (API-113) | one per destination (headsign) at this route/stop, in service order |

PredictionDestination:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `dir` | attr | string | if set | direction ID |
| `headsign` | attr | string | if set | trip headsign |
| `pred` | elem* | [Prediction] | always | predictions in service order (soonest first); `[]` when there are none for this destination |

*Source: `ApiPredictions.java`, `ApiPredictionRouteStop.java`,
`ApiPredictionDestination.java`.*

**[API-178]** (Core) Prediction:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `time` | attr | int | always | predicted time, epoch seconds (API-084) |
| `sec` | attr | int | always | seconds from now until the predicted time, computed as below |
| `min` | attr | int | always | `sec` ÷ 60, truncated toward zero |
| `scheduleBased` | attr | bool | only when true | prediction comes from the schedule, not a real vehicle |
| `departure` | attr | bool | only when true | the prediction is for a departure (absent for arrivals) |
| `trip` | attr | string | if set | trip ID |
| `blockId` | attr | string | if set | block ID |
| `tripPattern` | attr | string | if set | trip pattern ID |
| `vehicle` | attr | string | if set | vehicle ID |
| `atEndOfTrip` | attr | bool | only when true | the stop is the last stop of the trip |
| `delayed` | attr | bool | only when true | the vehicle is flagged delayed |
| `lateAndSubsequentTripSoMarkAsUncertain` | attr | bool | always | always `true` (see quirk) |
| `notYetDeparted` | attr | bool | only when true | the prediction is affected by a wait stop the vehicle has not left |
| `passengerCount` | attr | string | only when the passenger count is valid | the count as a decimal string |
| `isDeparture` | attr | string | always | the string `true` for a departure, `false` for an arrival |
| `affectedByLayover` | attr | string | always | the string `true` when the prediction is affected by a wait stop, else `false` |

`sec` is computed from the prediction time `p` and the API server's clock
`now`, both in epoch milliseconds: take `p − now`, reduce it to a signed 32-bit
integer (wrapping), and divide by 1000 truncating toward zero.

```json
{"predictions":[
  {"routeShortName":"5A","routeName":"5A - DC-Dulles","routeId":"5A",
   "stopId":"2365","stopName":"Herndon-Monroe Park & Ride","stopCode":2365,
   "dest":[
     {"dir":"0","headsign":"L'Enfant Plaza","pred":[
       {"time":1466437800,"sec":312,"min":5,"trip":"868588900","blockId":"SE-08",
        "tripPattern":"shape_5A_0","vehicle":"7102",
        "lateAndSubsequentTripSoMarkAsUncertain":true,
        "isDeparture":"false","affectedByLayover":"false"},
       {"time":1466439600,"sec":2112,"min":35,"departure":true,"trip":"868589000",
        "blockId":"SE-09","tripPattern":"shape_5A_0","vehicle":"7105",
        "lateAndSubsequentTripSoMarkAsUncertain":true,"notYetDeparted":true,
        "isDeparture":"true","affectedByLayover":"true"}
     ]}
   ]}
]}
```
*Source: `ApiPrediction.java` constructor.*

**Quirk** — Four properties of Prediction that a reimplementation MUST copy
for wire compatibility, because clients read these keys:

- `lateAndSubsequentTripSoMarkAsUncertain` is unconditionally set to `true` by
  the last statement of the constructor, overriding the service's flag. Every
  prediction carries `"lateAndSubsequentTripSoMarkAsUncertain":true`. This is
  almost certainly a bug; a reimplementation SHOULD emit the key only when the
  service's flag is true, after confirming with client owners.
- `isDeparture` duplicates `departure`, and `affectedByLayover` duplicates
  `notYetDeparted`, but as the *strings* `"true"`/`"false"` and always present.
- `passengerCount` is a string.
- `min` truncates toward zero, so a prediction 30 s in the past has `sec` −30
  and `min` 0; `sec` wraps for predictions more than about 24.8 days away.

**[API-179]** (Extended) NearbyPredictionsForAgencies — root element `preds`.

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `agencies` | elem* | [Predictions] | always | one Predictions object per nearby agency, each with `agencyId` and `agencyName` set |

```json
{"agencies":[{"agencyId":"wmata","agencyName":"WMATA","predictions":[ ... ]}]}
```
*Source: `ApiNearbyPredictionsForAgencies.java`.*

#### Routes

**[API-180]** (Extended) Root element `apiRoutes`.

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `agency` | elem | string | if set | name of the first GTFS agency |
| `routes` | elem* | [RouteSummary] | always | API-121 |

RouteSummary:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `id` | attr | string | always | route ID |
| `name` | attr | string | if set | display name of the route |
| `shortName` | attr | string | if set | GTFS `route_short_name`, or `name` when the route has none (IPC-240) |
| `longName` | attr | string | if set | GTFS `route_long_name`, or `name` when the route has none (IPC-240) |
| `type` | attr | string | if set | GTFS `route_type` as a string |

```json
{"agency":"WMATA","routes":[{"id":"5A","name":"5A - DC-Dulles","shortName":"5A",
  "longName":"DC-Dulles","type":"3"}]}
```
*Source: `ApiRoutes.java`, `ApiRoute.java`.*

#### RoutesDetails

**[API-181]** (Extended) Root element `apiRoutesDetails`.

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `agency` | elem | string | if set | name of the first GTFS agency |
| `routes` | elem* | [RouteDetails] | always | in service order |

RouteDetails:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `id` | attr | string | always | |
| `name` | attr | string | if set | |
| `shortName` | attr | string | if set | |
| `longName` | attr | string | if set | |
| `color` | attr | string | if set | GTFS `route_color` |
| `textColor` | attr | string | if set | GTFS `route_text_color` |
| `type` | attr | string | if set | |
| `direction` | elem* | [Direction] | always | one per direction, in service order |
| `shape` | elem* | [Shape] | always | one per trip-pattern shape, in service order |
| `extent` | elem | Extent | always | bounding box of the route |
| `locationOfNextPredictedVehicle` | elem | Location | if set | supplied only when a stop was specified (API-123) |

Direction:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `id` | attr | string | if set | direction ID |
| `title` | attr | string | if set | direction title |
| `stop` | elem* | [Stop] | always | stops in travel order |

Stop:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `id` | attr | string | always | stop ID |
| `lat` | attr | number | always | API-082 then API-081 |
| `lon` | attr | number | always | API-082 then API-081 |
| `name` | attr | string | if set | stop name |
| `code` | attr | int | if set | GTFS `stop_code` |
| `minor` | attr | bool | only when true | `true` when the service marks the stop as *not* a UI stop (to be de-emphasized) |
| `pathLength` | attr | number | always | length in metres of the stop path leading to this stop, not rounded; `0.0` when the service gives none |

Shape:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `tripPattern` | attr | string | if set | trip pattern ID |
| `headsign` | attr | string | if set | |
| `minor` | attr | bool | only when true | `true` when the service marks the shape as *not* a UI shape |
| `length` | attr | number | always | length in metres of the shape's whole trip pattern (IPC-249), not rounded; not recomputed when the shape is cut down to part of the pattern |
| `directionId` | attr | string | if set | |
| `patternType` | attr | string | always | `circular` when the shape has at least one point and the distance (UTIL-011) between its first and last points is < 200 m; otherwise `linear` |
| `loc` | elem* | [Location] | always | the shape's points in order |

```json
{"agency":"WMATA","routes":[
  {"id":"5A","name":"5A - DC-Dulles","shortName":"5A","longName":"DC-Dulles",
   "color":"0066CC","textColor":"FFFFFF","type":"3",
   "direction":[{"id":"0","title":"To L'Enfant Plaza","stop":[
      {"id":"2365","lat":38.96001,"lon":-77.44749,"name":"Herndon-Monroe Park & Ride",
       "code":2365,"pathLength":0.0},
      {"id":"2370","lat":38.9,"lon":-77.03,"name":"L'Enfant Plaza","minor":true,
       "pathLength":41230.4}]}],
   "shape":[{"tripPattern":"shape_5A_0","headsign":"L'Enfant Plaza","length":41230.4,
      "directionId":"0","patternType":"linear",
      "loc":[{"lat":38.96001,"lon":-77.44749},{"lat":38.9,"lon":-77.03}]}],
   "extent":{"minLat":38.85,"minLon":-77.45,"maxLat":38.97,"maxLon":-77.01}}
]}
```
*Source: `ApiRoutesDetails.java`, `ApiRouteDetails.java`,
`ApiDirection.java`, `ApiStop.java`, `ApiShape.java`.*

**Quirk** — In Shape the distance test uses the raw (unshifted, unrounded)
points. In Stop and Shape the key is `minor` with inverted sense relative to
the service's "is UI stop/shape" flag.

**[API-182]** (Extended) Directions — root element `directions`.

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `direction` | elem* | [Direction] | always | as in API-181 |

```json
{"direction":[{"id":"0","title":"To L'Enfant Plaza","stop":[
  {"id":"2365","lat":38.96001,"lon":-77.44749,"name":"Herndon-Monroe Park & Ride",
   "code":2365,"pathLength":0.0}]}]}
```
*Source: `ApiDirections.java`.*

#### Trip, TripPattern, StopPath

**[API-183]** (Extended) Trip — root element `trip`.

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `configRev` | attr | int | always | configuration revision the trip belongs to |
| `id` | attr | string | always | trip ID |
| `shortName` | attr | string | if set | GTFS `trip_short_name` |
| `startTime` | attr | string | always | trip start, `HH:MM:SS` (API-083) |
| `endTime` | attr | string | if set (absent for a trip without an end time, GTFS-158 in `04-gtfs-import.md`) | trip end, `HH:MM:SS` |
| `directionId` | attr | string | if set | |
| `routeId` | attr | string | if set | |
| `routeShortName` | attr | string | if set | |
| `serviceId` | attr | string | if set | |
| `headsign` | attr | string | if set | |
| `blockId` | attr | string | if set | |
| `shapeId` | attr | string | if set | |
| `noSchedule` | attr | bool | only when true | the service flags the trip as having no schedule (frequency-based) |
| `tripPattern` | elem | TripPattern | always | with or without `stopPaths`, depending on the endpoint |
| `schedule` | elem* | [ScheduleArrDepTime] | always | one per stop of the trip, in stop order |

TripPattern:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `configRev` | attr | int | always | |
| `id` | attr | string | always | trip pattern ID |
| `headsign` | attr | string | if set | |
| `directionId` | attr | string | if set | |
| `routeId` | attr | string | if set | |
| `routeShortName` | attr | string | if set | |
| `shapeId` | attr | string | if set | |
| `extent` | elem | Extent | always | |
| `stopPaths` | elem* | [StopPath] | only when the endpoint includes stop paths | in order along the pattern |

StopPath (the path from the previous stop to a stop):

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `configRev` | attr | int | always | |
| `stopPathId` | attr | string | always | |
| `stopId` | attr | string | always | the stop at the end of the path |
| `stopName` | attr | string | if set | |
| `gtfsStopSeq` | attr | int | always | GTFS `stop_sequence` |
| `layoverStop` | attr | bool | only when true | |
| `waitStop` | attr | bool | only when true | |
| `scheduleAdherenceStop` | attr | bool | only when true | |
| `breakTime` | attr | int | only when non-zero | driver break time at the stop in **seconds**: for a layover stop, the stop path's stored break time, or `transitclock.core.defaultBreakTimeSec` (default 0) when none is stored; 0, hence omitted, for every other stop |
| `pathLength` | attr | number | always | metres, rounded to 1 place |
| `locations` | elem* | [Location] | always | the path's points in order |

ScheduleArrDepTime:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `arrivalTime` | attr | string | if the stop has a scheduled arrival | `HH:MM:SS` |
| `departureTime` | attr | string | if the stop has a scheduled departure | `HH:MM:SS` |
| `stopId` | attr | string | always | |
| `stopName` | attr | string | if set | |

```json
{"configRev":3,"id":"868588900","startTime":"11:30:00","endTime":"12:45:00",
 "directionId":"0","routeId":"5A","routeShortName":"5A","serviceId":"WKDY",
 "headsign":"L'Enfant Plaza","blockId":"SE-08","shapeId":"5A_0",
 "tripPattern":{"configRev":3,"id":"shape_5A_0","headsign":"L'Enfant Plaza",
   "directionId":"0","routeId":"5A","routeShortName":"5A","shapeId":"5A_0",
   "extent":{"minLat":38.85,"minLon":-77.45,"maxLat":38.97,"maxLon":-77.01},
   "stopPaths":[{"configRev":3,"stopPathId":"2365_to_2370","stopId":"2370",
      "stopName":"L'Enfant Plaza","gtfsStopSeq":2,"pathLength":41230.4,
      "locations":[{"lat":38.96001,"lon":-77.44749},{"lat":38.9,"lon":-77.03}]}]},
 "schedule":[{"departureTime":"11:30:00","stopId":"2365",
      "stopName":"Herndon-Monroe Park & Ride"},
   {"arrivalTime":"12:45:00","stopId":"2370","stopName":"L'Enfant Plaza"}]}
```
*Source: `ApiTrip.java`, `ApiTripPattern.java`, `ApiStopPath.java`,
`ApiScheduleArrDepTime.java`.*

**[API-184]** (Extended) TripTerse (element `trip` inside BlockTerse and
ActiveBlock):

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `id` | attr | string | always | |
| `shortName` | attr | string | if set | |
| `startTime` | attr | string | always | `HH:MM:SS` |
| `endTime` | attr | string | if set (absent for a trip without an end time) | `HH:MM:SS` |
| `directionId` | attr | string | if set | |
| `headsign` | attr | string | if set | |
| `routeId` | attr | string | if set | |
| `routeShortName` | attr | string | if set | |

*Source: `ApiTripTerse.java`.*

**[API-185]** (Extended) TravelTimes (element `travelTimes` of
TripWithTravelTimes):

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `configRev` | attr | int | always | |
| `travelTimeRev` | attr | int | always | travel-times revision |
| `tripPatternId` | attr | string | if set | |
| `tripCreatedForId` | attr | string | if set | trip the travel times were created for |
| `travelTimesForStopPath` | elem* | [TravelTimesForStopPath] | always | one per stop path, in order |

TravelTimesForStopPath:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `stopPathIndex` | attr | int | always | 0-based index in the trip pattern |
| `stopPathId` | attr | string | if set | |
| `travelTimeSegmentLength` | attr | number | if not NaN | length in metres of each travel-time segment, rounded to 1 place |
| `stopTimeMsec` | attr | int | always | dwell time at the stop, ms |
| `totalTravelTimeMsec` | attr | int | always | travel time over the whole stop path, ms |
| `howSet` | attr | string | if set | `SPEED`, `SCHED`, `SERVC`, `TRIP` or `AVL` |
| `travelTimesForSegment` | elem* | [TravelTimeForSegment] | always | one per travel-time segment |

TravelTimeForSegment:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `segmentIndex` | attr | int | always | 0-based |
| `segmentTimeMsec` | attr | int | always | travel time for the segment, ms |
| `speedInMph` | attr | number | only when `segmentTimeMsec` ≠ 0 | `v / 0.44704`, rounded to 1 place |
| `speedInKph` | attr | number | only when `segmentTimeMsec` ≠ 0 | `v / 0.277778`, rounded to 1 place |
| `speedInMetersPerSec` | attr | number | only when `segmentTimeMsec` ≠ 0 | `v`, rounded to 1 place |

where `v = L × 1000 / segmentTimeMsec` and `L` is the stop path's *unrounded*
travel-time segment length. The two conversion constants are 32-bit floats
(`0.44704f`, `0.277778f`) widened to 64-bit before dividing.
*Source: `ApiTravelTimes.java`, `ApiTravelTimesForStopPath.java`,
`ApiTravelTimeForSegment.java`.*

#### Blocks

**[API-186]** (Extended) Block — root element `block`.

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `configRev` | attr | int | always | |
| `id` | attr | string | always | block ID |
| `serviceId` | attr | string | if set | |
| `startTime` | attr | string | always | block start, `HH:MM:SS` |
| `endTime` | attr | string | always | block end, `HH:MM:SS` |
| `trips` | elem* | [Trip] | always | the block's trips in order; each Trip's `tripPattern` has **no** `stopPaths` |
| `routes` | elem* | [RouteSummary] | always | the routes the block serves, in service order |

BlockTerse is identical except that `trips` is `[TripTerse]`.

Blocks — root element `blocks`:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `block` | elem* | [Block] | always | in service order (one per service ID that has the block) |

BlocksTerse — root element `blocks`, key `block` holding `[BlockTerse]`.

```json
{"block":[{"configRev":3,"id":"SE-08","serviceId":"WKDY","startTime":"05:10:00",
  "endTime":"25:05:00",
  "trips":[{"id":"868588900","startTime":"11:30:00","endTime":"12:45:00",
     "directionId":"0","headsign":"L'Enfant Plaza","routeId":"5A","routeShortName":"5A"}],
  "routes":[{"id":"5A","name":"5A - DC-Dulles","shortName":"5A","longName":"DC-Dulles",
     "type":"3"}]}]}
```
(The example is a BlocksTerse document.)
*Source: `ApiBlock.java`, `ApiBlocks.java`, `ApiBlockTerse.java`,
`ApiBlocksTerse.java`.*

#### Active blocks

**[API-187]** (Extended) ActiveBlock:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `id` | attr | string | always | block ID |
| `serviceId` | attr | string | if set | |
| `startTime` | attr | string | always | `HH:MM:SS` |
| `endTime` | attr | string | always | `HH:MM:SS` |
| `trip` | elem | TripTerse | always in Java; absent for a block without an active trip when the recommendation in the Quirk under API-134 is followed | the block's currently active trip (the trip at the service's active-trip index) |
| `vehicle` | elem* | [VehicleDetails] | always | vehicles assigned to the block, each built as in API-174 with `uiType` omitted; `[]` when none |

ActiveBlocks — root element `blocks`:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `blocks` | elem* | [ActiveBlock] | always | sorted per API-135 |

```json
{"blocks":[{"id":"SE-08","serviceId":"WKDY","startTime":"05:10:00","endTime":"25:05:00",
  "trip":{"id":"868588900","startTime":"11:30:00","endTime":"12:45:00","directionId":"0",
     "headsign":"L'Enfant Plaza","routeId":"5A","routeShortName":"5A"},
  "vehicle":[ { "id":"7102", "...":"VehicleDetails fields" } ]}]}
```
*Source: `ApiActiveBlock.java`, `ApiActiveBlocks.java`.*

**[API-188]** (Extended) ActiveBlocksRoutes — root element `routes`:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `routes` | elem* | [ActiveBlocksRoute] | always | grouped per API-136 |

ActiveBlocksRoute:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `id` | attr | string | if set | route ID of the group's first block's active trip |
| `shortName` | attr | string | if set | route short name |
| `name` | attr | string | if set | route name |
| `block` | elem* | [ActiveBlock] | always | the group's active blocks in service order |

```json
{"routes":[{"id":"5A","shortName":"5A","name":"5A - DC-Dulles",
  "block":[{"id":"SE-08","serviceId":"WKDY","startTime":"05:10:00","endTime":"25:05:00",
     "trip":{"id":"868588900","startTime":"11:30:00","endTime":"12:45:00",
        "routeId":"5A","routeShortName":"5A"},
     "vehicle":[]}]}]}
```
*Source: `ApiActiveBlocksRoutes.java`, `ApiActiveBlocksRoute.java`.*

**[API-189]** (Extended) AdherenceSummary — root element `adherenceSummary`:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `late` | attr | int | always | API-141 |
| `ontime` | attr | int | always | |
| `early` | attr | int | always | |
| `nodata` | attr | int | always | |
| `blocks` | attr | int | always | |

```json
{"late":3,"ontime":41,"early":2,"nodata":5,"blocks":52}
```
*Source: `ApiAdherenceSummary.java`.*

#### TripPatterns

**[API-190]** (Extended) Root element `apiTripPatterns`:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `tripPatterns` | elem* | [TripPattern] | always | in service order, each **with** `stopPaths` |

*Source: `ApiTripPatterns.java`.*

#### Schedules

**[API-191]** (Extended) SchedulesVertStops — root element `schedules`:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `routeId` | attr | string | if set | route ID of the first schedule |
| `routeName` | attr | string | if set | route name of the first schedule |
| `schedule` | elem* | [ScheduleVertStops] | always | one per direction and service ID, in service order |

ScheduleVertStops (stops are rows, trips are columns):

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `serviceId` | attr | string | if set | |
| `serviceName` | attr | string | if set | |
| `directionId` | attr | string | if set | |
| `routeId` | attr | string | if set | |
| `routeName` | attr | string | if set | |
| `trip` | elem* | [ScheduleTrip] | always | the column headers: one per trip, in service order |
| `timesForStop` | elem* | [ScheduleTimesForStop] | always | one per stop, built per API-149 |

ScheduleTrip:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `tripShortName` | attr | string | if set | |
| `tripId` | attr | string | always | |
| `tripHeadsign` | attr | string | if set | |
| `blockId` | attr | string | if set | |

ScheduleTimesForStop:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `stopId` | attr | string | always | |
| `stopName` | attr | string | if set | |
| `time` | elem* | [ScheduleTime] | always | one per trip, in the same order as `trip` |

ScheduleTime:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `timeStr` | attr | string | if the trip serves the stop | `HH:MM` (API-083, short form) |
| `timeSecs` | attr | int | if the trip serves the stop | seconds after midnight |

A trip that does not serve a stop contributes an empty object (`{}`, in XML
`<time/>`) at its position, so every `time` array has one entry per trip.

```json
{"routeId":"5A","routeName":"5A - DC-Dulles","schedule":[
  {"serviceId":"WKDY","serviceName":"WKDY","directionId":"0","routeId":"5A",
   "routeName":"5A - DC-Dulles",
   "trip":[{"tripId":"T1","tripHeadsign":"L'Enfant Plaza","blockId":"SE-08"},
           {"tripId":"T2","tripHeadsign":"L'Enfant Plaza","blockId":"SE-09"}],
   "timesForStop":[
     {"stopId":"2365","stopName":"Herndon-Monroe Park & Ride",
      "time":[{"timeStr":"11:30","timeSecs":41400},{"timeStr":"12:00","timeSecs":43200}]},
     {"stopId":"2368","stopName":"Rosslyn",
      "time":[{"timeStr":"12:20","timeSecs":44400},{}]}]}]}
```
*Source: `ApiSchedulesVertStops.java`, `ApiScheduleVertStops.java`,
`ApiScheduleTrip.java`, `ApiScheduleTimesForStop.java`,
`ApiScheduleTime.java`.*

**[API-192]** (Extended) SchedulesHorizStops — root element `schedules`; same
three top-level fields as API-191 with `schedule` holding
`[ScheduleHorizStops]`.

ScheduleHorizStops (trips are rows, stops are columns):

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `serviceId` | attr | string | if set | |
| `serviceName` | attr | string | if set | |
| `directionId` | attr | string | if set | |
| `routeId` | attr | string | if set | |
| `routeName` | attr | string | if set | |
| `stop` | elem* | [ScheduleStop] | always | the column headers: the stops of the **first** trip, in order |
| `timesForTrip` | elem* | [ScheduleTimesForTrip] | always | one per trip, in service order |

ScheduleStop:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `stopId` | attr | string | always | |
| `stopName` | attr | string | if set | |

ScheduleTimesForTrip:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `tripShortName` | attr | string | if set | |
| `tripId` | attr | string | always | |
| `tripHeadsign` | attr | string | if set | |
| `blockId` | attr | string | if set | |
| `time` | elem* | [ScheduleTime] | always | one per stop of this trip's schedule row, in order |

*Source: `ApiSchedulesHorizStops.java`, `ApiScheduleHorizStops.java`,
`ApiScheduleStop.java`, `ApiScheduleTimesForTrip.java`.*

#### Agencies

**[API-193]** (Extended) Root element `agencies`:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `agency` | elem* | [Agency] | always | |

Agency:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `agencyId` | attr | string | always | the TransitClock agency ID |
| `id` | attr | string | if set | the GTFS `agency_id` |
| `name` | attr | string | if set | GTFS `agency_name` |
| `url` | attr | string | if set | GTFS `agency_url` |
| `timezone` | attr | string | if set | GTFS `agency_timezone` (IANA zone name) |
| `timezoneOffsetMinutes` | attr | int | always | minutes to *add* to local time to get UTC at the moment of the request: `−(zone's UTC offset now, in ms) ÷ 60000`. Eastern Daylight Time gives `240`. Matches JavaScript `Date.getTimezoneOffset()` |
| `lang` | attr | string | if set | GTFS `agency_lang` |
| `phone` | attr | string | if set | GTFS `agency_phone` |
| `fareUrl` | attr | string | if set | GTFS `agency_fare_url` |
| `configRev` | attr | int | always | configuration revision of the agency record |
| `extent` | elem | Extent | always | bounding box of all the agency's stops |

```json
{"agency":[{"agencyId":"wmata","id":"1","name":"WMATA","url":"http://www.wmata.com",
  "timezone":"America/New_York","timezoneOffsetMinutes":240,"lang":"en",
  "phone":"202-637-7000","configRev":3,
  "extent":{"minLat":38.75,"minLon":-77.45,"maxLat":39.12,"maxLon":-76.86}}]}
```
*Source: `ApiAgencies.java`, `ApiAgency.java`.*

#### Calendars

**[API-194]** (Extended) Root element `calendars`:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `calendars` | elem* | [Calendar] | always | in service order |

Calendar:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `serviceId` | attr | string | always | |
| `monday` … `sunday` | attr | bool | always | seven keys in the order `monday`, `tuesday`, `wednesday`, `thursday`, `friday`, `saturday`, `sunday` |
| `startDate` | attr | string | always | first day of service, `MM-dd-yyyy` |
| `endDate` | attr | string | always | last day of service, `MM-dd-yyyy` |

```json
{"calendars":[{"serviceId":"WKDY","monday":true,"tuesday":true,"wednesday":true,
  "thursday":true,"friday":true,"saturday":false,"sunday":false,
  "startDate":"06-01-2016","endDate":"12-31-2016"}]}
```
*Source: `ApiCalendars.java`, `ApiCalendar.java`; date text from
`db/structs/Calendar.java` `getStartDateStr()`, `getEndDateStr()`.*

#### Server status documents

**[API-195]** (Extended) ServerStatus — root element `serverStatus`:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `agencyId` | attr | string | always | agency ID from the URL |
| `serverMonitor` | elem* | [ServerMonitor] | always | one per monitor result, in service order |

ServerMonitor:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `type` | attr | string | if set | monitor type name |
| `value` | element text | string | if set | the monitor's message. In XML it is the text content of `<serverMonitor>`; in JSON it is the key `value` |

```json
{"agencyId":"wmata","serverMonitor":[{"type":"AVL feed","value":"Last AVL report 12 sec ago."}]}
```
```xml
<serverStatus agencyId="wmata"><serverMonitor type="AVL feed">Last AVL report 12 sec ago.</serverMonitor></serverStatus>
```
*Source: `ApiServerStatus.java`, `ApiServerMonitor.java` (`@XmlValue`).
Monitor types and messages: `14-operations-and-tooling.md`.*

**[API-196]** (Legacy) RmiServerStatus — root element `rmiServerStatus`:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `agency` | elem* | [AgencyRmiServerStatus] | always | one per agency the API server has called since it started; order unspecified |

AgencyRmiServerStatus:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `id` | attr | string | always | agency ID |
| `rmiCallsInProcess` | attr | int | always | service calls to that agency currently in flight |
| `rmiTotalCalls` | attr | int | always | service calls attempted to that agency since start |

```json
{"agency":[{"id":"wmata","rmiCallsInProcess":0,"rmiTotalCalls":18234}]}
```
*Source: `ApiRmiServerStatus.java`; counters in
`ipc/rmi/RmiCallInvocationHandler.java`.*

**[API-197]** (Extended) CurrentServerDate — root element `servertime`:

| Key | XML | Type | Present | Value |
|---|---|---|---|---|
| `currentTime` | attr | dateTime | always | the Core's current time (API-026) |

```json
{"currentTime":"2016-06-20T15:50:00.123Z"}
```
(with the API server's default time zone UTC; with `America/New_York` the
same instant is `"2016-06-20T11:50:00.123-04:00"`.)
*Source: `ApiCurrentServerDate.java`.*

### 3.11 Endpoints

Every endpoint below is a `GET` under
`/api/v1/key/{key}/agency/{agency}/command/` (or `/api/v1/key/{key}/command/`
where stated), accepts `format` (API-010), validates the key first (API-040)
unless stated otherwise, and responds per sections 3.2–3.7. "Guarded" means
the step runs inside the guarded block of API-061, so its failure reaches the
client as status 400; where the Java code raises a specific message inside
the block, the client receives the body `HTTP 400 Bad Request` and the
intended message is given in parentheses for use by a reimplementation that
chooses to return it.

Parameter tables give: name, type, whether it may be repeated, default, and
meaning. Types: `string`, `int` (32-bit signed), `number` (64-bit float),
`bool`.

#### vehicles

**[API-100]** (Extended) `GET …/command/vehicles` returns a Vehicles document
(API-173).

| Parameter | Type | Repeated | Default | Meaning |
|---|---|---|---|---|
| `v` | string | yes | none | vehicle IDs to return |
| `r` | string | yes | none | route specifiers; return the vehicles on these routes |
| `s` | string | no | none | stop ID used only to classify vehicles (API-101) |
| `numPreds` | int | no | 2 | number of predictions to consider in API-101 |

Guarded steps:

1. Select the vehicles:
   - if `r` was given and its first value is not blank after trimming, call
     `VehiclesInterface.getForRoute(<all r values>)`;
   - otherwise, if `v` was given and its first value is not blank after
     trimming, call `VehiclesInterface.get(<all v values>)`;
   - otherwise call `VehiclesInterface.get()` (all vehicles).
2. If the service returns nothing (null), fail (`Invalid specifier for
   vehicles`).
3. Classify each vehicle per API-101 and build the document, keeping the
   service's order.

`r` takes precedence over `v`: when both are given, `v` is ignored.
*Source: `TransitimeApi.java` `getVehicles()`.*

**[API-101]** (Extended) Vehicle UI classification, used by `vehicles` and
`vehiclesDetails`. If no `r` value was given at all, or `s` is absent, every
vehicle is "normal" (`uiType` omitted). Otherwise:

1. Call `PredictionsInterface.get(<first r value>, <s>, <numPreds>)`.
2. Build the list *G* of vehicle IDs by walking the returned destinations in
   order and, within each, the predictions in order (duplicates kept).
3. A vehicle whose ID equals the first entry of *G* is "normal"; a vehicle
   whose ID appears elsewhere in *G* is `secondary`; every other vehicle is
   `minor`. If *G* is empty every vehicle is `minor`.

*Source: `TransitimeApi.java` `determineUiModesForVehicles()`,
`determineVehiclesGeneratingPreds()`.*

**Quirk** — Only the first `r` value is used for the prediction lookup even
when several routes were requested. The test in API-101 is "the `r` list is
empty", while the test in API-100 step 1 is "the first `r` is blank", so
`r=&s=X` selects all vehicles but still classifies them using route `""`.

#### vehicleIds

**[API-103]** (Extended) `GET …/command/vehicleIds` takes no parameters,
calls `ConfigInterface.getVehicleIds()` (guarded) and returns an Ids document
(API-171) sorted per API-087.
*Source: `TransitimeApi.java` `getVehicleIds()`.*

#### vehicleLocation

**[API-104]** (Extended) `GET …/command/vehicleLocation` returns the matched
location of one vehicle as text.

| Parameter | Type | Repeated | Default | Meaning |
|---|---|---|---|---|
| `v` | string | no | none | vehicle ID |

It calls `VehiclesInterface.get(<v>)` (guarded); if no vehicle is returned it
fails (`Invalid specifier for vehicle`). The body is the text
`[<lat>, <lon>]`, where `<lat>` and `<lon>` are the vehicle's *predicted*
position — the location on the route the Core matched it to, or `0.0` for
both when the vehicle is not matched — each written with exactly five
fractional digits and a `.` decimal separator (`[38.96001, -77.44749]`,
`[0.00000, 0.00000]`). The China offset is not applied. The same text is sent
whatever the format; `Content-Type` is the media type chosen by API-010
(`application/json` by default, `text/plain` for `format=human`).
*Source: `TransitimeApi.java` `getVehicleLocation()`;
`db/structs/Location.java` `toString()`.*

**Security note** — a reimplementation MUST apply the standard request
validation (API-040), including the key check, to this endpoint as to every
other.

**Quirk** — The body happens to be a valid JSON array of two numbers, but with
`format=xml` it is the same bracketed text labelled `application/xml`.

#### vehiclesDetails

**[API-105]** (Extended) `GET …/command/vehiclesDetails` returns a
VehiclesDetails document (API-174).

| Parameter | Type | Repeated | Default | Meaning |
|---|---|---|---|---|
| `v` | string | yes | none | as `vehicles` |
| `r` | string | yes | none | as `vehicles` |
| `s` | string | no | none | as `vehicles` |
| `numPreds` | int | no | 3 | as `vehicles` (note the different default) |
| `onlyAssigned` | bool | no | `false` | return only vehicles that have a trip |

Vehicles are selected exactly as in API-100 steps 1–2 and classified per
API-101.
*Source: `TransitimeApi.java` `getVehiclesDetails()`.*

**[API-106]** (Extended) When `onlyAssigned` is true, a vehicle MUST be
included only if its trip ID is set; otherwise all selected vehicles are
included.
*Source: `ApiVehiclesDetails.java` constructor.*

**[API-107]** (Extended) Building the document needs the web-agency record of
`{agency}` (API-047) to find the agency time zone (API-085). If the agency ID
has no `WebAgencies` row the request MUST fail with status 400, even when
there are no vehicles. The Java body is the runtime's null-reference text
(`Cannot invoke "org.transitclock.db.webstructs.WebAgency.getAgency()" because
"webAgency" is null`); it is not normative. This is reachable: an agency
without a row can still have a service interface (API-046).
*Source: `ApiVehiclesDetails.java` constructor; confirmed against the built
classes.*

**Quirk** — For this endpoint only, a failure while choosing the media type
(bad `format`, bad `Accept`) is swallowed and the method returns nothing,
which the runtime turns into **status 204 with no body** instead of 400. A
reimplementation SHOULD return 400.
*Source: `TransitimeApi.java` `getVehiclesDetails()` inner `try`/`catch`;
confirmed against the built classes.*

#### vehicleConfigs

**[API-108]** (Extended) `GET …/command/vehicleConfigs` takes no parameters,
calls `VehiclesInterface.getVehicleConfigs()` (guarded) and returns a
VehicleConfigs document (API-176), sorted by vehicle ID in plain string order.
*Source: `TransitimeApi.java` `getVehicleConfigs()`;
`ApiVehicleConfigs.java`.*

#### predictions

**[API-110]** (Core) `GET …/command/predictions` returns a Predictions
document (API-177).

| Parameter | Type | Repeated | Default | Meaning |
|---|---|---|---|---|
| `rs` | string | yes | none | route/stop pair, API-111 |
| `s` | string | yes | none | stop specifier; predictions for every route serving the stop |
| `numPreds` | int | no | 3 | maximum predictions per route/stop/destination |

Guarded steps: build the list of (route specifier, stop specifier) pairs —
first one pair per `rs` value in request order (API-111), then one pair
(none, `<s>`) per `s` value in request order — call
`PredictionsInterface.get(<pairs>, <numPreds>)`, and build the document per
API-112.
*Source: `TransitimeApi.java` `getPredictions(…, List<String> routeStopStrs,
…)`.*

**[API-111]** (Core) An `rs` value MUST be split at every `|` character,
discarding trailing empty pieces:

| `rs` value | Pieces | Route specifier | Stop specifier |
|---|---|---|---|
| `43\|2029` | `43`, `2029` | `43` | `2029` |
| `2029` | `2029` | none | `2029` |
| `43\|2029\|x` | `43`, `2029`, `x` | `43` | `2029` (extra pieces ignored) |
| `\|2029` | *(empty)*, `2029` | empty string | `2029` |
| `43\|` | `43` | none | `43` |
| *(empty)* | *(empty)* | none | empty string |
| `\|` | none | — | request fails, status 400, body `Index 0 out of bounds for length 0` |

With one piece, the piece is the stop specifier and there is no route (meaning
"all routes at this stop"). With two or more, the first is the route specifier
and the second the stop specifier. The value is split after URL decoding, so
`%7C` and a literal `|` are equivalent once the value reaches the endpoint.

> **Quirk.** In the packaged Java system a literal `|` does not reach the
> endpoint: the servlet container rejects a request line that contains one
> with its own status 400 page before any application code runs (observed
> with Tomcat 10.1; the shipped image uses Tomcat 11, which was not run;
> nothing in the repository relaxes it). Clients therefore
> send `%7C`. A reimplementation MAY accept a literal `|`.

*Source: `TransitimeApi.java` `getPredictions()`
(`routeStopStr.split("\\|")`).*

**[API-112]** (Core) The service returns a flat list of entries, each holding
the predictions for one route + stop + destination. The document MUST be
built by grouping **consecutive** entries whose `routeId` followed by `stopId`
(the two strings concatenated) are equal: each group becomes one
PredictionRouteStop whose scalar fields come from the group's first entry and
whose `dest` array has one PredictionDestination per entry of the group, in
order. Groups appear in service order. Entries for the same route/stop that
are not adjacent form separate groups.
*Source: `ApiPredictions.java` constructor.*

**[API-113]** (Core) When the service returns no entries at all, the
`predictions` array MUST contain exactly one empty object:
`{"predictions":[{}]}` (XML: `<preds><predictions/></preds>`). It is never an
empty array.
*Source: `ApiPredictions.java` constructor (the final, unconditional
"add the last set"); `ApiPredictionRouteStop.java` constructor returning early
on a null list.*

**Quirk** — API-113 is an accident of the grouping loop, but clients have
been written against it (they find `predictions[0]` with no `dest`). A
reimplementation MUST copy it unless every client is known to handle an empty
array. The grouping key in API-112 has no separator, so route `1` stop `23`
and route `12` stop `3` would merge if adjacent; copy the adjacency rule but a
reimplementation MAY compare the two fields separately.

#### predictionsByLoc (one agency)

**[API-116]** (Extended) `GET …/command/predictionsByLoc` returns a
Predictions document (API-177) for stops near a location.

| Parameter | Type | Repeated | Default | Meaning |
|---|---|---|---|---|
| `lat` | number | no | none | latitude, decimal degrees; required |
| `lon` | number | no | none | longitude, decimal degrees; required |
| `maxDistance` | number | no | 1500.0 | maximum distance in metres from the location to a stop |
| `numPreds` | int | no | 3 | maximum predictions per route/stop/destination |

After key validation and before the guarded block: if `maxDistance` > 2000.0
the response is status 400 with the body
`Maximum maxDistance parameter is 2000.0m but <maxDistance>m was specified in the request.`
(`<maxDistance>` written as in API-025, for example `5000.0`). Guarded steps:
call `PredictionsInterface.get(<location(lat, lon)>, <maxDistance>,
<numPreds>)` and build the document per API-112/API-113; each
PredictionRouteStop then carries `distanceToStop`. A missing or empty `lat`
or `lon` (`lat=`) fails inside the guarded block (status 400; the Java body
is the null-reference text of API-061).
*Source: `TransitimeApi.java` `getPredictions(…, Double lat, Double lon, …)`;
`api/predsByLoc/PredsByLoc.java` `MAX_MAX_DISTANCE`.*

**Quirk** — The package Javadoc says the default `maxDistance` is 1200 m; the
code's default is 1500.0.

#### routes

**[API-120]** (Extended) `GET …/command/routes` returns a Routes document
(API-180).

| Parameter | Type | Repeated | Default | Meaning |
|---|---|---|---|---|
| `r` | string | yes | none | route specifiers; if given, only these routes |
| `keepDuplicates` | bool | no | absent (= false) | see API-121 |

Guarded steps: call `ConfigInterface.getAgencies()` and take the name of the
first agency for the `agency` field. Then, if no `r` was given, call
`ConfigInterface.getRoutes()` and apply API-121; otherwise call
`ConfigInterface.getRoutes(<all r values>)` and output each returned route as
a RouteSummary in service order, with no duplicate handling.
*Source: `TransitimeApi.java` `getRoutes()`.*

**[API-121]** (Extended) Duplicate handling when all routes are listed. Let
`R[0..n-1]` be the routes in service order. The output list is built so:

```
out = []
i = 0
while i < n-1:
    if R[i].shortName == R[i+1].shortName:          # adjacent duplicates
        if keepDuplicates:
            out += copy of R[i]   with name = R[i].name   + " (ID=" + R[i].id   + ")"
            out += copy of R[i+1] with name = R[i+1].name + " (ID=" + R[i+1].id + ")"
            i += 1                                   # skip the partner
        # else: R[i] is dropped
    else:
        out += R[i]
    i += 1
out += R[n-1]                                        # always, unmodified
```
*Source: `TransitimeApi.java` `getRoutes()`.*

**Quirk** — Effects of API-121 that are probably unintended: without
`keepDuplicates`, of two adjacent routes with the same short name the *first*
is dropped and the second kept; with `keepDuplicates=true`, when the duplicate
pair is the last two routes the final route appears twice (once renamed, once
not); only adjacent routes are compared; a route whose short name is null
makes the request fail with status 400, unless it is the last route, which is
output without names (observed; such a route has neither a short nor a long name,
and the import normally fails on it: GTFS-098 in `04-gtfs-import.md`). With zero routes the request fails
with status 400 and the body `Index -1 out of bounds for length 0`; with no
agency record it fails with `Index 0 out of bounds for length 0`. A
reimplementation SHOULD reproduce the outputs for the non-degenerate cases
(the web UI's route selector relies on `routes` listing each short name once)
and MAY fix the double listing.

#### routesDetails

**[API-123]** (Extended) `GET …/command/routesDetails` returns a RoutesDetails
document (API-181) with stops and shapes suitable for drawing routes on a map.

| Parameter | Type | Repeated | Default | Meaning |
|---|---|---|---|---|
| `r` | string | yes | none | route specifiers |
| `d` | string | no | none | direction ID: mark only this direction's shapes as UI shapes |
| `s` | string | no | none | stop ID: mark only this stop and the ones after it as UI stops, and report the next predicted vehicle's location |
| `tripPattern` | string | no | none | trip pattern ID: mark only this pattern as UI |

Guarded steps: call `ConfigInterface.getAgencies()` for the agency name; then

- if exactly one `r` value was given, call `ConfigInterface.getRoute(<r>,
  <d>, <s>, <tripPattern>)`; if it returns nothing, fail (`Route for
  route=<r> does not exist.`); the document has that one route;
- otherwise (no `r`, or two or more) call `ConfigInterface.getRoutes(<all r
  values>)`; `d`, `s` and `tripPattern` are ignored; the document has the
  returned routes in service order (all routes when no `r` was given).

*Source: `TransitimeApi.java` `getRouteDetails()`.*

#### stops

**[API-126]** (Extended) `GET …/command/stops` returns a Directions document
(API-182): the stops of one route grouped by direction.

| Parameter | Type | Repeated | Default | Meaning |
|---|---|---|---|---|
| `r` | string | no | none | route specifier |

Guarded steps: call `ConfigInterface.getStops(<r>)`; if it returns nothing,
fail (`route=<r> does not exist.`).
*Source: `TransitimeApi.java` `getStops()`.*

#### block

**[API-128]** (Extended) `GET …/command/block` returns a Block document
(API-186) for one block on one service ID.

| Parameter | Type | Repeated | Default | Meaning |
|---|---|---|---|---|
| `blockId` | string | no | none | block ID |
| `serviceId` | string | no | none | service ID; required |

After key validation and before the guarded block: if `serviceId` is absent
the response is status 400 with the body `Must specify serviceId`. Guarded
steps: call `ConfigInterface.getBlock(<blockId>, <serviceId>)`; if it returns
nothing, fail (`The blockId=<blockId> for serviceId=<serviceId> does not
exist.`). Trips are output without stop paths.
*Source: `TransitimeApi.java` `getBlock()`; `ApiBlock.java`.*

#### blocksTerse, blocks

**[API-130]** (Extended) `GET …/command/blocksTerse` returns a BlocksTerse
document (API-186).

| Parameter | Type | Repeated | Default | Meaning |
|---|---|---|---|---|
| `blockId` | string | no | none | block ID |

Guarded steps: call `ConfigInterface.getBlocks(<blockId>)`, which returns the
block for every service ID that has it; if the result is empty, fail (`The
blockId=<blockId> does not exist.`).
*Source: `TransitimeApi.java` `getBlocksTerse()`.*

**[API-131]** (Extended) `GET …/command/blocks` is identical to API-130 except
that it returns a Blocks document (full Trip objects, without stop paths).
*Source: `TransitimeApi.java` `getBlocks()`.*

#### blockIds

**[API-132]** (Extended) `GET …/command/blockIds` returns an Ids document.

| Parameter | Type | Repeated | Default | Meaning |
|---|---|---|---|---|
| `serviceId` | string | no | none | if given, only blocks of this service ID |

Guarded step: `ConfigInterface.getBlockIds(<serviceId or none>)`; the result
is sorted per API-087.
*Source: `TransitimeApi.java` `getBlockIds()`.*

#### activeBlocks

**[API-134]** (Extended) `GET …/command/activeBlocks` returns an ActiveBlocks
document (API-187).

| Parameter | Type | Repeated | Default | Meaning |
|---|---|---|---|---|
| `r` | string | yes | none | route specifiers; if given, only blocks active on these routes |
| `t` | int | no | 0 | allowable-before time in seconds: a block counts as active from this long before its start time until its end time (both ends exclusive, IPC-071) |

Guarded step: `VehiclesInterface.getActiveBlocks(<all r values>, <t>)`.

**Quirk** — When any returned block has active trip index −1 (IPC-072; usual
during playback), all five active-block endpoints (API-134 to API-139) answer
400 for the whole request, with a body such as `Index -1 out of bounds for
length 1`. A reimplementation SHOULD compute the index from the system time and
MUST NOT fail the whole request. For a block that still has no active trip:
`activeBlocks` SHOULD return it without its `trip` element, before all other
blocks, such blocks being ordered by block `id`; the four by-route documents
(API-136 to API-139) SHOULD omit it, because their groups are defined by the
active trip's route.
*Source: `TransitimeApi.java` `getActiveBlocks()`.*

**[API-135]** (Extended) The `blocks` array of an ActiveBlocks document MUST
be sorted by the active trip's `routeId` ascending, then by block `id`
ascending, both in plain string order (UTF-16 code units).
*Source: `ApiActiveBlocks.java` `comparator`.*

#### activeBlocksByRoute and variants

**[API-136]** (Extended) `GET …/command/activeBlocksByRoute` takes the same
parameters and makes the same service call as API-134 but returns an
ActiveBlocksRoutes document (API-188), built by walking the active blocks **in
service order** and starting a new ActiveBlocksRoute whenever there is no
current group or the active trip's route *name* differs from the current
group's `name`. The API server does not sort; blocks of one route that are not
adjacent in the service's result produce two groups.
*Source: `TransitimeApi.java` `getActiveBlocksByRoute()`;
`ApiActiveBlocksRoutes.java` constructor.*

**[API-137]** (Extended) `GET …/command/activeBlocksByRouteWithoutVehicles`
is API-136 with the service operation
`VehiclesInterface.getActiveBlocksWithoutVehicles(<all r values>, <t>)`; the
`vehicle` arrays contain whatever the service attached (normally nothing).
*Source: `TransitimeApi.java` `getActiveBlocksByRouteWithoutVehicles()`.*

**[API-138]** (Extended) `GET …/command/activeBlockByRouteWithVehicles` is
API-136 with a **single** `r` parameter (string, not repeated) holding a route
ID, and the service operation
`VehiclesInterface.getActiveBlocksAndVehiclesByRouteId(<r>, <t>)`.
*Source: `TransitimeApi.java` `getActiveBlockByRouteWithVehicles()`.*

**[API-139]** (Extended) `GET …/command/activeBlockByRouteNameWithVehicles`
is API-136 with a single `r` parameter holding a route **name**, and the
service operation
`VehiclesInterface.getActiveBlocksAndVehiclesByRouteName(<r>, <t>)`.
*Source: `TransitimeApi.java` `getActiveBlockByRouteNameWithVehicles()`.*

All five active-block endpoints need the web-agency record and the agency's
time zone whenever at least one active block is returned (API-085).

#### vehicleAdherenceSummary

**[API-140]** (Extended) `GET …/command/vehicleAdherenceSummary` returns an
AdherenceSummary document (API-189).

| Parameter | Type | Repeated | Default | Meaning |
|---|---|---|---|---|
| `allowableEarlySec` | int | no | 0 | a vehicle more than this many seconds early counts as early |
| `allowableLateSec` | int | no | 0 | a vehicle more than this many seconds late counts as late |
| `t` | int | no | 0 | allowable-before time for counting active blocks (as API-134) |

*Source: `TransitimeApi.java` `getVehicleAdherenceSummary()`.*

**[API-141]** (Extended) Guarded steps: call
`VehiclesInterface.getVehiclesForBlocks()` and classify each returned vehicle
by its real-time schedule adherence `a` in milliseconds (positive = early), in
this order:

1. no adherence → `nodata`;
2. `a > allowableEarlySec × 1000` → `early`;
3. `−a > allowableLateSec × 1000` → `late`;
4. otherwise → `ontime`.

Then `blocks` = `VehiclesInterface.getNumActiveBlocks(<no route filter>,
<t>)`. The comparisons are strict and done in 64-bit arithmetic.
*Source: `TransitimeApi.java` `getVehicleAdherenceSummary()`;
`core/TemporalDifference.java` `isEarlierThan()`, `isLaterThan()`.*

#### trip, tripWithTravelTimes

**[API-142]** (Extended) `GET …/command/trip` returns a Trip document
(API-183) whose `tripPattern` includes `stopPaths`.

| Parameter | Type | Repeated | Default | Meaning |
|---|---|---|---|---|
| `tripId` | string | no | none | trip ID (the service also accepts a trip short name) |

Guarded steps: `ConfigInterface.getTrip(<tripId>)`; if it returns nothing,
fail (`TripId=<tripId> does not exist.`).
*Source: `TransitimeApi.java` `getTrip()`.*

**[API-143]** (Extended) `GET …/command/tripWithTravelTimes` is API-142 with
one more field after `schedule`: `travelTimes` (element; TravelTimes,
API-185), built from the trip's travel times.
*Source: `TransitimeApi.java` `getTripWithTravelTimes()`;
`ApiTripWithTravelTimes.java`.*

**[API-144]** (Extended) Because TripWithTravelTimes is a subclass of Trip,
the serializer adds a type indicator: the JSON document's **first key** is
`"type":"apiTripWithTravelTimes"`, and the XML root element is
`<trip xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:type="apiTripWithTravelTimes" …>`.
A reimplementation MUST emit the `type` key in JSON (clients that iterate the
keys see it) and SHOULD emit the `xsi:type` attribute in XML. The plain `trip`
document has no such key.
*Source: `ApiTripWithTravelTimes.java` (`extends ApiTrip`, both
`@XmlRootElement(name = "trip")`); confirmed by serialization.*

#### tripIds

**[API-145]** (Extended) `GET …/command/tripIds` takes no parameters, calls
`ConfigInterface.getTripIds()` (guarded) and returns an Ids document sorted
per API-087.
*Source: `TransitimeApi.java` `getTripIds()`.*

#### tripPatterns

**[API-146]** (Extended) `GET …/command/tripPatterns` returns a TripPatterns
document (API-190).

| Parameter | Type | Repeated | Default | Meaning |
|---|---|---|---|---|
| `r` | string | no | none | route specifier |

Guarded steps: `ConfigInterface.getTripPatterns(<r>)`; if it returns nothing,
fail (`route=<r> does not exist.`). Stop paths are included.
*Source: `TransitimeApi.java` `getTripPatterns()`.*

#### scheduleVertStops

**[API-148]** (Extended) `GET …/command/scheduleVertStops` returns a
SchedulesVertStops document (API-191): the route's timetable with one row per
stop.

| Parameter | Type | Repeated | Default | Meaning |
|---|---|---|---|---|
| `r` | string | no | none | route specifier |

Guarded steps: `ConfigInterface.getSchedules(<r>)`, which returns one schedule
per direction and service ID, each a list of trips that all carry the same
number of stop entries (an entry has a null time where the trip does not serve
the stop); if it returns nothing, fail (`route=<r> does not exist.`). The
document's `routeId` and `routeName` come from the first schedule. An empty
schedule list, or a schedule with no trips, fails with status 400.
*Source: `TransitimeApi.java` `getScheduleVertStops()`;
`ApiSchedulesVertStops.java`.*

**[API-149]** (Extended) Each ScheduleVertStops MUST be built so: `trip` lists
the schedule's trips in order. `timesForStop` has one entry per stop entry of
the **first** trip, in order, taking `stopId` and `stopName` from the first
trip; its `time` array holds, for each trip in order, the time at the same
index in that trip's stop entries. (The matrix is the transpose of the
service's trip-by-stop table.)
*Source: `ApiScheduleVertStops.java` constructor.*

#### scheduleHorizStops

**[API-150]** (Extended) `GET …/command/scheduleHorizStops` takes the same
parameter, makes the same service call and has the same failure cases as
API-148, and returns a SchedulesHorizStops document (API-192): one row per
trip.
*Source: `TransitimeApi.java` `getScheduleHorizStops()`.*

**[API-151]** (Extended) Each ScheduleHorizStops MUST be built so: `stop`
lists the stop entries of the first trip (ID and name) in order;
`timesForTrip` has one entry per trip in order, whose `time` array holds that
trip's stop-entry times in order.
*Source: `ApiScheduleHorizStops.java` constructor;
`ApiScheduleTimesForTrip.java`.*

#### agencyGroup

**[API-152]** (Extended) `GET …/command/agencyGroup` takes no parameters,
calls `ConfigInterface.getAgencies()` (guarded) and returns an Agencies
document (API-193) with one Agency per GTFS agency of this TransitClock
agency, in service order, each with `agencyId` set to `{agency}`.
*Source: `TransitimeApi.java` `getAgencyGroup()`.*

#### currentCalendars, allCalendars

**[API-154]** (Extended) `GET …/command/currentCalendars` takes no
parameters, calls `ConfigInterface.getCurrentCalendars()` (guarded) and
returns a Calendars document (API-194) with the calendars in effect now.
*Source: `TransitimeApi.java` `getCurrentCalendars()`.*

**[API-155]** (Extended) `GET …/command/allCalendars` is the same with
`ConfigInterface.getAllCalendars()`.
*Source: `TransitimeApi.java` `getAllCalendars()`.*

#### serviceIds, currentServiceIds

**[API-156]** (Extended) `GET …/command/serviceIds` takes no parameters,
calls `ConfigInterface.getServiceIds()` (guarded) and returns an Ids document
sorted per API-087.
*Source: `TransitimeApi.java` `getServiceIds()`.*

**[API-157]** (Extended) `GET …/command/currentServiceIds` is the same with
`ConfigInterface.getCurrentServiceIds()` (service IDs active now).
*Source: `TransitimeApi.java` `getCurrentServiceIds()`.*

#### serverStatus

**[API-158]** (Extended) `GET …/command/serverStatus` takes no parameters,
calls `ServerStatusInterface.get()` (guarded) and returns a ServerStatus
document (API-195) listing each monitor result.
*Source: `TransitimeApi.java` `getServerStatus()`.*

#### rmiStatus

**[API-159]** (Legacy) `GET …/command/rmiStatus` takes no parameters, makes
**no** service call and returns an RmiServerStatus document (API-196)
reporting, for each agency this API server process has called, the number of
service calls in flight and the total attempted since the process started.
`{agency}` is not used. Nothing is guarded: format and `Accept` errors return
their specific 400 messages (API-010).
*Source: `TransitimeApi.java` `getRmiStatus()`.*

#### currentServerTime

**[API-160]** (Extended) `GET …/command/currentServerTime` takes no
parameters, calls `ServerStatusInterface.getCurrentServerTime()` and returns a
CurrentServerDate document (API-197). Nothing is guarded:

- no service interface for the agency → status 400, body
  `Agency ID <agency> is not valid`;
- the service call fails → status 500 (framework-generated, API-065);
- format/`Accept` errors → status 400 with the specific messages of API-010.

*Source: `TransitimeApi.java` `getCurrentServerTime()`.*

**Quirk** — The time is the Core's clock (which follows the AVL data during
playback) but is rendered in the API server's time zone (API-026), not the
agency's. A Core outage gives 500 here and 400 everywhere else.

#### agencies (all agencies)

**[API-162]** (Extended) `GET /api/v1/key/{key}/command/agencies` takes no
parameters and returns an Agencies document (API-193) covering every agency
registered with the API server. For each web agency in display-name order
(API-047): obtain its `ConfigInterface`; if none can be obtained, skip the
agency silently; otherwise call `getAgencies()` and add one Agency per GTFS
agency, with `agencyId` set to the web agency's ID. With no web agencies the
document is `{"agency":[]}`.

Only transport failures of the service call are guarded. A transport failure
for any one agency fails the whole request with status 400 and the exception
message. A bad `format` or `Accept` gives status 400 with the **specific**
message of API-010 (it is not caught, so it is neither masked nor turned into
a 500). Any other failure — for example the web database is unreachable — is
not caught and gives status 500 (API-064).
*Source: `TransitimeNonAgencyApi.java` `getAgencies()` (`catch
(RemoteException e)` only); confirmed against the built classes:
`agencies?format=foo` → 400 with the API-010 format message.*

#### predictionsByLoc (all agencies)

**[API-164]** (Extended) `GET /api/v1/key/{key}/command/predictionsByLoc`
takes the same four parameters, defaults and `maxDistance` check as API-116
and returns a NearbyPredictionsForAgencies document (API-179). Guarded steps:
determine the nearby agencies (API-165); for each, call
`PredictionsInterface.get(<location>, <maxDistance>, <numPreds>)`, build a
Predictions object per API-112/API-113, set its `agencyId` and `agencyName`
(the web agency's display name), and append it. An agency with no nearby
predictions therefore still appears, with `"predictions":[{}]`. With no nearby
agency the document is `{"agencies":[]}`. The order of agencies is
unspecified.
*Source: `TransitimeNonAgencyApi.java` `getPredictions()`.*

**[API-165]** (Extended) An agency is *nearby* a location (lat, lon) for a
distance *d* metres when the test below passes for the extent of its first
GTFS agency (minLat, maxLat, minLon, maxLon). Agencies whose agency record
cannot be obtained are not considered.

```
M    = 110996.45                                  # metres per degree
dLat = d / M
if minLat > lat + dLat or maxLat < lat - dLat: not nearby
dLon = d / (M * cos(radians((minLat + maxLat) / 2)))
if minLon > lon + dLon or maxLon < lon - dLon: not nearby
otherwise: nearby
```
*Source: `api/predsByLoc/PredsByLoc.java` `getNearbyAgencies()`,
`getAgencyExtents()`; `db/structs/Extent.java` `isWithinDistance()`.*

**Quirk** — `PredsByLoc` declares a 4-hour validity for its extent cache but
never records the refresh time, so the extents are re-collected on every
request (cheap, because each web agency caches its agency record). Extents of
agencies removed from `WebAgencies` are never dropped from the map until the
process restarts; once the web-agency copy has been reloaded without such an
agency, an all-agency request for a location within range of its old extent
fails as a whole with status 400. A reimplementation SHOULD drop the extent
of an agency that is no longer in the table.

### 3.12 OpenAPI description

**[API-200]** (Extended) No OpenAPI file is checked in. The Java system
generates one at run time from annotations and serves it, with status 200 and
the headers of API-014 and API-015, at:

- `/api/doc/openapi.json` — `Content-Type: application/json`, pretty-printed;
- `/api/doc/openapi.yaml` — `Content-Type: application/yaml`;
- `/api/doc/openapi` — content-negotiated; JSON when the request has no
  `Accept` header.

The document is not served under `/api/v1` (`/api/v1/openapi.json` is 404).
The static page `/api/doc.html` is a Swagger UI that loads
`doc/openapi.json`, and `/api/index.jsp` links to it. A reimplementation
SHOULD serve an equivalent OpenAPI 3 document at `/api/doc/openapi.json` and
MAY check it in as a file.
*Source: `web.xml` (servlet `jersey`, `io.swagger.v3.jaxrs2.integration.resources`,
`openApi.configuration.prettyPrint`); `webapp/doc.html`; `webapp/index.jsp`;
observed by running the packaged web application in an embedded Tomcat: the
generated JSON is pretty-printed (two-space indentation), declares `openapi`
`3.0.1`, and covers the 55 command paths (56 operations, because `pushAvl` has both
`get` and `post`) of this section and of `12-realtime-feeds-and-commands.md`.*

**[API-201]** (Extended) The document's top-level metadata MUST be:

- `info.title`: `TrasnsitClockAPI` (sic — the misspelling is in the code; a
  reimplementation MAY correct it to `TransitClockAPI`);
- `info.version`: `1.0`;
- `info.description`: `TheTransitClock is an open source transit information
  system. It’s core function is to provide and analyze arrival predictions for
  transit systems.<br>Here you will find the detailed description of The
  Transit Clock API.<br>For more information visit <a
  href="https://thetransitclock.github.io/">thetransitclock.github.io.</a><br>
  The original documentation can be found in <a
  href="https://github.com/Transitime/core/wiki/API">Api doc</a>.`;
- `servers`: one entry with `url` `/api/v1`.

*Source: `TransitimeApi.java` `@OpenAPIDefinition`.*

**[API-202]** (Extended) Operations SHOULD carry these tags, taken from the
`@Operation` annotations:

| Tag | Commands |
|---|---|
| `vehicle` | `vehicles`, `vehicleIds`, `vehicleLocation`, `vehiclesDetails`, `vehicleConfigs`, `activeBlockByRouteWithVehicles`, `activeBlockByRouteNameWithVehicles` |
| `prediction` | `vehicles`, `predictions`, `predictionsByLoc` (both), `activeBlocks`, `activeBlocksByRoute`, `activeBlocksByRouteWithoutVehicles`, `activeBlockByRouteWithVehicles`, `activeBlockByRouteNameWithVehicles`, `vehicleAdherenceSummary` |
| `base data` | `routes`, `routesDetails`, `stops`, `block`, `blocksTerse`, `blocks`, `blockIds`, `trip`, `tripWithTravelTimes`, `tripIds`, `tripPatterns`, `scheduleVertStops`, `scheduleHorizStops`, `agencyGroup`, `currentCalendars`, `allCalendars`, `serviceIds`, `currentServiceIds`, `agencies` |
| `route` | `routes`, `routesDetails`, the four `…ByRoute…` active-block commands |
| `stop` | `stops` |
| `trip` | `block`, `blocksTerse`, `blocks`, `blockIds`, all five active-block commands, `trip`, `tripWithTravelTimes`, `tripIds`, `tripPatterns` |
| `block` | `block`, `blocksTerse`, `blocks`, `blockIds`, all five active-block commands |
| `schedule` | `scheduleVertStops`, `scheduleHorizStops` |
| `agency` | `agencyGroup`, `agencies` |
| `calendar` | `currentCalendars`, `allCalendars` |
| `serviceId` | `currentCalendars`, `allCalendars`, `serviceIds`, `currentServiceIds` |
| `server status` | `serverStatus`, `rmiStatus`, `currentServerTime` |

The path parameters are described as `key` — "Application key to access this
api." and `agency` — "Specify the agency the request is intended to."
*Source: `TransitimeApi.java`, `TransitimeNonAgencyApi.java` `@Operation`;
`StandardParameters.java` `@Parameter`.*

## 4. Configuration

| Parameter | Type | Default | Unit | Effect in this section |
|---|---|---|---|---|
| `transitclock.api.apiKeyLastUpdateLimitSec` | int | 3 | seconds | minimum interval between reloads of the API-key cache triggered by an unknown key (API-041) |
| `transitclock.db.dbName` | string | none | — | name of the web database holding `ApiKeys` and `WebAgencies`, used by the API server, `CreateAPIKey` and `CreateWebAgency`. Conventionally `web`. When unset, `CreateWebAgency` falls back to `web` (API-048) and the others build a connection URL with the name `null`, which fails; when the Hibernate configuration defines `hibernate.connection.url`, that URL is used and this name is ignored |
| `transitclock.usage.maxRequests` | int | 2000 | requests | declared, **not used** (API-055) |
| `transitclock.usage.maxRequestsTimeMsec` | int | 1000 | milliseconds | declared, **not used** (API-055) |
| `transitclock.configFiles` | string | none | — | JVM system property substituted into the `web.xml` context parameter `transitime_config_file_location`; the one configuration file named (RUN-010) is loaded when the web application starts (`web/ReadConfigListener.java`). If the context parameter is missing, a message is printed to standard error and start-up continues |
| `transitclock.rmi.timeoutSec` | int | 4 | seconds | connect/read time-out of a service call; a call is tried twice, so an unreachable Core delays an error response by up to twice this (see `10-service-interfaces.md`) |
| `transitclock.usage.maxRmiCalls` | int | 100000 | calls | maximum concurrent service calls per agency from this API server; beyond it calls fail immediately and the endpoint returns 400 (see `10-service-interfaces.md`) |
| `transitclock.apikey` | string | none | — | not read by the API server; it is the web UI's key (`13-web-ui-and-reports.md`). It must name a row of `ApiKeys` |

The other database connection parameters (`transitclock.db.dbType`,
`dbHost`, `dbUserName`, `dbPassword`, `transitclock.hibernate.configFile`) are
catalogued in `02-configuration-and-runtime.md`.

There are no parameters for: the base path, the default format, the
`maxDistance` ceiling (2000.0 m, a constant), the default `numPreds` values,
the web-agency cache ages (5 min, 1 min, 30 s; API-047), or CORS.

## 5. Porting notes

- **One process or two.** In Java the API server is a separate web
  application that reaches each agency's Core over RMI and finds the Core's
  host in `WebAgencies`. A Go reimplementation can keep that split (replacing
  RMI with gRPC or HTTP between API server and Core) or serve the API from
  inside the Core process and call the services directly. Either way, keep
  the `{agency}` path segment and the multi-agency endpoints (`agencies`,
  all-agency `predictionsByLoc`) so existing URLs work; a single-agency
  deployment simply has one registered agency.
- **Serialization.** Do not port JAXB. Define one Go struct per object in
  section 3.10 with `json:"name,omitempty"` on every field marked other than
  "always", and pointer types (`*bool`, `*int`, `*float64`, `*string`) for
  optional scalars so that `false`, `0` and `""` can still be emitted where a
  field is "always" present. Slices that are "always" present must be
  initialized to empty, not nil, so they encode as `[]`. For XML, the same
  structs take `xml:"name,attr,omitempty"` / `xml:"name"` tags; write the XML
  declaration yourself.
- **Field order.** `encoding/json` emits struct fields in declaration order,
  so declaring attributes first and elements second in the order of the
  tables reproduces API-027 for free.
- **Empty-object placeholders.** API-113 (`"predictions":[{}]`) and the `{}`
  schedule cells of API-191 need a struct whose fields are all `omitempty`.
- **Numbers.** `encoding/json` writes `5` where Java writes `5.0`, and
  `12345678.5` where Java writes `1.23456785E7`; both are permitted by
  API-025. Guard against NaN and ±Inf, which `encoding/json` refuses to
  encode.
- **Rounding.** Implement API-080 literally (`math.Trunc(v*pow + 0.5)/pow` for
  `v >= 0`, `math.Trunc(v*pow - 0.5)/pow` for `v < 0`; most longitudes in the
  Americas are negative) rather than with `math.Round` on a scaled value followed by formatting;
  results differ in the last digit for some inputs.
- **Dates.** API-026 corresponds to
  `t.In(serverZone).Format("2006-01-02T15:04:05.999Z07:00")`. The zone
  element must be `Z07:00`, not `-07:00`: the latter writes `+00:00` for UTC,
  where the Java system writes `Z`.
- **Error mapping.** Replace the catch-all of API-061 with explicit error
  values: not found → 400 with the intended message; upstream failure → 400
  with a short message; parameter parse failure → 400 (or 404 for strict
  compatibility with API-063). Keep `text/plain` bodies and the CORS header.
- **Framework-generated errors.** Go's `http.NotFound` and
  `http.Error(w, …, http.StatusMethodNotAllowed)` already send a short
  `text/plain` body, which satisfies API-065. Install a recovery middleware
  so that a panic becomes a 500 with a fixed short body; never write the
  panic value or a stack trace to the response.
- **CORS headers.** Set the three headers of API-014 and API-015 in one
  outermost middleware with `Header().Set` (not `Add`), so that they are on
  every response — including 404/405 from the router, the recovery
  middleware's 500, and the GTFS-realtime feeds — and each appears once.
- **Trailing slash.** `net/http` patterns do not match
  `…/command/vehicleIds/` for a route registered without the slash; strip
  one trailing slash before routing if API-003's tolerance is wanted.
- **Agencies without a directory entry.** See the Porting note under API-046:
  decide and document what such an agency ID resolves to.
- **Key cache.** A `sync.Mutex`-guarded map plus a last-attempt timestamp
  reproduces API-041. Load into a fresh map and swap it in only on success to
  avoid the "all keys invalid during a database outage" behavior.
- **Key generation.** Java's `String.hashCode` runs over UTF-16 code units;
  convert the Go string with `utf16.Encode([]rune(s))` before hashing, and
  format with `strconv.FormatUint(uint64(uint32(h)), 16)`.
- **Static caches.** `WebAgency`, `PredsByLoc`, `AgencyTimezoneCache` and the
  service-interface factories are unsynchronized static maps in Java. In Go,
  put them behind one registry type with a mutex and explicit expiry.
- **XML.** XML is broken in the current Java build (section 3.4 quirk).
  Decide deliberately whether to ship it; if you do, the shapes in section
  3.10 are the contract.

## 6. Acceptance tests

Common set-up, used by every test unless it says otherwise ("the standard
set-up"):

- The `ApiKeys` table holds one row whose key is `test-key`.
- One agency, ID `wmata`, is registered; its service interfaces are replaced
  by stubs whose return values each test states. An operation the test does
  not mention is never called, except that `ConfigInterface.getAgencies()`
  returns one agency named `WMATA`.
- The web-agency record of `wmata` exists and its first GTFS agency has the
  time zone `America/New_York`.
- `K` abbreviates `/api/v1/key/test-key/agency/wmata/command`.
- Requests are `GET` with no `Accept` header unless stated.
- The only Core data endpoint is `predictions` (API-110). A test of a Core rule
  (format selection, keys, agencies, errors) that sends its request to another
  endpoint, usually `vehicleIds`, uses it only as an example. A build without
  that endpoint sends the same request to `predictions?rs=5A%7C14253` with a
  stubbed prediction list and expects the same status, content type and error
  body. Rows whose expected result depends on the particular endpoint are
  skipped.
- "Body is" compares JSON documents by value (key order and whitespace are
  not significant; numbers compare numerically, so `5` equals `5.0`). No keys
  other than those shown may be present.

### 6.1 Transcribed from the existing tests

#### AT-API-001 — vehicleIds as JSON
- Covers: API-002, API-013, API-103, API-171
- Source: existing test `transitclockApi/src/test/java/org/transitclock/api/rootResources/TransitimeApiSmokeTest.java` `vehicleIdsAsJson()`

Given the standard set-up and `ConfigInterface.getVehicleIds()` returns
`["V1","V2","V3"]`
When `GET K/vehicleIds` is sent with `Accept: application/json`
Then the status is 200, the content type is `application/json`, and the body
contains the strings `V1`, `V2` and `V3`.

#### AT-API-002 — vehicleIds as XML
- Covers: API-010, API-030, API-171
- Source: existing test `transitclockApi/src/test/java/org/transitclock/api/rootResources/TransitimeApiSmokeTest.java` `vehicleIdsAsXml()`

Given the set-up of AT-API-001
When `GET K/vehicleIds` is sent with `Accept: application/xml`
Then the status is 200, the content type is `application/xml`, the body starts
with `<?xml` and contains `V1`, `V2` and `V3`.

(This passes in the Java unit test and fails with status 500 in the packaged
Java build; see the Quirk in "XML serialization".)

#### AT-API-003 — routes as JSON
- Covers: API-120, API-180
- Source: existing test `transitclockApi/src/test/java/org/transitclock/api/rootResources/TransitimeApiSmokeTest.java` `routesAsJson()`

Given the standard set-up, `ConfigInterface.getAgencies()` returns one agency
named `WMATA`, and `ConfigInterface.getRoutes()` returns one route with id
`5A`, short name `5A`, name `Crystal City`, long name `Crystal City`, type `3`
When `GET K/routes` is sent with `Accept: application/json`
Then the status is 200, the content type is `application/json`, and the body
contains `5A`.

#### AT-API-004 — routes as XML
- Covers: API-030, API-032, API-180
- Source: existing test `transitclockApi/src/test/java/org/transitclock/api/rootResources/TransitimeApiSmokeTest.java` `routesAsXml()`

Given the set-up of AT-API-003
When `GET K/routes` is sent with `Accept: application/xml`
Then the status is 200, the content type is `application/xml`, and the body
starts with `<?xml` and contains `5A`.
(This passes in the Java unit test and fails with status 500 in the packaged
Java build; see the Quirk in "XML serialization".)

#### AT-API-005 — agencies as JSON with no registered agencies
- Covers: API-162
- Source: existing test `transitclockApi/src/test/java/org/transitclock/api/rootResources/TransitimeNonAgencyApiSmokeTest.java` `agenciesAsJson()`

Given `test-key` is valid and the web-agency list is empty
When `GET /api/v1/key/test-key/command/agencies` is sent with
`Accept: application/json`
Then the status is 200, the content type is `application/json`, and the body
is not empty.

#### AT-API-006 — agencies as XML with no registered agencies
- Covers: API-030, API-162
- Source: existing test `transitclockApi/src/test/java/org/transitclock/api/rootResources/TransitimeNonAgencyApiSmokeTest.java` `agenciesAsXml()`

Given the set-up of AT-API-005
When the same request is sent with `Accept: application/xml`
Then the status is 200, the content type is `application/xml`, and the body
starts with `<?xml`.
(This passes in the Java unit test and fails with status 500 in the packaged
Java build; see the Quirk in "XML serialization".)

### 6.2 Format, headers and serialization

#### AT-API-010 — Format selection
- Covers: API-001, API-010, API-011, API-013, API-065
- Source: derived

Given the set-up of AT-API-001
When `GET K/vehicleIds` is sent with each row's `Accept` header and query
string
Then the result is as listed.

| `Accept` header | Query string | Status | Content-Type |
|---|---|---|---|
| *(absent)* | *(none)* | 200 | `application/json` |
| `application/json` | *(none)* | 200 | `application/json` |
| `application/xml` | *(none)* | 200 | `application/xml` |
| `text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8` | *(none)* | 200 | `application/json` |
| `application/xml, application/json;q=0.1` | *(none)* | 200 | `application/json` |
| `application/json` | `format=xml` | 200 | `application/xml` |
| `application/xml` | `format=json` | 200 | `application/json` |
| *(absent)* | `format=XML` | 200 | `application/xml` |
| *(absent)* | `FORMAT=xml` | 200 | `application/json` (unknown parameter ignored) |
| `text/html` | *(none)* | 406 | *(not normative — framework-generated, API-065; `getVehicleIds()` is not called)* |
| `application/*` | *(none)* | 400 | `text/plain` |
| `application/*` | `format=json` | 400 | `text/plain` |
| *(absent)* | `format=foo` | 400 | `text/plain` |

The three rows that select `application/xml` describe the specified contract;
the packaged Java build answers them with status 500 (Quirk in "XML
serialization").

#### AT-API-011 — Format error messages where they are not masked
- Covers: API-010, API-061, API-159
- Source: derived

Given the standard set-up
When `GET K/rmiStatus?format=foo` is sent
Then the status is 400, the content type is `text/plain`, and the body is
exactly `Format "format=foo" from query string not valid. Format must be "json" or "xml"`.

When `GET K/rmiStatus?format=FOO` is sent
Then the body is the same (the value is lower-cased in the message).

When `GET K/rmiStatus` is sent with `Accept: application/*`
Then the status is 400 and the body is exactly
`Accept header "Accept: application/*" is not valid. Must be "application/json" or "application/xml"`.

#### AT-API-012 — Response headers
- Covers: API-013, API-014, API-015, API-016, API-060
- Source: derived

Given the set-up of AT-API-001
When `GET K/vehicleIds` is sent
Then the response has `Content-Type: application/json` (no `charset`),
exactly one `Access-Control-Allow-Origin` header with the value `*`, and no
`Cache-Control`, `ETag`, `Expires` or `Last-Modified` header.

When `GET /api/v1/key/bad-key/agency/wmata/command/vehicleIds` is sent
Then the response has status 401, `Content-Type: text/plain` and
`Access-Control-Allow-Origin: *`.

When `GET K/vehicleIds?callback=cb` is sent
Then the body is the plain JSON document, not wrapped in `cb(...)`.

When `GET K/noSuchCommand` is sent
Then the status is 404 and the response has exactly one
`Access-Control-Allow-Origin: *` header.

And in a server implementing API-015, each of the four responses above also
has exactly one `Access-Control-Allow-Methods: GET, POST, DELETE, PUT` header
and exactly one `Access-Control-Allow-Headers: Content-Type` header.

#### AT-API-013 — JSON conventions: no wrapper, empty arrays, omitted nulls
- Covers: API-020, API-021, API-022, API-023, API-024, API-170, API-173
- Source: derived

Given the standard set-up and `VehiclesInterface.get()` returns an empty list
When `GET K/vehicles` is sent
Then the body is `{"vehicles":[]}`.

Given `VehiclesInterface.get()` returns one vehicle with ID `7110`, GPS fix
at latitude 38.9, longitude −77.03, time 1466437795000 ms, speed NaN, heading
NaN, and every other field null
When `GET K/vehicles` is sent
Then the body is
`{"vehicles":[{"id":"7110","vehicleType":"3","loc":{"lat":38.9,"lon":-77.03,"time":1466437795}}]}`
— there is no `routeId`, `uiType`, `scheduleBased`, `speed` or `heading` key,
and no key has the value `null`.

#### AT-API-014 — Date-time values
- Covers: API-026, API-160, API-197
- Source: derived

Given the standard set-up, the API server's default time zone is the one in
the second column, and `ServerStatusInterface.getCurrentServerTime()` returns
the instant in the first column
When `GET K/currentServerTime` is sent
Then the body is `{"currentTime":"<third column>"}`.

| Instant (epoch ms) | Default time zone | `currentTime` |
|---|---|---|
| 1466437800123 | `America/New_York` | `2016-06-20T11:50:00.123-04:00` |
| 1466437800120 | `America/New_York` | `2016-06-20T11:50:00.12-04:00` |
| 1466437800000 | `America/New_York` | `2016-06-20T11:50:00-04:00` |
| 1452000000005 | `America/New_York` | `2016-01-05T08:20:00.005-05:00` |
| 1466437800123 | `UTC` | `2016-06-20T15:50:00.123Z` |
| 1466437800100 | `UTC` | `2016-06-20T15:50:00.1Z` |
| 1466437800000 | `UTC` | `2016-06-20T15:50:00Z` |
| 1452000000005 | `UTC` | `2016-01-05T13:20:00.005Z` |
| 1452000000005 | `Europe/London` | `2016-01-05T13:20:00.005Z` |
| 1466437800123 | `Europe/London` | `2016-06-20T16:50:00.123+01:00` |
| 1466437800000 | `Asia/Kolkata` | `2016-06-20T21:20:00+05:30` |

(1466437800000 is 2016-06-20T15:50:00Z: daylight time in New York, UTC−4, and
summer time in London, UTC+1. 1452000000000 is 2016-01-05T13:20:00Z: standard
time in New York, UTC−5, and in London, UTC+0. A zero offset is always
written `Z`, never `+00:00`.)

#### AT-API-015 — XML shapes
- Covers: API-030, API-031, API-032, API-158, API-195
- Source: derived

Given a build in which XML is implemented, and the set-up of AT-API-001 with
`getVehicleIds()` returning `["V1"]`
When `GET K/vehicleIds?format=xml` is sent
Then the body is
`<?xml version="1.0" encoding="UTF-8"?><apiIds><ids>V1</ids></apiIds>`.

Given the set-up of AT-API-003
When `GET K/routes?format=xml` is sent
Then the body is
`<?xml version="1.0" encoding="UTF-8"?><apiRoutes><agency>WMATA</agency><routes id="5A" name="Crystal City" shortName="5A" longName="Crystal City" type="3"/></apiRoutes>`
(attribute order is not significant).

Given `ServerStatusInterface.get()` returns one monitor result with type
`AVL feed` and message `Feed is up.`
When `GET K/serverStatus?format=xml` is sent
Then the body is
`<?xml version="1.0" encoding="UTF-8"?><serverStatus agencyId="wmata"><serverMonitor type="AVL feed">Feed is up.</serverMonitor></serverStatus>`
and `GET K/serverStatus` gives
`{"agencyId":"wmata","serverMonitor":[{"type":"AVL feed","value":"Feed is up."}]}`.

### 6.3 Keys, agencies, errors

#### AT-API-020 — Invalid application key
- Covers: API-040, API-041, API-060
- Source: derived

Given the standard set-up
When `GET /api/v1/key/bad-key/agency/wmata/command/vehicleIds` is sent
Then the status is 401, the content type is `text/plain`, the body is exactly
`Application key "bad-key" is not valid.`, and no service operation is called.

When `GET /api/v1/key/TEST-KEY/agency/wmata/command/vehicleIds` is sent
Then the status is 401 (keys are case-sensitive).

#### AT-API-021 — Key cache reload is throttled
- Covers: API-041
- Source: derived

Given `transitclock.api.apiKeyLastUpdateLimitSec` = 3, a controllable clock,
and an `ApiKeys` table holding only `k1`
When, at time T, key `k1` is checked
Then it is valid and the table has been read once.

When, at T + 1 s, a row with key `k2` is inserted and `k2` is checked
Then it is invalid and the table has not been read again (1 s < 3 s).

When, at T + 2 s, `k1` is checked
Then it is valid (cache hit) and the table has still been read once.

When, at T + 3 s, `k2` is checked
Then it is valid and the table has been read twice.

When the row for `k1` is then deleted directly in the database and, at
T + 4 s, `k1` is checked
Then it is still valid (cache hit; no reload).

When, at T + 7 s, an unknown key `zzz` is checked and then `k1` is checked
Then `zzz` is invalid, the table has been read three times, and `k1` is now
invalid.

#### AT-API-022 — Key check when the database is unreachable
- Covers: API-041
- Source: derived

Given an empty key cache and a web database that refuses connections
When key `k1` is checked
Then the result is invalid and no error propagates to the caller (the request
gets status 401, not 500).

#### AT-API-023 — Key generation
- Covers: API-042
- Source: derived

When a key is generated for each application name below
Then the key is as listed (lower-case hexadecimal of the 32-bit Java string
hash of the name followed by `some salt`).

| Application name | Key |
|---|---|
| *(empty string)* | `d9b9b402` |
| `a` | `698d90c1` |
| `z` | `44b99cc8` |
| `test` | `8a3273b0` |
| `Web UI` | `dd092102` |
| `OneBusAway` | `4ebcac9a` |
| `TransitClock Webapp` | `7db55030` |

An implementation that generates random keys for new applications (allowed
by the Security note under API-042) does not run this test for them; it still has to accept keys
that Java generated, which are read from the `ApiKeys` table.

#### AT-API-024 — Creating and deleting keys
- Covers: API-043, API-044
- Source: derived

Given an empty `ApiKeys` table
When a key is created with name `test`, URL `http://example.com`, e-mail
`a@example.com`, phone `555-0100`, description `d`
Then one row exists with `applicationName` `test`, `applicationKey`
`8a3273b0` and the other four values as given; and key `8a3273b0` is valid
at the next check that is allowed to reload the cache (API-041; creation does
not itself add the key to the cache).

When a key is created again with name `test` and different other values
Then creation fails with the message
`Already have key for application name "test"` and the table still holds
exactly the original row.

When key `8a3273b0` is deleted
Then the table is empty and, in the same process, `8a3273b0` is no longer
valid.

#### AT-API-025 — CreateAPIKey command line
- Covers: API-045
- Source: derived

Given an empty `ApiKeys` table in the configured web database
When the tool is run with
`-n "Web UI" -u http://example.com -e a@example.com -p 555-0100 -d "UI key"`
Then standard output contains the line
`ApiKey [applicationName=Web UI, key=dd092102, applicationUrl=http://example.com, email=a@example.com, phone=555-0100, description=UI key]`
and the table holds that row.

When the tool is run with only `-n "Web UI"`
Then nothing is written to the table and standard output contains a usage
summary listing the options `-n`, `-u`, `-e`, `-p`, `-d`, `-c` and `-h`.

#### AT-API-026 — Unknown agency
- Covers: API-046, API-061, API-062
- Source: derived

Given the standard set-up and no service interface can be obtained for
`nosuch` (API-046: in the Java system, no `WebAgencies` row for it and no
Core for `nosuch` published on the API server's own host)
When `GET /api/v1/key/test-key/agency/nosuch/command/vehicleIds` is sent
Then the status is 400 and the content type is `text/plain` (the Java body is
`HTTP 400 Bad Request`; a reimplementation may send
`Agency ID nosuch is not valid`).

When `GET /api/v1/key/test-key/agency/nosuch/command/currentServerTime` is
sent
Then the status is 400 and the body is exactly
`Agency ID nosuch is not valid`.

#### AT-API-027 — Error bodies for failures inside the guarded block
- Covers: API-061, API-100, API-123, API-126, API-128, API-130, API-131, API-142
- Source: derived

Given the standard set-up and the stub behaviour in the second column
When the request in the first column is sent
Then the status is 400, the content type is `text/plain`, and the Java body is
as listed. A reimplementation MUST match the status and content type and MAY
send the message in the last column instead.

| Request | Stub behaviour | Java body | Intended message |
|---|---|---|---|
| `K/vehicleIds` | `getVehicleIds()` fails with message `Remote boom` | `Remote boom` | — |
| `K/trip?tripId=T9` | `getTrip("T9")` returns nothing | `HTTP 400 Bad Request` | `TripId=T9 does not exist.` |
| `K/stops?r=99` | `getStops("99")` returns nothing | `HTTP 400 Bad Request` | `route=99 does not exist.` |
| `K/blocks?blockId=B9` | `getBlocks("B9")` returns an empty list | `HTTP 400 Bad Request` | `The blockId=B9 does not exist.` |
| `K/block?blockId=B9&serviceId=WK` | `getBlock("B9","WK")` returns nothing | `HTTP 400 Bad Request` | `The blockId=B9 for serviceId=WK does not exist.` |
| `K/routesDetails?r=99` | `getRoute("99", none, none, none)` returns nothing | `HTTP 400 Bad Request` | `Route for route=99 does not exist.` |
| `K/vehicles?v=1&v=2` | `get(["1","2"])` returns nothing | `HTTP 400 Bad Request` | `Invalid specifier for vehicles` |
| `K/vehicleIds?format=foo` | `getVehicleIds()` returns `["V1"]` | `HTTP 400 Bad Request` | the API-010 format message |

#### AT-API-028 — Malformed numbers, unknown commands, wrong methods
- Covers: API-003, API-004, API-063, API-065, API-070
- Source: derived

Given the standard set-up with stubs returning empty lists
When each request is sent
Then the status is as listed. For the 404 and 405 rows only the status is
asserted (API-065): the body and `Content-Type` are not normative.

| Request | Status | Note |
|---|---|---|
| `GET K/predictions?s=1&numPreds=abc` | 404 (a reimplementation may use 400) | the predictions service is not called |
| `GET K/predictionsByLoc?lat=abc&lon=1` | 404 (or 400) | |
| `GET K/activeBlocks?t=1.5` | 404 (or 400) | `t` is an integer |
| `GET K/vehicles?numPreds=` | 200 | empty value → default |
| `GET K/predictions?rs=1%7C2&numPreds=` | 200 | empty value → default: the service is called with `numPreds` 3 |
| `GET K/predictionsByLoc?lat=1&lon=2&maxDistance=&numPreds=` | 200 | the service is called with distance 1500.0 and `numPreds` 3 |
| `GET K/vehiclesDetails?onlyAssigned=banana` | 200 | treated as `false` |
| `GET K/noSuchCommand` | 404 | |
| `GET K/VehicleIds` | 404 | command names are case-sensitive |
| `GET K/vehicleIds/` | 200 in Java, same body as `K/vehicleIds` (API-003; a reimplementation SHOULD match) | one trailing slash |
| `POST K/vehicleIds` | 405 | |

And for every command name in the two tables of API-004, a `GET` with the
valid key answers with a status other than 404 and 405 (the route exists).

#### AT-API-029 — No rate limiting
- Covers: API-055
- Source: derived

Given the set-up of AT-API-001, `transitclock.usage.maxRequests` = 2000 and
`transitclock.usage.maxRequestsTimeMsec` = 1000
When 2001 `GET K/vehicleIds` requests are sent from one client address within
one second
Then every response has status 200; none has status 429.

#### AT-API-030 — Web-agency ordering and CreateWebAgency
- Covers: API-047, API-048
- Source: derived

Given `WebAgencies` rows for agency IDs `b`, `a` and `c`, whose Cores report
the agency names `Zeta Transit`, `Metro` and (Core unreachable) respectively
When the ordered list of web agencies is requested
Then the order is `a` (`Metro`), `b` (`Zeta Transit`), `c` (display name
falls back to `c`): `"Metro" < "Zeta Transit" < "c"` in code-unit order.

When `CreateWebAgency` is run with the arguments
`wmata core-host wmata_db postgresql db-host tc secret`
Then standard output contains a line starting with `Storing ` and the web
database (API-048: the one named by `transitclock.db.dbName`, or `web` when
that property is unset) holds a `WebAgencies` row with `agencyId` `wmata`, `hostName`
`core-host`, `dbName` `wmata_db`, `dbType` `postgresql`, `dbHost` `db-host`,
`dbUserName` `tc`, `active` true, and a `dbEncryptedPassword` that is not the
text `secret`.

When it is run with five arguments
Then a usage message is written to standard error, nothing is stored, and the
exit status is non-zero.

#### AT-API-031 — Date and date-time parameter types
- Covers: API-071, API-072
- Source: derived

`DateParam`:

| Input | Result |
|---|---|
| `2016-09-03` | date 2016-09-03; string form `2016-09-03` |
| `2016-09-03+01:00` | date 2016-09-03; string form `2016-09-03` |
| `09-03-2016` | status 400 (body not normative, API-065) |
| `2016-9-3` | status 400 |
| `20160903` | status 400 |
| `2016-02-30` | status 400 (not a real date) |
| *(empty string: `date=`)* | no error; the parameter is null, as if absent |

`DateTimeParam` (the second column is the local date-time the endpoint
receives; the third is the value of the unused epoch accessor of API-072):

| Input | Local date-time | Epoch accessor (ms) |
|---|---|---|
| `1970-01-01T00:00:01` | 1970-01-01 00:00:01 | 1000 |
| `2018-02-02T18:02:00` | 2018-02-02 18:02:00 | 1517594520000 |
| `2018-02-02T18:02` | 2018-02-02 18:02:00 | 1517594520000 |
| `2018-02-02T18:02:00.999` | 2018-02-02 18:02:00.999 | 1517594520000 (fraction dropped) |
| `2018-02-02 18:02:00` | status 400 (body not normative, API-065) | — |
| `2018-02-02T18:02:00Z` | status 400 | — |
| `2018-02-02` | status 400 | — |
| *(empty string: `at=`)* | no error; the parameter is null, as if absent | — |

(1517594520 = 2018-02-02T18:02:00Z; the accessor's value does not depend on
any time zone setting.)

#### AT-API-032 — No API-call log
- Covers: API-056, API-057
- Source: derived

Given the set-up of AT-API-001, an empty web database apart from the key row,
and a log capture
When `GET K/vehicleIds` is sent three times and then `GET K/trip?tripId=T9`
is sent with `getTrip("T9")` returning nothing
Then no row has been inserted into or updated in any table by the API server,
the three successful requests produced no error-level log entry, and the
failed request produced exactly one error-level log entry whose message is
`Bad Request`.

### 6.4 Formatting helpers

#### AT-API-040 — Rounding
- Covers: API-080
- Source: derived

| `v` | `p` | `round(v, p)` |
|---|---|---|
| 38.960004 | 5 | 38.96 |
| 38.960005 | 5 | 38.96001 |
| −77.447485 | 5 | −77.44749 |
| −77.447486 | 5 | −77.44749 |
| 12.34 | 1 | 12.3 |
| 12.35 | 1 | 12.4 |
| −12.35 | 1 | −12.4 |
| 0.05 | 1 | 0.1 |
| 0.04 | 1 | 0.0 |
| 1234.5678 | 1 | 1234.6 |
| 2.5 | 0 | 3.0 |
| NaN | 1 | NaN |

#### AT-API-041 — Location output: rounding and the China offset
- Covers: API-081, API-082, API-172
- Source: derived

When a Location is built from each input
Then its `lat` and `lon` are as listed.

| Input lat | Input lon | Output `lat` | Output `lon` | Note |
|---|---|---|---|---|
| 38.960005 | −77.447485 | 38.96001 | −77.44749 | outside the rectangle: rounding only |
| 38.96 | −77.44 | 38.96 | −77.44 | |
| 34.79521 | 113.69259 | 34.79419 | 113.69874 | inside: shifted to (34.794191512…, 113.698744573…) then rounded |

When an Extent is built from min (34.79521, 113.69259) and max (34.8, 113.7)
Then it is `{"minLat":34.79521,"minLon":113.69259,"maxLat":34.8,"maxLon":113.7}`
(no shift).

#### AT-API-042 — Time-of-day strings
- Covers: API-083
- Source: derived

| Seconds | `timeOfDayStr` | `timeOfDayShortStr` |
|---|---|---|
| 0 | `00:00:00` | `00:00` |
| 59 | `00:00:59` | `00:00` |
| 3600 | `01:00:00` | `01:00` |
| 3661 | `01:01:01` | `01:01` |
| 36000 | `10:00:00` | `10:00` |
| 86399 | `23:59:59` | `23:59` |
| 90000 | `25:00:00` | `25:00` |
| 360000 | `100:00:00` | `100:00` |
| −30 | `-00:00:30` | `-00:00` |

#### AT-API-043 — Identifier sorting
- Covers: API-087, API-103, API-171
- Source: derived

Given the standard set-up and `ConfigInterface.getVehicleIds()` returns
`["V10","V2","9","10","V1"]`
When `GET K/vehicleIds` is sent
Then the body is `{"ids":["9","10","V1","V2","V10"]}`.

And sorting
`["V10","V2","9","10","V1","B","A","1A","100","A9B10","A10B2"]`
gives
`["1A","9","10","100","A","A9B10","A10B2","B","V1","V2","V10"]`
(sort keys `00000001A`, `00000009`, `00000010`, `00000100`, `A`,
`A00000009B10`, `A00000010B2`, `B`, `V00000001`, `V00000002`, `V00000010`).

#### AT-API-044 — Schedule-adherence text
- Covers: API-174
- Source: derived

| `schAdh` (ms) | `schAdhStr` |
|---|---|
| 0 | `0.0 sec (ontime)` |
| 1500 | `1.5 sec (early)` |
| 45000 | `45.0 sec (early)` |
| −45000 | `-45.0 sec (late)` |
| −90000 | `-90.0 sec (late)` |
| 119999 | `120.0 sec (early)` |
| 120000 | `2.0 min (early)` |
| −150000 | `-2.5 min (late)` |
| 600000 | `10.0 min (early)` |

#### AT-API-045 — Agency time-zone cache
- Covers: API-086
- Source: derived

Given `ConfigInterface.getAgencies()` for `wmata` returns a first agency with
time zone `America/New_York`
When the agency time zone of `wmata` is requested twice
Then both results are `America/New_York` and `getAgencies()` was called once.

When the stub is changed to return `America/Chicago` and the time zone is
requested again
Then the result is still `America/New_York` and no further call was made.

Given a second agency `x` whose `getAgencies()` call fails
When its time zone is requested
Then nothing is returned and nothing is cached: after the stub is changed to
return a first agency with time zone `America/Chicago`, the next request
returns `America/Chicago`.

### 6.5 Vehicles

#### AT-API-050 — Which vehicles operation is called
- Covers: API-100, API-105
- Source: derived

Given the standard set-up with every `VehiclesInterface` operation returning
an empty list
When each request is sent (and likewise with `vehiclesDetails` in place of
`vehicles`)
Then exactly the listed operation is called.

| Query string | Operation called |
|---|---|
| *(none)* | `get()` |
| `v=7102&v=7105` | `get(["7102","7105"])` |
| `r=5A&r=7Y` | `getForRoute(["5A","7Y"])` |
| `r=5A&v=7102` | `getForRoute(["5A"])` (`v` ignored) |
| `r=%20&v=7102` | `get(["7102"])` (first `r` is blank) |
| `r=&v=` | `get()` |

#### AT-API-051 — uiType classification
- Covers: API-101, API-173
- Source: derived

Given the standard set-up; `VehiclesInterface.getForRoute(["5A"])` returns
vehicles `V1`, `V2`, `V3`, `V5` in that order; and
`PredictionsInterface.get("5A", "2365", 2)` returns two destinations, the
first with predictions for vehicles `V2` then `V3`, the second with one
prediction for vehicle `V5`
When `GET K/vehicles?r=5A&s=2365` is sent
Then the `vehicles` array has four entries in the order `V1`, `V2`, `V3`,
`V5`; `V1` has `"uiType":"minor"`; `V2` has no `uiType` key; `V3` and `V5`
have `"uiType":"secondary"`.

When `GET K/vehiclesDetails?r=5A&s=2365` is sent
Then the predictions operation is called with the count 3 (that endpoint's
default).

When `GET K/vehicles?r=5A` is sent (no `s`)
Then the predictions operation is not called and no vehicle has a `uiType`
key.

#### AT-API-052 — Vehicle object
- Covers: API-025, API-027, API-084, API-088, API-172, API-173
- Source: derived

Given `VehiclesInterface.get()` returns one vehicle: ID `7102`, route ID
`5A`, route short name `5A`, headsign `L'Enfant Plaza`, direction `0`, vehicle
type `3`, not schedule-based, GPS fix (38.960005, −77.447485) at
1466437800999 ms, speed 11.25 m/s, heading 87.04
When `GET K/vehicles` is sent
Then the body is
```json
{"vehicles":[{"id":"7102","routeId":"5A","routeShortName":"5A",
  "headsign":"L'Enfant Plaza","direction":"0","vehicleType":"3",
  "loc":{"lat":38.96001,"lon":-77.44749,"time":1466437800,"speed":11.3,"heading":87.0}}]}
```
(1466437800999 ÷ 1000 truncates to 1466437800; `round(11.25, 1)` = 11.3;
`round(87.04, 1)` = 87.0. `87.0` and `87` are both acceptable. A server
following API-027 writes the keys in the order shown.)

#### AT-API-053 — vehicleLocation
- Covers: API-012, API-040, API-104
- Source: derived

Given `VehiclesInterface.get("7102")` returns a vehicle whose predicted
(matched) position is (38.960005, −77.447485)
When `GET K/vehicleLocation?v=7102` is sent
Then the status is 200 and the body is exactly `[38.96001, -77.44749]`.

Given the vehicle's predicted position is (38.9, −77.0)
Then the body is `[38.90000, -77.00000]`.

When `GET K/vehicleLocation?v=7102&format=human` is sent
Then the status is 200, the content type is `text/plain`, and the body is the
same text.

When `GET /api/v1/key/bad-key/agency/wmata/command/vehicleLocation?v=7102`
is sent
Then the status is 401 and no service operation is called (Security note under
API-104; a test of the reimplementation).

Given `VehiclesInterface.get("nope")` returns nothing
When `GET K/vehicleLocation?v=nope` is sent
Then the status is 400.

When `GET K/vehicleIds?format=human` is sent (a document endpoint)
Then the status is 500 in the Java system (framework-generated, API-065); a
reimplementation may answer 400 with a text message. It is never 200.

#### AT-API-054 — vehiclesDetails: onlyAssigned
- Covers: API-105, API-106
- Source: derived

Given `VehiclesInterface.get()` returns vehicle `A` with trip ID `T1` and
vehicle `B` with no trip ID
When `GET K/vehiclesDetails` is sent
Then `vehicles` has two entries, `A` then `B`.

When `GET K/vehiclesDetails?onlyAssigned=true` is sent
Then `vehicles` has exactly one entry, with `"id":"A"` and `"trip":"T1"`.

When `GET K/vehiclesDetails?onlyAssigned=TRUE` is sent
Then the result is the same (case-insensitive).

#### AT-API-055 — vehiclesDetails: an unassigned vehicle
- Covers: API-174
- Source: derived

Given `VehiclesInterface.get()` returns one vehicle with ID `7110`, GPS fix
(38.9, −77.03) at 1466437795000 ms, speed and heading NaN, frequency start
time 0, not at a stop, not a layover, not delayed, and every other field null
When `GET K/vehiclesDetails` is sent
Then the body is
```json
{"vehicles":[{"id":"7110","vehicleType":"3","isScheduledService":true,
  "isAtStop":false,"distanceAlongTrip":0.0,"isCanceled":false,"headway":-1.0,
  "loc":{"lat":38.9,"lon":-77.03,"time":1466437795}}]}
```

#### AT-API-056 — vehiclesDetails: adherence, layover and frequency fields
- Covers: API-085, API-174
- Source: derived

Given the web agency's time zone is `America/New_York` and
`VehiclesInterface.get()` returns one vehicle with ID `7102`, trip ID `T1`,
real-time schedule adherence −45000 ms, block `SE-08`, block assignment
method `AVL_FEED_BLOCK_ASSIGNMENT`, at a layover with layover departure time
1466437800000 ms, frequency start time 1466430000000, driver ID `D123`, not delayed
When `GET K/vehiclesDetails` is sent
Then the single vehicle object contains
`"schAdh":-45000`, `"schAdhStr":"-45.0 sec (late)"`, `"block":"SE-08"`,
`"blockMthd":"AVL_FEED_BLOCK_ASSIGNMENT"`, `"trip":"T1"`, `"layover":true`,
`"layoverDepTime":1466437800`, `"layoverDepTimeStr":"11:50:00"`,
`"isScheduledService":false`, `"freqStartTime":1466430000000` and
`"driver":"D123"`, and has no `delayed` key.

(1466437800000 is 15:50:00 UTC = 11:50:00 in New York on 2016-06-20.)

Given the same vehicle not at a layover and with frequency start time 0
Then the object has none of `layover`, `layoverDepTime`, `layoverDepTimeStr`,
`freqStartTime`, and has `"isScheduledService":true`.

#### AT-API-057 — vehiclesDetails needs the web-agency record
- Covers: API-107
- Source: derived

Given `test-key` is valid, service stubs exist for an agency ID `ghost` that
has no `WebAgencies` row, and `VehiclesInterface.get()` returns an empty list
When `GET /api/v1/key/test-key/agency/ghost/command/vehiclesDetails` is sent
Then the status is 400.

When `GET /api/v1/key/test-key/agency/ghost/command/vehicles` is sent
Then the status is 200 and the body is `{"vehicles":[]}`.

#### AT-API-059 — vehiclesDetails: holding time
- Covers: API-026, API-175
- Source: derived

Given the API server's default time zone is `America/New_York` and
`VehiclesInterface.get()` returns one vehicle carrying a holding-time record:
holding time 1466437800000 ms, creation time 1466437700000 ms, current time
1466437700000 ms, vehicle `7102`, stop `S1`, trip `T1`, route `5A`, arrival
prediction used true, arrival used false, arrival time 1466437750000 ms,
"has D1" true, number of predictions used 2
When `GET K/vehiclesDetails` is sent
Then the vehicle object's `holdingTime` value is
```json
{"holdingTime":"2016-06-20T11:50:00-04:00",
 "creationTime":"2016-06-20T11:48:20-04:00",
 "currentTime":"2016-06-20T11:48:20-04:00",
 "vehicleId":"7102","stopId":"S1","tripId":"T1","routeId":"5A",
 "arrivalPredictionUsed":true,"arrivalUsed":false,
 "arrivalTime":"2016-06-20T11:49:10-04:00",
 "hasN1":false,"hasN2":false,"hasD1":true,"numberPredictionsUsed":2}
```
(1466437700000 = 15:48:20 UTC; 1466437750000 = 15:49:10 UTC; `hasN1` and
`hasN2` are `false` whatever the service record says. With the default time
zone `UTC` the four date-time values are `2016-06-20T15:50:00Z`,
`2016-06-20T15:48:20Z`, `2016-06-20T15:48:20Z` and `2016-06-20T15:49:10Z`.)

Given the vehicle carries no holding-time record
Then the vehicle object has no `holdingTime` key.

#### AT-API-058 — vehicleConfigs ordering
- Covers: API-108, API-176
- Source: derived

Given `VehiclesInterface.getVehicleConfigs()` returns configurations with IDs
`9`, `V1`, `10` in that order, where `9` has type 3, description `Bus`,
capacity 40, crush capacity 60, non-passenger false, and the other two have
only an ID
When `GET K/vehicleConfigs` is sent
Then the body is
`{"vehicleConfig":[{"id":"10"},{"id":"9","type":3,"description":"Bus","capacity":40,"crushCapacity":60,"nonPassengerVehicle":false},{"id":"V1"}]}`
(plain string order: `"10" < "9" < "V1"`).

### 6.6 Predictions

#### AT-API-060 — Route/stop pairs passed to the service
- Covers: API-110, API-111
- Source: derived

Given the standard set-up with `PredictionsInterface.get(pairs, n)` returning
an empty list
When each request is sent
Then the operation is called with the listed pairs (route, stop; `—` = no
route) and count. The table writes `|` for readability; send it as `%7C`,
because the Java system in its servlet container answers a literal `|` with
the container's own 400 page (Quirk under API-111).

| Query string | Pairs | Count |
|---|---|---|
| `rs=43%7C2029` | (`43`, `2029`) | 3 |
| `rs=43\|2029&numPreds=5` | (`43`, `2029`) | 5 |
| `rs=2029` | (—, `2029`) | 3 |
| `rs=43\|2029\|x` | (`43`, `2029`) | 3 |
| `rs=43\|` | (—, `43`) | 3 |
| `rs=\|2029` | (empty string, `2029`) | 3 |
| `s=2029&s=3001` | (—, `2029`), (—, `3001`) | 3 |
| `s=3001&rs=43\|2029&rs=7Y\|88` | (`43`, `2029`), (`7Y`, `88`), (—, `3001`) | 3 |
| *(none)* | *(empty list)* | 3 |

And `GET K/predictions?rs=%7C` gives status 400 without calling the service.

#### AT-API-061 — Grouping of prediction entries
- Covers: API-112, API-177
- Source: derived

Given `PredictionsInterface.get(...)` returns four entries in this order, each
with one prediction:

| # | routeId | stopId | headsign | stop name | route short name |
|---|---|---|---|---|---|
| 1 | `5A` | `2365` | `North` | `Main St` | `5A` |
| 2 | `5A` | `2365` | `South` | `Main St` | `5A` |
| 3 | `7Y` | `2365` | `East` | `Main St` | `7Y` |
| 4 | `5A` | `2365` | `North` | `Main St` | `5A` |

When `GET K/predictions?s=2365` is sent
Then `predictions` has exactly three elements: the first has `routeId` `5A`
and a `dest` array of two elements with headsigns `North`, `South` in that
order; the second has `routeId` `7Y` and one `dest` (`East`); the third has
`routeId` `5A` and one `dest` (`North`). Each `dest` element has a `pred`
array of length 1. The top-level object has no `agencyId` or `agencyName`.

#### AT-API-062 — No predictions
- Covers: API-113
- Source: derived

Given `PredictionsInterface.get(...)` returns an empty list
When `GET K/predictions?s=2365` is sent
Then the status is 200 and the body is exactly `{"predictions":[{}]}`.

Given it returns one entry for route `5A`, stop `2365`, stop name `Main St`,
headsign `North`, direction `0`, with an empty prediction list, a NaN distance
and every other field null
Then the body is
`{"predictions":[{"routeId":"5A","stopId":"2365","stopName":"Main St","dest":[{"dir":"0","headsign":"North","pred":[]}]}]}`.

#### AT-API-063 — time, sec and min
- Covers: API-084, API-178
- Source: derived

Given the API server's clock reads 1466437675000 ms and the service returns
one prediction with the prediction time in the first column
Then the Prediction object has the listed values.

| Prediction time (ms) | Difference (ms) | `time` | `sec` | `min` |
|---|---|---|---|---|
| 1466437800999 | 125999 | 1466437800 | 125 | 2 |
| 1466437734999 | 59999 | 1466437734 | 59 | 0 |
| 1466437644500 | −30500 | 1466437644 | −30 | 0 |
| 1466437585000 | −90000 | 1466437585 | −90 | −1 |

(`sec` = difference ÷ 1000 truncated toward zero; `min` = `sec` ÷ 60
truncated toward zero.)

#### AT-API-064 — Prediction flags
- Covers: API-178
- Source: derived

Given the service returns the two predictions below (other fields: trip `T1`,
block `B1`, trip pattern `TP1`, vehicle `V1`)
Then, apart from `time`, `sec` and `min`, the Prediction objects are exactly
as listed.

Prediction A — an arrival, not schedule-based, not at end of trip, not
delayed, not affected by a wait stop, the service's "late and subsequent trip"
flag false, passenger count not valid:
```json
{"trip":"T1","blockId":"B1","tripPattern":"TP1","vehicle":"V1",
 "lateAndSubsequentTripSoMarkAsUncertain":true,
 "isDeparture":"false","affectedByLayover":"false"}
```

Prediction B — a departure, schedule-based, at end of trip, delayed, affected
by a wait stop, passenger count valid and equal to 17:
```json
{"scheduleBased":true,"departure":true,"trip":"T1","blockId":"B1",
 "tripPattern":"TP1","vehicle":"V1","atEndOfTrip":true,"delayed":true,
 "lateAndSubsequentTripSoMarkAsUncertain":true,"notYetDeparted":true,
 "passengerCount":"17","isDeparture":"true","affectedByLayover":"true"}
```

#### AT-API-065 — predictionsByLoc for one agency
- Covers: API-116, API-177
- Source: derived

Given the standard set-up
When `GET K/predictionsByLoc?lat=38.9&lon=-77.03&maxDistance=5000` is sent
Then the status is 400, the content type is `text/plain`, the body is exactly
`Maximum maxDistance parameter is 2000.0m but 5000.0m was specified in the request.`
and the predictions service is not called.

When `GET K/predictionsByLoc?lat=38.9&lon=-77.03&maxDistance=2000` is sent
Then `PredictionsInterface.get(location (38.9, −77.03), 2000.0, 3)` is called
and the status is 200.

When `GET K/predictionsByLoc?lat=38.9&lon=-77.03` is sent
Then the operation is called with distance 1500.0 and count 3.

Given the operation returns one entry for route `5A`, stop `2365`, with
distance to stop 123.456 m and no predictions
Then the single `predictions` element contains `"distanceToStop":123.5`.

When `GET K/predictionsByLoc?lon=-77.03` is sent (no `lat`)
Then the status is 400.

### 6.7 Routes, stops, blocks, trips, schedules

#### AT-API-070 — routes: duplicate short names
- Covers: API-120, API-121, API-180
- Source: derived

Given `ConfigInterface.getAgencies()` returns one agency named `WMATA` and
`ConfigInterface.getRoutes()` returns the routes in the first column, written
(id, short name, name), in order
When `GET K/routes` is sent with the query string in the second column
Then the `routes` array holds, in order, the (id, name) pairs in the third
column.

| Service routes | Query | Output (id, name) |
|---|---|---|
| (`R`,`9`,`Nine`) | *(none)* | (`R`,`Nine`) |
| (`A1`,`1`,`One`), (`A2`,`1`,`One`), (`B`,`2`,`Two`) | *(none)* | (`A2`,`One`), (`B`,`Two`) |
| same | `keepDuplicates=true` | (`A1`,`One (ID=A1)`), (`A2`,`One (ID=A2)`), (`B`,`Two`) |
| (`B`,`2`,`Two`), (`A1`,`1`,`One`), (`A2`,`1`,`One`) | *(none)* | (`B`,`Two`), (`A2`,`One`) |
| same | `keepDuplicates=true` | (`B`,`Two`), (`A1`,`One (ID=A1)`), (`A2`,`One (ID=A2)`), (`A2`,`One`) |
| (`A1`,`1`,`One`), (`B`,`2`,`Two`), (`A2`,`1`,`One`) | *(none)* | (`A1`,`One`), (`B`,`Two`), (`A2`,`One`) |

In every row the body's `agency` value is `WMATA`. The last row of the
`keepDuplicates=true` case with the pair at the end shows the double listing
described in the Quirk under API-121; a reimplementation may omit the final
unrenamed duplicate.

#### AT-API-071 — routes with route specifiers
- Covers: API-120
- Source: derived

Given `ConfigInterface.getRoutes(["2","1"])` returns routes (`B`,`2`,`Two`)
then (`A1`,`1`,`One`) and (`A2`,`1`,`One`)
When `GET K/routes?r=2&r=1` is sent
Then `getRoutes()` without arguments is not called, and `routes` holds
`B`, `A1`, `A2` in that order with their names unchanged (no duplicate
handling).

#### AT-API-072 — routesDetails: which operation is called
- Covers: API-123
- Source: derived

| Query string | Operation called |
|---|---|
| `r=5A` | `getRoute("5A", none, none, none)` |
| `r=5A&d=0&s=2365&tripPattern=TP1` | `getRoute("5A", "0", "2365", "TP1")` |
| `r=5A&r=7Y&d=0` | `getRoutes(["5A","7Y"])` (`d` ignored) |
| *(none)* | `getRoutes([])` |

In every case `getAgencies()` is also called and its first agency's name is
the body's `agency` value.

#### AT-API-073 — Shape pattern type, stop flags
- Covers: API-181
- Source: derived

Given `getRoute("5A", …)` returns a route with one direction (id `0`, title
`North`) holding two stops — `S1` at (38.9, −77.03), name `First`, code 1001,
a UI stop, no path length; `S2` at (38.91, −77.03), name `Second`, no code,
not a UI stop, path length 1112.3456 — and three shapes, all UI shapes, with
the point lists below
When `GET K/routesDetails?r=5A` is sent
Then the `stop` array is
`[{"id":"S1","lat":38.9,"lon":-77.03,"name":"First","code":1001,"pathLength":0.0},{"id":"S2","lat":38.91,"lon":-77.03,"name":"Second","minor":true,"pathLength":1112.3456}]`
and the shapes have the listed `patternType`, and none has a `minor` key.

| Shape points | `patternType` | Reason |
|---|---|---|
| (38.9, −77.03), (38.91, −77.03) | `linear` | ends about 1.1 km apart |
| (38.9, −77.03), (38.91, −77.03), (38.9005, −77.03) | `circular` | ends about 56 m apart (< 200 m) |
| *(no points)* | `linear` | |

#### AT-API-074 — stops
- Covers: API-126, API-182
- Source: derived

Given `ConfigInterface.getStops("5A")` returns two directions: id `0`, title
`North`, with stop `S1` (38.9, −77.03, name `First`, code 1001, UI stop, no
path length); and id `1`, title `South`, with no stops
When `GET K/stops?r=5A` is sent
Then the body is
`{"direction":[{"id":"0","title":"North","stop":[{"id":"S1","lat":38.9,"lon":-77.03,"name":"First","code":1001,"pathLength":0.0}]},{"id":"1","title":"South","stop":[]}]}`.

#### AT-API-075 — block requires serviceId
- Covers: API-128
- Source: derived

Given the standard set-up
When `GET K/block?blockId=SE-08` is sent
Then the status is 400, the content type is `text/plain`, the body is exactly
`Must specify serviceId`, and no service operation is called.

When `GET /api/v1/key/bad-key/agency/wmata/command/block?blockId=SE-08` is
sent
Then the status is 401 (the key is checked first).

#### AT-API-076 — Block documents
- Covers: API-083, API-130, API-131, API-184, API-186
- Source: derived

Given `ConfigInterface.getBlocks("SE-08")` returns one block: configuration
revision 3, ID `SE-08`, service ID `WKDY`, start time 18600 s, end time
90300 s, one trip (ID `T1`, start 41400 s, end 45900 s, direction `0`,
headsign `North`, route ID `5A`, route short name `5A`, service ID `WKDY`,
block ID `SE-08`, a trip pattern with ID `TP1` and two stop paths) and one
route (id `5A`, name `Five A`, short name `5A`, long name `Five A`, type `3`)
When `GET K/blocksTerse?blockId=SE-08` is sent
Then the body is
```json
{"block":[{"configRev":3,"id":"SE-08","serviceId":"WKDY",
  "startTime":"05:10:00","endTime":"25:05:00",
  "trips":[{"id":"T1","startTime":"11:30:00","endTime":"12:45:00",
     "directionId":"0","headsign":"North","routeId":"5A","routeShortName":"5A"}],
  "routes":[{"id":"5A","name":"Five A","shortName":"5A","longName":"Five A","type":"3"}]}]}
```
(18600 s = 05:10:00; 90300 s = 25:05:00; 41400 s = 11:30:00; 45900 s =
12:45:00.)

When `GET K/blocks?blockId=SE-08` is sent
Then `block[0].trips[0]` additionally has `configRev`, `serviceId`, `blockId`,
a `schedule` list and a `tripPattern` object, and that `tripPattern` has **no** `stopPaths` key.

#### AT-API-077 — blockIds, tripIds, serviceIds
- Covers: API-132, API-145, API-156, API-157
- Source: derived

| Request | Operation called | Stub returns | Body |
|---|---|---|---|
| `K/blockIds` | `getBlockIds(none)` | `["B10","B2"]` | `{"ids":["B2","B10"]}` |
| `K/blockIds?serviceId=WKDY` | `getBlockIds("WKDY")` | `[]` | `{"ids":[]}` |
| `K/tripIds` | `getTripIds()` | `["100","99"]` | `{"ids":["99","100"]}` |
| `K/serviceIds` | `getServiceIds()` | `["WKDY","SAT"]` | `{"ids":["SAT","WKDY"]}` |
| `K/currentServiceIds` | `getCurrentServiceIds()` | `["WKDY"]` | `{"ids":["WKDY"]}` |

#### AT-API-078 — Active blocks: parameters and ordering
- Covers: API-134, API-135, API-187
- Source: derived

Given `VehiclesInterface.getActiveBlocks(routes, t)` returns four active
blocks, with (active trip route ID, block ID) = (`5A`,`B2`), (`10`,`B9`),
(`5A`,`B10`), (`10`,`B1`) in that order and no vehicles
When `GET K/activeBlocks` is sent
Then the operation is called with an empty route list and 0, and the `blocks`
array is in the order (`10`,`B1`), (`10`,`B9`), (`5A`,`B10`), (`5A`,`B2`);
each element has `"vehicle":[]` and a `trip` object.

When `GET K/activeBlocks?r=5A&r=10&t=600` is sent
Then the operation is called with `["5A","10"]` and 600.

Given the service returns two blocks, `B2` with an active trip on route `5A` and `B1` with active trip index −1
When `GET K/activeBlocks` is sent
Then the Java system answers 400
And a reimplementation that follows the recommendation under API-134 answers 200 with `B1` first, without a `trip` key, and then `B2`; its `activeBlocksByRoute` contains only `B2`.

#### AT-API-079 — Active blocks grouped by route
- Covers: API-136, API-137, API-138, API-139, API-188
- Source: derived

Given `getActiveBlocks([], 0)` returns four active blocks whose active trips
have (route ID, route short name, route name) = (`X1`,`X`,`Xray`),
(`X1`,`X`,`Xray`), (`Y1`,`Y`,`Yoke`), (`X1`,`X`,`Xray`) and block IDs `B1`,
`B2`, `B3`, `B4`
When `GET K/activeBlocksByRoute` is sent
Then `routes` has three elements:
`{"id":"X1","shortName":"X","name":"Xray","block":[B1, B2]}`,
`{"id":"Y1","shortName":"Y","name":"Yoke","block":[B3]}`,
`{"id":"X1","shortName":"X","name":"Xray","block":[B4]}`
(where `Bn` stands for the ActiveBlock with that ID).

And the other three commands call these operations:

| Request | Operation called |
|---|---|
| `K/activeBlocksByRouteWithoutVehicles?r=5A&t=60` | `getActiveBlocksWithoutVehicles(["5A"], 60)` |
| `K/activeBlockByRouteWithVehicles?r=5A&t=60` | `getActiveBlocksAndVehiclesByRouteId("5A", 60)` |
| `K/activeBlockByRouteNameWithVehicles?r=Xray` | `getActiveBlocksAndVehiclesByRouteName("Xray", 0)` |

With each returning an empty list, the body is `{"routes":[]}`.

#### AT-API-080 — vehicleAdherenceSummary
- Covers: API-140, API-141, API-189
- Source: derived

Given `VehiclesInterface.getVehiclesForBlocks()` returns seven vehicles with
real-time schedule adherence +61000, +60001, +60000, 0, −60000, −61000 ms and
one with none, and `getNumActiveBlocks(none, 0)` returns 9
When `GET K/vehicleAdherenceSummary?allowableEarlySec=60&allowableLateSec=60`
is sent
Then the body is `{"late":1,"ontime":3,"early":2,"nodata":1,"blocks":9}`
(+61000 and +60001 exceed 60000 → early; −61000 → late; +60000, 0 and −60000
are not strictly beyond the limits → on time).

When `GET K/vehicleAdherenceSummary` is sent (limits 0)
Then the body is `{"late":2,"ontime":1,"early":3,"nodata":1,"blocks":9}`.

When `GET K/vehicleAdherenceSummary?t=300` is sent
Then `getNumActiveBlocks(none, 300)` is called.

#### AT-API-081 — trip and tripWithTravelTimes
- Covers: API-142, API-143, API-144, API-183, API-185
- Source: derived

Given `ConfigInterface.getTrip("T1")` returns a trip with configuration
revision 3, ID `T1`, start 41400 s, end 45900 s, a trip pattern `TP1` with one
stop path (ID `P1`, stop `S2`, sequence 2, length 1112.3456 m, not a layover,
wait or schedule-adherence stop, break time 0, two points), a schedule of two
stops (`S1`: no arrival, departure 41400 s; `S2`: arrival 45900 s, no
departure), and travel times (configuration revision 3, travel-time revision
7, trip pattern `TP1`, created for trip `T1`) with one stop-path entry: index
0, stop path `P1`, segment length 100.0 m, stop time 20000 ms, total travel
time 17000 ms, how-set `AVL`, and three segments of 10000, 7000 and 0 ms
When `GET K/trip?tripId=T1` is sent
Then the body has no `type` key and no `travelTimes` key;
`tripPattern.stopPaths` is an array of one object containing
`"stopPathId":"P1"`, `"stopId":"S2"`, `"gtfsStopSeq":2`, `"pathLength":1112.3`
and a `locations` array of two objects, and has no `layoverStop`, `waitStop`,
`scheduleAdherenceStop` or `breakTime` key; and `schedule` is
`[{"departureTime":"11:30:00","stopId":"S1"},{"arrivalTime":"12:45:00","stopId":"S2"}]`.

When `GET K/tripWithTravelTimes?tripId=T1` is sent
Then the body additionally has `"type":"apiTripWithTravelTimes"` and
```json
"travelTimes":{"configRev":3,"travelTimeRev":7,"tripPatternId":"TP1",
  "tripCreatedForId":"T1","travelTimesForStopPath":[
   {"stopPathIndex":0,"stopPathId":"P1","travelTimeSegmentLength":100.0,
    "stopTimeMsec":20000,"totalTravelTimeMsec":17000,"howSet":"AVL",
    "travelTimesForSegment":[
      {"segmentIndex":0,"segmentTimeMsec":10000,"speedInMph":22.4,
       "speedInKph":36.0,"speedInMetersPerSec":10.0},
      {"segmentIndex":1,"segmentTimeMsec":7000,"speedInMph":32.0,
       "speedInKph":51.4,"speedInMetersPerSec":14.3},
      {"segmentIndex":2,"segmentTimeMsec":0}]}]}
```
Arithmetic: segment 0: 100 × 1000 ÷ 10000 = 10.0 m/s; 10 ÷ 0.44704 = 22.369 →
22.4 mph; 10 ÷ 0.277778 = 36.000 → 36.0 km/h. Segment 1: 100 × 1000 ÷ 7000 =
14.2857 m/s → 14.3; ÷ 0.44704 = 31.956 → 32.0 mph; ÷ 0.277778 = 51.428 → 51.4
km/h. Segment 2 has zero time, so the three speeds are omitted.

#### AT-API-082 — tripPatterns
- Covers: API-146, API-190
- Source: derived

Given `ConfigInterface.getTripPatterns("5A")` returns one trip pattern with
configuration revision 3, ID `TP1`, route ID `5A`, extent (38.9, −77.04) to
(38.91, −77.03), and one stop path as in AT-API-081
When `GET K/tripPatterns?r=5A` is sent
Then the body is an object with the single key `tripPatterns`, an array of
one object containing `"configRev":3`, `"id":"TP1"`, `"routeId":"5A"`,
`"extent":{"minLat":38.9,"minLon":-77.04,"maxLat":38.91,"maxLon":-77.03}` and
a `stopPaths` array of length 1.

Given `getTripPatterns("99")` returns nothing
When `GET K/tripPatterns?r=99` is sent
Then the status is 400.

#### AT-API-083 — Schedule with stops as rows
- Covers: API-148, API-149, API-191
- Source: derived

Given `ConfigInterface.getSchedules("5A")` returns one schedule — service ID
`WKDY`, service name `Weekday`, direction `0`, route ID `5A`, route name
`Five A` — with two trips: `T1` (headsign `North`, block `B1`) with stop
entries (`S1`, `First`, 41400 s), (`S2`, `Second`, 44400 s); and `T2`
(headsign `North`, block `B2`) with stop entries (`S1`, `First`, 43200 s),
(`S2`, `Second`, no time)
When `GET K/scheduleVertStops?r=5A` is sent
Then the body is
```json
{"routeId":"5A","routeName":"Five A","schedule":[
 {"serviceId":"WKDY","serviceName":"Weekday","directionId":"0","routeId":"5A",
  "routeName":"Five A",
  "trip":[{"tripId":"T1","tripHeadsign":"North","blockId":"B1"},
          {"tripId":"T2","tripHeadsign":"North","blockId":"B2"}],
  "timesForStop":[
   {"stopId":"S1","stopName":"First",
    "time":[{"timeStr":"11:30","timeSecs":41400},{"timeStr":"12:00","timeSecs":43200}]},
   {"stopId":"S2","stopName":"Second",
    "time":[{"timeStr":"12:20","timeSecs":44400},{}]}]}]}
```

#### AT-API-084 — Schedule with trips as rows
- Covers: API-150, API-151, API-192
- Source: derived

Given the set-up of AT-API-083
When `GET K/scheduleHorizStops?r=5A` is sent
Then the body is
```json
{"routeId":"5A","routeName":"Five A","schedule":[
 {"serviceId":"WKDY","serviceName":"Weekday","directionId":"0","routeId":"5A",
  "routeName":"Five A",
  "stop":[{"stopId":"S1","stopName":"First"},{"stopId":"S2","stopName":"Second"}],
  "timesForTrip":[
   {"tripId":"T1","tripHeadsign":"North","blockId":"B1",
    "time":[{"timeStr":"11:30","timeSecs":41400},{"timeStr":"12:20","timeSecs":44400}]},
   {"tripId":"T2","tripHeadsign":"North","blockId":"B2",
    "time":[{"timeStr":"12:00","timeSecs":43200},{}]}]}]}
```

Given `getSchedules("99")` returns nothing
When `GET K/scheduleHorizStops?r=99` or `GET K/scheduleVertStops?r=99` is sent
Then the status is 400.

### 6.8 Agencies, calendars, status

#### AT-API-090 — agencyGroup and the time-zone offset
- Covers: API-152, API-193
- Source: derived

Given `ConfigInterface.getAgencies()` returns one agency: GTFS ID `1`, name
`WMATA`, URL `http://www.wmata.com`, time zone `America/New_York`, language
`en`, no phone, no fare URL, configuration revision 3, extent (38.75, −77.45)
to (39.12, −76.86); and the API server's clock reads 1466437800000 ms
(2016-06-20, daylight time)
When `GET K/agencyGroup` is sent
Then the body is
```json
{"agency":[{"agencyId":"wmata","id":"1","name":"WMATA","url":"http://www.wmata.com",
  "timezone":"America/New_York","timezoneOffsetMinutes":240,"lang":"en","configRev":3,
  "extent":{"minLat":38.75,"minLon":-77.45,"maxLat":39.12,"maxLon":-76.86}}]}
```

And `timezoneOffsetMinutes` for other zones and instants is:

| Time zone | Clock (epoch ms) | `timezoneOffsetMinutes` |
|---|---|---|
| `America/New_York` | 1466437800000 | 240 |
| `America/New_York` | 1452000000000 | 300 |
| `America/Los_Angeles` | 1466437800000 | 420 |
| `Asia/Kolkata` | 1466437800000 | −330 |
| `UTC` | 1466437800000 | 0 |

#### AT-API-091 — Calendars
- Covers: API-154, API-155, API-194
- Source: derived

Given `ConfigInterface.getCurrentCalendars()` returns one calendar with
service ID `WKDY`, Monday to Friday true, Saturday and Sunday false, start
date string `06-01-2016`, end date string `12-31-2016`, and
`getAllCalendars()` returns an empty list
When `GET K/currentCalendars` is sent
Then the body is
`{"calendars":[{"serviceId":"WKDY","monday":true,"tuesday":true,"wednesday":true,"thursday":true,"friday":true,"saturday":false,"sunday":false,"startDate":"06-01-2016","endDate":"12-31-2016"}]}`.

When `GET K/allCalendars` is sent
Then the body is `{"calendars":[]}`.

#### AT-API-092 — rmiStatus
- Covers: API-159, API-196
- Source: derived

Given a freshly started API server that has made no service calls
When `GET K/rmiStatus` is sent
Then the status is 200, the body is `{"agency":[]}`, and no service operation
is called.

Given the server has since completed exactly two service calls to `wmata`
and none is in flight
When `GET K/rmiStatus` is sent
Then the body is
`{"agency":[{"id":"wmata","rmiCallsInProcess":0,"rmiTotalCalls":2}]}`.

#### AT-API-093 — currentServerTime failure modes
- Covers: API-064, API-065, API-160
- Source: derived

Given the standard set-up and
`ServerStatusInterface.getCurrentServerTime()` fails
When `GET K/currentServerTime` is sent
Then the status is 500 (API-160). The body and `Content-Type` are
not normative, and the body does not contain a stack trace (API-065; this last
clause is a test of the reimplementation).

When `GET K/currentServerTime?format=foo` is sent with a working stub
Then the status is 400 and the body is the API-010 format message (not
`HTTP 400 Bad Request`).

#### AT-API-094 — agencies across all registered agencies
- Covers: API-047, API-162, API-193
- Source: derived

Given `test-key` is valid; web agencies `a` (display name `Metro`), `b`
(`Zeta Transit`) and `c` are registered; `a`'s Core returns two GTFS agencies
with IDs `1` and `2`; `b`'s Core returns one with ID `9`; and no service
interface can be obtained for `c`
When `GET /api/v1/key/test-key/command/agencies` is sent
Then the status is 200 and the `agency` array has exactly three elements with
(`agencyId`, `id`) = (`a`,`1`), (`a`,`2`), (`b`,`9`) in that order; `c` is
absent.

Given instead that `b`'s `getAgencies()` call fails with a transport error
whose message is `down`
Then the status is 400 and the body is `down`.

When `GET /api/v1/key/test-key/command/agencies?format=foo` is sent (first
set-up)
Then the status is 400, the content type is `text/plain`, and the body is
exactly `Format "format=foo" from query string not valid. Format must be "json" or "xml"`
(the specific message, not `HTTP 400 Bad Request` and not a 500).

#### AT-API-095 — Nearby-agency test
- Covers: API-165
- Source: derived

Given an agency whose extent is minLat 38.8, maxLat 39.0, minLon −77.5,
maxLon −77.0
Then the agency is nearby or not as listed.

| lat | lon | Distance (m) | Nearby | Arithmetic |
|---|---|---|---|---|
| 39.01 | −77.2 | 1500 | yes | dLat = 1500 ÷ 110996.45 = 0.013514; 39.01 − 0.013514 = 38.996486 ≤ 39.0 |
| 39.02 | −77.2 | 1500 | no | 39.02 − 0.013514 = 39.006486 > 39.0 |
| 38.9 | −76.985 | 1500 | yes | dLon = 1500 ÷ (110996.45 × cos 38.9°) = 0.017365; −76.985 − 0.017365 = −77.002365 ≤ −77.0 |
| 38.9 | −76.98 | 1500 | no | −76.98 − 0.017365 = −76.997365 > −77.0 |
| 38.9 | −77.53 | 2000 | no | dLon = 0.023153; −77.53 + 0.023153 = −77.506847 < −77.5 |
| 38.78 | −77.52 | 2000 | no | dLat = 0.018019; 38.78 + 0.018019 = 38.798019 < 38.8 |
| 38.9 | −77.2 | 0 | yes | inside the extent |

#### AT-API-096 — predictionsByLoc across all agencies
- Covers: API-164, API-179
- Source: derived

Given `test-key` is valid; web agency `a` (display name `Metro`) has extent
38.8–39.0 / −77.5–−77.0 and web agency `b` has extent 40.0–41.0 / −75.0–−74.0;
and `a`'s `PredictionsInterface.get(location (38.9, −77.2), 1500.0, 3)`
returns an empty list
When
`GET /api/v1/key/test-key/command/predictionsByLoc?lat=38.9&lon=-77.2` is sent
Then `b`'s predictions service is not called and the body is
`{"agencies":[{"agencyId":"a","agencyName":"Metro","predictions":[{}]}]}`.

When `…/predictionsByLoc?lat=10&lon=10` is sent
Then no predictions service is called and the body is `{"agencies":[]}`.

When `…/predictionsByLoc?lat=38.9&lon=-77.2&maxDistance=2000.5` is sent
Then the status is 400 and the body is
`Maximum maxDistance parameter is 2000.0m but 2000.5m was specified in the request.`

#### AT-API-097 — OpenAPI document
- Covers: API-200, API-201, API-202
- Source: derived

When `GET /api/doc/openapi.json` is sent
Then the status is 200 and the body is a JSON OpenAPI 3 document in which
`info.version` is `1.0`; `info.title` is `TrasnsitClockAPI` (or
`TransitClockAPI` if the reimplementation corrects the spelling);
`servers[0].url` is `/api/v1`; `paths` contains
`/key/{key}/agency/{agency}/command/predictions` and
`/key/{key}/command/agencies`, each with a `get` operation; and the
`predictions` operation has the tag `prediction`.

When `GET /api/doc/openapi.yaml` is sent
Then the status is 200 and the body is the same document in YAML (in the Java
system with `Content-Type: application/yaml`, beginning `openapi: 3.0.1`).

When `GET /api/v1/openapi.json` is sent
Then the status is 404.

#### AT-API-098 — Framework-generated error responses
- Covers: API-003, API-014, API-063, API-064, API-065, API-071
- Source: derived; the Java column was recorded by running the packaged web
  application in an embedded Tomcat 10.1

Given the standard set-up
When each request is sent
Then the status is as listed; the response carries exactly one
`Access-Control-Allow-Origin: *` header; and the body contains no stack trace
(no line of the form `at <package>.<Class>.<method>(…)`) and no Java class
name. The `Content-Type` and the body text are otherwise not asserted.

| Request | Status | Java + Tomcat response, for information |
|---|---|---|
| `GET K/noSuchCommand` | 404 | `text/html;charset=utf-8`, page titled `HTTP Status 404 – Not Found` |
| `GET K/predictions?s=1&numPreds=abc` | 404 | the same page |
| `POST K/vehicleIds` | 405 | page titled `HTTP Status 405 – Method Not Allowed` |
| `GET K/vehicleIds` with `Accept: text/html` | 406 | page titled `HTTP Status 406 – Not Acceptable` |
| `GET K/vehicleIds?format=human` | 500 (API-012; a reimplementation may answer 400) | page titled `HTTP Status 500 – Internal Server Error`, type `Status Report` |
| `GET K/triparrivaldeparturecachedata?tripId=x&date=09-03-2016` | 400 | page titled `HTTP Status 400 – Bad Request` |
| `GET K/currentServerTime` with the service call failing | 500 | page titled `HTTP Status 500 – Internal Server Error`; the clause on the body is a test of the reimplementation |

## 7. Open questions

1. **Unverified** — `vehicleLocation` and `schAdhStr` are formatted with the
   JVM's default locale. Under a locale whose decimal separator is a comma
   the Java output would be `[38,96001, -77,44749]` and `45,0 sec (early)`.
   This section specifies `.`; a reimplementation MUST always use `.`.
2. **Unverified** — The container-generated error pages of API-065 and the
   header counts of API-014 were observed with the packaged web application
   in an embedded Tomcat 10.1; the Docker image runs Tomcat 11, which was not
   run. Nothing normative depends on the difference: the page is not part of
   the contract.
3. XML support (section 3.4 quirk): the project owner should decide whether
   XML is part of the contract for the reimplementation, given that it fails
   in the current packaged build but is asserted by unit tests and documented
   in the README.
4. Wire-compatibility quirks that need a decision from client owners before
   being fixed: `lateAndSubsequentTripSoMarkAsUncertain` always `true`
   (API-178); `"predictions":[{}]` for no predictions (API-113); string-typed
   `isDeparture`, `affectedByLayover`, `passengerCount` (API-178); the
   `"type":"apiTripWithTravelTimes"` key (API-144); the masked 400 bodies
   (API-061); 404 for malformed numbers (API-063); the `routes` duplicate handling (API-121);
   `freqStartTime` and `headway` in milliseconds where every other time of
   the document is in seconds (API-174).
5. Rate limiting (API-055) and API-call logging (API-056) are both absent in
   the Java system despite configuration parameters and a filter that
   suggest otherwise. Whether the reimplementation should add them is a
   product decision.
6. The China GPS offset (API-082) is applied to every agency inside a large
   rectangle of Asia with no switch. Confirm whether any deployment depends
   on it before porting it.
7. Design decisions this section leaves to the reimplementation, each of
    which MUST be written down once taken: what an agency ID without a
    directory entry resolves to (API-046); the body format of
    framework-generated error responses (API-065); and whether the time zone
    of API-026 is the process's local zone or an explicit setting.
