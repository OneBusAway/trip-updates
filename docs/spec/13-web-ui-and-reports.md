# 13 — Web UI and reports

> **Tie-breaker.** Where this section and the Java code disagree, the Java code
> decides, except where the section states a departure on purpose. See
> [00-conventions.md](00-conventions.md#the-tie-breaker-the-java-decides).

## 1. Scope

This section specifies the operator-facing web application: every page it
serves, where each page gets its data, the SQL-backed historical reports, the
status and dashboard pages, the live maps, the synoptic (line diagram) view,
and the cross-cutting behavior of the web tier (agency selection, request
filters, error handling, front-end asset build).

It was derived from:

- `transitclockWebapp/src/main/java/org/transitclock/` — `reports/*`,
  `web/api/*`, `utils/web/*`, `xssfilter/XSSFilter.java`.
- `transitclockWebapp/src/main/webapp/**` — the JSP pages, tag files,
  `WEB-INF/web.xml`, and the JavaScript and CSS they load.
- `transitclockWebapp/frontend/**`, `package.json`, `vite.config.js`,
  `pom.xml`, `README.md`, `src/main/resources/**`, `src/test/**`.
- `transitclock/src/main/java/org/transitclock/web/` —
  `ReadConfigListener.java`, `WebConfigParams.java`.
- The read-only use of `db/webstructs/WebAgency.java` and
  `db/GenericQuery.java` / `db/GenericCsvQuery.java` by the pages.

Left to other sections:

- The REST API the pages call (`/api/v1/key/<key>/agency/<agencyId>/command/...`):
  see `11-rest-api.md` and `12-realtime-feeds-and-commands.md`. This section
  names the endpoint and the parameters each page sends, and the response
  fields each page reads, but does not define the endpoints.
- Table and column definitions (`AvlReports`, `ArrivalsDepartures`,
  `PredictionAccuracy`, `VehicleEvents`, `Routes`, `Stops`, `WebAgencies`,
  `ApiKeys`): see `01-domain-model-and-schema.md`.
- The configuration framework and the complete parameter catalogue: see
  `02-configuration-and-runtime.md`.
- The server-status monitors whose results the status page shows: see
  `14-operations-and-tooling.md`.

Every requirement in this section is tier **Extended**, except WEB-220,
which documents dead pages and is tier **Legacy**. A reimplementation that
only produces prediction feeds can omit the whole section.

A Go port will not use JSP. The requirements therefore say what each page
shows, what the user can do on it, and where the data comes from. Markup,
CSS class names and JavaScript structure are not normative. The JSON and CSV
bodies returned by the data endpoints, and the SQL semantics behind them, are
normative because the page scripts and saved bookmarks depend on them.

## 2. Concepts

- **Web application** — the WAR built by the `transitclockWebapp` module
  (final name `web.war`, so its context path is `/web` in the stock
  deployment). Paths in this section are relative to that context root unless
  they start with `/api/`.
- **REST API** — the separate application specified in `11-rest-api.md`,
  reached by the browser at the absolute path
  `/api/v1/key/<apiKey>/agency/<agencyId>/command/<name>`. The browser calls it
  directly; the web application server does not proxy it. In this section
  `{api}` stands for `/api/v1/key/<apiKey>/agency/<a>` and `{apiAll}` for
  `/api/v1/key/<apiKey>`.
- **Agency parameter `a`** — the query parameter that selects the agency for
  a page. Almost every page requires it. Its value is an agency identifier
  that is a key of the `WebAgencies` table.
- **Web agency** — a row of the `WebAgencies` table (class `WebAgency`). It
  records, for one agency, the host of its Core process and the type, host,
  name, user and encrypted password of its database. The table lives in the
  *web database*, the database named by `transitclock.db.dbName` in the web
  application's configuration.
- **Agency database** — the database a web agency row points at, holding
  that agency's `AvlReports`, `ArrivalsDepartures`, `PredictionAccuracy` and
  related tables. The reports query it.
- **Page** — a URL that returns HTML for a person.
- **Data endpoint** — a URL inside the web application that returns JSON or
  CSV for a page script (for example `reports/avlJsonData.jsp`). Data
  endpoints run SQL against the agency database. They are distinct from the
  REST API.
- **Params page** — a page that shows only a form. Submitting it sends the
  form fields to a *chart page* or *report page*, which in turn fetches a
  data endpoint with the same fields.
- **Schedule adherence** — the difference between when a vehicle actually
  arrived at or departed a stop (`ArrivalsDepartures.time`) and when the
  schedule said it should (`ArrivalsDepartures.scheduledTime`). The sign
  convention differs between sources and is stated wherever it is used.
- **Prediction length** — `predictedTime - predictionReadTime` of a
  `PredictionAccuracy` row: how far ahead the prediction was made.
- **Prediction accuracy** — `predictionAccuracyMsecs` of a
  `PredictionAccuracy` row. A positive value means the vehicle arrived later
  than predicted.
- **Google DataTable JSON** — the `{"cols": [...], "rows": [...]}` structure
  accepted by `google.visualization.DataTable`. Several data endpoints return
  it; its exact form is WEB-087.
- **Synoptic** — a schematic diagram of one route drawn as a straight line
  (or a rectangle for loop routes) with stops and vehicles placed along it in
  proportion to distance travelled.

## 3. Requirements

### 3.1 Application shape and request pipeline

**[WEB-001]** (Extended) The web application MUST serve HTML pages and data
endpoints under one context root, and MUST serve its compiled stylesheet at
`dist/tailwind.css` under that root. The request for the context root itself
MUST return the welcome page (WEB-050).
*Source: `transitclockWebapp/src/main/webapp/WEB-INF/web.xml` `<welcome-file-list>`; `transitclockWebapp/pom.xml` `maven-war-plugin`.*

**[WEB-002]** (Extended) At start-up the web application MUST read the
configuration file named by the JVM system property
`transitclock.configFiles` (one file name, not a list; RUN-010; the servlet
context parameter `transitime_config_file_location` is set to
`${transitclock.configFiles}`) and apply it through the configuration
framework before serving requests. A failure to read the file is printed to
standard error and does not stop start-up.
*Source: `transitclock` `web/ReadConfigListener.java` `contextInitialized()`; `web.xml` `<context-param>`.*

> **Porting note.** In Go this is ordinary process configuration read at
> start. The context-parameter indirection exists only because a servlet
> container, not the application, owns `main`.

**[WEB-003]** (Extended) Every HTML response MUST default to content type
`text/html; charset=UTF-8`.
*Source: `web.xml` `<jsp-property-group>` `<default-content-type>`.*

**[WEB-004]** (Extended) Every request MUST pass through two filters, in this
order: the parameter-escaping filter (WEB-005) and the logging filter
(WEB-007). Both apply to every URL of the application.
*Source: `web.xml` `<filter-mapping>` for `XSSFilter` and `WebLoggingFilter`.*

**[WEB-005]** (Extended) The parameter-escaping filter MUST make
single-valued parameter reads return HTML-escaped values. Specifically, when
server-side code reads one parameter by name, or reads the whole parameter
map, each value MUST have these substitutions applied: `&` → `&amp;`,
`<` → `&lt;`, `>` → `&gt;`, `"` → `&quot;`, and every character that has an
HTML 4 named entity (the ISO-8859-1 range U+00A0–U+00FF and the HTML 4
extended set, for example `é` → `&eacute;`) → that named entity. The
apostrophe `'` MUST NOT be changed. A parameter that is absent stays absent.
No pattern is removed or rejected: the filter only escapes.
*Source: `xssfilter/XSSFilter.java` `FilteredRequest.getParameter()`, `getParameterMap()`; Apache Commons Lang (`org.apache.commons.lang3`) `StringEscapeUtils.escapeHtml4`.*

> **Porting note.** The filter covers the two read paths named above. A port
> escapes at output instead (WEB-006) and does not need the filter.

> **Quirk.** Because escaping happens on input, a legitimate value that
> contains `&`, `<`, `>`, `"` or an accented letter reaches SQL in its
> escaped form. A route whose short name is `A&B` is looked up as
> `A&amp;B` wherever the single-value path is used, and finds nothing. A
> port MAY fix this by escaping on output instead.

**[WEB-006]** (Extended) A reimplementation MUST prevent request parameters
from being interpreted as markup or script when they are echoed into a page,
and SHOULD do so by context-aware escaping at output (HTML body, HTML
attribute, JavaScript string, URL) rather than by rewriting input.
*Source: derived from `XSSFilter.java` and from the places listed in WEB-008.*

**[WEB-007]** (Extended) The logging filter MUST pass each request through
unchanged. When request handling throws any error, the filter MUST log it at
error level with the text `Filter caught exception: ` and the stack trace,
and then let the error propagate so that the server's default error response
(HTTP 500) is produced.
*Source: `utils/web/WebLoggingFilter.java` `doFilter()`.*

**[WEB-008]** (Extended) Chart and report pages MUST forward the request
parameters they were opened with to their data endpoint. The Java does this
by rendering the parameters into the page script in one of two forms:

1. *AJAX data string*: for each parameter, `name:["v1", "v2"]`, joined with
   `, ` (comma and space). Names are written without quotes. Values are the
   escaped values of WEB-005 wrapped in double quotes. Example: `a:["1"], r:["5A"], numDays:["1"]`.
2. *Query string*: for each parameter, `name=v1,v2`, joined with `&`.
   Multiple values of one parameter are joined with `,`. Nothing is
   URL-encoded.

*Source: `utils/web/WebUtils.java` `getAjaxDataString()`, `getQueryParamsString()`.*

> **Security note.** Parameter order follows the servlet container's
> parameter map and is not specified. A port MUST forward the same names and
> values, and MUST serialize both with a JSON encoder or a URL encoder, as the
> place they are written to requires.

**[WEB-009]** (Extended) The web application has no error-page mapping. An
unhandled error MUST produce the server's default error response. The page
`error/messageOnlyError.jsp`, which prints the servlet error message as
plain text, exists but nothing routes to it.
*Source: `web.xml` (no `<error-page>`); `webapp/error/messageOnlyError.jsp`.*

### 3.2 Authentication, authorization and the API key

**[WEB-010]** (Extended) The web application defines no users, roles or login
page of its own; who can reach it is a matter for the deployment. The
disk-space JSON resource of WEB-240 requires an API key. A port MUST either
authenticate its users or be deployed where only trusted users can reach it.
*Source: `web.xml` (no `<security-constraint>`, no `<login-config>`); `web/api/DbDiskSpaceResource.java`.*

> **Security note.** A port SHOULD authenticate. There is no access policy to
> carry over: decide with the owner who may see which agency and who may issue
> commands.

**[WEB-011]** (Extended) The web application MUST read one REST API key from
the JVM system property `transitclock.apikey`. The page scripts build API URLs
from three script globals that the shared page header defines:

| Global | Value |
|---|---|
| `apiKey` | the key |
| `apiUrlPrefixAllAgencies` | `/api/v1/key/<key>` |
| `apiUrlPrefix` | `/api/v1/key/<key>/agency/<value of a>` |

When the property is unset or empty, rendering the page MUST fail with the
error `System property 'transitclock.apikey' is not set. Start the JVM with
-Dtransitclock.apikey=<key> before serving the webapp.` (an HTTP 500).
When the request has no `a` parameter the third global ends in
`/agency/null`.
*Source: `webapp/template/includes.jsp`.*

> **Security note.** A port SHOULD keep the key on the server and proxy REST
> calls, or issue per-session keys.

**[WEB-012]** (Extended) The REST API MUST be reachable from the browser on
the same origin as the web application at `/api/v1/...`, because pages build
API URLs as absolute paths without a host.
*Source: `template/includes.jsp`; `webapp/maps/javascript/map.js` `showRoute()`.*

### 3.3 Agencies and agency selection

**[WEB-015]** (Extended) The set of agencies the web application knows is
the set of rows in `WebAgencies` in the web database. The list MUST be read
with a query equivalent to `SELECT * FROM WebAgencies`, cached in memory,
and re-read when the cached copy is older than a caller-supplied age:

| Use | Re-read when cache is older than |
|---|---|
| Sidebar agency list (WEB-020) | 5 minutes |
| Opening a report database connection (WEB-080), except as in the next row | 1 hour |
| Looking up one agency by identifier elsewhere, and opening the connection of the range and interval reports (WEB-141) | never (Java: 2³¹ − 1 ms, about 24.8 days) |

In the last two rows, if the identifier is not in the cache and the cache is
older than 1 minute, the list MUST be re-read once and looked up again.

*Source: `transitclock` `db/webstructs/WebAgency.java` `getMapFromDb()`, `updateCacheIfShould()`, `getCachedOrderedListOfWebAgencies()`, `getCachedWebAgency()`; `db/GenericQuery.java` constructor.*

**[WEB-016]** (Extended) The ordered agency list MUST be sorted by agency
name, compared as case-sensitive strings in code-point order. The agency
name is obtained from the agency's Core process through the configuration
service interface (see `10-service-interfaces.md`); when the Core returns
no agency the agency identifier is used as the name. A name, once
obtained or defaulted, is kept until the agency list is next re-read
(WEB-015), and the list is re-sorted only then.
*Source: `WebAgency.java` `getAgencyName()`, `getCachedOrderedListOfWebAgencies()`.*

> **Quirk.** The sorted list is rebuilt only when the sidebar's own
> five-minute check is the one that triggers the re-read (or when no list
> has been built yet). A re-read triggered by another lookup of WEB-015 (the
> one-hour check, or the re-read for an unknown identifier) refreshes the
> cached set and resets its age, but leaves the sorted list as it was; the
> sidebar then keeps showing the old list until the cached set is again more
> than five minutes old. A port SHOULD rebuild the sorted list whenever the
> set is re-read.

> **Unverified.** How long a name lookup against an unreachable Core blocks
> the first page render after each re-read.

**[WEB-017]** (Extended) A page selects its agency only through the `a`
parameter. There is no session, cookie or default agency. The pages listed
below MUST, when `a` is absent or empty, respond with HTTP 200 and the plain
text body `You must specify agency in query string (e.g. ?a=mbta)` and
nothing else: `dashboard/index.jsp`, `status/activeBlocks.jsp`,
`status/serverStatus.jsp`, `status/dbDiskSpace.jsp`, `reports/index.jsp`,
`reports/apiCalls/index.jsp`, `reports/lastAvlReport.jsp`,
`reports/vehicleEventReport.jsp`, `reports/scheduleHorizStopsReport.jsp`,
`reports/scheduleVertStopsReport.jsp`.
*Source: the named JSPs, first scriptlet of each.*

**[WEB-018]** (Extended) `reports/vehicleEventReport.jsp` MUST additionally,
when `v` is absent or empty, respond with the plain text body
`You must specify vehicle in query string (e.g. ?v=1234)`.
*Source: `webapp/reports/vehicleEventReport.jsp`.*

> **Quirk.** Pages not listed in WEB-017 do not check `a`, except the three
> `reports/predAccuracy*Chart.jsp` pages, which answer HTTP 400. With `a`
> missing, the others' API calls go to `/agency/null/...` and their data
> endpoints fail with a null-pointer error (HTTP 500) or the endpoint's own
> message. A port SHOULD return the WEB-017 message, with HTTP 400, from
> every agency-scoped page that WEB-017 does not list (the listed pages keep
> HTTP 200).

> **Quirk.** An `a` value that is not a known agency makes
> `SqlUtils.timeRangeClause()` and the database-connection code dereference
> a null agency. `dashboard/index.jsp`, `status/serverStatus.jsp` and the
> `reports/predAccuracy*Chart.jsp` pages answer HTTP 400 instead. A port
> SHOULD answer HTTP 404 or 400 everywhere.

### 3.4 Page frame and navigation

**[WEB-020]** (Extended) Every page MUST be rendered inside a common frame. The
data endpoints and plain-text responses are not pages and have none, and
neither do the three dead files `map/map.jsp`, `map/testMap.html` and
`error/messageOnlyError.jsp` (WEB-030). The frame has:

1. A header bar. Its brand link goes to the context root. When `a` equals
   the identifier of an active web agency the header shows that agency's
   name in upper case followed by `The Transit Clock`; otherwise it shows
   only `The Transit Clock`. The header also shows `Live · ` and the
   browser's local wall-clock time as `hh:mm:ss AM/PM`, updated every
   1000 ms.
2. A left navigation sidebar (WEB-021).
3. The page body. The map pages (WEB-200, the schedule adherence map, the
   smartphone map, the historical AVL map), the synoptic page and the pages
   with a second sidebar fill the body area to its edges. Every other page
   has padding around the body.

*Source: `webapp/WEB-INF/tags/layout.tag` (`bare="true"` leaves out only the padding).*

**[WEB-021]** (Extended) The sidebar MUST list every web agency whose
`active` flag is true, in the order of WEB-016, and for each one show the
agency name as a heading followed by these links, each carrying
`?a=<agencyId>`:

| Label | Target |
|---|---|
| Dashboard | `dashboard/index.jsp?a=<id>` |
| Maps › Map for Selected Route | `maps/map.jsp?a=<id>&verbose=true` |
| Maps › Map Including Unassigned Vehicles | `maps/map.jsp?a=<id>&verbose=true&showUnassignedVehicles=true` |
| Maps › Schedule Adherence Map | `maps/schAdhMap.jsp?a=<id>` |
| Reports | `reports/index.jsp?a=<id>` |
| Api | `reports/apiCalls/index.jsp?a=<id>` |
| Status › Active Blocks | `status/activeBlocks.jsp?a=<id>` |
| Status › Server Status | `status/serverStatus.jsp?a=<id>` |
| Status › Database Disk Space Utilization | `status/dbDiskSpace.jsp?a=<id>` |
| Operations › Synoptic | `synoptic/index.jsp?a=<id>` |

The link for the page being viewed, under the agency named by `a`, MUST be
marked as current. `Reports` is current on every page under `reports/` except
`reports/apiCalls/`, and `Api` on every page under `reports/apiCalls/`. On
`maps/map.jsp`, `Map Including Unassigned Vehicles` is current when
`showUnassignedVehicles` is `true`, and otherwise `Map for Selected Route`. The Maps group is a disclosure that starts open when one
of its links is current. Inactive agencies are not listed.
*Source: `layout.tag`.*

> **Quirk.** The agency identifier is written into these links without URL
> encoding. A port MUST encode it.

**[WEB-022]** (Extended) On viewports narrower than 768 CSS pixels the
sidebar MUST be hidden behind a toggle button and open as a drawer over a
backdrop. Clicking the backdrop or pressing Escape closes it, and keyboard
focus is kept inside the drawer while it is open.
*Source: `layout.tag` inline script.*

**[WEB-023]** (Extended) The reports index (`reports/index.jsp`), the route
performance page (`reports/routePerformanceTable.jsp`) and every parameter form
directly under `reports/` (the `*Params.jsp` pages) MUST show a second sidebar
titled `Reports`. The result pages (charts, tables and `reports/avlMap.jsp`) do
not show it. It has these groups and links, each linking to
`reports/<file>?a=<a>` with `a` URL-encoded:

| Group | Label | File |
|---|---|---|
| Prediction Accuracy | Prediction Accuracy Range Chart | `predAccuracyRangeParams.jsp` |
| | Prediction Accuracy Interval Chart | `predAccuracyIntervalsParams.jsp` |
| | Prediction Accuracy Scatter Plot | `predAccuracyScatterParams.jsp` |
| | Prediction Accuracy CSV Download | `predAccuracyCsvParams.jsp` |
| | Route Performance Table | `routePerformanceTable.jsp` |
| AVL Reports | AVL Data in Map | `avlMap.jsp` |
| | AVL Data in Map (parameters page) | `avlMapParams.jsp` |
| | Last GPS Reports for Vehicles | `lastAvlReport.jsp` |
| Event Reports | Event for vehicle | `vehicleEventParams.jsp` |
| Schedule Adherence Reports | Schedule Adherence by Route | `schAdhByRouteParams.jsp` |
| | Schedule Adherence by Stop | `schAdhByStopParams.jsp` |
| | Schedule Adherence by how Early/Late | `schAdhByTimeParams.jsp` |
| Miscellaneous Reports | Schedule for Route | `scheduleHorizStopsParams.jsp` |
| | Schedule for Route (vertical stops) | `scheduleVertStopsParams.jsp` |
| Status Reports | Active Blocks | `../status/activeBlocks.jsp` |
| | Server Status | `../status/serverStatus.jsp` |

*Source: `webapp/WEB-INF/tags/reportsSidebar.tag`.*

**[WEB-024]** (Extended) Pages under `reports/apiCalls/` MUST show a second
sidebar titled `API Calls` with these groups and links, each linking to
`reports/apiCalls/<file>?a=<a>` except where noted:

| Group | Label | File |
|---|---|---|
| Routes | Routes | `routeApiParams.jsp` |
| | Route Details | `routeDetailsApiParams.jsp` |
| Vehicles | Vehicles | `vehiclesApiParams.jsp` |
| | Vehicles Details | `vehiclesDetailsApiParams.jsp` |
| | Vehicle Configurations | `vehicleConfigsApiParams.jsp` |
| Predictions | Predictions by Route/Stop | `predsByRouteStopApiParams.jsp` |
| | Predictions by Location | `predsByLocApiParams.jsp` |
| Trips & Blocks | Trip | `tripApiParams.jsp` |
| | Trip With Travel Times | `tripWithTravelTimesApiParams.jsp` |
| | Block | `blocksTerseApiParams.jsp` |
| | Block Details | `blocksApiParams.jsp` |
| Service IDs | Service IDs | `serviceIdsApiParams.jsp` |
| | Service IDs Current | `serviceIdsCurrentApiParams.jsp` |
| Calendars | Calendars | `calendarsApiParams.jsp` |
| | Calendars Current | `calendarsCurrentApiParams.jsp` |
| GTFS-realtime | GTFS-realtime Trip Updates | `gtfsRealtimeTripUpdatesApiParams.jsp` |
| | GTFS-realtime Vehicle Positions | `gtfsRealtimeVehiclePositionsApiParams.jsp` |
| SIRI | SIRI Vehicle Monitoring | `siriVehicleMonitoringApiParams.jsp` |
| | SIRI Stop Monitoring | `siriStopMonitoringApiParams.jsp` |
| Schedules | Schedule for Route, stops horizontal | `horizStopsScheduleApiParams.jsp` |
| | Schedule for Route, stops vertical | `vertStopsScheduleApiParams.jsp` |
| Commands | Reset vehicle | `resetVehicleApiParams.jsp` |
| Not Agency Specific | Agencies | `agenciesApiParams.jsp` (linked without `?a=`) |
| | Predictions by Location | `predsByLocForAllAgenciesApiParams.jsp` |

*Source: `webapp/WEB-INF/tags/apiCallsSidebar.tag`.*

> **Quirk (bug).** The Java shows `Begin Date:` as the label of the Block
> Details link. The message catalogue defines the key `div.bd` three times and
> the last definition wins. A port MUST show `Block Details`.

**[WEB-025]** (Extended) User-visible strings SHOULD come from a message
catalogue selected by the request's `Accept-Language`. The Java ships an
English catalogue and a Polish one (`pl`); the Polish catalogue lacks the
keys `div.operations` and `div.Schedule`, and no catalogue defines
`div.stopis`, which the SIRI stop-monitoring page references, or
`div.Heading`, which the live map's vehicle popup references in verbose mode. A missing key
is displayed as `???<key>???`.
*Source: `transitclockWebapp/src/main/resources/org/transitclock/i18n/text.properties`, `text_pl.properties`; `web.xml` `jakarta.servlet.jsp.jstl.fmt.localizationContext`.*

> **Porting note.** Many labels are hard-coded in English in the pages and
> scripts. Full localization is not a property of the Java system; a port
> MAY ship English only.

### 3.5 Site map

**[WEB-030]** (Extended) The web application MUST provide the pages and data
endpoints in the table below. "Linked" says how a user reaches the page;
"unlinked" means no page links to it and it is reachable only by typing the
URL. All paths take `a=<agencyId>` unless stated.

| Path | Kind | Other parameters | Linked from | Purpose | Data source |
|---|---|---|---|---|---|
| `welcome/index.jsp` (also `/`) | page | none; no `a` | header brand link | Prompt to pick an agency | none |
| `dashboard/index.jsp` | page | — | sidebar | Overview of one agency | REST, RMI, SQL (WEB-052) |
| `status/activeBlocks.jsp` | page | — | sidebar, dashboard | Active blocks by route | REST (WEB-056) |
| `status/serverStatus.jsp` | page | — | sidebar, dashboard | Monitor results | service interface (WEB-062) |
| `status/dbDiskSpace.jsp` | page | — | sidebar, dashboard | Table sizes | SQL (WEB-064) |
| `api/status/db-disk-space` | JSON | `a`, `k` | none | Table sizes as JSON | SQL (WEB-240) |
| `maps/map.jsp` | page | `r`, `s`, `tripPattern`, `verbose`, `showUnassignedVehicles` | sidebar | Live vehicle map | REST (WEB-200) |
| `maps/schAdhMap.jsp` | page | — | sidebar | Schedule-adherence map | REST (WEB-215) |
| `maps/smartphoneMap.jsp` | page | `r`, `d`, `s`, `userLat`, `userLon` | unlinked | Rider-facing map for one stop | REST (WEB-218) |
| `maps/heatmap.jsp` | page | — | unlinked; dead | Abandoned experiment | static test data |
| `map/map.jsp` | page | as `maps/map.jsp`, plus `updateRate` | unlinked; dead | Older copy of the live map | REST (WEB-220) |
| `map/testMap.html` | page | none | unlinked; dead | Developer test page | REST |
| `synoptic/index.jsp` | page | — | sidebar | Synoptic route diagram | REST (WEB-225) |
| `reports/index.jsp` | page | — | sidebar | Report chooser | none |
| `reports/avlMap.jsp` | page | `v`, `r`, `beginDate`, `numDays`, `beginTime`, `endTime` | reports sidebar; three params pages | Historical AVL on a map, with playback | `reports/avlJsonData.jsp`, REST |
| `reports/avlMapParams.jsp` | params | — | reports sidebar | Form for `avlMap.jsp` | REST for selectors |
| `reports/avlMapByRouteParams.jsp`, `reports/avlMapByVehicleParams.jsp` | params | — | unlinked | Older forms for `avlMap.jsp` | REST for selectors |
| `reports/avlJsonData.jsp` | JSON | WEB-110 | `avlMap.jsp` | AVL rows | SQL |
| `reports/lastAvlReport.jsp` | page | — | reports sidebar | Latest report per vehicle | `reports/lastAvlJsonData.jsp` |
| `reports/lastAvlJsonData.jsp` | JSON | — | `lastAvlReport.jsp` | Latest report per vehicle | SQL (WEB-116) |
| `reports/vehicleEventParams.jsp` | params | — | reports sidebar | Form | REST for selector |
| `reports/vehicleEventReport.jsp` | page | `v`, date and time fields | params page | Events of one vehicle | `reports/vehicleEventData.jsp` |
| `reports/vehicleEventData.jsp` | JSON | WEB-118 | report page | Event rows | SQL |
| `reports/schAdhByRouteParams.jsp`, `schAdhByStopParams.jsp`, `schAdhByTimeParams.jsp` | params | — | reports sidebar | Forms | REST for selector |
| `reports/schAdhByRouteChart.jsp`, `schAdhByStopChart.jsp`, `schAdhByTimeChart.jsp` | page | WEB-120 | params pages | Charts | the matching `...Data.jsp` |
| `reports/schAdhByRouteData.jsp`, `schAdhByStopData.jsp`, `schAdhByTimeData.jsp` | JSON | WEB-120 | chart pages | Counts | SQL (WEB-121 to WEB-127) |
| `reports/routeScheduleAdherence.jsp`, `reports/stopScheduleAdherence.jsp` | page | none; no `a` | unlinked | Box plots of adherence | `reports/data/routeScheduleAdherence.jsp`, `reports/data/stopScheduleAdherence.jsp` |
| `reports/data/routeScheduleAdherence.jsp`, `reports/data/stopScheduleAdherence.jsp` | JSON | WEB-132 | the two pages above | Adherence rows | SQL through Hibernate (WEB-131) |
| `reports/data/summaryScheduleAdherence.jsp` | JSON | WEB-135 | `predAccuracyRangeChart.jsp` | Early/on-time/late percentages | SQL through Hibernate |
| `reports/predAccuracyRangeParams.jsp`, `predAccuracyIntervalsParams.jsp`, `predAccuracyScatterParams.jsp`, `predAccuracyCsvParams.jsp` | params | — | reports sidebar | Forms | REST for selector |
| `reports/predAccuracyRangeChart.jsp`, `predAccuracyIntervalsChart.jsp`, `predAccuracyScatterChart.jsp` | page | WEB-140 | params pages; route performance table | Charts | the matching `...Data.jsp` |
| `reports/predAccuracyRangeData.jsp`, `predAccuracyIntervalsData.jsp`, `predAccuracyScatterData.jsp` | JSON | WEB-140 | chart pages | DataTable JSON | SQL |
| `reports/predAccuracyCsv.jsp` | CSV | WEB-160 | params page | Raw prediction accuracy rows | SQL |
| `reports/routePerformanceTable.jsp` | page | — | reports sidebar | Per-route figure with drill-down | `reports/routePerformanceData.jsp` |
| `reports/routePerformanceData.jsp` | JSON | WEB-165 | table page | Per-route figure | SQL through Hibernate |
| `reports/scheduleHorizStopsParams.jsp`, `scheduleVertStopsParams.jsp` | params | — | reports sidebar | Forms | REST for selector |
| `reports/scheduleHorizStopsReport.jsp`, `scheduleVertStopsReport.jsp` | page | `r` | params pages | Timetable | REST (WEB-170) |
| `reports/apiCalls/index.jsp` | page | — | sidebar | API-call chooser | none |
| `reports/apiCalls/*ApiParams.jsp` (24 pages) | params | — | API-calls sidebar | Build and open a REST URL | REST (WEB-175) |
| `error/messageOnlyError.jsp` | page | none | unlinked; dead | Prints the servlet error message | none |

*Source: file listing of `transitclockWebapp/src/main/webapp/`; link targets in `layout.tag`, `reportsSidebar.tag`, `apiCallsSidebar.tag` and each page.*

**[WEB-031]** (Extended) The params pages directly under `reports/` (not those
under `reports/apiCalls/`, see WEB-175) MUST submit their form with HTTP POST
to the target named in their subsection, carrying a hidden field `a` with the
current agency. Chart pages, report pages and data endpoints MUST accept the
same fields from either the query string or a form body.
*Source: `webapp/WEB-INF/tags/reportsParamsForm.tag`.*

> **Porting note.** Because the forms POST, a chart's URL does not contain
> its parameters and cannot be bookmarked. A port MAY use GET; the data
> endpoints already accept GET.

### 3.6 Welcome, dashboard and status pages

**[WEB-050]** (Extended) The welcome page MUST show the frame of WEB-020 and
a short instruction to pick an agency from the sidebar. It takes no
parameters and reads no data beyond the agency list.
*Source: `webapp/welcome/index.jsp`.*

#### Dashboard

**[WEB-052]** (Extended) `dashboard/index.jsp?a=<id>` MUST show, for one
agency, three panels and a link from each to its full page:

1. **Active blocks summary** — the five figures of WEB-057, refreshed every
   60 000 ms, linking to `status/activeBlocks.jsp?a=<id>`.
2. **Server status** — the monitor results of WEB-062 as fetched once when
   the page is rendered, linking to `status/serverStatus.jsp?a=<id>`.
3. **Database disk space** — the five largest tables of the agency database
   (WEB-066 with limit 5), linking to `status/dbDiskSpace.jsp?a=<id>`. Each
   table is shown with its name, its human-readable size, its size in bytes
   formatted with thousands separators (`#,###`), and a bar whose width is
   `bytes × 100 / largestBytes` percent, where `largestBytes` is the size of
   the first (largest) row.

The page also shows the server's time of rendering as `HH:mm:ss` labelled
"As of".
*Source: `webapp/dashboard/index.jsp`.*

**[WEB-053]** (Extended) When the dashboard cannot obtain the monitor
results or the table sizes, it MUST still render and MUST show an error
notice in the affected panel instead of failing the whole page. For the
monitor results the notice is `Could not reach Core` with a detail line
made of the error's text followed, for each nested cause in turn, by ` -> `
and that cause's text. In the Java each "text" is the error's string form,
`<error class name>: <message>` (for example
`java.lang.RuntimeException: E1 -> java.net.ConnectException: E2`); a port
MAY show the messages alone.
*Source: `dashboard/index.jsp`; `webapp/WEB-INF/tags/serverStatusGrid.tag`.*

> **Quirk.** For the table sizes the Java catches only a database (SQL)
> error; any other kind of failure of that query fails the whole page with
> a server error. A port MUST show the notice for every failure.

#### Active blocks

A *block* is a vehicle's work assignment for a day (see
`01-domain-model-and-schema.md`). A block is *active* when the current time
falls within its scheduled span.

**[WEB-056]** (Extended) `status/activeBlocks.jsp?a=<id>` MUST show the
summary of WEB-057 and, below it, one collapsible entry per route that has
active blocks. On load the page calls
`GET {api}/command/activeBlocksByRouteWithoutVehicles` once and renders one
entry per element of `routes[]`, showing `id`, `name` and the number of
elements of `block[]`, labelled `block` when the count is 1 and `blocks`
otherwise. Entries are in the order returned.
*Source: `webapp/status/activeBlocks.jsp`; `webapp/javascript/controllers/active_blocks_controller.js` `#fetchRoutes()`, `#renderRoutes()`.*

**[WEB-057]** (Extended) The active-blocks summary MUST be fetched with
`GET {api}/command/vehicleAdherenceSummary?allowableEarlySec=<E>&allowableLateSec=<L>`
when the page loads and every 60 000 ms after that, where
`E = -transitclock.web.scheduleEarlyMinutes` and
`L = transitclock.web.scheduleLateMinutes` (with the defaults, `E = 120`
and `L = 420`). From the response fields `blocks`, `late`, `ontime` and
`early` (each treated as 0 when absent) it MUST display:

| Figure | Value |
|---|---|
| Blocks | `blocks` |
| Assigned | `(late + ontime + early) × 100 / blocks`, and the detail `<late+ontime+early>/<blocks>` |
| On Time | `ontime × 100 / blocks`, and the count |
| Late | `late × 100 / blocks`, and the count |
| Early | `early × 100 / blocks`, and the count |

Percentages are rounded to a whole number (JavaScript `toFixed(0)`) and
followed by `%`. When `blocks` is 0 every percentage is shown as `—` and the
detail is empty. A count is shown as `1 block` or `<n> blocks` and is empty
when it is 0. The Assigned figure is highlighted as a warning when
`(late + ontime + early) / blocks < 0.9`. The time of the last successful
refresh is shown in the browser's locale time format.
*Source: `active_blocks_controller.js` `#fetchSummary()`, `#renderSummary()`; `dashboard/index.jsp` and `status/activeBlocks.jsp` (`earlyMsec`, `lateMsec`); `webapp/WEB-INF/tags/activeBlocksSummary.tag`.*

**[WEB-058]** (Extended) When the user opens a route entry, or presses
"Load all data" (which does this for every entry concurrently), the page
MUST call
`GET {api}/command/activeBlockByRouteNameWithVehicles?r=<route name, URL-encoded>`
and render the element of `routes[]` whose `id` equals the entry's route
identifier, or the first element when none matches. For each element of
that route's `block[]` it shows: block `id`, `startTime`, `endTime`,
`serviceId`; the trip's `shortName` (or `id` when there is no short name),
trip `startTime`, `endTime` and `headsign`; the identifiers of the block's
`vehicle[]` joined with `, `; and the first vehicle's `schAdhStr`.
*Source: `active_blocks_controller.js` `#fetchRoute()`, `#renderRouteData()`, `#renderBlock()`.*

**[WEB-059]** (Extended) Each vehicle of an opened route that is not
`scheduleBased` MUST be classified from its `schAdh` (integer milliseconds,
positive meaning ahead of schedule) with `earlyMsec = 1000 × E` and
`lateMsec = 1000 × L` from WEB-057:

1. `schAdh < -lateMsec` → late.
2. otherwise `schAdh > earlyMsec` → early.
3. otherwise → on time.

The entry header then shows the counts of early, on-time and late vehicles
(a count of 0 is hidden), the total of the three, and the block count. The
vehicle total is highlighted as a warning when it is less than the block
count. The entry's colour marker is late if any vehicle is late, otherwise
early if any is early, otherwise on-time if any is on time, otherwise
neutral.
*Source: `active_blocks_controller.js` `#classifyAdh()`, `#renderRouteData()`.*

**[WEB-060]** (Extended) A failed REST call on this page MUST leave the
existing display unchanged; the failure is only written to the browser
console.
*Source: `active_blocks_controller.js` `#getJSON()`.*

#### Server status

**[WEB-062]** (Extended) `status/serverStatus.jsp?a=<id>` MUST obtain the
agency's monitor results from its Core process (the server-status service
interface, see `10-service-interfaces.md`; the monitors are specified in
`14-operations-and-tooling.md`) each time the page is rendered, and show one
card per result whose message is non-empty. A card shows the monitor's type
as its heading and, when the result carries a statistics map, each key and
value of the map; otherwise it shows the message text. The page also shows
the server's time of rendering and a Refresh link to itself. It does not
refresh automatically. Failure to reach the Core is shown as in WEB-053.
*Source: `webapp/status/serverStatus.jsp`; `serverStatusGrid.tag`.*

#### Database disk space

**[WEB-064]** (Extended) `status/dbDiskSpace.jsp?a=<id>` MUST run the totals
query (WEB-065) and the details query (WEB-067) against the agency database
when the page is rendered, and show:

1. A horizontal bar chart of the first eight rows of the totals result
   (the Java passes the row range 0 to 7, which the charting library
   treats as inclusive), plotting "Total Bytes" against "Table Name".
2. A table of the totals result. The `Total:` row stays last whatever
   column the user sorts by, and is shown in bold.
3. A table of the details result.

Byte counts are formatted with thousands separators.
*Source: `webapp/status/dbDiskSpace.jsp`.*

> **Quirk.** When a query returns no rows the page emits a script with an
> empty right-hand side (`var jsonData = ;`) and the browser shows nothing.
> When the database has fewer than eight relations the chart's row range
> reaches the `Total:` row or runs past the end of the table. A port SHOULD
> show an empty state and SHOULD chart `min(8, tables)` rows without the
> total.

**[WEB-065]** (Extended) The totals query MUST return one row per relation
that is not an index, with the relation's total size including its indexes
and TOAST data, followed by one row labelled `Total:` holding the sum. It is
PostgreSQL-specific and is equivalent to:

```sql
SELECT relname AS "Table Name",
       total_size AS "Total Size",
       total_bytes AS "Total Bytes"
FROM ((SELECT relname,
              pg_size_pretty(pg_total_relation_size(C.oid)) AS total_size,
              pg_total_relation_size(C.oid) AS total_bytes,
              1 AS ordering
       FROM pg_class C
       LEFT JOIN pg_namespace N ON (N.oid = C.relnamespace)
       WHERE nspname NOT IN ('pg_catalog', 'information_schema')
         AND C.relkind <> 'i'
         AND nspname !~ '^pg_toast')
      UNION
      SELECT 'Total:',
             pg_size_pretty(SUM(pg_total_relation_size(C.oid))),
             SUM(pg_total_relation_size(C.oid)),
             2 AS ordering
      FROM pg_class C
      LEFT JOIN pg_namespace N ON (N.oid = C.relnamespace)
      WHERE nspname NOT IN ('pg_catalog', 'information_schema')
        AND C.relkind <> 'i'
        AND nspname !~ '^pg_toast'
     ) AS needed_alias_name
ORDER BY ordering, "Total Bytes" DESC
```

The result is returned as Google DataTable JSON (WEB-087) with columns
`Table Name` (string), `Total Size` (string, PostgreSQL `pg_size_pretty`
text such as `8192 bytes` or `24 MB`) and `Total Bytes` (number). The
result is the absent value (JSON `null` in WEB-240) when the query returns
no rows.
*Source: `reports/DbDiskSpaceQuery.java` `TOTALS_SQL`, `getTotalsJson()`.*

**[WEB-066]** (Extended) The top-tables query MUST return the `limit`
largest non-index relations with the same filters as WEB-065, without the
`Total:` row, ordered by total bytes descending. `limit` MUST be clamped to
the range 1 to 1000 before use. Each row yields a table name, a
human-readable size and a byte count.
*Source: `DbDiskSpaceQuery.java` `TOP_TABLES_SQL`, `getTopTables()`.*

**[WEB-067]** (Extended) The details query MUST return one row per relation
*including indexes*, with the same namespace filters as WEB-065, no
`Total:` row, ordered by size descending, as Google DataTable JSON; absent
when there are no rows.
*Source: `DbDiskSpaceQuery.java` `DETAILS_SQL`, `getDetailsJson()`.*

> **Quirk.** These three queries have no MySQL form. Against a MySQL agency
> database they fail. A port that supports only PostgreSQL loses nothing.

### 3.7 Report infrastructure

#### Database access

**[WEB-080]** (Extended) SQL reports MUST run against the agency database
described by the web agency row for `a`: database type (`mysql` or
`postgresql`), host, database name, user name, and the password obtained by
decrypting `dbEncryptedPassword` with the key in
`transitclock.db.encryptionPassword` (see `01-domain-model-and-schema.md`
for the encryption). The Java builds the connection URL
`jdbc:<dbType>://<dbHost>/<dbName>`.
*Source: `transitclock` `db/GenericQuery.java` constructor, `getConnection()`; `db/webstructs/WebAgency.java` `getDbPassword()`.*

**[WEB-081]** (Extended) Three data endpoints do not use the web agency
row. `reports/data/routeScheduleAdherence.jsp`,
`reports/data/stopScheduleAdherence.jsp` and
`reports/data/summaryScheduleAdherence.jsp` query the database configured
for the web application process itself (`transitclock.db.dbName`,
`transitclock.db.dbHost`, `transitclock.db.dbType`,
`transitclock.db.dbUserName`, `transitclock.db.dbPassword`).
`reports/routePerformanceData.jsp` uses the same connection settings but
substitutes the value of `a` for the database name when
`transitclock.db.dbName` is unset.
*Source: `reports/ScheduleAdherenceController.java` `groupScheduleAdherence()` (`HibernateUtils.getSession()`); `reports/RoutePerformanceQuery.java` `query()` (`HibernateUtils.getSession(agencyId)`); `transitclock` `db/hibernate/HibernateUtils.java` `getSessionFactory()`.*

> **Quirk.** `transitclock.db.dbName` is the setting that locates the web
> database (WEB-015). When that is a database separate from the agency's,
> it has no `ArrivalsDepartures` or `PredictionAccuracy` tables, and these
> four endpoints fail or return nothing. They work only when the web
> tables and the agency tables share one database. A port MUST use the
> agency database of WEB-080 for every report.

**[WEB-082]** (Extended) No report requests a read-only connection.
Reports connect with the account in the web agency row (WEB-080) or the
process's own database account (WEB-081); the code neither requires nor
checks that either is read-only.
*Source: `GenericQuery.java`; `HibernateUtils.java` (the `readOnly` variant, which appends `-ro` to the database name and uses `hibernate.ro.connection.url`, has no caller in the web application).*

> **Porting note.** `reports/ReportsConfig.java` holds only
> `transitclock.reports.showPredictionSource` (WEB-098); it does not
> configure a read-only user. A port SHOULD run reports under an account
> with SELECT-only rights; this is new behavior, not a transcription.

> **Quirk.** `GenericQuery` stores its JDBC connection in a static field
> that every query overwrites and none closes. Concurrent reports can run
> on each other's connection, and connections leak until the database
> closes them. A port MUST use a connection pool.

**[WEB-083]** (Extended) Every SQL statement in this section MUST be
executed with user-supplied values passed as bound parameters. The report
requirements show statements with `<name>` where a request value takes part, so
that their semantics are exact; each `<name>` stands for a bound parameter
(WEB-100).
*Source: derived; see WEB-100.*

#### Result encodings

**[WEB-085]** (Extended) The *row-object JSON* encoding of a result set MUST
be `{"data": [` followed by one JSON object per row and `]}`. Each object
has one member per non-null column, named by the column label, in select
order. A null column is omitted. Values are encoded by type:

| Column value | Encoding |
|---|---|
| floating point | JSON number (Java `Double.toString`, so `2.0`, `38.9`) |
| other numeric | JSON integer (the value truncated to a 64-bit integer) |
| string | JSON string |
| timestamp | JSON string in the form `yyyy-MM-dd HH:mm:ss.f...`, for example `2016-06-20 08:00:00.0` (Java `java.sql.Timestamp.toString`, rendered in the server's default time zone) |

An empty result is `{"data": [` + newline + `]}`.
*Source: `reports/GenericJsonQuery.java` `addRow()`, `getJsonString()`.*

> **Quirk.** Strings are written between double quotes with no JSON
> escaping, so a value containing `"`, `\` or a control character produces
> invalid JSON. Boolean and any other unlisted type produce the member name
> and colon with no value, which is also invalid JSON; this affects every
> `SELECT *` over a table with a boolean column (WEB-118). A port MUST emit
> valid JSON, encoding booleans as `true`/`false`.

> **Quirk.** Member names are the JDBC column labels. PostgreSQL folds
> unquoted identifiers to lower case, so `SELECT vehicleId ...` yields the
> member `vehicleid` there and `vehicleId` on MySQL. Page scripts read the
> camel-case names. Each report requirement below lists the names the page
> script reads; a port MUST emit exactly those names.

> Observed on PostgreSQL: `avlJsonData.jsp` returns `vehicleid` and
> `timeprocessed`; `lastAvlJsonData.jsp`, whose SQL quotes its aliases, returns
> `vehicleId` and `maxTime`.

**[WEB-086]** (Extended) When a row-object JSON query fails with a SQL
error, a port MUST log the error and answer HTTP 500 with a fixed message, as
the disk-space resource does (WEB-241). It MUST NOT return database error text
to the client. (The Java system answers HTTP 200 on this path.) The same rule
applies to a SQL error in every other data endpoint of this section, whatever
status the endpoint's own table gives for the Java system (WEB-146, WEB-150,
WEB-155).
*Source: `GenericJsonQuery.java` `getJsonString()` catch block.*

**[WEB-087]** (Extended) The *Google DataTable JSON* encoding MUST be an
object with members `cols` and `rows`:

- `cols` is an array of column descriptors, each one of:
  `{"type": "number"}`, `{"type": "number", "label":"<L>"}`,
  `{"type": "string"}`, `{"type": "string", "label":"<L>"}`,
  `{"type": "string", "p":{"role":"tooltip"} }`,
  `{"type": "string", "p":{"role":"interval"} }`.
- `rows` is an array of `{"c": [<cell>, ...] }`, each cell being
  `{"v": <value>}`.

Cell values are encoded as: a floating-point value formatted with exactly
one decimal digit (`0.0` pattern, half-even rounding; `NaN` is written as
the bare token `NaN`); an integer as digits; a string as a JSON string with
JSON escaping; an absent value as `null`.

The Java writes this layout, which a port MAY reproduce byte for byte but
need only match as JSON:

```
{
 "cols": [
  <col>,
  <col>
  ],
 "rows": [
    {"c": [<cell>,<cell>] },
    {"c": [<cell>,<cell>] }
  ]
}
```

*Source: `reports/ChartJsonBuilder.java`; `transitclock` `utils/StringUtils.java` `oneDigitFormat()`.*

> **Quirk.** Column labels are not JSON-escaped. Interval columns are
> declared with type `string` although their cells hold numbers. `NaN` is
> not valid JSON. A port SHOULD escape labels, declare interval columns as
> `number`, and write `null` for NaN.

**[WEB-088]** (Extended) When a generic SQL result is converted to Google
DataTable JSON (used by WEB-065, WEB-067 and WEB-155), a column whose label
is `tooltip` becomes a tooltip column; a column of SQL type NUMERIC, INTEGER,
SMALLINT, BIGINT, DECIMAL, FLOAT or DOUBLE becomes a number column labelled
with the result column's label (WEB-085); a VARCHAR column becomes a
labelled string column. Each row contributes one cell per value: a
floating-point value as a floating-point cell, any other number as an
integer cell, a string as a string cell. The conversion yields the absent
value when the result has no rows.
*Source: `reports/ChartGenericJsonQuery.java` `addColumn()`, `addRow()`, `getJsonString()`; `reports/ChartJsonBuilder.java` `RowBuilder.addRowElement(Object)`.*

> **Quirk.** A column of any other SQL type gets no column descriptor (an
> error is logged), while its values are still passed to the row. A value
> that is SQL NULL, or of any type other than a number or a string, adds no
> cell at all, so that row is one cell short and its later cells line up
> under the wrong columns. A number that is not a Java `Double` or `Float`
> (for example a PostgreSQL `NUMERIC`, which arrives as a decimal) is
> truncated toward zero to an integer. A port MUST emit exactly one cell per
> declared column, with `{"v": null}` for NULL, and MUST keep the fraction
> of a decimal value.

**[WEB-089]** (Extended) The *CSV* encoding of a result set MUST be a header
line of the column labels joined with `,`, then one line per row with values
joined with `,`. Each line ends with `\n`. A null is an empty field. A
string that contains a comma, a double quote or a line break is wrapped in
double quotes with embedded double quotes doubled. Any other value is
written in its default text form: numbers as digits, booleans as `true` or
`false`, timestamps as in WEB-085. Column labels are not escaped.
*Source: `transitclock` `db/GenericCsvQuery.java`.*

#### Parameter validation

**[WEB-092]** (Extended) Several reports reject a parameter value that contains
an apostrophe `'` or a semicolon `;`, with the error
`Parameter "<p>" not valid.`, and accept an absent value. A port MUST instead
validate each parameter against its type (WEB-093) and bind it (WEB-100).
*Source: `reports/SqlUtils.java`.*

> **Quirk.** The Java rule refuses legitimate values, such as a route whose
> name is `O'Hare`.

**[WEB-093]** (Extended) A port MUST validate report parameters as follows
and answer HTTP 400 with a message naming the parameter when validation
fails. These rules accept every value the Java forms can submit.

| Parameter | Rule |
|---|---|
| `a` | identifier of a known web agency |
| `beginDate`, `endDate` | a date in `MM-dd-yyyy` form (WEB-094) |
| `numDays` | integer ≥ 1. A value above the report's limit is handled as that report says: reduced to the limit under WEB-103 and in the scatter plot, an error under WEB-141 |
| `beginTime`, `endTime` | empty, or `HH:mm` or `HH:mm:ss` |
| `r`, `v`, `s` | arbitrary text, bound, never interpolated |
| `allowableEarly`, `allowableLate`, `intervalPercentage1` | decimal number, or empty or absent: the default stated for the report then applies (WEB-120, WEB-146, WEB-150). The route performance report (WEB-165) requires both allowable values |
| `intervalPercentage2` | decimal number, or empty or absent (the form submits it empty by default): no second interval |
| `source` | one of the values of WEB-098 |
| `predictionType` | one of the values of WEB-099 |

*Source: derived from the parsing each data endpoint performs.*

**[WEB-094]** (Extended) Report dates are entered and submitted as
`MM-dd-yyyy` (for example `06-20-2016`). Where the Java parses a date
itself it accepts the server locale's short date form first and then
`MM-dd-yy` leniently (which also accepts a four-digit year). Where it
passes the text to the database inside a SQL literal, the database parses
it, which on PostgreSQL requires the `DateStyle` setting to be month-first
(the default `ISO, MDY`). The range and interval prediction-accuracy
queries (WEB-141) parse `beginDate` with the general date-time parser
instead, whose last-tried layout is `MM-dd-yyyy`. Both parsers stop at the
end of the text they recognize and ignore whatever follows. A port MUST reject
a value with trailing text (WEB-093).
*Source: `transitclock` `utils/Time.java` `parseDate()`, `parse()` (`03-utilities.md`, "Parsing dates and date-times"); `reports/params/fromDateNumDaysTime.jsp`; the SQL in WEB-103 and WEB-160.*

**[WEB-095]** (Extended) Report dates and times of day carry no time zone.
The Java interprets a parsed date in the web server process's default time
zone, and interprets a date placed in a SQL literal in the database
session's time zone; `time`-of-day filters compare against the stored
timestamp's wall-clock value. The reports are therefore correct only when
the web server process, the database session and the agency's Core process
all use the agency's time zone. A port MUST interpret every report date and
time of day in the agency's time zone (the time zone of the agency's GTFS
`agency.txt`, see `04-gtfs-import.md`).
*Source: `Time.java` `parseDate()`, `parse()` (no zone supplied); `SqlUtils.java` `timeRangeClause()`.*

> Observed: the report timestamp columns are `timestamp(6) without time zone`,
> and with the web process in the agency's zone the date-range reports select by
> local wall-clock time as intended. The time-of-day window of the range report
> did not (an arrival at 08:00 was not selected by 07:00 to 09:00 with the
> process in `America/New_York`, although it was in UTC); see the Quirk under
> WEB-141.

#### Parameter widgets

**[WEB-096]** (Extended) Params pages are assembled from these fields. A
port MUST offer the same fields with the same names, defaults and limits.

| Widget | Field name(s) | Control | Default | Limits |
|---|---|---|---|---|
| Date and days | `beginDate` | date picker, `MM-dd-yyyy` | today (server date) | no future dates |
| | `numDays` | select | `1` | 1 to 31 |
| | `beginTime`, `endTime` | time of day `HH:mm` | empty | optional |
| From/to dates | `beginDate`, `endDate`, `beginTime`, `endTime` | two date pickers, two times | dates: today; times: empty | no future dates; the end picker offers no date before the chosen begin date, and the begin picker none after the chosen end date |
| Allowable early/late | `allowableEarly` | number, step 0.1, minutes | `1.0` | — |
| | `allowableLate` | number, step 0.1, minutes | `4.0` | — |
| Prediction source | `source` | select | WEB-098 | — |
| Prediction type | `predictionType` | select | WEB-099 | — |
| Route, all or single | `r` | searchable select | "All Routes" | — |
| Route, single | `r` | searchable select | first route | — |
| Route, optional | `r` | searchable select | "Optionally Select Route" (value: one space) | — |
| Route, multiple | `r` (repeated) | multi-select | none selected = all | — |
| Vehicle | `v` | searchable select | "All Vehicles" (empty value) | — |
| Vehicle, single | `v` | searchable select | none (placeholder `Select Vehicle`) | — |
| Block | `b` | searchable select | — | — |
| Boolean | caller-named | select true/false | caller-set | — |
| Text | caller-named | text input | caller-set | — |
| Format | `format` | radio | `json`; other value `xml` | — |

The submit button is labelled `Run Report` on report forms and
`Run Api Call` on API-call forms.
*Source: `webapp/reports/params/*.jsp`.*

**[WEB-097]** (Extended) Route selectors MUST be filled from
`GET {api}/command/routes`. Each element of `routes[]` becomes an option
whose submitted value is the route's `shortName` and whose label is
`<shortName> <longName>`; for the optional route selector the label is the route's
`name`. The "all routes" option, where offered, is listed
first and submits a single space character; a consumer MUST treat a value
that is empty after trimming as "all routes". (In Java the route clause of
WEB-102, used by the schedule-adherence reports, treats only an absent value so
and finds nothing for a blank one; their forms never send one.) The vehicle selectors are
filled from `GET {api}/command/vehicleIds` and the block selector from
`GET {api}/command/blockIds`.
*Source: `params/routeAllOrSingle.jsp`, `routeSingle.jsp`, `routeMultiple.jsp`, `routeOptional.jsp`, `vehicle.jsp`, `vehicleSingle.jsp`, `block.jsp`.*

> **Quirk.** The legacy widget `params/route.jsp`, which no page includes,
> reads `routes.route` and submits the route `id` instead of the short name.

**[WEB-098]** (Extended) The prediction-source selector MUST submit the
field `source` with one of three values: `TransitClock` (label
"TransitClock", the default), `Other` (label "Other"), or empty (label
"All"). When `transitclock.reports.showPredictionSource` is false the
selector is hidden but still submitted with its default.
*Source: `params/predictionSource.jsp`; `reports/ReportsConfig.java`.*

> **Quirk (likely bug).** The queries compare `source` with the literal
> `Transitime`, the project's former name (WEB-142). The selector never
> submits that value, so choosing "TransitClock" selects every source
> *except* `Transitime`, exactly as "Other" does. Core stores its own
> predictions under the source `TransitClock` (quirk under WEB-142), so in
> a current database all three choices select every row. A port MUST make
> the filter compare with the stored value: "TransitClock" selects the rows
> whose source is `TransitClock`, "Other" the rest.

**[WEB-099]** (Extended) The prediction-type selector MUST submit the field
`predictionType` with one of: empty (all), `AffectedByWaitStop`,
`NotAffectedByWaitStop`. A *wait stop* is a stop where vehicles hold for
their scheduled departure time; a prediction is affected by one when the
predicted stop is a wait stop or comes after one that the vehicle has still
to pass (PRED-035 owns the rule).
*Source: `params/predictionType.jsp`.*

#### Request values in SQL

**[WEB-100]** (Extended) Every request value that takes part in a report's SQL
MUST be a bound parameter, or be parsed to a number or a date first and then
bound. This covers `r`, `v`, `s`, `beginDate`, `endDate`, `dateRange`, `numDays`,
`beginTime`, `endTime`, `allowableEarly`, `allowableLate`, the `limit` of
WEB-066 (an integer clamped to 1–1000), and any parameter added later. No part of
a request may become SQL text.
*Source: derived; the report requirements of this section.*

#### Shared SQL fragments

**[WEB-102]** (Extended) The *route clause* for a table alias `T` MUST be
empty when the request has no `r` value that is non-blank after trimming, and
otherwise restrict rows to `T.routeShortName IN (<every non-blank r value>)`.
Only the route short name is matched. (Java tests only whether `r` is absent,
so a blank value selects nothing; its forms never send one here, WEB-097.)
*Source: `SqlUtils.java` `routeClause()`, `routeIdentifiersList()`.*

> **Quirk.** The Java documentation says `r` may be a route id or short
> name; the code matches short name only.

**[WEB-103]** (Extended) The *time-range clause* for a timestamp column `C`
and a day limit `maxNumDays` MUST be built as follows.

1. Time of day. If `beginTime` or `endTime` is non-empty, default the other
   to `00:00` or `24:00` respectively, and require the time-of-day part of
   `C` to be between them, inclusive at both ends. If both are empty there
   is no time-of-day condition. The condition applies to each day of the
   range, not to the range's first and last day only.
2. Dates, when the request has a `dateRange` parameter: split it on the
   text ` to ` into a begin date and an end date (a value without ` to ` is
   both). Parse both as dates (WEB-094); if either fails, fail with
   `Could not parse begin date "<b>" or end date "<e>".`. If
   `end - begin >= maxNumDays` days, fail with
   `Date range is limited to <maxNumDays> days.`. Otherwise require
   `C BETWEEN <begin date> AND <end date> + 1 day`.
3. Dates, otherwise: read `beginDate` and `numDays`. Parse `numDays` as an
   integer; if it exceeds `maxNumDays`, silently use `maxNumDays`. Require
   `C BETWEEN <beginDate> AND <beginDate> + numDays days`.

Both `BETWEEN` bounds are inclusive, so a row stamped exactly at midnight
ending the range is included. PostgreSQL text produced for case 3, with a
time of day:

```
 AND C BETWEEN '<beginDate>'  AND TIMESTAMP '<beginDate>' + INTERVAL '<numDays> day'  AND C::time BETWEEN '<beginTime>' AND '<endTime>'  
```

MySQL uses `time(C)` for the time of day and
`DATE_ADD(STR_TO_DATE('<date>', '%Y-%m-%d'), INTERVAL <n> day)` for the
upper bound.
*Source: `SqlUtils.java` `timeRangeClause()`.*

> **Quirk.** A missing `numDays` (with no `dateRange`) raises a number-format
> error rather than a helpful message. No form submits `dateRange`. The
> MySQL upper bound parses the date as `%Y-%m-%d` although the forms submit
> `MM-dd-yyyy`, so the MySQL form cannot work with the shipped forms. A
> port MAY drop `dateRange` and the MySQL form.

**[WEB-104]** (Extended) Allowable-early and allowable-late values given in
minutes MUST be converted to whole seconds as
`trunc(minutes) × 60`: the fractional part of the *minutes* is discarded
before multiplying.
*Source: `SqlUtils.java` `convertMinutesToSecs()` — `(int) Double.parseDouble(minutes) * 60`, where the cast binds before the multiplication.*

> **Quirk (likely bug).** The field accepts steps of 0.1 minute, but `1.5`
> becomes 60 seconds and `0.5` becomes 0. A port SHOULD compute
> `round(minutes × 60)` and MUST document the change, because it alters
> report output for fractional inputs.

### 3.8 AVL reports

An *AVL report* is one row of `AvlReports`: a vehicle identifier, a GPS fix
time, a position, and optional speed, heading and assignment (see
`01-domain-model-and-schema.md`).

**[WEB-110]** (Extended) `reports/avlJsonData.jsp` MUST return, as
row-object JSON (WEB-085) with content type `application/json`, the AVL
reports selected by:

| Parameter | Meaning |
|---|---|
| `a` | agency |
| `v` | vehicle identifier; empty or absent means all vehicles |
| `beginDate` | first day, `MM-dd-yyyy`, parsed per WEB-094 |
| `numDays` | number of days from `beginDate` |
| `beginTime`, `endTime` | optional time-of-day window applied to every day; if only one is given the other defaults to `00:00` or `24:00` |
| `r` | accepted and ignored |

Semantics, in PostgreSQL form with `:d` the parsed `beginDate`:

```sql
SELECT vehicleId, time, assignmentId, lat, lon, speed, heading, timeProcessed, source
FROM avlreports
WHERE time BETWEEN cast(:d AS timestamp) AND cast(:d AS timestamp) + INTERVAL '<numDays> day'
  [AND cast(time AS time) BETWEEN cast('<beginTime>' AS time) AND cast('<endTime>' AS time)]
  [AND vehicleId = '<v>']
ORDER BY vehicleId, time
LIMIT 50000
```

The member names the page reads are `vehicleId`, `time`, `assignmentId`,
`lat`, `lon`, `speed`, `heading`, `timeProcessed`; `source` is returned but
not displayed. At most 50 000 rows are returned and nothing tells the client
that the result was truncated. The response carries
`Access-Control-Allow-Origin: *`. When `beginDate` cannot be parsed, the
parse error's message is the response body.
*Source: `reports/AvlJsonQuery.java` `getAvlJson()`; `webapp/reports/avlJsonData.jsp`.*

> **Quirk.** `numDays` has no upper limit here. The same SQL text is sent
> whatever the database type, although `INTERVAL '<n> day'` is PostgreSQL
> syntax.

> **Unverified.** `AvlJsonQuery.getAvlWithMatchesJson()` joins AVL reports
> to the stored vehicle state for a route. No page or endpoint calls it. It
> is treated as dead code and not specified.

**[WEB-111]** (Extended) `reports/avlMap.jsp` MUST show a map with a control
panel holding: a vehicle selector, the date-and-days widget, a single-route
selector, a Submit button, an Export link, and playback controls. The map
is initially fitted to the agency extent from `GET {api}/command/agencyGroup`
(`agency[0].extent`). Data is loaded when the user presses Submit, and
immediately on page load when the request carries a `v` parameter (the case
when arriving from a params page).
*Source: `webapp/reports/avlMap.jsp`; `webapp/map/javascript/avlMap.js`.*

**[WEB-112]** (Extended) On load of data the page MUST call
`reports/avlJsonData.jsp` with `a`, `v`, `r`, `beginDate`, `numDays`,
`beginTime` and `endTime`, and then:

1. If `data[]` is empty, alert `No AVL data for the criteria specified.`
   and draw nothing. (The Java then goes on to build the export of WEB-113
   from the first vehicle of an empty list, which raises a script error;
   the Export link keeps whatever target it had. A port MUST simply stop.)
2. Group consecutive rows by `vehicleId` (the rows arrive sorted by
   vehicle, then time).
3. Draw one marker per row at (`lat`, `lon`), rotated to `heading`, whose
   hover text is the time-of-day part of `time`.
4. On click of a marker, show: Vehicle, GPS Time, Time Proc, Lat/Lon,
   Speed (rounded to one decimal, followed by ` kph`), Heading and
   Assignment ID.
5. For each vehicle with at least two rows, draw a line through its rows
   in time order.
6. Fit the map to all drawn rows.
7. If a route is selected, overlay its stops and shapes from
   `GET {api}/command/routesDetails?r=<route>`.

*Source: `avlMap.js` `processAvlCallback()`, `drawAvlMarker()`.*

> **Quirk.** The popup labels the speed `kph`, but the script only rounds
> the stored `speed` value (`round(speed × 10) / 10`) and applies no unit
> conversion. The stored value is in metres per second
> (`01-domain-model-and-schema.md`, "AvlReport"), so the number shown is
> metres per second under a `kph` label. The live map multiplies by 3.6
> (WEB-206). A port MUST multiply by 3.6 before labelling the value `kph`.

**[WEB-113]** (Extended) Export MUST produce, in the browser, a CSV download
of the rows of the *first* vehicle of the loaded data only, with the header
`vehicleId,time,latitude,longitude,speed,heading,assignmentId` and one line
per row. These are the column names the AVL CSV playback reader consumes (see
`05-avl-ingestion.md`).
*Source: `avlMap.js` `createExport()`.*

> **Quirk.** The file Java writes cannot be replayed. The time is exported as
> `yyyy-MM-dd HH:mm:ss.f`, which the reader parses with the pattern
> `MM-dd-yyyy HH:mm:ss` into a date in the second century, and an absent speed or
> heading is written as the text `undefined`, which makes the reader skip the
> row. The file has no `assignmentType` column, without which the reader ignores
> `assignmentId`. A port SHOULD write the time as `MM-dd-yyyy HH:mm:ss` in the
> agency's zone or as epoch milliseconds, write an empty field for an absent
> value, and add the `assignmentType` column.

**[WEB-114]** (Extended) Playback MUST animate a marker for the first
vehicle of the loaded data along its rows:

1. Each row's timestamp is parsed from its `time` string. The position at
   a playback instant between two consecutive rows is the linear
   interpolation of their latitudes and longitudes by elapsed time.
2. Controls: play/pause; fast-forward, which doubles the playback rate;
   rewind, which halves it; next, which jumps to the next row; previous,
   which restarts the current row, or jumps to the row before it when less
   than 500 ms of real time has passed since the current row began.
3. A clock shows the playback instant as `HH:MM:SS`.
4. Playback stops at the last row.

*Source: `webapp/map/javascript/animation.js`.*

**[WEB-116]** (Extended) `reports/lastAvlJsonData.jsp?a=<id>` MUST return,
as row-object JSON, the most recent AVL report of every vehicle that
reported in the last 24 hours (measured from the database's current time):

```sql
SELECT a.vehicleId AS "vehicleId", a.maxTime AS "maxTime", lat, lon
FROM (SELECT vehicleId, max(time) AS maxTime
      FROM avlreports
      WHERE time > now() + '-24 hours'
      GROUP BY vehicleId) a
JOIN AvlReports b ON a.vehicleId = b.vehicleId AND a.maxTime = b.time
```

Members: `vehicleId`, `maxTime`, `lat`, `lon`. Row order is unspecified.
The response carries `Access-Control-Allow-Origin: *`.
The MySQL form uses `time > date_sub(now(), interval 1 day)` and no quoted
aliases. For any other database type the Java passes a null statement.
*Source: `webapp/reports/lastAvlJsonData.jsp`.*

**[WEB-117]** (Extended) `reports/lastAvlReport.jsp?a=<id>` MUST show the
rows of WEB-116 in a table, one row per vehicle, with the vehicle
identifier, the time, the latitude and the longitude.
*Source: `webapp/reports/lastAvlReport.jsp`.*

> **Quirk.** The table header has two columns (Vehicle, Last GPS) while
> each row has four cells. The page requests the data endpoint at the
> hard-coded path `/web/reports/lastAvlJsonData.jsp`, so it breaks under
> any other context path; `vehicleEventReport.jsp` does the same. A port
> MUST use a path relative to its own root and SHOULD label all four
> columns.

### 3.9 Vehicle event report

A *vehicle event* is a row of `VehicleEvents`: something notable that
happened to a vehicle, such as becoming predictable, losing its assignment
or arriving late at a timepoint (see `01-domain-model-and-schema.md`).

**[WEB-118]** (Extended) `reports/vehicleEventData.jsp` MUST return the
vehicle events selected by `v` and the time-range clause of WEB-103 on the
event time with a limit of 5 days, newest first:

```sql
SELECT * FROM vehicleevents ve
WHERE ve.vehicleid = ve.vehicleid
  [AND ve.vehicleId = '<v>']
  <time-range clause on ve.time, maxNumDays = 5>
ORDER BY ve.time DESC
```

The `v` filter is applied when `v` is non-empty and does not begin with a
space. The page reads the members `time` and `description`. An error other
than a SQL error (a missing or malformed parameter, an unknown agency) yields
HTTP 400 with the error's message as the body; a SQL error is answered by
WEB-086. The response carries
`Access-Control-Allow-Origin: *`.
*Source: `webapp/reports/vehicleEventData.jsp`.*

**[WEB-119]** (Extended) `reports/vehicleEventParams.jsp` MUST offer a
single-vehicle selector and the from/to dates widget, and submit to
`reports/vehicleEventReport.jsp`, which shows a two-column table (time,
description) of the rows of WEB-118.
*Source: `webapp/reports/vehicleEventParams.jsp`, `vehicleEventReport.jsp`.*

> **Quirk (broken as shipped).** The form submits `beginDate` and `endDate`
> but the data endpoint's time-range clause wants `dateRange`, or
> `beginDate` with `numDays`. With `numDays` absent the endpoint fails with
> HTTP 400. In addition `SELECT *` returns the boolean columns
> `predictable` and `becameUnpredictable`, which WEB-085 encodes as invalid
> JSON. A port MUST define the report as: events of vehicle `v` with
> `beginDate 00:00 ≤ time ≤ endDate + 1 day`, optionally restricted by time
> of day, at most 5 days, newest first, returning at least `time`,
> `eventType` and `description`.

> Observed on PostgreSQL: with the form's own fields the endpoint answers 400;
> with `numDays` added it answers 200 with invalid JSON for every event Core
> writes. The report does not work as shipped.

### 3.10 Schedule adherence reports (SQL)

In these three reports a stop event is **early** when the vehicle arrived or
departed more than the allowable-early interval *before* its scheduled time,
**late** when more than the allowable-late interval *after* it, and
**on time** otherwise. Only rows with a non-null `scheduledTime` count.

**[WEB-120]** (Extended) The three reports share these request parameters,
forwarded unchanged from params page to chart page to data endpoint:

| Parameter | Default at the data endpoint | Notes |
|---|---|---|
| `a` | required | |
| `r` | none (all routes) | the forms always send one route short name |
| `beginDate`, `numDays` | required | at most 7 days; a larger `numDays` is silently reduced to 7 |
| `beginTime`, `endTime` | none | WEB-103 |
| `allowableEarly` | `1.0` minutes | converted per WEB-104, so 60 seconds |
| `allowableLate` | `4.0` minutes | converted per WEB-104, so 240 seconds |

Each data endpoint returns row-object JSON with content type
`application/json`. An error other than a SQL error (a missing or malformed
parameter, an unknown agency) yields HTTP 400 with the error's message as the
body; a SQL error is answered by WEB-086.
*Source: `webapp/reports/schAdhByRouteData.jsp`, `schAdhByStopData.jsp`, `schAdhByTimeData.jsp`.*

> **Quirk.** The comments in these files say the limit is 31 days; the code
> passes 7.

**[WEB-121]** (Extended) `reports/schAdhByRouteData.jsp` MUST return one
object per route with members `early`, `ontime`, `late`, `total` and
`name`, ordered by the route's display order and then name. With `E` and
`L` the allowable early and late seconds:

```sql
SELECT COUNT(CASE WHEN scheduledTime - time >  'E seconds' THEN 1 ELSE null END) AS early,
       COUNT(CASE WHEN scheduledTime - time <= 'E seconds'
                   AND time - scheduledTime <= 'L seconds' THEN 1 ELSE null END) AS ontime,
       COUNT(CASE WHEN time - scheduledTime >  'L seconds' THEN 1 ELSE null END) AS late,
       COUNT(*) AS total,
       r.name
FROM ArrivalsDepartures ad, Routes r
WHERE ad.configrev = r.configrev
  AND ad.routeShortName = r.shortName
  AND ad.scheduledTime IS NOT NULL
  <route clause on ad>
  <time-range clause on ad.time, maxNumDays = 7>
GROUP BY r.name, r.routeOrder
ORDER BY r.routeOrder, r.name
```

A stop event exactly `E` seconds early or exactly `L` seconds late is on
time. `early + ontime + late = total`. The join on configuration revision
means each event is named by the route definition that was current when the
event was recorded.
*Source: `webapp/reports/schAdhByRouteData.jsp`.*

**[WEB-122]** (Extended) `reports/schAdhByRouteChart.jsp` MUST show a
horizontal bar chart with one bar per route, each bar stacked to 100 % in
the order late, on time, early, with these exact figures:

1. Each segment's size is the category's share of `total`; its annotation
   is the percentage with one decimal and a `%` sign, omitted when the
   category's count is 0; its tooltip is
   `Late: <late> out of <total> stops` (and likewise `On time: ...` and
   `Early: ...`).
2. When more than one route is returned, an extra bar labelled `Combined`
   sums the counts of all routes. Its denominator is the sum of the three
   category sums (early + on time + late), which it also shows as the
   `<total>` of its tooltips. Unlike a route's bar it annotates all three
   segments even when a count is 0 (`0.0%`).
3. A subtitle reads `<allowableEarly> min early to <allowableLate> min late`
   and, on a second line, `<beginDate>` followed by ` (+<numDays> days)` and
   the time window when one was given.
4. When the data request fails, the page shows
   `No data for requested parameters. Hit back button to try other parameters.`

*Source: `webapp/reports/schAdhByRouteChart.jsp`.*

> **Quirk.** The subtitle shows the minutes as typed, not as truncated by
> WEB-104. The chart page fails with a server error when `beginTime` or
> `endTime` is absent from the request (as opposed to empty).

**[WEB-124]** (Extended) `reports/schAdhByStopData.jsp` MUST return one
object per direction and stop with members `early`, `ontime`, `late`,
`total` (computed exactly as in WEB-121), `stop_name` and `direction_id`:

```sql
SELECT <early>, <ontime>, <late>, COUNT(*) AS total,
       s.name AS stop_name, ad.directionid AS direction_id
FROM ArrivalsDepartures ad, Stops s
WHERE ad.configRev = s.configRev
  AND ad.stopId = s.id
  AND ad.scheduledTime IS NOT NULL
  <route clause on ad>
  <time-range clause on ad.time, maxNumDays = 7>
GROUP BY directionid, s.name, ad.stopOrder
ORDER BY directionid, ad.stopOrder, s.name
```

Rows are ordered by direction and then by `stopOrder`, the stop's position
in the route's merged stop list for that direction (DATA-055). A stop served at two different positions in the same direction
appears twice. The response carries `Access-Control-Allow-Origin: *`; the
by-route endpoint of WEB-121 does not.
*Source: `webapp/reports/schAdhByStopData.jsp`; `webapp/reports/schAdhByRouteData.jsp`.*

**[WEB-125]** (Extended) `reports/schAdhByStopChart.jsp` MUST show the title
`Schedule Adherence for <route name>` (the route's `name` from
`GET {api}/command/routes?r=<r>`) and one stacked bar chart per direction,
with one bar per stop in the order returned, a final bar labelled `Total: `
summing that direction, and tooltips of the form
`Late: <late> out of <total> times`.
*Source: `webapp/reports/schAdhByStopChart.jsp`.*

> **Quirk.** The page has chart containers only for direction identifiers
> `0` and `1`. Rows with another direction identifier, or a null one, are
> not drawn. A port SHOULD draw one chart per distinct direction.

**[WEB-126]** (Extended) `reports/schAdhByTimeData.jsp` MUST return a
histogram of schedule deviation in 30-second buckets, as objects with
members `counts_per_time_period` and `time_period`, ordered by
`time_period`:

```sql
SELECT COUNT(*) AS counts_per_time_period,
       FLOOR(EXTRACT(EPOCH FROM (scheduledTime - time)) / 30) * 30 AS time_period
FROM ArrivalsDepartures ad
WHERE ad.scheduledTime IS NOT NULL
  AND ABS(EXTRACT(EPOCH FROM (scheduledTime - time))) < 3600
  <route clause on ad>
  <time-range clause on ad.time, maxNumDays = 7>
GROUP BY time_period
ORDER BY time_period
```

The deviation is `scheduledTime - time` in seconds, so a positive value is
early. `time_period` is the lower edge of the bucket: bucket `b` holds
deviations `d` with `b ≤ d < b + 30`. Deviations of an hour or more in
either direction are excluded. Buckets with no rows are absent. The response
carries `Access-Control-Allow-Origin: *`. `allowableEarly` and
`allowableLate` are read but do not affect this query.
*Source: `webapp/reports/schAdhByTimeData.jsp`.*

> **Quirk.** The MySQL form writes `UNIX_TIMESTAMP (scheduledTime-time)`,
> which does not compute an interval in seconds. Treat the PostgreSQL form
> as the definition.

**[WEB-127]** (Extended) `reports/schAdhByTimeChart.jsp` MUST draw the
histogram of WEB-126 as a column chart, with these rules:

1. Buckets with `time_period < -1800` or `time_period > 1200` are not
   drawn.
2. A bucket is coloured late when `time_period / 60 < -allowableLate`;
   otherwise on time when `time_period / 60 < allowableEarly`; otherwise
   early. `allowableEarly` and `allowableLate` are the minutes as
   submitted, not truncated.
3. Each column is annotated with its count. For a negative bucket `b` its
   tooltip reads
   `<count> stops for vehicles that are <-(b+30)>s to <-b>s late. `; for a
   non-negative bucket it reads
   `<count> stops for vehicles that are <b>s to <b+30>s early. `.
4. The horizontal axis is in minutes (`time_period / 60`) and is titled
   `Minutes vehicle late (negative) or early (positive)`.

*Source: `webapp/reports/schAdhByTimeChart.jsp`.*

**[WEB-128]** (Extended) The colours used for the three categories in the
SQL schedule-adherence charts and in the prediction-accuracy range chart
MUST be: late `#F0DB56` (yellow), on time `#6FD656` (green), early
`#E84D5F` (red).
*Source: `schAdhByRouteChart.jsp`, `schAdhByStopChart.jsp`, `schAdhByTimeChart.jsp`, `predAccuracyRangeChart.jsp`.*

### 3.11 Schedule adherence box plots and summary (`ScheduleAdherenceController`)

These endpoints use the opposite sign from section 3.10: here schedule
adherence is `time - scheduledTime`, so a **positive** value is **late**.

**[WEB-130]** (Extended) The controller reads three settings:
`transitclock.web.scheduleEarlyMinutes` (default `-120`),
`transitclock.web.scheduleLateMinutes` (default `420`) and
`transitme.web.userPredictionLimits` (default `false`). Despite their
names, the first two hold **seconds**: the early limit is 120 seconds early
and the late limit is 420 seconds late.
*Source: `reports/ScheduleAdherenceController.java` static fields, `getScheduleEarlySeconds()`, `getScheduleLateSeconds()`.*

> **Quirk.** The third parameter's prefix is misspelled (`transitme`). A
> port MUST accept the misspelled name for compatibility with existing
> configuration files and MAY also accept `transitclock.web.userPredictionLimits`.

**[WEB-131]** (Extended) The grouped schedule-adherence query takes a start
date, a number of days, a start and end time of day (`HH:mm:ss`), a group
column (`routeId` or `stopId`), an optional list of identifiers, a
`byGroup` flag and an optional data type. It MUST evaluate:

```sql
-- byGroup = true
SELECT <g> AS <g>, count(*) AS count, avg(time - scheduledTime) AS scheduleAdherence
-- byGroup = false
SELECT routeId AS routeId, stopId AS stopId, tripId AS tripId,
       (time - scheduledTime) AS scheduleAdherence

FROM ArrivalsDepartures
WHERE time BETWEEN :startDate AND :endDate          -- endDate = startDate + numDays × 24 h
  AND scheduledTime IS NOT NULL
  AND cast(time AS time) BETWEEN cast(:startTime AS time) AND cast(:endTime AS time)
  [AND isArrival = true]     -- data type "arrival"
  [AND isArrival = false]    -- data type "departure"
  [AND <g> IN (:ids)]        -- when the list has at least one non-blank identifier
[GROUP BY <g>]               -- byGroup = true
```

Blank identifiers are dropped from the list first. There is no ORDER BY.
`scheduleAdherence` is in seconds.
*Source: `ScheduleAdherenceController.java` `groupScheduleAdherence()`.*

> **Quirk.** On PostgreSQL `time - scheduledTime` is an `interval`, and the Java
> returns it as an object of interval parts (`hours`, `minutes`, `seconds`,
> `value`, …) under the lower-cased member name `scheduleadherence`, not as a
> number (observed). A port MUST return a number of seconds, for example
> `EXTRACT(EPOCH FROM (time - scheduledTime))`, under the names of WEB-132.

**[WEB-132]** (Extended) `reports/data/routeScheduleAdherence.jsp` and
`reports/data/stopScheduleAdherence.jsp` MUST run WEB-131 grouped by
`routeId` and `stopId` respectively, and return the rows as a JSON array of
objects. Parameters:

| Parameter | Meaning |
|---|---|
| `beginDate` | start date, parsed with the pattern `yyyy-MM-dd` |
| `numDays` | integer |
| `beginTime`, `endTime` | `HH:mm`; `:00` is appended; absent means `00:00:00` and `23:59:59` |
| `byGroup` | `true` for one aggregated object per group |
| `datatype` | empty, `arrival` or `departure` |
| `routeIds` / `stopIds` | comma-separated identifiers; absent means all |

With `byGroup=true` each object has members `<g>`, `count` and
`scheduleAdherence`; otherwise `routeId`, `stopId`, `tripId` and
`scheduleAdherence`. In the Java system these endpoints take no `a` and use the
database of WEB-081. A port MUST accept `a` and use that agency's database
(WEB-080), and the pages of WEB-133 MUST require `a` and pass it on.
*Source: `webapp/reports/data/routeScheduleAdherence.jsp`, `stopScheduleAdherence.jsp`; `ScheduleAdherenceController.java` `routeScheduleAdherence()`, `stopScheduleAdherence()`.*

> **Quirk (broken as shipped).** The pages that call these endpoints use
> the date widget, which submits `MM-dd-yyyy`. The endpoint parses that
> leniently as `yyyy-MM-dd`, so `06-20-2016` is read as year 6, month 20,
> day 2016 and resolves to a date in the first century. The query then
> matches nothing. A port MUST parse `MM-dd-yyyy` here as everywhere else.

> **Quirk.** An empty `beginTime` is compared with `==` against an empty
> string literal, which is false in Java for a parameter value, so an empty
> (as opposed to absent) time becomes `:00`, an invalid time. The
> identifier list of the stop endpoint and of the member names in the
> PostgreSQL result (lower-cased, WEB-085) were not checked individually.

**[WEB-133]** (Extended) `reports/routeScheduleAdherence.jsp` and
`reports/stopScheduleAdherence.jsp` MUST offer: the date-and-days widget, a
data-type selector (all, `arrival`, `departure`), and a two-step workflow.

1. "Get route data" (or "Get stop data") fetches the endpoint of WEB-132
   with `byGroup=true`.
2. The user sets a minimum `count` (groups with `count` not greater than
   it are dropped), a number `N` (default 5), and a ranking: best (smallest
   absolute adherence), worst (largest absolute adherence), earliest (most
   negative) or latest (most positive). The page selects `N` groups.
3. "Plot" fetches the endpoint again with the selected identifiers in
   `routeIds` or `stopIds` and without `byGroup`, and draws one box per
   group showing the minimum, maximum and median of its `scheduleAdherence`
   values, with the vertical axis titled `Adherence (sec)`.

Neither page is linked from any navigation.
*Source: `webapp/reports/routeScheduleAdherence.jsp`, `stopScheduleAdherence.jsp`; `webapp/reports/javascript/scheduleAdherence.js`.*

> **Quirk.** The box's quartile marks are not quartiles: the script takes
> the median of the first four sorted values and the median of the values
> from index 3 onward. A port SHOULD compute real quartiles.

**[WEB-135]** (Extended) `reports/data/summaryScheduleAdherence.jsp` MUST
return a JSON array of four integers
`[count, earlyPercent, onTimePercent, latePercent]` for the stop events
selected by:

| Parameter | Meaning |
|---|---|
| `beginDate`, `numDays`, `beginTime`, `endTime` | as WEB-132 |
| `allowableEarly` | minutes; the early limit is `allowableEarly × 60` seconds; default limit `-60.0` |
| `allowableLate` | minutes; the late limit is `allowableLate × 60` seconds; default limit `60.0` |
| `r` | comma-separated route identifiers matched against `routeId`; absent means all |

*Source: `webapp/reports/data/summaryScheduleAdherence.jsp`; `reports/ScheduleAdherenceController.java` `groupScheduleAdherence()`.*

> **Quirk.** The endpoint's only caller is the range chart page (WEB-148),
> which passes on its own `r`, and the route selector fills that with the
> route *short name* (WEB-097). The summary therefore filters `routeId` by a
> short name: for an agency whose route identifiers differ from its short
> names it counts nothing, while the chart above it, which matches on
> identifier or short name (WEB-141), has data. A port MUST match on
> identifier or short name here as well.

**[WEB-136]** (Extended) The summary MUST be computed as follows.

1. The early limit and late limit are the request's limits when
   `transitme.web.userPredictionLimits` is true; otherwise they are
   `transitclock.web.scheduleEarlyMinutes` and
   `transitclock.web.scheduleLateMinutes` (so `-120` and `420` by default)
   and the request's limits are ignored.
2. Run WEB-131 grouped by `routeId` with `byGroup = false` and no data
   type, restricted to the given routes.
3. For each row with adherence `d` seconds: `d > lateLimit` → late;
   otherwise `d < earlyLimit` → early; otherwise on time.
4. Each percentage is `(1.0 - (count - x) / count) × 100` evaluated in
   IEEE-754 double arithmetic and then truncated toward zero to an
   integer, where `x` is the category's count.
5. With `count = 0` the divisions yield NaN, which truncates to 0, so the
   result is `[0, 0, 0, 0]`.

*Source: `ScheduleAdherenceController.java` `routeScheduleAdherenceSummary()`.*

> **Quirk (broken on PostgreSQL).** The Java looks each row's value up under
> `scheduleAdherence`, but PostgreSQL returned it as `scheduleadherence`
> (WEB-131). The endpoint therefore fails with a null-pointer error (HTTP 500)
> whenever at least one row matches, and the line under the range chart
> (WEB-148) never shows data. A port MUST implement the steps above.

> **Quirk.** The formula in step 4 is not `x × 100 / count`. Floating-point
> error makes some results one lower than the exact percentage: 1 of 10
> gives 9, not 10 (AT-WEB-042). The three percentages need not sum to 100.
> A port MAY compute `floor(x × 100 / count)` if it documents the
> difference.

> **Quirk.** When the request's limits are honored, the early limit
> supplied by the prediction-accuracy forms is positive (`1.0` minute → 60
> seconds), while the comparison `d < earlyLimit` needs a negative number
> to mean "early". With a positive early limit, every event less than 60
> seconds late, including all on-time and slightly early events, is
> classified early. The default configuration ignores the request's limits
> and is unaffected.

### 3.12 Prediction accuracy reports

All four reports read the `PredictionAccuracy` table, whose rows pair a
prediction with the arrival or departure that later occurred (see
`09-travel-times-and-prediction-accuracy.md`).

**[WEB-140]** (Extended) The range, interval and scatter reports share
these parameters:

| Parameter | Meaning |
|---|---|
| `a` | agency |
| `beginDate`, `numDays` | date range; `numDays` at most 31 for range and interval (a larger value is an error, not reduced), at most 30 for scatter |
| `beginTime`, `endTime` | optional time-of-day window on `arrivalDepartureTime` |
| `r` | route; repeated values allowed for range and interval; a value that is blank after trimming means all routes |
| `source` | WEB-098 |
| `predictionType` | WEB-099 |

*Source: `webapp/reports/predAccuracyRangeData.jsp`, `predAccuracyIntervalsData.jsp`, `predAccuracyScatterData.jsp`.*

**[WEB-141]** (Extended) The range and interval reports MUST select
prediction-accuracy samples with this query (PostgreSQL form), each sample
being a prediction length in whole seconds, an accuracy in whole seconds,
and a source name:

```sql
SELECT to_char(predictedTime - predictionReadTime, 'SSSS')::integer AS predLength,
       predictionAccuracyMsecs / 1000 AS predAccuracy,
       predictionSource AS source
FROM predictionAccuracy
WHERE arrivalDepartureTime BETWEEN :beginDate
                               AND TIMESTAMP '<beginDate>' + INTERVAL '<numDays> day'
  [AND arrivalDepartureTime::time BETWEEN :beginTime AND :endTime]
  AND predictedTime - predictionReadTime < '00:15:00'
  [AND (routeId = :r1 OR routeShortName = :r1 OR routeId = :r2 OR routeShortName = :r2 ...)]
  [<source condition, WEB-142>]
  [<prediction-type condition, WEB-143>]
```

1. Only predictions made less than 15 minutes ahead are included.
2. `predictionAccuracyMsecs / 1000` is integer division: the accuracy is
   truncated toward zero to whole seconds.
3. The time-of-day condition is added when either `beginTime` or `endTime`
   is non-empty; the missing one defaults to `00:00:00` or `23:59:59`. A
   non-empty `beginTime` that does not match `digits:digits` is an error in
   Java (`begin time "<x>" is not valid.`); a port accepts the forms of
   WEB-093, so also `HH:mm:ss`.
4. The route condition is added when the first `r` value is non-blank. A
   route matches on either its identifier or its short name.
5. `numDays` greater than 31 is an error.

*Source: `reports/PredictionAccuracyQuery.java` `doQuery()`.*

> **Quirk.** The MySQL form binds one date for two placeholders and adds
> `AND predictionSource <> 'MBTA_seconds'`; it cannot run. Blank values
> among several `r` values are counted in the SQL text but skipped when
> binding, which also fails. Conversely, when the first `r` value is blank
> and a later one is not, no route condition is written but the later
> values are still bound, which fails as well (a SQL error, so HTTP 400
> from the endpoints). The time-of-day bounds are bound through a
> conversion that depends on the server's time zone offset. Treat the
> PostgreSQL form with one or more non-blank routes as the definition.

**[WEB-142]** (Extended) The source condition MUST be: no condition when
`source` is empty or absent; `predictionSource = 'Transitime'` when
`source` equals `Transitime`; `predictionSource <> 'Transitime'` for any
other value. See the quirk under WEB-098.
*Source: `PredictionAccuracyQuery.java` `doQuery()`.*

> **Quirk.** No row written by the current Core has the source
> `Transitime`: Core records its own predictions with the source
> `TransitClock` (`09-travel-times-and-prediction-accuracy.md`,
> "Prediction accuracy: sampling TransitClock's own predictions"). The
> condition `predictionSource = 'Transitime'` therefore selects nothing
> that the current Core wrote, and `predictionSource <> 'Transitime'`
> selects every row, Core's own and external feeds' alike. The same holds
> for the scatter plot (WEB-155) and the route performance table (WEB-165),
> which apply the same condition. A port MUST compare with the name that is
> actually stored.

**[WEB-143]** (Extended) The Java prediction-type condition is: no
condition when `predictionType` is empty or absent; otherwise
`affectedByWaitStop = true` when *`source`* equals `AffectedByWaitStop`,
and `affectedByWaitStop = false` in every other case. Because `source`
never has that value, any non-empty `predictionType` selects predictions
not affected by a wait stop, and a non-empty `predictionType` with an
absent `source` is a server error.
*Source: `PredictionAccuracyQuery.java` `doQuery()` (compares `predSource` where `predType` was intended); the same mistake is in `predAccuracyScatterData.jsp`.*

> **Quirk (bug).** A port MUST implement the intended behavior:
> `AffectedByWaitStop` → `affectedByWaitStop = true`,
> `NotAffectedByWaitStop` → `affectedByWaitStop = false`, and MUST note
> that "Affected by wait stop" results differ from the Java system's.

**[WEB-144]** (Extended) Samples MUST be grouped by source and then into
prediction-length buckets 30 seconds wide. The bucket index of a sample is
`(predLength + 15) / 30` in integer division, so bucket `k` is centred on
`30k` seconds and holds lengths from `30k - 15` to `30k + 14`; of the
non-negative lengths, bucket 0 holds 0 to 14. A sample whose index is
negative is discarded. Buckets 0 to 30 are reported, and a bucket is
labelled on the chart's horizontal axis by `k × 30 / 60.0` minutes (0.0,
0.5, ... 15.0).
*Source: `PredictionAccuracyQuery.java` `index()`, `addDataToMap()`, `MAX_PRED_LENGTH = 900`, `PREDICTION_LENGTH_BUCKET_SIZE = 30`.*

> **Quirk.** The integer division truncates toward zero, so a negative
> prediction length (a prediction read after the predicted time) from −1 to
> −44 seconds also has index 0 and is counted in bucket 0; only a length of
> −45 seconds or less has a negative index and is discarded. A port SHOULD
> discard every negative length.

#### Range chart

**[WEB-146]** (Extended) `reports/predAccuracyRangeData.jsp` MUST accept,
in addition to WEB-140, `allowableEarly` and `allowableLate` in minutes,
converted per WEB-104; the defaults are 60 seconds early and 240 seconds
late. Responses:

| Condition | Response |
|---|---|
| `a`, `beginDate` or `numDays` absent | HTTP 200, plain text naming the required parameters |
| `allowableEarly` or `allowableLate` not a number | HTTP 416 |
| no samples selected and the request has at least one `r` parameter (the forms always send one, WEB-097) | HTTP 416 with a message beginning `No data for beginDate=` |
| no samples selected and the request has no `r` parameter | unhandled; HTTP 500 (see quirk) |
| SQL error | Java: HTTP 400 with the database's message. A port answers as WEB-086 |
| date parse error or `numDays > 31` | unhandled; HTTP 500 |
| success, with or without `r` | HTTP 200, Google DataTable JSON (WEB-147), `Access-Control-Allow-Origin: *` |

*Source: `webapp/reports/predAccuracyRangeData.jsp`.*

> **Quirk (bug).** The "no data" message lists the `r` values, and the Java
> builds that list without checking that the parameter is present. A request
> with no `r` parameter that selects no samples therefore fails with a
> null-pointer error, which is not one of the errors the endpoint handles,
> and the answer is HTTP 500 through WEB-007 instead of 416. A request with
> no `r` that does select samples succeeds. The interval endpoint (WEB-150)
> has the same defect. A port MUST give the no-data answer identically with
> and without `r`.

> **Porting note.** HTTP 416 (Range Not Satisfiable) is a misuse. A port
> SHOULD use 400 for invalid parameters and 200 with an empty table, or
> 404, for no data, and update the page script, which only distinguishes
> success from failure.

**[WEB-147]** (Extended) The range table MUST have seven columns: an
unlabelled number (prediction length in minutes); then three pairs of a
number column and a tooltip column, labelled
`Earlier than predicted (more than <E> secs early)`,
`Within Bounds (<E> secs early to <L> secs late)` and
`Later than predicted (more than <L> secs late)`, with `E` and `L` the
allowable early and late seconds. For each bucket 0 to 30 that has at least
one sample it has one row. With `n` the number of samples in the bucket and
`acc` each sample's accuracy in seconds:

1. `acc < -E` → too early.
2. otherwise `acc < L` → within bounds.
3. otherwise → too late.

The row's cells are: minutes; `100 × tooEarly / n`;
`Earlier than predicted: <tooEarly> points, <pct>%`; `100 × ok / n`;
`Within Bounds: <ok> points, <pct>%`; `100 × tooLate / n`;
`Too Late: <tooLate> points, <pct>%`. Percentages are written with one
decimal digit. An accuracy exactly `-E` is within bounds; an accuracy
exactly `L` is too late.
*Source: `reports/PredAccuracyRangeQuery.java` `addCols()`, `addRows()`.*

> **Quirk.** The Java appends an eighth cell,
> `Later than predicted: <tooLate> points, <pct>%`, beyond the seven
> declared columns. When the selection contains more than one prediction
> source, the table is built from only one of them, chosen by hash-map
> iteration order. A port MUST emit seven cells and SHOULD either require a
> single source or combine all sources, stating which.

**[WEB-148]** (Extended) `reports/predAccuracyRangeChart.jsp` MUST draw the
table of WEB-147 as a stacked column chart with horizontal axis
`Prediction Length (minutes)` from 0 to 15 and vertical axis
`% of Predictions Within Range`. Its title is
`Prediction Accuracy Range for <agency name>`, followed when present by
`, route <r>` for one route or `, routes <r1> & <r2> ...` for several,
`, <source> predictions`,
`, <beginDate> for <numDays> day(s)` and `, <beginTime> to <endTime>`.
Below the chart it MUST show the result `[n, e, o, l]` of
`reports/data/summaryScheduleAdherence.jsp`, called with the same
parameters, as `Schedule Adherence over <n> arrival and departures` and
`Early: <e>% OnTime: <o>% Late: <l>%`.
*Source: `webapp/reports/predAccuracyRangeChart.jsp`.*

> **Quirk.** For several routes the Java appends the plural `s` after the
> space instead of before it, printing `, route s5A & 7` for routes `5A`
> and `7`. It prints the route part whenever the first `r` value is not the
> empty string, so the forms' "all routes" value, a single space (WEB-097),
> gives `, route ` followed by that space. The interval and scatter chart
> pages build their titles with the same code. A port SHOULD print
> `, routes 5A & 7` and nothing for all routes.

#### Interval chart

**[WEB-150]** (Extended) `reports/predAccuracyIntervalsData.jsp` MUST
accept, in addition to WEB-140:

| Parameter | Values | Default |
|---|---|---|
| `intervalsType` | `PERCENTAGE`, `STD_DEV`, `BOTH`; any other value is `PERCENTAGE` | `PERCENTAGE` |
| `intervalPercentage1` | percentage 0–100 | form default `70`; endpoint default `0.68` when absent |
| `intervalPercentage2` | percentage 0–100, optional | none |

It responds as WEB-146: HTTP 416 for an unparsable percentage or no data; the
HTTP 500 of the quirk under WEB-146 for no data when the request has no `r`
parameter; and the answer of WEB-086 to a SQL error. On success it returns the
table of WEB-151.
*Source: `webapp/reports/predAccuracyIntervalsData.jsp`, `predAccuracyIntervalsParams.jsp`; `PredictionAccuracyQuery.java` `IntervalsType.createIntervalsType()`.*

> **Quirk.** The endpoint default `0.68` is on a 0–100 scale, so it means
> 0.68 %, not 68 %. In the form, the prediction-type selector is labelled
> "Prediction Source".

**[WEB-151]** (Extended) The interval table MUST have an unlabelled number
column (prediction length in minutes) and then, for each source: a number
column labelled with the source name, two interval columns, and two more
interval columns when `intervalsType` is not `PERCENTAGE` or when
`intervalPercentage2` is given and non-zero. It has exactly 31 rows, one
per bucket 0 to 30. For each source in a row:

1. If the bucket has fewer than 5 samples: null cells.
2. Otherwise sort the samples ascending and let `mean` be their arithmetic
   mean and `sd` their sample standard deviation (divisor `n - 1`). The
   value cell is `round(mean)`.
3. First interval pair: for `PERCENTAGE`, `lower(p1)` and `upper(p1)`
   (WEB-152); otherwise `round(mean - sd)` and `round(mean + sd)`.
4. Second interval pair: for `PERCENTAGE`, `lower(p2)` and `upper(p2)`
   when `p2` is given and non-zero, otherwise no cells; for `STD_DEV`,
   `round(mean - 1.5 × sd)` and `round(mean + 1.5 × sd)`; for `BOTH`,
   `lower(0.68)` and `upper(0.68)`.

`round` is round-half-up to an integer (Java `Math.round`). The result is
absent (no data) when no samples were selected.
*Source: `reports/PredAccuracyIntervalQuery.java` `addCols()`, `addRows()`; `transitclock` `statistics/Statistics.java` `mean()`, `getSampleStandardDeviation()`.*

> **Quirk.** A bucket with too few samples gets three null cells whether
> the source has three or five columns, so rows can be shorter than the
> column list. `BOTH` passes `0.68` to functions that expect a percentage,
> giving one or a few samples around the middle (WEB-152) rather than a 68 %
> band. A port MUST pad
> rows to the column count and SHOULD use 68 for `BOTH`.

**[WEB-152]** (Extended) For a sorted list of `n` samples and a percentage
`p` (0–100), with `f = p / 100`:

- `lower(p)` is the sample at zero-based index `trunc(n × (1 - f) / 2)`.
- `upper(p)` is the last sample when `p = 100`, otherwise the sample at
  zero-based index `trunc(n × (f + (1 - f) / 2))`.
- Both are absent when `p` is 0 or not a number.

*Source: `PredAccuracyIntervalQuery.java` `getMin()`, `getMax()`.*

**[WEB-153]** (Extended) `reports/predAccuracyIntervalsChart.jsp` MUST draw
the table of WEB-151 as a line chart with one line per source and its
intervals as shaded bands, horizontal axis 0 to 15 minutes, vertical axis
titled
`Prediction Accuracy (secs) (postive means vehicle later than predicted)`
from -120 to 300, with gaps from null cells interpolated.
*Source: `webapp/reports/predAccuracyIntervalsChart.jsp`.*

#### Scatter plot

**[WEB-155]** (Extended) `reports/predAccuracyScatterData.jsp` MUST return
Google DataTable JSON with one row per prediction: prediction length in
seconds and accuracy in seconds. Semantics (PostgreSQL form):

```sql
SELECT to_char(predictedTime - predictionReadTime, 'SSSS')::integer AS predLength,
       predictionAccuracyMsecs / 1000 AS predAccuracy
FROM PredictionAccuracy
WHERE 1 = 1
  <time-range clause on arrivalDepartureTime, maxNumDays = 30>
  AND to_char(predictedTime - predictionReadTime, 'SSSS')::integer < 900
  [AND routeId = '<r>']                 -- when r is non-blank
  [<source condition, WEB-142>]
  [<prediction-type condition, WEB-143>]
  AND predictionSource <> 'MBTA_seconds'
```

The table is built by the generic conversion of WEB-088, so it has two
number columns labelled with the result's column labels as the database
reports them (`predlength` and `predaccuracy` if PostgreSQL folds them to
lower case, as WEB-085 expects). `numDays` greater than 31 is an
error before the query runs; a value of 31 is silently reduced to 30 by
the time-range clause. Responses:

| Condition | Response |
|---|---|
| `a` absent, or not a known agency | unhandled; HTTP 500 (the agency is looked up before the parameters are checked) |
| `beginDate` or `numDays` absent | HTTP 200, plain text naming the required parameters |
| `numDays > 31` | unhandled; HTTP 500 |
| SQL error | Java: unhandled; HTTP 500 (the range and interval endpoints answer 400). A port answers as WEB-086 |
| no rows | HTTP 400 with a message beginning `No data for beginDate=` |
| success | HTTP 200, Google DataTable JSON, `Access-Control-Allow-Origin: *` |

*Source: `webapp/reports/predAccuracyScatterData.jsp`; `reports/ChartGenericJsonQuery.java` `getJsonString()`.*

> **Quirk.** The route filter here matches `routeId` only, while the form's
> selector submits the route *short name*; for agencies whose route
> identifiers and short names differ the filter matches nothing. The
> `tooltips` form field is read but the tooltip column is never produced.
> A port MUST match on identifier or short name as in WEB-141.

> **Quirk.** The `MBTA_seconds` exclusion (here, in the CSV report and in
> the MySQL form of WEB-141) is an agency-specific leftover. A port MAY
> drop it.

**[WEB-156]** (Extended) `reports/predAccuracyScatterChart.jsp` MUST draw
the rows of WEB-155 as a scatter chart with horizontal axis
`Prediction Time (secs)` from 0 to 900 with a tick every 60, vertical axis
from -360 to 360, and point size 2.
*Source: `webapp/reports/predAccuracyScatterChart.jsp`.*

#### CSV download

**[WEB-160]** (Extended) `reports/predAccuracyCsv.jsp` MUST return the
selected prediction-accuracy rows as CSV (WEB-089) with the response
headers `Content-Type: application/csv` and
`Content-Disposition: filename=predAccuracy.csv`. Parameters: `a`,
`beginDate`, `numDays` (all required; when one is absent the body is
`For predAccuracyCsv.jsp must specify parameters 'a' (agencyId), 'beginDate', and 'numDays'.`),
optional `beginTime`, `endTime` (defaults `00:00:00` and `23:59:59` when
only one is given) and optional `r`. Semantics (PostgreSQL form):

```sql
SELECT to_char(predictedTime - predictionReadTime, 'SSSS')::integer AS pred_length_secs,
       predictionAccuracyMsecs / 1000 AS accuracy_secs,
       predictedTime        AS predicted_time,
       arrivalDepartureTime AS actual_time,
       predictionreadtime   AS prediction_read_time,
       predictionSource     AS source,
       routeId              AS route,
       directionId          AS direction,
       tripId               AS trip,
       stopId               AS stop,
       vehicleId            AS vehicle,
       affectedByWaitStop   AS affected_by_wait_stop
FROM PredictionAccuracy
WHERE arrivalDepartureTime BETWEEN '<beginDate>'
                               AND TIMESTAMP '<beginDate>' + INTERVAL '<numDays> day'
  [AND arrivalDepartureTime::time BETWEEN '<beginTime>' AND '<endTime>']
  AND predictedTime - predictionReadTime < '00:15:00'
  [AND routeShortName = '<r>']          -- when r is non-blank
  AND predictionSource <> 'MBTA_seconds'
```

The header line is
`pred_length_secs,accuracy_secs,predicted_time,actual_time,prediction_read_time,source,route,direction,trip,stop,vehicle,affected_by_wait_stop`.
There is no ORDER BY, no row limit and no limit on `numDays`.
*Source: `webapp/reports/predAccuracyCsv.jsp`; `transitclock` `db/GenericCsvQuery.java`.*

> **Quirk.** The route is *filtered* by short name but *reported* by
> identifier. The MySQL form omits the time-of-day filter and reports the
> prediction length as a raw datetime difference. A port SHOULD cap
> `numDays` at 31 like the other prediction-accuracy reports and stream
> the result.

### 3.13 Route performance table

**[WEB-165]** (Extended) `reports/routePerformanceData.jsp` MUST return a
JSON array of objects `{routeId, performance}`, one per route, ordered by
`performance` descending:

```sql
SELECT routeId AS routeId, avg(predictionAccuracyMsecs) AS performance
FROM PredictionAccuracy
WHERE arrivalDepartureTime >= :startDate
  AND arrivalDepartureTime <= :endDate
  AND predictionAccuracyMsecs >= :msecLo
  AND predictionAccuracyMsecs <= :msecHi
  [<source condition, WEB-142, with the value bound>]
GROUP BY routeId
ORDER BY performance DESC
```

Parameters: `a`; `beginDate` and `beginTime` (the start instant is
`beginDate` at `beginTime`, or at `00:00:00` when `beginTime` is empty,
parsed with the pattern `yyyy-MM-dd HH:mm:ss`); `numDays`
(`endDate = startDate + numDays` calendar days); `allowableEarly` and
`allowableLate` in minutes, both required
(`msecLo = trunc(((allowableEarly × 60) × 1000) × −1)`,
`msecHi = trunc((allowableLate × 60) × 1000)`, in 64-bit floating point and in
this order: 8.7 minutes gives 522000, where a single multiplication by 60000
gives 521999); `source`; `predictionType`;
`endTime` is read and ignored.
*Source: `webapp/reports/routePerformanceData.jsp`; `reports/RoutePerformanceQuery.java` `query()`.*

> **Quirk (the report does not measure what its name says).** `performance`
> is the *mean accuracy in milliseconds of the predictions that fell inside
> the allowed window*. It is not the fraction of predictions inside the
> window. The page then displays it multiplied by 100 with a `%` sign. A
> port SHOULD define performance as
> `count(predictions inside the window) / count(all predictions)` per
> route, which is what the display implies, and MUST record that this
> departs from the Java output.

> **Quirk.** On PostgreSQL the Java returns the route member as `routeid` and
> `performance` as a JSON *string* (for example `"120000.000000000000"`). The
> page's script reads `routeId`, so it shows no route and links to
> `r=undefined`. A port MUST use the names above and a JSON number.

> **Quirk.** `predictionType` is compared by object identity and never
> matches, so the wait-stop filter is never applied. The date is parsed as
> `yyyy-MM-dd` while the form submits `MM-dd-yyyy`, with the consequence
> described under WEB-132. A database error while the query runs is
> logged and swallowed: the endpoint answers HTTP 200 with the body `[]`,
> which cannot be told apart from "no routes". Only a failure to open the
> database session produces HTTP 500 (and that through a null-pointer
> error raised while cleaning up, not through the original error). A port
> MUST report both as errors (WEB-086).

**[WEB-166]** (Extended) `reports/routePerformanceTable.jsp` MUST show a
form (date-and-days widget, prediction source, prediction type, allowable
early and late) and an "Update report" button. Pressing it fetches
`reports/routePerformanceData.jsp` with the form's fields and shows a
paged, sortable table with numbered rows and two columns: `Route`, whose
cell is the route identifier linking to
`reports/predAccuracyRangeChart.jsp?<form fields>&r=<routeId>`; and
`Performance`.
*Source: `webapp/reports/routePerformanceTable.jsp`; `webapp/reports/javascript/routePerformanceTable.js`.*

### 3.14 Schedule reports

**[WEB-170]** (Extended) `reports/scheduleHorizStopsReport.jsp?a=<id>&r=<route>`
MUST call `GET {api}/command/scheduleHorizStops` with the request's
parameters, show the title `Schedule For <routeName>`, and for each element
of `schedule[]` show a heading
`Direction <directionId>, Service: <serviceName>` and a table with:

1. A header row of the stop names (`stop[].stopName`), after an empty
   corner cell.
2. One row per element of `timesForTrip[]`. Its header cell is
   `Trip <tripShortName>` (or `Trip <tripId>` when there is no short name),
   or `Block <blockId>` when that trip name is longer than 6 characters; the
   space after `Trip` or `Block` is a non-breaking space in the HTML.
   Its cells are `time[].timeStr`, one per stop; a missing time is an empty
   cell.

*Source: `webapp/reports/scheduleHorizStopsReport.jsp`.*

**[WEB-171]** (Extended) `reports/scheduleVertStopsReport.jsp?a=<id>&r=<route>`
MUST call `GET {api}/command/scheduleVertStops` and show the same data
transposed: one header cell per element of `trip[]` (named as in WEB-170,
except that the word and the name are separated by a line break, not a space),
and one row per element of `timesForStop[]` with `stopName` followed by
`time[].timeStr`. The title is `Schedule for <routeName>` and each heading is
`Direction: <directionId>, Service: <serviceName>`.
*Source: `webapp/reports/scheduleVertStopsReport.jsp`.*

### 3.15 API-call pages

**[WEB-175]** (Extended) Each `*ApiParams.jsp` page under `reports/apiCalls/` MUST show a
form for one REST command and, on submit, navigate the browser to the REST
URL built from the form, so that the raw response is displayed. `format` is
`json` or `xml` unless noted. Optional fields are omitted from the URL when
empty.

| Page | URL opened |
|---|---|
| `agenciesApiParams.jsp` | `{apiAll}/command/agencies?format=` |
| `routeApiParams.jsp` | `{api}/command/routes?format=` |
| `routeDetailsApiParams.jsp` | `{api}/command/routesDetails?r=<r1>&r=<r2>...&format=` |
| `vehiclesApiParams.jsp` | `{api}/command/vehicles?r=<r>&format=` |
| `vehiclesDetailsApiParams.jsp` | `{api}/command/vehiclesDetails?r=<r>&format=` |
| `vehicleConfigsApiParams.jsp` | `{api}/command/vehicleConfigs?format=` |
| `predsByRouteStopApiParams.jsp` | `{api}/command/predictions?rs=<route>\|<stopId>[&numPreds=<n>]&format=` |
| `predsByLocApiParams.jsp` | `{api}/command/predictionsByLoc?lat=&lon=[&maxDistance=][&numPreds=]&format=` |
| `predsByLocForAllAgenciesApiParams.jsp` | `{apiAll}/command/predictionsByLoc?...` (same fields) |
| `tripApiParams.jsp` | `{api}/command/trip?tripId=&format=` |
| `tripWithTravelTimesApiParams.jsp` | `{api}/command/tripWithTravelTimes?tripId=&format=` |
| `blocksTerseApiParams.jsp` | `{api}/command/blocksTerse?blockId=&format=` |
| `blocksApiParams.jsp` | `{api}/command/blocks?blockId=&format=` |
| `serviceIdsApiParams.jsp` | `{api}/command/serviceIds?format=` |
| `serviceIdsCurrentApiParams.jsp` | `{api}/command/currentServiceIds?format=` |
| `calendarsApiParams.jsp` | `{api}/command/allCalendars?format=` |
| `calendarsCurrentApiParams.jsp` | `{api}/command/currentCalendars?format=` |
| `gtfsRealtimeTripUpdatesApiParams.jsp` | `{api}/command/gtfs-rt/tripUpdates?format=` (`binary` or `human`) |
| `gtfsRealtimeVehiclePositionsApiParams.jsp` | `{api}/command/gtfs-rt/vehiclePositions?format=` (`binary` or `human`) |
| `siriVehicleMonitoringApiParams.jsp` | `{api}/command/siri/vehicleMonitoring?r=&format=` |
| `siriStopMonitoringApiParams.jsp` | `{api}/command/siri/stopMonitoring?r=&s=[&numPreds=]&format=` |
| `horizStopsScheduleApiParams.jsp` | `{api}/command/scheduleHorizStops?r=&format=` |
| `vertStopsScheduleApiParams.jsp` | `{api}/command/scheduleVertStops?r=&format=` |
| `resetVehicleApiParams.jsp` | `{api}/command/resetVehicle?v=&format=` |

*Source: the named files under `webapp/reports/apiCalls/`.*

> **Quirk.** Field values are concatenated into the URL without URL
> encoding (the `|` in `rs` is sent literally). The scripts of the two
> GTFS-realtime pages read the value of a route selector that those pages
> do not contain, and do not use it. Several of these pages
> reference a Select2 stylesheet path that does not exist in the WAR. A
> port MUST URL-encode the values.

**[WEB-176]** (Extended) The reset-vehicle page MUST issue the
`resetVehicle` command for the entered vehicle identifier. See
`12-realtime-feeds-and-commands.md` for the command's effect.
*Source: `webapp/reports/apiCalls/resetVehicleApiParams.jsp`.*

> **Security note.** This operation changes state. A port SHOULD require POST
> and an authenticated user.

### 3.16 Maps

All maps draw on raster tiles. The REST response fields named here are
defined in `11-rest-api.md`.

**[WEB-198]** (Extended) The live map, the schedule-adherence map, the
smartphone map and the historical AVL map MUST load tiles from the URL template
`transitclock.web.mapTileUrl` and include the text
`transitclock.web.mapTileCopyright` in the map's attribution. The attribution
reads `© OpenStreetMap & CC-BY-SA, Tiles © <mapTileCopyright>`, except on the
schedule-adherence map, where its wording MAY differ.
*Source: `transitclock` `web/WebConfigParams.java`; `webapp/maps/map.jsp`, `schAdhMap.jsp`, `smartphoneMap.jsp`; `webapp/reports/avlMap.jsp`; `webapp/map/javascript/avlMap.js`.*

#### Live map

**[WEB-200]** (Extended) `maps/map.jsp` MUST accept these parameters:

| Parameter | Meaning |
|---|---|
| `a` | agency (required) |
| `r` | route identifier or short name; when absent a route selector is shown |
| `s` | stop identifier to emphasize |
| `tripPattern` | trip pattern identifier to emphasize |
| `verbose` | `true` adds diagnostic fields to popups |
| `showUnassignedVehicles` | present: also show vehicles with no assignment |

*Source: `webapp/maps/map.jsp` header comment and script.*

**[WEB-201]** (Extended) On load the live map MUST call
`GET {api}/command/agencyGroup`. From `agency[0]` it takes
`timezoneOffsetMinutes` (used to show times in the agency's zone) and
`extent` (`minLat`, `minLon`, `maxLat`, `maxLon`), to which the map is
fitted when no `r` was given. When the agency list is empty the map is
fitted to the box (25, -130)–(55, -70).
*Source: `maps/map.jsp` `agencyGroup` callback.*

**[WEB-202]** (Extended) Without `r`, the live map MUST fill a searchable
route selector from `GET {api}/command/routes?keepDuplicates=true` (option
value `id`, label `name`). Selecting a route removes all vehicle markers,
loads `GET {api}/command/routesDetails?r=<id>`, resets the polling interval
to its minimum (WEB-204) and polls immediately. With `r`, the selector is
hidden and the map loads
`GET {api}/command/routesDetails?r=<r>[&s=<s>][&tripPattern=<tripPattern>]`.
*Source: `maps/map.jsp`.*

**[WEB-203]** (Extended) From a `routesDetails` response the live map MUST
draw, for `routes[0]`: each `shape[]` as a line through its `loc[]` points,
and each `direction[].stop[]` as a dot. A shape or stop whose `minor` flag
is set is drawn de-emphasized. The map is then fitted to the non-minor
stops and, when present, `locationOfNextPredictedVehicle`. In verbose mode
a shape's popup shows its `tripPattern` and `headsign`.
*Source: `maps/map.jsp` `routeConfigCallback()`.*

**[WEB-204]** (Extended) The live map MUST poll vehicles with
`GET {api}/command/vehiclesDetails?r=<route>[&s=<s>&numPreds=2][&r=]`
(the trailing empty `r=` is added for `showUnassignedVehicles`) under these
timing rules:

1. A request times out after 6000 ms.
2. The next poll is scheduled when the request is *sent*, not when it
   returns, after the current polling interval.
3. The polling interval starts at 1000 ms. After a response in which no
   vehicle is new and no vehicle's `loc.time` differs from the previous
   response, the interval doubles, up to 20 000 ms.
4. The interval returns to 1000 ms only when the user selects a route.
5. Every 300 ms the page checks the time of the last successful response;
   if it is more than 30 000 ms old, all vehicle markers are removed, and
   with each marker its own vehicle popup if open. An open stop-prediction
   popup (WEB-207) is not removed and goes on refreshing.

*Source: `maps/map.jsp` `updateVehiclesUsingApiData()`, `vehicleLocationsCallback()`, `hideThingsIfStale()`.*

> **Quirk.** The interval never shrinks when fresh data arrives, so after
> one quiet period the map polls every 20 seconds until a route is
> selected again. Before a route is selected the URL contains the literal
> text `null` in place of the route parameter. A port SHOULD reset the
> interval to the minimum whenever a response contains new data.

**[WEB-205]** (Extended) For each vehicle in a response the live map MUST:
skip it when `scheduleBased` is set; create a marker at `loc.lat`,
`loc.lon` when the vehicle is new; otherwise move its marker to the new
position in `n` steps 60 ms apart by linear interpolation. When both the
old and the new position are inside the visible map, `n` is the larger of
the horizontal and vertical screen-pixel distances between them, at least 1
and at most 10; otherwise `n` is 1. Markers of
vehicles absent from the response are removed. The marker's icon is chosen
by `vehicleType` (`0` streetcar, `1` subway, `2` rail, `4` ferry, anything
else bus); its emphasis by `uiType` (`secondary`, `minor`; absent or
`normal` means normal, and the API omits the key for a normal vehicle,
API-173 and API-174); a
vehicle with no `block` gets a distinct background; a heading arrow rotated
to `loc.heading` is shown unless the heading is not a number.
*Source: `maps/map.jsp` `createVehicleMarker()`, `updateVehicleMarker()`, `animateVehicle()`, `interpolateVehicle()`; `webapp/maps/javascript/mapUiOptions.js`.*

**[WEB-206]** (Extended) Clicking a vehicle MUST show a popup with, in
order: vehicle `id`; `routeShortName`; in verbose mode `loc.lat`,
`loc.lon`, heading, and speed as `loc.speed × 3.6` with one decimal and
`km/hr`; the GPS time `loc.time` shown in the agency's time zone;
`headsign`; in verbose mode `direction`; `schAdhStr` when
`isScheduledService`; `block`; `trip`; in verbose mode `tripPattern`; the
frequency start time `freqStartTime` when not `isScheduledService`; when
the vehicle's `layover` is set, in verbose mode the `layover` value and in
every mode the predicted layover departure `layoverDepTime`;
`nextStopName` (with `nextStopId` in verbose mode); `driver`.
The layover, next-stop and driver lines are omitted when their value is
absent. The popup's content is refreshed on each poll while it is open.
*Source: `maps/map.jsp` `getVehiclePopupContent()`.*

> **Quirk.** `id`, `routeShortName`, `headsign`, `block` and `trip` (and in
> verbose mode `direction` and `tripPattern`) are printed unconditionally,
> so an absent one is shown as the text `undefined`. A port SHOULD omit the
> line instead.

**[WEB-207]** (Extended) Clicking a stop MUST call
`GET {api}/command/predictions?rs=<routeShortName>%7C<stopId>` and show,
for `predictions[0]`: `routeName`; `stopName` with ` (<stopCode>)` when
there is a code; and for each `dest[]` its `headsign` and the `min` values
of its `pred[]` entries followed by ` minutes`, the second value preceded
by `, ` and the third by ` & ` (so `5 minutes`, `5, 12 minutes`,
`5, 12 & 20 minutes`), or `No Predictions` when there are none. Verbose
mode adds the stop identifier and each prediction's vehicle. While the
popup stays open the request is repeated every 20 000 ms.
*Source: `maps/map.jsp` `getPredictionsJson()`, `predictionCallback()`.*

> **Quirk.** A fourth or later prediction is appended with no separator.
> The REST command returns three predictions per destination by default,
> so this does not show unless the default changes. A port SHOULD show at
> most three.

> **Quirk.** When `a` begins with `mbta` the Java loads an extra colour
> scheme, an agency-specific leftover. A port MAY omit it.

#### Schedule-adherence map

**[WEB-215]** (Extended) `maps/schAdhMap.jsp?a=<id>` MUST fit the map to
the agency extent (WEB-201), draw every route's shapes as thin lines from
`GET {api}/command/routesDetails`, and load
`GET {api}/command/vehiclesDetails?onlyAssigned=true` on load and every
10 000 ms. Each load replaces all vehicle markers.
*Source: `webapp/maps/schAdhMap.jsp`.*

**[WEB-216]** (Extended) Each vehicle that has a `schAdh` value (integer
milliseconds, positive meaning early) MUST be drawn as a circle with fill
opacity 0.5 whose radius, in pixels, and fill colour are:

| Condition | Radius | Fill |
|---|---|---|
| `schAdh < -120000` (more than 2 min late) | `5 - (max(-960000, schAdh) + 120000) / 33000` | `#E6D83E` |
| `schAdh > 30000` (more than 30 s early) | `5 + (min(180000, schAdh) - 30000) / 16500` | `#E34B71` |
| otherwise | `5` | `#37E627` |

The circle's outline is `#0a0`, or `#00f` when `direction` is `"1"`. Its
popup shows Vehicle (`id`), Route (`routeName`), To (`headsign`),
`schAdhStr`, Block and Driver.
*Source: `schAdhMap.jsp` `getAndProcessSchAdhData()`.*

> **Quirk.** The test for "has a value" is JavaScript truthiness, so a
> vehicle exactly on schedule (`schAdh` of 0) is not drawn. The thresholds
> here (30 s early, 2 min late) are hard-coded and differ from the
> configured limits of WEB-057 and from the report defaults of WEB-120. A
> port SHOULD draw vehicles with `schAdh = 0`.

#### Smartphone map

**[WEB-218]** (Extended) `maps/smartphoneMap.jsp` is a rider-facing map for
one route and stop, with parameters `a`, `r`, `d` (direction), `s` (stop),
`userLat` and `userLon`. It MUST load
`GET {api}/command/routesDetails?r=<r>[&d=<d>][&s=<s>]`, poll
`GET {api}/command/vehiclesDetails?r=<r>&s=<s>&numPreds=2` with the
back-off of WEB-204 starting at 2000 ms, show predictions for the stop
(`GET {api}/command/predictions?rs=<short name>|<s>&numPreds=2`, where
`<short name>` is the route's short name in the `routesDetails` response) and
refresh them every 20 000 ms. When `d` is given, it MUST leave out every destination (`dest`
element) whose `dir` is not `d`, because one stop can serve both directions.
When `userLat` and `userLon` are both given, it MUST show the user there;
otherwise it MUST follow the device's position. 1200 ms
after it has drawn the `routesDetails` response it MUST zoom in around the stop, the following stop, the user and the
next predicted vehicle, by at most 4 zoom levels and not beyond level 18. The
vehicle is left out when including it would need a zoom level below 15.
No page links to it.
*Source: `webapp/maps/smartphoneMap.jsp`; `webapp/maps/javascript/map.js` `showRoute()`, `predictionCallback()`, `vehicleLocationsCallback()`.*

> **Quirk (bug).** Once a vehicle marker is on the map, the next poll fails:
> the code that removes markers of vanished vehicles reads the member
> `vehicle`, but the response's member is `vehicles`. The vehicles then stand
> still until the page's stale check removes them after 30 s; the next poll
> draws them again, and the cycle repeats. A port MUST read `vehicles` and keep updating.

> **Security note.** A port MUST use the configured API key on this page and
> MUST NOT ship any key or token in page source. It MAY omit the walking
> directions, which come from a third-party service.

#### Dead map pages

**[WEB-220]** (Legacy) `map/map.jsp`, `map/testMap.html` and
`maps/heatmap.jsp` are not linked from anywhere. `map/map.jsp` is an older
copy of the live map that calls the removed endpoint `{api}/command/route`,
polls at a fixed interval (the `updateRate` parameter), and loads tiles
from a third-party provider.
`map/testMap.html` is a developer test page for one agency.
`maps/heatmap.jsp` displays built-in test data and its own comment says it
does not work. A port SHOULD omit all three.
*Source: the named files.*

### 3.17 Synoptic view

**[WEB-225]** (Extended) `synoptic/index.jsp?a=<id>` MUST show a route
selector filled from `GET {api}/command/routes` (a first entry
`Select Route` with an empty value, then one option per route with value
`id` and label `name`) and an initially empty diagram. It also calls
`GET {api}/command/agencyGroup` for `agency[0].timezoneOffsetMinutes`.
Selecting a route loads `GET {api}/command/routesDetails?r=<id>`, redraws
the diagram from scratch, and starts vehicle polling (WEB-230).
*Source: `webapp/synoptic/index.jsp`.*

**[WEB-226]** (Extended) The diagram's layout is chosen by
`routes[0].shape[0].patternType`:

- `linear` — two horizontal lines: a *forward* line and, when the route
  has more than one direction, a *return* line below it.
- `circular` — one closed rectangle whose top edge is the forward line and
  whose bottom edge is the return line.

Any other value draws nothing.
*Source: `webapp/synoptic/javascript/synoptic.js` `Sinoptico` constructor, `drawLine()`; `synoptic/index.jsp` `routeConfigCallback()`.*

**[WEB-227]** (Extended) Stop positions MUST be computed per direction of
`routes[0].direction[]` as follows.

1. `routeLength` is the largest `length` among the elements of
   `routes[0].shape[]` whose `directionId` equals the direction's `id`.
   While scanning, record `shapeLength[shape.tripPattern] = shape.length`
   for use by WEB-228.
2. Walk the direction's `stop[]` in order, keeping a running sum
   `distance` of `stop.pathLength` (the length in metres of the path
   leading to the stop). The stop's *projection* is
   `distance / routeLength`, a fraction from 0 to 1.
3. The stop is labelled with its `name` and remembered with its `id`,
   projection, `distance` and a line index 0 (forward) or 1 (return).

*Source: `synoptic/index.jsp` `routeConfigCallback()`.*

> **Quirk.** The line index of a stop is computed by the expression
> `(stop.direction == direction.id == "0") ? 0 : 1`, with `stop.direction`
> defaulted to `"0"`. By JavaScript evaluation order this yields 1 for
> stops of the direction whose id is `"0"` and 0 for stops of any other
> direction, the reverse of the vehicle rule in WEB-228. A port MUST put
> the stops of the first direction on the forward line and the stops of
> the second on the return line.

> **Unverified.** What a running system draws for stops, given the
> expression above and whether the REST stop objects carry a `direction`
> member.

**[WEB-228]** (Extended) A vehicle's projection MUST be
`distanceAlongTrip / shapeLength[vehicle.tripPattern]`, where
`distanceAlongTrip` is the distance in metres the vehicle has travelled
along its current trip. Its line index is 0 when `direction` is `"0"` or
absent, otherwise 1. Its label is `licensePlate` when present, otherwise
`id`.
*Source: `synoptic/index.jsp` `vehicleUpdate()`.*

**[WEB-229]** (Extended) A projection `p` on line index `d` MUST be placed
as follows, with `W` the drawable line length in pixels (canvas width minus
two margins) and `x0` the left margin.

- **Linear layout.** On the forward line the horizontal position is
  `x0 + W × p`: left to right. On the return line it is
  `x0 + W - W × p`: right to left, so that the end of the forward
  direction and the start of the return direction are at the same side.
  Vehicles are drawn above their line with the label above the icon.
- **Circular layout.** Let `H` be the vertical distance between the two
  lines and `s = 2 × (W + H) × p` the distance along the rectangle's
  perimeter, clamped to the perimeter. The position runs clockwise from
  the top-left corner: along the top edge left to right while `s < W`;
  down the right edge while `s < W + H`; along the bottom edge right to
  left while `s < 2W + H`; then up the left edge. The line index is not
  used.

The canvas is as wide as its container or `80 × stopCount + 2 × margin`
pixels, whichever is larger, multiplied by a zoom factor between 1.0 and
4.0 that the mouse wheel or a context menu changes in steps of 0.1. A
custom horizontal scroll bar appears when the canvas is wider than its
container.
*Source: `synoptic.js` `setObjectPosition()`, `__getXYPositionByPixelDistance()`, `resize()`, `__zoomIn()`, `__zoomOut()`, `paintStop()`.*

> **Quirk.** In the linear layout the Java works with the left edge of the
> object, `x0 + W × p − w / 2` on the forward line (`w` is the object's
> width: 30 pixels for a vehicle icon, 10 for a stop mark), and then sets
> that left edge to `W` whenever it is greater than `W`. The comparison is
> between a coordinate that includes the margin and the bare line length,
> so it does not only catch projections above 1: every object within
> `x0 − w / 2` pixels of the right-hand end (for a vehicle with `x0` = 40
> and `W` = 800: forward projections above about 0.97 and return
> projections below about 0.03) is pulled left. In addition a stop mark is
> drawn centred on its computed left edge,
> so every stop mark sits `w / 2` = 5 pixels left of the position given
> above. A port MUST NOT reproduce either effect.

**[WEB-230]** (Extended) After a route is drawn the page MUST load
`GET {api}/command/vehiclesDetails?r=<route id>` immediately and every
30 000 ms, replace the vehicle set with the response's `vehicles[]`, and
animate each vehicle from its previous position to its new one over 20
animation frames. A vehicle is drawn with the normal icon when
`|schAdh| < 120000` ms and with the alert (red) icon otherwise.
*Source: `synoptic/index.jsp` `startTimerUpdate()`, `vehicleUpdate()`, `vehicleAlternColorCallBack()`; `synoptic.js` `animateBus()`.*

> **Quirk.** Selecting another route starts an additional polling timer
> without cancelling the earlier ones; all of them then poll the newly
> selected route. A port MUST keep a single timer.

**[WEB-231]** (Extended) Hovering a vehicle MUST show: `Bus <label>`; GPS
time in the agency's time zone as `HH:mm:ss`; next stop name; `schAdhStr`;
trip; the frequency start time when the vehicle is not on scheduled
service; and headway as `headway / 60000` minutes with two decimals
followed by ` min`, or `—` when `headway` is `-1`. Hovering a stop MUST
show its name and its `distance` with two decimals followed by ` m`, and
then the predictions for that stop from
`GET {api}/command/predictions?rs=<route>%7C<stopId>`: per destination the
headsign and a table of trip, vehicle label and minutes, or
`No predictions`.
*Source: `synoptic/index.jsp` `infoVehicle`, `infoStop`, `predictionCallback()`, `getPredictionsJson()`.*

> **Porting note.** The `rs` value is built from the selected route's *id*,
> while the live map sends the short name (WEB-207). The command accepts either
> (PRED-120 in `08-prediction-generation.md`), and a port MAY send either.

### 3.18 Disk-space JSON resource

**[WEB-240]** (Extended) The web application MUST expose
`GET api/status/db-disk-space` under its own context root (not under the
REST API) with query parameters `a` (agency) and `k` (API key), evaluated
in this order:

1. If `k` is absent, empty, or not a valid API key (the same key store the
   REST API uses, see `11-rest-api.md`): HTTP 401, `text/plain`, body
   `Missing or invalid API key (query param 'k')`.
2. If `a` is absent or empty: HTTP 400, `text/plain`, body
   `Missing required query parameter 'a' (agency id)`.
3. Otherwise run the totals query (WEB-065) and the details query (WEB-067)
   for agency `a` and answer HTTP 200, `application/json`, with the body
   `{"totals":<T>,"details":<D>}` where each of `<T>` and `<D>` is the
   query's DataTable JSON inserted verbatim, or `null` when the query
   returned no rows.

*Source: `web/api/DbDiskSpaceResource.java` `get()`; `web/api/WebApiApplication.java`.*

**[WEB-241]** (Extended) When either query of WEB-240 fails, the resource
MUST answer HTTP 500, `text/plain`, with exactly the body
`Database query failed; see server logs.`, and MUST NOT include the
underlying error text.
*Source: `DbDiskSpaceResource.java` `get()` catch blocks.*

> **Porting note.** Use this resource's key check and fixed error body as the
> model for the other data endpoints.

### 3.19 Front-end assets and build

**[WEB-250]** (Extended) The build MUST compile one stylesheet,
`tailwind.css`, from `frontend/tailwind.css` and publish it at
`dist/tailwind.css`. The compiled file contains only the utility classes
actually used in the page templates and scripts (the source globs cover
the `.jsp`, `.tag`, `.html` and `.js` files of the web application and the
`.js` files under `frontend/`). The bundle contains no JavaScript.
*Source: `transitclockWebapp/vite.config.js`; `frontend/tailwind.css`; `pom.xml` `frontend-maven-plugin`, `maven-war-plugin` `webResources`.*

**[WEB-251]** (Extended) The stylesheet MUST define these colour tokens:

| Token | Value | Use |
|---|---|---|
| `brand` | `#78aa36` | header, primary |
| `brand-accent` | `#486621` | current navigation item, good figures |
| `brand-tint` | `#f0f5e6` | highlights |
| `canvas` | `#f5f6f3` | page background |
| `status-on-time` | `#22c55e` | on-time markers |
| `status-on-time-ink` | `#15803d` | on-time text |
| `status-early` | `#ef4444` | early markers and warnings |
| `status-late` | `#7c3aed` | late markers |
| `status-scheduled` | `#3b82f6` | schedule-based items |

*Source: `frontend/tailwind.css` `@theme`.*

> **Quirk.** Two colour schemes coexist: the tokens above (active blocks
> and dashboard) show late as violet and early as red, while the report
> charts (WEB-128) show late as yellow and early as red, and the
> schedule-adherence map (WEB-216) uses a third set. A port MAY unify
> them.

**[WEB-252]** (Extended) No page may load a stylesheet compiler in the
browser: no template may reference `@tailwindcss/browser` or
`cdn.tailwindcss.com`, and the shared page header MUST link the compiled
`dist/tailwind.css`.
*Source: `transitclockWebapp/src/test/java/org/transitclock/webapp/jsp/JspStylesheetAuditTest.java`.*

**[WEB-253]** (Extended) The helper `classNames(...parts)` MUST return the
truthy arguments joined by single spaces.
*Source: `transitclockWebapp/frontend/utils.js`.*

> **Porting note.** `classNames` is not imported by any page; it exists to
> prove the unit-test toolchain works. Its two tests are transcribed as
> AT-WEB-066.

**[WEB-254]** (Extended) Third-party browser libraries are loaded from
public CDNs at run time, not bundled: jQuery 1.10.2, Stimulus 3.2.2,
Leaflet 0.7.3, Select2 4.0.0 and the Google Charts loader
(`https://www.google.com/jsapi`). A date-picker library is served from the
application itself. A deployment without Internet access cannot render
maps, charts or selectors.
*Source: `webapp/template/includes.jsp`; `webapp/javascript/application.js`; the chart and map pages.*

> **Porting note.** The Google `jsapi` loader is deprecated. A port SHOULD
> vendor its libraries and MAY choose any charting library, provided the
> chart requirements above (series, axes, labels, colours) hold. If it
> does, the DataTable JSON of WEB-087 need not be kept; the *numbers* in
> it must be.

**[WEB-255]** (Extended) The build pipeline of the web module is: install a
pinned Node (v22.12.0), `npm ci`, `vite build` (always, because the
packaged application needs the stylesheet), and `vitest run` in the test
phase (skipped when tests are skipped).
*Source: `transitclockWebapp/pom.xml`; `package.json` `scripts`.*

> **Quirk (stale documentation).** `transitclockWebapp/README.md` describes
> Tomcat 9 and `javax.servlet`; the code uses the `jakarta.*` namespace
> (Servlet 6.1). The repository's `CLAUDE.md` says the web module has a
> `hibernate.cfg.xml` in `src/main/resources` and that the system uses
> Hibernate 5.5; the resources directory contains only a logging
> configuration and the message catalogues, and
> `RoutePerformanceQuery.java` uses Hibernate 6 API.

**[WEB-256]** (Extended) The web application SHOULD log to a daily
directory `<transitclock.logging.dir, default /Logs>/tomcat/yyyy/MM/dd/`,
with configuration-parameter logging in `configParams.log.gz`, SQL
statement logging in `sql.log.gz` and everything else in `tomcat.log.gz`,
using timestamps in the zone named by the `logback.timezone` system
property (default `America/Los_Angeles`).
*Source: `transitclockWebapp/src/main/resources/logbackTomcat.xml`.*

## 4. Configuration

Parameters read by the web application. The complete catalogue is in
`02-configuration-and-runtime.md`.

| Parameter | Type, default, unit | Effect |
|---|---|---|
| `transitclock.apikey` | JVM system property (not a registered parameter), string, no default | REST API key of the web UI (WEB-011). Pages fail to render when it is unset. |
| `transitclock.configFiles` | JVM system property, string, no default | The one configuration file read at start-up (WEB-002). |
| `transitclock.web.mapTileUrl` | string, default `https://tile.openstreetmap.org/{z}/{x}/{y}.png` | Tile URL template for maps (WEB-198). |
| `transitclock.web.mapTileCopyright` | string, default `OpenStreetMap` | Map attribution text (WEB-198). |
| `transitclock.web.scheduleEarlyMinutes` | integer, default `-120`, **seconds** despite the name | Early limit: a vehicle more than 120 s ahead of schedule is early (WEB-057, WEB-059, WEB-136). Stored negative. |
| `transitclock.web.scheduleLateMinutes` | integer, default `420`, **seconds** despite the name | Late limit: a vehicle more than 420 s behind schedule is late (WEB-057, WEB-059, WEB-136). |
| `transitme.web.userPredictionLimits` | boolean, default `false` | When true the schedule-adherence summary uses the limits in the request instead of the two parameters above (WEB-136). The prefix is misspelled in the code. |
| `transitclock.reports.showPredictionSource` | boolean, default `true` | Whether the prediction-source selector is visible in report forms (WEB-098). |
| `transitclock.db.dbName` | string, default null | Name of the web database holding `WebAgencies` and `ApiKeys`; also the database queried by the endpoints of WEB-081. |
| `transitclock.db.dbHost` | string, default null | Host of that database. |
| `transitclock.db.dbType` | string, default `mysql` | `mysql` or `postgresql`; selects the JDBC URL scheme for that database. |
| `transitclock.db.dbUserName` | string, default null | User for that database. |
| `transitclock.db.dbPassword` | string, default null | Password for that database. |
| `transitclock.db.socketTimeoutSec` | integer, default `0`, seconds | Connect and socket timeout for that database; 0 disables. |
| `transitclock.db.encryptionPassword` | string | Key used to decrypt each web agency's database password (WEB-080). |
| `transitclock.logging.dir` | JVM system property, string, default `/Logs` | Log directory root (WEB-256). |
| `logback.timezone` | JVM system property, string, default `America/Los_Angeles` | Time zone of log timestamps (WEB-256). |

Hard-coded values a port may wish to make configurable:

| Value | Where | Meaning |
|---|---|---|
| 50 000 | WEB-110 | maximum AVL rows returned |
| 7 days | WEB-120 | maximum range of the SQL schedule-adherence reports |
| 5 days | WEB-118 | maximum range of the vehicle event report |
| 31 / 30 days | WEB-140 | maximum range of the prediction accuracy charts |
| 900 s, 30 s | WEB-144 | maximum prediction length and bucket width |
| 5 samples | WEB-151 | minimum samples for an interval bucket |
| 60 s / 240 s | WEB-120, WEB-146 | default allowable early / late in reports |
| 60 000 ms | WEB-057 | active-blocks summary refresh |
| 1000–20 000 ms | WEB-204 | live-map polling interval range |
| 10 000 ms | WEB-215 | schedule-adherence map refresh |
| 30 000 ms | WEB-230 | synoptic refresh |
| 20 000 ms | WEB-207 | stop-prediction popup refresh |
| 30 s early, 2 min late | WEB-216 | schedule-adherence map thresholds |
| 5 min / 1 h | WEB-015 | agency-list cache ages |

## 5. Porting notes

**Shape of the port.** The Java web tier is three things: HTML templates,
a handful of JSON/CSV handlers that run SQL, and browser scripts that call
the REST API. In Go this maps to `html/template` (or a single-page
front end), `net/http` handlers, and `database/sql` with a pooled
PostgreSQL driver. Tag files (`layout.tag`, the sidebars, `mapPage.tag`)
correspond to template partials. Nothing in this section needs a servlet
container.

**Paths.** The `.jsp` paths are the application's public URLs and appear
in operators' bookmarks. A port SHOULD either keep them or answer them with
redirects to its new routes. The two hard-coded `/web/` paths (WEB-117)
show that the context root was assumed to be `/web`.

**Data endpoint contract.** Define each data endpoint's JSON explicitly,
with the member names listed in the report requirements, instead of
deriving names from column labels. Return errors as a JSON object with an
HTTP 4xx or 5xx status and never include database error text
(WEB-086, WEB-241).

**SQL.** Use bound parameters everywhere (WEB-083, WEB-100). The
date-plus-days range becomes
`time >= $1 AND time <= $1 + make_interval(days => $2)` with `$1` computed
in the agency's time zone (WEB-095); keep the inclusive upper bound if
exact parity with the Java output matters, and note that it double-counts a
row stamped exactly at midnight across adjacent single-day reports. The
time-of-day filter becomes `(time AT TIME ZONE <agency zone>)::time BETWEEN
$3 AND $4` when the column is `timestamptz`.

**MySQL.** Every MySQL branch in the web tier is either untested or
demonstrably broken (WEB-103, WEB-110, WEB-126, WEB-141, WEB-160), and the
disk-space queries have none. A port that supports PostgreSQL only loses no
working feature.

**Core lookups.** Two things are fetched from the agency's Core process
over RMI: the agency name (WEB-016) and the monitor results (WEB-062). Use
whatever replaces the service interfaces of `10-service-interfaces.md`, and
give both a short timeout so that an unreachable Core cannot stall every
page (the sidebar is on every page).

**Cross-origin header.** Several data endpoints send
`Access-Control-Allow-Origin: *`. A port SHOULD drop the header unless a known
consumer needs it.

**What to copy and what to fix.** The quirks in section 3 fall into three
groups.

| Group | Items | Guidance |
|---|---|---|
| Security notes | WEB-008, WEB-010, WEB-011, WEB-086, WEB-092, WEB-100, WEB-176, WEB-218 | Implement what the note or requirement says. No client depends on anything else. |
| Reports that are wrong or broken as shipped | minutes truncated (WEB-104); source selector never matches (WEB-098); prediction-type filter tests the wrong variable (WEB-143) or never matches (WEB-165); date pattern mismatch (WEB-132, WEB-135, WEB-165); vehicle events form mismatch (WEB-119); route performance is not a percentage (WEB-165); range table uses one arbitrary source and emits an extra cell (WEB-147); `BOTH` intervals (WEB-151); scatter route-identifier mismatch (WEB-155); summary percent rounding (WEB-136) | Implement the intended behavior stated in each requirement and record the difference from Java output in release notes. |
| Harmless oddities | polling back-off never recovers (WEB-204); zero adherence not drawn (WEB-216); extra synoptic timers (WEB-230); HTTP 416 for bad input (WEB-146); three colour schemes (WEB-251) | Fix at will. |

**Dead code.** Omit `map/map.jsp`, `map/testMap.html`, `maps/heatmap.jsp`,
`error/messageOnlyError.jsp`, `reports/params/route.jsp`,
`reports/params/text.jsp` if unused, the two unlinked AVL params pages, and
`AvlJsonQuery.getAvlWithMatchesJson()`. Decide deliberately about
`maps/smartphoneMap.jsp` and the two box-plot pages (WEB-133): they are
unlinked but functional in intent.

## 6. Acceptance tests

Fixture used by the derived report tests unless a test says otherwise: an
agency with identifier `1` whose database is PostgreSQL; all timestamps are
wall-clock times in the agency's time zone; the configuration revision of
every row is 1.

### Disk space (existing tests)

#### AT-WEB-001 — Totals query sums table sizes and excludes indexes and TOAST relations

- Covers: WEB-065
- Source: existing test `transitclockWebapp/src/test/java/org/transitclock/reports/DbDiskSpaceQueryTest.java` `totalsJson_passesUnionedSqlWithToastFilter()`

Given the totals query for agency `test-agency`
When the SQL text sent to the database is captured
Then it contains `UNION`
And it contains `'Total:'`
And it contains `nspname !~ '^pg_toast'`
And it contains `C.relkind <> 'i'`
And it contains `ORDER BY ordering`
And it contains `nspname NOT IN ('pg_catalog', 'information_schema')`
And it contains `pg_total_relation_size(C.oid)`
And it contains `SUM(pg_total_relation_size(C.oid))`

A Go test that does not capture SQL text states the same properties
against a test database: the result has one row per non-index relation
outside `pg_catalog`, `information_schema` and the TOAST namespaces, and a
last row `Total:` whose byte count equals the sum of the others.

#### AT-WEB-002 — Details query lists indexes and has no total row

- Covers: WEB-067
- Source: existing test `transitclockWebapp/src/test/java/org/transitclock/reports/DbDiskSpaceQueryTest.java` `detailsJson_passesNonUnionedSqlIncludingIndexes()`

Given the details query for agency `test-agency`
When the SQL text sent to the database is captured
Then it does not contain `UNION`
And it contains `nspname !~ '^pg_toast'`
And it contains `nspname NOT IN ('pg_catalog', 'information_schema')`
And it contains `pg_total_relation_size(C.oid)`
And it does not contain `relkind`

#### AT-WEB-003 — A query with no rows yields the absent value

- Covers: WEB-065, WEB-088
- Source: existing test `transitclockWebapp/src/test/java/org/transitclock/reports/DbDiskSpaceQueryTest.java` `totalsJson_propagatesNullFromQuery()`

Given the underlying query returns the absent value (no rows)
When the totals JSON is requested for agency `test-agency`
Then the result is the absent value, not an empty table

#### AT-WEB-004 — Disk-space resource rejects a missing or invalid API key

- Covers: WEB-240
- Source: existing tests `transitclockWebapp/src/test/java/org/transitclock/web/api/DbDiskSpaceResourceTest.java` `missingApiKey_returns401()`, `invalidApiKey_returns401()`

Given the only valid API key is `test-key`

| Request | Status | Body contains |
|---|---|---|
| `GET api/status/db-disk-space?a=test-agency` | 401 | `Missing or invalid API key` |
| `GET api/status/db-disk-space?a=test-agency&k=bogus` | 401 | `Missing or invalid API key` |

And no database query is run in either case.

#### AT-WEB-005 — Disk-space resource rejects a missing or empty agency

- Covers: WEB-240
- Source: existing tests `DbDiskSpaceResourceTest.java` `missingAgency_returns400()`, `emptyAgency_returns400()`

Given the only valid API key is `test-key`

| Request | Status | Body contains |
|---|---|---|
| `GET api/status/db-disk-space?k=test-key` | 400 | `query parameter 'a'` |
| `GET api/status/db-disk-space?a=&k=test-key` | 400 | `query parameter 'a'` |

#### AT-WEB-006 — Disk-space resource wraps both results in one envelope

- Covers: WEB-240
- Source: existing tests `DbDiskSpaceResourceTest.java` `happyPath_wrapsBothJsonsInEnvelope()`, `agencyIdIsForwardedToBothQueries()`

Given the only valid API key is `test-key`
And the totals query for agency `test-agency` returns the JSON text `{"cols":[],"rows":[1]}`
And the details query for agency `test-agency` returns the JSON text `{"cols":[],"rows":[2,3]}`
When `GET api/status/db-disk-space?a=test-agency&k=test-key` is requested
Then the status is 200
And the content type is `application/json`
And the body is exactly `{"totals":{"cols":[],"rows":[1]},"details":{"cols":[],"rows":[2,3]}}`
And both queries were run for agency `test-agency`

#### AT-WEB-007 — Disk-space resource writes JSON null for an absent result

- Covers: WEB-240
- Source: existing tests `DbDiskSpaceResourceTest.java` `totalsNullDetailsPresent_emitsMixedEnvelope()`, `totalsPresentDetailsNull_emitsMixedEnvelope()`, `nullQueryResults_emitJsonNull()`

Given the only valid API key is `test-key`
When `GET api/status/db-disk-space?a=test-agency&k=test-key` is requested

| Totals query returns | Details query returns | Status | Body |
|---|---|---|---|
| absent | `{"x":1}` | 200 | `{"totals":null,"details":{"x":1}}` |
| `{"x":1}` | absent | 200 | `{"totals":{"x":1},"details":null}` |
| absent | absent | 200 | `{"totals":null,"details":null}` |

#### AT-WEB-008 — Disk-space resource hides database errors

- Covers: WEB-241
- Source: existing tests `DbDiskSpaceResourceTest.java` `sqlException_returnsSanitized500()`, `runtimeException_returnsSanitized500()`, `detailsException_returnsSanitized500()`

Given the only valid API key is `test-key`
When `GET api/status/db-disk-space?a=test-agency&k=test-key` is requested

| Failure | Status | Body |
|---|---|---|
| totals query fails with the SQL error `relation "secrets" does not exist` | 500 | exactly `Database query failed; see server logs.` |
| totals query fails with a non-SQL runtime error | 500 | exactly `Database query failed; see server logs.` |
| totals query succeeds, details query fails | 500 | exactly `Database query failed; see server logs.` |

And in the first case the body does not contain `secrets`.

#### AT-WEB-009 — Top-tables limit is clamped

- Covers: WEB-066
- Source: derived from `DbDiskSpaceQuery.getTopTables()`: `clamped = max(1, min(limit, 1000))`

| Requested limit | Limit applied |
|---|---|
| 5 | 5 |
| 0 | 1 |
| -3 | 1 |
| 1000 | 1000 |
| 5000 | 1000 |

#### AT-WEB-010 — Dashboard bar widths are relative to the largest table

- Covers: WEB-052
- Source: derived from `dashboard/index.jsp`: width = `bytes × 100.0 / maxBytes`

Given the top-tables query returns `avlreports` with 2000 bytes, `matches` with 1000 bytes and `predictions` with 500 bytes
When the dashboard is rendered for agency `1`
Then the bar for `avlreports` is 100 % wide (2000 × 100 / 2000)
And the bar for `matches` is 50 % wide (1000 × 100 / 2000)
And the bar for `predictions` is 25 % wide (500 × 100 / 2000)

### Request pipeline and navigation

#### AT-WEB-011 — Single-valued parameters are HTML-escaped on read

- Covers: WEB-005
- Source: derived from `XSSFilter.java` and the HTML 4 entity table of `StringEscapeUtils.escapeHtml4`

| Raw parameter value | Value seen by a single-value read |
|---|---|
| `5A` | `5A` |
| `<script>` | `&lt;script&gt;` |
| `A&B` | `A&amp;B` |
| `say "hi"` | `say &quot;hi&quot;` |
| `O'Hare` | `O'Hare` |
| `café` | `caf&eacute;` |
| (parameter absent) | absent |

#### AT-WEB-012 — Request values are escaped where they are written

- Covers: WEB-006
- Source: derived from WEB-006; a test of the reimplementation

Given a request with `r=A%26B&r=%3Cb%3E`
When a page writes both values of `r` into its HTML
Then the HTML contains `A&amp;B` and `&lt;b&gt;`
And a query that uses the values receives `A&B` and `<b>`

#### AT-WEB-013 — Request parameters are forwarded to the data endpoint

- Covers: WEB-008
- Source: derived from `WebUtils.getAjaxDataString()` and `getQueryParamsString()`

Given a request whose parameters, in map order, are `a=1`, `r=5A` and `r=7`, `numDays=1`
Then the AJAX data string is `a:["1"], r:["5A", "7"], numDays:["1"]`
And the query string is `a=1&r=5A,7&numDays=1`

#### AT-WEB-014 — Page scripts have the API URL prefixes

- Covers: WEB-011
- Source: derived from `template/includes.jsp`

Given the system property `transitclock.apikey` is `abc123`
When `reports/index.jsp?a=1` is rendered
Then the page script defines `apiKey` as `abc123`
And `apiUrlPrefixAllAgencies` as `/api/v1/key/abc123`
And `apiUrlPrefix` as `/api/v1/key/abc123/agency/1`

A port that keeps the key on the server (Security note under WEB-011) does not
run this test.

#### AT-WEB-015 — Pages fail when no API key is configured

- Covers: WEB-011
- Source: derived from `template/includes.jsp`

Given the system property `transitclock.apikey` is not set
When `reports/index.jsp?a=1` is requested
Then the response status is 500
And the server error mentions `System property 'transitclock.apikey' is not set.`

#### AT-WEB-016 — Agency-scoped pages demand the agency parameter

- Covers: WEB-017, WEB-018
- Source: derived from the first scriptlet of each page

| Request | Status | Body |
|---|---|---|
| `GET dashboard/index.jsp` | 200 | `You must specify agency in query string (e.g. ?a=mbta)` |
| `GET status/activeBlocks.jsp` | 200 | same |
| `GET status/serverStatus.jsp` | 200 | same |
| `GET status/dbDiskSpace.jsp` | 200 | same |
| `GET reports/index.jsp` | 200 | same |
| `GET reports/apiCalls/index.jsp` | 200 | same |
| `GET reports/lastAvlReport.jsp` | 200 | same |
| `GET reports/scheduleHorizStopsReport.jsp` | 200 | same |
| `GET reports/scheduleVertStopsReport.jsp` | 200 | same |
| `GET reports/vehicleEventReport.jsp` | 200 | same |
| `GET reports/vehicleEventReport.jsp?a=1` | 200 | `You must specify vehicle in query string (e.g. ?v=1234)` |
| `GET reports/index.jsp?a=` | 200 | `You must specify agency in query string (e.g. ?a=mbta)` |

#### AT-WEB-017 — Sidebar lists active agencies by name with per-agency links

- Covers: WEB-016, WEB-020, WEB-021
- Source: derived from `layout.tag` and `WebAgency.getCachedOrderedListOfWebAgencies()`

Given `WebAgencies` holds agency `2` (active, name `Zeta Transit`), agency `1` (active, name `Alpha Transit`) and agency `3` (inactive, name `Beta Transit`)
When `welcome/index.jsp` is rendered
Then the sidebar shows the heading `Alpha Transit` before the heading `Zeta Transit`
And it shows no heading `Beta Transit`
And under `Alpha Transit` there is a link `Dashboard` to `dashboard/index.jsp?a=1`
And a link `Map for Selected Route` to `maps/map.jsp?a=1&verbose=true`
And a link `Map Including Unassigned Vehicles` to `maps/map.jsp?a=1&verbose=true&showUnassignedVehicles=true`
And a link `Schedule Adherence Map` to `maps/schAdhMap.jsp?a=1`
And a link `Reports` to `reports/index.jsp?a=1`
And a link `Api` to `reports/apiCalls/index.jsp?a=1`
And a link `Active Blocks` to `status/activeBlocks.jsp?a=1`
And a link `Server Status` to `status/serverStatus.jsp?a=1`
And a link `Database Disk Space Utilization` to `status/dbDiskSpace.jsp?a=1`
And a link `Synoptic` to `synoptic/index.jsp?a=1`
And the header shows `The Transit Clock` without an agency name

When `dashboard/index.jsp?a=1` is rendered
Then the header shows `ALPHA TRANSIT` and `The Transit Clock`
And the `Dashboard` link under `Alpha Transit` is marked current
And the `Dashboard` link under `Zeta Transit` is not

#### AT-WEB-018 — Reports index lists every report

- Covers: WEB-023, WEB-030
- Source: derived from `reportsSidebar.tag`

When `GET reports/index.jsp?a=1` is requested
Then the response contains these links, in this order, each to the named file under `reports/` with the query string `?a=1`:

| Label | File |
|---|---|
| Prediction Accuracy Range Chart | `predAccuracyRangeParams.jsp` |
| Prediction Accuracy Interval Chart | `predAccuracyIntervalsParams.jsp` |
| Prediction Accuracy Scatter Plot | `predAccuracyScatterParams.jsp` |
| Prediction Accuracy CSV Download | `predAccuracyCsvParams.jsp` |
| Route Performance Table | `routePerformanceTable.jsp` |
| AVL Data in Map | `avlMap.jsp` |
| AVL Data in Map (parameters page) | `avlMapParams.jsp` |
| Last GPS Reports for Vehicles | `lastAvlReport.jsp` |
| Event for vehicle | `vehicleEventParams.jsp` |
| Schedule Adherence by Route | `schAdhByRouteParams.jsp` |
| Schedule Adherence by Stop | `schAdhByStopParams.jsp` |
| Schedule Adherence by how Early/Late | `schAdhByTimeParams.jsp` |
| Schedule for Route | `scheduleHorizStopsParams.jsp` |
| Schedule for Route (vertical stops) | `scheduleVertStopsParams.jsp` |

And links `Active Blocks` to `status/activeBlocks.jsp?a=1` and `Server Status` to `status/serverStatus.jsp?a=1`
And the body shows the empty state `Choose a report`

#### AT-WEB-019 — API-calls index lists every API call

- Covers: WEB-024
- Source: derived from `apiCallsSidebar.tag`

When `GET reports/apiCalls/index.jsp?a=1` is requested
Then the response contains the 24 links of the table in WEB-024, in that order
(the Java shows the label `Begin Date:` where the table has `Block Details`;
Quirk under WEB-024)
And every link except `Agencies` carries `?a=1`
And the `Agencies` link carries no query string
And the body shows the empty state `Choose an API call`

#### AT-WEB-020 — API-call pages open the REST URL

- Covers: WEB-175, WEB-176
- Source: derived from the `execute()` function of each page

Given the API key `abc123` and agency `1`

| Page | Form input | URL opened |
|---|---|---|
| `agenciesApiParams.jsp` | format `json` | `/api/v1/key/abc123/command/agencies?format=json` |
| `routeApiParams.jsp` | format `xml` | `/api/v1/key/abc123/agency/1/command/routes?format=xml` |
| `vehiclesDetailsApiParams.jsp` | route `5A`, format `json` | `/api/v1/key/abc123/agency/1/command/vehiclesDetails?r=5A&format=json` |
| `blocksTerseApiParams.jsp` | block `SE-08`, format `json` | `/api/v1/key/abc123/agency/1/command/blocksTerse?blockId=SE-08&format=json` |
| `gtfsRealtimeTripUpdatesApiParams.jsp` | format `human` | `/api/v1/key/abc123/agency/1/command/gtfs-rt/tripUpdates?format=human` |
| `resetVehicleApiParams.jsp` | vehicle `1001`, format `json` | `/api/v1/key/abc123/agency/1/command/resetVehicle?v=1001&format=json` |

### Parameter handling

#### AT-WEB-021 — Values the Java reports refuse

- Covers: WEB-092
- Source: derived from `SqlUtils.java`

| Input | Result |
|---|---|
| absent | accepted, absent |
| `5A` | accepted |
| `06-20-2016` | accepted |
| `O'Hare` | error `Parameter "O'Hare" not valid.` |
| `A;B` | error `Parameter "A;B" not valid.` |

A port that follows WEB-093 has no such rule: it accepts all of these values as
text, or rejects them by the parameter's own type, and binds what it accepts.

#### AT-WEB-022 — Minutes are truncated before conversion to seconds

- Covers: WEB-104
- Source: derived from `SqlUtils.convertMinutesToSecs()`: `(int) parseDouble(m) × 60`

| Minutes | Seconds | Arithmetic |
|---|---|---|
| `1.0` | 60 | trunc(1.0) = 1; 1 × 60 |
| `4.0` | 240 | trunc(4.0) = 4; 4 × 60 |
| `1.5` | 60 | trunc(1.5) = 1; 1 × 60 |
| `0.5` | 0 | trunc(0.5) = 0; 0 × 60 |
| `2.9` | 120 | trunc(2.9) = 2; 2 × 60 |
| `-1.5` | -60 | trunc(-1.5) = -1; -1 × 60 |

A port that computes `round(minutes × 60)` (recommended under WEB-104) gives
60, 240, 90, 30, 174 and -90.

#### AT-WEB-023 — Route clause

- Covers: WEB-102
- Source: derived from `SqlUtils.routeClause()`, `routeIdentifiersList()`

| Request | Table alias | Clause (whitespace not significant) |
|---|---|---|
| no `r` | `ad` | empty |
| `r=5A` | `ad` | `AND ad.routeShortName IN ('5A')` |
| `r=5A&r=7` | `ad` | `AND ad.routeShortName IN ('5A','7')` |
| `r=5A` | none | `AND routeShortName IN ('5A')` |
| `r=O'Hare` | `ad` | error `Parameter "O'Hare" not valid.` |

A port that follows WEB-093 accepts `O'Hare` in the last row and binds it.

#### AT-WEB-024 — Time-range clause

- Covers: WEB-103
- Source: derived from `SqlUtils.timeRangeClause()`

Given agency `1` uses PostgreSQL and the column is `ad.time` with a limit of 7 days

| Request | Clause (whitespace not significant) |
|---|---|
| `beginDate=06-20-2016&numDays=2` | `AND ad.time BETWEEN '06-20-2016' AND TIMESTAMP '06-20-2016' + INTERVAL '2 day'` |
| `beginDate=06-20-2016&numDays=2&beginTime=07:00` | the above, then `AND ad.time::time BETWEEN '07:00' AND '24:00'` |
| `beginDate=06-20-2016&numDays=2&endTime=09:30` | the first, then `AND ad.time::time BETWEEN '00:00' AND '09:30'` |
| `beginDate=06-20-2016&numDays=31` | `AND ad.time BETWEEN '06-20-2016' AND TIMESTAMP '06-20-2016' + INTERVAL '7 day'` (31 reduced to the limit 7) |
| `dateRange=06-20-2016 to 06-22-2016` | `AND ad.time BETWEEN '06-20-2016' AND TIMESTAMP '06-22-2016' + INTERVAL '1 day'` |
| `dateRange=06-20-2016 to 06-27-2016` | error `Date range is limited to 7 days.` (7 days ≥ 7 days) |
| `dateRange=06-20-2016 to 06-26-2016` | accepted (6 days < 7 days) |
| `dateRange=abc to def` | error `Could not parse begin date "abc" or end date "def".` |
| `beginDate=06-20-2016` (no `numDays`) | number-format error |
| `beginDate=06-20-2016&numDays=1&beginTime=7'` | error `Parameter "7'" not valid.` |

### Result encodings

#### AT-WEB-025 — Row-object JSON

- Covers: WEB-085
- Source: derived from `GenericJsonQuery.addRow()`, `getJsonString()`

Given a query whose columns are labelled `vehicleId` (string), `n` (integer), `lat` (double) and `t` (timestamp)
And it returns the rows (`1001`, 3, 38.9, 2016-06-20 08:00:00) and (`1002`, null, 2.0, null)
When the result is encoded
Then the body is:

```
{"data": [
{"vehicleId":"1001","n":3,"lat":38.9,"t":"2016-06-20 08:00:00.0"},
{"vehicleId":"1002","lat":2.0}]}
```

Given a query that returns no rows
Then the body is `{"data": [` followed by a newline and `]}`

#### AT-WEB-026 — Google DataTable JSON

- Covers: WEB-087
- Source: derived from `ChartJsonBuilder.getJson()` and `RowBuilder`

Given a table with an unlabelled number column, a number column labelled `A`, and a tooltip column
And one row with the cells 1.0 (double), 12 (integer) and the string `He said "x"`
And a second row with the cells 0.25 (double), an absent value and the string `ok`
When the table is encoded
Then the result, as JSON, equals:

```
{
 "cols": [
  {"type": "number"},
  {"type": "number", "label":"A"},
  {"type": "string", "p":{"role":"tooltip"} }
  ],
 "rows": [
    {"c": [{"v": 1.0},{"v": 12},{"v": "He said \"x\""}] },
    {"c": [{"v": 0.2},{"v": null},{"v": "ok"}] }
  ]
}
```

The double 0.25 is written `0.2` because the one-decimal format rounds
half to even.

#### AT-WEB-027 — CSV

- Covers: WEB-089
- Source: derived from `GenericCsvQuery.addColumn()`, `addRow()`

Given a query whose columns are labelled `route`, `n` and `note`
And it returns the rows (`5A`, 3, `a,b`), (`7`, null, `say "hi"`) and (`9`, 1, null)
When the result is encoded as CSV
Then the body is these four lines, each ended by a line feed:

```
route,n,note
5A,3,"a,b"
7,,"say ""hi"""
9,1,
```

### Active blocks

#### AT-WEB-028 — Active-blocks summary figures

- Covers: WEB-057
- Source: derived from `active_blocks_controller.js` `#renderSummary()`

Given `transitclock.web.scheduleEarlyMinutes = -120` and `transitclock.web.scheduleLateMinutes = 420`
When the page loads for agency `1`
Then it requests `/api/v1/key/<key>/agency/1/command/vehicleAdherenceSummary?allowableEarlySec=120&allowableLateSec=420`

| Response | Blocks | Assigned | On Time | Late | Early | Assigned warning |
|---|---|---|---|---|---|---|
| `{"blocks":20,"late":2,"ontime":15,"early":1}` | `20` | `90%` (18 × 100 / 20), detail `18/20` | `75%`, `15 blocks` | `10%`, `2 blocks` | `5%`, `1 block` | no (18 / 20 = 0.9, not below 0.9) |
| `{"blocks":20,"late":2,"ontime":14,"early":1}` | `20` | `85%` (17 × 100 / 20), detail `17/20` | `70%`, `14 blocks` | `10%`, `2 blocks` | `5%`, `1 block` | yes (0.85 < 0.9) |
| `{"blocks":3,"late":0,"ontime":2,"early":1}` | `3` | `100%`, detail `3/3` | `67%` (66.67 rounded), `2 blocks` | `0%`, empty count | `33%` (33.33 rounded), `1 block` | no |
| `{"blocks":0}` | `0` | `—`, empty detail | `—`, empty count | `—`, empty count | `—`, empty count | no |

And the request is repeated 60 000 ms after the page loads.

#### AT-WEB-029 — Vehicle classification on the active-blocks page

- Covers: WEB-059
- Source: derived from `active_blocks_controller.js` `#classifyAdh()` with `earlyMsec = 120000`, `lateMsec = 420000`

| `schAdh` (ms) | Class | Reason |
|---|---|---|
| -420001 | late | -420001 < -420000 |
| -420000 | on time | not < -420000; not > 120000 |
| 0 | on time | |
| 120000 | on time | not > 120000 |
| 120001 | early | 120001 > 120000 |

#### AT-WEB-030 — Route entry counts and marker

- Covers: WEB-058, WEB-059
- Source: derived from `active_blocks_controller.js` `#renderRouteData()`

Given the limits of AT-WEB-029
And `activeBlockByRouteNameWithVehicles?r=5A%20-%20DC-Dulles` returns one route with id `5A` and three blocks:
block `B1` with vehicles `1001` (`schAdh` 0) and `1002` (`schAdh` -500000);
block `B2` with vehicle `1003` (`schAdh` 130000, `scheduleBased` true);
block `B3` with no vehicles
When the entry for route `5A` named `5A - DC-Dulles` is opened
Then the entry shows 1 on-time vehicle and 1 late vehicle
And the early count is hidden (vehicle `1003` is skipped because it is schedule based)
And the vehicle total is 2 and is highlighted as a warning (2 < 3 blocks)
And the entry's marker is the late colour
And block `B1` lists the vehicles `1001, 1002`

### AVL reports

#### AT-WEB-031 — AVL data selection by date range and vehicle

- Covers: WEB-110
- Source: derived from `AvlJsonQuery.getAvlJson()`

Given `AvlReports` holds these rows:

| vehicleId | time |
|---|---|
| `1001` | 2016-06-19 23:59:59 |
| `1001` | 2016-06-20 00:00:00 |
| `1001` | 2016-06-20 23:59:59 |
| `1001` | 2016-06-21 00:00:00 |
| `1001` | 2016-06-21 00:00:01 |
| `1002` | 2016-06-20 12:00:00 |

When `GET reports/avlJsonData.jsp?a=1&v=1001&beginDate=06-20-2016&numDays=1` is requested
Then `data` has exactly three objects, for vehicle `1001` at 2016-06-20 00:00:00, 2016-06-20 23:59:59 and 2016-06-21 00:00:00, in that order
(the range is `BETWEEN` 2016-06-20 00:00:00 and 2016-06-21 00:00:00, inclusive at both ends)

When `GET reports/avlJsonData.jsp?a=1&v=&beginDate=06-20-2016&numDays=1` is requested
Then `data` has four objects: the three above followed by vehicle `1002` at 2016-06-20 12:00:00
(ordered by vehicle identifier, then time)

#### AT-WEB-032 — AVL data time-of-day window

- Covers: WEB-110
- Source: derived from `AvlJsonQuery.getAvlJson()`

Given the rows of AT-WEB-031 plus vehicle `1001` at 2016-06-20 07:59:59 and at 2016-06-20 08:00:00
When `GET reports/avlJsonData.jsp?a=1&v=1001&beginDate=06-20-2016&numDays=1&beginTime=08:00` is requested
Then the missing end time defaults to `24:00`
And `data` has exactly two objects, at 2016-06-20 08:00:00 and 2016-06-20 23:59:59
(00:00:00 and 07:59:59 fall before 08:00; the row at 2016-06-21 00:00:00 has time of day 00:00:00)

#### AT-WEB-033 — Last GPS report per vehicle

- Covers: WEB-116, WEB-117
- Source: derived from `lastAvlJsonData.jsp`

Given the database clock reads 2016-06-21 12:00:00
And `AvlReports` holds these rows:

| vehicleId | time | lat | lon |
|---|---|---|---|
| `A` | 2016-06-20 11:00:00 | 38.90 | -77.40 |
| `A` | 2016-06-20 13:00:00 | 38.91 | -77.41 |
| `A` | 2016-06-21 11:00:00 | 38.92 | -77.42 |
| `B` | 2016-06-20 12:00:00 | 38.80 | -77.30 |

When `GET reports/lastAvlJsonData.jsp?a=1` is requested
Then `data` has exactly one object, with `vehicleId` `A`, `maxTime` 2016-06-21 11:00:00, `lat` 38.92 and `lon` -77.42
(vehicle `B`'s only report is exactly 24 hours old and the comparison is strictly greater-than; of `A`'s two reports inside the window the later one is chosen)

### Schedule adherence reports

#### AT-WEB-034 — Schedule adherence by route

- Covers: WEB-120, WEB-121
- Source: derived from `schAdhByRouteData.jsp`

Given `Routes` holds (configRev 1, shortName `5A`, name `5A - DC-Dulles`, routeOrder 1)
And `ArrivalsDepartures` holds these rows for configRev 1 and routeShortName `5A`:

| time | scheduledTime | scheduledTime − time | time − scheduledTime | Class with E = 60, L = 240 |
|---|---|---|---|---|
| 2016-06-20 08:00:00 | 2016-06-20 08:02:00 | 120 s | -120 s | early (120 > 60) |
| 2016-06-20 08:10:00 | 2016-06-20 08:11:00 | 60 s | -60 s | on time (60 is not > 60; -60 ≤ 240) |
| 2016-06-20 08:24:00 | 2016-06-20 08:20:00 | -240 s | 240 s | on time (240 is not > 240) |
| 2016-06-20 08:34:01 | 2016-06-20 08:30:00 | -241 s | 241 s | late (241 > 240) |
| 2016-06-20 08:40:00 | null | — | — | excluded |
| 2016-06-22 08:00:00 | 2016-06-22 08:00:00 | 0 s | 0 s | excluded: outside the date range |

When `GET reports/schAdhByRouteData.jsp?a=1&r=5A&beginDate=06-20-2016&numDays=1&allowableEarly=1.0&allowableLate=4.0` is requested
Then the status is 200 and the content type is `application/json`
And `data` has exactly one object with `early` 1, `ontime` 2, `late` 1, `total` 4 and `name` `5A - DC-Dulles`

#### AT-WEB-035 — Fractional allowable minutes are truncated

- Covers: WEB-104, WEB-121
- Source: derived from `schAdhByRouteData.jsp` and `SqlUtils.convertMinutesToSecs()`

Given the `Routes` row of AT-WEB-034
And one `ArrivalsDepartures` row for route `5A` with time 2016-06-20 08:00:00 and scheduledTime 2016-06-20 08:01:15 (75 s early)
When `GET reports/schAdhByRouteData.jsp?a=1&r=5A&beginDate=06-20-2016&numDays=1&allowableEarly=1.5&allowableLate=4.0` is requested
Then `data[0]` has `early` 1 and `ontime` 0
(`1.5` minutes becomes trunc(1.5) × 60 = 60 s, and 75 > 60; with the intended 90 s the row would be on time)

A port that computes `round(minutes × 60)` (recommended under WEB-104) has
`early` 0 and `ontime` 1.

#### AT-WEB-036 — Schedule adherence by stop

- Covers: WEB-124
- Source: derived from `schAdhByStopData.jsp`

Given `Stops` holds (configRev 1, id `S1`, name `Main St`) and (configRev 1, id `S2`, name `Oak Ave`)
And `ArrivalsDepartures` holds these rows for configRev 1 and routeShortName `5A` on 2016-06-20:

| directionId | stopId | stopOrder | scheduledTime − time | Class with E = 60, L = 240 |
|---|---|---|---|---|
| `0` | `S1` | 0 | 120 s | early |
| `0` | `S1` | 0 | 0 s | on time |
| `0` | `S2` | 1 | -300 s | late (300 > 240) |
| `1` | `S2` | 0 | 30 s | on time |

When `GET reports/schAdhByStopData.jsp?a=1&r=5A&beginDate=06-20-2016&numDays=1` is requested
Then `data` has exactly three objects in this order:

| direction_id | stop_name | early | ontime | late | total |
|---|---|---|---|---|---|
| `0` | `Main St` | 1 | 1 | 0 | 2 |
| `0` | `Oak Ave` | 0 | 0 | 1 | 1 |
| `1` | `Oak Ave` | 0 | 1 | 0 | 1 |

#### AT-WEB-037 — Schedule deviation histogram

- Covers: WEB-126
- Source: derived from `schAdhByTimeData.jsp`: bucket = `floor(d / 30) × 30`, `|d| < 3600`

Given `ArrivalsDepartures` holds rows for route `5A` on 2016-06-20 whose `scheduledTime − time` in seconds is:

| d | floor(d / 30) × 30 | Included |
|---|---|---|
| 45 | floor(1.5) × 30 = 30 | yes |
| 29 | floor(0.97) × 30 = 0 | yes |
| 0 | 0 | yes |
| -45 | floor(-1.5) × 30 = -60 | yes |
| -3599 | floor(-119.97) × 30 = -3600 | yes (3599 < 3600) |
| 3600 | — | no (3600 is not < 3600) |

When `GET reports/schAdhByTimeData.jsp?a=1&r=5A&beginDate=06-20-2016&numDays=1` is requested
Then `data` has exactly four objects in this order:

| time_period | counts_per_time_period |
|---|---|
| -3600 | 1 |
| -60 | 1 |
| 0 | 2 |
| 30 | 1 |

#### AT-WEB-038 — Histogram colouring and clipping

- Covers: WEB-127
- Source: derived from `schAdhByTimeChart.jsp`

Given `allowableEarly=1` and `allowableLate=4`

| time_period | Drawn | Colour | Reason |
|---|---|---|---|
| -1830 | no | — | below -1800 |
| -1800 | yes | late | -1800 / 60 = -30 < -4 |
| -300 | yes | late | -5 < -4 |
| -240 | yes | on time | -4 is not < -4; -4 < 1 |
| 30 | yes | on time | 0.5 < 1 |
| 60 | yes | early | 1 is not < 1 |
| 1200 | yes | early | |
| 1230 | no | — | above 1200 |

#### AT-WEB-039 — Grouped schedule adherence

- Covers: WEB-131, WEB-132
- Source: derived from `ScheduleAdherenceController.groupScheduleAdherence()`; the numeric form of the result is the port requirement stated under WEB-131

Given `ArrivalsDepartures` holds these rows on 2016-06-20:

| routeId | isArrival | time − scheduledTime |
|---|---|---|
| `R1` | true | 60 s |
| `R1` | false | 120 s |
| `R2` | true | 30 s |
| `R2` | true | scheduledTime is null |

When the grouped query runs for 2016-06-20, 1 day, 00:00:00 to 23:59:59, grouped by `routeId`, `byGroup = true`, no data type
Then the result, in any order, is (`R1`, count 2, scheduleAdherence 90) and (`R2`, count 1, scheduleAdherence 30)
((60 + 120) / 2 = 90; the null-schedule row is excluded)

When the same query runs with data type `arrival`
Then the result is (`R1`, count 1, scheduleAdherence 60) and (`R2`, count 1, scheduleAdherence 30)

When the same query runs with `byGroup = false` and identifiers [`R1`, ` `]
Then the result has two rows, both with `routeId` `R1`, with scheduleAdherence 60 and 120
(the blank identifier is dropped)

#### AT-WEB-040 — The Java date pattern mismatch

- Covers: WEB-132 (Quirk)
- Source: derived from `data/routeScheduleAdherence.jsp` (`SimpleDateFormat("yyyy-MM-dd")`, lenient)

Given the web process's own database has the agency tables
And the request `reports/data/routeScheduleAdherence.jsp?beginDate=06-20-2016&numDays=1&byGroup=true`
When the Java endpoint parses `beginDate`
Then it reads year 6, month 20 and day-of-month 2016, and the resulting date is earlier than 0100-01-01
And the response is an empty JSON array `[]` for any realistic data

The expected date is stated as a property because the exact value depends
on lenient calendar roll-over. A port's test adds `a=1` to the request, because
a port requires the agency (WEB-093, WEB-132), and asserts instead that it
returns the rows of 2016-06-20 from the database of agency `1`.

#### AT-WEB-041 — Schedule adherence summary with the configured limits

- Covers: WEB-130, WEB-135, WEB-136
- Source: derived from `ScheduleAdherenceController.routeScheduleAdherenceSummary()`; expected of a port (the Java endpoint answers 500 on PostgreSQL, WEB-136)

Given `transitme.web.userPredictionLimits = false`, `transitclock.web.scheduleEarlyMinutes = -120` and `transitclock.web.scheduleLateMinutes = 420`
And the selected rows have `time − scheduledTime` of -121 s, -120 s, 420 s and 421 s

| d | Class | Reason |
|---|---|---|
| -121 | early | not > 420; -121 < -120 |
| -120 | on time | not < -120 |
| 420 | on time | not > 420 |
| 421 | late | 421 > 420 |

When the summary is requested with `allowableEarly=1.0&allowableLate=4.0`
Then the request's limits are ignored
And the result is `[4, 25, 50, 25]`
(early: (1.0 − 3/4) × 100 = 25.0; on time: (1.0 − 2/4) × 100 = 50.0; late: 25.0)

#### AT-WEB-042 — Summary percentages lose a point to floating-point error

- Covers: WEB-136 (Quirk)
- Source: derived from `routeScheduleAdherenceSummary()`; IEEE-754 double arithmetic; expected of a port (the Java endpoint answers 500 on PostgreSQL, WEB-136)

Given 10 selected rows of which 1 is early, 6 are on time and 3 are late
Then the result is `[10, 9, 60, 30]`

| Category | Expression | Double result | Truncated |
|---|---|---|---|
| early | (1.0 − 9/10) × 100 | 9.999999999999998 | 9 |
| on time | (1.0 − 4/10) × 100 | 60.0 | 60 |
| late | (1.0 − 7/10) × 100 | 30.000000000000004 | 30 |

#### AT-WEB-043 — Summary with no rows

- Covers: WEB-136
- Source: derived from `routeScheduleAdherenceSummary()`: 0/0 is NaN, and NaN converts to integer 0

Given no rows are selected
Then the result is `[0, 0, 0, 0]`

### Prediction accuracy reports

#### AT-WEB-044 — Prediction-length bucket index

- Covers: WEB-144
- Source: derived from `PredictionAccuracyQuery.index()`, `addDataToMap()`: `(predLength + 15) / 30`, integer division truncating toward zero; a sample with a negative index is discarded

| Prediction length (s) | Index | Axis label (minutes) |
|---|---|---|
| −46 | −1 ((−46 + 15) / 30 = −31 / 30); discarded | none |
| −45 | −1 (−30 / 30); discarded | none |
| −44 | 0 (−29 / 30 truncates to 0); counted in bucket 0 (quirk under WEB-144) | 0.0 |
| −1 | 0 (14 / 30); counted in bucket 0 (quirk) | 0.0 |
| 0 | 0 | 0.0 |
| 14 | 0 | 0.0 |
| 15 | 1 | 0.5 |
| 44 | 1 | 0.5 |
| 45 | 2 | 1.0 |
| 884 | 29 | 14.5 |
| 885 | 30 | 15.0 |
| 899 | 30 | 15.0 |

A port that follows the SHOULD of WEB-144 discards all four negative rows.

#### AT-WEB-045 — Sample selection for the range and interval reports

- Covers: WEB-140, WEB-141
- Source: derived from `PredictionAccuracyQuery.doQuery()` (PostgreSQL form)

Given `PredictionAccuracy` holds these rows, all with `arrivalDepartureTime` 2016-06-20 08:00:00:

| # | routeId | routeShortName | predictedTime − predictionReadTime | predictionAccuracyMsecs |
|---|---|---|---|---|
| 1 | `r-5A` | `5A` | 00:01:00 | 1999 |
| 2 | `5A` | `X` | 00:14:59 | -1999 |
| 3 | `r-5A` | `5A` | 00:15:00 | 0 |
| 4 | `r-7` | `7` | 00:01:00 | 0 |

When samples are selected with `beginDate=06-20-2016`, `numDays=1`, `r=5A`, no source and no prediction type
Then exactly two samples are selected:
row 1 as (predLength 60, predAccuracy 1) and row 2 as (predLength 899, predAccuracy -1)
(1999 / 1000 and -1999 / 1000 truncate toward zero; row 2 matches on `routeId`; row 3 is not less than 15 minutes; row 4 is another route)

When samples are selected with `r` equal to a single space
Then rows 1, 2 and 4 are selected (no route condition)

When samples are selected with `numDays=32`
Then the request fails

#### AT-WEB-046 — Source and prediction-type conditions as the Java evaluates them

- Covers: WEB-098, WEB-099, WEB-142, WEB-143
- Source: derived from `PredictionAccuracyQuery.doQuery()`

| `source` | `predictionType` | Conditions added |
|---|---|---|
| empty | empty | none |
| `Transitime` | empty | `predictionSource = 'Transitime'` |
| `TransitClock` | empty | `predictionSource <> 'Transitime'` |
| `Other` | empty | `predictionSource <> 'Transitime'` |
| `TransitClock` | `AffectedByWaitStop` | `predictionSource <> 'Transitime'` and `affectedByWaitStop = false` |
| `TransitClock` | `NotAffectedByWaitStop` | `predictionSource <> 'Transitime'` and `affectedByWaitStop = false` |
| empty | `AffectedByWaitStop` | `affectedByWaitStop = false` |
| absent | `AffectedByWaitStop` | server error |

A port's test differs in these ways: the source condition of rows 3 to 6
follows the port rule under WEB-098; the wait-stop condition of rows 5, 7 and 8
is `affectedByWaitStop = true` (WEB-143); and row 2 gives HTTP 400, because
`Transitime` is not a value that WEB-093 accepts for `source`.

#### AT-WEB-047 — Range table

- Covers: WEB-146, WEB-147
- Source: derived from `PredAccuracyRangeQuery.addCols()`, `addRows()`

Given one prediction source and five selected samples, all with prediction length 60 s, with accuracies -61, -60, 0, 239 and 240 s
When `reports/predAccuracyRangeData.jsp` is requested with `allowableEarly=1.0` and `allowableLate=4.0`
Then E = 60 and L = 240
And the samples fall in bucket (60 + 15) / 30 = 2, labelled 2 × 30 / 60.0 = 1.0 minutes

| Accuracy | Class | Reason |
|---|---|---|
| -61 | too early | -61 < -60 |
| -60 | within bounds | not < -60; -60 < 240 |
| 0 | within bounds | |
| 239 | within bounds | 239 < 240 |
| 240 | too late | not < 240 |

And the column labels are, in order: none; `Earlier than predicted (more than 60 secs early)`; tooltip; `Within Bounds (60 secs early to 240 secs late)`; tooltip; `Later than predicted (more than 240 secs late)`; tooltip
And the table has exactly one row, whose first seven cells are:
1.0; 20.0 (100 × 1 / 5); `Earlier than predicted: 1 points, 20.0%`; 60.0 (100 × 3 / 5); `Within Bounds: 3 points, 60.0%`; 20.0; `Too Late: 1 points, 20.0%`
And the Java output has an eighth cell `Later than predicted: 1 points, 20.0%`, which a port omits

#### AT-WEB-048 — Range endpoint responses

- Covers: WEB-146
- Source: derived from `predAccuracyRangeData.jsp`

| Request to `reports/predAccuracyRangeData.jsp` | Status |
|---|---|
| `?a=1&beginDate=06-20-2016` (no `numDays`) | 200 with a plain-text message |
| `?a=1&beginDate=06-20-2016&numDays=1&allowableEarly=abc` | 416 |
| `?a=1&beginDate=06-20-2016&numDays=1&r=5A`, no matching rows | 416, message begins `No data for beginDate=06-20-2016 numDays=1 beginTime=null endTime=null routeIds=[5A] source=null allowableEarlyMsec=60 allowableLateMsec=240` |
| `?a=1&beginDate=06-20-2016&numDays=1` (no `r`), no matching rows | Java: 500 (quirk under WEB-146). A port: the same no-data answer as the row above |
| `?a=1&beginDate=06-20-2016&numDays=1` (no `r`), rows present | 200, DataTable JSON, header `Access-Control-Allow-Origin: *` |
| `?a=1&beginDate=06-20-2016&numDays=1&r=5A`, rows present for route `5A` | 200, DataTable JSON, header `Access-Control-Allow-Origin: *` |

#### AT-WEB-049 — Interval bounds by percentage

- Covers: WEB-152
- Source: derived from `PredAccuracyIntervalQuery.getMin()`, `getMax()`; indexes computed in double arithmetic then truncated

| n | p | lower index | upper index | Arithmetic |
|---|---|---|---|---|
| 10 | 70 | 1 | 8 | trunc(10 × 0.3 / 2) = trunc(1.5); trunc(10 × 0.85) = trunc(8.5) |
| 20 | 70 | 3 | 17 | trunc(3.0); trunc(17.0) |
| 5 | 70 | 0 | 4 | trunc(0.75); trunc(4.25) |
| 7 | 95 | 0 | 6 | trunc(0.175); trunc(6.825) |
| 5 | 100 | 0 | 4 | trunc(0); last element |
| 5 | 0 | absent | absent | |

#### AT-WEB-050 — Interval table with percentage intervals

- Covers: WEB-150, WEB-151
- Source: derived from `PredAccuracyIntervalQuery.addCols()`, `addRows()`

Given one prediction source `S` and five selected samples, all with prediction length 120 s, with accuracies 70, -10, 20, -30 and 0 s
When `reports/predAccuracyIntervalsData.jsp` is requested with `intervalsType=PERCENTAGE` and `intervalPercentage1=70` and no `intervalPercentage2`
Then the table has four columns: an unlabelled number, a number labelled `S`, and two interval columns
And it has 31 rows whose first cells are 0.0, 0.5, 1.0, ... 15.0
And the row for 2.0 minutes (bucket (120 + 15) / 30 = 4) has the further cells 10, -30 and 70
(sorted samples -30, -10, 0, 20, 70; mean 50 / 5 = 10; lower index trunc(5 × 0.3 / 2) = 0 gives -30; upper index trunc(5 × 0.85) = 4 gives 70)
And every other row has three null cells after its first cell

#### AT-WEB-051 — Interval table with standard-deviation intervals

- Covers: WEB-151
- Source: derived from `PredAccuracyIntervalQuery.addRows()` and `Statistics.getSampleStandardDeviation()`

Given one prediction source and five selected samples, all with prediction length 120 s, with accuracies 0, 10, 20, 30 and 40 s
When the table is built with `intervalsType=STD_DEV`
Then the table has six columns (one value column and four interval columns for the source)
And the row for 2.0 minutes has the cells 20, 4, 36, -4 and 44 after its first cell
(mean = 100 / 5 = 20; squared deviations 400 + 100 + 0 + 100 + 400 = 1000; sample variance 1000 / 4 = 250; sd = √250 ≈ 15.811; 20 − 15.811 = 4.189 → 4; 20 + 15.811 = 35.811 → 36; 20 − 1.5 × 15.811 = −3.717 → −4; 20 + 23.717 = 43.717 → 44)

#### AT-WEB-052 — Buckets with fewer than five samples are empty

- Covers: WEB-151
- Source: derived from `PredAccuracyIntervalQuery.addRows()`, `MIN_DATA_POINTS_PER_PRED_BUCKET = 5`

Given one prediction source and four selected samples, all with prediction length 120 s
When the interval table is built with `intervalsType=PERCENTAGE` and `intervalPercentage1=70`
Then the table still has 31 rows
And the row for 2.0 minutes has null in its value and interval cells

#### AT-WEB-053 — Scatter data

- Covers: WEB-155
- Source: derived from `predAccuracyScatterData.jsp`

Given the `PredictionAccuracy` rows of AT-WEB-045, each with a `predictionSource` other than `MBTA_seconds`
When `GET reports/predAccuracyScatterData.jsp?a=1&beginDate=06-20-2016&numDays=1&r=5A` is requested
Then the Java endpoint returns one row, (899, -1), from row 2 only
(the filter is `routeId = '5A'`; row 1 has that value only as its short name; row 3 has length 900, which is not < 900)

A port that matches identifier or short name (WEB-155) returns (60, 1) and (899, -1).

When the same request is made with `r=9` and no row matches
Then the status is 400

#### AT-WEB-054 — Prediction accuracy CSV

- Covers: WEB-160, WEB-089
- Source: derived from `predAccuracyCsv.jsp`

Given the `PredictionAccuracy` rows of AT-WEB-045, each with a `predictionSource` other than `MBTA_seconds`
When `GET reports/predAccuracyCsv.jsp?a=1&beginDate=06-20-2016&numDays=1&r=5A` is requested
Then the response has media type `application/csv` (a `charset` parameter may follow it) and `Content-Disposition: filename=predAccuracy.csv`
And the first line is `pred_length_secs,accuracy_secs,predicted_time,actual_time,prediction_read_time,source,route,direction,trip,stop,vehicle,affected_by_wait_stop`
And there is exactly one data line, for row 1, beginning `60,1,` and with `r-5A` in its seventh field
(the filter is `routeShortName = '5A'`, so row 2 is excluded; the route column reports `routeId`)

When `GET reports/predAccuracyCsv.jsp?a=1&beginDate=06-20-2016` is requested
Then the body is `For predAccuracyCsv.jsp must specify parameters 'a' (agencyId), 'beginDate', and 'numDays'.`

#### AT-WEB-055 — Route performance as the Java computes it

- Covers: WEB-165
- Source: derived from `RoutePerformanceQuery.query()`

Given `PredictionAccuracy` holds these rows with `arrivalDepartureTime` inside the requested range:

| routeId | predictionAccuracyMsecs | Inside −60000..240000 |
|---|---|---|
| `R1` | 30000 | yes |
| `R1` | -30000 | yes |
| `R1` | 600000 | no |
| `R2` | 120000 | yes |

When the query runs with `allowableEarly=1.0` (msecLo = −60000) and `allowableLate=4.0` (msecHi = 240000) and no source
Then the result is, in this order: (`R2`, performance 120000) and (`R1`, performance 0)
((30000 − 30000) / 2 = 0; ordering is by performance descending)

This test pins the Java behavior. A port that redefines performance as
the share of predictions inside the window (WEB-165) expects (`R2`, 1.0)
and (`R1`, 2/3) instead.

### Schedule reports

#### AT-WEB-056 — Trip naming in the schedule tables

- Covers: WEB-170, WEB-171
- Source: derived from `scheduleHorizStopsReport.jsp`, `scheduleVertStopsReport.jsp`

The header text is shown for the horizontal page; the vertical page puts a line break where the space is (WEB-171).

| tripShortName | tripId | blockId | Header text |
|---|---|---|---|
| `101` | `868588900` | `SE-08` | `Trip 101` |
| absent | `8685` | `SE-08` | `Trip 8685` |
| absent | `868588900` | `SE-08` | `Block SE-08` (the name has 9 characters, more than 6) |

### Maps

#### AT-WEB-057 — Live-map polling back-off

- Covers: WEB-204
- Source: derived from `maps/map.jsp` `vehicleLocationsCallback()`: start 1000 ms, double when nothing changed, cap 20 000 ms

Given a route has just been selected, so the polling interval is 1000 ms

| Response | Interval afterwards (ms) |
|---|---|
| contains a vehicle not seen before | 1000 |
| same vehicles, same `loc.time` values | 2000 |
| unchanged | 4000 |
| unchanged | 8000 |
| unchanged | 16000 |
| unchanged | 20000 (32000 capped) |
| one vehicle has a new `loc.time` | 20000 (the Java never shortens it) |

When the user selects a route
Then the interval is 1000 ms again

A port that resets the interval when new data arrives (recommended under
WEB-204) has 1000 in the last row.

#### AT-WEB-058 — Stale vehicles are removed

- Covers: WEB-204
- Source: derived from `maps/map.jsp` `hideThingsIfStale()`

Given the last successful vehicle response arrived at time T
When the staleness check runs at T + 30 000 ms
Then nothing is removed (30 000 is not greater than 30 000)
When it runs at T + 30 300 ms
Then all vehicle markers are removed

#### AT-WEB-059 — Vehicle movement steps

- Covers: WEB-205
- Source: derived from `maps/map.jsp` `animateVehicle()`

| Old and new position both visible | Horizontal pixels | Vertical pixels | Steps |
|---|---|---|---|
| yes | 0 | 0 | 1 |
| yes | 4 | 2 | 4 |
| yes | 3 | 25 | 10 |
| no | 300 | 0 | 1 |

#### AT-WEB-060 — Stop prediction text

- Covers: WEB-207
- Source: derived from `maps/map.jsp` `predictionCallback()`

| `pred[].min` values | Text |
|---|---|
| (none) | `No Predictions` |
| 5 | `5 minutes` |
| 5, 12 | `5, 12 minutes` |
| 5, 12, 20 | `5, 12 & 20 minutes` |

And the request for stop `4992` of route short name `21` is `{api}/command/predictions?rs=21%7C4992`

#### AT-WEB-061 — Schedule-adherence map circle sizes

- Covers: WEB-215, WEB-216
- Source: derived from `schAdhMap.jsp`

| `schAdh` (ms) | Drawn | Radius | Fill | Arithmetic |
|---|---|---|---|---|
| absent | no | — | — | |
| 0 | no (Java); yes, radius 5, `#37E627` (port) | — | — | zero is falsy |
| -120000 | yes | 5 | `#37E627` | not < -120000 |
| -153000 | yes | 6 | `#E6D83E` | 5 − (−153000 + 120000) / 33000 = 5 + 1 |
| -960000 | yes | 5 + 840000 / 33000 ≈ 30.45 | `#E6D83E` | |
| -2000000 | yes | same as -960000 | `#E6D83E` | clamped to -960000 |
| 30000 | yes | 5 | `#37E627` | not > 30000 |
| 46500 | yes | 6 | `#E34B71` | 5 + (46500 − 30000) / 16500 |
| 180000 | yes | 5 + 150000 / 16500 ≈ 14.09 | `#E34B71` | |
| 500000 | yes | same as 180000 | `#E34B71` | clamped to 180000 |

And the page requests `{api}/command/vehiclesDetails?onlyAssigned=true` on load and again every 10 000 ms.

### Synoptic

#### AT-WEB-062 — Stop and vehicle projections

- Covers: WEB-227, WEB-228
- Source: derived from `synoptic/index.jsp` `routeConfigCallback()`, `vehicleUpdate()`

Given `routesDetails` returns a route with one direction `0`
And two shapes for direction `0`: trip pattern `tpA` with length 1000 and trip pattern `tpB` with length 800
And four stops in direction `0` with `pathLength` 0, 250, 250 and 500
Then `routeLength` is 1000
And the stops' distances are 0, 250, 500 and 1000
And their projections are 0, 0.25, 0.5 and 1.0

Given `vehiclesDetails` returns vehicle `1001` with `tripPattern` `tpB`, `distanceAlongTrip` 400, `direction` `0` and no `licensePlate`
Then its projection is 400 / 800 = 0.5, its line index is 0 and its label is `1001`

Given vehicle `1002` with `licensePlate` `ABC-123` and `direction` `1`
Then its label is `ABC-123` and its line index is 1

#### AT-WEB-063 — Placement on the linear layout

- Covers: WEB-229
- Source: derived from `synoptic.js` `setObjectPosition()`

Given a linear layout with left margin x0 = 40 and line length W = 800

| Line | Projection | Horizontal centre | Arithmetic | Java, centre of a vehicle icon 30 pixels wide |
|---|---|---|---|---|
| forward | 0 | 40 | 40 + 800 × 0 | 40 |
| forward | 0.25 | 240 | 40 + 800 × 0.25 | 240 |
| forward | 1.0 | 840 | 40 + 800 | 815 (left edge 840 − 15 = 825 > 800, set to 800; 800 + 15) |
| return | 0 | 840 | 40 + 800 − 0 | 815 (as the row above) |
| return | 0.25 | 640 | 40 + 800 − 200 | 640 |
| return | 1.0 | 40 | 40 + 800 − 800 | 40 |

The "Horizontal centre" column is what a port MUST produce, for vehicles
and stops alike. The last column is the Java result for a vehicle; it
differs in the two rows affected by the quirk under WEB-229. For a stop
mark (10 pixels wide) the Java centre is 5 less than the "Horizontal
centre" column in the unclamped rows (35, 235, 635, 35) and 800 in the two
clamped rows (left edge 840 − 5 = 835 > 800, set to 800, and the mark is
centred on it).

#### AT-WEB-064 — Placement on the circular layout

- Covers: WEB-229
- Source: derived from `synoptic.js` `setObjectPosition()`, `__getXYPositionByPixelDistance()`

Given a circular layout with left margin x0 = 60, W = 800, the forward line at y = 80 and the return line at y = 300, so H = 220 and the perimeter is 2 × (800 + 220) = 2040

| Projection | s = 2040 × p | Edge | Position | Arithmetic |
|---|---|---|---|---|
| 0.25 | 510 | top (510 < 800) | x = 570 on the forward line | 60 + 510 |
| 0.45 | 918 | right (800 ≤ 918 < 1020) | y = 198 on the right edge | 80 + (918 − 800) |
| 0.75 | 1530 | bottom (1020 ≤ 1530 < 1820) | x = 350 on the return line | 60 + 800 − (1530 − 1020) |
| 0.95 | 1938 | left (1938 ≥ 1820) | y = 182 on the left edge | 300 − (1938 − 1820) |

#### AT-WEB-065 — Synoptic vehicle icon and headway text

- Covers: WEB-230, WEB-231
- Source: derived from `synoptic/index.jsp` `vehicleAlternColorCallBack()`, `infoVehicle`

| `schAdh` (ms) | Icon |
|---|---|
| 0 | normal |
| 119999 | normal |
| 120000 | alert |
| -120000 | alert |

| `headway` (ms) | Text |
|---|---|
| 90000 | `1.50 min` |
| 600000 | `10.00 min` |
| -1 | `—` |

### Front end

#### AT-WEB-066 — classNames joins truthy parts

- Covers: WEB-253
- Source: existing test `transitclockWebapp/frontend/utils.test.js` (`joins truthy parts with spaces`, `skips falsy parts`)

| Call | Result |
|---|---|
| `classNames('a', 'b', 'c')` | `'a b c'` |
| `classNames('a', null, undefined, false, '', 'b')` | `'a b'` |

#### AT-WEB-067 — No in-browser stylesheet compiler

- Covers: WEB-252, WEB-250
- Source: existing tests `transitclockWebapp/src/test/java/org/transitclock/webapp/jsp/JspStylesheetAuditTest.java` `noJspReferencesTailwindPlayCdn()`, `includesJspLinksBundledTailwind()`

Given every page template and partial of the web application
Then none contains the text `@tailwindcss/browser`
And none contains the text `cdn.tailwindcss.com`
And the shared page header contains the text `/dist/tailwind.css`

#### AT-WEB-068 — Template tag-library audit (not applicable to a port)

- Covers: none
- Source: existing tests `transitclockWebapp/src/test/java/org/transitclock/webapp/jsp/JspTaglibAuditTest.java` `everyJspTaglibUriIsExpected()`, `preludeDeclaresExpectedTaglibs()`

These tests assert that every JSP declares only the `jakarta.tags.core`
and `jakarta.tags.fmt` tag libraries and that the shared prelude declares
both. They guard a JSP-specific migration and have no counterpart in a Go
port. They are listed so that the transcription of existing tests is
complete.

> **Quirk.** `layout.tag` also declares `jakarta.tags.functions`; the audit
> as described covers `.jsp` files.

### Additional page-level scenarios

#### AT-WEB-069 — Context root serves the welcome page and the stylesheet

- Covers: WEB-001, WEB-003, WEB-050
- Source: derived from `web.xml` (`welcome-file-list`, `default-content-type`) and the WAR layout in `pom.xml`

When `GET /` (the context root) is requested
Then the status is 200
And the content type is `text/html; charset=UTF-8`
And the body is the welcome page, which asks the user to pick an agency from the sidebar
When `GET dist/tailwind.css` is requested
Then the status is 200 and the body is a stylesheet

#### AT-WEB-070 — An unauthenticated request is refused

- Covers: WEB-010
- Source: derived from the Security note under WEB-010; a test of the reimplementation
- Applies: a port that authenticates its users itself

Given a request with no cookies, no `Authorization` header and no API key parameter
When `GET reports/lastAvlJsonData.jsp?a=1` is requested
Then the response is 401, or a redirect to the login page
And the body contains no report data

#### AT-WEB-071 — Unhandled errors become the default error response

- Covers: WEB-007, WEB-009
- Source: derived from `WebLoggingFilter.doFilter()` and `predAccuracyRangeData.jsp` (the over-31-days error is not caught)

When `GET reports/predAccuracyRangeData.jsp?a=1&beginDate=06-20-2016&numDays=32` is requested
Then the status is 500
And the server log has an error entry beginning `Filter caught exception: `

#### AT-WEB-072 — The agency list is re-read after five minutes

- Covers: WEB-015
- Source: derived from `WebAgency.getCachedOrderedListOfWebAgencies()` (`updateCacheIfShould(5 minutes)`)

Given `WebAgencies` holds only active agency `1`
And a page was rendered at time T, which read the table
And a row for active agency `2` is inserted at T + 1 minute
And nothing but page rendering reads the agency list in the meantime (see the quirk under WEB-016)
When a page is rendered at T + 4 minutes
Then the sidebar lists only agency `1`
When a page is rendered at T + 6 minutes
Then the sidebar lists agencies `1` and `2`

#### AT-WEB-073 — Active-blocks route list

- Covers: WEB-056
- Source: derived from `active_blocks_controller.js` `#renderRoutes()`

Given `{api}/command/activeBlocksByRouteWithoutVehicles` returns
`{"routes":[{"id":"5A","name":"5A - DC-Dulles","block":[{"id":"B1"},{"id":"B2"}]},{"id":"7","name":"7 - Crosstown","block":[{"id":"B3"}]}]}`
When `status/activeBlocks.jsp?a=1` loads
Then the page shows two route entries, in this order
And the first shows `5A`, `5A - DC-Dulles` and `2 blocks`
And the second shows `7`, `7 - Crosstown` and `1 block`
And no per-route request is made until an entry is opened

#### AT-WEB-074 — Server status cards and the unreachable-Core notice

- Covers: WEB-053, WEB-062
- Source: derived from `serverStatusGrid.tag`, `status/serverStatus.jsp`, `dashboard/index.jsp`

Given the Core of agency `1` returns three monitor results:
(type `A`, message `m1`, no statistics), (type `B`, empty message), (type `C`, message `m3`, statistics `{"k1": "v1", "k2": "v2"}`)
When `status/serverStatus.jsp?a=1` is rendered
Then the page shows exactly two cards
And the card headed `A` shows the text `m1`
And the card headed `C` shows `k1` with `v1` and `k2` with `v2`

Given the Core of agency `1` cannot be reached, and the failure is an error with text `E1` caused by an error with text `E2`
When `dashboard/index.jsp?a=1` is rendered
Then the status is 200
And the server status panel shows `Could not reach Core` and a detail line that contains `E1`, then ` -> `, then `E2` (in the Java each is preceded by its error class name and `: `, for example `java.lang.RuntimeException: E1 -> java.net.ConnectException: E2`; a remote-interface exception repeats its cause inside its own message, so there the text of `E2` appears twice)
And the other two panels are rendered normally

#### AT-WEB-075 — Disk-space page charts the largest tables

- Covers: WEB-064
- Source: derived from `status/dbDiskSpace.jsp` (`chartView.setRows(0, 7)`; the charting library's row range is inclusive)

Given the totals query returns ten table rows in descending size followed by the `Total:` row
When `status/dbDiskSpace.jsp?a=1` is rendered
Then the bar chart has eight bars, for the eight largest tables (rows 0 through 7)
And the totals table shows all eleven rows with `Total:` last
When the user sorts the totals table by any column in either direction
Then `Total:` is still the last row

#### AT-WEB-076 — Route selector options and form defaults

- Covers: WEB-096, WEB-097
- Source: derived from `params/routeAllOrSingle.jsp`, `params/fromDateNumDaysTime.jsp`, `params/allowableEarlyLate.jsp`

Given `{api}/command/routes` returns `{"routes":[{"id":"r-5A","shortName":"5A","longName":"DC-Dulles"},{"id":"r-7","shortName":"7","longName":"Crosstown"}]}`
And the server's date is 2016-06-20
When `reports/predAccuracyRangeParams.jsp?a=1` is rendered
Then the route selector's options are, in order: `All Routes` with the value of one space character; `5A DC-Dulles` with the value `5A`; `7 Crosstown` with the value `7`
And `beginDate` defaults to `06-20-2016`
And `numDays` offers 1 through 31 and defaults to `1`
And `beginTime` and `endTime` are empty
And `allowableEarly` defaults to `1.0` and `allowableLate` to `4.0`
And the form posts to `predAccuracyRangeChart.jsp` with a hidden field `a` = `1`

#### AT-WEB-077 — AVL map: empty result and export

- Covers: WEB-112, WEB-113
- Source: derived from `map/javascript/avlMap.js` `processAvlCallback()`, `createExport()`

Given `reports/avlJsonData.jsp` returns `{"data": []}`
When the user presses Submit on `reports/avlMap.jsp?a=1`
Then the page alerts `No AVL data for the criteria specified.`

Given `reports/avlJsonData.jsp` returns two rows:
`{"vehicleId":"1001","time":"2016-06-20 08:00:00.0","assignmentId":"SE-08","lat":38.9,"lon":-77.4,"speed":5.5,"heading":90}` and
`{"vehicleId":"1002","time":"2016-06-20 08:00:05.0","lat":38.8,"lon":-77.3,"speed":0,"heading":0}`
When the user follows the Export link
Then the downloaded text is exactly these two lines, each ended by a line feed:

```
vehicleId,time,latitude,longitude,speed,heading,assignmentId
1001,2016-06-20 08:00:00.0,38.9,-77.4,5.5,90,SE-08
```

(only the first vehicle is exported)

#### AT-WEB-078 — AVL playback interpolation and rate

- Covers: WEB-114
- Source: derived from `map/javascript/animation.js` `interpolatePosition()` and `avlMap.js` rate handlers

Given the first vehicle has rows at 08:00:00 at (38.0, -77.0) and at 08:00:10 at (38.1, -77.2)
When the playback instant is 08:00:02.5
Then the marker is at (38.025, -77.05)
(k = 2.5 / 10 = 0.25; 38.0 + 0.25 × 0.1; −77.0 + 0.25 × −0.2)

| Action sequence from rate 1 | Rate shown |
|---|---|
| fast-forward | `2X` |
| fast-forward, fast-forward | `4X` |
| rewind | `0.5X` |
| fast-forward, rewind | `1X` |

#### AT-WEB-079 — Combined bar of the schedule-adherence-by-route chart

- Covers: WEB-122
- Source: derived from `schAdhByRouteChart.jsp`

Given the data endpoint returns route `A` with early 1, ontime 2, late 1, total 4 and route `B` with early 0, ontime 3, late 3, total 6
Then the chart has three bars: `A`, `B` and `Combined`
And the `Combined` bar represents early 1, ontime 5, late 4, total 10
And its annotations are `40.0%` (late), `50.0%` (on time) and `10.0%` (early)
And its late tooltip is `Late: 4 out of 10 stops`
And bar `B` has no annotation on its early segment (count 0)

Given the data endpoint returns one route
Then the chart has one bar and no `Combined` bar

#### AT-WEB-080 — Route performance table display and drill-down

- Covers: WEB-166, WEB-165 (Quirk)
- Source: derived from `reports/javascript/routePerformanceTable.js` `drawChart()`

Given the form's fields serialize to `a=1&beginDate=06-20-2016&numDays=1&beginTime=&endTime=&source=TransitClock&predictionType=&allowableEarly=1.0&allowableLate=4.0`
And `routePerformanceData.jsp` returns `[{"routeId":"R2","performance":120000},{"routeId":"R1","performance":0}]`
When the user presses "Update report"
Then the table has two rows
And the first row's route cell is the text `R2` linking to `predAccuracyRangeChart.jsp?<the serialized fields>&r=R2`
And the Java page displays its performance cell as `12000000%` (120000 × 100, with a percent sign)

The last step pins the Java display, which is the evidence for the quirk
under WEB-165; a port's test asserts its redefined percentage instead.

#### AT-WEB-081 — Live map requests

- Covers: WEB-200, WEB-201, WEB-202, WEB-203
- Source: derived from `maps/map.jsp`

When `maps/map.jsp?a=1&r=5A&s=4992` loads
Then it requests `{api}/command/agencyGroup`
And it requests `{api}/command/routesDetails?r=5A&s=4992`
And it does not show a route selector
And its vehicle polls request `{api}/command/vehiclesDetails?r=5A&s=4992&numPreds=2`

When `maps/map.jsp?a=1` loads
Then it requests `{api}/command/agencyGroup` and fits the map to the returned extent
And it requests `{api}/command/routes?keepDuplicates=true` and shows a route selector
When the user selects the route whose `id` is `r-5A`
Then it requests `{api}/command/routesDetails?r=r-5A`

When `maps/map.jsp?a=1&r=5A&showUnassignedVehicles=true` loads
Then its vehicle polls request `{api}/command/vehiclesDetails?r=5A&r=`

Given `agencyGroup` returns an empty `agency` list
Then the map is fitted to the box from (25, -130) to (55, -70)

#### AT-WEB-082 — Speed in the live-map vehicle popup

- Covers: WEB-206
- Source: derived from `maps/map.jsp` `formatSpeed()`: `(speed × 3.6).toFixed(1)`

Given verbose mode

| `loc.speed` (m/s) | Text |
|---|---|
| 10 | `36.0 km/hr` |
| 0 | `0.0 km/hr` |
| 12.5 | `45.0 km/hr` |

#### AT-WEB-083 — Synoptic layout selection

- Covers: WEB-225, WEB-226
- Source: derived from `synoptic/index.jsp` `routeConfigCallback()` and `synoptic.js` `drawLine()`, `repaint()`

When `synoptic/index.jsp?a=1` loads
Then the route selector's first entry is `Select Route` with an empty value
And no diagram is drawn

| `shape[0].patternType` | Directions in the route | Drawn |
|---|---|---|
| `linear` | 1 | the forward line only |
| `linear` | 2 | the forward line and the return line |
| `circular` | 1 or 2 | one closed rectangle |
| any other value | any | nothing |

### Port-requirement scenarios

These tests state behavior this section requires of a port where it
deliberately differs from the Java system. Where it helps, a test also says
what the Java system does.

#### AT-WEB-084 — Request values are bound and checked against their type

- Covers: WEB-083, WEB-093, WEB-100
- Source: derived from WEB-083 and WEB-093; a test of the reimplementation

Given `VehicleEvents` holds one event each for vehicles `1001` and `O'Hare 1` on 2016-06-20
When the vehicle event report is requested for agency `1`, 2016-06-20, one day, and each value of `v` below
Then the result is as listed

| `v` | Events returned |
|---|---|
| `1001` | the event of `1001` |
| `O'Hare 1` | the event of `O'Hare 1` |
| `'` | none |

When any report that takes `numDays` is requested with `numDays=1x`
Then the port answers HTTP 400 naming `numDays`

#### AT-WEB-085 — Vehicle event report with the fields its own form submits

- Covers: WEB-118, WEB-119
- Source: derived from `vehicleEventData.jsp` and `SqlUtils.timeRangeClause()` (Java); WEB-119 quirk (port)

Given `VehicleEvents` holds, for vehicle `1001`, an event at 2016-06-20 09:00:00 with description `Vehicle became predictable` and an event at 2016-06-21 10:00:00 with description `Vehicle assigned to block`
And an event for vehicle `1002` at 2016-06-20 09:30:00
When `GET reports/vehicleEventData.jsp?a=1&v=1001&beginDate=06-20-2016&endDate=06-21-2016` is requested
Then the Java system answers HTTP 400 (`numDays` is absent, and parsing it fails)
And a port answers HTTP 200 with two events, newest first: 2016-06-21 10:00:00 and then 2016-06-20 09:00:00, each with its `time` and `description`

#### AT-WEB-086 — Database error text is not sent to the client

- Covers: WEB-086
- Source: derived from WEB-086; a test of the reimplementation

Given the agency database has no `AvlReports` table
When `GET reports/lastAvlJsonData.jsp?a=1` is requested
Then a port answers HTTP 500 with a fixed message that does not contain the table name

#### AT-WEB-087 — Report dates are interpreted in the agency's time zone

- Covers: WEB-094, WEB-095
- Source: derived from WEB-095 (port requirement)

Given agency `1` is in the time zone `America/New_York` and the web server process runs in UTC
And `AvlReports` holds a row for vehicle `1001` at 2016-06-20T03:30:00Z (2016-06-19 23:30 in the agency's zone)
And a row for vehicle `1001` at 2016-06-21T03:30:00Z (2016-06-20 23:30 in the agency's zone)
When `GET reports/avlJsonData.jsp?a=1&v=1001&beginDate=06-20-2016&numDays=1` is requested
Then a port returns exactly the second row
(the range is 2016-06-20 00:00 to 2016-06-21 00:00 Eastern, which is 2016-06-20T04:00:00Z to 2016-06-21T04:00:00Z)

When the same request adds `beginTime=23:00&endTime=23:59`
Then a port still returns exactly the second row (its local time of day is 23:30)

The Java system's result for this fixture depends on the server and
database session time zones and is not specified.

#### AT-WEB-088 — Map tiles come from the configured source

- Covers: WEB-198
- Source: derived from `WebConfigParams.java` and `maps/map.jsp`

Given `transitclock.web.mapTileUrl = https://tiles.example.org/{z}/{x}/{y}.png` and `transitclock.web.mapTileCopyright = Example Maps`
When `maps/map.jsp?a=1` is rendered
Then the map's tile layer uses the URL template `https://tiles.example.org/{z}/{x}/{y}.png`
And the map's attribution includes `Example Maps`

Given neither parameter is set
Then the tile URL template is `https://tile.openstreetmap.org/{z}/{x}/{y}.png` and the attribution includes `OpenStreetMap`

## 7. Open questions

Everything tagged Unverified in this section, plus questions the code
could not answer.

1. **Agency name lookup (WEB-016).** How long a name lookup against an
   unreachable Core blocks the first page render after each re-read of the
   agency list.
2. **`getAvlWithMatchesJson` (WEB-110).** Confirmed to have no caller in
   this repository; whether an external deployment calls it is unknown.
3. **Synoptic stop line (WEB-227).** Which line a running system draws
   stops on, and whether REST stop objects carry `direction`.
4. **MySQL.** No MySQL branch of any report was verified, and several
   cannot work with the shipped forms. Whether any deployment still uses
   MySQL for agency databases is a product question.
5. **Missing translation keys (WEB-025).** The intended label of
    `div.stopis` is unknown. `div.Heading` is presumably `Heading`, the value
    of the similar key `div.dheading`.
6. **Intended semantics of "Route Performance" (WEB-165).** The code
    averages accuracy; the display implies a percentage. The proposed
    definition in WEB-165 is an inference.
