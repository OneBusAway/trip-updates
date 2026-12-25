# 01 — Domain model and database schema

> **Tie-breaker.** Where this section and the Java code disagree, the Java code
> decides, except where the section states a departure on purpose. See
> [00-conventions.md](00-conventions.md#the-tie-breaker-the-java-decides).

## 1. Scope

This section specifies every persisted entity of TransitClock, the database
tables behind them, the geometry value types the entities are built from, the
behaviour that lives on the entity classes (time-window tests on blocks,
schedule-time handling on trips, route ordering, validation of vehicle-location
reports, and so on), and the query helpers that other sections call to read and
delete rows.

Derived from (paths relative to `transitclock/src/main/java/org/transitclock/`):

- `db/structs/**` — all entity and value classes.
- `db/webstructs/ApiKey.java`, `db/webstructs/WebAgency.java` — table shape only.
- `db/GenericQuery.java`, `db/GenericCsvQuery.java`.
- `transitclock/src/main/resources/ddl_*_org_transitime_db_structs.sql`,
  `ddl_*_org_transitime_db_webstructs.sql`, `named_queries.hbm.xml`.
- `utils/Geo.java` — only the functions the geometry value types delegate to.
- Tests under `transitclock/src/test/java/org/transitclock/db/`.

Left to other sections:

- The asynchronous batched writer (`DataDbLogger`), session and connection
  handling (`HibernateUtils`), and the configuration framework: see
  `02-configuration-and-runtime.md`.
- `Time`, `StringUtils`, `Geo` in full: see `03-utilities.md`.
- How GTFS files are turned into the configuration entities, how trip patterns
  and blocks are built, and the in-memory snapshot `DbConfig`: see
  `04-gtfs-import.md`.
- The in-memory vehicle state (`core/VehicleState.java`), spatial and temporal
  matches: see `06-matching.md`. The *persisted* `db/structs/VehicleState` is
  specified here.
- API-key validation and web-agency lookup behaviour: see `11-rest-api.md`.

## 2. Concepts

- **Entity** — a row type with its own table. **Embedded value** — a group of
  columns stored inside the owning entity's table (`Location`, `Extent`,
  `ScheduleTime`).
- **Configuration data** — the static description of the transit network
  (agency, routes, stops, trips, blocks, calendars, …). It is written by the
  GTFS import and never changed by the running system. Every configuration row
  carries a **`configRev`** (configuration revision, a non-negative integer);
  several revisions coexist in the same tables.
- **Travel-time data** — the expected travel time for each segment of each
  trip and the expected dwell time at each stop. It carries a
  **`travelTimesRev`** (travel-times revision) and also records the `configRev`
  it was built for. Travel times are regenerated from history independently of
  GTFS imports.
- **Runtime data** — rows the running system generates continuously: vehicle
  location reports, matches, arrivals and departures, predictions, events,
  prediction-accuracy samples, headways, holding times, vehicle-state
  snapshots, monitoring events. Most carry a `configRev` column that records
  which configuration was live when the row was written; they are not
  *versioned* by it (nothing deletes or selects them by revision).
- **Active revisions** — the single row that names the live
  `(configRev, travelTimesRev)` pair.
- **Stop path** — the piece of route geometry leading *to* a stop from the
  previous stop of a trip pattern: an ordered list of locations whose last
  point is at (or near) the stop. The first stop path of a trip pattern leads
  to the first stop; GTFS-224 and GTFS-226 say when it has zero length and
  when it runs from the start of the shape.
- **Segment** — the straight line between two consecutive locations of a stop
  path.
- **Trip pattern** — an ordered list of stop paths shared by all trips that
  serve the same stops along the same shape.
- **Block** — the ordered list of trips one vehicle operates in one service
  day under one service ID. A vehicle is "assigned" to a block.
- **Service ID** — the GTFS `service_id`; selects the days a trip or block
  runs (see Calendar and CalendarDate).
- **Wait stop** — a stop the vehicle must not leave before its scheduled
  departure time. **Layover stop** — a stop at which the driver may take a
  break and the vehicle may leave the route geometry. The two are separate
  flags of a stop path: the first stop of a trip normally has both, but neither
  implies the other.
- **AVL report** — one automatic-vehicle-location observation: vehicle ID,
  GPS time, latitude, longitude, and optional speed, heading and assignment.
- **Agency ID** — TransitClock's own identifier of a deployment, which is also
  the name of its database. It is *not* the GTFS `agency_id`.

## 3. Requirements

### 3.1 Storage conventions

**[DATA-001]** (Core) Each agency's data MUST live in its own database (or
schema), selected by the TransitClock agency ID. No table carries an agency-ID
column. The two web tables (`ApiKeys`, `WebAgencies`, see 3.28) live in a
separate "web" database shared by all agencies.
*Source: `db/structs/*` static helpers taking `agencyId` and calling `HibernateUtils.getSession(agencyId)`.*

**[DATA-002]** (Core) Table and column names MUST be those given in the tables
of this section. Names are written here in the mixed case used by the Java
field names; they are created unquoted, so PostgreSQL stores them folded to
lower case (`ArrivalsDepartures.avlTime` is `arrivalsdepartures.avltime`), and
SQL that references them MUST NOT quote them in mixed case.

Primary keys are written in this section as column **sets**, listed in the
order the fields are declared in the Java class. The order of the columns
inside a composite key is not part of the contract: it does not affect which
rows are legal or how rows are read. It does decide which queries the key's
index can serve, and it differs between schema generations:

- the checked-in DDL (3.30) orders them differently from this section, for
  example `Routes (id, configRev)`, `Stops (id, configRev)`,
  `TripPatterns (id, configRev)`, `StopPaths (tripPatternId, stopPathId,
  configRev)`, `Trips (tripId, startTime, configRev)`,
  `Frequencies (tripId, startTime, configRev)`,
  `Blocks (serviceId, configRev, blockId)`,
  `CalendarDates (serviceId, date, configRev)`,
  `Transfers (toStopId, fromStopId, configRev)`,
  `FareAttributes (fareId, configRev)`,
  `VehicleEvents (vehicleId, time, eventType)`, `MonitoringEvents (type, time)`,
  `ArrivalsDepartures (vehicleId, tripId, time, stopId, isArrival, gtfsStopSeq)`;
  `Agencies (configRev, agencyName)`, `AvlReports (vehicleId, time)`,
  `Matches (vehicleId, avlTime)` and `VehicleStates (vehicleId, avlTime)` are
  as written here. The foreign keys of the join and element tables list their
  columns in the same DDL order (`Blocks_serviceId, Blocks_configRev,
  Blocks_blockId`);
- a schema generated by the mapper version in the build (Hibernate 6.5.3)
  orders the columns of every table and of every key by that version's own
  column-ordering rule (by storage size class, then by name), which is a third
  order. No schema generated by 6.5.3 is checked in, so that order is not
  tabulated here.

A port MUST NOT rely on the column order of a primary key for query speed; a
query that scans a time range MUST be served by one of the secondary indexes
tabulated per table (or by an index the port adds).
*Source: `ddl_postgres_org_transitime_db_structs.sql`; `@Id` field order in `db/structs/*`; Hibernate 6.5.3 `ColumnOrderingStrategyStandard.orderConstraintColumns()` (read from the jar).*

**[DATA-003]** (Core) Unless a table in this section says otherwise, the
logical column types map as follows.

| Logical type (this spec) | Java type | PostgreSQL | MySQL | Oracle |
|---|---|---|---|---|
| `string(N)` | `String` with `length=N` | `varchar(N)` | `varchar(N)` | `varchar2(N char)` |
| `string` (no length) | `String` | `varchar(255)` | `varchar(255)` | `varchar2(255 char)` |
| `int` | `int` / `Integer` | `int4` | `integer` | `number(10,0)` |
| `long` | `long` / `Long` | `int8` | `bigint` | `number(19,0)` |
| `short` | `short` | `int2` | `smallint` | `number(5,0)` |
| `bool` | `boolean` / `Boolean` | `boolean` | `bit` | `number(1,0)` |
| `float` | `float` / `Float` | `float4` | `float` | `float` |
| `double` | `double` / `Double` | `float8` | `double precision` | `double precision` |
| `timestamp` | `java.util.Date`, `TemporalType.TIMESTAMP` | `timestamp` (without time zone) | `datetime(3)` | `timestamp` |
| `date` | `java.util.Date`, `TemporalType.DATE` | `date` | `date` | `date` |
| `blob` | serialized Java object | `bytea` | `blob` / `mediumblob` | `raw(N)` / `long raw` |

The three database columns give the spellings used in the checked-in DDL
files (3.30), which an old mapper version generated. The mapper version in the
build (Hibernate 6.5.3) spells some of the same types differently when it
generates a schema: on PostgreSQL `integer`, `bigint`, `smallint` and
`timestamp(6)` (the same storage types as `int4`, `int8`, `int2` and
`timestamp`), and on MySQL `datetime(6)` in place of `datetime(3)` (DATA-262).
It also restricts two columns to the names of their Java enumerations,
`AvlReports.assignmentType` and `TravelTimesForStopPaths.howSet`: with a CHECK
constraint on PostgreSQL and an `enum(…)` type on MySQL, so such a database rejects
any other value. On MySQL it makes `Blocks.routeIds` a `varbinary(500)`.
A port compares types by meaning, not by spelling.

A Java primitive (`int`, `boolean`, `double`, `float`) can never be read back
as null; the boxed types (`Integer`, `Boolean`, `Double`, `Float`) can. The
"Null" column of each table below says whether the *code* can write a null; it
is **not** a statement about the DDL. The generated DDL declares `NOT NULL`
on exactly: the primary-key columns of every table; the target-side columns
of the three join tables (`trips_*`, `stopPaths_*`,
`travelTimesForStopPaths_id`); and the `DTYPE` discriminator of
`ArrivalsDepartures`. Every other column is nullable in the database, also
those marked "no" below. This holds for the checked-in DDL and for
Hibernate 6.5.3 (every persisted primitive field carries an explicit `@Column`,
and that version forces `NOT NULL` on a primitive only when the column is
implicit).
*Source: `ddl_postgres_…`, `ddl_mysql_…`, `ddl_oracle_…` files; entity annotations; Hibernate 6.5.3 `Dialect.columnType()`, `MySQLDialect.columnType()` (read from the jar).*

**[DATA-004]** (Core) Identifier columns use the default identifier length of
60 characters (`HibernateUtils.DEFAULT_ID_SIZE = 60`) unless a different length
is stated. Stop-path IDs use 120 (two identifiers joined by `_to_`), trip-pattern
IDs use 120 (`TripPattern.TRIP_PATTERN_ID_LENGTH`), and headsigns use 255
(`TripPattern.HEADSIGN_LENGTH`).
*Source: `db/hibernate/HibernateUtils.java` `DEFAULT_ID_SIZE`; `TripPattern.java`.*

**[DATA-005]** (Core) A `timestamp` column holds a wall-clock time without
zone. The Java processes set the JVM default time zone to the agency time zone
at start-up and the persistence layer converts instants to and from the column
using that default zone, so the stored value is the **agency-local wall-clock
time** with millisecond precision. An implementation that shares a database
with the Java system MUST read and write `timestamp` columns the same way.
*Source: `applications/Core.java` (`TimeZone.setDefault`), `utils/TimeZoneSetter.java`; entity `@Temporal(TemporalType.TIMESTAMP)` fields.*

> **Porting note** — The agency-local convention was confirmed on PostgreSQL
> with the checked-in configuration. A deployment that sets
> `hibernate.jdbc.time_zone` stores another zone; check that setting before
> sharing its database. Around a
> daylight-saving "fall back" hour, local wall-clock storage is ambiguous: two
> different instants map to the same stored value, which can violate primary
> keys that include a timestamp (AvlReports, Matches, VehicleStates): of two
> reports of one vehicle exactly one hour apart in that hour, the second is
> dropped (observed).

**[DATA-006]** (Core) Eight tables have a surrogate key marked "generated" in
this section: `ActiveRevisions`, `TravelTimesForTrips`,
`TravelTimesForStopPaths` (32-bit) and `Predictions`, `PredictionAccuracy`,
`StopPathPredictions`, `HoldingTimes`, `Headway` (64-bit). The values have no
meaning and MUST NOT be relied on for ordering. The entities declare only
"generate automatically" (`@GeneratedValue`, strategy `AUTO`) and leave the
mechanism to the mapper, so the mechanism is a property of the mapper version
and of how the database was created. Three generations exist:

| Schema created by | Mechanism |
|---|---|
| the mapper version in the build (Hibernate 6.5.3) | the application draws the ID from a per-table sequence and writes it in the `INSERT`; the column itself is a plain `NOT NULL` column |
| an older mapper version, PostgreSQL or Oracle (and the checked-in DDL, 3.30) | as above, but from one sequence `hibernate_sequence` with increment 1 shared by all tables |
| the checked-in MySQL DDL | the eight `id` columns are `auto_increment`; the database assigns the ID |

**This requirement matters only when a Java process may insert rows into a
database after the port has inserted rows into it** (the two run side by side,
or a cut-over is rolled back). A port that takes over for good, after which
no Java process ever inserts into these eight tables, may use
any unique-ID scheme, including identity columns, and can skip the rest of
this requirement.

The convention of Hibernate 6.5.3, which a port sharing a writer role with the
current Java system MUST follow:

1. **Sequence.** One sequence per table, named `<TableName>_SEQ`:
   `ActiveRevisions_SEQ`, `TravelTimesForTrips_SEQ`,
   `TravelTimesForStopPaths_SEQ`, `Predictions_SEQ`, `PredictionAccuracy_SEQ`,
   `StopPathPredictions_SEQ`, `HoldingTimes_SEQ`, `Headway_SEQ` (created
   unquoted, so PostgreSQL stores `predictions_seq` and so on). Each starts at
   1 and increments by **50**, so successive draws return 1, 51, 101, 151, ….
   On a database without sequences (MySQL) a one-row table of the same name
   with the single column `next_val` (initially 1) stands in: a draw reads
   `next_val` under a row lock, stores `next_val + 50`, and returns the value
   read.
2. **Block (the "pooled" convention).** A value `V` drawn from the sequence is
   the **highest** ID of the block that the draw reserves. The block is
   `V − 49 … V` (50 IDs). The one exception is `V = 1`, the first value of a
   new sequence, which reserves ID 1 alone. So the draws 1, 51, 101 reserve
   `{1}`, `2 … 51`, `52 … 101`.
3. **Use.** A process draws a value the first time it needs an ID for a table,
   hands out the IDs of that block in ascending order, and draws again when
   the block is used up. The unused remainder of a block is lost when the
   process ends; gaps are normal, and IDs of rows written by two processes
   interleave.

A port MUST therefore, for each value `V` it draws, use only IDs in
`V − 49 … V` (only ID 1 when `V = 1`) and MUST NOT use `V + 1 … V + 49`:
those belong to whichever process draws next (its block is `V + 1 … V + 50`).
It MAY draw one value per inserted row and use `V` itself as the ID; that
wastes 49 IDs per row but never collides.

Evidence for the above:

- *Read from the Hibernate 6.5.3 jar (bytecode):* the sequence name is the
  table name plus `_SEQ` (`IdentifierGeneratorUtil.collectParameters()` sets
  the name base to the table name; `SequenceStyleGenerator.DEF_SEQUENCE_SUFFIX`);
  the increment is 50 unless a legacy naming strategy is configured
  (`IdentifierGeneratorUtil.defaultIncrement()`), and none is configured
  anywhere in the repository; an increment above 1 selects the pooled
  optimizer (`OptimizerFactory.determineImplicitOptimizerName()`); the block
  rule of step 2, including the `V = 1` exception
  (`PooledOptimizer.generate()`: `value = hiValue − (incrementSize − 1)`
  unless `hiValue` equals the initial value); the column name `next_val`
  (`SequenceStyleGenerator.DEF_VALUE_COLUMN`).
- *From the Hibernate documentation, not re-read from the jar:* that `AUTO`
  resolves to this sequence-style generator for integer keys on every dialect,
  and the read-and-add behaviour of the MySQL stand-in table.
- *Observed on PostgreSQL:* the importer creates the eight sequences with start
  1 and increment 50, and IDs within one run start at 1 without gaps.

*Source: `@GeneratedValue` on the `id` fields of the eight entities; `transitclock/pom.xml` (`org.hibernate.orm:hibernate-core` 6.5.3.Final); Hibernate 6.5.3 classes named above; `create sequence hibernate_sequence` in the checked-in PostgreSQL and Oracle DDL; `auto_increment` in the checked-in MySQL DDL.*

> **Unverified** — Confirm these against the real database before a port
> shares a writer role with the Java system:
>
> 1. *Which generation the database is.* List its sequences (`\ds` in
>    PostgreSQL). If the eight `<TableName>_SEQ` sequences exist with
>    increment 50, the convention above applies. If only `hibernate_sequence`
>    exists, the database was created by an older version and the current
>    Java code cannot insert into it until the new sequences are created.
> 2. *Where each sequence stands relative to the rows.* The example
>    configuration (`docs/examples/postgres_hibernate.cfg.xml`) sets
>    `hibernate.hbm2ddl.auto` to `update`. On a database made from the
>    checked-in DDL that setting creates the eight new sequences starting at 1
>    beside `hibernate_sequence` (observed). If the tables already hold rows, a
>    sequence is then **behind** `max(id)` of its table and inserts fail on
>    duplicate keys until it is advanced. Compare each sequence's next value
>    with `max(id)`.
> 3. *MySQL.* A database created from the checked-in MySQL DDL has
>    `auto_increment` columns and no `<TableName>_SEQ` tables; whether the
>    current Java code was ever run against such a database, and what it then
>    does, was not established.

> **Quirk** — The checked-in DDL files were generated by an old mapper
> version and do not describe what the current code needs: the PostgreSQL and
> Oracle files define the single `hibernate_sequence`, and the MySQL file
> declares the eight `id` columns `auto_increment` and defines no sequence
> tables. See 3.30.

**[DATA-007]** (Core) Two columns hold **Java-serialized objects** (the
`java.io.ObjectOutputStream` format). A non-Java implementation cannot read
them and MUST replace them (see Porting notes for the recommended shapes):

| Table.column | Java type serialized | Logical content |
|---|---|---|
| `Blocks.routeIds` | `java.util.HashSet<String>` | the set of route IDs served by the block |
| `TravelTimesForStopPaths.travelTimesMsec` | `java.util.ArrayList<Integer>` | travel time in milliseconds for each travel-time segment, in order |

All other collections are stored relationally (join tables or element tables,
DATA-008).
*Source: `Block.java` field `routeIds`; `TravelTimesForStopPath.java` field `travelTimesMsec`.*

**[DATA-008]** (Core) Ordered collections are stored in separate tables with
an explicit zero-based position column:

| Owner | Collection | Table | Position column |
|---|---|---|---|
| `StopPaths` | locations of the path | `StopPath_locations` | `locations_ORDER` |
| `Trips` | schedule times, one per stop path | `Trip_scheduledTimesList` | `scheduledTimesList_ORDER` |
| `TripPatterns` | its stop paths | `TripPattern_to_Path_joinTable` | `listIndex` |
| `Blocks` | its trips | `Block_to_Trip_joinTable` | `listIndex` |
| `TravelTimesForTrips` | per-stop-path travel times | `TravelTimesForTrip_to_TravelTimesForPath_joinTable` | `listIndex` |

Readers MUST return the elements in ascending position order.
*Source: `@ElementCollection`/`@OrderColumn`, `@JoinTable` annotations on `StopPath`, `Trip`, `TripPattern`, `Block`, `TravelTimesForTrip`.*

**[DATA-009]** (Core) Entities are classified as follows. "Rev key" is the
column a row is selected and purged by.

| Class | Table | Category | Rev key | Tier |
|---|---|---|---|---|
| `ActiveRevisions` | `ActiveRevisions` | control | — | Core |
| `ConfigRevision` | `ConfigRevision` | control | `configRev` (one row per revision) | Core |
| `Agency` | `Agencies` | configuration | `configRev` | Core |
| `Calendar` | `Calendars` | configuration | `configRev` | Core |
| `CalendarDate` | `CalendarDates` | configuration | `configRev` | Core |
| `Route` | `Routes` | configuration | `configRev` | Core |
| `Stop` | `Stops` | configuration | `configRev` | Core |
| `StopPath` | `StopPaths`, `StopPath_locations` | configuration | `configRev` | Core |
| `TripPattern` | `TripPatterns`, `TripPattern_to_Path_joinTable` | configuration | `configRev` | Core |
| `Trip` | `Trips`, `Trip_scheduledTimesList` | configuration | `configRev` | Core |
| `Block` | `Blocks`, `Block_to_Trip_joinTable` | configuration | `configRev` | Core |
| `Frequency` | `Frequencies` | configuration | `configRev` | Core |
| `Transfer` | `Transfers` | configuration | `configRev` | Extended |
| `FareAttribute` | `FareAttributes` | configuration | `configRev` | Extended |
| `FareRule` | `FareRules` | configuration | `configRev` | Extended |
| `TravelTimesForTrip` | `TravelTimesForTrips`, join table | travel-time | `travelTimesRev` (+ `configRev`) | Core |
| `TravelTimesForStopPath` | `TravelTimesForStopPaths` | travel-time | `travelTimesRev` (+ `configRev`) | Core |
| `AvlReport` | `AvlReports` | runtime | — | Core |
| `Match` | `Matches` | runtime | — (`configRev` recorded) | Core |
| `ArrivalDeparture` (`Arrival`, `Departure`) | `ArrivalsDepartures` | runtime | — (`configRev` recorded) | Core |
| `Prediction` | `Predictions` | runtime | — (`configRev` recorded) | Core |
| `PredictionAccuracy` | `PredictionAccuracy` | runtime | — | Extended |
| `PredictionEvent` | `PredictionEvents` | runtime | — | Extended |
| `PredictionForStopPath` | `StopPathPredictions` | runtime | — | Extended |
| `Headway` | `Headway` | runtime | — (`configRev` recorded) | Extended |
| `HoldingTime` | `HoldingTimes` | runtime | — (`configRev` recorded) | Extended |
| `VehicleEvent` | `VehicleEvents` | runtime | — | Core |
| `VehicleState` | `VehicleStates` | runtime | — | Core |
| `VehicleConfig` | `VehicleConfigs` | runtime (auto-discovered vehicles) | — | Core |
| `MonitoringEvent` | `MonitoringEvents` | runtime | — | Extended |
| `DbTest` | `DbTest` | diagnostic | — | Extended |
| `ApiKey` | `ApiKeys` (web database) | web | — | Core |
| `WebAgency` | `WebAgencies` (web database) | web | — | Core |

The tier says whether a Core-tier implementation must create and write the
table. `Predictions` is Core because storing predictions is
(`08-prediction-generation.md`, PRED-080); `VehicleStates` because a row is
queued at the end of report processing (DATA-225); `ApiKeys` and `WebAgencies`
because the REST API cannot authorise a request or find an agency without
them (`11-rest-api.md`, API-040 to API-047).
*Source: `db/structs/*`, `db/webstructs/*`.*

### 3.2 Revisions: `ActiveRevisions` and `ConfigRevision`

Table `ActiveRevisions` (at most one row):

| Column | Type | Null | Notes |
|---|---|---|---|
| `id` | `int` | no | primary key, generated (DATA-006) |
| `configRev` | `int` | no | live configuration revision; −1 when none |
| `travelTimesRev` | `int` | no | live travel-times revision; −1 when none |

Table `ConfigRevision` (one row per imported configuration revision):

| Column | Type | Null | Notes |
|---|---|---|---|
| `configRev` | `int` | no | primary key |
| `processedTime` | `timestamp` | yes | when the import ran |
| `zipFileLastModifiedTime` | `timestamp` | yes | last-modified time of the GTFS zip, when the feed came from a zip file |
| `notes` | `string(512)` | yes | free text supplied to the import |

**[DATA-010]** (Core) The live revision pair MUST be read from the single
`ActiveRevisions` row with no filter. If the table is empty, or reading it
fails for any reason (including more than one row), the reader MUST create a
new in-memory object with `configRev = −1` and `travelTimesRev = −1` and
persist it in the session it was given. A read failure is reported on standard
error ("Exception when reading ActiveRevisions object from database so will
create it") and is otherwise swallowed.
*Source: `ActiveRevisions.java` `get(Session)`.*

> **Quirk** — Because any exception leads to "create a new row", a database
> with two `ActiveRevisions` rows silently gains a third with −1/−1 each time
> it is read inside a transaction that commits. A reimplementation SHOULD
> instead fail loudly when more than one row exists.

**[DATA-011]** (Core) The convenience reader that takes an agency ID MUST open
its own session, call DATA-010, close the session, and return the object. If
the database raises an error it MUST log it and return "no value" (null); it
MUST NOT propagate the error. The newly created default row of DATA-010 is
*not* written by this reader: it opens no transaction and never flushes, so
the default −1/−1 object exists only in memory and the table stays empty.
(Under the ID convention of DATA-006 the Java reader still uses up one ID each
time, because the ID is assigned when the object is scheduled, not when it is
inserted; it therefore draws a value from `ActiveRevisions_SEQ` about once in
50 such reads.)
*Source: `ActiveRevisions.java` `get(String agencyId)`.*

**[DATA-012]** (Core) An `ActiveRevisions` value is *valid* if and only if
`configRev >= 0` and `travelTimesRev >= 0`.
*Source: `ActiveRevisions.java` `isValid()`.*

**[DATA-013]** (Core) The live pair is changed only by mutating the one row:
`setConfigRev(session, n)` and `setTravelTimesRev(session, n)` set the field
and schedule the row for insert-or-update in the caller's session, so that the
new revision becomes live atomically with the commit of the data it refers to.
The variants without a session only change the in-memory value. The two
revisions are updated independently: a GTFS import sets both (new configuration
plus the travel times built or copied for it); a travel-time regeneration sets
only `travelTimesRev`. The callers are specified in `04-gtfs-import.md` and
`09-travel-times-and-prediction-accuracy.md`.
*Source: `ActiveRevisions.java` `setConfigRev()`, `setTravelTimesRev()`.*

**[DATA-014]** (Core) One `ConfigRevision` row MUST be written for every
imported configuration revision. The GTFS import writes it as the last object
of the import's single transaction, so the row exists exactly when the
revision's data was committed (`04-gtfs-import.md`, "Writing to the
database"). The entity also has a stand-alone `save(agencyId)` that writes the
row in a session and transaction of its own and logs and swallows a database
error; nothing in the Java system calls it.
*Source: `ConfigRevision.java` constructor, `save()`; `gtfs/DbWriter.java` `actuallyWriteData()` (the only writer).*

> **Quirk** — On error `ConfigRevision.save()` neither rolls back nor rethrows;
> the session is simply closed. A port does not need this function.

### 3.3 Geometry value types

`Location`, `Vector`, `VectorWithHeading` and `Extent` are immutable value
types (an `Extent` is mutable only while it is being built). All distance
results are metres. `R = 6371000.0` m is the Earth radius used everywhere.

All arithmetic in this subsection is IEEE-754 double precision (`float64`),
evaluated **in the order written**, one rounded operation at a time, with no
fused multiply-add. Results feed truncations elsewhere (travel-time
interpolation in `06-matching.md`), where the last bit of a distance decides
between two millisecond values, so the order of operations is part of the
contract. Two conversions are used:

- `toRadians(x)` is the Java expression `Math.toRadians(x)`, which Java
  defines as `x × 0.017453292519943295` (one multiplication by the constant
  π/180). It is **not** `x × π / 180` (two rounded operations, which gives
  different last bits).
- `toDegrees(x)` is the Java expression `Math.toDegrees(x)`, which Java
  defines as `x × 57.29577951308232` (one multiplication by the constant
  180/π).

`cos` and `atan2` are Java's `Math.cos` and `Math.atan2`, whose results are
within one (`cos`) or two (`atan2`) units in the last place of the exact
value; `sqrt` is the exactly
rounded IEEE square root (`Math.sqrt`).

> **Porting note** — In Go write `x * 0.017453292519943295` (or
> `x * (math.Pi / 180)`, whose constant folds to the same double), never
> `x * math.Pi / 180`. The Go compiler may fuse `a*b + c` into one
> fused-multiply-add instruction on some architectures (arm64, ppc64, s390x),
> which changes last bits in DATA-021, DATA-024 and DATA-026; wrap each
> product in an explicit conversion, `float64(a*b) + c`, to prevent it. Go's
> `math.Cos` is not guaranteed to return the same last bit as Java's
> `Math.cos` for every argument; the recorded values of
> `15-end-to-end-acceptance.md` (subsection 6.19) are the check that an
> implementation's results agree where it matters.

#### Location

**[DATA-020]** (Core) A `Location` is a pair of IEEE-754 doubles `(lat, lon)`
in decimal degrees. When embedded in an entity it occupies two `double`
columns named `lat` and `lon`. Two locations are equal if and only if both
coordinates have identical bit patterns (so `NaN` equals `NaN`, and `0.0` does
not equal `−0.0`). The hash is `31 * (31 * 1 + h(lat)) + h(lon)` where
`h(d) = (int)(bits(d) XOR (bits(d) >>> 32))` and `bits` is the 64-bit IEEE
representation; only the equality contract matters to a port.
*Source: `Location.java` `equals()`, `hashCode()`.*

**[DATA-021]** (Core) `distance(a, b)` between two locations MUST use the
equirectangular approximation, not the haversine formula:

```
lat1 = toRadians(a.lat)        lon1 = toRadians(a.lon)
lat2 = toRadians(b.lat)        lon2 = toRadians(b.lon)
x = (lon2 − lon1) × cos((lat1 + lat2) / 2)
y = lat2 − lat1
distance = sqrt(x × x + y × y) × 6371000.0
```

Each coordinate is converted to radians **first** (four multiplications by
0.017453292519943295) and the differences are taken afterwards; converting the
difference of the degrees instead gives different last bits. `a` is the
receiver (`a.distance(b)`); the two orders of the arguments can differ in the
sign of `x` and `y` only, so the result is symmetric.
*Source: `Location.java` `distance(Location)`; `utils/Geo.java` `distance(Location, Location)` (`Math.toRadians`, `RADIUS_OF_EARTH_IN_METERS = 6371000`).*

**[DATA-022]** (Core) The text form of a location is `[<lat>, <lon>]` with
each coordinate formatted with exactly five decimal places and at least one
integer digit (Java `DecimalFormat("0.00000")`, half-even rounding), for
example `[37.50000, -122.25000]`.
*Source: `Location.java` `toString()`; `utils/Geo.java` `format()`.*

#### Vector

**[DATA-023]** (Core) A `Vector` is an ordered pair of locations `(l1, l2)`.
Its `length()` is `distance(l1, l2)` (DATA-021).
*Source: `Vector.java` `length()`.*

**[DATA-024]** (Core) The distance from a location `p` to a vector `v` and the
**match distance along the vector** (how far from `v.l1` the closest point of
`v` lies) MUST be computed from the three pairwise distances only:

```
d1 = distance(p, v.l1)
d2 = distance(p, v.l2)
len = distance(v.l1, v.l2)

if len == 0:           distance = d1         matchDistance = 0
else:
    v1 = ((len × len + d1 × d1) − d2 × d2) / (2 × len)   # projection of p onto v, from l1
    if v1 <= 0:        distance = d1         matchDistance = 0
    else if v1 > len:  distance = d2         matchDistance = len
    else:              dSquared = d1 × d1 − v1 × v1
                       if dSquared < 0: dSquared = 0
                       distance = sqrt(dSquared)
                       matchDistance = v1
```

The clamp to zero before the square root is required: rounding can make
`d1 × d1 − v1 × v1` slightly negative. The two results are computed by two
separate functions that each evaluate `d1`, `d2`, `len` and `v1` as above.
*Source: `Vector.java` `distance(Location)`, `matchDistanceAlongVector(Location)`; `Location.java` same-named methods; `utils/Geo.java` `distance(Location, Vector)`, `matchDistanceAlongVector()`.*

**[DATA-025]** (Core) The orientation of a vector MUST be computed from signed
east and north components measured with DATA-021:

```
corner  = Location(l1.lat, l2.lon)
xLength = distance(l1, corner);       negate if l2.lon < l1.lon
yLength = distance(corner, l2);       negate if l2.lat < l1.lat
heading() = toDegrees(atan2(xLength, yLength))   # clockwise from north, in [−180, 180]
angle()   = atan2(yLength, xLength)              # radians, counter-clockwise from east
```

`distance` is DATA-021 with the arguments in the order shown. For a
zero-length vector both lengths are `0.0` and `atan2(0.0, 0.0)` is `0.0`.

*Source: `Vector.java` `orientation()`, `heading()`, `angle()`.*

**[DATA-026]** (Core) Sub-vectors are obtained by **linear interpolation in
latitude/longitude space**, with `ratio = (len == 0) ? 0 : d / len`:

- `beginning(d)` = `(l1, m)`
- `end(d)` = `(m, l2)`
- `locAlongVector(d)` = second point of `beginning(d)`, i.e. `m`
- `middle(d1, d2)` = `beginning(d2).end(d1)`

where `len = distance(l1, l2)` (DATA-021) and

```
m.lat = l1.lat + ratio × (l2.lat − l1.lat)
m.lon = l1.lon + ratio × (l2.lon − l1.lon)
```

(the difference first, then the product, then the sum; each a separate
rounded operation). `ratio` is not clamped: a `d` larger than the length extrapolates beyond `l2`,
and a negative `d` extrapolates before `l1`.
*Source: `Vector.java` `beginning()`, `end()`, `locAlongVector()`, `middle()`.*

> **Quirk** — `middle(d1, d2)` passes `d1` to `end()` of the *shortened*
> vector, whose length is `d2`, so the ratio used is `d1/d2` of the shortened
> vector — which is the correct point. The result's length is `d2 − d1` as
> intended. No fix needed; noted because it looks wrong on first reading.

#### VectorWithHeading

**[DATA-027]** (Core) A `VectorWithHeading` is a `Vector` that caches its
heading as a 32-bit float normalised to `[0, 360]`: compute `heading()`
(DATA-025) in double precision, narrow it to a 32-bit float `h`, and if
`h < 0` replace it by `float32(float64(h) + 360.0)`. A zero-length vector has
heading 0.
*Source: `VectorWithHeading.java` constructor.*

> **Quirk** — The sum is rounded to 32 bits, so a heading that is negative but
> closer to zero than about −0.000015 degrees becomes exactly `360.0`, not a
> value just below it. DATA-028 treats 360 and 0 as the same direction, so
> nothing depends on it; a port that prints headings should expect `360.0`.

**[DATA-028]** (Core) `headingOK(vehicleHeading, allowableDelta)` MUST return
true when the vehicle heading is `NaN` (unknown). Otherwise:

```
delta = |vehicleHeading − segmentHeading|
while delta > 360: delta −= 360
if delta > 180: delta = 360 − delta
return delta < allowableDelta          # strict
```

All three arguments and `delta` are 32-bit floats and every operation is
rounded to 32 bits.

*Source: `VectorWithHeading.java` `headingOK()`; `utils/Geo.java` `headingOK()`.*

#### Extent

**[DATA-029]** (Core) An `Extent` is a latitude/longitude bounding rectangle
stored in four `double` columns `minLat`, `maxLat`, `minLon`, `maxLon`. A new
extent starts as `minLat = minLon = +∞`, `maxLat = maxLon = −∞`. Adding a
location or another extent widens each bound with strict comparisons. Equality
is bit-wise on all four values.
*Source: `Extent.java` `add(Location)`, `add(Extent)`, `equals()`.*

> **Quirk** — An extent to which nothing was added (an agency with no routes, a
> route with no trip patterns) keeps its infinite bounds, and those are what is
> written to the database. PostgreSQL `float8` stores `Infinity`; MySQL
> `double` rejects it. A reimplementation MAY store NULLs for an empty extent
> if nothing else reads the table.

**[DATA-030]** (Core) `isWithinDistance(loc, distance)` MUST be the following
approximate test, with the constant `METERS_PER_DEGREE = 110996.45`:

```
dLat = distance / 110996.45
if minLat > loc.lat + dLat or maxLat < loc.lat − dLat: return false
dLon = distance / (110996.45 × cos(toRadians((minLat + maxLat) / 2)))
if minLon > loc.lon + dLon or maxLon < loc.lon − dLon: return false
return true
```

Latitude and longitude are tested independently, so a point diagonally off a
corner can be accepted although it is farther than `distance`.
*Source: `Extent.java` `isWithinDistance()`.*

**[DATA-031]** (Extended) The text form of an extent is
`[minLat=…, maxLat=…, minLon=…, maxLon=…]` with five-decimal formatting
(DATA-022).
*Source: `Extent.java` `toString()`.*

### 3.4 Agency

Table `Agencies` — configuration; primary key `(configRev, agencyName)`.

| Column | Type | Null | Notes |
|---|---|---|---|
| `configRev` | `int` | no | PK |
| `agencyName` | `string(60)` | no | PK; GTFS `agency_name` |
| `agencyId` | `string(60)` | yes | GTFS `agency_id` (not the TransitClock agency ID) |
| `agencyUrl` | `string` | yes | |
| `agencyTimezone` | `string(40)` | yes | IANA zone name, e.g. `America/Los_Angeles` |
| `agencyLang` | `string(15)` | yes | |
| `agencyPhone` | `string(15)` | yes | |
| `agencyFareUrl` | `string` | yes | |
| `minLat`,`maxLat`,`minLon`,`maxLon` | `double` | no | embedded `Extent`: union of the extents of all routes |

**[DATA-035]** (Core) The agency extent MUST be the union (DATA-029) of the
extents of all routes of the same `configRev`.
*Source: `Agency.java` constructor.*

**[DATA-036]** (Core) `getAgencies(configRev)` MUST return all agency rows of
that revision in database order (no `ORDER BY`). The **agency time zone** used
by the whole system is the `agencyTimezone` of the *first* row returned for
the live `configRev`; if there are no rows the time zone is "unknown" (null).
The live `configRev` is obtained with the agency-ID reader of DATA-011. When
that reader returns "no value" because the database raised an error, the Java
code fails with a null dereference instead of returning "unknown"; a port
MUST report the database error instead.
*Source: `Agency.java` `getAgencies()`, `getTimeZoneFromDb()`.*

> **Quirk** — With more than one agency in a feed, "first" depends on the
> database's unspecified row order. GTFS requires all agencies in a feed to
> share one time zone, so this normally does not matter.

**[DATA-037]** (Core) Each agency object lazily creates and caches (a) a
time-zone object for `agencyTimezone`, and (b) a time helper bound to that
zone, used to convert epoch times to seconds-into-day (see `03-utilities.md`,
"Time"). An unrecognised zone name falls back to GMT, as
`java.util.TimeZone.getTimeZone` does.
*Source: `Agency.java` `getTimeZone()`, `getTime()`.*

**[DATA-038]** (Core) `deleteFromRev(configRev)` MUST delete all `Agencies`
rows with that `configRev` and return the number deleted. The same contract
applies to `Calendars`, `CalendarDates`, `Routes`, `Stops`, `Frequencies`,
`Transfers`, `FareAttributes` and `FareRules` (each via its own
`deleteFromRev`).
*Source: `deleteFromRev()` on `Agency`, `Calendar`, `CalendarDate`, `Route`, `Stop`, `Frequency`, `Transfer`, `FareAttribute`, `FareRule`.*

> **Quirk** — `Stop.deleteFromRev` exists, but `StopPath` has no
> `deleteFromRev` of its own: stop paths are deleted by
> `TripPattern.deleteFromRev` (DATA-073). `StopPath_locations` and
> `Trip_scheduledTimesList` rows are **not** deleted by any `deleteFromRev`
> (they were added after the delete helpers were written), so the native
> `DELETE FROM Trips` / `DELETE FROM StopPaths` fails on the foreign key if
> element rows exist (observed on HSQLDB and PostgreSQL; the MySQL DDL declares
> the same keys). For the effect on imports see `04-gtfs-import.md`,
> GTFS-293. A reimplementation MUST delete the element rows first.

### 3.5 Calendar and CalendarDate

Table `Calendars` — configuration; **every column is part of the primary key**.

| Column | Type | Null | Notes |
|---|---|---|---|
| `configRev` | `int` | no | |
| `serviceId` | `string(60)` | no | |
| `monday` … `sunday` | `bool` ×7 | no | true if the service runs on that weekday |
| `startDate` | `date` | no | first day of service |
| `endDate` | `date` | no | last day of service (inclusive), as given in GTFS |

Table `CalendarDates` — configuration; primary key `(configRev, serviceId, date)`.

| Column | Type | Null | Notes |
|---|---|---|---|
| `configRev` | `int` | no | PK |
| `serviceId` | `string(60)` | no | PK |
| `date` | `date` | no | PK; midnight at the start of the day |
| `exceptionType` | `string(2)` | yes | GTFS `exception_type`: `"1"` add service, `"2"` remove service |

**[DATA-040]** (Core) A weekday flag is true if and only if the GTFS value,
after trimming surrounding white space, is exactly `"1"`. A missing value,
empty string, `"0"`, `"true"`, `"yes"`, `"2"` are all false.
*Source: `Calendar.java` `isSetToTrue()`.*

**[DATA-041]** (Core) `startDate` and `endDate` are parsed with the date
format supplied by the import (GTFS `yyyyMMdd`, interpreted in the agency
time zone; GTFS-106). If a date cannot be parsed, an error is logged and
**the current time is used instead**; the row is still created. The same rule
applies to `CalendarDates.date`.
*Source: `Calendar.java` constructor; `CalendarDate.java` constructor.*

> **Quirk** — Substituting "now" for an unparseable date silently produces a
> wrong calendar. Additionally the error message for a bad `end_date` prints
> the `start_date` value. A reimplementation SHOULD reject the row instead; if
> it keeps the fallback it must also keep that the row is created.

**[DATA-042]** (Core) `Calendar.getEndDate()` MUST return the stored `endDate`
**plus 86 400 000 ms**, i.e. the instant the last service day ends. The stored
column and the `MM-dd-yyyy` string form (`getEndDateStr()`) use the unshifted
date. `getStartDate()` returns the stored date unshifted. The service-ID lookup
tests `startDate <= t <= getEndDate()`, with both ends included (see
MATCH-285 and MATCH-286 in `06-matching.md`, which describe the effect on the
day after the end date).
*Source: `Calendar.java` `getEndDate()`, `getEndDateStr()`, `getStartDateStr()`.*

> **Quirk** — Adding a fixed 24 h is wrong by one hour when the last service
> day is a daylight-saving transition day. Copy or fix; the effect is limited
> to the last hour of the final day of a calendar.

**[DATA-043]** (Core) `getCalendars(configRev)` MUST return the rows of that
revision ordered by `serviceId` ascending. The map form keyed by `serviceId`
keeps the **last** row for a duplicated service ID.
*Source: `Calendar.java` `getCalendars(Session,int)`, `getCalendars(String,int)`.*

**[DATA-044]** (Core) `CalendarDate.addService()` MUST be true if and only if
`exceptionType` equals `"1"`; any other value, including null, means "remove
service". `getTime()` is the epoch milliseconds of the stored date (local
midnight). `getCalendarDates(configRev)` returns all rows of the revision,
unordered.
*Source: `CalendarDate.java` `addService()`, `getTime()`, `getCalendarDates()`.*

**[DATA-045]** (Core) Equality of `Calendar` and of `CalendarDate` compares
every persisted field.
*Source: `Calendar.java`, `CalendarDate.java` `equals()`.*

### 3.6 Route

Table `Routes` — configuration; primary key `(configRev, id)`.

| Column | Type | Null | Notes |
|---|---|---|---|
| `configRev` | `int` | no | PK |
| `id` | `string(60)` | no | PK; GTFS `route_id` |
| `color` | `string(10)` | yes | GTFS `route_color` |
| `textColor` | `string(10)` | yes | GTFS `route_text_color` |
| `routeOrder` | `int` | yes | route order. The importer always stores a value (GTFS-097), so null occurs only in rows it did not write |
| `hidden` | `bool` | no | GTFS extension; hide from public UI |
| `type` | `string(2)` | yes | GTFS `route_type` as text |
| `description` | `string(1024)` | yes | GTFS `route_desc` |
| `shortName` | `string(255)` | yes | see DATA-050 |
| `longName` | `string(255)` | yes | title-formatted `route_long_name` |
| `name` | `string(255)` | yes | display name, see DATA-050 |
| `minLat`,`maxLat`,`minLon`,`maxLon` | `double` | no | embedded `Extent`: union of the extents of the route's trip patterns |
| `maxDistance` | `double` | yes | GTFS extension: per-route override of the maximum distance an AVL report may be from a segment and still match |

**[DATA-050]** (Core) Route names are derived at import as follows, where
"title-format" is the title formatter of `04-gtfs-import.md`:

1. `longName` = title-format(`route_long_name`).
2. `shortName` = `route_short_name` if it is non-null and non-empty, otherwise
   the raw (unformatted) `route_long_name`.
3. If `route_long_name` is non-null and non-empty: `name` = `prefix + longName`
   where `prefix` = `route_short_name + " - "` if `route_short_name` is
   non-null, at most 9 characters long, and not already contained in
   `longName`; otherwise `prefix` is empty.
4. Otherwise `name` = title-format(`shortName`).

*Source: `Route.java` constructor.*

> **Quirk** — In step 3 an *empty* (non-null) `route_short_name` satisfies
> "length ≤ 9", and every string contains the empty string, so the prefix is
> correctly empty. In step 2 the fallback uses the *raw* long name, not the
> formatted one.

**[DATA-051]** (Core) `getShortName()` returns `shortName`, or `name` if
`shortName` is null; `getLongName()` returns `longName`, or `name` if null.
`getMaxAllowableDistanceFromSegment()` returns `maxDistance`, or `NaN` when it
is null (callers then fall back to the global setting; see `06-matching.md`).
*Source: `Route.java` getters.*

**[DATA-052]** (Core) `getRoutes(configRev)` MUST:

1. Read the routes of the revision ordered by `routeOrder` ascending, then
   `shortName` ascending (database collation and null placement).
2. Walk the result in that order with a counter starting at 1000. For every
   route whose `routeOrder` is null, set its in-memory `routeOrder` to the
   counter and increment the counter. Routes with a non-null `routeOrder` keep
   it.
3. Return the list in the order read.

The assigned route orders are not written back to the database.
*Source: `Route.java` `getRoutes()`, `atBeginning()`, `atEnd()`.*

Step 2 changes nothing for rows written by the importer, which stores an
order for every route (GTFS-097). For that reason the Quirk under GTFS-325 in
`04-gtfs-import.md` tells a reimplementation to leave the renumbering out; one
that does so reads null orders as they are, and the in-memory orders of
AT-DATA-020 do not apply to it.

> **Quirk** — The code intends three bands: `routeOrder < 1000` "at the
> beginning", `routeOrder >= 1 000 000` "at the end", everything else
> renumbered from 1000. But `atEnd()` tests the *constant*
> (`END_OF_LIST_ROUTE_ORDER >= 1000000`) instead of the route's value, so it is
> true for every non-null `routeOrder`. Consequently (a) a configured
> `routeOrder` between 1000 and 999 999 is kept rather than renumbered, and
> (b) null placement in step 1 is dialect-dependent: PostgreSQL and Oracle sort
> nulls last, MySQL and HSQLDB sort nulls first, so on MySQL the unconfigured
> routes are numbered before the configured ones appear in the list. A
> reimplementation SHOULD sort nulls last explicitly; whether to fix `atEnd()`
> is the owner's call (it changes ordering only for agencies using
> `route_order` values ≥ 1000).

**[DATA-053]** (Core) The route comparator used to sort routes in memory MUST
behave as the following function `compare(r1, r2)` (negative: `r1` first),
with `atBeginning(r)` = `routeOrder != null and routeOrder < 1000` and
`atEnd(r)` = `routeOrder != null` (see the Quirk above):

1. If `atBeginning(r1)`: return 1 if `atBeginning(r2)` and
   `r1.routeOrder > r2.routeOrder`, else −1.
2. If `atEnd(r1)`: return −1 if `atEnd(r2)` and
   `r1.routeOrder < r2.routeOrder`, else 1.
3. If `atBeginning(r2)`: return 1. If `atEnd(r2)`: return −1.
4. Otherwise compare `paddedName(r1.name)` with `paddedName(r2.name)` as plain
   strings, where `paddedName` left-pads the first run of digits in the name to
   8 digits with zeros (see `03-utilities.md`, "StringUtils").

*Source: `Route.java` `routeComparator`.*

> **Quirk** — The comparator never returns 0 for two distinct routes in steps
> 1–2 (equal route orders give −1 in both directions in step 1 and 1 in both
> directions in step 2), so it is not a consistent total order when route
> orders tie. Sorting remains deterministic for a given input order only with
> a stable sort. The Quirk under GTFS-098 in `04-gtfs-import.md` requires a
> reimplementation to break such ties by padded name instead (step 4); that
> replaces the last row of AT-DATA-021.

**[DATA-054]** (Core) The following derived views of a route are computed
from the trip patterns of the route held in the in-memory configuration
(`DbConfig`) and require the Core process. Two are computed on first use and
cached on the route object; the others are recomputed from `DbConfig` on every
call and return a fresh list each time.

| View | Result | Cached |
|---|---|---|
| `getStops()` | the distinct stops (by stop ID) over all stop paths of all trip patterns of the route; unordered | yes |
| `getPathSegments()` | the segment vectors of the distinct stop paths (by stop-path ID) of the route; unordered | yes |
| `getDirectionIds()` | distinct `directionId` values of the route's trip patterns in first-seen order; may contain null; empty when the route has no trip patterns | no |
| `getTripPatterns(directionId)` | trip patterns whose `directionId` equals the argument (null equals null), in `DbConfig` order | no |
| `getTripPattern(id)` | the trip pattern with that ID or "none" | no |
| `getLongestTripPatternForDirection(directionId)` | among the trip patterns of that direction, the one with the most stop paths; on a tie the first encountered wins; "none" when the direction has no pattern | no |
| `getLongestTripPatternForEachDirection()` | the previous result for each direction ID, in `getDirectionIds()` order | no |

The merged stop order of DATA-055 is also computed once and cached.
*Source: `Route.java` `getStops()`, `getPathSegments()`, `getDirectionIds()`, `getTripPatterns()`, `getTripPattern()`, `getLongestTripPatternForDirection()`, `getLongestTripPatternForEachDirection()`.*

> **Quirk** — Only `getDirectionIds()` guards against a route for which
> `DbConfig` holds no trip-pattern list (a route none of whose trips were
> stored). The other views dereference the missing list and fail with a null
> error. A port SHOULD treat such a route as having no trip patterns
> everywhere.

**[DATA-055]** (Core) `getOrderedStopsByDirection()` returns, per direction
ID, one merged list of stop IDs built from the stop order of every trip
pattern of that direction. The merge is performed by the ordered-collection
utility (see `03-utilities.md`, "OrderedCollection") given the stop-ID lists of
the direction's trip patterns in `getTripPatterns(directionId)` order.

`getStopOrder(directionId, stopId, stopIndex)` returns the position of a stop
in that merged list. Because a stop can occur more than once, it returns the
smallest position of `stopId` that is **greater than or equal to `stopIndex`**
(the stop's index within its own trip). It returns −1 and logs an error if the
direction is unknown, the stop is not in the list, or no position `>= stopIndex`
exists. The result is stored in `ArrivalsDepartures.stopOrder` (DATA-152).
*Source: `Route.java` `getOrderedStopsByDirection()`, `createStopOrderByDirectionMapIfNeedTo()`, `getStopOrder()`.*

> **Quirk** — The merged list does not always keep the order of every pattern.
> When two patterns visit the same stops in opposite orders, the result depends
> on the steps of UTIL-141. A stop can be repeated: `[a, b]` and `[b, a]` give
> `[a, b, a]`. Or the order of the shorter pattern can be lost:
> `[a, b, c, d]` and `[x, c, b]` give `[x, a, b, c, d]`, with `b` before `c`.
> A reimplementation MUST use the same merge, because `stopOrder` is stored.

**[DATA-056]** (Core) Route equality compares `configRev`, `id`, `color`,
`textColor`, `hidden`, `type`, `description`, `shortName`, `longName`, `name`,
`extent`, `routeOrder`, and the import-time list of trip patterns. `maxDistance`
is not compared.
*Source: `Route.java` `equals()`.*

> **Quirk** — `routeOrder` is compared with `!=` on boxed `Integer` objects
> (reference comparison), so two routes with equal route orders above 127 can
> compare unequal. A port should compare values.

### 3.7 Stop

Table `Stops` — configuration; primary key `(configRev, id)`.

| Column | Type | Null | Notes |
|---|---|---|---|
| `configRev` | `int` | no | PK |
| `id` | `string(60)` | no | PK; GTFS `stop_id` |
| `code` | `int` | yes | GTFS `stop_code`, see DATA-060 |
| `name` | `string` | yes | title-formatted `stop_name` |
| `lat`,`lon` | `double` | no | embedded `Location` |
| `timepointStop` | `bool` | no | GTFS extension; default false |
| `layoverStop` | `bool` | yes | GTFS extension; null = not specified |
| `waitStop` | `bool` | yes | GTFS extension; null = not specified |
| `hidden` | `bool` | no | GTFS extension; default false |

**[DATA-060]** (Core) The stop code MUST be determined as:

1. the GTFS `stop_code` if present; otherwise
2. if `stop_id` parses as a base-10 32-bit integer, that integer plus the
   configured stop-code base value when one is supplied (the base value is an
   import parameter; see `04-gtfs-import.md`); otherwise
3. null.

*Source: `Stop.java` constructor. Tests: `StopTest`.*

**[DATA-061]** (Core) `layoverStop` and `waitStop` on a stop are tri-state:
null means "not specified for this stop", and the import then decides per
trip (see `04-gtfs-import.md`); the resolved boolean is stored on each
`StopPath` (DATA-065). `timepointStop` and `hidden` default to false when
absent.
*Source: `Stop.java` constructor, `isLayoverStop()`, `isWaitStop()`.*

**[DATA-062]** (Core) `getStops(configRev)` returns all stops of the revision,
unordered. Stop equality compares every persisted field.
*Source: `Stop.java` `getStops()`, `equals()`.*

### 3.8 StopPath

Table `StopPaths` — configuration; primary key
`(configRev, tripPatternId, stopPathId)`.

| Column | Type | Null | Notes |
|---|---|---|---|
| `configRev` | `int` | no | PK |
| `stopPathId` | `string(120)` | no | PK; see DATA-064 |
| `tripPatternId` | `string(120)` | no | PK; set after construction, when the owning trip pattern's ID is known |
| `stopId` | `string(60)` | yes | the stop at the end of the path |
| `gtfsStopSeq` | `int` | no | GTFS `stop_sequence` of that stop in the trip the pattern was built from |
| `lastStopInTrip` | `bool` | no | true for the final stop path of the pattern |
| `routeId` | `string(60)` | yes | |
| `layoverStop` | `bool` | no | see Concepts |
| `waitStop` | `bool` | no | see Concepts |
| `scheduleAdherenceStop` | `bool` | no | schedule adherence is reported for this stop |
| `breakTime` | `int` | yes | seconds of driver break at a layover; null = use default |
| `pathLength` | `double` | no | metres; sum of segment lengths |
| `maxDistance` | `double` | yes | per-stop-path override of the maximum AVL-to-segment match distance |
| `maxSpeed` | `double` | yes | per-stop-path maximum speed override, m/s |

Table `StopPath_locations` — element table; primary key
`(StopPath_tripPatternId, StopPath_stopPathId, StopPath_configRev, locations_ORDER)`;
foreign key to `StopPaths`.

| Column | Type | Null | Notes |
|---|---|---|---|
| `StopPath_tripPatternId` | `string(120)` | no | |
| `StopPath_stopPathId` | `string(120)` | no | |
| `StopPath_configRev` | `int` | no | |
| `locations_ORDER` | `int` | no | zero-based position |
| `lat`, `lon` | `double` | yes | the location |

A `shapeDistanceTraveled` value (GTFS `shape_dist_traveled` of the stop) is
carried on the object during import but is **not persisted**.

**[DATA-064]** (Core) The stop-path ID MUST be `"to_" + stopId` when there is
no previous stop (first stop of a trip), otherwise
`previousStopId + "_to_" + stopId`. When the trip already has a stop path with
that ID, the import appends `_loop` until the ID is unique in the trip (GTFS-170).
*Source: `StopPath.java` `determinePathId()`; `gtfs/GtfsData.java` `getScheduleTimesForTrip()`.*

**[DATA-065]** (Core) Setting the locations of a stop path MUST also set
`pathLength` to the sum of `distance` (DATA-021) between consecutive locations
(0 for a single location). The number of segments is `locations − 1`. The
"stop location" / "end of path location" is the last location of the list
(which GTFS-224 sets: the point of the shape matched to the stop, or the
stop's own coordinates when the stop is too far from the shape or there is
no shape). `length()` recomputes the same sum on demand and returns `NaN`
(after logging an error) when the locations were never set.
*Source: `StopPath.java` `setLocations()`, `getNumberSegments()`, `getStopLocation()`, `getEndOfPathLocation()`, `length()`.*

**[DATA-066]** (Core) When a stop path is loaded from the database, its
**segment vectors** MUST be built: one `VectorWithHeading` (DATA-027) per
consecutive pair of locations, in order. A null location (a missing element
row) is replaced by `(0.0, 0.0)`. `getSegmentVector(i)` returns "none" for an
index outside `[0, segments)`. Segment vectors are not built for a stop path
that was constructed in memory and never loaded.
*Source: `StopPath.java` `onLoad()`, `nullSafeLocation()`, `getSegmentVector()`. (`onLoad` is the mapper's load callback `org.hibernate.classic.Lifecycle`; Hibernate 6.5.3 still invokes it, from `DefaultPostLoadEventListener.invokeLoadLifecycle()`.)*

**[DATA-067]** (Core) `getBreakTimeSec()` MUST return 0 when `layoverStop` is
false; otherwise `breakTime` if non-null; otherwise the configuration value
`transitclock.core.defaultBreakTimeSec`.
*Source: `StopPath.java` `getBreakTimeSec()`. Tests: `StopPathExtendedTest`.*

**[DATA-068]** (Core) `getBeforeStopDistance()` and `getAfterStopDistance()`
return the global settings `transitclock.core.beforeStopDistance` and
`transitclock.core.afterStopDistance`; there is no per-stop override.
`getMaxDistance()` and `getMaxSpeed()` return the nullable overrides; a null
means "use the route-level or global value" (see `06-matching.md`).
*Source: `StopPath.java` `getBeforeStopDistance()`, `getAfterStopDistance()`, `getMaxDistance()`, `getMaxSpeed()`.*

**[DATA-069]** (Core) Two equality relations are defined on stop paths:

- **Basic equality** — equal `configRev`, `stopPathId`, `routeId`, `stopId`
  and `gtfsStopSeq`. Its hash combines `configRev`, `stopPathId`, `routeId`,
  `stopId` (not `gtfsStopSeq`). This is the relation used to decide whether two
  trips share a trip pattern (DATA-071), because it ignores fields that are not
  final while patterns are being built.
- **Full equality** — additionally `layoverStop`, `waitStop`,
  `scheduleAdherenceStop`, `lastStopInTrip`, `breakTime`, `tripPatternId`,
  `pathLength` (bit-wise), the locations list and the segment-vector list.
  `maxDistance` and `maxSpeed` are not compared. In Java the segment vectors
  define no equality of their own and are compared by identity, so two
  separately loaded stop paths with at least one segment are never fully
  equal; nothing in this
  specification depends on that.

*Source: `StopPath.java` `basicEquals()`, `basicHashCode()`, `equals()`, `hashCode()`.*

**[DATA-070]** (Core) `getPaths(configRev)` returns all stop paths of the
revision, unordered, each with its locations in order and its segment vectors
built.
*Source: `StopPath.java` `getPaths()`.*

### 3.9 TripPattern and TripPatternKey

Table `TripPatterns` — configuration; primary key `(configRev, id)`.

| Column | Type | Null | Notes |
|---|---|---|---|
| `configRev` | `int` | no | PK |
| `id` | `string(120)` | no | PK; generated, DATA-072 |
| `shapeId` | `string(60)` | yes | GTFS `shape_id` the pattern was built from |
| `headsign` | `string(255)` | yes | DATA-074 |
| `directionId` | `string(60)` | yes | GTFS `direction_id` of the first trip |
| `routeId` | `string(60)` | yes | |
| `routeShortName` | `string(80)` | yes | `route_short_name`, or `route_long_name` when that is null, or null when the route is unknown |
| `minLat`,`maxLat`,`minLon`,`maxLon` | `double` | no | embedded `Extent` of the **stop locations** of the pattern (not of the shape points) |

Table `TripPattern_to_Path_joinTable` — ordered link to stop paths; primary
key `(trippattern_id, TripPatterns_configRev, listIndex)`; unique on
`(stopPaths_tripPatternId, stopPaths_stopPathId, stopPaths_configRev)` (a stop
path belongs to exactly one trip pattern); foreign keys to `TripPatterns` and
`StopPaths`.

| Column | Type | Null |
|---|---|---|
| `trippattern_id` (singular, unlike the next column) | `string(120)` | no |
| `TripPatterns_configRev` | `int` | no |
| `stopPaths_tripPatternId` | `string(120)` | no |
| `stopPaths_stopPathId` | `string(120)` | no |
| `stopPaths_configRev` | `int` | no |
| `listIndex` | `int` | no |

> **Quirk** — The checked-in DDL files (DATA-263) name the first column
> `TripPatterns_id`. The current Java system cannot import into a database
> created from them: schema mode `update` adds `trippattern_id`, but the old
> `NOT NULL` column stays and every insert into this table fails (observed on
> PostgreSQL). In such a database the old column has to be renamed or dropped.

**[DATA-071]** (Core) A `TripPatternKey` identifies a trip pattern while GTFS
is being processed: the pair `(shapeId, ordered list of stop paths)`. Two keys
are equal if and only if their `shapeId`s are equal (both null counts as
equal), the lists have the same length, and corresponding stop paths are
*basic-equal* (DATA-069). The hash MUST be consistent with that relation
(`31 + hash(shapeId)` plus the list hash built from basic hashes). Constructing
a key with a null stop-path list is an error (runtime exception whose message
mentions `stopPaths`).
*Source: `TripPatternKey.java`. Tests: `TripPatternKeyTest`.*

**[DATA-072]** (Core) The trip-pattern ID MUST be generated as follows.

1. Start with `"shape_" + shapeId + "_"` if `shapeId` is non-null, otherwise
   the empty string.
2. If the pattern has fewer than two stop paths, log and return what has been
   built so far (possibly the empty string).
3. Append `firstStopId + "_to_" + lastStopId + "_"`.
4. Concatenate the stop IDs of all stop paths with no separator, compute the
   Java `String.hashCode()` of the result (32-bit signed:
   `h = 31·h + charCode` over UTF-16 code units, wrapping), and append it as
   lower-case hexadecimal of the unsigned 32-bit value with no leading zeros
   (Java `%x`).
5. If `length + 12 > 120`, keep only the **last** `120 − 12 = 108` characters
   (the front is cut off; 12 is the room reserved for `"_variation"` plus two
   digits).
6. While the ID is already used by another trip pattern of this import, replace
   it with `original + "_variation" + n` for `n = 1, 2, …`, and log the
   collision.

Example: shape `932012` with the two stops `stop1`, `stop2` gives
`shape_932012_stop1_to_stop2_7584ed61` (Java `"stop1stop2".hashCode()` is
1971645793 = 0x7584ed61).
*Source: `TripPattern.java` `generateTripPatternId()`.*

> **Quirk** — In step 2 the log message has two `{}` placeholders and no
> arguments. A pattern with fewer than two stop paths gets an ID such as
> `shape_123_` or the empty string, and that ID is returned **before** the
> length check of step 5 and the uniqueness check of step 6. Two such
> patterns on the same shape (or both without a shape) therefore receive the
> same ID and never gain `_variationN`; if trips of both are written, the
> import fails on the duplicate key of `TripPatterns`. A port SHOULD apply
> step 6 to these IDs too.

**[DATA-073]** (Core) `TripPattern.deleteFromRev(configRev)` MUST delete, in
this order (the order matters for foreign keys), and return the total number
of rows deleted:

1. `TripPattern_to_Path_joinTable` where `TripPatterns_configRev = configRev`;
2. `StopPaths` where `configRev = configRev`;
3. `TripPatterns` where `configRev = configRev`.

*Source: `TripPattern.java` `deleteFromRev()`.*

**[DATA-074]** (Core) On construction from the first trip that uses it, a
trip pattern:

- assigns its generated ID to every one of its stop paths (`tripPatternId`);
- takes `headsign` from the trip's headsign, or, if that is null, the *name of
  the last stop*; then truncates it to the first 255 characters. `setHeadsign`
  applies the same truncation;
- takes `directionId` and `routeId` from the trip;
- computes the extent from the locations of its stops;
- builds a map from stop ID to stop path. When a stop occurs twice in a
  pattern, the map holds the **last** stop path for that stop ID.

The stop-ID map is rebuilt when a trip pattern is loaded from the database.
*Source: `TripPattern.java` constructor, `setHeadsign()`, `onLoad()`.*

**[DATA-075]** (Core) Behaviour of a loaded trip pattern:

| Operation | Result |
|---|---|
| `getStopPath(i)` | the i-th stop path; "none" if `i` is out of range |
| `getStopPath(stopId)` | map lookup (last occurrence, DATA-074); "none" if absent |
| `getStopIds()` | stop IDs in stop-path order |
| `getLastStopIdForTrip()` | stop ID of the last stop path |
| `getNumberStopPaths()` | number of stop paths |
| `getLength()` | sum of `pathLength` of stop paths **1..n−1** — the first stop path (index 0, leading to the first stop) is excluded |
| `servesStop(stopId)` | true if any stop path has that stop ID |
| `isStopAtOrAfterStop(a, b)` | true if `a == b` (even when neither is in the pattern); otherwise true if scanning in order, `b` is found at or after the first occurrence of `a` |
| `getTrips()` | only populated during GTFS import; empty for a pattern loaded from the database |

*Source: `TripPattern.java` same-named methods.*

**[DATA-076]** (Core) `getTripPatterns(configRev)` returns all trip patterns
of the revision, unordered, each with its stop paths eagerly loaded in
`listIndex` order.
*Source: `TripPattern.java` `getTripPatterns()`.*

> **Quirk** — `TripPattern.equals()` begins with `super.equals(obj)`, and the
> class has no superclass other than `Object`, so two distinct trip-pattern
> objects are **never equal** regardless of content (and `hashCode` starts from
> the identity hash). Trip patterns are therefore compared by identity or by
> ID everywhere. A port should compare by `(configRev, id)`.

### 3.10 Trip and ScheduleTime

Table `Trips` — configuration; primary key `(configRev, tripId, startTime)`.

| Column | Type | Null | Notes |
|---|---|---|---|
| `configRev` | `int` | no | PK |
| `tripId` | `string(60)` | no | PK; GTFS `trip_id` |
| `startTime` | `int` | no | PK; seconds into day of the first departure. Part of the key because `frequencies.txt` can create several trips with one `trip_id` |
| `endTime` | `int` | yes | seconds into day of the last arrival |
| `tripShortName` | `string(60)` | yes | GTFS `trip_short_name`, or the value the importer derives when the column is empty (GTFS-121) |
| `directionId` | `string(60)` | yes | |
| `routeId` | `string(60)` | yes | the "proper" route ID (parent route when route merging is configured), else GTFS `route_id` |
| `routeShortName` | `string(60)` | yes | |
| `serviceId` | `string(60)` | yes | |
| `headsign` | `string(255)` | yes | DATA-081 |
| `blockId` | `string(60)` | yes | DATA-082 |
| `shapeId` | `string(60)` | yes | |
| `noSchedule` | `bool` | no | true for frequency-based trips without exact times |
| `exactTimesHeadway` | `bool` | no | true for trips generated from `frequencies.txt` with `exact_times = 1` |
| `tripPattern_id`, `tripPattern_configRev` | `string(120)`, `int` | yes | foreign key to `TripPatterns` |
| `travelTimes_id` | `int` | yes | foreign key to `TravelTimesForTrips.id`; many trips may share one travel-times row |

Table `Trip_scheduledTimesList` — element table; primary key
`(Trip_tripId, Trip_startTime, Trip_configRev, scheduledTimesList_ORDER)`;
foreign key to `Trips`.

| Column | Type | Null | Notes |
|---|---|---|---|
| `Trip_tripId` | `string(60)` | no | |
| `Trip_startTime` | `int` | no | |
| `Trip_configRev` | `int` | no | |
| `scheduledTimesList_ORDER` | `int` | no | zero-based; equals the stop-path index |
| `arrivalTime` | `int` | yes | seconds into day |
| `departureTime` | `int` | yes | seconds into day |

**[DATA-080]** (Core) A `ScheduleTime` is a pair of nullable integers
`(arrivalTime, departureTime)` in seconds into the service day. When the
arrival and departure at a stop are equal, the import keeps only the departure, or
only the arrival at the last stop of the trip; when they differ it keeps both
(GTFS-157). `getTime()`
returns the departure time if non-null, otherwise the arrival time, otherwise
null. A trip has exactly one `ScheduleTime` per stop path, at the same index;
a stop without times has one with both values null. (In Java such an entry is
read back from the database as a null reference, which makes several users of it
fail: Quirk on untimed stops under MATCH-260 in `06-matching.md`.)
The text form is `ScheduleTime [a=HH:MM:SS, d=HH:MM:SS]` with either part
omitted when null.
*Source: `ScheduleTime.java`. Tests: `ScheduleTimeTest`.*

**[DATA-081]** (Core) The trip headsign is derived from the unprocessed
headsign supplied by the import (`trip_headsign`, or the first stop's
`stop_headsign`):

1. If it is null the result is null.
2. If it starts with the trip's route ID, remove that prefix and trim white
   space; if the remainder starts with `:` or `-`, remove that one character
   and trim again.
3. Apply the title formatter.
4. Truncate to the first 255 characters. `setHeadsign` applies the same
   truncation.

*Source: `Trip.java` `processedHeadsign()`, constructor, `setHeadsign()`.*

> **Quirk** — The constructor calls `.length()` on the result of step 1–3
> without a null check, so a trip with no headsign at all throws a
> `NullPointerException` in `new Trip(...)`. The import must therefore always
> supply a non-null headsign (see `04-gtfs-import.md`); a port should make the
> truncation null-safe.

**[DATA-082]** (Core) The trip's `blockId` MUST be the GTFS `block_id`; if
that is null, the `trip_short_name`; if that is also null, the `trip_id`.
*Source: `Trip.java` constructor. Tests: `TripTest`.*

**[DATA-083]** (Core) `addScheduleTimes(list)` appends each schedule time to
the trip in order and maintains start and end time:

- `startTime` becomes the entry's `departureTime` when `startTime` is null, or
  when the entry's `departureTime` is non-null and smaller than `startTime`;
- `endTime` becomes the entry's `arrivalTime` when `endTime` is null, or when
  the entry's `arrivalTime` is non-null and greater than `endTime`.

*Source: `Trip.java` `addScheduleTimes()`. Tests: `TripTest`.*

> **Quirk** — "when null" assigns unconditionally, so `startTime` stays null
> until the first entry with a departure time, and `endTime` is reassigned
> (possibly to null again) by every entry until one has an arrival time. With
> the schedule times of GTFS-157 the outcome is: `startTime` = earliest
> departure, `endTime` = latest arrival (GTFS-158).

**[DATA-084]** (Core) Trips generated from `frequencies.txt` are copies of
the trip defined in `stop_times.txt`:

- **Exact-times copy** `(base, offset)` — used when `exact_times = 1`. Copies
  all descriptive fields, the trip pattern and travel times; sets
  `startTime = base.startTime + offset`, `endTime = base.endTime + offset`;
  adds `offset` to every non-null arrival and departure time; sets
  `blockId = base.blockId + "_" + HH:MM:SS(startTime)` (zero-padded,
  hours may exceed 23) so that each copy has its own block; sets
  `noSchedule = false`, `exactTimesHeadway = true`.
- **No-schedule copy** `(base, start, end)` — used when `exact_times` is 0 or
  absent. Copies all descriptive fields, the trip pattern, travel times, the
  `blockId` and the schedule times unchanged; sets `startTime = start`,
  `endTime = end` (the frequency window); sets `noSchedule = true`,
  `exactTimesHeadway = false`.

A trip built directly from `trips.txt` has both flags false.
*Source: `Trip.java` constructors `Trip(Trip,int)` and `Trip(Trip,int,int)`. Tests: `TripTest`.*

**[DATA-085]** (Core) Trip accessors:

| Operation | Result |
|---|---|
| `getScheduleTime(i)` | the `ScheduleTime` at stop-path index `i` (index error if out of range) |
| `getStopPath(i)` / `getStopPath(stopId)` | delegates to the trip pattern (DATA-075) |
| `getNumberStopPaths()`, `getLength()`, `getLastStopId()` | delegate to the trip pattern |
| `getTravelTimesForStopPath(i)` | i-th element of the trip's travel times (DATA-123) |
| `getRouteShortName()` | `routeShortName`, or the route's display `name` when it is null (requires the in-memory configuration) |
| `getRoute()` / `getRouteName()` | the route with `routeId` from the in-memory configuration; "none" outside the Core process |
| `getBlock()` | the block `(serviceId, blockId)` from the in-memory configuration; "none" outside the Core process |
| `getIndexInBlock()` | position of this trip object in its block's trip list (identity comparison), −1 when the block is unavailable |

*Source: `Trip.java` getters.*

**[DATA-086]** (Core) Query helpers:

- `getTrips(configRev)` — all trips of the revision as a map keyed by trip ID.
  When several trips share an ID (frequency-generated), the map keeps an
  arbitrary one (whichever the database returns last).
- `getTrip(configRev, tripId)` — the single trip with that ID, with schedule
  times and travel times loaded. If more than one row matches (same `tripId`,
  different `startTime`) this is an error (non-unique result).
- `getTripByShortName(configRev, tripShortName)` — all trips with that short
  name, with schedule times and travel times loaded. Several may exist (one
  per service ID).
- `deleteFromRev(configRev)` — deletes `Trips` rows of the revision.
- `countTravelTimesForTrips(travelTimesRev)` — number of `TravelTimesForTrips`
  rows with that revision, or null if the count could not be obtained (the
  error is logged).

*Source: `Trip.java` `getTrips()`, `getTrip()`, `getTripByShortName()`, `deleteFromRev()`, `countTravelTimesForTrips()`.*

> **Quirk** — `getTripByShortName` joins the schedule-times collection without
> de-duplication; depending on the persistence layer the same trip can appear
> once per schedule time. Callers treat the list as a set of candidates. A
> port should return distinct trips.

**[DATA-087]** (Core) Trip equality compares all persisted scalar fields, the
schedule-time list, the trip pattern (identity, see the Quirk under DATA-076),
the travel times, and the route object cached on the trip by `getRoute()`
(not persisted; null until `getRoute()` has been called, so a trip whose route
has been looked up is not equal to an otherwise identical trip whose route has
not). Code that needs "the same trip" within a block uses object identity
(DATA-097, `getTripIndex`).
*Source: `Trip.java` `equals()`.*

> **Porting note** — `ScheduleTime` defines no `equals`, so list comparison in
> `Trip.equals` is also by identity. Do not reproduce; compare by
> `(configRev, tripId, startTime)`.

### 3.11 Block

Table `Blocks` — configuration; primary key `(configRev, blockId, serviceId)`.

| Column | Type | Null | Notes |
|---|---|---|---|
| `configRev` | `int` | no | PK |
| `blockId` | `string(60)` | no | PK |
| `serviceId` | `string(60)` | no | PK |
| `startTime` | `int` | no | seconds into day; may be negative (starts before midnight) or above 86 400 |
| `endTime` | `int` | no | seconds into day; same range |
| `routeIds` | `blob` (declared length 500) | yes | **Java-serialized `HashSet<String>`** (DATA-007): the distinct `routeId`s of the block's trips |

Table `Block_to_Trip_joinTable` — ordered many-to-many link (the same trip row
can belong to several blocks); primary key
`(Blocks_serviceId, Blocks_configRev, Blocks_blockId, listIndex)`; foreign keys
to `Blocks` and `Trips`.

| Column | Type | Null |
|---|---|---|
| `Blocks_serviceId` | `string(60)` | no |
| `Blocks_configRev` | `int` | no |
| `Blocks_blockId` | `string(60)` | no |
| `trips_tripId` | `string(60)` | no |
| `trips_startTime` | `int` | no |
| `trips_configRev` | `int` | no |
| `listIndex` | `int` | no |

**[DATA-090]** (Core) A block's `routeIds` MUST be the set of distinct route
IDs of its trips, computed at import and stored with the block so that blocks
can be looked up by route without loading their trips.
*Source: `Block.java` constructor, `getRouteIds()`. Tests: `BlockTest`.*

**[DATA-091]** (Core) `getBlocks(configRev)` returns all blocks of the
revision, unordered. The trips of a block (and through them trip patterns,
stop paths and travel times) are loaded **lazily** on first access by default.
When `transitclock.blockLoading.agressive` is true, the query instead loads
every block together with its trips, their travel times, trip patterns and
stop paths in one statement (stop-path locations are still loaded separately).
*Source: `Block.java` `getBlocks()`, `getBlocksPassive()`, `getBlocksAgressively()`.*

> **Quirk** — The eager query uses inner joins, so a block with no trips, or a
> trip with no travel times, is silently omitted in eager mode but present in
> lazy mode. It also returns one block object reference per joined row unless
> the persistence layer de-duplicates. The property name is misspelled
> ("agressive") and must be spelled that way.

**[DATA-092]** (Core) Lazy loading of a block's trips MUST be safe under
concurrent callers: at most one thread at a time performs a lazy load (a
single process-wide lock, shared with lazy loading of trip schedule times),
and all readers see either "not loaded" or the complete list. `getTrips()`
returns a read-only view in `listIndex` order, and an empty list while the
block object is still being constructed (trips not yet attached). If the lazy
load fails because the database connection was lost (root cause a socket
error or socket timeout), the implementation MUST discard the dead session,
obtain a fresh one, re-attach the block and retry once; any other database
error is logged with its SQL and rethrown.
*Source: `Block.java` `getTrips()`, `getLazyLoadingSyncObject()`; `Trip.java` `getScheduleTime()`. Tests: `BlockHibernateInitTest`.*

> **Porting note** — This machinery exists because Hibernate lazy collections
> are bound to one long-lived session that is not thread-safe. A Go port
> should load each block's trips on demand with an ordinary query under a
> per-block mutex and a "loaded" flag that is set only after a load succeeds
> (not `sync.Once`, which would never try again after a failure), or simply load all blocks at start-up (the "aggressive"
> mode) and drop the lock. Keep the observable contract: trips in order,
> loaded at most once, recoverable after a database restart.

**[DATA-093]** (Core) `isActive(time, allowableBeforeTimeSecs, allowableAfterStartTimeSecs)`
decides whether a block is running at an instant. Let `s` be the seconds into
the day of `time` in the agency time zone (`hour·3600 + minute·60 + second` of
the local wall clock; see `03-utilities.md`), and

```
lo = block.startTime − allowableBeforeTimeSecs
hi = block.endTime                               if allowableAfterStartTimeSecs < 0
   = block.startTime + allowableAfterStartTimeSecs   otherwise
```

Return true if any of the following holds (all comparisons strict):

1. the block's `serviceId` is among the service IDs in effect at `time`, and
   `lo < s < hi`;
2. the block's `serviceId` is among the service IDs in effect at
   `time − 86 400 000 ms`, and `lo < s + 86 400 < hi` (block that began
   yesterday and runs past midnight);
3. the block's `serviceId` is among the service IDs in effect at
   `time + 86 400 000 ms`, and `lo < s − 86 400 < hi` (block of tomorrow's
   service day that starts before midnight, i.e. has a negative start time).

Otherwise return false. "Service IDs in effect" is the calendar lookup
specified in `06-matching.md` (MATCH-285, MATCH-286).

Convenience forms: `isActive(time)` = `isActive(time, 0, −1)`;
`isActive(time, before)` = `isActive(time, before, −1)`.
*Source: `Block.java` `isActive(Date,int,int)` and overloads, `serviceClassIsValidForDay()`.*

> **Quirk** — The Javadoc on these methods says they do "not look to see if
> the service associated with the block is active". The code does check the
> service ID, as specified above.

**[DATA-094]** (Core) `isBeforeStartTime(time, allowableBeforeTimeSecs)` is
true when, with `s` as in DATA-093,
`startTime − allowable < s < startTime` or
`startTime + 86 400 − allowable < s < startTime + 86 400`. It does not check
the service ID.
*Source: `Block.java` `isBeforeStartTime()`.*

**[DATA-095]** (Core) `activeTripIndex(time, allowableBeforeTimeSecs)` returns
the index of the trip that is running at `time`, or −1.

1. Define `find(x)`: let `first = trips[0].startTime`; return the smallest
   index `i` such that `x > first` and `x < trips[i].endTime`; −1 if none.
2. `index = find(s)`; if −1 then `find(s + 86 400)`; if still −1 then
   `find(s − 86 400)`.
3. If still −1 and `isActive(time, allowableBeforeTimeSecs, −1)` is true,
   return 0 (the block is in its pre-start window, so the vehicle is waiting
   for the first trip).
4. Return `index`.

*Source: `Block.java` `activeTripIndex(int)`, `activeTripIndex(Date,int)`.*

> **Quirk** — The private helper declares a variable for "end time of the
> previous trip" but never advances it, so the lower bound is always the start
> of the first trip. Because trips are in time order the result is the same as
> "first trip that has not yet ended". Specified as coded.

**[DATA-096]** (Core) `getTripsCurrentlyActive(avlReport)` returns the trips
of the block, in block order, that are active at the AVL report's GPS time.
With `s` the seconds into day of that time and
`early = transitclock.core.allowableEarlyForLayoverSeconds`, a trip is active
for a candidate value `x` when `trip.startTime − early < x < trip.endTime`
(strict; no leeway after the end). For each trip test `x = s`; if not active
test `x = s − 86 400`; if not active test `x = s + 86 400`. A trip is added at
most once. The service ID is not checked here. For a trip without an end time,
here and in DATA-095, see GTFS-158 in `04-gtfs-import.md`.
*Source: `Block.java` `getTripsCurrentlyActive()`, `addTripIfActive()`.*

**[DATA-097]** (Core) Accessors on a block behave as follows. The column
"Out of range" says what the Java code does when a trip index, stop-path index
or segment index does not exist; "fails" means an unhandled null-dereference
or index error. Callers in the Java system always pass indices taken from a
valid match, so the failing cases are not reached in normal operation. A port
MUST implement the "total" rows as tabulated and SHOULD return an error value
(not panic) for the "fails" rows.

| Operation | Result | Out of range |
|---|---|---|
| `getTrip(i)` | i-th trip | total: "none" |
| `getTrip(tripId)` | first trip with that ID | total: "none" if absent |
| `getTripIndex(trip)` | index of that trip **object** (identity, not equality) | total: −1 if absent |
| `numTrips()` | number of trips | — |
| `numStopPaths(tripIndex)` | number of per-stop-path travel-time entries of that trip | −1 if the trip index is out of range; fails if the trip has no travel times |
| `numSegments(tripIndex, stopPathIndex)` | number of segment vectors of that stop path | total: −1 if either index is out of range |
| `getStopPath(tripIndex, stopPathIndex)` | the stop path | total: "none", with an error log, if either index is out of range |
| `getSegmentVector(tripIndex, stopPathIndex, segmentIndex)` | the segment vector | total: "none" if any index is out of range |
| `getPreviousPath(tripIndex, stopPathIndex)` | the stop path before the given one, stepping back to the last stop path of the previous trip when `stopPathIndex` is 0 | "none" before the first stop path of the first trip, and "none" (with the error log of `getStopPath`) when the resulting position does not exist; fails if `stopPathIndex` is 0 and `tripIndex − 1` is beyond the last trip |
| `getScheduleTime(tripIndex, stopPathIndex)` | the trip's schedule time at that index | fails |
| `getStopPathTravelTime(tripIndex, stopPathIndex)` | total travel time of that stop path in ms, excluding stop time (DATA-126) | fails |
| `getPathStopTime(tripIndex, stopPathIndex)` | expected stop (dwell) time at the end of that stop path in ms | fails |
| `isLayover(tripIndex, stopPathIndex)`, `isWaitStop(…)` | the stop path's flags | fails (after the error log of `getStopPath`) |
| `getStartLoc()` | end-of-path location of stop path 0 of trip 0 | total: "none" if the block has no trips or the trip no stop paths |
| `getTripPatterns()` | distinct trip patterns (by ID) of the block's trips; unordered | — |
| `isNoSchedule()` | `noSchedule` of the **first** trip; `hasSchedule()` is its negation | fails for a block without trips |
| `nearEndOfBlock(match, distance)` | true if the match is on the last trip of the block and less than `distance` metres from the end of that trip (MATCH-159) | — |
| `shouldBeExclusive()` | the global setting `transitclock.core.exclusiveBlockAssignments` (not stored per block) | — |

*Source: `Block.java` same-named methods. Tests: `BlockTest`.*

**[DATA-098]** (Core) `Block.deleteFromRev(configRev)` MUST delete, in this
order, and return the total rows deleted:

1. `Block_to_Trip_joinTable` where `Blocks_configRev = configRev`;
2. `Trips` where `configRev = configRev`;
3. `Blocks` where `configRev = configRev`.

Travel-time rows are deliberately not deleted (they are reused across
configuration revisions).
*Source: `Block.java` `deleteFromRev()`.*

**[DATA-099]** (Core) Block equality compares `configRev`, `blockId`,
`serviceId`, `startTime`, `endTime`, `routeIds` and the trip list. Blocks are
looked up by `(serviceId, blockId)` in the in-memory configuration.
*Source: `Block.java` `equals()`.*

### 3.12 Frequency, Transfer, FareAttribute, FareRule

Table `Frequencies` — configuration; primary key `(configRev, tripId, startTime)`.

| Column | Type | Null | Notes |
|---|---|---|---|
| `configRev` | `int` | no | PK |
| `tripId` | `string(60)` | no | PK |
| `startTime` | `int` | no | PK; seconds into day |
| `endTime` | `int` | no | seconds into day |
| `headwaySecs` | `int` | no | |
| `exactTimes` | `bool` | no | false when GTFS `exact_times` is absent or `0` |

Table `Transfers` — configuration; primary key `(configRev, fromStopId, toStopId)`.

| Column | Type | Null | Notes |
|---|---|---|---|
| `configRev` | `int` | no | PK |
| `fromStopId` | `string(60)` | no | PK |
| `toStopId` | `string(60)` | no | PK |
| `transferType` | `string(1)` | yes | GTFS `transfer_type` as text |
| `minTransferTime` | `int` | yes | seconds |

Table `FareAttributes` — configuration; primary key `(configRev, fareId)`.

| Column | Type | Null | Notes |
|---|---|---|---|
| `configRev` | `int` | no | PK |
| `fareId` | `string(60)` | no | PK |
| `price` | `float` | no | |
| `currencyType` | `string(3)` | yes | |
| `paymentMethod` | `string` | yes | GTFS value as text |
| `transfers` | `string` | yes | GTFS value as text; null when absent |
| `transferDuration` | `int` | yes | seconds |

Table `FareRules` — configuration; **every column is part of the primary key**.

| Column | Type | Null | Notes |
|---|---|---|---|
| `configRev` | `int` | no | |
| `fareId` | `string(60)` | no | |
| `routeId` | `string(60)` | no | empty string when not specified |
| `originId` | `string(60)` | no | empty string when not specified |
| `destinationId` | `string(60)` | no | empty string when not specified |
| `containsId` | `string(60)` | no | empty string when not specified |

**[DATA-100]** (Core) `Frequency` rows are a copy of the rows of
`frequencies.txt` that the importer keeps (GTFS-130) and are read back with `getFrequencies(configRev)`
(unordered). How they expand into trips is specified by DATA-084 and
`04-gtfs-import.md`.
*Source: `Frequency.java`. Tests: `FrequencyTest`.*

**[DATA-101]** (Extended) `Transfer` and `FareAttribute` rows are verbatim
copies of `transfers.txt` and `fare_attributes.txt`, read with
`getTransfers(configRev)` / `getFareAttributes(configRev)` (unordered). They
are stored and re-exported but not used by matching or prediction.
*Source: `Transfer.java`, `FareAttribute.java`. Tests: `TransferTest`, `FareAttributeTest`.*

**[DATA-102]** (Extended) In `FareRule`, a missing `route_id`, `origin_id`,
`destination_id` or `contains_id` MUST be stored as the **empty string**
(nulls are not allowed in a primary key) and returned as null by the getters.
When the import supplies a "proper" (parent) route ID, it replaces the GTFS
`route_id` even if that was missing.
*Source: `FareRule.java` constructor and getters. Tests: `FareRuleTest`.*

> **Quirk** — Oracle treats the empty string as NULL, so the empty-string
> convention cannot be stored there; the Oracle DDL is effectively unusable for
> fare rules with unspecified columns.

### 3.13 Travel times: `TravelTimesForTrip` and `TravelTimesForStopPath`

Travel times describe how long a vehicle is expected to take along each stop
path of a trip, and how long it is expected to dwell at each stop. A stop path
is divided into **travel-time segments** of equal length (unrelated to the
geometric segments of DATA-066); each has its own expected travel time. One
`TravelTimesForTrip` holds one `TravelTimesForStopPath` per stop path of a trip
pattern, in stop-path order, and can be shared by many trips.

Table `TravelTimesForTrips` — travel-time data; index `TravelTimesRevIndex` on
`(travelTimesRev)`.

| Column | Type | Null | Notes |
|---|---|---|---|
| `id` | `int` | no | primary key, generated (DATA-006) |
| `configRev` | `int` | no | configuration revision these times were built for |
| `travelTimesRev` | `int` | no | travel-times revision |
| `tripPatternId` | `string(120)` | yes | trip pattern the times apply to |
| `tripCreatedForId` | `string(60)` | yes | trip the times were first created for (diagnostic) |

Table `TravelTimesForTrip_to_TravelTimesForPath_joinTable` — ordered
many-to-many link; primary key `(TravelTimesForTrips_id, listIndex)`; foreign
keys to both tables.

| Column | Type | Null |
|---|---|---|
| `TravelTimesForTrips_id` | `int` | no |
| `travelTimesForStopPaths_id` | `int` | no |
| `listIndex` | `int` | no |

Table `TravelTimesForStopPaths` — travel-time data.

| Column | Type | Null | Notes |
|---|---|---|---|
| `id` | `int` | no | primary key, generated |
| `configRev` | `int` | no | |
| `travelTimesRev` | `int` | no | |
| `stopPathId` | `string(120)` | yes | the stop path these times are for |
| `travelTimeSegmentLength` | `float` | no | metres; length of each travel-time segment of this stop path |
| `travelTimesMsec` | `blob` (declared length 100 000) | yes | **Java-serialized `ArrayList<Integer>`** (DATA-007): milliseconds for each travel-time segment, in order |
| `stopTimeMsec` | `int` | no | expected dwell at the stop at the end of the path, ms |
| `daysOfWeekOverride` | `short` | no | reserved for per-weekday overrides; stored, never interpreted |
| `howSet` | `string(5)` | yes | name of the `HowSet` value (DATA-121) |

**[DATA-120]** (Core) A trip's travel times MUST contain exactly one
`TravelTimesForStopPath` per stop path of the trip's pattern, at the same
index. The number of travel-time segments of a stop path is the length of its
`travelTimesMsec` list and may be zero. The first stop path of a trip normally
has one entry of 0 ms (GTFS-270).
*Source: `TravelTimesForTrip.java` `add()`, `getTravelTimesForStopPath()`; `TravelTimesForStopPath.java` `getNumberTravelTimeSegments()`.*

**[DATA-121]** (Core) `HowSet` records how a stop path's travel times were
obtained. It is stored by name. The values, in increasing order of quality,
are:

| Name | Ordinal | Meaning | Schedule-based |
|---|---|---|---|
| `SPEED` | 0 | no schedule time available; derived from a default speed | yes |
| `SCHED` | 1 | interpolated from GTFS `stop_times.txt` | yes |
| `SERVC` | 2 | historic AVL data from a different service ID (day type) | no |
| `TRIP` | 3 | historic AVL data from an earlier or later trip of the same pattern | no |
| `AVL` | 4 | historic AVL data for this trip | no |

`isScheduleBased()` is true exactly for `SPEED` and `SCHED`. A trip's travel
times are `purelyScheduleBased()` when every stop path is schedule-based (true
for an empty list). The ordering itself is not used. The import uses
`purelyScheduleBased()` to choose which records to carry over (GTFS-266).
*Source: `TravelTimesForStopPath.java` enum `HowSet`; `TravelTimesForTrip.java` `purelyScheduleBased()`. Tests: `TravelTimesForStopPathTest`, `TravelTimesForTripTest`.*

**[DATA-122]** (Core) Constructing a `TravelTimesForStopPath` with more than
5 travel-time segments MUST fail when the list is too large to store: the Java
code serializes the list and raises an error if the result exceeds 100 000
bytes, with a message advising a larger `-maxTravelTimeSegmentLength` import
option. A reimplementation MUST enforce an equivalent upper bound on the
number of segments and fail the same way (the import must not silently
truncate).
*Source: `TravelTimesForStopPath.java` constructor.*

The serialized size of an `ArrayList<Integer>` with `n ≥ 1` elements is
`125 + 10 × n` bytes when every element is a distinct object, which is the
case for values outside −128 … 127 (the importer boxes each value separately,
and Java shares boxed objects only inside that range; a repeated shared
object costs 5 bytes instead of 10). The check is `size > 100 000`, so a
list of ordinary millisecond values is accepted up to 9 987 elements
(99 995 bytes) and rejected from 9 988 (100 005 bytes). A list of 19 974
zeros is exactly 100 000 bytes and is accepted; 19 975 zeros are rejected.
A reimplementation that does not write Java serialization SHOULD use a
limit of 9 987 segments.
*Source: measured by serializing lists with OpenJDK 21; `HibernateUtils.java` `sizeof()`.*

**[DATA-123]** (Core) `TravelTimesForTrip.getTravelTimesForStopPath(i)`
returns the i-th element (index error if out of range);
`numberOfStopPaths()` its count.
*Source: `TravelTimesForTrip.java`.*

**[DATA-124]** (Core) `clone(newTravelTimesRev)` of a `TravelTimesForStopPath`
produces a new unsaved row equal in every field except `travelTimesRev` (and
with no `id`). It is used to carry a trip's existing times forward into a new
travel-times revision for a stop path without history (TT-073 in
`09-travel-times-and-prediction-accuracy.md` owns that rule).
*Source: `TravelTimesForStopPath.java` `clone()`.*

**[DATA-125]** (Core) `isValid()` of a `TravelTimesForStopPath` is true when
no travel time is negative and `stopTimeMsec >= 0`; a missing list counts as
valid. `isValid()` of a `TravelTimesForTrip` is true when all its elements are
valid (true for an empty list).
*Source: `TravelTimesForStopPath.java` `isValid()`; `TravelTimesForTrip.java` `isValid()`.*

**[DATA-126]** (Core) `getStopPathTravelTimeMsec()` is the sum of
`travelTimesMsec` (0 for an empty list) and excludes the stop time.
`getTravelTimeSegmentMsec(i)` is the i-th element.
*Source: `TravelTimesForStopPath.java`.*

**[DATA-127]** (Core) Equality:

- `TravelTimesForTrip` — equal `configRev`, `travelTimesRev`, `tripPatternId`
  and equal element lists. **`tripCreatedForId` is deliberately not compared**
  so that identical times created for different trips of the same pattern are
  recognised as the same and shared. The hash uses only `configRev`,
  `travelTimesRev`, `tripPatternId`.
- `TravelTimesForStopPath` — every field, including the generated `id` (so a
  saved row never equals an unsaved one).

*Source: `TravelTimesForTrip.java` `equals()`, `hashCode()`; `TravelTimesForStopPath.java` `equals()`.*

**[DATA-128]** (Core) Query helpers:

- `TravelTimesForTrip.getTravelTimesForTrips(travelTimesRev)` — all distinct
  rows of that revision with their elements, grouped into a map keyed by
  `tripPatternId` (several per pattern are normal). Order within a group is
  unspecified.
- `TravelTimesForStopPath.getTravelTimes(configRev)` — all rows with that
  **`configRev`** (not `travelTimesRev`); returns "no value" (null) after
  logging if the database raises an error.
- `TravelTimesForTrip.deleteFromRev(configRev)` — deletes, in this order, and
  returns the total rows deleted: join-table rows whose
  `TravelTimesForTrips_id` is in
  `(SELECT id FROM TravelTimesForTrips WHERE configRev = ?)`; then
  `TravelTimesForStopPaths` where `configRev = ?`; then `TravelTimesForTrips`
  where `configRev = ?`. Note the key is **`configRev`**: all travel-time
  revisions built for that configuration are removed. The sub-select form is
  required because join-delete syntax differs between MySQL and PostgreSQL.

*Source: `TravelTimesForTrip.java` `getTravelTimesForTrips()`, `deleteFromRev()`; `TravelTimesForStopPath.java` `getTravelTimes()`.*

> **Quirk** — Travel-time rows are shared in two ways. One
> `TravelTimesForStopPaths` row can be linked from several
> `TravelTimesForTrips` rows, including rows of a *different* `travelTimesRev`
> when times are reused. And one `TravelTimesForTrips` row can be referenced
> (`Trips.travelTimes_id`) by trips of a **later configuration revision**: a
> GTFS import that carries existing travel times over attaches the old row,
> with its old `configRev` and `travelTimesRev`, to the new trips
> (`04-gtfs-import.md`, "Travel times for the new revision"). Deleting by
> `configRev` is therefore not safe in general: it removes rows that trips of
> newer revisions still use, and where the foreign key from `Trips` is
> enforced the delete fails. The Java system calls this delete only for the
> revision an import is about to rewrite. A port SHOULD either copy
> carried-over travel times into the new revision or refuse to delete
> travel-time rows that are still referenced.

### 3.14 AvlReport

Table `AvlReports` — runtime; primary key `(vehicleId, time)`; index
`AvlReportsTimeIndex` on `(time)`.

| Column | Type | Null | Notes |
|---|---|---|---|
| `vehicleId` | `string(60)` | no | PK |
| `time` | `timestamp` | no | PK; **GPS time** of the fix (when the vehicle measured it) |
| `timeProcessed` | `timestamp` | yes | system time when the Core began processing the report; null until then |
| `lat`, `lon` | `double` | no | embedded `Location` |
| `speed` | `float` | yes | m/s; null = not available |
| `heading` | `float` | yes | degrees clockwise from north; null = not available |
| `source` | `string(10)` | yes | short label of the feed that produced the report |
| `assignmentId` | `string(60)` | yes | block, trip, trip-short-name or route ID, per `assignmentType` |
| `assignmentType` | `string(40)` | yes | name of the assignment type (DATA-131) |
| `driverId` | `string(60)` | yes | |
| `licensePlate` | `string(10)` | yes | |
| `passengerCount` | `int` | yes | |
| `passengerFullness` | `float` | yes | fraction: 0.0 empty, 1.0 at capacity |
| `field1Name` | `string(60)` | yes | free-form extra field name |
| `field1Value` | `string(60)` | yes | free-form extra field value |

Not persisted: `leadVehicleId` (ID of the lead vehicle when this report is for
a trailing car of a multi-car consist).

**[DATA-130]** (Core) Optional numeric fields use two representations. At the
programming interface "not available" is `NaN` (speed, heading, passenger
fullness) or absent (passenger count); in storage it is SQL NULL. Constructors
MUST convert `NaN` to null; getters convert back: `getSpeed()` and
`getPassengerFullness()` return `NaN` for null, `getPassengerCount()` returns
**−1** for null. `isSpeedValid()`, `isHeadingValid()`,
`isPassengerCountValid()`, `isPassengerFullnessValid()` are true exactly when
the stored value is non-null.
*Source: `AvlReport.java` constructors and getters. Tests: `AvlReportTest`.*

**[DATA-131]** (Core) The assignment type is one of the following, stored by
name:

| Name | Meaning of `assignmentId` |
|---|---|
| `UNSET` | no assignment in the report (`assignmentId` is null) |
| `BLOCK_ID` | a block ID |
| `BLOCK_FOR_SCHED_BASED_PREDS` | a block ID; the report was synthesised to generate schedule-based predictions for a block with no vehicle |
| `ROUTE_ID` | a route ID or route short name |
| `TRIP_ID` | a trip ID |
| `TRIP_SHORT_NAME` | a trip short name |
| `PREVIOUS` | the feed's assignment was bad; keep the vehicle's previous assignment |

Predicates: `isBlockIdAssignmentType()` is true for `BLOCK_ID` **and**
`BLOCK_FOR_SCHED_BASED_PREDS`; `isTripIdAssignmentType()`,
`isTripShortNameAssignmentType()`, `isRouteIdAssignmentType()` are true for
exactly the like-named value; `isForSchedBasedPreds()` is true exactly for
`BLOCK_FOR_SCHED_BASED_PREDS`. A newly constructed report has type `UNSET` and
a null assignment ID.
*Source: `AvlReport.java` enum `AssignmentType` and predicates. Tests: `AvlReportTest`.*

**[DATA-132]** (Core) `setAssignment(id, type)` MUST refuse (log an error and
leave the report unchanged) when `id` is null and `type` is not `UNSET`.
Otherwise it sets both fields. Clearing an assignment is
`setAssignment(null, UNSET)`.
*Source: `AvlReport.java` `setAssignment()`. Tests: `AvlReportTest`.*

**[DATA-133]** (Core) `hasValidAssignment()` MUST be true if and only if the
type is not `UNSET` and the assignment ID does **not** fully match the regular
expression configured in `transitclock.avl.unpredictableAssignmentsRegEx`
(Java regex syntax, whole-string match). An empty or unset expression matches
nothing. The expression is compiled once per process, on first use.
*Source: `AvlReport.java` `hasValidAssignment()`, `matchesUnpredictableAssignment()`.*

**[DATA-134]** (Core) `source` MUST be truncated to its first 10 characters on
construction and by `setSource()`; null stays null. No other string field is
truncated by the entity or checked by the mapper: an over-long `vehicleId`,
`assignmentId`, `driverId`, `licensePlate` (10), `field1Name` or `field1Value`
(60 each) is sent to the database as it is. What happens then is the
database's behaviour, not the Java code's: PostgreSQL, HSQLDB and MySQL in
strict mode reject a value longer than the column, so the insert of that row
fails (see `02-configuration-and-runtime.md`, "Asynchronous database write
pipeline", for how the writer then retries the rows of the batch one by one
and drops the offending one); MySQL in non-strict mode stores the value
truncated. A port SHOULD truncate or reject these fields itself before the
write.
*Source: `AvlReport.java` `sized()`, `setSource()`; `@Column(length=…)` on the fields.*

**[DATA-135]** (Core) `getHeading()` MUST return `NaN` when the heading is
null, and also when the speed is non-null and less than
`transitclock.avl.minSpeedForValidHeading` (a slow vehicle's GPS heading is
noise). When the speed is null the stored heading is returned as is. The
stored heading itself is not altered.
*Source: `AvlReport.java` `getHeading()`. Tests: `AvlReportTest`.*

**[DATA-136]** (Core) `validateData()` checks a report and returns null when
it is acceptable, otherwise one string made by concatenating a message for
**every** failed check (each ending in ". "). The checks, in order, with `now`
the wall clock (not the engine clock; AVL-040):

1. `vehicleId` is null → "VehicleId is null. "; is empty → "VehicleId is empty string. ".
2. `time < now − 10 · 365 days` → "… is more than 10 years old. ".
3. `time > now + 1 minute` → "… is more than 1 minute into the future. ".
4. `lat < transitclock.avl.minLatitude`; `lat > transitclock.avl.maxLatitude`;
   `lon < transitclock.avl.minLongitude`; `lon > transitclock.avl.maxLongitude`
   (four independent checks; each message names the parameter and its value).
5. If the speed is available: `speed < 0`; `speed > transitclock.avl.maxSpeed`.
6. If the heading is available (stored value, not the DATA-135 getter):
   `heading < 0`; `heading > 360`.

All comparisons are strict, so the boundary values (for example heading 360,
or a latitude equal to the minimum) are accepted. What happens to a rejected
report is specified in `05-avl-ingestion.md`.
*Source: `AvlReport.java` `validateData()`. Tests: `AvlReportTest`.*

**[DATA-137]** (Core) Time accessors: `getTime()` is the GPS time in epoch
milliseconds. `setTimeProcessed()` records the Core's current system time
(which is simulated time during playback). `getLatency()` is
`timeProcessed − time` in milliseconds, or **0** when the report has not been
processed.
*Source: `AvlReport.java` `getTime()`, `setTimeProcessed()`, `getLatency()`.*

> **Quirk** — `getTimeProcessed()` dereferences the null value and fails for a
> report that was never processed; use `getLatency()` or test for presence.

**[DATA-138]** (Core) `ignoreBecauseInConsist()` is true when `leadVehicleId`
is non-null: such a report is for a trailing car and MUST NOT generate
arrivals, departures or predictions of its own.
*Source: `AvlReport.java` `ignoreBecauseInConsist()`.*

**[DATA-139]** (Core) Two derived-copy operations exist: copy with a new GPS
time (all other fields, including `timeProcessed`, copied), which nothing
in the Java calls; and copy with a new
`(assignmentId, assignmentType)`. Neither changes the original.
*Source: `AvlReport.java` constructors `AvlReport(AvlReport, Date)`, `AvlReport(AvlReport, String, AssignmentType)`.*

**[DATA-140]** (Core) AVL-report equality compares `vehicleId`, `time`,
`timeProcessed`, location, `speed`, `heading`, `assignmentId`,
`assignmentType`, `driverId`, `licensePlate`, `passengerCount` and
`passengerFullness`. It ignores `source`, `leadVehicleId`, `field1Name` and
`field1Value`.
*Source: `AvlReport.java` `equals()`.*

**[DATA-141]** (Core) `getAvlReportsFromDb(beginTime, endTime, vehicleId, clause)`
returns the reports with `beginTime <= time < endTime` from the agency's
default database. When `vehicleId` is non-null and non-empty the result is
limited to that vehicle. `clause`, when non-null, is appended verbatim to the
query text (callers pass, for example, `ORDER BY time`); without it the order
is unspecified. On a database error the error is logged and "no value" (null)
is returned.
*Source: `AvlReport.java` `getAvlReportsFromDb()`.*

> **Porting note** — The free-text `clause` parameters on this and the
> following query helpers are HQL fragments written against Java field names.
> A port should replace them with typed options (order, vehicle filter) and
> must not concatenate caller-supplied text into SQL.

**[DATA-142]** (Extended) The text form of a report is
`AvlReport [vehicleId=…, time=…, timeProcessed=…, location=[lat, lon], speed=…, heading=…, source=…, assignmentId=…, assignmentType=…, …]`
where `timeProcessed`, `leadVehicleId`, `driverId`, `licensePlate`,
`passengerCount`, `passengerFullness`, `field1Name`, `field1Value` appear only
when non-null; speed is formatted with one decimal and the suffix `m/s`,
heading with one decimal and the suffix ` deg`, and either is `NaN` when
unavailable. This string is what is written to the AVL log.
*Source: `AvlReport.java` `toString()`; `utils/Geo.java` `speedFormat()`, `headingFormat()`.*

### 3.15 ArrivalDeparture, Arrival, Departure

Table `ArrivalsDepartures` — runtime; primary key
`(vehicleId, tripId, time, stopId, isArrival, gtfsStopSeq)`; indexes
`ArrivalsDeparturesTimeIndex` on `(time)` and
`ArrivalsDeparturesRouteTimeIndex` on `(routeShortName, time)`.

| Column | Type | Null | Notes |
|---|---|---|---|
| `DTYPE` | `string(31)` | no | single-table inheritance discriminator: `Arrival` or `Departure` |
| `vehicleId` | `string(60)` | no | PK |
| `time` | `timestamp` | no | PK; the determined arrival or departure time (millisecond precision is required, DATA-151) |
| `stopId` | `string(60)` | no | PK |
| `gtfsStopSeq` | `int` | no | PK; GTFS `stop_sequence`, in the key because a trip can serve a stop twice |
| `isArrival` | `bool` | no | PK; true for an arrival, false for a departure; always consistent with `DTYPE` |
| `tripId` | `string(60)` | no | PK |
| `configRev` | `int` | no | configuration revision in use |
| `avlTime` | `timestamp` | yes | GPS time of the AVL report that produced this event; joins to `AvlReports (vehicleId, time)` |
| `scheduledTime` | `timestamp` | yes | scheduled time for this event, DATA-153; null when none |
| `blockId` | `string(60)` | yes | |
| `routeId` | `string(60)` | yes | |
| `routeShortName` | `string(60)` | yes | preferred for reports because it is stable across schedule changes |
| `serviceId` | `string(60)` | yes | service ID of the block |
| `directionId` | `string(60)` | yes | |
| `tripIndex` | `int` | no | index of the trip within the block |
| `stopPathIndex` | `int` | no | index of the stop path within the trip (0-based, contiguous; differs from `gtfsStopSeq`) |
| `stopOrder` | `int` | yes | DATA-152 |
| `stopPathLength` | `float` | no | metres; length of the stop path ending at this stop |
| `freqStartTime` | `timestamp` | yes | for frequency-based (no-schedule) trips, the start time of the vehicle's current run of the trip; null for scheduled trips. See `07-arrivals-departures-headways-holding.md` |

**[DATA-150]** (Core) Arrivals and departures share one table. Each row is
created as one of two concrete kinds: an **Arrival** (`isArrival = true`,
`DTYPE = 'Arrival'`) or a **Departure** (`isArrival = false`,
`DTYPE = 'Departure'`). An arrival and a departure with otherwise identical
fields are different events and are never equal.
*Source: `ArrivalDeparture.java`, `Arrival.java`, `Departure.java`. Tests: `ArrivalDepartureSubclassesTest`.*

> **Porting note** — `DTYPE` duplicates `isArrival`. A port sharing the
> database must write both; a port with its own schema should drop `DTYPE`.

**[DATA-151]** (Core) `time` MUST be stored with millisecond precision. The
arrival/departure generator normally makes a departure at least 1 ms later than
the arrival at the same stop (ARRDEP-062) so that ordering by `time` puts the arrival first;
second precision would lose this.
*Source: `ArrivalDeparture.java` field `time` comment; behaviour in `07-arrivals-departures-headways-holding.md`.*

**[DATA-152]** (Core) When an arrival or departure is created from a block
position `(block, tripIndex, stopPathIndex)` the remaining fields MUST be
derived as:

- `trip` = `block.getTrip(tripIndex)`; `stopPath` = `trip.getStopPath(stopPathIndex)`.
- `stopId`, `gtfsStopSeq` from the stop path; `stopPathLength` = the stop
  path's `pathLength` narrowed to 32-bit float.
- `tripId`, `directionId`, `routeId` from the trip; `routeShortName` =
  `trip.getRouteShortName()` (DATA-085); `blockId`, `serviceId` from the block.
- `stopOrder` = `route.getStopOrder(trip.directionId, stopId, stopPathIndex)`
  (DATA-055), which is −1 when it cannot be determined.
- `configRev` = the live configuration revision unless given explicitly.
- `scheduledTime` per DATA-153.

*Source: `ArrivalDeparture.java` constructor.*

> **Quirk** — If the block is absent (null) the constructor produces a
> placeholder: `tripId`, `stopId`, `serviceId` are the empty string,
> `stopOrder` 0, `gtfsStopSeq` 0, `stopPathLength` 0, `scheduledTime` null, and
> `blockId`, `routeId`, `routeShortName`, `directionId` null. This path exists
> for tests and for code that rebuilds events without configuration; such rows
> should never be written.

**[DATA-153]** (Core) `scheduledTime` MUST be set only when all of the
following hold, and is null otherwise:

- the trip is not a no-schedule trip (`noSchedule` false); and
- either (a) the event is an **arrival**, the stop path is the **last** of the
  trip, and the schedule time at that index has an arrival time; or (b) the
  event is a **departure**, the stop path is **not** the last of the trip, and
  the schedule time has a departure time.

The value is the epoch time of that seconds-into-day value, converted by
UTIL-067 (`03-utilities.md`, "Time of day to epoch time") with the event `time`
as the reference: the time of day is placed on the event's local calendar date,
and then, if the result is more than 20 hours later than the event time, 24
hours are subtracted, or if more than 20 hours earlier, 24 hours are added.
*Source: `ArrivalDeparture.java` constructor; `utils/Time.java` `getEpochTime(int, Date)`.*

> **Quirk** — So arrivals at intermediate stops and departures from the last
> stop never have a scheduled time, even when GTFS supplies one.

**[DATA-154]** (Core) Schedule adherence of an arrival/departure is **not
stored**; it is derived as `scheduledTime − time` in milliseconds (positive =
the vehicle was early, negative = late) and is absent when `scheduledTime` is
null. The SQL reports of section 3.10 of `13-web-ui-and-reports.md` compute it
the same way; the endpoints of section 3.11 there use the opposite sign,
`time − scheduledTime` (positive = late).
*Source: `ArrivalDeparture.java` `getScheduleAdherence()`; `core/TemporalDifference.java`.*

**[DATA-155]** (Core) An event's time can be revised only by creating a
replacement event: `Arrival.withUpdatedTime(newTime)` returns a new arrival
with the same vehicle, AVL time, block position and `freqStartTime`, the new
time, **the currently live `configRev`**, and all derived fields recomputed
(including `scheduledTime`, which depends on the time).
*Source: `Arrival.java` `withUpdatedTime()`.*

**[DATA-156]** (Core) Equality of arrivals/departures compares the concrete
kind and every persisted field except `freqStartTime`, plus the transient
block reference.
*Source: `ArrivalDeparture.java` `equals()`.*

**[DATA-157]** (Core) Query helpers. `A/D` below means the optional filter
"arrivals only" / "departures only" / both (absent). Unless stated, order is
unspecified and a database error is logged and yields "no value" (null).

| Helper | Filter | Notes |
|---|---|---|
| `getArrivalsDeparturesDbIterator(session, begin, end)` | `begin <= time < end` | streams rows; the caller owns and closes the session; errors propagate |
| `getArrivalsDeparturesFromDb(agencyId, begin, end)` | `begin <= time < end` | all rows at once |
| `getArrivalsDeparturesFromDb(dbName, begin, end, clause, firstResult, maxResults, A/D)` | `time BETWEEN begin AND end` (**both ends inclusive**), plus A/D | `clause` appended verbatim (typically an `ORDER BY`); `firstResult` rows skipped when non-null; at most `maxResults` rows when non-null and > 0 (0 = unlimited). `dbName` null selects the default database on a read-only connection. This is the batch reader: callers page with `firstResult += maxResults` until a batch shorter than `maxResults` |
| same, without `dbName` | as above | uses the configured default database name |
| `getArrivalsDeparturesFromDb(begin, end, vehicleId)` | `time BETWEEN begin AND end` and `vehicleId = <id>` | both kinds, unlimited |
| `getArrivalsDeparturesFromDb([session,] begin, end, tripId, serviceId)` | `begin < time < end` (**both ends exclusive**), `tripId = ?`, and `serviceId = ?` when non-null | errors propagate |
| `getArrivalsDeparturesFromDb(session, begin, end, tripId, stopPathIndex)` | `begin < time < end`; `tripId = ?` when non-null; `stopPathIndex = ?` only when both it and `tripId` are non-null | errors propagate |
| `getArrivalsDeparturesCountFromDb(dbName, begin, end, A/D)` | `begin <= time < end`, plus A/D | row count |

*Source: `ArrivalDeparture.java` same-named methods.*

> **Quirk** — The time-range boundaries differ between helpers (half-open,
> closed, open) as tabulated. The closed range of the batch reader means an
> event exactly at `end` is read by two consecutive day-sized batches.
> Paging without an `ORDER BY` clause is not guaranteed stable by the
> database; of the callers that page, the travel-times
> reader passes an order and the schedule generator does not (TT-125). The
> session-less by-trip helper never closes the session it opens. A port should
> use one half-open convention, bind parameters, and close connections.

**[DATA-158]** (Extended) `getTripShortName()` resolves the trip by `tripId`
in the in-memory configuration and returns its short name; null when the trip
is unknown or when called outside the Core process (an error is logged).
`getStop()` resolves `stopId` in the in-memory configuration without that
guard; it is for use inside the Core process only.
*Source: `ArrivalDeparture.java` `getTripShortName()`, `getStop()`.*

**[DATA-159]** (Extended) The text form, written to the arrivals/departures
log on creation, is
`Arrival   [vehicleId=…, time=…, route=…, rteName=…, directionId=…, stop=…, gtfsStopSeq=…, stopIdx=…, freqStartTime=…, stopOrder=…, avlTime=…, trip=…, tripIdx=…, block=…, srv=…, cfg=…, pathLnth=…]`
(the word is `Arrival` padded with two spaces, or `Departure`), with
`, schedTime=…, schedAdh=…` appended when a scheduled time exists.
*Source: `ArrivalDeparture.java` `toString()`, `logCreation()`.*

### 3.16 Match

Table `Matches` — runtime; primary key `(vehicleId, avlTime)`; index
`AvlTimeIndex` on `(avlTime)`. One row records where a vehicle was matched to
its block for one AVL report. A match at a stop is not stored (ARRDEP-007 in
`07-arrivals-departures-headways-holding.md`). The rows are the raw material for
computing historic travel times.

| Column | Type | Null | Notes |
|---|---|---|---|
| `vehicleId` | `string(60)` | no | PK |
| `avlTime` | `timestamp` | no | PK; GPS time of the AVL report; joins to `AvlReports` |
| `configRev` | `int` | no | live configuration revision |
| `serviceId` | `string` (255) | yes | service ID of the block |
| `blockId` | `string(60)` | yes | |
| `tripId` | `string(60)` | yes | |
| `stopPathIndex` | `int` | no | −1 when there is no match |
| `segmentIndex` | `int` | no | −1 when there is no match |
| `distanceAlongSegment` | `float` | no | metres from the start of the geometric segment |
| `distanceAlongStopPath` | `float` | no | metres from the start of the stop path — the value travel-time computation uses |
| `atStop` | `bool` | no | the match's at-stop flag; always false in the rows that Core stores (ARRDEP-007) |

**[DATA-170]** (Core) A `Match` row is built from the in-memory vehicle state
after a successful match: vehicle ID; the GPS time of the state's AVL report;
the live `configRev`; the block's ID and service ID; and from the state's
temporal match the trip ID, stop-path index, segment index, distance along
segment and distance along stop path (both narrowed to 32-bit float) and the
at-stop flag. Each created row is also written to the match log.
*Source: `Match.java` constructor.*

> **Quirk** — The constructor guards most fields against an absent match
> (using null, −1 and 0.0) but reads the block's service ID and block ID
> before those guards, and the at-stop flag from the match after them, all
> three unguarded. It therefore fails with a null dereference if the vehicle
> has no block or no match. It is only called for matched vehicles.

**[DATA-171]** (Core) Query helpers (database error → logged, "no value"):

- `getMatchesFromDb(agencyId, begin, end, clause, firstResult, maxResults)` —
  `avlTime BETWEEN begin AND end` (**both ends inclusive**), `clause` appended
  verbatim, skip `firstResult` rows when non-null, limit to `maxResults` when
  non-null. Unlike DATA-157, a `maxResults` of 0 is passed to the database as
  a limit of 0.
- `getMatchesCountFromDb(agencyId, begin, end, clause)` — count of rows with
  `begin <= avlTime < end` (half-open), `clause` appended verbatim.

*Source: `Match.java` `getMatchesFromDb()`, `getMatchesCountFromDb()`.*

**[DATA-172]** (Core) Match equality compares every persisted field (floats
bit-wise).
*Source: `Match.java` `equals()`. Tests: `MatchTest`.*

> **Porting note** — `ArrivalDeparture`, `Match`, `Trip` and `VehicleEvent`
> intern their strings on load to cut memory when millions of rows are read.
> Go strings are immutable and shareable; use a small intern map in the batch
> readers if memory matters. This is an optimisation, not behaviour.

### 3.17 Prediction

Table `Predictions` — runtime; primary key `id` (generated, DATA-006); index
`PredictionTimeIndex` on `(creationTime)`. One row per stored prediction. The
live predictions served to riders are held in memory
(`08-prediction-generation.md`); this table is a historical log used to
compute prediction accuracy offline.

| Column | Type | Null | Notes |
|---|---|---|---|
| `id` | `long` | no | PK, generated |
| `configRev` | `int` | no | live configuration revision when stored |
| `predictionTime` | `timestamp` | yes | predicted arrival/departure time |
| `avlTime` | `timestamp` | yes | GPS time of the AVL report that produced the prediction |
| `creationTime` | `timestamp` | yes | system time when the report was processed and the prediction made |
| `vehicleId` | `string(60)` | yes | |
| `stopId` | `string(60)` | yes | |
| `tripId` | `string(60)` | yes | |
| `routeId` | `string(60)` | yes | |
| `affectedByWaitStop` | `bool` | no | the prediction is for a wait stop or for any stop after one, so it depends on a scheduled departure (PRED-035) |
| `isArrival` | `bool` | no | arrival prediction (true) or departure prediction (false) |
| `schedBasedPred` | `bool` | no | generated for a block with no vehicle, from the schedule alone |
| `gtfsStopSeq` | `int` | no | GTFS stop sequence of the predicted stop |

**[DATA-180]** (Core) A `Prediction` row is a field-for-field copy of an
in-memory prediction (`10-service-interfaces.md`, "IpcPrediction") plus the
live `configRev`; `routeId` is taken from the prediction's trip. Whether and
how often predictions are stored is decided by the caller
(`08-prediction-generation.md`).
*Source: `Prediction.java` constructors; `core/MatchProcessor.java`.*

**[DATA-181]** (Extended) Prediction equality compares `id` and every column
except `gtfsStopSeq`. The text form
`Prediction [predictionTime=…, avlTime=…, creationTime=…, vehicleId=…, stopId=…, tripId=…, routeId=…, affectedByWaitStop=…, isArrival=…, schedBasedPred=…]`
omits `configRev` and `gtfsStopSeq`.
*Source: `Prediction.java` `equals()`, `toString()`. Tests: `PredictionTest`.*

### 3.18 PredictionAccuracy

Table `PredictionAccuracy` — runtime; primary key `id` (generated); index
`PredictionAccuracyTimeIndex` on `(arrivalDepartureTime)`. One row pairs a
prediction that was sampled earlier with the arrival/departure that later
occurred (or with nothing, if the vehicle never got there).

| Column | Type | Null | Notes |
|---|---|---|---|
| `id` | `long` | no | PK, generated |
| `routeId` | `string(60)` | yes | |
| `routeShortName` | `string(60)` | yes | looked up from the route at creation |
| `directionId` | `string(60)` | yes | |
| `stopId` | `string(60)` | yes | |
| `tripId` | `string(60)` | yes | |
| `arrivalDepartureTime` | `timestamp` | yes | the actual time; null when no arrival/departure was matched |
| `predictedTime` | `timestamp` | yes | the time that was predicted |
| `predictionReadTime` | `timestamp` | yes | when the prediction was sampled |
| `predictionAccuracyMsecs` | `int` | no | DATA-185 |
| `predictionSource` | `string(60)` | yes | label of the predictor being measured (for example the internal generator, or an external feed being compared) |
| `vehicleId` | `string(60)` | yes | |
| `affectedByWaitStop` | `bool` | yes | null when the source does not say |

Not persisted: `predictionAlgorithm` (kept in memory only; the column is
commented out in the entity).

**[DATA-185]** (Extended) `predictionAccuracyMsecs` MUST be
`arrivalDepartureTime − predictedTime` in milliseconds, narrowed to 32 bits:
**positive = the vehicle arrived later than predicted**, negative = earlier.
When `arrivalDepartureTime` is null it is **0**.
*Source: `PredictionAccuracy.java` constructor.*

> **Quirk** — A missed prediction (no matching arrival) is therefore stored
> with accuracy 0, indistinguishable by that column from a perfect one;
> queries must also test `arrivalDepartureTime IS NOT NULL`.

**[DATA-186]** (Extended) The prediction length (how far ahead the prediction
was) is derived, not stored: `predictedTime − predictionReadTime` in
milliseconds. It can be negative. Reports bucket accuracy by this value
computed in SQL.
*Source: `PredictionAccuracy.java` `getPredictionLengthMsecs()`. Tests: `PredictionAccuracyTest`.*

**[DATA-187]** (Extended) Creating a `PredictionAccuracy` requires the route to
exist in the live configuration (to read its short name); an unknown
`routeId` is a failure, not a row with a null short name.
*Source: `PredictionAccuracy.java` constructor.*

**[DATA-188]** (Extended) Equality compares `id`, all columns and the
transient `predictionAlgorithm`. Text form:
`PredictionAccuracy [routeId=… routeShortName=…, directionId=…, stopId=…, tripId=…, arrivalDepartureTime=…, predictedTime=…, predictionReadTime=…, predictionLengthMsecs=…, predictionAccuracyMsecs=…, predictionSource=…, predictionAlgorithm=…, vehicleId=…, affectedByWaitStop=…]`
(there is no comma after `routeId`).
*Source: `PredictionAccuracy.java` `equals()`, `toString()`.*

How rows are produced is specified in
`09-travel-times-and-prediction-accuracy.md`.

### 3.19 PredictionEvent

Table `PredictionEvents` — runtime; primary key `(time, vehicleId, eventType)`;
index `PredictionEventsTimeIndex` on `(time)`. A diagnostic log of notable
things that happened while predicting.

| Column | Type | Null | Notes |
|---|---|---|---|
| `time` | `timestamp` | no | PK; system time of the event |
| `vehicleId` | `string(60)` | no | PK |
| `eventType` | `string(60)` | no | PK; free text, see DATA-190 |
| `avlTime` | `timestamp` | yes | GPS time of the vehicle's AVL report |
| `description` | `string(500)` | yes | truncated to 500 characters |
| `lat`, `lon` | `double` | yes | embedded `Location` of the vehicle |
| `routeId`, `routeShortName`, `blockId`, `serviceId`, `tripId`, `stopId` | `string(60)` each | yes | context from the vehicle's match; all null when there is no match |
| `arrivalstopid` | `string(60)` | yes | (lower-case name) destination stop of the travel time concerned |
| `departurestopid` | `string(60)` | yes | (lower-case name) origin stop |
| `referenceVehicleId` | `string(60)` | yes | the other vehicle whose travel time was used |
| `arrivalTime` | `timestamp` | yes | |
| `departureTime` | `timestamp` | yes | |

**[DATA-190]** (Extended) `eventType` is free text, not an enumeration, so
new types need no schema change. The built-in values are exactly:

| Constant | Stored text |
|---|---|
| `PREDICTION_VARIATION` | `Prediction variation` |
| `TRAVELTIME_EXCEPTION` | `Travel time exception` |

*Source: `PredictionEvent.java` constants; used by `core/predictiongenerator/**` and `core/PredictionGenerator.java`.*

**[DATA-191]** (Extended) Creating a prediction event MUST (1) truncate the
description to its first 500 characters, (2) write the event's text form to
the log at info level, and (3) queue the row for the asynchronous database
writer. The convenience form takes an AVL report and an optional match and
fills `time` with the Core's current system time, `avlTime`, `vehicleId` and
location from the report, and the six context IDs from the match.
*Source: `PredictionEvent.java` `create()` (both overloads).*

> **Quirk** — A null description fails (it is measured before being
> truncated). The same holds for `VehicleEvent` and for the message of a
> `MonitoringEvent`.

### 3.20 PredictionForStopPath

Table `StopPathPredictions` — runtime; primary key `id` (generated); index
`StopPathPredictionTimeIndex` on `(tripId, stopPathIndex)`. One row records a
predicted travel time or dwell time for one stop path of one trip, so
alternative algorithms can be compared afterwards.

| Column | Type | Null | Notes |
|---|---|---|---|
| `id` | `long` | no | PK, generated |
| `creationTime` | `timestamp` | yes | when the prediction was made |
| `predictionTime` | `double` | yes | the predicted **duration in milliseconds** (not a clock time, despite the name) |
| `tripId` | `string(60)` | yes | |
| `startTime` | `int` | yes | null, except on the rows that the frequency historical-average generator writes, where it is the time bucket of PRED-150 (`08-prediction-generation.md`), not the trip's start time |
| `algorithm` | `string` (255) | yes | free-text name of the predicting algorithm |
| `stopPathIndex` | `int` | yes | |
| `vehicleId` | `string` (255) | yes | |
| `travelTime` | `bool` | no | true = travel time for the path; false = dwell time at its stop |

**[DATA-195]** (Extended) `getPredictionForStopPathFromDB(beginTime, endTime, algorithm, tripId, stopPathIndex)`
returns rows matching every supplied criterion: `algorithm` equal (ignored
when null or empty), `tripId` equal, `stopPathIndex` equal,
`creationTime > beginTime`, `creationTime < endTime` (both exclusive). Any
criterion that is null is skipped; with none, all rows are returned. Order is
unspecified; errors propagate.
*Source: `PredictionForStopPath.java` `getPredictionForStopPathFromDB()`.*

> **Quirk** — This helper never closes the session it opens.

**[DATA-196]** (Extended) Equality compares `id` and all columns. A
default-constructed value has `travelTime = true` and every other field null.
*Source: `PredictionForStopPath.java`. Tests: `PredictionForStopPathTest`.*

### 3.21 Headway

Table `Headway` (singular) — runtime; primary key `id` (generated); index
`HeadwayIndex` on `(creationTime)`. A headway is the time gap between two
consecutive vehicles at the same stop.

| Column | Type | Null | Notes |
|---|---|---|---|
| `id` | `long` | no | PK, generated |
| `configRev` | `int` | no | live configuration revision |
| `headway` | `double` | no | the gap in **milliseconds** |
| `average` | `double` | no | mean headway over the vehicles considered; 0 until computed |
| `variance` | `double` | no | 0 until computed |
| `coefficientOfVariation` | `double` | no | 0 until computed |
| `numVehicles` | `int` | no | number of vehicles in the statistics; 0 until computed |
| `creationTime` | `timestamp` | yes | |
| `vehicleId` | `string(60)` | yes | the later (following) vehicle |
| `otherVehicleId` | `string(60)` | yes | the earlier (leading) vehicle |
| `stopId` | `string(60)` | yes | |
| `tripId` | `string(60)` | yes | |
| `routeId` | `string(60)` | yes | |
| `firstDeparture` | `timestamp` | yes | time of the event of `vehicleId` (the following vehicle) at the stop; an arrival time with the arrival generator (ARRDEP-123) |
| `secondDeparture` | `timestamp` | yes | time of the event of `otherVehicleId` (the leading vehicle) at the stop |

**[DATA-200]** (Extended) A new headway has the given gap, times and IDs, the
live `configRev`, and zero for `average`, `variance`,
`coefficientOfVariation` and `numVehicles`; ARRDEP-124 says how those four are
filled in later by the headway generator before the row is stored
(`07-arrivals-departures-headways-holding.md`). All fields are mutable.
*Source: `Headway.java` constructor and setters.*

**[DATA-201]** (Extended) Headway equality compares only `headway`,
`vehicleId`, `otherVehicleId`, `stopId`, `tripId` and `routeId`. It ignores
the statistics, all three timestamps, `configRev` and `id`.
*Source: `Headway.java` `equals()`. Tests: `HeadwayTest`.*

### 3.22 HoldingTime

Table `HoldingTimes` — runtime; primary key `id` (generated); index
`HoldingTimeIndex` on `(creationTime)`. A holding time is a recommendation
that a vehicle wait at a control stop until a given clock time to even out
headways.

| Column | Type | Null | Notes |
|---|---|---|---|
| `id` | `long` | no | PK, generated |
| `configRev` | `int` | no | live configuration revision |
| `holdingTime` | `timestamp` | yes | the clock time until which the vehicle should hold |
| `creationTime` | `timestamp` | yes | |
| `vehicleId`, `stopId`, `tripId`, `routeId` | `string(60)` each | yes | |
| `arrivalTime` | `timestamp` | yes | the vehicle's arrival (or predicted arrival) at the stop |
| `arrivalPredictionUsed` | `bool` | no | computed from a predicted arrival of this vehicle |
| `arrivalUsed` | `bool` | no | computed from an actual arrival |
| `hasD1` | `bool` | no | a departure of the preceding vehicle was available as input |
| `numberPredictionsUsed` | `int` | no | number of following-vehicle predictions available to the calculation (ARRDEP-153) |

**[DATA-205]** (Extended) `getTimeToLeave(currentTime)` MUST return
`currentTime` when it is strictly after `holdingTime`, otherwise
`holdingTime`. `leaveStop(currentTime)` MUST be true exactly when
`holdingTime` is strictly before `currentTime`.
*Source: `HoldingTime.java` `getTimeToLeave()`, `leaveStop()`. Tests: `HoldingTimeTest`.*

**[DATA-206]** (Extended) A holding time can be copied with a replacement
`holdingTime`; every other field, including `creationTime`, is copied and
`configRev` is re-read from the live configuration.
*Source: `HoldingTime.java` constructor `HoldingTime(HoldingTime, Date)`.*

**[DATA-207]** (Extended) Holding-time equality compares `configRev`,
`holdingTime`, `creationTime`, `vehicleId`, `stopId`, `tripId`, `routeId`,
`arrivalTime`, `arrivalPredictionUsed` and `arrivalUsed`. It ignores `id`,
`hasD1` and `numberPredictionsUsed`.
*Source: `HoldingTime.java` `equals()`. Tests: `HoldingTimeTest`.*

### 3.23 MonitoringEvent

Table `MonitoringEvents` — runtime; primary key `(time, type)`; index
`MonitoringEventsTimeIndex` on `(time)`. One row is written at each evaluation
of a system health monitor that is triggered, or whose stored `wasTriggered`
state is true (OPS-007 step 5 in `14-operations-and-tooling.md`).

| Column | Type | Null | Notes |
|---|---|---|---|
| `time` | `timestamp` | no | PK; when the monitor was evaluated |
| `type` | `string(40)` | no | PK; name of the monitor, for example `System CPU` |
| `triggered` | `bool` | no | the monitor's state: true = in alarm |
| `message` | `string(512)` | yes | human-readable explanation |
| `value` | `double` | no | the measured value |

**[DATA-210]** (Extended) Creating a monitoring event MUST truncate `message`
to its first 512 characters, replace a `NaN` `value` with **0.0** (MySQL
rejects NaN), and queue the row for the asynchronous database writer. Unlike
vehicle and prediction events it is not written to the log by the entity.
*Source: `MonitoringEvent.java` constructor, `create()`. Tests: `MonitoringEventTest`.*

**[DATA-211]** (Extended) Monitoring-event equality compares all five fields.
*Source: `MonitoringEvent.java` `equals()`.*

**[DATA-212]** (Legacy) `getMonitoringEvents(agencyId, beginTime, endTime, clause)`
is intended to return events with `beginTime <= time < endTime`, with `clause`
appended verbatim.
*Source: `MonitoringEvent.java` `getMonitoringEvents()`.*

> **Quirk** — The query text names the entity `MonitorEvent`, which does not
> exist, so every call fails when the query is built. The helper has no
> callers. Do not port the bug; port the intent only if a caller appears.

### 3.24 VehicleEvent

Table `VehicleEvents` — runtime; primary key `(time, vehicleId, eventType)`;
index `VehicleEventsTimeIndex` on `(time)`. A log of significant changes in a
vehicle's status, chiefly why it became predictable or unpredictable.
`eventType` is part of the key because several events for one vehicle can
share a timestamp.

| Column | Type | Null | Notes |
|---|---|---|---|
| `time` | `timestamp` | no | PK; system time of the event |
| `vehicleId` | `string(60)` | no | PK |
| `eventType` | `string(60)` | no | PK; free text, DATA-215 |
| `avlTime` | `timestamp` | yes | GPS time of the vehicle's AVL report; joins to `AvlReports` |
| `description` | `string(500)` | yes | truncated to 500 characters |
| `predictable` | `bool` | no | the vehicle's state after the event |
| `becameUnpredictable` | `bool` | no | true when this event moved the vehicle from predictable to unpredictable |
| `supervisor` | `string(60)` | yes | login of the person who caused the event, if any |
| `lat`, `lon` | `double` | yes | embedded `Location` of the vehicle |
| `routeId`, `routeShortName`, `blockId`, `serviceId`, `tripId`, `stopId` | `string(60)` each | yes | context from the vehicle's match; all null when there is no match |

**[DATA-215]** (Core) `eventType` is free text. The built-in values are
exactly the following (stored text is case- and space-sensitive; reports
filter on it):

| Constant | Stored text | Raised by (section) |
|---|---|---|
| `PREDICTABLE` | `Predictable` | `06-matching.md` |
| `TIMEOUT` | `Timeout` | `06-matching.md` (timeouts) |
| `NO_MATCH` | `No match` | `06-matching.md` |
| `NO_PROGRESS` | `No progress` | `06-matching.md` |
| `DELAYED` | `Delayed` | `06-matching.md` |
| `END_OF_BLOCK` | `End of block` | `06-matching.md` |
| `LEFT_TERMINAL_EARLY` | `Left terminal early` | `07-arrivals-departures-headways-holding.md` |
| `LEFT_TERMINAL_LATE` | `Left terminal late` | `07-arrivals-departures-headways-holding.md` |
| `NOT_LEAVING_TERMINAL` | `Not leaving terminal` | `06-matching.md` |
| `ASSIGNMENT_GRABBED` | `Assignment Grabbed` | `06-matching.md` |
| `ASSIGNMENT_CHANGED` | `Assignment Changed` | `06-matching.md` |
| `AVL_CONFLICT` | `AVL Conflict` | `06-matching.md` |
| `PREDICTION_VARIATION` | `Prediction variation` | `08-prediction-generation.md` |
| none | the literal text given in IPC-152 | `10-service-interfaces.md` (`setVehicleUnpredictable`) |

*Source: `VehicleEvent.java` constants; `ipc/servers/CommandsServer.java` `setVehicleUnpredictable()` for the last row.*

**[DATA-216]** (Core) Creating a vehicle event MUST (1) truncate the
description to its first 500 characters, (2) write the text form to the log
at info level, and (3) queue the row for the asynchronous database writer.
The convenience form takes an AVL report and an optional temporal match and
fills: `time` = the Core's current system time; `avlTime`, `vehicleId` and
location from the report; `routeId`, `routeShortName` (DATA-085), `tripId`
from the match's trip, `blockId` and `serviceId` from its block, `stopId`
from its stop path — all six null when the match is absent.
*Source: `VehicleEvent.java` `create()` (both overloads).*

> **Quirk** — Two events of the same type for the same vehicle within the
> same millisecond collide on the primary key and one insert fails.

**[DATA-217]** (Core) `getVehicleEvents(agencyId, beginTime, endTime, clause)`
returns events with `beginTime <= time < endTime`, `clause` appended verbatim;
order unspecified; database error → logged, "no value".
*Source: `VehicleEvent.java` `getVehicleEvents()`.*

**[DATA-218]** (Extended) Vehicle-event equality compares all fields. Text
form:
`VehicleEvent [time=…, rShortName=…, stopId=…, vehicleId=…, eventType="…", description="…", location=…, blockId=…, serviceId=…, tripId=…, routeId=…, predictable=…, becameUnpredictable=…, avlTime=…, supervisor=…]`
with both times formatted as date-time with milliseconds
(`03-utilities.md`, UTIL-078).
*Source: `VehicleEvent.java` `equals()`, `toString()`.*

### 3.25 VehicleConfig

Table `VehicleConfigs` — runtime (not revisioned); primary key `id`.

| Column | Type | Null | Notes |
|---|---|---|---|
| `id` | `string(60)` | no | PK; the vehicle ID |
| `type` | `int` | yes | GTFS route-type code of the vehicle (0 tram, 1 subway, 2 rail, 3 bus, 4 ferry, 5 cable car, 6 gondola, 7 funicular) |
| `description` | `string` (255) | yes | |
| `trackerId` | `string(60)` | yes | ID of the GPS tracker (IMEI, phone number) when the feed reports that instead of a vehicle ID |
| `capacity` | `int` | yes | typical passenger capacity |
| `crushCapacity` | `int` | yes | absolute maximum passengers |
| `nonPassengerVehicle` | `bool` | yes | true for non-revenue vehicles |

**[DATA-220]** (Core) The first time the Core processes a report that is not for
a schedule-based vehicle and whose vehicle ID has no `VehicleConfigs` row, it
MUST create one with that `id` and every other column null (MATCH-388). The Core never updates or deletes these rows; the other columns are
filled in by an administrator directly in the database. (The in-memory cache
and its refresh are in `06-matching.md`, "Vehicle state registry and vehicle
data cache".)
*Source: `VehicleConfig.java` constructor; `core/dataCache/VehicleDataCache.java` `cacheVehicleConfig()`.*

**[DATA-221]** (Core) `getVehicleConfigs(session)` returns every row, order
unspecified; errors propagate.
*Source: `VehicleConfig.java` `getVehicleConfigs()`.*

### 3.26 VehicleState (persisted)

Table `VehicleStates` — runtime; primary key `(vehicleId, avlTime)`; index
`VehicleStateAvlTimeIndex` on `(avlTime)`. This is a per-report summary of
the much larger in-memory vehicle state (`06-matching.md`); joined to
`AvlReports` on the same key it gives the historical context of each report.

| Column | Type | Null | Notes |
|---|---|---|---|
| `vehicleId` | `string(60)` | no | PK; truncated to 60 characters |
| `avlTime` | `timestamp` | no | PK; GPS time of the report |
| `blockId` | `string(60)` | yes | not truncated |
| `tripId` | `string(60)` | yes | truncated to 60 |
| `tripShortName` | `string(60)` | yes | truncated to 60 |
| `routeId` | `string(60)` | yes | not truncated |
| `routeShortName` | `string(80)` | yes | truncated to 80 |
| `schedAdhMsec` | `int` | yes | real-time schedule adherence in ms; **positive = early, negative = late**; null when unknown |
| `schedAdh` | `string(50)` | yes | the same as text, truncated to 50, for example an elapsed-time string followed by ` (early)`, ` (ontime)` or ` (late)` (`06-matching.md`, "TemporalDifference") |
| `schedAdhWithinBounds` | `bool` | yes | adherence is inside the allowed early/late limits; null when unknown |
| `isDelayed` | `bool` | yes | |
| `isLayover` | `bool` | yes | the stop path that the vehicle is matched to ends at a layover stop (MATCH-152); false with no match or on a block without a schedule |
| `isPredictable` | `bool` | yes | |
| `isWaitStop` | `bool` | yes | the stop path that the vehicle is matched to ends at a wait stop (MATCH-152), whether or not the vehicle has reached the stop; false with no match |
| `isForSchedBasedPreds` | `bool` | yes | the "vehicle" is a schedule-based placeholder |

**[DATA-225]** (Core) One `VehicleStates` row MUST be queued for writing when
the processing of an AVL report reaches step 7 of MATCH-011
(`06-matching.md`). A report that names a lead vehicle (step 2 there) and a
report that is only cached (MATCH-002) do not reach it and give no row. The row
is built from the in-memory state at that moment as tabulated above: block, trip and route values are null when the
vehicle has no block or trip; the three adherence columns are null when the
vehicle has no real-time schedule adherence.
*Source: `VehicleState.java` constructor; `core/AvlProcessor.java` (end of report processing).*

**[DATA-226]** (Core) Strings are truncated as tabulated so that an over-long
value never fails the insert. `blockId` and `routeId` are not truncated.
*Source: `VehicleState.java` `truncate()`.*

**[DATA-227]** (Extended) Equality compares every column except
`tripShortName`.
*Source: `VehicleState.java` `equals()`. Tests: `VehicleStateTest`.*

### 3.27 DbTest

Table `DbTest` — a single non-null `int` column `id` (primary key). It
holds no data of value.

**[DATA-230]** (Extended) The database monitor (OPS-026 in
`14-operations-and-tooling.md`) uses three operations on this table: write a row with a given `id` in its own transaction (rolled back and
re-raised on failure), read all rows, and delete all rows returning the
count. Each opens and closes its own connection, logs failures and re-raises
them.
*Source: `DbTest.java` `write()`, `readAll()`, `deleteAll()`.*

### 3.28 Web tables: `ApiKeys` and `WebAgencies`

These two tables are not per-agency data. They live in one shared "web"
database that the REST API and web UI read to authorise callers and to find
each agency's Core and database. The schema generator emits them as a
separate DDL file.

`ApiKeys` — primary key `applicationName`.

| Column | Type | Null | Notes |
|---|---|---|---|
| `applicationName` | `string(80)` | no | PK |
| `applicationKey` | `string(20)` | yes | the key callers present |
| `applicationUrl` | `string(80)` | yes | |
| `email` | `string(80)` | yes | |
| `phone` | `string(80)` | yes | |
| `description` | `string(1000)` | yes | |

`WebAgencies` — primary key `agencyId`.

| Column | Type | Null | Notes |
|---|---|---|---|
| `agencyId` | `string(60)` | no | PK |
| `hostName` | `string(120)` | yes | host on which the agency's Core serves its remote interface |
| `active` | `bool` | no | whether the web UI shows the agency in its page frame and navigation; the REST API ignores it (`11-rest-api.md`) |
| `dbName` | `string(60)` | yes | name of the agency's database |
| `dbType` | `string(60)` | yes | JDBC sub-protocol: `postgresql` or `mysql` |
| `dbHost` | `string(120)` | yes | database host, optionally `host:port` |
| `dbUserName` | `string(60)` | yes | |
| `dbEncryptedPassword` | `string(60)` | yes | database password, encrypted (DATA-242) |

**[DATA-240]** (Core) `ApiKeys` supports three operations: read all keys
(order unspecified), insert one key in its own transaction, delete one key in
its own transaction. Nothing in the entity enforces uniqueness of
`applicationKey`; only `applicationName` is unique. Key generation, caching
and validation are specified in `11-rest-api.md`.
*Source: `webstructs/ApiKey.java` `getApiKeys()`, `storeApiKey()`, `deleteApiKey()`.*

**[DATA-241]** (Core) `WebAgencies` rows are read into a process-wide cache
keyed by `agencyId`:

- `getCachedWebAgency(agencyId, rereadIfOlderThanMsecs)` re-reads the whole
  table when the cache is empty or older than the given age, then looks the
  agency up. If it is absent and the given age exceeds 1 minute, it re-reads
  again provided the cache is older than **1 minute** (so a newly added
  agency is found without hammering the database), and logs an error if
  still absent. Returns "no value" when not found.
- `getCachedWebAgency(agencyId)` never forces a re-read for age (the age is
  the maximum 32-bit integer in ms, about 24.8 days) but still applies the
  1-minute rule for a missing agency.
- `getCachedOrderedListOfWebAgencies()` re-reads when the cache is older than
  **5 minutes** and returns all agencies sorted by agency name (plain string
  comparison; a missing name sorts as the empty string). The sorted list is a
  second cache: it is built on the first call and rebuilt only by a call of
  this function that itself performed the 5-minute re-read. A re-read
  triggered by `getCachedWebAgency` (for example the 1-minute rule finding a
  new agency) refreshes the keyed cache and resets its age but does not
  rebuild the sorted list, which therefore keeps returning the old agencies
  until a further 5 minutes have passed.

The table is read from the database named by `transitclock.db.dbName`.
*Source: `webstructs/WebAgency.java` `getCachedWebAgency()`, `getCachedOrderedListOfWebAgencies()`, `updateCacheIfShould()`.*

**[DATA-242]** (Core) The database password is stored encrypted with a
symmetric password-based cipher keyed by the configuration parameter
`transitclock.db.encryptionPassword`, and decrypted on read by
`getDbPassword()`. A port that shares the `WebAgencies` table with the Java
web UI MUST use the same cipher and text encoding (Jasypt
`BasicTextEncryptor`); a port with its own web database may choose any
scheme, or better, keep credentials out of the database.
*Source: `webstructs/WebAgency.java` constructor, `getDbPassword()`; `utils/Encryption.java`.*

The cipher parameters are: algorithm PBEWithMD5AndDES, 1000 key-derivation
iterations, a random 8-byte salt placed before the ciphertext, and Base64 text
output. (Confirmed: text encrypted by the Java class was decrypted with these
parameters and no Jasypt.) Because the salt is random, encrypting the same
password twice gives different text; test compatibility by decrypting.

> **Security note** — A reimplementation SHOULD refuse to run without an
> explicit value of `transitclock.db.encryptionPassword`.

**[DATA-243]** (Extended) The agency's display name is not stored in
`WebAgencies`. It is fetched from the agency's Core over the remote interface
(first GTFS agency's name) and cached with the row; if the Core cannot be
reached the `agencyId` is used as the name, and that fallback is cached too.
Both last until the agency list is next re-read (`13-web-ui-and-reports.md`,
WEB-015 and WEB-016).
*Source: `webstructs/WebAgency.java` `getAgency()`, `getAgencyName()`.*

**[DATA-244]** (Extended) A command-line entry point creates a `WebAgencies`
row from seven positional arguments — `agencyId hostName dbName dbType dbHost
dbUserName dbPassword` — with `active = true`, storing it in the database
named by `transitclock.db.dbName`, or `web` when that parameter is unset
(OPS-073). See `14-operations-and-tooling.md`, "CreateWebAgency".
*Source: `webstructs/WebAgency.java` `main()`.*

> **Quirk** — The argument check accepts six arguments and then reads the
> seventh, failing with an index error instead of the usage message.

### 3.29 Generic SQL queries and named queries

Reports run hand-written SQL against an agency's database without the
object-relational mapper. The mechanism is in scope here; the SQL of each
report is in `13-web-ui-and-reports.md`.

**[DATA-250]** (Core) A generic query connects with plain JDBC to
`jdbc:<dbType>://<dbHost>/<dbName>` using the user name and (decrypted)
password. The connection details come either from explicit arguments or from
the `WebAgencies` row for an agency ID, read through the cache with a maximum
age of **1 hour** (DATA-241).
*Source: `db/GenericQuery.java` constructors, `getConnection()`.*

**[DATA-251]** (Core) Running a query MUST: prepare the SQL; bind
parameters; execute; report each result column once, in order, as (label,
SQL type code); signal "columns done"; then report each row as an ordered
list of column values; and count the rows. Statement resources are released
even on failure; SQL errors propagate to the caller.
*Source: `db/GenericQuery.java` `doQuery()`, `addColumn()`, `doneWithColumns()`, `addRow()`.*

> **Quirk** — Only parameters that are date-time values are bound (as SQL
> timestamps, at their 1-based position). A parameter of any other type is
> silently skipped, leaving its placeholder unbound, so the query fails at
> execution. All current callers pass only dates or no parameters. A port
> MUST bind every parameter.

> **Quirk** — The connection is held in a process-wide static field that is
> overwritten by every new query object and never closed: concurrent reports
> for different agencies can run on each other's connection, and connections
> leak. A port MUST use a per-agency connection pool.

**[DATA-252]** (Core) The CSV form of a generic query produces text as
follows: a header line of the column labels joined by `,`; then one line per
row with values joined by `,`. A null value is written as nothing; a string
value is CSV-escaped (wrapped in double quotes, with embedded double quotes
doubled, when it contains a comma, double quote, carriage return or line
feed); any other value is written in its default text form. Every line,
including the last, ends with a line feed (`\n`). Column labels are not
escaped.
*Source: `db/GenericCsvQuery.java` `addColumn()`, `doneWithColumns()`, `addRow()`, `getCsvString()`.*

**[DATA-253]** (Legacy) Three named queries are defined for the embedded
HSQLDB database and are used only by the trace-playback test harness
(`15-end-to-end-acceptance.md`):

- `create_prediction_accuracy(:start, :end)` — inserts into
  `PredictionAccuracy` one row for every `Predictions` row with
  `creationTime BETWEEN :start AND :end` joined to an `ArrivalsDepartures`
  row with the same `gtfsStopSeq`, `tripId`, `vehicleId` and `isArrival` and
  with `prediction.avlTime <= arrivalDeparture.avlTime`. Values:
  `arrivalDepartureTime` = the event time; `predictedTime` = the prediction
  time; `predictionReadTime` = the prediction's `avlTime`;
  `predictionSource` = the literal `Transitime`;
  `predictionAccuracyMsecs` = `predictedTime − arrivalDepartureTime` in ms;
  `affectedByWaitStop`, `routeId`, `stopId`, `tripId` and `vehicleId` copied
  from the prediction row; `directionId` and `routeShortName` copied from the
  arrival/departure row. No other column is set (`id` included).
- `get_prediction_accuracy_within_length(:minPredLength, :maxPredLength)` —
  `predictionAccuracyMsecs / 1000` (integer division) for rows whose
  prediction length in whole seconds (`predictedTime − predictionReadTime`)
  is between the bounds inclusive, ascending.
- `scaled_prediction_error` — for every row, `predictionAccuracyMsecs` and
  the prediction length in ms.

*Source: `named_queries.hbm.xml`.*

> **Quirk** — The named insert computes accuracy as predicted − actual, the
> **opposite sign** to DATA-185 (actual − predicted). It labels its rows
> `Transitime`, whereas the rows the Core itself writes carry the source
> `TransitClock` (`09-travel-times-and-prediction-accuracy.md`). It also
> assumes each trip is run once by a vehicle in the data set and does not
> supply `id`, so it works only where the database assigns the ID (not in a
> schema generated by the current mapper, DATA-006). It is test tooling; do
> not treat its sign or its source label as the definition.

### 3.30 Database dialects and the checked-in DDL

**[DATA-260]** (Core) The schema is defined by the entity declarations in
this section, not by SQL files. The Java system generates DDL from the
entities for four dialects: PostgreSQL, MySQL, Oracle and HSQLDB (the last
used in memory for tests and by default,
`transitclock.hibernate.configFile` = `hsql_hibernate.cfg.xml`, where the
schema is created or extended automatically at start-up). A port MUST
support PostgreSQL. MySQL support is (Extended); Oracle and HSQLDB are
(Legacy) — a Go port would use SQLite or a PostgreSQL container for tests.
*Source: `applications/SchemaGenerator.java`; `db/hibernate/AnnotatedClassesList.java`; `hsql_hibernate.cfg.xml`.*

**[DATA-261]** (Core) The complete list of persisted entity types is the 34
registered classes: `ActiveRevisions`, `Agency`, `Arrival`, `AvlReport`,
`Block`, `Calendar`, `CalendarDate`, `ConfigRevision`, `DbTest`,
`Prediction`, `Departure`, `FareAttribute`, `FareRule`, `Frequency`, `Match`,
`MonitoringEvent`, `PredictionAccuracy`, `Route`, `Stop`, `StopPath`,
`Transfer`, `TravelTimesForStopPath`, `PredictionForStopPath`,
`TravelTimesForTrip`, `Trip`, `TripPattern`, `VehicleEvent`,
`PredictionEvent`, `VehicleConfig`, `VehicleState`, `HoldingTime`, `Headway`,
and for the web database `ApiKey`, `WebAgency`. (`Arrival` and `Departure`
share the `ArrivalsDepartures` table through their common base.) Together
with the collection and join tables of DATA-008 these produce 36 tables in an
agency database plus 2 in the web database. (All 34 classes are registered
with every database connection, so when the Java system creates or extends
a schema automatically it creates all 38 tables in whichever database it is
connected to; the split into two DDL files is by package.)
*Source: `db/hibernate/AnnotatedClassesList.java`.*

**[DATA-262]** (Core) Dialect differences a port must handle when it supports
more than PostgreSQL:

| Concern | PostgreSQL | MySQL | Notes |
|---|---|---|---|
| Timestamp precision | microseconds natively (`timestamp`, `timestamp(6)`) | the column MUST have a fractional-second precision of at least 3: `datetime(3)` in the checked-in DDL, `datetime(6)` when the schema is generated by the mapper version in the build. A plain `datetime` drops the milliseconds | millisecond precision is required (DATA-151) |
| `NaN` in floating columns | accepted | rejected | hence DATA-210 and the NaN→null rule of DATA-130 |
| Boolean | `boolean` | `bit` | |
| Binary columns | `bytea` | `blob` / `mediumblob` | DATA-007 |
| Generated IDs | database sequences | one-row tables emulating sequences (current mapper); `auto_increment` columns (checked-in DDL) | DATA-006 |
| Identifier case | folded to lower case | table names case-sensitive on Linux | DATA-002 |
| Null ordering in `ORDER BY` | nulls last (ascending) | nulls first | affects DATA-052 |

*Source: checked-in DDL files (`datetime(3)`); `applications/SchemaGenerator.java` `ImprovedMySQLDialect` (now an empty subclass of the stock MySQL dialect, whose Javadoc records that it used to register `datetime(3)`); Hibernate 6.5.3 `MySQLDialect.columnType()` (`datetime($p)`) and `Dialect.getDefaultTimestampPrecision()` (6), read from the jar; `MonitoringEvent.java` comment.*

**[DATA-263]** (Legacy) Six DDL files are checked in under
`transitclock/src/main/resources/` (`ddl_{postgres,mysql,oracle}_org_transitime_db_{structs,webstructs}.sql`).
They were generated by an old version of the system and MUST NOT be used as
the schema definition. Compared with the current entities, the PostgreSQL
file differs as follows:

| Difference | Detail |
|---|---|
| Table in DDL with no entity | `MeasuredArrivalTimes` (`time`, `stopId` PK; `directionId`, `headsign(60)`, `routeId`, `routeShortName`; index `MeasuredArrivalTimesIndex`). No class maps it and nothing reads or writes it. Do not create it. |
| Entity with no table in DDL | `PredictionEvents` (3.19) and its index are absent from all three dialect files. |
| Old file names | The files are named for the former package `org.transitime`; the schema generator now writes `ddl_<dialect>_org_transitclock_db_structs.sql`. |
| Generated-ID strategy | The PostgreSQL and Oracle files define one shared `hibernate_sequence`; the MySQL file declares the eight generated `id` columns `auto_increment` and defines no sequence table. The current mapper version uses per-table sequences, or per-table one-row tables on MySQL (DATA-006). |
| Column of `TripPattern_to_Path_joinTable` | `TripPatterns_id` in all three dialect files; the entity's column is `trippattern_id`. The current system cannot write to a database created from the files (Quirk under DATA-070). |
| Type spellings and key order | See DATA-003 (type names) and DATA-002 (column order inside composite keys). |
| Foreign keys | Present on the join and collection tables without `ON DELETE CASCADE`, consistent with the entities (see the Quirk under DATA-038). |

The column names of every other table in the PostgreSQL files match the
persisted fields of the corresponding entity (checked mechanically, table by
table). The tables of this section were also compared with the database that the
current importer creates on PostgreSQL: every column, type and length agrees.
*Source: comparison of `ddl_postgres_org_transitime_db_structs.sql`, `ddl_postgres_org_transitime_db_webstructs.sql` with `db/structs/**`, `db/webstructs/**`.*

**[DATA-264]** (Core) Columns whose declared length looks accidental, which a
port sharing the database MUST nevertheless match and a port with its own
schema should tidy:

| Table.column | As declared | Comment |
|---|---|---|
| `Matches.serviceId` | `varchar(255)` | every other `serviceId` is 60 |
| `StopPathPredictions.vehicleId`, `.algorithm` | `varchar(255)` | no length declared |
| `VehicleConfigs.description` | `varchar(255)` | no length declared |
| `VehicleStates.routeShortName` | `varchar(80)` | 60 elsewhere (`Routes.shortName` itself is 255) |
| `AvlReports.passengerFullness` | `float` | the entity declares a length of 60 on this numeric column; it has no effect |
| `PredictionEvents.arrivalstopid`, `.departurestopid` | all lower case | every other column is camelCase |
| `Headway` | singular table name | other tables are plural |
| `PredictionAccuracy`, `ConfigRevision`, `ActiveRevisions`, `DbTest` | named after the class | no explicit table name |

*Source: the respective entity files.*

## 4. Configuration

The parameters below are read by the entities of this section. The
configuration mechanism itself (files, precedence, typing) is specified in
`02-configuration-and-runtime.md`.

| Parameter | Type, default, unit | Effect in this section |
|---|---|---|
| `transitclock.core.agencyId` | string, no default | Identifies the agency; default database name (DATA-001) and the agency whose revisions are read (DATA-011). |
| `transitclock.db.dbName` | string, default unset (then the agency ID is used) | Database that the convenience query helpers and the `WebAgencies` cache read (DATA-157, DATA-241). |
| `transitclock.db.encryptionPassword` | string, default a placeholder in `utils/Encryption.java` | Key for encrypting `WebAgencies.dbEncryptedPassword` (DATA-242). |
| `transitclock.hibernate.configFile` | string, default `hsql_hibernate.cfg.xml` | Selects the database dialect and connection settings (DATA-260); detail in `02-configuration-and-runtime.md`. |
| `transitclock.core.defaultBreakTimeSec` | int, default 0, seconds | Layover break time used when a stop path has none of its own (DATA-067). |
| `transitclock.core.beforeStopDistance` | double, default 50.0, metres | Returned by `StopPath.getBeforeStopDistance()` (DATA-068). |
| `transitclock.core.afterStopDistance` | double, default 50.0, metres | Returned by `StopPath.getAfterStopDistance()` (DATA-068). |
| `transitclock.core.allowableEarlyForLayoverSeconds` | int, default 3600, seconds | How long before a trip's start time the trip already counts as active (DATA-096). |
| `transitclock.core.exclusiveBlockAssignments` | bool, default true | Read by `Block.shouldBeExclusive()` (DATA-097); semantics in `06-matching.md`. |
| `transitclock.blockLoading.agressive` | bool, default false | (The name is misspelled in the code and must be spelled this way.) When true, all trips of all blocks are loaded at start-up instead of lazily (DATA-091, DATA-092). |
| `transitclock.avl.minSpeedForValidHeading` | double, default 1.5, m/s | Below this speed `AvlReport.getHeading()` reports the heading as unknown (DATA-135). |
| `transitclock.avl.maxSpeed` | double, default 31.3, m/s | Upper bound on speed in `AvlReport.validateData()` (DATA-136). |
| `transitclock.avl.minLatitude` | float, default 15.0, degrees | Lower latitude bound in `validateData()`. |
| `transitclock.avl.maxLatitude` | float, default 55.0, degrees | Upper latitude bound in `validateData()`. |
| `transitclock.avl.minLongitude` | float, default −135.0, degrees | Lower longitude bound in `validateData()`. |
| `transitclock.avl.maxLongitude` | float, default −60.0, degrees | Upper longitude bound in `validateData()`. |
| `transitclock.avl.unpredictableAssignmentsRegEx` | string, default empty | Assignment IDs fully matching this Java regular expression are treated as "no assignment" (DATA-133). |

The default latitude/longitude bounds cover North America only; an agency
elsewhere MUST change them or every AVL report is rejected.

## 5. Porting notes

### 5.1 Schema compatibility with the Java system

A Go Core can either **share** an agency database with the existing Java web
UI, REST API and SQL reports, or **own** a new schema. Decide once; the two
choices pull in opposite directions.

**To share a database, the port MUST keep identical:**

1. Every table and column name in this section, including the irregular ones
   (DATA-264), and their SQL types. The Java reports are hand-written SQL
   over these names (`13-web-ui-and-reports.md`).
2. Every primary key as a set of columns, including the composite keys of
   the runtime tables (the column order inside a key is free, DATA-002), and
   the indexes named in this section (reports depend on them for speed, not
   correctness).
3. The timestamp convention of DATA-005 (wall-clock time in the agency time
   zone, millisecond precision, no zone). Writing UTC into a database whose
   existing rows are local time silently shifts every report.
4. The `DTYPE` discriminator values `Arrival` / `Departure` alongside
   `isArrival` (DATA-150).
5. The text of every stored enumeration and event type: `HowSet` names
   (DATA-121), `AssignmentType` names (DATA-131), vehicle and prediction
   event types (DATA-215, DATA-190), calendar-date exception types.
6. The sign conventions: `predictionAccuracyMsecs` = actual − predicted
   (DATA-185); `schedAdhMsec` positive = early (3.26); scheduled − actual for
   arrival/departure adherence (DATA-154).
7. The ID-generation convention of DATA-006 if both systems insert into the
   same tables.
8. The revision discipline: configuration rows are never updated in place,
   except `Trips.travelTimes_id`, which a travel-time update repoints (TT-084 in
   `09-travel-times-and-prediction-accuracy.md`), and the `ConfigRevision`
   record, which a re-import of the same revision overwrites (GTFS-297); a new `configRev` or `travelTimesRev` is written in full and then
   `ActiveRevisions` is switched (3.2).
9. The two Java-serialized columns (DATA-007), **if** any Java process reads
   the configuration tables. The Java Core, GTFS importer and travel-time
   updater do. A search of the web UI and REST API modules found no read of
   the `Block` or travel-time tables: they obtain configuration, including
   travel-time objects, through the Core's remote interface, and report SQL
   touches only scalar columns. On that evidence `Blocks.routeIds` and
   `TravelTimesForStopPaths.travelTimesMsec` are read only by Java Core-side
   programs.
   So a Go Core that replaces the Java Core for an agency can write those two
   columns in any format it likes (or leave them empty and derive the values)
   as long as no Java Core, GTFS importer or travel-time updater is run
   against the same revision. Mixing a Java importer with a Go Core requires
   the Go Core to **read** Java serialization for those two columns (a
   `HashSet<String>` and an `ArrayList<Integer>`; both are simple enough to
   decode with a small purpose-built reader) — or, better, port the importer
   first.

**If the port owns its schema, it SHOULD change:**

- Timestamps to `timestamptz` (UTC instants). This removes the
  daylight-saving ambiguity noted under DATA-005.
- The two serialized columns to native types: `routeIds` as a text array or a
  child table; `travelTimesMsec` as an integer array (PostgreSQL `int4[]`) or
  JSON. Keep the 100 000-byte guard of DATA-122 only if the column type has a
  limit.
- `DTYPE` dropped; `Headway` renamed for consistency; accidental lengths of
  DATA-264 tidied.
- Foreign keys of the collection and join tables declared
  `ON DELETE CASCADE`, which removes the delete-ordering hazards of DATA-038,
  DATA-073 and DATA-098.
- Surrogate keys to identity columns.
- `MeasuredArrivalTimes` and the `PredictionAccuracy` named queries dropped.

### 5.2 Java idioms that do not carry over

- **Identity versus value.** Several operations compare objects by reference
  (`Block.getTripIndex`, `Trip.getIndexInBlock`, trip-pattern equality via
  the default `equals`). In Go, give `Trip` and `TripPattern` stable keys
  (`(configRev, tripId, startTime)`; `(configRev, id)`) and compare keys.
- **Lazy loading.** Blocks load their trips on first access through the
  mapper's proxy collections, guarded by a global lock (DATA-092). A port
  should load explicitly: either everything at start-up (what
  `transitclock.blockLoading.agressive` does, and affordable for most
  agencies) or per block on demand behind a per-block mutex and a flag that is
  set only when the load succeeds. The observable contract is only that `getTrips()` is complete and
  safe under concurrent callers.
- **Mutable entities shared across threads.** `Route`, `Trip`, `Block` and
  `Agency` cache derived values on first use without synchronisation in
  places. In Go compute them once when the configuration snapshot is built
  and treat the snapshot as immutable; replace the whole snapshot on a
  revision change.
- **"No value" conventions.** Java uses `null`, `NaN`, −1 and empty string in
  different places for "absent". This section states which for every field.
  In Go prefer pointer or `sql.Null*` types at the storage boundary and an
  explicit `ok` result in the API; convert `NaN` to SQL NULL on write
  (DATA-130, DATA-210) because MySQL rejects NaN.
- **Floats.** `speed`, `heading`, `passengerFullness`, `stopPathLength`,
  `distanceAlongSegment` and `distanceAlongStopPath` are 32-bit in storage.
  Keep them `float32` at the storage boundary so round trips compare equal;
  compute in `float64`.
- **Query helpers returning null on error.** Many helpers log a database
  error and return "no value", which callers often treat as "no rows". A
  port should return an error and let the caller decide.
- **String-built query fragments.** See the porting note under DATA-141.
- **String interning.** An optimisation only; see the note at the end of
  3.16.
- **Geometry.** All distances use the equirectangular formula of DATA-021
  with R = 6 371 000 m. Do not substitute a geodesic library: matching
  thresholds, stop-path lengths stored in the database and travel-time
  segment counts were all computed with this formula, and results must
  agree to within floating-point rounding.

### 5.3 Quirks a port should fix rather than reproduce

Listed for the owner's decision; each is described where it occurs.

| Where | Problem | Suggested resolution |
|---|---|---|
| DATA-038 | Collection rows `StopPath_locations` and `Trip_scheduledTimesList` are never deleted when a revision is deleted | Delete them first, or cascade |
| DATA-052 / DATA-053 | `atEnd()` tests a constant; route ordering for `route_order >= 1000` is not as documented; comparator is not a total order | Decide the intended ordering and implement a total order |
| DATA-056 | Boxed-integer reference comparison in `Route.equals` | Compare values |
| DATA-081 | Null headsign crashes trip construction | Null-safe truncation |
| DATA-157 | Inconsistent time-range boundaries; leaked sessions | One half-open convention, bound parameters |
| DATA-170 | `Match` construction fails without a block or without a match | Guard, or keep the precondition explicit |
| DATA-185 | Missed predictions stored with accuracy 0 | Store NULL accuracy, or keep and document |
| DATA-212 | `getMonitoringEvents` queries a non-existent entity | Fix or drop |
| DATA-216 | Same-millisecond vehicle events collide on the primary key | Surrogate key or sequence number in the key |
| DATA-242 | Encryption password has a default | Require it to be set; fail at start-up otherwise |
| DATA-251 | Shared static connection; non-date parameters not bound | Pooled connections, bind all parameters |
| DATA-253 | Named-query accuracy has the opposite sign | Drop |

## 6. Acceptance tests

Tests marked *existing test* are transcribed from
`transitclock/src/test/java/org/transitclock/db/`; paths below are relative
to that directory. Unless stated, floating-point comparisons use the
tolerance given in the test.

### 6.1 Geometry

#### AT-DATA-001 — Location equality and text form
- Covers: DATA-020, DATA-022
- Source: existing test `structs/LocationTest.java` (all methods)

| Given | Expect |
|---|---|
| `Location(37.5, −122.25)` vs `Location(37.5, −122.25)` | equal, equal hashes |
| vs `Location(37.6, −122.25)` | not equal |
| vs `Location(37.5, −122.26)` | not equal |
| text form of `Location(37.5, −122.25)` | `[37.50000, -122.25000]` |

#### AT-DATA-002 — Equirectangular distance
- Covers: DATA-021, DATA-023
- Source: derived

With R = 6371000.0, `toRadians(v) = v × 0.017453292519943295` and the order
of operations of DATA-021 (computed in IEEE doubles):

| a | b | Arithmetic | distance (m) |
|---|---|---|---|
| (0, 0) | (0, 0.001) | lon2 = 0.001 × 0.017453292519943295 = 1.7453292519943296e−5; x = (lon2 − 0) × cos(0) = 1.7453292519943296e−5; y = 0; sqrt(x × x + 0) × R | 111.19492664455875 |
| (0, 0) | (0.001, 0) | x = 0 × cos(8.726646259971648e−6) = 0; y = 1.7453292519943296e−5; × R | 111.19492664455875 |
| (37.5, −122.25) | (37.6, −122.20) | lat1 = 0.6544984694978736, lon1 = −2.133665010563068, lat2 = 0.6562437987498679, lon2 = −2.132792345937071; x = 0.0008726646259971105 × cos(0.6553711341238708) = 0.0008726646259971105 × 0.7928217937073552; y = 0.001745329251994332 | 11961.29567653563 |

Compare with a relative tolerance of 1e−12. `distance(a, a)` is exactly 0.
(The two-operation conversion `v × π / 180` gives 11961.295676536458 for the
third row: the difference this section warns about is in the 14th
significant digit, below this test's tolerance; it is caught by the recorded
scenarios of `15-end-to-end-acceptance.md`, subsection 6.19.)

#### AT-DATA-003 — Distance from a point to a vector and match distance
- Covers: DATA-024
- Source: derived

Vector `v` = (0, 0) → (0, 0.001), `len` = 111.19492664455875 m.

| p | d1 | d2 | v1 = ((len × len + d1 × d1) − d2 × d2) / (2 × len) | distance | matchDistance |
|---|---|---|---|---|---|
| (0.0005, 0.0005) (abeam the middle) | 78.62668666353396 | 78.62668666353396 | 55.597463322279374 (0 < v1 ≤ len) | sqrt(d1 × d1 − v1 × v1) = 55.59746332175011 | 55.597463322279374 |
| (0.0005, −0.0005) (behind the start) | 78.62668666353396 | 175.81461622456865 | −55.59746332016241 (≤ 0) | d1 = 78.62668666353396 | 0 |
| (0.0005, 0.0015) (beyond the end) | 175.81461622456865 | 78.62668666353396 | 166.7923899647212 (> len) | d2 = 78.62668666353396 | len = 111.19492664455875 |

Tolerance 1e−6 m. For a zero-length vector `(a, a)` and any `p`: distance =
`distance(p, a)`, matchDistance = 0.

#### AT-DATA-004 — Vector heading and angle
- Covers: DATA-025
- Source: existing test `structs/VectorTest.java` `headingForCardinalDirections()`, `angleForCardinalDirections()`; the 45-degree case is derived

| Vector from (0, 0) to | `heading()` (deg, tol 1e−6) | `angle()` (rad) |
|---|---|---|
| (0.001, 0) north | 0.0 | π/2 |
| (0, 0.001) east | 90.0 | 0 |
| (−0.001, 0) south | 180.0 | — |
| (0, −0.001) west | −90.0 | — |

Derived addition: to (0.001, 0.001), xLength = distance((0,0),(0,0.001)) =
111.19492664455875 and yLength = distance((0,0.001),(0.001,0.001)) =
111.19492664455875 (longitude equal, so only the latitude term), hence
heading = toDegrees(atan2(111.19492664455875, 111.19492664455875)) =
0.7853981633974483 × 57.29577951308232 = 45.0.

#### AT-DATA-005 — Sub-vectors
- Covers: DATA-026
- Source: existing test `structs/VectorTest.java` `beginningOfZeroLengthIsDegenerate()`, `beginningReturnsPrefixOfRequestedLength()`, `endReturnsSuffixStartingAtRequestedOffset()`, `middleExtractsInteriorSlice()`, `zeroLengthVectorBeginningIsSafe()`

Given `v` = (0, 0) → (0, 0.004) with length `L`:

| Operation | Then |
|---|---|
| `v.beginning(0)` | both end points equal `v.l1` (length 0) |
| `v.beginning(L/2).length()` | `L/2` |
| `v.end(d).length()` for 0 ≤ d ≤ L | `L − d` |
| `v.middle(0.25·L, 0.75·L).length()` | `0.5·L` |
| zero-length vector `(a, a)`: `beginning(100)` | `(a, a)` |

#### AT-DATA-006 — VectorWithHeading normalisation and headingOK
- Covers: DATA-027, DATA-028
- Source: existing test `structs/VectorWithHeadingTest.java` (all methods); last four rows derived from the DATA-028 pseudocode

| Vector from (0, 0) to | cached heading (tol 1e−3) |
|---|---|
| (0.001, 0) | 0 |
| (0, 0.001) | 90 |
| (−0.001, 0) | 180 |
| (0, −0.001) | 270 |

For the east vector (segment heading 90):

| vehicleHeading | allowableDelta | Arithmetic | headingOK |
|---|---|---|---|
| 80 | 15 | \|80 − 90\| = 10 < 15 | true |
| 0 | 15 | 90 ≥ 15 | false |
| NaN | 1 | unknown heading | true |
| 75 | 15 | 15 is not < 15 (strict) | false |
| 300 | 160 | 210 > 180 → 360 − 210 = 150 < 160 | true |
| 300 | 150 | 150 is not < 150 | false |
| 460 | 15 | 370 > 360 → 10 < 15 | true |

#### AT-DATA-007 — Extent growth, merge and proximity
- Covers: DATA-029, DATA-030
- Source: existing test `structs/ExtentTest.java` (all methods)

1. A new extent has `minLat = minLon = +∞`, `maxLat = maxLon = −∞`.
2. After adding (37.5, −122.25) then (37.6, −122.20): min/max latitude
   37.5 / 37.6, min/max longitude −122.25 / −122.20.
3. After merging an extent built from (37.4, −122.30) and (37.55, −122.22):
   37.4 / 37.6 and −122.30 / −122.20.
4. For the extent of step 2:

| Location | distance (m) | isWithinDistance | Why |
|---|---|---|---|
| (37.55, −122.22) | 0 | true | inside |
| (47.5, −122.22) | 100 | false | 10° north |
| (37.6005, −122.22) | 1000 | true | dLat = 1000 / 110996.45 = 0.0090093°; 37.6 ≥ 37.6005 − 0.0090093 |
| (37.6005, −122.22) | 0 | false | 37.6 < 37.6005 |

### 6.2 Revisions and simple configuration entities

#### AT-DATA-010 — ActiveRevisions defaults and validity
- Covers: DATA-010, DATA-012
- Source: existing test `structs/ActiveRevisionsTest.java` (all methods)

| configRev | travelTimesRev | isValid |
|---|---|---|
| −1 (default) | −1 (default) | false |
| 0 | 0 | true |
| 3 | −1 | false |
| −1 | 3 | false |

#### AT-DATA-011 — Reading revisions from an empty database
- Covers: DATA-010, DATA-011, DATA-013
- Source: derived (property; `ActiveRevisions.get(Session)` persists the default object in the caller's session, `get(String)` closes its session without a transaction)

Given a database with no `ActiveRevisions` row, when the live revisions are
read through the agency-ID reader of DATA-011 (which opens no transaction),
then the result has `configRev = −1`, `travelTimesRev = −1` and is not valid,
and **the table is still empty afterwards**.

Given the same empty database, when the live revisions are read with the
session reader of DATA-010 inside a transaction that then commits, then the
result is again −1/−1 and the table holds exactly one row with
`configRev = −1` and `travelTimesRev = −1`.

Given the same empty database, when the live revisions are read with the
session reader inside a transaction, `configRev` is set to 0 and
`travelTimesRev` to 0 through the session setters of DATA-013, and the
transaction commits, then the table holds exactly one row with the values
0 and 0, and a second read returns them.

#### AT-DATA-012 — Agency accessors
- Covers: DATA-035, DATA-037
- Source: existing test `structs/AgencyTest.java` (all methods)

Given an agency built for `configRev` 3 from a GTFS agency row with ID
`ag1`, name `My Agency`, time zone `America/Los_Angeles`: the getters return
those values; `getTimeZone()` returns the `America/Los_Angeles` zone and the
same object on a second call; empty `agency_lang`, `agency_phone` and
`agency_fare_url` are stored as null; with no routes supplied the extent
keeps its initial infinite bounds.

#### AT-DATA-013 — Calendar weekday flags and dates
- Covers: DATA-040, DATA-041, DATA-042
- Source: existing test `structs/CalendarTest.java` (all methods)

| monday…sunday as given | flags monday…sunday |
|---|---|
| `"1","0","1","0","1","0","1"` | T, F, T, F, T, F, T |
| all null | all false |
| `"yes","true","2",""," 1 ","0","1"` | F, F, F, F, T, F, T |

Given `start_date = 20240101`, `end_date = 20240107`: `getStartDate()` is
local midnight of 2024-01-01; `getEndDate()` is local midnight of 2024-01-07
**plus 86 400 000 ms**; the formatted strings are `01-01-2024` and
`01-07-2024`.

#### AT-DATA-014 — CalendarDate exception type
- Covers: DATA-044
- Source: existing test `structs/CalendarDateTest.java` (all methods)

| `exception_type` | addService | text form contains |
|---|---|---|
| `1` | true | `(add service)` |
| `2` | false | `(subtract service)` |
| anything else | false | `(subtract service)` |

An unparseable date string yields the current time rather than an error.

#### AT-DATA-015 — Stop code derivation
- Covers: DATA-060
- Source: existing test `structs/StopTest.java` (stop-code methods)

| `stop_id` | `stop_code` | stop-code base offset | resulting code |
|---|---|---|---|
| any | 555 | none | 555 |
| `999` | 42 | 10000 | 42 |
| `42` | null | none | 42 |
| `42` | null | 100000 | 100042 |
| `Terminal-A` | null | 100000 | null |

A stop built with no overrides has `layoverStop = null`, `waitStop = null`,
`timepointStop = false`, `hidden = false`.

#### AT-DATA-016 — Frequency, Transfer, FareAttribute, FareRule value mapping
- Covers: DATA-100, DATA-101, DATA-102
- Source: existing tests `structs/FrequencyTest.java`, `structs/TransferTest.java`, `structs/FareAttributeTest.java`, `structs/FareRuleTest.java` (all methods)

| Input | Then |
|---|---|
| frequency `start_time 06:00:00`, `end_time 09:00:00`, `headway_secs 600`, `exact_times 1` | startTime 21600, endTime 32400, headwaySecs 600, exactTimes true |
| frequency `exact_times` empty or `0` | exactTimes false |
| transfer (`stopA`, `stopB`, type `1`, min time `300`) | round-trips those values |
| transfer with empty min transfer time | minTransferTime null |
| fare attribute price 2.75, `USD`, payment `0`, transfers `2`, duration 7200 | round-trips those values (price as 32-bit float) |
| fare attribute with empty transfers / duration | null / null |
| fare rule with empty route, origin, destination, contains IDs | all four getters null |
| fare rule constructed with an overriding route ID | that route ID is stored |

### 6.3 Routes, stop paths, trip patterns

#### AT-DATA-020 — Route order assignment on load
- Covers: DATA-052
- Source: derived

Given the routes of a revision are returned by the database in the order
A (`routeOrder` 1), B (`routeOrder` 2), C (null), D (null) — PostgreSQL null
placement — when `getRoutes` runs, then the list is [A, B, C, D] and the
in-memory route orders are 1, 2, 1000, 1001 (counter starts at 1000 and
increments once per null). The database rows for C and D still hold null.

#### AT-DATA-021 — Route comparator
- Covers: DATA-053
- Source: derived (each row follows the numbered steps of DATA-053)

| r1.routeOrder | r2.routeOrder | Step that decides | compare(r1, r2) |
|---|---|---|---|
| 5 | 10 | 1: both at beginning, 5 > 10 false | −1 |
| 10 | 5 | 1: both at beginning, 10 > 5 | 1 |
| 5 | null | 1: r2 not at beginning | −1 |
| null | 5 | 3: r2 at beginning | 1 |
| 2000 | 5 | 2: 2000 < 5 false | 1 |
| 2000 | null | 2: r2 not at end | 1 |
| null | 2000 | 3: r2 at end | −1 |
| 2000 | 3000 | 2: 2000 < 3000 | −1 |
| 5 | 5 (distinct routes) | 1: 5 > 5 false | −1 (both directions — the Quirk) |

#### AT-DATA-022 — Stop-path ID, length and break time
- Covers: DATA-064, DATA-065, DATA-067
- Source: existing test `structs/StopPathExtendedTest.java` (all methods); ID rows derived from DATA-064

| Given | Then |
|---|---|
| previous stop none, stop `B` | ID `to_B` |
| previous stop `A`, stop `B` | ID `A_to_B` |
| a simple stop path | `layoverStop`, `waitStop`, `scheduleAdherenceStop`, `lastStopInTrip` false; `getBreakTimeSec()` = 0 |
| a layover stop path with break time 180 | `getBreakTimeSec()` = 180 |
| locations = one point | `pathLength` 0, 0 segments |
| locations = four points | 3 segments |
| a new stop path | `tripPatternId` is null until set |

Derived: locations (0,0), (0,0.001), (0.001,0.001) give `pathLength` =
111.19492664455875 + 111.19492664455875 = 222.3898532891175 m (second leg:
longitudes equal, so only the latitude term; see AT-DATA-002).

#### AT-DATA-023 — Trip-pattern key equality
- Covers: DATA-069, DATA-071
- Source: existing test `structs/TripPatternKeyTest.java` (all methods)

Two keys are equal (and hash equal, so a hash map de-duplicates them) when
shape ID and the basic fields of every stop path agree, even if the stop
paths differ in `lastStopInTrip`, `layoverStop`, `waitStop`,
`scheduleAdherenceStop` or `breakTime`. They are unequal when any of these
differ: shape ID; order of stop paths; number of stop paths; a `stopId`; the
`configRev`. A null shape ID is allowed and equals another null. Constructing
a key with a null stop-path list raises an error whose message contains
`stopPaths`.

#### AT-DATA-024 — Trip-pattern ID generation
- Covers: DATA-072
- Source: derived

| shapeId | stop IDs in order | Arithmetic | ID |
|---|---|---|---|
| `932012` | `stop1`, `stop2` | hash(`stop1stop2`) = 1971645793 = 0x7584ed61 | `shape_932012_stop1_to_stop2_7584ed61` |
| null | `s1`, `s2`, `s3` | hash(`s1s2s3`) = −953884771 → unsigned 0xc724df9d | `s1_to_s3_c724df9d` |
| `7` | `A` (one stop path) | fewer than two | `shape_7_` |

Property: for any pattern with two or more stop paths the result is at most
108 characters before a `_variationN` suffix is added (the ID of a shorter
pattern, as in the last row, is returned before the length check), and when truncation occurs it is the
**leading** characters that are removed. If two different patterns of one
import that each have two or more stop paths generate the same ID, the second
gets `<id>_variation1`, a third `<id>_variation2`. Two patterns with fewer
than two stop paths and the same shape both get the bare ID of row 3 (no
`_variation` suffix).

### 6.4 Trips and blocks

#### AT-DATA-030 — ScheduleTime
- Covers: DATA-080
- Source: existing test `structs/ScheduleTimeTest.java` (all methods)

| arrivalTime | departureTime | getTime() |
|---|---|---|
| 100 | 200 | 200 |
| 100 | null | 100 |
| null | null | null |

#### AT-DATA-031 — Trip start and end from schedule times
- Covers: DATA-083
- Source: existing test `structs/TripTest.java` (schedule-time methods)

| Schedule times added (arrival, departure) | startTime | endTime |
|---|---|---|
| (–, 28800), (–, 29100), (–, 29400), (29700, –) | 28800 | 29700 |
| the same four in a different order | 28800 | 29700 |
| (28000, 28100), (29500, 29600) | 28100 | 29500 |

#### AT-DATA-032 — Block ID fallback
- Covers: DATA-082
- Source: existing test `structs/TripTest.java` (block-ID methods)

| GTFS `block_id` | `trip_short_name` | `trip_id` | trip blockId |
|---|---|---|---|
| null | `SHORTX` | `trip1` | `SHORTX` |
| null | null | `trip1` | `trip1` |

#### AT-DATA-033 — Frequency-generated trips
- Covers: DATA-084
- Source: existing test `structs/TripTest.java` (frequency-constructor methods)

Given a base trip with schedule times (–, depart 0) and (arrive 300, –):

| Copy | noSchedule | exactTimesHeadway | startTime | endTime | Other |
|---|---|---|---|---|---|
| no-schedule copy (base, 36000, 39600) | true | false | 36000 | 39600 | 2 schedule times, unchanged |
| exact-times copy (base, 36000) | false | true | 36000 | 36300 | departure 36000, arrival 36300; blockId starts with the base blockId and differs from it |

Derived: per DATA-084 the exact-times blockId is
`<base blockId>_10:00:00` (36000 s = 10 h).

#### AT-DATA-034 — Block accessors
- Covers: DATA-090, DATA-097
- Source: existing tests `structs/BlockTest.java`, `structs/BlockHibernateInitTest.java` (all methods)

- `getTrip(i)` for `i` outside the trip list returns "none", not an error.
- `getTripIndex(trip)` finds a trip by identity and returns −1 for a trip
  object that is not in the block.
- A block whose trips are on routes `r1`, `r2`, `r1` has
  `routeIds = {r1, r2}`.
- `isNoSchedule()` equals the first trip's `noSchedule`.
- A block with no trip list returns an empty list from `getTrips()` and its
  text form contains `trips=[]`.

#### AT-DATA-035 — Block activity window
- Covers: DATA-093, DATA-094
- Source: derived

Given a block with `startTime` 21600 (06:00:00), `endTime` 32400 (09:00:00)
whose service ID is in effect today and not yesterday or tomorrow, and local
times on that day:

| Local time | s | before | afterStart | lo | hi | isActive | Why |
|---|---|---|---|---|---|---|---|
| 05:50:00 | 21000 | 0 | −1 | 21600 | 32400 | false | 21000 is not > 21600 |
| 05:50:00 | 21000 | 900 | −1 | 20700 | 32400 | true | 20700 < 21000 < 32400 |
| 06:00:00 | 21600 | 0 | −1 | 21600 | 32400 | false | strict lower bound |
| 08:00:00 | 28800 | 0 | −1 | 21600 | 32400 | true | |
| 09:00:00 | 32400 | 0 | −1 | 21600 | 32400 | false | strict upper bound |
| 08:00:00 | 28800 | 0 | 3600 | 21600 | 25200 | false | hi = 21600 + 3600 |
| 06:30:00 | 23400 | 0 | 3600 | 21600 | 25200 | true | |

`isBeforeStartTime` for the same block: at 05:50:00 with allowable 900 →
true (20700 < 21000 < 21600); with allowable 300 → false (21300 < 21000
fails); at 06:10:00 with allowable 900 → false.

Given instead a block with `startTime` 82800 (23:00:00) and `endTime` 90000
(25:00:00) whose service ID was in effect **yesterday** only: at 00:30:00
(s = 1800), `isActive(time, 0, −1)` is true by rule 2 (82800 < 1800 + 86400 =
88200 < 90000). If the service ID was in effect on no adjacent day it is
false.

#### AT-DATA-036 — Active trip index
- Covers: DATA-095
- Source: derived

Given a block (service in effect today; block `startTime` 21600, `endTime`
28800) with trips T0 (start 21600, end 25200) and T1 (start 25200, end
28800):

| Local time | s | allowableBefore | Arithmetic | activeTripIndex |
|---|---|---|---|---|
| 07:13:20 | 26000 | 0 | 26000 > 21600; not < 25200; < 28800 | 1 |
| 06:30:00 | 23400 | 0 | 23400 > 21600 and < 25200 | 0 |
| 06:00:00 | 21600 | 0 | not > 21600; ±86400 fail; isActive false (strict) | −1 |
| 06:00:00 | 21600 | 60 | find fails; isActive true (21540 < 21600 < 28800) | 0 |
| 05:55:00 | 21300 | 600 | find fails; isActive true (21000 < 21300) | 0 |
| 08:00:00 | 28800 | 0 | not < 28800 | −1 |

### 6.5 Travel times

#### AT-DATA-040 — Travel-time sums, validity, cloning
- Covers: DATA-121, DATA-124, DATA-125, DATA-126, DATA-127
- Source: existing tests `structs/TravelTimesForStopPathTest.java`, `structs/TravelTimesForTripTest.java` (all methods)

| Given | Then |
|---|---|
| segment times [1000, 2000, 3000] ms | `getStopPathTravelTimeMsec()` = 6000 |
| no segment times | 0 |
| a segment time of −1, or a stop time of −1 | `isValid()` false |
| `clone(99)` | identical except `travelTimesRev` = 99 |
| HowSet `SPEED`, `SCHED` | `isScheduleBased()` true |
| HowSet `SERVC`, `TRIP`, `AVL` | `isScheduleBased()` false |
| a trip's travel times with no stop paths | `purelyScheduleBased()` true |
| two trip travel times differing only in `tripCreatedForId` | equal |
| text form with times [1000, 2000, 3000] | contains `travelTimesMsec=[1000, 2000, 3000]` |
| multi-line text form of a trip's travel times | contains a line break followed by five spaces and `TTForStopPath [` |

### 6.6 AVL reports

All rows are from `structs/AvlReportTest.java` unless marked derived. The
base report is vehicle `v1`, time 1 705 320 000 000 ms, (37.7749, −122.4194),
speed 10.0 m/s, heading 90.0, source `test`.

#### AT-DATA-050 — Optional numeric fields
- Covers: DATA-130, DATA-135
- Source: existing test `structs/AvlReportTest.java` `constructorNormalizesNaNSpeedAndHeadingToInvalid()`, `noSpeedConstructorLeavesSpeedAndHeadingInvalid()`, `getHeadingReturnsNaNWhenSpeedBelowMinForValidHeading()`, `getHeadingReturnsValueWhenSpeedAboveThreshold()`, `getHeadingReturnsValueWhenSpeedIsUnknown()`

| speed in | heading in | isSpeedValid | isHeadingValid | getSpeed | getHeading |
|---|---|---|---|---|---|
| NaN | NaN | false | false | NaN | NaN |
| (constructor without speed) | — | false | false | NaN | NaN |
| 1.4 (threshold 1.5 − 0.1) | 90 | true | true | 1.4 | NaN |
| 6.5 (threshold + 5) | 90 | true | true | 6.5 | 90.0 |
| NaN | 45 | false | true | NaN | 45.0 |

#### AT-DATA-051 — Source truncation
- Covers: DATA-134
- Source: existing test `structs/AvlReportTest.java` `sourceLongerThanTenCharsIsTruncated()`, `shortSourceIsUntouched()`

| source in | source stored |
|---|---|
| `source-is-way-too-long` | `source-is-` |
| `svc` | `svc` |

#### AT-DATA-052 — Assignment handling
- Covers: DATA-131, DATA-132
- Source: existing test `structs/AvlReportTest.java` `defaultAssignmentTypeIsUnset()`, `blockAssignmentTypeCoversBothBlockVariants()`, `tripAndRouteAssignmentPredicatesAreMutuallyExclusive()`, `setAssignmentRejectsNullIdWithNonUnsetType()`, `setAssignmentAllowsNullWithUnsetType()`

| Type set | isBlockId | isTripId | isTripShortName | isRouteId |
|---|---|---|---|---|
| (none; `UNSET`) | false | false | false | false |
| `BLOCK_ID` | true | false | false | false |
| `BLOCK_FOR_SCHED_BASED_PREDS` | true | false | false | false |
| `TRIP_ID` | false | true | false | false |
| `ROUTE_ID` | false | false | false | true |
| `TRIP_SHORT_NAME` | false | false | true | false |

Given assignment (`good`, `BLOCK_ID`); when `setAssignment(null, BLOCK_ID)`;
then the assignment is still (`good`, `BLOCK_ID`). When
`setAssignment(null, UNSET)`; then the ID is null and the type `UNSET`.

#### AT-DATA-053 — Unpredictable-assignment expression
- Covers: DATA-133
- Source: derived (whole-string regular-expression match)

| `transitclock.avl.unpredictableAssignmentsRegEx` | assignmentId | type | hasValidAssignment |
|---|---|---|---|
| (empty) | `9999` | `BLOCK_ID` | true |
| `99.*` | `9999` | `BLOCK_ID` | false |
| `99.*` | `1999` | `BLOCK_ID` | true (must match the whole ID from its start) |
| `99` | `9999` | `BLOCK_ID` | true (partial match is not enough) |
| any | any | `UNSET` | false |

#### AT-DATA-054 — Validation
- Covers: DATA-136
- Source: existing test `structs/AvlReportTest.java` `validateDataReturnsNullForGoodReport()`, `validateDataFlagsNullVehicleId()`, `validateDataFlagsEmptyVehicleId()`, `validateDataFlagsOutOfRangeLatitude()`, `validateDataFlagsNegativeSpeed()`, `validateDataFlagsHeadingOutOfRange()`; last four rows derived from the strict comparisons of DATA-136 with default configuration

Time = now unless stated; default configuration.

| Report | Result |
|---|---|
| `v1`, (37.7749, −122.4194), speed 10, heading 90 | null (valid) |
| vehicle ID null | message contains `VehicleId is null` |
| vehicle ID empty | message contains `VehicleId is empty string` |
| latitude 0.0 | message contains `Latitude` |
| speed −5 | message contains `Speed` |
| heading 361 | message contains `Heading` |
| heading 360; speed 0 | null (boundaries accepted) |
| speed 31.4 | message contains `Speed` (31.4 > 31.3) |
| time = now − 3651 days | message says more than 10 years old (limit is 3650 days) |
| time = now + 61 s | message says more than 1 minute into the future |
| vehicle ID empty **and** heading 361 | one message containing both `VehicleId is empty string` and `Heading` |

#### AT-DATA-055 — Latency, equality, copies
- Covers: DATA-137, DATA-139, DATA-140
- Source: existing test `structs/AvlReportTest.java` `getLatencyIsZeroWhenNotProcessed()`, `equalsIsBasedOnAllFields()`, `locationOverloadIsEquivalentToLatLonOverload()`, `copyConstructorWithNewTimeKeepsOtherFields()`, `copyConstructorWithAssignmentReplacesAssignment()`

- A report that has not been processed has `getLatency()` = 0.
- Two base reports are equal with equal hashes; changing the vehicle ID to
  `v2` makes them unequal; a report never equals "nothing" or a value of
  another type.
- A report built from a `Location` equals one built from the same latitude
  and longitude.
- Copy with new time (base time + 5000 ms): vehicle ID, location and speed
  equal the original; time is the new time.
- Copy with assignment (`b1`, `BLOCK_ID`): assignment is (`b1`, `BLOCK_ID`);
  vehicle ID and time equal the original; the original still has no
  assignment.

Derived (DATA-137): given GPS time `t` and `setTimeProcessed()` called when
the system clock reads `t + 2500`, `getLatency()` = 2500.

### 6.7 Arrivals, departures and matches

#### AT-DATA-060 — Arrival versus Departure
- Covers: DATA-150, DATA-156
- Source: existing test `structs/ArrivalDepartureSubclassesTest.java` (all methods)

Given `configRev` 7, vehicle `v1`, time 1 000 000 ms, AVL time 999 000 ms, no
block, trip index 0, stop-path index 1, no frequency start time:

| Then | Arrival | Departure |
|---|---|---|
| `isArrival()` / `isDeparture()` | true / false | false / true |
| text form starts with | `Arrival` | `Departure` |
| equals a second value built identically | true (hashes equal) | true |
| arrival equals departure | false, in both directions | |

Constructor values are returned unchanged by the getters (vehicle ID,
`configRev`, time, AVL time, trip index, stop-path index, frequency start
time, including a non-null frequency start time of 500 000 ms).

With no block the placeholder values of the DATA-152 Quirk apply: `stopId`,
`tripId`, `serviceId` are empty strings, scheduled time absent,
`stopPathLength` 0, `stopOrder` 0.

#### AT-DATA-061 — Discriminator is stored consistently
- Covers: DATA-150, DATA-151
- Source: derived (property)

Given one arrival at time `t` and one departure at time `t + 1 ms` for the
same vehicle, trip, stop and stop sequence are stored; when the table is read
with plain SQL ordered by `time`; then there are two rows, the first with
`isArrival = true` and `DTYPE = 'Arrival'`, the second with
`isArrival = false` and `DTYPE = 'Departure'`, and the stored times differ by
exactly 1 ms.

#### AT-DATA-062 — Scheduled time and schedule adherence
- Covers: DATA-153, DATA-154
- Source: derived

Agency time zone `America/Los_Angeles`. Trip with three stop paths and
schedule times index 0: (–, depart 28800), index 1: (–, depart 29100),
index 2: (arrive 29700, –); `noSchedule` false.

| Event | stop-path index | Event time (local) | scheduledTime | Adherence (scheduled − actual) |
|---|---|---|---|---|
| Departure | 0 | 2024-01-15 08:01:30.000 | 2024-01-15 08:00:00.000 (28800 s = 08:00:00) | −90 000 ms (late) |
| Arrival | 0 | 2024-01-15 08:00:10.000 | absent (arrivals only at the last stop) | absent |
| Departure | 1 | 2024-01-15 08:04:00.000 | 2024-01-15 08:05:00.000 (29100 s) | +60 000 ms (early) |
| Arrival | 2 | 2024-01-15 08:15:30.500 | 2024-01-15 08:15:00.000 (29700 s) | −30 500 ms |
| Departure | 2 | 2024-01-15 08:16:00.000 | absent (no departures at the last stop) | absent |

Midnight correction: a departure with schedule time 86 100 s (23:55:00) and
event time 2024-01-15 00:02:00.000. Setting 23:55:00 on the event's date
gives 2024-01-15 23:55:00, which is 23 h 53 min after the event (> 20 h), so
one day is subtracted: scheduledTime = 2024-01-14 23:55:00.000; adherence =
−420 000 ms.

The same trip with `noSchedule` true: every scheduled time is absent.

#### AT-DATA-063 — Batch reader boundaries
- Covers: DATA-157
- Source: derived (property, from the tabulated filters)

Given rows at times `B` (= begin), `B + 1 ms`, `E − 1 ms` and `E` (= end):

| Helper | Rows returned |
|---|---|
| batch reader (`BETWEEN`) | all four |
| count helper, iterator, all-rows helper (half-open) | `B`, `B + 1 ms`, `E − 1 ms` |
| by-trip helpers (open) | `B + 1 ms`, `E − 1 ms` |

Paging the batch reader with an `ORDER BY time` clause, `maxResults = 3` and
`firstResult` = 0, 3, 6, … returns each row exactly once and ends with an
empty batch.

#### AT-DATA-064 — Match defaults and equality
- Covers: DATA-172
- Source: existing test `structs/MatchTest.java` (all methods)

A default-constructed match has null vehicle ID, time, service ID, block ID
and trip ID; `configRev` −1; `stopPathIndex` −1; `segmentIndex` −1; both
distances NaN; `atStop` false. Two such values are equal with equal hashes.
Changing `vehicleId` or `atStop` on one makes them unequal. The text form
starts with `Match [` and contains `vehicleId=…`, `tripId=…`, `atStop=…`.

### 6.8 Predictions, accuracy, headways, holding times, events

#### AT-DATA-070 — Prediction value semantics
- Covers: DATA-181
- Source: existing test `structs/PredictionTest.java` (all methods)

A default-constructed prediction has null times and IDs, the three flags
false and `gtfsStopSeq` −1. Two defaults are equal. Changing any one of
`vehicleId`, `stopId`, `tripId`, `routeId`, `affectedByWaitStop`,
`isArrival`, `schedBasedPred`, `predictionTime`, `avlTime`, `creationTime`
or `configRev` makes them unequal. The text form starts with `Prediction [`.

#### AT-DATA-071 — Prediction accuracy and length
- Covers: DATA-185, DATA-186
- Source: existing test `structs/PredictionAccuracyTest.java` `getPredictionLengthMsecsIsPredictedMinusRead()`, `getPredictionLengthMsecsCanBeNegative()`, `toStringMentionsKeyFields()`; accuracy rows derived from DATA-185

| predictedTime (ms) | predictionReadTime (ms) | prediction length (ms) |
|---|---|---|
| 10 000 | 3 000 | 7 000 |
| 3 000 | 10 000 | −7 000 |

| arrivalDepartureTime | predictedTime | predictionAccuracyMsecs |
|---|---|---|
| 10:00:30.000 | 10:00:00.000 | 30 000 − 0 = +30 000 (arrived later than predicted) |
| 09:59:15.000 | 10:00:00.000 | −45 000 (arrived earlier) |
| absent | 10:00:00.000 | 0 |

The text form contains `predictionLengthMsecs=7000` for the first length row.

#### AT-DATA-072 — PredictionForStopPath
- Covers: DATA-196
- Source: existing test `structs/PredictionForStopPathTest.java` (all methods)

Constructed with (`v1`, creation time 1 700 000 000 000 ms, 42 000.0, `t1`,
stop-path index 3, `alg1`, travelTime true, start time 21600) the getters
return those values. A default-constructed value has every field null except
`travelTime` = true. Two identically constructed values are equal; changing
any one of vehicle ID, trip ID, algorithm, stop-path index, start time,
travel-time flag, prediction time or creation time makes them unequal.

#### AT-DATA-073 — Headway equality
- Covers: DATA-201
- Source: existing test `structs/HeadwayTest.java` (all methods)

Given two headways with gap 120 000 ms, vehicles `v1`/`v2`, stop `s1`, trip
`t1`, route `r1`: they are equal and hash equal even when one has
`average` 999 999, `variance` 999.0 and a different `firstDeparture`.
Changing the gap to 121 000, or any one of the five IDs, makes them unequal.
The text form contains `Headway [`, `headway=120000`, `vehicleId=v1`,
`routeId=r1`.

#### AT-DATA-074 — Holding time decisions
- Covers: DATA-205, DATA-207
- Source: existing test `structs/HoldingTimeTest.java` (all methods)

With `holdingTime` = 10 000 ms:

| currentTime (ms) | getTimeToLeave | leaveStop |
|---|---|---|
| 5 000 | 10 000 (holding time) | false |
| 10 000 | 10 000 (holding time) | false |
| 20 000 | 20 000 (current time) | true |

Two holding times that differ only in `hasD1` and `numberPredictionsUsed`
are equal; two that differ in `holdingTime` are not. A default-constructed
value has `numberPredictionsUsed` −1, `configRev` −1, flags false.

#### AT-DATA-075 — Monitoring event construction
- Covers: DATA-210, DATA-211
- Source: existing test `structs/MonitoringEventTest.java` (all methods)

| Input | Stored |
|---|---|
| message `short` | `short` |
| message of 600 × `a` | the first 512 characters |
| message of exactly 512 characters | unchanged |
| value NaN | 0.0 |
| value 42.5 | 42.5 |

Equality: (time 1 ms, `CPU`, true, `msg`, 1.0) equals an identical value and
differs when any one of the five fields changes. Text form starts with
`MonitoringEvent [` and contains `type=CPU`, `triggered=true`,
`message=msg`, `value=1.0`.

#### AT-DATA-076 — Vehicle and prediction event creation
- Covers: DATA-190, DATA-191, DATA-215, DATA-216
- Source: derived (property)

Given an AVL report for vehicle `v1` at GPS time `t` and location `L`, no
match, and the Core's system time `n`; when a vehicle event of type
`No match` is created with a 600-character description, predictable false,
became-unpredictable true and no supervisor; then exactly one row is queued
for the database with `time = n`, `avlTime = t`, `vehicleId = v1`,
`eventType = 'No match'`, `description` = the first 500 characters,
`lat`/`lon` = `L`, `predictable = false`, `becameUnpredictable = true`, and
`routeId`, `routeShortName`, `blockId`, `serviceId`, `tripId`, `stopId`,
`supervisor` all null; and one info-level log line beginning `VehicleEvent [`
is written.

The thirteen constant vehicle event-type strings, the literal event type of
IPC-152 and the two prediction event-type strings stored by the system are
exactly those tabulated in DATA-215 and DATA-190 (compare character for character, including the capital letters in
`Assignment Grabbed`, `Assignment Changed` and `AVL Conflict`).

#### AT-DATA-077 — Persisted vehicle state
- Covers: DATA-226, DATA-227
- Source: existing test `structs/VehicleStateTest.java` (all methods); truncation rows derived from DATA-226

A default-constructed value has every field null; two defaults are equal;
changing any one of `vehicleId`, `blockId`, `tripId`, `routeId`,
`routeShortName`, `schedAdh`, `schedAdhWithinBounds`, `isDelayed`,
`isLayover`, `isPredictable`, `isWaitStop`, `isForSchedBasedPreds`,
`avlTime` or `schedAdhMsec` makes them unequal. Text form starts with
`VehicleState [`.

| In-memory value | Stored |
|---|---|
| vehicle ID of 70 characters | first 60 characters |
| route short name of 100 characters | first 80 characters |
| schedule-adherence text of 60 characters | first 50 characters |
| vehicle with no block and no trip | `blockId`, `tripId`, `tripShortName` null |
| vehicle with no real-time adherence | `schedAdhMsec`, `schedAdh`, `schedAdhWithinBounds` null |

#### AT-DATA-078 — First sighting of a vehicle
- Covers: DATA-220, DATA-221
- Source: derived (property)

Given `VehicleConfigs` is empty; when AVL reports for vehicles `a`, `b`, `a`
are processed; then `VehicleConfigs` gains exactly two rows, `a` and `b`,
each with every column other than `id` null. Given a row for `a` already
exists with `capacity = 40` when the Core starts; when a report for `a` is
processed; then the row is unchanged.

### 6.9 Web tables, generic queries, schema

#### AT-DATA-080 — Web-agency cache refresh
- Covers: DATA-241
- Source: derived (from the three age rules of DATA-241)

Each row is an independent scenario in which the cache was last filled at
time `T` with agencies {`a`}:

| Call | At time | Database then also holds `b` | Re-read? | Result |
|---|---|---|---|---|
| `getCachedWebAgency("a")` | T + 10 days | — | no | `a` |
| `getCachedWebAgency("b")` | T + 30 s | yes | no (cache younger than 1 min) | none |
| `getCachedWebAgency("b")` | T + 61 s | yes | yes | `b` |
| `getCachedWebAgency("a", 3 600 000)` | T + 59 min | — | no | `a` |
| `getCachedWebAgency("a", 3 600 000)` | T + 61 min | — | yes | `a` |
| ordered list | T + 4 min | — | no | cached list |
| ordered list | T + 6 min | — | yes | list sorted by agency name |

A sequence in one process, showing that the sorted list is a separate cache
(the database holds `a` at T and gains `b` at T + 30 s):

| Step | Call | At time | Re-read? | Result |
|---|---|---|---|---|
| 1 | ordered list | T | yes (first fill) | [`a`] |
| 2 | `getCachedWebAgency("b")` | T + 61 s | yes (1-minute rule); the keyed cache now holds `a`, `b` and its age restarts | `b` |
| 3 | ordered list | T + 5 min 30 s | no (keyed cache is 4 min 29 s old) | [`a`] — the old sorted list |
| 4 | ordered list | T + 6 min 2 s | yes (keyed cache is 5 min 1 s old) | [`a`, `b`] |

#### AT-DATA-081 — CSV rendering of a generic query
- Covers: DATA-251, DATA-252
- Source: derived

Given a query whose result has column labels `name`, `n`, `x` and rows
(`plain`, 1, 2.5), (`a,b`, 2, null), (`say "hi"`, null, 0.5); when rendered
as CSV; then the text is exactly (each line ending in a line feed):

```
name,n,x
plain,1,2.5
"a,b",2,
"say ""hi""",,0.5
```

A query returning no rows renders the header line only.

#### AT-DATA-082 — Database drivers available
- Covers: DATA-250
- Source: existing test `GenericQueryDriverTest.java` `modernMysqlDriverClassIsLoadable()`, `postgresDriverClassIsLoadable()`

The build includes drivers for both `mysql` and `postgresql` connection
types. (For a Go port: both `database/sql` drivers are linked in, and a
`dbType` of `postgresql` or `mysql` selects between them.)

#### AT-DATA-083 — Generated schema matches this section
- Covers: DATA-001, DATA-002, DATA-003, DATA-004, DATA-008, DATA-260, DATA-261, DATA-263, DATA-264
- Source: derived (property)

Given an empty PostgreSQL database; when the port creates its schema in
"shared database" mode; then the set of tables contains the 31 entity tables
tabulated in 3.2–3.27 (`ArrivalsDepartures` once) and the five collection
and join tables of DATA-008 (`MeasuredArrivalTimes` absent,
`PredictionEvents` present); `ApiKeys` and `WebAgencies` exist in the web
database (their presence in an agency database is harmless and not
required); and for every table the column names, string lengths and the
**set** of primary-key columns equal those tabulated here (the order of the
columns inside a composite key is not compared, DATA-002); and `NOT NULL` is
declared on exactly the columns DATA-003 lists (the primary-key columns, the
target-side columns of the three join tables, and `ArrivalsDepartures.DTYPE`),
not on the other columns whose "Null" cell says "no". No table has a column
that identifies the agency: a second agency gets a second database with the
same tables.

#### AT-DATA-084 — Revision isolation
- Covers: DATA-009, DATA-013, DATA-038, DATA-073, DATA-098, DATA-128
- Source: derived (property)

Given configuration revisions 0 and 1 are both stored and `ActiveRevisions`
points at 0; when every `deleteFromRev(1)` is run in the order used by the
importer (blocks, trips, trip patterns, travel times, then the simple
tables); then no row with `configRev = 1` remains in any configuration table
or in the join tables, every row with `configRev = 0` is still present and
unchanged, and loading revision 0 yields the same configuration as before.
(The Java system does not have this property when the trips have schedule-time
rows: the first delete fails. See the Quirk under DATA-038.)

### 6.10 Further derived tests

#### AT-DATA-090 — Stored timestamp convention
- Covers: DATA-005
- Source: derived; observed on PostgreSQL

Given the agency time zone is `America/Los_Angeles` and the port runs in
"shared database" mode; when an AVL report with GPS time 1 705 320 000 000 ms
(2024-01-15T12:00:00Z; Pacific Standard Time is UTC−8, so 04:00:00 local) is
stored; then `SELECT time FROM AvlReports` read as text shows
`2024-01-15 04:00:00` (with zero fractional seconds), and reading the row
back through the port yields the same epoch value 1 705 320 000 000.

#### AT-DATA-091 — Revision-scoped readers
- Covers: DATA-036, DATA-043, DATA-062, DATA-070, DATA-076, DATA-086, DATA-091
- Source: derived (property)

Given revision 0 holds agency `A0`, calendar `C0`, stop `S0`, stop path
`P0`, trip pattern `TP0`, trip `T0`, block `B0`, and revision 1 holds
`A1`, `C1`, `S1`, `P1`, `TP1`, `T1`, `B1`; when each reader
(`getAgencies`, `getCalendars`, `getStops`, `getPaths`, `getTripPatterns`,
`getTrips`, `getBlocks`) is called with `configRev = 1`; then each returns
exactly the revision-1 object and nothing from revision 0, regardless of
which revision `ActiveRevisions` names.

#### AT-DATA-092 — Route name fallbacks
- Covers: DATA-051
- Source: derived

| `shortName` | `longName` | `name` | `maxDistance` | getShortName | getLongName | getMaxAllowableDistanceFromSegment |
|---|---|---|---|---|---|---|
| `38` | `Geary` | `38 - Geary` | 120.0 | `38` | `Geary` | 120.0 |
| null | null | `Geary` | null | `Geary` | `Geary` | NaN |

#### AT-DATA-093 — Stop order with a repeated stop
- Covers: DATA-055
- Source: derived

Given the merged stop list of direction `0` is [`A`, `B`, `C`, `B`, `D`]
(positions 0–4, so `B` is at positions 1 and 3):

| directionId | stopId | stopIndex | Arithmetic | getStopOrder |
|---|---|---|---|---|
| `0` | `A` | 0 | 0 ≥ 0 | 0 |
| `0` | `B` | 1 | first of {1, 3} that is ≥ 1 | 1 |
| `0` | `B` | 2 | first of {1, 3} that is ≥ 2 | 3 |
| `0` | `B` | 4 | none ≥ 4 | −1 |
| `0` | `Z` | 0 | stop not in list | −1 |
| `9` | `A` | 0 | unknown direction | −1 |

#### AT-DATA-094 — Stop distances come from configuration
- Covers: DATA-068
- Source: derived

With default configuration every stop path returns 50.0 from both
`getBeforeStopDistance()` and `getAfterStopDistance()`. With
`transitclock.core.beforeStopDistance` = 80 and
`transitclock.core.afterStopDistance` = 30 every stop path returns 80.0 and
30.0. A stop path with no overrides returns "no value" from
`getMaxDistance()` and `getMaxSpeed()`.

#### AT-DATA-095 — Trips currently active
- Covers: DATA-096
- Source: derived

`transitclock.core.allowableEarlyForLayoverSeconds` = 3600 (default). Block
with trips T0 (start 28800, end 32400) and T1 (start 90000, end 93600).

| Report local time | s | T0: 25200 < x < 32400 | T1: 86400 < x < 93600 | Result |
|---|---|---|---|---|
| 07:05:00 | 25500 | x = s → yes | s no; s − 86400 no; s + 86400 = 111900 no | [T0] |
| 07:00:00 | 25200 | strict → no (also no for s ± 86400) | no | [] |
| 09:00:00 | 32400 | strict → no | no | [] |
| 01:06:40 | 4000 | s no; s − 86400 no; s + 86400 = 90400 no | s + 86400 = 90400 → yes | [T1] |

#### AT-DATA-096 — Shape of a trip's travel times
- Covers: DATA-120, DATA-122, DATA-123
- Source: derived (property)

Given a trip whose pattern has 3 stop paths and valid travel times; then
`numberOfStopPaths()` = 3 and `getTravelTimesForStopPath(i)` for i = 0, 1, 2
has `stopPathId` equal to the pattern's i-th stop-path ID. When a
`TravelTimesForStopPath` is constructed with 9 988 segment times of 20 000 ms
each, construction fails with an error; with 9 987 it succeeds, and with 100
it succeeds (DATA-122; `04-gtfs-import.md`, AT-GTFS-109).

#### AT-DATA-097 — Trailing cars of a consist
- Covers: DATA-138
- Source: derived

| leadVehicleId | ignoreBecauseInConsist |
|---|---|
| none | false |
| `v9` | true |

A copy of a report (either copy form of DATA-139) keeps the original's
lead-vehicle ID.

#### AT-DATA-098 — Field derivation and re-timing of an arrival
- Covers: DATA-152, DATA-155
- Source: derived (property)

Given a block `B1` with service ID `WKDY` whose trip at index 0 is `T1` on
route `R1` (short name `38`), direction `0`, and whose stop path at index 2
has stop `S3`, GTFS stop sequence 30, length 412.5 m, and stop order 2 on the
route; when an arrival is created for vehicle `v1` at block position
(`B1`, 0, 2); then `blockId = B1`, `serviceId = WKDY`, `tripId = T1`,
`routeId = R1`, `routeShortName = 38`, `directionId = 0`, `stopId = S3`,
`gtfsStopSeq = 30`, `stopPathLength = 412.5`, `stopOrder = 2`,
`tripIndex = 0`, `stopPathIndex = 2`, `isArrival = true`, and `configRev` is
the live revision. When `withUpdatedTime(t2)` is applied; then the result is
a different arrival equal to the first in all those fields, with
`time = t2` and `scheduledTime` recomputed from `t2`; the original is
unchanged.

#### AT-DATA-099 — Rows derived from the in-memory vehicle state
- Covers: DATA-170, DATA-180, DATA-225
- Source: derived (property)

Given vehicle `v1` whose last AVL report has GPS time `t`, matched on block
`B1` (service `WKDY`), trip `T1`, stop-path index 4, segment index 2, 37.25 m
along the segment and 180.5 m along the stop path, not at a stop,
predictable, 45 000 ms late:

- the `Matches` row has key (`v1`, `t`), `blockId = B1`, `serviceId = WKDY`,
  `tripId = T1`, `stopPathIndex = 4`, `segmentIndex = 2`,
  `distanceAlongSegment = 37.25`, `distanceAlongStopPath = 180.5`,
  `atStop = false`;
- the `VehicleStates` row has key (`v1`, `t`), `blockId = B1`,
  `tripId = T1`, `schedAdhMsec = −45000`, `schedAdh` ending in ` (late)`,
  `isPredictable = true`;
- a stored prediction for that vehicle copies `predictionTime`, `avlTime`
  (= `t`), `creationTime`, `stopId`, `tripId`, `gtfsStopSeq` and the three
  flags from the in-memory prediction and takes `routeId` from the trip.

The `Matches` and `Predictions` rows also carry the live `configRev`;
`VehicleStates` has no such column.

#### AT-DATA-100 — Time-range readers of AVL reports, matches and vehicle events
- Covers: DATA-141, DATA-171, DATA-217
- Source: derived (property, from the stated filters)

Given rows at times `B`, `B + 1 ms`, `E − 1 ms`, `E` in each table:

| Helper | Rows returned |
|---|---|
| `getAvlReportsFromDb(B, E, null, null)` | `B`, `B + 1 ms`, `E − 1 ms` |
| `getAvlReportsFromDb(B, E, "v1", null)` | of those, only vehicle `v1` |
| `getAvlReportsFromDb(B, E, "", null)` | same as with no vehicle filter |
| `getMatchesFromDb(…, B, E, null, null, null)` | all four (inclusive) |
| `getMatchesCountFromDb(…, B, E, null)` | 3 |
| `getVehicleEvents(…, B, E, null)` | `B`, `B + 1 ms`, `E − 1 ms` |

#### AT-DATA-101 — Concurrent first access to a block's trips
- Covers: DATA-092
- Source: derived (property)

Given a block with 12 trips that has not been loaded; when 50 concurrent
callers request its trips at the same time; then every caller receives all
12 trips in block order, and the database is queried for that block's trips
exactly once.

#### AT-DATA-102 — API-key rows and password round trip
- Covers: DATA-240, DATA-242
- Source: derived (property)

Given an empty `ApiKeys` table; when a key (`app1`, `abc123`, …) is stored;
then reading all keys returns exactly that one; storing a second key with
the same `applicationName` fails on the primary key; deleting `app1` leaves
the table empty. Given `transitclock.db.encryptionPassword` = `k1`; when a
web agency is created with database password `s3cret`; then
`dbEncryptedPassword` is not `s3cret`, is at most 60 characters, and
`getDbPassword()` returns `s3cret`; with the parameter changed to `k2`
in a new process (Java keeps one decryptor per process), `getDbPassword()`
does not return `s3cret` (the Java system usually raises a decryption error;
UTIL-162).

#### AT-DATA-103 — Prediction accuracy needs a known route
- Covers: DATA-187
- Source: derived (property)

Given the live configuration has route `R1` with short name `38`; when a
prediction-accuracy sample is created for `R1`; then
`routeShortName = 38`. When one is created for an unknown route `R9`; then
creation fails and no row is queued.

#### AT-DATA-104 — ID blocks drawn from a per-table sequence
- Covers: DATA-006
- Source: derived (the rule `value = hiValue − (incrementSize − 1)` unless `hiValue` equals the initial value, read from `PooledOptimizer.generate()` in the Hibernate 6.5.3 jar; increment 50, initial value 1)

Applies only to a port that inserts into a database a Java process also
inserts into.

| Value `V` returned by the sequence | IDs the drawing process may use | Arithmetic |
|---|---|---|
| 1 | 1 | first value of a new sequence: the value alone |
| 51 | 2, 3, …, 51 | 51 − 49 = 2 |
| 101 | 52, …, 101 | 101 − 49 = 52 |
| 5051 | 5002, …, 5051 | 5051 − 49 = 5002 |

Given `Predictions_SEQ` is new, a Java process and the port insert
alternately, and the draws happen in the order Java, port, Java, port; then
the draws return 1, 51, 101, 151; the Java process may use the IDs {1} and
{52 … 101}; the port may use {2 … 51} and {102 … 151}; and no ID is used
twice however many of its IDs each process actually uses. A port that used
`V … V + 49` for its draw of 51 would write the IDs 52 … 100 that the Java
process is about to use.

#### AT-DATA-105 — The two serialized columns round-trip
- Covers: DATA-007
- Source: derived (property)

Given a block whose trips serve the routes `5A`, `A40`, `5A`; when the block
is written and read back; then `routeIds` is the set {`5A`, `A40`} (two
elements, order not significant). Given a stop path's travel times
`[16785, 16785, 16785]`; when the row is written and read back; then
`travelTimesMsec` is the list `[16785, 16785, 16785]` in that order, and
`getStopPathTravelTimeMsec()` is 50355 (3 × 16785). In "shared database" mode
with a Java reader the bytes written MUST be the Java serialization of a
`java.util.HashSet<String>` and a `java.util.ArrayList<Integer>`.

#### AT-DATA-106 — Calendar and calendar-date equality
- Covers: DATA-045
- Source: derived (`Calendar.equals()`, `CalendarDate.equals()` compare every persisted field)

| Left | Right | Equal |
|---|---|---|
| calendar (rev 1, service `8`, Monday only, 2016-01-01 to 2016-12-31) | the same values | yes |
| the same | Tuesday also set | no |
| the same | `configRev` 2 | no |
| the same | end date 2016-12-30 | no |
| calendar date (rev 1, service `8`, 2016-07-04, type `2`) | the same values | yes |
| the same | type `1` | no |
| the same | date 2016-07-05 | no |

#### AT-DATA-107 — Derived views of a route
- Covers: DATA-054
- Source: derived (from the loops of `Route.getDirectionIds()`, `getTripPatterns()`, `getLongestTripPatternForDirection()`, `getStops()`)

Given route `R` whose trip patterns are held by the configuration snapshot in
this order: `P1` (direction `0`, stops A, B, C), `P2` (direction `1`, stops
C, B, A), `P3` (direction `0`, stops A, B, C, D), `P4` (direction `0`, stops
A, X, C, D):

| Call | Result |
|---|---|
| `getDirectionIds()` | [`0`, `1`] |
| `getTripPatterns("0")` | [`P1`, `P3`, `P4`] |
| `getTripPatterns("1")` | [`P2`] |
| `getTripPatterns("2")` | empty list |
| `getTripPattern("P3")` | `P3` |
| `getTripPattern("nope")` | none |
| `getLongestTripPatternForDirection("0")` | `P3` (four stop paths; `P4` also has four but comes later) |
| `getLongestTripPatternForDirection("2")` | none |
| `getLongestTripPatternForEachDirection()` | [`P3`, `P2`] |
| `getStops()` | the five stops A, B, C, D, X in any order |

Calling `getTripPatterns("0")` twice returns two equal lists that are not the
same list object; calling `getStops()` twice returns the same collection.

#### AT-DATA-108 — Route equality ignores the distance override
- Covers: DATA-056
- Source: derived (`Route.equals()`)

Given two route objects with `configRev` 1, `id` `5A`, short name `5A`, long
name `DC-DULLES`, name `5A - DC-DULLES`, type `3`, color `010101`, text color
`000000`, `hidden` false, `routeOrder` null, equal extents and the same
import-time trip-pattern list: they are equal when one has `maxDistance`
null and the other 120.0. They are not equal when exactly one of these
differs: `configRev` 2; `id` `5B`; color `ffffff`; text color `ffffff`;
`hidden` true; type `1`; description `x`; short name `5`; long name `X`;
name `X`; a different extent; `routeOrder` 3.

#### AT-DATA-109 — Stop flags from the extension columns
- Covers: DATA-061
- Source: derived (`Stop` constructor)

| `layover_stop` | `wait_stop` | `timepoint` | `hidden` | layoverStop | waitStop | timepointStop | hidden |
|---|---|---|---|---|---|---|---|
| absent | absent | absent | absent | null | null | false | false |
| `1` | `0` | `1` | `1` | true | false | true | true |
| `0` | `1` | `0` | `0` | false | true | false | false |

#### AT-DATA-110 — Segment vectors of a loaded stop path
- Covers: DATA-021, DATA-027, DATA-066
- Source: derived. The three locations are the recorded vertices of stop path 1 of trip `868588900` (`golden/wmata-5a-golden.txt`, section CONFIG); the arithmetic is DATA-021 and DATA-025: segment 0 has `xLength` = 251.2855 m and `yLength` = −1.2231 m, so its heading is `toDegrees(atan2(251.2855, −1.2231))`; segment 1 has `xLength` = 5298.4413 m and `yLength` = −215.2734 m.

Given a stop path stored with the locations (38.953651, −77.447189),
(38.95364, −77.444283), (38.951704, −77.383009); when it is loaded; then it
has 2 segments:

| Segment | Length (m, ±0.0005) | Heading (degrees, ±0.0001) |
|---|---|---|
| 0 | 251.2885 | 90.2789 |
| 1 | 5302.885 | 92.3266 |

and its length is 5554.1735019 m (± 0.000001; the exact double of the Java
system is 5554.1735019025955). `getSegmentVector(2)` and
`getSegmentVector(−1)` are "none".

Given the same stop path with the element row of position 0 missing; when it
is loaded; then segment 0 runs from (0.0, 0.0) to (38.95364, −77.444283).

#### AT-DATA-111 — Trip-pattern construction and accessors
- Covers: DATA-074, DATA-075
- Source: derived (`TripPattern` constructor and same-named methods)

Given a trip with headsign `Downtown`, direction `0`, route `R`, and a
pattern built from it with four stop paths to the stops A, B, C, B (a loop)
whose `pathLength`s are 5.0, 100.0, 200.0 and 50.0:

| Call | Result |
|---|---|
| every stop path's `tripPatternId` | the pattern's generated ID |
| `getHeadsign()`, `getDirectionId()`, `getRouteId()` | `Downtown`, `0`, `R` |
| `getStopIds()` | [A, B, C, B] |
| `getNumberStopPaths()` | 4 |
| `getLastStopIdForTrip()` | B |
| `getStopPath(1)` | the stop path to B at index 1 |
| `getStopPath(4)`, `getStopPath(−1)` | none |
| `getStopPath("B")` | the stop path at index 3 (the last one for B) |
| `getStopPath("Z")` | none |
| `getLength()` | 350.0 (100.0 + 200.0 + 50.0; the 5.0 of stop path 0 is not counted) |
| `servesStop("C")`, `servesStop("Z")` | true, false |
| `isStopAtOrAfterStop("A", "C")` | true |
| `isStopAtOrAfterStop("C", "A")` | false |
| `isStopAtOrAfterStop("C", "B")` | true (B occurs again after C) |
| `isStopAtOrAfterStop("Z", "Z")` | true |
| extent | the bounding rectangle of the locations of stops A, B and C |

Given the same pattern built from a trip whose headsign is 300 characters
long: `getHeadsign()` is its first 255 characters.

#### AT-DATA-112 — Trip accessors and equality
- Covers: DATA-085, DATA-087
- Source: derived (`Trip.java` getters and `equals()`)

Given a Core process whose configuration has route `R` (display name
`38 - Geary`) and block `B1` of service `S` with the trips `T1`, `T2` in
that order, each on a pattern with three stop paths:

| Call | Result |
|---|---|
| `T2.getIndexInBlock()` | 1 |
| `T1.getBlock()` | block `B1` |
| `T1.getScheduleTime(2)` | the schedule time of the third stop path |
| `T1.getScheduleTime(3)` | fails with an index error |
| `T1.getNumberStopPaths()` | 3 |
| `T1.getRouteShortName()` with stored `routeShortName` `38` | `38` |
| `T1.getRouteShortName()` with stored `routeShortName` null | `38 - Geary` |
| a copy of `T1` that is not an element of the block: `getIndexInBlock()` | −1 (identity, not equality) |

`T1` is equal to itself. `T1` is not equal to a trip that differs in
`tripId`, in `startTime` or in `headsign`.

#### AT-DATA-113 — Block equality
- Covers: DATA-099
- Source: derived (`Block.equals()`)

Given two block objects with `configRev` 1, `blockId` `SE-08`, `serviceId`
`8`, `startTime` 38716, `endTime` 45780, `routeIds` {`5A`} and the same two
trip objects in the same order: they are equal. They are not equal when
exactly one of these differs: `configRev` 2; `blockId` `SE-09`; `serviceId`
`9`; `startTime` 38717; `endTime` 45781; `routeIds` {`5A`, `A40`}; the trips
in the opposite order.

#### AT-DATA-114 — Millisecond timestamps survive a round trip
- Covers: DATA-262, DATA-005
- Source: derived (property)

Given a database of each supported dialect and the agency time zone
`America/New_York`; when an AVL report with time 1466438318737
(2016-06-20T11:58:38.737 local) is written and read back; then the time read
is 1466438318737 exactly, and the stored column value, read as text, is
`2016-06-20 11:58:38.737` (with or without trailing zeros). On MySQL this
requires the column to be declared with a fractional-second precision of at
least 3.

#### AT-DATA-115 — Route names
- Covers: DATA-050
- Source: derived. The first row is also recorded (`golden/wmata-5a-golden.txt`, section `CONFIG`: `route id=5A shortName=5A name=5A - DC-DULLES`).

Given a title formatter with no rules and capitalisation off:

| `route_short_name` | `route_long_name` | shortName | longName | name |
|---|---|---|---|---|
| `5A` | `DC-DULLES` | `5A` | `DC-DULLES` | `5A - DC-DULLES` |
| `10` | `10 Downtown` | `10` | `10 Downtown` | `10 Downtown` (the long name contains the short name) |
| `LONGSHORT1` (10 characters) | `Crosstown` | `LONGSHORT1` | `Crosstown` | `Crosstown` |
| `NINECHARS` (9 characters) | `Crosstown` | `NINECHARS` | `Crosstown` | `NINECHARS - Crosstown` |
| null | `Crosstown` | `Crosstown` | `Crosstown` | `Crosstown` |
| `7` | null | `7` | null | `7` |

Given instead a title formatter with the single rule `Crosstown=>X-Town`,
the fifth row gives shortName `Crosstown` (the raw long name), longName
`X-Town` and name `X-Town`.

#### AT-DATA-116 — Trip headsign derivation
- Covers: DATA-081
- Source: derived

Given route ID `22`, a title formatter with no rules and capitalisation off:

| Unprocessed headsign | Trip headsign |
|---|---|
| `Downtown` | `Downtown` |
| `22 Fillmore` | `Fillmore` |
| `22 - Fillmore` | `Fillmore` |
| `22: Fillmore` | `Fillmore` |
| `22 -- Fillmore` | `- Fillmore` (one separator character is removed) |
| `220 Express` | `0 Express` (the prefix test is textual) |
| `Downtown 22` | `Downtown 22` |
| a text of 300 characters that does not start with `22` | its first 255 characters |

A null unprocessed headsign makes the Java constructor fail with a
null-pointer error; a port gives a null headsign.

#### AT-DATA-117 — One configuration-revision row per committed import
- Covers: DATA-014
- Source: derived

Given an empty database; when an import into configuration revision 1
commits; then `ConfigRevision` holds exactly one row, with `configRev` 1.
When a second import into configuration revision 2 fails while writing and
its transaction is not committed; then `ConfigRevision` still holds exactly
that one row.

## 7. Open questions

All items tagged **Unverified** in this section, plus matters the owner
should decide.

1. **Generated IDs on an upgraded or MySQL database (DATA-006).** On a
   PostgreSQL database created by the current importer the sequences behave as
   DATA-006 says. Not looked at: where each sequence stands relative to
   `max(id)` on a production database upgraded from an older version, and what
   a MySQL database created from the checked-in DDL does. This matters only if
   Java and Go write to the same database.
2. **Size limit of `travelTimesMsec` (DATA-122).** The guard is a fixed
   byte count on the Java-serialized form, which trips at 9 988 segments of
   ordinary values. Should a Go implementation with a native column type
   keep that number, or use a limit of its own?
3. **MySQL null ordering in `getRoutes` (DATA-052).** The dialect difference
   is standard SQL behaviour; its effect on route numbering was reasoned,
   not observed.
4. **Is `MeasuredArrivalTimes` used by anything outside this repository?**
   No entity or query in the repository touches it (DATA-263).
5. **Which Java components will keep running beside a Go Core?** The answer
   decides between the "share" and "own" schema options of 5.1, and in
   particular whether the two serialized columns must stay
   Java-readable.
